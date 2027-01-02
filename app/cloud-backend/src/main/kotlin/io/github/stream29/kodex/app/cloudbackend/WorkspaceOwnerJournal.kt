package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentsession.BackendStopping
import io.github.stream29.kodex.agentsession.postgres.AcpResourceInvalidation
import io.github.stream29.kodex.agentsession.postgres.ResourceCoverageRebuildSignal
import io.github.stream29.kodex.agentturn.contract.LiveBaselineMode
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentWatermark
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionOwner
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionResyncReason
import io.github.stream29.kodex.app.sessioncatalog.contract.ResourceWatermark
import io.github.stream29.kodex.identity.ResourceKind
import io.github.stream29.kodex.identity.UserContext
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Narrow callback handling independent tenant ACP resource coverage rebuilds (`h_resource` only,
 * §2.6, §4.2) without conflating them with personal 8-lane `H_agent` baseline or Resync state.
 *
 * Implementations must return `true` strictly after resource coverage rebuild is genuinely confirmed
 * and `false` to defer while retaining the rebuild obligation in [TenantResourceLane].
 */
internal fun interface WorkspaceResourceCoverageRebuildHandler {
    suspend fun onRebuildResourceCoverage(signal: ResourceCoverageRebuildSignal): Boolean
}

/**
 * Unique instance-level mount identity binding a single [WorkspaceOwnerObserver] /
 * [WorkspaceOwnerJournal] instance to its orthogonal resource-rebuild and publish slot (§2.6, §4.2).
 *
 * Distinguishes successive observer mounts for the same [owner] across rebind/teardown races so
 * stale rebuild tickets from a superseded or revoked mount can never publish into or corrupt a
 * successor mount.
 */
internal data class WorkspaceOwnerResourceMountIdentity(
    val owner: ProjectionOwner,
    val mountId: String,
) {
    init {
        require(mountId.isNotBlank()) { "WorkspaceOwnerResourceMountIdentity.mountId must not be blank." }
    }

    companion object {
        fun newFor(owner: ProjectionOwner): WorkspaceOwnerResourceMountIdentity =
            WorkspaceOwnerResourceMountIdentity(
                owner = owner,
                mountId = UUID.randomUUID().toString(),
            )
    }
}

/**
 * Non-blocking liveness anchor shared strictly between one mounted [WorkspaceOwnerObserver] attempt
 * and its [WorkspaceOwnerJournal] so `revoke()`, `close()`, or open-time rollback invalidates
 * resource delivery and rebuild confirmation immediately without acquiring callback locks.
 */
internal class WorkspaceOwnerMountAnchor(
    val owner: ProjectionOwner,
    val mountedCaller: UserContext,
    val mountIdentity: WorkspaceOwnerResourceMountIdentity = WorkspaceOwnerResourceMountIdentity.newFor(owner),
) {
    init {
        require(mountedCaller.tenantId == owner.tenantId && mountedCaller.userId == owner.ownerUserId) {
            "WorkspaceOwnerMountAnchor mountedCaller ($mountedCaller) must match owner ($owner)."
        }
        require(mountIdentity.owner == owner) {
            "WorkspaceOwnerMountAnchor mountIdentity.owner (${mountIdentity.owner}) must match owner ($owner)."
        }
    }

    private val revokedOrClosed = AtomicBoolean(false)

    fun isActive(): Boolean = !revokedOrClosed.get()

    fun markRevokedOrClosed() {
        revokedOrClosed.set(true)
    }
}

/** Fail-closed reason why [WorkspaceOwnerResourcePublishSlot.publishRebuiltResource] rejected publication. */
internal enum class WorkspaceResourcePublishRejectReason {
    MountInactiveOrRevoked,
    JournalClosed,
    OwnerMismatch,
    TenantMismatch,
    InvalidInvalidation,
    WatermarkRegression,
    ReplayRingRejected,
    ReplayBudgetExceeded,
}

/**
 * Result of attempting controlled orthogonal resource publication through one mounted
 * [WorkspaceOwnerJournal]'s [WorkspaceOwnerResourcePublishSlot] (§2.6, §4.2, U14).
 */
internal sealed interface WorkspaceResourcePublishResult {
    /**
     * Orthogonal `h_resource` rebuild was confirmed on this exact mounted journal at
     * [confirmedWatermark] without modifying personal 8-lane `H_agent` or `ActiveSet`.
     */
    data class Published(
        val owner: ProjectionOwner,
        val mountIdentity: WorkspaceOwnerResourceMountIdentity,
        val confirmedWatermark: ResourceWatermark,
        val emittedInvalidation: Boolean,
    ) : WorkspaceResourcePublishResult

    /** Publication rejected fail-closed; caller must not confirm or advance `h_resource` tickets. */
    data class Rejected(
        val owner: ProjectionOwner,
        val mountIdentity: WorkspaceOwnerResourceMountIdentity,
        val reason: WorkspaceResourcePublishRejectReason,
    ) : WorkspaceResourcePublishResult
}

/**
 * Controlled orthogonal resource publication slot anchored strictly to one live
 * [WorkspaceOwnerJournal] instance and its [mountIdentity] (§2.6, §4.2, U14).
 *
 * Never mutates personal `H_agent`, personal baselines, or `ActiveSet`, never calls back into
 * [TenantResourceLane] or observer teardown, and rejects any publication once the mounted
 * observer/journal is revoked, closed, or regressed.
 */
internal interface WorkspaceOwnerResourcePublishSlot {
    val owner: ProjectionOwner
    val mountIdentity: WorkspaceOwnerResourceMountIdentity
    val isMountActive: Boolean

    fun lastPublishedWatermark(): ResourceWatermark?

    suspend fun publishRebuiltResource(
        rebuiltWatermark: ResourceWatermark,
        invalidation: AcpResourceInvalidation?,
    ): WorkspaceResourcePublishResult
}

