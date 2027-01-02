package io.github.stream29.kodex.agentstorage.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.TurnHandoffStatus
import io.github.stream29.kodex.agentstorage.contract.TurnStatus
import io.github.stream29.kodex.agentturn.contract.CommittedPgTurn
import io.github.stream29.kodex.eventbus.postgres.quotePostgresIdentifier
import io.github.stream29.kodex.identity.AgentAction
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.UserId
import io.github.stream29.kodex.identity.currentUserOrNull
import io.github.stream29.kodex.identity.originalAgentCaller
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.sql.Connection
import java.sql.ResultSet

/** Maximum bounded candidate batch size for §3.3 / §3.5 PostgreSQL recovery turn reads. */
public const val RecoveryTurnReadMaxBatchSize: Int = 128

/**
 * Single-snapshot PostgreSQL turn/handoff lookup result for one candidate in a bounded (`<= 128`)
 * §3.3 / §3.5 recovery batch read.
 *
 * Strictly separates an active in-scope row ([Visible]), a proven physical deletion on a trusted
 * primary write connection ([PhysicallyAbsent]), a physically present row whose owner user or
 * tenant is deleting ([OwnerDeleting]), and an inaccessible/out-of-scope/uncertain candidate
 * ([InaccessibleOrUnknown]). Callers must never map [OwnerDeleting] or [InaccessibleOrUnknown] to
 * physical deletion, clear Redis retained state from them, or fabricate `Idle` from `!turnOpen`.
 */
public sealed interface PostgresRecoveryTurnLookup {
    /**
     * Physically present agent row with an active non-deleting owner and tenant (and authorized in
     * caller scope when a `UserContext` is bound), carrying authoritative `(tenantId, ownerUserId,
     * revertClock, turnClock, turnOpen, cancellingHandoffPending)` from the single query snapshot.
     */
    public data class Visible(
        public val agentId: AgentId,
        public val tenantId: TenantId,
        public val ownerUserId: UserId,
        public val status: TurnHandoffStatus,
    ) : PostgresRecoveryTurnLookup {
        public val revertClock: RevertClock
            get() = status.revertClock

        public val turnClock: TurnClock
            get() = status.turnClock

        public val turnOpen: Boolean
            get() = status.turnOpen

        public val cancellingHandoffPending: Boolean
            get() = status.cancellingHandoffPending

        public val committedTurn: CommittedPgTurn
            get() = CommittedPgTurn(
                turnClock = status.turnClock,
                turnOpen = status.turnOpen,
                cancellingHandoffPending = status.cancellingHandoffPending,
            )
    }

    /**
     * Proven physically absent (`agents` row does not exist in `<schema>."agents"`) in a privileged
     * server read on the primary write connection with verified `current_schema()`, unqualified
     * table resolution, and `INSERT` privilege in the same SQL statement.
     */
    public data object PhysicallyAbsent : PostgresRecoveryTurnLookup

    /**
     * Physical `agents` row still exists in scope, but its owner user or tenant has
     * `deleting_at IS NOT NULL`. Not a physical deletion; callers must keep recovery blocked until
     * physical deletion removes the row.
     */
    public data object OwnerDeleting : PostgresRecoveryTurnLookup

    /**
     * Candidate is outside the requested/caller tenant or authorization scope, or visibility could
     * not prove physical absence under user-scoped access. Never emit absent or `Idle`.
     */
    public data object InaccessibleOrUnknown : PostgresRecoveryTurnLookup
}

private fun ResultSet.getStrictBooleanTrue(column: Int): Boolean {
    val value = getBoolean(column)
    return !wasNull() && value
}

private fun qualifiedRecoveryTable(schema: String, table: String): String =
    "${quotePostgresIdentifier(schema)}.${quotePostgresIdentifier(table)}"

private fun requireTrustedRecoveryTurnReadVisibility(
    rows: ResultSet,
    schema: String,
    qualifiedAgents: String,
    qualifiedUsers: String,
    qualifiedTenants: String,
) {
    if (!rows.getStrictBooleanTrue(1)) {
        throw PostgresFailure(
            kind = PostgresErrorKind.InsufficientPrivilege,
            sqlState = "42501",
            message = "PostgreSQL current_schema() does not match trusted schema '$schema' for recovery turn batch read.",
        )
    }
    if (!rows.getStrictBooleanTrue(2)) {
        throw PostgresFailure(
            kind = PostgresErrorKind.InsufficientPrivilege,
            sqlState = "42501",
            message = "PostgreSQL unqualified 'agents' does not resolve to $qualifiedAgents for recovery turn batch read.",
        )
    }
    if (!rows.getStrictBooleanTrue(3)) {
        throw PostgresFailure(
            kind = PostgresErrorKind.InsufficientPrivilege,
            sqlState = "42501",
            message = "Primary PostgreSQL role lacks INSERT privilege on $qualifiedAgents required by agents_access global visibility.",
        )
    }
    if (!rows.getStrictBooleanTrue(4)) {
        throw PostgresFailure(
            kind = PostgresErrorKind.InsufficientPrivilege,
            sqlState = "42501",
            message = "PostgreSQL unqualified 'users' does not resolve to $qualifiedUsers for recovery turn batch read.",
        )
    }
    if (!rows.getStrictBooleanTrue(5)) {
        throw PostgresFailure(
            kind = PostgresErrorKind.InsufficientPrivilege,
            sqlState = "42501",
            message = "PostgreSQL unqualified 'tenants' does not resolve to $qualifiedTenants for recovery turn batch read.",
        )
    }
}

