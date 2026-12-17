package io.github.stream29.kodex.agentstate.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAgentCompleted
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContextCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableError
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSummaryCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTurnAborted
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.TurnAbortReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwaitRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.executionPositionInGroup
import io.github.stream29.kodex.agentstorage.contract.getEffectivePendingCommitAt

/** Exactly one durable phase at a history position; runtime phases belong to TurnState. */
public sealed interface AgentState {
    public data object Empty : AgentState
    public data object UserMessage : AgentState
    public data object AssistantCommentary : AgentState
    public sealed interface Completed : AgentState {
        public data object Success : Completed
        public data class Failure(public val reason: String?, public val cancelled: Boolean) : Completed
    }

    /** A mixed pending batch stays in this phase until the last ordinary record is settled. */
    public data class ToolPending(public val events: List<PendingRecord>) : AgentState {
        init {
            require(events.any { it !is PendingAwaitRecord })
        }
    }

    public data class AwaitPending(public val events: List<PendingAwaitRecord>) : AgentState {
        init {
            require(events.isNotEmpty())
        }
    }

    public data object ToolCompleted : AgentState
    public data object Resuming : AgentState
}

public val AgentState.canRequestLlm: Boolean
    get() = this == AgentState.UserMessage || this == AgentState.AssistantCommentary ||
        this == AgentState.ToolCompleted || this == AgentState.Resuming

public val AgentState.canPark: Boolean
    get() = this is AgentState.Completed || this is AgentState.AwaitPending

public val AgentState.canCompact: Boolean
    get() = this != AgentState.Empty && this !is AgentState.ToolPending && this !is AgentState.AwaitPending

/** Whether `Resume` is eligible from the history immediately before a failed execution. */
public val AgentState.canResumeFromErrorPredecessor: Boolean
    get() = this !is AgentState.Completed.Failure && canRequestLlm

/** Whether `Compact` can replay the history immediately before a failed execution. */
public val AgentState.canCompactFromErrorPredecessor: Boolean
    get() = this !is AgentState.Completed.Failure && canCompact

public val AgentState.canResume: Boolean
    get() = canRequestLlm || this is AgentState.ToolPending || this == AgentState.Completed.Success

/** Reads the selected state-bearing record at or before a fixed history boundary. */
public suspend fun KodexAgentStorage.getLatestStateCommitAt(revertClock: RevertClock, commitIndex: Int): IndexedAgentCommit? =
    getLastCommitsIn(0..commitIndex, AgentCommitType.StateHistoryTypes, limit = 1, expectedRevertClock = revertClock)
        .executionPositionInGroup { it.commit.commitType }

public suspend fun KodexAgentStorage.isLatestStateTurnAborted(revertClock: RevertClock, commitIndex: Int): Boolean =
    getLatestStateCommitAt(revertClock, commitIndex)?.commit?.commitType == AgentCommitType.TurnAborted

/**
 * Projects the latest state-bearing group and effective pending snapshot at or before [commitIndex].
 * `-1` is the empty position. A destructive rewind invalidates the read via [revertClock]; later
 * appends are bounded out.
 */
public suspend fun KodexAgentStorage.getStateAt(revertClock: RevertClock, commitIndex: Int): AgentState =
    getStateAndPendingAt(revertClock, commitIndex).state

/** The chosen durable position and the independently effective pending snapshot. */
public class AgentStateAndPending(
    public val state: AgentState,
    public val pending: List<PendingRecord>,
    public val stateCommit: IndexedAgentCommit?,
)

public suspend fun KodexAgentStorage.getStateAndPendingAt(revertClock: RevertClock, commitIndex: Int): AgentStateAndPending {
    require(commitIndex >= -1) { "Invalid history position: $commitIndex." }
    val pending = (getEffectivePendingCommitAt(commitIndex, revertClock)?.commit as? UnstableSnapshot)?.events.orEmpty()
    val selected = getLatestStateCommitAt(revertClock, commitIndex)
    val state = projectAgentState(selected?.commit?.commitType, pending) { checkNotNull(selected).commit }
    return AgentStateAndPending(state, pending, selected)
}

/** Batch readers need no assistant text, media or tool output to identify those phases. */
public fun projectAgentState(
    stateType: AgentCommitType?,
    pending: List<PendingRecord>,
    statePayload: () -> AgentCommit,
): AgentState = when {
    pending.isEmpty() -> stateFromCommit(stateType, statePayload)
    pending.any { it !is PendingAwaitRecord } -> AgentState.ToolPending(pending)
    else -> AgentState.AwaitPending(pending.filterIsInstance<PendingAwaitRecord>())
}

private fun stateFromCommit(type: AgentCommitType?, payload: () -> AgentCommit): AgentState = when (type) {
    null -> AgentState.Empty
    AgentCommitType.AgentCompleted -> (payload() as StableAgentCompleted).let {
        when (it.outcome) {
            AgentCompletionOutcome.Success -> AgentState.Completed.Success
            AgentCompletionOutcome.Failure -> AgentState.Completed.Failure(it.reason, false)
        }
    }
    AgentCommitType.Error -> (payload() as StableError).let {
        AgentState.Completed.Failure(it.message, it.wasCancelled)
    }
    AgentCommitType.TurnAborted -> (payload() as StableTurnAborted).let {
        AgentState.Completed.Failure(it.message ?: it.rawStopReason, it.reason == TurnAbortReason.Cancelled)
    }
    AgentCommitType.CompactionReplay -> if ((payload() as StableContextCompaction).resume) AgentState.Resuming else AgentState.Completed.Success
    AgentCommitType.SummaryCompaction -> if ((payload() as StableSummaryCompaction).resume) AgentState.Resuming else AgentState.Completed.Success
    AgentCommitType.AssistantMessageFinal -> AgentState.Completed.Success
    AgentCommitType.AssistantMessageCommentary, AgentCommitType.DeveloperMessage, AgentCommitType.Reasoning ->
        AgentState.AssistantCommentary
    AgentCommitType.AgentReopened, AgentCommitType.Resume -> AgentState.Resuming
    in AgentCommitType.InboundSteerTypes -> AgentState.UserMessage
    else -> AgentState.ToolCompleted
}

/**
 * Projects the latest non-failed execution position at or before [commitIndex].
 * A failed group is skipped as a whole: its tool failure results are not a previous position.
 * Pending is deliberately not projected here; the caller is recovering after it was sealed.
 */
public suspend fun KodexAgentStorage.errorPredecessorAt(revertClock: RevertClock, commitIndex: Int): AgentState {
    require(commitIndex >= -1) { "Invalid history position: $commitIndex." }
    var through = commitIndex
    while (true) {
        val selected = getLatestStateCommitAt(revertClock, through) ?: return AgentState.Empty
        val state = stateFromCommit(selected.commit.commitType) { selected.commit }
        if (state !is AgentState.Completed.Failure) return state
        through = selected.index - 1
    }
}
