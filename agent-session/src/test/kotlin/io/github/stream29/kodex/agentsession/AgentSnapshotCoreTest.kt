package io.github.stream29.kodex.agentsession

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentsession.contract.AgentNeighborhood
import io.github.stream29.kodex.agentsession.contract.AgentSnapshotReadScope
import io.github.stream29.kodex.agentsession.contract.SessionApplicationService
import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentsession.contract.StoredAgentSummary
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserAnswer
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSource
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Completed
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Snapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableFallbackJsonTool
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryQuery
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryResult
import io.github.stream29.kodex.agentstorage.contract.InitialWindow
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.OpenWorkGroupSummary
import io.github.stream29.kodex.agentstorage.contract.PositionSpan
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.Target
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.WindowQuery
import io.github.stream29.kodex.agentturn.contract.ParkedStopLeasePrefix
import io.github.stream29.kodex.agentturn.contract.QueuedControlEntry
import io.github.stream29.kodex.agentturn.contract.RawControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnLease
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnRecoveryStatus
import io.github.stream29.kodex.agentturn.contract.TurnReleasePhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStopReason
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.contract.isParkedStopLease
import io.github.stream29.kodex.eventbus.contract.AgentControlSubmission
import io.github.stream29.kodex.eventbus.contract.AgentControlTargetPort
import io.github.stream29.kodex.eventbus.contract.TimelineHeadBus
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.rpc.models.AgentControlStopRequest
import io.github.stream29.kodex.rpc.models.AgentSnapshotQuery
import io.github.stream29.kodex.rpc.models.AgentSnapshotResult
import io.github.stream29.kodex.rpc.models.AgentStateValue
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.lang.reflect.Proxy
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

private inline fun <reified T> unusedSnapshotPort(): T = Proxy.newProxyInstance(
    T::class.java.classLoader,
    arrayOf(T::class.java),
) { _, method, _ -> error("Unexpected backend call: ${method.name}") } as T

private class SnapshotTestStorage(
    private val groups: List<List<IndexedAgentCommit>>,
    private val revertClock: RevertClock = RevertClock(0),
) : KodexAgentStorage {
    private val head = TimelineHead(revertClock, groups.size.toLong())
    var pendingSnapshotReadCount: Int = 0
        private set

    fun resetPendingSnapshotReadCount() {
        pendingSnapshotReadCount = 0
    }

    override suspend fun currentHead(): TimelineHead = head

    override suspend fun currentMainTrackFrontier(): MainTrackFrontier =
        MainTrackFrontier(revertClock, TurnClock(0), head.headIndex)

    private fun verify(expected: RevertClock?) {
        if (expected != null && expected != revertClock) {
            throw RevertClockMismatchException(expected, revertClock)
        }
    }

    private fun read(
        range: LongRange,
        types: Set<CommitType>,
        limit: Int,
        reverse: Boolean,
    ): List<IndexedAgentCommit> {
        if (types == setOf(CommitType.SnapshotPendingTools)) pendingSnapshotReadCount++
        if (range.isEmpty() || groups.isEmpty() || limit <= 0) return emptyList()
        val bounded = maxOf(1L, range.first)..minOf(groups.size.toLong(), range.last)
        if (bounded.isEmpty()) return emptyList()
        val indexes = if (reverse) bounded.reversed() else bounded
        val selected = indexes.asSequence()
            .map { index -> groups[(index - 1).toInt()].filter { it.commit.commitType in types } }
            .filter { it.isNotEmpty() }
            .take(limit)
            .toList()
        return (if (reverse) selected.asReversed() else selected).flatten()
    }

    override suspend fun countCommitsIn(
        range: LongRange,
        types: Set<CommitType>,
        expectedRevertClock: RevertClock?,
    ): Int {
        verify(expectedRevertClock)
        return read(range, types, Int.MAX_VALUE, reverse = false).size
    }

    override suspend fun getFirstCommitsIn(
        range: LongRange,
        types: Set<CommitType>,
        limit: Int,
        expectedRevertClock: RevertClock?,
    ): List<IndexedAgentCommit> {
        verify(expectedRevertClock)
        return read(range, types, limit, reverse = false)
    }

    override suspend fun getLastCommitsIn(
        range: LongRange,
        types: Set<CommitType>,
        limit: Int,
        expectedRevertClock: RevertClock?,
    ): List<IndexedAgentCommit> {
        verify(expectedRevertClock)
        return read(range, types, limit, reverse = true)
    }
}

