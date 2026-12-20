package io.github.stream29.kodex.agentruntime.impl

import io.github.stream29.kodex.eventbus.contract.*

import io.github.stream29.kodex.agentstorage.cleanmodels.AwaitTimeoutAnchor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Completed
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Continuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.contract.getCommitExact

import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.modelcatalog.ProviderCatalogConfig
import io.github.stream29.kodex.utils.testmodeldsl.stateMachineSuite
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentruntime.contract.AgentRuntime
import io.github.stream29.kodex.agentruntime.contract.AcpBridgeKey
import io.github.stream29.kodex.agentruntime.contract.AcpBridgeRegistry
import io.github.stream29.kodex.agentruntime.contract.ExecutionReconfigureHooks
import io.github.stream29.kodex.agentstate.contract.AgentContextPrefixSource
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.ProviderHost
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstate.contract.ResponsesExplicitFields
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRejection
import io.github.stream29.kodex.agentstate.contract.getStateAt
import io.github.stream29.kodex.agentstate.impl.ResponsesLlmProvider
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ManualCompactionResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ResumeReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Completed.Failure
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Resume
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwaitEventResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePlanUpdate
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePlanUpdateResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminalResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.TurnAbortReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Snapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Work
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingPlanUpdate
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolDraft
import io.github.stream29.kodex.agentstorage.contract.MainTrackCommitIndex
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.contract.getPendingToolsAtOrNull
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.ControlDeduplicationScope
import io.github.stream29.kodex.agentturn.contract.ControlSelection
import io.github.stream29.kodex.agentturn.contract.PeekedControlEntry
import io.github.stream29.kodex.agentturn.contract.QueuedControlEntry
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent.RunnerPatch.ResponsesPatch
import io.github.stream29.kodex.agentturn.contract.TurnAlreadyActiveException
import io.github.stream29.kodex.agentturn.contract.TurnCancellingException
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStopReason
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.openai.CompactionPhase
import io.github.stream29.kodex.openai.CompactionReason
import io.github.stream29.kodex.openai.CompactionTrigger
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.FreeformTool
import io.github.stream29.kodex.openai.FreeformToolFormat
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.PlanItemArg
import io.github.stream29.kodex.openai.StepStatus
import io.github.stream29.kodex.openai.ToolSpec
import io.github.stream29.kodex.openai.UpdatePlanArgs
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.agentstate.test.OfflineModelClient
import io.github.stream29.kodex.openai.modelcatalog.OpenAiModelCatalogStore
import io.github.stream29.kodex.openai.modelcatalog.ownedProviderModelCatalog
import io.github.stream29.kodex.tool.contract.Tool
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalClient
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalOutput
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalProcessSession
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalStart
import io.github.stream29.kodex.tool.spawnterminal.TerminalExecutionStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.time.Duration.Companion.seconds
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlin.time.Clock
import kotlin.time.Instant
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

private val defaultTurnRunnerSeeds: List<Long> = (1L..100L).toList()

