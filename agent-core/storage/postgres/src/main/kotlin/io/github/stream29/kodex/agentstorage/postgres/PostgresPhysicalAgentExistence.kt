package io.github.stream29.kodex.agentstorage.postgres

import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.UserId
import io.github.stream29.kodex.eventbus.postgres.quotePostgresIdentifier
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.sql.Connection
import java.sql.ResultSet
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.TimeSource

/** Maximum JDBC query timeout (seconds) for physical Agent existence probes. */
public const val PhysicalAgentQueryTimeoutSeconds: Int = 1

private fun ResultSet.getStrictTrue(column: Int): Boolean {
    val value = getBoolean(column)
    return !wasNull() && value
}

private fun requireTrustedPhysicalAgentVisibility(
    rows: ResultSet,
    qualifiedAgents: String,
    expectedSchema: String,
) {
    if (!rows.getStrictTrue(1)) {
        throw PostgresFailure(
            kind = PostgresErrorKind.InsufficientPrivilege,
            sqlState = "42501",
            message = "PostgreSQL current_schema() does not match expected schema '$expectedSchema' for physical Agent existence read.",
        )
    }
    if (!rows.getStrictTrue(2)) {
        throw PostgresFailure(
            kind = PostgresErrorKind.InsufficientPrivilege,
            sqlState = "42501",
            message = "PostgreSQL unqualified 'agents' does not resolve to $qualifiedAgents for physical Agent existence read.",
        )
    }
    if (!rows.getStrictTrue(3)) {
        throw PostgresFailure(
            kind = PostgresErrorKind.InsufficientPrivilege,
            sqlState = "42501",
            message = "Primary PostgreSQL role lacks INSERT privilege on $qualifiedAgents required by agents_access global visibility.",
        )
    }
}

private fun requireTrustedAgentCommitsVisibility(
    rows: ResultSet,
    expectedLogicalCommits: String,
    qualifiedPhysicalCommits: String,
    schema: String,
) {
    if (!rows.getStrictTrue(4)) {
        throw PostgresFailure(
            kind = PostgresErrorKind.InsufficientPrivilege,
            sqlState = "42501",
            message = "PostgreSQL unqualified 'agent_commits' does not resolve to $expectedLogicalCommits for physical Agent snapshot read.",
        )
    }
    if (!rows.getStrictTrue(5)) {
        throw PostgresFailure(
            kind = PostgresErrorKind.InsufficientPrivilege,
            sqlState = "42501",
            message = "Primary PostgreSQL role lacks INSERT privilege on physical $qualifiedPhysicalCommits required for complete Agent state snapshot read in schema '$schema'.",
        )
    }
}

private fun qualifiedTable(schema: String, table: String): String =
    "${quotePostgresIdentifier(schema)}.${quotePostgresIdentifier(table)}"

private fun qualifiedAgentsTable(schema: String): String = qualifiedTable(schema, "agents")

/**
 * Same-snapshot physical inspection result for a managed-retention Agent candidate.
 *
 * Distinguishes physical absence from an existing row whose owner user or tenant is being
 * deleted so callers wait for physical deletion instead of treating a soft-deleted owner as
 * physically removed.
 */
public sealed interface PhysicalAgentSnapshot {
    /** No physical row exists in `agents` for the requested ID. */
    public data object Missing : PhysicalAgentSnapshot

    /** The physical `agents` row still exists, but its owner user or tenant is deleting. */
    public data object OwnerDeleting : PhysicalAgentSnapshot

    /**
     * The physical `agents` row exists with an active owner and tenant.
     *
     * @property owner Active execution principal owning this Agent.
     * @property revertClock Current `agents.revert_clock` read in the same snapshot as [state].
     * @property state Durable [AgentState] projected via [agentStateJoinSql] in the same snapshot.
     */
    public data class Active(
        public val owner: UserContext,
        public val revertClock: RevertClock,
        public val state: AgentState,
    ) : PhysicalAgentSnapshot
}

/**
 * Checks physical existence of [agentId] in `<schema>."agents"` on [this] primary write connection.
 *
 * Verifies `current_schema()`, unqualified `agents` resolution (matching the `agents_access` RLS
 * policy), and `INSERT` privilege in the same SQL query so tenant-scoped or read-only sessions can
 * never masquerade as missing physical rows.
 */
