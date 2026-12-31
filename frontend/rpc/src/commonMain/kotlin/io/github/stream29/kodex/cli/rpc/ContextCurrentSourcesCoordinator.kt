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
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Instant

/**
 * Ephemeral in-memory A73 current-sources manifest accepted for one verified Agent binding.
 *
 * Never persisted to SQLite, local storage, or logs. Expiry uses the server-bounded non-renewing
 * TTL anchored to client [acceptedAt] so wall-clock skew cannot prematurely expire a fresh scan,
 * while server-side `SnapshotUnavailable` still invalidates immediately on read.
 */
internal data class ContextCurrentSourcesSnapshot(
    val agentId: AgentId,
    val manifest: ContextSourcesResult.Manifest,
    val acceptedAt: Instant,
    val localExpiresAt: Instant,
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

    val ttl: Duration
        get() = localExpiresAt - acceptedAt

    fun isExpired(at: Instant): Boolean = at >= localExpiresAt

    fun remainingTtl(at: Instant): Duration =
        (localExpiresAt - at).coerceAtLeast(Duration.ZERO)

    init {
        require(localExpiresAt > acceptedAt) {
            "Snapshot localExpiresAt ($localExpiresAt) must be strictly after acceptedAt ($acceptedAt)."
        }
        require(localExpiresAt - acceptedAt <= ContextSourcesLimits.SnapshotTtl) {
            "Snapshot local TTL (${localExpiresAt - acceptedAt}) exceeds limit ${ContextSourcesLimits.SnapshotTtl}."
        }
    }

    override fun toString(): String =
        "ContextCurrentSourcesSnapshot(agentId=$agentId, snapshotId=$snapshotId, " +
            "observedHead=$observedHead, settingsPosition=$settingsPosition, runner=$runner, " +
            "coverage=$coverage, itemCount=${items.size}, acceptedAt=$acceptedAt, localExpiresAt=$localExpiresAt)"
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
    SourceUnavailable,
    Busy,
    Timeout,
    Unavailable,
    InvalidRequest,
    ProtocolMismatch,
    Unexpected,
}

/** Closed unavailability reasons returned directly by A73. */
internal enum class ContextCurrentSourcesUnavailableReason {
    SnapshotUnavailable,
    SourceUnavailable,
}

