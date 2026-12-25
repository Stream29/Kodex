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
    /**
     * @property phase Nullable because providers may omit the message phase; `null` leaves default phase selection to projection.
     * @property outputIndex Nullable because keyless legacy single-output providers do not supply an attempt-local item key; `null` means keyless legacy input.
     */
    @Serializable
    @SerialName("message_started")
    public data class MessageStarted(
        public val role: String = "assistant",
        public val phase: MessagePhase? = null,
        public val outputIndex: Long? = null,
    ) : AgentStreamEvent

    /**
     * @property author Nullable because providers may omit the sender name; `null` means no author was provided.
     * @property recipient Nullable because providers may omit the target name; `null` means no recipient was provided.
     * @property outputIndex Nullable because keyless legacy single-output providers do not supply an attempt-local item key; `null` means keyless legacy input.
     */
    @Serializable
    @SerialName("agent_message_started")
    public data class AgentMessageStarted(
        public val author: String? = null,
        public val recipient: String? = null,
        public val outputIndex: Long? = null,
    ) : AgentStreamEvent

    /**
     * @property initialSummary Nullable because reasoning may start without summary text; `null` means no initial summary was provided.
     * @property outputIndex Nullable because keyless legacy single-output providers do not supply an attempt-local item key; `null` means keyless legacy input.
     */
    @Serializable
    @SerialName("reasoning_started")
    public data class ReasoningStarted(
        public val initialSummary: String? = null,
        public val outputIndex: Long? = null,
    ) : AgentStreamEvent

    /**
     * @property callId Nullable because some tool items omit a call identifier; `null` means no call id was provided.
     * @property kind Nullable because providers may omit the tool category; `null` means unspecified tool kind.
     * @property summary Nullable because providers may omit a summary; `null` means no summary was provided.
     * @property status Nullable because providers may omit an initial status; `null` means no status was provided.
     * @property initialInput Nullable because a call may start before arguments arrive; `null` means no initial input was provided.
     * @property outputIndex Nullable because keyless legacy single-output providers do not supply an attempt-local item key; `null` means keyless legacy input.
     */
    @Serializable
    @SerialName("tool_call_started")
    public data class ToolCallStarted(
        public val callId: String? = null,
        public val name: String,
        public val kind: String? = null,
        public val summary: String? = null,
        public val status: String? = null,
        public val initialInput: String? = null,
        public val outputIndex: Long? = null,
    ) : AgentStreamEvent

    /**
     * @property outputIndex Nullable because keyless legacy single-output providers do not supply an attempt-local item key; `null` means keyless legacy input.
     */
    @Serializable
    @SerialName("text_delta")
    public data class TextDelta(
        public val slot: String = "0",
        public val delta: String,
        public val outputIndex: Long? = null,
    ) : AgentStreamEvent

    /**
     * @property outputIndex Nullable because keyless legacy single-output providers do not supply an attempt-local item key; `null` means keyless legacy input.
     */
    @Serializable
    @SerialName("text_replace")
    public data class TextReplace(
        public val slot: String = "0",
        public val text: String,
        public val isText: Boolean = true,
        public val outputIndex: Long? = null,
    ) : AgentStreamEvent

    /**
     * @property outputIndex Nullable because keyless legacy single-output providers do not supply an attempt-local item key; `null` means keyless legacy input.
     */
    @Serializable
    @SerialName("reasoning_delta")
    public data class ReasoningDelta(
        public val slot: String = "0",
        public val delta: String,
        public val outputIndex: Long? = null,
    ) : AgentStreamEvent

    /**
     * @property outputIndex Nullable because keyless legacy single-output providers do not supply an attempt-local item key; `null` means keyless legacy input.
     */
    @Serializable
    @SerialName("reasoning_replace")
    public data class ReasoningReplace(
        public val slot: String = "0",
        public val text: String,
        public val outputIndex: Long? = null,
    ) : AgentStreamEvent

    /**
     * @property outputIndex Nullable because keyless legacy single-output providers or keyless tool frames do not supply an attempt-local item key; `null` means keyless legacy input.
     */
    @Serializable
    @SerialName("tool_input_delta")
    public data class ToolInputDelta(
        public val slot: String = "0",
        public val delta: String,
        public val outputIndex: Long? = null,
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
    @SerialName("item_ended")
    public data class ItemEnded(
        public val outputIndex: Long,
    ) : AgentStreamEvent

    @Serializable
    @SerialName("part_ended")
    public data object PartEnded : AgentStreamEvent
}
