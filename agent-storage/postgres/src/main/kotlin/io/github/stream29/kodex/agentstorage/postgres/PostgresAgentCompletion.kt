package io.github.stream29.kodex.agentstorage.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.DynamicEventId
import io.github.stream29.kodex.agentstorage.cleanmodels.encode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.DynamicEventAuthScope
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.DynamicEventBody
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.DynamicEventErrorCode
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.DynamicEventException
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.DynamicEventRecordPayload
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.emitDynamicEventInTx
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.ensurePendingDynamicEventInTx
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.insertWakeupOutboxInTx
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.registerOwnerInterestInTx
import io.github.stream29.kodex.agentturn.contract.TurnControl
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.update
import java.sql.Connection
import kotlin.time.Instant

public data class PostgresAgentCompletion(
    public val outcome: AgentCompletionOutcome,
    public val transitioned: Boolean,
    public val completionEpoch: Long = 0L,
    public val completionEventId: String = "",
)

public data class PostgresAgentReopenResult(
    public val transitioned: Boolean,
    public val completionEpoch: Long,
    public val completionEventId: String?,
)

/**
 * Registers the initial `Completed(childAgentId, completionEpoch)` Pending fact and direct-parent
 * Owner interest inside the child creation (or migration) transaction.
 */
public fun JdbcTransaction.registerSubagentCompletionInterestInTx(
    childAgentId: AgentId,
    parentAgentId: AgentId,
    completionEpoch: Long = 0L,
): String {
    val eventId = DynamicEventId.Completed(childAgentId, completionEpoch).encode()
    ensurePendingDynamicEventInTx(eventId)
    registerOwnerInterestInTx(eventId, ownerAgentId = parentAgentId, ownerEpoch = null)
    return eventId
}

/**
 * Marks a subagent completed (`Open -> Success/Failure`) in the current `completion_epoch` `E` and
 * emits `DynamicEventId.Completed(child, E)` to the unified ledger (which writes the direct-parent
 * Owner outbox using the parent's current `cache_nonce`). Rejects root Sessions.
 *
 * Lock order (§四.1): acquires Level 1 shared lock on `root_agent_id`, then Level 2 locks on
 * `(parent_agent_id, child_agent_id)` strictly in ascending `agent_id` order (`FOR NO KEY UPDATE`
 * on child, `FOR KEY SHARE` on parent). Safe to call when the caller already holds these locks in
 * ascending order (such as `PostgresStorage.commitIfAt` with `StableError`).
 */
public fun JdbcTransaction.markAgentCompletedInTransaction(
    agentId: AgentId,
    outcome: AgentCompletionOutcome,
    reason: String?,
    schema: String? = null,
): PostgresAgentCompletion? {
    val jdbc = connection.connection as Connection
    val effectiveSchema = schema ?: checkNotNull(jdbc.schema?.takeIf(String::isNotBlank)) {
        "Active JDBC schema is required for markAgentCompletedInTransaction."
    }

    val pre = jdbc.prepareStatement(
        "SELECT root_agent_id, parent_agent_id FROM agents WHERE agent_id = ?",
    ).use { stmt ->
        stmt.setInt(1, agentId.value)
        stmt.executeQuery().use { rs ->
            if (!rs.next()) return null
            val root = AgentId(rs.getInt(1))
            val parent = rs.getInt(2).let { id -> if (rs.wasNull()) null else AgentId(id) }
            root to parent
        }
    }
    val (preRoot, preParent) = pre
    requireNotNull(preParent) {
        "Root Session $agentId cannot be completed; use session archive instead."
    }

    // Level 1: Shared session-tree lock.
    acquireSessionTreeSharedLock(preRoot)

    // Level 2: Ascending (parent, child) locks so parent FK / cache_nonce reads never invert order.
    val locks = LinkedHashMap<AgentId, RowLockMode>()
    mergeRowLock(locks, preParent, RowLockMode.KeyShare)
    mergeRowLock(locks, agentId, RowLockMode.NoKeyUpdate)
    val locked = lockAgentsAscending(locks)
    val child = locked[agentId] ?: return null
    val parent = locked[preParent]
    if (child.rootAgentId != preRoot || child.parentAgentId != preParent) {
        throw LockOrderDriftException("Subagent $agentId hierarchy drifted during completion.")
    }

    val epoch = child.completionEpoch
    val eventId = DynamicEventId.Completed(agentId, epoch).encode()
    val existing = child.completionStatus
    if (existing != null) {
        return PostgresAgentCompletion(
            outcome = existing,
            transitioned = false,
            completionEpoch = epoch,
            completionEventId = eventId,
        )
    }

    jdbc.prepareStatement("UPDATE agents SET completion_status = ? WHERE agent_id = ?").use { stmt ->
        stmt.setString(1, outcome.wireName)
        stmt.setInt(2, agentId.value)
        check(stmt.executeUpdate() == 1)
    }

    val now = pgClockTimestamp()
    if (parent != null) {
        // Ensure the Pending event + direct parent Owner interest exist before emitting (idempotent).
        ensurePendingDynamicEventInTx(eventId)
        registerOwnerInterestInTx(eventId, ownerAgentId = parent.agentId, ownerEpoch = null)
        emitDynamicEventInTx(
            schema = effectiveSchema,
            eventId = eventId,
            payload = DynamicEventRecordPayload(
                ownerAgentId = parent.agentId,
                authScope = DynamicEventAuthScope(
                    rootAgentId = child.rootAgentId,
                    agentId = agentId,
                    parentAgentId = parent.agentId,
                ),
                body = DynamicEventBody.SubagentCompleted(
                    childAgentId = agentId,
                    parentAgentId = parent.agentId,
                    completionEpoch = epoch,
                    outcome = outcome,
                    reason = reason,
                ),
            ),
            now = now,
            allowInsertOnEmit = true,
            ownerTargetEpochOverride = parent.revertClock,
        )
    }

    return PostgresAgentCompletion(
        outcome = outcome,
        transitioned = true,
        completionEpoch = epoch,
        completionEventId = eventId,
    )
}

