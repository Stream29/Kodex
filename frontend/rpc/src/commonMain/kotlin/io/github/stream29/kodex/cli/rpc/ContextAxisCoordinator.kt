package io.github.stream29.kodex.cli.rpc

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryQuery
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryResult
import io.github.stream29.kodex.agentstorage.contract.ContextAxisBody
import io.github.stream29.kodex.agentstorage.contract.ContextAxisItem
import io.github.stream29.kodex.agentstorage.contract.ContextFieldStatus
import io.github.stream29.kodex.agentstorage.contract.ContextHoverBody
import io.github.stream29.kodex.agentstorage.contract.ContextHoverFound
import io.github.stream29.kodex.agentstorage.contract.ContextHoverTarget
import io.github.stream29.kodex.agentstorage.contract.ContextInspectionContract
import io.github.stream29.kodex.agentstorage.contract.ContextItemMeasure
import io.github.stream29.kodex.agentstorage.contract.ContextRunnerKind
import io.github.stream29.kodex.agentstorage.contract.ContextSavedPrefix
import io.github.stream29.kodex.agentstorage.contract.ContextSettingField
import io.github.stream29.kodex.agentstorage.contract.ContextTextBody
import io.github.stream29.kodex.agentstorage.contract.InvalidHistoryBoundaryException
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.frontend.component.history.viewmodel.HistoryProjectionPort
import io.github.stream29.kodex.frontend.rpc.cache.CachedContextAxisManifest
import io.github.stream29.kodex.frontend.rpc.cache.ClientCacheEpochToken
import io.github.stream29.kodex.frontend.rpc.cache.ContextAxisCachePort
import io.github.stream29.kodex.rpc.client.http.BusinessTransportUnavailable
import io.github.stream29.kodex.rpc.contract.http.ContextSourcesQuery
import io.github.stream29.kodex.rpc.contract.http.ContextSourcesResult
import io.github.stream29.kodex.rpc.models.AgentSnapshotResult
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import io.github.stream29.kodex.utils.rpcexception.SessionNotFound
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.supervisorScope

private val ContextAxisLogger = KotlinLogging.logger {}

/**
 * Lock-free pause/resume gate shared by A68 axis and A73 sources coordinators inside one
 * right-sidebar panel session.
 *
 * Normal settled results wait here inside the original operation before replacing the displayed
 * directory, mutating active sources, or cancelling hover. Hard resets, generation changes, and
 * panel closes never wait: they immediately advance [State.hardEpoch] and release waiting
 * operations so they re-verify operation/generation identity and exit without mutating state.
 */
internal class ContextInspectionSettlementGate {
    private data class State(
        val paused: Boolean = false,
        val hardEpoch: Long = 0L,
        val resumeSignal: CompletableDeferred<Unit>? = null,
        val waitingCount: Int = 0,
    )

    private val state = MutableStateFlow(State())

    val isPaused: StateFlow<Boolean> = state.projectState { it.paused }
    val hasWaitingSettlement: StateFlow<Boolean> = state.projectState { it.waitingCount > 0 }
    val isPausedNow: Boolean get() = state.value.paused

    fun onPanelOpened() {
        var toRelease: CompletableDeferred<Unit>? = null
        state.update { current ->
            toRelease = current.resumeSignal
            current.copy(
                paused = false,
                hardEpoch = current.hardEpoch + 1L,
                resumeSignal = null,
            )
        }
        toRelease?.complete(Unit)
    }

    fun onPanelClosed() {
        var toRelease: CompletableDeferred<Unit>? = null
        state.update { current ->
            toRelease = current.resumeSignal
            current.copy(
                paused = false,
                hardEpoch = current.hardEpoch + 1L,
                resumeSignal = null,
            )
        }
        toRelease?.complete(Unit)
    }

    fun onHardReset() {
        var toRelease: CompletableDeferred<Unit>? = null
        state.update { current ->
            toRelease = current.resumeSignal
            current.copy(
                hardEpoch = current.hardEpoch + 1L,
                resumeSignal = null,
            )
        }
        toRelease?.complete(Unit)
    }

    /** Returns `true` iff the paused state actually transitioned. */
    fun setPaused(paused: Boolean): Boolean {
        var changed = false
        var toRelease: CompletableDeferred<Unit>? = null
        state.update { current ->
            if (current.paused == paused) {
                changed = false
                toRelease = null
                return@update current
            }
            changed = true
            if (paused) {
                toRelease = null
                current.copy(
                    paused = true,
                    resumeSignal = current.resumeSignal ?: CompletableDeferred(),
                )
            } else {
                toRelease = current.resumeSignal
                current.copy(
                    paused = false,
                    resumeSignal = null,
                )
            }
        }
        toRelease?.complete(Unit)
        return changed
    }

    /**
     * Suspends lock-free while paused and [shouldAbort] remains false. Returns `true` once
     * unpaused and still eligible, or `false` if [shouldAbort] became true.
     */
    suspend fun awaitUnpaused(shouldAbort: () -> Boolean): Boolean {
        while (true) {
            currentCoroutineContext().ensureActive()
            if (shouldAbort()) return false

            var waitSignal: CompletableDeferred<Unit>? = null
            var unpaused = false
            state.update { current ->
                if (shouldAbort()) {
                    waitSignal = null
                    unpaused = false
                    return@update current
                }
                if (!current.paused) {
                    waitSignal = null
                    unpaused = true
                    return@update current
                }
                val signal = current.resumeSignal ?: CompletableDeferred()
                waitSignal = signal
                unpaused = false
                current.copy(
                    resumeSignal = signal,
                    waitingCount = current.waitingCount + 1,
                )
            }
            if (unpaused) return true
            val signal = waitSignal ?: return false
            try {
                signal.await()
            } finally {
                state.update { current ->
                    current.copy(waitingCount = (current.waitingCount - 1).coerceAtLeast(0))
                }
            }
        }
    }
}

/** Reason why right-sidebar context inspection state (and any attached A73 listener) was reset. */
internal enum class ContextAxisResetReason {
    PanelClosed,
    RevertClockChanged,
    AuthExpired,
    AccessDenied,
    UpgradeRequired,
    TargetUnavailable,
    BindingClosed,
}

/** Closed, UI-safe failure classification for Context Inspection A68 axis/hover and A73 reads. */
internal sealed interface ContextAxisFailureReason {
    data object Unauthenticated : ContextAxisFailureReason
    data object AccessDenied : ContextAxisFailureReason
    data object TargetUnavailable : ContextAxisFailureReason
    data object UpgradeRequired : ContextAxisFailureReason
    data object RevertClockMismatch : ContextAxisFailureReason
    data object BindingClosed : ContextAxisFailureReason
    data object InvalidTargetHead : ContextAxisFailureReason
    data object InvalidRequest : ContextAxisFailureReason
    data object TimedOut : ContextAxisFailureReason
    data object Busy : ContextAxisFailureReason
    data object ResponseTooLarge : ContextAxisFailureReason
    data object Unavailable : ContextAxisFailureReason
    data class InvalidResponse(val rejection: ContextAxisRejectionReason) : ContextAxisFailureReason
    data object UnexpectedError : ContextAxisFailureReason
}

/** Determines local `Retry` eligibility before flattening to UI status codes (§3). */
internal fun ContextAxisFailureReason.isRetryableLocally(): Boolean = when (this) {
    ContextAxisFailureReason.TimedOut,
    ContextAxisFailureReason.Busy,
    ContextAxisFailureReason.Unavailable,
    -> true
    ContextAxisFailureReason.Unauthenticated,
    ContextAxisFailureReason.AccessDenied,
    ContextAxisFailureReason.TargetUnavailable,
    ContextAxisFailureReason.UpgradeRequired,
    ContextAxisFailureReason.RevertClockMismatch,
    ContextAxisFailureReason.BindingClosed,
    ContextAxisFailureReason.InvalidTargetHead,
    ContextAxisFailureReason.InvalidRequest,
    ContextAxisFailureReason.ResponseTooLarge,
    is ContextAxisFailureReason.InvalidResponse,
    ContextAxisFailureReason.UnexpectedError,
    -> false
}

/** Current right-sidebar A68 structure-manifest state bound to one live [RpcSessionBinding]. */
internal sealed interface ContextAxisPanelState {
    /** Panel has not opened yet or was closed (in-memory state released; SQLite cache untouched). */
    data object Idle : ContextAxisPanelState

    /** Agent has no committed history (`headIndex == 0`); never queries commit 0. */
    data class NoHistory(
        val revertClock: RevertClock,
    ) : ContextAxisPanelState

