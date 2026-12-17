package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponseItemId
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

/**
 * Read-only historical fallback archive for retired legacy tool commits (`tool_json`,
 * `tool_text`, `tool_custom`).
 *
 * Intentionally does NOT implement [AgentCommit.CompletedTool] and has no matching
 * `Pending*` record.
 */
@Serializable
@SerialName("fallback_json_tool")
public data class StableFallbackJsonTool(
    @SerialName("call_id")
    public val callId: String,
    @SerialName("item_id")
    public val itemId: ResponseItemId? = null,
    public val name: String,
    public val namespace: String? = null,
    public val arguments: JsonElement,
    public val result: JsonElement,
    public val success: Boolean? = null,
) : WorkCommit, ExpandableToolCommit {
    public fun toResponseHistoryItems(): List<ResponseItem.HistoryItem> =
        listOf(
            stableFunctionCall(
                callId = callId,
                itemId = itemId,
                name = name,
                namespace = namespace,
                arguments = arguments,
            ),
            stableTextOutput(
                callId = callId,
                text = StableToolJson.encodeToString(JsonElement.serializer(), result),
                success = success,
            ),
        )
}