val turnRunnerSafepointStateMachineTest by testSuite {
    val infra = testFixture {
        val scope = CoroutineScope(SupervisorJob())
        val client = OfflineModelClient
        val catalog = scope.ownedProviderModelCatalog(client, config = ProviderCatalogConfig("test", ProviderTarget("https://example.invalid", "test-token")))
        SharedTestInfra(scope, client, catalog)
    } closeWith {
        catalog.close()
        scope.cancel()
    }

    test("model commit rejects Cancelling before entry and finishes a write already in progress") {
        coroutineScope {
            val memory = InMemoryKodexAgentStorage(testSettings, testAgent)
            val frontier = memory.beginTurn().second
            val lease = TurnLeaseId("commit")
            var phase: TurnPhase = TurnPhase.Cancelling()
            val store = object : TurnStore by InMemoryTurnStore(nowMs = { 0L }) {
                override suspend fun getTurnState(agentId: AgentId) = TurnState.Active(lease, frontier.turnClock, phase)
            }
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val storage = object : MutableKodexAgentStorage by memory {
                override suspend fun commitIfAt(
                    revertClock: RevertClock, turnClock: TurnClock, mainTrackIndex: MainTrackCommitIndex?,
                    commits: List<AgentCommit>, timestamp: Instant, replayThrough: Long?, expectedLeaseId: String?,
                    pendingDrafts: List<PendingToolDraft>?, sourceEventIds: Map<Int, String>,
                    expectedPending: List<PendingRecord>?,
                ): Long {
                    entered.complete(Unit)
                    release.await()
                    return memory.commitIfAt(
                        revertClock, turnClock, mainTrackIndex, commits, timestamp, replayThrough,
                        expectedLeaseId, pendingDrafts, sourceEventIds, expectedPending,
                    )
                }
            }
            val batch = listOf(LlmRequestMeta.Response(1, 1, 1))
            val worker = launch {
                val host = RuntimeProviderHost(
                    storage, store, testAgent, lease, frontier, currentCoroutineContext().job,
                    ControlsMirror(store, testAgent, lease), Clock.System, streamPublisher = null,
                )
                assertFailsWith<TurnStopRequested> { host.commitModelResponse(frontier, batch) }
                assertFalse(entered.isCompleted)
                phase = TurnPhase.Running
                host.commitModelResponse(frontier, batch)
            }
            entered.await()
            worker.cancel()
            release.complete(Unit)
            worker.join()
            assertEquals(batch.single(), memory.getCommitsIn(
                1L..Long.MAX_VALUE, setOf(CommitType.LogProviderRequest),
            ).single().commit)
        }
    }

    test("throw during sampling settles the active lease as failed, not cancelled") {
        val reason = TurnStopReason.Failed("stop this run")
        val sut = createTurnRunnerSut(infra(), reason)
        try {
            sut.apply(TurnRunnerAction.EnqueueSteer("start"))
            sut.apply(TurnRunnerAction.Drain(cancelPoint = CancelPoint.DuringSample))
            assertEquals(StepOutcome.Cancelled, sut.lastOutcome)
            sut.assertFailedStop(reason.message)
        } finally {
            sut.close()
        }
    }

    test("ACP timeout observes occurrence before removing listeners and uses the outbox identity") {
        val operations = mutableListOf<String>()
        val payload = DynamicEventRecordPayload(authScope = DynamicEventAuthScope(),
            body = DynamicEventBody.AgentStopped(AgentId(42), TurnClock(1L)))
        var occurred = true
        val ledger = object : EventLedger {
            override fun read(eventId: String): PendingEvent? {
                operations += "read:$eventId"
                return if (occurred && eventId == "b") PendingEvent(eventId, payload = payload, deadline = Instant.DISTANT_FUTURE) else null
            }
            override fun unlisten(eventId: String, agentId: AgentId) { operations += "remove:$eventId" }
            override fun listen(eventId: String, agentId: AgentId): DynamicEventRecordPayload? = error("Unexpected listen")
            override fun emit(eventId: String, payload: DynamicEventRecordPayload, now: Instant): Boolean = error("Unexpected emit")
            override fun resetCompletion(agentId: AgentId): Unit = error("Unexpected reset")
            override fun gc(now: Instant): Int = error("Unexpected GC")
            override fun enqueueDirectWakeup(agentId: AgentId, command: TurnControl, createdAt: Instant?): Unit = error("Unexpected wakeup")
        }
        val ids = listOf("b", "a", "b")
        val delivered = ledger.resolveAcpEvents(testAgent, ids)
        assertEquals(mapOf("event:b:$testAgent" to payload.toObservedSteerable("b")), delivered)
        assertEquals(listOf("read:a", "read:b"), operations)
        occurred = false
        operations.clear()
        assertEquals(emptyMap(), ledger.resolveAcpEvents(testAgent, ids))
        assertEquals(listOf("read:a", "read:b", "remove:a", "remove:b", "read:a", "read:b"), operations)
    }

    test("resolveAcpEvents uses deliveryCommandId for SubagentCompleted while preserving public wait addresses") {
        val child = AgentId(42)
        val observer = AgentId(202)
        val completedId = DynamicEventId.Completed(child).encode()
        val withSource = DynamicEventRecordPayload(
            ownerAgentId = testAgent,
            authScope = DynamicEventAuthScope(rootAgentId = testAgent, agentId = child, parentAgentId = testAgent),
            body = DynamicEventBody.SubagentCompleted(
                childAgentId = child,
                parentAgentId = testAgent,
                outcome = AgentCompletionOutcome.Success,
                sourceEventId = "completion-commit:77",
            ),
        )
        val withoutSource = withSource.copy(
            body = (withSource.body as DynamicEventBody.SubagentCompleted).copy(sourceEventId = null),
        )
        var currentPayload = withSource
        val ledger = object : EventLedger {
            override fun read(eventId: String): PendingEvent? =
                if (eventId == completedId) PendingEvent(eventId, payload = currentPayload, deadline = Instant.DISTANT_FUTURE) else null
            override fun unlisten(eventId: String, agentId: AgentId) = error("Unexpected unlisten")
            override fun listen(eventId: String, agentId: AgentId): DynamicEventRecordPayload? = error("Unexpected listen")
            override fun emit(eventId: String, payload: DynamicEventRecordPayload, now: Instant): Boolean = error("Unexpected emit")
            override fun resetCompletion(agentId: AgentId) = error("Unexpected reset")
            override fun gc(now: Instant): Int = error("Unexpected GC")
            override fun enqueueDirectWakeup(agentId: AgentId, command: TurnControl, createdAt: Instant?) = error("Unexpected wakeup")
        }

        val ownerResult = ledger.resolveAcpEvents(testAgent, listOf(completedId))
        val ownerCommit = assertIs<StableSubagentCompletedEvent>(ownerResult["event:completion-commit:77:$testAgent"])
        assertEquals(completedId, ownerCommit.completionEventId)
        assertEquals(1, ownerResult.size)

        val observerResult = ledger.resolveAcpEvents(observer, listOf(completedId))
        val observed = assertIs<Work.Event.DynamicEventObserved>(observerResult["event:completion-commit:77:$observer"])
        assertEquals(completedId, observed.eventId)
        assertEquals(1, observerResult.size)

        currentPayload = withoutSource
        val fallbackResult = ledger.resolveAcpEvents(testAgent, listOf(completedId))
        assertIs<StableSubagentCompletedEvent>(fallbackResult["event:$completedId:$testAgent"])
        assertEquals(1, fallbackResult.size)
    }

    test("TurnStore keeps PayloadConflict for same key with different payload while accepting distinct per-commit completion keys") {
        val child = AgentId(42)
        val completedId = DynamicEventId.Completed(child).encode()
        InMemoryTurnStore(nowMs = { 1_000L }).use { store ->
            val failureSteer = TurnControl.Steer(
                commandId = "event:$completedId:$testAgent",
                events = listOf(StableSubagentCompletedEvent(child, AgentCompletionOutcome.Failure, "err", completedId)),
                sourceEventId = "event:$completedId:$testAgent",
                ownerAgentId = testAgent,
            )
            val conflictingSuccessSteer = TurnControl.Steer(
                commandId = "event:$completedId:$testAgent",
                events = listOf(StableSubagentCompletedEvent(child, AgentCompletionOutcome.Success, null, completedId)),
                sourceEventId = "event:$completedId:$testAgent",
                ownerAgentId = testAgent,
            )
            assertEquals(ControlAdmission.Accepted, store.enqueueControl(testAgent, failureSteer, ControlDeduplicationScope.System))
            assertEquals(ControlAdmission.AlreadyAccepted, store.enqueueControl(testAgent, failureSteer, ControlDeduplicationScope.System))
            assertEquals(ControlAdmission.PayloadConflict, store.enqueueControl(testAgent, conflictingSuccessSteer, ControlDeduplicationScope.System))

            val commit1 = failureSteer.copy(commandId = "event:completion-commit:101:$testAgent", sourceEventId = "event:completion-commit:101:$testAgent")
            val commit2 = conflictingSuccessSteer.copy(commandId = "event:completion-commit:102:$testAgent", sourceEventId = "event:completion-commit:102:$testAgent")
            val commit3 = conflictingSuccessSteer.copy(commandId = "event:completion-commit:103:$testAgent", sourceEventId = "event:completion-commit:103:$testAgent")
            assertEquals(ControlAdmission.Accepted, store.enqueueControl(testAgent, commit1, ControlDeduplicationScope.System))
            assertEquals(ControlAdmission.Accepted, store.enqueueControl(testAgent, commit2, ControlDeduplicationScope.System))
            assertEquals(ControlAdmission.Accepted, store.enqueueControl(testAgent, commit3, ControlDeduplicationScope.System))
        }
    }

    test("unacked completion steer whose source_event_id is already committed only republishes head and acks without duplicating body") {
        val child = AgentId(42)
        val completedId = DynamicEventId.Completed(child).encode()
        val sourceId = "event:completion-commit:55:$testAgent"
        val completionEvent = StableSubagentCompletedEvent(child, AgentCompletionOutcome.Success, null, completedId)
        val storage = InMemoryKodexAgentStorage(testSettings, testAgent)
        val (_, frontier) = storage.beginTurn()
        storage.commitIfAt(
            frontier.revertClock,
            frontier.turnClock,
            frontier.mainTrackIndex,
            listOf(completionEvent, Completed.Success),
            sourceEventIds = mapOf(0 to sourceId),
        )
        assertTrue(storage.stopTurn(frontier.turnClock))
        val committedHead = storage.currentHead()

        val publishedHeads = mutableListOf<TimelineHead>()
        var providerCalls = 0
        InMemoryTurnStore(nowMs = { 1_000L }).use { raw ->
            val store = object : TurnStore by raw {
                override suspend fun publishHead(agentId: AgentId, head: TimelineHead) {
                    publishedHeads += head
                    raw.publishHead(agentId, head)
                }
            }
            val unackedSteer = TurnControl.Steer(
                commandId = sourceId,
                events = listOf(completionEvent),
                sourceEventId = sourceId,
                ownerAgentId = testAgent,
            )
            assertEquals(ControlAdmission.Accepted, raw.enqueueControl(testAgent, unackedSteer, ControlDeduplicationScope.System))
            val provider = ScriptedProvider {
                providerCalls++
                RequestFinish.Finish
            }
            runtimeForTest(storage, store, infra().catalog, infra().client, provider).drainControls()

            assertEquals(committedHead, storage.currentHead())
            assertEquals(listOf(committedHead), publishedHeads)
            assertEquals(0, providerCalls)
            assertTrue(raw.listControlsWithVersion(testAgent).commands.isEmpty())
            val commits = storage.getCommitsIn(1L..committedHead.headIndex, setOf(CommitType.IndexEventSteer))
                .map { it.commit }
                .filterIsInstance<StableSubagentCompletedEvent>()
            assertEquals(listOf(completionEvent), commits)
        }
    }

    test("Revert and recovered Revert each publish once after bridge retirement") {
        for (recovered in listOf(false, true)) {
            val storage = InMemoryKodexAgentStorage(testSettings, testAgent)
            val order = mutableListOf<String>()
            val command = TurnControl.Revert("rewind", storage.currentHead().revertClock, 2, resume = false)
            val bridges = object : AcpBridgeRegistry {
                override suspend fun hasLiveBridge(
                    agentId: AgentId, invocationId: String, envId: String, generation: Long,
                ) = false
                override fun observeConfigOptions(key: AcpBridgeKey) = emptyFlow<Nothing>()
                override suspend fun onEnvironmentDisconnected(envId: String, generation: Long) = Unit
                override suspend fun closeAgent(agentId: AgentId) { order += "close" }
                override suspend fun close() = Unit
            }
            InMemoryTurnStore().use { raw ->
                val store = object : TurnStore by raw {
                    override suspend fun publishHead(agentId: AgentId, head: TimelineHead) {
                        order += "publish:$head"
                        raw.publishHead(agentId, head)
                    }
                }
                raw.enqueueControl(testAgent, command)
                if (recovered) {
                    storage.revertTo(command.targetEpoch, storage.currentMainTrackFrontier().turnClock, 1,
                        resume = false, commandId = command.commandId)
                }
                runtimeForTest(storage, store, infra().catalog, infra().client, ScriptedProvider(), bridges).drainControls()
                val head = storage.currentHead()
                assertEquals(command.targetEpoch.value + 1, head.revertClock.value)
                assertEquals(listOf("close", "publish:$head"), order)
            }
        }
    }

    test("watchdog republishes a committed Stop without appending a second failure") {
        val now = AtomicLong(10L)
        val storage = InMemoryKodexAgentStorage(testSettings, testAgent)
        val (_, frontier) = storage.beginTurn()
        InMemoryTurnStore(nowMs = now::get).use { raw ->
            val id = TurnLeaseId("expired")
            val lease = raw.startTurn(testAgent, id)
            val active = TurnState.Active(id)
            check(raw.transitionTurnState(testAgent, active, active.copy(turnClock = frontier.turnClock)))
            raw.signalCancel(testAgent, id)
            storage.commitIfAt(
                frontier.revertClock, frontier.turnClock, frontier.mainTrackIndex,
                listOf(Completed.Failure("cancelled", TurnAbortReason.Cancelled)),
                sourceEventIds = mapOf(0 to frontier.failureReceipt),
            )
            val committed = storage.currentHead()
            now.set(lease.deadlineEpochMs + 1L)
            check(raw.wakeWatchdogWorkIfClaimed(raw.claimExpiredWatchdog().single(), wakeEvenIfIdle = true))
            val published = mutableListOf<TimelineHead>()
            val store = object : TurnStore by raw {
                override suspend fun publishHead(agentId: AgentId, head: TimelineHead) { published += head }
            }
            runtimeForTest(storage, store, infra().catalog, infra().client, ScriptedProvider()).drainControls()
            assertEquals(committed, storage.currentHead())
            assertEquals(listOf(committed), published)
        }
    }

    test("watchdog hands Cancelling to a fresh lease and invalidates the unfenced ACP session") {
        val now = AtomicLong(10L)
        val store = InMemoryTurnStore(nowMs = now::get)
        val settings = testSettings.copy(runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp("native")))
        val storage = InMemoryKodexAgentStorage(settings, testAgent)
        val (_, frontier) = storage.beginTurn()
        val index = storage.append(Continuation.Acp("native", settings.cwd, "external", 1L))
        val id = TurnLeaseId("expired")
        val lease = store.startTurn(testAgent, id)
        val active = TurnState.Active(id)
        check(store.transitionTurnState(testAgent, active, active.copy(turnClock = frontier.turnClock)))
        store.signalCancel(testAgent, id)
        now.set(lease.deadlineEpochMs + 1L)
        check(store.wakeWatchdogWorkIfClaimed(store.claimExpiredWatchdog().single(), wakeEvenIfIdle = true))
        try {
            runtimeForTest(storage, store, infra().catalog, infra().client, ScriptedProvider()).drainControls()
            val group = storage.getCommitExact(storage.latestIndex()).map { it.commit }
            assertEquals(Continuation.Invalid("cancel_unfenced", index), group.filterIsInstance<Continuation.Invalid>().single())
            assertEquals(TurnAbortReason.Cancelled, group.filterIsInstance<Completed.Failure>().single().abortReason)
            val ids = setOf(frontier.failureReceipt)
            assertEquals(ids, storage.findCommittedSourceEventIds(ids, frontier.revertClock))
            assertEquals(TurnState.NotActive, store.getTurnState(testAgent))
        } finally {
            store.close()
        }
    }

    test("explicit child resume is recorded once by the consumer after replay validation") {
        val sut = createTurnRunnerSut(infra())
        try {
            val storage = sut.storage
            storage.append(StableUserMessage(listOf(ContentItem.InputText("unfinished work"))))
            storage.append(Completed.Failure("interrupted"))
            val before = storage.currentHead()
            val resume = TurnControl.Resume("resume-failure", before.revertClock)
            assertEquals(ControlAdmission.Accepted, sut.rawStore.enqueueControl(testAgent, resume))
            assertEquals(before, storage.currentHead())
            assertEquals(AgentState.Completed.Failure("interrupted", false), storage.getStateAt(before.revertClock, before.headIndex))
            sut.runtime.drainControls()
            assertEquals(ControlAdmission.AlreadyAccepted, sut.rawStore.enqueueControl(testAgent, resume))
            val after = storage.currentHead()
            val records = storage.getCommitsIn(1L..after.headIndex, setOf(CommitType.Resume), before.revertClock)
            val recorded = records.single()
            assertEquals(Resume(ResumeReason.UserRequest), recorded.commit)
            assertEquals(AgentState.Resuming, storage.getStateAt(before.revertClock, recorded.commitIndex))
            assertEquals(AgentState.Completed.Success, storage.getStateAt(before.revertClock, after.headIndex))
            assertEquals(listOf(resume.commandId), sut.store.consumed)
            assertEquals(emptyList(), sut.store.recordedErrors)
            assertEquals(1, sut.observe().sampleInputs.size)
        } finally {
            sut.close()
        }
    }

    test("a queued resume recovered after commit but before ACK cannot write a second decision") {
        val sut = createTurnRunnerSut(infra())
        try {
            val storage = sut.storage
            storage.append(Completed.Success)
            val resume = TurnControl.Resume("resume-after-commit", storage.currentHead().revertClock)
            assertEquals(ControlAdmission.Accepted, sut.rawStore.enqueueControl(testAgent, resume))
            val persisted = Resume(resume.reason)
            val first = storage.append(persisted)
            sut.runtime.drainControls()
            val head = storage.currentHead()
            val decisions = storage.getCommitsIn(1L..head.headIndex, setOf(CommitType.Resume), head.revertClock)
            assertEquals(listOf(first to persisted), decisions.map { it.commitIndex to it.commit })
            assertEquals(listOf(resume.commandId), sut.store.consumed)
            assertEquals(1, sut.observe().sampleInputs.size)
        } finally {
            sut.close()
        }
    }

    test("stale explicit resume cannot replace a child failure") {
        val sut = createTurnRunnerSut(infra())
        try {
            sut.storage.append(Completed.Failure("prior failure"))
            val before = sut.storage.currentHead()
            val stale = TurnControl.Resume("stale", RevertClock(before.revertClock.value + 1))
            sut.rawStore.enqueueControl(testAgent, stale)
            sut.runtime.drainControls()
            assertEquals(listOf("stale" to "STALE_EPOCH"), sut.store.recordedErrors)
            assertEquals(before, sut.storage.currentHead())
        } finally {
            sut.close()
        }
    }

    test("ToolPending(dispatchTools=true) defers ReconfigureExecution, Compact, and Resume until batch completes while head Revert yields mid-batch") {
        fun planTool(onHandle: suspend (String) -> Unit): Tool = object : Tool {
            override val spec: ToolSpec = FreeformTool("update_plan", "plan", FreeformToolFormat("grammar", "lark", ""))
            override suspend fun handle(pending: PendingToolCall): AgentCommit.CompletedTool {
                val plan = pending as PendingPlanUpdate
                onHandle(plan.callId)
                return StablePlanUpdate(plan.callId, plan.itemId, plan.arguments, StablePlanUpdateResult.Success)
            }
            override fun close() = Unit
        }

        // 1. ReconfigureExecution, Compact, and Resume queued during t1 do not preempt t2.
        for (mode in listOf("reconfigure", "compact", "resume")) {
            val storage = InMemoryKodexAgentStorage(testSettings, testAgent)
            val store = InMemoryTurnStore(nowMs = { 1_000L })
            try {
                val executed = mutableListOf<String>()
                var compacted = false
                var llmCalls = 0
                val responses = ResponsesLlmProvider(infra().client)
                val provider = object : ScriptedProvider({ _ ->
                    llmCalls++
                    if (llmCalls == 1) {
                        commit(
                            currentFrontier(),
                            listOf(Snapshot.PendingTools(listOf(pendingPlanForTest("t1"), pendingPlanForTest("t2")))),
                        )
                        RequestFinish.Continue
                    } else {
                        commit(
                            currentFrontier(),
                            listOf(AssistantMessage.Final(listOf(ContentItem.OutputText("done")), phase = MessagePhase.FinalAnswer)),
                        )
                        RequestFinish.Finish
                    }
                }) {
                    override suspend fun completeToolCall(host: ProviderHost, completed: AgentCommit.CompletedTool): Long =
                        responses.completeToolCall(host, completed)

                    override suspend fun compact(
                        host: ProviderHost, prefix: AgentContextPrefixSource,
                        trigger: CompactionTrigger, reason: CompactionReason, phase: CompactionPhase,
                    ): Long {
                        compacted = true
                        return host.commit(host.currentFrontier(), listOf(CompactionPoint.Summary("manual")))
                    }
                }
                val tool = planTool { callId ->
                    executed += callId
                    if (callId == "t1") {
                        when (mode) {
                            "reconfigure" -> store.enqueueControl(
                                testAgent,
                                TurnControl.ReconfigureExecution("reconf-$mode", null, ResponsesPatch(model = OpenAiModelId("m-next")), resume = false),
                            )
                            "compact" -> store.enqueueControl(testAgent, TurnControl.Compact("cmp-$mode", null, resume = false))
                            "resume" -> store.enqueueControl(testAgent, TurnControl.Resume("res-$mode"))
                        }
                    }
                }
                store.enqueueControl(testAgent, steer("start-$mode"))
                runtimeForTest(storage, store, infra().catalog, infra().client, provider, tools = listOf(tool)).drainControls()
                assertEquals(listOf("t1", "t2"), executed, "Batch must finish before $mode")
                val head = storage.currentHead()
                when (mode) {
                    "reconfigure" -> {
                        assertEquals(1, llmCalls)
                        assertEquals(
                            OpenAiModelId("m-next"),
                            (storage.getSettingsAt(head.headIndex).runner as AgentRunnerSettings.Responses).providerConfig.model,
                        )
                        assertEquals(AgentState.ToolCompleted, storage.getStateAt(head.revertClock, head.headIndex))
                    }
                    "compact" -> {
                        assertTrue(compacted)
                        assertEquals(1, llmCalls)
                        assertEquals(AgentState.Completed.Success, storage.getStateAt(head.revertClock, head.headIndex))
                    }
                    "resume" -> {
                        assertEquals(2, llmCalls)
                        assertEquals(AgentState.Completed.Success, storage.getStateAt(head.revertClock, head.headIndex))
                    }
                }
            } finally {
                store.close()
            }
        }

        // 2. Revert at head yields before t2; [Steer, Revert] does not bypass head Steer.
        for (prependSteer in listOf(false, true)) {
            val storage = InMemoryKodexAgentStorage(testSettings, testAgent)
            val store = InMemoryTurnStore(nowMs = { 1_000L })
            try {
                val executed = mutableListOf<String>()
                var llmCalls = 0
                val responses = ResponsesLlmProvider(infra().client)
                val provider = object : ScriptedProvider({ _ ->
                    llmCalls++
                    if (llmCalls == 1) {
                        commit(
                            currentFrontier(),
                            listOf(Snapshot.PendingTools(listOf(pendingPlanForTest("t1"), pendingPlanForTest("t2")))),
                        )
                        RequestFinish.Continue
                    } else {
                        commit(
                            currentFrontier(),
                            listOf(AssistantMessage.Final(listOf(ContentItem.OutputText("ok")), phase = MessagePhase.FinalAnswer)),
                        )
                        RequestFinish.Finish
                    }
                }) {
                    override suspend fun completeToolCall(host: ProviderHost, completed: AgentCommit.CompletedTool): Long =
                        responses.completeToolCall(host, completed)
                }
                val tool = planTool { callId ->
                    executed += callId
                    if (callId == "t1") {
                        val epoch = storage.currentHead().revertClock
                        if (prependSteer) store.enqueueControl(testAgent, steer("head-steer"))
                        store.enqueueControl(testAgent, TurnControl.Revert("rev-$prependSteer", epoch, untilExclusive = 2L, resume = false))
                    }
                }
                store.enqueueControl(testAgent, steer("init"))
                runtimeForTest(storage, store, infra().catalog, infra().client, provider, tools = listOf(tool)).drainControls()
                if (prependSteer) {
                    assertEquals(listOf("t1", "t2"), executed)
                } else {
                    assertEquals(listOf("t1"), executed)
                }
                assertEquals(1L, storage.currentHead().revertClock.value)
            } finally {
                store.close()
            }
        }
    }

    test("ToolPending(dispatchTools=false) settles interrupted tools before ReconfigureExecution, Compact, and strict FIFO Resume") {
        // 1. Compact under ToolPending(dispatchTools=false) settles interrupted ordinary tool then compacts.
        run {
            val storage = InMemoryKodexAgentStorage(testSettings, testAgent)
            val store = InMemoryTurnStore(nowMs = { 1_000L })
            try {
                storage.append(Snapshot.PendingTools(listOf(pendingPlanForTest("legacy-1"))))
                var compacted = false
                val provider = object : ScriptedProvider() {
                    override suspend fun compact(
                        host: ProviderHost, prefix: AgentContextPrefixSource,
                        trigger: CompactionTrigger, reason: CompactionReason, phase: CompactionPhase,
                    ): Long {
                        compacted = true
                        return host.commit(host.currentFrontier(), listOf(CompactionPoint.Summary("compacted")))
                    }
                }
                store.enqueueControl(testAgent, TurnControl.Compact("cmp-1", null, resume = false))
                runtimeForTest(storage, store, infra().catalog, infra().client, provider).drainControls()
                assertTrue(compacted)
                val head = storage.currentHead()
                assertEquals(AgentState.Completed.Success, storage.getStateAt(head.revertClock, head.headIndex))
            } finally {
                store.close()
            }
        }

        // 2. [Steer, Resume] under ToolPending(dispatchTools=false) settles tool first then runs strict FIFO (no bypass).
        run {
            val sut = createTurnRunnerSut(infra())
            try {
                sut.apply(TurnRunnerAction.InjectPendingTool("legacy-2"))
                sut.apply(TurnRunnerAction.EnqueueSteer("s1"))
                sut.apply(TurnRunnerAction.EnqueueResume("r1"))
                sut.apply(TurnRunnerAction.Drain())
                assertEquals(listOf("s1", "r1"), sut.store.consumed)
                assertEquals(listOf(listOf("s1")), sut.observe().sampleInputs)
            } finally {
                sut.close()
            }
        }
    }

    test("mixed PendingAcpToolCall + PendingAwait does not arm dispatchTools and Compact in AwaitPending writes Rejected") {
        // 1. {PendingAcpToolCall, PendingAwait} returned by LLM must not arm dispatchTools; settles ACP tool then reconfigures AwaitPending.
        run {
            val storage = InMemoryKodexAgentStorage(testSettings, testAgent)
            val store = InMemoryTurnStore(nowMs = { 1_000L })
            try {
                var llmCalls = 0
                val provider = ScriptedProvider { _ ->
                    llmCalls++
                    commit(
                        currentFrontier(),
                        listOf(
                            Snapshot.PendingTools(
                                listOf(PendingAcpToolCall("acp-1", "read"), pendingAwait("aw-mixed")),
                            ),
                        ),
                    )
                    store.enqueueControl(
                        testAgent,
                        TurnControl.ReconfigureExecution("reconf-mixed", null, ResponsesPatch(model = OpenAiModelId("m-mixed")), resume = false),
                    )
                    RequestFinish.Continue
                }
                store.enqueueControl(testAgent, steer("go"))
                runtimeForTest(storage, store, infra().catalog, infra().client, provider).drainControls()
                assertEquals(1, llmCalls)
                val head = storage.currentHead()
                assertEquals(AgentState.ToolCompleted, storage.getStateAt(head.revertClock, head.headIndex))
                val lastGroup = storage.getCommitExact(head.headIndex).map { it.commit }
                assertEquals(Snapshot.PendingTools(emptyList()), lastGroup[0])
                val settledAwait = assertIs<StableAwait>(lastGroup[1])
                val out = assertIs<StableAwaitEventResult.Output>(settledAwait.result)
                assertTrue(out.value.interrupted)
                assertEquals(
                    OpenAiModelId("m-mixed"),
                    (assertIs<KodexAgentSettings>(lastGroup[2]).runner as AgentRunnerSettings.Responses).providerConfig.model,
                )
            } finally {
                store.close()
            }
        }

        // 2. {PendingPlanUpdate, PendingAwait} with Compact -> settles ordinary tool -> AwaitPending -> Compact rejected + CompactionRejected recorded.
        run {
            val storage = InMemoryKodexAgentStorage(testSettings, testAgent)
            val rawStore = InMemoryTurnStore(nowMs = { 1_000L })
            val store = HookedTurnStore(rawStore)
            try {
                val await = pendingAwait("aw-compact")
                storage.append(Snapshot.PendingTools(listOf(pendingPlanForTest("t-compact"), await)))
                rawStore.enqueueControl(testAgent, TurnControl.Compact("cmp-await", null, resume = false))
                runtimeForTest(storage, store, infra().catalog, infra().client, ScriptedProvider()).drainControls()
                val head = storage.currentHead()
                assertEquals(AgentState.AwaitPending(listOf(await)), storage.getStateAt(head.revertClock, head.headIndex))
                val rejected = storage.getCommitsIn(1L..head.headIndex, setOf(CommitType.IndexEventNoSteer))
                    .map { it.commit }
                    .filterIsInstance<IndexEvent.NoSteer.CompactionRejected>()
                    .single()
                assertEquals("cmp-await", rejected.compaction.commandId)
                assertEquals(ManualCompactionResult.Status.Rejected, rejected.compaction.status)
                assertEquals(listOf("cmp-await" to "PRECONDITION_FAILED"), store.recordedErrors)
            } finally {
                rawStore.close()
            }
        }
    }

    test("AwaitPending single-tx reconfigure handles terminal snapshots, offline daemon, cancellation, beforeCommit rejection, and drift compensation") {
        val ref = EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA")
        val spawnArgs = SpawnTerminalArguments(cmd = "sleep 30", name = "bg", timeout = 30, notifyOnExit = false)
        val spawnAwait = PendingSpawnTerminalAwait(
            callId = "spawn-1",
            arguments = spawnArgs,
            terminalId = ref,
            startedAt = testNow,
            timeoutAt = testNow + 30.seconds,
        )

        fun terminalClient(
            onSnapshot: suspend () -> SpawnTerminalOutput?,
            onDisable: (EnvironmentTerminalRef) -> Unit = {},
        ): SpawnTerminalClient = object : SpawnTerminalClient {
            override val activeSessions = MutableStateFlow<Map<EnvironmentTerminalRef, SpawnTerminalProcessSession>>(emptyMap())
            override suspend fun spawnTerminal(
                arguments: SpawnTerminalArguments,
                terminalId: EnvironmentTerminalRef,
                dispatchTicket: String,
            ): SpawnTerminalStart = error("Unexpected spawn")
            override suspend fun snapshotTerminal(
                terminalId: EnvironmentTerminalRef,
                maxOutputTokens: Long,
                startedAt: Instant,
                timedOut: Boolean,
            ): SpawnTerminalOutput? = onSnapshot()
            override suspend fun disableExitNotification(terminalId: EnvironmentTerminalRef) = onDisable(terminalId)
            override fun close() = Unit
        }

        // 1. Running snapshot + notifyOnExit=false commits Output(Running, timedOut=false) and disables notifications after commit.
        run {
            val storage = InMemoryKodexAgentStorage(testSettings, testAgent)
            val store = InMemoryTurnStore(nowMs = { 1_000L })
            val disabled = mutableListOf<EnvironmentTerminalRef>()
            try {
                storage.append(Snapshot.PendingTools(listOf(spawnAwait)))
                store.enqueueControl(
                    testAgent,
                    TurnControl.ReconfigureExecution("rc-running", null, ResponsesPatch(model = OpenAiModelId("m-run")), resume = false),
                )
                val client = terminalClient(
                    onSnapshot = {
                        SpawnTerminalOutput(
                            chunkId = "c1", wallTimeSeconds = 1.0, originalTokenCount = 5,
                            output = "still running", terminalId = ref, status = TerminalExecutionStatus.Running, timedOut = false,
                        )
                    },
                    onDisable = { disabled += it },
                )
                runtimeForTest(storage, store, infra().catalog, infra().client, ScriptedProvider(), spawnTerminalClient = client).drainControls()
                val head = storage.currentHead()
                val group = storage.getCommitExact(head.headIndex).map { it.commit }
                assertEquals(Snapshot.PendingTools(emptyList()), group[0])
                val settled = assertIs<StableSpawnTerminal>(group[1])
                val out = assertIs<StableSpawnTerminalResult.Output>(settled.result)
                assertEquals(TerminalExecutionStatus.Running, out.value.status)
                assertFalse(out.value.timedOut)
                assertEquals(listOf(ref), disabled)
            } finally {
                store.close()
            }
        }

        // 2. Null snapshot and daemon-offline exception both commit "等待已中断，终端状态未知" Failure.
        for (throwOffline in listOf(false, true)) {
            val storage = InMemoryKodexAgentStorage(testSettings, testAgent)
            val store = InMemoryTurnStore(nowMs = { 1_000L })
            try {
                storage.append(Snapshot.PendingTools(listOf(spawnAwait)))
                store.enqueueControl(
                    testAgent,
                    TurnControl.ReconfigureExecution("rc-unk-$throwOffline", null, ResponsesPatch(model = OpenAiModelId("m-unk")), resume = false),
                )
                val client = terminalClient(onSnapshot = {
                    if (throwOffline) throw IllegalStateException("daemon offline") else null
                })
                runtimeForTest(storage, store, infra().catalog, infra().client, ScriptedProvider(), spawnTerminalClient = client).drainControls()
                val head = storage.currentHead()
                val settled = assertIs<StableSpawnTerminal>(storage.getCommitExact(head.headIndex)[1].commit)
                val fail = assertIs<StableSpawnTerminalResult.Failure>(settled.result)
                assertEquals("等待已中断，终端状态未知", fail.message)
            } finally {
                store.close()
            }
        }

        // 3. CancellationException from snapshotTerminal propagates without committing unknown-state failure.
        run {
            val storage = InMemoryKodexAgentStorage(testSettings, testAgent)
            val store = InMemoryTurnStore(nowMs = { 1_000L })
            try {
                storage.append(Snapshot.PendingTools(listOf(spawnAwait)))
                val beforeHead = storage.currentHead()
                store.enqueueControl(
                    testAgent,
                    TurnControl.ReconfigureExecution("rc-cancel", null, ResponsesPatch(model = OpenAiModelId("m-cancel")), resume = false),
                )
                val client = terminalClient(onSnapshot = { throw CancellationException("cancelled") })
                assertFailsWith<CancellationException> {
                    runtimeForTest(storage, store, infra().catalog, infra().client, ScriptedProvider(), spawnTerminalClient = client).drainControls()
                }
                assertEquals(beforeHead, storage.currentHead())
            } finally {
                store.close()
            }
        }

        // 4. beforeCommit rejection leaves storage completely untouched and skips disableExitNotification.
        run {
            val storage = InMemoryKodexAgentStorage(testSettings, testAgent)
            val rawStore = InMemoryTurnStore(nowMs = { 1_000L })
            val store = HookedTurnStore(rawStore)
            val disabled = mutableListOf<EnvironmentTerminalRef>()
            try {
                storage.append(Snapshot.PendingTools(listOf(spawnAwait)))
                val beforeHead = storage.currentHead()
                rawStore.enqueueControl(
                    testAgent,
                    TurnControl.ReconfigureExecution("rc-reject", null, ResponsesPatch(model = OpenAiModelId("m-rej")), resume = false),
                )
                val hooks = object : ExecutionReconfigureHooks {
                    override suspend fun validateAndNormalize(
                        agentId: AgentId, previous: KodexAgentSettings, targetCwd: AgentCwd,
                        targetConfig: AgentProviderConfig, continuation: Continuation?,
                        explicit: ResponsesExplicitFields, responsesOptions: AgentRunnerSettings.Responses?,
                    ) = ExecutionReconfigureHooks.Validation.Accepted(targetCwd, targetConfig, responsesOptions)

                    override suspend fun reconcileBeforeCommit(
                        agentId: AgentId, previous: KodexAgentSettings, target: KodexAgentSettings,
                        continuation: Continuation?, continuationReused: Boolean,
                    ) = ExecutionReconfigureHooks.ReconcileResult.Rejected(SwitchLlmRejection.MigrationFailed, "acp option failed")
                }
                val client = terminalClient(onSnapshot = { null }, onDisable = { disabled += it })
                runtimeForTest(
                    storage, store, infra().catalog, infra().client, ScriptedProvider(),
                    executionReconfigureHooks = hooks, spawnTerminalClient = client,
                ).drainControls()
                assertEquals(beforeHead, storage.currentHead())
                assertEquals(emptyList(), disabled)
                assertEquals(listOf("rc-reject" to "MigrationFailed"), store.recordedErrors)
            } finally {
                rawStore.close()
            }
        }

        // 5. Concurrent head drift before commit triggers MainTrackFrontierMismatchException and invokes ACP compensation.
        run {
            val storage = InMemoryKodexAgentStorage(testSettings, testAgent)
            val rawStore = InMemoryTurnStore(nowMs = { 1_000L })
            val store = HookedTurnStore(rawStore)
            val compensations = mutableListOf<Boolean>()
            try {
                val await = pendingAwait("aw-drift")
                storage.append(Snapshot.PendingTools(listOf(await)))
                rawStore.enqueueControl(
                    testAgent,
                    TurnControl.ReconfigureExecution("rc-drift", null, ResponsesPatch(model = OpenAiModelId("m-drift")), resume = false),
                )
                val hooks = object : ExecutionReconfigureHooks {
                    override suspend fun validateAndNormalize(
                        agentId: AgentId, previous: KodexAgentSettings, targetCwd: AgentCwd,
                        targetConfig: AgentProviderConfig, continuation: Continuation?,
                        explicit: ResponsesExplicitFields, responsesOptions: AgentRunnerSettings.Responses?,
                    ) = ExecutionReconfigureHooks.Validation.Accepted(targetCwd, targetConfig, responsesOptions)

                    override suspend fun reconcileBeforeCommit(
                        agentId: AgentId, previous: KodexAgentSettings, target: KodexAgentSettings,
                        continuation: Continuation?, continuationReused: Boolean,
                    ): ExecutionReconfigureHooks.ReconcileResult {
                        storage.appendMessageCommit("drifted head")
                        return ExecutionReconfigureHooks.ReconcileResult.Ready { unknown -> compensations += unknown }
                    }
                }
                runtimeForTest(
                    storage, store, infra().catalog, infra().client, ScriptedProvider(),
                    executionReconfigureHooks = hooks,
                ).drainControls()
                assertEquals(listOf(false), compensations)
                assertEquals(listOf("rc-drift" to "FrontierChanged"), store.recordedErrors)
                val head = storage.currentHead()
                assertEquals(AgentState.AwaitPending(listOf(await)), storage.getStateAt(head.revertClock, head.headIndex))
            } finally {
                rawStore.close()
            }
        }
    }

    test("ReconfigureExecution(resume=false) parks without LLM request and wakes remaining queue, while resume=true continues immediately") {
        // 1. resume=false on UserMessage with empty queue: preserves UserMessage, zero LLM samples, no watchdog entry.
        run {
            val now = AtomicLong(1_000L)
            val wakeups = mutableListOf<AgentId>()
            val storage = InMemoryKodexAgentStorage(testSettings, testAgent)
            val store = InMemoryTurnStore(nowMs = now::get, onWakeup = { wakeups += it })
            try {
                storage.append(StableUserMessage(listOf(ContentItem.InputText("pending user"))))
                var llmCalls = 0
                val provider = ScriptedProvider { _ -> llmCalls++; RequestFinish.Finish }
                store.enqueueControl(
                    testAgent,
                    TurnControl.ReconfigureExecution("rc-park", null, ResponsesPatch(model = OpenAiModelId("m-parked")), resume = false),
                )
                wakeups.clear()
                runtimeForTest(storage, store, infra().catalog, infra().client, provider).drainControls()
                assertEquals(0, llmCalls)
                assertEquals(emptyList(), wakeups)
                val head = storage.currentHead()
                assertEquals(AgentState.UserMessage, storage.getStateAt(head.revertClock, head.headIndex))
                now.addAndGet(30_000L)
                assertEquals(emptyList(), store.claimExpiredWatchdog())
            } finally {
                store.close()
            }
        }

        // 2. resume=false with remaining queue behind it: parks after reconfigure, wakes remaining Steer, next drain runs with new model.
        run {
            val now = AtomicLong(1_000L)
            val wakeups = mutableListOf<AgentId>()
            val storage = InMemoryKodexAgentStorage(testSettings, testAgent)
            val store = InMemoryTurnStore(nowMs = now::get, onWakeup = { wakeups += it })
            try {
                storage.append(Snapshot.PendingTools(listOf(pendingAwait("aw-q"))))
                val sampledModels = mutableListOf<OpenAiModelId>()
                val provider = ScriptedProvider { _ ->
                    val settings = storage.getSettingsAt(currentFrontier().mainTrackIndex)
                    sampledModels += (settings.runner as AgentRunnerSettings.Responses).providerConfig.model
                    commit(
                        currentFrontier(),
                        listOf(AssistantMessage.Final(listOf(ContentItem.OutputText("ok")), phase = MessagePhase.FinalAnswer)),
                    )
                    RequestFinish.Finish
                }
                store.enqueueControl(
                    testAgent,
                    TurnControl.ReconfigureExecution("rc-first", null, ResponsesPatch(model = OpenAiModelId("m-q")), resume = false),
                )
                store.enqueueControl(testAgent, steer("after-reconf"))
                wakeups.clear()
                val runtime = runtimeForTest(storage, store, infra().catalog, infra().client, provider)
                runtime.drainControls()
                assertEquals(emptyList(), sampledModels)
                assertEquals(listOf(testAgent), wakeups)
                assertEquals(listOf("after-reconf"), store.listControlsWithVersion(testAgent).commands.map { it.commandId })

                runtime.drainControls()
                assertEquals(listOf(OpenAiModelId("m-q")), sampledModels)
                assertEquals(emptyList(), store.listControlsWithVersion(testAgent).commands)
            } finally {
                store.close()
            }
        }

        // 3. resume=true on AwaitPending atomically settles await + commits Resume and requests LLM immediately.
        run {
            val storage = InMemoryKodexAgentStorage(testSettings, testAgent)
            val store = InMemoryTurnStore(nowMs = { 1_000L })
            try {
                storage.append(Snapshot.PendingTools(listOf(pendingAwait("aw-res"))))
                val sampledModels = mutableListOf<OpenAiModelId>()
                val provider = ScriptedProvider { _ ->
                    val settings = storage.getSettingsAt(currentFrontier().mainTrackIndex)
                    sampledModels += (settings.runner as AgentRunnerSettings.Responses).providerConfig.model
                    commit(
                        currentFrontier(),
                        listOf(AssistantMessage.Final(listOf(ContentItem.OutputText("resumed")), phase = MessagePhase.FinalAnswer)),
                    )
                    RequestFinish.Finish
                }
                store.enqueueControl(
                    testAgent,
                    TurnControl.ReconfigureExecution("rc-res", null, ResponsesPatch(model = OpenAiModelId("m-res")), resume = true),
                )
                runtimeForTest(storage, store, infra().catalog, infra().client, provider).drainControls()
                assertEquals(listOf(OpenAiModelId("m-res")), sampledModels)
                val head = storage.currentHead()
                assertEquals(AgentState.Completed.Success, storage.getStateAt(head.revertClock, head.headIndex))
            } finally {
                store.close()
            }
        }
    }

    stateMachineSuite(
        name = "TurnRunner safepoint priority and AwaitPending lease release",
        modelFactory = { SafepointOracleModel() },
        sutFactory = { createTurnRunnerSut(infra()) },
        actions = ::generateSafepointTrace,
        applyModel = { model, action -> model.apply(action) },
        applySut = { sut, action -> sut.apply(action) },
        observeModel = { model -> model.observe() },
        observeSut = { sut -> sut.observe() },
        invariants = listOf(
            // Invariant 1: Lease ownership parity with TurnStore state.
            { model, sut ->
                assertEquals(TurnState.NotActive, sut.rawStore.getTurnState(testAgent))
            },
            // Durable state and turn_clock agree with the reference model.
            { model, sut ->
                val frontier = sut.storage.currentMainTrackFrontier()
                assertEquals(model.turnClock, frontier.turnClock.value, "Durable turnClock mismatch")
                assertEquals(model.effectivePhase(), projectPhase(sut.storage.getStateAt(frontier.revertClock, frontier.mainTrackIndex)))
            },
            // No leaked child coroutines after Drain, including AwaitPending lease release.
            { _, sut ->
                assertEquals(0, sut.leakedChildrenCount, "TurnRunner must not leave resident child coroutines after drainControls")
            },
        ),
        edgeCases = safepointEdgeCases(),
        seeds = defaultTurnRunnerSeeds,
        seedOverride = System.getenv("KODEX_TEST_SEED")?.toLong(),
        closeSut = { sut -> sut.close() },
    )

}