/**
 * Principal- and mount-anchored rebuild context passed by [WorkspaceOwnerJournal.onRebuildResourceCoverage]
 * to [WorkspaceAnchoredResourceRebuildHandler] without altering outer U12 signatures (§2.6, §4.2, U14).
 */
internal class WorkspaceOwnerResourceRebuildContext(
    val owner: ProjectionOwner,
    val mountedCaller: UserContext?,
    val mountIdentity: WorkspaceOwnerResourceMountIdentity,
    val publishSlot: WorkspaceOwnerResourcePublishSlot,
    private val mountActiveCheck: () -> Boolean,
) {
    init {
        require(mountIdentity.owner == owner) {
            "WorkspaceOwnerResourceRebuildContext mountIdentity.owner (${mountIdentity.owner}) != owner ($owner)."
        }
        require(publishSlot.owner == owner && publishSlot.mountIdentity == mountIdentity) {
            "WorkspaceOwnerResourceRebuildContext publishSlot must match exact owner ($owner) and mountIdentity ($mountIdentity)."
        }
        if (mountedCaller != null) {
            require(mountedCaller.tenantId == owner.tenantId && mountedCaller.userId == owner.ownerUserId) {
                "WorkspaceOwnerResourceRebuildContext mountedCaller ($mountedCaller) != owner ($owner)."
            }
        }
    }

    val isMountActive: Boolean
        get() = mountActiveCheck() && publishSlot.isMountActive
}

/**
 * Principal- and instance-anchored extension of [WorkspaceResourceCoverageRebuildHandler] that
 * preserves all outer U12 signatures while providing exact [owner], optional [mountedCaller],
 * [mountIdentity], and controlled [WorkspaceOwnerResourcePublishSlot] (§2.6, §4.2, U14).
 *
 * Unanchored fallback invocations without context fail closed (`false`).
 */
internal interface WorkspaceAnchoredResourceRebuildHandler : WorkspaceResourceCoverageRebuildHandler {
    suspend fun onRebuildResourceCoverage(
        context: WorkspaceOwnerResourceRebuildContext,
        signal: ResourceCoverageRebuildSignal,
    ): Boolean

    override suspend fun onRebuildResourceCoverage(signal: ResourceCoverageRebuildSignal): Boolean = false
}

/**
 * Non-blocking canonical journal event emitted in strict stream order after [WorkspaceOwnerJournal]
 * commits a baseline, generation replacement, single canonical delta, personal Resync, or orthogonal
 * resource principal-unavailability notice (§4.2–4.3, §3.5).
 */
internal sealed interface WorkspaceOwnerJournalEvent<out A, out F> {
    /** Fresh baseline installed at [installed.baseCursor] (excluded from ring); prior stream if any is superseded. */
    data class BaselineInstalled(
        val owner: ProjectionOwner,
        val installed: OwnerReplayBaselineInstalled,
        val snapshot: JointOwnerSnapshot,
    ) : WorkspaceOwnerJournalEvent<Nothing, Nothing>

    /**
     * §3.5 `LiveBaselineMode.Replace` boundary rotated streams: downstreams on [installed.previousStreamId]
     * must revoke old-generation continuity and rebuild from [installed.baseCursor] (`Replace`).
     */
    data class GenerationReplaced(
        val owner: ProjectionOwner,
        val installed: OwnerReplayBaselineInstalled,
        val snapshot: JointOwnerSnapshot,
    ) : WorkspaceOwnerJournalEvent<Nothing, Nothing>

    /** One immutable canonical delta entry appended at its unique `(streamId, offset)` with exact encoded bytes. */
    data class DeltaAppended<out A, out F>(
        val entry: CanonicalWorkspaceReplayEntry<A, F>,
    ) : WorkspaceOwnerJournalEvent<A, F>

    /** Explicit personal Resync recorded without advancing `H_agent` or cursor; prior stream continuity is revoked. */
    data class PersonalResynced(
        val owner: ProjectionOwner,
        val reason: ProjectionResyncReason,
        val signal: JointResyncSignal?,
        val previousStreamId: String?,
    ) : WorkspaceOwnerJournalEvent<Nothing, Nothing>

    /** Independent tenant resource verification reported principal/tenant unavailable; personal `H_agent` untouched. */
    data class ResourcePrincipalUnavailable(
        val owner: ProjectionOwner,
        val reason: ResourcePrincipalUnavailableReason,
    ) : WorkspaceOwnerJournalEvent<Nothing, Nothing>
}

/**
 * Strictly non-blocking downstream notification sink invoked outside internal state and replay
 * budget locks (never suspending upstream consumption on slow downstreams, §4.2).
 */
internal fun interface WorkspaceOwnerJournalListener<in A, in F> {
    fun onEvent(event: WorkspaceOwnerJournalEvent<A, F>)
}

/**
 * Fail-closed exception thrown from [TenantResourceSubscriber.onAcpInvalidated] when an ACP
 * resource invalidation cannot be appended to the canonical stream (e.g., no active baseline,
 * pending Resync, closed journal, or byte/offset budget overflow), ensuring [TenantResourceLane]
 * aborts its `ResourceAdvanceTicket` and never advances past an un-emitted invalidation (§2.6, §4.2).
 */
