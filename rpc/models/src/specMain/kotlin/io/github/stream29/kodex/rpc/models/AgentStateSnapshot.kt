package io.github.stream29.kodex.rpc.models

import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolCall
import io.github.stream29.kodex.backend.http.isBusinessOpaqueReference
import io.github.stream29.kodex.openai.MessageRole
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlin.jvm.JvmInline
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** One field instance within an active output, never an authorization capability. */
@JvmInline
@Serializable
public value class TextKey(public val value: String) {
    init {
        require(isBusinessOpaqueReference(value)) { "Invalid text key" }
    }
}

/** The display position is distinct from the opaque identity used for reading text. */
@Serializable
public sealed interface OutputSlot {
    @Serializable @SerialName("message_content")
    public data class MessageContent(public val contentIndex: Long) : OutputSlot

    @Serializable @SerialName("agent_message_content")
    public data class AgentMessageContent(public val contentIndex: Long) : OutputSlot

    @Serializable @SerialName("reasoning_summary")
    public data class ReasoningSummary(public val summaryIndex: Long) : OutputSlot

    @Serializable @SerialName("tool_input")
    public data class ToolInput(public val inputKey: String) : OutputSlot
}

/** Ordered display slots; only Text has a readable field. A replaced prefix requires a new key. */
@Serializable
public sealed interface OutputPart {
    public val slot: OutputSlot

    @Serializable @SerialName("text")
    public data class Text(override val slot: OutputSlot, public val textKey: TextKey) : OutputPart

    @Serializable @SerialName("image_placeholder")
    public data class ImagePlaceholder(override val slot: OutputSlot) : OutputPart

    @Serializable @SerialName("encrypted_placeholder")
    public data class EncryptedPlaceholder(override val slot: OutputSlot) : OutputPart

    @Serializable @SerialName("text_unavailable")
    public data class TextUnavailable(override val slot: OutputSlot) : OutputPart
}

@Serializable
public enum class OutputToolKind {
    @SerialName("function") Function,
    @SerialName("custom") Custom,
    @SerialName("client_tool_search") ClientToolSearch,
    @SerialName("server_tool_search") ServerToolSearch,
    @SerialName("local_shell") LocalShell,
    @SerialName("web_search") WebSearch,
    @SerialName("image_generation") ImageGeneration,
    @SerialName("function_output") FunctionOutput,
    @SerialName("mcp_output") McpOutput,
    @SerialName("custom_output") CustomOutput,
    @SerialName("client_tool_search_output") ClientToolSearchOutput,
    @SerialName("server_tool_search_output") ServerToolSearchOutput,
    @SerialName("additional_tools") AdditionalTools,
    @SerialName("other") Other,
}

/** Metadata from the same atomic state projection as the current ordered parts. */
public object OutputPresentation {
    @Serializable @SerialName("message")
    public data class Message(public val role: MessageRole?)

    @Serializable @SerialName("agent_message")
    public data class AgentMessage(public val author: String?, public val recipient: String?)

    @Serializable @SerialName("reasoning")
    public data object Reasoning

    @Serializable @SerialName("tool")
    public data class Tool(
        public val kind: OutputToolKind,
        public val identity: String?,
        public val rawName: String?,
        public val summary: String?,
        public val status: String?,
    )

    /** Null diagnostic means nothing was displayed yet; a present payload may itself be JSON null. */
    @Serializable @SerialName("unknown")
    public data class Unknown(public val diagnostic: UnknownDiagnostic?)

    /** The currently visible Other.payload, not a provider event stream. */
    @Serializable
    public data class UnknownDiagnostic(public val payload: JsonElement)
}

/**
 * HTTP current-state value. Retains the legacy branches without changing their old serializer.
 * Active references are withdrawn on state change without waiting for text EOF or persisted
 * history; neither nonce equality nor completion of a read is proof of a historical commit.
 */
@Serializable
public sealed interface AgentStateSnapshot {
    @Serializable @SerialName("empty")
    public data object Empty : AgentStateSnapshot

    @Serializable @SerialName("user_message")
    public data object UserMessage : AgentStateSnapshot

    @Serializable @SerialName("assistant_message")
    public data object AssistantMessage : AgentStateSnapshot

    @Serializable @SerialName("tool_pending")
    public data class ToolPending(public val events: List<PendingToolCall>) : AgentStateSnapshot {
        init {
            require(events.isNotEmpty()) { "ToolPending requires at least one pending local tool event." }
        }
    }

    @Serializable @SerialName("tool_completed")
    public data object ToolCompleted : AgentStateSnapshot

    @Serializable @SerialName("external_write")
    public data object ExternalWrite : AgentStateSnapshot

    @Serializable @SerialName("compacting")
    public data object Compacting : AgentStateSnapshot

    @Serializable @SerialName("request_started")
    public data object RequestStarted : AgentStateSnapshot

    @Serializable
    public sealed interface ActiveOutput : AgentStateSnapshot {
        public val nonce: Long
        public val parts: List<OutputPart>

        @Serializable @SerialName("request_message")
        public data class Message(
            override val nonce: Long,
            public val presentation: OutputPresentation.Message,
            override val parts: List<OutputPart>,
        ) : ActiveOutput

        @Serializable @SerialName("request_agent_message")
        public data class AgentMessage(
            override val nonce: Long,
            public val presentation: OutputPresentation.AgentMessage,
            override val parts: List<OutputPart>,
        ) : ActiveOutput

        @Serializable @SerialName("request_reasoning")
        public data class Reasoning(
            override val nonce: Long,
            public val presentation: OutputPresentation.Reasoning,
            override val parts: List<OutputPart>,
        ) : ActiveOutput

        @Serializable @SerialName("request_tool_call")
        public data class ToolCall(
            override val nonce: Long,
            public val presentation: OutputPresentation.Tool,
            override val parts: List<OutputPart>,
        ) : ActiveOutput

        @Serializable @SerialName("request_unknown")
        public data class Unknown(
            override val nonce: Long,
            public val presentation: OutputPresentation.Unknown,
            override val parts: List<OutputPart>,
        ) : ActiveOutput
    }
}

public const val ActiveTextMaxChunkBytes: Int = 16 * 1024
public const val ActiveTextMaxEncodedFrameBytes: Int = 128 * 1024
public const val ActiveTextMaxFieldBytes: Int = 1024 * 1024
public const val ActiveTextMaxOutputBytes: Int = 4 * 1024 * 1024
public const val ActiveTextMaxFields: Int = 32
public const val ActiveTextMaxInstanceBytes: Int = 128 * 1024 * 1024
public val ActiveTextIdleRetention: Duration = 2.minutes
public val ActiveTextAbsoluteRetention: Duration = 15.minutes
public val ActiveTextReadFallbackInterval: Duration = 5.seconds
