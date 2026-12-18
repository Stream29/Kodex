package io.github.stream29.kodex.agentstorage.postgres

import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.DynamicEventId
import io.github.stream29.kodex.agentstorage.cleanmodels.encode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAgentCompleted
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableResume
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.encodePayloadJson
import io.github.stream29.kodex.agentstorage.contract.executionPositionInGroup
import io.github.stream29.kodex.agentstorage.contract.validateCommitBatch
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

internal data class EffectiveCompletion(
    val state: AgentState.Completed,
    val commitId: Long,
    public val createdAt: Instant,
) {
    val outcome: AgentCompletionOutcome get() = when (state) {
        AgentState.Completed.Success -> AgentCompletionOutcome.Success
        is AgentState.Completed.Failure -> AgentCompletionOutcome.Failure
    }
    val reason: String? get() = (state as? AgentState.Completed.Failure)?.reason
    val eventId: String get() = "completion-commit:$commitId"

    fun waitPayload(source: LockedAgentMetadata): DynamicEventRecordPayload =
        completionPayload(source, eventId, outcome, reason, owner = null)
}

internal fun Connection.readEffectiveCompletion(agentId: AgentId): EffectiveCompletion? =
    readAgentStateRow(agentId) {
        val completed = agentState() as? AgentState.Completed ?: return@readAgentStateRow null
        EffectiveCompletion(
            completed,
            getLong("state_id"),
            getObject("state_at", OffsetDateTime::class.java).toInstant().toKotlinInstant(),
        )
    }

private fun Connection.appendExecutionDecision(agentId: AgentId, record: AgentCommit): Long = prepareStatement(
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

private fun completionPayload(
    source: LockedAgentMetadata,
    eventId: String,
    outcome: AgentCompletionOutcome,
    reason: String?,
    owner: AgentId?,
) = DynamicEventRecordPayload(
    ownerAgentId = owner,
    authScope = DynamicEventAuthScope(source.rootAgentId, source.agentId, source.parentAgentId),
    body = DynamicEventBody.SubagentCompleted(source.agentId, source.parentAgentId, outcome, reason, sourceEventId = eventId),
)

private fun Connection.rebindCompletionWaiters(publicId: String, eventId: String) {
    prepareStatement(
        "UPDATE event_interests SET event_id = ? WHERE event_id = ? AND await_id IS NOT NULL",
    ).use { stmt ->
        stmt.setString(1, eventId)
        stmt.setString(2, publicId)
        stmt.executeUpdate()
    }
}

/** First stop only, under the source Agent and stable-address locks. A GC'd result has no new Owner. */
internal fun JdbcTransaction.settleCompletionWaitersInTx(
    schema: String,
    source: LockedAgentMetadata,
    publicId: String,
) {
    val jdbc = connection.connection as Connection
    val current = jdbc.readEffectiveCompletion(source.agentId) ?: return
    // Pin a retained fact against GC before deciding whether to recreate it.
    if (lockDynamicEventsAscending(listOf(current.eventId))[current.eventId]?.isOccurred != true) {
        emitDynamicEventInTx(schema, current.eventId, current.waitPayload(source), current.createdAt)
    }
    jdbc.rebindCompletionWaiters(publicId, current.eventId)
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
    lockDynamicEventsAscending(listOf(publicId))
    ensurePendingDynamicEventInTx(eventId)
    val event = lockDynamicEventsAscending(listOf(eventId))[eventId]
    if (event?.isOccurred == true) return
    val parent = source.parentAgentId
    if (parent != null) registerOwnerInterestInTx(eventId, ownerAgentId = parent, ownerEpoch = null)
    // Detach this cohort from the stable address before publishing. Future registrations
    // remain on the stable address and cannot be matched by delivery of this occurrence.
    jdbc.rebindCompletionWaiters(publicId, eventId)
    emitDynamicEventInTx(
        schema = schema,
        eventId = eventId,
        payload = completionPayload(source, eventId, outcome, reason, owner = parent),
        now = now,
        allowInsertOnEmit = false,
    )
}

internal fun JdbcTransaction.publishBatchCompletionInTx(
    schema: String,
    source: LockedAgentMetadata,
    index: Int,
    commits: List<AgentCommit>,
) {
    val selected = commits.executionPositionInGroup { it.commitType } ?: return
    if (!selected.commitType.isExecutionResult()) return
    val jdbc = connection.connection as Connection
    val result = jdbc.readAgentStateRow(source.agentId, index) {
        if (getInt("state_index") != index || getString("state_type") != selected.commitType.wireName) {
            return@readAgentStateRow null
        }
        val completed = agentState() as? AgentState.Completed ?: return@readAgentStateRow null
        EffectiveCompletion(completed, getLong("state_id"), getObject("state_at", OffsetDateTime::class.java).toInstant().toKotlinInstant())
    } ?: return
    publishCompletionInTx(schema, source, result.commitId, result.outcome, result.reason, result.createdAt)
}

internal fun AgentCommitType.isExecutionResult(): Boolean =
    this in AgentCommitType.ExecutionResultTypes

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
    val marker = StableAgentCompleted(outcome, reason)
    validateCommitBatch(listOf(marker)) { jdbc.readAgentStateRow(agentId) { effectivePending() }.orEmpty() }
    val id = jdbc.appendExecutionDecision(agentId, marker)
    publishCompletionInTx(schema, source, id, outcome, reason, pgClockTimestamp())
    return PostgresAgentCompletion(outcome, true, eventId)
}

/** The caller has locked a child row. An accepted input supersedes its previous result. */
public fun Connection.resumeCompletedChild(agentId: AgentId): Boolean {
    if (readAgentState(agentId) !is AgentState.Completed) return false
    appendExecutionDecision(agentId, StableResume())
    return true
}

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
