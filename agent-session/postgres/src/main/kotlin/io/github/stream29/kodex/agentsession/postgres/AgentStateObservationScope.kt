package io.github.stream29.kodex.agentsession.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentSessionType
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.TurnStatus
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresRunnerKind
import io.github.stream29.kodex.agentstorage.postgres.expectedCurrentSchema
import io.github.stream29.kodex.agentstorage.postgres.parsePostgresTurnStatus
import io.github.stream29.kodex.agentturn.contract.CommittedPgTurn
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentIdentity
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentRead
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentStateTargetBinding
import io.github.stream29.kodex.app.sessioncatalog.contract.DurableAgentState
import io.github.stream29.kodex.app.sessioncatalog.contract.DurablePhase
import io.github.stream29.kodex.app.sessioncatalog.contract.RunnerRef
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionRunnerKind
import io.github.stream29.kodex.eventbus.postgres.quotePostgresIdentifier
import io.github.stream29.kodex.identity.AgentAccessDecision
import io.github.stream29.kodex.identity.AgentAction
import io.github.stream29.kodex.identity.AgentScope
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.TenantRole
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.UserId
import io.github.stream29.kodex.identity.currentUserOrNull
import io.github.stream29.kodex.identity.originalAgentCaller
import io.github.stream29.kodex.identity.review
import io.github.stream29.kodex.identity.reviewAgentAccess
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.sql.Connection
import java.sql.ResultSet
import java.time.OffsetDateTime
import kotlin.time.Instant

/**
 * Deterministic fail-closed reason an A72 target observation open, reconnect, refresh, or
 * pre-outbound re-verification closed without emitting output (§4.3, §4.5).
 *
 * None of these reasons may be reinterpreted as [AgentStateObservationResult.TargetDeleted].
 */
public enum class AgentStateObservationCloseReason {
    /** Bound thread/coroutine `currentUser` or `originalAgentCaller` did not match the requested caller. */
    CallerUnboundOrDrifted,

    /** Caller user or tenant is missing, `deleting_at IS NOT NULL`, or live DB `tenant_role` drifted. */
    CallerInactiveOrRoleChanged,

    /** Caller lacks actual [AgentAction.Observe] authority for the target owner (never substitutes `ListAgents` or `Personal`). */
    ObserveDenied,

    /** Caller holds `Observe` but lacks independent [AgentAction.ListAgents] required for `ChildrenChanged(parentAgentId)`. */
    ListAgentsDenied,

    /** Target owner user or tenant is missing or `deleting_at IS NOT NULL` (never inferred as target deletion). */
    OwnerOrTenantDeleting,

    /** Target is absent or outside caller's tenant on initial establish (anti-oracle; never inferred as target deletion). */
    TargetNotFoundOrUnavailable,

    /**
     * Connection schema resolution or `agents_access` RLS visibility (`INSERT` privilege on trusted
     * `<schema>."agents"`) could not be proven; fail-closed without inferring target deletion.
     */
    DeletionProofUnavailable,

    /** Target row violated immutable identity, ten-value `DurablePhase`, session lifecycle, or `RunnerRef` integrity. */
    ScopeDataCorrupted,
}

/**
 * Verified target-level A72 observation binding produced inside a primary `REPEATABLE READ READ ONLY`
 * snapshot under [AgentAction.Observe] (§4.3, §4.5).
 *
 * Tracks independent [AgentAction.ListAgents] eligibility in [childrenChangeAuthorized] without ever
 * equating `Observe` to `ListAgents` or borrowing Personal `H` / `ActiveSet` / G106 authority.
 */
public data class AgentStateObservationBinding(
    public val caller: UserContext,
    public val target: AgentIdentity,
    public val childrenChangeAuthorized: Boolean,
) {
    init {
        require(target.tenantId == caller.tenantId) {
            "AgentStateObservationBinding target tenant (${target.tenantId}) must match caller tenant (${caller.tenantId})."
        }
    }

    public val targetAgentId: AgentId
        get() = target.agentId

    public val tenantId: TenantId
        get() = target.tenantId

    public val isCrossOwner: Boolean
        get() = target.ownerUserId != caller.userId

    /** Projects this server-side authority binding onto the A72 wire target-binding contract. */
    public fun toWireTargetBinding(): AgentStateTargetBinding = AgentStateTargetBinding(
        targetAgentId = target.agentId,
        expectedIdentity = target,
    )
}

/**
 * Server-internal primary RR RO snapshot of one authorized A72 target (§1.3, §3.3, §4.3, §4.5).
 *
 * Pairs public durable facts ([read]: `D + committedTurnClock`) with the server-internal PostgreSQL
 * turn/handoff proof ([committedTurn]: `turnClock`, `turnOpen`, `cancellingHandoffPending`) required
 * by the upper A72 server layer to reconcile Redis `L` via `LiveTurnObservationSnapshot.resolveWith`.
 *
 * Never serialized directly onto the A72 wire: upper producers must combine [durable] with verified
 * Redis `IdentifiedLiveTurnState` through `buildAgentStateSnapshotFrame` /
 * `buildAgentStateUpdatedFrame` so internal recovery flags (`turnOpen`, `cancellingHandoffPending`),
 * `caller`, owner `H`, and `ActiveSet` never leak to clients.
 */