internal class WorkspaceResourceDeliveryRejectedException(
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

/**
 * Atomic baseline cut captured at the exact same cut point as [OwnerWorkspaceReplayRing]'s committed
 * tail cursor so newly attaching subscribers can build a complete `ActiveSet` snapshot via
 * [WorkspaceBaselinePlanner.buildFromOwnerSnapshot] without reading unconfirmed cursors (§4.2–4.3).
 */
internal sealed interface WorkspaceOwnerBaselineCut {
    /** Active confirmed baseline and complete `ActiveSet` aligned strictly to [cutCursor]. */
    data class Ready(
        val owner: ProjectionOwner,
        val cutCursor: OwnerReplayCursor,
        val baselineCursor: OwnerReplayCursor,
        val snapshot: JointOwnerSnapshot,
        val liveBaselineMode: LiveBaselineMode,
    ) : WorkspaceOwnerBaselineCut {
        val watermark: AgentWatermark
            get() = checkNotNull(snapshot.watermark) {
                "WorkspaceOwnerBaselineCut.Ready requires a confirmed watermark."
            }

        val generation: LiveObservationGeneration
            get() = checkNotNull(snapshot.generation) {
                "WorkspaceOwnerBaselineCut.Ready requires a confirmed live generation."
            }
    }

    /** Personal stream is blocked on an explicit Resync until a fresh baseline is incorporated. */
    data class PendingResync(
        val owner: ProjectionOwner,
        val reason: ProjectionResyncReason,
    ) : WorkspaceOwnerBaselineCut

    /** No valid personal baseline has been incorporated yet. */
    data class NoActiveBaseline(
        val owner: ProjectionOwner,
    ) : WorkspaceOwnerBaselineCut

    /** Journal has been closed and reclaimed. */
    data class Closed(
        val owner: ProjectionOwner,
    ) : WorkspaceOwnerBaselineCut
}

/** Read-only diagnostics snapshot of [WorkspaceOwnerJournal] paired with its underlying replay ring. */
internal data class WorkspaceOwnerJournalSnapshot(
    val owner: ProjectionOwner,
    val closed: Boolean,
    val baselineCursor: OwnerReplayCursor?,
    val tailCursor: OwnerReplayCursor?,
    val liveBaselineMode: LiveBaselineMode?,
    val ownerSnapshot: JointOwnerSnapshot,
    val ringSnapshot: OwnerReplayRingSnapshot,
)

/**
 * Single-owner U12 canonical incorporation journal bridging U11 [JointProjectionIncorporationSink]
 * (`H_agent` + live `ActiveSet`) and orthogonal [TenantResourceSubscriber] (`h_resource` ACP
 * invalidations) into one exclusive [OwnerWorkspaceReplayRing] (§4.2–4.3, §3.3, §3.5).
 *
 * Invariants:
 * - Serializes all ring-mutating incorporations (initial baseline, generation replacement, same-gen
 *   `D/L` deltas, ACP resource invalidations, explicit personal Resync) per owner so every
 *   `(streamId, offset)` holds one unique immutable payload encoded once via [WorkspaceDeltaEncoder]
 *   and listeners receive events in strict monotonic offset order without blocking on slow clients.
 * - Captures confirmed baseline snapshots strictly from U11's already-aligned incorporation inputs
 *   (never reading unconfirmed cursors), keeping [captureBaselineCut] and [planResume] aligned to
 *   the exact same committed tail cursor barrier.
 * - Fails closed without confirming on invalid owner, closed state, encoder failure, generation
 *   mismatch, or watermark discontinuity; on §3.5 `LiveBaselineMode.Replace`, rotates the stream
 *   and revokes prior-generation continuity without inserting the baseline into the ring; on byte
 *   budget overflow, never truncates and emits explicit [ProjectionResyncReason.DeltaBudgetExceeded].
 * - Keeps orthogonal tenant resource coverage rebuilds (`onRebuildResourceCoverage`) and resource
 *   principal unavailability (`onPrincipalUnavailable`) strictly separated from personal `H_agent`
 *   state and never blocks personal consumption on resource rebuilds.
 */
internal class WorkspaceOwnerJournal<A, F>(
    val owner: ProjectionOwner,
    budget: WorkspaceReplayBudget,
    encoder: WorkspaceDeltaEncoder<A, F>,
    private val resourceCoverageRebuildHandler: WorkspaceResourceCoverageRebuildHandler,
    private val listener: WorkspaceOwnerJournalListener<A, F>? = null,
    ringConfig: OwnerReplayRingConfig = OwnerReplayRingConfig(),
    streamIdGenerator: () -> String = { UUID.randomUUID().toString() },
    val mountedCaller: UserContext? = null,
    val mountIdentity: WorkspaceOwnerResourceMountIdentity = WorkspaceOwnerResourceMountIdentity.newFor(owner),
    private val mountActiveGate: () -> Boolean = { true },
) : JointProjectionIncorporationSink<A>, TenantResourceSubscriber, AutoCloseable {
    init {
        require(mountIdentity.owner == owner) {
            "WorkspaceOwnerJournal mountIdentity.owner (${mountIdentity.owner}) must match owner ($owner)."
        }
        if (mountedCaller != null) {
            require(mountedCaller.tenantId == owner.tenantId && mountedCaller.userId == owner.ownerUserId) {
                "WorkspaceOwnerJournal mountedCaller ($mountedCaller) must match owner ($owner)."
            }
        }
    }

    private val ring: OwnerWorkspaceReplayRing<A, F> = budget.createOwnerRing(
        owner = owner,
        encoder = encoder,
        config = ringConfig,
        streamIdGenerator = streamIdGenerator,
    )
    private val serialMutex = Mutex()
    private val stateLock = Any()

    private var closed: Boolean = false
    private var baselineCursor: OwnerReplayCursor? = null
    private var tailCursor: OwnerReplayCursor? = null
    private var currentBaselineMode: LiveBaselineMode? = null
    private var confirmedSnapshot: JointOwnerSnapshot = emptyOwnerSnapshot(owner)
    private var publishedResourceWatermark: ResourceWatermark? = null

    val isClosed: Boolean
        get() = synchronized(stateLock) { closed }

    val isResourceMountActive: Boolean
        get() = !isClosed && mountActiveGate()

    /** Controlled orthogonal resource publication slot anchored strictly to this journal instance. */
    val resourcePublishSlot: WorkspaceOwnerResourcePublishSlot = object : WorkspaceOwnerResourcePublishSlot {
        override val owner: ProjectionOwner
            get() = this@WorkspaceOwnerJournal.owner

        override val mountIdentity: WorkspaceOwnerResourceMountIdentity
            get() = this@WorkspaceOwnerJournal.mountIdentity

        override val isMountActive: Boolean
            get() = this@WorkspaceOwnerJournal.isResourceMountActive

        override fun lastPublishedWatermark(): ResourceWatermark? =
            synchronized(stateLock) { if (closed) null else publishedResourceWatermark }

        override suspend fun publishRebuiltResource(
            rebuiltWatermark: ResourceWatermark,
            invalidation: AcpResourceInvalidation?,
        ): WorkspaceResourcePublishResult =
            publishRebuiltResourceInternal(rebuiltWatermark = rebuiltWatermark, invalidation = invalidation)
    }

    /**
     * Incorporates an `H_1`-aligned U11 [JointInitialBaseline] as a fresh baseline cut excluded from
     * the replay ring, rotating `streamId` and notifying attached listeners without blocking (§4.2–4.3).
     */
    override suspend fun incorporateInitialBaseline(
        baseline: JointInitialBaseline<A>,
    ): JointIncorporationResult {
        currentCoroutineContext().ensureActive()
        if (baseline.owner != owner) {
            return JointIncorporationResult.Failed(
                cause = IllegalArgumentException("Initial baseline owner ${baseline.owner} does not match journal owner $owner."),
                detail = "owner_mismatch",
            )
        }
        return serialMutex.withLock {
            currentCoroutineContext().ensureActive()
            if (isClosed) {
                return@withLock JointIncorporationResult.Failed(
                    cause = BackendStopping(),
                    detail = "journal_closed",
                )
            }
            val previousGeneration = synchronized(stateLock) { confirmedSnapshot.generation }
            val installed = try {
                ring.installBaseline(baseline)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                return@withLock JointIncorporationResult.Failed(
                    cause = failure,
                    detail = failure.message,
                )
            }
            val nextSnapshot = JointOwnerSnapshot(
                owner = owner,
                watermark = baseline.watermark,
                generation = baseline.generation,
                activeSet = baseline.activeSet,
                unconfirmedTurnAgentIds = baseline.unconfirmedTurnAgentIds,
                livePausedReason = null,
                pendingResyncReason = null,
            )
            val committed = synchronized(stateLock) {
                if (closed) {
                    false
                } else {
                    baselineCursor = installed.baseCursor
                    tailCursor = installed.baseCursor
                    currentBaselineMode = installed.baselineMode
                    confirmedSnapshot = nextSnapshot
                    true
                }
            }
            if (!committed) {
                return@withLock JointIncorporationResult.Failed(
                    cause = BackendStopping(),
                    detail = "journal_closed",
                )
            }
            val isGenerationReplacement = installed.baselineMode == LiveBaselineMode.Replace &&
                previousGeneration != null &&
                baseline.generation.sequence > previousGeneration.sequence
            val event = if (isGenerationReplacement) {
                WorkspaceOwnerJournalEvent.GenerationReplaced(
                    owner = owner,
                    installed = installed,
                    snapshot = nextSnapshot,
                )
            } else {
                WorkspaceOwnerJournalEvent.BaselineInstalled(
                    owner = owner,
                    installed = installed,
                    snapshot = nextSnapshot,
                )
            }
            notifyListener(event)
            JointIncorporationResult.Incorporated
        }
    }

    /**
     * Incorporates one atomic U11 [JointWorkspaceDelta]:
     * - For §3.5 `LiveBaselineMode.Replace` (`JointWorkspaceDelta.Aligned`), installs a replacement
     *   baseline (rotating `streamId`, reclaiming old-generation entries without entering the ring,
     *   and emitting [WorkspaceOwnerJournalEvent.GenerationReplaced] to revoke old continuity).
     * - For same-generation `LiveBaselineMode.Merge` (`Aligned` or `PureLive`), encodes once via
     *   [WorkspaceDeltaEncoder], appends at the next contiguous offset, updates the confirmed cut
     *   atomically, and notifies attached listeners non-blockingly.
     * - On byte/offset budget overflow, never truncates and never advances `H` or cursor; transitions
     *   to explicit Resync and returns [JointIncorporationResult.ResyncEmitted].
     */
    override suspend fun incorporateDelta(
        delta: JointWorkspaceDelta<A>,
    ): JointIncorporationResult {
        currentCoroutineContext().ensureActive()
        if (delta.owner != owner) {
            return JointIncorporationResult.Failed(
                cause = IllegalArgumentException("Personal delta owner ${delta.owner} does not match journal owner $owner."),
                detail = "owner_mismatch",
            )
        }
        return serialMutex.withLock {
            currentCoroutineContext().ensureActive()
            if (isClosed) {
                return@withLock JointIncorporationResult.Failed(
                    cause = BackendStopping(),
                    detail = "journal_closed",
                )
            }
            if (delta.baselineMode == LiveBaselineMode.Replace) {
                incorporateReplacementDeltaLocked(delta)
            } else {
                incorporateMergeDeltaLocked(delta)
            }
        }
    }

    /**
     * Incorporates an explicit personal Resync without advancing `H_agent` or cursor, reclaiming
     * retained ring entries and revoking active stream continuity (§4.2–4.3).
     */
    override suspend fun incorporateResync(
        signal: JointResyncSignal,
    ): JointResyncIncorporationResult {
        currentCoroutineContext().ensureActive()
        if (signal.scope.owner != owner) {
            return JointResyncIncorporationResult.Failed(
                cause = IllegalArgumentException("Resync owner ${signal.scope.owner} does not match journal owner $owner."),
                detail = "owner_mismatch",
            )
        }
        return serialMutex.withLock {
            currentCoroutineContext().ensureActive()
            val previousStreamId = synchronized(stateLock) {
                if (closed) {
                    return@withLock JointResyncIncorporationResult.Failed(
                        cause = BackendStopping(),
                        detail = "journal_closed",
                    )
                }
                baselineCursor?.streamId
            }
            ring.recordResync(signal.reason)
            val committed = synchronized(stateLock) {
                if (closed) {
                    false
                } else {
                    baselineCursor = null
                    tailCursor = null
                    currentBaselineMode = null
                    confirmedSnapshot = confirmedSnapshot.copy(pendingResyncReason = signal.reason)
                    true
                }
            }
            if (!committed) {
                return@withLock JointResyncIncorporationResult.Failed(
                    cause = BackendStopping(),
                    detail = "journal_closed",
                )
            }
            notifyListener(
                WorkspaceOwnerJournalEvent.PersonalResynced(
                    owner = owner,
                    reason = signal.reason,
                    signal = signal,
                    previousStreamId = previousStreamId,
                ),
            )
            JointResyncIncorporationResult.ResyncConfirmed
        }
    }

    /**
     * Incorporates one authorized ACP resource invalidation onto the active canonical stream without
     * modifying personal `H_agent` or `ActiveSet` (§2.6, §4.2).
     *
     * Throws [WorkspaceResourceDeliveryRejectedException] whenever the invalidation cannot be
     * appended canonically so [TenantResourceLane] aborts its advance ticket without advancing
     * `h_resource` past an undelivered invalidation.
     */
    override suspend fun onAcpInvalidated(invalidation: AcpResourceInvalidation) {
        currentCoroutineContext().ensureActive()
        require(invalidation.owner == owner) {
            "ACP resource invalidation owner ${invalidation.owner} does not match journal owner $owner."
        }
        if (!isResourceMountActive) {
            throw WorkspaceResourceDeliveryRejectedException(
                "WorkspaceOwnerJournal resource mount for $owner ($mountIdentity) is revoked or inactive.",
            )
        }
        serialMutex.withLock {
            currentCoroutineContext().ensureActive()
            if (isClosed) {
                throw WorkspaceResourceDeliveryRejectedException(
                    "WorkspaceOwnerJournal for $owner is closed.",
                )
            }
            if (!mountActiveGate()) {
                throw WorkspaceResourceDeliveryRejectedException(
                    "WorkspaceOwnerJournal resource mount for $owner ($mountIdentity) was revoked before commit.",
                )
            }
            val currentResourceWatermark = synchronized(stateLock) { publishedResourceWatermark }
            if (currentResourceWatermark != null && invalidation.currentWatermark < currentResourceWatermark) {
                throw WorkspaceResourceDeliveryRejectedException(
                    "Stale ACP resource invalidation (${invalidation.currentWatermark.position}) regressed behind " +
                        "published resource watermark (${currentResourceWatermark.position}) for $owner.",
                )
            }
            val appended = when (val result = ring.appendResourceInvalidation(invalidation)) {
                is OwnerReplayAppendResult.Appended -> result
                is OwnerReplayAppendResult.ResyncRequired ->
                    throw WorkspaceResourceDeliveryRejectedException(
                        "ACP resource invalidation exceeded replay budget (${result.reason}, " +
                            "bytes=${result.encodedBytes}, max=${result.maxAllowedBytes}) without truncation.",
                    )
                is OwnerReplayAppendResult.Rejected ->
                    throw WorkspaceResourceDeliveryRejectedException(
                        "ACP resource invalidation rejected by replay ring (${result.reason}); retaining h_resource cursor.",
                    )
            }
            val committed = synchronized(stateLock) {
                if (closed || !mountActiveGate()) {
                    false
                } else {
                    tailCursor = appended.entry.cursor
                    val existing = publishedResourceWatermark
                    if (existing == null || invalidation.currentWatermark > existing) {
                        publishedResourceWatermark = invalidation.currentWatermark
                    }
                    true
                }
            }
            if (!committed) {
                throw WorkspaceResourceDeliveryRejectedException(
                    "WorkspaceOwnerJournal for $owner closed during ACP resource invalidation commit.",
                )
            }
            notifyListener(WorkspaceOwnerJournalEvent.DeltaAppended(appended.entry))
        }
    }

    /**
     * Delegates orthogonal tenant resource coverage rebuilds (`h_resource` only) to
     * [resourceCoverageRebuildHandler] without acquiring [serialMutex], mutating personal `H_agent`,
     * or revoking personal stream continuity (§2.6, §4.2).
     */
    override suspend fun onRebuildResourceCoverage(signal: ResourceCoverageRebuildSignal): Boolean {
        currentCoroutineContext().ensureActive()
        if (signal.scope.tenantId != owner.tenantId) return false
        if (!isResourceMountActive) return false
        val context = WorkspaceOwnerResourceRebuildContext(
            owner = owner,
            mountedCaller = mountedCaller,
            mountIdentity = mountIdentity,
            publishSlot = resourcePublishSlot,
            mountActiveCheck = ::isResourceMountActive,
        )
        return when (val handler = resourceCoverageRebuildHandler) {
            is WorkspaceAnchoredResourceRebuildHandler ->
                handler.onRebuildResourceCoverage(context, signal)
            else ->
                handler.onRebuildResourceCoverage(signal)
        }
    }

    private suspend fun publishRebuiltResourceInternal(
        rebuiltWatermark: ResourceWatermark,
        invalidation: AcpResourceInvalidation?,
    ): WorkspaceResourcePublishResult {
        currentCoroutineContext().ensureActive()
        if (isClosed) {
            return WorkspaceResourcePublishResult.Rejected(
                owner = owner,
                mountIdentity = mountIdentity,
                reason = WorkspaceResourcePublishRejectReason.JournalClosed,
            )
        }
        if (!mountActiveGate()) {
            return WorkspaceResourcePublishResult.Rejected(
                owner = owner,
                mountIdentity = mountIdentity,
                reason = WorkspaceResourcePublishRejectReason.MountInactiveOrRevoked,
            )
        }
        if (invalidation != null) {
            if (invalidation.owner.tenantId != owner.tenantId) {
                return WorkspaceResourcePublishResult.Rejected(
                    owner = owner,
                    mountIdentity = mountIdentity,
                    reason = WorkspaceResourcePublishRejectReason.TenantMismatch,
                )
            }
            if (invalidation.owner != owner) {
                return WorkspaceResourcePublishResult.Rejected(
                    owner = owner,
                    mountIdentity = mountIdentity,
                    reason = WorkspaceResourcePublishRejectReason.OwnerMismatch,
                )
            }
            if (invalidation.resourceKind != ResourceKind.Acp ||
                invalidation.currentWatermark != rebuiltWatermark
            ) {
                return WorkspaceResourcePublishResult.Rejected(
                    owner = owner,
                    mountIdentity = mountIdentity,
                    reason = WorkspaceResourcePublishRejectReason.InvalidInvalidation,
                )
            }
        }

        return serialMutex.withLock {
            currentCoroutineContext().ensureActive()
            if (isClosed) {
                return@withLock WorkspaceResourcePublishResult.Rejected(
                    owner = owner,
                    mountIdentity = mountIdentity,
                    reason = WorkspaceResourcePublishRejectReason.JournalClosed,
                )
            }
            if (!mountActiveGate()) {
                return@withLock WorkspaceResourcePublishResult.Rejected(
                    owner = owner,
                    mountIdentity = mountIdentity,
                    reason = WorkspaceResourcePublishRejectReason.MountInactiveOrRevoked,
                )
            }
            val existingWatermark = synchronized(stateLock) {
                if (closed) null else publishedResourceWatermark
            }
            if (isClosed) {
                return@withLock WorkspaceResourcePublishResult.Rejected(
                    owner = owner,
                    mountIdentity = mountIdentity,
                    reason = WorkspaceResourcePublishRejectReason.JournalClosed,
                )
            }
            if (existingWatermark != null && rebuiltWatermark < existingWatermark) {
                return@withLock WorkspaceResourcePublishResult.Rejected(
                    owner = owner,
                    mountIdentity = mountIdentity,
                    reason = WorkspaceResourcePublishRejectReason.WatermarkRegression,
                )
            }
            if (invalidation == null) {
                val requiresInvalidation = if (existingWatermark == null) {
                    rebuiltWatermark > ResourceWatermark.Zero
                } else {
                    rebuiltWatermark > existingWatermark
                }
                if (requiresInvalidation) {
                    return@withLock WorkspaceResourcePublishResult.Rejected(
                        owner = owner,
                        mountIdentity = mountIdentity,
                        reason = WorkspaceResourcePublishRejectReason.InvalidInvalidation,
                    )
                }
                val committed = synchronized(stateLock) {
                    if (closed || !mountActiveGate()) {
                        false
                    } else {
                        val current = publishedResourceWatermark
                        if (current != null && rebuiltWatermark < current) {
                            false
                        } else {
                            publishedResourceWatermark = rebuiltWatermark
                            true
                        }
                    }
                }
                if (!committed) {
                    val reason = if (isClosed) {
                        WorkspaceResourcePublishRejectReason.JournalClosed
                    } else {
                        WorkspaceResourcePublishRejectReason.MountInactiveOrRevoked
                    }
                    return@withLock WorkspaceResourcePublishResult.Rejected(
                        owner = owner,
                        mountIdentity = mountIdentity,
                        reason = reason,
                    )
                }
                return@withLock WorkspaceResourcePublishResult.Published(
                    owner = owner,
                    mountIdentity = mountIdentity,
                    confirmedWatermark = rebuiltWatermark,
                    emittedInvalidation = false,
                )
            }
            if (existingWatermark != null &&
                (invalidation.currentWatermark <= existingWatermark || invalidation.previousWatermark < existingWatermark)
            ) {
                return@withLock WorkspaceResourcePublishResult.Rejected(
                    owner = owner,
                    mountIdentity = mountIdentity,
                    reason = WorkspaceResourcePublishRejectReason.WatermarkRegression,
                )
            }

            val appended = when (val result = ring.appendResourceInvalidation(invalidation)) {
                is OwnerReplayAppendResult.Appended -> result
                is OwnerReplayAppendResult.ResyncRequired ->
                    return@withLock WorkspaceResourcePublishResult.Rejected(
                        owner = owner,
                        mountIdentity = mountIdentity,
                        reason = WorkspaceResourcePublishRejectReason.ReplayBudgetExceeded,
                    )
                is OwnerReplayAppendResult.Rejected ->
                    return@withLock WorkspaceResourcePublishResult.Rejected(
                        owner = owner,
                        mountIdentity = mountIdentity,
                        reason = WorkspaceResourcePublishRejectReason.ReplayRingRejected,
                    )
            }
            val committed = synchronized(stateLock) {
                if (closed || !mountActiveGate()) {
                    false
                } else {
                    tailCursor = appended.entry.cursor
                    publishedResourceWatermark = rebuiltWatermark
                    true
                }
            }
            if (!committed) {
                val reason = if (isClosed) {
                    WorkspaceResourcePublishRejectReason.JournalClosed
                } else {
                    WorkspaceResourcePublishRejectReason.MountInactiveOrRevoked
                }
                return@withLock WorkspaceResourcePublishResult.Rejected(
                    owner = owner,
                    mountIdentity = mountIdentity,
                    reason = reason,
                )
            }
            notifyListener(WorkspaceOwnerJournalEvent.DeltaAppended(appended.entry))
            WorkspaceResourcePublishResult.Published(
                owner = owner,
                mountIdentity = mountIdentity,
                confirmedWatermark = rebuiltWatermark,
                emittedInvalidation = true,
            )
        }
    }

    /**
     * Forwards orthogonal tenant resource principal-unavailability notices without mutating personal
     * `H_agent` or fabricating ACP invalidations (§2.6).
     */
    override suspend fun onPrincipalUnavailable(
        owner: ProjectionOwner,
        reason: ResourcePrincipalUnavailableReason,
    ) {
        currentCoroutineContext().ensureActive()
        require(owner == this.owner) {
            "Resource principal-unavailable owner $owner does not match journal owner ${this.owner}."
        }
        if (isClosed) return
        notifyListener(WorkspaceOwnerJournalEvent.ResourcePrincipalUnavailable(owner = owner, reason = reason))
    }

    /** Records a live-observation pause flag on the confirmed baseline snapshot without mutating ring cursors. */
    fun recordLiveObservationPaused(reason: LiveObservationPauseReason) {
        synchronized(stateLock) {
            if (!closed && confirmedSnapshot.pendingResyncReason == null) {
                confirmedSnapshot = confirmedSnapshot.copy(livePausedReason = reason)
            }
        }
    }

    /** Clears a live-observation pause flag if [generation] matches the confirmed snapshot generation. */
    fun clearLiveObservationPaused(generation: LiveObservationGeneration) {
        synchronized(stateLock) {
            if (!closed && confirmedSnapshot.generation == generation && confirmedSnapshot.pendingResyncReason == null) {
                confirmedSnapshot = confirmedSnapshot.copy(livePausedReason = null)
            }
        }
    }

    /**
     * Captures the current confirmed `ActiveSet` baseline snapshot aligned strictly to the committed
     * tail cursor (`cutCursor == ring.tailCursor` at the exact cut instant, §4.2–4.3).
     */
    fun captureBaselineCut(): WorkspaceOwnerBaselineCut = synchronized(stateLock) {
        if (closed) {
            return@synchronized WorkspaceOwnerBaselineCut.Closed(owner)
        }
        val pendingResync = confirmedSnapshot.pendingResyncReason
        if (pendingResync != null) {
            return@synchronized WorkspaceOwnerBaselineCut.PendingResync(owner = owner, reason = pendingResync)
        }
        val activeBase = baselineCursor
        val activeTail = tailCursor
        val activeMode = currentBaselineMode
        val snapshot = confirmedSnapshot
        if (activeBase == null ||
            activeTail == null ||
            activeMode == null ||
            snapshot.requiresBaseline
        ) {
            return@synchronized WorkspaceOwnerBaselineCut.NoActiveBaseline(owner)
        }
        WorkspaceOwnerBaselineCut.Ready(
            owner = owner,
            cutCursor = activeTail,
            baselineCursor = activeBase,
            snapshot = snapshot,
            liveBaselineMode = activeMode,
        )
    }

    /**
     * Evaluates a raw `(streamId, offset)` resume request against the committed replay barrier,
     * rejecting malformed/negative cursors outright and never exposing uncommitted cursors (§4.3).
     */
    fun planResume(streamId: String, offset: Long): OwnerReplayResumePlan<A, F> {
        val cursor = validateReplayCursorOrNull(streamId, offset)
            ?: return OwnerReplayResumePlan.Rejected(OwnerReplayRejectReason.InvalidCursorFormat)
        return planResume(cursor)
    }

    /**
     * Evaluates a structurally valid [requestedCursor] against the committed replay barrier, never
     * exposing an offset ahead of the journal's committed tail cut (§4.3).
     */
    fun planResume(requestedCursor: OwnerReplayCursor): OwnerReplayResumePlan<A, F> {
        val barrier = synchronized(stateLock) {
            ResumeBarrier(
                closed = closed,
                tailCursor = tailCursor,
                snapshot = confirmedSnapshot,
            )
        }
        if (barrier.closed) {
            return OwnerReplayResumePlan.RebuildRequired(
                reason = OwnerReplayRebuildReason.NoActiveBaseline,
                resyncReason = ProjectionResyncReason.ReplayUnavailable,
            )
        }
        val rawPlan = ring.planResume(requestedCursor)
        if (rawPlan !is OwnerReplayResumePlan.Resumed) {
            return rawPlan
        }
        val pendingResync = barrier.snapshot.pendingResyncReason
        if (pendingResync != null) {
            return OwnerReplayResumePlan.RebuildRequired(
                reason = OwnerReplayRebuildReason.PendingResync(pendingResync),
                resyncReason = pendingResync,
            )
        }
        val committedTail = barrier.tailCursor
        val committedWatermark = barrier.snapshot.watermark
        val committedGeneration = barrier.snapshot.generation
        if (committedTail == null || committedWatermark == null || committedGeneration == null) {
            return OwnerReplayResumePlan.RebuildRequired(
                reason = OwnerReplayRebuildReason.NoActiveBaseline,
                resyncReason = ProjectionResyncReason.ReplayUnavailable,
            )
        }
        if (requestedCursor.streamId != committedTail.streamId) {
            return OwnerReplayResumePlan.RebuildRequired(
                reason = OwnerReplayRebuildReason.StreamMismatch,
                resyncReason = ProjectionResyncReason.ReplayUnavailable,
                currentTailCursor = committedTail,
            )
        }
        if (requestedCursor.offset > committedTail.offset) {
            return OwnerReplayResumePlan.Rejected(OwnerReplayRejectReason.FutureCursor)
        }
        if (rawPlan.tailCursor == committedTail) {
            return rawPlan
        }
        val visibleEntries = if (rawPlan.entries.isEmpty()) {
            emptyList()
        } else {
            rawPlan.entries.filter { it.offset <= committedTail.offset }
        }
        return OwnerReplayResumePlan.Resumed(
            requestedCursor = requestedCursor,
            tailCursor = committedTail,
            watermark = committedWatermark,
            generation = committedGeneration,
            entries = visibleEntries,
        )
    }

    fun snapshot(): WorkspaceOwnerJournalSnapshot {
        val ringSnap = ring.snapshot()
        return synchronized(stateLock) {
            WorkspaceOwnerJournalSnapshot(
                owner = owner,
                closed = closed,
                baselineCursor = baselineCursor,
                tailCursor = tailCursor,
                liveBaselineMode = currentBaselineMode,
                ownerSnapshot = confirmedSnapshot,
                ringSnapshot = ringSnap,
            )
        }
    }

    /**
     * Marks this journal closed and reclaims its exclusive [OwnerWorkspaceReplayRing] by object
     * identity (`===`) from [WorkspaceReplayBudget]. Idempotent and non-blocking.
     */
    override fun close() {
        synchronized(stateLock) {
            if (closed) return
            closed = true
            baselineCursor = null
            tailCursor = null
            currentBaselineMode = null
            confirmedSnapshot = emptyOwnerSnapshot(owner)
            publishedResourceWatermark = null
        }
        ring.close()
    }

    private fun incorporateReplacementDeltaLocked(
        delta: JointWorkspaceDelta<A>,
    ): JointIncorporationResult {
        val aligned = delta as? JointWorkspaceDelta.Aligned<A>
            ?: return JointIncorporationResult.Failed(
                cause = IllegalArgumentException("LiveBaselineMode.Replace requires JointWorkspaceDelta.Aligned."),
                detail = "invalid_replace_delta",
            )
        val installed = try {
            ring.installReplacementBaseline(aligned)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            return JointIncorporationResult.Failed(
                cause = failure,
                detail = failure.message,
            )
        }
        val nextSnapshot = JointOwnerSnapshot(
            owner = owner,
            watermark = aligned.range.newWatermark,
            generation = aligned.generation,
            activeSet = aligned.activeSet,
            unconfirmedTurnAgentIds = aligned.unconfirmedTurnAgentIds,
            livePausedReason = null,
            pendingResyncReason = null,
        )
        val committed = synchronized(stateLock) {
            if (closed) {
                false
            } else {
                baselineCursor = installed.baseCursor
                tailCursor = installed.baseCursor
                currentBaselineMode = LiveBaselineMode.Replace
                confirmedSnapshot = nextSnapshot
                true
            }
        }
        if (!committed) {
            return JointIncorporationResult.Failed(
                cause = BackendStopping(),
                detail = "journal_closed",
            )
        }
        notifyListener(
            WorkspaceOwnerJournalEvent.GenerationReplaced(
                owner = owner,
                installed = installed,
                snapshot = nextSnapshot,
            ),
        )
        return JointIncorporationResult.Incorporated
    }

    private fun incorporateMergeDeltaLocked(
        delta: JointWorkspaceDelta<A>,
    ): JointIncorporationResult {
        val previousStreamId = synchronized(stateLock) { baselineCursor?.streamId }
        val appendResult = try {
            ring.appendPersonalDelta(delta)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            return JointIncorporationResult.Failed(
                cause = failure,
                detail = failure.message,
            )
        }
        return when (appendResult) {
            is OwnerReplayAppendResult.Appended -> {
                val committed = synchronized(stateLock) {
                    if (closed) {
                        false
                    } else {
                        val nextLivePaused = if (delta is JointWorkspaceDelta.PureLive) {
                            null
                        } else {
                            confirmedSnapshot.livePausedReason
                        }
                        tailCursor = appendResult.entry.cursor
                        confirmedSnapshot = JointOwnerSnapshot(
                            owner = owner,
                            watermark = delta.range.newWatermark,
                            generation = delta.generation,
                            activeSet = delta.activeSet,
                            unconfirmedTurnAgentIds = delta.unconfirmedTurnAgentIds,
                            livePausedReason = nextLivePaused,
                            pendingResyncReason = null,
                        )
                        true
                    }
                }
                if (!committed) {
                    return JointIncorporationResult.Failed(
                        cause = BackendStopping(),
                        detail = "journal_closed",
                    )
                }
                notifyListener(WorkspaceOwnerJournalEvent.DeltaAppended(appendResult.entry))
                JointIncorporationResult.Incorporated
            }

            is OwnerReplayAppendResult.ResyncRequired -> {
                val committed = synchronized(stateLock) {
                    if (closed) {
                        false
                    } else {
                        baselineCursor = null
                        tailCursor = null
                        currentBaselineMode = null
                        confirmedSnapshot = confirmedSnapshot.copy(pendingResyncReason = appendResult.reason)
                        true
                    }
                }
                if (!committed) {
                    return JointIncorporationResult.Failed(
                        cause = BackendStopping(),
                        detail = "journal_closed",
                    )
                }
                notifyListener(
                    WorkspaceOwnerJournalEvent.PersonalResynced(
                        owner = owner,
                        reason = appendResult.reason,
                        signal = null,
                        previousStreamId = previousStreamId,
                    ),
                )
                JointIncorporationResult.ResyncEmitted(appendResult.reason)
            }

            is OwnerReplayAppendResult.Rejected -> {
                JointIncorporationResult.Failed(
                    cause = IllegalStateException(
                        "Owner replay ring rejected personal delta for owner=$owner: ${appendResult.reason}",
                    ),
                    detail = appendResult.reason.name,
                )
            }
        }
    }

    private fun notifyListener(event: WorkspaceOwnerJournalEvent<A, F>) {
        val target = listener ?: return
        try {
            target.onEvent(event)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            serverLogger.warn(failure.forDiagnosticLog()) {
                "WorkspaceOwnerJournal listener failed for ${event::class.simpleName} on owner=$owner."
            }
        }
    }

    private class ResumeBarrier(
        val closed: Boolean,
        val tailCursor: OwnerReplayCursor?,
        val snapshot: JointOwnerSnapshot,
    )
}

private fun emptyOwnerSnapshot(owner: ProjectionOwner): JointOwnerSnapshot = JointOwnerSnapshot(
    owner = owner,
    watermark = null,
    generation = null,
    activeSet = emptyMap(),
    unconfirmedTurnAgentIds = emptySet(),
    livePausedReason = null,
    pendingResyncReason = null,
)
