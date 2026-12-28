package io.github.stream29.kodex.backend.http

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Wire metadata for single-receipt CLI operation responses, shared by server and transport adapters. */
public object CliOperationProtocol {
    public const val ResultKindHeader: String = "X-Kodex-Cli-Result"
    public const val OperationContentType: String = "application/json; charset=utf-8"
    public const val RawContentType: String = "text/plain; charset=utf-8"
    public const val MaxFailureBodyBytes: Int = 8 * 1024 * 1024
}

/** Explicit transport classification for HTTP results and SSE terminal frames. */
@Serializable
public enum class CliResultKind(
    public val wireName: String,
    public val httpContentType: String,
) {
    @SerialName("operation") Operation("operation", CliOperationProtocol.OperationContentType),
    @SerialName("raw") Raw("raw", CliOperationProtocol.RawContentType),
    ;

    public companion object {
        public fun fromWireNameOrNull(raw: String?): CliResultKind? =
            entries.firstOrNull { it.wireName == raw }
    }
}

@Serializable
public enum class CliOperationOutcome(public val wireName: String) {
    @SerialName("rejected") Rejected("rejected"),
    @SerialName("failed") Failed("failed"),
    @SerialName("unknown") Unknown("unknown"),
    ;

    public companion object {
        public fun fromWireNameOrNull(raw: String?): CliOperationOutcome? =
            entries.firstOrNull { it.wireName == raw }
    }
}

@Serializable
public data class CliOperationErrorDetail(
    public val type: String,
    public val data: JsonObject,
) {
    init {
        require(type.isNotBlank()) { "CLI operation error detail type must not be blank." }
    }
}

@Serializable
public data class CliOperationFailure(
    public val code: String,
    public val message: String,
    public val phase: String,
    public val outcome: CliOperationOutcome,
    @SerialName("root_agent_id") public val rootAgentId: Int? = null,
    @SerialName("agent_id") public val agentId: Int? = null,
    @SerialName("parent_agent_id") public val parentAgentId: Int? = null,
    public val details: List<CliOperationErrorDetail>? = null,
) {
    init {
        require(code.isNotBlank()) { "CLI operation error code must not be blank." }
        require(message.isNotBlank()) { "CLI operation error message must not be blank." }
        require(phase.isNotBlank()) { "CLI operation error phase must not be blank." }
        require(rootAgentId == null || rootAgentId >= 0) {
            "CLI operation error root_agent_id must be non-negative."
        }
        require(agentId == null || agentId >= 0) {
            "CLI operation error agent_id must be non-negative."
        }
        require(parentAgentId == null || parentAgentId >= 0) {
            "CLI operation error parent_agent_id must be non-negative."
        }
        require(details == null || details.isNotEmpty()) {
            "CLI operation error details must be omitted or non-empty."
        }
    }
}

/**
 * Mutually exclusive CLI operation receipt envelope.
 *
 * Encodes strictly as `{"ok":true,"result":{...}}` or `{"ok":false,"error":{...}}`, never
 * emitting the opposite branch key or `null` for omitted failure metadata fields.
 */
@Serializable(with = CliOperationEnvelopeSerializer::class)
public sealed interface CliOperationEnvelope {
    public val ok: Boolean

    public data class Success(public val result: JsonObject = EmptyJsonObject) : CliOperationEnvelope {
        override val ok: Boolean get() = true
    }

    public data class Failure(public val error: CliOperationFailure) : CliOperationEnvelope {
        override val ok: Boolean get() = false
    }

