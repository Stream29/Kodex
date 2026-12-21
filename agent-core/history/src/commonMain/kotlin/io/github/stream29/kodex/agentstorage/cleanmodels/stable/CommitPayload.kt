package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

public actual fun String.sanitizePostgresText(): String = replace('\u0000', '\uFFFD')

private fun JsonElement.sanitized(): JsonElement = when (this) {
    is JsonPrimitive -> if (isString && '\u0000' in content) JsonPrimitive(content.sanitizePostgresText()) else this
    is JsonArray -> JsonArray(map { it.sanitized() })
    is JsonObject -> JsonObject(entries.associate { it.key.sanitizePostgresText() to it.value.sanitized() })
}

public actual fun AgentCommit.encodePayloadJsonElement(json: Json): JsonElement {
    val fields = json.encodeToJsonElement(AgentCommit.serializer(), this).jsonObject
    val payload = if (this is KodexAgentSettings) JsonObject(fields - "name") else fields
    return payload.sanitized()
}

public actual fun AgentCommit.encodePayloadJson(json: Json): String =
    encodePayloadJsonElement(json).toString()

public actual fun CommitType.decodePayloadJson(payloadJson: String, json: Json): AgentCommit =
    json.decodeFromString(AgentCommit.serializer(), payloadJson).also {
        require(it.commitType == this) { "Expected $wireName, decoded ${it.commitType.wireName}" }
    }