public data class AgentStateObservedTarget(
    public val binding: AgentStateObservationBinding,
    public val read: AgentRead,
    public val committedTurn: CommittedPgTurn,
) {
    init {
        require(read.identity == binding.target) {
            "AgentStateObservedTarget read.identity (${read.identity}) must match binding.target (${binding.target})."
        }
        require(read.committedTurnClock == committedTurn.turnClock) {
            "AgentStateObservedTarget turnClock mismatch: read=${read.committedTurnClock}, " +
                "committedTurn=${committedTurn.turnClock}."
        }
    }

    public val target: AgentIdentity
        get() = binding.target

    public val durable: DurableAgentState
        get() = read.durable

    public val committedTurnClock: TurnClock
        get() = read.committedTurnClock

    public val revertClock: RevertClock
        get() = read.durable.head.revertClock

    public val childrenChangeAuthorized: Boolean
        get() = binding.childrenChangeAuthorized

    public val turnOpen: Boolean
        get() = committedTurn.turnOpen

    public val cancellingHandoffPending: Boolean
        get() = committedTurn.cancellingHandoffPending
}

/**
 * Result of establishing, reconnecting, refreshing, or re-verifying a target-level A72 observation
 * inside a primary `REPEATABLE READ READ ONLY` transaction (§4.3, §4.5).
 */
public sealed interface AgentStateObservationResult<out T> {
    /** Target exists, caller + owner + tenant are active, and required authority holds. */
    public data class Ready<out T>(
        public val binding: AgentStateObservationBinding,
        public val value: T,
    ) : AgentStateObservationResult<T>

    /**
     * Proven physical target deletion strictly for an already-held [AgentStateObservationBinding]:
     * emitted ONLY when caller, tenant, target owner (non-deleting), [AgentAction.Observe], trusted
     * schema resolution, and `agents_access` RLS visibility are ALL proven intact while the physical
     * `agents` row for [target] is absent. Never emitted on initial establish or when evidence is
     * incomplete.
     */
    public data class TargetDeleted(
        public val target: AgentIdentity,
    ) : AgentStateObservationResult<Nothing>

    /** Authorization failed, principal/owner/tenant changed or deleting, or proof/data failed; stop immediately. */
    public data class Closed(
        public val reason: AgentStateObservationCloseReason,
    ) : AgentStateObservationResult<Nothing>
}

/**
 * Target-level primary `REPEATABLE READ READ ONLY` authorization and narrow read entrypoint for
 * A72 (`GET /api/agents/{agentId}/state/changes`), strictly independent of G168, personal `H`,
 * `ActiveSet`, and G106 (§3.3, §4.3, §4.5).
 *
 * Invariants:
 * - Enforces original caller binding (`currentUserOrNull` / `originalAgentCaller` anti-impersonation),
 *   active non-deleting caller/owner/tenant, unchanged live caller role, and actual
 *   [AgentAction.Observe] authority via `review(...)` without simulating [AgentAction.Personal] or
 *   substituting [AgentAction.ListAgents].
 * - Evaluates `ChildrenChanged(parentAgentId)` eligibility independently via
 *   [AgentAction.ListAgents]; never equates `Observe` to `ListAgents`.
 * - Verifies trusted `<schema>."agents"` resolution and `INSERT` privilege (`agents_access` RLS)
 *   inside the same primary RR RO snapshot so RLS, invisibility, permission drift, or owner deletion
 *   can never be misinterpreted as [AgentStateObservationResult.TargetDeleted].
 * - Reuses same-package `withPrimaryRepeatableReadOnly` / `requirePrimaryRepeatableReadOnly`; never
 *   writes, locks, opens secondary connections, reads personal `H`, touches `ActiveSet`, or calls
 *   `READ COMMITTED` `readLiveProjectionBindings`.
 */
public object AgentStateObservationScope {
    /**
     * Establishes an initial A72 target observation for [caller] and [targetAgentId] inside the
     * caller's active primary `REPEATABLE READ READ ONLY` [connection].
     *
     * Never returns [AgentStateObservationResult.TargetDeleted] (no prior binding held; missing or
     * cross-tenant targets fail closed as [AgentStateObservationCloseReason.TargetNotFoundOrUnavailable]).
     */
    public fun establish(
        connection: Connection,
        schema: String,
        caller: UserContext,
        targetAgentId: AgentId,
    ): AgentStateObservationResult<AgentStateObservedTarget> {
        requirePrimaryRepeatableReadOnly(connection)
        preflightObserveCaller(caller)?.let { return AgentStateObservationResult.Closed(it) }
        return executeEstablishQuery(
            connection = connection,
            schema = schema,
            caller = caller,
            targetAgentId = targetAgentId,
        )
    }

    /** Opens one primary `REPEATABLE READ READ ONLY` transaction on [database] to run [establish]. */
    public suspend fun establish(
        database: PostgresDatabase,
        caller: UserContext,
        targetAgentId: AgentId,
        dispatcher: CoroutineDispatcher = database.ioDispatcher,
    ): AgentStateObservationResult<AgentStateObservedTarget> {
        currentCoroutineContext().ensureActive()
        preflightObserveCaller(caller)?.let { return AgentStateObservationResult.Closed(it) }
        return withPrimaryRepeatableReadOnly(database, dispatcher) { connection ->
            establish(
                connection = connection,
                schema = database.schema,
                caller = caller,
                targetAgentId = targetAgentId,
            )
        }
    }

