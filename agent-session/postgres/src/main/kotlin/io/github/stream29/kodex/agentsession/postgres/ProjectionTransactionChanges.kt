package io.github.stream29.kodex.agentsession.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentIdentity
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentIndexFacts
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentProjectionLane
import io.github.stream29.kodex.app.sessioncatalog.contract.DurableAgentState
import io.github.stream29.kodex.app.sessioncatalog.contract.DurableVersionAdvance
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionChange
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionChangeSet
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionOwner
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionResyncReason
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionScope
import io.github.stream29.kodex.app.sessioncatalog.contract.ResourceVisibilityScope
import io.github.stream29.kodex.app.sessioncatalog.contract.RootIndexFacts
import io.github.stream29.kodex.app.sessioncatalog.contract.ScheduleIdentity
import io.github.stream29.kodex.app.sessioncatalog.contract.ScheduleIndexFacts
import io.github.stream29.kodex.app.sessioncatalog.contract.ScheduleProjection
import io.github.stream29.kodex.app.sessioncatalog.contract.ScheduleVersionAdvance
import io.github.stream29.kodex.app.sessioncatalog.contract.mergeCommittedTurnClock
import io.github.stream29.kodex.app.sessioncatalog.contract.owner
import io.github.stream29.kodex.eventbus.contract.DynamicEventErrorCode
import io.github.stream29.kodex.eventbus.contract.DynamicEventException
import io.github.stream29.kodex.identity.ResourceKind
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.RoleRef
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.UserId
import io.github.stream29.kodex.identity.validUserId
import io.github.stream29.kodex.scheduler.postgres.MaxBoundedHintKeys
import io.github.stream29.kodex.scheduler.postgres.hintPersonalProjectionAfterCommit
import io.github.stream29.kodex.scheduler.postgres.hintResourceProjectionAfterCommit
import org.jetbrains.exposed.v1.core.Key
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.sql.Connection
import java.util.IdentityHashMap

/** Fixed single lane index (`0`) for tenant-scoped resource changes (`projection_lane.scope_kind = 'tenant_resource'`). */
public const val TenantResourceJournalLane: Int = 0

/**
 * Non-sensitive routing targets captured by [ProjectionTransactionChanges.flush] for post-commit
 * durable wakeup hints (§2.6, U11).
 *
 * Carries only canonical owner/tenant IDs — never change payloads, durable snapshots, watermarks,
 * or authorization grants.
 */
public data class ProjectionCommitHintTargets(
    public val personalOwners: Set<ProjectionOwner> = emptySet(),
    public val resourceTenants: Set<TenantId> = emptySet(),
) {
    public val isEmpty: Boolean
        get() = personalOwners.isEmpty() && resourceTenants.isEmpty()
}

private val EmptyProjectionCommitHintTargets: ProjectionCommitHintTargets = ProjectionCommitHintTargets()

private const val CanonicalUuidLength: Int = 36
private const val PersonalHintKeyLength: Int = CanonicalUuidLength + 1 + CanonicalUuidLength

/**
 * Compact, non-sensitive wire codec for bounded durable projection commit hints (§2.6, U11).
 *
 * Encodes only canonical lowercase UUIDs:
 * - Personal owner: `"<tenantUuid>:<ownerUserUuid>"` (73 ASCII chars)
 * - Tenant resource: `"<tenantUuid>"` (36 ASCII chars)
 */
public object ProjectionCommitHintKeys {
    public fun encodePersonalOwner(owner: ProjectionOwner): String =
        "${owner.tenantId.value}:${owner.ownerUserId.value}"

    public fun decodePersonalOwnerOrNull(raw: String): ProjectionOwner? {
        if (raw.length != PersonalHintKeyLength || raw[CanonicalUuidLength] != ':') return null
        val tenantRaw = raw.substring(0, CanonicalUuidLength)
        val userRaw = raw.substring(CanonicalUuidLength + 1)
        if (!validUserId(tenantRaw) || !validUserId(userRaw)) return null
        return ProjectionOwner(
            tenantId = TenantId(tenantRaw),
            ownerUserId = UserId(userRaw),
        )
    }

    public fun encodeResourceTenant(tenantId: TenantId): String = tenantId.value

    public fun decodeResourceTenantOrNull(raw: String): TenantId? =
        if (validUserId(raw)) TenantId(raw) else null
}

private val TxProjectionChangesKey: Key<ProjectionTransactionChanges> = Key()

private val ActiveConnectionCollectorsLock: Any = Any()
private val ActiveConnectionCollectors: IdentityHashMap<Connection, ProjectionTransactionChanges> = IdentityHashMap()

/**
 * Advances a committed [DurableAgentState] toward [candidate] while enforcing §1.3 / §2.2 rules:
 * - Returns `null` when all outward durable facts are unchanged (no version bump, no `AgentUpsert`).
 * - Returns the advanced state carrying `previous.durableVersion + 1L` when facts changed.
 * - Throws [DynamicEventException] with [DynamicEventErrorCode.GenerationExhausted] at [Long.MAX_VALUE]
 *   without wrapping around.
 */
public fun advanceDurableStateOrThrow(
    previous: DurableAgentState,
    candidate: DurableAgentState,
): DurableAgentState? = when (val advance = previous.advanceTo(candidate)) {
    is DurableVersionAdvance.Unchanged -> null
    is DurableVersionAdvance.Advanced -> advance.state
    DurableVersionAdvance.GenerationExhausted -> throw DynamicEventException(
        DynamicEventErrorCode.GenerationExhausted,
        "Agent ${previous.identity.agentId} durable_version is exhausted.",
    )
}

