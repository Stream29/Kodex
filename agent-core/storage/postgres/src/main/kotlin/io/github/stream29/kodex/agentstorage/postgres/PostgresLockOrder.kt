package io.github.stream29.kodex.agentstorage.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AwaitId
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import kotlinx.coroutines.CoroutineDispatcher
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.sql.Connection
import java.time.OffsetDateTime
import kotlin.time.Instant
import kotlin.time.toKotlinInstant

/**
 * Advisory lock tag (`'KDXS'`) partitioning Level 1 session-tree locks in the global lock order:
 * `Tree(root agent ID ↑) -> agents(agent_id ↑) -> schedules(schedule_id ↑)`
 * `-> event_awaits(await_id ↑) -> dynamic_events(event_id COLLATE "C" ↑) -> event_interests`
 * `-> pg_wakeup_outbox(agent_id, id ↑) -> scheduled_jobs(kind COLLATE "C", job_key COLLATE "C" ↑)`.
 */
public const val SESSION_TREE_LOCK_TAG: Int = 0x4B445853

public enum class TreeLockMode {
    Shared,
    Exclusive,
}

public enum class RowLockMode(internal val sqlClause: String) {
    KeyShare("FOR KEY SHARE"),
    NoKeyUpdate("FOR NO KEY UPDATE"),
    Update("FOR UPDATE"),
}

/**
 * Thrown inside a transaction when lock-order pre-read participants drifted concurrently.
 * Roll back the entire transaction and retry from the unlocked pre-read phase.
 */
public class LockOrderDriftException(message: String) : IllegalStateException(message)

/**
 * Runs [block] inside a top-level transaction, rolling back and retrying on [LockOrderDriftException]
 * so higher-level locks are never acquired out of order after a lower-level lock is already held.
 */
public fun <T> PostgresDatabase.transactionRetryingDrift(
    maxAttempts: Int = 16,
    block: JdbcTransaction.() -> T,
): T {
    require(maxAttempts >= 1) { "maxAttempts must be positive: $maxAttempts" }
    var lastDrift: LockOrderDriftException? = null
    repeat(maxAttempts) {
        try {
            return transaction(block)
        } catch (drift: LockOrderDriftException) {
            lastDrift = drift
        }
    }
    throw checkNotNull(lastDrift)
}

public suspend fun <T> PostgresDatabase.suspendTransactionRetryingDrift(
    dispatcher: CoroutineDispatcher? = null,
    maxAttempts: Int = 16,
    block: JdbcTransaction.() -> T,
): T {
    require(maxAttempts >= 1) { "maxAttempts must be positive: $maxAttempts" }
    var lastDrift: LockOrderDriftException? = null
    repeat(maxAttempts) {
        try {
            return if (dispatcher != null) suspendTransaction(dispatcher, block) else suspendTransaction(block)
        } catch (drift: LockOrderDriftException) {
            lastDrift = drift
        }
    }
    throw checkNotNull(lastDrift)
}

/** Acquires a transaction-scoped shared session-tree advisory lock on [rootAgentId] (Level 1). */
public fun Connection.acquireSessionTreeSharedLock(rootAgentId: AgentId) {
    prepareStatement("SELECT pg_catalog.pg_advisory_xact_lock_shared(?, ?)").use { stmt ->
        stmt.setInt(1, SESSION_TREE_LOCK_TAG)
        stmt.setInt(2, rootAgentId.value)
        stmt.executeQuery().close()
    }
}

/** Acquires a transaction-scoped exclusive session-tree advisory lock on [rootAgentId] (Level 1). */
public fun Connection.acquireSessionTreeExclusiveLock(rootAgentId: AgentId) {
    prepareStatement("SELECT pg_catalog.pg_advisory_xact_lock(?, ?)").use { stmt ->
        stmt.setInt(1, SESSION_TREE_LOCK_TAG)
        stmt.setInt(2, rootAgentId.value)
        stmt.executeQuery().close()
    }
}

public fun JdbcTransaction.acquireSessionTreeSharedLock(rootAgentId: AgentId) {
    (connection.connection as Connection).acquireSessionTreeSharedLock(rootAgentId)
}