    /** Axis read for [targetHead] is in flight without an existing retained graph. */
    data class Loading(
        val targetHead: TimelineHead,
        val retainedDirectory: AcceptedContextAxisDirectory?,
    ) : ContextAxisPanelState

    /** Online-verified complete directory currently accepted for this open panel. */
    data class Ready(
        val directory: AcceptedContextAxisDirectory,
    ) : ContextAxisPanelState

    /**
     * Window exceeded the 8,192-item display cap (directly from server or during `Append` merge).
     * Never exposes partial items or substitutes an older head for [head].
     */
    data class TooManyItems(
        val head: TimelineHead,
        val meterId: String,
        val savedPrefix: ContextSavedPrefix,
        val limit: Int,
        val exceededDuringMerge: Boolean,
    ) : ContextAxisPanelState

    /**
     * Read failed or was rejected. [retainedDirectory] is always `null` on auth, access,
     * upgrade, missing-target, revert-clock, or binding-closed failures.
     */
    data class Failed(
        val targetHead: TimelineHead,
        val reason: ContextAxisFailureReason,
        val retainedDirectory: AcceptedContextAxisDirectory?,
    ) : ContextAxisPanelState

    /** Cleared immediately by a binding, session, auth, access, upgrade, or revert-clock reset. */
    data class Cleared(
        val reason: ContextAxisResetReason,
    ) : ContextAxisPanelState
}

/** Result returned to the caller of an A68 `context_axis` inspection operation. */
internal sealed interface ContextAxisLoadOutcome {
    data class Loaded(
        val directory: AcceptedContextAxisDirectory,
        val reusedInMemory: Boolean,
    ) : ContextAxisLoadOutcome

    data class NoHistory(
        val revertClock: RevertClock,
    ) : ContextAxisLoadOutcome

    data class TooManyItems(
        val head: TimelineHead,
        val meterId: String,
        val savedPrefix: ContextSavedPrefix,
        val limit: Int,
        val exceededDuringMerge: Boolean,
    ) : ContextAxisLoadOutcome

    /**
     * Server or merge reported `TooManyItems`, exact old cache entry was evicted, and a newer
     * same-generation target head had already arrived before settlement so the obsolete overflow
     * was skipped without clearing the active graph.
     */
    data object SkippedStaleTooManyItems : ContextAxisLoadOutcome

    data class Failed(
        val reason: ContextAxisFailureReason,
    ) : ContextAxisLoadOutcome

    data object Superseded : ContextAxisLoadOutcome
}

/** Result returned to the caller of an on-demand A68 `context_hover` read; never persisted. */
internal sealed interface ContextAxisHoverOutcome {
    data class Loaded(
        val found: ContextHoverFound,
    ) : ContextAxisHoverOutcome

    data object StaleDirectory : ContextAxisHoverOutcome
    data object Superseded : ContextAxisHoverOutcome

    data class Failed(
        val reason: ContextAxisFailureReason,
    ) : ContextAxisHoverOutcome
}

/**
 * Shared right-sidebar A68 Context Inspection port exposed by [RpcSessionBinding] for the
 * downstream Context Inspection ViewModel.
 *
 * Reuses the exact binding's [HistoryProjectionPort], [TimelineHead] stream, and account-bound
 * [ContextAxisCachePort]. Never creates independent subscriptions or polling, never displays
 * SQLite candidates offline, and never persists `savedPrefix`, hover bodies, or A73 snapshots.
 */
internal interface ContextAxisInspectionPort {
    val agentId: AgentId

    /** Same confirmed [TimelineHead] stream as [RpcSessionBinding.head]. */
    val head: StateFlow<TimelineHead>

    /** Current right-sidebar axis state for this exact binding. */
    val state: StateFlow<ContextAxisPanelState>

    /** Shared lock-free reading-pause settlement gate for A68 and A73 updates. */
    val settlementGate: ContextInspectionSettlementGate

    /** Highest revert generation explicitly rejected by `REVERT_CLOCK_MISMATCH` on this binding. */
    val rejectedRevertClock: StateFlow<RevertClock?>

    /** Binding-terminal hard reset reason (persists until a new binding replaces this one). */
    val terminalResetReason: StateFlow<ContextAxisResetReason?>

    fun isOperationInFlight(): Boolean

    fun publishNoHistoryIfCurrent(revertClock: RevertClock)

    fun enforceGenerationRejectedIfCurrent(rejectedClock: RevertClock)

    suspend fun openOrInspectLatest(
        forceOnlineRevalidate: Boolean = false,
        bypassPauseGate: Boolean = false,
        hasNewerTarget: () -> Boolean = { false },
    ): ContextAxisLoadOutcome

    suspend fun inspectAt(
        targetIndex: Long,
        forceOnlineRevalidate: Boolean = false,
        bypassPauseGate: Boolean = false,
        hasNewerTarget: () -> Boolean = { false },
    ): ContextAxisLoadOutcome

    suspend fun inspectAt(
        targetHead: TimelineHead,
        forceOnlineRevalidate: Boolean = false,
        bypassPauseGate: Boolean = false,
        hasNewerTarget: () -> Boolean = { false },
    ): ContextAxisLoadOutcome

    suspend fun readHover(
        expectedDirectory: AcceptedContextAxisDirectory,
        target: ContextHoverTarget,
        block: Int?,
    ): ContextAxisHoverOutcome

    fun cancelInFlightAxis()

    fun cancelInFlightHover()

    fun closePanel()
}

/**
 * Binding-scoped A73 access and lifecycle seam exposed by [RpcSessionBinding].
 */
internal interface ContextSourcesBindingAccess {
    val agentId: AgentId
    val head: StateFlow<TimelineHead>
    val publishedCore: StateFlow<AgentSnapshotResult?>
    val isBindingActive: Boolean

    fun ensureBindingActive()

    suspend fun readContextSources(query: ContextSourcesQuery): ContextSourcesResult

    fun registerResetListener(onReset: (ContextAxisResetReason) -> Unit): () -> Unit

    fun classifyFailure(failure: Throwable): ContextAxisFailureReason
}

/**
 * Per-binding coordinator implementing A68 Context Inspection axis reading, epoch-fenced SQLite
 * candidate lookup/writeback/quarantine, in-memory baseline priority, single authorized cold retry,
 * reading-pause settlement gating, strict hover verification, and binding-scoped reset convergence.
 */