/**
 * Advances a committed [ScheduleProjection] toward [candidate] while enforcing §2.5 rules:
 * - Returns `null` when outward schedule facts are unchanged (e.g., ordinary job claim/renew).
 * - Returns the advanced projection carrying `previous.version + 1L` when facts changed.
 * - Throws [DynamicEventException] with [DynamicEventErrorCode.GenerationExhausted] at [Long.MAX_VALUE]
 *   without wrapping around.
 */
public fun advanceScheduleProjectionOrThrow(
    previous: ScheduleProjection,
    candidate: ScheduleProjection,
): ScheduleProjection? = when (val advance = previous.advanceTo(candidate)) {
    is ScheduleVersionAdvance.Unchanged -> null
    is ScheduleVersionAdvance.Advanced -> advance.projection
    ScheduleVersionAdvance.GenerationExhausted -> throw DynamicEventException(
        DynamicEventErrorCode.GenerationExhausted,
        "Schedule ${previous.scheduleId} version is exhausted.",
    )
}

/**
 * Single transaction-local projection change collector shared by Exposed [JdbcTransaction] and raw
 * JDBC [Connection] writers (§2.2, §2.3, §2.6).
 *
 * Contract invariants:
 * - Bound strictly to one caller-owned active read-write JDBC [Connection]; never creates, commits,
 *   or rolls back transactions and never executes SQL outside the single [flush] delegation to
 *   same-package `appendProjectionBatch(connection, batches)`.
 * - Preserves all pre-transaction old index contributions, intermediate multi-step scopes, creation
 *   followed by deletion in the same transaction (`createdInBatch`), and deletion facts across all
 *   affected `(scope, lane)` buckets.
 * - Skips journal delivery ONLY for principals explicitly confirmed deleted inside this transaction
 *   ([markUserDeleted], [markTenantDeleted]); still-active principals are always forwarded so a
 *   missing `projection_lane` row fails the transaction instead of silently dropping changes.
 * - Emits lane batches sorted strictly in canonical `projection_lane` primary-key lock order
 *   `(scope COLLATE "C" ASC, lane ASC)` and flushes at most once per transaction.
 * - Permanently forbids upstream locks, further mutations, or duplicate [flush] calls once lane
 *   acquisition begins.
 */
