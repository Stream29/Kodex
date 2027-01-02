package io.github.stream29.kodex.agentsession.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.TurnStatus
import io.github.stream29.kodex.agentstorage.postgres.PhysicalAgentQueryTimeoutSeconds
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresErrorKind
import io.github.stream29.kodex.agentstorage.postgres.PostgresFailure
import io.github.stream29.kodex.agentstorage.postgres.RecoveryTurnReadMaxBatchSize
import io.github.stream29.kodex.agentstorage.postgres.agentScopeSql
import io.github.stream29.kodex.agentstorage.postgres.bindAgentScope
import io.github.stream29.kodex.agentstorage.postgres.expectedCurrentSchema
import io.github.stream29.kodex.agentstorage.postgres.parsePostgresTurnStatus
import io.github.stream29.kodex.agentturn.contract.CommittedPgTurn
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentIdentity
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionOwner
import io.github.stream29.kodex.app.sessioncatalog.contract.owner
import io.github.stream29.kodex.eventbus.postgres.quotePostgresIdentifier
import io.github.stream29.kodex.identity.AgentAction
import io.github.stream29.kodex.identity.AgentScope
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.UserId
import io.github.stream29.kodex.identity.currentUserOrNull
import io.github.stream29.kodex.identity.originalAgentCaller
import io.github.stream29.kodex.identity.reviewAgentAccess
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.sql.Connection
import java.sql.ResultSet

/** Maximum bounded candidate batch size for §3.3 PostgreSQL live routing and turn-binding reads. */
public const val LiveProjectionBindingReadMaxBatchSize: Int = RecoveryTurnReadMaxBatchSize

/**
 * Narrow PostgreSQL routing and turn-issuance binding for one live candidate (§3.3).
 *
 * Strictly carries immutable [identity] (`tenantId`, `ownerUserId`, `agentId`, `rootAgentId`,
 * `parentAgentId`) and independent PG turn/handoff proof ([committedTurn]: `turnClock`, `turnOpen`,
 * `cancellingHandoffPending`). Never reads or injects independent-snapshot `DurableAgentState`.
 */
public data class LiveProjectionBinding(
    public val identity: AgentIdentity,
    public val committedTurn: CommittedPgTurn,
) {
    public val agentId: AgentId
        get() = identity.agentId

    public val owner: ProjectionOwner
        get() = identity.owner

    public val committedTurnClock: TurnClock
        get() = committedTurn.turnClock

    public val turnOpen: Boolean
        get() = committedTurn.turnOpen

    public val cancellingHandoffPending: Boolean
        get() = committedTurn.cancellingHandoffPending
}

/**
 * Single-snapshot PostgreSQL routing/turn-binding lookup result for one candidate in a bounded
 * (`<= 128`) §3.3 live discovery batch read.
 *
 * Preserves U10 physical-visibility semantics: strictly separates an active in-scope row
 * ([Visible]), a proven physical deletion on a trusted primary write connection
 * ([PhysicallyAbsent]), a physically present row whose owner user or tenant is deleting
 * ([OwnerDeleting]), and an out-of-scope/unauthorized/uncertain candidate ([InaccessibleOrUnknown]).
 * Never maps [OwnerDeleting] or [InaccessibleOrUnknown] to [PhysicallyAbsent] and never fabricates
 * `Idle` from `!turnOpen`.
 */
public sealed interface LiveProjectionBindingLookup {
    public data class Visible(
        public val binding: LiveProjectionBinding,
    ) : LiveProjectionBindingLookup

    public data object PhysicallyAbsent : LiveProjectionBindingLookup

    public data object OwnerDeleting : LiveProjectionBindingLookup

    public data object InaccessibleOrUnknown : LiveProjectionBindingLookup
}

private fun ResultSet.getStrictBooleanTrue(column: Int): Boolean {
    val value = getBoolean(column)
    return !wasNull() && value
}

private fun qualifiedBindingTable(schema: String, table: String): String =
    "${quotePostgresIdentifier(schema)}.${quotePostgresIdentifier(table)}"