internal class ContextAxisCoordinator(
    override val agentId: AgentId,
    private val projection: HistoryProjectionPort,
    private val contextAxisCache: ContextAxisCachePort?,
    private val ensureBindingActiveCheck: () -> Unit,
    private val isAuthorizedAndActive: () -> Boolean,
    private val isAuthExpired: () -> Boolean,
    private val isUpgradeQuiesced: () -> Boolean,
    private val invokeContextSources: suspend (ContextSourcesQuery) -> ContextSourcesResult,
    override val settlementGate: ContextInspectionSettlementGate = ContextInspectionSettlementGate(),
    private val onGenerationRejectedNotice: (RevertClock) -> Unit = {},
    private val expectedMeterId: String = ContextInspectionContract.MeterId,
) : ContextAxisInspectionPort {
    private class AxisOperationSupersededException :
        CancellationException("Context inspection operation superseded.")

    private class ActiveAxisOperation(
        val targetHead: TimelineHead,
        val job: Job,
    ) {
        private val cancelledInternally = MutableStateFlow(false)

        val isInternallyCancelled: Boolean
            get() = cancelledInternally.value

        fun cancelSuperseded() {
            cancelledInternally.value = true
            job.cancel(AxisOperationSupersededException())
        }
    }

    private class ActiveHoverOperation(
        val job: Job,
    ) {
        private val cancelledInternally = MutableStateFlow(false)

        val isInternallyCancelled: Boolean
            get() = cancelledInternally.value

        fun cancelSuperseded() {
            cancelledInternally.value = true
            job.cancel(AxisOperationSupersededException())
        }
    }

    private val activeAxisOp = MutableStateFlow<ActiveAxisOperation?>(null)
    private val activeHoverOp = MutableStateFlow<ActiveHoverOperation?>(null)
    private val inMemoryAccepted = MutableStateFlow<AcceptedContextAxisDirectory?>(null)
    private val openSessionEpochToken = MutableStateFlow<ClientCacheEpochToken?>(null)
    private val lastObservedRevertClock = MutableStateFlow<RevertClock?>(null)
    private val mutableRejectedRevertClock = MutableStateFlow<RevertClock?>(null)
    private val mutableTerminalResetReason = MutableStateFlow<ContextAxisResetReason?>(null)
    private val resetListeners = MutableStateFlow<List<(ContextAxisResetReason) -> Unit>>(emptyList())

    private val mutableState = MutableStateFlow<ContextAxisPanelState>(ContextAxisPanelState.Idle)
    override val head: StateFlow<TimelineHead>
        get() = projection.head
    override val state: StateFlow<ContextAxisPanelState> = mutableState.asStateFlow()
    override val rejectedRevertClock: StateFlow<RevertClock?> = mutableRejectedRevertClock.asStateFlow()
    override val terminalResetReason: StateFlow<ContextAxisResetReason?> = mutableTerminalResetReason.asStateFlow()

    val contextSourcesAccess: ContextSourcesBindingAccess = object : ContextSourcesBindingAccess {
        override val agentId: AgentId
            get() = this@ContextAxisCoordinator.agentId

        override val head: StateFlow<TimelineHead>
            get() = projection.head

        override val publishedCore: StateFlow<AgentSnapshotResult?>
            get() = projection.publishedCore

        override val isBindingActive: Boolean
            get() = isAuthorizedAndActive() && mutableTerminalResetReason.value == null

        override fun ensureBindingActive() {
            ensureBindingActiveCheck()
            check(!isAuthExpired()) { "Authentication expired for this workspace binding." }
            check(!isUpgradeQuiesced()) { "Workspace protocol upgrade is required." }
            check(mutableTerminalResetReason.value == null) {
                "Context inspection binding was reset (${mutableTerminalResetReason.value})."
            }
        }

        override suspend fun readContextSources(query: ContextSourcesQuery): ContextSourcesResult {
            currentCoroutineContext().ensureActive()
            ensureBindingActive()
            val result = invokeContextSources(query)
            currentCoroutineContext().ensureActive()
            ensureBindingActive()
            return result
        }

        override fun registerResetListener(onReset: (ContextAxisResetReason) -> Unit): () -> Unit {
            if (!isAuthorizedAndActive() || mutableTerminalResetReason.value == ContextAxisResetReason.BindingClosed) {
                return {}
            }
            resetListeners.update { current -> current + onReset }
            if (!isAuthorizedAndActive() || mutableTerminalResetReason.value == ContextAxisResetReason.BindingClosed) {
                resetListeners.update { current -> current.filter { it !== onReset } }
                return {}
            }
            return {
                resetListeners.update { current -> current.filter { it !== onReset } }
            }
        }

        override fun classifyFailure(failure: Throwable): ContextAxisFailureReason =
            failure.toContextAxisFailureReason()
    }

    override fun isOperationInFlight(): Boolean = activeAxisOp.value != null

    override fun publishNoHistoryIfCurrent(revertClock: RevertClock) {
        if (blockedFailureOrNull() != null) return
        if (isGenerationRejected(revertClock)) {
            enforceGenerationRejectedIfCurrent(revertClock)
            return
        }
        val observed = currentObservedHeadOrNull() ?: return
        if (observed.revertClock != revertClock || observed.headIndex > 0L) return
        if (mutableState.value == ContextAxisPanelState.NoHistory(revertClock)) return
        publishNoHistory(revertClock)
    }

    override fun enforceGenerationRejectedIfCurrent(rejectedClock: RevertClock) {
        val observed = currentObservedHeadOrNull()?.revertClock ?: lastObservedRevertClock.value
        if (observed != null && observed.value > rejectedClock.value) return
        cancelActiveAxisOperation()
        cancelActiveHoverOperation()
        inMemoryAccepted.value = null
        openSessionEpochToken.value = null
        mutableState.value = ContextAxisPanelState.Cleared(ContextAxisResetReason.RevertClockChanged)
    }

    override suspend fun openOrInspectLatest(
        forceOnlineRevalidate: Boolean,
        bypassPauseGate: Boolean,
        hasNewerTarget: () -> Boolean,
    ): ContextAxisLoadOutcome {
        blockedFailureOrNull()?.let { blocked ->
            return ContextAxisLoadOutcome.Failed(blocked)
        }
        val currentHead = currentObservedHeadOrNull()
            ?: return ContextAxisLoadOutcome.Failed(ContextAxisFailureReason.BindingClosed)
        if (isGenerationRejected(currentHead.revertClock)) {
            enforceGenerationRejectedIfCurrent(currentHead.revertClock)
            return ContextAxisLoadOutcome.Failed(ContextAxisFailureReason.RevertClockMismatch)
        }
        if (currentHead.headIndex <= 0L) {
            return publishNoHistory(currentHead.revertClock)
        }
        return inspectAt(
            targetHead = currentHead,
            forceOnlineRevalidate = forceOnlineRevalidate,
            bypassPauseGate = bypassPauseGate,
            hasNewerTarget = hasNewerTarget,
        )
    }

    override suspend fun inspectAt(
        targetIndex: Long,
        forceOnlineRevalidate: Boolean,
        bypassPauseGate: Boolean,
        hasNewerTarget: () -> Boolean,
    ): ContextAxisLoadOutcome {
        blockedFailureOrNull()?.let { blocked ->
            return ContextAxisLoadOutcome.Failed(blocked)
        }
        val currentHead = currentObservedHeadOrNull()
            ?: return ContextAxisLoadOutcome.Failed(ContextAxisFailureReason.BindingClosed)
        if (isGenerationRejected(currentHead.revertClock)) {
            enforceGenerationRejectedIfCurrent(currentHead.revertClock)
            return ContextAxisLoadOutcome.Failed(ContextAxisFailureReason.RevertClockMismatch)
        }
        if (currentHead.headIndex <= 0L) {
            return publishNoHistory(currentHead.revertClock)
        }
        if (targetIndex !in 1L..currentHead.headIndex) {
            return ContextAxisLoadOutcome.Failed(ContextAxisFailureReason.InvalidTargetHead)
        }
        return inspectAt(
            targetHead = TimelineHead(currentHead.revertClock, targetIndex),
            forceOnlineRevalidate = forceOnlineRevalidate,
            bypassPauseGate = bypassPauseGate,
            hasNewerTarget = hasNewerTarget,
        )
    }

    override suspend fun inspectAt(
        targetHead: TimelineHead,
        forceOnlineRevalidate: Boolean,
        bypassPauseGate: Boolean,
        hasNewerTarget: () -> Boolean,
    ): ContextAxisLoadOutcome {
        currentCoroutineContext().ensureActive()
        blockedFailureOrNull()?.let { blocked ->
            return ContextAxisLoadOutcome.Failed(blocked)
        }
        val observedHead = currentObservedHeadOrNull()
            ?: return ContextAxisLoadOutcome.Failed(ContextAxisFailureReason.BindingClosed)
        recordObservedRevertClock(observedHead.revertClock)

        if (isGenerationRejected(targetHead.revertClock) || isGenerationRejected(observedHead.revertClock)) {
            enforceGenerationRejectedIfCurrent(
                maxRevertClock(targetHead.revertClock, observedHead.revertClock),
            )
            return ContextAxisLoadOutcome.Failed(ContextAxisFailureReason.RevertClockMismatch)
        }
        if (observedHead.headIndex <= 0L) {
            return publishNoHistory(observedHead.revertClock)
        }
        if (targetHead.revertClock != observedHead.revertClock) {
            onGenerationChanged(observedHead.revertClock)
            return ContextAxisLoadOutcome.Failed(ContextAxisFailureReason.RevertClockMismatch)
        }
        if (targetHead.headIndex !in 1L..observedHead.headIndex) {
            return ContextAxisLoadOutcome.Failed(ContextAxisFailureReason.InvalidTargetHead)
        }

        val currentInMemory = inMemoryAccepted.value?.takeIf {
            it.head.revertClock == targetHead.revertClock && it.meterId == expectedMeterId
        }
        if (!forceOnlineRevalidate && currentInMemory != null && currentInMemory.head == targetHead) {
            if (mutableState.value is ContextAxisPanelState.Ready) {
                return ContextAxisLoadOutcome.Loaded(currentInMemory, reusedInMemory = true)
            }
            if (bypassPauseGate || !settlementGate.isPausedNow) {
                mutableState.value = ContextAxisPanelState.Ready(currentInMemory)
                return ContextAxisLoadOutcome.Loaded(currentInMemory, reusedInMemory = true)
            }
        }

        return supervisorScope {
            lateinit var op: ActiveAxisOperation
            val worker = async(start = CoroutineStart.LAZY) {
                executeInspectOperation(
                    op = op,
                    targetHead = targetHead,
                    inMemorySameClock = currentInMemory,
                    forceOnlineRevalidate = forceOnlineRevalidate,
                    bypassPauseGate = bypassPauseGate,
                    hasNewerTarget = hasNewerTarget,
                )
            }
            op = ActiveAxisOperation(
                targetHead = targetHead,
                job = worker,
            )
            installActiveAxisOperation(op)
            if (isAxisOperationCurrent(op)) {
                if (currentInMemory == null) {
                    // Only show Loading when no safe graph is retained; keep hover intact while keeping graph (§2).
                    if (bypassPauseGate || !settlementGate.isPausedNow) {
                        cancelActiveHoverOperation()
                    }
                    mutableState.value = ContextAxisPanelState.Loading(
                        targetHead = targetHead,
                        retainedDirectory = null,
                    )
                } else if (mutableState.value is ContextAxisPanelState.Failed) {
                    // Clear stale failure banner without adding a Loading row or cancelling active hover.
                    mutableState.value = ContextAxisPanelState.Ready(currentInMemory)
                }
            }

            try {
                worker.start()
                worker.await()
            } catch (cancelled: CancellationException) {
                // Propagate external panel/session cancellation; convert internal superseding/generation
                // resets into Superseded so the caller's follow loop keeps consuming newer heads (§1–§2).
                currentCoroutineContext().ensureActive()
                if (op.isInternallyCancelled || activeAxisOp.value !== op) {
                    ContextAxisLoadOutcome.Superseded
                } else {
                    throw cancelled
                }
            } finally {
                worker.cancel()
                if (activeAxisOp.compareAndSet(expect = op, update = null)) {
                    if (mutableState.value is ContextAxisPanelState.Loading) {
                        val retained = inMemoryAccepted.value?.takeIf {
                            it.head.revertClock == targetHead.revertClock &&
                                isAuthorizedAndActive() &&
                                mutableTerminalResetReason.value == null &&
                                !isGenerationRejected(it.head.revertClock)
                        }
                        mutableState.value = if (retained != null) {
                            ContextAxisPanelState.Ready(retained)
                        } else {
                            ContextAxisPanelState.Idle
                        }
                    }
                }
            }
        }
    }

    override suspend fun readHover(
        expectedDirectory: AcceptedContextAxisDirectory,
        target: ContextHoverTarget,
        block: Int?,
    ): ContextAxisHoverOutcome {
        currentCoroutineContext().ensureActive()
        if (block != null && block < 0) {
            return ContextAxisHoverOutcome.Failed(ContextAxisFailureReason.InvalidRequest)
        }
        blockedFailureOrNull()?.let { blocked ->
            return ContextAxisHoverOutcome.Failed(blocked)
        }
        if (isGenerationRejected(expectedDirectory.head.revertClock)) {
            enforceGenerationRejectedIfCurrent(expectedDirectory.head.revertClock)
            return ContextAxisHoverOutcome.Failed(ContextAxisFailureReason.RevertClockMismatch)
        }
        if (inMemoryAccepted.value !== expectedDirectory) {
            return ContextAxisHoverOutcome.StaleDirectory
        }
        val liveHead = currentObservedHeadOrNull()
            ?: return ContextAxisHoverOutcome.Failed(ContextAxisFailureReason.BindingClosed)
        if (liveHead.revertClock != expectedDirectory.head.revertClock) {
            onGenerationChanged(liveHead.revertClock)
            return ContextAxisHoverOutcome.Failed(ContextAxisFailureReason.RevertClockMismatch)
        }

        val validatedTarget = validateHoverTarget(expectedDirectory, target)
            ?: return ContextAxisHoverOutcome.Failed(ContextAxisFailureReason.InvalidRequest)

        val query = try {
            AgentHistoryQuery.ContextHover(
                atHead = expectedDirectory.head,
                target = target,
                block = block,
            )
        } catch (_: IllegalArgumentException) {
            return ContextAxisHoverOutcome.Failed(ContextAxisFailureReason.InvalidRequest)
        }

        return supervisorScope {
            lateinit var hoverOp: ActiveHoverOperation
            val worker = async(start = CoroutineStart.LAZY) {
                val result = try {
                    projection.read(query)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Throwable) {
                    return@async handleHoverReadFailure(hoverOp, expectedDirectory.head.revertClock, failure)
                }

                currentCoroutineContext().ensureActive()
                if (activeHoverOp.value !== hoverOp) {
                    return@async ContextAxisHoverOutcome.Superseded
                }
                blockedFailureOrNull()?.let { blocked ->
                    return@async ContextAxisHoverOutcome.Failed(blocked)
                }
                if (isGenerationRejected(expectedDirectory.head.revertClock)) {
                    return@async ContextAxisHoverOutcome.Failed(ContextAxisFailureReason.RevertClockMismatch)
                }
                if (inMemoryAccepted.value !== expectedDirectory) {
                    return@async ContextAxisHoverOutcome.StaleDirectory
                }
                val postHead = currentObservedHeadOrNull()
                    ?: return@async ContextAxisHoverOutcome.Failed(ContextAxisFailureReason.BindingClosed)
                if (postHead.revertClock != expectedDirectory.head.revertClock) {
                    onGenerationChanged(postHead.revertClock)
                    return@async ContextAxisHoverOutcome.Failed(ContextAxisFailureReason.RevertClockMismatch)
                }

                if (result !is AgentHistoryResult.ContextHover) {
                    return@async ContextAxisHoverOutcome.Failed(
                        ContextAxisFailureReason.InvalidResponse(ContextAxisRejectionReason.UnexpectedResultVariant),
                    )
                }
                if (result.head != expectedDirectory.head) {
                    return@async ContextAxisHoverOutcome.Failed(
                        ContextAxisFailureReason.InvalidResponse(ContextAxisRejectionReason.ResponseHeadMismatch),
                    )
                }
                if (!isHoverResponseConsistent(result.found, validatedTarget, block)) {
                    return@async ContextAxisHoverOutcome.Failed(
                        ContextAxisFailureReason.InvalidResponse(ContextAxisRejectionReason.InvalidItem),
                    )
                }
                ContextAxisHoverOutcome.Loaded(result.found)
            }
            hoverOp = ActiveHoverOperation(job = worker)
            installActiveHoverOperation(hoverOp)
            try {
                worker.start()
                worker.await()
            } catch (cancelled: CancellationException) {
                currentCoroutineContext().ensureActive()
                if (hoverOp.isInternallyCancelled || activeHoverOp.value !== hoverOp) {
                    ContextAxisHoverOutcome.Superseded
                } else {
                    throw cancelled
                }
            } finally {
                worker.cancel()
                activeHoverOp.compareAndSet(expect = hoverOp, update = null)
            }
        }
    }

    override fun cancelInFlightAxis() {
        cancelActiveAxisOperation()
    }

    override fun cancelInFlightHover() {
        cancelActiveHoverOperation()
    }

    override fun closePanel() {
        cancelActiveAxisOperation()
        cancelActiveHoverOperation()
        inMemoryAccepted.value = null
        openSessionEpochToken.value = null
        val terminal = mutableTerminalResetReason.value
        mutableState.value = if (terminal != null && terminal != ContextAxisResetReason.PanelClosed) {
            ContextAxisPanelState.Cleared(terminal)
        } else {
            ContextAxisPanelState.Idle
        }
        settlementGate.onPanelClosed()
        notifyResetListeners(ContextAxisResetReason.PanelClosed)
    }

    /**
     * Called by [BuiltInSessionCore] when a confirmed head or window read observes [currentRevertClock].
     * Same-clock forward commits are a no-op; strictly older out-of-order notifications are ignored.
     */
    fun onGenerationChanged(currentRevertClock: RevertClock) {
        var previousClock: RevertClock? = null
        lastObservedRevertClock.update { existing ->
            previousClock = existing
            if (existing == null || currentRevertClock.value > existing.value) currentRevertClock else existing
        }
        val latestClock = lastObservedRevertClock.value ?: currentRevertClock
        if (currentRevertClock.value < latestClock.value) return

        val clockChanged = previousClock != null && previousClock != latestClock
        val hasStaleInMemory = inMemoryAccepted.value?.let { it.head.revertClock != latestClock } == true
        val hasStaleAxisOp = activeAxisOp.value?.let { it.targetHead.revertClock != latestClock } == true
        val hasStaleState = when (val current = mutableState.value) {
            ContextAxisPanelState.Idle,
            is ContextAxisPanelState.Cleared,
            -> false
            is ContextAxisPanelState.NoHistory -> current.revertClock != latestClock
            is ContextAxisPanelState.Loading -> current.targetHead.revertClock != latestClock
            is ContextAxisPanelState.Ready -> current.directory.head.revertClock != latestClock
            is ContextAxisPanelState.TooManyItems -> current.head.revertClock != latestClock
            is ContextAxisPanelState.Failed -> current.targetHead.revertClock != latestClock
        }
        if (!clockChanged && !hasStaleInMemory && !hasStaleAxisOp && !hasStaleState) return

        cancelActiveAxisOperation()
        cancelActiveHoverOperation()
        inMemoryAccepted.value = null
        openSessionEpochToken.value = null
        if (mutableState.value !is ContextAxisPanelState.Idle && mutableTerminalResetReason.value == null) {
            mutableState.value = ContextAxisPanelState.Cleared(ContextAxisResetReason.RevertClockChanged)
        }
        settlementGate.onHardReset()
        notifyResetListeners(ContextAxisResetReason.RevertClockChanged)
    }

    /**
     * Records an explicit `REVERT_CLOCK_MISMATCH` for [rejectedClock] across panel open/close cycles.
     * Late errors belonging to a generation strictly older than the currently observed generation
     * never clear the newer generation (§1). Returns `true` iff live state was cleared.
     */
    fun onGenerationRejected(rejectedClock: RevertClock): Boolean {
        mutableRejectedRevertClock.update { existing ->
            if (existing == null || rejectedClock.value > existing.value) rejectedClock else existing
        }
        val observed = currentObservedHeadOrNull()?.revertClock ?: lastObservedRevertClock.value
        if (observed != null && observed.value > rejectedClock.value) {
            return false
        }
        cancelActiveAxisOperation()
        cancelActiveHoverOperation()
        inMemoryAccepted.value = null
        openSessionEpochToken.value = null
        if (mutableState.value !is ContextAxisPanelState.Idle && mutableTerminalResetReason.value == null) {
            mutableState.value = ContextAxisPanelState.Cleared(ContextAxisResetReason.RevertClockChanged)
        }
        settlementGate.onHardReset()
        return true
    }

    /**
     * Called by [BuiltInSessionCore] on binding closure, auth expiration, protocol upgrade
     * quiescence, target disappearance, or history access revocation.
     */
    fun onBindingReset(reason: ContextAxisResetReason) {
        if (reason != ContextAxisResetReason.PanelClosed && reason != ContextAxisResetReason.RevertClockChanged) {
            mutableTerminalResetReason.update { existing ->
                if (existing == ContextAxisResetReason.BindingClosed) existing else reason
            }
        }
        cancelActiveAxisOperation()
        cancelActiveHoverOperation()
        inMemoryAccepted.value = null
        openSessionEpochToken.value = null
        mutableState.value = if (reason == ContextAxisResetReason.PanelClosed) {
            ContextAxisPanelState.Idle
        } else {
            ContextAxisPanelState.Cleared(reason)
        }
        settlementGate.onHardReset()
        notifyResetListeners(reason)
        if (reason == ContextAxisResetReason.BindingClosed) {
            resetListeners.value = emptyList()
        }
    }

    private suspend fun executeInspectOperation(
        op: ActiveAxisOperation,
        targetHead: TimelineHead,
        inMemorySameClock: AcceptedContextAxisDirectory?,
        forceOnlineRevalidate: Boolean,
        bypassPauseGate: Boolean,
        hasNewerTarget: () -> Boolean,
    ): ContextAxisLoadOutcome {
        val cache = contextAxisCache
        var epochToken: ClientCacheEpochToken? = null
        var persistentStructure: ContextAxisStructure? = null

        val hasEligibleInMemory = inMemorySameClock != null &&
            inMemorySameClock.head.revertClock == targetHead.revertClock &&
            inMemorySameClock.head.headIndex in 1L..targetHead.headIndex &&
            inMemorySameClock.meterId == expectedMeterId

        if (cache != null) {
            val capturedEpoch = openSessionEpochToken.value
            val canSkipPersistentLookup = hasEligibleInMemory &&
                capturedEpoch != null &&
                cache.isEpochTokenCurrent(capturedEpoch)
            if (canSkipPersistentLookup) {
                epochToken = capturedEpoch
            } else {
                val lookup = cache.loadLatestCandidate(
                    agentId = agentId,
                    meterId = expectedMeterId,
                )
                currentCoroutineContext().ensureActive()
                if (!isAxisOperationCurrent(op)) return ContextAxisLoadOutcome.Superseded

                epochToken = lookup.epochToken
                openSessionEpochToken.value = lookup.epochToken
                val cached = lookup.candidate
                if (cached != null && !hasEligibleInMemory) {
                    when (
                        val validated = validateContextAxisStructure(
                            head = cached.head,
                            meterId = cached.meterId,
                            cut = cached.cut,
                            items = cached.items,
                            expectedMeterId = expectedMeterId,
                        )
                    ) {
                        is ContextAxisStructureValidation.Valid -> {
                            persistentStructure = validated.structure
                        }
                        is ContextAxisStructureValidation.Invalid -> {
                            ContextAxisLogger.warn {
                                "Agent #${agentId.value} cached context axis failed validation (${validated.reason}); quarantining exact version."
                            }
                            if (validated.reason != ContextAxisRejectionReason.MeterIdMismatch) {
                                cache.removeExactVersion(
                                    agentId = agentId,
                                    meterId = cached.meterId,
                                    head = cached.head,
                                    epochToken = epochToken,
                                )
                            }
                        }
                    }
                }
            }
        }

        val plan = planContextAxisQuery(
            targetHead = targetHead,
            inMemoryBaseline = inMemorySameClock?.structure,
            persistentCandidate = persistentStructure,
            forceOnlineRevalidate = forceOnlineRevalidate,
            expectedMeterId = expectedMeterId,
            inMemoryBaselineToken = inMemorySameClock?.baselineToken,
        )
        when (plan) {
            ContextAxisQueryPlan.InvalidTargetHead -> {
                while (true) {
                    if (!awaitUnpausedBeforeCommit(op, bypassPauseGate)) {
                        return ContextAxisLoadOutcome.Superseded
                    }
                    if (!bypassPauseGate && settlementGate.isPausedNow) continue
                    if (!isAxisOperationCurrent(op)) return ContextAxisLoadOutcome.Superseded
                    mutableState.value = ContextAxisPanelState.Failed(
                        targetHead = targetHead,
                        reason = ContextAxisFailureReason.InvalidTargetHead,
                        retainedDirectory = inMemorySameClock,
                    )
                    return ContextAxisLoadOutcome.Failed(ContextAxisFailureReason.InvalidTargetHead)
                }
            }
            is ContextAxisQueryPlan.ReuseInMemory -> {
                val reused = inMemorySameClock
                if (reused == null) return ContextAxisLoadOutcome.Superseded
                while (true) {
                    if (!awaitUnpausedBeforeCommit(op, bypassPauseGate)) {
                        return ContextAxisLoadOutcome.Superseded
                    }
                    if (!bypassPauseGate && settlementGate.isPausedNow) continue
                    if (!isAxisOperationCurrent(op)) return ContextAxisLoadOutcome.Superseded
                    mutableState.value = ContextAxisPanelState.Ready(reused)
                    return ContextAxisLoadOutcome.Loaded(reused, reusedInMemory = true)
                }
            }
            is ContextAxisQueryPlan.Fetch -> return executePlannedFetch(
                op = op,
                plan = plan,
                epochToken = epochToken,
                retainedDirectory = inMemorySameClock,
                bypassPauseGate = bypassPauseGate,
                hasNewerTarget = hasNewerTarget,
            )
        }
    }

    private suspend fun executePlannedFetch(
        op: ActiveAxisOperation,
        plan: ContextAxisQueryPlan.Fetch,
        epochToken: ClientCacheEpochToken?,
        retainedDirectory: AcceptedContextAxisDirectory?,
        bypassPauseGate: Boolean,
        hasNewerTarget: () -> Boolean,
    ): ContextAxisLoadOutcome {
        if (!isAxisOperationCurrent(op)) return ContextAxisLoadOutcome.Superseded

        val rawResult = try {
            projection.read(plan.query)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            return handleAxisReadFailure(
                op = op,
                targetHead = plan.query.atHead,
                retainedDirectory = retainedDirectory,
                failure = failure,
                bypassPauseGate = bypassPauseGate,
            )
        }

        currentCoroutineContext().ensureActive()
        if (!isAxisOperationCurrent(op)) return ContextAxisLoadOutcome.Superseded

        val cache = contextAxisCache
        val baseline = plan.baseline
        val usedPersistentCandidate = baseline?.source == ContextAxisBaselineSource.PersistentCandidate
        val epochStillCurrent = cache != null && epochToken != null && cache.isEpochTokenCurrent(epochToken)

        if (usedPersistentCandidate &&
            rawResult is AgentHistoryResult.ContextAxis &&
            rawResult.body is ContextAxisBody.Append &&
            !epochStillCurrent
        ) {
            ContextAxisLogger.info {
                "Agent #${agentId.value} cache epoch changed while context_axis Append was in flight; running single cold read."
            }
            return executeSingleAuthorizedColdRetry(
                op = op,
                targetHead = plan.query.atHead,
                epochToken = null,
                retainedDirectory = retainedDirectory,
                bypassPauseGate = bypassPauseGate,
                hasNewerTarget = hasNewerTarget,
            )
        }

        val acceptance = acceptContextAxisResult(
            request = plan.query,
            result = rawResult,
            baseline = baseline,
            expectedMeterId = expectedMeterId,
        )
        return settleAcceptance(
            op = op,
            targetHead = plan.query.atHead,
            acceptance = acceptance,
            epochToken = epochToken,
            retainedDirectory = retainedDirectory,
            allowColdRetry = true,
            usedInMemoryBaseline = baseline?.source == ContextAxisBaselineSource.InMemoryAccepted,
            bypassPauseGate = bypassPauseGate,
            hasNewerTarget = hasNewerTarget,
        )
    }

    private suspend fun settleAcceptance(
        op: ActiveAxisOperation,
        targetHead: TimelineHead,
        acceptance: ContextAxisAcceptance,
        epochToken: ClientCacheEpochToken?,
        retainedDirectory: AcceptedContextAxisDirectory?,
        allowColdRetry: Boolean,
        usedInMemoryBaseline: Boolean,
        bypassPauseGate: Boolean,
        hasNewerTarget: () -> Boolean,
    ): ContextAxisLoadOutcome {
        if (!isAxisOperationCurrent(op)) return ContextAxisLoadOutcome.Superseded

        when (acceptance) {
            is ContextAxisAcceptance.Accepted -> {
                while (true) {
                    if (!awaitUnpausedBeforeCommit(op, bypassPauseGate)) {
                        return ContextAxisLoadOutcome.Superseded
                    }
                    if (!bypassPauseGate && settlementGate.isPausedNow) continue
                    if (!isAxisOperationCurrent(op)) return ContextAxisLoadOutcome.Superseded
                    val directory = acceptance.directory
                    if (inMemoryAccepted.value !== directory) {
                        cancelActiveHoverOperation()
                    }
                    inMemoryAccepted.value = directory
                    mutableState.value = ContextAxisPanelState.Ready(directory)
                    applyPostAcceptCacheEffect(acceptance.cacheEffect, epochToken)
                    return ContextAxisLoadOutcome.Loaded(directory, reusedInMemory = false)
                }
            }
            is ContextAxisAcceptance.TooManyItems -> {
                // Evict exact outdated cache immediately without disturbing an active paused view.
                applyRemovalCacheEffect(acceptance.cacheEffect, epochToken)
                while (true) {
                    if (!awaitUnpausedBeforeCommit(op, bypassPauseGate)) {
                        return ContextAxisLoadOutcome.Superseded
                    }
                    if (!bypassPauseGate && settlementGate.isPausedNow) continue
                    if (!isAxisOperationCurrent(op)) return ContextAxisLoadOutcome.Superseded
                    if (hasNewerTarget()) {
                        return ContextAxisLoadOutcome.SkippedStaleTooManyItems
                    }
                    cancelActiveHoverOperation()
                    inMemoryAccepted.value = null
                    mutableState.value = ContextAxisPanelState.TooManyItems(
                        head = acceptance.head,
                        meterId = acceptance.meterId,
                        savedPrefix = acceptance.savedPrefix,
                        limit = acceptance.limit,
                        exceededDuringMerge = acceptance.exceededDuringMerge,
                    )
                    return ContextAxisLoadOutcome.TooManyItems(
                        head = acceptance.head,
                        meterId = acceptance.meterId,
                        savedPrefix = acceptance.savedPrefix,
                        limit = acceptance.limit,
                        exceededDuringMerge = acceptance.exceededDuringMerge,
                    )
                }
            }
            is ContextAxisAcceptance.Rejected -> {
                applyRemovalCacheEffect(acceptance.cacheEffect, epochToken)
                if (allowColdRetry && acceptance.allowSingleColdRetry) {
                    ContextAxisLogger.warn {
                        "Agent #${agentId.value} cached context axis candidate rejected (${acceptance.reason}); isolated exact version and running single cold read."
                    }
                    return executeSingleAuthorizedColdRetry(
                        op = op,
                        targetHead = targetHead,
                        epochToken = epochToken,
                        retainedDirectory = retainedDirectory,
                        bypassPauseGate = bypassPauseGate,
                        hasNewerTarget = hasNewerTarget,
                    )
                }
                if (acceptance.reason == ContextAxisRejectionReason.RevertClockMismatch) {
                    // Hard generation mismatch never waits on reading pause.
                    onGenerationRejected(targetHead.revertClock)
                    onGenerationRejectedNotice(targetHead.revertClock)
                    return ContextAxisLoadOutcome.Failed(ContextAxisFailureReason.RevertClockMismatch)
                }
                while (true) {
                    if (!awaitUnpausedBeforeCommit(op, bypassPauseGate)) {
                        return ContextAxisLoadOutcome.Superseded
                    }
                    if (!bypassPauseGate && settlementGate.isPausedNow) continue
                    if (!isAxisOperationCurrent(op)) return ContextAxisLoadOutcome.Superseded
                    val nextRetained = if (usedInMemoryBaseline) {
                        cancelActiveHoverOperation()
                        inMemoryAccepted.value = null
                        null
                    } else {
                        retainedDirectory
                    }
                    val failureReason = ContextAxisFailureReason.InvalidResponse(acceptance.reason)
                    mutableState.value = ContextAxisPanelState.Failed(
                        targetHead = targetHead,
                        reason = failureReason,
                        retainedDirectory = nextRetained,
                    )
                    return ContextAxisLoadOutcome.Failed(failureReason)
                }
            }
        }
        error("Unreachable acceptance settlement branch.")
    }

    private suspend fun executeSingleAuthorizedColdRetry(
        op: ActiveAxisOperation,
        targetHead: TimelineHead,
        epochToken: ClientCacheEpochToken?,
        retainedDirectory: AcceptedContextAxisDirectory?,
        bypassPauseGate: Boolean,
        hasNewerTarget: () -> Boolean,
    ): ContextAxisLoadOutcome {
        currentCoroutineContext().ensureActive()
        blockedFailureOrNull()?.let { blocked ->
            return ContextAxisLoadOutcome.Failed(blocked)
        }
        if (!isAxisOperationCurrent(op)) return ContextAxisLoadOutcome.Superseded
        val liveHead = currentObservedHeadOrNull()
            ?: return ContextAxisLoadOutcome.Failed(ContextAxisFailureReason.BindingClosed)
        if (liveHead.revertClock != targetHead.revertClock) {
            onGenerationChanged(liveHead.revertClock)
            return ContextAxisLoadOutcome.Failed(ContextAxisFailureReason.RevertClockMismatch)
        }
        if (targetHead.headIndex !in 1L..liveHead.headIndex) {
            while (true) {
                if (!awaitUnpausedBeforeCommit(op, bypassPauseGate)) {
                    return ContextAxisLoadOutcome.Superseded
                }
                if (!bypassPauseGate && settlementGate.isPausedNow) continue
                if (!isAxisOperationCurrent(op)) return ContextAxisLoadOutcome.Superseded
                mutableState.value = ContextAxisPanelState.Failed(
                    targetHead = targetHead,
                    reason = ContextAxisFailureReason.InvalidTargetHead,
                    retainedDirectory = retainedDirectory,
                )
                return ContextAxisLoadOutcome.Failed(ContextAxisFailureReason.InvalidTargetHead)
            }
        }

        val coldQuery = AgentHistoryQuery.ContextAxis(atHead = targetHead, baseHead = null)
        val coldResult = try {
            projection.read(coldQuery)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            return handleAxisReadFailure(
                op = op,
                targetHead = targetHead,
                retainedDirectory = retainedDirectory,
                failure = failure,
                bypassPauseGate = bypassPauseGate,
            )
        }

        currentCoroutineContext().ensureActive()
        if (!isAxisOperationCurrent(op)) return ContextAxisLoadOutcome.Superseded

        val coldAcceptance = acceptContextAxisResult(
            request = coldQuery,
            result = coldResult,
            baseline = null,
            expectedMeterId = expectedMeterId,
        )
        return settleAcceptance(
            op = op,
            targetHead = targetHead,
            acceptance = coldAcceptance,
            epochToken = epochToken?.takeIf { contextAxisCache?.isEpochTokenCurrent(it) == true },
            retainedDirectory = retainedDirectory,
            allowColdRetry = false,
            usedInMemoryBaseline = false,
            bypassPauseGate = bypassPauseGate,
            hasNewerTarget = hasNewerTarget,
        )
    }

    private suspend fun awaitUnpausedBeforeCommit(
        op: ActiveAxisOperation,
        bypassPauseGate: Boolean,
    ): Boolean {
        currentCoroutineContext().ensureActive()
        if (!isAxisOperationCurrent(op)) return false
        if (bypassPauseGate) return true
        return settlementGate.awaitUnpaused(shouldAbort = { !isAxisOperationCurrent(op) })
    }

    private fun applyPostAcceptCacheEffect(
        effect: ContextAxisCacheEffect,
        epochToken: ClientCacheEpochToken?,
    ) {
        val cache = contextAxisCache ?: return
        when (effect) {
            ContextAxisCacheEffect.NoWrite -> Unit
            is ContextAxisCacheEffect.Persist -> {
                if (epochToken == null ||
                    !isAuthorizedAndActive() ||
                    mutableTerminalResetReason.value != null ||
                    !cache.isEpochTokenCurrent(epochToken)
                ) {
                    return
                }
                val liveHead = currentObservedHeadOrNull() ?: return
                if (liveHead.revertClock != effect.structure.head.revertClock) return
                if (isGenerationRejected(effect.structure.head.revertClock)) return
                val manifest = effect.structure.toCachedManifestOrNull() ?: return
                cache.submitAcceptedManifest(
                    epochToken = epochToken,
                    agentId = agentId,
                    manifest = manifest,
                )
            }
            is ContextAxisCacheEffect.EvictExact -> {
                cache.removeExactVersion(
                    agentId = agentId,
                    meterId = expectedMeterId,
                    head = effect.head,
                    epochToken = epochToken,
                )
            }
            is ContextAxisCacheEffect.QuarantineExact -> {
                cache.removeExactVersion(
                    agentId = agentId,
                    meterId = expectedMeterId,
                    head = effect.head,
                    epochToken = epochToken,
                )
            }
        }
    }

    private fun applyRemovalCacheEffect(
        effect: ContextAxisCacheEffect,
        epochToken: ClientCacheEpochToken?,
    ) {
        val cache = contextAxisCache ?: return
        when (effect) {
            is ContextAxisCacheEffect.EvictExact -> {
                cache.removeExactVersion(
                    agentId = agentId,
                    meterId = expectedMeterId,
                    head = effect.head,
                    epochToken = epochToken,
                )
            }
            is ContextAxisCacheEffect.QuarantineExact -> {
                cache.removeExactVersion(
                    agentId = agentId,
                    meterId = expectedMeterId,
                    head = effect.head,
                    epochToken = epochToken,
                )
            }
            ContextAxisCacheEffect.NoWrite,
            is ContextAxisCacheEffect.Persist,
            -> Unit
        }
    }

    private suspend fun handleAxisReadFailure(
        op: ActiveAxisOperation,
        targetHead: TimelineHead,
        retainedDirectory: AcceptedContextAxisDirectory?,
        failure: Throwable,
        bypassPauseGate: Boolean,
    ): ContextAxisLoadOutcome {
        val currentOp = activeAxisOp.value
        if (currentOp != null && currentOp !== op) return ContextAxisLoadOutcome.Superseded
        val reason = failure.toContextAxisFailureReason()
        if (reason == ContextAxisFailureReason.RevertClockMismatch) {
            // Hard generation mismatch never waits on reading pause (even if already converged by projection.read).
            onGenerationRejected(targetHead.revertClock)
            onGenerationRejectedNotice(targetHead.revertClock)
            return ContextAxisLoadOutcome.Failed(reason)
        }
        val resetReason = reason.toResetReasonOrNull()
        if (resetReason != null) {
            // Hard failures never wait on reading pause (even if already converged by projection.read).
            onBindingReset(resetReason)
            return ContextAxisLoadOutcome.Failed(reason)
        }
        if (currentOp !== op) return ContextAxisLoadOutcome.Superseded
        while (true) {
            if (!awaitUnpausedBeforeCommit(op, bypassPauseGate)) {
                return ContextAxisLoadOutcome.Superseded
            }
            if (!bypassPauseGate && settlementGate.isPausedNow) continue
            if (!isAxisOperationCurrent(op)) return ContextAxisLoadOutcome.Superseded
            val safeRetained = retainedDirectory?.takeIf {
                isAuthorizedAndActive() &&
                    mutableTerminalResetReason.value == null &&
                    !isGenerationRejected(it.head.revertClock) &&
                    currentObservedHeadOrNull()?.revertClock == it.head.revertClock
            }
            mutableState.value = ContextAxisPanelState.Failed(
                targetHead = targetHead,
                reason = reason,
                retainedDirectory = safeRetained,
            )
            return ContextAxisLoadOutcome.Failed(reason)
        }
    }

    private fun handleHoverReadFailure(
        hoverOp: ActiveHoverOperation,
        expectedRevertClock: RevertClock,
        failure: Throwable,
    ): ContextAxisHoverOutcome {
        val currentHover = activeHoverOp.value
        if (currentHover != null && currentHover !== hoverOp) return ContextAxisHoverOutcome.Superseded
        val reason = failure.toContextAxisFailureReason()
        if (reason == ContextAxisFailureReason.RevertClockMismatch) {
            onGenerationRejected(expectedRevertClock)
            onGenerationRejectedNotice(expectedRevertClock)
            return ContextAxisHoverOutcome.Failed(reason)
        }
        val resetReason = reason.toResetReasonOrNull()
        if (resetReason != null) {
            onBindingReset(resetReason)
            return ContextAxisHoverOutcome.Failed(reason)
        }
        if (currentHover !== hoverOp) return ContextAxisHoverOutcome.Superseded
        return ContextAxisHoverOutcome.Failed(reason)
    }

    private fun publishNoHistory(revertClock: RevertClock): ContextAxisLoadOutcome.NoHistory {
        cancelActiveAxisOperation()
        cancelActiveHoverOperation()
        inMemoryAccepted.value = null
        mutableState.value = ContextAxisPanelState.NoHistory(revertClock)
        return ContextAxisLoadOutcome.NoHistory(revertClock)
    }

    private fun blockedFailureOrNull(): ContextAxisFailureReason? {
        mutableTerminalResetReason.value?.let { terminal ->
            if (mutableState.value !is ContextAxisPanelState.Cleared) {
                mutableState.value = ContextAxisPanelState.Cleared(terminal)
            }
            return terminal.toFailureReason()
        }
        if (isAuthExpired()) {
            onBindingReset(ContextAxisResetReason.AuthExpired)
            return ContextAxisFailureReason.Unauthenticated
        }
        if (isUpgradeQuiesced()) {
            onBindingReset(ContextAxisResetReason.UpgradeRequired)
            return ContextAxisFailureReason.UpgradeRequired
        }
        if (!isAuthorizedAndActive()) {
            onBindingReset(ContextAxisResetReason.BindingClosed)
            return ContextAxisFailureReason.BindingClosed
        }
        return null
    }

    private fun isGenerationRejected(clock: RevertClock): Boolean {
        val rejected = mutableRejectedRevertClock.value ?: return false
        return clock.value <= rejected.value
    }

    private fun isAxisOperationCurrent(op: ActiveAxisOperation): Boolean {
        if (activeAxisOp.value !== op) return false
        if (mutableTerminalResetReason.value != null) return false
        if (!isAuthorizedAndActive()) return false
        if (isGenerationRejected(op.targetHead.revertClock)) return false
        val liveHead = currentObservedHeadOrNull() ?: return false
        return liveHead.revertClock == op.targetHead.revertClock
    }

    private fun currentObservedHeadOrNull(): TimelineHead? = try {
        projection.currentHead()
    } catch (_: Throwable) {
        null
    }

    private fun recordObservedRevertClock(clock: RevertClock) {
        lastObservedRevertClock.update { existing ->
            if (existing == null || clock.value > existing.value) clock else existing
        }
    }

    private fun installActiveAxisOperation(next: ActiveAxisOperation) {
        val previous = activeAxisOp.getAndUpdate { next }
        previous?.cancelSuperseded()
    }

    private fun cancelActiveAxisOperation() {
        val previous = activeAxisOp.getAndUpdate { null }
        previous?.cancelSuperseded()
    }

    private fun installActiveHoverOperation(next: ActiveHoverOperation) {
        val previous = activeHoverOp.getAndUpdate { next }
        previous?.cancelSuperseded()
    }

    private fun cancelActiveHoverOperation() {
        val previous = activeHoverOp.getAndUpdate { null }
        previous?.cancelSuperseded()
    }

    private fun notifyResetListeners(reason: ContextAxisResetReason) {
        val listeners = resetListeners.value
        for (listener in listeners) {
            try {
                listener(reason)
            } catch (failure: Throwable) {
                ContextAxisLogger.warn(failure) {
                    "Agent #${agentId.value} context inspection reset listener failed."
                }
            }
        }
    }
}