/**
 * Reads authoritative single-snapshot PG turn/handoff facts for a bounded batch (`<= 128`) of
 * [agentIds] on [this] primary write connection (`READ COMMITTED`, one set query).
 *
 * - Verifies `current_schema()`, unqualified `agents`/`users`/`tenants` resolution, and `INSERT`
 *   privilege on `<schema>."agents"` in the same SQL statement so RLS, read-only sessions, or
 *   search_path drift can never masquerade as [PostgresRecoveryTurnLookup.PhysicallyAbsent].
 * - When a `UserContext` is bound (`currentUserOrNull() != null`), enforces tenant consistency and
 *   [agentScopeSql] (`AgentAction.Control`), mapping any non-visible candidate to
 *   [PostgresRecoveryTurnLookup.InaccessibleOrUnknown] (never [PostgresRecoveryTurnLookup.PhysicallyAbsent]).
 * - When invoked by the privileged server without a `UserContext`, classifies every requested ID as
 *   [PostgresRecoveryTurnLookup.Visible], [PostgresRecoveryTurnLookup.PhysicallyAbsent],
 *   [PostgresRecoveryTurnLookup.OwnerDeleting], or [PostgresRecoveryTurnLookup.InaccessibleOrUnknown]
 *   (when [tenantId] is non-null and the physical row belongs to another tenant).
 */
