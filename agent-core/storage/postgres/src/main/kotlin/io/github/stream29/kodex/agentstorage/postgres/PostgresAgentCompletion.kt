package io.github.stream29.kodex.agentstorage.postgres

import io.github.stream29.kodex.eventbus.contract.*
import io.github.stream29.kodex.eventbus.postgres.*
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.projectAgentState
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.contract.executionPositionInGroup
import io.github.stream29.kodex.agentstorage.contract.isEffectiveExecutionCompletion
import io.github.stream29.kodex.agentstorage.contract.isExecutionCompletion
import io.github.stream29.kodex.agentturn.contract.TurnControl
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.select
import java.sql.Connection

internal data class EffectiveCompletion(
    val state: AgentState.Completed,
    val commitId: Long,
) {
    val outcome: AgentCompletionOutcome get() = when (state) {
        AgentState.Completed.Success -> AgentCompletionOutcome.Success
        is AgentState.Completed.Failure -> AgentCompletionOutcome.Failure
    }
    val reason: String? get() = (state as? AgentState.Completed.Failure)?.reason
    val eventId: String get() = "completion-commit:$commitId"
}

private fun completionPayload(
    source: LockedAgentMetadata,
    eventId: String,
    outcome: AgentCompletionOutcome,
    reason: String?,
    owner: AgentId?,
) = DynamicEventRecordPayload(
    ownerAgentId = owner,
    body = DynamicEventBody.SubagentCompleted(source.agentId, source.parentAgentId, outcome, reason, sourceEventId = eventId),
)

internal fun AgentCommit.isTransparentSwitchCheckpoint(): Boolean =
    this is CompactionPoint.Repaired || this is CompactionPoint.Pruned || this is CompactionPoint.Handoff

internal fun AgentCommit.isExecutionResult(): Boolean = isExecutionCompletion()

internal fun List<AgentCommit>.selectEffectiveCompletion(): IndexedValue<AgentCommit>? =
    withIndex()
        .filterNot { it.value.isTransparentSwitchCheckpoint() }
        .executionPositionInGroup { it.value.commitType }
        ?.takeIf { it.value.isExecutionResult() }

internal data class PreparedCompletionEmission(
    val eventId: String,
    val payload: DynamicEventRecordPayload,
)

internal fun JdbcTransaction.resolveBatchCompletionInTx(
    source: LockedAgentMetadata,
    index: Long,
    selected: IndexedValue<AgentCommit>,
): PreparedCompletionEmission {
    val type = selected.value.commitType
    val row = AgentCommitsTable
        .select(AgentCommitsTable.id)
        .where {
            (AgentCommitsTable.agentId eq source.agentId.value) and
                (AgentCommitsTable.commitIndex eq index) and
                (AgentCommitsTable.partIndex eq selected.index) and
                (AgentCommitsTable.commitType eq type.wireName)
        }
        .singleOrNull()
        ?: error("Missing committed ${type.wireName} row for agent ${source.agentId} at ($index, ${selected.index}).")
    val commitId = row[AgentCommitsTable.id]
    val completed = projectAgentState(type, emptyList()) { selected.value } as? AgentState.Completed
        ?: error("Selected ${type.wireName} commit at ($index, ${selected.index}) did not project to a completed state.")
    val result = EffectiveCompletion(completed, commitId)
    return PreparedCompletionEmission(
        eventId = DynamicEventId.Completed(source.agentId).encode(),
        payload = completionPayload(source, result.eventId, result.outcome, result.reason, source.parentAgentId),
    )
}

internal fun CommitType.isExecutionResult(): Boolean = isEffectiveExecutionCompletion()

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
