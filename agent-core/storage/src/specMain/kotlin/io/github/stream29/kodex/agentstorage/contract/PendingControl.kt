package io.github.stream29.kodex.agentstorage.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAgentCompleted
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableResume
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwaitRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord

/** Scope and continuation of an explicit clear command, attached to each eligible settlement. */
public data class PendingClearDecision(
    public val commandId: String,
    public val includeAwaits: Boolean,
    public val resume: Boolean?,
) {
    public val sourceEventId: String get() = "control:$commandId"

    public fun matches(record: PendingRecord): Boolean = includeAwaits || record !is PendingAwaitRecord

    /** Called against the actual remainder under the storage write lock. */
    public fun finish(remaining: List<PendingRecord>): PendingClearFinish? {
        if (remaining.any(::matches)) return null
        val position = if (remaining.isEmpty()) {
            when (resume) {
                true -> StableResume(null, commandId)
                false -> StableAgentCompleted(AgentCompletionOutcome.Success)
                null -> null // Old queue payloads settle without an explicit execution decision.
            }
        } else null // Mark the clear command applied but do not displace a retained await.
        return PendingClearFinish(position, sourceEventId)
    }
}

/** The position, if any, and the control identity must be persisted in the settlement batch. */
public data class PendingClearFinish(
    public val position: AgentCommit?,
    public val sourceEventId: String,
)

/** Choose an execution position before truncating anything. */
public fun revertExecutionDecision(
    resume: Boolean?,
    commandId: String?,
    retainedState: AgentCommitType?,
    retainedParkedCompaction: Boolean,
    retainedSettings: Boolean,
    hasReplayableHistory: Boolean,
    hasPending: Boolean,
): AgentCommit? = when (resume) {
    true -> {
        if (!retainedSettings || !hasReplayableHistory) throw RevertContinuationUnavailableException()
        StableResume(null, commandId)
    }
    false -> if ((retainedState != null || hasPending) &&
        (retainedState == null || retainedState !in AgentCommitType.ExecutionResultTypes) &&
        (!retainedParkedCompaction || hasPending)
    ) {
        StableAgentCompleted(AgentCompletionOutcome.Success)
    } else null
    null -> null
}

/** The retained prefix has no initialized, replayable context. No part of the revert was committed. */
public class RevertContinuationUnavailableException :
    IllegalArgumentException("Cannot resume after reverting to a position without replayable context.")

/** Lifecycle markers alone cannot supply a replay context. */
public val RevertReplayTypes: Set<AgentCommitType> =
    AgentCommitType.StateHistoryTypes + AgentCommitType.CompactionCheckpointTypes -
        setOf(AgentCommitType.Resume, AgentCommitType.AgentReopened, AgentCommitType.AgentCompleted, AgentCommitType.Error)