private fun maxRevertClock(a: RevertClock, b: RevertClock): RevertClock =
    if (a.value >= b.value) a else b

private fun ContextAxisResetReason.toFailureReason(): ContextAxisFailureReason = when (this) {
    ContextAxisResetReason.AuthExpired -> ContextAxisFailureReason.Unauthenticated
    ContextAxisResetReason.AccessDenied -> ContextAxisFailureReason.AccessDenied
    ContextAxisResetReason.UpgradeRequired -> ContextAxisFailureReason.UpgradeRequired
    ContextAxisResetReason.TargetUnavailable -> ContextAxisFailureReason.TargetUnavailable
    ContextAxisResetReason.RevertClockChanged -> ContextAxisFailureReason.RevertClockMismatch
    ContextAxisResetReason.PanelClosed,
    ContextAxisResetReason.BindingClosed,
    -> ContextAxisFailureReason.BindingClosed
}

private sealed interface ValidatedHoverTarget {
    data class History(
        val expectedItem: ContextAxisItem,
    ) : ValidatedHoverTarget

    data class Setting(
        val target: ContextHoverTarget.Setting,
        val expectedStatus: ContextFieldStatus,
    ) : ValidatedHoverTarget
}

private fun validateHoverTarget(
    directory: AcceptedContextAxisDirectory,
    target: ContextHoverTarget,
): ValidatedHoverTarget? = when (target) {
    is ContextHoverTarget.History -> {
        if (target.key.commitIndex > directory.head.headIndex) return null
        val index = directory.items.binarySearch { item -> item.key.compareTo(target.key) }
        if (index < 0) return null
        ValidatedHoverTarget.History(directory.items[index])
    }
    is ContextHoverTarget.Setting -> {
        val prefix = directory.savedPrefix
        if (prefix.runner == ContextRunnerKind.Acp) return null
        if (target.position != prefix.settingsPosition) return null
        val fieldStatus = when (target.field) {
            ContextSettingField.Instructions -> prefix.instructions
            ContextSettingField.Cwd -> prefix.cwd
        }
        if (fieldStatus == ContextFieldStatus.Absent) return null
        ValidatedHoverTarget.Setting(target, fieldStatus)
    }
}