    /**
     * Reconnects or refreshes an already-established A72 observation against [expected] inside the
     * caller's active primary `REPEATABLE READ READ ONLY` [connection], returning updated
     * `D + committedTurnClock + CommittedPgTurn` or proven [AgentStateObservationResult.TargetDeleted].
     */
    public fun refresh(
        connection: Connection,
        schema: String,
        expected: AgentStateObservationBinding,
    ): AgentStateObservationResult<AgentStateObservedTarget> = reconnect(
        connection = connection,
        schema = schema,
        caller = expected.caller,
        expectedTarget = expected.target,
    )

    /** Opens one primary `REPEATABLE READ READ ONLY` transaction on [database] to run [refresh]. */
    public suspend fun refresh(
        database: PostgresDatabase,
        expected: AgentStateObservationBinding,
        dispatcher: CoroutineDispatcher = database.ioDispatcher,
    ): AgentStateObservationResult<AgentStateObservedTarget> = reconnect(
        database = database,
        caller = expected.caller,
        expectedTarget = expected.target,
        dispatcher = dispatcher,
    )

    /**
     * Reconnects an already-bound A72 stream for [caller] and immutable [expectedTarget] inside the
     * caller's active primary `REPEATABLE READ READ ONLY` [connection], returning fresh target
     * durable/turn facts, proven [AgentStateObservationResult.TargetDeleted], or fail-closed
     * [AgentStateObservationResult.Closed].
     */
    public fun reconnect(
        connection: Connection,
        schema: String,
        caller: UserContext,
        expectedTarget: AgentIdentity,
    ): AgentStateObservationResult<AgentStateObservedTarget> {
        requirePrimaryRepeatableReadOnly(connection)
        preflightBoundObserveCaller(caller, expectedTarget)?.let { return AgentStateObservationResult.Closed(it) }
        return executeBoundTargetReadQuery(
            connection = connection,
            schema = schema,
            caller = caller,
            expectedTarget = expectedTarget,
        )
    }

    /** Opens one primary `REPEATABLE READ READ ONLY` transaction on [database] to run [reconnect]. */
    public suspend fun reconnect(
        database: PostgresDatabase,
        caller: UserContext,
        expectedTarget: AgentIdentity,
        dispatcher: CoroutineDispatcher = database.ioDispatcher,
    ): AgentStateObservationResult<AgentStateObservedTarget> {
        currentCoroutineContext().ensureActive()
        preflightBoundObserveCaller(caller, expectedTarget)?.let { return AgentStateObservationResult.Closed(it) }
        return withPrimaryRepeatableReadOnly(database, dispatcher) { connection ->
            reconnect(
                connection = connection,
                schema = database.schema,
                caller = caller,
                expectedTarget = expectedTarget,
            )
        }
    }

    /**
     * Narrow pre-outbound re-verification of an already-held [expected] `(caller, tenant, target)`
     * binding inside the caller's active primary `REPEATABLE READ READ ONLY` [connection] (§4.5).
     *
     * - Re-checks original caller binding, active caller + unchanged role, active non-deleting
     *   target owner and tenant, actual [AgentAction.Observe], and `agents_access` RLS visibility.
     * - When [requireChildrenChangeAuthority] is `true` (before emitting `ChildrenChanged(parentAgentId)`),
     *   additionally requires independent [AgentAction.ListAgents] to still be `Allowed`, closing
     *   with [AgentStateObservationCloseReason.ListAgentsDenied] otherwise.
     * - Returns [AgentStateObservationResult.TargetDeleted] ONLY if the target was physically deleted
     *   while caller, owner, tenant, `Observe`, and RLS visibility all remain proven intact (and
     *   when [requireChildrenChangeAuthority] is `true`, independent `ListAgents` also remains intact;
     *   never returns [AgentStateObservationResult.Ready] for `ChildrenChanged` on a deleted target).
     */
    public fun reverifyOutbound(
        connection: Connection,
        schema: String,
        expected: AgentStateObservationBinding,
        requireChildrenChangeAuthority: Boolean = false,
    ): AgentStateObservationResult<AgentStateObservationBinding> {
        requirePrimaryRepeatableReadOnly(connection)
        preflightBoundObserveCaller(expected.caller, expected.target)?.let {
            return AgentStateObservationResult.Closed(it)
        }
        return executeBoundReverifyQuery(
            connection = connection,
            schema = schema,
            caller = expected.caller,
            expectedTarget = expected.target,
            requireChildrenChangeAuthority = requireChildrenChangeAuthority,
        )
    }

    /** Opens one primary `REPEATABLE READ READ ONLY` transaction on [database] to run [reverifyOutbound]. */
    public suspend fun reverifyOutbound(
        database: PostgresDatabase,
        expected: AgentStateObservationBinding,
        requireChildrenChangeAuthority: Boolean = false,
        dispatcher: CoroutineDispatcher = database.ioDispatcher,
    ): AgentStateObservationResult<AgentStateObservationBinding> {
        currentCoroutineContext().ensureActive()
        preflightBoundObserveCaller(expected.caller, expected.target)?.let {
            return AgentStateObservationResult.Closed(it)
        }
        return withPrimaryRepeatableReadOnly(database, dispatcher) { connection ->
            reverifyOutbound(
                connection = connection,
                schema = database.schema,
                expected = expected,
                requireChildrenChangeAuthority = requireChildrenChangeAuthority,
            )
        }
    }
}