private class SharedTestInfra(
    val scope: CoroutineScope,
    val client: OpenAiClient,
    val catalog: OpenAiModelCatalogStore,
)

private enum class ObservedPhase {
    Empty,
    Resuming,
    UserMessage,
    ToolPending,
    AwaitPending,
    ToolCompleted,
    AssistantFinal,
    Error,
}

private enum class CancelPoint {
    None,
    BeforeDequeue,
    DuringSample,
}

private sealed interface SampleOutcome {
    data object Finish : SampleOutcome
    data class ParkAwait(val callId: String) : SampleOutcome
}

private enum class StepOutcome {
    Ok,
    Finished,
    ParkedAwait,
    Cancelled,
    AlreadyActive,
    WatchdogEvictedLease,
    WatchdogClaimedQueued,
    WatchdogNoEntry,
}

private sealed interface TurnRunnerAction {
    data class EnqueueSteer(val id: String) : TurnRunnerAction
    data class EnqueueResume(val id: String) : TurnRunnerAction
    data class EnqueueReconfigure(val id: String, val model: String) : TurnRunnerAction
    data class InjectPendingTool(val callId: String) : TurnRunnerAction
    data class InjectPendingAwait(val callId: String) : TurnRunnerAction
    data class EnqueueAwaitTimeout(val id: String, val callId: String) : TurnRunnerAction
    data class Drain(
        val cancelPoint: CancelPoint = CancelPoint.None,
        val sampleOutcome: SampleOutcome = SampleOutcome.Finish,
    ) : TurnRunnerAction
    data object WatchdogEvict : TurnRunnerAction
}

