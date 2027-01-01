package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.contract.ContextRunnerKind
import io.github.stream29.kodex.agentstorage.contract.ContextSavedPrefix
import io.github.stream29.kodex.agentstorage.contract.ContextTextBody
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.rpc.client.http.BusinessTransportUnavailable
import io.github.stream29.kodex.rpc.contract.http.AgentBusiness
import io.github.stream29.kodex.rpc.contract.http.ContextSourceItem
import io.github.stream29.kodex.rpc.contract.http.ContextSourceMetric
import io.github.stream29.kodex.rpc.contract.http.ContextSourcesCoverage
import io.github.stream29.kodex.rpc.contract.http.ContextSourcesIssue
import io.github.stream29.kodex.rpc.contract.http.ContextSourcesLimits
import io.github.stream29.kodex.rpc.contract.http.ContextSourcesQuery
import io.github.stream29.kodex.rpc.contract.http.ContextSourcesResult
import io.github.stream29.kodex.rpc.contract.http.ContextSourcesSnapshotId
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import io.github.stream29.kodex.utils.rpcexception.SessionNotFound
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.time.Duration
import kotlin.time.Instant
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Ephemeral in-memory A73 current-sources manifest accepted for one verified Agent binding.
 *
 * Never persisted to SQLite, local storage, or logs. Expiry uses the server-bounded non-renewing
 * TTL `min(expiresAt - readAt, 5min)` minus monotonic elapsed duration since request start so late
 * responses never renew TTL and wall-clock jumps cannot distort expiry (§3).
 */
internal data class ContextCurrentSourcesSnapshot(
    val agentId: AgentId,
    val manifest: ContextSourcesResult.Manifest,
    val requestStartedMark: TimeMark,
    val boundedServerTtl: Duration,
) {
    val snapshotId: ContextSourcesSnapshotId get() = manifest.snapshotId
    val observedHead: TimelineHead get() = manifest.observedHead
    val settingsPosition: HistoryPosition get() = manifest.settingsPosition
    val runner: ContextRunnerKind get() = manifest.runner
    val readAt: Instant get() = manifest.readAt
    val expiresAt: Instant get() = manifest.expiresAt
    val coverage: ContextSourcesCoverage get() = manifest.coverage
    val issues: List<ContextSourcesIssue> get() = manifest.issues
    val meterId: String get() = manifest.meterId
    val items: List<ContextSourceItem> get() = manifest.items

    fun remainingTtl(): Duration =
        (boundedServerTtl - requestStartedMark.elapsedNow().coerceAtLeast(Duration.ZERO))
            .coerceAtLeast(Duration.ZERO)

    fun isExpired(): Boolean = remainingTtl() <= Duration.ZERO

    init {
        require(manifest.coverage != ContextSourcesCoverage.Unavailable) {
            "Unavailable coverage manifests must fail directly without creating a live snapshot."
        }
        require(boundedServerTtl > Duration.ZERO) {
            "Snapshot boundedServerTtl must be positive: $boundedServerTtl."
        }
        require(boundedServerTtl <= ContextSourcesLimits.SnapshotTtl) {
            "Snapshot boundedServerTtl ($boundedServerTtl) exceeds limit ${ContextSourcesLimits.SnapshotTtl}."
        }
    }

    override fun toString(): String =
        "ContextCurrentSourcesSnapshot(agentId=$agentId, snapshotId=$snapshotId, " +
            "observedHead=$observedHead, settingsPosition=$settingsPosition, runner=$runner, " +
            "coverage=$coverage, itemCount=${items.size}, boundedServerTtl=$boundedServerTtl)"
}

/**
 * Single active hover block retained for one A73 manifest item.
 *
 * Only the current item's current block is ever held in memory; reading another item/block or
 * leaving/replacing/expiring clears the previous block immediately.
 */
internal data class ContextCurrentSourcesHoverBlock(
    val snapshotId: ContextSourcesSnapshotId,
    val index: Int,
    val requestedBlock: Int?,
    val body: ContextTextBody,
) {
    val resolvedBlock: Int
        get() = when (body) {
            is ContextTextBody.Content -> body.block
            is ContextTextBody.Restricted -> 0
        }

    val hasPrevious: Boolean
        get() = (body as? ContextTextBody.Content)?.hasPrevious == true

    val hasNext: Boolean
        get() = (body as? ContextTextBody.Content)?.hasNext == true

    init {
        require(index in 0 until ContextSourcesLimits.MaxItemsPerSnapshot) {
            "Context source hover index out of range: $index."
        }
        require(requestedBlock == null || requestedBlock >= 0) {
            "Context source requestedBlock must be nonnegative or null: $requestedBlock."
        }
        when (body) {
            is ContextTextBody.Content -> {
                if (requestedBlock == null) {
                    require(body.block == body.lastBlock) {
                        "Explicit null block must resolve to lastBlock=${body.lastBlock}, got ${body.block}."
                    }
                } else {
                    require(body.block == requestedBlock) {
                        "Requested block $requestedBlock does not match returned block ${body.block}."
                    }
                }
            }
            is ContextTextBody.Restricted -> {
                require(requestedBlock == null || requestedBlock == 0) {
                    "Restricted context source body accepts only block 0 or null, got $requestedBlock."
                }
            }
        }
    }

    override fun toString(): String =
        "ContextCurrentSourcesHoverBlock(snapshotId=$snapshotId, index=$index, " +
            "requestedBlock=$requestedBlock, body=$body)"
}

/** Closed failure categories for A73 scan and block reads (no raw exception strings for UI). */
internal enum class ContextCurrentSourcesFailure {
    Unauthenticated,
    UpgradeRequired,
    Forbidden,
    RevertClockMismatch,
    TargetNotFound,
    AgentNotInitialized,
    InvalidEnvironmentOrDirectory,
    Busy,
    Timeout,
    Unavailable,
    InvalidRequest,
    ResponseTooLarge,
    ProtocolMismatch,
    Unexpected,
}

/** Determines local `Retry` eligibility before flattening to UI status codes (§3). */
internal fun ContextCurrentSourcesFailure.isRetryableLocally(): Boolean = when (this) {
    ContextCurrentSourcesFailure.Busy,
    ContextCurrentSourcesFailure.Timeout,
    ContextCurrentSourcesFailure.Unavailable,
    -> true
    ContextCurrentSourcesFailure.Unauthenticated,
    ContextCurrentSourcesFailure.UpgradeRequired,
    ContextCurrentSourcesFailure.Forbidden,
    ContextCurrentSourcesFailure.RevertClockMismatch,
    ContextCurrentSourcesFailure.TargetNotFound,
    ContextCurrentSourcesFailure.AgentNotInitialized,
    ContextCurrentSourcesFailure.InvalidEnvironmentOrDirectory,
    ContextCurrentSourcesFailure.InvalidRequest,
    ContextCurrentSourcesFailure.ResponseTooLarge,
    ContextCurrentSourcesFailure.ProtocolMismatch,
    ContextCurrentSourcesFailure.Unexpected,
    -> false
}

/** Closed unavailability reasons returned directly by A73. */
internal enum class ContextCurrentSourcesUnavailableReason {
    SnapshotUnavailable,
    SourceUnavailable,
}

/**
 * Failure lock recorded after an A73 scan failure (§3).
 *
 * Prevents repeated automatic retries until either an explicit manual `Retry`, a true panel
 * reopen, a generation change, or a subsequent A68 directory confirming a strictly newer settings
 * position (or when unknown on first scan, a settings commit strictly after `initiatingHead`).
 */
internal sealed interface ContextCurrentSourcesFailureLock {
    val revertClock: RevertClock

    data class KnownSettingsPosition(
        override val revertClock: RevertClock,
        val settingsPosition: HistoryPosition,
    ) : ContextCurrentSourcesFailureLock

    data class InitiatingHeadBound(
        val initiatingHead: TimelineHead,
    ) : ContextCurrentSourcesFailureLock {
        override val revertClock: RevertClock get() = initiatingHead.revertClock
    }

    fun isUnlockedBy(directory: AcceptedContextAxisDirectory): Boolean {
        if (directory.head.revertClock != revertClock) return true
        return when (this) {
            is KnownSettingsPosition -> directory.savedPrefix.settingsPosition > settingsPosition
            is InitiatingHeadBound -> directory.savedPrefix.settingsPosition.commitIndex > initiatingHead.headIndex
        }
    }
}

/** Ephemeral scan lifecycle state of A73 current workspace sources. */
internal sealed interface ContextCurrentSourcesScanState {
    data object Idle : ContextCurrentSourcesScanState
    data object Scanning : ContextCurrentSourcesScanState
    data class Ready(val snapshot: ContextCurrentSourcesSnapshot) : ContextCurrentSourcesScanState
    data class Unavailable(
        val issues: List<ContextSourcesIssue> = emptyList(),
    ) : ContextCurrentSourcesScanState
    data object Expired : ContextCurrentSourcesScanState
    data class Failed(val failure: ContextCurrentSourcesFailure) : ContextCurrentSourcesScanState
}

/** Ephemeral single-block hover state for the active A73 manifest. */
internal sealed interface ContextCurrentSourcesHoverState {
    data object Idle : ContextCurrentSourcesHoverState
    data class Loading(
        val snapshotId: ContextSourcesSnapshotId,
        val index: Int,
        val requestedBlock: Int?,
    ) : ContextCurrentSourcesHoverState
    data class Loaded(val block: ContextCurrentSourcesHoverBlock) : ContextCurrentSourcesHoverState
    data class Unavailable(val reason: ContextCurrentSourcesUnavailableReason) : ContextCurrentSourcesHoverState
    data class Failed(val failure: ContextCurrentSourcesFailure) : ContextCurrentSourcesHoverState
}

/**
 * Atomic observable snapshot of A73 current-sources state.
 *
 * [prefixRevision] increments strictly when the active manifest is added, replaced, expired, or
 * revoked/cleared (never on hover block changes), signalling downstream prefix recomputation
 * without re-reading A68 history.
 */
internal data class ContextCurrentSourcesState(
    val scan: ContextCurrentSourcesScanState = ContextCurrentSourcesScanState.Idle,
    val hover: ContextCurrentSourcesHoverState = ContextCurrentSourcesHoverState.Idle,
    val prefixRevision: Long = 0L,
) {
    val activeSnapshot: ContextCurrentSourcesSnapshot?
        get() = (scan as? ContextCurrentSourcesScanState.Ready)?.snapshot

    val currentBlock: ContextCurrentSourcesHoverBlock?
        get() = (hover as? ContextCurrentSourcesHoverState.Loaded)?.block
}