public fun Connection.readPhysicalAgentExists(
    schema: String,
    agentId: AgentId,
    queryTimeoutSeconds: Int = PhysicalAgentQueryTimeoutSeconds,
): Boolean {
    check(!isClosed) { "PostgreSQL connection is closed." }
    check(!isReadOnly) { "Physical Agent existence read requires the primary write connection." }
    require(queryTimeoutSeconds > 0) { "queryTimeoutSeconds must be positive, got $queryTimeoutSeconds." }
    val expectedSchema = expectedCurrentSchema(schema)
    val qualified = qualifiedAgentsTable(schema)
    val sql =
        """
        SELECT pg_catalog.current_schema() = ?,
               pg_catalog.to_regclass('agents') = pg_catalog.to_regclass(?),
               pg_catalog.has_table_privilege(pg_catalog.to_regclass(?), 'INSERT'),
               CASE
                   WHEN pg_catalog.current_schema() = ?
                    AND pg_catalog.to_regclass('agents') = pg_catalog.to_regclass(?)
                    AND pg_catalog.has_table_privilege(pg_catalog.to_regclass(?), 'INSERT')
                   THEN EXISTS (SELECT 1 FROM $qualified WHERE agent_id = ?)
                   ELSE NULL
               END
        """.trimIndent()
    return prepareStatement(sql).use { stmt ->
        stmt.queryTimeout = queryTimeoutSeconds
        stmt.setString(1, expectedSchema)
        stmt.setString(2, qualified)
        stmt.setString(3, qualified)
        stmt.setString(4, expectedSchema)
        stmt.setString(5, qualified)
        stmt.setString(6, qualified)
        stmt.setInt(7, agentId.value)
        stmt.executeQuery().use { rows ->
            check(rows.next()) { "Physical Agent existence query returned no row." }
            requireTrustedPhysicalAgentVisibility(rows, qualified, expectedSchema)
            val exists = rows.getBoolean(4)
            check(!rows.wasNull()) { "Physical Agent existence result was unexpectedly null." }
            exists
        }
    }
}

/**
 * Batch physical existence check against `<schema>."agents"` on [this] primary write connection.
 * Returns only the subset of [agentIds] that physically exist.
 */
public fun Connection.readPhysicalAgentsExist(
    schema: String,
    agentIds: Collection<AgentId>,
    queryTimeoutSeconds: Int = PhysicalAgentQueryTimeoutSeconds,
): Set<AgentId> {
    if (agentIds.isEmpty()) return emptySet()
    check(!isClosed) { "PostgreSQL connection is closed." }
    check(!isReadOnly) { "Physical Agent existence batch read requires the primary write connection." }
    require(queryTimeoutSeconds > 0) { "queryTimeoutSeconds must be positive, got $queryTimeoutSeconds." }
    val expectedSchema = expectedCurrentSchema(schema)
    val qualified = qualifiedAgentsTable(schema)
    val uniqueIds = agentIds.mapTo(LinkedHashSet()) { it.value }.toTypedArray()
    val sql =
        """
        SELECT pg_catalog.current_schema() = ?,
               pg_catalog.to_regclass('agents') = pg_catalog.to_regclass(?),
               pg_catalog.has_table_privilege(pg_catalog.to_regclass(?), 'INSERT'),
               CASE
                   WHEN pg_catalog.current_schema() = ?
                    AND pg_catalog.to_regclass('agents') = pg_catalog.to_regclass(?)
                    AND pg_catalog.has_table_privilege(pg_catalog.to_regclass(?), 'INSERT')
                   THEN COALESCE(
                       ARRAY(SELECT a.agent_id FROM $qualified a WHERE a.agent_id = ANY(?)),
                       ARRAY[]::integer[]
                   )
                   ELSE NULL
               END
        """.trimIndent()
    val idsArray = createArrayOf("integer", uniqueIds)
    try {
        return prepareStatement(sql).use { stmt ->
            stmt.queryTimeout = queryTimeoutSeconds
            stmt.setString(1, expectedSchema)
            stmt.setString(2, qualified)
            stmt.setString(3, qualified)
            stmt.setString(4, expectedSchema)
            stmt.setString(5, qualified)
            stmt.setString(6, qualified)
            stmt.setArray(7, idsArray)
            stmt.executeQuery().use { rows ->
                check(rows.next()) { "Physical Agent existence batch query returned no row." }
                requireTrustedPhysicalAgentVisibility(rows, qualified, expectedSchema)
                val resultArray = rows.getArray(4) ?: return emptySet()
                try {
                    val elements = resultArray.array as? Array<*>
                        ?: error("Unexpected array payload in physical Agent existence batch read.")
                    buildSet(elements.size) {
                        for (element in elements) {
                            val id = (element as? Number)?.toInt()
                                ?: error("Unexpected element type in physical Agent existence batch read.")
                            add(AgentId(id))
                        }
                    }
                } finally {
                    resultArray.free()
                }
            }
        }
    } finally {
        idsArray.free()
    }
}