private fun isHoverResponseConsistent(
    found: ContextHoverFound,
    expected: ValidatedHoverTarget,
    requestedBlock: Int?,
): Boolean {
    val body = found.body
    if (body is ContextTextBody.Content) {
        if (requestedBlock != null && body.block != requestedBlock) return false
        if (requestedBlock == null && body.block != body.lastBlock) return false
    }
    return when (expected) {
        is ValidatedHoverTarget.History -> {
            if (found !is ContextHoverFound.History) return false
            if (found.key != expected.expectedItem.key || found.kind != expected.expectedItem.kind) return false
            when (val measure = expected.expectedItem.measure) {
                is ContextItemMeasure.Measured -> body is ContextTextBody.Content
                is ContextItemMeasure.Restricted -> body is ContextTextBody.Restricted && body.reason == measure.reason
                is ContextItemMeasure.Media -> body is ContextHoverBody.Media && body.category == measure.category
                ContextItemMeasure.Unknown -> body == ContextHoverBody.Unknown
            }
        }
        is ValidatedHoverTarget.Setting -> {
            if (found !is ContextHoverFound.Setting) return false
            if (found.position != expected.target.position || found.field != expected.target.field) return false
            when (val status = expected.expectedStatus) {
                ContextFieldStatus.Absent -> false
                is ContextFieldStatus.Readable -> body is ContextTextBody.Content
                is ContextFieldStatus.Restricted -> body is ContextTextBody.Restricted && body.reason == status.reason
            }
        }
    }
}

