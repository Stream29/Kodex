package io.github.stream29.kodex.agentsession.postgres

import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresTransactionIsolation
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionJournalLimits
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionOwner
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionResyncReason
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionScope
import io.github.stream29.kodex.app.sessioncatalog.contract.ResourceContinuityFailure
import io.github.stream29.kodex.app.sessioncatalog.contract.ResourceLaneBounds
import io.github.stream29.kodex.app.sessioncatalog.contract.ResourceVisibilityScope
import io.github.stream29.kodex.app.sessioncatalog.contract.ResourceWatermark
import io.github.stream29.kodex.identity.ResourceKind
import io.github.stream29.kodex.identity.RoleRef
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.TenantRole
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.UserId
import io.github.stream29.kodex.identity.validUserId
import java.sql.Connection
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Authorized ACP resource invalidation derived from one tenant's independent resource lane
 * `(previousWatermark, currentWatermark]` for a verified active [owner] (§2.6, §4.2).
 *
 * Applies strictly to ACP resource list refresh and never alters or blocks personal `H_agent`
 * durable coverage or personal queries.
 */
public data class AcpResourceInvalidation(
    public val owner: ProjectionOwner,
    public val previousWatermark: ResourceWatermark,
    public val currentWatermark: ResourceWatermark,
    public val resourceKind: ResourceKind = ResourceKind.Acp,
) {
    init {
        require(resourceKind == ResourceKind.Acp) {
            "AcpResourceInvalidation requires ResourceKind.Acp (got $resourceKind)."
        }
        require(currentWatermark > previousWatermark) {
            "AcpResourceInvalidation requires currentWatermark (${currentWatermark.position}) > previousWatermark (${previousWatermark.position})."
        }
    }
}

/**
 * Resource-only coverage rebuild signal emitted on initial bootstrap, discontinuity, corruption,
 * budget overflow, or unresolvable custom-role visibility (§2.6).
 *
 * Rebuilds only resource coverage without resyncing or blocking personal 8-lane `H_agent`.
 */
public data class ResourceCoverageRebuildSignal(
    public val scope: ProjectionScope.TenantResource,
    public val reason: ProjectionResyncReason,
    public val currentBounds: ResourceLaneBounds? = null,
    public val continuityFailure: ResourceContinuityFailure? = null,
)

/**
 * Optional same-transaction custom-role lookup for evaluating [RoleRef.Custom] entries in
 * [ResourceVisibilityScope.affectedRoles] on the active `REPEATABLE READ READ ONLY` [Connection]
 * without inventing wide roles or opening a second transaction.
 */
public fun interface ResourceCustomRoleResolver {
    public fun resolveCustomRoles(
        connection: Connection,
        caller: UserContext,
    ): Set<RoleRef.Custom>
}

/** Result of one primary RR RO resource-lane consumption for a verified [UserContext] (§2.6). */
public sealed interface CallerResourceConsumeResult {
    /**
     * Continuous `(previous, current]` consumption succeeded inside one primary RR RO snapshot.
     *
     * [acpInvalidation] is non-null only when `ResourceKind.Acp` matched the caller's current
     * authorization; when `null`, no event is emitted to this owner, while the independent
     * resource cursor may advance to [current] without blocking personal queries.
     */
    public data class Consumed(
        public val owner: ProjectionOwner,
        public val previous: ResourceWatermark,
        public val current: ResourceWatermark,
        public val bounds: ResourceLaneBounds,
        public val acpInvalidation: AcpResourceInvalidation?,
    ) : CallerResourceConsumeResult {
        public val hasPositionAdvance: Boolean
            get() = current > previous

        public val hasAcpInvalidation: Boolean
            get() = acpInvalidation != null
    }

    /** Caller user or tenant is missing, deleting (`deleting_at IS NOT NULL`), or role-drifted. */
    public data class PrincipalUnavailable(
        public val owner: ProjectionOwner,
    ) : CallerResourceConsumeResult

    /** Resource discontinuity, budget overflow, corruption, or unresolvable custom-role scope. */
    public data class RebuildResourceCoverageRequired(
        public val signal: ResourceCoverageRebuildSignal,
    ) : CallerResourceConsumeResult
}

/**
 * Result of one primary RR RO resource-lane consumption shared across subscribed owners of one
 * active tenant (§2.6).
 *
 * Subscribers are re-verified inside the same RR RO snapshot before ACP filtering:
 * - [affectedOwners]: active authorized owners matching `ResourceKind.Acp` (receive invalidation).
 * - [unaffectedOwners]: active authorized owners not matching (must receive no event).
 * - [unavailableOwners]: subscribers missing, deleting, or role-drifted (must receive no event).
 * - [rebuildRequiredOwners]: active owners whose matching depended on unresolvable custom roles
 *   (fail-closed; rebuild only their resource coverage).
 */
