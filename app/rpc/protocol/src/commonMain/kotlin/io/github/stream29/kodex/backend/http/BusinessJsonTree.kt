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

/** Kotlinx Json's JsonLiteral serializer otherwise converts opaque numbers through Long/Double. */
internal fun <T> Json.encodeBusinessTree(serializer: SerializationStrategy<T>, value: T): JsonElement =
    encodeToJsonElement(ExactJsonStrategy(serializer), value)

private val keepLexemes = DeepRecursiveFunction<JsonElement, JsonElement> { element ->
    when (element) {
        JsonNull -> JsonNull
        is JsonObject -> JsonObject(element.mapValues { callRecursive(it.value) })
        is JsonArray -> JsonArray(element.map { callRecursive(it) })
        is JsonPrimitive -> if (element.isString) element else JsonUnquotedLiteral(element.content)
    }
}

private class ExactJsonStrategy<T>(
    private val strategy: SerializationStrategy<T>,
) : SerializationStrategy<T> {
    override val descriptor: SerialDescriptor get() = strategy.descriptor

    override fun serialize(encoder: Encoder, value: T) {
        val jsonEncoder = encoder as JsonEncoder
        when {
            value is JsonElement && descriptor.serialName.startsWith("kotlinx.serialization.json.") ->
                jsonEncoder.encodeJsonElement(if (value === JsonNull) JsonNull else JsonUnquotedLiteral(renderBusinessTree(value)))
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
                jsonEncoder.encodeJsonElement(keepLexemes(JsonObject(mapOf(tag to JsonPrimitive(subtype.descriptor.serialName)) + fields)))
            }
            else -> strategy.serialize(ExactJsonEncoder(jsonEncoder), value)
        }
    }
}

@OptIn(kotlinx.serialization.SealedSerializationApi::class)
private class ExactJsonEncoder(private val delegate: JsonEncoder) : JsonEncoder by delegate {
    override fun beginStructure(descriptor: SerialDescriptor): CompositeEncoder =
        ExactJsonComposite(delegate.beginStructure(descriptor))

    override fun beginCollection(descriptor: SerialDescriptor, collectionSize: Int): CompositeEncoder =
        ExactJsonComposite(delegate.beginCollection(descriptor, collectionSize))

    override fun encodeJsonElement(element: JsonElement) = delegate.encodeJsonElement(keepLexemes(element))

    override fun <T> encodeSerializableValue(serializer: SerializationStrategy<T>, value: T) =
        delegate.encodeSerializableValue(ExactJsonStrategy(serializer), value)
}

private class ExactJsonComposite(private val delegate: CompositeEncoder) : CompositeEncoder by delegate {
    override fun <T> encodeSerializableElement(
        descriptor: SerialDescriptor, index: Int, serializer: SerializationStrategy<T>, value: T,
    ) = delegate.encodeSerializableElement(descriptor, index, ExactJsonStrategy(serializer), value)

    override fun <T : Any> encodeNullableSerializableElement(
        descriptor: SerialDescriptor, index: Int, serializer: SerializationStrategy<T>, value: T?,
    ) = delegate.encodeNullableSerializableElement(descriptor, index, ExactJsonStrategy(serializer), value)
}
