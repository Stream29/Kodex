@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.rpc.models

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Recorded
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

private val responsesTag = JsonPrimitive("responses")
private val codexTag = JsonPrimitive("codex")
private val deepSeekTag = JsonPrimitive("deepseek")
private val geminiTag = JsonPrimitive("gemini_interactions")
private val acpTag = JsonPrimitive("acp")
private val emptyJsonObject = JsonObject(emptyMap())

private val runnerCodec: KSerializer<RecordedRunnerSetting> = RecordedObjectSerializer(
    label = "defaultRunner",
    decode = ::decodeRunner,
    encode = ::encodeRunner,
)

private val titleCodec: KSerializer<RecordedTitleSetting> = RecordedObjectSerializer(
    label = "sessionTitle",
    decode = ::decodeTitle,
    encode = ::encodeTitle,
)

private val runnerChoiceCodec: KSerializer<SettingChoice<RecordedRunnerSetting>> by lazy {
    SettingChoice.serializer(RecordedRunnerSettingSerializer)
}

private val titleChoiceCodec: KSerializer<SettingChoice<RecordedTitleSetting>> by lazy {
    SettingChoice.serializer(RecordedTitleSettingSerializer)
}

public actual object RecordedRunnerSettingSerializer : KSerializer<RecordedRunnerSetting> {
    public actual override val descriptor: SerialDescriptor get() = runnerCodec.descriptor

    public actual override fun serialize(encoder: Encoder, value: RecordedRunnerSetting) {
        runnerCodec.serialize(encoder, value)
    }

    public actual override fun deserialize(decoder: Decoder): RecordedRunnerSetting =
        runnerCodec.deserialize(decoder)
}

public actual object RecordedTitleSettingSerializer : KSerializer<RecordedTitleSetting> {
    public actual override val descriptor: SerialDescriptor get() = titleCodec.descriptor

    public actual override fun serialize(encoder: Encoder, value: RecordedTitleSetting) {
        titleCodec.serialize(encoder, value)
    }

    public actual override fun deserialize(decoder: Decoder): RecordedTitleSetting =
        titleCodec.deserialize(decoder)
}

internal actual object RecordedRunnerChoiceSerializer : KSerializer<SettingChoice<RecordedRunnerSetting>> {
    actual override val descriptor: SerialDescriptor get() = runnerChoiceCodec.descriptor

    actual override fun serialize(encoder: Encoder, value: SettingChoice<RecordedRunnerSetting>) {
        encoder.encodeSerializableValue(runnerChoiceCodec, value)
    }

    actual override fun deserialize(decoder: Decoder): SettingChoice<RecordedRunnerSetting> =
        decoder.decodeSerializableValue(runnerChoiceCodec)
}

internal actual object RecordedTitleChoiceSerializer : KSerializer<SettingChoice<RecordedTitleSetting>> {
    actual override val descriptor: SerialDescriptor get() = titleChoiceCodec.descriptor

    actual override fun serialize(encoder: Encoder, value: SettingChoice<RecordedTitleSetting>) {
        encoder.encodeSerializableValue(titleChoiceCodec, value)
    }

    actual override fun deserialize(decoder: Decoder): SettingChoice<RecordedTitleSetting> =
        decoder.decodeSerializableValue(titleChoiceCodec)
}

private class RecordedObjectSerializer<T>(
    private val label: String,
    private val decode: (JsonObject) -> T,
    private val encode: (Json, T) -> JsonObject,
) : KSerializer<T> {
    override val descriptor: SerialDescriptor = JsonObject.serializer().descriptor

    override fun deserialize(decoder: Decoder): T {
        val jsonDecoder = decoder as? JsonDecoder
            ?: throw SerializationException("$label requires JSON")
        val obj = jsonDecoder.decodeJsonElement() as? JsonObject
            ?: throw SerializationException("$label must be a JSON object")
        return decode(obj)
    }

    override fun serialize(encoder: Encoder, value: T) {
        val jsonEncoder = encoder as? JsonEncoder
            ?: throw SerializationException("$label requires JSON")
        jsonEncoder.encodeJsonElement(encode(jsonEncoder.json, value))
    }
}

private fun decodeRunner(obj: JsonObject): RecordedRunnerSetting {
    val tag = obj["type"] ?: throw SerializationException("Missing defaultRunner type")
    return when (tag) {
        responsesTag -> Recorded.Legacy(
            Json.decodeFromJsonElement(LegacyRunnerRef.serializer(), JsonObject(obj - "type")),
        )
        acpTag -> Recorded.Current(decodeAcp(obj))
        codexTag, deepSeekTag, geminiTag -> Recorded.Current(decodeStructured(tag, obj))
        else -> throw SerializationException("Invalid defaultRunner type")
    }
}

private fun decodeTitle(obj: JsonObject): RecordedTitleSetting {
    val tag = obj["type"] ?: return Recorded.Legacy(
        Json.decodeFromJsonElement(LegacyTitleRef.serializer(), obj),
    )
    return when (tag) {
        codexTag, deepSeekTag, geminiTag -> Recorded.Current(decodeStructured(tag, obj))
        else -> throw SerializationException("Invalid sessionTitle type")
    }
}

private fun decodeStructured(tag: kotlinx.serialization.json.JsonElement, fields: JsonObject): LlmConfig.Structured {
    val body = JsonObject(fields - "type")
    return when (tag) {
        codexTag -> Json.decodeFromJsonElement(LlmConfig.Codex.serializer(), body)
        deepSeekTag -> Json.decodeFromJsonElement(LlmConfig.DeepSeek.serializer(), body)
        geminiTag -> Json.decodeFromJsonElement(LlmConfig.Gemini.serializer(), body)
        else -> throw SerializationException("Invalid LLM config type")
    }
}

private fun decodeAcp(fields: JsonObject): LlmConfig.Acp {
    val body = JsonObject(fields - "type")
    val hasOpts = "opts" in body
    val hasOverrides = "overrides" in body
    if (hasOpts && hasOverrides) {
        throw SerializationException("Mixed legacy opts and overrides for ACP config")
    }
    val normalized = when {
        hasOpts -> JsonObject(body - "opts" + ("overrides" to body.getValue("opts")))
        hasOverrides -> body
        else -> JsonObject(body + ("overrides" to emptyJsonObject))
    }
    return Json.decodeFromJsonElement(LlmConfig.Acp.serializer(), normalized)
}

private fun encodeRunner(json: Json, recorded: RecordedRunnerSetting): JsonObject = when (recorded) {
    is Recorded.Current -> encodeCurrent(json, recorded.value)
    is Recorded.Legacy -> {
        val fields = json.encodeToJsonElement(LegacyRunnerRef.serializer(), recorded.value).jsonObject
        JsonObject(mapOf("type" to responsesTag) + fields)
    }
}

private fun encodeTitle(json: Json, recorded: RecordedTitleSetting): JsonObject = when (recorded) {
    is Recorded.Current -> encodeCurrent(json, recorded.value)
    is Recorded.Legacy -> json.encodeToJsonElement(LegacyTitleRef.serializer(), recorded.value).jsonObject
}

private fun encodeCurrent(json: Json, config: LlmConfig): JsonObject {
    val obj = json.encodeToJsonElement(LlmConfig.serializer(), config).jsonObject
    return when (config) {
        is LlmConfig.Codex -> if (obj["tier"] == JsonNull) JsonObject(obj - "tier") else obj
        is LlmConfig.Gemini -> if (obj["thinkingLevel"] == JsonNull) JsonObject(obj - "thinkingLevel") else obj
        is LlmConfig.DeepSeek, is LlmConfig.Acp -> obj
    }
}
