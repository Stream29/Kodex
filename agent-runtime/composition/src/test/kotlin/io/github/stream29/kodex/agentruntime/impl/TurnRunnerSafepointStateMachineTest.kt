package io.github.stream29.kodex.agentruntime.impl

import de.infix.testBalloon.framework.core.TestSuiteScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentruntime.contract.AgentRuntime
import io.github.stream29.kodex.agentruntime.contract.AwaitTarget
import io.github.stream29.kodex.agentruntime.contract.EventRouter
import io.github.stream29.kodex.agentruntime.contract.EventSelection
import io.github.stream29.kodex.agentruntime.contract.EventSelectionRequest
import io.github.stream29.kodex.agentruntime.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.ProviderHost
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstate.contract.getStateAt
import io.github.stream29.kodex.agentstate.impl.ResponsesLlmProvider
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingPlanUpdate
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.contract.getUnstableAtOrNull
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.ControlClaim
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent.Patch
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
import io.github.stream29.kodex.openai.OpenAiResult
import io.github.stream29.kodex.openai.PlanItemArg
import io.github.stream29.kodex.openai.StepStatus
import io.github.stream29.kodex.openai.UpdatePlanArgs
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.openai.modelcatalog.OpenAiModelCatalogStore
import io.github.stream29.kodex.openai.modelcatalog.ownedOpenAiModelCatalog
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.awaitevent.AwaitEventInput
import io.github.stream29.kodex.tool.unifiedexec.EnvironmentTerminalRef
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

private val defaultTurnRunnerSeeds: List<Long> = (1L..100L).toList()

val turnRunnerSafepointStateMachineTest by testSuite {
    val infra = testFixture {
        val scope = CoroutineScope(SupervisorJob())
        val client = mockOpenAiClient { listModels { OpenAiResult.Success(ModelsResponse()) } }
        val catalog = scope.ownedOpenAiModelCatalog(client)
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
                val state = sut.rawStore.getTurnState(testAgent)
                if (model.leaseHeld) {
                    assertIs<TurnState.Active>(state, "Expected active lease while BlockedPendingTools is unrecovered")
                } else {
                    assertEquals(TurnState.NotActive, state, "Lease must be released whenever not blocked on pending tools")
                }
            },
            // Invariant 2: Stopped-edge clocks are strictly increasing and bounded by turnClock.
            { model, sut ->
                val clocks = sut.stoppedEdgeClocks()
                assertEquals(clocks, clocks.distinct().sorted(), "Stopped edges must be strictly increasing without duplicates")
                assertTrue(clocks.all { it in 1L..model.turnClock }, "Stopped edges $clocks exceed turnClock=${model.turnClock}")
            },
            // Invariant 3: Durable 8-state projection and turn_clock agree with the reference model.
            { model, sut ->
                val frontier = sut.storage.currentMainTrackFrontier()
                assertEquals(model.turnClock, frontier.turnClock.value, "Durable turnClock mismatch")
                assertEquals(model.effectivePhase(), projectPhase(sut.storage.getStateAt(frontier.revertClock, frontier.mainTrackIndex)))
            },
            // Invariant 4: Zero leaked child coroutines after Drain (including AwaitPending lease release).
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
        val buggyModel = { SafepointOracleModel(buggyAllowNonResumeBypass = true) }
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
        // Noise actions before InjectPendingTool and the trailing Resume are irrelevant and must shrink away.
        assertTrue("noise-cfg" !in report.substringAfter("Minimal failing action trace:"), report)
        assertTrue("InjectPendingTool(callId=tool-1)" in report.substringAfter("Minimal failing action trace:"), report)
        assertTrue("EnqueueSteer(id=s1)" in report.substringAfter("Minimal failing action trace:"), report)
        assertTrue("EnqueueClearPending(id=cp1)" in report.substringAfter("Minimal failing action trace:"), report)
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
}

private enum class CancelPoint {
    None,
    BeforeDequeue,
    DuringSample,
}

