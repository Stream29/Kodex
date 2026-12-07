@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.backend.http

import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.SerializationException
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
import kotlin.io.encoding.Base64

private val valueJson = Json {
    encodeDefaults = true
    explicitNulls = true
    ignoreUnknownKeys = false
    isLenient = false
    coerceInputValues = false
}

public actual object BusinessJson {
    public actual fun <T> encode(serializer: SerializationStrategy<T>, value: T): String = wireValue {
        renderBusinessTree(encodeToElement(serializer, value)).also { readBusinessJson(it) }
    }

    public actual fun <T> encodeToElement(serializer: SerializationStrategy<T>, value: T): JsonElement = wireValue {
        val tree = valueJson.encodeBusinessTree(serializer, value)
        toWire(tree, serializer.descriptor, writing = true)
    }

    public actual fun <T> decode(deserializer: DeserializationStrategy<T>, text: String): T = wireValue {
        val tree = readBusinessJson(text)
        decodeFromElement(deserializer, tree)
    }

    public actual fun <T> decodeFromElement(deserializer: DeserializationStrategy<T>, element: JsonElement): T = wireValue {
        valueJson.decodeFromJsonElement(deserializer, toWire(element, deserializer.descriptor, writing = false))
    }

    public actual fun <T> decode(deserializer: DeserializationStrategy<T>, bytes: ByteArray): T =
        decode(deserializer, wireValue { bytes.decodeToString(throwOnInvalidSequence = true) })
}

private inline fun <T> wireValue(block: () -> T): T = try {
    block()
} catch (_: IllegalArgumentException) {
    // kotlinx.serialization and model constructors can include secrets in their messages.
    throw SerializationException("Invalid business wire value")
} catch (_: kotlin.text.CharacterCodingException) {
    throw SerializationException("Invalid business wire Unicode")
}

private fun requireWire(condition: Boolean) {
    if (!condition) throw SerializationException("Invalid business wire value")
}

/**
 * Use existing JSON serializers for field names, defaults and domain constructors. Project only
 * declared primitive wire shapes (no key-name or arbitrary JSON transformations). A provider
 * JSON serializer's opaque subtree is deliberately not traversed by this transform.
 */
