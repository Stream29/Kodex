@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.backend.http

import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.MissingFieldException
import kotlinx.serialization.SerializationStrategy
import kotlinx.serialization.descriptors.PolymorphicKind
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.SerialKind
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonClassDiscriminator
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonUnquotedLiteral
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.io.encoding.Base64

private val valueJson = Json {
    encodeDefaults = true
    explicitNulls = true
    ignoreUnknownKeys = false
    isLenient = false
    coerceInputValues = false
}

public actual object BusinessJson {
    public actual fun <T> encode(serializer: SerializationStrategy<T>, value: T): String {
        val tree = try {
            valueJson.encodeBusinessTree(serializer, value)
        } catch (failure: IllegalArgumentException) {
            if (failure is BusinessWireException) throw failure
            invalidBusinessWire("serialization", "Could not serialize the declared wire type", "$")
        }
        return renderBusinessTree(toWire(tree, serializer.descriptor, writing = true, field = "$"))
    }

    public actual fun <T> decode(deserializer: DeserializationStrategy<T>, text: String): T {
        val element = readBusinessJson(text)
        val shape = deserializer.descriptor
        val normalized = toWire(element, shape, writing = false, field = "$")
        return try {
            valueJson.decodeFromJsonElement(deserializer, normalized)
        } catch (failure: MissingFieldException) {
            // Only print a schema-owned name, not text supplied by a model constructor.
            val index = if (shape.kind == StructureKind.CLASS && normalized is JsonObject) {
                failure.missingFields.firstNotNullOfOrNull { name ->
                    shape.getElementIndex(name).takeIf { it >= 0 && !shape.isElementOptional(it) && name !in normalized }
                }
            } else null
            invalidBusinessWire(
                "missing_field", "Missing required field", index?.let { "$.${shape.getElementName(it)}" },
                expected = index?.let { shape.getElementDescriptor(it).serialName },
            )
        } catch (failure: IllegalArgumentException) {
            if (failure is BusinessWireException) throw failure
            // kotlinx.serialization and domain constructors can put the input in their messages.
            invalidBusinessWire("deserialization", "Deserializer rejected the wire value", "$", expected = shape.serialName)
        }
    }

    public actual fun <T> decode(deserializer: DeserializationStrategy<T>, bytes: ByteArray): T =
        decode(deserializer, decodeWireUtf8(bytes))

    public actual fun stringPrefix(text: String, start: Int, byteBudget: Long): BusinessStringPrefix {
        require(start in 0..text.length) { "UTF-16 offset out of range" }
        val splitsSurrogatePair = start > 0 && start < text.length &&
            text[start - 1] in '\uD800'..'\uDBFF' && text[start] in '\uDC00'..'\uDFFF'
        require(!splitsSurrogatePair) { "UTF-16 offset must be on a Unicode scalar boundary" }
        var end = start
        var bytes = 0L
        while (end < text.length) {
            val next = businessJsonScalarEnd(text, end)
            val encodedBytes = businessJsonScalarEncodedBytes(text, end, next)
            if (encodedBytes.toLong() > byteBudget - bytes) break
            bytes += encodedBytes
            end = next
        }
        return BusinessStringPrefix(end, bytes)
    }
}

private data class CauseFact(
    val type: kotlin.reflect.KClass<out Throwable>,
    val message: String?,
    val details: String?,
)

private data class UnaryFailureKey(
    val route: String,
    val target: List<String?>,
    val outcome: kotlin.reflect.KClass<out BusinessCallFailure>,
    val code: BusinessErrorCode?,
    val effect: BusinessEffect?,
    val details: String?,
    val rejection: String?,
    val status: Int?,
    val mediaType: String?,
    val sample: String?,
    val causes: List<CauseFact>,
) : BusinessFailureKey

private fun Throwable?.causeFacts(): List<CauseFact>? {
    val chain = mutableListOf<Throwable>()
    var node = this
    while (node != null) {
        val current = node
        if (current is BusinessCallException || current.suppressedExceptions.isNotEmpty() ||
            chain.any { it === current }
        ) return null
        chain += current
        node = current.cause
    }
    return chain.map { error ->
        CauseFact(error::class, error.message, (error as? BusinessWireException)?.details?.let {
            renderBusinessTree(it, sortMembers = true)
        })
    }
}

public actual fun unaryBusinessCallException(
    failure: BusinessCallFailure,
    routeId: String,
    target: List<String?>,
    cause: Throwable?,
    detail: String?,
    reportedError: BusinessError?,
    originalCause: Throwable?,
    rejection: String?,
    status: Int?,
    mediaType: String?,
    sample: String?,
): BusinessCallException {
    val key = if (target.isEmpty() || (status != null && (mediaType == null || sample == null)) ||
        (reportedError == null && rejection == null && originalCause == null)
    ) null else originalCause.causeFacts()?.let { causes ->
        UnaryFailureKey(
            routeId, target.toList(), failure::class, reportedError?.code, reportedError?.effect,
            reportedError?.details?.let { renderBusinessTree(it, sortMembers = true) },
            rejection, status, mediaType, sample, causes,
        )
    }
    return BusinessCallException(failure, routeId, detail, cause, reportedError, key)
}

