@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class, kotlinx.serialization.InternalSerializationApi::class)

package io.github.stream29.kodex.backend.http

import kotlinx.serialization.SerializationException
import kotlinx.serialization.SerializationStrategy
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.CompositeEncoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.findPolymorphicSerializer
import kotlinx.serialization.internal.AbstractPolymorphicSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonClassDiscriminator
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonUnquotedLiteral

private const val OPAQUE_SENTINEL_PREFIX: String = "\u0000kodex_opaque:"

/** Kotlinx Json's JsonLiteral serializer otherwise converts opaque numbers through Long/Double. */
internal fun <T> Json.encodeBusinessTree(serializer: SerializationStrategy<T>, value: T): JsonElement {
    if (value is JsonElement && serializer.descriptor.serialName.startsWith("kotlinx.serialization.json.")) {
        return keepLexemes(value)
    }
    val opaque = mutableListOf<JsonElement>()
    val encoded = encodeToJsonElement(ExactJsonStrategy(serializer, opaque), value)
    if (opaque.isEmpty()) return encoded
    return restoreOpaque(encoded, opaque)
}

private val keepLexemes = DeepRecursiveFunction<JsonElement, JsonElement> { element ->
    when (element) {
        JsonNull -> JsonNull
        is JsonObject -> JsonObject(element.mapValues { callRecursive(it.value) })
        is JsonArray -> JsonArray(element.map { callRecursive(it) })
        is JsonPrimitive -> if (element.isString) element else JsonUnquotedLiteral(element.content)
    }
}

private fun restoreOpaque(root: JsonElement, opaque: List<JsonElement>): JsonElement {
    val restore = DeepRecursiveFunction<JsonElement, JsonElement> { element ->
        when (element) {
            JsonNull -> JsonNull
            is JsonObject -> JsonObject(element.mapValues { callRecursive(it.value) })
            is JsonArray -> JsonArray(element.map { callRecursive(it) })
            is JsonPrimitive -> if (!element.isString && element.content.startsWith(OPAQUE_SENTINEL_PREFIX)) {
                val index = element.content.removePrefix(OPAQUE_SENTINEL_PREFIX).toInt()
                keepLexemes.callRecursive(opaque[index])
            } else {
                element
            }
        }
    }
    return restore(root)
}

private fun stashOpaque(encoder: JsonEncoder, element: JsonElement, opaque: MutableList<JsonElement>) {
    val rawEncoder = if (encoder is ExactJsonEncoder) encoder.delegate else encoder
    if (element === JsonNull) {
        rawEncoder.encodeJsonElement(JsonNull)
    } else {
        val index = opaque.size
        opaque.add(element)
        rawEncoder.encodeJsonElement(JsonUnquotedLiteral("$OPAQUE_SENTINEL_PREFIX$index"))
    }
}

private class ExactJsonStrategy<T>(
    private val strategy: SerializationStrategy<T>,
    private val opaque: MutableList<JsonElement>,
) : SerializationStrategy<T> {
    override val descriptor: SerialDescriptor get() = strategy.descriptor

    override fun serialize(encoder: Encoder, value: T) {
        val jsonEncoder = encoder as JsonEncoder
        when {
            value is JsonElement && descriptor.serialName.startsWith("kotlinx.serialization.json.") ->
                stashOpaque(jsonEncoder, value, opaque)
            strategy is AbstractPolymorphicSerializer<*> && value != null -> {
                // The wrapper is no longer a stock Kotlinx polymorphic serializer, so preserve
                // its subtype serializer and JSON discriminator explicitly.
                @Suppress("UNCHECKED_CAST")
                val subtype = (strategy as AbstractPolymorphicSerializer<Any>).findPolymorphicSerializer(encoder, value)
                val fields = jsonEncoder.json.encodeBusinessTree(subtype, value) as? JsonObject
                    ?: throw SerializationException("Expected business subtype object")
                val tag = descriptor.annotations.filterIsInstance<JsonClassDiscriminator>().firstOrNull()?.discriminator
                    ?: jsonEncoder.json.configuration.classDiscriminator
                if (tag in fields) throw SerializationException("Conflicting business discriminator")
                // Subtype fields were already encoded by the same wrapped serializer.
                stashOpaque(jsonEncoder, JsonObject(mapOf(tag to JsonPrimitive(subtype.descriptor.serialName)) + fields), opaque)
            }
            else -> strategy.serialize(ExactJsonEncoder(jsonEncoder, opaque), value)
        }
    }
}

@OptIn(kotlinx.serialization.SealedSerializationApi::class)
private class ExactJsonEncoder(
    val delegate: JsonEncoder,
    private val opaque: MutableList<JsonElement>,
) : JsonEncoder by delegate {
    override fun beginStructure(descriptor: SerialDescriptor): CompositeEncoder =
        ExactJsonComposite(delegate.beginStructure(descriptor), opaque)

    override fun beginCollection(descriptor: SerialDescriptor, collectionSize: Int): CompositeEncoder =
        ExactJsonComposite(delegate.beginCollection(descriptor, collectionSize), opaque)

    override fun encodeJsonElement(element: JsonElement) = stashOpaque(delegate, element, opaque)

    override fun <T> encodeSerializableValue(serializer: SerializationStrategy<T>, value: T) =
        delegate.encodeSerializableValue(ExactJsonStrategy(serializer, opaque), value)
}

private class ExactJsonComposite(
    private val delegate: CompositeEncoder,
    private val opaque: MutableList<JsonElement>,
) : CompositeEncoder by delegate {
    override fun <T> encodeSerializableElement(
        descriptor: SerialDescriptor, index: Int, serializer: SerializationStrategy<T>, value: T,
    ) = delegate.encodeSerializableElement(descriptor, index, ExactJsonStrategy(serializer, opaque), value)

    override fun <T : Any> encodeNullableSerializableElement(
        descriptor: SerialDescriptor, index: Int, serializer: SerializationStrategy<T>, value: T?,
    ) = delegate.encodeNullableSerializableElement(descriptor, index, ExactJsonStrategy(serializer, opaque), value)
}
