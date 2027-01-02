package io.github.stream29.kodex.agentsession.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentProjectionLane
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentRead
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentWatermark
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentWatermarkBounds
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionCoverageBudgets
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionOwner
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionResyncReason
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionScope
import io.github.stream29.kodex.identity.AgentAction
import io.github.stream29.kodex.identity.AgentScope
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.canAccessAgent
import io.github.stream29.kodex.identity.currentUserOrNull
import io.github.stream29.kodex.identity.originalAgentCaller
import io.github.stream29.kodex.identity.reviewAgentAccess
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.sql.Connection

/**
 * Validated G121 personal cold-entity batch request carrying `1..100` distinct personal agent IDs
 * in caller order (§5.3, §5.6).
 *
 * Strictly personal-workspace scoped: never crosses owners, never fabricates live state `L`, and
 * never queries Redis.
 */
public data class PersonalColdAgentBatchQuery(
    public val agentIds: List<AgentId>,
    public val includeRequiredAncestors: Boolean = false,
) {
    init {
        require(
            agentIds.size in ProjectionCoverageBudgets.MIN_TABS_BATCH_SIZE..ProjectionCoverageBudgets.MAX_TABS_BATCH_SIZE,
        ) {
            "PersonalColdAgentBatchQuery requires " +
                "${ProjectionCoverageBudgets.MIN_TABS_BATCH_SIZE}..${ProjectionCoverageBudgets.MAX_TABS_BATCH_SIZE} " +
                "distinct agentIds (got ${agentIds.size})."
        }
        val seen = HashSet<AgentId>(agentIds.size)
        for (agentId in agentIds) {
            require(seen.add(agentId)) {
                "PersonalColdAgentBatchQuery contains duplicate agentId=$agentId."
            }
        }
    }
}

/**
 * Validates a G121 personal batch request without throwing, returning `null` if empty, exceeding
 * [ProjectionCoverageBudgets.MAX_TABS_BATCH_SIZE] (`100`), or containing duplicate IDs (§5.6).
 */
public fun validatePersonalColdAgentBatchQueryOrNull(
    agentIds: List<AgentId>,
    includeRequiredAncestors: Boolean = false,
): PersonalColdAgentBatchQuery? {
    if (agentIds.size !in ProjectionCoverageBudgets.MIN_TABS_BATCH_SIZE..ProjectionCoverageBudgets.MAX_TABS_BATCH_SIZE) {
        return null
    }
    val seen = HashSet<AgentId>(agentIds.size)
    for (agentId in agentIds) {
        if (!seen.add(agentId)) {
            return null
        }
    }
    return PersonalColdAgentBatchQuery(
        agentIds = agentIds.toList(),
        includeRequiredAncestors = includeRequiredAncestors,
    )
}

/**
 * Per-ID lookup outcome inside a G121 personal cold-entity batch read (§5.3, §6.3).
 *
 * Strictly separates an owned durable read ([Found], carrying `D + committedTurnClock` without `L`)
 * from an absent or non-owned ID ([MissingOrInvisible], which is neither corruption nor proof of
 * global deletion). Row corruption fails the entire snapshot read closed via
 * [PersonalQuerySnapshotResult.Corrupted].
 */
public sealed interface PersonalColdAgentLookup {
    public val agentId: AgentId

    /** Authoritative owned durable projection `D` paired with independent PG `committedTurnClock` (no `L`). */
    public data class Found(
        public val read: AgentRead,
    ) : PersonalColdAgentLookup {
        public override val agentId: AgentId
            get() = read.identity.agentId
    }

    /** Requested ID does not exist or is not owned by this personal caller's `(tenantId, ownerUserId)`. */
    public data class MissingOrInvisible(
        public override val agentId: AgentId,
    ) : PersonalColdAgentLookup
}

/**
 * Authoritative G121 personal cold-entity batch read captured under one primary `REPEATABLE READ
 * READ ONLY` cut `Hq` (§5.3, §5.6, §6.3).
 *
 * [entries] matches the caller's exact `1..100` distinct ID order. When requested, [ancestors]
 * carries same-snapshot owned `parentAgentId` / `rootAgentId` [AgentRead]s needed for found
 * subagents not already present in [entries]. Never carries `LiveTurnState` (`L`) or internal PG
 * `turnOpen`/`cancellingHandoffPending` recovery flags.
 */