public actual fun formatBusinessCallFailureMessage(
    failure: BusinessCallFailure,
    routeId: String?,
    detail: String?,
    cause: Throwable?,
): String = buildString {
    if (routeId != null) append("[$routeId] ")
    when (failure) {
        is BusinessCallFailure.Reported -> {
            val error = failure.error
            append("HTTP ${error.code.status} ${error.code}")
            error.effect?.let { append(" effect=$it") }
            error.details?.let { append(" details=").append(renderBusinessTree(it)) }
            if (error.requestId.isNotEmpty()) append(" requestId=${error.requestId}")
        }
        BusinessCallFailure.NotSent -> append("Request not sent")
        BusinessCallFailure.Unconfirmed -> append("Request outcome unconfirmed")
        BusinessCallFailure.Transient -> append("Transient failure")
    }
    if (!detail.isNullOrBlank()) append(": $detail")
    var next = cause
    val seen = mutableListOf<Throwable>()
    while (next != null) {
        val current = next
        if (seen.any { it === current }) break
        val diagnostic = current::class.simpleName.orEmpty().ifEmpty { "Throwable" } +
            (current.message?.let { ": $it" } ?: "")
        if (seen.none { it.message?.contains(diagnostic) == true }) {
            append(if (seen.isEmpty() && detail.isNullOrBlank()) ": " else "; caused by ").append(diagnostic)
        }
        seen += current
        next = current.cause
    }
}

private fun decodeWireUtf8(bytes: ByteArray): String = try {
    bytes.decodeToString(throwOnInvalidSequence = true)
} catch (_: CharacterCodingException) {
    invalidBusinessWire("invalid_unicode", "Invalid wire Unicode", expected = "UTF-8")
}

internal fun invalidBusinessWire(
    category: String, message: String, field: String? = null, offset: Int? = null, expected: String? = null,
): Nothing {
    val diagnostic = buildString {
        append(message)
        if (field != null) append(" at ").append(field)
        if (offset != null) append(" at UTF-16 offset ").append(offset)
        if (expected != null) append(" (expected ").append(expected).append(')')
    }
    throw BusinessWireException(diagnostic, buildJsonObject {
        put("category", category)
        put("message", diagnostic)
        if (field != null) put("field", field)
        if (offset != null) put("offset", offset)
        if (expected != null) put("expected", expected)
    })
}

private fun invalidField(field: String, expected: String): Nothing =
    invalidBusinessWire("field_validation", "Invalid wire field", field, expected = expected)

private fun requireField(condition: Boolean, field: String, expected: String) {
    if (!condition) invalidField(field, expected)
}

private fun childField(field: String, suffix: String): String =
    if (field.endsWith("…")) field else (field + suffix).let { if (it.length <= 256) it else it.take(256) + "…" }

/**
 * Use existing JSON serializers for field names, defaults and domain constructors. Project only
 * declared primitive wire shapes (no key-name or arbitrary JSON transformations). A provider
 * JSON serializer's opaque subtree is deliberately not traversed by this transform.
 */
