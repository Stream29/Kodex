package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponseItemId
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/** Private wire steps, followed at the same index by [readableMessageCount] ordinary assistant commits. */
@Serializable
@SerialName("Log.Other.GeminiModelSteps")
public data class StableGeminiModelSteps(
    public val scope: String,
    public val steps: List<JsonObject>,
    public val callIds: List<String>,
    public val readableMessageCount: Int,
) : AgentCommit {
    public override fun toString(): String = "StableGeminiModelSteps(<private>)"
}

/** Stable reasoning backed by the provider-facing OpenAI item. */
@Serializable
@SerialName("Work.Reasoning")
public data class StableReasoning(
    public val item: ResponseItem.Reasoning,
) : WorkCommit {
    public fun toResponseHistoryItems(): List<ResponseItem.HistoryItem> =
        listOf(item)
}

/**
 * Tool call rejected before execution because its input could not be parsed.
 */
@Serializable
@SerialName("Work.CompletedTool.InvalidToolCall")
public data class StableInvalidToolCall(
    @SerialName("call_id")
    public val callId: String,
    @SerialName("item_id")
    public val itemId: ResponseItemId? = null,
    public val invocation: InvalidToolInvocation,
    public val message: String,
) : AgentCommit.CompletedTool, ExpandableToolCommit {
    public fun toResponseHistoryItems(): List<ResponseItem.HistoryItem> =
        invocation.toResponseHistoryItems(
            callId = callId,
            itemId = itemId,
            message = message,
        )
}

/** Completed hosted tool search emitted as one call/output pair. */
@Serializable
@SerialName("Work.CompletedTool.ServerToolSearch")
public data class StableServerToolSearch(
    public val call: ResponseItem.ServerToolSearchCall,
    public val output: ResponseItem.ServerToolSearchOutput,
) : AgentCommit.CompletedTool, ExpandableToolCommit {
    public fun toResponseHistoryItems(): List<ResponseItem.HistoryItem> =
        listOf(call, output)
}

/** Completed hosted web search emitted as one self-contained history item. */
@Serializable
@SerialName("Work.CompletedTool.WebSearch")
public data class StableWebSearchCall(
    public val item: ResponseItem.WebSearchCall,
) : AgentCommit.CompletedTool, ExpandableToolCommit {
    public fun toResponseHistoryItems(): List<ResponseItem.HistoryItem> =
        listOf(item)
}

/** Completed hosted image generation emitted as one history item. */
@Serializable
@SerialName("Work.CompletedTool.ImageGeneration")
public data class StableImageGenerationCall(
    public val item: ResponseItem.ImageGenerationCall,
) : AgentCommit.CompletedTool, ExpandableToolCommit {
    public fun toResponseHistoryItems(): List<ResponseItem.HistoryItem> =
        listOf(item)
}

@Serializable
@SerialName("Work.Unknown")
public data class UnknownWork(public val data: JsonObject) : WorkCommit
