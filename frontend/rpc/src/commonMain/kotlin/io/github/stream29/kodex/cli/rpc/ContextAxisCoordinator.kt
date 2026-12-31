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
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update

private val ContextAxisLogger = KotlinLogging.logger {}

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

/** Current right-sidebar A68 structure-manifest state bound to one live [RpcSessionBinding]. */
internal sealed interface ContextAxisPanelState {
    /** Panel has not opened yet or was closed (in-memory state released; SQLite cache untouched). */
    data object Idle : ContextAxisPanelState

    /** Agent has no committed history (`headIndex == 0`); never queries commit 0. */
    data class NoHistory(
        val revertClock: RevertClock,
    ) : ContextAxisPanelState

    /** Explicit user-initiated axis read for [targetHead] is in flight. */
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
     * Explicit read failed or was rejected. [retainedDirectory] is always `null` on auth, access,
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

/** Result returned to the caller of an explicit A68 `context_axis` inspection operation. */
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
 * [ContextAxisCachePort]. Never creates independent subscriptions or polling, never fetches
 * automatically on new commits, never displays SQLite candidates offline, and never persists
 * `savedPrefix`, hover bodies, or A73 snapshots.
 */
internal interface ContextAxisInspectionPort {
    val agentId: AgentId

    /** Same confirmed [TimelineHead] stream as [RpcSessionBinding.head] for `Inspect latest` UI. */
    val head: StateFlow<TimelineHead>

    /** Current right-sidebar axis state for this exact binding. */
    val state: StateFlow<ContextAxisPanelState>

    /**
     * Captures the currently confirmed head and explicitly inspects it (used on initial panel open,
     * `Inspect latest`, or explicit manual `Retry`). Empty head (`headIndex == 0`) yields
     * [ContextAxisLoadOutcome.NoHistory] without querying commit 0.
     */
    suspend fun openOrInspectLatest(
        forceOnlineRevalidate: Boolean = false,
    ): ContextAxisLoadOutcome

    /**
     * Explicitly inspects historical commit index [targetIndex] (`1..currentHead.headIndex`) under
     * the currently confirmed revert clock (for `Go to...` navigation).
     */
    suspend fun inspectAt(
        targetIndex: Long,
        forceOnlineRevalidate: Boolean = false,
    ): ContextAxisLoadOutcome

    /**
     * Explicitly inspects [targetHead] using same-panel equal-head reuse, online A68 `Full`/`Append`
     * verification against in-memory or SQLite candidates, single authorized cold retry on bad
     * persistent candidates, and strict acceptance/writeback rules.
     */
    suspend fun inspectAt(
        targetHead: TimelineHead,
        forceOnlineRevalidate: Boolean = false,
    ): ContextAxisLoadOutcome

    /**
     * On-demand single-item, single-block A68 `context_hover` read bound to the exact currently
     * accepted [expectedDirectory]. Validates target domain, real key existence, and response
     * integrity without storing any hover body in the coordinator or SQLite.
     */
    suspend fun readHover(
        expectedDirectory: AcceptedContextAxisDirectory,
        target: ContextHoverTarget,
        block: Int?,
    ): ContextAxisHoverOutcome

    /** Cancels any in-flight axis read without clearing an already accepted directory. */
    fun cancelInFlightAxis()

    /** Cancels any in-flight hover read (for example on pointer leave, scroll, zoom, or resize). */
    fun cancelInFlightHover()

    /**
     * Releases all in-memory panel state and cancels in-flight axis/hover reads when the right
     * sidebar closes, without deleting qualified SQLite structure snapshots. Notifies any
     * registered A73 binding listener with [ContextAxisResetReason.PanelClosed].
     */
    fun closePanel()
}

/**
 * Binding-scoped A73 access and lifecycle seam exposed by [RpcSessionBinding] for `#11592`'s
 * `ContextCurrentSources*.kt` and the future Context Inspection ViewModel.
 *
 * Reuses the exact authenticated binding (`X-Kodex-Expected-Subject`, `mayRetry = { false }`),
 * observed [head], and lifecycle reset hooks without creating second subscriptions or touching
 * client SQLite. A73 failures (such as `SourceUnavailable` or environment `FilesRead` denial) stay
 * isolated from the A68 history axis unless the binding itself loses auth/session/agent/generation.
 */
internal interface ContextSourcesBindingAccess {
    val agentId: AgentId
    val head: StateFlow<TimelineHead>
    val publishedCore: StateFlow<AgentSnapshotResult?>
    val isBindingActive: Boolean