/**
 * Dynamic coroutine-local binding for the interactive control admission same-connection existence
 * callback. Scoped strictly to `(database, agentId)` inside `admitInteractiveControl`'s `admit()`
 * call so Redis never receives a JDBC connection and never performs a secondary pool borrow.
 */
public class InteractiveAgentExistenceScope internal constructor(
    private val database: PostgresDatabase,
    private val agentId: AgentId,
    private val check: suspend () -> Boolean,
    private val previous: InteractiveAgentExistenceScope?,
) : AbstractCoroutineContextElement(Key) {
    internal fun findBinding(targetDatabase: PostgresDatabase, targetAgentId: AgentId): (suspend () -> Boolean)? =
        when {
            database === targetDatabase && agentId == targetAgentId -> check
            else -> previous?.findBinding(targetDatabase, targetAgentId)
        }

    public companion object Key : CoroutineContext.Key<InteractiveAgentExistenceScope>
}

/**
 * Binds a serialized, same-connection physical Agent existence callback for `(this, [agentId])`
 * for the dynamic extent of [block].
 *
 * - When [rootRowLocked] is `true`, the already-locked root row proves physical existence without
 *   issuing an extra statement.
 * - Otherwise executes a fresh `READ COMMITTED` statement on [connection] with a 1-second JDBC
 *   query timeout bounded by [remainingBudget], checking cancellation before and after.
 * - Invalidates the binding in `finally` before returning so escaped coroutines cannot reuse
 *   [connection] after [block] exits.
 */
public suspend fun <R> PostgresDatabase.withInteractivePhysicalAgentExistence(
    agentId: AgentId,
    remainingBudget: Duration,
    rootRowLocked: Boolean,
    connection: Connection,
    dispatcher: CoroutineDispatcher = ioDispatcher,
    block: suspend () -> R,
): R {
    val start = TimeSource.Monotonic.markNow()
    val mutex = Mutex()
    val active = AtomicBoolean(true)
    val database = this
    val schemaName = schema
    val binding = InteractiveAgentExistenceScope(
        database = database,
        agentId = agentId,
        previous = currentCoroutineContext()[InteractiveAgentExistenceScope],
        check = {
            currentCoroutineContext().ensureActive()
            mutex.withLock {
                check(active.get()) { "Interactive physical Agent existence binding is no longer active." }
                currentCoroutineContext().ensureActive()
                if (!(remainingBudget - start.elapsedNow()).isPositive()) {
                    throw CancellationException(
                        "Interactive control admission budget exhausted before physical Agent existence check.",
                    )
                }
                if (rootRowLocked) {
                    return@withLock true
                }
                val exists = withContext(dispatcher) {
                    check(!connection.isClosed) { "Admission PostgreSQL connection is closed." }
                    check(connection.transactionIsolation == Connection.TRANSACTION_READ_COMMITTED) {
                        "Admission physical Agent existence check requires READ COMMITTED isolation."
                    }
                    connection.readPhysicalAgentExists(
                        schema = schemaName,
                        agentId = agentId,
                        queryTimeoutSeconds = PhysicalAgentQueryTimeoutSeconds,
                    )
                }
                currentCoroutineContext().ensureActive()
                if (!(remainingBudget - start.elapsedNow()).isPositive()) {
                    throw CancellationException(
                        "Interactive control admission budget exhausted after physical Agent existence check.",
                    )
                }
                exists
            }
        },
    )
    return try {
        withContext(binding) { block() }
    } finally {
        active.set(false)
    }
}