private fun toWire(
    value: JsonElement, shape: SerialDescriptor, writing: Boolean, field: String, mapKey: Boolean = false,
): JsonElement {
    if (value === JsonNull) {
        // JsonElement models themselves allow JSON null without a nullable Kotlin type.
        requireField(shape.isNullable || shape.serialName == "kotlinx.serialization.json.JsonElement", field, shape.serialName)
        return value
    }
    val name = shape.serialName.removeSuffix("?")
    if (name.startsWith("kotlinx.serialization.json.")) {
        return if (writing) validateBusinessElement(value, field) else value
    }
    if (name == "kotlin.ULong" || shape.kind == PrimitiveKind.LONG) {
        val expected = if (writing && !mapKey) "$name decimal number" else "$name decimal string"
        val token = primitive(value, field, expected)
        requireField(token.isString == (!writing || mapKey), field, expected)
        val canonical = if (name == "kotlin.ULong") BusinessDecimal.ulongOrNull(token.content) != null
            else BusinessDecimal.longOrNull(token.content) != null
        requireField(canonical, field, expected)
        return if (writing || mapKey) JsonPrimitive(token.content) else JsonUnquotedLiteral(token.content)
    }
    if (name == "kotlin.ByteArray") {
        return if (writing) {
            val bytes = array(value, field).mapIndexed { index, child ->
                val item = childField(field, "[$index]")
                primitive(child, item, "byte").content.toByteOrNull() ?: invalidField(item, "byte")
            }.toByteArray()
            JsonPrimitive(Base64.encode(bytes))
        } else {
            val expected = "canonical padded Base64 string"
            val token = primitive(value, field, expected)
            requireField(token.isString, field, expected)
            val bytes = try {
                Base64.decode(token.content)
            } catch (_: IllegalArgumentException) {
                invalidField(field, expected)
            }
            requireField(Base64.encode(bytes) == token.content, field, expected)
            JsonArray(bytes.map(::JsonPrimitive))
        }
    }
    if (name == "kotlin.UInt" || name == "kotlin.UShort" || name == "kotlin.UByte") {
        val token = numericToken(value, mapKey, field, name)
        val unsigned = BusinessDecimal.uintOrNull(token)
        requireField(unsigned != null && when (name) {
            "kotlin.UShort" -> unsigned <= UShort.MAX_VALUE.toUInt()
            "kotlin.UByte" -> unsigned <= UByte.MAX_VALUE.toUInt()
            else -> true
        }, field, name)
        return value
    }
    if (shape.isInline) {
        val projected = toWire(value, shape.getElementDescriptor(0), writing, field, mapKey)
        if (name.endsWith(".AgentId")) {
            val expected = "non-negative integer"
            requireField(primitive(projected, field, expected).content.toIntOrNull()?.let { it >= 0 } == true, field, expected)
        } else if (name.endsWith(".AskId")) {
            val expected = "non-negative 64-bit integer"
            requireField(primitive(projected, field, expected).content.toLongOrNull()?.let { it >= 0L } == true, field, expected)
        }
        return projected
    }
    when (shape.kind) {
        PrimitiveKind.BYTE, PrimitiveKind.SHORT, PrimitiveKind.INT -> {
            val integer = BusinessDecimal.intOrNull(numericToken(value, mapKey, field, name))
            requireField(integer != null && when (shape.kind) {
                PrimitiveKind.BYTE -> integer in -128..127
                PrimitiveKind.SHORT -> integer in -32768..32767
                else -> true
            }, field, name)
        }
        PrimitiveKind.FLOAT, PrimitiveKind.DOUBLE -> {
            val token = numericToken(value, mapKey, field, name)
            requireField(if (shape.kind == PrimitiveKind.FLOAT) token.toFloatOrNull()?.isFinite() == true
            else token.toDoubleOrNull()?.isFinite() == true, field, "finite $name")
        }
        PrimitiveKind.STRING, PrimitiveKind.CHAR, SerialKind.ENUM -> {
            val token = primitive(value, field, name)
            requireField(token.isString, field, name)
            if (writing) validateBusinessString(token.content, field)
        }
        PrimitiveKind.BOOLEAN ->
            requireField(numericToken(value, mapKey, field, name).let { it == "true" || it == "false" }, field, name)
        StructureKind.LIST -> return JsonArray(array(value, field).mapIndexed { index, child ->
            toWire(child, shape.getElementDescriptor(0), writing, childField(field, "[$index]"))
        })
        StructureKind.MAP -> {
            // Map keys are input values, not schema field names.
            val entry = childField(field, "[*]")
            return JsonObject(obj(value, field).entries.associate { (key, element) ->
                val keyField = childField(entry, ".key")
                val projected = toWire(JsonPrimitive(key), shape.getElementDescriptor(0), writing, keyField, mapKey = true)
                val keyText = primitive(projected, keyField, "object member name").content
                if (writing) validateBusinessString(keyText, keyField)
                keyText to toWire(element, shape.getElementDescriptor(1), writing, entry)
            })
        }
        PolymorphicKind.SEALED -> {
            val tag = shape.annotations.filterIsInstance<JsonClassDiscriminator>().firstOrNull()?.discriminator ?: "type"
            val fields = obj(value, field)
            val tagField = childField(field, ".$tag")
            val discriminator = fields[tag]?.let { primitive(it, tagField, "string discriminator") }
            if (discriminator != null) requireField(discriminator.isString, tagField, "string discriminator")
            val variants = shape.getElementDescriptor(1)
            val index = discriminator?.let { variants.getElementIndex(it.content) } ?: -1
            if (index >= 0) return record(fields, variants.getElementDescriptor(index), writing, field, tag)
            // Some existing provider serializers accept unknown/custom variants. In those cases
            // the delegate owns the opaque JSON and the provider's discriminator mapping.
            if (writing) return validateBusinessElement(fields, field)
        }
        StructureKind.CLASS, StructureKind.OBJECT -> return record(obj(value, field), shape, writing, field, null)
        else -> if (writing) return validateBusinessElement(value, field)
    }
    return value
}

