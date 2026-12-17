package io.github.stream29.kodex.agentstorage.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.DynamicEventId
import io.github.stream29.kodex.agentstorage.cleanmodels.encode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAgentCompleted
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAgentReopened
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableError
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.encodePayloadJson
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.DynamicEventAuthScope
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.DynamicEventBody
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.DynamicEventRecordPayload
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.emitDynamicEventInTx
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.ensurePendingDynamicEventInTx
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.insertWakeupOutboxInTx
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.lockDynamicEventsAscending
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.registerOwnerInterestInTx
import io.github.stream29.kodex.agentturn.contract.TurnControl
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.update
import java.sql.Connection
import java.time.OffsetDateTime
import kotlin.time.Instant
import kotlin.time.toKotlinInstant

public data class PostgresAgentCompletion(
    public val outcome: AgentCompletionOutcome,
    public val transitioned: Boolean,
    public val completionEventId: String,
)

public data class PostgresAgentReopenResult(
    public val transitioned: Boolean,
    public val completionEventId: String?,
)

public data class EffectiveCompletion(
    public val outcome: AgentCompletionOutcome,
    public val reason: String?,
    public val createdAt: Instant,
)

/** SQL consumers share the same history projection; a reopened or active frontier has no result. */
public fun completionOutcomeSql(agentIdSql: String, throughIndexSql: String = "2147483647"): String = """
    CASE agent_history_frontier($agentIdSql, $throughIndexSql)
        WHEN 'assistant_final' THEN 'success'
        WHEN 'error' THEN 'failure'
        ELSE NULL
    END
""".trimIndent()

public fun Connection.readEffectiveCompletion(agentId: AgentId): EffectiveCompletion? = prepareStatement(
    """
    SELECT projection.outcome, result.reason, result.created_at
    FROM (SELECT ${completionOutcomeSql("?")} AS outcome) projection
    JOIN LATERAL (
        SELECT CASE c.type
                   WHEN 'agent_completed' THEN c.payload_json::jsonb->>'reason'
                   WHEN 'error' THEN c.payload_json::jsonb->>'message'
                   WHEN 'turn_aborted' THEN coalesce(c.payload_json::jsonb->>'message', c.payload_json::jsonb->>'raw_stop_reason')
               END AS reason, c.created_at
        FROM agent_commits c
        WHERE c.agent_id = ?
          AND c.type IN ('agent_completed', 'error', 'turn_aborted', 'assistant_message_final',
                         'compaction_replay', 'summary_compaction')
        ORDER BY c.commit_index DESC, c.ordinal DESC LIMIT 1
    ) result ON projection.outcome IS NOT NULL
    """.trimIndent(),
).use { stmt ->
    stmt.setInt(1, agentId.value)
    stmt.setInt(2, agentId.value)
    stmt.executeQuery().use { rows ->
        if (!rows.next()) null else EffectiveCompletion(
            AgentCompletionOutcome.fromWireName(rows.getString(1)),
            rows.getString(2),
            rows.getObject(3, OffsetDateTime::class.java).toInstant().toKotlinInstant(),
        )
    }
}

private fun Connection.appendCompletionMarker(agentId: AgentId, record: AgentCommit): Long = prepareStatement(
    """
    INSERT INTO agent_commits (agent_id, commit_index, ordinal, type, created_at, payload_json)
    SELECT ?, COALESCE(max(commit_index), -1) + 1, 0, ?, statement_timestamp(), ?
    FROM agent_commits WHERE agent_id = ?
    RETURNING id
    """.trimIndent(),
).use { stmt ->
    stmt.setInt(1, agentId.value)
    stmt.setString(2, record.commitType.wireName)
    stmt.setString(3, record.encodePayloadJson())
    stmt.setInt(4, agentId.value)
    stmt.executeQuery().use { rows -> check(rows.next()); rows.getLong(1) }
}

/** The caller owns the source Agent row; observers register under the same lock. */
internal fun JdbcTransaction.publishCompletionInTx(
    schema: String,
    source: LockedAgentMetadata,
    commitId: Long,
    outcome: AgentCompletionOutcome,
    reason: String?,
    now: Instant,
) {
    val jdbc = connection.connection as Connection
    val eventId = "completion-commit:$commitId"
    val publicId = DynamicEventId.Completed(source.agentId).encode()
    ensurePendingDynamicEventInTx(eventId)
    val event = lockDynamicEventsAscending(listOf(eventId, publicId))[eventId]
    if (event?.isOccurred == true) return
    val parent = source.parentAgentId
    if (parent != null) registerOwnerInterestInTx(eventId, ownerAgentId = parent, ownerEpoch = null)
    // Detach this cohort from the stable address before publishing. Future registrations
    // remain on the stable address and cannot be matched by delivery of this occurrence.
    jdbc.prepareStatement(
        "UPDATE event_interests SET event_id = ? WHERE event_id = ? AND await_id IS NOT NULL",
    ).use { stmt ->
        stmt.setString(1, eventId)
        stmt.setString(2, publicId)
        stmt.executeUpdate()
    }
    emitDynamicEventInTx(
        schema = schema,
        eventId = eventId,
        payload = DynamicEventRecordPayload(
            ownerAgentId = parent,
            authScope = DynamicEventAuthScope(source.rootAgentId, source.agentId, parent),
            body = DynamicEventBody.SubagentCompleted(source.agentId, parent, outcome, reason, sourceEventId = eventId),
        ),
        now = now,
        allowInsertOnEmit = false,
    )
}