private sealed interface SampleOutcome {
    data object Finish : SampleOutcome
    data class ParkAwait(val callId: String, val terminalSlot: Int) : SampleOutcome
}

private enum class StepOutcome {
    Ok,
    Finished,
    ParkedAwait,
    Cancelled,
    BlockedPendingTools,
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
    data class InjectPendingAwait(val callId: String, val terminalSlot: Int) : TurnRunnerAction
    data class EmitTerminalExit(val terminalSlot: Int) : TurnRunnerAction
    data class Drain(
        val cancelPoint: CancelPoint = CancelPoint.None,
        val sampleOutcome: SampleOutcome = SampleOutcome.Finish,
    ) : TurnRunnerAction
    data object WatchdogEvict : TurnRunnerAction
}

private data class TurnRunnerObservation(
    val phase: ObservedPhase,
    val queue: List<String>,
    val leaseHeld: Boolean,
    val turnClock: Long,
    val stoppedEdges: List<Long>,
    val activeModel: String,
    val sampleInputs: List<List<String>>,
    val errorCodes: List<Pair<String, String>>,
    val lastOutcome: StepOutcome,
)

private sealed interface QueuedCmd {
    val id: String
    data class Steer(override val id: String) : QueuedCmd
    data class Resume(override val id: String) : QueuedCmd
    data class ClearPending(override val id: String) : QueuedCmd
    data class Reconfigure(override val id: String, val model: String) : QueuedCmd
}

/**
 * Independent pure-Kotlin reference state machine for TurnRunner's safepoint priority:
 *   1. Cancelling preemption (leaves untouched queue in FIFO, releases lease, emits stopped edge)
 *   2. ToolPending bypass (when head is Steer, ONLY a Resume immediately after the leading Steer
 *      prefix may bypass; any non-Steer before Resume blocks bypass -> BlockedPendingTools)
 *   3. Strict FIFO otherwise
 * Plus AwaitPending lease release (zero lease, zero watchdog entry, stopped edge emitted, durable wakeup).
 */