public class ProjectionTransactionChanges internal constructor(
    private val connection: Connection,
) {
    private enum class Lifecycle {
        Collecting,
        Flushing,
        Flushed,
        Failed,
    }

    private var lifecycle: Lifecycle = Lifecycle.Collecting
    private val lanes: LinkedHashMap<JournalKey, LaneAccumulator> = LinkedHashMap()
    private val deletedUsers: LinkedHashSet<ProjectionOwner> = LinkedHashSet()
    private val deletedTenants: LinkedHashSet<TenantId> = LinkedHashSet()
    private var flushedHints: ProjectionCommitHintTargets = EmptyProjectionCommitHintTargets

    /**
     * Non-sensitive owner/tenant wakeup targets materialized once [flush] succeeds cleanly.
     * Remains empty prior to flush or if [flush] fails; never emits hints or performs I/O.
     */
    public val flushedHintTargets: ProjectionCommitHintTargets
        get() = flushedHints

    /** True only after [flush] has completed cleanly for this transaction. */
    public val isFlushed: Boolean
        get() = lifecycle == Lifecycle.Flushed

    /** True once [flush] has begun touching `projection_lane` (including after failure); forbids upstream locks. */
    public val hasTouchedProjectionLanes: Boolean
        get() = lifecycle != Lifecycle.Collecting

    /**
     * Enforces the §2.3 lock-order invariant that no upstream business lock or domain write may
     * occur after `projection_lane` acquisition has started in this transaction.
     */
    public fun assertBeforeLaneFlush(operation: String = "upstream lock or domain write") {
        check(lifecycle == Lifecycle.Collecting) {
            "Cannot perform $operation after projection_lane flush has started (state=$lifecycle)."
        }
    }

    /**
     * Marks personal owner [owner] as confirmed deleted in this transaction (whose `users` row
     * deletion cascades its 8 personal `projection_lane` rows). Only personal lanes for [owner]
     * are skipped on [flush]; the tenant's independent resource lane stays active unless
     * [markTenantDeleted] is also confirmed.
     */
    public fun markUserDeleted(owner: ProjectionOwner) {
        assertBeforeLaneFlush("markUserDeleted")
        deletedUsers.add(owner)
    }

    /**
     * Marks tenant [tenantId] as confirmed deleted in this transaction (whose `tenants` row
     * deletion cascades both its tenant resource lane and all personal lanes in [tenantId]).
     */
    public fun markTenantDeleted(tenantId: TenantId) {
        assertBeforeLaneFlush("markTenantDeleted")
        deletedTenants.add(tenantId)
    }

    /** Returns whether [scope] belongs to a principal explicitly confirmed deleted in this transaction. */
    public fun isScopeSkippedForDeletedPrincipal(scope: ProjectionScope): Boolean = when (scope) {
        is ProjectionScope.Personal -> scope.tenantId in deletedTenants || scope.owner in deletedUsers
        is ProjectionScope.TenantResource -> scope.tenantId in deletedTenants
    }

    /** Records any closed [ProjectionChange] into its target `(scope, lane)` bucket. */
    public fun record(change: ProjectionChange) {
        assertBeforeLaneFlush("record(${change::class.simpleName})")
        when (change) {
            is ProjectionChange.AgentUpsert ->
                laneFor(change.scope, change.lane.index).addAgentUpsert(change)

            is ProjectionChange.AgentRemoved ->
                laneFor(change.scope, change.lane.index).addAgentRemoved(change)

            is ProjectionChange.TreeRemoved ->
                laneFor(change.scope, change.lane.index).addTreeRemoved(change)

            is ProjectionChange.ScheduleUpsert ->
                laneFor(change.scope, change.lane.index).addScheduleUpsert(change)

            is ProjectionChange.ScheduleRemoved ->
                laneFor(change.scope, change.lane.index).addScheduleRemoved(change)

            is ProjectionChange.TurnBindingChanged ->
                laneFor(change.scope, change.lane.index).addTurnBindingChanged(change)

            is ProjectionChange.ResourceChanged ->
                laneFor(change.scope, TenantResourceJournalLane).addResourceChanged(change)

            is ProjectionChange.ScopeResyncRequired -> when (val scope = change.scope) {
                is ProjectionScope.Personal -> recordAllPersonalLanesResync(scope.owner, change.reason)
                is ProjectionScope.TenantResource -> recordTenantResourceResync(scope.tenantId, change.reason)
            }
        }
    }

    public fun recordAgentUpsert(
        identity: AgentIdentity,
        previousIndexFacts: AgentIndexFacts?,
        durable: DurableAgentState,
        committedTurnClock: TurnClock,
    ) {
        record(
            ProjectionChange.AgentUpsert(
                identity = identity,
                previousIndexFacts = previousIndexFacts,
                durable = durable,
                committedTurnClock = committedTurnClock,
            ),
        )
    }

    public fun recordAgentRemoved(
        identity: AgentIdentity,
        previousIndexFacts: AgentIndexFacts,
        lastDurableVersion: Long,
    ) {
        record(
            ProjectionChange.AgentRemoved(
                identity = identity,
                previousIndexFacts = previousIndexFacts,
                lastDurableVersion = lastDurableVersion,
            ),
        )
    }

    public fun recordTreeRemoved(
        owner: ProjectionOwner,
        rootAgentId: AgentId,
        previousRootIndexFacts: RootIndexFacts,
    ) {
        record(
            ProjectionChange.TreeRemoved(
                owner = owner,
                rootAgentId = rootAgentId,
                previousRootIndexFacts = previousRootIndexFacts,
            ),
        )
    }

    public fun recordScheduleUpsert(
        identity: ScheduleIdentity,
        previousIndexFacts: ScheduleIndexFacts?,
        projection: ScheduleProjection,
    ) {
        record(
            ProjectionChange.ScheduleUpsert(
                identity = identity,
                previousIndexFacts = previousIndexFacts,
                projection = projection,
            ),
        )
    }

    public fun recordScheduleRemoved(
        identity: ScheduleIdentity,
        previousIndexFacts: ScheduleIndexFacts,
    ) {
        record(
            ProjectionChange.ScheduleRemoved(
                identity = identity,
                previousIndexFacts = previousIndexFacts,
            ),
        )
    }

    public fun recordTurnBindingChanged(
        identity: AgentIdentity,
        committedTurnClock: TurnClock,
    ) {
        record(
            ProjectionChange.TurnBindingChanged(
                identity = identity,
                committedTurnClock = committedTurnClock,
            ),
        )
    }

    public fun recordResourceChanged(
        affectedVisibility: ResourceVisibilityScope,
        resourceKind: ResourceKind = ResourceKind.Acp,
    ) {
        record(
            ProjectionChange.ResourceChanged(
                affectedVisibility = affectedVisibility,
                resourceKind = resourceKind,
            ),
        )
    }

    public fun recordPersonalResync(
        owner: ProjectionOwner,
        lane: AgentProjectionLane,
        reason: ProjectionResyncReason,
    ) {
        assertBeforeLaneFlush("recordPersonalResync")
        val scope = ProjectionScope.Personal(owner)
        laneFor(scope, lane.index).markResync(scope, reason)
    }

    public fun recordAllPersonalLanesResync(
        owner: ProjectionOwner,
        reason: ProjectionResyncReason,
    ) {
        assertBeforeLaneFlush("recordAllPersonalLanesResync")
        val scope = ProjectionScope.Personal(owner)
        for (lane in AgentProjectionLane.All) {
            laneFor(scope, lane.index).markResync(scope, reason)
        }
    }

    public fun recordTenantResourceResync(
        tenantId: TenantId,
        reason: ProjectionResyncReason,
    ) {
        assertBeforeLaneFlush("recordTenantResourceResync")
        val scope = ProjectionScope.TenantResource(tenantId)
        laneFor(scope, TenantResourceJournalLane).markResync(scope, reason)
    }

    /**
     * Materializes the pending per-lane [ProjectionChangeSet] map after skipping confirmed-deleted
     * principals and sorting keys in canonical `projection_lane` lock order `(scope COLLATE "C" ASC, lane ASC)`.
     */
    internal fun buildBatches(): Map<JournalKey, ProjectionChangeSet> {
        if (lanes.isEmpty()) return emptyMap()
        val pending = ArrayList<Pair<JournalKey, ProjectionChangeSet>>(lanes.size)
        for ((key, accumulator) in lanes) {
            if (isScopeSkippedForDeletedPrincipal(key.scope)) continue
            val changeSet = accumulator.toChangeSetOrNull() ?: continue
            pending.add(key to changeSet)
        }
        if (pending.isEmpty()) return emptyMap()
        pending.sortWith { (left, _), (right, _) -> compareJournalKeys(left, right) }
        val ordered = LinkedHashMap<JournalKey, ProjectionChangeSet>(pending.size)
        for ((key, changeSet) in pending) {
            ordered[key] = changeSet
        }
        return ordered
    }

    /**
     * Flushes all collected non-deleted-principal lane batches ONCE on the original transaction
     * [Connection] via same-package `appendProjectionBatch(connection, batches)`.
     *
     * Must be invoked strictly after all upstream domain locks and writes in the transaction have
     * completed and strictly before `COMMIT`. Any duplicate flush, closed/read-only/auto-commit
     * connection, or post-flush mutation fails closed with [IllegalStateException].
     */
    public fun flush() {
        check(lifecycle == Lifecycle.Collecting) {
            "ProjectionTransactionChanges.flush() may only run once per transaction (state=$lifecycle)."
        }
        check(!connection.isClosed) {
            "Cannot flush projection changes on a closed PostgreSQL Connection."
        }
        check(!connection.isReadOnly) {
            "Cannot flush projection changes on a read-only PostgreSQL Connection."
        }
        check(!connection.autoCommit) {
            "Projection changes must flush inside an active PostgreSQL transaction (autoCommit=false)."
        }
        val batches = buildBatches()
        lifecycle = Lifecycle.Flushing
        try {
            if (batches.isNotEmpty()) {
                appendProjectionBatch(connection, batches)
            }
            flushedHints = buildFlushedHintTargets(batches)
            lifecycle = Lifecycle.Flushed
        } catch (failure: Throwable) {
            lifecycle = Lifecycle.Failed
            throw failure
        }
    }

    private fun buildFlushedHintTargets(
        batches: Map<JournalKey, ProjectionChangeSet>,
    ): ProjectionCommitHintTargets {
        if (batches.isEmpty() && deletedUsers.isEmpty() && deletedTenants.isEmpty()) {
            return EmptyProjectionCommitHintTargets
        }
        val personalOwners = LinkedHashSet<ProjectionOwner>()
        val resourceTenants = LinkedHashSet<TenantId>()
        for (key in batches.keys) {
            when (val scope = key.scope) {
                is ProjectionScope.Personal -> personalOwners.add(scope.owner)
                is ProjectionScope.TenantResource -> resourceTenants.add(scope.tenantId)
            }
        }
        personalOwners.addAll(deletedUsers)
        resourceTenants.addAll(deletedTenants)
        return ProjectionCommitHintTargets(
            personalOwners = personalOwners,
            resourceTenants = resourceTenants,
        )
    }

    private fun laneFor(scope: ProjectionScope, lane: Int): LaneAccumulator =
        lanes.getOrPut(JournalKey(scope = scope, lane = lane)) { LaneAccumulator(scope) }

    public companion object {
        /**
         * Creates a standalone collector bound to raw JDBC [connection] for callers that manage the
         * transaction lifecycle manually and call [flush] once right before `connection.commit()`.
         */
        public fun forConnection(connection: Connection): ProjectionTransactionChanges =
            ProjectionTransactionChanges(connection)
    }
}