    fun ensureBindingActive()

    /** Executes one A73 `scanCurrent` or `read` call on this exact authenticated binding. */
    suspend fun readContextSources(query: ContextSourcesQuery): ContextSourcesResult

    /**
     * Registers a lightweight synchronous listener invoked on binding close, auth expiry, protocol
     * upgrade quiescence, missing agent/session, revert-clock advance, or right-sidebar panel close.
     * Returns an idempotent disposer that unregisters the listener.
     */
    fun registerResetListener(onReset: (ContextAxisResetReason) -> Unit): () -> Unit

    /** Maps transport/business failures using the same closed English-UI failure taxonomy. */
    fun classifyFailure(failure: Throwable): ContextAxisFailureReason
}

/**
 * Per-binding coordinator implementing U3 Context Inspection axis reading, shared SQLite candidate
 * lookup/writeback/quarantine, single authorized cold retry, strict hover verification, and
 * binding-scoped A73 handoff.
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
    private val expectedMeterId: String = ContextInspectionContract.MeterId,
) : ContextAxisInspectionPort {
    private class ActiveAxisOperation(
        val targetHead: TimelineHead,
        val job: Job,
    )

    private class ActiveHoverOperation(
        val job: Job,
    )

    private val activeAxisOp = MutableStateFlow<ActiveAxisOperation?>(null)
    private val activeHoverOp = MutableStateFlow<ActiveHoverOperation?>(null)
    private val inMemoryAccepted = MutableStateFlow<AcceptedContextAxisDirectory?>(null)
    private val lastObservedRevertClock = MutableStateFlow<RevertClock?>(null)
    private val resetListeners = MutableStateFlow<List<(ContextAxisResetReason) -> Unit>>(emptyList())

    private val mutableState = MutableStateFlow<ContextAxisPanelState>(ContextAxisPanelState.Idle)
    override val head: StateFlow<TimelineHead>
        get() = projection.head
    override val state: StateFlow<ContextAxisPanelState> = mutableState.asStateFlow()

    val contextSourcesAccess: ContextSourcesBindingAccess = object : ContextSourcesBindingAccess {
        override val agentId: AgentId
            get() = this@ContextAxisCoordinator.agentId

        override val head: StateFlow<TimelineHead>
            get() = projection.head

        override val publishedCore: StateFlow<AgentSnapshotResult?>
            get() = projection.publishedCore

        override val isBindingActive: Boolean
            get() = isAuthorizedAndActive()

        override fun ensureBindingActive() {
            ensureBindingActiveCheck()
            check(!isAuthExpired()) { "Authentication expired for this workspace binding." }
            check(!isUpgradeQuiesced()) { "Workspace protocol upgrade is required." }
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
            if (!isAuthorizedAndActive()) {
                return {}
            }
            resetListeners.update { current -> current + onReset }
            if (!isAuthorizedAndActive()) {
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

    override suspend fun openOrInspectLatest(
        forceOnlineRevalidate: Boolean,
    ): ContextAxisLoadOutcome {
        blockedFailureOrNull()?.let { blocked ->
            return ContextAxisLoadOutcome.Failed(blocked)
        }
        val currentHead = currentObservedHeadOrNull()
            ?: return ContextAxisLoadOutcome.Failed(ContextAxisFailureReason.BindingClosed)
        if (currentHead.headIndex <= 0L) {
            return publishNoHistory(currentHead.revertClock)
        }
        return inspectAt(currentHead, forceOnlineRevalidate = forceOnlineRevalidate)
    }

    override suspend fun inspectAt(
        targetIndex: Long,
        forceOnlineRevalidate: Boolean,
    ): ContextAxisLoadOutcome {
        blockedFailureOrNull()?.let { blocked ->
            return ContextAxisLoadOutcome.Failed(blocked)
        }
        val currentHead = currentObservedHeadOrNull()
            ?: return ContextAxisLoadOutcome.Failed(ContextAxisFailureReason.BindingClosed)
        if (currentHead.headIndex <= 0L) {
            return publishNoHistory(currentHead.revertClock)
        }
        if (targetIndex !in 1L..currentHead.headIndex) {
            return ContextAxisLoadOutcome.Failed(ContextAxisFailureReason.InvalidTargetHead)
        }
        return inspectAt(
            targetHead = TimelineHead(currentHead.revertClock, targetIndex),
            forceOnlineRevalidate = forceOnlineRevalidate,
        )
    }

    override suspend fun inspectAt(
        targetHead: TimelineHead,
        forceOnlineRevalidate: Boolean,
    ): ContextAxisLoadOutcome {
        currentCoroutineContext().ensureActive()
        blockedFailureOrNull()?.let { blocked ->
            return ContextAxisLoadOutcome.Failed(blocked)
        }
        val observedHead = currentObservedHeadOrNull()
            ?: return ContextAxisLoadOutcome.Failed(ContextAxisFailureReason.BindingClosed)
        recordObservedRevertClock(observedHead.revertClock)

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
            cancelActiveAxisOperation()
            mutableState.value = ContextAxisPanelState.Ready(currentInMemory)
            return ContextAxisLoadOutcome.Loaded(currentInMemory, reusedInMemory = true)
        }

        return coroutineScope {
            val opJob = requireNotNull(coroutineContext[Job])
            val op = ActiveAxisOperation(
                targetHead = targetHead,
                job = opJob,
            )
            installActiveAxisOperation(op)
            cancelActiveHoverOperation()
            mutableState.value = ContextAxisPanelState.Loading(
                targetHead = targetHead,
                retainedDirectory = currentInMemory,
            )

            try {
                executeInspectOperation(
                    op = op,
                    targetHead = targetHead,
                    inMemorySameClock = currentInMemory,
                    forceOnlineRevalidate = forceOnlineRevalidate,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } finally {
                if (activeAxisOp.compareAndSet(expect = op, update = null)) {
                    if (mutableState.value is ContextAxisPanelState.Loading) {
                        val retained = inMemoryAccepted.value?.takeIf {
                            it.head.revertClock == targetHead.revertClock && isAuthorizedAndActive()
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

        return coroutineScope {
            val hoverJob = requireNotNull(coroutineContext[Job])
            val hoverOp = ActiveHoverOperation(
                job = hoverJob,
            )
            installActiveHoverOperation(hoverOp)
            try {
                val result = try {
                    projection.read(query)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Throwable) {
                    return@coroutineScope handleHoverReadFailure(hoverOp, failure)
                }

                currentCoroutineContext().ensureActive()
                if (activeHoverOp.value !== hoverOp) {
                    return@coroutineScope ContextAxisHoverOutcome.Superseded
                }
                blockedFailureOrNull()?.let { blocked ->
                    return@coroutineScope ContextAxisHoverOutcome.Failed(blocked)
                }
                if (inMemoryAccepted.value !== expectedDirectory) {
                    return@coroutineScope ContextAxisHoverOutcome.StaleDirectory
                }
                val postHead = currentObservedHeadOrNull()
                    ?: return@coroutineScope ContextAxisHoverOutcome.Failed(ContextAxisFailureReason.BindingClosed)
                if (postHead.revertClock != expectedDirectory.head.revertClock) {
                    onGenerationChanged(postHead.revertClock)
                    return@coroutineScope ContextAxisHoverOutcome.Failed(ContextAxisFailureReason.RevertClockMismatch)
                }

                if (result !is AgentHistoryResult.ContextHover) {
                    return@coroutineScope ContextAxisHoverOutcome.Failed(
                        ContextAxisFailureReason.InvalidResponse(ContextAxisRejectionReason.UnexpectedResultVariant),
                    )
                }
                if (result.head != expectedDirectory.head) {
                    return@coroutineScope ContextAxisHoverOutcome.Failed(
                        ContextAxisFailureReason.InvalidResponse(ContextAxisRejectionReason.ResponseHeadMismatch),
                    )
                }
                if (!isHoverResponseConsistent(result.found, validatedTarget, block)) {
                    return@coroutineScope ContextAxisHoverOutcome.Failed(
                        ContextAxisFailureReason.InvalidResponse(ContextAxisRejectionReason.InvalidItem),
                    )
                }
                ContextAxisHoverOutcome.Loaded(result.found)
            } finally {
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
        mutableState.value = ContextAxisPanelState.Idle
        notifyResetListeners(ContextAxisResetReason.PanelClosed)
    }

    /**
     * Called by [BuiltInSessionCore] when a confirmed head or window read observes [currentRevertClock].
     * Same-clock forward commits are a no-op (never triggers auto-fetch or clears an open panel).
     */
    fun onGenerationChanged(currentRevertClock: RevertClock) {
        val previousClock = lastObservedRevertClock.getAndUpdate { currentRevertClock }
        val clockChanged = previousClock != null && previousClock != currentRevertClock
        val hasStaleInMemory = inMemoryAccepted.value?.let { it.head.revertClock != currentRevertClock } == true
        val hasStaleAxisOp = activeAxisOp.value?.let { it.targetHead.revertClock != currentRevertClock } == true
        val hasStaleState = when (val current = mutableState.value) {
            ContextAxisPanelState.Idle,
            is ContextAxisPanelState.Cleared,
            -> false
            is ContextAxisPanelState.NoHistory -> current.revertClock != currentRevertClock
            is ContextAxisPanelState.Loading -> current.targetHead.revertClock != currentRevertClock
            is ContextAxisPanelState.Ready -> current.directory.head.revertClock != currentRevertClock
            is ContextAxisPanelState.TooManyItems -> current.head.revertClock != currentRevertClock
            is ContextAxisPanelState.Failed -> current.targetHead.revertClock != currentRevertClock
        }
        if (!clockChanged && !hasStaleInMemory && !hasStaleAxisOp && !hasStaleState) return

        cancelActiveAxisOperation()
        cancelActiveHoverOperation()
        inMemoryAccepted.value = null
        if (mutableState.value !is ContextAxisPanelState.Idle) {
            mutableState.value = ContextAxisPanelState.Cleared(ContextAxisResetReason.RevertClockChanged)
        }
        notifyResetListeners(ContextAxisResetReason.RevertClockChanged)
    }