public fun JdbcTransaction.acquireSessionTreeExclusiveLock(rootAgentId: AgentId) {
    (connection.connection as Connection).acquireSessionTreeExclusiveLock(rootAgentId)
}

/**
 * Acquires Level 1 session-tree locks in strictly ascending `root_agent_id` order.
 * Callers must merge multiple requests for the same root to the strongest [TreeLockMode] beforehand.
 */
public fun JdbcTransaction.acquireSessionTreeLocks(locks: Map<AgentId, TreeLockMode>) {
    if (locks.isEmpty()) return
    val jdbc = connection.connection as Connection
    for ((rootId, mode) in locks.entries.sortedBy { it.key.value }) {
        when (mode) {
            TreeLockMode.Shared -> jdbc.acquireSessionTreeSharedLock(rootId)
            TreeLockMode.Exclusive -> jdbc.acquireSessionTreeExclusiveLock(rootId)
        }
    }
}

/** Scalar SQL expression for the root of an Agent; the expression must be trusted SQL. */
public fun rootAgentIdSql(agentIdExpression: String): String = """
    (WITH RECURSIVE ancestors AS (
        SELECT seed.agent_id, seed.parent_agent_id
        FROM agents seed WHERE seed.agent_id = ($agentIdExpression)
        UNION
        SELECT p.agent_id, p.parent_agent_id
        FROM agents p JOIN ancestors c ON p.agent_id = c.parent_agent_id
    ) SELECT agent_id FROM ancestors WHERE parent_agent_id IS NULL)
""".trimIndent()

/** Unlocked parent-chain lookup for Level 1 lock planning. */
public fun Connection.lookupRootAgentId(agentId: AgentId): AgentId? =
    prepareStatement("SELECT ${rootAgentIdSql("?")}").use { stmt ->
        stmt.setInt(1, agentId.value)
        stmt.executeQuery().use { rs ->
            if (!rs.next()) null else rs.getInt(1).let { if (rs.wasNull()) null else AgentId(it) }
        }
    }

public fun JdbcTransaction.lookupRootAgentId(agentId: AgentId): AgentId? =
    (connection.connection as Connection).lookupRootAgentId(agentId)

/** Unlocked batch parent-chain lookup for Level 1 lock planning. */
public fun JdbcTransaction.lookupRootAgentIds(agentIds: Collection<AgentId>): Map<AgentId, AgentId> {
    if (agentIds.isEmpty()) return emptyMap()
    val jdbc = connection.connection as Connection
    val distinct = agentIds.mapTo(LinkedHashSet()) { it.value }.toTypedArray()
    val array = jdbc.createArrayOf("int4", distinct)
    return try {
        jdbc.prepareStatement(
            """
            WITH RECURSIVE ancestors AS (
                SELECT agent_id AS origin, agent_id, parent_agent_id FROM agents WHERE agent_id = ANY(?)
                UNION
                SELECT c.origin, p.agent_id, p.parent_agent_id FROM agents p JOIN ancestors c ON p.agent_id = c.parent_agent_id
            ) SELECT origin, agent_id FROM ancestors WHERE parent_agent_id IS NULL
            """.trimIndent(),
        ).use { stmt ->
            stmt.setArray(1, array)
            stmt.executeQuery().use { rs ->
                buildMap {
                    while (rs.next()) put(AgentId(rs.getInt(1)), AgentId(rs.getInt(2)))
                }
            }
        }
    } finally {
        array.free()
    }
}

/** Locked metadata projection for an `agents` row (Level 2). */
public data class LockedAgentMetadata(
    public val agentId: AgentId,
    public val rootAgentId: AgentId,
    public val parentAgentId: AgentId?,
    public val revertClock: RevertClock,
    public val turnClock: TurnClock,
) {
    public val isRoot: Boolean get() = parentAgentId == null
}

/**
 * Locks all requested `agents` rows strictly in ascending `agent_id` order (Level 2), using each
 * agent's requested [RowLockMode].
 */