private fun ContextAxisStructure.toCachedManifestOrNull(): CachedContextAxisManifest? =
    if (head.headIndex <= 0L || !CachedContextAxisManifest.isValidMeterId(meterId)) {
        null
    } else {
        try {
            CachedContextAxisManifest(
                head = head,
                meterId = meterId,
                cut = cut,
                items = items,
            )
        } catch (_: IllegalArgumentException) {
            null
        }
    }

private fun ContextAxisFailureReason.toResetReasonOrNull(): ContextAxisResetReason? = when (this) {
    ContextAxisFailureReason.Unauthenticated -> ContextAxisResetReason.AuthExpired
    ContextAxisFailureReason.AccessDenied -> ContextAxisResetReason.AccessDenied
    ContextAxisFailureReason.TargetUnavailable -> ContextAxisResetReason.TargetUnavailable
    ContextAxisFailureReason.UpgradeRequired -> ContextAxisResetReason.UpgradeRequired
    ContextAxisFailureReason.RevertClockMismatch -> ContextAxisResetReason.RevertClockChanged
    ContextAxisFailureReason.BindingClosed -> ContextAxisResetReason.BindingClosed
    ContextAxisFailureReason.InvalidTargetHead,
    ContextAxisFailureReason.InvalidRequest,
    ContextAxisFailureReason.TimedOut,
    ContextAxisFailureReason.Busy,
    ContextAxisFailureReason.ResponseTooLarge,
    ContextAxisFailureReason.Unavailable,
    is ContextAxisFailureReason.InvalidResponse,
    ContextAxisFailureReason.UnexpectedError,
    -> null
}