/**
 * Checks physical existence of [agentId] against the primary write pool. Inside a matching
 * [withInteractivePhysicalAgentExistence] dynamic scope, reuses the bound same-connection callback
 * without borrowing from the pool.
 */
public suspend fun PostgresDatabase.physicalAgentExists(agentId: AgentId): Boolean {
    currentCoroutineContext().ensureActive()
    val bound = currentCoroutineContext()[InteractiveAgentExistenceScope]?.findBinding(this, agentId)
    if (bound != null) return bound()
    val schemaName = schema
    val exists = withCancelableConnection(
        dispatcher = ioDispatcher,
        prepare = { jdbc ->
            jdbc.readPhysicalAgentExists(
                schema = schemaName,
                agentId = agentId,
                queryTimeoutSeconds = PhysicalAgentQueryTimeoutSeconds,
            )
        },
        afterPrepare = { _, present -> present },
    )
    currentCoroutineContext().ensureActive()
    return exists
}

/**
 * Batch physical existence check against the primary write pool (independent short query, no
 * multi-statement transaction waiting on Redis).
 */
public suspend fun PostgresDatabase.physicalAgentsExist(agentIds: Collection<AgentId>): Set<AgentId> {
    if (agentIds.isEmpty()) return emptySet()
    currentCoroutineContext().ensureActive()
    val schemaName = schema
    val present = withCancelableConnection(
        dispatcher = ioDispatcher,
        prepare = { jdbc ->
            jdbc.readPhysicalAgentsExist(
                schema = schemaName,
                agentIds = agentIds,
                queryTimeoutSeconds = PhysicalAgentQueryTimeoutSeconds,
            )
        },
        afterPrepare = { _, ids -> ids },
    )
    currentCoroutineContext().ensureActive()
    return present
}

/**
 * Reads active `owner`, `revert_clock`, and durable [AgentState] (via [agentStateJoinSql]) for
 * [agentId] in a single `READ COMMITTED` statement snapshot on [this] primary write connection.
 *
 * Verifies `current_schema()`, unqualified `agents`/`agent_commits` resolution, and `INSERT`
 * privileges on both tables in the same SQL statement so tenant RLS or read-only/private-payload
 * restrictions can never masquerade as missing rows or incomplete state.
 */
