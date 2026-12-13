package io.github.stream29.kodex.agentstate.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitTrack
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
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

public val AgentState.canRequestLlm: Boolean
    get() = this == AgentState.UserMessage || this == AgentState.AssistantCommentary ||
        this == AgentState.ToolCompleted || this == AgentState.Compacted || this == AgentState.Error

public val AgentState.canCompact: Boolean
    get() = this != AgentState.Empty && this !is AgentState.ToolPending && this !is AgentState.AwaitPending

// Subagent creation is an index anchor, not an input that can move the parent out of a final phase.
private val StateHistoryTypes: Set<AgentCommitType> = AgentCommitType.entries
    .filter { it.track == AgentCommitTrack.State && it != AgentCommitType.EventSubagentCreated }
    .toSet()

public suspend fun KodexAgentStorage.isLatestStateTurnAborted(revertClock: RevertClock, commitIndex: Int): Boolean =
    getLastCommitsIn(0..commitIndex, StateHistoryTypes, limit = 1, expectedRevertClock = revertClock)
        .lastOrNull()?.commit?.commitType == AgentCommitType.TurnAborted

/**
 * Projects only the latest P snapshot and phase-bearing H_state record at or before [commitIndex].
 * `-1` is the empty position. A destructive rewind invalidates the read via [revertClock]; later
 * appends are bounded out. The projection neither opens a runtime nor mutates either track.
 */
public suspend fun KodexAgentStorage.getStateAt(revertClock: RevertClock, commitIndex: Int): AgentState {
    require(commitIndex >= -1) { "Invalid history position: $commitIndex." }
    val range = 0..commitIndex
    val pending = (getLastCommitsIn(
        range, AgentCommitType.UnstableTypes, limit = 1, expectedRevertClock = revertClock,
    ).lastOrNull()?.commit as? UnstableSnapshot)?.events.orEmpty()
    val latest = getLastCommitsIn(
        range, StateHistoryTypes, limit = 1, expectedRevertClock = revertClock,
    ).lastOrNull()?.commit
    if (latest?.commitType == AgentCommitType.Error) return AgentState.Error
    if (pending.isNotEmpty()) {
        val awaits = pending.filterIsInstance<PendingAwaitRecord>()
        return if (awaits.size == pending.size) AgentState.AwaitPending(awaits) else AgentState.ToolPending(pending)
    }
    if (latest == null) return AgentState.Empty
    return when (latest.commitType) {
        AgentCommitType.UserMessage,
        AgentCommitType.AgentMessage,
        AgentCommitType.EventAskUser,
        AgentCommitType.EventSchedule,
        AgentCommitType.EventTerminalExited,
        AgentCommitType.EventSubagentCompleted,
        -> AgentState.UserMessage

        AgentCommitType.AssistantMessageFinal, AgentCommitType.TurnAborted -> AgentState.AssistantFinal
        AgentCommitType.CompactionReplay, AgentCommitType.SummaryCompaction -> AgentState.Compacted
        AgentCommitType.PlanUpdate,
        AgentCommitType.AcpPlanUpdate,
        AgentCommitType.ToolSpawnTerminal,
        AgentCommitType.ToolAwaitEvent,
        AgentCommitType.ToolPatch,
        AgentCommitType.ToolReadMedia,
        AgentCommitType.FallbackJsonTool,
        AgentCommitType.AcpToolCall,
        AgentCommitType.ToolInvalidCall,
        AgentCommitType.ToolServerSearch,
        AgentCommitType.ToolHostedWebSearch,
        AgentCommitType.ToolHostedImageGeneration,
        -> AgentState.ToolCompleted

        else -> AgentState.AssistantCommentary
    }
}
