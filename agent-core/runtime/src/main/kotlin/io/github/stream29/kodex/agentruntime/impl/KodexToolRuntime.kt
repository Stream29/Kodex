package io.github.stream29.kodex.agentruntime.impl

import io.github.oshai.kotlinlogging.KLogger
import io.github.stream29.kodex.agentruntime.composition.WorkspaceMount
import io.github.stream29.kodex.agentruntime.composition.WorkspaceOwner
import io.github.stream29.kodex.agentruntime.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.DurablePosition
import io.github.stream29.kodex.agentstate.contract.PositionChanged
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.toFailedToolEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.toInterruptedToolEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.*
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.openai.client.contract.openAiFailureSummary
import io.github.stream29.kodex.tool.contract.*
import io.github.stream29.kodex.utils.coroutines.StorageHandoff
import io.github.stream29.kodex.tool.spawnterminal.*
import io.github.stream29.kodex.utils.logging.tool
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/** Narrow workspace mount and bounded availability-wait port decoupling [KodexToolRuntime] from `TurnOwner`. */
internal interface ToolWorkspaceAccess {
    fun mount(): WorkspaceMount?
    fun checkMount(original: WorkspaceMount)
    suspend fun lookup(mount: WorkspaceMount, id: String): WorkspaceOwner?
    suspend fun select(
        mount: WorkspaceMount,
        id: String,
        initial: WorkspaceOwner?,
        rejected: Long? = null,
        checkControl: (suspend () -> Unit)? = null,
    ): WorkspaceOwner?
    suspend fun replacement(
        mount: WorkspaceMount,
        id: String,
        rejected: Long,
        checkControl: (suspend () -> Unit)? = null,
    ): WorkspaceOwner? = select(mount, id, lookup(mount, id), rejected, checkControl)
        ?.takeIf { it.generation != null && it.generation != rejected }
}

private class YieldToControl : CancellationException("Control selected before tool dispatch.")
private class ToolOperationInterrupted : CancellationException("Tool operation interrupted for control yield.")

/** Survives a pre-dispatch control yield for the exact same `(leaseId, frontier, call)`, never across completion or revocation. */
private class WorkspaceToolPermit(
    private val workspace: ToolWorkspaceAccess,
    private val mount: WorkspaceMount,
    val leaseId: String,
    var frontier: MainTrackFrontier,
    var pending: PendingToolCall,
    private var checkControl: suspend () -> Unit,
    private var onBeforePatchAttempt: (suspend () -> String)? = null,
    private var onPatchOfflineBeforeDispatch: (suspend (String) -> Unit)? = null,
) : ToolDispatchPermit {
    private class Unsent(val generation: Long, val completion: AgentCommit.CompletedTool)
    private var unsent: Unsent? = null
    private var selected: ToolDispatchTarget? = null
    val hasUnsentAttempt: Boolean get() = unsent != null

    fun rebindCallbacks(
        checkControl: suspend () -> Unit,
        onBeforePatchAttempt: (suspend () -> String)?,
        onPatchOfflineBeforeDispatch: (suspend (String) -> Unit)?,
    ) {
        this.checkControl = checkControl
        this.onBeforePatchAttempt = onBeforePatchAttempt
        this.onPatchOfflineBeforeDispatch = onPatchOfflineBeforeDispatch
    }

    fun updatePosition(nextFrontier: MainTrackFrontier, nextPending: PendingToolCall) {
        frontier = nextFrontier
        pending = nextPending
    }

    fun requireOriginalMount() = workspace.checkMount(mount)

    private suspend fun ready() {
        checkControl()
        currentCoroutineContext().ensureActive()
        requireOriginalMount()
    }

    private fun notSent(id: String, owner: WorkspaceOwner?, reason: String): String {
        val name = owner?.displayName?.takeIf(String::isNotBlank)
        val label = if (name != null) "'$name' ($id)" else "'$id' (display name unavailable)"
        return "FAILED_NOT_DISPATCHED: Environment $label: $reason; command was NOT dispatched and no side effects occurred."
    }

    suspend fun beforeTerminal(id: String): String? {
        val owner = workspace.select(mount, id, workspace.lookup(mount, id), checkControl = checkControl)
        ready()
        return if (owner?.generation == null) notSent(id, owner, "no active connection") else null
    }

    override suspend fun dispatch(
        target: ToolDispatchTarget,
        revalidate: suspend () -> Boolean,
        failure: (String) -> AgentCommit.CompletedTool,
        attempt: suspend (Long?) -> ToolDispatchResult,
    ): AgentCommit.CompletedTool {
        val original = selected ?: target.also { selected = it }
        val id = original.environmentId
        requireOriginalMount()
        if (target.channelIdentity !== mount.channelIdentity) {
            throw RecoverableTurnInterruptionException("Tool gateway no longer belongs to the original mount.")
        }
        if (target != original) {
            val owner = workspace.lookup(mount, id)
            ready()
            return failure(notSent(id, owner, "original target or path changed"))
        }
        suspend fun authorized(owner: WorkspaceOwner?): AgentCommit.CompletedTool? {
            val sameTarget = revalidate()
            ready()
            return if (sameTarget) null else failure(notSent(id, owner, "original target or path changed"))
        }
        if (unsent == null) {
            val owner = workspace.select(mount, id, workspace.lookup(mount, id), checkControl = checkControl)
            authorized(owner)?.let { return it }
            val generation = owner?.generation ?: return failure(notSent(id, owner, "no active connection"))
            val attemptId = onBeforePatchAttempt?.invoke()
            val first = attempt(generation)
            if (!first.offlineBeforeDispatch) return first.completion
            // Confirmed same-attempt offline before dispatch: roll back MayHaveRun and record unsent before re-checking controls.
            if (attemptId != null) onPatchOfflineBeforeDispatch?.invoke(attemptId)
            unsent = Unsent(generation, first.completion)
        }
        val prior = checkNotNull(unsent)
        val replacement = workspace.replacement(mount, id, prior.generation, checkControl)
        authorized(replacement)?.let { return it }
        val nextGeneration = replacement?.generation ?: return prior.completion
        onBeforePatchAttempt?.invoke()
        return attempt(nextGeneration).completion
    }
}

