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
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.ProviderHost
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstate.contract.getStateAt
import io.github.stream29.kodex.agentstate.impl.ResponsesLlmProvider
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ResumeReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Completed.Failure
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Resume
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.TurnAbortReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Snapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingPlanUpdate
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
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.PlanItemArg
import io.github.stream29.kodex.openai.StepStatus
import io.github.stream29.kodex.openai.UpdatePlanArgs
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.agentstate.test.OfflineModelClient
import io.github.stream29.kodex.openai.modelcatalog.OpenAiModelCatalogStore
import io.github.stream29.kodex.openai.modelcatalog.ownedProviderModelCatalog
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
                ): Long {
                    entered.complete(Unit)
                    release.await()
                    return memory.commitIfAt(
                        revertClock, turnClock, mainTrackIndex, commits, timestamp, replayThrough,
                        expectedLeaseId, pendingDrafts, sourceEventIds,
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
 *   2. ToolPending bypass (Resume may bypass a prefix of Steer and AwaitTimeout)
 *   3. Strict FIFO otherwise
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
            val prefixLength = queue.takeWhile { it is QueuedCmd.Steer || it is QueuedCmd.AwaitTimeout }.size
            val candidateIndex: Int = if (phase == ObservedPhase.ToolPending && prefixLength > 0) {
                val next = queue.getOrNull(prefixLength)
                when {
                    next is QueuedCmd.Resume -> prefixLength
                    else -> -1
                }
            } else {
                if (queue.isEmpty()) -1 else 0
            }

            if (candidateIndex >= 0) {
                if (cancelBeforeDequeueArmed) {
                    // Priority 1: Cancelling preempts before dequeue; queue stays untouched.
                    cancelActiveTurn()
                    return
                }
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
                        if (phase == ObservedPhase.ToolPending) {
                            pendingTools.clear()
                            basePhase = ObservedPhase.ToolCompleted
                        }
                        val postPhase = effectivePhase()
                        if (canRequestLlm(postPhase) || postPhase == ObservedPhase.AssistantFinal || postPhase == ObservedPhase.Error) {
                            basePhase = ObservedPhase.Resuming
                        }
                        continue
                    }
                    is QueuedCmd.Reconfigure -> {
                        if (pendingTools.isNotEmpty() || pendingAwait != null) {
                            errorCodes += cmd.id to "InvalidState"
                        } else {
                            activeModel = cmd.model
                            basePhase = ObservedPhase.AssistantFinal
                        }
                        continue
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
    ),
    "awaitpending-reconfigure-settles-and-resumes-strict-fifo" to listOf(
        TurnRunnerAction.InjectPendingAwait("aw-reconf"),
        TurnRunnerAction.EnqueueReconfigure("cfg-aw", "m-after-aw"),
        TurnRunnerAction.Drain(),
    ),
    "mixed-legacy-tool-and-await-reconfigure-restores-continuation" to listOf(
        TurnRunnerAction.InjectPendingTool("legacy-t"),
        TurnRunnerAction.InjectPendingAwait("legacy-aw"),
        TurnRunnerAction.EnqueueReconfigure("cfg-mixed", "m-mixed"),
        TurnRunnerAction.Drain(),
    ),
    "reconfigure-steer-and-steer-reconfigure-and-consecutive-reconfigure" to listOf(
        TurnRunnerAction.InjectPendingAwait("aw-seq"),
        TurnRunnerAction.EnqueueReconfigure("cfg-a", "m-a"),
        TurnRunnerAction.EnqueueSteer("s-mid"),
        TurnRunnerAction.EnqueueReconfigure("cfg-b", "m-b"),
        TurnRunnerAction.EnqueueReconfigure("cfg-b-noop", "m-b"),
        TurnRunnerAction.Drain(),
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
