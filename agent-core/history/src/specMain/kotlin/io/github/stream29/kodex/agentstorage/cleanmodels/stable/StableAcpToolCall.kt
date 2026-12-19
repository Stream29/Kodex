package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.ResponseItem
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

@Serializable
@SerialName("Work.CompletedTool.AcpToolCall")
public data class StableAcpToolCall(
    @SerialName("tool_call_id")
    public val toolCallId: String,
    public val title: String,
    public val kind: String? = null,
    public val status: String = "completed",
    public val summary: String? = null,
    @SerialName("raw_input")
    public val rawInput: JsonElement? = null,
    @SerialName("raw_output")
    public val rawOutput: JsonElement? = null,
    public val content: List<JsonElement>? = null,
    public val locations: List<JsonElement>? = null,
) : AgentCommit.CompletedTool, ExpandableToolCommit {
    public fun toResponseHistoryItems(): List<ResponseItem.HistoryItem> {
        val text = buildString {
            append("[External Tool] ")
            append(title.ifBlank { kind ?: "tool" })
            if (status.isNotBlank()) {
                append(" (")
                append(status)
                append(")")
            }
            summary?.takeIf { it.isNotBlank() }?.let {
                append(": ")
                append(it)
            }
        }
        return listOf(
            ResponseItem.Message(
                role = MessageRole.Assistant,
                content = listOf(ContentItem.OutputText(text)),
            ),
        )
    }
}