internal fun Throwable.toContextAxisFailureReason(): ContextAxisFailureReason = when {
    this is RevertClockMismatchException || hasBusinessErrorCode(BusinessErrorCode.REVERT_CLOCK_MISMATCH) ->
        ContextAxisFailureReason.RevertClockMismatch
    this is InvalidHistoryBoundaryException || hasBusinessErrorCode(BusinessErrorCode.INVALID_HISTORY_BOUNDARY) ->
        ContextAxisFailureReason.InvalidTargetHead
    this is AgentNotFound || this is SessionNotFound ||
        hasBusinessErrorCode(BusinessErrorCode.AGENT_NOT_FOUND) ||
        hasBusinessErrorCode(BusinessErrorCode.SESSION_NOT_FOUND) ->
        ContextAxisFailureReason.TargetUnavailable
    hasBusinessErrorCode(BusinessErrorCode.UNAUTHENTICATED) ->
        ContextAxisFailureReason.Unauthenticated
    hasBusinessErrorCode(BusinessErrorCode.UPGRADE_REQUIRED) ->
        ContextAxisFailureReason.UpgradeRequired
    hasBusinessErrorCode(BusinessErrorCode.FORBIDDEN) || hasBusinessErrorCode(BusinessErrorCode.FORBIDDEN_SCOPE) ->
        ContextAxisFailureReason.AccessDenied
    hasBusinessErrorCode(BusinessErrorCode.DEADLINE_EXCEEDED) ->
        ContextAxisFailureReason.TimedOut
    hasBusinessErrorCode(BusinessErrorCode.BUSY) || hasBusinessErrorCode(BusinessErrorCode.RATE_LIMITED) ->
        ContextAxisFailureReason.Busy
    hasBusinessErrorCode(BusinessErrorCode.RESPONSE_LIMIT) ||
        hasBusinessErrorCode(BusinessErrorCode.REQUEST_TOO_LARGE) ->
        ContextAxisFailureReason.ResponseTooLarge
    hasBusinessErrorCode(BusinessErrorCode.INVALID_REQUEST) ||
        hasBusinessErrorCode(BusinessErrorCode.AGENT_NOT_INITIALIZED) ||
        hasBusinessErrorCode(BusinessErrorCode.NOT_FOUND) ->
        ContextAxisFailureReason.InvalidRequest
    hasBusinessErrorCode(BusinessErrorCode.UNAVAILABLE) ||
        hasBusinessErrorCode(BusinessErrorCode.PROVIDER_UNAVAILABLE) ||
        this is BusinessTransportUnavailable ||
        isRetryableRpcRead() ->
        ContextAxisFailureReason.Unavailable
    else -> ContextAxisFailureReason.UnexpectedError
}

internal fun Throwable.toContextAxisBindingResetReason(): ContextAxisResetReason =
    toContextAxisFailureReason().toResetReasonOrNull() ?: ContextAxisResetReason.BindingClosed