private fun preflightObserveCaller(caller: UserContext): AgentStateObservationCloseReason? {
    val boundCaller = currentUserOrNull()
    if (boundCaller != null) {
        if (boundCaller != caller || originalAgentCaller() != caller) {
            return AgentStateObservationCloseReason.CallerUnboundOrDrifted
        }
    }
    if (reviewAgentAccess(caller, AgentAction.Observe) == AgentScope.None) {
        return AgentStateObservationCloseReason.ObserveDenied
    }
    return null
}

private fun preflightBoundObserveCaller(
    caller: UserContext,
    expectedTarget: AgentIdentity,
): AgentStateObservationCloseReason? {
    preflightObserveCaller(caller)?.let { return it }
    if (expectedTarget.tenantId != caller.tenantId) {
        return AgentStateObservationCloseReason.ObserveDenied
    }
    return null
}

private fun qualifiedObservationTable(schema: String, table: String): String =
    "${quotePostgresIdentifier(schema)}.${quotePostgresIdentifier(table)}"

private fun executeEstablishQuery(
    connection: Connection,
    schema: String,
    caller: UserContext,
    targetAgentId: AgentId,
): AgentStateObservationResult<AgentStateObservedTarget> {
    val expectedSchema = connection.expectedCurrentSchema(schema)
    val qualifiedAgents = qualifiedObservationTable(schema, "agents")
    val qualifiedUsers = qualifiedObservationTable(schema, "users")
    val qualifiedTenants = qualifiedObservationTable(schema, "tenants")
    connection.prepareStatement(SelectEstablishObservedTargetSql).use { stmt ->
        stmt.setString(1, expectedSchema)
        stmt.setString(2, qualifiedAgents)
        stmt.setString(3, qualifiedAgents)
        stmt.setString(4, qualifiedUsers)
        stmt.setString(5, qualifiedTenants)
        stmt.setString(6, caller.tenantId.value)
        stmt.setString(7, caller.userId.value)
        stmt.setInt(8, targetAgentId.value)
        stmt.setString(9, caller.tenantId.value)
        stmt.executeQuery().use { rows ->
            check(rows.next()) { "Expected primary RR RO A72 establish row." }
            val visibilityOk = rows.readObservationVisibilityFlagsOk(startColumn = 1)
            val rawCallerRole = rows.getString(7)
                ?: return AgentStateObservationResult.Closed(AgentStateObservationCloseReason.CallerInactiveOrRoleChanged)
            val liveCallerRole = parseObserveTenantRoleOrNull(rawCallerRole)
                ?: return AgentStateObservationResult.Closed(AgentStateObservationCloseReason.CallerInactiveOrRoleChanged)
            if (liveCallerRole != caller.role) {
                return AgentStateObservationResult.Closed(AgentStateObservationCloseReason.CallerInactiveOrRoleChanged)
            }
            if (!visibilityOk) {
                return AgentStateObservationResult.Closed(AgentStateObservationCloseReason.DeletionProofUnavailable)
            }
            val liveCaller = UserContext(
                userId = caller.userId,
                tenantId = caller.tenantId,
                role = liveCallerRole,
            )

            val rawOwnerRole = rows.getString(8)
            val rawTenantId = rows.getString(9)
            val rawOwnerUserId = rows.getString(10)
            if (rawTenantId == null || rawOwnerUserId == null || rawOwnerRole == null) {
                return AgentStateObservationResult.Closed(AgentStateObservationCloseReason.TargetNotFoundOrUnavailable)
            }
            if (rawTenantId != caller.tenantId.value) {
                return AgentStateObservationResult.Closed(AgentStateObservationCloseReason.ScopeDataCorrupted)
            }
            val liveOwnerRole = parseObserveTenantRoleOrNull(rawOwnerRole)
                ?: return AgentStateObservationResult.Closed(AgentStateObservationCloseReason.ScopeDataCorrupted)
            val liveOwner = try {
                UserContext(
                    userId = UserId(rawOwnerUserId),
                    tenantId = TenantId(rawTenantId),
                    role = liveOwnerRole,
                )
            } catch (_: IllegalArgumentException) {
                return AgentStateObservationResult.Closed(AgentStateObservationCloseReason.ScopeDataCorrupted)
            }
            if (review(liveCaller, AgentAction.Observe, liveOwner).decision != AgentAccessDecision.Allowed) {
                return AgentStateObservationResult.Closed(AgentStateObservationCloseReason.ObserveDenied)
            }
            val childrenChangeAuthorized =
                review(liveCaller, AgentAction.ListAgents, liveOwner).decision == AgentAccessDecision.Allowed

            val decoded = rows.decodeObservedTargetColumnsOrNull(
                startColumn = 9,
                expectedTenantId = liveOwner.tenantId,
                expectedOwnerUserId = liveOwner.userId,
                expectedAgentId = targetAgentId,
            ) ?: return AgentStateObservationResult.Closed(AgentStateObservationCloseReason.ScopeDataCorrupted)

            val binding = AgentStateObservationBinding(
                caller = liveCaller,
                target = decoded.read.identity,
                childrenChangeAuthorized = childrenChangeAuthorized,
            )
            val observed = AgentStateObservedTarget(
                binding = binding,
                read = decoded.read,
                committedTurn = decoded.committedTurn,
            )
            return AgentStateObservationResult.Ready(binding = binding, value = observed)
        }
    }
}