    public companion object {
        public val EmptyJsonObject: JsonObject = JsonObject(emptyMap())

        public fun encode(envelope: CliOperationEnvelope): String =
            EnvelopeJson.encodeToString(CliOperationEnvelope.serializer(), envelope)

        public fun encodeLine(envelope: CliOperationEnvelope): String =
            encode(envelope) + "\n"

        /**
         * Strictly decodes one JSON envelope, rejecting duplicate member names in the envelope,
         * `error`, and `details[]` objects, missing/extra keys, wrong JSON types, and trailing tokens.
         */
        public fun decode(text: String): CliOperationEnvelope {
            val root = readStrictObjectMembers(text, "CLI operation envelope")
            val okRaw = root["ok"] ?: throw SerializationException("CLI operation envelope is missing 'ok'.")
            return when (okRaw) {
                "true" -> {
                    if (root.size != 2 || "result" !in root) {
                        throw SerializationException("Successful CLI operation envelope must contain exactly 'ok' and 'result'.")
                    }
                    val result = parseJsonObject(root.getValue("result"), "CLI operation 'result'")
                    Success(result)
                }
                "false" -> {
                    if (root.size != 2 || "error" !in root) {
                        throw SerializationException("Failed CLI operation envelope must contain exactly 'ok' and 'error'.")
                    }
                    Failure(decodeFailureStrict(root.getValue("error")))
                }
                else -> throw SerializationException("CLI operation envelope 'ok' must be a JSON boolean.")
            }
        }

        /** Validates that a completed operation receipt matches its process exit code (`0` or `1`). */
        public fun validateReceipt(exitCode: Int, body: String): CliOperationEnvelope {
            val envelope = decode(body)
            when (envelope) {
                is Success -> if (exitCode != 0) {
                    throw SerializationException("Successful CLI operation envelope requires exit code 0 (got $exitCode).")
                }
                is Failure -> if (exitCode != 1) {
                    throw SerializationException("Failed CLI operation envelope requires exit code 1 (got $exitCode).")
                }
            }
            return envelope
        }

        /**
         * Validates an SSE operation `terminal_result` frame: `stderr` must be empty and `stdout`
         * must contain a valid envelope matching `exitCode`.
         */
        public fun validateOperationTerminalResult(
            exitCode: Int,
            stdout: String,
            stderr: String,
        ): CliOperationEnvelope {
            if (stderr.isNotEmpty()) {
                throw SerializationException("CLI operation terminal_result must have empty stderr.")
            }
            return validateReceipt(exitCode, stdout)
        }

        /**
         * Validates a completed HTTP operation receipt against both HTTP status and exit code.
         * Accepts `2xx` with `ok=true, exitCode=0`, or `2xx`/`4xx`/`5xx` with `ok=false, exitCode=1`.
         */
        public fun validateHttpReceipt(statusCode: Int, exitCode: Int, body: String): CliOperationEnvelope {
            if (statusCode !in 200..299 && statusCode !in 400..599) {
                throw SerializationException("CLI operation HTTP status must be 2xx, 4xx, or 5xx (got $statusCode).")
            }
            return validateReceipt(exitCode, body).also { envelope ->
                if (envelope is Success && statusCode !in 200..299) {
                    throw SerializationException("Successful CLI operation envelope requires a 2xx HTTP status (got $statusCode).")
                }
            }
        }
    }
}

public object CliOperationEnvelopeSerializer : KSerializer<CliOperationEnvelope> {
    override val descriptor: SerialDescriptor = buildClassSerialDescriptor("CliOperationEnvelope")

    override fun serialize(encoder: Encoder, value: CliOperationEnvelope) {
        val jsonEncoder = encoder as? JsonEncoder
            ?: throw SerializationException("CliOperationEnvelope requires JSON serialization.")
        val element = when (value) {
            is CliOperationEnvelope.Success -> buildJsonObject {
                put("ok", true)
                put("result", value.result)
            }
            is CliOperationEnvelope.Failure -> buildJsonObject {
                put("ok", false)
                put("error", encodeFailureElement(value.error))
            }
        }
        jsonEncoder.encodeJsonElement(element)
    }

