package io.github.stream29.kodex.provider.llm.gemini

import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import java.io.BufferedReader
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

private data class LineRead(val line: String?)

private data class AcceptOutcome(
    val response: GeminiInteractionsResponse? = null,
    val advanced: Boolean = false,
)

private data class StepDeltaOutcome(
    val text: String? = null,
    val advanced: Boolean = false,
)

internal suspend fun readGeminiInteractionsStream(
    reader: BufferedReader,
    store: Boolean,
    hasPrevious: Boolean,
    onTextDelta: suspend (String) -> Unit,
    idleTimeout: Duration = DEFAULT_SSE_IDLE_TIMEOUT_MILLIS.milliseconds,
    initialRemainingIdle: Duration = idleTimeout,
    timeSource: TimeSource.WithComparableMarks = TimeSource.Monotonic,
    attempt: GeminiStreamAttempt = GeminiStreamAttempt(),
): GeminiInteractionsResponse {
    val interaction = StreamingInteraction(store, hasPrevious, onTextDelta)
    val data = StringBuilder()
    var eventName: String? = null
    var firstLine = true
    var remaining = initialRemainingIdle
    while (true) {
        if (remaining <= Duration.ZERO) {
            geminiIdleTimeout(idleTimeout.inWholeMilliseconds)
        }
        val readStart = timeSource.markNow()
        val read = withTimeoutOrNull(remaining) {
            LineRead(readTransport { reader.readLine() })
        } ?: geminiIdleTimeout(idleTimeout.inWholeMilliseconds)
        remaining -= (timeSource.markNow() - readStart)
        val rawLine = read.line ?: break
        if (attempt.firstInbound == null) attempt.firstInbound = timeSource.markNow()
        val line = if (firstLine) rawLine.removePrefix("\uFEFF") else rawLine
        firstLine = false
        when {
            line.isEmpty() -> {
                if (data.isNotEmpty()) {
                    data.setLength(data.length - 1) // Each data line contributed one LF.
                    val event = geminiParseObject(data.toString()) ?: geminiOutcomeUnknown("invalid SSE event JSON")
                    val type = event.geminiString("event_type") ?: eventName
                        ?: geminiOutcomeUnknown("missing SSE event type")
                    if (eventName != null && eventName != "message" && eventName != type) {
                        geminiOutcomeUnknown("inconsistent SSE event type")
                    }
                    val receivedAt = timeSource.markNow()
                    val outcome = interaction.accept(type, event, receivedAt)
                    if (type == "interaction.created") attempt.createdId = interaction.createdId
                    if (outcome.advanced) {
                        if (attempt.firstProgress == null) attempt.firstProgress = receivedAt
                        remaining = idleTimeout
                    }
                    outcome.response?.let { return it }
                    data.clear()
                }
                eventName = null
            }
            line.startsWith(':') -> Unit
            else -> {
                val separator = line.indexOf(':')
                val key = if (separator < 0) line else line.substring(0, separator)
                val value = if (separator < 0) "" else line.substring(separator + 1).removePrefix(" ")
                when (key) {
                    "data" -> data.append(value).append('\n')
                    "event" -> eventName = value.ifEmpty { null }
                }
            }
        }
    }
    if (data.isNotEmpty()) geminiOutcomeUnknown("event stream ended inside an SSE frame")
    geminiOutcomeUnknown("event stream ended before interaction.completed")
}