/**
 * RL33 §4–5 single-call local tool runtime implementing [ToolCallDispatcher] for [ToolAndAwaitLayer].
 *
 * Executes only the head ordinary call authorized by T's active same-turn batch grant, keeping Patch
 * `NotDispatched -> MayHaveRun(attempt)` CAS, directory/mount permit checks, protected conditional
 * writes with lost-reply reconciliation, and `spawn_terminal` persisted `startedAt` -> 60s prepare
 * deadline -> await handoff without `TurnOwner` or history `bindingStarts` scans.
 */
internal class KodexToolRuntime(
    private val state: ToolAndAwaitStateAccess,
    private val controlView: ControlView,
    tools: List<Tool>,
    private val spawnTerminalClient: SpawnTerminalClient,
    private val clock: Clock,
    private val logger: KLogger,
    private val workspace: ToolWorkspaceAccess? = null,
    private val observeYield: (() -> Flow<Unit>)? = null,
    private val allocateInMemoryTerminalRef: (() -> ScriptRunRef)? = null,
) : ToolCallDispatcher {
    private val toolsByName: Map<ToolName, Tool> = ToolRouting.index(tools)
    private var activePermit: WorkspaceToolPermit? = null

    private enum class ToolSettlementWinner { Result, Interrupted }

    override fun clearBatchState() {
        activePermit = null
    }

    @OptIn(ExperimentalUuidApi::class)
    override suspend fun executeAuthorizedCall(
        position: DurablePosition,
        call: PendingToolCall,
        leaseId: String,
        settlement: TerminalSettlementAccess,
        shouldYieldBeforeDispatch: suspend () -> Boolean,
    ): ToolCallExecutionOutcome {
        require(position.boundary.status == TurnStatus.Open && leaseId.isNotBlank() && leaseId == state.leaseId) {
            "Tool execution requires an open turn matching the active lease."
        }
        require(position.execution.state is AgentState.ToolPending) {
            "Tool call ${call.callId} is not dispatchable in state ${position.execution.state}."
        }
        val headOrdinary = position.execution.pending.filterIsInstance<PendingToolCall>()
            .firstOrNull { it !is PendingAwaitRecord }
        require(headOrdinary == call) {
            "Authorized call ${call.callId} does not match current pending head ${headOrdinary?.callId}."
        }

        val dispatchRevoked = AtomicBoolean(false)
        var currentBoundary = position.boundary
        var currentPending: PendingToolCall = call
        var activeMayHaveRunBoundary: ExecutionBoundary? = null
        var confirmedPatchRollback: ConfirmedPatchRollbackTransition? = null

        suspend fun checkControl() {
            if (dispatchRevoked.get() || recoveryOperation { shouldYieldBeforeDispatch() }) throw YieldToControl()
            state.verifyOwnership()
            val fresh = recoveryOperation { state.readPosition() }
            val freshHead = fresh.execution.pending.filterIsInstance<PendingToolCall>()
                .firstOrNull { it !is PendingAwaitRecord }
            if (fresh.boundary.status != TurnStatus.Open ||
                fresh.boundary.frontier != currentBoundary.frontier ||
                fresh.boundary.pending != currentBoundary.pending ||
                freshHead != currentPending
            ) {
                throw PositionChanged()
            }
            currentBoundary = fresh.boundary
        }

        suspend fun transitionPatch(expectedPatch: PendingPatch, updatedPatch: PendingPatch): ExecutionBoundary {
            val afterBoundary = transitionPatchWithReconcile(currentBoundary, expectedPatch, updatedPatch, leaseId)
            currentBoundary = afterBoundary
            currentPending = updatedPatch
            activePermit?.updatePosition(afterBoundary.frontier, updatedPatch)
            return afterBoundary
        }

        val onBeforePatchAttempt: (suspend () -> String)? = if (call is PendingPatch) {
            {
                checkControl()
                val current = currentPending as PendingPatch
                check(current.dispatchState == PatchDispatchState.NotDispatched) {
                    "Cannot dispatch PendingPatch ${current.callId} from state ${current.dispatchState}."
                }
                confirmedPatchRollback = null
                activeMayHaveRunBoundary = null
                val attemptId = Uuid.random().toString()
                activeMayHaveRunBoundary = transitionPatch(
                    current,
                    current.copy(dispatchState = PatchDispatchState.MayHaveRun(attemptId)),
                )
                attemptId
            }
        } else null

        val onPatchOfflineBeforeDispatch: (suspend (String) -> Unit)? = if (call is PendingPatch) {
            { attemptId ->
                currentCoroutineContext().ensureActive()
                if (dispatchRevoked.get()) throw ToolOperationInterrupted()
                state.verifyOwnership()
                val current = currentPending as PendingPatch
                check(current.dispatchState == PatchDispatchState.MayHaveRun(attemptId)) {
                    "Cannot roll back PendingPatch ${current.callId} from state ${current.dispatchState} (expected attempt=$attemptId)."
                }
                val mayHaveRunBoundary = checkNotNull(activeMayHaveRunBoundary) {
                    "Missing confirmed MayHaveRun boundary for PendingPatch ${current.callId} (attempt=$attemptId)."
                }
                val rolledBack = current.copy(dispatchState = PatchDispatchState.NotDispatched)
                val rolledBackBoundary = transitionPatch(current, rolledBack)
                confirmedPatchRollback = ConfirmedPatchRollbackTransition(
                    call = rolledBack,
                    attemptId = attemptId,
                    mayHaveRunBoundary = mayHaveRunBoundary,
                    rolledBackBoundary = rolledBackBoundary,
                )
                activeMayHaveRunBoundary = null
            }
        } else null

        return try {
            state.verifyOwnership()
            activePermit?.let { existing ->
                if (existing.leaseId != leaseId || existing.frontier != currentBoundary.frontier || existing.pending != call) {
                    activePermit = null
                    throw PositionChanged()
                }
                existing.requireOriginalMount()
                existing.rebindCallbacks(::checkControl, onBeforePatchAttempt, onPatchOfflineBeforeDispatch)
            }
            checkControl()
            if (call is PendingPatch && call.dispatchState != PatchDispatchState.NotDispatched) {
                logger.tool(call.toolName, call.callId).runToolCall {
                    warn { "Skipping apply_patch redispatch because dispatchState=${call.dispatchState}." }
                    completeToolCallWithReconcile(currentBoundary, call, call.toInterruptedToolEvent(), leaseId)
                }
                activePermit = null
                return ToolCallExecutionOutcome.Settled
            }
            val needsWorkspace = call is PendingPatch || call is PendingReadMedia ||
                (call is PendingSpawnTerminal && call.boundTerminalOrNull() == null)
            if (activePermit == null && workspace != null && needsWorkspace) {
                activePermit = workspace.mount()?.let { mount ->
                    WorkspaceToolPermit(
                        workspace = workspace,
                        mount = mount,
                        leaseId = leaseId,
                        frontier = currentBoundary.frontier,
                        pending = call,
                        checkControl = ::checkControl,
                        onBeforePatchAttempt = onBeforePatchAttempt,
                        onPatchOfflineBeforeDispatch = onPatchOfflineBeforeDispatch,
                    )
                }
            }
            when (call) {
                is PendingInvalidToolCall -> logger.tool(call.toolName, call.callId).runToolCall {
                    warn { "Tool call input is invalid." }
                    completeToolCallWithReconcile(currentBoundary, call, call.completedEvent(), leaseId)
                }
                is PendingSpawnTerminal -> logger.tool(ToolRouting.requireName(call).toString(), call.callId).runToolCall {
                    executeSpawnTerminal(position, currentBoundary, call, leaseId, settlement, ::checkControl)
                }
                else -> {
                    val toolName = ToolRouting.requireName(call)
                    logger.tool(toolName.toString(), call.callId).runToolCall {
                        executeGenericToolCall(
                            pendingProvider = { currentPending },
                            boundaryProvider = { currentBoundary },
                            leaseId = leaseId,
                            dispatchRevoked = dispatchRevoked,
                            shouldYield = shouldYieldBeforeDispatch,
                            operation = {
                                if (activePermit == null && call is PendingPatch) onBeforePatchAttempt?.invoke()
                                toolsByName[toolName]?.handle(currentPending, activePermit)
                                    ?: currentPending.toFailedToolEvent("Unsupported tool call: $toolName")
                            },
                        )
                    }
                }
            }
            activePermit = null
            ToolCallExecutionOutcome.Settled
        } catch (_: YieldToControl) {
            try {
                currentCoroutineContext().ensureActive()
                state.verifyOwnership()
                val rollback = confirmedPatchRollback
                val canResumePermit = !dispatchRevoked.get() &&
                    (currentPending !is PendingPatch || currentPending.dispatchState == PatchDispatchState.NotDispatched) &&
                    if (rollback == null) {
                        currentBoundary.frontier == position.boundary.frontier &&
                            currentBoundary.pending == position.boundary.pending &&
                            currentPending == call
                    } else {
                        currentPending == rollback.call &&
                            currentBoundary.frontier == rollback.rolledBackBoundary.frontier &&
                            currentBoundary.pending == rollback.rolledBackBoundary.pending &&
                            activePermit?.let { permit ->
                                permit.leaseId == leaseId &&
                                    permit.frontier == rollback.rolledBackBoundary.frontier &&
                                    permit.pending == rollback.call &&
                                    permit.hasUnsentAttempt
                            } == true
                    }
                if (!canResumePermit) {
                    activePermit = null
                    ToolCallExecutionOutcome.DispatchRevoked
                } else {
                    ToolCallExecutionOutcome.YieldedBeforeDispatch(patchRollback = rollback)
                }
            } catch (failure: Throwable) {
                activePermit = null
                throw failure
            }
        } catch (_: ToolOperationInterrupted) {
            activePermit = null
            currentCoroutineContext().ensureActive()
            state.verifyOwnership()
            ToolCallExecutionOutcome.DispatchRevoked
        } catch (failure: Throwable) {
            activePermit = null
            throw failure
        }
    }

    @OptIn(ExperimentalUuidApi::class)
    private suspend fun KLogger.executeSpawnTerminal(
        initialPosition: DurablePosition,
        initialBoundary: ExecutionBoundary,
        pending: PendingSpawnTerminal,
        leaseId: String,
        settlement: TerminalSettlementAccess,
        checkControl: suspend () -> Unit,
    ) {
        val args = pending.arguments
        if (pending.boundTerminalOrNull() != null) {
            controlView.withProtectedWrite {
                recoverBoundPendingSpawnTerminal(settlement, initialBoundary, pending, spawnTerminalClient, clock)
            }
            return
        }
        activePermit?.let { grant ->
            val cwd = initialPosition.settings?.cwd
                ?: recoveryOperation { state.storage.getSettingsAt(grant.frontier.mainTrackIndex).cwd }
            val rejection = grant.beforeTerminal(cwd.environmentId)
            if (rejection != null) {
                completeToolCallWithReconcile(initialBoundary, pending, pending.toFailedToolEvent(rejection), leaseId)
                return
            }
        }
        checkControl()
        val dispatchTicket = Uuid.random().toString()
        val boundOutcome = bindPendingSpawnTerminalWithReconcile(initialBoundary, pending, dispatchTicket, leaseId)
        val boundPending = boundOutcome.updatedPending
        val boundIdentity = boundPending.requireBoundTerminal()
        val boundBoundary = recoveryOperation { state.readPosition() }.boundary
        if (boundOutcome.commitIndex == null) {
            // Already durably bound (including recovered lost-reply bind): adjudicate, never blindly dispatch.
            controlView.withProtectedWrite {
                recoverBoundPendingSpawnTerminal(settlement, boundBoundary, boundPending, spawnTerminalClient, clock)
            }
            return
        }
        // Uniquely derive the 60s prepare deadline from persisted PendingSpawnTerminal.startedAt.
        val prepareDeadline = boundIdentity.startedAt + TerminalPrepareDeadlineMillis.milliseconds
        state.verifyOwnership()
        currentCoroutineContext().ensureActive()
        val start = try {
            spawnTerminalClient.spawnTerminal(args, boundIdentity.ref, boundIdentity.dispatchTicket, prepareDeadline)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            failure.propagateRecoveryFence()
            currentCoroutineContext().ensureActive()
            error(failure) { "Terminal start failed for ${boundIdentity.ref.value}." }
            settleFailedSpawnAfterBind(boundBoundary, boundPending, boundIdentity, failure, settlement)
            return
        }
        check(start.terminalId == boundIdentity.ref) {
            "Spawned terminal ${start.terminalId.value} did not match bound ${boundIdentity.ref.value}."
        }
        val immediate = start.immediateResult
        if (immediate != null) {
            val result = StableSpawnTerminalResult.Output(immediate)
            controlView.withProtectedWrite {
                settlement.confirmTerminalWrite(boundBoundary, boundPending, expectedAwaitStartedAt = null, expectedResult = result) {
                    settlement.completeTerminal(boundBoundary, boundPending, result)
                }
            }
        } else {
            check(args.timeout > 0L) { "A zero-timeout terminal start must return an immediate result." }
            // Preserve exact persisted startedAt into PendingSpawnTerminalAwait.
            controlView.withProtectedWrite {
                settlement.confirmTerminalWrite(boundBoundary, boundPending, expectedAwaitStartedAt = boundIdentity.startedAt, expectedResult = null) {
                    settlement.transitionToAwait(boundBoundary, boundPending, boundIdentity.startedAt)
                }
            }
        }
    }

    /**
     * Post-bind spawn failure handling: unknown outcomes, expired tickets, and unavailable storage must
     * never be treated as pre-frozen; distributed clients always adjudicate via `freezePreparingTicket`.
     */
    private suspend fun settleFailedSpawnAfterBind(
        boundBoundary: ExecutionBoundary,
        boundPending: PendingSpawnTerminal,
        boundIdentity: BoundTerminalIdentity,
        failure: Exception,
        settlement: TerminalSettlementAccess,
    ) {
        if (spawnTerminalClient !is BoundTerminalObservingClient) {
            if (failure is SpawnTerminalToolException) {
                val result = StableSpawnTerminalResult.Failure(openAiFailureSummary(failure))
                controlView.withProtectedWrite {
                    settlement.confirmTerminalWrite(boundBoundary, boundPending, expectedAwaitStartedAt = null, expectedResult = result) {
                        settlement.completeTerminal(boundBoundary, boundPending, result)
                    }
                }
            } else {
                controlView.withProtectedWrite {
                    recoverBoundPendingSpawnTerminal(settlement, boundBoundary, boundPending, spawnTerminalClient, clock)
                }
            }
            return
        }
        val observed = spawnTerminalClient.adjudicateBindingWithFreeze(boundPending, closing = false)
        val decision = observed.decision
        val args = boundPending.arguments
        val result = when {
            decision is BoundTerminalRecoveryResult.UnknownOutcome -> {
                val message = if (failure is SpawnTerminalToolException && failure.isDefinitePreDispatchFailure() &&
                    "dispatch ticket mismatch" !in decision.message
                ) openAiFailureSummary(failure) else decision.message
                StableSpawnTerminalResult.Failure(message)
            }
            decision.isExited -> checkNotNull(observed.output(clock, null))
            else -> {
                val queued = recoveryOperation { settlement.currentControls() }.terminalExits(boundBoundary.frontier.revertClock)
                val ledger = recoveryOperation { settlement.readTerminalExits(setOf(boundIdentity.ref)) }
                val exit = mergeAuthoritativeTerminalExits(setOf(boundIdentity.ref), null, queued, ledger)[boundIdentity.ref]
                if (args.timeout > 0L && exit == null) {
                    controlView.withProtectedWrite {
                        settlement.confirmTerminalWrite(boundBoundary, boundPending, expectedAwaitStartedAt = boundIdentity.startedAt, expectedResult = null) {
                            settlement.transitionToAwait(boundBoundary, boundPending, boundIdentity.startedAt)
                        }
                    }
                    return
                }
                val finalObs = if (args.timeout > 0L && exit != null) {
                    spawnTerminalClient.observeTerminal(boundIdentity.ref, args, boundIdentity.startedAt)
                } else observed
                if (exit != null) checkSnapshotExitConsistency(boundIdentity.ref, exit, finalObs.snapshot)
                finalObs.output(clock, exit) ?: finalObs.error?.let {
                    throw RecoverableTurnInterruptionException("Failed to snapshot terminal ${boundIdentity.ref.value}.", it)
                } ?: StableSpawnTerminalResult.Failure("Unknown outcome: no snapshot for terminal ${boundIdentity.ref.value}.")
            }
        }
        controlView.withProtectedWrite {
            settlement.confirmTerminalWrite(boundBoundary, boundPending, expectedAwaitStartedAt = null, expectedResult = result) {
                settlement.completeTerminal(boundBoundary, boundPending, result)
            }
        }
    }

    private suspend fun KLogger.executeGenericToolCall(
        pendingProvider: () -> PendingToolCall,
        boundaryProvider: () -> ExecutionBoundary,
        leaseId: String,
        dispatchRevoked: AtomicBoolean,
        shouldYield: suspend () -> Boolean,
        operation: suspend () -> AgentCommit.CompletedTool,
    ) {
        var executionFailure: Exception? = null
        val yieldFlow = observeYield?.invoke()
        val completed = try {
            val result = if (yieldFlow == null) {
                operation()
            } else {
                val gateLock = Any()
                var winner: ToolSettlementWinner? = null
                coroutineScope {
                    val child = async { operation() }
                    val observer = launch(start = CoroutineStart.UNDISPATCHED) {
                        yieldFlow.first {
                            if (synchronized(gateLock) { winner != null }) return@first true
                            val interrupt = try {
                                shouldYield()
                            } catch (c: CancellationException) {
                                throw c
                            } catch (handoff: StorageHandoff) {
                                throw handoff
                            } catch (_: Exception) {
                                return@first false
                            }
                            if (!interrupt) return@first false
                            val cancelChild = synchronized(gateLock) {
                                if (winner != null || child.isCompleted) false else {
                                    winner = ToolSettlementWinner.Interrupted
                                    dispatchRevoked.set(true)
                                    true
                                }
                            }
                            if (cancelChild) child.cancel(ToolOperationInterrupted())
                            true
                        }
                    }
                    try {
                        val value = child.await()
                        val wonResult = synchronized(gateLock) {
                            if (winner == null) { winner = ToolSettlementWinner.Result; true }
                            else winner == ToolSettlementWinner.Result
                        }
                        if (!wonResult) throw ToolOperationInterrupted()
                        value
                    } finally {
                        withContext(NonCancellable) {
                            observer.cancelAndJoin()
                            if (!child.isCompleted) child.cancelAndJoin()
                        }
                    }
                }
            }
            result.also { completedResult ->
                val activePending = pendingProvider()
                require(completedResult.callId == activePending.callId) {
                    "Tool returned mismatched call id: expected ${activePending.callId}, got ${completedResult.callId}."
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            failure.propagateRecoveryFence()
            currentCoroutineContext().ensureActive()
            executionFailure = failure
            error(failure) { "Tool execution failed." }
            pendingProvider().toFailedToolEvent(openAiFailureSummary(failure))
        }
        val activePending = pendingProvider()
        val latest = recoveryOperation { state.readPosition() }
        if (activePending in latest.execution.pending) {
            if (latest.boundary.status != TurnStatus.Open || latest.boundary.frontier != boundaryProvider().frontier) {
                throw PositionChanged()
            }
            try {
                completeToolCallWithReconcile(latest.boundary, activePending, completed, leaseId)
            } catch (failure: Throwable) {
                if (failure !is StorageHandoff) {
                    executionFailure?.let { if (it !== failure) failure.addSuppressed(it) }
                }
                throw failure
            }
        }
    }

    /** Protected Patch dispatch-state CAS with lost-reply reconciliation (never re-issues a second attempt). */
    private suspend fun transitionPatchWithReconcile(
        before: ExecutionBoundary,
        expectedPatch: PendingPatch,
        updatedPatch: PendingPatch,
        leaseId: String,
    ): ExecutionBoundary {
        try {
            val writtenIndex = controlView.withProtectedWrite {
                state.storage.replacePendingIfAt(
                    before.frontier.revertClock, before.frontier.turnClock,
                    expectedPatch, updatedPatch, clock.now(), leaseId,
                )
            }
            recoveryProgress()
            val after = recoveryOperation { state.readPosition() }
            if (after.boundary.status != TurnStatus.Open ||
                after.boundary.frontier.revertClock != before.frontier.revertClock ||
                after.boundary.frontier.turnClock != before.frontier.turnClock ||
                after.boundary.frontier.mainTrackIndex != writtenIndex ||
                updatedPatch !in after.execution.pending
            ) {
                throw PositionChanged()
            }
            return after.boundary
        } catch (failure: Exception) {
            if (failure !is RecoverableTurnInterruptionException) failure.propagateRecoveryFence()
            state.verifyOwnership()
            val after = recoveryOperation { state.readPosition() }
            val confirmed = after.boundary.status == TurnStatus.Open &&
                after.boundary.frontier.revertClock == before.frontier.revertClock &&
                after.boundary.frontier.turnClock == before.frontier.turnClock &&
                after.boundary.frontier.mainTrackIndex > before.frontier.mainTrackIndex &&
                updatedPatch in after.execution.pending && expectedPatch !in after.execution.pending
            if (!confirmed) throw RecoverableTurnInterruptionException(
                "Unconfirmed PendingPatch dispatch-state transition for ${expectedPatch.callId}.", failure,
            )
            return after.boundary
        }
    }

    /** Protected terminal binding write with lost-reply reconciliation (recovered bind enters adjudication, never blind spawn). */
    private suspend fun bindPendingSpawnTerminalWithReconcile(
        before: ExecutionBoundary,
        pending: PendingSpawnTerminal,
        dispatchTicket: String,
        leaseId: String,
    ): BoundPendingSpawnTerminal {
        val now = clock.now()
        val dynamic = state.storage as? DynamicEventAgentStorage
        try {
            val receipt = controlView.withProtectedWrite {
                if (dynamic != null) {
                    dynamic.bindPendingSpawnTerminalIfAt(
                        before.frontier.revertClock, before.frontier.turnClock, leaseId, pending, dispatchTicket, now,
                    )
                } else {
                    val ref = allocateInMemoryTerminalRef?.invoke() ?: ScriptRunRef.random()
                    val bound = pending.copy(terminalId = ref, dispatchTicket = dispatchTicket, startedAt = now)
                    val idx = state.storage.replacePendingIfAt(
                        before.frontier.revertClock, before.frontier.turnClock, pending, bound, now, leaseId,
                    )
                    BoundPendingSpawnTerminal(bound, ref, dispatchTicket, idx)
                }
            }
            recoveryProgress()
            check(receipt.dispatchTicket == dispatchTicket)
            return receipt
        } catch (failure: Exception) {
            if (failure !is RecoverableTurnInterruptionException) failure.propagateRecoveryFence()
            val after = recoveryOperation { state.readPosition() }
            val recovered = if (after.boundary.frontier.revertClock == before.frontier.revertClock &&
                after.boundary.frontier.mainTrackIndex > before.frontier.mainTrackIndex
            ) {
                after.execution.pending.filterIsInstance<PendingSpawnTerminal>().firstOrNull {
                    it.callId == pending.callId && it.itemId == pending.itemId &&
                        it.arguments == pending.arguments && it.dispatchTicket == dispatchTicket &&
                        it.boundTerminalOrNull() != null
                }
            } else null
            if (recovered == null) throw RecoverableTurnInterruptionException(
                "Unconfirmed terminal binding for ${pending.callId} at ${before.frontier}.", failure,
            )
            val bound = recovered.requireBoundTerminal()
            return BoundPendingSpawnTerminal(recovered, bound.ref, bound.dispatchTicket, commitIndex = null)
        }
    }

    /** Protected single-group tool completion with lost-reply reconciliation (never re-dispatches or duplicates completion). */
    private suspend fun completeToolCallWithReconcile(
        before: ExecutionBoundary,
        pending: PendingToolCall,
        completed: AgentCommit.CompletedTool,
        leaseId: String,
    ) {
        try {
            controlView.withProtectedWrite {
                state.storage.settlePendingIfAt(
                    before.frontier.revertClock, before.frontier.turnClock, pending, completed, clock.now(), expectedLeaseId = leaseId,
                )
            }
            recoveryProgress()
        } catch (failure: Exception) {
            if (failure !is RecoverableTurnInterruptionException) failure.propagateRecoveryFence()
            val confirmed = recoveryOperation {
                val after = state.readPosition()
                val f = after.boundary.frontier
                f.revertClock == before.frontier.revertClock && f.mainTrackIndex > before.frontier.mainTrackIndex &&
                    pending !in after.execution.pending &&
                    state.storage.getCommitsIn((before.frontier.mainTrackIndex + 1)..f.mainTrackIndex, setOf(CommitType.WorkCompletedTool), before.frontier.revertClock)
                        .any { it.commit == completed }
            }
            if (!confirmed) throw RecoverableTurnInterruptionException(
                "Unconfirmed tool completion for ${pending.callId} at ${before.frontier}.", failure,
            )
        }
    }
}

private fun SpawnTerminalToolException.isDefinitePreDispatchFailure(): Boolean {
    val msg = message.orEmpty()
    if ("storage is unavailable" in msg || "expired or was frozen" in msg || "could not be claimed" in msg ||
        "unknown outcome" in msg.lowercase() || "disconnected" in msg.lowercase()
    ) return false
    return cause is IllegalArgumentException || "FAILED_NOT_DISPATCHED" in msg || "is not registered on" in msg
}

private fun PendingInvalidToolCall.completedEvent(): StableInvalidToolCall =
    StableInvalidToolCall(callId, itemId, invocation.toStableInvocation(), message)

private fun PendingInvalidToolInvocation.toStableInvocation(): InvalidToolInvocation = when (this) {
    is PendingInvalidToolInvocation.Function -> InvalidToolInvocation.Function(name, namespace, arguments)
    is PendingInvalidToolInvocation.Custom -> InvalidToolInvocation.Custom(name, namespace, input)
}

private suspend fun <Result> KLogger.runToolCall(block: suspend KLogger.() -> Result): Result {
    info { "Tool call started." }
    return try {
        block().also { info { "Tool call completed." } }
    } catch (yield: YieldToControl) {
        throw yield
    } catch (interrupted: ToolOperationInterrupted) {
        throw interrupted
    } catch (cancellation: CancellationException) {
        info { "Tool call cancelled." }
        throw cancellation
    } catch (handoff: StorageHandoff) {
        throw handoff
    } catch (failure: Throwable) {
        error(failure) { "Tool call failed." }
        throw failure
    }
}