/**
 * Sole incrementer of `agents.completion_epoch`: conditionally clears `completion_status` and
 * increments `completion_epoch` by 1 iff the agent is a completed subagent (`parent_agent_id IS NOT NULL`
 * AND `completion_status IS NOT NULL`), then registers the new generation's `Completed(child, E+1)`
 * Pending event and direct-parent Owner interest in the same transaction.
 *
 * Precondition (§四.1): Caller MUST already hold Level 1 shared lock on the tree and Level 2
 * ascending locks on `(parent_agent_id, agent_id)` so inserting the parent FK in `event_interests`
 * never acquires a late lock on `parent_agent_id`.
 *
 * Throws [DynamicEventException] (`GENERATION_EXHAUSTED`) if `completion_epoch == Long.MAX_VALUE`.
 */
public fun Connection.reopenAgentWithEpochInTransaction(agentId: AgentId): PostgresAgentReopenResult {
    // Check overflow explicitly before the conditional update so exhaustion is reported cleanly.
    val state = prepareStatement(
        "SELECT parent_agent_id, completion_status, completion_epoch FROM agents WHERE agent_id = ?",
    ).use { stmt ->
        stmt.setInt(1, agentId.value)
        stmt.executeQuery().use { rs ->
            if (!rs.next()) return PostgresAgentReopenResult(false, 0L, null)
            val parent = rs.getInt(1).let { if (rs.wasNull()) null else AgentId(it) }
            val status = rs.getString(2)
            val epoch = rs.getLong(3)
            Triple(parent, status, epoch)
        }
    }
    val (parentId, status, currentEpoch) = state
    if (parentId == null || status == null) {
        return PostgresAgentReopenResult(
            transitioned = false,
            completionEpoch = currentEpoch,
            completionEventId = parentId?.let { DynamicEventId.Completed(agentId, currentEpoch).encode() },
        )
    }
    if (currentEpoch == Long.MAX_VALUE) {
        throw DynamicEventException(
            DynamicEventErrorCode.GenerationExhausted,
            "Subagent $agentId completion_epoch is exhausted.",
        )
    }

    val newEpoch = prepareStatement(
        """
        UPDATE agents
        SET completion_status = NULL, completion_epoch = completion_epoch + 1
        WHERE agent_id = ? AND parent_agent_id IS NOT NULL AND completion_status IS NOT NULL
          AND completion_epoch < ?
        RETURNING completion_epoch
        """.trimIndent(),
    ).use { stmt ->
        stmt.setInt(1, agentId.value)
        stmt.setLong(2, Long.MAX_VALUE)
        stmt.executeQuery().use { rs ->
            if (rs.next()) rs.getLong(1) else null
        }
    } ?: return PostgresAgentReopenResult(
        transitioned = false,
        completionEpoch = currentEpoch,
        completionEventId = DynamicEventId.Completed(agentId, currentEpoch).encode(),
    )

    val eventId = DynamicEventId.Completed(agentId, newEpoch).encode()
    prepareStatement("INSERT INTO dynamic_events (event_id) VALUES (?) ON CONFLICT (event_id) DO NOTHING").use { stmt ->
        stmt.setString(1, eventId)
        stmt.executeUpdate()
    }
    prepareStatement(
        """
        INSERT INTO event_interests (event_id, owner_agent_id, await_id, owner_epoch, position)
        VALUES (?, ?, NULL, NULL, NULL)
        ON CONFLICT (event_id, owner_agent_id, await_id) DO NOTHING
        """.trimIndent(),
    ).use { stmt ->
        stmt.setString(1, eventId)
        stmt.setInt(2, parentId.value)
        stmt.executeUpdate()
    }
    return PostgresAgentReopenResult(
        transitioned = true,
        completionEpoch = newEpoch,
        completionEventId = eventId,
    )
}

