package io.github.stream29.kodex.agentruntime.impl

import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.modelcatalog.ProviderCatalogConfig
import io.github.stream29.kodex.openai.client.contract.OpenAiModelCatalogFetchResult
import de.infix.testBalloon.framework.core.TestSuiteScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentruntime.contract.AgentRuntime
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.ContinuationObligation
import io.github.stream29.kodex.agentstate.contract.ProviderHost
import io.github.stream29.kodex.agentstate.contract.ProviderTurn
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstate.contract.getStateAt
import io.github.stream29.kodex.agentstate.impl.ResponsesLlmProvider
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingPlanUpdate
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.contract.getUnstableAtOrNull
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.ControlClaim
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent.RunnerPatch.ResponsesPatch
import io.github.stream29.kodex.agentturn.contract.ResumeReason
import io.github.stream29.kodex.agentturn.contract.TurnAlreadyActiveException
import io.github.stream29.kodex.agentturn.contract.TurnCancellingException
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.ModelsResponse
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.PlanItemArg
import io.github.stream29.kodex.openai.StepStatus
import io.github.stream29.kodex.openai.UpdatePlanArgs
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.openai.modelcatalog.OpenAiModelCatalogStore
import io.github.stream29.kodex.openai.modelcatalog.ownedProviderModelCatalog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private val defaultTurnRunnerSeeds: List<Long> = (1L..100L).toList()