/** Direct outcome returned by [ContextCurrentSourcesCoordinator.scanCurrent]. */
internal sealed interface ContextCurrentSourcesScanOutcome {
    data class Ready(val snapshot: ContextCurrentSourcesSnapshot) : ContextCurrentSourcesScanOutcome
    data class SourceUnavailable(
        val issues: List<ContextSourcesIssue> = emptyList(),
    ) : ContextCurrentSourcesScanOutcome
    data object Expired : ContextCurrentSourcesScanOutcome
    data class Failed(val failure: ContextCurrentSourcesFailure) : ContextCurrentSourcesScanOutcome
    data object Superseded : ContextCurrentSourcesScanOutcome
}

/** Direct outcome returned by [ContextCurrentSourcesCoordinator.readItem]. */
internal sealed interface ContextCurrentSourcesReadOutcome {
    data class Loaded(val block: ContextCurrentSourcesHoverBlock) : ContextCurrentSourcesReadOutcome
    data class Unavailable(val reason: ContextCurrentSourcesUnavailableReason) : ContextCurrentSourcesReadOutcome
    data class Failed(val failure: ContextCurrentSourcesFailure) : ContextCurrentSourcesReadOutcome
    data object NoActiveSnapshot : ContextCurrentSourcesReadOutcome
    data object Superseded : ContextCurrentSourcesReadOutcome
}

/** Target A68 axis context against which A73 prefix-merge compatibility is verified. */
internal data class ContextCurrentSourcesMergeTarget(
    val agentId: AgentId,
    val revertClock: RevertClock,
    val savedPrefix: ContextSavedPrefix,
    val meterId: String = ContextSourcesLimits.MeterId,
)

/** Closed reason explaining why a held A73 snapshot cannot be merged into a given axis target. */
internal enum class ContextCurrentSourcesMismatchReason {
    AgentMismatch,
    RevertClockMismatch,
    SettingsPositionMismatch,
    RunnerMismatch,
    MeterIdMismatch,
    SnapshotExpired,
    CoverageUnavailable,
}

/** Result of evaluating whether a held A73 snapshot may merge into an accepted A68 prefix. */
internal sealed interface ContextCurrentSourcesMergeResult {
    data class Eligible(val snapshot: ContextCurrentSourcesSnapshot) : ContextCurrentSourcesMergeResult
    data class Incompatible(val reason: ContextCurrentSourcesMismatchReason) : ContextCurrentSourcesMergeResult
    data object Absent : ContextCurrentSourcesMergeResult
}

/**
 * Pure prefix-merge compatibility gate for A73 current sources.
 *
 * Requires identical Agent, revert clock, saved settings position, runner kind, meter ID,
 * unexpired monotonic TTL, and non-`Unavailable` coverage (`Complete` empty sets and `Partial`
 * scans remain eligible; `observedHead.headIndex` is intentionally independent of the inspection
 * head so same-generation appends reuse the snapshot).
 */
internal fun evaluateContextCurrentSourcesMerge(
    snapshot: ContextCurrentSourcesSnapshot?,
    target: ContextCurrentSourcesMergeTarget,
    expectedMeterId: String = ContextSourcesLimits.MeterId,
): ContextCurrentSourcesMergeResult {
    if (snapshot == null) return ContextCurrentSourcesMergeResult.Absent
    if (snapshot.isExpired()) {
        return ContextCurrentSourcesMergeResult.Incompatible(ContextCurrentSourcesMismatchReason.SnapshotExpired)
    }
    if (snapshot.agentId != target.agentId) {
        return ContextCurrentSourcesMergeResult.Incompatible(ContextCurrentSourcesMismatchReason.AgentMismatch)
    }
    if (snapshot.observedHead.revertClock != target.revertClock) {
        return ContextCurrentSourcesMergeResult.Incompatible(ContextCurrentSourcesMismatchReason.RevertClockMismatch)
    }
    if (snapshot.settingsPosition != target.savedPrefix.settingsPosition) {
        return ContextCurrentSourcesMergeResult.Incompatible(ContextCurrentSourcesMismatchReason.SettingsPositionMismatch)
    }
    if (snapshot.runner != target.savedPrefix.runner) {
        return ContextCurrentSourcesMergeResult.Incompatible(ContextCurrentSourcesMismatchReason.RunnerMismatch)
    }
    if (snapshot.meterId != target.meterId || snapshot.meterId != expectedMeterId) {
        return ContextCurrentSourcesMergeResult.Incompatible(ContextCurrentSourcesMismatchReason.MeterIdMismatch)
    }
    if (snapshot.coverage == ContextSourcesCoverage.Unavailable) {
        return ContextCurrentSourcesMergeResult.Incompatible(ContextCurrentSourcesMismatchReason.CoverageUnavailable)
    }
    return ContextCurrentSourcesMergeResult.Eligible(snapshot)
}

/** Convenience merge-eligibility check directly against an accepted A68 axis directory. */
internal fun evaluateContextCurrentSourcesMerge(
    snapshot: ContextCurrentSourcesSnapshot?,
    agentId: AgentId,
    directory: AcceptedContextAxisDirectory,
    expectedMeterId: String = ContextSourcesLimits.MeterId,
): ContextCurrentSourcesMergeResult = evaluateContextCurrentSourcesMerge(
    snapshot = snapshot,
    target = ContextCurrentSourcesMergeTarget(
        agentId = agentId,
        revertClock = directory.head.revertClock,
        savedPrefix = directory.savedPrefix,
        meterId = directory.meterId,
    ),
    expectedMeterId = expectedMeterId,
)

/**
 * Per-binding coordinator for A73 personal on-demand workspace context sources and progressive
 * single-block item reads.
 *
 * Uses the already-authenticated [AgentBusiness] from the active session binding without creating
 * a second HTTP session, never persists to client SQLite, enforces monotonic non-renewing TTL,
 * fails directly without a timer on `Unavailable` coverage, locks scan failures by known settings
 * position or initiating head, latches standalone A73 `Forbidden` for the binding lifetime without
 * affecting A68 history, and pauses normal settlement while detail reading is active.
 */