public data class PersonalColdAgentBatch(
    public val entries: List<PersonalColdAgentLookup>,
    public val ancestors: Map<AgentId, AgentRead> = emptyMap(),
) {
    public val foundById: Map<AgentId, AgentRead>
        get() = buildMap {
            for (entry in this@PersonalColdAgentBatch.entries) {
                if (entry is PersonalColdAgentLookup.Found) {
                    put(entry.agentId, entry.read)
                }
            }
        }

    public val missingOrInvisibleIds: Set<AgentId>
        get() = buildSet {
            for (entry in entries) {
                if (entry is PersonalColdAgentLookup.MissingOrInvisible) {
                    add(entry.agentId)
                }
            }
        }
}

/**
 * Outcome returned by a composable same-connection [PersonalQueryReader] executed inside
 * [PersonalQuerySnapshot] (§5.3).
 */
public sealed interface PersonalQueryReadOutcome<out T> {
    /** Bounded durable query read completed cleanly inside the active primary RR RO snapshot. */
    public data class Ready<out T>(
        public val value: T,
    ) : PersonalQueryReadOutcome<T>

    /** Durable row or structural invariant violation detected; fail closed without returning partial data. */
    public data class Corrupted(
        public val reason: ProjectionResyncReason = ProjectionResyncReason.JournalCorruption,
    ) : PersonalQueryReadOutcome<Nothing>
}

/**
 * Same-connection personal durable query reader executed inside [PersonalQuerySnapshot.execute]
 * (§5.3).
 *
 * Implementations must execute strictly read-only bounded queries on [PersonalQueryContext.connection]
 * without committing, rolling back, locking, opening secondary connections, touching `h_resource`,
 * reading Redis, or fabricating `LiveTurnState` (`L`).
 */
public fun interface PersonalQueryReader<out T> {
    public fun read(context: PersonalQueryContext): PersonalQueryReadOutcome<T>
}

/**
 * Verified primary `REPEATABLE READ READ ONLY` execution context for one personal workspace query
 * snapshot (§5.3, §5.6).
 *
 * Guarantees at construction time:
 * - [connection] is an active primary (`NOT pg_is_in_recovery()`) `REPEATABLE READ READ ONLY`
 *   transaction;
 * - [caller] is authorized strictly for self-only [AgentAction.Personal] (`AgentScope.Self`),
 *   active (`users.deleting_at IS NULL`, `tenants.deleting_at IS NULL`), and role-matched;
 * - [bounds] and [cut] (`Hq`) belong to [owner] and cover any requested `minWatermark` on all 8 lanes.
 */