private fun executeBoundTargetReadQuery(
    connection: Connection,
    schema: String,
    caller: UserContext,
    expectedTarget: AgentIdentity,
): AgentStateObservationResult<AgentStateObservedTarget> {
    val expectedSchema = connection.expectedCurrentSchema(schema)
    val qualifiedAgents = qualifiedObservationTable(schema, "agents")
    val qualifiedUsers = qualifiedObservationTable(schema, "users")
    val qualifiedTenants = qualifiedObservationTable(schema, "tenants")
    connection.prepareStatement(SelectBoundObservedTargetSql).use { stmt ->
        stmt.setString(1, expectedSchema)
        stmt.setString(2, qualifiedAgents)
        stmt.setString(3, qualifiedAgents)
        stmt.setString(4, qualifiedUsers)
        stmt.setString(5, qualifiedTenants)
        stmt.setString(6, caller.tenantId.value)
        stmt.setString(7, caller.userId.value)
        stmt.setString(8, expectedTarget.tenantId.value)
        stmt.setString(9, expectedTarget.ownerUserId.value)
        stmt.setInt(10, expectedTarget.agentId.value)
        stmt.executeQuery().use { rows ->
            check(rows.next()) { "Expected primary RR RO A72 bound target read row." }
            val precheck = verifyBoundPrincipalsAndVisibility(
                rows = rows,
                caller = caller,
                expectedTarget = expectedTarget,
            )
            val verified = when (precheck) {
                is BoundPrecheckResult.Closed -> return AgentStateObservationResult.Closed(precheck.reason)
                is BoundPrecheckResult.Verified -> precheck
            }

            val rawTenantId = rows.getString(9)
            if (rawTenantId == null) {
                // All proofs (held binding + active caller/role + active non-deleting owner/tenant +
                // Observe Allowed + trusted schema + agents_access RLS visibility) held; row is absent.
                return AgentStateObservationResult.TargetDeleted(target = expectedTarget)
            }
            val decoded = rows.decodeObservedTargetColumnsOrNull(
                startColumn = 9,
                expectedTenantId = expectedTarget.tenantId,
                expectedOwnerUserId = expectedTarget.ownerUserId,
                expectedAgentId = expectedTarget.agentId,
            ) ?: return AgentStateObservationResult.Closed(AgentStateObservationCloseReason.ScopeDataCorrupted)
            if (decoded.read.identity != expectedTarget) {
                return AgentStateObservationResult.Closed(AgentStateObservationCloseReason.ScopeDataCorrupted)
            }
            val binding = AgentStateObservationBinding(
                caller = verified.liveCaller,
                target = decoded.read.identity,
                childrenChangeAuthorized = verified.childrenChangeAuthorized,
            )
            val observed = AgentStateObservedTarget(
                binding = binding,
                read = decoded.read,
                committedTurn = decoded.committedTurn,
            )
            return AgentStateObservationResult.Ready(binding = binding, value = observed)
        }
    }
}