/**
 * Runs [block] inside the caller's existing Exposed [JdbcTransaction] with a single transaction-local
 * [ProjectionTransactionChanges] collector, flushing all collected changes once on the underlying
 * JDBC [Connection] immediately after [block] finishes and before Exposed commits.
 *
 * Rejects nested collectors and duplicate flushes in the same [JdbcTransaction]; once `projection_lane`
 * flush starts, the transaction retains its post-lane guard until transaction completion so subsequent
 * upstream locks or duplicate flushes fail closed.
 */
public fun <T> JdbcTransaction.withProjectionChanges(
    block: (ProjectionTransactionChanges) -> T,
): T {
    val existingTx = getUserData(TxProjectionChangesKey)
    if (existingTx != null) {
        if (existingTx.hasTouchedProjectionLanes) {
            error(
                "ProjectionTransactionChanges already flushed in this JdbcTransaction; duplicate flush and post-lane work are forbidden.",
            )
        } else {
            error(
                "Nested ProjectionTransactionChanges collector is forbidden inside one JdbcTransaction; reuse currentProjectionChanges().",
            )
        }
    }
    val jdbc = connection.connection as Connection
    val collector = ProjectionTransactionChanges(jdbc)
    registerConnectionCollector(jdbc, collector)
    putUserData(TxProjectionChangesKey, collector)
    return try {
        val result = block(collector)
        if (!collector.isFlushed) {
            collector.flush()
        }
        registerProjectionCommitHints(collector.flushedHintTargets)
        result
    } finally {
        unregisterConnectionCollector(jdbc, collector)
        if (!collector.hasTouchedProjectionLanes) {
            removeUserData(TxProjectionChangesKey)
        }
    }
}

