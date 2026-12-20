package io.github.stream29.kodex.agentsession

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentsession.contract.AgentNeighborhood
import io.github.stream29.kodex.agentsession.contract.AgentSnapshotReadScope
import io.github.stream29.kodex.agentsession.contract.SessionApplicationService
import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentsession.contract.StoredAgentSummary
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Snapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAcpToolCall
import io.github.stream29.kodex.agentstorage.contract.InitialWindow
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.eventbus.contract.AgentControlSubmission
import io.github.stream29.kodex.eventbus.contract.AgentControlTargetPort
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.rpc.models.AgentSnapshotQuery
import io.github.stream29.kodex.rpc.models.AgentSnapshotResult
import io.github.stream29.kodex.rpc.models.AgentStateValue
import java.lang.reflect.Proxy
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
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
    }
}
