package io.github.stream29.kodex.agentstate.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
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

public suspend fun KodexAgentStorage.isLatestStateTurnAborted(revertClock: RevertClock, commitIndex: Int): Boolean =
    getLastCommitsIn(0..commitIndex, AgentCommitType.StateHistoryTypes, limit = 1, expectedRevertClock = revertClock)
        .lastOrNull()?.commit?.commitType == AgentCommitType.TurnAborted

/**
 * Projects only the latest P snapshot and phase-bearing H_state record at or before [commitIndex].
 * `-1` is the empty position. A destructive rewind invalidates the read via [revertClock]; later
 * appends are bounded out. The projection neither opens a runtime nor mutates either track.
 */
public suspend fun KodexAgentStorage.getStateAt(revertClock: RevertClock, commitIndex: Int): AgentState =
    getStateAndPendingAt(revertClock, commitIndex).state

/** The P track survives independently of which state wins the execution frontier. */
public class AgentStateAndPending(
    public val state: AgentState,
    public val pending: List<PendingRecord>,
)

public suspend fun KodexAgentStorage.getStateAndPendingAt(revertClock: RevertClock, commitIndex: Int): AgentStateAndPending {
    require(commitIndex >= -1) { "Invalid history position: $commitIndex." }
    val range = 0..commitIndex
    val pendingCommit = getLastCommitsIn(
        range, AgentCommitType.UnstableTypes, limit = 1, expectedRevertClock = revertClock,
    ).lastOrNull()
    val pending = (pendingCommit?.commit as? UnstableSnapshot)?.events.orEmpty()
    val latestState = getLastCommitsIn(
        range, AgentCommitType.StateHistoryTypes, limit = 1, expectedRevertClock = revertClock,
    ).lastOrNull()
    val state = if (pending.isNotEmpty() &&
        (latestState == null || latestState.commit.commitType !in PendingSealingTypes ||
            checkNotNull(pendingCommit).index > latestState.index)
    ) {
        if (pending.any { it !is PendingAwaitRecord }) AgentState.ToolPending(pending)
        else AgentState.AwaitPending(pending.filterIsInstance<PendingAwaitRecord>())
    } else {
        stateFromCommit(latestState?.commit)
    }
    return AgentStateAndPending(state, pending)
}

private val PendingSealingTypes = setOf(
    AgentCommitType.Error, AgentCommitType.TurnAborted, AgentCommitType.AgentCompleted,
)

private fun stateFromCommit(commit: AgentCommit?): AgentState = when (commit) {
    null -> AgentState.Empty
    is StableAgentCompleted -> when (commit.outcome) {
        AgentCompletionOutcome.Success -> AgentState.Completed.Success
        AgentCompletionOutcome.Failure -> AgentState.Completed.Failure(commit.reason, false)
    }
    is StableError -> AgentState.Completed.Failure(commit.message, commit.stopCommandId != null)
    is StableTurnAborted -> AgentState.Completed.Failure(commit.message ?: commit.rawStopReason, commit.reason == TurnAbortReason.Cancelled)
    is StableContextCompaction -> if (commit.resume) AgentState.Resuming else AgentState.Completed.Success
    is StableSummaryCompaction -> if (commit.resume) AgentState.Resuming else AgentState.Completed.Success
    else -> when (commit.commitType) {
        AgentCommitType.AssistantMessageFinal -> AgentState.Completed.Success
        AgentCommitType.AssistantMessageCommentary, AgentCommitType.DeveloperMessage, AgentCommitType.Reasoning ->
            AgentState.AssistantCommentary
        AgentCommitType.AgentReopened -> AgentState.Resuming
        in AgentCommitType.InboundSteerTypes -> AgentState.UserMessage
        else -> AgentState.ToolCompleted
    }
}

/**
 * Projects the latest non-[AgentCommitType.Error] phase-bearing history state at or before
 * [commitIndex] in O(1), bounded by [commitIndex] and validated against [revertClock] without
 * inspecting the live head. Used to derive `Resume` / `Compact` capabilities for
 * [AgentState.Completed.Failure] at the requested history position.
 */
public suspend fun KodexAgentStorage.errorPredecessorAt(revertClock: RevertClock, commitIndex: Int): AgentState {
    require(commitIndex >= -1) { "Invalid history position: $commitIndex." }
    val latestNonError = getLastCommitsIn(
        0..commitIndex,
        AgentCommitType.StateHistoryTypes - setOf(AgentCommitType.Error, AgentCommitType.TurnAborted),
        limit = 2,
        expectedRevertClock = revertClock,
    ).lastOrNull { (stateFromCommit(it.commit) as? AgentState.Completed.Failure) == null }
    return stateFromCommit(latestNonError?.commit)
}