private data class TurnRunnerObservation(
    val phase: ObservedPhase,
    val queue: List<String>,
    val consumed: List<String>,
    val leaseHeld: Boolean,
    val turnClock: Long,
    val activeModel: String,
    val sampleInputs: List<List<String>>,
    val errorCodes: List<Pair<String, String>>,
    val lastOutcome: StepOutcome,
)

private sealed interface QueuedCmd {
    val id: String
    data class Steer(override val id: String) : QueuedCmd
    data class AwaitTimeout(override val id: String, val callId: String) : QueuedCmd
    data class Resume(override val id: String) : QueuedCmd
    data class Reconfigure(override val id: String, val model: String) : QueuedCmd
}

/**
 * Independent pure-Kotlin reference state machine for TurnRunner's safepoint priority:
 *   1. Cancelling preemption (leaves untouched queue in FIFO and releases the lease)
 *   2. ToolPending defers non-Revert controls until ordinary tools are settled
 *   3. Strict FIFO otherwise; ReconfigureExecution(resume=false) settles AwaitPending atomically and parks
 * AwaitPending parks without a lease or watchdog entry and wakes via the mailbox.
 */
private class SafepointOracleModel {
    private enum class WatchdogState { None, QueuedWork, ExpiredTurnClaim }

    private var basePhase: ObservedPhase = ObservedPhase.Empty
    private val pendingTools = mutableSetOf<String>()
    private var pendingAwait: String? = null
    private val queue = mutableListOf<QueuedCmd>()
    private val consumed = mutableListOf<String>()
    private val admittedIds = mutableSetOf<String>()
    var leaseHeld: Boolean = false
        private set
    private var watchdogState: WatchdogState = WatchdogState.None
    var turnClock: Long = 0L
        private set
    private var activeModel: String = "test-model"
    private val sampleInputs = mutableListOf<List<String>>()
    private val errorCodes = mutableListOf<Pair<String, String>>()
    private var lastOutcome: StepOutcome = StepOutcome.Ok