public fun Connection.readRecoveryTurnLookups(
    schema: String,
    agentIds: Collection<AgentId>,
    tenantId: TenantId? = null,
    queryTimeoutSeconds: Int = PhysicalAgentQueryTimeoutSeconds,
): Map<AgentId, PostgresRecoveryTurnLookup> {
    require(agentIds.size <= RecoveryTurnReadMaxBatchSize) {
        "Recovery turn batch read size ${agentIds.size} exceeds max $RecoveryTurnReadMaxBatchSize."
    }
    check(!isClosed) { "PostgreSQL connection is closed." }
    check(!isReadOnly) { "Recovery turn batch read requires the primary write connection." }
    check(transactionIsolation == Connection.TRANSACTION_READ_COMMITTED) {
        "Recovery turn batch read requires READ COMMITTED isolation."
    }
    require(queryTimeoutSeconds > 0) { "queryTimeoutSeconds must be positive, got $queryTimeoutSeconds." }
    val caller = currentUserOrNull()
    if (caller != null && tenantId != null) {
        require(tenantId == caller.tenantId) {
            "Requested tenantId does not match caller tenant."
        }
    }
    if (agentIds.isEmpty()) return emptyMap()
    val uniqueAgentIds = agentIds.toCollection(LinkedHashSet())
    if (caller != null && originalAgentCaller().tenantId != caller.tenantId) {
        return uniqueAgentIds.associateWith { PostgresRecoveryTurnLookup.InaccessibleOrUnknown }
    }
    val expectedSchema = expectedCurrentSchema(schema)
    val qualifiedAgents = qualifiedRecoveryTable(schema, "agents")
    val qualifiedUsers = qualifiedRecoveryTable(schema, "users")
    val qualifiedTenants = qualifiedRecoveryTable(schema, "tenants")
    val sql = if (caller != null) {
        """
        SELECT v.schema_ok,
               v.agents_ok,
               v.agents_insert_ok,
               v.users_ok,
               v.tenants_ok,
               req.req_agent_id,
               r.agent_id,
               r.tenant_id,
               r.owner_user_id,
               r.revert_clock,
               r.turn_clock,
               r.turn_status,
               r.cancelling_handoff_pending
        FROM (
            SELECT pg_catalog.current_schema() = ? AS schema_ok,
                   pg_catalog.to_regclass('agents') = pg_catalog.to_regclass(?) AS agents_ok,
                   pg_catalog.has_table_privilege(pg_catalog.to_regclass(?), 'INSERT') AS agents_insert_ok,
                   pg_catalog.to_regclass('users') = pg_catalog.to_regclass(?) AS users_ok,
                   pg_catalog.to_regclass('tenants') = pg_catalog.to_regclass(?) AS tenants_ok
        ) v
        CROSS JOIN pg_catalog.unnest(?::integer[]) AS req(req_agent_id)
        LEFT JOIN LATERAL (
            SELECT a.agent_id,
                   a.tenant_id,
                   a.owner_user_id,
                   a.revert_clock,
                   a.turn_clock,
                   a.turn_status,
                   a.cancelling_handoff_pending
            FROM $qualifiedAgents a
            WHERE v.schema_ok
              AND v.agents_ok
              AND v.agents_insert_ok
              AND v.users_ok
              AND v.tenants_ok
              AND a.agent_id = req.req_agent_id
              AND ${agentScopeSql("a")}
        ) r ON TRUE
        """.trimIndent()
    } else {
        """
        SELECT v.schema_ok,
               v.agents_ok,
               v.agents_insert_ok,
               v.users_ok,
               v.tenants_ok,
               req.req_agent_id,
               r.agent_id,
               r.tenant_id,
               r.owner_user_id,
               r.owner_active,
               r.revert_clock,
               r.turn_clock,
               r.turn_status,
               r.cancelling_handoff_pending
        FROM (
            SELECT pg_catalog.current_schema() = ? AS schema_ok,
                   pg_catalog.to_regclass('agents') = pg_catalog.to_regclass(?) AS agents_ok,
                   pg_catalog.has_table_privilege(pg_catalog.to_regclass(?), 'INSERT') AS agents_insert_ok,
                   pg_catalog.to_regclass('users') = pg_catalog.to_regclass(?) AS users_ok,
                   pg_catalog.to_regclass('tenants') = pg_catalog.to_regclass(?) AS tenants_ok
        ) v
        CROSS JOIN pg_catalog.unnest(?::integer[]) AS req(req_agent_id)
        LEFT JOIN LATERAL (
            SELECT a.agent_id,
                   a.tenant_id,
                   a.owner_user_id,
                   (u.user_id IS NOT NULL) AS owner_active,
                   a.revert_clock,
                   a.turn_clock,
                   a.turn_status,
                   a.cancelling_handoff_pending
            FROM $qualifiedAgents a
            LEFT JOIN (
                $qualifiedUsers u
                JOIN $qualifiedTenants t
                  ON t.tenant_id = u.tenant_id
                 AND t.deleting_at IS NULL
            ) ON u.user_id = a.owner_user_id
             AND u.tenant_id = a.tenant_id
             AND u.deleting_at IS NULL
            WHERE v.schema_ok
              AND v.agents_ok
              AND v.agents_insert_ok
              AND v.users_ok
              AND v.tenants_ok
              AND a.agent_id = req.req_agent_id
        ) r ON TRUE
        """.trimIndent()
    }
    val idArray = createArrayOf("integer", uniqueAgentIds.map { it.value }.toTypedArray())
    try {
        return prepareStatement(sql).use { stmt ->
            stmt.queryTimeout = queryTimeoutSeconds
            stmt.setString(1, expectedSchema)
            stmt.setString(2, qualifiedAgents)
            stmt.setString(3, qualifiedAgents)
            stmt.setString(4, qualifiedUsers)
            stmt.setString(5, qualifiedTenants)
            stmt.setArray(6, idArray)
            if (caller != null) {
                stmt.bindAgentScope(7, AgentAction.Control)
            }
            stmt.executeQuery().use { rows ->
                val results = LinkedHashMap<AgentId, PostgresRecoveryTurnLookup>(uniqueAgentIds.size)
                var visibilityVerified = false
                while (rows.next()) {
                    if (!visibilityVerified) {
                        requireTrustedRecoveryTurnReadVisibility(
                            rows = rows,
                            schema = expectedSchema,
                            qualifiedAgents = qualifiedAgents,
                            qualifiedUsers = qualifiedUsers,
                            qualifiedTenants = qualifiedTenants,
                        )
                        visibilityVerified = true
                    }
                    val rawReqId = rows.getInt(6)
                    check(!rows.wasNull()) { "Recovery turn batch read returned NULL req_agent_id." }
                    val reqAgentId = AgentId(rawReqId)
                    rows.getInt(7)
                    val rowPresent = !rows.wasNull()
                    val lookup: PostgresRecoveryTurnLookup = if (caller != null) {
                        if (!rowPresent) {
                            PostgresRecoveryTurnLookup.InaccessibleOrUnknown
                        } else {
                            readVisibleRecoveryTurnLookup(
                                rows = rows,
                                agentId = reqAgentId,
                                tenantColumn = 8,
                                ownerColumn = 9,
                                revertClockColumn = 10,
                                turnClockColumn = 11,
                                turnStatusColumn = 12,
                                handoffPendingColumn = 13,
                            )
                        }
                    } else if (!rowPresent) {
                        PostgresRecoveryTurnLookup.PhysicallyAbsent
                    } else {
                        val rowTenant = TenantId(
                            checkNotNull(rows.getString(8)) { "agents.tenant_id returned NULL for $reqAgentId." },
                        )
                        if (tenantId != null && rowTenant != tenantId) {
                            PostgresRecoveryTurnLookup.InaccessibleOrUnknown
                        } else {
                            val ownerActive = rows.getStrictBooleanTrue(10)
                            if (!ownerActive) {
                                PostgresRecoveryTurnLookup.OwnerDeleting
                            } else {
                                readVisibleRecoveryTurnLookup(
                                    rows = rows,
                                    agentId = reqAgentId,
                                    tenantColumn = 8,
                                    ownerColumn = 9,
                                    revertClockColumn = 11,
                                    turnClockColumn = 12,
                                    turnStatusColumn = 13,
                                    handoffPendingColumn = 14,
                                )
                            }
                        }
                    }
                    val previous = results.put(reqAgentId, lookup)
                    check(previous == null) {
                        "Recovery turn batch read returned duplicate row for $reqAgentId."
                    }
                }
                check(visibilityVerified) {
                    "Recovery turn batch read returned no rows for non-empty request (${uniqueAgentIds.size} IDs)."
                }
                check(results.size == uniqueAgentIds.size && results.keys.containsAll(uniqueAgentIds)) {
                    "Recovery turn batch read omitted candidates (requested=${uniqueAgentIds.size}, returned=${results.size})."
                }
                results
            }
        }
    } finally {
        idArray.free()
    }
}

