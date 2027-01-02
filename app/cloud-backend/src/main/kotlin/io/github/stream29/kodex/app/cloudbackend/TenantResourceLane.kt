package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentsession.BackendStopping
import io.github.stream29.kodex.agentsession.postgres.AcpResourceInvalidation
import io.github.stream29.kodex.agentsession.postgres.ResourceCoverageRebuildSignal
import io.github.stream29.kodex.agentsession.postgres.ResourceProjectionCursor
import io.github.stream29.kodex.agentsession.postgres.ResourceProjectionReader
import io.github.stream29.kodex.agentsession.postgres.TenantResourceDelivery
import io.github.stream29.kodex.agentsession.postgres.TenantResourcePollOutcome
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionJournalLimits
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionOwner
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionResyncReason
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionScope
import io.github.stream29.kodex.app.sessioncatalog.contract.ResourceLaneBounds
import io.github.stream29.kodex.app.sessioncatalog.contract.ResourceWatermark
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.utils.coroutines.CoroutineCloseable
import java.util.Collections
import java.util.IdentityHashMap
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Reason why a tenant resource subscriber failed authorization/existence verification in RR RO (§2.6). */
internal enum class ResourcePrincipalUnavailableReason {
    /** Subscriber user or tenant is missing, deleting, or role-drifted against the verified RR snapshot. */
    OwnerUnavailableOrRoleDrifted,

    /** Target tenant is missing or deleting (`deleting_at IS NOT NULL`). */
    TenantUnavailable,
}

/**
 * Per-registration downstream callback contract for [TenantResourceLane] (§2.6, §4.2, U11).
 *
 * Strictly scoped to independent ACP resource coverage (`h_resource`); implementations must never
 * advance or block personal 8-lane `H_agent` watermarks.
 */
internal interface TenantResourceSubscriber {
    /**
     * Incorporates an authorized ACP resource invalidation for this registration's verified owner.
     * Normal return confirms incorporation; throwing aborts the active `ResourceAdvanceTicket` and
     * propagates without advancing the lane cursor.
     */
    suspend fun onAcpInvalidated(invalidation: AcpResourceInvalidation)

    /**
     * Incorporates a resource-only coverage rebuild (`h_resource` only, never personal `H_agent`).
     * Returns `true` only once resource coverage rebuild is confirmed; returns `false` to defer
     * while retaining the rebuild obligation; throwing propagates without confirming cursor progress.
     */
    suspend fun onRebuildResourceCoverage(signal: ResourceCoverageRebuildSignal): Boolean

    /**
     * Notifies that this registration's principal or tenant failed RR verification; no ACP
     * invalidation is emitted and the registration retains its resource recheck obligation until
     * closed or explicitly rebuilt.
     */
    suspend fun onPrincipalUnavailable(
        owner: ProjectionOwner,
        reason: ResourcePrincipalUnavailableReason,
    )
}

/** Identity-scoped active subscription handle registered on a single [TenantResourceLane]. */
internal interface TenantResourceRegistration : CoroutineCloseable {
    val owner: ProjectionOwner
    val caller: UserContext
    val isActive: Boolean
    val hasPendingRecheckObligation: Boolean

    /**
     * Revokes strictly this registration instance by object identity (`===`). Idempotent: repeated
     * calls or closing a superseded handle never disturb another active registration for [owner].
     */
    fun revoke(): Boolean

    /**
     * Revokes this registration by identity and awaits completion of any in-flight callback already
     * executing for this handle (without cancelling other owners' delivery or deadlocking on self-close).
     */
    override suspend fun close()
}

/** Outcome of one serialized [TenantResourceLane.pollOnce] step for a single tenant (§2.6, U11). */
internal sealed interface TenantResourceLanePollResult {
    val tenantId: TenantId
    val confirmedWatermark: ResourceWatermark?
    val hasPendingRecheckObligations: Boolean

    data class NoSubscribers(
        override val tenantId: TenantId,
        override val confirmedWatermark: ResourceWatermark?,
        override val hasPendingRecheckObligations: Boolean = false,
    ) : TenantResourceLanePollResult

    data class NoChanges(
        override val tenantId: TenantId,
        val watermark: ResourceWatermark,
        val rebuiltOwners: Set<ProjectionOwner>,
        val deferredRebuildOwners: Set<ProjectionOwner>,
        override val hasPendingRecheckObligations: Boolean,
    ) : TenantResourceLanePollResult {
        override val confirmedWatermark: ResourceWatermark
            get() = watermark
    }

