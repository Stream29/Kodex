package io.github.stream29.kodex.agentstorage.cleanmodels.unstable

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAcpToolCall
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

/**
 * In-flight external ACP tool call tracked in [io.github.stream29.kodex.agentstorage.cleanmodels.stable.Snapshot.PendingTools].
 *
 * Intentionally implements [PendingRecord] directly rather than [PendingToolCall],
 * because ACP tool calls are executed remotely by the ACP bridge rather than locally
 * by [io.github.stream29.kodex.tool.contract.Tool] handlers.
 */
@Serializable
@SerialName("acp_tool_call")
public data class PendingAcpToolCall(
    @SerialName("tool_call_id")
    public val toolCallId: String,
    public val title: String,
    public val kind: String? = null,
    public val status: String = "in_progress",
    public val summary: String? = null,
    @SerialName("raw_input")
    public val rawInput: JsonElement? = null,
    @SerialName("raw_output")
    public val rawOutput: JsonElement? = null,
    public val content: List<JsonElement>? = null,
    public val locations: List<JsonElement>? = null,
) : PendingRecord {
    public fun toFailedStableToolCall(message: String): StableAcpToolCall =
        StableAcpToolCall(
            toolCallId = toolCallId,
            title = title,
            kind = kind,
            status = "failed",
            summary = summary?.takeIf { it.isNotBlank() }?.let { "$it ($message)" } ?: message,
            rawInput = rawInput,
            rawOutput = rawOutput,
            content = content,
            locations = locations,
        )
}
