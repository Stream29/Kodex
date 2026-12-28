@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import kotlinx.serialization.KSerializer
import kotlinx.serialization.MissingFieldException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.nullable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.descriptors.element
import kotlinx.serialization.encoding.CompositeDecoder
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.encoding.decodeStructure
import kotlinx.serialization.encoding.encodeStructure

// The retained prefix cannot contain checkpoints. Never resolve AgentCommit.serializer() here:
// its sealed dispatch needs both of these descriptors during initialization.
private val retainedItemsSerializer = ListSerializer(CompactionRetainedItem.serializer())
private val stateSerializer = CompactionWindowState.serializer().nullable

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
internal actual object SummaryPointSerializer : KSerializer<CompactionPoint.Summary> {
    actual override val descriptor: SerialDescriptor = buildClassSerialDescriptor(SummaryTag) {
        element<String>(SummaryField)
        element(RetainedItemsField, retainedItemsSerializer.descriptor, isOptional = true)
        element(CommandIdField, String.serializer().nullable.descriptor, isOptional = true)
        element(WindowStateField, stateSerializer.descriptor, isOptional = true)
    }

    actual override fun serialize(encoder: Encoder, value: CompactionPoint.Summary) {
        encoder.encodeStructure(descriptor) {
            encodeStringElement(descriptor, 0, value.summary)
            if (value.retainedItems.isNotEmpty() || shouldEncodeElementDefault(descriptor, 1)) {
                encodeSerializableElement(descriptor, 1, retainedItemsSerializer, value.retainedItems)
            }
            if (value.commandId != null || shouldEncodeElementDefault(descriptor, 2)) {
                encodeNullableSerializableElement(descriptor, 2, String.serializer(), value.commandId)
            }
            value.windowState?.let { encodeSerializableElement(descriptor, 3, stateSerializer, it) }
        }
    }

    actual override fun deserialize(decoder: Decoder): CompactionPoint.Summary {
        var summary: String? = null
        var retainedItems = emptyList<CompactionRetainedItem>()
        var commandId: String? = null
        var state: CompactionWindowState? = null
        decoder.decodeStructure(descriptor) {
            while (true) {
                when (val index = decodeElementIndex(descriptor)) {
                    CompositeDecoder.DECODE_DONE -> break
                    0 -> summary = decodeStringElement(descriptor, 0)
                    1 -> retainedItems = decodeSerializableElement(descriptor, 1, retainedItemsSerializer, retainedItems)
                    2 -> commandId = decodeNullableSerializableElement(descriptor, 2, String.serializer().nullable)
                    3 -> state = decodeSerializableElement(descriptor, 3, stateSerializer)
                    else -> throw SerializationException("Unexpected $SummaryTag field index: $index")
                }
            }
        }
        return CompactionPoint.Summary(
            summary ?: throw MissingFieldException(SummaryField, SummaryTag), retainedItems, commandId, state,
        )
    }
}

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
internal actual object HandoffPointSerializer : KSerializer<CompactionPoint.Handoff> {
    actual override val descriptor: SerialDescriptor = buildClassSerialDescriptor(HandoffTag) {
        element<Long>(ThroughCommitField)
        element<Int>(ThroughPartField)
        element(RetainedItemsField, retainedItemsSerializer.descriptor, isOptional = true)
        element(WindowStateField, stateSerializer.descriptor, isOptional = true)
    }

    actual override fun serialize(encoder: Encoder, value: CompactionPoint.Handoff) {
        encoder.encodeStructure(descriptor) {
            encodeLongElement(descriptor, 0, value.throughCommitIndex)
            encodeIntElement(descriptor, 1, value.throughPartIndex)
            if (value.retainedItems.isNotEmpty() || shouldEncodeElementDefault(descriptor, 2)) {
                encodeSerializableElement(descriptor, 2, retainedItemsSerializer, value.retainedItems)
            }
            value.windowState?.let { encodeSerializableElement(descriptor, 3, stateSerializer, it) }
        }
    }

    actual override fun deserialize(decoder: Decoder): CompactionPoint.Handoff {
        var commit: Long? = null
        var part: Int? = null
        var retainedItems = emptyList<CompactionRetainedItem>()
        var state: CompactionWindowState? = null
        decoder.decodeStructure(descriptor) {
            while (true) {
                when (val index = decodeElementIndex(descriptor)) {
                    CompositeDecoder.DECODE_DONE -> break
                    0 -> commit = decodeLongElement(descriptor, 0)
                    1 -> part = decodeIntElement(descriptor, 1)
                    2 -> retainedItems = decodeSerializableElement(descriptor, 2, retainedItemsSerializer, retainedItems)
                    3 -> state = decodeSerializableElement(descriptor, 3, stateSerializer)
                    else -> throw SerializationException("Unexpected $HandoffTag field index: $index")
                }
            }
        }
        return CompactionPoint.Handoff(
            commit ?: throw MissingFieldException(ThroughCommitField, HandoffTag),
            part ?: throw MissingFieldException(ThroughPartField, HandoffTag),
            retainedItems,
            state,
        )
    }
}