    override fun deserialize(decoder: Decoder): CliOperationEnvelope {
        val jsonDecoder = decoder as? JsonDecoder
            ?: throw SerializationException("CliOperationEnvelope requires JSON deserialization.")
        val root = jsonDecoder.decodeJsonElement() as? JsonObject
            ?: throw SerializationException("CLI operation envelope must be a JSON object.")
        val ok = (root["ok"] as? JsonPrimitive)?.takeIf { !it.isString }?.let {
            when (it.content) {
                "true" -> true
                "false" -> false
                else -> null
            }
        } ?: throw SerializationException("CLI operation envelope 'ok' must be a JSON boolean.")
        return if (ok) {
            if (root.size != 2 || "result" !in root) {
                throw SerializationException("Successful CLI operation envelope must contain exactly 'ok' and 'result'.")
            }
            val result = root["result"] as? JsonObject
                ?: throw SerializationException("CLI operation 'result' must be a JSON object.")
            CliOperationEnvelope.Success(result)
        } else {
            if (root.size != 2 || "error" !in root) {
                throw SerializationException("Failed CLI operation envelope must contain exactly 'ok' and 'error'.")
            }
            CliOperationEnvelope.Failure(decodeFailureElement(root.getValue("error")))
        }
    }
}

private val EnvelopeJson: Json = Json {
    encodeDefaults = true
    explicitNulls = false
    ignoreUnknownKeys = false
    isLenient = false
}

private val AllowedFailureKeys: Set<String> = setOf(
    "code", "message", "phase", "outcome",
    "root_agent_id", "agent_id", "parent_agent_id", "details",
)

private val AllowedDetailKeys: Set<String> = setOf("type", "data")

private fun encodeFailureElement(failure: CliOperationFailure): JsonObject = buildJsonObject {
    put("code", failure.code)
    put("message", failure.message)
    put("phase", failure.phase)
    put("outcome", failure.outcome.wireName)
    failure.rootAgentId?.let { put("root_agent_id", it) }
    failure.agentId?.let { put("agent_id", it) }
    failure.parentAgentId?.let { put("parent_agent_id", it) }
    failure.details?.let { details ->
        put("details", buildJsonArray {
            for (detail in details) {
                add(buildJsonObject {
                    put("type", detail.type)
                    put("data", detail.data)
                })
            }
        })
    }
}

private fun decodeFailureStrict(raw: String): CliOperationFailure {
    val members = readStrictObjectMembers(raw, "CLI operation 'error'")
    if (members.keys.any { it !in AllowedFailureKeys }) {
        throw SerializationException("CLI operation 'error' contains unexpected fields.")
    }
    val code = parseNonBlankString(members["code"], "error.code")
    val message = parseNonBlankString(members["message"], "error.message")
    val phase = parseNonBlankString(members["phase"], "error.phase")
    val outcomeRaw = parseNonBlankString(members["outcome"], "error.outcome")
    val outcome = CliOperationOutcome.fromWireNameOrNull(outcomeRaw)
        ?: throw SerializationException("Invalid error.outcome '$outcomeRaw'.")
    val rootAgentId = members["root_agent_id"]?.let { parseAgentId(it, "error.root_agent_id") }
    val agentId = members["agent_id"]?.let { parseAgentId(it, "error.agent_id") }
    val parentAgentId = members["parent_agent_id"]?.let { parseAgentId(it, "error.parent_agent_id") }
    val details = members["details"]?.let { detailsRaw ->
        val items = readStrictArrayElements(detailsRaw, "error.details")
        if (items.isEmpty()) throw SerializationException("error.details must not be empty.")
        items.map { itemRaw ->
            val detailMembers = readStrictObjectMembers(itemRaw, "error.details[]")
            if (detailMembers.size != 2 || !detailMembers.keys.containsAll(AllowedDetailKeys)) {
                throw SerializationException("error.details[] must contain exactly 'type' and 'data'.")
            }
            CliOperationErrorDetail(
                type = parseNonBlankString(detailMembers["type"], "error.details[].type"),
                data = parseJsonObject(detailMembers.getValue("data"), "error.details[].data"),
            )
        }
    }
    return CliOperationFailure(
        code = code,
        message = message,
        phase = phase,
        outcome = outcome,
        rootAgentId = rootAgentId,
        agentId = agentId,
        parentAgentId = parentAgentId,
        details = details,
    )
}