private fun executeBoundReverifyQuery(
    connection: Connection,
    schema: String,
    caller: UserContext,
    expectedTarget: AgentIdentity,
    requireChildrenChangeAuthority: Boolean,
): AgentStateObservationResult<AgentStateObservationBinding> {
    val expectedSchema = connection.expectedCurrentSchema(schema)
    val qualifiedAgents = qualifiedObservationTable(schema, "agents")
    val qualifiedUsers = qualifiedObservationTable(schema, "users")
    val qualifiedTenants = qualifiedObservationTable(schema, "tenants")
    connection.prepareStatement(SelectBoundReverifyTargetSql).use { stmt ->
        stmt.setString(1, expectedSchema)
        stmt.setString(2, qualifiedAgents)
        stmt.setString(3, qualifiedAgents)
        stmt.setString(4, qualifiedUsers)
        stmt.setString(5, qualifiedTenants)
        stmt.setString(6, caller.tenantId.value)
        stmt.setString(7, caller.userId.value)
        stmt.setString(8, expectedTarget.tenantId.value)
        stmt.setString(9, expectedTarget.ownerUserId.value)
        stmt.setInt(10, expectedTarget.agentId.value)
        stmt.executeQuery().use { rows ->
            check(rows.next()) { "Expected primary RR RO A72 bound reverify row." }
            val precheck = verifyBoundPrincipalsAndVisibility(
                rows = rows,
                caller = caller,
                expectedTarget = expectedTarget,
            )
            val verified = when (precheck) {
                is BoundPrecheckResult.Closed -> return AgentStateObservationResult.Closed(precheck.reason)
                is BoundPrecheckResult.Verified -> precheck
            }
            if (requireChildrenChangeAuthority && !verified.childrenChangeAuthorized) {
                return AgentStateObservationResult.Closed(AgentStateObservationCloseReason.ListAgentsDenied)
            }

            val rawTenantId = rows.getString(9)
            if (rawTenantId == null) {
                return AgentStateObservationResult.TargetDeleted(target = expectedTarget)
            }
            val rawOwnerUserId = rows.getString(10)
                ?: return AgentStateObservationResult.Closed(AgentStateObservationCloseReason.ScopeDataCorrupted)
            val rawAgentId = rows.getInt(11)
            if (rows.wasNull()) {
                return AgentStateObservationResult.Closed(AgentStateObservationCloseReason.ScopeDataCorrupted)
            }
            val rawRootId = rows.getInt(12)
            if (rows.wasNull()) {
                return AgentStateObservationResult.Closed(AgentStateObservationCloseReason.ScopeDataCorrupted)
            }
            val rawParentIdVal = rows.getInt(13)
            val parentIdNull = rows.wasNull()
            val rawSessionType = rows.getString(14)
                ?: return AgentStateObservationResult.Closed(AgentStateObservationCloseReason.ScopeDataCorrupted)
            val archivedAt = rows.readObserveNullableInstant(15)

            val liveIdentity = try {
                AgentIdentity(
                    tenantId = TenantId(rawTenantId),
                    ownerUserId = UserId(rawOwnerUserId),
                    agentId = AgentId(rawAgentId),
                    rootAgentId = AgentId(rawRootId),
                    parentAgentId = if (parentIdNull) null else AgentId(rawParentIdVal),
                )
            } catch (_: IllegalArgumentException) {
                return AgentStateObservationResult.Closed(AgentStateObservationCloseReason.ScopeDataCorrupted)
            }
            if (liveIdentity != expectedTarget) {
                return AgentStateObservationResult.Closed(AgentStateObservationCloseReason.ScopeDataCorrupted)
            }
            val sessionType = AgentSessionType.entries.firstOrNull { it.wireName == rawSessionType }
                ?: return AgentStateObservationResult.Closed(AgentStateObservationCloseReason.ScopeDataCorrupted)
            if (!isConsistentObserveSessionType(liveIdentity, sessionType, archivedAt)) {
                return AgentStateObservationResult.Closed(AgentStateObservationCloseReason.ScopeDataCorrupted)
            }
            val binding = AgentStateObservationBinding(
                caller = verified.liveCaller,
                target = liveIdentity,
                childrenChangeAuthorized = verified.childrenChangeAuthorized,
            )
            return AgentStateObservationResult.Ready(binding = binding, value = binding)
        }
    }
}

private sealed interface BoundPrecheckResult {
    data class Verified(
        val liveCaller: UserContext,
        val childrenChangeAuthorized: Boolean,
    ) : BoundPrecheckResult

    data class Closed(
        val reason: AgentStateObservationCloseReason,
    ) : BoundPrecheckResult
}

private fun verifyBoundPrincipalsAndVisibility(
    rows: ResultSet,
    caller: UserContext,
    expectedTarget: AgentIdentity,
): BoundPrecheckResult {
    val visibilityOk = rows.readObservationVisibilityFlagsOk(startColumn = 1)
    val rawCallerRole = rows.getString(7)
        ?: return BoundPrecheckResult.Closed(AgentStateObservationCloseReason.CallerInactiveOrRoleChanged)
    val liveCallerRole = parseObserveTenantRoleOrNull(rawCallerRole)
        ?: return BoundPrecheckResult.Closed(AgentStateObservationCloseReason.CallerInactiveOrRoleChanged)
    if (liveCallerRole != caller.role) {
        return BoundPrecheckResult.Closed(AgentStateObservationCloseReason.CallerInactiveOrRoleChanged)
    }
    val liveCaller = UserContext(
        userId = caller.userId,
        tenantId = caller.tenantId,
        role = liveCallerRole,
    )

    val rawOwnerRole = rows.getString(8)
        ?: return BoundPrecheckResult.Closed(AgentStateObservationCloseReason.OwnerOrTenantDeleting)
    val liveOwnerRole = parseObserveTenantRoleOrNull(rawOwnerRole)
        ?: return BoundPrecheckResult.Closed(AgentStateObservationCloseReason.ScopeDataCorrupted)
    val liveOwner = UserContext(
        userId = expectedTarget.ownerUserId,
        tenantId = expectedTarget.tenantId,
        role = liveOwnerRole,
    )
    if (review(liveCaller, AgentAction.Observe, liveOwner).decision != AgentAccessDecision.Allowed) {
        return BoundPrecheckResult.Closed(AgentStateObservationCloseReason.ObserveDenied)
    }
    if (!visibilityOk) {
        return BoundPrecheckResult.Closed(AgentStateObservationCloseReason.DeletionProofUnavailable)
    }
    val childrenChangeAuthorized =
        review(liveCaller, AgentAction.ListAgents, liveOwner).decision == AgentAccessDecision.Allowed
    return BoundPrecheckResult.Verified(
        liveCaller = liveCaller,
        childrenChangeAuthorized = childrenChangeAuthorized,
    )
}

private data class DecodedObservedTarget(
    val read: AgentRead,
    val committedTurn: CommittedPgTurn,
)