private fun record(fields: JsonObject, descriptor: SerialDescriptor, writing: Boolean, field: String, tag: String?): JsonObject =
    JsonObject(fields.mapValues { (name, element) ->
        val index = descriptor.getElementIndex(name)
        when {
            name == tag -> element
            index < 0 -> if (writing) validateBusinessElement(element, field) else element
            else -> toWire(element, descriptor.getElementDescriptor(index), writing, childField(field, ".${descriptor.getElementName(index)}"))
        }
        // Let the original strict decoder reject unknown keys and fill only its declared defaults.
    })

private fun primitive(value: JsonElement, field: String, expected: String): JsonPrimitive =
    value as? JsonPrimitive ?: invalidField(field, expected)

private fun obj(value: JsonElement, field: String): JsonObject =
    value as? JsonObject ?: invalidField(field, "object")

private fun array(value: JsonElement, field: String): JsonArray =
    value as? JsonArray ?: invalidField(field, "array")

private fun numericToken(value: JsonElement, mapKey: Boolean, field: String, expected: String): String =
    primitive(value, field, expected).also { requireField(it.isString == mapKey, field, expected) }.content

public actual object BusinessDecimal {
    public actual fun intOrNull(text: String): Int? = text.takeIf { decimal(it, true) }?.toIntOrNull()
    public actual fun uintOrNull(text: String): UInt? = text.takeIf { decimal(it, false) }?.toUIntOrNull()
    public actual fun longOrNull(text: String): Long? = text.takeIf { decimal(it, true) }?.toLongOrNull()
    public actual fun ulongOrNull(text: String): ULong? = text.takeIf { decimal(it, false) }?.toULongOrNull()
}

private fun decimal(text: String, signed: Boolean): Boolean {
    if (text == "0") return true
    val start = if (signed && text.startsWith('-')) 1 else 0
    return text.length > start && text[start] in '1'..'9' && (start + 1 until text.length).all { text[it] in '0'..'9' }
}

public actual object BusinessUtf8 {
    public actual fun byteCount(text: String): UInt {
        try {
            return text.encodeToByteArray(throwOnInvalidSequence = true).size.toUInt()
        } catch (_: kotlin.text.CharacterCodingException) {
            throw IllegalArgumentException("Invalid Unicode text")
        }
    }

    public actual fun advance(offset: UInt, text: String): UInt {
        val length = byteCount(text)
        require(length <= UInt.MAX_VALUE - offset) { "UTF-8 position overflow" }
        return offset + length
    }

    public actual fun isBoundary(utf8: ByteArray, offset: UInt): Boolean =
        offset <= utf8.size.toUInt() &&
            (offset == utf8.size.toUInt() || (utf8[offset.toInt()].toInt() and 0xc0) != 0x80)
}

public actual object BusinessSse {
    public actual fun <T> frame(event: BusinessSseEvent, serializer: SerializationStrategy<T>, value: T): String =
        "event: ${event.wireName}\ndata: ${BusinessJson.encode(serializer, value)}\n\n"

    public actual fun <T> decodeFrame(
        frame: ByteArray,
        expected: BusinessSseEvent,
        deserializer: DeserializationStrategy<T>,
    ): BusinessSseFrame<T>? {
        val text = decodeWireUtf8(frame)
        if (text == BusinessSseKeepalive) return null
        if (!text.endsWith("\n\n")) invalidBusinessWire("sse_framing", "Unterminated SSE frame", expected = "blank line")
        val lines = text.dropLast(2).split('\n')
        if (lines.size != 2 || !lines[1].startsWith("data: ") || '\r' in text) {
            invalidBusinessWire("sse_framing", "Invalid SSE event framing", expected = "one event line and one data line")
        }
        val json = lines[1].removePrefix("data: ")
        return when (lines[0]) {
            "event: error" -> BusinessSseFrame.Error(BusinessJson.decode(BusinessError.serializer(), json))
            "event: ${expected.wireName}" -> BusinessSseFrame.Value(BusinessJson.decode(deserializer, json))
            else -> invalidBusinessWire("sse_event", "Unexpected SSE event", expected = "${expected.wireName} or error")
        }
    }
}

public actual fun businessProtocolError(expected: String, headers: List<String>?): BusinessErrorCode? =
    if (expected.isNotBlank() && headers?.singleOrNull() == expected) null else BusinessErrorCode.UPGRADE_REQUIRED

public actual fun environmentTextMime(extension: String): String? = when (extension) {
    "md", "markdown" -> "text/markdown"
    "html", "htm" -> "text/html"
    "svg" -> "image/svg+xml"
    "css" -> "text/css"
    "js", "mjs", "cjs" -> "text/javascript"
    "json" -> "application/json"
    "xml" -> "application/xml"
    "txt" -> "text/plain"
    else -> null
}