private class StreamingInteraction(
    private val store: Boolean,
    private val hasPrevious: Boolean,
    private val onTextDelta: suspend (String) -> Unit,
) {
    private val openSteps = mutableMapOf<Int, StreamingStep>()
    private val stoppedSteps = sortedMapOf<Int, JsonObject>()
    private var id: String? = null
    private var usage: JsonObject? = null
    private var accepted = false
    private var createdSeen = false
    private var createdAt: ComparableTimeMark? = null
    var createdId: String? = null
        private set
    private var lastStatus: String? = null

    suspend fun accept(type: String, event: JsonObject, receivedAt: ComparableTimeMark): AcceptOutcome {
        return when (type) {
            "interaction.created" -> {
                val resource = event["interaction"] as? JsonObject ?: geminiOutcomeUnknown("missing created interaction")
                rememberUsage(resource, "usage")
                val rawId = resource.geminiString("id")
                val idChanged = acceptId(rawId)
                accepted = true
                val firstCreated = !createdSeen
                if (firstCreated) {
                    createdSeen = true
                    createdAt = receivedAt
                    createdId = rawId?.takeUnless(String::isBlank)
                }
                AcceptOutcome(advanced = firstCreated || idChanged)
            }
            "interaction.status_update" -> {
                val idChanged = acceptId(event.geminiString("interaction_id"))
                val usageChanged = rememberUsage(event, "usage")
                accepted = true
                val status = event.geminiString("status") ?: geminiOutcomeUnknown("missing interaction status")
                if (status == "requires_continuation") {
                    geminiOutcomeUnknown("server requested an unsupported continuation token")
                }
                val statusChanged = status != lastStatus
                lastStatus = status
                AcceptOutcome(advanced = statusChanged || idChanged || usageChanged)
            }
            "step.start" -> {
                val index = event.stepIndex()
                val start = event["step"] as? JsonObject ?: geminiOutcomeUnknown("missing start step")
                if (index in openSteps || index in stoppedSteps) geminiOutcomeUnknown("duplicate step start")
                val step = StreamingStep(start)
                openSteps[index] = step
                accepted = true
                if (step.type == "model_output") {
                    for (part in start.geminiObjects("content").orEmpty()) {
                        if (part.geminiString("type") == "text") {
                            part.geminiString("text")?.takeIf(String::isNotEmpty)?.let { onTextDelta(it) }
                        }
                    }
                }
                AcceptOutcome(advanced = true)
            }
            "step.delta" -> {
                val step = openSteps[event.stepIndex()] ?: geminiOutcomeUnknown("delta for a step that is not open")
                val delta = event["delta"] as? JsonObject ?: geminiOutcomeUnknown("missing step delta")
                val usageChanged = rememberUsage(event["metadata"] as? JsonObject, "total_usage")
                val deltaOutcome = step.append(delta)
                deltaOutcome.text?.takeIf(String::isNotEmpty)?.let { onTextDelta(it) }
                AcceptOutcome(advanced = deltaOutcome.advanced || usageChanged)
            }
            "step.stop" -> {
                val index = event.stepIndex()
                val step = openSteps.remove(index) ?: geminiOutcomeUnknown("stop for a step that is not open")
                stoppedSteps[index] = step.finish()
                rememberUsage(event, "usage")
                AcceptOutcome(advanced = true)
            }
            "interaction.completed" -> {
                val resource = event["interaction"] as? JsonObject ?: geminiOutcomeUnknown("missing completed interaction")
                val completedId = resource.geminiString("id")?.takeUnless(String::isBlank)
                acceptId(completedId)
                rememberUsage(resource, "usage")
                val start = createdAt
                val elapsedNanoseconds = if (
                    start != null &&
                    (!store || createdId != null) &&
                    createdId == completedId
                ) {
                    (receivedAt - start).validPositiveNanosecondsOrNull()
                } else {
                    null
                }
                AcceptOutcome(
                    response = finish(resource.geminiString("status"), elapsedNanoseconds),
                    advanced = true,
                )
            }
            "error" -> {
                val error = event["error"] as? JsonObject ?: geminiOutcomeUnknown("missing stream error body")
                throw geminiRejected(error, null, hasPrevious, accepted)
            }
            else -> geminiOutcomeUnknown("unsupported SSE event")
        }
    }

    private fun finish(status: String?, elapsedNanoseconds: Long?): GeminiInteractionsResponse {
        if (status in setOf("completed", "requires_action") && openSteps.isNotEmpty()) {
            geminiOutcomeUnknown("interaction ended with unfinished steps")
        }
        return geminiInteractionResult(
            id = id,
            status = status,
            steps = stoppedSteps.values.toList(),
            usage = usage,
            store = store,
            elapsedNanoseconds = elapsedNanoseconds,
        )
    }

    private fun acceptId(candidate: String?): Boolean {
        if (candidate.isNullOrBlank()) return false
        if (id != null && id != candidate) geminiOutcomeUnknown("interaction ID changed within the stream")
        val changed = id == null
        id = candidate
        return changed
    }

    private fun rememberUsage(event: JsonObject?, key: String): Boolean {
        val snapshot = event?.get(key) as? JsonObject ?: return false
        // These are cumulative snapshots, not increments. Later snapshots may only include some fields.
        // Keep malformed non-null values: they invalidate earlier counts and prohibit estimation.
        val updates = snapshot.filterValues { it != JsonNull }
        if (updates.all { (name, value) -> usage?.get(name) == value }) return false
        usage = JsonObject(usage.orEmpty() + updates)
        return true
    }

    private fun JsonObject.stepIndex(): Int =
        (get("index") as? JsonPrimitive)?.intOrNull?.takeIf { it >= 0 }
            ?: geminiOutcomeUnknown("invalid SSE step index")
}

private class StreamingStep(start: JsonObject) {
    val type = start.geminiString("type") ?: geminiOutcomeUnknown("missing step type")
    private val fields = start.toMutableMap()
    private val contentKey = when (type) {
        "model_output" -> "content"
        "thought" -> "summary"
        else -> null
    }
    private val content = contentKey?.let { key ->
        start.geminiObjects(key).orEmpty().mapTo(mutableListOf(), ::StreamingContent)
    }
    private val arguments = StringBuilder()