public sealed interface TenantResourceConsumeResult {
    public data class Consumed(
        public val tenantId: TenantId,
        public val previous: ResourceWatermark,
        public val current: ResourceWatermark,
        public val bounds: ResourceLaneBounds,
        public val affectedOwners: Map<ProjectionOwner, AcpResourceInvalidation>,
        public val unaffectedOwners: Set<ProjectionOwner>,
        public val unavailableOwners: Set<ProjectionOwner>,
        public val rebuildRequiredOwners: Set<ProjectionOwner>,
    ) : TenantResourceConsumeResult {
        public val hasPositionAdvance: Boolean
            get() = current > previous
    }

    /** Tenant is missing or deleting (`deleting_at IS NOT NULL`). */
    public data class TenantUnavailable(
        public val tenantId: TenantId,
    ) : TenantResourceConsumeResult

    /** Resource discontinuity, budget overflow, or corruption affecting only tenant resource coverage. */
    public data class RebuildResourceCoverageRequired(
        public val signal: ResourceCoverageRebuildSignal,
    ) : TenantResourceConsumeResult
}

/** Delivery payload handed to downstream incorporation before confirming a tenant resource advance. */
public data class TenantResourceDelivery(
    public val tenantId: TenantId,
    public val previous: ResourceWatermark,
    public val current: ResourceWatermark,
    public val bounds: ResourceLaneBounds,
    public val affectedOwners: Map<ProjectionOwner, AcpResourceInvalidation>,
    public val unavailableOwners: Set<ProjectionOwner>,
    public val rebuildRequiredOwners: Set<ProjectionOwner>,
)

/** Single-flight fence token representing an unconfirmed advance on [ResourceProjectionCursor]. */
public class ResourceAdvanceTicket internal constructor(
    public val scope: ProjectionScope.TenantResource,
    public val previous: ResourceWatermark,
    public val next: ResourceWatermark,
    internal val sequence: Long,
) {
    init {
        require(next >= previous) {
            "ResourceAdvanceTicket.next (${next.position}) must be >= previous (${previous.position})."
        }
        require(sequence > 0L) {
            "ResourceAdvanceTicket.sequence must be positive (got $sequence)."
        }
    }

    public override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ResourceAdvanceTicket) return false
        return scope == other.scope &&
            previous == other.previous &&
            next == other.next &&
            sequence == other.sequence
    }

    public override fun hashCode(): Int {
        var result = scope.hashCode()
        result = 31 * result + previous.hashCode()
        result = 31 * result + next.hashCode()
        result = 31 * result + sequence.hashCode()
        return result
    }

    public override fun toString(): String =
        "ResourceAdvanceTicket(scope=$scope, previous=$previous, next=$next, sequence=$sequence)"
}

/**
 * Independent two-phase resource progress cursor (`h_resource`, strictly separate from `H_agent`).
 *
 * Never advances [confirmedWatermark] until downstream incorporation explicitly confirms the active
 * [ResourceAdvanceTicket] via [confirmAdvance] or confirms a full resource rebuild via
 * [confirmResourceCoverageRebuilt]. Cancelling or failing delivery aborts the ticket and preserves
 * the previous confirmed position.
 */
public class ResourceProjectionCursor(
    public val scope: ProjectionScope.TenantResource,
    public val owner: ProjectionOwner? = null,
    initialWatermark: ResourceWatermark? = null,
) {
    init {
        if (owner != null) {
            require(owner.tenantId == scope.tenantId) {
                "ResourceProjectionCursor.owner tenant (${owner.tenantId}) must match scope tenant (${scope.tenantId})."
            }
        }
    }

    private val lock = Any()
    private var confirmed: ResourceWatermark? = initialWatermark
    private var needsRebuild: Boolean = initialWatermark == null
    private var rebuildReason: ProjectionResyncReason? =
        if (initialWatermark == null) ProjectionResyncReason.LaneDiscontinuity else null
    private var nextSequence: Long = 0L
    private var inFlightTicket: ResourceAdvanceTicket? = null

    public val confirmedWatermark: ResourceWatermark?
        get() = synchronized(lock) { confirmed }

    public val rebuildRequired: Boolean
        get() = synchronized(lock) { needsRebuild }

    public val pendingRebuildReason: ProjectionResyncReason?
        get() = synchronized(lock) { rebuildReason }

    /**
     * Opens an unconfirmed single-flight advance `[expectedPrevious -> next]` without mutating
     * [confirmedWatermark].
     */
    public fun beginAdvance(
        expectedPrevious: ResourceWatermark,
        next: ResourceWatermark,
    ): ResourceAdvanceTicket = synchronized(lock) {
        check(!needsRebuild) {
            "Cannot advance resource cursor for $scope while resource coverage rebuild is required."
        }
        check(confirmed == expectedPrevious) {
            "Resource cursor position mismatch for $scope: expected=$expectedPrevious actual=$confirmed."
        }
        check(inFlightTicket == null) {
            "Resource cursor for $scope already has an unconfirmed in-flight advance."
        }
        check(next >= expectedPrevious) {
            "Resource cursor cannot regress for $scope: $expectedPrevious -> $next."
        }
        check(nextSequence < Long.MAX_VALUE) {
            "Resource cursor advance sequence exhausted for $scope."
        }
        nextSequence += 1L
        val ticket = ResourceAdvanceTicket(
            scope = scope,
            previous = expectedPrevious,
            next = next,
            sequence = nextSequence,
        )
        inFlightTicket = ticket
        ticket
    }

    /**
     * Confirms downstream incorporation of [ticket] and advances [confirmedWatermark] to
     * `ticket.next`. Stale or aborted tickets return `false` without mutating state.
     */
    public fun confirmAdvance(ticket: ResourceAdvanceTicket): Boolean = synchronized(lock) {
        if (inFlightTicket != ticket || needsRebuild || confirmed != ticket.previous) {
            return@synchronized false
        }
        confirmed = ticket.next
        inFlightTicket = null
        true
    }

    /** Aborts an unconfirmed [ticket] after failure or cancellation, keeping [confirmedWatermark] intact. */
    public fun abortAdvance(ticket: ResourceAdvanceTicket) {
        synchronized(lock) {
            if (inFlightTicket == ticket) {
                inFlightTicket = null
            }
        }
    }

    /** Marks resource coverage for rebuild without advancing [confirmedWatermark]. */
    public fun markRebuildRequired(
        reason: ProjectionResyncReason,
        ticket: ResourceAdvanceTicket? = null,
    ) {
        synchronized(lock) {
            needsRebuild = true
            rebuildReason = reason
            if (ticket == null || inFlightTicket == ticket) {
                inFlightTicket = null
            }
        }
    }

    /** Confirms completed resource-coverage rebuild at [newWatermark] and clears [rebuildRequired]. */
    public fun confirmResourceCoverageRebuilt(newWatermark: ResourceWatermark) {
        synchronized(lock) {
            confirmed = newWatermark
            needsRebuild = false
            rebuildReason = null
            inFlightTicket = null
        }
    }
}