private fun requireTrustedLiveBindingVisibility(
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
            message = "PostgreSQL current_schema() does not match trusted schema '$schema' for live binding batch read.",
        )
    }
    if (!rows.getStrictBooleanTrue(2)) {
        throw PostgresFailure(
            kind = PostgresErrorKind.InsufficientPrivilege,
            sqlState = "42501",
            message = "PostgreSQL unqualified 'agents' does not resolve to $qualifiedAgents for live binding batch read.",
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
            message = "PostgreSQL unqualified 'users' does not resolve to $qualifiedUsers for live binding batch read.",
        )
    }
    if (!rows.getStrictBooleanTrue(5)) {
        throw PostgresFailure(
            kind = PostgresErrorKind.InsufficientPrivilege,
            sqlState = "42501",
            message = "PostgreSQL unqualified 'tenants' does not resolve to $qualifiedTenants for live binding batch read.",
        )
    }
    if (!rows.getStrictBooleanTrue(6)) {
        throw PostgresFailure(
            kind = PostgresErrorKind.InsufficientPrivilege,
            sqlState = "42501",
            message = "PostgreSQL live binding batch read requires a primary (non-recovery) connection.",
        )
    }
}

/**
 * Reads authoritative narrow routing/turn-binding facts `(identity, committedTurn)` for a bounded
 * batch (`<= 128`) of [agentIds] on [this] primary write connection in one `READ COMMITTED` query
 * without reading or injecting `DurableAgentState` (§3.3).
 *
 * Reuses U10 physical-visibility and permission fencing:
 * - Verifies `current_schema()`, unqualified `agents`/`users`/`tenants` resolution, `INSERT`
 *   privilege on `<schema>."agents"`, and primary (`NOT pg_is_in_recovery()`) in the same SQL
 *   statement so RLS, read-only/standby sessions, or `search_path` drift can never masquerade as
 *   [LiveProjectionBindingLookup.PhysicallyAbsent].
 * - When a `UserContext` is bound (`currentUserOrNull() != null`), enforces tenant consistency and
 *   [agentScopeSql] (`action`), mapping any non-visible candidate to
 *   [LiveProjectionBindingLookup.InaccessibleOrUnknown] (never [LiveProjectionBindingLookup.PhysicallyAbsent]).
 * - When invoked by the privileged server without a `UserContext`, classifies every requested ID as
 *   [LiveProjectionBindingLookup.Visible], [LiveProjectionBindingLookup.PhysicallyAbsent],
 *   [LiveProjectionBindingLookup.OwnerDeleting], or [LiveProjectionBindingLookup.InaccessibleOrUnknown]
 *   (when [tenantId] is non-null and the physical row belongs to another tenant).
 */