private fun toWire(value: JsonElement, shape: SerialDescriptor, writing: Boolean, mapKey: Boolean = false): JsonElement {
    if (value === JsonNull) {
        // JsonElement models themselves allow JSON null without a nullable Kotlin type.
        requireWire(shape.isNullable || shape.serialName == "kotlinx.serialization.json.JsonElement")
        return value
    }
    val name = shape.serialName.removeSuffix("?")
    if (name.startsWith("kotlinx.serialization.json.")) return value
    if (name == "kotlin.ULong" || shape.kind == PrimitiveKind.LONG) {
        val token = primitive(value)
        requireWire(if (writing) token.isString == mapKey else token.isString)
        requireWire(
            if (name == "kotlin.ULong") BusinessDecimal.ulongOrNull(token.content) != null
            else BusinessDecimal.longOrNull(token.content) != null,
        )
        return if (writing || mapKey) JsonPrimitive(token.content) else JsonUnquotedLiteral(token.content)
    }
    if (name == "kotlin.ByteArray") {
        return if (writing) {
            val bytes = array(value).map {
                primitive(it).content.toByteOrNull() ?: throw SerializationException("Invalid binary field")
            }.toByteArray()
            JsonPrimitive(Base64.encode(bytes))
        } else {
            val token = primitive(value)
            requireWire(token.isString)
            val bytes = Base64.decode(token.content)
            requireWire(Base64.encode(bytes) == token.content)
            JsonArray(bytes.map(::JsonPrimitive))
        }
    }
    if (name == "kotlin.UInt" || name == "kotlin.UShort" || name == "kotlin.UByte") {
        val token = numericToken(value, mapKey)
        val unsigned = BusinessDecimal.uintOrNull(token)
        requireWire(unsigned != null && when (name) {
            "kotlin.UShort" -> unsigned <= UShort.MAX_VALUE.toUInt()
            "kotlin.UByte" -> unsigned <= UByte.MAX_VALUE.toUInt()
            else -> true
        })
        return value
    }
    if (shape.isInline) {
        val projected = toWire(value, shape.getElementDescriptor(0), writing, mapKey)
        if (name.endsWith(".AgentId") || name.endsWith(".AskId")) {
            requireWire(primitive(projected).content.toIntOrNull()?.let { it >= 0 } == true)
        }
        return projected
    }
    when (shape.kind) {
        PrimitiveKind.BYTE -> requireWire(BusinessDecimal.intOrNull(numericToken(value, mapKey))?.let { it in -128..127 } == true)
        PrimitiveKind.SHORT -> requireWire(BusinessDecimal.intOrNull(numericToken(value, mapKey))?.let { it in -32768..32767 } == true)
        PrimitiveKind.INT -> requireWire(BusinessDecimal.intOrNull(numericToken(value, mapKey)) != null)
        PrimitiveKind.FLOAT, PrimitiveKind.DOUBLE -> {
            val token = numericToken(value, mapKey)
            requireWire(if (shape.kind == PrimitiveKind.FLOAT) token.toFloatOrNull()?.isFinite() == true
            else token.toDoubleOrNull()?.isFinite() == true)
        }
        PrimitiveKind.STRING, PrimitiveKind.CHAR, SerialKind.ENUM -> requireWire(primitive(value).isString)
        PrimitiveKind.BOOLEAN -> requireWire(numericToken(value, mapKey).let { it == "true" || it == "false" })
        StructureKind.LIST -> return JsonArray(array(value).map { toWire(it, shape.getElementDescriptor(0), writing) })
        StructureKind.MAP -> return JsonObject(obj(value).entries.associate { (key, element) ->
            primitive(toWire(JsonPrimitive(key), shape.getElementDescriptor(0), writing, mapKey = true)).content to
                toWire(element, shape.getElementDescriptor(1), writing)
        })
        PolymorphicKind.SEALED -> {
            val tag = shape.annotations.filterIsInstance<JsonClassDiscriminator>().firstOrNull()?.discriminator ?: "type"
            val fields = obj(value)
            val discriminator = fields[tag]?.let(::primitive)
            if (discriminator != null) requireWire(discriminator.isString)
            val variants = shape.getElementDescriptor(1)
            val index = discriminator?.let { variants.getElementIndex(it.content) } ?: -1
            if (index >= 0) return record(fields, variants.getElementDescriptor(index), writing, tag)
            // Some existing provider serializers accept unknown/custom variants. In those cases
            // the delegate owns the opaque JSON and the provider's discriminator mapping.
        }
        StructureKind.CLASS, StructureKind.OBJECT -> return record(obj(value), shape, writing, null)
        else -> Unit
    }
    return value
}

private fun record(fields: JsonObject, descriptor: SerialDescriptor, writing: Boolean, tag: String?): JsonObject =
    JsonObject(fields.mapValues { (name, element) ->
        val index = descriptor.getElementIndex(name)
        if (name == tag || index < 0) element else toWire(element, descriptor.getElementDescriptor(index), writing)
        // Let the original strict decoder reject unknown keys and fill only its declared defaults.
    })

private fun primitive(value: JsonElement): JsonPrimitive =
    value as? JsonPrimitive ?: throw SerializationException("Expected JSON scalar")

private fun obj(value: JsonElement): JsonObject =
    value as? JsonObject ?: throw SerializationException("Expected JSON object")

private fun array(value: JsonElement): JsonArray =
    value as? JsonArray ?: throw SerializationException("Expected JSON array")

private fun numericToken(value: JsonElement, mapKey: Boolean): String =
    primitive(value).also { requireWire(it.isString == mapKey) }.content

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

public actual fun isBusinessOpaqueReference(text: String): Boolean =
    text.length == 22 && text.last() in "AQgw" &&
        text.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_' }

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
    ): BusinessSseFrame<T>? = wireValue {
        val text = frame.decodeToString(throwOnInvalidSequence = true)
        if (text == BusinessSseKeepalive) return@wireValue null
        requireWire(text.endsWith("\n\n"))
        val lines = text.dropLast(2).split('\n')
        requireWire(lines.size == 2 && lines[1].startsWith("data: ") && '\r' !in text)
        val json = lines[1].removePrefix("data: ")
        when (lines[0]) {
            "event: error" -> BusinessSseFrame.Error(BusinessJson.decode(BusinessError.serializer(), json))
            "event: ${expected.wireName}" -> BusinessSseFrame.Value(BusinessJson.decode(deserializer, json))
            else -> throw SerializationException("Unexpected SSE event")
        }
    }
}