public class PersonalQueryContext internal constructor(
    public val connection: Connection,
    public val caller: UserContext,
    public val owner: ProjectionOwner,
    public val bounds: AgentWatermarkBounds,
) {
    /** Authoritative 8-lane personal durable cut `Hq` captured in this primary RR RO snapshot (§5.3). */
    public val cut: AgentWatermark
        get() = bounds.tailWatermark

    /**
     * Reads bounded owned `D + committedTurnClock` ([AgentRead]) records for [agentIds] on this
     * exact primary RR RO [connection] (`<= 2048` IDs), strictly scoped to [owner].
     *
     * Reuses U11's [readOwnerAlignedAgentsOrNull] so absent/cross-owner IDs are omitted cleanly
     * while row corruption fails closed with [PersonalQueryReadOutcome.Corrupted]. Never constructs
     * `L` or exposes internal `turnOpen`/`cancellingHandoffPending` flags.
     */
    public fun readOwnedAgents(
        agentIds: Set<AgentId>,
    ): PersonalQueryReadOutcome<Map<AgentId, AgentRead>> {
        require(agentIds.size <= ProjectionCoverageBudgets.MAX_WORKSPACE_CATALOG_AGENTS) {
            "Personal owned agent batch size (${agentIds.size}) exceeds max ${ProjectionCoverageBudgets.MAX_WORKSPACE_CATALOG_AGENTS}."
        }
        if (agentIds.isEmpty()) {
            return PersonalQueryReadOutcome.Ready(emptyMap())
        }
        val snapshots = readOwnerAlignedAgentsOrNull(connection, owner, agentIds)
            ?: return PersonalQueryReadOutcome.Corrupted(ProjectionResyncReason.JournalCorruption)
        val reads = LinkedHashMap<AgentId, AgentRead>(snapshots.size)
        for ((agentId, snapshot) in snapshots) {
            reads[agentId] = snapshot.read
        }
        return PersonalQueryReadOutcome.Ready(reads)
    }

    /**
     * Executes a G121 personal cold-entity batch read (`1..100` distinct IDs) inside this exact
     * primary RR RO snapshot (§5.3, §5.6, §6.3).
     *
     * Preserves request order, returns [PersonalColdAgentLookup.Found] (`AgentRead(D, committedTurnClock)`)
     * vs [PersonalColdAgentLookup.MissingOrInvisible], optionally loads same-snapshot owned
     * `parentAgentId`/`rootAgentId` ancestors, and fails closed on row/hierarchy corruption.
     */
    public fun readColdAgents(
        query: PersonalColdAgentBatchQuery,
    ): PersonalQueryReadOutcome<PersonalColdAgentBatch> {
        val requestedSet = LinkedHashSet<AgentId>(query.agentIds.size)
        requestedSet.addAll(query.agentIds)
        val foundSnapshots = readOwnerAlignedAgentsOrNull(connection, owner, requestedSet)
            ?: return PersonalQueryReadOutcome.Corrupted(ProjectionResyncReason.JournalCorruption)

        val entries = ArrayList<PersonalColdAgentLookup>(query.agentIds.size)
        for (agentId in query.agentIds) {
            val snapshot = foundSnapshots[agentId]
            entries.add(
                if (snapshot != null) {
                    PersonalColdAgentLookup.Found(snapshot.read)
                } else {
                    PersonalColdAgentLookup.MissingOrInvisible(agentId)
                },
            )
        }

        if (!query.includeRequiredAncestors || foundSnapshots.isEmpty()) {
            return PersonalQueryReadOutcome.Ready(
                PersonalColdAgentBatch(
                    entries = entries,
                    ancestors = emptyMap(),
                ),
            )
        }

        val neededAncestorIds = LinkedHashSet<AgentId>()
        for (snapshot in foundSnapshots.values) {
            val identity = snapshot.identity
            if (!identity.isRoot) {
                identity.parentAgentId?.let { parentId ->
                    if (parentId !in foundSnapshots) {
                        neededAncestorIds.add(parentId)
                    }
                }
                if (identity.rootAgentId !in foundSnapshots) {
                    neededAncestorIds.add(identity.rootAgentId)
                }
            }
        }
        if (neededAncestorIds.isEmpty()) {
            return PersonalQueryReadOutcome.Ready(
                PersonalColdAgentBatch(
                    entries = entries,
                    ancestors = emptyMap(),
                ),
            )
        }
        val ancestorSnapshots = readOwnerAlignedAgentsOrNull(connection, owner, neededAncestorIds)
            ?: return PersonalQueryReadOutcome.Corrupted(ProjectionResyncReason.JournalCorruption)
        if (ancestorSnapshots.size != neededAncestorIds.size) {
            return PersonalQueryReadOutcome.Corrupted(ProjectionResyncReason.JournalCorruption)
        }
        val ancestors = LinkedHashMap<AgentId, AgentRead>(ancestorSnapshots.size)
        for (ancestorId in neededAncestorIds.sortedBy { it.value }) {
            val snapshot = ancestorSnapshots[ancestorId]
                ?: return PersonalQueryReadOutcome.Corrupted(ProjectionResyncReason.JournalCorruption)
            ancestors[ancestorId] = snapshot.read
        }
        return PersonalQueryReadOutcome.Ready(
            PersonalColdAgentBatch(
                entries = entries,
                ancestors = ancestors,
            ),
        )
    }
}

/**
 * Result of executing one authorized personal workspace query snapshot inside a single primary
 * `REPEATABLE READ READ ONLY` transaction (§5.3, §5.6).
 */
public sealed interface PersonalQuerySnapshotResult<out T> {
    /**
     * Query completed inside one primary RR RO snapshot at authoritative personal cut [cut] (`Hq`)
     * satisfying every lane of any requested `minWatermark` without touching `h_resource` or Redis.
     */
    public data class Ready<out T>(
        public val owner: ProjectionOwner,
        public val cut: AgentWatermark,
        public val bounds: AgentWatermarkBounds,
        public val value: T,
    ) : PersonalQuerySnapshotResult<T>

