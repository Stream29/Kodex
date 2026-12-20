package io.github.stream29.kodex.agentstorage.postgres

import io.github.stream29.kodex.eventbus.contract.*
import io.github.stream29.kodex.eventbus.postgres.*
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.atSafePoint
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.contract.executionPositionInGroup
import io.github.stream29.kodex.agentturn.contract.TurnControl
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.sql.Connection
import java.time.OffsetDateTime
import kotlin.time.Instant
import kotlin.time.toKotlinInstant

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

internal fun AgentCommit.isTransparentSwitchCheckpoint(): Boolean =
    this is CompactionPoint.Repaired || this is CompactionPoint.Pruned || this is CompactionPoint.Handoff

internal fun AgentCommit.isExecutionResult(): Boolean =
    !isTransparentSwitchCheckpoint() && commitType.isExecutionResult()

internal fun JdbcTransaction.publishBatchCompletionInTx(
    schema: String,
    source: LockedAgentMetadata,
    index: Long,
    commits: List<AgentCommit>,
) {
    val selected = commits
        .filterNot { it.isTransparentSwitchCheckpoint() }
        .executionPositionInGroup { it.commitType }
        ?: return
    if (!selected.commitType.isExecutionResult()) return
    val jdbc = connection.connection as Connection
    val result = jdbc.readAgentStateRow(source.agentId, index) {
        if (getLong("state_index") != index || getString("state_type") != selected.commitType.wireName) {
            return@readAgentStateRow null
        }
        val completed = agentState() as? AgentState.Completed ?: return@readAgentStateRow null
        EffectiveCompletion(completed, getLong("state_id"), getObject("state_at", OffsetDateTime::class.java).toInstant().toKotlinInstant())
    } ?: return
    PostgresEventLedger(this, schema).emit(
        DynamicEventId.Completed(source.agentId).encode(),
        completionPayload(source, result.eventId, result.outcome, result.reason, source.parentAgentId),
        pgClockTimestamp(),
    )
}

internal fun CommitType.isExecutionResult(): Boolean =
    atSafePoint() == CommitType.CompletedSuccess || this == CommitType.CompletedFailure

public fun JdbcTransaction.enqueueAgentTurnWakeup(
    agent: AgentId,
    command: TurnControl,
) {
    val jdbc = connection.connection as Connection
    val schema = checkNotNull(jdbc.schema?.takeIf(String::isNotBlank)) {
        "Active JDBC schema is required for enqueueAgentTurnWakeup."
    }
    PostgresEventLedger(this, schema).enqueueDirectWakeup(agent, command)
}
