package io.github.stream29.kodex.agentstate.impl

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

internal const val DEFAULT_SSE_IDLE_TIMEOUT_MILLIS: Long = 240_000L

internal fun Duration.validPositiveNanosecondsOrNull(): Long? =
    takeIf { isFinite() && isPositive() }?.inWholeNanoseconds?.takeIf { it in 1L until Long.MAX_VALUE }

internal enum class GeminiInteractionsStatus { COMPLETED, REQUIRES_ACTION }

internal data class GeminiInteractionsResponse(
    val id: String?,
    val status: GeminiInteractionsStatus,
    val steps: List<JsonObject>,
    val usage: GeminiInteractionsUsage?,
    /**
     * Client-observed monotonic positive duration in nanoseconds for this attempt
     * (streaming: `interaction.created` to `interaction.completed`; non-streaming:
     * HTTP send invocation to full response body read). `null` means no valid positive
     * interval was observed.
     */
    val elapsedNanoseconds: Long? = null,
)

internal data class GeminiInteractionsUsage(val raw: JsonObject) {
    val totalInputTokens: Long? get() = count("total_input_tokens")
    val totalOutputTokens: Long? get() = count("total_output_tokens")
    val totalThoughtTokens: Long? get() = count("total_thought_tokens")
    val totalCachedTokens: Long? get() = count("total_cached_tokens")
    val totalToolUseTokens: Long? get() = count("total_tool_use_tokens")
    val totalTokens: Long? get() = count("total_tokens")
    val initialInputTokens: Long? get() = count("initial_input_tokens")

    fun missing(key: String): Boolean = raw[key] == null || raw[key] == JsonNull

    private fun count(key: String): Long? {
        val value = raw[key] as? JsonPrimitive ?: return null
        if (value.isString || !integer.matches(value.content)) return null
        return value.content.toLongOrNull()
    }

    private companion object {
        val integer = Regex("-?0|[1-9][0-9]*")
    }
}

internal enum class GeminiInteractionsErrorKind {
    PREVIOUS_INTERACTION_REJECTED,
    CONTEXT_WINDOW_EXCEEDED,
    REQUEST_REJECTED,
    OUTCOME_UNKNOWN,
}

internal class GeminiInteractionsException(
    val kind: GeminiInteractionsErrorKind,
    message: String,
    val httpStatus: Int? = null,
    cause: Throwable? = null,
) : IOException(message, cause)