public fun JdbcTransaction.lockAgentsAscending(locks: Map<AgentId, RowLockMode>): Map<AgentId, LockedAgentMetadata> {
    if (locks.isEmpty()) return emptyMap()
    val jdbc = connection.connection as Connection
    val result = LinkedHashMap<AgentId, LockedAgentMetadata>(locks.size)
    for ((agentId, mode) in locks.entries.sortedBy { it.key.value }) {
        val row = jdbc.prepareStatement(
            """
            SELECT a.agent_id, ${rootAgentIdSql("a.agent_id")}, parent_agent_id,
                   revert_clock, turn_clock
            FROM agents a
            WHERE agent_id = ?
            ${mode.sqlClause}
            """.trimIndent(),
        ).use { stmt ->
            stmt.setInt(1, agentId.value)
            stmt.executeQuery().use { rs ->
                if (!rs.next()) null else LockedAgentMetadata(
                    agentId = AgentId(rs.getInt(1)),
                    rootAgentId = AgentId(rs.getInt(2)),
                    parentAgentId = rs.getInt(3).let { if (rs.wasNull()) null else AgentId(it) },
                    revertClock = RevertClock(rs.getLong(4)),
                    turnClock = TurnClock(rs.getLong(5)),
                )
            }
        }
        if (row != null) result[agentId] = row
    }
    return result
}

/**
 * Convenience helper for single-agent in-tree writes: acquires Level 1 shared tree lock for
 * [agentId]'s root, then Level 2 [mode] lock on `agents(agentId)` and re-verifies root stability.
 * Returns `null` if [agentId] does not exist.
 */
public fun JdbcTransaction.lockSingleAgentInTree(
    agentId: AgentId,
    mode: RowLockMode = RowLockMode.NoKeyUpdate,
): LockedAgentMetadata? {
    val preRoot = lookupRootAgentId(agentId) ?: return null
    acquireSessionTreeSharedLock(preRoot)
    val locked = lockAgentsAscending(mapOf(agentId to mode))[agentId] ?: return null
    if (locked.rootAgentId != preRoot) {
        throw LockOrderDriftException("Agent $agentId root drifted from $preRoot to ${locked.rootAgentId}.")
    }
    return locked
}

/** Reads PostgreSQL's authoritative `clock_timestamp()` normalized to microsecond precision. */
public fun JdbcTransaction.pgClockTimestamp(): Instant {
    val jdbc = connection.connection as Connection
    return jdbc.createStatement().use { stmt ->
        stmt.executeQuery("SELECT pg_catalog.clock_timestamp()").use { rs ->
            check(rs.next())
            rs.getObject(1, OffsetDateTime::class.java).toInstant().toKotlinInstant().normalizeToPostgresMicros()
        }
    }
}

internal fun mergeTreeLock(target: MutableMap<AgentId, TreeLockMode>, rootId: AgentId, mode: TreeLockMode) {
    val existing = target[rootId]
    if (existing == null || mode == TreeLockMode.Exclusive) {
        target[rootId] = mode
    }
}

internal fun mergeRowLock(target: MutableMap<AgentId, RowLockMode>, agentId: AgentId, mode: RowLockMode) {
    val existing = target[agentId]
    if (existing == null || mode.ordinal > existing.ordinal) {
        target[agentId] = mode
    }
}

internal fun JdbcTransaction.lockAwaitIdsAscending(awaitIds: Collection<AwaitId>): List<AwaitId> {
    if (awaitIds.isEmpty()) return emptyList()
    val sorted = awaitIds.mapTo(LinkedHashSet()) { it.value }.sorted()
    val jdbc = connection.connection as Connection
    val array = jdbc.createArrayOf("int8", sorted.toTypedArray())
    return try {
        jdbc.prepareStatement(
            "SELECT await_id FROM event_awaits WHERE await_id = ANY(?) ORDER BY await_id ASC FOR UPDATE",
        ).use { stmt ->
            stmt.setArray(1, array)
            stmt.executeQuery().use { rs ->
                buildList { while (rs.next()) add(AwaitId(rs.getLong(1))) }
            }
        }
    } finally {
        array.free()
    }
}