private fun ResultSet.decodeObservedTargetColumnsOrNull(
    startColumn: Int,
    expectedTenantId: TenantId,
    expectedOwnerUserId: UserId,
    expectedAgentId: AgentId,
): DecodedObservedTarget? = try {
    val rawTenantId = getString(startColumn) ?: return null
    val rawOwnerUserId = getString(startColumn + 1) ?: return null
    val rawAgentId = getInt(startColumn + 2)
    if (wasNull()) return null
    val rawRootAgentId = getInt(startColumn + 3)
    if (wasNull()) return null
    val rawParentAgentIdValue = getInt(startColumn + 4)
    val parentAgentIdNull = wasNull()
    if (rawTenantId != expectedTenantId.value ||
        rawOwnerUserId != expectedOwnerUserId.value ||
        rawAgentId != expectedAgentId.value
    ) {
        return null
    }
    val durableVersion = getLong(startColumn + 5)
    if (wasNull()) return null
    val rawRevertClock = getLong(startColumn + 6)
    if (wasNull()) return null
    val headCommitIndex = getLong(startColumn + 7)
    if (wasNull() || headCommitIndex < 0L) return null
    val rawDurablePhase = getString(startColumn + 8) ?: return null
    val hasPendingAsk = getBoolean(startColumn + 9)
    if (wasNull()) return null
    val name = getString(startColumn + 10)
    val rawCwdEnvironment = getString(startColumn + 11) ?: return null
    val rawCwdPath = getString(startColumn + 12) ?: return null
    val rawRunnerKind = getString(startColumn + 13) ?: return null
    val acpClientConfigId = getString(startColumn + 14)
    val createdAt = readObserveNullableInstant(startColumn + 15)
    val updatedAt = readObserveNullableInstant(startColumn + 16)
    val activityAt = readObserveNullableInstant(startColumn + 17)
    val rawSessionType = getString(startColumn + 18) ?: return null
    val archivedAt = readObserveNullableInstant(startColumn + 19)
    val childCount = getLong(startColumn + 20)
    if (wasNull()) return null
    val rawTurnClock = getLong(startColumn + 21)
    if (wasNull()) return null
    val turnStatus = parsePostgresTurnStatus(
        raw = getString(startColumn + 22),
        turnClock = TurnClock(rawTurnClock),
        agentId = AgentId(rawAgentId),
    )
    val turnOpen = turnStatus != TurnStatus.Parked
    val cancellingHandoffPending = getBoolean(startColumn + 23)
    if (wasNull()) return null

    if (headCommitIndex > 0L && activityAt == null) return null
    val identity = AgentIdentity(
        tenantId = TenantId(rawTenantId),
        ownerUserId = UserId(rawOwnerUserId),
        agentId = AgentId(rawAgentId),
        rootAgentId = AgentId(rawRootAgentId),
        parentAgentId = if (parentAgentIdNull) null else AgentId(rawParentAgentIdValue),
    )
    val sessionType = AgentSessionType.entries.firstOrNull { it.wireName == rawSessionType } ?: return null
    if (!isConsistentObserveSessionType(identity, sessionType, archivedAt)) return null
    val lifecycle = if (identity.isRoot) sessionType.rootLifecycle(archivedAt) else null
    val runnerKind = when (PostgresRunnerKind.fromWireName(rawRunnerKind)) {
        PostgresRunnerKind.Responses -> SessionRunnerKind.Responses
        PostgresRunnerKind.Gemini -> SessionRunnerKind.Gemini
        PostgresRunnerKind.Acp -> SessionRunnerKind.Acp
    }
    val committedTurnClock = TurnClock(rawTurnClock)
    val durable = DurableAgentState(
        identity = identity,
        durableVersion = durableVersion,
        head = TimelineHead(revertClock = RevertClock(rawRevertClock), headIndex = headCommitIndex),
        durablePhase = DurablePhase.fromWireName(rawDurablePhase),
        hasPendingAsk = hasPendingAsk,
        name = name,
        cwd = AgentCwd(environmentId = rawCwdEnvironment, path = rawCwdPath),
        runnerRef = RunnerRef(kind = runnerKind, clientConfigId = acpClientConfigId),
        createdAt = createdAt,
        updatedAt = updatedAt,
        activityAt = activityAt,
        lifecycle = lifecycle,
        childCount = childCount,
    )
    DecodedObservedTarget(
        read = AgentRead(
            durable = durable,
            committedTurnClock = committedTurnClock,
        ),
        committedTurn = CommittedPgTurn(
            turnClock = committedTurnClock,
            turnOpen = turnOpen,
            cancellingHandoffPending = cancellingHandoffPending,
        ),
    )
} catch (_: IllegalArgumentException) {
    null
} catch (_: IllegalStateException) {
    null
} catch (_: NoSuchElementException) {
    null
}

private fun ResultSet.readObservationVisibilityFlagsOk(startColumn: Int): Boolean {
    for (offset in 0 until 6) {
        val value = getBoolean(startColumn + offset)
        if (wasNull() || !value) return false
    }
    return true
}