    fun effectivePhase(): ObservedPhase = when {
        pendingTools.isNotEmpty() -> ObservedPhase.ToolPending
        pendingAwait != null -> ObservedPhase.AwaitPending
        else -> basePhase
    }

    private fun canRequestLlm(phase: ObservedPhase): Boolean =
        phase == ObservedPhase.UserMessage || phase == ObservedPhase.ToolCompleted || phase == ObservedPhase.Resuming

    private fun settleOrdinaryTools() {
        if (pendingTools.isNotEmpty()) {
            pendingTools.clear()
            basePhase = ObservedPhase.ToolCompleted
        }
    }

    private fun cancelActiveTurn() {
        if (pendingTools.isNotEmpty() || pendingAwait != null) {
            pendingTools.clear()
            pendingAwait = null
        }
        basePhase = ObservedPhase.Error
        errorCodes += "stop" to "CANCELLED"
        leaseHeld = false
        watchdogState = if (queue.isNotEmpty()) WatchdogState.QueuedWork else WatchdogState.None
        lastOutcome = StepOutcome.Cancelled
    }

    fun apply(action: TurnRunnerAction) {
        when (action) {
            is TurnRunnerAction.EnqueueSteer -> enqueue(QueuedCmd.Steer(action.id))
            is TurnRunnerAction.EnqueueResume -> enqueue(QueuedCmd.Resume(action.id))
            is TurnRunnerAction.EnqueueReconfigure -> enqueue(QueuedCmd.Reconfigure(action.id, action.model))
            is TurnRunnerAction.InjectPendingTool -> {
                if (!leaseHeld && action.callId !in pendingTools) {
                    pendingTools += action.callId
                    if (turnClock > 0L) turnClock++
                }
                lastOutcome = StepOutcome.Ok
            }
            is TurnRunnerAction.InjectPendingAwait -> {
                if (!leaseHeld && pendingAwait == null) {
                    pendingAwait = action.callId
                    if (turnClock > 0L) turnClock++
                }
                lastOutcome = StepOutcome.Ok
            }
            is TurnRunnerAction.EnqueueAwaitTimeout -> enqueue(QueuedCmd.AwaitTimeout(action.id, action.callId))
            is TurnRunnerAction.Drain -> applyDrain(action.cancelPoint, action.sampleOutcome)
            TurnRunnerAction.WatchdogEvict -> {
                lastOutcome = when {
                    leaseHeld -> {
                        leaseHeld = false
                        watchdogState = WatchdogState.ExpiredTurnClaim
                        StepOutcome.WatchdogEvictedLease
                    }
                    watchdogState == WatchdogState.ExpiredTurnClaim -> StepOutcome.WatchdogEvictedLease
                    watchdogState == WatchdogState.QueuedWork -> StepOutcome.WatchdogClaimedQueued
                    else -> StepOutcome.WatchdogNoEntry
                }
            }
        }
    }