public fun Connection.readLiveProjectionBindings(
    schema: String,
    agentIds: Collection<AgentId>,
    tenantId: TenantId? = null,
    action: AgentAction = AgentAction.Observe,
    queryTimeoutSeconds: Int = PhysicalAgentQueryTimeoutSeconds,
): Map<AgentId, LiveProjectionBindingLookup> {
    require(agentIds.size <= LiveProjectionBindingReadMaxBatchSize) {
        "Live projection binding batch read size ${agentIds.size} exceeds max $LiveProjectionBindingReadMaxBatchSize."
    }
    check(!isClosed) { "PostgreSQL connection is closed." }
    check(!isReadOnly) { "Live projection binding batch read requires the primary write connection." }
    check(transactionIsolation == Connection.TRANSACTION_READ_COMMITTED) {
        "Live projection binding batch read requires READ COMMITTED isolation."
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
    if (caller != null) {
        val originalCaller = originalAgentCaller()
        if (originalCaller.tenantId != caller.tenantId ||
            reviewAgentAccess(originalCaller, action) == AgentScope.None
        ) {
            return uniqueAgentIds.associateWith { LiveProjectionBindingLookup.InaccessibleOrUnknown }
        }
    }
    val expectedSchema = expectedCurrentSchema(schema)
    val qualifiedAgents = qualifiedBindingTable(schema, "agents")
    val qualifiedUsers = qualifiedBindingTable(schema, "users")
    val qualifiedTenants = qualifiedBindingTable(schema, "tenants")
    val sql = if (caller != null) {
        """
        SELECT v.schema_ok,
               v.agents_ok,
               v.agents_insert_ok,
               v.users_ok,
               v.tenants_ok,
               v.primary_ok,
               req.req_agent_id,
               r.agent_id,
               r.tenant_id,
               r.owner_user_id,
               r.root_agent_id,
               r.parent_agent_id,
               r.turn_clock,
               r.turn_status,
               r.cancelling_handoff_pending
        FROM (
            SELECT pg_catalog.current_schema() = ? AS schema_ok,
                   pg_catalog.to_regclass('agents') = pg_catalog.to_regclass(?) AS agents_ok,
                   pg_catalog.has_table_privilege(pg_catalog.to_regclass(?), 'INSERT') AS agents_insert_ok,
                   pg_catalog.to_regclass('users') = pg_catalog.to_regclass(?) AS users_ok,
                   pg_catalog.to_regclass('tenants') = pg_catalog.to_regclass(?) AS tenants_ok,
                   NOT pg_catalog.pg_is_in_recovery() AS primary_ok
        ) v
        CROSS JOIN pg_catalog.unnest(?::integer[]) AS req(req_agent_id)
        LEFT JOIN LATERAL (
            SELECT a.agent_id,
                   a.tenant_id,
                   a.owner_user_id,
                   a.root_agent_id,
                   a.parent_agent_id,
                   a.turn_clock,
                   a.turn_status,
                   a.cancelling_handoff_pending
            FROM $qualifiedAgents a
            WHERE v.schema_ok
              AND v.agents_ok
              AND v.agents_insert_ok
              AND v.users_ok
              AND v.tenants_ok
              AND v.primary_ok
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
               v.primary_ok,
               req.req_agent_id,
               r.agent_id,
               r.tenant_id,
               r.owner_user_id,
               r.owner_active,
               r.root_agent_id,
               r.parent_agent_id,
               r.turn_clock,
               r.turn_status,
               r.cancelling_handoff_pending
        FROM (
            SELECT pg_catalog.current_schema() = ? AS schema_ok,
                   pg_catalog.to_regclass('agents') = pg_catalog.to_regclass(?) AS agents_ok,
                   pg_catalog.has_table_privilege(pg_catalog.to_regclass(?), 'INSERT') AS agents_insert_ok,
                   pg_catalog.to_regclass('users') = pg_catalog.to_regclass(?) AS users_ok,
                   pg_catalog.to_regclass('tenants') = pg_catalog.to_regclass(?) AS tenants_ok,
                   NOT pg_catalog.pg_is_in_recovery() AS primary_ok
        ) v
        CROSS JOIN pg_catalog.unnest(?::integer[]) AS req(req_agent_id)
        LEFT JOIN LATERAL (
            SELECT a.agent_id,
                   a.tenant_id,
                   a.owner_user_id,
                   (u.user_id IS NOT NULL) AS owner_active,
                   a.root_agent_id,
                   a.parent_agent_id,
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
              AND v.primary_ok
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
                stmt.bindAgentScope(7, action)
            }
            stmt.executeQuery().use { rows ->
                val results = LinkedHashMap<AgentId, LiveProjectionBindingLookup>(uniqueAgentIds.size)
                var visibilityVerified = false
                while (rows.next()) {
                    if (!visibilityVerified) {
                        requireTrustedLiveBindingVisibility(
                            rows = rows,
                            schema = expectedSchema,
                            qualifiedAgents = qualifiedAgents,
                            qualifiedUsers = qualifiedUsers,
                            qualifiedTenants = qualifiedTenants,
                        )
                        visibilityVerified = true
                    }
                    val rawReqId = rows.getInt(7)
                    check(!rows.wasNull()) { "Live projection binding batch read returned NULL req_agent_id." }
                    val reqAgentId = AgentId(rawReqId)
                    val rawRowAgentId = rows.getInt(8)
                    val rowPresent = !rows.wasNull()
                    val lookup: LiveProjectionBindingLookup = if (caller != null) {
                        if (!rowPresent) {
                            LiveProjectionBindingLookup.InaccessibleOrUnknown
                        } else {
                            check(rawRowAgentId == rawReqId) {
                                "Live projection binding batch read mismatched agent_id=$rawRowAgentId for req=$rawReqId."
                            }
                            val visible = readVisibleLiveProjectionBinding(
                                rows = rows,
                                agentId = reqAgentId,
                                tenantColumn = 9,
                                ownerColumn = 10,
                                rootColumn = 11,
                                parentColumn = 12,
                                turnClockColumn = 13,
                                turnStatusColumn = 14,
                                handoffPendingColumn = 15,
                            )
                            if (visible.binding.identity.tenantId != caller.tenantId) {
                                LiveProjectionBindingLookup.InaccessibleOrUnknown
                            } else {
                                visible
                            }
                        }
                    } else if (!rowPresent) {
                        LiveProjectionBindingLookup.PhysicallyAbsent
                    } else {
                        check(rawRowAgentId == rawReqId) {
                            "Live projection binding batch read mismatched agent_id=$rawRowAgentId for req=$rawReqId."
                        }
                        val rowTenant = TenantId(
                            checkNotNull(rows.getString(9)) { "agents.tenant_id returned NULL for $reqAgentId." },
                        )
                        if (tenantId != null && rowTenant != tenantId) {
                            LiveProjectionBindingLookup.InaccessibleOrUnknown
                        } else {
                            val ownerActive = rows.getStrictBooleanTrue(11)
                            if (!ownerActive) {
                                LiveProjectionBindingLookup.OwnerDeleting
                            } else {
                                readVisibleLiveProjectionBinding(
                                    rows = rows,
                                    agentId = reqAgentId,
                                    tenantColumn = 9,
                                    ownerColumn = 10,
                                    rootColumn = 12,
                                    parentColumn = 13,
                                    turnClockColumn = 14,
                                    turnStatusColumn = 15,
                                    handoffPendingColumn = 16,
                                )
                            }
                        }
                    }
                    val previous = results.put(reqAgentId, lookup)
                    check(previous == null) {
                        "Live projection binding batch read returned duplicate row for $reqAgentId."
                    }
                }
                check(visibilityVerified) {
                    "Live projection binding batch read returned no rows for non-empty request (${uniqueAgentIds.size} IDs)."
                }
                check(results.size == uniqueAgentIds.size && results.keys.containsAll(uniqueAgentIds)) {
                    "Live projection binding batch read omitted candidates (requested=${uniqueAgentIds.size}, returned=${results.size})."
                }
                results
            }
        }
    } finally {
        runCatching { idArray.free() }
    }
}

private fun readVisibleLiveProjectionBinding(
    rows: ResultSet,
    agentId: AgentId,
    tenantColumn: Int,
    ownerColumn: Int,
    rootColumn: Int,
    parentColumn: Int,
    turnClockColumn: Int,
    turnStatusColumn: Int,
    handoffPendingColumn: Int,
): LiveProjectionBindingLookup.Visible {
    val rowTenant = TenantId(
        checkNotNull(rows.getString(tenantColumn)) { "agents.tenant_id returned NULL for $agentId." },
    )
    val rowOwner = UserId(
        checkNotNull(rows.getString(ownerColumn)) { "agents.owner_user_id returned NULL for $agentId." },
    )
    val rawRootId = rows.getInt(rootColumn)
    check(!rows.wasNull()) { "agents.root_agent_id returned NULL for $agentId." }
    val rawParentId = rows.getInt(parentColumn)
    val parentAgentId = if (rows.wasNull()) null else AgentId(rawParentId)
    val turnClock = rows.getLong(turnClockColumn)
    check(!rows.wasNull()) { "agents.turn_clock returned NULL for $agentId." }
    val turnStatus = parsePostgresTurnStatus(rows.getString(turnStatusColumn), TurnClock(turnClock), agentId)
    val handoffPending = rows.getBoolean(handoffPendingColumn)
    check(!rows.wasNull()) { "agents.cancelling_handoff_pending returned NULL for $agentId." }
    return LiveProjectionBindingLookup.Visible(
        binding = LiveProjectionBinding(
            identity = AgentIdentity(
                tenantId = rowTenant,
                ownerUserId = rowOwner,
                agentId = agentId,
                rootAgentId = AgentId(rawRootId),
                parentAgentId = parentAgentId,
            ),
            committedTurn = CommittedPgTurn(
                turnClock = TurnClock(turnClock),
                turnOpen = turnStatus != TurnStatus.Parked,
                cancellingHandoffPending = handoffPending,
            ),
        ),
    )
}

/**
 * Reads authoritative narrow routing/turn-binding facts `(identity, committedTurn)` for a bounded
 * batch (`<= 128`) of [agentIds] against the primary write pool using one short `READ COMMITTED`
 * statement on [dispatcher] (no transaction held open across Redis I/O, no `DurableAgentState` read).
 */
public suspend fun PostgresDatabase.readLiveProjectionBindings(
    agentIds: Collection<AgentId>,
    tenantId: TenantId? = null,
    action: AgentAction = AgentAction.Observe,
    dispatcher: CoroutineDispatcher = ioDispatcher,
): Map<AgentId, LiveProjectionBindingLookup> {
    require(agentIds.size <= LiveProjectionBindingReadMaxBatchSize) {
        "Live projection binding batch read size ${agentIds.size} exceeds max $LiveProjectionBindingReadMaxBatchSize."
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
            jdbc.readLiveProjectionBindings(
                schema = schemaName,
                agentIds = agentIds,
                tenantId = tenantId,
                action = action,
                queryTimeoutSeconds = PhysicalAgentQueryTimeoutSeconds,
            )
        },
        afterPrepare = { _, result -> result },
    )
    currentCoroutineContext().ensureActive()
    return lookups
}
