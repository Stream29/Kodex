package io.github.stream29.kodex.agentstate.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ExecutionFrontierKind
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.determineExecutionFrontierKind
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.stateFrontierKind
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwaitRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock

/** Exactly one durable phase at a history position; runtime phases belong to TurnState. */
public sealed interface AgentState {
    public data object Empty : AgentState
    public data object UserMessage : AgentState
    public data object AssistantCommentary : AgentState
    public data object AssistantFinal : AgentState
    public data object Error : AgentState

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
    public data object Compacted : AgentState
}

public val AgentState.frontierKind: ExecutionFrontierKind
    get() = when (this) {
        AgentState.Empty -> ExecutionFrontierKind.Empty
        AgentState.UserMessage -> ExecutionFrontierKind.UserMessage
        AgentState.AssistantCommentary -> ExecutionFrontierKind.AssistantCommentary
        AgentState.AssistantFinal -> ExecutionFrontierKind.AssistantFinal
        AgentState.Error -> ExecutionFrontierKind.Error
        is AgentState.ToolPending -> ExecutionFrontierKind.ToolPending
        is AgentState.AwaitPending -> ExecutionFrontierKind.AwaitPending
        AgentState.ToolCompleted -> ExecutionFrontierKind.ToolCompleted
        AgentState.Compacted -> ExecutionFrontierKind.Compacted
    }

public val AgentState.canRequestLlm: Boolean
    get() = frontierKind.canRequestLlm

public val AgentState.canCompact: Boolean
    get() = frontierKind.canCompact

/** Whether `Resume` is eligible when an [AgentState.Error] frontier follows this non-error predecessor state. */
public val AgentState.canResumeFromErrorPredecessor: Boolean
    get() = this != AgentState.Error && canRequestLlm

/** Whether `Compact` is eligible when an [AgentState.Error] frontier follows this non-error predecessor state. */
public val AgentState.canCompactFromErrorPredecessor: Boolean
    get() = this != AgentState.Error && canCompact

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
    val state = when (
        determineExecutionFrontierKind(
            stateIndex = latestState?.index,
            stateType = latestState?.commit?.commitType,
            pendingIndex = pendingCommit?.index,
            pending = pending,
        )
    ) {
        ExecutionFrontierKind.Empty -> AgentState.Empty
        ExecutionFrontierKind.UserMessage -> AgentState.UserMessage
        ExecutionFrontierKind.AssistantCommentary -> AgentState.AssistantCommentary
        ExecutionFrontierKind.AssistantFinal -> AgentState.AssistantFinal
        ExecutionFrontierKind.Error -> AgentState.Error
        ExecutionFrontierKind.ToolPending -> AgentState.ToolPending(pending)
        ExecutionFrontierKind.AwaitPending -> AgentState.AwaitPending(pending.filterIsInstance<PendingAwaitRecord>())
        ExecutionFrontierKind.ToolCompleted -> AgentState.ToolCompleted
        ExecutionFrontierKind.Compacted -> AgentState.Compacted
    }
    return AgentStateAndPending(state, pending)
}

/**
 * Projects the latest non-[AgentCommitType.Error] phase-bearing history state at or before
 * [commitIndex] in O(1), bounded by [commitIndex] and validated against [revertClock] without
 * inspecting the live head. Used to derive `Resume` / `Compact` capabilities for
 * [AgentState.Error] at the requested history position (`Compacted + Error` returns
 * [AgentState.Compacted]).
 */
public suspend fun KodexAgentStorage.errorPredecessorAt(revertClock: RevertClock, commitIndex: Int): AgentState {
    require(commitIndex >= -1) { "Invalid history position: $commitIndex." }
    val latestNonError = getLastCommitsIn(
        0..commitIndex,
        AgentCommitType.StateHistoryTypes - AgentCommitType.Error,
        limit = 1,
        expectedRevertClock = revertClock,
    ).lastOrNull()
    return when (stateFrontierKind(latestNonError?.commit?.commitType)) {
        ExecutionFrontierKind.Empty -> AgentState.Empty
        ExecutionFrontierKind.UserMessage -> AgentState.UserMessage
        ExecutionFrontierKind.AssistantCommentary -> AgentState.AssistantCommentary
        ExecutionFrontierKind.AssistantFinal -> AgentState.AssistantFinal
        ExecutionFrontierKind.ToolCompleted -> AgentState.ToolCompleted
        ExecutionFrontierKind.Compacted -> AgentState.Compacted
        ExecutionFrontierKind.Error,
        ExecutionFrontierKind.ToolPending,
        ExecutionFrontierKind.AwaitPending,
        -> error("Unexpected non-Error predecessor frontier for ${latestNonError?.commit?.commitType}.")
    }
}