    fun append(delta: JsonObject): StepDeltaOutcome {
        val deltaType = delta.geminiString("type") ?: geminiOutcomeUnknown("missing step delta type")
        return when {
            type == "model_output" && deltaType == "text" -> {
                val text = delta.geminiString("text") ?: geminiOutcomeUnknown("missing text delta")
                val hasAnnotations = (delta["annotations"] as? JsonArray)?.isNotEmpty() == true
                appendContent(delta)
                StepDeltaOutcome(text = text, advanced = text.isNotEmpty() || hasAnnotations)
            }
            type == "model_output" && deltaType in mediaTypes -> {
                appendContent(delta)
                StepDeltaOutcome(advanced = true)
            }
            type == "model_output" && deltaType in setOf("text_annotation_delta", "image_annotation_delta") -> {
                val partType = if (deltaType == "text_annotation_delta") "text" else "image"
                val part = content?.lastOrNull()?.takeIf { it.type == partType }
                    ?: geminiOutcomeUnknown("annotation without its content")
                val items = delta["annotations"] as? JsonArray
                    ?: geminiOutcomeUnknown("invalid annotation delta")
                part.appendAnnotations(items)
                StepDeltaOutcome(advanced = items.isNotEmpty())
            }
            type == "function_call" && deltaType == "arguments_delta" -> {
                val chunk = delta.geminiString("arguments") ?: geminiOutcomeUnknown("missing argument delta")
                arguments.append(chunk)
                StepDeltaOutcome(advanced = chunk.isNotEmpty())
            }
            type == "thought" && deltaType == "thought_signature" -> {
                val signature = delta.geminiString("signature") ?: geminiOutcomeUnknown("missing thought signature")
                val existing = (fields["signature"] as? JsonPrimitive)?.content
                if (!existing.isNullOrEmpty() && existing != signature) {
                    geminiOutcomeUnknown("conflicting thought signatures")
                }
                val advanced = existing.isNullOrEmpty() && signature.isNotEmpty()
                fields["signature"] = JsonPrimitive(signature)
                StepDeltaOutcome(advanced = advanced)
            }
            type == "thought" && deltaType == "thought_summary" -> {
                val summaryContent = delta["content"] as? JsonObject
                    ?: geminiOutcomeUnknown("missing thought summary content")
                appendContent(summaryContent)
                StepDeltaOutcome(advanced = summaryContent.hasNonEmptyThoughtSummary())
            }
            type == "function_result" && deltaType == "function_result" -> StepDeltaOutcome(advanced = false) // Echoed input, not model output.
            else -> geminiOutcomeUnknown("unsupported delta for an interaction step")
        }
    }

    fun finish(): JsonObject {
        val key = contentKey
        if (key != null && !content.isNullOrEmpty()) {
            fields[key] = JsonArray(content.map(StreamingContent::finish))
        }
        if (arguments.isNotEmpty()) {
            val parsed = geminiParseObject(arguments.toString()) ?: geminiOutcomeUnknown("invalid function arguments")
            val startArguments = fields["arguments"] as? JsonObject
            if (!startArguments.isNullOrEmpty() && startArguments != parsed) {
                geminiOutcomeUnknown("conflicting function arguments")
            }
            fields["arguments"] = parsed
        }
        return JsonObject(fields)
    }

    private fun appendContent(delta: JsonObject) {
        val parts = content ?: geminiOutcomeUnknown("content delta for a step without content")
        val last = parts.lastOrNull()
        // Text deltas append to the current text block. Media deltas carry native content objects.
        if (last?.type == "text" && delta.geminiString("type") == "text") {
            last.append(delta)
        } else {
            parts.add(StreamingContent(delta))
        }
    }
}

private fun JsonObject.hasNonEmptyThoughtSummary(): Boolean {
    val contentType = geminiString("type")
    if (contentType == "text") {
        return geminiString("text")?.isNotEmpty() == true || (get("annotations") as? JsonArray)?.isNotEmpty() == true
    }
    if (contentType in mediaTypes) return true
    return entries.any { (key, value) ->
        key != "type" && value != JsonNull &&
            (value !is JsonPrimitive || value.content.isNotEmpty()) &&
            (value !is JsonArray || value.isNotEmpty())
    }
}

private val mediaTypes = setOf("audio", "image", "video", "document")

private class StreamingContent(initial: JsonObject) {
    val type = initial.geminiString("type") ?: geminiOutcomeUnknown("missing content type")
    private val fields = initial.toMutableMap()
    private val text = initial.geminiString("text")?.let(::StringBuilder)
    private var annotations: MutableList<JsonElement>? = null

    fun append(delta: JsonObject) {
        for ((key, value) in delta) {
            if (value == JsonNull) continue
            when (key) {
                "text" -> (text ?: geminiOutcomeUnknown("text delta has no initial text"))
                    .append(delta.geminiString(key) ?: geminiOutcomeUnknown("invalid text delta"))
                "annotations" -> appendAnnotations(value as? JsonArray
                    ?: geminiOutcomeUnknown("invalid content annotations"))
                else -> fields[key] = value
            }
        }
    }

    fun appendAnnotations(items: JsonArray) {
        val all = annotations ?: (fields["annotations"] as? JsonArray).orEmpty().toMutableList()
            .also { annotations = it }
        all.addAll(items)
    }

    fun finish(): JsonObject {
        text?.let { fields["text"] = JsonPrimitive(it.toString()) }
        annotations?.let { fields["annotations"] = JsonArray(it) }
        return JsonObject(fields)
    }
}
