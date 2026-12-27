package io.github.stream29.kodex.openai.client

import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.TokenUsageInputDetails
import io.github.stream29.kodex.openai.TokenUsageOutputDetails
import io.github.stream29.kodex.openai.client.contract.ObservedResponseCompletion
import io.github.stream29.kodex.openai.client.contract.ObservedResponseEvent
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlin.time.ComparableTimeMark

internal data class ReceivedResponseFrame(val receivedAt: ComparableTimeMark, val data: String?)

/**
 * @property partialOutputTokens Output count from incomplete usage, or null if not separately reported.
 * @property partialTotalTokens Context total from incomplete usage, or null if not separately reported.
 * @property reasoningRemovals Removal counts, or null if the transformations array was unavailable.
 */
internal data class DecodedResponseEvent(
    val event: ResponsesStreamEvent,
    val partialOutputTokens: Long? = null,
    val partialTotalTokens: Long? = null,
    val reasoningRemovals: Map<String, Long>? = null,
)

internal fun decodeObservedResponseEvent(data: String): DecodedResponseEvent =
    decodeObservedResponseEvent(OpenAiJsonCodec.parseToJsonElement(data))

internal fun decodeObservedWebSocketEvent(data: String): DecodedResponseEvent {
    val payload = OpenAiJsonCodec.parseToJsonElement(data)
    if (payload !is JsonObject) {
        throw SerializationException("Expected a JSON object WebSocket event frame.")
    }
    return decodeObservedResponseEvent(payload)
}

private fun decodeObservedResponseEvent(payload: JsonElement): DecodedResponseEvent {
    // DeepSeek wraps reasoning snapshots in content_part alongside reasoning_text deltas.
    // An opening part is not a final value: settling it would conflict with the later text.
    if (payload is JsonObject) {
        val type = (payload["type"] as? JsonPrimitive)?.contentOrNull
        if (type == "response.content_part.added" || type == "response.content_part.done") {
            val part = payload["part"] as? JsonObject
            if (part != null && part["type"] == JsonPrimitive("reasoning_text")) {
                val opening = type == "response.content_part.added"
                val snapshot = JsonObject((payload - "part") + mapOf(
                    "type" to JsonPrimitive(if (opening) "response.reasoning_text.delta" else "response.reasoning_text.done"),
                    (if (opening) "delta" else "text") to part.getValue("text"),
                ))
                return DecodedResponseEvent(OpenAiJsonCodec.decodeFromJsonElement(snapshot))
            }
        }
    }
    if (payload is JsonObject && (payload["type"] as? JsonPrimitive)?.contentOrNull == "response.completed") {
        val response = payload["response"] as? JsonObject
        val reasoningRemovals = response?.let(::extractReasoningRemovals)
        val usage = response?.get("usage") as? JsonObject
        if (response != null && usage != null && usage.isMissingRequiredTokenUsageField()) {
            // Preserve individual counts without inventing a complete TokenUsage.
            val partial = OpenAiJsonCodec.decodeFromJsonElement<PartialTokenUsage>(usage)
            val normalized = JsonObject(payload + ("response" to JsonObject(response - "usage")))
            return DecodedResponseEvent(
                event = OpenAiJsonCodec.decodeFromJsonElement(normalized),
                partialOutputTokens = partial.outputTokens,
                partialTotalTokens = partial.totalTokens,
                reasoningRemovals = reasoningRemovals,
            )
        }
        return DecodedResponseEvent(
            event = OpenAiJsonCodec.decodeFromJsonElement(payload),
            reasoningRemovals = reasoningRemovals,
        )
    }
    return DecodedResponseEvent(OpenAiJsonCodec.decodeFromJsonElement(payload))
}