internal class ContextCurrentSourcesCoordinator(
    val agentId: AgentId,
    private val scope: CoroutineScope,
    private val runtime: AgentBusiness,
    private val currentHead: () -> TimelineHead,
    private val isBindingActive: () -> Boolean,
    private val isAuthorized: () -> Boolean,
    private val isUpgradeQuiesced: () -> Boolean = { false },
    private val settlementGate: ContextInspectionSettlementGate = ContextInspectionSettlementGate(),
    private val onAuthExpired: (Throwable) -> Unit = {},
    private val onUpgradeRequired: (Throwable) -> Unit = {},
    private val onTargetUnavailable: (Throwable) -> Unit = {},
    private val onRevertClockMismatch: (RevertClock) -> Unit = {},
    private val expectedMeterId: String = ContextSourcesLimits.MeterId,
    private val timeSource: TimeSource = TimeSource.Monotonic,
) {
    private data class InternalState(
        val closed: Boolean = false,
        val sourcesAccessDenied: Boolean = false,
        val terminalHardFailure: ContextCurrentSourcesFailure? = null,
        val rejectedRevertClock: RevertClock? = null,
        val failureLock: ContextCurrentSourcesFailureLock? = null,
        val lifecycleEpoch: Long = 0L,
        val stateRevertClock: RevertClock? = null,
        val activeScanToken: Long = 0L,
        val activeScanJob: Deferred<ContextCurrentSourcesScanOutcome>? = null,
        val activeReadToken: Long = 0L,
        val activeReadJob: Job? = null,
        val expiryJob: Job? = null,
        val publicState: ContextCurrentSourcesState = ContextCurrentSourcesState(),
    )

    private sealed interface ScanStart {
        data class Started(val deferred: Deferred<ContextCurrentSourcesScanOutcome>) : ScanStart
        data class Immediate(val outcome: ContextCurrentSourcesScanOutcome) : ScanStart
    }

    private val internal = MutableStateFlow(InternalState())

    /** Observable state for the binding/axis coordinator and Context Inspection ViewModel. */
    val state: StateFlow<ContextCurrentSourcesState> = internal.projectState { it.publicState }

    val isAccessDenied: Boolean
        get() = internal.value.sourcesAccessDenied

    val failureLock: ContextCurrentSourcesFailureLock?
        get() = internal.value.failureLock

    fun isScanInFlight(): Boolean = internal.value.activeScanJob != null

    init {
        scope.coroutineContext[Job]?.invokeOnCompletion {
            close()
        }
    }

    /**
     * Initiates at most one in-flight A73 `scan_current` request for the current generation.
     * Never cancels an already in-flight same-generation scan (§2/§3).
     */
    suspend fun scanCurrent(
        initiatingHead: TimelineHead? = null,
        knownSettingsPosition: HistoryPosition? = null,
        bypassPauseGate: Boolean = false,
        clearFailureLock: Boolean = false,
    ): ContextCurrentSourcesScanOutcome {
        val deferred = when (
            val started = startScan(
                initiatingHead = initiatingHead,
                knownSettingsPosition = knownSettingsPosition,
                bypassPauseGate = bypassPauseGate,
                clearFailureLock = clearFailureLock,
            )
        ) {
            is ScanStart.Started -> started.deferred
            is ScanStart.Immediate -> return started.outcome
        }
        return try {
            deferred.await()
        } catch (cancelled: CancellationException) {
            if (!currentCoroutineContext().isActive) {
                deferred.cancel(cancelled)
                clearCancelledScanIfSelf(deferred)
                throw cancelled
            }
            ContextCurrentSourcesScanOutcome.Superseded
        }
    }

    /**
     * Hover-triggered single-block read returning the direct settled outcome.
     * Replaces any previously retained hover block; never converts into a scan.
     */
    suspend fun readItem(index: Int, block: Int?): ContextCurrentSourcesReadOutcome {
        val immediate = tryResolveReadLocally(index, block)
        if (immediate != null) return immediate
        val deferred = startReadDeferred(index, block) ?: return ContextCurrentSourcesReadOutcome.Superseded
        return try {
            deferred.await()
        } catch (cancelled: CancellationException) {
            if (!currentCoroutineContext().isActive) {
                deferred.cancel(cancelled)
                clearCancelledReadIfSelf(deferred)
                throw cancelled
            }
            ContextCurrentSourcesReadOutcome.Superseded
        }
    }

    /**
     * Clears only the active hover block and cancels any in-flight item read (pointer exit, scroll,
     * zoom, relayout, occlusion). Does not clear the manifest or increment `prefixRevision`.
     */
    fun clearHoverBlock() {
        var jobToCancel: Job? = null
        internal.update { current ->
            jobToCancel = current.activeReadJob
            if (current.activeReadJob == null && current.publicState.hover == ContextCurrentSourcesHoverState.Idle) {
                return@update current
            }
            current.copy(
                activeReadToken = current.activeReadToken + 1L,
                activeReadJob = null,
                publicState = current.publicState.copy(hover = ContextCurrentSourcesHoverState.Idle),
            )
        }
        jobToCancel?.cancel()
    }

    /**
     * Revokes a held snapshot whose `settingsPosition` is strictly older than the latest accepted
     * A68 directory (§3). Does not mark `Expired`, allowing one follow-up scan if followable.
     */
    fun revokeStaleSnapshotForNewerSettings(expectedSnapshotId: ContextSourcesSnapshotId): Boolean {
        var jobsToCancel: List<Job> = emptyList()
        var revoked = false
        internal.update { current ->
            if (current.closed || current.publicState.activeSnapshot?.snapshotId != expectedSnapshotId) {
                jobsToCancel = emptyList()
                revoked = false
                return@update current
            }
            revoked = true
            jobsToCancel = listOfNotNull(current.activeReadJob, current.expiryJob)
            val nextScan = if (current.sourcesAccessDenied) {
                ContextCurrentSourcesScanState.Failed(ContextCurrentSourcesFailure.Forbidden)
            } else {
                ContextCurrentSourcesScanState.Idle
            }
            current.copy(
                failureLock = null,
                activeReadToken = current.activeReadToken + 1L,
                activeReadJob = null,
                expiryJob = null,
                publicState = ContextCurrentSourcesState(
                    scan = nextScan,
                    hover = ContextCurrentSourcesHoverState.Idle,
                    prefixRevision = current.publicState.prefixRevision + 1L,
                ),
            )
        }
        jobsToCancel.forEach { it.cancel() }
        return revoked
    }

    /**
     * Releases current sources and hover block without re-reading A68 history.
     * Preserves binding-scoped `sourcesAccessDenied`, `terminalHardFailure`, and `rejectedRevertClock`.
     */
    fun releaseSources() {
        clearPanelOrTransient(
            nextScan = null,
            nextHover = ContextCurrentSourcesHoverState.Idle,
            markClosed = false,
            clearFailureLock = true,
        )
    }

    /**
     * Releases ephemeral sources, hover, timers, and failure lock when the panel closes.
     * Preserves binding-scoped `sourcesAccessDenied`, `terminalHardFailure`, and `rejectedRevertClock` (§1).
     */
    fun onPanelClosed() {
        clearPanelOrTransient(
            nextScan = null,
            nextHover = ContextCurrentSourcesHoverState.Idle,
            markClosed = false,
            clearFailureLock = true,
        )
    }

    /**
     * Clears old-generation sources, hover, timers, and failure lock when confirmed revert clock changes.
     * Preserves binding-scoped `sourcesAccessDenied` (§1).
     */
    fun onGenerationChanged(currentRevertClock: RevertClock) {
        var jobsToCancel: List<Job> = emptyList()
        internal.update { current ->
            val snapshotClock = current.publicState.activeSnapshot?.observedHead?.revertClock
            val recordedClock = snapshotClock ?: current.stateRevertClock ?: current.failureLock?.revertClock
            if (recordedClock == null || recordedClock == currentRevertClock) {
                jobsToCancel = emptyList()
                return@update current
            }
            jobsToCancel = listOfNotNull(current.activeScanJob, current.activeReadJob, current.expiryJob)
            val nextRevision = if (current.publicState.activeSnapshot != null) {
                current.publicState.prefixRevision + 1L
            } else {
                current.publicState.prefixRevision
            }
            val nextScan = when {
                current.terminalHardFailure != null ->
                    ContextCurrentSourcesScanState.Failed(current.terminalHardFailure)
                current.sourcesAccessDenied ->
                    ContextCurrentSourcesScanState.Failed(ContextCurrentSourcesFailure.Forbidden)
                else -> ContextCurrentSourcesScanState.Idle
            }
            current.copy(
                lifecycleEpoch = current.lifecycleEpoch + 1L,
                stateRevertClock = null,
                failureLock = null,
                activeScanToken = current.activeScanToken + 1L,
                activeScanJob = null,
                activeReadToken = current.activeReadToken + 1L,
                activeReadJob = null,
                expiryJob = null,
                publicState = ContextCurrentSourcesState(
                    scan = nextScan,
                    hover = ContextCurrentSourcesHoverState.Idle,
                    prefixRevision = nextRevision,
                ),
            )
        }
        jobsToCancel.forEach { it.cancel() }
    }

    /**
     * Records an explicit `REVERT_CLOCK_MISMATCH` for [rejectedClock] across panel open/close cycles.
     * Late errors from an older generation strictly behind the currently observed generation never
     * clear the newer generation (§1). Returns `true` iff live state was cleared.
     */
    fun onGenerationRejected(rejectedClock: RevertClock): Boolean {
        val observed = currentHeadOrNull()?.revertClock
        var cleared = false
        var jobsToCancel: List<Job> = emptyList()
        internal.update { current ->
            val nextRejected =
                if (current.rejectedRevertClock == null || rejectedClock.value > current.rejectedRevertClock.value) {
                    rejectedClock
                } else {
                    current.rejectedRevertClock
                }
            if (observed != null && observed.value > rejectedClock.value) {
                cleared = false
                jobsToCancel = emptyList()
                return@update current.copy(rejectedRevertClock = nextRejected)
            }
            cleared = true
            jobsToCancel = listOfNotNull(current.activeScanJob, current.activeReadJob, current.expiryJob)
            val nextRevision = if (current.publicState.activeSnapshot != null) {
                current.publicState.prefixRevision + 1L
            } else {
                current.publicState.prefixRevision
            }
            val nextScan = when {
                current.terminalHardFailure != null ->
                    ContextCurrentSourcesScanState.Failed(current.terminalHardFailure)
                current.sourcesAccessDenied ->
                    ContextCurrentSourcesScanState.Failed(ContextCurrentSourcesFailure.Forbidden)
                else -> ContextCurrentSourcesScanState.Idle
            }
            current.copy(
                rejectedRevertClock = nextRejected,
                lifecycleEpoch = current.lifecycleEpoch + 1L,
                stateRevertClock = null,
                failureLock = null,
                activeScanToken = current.activeScanToken + 1L,
                activeScanJob = null,
                activeReadToken = current.activeReadToken + 1L,
                activeReadJob = null,
                expiryJob = null,
                publicState = ContextCurrentSourcesState(
                    scan = nextScan,
                    hover = ContextCurrentSourcesHoverState.Idle,
                    prefixRevision = nextRevision,
                ),
            )
        }
        jobsToCancel.forEach { it.cancel() }
        return cleared
    }

    /**
     * Binding-terminal hard reset converged from [BuiltInSessionCore] (auth loss, upgrade, target
     * disappearance, or History-level access revocation). Clears sources and latches until a new binding.
     */
    fun onHardReset(failure: ContextCurrentSourcesFailure) {
        var jobsToCancel: List<Job> = emptyList()
        internal.update { current ->
            jobsToCancel = listOfNotNull(current.activeScanJob, current.activeReadJob, current.expiryJob)
            val nextRevision = if (current.publicState.activeSnapshot != null) {
                current.publicState.prefixRevision + 1L
            } else {
                current.publicState.prefixRevision
            }
            current.copy(
                terminalHardFailure = current.terminalHardFailure ?: failure,
                sourcesAccessDenied = current.sourcesAccessDenied || failure == ContextCurrentSourcesFailure.Forbidden,
                failureLock = null,
                lifecycleEpoch = current.lifecycleEpoch + 1L,
                stateRevertClock = null,
                activeScanToken = current.activeScanToken + 1L,
                activeScanJob = null,
                activeReadToken = current.activeReadToken + 1L,
                activeReadJob = null,
                expiryJob = null,
                publicState = ContextCurrentSourcesState(
                    scan = if (current.closed) ContextCurrentSourcesScanState.Idle
                    else ContextCurrentSourcesScanState.Failed(failure),
                    hover = ContextCurrentSourcesHoverState.Idle,
                    prefixRevision = nextRevision,
                ),
            )
        }
        jobsToCancel.forEach { it.cancel() }
    }

    /** Clears current sources and hover block upon authentication loss or permission revocation. */
    fun onAuthorizationLost(failure: ContextCurrentSourcesFailure = ContextCurrentSourcesFailure.Unauthenticated) {
        onHardReset(failure)
    }

    /** Clears current sources and hover block when the backend requires a client upgrade (426). */
    fun onUpgradeRequired() {
        onHardReset(ContextCurrentSourcesFailure.UpgradeRequired)
    }

    /**
     * Permanently closes this coordinator on binding teardown or Agent switch, cancelling all
     * in-flight A73 requests and releasing all ephemeral state.
     */
    fun close() {
        clearPanelOrTransient(
            nextScan = ContextCurrentSourcesScanState.Idle,
            nextHover = ContextCurrentSourcesHoverState.Idle,
            markClosed = true,
            clearFailureLock = true,
        )
    }

    /**
     * Synchronously expires and clears the held manifest if its non-renewing monotonic TTL has
     * elapsed. Never renews TTL or triggers an immediate rescan (§3).
     */
    fun expireIfNeeded(): Boolean {
        var jobsToCancel: List<Job> = emptyList()
        var expiredNow = false
        internal.update { current ->
            val snapshot = current.publicState.activeSnapshot
            if (snapshot == null || !snapshot.isExpired()) {
                jobsToCancel = emptyList()
                expiredNow = false
                return@update current
            }
            expiredNow = true
            jobsToCancel = listOfNotNull(current.activeReadJob, current.expiryJob)
            val nextHover = if (current.publicState.hover != ContextCurrentSourcesHoverState.Idle) {
                ContextCurrentSourcesHoverState.Unavailable(ContextCurrentSourcesUnavailableReason.SnapshotUnavailable)
            } else {
                ContextCurrentSourcesHoverState.Idle
            }
            current.copy(
                failureLock = null,
                activeReadToken = current.activeReadToken + 1L,
                activeReadJob = null,
                expiryJob = null,
                publicState = ContextCurrentSourcesState(
                    scan = ContextCurrentSourcesScanState.Expired,
                    hover = nextHover,
                    prefixRevision = current.publicState.prefixRevision + 1L,
                ),
            )
        }
        jobsToCancel.forEach { it.cancel() }
        return expiredNow
    }

    /** Evaluates prefix-merge eligibility against [target] after checking synchronous TTL expiry. */
    fun evaluateMerge(target: ContextCurrentSourcesMergeTarget): ContextCurrentSourcesMergeResult {
        expireIfNeeded()
        return evaluateContextCurrentSourcesMerge(
            snapshot = internal.value.publicState.activeSnapshot,
            target = target,
            expectedMeterId = expectedMeterId,
        )
    }

    /** Evaluates prefix-merge eligibility directly against an accepted A68 axis directory. */
    fun evaluateMerge(directory: AcceptedContextAxisDirectory): ContextCurrentSourcesMergeResult {
        expireIfNeeded()
        return evaluateContextCurrentSourcesMerge(
            snapshot = internal.value.publicState.activeSnapshot,
            agentId = agentId,
            directory = directory,
            expectedMeterId = expectedMeterId,
        )
    }

    private fun startScan(
        initiatingHead: TimelineHead?,
        knownSettingsPosition: HistoryPosition?,
        bypassPauseGate: Boolean,
        clearFailureLock: Boolean,
    ): ScanStart {
        val currentBefore = internal.value
        if (currentBefore.closed || !isBindingActive()) {
            if (!isBindingActive()) close()
            return ScanStart.Immediate(ContextCurrentSourcesScanOutcome.Superseded)
        }
        currentBefore.terminalHardFailure?.let { hard ->
            return ScanStart.Immediate(ContextCurrentSourcesScanOutcome.Failed(hard))
        }
        if (currentBefore.sourcesAccessDenied) {
            return ScanStart.Immediate(
                ContextCurrentSourcesScanOutcome.Failed(ContextCurrentSourcesFailure.Forbidden),
            )
        }
        if (isUpgradeQuiesced()) {
            onUpgradeRequired()
            return ScanStart.Immediate(
                ContextCurrentSourcesScanOutcome.Failed(ContextCurrentSourcesFailure.UpgradeRequired),
            )
        }
        if (!isAuthorized()) {
            onAuthorizationLost(ContextCurrentSourcesFailure.Unauthenticated)
            return ScanStart.Immediate(
                ContextCurrentSourcesScanOutcome.Failed(ContextCurrentSourcesFailure.Unauthenticated),
            )
        }
        val head = currentHeadOrNull()
        if (head == null || head.headIndex <= 0L) {
            return ScanStart.Immediate(
                ContextCurrentSourcesScanOutcome.Failed(ContextCurrentSourcesFailure.AgentNotInitialized),
            )
        }
        val rejectedClock = currentBefore.rejectedRevertClock
        if (rejectedClock != null && head.revertClock.value <= rejectedClock.value) {
            return ScanStart.Immediate(
                ContextCurrentSourcesScanOutcome.Failed(ContextCurrentSourcesFailure.RevertClockMismatch),
            )
        }

        val effectiveInitiatingHead =
            initiatingHead?.takeIf { it.revertClock == head.revertClock && it.headIndex > 0L } ?: head
        val requestedRevertClock = head.revertClock

        var assignedEpoch = 0L
        var assignedToken = 0L
        lateinit var deferred: Deferred<ContextCurrentSourcesScanOutcome>
        deferred = scope.async(start = CoroutineStart.LAZY) {
            runScan(
                expectedEpoch = assignedEpoch,
                scanToken = assignedToken,
                initiatingHead = effectiveInitiatingHead,
                knownSettingsPosition = knownSettingsPosition,
                bypassPauseGate = bypassPauseGate,
                selfJob = deferred,
            )
        }

        var existingInFlight: Deferred<ContextCurrentSourcesScanOutcome>? = null
        var accepted = false
        internal.update { current ->
            if (current.closed ||
                current.terminalHardFailure != null ||
                current.sourcesAccessDenied ||
                !isBindingActive() ||
                isUpgradeQuiesced() ||
                !isAuthorized()
            ) {
                accepted = false
                existingInFlight = null
                return@update current
            }
            if (current.rejectedRevertClock != null && requestedRevertClock.value <= current.rejectedRevertClock.value) {
                accepted = false
                existingInFlight = null
                return@update current
            }
            // At most one in-flight scan per generation: never cancel and restart an active scan (§2/§3).
            val liveScan = current.activeScanJob
            if (liveScan != null && current.stateRevertClock == requestedRevertClock) {
                accepted = false
                existingInFlight = liveScan
                return@update current
            }
            accepted = true
            existingInFlight = null
            val nextScanToken = current.activeScanToken + 1L
            assignedEpoch = current.lifecycleEpoch
            assignedToken = nextScanToken
            val nextScanState = if (current.publicState.activeSnapshot == null) {
                ContextCurrentSourcesScanState.Scanning
            } else {
                current.publicState.scan
            }
            current.copy(
                stateRevertClock = requestedRevertClock,
                failureLock = if (clearFailureLock) null else current.failureLock,
                activeScanToken = nextScanToken,
                activeScanJob = deferred,
                publicState = current.publicState.copy(scan = nextScanState),
            )
        }

        val joined = existingInFlight
        if (joined != null) {
            deferred.cancel()
            return ScanStart.Started(joined)
        }
        if (!accepted) {
            deferred.cancel()
            return ScanStart.Immediate(ContextCurrentSourcesScanOutcome.Superseded)
        }
        deferred.start()
        return ScanStart.Started(deferred)
    }

    private suspend fun runScan(
        expectedEpoch: Long,
        scanToken: Long,
        initiatingHead: TimelineHead,
        knownSettingsPosition: HistoryPosition?,
        bypassPauseGate: Boolean,
        selfJob: Job,
    ): ContextCurrentSourcesScanOutcome {
        val expectedRevertClock = initiatingHead.revertClock
        val requestStartedMark = timeSource.markNow()
        val result = try {
            currentCoroutineContext().ensureActive()
            validateScanStillEligible(expectedEpoch, scanToken, expectedRevertClock)?.let { return it }
            runtime.contextSources(agentId, ContextSourcesQuery.ScanCurrent(expectedRevertClock))
        } catch (cancelled: CancellationException) {
            clearCancelledScanIfSelf(selfJob)
            throw cancelled
        } catch (failure: Throwable) {
            return handleScanFailure(
                expectedEpoch = expectedEpoch,
                scanToken = scanToken,
                initiatingHead = initiatingHead,
                knownSettingsPosition = knownSettingsPosition,
                bypassPauseGate = bypassPauseGate,
                selfJob = selfJob,
                failure = failure,
            )
        }

        try {
            currentCoroutineContext().ensureActive()
        } catch (cancelled: CancellationException) {
            clearCancelledScanIfSelf(selfJob)
            throw cancelled
        }
        validateScanStillEligible(expectedEpoch, scanToken, expectedRevertClock)?.let { return it }

        return try {
            when (result) {
                is ContextSourcesResult.Manifest -> acceptScanManifest(
                    expectedEpoch = expectedEpoch,
                    scanToken = scanToken,
                    initiatingHead = initiatingHead,
                    requestStartedMark = requestStartedMark,
                    manifest = result,
                    bypassPauseGate = bypassPauseGate,
                    selfJob = selfJob,
                )
                ContextSourcesResult.SourceUnavailable -> {
                    val lock = knownSettingsPosition?.let {
                        ContextCurrentSourcesFailureLock.KnownSettingsPosition(expectedRevertClock, it)
                    } ?: ContextCurrentSourcesFailureLock.InitiatingHeadBound(initiatingHead)
                    val committed = awaitAndCommitScanTerminalState(
                        expectedEpoch = expectedEpoch,
                        scanToken = scanToken,
                        expectedRevertClock = expectedRevertClock,
                        bypassPauseGate = bypassPauseGate,
                        selfJob = selfJob,
                        nextScan = ContextCurrentSourcesScanState.Unavailable(),
                        nextFailureLock = lock,
                    )
                    if (committed) ContextCurrentSourcesScanOutcome.SourceUnavailable()
                    else ContextCurrentSourcesScanOutcome.Superseded
                }
                ContextSourcesResult.SnapshotUnavailable,
                is ContextSourcesResult.Item,
                -> {
                    val lock = knownSettingsPosition?.let {
                        ContextCurrentSourcesFailureLock.KnownSettingsPosition(expectedRevertClock, it)
                    } ?: ContextCurrentSourcesFailureLock.InitiatingHeadBound(initiatingHead)
                    val committed = awaitAndCommitScanTerminalState(
                        expectedEpoch = expectedEpoch,
                        scanToken = scanToken,
                        expectedRevertClock = expectedRevertClock,
                        bypassPauseGate = bypassPauseGate,
                        selfJob = selfJob,
                        nextScan = ContextCurrentSourcesScanState.Failed(ContextCurrentSourcesFailure.ProtocolMismatch),
                        nextFailureLock = lock,
                    )
                    if (committed) ContextCurrentSourcesScanOutcome.Failed(ContextCurrentSourcesFailure.ProtocolMismatch)
                    else ContextCurrentSourcesScanOutcome.Superseded
                }
            }
        } catch (cancelled: CancellationException) {
            clearCancelledScanIfSelf(selfJob)
            throw cancelled
        }
    }

    private fun validateScanStillEligible(
        expectedEpoch: Long,
        scanToken: Long,
        expectedRevertClock: RevertClock,
    ): ContextCurrentSourcesScanOutcome? {
        val current = internal.value
        if (current.closed || !isBindingActive() ||
            current.lifecycleEpoch != expectedEpoch || current.activeScanToken != scanToken
        ) {
            return ContextCurrentSourcesScanOutcome.Superseded
        }
        current.terminalHardFailure?.let { hard ->
            return ContextCurrentSourcesScanOutcome.Failed(hard)
        }
        if (current.sourcesAccessDenied) {
            return ContextCurrentSourcesScanOutcome.Failed(ContextCurrentSourcesFailure.Forbidden)
        }
        if (isUpgradeQuiesced()) {
            onUpgradeRequired()
            return ContextCurrentSourcesScanOutcome.Failed(ContextCurrentSourcesFailure.UpgradeRequired)
        }
        if (!isAuthorized()) {
            onAuthorizationLost(ContextCurrentSourcesFailure.Unauthenticated)
            return ContextCurrentSourcesScanOutcome.Failed(ContextCurrentSourcesFailure.Unauthenticated)
        }
        val rejected = current.rejectedRevertClock
        if (rejected != null && expectedRevertClock.value <= rejected.value) {
            return ContextCurrentSourcesScanOutcome.Failed(ContextCurrentSourcesFailure.RevertClockMismatch)
        }
        val latestClock = currentHeadOrNull()?.revertClock
        if (latestClock == null || latestClock != expectedRevertClock) {
            if (latestClock != null) onGenerationChanged(latestClock)
            return ContextCurrentSourcesScanOutcome.Failed(ContextCurrentSourcesFailure.RevertClockMismatch)
        }
        return null
    }

    private suspend fun acceptScanManifest(
        expectedEpoch: Long,
        scanToken: Long,
        initiatingHead: TimelineHead,
        requestStartedMark: TimeMark,
        manifest: ContextSourcesResult.Manifest,
        bypassPauseGate: Boolean,
        selfJob: Job,
    ): ContextCurrentSourcesScanOutcome {
        val expectedRevertClock = initiatingHead.revertClock
        if (manifest.observedHead.revertClock != expectedRevertClock) {
            // Hard generation mismatch never waits on reading pause.
            onGenerationRejected(expectedRevertClock)
            onRevertClockMismatch(expectedRevertClock)
            return ContextCurrentSourcesScanOutcome.Failed(ContextCurrentSourcesFailure.RevertClockMismatch)
        }
        val manifestLock = ContextCurrentSourcesFailureLock.KnownSettingsPosition(
            revertClock = manifest.observedHead.revertClock,
            settingsPosition = manifest.settingsPosition,
        )
        if (manifest.meterId != expectedMeterId) {
            val committed = awaitAndCommitScanTerminalState(
                expectedEpoch = expectedEpoch,
                scanToken = scanToken,
                expectedRevertClock = expectedRevertClock,
                bypassPauseGate = bypassPauseGate,
                selfJob = selfJob,
                nextScan = ContextCurrentSourcesScanState.Failed(ContextCurrentSourcesFailure.ProtocolMismatch),
                nextFailureLock = manifestLock,
            )
            return if (committed) ContextCurrentSourcesScanOutcome.Failed(ContextCurrentSourcesFailure.ProtocolMismatch)
            else ContextCurrentSourcesScanOutcome.Superseded
        }

        // Coverage Unavailable fails directly with NO expiry timer and locks the manifest's settingsPosition (§3).
        if (manifest.coverage == ContextSourcesCoverage.Unavailable) {
            val committed = awaitAndCommitScanTerminalState(
                expectedEpoch = expectedEpoch,
                scanToken = scanToken,
                expectedRevertClock = expectedRevertClock,
                bypassPauseGate = bypassPauseGate,
                selfJob = selfJob,
                nextScan = ContextCurrentSourcesScanState.Unavailable(manifest.issues),
                nextFailureLock = manifestLock,
            )
            return if (committed) ContextCurrentSourcesScanOutcome.SourceUnavailable(manifest.issues)
            else ContextCurrentSourcesScanOutcome.Superseded
        }

        val serverTtl = (manifest.expiresAt - manifest.readAt).coerceAtMost(ContextSourcesLimits.SnapshotTtl)
        if (serverTtl <= Duration.ZERO) {
            val committed = awaitAndCommitScanTerminalState(
                expectedEpoch = expectedEpoch,
                scanToken = scanToken,
                expectedRevertClock = expectedRevertClock,
                bypassPauseGate = bypassPauseGate,
                selfJob = selfJob,
                nextScan = ContextCurrentSourcesScanState.Failed(ContextCurrentSourcesFailure.ProtocolMismatch),
                nextFailureLock = manifestLock,
            )
            return if (committed) ContextCurrentSourcesScanOutcome.Failed(ContextCurrentSourcesFailure.ProtocolMismatch)
            else ContextCurrentSourcesScanOutcome.Superseded
        }

        val snapshot = ContextCurrentSourcesSnapshot(
            agentId = agentId,
            manifest = manifest,
            requestStartedMark = requestStartedMark,
            boundedServerTtl = serverTtl,
        )

        while (true) {
            if (!awaitUnpausedScanCommit(expectedEpoch, scanToken, expectedRevertClock, bypassPauseGate)) {
                return ContextCurrentSourcesScanOutcome.Superseded
            }
            val remainingTtl = snapshot.remainingTtl()
            if (remainingTtl <= Duration.ZERO) {
                // Non-positive remaining monotonic TTL expires directly without renewal or timer (§3).
                val committed = commitExpiredScanDirectly(
                    expectedEpoch = expectedEpoch,
                    scanToken = scanToken,
                    expectedRevertClock = expectedRevertClock,
                    bypassPauseGate = bypassPauseGate,
                    selfJob = selfJob,
                )
                if (committed == null) continue
                return if (committed) ContextCurrentSourcesScanOutcome.Expired
                else ContextCurrentSourcesScanOutcome.Superseded
            }

            lateinit var timerJob: Job
            timerJob = scope.launch(start = CoroutineStart.LAZY) {
                delay(remainingTtl)
                expireSnapshotIfCurrent(expectedEpoch, scanToken, snapshot.snapshotId, timerJob)
            }

            var jobsToCancel: List<Job> = emptyList()
            var committed = false
            var retryForPause = false
            internal.update { current ->
                val stillValid = !current.closed &&
                    current.terminalHardFailure == null &&
                    !current.sourcesAccessDenied &&
                    current.lifecycleEpoch == expectedEpoch &&
                    current.activeScanToken == scanToken &&
                    isBindingActive() &&
                    !isUpgradeQuiesced() &&
                    isAuthorized() &&
                    (current.rejectedRevertClock == null || expectedRevertClock.value > current.rejectedRevertClock.value) &&
                    currentHeadOrNull()?.revertClock == expectedRevertClock
                if (!stillValid) {
                    committed = false
                    retryForPause = false
                    jobsToCancel = emptyList()
                    return@update current
                }
                if (!bypassPauseGate && settlementGate.isPausedNow) {
                    committed = false
                    retryForPause = true
                    jobsToCancel = emptyList()
                    return@update current
                }
                committed = true
                retryForPause = false
                jobsToCancel = listOfNotNull(current.activeReadJob, current.expiryJob)
                current.copy(
                    stateRevertClock = expectedRevertClock,
                    failureLock = null,
                    activeScanJob = if (current.activeScanJob === selfJob) null else current.activeScanJob,
                    activeReadToken = current.activeReadToken + 1L,
                    activeReadJob = null,
                    expiryJob = timerJob,
                    publicState = ContextCurrentSourcesState(
                        scan = ContextCurrentSourcesScanState.Ready(snapshot),
                        hover = ContextCurrentSourcesHoverState.Idle,
                        prefixRevision = current.publicState.prefixRevision + 1L,
                    ),
                )
            }

            if (retryForPause) {
                timerJob.cancel()
                continue
            }
            if (!committed) {
                timerJob.cancel()
                return ContextCurrentSourcesScanOutcome.Superseded
            }
            jobsToCancel.forEach { it.cancel() }
            timerJob.start()
            return ContextCurrentSourcesScanOutcome.Ready(snapshot)
        }
    }

    private suspend fun handleScanFailure(
        expectedEpoch: Long,
        scanToken: Long,
        initiatingHead: TimelineHead,
        knownSettingsPosition: HistoryPosition?,
        bypassPauseGate: Boolean,
        selfJob: Job,
        failure: Throwable,
    ): ContextCurrentSourcesScanOutcome {
        val current = internal.value
        if (current.closed || !isBindingActive() ||
            current.lifecycleEpoch != expectedEpoch || current.activeScanToken != scanToken
        ) {
            return ContextCurrentSourcesScanOutcome.Superseded
        }
        val expectedRevertClock = initiatingHead.revertClock
        val code = failure.toCurrentSourcesFailure()
        when (code) {
            ContextCurrentSourcesFailure.Unauthenticated -> {
                onHardReset(code)
                onAuthExpired(failure)
                return ContextCurrentSourcesScanOutcome.Failed(code)
            }
            ContextCurrentSourcesFailure.UpgradeRequired -> {
                onHardReset(code)
                onUpgradeRequired(failure)
                return ContextCurrentSourcesScanOutcome.Failed(code)
            }
            ContextCurrentSourcesFailure.TargetNotFound -> {
                onHardReset(code)
                onTargetUnavailable(failure)
                return ContextCurrentSourcesScanOutcome.Failed(code)
            }
            ContextCurrentSourcesFailure.RevertClockMismatch -> {
                onGenerationRejected(expectedRevertClock)
                onRevertClockMismatch(expectedRevertClock)
                return ContextCurrentSourcesScanOutcome.Failed(code)
            }
            ContextCurrentSourcesFailure.Forbidden -> {
                // Standalone A73 Forbidden latches for this binding and revokes ONLY sources (§1).
                latchStandaloneSourcesForbidden()
                return ContextCurrentSourcesScanOutcome.Failed(code)
            }
            else -> Unit
        }
        val lock = knownSettingsPosition?.let {
            ContextCurrentSourcesFailureLock.KnownSettingsPosition(expectedRevertClock, it)
        } ?: ContextCurrentSourcesFailureLock.InitiatingHeadBound(initiatingHead)
        val nextScan = ContextCurrentSourcesScanState.Failed(code)
        val committed = try {
            awaitAndCommitScanTerminalState(
                expectedEpoch = expectedEpoch,
                scanToken = scanToken,
                expectedRevertClock = expectedRevertClock,
                bypassPauseGate = bypassPauseGate,
                selfJob = selfJob,
                nextScan = nextScan,
                nextFailureLock = lock,
            )
        } catch (cancelled: CancellationException) {
            clearCancelledScanIfSelf(selfJob)
            throw cancelled
        }
        return if (committed) ContextCurrentSourcesScanOutcome.Failed(code)
        else ContextCurrentSourcesScanOutcome.Superseded
    }

    private suspend fun awaitUnpausedScanCommit(
        expectedEpoch: Long,
        scanToken: Long,
        expectedRevertClock: RevertClock,
        bypassPauseGate: Boolean,
    ): Boolean {
        currentCoroutineContext().ensureActive()
        if (!isScanStillCurrent(expectedEpoch, scanToken, expectedRevertClock)) return false
        if (bypassPauseGate) return true
        return settlementGate.awaitUnpaused(
            shouldAbort = { !isScanStillCurrent(expectedEpoch, scanToken, expectedRevertClock) },
        )
    }

    private fun isScanStillCurrent(
        expectedEpoch: Long,
        scanToken: Long,
        expectedRevertClock: RevertClock,
    ): Boolean {
        val current = internal.value
        if (current.closed ||
            current.terminalHardFailure != null ||
            current.sourcesAccessDenied ||
            current.lifecycleEpoch != expectedEpoch ||
            current.activeScanToken != scanToken
        ) {
            return false
        }
        if (!isBindingActive() || isUpgradeQuiesced() || !isAuthorized()) return false
        val rejected = current.rejectedRevertClock
        if (rejected != null && expectedRevertClock.value <= rejected.value) return false
        return currentHeadOrNull()?.revertClock == expectedRevertClock
    }

    private suspend fun awaitAndCommitScanTerminalState(
        expectedEpoch: Long,
        scanToken: Long,
        expectedRevertClock: RevertClock,
        bypassPauseGate: Boolean,
        selfJob: Job,
        nextScan: ContextCurrentSourcesScanState,
        nextFailureLock: ContextCurrentSourcesFailureLock?,
    ): Boolean {
        while (true) {
            if (!awaitUnpausedScanCommit(expectedEpoch, scanToken, expectedRevertClock, bypassPauseGate)) {
                return false
            }
            var committed = false
            var retryForPause = false
            var jobsToCancel: List<Job> = emptyList()
            internal.update { current ->
                val valid = !current.closed &&
                    current.terminalHardFailure == null &&
                    !current.sourcesAccessDenied &&
                    current.lifecycleEpoch == expectedEpoch &&
                    current.activeScanToken == scanToken &&
                    isBindingActive() &&
                    !isUpgradeQuiesced() &&
                    isAuthorized() &&
                    (current.rejectedRevertClock == null || expectedRevertClock.value > current.rejectedRevertClock.value) &&
                    currentHeadOrNull()?.revertClock == expectedRevertClock
                if (!valid) {
                    committed = false
                    retryForPause = false
                    jobsToCancel = emptyList()
                    return@update current
                }
                if (!bypassPauseGate && settlementGate.isPausedNow) {
                    committed = false
                    retryForPause = true
                    jobsToCancel = emptyList()
                    return@update current
                }
                committed = true
                retryForPause = false
                jobsToCancel = listOfNotNull(current.activeReadJob, current.expiryJob)
                val nextRevision = if (current.publicState.activeSnapshot != null) {
                    current.publicState.prefixRevision + 1L
                } else {
                    current.publicState.prefixRevision
                }
                current.copy(
                    failureLock = nextFailureLock,
                    activeScanJob = if (current.activeScanJob === selfJob) null else current.activeScanJob,
                    activeReadToken = current.activeReadToken + 1L,
                    activeReadJob = null,
                    expiryJob = null,
                    publicState = ContextCurrentSourcesState(
                        scan = nextScan,
                        hover = ContextCurrentSourcesHoverState.Idle,
                        prefixRevision = nextRevision,
                    ),
                )
            }
            if (retryForPause) continue
            jobsToCancel.forEach { it.cancel() }
            return committed
        }
    }

    /** Returns `true` if committed, `false` if superseded, or `null` if re-paused before commit. */
    private fun commitExpiredScanDirectly(
        expectedEpoch: Long,
        scanToken: Long,
        expectedRevertClock: RevertClock,
        bypassPauseGate: Boolean,
        selfJob: Job,
    ): Boolean? {
        var committed = false
        var retryForPause = false
        var jobsToCancel: List<Job> = emptyList()
        internal.update { current ->
            val valid = !current.closed &&
                current.terminalHardFailure == null &&
                !current.sourcesAccessDenied &&
                current.lifecycleEpoch == expectedEpoch &&
                current.activeScanToken == scanToken &&
                isBindingActive() &&
                !isUpgradeQuiesced() &&
                isAuthorized() &&
                (current.rejectedRevertClock == null || expectedRevertClock.value > current.rejectedRevertClock.value) &&
                currentHeadOrNull()?.revertClock == expectedRevertClock
            if (!valid) {
                committed = false
                retryForPause = false
                jobsToCancel = emptyList()
                return@update current
            }
            if (!bypassPauseGate && settlementGate.isPausedNow) {
                committed = false
                retryForPause = true
                jobsToCancel = emptyList()
                return@update current
            }
            committed = true
            retryForPause = false
            jobsToCancel = listOfNotNull(current.activeReadJob, current.expiryJob)
            val nextRevision = if (current.publicState.activeSnapshot != null) {
                current.publicState.prefixRevision + 1L
            } else {
                current.publicState.prefixRevision
            }
            current.copy(
                failureLock = null,
                activeScanJob = if (current.activeScanJob === selfJob) null else current.activeScanJob,
                activeReadToken = current.activeReadToken + 1L,
                activeReadJob = null,
                expiryJob = null,
                publicState = ContextCurrentSourcesState(
                    scan = ContextCurrentSourcesScanState.Expired,
                    hover = ContextCurrentSourcesHoverState.Idle,
                    prefixRevision = nextRevision,
                ),
            )
        }
        if (retryForPause) return null
        jobsToCancel.forEach { it.cancel() }
        return committed
    }

    private fun latchStandaloneSourcesForbidden() {
        var jobsToCancel: List<Job> = emptyList()
        internal.update { current ->
            jobsToCancel = listOfNotNull(current.activeScanJob, current.activeReadJob, current.expiryJob)
            val nextRevision = if (current.publicState.activeSnapshot != null) {
                current.publicState.prefixRevision + 1L
            } else {
                current.publicState.prefixRevision
            }
            current.copy(
                sourcesAccessDenied = true,
                failureLock = null,
                lifecycleEpoch = current.lifecycleEpoch + 1L,
                stateRevertClock = null,
                activeScanToken = current.activeScanToken + 1L,
                activeScanJob = null,
                activeReadToken = current.activeReadToken + 1L,
                activeReadJob = null,
                expiryJob = null,
                publicState = ContextCurrentSourcesState(
                    scan = if (current.closed) ContextCurrentSourcesScanState.Idle
                    else ContextCurrentSourcesScanState.Failed(ContextCurrentSourcesFailure.Forbidden),
                    hover = ContextCurrentSourcesHoverState.Idle,
                    prefixRevision = nextRevision,
                ),
            )
        }
        jobsToCancel.forEach { it.cancel() }
    }

    private fun tryResolveReadLocally(
        index: Int,
        block: Int?,
    ): ContextCurrentSourcesReadOutcome? {
        val initial = internal.value
        if (initial.closed || !isBindingActive()) {
            if (!isBindingActive()) close()
            return ContextCurrentSourcesReadOutcome.Superseded
        }
        initial.terminalHardFailure?.let { hard ->
            return ContextCurrentSourcesReadOutcome.Failed(hard)
        }
        if (initial.sourcesAccessDenied) {
            return ContextCurrentSourcesReadOutcome.Failed(ContextCurrentSourcesFailure.Forbidden)
        }
        if (isUpgradeQuiesced()) {
            onUpgradeRequired()
            return ContextCurrentSourcesReadOutcome.Failed(ContextCurrentSourcesFailure.UpgradeRequired)
        }
        if (!isAuthorized()) {
            onAuthorizationLost(ContextCurrentSourcesFailure.Unauthenticated)
            return ContextCurrentSourcesReadOutcome.Failed(ContextCurrentSourcesFailure.Unauthenticated)
        }
        expireIfNeeded()

        val stateSnapshot = internal.value
        val active = stateSnapshot.publicState.activeSnapshot
        if (active == null) {
            return if (stateSnapshot.publicState.scan is ContextCurrentSourcesScanState.Expired) {
                publishLocalHoverState(
                    expectedEpoch = stateSnapshot.lifecycleEpoch,
                    expectedSnapshotId = null,
                    nextHover = ContextCurrentSourcesHoverState.Unavailable(
                        ContextCurrentSourcesUnavailableReason.SnapshotUnavailable,
                    ),
                )
                ContextCurrentSourcesReadOutcome.Unavailable(
                    ContextCurrentSourcesUnavailableReason.SnapshotUnavailable,
                )
            } else {
                clearHoverBlock()
                ContextCurrentSourcesReadOutcome.NoActiveSnapshot
            }
        }

        val latestClock = currentHeadOrNull()?.revertClock
        if (latestClock == null || latestClock != active.observedHead.revertClock) {
            if (latestClock != null) onGenerationChanged(latestClock)
            return ContextCurrentSourcesReadOutcome.Failed(ContextCurrentSourcesFailure.RevertClockMismatch)
        }
        val rejected = stateSnapshot.rejectedRevertClock
        if (rejected != null && active.observedHead.revertClock.value <= rejected.value) {
            return ContextCurrentSourcesReadOutcome.Failed(ContextCurrentSourcesFailure.RevertClockMismatch)
        }

        if (index !in active.items.indices || (block != null && block < 0)) {
            publishLocalHoverState(
                expectedEpoch = stateSnapshot.lifecycleEpoch,
                expectedSnapshotId = active.snapshotId,
                nextHover = ContextCurrentSourcesHoverState.Failed(ContextCurrentSourcesFailure.InvalidRequest),
            )
            return ContextCurrentSourcesReadOutcome.Failed(ContextCurrentSourcesFailure.InvalidRequest)
        }

        return when (val metric = active.items[index].metric) {
            is ContextSourceMetric.Restricted -> {
                if (block != null && block != 0) {
                    publishLocalHoverState(
                        expectedEpoch = stateSnapshot.lifecycleEpoch,
                        expectedSnapshotId = active.snapshotId,
                        nextHover = ContextCurrentSourcesHoverState.Failed(ContextCurrentSourcesFailure.InvalidRequest),
                    )
                    ContextCurrentSourcesReadOutcome.Failed(ContextCurrentSourcesFailure.InvalidRequest)
                } else {
                    val restrictedBlock = ContextCurrentSourcesHoverBlock(
                        snapshotId = active.snapshotId,
                        index = index,
                        requestedBlock = block,
                        body = ContextTextBody.Restricted(metric.reason),
                    )
                    val published = publishLocalHoverState(
                        expectedEpoch = stateSnapshot.lifecycleEpoch,
                        expectedSnapshotId = active.snapshotId,
                        nextHover = ContextCurrentSourcesHoverState.Loaded(restrictedBlock),
                    )
                    if (published) ContextCurrentSourcesReadOutcome.Loaded(restrictedBlock)
                    else ContextCurrentSourcesReadOutcome.Superseded
                }
            }
            is ContextSourceMetric.Measured -> {
                if (metric.estimatedTokens == 0L && block != null && block != 0) {
                    publishLocalHoverState(
                        expectedEpoch = stateSnapshot.lifecycleEpoch,
                        expectedSnapshotId = active.snapshotId,
                        nextHover = ContextCurrentSourcesHoverState.Failed(ContextCurrentSourcesFailure.InvalidRequest),
                    )
                    ContextCurrentSourcesReadOutcome.Failed(ContextCurrentSourcesFailure.InvalidRequest)
                } else {
                    null
                }
            }
        }
    }

    private fun startReadDeferred(
        index: Int,
        block: Int?,
    ): Deferred<ContextCurrentSourcesReadOutcome>? {
        val currentSnapshot = internal.value.publicState.activeSnapshot ?: return null
        if (index !in currentSnapshot.items.indices || (block != null && block < 0)) return null

        var assignedEpoch = 0L
        var assignedToken = 0L
        lateinit var deferred: Deferred<ContextCurrentSourcesReadOutcome>
        deferred = scope.async(start = CoroutineStart.LAZY) {
            runRead(
                expectedEpoch = assignedEpoch,
                readToken = assignedToken,
                expectedSnapshot = currentSnapshot,
                index = index,
                block = block,
                selfJob = deferred,
            )
        }

        var previousReadJob: Job? = null
        var accepted = false
        internal.update { current ->
            val live = current.publicState.activeSnapshot
            val canStart = !current.closed &&
                current.terminalHardFailure == null &&
                !current.sourcesAccessDenied &&
                live != null &&
                live.snapshotId == currentSnapshot.snapshotId &&
                !live.isExpired() &&
                isBindingActive() &&
                !isUpgradeQuiesced() &&
                isAuthorized() &&
                (current.rejectedRevertClock == null ||
                    live.observedHead.revertClock.value > current.rejectedRevertClock.value) &&
                currentHeadOrNull()?.revertClock == live.observedHead.revertClock
            if (!canStart) {
                accepted = false
                previousReadJob = null
                return@update current
            }
            accepted = true
            previousReadJob = current.activeReadJob
            val nextReadToken = current.activeReadToken + 1L
            assignedEpoch = current.lifecycleEpoch
            assignedToken = nextReadToken
            current.copy(
                activeReadToken = nextReadToken,
                activeReadJob = deferred,
                publicState = current.publicState.copy(
                    hover = ContextCurrentSourcesHoverState.Loading(
                        snapshotId = currentSnapshot.snapshotId,
                        index = index,
                        requestedBlock = block,
                    ),
                ),
            )
        }

        if (!accepted) {
            deferred.cancel()
            return null
        }
        previousReadJob?.cancel()
        deferred.start()
        return deferred
    }

    private suspend fun runRead(
        expectedEpoch: Long,
        readToken: Long,
        expectedSnapshot: ContextCurrentSourcesSnapshot,
        index: Int,
        block: Int?,
        selfJob: Job,
    ): ContextCurrentSourcesReadOutcome {
        val result = try {
            currentCoroutineContext().ensureActive()
            validateReadStillEligible(expectedEpoch, readToken, expectedSnapshot)?.let { return it }
            runtime.contextSources(
                agentId,
                ContextSourcesQuery.Read(
                    snapshotId = expectedSnapshot.snapshotId,
                    index = index,
                    block = block,
                ),
            )
        } catch (cancelled: CancellationException) {
            clearCancelledReadIfSelf(selfJob)
            throw cancelled
        } catch (failure: Throwable) {
            return handleReadFailure(
                expectedEpoch = expectedEpoch,
                readToken = readToken,
                expectedSnapshot = expectedSnapshot,
                selfJob = selfJob,
                failure = failure,
            )
        }

        try {
            currentCoroutineContext().ensureActive()
        } catch (cancelled: CancellationException) {
            clearCancelledReadIfSelf(selfJob)
            throw cancelled
        }
        validateReadStillEligible(expectedEpoch, readToken, expectedSnapshot)?.let { return it }

        return when (result) {
            is ContextSourcesResult.Item -> {
                val hoverBlock = validateHoverBlockOrNull(
                    expectedSnapshotId = expectedSnapshot.snapshotId,
                    expectedIndex = index,
                    requestedBlock = block,
                    item = result,
                )
                if (hoverBlock == null) {
                    val committed = commitReadHoverState(
                        expectedEpoch = expectedEpoch,
                        readToken = readToken,
                        expectedSnapshotId = expectedSnapshot.snapshotId,
                        selfJob = selfJob,
                        nextHover = ContextCurrentSourcesHoverState.Failed(ContextCurrentSourcesFailure.ProtocolMismatch),
                    )
                    if (committed) ContextCurrentSourcesReadOutcome.Failed(ContextCurrentSourcesFailure.ProtocolMismatch)
                    else ContextCurrentSourcesReadOutcome.Superseded
                } else {
                    val committed = commitReadHoverState(
                        expectedEpoch = expectedEpoch,
                        readToken = readToken,
                        expectedSnapshotId = expectedSnapshot.snapshotId,
                        selfJob = selfJob,
                        nextHover = ContextCurrentSourcesHoverState.Loaded(hoverBlock),
                    )
                    if (committed) ContextCurrentSourcesReadOutcome.Loaded(hoverBlock)
                    else ContextCurrentSourcesReadOutcome.Superseded
                }
            }
            ContextSourcesResult.SnapshotUnavailable -> {
                invalidateUnavailableSnapshot(expectedEpoch, expectedSnapshot.snapshotId, selfJob)
                ContextCurrentSourcesReadOutcome.Unavailable(
                    ContextCurrentSourcesUnavailableReason.SnapshotUnavailable,
                )
            }
            ContextSourcesResult.SourceUnavailable -> {
                val committed = commitReadHoverState(
                    expectedEpoch = expectedEpoch,
                    readToken = readToken,
                    expectedSnapshotId = expectedSnapshot.snapshotId,
                    selfJob = selfJob,
                    nextHover = ContextCurrentSourcesHoverState.Unavailable(
                        ContextCurrentSourcesUnavailableReason.SourceUnavailable,
                    ),
                )
                if (committed) {
                    ContextCurrentSourcesReadOutcome.Unavailable(
                        ContextCurrentSourcesUnavailableReason.SourceUnavailable,
                    )
                } else {
                    ContextCurrentSourcesReadOutcome.Superseded
                }
            }
            is ContextSourcesResult.Manifest -> {
                val committed = commitReadHoverState(
                    expectedEpoch = expectedEpoch,
                    readToken = readToken,
                    expectedSnapshotId = expectedSnapshot.snapshotId,
                    selfJob = selfJob,
                    nextHover = ContextCurrentSourcesHoverState.Failed(ContextCurrentSourcesFailure.ProtocolMismatch),
                )
                if (committed) ContextCurrentSourcesReadOutcome.Failed(ContextCurrentSourcesFailure.ProtocolMismatch)
                else ContextCurrentSourcesReadOutcome.Superseded
            }
        }
    }

    private fun validateReadStillEligible(
        expectedEpoch: Long,
        readToken: Long,
        expectedSnapshot: ContextCurrentSourcesSnapshot,
    ): ContextCurrentSourcesReadOutcome? {
        val current = internal.value
        if (current.closed || !isBindingActive() ||
            current.lifecycleEpoch != expectedEpoch ||
            current.activeReadToken != readToken ||
            current.publicState.activeSnapshot?.snapshotId != expectedSnapshot.snapshotId
        ) {
            return ContextCurrentSourcesReadOutcome.Superseded
        }
        current.terminalHardFailure?.let { hard ->
            return ContextCurrentSourcesReadOutcome.Failed(hard)
        }
        if (current.sourcesAccessDenied) {
            return ContextCurrentSourcesReadOutcome.Failed(ContextCurrentSourcesFailure.Forbidden)
        }
        if (isUpgradeQuiesced()) {
            onUpgradeRequired()
            return ContextCurrentSourcesReadOutcome.Failed(ContextCurrentSourcesFailure.UpgradeRequired)
        }
        if (!isAuthorized()) {
            onAuthorizationLost(ContextCurrentSourcesFailure.Unauthenticated)
            return ContextCurrentSourcesReadOutcome.Failed(ContextCurrentSourcesFailure.Unauthenticated)
        }
        val rejected = current.rejectedRevertClock
        if (rejected != null && expectedSnapshot.observedHead.revertClock.value <= rejected.value) {
            return ContextCurrentSourcesReadOutcome.Failed(ContextCurrentSourcesFailure.RevertClockMismatch)
        }
        val latestClock = currentHeadOrNull()?.revertClock
        if (latestClock == null || latestClock != expectedSnapshot.observedHead.revertClock) {
            if (latestClock != null) onGenerationChanged(latestClock)
            return ContextCurrentSourcesReadOutcome.Failed(ContextCurrentSourcesFailure.RevertClockMismatch)
        }
        if (expectedSnapshot.isExpired()) {
            expireIfNeeded()
            return ContextCurrentSourcesReadOutcome.Unavailable(
                ContextCurrentSourcesUnavailableReason.SnapshotUnavailable,
            )
        }
        return null
    }

    private fun handleReadFailure(
        expectedEpoch: Long,
        readToken: Long,
        expectedSnapshot: ContextCurrentSourcesSnapshot,
        selfJob: Job,
        failure: Throwable,
    ): ContextCurrentSourcesReadOutcome {
        val current = internal.value
        if (current.closed || !isBindingActive() ||
            current.lifecycleEpoch != expectedEpoch ||
            current.activeReadToken != readToken ||
            current.publicState.activeSnapshot?.snapshotId != expectedSnapshot.snapshotId
        ) {
            return ContextCurrentSourcesReadOutcome.Superseded
        }
        val code = failure.toCurrentSourcesFailure()
        when (code) {
            ContextCurrentSourcesFailure.Unauthenticated -> {
                onHardReset(code)
                onAuthExpired(failure)
                return ContextCurrentSourcesReadOutcome.Failed(code)
            }
            ContextCurrentSourcesFailure.UpgradeRequired -> {
                onHardReset(code)
                onUpgradeRequired(failure)
                return ContextCurrentSourcesReadOutcome.Failed(code)
            }
            ContextCurrentSourcesFailure.TargetNotFound -> {
                onHardReset(code)
                onTargetUnavailable(failure)
                return ContextCurrentSourcesReadOutcome.Failed(code)
            }
            ContextCurrentSourcesFailure.RevertClockMismatch -> {
                onGenerationRejected(expectedSnapshot.observedHead.revertClock)
                onRevertClockMismatch(expectedSnapshot.observedHead.revertClock)
                return ContextCurrentSourcesReadOutcome.Failed(code)
            }
            ContextCurrentSourcesFailure.Forbidden -> {
                latchStandaloneSourcesForbidden()
                return ContextCurrentSourcesReadOutcome.Failed(code)
            }
            ContextCurrentSourcesFailure.AgentNotInitialized -> {
                clearPanelOrTransient(
                    nextScan = ContextCurrentSourcesScanState.Failed(code),
                    nextHover = ContextCurrentSourcesHoverState.Failed(code),
                    markClosed = false,
                    clearFailureLock = false,
                )
                return ContextCurrentSourcesReadOutcome.Failed(code)
            }
            else -> Unit
        }
        val committed = commitReadHoverState(
            expectedEpoch = expectedEpoch,
            readToken = readToken,
            expectedSnapshotId = expectedSnapshot.snapshotId,
            selfJob = selfJob,
            nextHover = ContextCurrentSourcesHoverState.Failed(code),
        )
        return if (committed) ContextCurrentSourcesReadOutcome.Failed(code)
        else ContextCurrentSourcesReadOutcome.Superseded
    }

    private fun invalidateUnavailableSnapshot(
        expectedEpoch: Long,
        expectedSnapshotId: ContextSourcesSnapshotId,
        selfJob: Job,
    ) {
        var jobsToCancel: List<Job> = emptyList()
        internal.update { current ->
            if (current.closed ||
                current.lifecycleEpoch != expectedEpoch ||
                current.publicState.activeSnapshot?.snapshotId != expectedSnapshotId
            ) {
                jobsToCancel = emptyList()
                return@update current
            }
            jobsToCancel = buildList {
                current.expiryJob?.let { add(it) }
                current.activeReadJob?.takeIf { it !== selfJob }?.let { add(it) }
            }
            current.copy(
                failureLock = null,
                activeReadToken = current.activeReadToken + 1L,
                activeReadJob = null,
                expiryJob = null,
                publicState = ContextCurrentSourcesState(
                    scan = ContextCurrentSourcesScanState.Expired,
                    hover = ContextCurrentSourcesHoverState.Unavailable(
                        ContextCurrentSourcesUnavailableReason.SnapshotUnavailable,
                    ),
                    prefixRevision = current.publicState.prefixRevision + 1L,
                ),
            )
        }
        jobsToCancel.forEach { it.cancel() }
    }

    private fun commitReadHoverState(
        expectedEpoch: Long,
        readToken: Long,
        expectedSnapshotId: ContextSourcesSnapshotId,
        selfJob: Job,
        nextHover: ContextCurrentSourcesHoverState,
    ): Boolean {
        var committed = false
        internal.update { current ->
            val live = current.publicState.activeSnapshot
            val stillCurrent = !current.closed &&
                current.terminalHardFailure == null &&
                !current.sourcesAccessDenied &&
                current.lifecycleEpoch == expectedEpoch &&
                current.activeReadToken == readToken &&
                live != null &&
                live.snapshotId == expectedSnapshotId &&
                !live.isExpired() &&
                isBindingActive() &&
                !isUpgradeQuiesced() &&
                isAuthorized() &&
                (current.rejectedRevertClock == null ||
                    live.observedHead.revertClock.value > current.rejectedRevertClock.value) &&
                currentHeadOrNull()?.revertClock == live.observedHead.revertClock
            if (!stillCurrent) {
                committed = false
                return@update current
            }
            committed = true
            current.copy(
                activeReadJob = if (current.activeReadJob === selfJob) null else current.activeReadJob,
                publicState = current.publicState.copy(hover = nextHover),
            )
        }
        return committed
    }

    private fun publishLocalHoverState(
        expectedEpoch: Long,
        expectedSnapshotId: ContextSourcesSnapshotId?,
        nextHover: ContextCurrentSourcesHoverState,
    ): Boolean {
        var previousReadJob: Job? = null
        var committed = false
        internal.update { current ->
            val snapshotMatches = if (expectedSnapshotId == null) {
                current.publicState.activeSnapshot == null
            } else {
                current.publicState.activeSnapshot?.snapshotId == expectedSnapshotId
            }
            if (current.closed || current.lifecycleEpoch != expectedEpoch || !snapshotMatches) {
                committed = false
                previousReadJob = null
                return@update current
            }
            committed = true
            previousReadJob = current.activeReadJob
            current.copy(
                activeReadToken = current.activeReadToken + 1L,
                activeReadJob = null,
                publicState = current.publicState.copy(hover = nextHover),
            )
        }
        previousReadJob?.cancel()
        return committed
    }

    private fun expireSnapshotIfCurrent(
        expectedEpoch: Long,
        scanToken: Long,
        snapshotId: ContextSourcesSnapshotId,
        selfTimer: Job,
    ) {
        var readToCancel: Job? = null
        internal.update { current ->
            val matches = !current.closed &&
                current.lifecycleEpoch == expectedEpoch &&
                current.activeScanToken == scanToken &&
                current.publicState.activeSnapshot?.snapshotId == snapshotId
            if (!matches) {
                readToCancel = null
                return@update current
            }
            readToCancel = current.activeReadJob
            val nextHover = if (current.publicState.hover != ContextCurrentSourcesHoverState.Idle) {
                ContextCurrentSourcesHoverState.Unavailable(ContextCurrentSourcesUnavailableReason.SnapshotUnavailable)
            } else {
                ContextCurrentSourcesHoverState.Idle
            }
            current.copy(
                failureLock = null,
                activeReadToken = current.activeReadToken + 1L,
                activeReadJob = null,
                expiryJob = if (current.expiryJob === selfTimer) null else current.expiryJob,
                publicState = ContextCurrentSourcesState(
                    scan = ContextCurrentSourcesScanState.Expired,
                    hover = nextHover,
                    prefixRevision = current.publicState.prefixRevision + 1L,
                ),
            )
        }
        readToCancel?.cancel()
    }

    private fun clearCancelledScanIfSelf(selfJob: Job) {
        internal.update { current ->
            if (current.activeScanJob !== selfJob) return@update current
            val nextScan = when {
                current.publicState.scan !is ContextCurrentSourcesScanState.Scanning -> current.publicState.scan
                current.terminalHardFailure != null ->
                    ContextCurrentSourcesScanState.Failed(current.terminalHardFailure)
                current.sourcesAccessDenied ->
                    ContextCurrentSourcesScanState.Failed(ContextCurrentSourcesFailure.Forbidden)
                else -> ContextCurrentSourcesScanState.Idle
            }
            current.copy(
                stateRevertClock = null,
                activeScanToken = current.activeScanToken + 1L,
                activeScanJob = null,
                publicState = current.publicState.copy(
                    scan = nextScan,
                    hover = ContextCurrentSourcesHoverState.Idle,
                ),
            )
        }
    }

    private fun clearCancelledReadIfSelf(selfJob: Job) {
        internal.update { current ->
            if (current.activeReadJob !== selfJob) return@update current
            current.copy(
                activeReadToken = current.activeReadToken + 1L,
                activeReadJob = null,
                publicState = if (current.publicState.hover is ContextCurrentSourcesHoverState.Loading) {
                    current.publicState.copy(hover = ContextCurrentSourcesHoverState.Idle)
                } else {
                    current.publicState
                },
            )
        }
    }

    private fun clearPanelOrTransient(
        nextScan: ContextCurrentSourcesScanState?,
        nextHover: ContextCurrentSourcesHoverState,
        markClosed: Boolean,
        clearFailureLock: Boolean,
    ) {
        var jobsToCancel: List<Job> = emptyList()
        internal.update { current ->
            jobsToCancel = listOfNotNull(current.activeScanJob, current.activeReadJob, current.expiryJob)
            val nextRevision = if (current.publicState.activeSnapshot != null) {
                current.publicState.prefixRevision + 1L
            } else {
                current.publicState.prefixRevision
            }
            val closed = current.closed || markClosed
            val resolvedScan = when {
                closed -> ContextCurrentSourcesScanState.Idle
                nextScan != null -> nextScan
                current.terminalHardFailure != null ->
                    ContextCurrentSourcesScanState.Failed(current.terminalHardFailure)
                current.sourcesAccessDenied ->
                    ContextCurrentSourcesScanState.Failed(ContextCurrentSourcesFailure.Forbidden)
                else -> ContextCurrentSourcesScanState.Idle
            }
            current.copy(
                closed = closed,
                lifecycleEpoch = current.lifecycleEpoch + 1L,
                stateRevertClock = null,
                failureLock = if (clearFailureLock) null else current.failureLock,
                activeScanToken = current.activeScanToken + 1L,
                activeScanJob = null,
                activeReadToken = current.activeReadToken + 1L,
                activeReadJob = null,
                expiryJob = null,
                publicState = ContextCurrentSourcesState(
                    scan = resolvedScan,
                    hover = if (closed) ContextCurrentSourcesHoverState.Idle else nextHover,
                    prefixRevision = nextRevision,
                ),
            )
        }
        jobsToCancel.forEach { it.cancel() }
    }

    private fun currentHeadOrNull(): TimelineHead? = try {
        currentHead()
    } catch (_: IllegalStateException) {
        null
    }
}

