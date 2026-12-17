package io.github.stream29.kodex.agentstate.impl

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import java.io.BufferedReader

internal suspend fun readGeminiInteractionsStream(
    reader: BufferedReader,
    store: Boolean,
    hasPrevious: Boolean,
    onTextDelta: suspend (String) -> Unit,
): GeminiInteractionsResponse {
    val interaction = StreamingInteraction(store, hasPrevious, onTextDelta)
    val data = StringBuilder()
    var eventName: String? = null
    var firstLine = true
    while (true) {
        val line = (readTransport { reader.readLine() } ?: break).let {
            if (firstLine) it.removePrefix("\uFEFF") else it
        }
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
                    interaction.accept(type, event)?.let { return it }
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

    suspend fun accept(type: String, event: JsonObject): GeminiInteractionsResponse? {
        when (type) {
            "interaction.created" -> {
                val resource = event["interaction"] as? JsonObject ?: geminiOutcomeUnknown("missing created interaction")
                acceptId(resource.geminiString("id"))
                accepted = true
            }
            "interaction.status_update" -> {
                acceptId(event.geminiString("interaction_id"))
                rememberUsage(event, "usage")
                accepted = true
                val status = event.geminiString("status") ?: geminiOutcomeUnknown("missing interaction status")
                if (status == "requires_continuation") {
                    geminiOutcomeUnknown("server requested an unsupported continuation token")
                }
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
            }
            "step.delta" -> {
                val step = openSteps[event.stepIndex()] ?: geminiOutcomeUnknown("delta for a step that is not open")
                val delta = event["delta"] as? JsonObject ?: geminiOutcomeUnknown("missing step delta")
                rememberUsage(event["metadata"] as? JsonObject, "total_usage")
                step.append(delta)?.takeIf(String::isNotEmpty)?.let { onTextDelta(it) }
            }
            "step.stop" -> {
                val index = event.stepIndex()
                val step = openSteps.remove(index) ?: geminiOutcomeUnknown("stop for a step that is not open")
                stoppedSteps[index] = step.finish()
                rememberUsage(event, "usage")
            }
            "interaction.completed" -> {
                val resource = event["interaction"] as? JsonObject ?: geminiOutcomeUnknown("missing completed interaction")
                acceptId(resource.geminiString("id"))
                rememberUsage(resource, "usage")
                return finish(resource.geminiString("status"))
            }
            "error" -> {
                val error = event["error"] as? JsonObject ?: geminiOutcomeUnknown("missing stream error body")
                throw geminiRejected(error, null, hasPrevious, accepted)
            }
            else -> geminiOutcomeUnknown("unsupported SSE event")
        }
        return null
    }

    private fun finish(status: String?): GeminiInteractionsResponse {
        if (status in setOf("completed", "requires_action") && openSteps.isNotEmpty()) {
            geminiOutcomeUnknown("interaction ended with unfinished steps")
        }
        return geminiInteractionResult(id, status, stoppedSteps.values.toList(), usage, store)
    }

    private fun acceptId(candidate: String?) {
        if (candidate.isNullOrBlank()) return
        if (id != null && id != candidate) geminiOutcomeUnknown("interaction ID changed within the stream")
        id = candidate
    }

    private fun rememberUsage(event: JsonObject?, key: String) {
        val snapshot = event?.get(key) as? JsonObject ?: return
        // These are cumulative snapshots, not increments. Later snapshots may only include some fields.
        usage = JsonObject(usage.orEmpty() + snapshot)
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

    fun append(delta: JsonObject): String? {
        val deltaType = delta.geminiString("type") ?: geminiOutcomeUnknown("missing step delta type")
        return when {
            type == "model_output" && deltaType == "text" -> {
                val text = delta.geminiString("text") ?: geminiOutcomeUnknown("missing text delta")
                appendContent(delta)
                text
            }
            type == "model_output" && deltaType in mediaTypes -> {
                appendContent(delta)
                null
            }
            type == "model_output" && deltaType in setOf("text_annotation_delta", "image_annotation_delta") -> {
                val partType = if (deltaType == "text_annotation_delta") "text" else "image"
                val part = content?.lastOrNull()?.takeIf { it.type == partType }
                    ?: geminiOutcomeUnknown("annotation without its content")
                part.appendAnnotations(delta["annotations"] as? JsonArray
                    ?: geminiOutcomeUnknown("invalid annotation delta"))
                null
            }
            type == "function_call" && deltaType == "arguments_delta" -> {
                arguments.append(delta.geminiString("arguments") ?: geminiOutcomeUnknown("missing argument delta"))
                null
            }
            type == "thought" && deltaType == "thought_signature" -> {
                val signature = delta.geminiString("signature") ?: geminiOutcomeUnknown("missing thought signature")
                val existing = (fields["signature"] as? JsonPrimitive)?.content
                if (!existing.isNullOrEmpty() && existing != signature) {
                    geminiOutcomeUnknown("conflicting thought signatures")
                }
                fields["signature"] = JsonPrimitive(signature)
                null
            }
            type == "thought" && deltaType == "thought_summary" -> {
                appendContent(delta["content"] as? JsonObject ?: geminiOutcomeUnknown("missing thought summary content"))
                null
            }
            type == "function_result" && deltaType == "function_result" -> null // Echoed input, not model output.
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