private fun decodeFailureElement(element: JsonElement): CliOperationFailure {
    val obj = element as? JsonObject
        ?: throw SerializationException("CLI operation 'error' must be a JSON object.")
    if (obj.keys.any { it !in AllowedFailureKeys }) {
        throw SerializationException("CLI operation 'error' contains unexpected fields.")
    }
    fun stringField(name: String): String {
        val primitive = obj[name] as? JsonPrimitive
            ?: throw SerializationException("error.$name must be a string.")
        if (!primitive.isString || primitive.content.isBlank()) {
            throw SerializationException("error.$name must be a non-blank string.")
        }
        return primitive.content
    }
    fun agentIdField(name: String): Int? {
        val value = obj[name] ?: return null
        val primitive = value as? JsonPrimitive
            ?: throw SerializationException("error.$name must be a non-negative integer.")
        if (primitive.isString) {
            throw SerializationException("error.$name must be a non-negative integer.")
        }
        return parseAgentId(primitive.content, "error.$name")
    }
    val outcomeRaw = stringField("outcome")
    val outcome = CliOperationOutcome.fromWireNameOrNull(outcomeRaw)
        ?: throw SerializationException("Invalid error.outcome '$outcomeRaw'.")
    val details = obj["details"]?.let { value ->
        val array = value as? JsonArray
            ?: throw SerializationException("error.details must be a non-empty array.")
        if (array.isEmpty()) throw SerializationException("error.details must not be empty.")
        array.map { item ->
            val detail = item as? JsonObject
                ?: throw SerializationException("error.details[] must be a JSON object.")
            if (detail.size != 2 || !detail.keys.containsAll(AllowedDetailKeys)) {
                throw SerializationException("error.details[] must contain exactly 'type' and 'data'.")
            }
            val type = (detail["type"] as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() }?.content
                ?: throw SerializationException("error.details[].type must be a non-blank string.")
            val data = detail["data"] as? JsonObject
                ?: throw SerializationException("error.details[].data must be a JSON object.")
            CliOperationErrorDetail(type = type, data = data)
        }
    }
    return CliOperationFailure(
        code = stringField("code"),
        message = stringField("message"),
        phase = stringField("phase"),
        outcome = outcome,
        rootAgentId = agentIdField("root_agent_id"),
        agentId = agentIdField("agent_id"),
        parentAgentId = agentIdField("parent_agent_id"),
        details = details,
    )
}

private fun parseNonBlankString(raw: String?, field: String): String {
    if (raw == null || !raw.startsWith('"')) {
        throw SerializationException("$field must be a JSON string.")
    }
    val decoded = EnvelopeJson.decodeFromString(String.serializer(), raw)
    if (decoded.isBlank()) throw SerializationException("$field must not be blank.")
    return decoded
}

private fun parseAgentId(raw: String, field: String): Int {
    val canonical = raw.isNotEmpty() && (raw == "0" || (raw[0] in '1'..'9' && raw.all { it in '0'..'9' }))
    if (!canonical) throw SerializationException("$field must be a non-negative integer.")
    return raw.toIntOrNull() ?: throw SerializationException("$field overflows Int.")
}

private fun parseJsonObject(raw: String, label: String): JsonObject {
    val element = EnvelopeJson.parseToJsonElement(raw)
    return element as? JsonObject ?: throw SerializationException("$label must be a JSON object.")
}

private fun readStrictObjectMembers(text: String, label: String): Map<String, String> {
    var index = skipJsonWhitespace(text, 0)
    if (index >= text.length || text[index] != '{') {
        throw SerializationException("$label must be a JSON object.")
    }
    index = skipJsonWhitespace(text, index + 1)
    val members = linkedMapOf<String, String>()
    if (index < text.length && text[index] == '}') {
        if (skipJsonWhitespace(text, index + 1) != text.length) {
            throw SerializationException("Unexpected trailing data after $label.")
        }
        return members
    }
    while (true) {
        if (index >= text.length || text[index] != '"') {
            throw SerializationException("Expected member name string in $label.")
        }
        val keyEnd = readJsonStringTokenEnd(text, index, label)
        val key = EnvelopeJson.decodeFromString(String.serializer(), text.substring(index, keyEnd))
        if (key in members) throw SerializationException("Duplicate member '$key' in $label.")
        index = skipJsonWhitespace(text, keyEnd)
        if (index >= text.length || text[index] != ':') {
            throw SerializationException("Expected ':' after member name in $label.")
        }
        val valueStart = skipJsonWhitespace(text, index + 1)
        val valueEnd = readJsonValueTokenEnd(text, valueStart, label)
        members[key] = text.substring(valueStart, valueEnd)
        index = skipJsonWhitespace(text, valueEnd)
        if (index >= text.length) throw SerializationException("Unterminated $label.")
        when (text[index]) {
            ',' -> index = skipJsonWhitespace(text, index + 1)
            '}' -> {
                if (skipJsonWhitespace(text, index + 1) != text.length) {
                    throw SerializationException("Unexpected trailing data after $label.")
                }
                return members
            }
            else -> throw SerializationException("Expected ',' or '}' in $label.")
        }
    }
}

