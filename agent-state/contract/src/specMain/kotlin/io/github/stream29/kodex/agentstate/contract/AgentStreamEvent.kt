package io.github.stream29.kodex.agentstate.contract

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import io.github.stream29.kodex.openai.MessagePhase

/** Logical output slot kind for a currently streaming turn output. */
@Serializable
public enum class AgentStreamKind {
    Message,
    AgentMessage,
    Reasoning,
    ToolCall,
    Unknown,
}

/**
 * Typed provider output on a single ordered stream. The runtime frames these events with the
 * stream identity and offset; a provider cannot address a different stream.
 */
@Serializable
public sealed interface AgentStreamEvent {
    @Serializable
    @SerialName("message_started")
    public data class MessageStarted(
        public val role: String = "assistant",
        public val phase: MessagePhase? = null,
    ) : AgentStreamEvent

    @Serializable
    @SerialName("agent_message_started")
    public data class AgentMessageStarted(
        public val author: String? = null,
        public val recipient: String? = null,
    ) : AgentStreamEvent

    @Serializable
    @SerialName("reasoning_started")
    public data class ReasoningStarted(
        public val initialSummary: String? = null,
    ) : AgentStreamEvent

    @Serializable
    @SerialName("tool_call_started")
    public data class ToolCallStarted(
        public val callId: String? = null,
        public val name: String,
        public val kind: String? = null,
        public val summary: String? = null,
        public val status: String? = null,
        public val initialInput: String? = null,
    ) : AgentStreamEvent

    @Serializable
    @SerialName("text_delta")
    public data class TextDelta(
        public val slot: String = "0",
        public val delta: String,
    ) : AgentStreamEvent

    @Serializable
    @SerialName("text_replace")
    public data class TextReplace(
        public val slot: String = "0",
        public val text: String,
        public val isText: Boolean = true,
    ) : AgentStreamEvent

    @Serializable
    @SerialName("reasoning_delta")
    public data class ReasoningDelta(
        public val slot: String = "0",
        public val delta: String,
    ) : AgentStreamEvent

    @Serializable
    @SerialName("reasoning_replace")
    public data class ReasoningReplace(
        public val slot: String = "0",
        public val text: String,
    ) : AgentStreamEvent

    @Serializable
    @SerialName("tool_input_delta")
    public data class ToolInputDelta(
        public val slot: String = "0",
        public val delta: String,
    ) : AgentStreamEvent

    @Serializable
    @SerialName("tool_status_changed")
    public data class ToolStatusChanged(
        public val status: String,
        public val summary: String? = null,
    ) : AgentStreamEvent

    @Serializable
    @SerialName("unknown_item")
    public data class UnknownItem(
        public val diagnostic: String? = null,
    ) : AgentStreamEvent

    @Serializable
    @SerialName("part_ended")
    public data object PartEnded : AgentStreamEvent
}