    private fun enqueue(cmd: QueuedCmd) {
        if (admittedIds.add(cmd.id)) {
            queue += cmd
        }
        if (!leaseHeld && queue.isNotEmpty()) {
            watchdogState = WatchdogState.QueuedWork
        }
        lastOutcome = StepOutcome.Ok
    }

    private fun applyDrain(cancelPoint: CancelPoint, initialSampleOutcome: SampleOutcome) {
        if (leaseHeld) {
            lastOutcome = StepOutcome.AlreadyActive
            return
        }
        turnClock++
        leaseHeld = true
        watchdogState = WatchdogState.QueuedWork

        val pendingSampleInputs = mutableListOf<String>()
        var cancelBeforeDequeueArmed = cancelPoint == CancelPoint.BeforeDequeue
        var cancelDuringSampleArmed = cancelPoint == CancelPoint.DuringSample
        var nextSampleOutcome = initialSampleOutcome

        while (true) {
            val phase = effectivePhase()
            if (cancelBeforeDequeueArmed && queue.isNotEmpty()) {
                // Step 0 peeks ControlSelection.Head before selectionFor; Cancelling preempts here.
                cancelActiveTurn()
                return
            }
            val candidateIndex: Int = when {
                phase == ObservedPhase.ToolPending -> -1
                queue.isEmpty() -> -1
                else -> 0
            }

            if (candidateIndex >= 0) {
                val cmd = queue.removeAt(candidateIndex)
                consumed += cmd.id
                when (cmd) {
                    is QueuedCmd.Steer -> {
                        if (phase == ObservedPhase.AwaitPending) {
                            pendingAwait = null
                        }
                        basePhase = ObservedPhase.UserMessage
                        pendingSampleInputs += cmd.id
                        continue
                    }
                    is QueuedCmd.AwaitTimeout -> {
                        if (phase == ObservedPhase.AwaitPending && pendingAwait == cmd.callId) {
                            pendingAwait = null
                            basePhase = ObservedPhase.ToolCompleted
                        }
                        continue
                    }
                    is QueuedCmd.Resume -> {
                        val postPhase = effectivePhase()
                        if (canRequestLlm(postPhase) || postPhase == ObservedPhase.AssistantFinal || postPhase == ObservedPhase.Error) {
                            basePhase = ObservedPhase.Resuming
                        }
                        continue
                    }
                    is QueuedCmd.Reconfigure -> {
                        if (pendingAwait != null) {
                            pendingAwait = null
                            basePhase = ObservedPhase.ToolCompleted
                        }
                        activeModel = cmd.model
                        // ReconfigureExecution(resume=false) explicitly parks and releases the lease.
                        leaseHeld = false
                        watchdogState = if (queue.isNotEmpty()) WatchdogState.QueuedWork else WatchdogState.None
                        lastOutcome = StepOutcome.Finished
                        return
                    }
                }
            }

            val phaseAfterCmd = effectivePhase()
            if (phaseAfterCmd == ObservedPhase.ToolPending) {
                settleOrdinaryTools()
                pendingSampleInputs.clear()
                continue
            }

            if (canRequestLlm(phaseAfterCmd)) {
                if (cancelDuringSampleArmed) {
                    // Priority 1: Cancelling preempts during sampling; remaining queue stays untouched.
                    cancelActiveTurn()
                    return
                }
                sampleInputs += pendingSampleInputs.toList()
                pendingSampleInputs.clear()
                when (val outcome = nextSampleOutcome) {
                    SampleOutcome.Finish -> {
                        basePhase = ObservedPhase.AssistantFinal
                    }
                    is SampleOutcome.ParkAwait -> {
                        nextSampleOutcome = SampleOutcome.Finish
                        pendingAwait = outcome.callId
                    }
                }
                continue
            }

            // Idle or AwaitPending park: release lease and remove watchdog entry.
            leaseHeld = false
            watchdogState = WatchdogState.None
            lastOutcome = if (phaseAfterCmd == ObservedPhase.AwaitPending) StepOutcome.ParkedAwait else StepOutcome.Finished
            return
        }
    }

    fun observe(): TurnRunnerObservation = TurnRunnerObservation(
        phase = effectivePhase(),
        queue = queue.map { it.id },
        consumed = consumed.toList(),
        leaseHeld = leaseHeld,
        turnClock = turnClock,
        activeModel = activeModel,
        sampleInputs = sampleInputs.toList(),
        errorCodes = errorCodes.toList(),
        lastOutcome = lastOutcome,
    )
}