public fun Connection.readPhysicalAgentSnapshot(
    schema: String,
    agentId: AgentId,
    queryTimeoutSeconds: Int = PhysicalAgentQueryTimeoutSeconds,
): PhysicalAgentSnapshot {
    check(!isClosed) { "PostgreSQL connection is closed." }
    check(!isReadOnly) { "Physical Agent snapshot read requires the primary write connection." }
    check(transactionIsolation == Connection.TRANSACTION_READ_COMMITTED) {
        "Physical Agent snapshot read requires READ COMMITTED isolation."
    }
    require(queryTimeoutSeconds > 0) { "queryTimeoutSeconds must be positive, got $queryTimeoutSeconds." }
    val expectedSchema = expectedCurrentSchema(schema)
    val qualifiedAgents = qualifiedAgentsTable(schema)
    val expectedLogicalCommits = qualifiedTable(expectedSchema, "agent_commits")
    val qualifiedPhysicalCommits = qualifiedTable(schema, "agent_commits")
    val qualifiedUsers = qualifiedTable(schema, "users")
    val qualifiedTenants = qualifiedTable(schema, "tenants")
    val sql =
        """
        SELECT v.schema_ok,
               v.agents_ok,
               v.agents_insert_ok,
               v.commits_ok,
               v.commits_insert_ok,
               r.agent_id,
               r.owner_user_id,
               r.owner_tenant_id,
               r.owner_tenant_role,
               r.revert_clock,
               r.state_type,
               r.state_payload,
               r.pending_payload
        FROM (
            SELECT pg_catalog.current_schema() = ? AS schema_ok,
                   pg_catalog.to_regclass('agents') = pg_catalog.to_regclass(?) AS agents_ok,
                   pg_catalog.has_table_privilege(pg_catalog.to_regclass(?), 'INSERT') AS agents_insert_ok,
                   pg_catalog.to_regclass('agent_commits') = pg_catalog.to_regclass(?) AS commits_ok,
                   pg_catalog.has_table_privilege(pg_catalog.to_regclass(?), 'INSERT') AS commits_insert_ok
        ) v
        LEFT JOIN LATERAL (
            SELECT a.agent_id,
                   u.user_id AS owner_user_id,
                   u.tenant_id AS owner_tenant_id,
                   u.tenant_role AS owner_tenant_role,
                   a.revert_clock,
                   agent_state.state_type,
                   agent_state.state_payload,
                   agent_state.pending_payload
            FROM $qualifiedAgents a
            LEFT JOIN (
                $qualifiedUsers u
                JOIN $qualifiedTenants t
                  ON t.tenant_id = u.tenant_id
                 AND t.deleting_at IS NULL
            ) ON u.user_id = a.owner_user_id
             AND u.tenant_id = a.tenant_id
             AND u.deleting_at IS NULL
            ${agentStateJoinSql("a.agent_id")}
            WHERE v.schema_ok
              AND v.agents_ok
              AND v.agents_insert_ok
              AND v.commits_ok
              AND v.commits_insert_ok
              AND a.agent_id = ?
        ) r ON TRUE
        """.trimIndent()
    return prepareStatement(sql).use { stmt ->
        stmt.queryTimeout = queryTimeoutSeconds
        stmt.setString(1, expectedSchema)
        stmt.setString(2, qualifiedAgents)
        stmt.setString(3, qualifiedAgents)
        stmt.setString(4, expectedLogicalCommits)
        stmt.setString(5, qualifiedPhysicalCommits)
        stmt.setInt(6, agentId.value)
        stmt.executeQuery().use { rows ->
            check(rows.next()) { "Physical Agent snapshot query returned no row." }
            requireTrustedPhysicalAgentVisibility(rows, qualifiedAgents, expectedSchema)
            requireTrustedAgentCommitsVisibility(rows, expectedLogicalCommits, qualifiedPhysicalCommits, schema)
            rows.getInt(6)
            if (rows.wasNull()) return PhysicalAgentSnapshot.Missing
            val ownerUserId = rows.getString(7)
            val ownerTenantId = rows.getString(8)
            val ownerTenantRole = rows.getString(9)
            if (ownerUserId == null || ownerTenantId == null || ownerTenantRole == null) {
                return PhysicalAgentSnapshot.OwnerDeleting
            }
            val revertClock = rows.getLong(10)
            check(!rows.wasNull()) { "Physical Agent snapshot revert_clock was unexpectedly null." }
            PhysicalAgentSnapshot.Active(
                owner = UserContext(UserId(ownerUserId), TenantId(ownerTenantId), tenantRole(ownerTenantRole)),
                revertClock = RevertClock(revertClock),
                state = rows.agentState(),
            )
        }
    }
}

/**
 * Reads the same-snapshot physical retention state for [agentId] against the primary write pool
 * using a short explicit logical-surface transaction on [dispatcher] (no transaction held open
 * across Redis I/O; locks `schema_version` before snapshot and resolves R8 `L`/`F` `search_path`).
 */
public suspend fun PostgresDatabase.physicalAgentSnapshot(
    agentId: AgentId,
    dispatcher: CoroutineDispatcher = ioDispatcher,
): PhysicalAgentSnapshot {
    currentCoroutineContext().ensureActive()
    val schemaName = schema
    val snapshot = withCancelableLogicalTransaction(
        dispatcher = dispatcher,
        isolation = PostgresTransactionIsolation.ReadCommittedReadOnly,
        prepare = { jdbc ->
            jdbc.readPhysicalAgentSnapshot(
                schema = schemaName,
                agentId = agentId,
                queryTimeoutSeconds = PhysicalAgentQueryTimeoutSeconds,
            )
        },
        afterPrepare = { _, result -> result },
    )
    currentCoroutineContext().ensureActive()
    return snapshot
}