/** Ephemeral scan lifecycle state of A73 current workspace sources. */
internal sealed interface ContextCurrentSourcesScanState {
    data object Idle : ContextCurrentSourcesScanState
    data object Scanning : ContextCurrentSourcesScanState
    data class Ready(val snapshot: ContextCurrentSourcesSnapshot) : ContextCurrentSourcesScanState
    data object Unavailable : ContextCurrentSourcesScanState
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
 * cleared/released (never on hover block changes), signalling downstream prefix recomputation and
 * Fit reset without re-reading A68 history.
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
    data object SourceUnavailable : ContextCurrentSourcesScanOutcome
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
 * unexpired TTL, and non-`Unavailable` coverage (`Complete` empty sets and `Partial` scans remain
 * eligible; `observedHead.headIndex` is intentionally independent of the fixed inspection head so
 * same-generation appends do not cause false mismatches).
 */
internal fun evaluateContextCurrentSourcesMerge(
    snapshot: ContextCurrentSourcesSnapshot?,
    target: ContextCurrentSourcesMergeTarget,
    now: Instant,
    expectedMeterId: String = ContextSourcesLimits.MeterId,
): ContextCurrentSourcesMergeResult {
    if (snapshot == null) return ContextCurrentSourcesMergeResult.Absent
    if (snapshot.isExpired(now)) {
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
    now: Instant,
    expectedMeterId: String = ContextSourcesLimits.MeterId,
): ContextCurrentSourcesMergeResult = evaluateContextCurrentSourcesMerge(
    snapshot = snapshot,
    target = ContextCurrentSourcesMergeTarget(
        agentId = agentId,
        revertClock = directory.head.revertClock,
        savedPrefix = directory.savedPrefix,
        meterId = directory.meterId,
    ),
    now = now,
    expectedMeterId = expectedMeterId,
)

/**
 * Per-binding coordinator for A73 personal on-demand workspace context sources and progressive
 * single-block item reads.
 *
 * Uses the already-authenticated [AgentBusiness] from the active session binding without creating
 * a second HTTP session, never persists to client SQLite, never initiates background/reconnect
 * scans or automatic retries, never re-reads A68 history when updated or cleared, retains only
 * the current hover item's current block, and drops stale/late/wrong-instance responses.
 */
internal class ContextCurrentSourcesCoordinator(
    val agentId: AgentId,
    private val scope: CoroutineScope,
    private val runtime: AgentBusiness,
    private val currentHead: () -> TimelineHead,
    private val isBindingActive: () -> Boolean,
    private val isAuthorized: () -> Boolean,
    private val isUpgradeQuiesced: () -> Boolean = { false },
    private val onAuthExpired: (Throwable) -> Unit = {},
    private val onUpgradeRequired: (Throwable) -> Unit = {},
    private val expectedMeterId: String = ContextSourcesLimits.MeterId,
    private val now: () -> Instant = { Clock.System.now() },
) {
    private data class InternalState(
        val closed: Boolean = false,
        val lifecycleEpoch: Long = 0L,
        val stateRevertClock: RevertClock? = null,
        val activeScanToken: Long = 0L,
        val activeScanJob: Job? = null,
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

    /** Observable state for the binding/axis coordinator and downstream U4 view-model. */
    val state: StateFlow<ContextCurrentSourcesState> = internal.projectState { it.publicState }

    init {
        scope.coroutineContext[Job]?.invokeOnCompletion {
            close()
        }
    }

    /**
     * Explicit user-triggered `Read current sources` scan. Launches on the binding scope, cancels
     * any superseded scan/hover read, and publishes into [state] only if still current.
     */
    fun requestScanCurrent(): Job? = when (val started = startScan()) {
        is ScanStart.Started -> started.deferred
        is ScanStart.Immediate -> null
    }

    /**
     * Explicit user-triggered `Read current sources` scan returning the direct settled outcome.
     * Cancelling the caller cancels the in-flight A73 request; being superseded by a newer scan or
     * lifecycle clear returns [ContextCurrentSourcesScanOutcome.Superseded].
     */
    suspend fun scanCurrent(): ContextCurrentSourcesScanOutcome {
        val deferred = when (val started = startScan()) {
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
     * Explicit hover-triggered single-block read for [index] at progressive UTF-16 [block]
     * (`0` = first block, `k >= 1` = continuation block, `null` = last block).
     */
    fun requestReadItem(index: Int, block: Int?): Job? {
        val immediate = tryResolveReadLocally(index, block)
        if (immediate != null) return null
        return startReadDeferred(index, block)
    }

    /**
     * Explicit hover-triggered single-block read returning the direct settled outcome.
     * Replaces any previously retained hover block; only the current item's current block is kept.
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
     * Releases current sources and hover block on explicit release without re-reading A68 history.
     */
    fun releaseSources() {
        clearAll(
            nextScan = ContextCurrentSourcesScanState.Idle,
            nextHover = ContextCurrentSourcesHoverState.Idle,
            markClosed = false,
        )
    }

    /** Releases current sources and hover block when the context inspection panel closes. */
    fun onPanelClosed() {
        clearAll(
            nextScan = ContextCurrentSourcesScanState.Idle,
            nextHover = ContextCurrentSourcesHoverState.Idle,
            markClosed = false,
        )
    }

    /**
     * Clears current sources and hover block when the confirmed Agent timeline generation changes.
     * Same-generation head advances do not clear or alter a valid manifest.
     */
    fun onGenerationChanged(currentRevertClock: RevertClock) {
        var jobsToCancel: List<Job> = emptyList()
        internal.update { current ->
            val snapshotClock = current.publicState.activeSnapshot?.observedHead?.revertClock
            val recordedClock = snapshotClock ?: current.stateRevertClock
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
            current.copy(
                lifecycleEpoch = current.lifecycleEpoch + 1L,
                stateRevertClock = null,
                activeScanToken = current.activeScanToken + 1L,
                activeScanJob = null,
                activeReadToken = current.activeReadToken + 1L,
                activeReadJob = null,
                expiryJob = null,
                publicState = ContextCurrentSourcesState(
                    scan = ContextCurrentSourcesScanState.Idle,
                    hover = ContextCurrentSourcesHoverState.Idle,
                    prefixRevision = nextRevision,
                ),
            )
        }
        jobsToCancel.forEach { it.cancel() }
    }

    /** Clears current sources and hover block upon authentication loss or permission revocation. */
    fun onAuthorizationLost(failure: ContextCurrentSourcesFailure = ContextCurrentSourcesFailure.Unauthenticated) {
        clearAll(
            nextScan = ContextCurrentSourcesScanState.Failed(failure),
            nextHover = ContextCurrentSourcesHoverState.Idle,
            markClosed = false,
        )
    }

    /** Clears current sources and hover block when the backend requires a client upgrade (426). */
    fun onUpgradeRequired() {
        clearAll(
            nextScan = ContextCurrentSourcesScanState.Failed(ContextCurrentSourcesFailure.UpgradeRequired),
            nextHover = ContextCurrentSourcesHoverState.Idle,
            markClosed = false,
        )
    }

    /**
     * Permanently closes this coordinator on binding teardown or Agent switch, cancelling all
     * in-flight A73 requests and releasing all ephemeral state.
     */
    fun close() {
        clearAll(
            nextScan = ContextCurrentSourcesScanState.Idle,
            nextHover = ContextCurrentSourcesHoverState.Idle,
            markClosed = true,
        )
    }

    /**
     * Synchronously expires and clears the held manifest if its non-renewing TTL has elapsed.
     * Returns `true` iff a previously active manifest was expired by this call.
     */
    fun expireIfNeeded(): Boolean {
        val currentTime = now()
        var jobsToCancel: List<Job> = emptyList()
        var expiredNow = false
        internal.update { current ->
            val snapshot = current.publicState.activeSnapshot
            if (snapshot == null || !snapshot.isExpired(currentTime)) {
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
            now = now(),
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
            now = now(),
            expectedMeterId = expectedMeterId,
        )
    }

    private fun startScan(): ScanStart {
        if (internal.value.closed || !isBindingActive()) {
            if (!isBindingActive()) close()
            return ScanStart.Immediate(ContextCurrentSourcesScanOutcome.Superseded)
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
            clearAll(
                nextScan = ContextCurrentSourcesScanState.Failed(ContextCurrentSourcesFailure.AgentNotInitialized),
                nextHover = ContextCurrentSourcesHoverState.Idle,
                markClosed = false,
            )
            return ScanStart.Immediate(
                ContextCurrentSourcesScanOutcome.Failed(ContextCurrentSourcesFailure.AgentNotInitialized),
            )
        }
        val requestedRevertClock = head.revertClock

        var assignedEpoch = 0L
        var assignedToken = 0L
        lateinit var deferred: Deferred<ContextCurrentSourcesScanOutcome>
        deferred = scope.async(start = CoroutineStart.LAZY) {
            runScan(
                expectedEpoch = assignedEpoch,
                scanToken = assignedToken,
                expectedRevertClock = requestedRevertClock,
                selfJob = deferred,
            )
        }

        var jobsToCancel: List<Job> = emptyList()
        var accepted = false
        internal.update { current ->
            if (current.closed || !isBindingActive() || isUpgradeQuiesced() || !isAuthorized()) {
                accepted = false
                jobsToCancel = emptyList()
                return@update current
            }
            accepted = true
            jobsToCancel = listOfNotNull(current.activeScanJob, current.activeReadJob, current.expiryJob)
            val nextScanToken = current.activeScanToken + 1L
            val nextReadToken = current.activeReadToken + 1L
            val nextRevision = if (current.publicState.activeSnapshot != null) {
                current.publicState.prefixRevision + 1L
            } else {
                current.publicState.prefixRevision
            }
            assignedEpoch = current.lifecycleEpoch
            assignedToken = nextScanToken
            current.copy(
                stateRevertClock = requestedRevertClock,
                activeScanToken = nextScanToken,
                activeScanJob = deferred,
                activeReadToken = nextReadToken,
                activeReadJob = null,
                expiryJob = null,
                publicState = ContextCurrentSourcesState(
                    scan = ContextCurrentSourcesScanState.Scanning,
                    hover = ContextCurrentSourcesHoverState.Idle,
                    prefixRevision = nextRevision,
                ),
            )
        }

        if (!accepted) {
            deferred.cancel()
            return ScanStart.Immediate(ContextCurrentSourcesScanOutcome.Superseded)
        }
        jobsToCancel.forEach { it.cancel() }
        deferred.start()
        return ScanStart.Started(deferred)
    }

    private suspend fun runScan(
        expectedEpoch: Long,
        scanToken: Long,
        expectedRevertClock: RevertClock,
        selfJob: Job,
    ): ContextCurrentSourcesScanOutcome {
        val result = try {
            currentCoroutineContext().ensureActive()
            validateScanStillEligible(expectedEpoch, scanToken, expectedRevertClock)?.let { return it }
            runtime.contextSources(agentId, ContextSourcesQuery.ScanCurrent(expectedRevertClock))
        } catch (cancelled: CancellationException) {
            clearCancelledScanIfSelf(selfJob)
            throw cancelled
        } catch (failure: Throwable) {
            return handleScanFailure(expectedEpoch, scanToken, selfJob, failure)
        }

        try {
            currentCoroutineContext().ensureActive()
        } catch (cancelled: CancellationException) {
            clearCancelledScanIfSelf(selfJob)
            throw cancelled
        }
        validateScanStillEligible(expectedEpoch, scanToken, expectedRevertClock)?.let { return it }

        return when (result) {
            is ContextSourcesResult.Manifest -> acceptScanManifest(
                expectedEpoch = expectedEpoch,
                scanToken = scanToken,
                expectedRevertClock = expectedRevertClock,
                manifest = result,
                selfJob = selfJob,
            )
            ContextSourcesResult.SourceUnavailable -> {
                val committed = commitScanTerminalState(
                    expectedEpoch = expectedEpoch,
                    scanToken = scanToken,
                    selfJob = selfJob,
                    nextScan = ContextCurrentSourcesScanState.Unavailable,
                )
                if (committed) ContextCurrentSourcesScanOutcome.SourceUnavailable
                else ContextCurrentSourcesScanOutcome.Superseded
            }
            ContextSourcesResult.SnapshotUnavailable,
            is ContextSourcesResult.Item,
            -> {
                val committed = commitScanTerminalState(
                    expectedEpoch = expectedEpoch,
                    scanToken = scanToken,
                    selfJob = selfJob,
                    nextScan = ContextCurrentSourcesScanState.Failed(ContextCurrentSourcesFailure.ProtocolMismatch),
                )
                if (committed) ContextCurrentSourcesScanOutcome.Failed(ContextCurrentSourcesFailure.ProtocolMismatch)
                else ContextCurrentSourcesScanOutcome.Superseded
            }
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
        if (isUpgradeQuiesced()) {
            onUpgradeRequired()
            return ContextCurrentSourcesScanOutcome.Failed(ContextCurrentSourcesFailure.UpgradeRequired)
        }
        if (!isAuthorized()) {
            onAuthorizationLost(ContextCurrentSourcesFailure.Unauthenticated)
            return ContextCurrentSourcesScanOutcome.Failed(ContextCurrentSourcesFailure.Unauthenticated)
        }
        val latestClock = currentHeadOrNull()?.revertClock
        if (latestClock == null || latestClock != expectedRevertClock) {
            if (latestClock != null) onGenerationChanged(latestClock)
            return ContextCurrentSourcesScanOutcome.Failed(ContextCurrentSourcesFailure.RevertClockMismatch)
        }
        return null
    }

    private fun acceptScanManifest(
        expectedEpoch: Long,
        scanToken: Long,
        expectedRevertClock: RevertClock,
        manifest: ContextSourcesResult.Manifest,
        selfJob: Job,
    ): ContextCurrentSourcesScanOutcome {
        if (manifest.observedHead.revertClock != expectedRevertClock) {
            val committed = commitScanTerminalState(
                expectedEpoch = expectedEpoch,
                scanToken = scanToken,
                selfJob = selfJob,
                nextScan = ContextCurrentSourcesScanState.Failed(ContextCurrentSourcesFailure.RevertClockMismatch),
            )
            return if (committed) {
                ContextCurrentSourcesScanOutcome.Failed(ContextCurrentSourcesFailure.RevertClockMismatch)
            } else {
                ContextCurrentSourcesScanOutcome.Superseded
            }
        }
        val ttl = (manifest.expiresAt - manifest.readAt).coerceAtMost(ContextSourcesLimits.SnapshotTtl)
        if (manifest.meterId != expectedMeterId || ttl <= Duration.ZERO) {
            val committed = commitScanTerminalState(
                expectedEpoch = expectedEpoch,
                scanToken = scanToken,
                selfJob = selfJob,
                nextScan = ContextCurrentSourcesScanState.Failed(ContextCurrentSourcesFailure.ProtocolMismatch),
            )
            return if (committed) {
                ContextCurrentSourcesScanOutcome.Failed(ContextCurrentSourcesFailure.ProtocolMismatch)
            } else {
                ContextCurrentSourcesScanOutcome.Superseded
            }
        }

        val acceptedAt = now()
        val snapshot = ContextCurrentSourcesSnapshot(
            agentId = agentId,
            manifest = manifest,
            acceptedAt = acceptedAt,
            localExpiresAt = acceptedAt + ttl,
        )

        lateinit var timerJob: Job
        timerJob = scope.launch(start = CoroutineStart.LAZY) {
            delay(ttl)
            expireSnapshotIfCurrent(expectedEpoch, scanToken, snapshot.snapshotId, timerJob)
        }

        var jobsToCancel: List<Job> = emptyList()
        var committed = false
        internal.update { current ->
            val stillValid = !current.closed &&
                current.lifecycleEpoch == expectedEpoch &&
                current.activeScanToken == scanToken &&
                isBindingActive() &&
                !isUpgradeQuiesced() &&
                isAuthorized() &&
                currentHeadOrNull()?.revertClock == expectedRevertClock
            if (!stillValid) {
                committed = false
                jobsToCancel = emptyList()
                return@update current
            }
            committed = true
            jobsToCancel = listOfNotNull(current.activeReadJob, current.expiryJob)
            current.copy(
                stateRevertClock = expectedRevertClock,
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

        if (!committed) {
            timerJob.cancel()
            return ContextCurrentSourcesScanOutcome.Superseded
        }
        jobsToCancel.forEach { it.cancel() }
        timerJob.start()
        return ContextCurrentSourcesScanOutcome.Ready(snapshot)
    }

    private fun handleScanFailure(
        expectedEpoch: Long,
        scanToken: Long,
        selfJob: Job,
        failure: Throwable,
    ): ContextCurrentSourcesScanOutcome {
        val current = internal.value
        if (current.closed || !isBindingActive() ||
            current.lifecycleEpoch != expectedEpoch || current.activeScanToken != scanToken
        ) {
            return ContextCurrentSourcesScanOutcome.Superseded
        }
        val code = failure.toCurrentSourcesFailure()
        if (code == ContextCurrentSourcesFailure.Unauthenticated) {
            clearAll(
                nextScan = ContextCurrentSourcesScanState.Failed(code),
                nextHover = ContextCurrentSourcesHoverState.Idle,
                markClosed = false,
            )
            onAuthExpired(failure)
            return ContextCurrentSourcesScanOutcome.Failed(code)
        }
        if (code == ContextCurrentSourcesFailure.UpgradeRequired) {
            clearAll(
                nextScan = ContextCurrentSourcesScanState.Failed(code),
                nextHover = ContextCurrentSourcesHoverState.Idle,
                markClosed = false,
            )
            onUpgradeRequired(failure)
            return ContextCurrentSourcesScanOutcome.Failed(code)
        }
        val committed = commitScanTerminalState(
            expectedEpoch = expectedEpoch,
            scanToken = scanToken,
            selfJob = selfJob,
            nextScan = ContextCurrentSourcesScanState.Failed(code),
        )
        return if (committed) ContextCurrentSourcesScanOutcome.Failed(code)
        else ContextCurrentSourcesScanOutcome.Superseded
    }

    private fun commitScanTerminalState(
        expectedEpoch: Long,
        scanToken: Long,
        selfJob: Job,
        nextScan: ContextCurrentSourcesScanState,
    ): Boolean {
        var committed = false
        internal.update { current ->
            if (current.closed || current.lifecycleEpoch != expectedEpoch || current.activeScanToken != scanToken) {
                committed = false
                return@update current
            }
            committed = true
            current.copy(
                activeScanJob = if (current.activeScanJob === selfJob) null else current.activeScanJob,
                publicState = current.publicState.copy(
                    scan = nextScan,
                    hover = ContextCurrentSourcesHoverState.Idle,
                ),
            )
        }
        return committed
    }

    private fun tryResolveReadLocally(
        index: Int,
        block: Int?,
    ): ContextCurrentSourcesReadOutcome? {
        if (internal.value.closed || !isBindingActive()) {
            if (!isBindingActive()) close()
            return ContextCurrentSourcesReadOutcome.Superseded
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
        val startNow = now()
        internal.update { current ->
            val live = current.publicState.activeSnapshot
            val canStart = !current.closed &&
                live != null &&
                live.snapshotId == currentSnapshot.snapshotId &&
                !live.isExpired(startNow) &&
                isBindingActive() &&
                !isUpgradeQuiesced() &&
                isAuthorized() &&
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
            return handleReadFailure(expectedEpoch, readToken, expectedSnapshot.snapshotId, selfJob, failure)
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
        if (isUpgradeQuiesced()) {
            onUpgradeRequired()
            return ContextCurrentSourcesReadOutcome.Failed(ContextCurrentSourcesFailure.UpgradeRequired)
        }
        if (!isAuthorized()) {
            onAuthorizationLost(ContextCurrentSourcesFailure.Unauthenticated)
            return ContextCurrentSourcesReadOutcome.Failed(ContextCurrentSourcesFailure.Unauthenticated)
        }
        val latestClock = currentHeadOrNull()?.revertClock
        if (latestClock == null || latestClock != expectedSnapshot.observedHead.revertClock) {
            if (latestClock != null) onGenerationChanged(latestClock)
            return ContextCurrentSourcesReadOutcome.Failed(ContextCurrentSourcesFailure.RevertClockMismatch)
        }
        if (expectedSnapshot.isExpired(now())) {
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
        expectedSnapshotId: ContextSourcesSnapshotId,
        selfJob: Job,
        failure: Throwable,
    ): ContextCurrentSourcesReadOutcome {
        val current = internal.value
        if (current.closed || !isBindingActive() ||
            current.lifecycleEpoch != expectedEpoch ||
            current.activeReadToken != readToken ||
            current.publicState.activeSnapshot?.snapshotId != expectedSnapshotId
        ) {
            return ContextCurrentSourcesReadOutcome.Superseded
        }
        val code = failure.toCurrentSourcesFailure()
        if (code.clearsEntireSourcesState()) {
            clearAll(
                nextScan = ContextCurrentSourcesScanState.Failed(code),
                nextHover = ContextCurrentSourcesHoverState.Failed(code),
                markClosed = false,
            )
            if (code == ContextCurrentSourcesFailure.Unauthenticated) onAuthExpired(failure)
            if (code == ContextCurrentSourcesFailure.UpgradeRequired) onUpgradeRequired(failure)
            return ContextCurrentSourcesReadOutcome.Failed(code)
        }
        val committed = commitReadHoverState(
            expectedEpoch = expectedEpoch,
            readToken = readToken,
            expectedSnapshotId = expectedSnapshotId,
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
        val commitNow = now()
        internal.update { current ->
            val live = current.publicState.activeSnapshot
            val stillCurrent = !current.closed &&
                current.lifecycleEpoch == expectedEpoch &&
                current.activeReadToken == readToken &&
                live != null &&
                live.snapshotId == expectedSnapshotId &&
                !live.isExpired(commitNow) &&
                isBindingActive() &&
                !isUpgradeQuiesced() &&
                isAuthorized() &&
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
            current.copy(
                stateRevertClock = null,
                activeScanToken = current.activeScanToken + 1L,
                activeScanJob = null,
                publicState = if (current.publicState.scan is ContextCurrentSourcesScanState.Scanning) {
                    current.publicState.copy(
                        scan = ContextCurrentSourcesScanState.Idle,
                        hover = ContextCurrentSourcesHoverState.Idle,
                    )
                } else {
                    current.publicState
                },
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

    private fun clearAll(
        nextScan: ContextCurrentSourcesScanState,
        nextHover: ContextCurrentSourcesHoverState,
        markClosed: Boolean,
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
            current.copy(
                closed = closed,
                lifecycleEpoch = current.lifecycleEpoch + 1L,
                stateRevertClock = null,
                activeScanToken = current.activeScanToken + 1L,
                activeScanJob = null,
                activeReadToken = current.activeReadToken + 1L,
                activeReadJob = null,
                expiryJob = null,
                publicState = ContextCurrentSourcesState(
                    scan = if (closed) ContextCurrentSourcesScanState.Idle else nextScan,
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

private fun ContextCurrentSourcesFailure.clearsEntireSourcesState(): Boolean = when (this) {
    ContextCurrentSourcesFailure.Unauthenticated,
    ContextCurrentSourcesFailure.UpgradeRequired,
    ContextCurrentSourcesFailure.Forbidden,
    ContextCurrentSourcesFailure.RevertClockMismatch,
    ContextCurrentSourcesFailure.TargetNotFound,
    ContextCurrentSourcesFailure.AgentNotInitialized,
    -> true
    ContextCurrentSourcesFailure.SourceUnavailable,
    ContextCurrentSourcesFailure.Busy,
    ContextCurrentSourcesFailure.Timeout,
    ContextCurrentSourcesFailure.Unavailable,
    ContextCurrentSourcesFailure.InvalidRequest,
    ContextCurrentSourcesFailure.ProtocolMismatch,
    ContextCurrentSourcesFailure.Unexpected,
    -> false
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
        ContextCurrentSourcesFailure.SourceUnavailable
    hasBusinessErrorCode(BusinessErrorCode.BUSY) || hasBusinessErrorCode(BusinessErrorCode.RATE_LIMITED) ->
        ContextCurrentSourcesFailure.Busy
    hasBusinessErrorCode(BusinessErrorCode.DEADLINE_EXCEEDED) ->
        ContextCurrentSourcesFailure.Timeout
    hasBusinessErrorCode(BusinessErrorCode.INVALID_REQUEST) ->
        ContextCurrentSourcesFailure.InvalidRequest
    this is BusinessTransportUnavailable ||
        hasBusinessErrorCode(BusinessErrorCode.UNAVAILABLE) ||
        findBusinessCall()?.let { it.failure == BusinessCallFailure.Transient || it.cause is BusinessTransportUnavailable } == true ->
        ContextCurrentSourcesFailure.Unavailable
    else -> ContextCurrentSourcesFailure.Unexpected
}