private class HookedTurnStore(
    val delegate: InMemoryTurnStore,
) : TurnStore by delegate {
    var cancelBeforeNextDequeue: Boolean = false
    val consumed = mutableListOf<String>()
    val recordedErrors = mutableListOf<Pair<String, String>>()

    override suspend fun peekHeadEntry(
        agentId: AgentId, leaseId: TurnLeaseId, selection: ControlSelection,
    ): PeekedControlEntry? {
        val peek = delegate.peekHeadEntry(agentId, leaseId, selection)
        if (cancelBeforeNextDequeue && peek != null) {
            cancelBeforeNextDequeue = false
            delegate.signalCancel(agentId, leaseId)
            throw TurnCancellingException()
        }
        return peek
    }

    override suspend fun ackControl(
        agentId: AgentId, leaseId: TurnLeaseId, rawToken: String, expectedVersion: Long?, expectedIndex: Int?,
    ): Boolean {
        val snapshot = delegate.listRawControlsWithVersion(agentId)
        val entry = snapshot.entries[checkNotNull(expectedIndex)] as QueuedControlEntry.Valid
        assertEquals(rawToken, entry.rawToken)
        return delegate.ackControl(agentId, leaseId, rawToken, expectedVersion, expectedIndex).also {
            if (it) consumed += entry.control.commandId
        }
    }

    override suspend fun publishTurnError(agentId: AgentId, error: TurnError) {
        val id = if (error.kind == "stop") "stop" else error.commandId
        recordedErrors += id to error.code
        delegate.publishTurnError(agentId, error)
    }
}

private class TurnRunnerSut(
    val runtime: AgentRuntime,
    val rawStore: InMemoryTurnStore,
    val store: HookedTurnStore,
    val storage: MutableKodexAgentStorage,
    val nowMs: AtomicLong,
    private val sampleInputs: MutableList<List<String>>,
    private val nextSampleState: SampleController,
) {
    var lastOutcome: StepOutcome = StepOutcome.Ok
        private set
    var leakedChildrenCount: Int = 0
        private set

    suspend fun apply(action: TurnRunnerAction) {
        when (action) {
            is TurnRunnerAction.EnqueueSteer -> {
                rawStore.enqueueControl(testAgent, steer(action.id))
                lastOutcome = StepOutcome.Ok
            }
            is TurnRunnerAction.EnqueueResume -> {
                rawStore.enqueueControl(testAgent, TurnControl.Resume(action.id))
                lastOutcome = StepOutcome.Ok
            }
            is TurnRunnerAction.EnqueueReconfigure -> {
                rawStore.enqueueControl(
                    testAgent,
                    TurnControl.ReconfigureExecution(action.id, null, ResponsesPatch(model = OpenAiModelId(action.model)), resume = false),
                )
                lastOutcome = StepOutcome.Ok
            }
            is TurnRunnerAction.InjectPendingTool -> {
                if (rawStore.getTurnState(testAgent) == TurnState.NotActive) {
                    val current = storage.getPendingToolsAtOrNull(storage.latestIndex()).orEmpty()
                    if (current.none { it is PendingPlanUpdate && it.callId == action.callId }) {
                        val snapshot = Snapshot.PendingTools(current + pendingPlanForTest(action.callId))
                        val frontier = storage.currentMainTrackFrontier()
                        if (frontier.turnClock.value == 0L) {
                            storage.append(snapshot)
                        } else {
                            val (_, nextFrontier) = storage.beginTurn(frontier.turnClock)
                            storage.commitIfAt(nextFrontier.revertClock, nextFrontier.turnClock, nextFrontier.mainTrackIndex, listOf(snapshot))
                            storage.stopTurn(nextFrontier.turnClock)
                        }
                    }
                }
                lastOutcome = StepOutcome.Ok
            }
            is TurnRunnerAction.InjectPendingAwait -> {
                if (rawStore.getTurnState(testAgent) == TurnState.NotActive) {
                    val current = storage.getPendingToolsAtOrNull(storage.latestIndex()).orEmpty()
                    if (current.none { it is PendingAwait }) {
                        val snapshot = Snapshot.PendingTools(current + pendingAwait(action.callId))
                        val frontier = storage.currentMainTrackFrontier()
                        if (frontier.turnClock.value == 0L) {
                            storage.append(snapshot)
                        } else {
                            val (_, nextFrontier) = storage.beginTurn(frontier.turnClock)
                            storage.commitIfAt(nextFrontier.revertClock, nextFrontier.turnClock, nextFrontier.mainTrackIndex, listOf(snapshot))
                            storage.stopTurn(nextFrontier.turnClock)
                        }
                    }
                }
                lastOutcome = StepOutcome.Ok
            }
            is TurnRunnerAction.EnqueueAwaitTimeout -> {
                rawStore.enqueueControl(
                    testAgent,
                    TurnControl.AwaitTimeout(action.id, storage.currentHead().revertClock, AwaitTimeoutAnchor.Builtin(storage.currentHead().revertClock.value, action.callId)),
                )
                lastOutcome = StepOutcome.Ok
            }
            is TurnRunnerAction.Drain -> {
                store.cancelBeforeNextDequeue = action.cancelPoint == CancelPoint.BeforeDequeue
                nextSampleState.cancelDuringSample = action.cancelPoint == CancelPoint.DuringSample
                nextSampleState.nextOutcome = action.sampleOutcome
                val parentJob = currentCoroutineContext()[Job]
                val childrenBefore = parentJob?.children?.toSet().orEmpty()
                lastOutcome = try {
                    runtime.drainControls()
                    val head = storage.currentHead()
                    val phase = storage.getStateAt(head.revertClock, head.headIndex)
                    if (phase is AgentState.AwaitPending) StepOutcome.ParkedAwait else StepOutcome.Finished
                } catch (_: TurnAlreadyActiveException) {
                    StepOutcome.AlreadyActive
                } catch (_: TurnCancellingException) {
                    StepOutcome.Cancelled
                } catch (_: CancellationException) {
                    StepOutcome.Cancelled
                } finally {
                    store.cancelBeforeNextDequeue = false
                    nextSampleState.cancelDuringSample = false
                    nextSampleState.nextOutcome = SampleOutcome.Finish
                    val childrenAfter = parentJob?.children?.toSet().orEmpty()
                    leakedChildrenCount = (childrenAfter - childrenBefore).count { it.isActive }
                }
            }
            TurnRunnerAction.WatchdogEvict -> {
                nowMs.addAndGet(30_000L)
                val claims = rawStore.claimExpiredWatchdog()
                lastOutcome = when {
                    claims.isEmpty() -> StepOutcome.WatchdogNoEntry
                    claims.single().expiredTurn != null -> StepOutcome.WatchdogEvictedLease
                    else -> {
                        // Complete queued-only Watchdog handoff so subsequent Drain can acquire a turn lease.
                        rawStore.wakeWatchdogWorkIfClaimed(claims.single())
                        StepOutcome.WatchdogClaimedQueued
                    }
                }
            }
        }
    }

    suspend fun observe(): TurnRunnerObservation {
        val frontier = storage.currentMainTrackFrontier()
        val state = storage.getStateAt(frontier.revertClock, frontier.mainTrackIndex)
        val settings = storage.getSettingsAt(frontier.mainTrackIndex)
        val model = (settings.runner as AgentRunnerSettings.Responses).providerConfig.model.value
        val commands = rawStore.listControlsWithVersion(testAgent).commands.map { it.commandId }
        val leaseHeld = rawStore.getTurnState(testAgent) is TurnState.Active
        return TurnRunnerObservation(
            phase = projectPhase(state),
            queue = commands,
            consumed = store.consumed.toList(),
            leaseHeld = leaseHeld,
            turnClock = frontier.turnClock.value,
            activeModel = model,
            sampleInputs = sampleInputs.toList(),
            errorCodes = store.recordedErrors.toList(),
            lastOutcome = lastOutcome,
        )
    }

    fun close() {
        rawStore.close()
    }
}

private class SampleController {
    var cancelDuringSample: Boolean = false
    var nextOutcome: SampleOutcome = SampleOutcome.Finish
}

private suspend fun TurnRunnerSut.assertFailedStop(message: String): Completed.Failure {
    val head = storage.currentHead()
    val errors = storage.getCommitsIn(1L..head.headIndex, setOf(CommitType.CompletedFailure), head.revertClock)
    val error = assertIs<Completed.Failure>(errors.single().commit)
    assertEquals(message, error.message)
    assertEquals(TurnAbortReason.Failed, error.abortReason)
    assertFalse(error.wasCancelled)
    assertEquals(AgentState.Completed.Failure(message, false), storage.getStateAt(head.revertClock, head.headIndex))
    assertEquals("EXECUTION_FAILED", store.recordedErrors.single().second)
    assertEquals(TurnState.NotActive, rawStore.getTurnState(testAgent))
    return error
}

private fun createTurnRunnerSut(
    infra: SharedTestInfra,
    sampleStopReason: TurnStopReason = TurnStopReason.Cancelled,
): TurnRunnerSut {
    val now = AtomicLong(1_000L)
    val rawStore = InMemoryTurnStore(nowMs = now::get)
    val hookedStore = HookedTurnStore(rawStore)
    val storage = InMemoryKodexAgentStorage(testSettings, testAgent)
    val sampleInputs = mutableListOf<List<String>>()
    val controller = SampleController()
    val responses = ResponsesLlmProvider(infra.client)

    val provider = object : ScriptedProvider({ turn ->
        if (controller.cancelDuringSample) {
            controller.cancelDuringSample = false
            val active = rawStore.getTurnState(testAgent) as? TurnState.Active
            if (active != null) {
                rawStore.signalCancel(testAgent, active.leaseId, sampleStopReason)
            }
            awaitCancellation()
        }
        val frontier = currentFrontier()
        val b = turn.beforeInputsIndex
        val texts = if (b != null && b < frontier.mainTrackIndex) {
            storage.getCommitsIn(
                (b + 1)..frontier.mainTrackIndex,
                setOf(CommitType.IndexEventSteer),
                frontier.revertClock,
            ).mapNotNull { it.commit as? StableUserMessage }.map { msg ->
                msg.content.filterIsInstance<ContentItem.InputText>().single().text
            }
        } else {
            emptyList()
        }
        sampleInputs += texts
        when (val outcome = controller.nextOutcome) {
            SampleOutcome.Finish -> {
                commit(
                    currentFrontier(),
                    listOf(
                        AssistantMessage.Final(
                            listOf(ContentItem.OutputText("ok-${sampleInputs.size}")),
                            phase = MessagePhase.FinalAnswer,
                        ),
                    ),
                )
                RequestFinish.Finish
            }
            is SampleOutcome.ParkAwait -> {
                controller.nextOutcome = SampleOutcome.Finish
                commit(currentFrontier(), listOf(Snapshot.PendingTools(listOf(pendingAwait(outcome.callId)))))
                RequestFinish.Continue
            }
        }
    }) {
        override suspend fun completeToolCall(host: ProviderHost, completed: AgentCommit.CompletedTool): Long =
            responses.completeToolCall(host, completed)

    }

    val runtime = runtimeForTest(
        storage = storage,
        store = hookedStore,
        catalog = infra.catalog,
        client = infra.client,
        provider = provider,
    )
    return TurnRunnerSut(runtime, rawStore, hookedStore, storage, now, sampleInputs, controller)
}

