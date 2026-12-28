@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

private val responses = JsonPrimitive("responses")
private val gemini = JsonPrimitive("gemini_interactions")
private val acp = JsonPrimitive("acp")

public actual object RecordedLlmConfigSerializer : KSerializer<RecordedLlmConfig> {
    public actual override val descriptor: SerialDescriptor get() = columnCodec.descriptor

    public actual override fun serialize(encoder: Encoder, value: RecordedLlmConfig) {
        columnCodec.serialize(encoder, value)
    }

    public actual override fun deserialize(decoder: Decoder): RecordedLlmConfig =
        columnCodec.deserialize(decoder)
}

internal actual object RecordedResponsesSerializer : KSerializer<Recorded<LlmConfig.Responses, FixedLegacyResponses>> {
    actual override val descriptor: SerialDescriptor get() = responsesCodec.descriptor

    actual override fun serialize(encoder: Encoder, value: Recorded<LlmConfig.Responses, FixedLegacyResponses>) {
        responsesCodec.serialize(encoder, value)
    }

    actual override fun deserialize(decoder: Decoder): Recorded<LlmConfig.Responses, FixedLegacyResponses> =
        responsesCodec.deserialize(decoder)
}

internal actual object RecordedGeminiSerializer : KSerializer<Recorded.Current<LlmConfig.Gemini>> {
    actual override val descriptor: SerialDescriptor get() = geminiCodec.descriptor

    actual override fun serialize(encoder: Encoder, value: Recorded.Current<LlmConfig.Gemini>) {
        geminiCodec.serialize(encoder, value)
    }

    actual override fun deserialize(decoder: Decoder): Recorded.Current<LlmConfig.Gemini> =
        geminiCodec.deserialize(decoder)
}

internal actual object RecordedAcpSerializer : KSerializer<Recorded.Current<LlmConfig.Acp>> {
    actual override val descriptor: SerialDescriptor get() = acpCodec.descriptor

    actual override fun serialize(encoder: Encoder, value: Recorded.Current<LlmConfig.Acp>) {
        acpCodec.serialize(encoder, value)
    }

    actual override fun deserialize(decoder: Decoder): Recorded.Current<LlmConfig.Acp> =
        acpCodec.deserialize(decoder)
}

private val columnCodec: KSerializer<RecordedLlmConfig> = StoredConfig(null) { kind, fields ->
    when (kind) {
        responses -> readResponses(fields)
        gemini -> readGemini(fields)
        acp -> readAcp(fields)
        else -> throw SerializationException("Invalid provider_config type")
    }
}

private val responsesCodec: KSerializer<Recorded<LlmConfig.Responses, FixedLegacyResponses>> =
    StoredConfig(responses) { _, fields -> readResponses(fields) }

private val geminiCodec: KSerializer<Recorded.Current<LlmConfig.Gemini>> =
    StoredConfig(gemini) { _, fields -> readGemini(fields) }

private val acpCodec: KSerializer<Recorded.Current<LlmConfig.Acp>> =
    StoredConfig(acp) { _, fields -> readAcp(fields) }

/** Only the standalone column needs a type. A nested type, if present, must agree with the runner. */
private class StoredConfig<T : RecordedLlmConfig>(
    private val runner: JsonPrimitive?,
    private val read: (JsonElement, JsonObject) -> T,
) : KSerializer<T> {
    override val descriptor: SerialDescriptor = JsonObject.serializer().descriptor

    override fun deserialize(decoder: Decoder): T {
        val jsonDecoder = decoder as? JsonDecoder
            ?: throw SerializationException("provider_config requires JSON")
        val obj = jsonDecoder.decodeJsonElement() as? JsonObject
            ?: throw SerializationException("provider_config must be a JSON object")
        val kind = obj["type"] ?: runner ?: throw SerializationException("Missing provider_config type")
        if (runner != null && runner != kind) throw SerializationException("Mismatched runner and providerConfig")
        return read(kind, JsonObject(obj - "type"))
    }

    override fun serialize(encoder: Encoder, value: T) {
        val output = encoder as? JsonEncoder
            ?: throw SerializationException("provider_config requires JSON")
        val (kind, fields) = when (val recorded: RecordedLlmConfig = value) {
            is Recorded.Legacy -> responses to output.json.encodeToJsonElement(
                FixedLegacyResponses.serializer(), recorded.value,
            ).jsonObject
            is Recorded.Current -> {
                val obj = output.json.encodeToJsonElement(LlmConfig.serializer(), recorded.value).jsonObject
                val type = obj.getValue("type")
                if (recorded.value is LlmConfig.Responses) responses to (obj - "type" + ("family" to type))
                else type to (obj - "type")
            }
        }
        output.encodeJsonElement(JsonObject(if (runner == null) fields + ("type" to kind) else fields))
    }
}

// Decode only these fields strictly, even for a history reader that skips unrelated legacy settings.
private fun readResponses(fields: JsonObject): Recorded<LlmConfig.Responses, FixedLegacyResponses> {
    val family = fields["family"]
    if (family != null) {
        val config = JsonObject(fields - "family" + ("type" to family))
        return Recorded.Current(Json.decodeFromJsonElement(LlmConfig.Responses.serializer(), config))
    }
    val legacy = if (fields["serviceTier"] == JsonPrimitive("default")) JsonObject(fields - "serviceTier") else fields
    return Recorded.Legacy(Json.decodeFromJsonElement(FixedLegacyResponses.serializer(), legacy))
}

private fun readGemini(fields: JsonObject): Recorded.Current<LlmConfig.Gemini> =
    Recorded.Current(Json.decodeFromJsonElement(LlmConfig.Gemini.serializer(), fields.renamed("reasoningEffort", "thinkingLevel")))

private fun readAcp(fields: JsonObject): Recorded.Current<LlmConfig.Acp> {
    val config = fields.renamed("configOverrides", "overrides")
    val complete = if ("overrides" in config) config else JsonObject(config + ("overrides" to JsonObject(emptyMap())))
    return Recorded.Current(Json.decodeFromJsonElement(LlmConfig.Acp.serializer(), complete))
}

private fun JsonObject.renamed(old: String, current: String): JsonObject {
    val value = get(old) ?: return this
    if (current in this) throw SerializationException("Mixed legacy and current fields for $current")
    return JsonObject(this - old + (current to value))
}