val agentSnapshotCoreTest by testSuite {
    val root = AgentId(42)
    val timestamp = Instant.parse("2026-12-20T09:00:00Z")
    val settings = KodexAgentSettings(
        cwd = AgentCwd("local", "/repo"),
        runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses("openai", OpenAiModelId("gpt-5.4"))),
    )

    fun createOperations(
        groups: List<List<IndexedAgentCommit>>,
        durableState: AgentState,
        activeAgents: Set<AgentId>,
    ): AgentControlOperations {
        val snapshotStorage = SnapshotTestStorage(groups)
        val sessions = object : SessionApplicationService by unusedSnapshotPort<SessionApplicationService>() {
            override suspend fun getAgentRecord(agentId: AgentId): StoredAgent? =
                StoredAgent(root, root, null).takeIf { agentId == root }

            override suspend fun <T> withAgentReadSnapshot(
                agentId: AgentId,
                block: suspend AgentSnapshotReadScope.() -> T,
            ): T? {
                if (agentId != root) return null
                return object : AgentSnapshotReadScope {
                    override val storage: KodexAgentStorage = snapshotStorage

                    override suspend fun readNeighborhood(
                        agentId: AgentId,
                        includeChildren: Boolean,
                        activeAgentIds: Set<AgentId>,
                    ): AgentNeighborhood = AgentNeighborhood(
                        children = emptyList(),
                        parent = null,
                        selected = StoredAgentSummary(
                            identity = StoredAgent(root, root, null),
                            name = "Session",
                            cwd = settings.cwd,
                            providerConfig = settings.runner.providerConfig,
                            updatedAt = timestamp,
                            createdAt = timestamp,
                            state = durableState,
                        ),
                        selectedSessionLifecycle = SessionLifecycle.Active,
                    )
                }.block()
            }
        }
        val turnStore = object : TurnStore by unusedSnapshotPort<TurnStore>() {
            override suspend fun listActiveAgents(agentIds: Collection<AgentId>?): Set<AgentId> = activeAgents
        }
        return AgentControlOperations(
            sessions = sessions,
            turnStore = turnStore,
            controls = AgentControlSubmission(
                agents = unusedSnapshotPort<AgentControlTargetPort>(),
                store = turnStore,
            ),
            streaming = StreamingContentReader { _, _ -> error("Unexpected stream read") },
            invocations = InvocationVerifierPort { _, _ -> false },
        )
    }

    test("Open snapshot preserves canResume and canCompact when wrapping durable state in Running") {
        val groups = listOf(
            listOf(IndexedAgentCommit(1L, settings, timestamp, 0)),
            listOf(IndexedAgentCommit(2L, StableUserMessage(listOf(ContentItem.InputText("hello"))), timestamp, 0)),
        )
        val runningOpen = assertIs<AgentSnapshotResult.Open>(
            createOperations(groups, AgentState.UserMessage, activeAgents = setOf(root))
                .snapshot(root, AgentSnapshotQuery.Open(InitialWindow.Latest(16))),
        )
        assertEquals(AgentStateValue.Running(AgentStateValue.UserMessage), runningOpen.core.state.value)
        assertTrue(runningOpen.core.state.canResume)
        assertTrue(runningOpen.core.state.canCompact)
        assertEquals(emptyList(), runningOpen.core.state.pending)

        val idleOpen = assertIs<AgentSnapshotResult.Open>(
            createOperations(groups, AgentState.UserMessage, activeAgents = emptySet())
                .snapshot(root, AgentSnapshotQuery.Open(InitialWindow.Latest(16))),
        )
        assertEquals(AgentStateValue.UserMessage, idleOpen.core.state.value)
        assertTrue(idleOpen.core.state.canResume)
        assertTrue(idleOpen.core.state.canCompact)
    }

    test("Open and Core snapshots expose pending tools exclusively through state.pending and preserve capabilities") {
        val pendingTool = PendingAcpToolCall("call-1", "read")
        val pendingList = listOf(pendingTool)
        val groups = listOf(
            listOf(IndexedAgentCommit(1L, settings, timestamp, 0)),
            listOf(IndexedAgentCommit(2L, StableUserMessage(listOf(ContentItem.InputText("hello"))), timestamp, 0)),
            listOf(IndexedAgentCommit(3L, Snapshot.PendingTools(pendingList), timestamp, 0)),
        )
        val operations = createOperations(groups, AgentState.ToolPending(pendingList), activeAgents = setOf(root))

        val runningOpen = assertIs<AgentSnapshotResult.Open>(
            operations.snapshot(root, AgentSnapshotQuery.Open(InitialWindow.Latest(16))),
        )
        assertEquals(AgentStateValue.Running(AgentStateValue.ToolPending(pendingList)), runningOpen.core.state.value)
        assertEquals(pendingList, runningOpen.core.state.pending)
        assertTrue(runningOpen.core.state.canResume)
        assertFalse(runningOpen.core.state.canCompact)

        val core = assertIs<AgentSnapshotResult.Core>(
            operations.snapshot(root, AgentSnapshotQuery.Core(TimelineHead(RevertClock(0), 3L))),
        )
        assertEquals(AgentStateValue.ToolPending(pendingList), core.core.state.value)
        assertEquals(pendingList, core.core.state.pending)
        assertTrue(core.core.state.canResume)
        assertFalse(core.core.state.canCompact)
        assertNull(core.core.pendingSnapshotIndex)
    }

    test("Core and Open snapshots project pendingSnapshotIndex only for stoppable AwaitPending and exclude built-in and ACP native pending asks for both root and subagent") {
        val child = AgentId(43)
        val awaitItem = PendingAwait(
            callId = "aw-1",
            arguments = AwaitEventArguments("wait", 30, eventIds = listOf("agent:99:stopped:1")),
            timeoutAt = timestamp + 30.seconds,
        )
        val questions = RequestUserInputArgs(listOf(RequestUserInputQuestion("q1", "Next", "Proceed?")))
        val answer = AskUserAnswer(
            RequestUserInputResponse(mapOf("q1" to RequestUserInputAnswer(listOf("yes")))),
            timestamp + 5.seconds,
            RevertClock(0),
        )
        val pendingBuiltinAsk = AskUserEntry(AskId(1), questions, createdAt = timestamp, deliveryMode = AskUserDeliveryMode.SteerTurn)
        val pendingSyncAsk = AskUserEntry(AskId(2), questions, createdAt = timestamp, deliveryMode = AskUserDeliveryMode.SynchronousCli)
        val pendingAcpAsk = AskUserEntry(
            AskId(3),
            questions,
            createdAt = timestamp,
            deliveryMode = AskUserDeliveryMode.SteerTurn,
            source = AskUserSource.AcpNative("ext-1", "call-1"),
        )
        val answeredAsk = pendingBuiltinAsk.copy(answer = answer)

        fun createForAgent(
            agentId: AgentId,
            parentId: AgentId?,
            groups: List<List<IndexedAgentCommit>>,
            durableState: AgentState,
        ): AgentControlOperations {
            val snapshotStorage = SnapshotTestStorage(groups)
            val identity = StoredAgent(agentId, root, parentId)
            val sessions = object : SessionApplicationService by unusedSnapshotPort<SessionApplicationService>() {
                override suspend fun getAgentRecord(agentId: AgentId): StoredAgent? =
                    identity.takeIf { agentId == identity.agentId }

                override suspend fun <T> withAgentReadSnapshot(
                    agentId: AgentId,
                    block: suspend AgentSnapshotReadScope.() -> T,
                ): T? {
                    if (agentId != identity.agentId) return null
                    return object : AgentSnapshotReadScope {
                        override val storage: KodexAgentStorage = snapshotStorage

                        override suspend fun readNeighborhood(
                            agentId: AgentId,
                            includeChildren: Boolean,
                            activeAgentIds: Set<AgentId>,
                        ): AgentNeighborhood = AgentNeighborhood(
                            children = emptyList(),
                            parent = null,
                            selected = StoredAgentSummary(
                                identity = identity,
                                name = "Agent",
                                cwd = settings.cwd,
                                providerConfig = settings.runner.providerConfig,
                                updatedAt = timestamp,
                                createdAt = timestamp,
                                state = durableState,
                            ),
                            selectedSessionLifecycle = if (parentId == null) SessionLifecycle.Active else null,
                        )
                    }.block()
                }
            }
            val turnStore = object : TurnStore by unusedSnapshotPort<TurnStore>() {
                override suspend fun listActiveAgents(agentIds: Collection<AgentId>?): Set<AgentId> = emptySet()
            }
            return AgentControlOperations(
                sessions = sessions,
                turnStore = turnStore,
                controls = AgentControlSubmission(unusedSnapshotPort<AgentControlTargetPort>(), turnStore),
                streaming = StreamingContentReader { _, _ -> error("Unexpected stream read") },
                invocations = InvocationVerifierPort { _, _ -> false },
            )
        }

        // 1. Root & subagent in pure AwaitPending (no pending asks) -> pendingSnapshotIndex == 3L.
        val awaitGroups = listOf(
            listOf(IndexedAgentCommit(1L, settings, timestamp, 0)),
            listOf(IndexedAgentCommit(2L, StableUserMessage(listOf(ContentItem.InputText("wait"))), timestamp, 0)),
            listOf(IndexedAgentCommit(3L, Snapshot.PendingTools(listOf(awaitItem)), timestamp, 0)),
        )
        val rootOps = createForAgent(root, null, awaitGroups, AgentState.AwaitPending(listOf(awaitItem)))
        assertEquals(
            3L,
            assertIs<AgentSnapshotResult.Core>(rootOps.snapshot(root, AgentSnapshotQuery.Core(TimelineHead(RevertClock(0), 3L))))
                .core.pendingSnapshotIndex,
        )
        assertEquals(
            3L,
            assertIs<AgentSnapshotResult.Open>(rootOps.snapshot(root, AgentSnapshotQuery.Open(InitialWindow.Latest(16))))
                .core.pendingSnapshotIndex,
        )
        val subOps = createForAgent(child, root, awaitGroups, AgentState.AwaitPending(listOf(awaitItem)))
        val subCore = assertIs<AgentSnapshotResult.Core>(
            subOps.snapshot(child, AgentSnapshotQuery.Core(TimelineHead(RevertClock(0), 3L))),
        ).core
        assertNull(subCore.ask)
        assertEquals(3L, subCore.pendingSnapshotIndex)

        // 2. Pending built-in (SteerTurn / SynchronousCli) & ACP native AskUser exclude BOTH root and subagent.
        for (ask in listOf(pendingBuiltinAsk, pendingSyncAsk, pendingAcpAsk)) {
            val askGroups = awaitGroups + listOf(listOf(IndexedAgentCommit(4L, Snapshot.AskUser(listOf(ask)), timestamp, 0)))
            val rootWithAsk = createForAgent(root, null, askGroups, AgentState.AwaitPending(listOf(awaitItem)))
            assertNull(
                assertIs<AgentSnapshotResult.Core>(
                    rootWithAsk.snapshot(root, AgentSnapshotQuery.Core(TimelineHead(RevertClock(0), 4L))),
                ).core.pendingSnapshotIndex,
            )
            val subWithAsk = createForAgent(child, root, askGroups, AgentState.AwaitPending(listOf(awaitItem)))
            val subAskCore = assertIs<AgentSnapshotResult.Core>(
                subWithAsk.snapshot(child, AgentSnapshotQuery.Core(TimelineHead(RevertClock(0), 4L))),
            ).core
            assertNull(subAskCore.ask)
            assertNull(subAskCore.pendingSnapshotIndex)
        }

        // 3. Answered AskUser restores stoppable pendingSnapshotIndex.
        val answeredGroups = awaitGroups + listOf(listOf(IndexedAgentCommit(4L, Snapshot.AskUser(listOf(answeredAsk)), timestamp, 0)))
        val rootAnswered = createForAgent(root, null, answeredGroups, AgentState.AwaitPending(listOf(awaitItem)))
        assertEquals(
            3L,
            assertIs<AgentSnapshotResult.Core>(
                rootAnswered.snapshot(root, AgentSnapshotQuery.Core(TimelineHead(RevertClock(0), 4L))),
            ).core.pendingSnapshotIndex,
        )

        // 4. Synthetic PendingTools covered by Completed.Success at >= pendingIndex -> null.
        val coveredGroups = awaitGroups + listOf(listOf(IndexedAgentCommit(4L, Completed.Success, timestamp, 0)))
        val coveredOps = createForAgent(root, null, coveredGroups, AgentState.Completed.Success)
        assertNull(
            assertIs<AgentSnapshotResult.Core>(
                coveredOps.snapshot(root, AgentSnapshotQuery.Core(TimelineHead(RevertClock(0), 4L))),
            ).core.pendingSnapshotIndex,
        )
    }

    test("AgentControlOperations.stop routes Live, legacy all-null, and Parked targets with NonCancellable release protection") {
        val awaitItem = PendingAwait(
            callId = "aw-stop",
            arguments = AwaitEventArguments("wait", 30),
            timeoutAt = timestamp + 30.seconds,
        )
        val awaitGroups = listOf(
            listOf(IndexedAgentCommit(1L, settings, timestamp, 0)),
            listOf(IndexedAgentCommit(2L, StableUserMessage(listOf(ContentItem.InputText("go"))), timestamp, 0)),
            listOf(IndexedAgentCommit(3L, Snapshot.PendingTools(listOf(awaitItem)), timestamp, 0)),
        )
        val completedGroups = listOf(
            listOf(IndexedAgentCommit(1L, settings, timestamp, 0)),
            listOf(IndexedAgentCommit(2L, Completed.Success, timestamp, 0)),
        )
        val toolPendingGroups = listOf(
            listOf(IndexedAgentCommit(1L, settings, timestamp, 0)),
            listOf(IndexedAgentCommit(2L, Snapshot.PendingTools(listOf(PendingAcpToolCall("c1", "read"))), timestamp, 0)),
        )
        val questions = RequestUserInputArgs(listOf(RequestUserInputQuestion("q1", "Confirm", "Continue?")))
        val pendingAcpAsk = AskUserEntry(
            AskId(1),
            questions,
            createdAt = timestamp,
            deliveryMode = AskUserDeliveryMode.SteerTurn,
            source = AskUserSource.AcpNative("ext-1", "call-1"),
        )
        val askGroups = awaitGroups + listOf(listOf(IndexedAgentCommit(4L, Snapshot.AskUser(listOf(pendingAcpAsk)), timestamp, 0)))

        var currentGroups = awaitGroups
        var currentEpoch = RevertClock(2L)
        var currentTurnClock = TurnClock(5L)
        var settleHandler: suspend (RevertClock, Long, TurnClock) -> Long? = { _, _, _ -> 4L }
        var acquireHandler: suspend (AgentId, TurnLeaseId) -> TurnLease? = { _, id ->
            assertTrue(id.isParkedStopLease())
            assertTrue(id.value.startsWith(ParkedStopLeasePrefix))
            TurnLease(id, deadlineEpochMs = 10_000L, ttlMs = 5_000L)
        }
        var releaseHandler: suspend (AgentId, TurnLeaseId) -> TurnReleasePhase = { _, _ -> TurnReleasePhase.Active }
        val signalCancelCalls = mutableListOf<Pair<TurnLeaseId?, TurnStopReason>>()
        var signalCancelResult = StopResult.Requested
        var recoveryStatus = TurnRecoveryStatus(null, null, false)
        var rawControls = RawControlsSnapshot(0L, emptyList())
        val acquiredLeases = mutableListOf<TurnLeaseId>()
        val releasedLeases = mutableListOf<TurnLeaseId>()
        val publishedHeads = mutableListOf<TimelineHead>()

        val backingStorage = object : MutableKodexAgentStorage by unusedSnapshotPort<MutableKodexAgentStorage>() {
            private fun snapshotView() = SnapshotTestStorage(currentGroups, currentEpoch)
            override suspend fun currentHead(): TimelineHead = snapshotView().currentHead()
            override suspend fun currentMainTrackFrontier(): MainTrackFrontier =
                MainTrackFrontier(currentEpoch, currentTurnClock, currentGroups.size.toLong())
            override suspend fun getLastCommitsIn(
                range: LongRange,
                types: Set<CommitType>,
                limit: Int,
                expectedRevertClock: RevertClock?,
            ): List<IndexedAgentCommit> = snapshotView().getLastCommitsIn(range, types, limit, expectedRevertClock)
            override suspend fun settleParkedAwaitStopIfAt(
                epoch: RevertClock,
                pendingSnapshotIndex: Long,
                expectedTurnClock: TurnClock,
            ): Long? = settleHandler(epoch, pendingSnapshotIndex, expectedTurnClock)
        }

        val sessions = object : SessionApplicationService by unusedSnapshotPort<SessionApplicationService>() {
            override suspend fun getAgentRecord(agentId: AgentId): StoredAgent? =
                StoredAgent(root, root, null).takeIf { agentId == root }
            override suspend fun getAgentStorage(agentId: AgentId): KodexAgentStorage? =
                backingStorage.takeIf { agentId == root }
        }
        val turnStore = object : TurnStore by unusedSnapshotPort<TurnStore>() {
            override suspend fun signalCancel(
                agentId: AgentId,
                expectedLeaseId: TurnLeaseId?,
                reason: TurnStopReason,
            ): StopResult {
                signalCancelCalls += expectedLeaseId to reason
                return signalCancelResult
            }
            override suspend fun acquireParkedStopLease(agentId: AgentId, leaseId: TurnLeaseId): TurnLease? {
                acquiredLeases += leaseId
                return acquireHandler(agentId, leaseId)
            }
            override suspend fun releaseAndWake(
                agentId: AgentId,
                leaseId: TurnLeaseId,
                stopSettled: Boolean,
                wakeEvenIfIdle: Boolean,
            ): TurnReleasePhase {
                releasedLeases += leaseId
                return releaseHandler(agentId, leaseId)
            }
            override suspend fun inspectTurnRecoveryState(agentId: AgentId): TurnRecoveryStatus = recoveryStatus
            override suspend fun listRawControlsWithVersion(agentId: AgentId): RawControlsSnapshot = rawControls
        }
        val headBus = object : TimelineHeadBus {
            override suspend fun publishHead(agentId: AgentId, head: TimelineHead) {
                publishedHeads += head
            }
            override fun subscribeHead(agentId: AgentId): Flow<TimelineHead> = emptyFlow()
        }
        val controlTargets = object : AgentControlTargetPort {
            override suspend fun exists(agentId: AgentId): Boolean = agentId == root
            override suspend fun currentRevertClock(agentId: AgentId): RevertClock? = currentEpoch
        }
        val operations = AgentControlOperations(
            sessions = sessions,
            turnStore = turnStore,
            controls = AgentControlSubmission(controlTargets, turnStore),
            streaming = StreamingContentReader { _, _ -> error("Unexpected stream read") },
            invocations = InvocationVerifierPort { _, _ -> false },
            headBus = headBus,
        )

        // 1. Live target routes to signalCancel without acquiring parked lease.
        val liveLease = TurnLeaseId("live-1")
        assertEquals(StopResult.Requested, operations.stop(root, AgentControlStopRequest(expectedLeaseId = liveLease)))
        assertEquals(listOf<Pair<TurnLeaseId?, TurnStopReason>>(liveLease to TurnStopReason.Cancelled), signalCancelCalls)
        assertTrue(acquiredLeases.isEmpty())

        // 2. Legacy all-null target routes to signalCancel(null) and NEVER auto-converts to parked stop.
        signalCancelCalls.clear()
        signalCancelResult = StopResult.NoActiveLease
        assertEquals(StopResult.NoActiveLease, operations.stop(root, AgentControlStopRequest()))
        assertEquals(listOf<Pair<TurnLeaseId?, TurnStopReason>>(null to TurnStopReason.Cancelled), signalCancelCalls)
        assertTrue(acquiredLeases.isEmpty())

        // 3. Parked happy path: acquires parked-stop lease, settles, publishes head, releases lease.
        var settledArgs: Triple<RevertClock, Long, TurnClock>? = null
        settleHandler = { epoch, pendingIdx, turnClock ->
            settledArgs = Triple(epoch, pendingIdx, turnClock)
            4L
        }
        assertEquals(
            StopResult.SettledParked,
            operations.stop(root, AgentControlStopRequest(epoch = RevertClock(2L), pendingSnapshotIndex = 3L)),
        )
        assertEquals(Triple(RevertClock(2L), 3L, TurnClock(5L)), settledArgs)
        assertEquals(listOf(TimelineHead(RevertClock(2L), 4L)), publishedHeads)
        assertEquals(acquiredLeases, releasedLeases)

        // 4. Release failure after committed settlement must NOT mask SettledParked.
        publishedHeads.clear()
        releaseHandler = { _, _ -> error("redis hiccup") }
        assertEquals(
            StopResult.SettledParked,
            operations.stop(root, AgentControlStopRequest(epoch = RevertClock(2L), pendingSnapshotIndex = 3L)),
        )
        assertEquals(listOf(TimelineHead(RevertClock(2L), 4L)), publishedHeads)
        assertEquals(acquiredLeases.size, releasedLeases.size)

        // 5. Settlement error still runs NonCancellable releaseAndWake and propagates original error.
        releaseHandler = { _, _ -> TurnReleasePhase.Active }
        settleHandler = { _, _, _ -> throw IllegalStateException("pg write failed") }
        val thrown = assertFailsWith<IllegalStateException> {
            operations.stop(root, AgentControlStopRequest(epoch = RevertClock(2L), pendingSnapshotIndex = 3L))
        }
        assertEquals("pg write failed", thrown.message)
        assertEquals(acquiredLeases.size, releasedLeases.size)

        // 6. acquireParkedStopLease == null with live turn or queued work -> TargetChanged.
        acquireHandler = { _, _ -> null }
        recoveryStatus = TurnRecoveryStatus(TurnState.Active(TurnLeaseId("live-2"), TurnClock(6L), TurnPhase.Running), null, false)
        assertEquals(
            StopResult.TargetChanged,
            operations.stop(root, AgentControlStopRequest(epoch = RevertClock(2L), pendingSnapshotIndex = 3L)),
        )
        recoveryStatus = TurnRecoveryStatus(null, null, false)
        rawControls = RawControlsSnapshot(
            1L,
            listOf(QueuedControlEntry.Valid("raw", 0, TurnControl.Resume("r1", RevertClock(2L)))),
        )
        assertEquals(
            StopResult.TargetChanged,
            operations.stop(root, AgentControlStopRequest(epoch = RevertClock(2L), pendingSnapshotIndex = 3L)),
        )
        rawControls = RawControlsSnapshot(1L, emptyList())

        // 7. settleParkedAwaitStopIfAt == null classifies epoch/index/ToolPending -> TargetChanged, Completed/AskUser -> NoActiveWork.
        acquireHandler = { _, id -> TurnLease(id, deadlineEpochMs = 10_000L, ttlMs = 5_000L) }
        settleHandler = { _, _, _ -> null }

        currentGroups = completedGroups
        assertEquals(
            StopResult.NoActiveWork,
            operations.stop(root, AgentControlStopRequest(epoch = RevertClock(2L), pendingSnapshotIndex = 3L)),
        )
        currentGroups = askGroups
        assertEquals(
            StopResult.NoActiveWork,
            operations.stop(root, AgentControlStopRequest(epoch = RevertClock(2L), pendingSnapshotIndex = 3L)),
        )
        currentGroups = toolPendingGroups
        assertEquals(
            StopResult.TargetChanged,
            operations.stop(root, AgentControlStopRequest(epoch = RevertClock(2L), pendingSnapshotIndex = 3L)),
        )
        currentGroups = awaitGroups
        assertEquals(
            StopResult.TargetChanged,
            operations.stop(root, AgentControlStopRequest(epoch = RevertClock(2L), pendingSnapshotIndex = 2L)),
        )
        currentGroups = completedGroups
        currentEpoch = RevertClock(3L)
        assertEquals(
            StopResult.TargetChanged,
            operations.stop(root, AgentControlStopRequest(epoch = RevertClock(2L), pendingSnapshotIndex = 3L)),
        )
    }

    test("Open snapshot reuses core pending count without duplicate pending query and history window queries same-head pending") {
        fun completedTool(callId: String) = StableFallbackJsonTool(
            callId = callId,
            name = "tool_$callId",
            arguments = JsonObject(emptyMap()),
            result = JsonPrimitive("ok"),
            success = true,
        )

        val p1 = PendingAcpToolCall("call-1", "read")
        val p2 = PendingAcpToolCall("call-2", "write")
        val pendingGroups = listOf(
            listOf(IndexedAgentCommit(1L, settings, timestamp, 0)),
            listOf(IndexedAgentCommit(2L, StableUserMessage(listOf(ContentItem.InputText("go"))), timestamp + 1.seconds, 0)),
            listOf(IndexedAgentCommit(3L, completedTool("t1"), timestamp + 3.seconds, 0)),
            listOf(IndexedAgentCommit(4L, completedTool("t2"), timestamp + 5.seconds, 0)),
            listOf(IndexedAgentCommit(5L, Snapshot.PendingTools(listOf(p1, p2)), timestamp + 6.seconds, 0)),
        )
        val pendingStorage = SnapshotTestStorage(pendingGroups)
        fun createWithStorage(
            storage: SnapshotTestStorage,
            durableState: AgentState,
        ): AgentControlOperations {
            val sessions = object : SessionApplicationService by unusedSnapshotPort<SessionApplicationService>() {
                override suspend fun getAgentRecord(agentId: AgentId): StoredAgent? =
                    StoredAgent(root, root, null).takeIf { agentId == root }

                override suspend fun <T> withAgentReadSnapshot(
                    agentId: AgentId,
                    block: suspend AgentSnapshotReadScope.() -> T,
                ): T? {
                    if (agentId != root) return null
                    return object : AgentSnapshotReadScope {
                        override val storage: KodexAgentStorage = storage

                        override suspend fun readNeighborhood(
                            agentId: AgentId,
                            includeChildren: Boolean,
                            activeAgentIds: Set<AgentId>,
                        ): AgentNeighborhood = AgentNeighborhood(
                            children = emptyList(),
                            parent = null,
                            selected = StoredAgentSummary(
                                identity = StoredAgent(root, root, null),
                                name = "Session",
                                cwd = settings.cwd,
                                providerConfig = settings.runner.providerConfig,
                                updatedAt = timestamp,
                                createdAt = timestamp,
                                state = durableState,
                            ),
                            selectedSessionLifecycle = SessionLifecycle.Active,
                        )
                    }.block()
                }
            }
            val turnStore = object : TurnStore by unusedSnapshotPort<TurnStore>() {
                override suspend fun listActiveAgents(agentIds: Collection<AgentId>?): Set<AgentId> = setOf(root)
            }
            return AgentControlOperations(
                sessions = sessions,
                turnStore = turnStore,
                controls = AgentControlSubmission(unusedSnapshotPort<AgentControlTargetPort>(), turnStore),
                streaming = StreamingContentReader { _, _ -> error("Unexpected stream read") },
                invocations = InvocationVerifierPort { _, _ -> false },
            )
        }

        val pendingOps = createWithStorage(pendingStorage, AgentState.ToolPending(listOf(p1, p2)))
        pendingStorage.resetPendingSnapshotReadCount()
        val openResult = assertIs<AgentSnapshotResult.Open>(
            pendingOps.snapshot(root, AgentSnapshotQuery.Open(InitialWindow.Latest(16))),
        )
        assertEquals(
            1,
            pendingStorage.pendingSnapshotReadCount,
            "AgentSnapshotQuery.Open must reuse core.state.pending.size without re-querying Snapshot.PendingTools.",
        )
        assertEquals(2, openResult.core.state.pending.size)
        assertEquals(2, openResult.window.openBoundary.openPendingCount)
        assertEquals(
            OpenWorkGroupSummary(
                positionRange = PositionSpan(HistoryPosition(3L, 0), HistoryPosition(4L, 0)),
                itemCount = 2,
                progressNoteCount = 0,
                elapsed = 4.seconds,
            ),
            openResult.window.openBoundary.openWorkGroupSummary,
        )

        // Subsequent history Window queries read effective pending at their requested head.
        val settledGroups = pendingGroups + listOf(
            listOf(
                IndexedAgentCommit(6L, completedTool("t3"), timestamp + 8.seconds, 0),
                IndexedAgentCommit(6L, Snapshot.PendingTools(emptyList()), timestamp + 8.seconds, 1),
            ),
        )
        val settledStorage = SnapshotTestStorage(settledGroups)
        val settledOps = createWithStorage(settledStorage, AgentState.ToolCompleted)
        val head5 = TimelineHead(RevertClock(0), 5L)
        val head6 = TimelineHead(RevertClock(0), 6L)

        settledStorage.resetPendingSnapshotReadCount()
        val latestAt6 = assertIs<AgentHistoryResult.Window>(
            settledOps.history(root, AgentHistoryQuery.Window(InitialWindow.Latest(16))),
        )
        assertEquals(1, settledStorage.pendingSnapshotReadCount)
        assertEquals(0, latestAt6.window.openBoundary.openPendingCount)
        assertEquals(3, latestAt6.window.openBoundary.openWorkGroupSummary?.itemCount)

        val olderAt5 = assertIs<AgentHistoryResult.Window>(
            settledOps.history(root, AgentHistoryQuery.Window(WindowQuery.Older(head5, beforeInclusive = 5L, size = 16))),
        )
        assertEquals(2, olderAt5.window.openBoundary.openPendingCount)
        assertEquals(2, olderAt5.window.openBoundary.openWorkGroupSummary?.itemCount)

        val tailAt6 = assertIs<AgentHistoryResult.Window>(
            settledOps.history(root, AgentHistoryQuery.Window(WindowQuery.Tail(head6, newestLoaded = 4L, size = 16))),
        )
        assertEquals(0, tailAt6.window.openBoundary.openPendingCount)
        assertEquals(3, tailAt6.window.openBoundary.openWorkGroupSummary?.itemCount)

        val newerAt5 = assertIs<AgentHistoryResult.Window>(
            settledOps.history(root, AgentHistoryQuery.Window(WindowQuery.Newer(head5, afterExclusive = 2L, size = 16))),
        )
        assertEquals(2, newerAt5.window.openBoundary.openPendingCount)
        assertEquals(2, newerAt5.window.openBoundary.openWorkGroupSummary?.itemCount)

        val aroundAt6 = assertIs<AgentHistoryResult.Window>(
            settledOps.history(
                root,
                AgentHistoryQuery.Window(
                    InitialWindow.Around(head6.revertClock, Target.ByRow(2L, 0, exactAnchor = true), olderSize = 8, newerSize = 8),
                ),
            ),
        )
        assertEquals(0, aroundAt6.window.openBoundary.openPendingCount)
        assertEquals(3, aroundAt6.window.openBoundary.openWorkGroupSummary?.itemCount)
    }
}