internal fun JdbcTransaction.publishBatchCompletionInTx(
    schema: String,
    source: LockedAgentMetadata,
    index: Int,
    commits: List<AgentCommit>,
    timestamp: Instant,
) {
    val ordinal = commits.indexOfLast { it.commitType.isExecutionResult() }
    if (ordinal < 0) return
    val record = commits[ordinal]
    val jdbc = connection.connection as Connection
    val result = jdbc.readEffectiveCompletion(source.agentId) ?: return
    val commitId = jdbc.prepareStatement(
        "SELECT id FROM agent_commits WHERE agent_id = ? AND commit_index = ? AND ordinal = ?",
    ).use { stmt ->
        stmt.setInt(1, source.agentId.value)
        stmt.setInt(2, index)
        stmt.setInt(3, ordinal)
        stmt.executeQuery().use { rows -> check(rows.next()); rows.getLong(1) }
    }
    publishCompletionInTx(schema, source, commitId, result.outcome, (record as? StableError)?.message ?: result.reason, timestamp)
}

internal fun AgentCommitType.isExecutionResult(): Boolean =
    this == AgentCommitType.AssistantMessageFinal || this == AgentCommitType.Error ||
        this == AgentCommitType.TurnAborted

private fun JdbcTransaction.lockCompletionSource(agentId: AgentId): LockedAgentMetadata? {
    val jdbc = connection.connection as Connection
    val (root, parent) = jdbc.prepareStatement(
        "SELECT ${rootAgentIdSql("agent_id")}, parent_agent_id FROM agents WHERE agent_id = ?",
    ).use { stmt ->
        stmt.setInt(1, agentId.value)
        stmt.executeQuery().use { rows ->
            if (!rows.next()) return null
            AgentId(rows.getInt(1)) to rows.getInt(2).let { if (rows.wasNull()) null else AgentId(it) }
        }
    }
    acquireSessionTreeSharedLock(root)
    val locks = linkedMapOf(agentId to RowLockMode.NoKeyUpdate)
    if (parent != null) mergeRowLock(locks, parent, RowLockMode.KeyShare)
    val source = lockAgentsAscending(locks)[agentId] ?: return null
    if (source.rootAgentId != root || source.parentAgentId != parent) {
        throw LockOrderDriftException("Agent $agentId hierarchy drifted during completion.")
    }
    return source
}

public fun JdbcTransaction.markAgentCompletedInTransaction(
    agentId: AgentId,
    outcome: AgentCompletionOutcome,
    reason: String?,
    schema: String,
): PostgresAgentCompletion? {
    val source = lockCompletionSource(agentId) ?: return null
    require(!source.isRoot) { "Root Session $agentId cannot be explicitly completed; use session archive instead." }
    val jdbc = connection.connection as Connection
    val eventId = DynamicEventId.Completed(agentId).encode()
    jdbc.readEffectiveCompletion(agentId)?.let {
        return PostgresAgentCompletion(it.outcome, false, eventId)
    }
    val id = jdbc.appendCompletionMarker(agentId, StableAgentCompleted(outcome, reason))
    publishCompletionInTx(schema, source, id, outcome, reason, pgClockTimestamp())
    return PostgresAgentCompletion(outcome, true, eventId)
}

/** Requires the source Agent row lock; does not create a new subscription. */
public fun Connection.reopenAgentWithResultInTransaction(agentId: AgentId): PostgresAgentReopenResult {
    val eventId = DynamicEventId.Completed(agentId).encode()
    if (readEffectiveCompletion(agentId) == null) return PostgresAgentReopenResult(false, eventId)
    appendCompletionMarker(agentId, StableAgentReopened())
    return PostgresAgentReopenResult(true, eventId)
}

public fun JdbcTransaction.reopenAgentWithResultInTransaction(agentId: AgentId): PostgresAgentReopenResult {
    val source = lockCompletionSource(agentId)
    if (source == null || source.isRoot) return PostgresAgentReopenResult(false, null)
    return (connection.connection as Connection).reopenAgentWithResultInTransaction(agentId)
}

public fun JdbcTransaction.reopenAgentInTransaction(agentId: AgentId): Boolean =
    reopenAgentWithResultInTransaction(agentId).transitioned

/** Advances the root catalog's updated timestamp after an index-only commit. */
public fun JdbcTransaction.touchSessionCatalogTimestamp(rootAgentId: AgentId, timestamp: Instant) {
    val updated = AgentsTable.update({ AgentsTable.agentId eq rootAgentId.value }) {
        it[AgentsTable.updatedAt] = timestamp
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
