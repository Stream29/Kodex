package io.github.stream29.kodex.agentruntime.impl

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentruntime.contract.AgentRuntime
import io.github.stream29.kodex.agentruntime.contract.TurnNotificationCallbacks
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstate.contract.getStateAt
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AwaitTimeoutAnchor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Completed
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Snapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingReadMedia
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolDraft
import io.github.stream29.kodex.agentstorage.contract.MainTrackCommitIndex
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getPendingToolsAtOrNull
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent.RunnerPatch.ResponsesPatch
import io.github.stream29.kodex.agentturn.contract.QueuedControlEntry
import io.github.stream29.kodex.agentturn.contract.RawControlsSnapshot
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
import io.github.stream29.kodex.tool.readmedia.ReadMediaToolArguments
import io.github.stream29.kodex.utils.testmodeldsl.stateMachineSuite
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

private val defaultTurnRunnerSeeds: List<Long> = (1L..100L).toList()

val turnRunnerSafepointStateMachineTest by testSuite {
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
                val owner = TurnOwner(
                    storage, store, testAgent, lease, frontier, currentCoroutineContext().job,
                    ControlsMirror(store, testAgent, lease), Clock.System, streamPublisher = null,
                    admission = scriptedAdmission,
                )
                assertFailsWith<TurnStopRequested> { owner.commitModelResponse(frontier, batch) }
                assertFalse(entered.isCompleted)
                phase = TurnPhase.Running
                owner.commitModelResponse(frontier, batch)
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

    stateMachineSuite(
        name = "TurnRunner safepoint priority and AwaitPending lease release",
        modelFactory = { SafepointOracleModel() },
        sutFactory = { createTurnRunnerSut() },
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
    data class EnqueueNote(val id: String, val committedBeforeAck: Boolean = false) : TurnRunnerAction
    data class InjectTerminalAwait(val callId: String) : TurnRunnerAction
    data class EnqueueSteer(val id: String) : TurnRunnerAction
    data class EnqueueResume(val id: String) : TurnRunnerAction
    data class EnqueueReconfigure(val id: String, val model: String) : TurnRunnerAction
    data class InjectPendingTool(val callId: String) : TurnRunnerAction
    data class InjectPendingAwait(val callId: String) : TurnRunnerAction
    data class EnqueueAwaitTimeout(val id: String, val callId: String) : TurnRunnerAction
    data class Drain(
        val cancelPoint: CancelPoint = CancelPoint.None,
        val sampleOutcome: SampleOutcome = SampleOutcome.Finish,
        val noteBeforeStop: String? = null,
    ) : TurnRunnerAction
    data object WatchdogEvict : TurnRunnerAction
}

private data class TurnRunnerObservation(
    val commits: List<String>,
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
    data class Note(override val id: String) : QueuedCmd
    data class Steer(override val id: String) : QueuedCmd
    data class AwaitTimeout(override val id: String, val callId: String) : QueuedCmd
    data class Resume(override val id: String) : QueuedCmd
    data class Reconfigure(override val id: String, val model: String) : QueuedCmd
}

/**
 * Independent pure-Kotlin reference state machine for TurnRunner's safepoint priority:
 *   1. Before binding a turn, parked states discard the stale timeout prefix; cancellation preempts the remaining FIFO
 *   2. ToolPending defers non-Revert controls until ordinary tools are settled
 *   3. Notes precede ordinary inputs but follow terminal settlement. Stop flushes notes before abort.
 *   4. ReconfigureExecution(resume=false) settles AwaitPending atomically and parks
 * AwaitPending parks without a lease or watchdog entry and wakes via an event.
 */
private class SafepointOracleModel {
    private enum class WatchdogState { None, QueuedWork, ExpiredTurnClaim }

    private var basePhase: ObservedPhase = ObservedPhase.Empty
    private val pendingTools = mutableSetOf<String>()
    private var pendingAwait: String? = null
    private var terminalAwait: String? = null
    private val commits = mutableListOf<String>()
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
        pendingAwait != null || terminalAwait != null -> ObservedPhase.AwaitPending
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

    private fun flushNotes() {
        for (note in queue.filterIsInstance<QueuedCmd.Note>()) {
            consumed += note.id
            if ("note:${note.id}" !in commits) commits += "note:${note.id}"
        }
        queue.removeAll { it is QueuedCmd.Note }
    }

    private fun settleTerminal() {
        terminalAwait?.let { commits += "terminal:$it" }
        terminalAwait = null
    }

    private fun cancelActiveTurn() {
        settleTerminal()
        flushNotes()
        commits += "abort"
        commits += "failure"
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
            is TurnRunnerAction.EnqueueNote -> {
                enqueue(QueuedCmd.Note(action.id))
                if (action.committedBeforeAck) commits += "note:${action.id}"
            }
            is TurnRunnerAction.InjectTerminalAwait -> {
                terminalAwait = action.callId
                turnClock++
                lastOutcome = StepOutcome.Ok
            }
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
            is TurnRunnerAction.Drain -> applyDrain(action.cancelPoint, action.sampleOutcome, action.noteBeforeStop)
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

    private fun applyDrain(cancelPoint: CancelPoint, initialSampleOutcome: SampleOutcome, noteBeforeStop: String?) {
        if (leaseHeld) {
            lastOutcome = StepOutcome.AlreadyActive
            return
        }
        val initialPhase = effectivePhase()
        if (initialPhase != ObservedPhase.ToolPending && !canRequestLlm(initialPhase)) {
            if (queue.any { it is QueuedCmd.Note }) {
                if (terminalAwait == null) flushNotes()
                if (queue.all { it is QueuedCmd.Note }) return park(initialPhase)
            }
            while (true) {
                val timeout = queue.firstOrNull() as? QueuedCmd.AwaitTimeout ?: break
                if (timeout.callId == pendingAwait) break
                consumed += queue.removeAt(0).id
                if (queue.isEmpty()) return park(initialPhase)
            }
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
                // Top of drain loop checks active turn and reads controls before selectRunnable; Cancelling preempts here.
                cancelActiveTurn()
                return
            }
            if (phase != ObservedPhase.ToolPending && terminalAwait == null) flushNotes()
            if (terminalAwait != null && queue.firstOrNull { it !is QueuedCmd.Note } is QueuedCmd.Steer) {
                settleTerminal()
                pendingAwait = null
                basePhase = ObservedPhase.ToolCompleted
                continue
            }
            val candidateIndex: Int = when {
                phase == ObservedPhase.ToolPending -> -1
                else -> queue.indexOfFirst { it !is QueuedCmd.Note }
            }

            if (candidateIndex >= 0) {
                val cmd = queue.removeAt(candidateIndex)
                consumed += cmd.id
                when (cmd) {
                    is QueuedCmd.Note -> error("Notes drain separately")
                    is QueuedCmd.Steer -> {
                        commits += "user:${cmd.id}"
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
                        settleTerminal()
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
                    noteBeforeStop?.let { enqueue(QueuedCmd.Note(it)) }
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

            return park(phaseAfterCmd)
        }
    }

    private fun park(phase: ObservedPhase) {
        leaseHeld = false
        watchdogState = WatchdogState.None
        lastOutcome = if (phase == ObservedPhase.AwaitPending) StepOutcome.ParkedAwait else StepOutcome.Finished
    }

    fun observe(): TurnRunnerObservation = TurnRunnerObservation(
        commits = commits.toList(),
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

private class DrainSignals : TurnNotificationCallbacks {
    var wakes = 0
    var notifications = 0
    override fun onTurnCompleted(agentId: AgentId, leaseId: TurnLeaseId) { notifications++ }
    override fun onTurnTerminated(agentId: AgentId, leaseId: TurnLeaseId) { notifications++ }
}

private class HookedTurnStore(
    val delegate: InMemoryTurnStore,
) : TurnStore by delegate {
    var cancelBeforeNextDequeue: Boolean = false
    val consumed = mutableListOf<String>()
    val recordedErrors = mutableListOf<Pair<String, String>>()

    override suspend fun listRawControlsWithVersion(agentId: AgentId): RawControlsSnapshot {
        val snapshot = delegate.listRawControlsWithVersion(agentId)
        val state = delegate.getTurnState(agentId) as? TurnState.Active
        if (cancelBeforeNextDequeue && state?.turnClock != null && snapshot.entries.isNotEmpty()) {
            cancelBeforeNextDequeue = false
            delegate.signalCancel(agentId, state.leaseId)
            throw TurnCancellingException()
        }
        return snapshot
    }

    override suspend fun ackControl(
        agentId: AgentId, leaseId: TurnLeaseId, rawToken: String, expectedVersion: Long?, expectedIndex: Int?,
    ): Boolean {
        val snapshot = delegate.listRawControlsWithVersion(agentId)
        val acknowledged = delegate.ackControl(agentId, leaseId, rawToken, expectedVersion, expectedIndex)
        if (acknowledged) {
            val entry = snapshot.entries.firstOrNull { it.rawToken == rawToken }
            if (entry is QueuedControlEntry.Valid) consumed += entry.control.commandId
        }
        return acknowledged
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
    private val signals: DrainSignals,
) {
    var lastOutcome: StepOutcome = StepOutcome.Ok
        private set
    var leakedChildrenCount: Int = 0
        private set

    suspend fun apply(action: TurnRunnerAction) {
        when (action) {
            is TurnRunnerAction.EnqueueNote -> {
                val frontier = storage.currentMainTrackFrontier()
                rawStore.enqueueControl(testAgent, TurnControl.ProgressNote(action.id, frontier.revertClock, action.id))
                if (action.committedBeforeAck) {
                    storage.appendProgressNoteIfAt(
                        frontier.revertClock, frontier.turnClock, action.id, "control:${action.id}",
                    )
                }
                lastOutcome = StepOutcome.Ok
            }
            is TurnRunnerAction.InjectTerminalAwait -> {
                val frontier = storage.beginTurn().second
                try {
                    storage.append(Snapshot.PendingTools(listOf(pendingSpawnTerminalAwait(action.callId))))
                } finally {
                    storage.stopTurn(frontier.turnClock)
                }
                lastOutcome = StepOutcome.Ok
            }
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
                    if (current.none { it is PendingReadMedia && it.callId == action.callId }) {
                        val snapshot = Snapshot.PendingTools(current + pendingReadMediaForTest(action.callId))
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
                val queue = rawStore.listControlsWithVersion(testAgent).commands
                val before = storage.currentMainTrackFrontier()
                val silent = queue.isNotEmpty() && queue.all { it is TurnControl.ProgressNote } &&
                    when (storage.getStateAt(before.revertClock, before.mainTrackIndex)) {
                        AgentState.Empty, is AgentState.AwaitPending, is AgentState.Completed -> true
                        else -> false
                    }
                val wakes = signals.wakes
                val notifications = signals.notifications
                nextSampleState.noteBeforeStop = action.noteBeforeStop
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
                if (silent) {
                    assertEquals(before, storage.currentMainTrackFrontier())
                    assertEquals(wakes, signals.wakes)
                    assertEquals(notifications, signals.notifications)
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
        val sources = mutableSetOf<String>()
        val commits = storage.getCommitsIn(1L..Long.MAX_VALUE).mapNotNull {
            when (val commit = it.commit) {
                is StableSpawnTerminal -> "terminal:${commit.callId}"
                is IndexEvent.NoSteer.ProgressNote -> {
                    sources += "control:${commit.message}"
                    "note:${commit.message}"
                }
                is StableUserMessage -> "user:${commit.content.filterIsInstance<ContentItem.InputText>().single().text}"
                is IndexEvent.Steer.TurnAborted -> "abort"
                is Completed.Failure -> "failure"
                else -> null
            }
        }
        if (sources.isNotEmpty()) assertEquals(sources.toSet(), storage.findCommittedSourceEventIds(sources, frontier.revertClock))
        return TurnRunnerObservation(
            commits = commits,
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
    var noteBeforeStop: String? = null
    var cancelDuringSample: Boolean = false
    var nextOutcome: SampleOutcome = SampleOutcome.Finish
}

private fun createTurnRunnerSut(
    sampleStopReason: TurnStopReason = TurnStopReason.Cancelled,
): TurnRunnerSut {
    val now = AtomicLong(1_000L)
    val signals = DrainSignals()
    val rawStore = InMemoryTurnStore(nowMs = now::get, onWakeup = { signals.wakes++ })
    val hookedStore = HookedTurnStore(rawStore)
    val storage = InMemoryKodexAgentStorage(testSettings, testAgent)
    val sampleInputs = mutableListOf<List<String>>()
    val controller = SampleController()
    val provider = ScriptedProvider { turn ->
        if (controller.cancelDuringSample) {
            controller.cancelDuringSample = false
            controller.noteBeforeStop?.let {
                rawStore.enqueueControl(testAgent, TurnControl.ProgressNote(it, currentFrontier().revertClock, it))
            }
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
                commitModelResponse(
                    frontier,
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
                commitModelResponse(frontier, listOf(Snapshot.PendingTools(listOf(pendingAwait(outcome.callId)))))
                RequestFinish.Continue
            }
        }
    }

    val runtime = runtimeForTest(
        storage = storage,
        store = hookedStore,
        provider = provider,
        turnNotificationCallbacks = signals,
    )
    return TurnRunnerSut(runtime, rawStore, hookedStore, storage, now, sampleInputs, controller, signals)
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

private fun pendingReadMediaForTest(id: String) = PendingReadMedia(
    callId = id,
    arguments = ReadMediaToolArguments(path = "step-$id.png"),
)

private fun safepointEdgeCases(): Map<String, List<TurnRunnerAction>> = linkedMapOf(
    "committed-note-replayed-before-ack-keeps-one-source" to listOf(
        TurnRunnerAction.EnqueueNote("written", committedBeforeAck = true),
        TurnRunnerAction.Drain(),
    ),
    "idle-notes-drain-fifo-without-binding" to listOf(
        TurnRunnerAction.EnqueueNote("n1"),
        TurnRunnerAction.EnqueueNote("n2"),
        TurnRunnerAction.Drain(),
        TurnRunnerAction.WatchdogEvict,
    ),
    "terminal-parks-notes-until-settlement-before-steer" to listOf(
        TurnRunnerAction.InjectTerminalAwait("term"),
        TurnRunnerAction.EnqueueNote("n1"),
        TurnRunnerAction.Drain(),
        TurnRunnerAction.Drain(),
        TurnRunnerAction.WatchdogEvict,
        TurnRunnerAction.EnqueueSteer("input"),
        TurnRunnerAction.EnqueueNote("n2"),
        TurnRunnerAction.Drain(),
    ),
    "stop-during-sample-flushes-note-before-abort-and-failure" to listOf(
        TurnRunnerAction.EnqueueSteer("input"),
        TurnRunnerAction.Drain(cancelPoint = CancelPoint.DuringSample, noteBeforeStop = "last"),
        TurnRunnerAction.WatchdogEvict,
    ),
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