val turnRunnerSafepointStateMachineTest by testSuite {
    val infra = testFixture {
        val scope = CoroutineScope(SupervisorJob())
        val client = mockOpenAiClient { fetchModelCatalog { OpenAiModelCatalogFetchResult.Success(ModelsResponse()) } }
        val catalog = scope.ownedProviderModelCatalog(client, config = ProviderCatalogConfig("test", ProviderTarget("https://example.invalid", "test-token")))
        SharedTestInfra(scope, client, catalog)
    } closeWith {
        catalog.close()
        client.close()
        scope.cancel()
    }

    turnRunnerStateMachineSuite(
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

    test("stateMachineSuite detects and shrinks a broken ToolPending bypass rule to a minimal counterexample") {
        val buggyModel = { SafepointOracleModel(buggyRequireResumeForBypass = true) }
        val trace = listOf(
            TurnRunnerAction.EnqueueReconfigure("noise-cfg", "m1"),
            TurnRunnerAction.Drain(),
            TurnRunnerAction.InjectPendingTool("tool-1"),
            TurnRunnerAction.EnqueueSteer("s1"),
            TurnRunnerAction.EnqueueClearPending("cp1"),
            TurnRunnerAction.EnqueueResume("r1"),
            TurnRunnerAction.Drain(),
        )
        val failure = assertFailsWith<AssertionError> {
            checkTrace("mutation-check", trace) { candidate ->
                replayTrace(
                    trace = candidate,
                    modelFactory = buggyModel,
                    sutFactory = { createTurnRunnerSut(infra()) },
                    applyModel = { model, action -> model.apply(action) },
                    applySut = { sut, action -> sut.apply(action) },
                    observeModel = { model -> model.observe() },
                    observeSut = { sut -> sut.observe() },
                    invariants = emptyList(),
                    closeSut = { sut -> sut.close() },
                )
            }
        }
        val report = failure.message.orEmpty()
        assertTrue("Minimal failing action trace:" in report, report)
        val minimal = report.substringAfter("Minimal failing action trace:").substringBefore('\n')
        // The diagnostics after this line also show the original (unshrunk) divergence.
        assertTrue("noise-cfg" !in minimal && "EnqueueResume" !in minimal, report)
        assertTrue("InjectPendingTool(callId=tool-1)" in minimal, report)
        assertTrue("EnqueueSteer(id=s1)" in minimal, report)
        assertTrue("EnqueueClearPending(id=cp1)" in minimal, report)
    }

    test("R7: [R, Steer], [Steer, R], consecutive R, stale timeout penetration, and valid barrier preserve order and E") {
        // 1. [R (settles await), Steer]: single sample under new model with E preserved and Steer input visible via beforeInputsIndex.
        run {
            val turns = mutableListOf<ProviderTurn>()
            val seenModels = mutableListOf<OpenAiModelId>()
            val seenInputs = mutableListOf<List<String>>()
            fixture(ScriptedProvider { turn ->
                turns += turn
                val frontier = currentFrontier()
                seenModels += (storage.getSettingsAt(frontier.mainTrackIndex).runner as AgentRunnerSettings.Responses).providerConfig.model
                val b = turn.beforeInputsIndex
                seenInputs += if (b != null) {
                    storage.getCommitsIn((b + 1)..frontier.mainTrackIndex, setOf(AgentCommitType.UserMessage), frontier.revertClock)
                        .map { (it.commit as StableUserMessage).content.filterIsInstance<ContentItem.InputText>().single().text }
                } else emptyList()
                commit(frontier, listOf(StableAssistantMessage(listOf(ContentItem.OutputText("ok")), phase = MessagePhase.FinalAnswer)))
                RequestFinish.Finish
            }) { f ->
                f.storage.append(UnstableSnapshot(listOf(pendingAwait("aw-r7"))))
                val epoch = f.storage.currentHead().revertClock
                f.store.enqueueControl(testAgent, TurnControl.ReconfigureExecution("r1", epoch, ResponsesPatch(model = OpenAiModelId("m-new"))))
                f.store.enqueueControl(testAgent, steer("after-r"))
                f.runtime.drainControls()
                assertEquals(1, turns.size)
                assertEquals(ResumeReason.ExecutionReconfigured, turns.single().resumeReason)
                assertEquals(ContinuationObligation.SettledWork, turns.single().continuationObligation)
                assertNotNull(turns.single().beforeInputsIndex)
                assertEquals(listOf(OpenAiModelId("m-new")), seenModels)
                assertEquals(listOf(listOf("after-r")), seenInputs)
                assertTrue(f.errors.isEmpty())
            }
        }

        // 2. [Steer, R1, R2]: single sample under R2 model with E and original Steer preserved once.
        run {
            val turns = mutableListOf<ProviderTurn>()
            val seenModels = mutableListOf<OpenAiModelId>()
            val seenInputs = mutableListOf<List<String>>()
            fixture(ScriptedProvider { turn ->
                turns += turn
                val frontier = currentFrontier()
                seenModels += (storage.getSettingsAt(frontier.mainTrackIndex).runner as AgentRunnerSettings.Responses).providerConfig.model
                val b = requireNotNull(turn.beforeInputsIndex)
                seenInputs += storage.getCommitsIn((b + 1)..frontier.mainTrackIndex, setOf(AgentCommitType.UserMessage), frontier.revertClock)
                    .map { (it.commit as StableUserMessage).content.filterIsInstance<ContentItem.InputText>().single().text }
                commit(frontier, listOf(StableAssistantMessage(listOf(ContentItem.OutputText("ok")), phase = MessagePhase.FinalAnswer)))
                RequestFinish.Finish
            }) { f ->
                val epoch = f.storage.currentHead().revertClock
                f.store.enqueueControl(testAgent, steer("before-r"))
                f.store.enqueueControl(testAgent, TurnControl.ReconfigureExecution("r1", epoch, ResponsesPatch(model = OpenAiModelId("m-1"))))
                f.store.enqueueControl(testAgent, TurnControl.ReconfigureExecution("r2", epoch, ResponsesPatch(model = OpenAiModelId("m-2"))))
                f.runtime.drainControls()
                assertEquals(1, turns.size)
                assertEquals(ResumeReason.ExecutionReconfigured, turns.single().resumeReason)
                assertEquals(listOf(OpenAiModelId("m-2")), seenModels)
                assertEquals(listOf(listOf("before-r")), seenInputs)
                assertTrue(f.errors.isEmpty())
            }
        }

        // 3. Stale AwaitTimeout penetrates observation to reveal R, while valid ClearPending keeps its barrier before R.
        run {
            val checks = mutableListOf<Pair<String, Boolean>>()
            fixture(ScriptedProvider { RequestFinish.Finish }) { f ->
                val frontier = f.storage.currentMainTrackFrontier()
                val staleTimeout = TurnControl.AwaitTimeout("stale-to", frontier.revertClock, "missing-call")
                val validClear = TurnControl.ClearPending("valid-clear", frontier.revertClock)
                val reconf = TurnControl.ReconfigureExecution("r", frontier.revertClock, ResponsesPatch(model = OpenAiModelId("m-x")))
                checks += "stale-timeout-penetrated" to f.storage.hasValidPreemptingHead(listOf(staleTimeout, reconf), frontier)
                checks += "valid-barrier-kept" to f.storage.hasValidPreemptingHead(listOf(validClear, reconf), frontier)
                assertEquals(listOf("stale-timeout-penetrated" to true, "valid-barrier-kept" to false), checks)
                assertFalse(f.storage.hasValidPreemptingHead(listOf(staleTimeout), frontier))
            }
        }
    }
}

private class SharedTestInfra(
    val scope: CoroutineScope,
    val client: OpenAiClient,
    val catalog: OpenAiModelCatalogStore,
)

private enum class ObservedPhase {
    Empty,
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
    data class EnqueueClearPending(val id: String) : TurnRunnerAction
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
    data class ClearPending(override val id: String) : QueuedCmd
    data class Reconfigure(override val id: String, val model: String) : QueuedCmd
}

/**
 * Independent pure-Kotlin reference state machine for TurnRunner's safepoint priority:
 *   1. Cancelling preemption (leaves untouched queue in FIFO and releases the lease)
 *   2. ToolPending bypass (Resume or ClearPending may bypass a prefix of Steer and AwaitTimeout)
 *   3. Strict FIFO otherwise
 * AwaitPending parks without a lease or watchdog entry and wakes via the mailbox.
 */
private class SafepointOracleModel(
    private val buggyRequireResumeForBypass: Boolean = false,
) {
    private enum class WatchdogState { None, QueuedWork, ExpiredTurnClaim }

    private var basePhase: ObservedPhase = ObservedPhase.Empty
    private var lastNonErrorBasePhase: ObservedPhase = ObservedPhase.Empty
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
        phase == ObservedPhase.UserMessage || phase == ObservedPhase.ToolCompleted || phase == ObservedPhase.Error

    private fun settleOrdinaryTools() {
        if (pendingTools.isNotEmpty()) {
            pendingTools.clear()
            basePhase = ObservedPhase.ToolCompleted
            lastNonErrorBasePhase = ObservedPhase.ToolCompleted
        }
    }

    private fun cancelActiveTurn() {
        if (pendingTools.isNotEmpty() || pendingAwait != null) {
            pendingTools.clear()
            pendingAwait = null
            lastNonErrorBasePhase = ObservedPhase.ToolCompleted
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
            is TurnRunnerAction.EnqueueClearPending -> enqueue(QueuedCmd.ClearPending(action.id))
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

        var continuation = false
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
                    !buggyRequireResumeForBypass && next is QueuedCmd.ClearPending -> prefixLength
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
                        lastNonErrorBasePhase = ObservedPhase.UserMessage
                        pendingSampleInputs += cmd.id
                        continuation = true
                        continue
                    }
                    is QueuedCmd.AwaitTimeout -> {
                        if (phase == ObservedPhase.AwaitPending && pendingAwait == cmd.callId) {
                            pendingAwait = null
                            basePhase = ObservedPhase.ToolCompleted
                            lastNonErrorBasePhase = ObservedPhase.ToolCompleted
                            continuation = true
                        }
                        continue
                    }
                    is QueuedCmd.Resume -> {
                        if (phase == ObservedPhase.Error && !canRequestLlm(lastNonErrorBasePhase)) {
                            errorCodes += cmd.id to "PRECONDITION_FAILED"
                            continue
                        }
                        if (phase == ObservedPhase.ToolPending) {
                            pendingTools.clear()
                            basePhase = ObservedPhase.ToolCompleted
                            lastNonErrorBasePhase = ObservedPhase.ToolCompleted
                        }
                        val postPhase = effectivePhase()
                        if (canRequestLlm(postPhase)) {
                            continuation = true
                        } else {
                            continuation = false
                            pendingSampleInputs.clear()
                        }
                        continue
                    }
                    is QueuedCmd.ClearPending -> {
                        if (phase == ObservedPhase.ToolPending || phase == ObservedPhase.AwaitPending) {
                            pendingTools.clear()
                            pendingAwait = null
                            basePhase = ObservedPhase.ToolCompleted
                            lastNonErrorBasePhase = ObservedPhase.ToolCompleted
                        }
                        continuation = false
                        pendingSampleInputs.clear()
                        continue
                    }
                    is QueuedCmd.Reconfigure -> {
                        if (cmd.model != activeModel) {
                            val hadPending = pendingTools.isNotEmpty() || pendingAwait != null
                            val hadAwait = pendingAwait != null
                            if (hadPending) {
                                pendingTools.clear()
                                pendingAwait = null
                                basePhase = ObservedPhase.ToolCompleted
                                lastNonErrorBasePhase = ObservedPhase.ToolCompleted
                            }
                            activeModel = cmd.model
                            continuation = continuation || hadAwait
                        }
                        continue
                    }
                }
            }

            val phaseAfterCmd = effectivePhase()
            if (phaseAfterCmd == ObservedPhase.ToolPending) {
                settleOrdinaryTools()
                continuation = false
                pendingSampleInputs.clear()
                continue
            }

            if (continuation && canRequestLlm(phaseAfterCmd)) {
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
                        lastNonErrorBasePhase = ObservedPhase.AssistantFinal
                        continuation = false
                    }
                    is SampleOutcome.ParkAwait -> {
                        nextSampleOutcome = SampleOutcome.Finish
                        pendingAwait = outcome.callId
                        continuation = false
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

    override suspend fun dequeueHead(agentId: AgentId, leaseId: TurnLeaseId, claim: ControlClaim): Boolean {
        if (cancelBeforeNextDequeue) {
            cancelBeforeNextDequeue = false
            delegate.signalCancel(agentId, leaseId)
        }
        return delegate.dequeueHead(agentId, leaseId, claim).also {
            if (it) consumed += claim.control.commandId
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
            is TurnRunnerAction.EnqueueClearPending -> {
                rawStore.enqueueControl(testAgent, TurnControl.ClearPending(action.id, null))
                lastOutcome = StepOutcome.Ok
            }
            is TurnRunnerAction.EnqueueReconfigure -> {
                rawStore.enqueueControl(
                    testAgent,
                    TurnControl.ReconfigureExecution(action.id, null, ResponsesPatch(model = OpenAiModelId(action.model))),
                )
                lastOutcome = StepOutcome.Ok
            }
            is TurnRunnerAction.InjectPendingTool -> {
                if (rawStore.getTurnState(testAgent) == TurnState.NotActive) {
                    val current = storage.getUnstableAtOrNull(storage.latestIndex()).orEmpty()
                    if (current.none { it is PendingPlanUpdate && it.callId == action.callId }) {
                        val snapshot = UnstableSnapshot(current + pendingPlanForTest(action.callId))
                        val frontier = storage.currentMainTrackFrontier()
                        if (frontier.turnClock.value == 0L) {
                            storage.append(snapshot)
                        } else {
                            val lease = "inject-tool-${action.callId}-${frontier.turnClock.value}"
                            val (_, nextFrontier) = storage.beginTurn(lease)
                            storage.commitIfAt(nextFrontier.revertClock, nextFrontier.turnClock, nextFrontier.mainTrackIndex, listOf(snapshot), expectedLeaseId = lease)
                            storage.stopTurn(nextFrontier.turnClock, lease)
                        }
                    }
                }
                lastOutcome = StepOutcome.Ok
            }
            is TurnRunnerAction.InjectPendingAwait -> {
                if (rawStore.getTurnState(testAgent) == TurnState.NotActive) {
                    val current = storage.getUnstableAtOrNull(storage.latestIndex()).orEmpty()
                    if (current.none { it is PendingAwait }) {
                        val snapshot = UnstableSnapshot(current + pendingAwait(action.callId))
                        val frontier = storage.currentMainTrackFrontier()
                        if (frontier.turnClock.value == 0L) {
                            storage.append(snapshot)
                        } else {
                            val lease = "inject-await-${action.callId}-${frontier.turnClock.value}"
                            val (_, nextFrontier) = storage.beginTurn(lease)
                            storage.commitIfAt(nextFrontier.revertClock, nextFrontier.turnClock, nextFrontier.mainTrackIndex, listOf(snapshot), expectedLeaseId = lease)
                            storage.stopTurn(nextFrontier.turnClock, lease)
                        }
                    }
                }
                lastOutcome = StepOutcome.Ok
            }
            is TurnRunnerAction.EnqueueAwaitTimeout -> {
                rawStore.enqueueControl(
                    testAgent,
                    TurnControl.AwaitTimeout(action.id, storage.currentHead().revertClock, action.callId),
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

private fun createTurnRunnerSut(infra: SharedTestInfra): TurnRunnerSut {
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
                rawStore.signalCancel(testAgent, active.leaseId)
            }
            awaitCancellation()
        }
        val frontier = currentFrontier()
        val b = turn.beforeInputsIndex
        val texts = if (b != null && b < frontier.mainTrackIndex) {
            storage.getCommitsIn(
                (b + 1)..frontier.mainTrackIndex,
                setOf(AgentCommitType.UserMessage),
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
                        StableAssistantMessage(
                            listOf(ContentItem.OutputText("ok-${sampleInputs.size}")),
                            phase = MessagePhase.FinalAnswer,
                        ),
                    ),
                )
                RequestFinish.Finish
            }
            is SampleOutcome.ParkAwait -> {
                controller.nextOutcome = SampleOutcome.Finish
                commit(currentFrontier(), listOf(UnstableSnapshot(listOf(pendingAwait(outcome.callId)))))
                RequestFinish.Continue
            }
        }
    }) {
        override suspend fun completeToolCall(host: ProviderHost, completed: AgentCommit.CompletedTool): Int =
            responses.completeToolCall(host, completed)

        override suspend fun clearPending(
            host: ProviderHost,
            message: String,
            includeAwaits: Boolean,
            onCommitted: (Int) -> Unit,
        ): Int = responses.clearPending(host, message, includeAwaits, onCommitted)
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
    AgentState.Resuming -> error("Unexpected Resuming in safepoint suite")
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
    "toolpending-clearpending-bypasses-steer" to listOf(
        TurnRunnerAction.InjectPendingTool("t1"),
        TurnRunnerAction.EnqueueSteer("s1"),
        TurnRunnerAction.EnqueueClearPending("cp1"),
        TurnRunnerAction.EnqueueResume("r1"),
        TurnRunnerAction.Drain(),
        TurnRunnerAction.WatchdogEvict,
    ),
    "toolpending-head-reconfigure-settles-legacy-pending-and-runs-strict-fifo" to listOf(
        TurnRunnerAction.InjectPendingTool("t1"),
        TurnRunnerAction.EnqueueReconfigure("cfg1", "m-settled-legacy"),
        TurnRunnerAction.EnqueueClearPending("cp1"),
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
            in 36..44 -> TurnRunnerAction.EnqueueClearPending("cp-$id")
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

// Local TestBalloon stateMachineSuite runner matching :utils-test-model-dsl semantics so this suite
// remains strictly inside agent-runtime/composition/src/test/ without editing build.gradle.kts.
private fun <Model, Sut, Action, Observation> TestSuiteScope.turnRunnerStateMachineSuite(
    name: String,
    modelFactory: () -> Model,
    sutFactory: suspend () -> Sut,
    actions: (Random) -> List<Action>,
    applyModel: (Model, Action) -> Unit,
    applySut: suspend (Sut, Action) -> Unit,
    observeModel: (Model) -> Observation,
    observeSut: suspend (Sut) -> Observation,
    invariants: List<suspend (Model, Sut) -> Unit>,
    edgeCases: Map<String, List<Action>>,
    seeds: List<Long>,
    seedOverride: Long?,
    closeSut: suspend (Sut) -> Unit,
) {
    val selectedSeeds = seedOverride?.let { listOf(it) } ?: seeds.distinct()
    require(edgeCases.isNotEmpty() || selectedSeeds.isNotEmpty()) { "$name has no cases" }
    testSuite(name) {
        if (seedOverride == null) {
            for ((label, trace) in edgeCases) {
                test("edge $label") {
                    checkTrace("edge case: $label", trace) { candidate ->
                        replayTrace(
                            candidate, modelFactory, sutFactory,
                            applyModel, applySut, observeModel, observeSut, invariants, closeSut,
                        )
                    }
                }
            }
        }
        for (seed in selectedSeeds) {
            test("seed $seed") {
                val trace = actions(Random(seed))
                checkTrace("KODEX_TEST_SEED=$seed", trace) { candidate ->
                    replayTrace(
                        candidate, modelFactory, sutFactory,
                        applyModel, applySut, observeModel, observeSut, invariants, closeSut,
                    )
                }
            }
        }
    }
}

private data class Divergence(
    val step: Int,
    val check: String,
    val diff: String,
    val cause: Throwable? = null,
) {
    fun sameKind(other: Divergence): Boolean = check == other.check && cause?.let { it::class } == other.cause?.let { it::class }
}

private suspend inline fun captureFailure(block: () -> Unit): Throwable? =
    try {
        block()
        null
    } catch (error: CancellationException) {
        throw error
    } catch (error: AssertionError) {
        error
    } catch (error: Exception) {
        error
    }

private suspend fun <Model, Sut, Action, Observation> replayTrace(
    trace: List<Action>,
    modelFactory: () -> Model,
    sutFactory: suspend () -> Sut,
    applyModel: (Model, Action) -> Unit,
    applySut: suspend (Sut, Action) -> Unit,
    observeModel: (Model) -> Observation,
    observeSut: suspend (Sut) -> Observation,
    invariants: List<suspend (Model, Sut) -> Unit>,
    closeSut: suspend (Sut) -> Unit,
): Divergence? {
    val model = modelFactory()
    val sut = sutFactory()
    var primary: Throwable? = null
    var divergence: Divergence? = null
    try {
        for ((step, action) in trace.withIndex()) {
            applyModel(model, action)
            val expected = observeModel(model)
            captureFailure { applySut(sut, action) }?.let {
                return Divergence(step, "SUT action", "expected: $expected\nactual: threw $it", it).also { divergence = it }
            }
            var actual: Observation? = null
            captureFailure { actual = observeSut(sut) }?.let {
                return Divergence(step, "SUT observation", "expected: $expected\nactual: threw $it", it).also { divergence = it }
            }
            if (expected != actual) {
                return Divergence(step, "observable state", "expected: $expected\nactual:   $actual").also { divergence = it }
            }
            for ((index, invariant) in invariants.withIndex()) {
                captureFailure { invariant(model, sut) }?.let {
                    return Divergence(step, "invariant ${index + 1}", "expected: $expected\nactual:   $actual\n$it", it)
                        .also { divergence = it }
                }
            }
        }
        return null
    } catch (error: Throwable) {
        primary = error
        throw error
    } finally {
        try {
            withContext(NonCancellable) { closeSut(sut) }
        } catch (error: Throwable) {
            if (primary != null) {
                primary.addSuppressed(error)
            } else {
                divergence?.let { error.addSuppressed(AssertionError("${it.check} at step ${it.step + 1}\n${it.diff}", it.cause)) }
                throw error
            }
        }
    }
}

private suspend fun <Action> checkTrace(
    reproduction: String,
    original: List<Action>,
    replay: suspend (List<Action>) -> Divergence?,
) {
    val first = replay(original) ?: return
    var minimal = original.take(first.step + 1)
    var failure = first
    var partitions = 2
    while (minimal.isNotEmpty()) {
        val chunkSize = 1 + (minimal.size - 1) / partitions
        var reduced = false
        for (start in minimal.indices step chunkSize) {
            val end = start + minOf(chunkSize, minimal.size - start)
            val candidate = minimal.take(start) + minimal.drop(end)
            val result = replay(candidate)
            if (result != null && result.sameKind(first)) {
                minimal = candidate.take(result.step + 1)
                failure = result
                partitions = maxOf(2, partitions - 1)
                reduced = true
                break
            }
        }
        if (!reduced) {
            if (chunkSize == 1) break
            partitions += minOf(partitions, minimal.size - partitions)
        }
    }
    throw AssertionError(
        buildString {
            appendLine("State machine failed ($reproduction)")
            appendLine("Original action trace: $original")
            appendLine("Minimal failing action trace: $minimal")
            appendLine("First divergent step in original trace: ${first.step + 1} (${original[first.step]}) [${first.check}]")
            appendLine(first.diff)
            appendLine("First divergent step in minimal trace: ${failure.step + 1} (${minimal[failure.step]}) [${failure.check}]")
            append(failure.diff)
        },
        first.cause,
    )
}