// Diagnostic fields are optional and must never make an otherwise valid response fail.
internal fun extractReasoningRemovals(response: JsonObject): Map<String, Long>? {
    val transformations = response["input_transformations"] as? JsonArray ?: return null
    val counts = sortedMapOf<String, Long>()
    for (element in transformations) {
        val entry = element as? JsonObject ?: continue
        val type = (entry["type"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val action = (entry["action"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (type != "reasoning" || action != "removed") continue
        val reason = normalizeReasoningRemovalReason(
            (entry["reason"] as? JsonPrimitive)?.takeIf { it.isString }?.content,
        )
        counts[reason] = (counts[reason] ?: 0L) + 1L
    }
    return counts.toMap()
}

private fun normalizeReasoningRemovalReason(raw: String?): String = when (raw) {
    "organization_mismatch",
    "end_user_mismatch",
    "model_mismatch",
    "prefix_mismatch",
    "turn_boundary",
    -> raw
    else -> "other"
}

private fun JsonObject.isMissingRequiredTokenUsageField(): Boolean =
    listOf("input_tokens", "output_tokens", "total_tokens").any { key ->
        val value = this[key]
        value == null || value is JsonNull
    }

@Serializable
private data class PartialTokenUsage(
    @SerialName("input_tokens")
    val inputTokens: Long? = null,
    @SerialName("output_tokens")
    val outputTokens: Long? = null,
    @SerialName("total_tokens")
    val totalTokens: Long? = null,
    @SerialName("input_tokens_details")
    val inputTokensDetails: TokenUsageInputDetails? = null,
    @SerialName("output_tokens_details")
    val outputTokensDetails: TokenUsageOutputDetails? = null,
)

internal class ResponseAttemptObservation {
    var requestSentAt: ComparableTimeMark? = null
    private var firstProgress: ResponseStart? = null
    private var start: ResponseStart? = null
    private var ended = false

    fun endAttempt() {
        ended = true
        firstProgress = null
        start = null
    }

    fun observe(decoded: DecodedResponseEvent, receivedAt: ComparableTimeMark): ObservedResponseEvent {
        val event = decoded.event
        if (ended) return ObservedResponseEvent(event, receivedAt = receivedAt)
        if (firstProgress == null && event.advancesResponse()) {
            firstProgress = ResponseStart(event.responseIdentifier()?.takeIf(String::isNotBlank), receivedAt)
        }
        when (event) {
            is ResponsesStreamEvent.Created -> {
                val responseId = event.response.id
                val previous = start
                when {
                    responseId.isBlank() -> Unit
                    previous == null -> start = ResponseStart(responseId, receivedAt)
                    previous.responseId != responseId -> endAttempt()
                }
            }

            is ResponsesStreamEvent.Completed -> {
                if (!event.response.isSuccessfulCompletion()) {
                    endAttempt()
                    return ObservedResponseEvent(event, receivedAt = receivedAt)
                }
                val elapsed = start
                    ?.takeIf { it.responseId == event.response.id }
                    ?.let { receivedAt - it.receivedAt }
                    ?.takeIf { it.isFinite() && it.isPositive() }
                val ttft = firstProgress
                    ?.takeIf { it.responseId == null || it.responseId == event.response.id }
                    ?.takeIf { start == null || start?.responseId == event.response.id }
                    ?.let { first -> requestSentAt?.let { first.receivedAt - it } }
                    ?.takeIf { it.isFinite() && it.isPositive() }
                    ?.inWholeNanoseconds?.takeIf { it > 0 }
                val totalElapsed = requestSentAt?.let { receivedAt - it }
                    ?.takeIf { it.isFinite() && it.isPositive() }
                    ?.inWholeNanoseconds?.takeIf { it in 1L until Long.MAX_VALUE }
                endAttempt()
                return ObservedResponseEvent(
                    event,
                    ObservedResponseCompletion(
                        elapsed = elapsed,
                        reportedOutputTokens = event.response.usage?.outputTokens ?: decoded.partialOutputTokens,
                        reportedTotalTokens = event.response.usage?.totalTokens ?: decoded.partialTotalTokens,
                        ttftNanoseconds = ttft,
                        reasoningRemovals = decoded.reasoningRemovals,
                        totalElapsedNanoseconds = totalElapsed,
                    ),
                    receivedAt = receivedAt,
                )
            }

            is ResponsesStreamEvent.Failed, is ResponsesStreamEvent.Incomplete, is ResponsesStreamEvent.Error -> endAttempt()
            else -> Unit
        }
        return ObservedResponseEvent(event, receivedAt = receivedAt)
    }

    private data class ResponseStart(val responseId: String?, val receivedAt: ComparableTimeMark)
}

internal fun ResponsesStreamEvent.advancesResponse(): Boolean = when (this) {
    is ResponsesStreamEvent.Created, is ResponsesStreamEvent.InProgress ->
        !responseIdentifier().isNullOrBlank()
    is ResponsesStreamEvent.Metadata, is ResponsesStreamEvent.Other -> false
    else -> true
}
