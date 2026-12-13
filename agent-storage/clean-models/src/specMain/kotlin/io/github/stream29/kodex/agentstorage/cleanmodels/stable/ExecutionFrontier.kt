package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwaitRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Stable execution frontier label shared by `AgentState.getStateAt`, PostgreSQL `agents.frontier_kind`,
 * and in-memory storage projections.
 *
 * Carries only the durable frontier tag, never payloads, runtime leases, completion outcomes, or UI
 * priority buckets. [Error] and [AwaitPending] are mutually exclusive by construction.
 */
@Serializable
public enum class ExecutionFrontierKind(public val wireName: String) {
    @SerialName("empty")
    Empty("empty"),

    @SerialName("user_message")
    UserMessage("user_message"),

    @SerialName("assistant_commentary")
    AssistantCommentary("assistant_commentary"),

    @SerialName("assistant_final")
    AssistantFinal("assistant_final"),

    @SerialName("tool_pending")
    ToolPending("tool_pending"),

    @SerialName("await_pending")
    AwaitPending("await_pending"),

    @SerialName("tool_completed")
    ToolCompleted("tool_completed"),

    @SerialName("compacted")
    Compacted("compacted"),

    @SerialName("error")
    Error("error");

    public val isError: Boolean get() = this == Error
    public val isAwaitPending: Boolean get() = this == AwaitPending
    public val isToolPending: Boolean get() = this == ToolPending
    public val isPending: Boolean get() = this == ToolPending || this == AwaitPending

    public val canRequestLlm: Boolean
        get() = this == UserMessage || this == AssistantCommentary ||
            this == ToolCompleted || this == Compacted || this == Error

    public val canCompact: Boolean
        get() = this != Empty && this != ToolPending && this != AwaitPending

    public companion object {
        private val byWireName: Map<String, ExecutionFrontierKind> =
            entries.associateBy { it.wireName }

        public fun fromWireName(wireName: String): ExecutionFrontierKind =
            byWireName[wireName] ?: throw IllegalArgumentException("Unknown ExecutionFrontierKind wireName: $wireName")
    }
}

/**
 * Single-source-of-truth execution frontier determination (Invariants 4 and 9).
 *
 * Given the latest [AgentCommitType.StateHistoryTypes] commit at ([stateIndex], [stateType]) and
 * the latest [UnstableSnapshot] at ([pendingIndex], [pending]):
 * - If [pending] is non-empty and either [stateType] is not [AgentCommitType.Error] or
 *   `pendingIndex > stateIndex`, returns [ExecutionFrontierKind.AwaitPending] when every record
 *   is a [PendingAwaitRecord], else [ExecutionFrontierKind.ToolPending].
 * - Otherwise projects [stateType] (returning [ExecutionFrontierKind.Empty] when null).
 */
public fun determineExecutionFrontierKind(
    stateIndex: Int? = null,
    stateType: AgentCommitType? = null,
    pendingIndex: Int? = null,
    pending: List<PendingRecord> = emptyList(),
): ExecutionFrontierKind {
    require((stateIndex == null) == (stateType == null)) {
        "stateIndex ($stateIndex) and stateType ($stateType) must either both be null or both be non-null."
    }
    require(stateType == null || stateType in AgentCommitType.StateHistoryTypes) {
        "stateType must belong to AgentCommitType.StateHistoryTypes: $stateType"
    }
    require(pending.isEmpty() || pendingIndex != null) {
        "pendingIndex must be non-null when pending is non-empty."
    }
    if (pending.isNotEmpty() && (stateType != AgentCommitType.Error || checkNotNull(pendingIndex) > checkNotNull(stateIndex))) {
        return pendingFrontierKind(pending)
    }
    return stateFrontierKind(stateType)
}

/** Projects a non-empty [UnstableSnapshot.events] list into [ExecutionFrontierKind.AwaitPending] or [ExecutionFrontierKind.ToolPending]. */
public fun pendingFrontierKind(pending: List<PendingRecord>): ExecutionFrontierKind {
    require(pending.isNotEmpty()) { "pending must not be empty." }
    return if (pending.all { it is PendingAwaitRecord }) {
        ExecutionFrontierKind.AwaitPending
    } else {
        ExecutionFrontierKind.ToolPending
    }
}

/** Projects a single [AgentCommitType.StateHistoryTypes] entry (or `null`) without any pending overlay. */
public fun stateFrontierKind(stateType: AgentCommitType?): ExecutionFrontierKind {
    if (stateType == null) return ExecutionFrontierKind.Empty
    require(stateType in AgentCommitType.StateHistoryTypes) {
        "stateType must belong to AgentCommitType.StateHistoryTypes: $stateType"
    }
    return when (stateType) {
        AgentCommitType.Error -> ExecutionFrontierKind.Error
        AgentCommitType.UserMessage,
        AgentCommitType.AgentMessage,
        AgentCommitType.EventAskUser,
        AgentCommitType.EventSchedule,
        AgentCommitType.EventTerminalExited,
        AgentCommitType.EventSubagentCompleted,
        -> ExecutionFrontierKind.UserMessage

        AgentCommitType.AssistantMessageFinal,
        AgentCommitType.TurnAborted,
        -> ExecutionFrontierKind.AssistantFinal

        AgentCommitType.CompactionReplay,
        AgentCommitType.SummaryCompaction,
        -> ExecutionFrontierKind.Compacted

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
        -> ExecutionFrontierKind.ToolCompleted

        AgentCommitType.AssistantMessageCommentary,
        AgentCommitType.DeveloperMessage,
        AgentCommitType.Reasoning,
        -> ExecutionFrontierKind.AssistantCommentary

        else -> throw IllegalArgumentException("Unhandled StateHistoryTypes entry: $stateType")
    }
}