private fun validateHoverBlockOrNull(
    expectedSnapshotId: ContextSourcesSnapshotId,
    expectedIndex: Int,
    requestedBlock: Int?,
    item: ContextSourcesResult.Item,
): ContextCurrentSourcesHoverBlock? {
    if (item.snapshotId != expectedSnapshotId || item.index != expectedIndex) return null
    val body = item.body
    when (body) {
        is ContextTextBody.Content -> {
            if (requestedBlock == null) {
                if (body.block != body.lastBlock) return null
            } else if (body.block != requestedBlock) {
                return null
            }
        }
        is ContextTextBody.Restricted -> {
            if (requestedBlock != null && requestedBlock != 0) return null
        }
    }
    return ContextCurrentSourcesHoverBlock(
        snapshotId = item.snapshotId,
        index = item.index,
        requestedBlock = requestedBlock,
        body = body,
    )
}

private fun Throwable.toCurrentSourcesFailure(): ContextCurrentSourcesFailure = when {
    this is RevertClockMismatchException || hasBusinessErrorCode(BusinessErrorCode.REVERT_CLOCK_MISMATCH) ->
        ContextCurrentSourcesFailure.RevertClockMismatch
    hasBusinessErrorCode(BusinessErrorCode.UNAUTHENTICATED) ->
        ContextCurrentSourcesFailure.Unauthenticated
    hasBusinessErrorCode(BusinessErrorCode.UPGRADE_REQUIRED) ->
        ContextCurrentSourcesFailure.UpgradeRequired
    hasBusinessErrorCode(BusinessErrorCode.FORBIDDEN) || hasBusinessErrorCode(BusinessErrorCode.FORBIDDEN_SCOPE) ->
        ContextCurrentSourcesFailure.Forbidden
    this is AgentNotFound || this is SessionNotFound ||
        hasBusinessErrorCode(BusinessErrorCode.AGENT_NOT_FOUND) ||
        hasBusinessErrorCode(BusinessErrorCode.SESSION_NOT_FOUND) ->
        ContextCurrentSourcesFailure.TargetNotFound
    hasBusinessErrorCode(BusinessErrorCode.AGENT_NOT_INITIALIZED) ->
        ContextCurrentSourcesFailure.AgentNotInitialized
    hasBusinessErrorCode(BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY) ->
        ContextCurrentSourcesFailure.InvalidEnvironmentOrDirectory
    hasBusinessErrorCode(BusinessErrorCode.BUSY) || hasBusinessErrorCode(BusinessErrorCode.RATE_LIMITED) ->
        ContextCurrentSourcesFailure.Busy
    hasBusinessErrorCode(BusinessErrorCode.DEADLINE_EXCEEDED) ->
        ContextCurrentSourcesFailure.Timeout
    hasBusinessErrorCode(BusinessErrorCode.RESPONSE_LIMIT) ||
        hasBusinessErrorCode(BusinessErrorCode.REQUEST_TOO_LARGE) ->
        ContextCurrentSourcesFailure.ResponseTooLarge
    hasBusinessErrorCode(BusinessErrorCode.INVALID_REQUEST) ->
        ContextCurrentSourcesFailure.InvalidRequest
    this is BusinessTransportUnavailable ||
        hasBusinessErrorCode(BusinessErrorCode.UNAVAILABLE) ||
        hasBusinessErrorCode(BusinessErrorCode.PROVIDER_UNAVAILABLE) ||
        findBusinessCall()?.let { it.failure == BusinessCallFailure.Transient || it.cause is BusinessTransportUnavailable } == true ->
        ContextCurrentSourcesFailure.Unavailable
    else -> ContextCurrentSourcesFailure.Unexpected
}