private fun JdbcTransaction.registerProjectionCommitHints(targets: ProjectionCommitHintTargets) {
    populateProjectionCommitHints(
        targets = targets,
        addPersonalKey = { hintPersonalProjectionAfterCommit(it) },
        addResourceKey = { hintResourceProjectionAfterCommit(it) },
    )
}

/**
 * Offers flushed durable projection wakeup targets to [PostgresDatabase]'s bound commit-hint
 * receiver strictly after a raw-JDBC `connection.commit()` has succeeded (§2.6, U11).
 *
 * No-ops when [targets] is empty; reuses the exact bounded key-encoding and overflow rules as
 * Exposed [JdbcTransaction.withProjectionChanges].
 */
internal fun PostgresDatabase.offerProjectionCommitHintsAfterCommit(
    targets: ProjectionCommitHintTargets,
) {
    if (targets.isEmpty) return
    offerCommitHintsAfterCommit {
        populateProjectionCommitHints(
            targets = targets,
            addPersonalKey = { addPersonalProjectionKey(it) },
            addResourceKey = { addResourceProjectionKey(it) },
        )
    }
}

private fun populateProjectionCommitHints(
    targets: ProjectionCommitHintTargets,
    addPersonalKey: (String?) -> Unit,
    addResourceKey: (String?) -> Unit,
) {
    if (targets.isEmpty) return
    if (targets.personalOwners.size > MaxBoundedHintKeys) {
        addPersonalKey(null)
    } else {
        for (owner in targets.personalOwners) {
            addPersonalKey(ProjectionCommitHintKeys.encodePersonalOwner(owner))
        }
    }
    if (targets.resourceTenants.size > MaxBoundedHintKeys) {
        addResourceKey(null)
    } else {
        for (tenantId in targets.resourceTenants) {
            addResourceKey(ProjectionCommitHintKeys.encodeResourceTenant(tenantId))
        }
    }
}

/**
 * Runs [block] inside the caller's existing raw JDBC [Connection] transaction (`autoCommit = false`)
 * with a single transaction-local [ProjectionTransactionChanges] collector, flushing all collected
 * changes once on [this] [Connection] immediately after [block] returns (before the caller commits).
 *
 * Rejects nested collectors on the same [Connection] and always detaches the pooled [Connection]
 * in `finally` to prevent reference leaks.
 */
public fun <T> Connection.withProjectionChanges(
    block: (ProjectionTransactionChanges) -> T,
): T {
    val collector = ProjectionTransactionChanges(this)
    registerConnectionCollector(this, collector)
    return try {
        val result = block(collector)
        if (!collector.isFlushed) {
            collector.flush()
        }
        result
    } finally {
        unregisterConnectionCollector(this, collector)
    }
}

/** Returns the active [ProjectionTransactionChanges] bound to this [JdbcTransaction] (or its underlying [Connection]), or `null`. */
public fun JdbcTransaction.currentProjectionChangesOrNull(): ProjectionTransactionChanges? =
    getUserData(TxProjectionChangesKey) ?: (connection.connection as Connection).currentProjectionChangesOrNull()

/** Returns the active [ProjectionTransactionChanges] bound to this [JdbcTransaction], throwing if absent. */
public fun JdbcTransaction.currentProjectionChanges(): ProjectionTransactionChanges =
    checkNotNull(currentProjectionChangesOrNull()) {
        "No active ProjectionTransactionChanges bound to this JdbcTransaction."
    }

/** Returns the active [ProjectionTransactionChanges] bound to this JDBC [Connection], or `null`. */
public fun Connection.currentProjectionChangesOrNull(): ProjectionTransactionChanges? =
    synchronized(ActiveConnectionCollectorsLock) { ActiveConnectionCollectors[this] }

/** Returns the active [ProjectionTransactionChanges] bound to this JDBC [Connection], throwing if absent. */
public fun Connection.currentProjectionChanges(): ProjectionTransactionChanges =
    checkNotNull(currentProjectionChangesOrNull()) {
        "No active ProjectionTransactionChanges bound to this Connection."
    }

/** Fails closed if `projection_lane` flush has already started in this [JdbcTransaction] (§2.3 lock order). */
public fun JdbcTransaction.assertNoProjectionLaneLocked(operation: String = "upstream lock or domain write") {
    val txCollector = getUserData(TxProjectionChangesKey)
    if (txCollector != null) {
        txCollector.assertBeforeLaneFlush(operation)
        return
    }
    (connection.connection as Connection).assertNoProjectionLaneLocked(operation)
}

/** Fails closed if `projection_lane` flush has already started on this JDBC [Connection] (§2.3 lock order). */
public fun Connection.assertNoProjectionLaneLocked(operation: String = "upstream lock or domain write") {
    currentProjectionChangesOrNull()?.assertBeforeLaneFlush(operation)
}

private fun registerConnectionCollector(connection: Connection, collector: ProjectionTransactionChanges) {
    synchronized(ActiveConnectionCollectorsLock) {
        val existing = ActiveConnectionCollectors[connection]
        check(existing == null) {
            "Nested ProjectionTransactionChanges collector is forbidden on the same Connection; reuse currentProjectionChanges()."
        }
        ActiveConnectionCollectors[connection] = collector
    }
}

private fun unregisterConnectionCollector(connection: Connection, collector: ProjectionTransactionChanges) {
    synchronized(ActiveConnectionCollectorsLock) {
        if (ActiveConnectionCollectors[connection] === collector) {
            ActiveConnectionCollectors.remove(connection)
        }
    }
}