private fun projectPhase(state: AgentState): ObservedPhase = when (state) {
    AgentState.Empty -> ObservedPhase.Empty
    AgentState.UserMessage -> ObservedPhase.UserMessage
    is AgentState.ToolPending -> ObservedPhase.ToolPending
    is AgentState.AwaitPending -> ObservedPhase.AwaitPending
    AgentState.ToolCompleted -> ObservedPhase.ToolCompleted
    AgentState.Completed.Success -> ObservedPhase.AssistantFinal
    AgentState.AssistantCommentary -> error("Unexpected AssistantCommentary in safepoint suite")
    AgentState.Resuming -> ObservedPhase.Resuming
    is AgentState.Completed.Failure -> ObservedPhase.Error
}

private fun pendingPlanForTest(id: String) = PendingPlanUpdate(
    id,
    arguments = UpdatePlanArgs(plan = listOf(PlanItemArg("Step $id", StepStatus.InProgress))),
)

private fun safepointEdgeCases(): Map<String, List<TurnRunnerAction>> = linkedMapOf(
    "cancelling-preempts-before-dequeue-keeps-fifo-queue" to listOf(
        TurnRunnerAction.EnqueueSteer("s1"),
        TurnRunnerAction.EnqueueResume("r1"),
        TurnRunnerAction.EnqueueReconfigure("cfg1", "m-after-cancel"),
        TurnRunnerAction.Drain(cancelPoint = CancelPoint.BeforeDequeue),
        TurnRunnerAction.WatchdogEvict,
        TurnRunnerAction.Drain(),
    ),
    "cancelling-preempts-during-sample-keeps-remaining-fifo" to listOf(
        TurnRunnerAction.EnqueueSteer("s1"),
        TurnRunnerAction.EnqueueSteer("s2"),
        TurnRunnerAction.EnqueueReconfigure("cfg1", "m-after-s2"),
        TurnRunnerAction.Drain(cancelPoint = CancelPoint.DuringSample),
        TurnRunnerAction.Drain(),
    ),
    "cancelling-preempts-toolpending-resume-bypass" to listOf(
        TurnRunnerAction.InjectPendingTool("t1"),
        TurnRunnerAction.EnqueueSteer("s1"),
        TurnRunnerAction.EnqueueResume("r1"),
        TurnRunnerAction.EnqueueSteer("s2"),
        TurnRunnerAction.Drain(cancelPoint = CancelPoint.BeforeDequeue),
        TurnRunnerAction.Drain(),
    ),
    "toolpending-only-first-resume-bypasses-leading-steers" to listOf(
        TurnRunnerAction.InjectPendingTool("t1"),
        TurnRunnerAction.EnqueueSteer("s1"),
        TurnRunnerAction.EnqueueSteer("s2"),
        TurnRunnerAction.EnqueueResume("r1"),
        TurnRunnerAction.EnqueueResume("r2"),
        TurnRunnerAction.EnqueueSteer("s3"),
        TurnRunnerAction.Drain(),
    ),
    "toolpending-resume-bypasses-mixed-prefix-before-timeout-settlement" to listOf(
        TurnRunnerAction.InjectPendingAwait("aw"),
        TurnRunnerAction.InjectPendingTool("t1"),
        TurnRunnerAction.EnqueueAwaitTimeout("timeout", "aw"),
        TurnRunnerAction.EnqueueSteer("s1"),
        TurnRunnerAction.EnqueueResume("r1"),
        TurnRunnerAction.Drain(),
    ),
    "toolpending-non-steer-before-resume-blocks-bypass" to listOf(
        TurnRunnerAction.InjectPendingTool("t1"),
        TurnRunnerAction.EnqueueSteer("s1"),
        TurnRunnerAction.EnqueueReconfigure("cfg1", "m-blocked"),
        TurnRunnerAction.EnqueueResume("r1"),
        TurnRunnerAction.Drain(),
        TurnRunnerAction.Drain(),
        TurnRunnerAction.WatchdogEvict,
    ),
    "toolpending-head-reconfigure-settles-legacy-pending-and-runs-strict-fifo" to listOf(
        TurnRunnerAction.InjectPendingTool("t1"),
        TurnRunnerAction.EnqueueReconfigure("cfg1", "m-settled-legacy"),
        TurnRunnerAction.EnqueueSteer("s1"),
        TurnRunnerAction.EnqueueReconfigure("cfg2", "m-applied"),
        TurnRunnerAction.Drain(),
        TurnRunnerAction.Drain(),
        TurnRunnerAction.Drain(),
    ),
    "awaitpending-reconfigure-settles-and-parks-strict-fifo" to listOf(
        TurnRunnerAction.InjectPendingAwait("aw-reconf"),
        TurnRunnerAction.EnqueueReconfigure("cfg-aw", "m-after-aw"),
        TurnRunnerAction.Drain(),
        TurnRunnerAction.WatchdogEvict,
    ),
    "mixed-legacy-tool-and-await-reconfigure-settles-both-and-parks" to listOf(
        TurnRunnerAction.InjectPendingTool("legacy-t"),
        TurnRunnerAction.InjectPendingAwait("legacy-aw"),
        TurnRunnerAction.EnqueueReconfigure("cfg-mixed", "m-mixed"),
        TurnRunnerAction.Drain(),
        TurnRunnerAction.WatchdogEvict,
    ),
    "reconfigure-steer-and-steer-reconfigure-and-consecutive-reconfigure" to listOf(
        TurnRunnerAction.InjectPendingAwait("aw-seq"),
        TurnRunnerAction.EnqueueReconfigure("cfg-a", "m-a"),
        TurnRunnerAction.EnqueueSteer("s-mid"),
        TurnRunnerAction.EnqueueReconfigure("cfg-b", "m-b"),
        TurnRunnerAction.EnqueueReconfigure("cfg-b-noop", "m-b"),
        TurnRunnerAction.Drain(),
        TurnRunnerAction.WatchdogEvict,
        TurnRunnerAction.Drain(),
        TurnRunnerAction.Drain(),
        TurnRunnerAction.WatchdogEvict,
    ),
    "toolpending-mixed-await-resume-transitions-to-awaitpending-and-releases-lease" to listOf(
        TurnRunnerAction.InjectPendingAwait("aw1"),
        TurnRunnerAction.InjectPendingTool("t1"),
        TurnRunnerAction.EnqueueResume("r1"),
        TurnRunnerAction.Drain(),
        TurnRunnerAction.WatchdogEvict,
        TurnRunnerAction.EnqueueAwaitTimeout("aw1-timeout", "aw1"),
        TurnRunnerAction.Drain(),
    ),
    "awaitpending-parks-releases-lease-no-watchdog-and-wakes-on-event" to listOf(
        TurnRunnerAction.EnqueueSteer("s1"),
        TurnRunnerAction.Drain(sampleOutcome = SampleOutcome.ParkAwait("aw-park")),
        TurnRunnerAction.WatchdogEvict,
        TurnRunnerAction.EnqueueSteer("aw-park-wake"),
        TurnRunnerAction.Drain(),
    ),
    "awaitpending-steer-preempts-parked-await-strict-fifo" to listOf(
        TurnRunnerAction.InjectPendingAwait("aw2"),
        TurnRunnerAction.Drain(),
        TurnRunnerAction.WatchdogEvict,
        TurnRunnerAction.EnqueueSteer("s1"),
        TurnRunnerAction.EnqueueReconfigure("cfg1", "m-after-await"),
        TurnRunnerAction.Drain(),
    ),
    "strict-fifo-when-idle-no-resume-bypass" to listOf(
        TurnRunnerAction.EnqueueSteer("s1"),
        TurnRunnerAction.Drain(),
        TurnRunnerAction.EnqueueSteer("s2"),
        TurnRunnerAction.EnqueueReconfigure("cfg1", "m-mid"),
        TurnRunnerAction.EnqueueResume("r1"),
        TurnRunnerAction.EnqueueSteer("s3"),
        TurnRunnerAction.Drain(),
    ),
)

private fun generateSafepointTrace(random: Random): List<TurnRunnerAction> {
    val length = random.nextInt(12, 25)
    var seq = 0
    val models = listOf("model-a", "model-b", "model-c")
    val waitCalls = mutableListOf("unmatched")
    return List(length) {
        val id = "cmd-${++seq}"
        when (random.nextInt(100)) {
            in 0..21 -> TurnRunnerAction.EnqueueSteer("s-$id")
            in 22..35 -> TurnRunnerAction.EnqueueResume("r-$id")
            in 36..44 -> TurnRunnerAction.EnqueueResume("retry-$id")
            in 45..54 -> TurnRunnerAction.EnqueueReconfigure("cfg-$id", models[random.nextInt(models.size)])
            in 55..63 -> TurnRunnerAction.InjectPendingTool("tool-$id")
            in 64..70 -> TurnRunnerAction.InjectPendingAwait("await-$id".also(waitCalls::add))
            in 71..77 -> TurnRunnerAction.EnqueueAwaitTimeout("timeout-$id", waitCalls.random(random))
            in 78..91 -> {
                val cancel = when (random.nextInt(10)) {
                    0 -> CancelPoint.BeforeDequeue
                    1 -> CancelPoint.DuringSample
                    else -> CancelPoint.None
                }
                val sample = if (cancel == CancelPoint.None && random.nextInt(4) == 0) {
                    SampleOutcome.ParkAwait("park-$id".also(waitCalls::add))
                } else {
                    SampleOutcome.Finish
                }
                TurnRunnerAction.Drain(cancelPoint = cancel, sampleOutcome = sample)
            }
            else -> TurnRunnerAction.WatchdogEvict
        }
    }
}