private fun readVisibleRecoveryTurnLookup(
    rows: ResultSet,
    agentId: AgentId,
    tenantColumn: Int,
    ownerColumn: Int,
    revertClockColumn: Int,
    turnClockColumn: Int,
    turnStatusColumn: Int,
    handoffPendingColumn: Int,
): PostgresRecoveryTurnLookup.Visible {
    val rowTenant = TenantId(
        checkNotNull(rows.getString(tenantColumn)) { "agents.tenant_id returned NULL for $agentId." },
    )
    val rowOwner = UserId(
        checkNotNull(rows.getString(ownerColumn)) { "agents.owner_user_id returned NULL for $agentId." },
    )
    val revertClock = rows.getLong(revertClockColumn)
    check(!rows.wasNull()) { "agents.revert_clock returned NULL for $agentId." }
    val turnClock = rows.getLong(turnClockColumn)
    check(!rows.wasNull()) { "agents.turn_clock returned NULL for $agentId." }
    val turnStatus = parsePostgresTurnStatus(rows.getString(turnStatusColumn), TurnClock(turnClock), agentId)
    val handoffPending = rows.getBoolean(handoffPendingColumn)
    check(!rows.wasNull()) { "agents.cancelling_handoff_pending returned NULL for $agentId." }
    return PostgresRecoveryTurnLookup.Visible(
        agentId = agentId,
        tenantId = rowTenant,
        ownerUserId = rowOwner,
        status = TurnHandoffStatus(
            revertClock = RevertClock(revertClock),
            turnClock = TurnClock(turnClock),
            turnOpen = turnStatus != TurnStatus.Parked,
            cancellingHandoffPending = handoffPending,
        ),
    )
}

/**
 * Reads authoritative single-snapshot PG turn/handoff facts for a bounded batch (`<= 128`) of
 * [agentIds] against the primary write pool using one short `READ COMMITTED` statement on
 * [dispatcher] (no transaction held open across Redis I/O).
 */
public suspend fun PostgresDatabase.readRecoveryTurnLookups(
    agentIds: Collection<AgentId>,
    tenantId: TenantId? = null,
    dispatcher: CoroutineDispatcher = ioDispatcher,
): Map<AgentId, PostgresRecoveryTurnLookup> {
    require(agentIds.size <= RecoveryTurnReadMaxBatchSize) {
        "Recovery turn batch read size ${agentIds.size} exceeds max $RecoveryTurnReadMaxBatchSize."
    }
    currentCoroutineContext().ensureActive()
    val caller = currentUserOrNull()
    if (caller != null && tenantId != null) {
        require(tenantId == caller.tenantId) {
            "Requested tenantId does not match caller tenant."
        }
    }
    if (agentIds.isEmpty()) return emptyMap()
    val schemaName = schema
    val lookups = withCancelableConnection(
        dispatcher = dispatcher,
        prepare = { jdbc ->
            jdbc.readRecoveryTurnLookups(
                schema = schemaName,
                agentIds = agentIds,
                tenantId = tenantId,
                queryTimeoutSeconds = PhysicalAgentQueryTimeoutSeconds,
            )
        },
        afterPrepare = { _, result -> result },
    )
    currentCoroutineContext().ensureActive()
    return lookups
}