    /**
     * Caller is not authorized for self-only personal workspace reads (e.g. a manager acting on
     * another owner); never exposes any personal `H_agent` (`Hq`) or durable rows (§4.5, §5.3).
     */
    public data class Unauthorized(
        public val owner: ProjectionOwner,
    ) : PersonalQuerySnapshotResult<Nothing>

    /** Owner user or tenant is missing, deleting (`deleting_at IS NOT NULL`), or caller role drifted. */
    public data class PrincipalUnavailable(
        public val owner: ProjectionOwner,
    ) : PersonalQuerySnapshotResult<Nothing>

    /**
     * Observed primary RR cut [observedCut] (`Hq`) fell behind [requiredMinWatermark] (`H_start`) on
     * [behindLanes]; query aborted without returning a baseline earlier than `H_start` (§5.3 step 2).
     */
    public data class BehindMinimumWatermark(
        public val owner: ProjectionOwner,
        public val requiredMinWatermark: AgentWatermark,
        public val observedCut: AgentWatermark,
        public val behindLanes: Set<AgentProjectionLane>,
    ) : PersonalQuerySnapshotResult<Nothing> {
        init {
            require(behindLanes.isNotEmpty()) {
                "BehindMinimumWatermark requires at least one behind lane."
            }
        }
    }

    /** Active owner's personal lanes or durable projection rows failed structural integrity checks. */
    public data class Corrupted(
        public val scope: ProjectionScope.Personal,
        public val reason: ProjectionResyncReason,
        public val currentBounds: AgentWatermarkBounds? = null,
    ) : PersonalQuerySnapshotResult<Nothing>
}

/**
 * Authorized same-connection primary `REPEATABLE READ READ ONLY` snapshot entrypoint for personal
 * workspace queries (`G86`, `G120`, `G121`, personal `G106`, personal `G73`) and G121 cold-entity
 * batch reads (§5.3, §5.6).
 *
 * Invariants:
 * - Strictly enforces self-only [AgentAction.Personal] (`AgentScope.Self`) and rejects cross-owner
 *   manager impersonation without exposing `H_agent`.
 * - Verifies primary (`NOT pg_is_in_recovery()`) `REPEATABLE READ READ ONLY` isolation, principal
 *   liveness/role, and 8-lane personal watermark bounds (`Hq`) in the exact same transaction as
 *   [PersonalQueryReader.read]; never locks, writes, opens secondary connections, waits on
 *   `h_resource`, or reads Redis.
 * - Checks [minWatermark] (`H_start`) lane-by-lane before executing [PersonalQueryReader.read] so no
 *   query can return a baseline behind `H_start`.
 * - Returns durable `D` + independent `committedTurnClock` ([AgentRead]) only; never fabricates `L`
 *   or reads legacy nine-value `catalog_frontier` / legacy catalog snapshots.
 */
public object PersonalQuerySnapshot {
    /**
     * Executes [reader] inside the caller's already-open primary `REPEATABLE READ READ ONLY`
     * [connection], verifying self-only personal authorization, principal liveness/role, 8-lane
     * `Hq`, and optional per-lane [minWatermark] (`H_start`) in the same snapshot (§5.3).
     */
    public fun <T> execute(
        connection: Connection,
        caller: UserContext,
        minWatermark: AgentWatermark? = null,
        reader: PersonalQueryReader<T>,
    ): PersonalQuerySnapshotResult<T> {
        val owner = ProjectionOwner(tenantId = caller.tenantId, ownerUserId = caller.userId)
        if (!isAuthorizedPersonalCaller(caller)) {
            return PersonalQuerySnapshotResult.Unauthorized(owner)
        }
        requirePrimaryRepeatableReadOnly(connection)
        val watermarkRead = ProjectionJournalReader.readPersonalWatermark(connection, caller)
        return when (watermarkRead) {
            is PersonalWatermarkReadResult.PrincipalUnavailable ->
                PersonalQuerySnapshotResult.PrincipalUnavailable(watermarkRead.owner)
            is PersonalWatermarkReadResult.ResyncRequired ->
                PersonalQuerySnapshotResult.Corrupted(
                    scope = watermarkRead.scope,
                    reason = watermarkRead.reason,
                )
            is PersonalWatermarkReadResult.Ready -> {
                val cut = watermarkRead.watermark
                if (minWatermark != null) {
                    val behindLanes = cut.uncoveredLanesFor(minWatermark)
                    if (behindLanes.isNotEmpty()) {
                        return PersonalQuerySnapshotResult.BehindMinimumWatermark(
                            owner = owner,
                            requiredMinWatermark = minWatermark,
                            observedCut = cut,
                            behindLanes = behindLanes,
                        )
                    }
                }
                val context = PersonalQueryContext(
                    connection = connection,
                    caller = caller,
                    owner = owner,
                    bounds = watermarkRead.bounds,
                )
                val outcome = reader.read(context)
                check(!connection.isClosed && !connection.autoCommit) {
                    "PersonalQueryReader must keep the caller's primary REPEATABLE READ READ ONLY transaction active."
                }
                when (outcome) {
                    is PersonalQueryReadOutcome.Ready ->
                        PersonalQuerySnapshotResult.Ready(
                            owner = owner,
                            cut = cut,
                            bounds = watermarkRead.bounds,
                            value = outcome.value,
                        )
                    is PersonalQueryReadOutcome.Corrupted ->
                        PersonalQuerySnapshotResult.Corrupted(
                            scope = ProjectionScope.Personal(owner),
                            reason = outcome.reason,
                            currentBounds = watermarkRead.bounds,
                        )
                }
            }
        }
    }