/**
 * Clears `completion_status`, increments `completion_epoch`, and registers the next generation's
 * parent completion interest inside the caller's JDBC transaction. Returns `true` iff the subagent
 * transitioned from completed to open. Root Sessions are never modified.
 */
public fun Connection.reopenAgentInTransaction(agentId: AgentId): Boolean =
    reopenAgentWithEpochInTransaction(agentId).transitioned

/**
 * Transaction-scoped variant that acquires Level 1 shared lock and Level 2 ascending `(parent, child)`
 * locks when invoked directly, then delegates to [Connection.reopenAgentWithEpochInTransaction].
 */
public fun JdbcTransaction.reopenAgentWithEpochInTransaction(agentId: AgentId): PostgresAgentReopenResult {
    val jdbc = connection.connection as Connection
    val pre = jdbc.prepareStatement("SELECT root_agent_id, parent_agent_id FROM agents WHERE agent_id = ?").use { stmt ->
        stmt.setInt(1, agentId.value)
        stmt.executeQuery().use { rs ->
            if (!rs.next()) return PostgresAgentReopenResult(false, 0L, null)
            val root = AgentId(rs.getInt(1))
            val parent = rs.getInt(2).let { if (rs.wasNull()) null else AgentId(it) }
            root to parent
        }
    }
    val (preRoot, preParent) = pre
    if (preParent == null) return PostgresAgentReopenResult(false, 0L, null)
    acquireSessionTreeSharedLock(preRoot)
    val locks = LinkedHashMap<AgentId, RowLockMode>()
    mergeRowLock(locks, preParent, RowLockMode.KeyShare)
    mergeRowLock(locks, agentId, RowLockMode.NoKeyUpdate)
    val locked = lockAgentsAscending(locks)
    val child = locked[agentId] ?: return PostgresAgentReopenResult(false, 0L, null)
    if (child.rootAgentId != preRoot || child.parentAgentId != preParent) {
        throw LockOrderDriftException("Subagent $agentId hierarchy drifted during reopen.")
    }
    return jdbc.reopenAgentWithEpochInTransaction(agentId)
}

/**
 * Clears `completion_status` on a completed subagent inside the caller's transaction.
 * Returns `true` iff the subagent transitioned to open.
 */
public fun JdbcTransaction.reopenAgentInTransaction(agentId: AgentId): Boolean =
    reopenAgentWithEpochInTransaction(agentId).transitioned

/**
 * Advances a root session's catalog `updated_at` timestamp after an index-only commit
 * (such as `event_subagent_created`) without recomputing frontier projections or clearing
 * `agents.last_error_turn_clock`.
 */
public fun JdbcTransaction.touchSessionCatalogTimestamp(rootAgentId: AgentId, timestamp: Instant) {
    val updated = SessionsTable.update({ SessionsTable.rootAgentId eq rootAgentId.value }) {
        it[SessionsTable.updatedAt] = timestamp
    }
    check(updated == 1) { "Missing session catalog row for root agent $rootAgentId." }
}

public fun JdbcTransaction.enqueueAgentTurnWakeup(
    agent: AgentId,
    command: TurnControl,
    eventId: String? = null,
) {
    val jdbc = connection.connection as Connection
    val schema = checkNotNull(jdbc.schema?.takeIf(String::isNotBlank)) {
        "Active JDBC schema is required for enqueueAgentTurnWakeup."
    }
    insertWakeupOutboxInTx(schema = schema, agentId = agent, command = command, eventId = eventId)
}