/** Outcome of one confirmed single-caller resource poll step. */
public sealed interface CallerResourcePollOutcome {
    public data class NoChanges(public val watermark: ResourceWatermark) : CallerResourcePollOutcome

    /** Resource lane advanced past changes invisible to this owner; no ACP event emitted. */
    public data class AdvancedWithoutEvent(
        public val previous: ResourceWatermark,
        public val current: ResourceWatermark,
    ) : CallerResourcePollOutcome

    /** Authorized ACP invalidation was incorporated by caller callback and progress confirmed. */
    public data class Delivered(
        public val previous: ResourceWatermark,
        public val current: ResourceWatermark,
        public val invalidation: AcpResourceInvalidation,
    ) : CallerResourcePollOutcome

    /** Resource coverage rebuild succeeded and cursor was confirmed at [watermark]. */
    public data class Rebuilt(public val watermark: ResourceWatermark) : CallerResourcePollOutcome

    /** Resource coverage rebuild was deferred (`null` returned); cursor stays unconfirmed/rebuild-required. */
    public data class RebuildPending(public val signal: ResourceCoverageRebuildSignal) : CallerResourcePollOutcome

    public data class PrincipalUnavailable(public val owner: ProjectionOwner) : CallerResourcePollOutcome
}

/** Outcome of one confirmed tenant-shared resource poll step. */
public sealed interface TenantResourcePollOutcome {
    public data class NoChanges(public val watermark: ResourceWatermark) : TenantResourcePollOutcome

    /** Resource lane advanced with no matching active owner, unavailable owner, or rebuild owner; no event emitted. */
    public data class AdvancedWithoutEvent(
        public val previous: ResourceWatermark,
        public val current: ResourceWatermark,
    ) : TenantResourcePollOutcome

    /** Filtered tenant resource delivery was incorporated by caller callback and progress confirmed. */
    public data class Delivered(public val delivery: TenantResourceDelivery) : TenantResourcePollOutcome

    /** Resource coverage rebuild succeeded and cursor was confirmed at [watermark]. */
    public data class Rebuilt(public val watermark: ResourceWatermark) : TenantResourcePollOutcome

    /** Resource coverage rebuild was deferred (`null` returned); cursor stays unconfirmed/rebuild-required. */
    public data class RebuildPending(public val signal: ResourceCoverageRebuildSignal) : TenantResourcePollOutcome

    public data class TenantUnavailable(public val tenantId: TenantId) : TenantResourcePollOutcome
}

/**
 * Independent tenant-resource projection reader built directly on U05 [ProjectionJournalReader]
 * (`REPEATABLE READ READ ONLY`) and `agent-session/models` resource change contracts (§2.6, §4.2, U11).
 *
 * Invariants:
 * - Strictly reads only the tenant's independent single resource lane (`h_resource`); never reads,
 *   waits on, or resyncs personal 8-lane `H_agent`.
 * - Reuses existing `TenantId` and `UserContext` verification contracts in [ProjectionJournalReader]
 *   without inventing wide roles or protocol routes.
 * - Filters ACP invalidations strictly by current verified authorization; unmatched or unavailable
 *   owners receive no event, while confirmed resource progress advances without blocking personal queries.
 * - Discontinuity, budget overflow, corruption, or unresolvable custom-role scopes trigger
 *   resource-only rebuild signals without advancing unconfirmed cursors.
 * - Preserves coroutine suspension, cancellation, and storage/delivery failures.
 */
