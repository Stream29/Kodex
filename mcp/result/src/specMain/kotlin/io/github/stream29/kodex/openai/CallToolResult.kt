package io.github.stream29.kodex.openai

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

/**
 * Mirrors MCP `CallToolResult`.
 *
 * @property structuredContent Nullable because MCP results may omit structured
 * content; `null` means no structured content was provided.
 * @property isError Nullable because MCP results may omit the error flag;
 * `null` means the result did not explicitly report error status.
 * @property meta Nullable because MCP results may omit metadata; `null` means
 * no metadata was provided.
 */
@Serializable
public data class CallToolResult(
    public val content: List<JsonElement>,
    public val structuredContent: JsonElement? = null,
    public val isError: Boolean? = null,
    @SerialName("_meta")
    public val meta: JsonElement? = null,
)