    data class AdvancedWithoutEvent(
        override val tenantId: TenantId,
        val previous: ResourceWatermark,
        val current: ResourceWatermark,
        val rebuiltOwners: Set<ProjectionOwner>,
        val deferredRebuildOwners: Set<ProjectionOwner>,
        override val hasPendingRecheckObligations: Boolean,
    ) : TenantResourceLanePollResult {
        override val confirmedWatermark: ResourceWatermark
            get() = current
    }

    data class Delivered(
        override val tenantId: TenantId,
        val previous: ResourceWatermark,
        val current: ResourceWatermark,
        val bounds: ResourceLaneBounds,
        val deliveredOwners: Set<ProjectionOwner>,
        val unavailableOwners: Set<ProjectionOwner>,
        val rebuiltOwners: Set<ProjectionOwner>,
        val deferredRebuildOwners: Set<ProjectionOwner>,
        override val hasPendingRecheckObligations: Boolean,
    ) : TenantResourceLanePollResult {
        override val confirmedWatermark: ResourceWatermark
            get() = current
    }

    data class Rebuilt(
        override val tenantId: TenantId,
        val watermark: ResourceWatermark,
        val rebuiltOwners: Set<ProjectionOwner>,
        override val hasPendingRecheckObligations: Boolean,
    ) : TenantResourceLanePollResult {
        override val confirmedWatermark: ResourceWatermark
            get() = watermark
    }

    data class RebuildPending(
        override val tenantId: TenantId,
        val signal: ResourceCoverageRebuildSignal,
        override val confirmedWatermark: ResourceWatermark?,
        val rebuiltOwners: Set<ProjectionOwner>,
        val deferredRebuildOwners: Set<ProjectionOwner>,
        override val hasPendingRecheckObligations: Boolean,
    ) : TenantResourceLanePollResult

    data class TenantUnavailable(
        override val tenantId: TenantId,
        override val confirmedWatermark: ResourceWatermark?,
        val notifiedOwners: Set<ProjectionOwner>,
        override val hasPendingRecheckObligations: Boolean,
    ) : TenantResourceLanePollResult
}

/**
 * Single-tenant serialized consumer and authorized dispatcher over [ResourceProjectionReader.pollForTenant]
 * and its independent [ResourceProjectionCursor] (`h_resource`, §2.6, §4.2, U11).
 *
 * Invariants:
 * - Serializes consumption strictly per tenant via [consumeMutex] while delegating two-phase
 *   progress confirmation exclusively to [ResourceProjectionReader.pollForTenant]'s
 *   `ResourceAdvanceTicket` and rebuild confirmation logic.
 * - Never reads, waits on, or advances personal 8-lane `H_agent` watermarks.
 * - Delivers [AcpResourceInvalidation] ONLY to registrations still active by exact object identity
 *   (`===`), matching the exact `UserContext` verified in the RR RO snapshot, and matched in
 *   `delivery.affectedOwners`; unaffected, unauthorized, revoked, role-drifted, and mid-poll
 *   registrations never receive ACP invalidations.
 * - Retains resource-only recheck/rebuild obligations across revocation/role drift, concurrent
 *   registration changes, unregistration races, and resource lane discontinuity/corruption until
 *   explicitly confirmed rebuilt or closed.
 * - Never swallows downstream incorporation or storage failures; exceptions abort unconfirmed
 *   cursor advances and propagate directly to the caller.
 */