public class ResourceProjectionReader(
    private val database: PostgresDatabase,
    private val dispatcher: CoroutineDispatcher = database.ioDispatcher,
    private val customRoleResolver: ResourceCustomRoleResolver? = null,
) {
    /** Reads active [tenantId]'s resource lane bounds inside a caller-owned RR RO [connection]. */
    public fun readWatermark(
        connection: Connection,
        tenantId: TenantId,
    ): ResourceWatermarkReadResult = ProjectionJournalReader.readResourceWatermark(connection, tenantId)

    /** Verifies active [caller] and reads its tenant resource lane bounds inside a caller-owned RR RO [connection]. */
    public fun readWatermark(
        connection: Connection,
        caller: UserContext,
    ): ResourceWatermarkReadResult = ProjectionJournalReader.readResourceWatermark(connection, caller)

    /** Reads active [tenantId]'s resource lane bounds inside one primary RR RO transaction. */
    public suspend fun readWatermark(tenantId: TenantId): ResourceWatermarkReadResult =
        withRepeatableReadOnly { jdbc -> readWatermark(jdbc, tenantId) }

    /** Verifies active [caller] and reads its tenant resource lane bounds inside one primary RR RO transaction. */
    public suspend fun readWatermark(caller: UserContext): ResourceWatermarkReadResult =
        withRepeatableReadOnly { jdbc -> readWatermark(jdbc, caller) }

    /**
     * Consumes `(fromWatermark, h_new]` for verified [caller] inside a caller-owned RR RO
     * [connection] and filters `ResourceKind.Acp` against [caller]'s current authorization.
     */
    public fun consumeForCaller(
        connection: Connection,
        caller: UserContext,
        fromWatermark: ResourceWatermark,
        maxEntries: Int = ProjectionJournalLimits.MAX_RETAINED_BATCHES_PER_LANE,
    ): CallerResourceConsumeResult {
        val owner = ProjectionOwner(tenantId = caller.tenantId, ownerUserId = caller.userId)
        return when (
            val consumed = ProjectionJournalReader.consumeResourceChanges(
                connection = connection,
                caller = caller,
                fromWatermark = fromWatermark,
                maxEntries = maxEntries,
            )
        ) {
            is ResourceJournalConsumeResult.TenantUnavailable ->
                CallerResourceConsumeResult.PrincipalUnavailable(owner)
            is ResourceJournalConsumeResult.RebuildResourceCoverageRequired ->
                CallerResourceConsumeResult.RebuildResourceCoverageRequired(
                    ResourceCoverageRebuildSignal(
                        scope = consumed.scope,
                        reason = consumed.reason,
                        currentBounds = consumed.currentBounds,
                        continuityFailure = consumed.continuityFailure,
                    ),
                )
            is ResourceJournalConsumeResult.Consumed -> {
                val acpVisibility = consumed.folded.affectedByKind[ResourceKind.Acp]
                if (!consumed.hasChanges || acpVisibility == null) {
                    CallerResourceConsumeResult.Consumed(
                        owner = owner,
                        previous = consumed.previous,
                        current = consumed.current,
                        bounds = consumed.bounds,
                        acpInvalidation = null,
                    )
                } else {
                    when (evaluateAcpVisibility(connection, caller, acpVisibility)) {
                        AcpVisibilityEvaluation.Matched -> CallerResourceConsumeResult.Consumed(
                            owner = owner,
                            previous = consumed.previous,
                            current = consumed.current,
                            bounds = consumed.bounds,
                            acpInvalidation = AcpResourceInvalidation(
                                owner = owner,
                                previousWatermark = consumed.previous,
                                currentWatermark = consumed.current,
                            ),
                        )
                        AcpVisibilityEvaluation.NotMatched -> CallerResourceConsumeResult.Consumed(
                            owner = owner,
                            previous = consumed.previous,
                            current = consumed.current,
                            bounds = consumed.bounds,
                            acpInvalidation = null,
                        )
                        AcpVisibilityEvaluation.CustomRoleResolutionRequired ->
                            CallerResourceConsumeResult.RebuildResourceCoverageRequired(
                                ResourceCoverageRebuildSignal(
                                    scope = ProjectionScope.TenantResource(caller.tenantId),
                                    reason = ProjectionResyncReason.JournalCorruption,
                                    currentBounds = consumed.bounds,
                                ),
                            )
                    }
                }
            }
        }
    }

    /**
     * Consumes `(fromWatermark, h_new]` for verified [caller] inside one primary RR RO transaction
     * and filters `ResourceKind.Acp` against [caller]'s current authorization.
     */
    public suspend fun consumeForCaller(
        caller: UserContext,
        fromWatermark: ResourceWatermark,
        maxEntries: Int = ProjectionJournalLimits.MAX_RETAINED_BATCHES_PER_LANE,
    ): CallerResourceConsumeResult = withRepeatableReadOnly { jdbc ->
        consumeForCaller(jdbc, caller, fromWatermark, maxEntries)
    }

    /**
     * Consumes `(fromWatermark, h_new]` once for active [tenantId] inside a caller-owned RR RO
     * [connection], re-verifying every same-tenant subscriber in the same snapshot before filtering
     * `ResourceKind.Acp` invalidations.
     */
    public fun consumeForTenant(
        connection: Connection,
        tenantId: TenantId,
        subscribers: Collection<UserContext>,
        fromWatermark: ResourceWatermark,
        maxEntries: Int = ProjectionJournalLimits.MAX_RETAINED_BATCHES_PER_LANE,
    ): TenantResourceConsumeResult {
        val uniqueSubscribers = normalizeTenantSubscribers(tenantId, subscribers)
        return when (
            val consumed = ProjectionJournalReader.consumeResourceChanges(
                connection = connection,
                tenantId = tenantId,
                fromWatermark = fromWatermark,
                maxEntries = maxEntries,
            )
        ) {
            is ResourceJournalConsumeResult.TenantUnavailable ->
                TenantResourceConsumeResult.TenantUnavailable(tenantId)
            is ResourceJournalConsumeResult.RebuildResourceCoverageRequired ->
                TenantResourceConsumeResult.RebuildResourceCoverageRequired(
                    ResourceCoverageRebuildSignal(
                        scope = consumed.scope,
                        reason = consumed.reason,
                        currentBounds = consumed.currentBounds,
                        continuityFailure = consumed.continuityFailure,
                    ),
                )
            is ResourceJournalConsumeResult.Consumed -> {
                val acpVisibility = consumed.folded.affectedByKind[ResourceKind.Acp]
                if (!consumed.hasChanges || acpVisibility == null || uniqueSubscribers.isEmpty()) {
                    return TenantResourceConsumeResult.Consumed(
                        tenantId = tenantId,
                        previous = consumed.previous,
                        current = consumed.current,
                        bounds = consumed.bounds,
                        affectedOwners = emptyMap(),
                        unaffectedOwners = uniqueSubscribers.keys.toSet(),
                        unavailableOwners = emptySet(),
                        rebuildRequiredOwners = emptySet(),
                    )
                }

                val activeRolesByUserId = loadActiveTenantMemberRoles(
                    connection = connection,
                    tenantId = tenantId,
                    userIds = uniqueSubscribers.keys.map { it.ownerUserId },
                )
                val affected = LinkedHashMap<ProjectionOwner, AcpResourceInvalidation>()
                val unaffected = LinkedHashSet<ProjectionOwner>()
                val unavailable = LinkedHashSet<ProjectionOwner>()
                val rebuildRequired = LinkedHashSet<ProjectionOwner>()

                for ((owner, subscriber) in uniqueSubscribers) {
                    val actualRole = activeRolesByUserId[owner.ownerUserId]
                    if (actualRole == null || actualRole != subscriber.role) {
                        unavailable.add(owner)
                        continue
                    }
                    when (evaluateAcpVisibility(connection, subscriber, acpVisibility)) {
                        AcpVisibilityEvaluation.Matched -> {
                            affected[owner] = AcpResourceInvalidation(
                                owner = owner,
                                previousWatermark = consumed.previous,
                                currentWatermark = consumed.current,
                            )
                        }
                        AcpVisibilityEvaluation.NotMatched -> {
                            unaffected.add(owner)
                        }
                        AcpVisibilityEvaluation.CustomRoleResolutionRequired -> {
                            rebuildRequired.add(owner)
                        }
                    }
                }

                TenantResourceConsumeResult.Consumed(
                    tenantId = tenantId,
                    previous = consumed.previous,
                    current = consumed.current,
                    bounds = consumed.bounds,
                    affectedOwners = affected,
                    unaffectedOwners = unaffected,
                    unavailableOwners = unavailable,
                    rebuildRequiredOwners = rebuildRequired,
                )
            }
        }
    }

    /**
     * Consumes `(fromWatermark, h_new]` once for active [tenantId] inside one primary RR RO
     * transaction, re-verifying every same-tenant subscriber in the same snapshot before filtering
     * `ResourceKind.Acp` invalidations.
     */
    public suspend fun consumeForTenant(
        tenantId: TenantId,
        subscribers: Collection<UserContext>,
        fromWatermark: ResourceWatermark,
        maxEntries: Int = ProjectionJournalLimits.MAX_RETAINED_BATCHES_PER_LANE,
    ): TenantResourceConsumeResult = withRepeatableReadOnly { jdbc ->
        consumeForTenant(jdbc, tenantId, subscribers, fromWatermark, maxEntries)
    }

    /**
     * Executes one confirmed single-caller resource consumption step on [cursor]:
     * - On uninitialized/rebuild-required cursor or lane discontinuity, invokes
     *   [onRebuildResourceCoverage] and confirms progress only when it returns a valid watermark.
     * - On authorized ACP invalidation, invokes [onAcpInvalidated] under an unconfirmed
     *   [ResourceAdvanceTicket] and advances [cursor] only after normal completion.
     * - On invisible tenant writes, emits no event and advances [cursor] independently.
     */
    public suspend fun pollForCaller(
        caller: UserContext,
        cursor: ResourceProjectionCursor,
        maxEntries: Int = ProjectionJournalLimits.MAX_RETAINED_BATCHES_PER_LANE,
        onAcpInvalidated: suspend (AcpResourceInvalidation) -> Unit,
        onRebuildResourceCoverage: suspend (ResourceCoverageRebuildSignal) -> ResourceWatermark?,
    ): CallerResourcePollOutcome {
        currentCoroutineContext().ensureActive()
        val owner = ProjectionOwner(tenantId = caller.tenantId, ownerUserId = caller.userId)
        require(cursor.scope.tenantId == caller.tenantId) {
            "ResourceProjectionCursor tenant (${cursor.scope.tenantId}) must match caller tenant (${caller.tenantId})."
        }
        require(cursor.owner == null || cursor.owner == owner) {
            "ResourceProjectionCursor owner (${cursor.owner}) must match caller owner ($owner)."
        }

        val from = cursor.confirmedWatermark
        if (from == null || cursor.rebuildRequired) {
            return when (val read = readWatermark(caller)) {
                is ResourceWatermarkReadResult.TenantUnavailable ->
                    CallerResourcePollOutcome.PrincipalUnavailable(owner)
                is ResourceWatermarkReadResult.RebuildResourceCoverageRequired -> {
                    val signal = ResourceCoverageRebuildSignal(
                        scope = read.scope,
                        reason = read.reason,
                        currentBounds = null,
                        continuityFailure = null,
                    )
                    cursor.markRebuildRequired(read.reason)
                    completeCallerRebuild(cursor, signal, onRebuildResourceCoverage)
                }
                is ResourceWatermarkReadResult.Ready -> {
                    val signal = ResourceCoverageRebuildSignal(
                        scope = ProjectionScope.TenantResource(read.tenantId),
                        reason = cursor.pendingRebuildReason ?: ProjectionResyncReason.LaneDiscontinuity,
                        currentBounds = read.bounds,
                        continuityFailure = null,
                    )
                    completeCallerRebuild(cursor, signal, onRebuildResourceCoverage)
                }
            }
        }

        return when (val consumed = consumeForCaller(caller, from, maxEntries)) {
            is CallerResourceConsumeResult.PrincipalUnavailable ->
                CallerResourcePollOutcome.PrincipalUnavailable(consumed.owner)
            is CallerResourceConsumeResult.RebuildResourceCoverageRequired -> {
                cursor.markRebuildRequired(consumed.signal.reason)
                completeCallerRebuild(cursor, consumed.signal, onRebuildResourceCoverage)
            }
            is CallerResourceConsumeResult.Consumed -> {
                if (!consumed.hasPositionAdvance) {
                    CallerResourcePollOutcome.NoChanges(consumed.current)
                } else {
                    val invalidation = consumed.acpInvalidation
                    val ticket = cursor.beginAdvance(consumed.previous, consumed.current)
                    if (invalidation == null) {
                        check(cursor.confirmAdvance(ticket)) {
                            "Failed to confirm eventless resource cursor advance for $owner: ${consumed.previous} -> ${consumed.current}."
                        }
                        CallerResourcePollOutcome.AdvancedWithoutEvent(consumed.previous, consumed.current)
                    } else {
                        try {
                            onAcpInvalidated(invalidation)
                        } catch (failure: Throwable) {
                            cursor.abortAdvance(ticket)
                            throw failure
                        }
                        check(cursor.confirmAdvance(ticket)) {
                            "Failed to confirm delivered ACP resource advance for $owner: ${consumed.previous} -> ${consumed.current}."
                        }
                        CallerResourcePollOutcome.Delivered(consumed.previous, consumed.current, invalidation)
                    }
                }
            }
        }
    }

    /**
     * Executes one confirmed tenant-shared resource consumption step on [cursor]:
     * - Requires a tenant-scoped cursor (`cursor.owner == null`) matching [tenantId].
     * - Delivers only authorized affected/unavailable/rebuild owners via [onDeliver] under an
     *   unconfirmed [ResourceAdvanceTicket] and advances [cursor] only after normal completion.
     * - Unmatched active owners receive no event while the tenant resource position still advances.
     */
    public suspend fun pollForTenant(
        tenantId: TenantId,
        subscribers: Collection<UserContext>,
        cursor: ResourceProjectionCursor,
        maxEntries: Int = ProjectionJournalLimits.MAX_RETAINED_BATCHES_PER_LANE,
        onDeliver: suspend (TenantResourceDelivery) -> Unit,
        onRebuildResourceCoverage: suspend (ResourceCoverageRebuildSignal) -> ResourceWatermark?,
    ): TenantResourcePollOutcome {
        currentCoroutineContext().ensureActive()
        require(cursor.scope.tenantId == tenantId) {
            "ResourceProjectionCursor tenant (${cursor.scope.tenantId}) must match tenantId ($tenantId)."
        }
        require(cursor.owner == null) {
            "Tenant-shared pollForTenant requires an owner-unbound ResourceProjectionCursor (got owner=${cursor.owner})."
        }
        normalizeTenantSubscribers(tenantId, subscribers)

        val from = cursor.confirmedWatermark
        if (from == null || cursor.rebuildRequired) {
            return when (val read = readWatermark(tenantId)) {
                is ResourceWatermarkReadResult.TenantUnavailable ->
                    TenantResourcePollOutcome.TenantUnavailable(tenantId)
                is ResourceWatermarkReadResult.RebuildResourceCoverageRequired -> {
                    val signal = ResourceCoverageRebuildSignal(
                        scope = read.scope,
                        reason = read.reason,
                        currentBounds = null,
                        continuityFailure = null,
                    )
                    cursor.markRebuildRequired(read.reason)
                    completeTenantRebuild(cursor, signal, onRebuildResourceCoverage)
                }
                is ResourceWatermarkReadResult.Ready -> {
                    val signal = ResourceCoverageRebuildSignal(
                        scope = ProjectionScope.TenantResource(read.tenantId),
                        reason = cursor.pendingRebuildReason ?: ProjectionResyncReason.LaneDiscontinuity,
                        currentBounds = read.bounds,
                        continuityFailure = null,
                    )
                    completeTenantRebuild(cursor, signal, onRebuildResourceCoverage)
                }
            }
        }

        return when (val consumed = consumeForTenant(tenantId, subscribers, from, maxEntries)) {
            is TenantResourceConsumeResult.TenantUnavailable ->
                TenantResourcePollOutcome.TenantUnavailable(consumed.tenantId)
            is TenantResourceConsumeResult.RebuildResourceCoverageRequired -> {
                cursor.markRebuildRequired(consumed.signal.reason)
                completeTenantRebuild(cursor, consumed.signal, onRebuildResourceCoverage)
            }
            is TenantResourceConsumeResult.Consumed -> {
                if (!consumed.hasPositionAdvance) {
                    TenantResourcePollOutcome.NoChanges(consumed.current)
                } else {
                    val hasDelivery = consumed.affectedOwners.isNotEmpty() ||
                        consumed.unavailableOwners.isNotEmpty() ||
                        consumed.rebuildRequiredOwners.isNotEmpty()
                    val ticket = cursor.beginAdvance(consumed.previous, consumed.current)
                    if (!hasDelivery) {
                        check(cursor.confirmAdvance(ticket)) {
                            "Failed to confirm eventless tenant resource cursor advance for $tenantId: ${consumed.previous} -> ${consumed.current}."
                        }
                        TenantResourcePollOutcome.AdvancedWithoutEvent(consumed.previous, consumed.current)
                    } else {
                        val delivery = TenantResourceDelivery(
                            tenantId = consumed.tenantId,
                            previous = consumed.previous,
                            current = consumed.current,
                            bounds = consumed.bounds,
                            affectedOwners = consumed.affectedOwners,
                            unavailableOwners = consumed.unavailableOwners,
                            rebuildRequiredOwners = consumed.rebuildRequiredOwners,
                        )
                        try {
                            onDeliver(delivery)
                        } catch (failure: Throwable) {
                            cursor.abortAdvance(ticket)
                            throw failure
                        }
                        check(cursor.confirmAdvance(ticket)) {
                            "Failed to confirm delivered tenant resource advance for $tenantId: ${consumed.previous} -> ${consumed.current}."
                        }
                        TenantResourcePollOutcome.Delivered(delivery)
                    }
                }
            }
        }
    }

    private suspend fun <T> withRepeatableReadOnly(block: (Connection) -> T): T {
        currentCoroutineContext().ensureActive()
        return database.suspendTransaction(
            isolation = PostgresTransactionIsolation.RepeatableReadReadOnly,
            dispatcher = dispatcher,
        ) {
            block(connection.connection as Connection)
        }
    }

    private suspend fun completeCallerRebuild(
        cursor: ResourceProjectionCursor,
        signal: ResourceCoverageRebuildSignal,
        onRebuildResourceCoverage: suspend (ResourceCoverageRebuildSignal) -> ResourceWatermark?,
    ): CallerResourcePollOutcome {
        val rebuiltAt = onRebuildResourceCoverage(signal)
            ?: return CallerResourcePollOutcome.RebuildPending(signal)
        validateRebuiltWatermark(signal, rebuiltAt)
        cursor.confirmResourceCoverageRebuilt(rebuiltAt)
        return CallerResourcePollOutcome.Rebuilt(rebuiltAt)
    }

    private suspend fun completeTenantRebuild(
        cursor: ResourceProjectionCursor,
        signal: ResourceCoverageRebuildSignal,
        onRebuildResourceCoverage: suspend (ResourceCoverageRebuildSignal) -> ResourceWatermark?,
    ): TenantResourcePollOutcome {
        val rebuiltAt = onRebuildResourceCoverage(signal)
            ?: return TenantResourcePollOutcome.RebuildPending(signal)
        validateRebuiltWatermark(signal, rebuiltAt)
        cursor.confirmResourceCoverageRebuilt(rebuiltAt)
        return TenantResourcePollOutcome.Rebuilt(rebuiltAt)
    }

    private fun validateRebuiltWatermark(
        signal: ResourceCoverageRebuildSignal,
        rebuiltAt: ResourceWatermark,
    ) {
        val bounds = signal.currentBounds ?: return
        require(rebuiltAt >= bounds.retainedFrom) {
            "Rebuilt resource watermark (${rebuiltAt.position}) for ${signal.scope} fell behind retained_from (${bounds.retainedFrom.position})."
        }
    }

    private fun evaluateAcpVisibility(
        connection: Connection,
        caller: UserContext,
        visibility: ResourceVisibilityScope,
    ): AcpVisibilityEvaluation {
        if (caller.tenantId != visibility.tenantId) {
            return AcpVisibilityEvaluation.NotMatched
        }
        if (visibility.matches(caller = caller, callerCustomRoles = emptySet())) {
            return AcpVisibilityEvaluation.Matched
        }
        val hasCustomRoles = visibility.affectedRoles.any { it is RoleRef.Custom }
        if (!hasCustomRoles) {
            return AcpVisibilityEvaluation.NotMatched
        }
        val resolver = customRoleResolver ?: return AcpVisibilityEvaluation.CustomRoleResolutionRequired
        val customRoles = resolver.resolveCustomRoles(connection, caller)
        for (role in customRoles) {
            check(role.tenantId == caller.tenantId) {
                "Resolved custom role tenant (${role.tenantId}) must match caller tenant (${caller.tenantId})."
            }
        }
        return if (visibility.matches(caller = caller, callerCustomRoles = customRoles)) {
            AcpVisibilityEvaluation.Matched
        } else {
            AcpVisibilityEvaluation.NotMatched
        }
    }

    private fun normalizeTenantSubscribers(
        tenantId: TenantId,
        subscribers: Collection<UserContext>,
    ): Map<ProjectionOwner, UserContext> {
        val byOwner = LinkedHashMap<ProjectionOwner, UserContext>(subscribers.size)
        for (subscriber in subscribers) {
            require(subscriber.tenantId == tenantId) {
                "Subscriber tenant (${subscriber.tenantId}) must match resource tenant ($tenantId)."
            }
            val owner = ProjectionOwner(tenantId = subscriber.tenantId, ownerUserId = subscriber.userId)
            val previous = byOwner.putIfAbsent(owner, subscriber)
            if (previous != null) {
                require(previous == subscriber) {
                    "Conflicting UserContext roles for subscriber $owner: ${previous.role} vs ${subscriber.role}."
                }
            }
        }
        return byOwner
    }

    private fun loadActiveTenantMemberRoles(
        connection: Connection,
        tenantId: TenantId,
        userIds: List<UserId>,
    ): Map<UserId, TenantRole> {
        if (userIds.isEmpty()) return emptyMap()
        val idArray = connection.createArrayOf("text", userIds.map { it.value }.toTypedArray())
        try {
            val result = LinkedHashMap<UserId, TenantRole>(userIds.size)
            connection.prepareStatement(SelectActiveTenantMemberRolesSql).use { stmt ->
                stmt.setString(1, tenantId.value)
                stmt.setArray(2, idArray)
                stmt.executeQuery().use { rows ->
                    while (rows.next()) {
                        val userIdRaw = rows.getString(1) ?: continue
                        if (!validUserId(userIdRaw)) continue
                        val roleRaw = rows.getString(2) ?: continue
                        val role = parseTenantRoleOrNull(roleRaw) ?: continue
                        result[UserId(userIdRaw)] = role
                    }
                }
            }
            return result
        } finally {
            runCatching { idArray.free() }
        }
    }
}

private sealed interface AcpVisibilityEvaluation {
    data object Matched : AcpVisibilityEvaluation
    data object NotMatched : AcpVisibilityEvaluation
    data object CustomRoleResolutionRequired : AcpVisibilityEvaluation
}

private fun parseTenantRoleOrNull(raw: String): TenantRole? = when (raw) {
    "owner" -> TenantRole.Owner
    "admin" -> TenantRole.Admin
    "member" -> TenantRole.Member
    else -> null
}

private const val SetRepeatableReadOnlySql: String =
    "SET TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY"

private const val SelectActiveTenantMemberRolesSql: String = """
    SELECT u.user_id, u.tenant_role
    FROM users u
    JOIN tenants t ON t.tenant_id = u.tenant_id
    WHERE u.tenant_id = ?
      AND u.user_id = ANY(?)
      AND u.deleting_at IS NULL
      AND t.deleting_at IS NULL
"""