internal class GeminiInteractionsClient(
    private val requestTimeoutMillis: Long = REQUEST_TIMEOUT_MILLIS,
    private val sseIdleTimeoutMillis: Long = DEFAULT_SSE_IDLE_TIMEOUT_MILLIS,
    private val timeSource: TimeSource.WithComparableMarks = TimeSource.Monotonic,
) {
    suspend fun create(
        apiKey: String,
        model: String,
        input: List<JsonObject>,
        previousInteractionId: String? = null,
        store: Boolean = true,
        systemInstruction: String? = null,
        tools: List<JsonObject> = emptyList(),
        generationConfig: JsonObject = JsonObject(emptyMap()),
        stream: Boolean = false,
        onTextDelta: suspend (String) -> Unit = {},
    ): GeminiInteractionsResponse {
        require(store || previousInteractionId == null) { "Gemini store=false cannot use a previous interaction" }
        val body = buildJsonObject {
            put("model", model)
            put("input", JsonArray(input))
            put("store", store)
            put("background", false)
            put("stream", stream)
            previousInteractionId?.let { put("previous_interaction_id", it) }
            systemInstruction?.let { put("system_instruction", it) }
            if (tools.isNotEmpty()) put("tools", JsonArray(tools))
            put("generation_config", generationConfig)
        }
        val request = HttpRequest.newBuilder(ENDPOINT)
            .header("x-goog-api-key", apiKey)
            .header("Content-Type", "application/json")
            .header("Accept", if (stream) "text/event-stream" else "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
            .build()

        // Bound the whole response lifetime, including slow-progressing streams.
        return withTimeoutOrNull(requestTimeoutMillis) {
            withContext(Dispatchers.IO) {
                val sentAt = timeSource.markNow()
                var remainingIdle = sseIdleTimeoutMillis.milliseconds
                val response = if (stream) {
                    val abandoned = AtomicBoolean(false)
                    var opened: HttpResponse<InputStream>? = null
                    val result = try {
                        withTimeoutOrNull(remainingIdle) {
                            readTransport {
                                val res = http.send(request, HttpResponse.BodyHandlers.ofInputStream())
                                opened = res
                                if (abandoned.get()) {
                                    runCatching { res.body().close() }
                                }
                                res
                            }
                        }
                    } catch (cancelled: CancellationException) {
                        abandoned.set(true)
                        runCatching { opened?.body()?.close() }
                        throw cancelled
                    }
                    if (result == null) {
                        abandoned.set(true)
                        runCatching { opened?.body()?.close() }
                        geminiOutcomeUnknown("event stream made no progress for $sseIdleTimeoutMillis ms")
                    }
                    remainingIdle -= (timeSource.markNow() - sentAt)
                    result
                } else {
                    readTransport {
                        http.send(request, HttpResponse.BodyHandlers.ofInputStream())
                    }
                }
                response.body().bufferedReader(Charsets.UTF_8).use { reader ->
                    val status = response.statusCode()
                    val hasPrevious = previousInteractionId != null
                    if (status !in 200..299) {
                        val error = readTransport { reader.readText() }.let(::geminiParseObject)
                        throw geminiRejected(error?.get("error") as? JsonObject, status, hasPrevious)
                    }
                    if (stream) {
                        val mediaType = response.headers().firstValue("Content-Type").orElse("")
                            .substringBefore(';').trim()
                        if (!mediaType.equals("text/event-stream", ignoreCase = true)) {
                            geminiOutcomeUnknown("expected an event stream")
                        }
                        readGeminiInteractionsStream(
                            reader = reader,
                            store = store,
                            hasPrevious = hasPrevious,
                            onTextDelta = onTextDelta,
                            idleTimeout = sseIdleTimeoutMillis.milliseconds,
                            initialRemainingIdle = remainingIdle,
                            timeSource = timeSource,
                        )
                    } else {
                        val rawBody = readTransport { reader.readText() }
                        val completedAt = timeSource.markNow()
                        val result = geminiParseObject(rawBody)
                            ?: geminiOutcomeUnknown("response is not a JSON object")
                        (result["error"] as? JsonObject)?.let {
                            throw geminiRejected(it, httpStatus = null, hasPrevious = hasPrevious)
                        }
                        val steps = result.geminiObjects("steps") ?: emptyList()
                        geminiInteractionResult(
                            result.geminiString("id"),
                            result.geminiString("status"),
                            steps,
                            result["usage"] as? JsonObject,
                            store,
                            elapsedNanoseconds = (completedAt - sentAt).validPositiveNanosecondsOrNull(),
                        )
                    }
                }
            }
        } ?: geminiOutcomeUnknown("request timed out")
    }

    private companion object {
        val ENDPOINT: URI = URI.create("https://generativelanguage.googleapis.com/v1beta/interactions")
        const val REQUEST_TIMEOUT_MILLIS = 600_000L
        val http: HttpClient = HttpClient.newBuilder()
            .connectTimeout(java.time.Duration.ofSeconds(30))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build()
    }
}

/** Native request objects shared by history and live tool results. No provider-private data is synthesized here. */
internal object GeminiInteractionsWire {
    fun text(text: String): JsonObject = buildJsonObject {
        put("type", "text")
        put("text", text)
    }

    fun userInput(content: List<JsonObject>): JsonObject = contentStep("user_input", content)

    fun modelOutput(content: List<JsonObject>): JsonObject = contentStep("model_output", content)

    fun functionResult(callId: String, name: String, result: List<JsonObject>): JsonObject = buildJsonObject {
        put("type", "function_result")
        put("call_id", callId)
        put("name", name)
        put("result", JsonArray(result))
    }

    fun inlineMedia(mimeType: String, base64Data: String): JsonObject? = media(mimeType, "data", base64Data)

    fun uriMedia(mimeType: String, uri: String): JsonObject? = media(mimeType, "uri", uri)

    private fun contentStep(type: String, content: List<JsonObject>): JsonObject = buildJsonObject {
        put("type", type)
        put("content", JsonArray(content))
    }

    private fun media(mimeType: String, payloadKey: String, payload: String): JsonObject? {
        val mime = mimeType.substringBefore(';').trim().lowercase()
        val type = when (mime) {
            "image/png", "image/jpeg", "image/webp", "image/heic", "image/heif",
            "image/gif", "image/bmp", "image/tiff" -> "image"
            "audio/wav", "audio/mp3", "audio/aiff", "audio/aac", "audio/ogg", "audio/flac",
            "audio/mpeg", "audio/m4a", "audio/l16", "audio/opus", "audio/alaw", "audio/mulaw", "audio/webm" -> "audio"
            "video/mp4", "video/mpeg", "video/mpg", "video/mov", "video/avi", "video/x-flv",
            "video/webm", "video/wmv", "video/3gpp", "video/jpeg2000" -> "video"
            "application/pdf", "text/csv",
            "application/vnd.openxmlformats-officedocument.presentationml.presentation",
            "application/vnd.ms-powerpoint", "application/vnd.oasis.opendocument.presentation",
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document", "application/msword",
            "application/vnd.openxmlformats-officedocument.wordprocessingml.template",
            "application/vnd.oasis.opendocument.text",
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            "application/vnd.ms-excel", "application/vnd.oasis.opendocument.spreadsheet" -> "document"
            else -> return null
        }
        return buildJsonObject {
            put("type", type)
            put("mime_type", mime)
            put(payloadKey, payload)
        }
    }
}

private val geminiMediaTypes = setOf("image", "audio", "video", "document")

internal fun geminiInteractionResult(
    id: String?,
    status: String?,
    steps: List<JsonObject>,
    usage: JsonObject?,
    store: Boolean,
    elapsedNanoseconds: Long? = null,
): GeminiInteractionsResponse {
    val terminal = when (status) {
        "completed" -> GeminiInteractionsStatus.COMPLETED
        "requires_action" -> GeminiInteractionsStatus.REQUIRES_ACTION
        "failed", "cancelled", "incomplete" -> throw GeminiInteractionsException(
            GeminiInteractionsErrorKind.REQUEST_REJECTED,
            "Gemini interaction ended with status $status.",
        )
        else -> geminiOutcomeUnknown("no supported terminal status")
    }
    val interactionId = id?.takeUnless(String::isBlank)
    if (store && interactionId == null) geminiOutcomeUnknown("stored interaction did not return an ID")
    val outputs = steps.filterNot {
        val type = it.geminiString("type")
        type == "user_input" || type == "function_result"
    }
    val callIds = mutableSetOf<String>()
    var hasOutput = false
    for (step in outputs) {
        when (step.geminiString("type")) {
            "thought" -> Unit
            "model_output" -> {
                for (part in step.geminiObjects("content").orEmpty()) {
                    val type = part.geminiString("type")
                    when {
                        type == "text" && part.geminiString("text") != null -> hasOutput = true
                        type in geminiMediaTypes &&
                            (part.geminiString("data") != null || part.geminiString("uri") != null) -> hasOutput = true
                        else -> geminiOutcomeUnknown("malformed or unsupported model output content")
                    }
                }
            }
            "function_call" -> {
                val callId = step.geminiString("id")?.takeUnless(String::isBlank)
                val name = step.geminiString("name")?.takeUnless(String::isBlank)
                if (callId == null || name == null || step["arguments"] !is JsonObject || !callIds.add(callId)) {
                    geminiOutcomeUnknown("malformed or duplicate function call")
                }
            }
            else -> geminiOutcomeUnknown("unsupported interaction step")
        }
    }
    when (terminal) {
        GeminiInteractionsStatus.REQUIRES_ACTION -> if (callIds.isEmpty()) {
            geminiOutcomeUnknown("requires_action did not return a function call")
        }
        GeminiInteractionsStatus.COMPLETED -> if (!hasOutput || callIds.isNotEmpty()) {
            geminiOutcomeUnknown("completed interaction did not return a complete model output")
        }
    }
    return GeminiInteractionsResponse(
        id = interactionId,
        status = terminal,
        steps = outputs,
        usage = usage?.let(::GeminiInteractionsUsage),
        elapsedNanoseconds = elapsedNanoseconds,
    )
}

internal fun geminiRejected(
    error: JsonObject?,
    httpStatus: Int?,
    hasPrevious: Boolean,
    responseStarted: Boolean = false,
): GeminiInteractionsException {
    val codes = listOfNotNull(error?.geminiString("code"), error?.geminiString("status"))
        .map { it.substringAfterLast('/').lowercase() }
    val message = error?.geminiString("message").orEmpty().trim().lowercase()
    val invalidPrevious = codes.any {
        it in setOf("previous_interaction_not_found", "invalid_previous_interaction_id", "previous_interaction_expired")
    } || ("not_found" in codes &&
        (message.contains("previous_interaction_id") || message.contains("previous interaction")))
    val contextOverflow = codes.any {
        it in setOf("context_length_exceeded", "context_window_exceeded", "input_token_limit_exceeded")
    } || ("invalid_argument" in codes && (
        "exceeds the maximum number of tokens allowed" in message ||
            "exceeds the maximum input token limit" in message ||
            "exceeds the model's context window" in message
        ))
    val kind = when {
        responseStarted || (httpStatus != null && (httpStatus >= 500 || httpStatus == 408)) ||
            codes.any { it in setOf("deadline_exceeded", "gateway_timeout", "internal", "unavailable", "unknown") } ->
            GeminiInteractionsErrorKind.OUTCOME_UNKNOWN
        hasPrevious && invalidPrevious -> GeminiInteractionsErrorKind.PREVIOUS_INTERACTION_REJECTED
        contextOverflow -> GeminiInteractionsErrorKind.CONTEXT_WINDOW_EXCEEDED
        else -> GeminiInteractionsErrorKind.REQUEST_REJECTED
    }
    val reason = when (kind) {
        GeminiInteractionsErrorKind.PREVIOUS_INTERACTION_REJECTED -> "rejected the previous interaction"
        GeminiInteractionsErrorKind.CONTEXT_WINDOW_EXCEEDED -> "rejected an input beyond the context window"
        GeminiInteractionsErrorKind.REQUEST_REJECTED -> "rejected the request"
        GeminiInteractionsErrorKind.OUTCOME_UNKNOWN -> "did not confirm the outcome"
    }
    val statusSuffix = if (httpStatus != null) " (HTTP $httpStatus)" else ""
    return GeminiInteractionsException(kind, "Gemini $reason$statusSuffix.", httpStatus)
}

internal fun geminiOutcomeUnknown(detail: String, cause: Throwable? = null): Nothing =
    throw GeminiInteractionsException(
        GeminiInteractionsErrorKind.OUTCOME_UNKNOWN,
        "Gemini interaction outcome is unknown: $detail.",
        cause = cause,
    )

internal suspend fun <T> readTransport(read: () -> T): T = try {
    runInterruptible(block = read)
} catch (cancelled: CancellationException) {
    currentCoroutineContext().ensureActive()
    throw cancelled
} catch (failure: IOException) {
    currentCoroutineContext().ensureActive()
    geminiOutcomeUnknown("connection or response read failed", failure)
}

internal fun geminiParseObject(text: String): JsonObject? = try {
    Json.parseToJsonElement(text) as? JsonObject
} catch (_: IllegalArgumentException) {
    null
}

internal fun JsonObject.geminiString(key: String): String? =
    (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

internal fun JsonObject.geminiObjects(key: String): List<JsonObject>? {
    val value: JsonElement = get(key) ?: return null
    if (value == JsonNull) return null
    return (value as? JsonArray)?.map { it as? JsonObject ?: geminiOutcomeUnknown("invalid object in $key") }
        ?: geminiOutcomeUnknown("invalid $key array")
}