private data class ScheduleTreeKey(
    val scheduleId: Long,
    val rootAgentId: AgentId,
)

private sealed interface AgentTxState {
    val identity: AgentIdentity

    data class Upsert(
        override val identity: AgentIdentity,
        val lastDurable: DurableAgentState,
        val lastCommittedTurnClock: TurnClock,
        val lastChangeIndex: Int,
    ) : AgentTxState

    data class TurnBindingOnly(
        override val identity: AgentIdentity,
        val lastCommittedTurnClock: TurnClock,
        val lastChangeIndex: Int,
    ) : AgentTxState

    data class Removed(
        override val identity: AgentIdentity,
        val lastDurableVersion: Long,
    ) : AgentTxState
}

private sealed interface ScheduleTxState {
    data class Upsert(
        val lastProjection: ScheduleProjection,
        val lastChangeIndex: Int,
    ) : ScheduleTxState

    data object Removed : ScheduleTxState
}

private class LaneAccumulator(
    private val scope: ProjectionScope,
) {
    private val changes: ArrayList<ProjectionChange> = ArrayList()
    private val agents: LinkedHashMap<AgentId, AgentTxState> = LinkedHashMap()
    private val removedTrees: LinkedHashSet<AgentId> = LinkedHashSet()
    private val schedules: LinkedHashMap<ScheduleTreeKey, ScheduleTxState> = LinkedHashMap()
    private val resourceIndices: LinkedHashMap<ResourceKind, Int> = LinkedHashMap()
    private var resyncReason: ProjectionResyncReason? = null

    fun markResync(targetScope: ProjectionScope, reason: ProjectionResyncReason) {
        require(targetScope == scope) {
            "ScopeResyncRequired scope ($targetScope) must match lane scope ($scope)."
        }
        if (resyncReason == null) {
            resyncReason = reason
        }
        changes.clear()
        agents.clear()
        removedTrees.clear()
        schedules.clear()
        resourceIndices.clear()
    }

    fun addAgentUpsert(change: ProjectionChange.AgentUpsert) {
        if (resyncReason != null) return
        val rootId = change.identity.rootAgentId
        check(rootId !in removedTrees) {
            "Cannot record AgentUpsert for ${change.identity.agentId} after TreeRemoved for root $rootId."
        }
        val agentId = change.identity.agentId
        when (val existing = agents[agentId]) {
            null -> {
                val idx = changes.size
                changes.add(change)
                agents[agentId] = AgentTxState.Upsert(
                    identity = change.identity,
                    lastDurable = change.durable,
                    lastCommittedTurnClock = change.committedTurnClock,
                    lastChangeIndex = idx,
                )
            }

            is AgentTxState.Removed -> error(
                "Cannot record AgentUpsert for $agentId after AgentRemoved in the same transaction.",
            )

            is AgentTxState.TurnBindingOnly -> {
                require(existing.identity == change.identity) {
                    "Conflicting AgentIdentity for $agentId: ${existing.identity} vs ${change.identity}."
                }
                require(change.previousIndexFacts != null) {
                    "AgentUpsert following TurnBindingChanged for $agentId must carry non-null previousIndexFacts."
                }
                require(change.committedTurnClock.value >= existing.lastCommittedTurnClock.value) {
                    "Committed turn clock regressed for $agentId: ${existing.lastCommittedTurnClock} -> ${change.committedTurnClock}."
                }
                val mergedClock = mergeCommittedTurnClock(existing.lastCommittedTurnClock, change.committedTurnClock)
                val combined = change.copy(committedTurnClock = mergedClock)
                changes[existing.lastChangeIndex] = combined
                agents[agentId] = AgentTxState.Upsert(
                    identity = change.identity,
                    lastDurable = change.durable,
                    lastCommittedTurnClock = mergedClock,
                    lastChangeIndex = existing.lastChangeIndex,
                )
            }

            is AgentTxState.Upsert -> {
                require(existing.identity == change.identity) {
                    "Conflicting AgentIdentity for $agentId: ${existing.identity} vs ${change.identity}."
                }
                require(change.previousIndexFacts != null) {
                    "Subsequent AgentUpsert for $agentId in the same transaction must carry non-null previousIndexFacts."
                }
                require(change.durable.durableVersion >= existing.lastDurable.durableVersion) {
                    "Agent $agentId durableVersion regressed in transaction: ${existing.lastDurable.durableVersion} -> ${change.durable.durableVersion}."
                }
                require(change.committedTurnClock.value >= existing.lastCommittedTurnClock.value) {
                    "Committed turn clock regressed for $agentId: ${existing.lastCommittedTurnClock} -> ${change.committedTurnClock}."
                }
                val mergedClock = mergeCommittedTurnClock(existing.lastCommittedTurnClock, change.committedTurnClock)
                if (change.durable.durableVersion == existing.lastDurable.durableVersion) {
                    // §1.3 single-version-bump-per-tx: keep the original pre-tx previousIndexFacts and final durable state
                    // so ProjectionChangeSet never emits two differing durable states at the same durableVersion.
                    val prior = changes[existing.lastChangeIndex] as ProjectionChange.AgentUpsert
                    changes[existing.lastChangeIndex] = change.copy(
                        previousIndexFacts = prior.previousIndexFacts,
                        committedTurnClock = mergedClock,
                    )
                    agents[agentId] = existing.copy(
                        lastDurable = change.durable,
                        lastCommittedTurnClock = mergedClock,
                    )
                } else {
                    // Strictly advancing durableVersion: append to preserve all intermediate scopes (A -> B -> C).
                    val idx = changes.size
                    changes.add(change.copy(committedTurnClock = mergedClock))
                    agents[agentId] = AgentTxState.Upsert(
                        identity = change.identity,
                        lastDurable = change.durable,
                        lastCommittedTurnClock = mergedClock,
                        lastChangeIndex = idx,
                    )
                }
            }
        }
    }

    fun addAgentRemoved(change: ProjectionChange.AgentRemoved) {
        if (resyncReason != null) return
        val rootId = change.identity.rootAgentId
        check(rootId !in removedTrees) {
            "Cannot record AgentRemoved for ${change.identity.agentId} after TreeRemoved for root $rootId."
        }
        val agentId = change.identity.agentId
        when (val existing = agents[agentId]) {
            null -> Unit
            is AgentTxState.Removed -> error(
                "Duplicate AgentRemoved for $agentId in the same transaction.",
            )
            is AgentTxState.TurnBindingOnly -> {
                require(existing.identity == change.identity) {
                    "Conflicting AgentIdentity for $agentId: ${existing.identity} vs ${change.identity}."
                }
            }
            is AgentTxState.Upsert -> {
                require(existing.identity == change.identity) {
                    "Conflicting AgentIdentity for $agentId: ${existing.identity} vs ${change.identity}."
                }
                require(change.lastDurableVersion >= existing.lastDurable.durableVersion) {
                    "AgentRemoved.lastDurableVersion (${change.lastDurableVersion}) < prior durableVersion (${existing.lastDurable.durableVersion}) for $agentId."
                }
            }
        }
        // Keep any preceding AgentUpsert so foldPersonalChangeEntries preserves intermediate scopes and
        // createdInBatch (firstPreviousIndexFacts == null) when created and removed in the same transaction.
        changes.add(change)
        agents[agentId] = AgentTxState.Removed(change.identity, change.lastDurableVersion)
    }

    fun addTreeRemoved(change: ProjectionChange.TreeRemoved) {
        if (resyncReason != null) return
        val rootId = change.rootAgentId
        check(rootId !in removedTrees) {
            "Duplicate TreeRemoved for root $rootId in the same transaction."
        }
        when (val existingRoot = agents[rootId]) {
            null -> Unit
            is AgentTxState.Removed -> error(
                "Cannot record TreeRemoved for root $rootId after AgentRemoved for the same root.",
            )
            is AgentTxState.TurnBindingOnly -> {
                require(existingRoot.identity.isRoot && existingRoot.identity.owner == change.owner) {
                    "Conflicting root identity for TreeRemoved($rootId): ${existingRoot.identity}."
                }
            }
            is AgentTxState.Upsert -> {
                require(existingRoot.identity.isRoot && existingRoot.identity.owner == change.owner) {
                    "Conflicting root identity for TreeRemoved($rootId): ${existingRoot.identity}."
                }
            }
        }
        // Preserve all earlier tree changes before TreeRemoved so foldPersonalChangeEntries collects every
        // intermediate scope and preserves createdInBatch if the root was created in this transaction.
        changes.add(change)
        removedTrees.add(rootId)
    }

    fun addScheduleUpsert(change: ProjectionChange.ScheduleUpsert) {
        if (resyncReason != null) return
        val rootId = change.identity.rootAgentId
        check(rootId !in removedTrees) {
            "Cannot record ScheduleUpsert(${change.identity.scheduleId}) after TreeRemoved for root $rootId."
        }
        val key = ScheduleTreeKey(change.identity.scheduleId, rootId)
        when (val existing = schedules[key]) {
            null -> {
                val idx = changes.size
                changes.add(change)
                schedules[key] = ScheduleTxState.Upsert(
                    lastProjection = change.projection,
                    lastChangeIndex = idx,
                )
            }

            ScheduleTxState.Removed -> error(
                "Cannot record ScheduleUpsert for schedule ${change.identity.scheduleId} on root $rootId after ScheduleRemoved.",
            )

            is ScheduleTxState.Upsert -> {
                require(change.previousIndexFacts != null) {
                    "Subsequent ScheduleUpsert for schedule ${change.identity.scheduleId} on root $rootId must carry previousIndexFacts."
                }
                require(change.projection.version >= existing.lastProjection.version) {
                    "Schedule ${change.identity.scheduleId} version regressed: ${existing.lastProjection.version} -> ${change.projection.version}."
                }
                if (change.projection.version == existing.lastProjection.version) {
                    val prior = changes[existing.lastChangeIndex] as ProjectionChange.ScheduleUpsert
                    changes[existing.lastChangeIndex] = change.copy(previousIndexFacts = prior.previousIndexFacts)
                    schedules[key] = existing.copy(lastProjection = change.projection)
                } else {
                    val idx = changes.size
                    changes.add(change)
                    schedules[key] = ScheduleTxState.Upsert(
                        lastProjection = change.projection,
                        lastChangeIndex = idx,
                    )
                }
            }
        }
    }

    fun addScheduleRemoved(change: ProjectionChange.ScheduleRemoved) {
        if (resyncReason != null) return
        val rootId = change.identity.rootAgentId
        check(rootId !in removedTrees) {
            "Cannot record ScheduleRemoved(${change.identity.scheduleId}) after TreeRemoved for root $rootId."
        }
        val key = ScheduleTreeKey(change.identity.scheduleId, rootId)
        check(schedules[key] !== ScheduleTxState.Removed) {
            "Duplicate ScheduleRemoved for schedule ${change.identity.scheduleId} on root $rootId."
        }
        changes.add(change)
        schedules[key] = ScheduleTxState.Removed
    }

    fun addTurnBindingChanged(change: ProjectionChange.TurnBindingChanged) {
        if (resyncReason != null) return
        val rootId = change.identity.rootAgentId
        check(rootId !in removedTrees) {
            "Cannot record TurnBindingChanged for ${change.identity.agentId} after TreeRemoved for root $rootId."
        }
        val agentId = change.identity.agentId
        when (val existing = agents[agentId]) {
            null -> {
                val idx = changes.size
                changes.add(change)
                agents[agentId] = AgentTxState.TurnBindingOnly(
                    identity = change.identity,
                    lastCommittedTurnClock = change.committedTurnClock,
                    lastChangeIndex = idx,
                )
            }

            is AgentTxState.Removed -> error(
                "Cannot record TurnBindingChanged for $agentId after AgentRemoved in the same transaction.",
            )

            is AgentTxState.TurnBindingOnly -> {
                require(existing.identity == change.identity) {
                    "Conflicting AgentIdentity for $agentId: ${existing.identity} vs ${change.identity}."
                }
                require(change.committedTurnClock.value >= existing.lastCommittedTurnClock.value) {
                    "Committed turn clock regressed for $agentId: ${existing.lastCommittedTurnClock} -> ${change.committedTurnClock}."
                }
                val mergedClock = mergeCommittedTurnClock(existing.lastCommittedTurnClock, change.committedTurnClock)
                changes[existing.lastChangeIndex] = change.copy(committedTurnClock = mergedClock)
                agents[agentId] = existing.copy(lastCommittedTurnClock = mergedClock)
            }

            is AgentTxState.Upsert -> {
                require(existing.identity == change.identity) {
                    "Conflicting AgentIdentity for $agentId: ${existing.identity} vs ${change.identity}."
                }
                require(change.committedTurnClock.value >= existing.lastCommittedTurnClock.value) {
                    "Committed turn clock regressed for $agentId: ${existing.lastCommittedTurnClock} -> ${change.committedTurnClock}."
                }
                val mergedClock = mergeCommittedTurnClock(existing.lastCommittedTurnClock, change.committedTurnClock)
                val prior = changes[existing.lastChangeIndex] as ProjectionChange.AgentUpsert
                changes[existing.lastChangeIndex] = prior.copy(committedTurnClock = mergedClock)
                agents[agentId] = existing.copy(lastCommittedTurnClock = mergedClock)
            }
        }
    }

    fun addResourceChanged(change: ProjectionChange.ResourceChanged) {
        if (resyncReason != null) return
        val existingIndex = resourceIndices[change.resourceKind]
        if (existingIndex == null) {
            resourceIndices[change.resourceKind] = changes.size
            changes.add(change)
        } else {
            val prior = changes[existingIndex] as ProjectionChange.ResourceChanged
            val mergedOwners = LinkedHashSet<ResourceOwner>(
                prior.affectedVisibility.affectedOwners.size + change.affectedVisibility.affectedOwners.size,
            ).apply {
                addAll(prior.affectedVisibility.affectedOwners)
                addAll(change.affectedVisibility.affectedOwners)
            }
            val mergedRoles = LinkedHashSet<RoleRef>(
                prior.affectedVisibility.affectedRoles.size + change.affectedVisibility.affectedRoles.size,
            ).apply {
                addAll(prior.affectedVisibility.affectedRoles)
                addAll(change.affectedVisibility.affectedRoles)
            }
            changes[existingIndex] = ProjectionChange.ResourceChanged(
                affectedVisibility = ResourceVisibilityScope(
                    tenantId = prior.affectedVisibility.tenantId,
                    affectedOwners = mergedOwners,
                    affectedRoles = mergedRoles,
                ),
                resourceKind = change.resourceKind,
            )
        }
    }

    fun toChangeSetOrNull(): ProjectionChangeSet? {
        val resync = resyncReason
        if (resync != null) {
            return ProjectionChangeSet(
                changes = listOf(
                    ProjectionChange.ScopeResyncRequired(
                        scope = scope,
                        reason = resync,
                    ),
                ),
            )
        }
        if (changes.isEmpty()) return null
        return ProjectionChangeSet(changes = changes.toList())
    }
}

/** Canonical `projection_lane` primary-key order: `(scope COLLATE "C" ASC, lane ASC)` (§2.3). */
private fun compareJournalKeys(left: JournalKey, right: JournalKey): Int {
    val scopeCmp = compareUtf8UnsignedBytes(left.sqlScope, right.sqlScope)
    if (scopeCmp != 0) return scopeCmp
    return left.lane.compareTo(right.lane)
}

private fun compareUtf8UnsignedBytes(left: String, right: String): Int {
    val a = left.encodeToByteArray()
    val b = right.encodeToByteArray()
    val limit = minOf(a.size, b.size)
    for (i in 0 until limit) {
        val diff = (a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF)
        if (diff != 0) return diff
    }
    return a.size.compareTo(b.size)
}