    /**
     * Called by [BuiltInSessionCore] on binding closure, auth expiration, protocol upgrade
     * quiescence, target disappearance, or access revocation.
     */
    fun onBindingReset(reason: ContextAxisResetReason) {
        cancelActiveAxisOperation()
        cancelActiveHoverOperation()
        inMemoryAccepted.value = null
        mutableState.value = if (reason == ContextAxisResetReason.PanelClosed) {
            ContextAxisPanelState.Idle
        } else {
            ContextAxisPanelState.Cleared(reason)
        }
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
    ): ContextAxisLoadOutcome {
        val cache = contextAxisCache
        var epochToken: ClientCacheEpochToken? = null
        var persistentStructure: ContextAxisStructure? = null

        if (cache != null) {
            val lookup = cache.loadLatestCandidate(
                agentId = agentId,
                meterId = expectedMeterId,
            )
            currentCoroutineContext().ensureActive()
            if (!isAxisOperationCurrent(op)) return ContextAxisLoadOutcome.Superseded

            epochToken = lookup.epochToken
            val cached = lookup.candidate
            if (cached != null) {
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

        val plan = planContextAxisQuery(
            targetHead = targetHead,
            inMemoryBaseline = inMemorySameClock?.structure,
            persistentCandidate = persistentStructure,
            forceOnlineRevalidate = forceOnlineRevalidate,
            expectedMeterId = expectedMeterId,
        )
        return when (plan) {
            ContextAxisQueryPlan.InvalidTargetHead -> {
                if (isAxisOperationCurrent(op)) {
                    mutableState.value = ContextAxisPanelState.Failed(
                        targetHead = targetHead,
                        reason = ContextAxisFailureReason.InvalidTargetHead,
                        retainedDirectory = inMemorySameClock,
                    )
                }
                ContextAxisLoadOutcome.Failed(ContextAxisFailureReason.InvalidTargetHead)
            }
            is ContextAxisQueryPlan.ReuseInMemory -> {
                val reused = inMemorySameClock
                if (reused != null && isAxisOperationCurrent(op)) {
                    mutableState.value = ContextAxisPanelState.Ready(reused)
                    ContextAxisLoadOutcome.Loaded(reused, reusedInMemory = true)
                } else {
                    ContextAxisLoadOutcome.Superseded
                }
            }
            is ContextAxisQueryPlan.Fetch -> executePlannedFetch(
                op = op,
                plan = plan,
                epochToken = epochToken,
                retainedDirectory = inMemorySameClock,
            )
        }
    }

    private suspend fun executePlannedFetch(
        op: ActiveAxisOperation,
        plan: ContextAxisQueryPlan.Fetch,
        epochToken: ClientCacheEpochToken?,
        retainedDirectory: AcceptedContextAxisDirectory?,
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
            )
        }

        currentCoroutineContext().ensureActive()
        if (!isAxisOperationCurrent(op)) return ContextAxisLoadOutcome.Superseded

        val cache = contextAxisCache
        val baseline = plan.baseline
        val usedPersistentCandidate = baseline?.source == ContextAxisBaselineSource.PersistentCandidate
        val epochStillCurrent = cache != null && epochToken != null && cache.isEpochTokenCurrent(epochToken)

        // If a persistent candidate's cache epoch was revoked/cleared while Append was in flight,
        // never merge or display from the revoked candidate; perform at most one cold read only if
        // this binding itself remains authorized and still targets the same valid head.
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
    ): ContextAxisLoadOutcome {
        if (!isAxisOperationCurrent(op)) return ContextAxisLoadOutcome.Superseded

        return when (acceptance) {
            is ContextAxisAcceptance.Accepted -> {
                val directory = acceptance.directory
                if (inMemoryAccepted.value !== directory) {
                    cancelActiveHoverOperation()
                }
                inMemoryAccepted.value = directory
                mutableState.value = ContextAxisPanelState.Ready(directory)
                applyPostAcceptCacheEffect(acceptance.cacheEffect, epochToken)
                ContextAxisLoadOutcome.Loaded(directory, reusedInMemory = false)
            }
            is ContextAxisAcceptance.TooManyItems -> {
                applyRemovalCacheEffect(acceptance.cacheEffect, epochToken)
                cancelActiveHoverOperation()
                inMemoryAccepted.value = null
                mutableState.value = ContextAxisPanelState.TooManyItems(
                    head = acceptance.head,
                    meterId = acceptance.meterId,
                    savedPrefix = acceptance.savedPrefix,
                    limit = acceptance.limit,
                    exceededDuringMerge = acceptance.exceededDuringMerge,
                )
                ContextAxisLoadOutcome.TooManyItems(
                    head = acceptance.head,
                    meterId = acceptance.meterId,
                    savedPrefix = acceptance.savedPrefix,
                    limit = acceptance.limit,
                    exceededDuringMerge = acceptance.exceededDuringMerge,
                )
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
                    )
                }
                if (acceptance.reason == ContextAxisRejectionReason.RevertClockMismatch) {
                    val liveHead = currentObservedHeadOrNull()
                    if (liveHead != null) {
                        onGenerationChanged(liveHead.revertClock)
                    } else {
                        onBindingReset(ContextAxisResetReason.RevertClockChanged)
                    }
                    return ContextAxisLoadOutcome.Failed(ContextAxisFailureReason.RevertClockMismatch)
                }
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
                ContextAxisLoadOutcome.Failed(failureReason)
            }
        }
    }

    private suspend fun executeSingleAuthorizedColdRetry(
        op: ActiveAxisOperation,
        targetHead: TimelineHead,
        epochToken: ClientCacheEpochToken?,
        retainedDirectory: AcceptedContextAxisDirectory?,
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
            mutableState.value = ContextAxisPanelState.Failed(
                targetHead = targetHead,
                reason = ContextAxisFailureReason.InvalidTargetHead,
                retainedDirectory = retainedDirectory,
            )
            return ContextAxisLoadOutcome.Failed(ContextAxisFailureReason.InvalidTargetHead)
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
        )
    }

    private fun applyPostAcceptCacheEffect(
        effect: ContextAxisCacheEffect,
        epochToken: ClientCacheEpochToken?,
    ) {
        val cache = contextAxisCache ?: return
        when (effect) {
            ContextAxisCacheEffect.NoWrite -> Unit
            is ContextAxisCacheEffect.Persist -> {
                if (epochToken == null || !isAuthorizedAndActive() || !cache.isEpochTokenCurrent(epochToken)) {
                    return
                }
                val liveHead = currentObservedHeadOrNull() ?: return
                if (liveHead.revertClock != effect.structure.head.revertClock) return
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

    private fun handleAxisReadFailure(
        op: ActiveAxisOperation,
        targetHead: TimelineHead,
        retainedDirectory: AcceptedContextAxisDirectory?,
        failure: Throwable,
    ): ContextAxisLoadOutcome {
        if (activeAxisOp.value !== op) return ContextAxisLoadOutcome.Superseded
        val reason = failure.toContextAxisFailureReason()
        val resetReason = reason.toResetReasonOrNull()
        if (resetReason != null) {
            cancelActiveHoverOperation()
            inMemoryAccepted.value = null
            mutableState.value = ContextAxisPanelState.Failed(
                targetHead = targetHead,
                reason = reason,
                retainedDirectory = null,
            )
            notifyResetListeners(resetReason)
            return ContextAxisLoadOutcome.Failed(reason)
        }
        val safeRetained = retainedDirectory?.takeIf {
            isAuthorizedAndActive() &&
                currentObservedHeadOrNull()?.revertClock == it.head.revertClock
        }
        mutableState.value = ContextAxisPanelState.Failed(
            targetHead = targetHead,
            reason = reason,
            retainedDirectory = safeRetained,
        )
        return ContextAxisLoadOutcome.Failed(reason)
    }

    private fun handleHoverReadFailure(
        hoverOp: ActiveHoverOperation,
        failure: Throwable,
    ): ContextAxisHoverOutcome {
        if (activeHoverOp.value !== hoverOp) return ContextAxisHoverOutcome.Superseded
        val reason = failure.toContextAxisFailureReason()
        val resetReason = reason.toResetReasonOrNull()
        if (resetReason != null) {
            onBindingReset(resetReason)
        }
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

    private fun isAxisOperationCurrent(op: ActiveAxisOperation): Boolean {
        if (activeAxisOp.value !== op) return false
        if (!isAuthorizedAndActive()) return false
        val liveHead = currentObservedHeadOrNull() ?: return false
        return liveHead.revertClock == op.targetHead.revertClock
    }

    private fun currentObservedHeadOrNull(): TimelineHead? = try {
        projection.currentHead()
    } catch (_: Throwable) {
        null
    }

    private fun recordObservedRevertClock(clock: RevertClock) {
        lastObservedRevertClock.value = clock
    }

    private fun installActiveAxisOperation(next: ActiveAxisOperation) {
        val previous = activeAxisOp.getAndUpdate { next }
        previous?.job?.cancel()
    }

    private fun cancelActiveAxisOperation() {
        val previous = activeAxisOp.getAndUpdate { null }
        previous?.job?.cancel()
    }

    private fun installActiveHoverOperation(next: ActiveHoverOperation) {
        val previous = activeHoverOp.getAndUpdate { next }
        previous?.job?.cancel()
    }

    private fun cancelActiveHoverOperation() {
        val previous = activeHoverOp.getAndUpdate { null }
        previous?.job?.cancel()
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
        this is BusinessTransportUnavailable ||
        isRetryableRpcRead() ->
        ContextAxisFailureReason.Unavailable
    else -> ContextAxisFailureReason.UnexpectedError
}

internal fun Throwable.toContextAxisBindingResetReason(): ContextAxisResetReason =
    toContextAxisFailureReason().toResetReasonOrNull() ?: ContextAxisResetReason.BindingClosed