private class SafepointOracleModel(
    private val buggyAllowNonResumeBypass: Boolean = false,
) {
    private enum class WatchdogState { None, QueuedWork, ExpiredTurnClaim }

    private var basePhase: ObservedPhase = ObservedPhase.Empty
    private val pendingTools = mutableSetOf<String>()
    private var pendingAwait: Pair<String, Int>? = null
    private val emittedTerminals = mutableSetOf<Int>()
    private val queue = mutableListOf<QueuedCmd>()
    private val admittedIds = mutableSetOf<String>()
    var leaseHeld: Boolean = false
        private set
    private var watchdogState: WatchdogState = WatchdogState.None
    var turnClock: Long = 0L
        private set
    private val stoppedEdges = mutableListOf<Long>()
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
        phase == ObservedPhase.UserMessage || phase == ObservedPhase.ToolCompleted

    fun apply(action: TurnRunnerAction) {
        when (action) {
            is TurnRunnerAction.EnqueueSteer -> enqueue(QueuedCmd.Steer(action.id))
            is TurnRunnerAction.EnqueueResume -> enqueue(QueuedCmd.Resume(action.id))
            is TurnRunnerAction.EnqueueClearPending -> enqueue(QueuedCmd.ClearPending(action.id))
            is TurnRunnerAction.EnqueueReconfigure -> enqueue(QueuedCmd.Reconfigure(action.id, action.model))
            is TurnRunnerAction.InjectPendingTool -> {
                if (!leaseHeld && action.callId !in pendingTools) {
                    pendingTools += action.callId
                }
                lastOutcome = StepOutcome.Ok
            }
            is TurnRunnerAction.InjectPendingAwait -> {
                if (!leaseHeld && pendingAwait == null) {
                    pendingAwait = action.callId to action.terminalSlot
                }
                lastOutcome = StepOutcome.Ok
            }
            is TurnRunnerAction.EmitTerminalExit -> {
                emittedTerminals += action.terminalSlot
                lastOutcome = StepOutcome.Ok
            }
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
        var cancelBeforeDequeueArmed = cancelPoint == CancelPoint.BeforeDequeue
        var cancelDuringSampleArmed = cancelPoint == CancelPoint.DuringSample
        var nextSampleOutcome = initialSampleOutcome

        while (true) {
            val phase = effectivePhase()
            if (phase == ObservedPhase.AwaitPending) {
                val await = pendingAwait
                if (await != null && await.second in emittedTerminals) {
                    pendingAwait = null
                    basePhase = ObservedPhase.ToolCompleted
                    continuation = true
                    continue
                }
            }

            // Safepoint candidate selection:
            // ToolPending with leading Steer allows ONLY the first Resume immediately following the leading Steer prefix.
            val candidateIndex: Int = if (phase == ObservedPhase.ToolPending && queue.firstOrNull() is QueuedCmd.Steer) {
                val firstNonSteer = queue.indexOfFirst { it !is QueuedCmd.Steer }
                when {
                    firstNonSteer <= 0 -> -1
                    queue[firstNonSteer] is QueuedCmd.Resume -> firstNonSteer
                    buggyAllowNonResumeBypass && queue[firstNonSteer] is QueuedCmd.ClearPending -> firstNonSteer
                    else -> -1
                }
            } else {
                if (queue.isEmpty()) -1 else 0
            }

            var inputs = emptyList<String>()
            if (candidateIndex >= 0) {
                if (cancelBeforeDequeueArmed) {
                    // Priority 1: Cancelling preempts before dequeue; queue stays untouched.
                    leaseHeld = false
                    watchdogState = WatchdogState.None
                    stoppedEdges += turnClock
                    lastOutcome = StepOutcome.Cancelled
                    return
                }
                val cmd = queue.removeAt(candidateIndex)
                when (cmd) {
                    is QueuedCmd.Steer -> {
                        if (phase == ObservedPhase.AwaitPending) {
                            pendingAwait = null
                        }
                        basePhase = ObservedPhase.UserMessage
                        inputs = listOf(cmd.id)
                        continuation = true
                    }
                    is QueuedCmd.Resume -> {
                        if (phase == ObservedPhase.ToolPending) {
                            pendingTools.clear()
                            basePhase = ObservedPhase.ToolCompleted
                        }
                        continuation = phase != ObservedPhase.AwaitPending
                        continue
                    }
                    is QueuedCmd.ClearPending -> {
                        if (phase == ObservedPhase.ToolPending || phase == ObservedPhase.AwaitPending) {
                            pendingTools.clear()
                            pendingAwait = null
                            basePhase = ObservedPhase.ToolCompleted
                        }
                        continue
                    }
                    is QueuedCmd.Reconfigure -> {
                        if (phase == ObservedPhase.ToolPending || phase == ObservedPhase.AwaitPending) {
                            errorCodes += cmd.id to "PendingTools"
                        } else {
                            activeModel = cmd.model
                        }
                        continue
                    }
                }
            }

            val phaseAfterCmd = effectivePhase()
            if (inputs.isNotEmpty() || (continuation && canRequestLlm(phaseAfterCmd))) {
                if (cancelDuringSampleArmed) {
                    // Priority 1: Cancelling preempts during sampling; remaining queue stays untouched.
                    leaseHeld = false
                    watchdogState = WatchdogState.None
                    stoppedEdges += turnClock
                    lastOutcome = StepOutcome.Cancelled
                    return
                }
                sampleInputs += inputs
                when (val outcome = nextSampleOutcome) {
                    SampleOutcome.Finish -> {
                        basePhase = ObservedPhase.AssistantFinal
                        continuation = false
                    }
                    is SampleOutcome.ParkAwait -> {
                        nextSampleOutcome = SampleOutcome.Finish
                        pendingAwait = outcome.callId to outcome.terminalSlot
                        continuation = true
                    }
                }
                continue
            }

            if (phaseAfterCmd == ObservedPhase.ToolPending && queue.isNotEmpty()) {
                // Blocked on ToolPending with non-bypassable controls; lease remains active for Watchdog.
                lastOutcome = StepOutcome.BlockedPendingTools
                return
            }

            // Idle or AwaitPending park: release lease, remove watchdog entry, emit stopped edge.
            leaseHeld = false
            watchdogState = WatchdogState.None
            stoppedEdges += turnClock
            lastOutcome = if (phaseAfterCmd == ObservedPhase.AwaitPending) StepOutcome.ParkedAwait else StepOutcome.Finished
            return
        }
    }

    fun observe(): TurnRunnerObservation = TurnRunnerObservation(
        phase = effectivePhase(),
        queue = queue.map { it.id },
        leaseHeld = leaseHeld,
        turnClock = turnClock,
        stoppedEdges = stoppedEdges.toList(),
        activeModel = activeModel,
        sampleInputs = sampleInputs.toList(),
        errorCodes = errorCodes.toList(),
        lastOutcome = lastOutcome,
    )
}

private class DurableTestEventRouter : EventRouter {
    private data class Group(val request: EventSelectionRequest, val selection: EventSelection)

    private val selections = MutableStateFlow<Map<String, Group>>(emptyMap())
    private val emittedPayloads = mutableMapOf<String, JsonElement>()
    val emittedKeys = mutableListOf<String>()

    override suspend fun await(request: EventSelectionRequest): EventSelection = synchronized(this) {
        selections.value[request.groupId]?.selection?.let { return@synchronized it }
        val already = request.eventKeys.firstOrNull { it in emittedPayloads }
        val initial = if (already != null) {
            EventSelection.Won.Event(already, emittedPayloads.getValue(already))
        } else {
            EventSelection.Pending
        }
        selections.value += request.groupId to Group(request, initial)
        initial
    }

    override fun observe(groupId: String) = selections.map { it[groupId]?.selection }

    override suspend fun emit(key: String, payload: JsonElement) = synchronized(this) {
        emittedKeys += key
        emittedPayloads[key] = payload
        selections.value = selections.value.mapValues { (_, group) ->
            if (group.selection == EventSelection.Pending && key in group.request.eventKeys) {
                group.copy(selection = EventSelection.Won.Event(key, payload))
            } else {
                group
            }
        }
    }

    override suspend fun cancelWaitersForAgent(agentId: AgentId, target: AwaitTarget?) = synchronized(this) {
        selections.value = selections.value.mapValues { (_, group) ->
            if (group.selection == EventSelection.Pending &&
                group.request.target?.agentId == agentId &&
                (target == null || group.request.target == target)
            ) {
                group.copy(selection = EventSelection.Cancelled)
            } else {
                group
            }
        }
    }
}

private class HookedTurnStore(
    val delegate: InMemoryTurnStore,
) : TurnStore by delegate {
    var cancelBeforeNextDequeue: Boolean = false
    val recordedErrors = mutableListOf<Pair<String, String>>()

    override suspend fun dequeueHead(agentId: AgentId, leaseId: TurnLeaseId, claim: ControlClaim): Boolean {
        if (cancelBeforeNextDequeue) {
            cancelBeforeNextDequeue = false
            delegate.signalCancel(agentId, leaseId)
        }
        return delegate.dequeueHead(agentId, leaseId, claim)
    }

    override suspend fun publishTurnError(agentId: AgentId, error: TurnError) {
        recordedErrors += error.commandId to error.code
        delegate.publishTurnError(agentId, error)
    }
}

private class TurnRunnerSut(
    val runtime: AgentRuntime,
    val rawStore: InMemoryTurnStore,
    val store: HookedTurnStore,
    val storage: MutableKodexAgentStorage,
    val router: DurableTestEventRouter,
    val nowMs: AtomicLong,
    val terminals: List<EnvironmentTerminalRef>,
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
                    TurnControl.ReconfigureExecution(action.id, null, Patch.Model(OpenAiModelId(action.model))),
                )
                lastOutcome = StepOutcome.Ok
            }
            is TurnRunnerAction.InjectPendingTool -> {
                if (rawStore.getTurnState(testAgent) == TurnState.NotActive) {
                    val current = storage.getUnstableAtOrNull(storage.latestIndex()).orEmpty()
                    if (current.none { it is PendingPlanUpdate && it.callId == action.callId }) {
                        storage.append(UnstableSnapshot(current + pendingPlanForTest(action.callId)))
                    }
                }
                lastOutcome = StepOutcome.Ok
            }
            is TurnRunnerAction.InjectPendingAwait -> {
                if (rawStore.getTurnState(testAgent) == TurnState.NotActive) {
                    val current = storage.getUnstableAtOrNull(storage.latestIndex()).orEmpty()
                    if (current.none { it is PendingAwait }) {
                        val wait = PendingAwait(
                            callId = action.callId,
                            arguments = AwaitEventArguments(
                                listOf(AwaitEventInput.TerminalExited(terminals[action.terminalSlot]), AwaitEventInput.UserMessage),
                                "wait-${action.callId}",
                            ),
                        )
                        storage.append(UnstableSnapshot(current + wait))
                    }
                }
                lastOutcome = StepOutcome.Ok
            }
            is TurnRunnerAction.EmitTerminalExit -> {
                val ref = terminals[action.terminalSlot]
                router.emit(
                    "terminal:${ref.value}:exited",
                    buildJsonObject {
                        put("status", "exited")
                        put("exitCode", 0)
                    },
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
                } catch (_: RecoverableTurnInterruptionException) {
                    StepOutcome.BlockedPendingTools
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
                    else -> StepOutcome.WatchdogClaimedQueued
                }
            }
        }
    }

    fun stoppedEdgeClocks(): List<Long> = router.emittedKeys.mapNotNull { key ->
        val prefix = "agent:${testAgent.value}:turn:"
        val suffix = ":stopped"
        if (key.startsWith(prefix) && key.endsWith(suffix)) {
            key.removePrefix(prefix).removeSuffix(suffix).toLongOrNull()
        } else {
            null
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
            leaseHeld = leaseHeld,
            turnClock = frontier.turnClock.value,
            stoppedEdges = stoppedEdgeClocks(),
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
    val router = DurableTestEventRouter()
    val terminals = List(4) { EnvironmentTerminalRef.random() }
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
        val texts = turn.inputs.filterIsInstance<StableUserMessage>().map { msg ->
            msg.content.filterIsInstance<ContentItem.InputText>().single().text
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
                val wait = PendingAwait(
                    callId = outcome.callId,
                    arguments = AwaitEventArguments(
                        listOf(AwaitEventInput.TerminalExited(terminals[outcome.terminalSlot]), AwaitEventInput.UserMessage),
                        "park-${outcome.callId}",
                    ),
                )
                commit(currentFrontier(), listOf(UnstableSnapshot(listOf(wait))))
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
        router = router,
        catalog = infra.catalog,
        client = infra.client,
        provider = provider,
    )
    return TurnRunnerSut(runtime, rawStore, hookedStore, storage, router, now, terminals, sampleInputs, controller)
}

private fun projectPhase(state: AgentState): ObservedPhase = when (state) {
    AgentState.Empty -> ObservedPhase.Empty
    AgentState.UserMessage -> ObservedPhase.UserMessage
    is AgentState.ToolPending -> ObservedPhase.ToolPending
    is AgentState.AwaitPending -> ObservedPhase.AwaitPending
    AgentState.ToolCompleted -> ObservedPhase.ToolCompleted
    AgentState.AssistantFinal -> ObservedPhase.AssistantFinal
    AgentState.AssistantCommentary -> error("Unexpected AssistantCommentary in safepoint suite")
    AgentState.Compacted -> error("Unexpected Compacted in safepoint suite")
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
    "toolpending-non-steer-before-resume-blocks-bypass" to listOf(
        TurnRunnerAction.InjectPendingTool("t1"),
        TurnRunnerAction.EnqueueSteer("s1"),
        TurnRunnerAction.EnqueueReconfigure("cfg1", "m-blocked"),
        TurnRunnerAction.EnqueueResume("r1"),
        TurnRunnerAction.Drain(),
        TurnRunnerAction.Drain(),
        TurnRunnerAction.WatchdogEvict,
    ),
    "toolpending-clearpending-behind-steer-does-not-bypass" to listOf(
        TurnRunnerAction.InjectPendingTool("t1"),
        TurnRunnerAction.EnqueueSteer("s1"),
        TurnRunnerAction.EnqueueClearPending("cp1"),
        TurnRunnerAction.EnqueueResume("r1"),
        TurnRunnerAction.Drain(),
        TurnRunnerAction.WatchdogEvict,
    ),
    "toolpending-head-reconfigure-and-clearpending-run-strict-fifo" to listOf(
        TurnRunnerAction.InjectPendingTool("t1"),
        TurnRunnerAction.EnqueueReconfigure("cfg1", "m-rejected"),
        TurnRunnerAction.EnqueueClearPending("cp1"),
        TurnRunnerAction.EnqueueSteer("s1"),
        TurnRunnerAction.EnqueueReconfigure("cfg2", "m-applied"),
        TurnRunnerAction.Drain(),
    ),
    "toolpending-mixed-await-resume-transitions-to-awaitpending-and-releases-lease" to listOf(
        TurnRunnerAction.InjectPendingAwait("aw1", terminalSlot = 0),
        TurnRunnerAction.InjectPendingTool("t1"),
        TurnRunnerAction.EnqueueResume("r1"),
        TurnRunnerAction.Drain(),
        TurnRunnerAction.WatchdogEvict,
        TurnRunnerAction.EmitTerminalExit(terminalSlot = 0),
        TurnRunnerAction.Drain(),
    ),
    "awaitpending-parks-releases-lease-no-watchdog-and-wakes-on-event" to listOf(
        TurnRunnerAction.EnqueueSteer("s1"),
        TurnRunnerAction.Drain(sampleOutcome = SampleOutcome.ParkAwait("aw-park", terminalSlot = 1)),
        TurnRunnerAction.WatchdogEvict,
        TurnRunnerAction.EmitTerminalExit(terminalSlot = 1),
        TurnRunnerAction.Drain(),
    ),
    "awaitpending-steer-preempts-parked-await-strict-fifo" to listOf(
        TurnRunnerAction.InjectPendingAwait("aw2", terminalSlot = 2),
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
    return List(length) {
        val id = "cmd-${++seq}"
        when (random.nextInt(100)) {
            in 0..21 -> TurnRunnerAction.EnqueueSteer("s-$id")
            in 22..35 -> TurnRunnerAction.EnqueueResume("r-$id")
            in 36..44 -> TurnRunnerAction.EnqueueClearPending("cp-$id")
            in 45..54 -> TurnRunnerAction.EnqueueReconfigure("cfg-$id", models[random.nextInt(models.size)])
            in 55..63 -> TurnRunnerAction.InjectPendingTool("tool-$id")
            in 64..70 -> TurnRunnerAction.InjectPendingAwait("await-$id", random.nextInt(4))
            in 71..77 -> TurnRunnerAction.EmitTerminalExit(random.nextInt(4))
            in 78..91 -> {
                val cancel = when (random.nextInt(10)) {
                    0 -> CancelPoint.BeforeDequeue
                    1 -> CancelPoint.DuringSample
                    else -> CancelPoint.None
                }
                val sample = if (cancel == CancelPoint.None && random.nextInt(4) == 0) {
                    SampleOutcome.ParkAwait("park-$id", random.nextInt(4))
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