private fun readStrictArrayElements(text: String, label: String): List<String> {
    var index = skipJsonWhitespace(text, 0)
    if (index >= text.length || text[index] != '[') {
        throw SerializationException("$label must be a JSON array.")
    }
    index = skipJsonWhitespace(text, index + 1)
    val items = mutableListOf<String>()
    if (index < text.length && text[index] == ']') {
        if (skipJsonWhitespace(text, index + 1) != text.length) {
            throw SerializationException("Unexpected trailing data after $label.")
        }
        return items
    }
    while (true) {
        val valueStart = index
        val valueEnd = readJsonValueTokenEnd(text, valueStart, label)
        items += text.substring(valueStart, valueEnd)
        index = skipJsonWhitespace(text, valueEnd)
        if (index >= text.length) throw SerializationException("Unterminated $label.")
        when (text[index]) {
            ',' -> index = skipJsonWhitespace(text, index + 1)
            ']' -> {
                if (skipJsonWhitespace(text, index + 1) != text.length) {
                    throw SerializationException("Unexpected trailing data after $label.")
                }
                return items
            }
            else -> throw SerializationException("Expected ',' or ']' in $label.")
        }
    }
}

private fun skipJsonWhitespace(text: String, start: Int): Int {
    var index = start
    while (index < text.length) {
        when (text[index]) {
            ' ', '\t', '\n', '\r' -> index++
            else -> return index
        }
    }
    return index
}

private fun readJsonStringTokenEnd(text: String, start: Int, label: String): Int {
    var index = start + 1
    var escaped = false
    while (index < text.length) {
        val ch = text[index++]
        if (escaped) {
            escaped = false
        } else {
            when (ch) {
                '\\' -> escaped = true
                '"' -> return index
                else -> if (ch < ' ') throw SerializationException("Unescaped control character in $label.")
            }
        }
    }
    throw SerializationException("Unterminated string in $label.")
}

private fun readJsonValueTokenEnd(text: String, start: Int, label: String): Int {
    if (start >= text.length) throw SerializationException("Unexpected end of $label.")
    return when (text[start]) {
        '"' -> readJsonStringTokenEnd(text, start, label)
        '{', '[' -> {
            val expectedClosers = ArrayDeque<Char>()
            expectedClosers.addLast(if (text[start] == '{') '}' else ']')
            var index = start + 1
            while (index < text.length) {
                when (val ch = text[index]) {
                    '"' -> index = readJsonStringTokenEnd(text, index, label)
                    '{' -> {
                        expectedClosers.addLast('}')
                        index++
                    }
                    '[' -> {
                        expectedClosers.addLast(']')
                        index++
                    }
                    '}', ']' -> {
                        if (expectedClosers.isEmpty() || expectedClosers.removeLast() != ch) {
                            throw SerializationException("Mismatched delimiter in $label.")
                        }
                        index++
                        if (expectedClosers.isEmpty()) return index
                    }
                    else -> index++
                }
            }
            throw SerializationException("Unterminated value in $label.")
        }
        else -> {
            var index = start
            while (index < text.length && text[index] !in " \t\n\r,}]") {
                index++
            }
            if (index == start) throw SerializationException("Expected JSON value in $label.")
            index
        }
    }
}