    /**
     * Opens one primary `REPEATABLE READ READ ONLY` transaction on [database] and runs [execute]
     * (§5.3). Rejects unauthorized cross-owner callers before acquiring a database connection.
     */
    public suspend fun <T> execute(
        database: PostgresDatabase,
        caller: UserContext,
        minWatermark: AgentWatermark? = null,
        dispatcher: CoroutineDispatcher = database.ioDispatcher,
        reader: PersonalQueryReader<T>,
    ): PersonalQuerySnapshotResult<T> {
        currentCoroutineContext().ensureActive()
        val owner = ProjectionOwner(tenantId = caller.tenantId, ownerUserId = caller.userId)
        if (!isAuthorizedPersonalCaller(caller)) {
            return PersonalQuerySnapshotResult.Unauthorized(owner)
        }
        return withPrimaryRepeatableReadOnly(database, dispatcher) { connection ->
            execute(
                connection = connection,
                caller = caller,
                minWatermark = minWatermark,
                reader = reader,
            )
        }
    }

    /**
     * Executes a G121 personal cold-entity batch read (`1..100` distinct personal IDs) on the
     * caller's already-open primary `REPEATABLE READ READ ONLY` [connection] (§5.3, §5.6).
     */
    public fun readColdAgentBatch(
        connection: Connection,
        caller: UserContext,
        query: PersonalColdAgentBatchQuery,
        minWatermark: AgentWatermark? = null,
    ): PersonalQuerySnapshotResult<PersonalColdAgentBatch> = execute(
        connection = connection,
        caller = caller,
        minWatermark = minWatermark,
    ) { context ->
        context.readColdAgents(query)
    }

    /**
     * Opens one primary `REPEATABLE READ READ ONLY` transaction on [database] to execute a G121
     * personal cold-entity batch read (`1..100` distinct personal IDs) aligned to cut `Hq`
     * (§5.3, §5.6).
     */
    public suspend fun readColdAgentBatch(
        database: PostgresDatabase,
        caller: UserContext,
        query: PersonalColdAgentBatchQuery,
        minWatermark: AgentWatermark? = null,
        dispatcher: CoroutineDispatcher = database.ioDispatcher,
    ): PersonalQuerySnapshotResult<PersonalColdAgentBatch> = execute(
        database = database,
        caller = caller,
        minWatermark = minWatermark,
        dispatcher = dispatcher,
    ) { context ->
        context.readColdAgents(query)
    }
}

private fun isAuthorizedPersonalCaller(caller: UserContext): Boolean {
    if (reviewAgentAccess(caller, AgentAction.Personal) != AgentScope.Self) {
        return false
    }
    if (!caller.canAccessAgent(caller, AgentAction.Personal)) {
        return false
    }
    val bound = currentUserOrNull() ?: return true
    val original = originalAgentCaller()
    if (bound != caller || original != caller) {
        return false
    }
    return original.canAccessAgent(caller, AgentAction.Personal)
}