private fun isConsistentObserveSessionType(
    identity: AgentIdentity,
    sessionType: AgentSessionType,
    archivedAt: Instant?,
): Boolean = if (identity.isRoot) {
    when (sessionType) {
        AgentSessionType.Subagent -> false
        AgentSessionType.Archived -> archivedAt != null
        AgentSessionType.Active, AgentSessionType.Scheduled -> archivedAt == null
    }
} else {
    sessionType == AgentSessionType.Subagent && archivedAt == null
}

private fun parseObserveTenantRoleOrNull(raw: String): TenantRole? = when (raw) {
    "owner" -> TenantRole.Owner
    "admin" -> TenantRole.Admin
    "member" -> TenantRole.Member
    else -> null
}

private fun ResultSet.readObserveNullableInstant(columnIndex: Int): Instant? {
    val javaInstant = getObject(columnIndex, OffsetDateTime::class.java)?.toInstant() ?: return null
    return Instant.fromEpochSeconds(javaInstant.epochSecond, javaInstant.nano)
}

private const val ObservationVisibilityChecksSql: String = """
        pg_catalog.current_schema() = ? AS schema_ok,
        pg_catalog.to_regclass('agents') = pg_catalog.to_regclass(?) AS agents_ok,
        pg_catalog.has_table_privilege(pg_catalog.to_regclass(?), 'INSERT') AS agents_insert_ok,
        pg_catalog.to_regclass('users') = pg_catalog.to_regclass(?) AS users_ok,
        pg_catalog.to_regclass('tenants') = pg_catalog.to_regclass(?) AS tenants_ok,
        NOT pg_catalog.pg_is_in_recovery() AS primary_ok
"""

private const val ObservedAgentColumnsSql: String = """
        a.tenant_id,
        a.owner_user_id,
        a.agent_id,
        a.root_agent_id,
        a.parent_agent_id,
        a.durable_version,
        a.revert_clock,
        a.head_commit_index,
        a.durable_phase,
        a.has_pending_ask,
        a.name,
        a.cwd_environment,
        a.cwd_path,
        a.provider_config->>'type',
        CASE WHEN a.provider_config->>'type' = 'acp' THEN a.provider_config->>'clientConfigId' ELSE NULL END,
        a.created_at,
        a.updated_at,
        a.activity_at,
        a.session_type,
        a.archived_at,
        a.child_count,
        a.turn_clock,
        a.turn_status,
        a.cancelling_handoff_pending
"""

private const val SelectEstablishObservedTargetSql: String = """
    SELECT
        $ObservationVisibilityChecksSql,
        (
            SELECT u.tenant_role
            FROM users AS u
            JOIN tenants AS t
              ON t.tenant_id = u.tenant_id
             AND t.deleting_at IS NULL
            WHERE u.tenant_id = ?
              AND u.user_id = ?
              AND u.deleting_at IS NULL
        ) AS caller_role,
        pu.tenant_role AS owner_role,
        $ObservedAgentColumnsSql
    FROM (SELECT 1) AS guard
    LEFT JOIN agents AS a
      ON a.agent_id = ?
     AND a.tenant_id = ?
    LEFT JOIN tenants AS pt
      ON pt.tenant_id = a.tenant_id
     AND pt.deleting_at IS NULL
    LEFT JOIN users AS pu
      ON pu.tenant_id = pt.tenant_id
     AND pu.user_id = a.owner_user_id
     AND pu.deleting_at IS NULL
"""

private const val SelectBoundObservedTargetSql: String = """
    SELECT
        $ObservationVisibilityChecksSql,
        (
            SELECT u.tenant_role
            FROM users AS u
            JOIN tenants AS t
              ON t.tenant_id = u.tenant_id
             AND t.deleting_at IS NULL
            WHERE u.tenant_id = ?
              AND u.user_id = ?
              AND u.deleting_at IS NULL
        ) AS caller_role,
        (
            SELECT u.tenant_role
            FROM users AS u
            JOIN tenants AS t
              ON t.tenant_id = u.tenant_id
             AND t.deleting_at IS NULL
            WHERE u.tenant_id = ?
              AND u.user_id = ?
              AND u.deleting_at IS NULL
        ) AS expected_owner_role,
        $ObservedAgentColumnsSql
    FROM (SELECT 1) AS guard
    LEFT JOIN agents AS a
      ON a.agent_id = ?
"""

private const val SelectBoundReverifyTargetSql: String = """
    SELECT
        $ObservationVisibilityChecksSql,
        (
            SELECT u.tenant_role
            FROM users AS u
            JOIN tenants AS t
              ON t.tenant_id = u.tenant_id
             AND t.deleting_at IS NULL
            WHERE u.tenant_id = ?
              AND u.user_id = ?
              AND u.deleting_at IS NULL
        ) AS caller_role,
        (
            SELECT u.tenant_role
            FROM users AS u
            JOIN tenants AS t
              ON t.tenant_id = u.tenant_id
             AND t.deleting_at IS NULL
            WHERE u.tenant_id = ?
              AND u.user_id = ?
              AND u.deleting_at IS NULL
        ) AS expected_owner_role,
        a.tenant_id,
        a.owner_user_id,
        a.agent_id,
        a.root_agent_id,
        a.parent_agent_id,
        a.session_type,
        a.archived_at
    FROM (SELECT 1) AS guard
    LEFT JOIN agents AS a
      ON a.agent_id = ?
"""
