package io.github.stream29.kodex.mcp.contract

import io.github.stream29.kodex.openai.CallToolResult
import kotlinx.schema.json.ObjectPropertyDefinition
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonObject

/**
 * Executable MCP tool published by a managed [McpClient].
 *
 * A published tool survives transient connection loss. [call] dispatches
 * through the owning managed client and returns an error [CallToolResult] when
 * that server is unavailable instead of invoking a retired connection generation.
 */
public interface McpTool {
    /** Exact configured MCP server name. */
    public val serverName: String

    /** Server instructions; an empty value means the source has no description. */
    public val serverInstructions: String

    /** Exact MCP tool name published by the server. */
    public val toolName: String

    /** Human-readable tool description; an empty value means none was provided. */
    public val description: String

    /** JSON Schema for the tool's input object. */
    public val inputSchema: ObjectPropertyDefinition

    /** Optional JSON Schema for structured output content. */
    public val outputSchema: ObjectPropertyDefinition?

    /** Invokes the tool through the owning [McpClient] with [arguments]. */
    public suspend fun call(arguments: JsonObject = JsonObject(emptyMap())): CallToolResult
}

/**
 * Serializable catalog metadata for a published [McpTool] exposed via
 * `GlobalRpc.listMcpTools()`, `kodex mcp status`, and dynamic
 * `kodex <server> <tool>` CLI domains.
 */
@Serializable
public data class McpCatalogTool(
    @SerialName("server_name")
    public val serverName: String,
    @SerialName("server_instructions")
    public val serverInstructions: String = "",
    @SerialName("tool_name")
    public val toolName: String,
    public val description: String = "",
    @SerialName("input_schema")
    @Serializable(with = McpCatalogSchemaSerializer::class)
    public val inputSchema: ObjectPropertyDefinition,
    @SerialName("output_schema")
    @Serializable(with = McpCatalogSchemaSerializer::class)
    public val outputSchema: ObjectPropertyDefinition? = null,
)

/**
 * Serializes MCP catalog JSON Schemas with an opaque [JsonObject] descriptor and omits unused
 * explicit null keywords when encoding to JSON.
 */
public object McpCatalogSchemaSerializer :
    KSerializer<ObjectPropertyDefinition> by ObjectPropertyDefinition.serializer() {
    // The existing JSON representation is a schema document, not an object with the Kotlin
    // serializer's own field descriptor. Declare it opaque to descriptor-based wire adapters.
    // Encode/decode remain with the original schema serializer, as on the old RPC path.
    override val descriptor: SerialDescriptor = JsonObject.serializer().descriptor

    override fun serialize(encoder: Encoder, value: ObjectPropertyDefinition) {
        val schema = ObjectPropertyDefinition.serializer()
        if (encoder is JsonEncoder && encoder.json.configuration.explicitNulls) {
            // The schema decoder uses keyword presence to distinguish nested types. With
            // encodeDefaults=true, "oneOf":null would turn every typed property into a union.
            val schemaJson = Json(encoder.json) { explicitNulls = false }
            encoder.encodeJsonElement(schemaJson.encodeToJsonElement(schema, value))
        } else {
            schema.serialize(encoder, value)
        }
    }
}