internal class TenantResourceLane(
    val tenantId: TenantId,
    private val reader: ResourceProjectionReader,
    initialWatermark: ResourceWatermark? = null,
) : CoroutineCloseable {
    val scope: ProjectionScope.TenantResource = ProjectionScope.TenantResource(tenantId)

    private val cursor: ResourceProjectionCursor = ResourceProjectionCursor(
        scope = scope,
        owner = null,
        initialWatermark = initialWatermark,
    )
    private val consumeMutex: Mutex = Mutex()
    private val stateLock: Any = Any()
    private val owners: LinkedHashMap<ProjectionOwner, OwnerEntry> = LinkedHashMap()
    private val activeCallbackHandles: MutableSet<RegistrationHandle> =
        Collections.newSetFromMap(IdentityHashMap())
    private var pollInFlight: Boolean = false
    private var pendingLaneRebuildReason: ProjectionResyncReason? = null
    private var closed: Boolean = false

    val confirmedWatermark: ResourceWatermark?
        get() = cursor.confirmedWatermark

    val rebuildRequired: Boolean
        get() = synchronized(stateLock) { pendingLaneRebuildReason != null } || cursor.rebuildRequired

    val isClosed: Boolean
        get() = synchronized(stateLock) { closed }

    val hasPendingRecheckObligations: Boolean
        get() = synchronized(stateLock) { hasPendingRecheckLocked() }

    fun registeredOwners(): Set<ProjectionOwner> = synchronized(stateLock) {
        if (owners.isEmpty()) emptySet() else LinkedHashSet(owners.keys)
    }

    fun hasSubscribers(): Boolean = synchronized(stateLock) { owners.isNotEmpty() }

    /**
     * Registers a same-tenant subscriber and returns an identity-scoped [TenantResourceRegistration].
     *
     * Registrations arriving while a [pollOnce] step is in flight (or with [requiresInitialRecheck]
     * set) retain a resource recheck obligation so changes in the missed window are never skipped.
     * Role changes against existing handles for the same owner mark mismatched-role handles for
     * resource recheck rather than conflating distinct authorizations.
     *
     * @throws IllegalArgumentException if [caller.tenantId] does not match [tenantId].
     * @throws BackendStopping if this lane has already been closed.
     */
    fun register(
        caller: UserContext,
        subscriber: TenantResourceSubscriber,
        requiresInitialRecheck: Boolean = false,
    ): TenantResourceRegistration {
        require(caller.tenantId == tenantId) {
            "TenantResourceLane($tenantId) cannot register subscriber from tenant ${caller.tenantId}."
        }
        val owner = ProjectionOwner(tenantId = caller.tenantId, ownerUserId = caller.userId)
        return synchronized(stateLock) {
            if (closed) {
                throw BackendStopping()
            }
            val entry = owners.getOrPut(owner) { OwnerEntry() }
            val handle = RegistrationHandle(lane = this, owner = owner, caller = caller, subscriber = subscriber)
            if (pollInFlight || requiresInitialRecheck) {
                markHandlePendingRecheckLocked(handle, ProjectionResyncReason.LaneDiscontinuity)
            }
            for (existing in entry.handles) {
                if (!existing.revoked && existing.caller.role != caller.role) {
                    markHandlePendingRecheckLocked(existing, ProjectionResyncReason.LaneDiscontinuity)
                }
            }
            entry.handles.add(handle)
            handle
        }
    }

    /**
     * Marks this tenant's independent resource lane and all currently active registrations as
     * requiring resource-only recheck/rebuild on the next [pollOnce] (e.g., on hint disconnect,
     * reconnect, or overflow). Never mutates `cursor` concurrently with an in-flight ticket.
     */
    fun markResourceRecheckRequired(
        reason: ProjectionResyncReason = ProjectionResyncReason.LaneDiscontinuity,
    ) {
        synchronized(stateLock) {
            if (closed) return
            if (pendingLaneRebuildReason == null) {
                pendingLaneRebuildReason = reason
            }
            for (entry in owners.values) {
                for (handle in entry.handles) {
                    if (!handle.revoked) {
                        markHandlePendingRecheckLocked(handle, reason)
                    }
                }
            }
        }
    }

    /**
     * Executes one serialized consumption and authorized dispatch pass for [tenantId] via
     * [ResourceProjectionReader.pollForTenant].
     *
     * Never swallows callback or storage errors and never advances [confirmedWatermark] unless
     * the reader's ticket/rebuild confirmation succeeds after downstream incorporation completes.
     */
    suspend fun pollOnce(
        maxEntries: Int = ProjectionJournalLimits.MAX_RETAINED_BATCHES_PER_LANE,
    ): TenantResourceLanePollResult {
        require(maxEntries > 0) {
            "TenantResourceLane.pollOnce maxEntries must be positive (got $maxEntries)."
        }
        currentCoroutineContext().ensureActive()
        return consumeMutex.withLock {
            currentCoroutineContext().ensureActive()
            val (snapshot, laneRebuildToApply) = synchronized(stateLock) {
                if (closed) {
                    throw BackendStopping()
                }
                val rebuild = pendingLaneRebuildReason.also { pendingLaneRebuildReason = null }
                val captured = captureSnapshotLocked()
                if (!captured.isEmpty()) {
                    pollInFlight = true
                }
                captured to rebuild
            }
            if (laneRebuildToApply != null) {
                cursor.markRebuildRequired(laneRebuildToApply)
            }
            if (snapshot.isEmpty()) {
                return@withLock TenantResourceLanePollResult.NoSubscribers(
                    tenantId = tenantId,
                    confirmedWatermark = cursor.confirmedWatermark,
                    hasPendingRecheckObligations = synchronized(stateLock) { hasPendingRecheckLocked() },
                )
            }

            val deliveredOwners = LinkedHashSet<ProjectionOwner>()
            val unavailableOwners = LinkedHashSet<ProjectionOwner>()
            val rebuiltOwners = LinkedHashSet<ProjectionOwner>()
            val deferredRebuildOwners = LinkedHashSet<ProjectionOwner>()
            val handledHandles: MutableSet<RegistrationHandle> =
                Collections.newSetFromMap(IdentityHashMap())

            val outcome = try {
                reader.pollForTenant(
                    tenantId = tenantId,
                    subscribers = snapshot.verifiedCallers,
                    cursor = cursor,
                    maxEntries = maxEntries,
                    onDeliver = { delivery ->
                        dispatchDelivery(
                            snapshot = snapshot,
                            delivery = delivery,
                            handledHandles = handledHandles,
                            deliveredOwners = deliveredOwners,
                            unavailableOwners = unavailableOwners,
                            rebuiltOwners = rebuiltOwners,
                            deferredRebuildOwners = deferredRebuildOwners,
                        )
                    },
                    onRebuildResourceCoverage = { signal ->
                        dispatchTenantRebuild(
                            snapshot = snapshot,
                            signal = signal,
                            handledHandles = handledHandles,
                            rebuiltOwners = rebuiltOwners,
                            deferredRebuildOwners = deferredRebuildOwners,
                        )
                    },
                )
            } finally {
                synchronized(stateLock) {
                    pollInFlight = false
                }
            }

            when (outcome) {
                is TenantResourcePollOutcome.TenantUnavailable -> {
                    cursor.markRebuildRequired(ProjectionResyncReason.LaneDiscontinuity)
                    dispatchTenantUnavailable(
                        snapshot = snapshot,
                        notifiedOwners = unavailableOwners,
                    )
                    TenantResourceLanePollResult.TenantUnavailable(
                        tenantId = tenantId,
                        confirmedWatermark = cursor.confirmedWatermark,
                        notifiedOwners = unavailableOwners,
                        hasPendingRecheckObligations = synchronized(stateLock) { hasPendingRecheckLocked() },
                    )
                }

                is TenantResourcePollOutcome.RebuildPending -> TenantResourceLanePollResult.RebuildPending(
                    tenantId = tenantId,
                    signal = outcome.signal,
                    confirmedWatermark = cursor.confirmedWatermark,
                    rebuiltOwners = rebuiltOwners,
                    deferredRebuildOwners = deferredRebuildOwners,
                    hasPendingRecheckObligations = synchronized(stateLock) { hasPendingRecheckLocked() },
                )

                is TenantResourcePollOutcome.Rebuilt -> TenantResourceLanePollResult.Rebuilt(
                    tenantId = tenantId,
                    watermark = outcome.watermark,
                    rebuiltOwners = rebuiltOwners,
                    hasPendingRecheckObligations = synchronized(stateLock) { hasPendingRecheckLocked() },
                )

                is TenantResourcePollOutcome.NoChanges -> {
                    dispatchRemainingPendingRechecks(
                        snapshot = snapshot,
                        bounds = null,
                        handledHandles = handledHandles,
                        rebuiltOwners = rebuiltOwners,
                        deferredRebuildOwners = deferredRebuildOwners,
                    )
                    TenantResourceLanePollResult.NoChanges(
                        tenantId = tenantId,
                        watermark = outcome.watermark,
                        rebuiltOwners = rebuiltOwners,
                        deferredRebuildOwners = deferredRebuildOwners,
                        hasPendingRecheckObligations = synchronized(stateLock) { hasPendingRecheckLocked() },
                    )
                }

                is TenantResourcePollOutcome.AdvancedWithoutEvent -> {
                    dispatchRemainingPendingRechecks(
                        snapshot = snapshot,
                        bounds = null,
                        handledHandles = handledHandles,
                        rebuiltOwners = rebuiltOwners,
                        deferredRebuildOwners = deferredRebuildOwners,
                    )
                    TenantResourceLanePollResult.AdvancedWithoutEvent(
                        tenantId = tenantId,
                        previous = outcome.previous,
                        current = outcome.current,
                        rebuiltOwners = rebuiltOwners,
                        deferredRebuildOwners = deferredRebuildOwners,
                        hasPendingRecheckObligations = synchronized(stateLock) { hasPendingRecheckLocked() },
                    )
                }

                is TenantResourcePollOutcome.Delivered -> {
                    dispatchRemainingPendingRechecks(
                        snapshot = snapshot,
                        bounds = outcome.delivery.bounds,
                        handledHandles = handledHandles,
                        rebuiltOwners = rebuiltOwners,
                        deferredRebuildOwners = deferredRebuildOwners,
                    )
                    TenantResourceLanePollResult.Delivered(
                        tenantId = tenantId,
                        previous = outcome.delivery.previous,
                        current = outcome.delivery.current,
                        bounds = outcome.delivery.bounds,
                        deliveredOwners = deliveredOwners,
                        unavailableOwners = unavailableOwners,
                        rebuiltOwners = rebuiltOwners,
                        deferredRebuildOwners = deferredRebuildOwners,
                        hasPendingRecheckObligations = synchronized(stateLock) { hasPendingRecheckLocked() },
                    )
                }
            }
        }
    }

    /**
     * Permanently closes this lane, revoking all remaining registrations and awaiting completion
     * of any in-flight subscriber callbacks (without deadlocking on re-entrant self-close).
     */
    override suspend fun close() {
        val latches = synchronized(stateLock) {
            closed = true
            pendingLaneRebuildReason = null
            for (entry in owners.values) {
                for (handle in entry.handles) {
                    handle.revoked = true
                    handle.pendingRecheckReason = null
                }
                entry.handles.clear()
            }
            owners.clear()
            activeCallbackHandles.mapNotNull { it.callbacksIdle }
        }
        if (currentCoroutineContext()[DispatchingHandleContext]?.lane === this) {
            return
        }
        for (latch in latches) {
            latch.await()
        }
    }

    private suspend fun dispatchDelivery(
        snapshot: PollSnapshot,
        delivery: TenantResourceDelivery,
        handledHandles: MutableSet<RegistrationHandle>,
        deliveredOwners: MutableSet<ProjectionOwner>,
        unavailableOwners: MutableSet<ProjectionOwner>,
        rebuiltOwners: MutableSet<ProjectionOwner>,
        deferredRebuildOwners: MutableSet<ProjectionOwner>,
    ) {
        for ((owner, invalidation) in delivery.affectedOwners) {
            val ownerSnapshot = snapshot.byOwner[owner] ?: continue
            for (handle in ownerSnapshot.matchedRoleHandles) {
                when (
                    dispatchAffectedToHandle(
                        handle = handle,
                        expectedCaller = ownerSnapshot.verifiedCaller,
                        invalidation = invalidation,
                        bounds = delivery.bounds,
                    )
                ) {
                    AffectedDispatchOutcome.Skipped -> Unit
                    AffectedDispatchOutcome.DeliveredInvalidation -> {
                        handledHandles.add(handle)
                        deliveredOwners.add(owner)
                    }
                    AffectedDispatchOutcome.Rebuilt -> {
                        handledHandles.add(handle)
                        rebuiltOwners.add(owner)
                    }
                    AffectedDispatchOutcome.DeferredRebuild -> {
                        handledHandles.add(handle)
                        deferredRebuildOwners.add(owner)
                    }
                }
            }
        }

        for (owner in delivery.unavailableOwners) {
            val ownerSnapshot = snapshot.byOwner[owner] ?: continue
            for (handle in ownerSnapshot.matchedRoleHandles) {
                val notified = dispatchUnavailableToHandle(
                    handle = handle,
                    expectedCaller = ownerSnapshot.verifiedCaller,
                    reason = ResourcePrincipalUnavailableReason.OwnerUnavailableOrRoleDrifted,
                )
                if (notified) {
                    handledHandles.add(handle)
                    unavailableOwners.add(owner)
                }
            }
            // Any conflicting-role handle for this owner was not evaluated under its own role;
            // keep its recheck obligation explicitly retained.
            synchronized(stateLock) {
                for (handle in ownerSnapshot.conflictingRoleHandles) {
                    if (!handle.revoked) {
                        markHandlePendingRecheckLocked(handle, ProjectionResyncReason.LaneDiscontinuity)
                    }
                }
            }
        }

        for (owner in delivery.rebuildRequiredOwners) {
            val ownerSnapshot = snapshot.byOwner[owner] ?: continue
            val ownerSignal = ResourceCoverageRebuildSignal(
                scope = scope,
                reason = ProjectionResyncReason.JournalCorruption,
                currentBounds = delivery.bounds,
            )
            for (handle in ownerSnapshot.matchedRoleHandles) {
                val outcome = dispatchRebuildToHandle(
                    handle = handle,
                    expectedCaller = ownerSnapshot.verifiedCaller,
                    signal = ownerSignal,
                )
                if (outcome != null) {
                    handledHandles.add(handle)
                    if (outcome) {
                        rebuiltOwners.add(owner)
                    } else {
                        deferredRebuildOwners.add(owner)
                    }
                }
            }
        }
    }

    private suspend fun dispatchTenantRebuild(
        snapshot: PollSnapshot,
        signal: ResourceCoverageRebuildSignal,
        handledHandles: MutableSet<RegistrationHandle>,
        rebuiltOwners: MutableSet<ProjectionOwner>,
        deferredRebuildOwners: MutableSet<ProjectionOwner>,
    ): ResourceWatermark? {
        var allConfirmed = true
        var confirmedCount = 0
        for (handle in snapshot.allHandles) {
            val outcome = dispatchRebuildToHandle(
                handle = handle,
                expectedCaller = null,
                signal = signal,
            )
            if (outcome != null) {
                handledHandles.add(handle)
                if (outcome) {
                    confirmedCount += 1
                    rebuiltOwners.add(handle.owner)
                } else {
                    allConfirmed = false
                    deferredRebuildOwners.add(handle.owner)
                }
            }
        }
        val bounds = signal.currentBounds ?: return null
        if (!allConfirmed || confirmedCount == 0) {
            return null
        }
        return bounds.tail
    }

    private suspend fun dispatchTenantUnavailable(
        snapshot: PollSnapshot,
        notifiedOwners: MutableSet<ProjectionOwner>,
    ) {
        for (handle in snapshot.allHandles) {
            val notified = dispatchUnavailableToHandle(
                handle = handle,
                expectedCaller = null,
                reason = ResourcePrincipalUnavailableReason.TenantUnavailable,
            )
            if (notified) {
                notifiedOwners.add(handle.owner)
            }
        }
    }

    private suspend fun dispatchRemainingPendingRechecks(
        snapshot: PollSnapshot,
        bounds: ResourceLaneBounds?,
        handledHandles: MutableSet<RegistrationHandle>,
        rebuiltOwners: MutableSet<ProjectionOwner>,
        deferredRebuildOwners: MutableSet<ProjectionOwner>,
    ) {
        for (handle in snapshot.allHandles) {
            if (handle in handledHandles) continue
            val pendingReason = synchronized(stateLock) {
                if (closed) throw BackendStopping()
                if (!isHandleEligibleLocked(handle, expectedCaller = null)) {
                    return@synchronized null
                }
                handle.pendingRecheckReason
            } ?: continue
            val signal = ResourceCoverageRebuildSignal(
                scope = scope,
                reason = pendingReason,
                currentBounds = bounds,
            )
            val outcome = dispatchRebuildToHandle(
                handle = handle,
                expectedCaller = null,
                signal = signal,
            )
            if (outcome != null) {
                handledHandles.add(handle)
                if (outcome) {
                    rebuiltOwners.add(handle.owner)
                } else {
                    deferredRebuildOwners.add(handle.owner)
                }
            }
        }
    }

    private suspend fun dispatchAffectedToHandle(
        handle: RegistrationHandle,
        expectedCaller: UserContext,
        invalidation: AcpResourceInvalidation,
        bounds: ResourceLaneBounds,
    ): AffectedDispatchOutcome {
        var pendingRebuildReason: ProjectionResyncReason? = null
        var markedVersion = 0L
        val latch = synchronized(stateLock) {
            if (closed) throw BackendStopping()
            if (!isHandleEligibleLocked(handle, expectedCaller)) return AffectedDispatchOutcome.Skipped
            val existingPending = handle.pendingRecheckReason
            if (existingPending != null) {
                pendingRebuildReason = existingPending
                markedVersion = handle.recheckVersion
            }
            beginCallbackLocked(handle)
        }
        val rebuildReason = pendingRebuildReason
        if (rebuildReason != null) {
            val signal = ResourceCoverageRebuildSignal(
                scope = scope,
                reason = rebuildReason,
                currentBounds = bounds,
            )
            val confirmed = try {
                withContext(DispatchingHandleContext(lane = this, handle = handle)) {
                    handle.subscriber.onRebuildResourceCoverage(signal)
                }
            } finally {
                val completedLatch = synchronized(stateLock) {
                    endCallbackLocked(handle, latch)
                }
                completedLatch?.complete(Unit)
            }
            if (confirmed) {
                synchronized(stateLock) {
                    if (!handle.revoked && handle.recheckVersion == markedVersion) {
                        handle.pendingRecheckReason = null
                    }
                }
                return AffectedDispatchOutcome.Rebuilt
            }
            return AffectedDispatchOutcome.DeferredRebuild
        }
        try {
            withContext(DispatchingHandleContext(lane = this, handle = handle)) {
                handle.subscriber.onAcpInvalidated(invalidation)
            }
        } finally {
            val completedLatch = synchronized(stateLock) {
                endCallbackLocked(handle, latch)
            }
            completedLatch?.complete(Unit)
        }
        return AffectedDispatchOutcome.DeliveredInvalidation
    }

    private suspend fun dispatchRebuildToHandle(
        handle: RegistrationHandle,
        expectedCaller: UserContext?,
        signal: ResourceCoverageRebuildSignal,
    ): Boolean? {
        var markedVersion = 0L
        val latch = synchronized(stateLock) {
            if (closed) throw BackendStopping()
            if (!isHandleEligibleLocked(handle, expectedCaller)) return null
            markedVersion = markHandlePendingRecheckLocked(handle, signal.reason)
            beginCallbackLocked(handle)
        }
        val confirmed = try {
            withContext(DispatchingHandleContext(lane = this, handle = handle)) {
                handle.subscriber.onRebuildResourceCoverage(signal)
            }
        } finally {
            val completedLatch = synchronized(stateLock) {
                endCallbackLocked(handle, latch)
            }
            completedLatch?.complete(Unit)
        }
        if (confirmed) {
            synchronized(stateLock) {
                if (!handle.revoked && handle.recheckVersion == markedVersion) {
                    handle.pendingRecheckReason = null
                }
            }
        }
        return confirmed
    }

    private suspend fun dispatchUnavailableToHandle(
        handle: RegistrationHandle,
        expectedCaller: UserContext?,
        reason: ResourcePrincipalUnavailableReason,
    ): Boolean {
        val latch = synchronized(stateLock) {
            if (closed) throw BackendStopping()
            if (!isHandleEligibleLocked(handle, expectedCaller)) return false
            markHandlePendingRecheckLocked(handle, ProjectionResyncReason.LaneDiscontinuity)
            beginCallbackLocked(handle)
        }
        try {
            withContext(DispatchingHandleContext(lane = this, handle = handle)) {
                handle.subscriber.onPrincipalUnavailable(handle.owner, reason)
            }
        } finally {
            val completedLatch = synchronized(stateLock) {
                endCallbackLocked(handle, latch)
            }
            completedLatch?.complete(Unit)
        }
        return true
    }

    private fun captureSnapshotLocked(): PollSnapshot {
        if (owners.isEmpty()) {
            return PollSnapshot(
                byOwner = emptyMap(),
                verifiedCallers = emptyList(),
                allHandles = emptyList(),
            )
        }
        val byOwner = LinkedHashMap<ProjectionOwner, OwnerSnapshot>(owners.size)
        val verifiedCallers = ArrayList<UserContext>(owners.size)
        val allHandles = ArrayList<RegistrationHandle>()
        for ((owner, entry) in owners) {
            if (entry.handles.isEmpty()) continue
            val activeList = entry.handles.filter { !it.revoked }
            if (activeList.isEmpty()) continue
            val verifiedCaller = activeList.last().caller
            val matched = ArrayList<RegistrationHandle>(activeList.size)
            val conflicting = ArrayList<RegistrationHandle>()
            for (handle in activeList) {
                allHandles.add(handle)
                if (handle.caller == verifiedCaller) {
                    matched.add(handle)
                } else {
                    markHandlePendingRecheckLocked(handle, ProjectionResyncReason.LaneDiscontinuity)
                    conflicting.add(handle)
                }
            }
            byOwner[owner] = OwnerSnapshot(
                verifiedCaller = verifiedCaller,
                matchedRoleHandles = matched,
                conflictingRoleHandles = conflicting,
            )
            verifiedCallers.add(verifiedCaller)
        }
        return PollSnapshot(
            byOwner = byOwner,
            verifiedCallers = verifiedCallers,
            allHandles = allHandles,
        )
    }

    private fun isHandleEligibleLocked(
        handle: RegistrationHandle,
        expectedCaller: UserContext?,
    ): Boolean {
        if (closed || handle.revoked) return false
        val entry = owners[handle.owner] ?: return false
        if (!entry.handles.any { it === handle }) return false
        if (expectedCaller != null && handle.caller != expectedCaller) return false
        return true
    }

    private fun markHandlePendingRecheckLocked(
        handle: RegistrationHandle,
        reason: ProjectionResyncReason,
    ): Long {
        handle.recheckVersion += 1L
        handle.pendingRecheckReason = reason
        return handle.recheckVersion
    }

    private fun hasPendingRecheckLocked(): Boolean {
        if (pendingLaneRebuildReason != null || cursor.rebuildRequired) return true
        for (entry in owners.values) {
            for (handle in entry.handles) {
                if (!handle.revoked && handle.pendingRecheckReason != null) {
                    return true
                }
            }
        }
        return false
    }

    private fun beginCallbackLocked(handle: RegistrationHandle): CompletableDeferred<Unit> {
        handle.activeCallbacks += 1
        val existing = handle.callbacksIdle
        val latch = if (existing != null) {
            existing
        } else {
            CompletableDeferred<Unit>().also { handle.callbacksIdle = it }
        }
        activeCallbackHandles.add(handle)
        return latch
    }

    private fun endCallbackLocked(
        handle: RegistrationHandle,
        latch: CompletableDeferred<Unit>,
    ): CompletableDeferred<Unit>? {
        handle.activeCallbacks -= 1
        if (handle.activeCallbacks > 0) {
            return null
        }
        activeCallbackHandles.remove(handle)
        val current = handle.callbacksIdle
        return if (current === latch) {
            handle.callbacksIdle = null
            current
        } else {
            null
        }
    }

    private enum class AffectedDispatchOutcome {
        Skipped,
        DeliveredInvalidation,
        Rebuilt,
        DeferredRebuild,
    }

    private class OwnerEntry {
        val handles: LinkedHashSet<RegistrationHandle> = LinkedHashSet()
    }

    private class OwnerSnapshot(
        val verifiedCaller: UserContext,
        val matchedRoleHandles: List<RegistrationHandle>,
        val conflictingRoleHandles: List<RegistrationHandle>,
    )

    private class PollSnapshot(
        val byOwner: Map<ProjectionOwner, OwnerSnapshot>,
        val verifiedCallers: List<UserContext>,
        val allHandles: List<RegistrationHandle>,
    ) {
        fun isEmpty(): Boolean = allHandles.isEmpty()
    }

    private class DispatchingHandleContext(
        val lane: TenantResourceLane,
        val handle: RegistrationHandle,
    ) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<DispatchingHandleContext>
    }

    private class RegistrationHandle(
        private val lane: TenantResourceLane,
        override val owner: ProjectionOwner,
        override val caller: UserContext,
        val subscriber: TenantResourceSubscriber,
    ) : TenantResourceRegistration {
        var revoked: Boolean = false
        var pendingRecheckReason: ProjectionResyncReason? = null
        var recheckVersion: Long = 0L
        var activeCallbacks: Int = 0
        var callbacksIdle: CompletableDeferred<Unit>? = null

        override val isActive: Boolean
            get() = synchronized(lane.stateLock) {
                !lane.closed && !revoked && lane.owners[owner]?.handles?.any { it === this } == true
            }

        override val hasPendingRecheckObligation: Boolean
            get() = synchronized(lane.stateLock) {
                !lane.closed &&
                    !revoked &&
                    (pendingRecheckReason != null || lane.pendingLaneRebuildReason != null || lane.cursor.rebuildRequired)
            }

        override fun revoke(): Boolean = synchronized(lane.stateLock) {
            if (revoked) return@synchronized false
            revoked = true
            pendingRecheckReason = null
            val entry = lane.owners[owner]
            if (entry != null) {
                entry.handles.remove(this)
                if (entry.handles.isEmpty()) {
                    lane.owners.remove(owner)
                }
            }
            true
        }

        override suspend fun close() {
            revoke()
            if (currentCoroutineContext()[DispatchingHandleContext]?.handle === this) {
                return
            }
            val latch = synchronized(lane.stateLock) { callbacksIdle }
            latch?.await()
        }
    }
}
