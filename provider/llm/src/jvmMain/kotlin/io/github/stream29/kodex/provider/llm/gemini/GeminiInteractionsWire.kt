package io.github.stream29.kodex.provider.llm.gemini

import io.github.stream29.kodex.openai.ResponsesAttemptDiagnostics
import io.github.stream29.kodex.openai.client.contract.OpenAiRetryAfter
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
import java.net.http.HttpHeaders
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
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

internal enum class GeminiTransient { HTTP, TRANSPORT, SSE_IDLE }

internal class GeminiInteractionsException(
    val kind: GeminiInteractionsErrorKind,
    message: String,
    val httpStatus: Int? = null,
    cause: Throwable? = null,
    val transient: GeminiTransient? = null,
    val observedInteractionId: String? = null,
    val retryAfter: OpenAiRetryAfter? = null,
) : IOException(message, cause)

/** One physical send. Only the timing projection, never the interaction ID, goes to history. */
internal class GeminiStreamAttempt {
    lateinit var submitted: ComparableTimeMark
    var httpStatus: Int? = null
    var firstInbound: ComparableTimeMark? = null
    var firstProgress: ComparableTimeMark? = null
    var createdId: String? = null
    var retryAfter: OpenAiRetryAfter? = null

    fun diagnostics(
        start: ComparableTimeMark,
        delta: Boolean,
        failure: GeminiInteractionsException? = null,
    ): ResponsesAttemptDiagnostics {
        val duration = submitted.elapsedNow().inWholeNanoseconds
        return ResponsesAttemptDiagnostics(
            startNs = (submitted - start).inWholeNanoseconds,
            transport = "http_sse",
            requestMode = if (delta) "delta" else "full",
            httpStatus = httpStatus,
            submitNs = 0,
            firstInboundNs = firstInbound?.let { (it - submitted).inWholeNanoseconds },
            firstProgressNs = firstProgress?.let { (it - submitted).inWholeNanoseconds },
            responseEndNs = duration.takeIf { failure == null },
            durationNs = duration,
            outcome = when {
                failure == null -> "Success"
                httpStatus?.let { it !in 200..299 } == true -> "HttpError"
                failure.transient == GeminiTransient.TRANSPORT -> "TransportError"
                else -> "StreamError"
            },
            stage = when {
                httpStatus == null -> "Send"
                httpStatus !in 200..299 -> "ResponseHeaders"
                firstProgress == null -> "FirstValidEvent"
                else -> "Termination"
            },
            reason = failure?.transient?.name ?: failure?.kind?.name,
        )
    }
}

internal class GeminiInteractionsClient(
    private val requestTimeoutMillis: Long = REQUEST_TIMEOUT_MILLIS,
    private val sseIdleTimeoutMillis: Long = DEFAULT_SSE_IDLE_TIMEOUT_MILLIS,
    private val timeSource: TimeSource.WithComparableMarks = TimeSource.Monotonic,
    private val send: (HttpRequest) -> HttpResponse<InputStream> = {
        http.send(it, HttpResponse.BodyHandlers.ofInputStream())
    },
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
        attempt: GeminiStreamAttempt = GeminiStreamAttempt(),
        beforeSend: (suspend () -> Unit)? = null,
        responseFormat: JsonObject? = null,
        onTextDelta: suspend (String) -> Unit = {},
    ): GeminiInteractionsResponse = try {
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
            responseFormat?.let { put("response_format", it) }
        }
        val request = HttpRequest.newBuilder(ENDPOINT)
            .header("x-goog-api-key", apiKey)
            .header("Content-Type", "application/json")
            .header("Accept", if (stream) "text/event-stream" else "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
            .build()

        // Bound the whole response lifetime, including slow-progressing streams.
        withTimeoutOrNull(requestTimeoutMillis) {
            withContext(Dispatchers.IO) {
                val sentAt = timeSource.markNow()
                var remainingIdle = sseIdleTimeoutMillis.milliseconds
                val response = if (stream) {
                    val abandoned = AtomicBoolean(false)
                    var opened: HttpResponse<InputStream>? = null
                    val result = try {
                        withTimeoutOrNull(remainingIdle) {
                            beforeSend?.invoke()
                            attempt.submitted = timeSource.markNow()
                            readTransport {
                                val res = send(request)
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
                        geminiIdleTimeout(sseIdleTimeoutMillis)
                    }
                    remainingIdle -= (timeSource.markNow() - sentAt)
                    result
                } else {
                    beforeSend?.invoke()
                    readTransport { send(request) }
                }
                response.body().bufferedReader(Charsets.UTF_8).use { reader ->
                    val status = response.statusCode()
                    attempt.httpStatus = status
                    val hasPrevious = previousInteractionId != null
                    if (status !in 200..299) {
                        val retryAfter = if (status.isTransientStatus()) parseGeminiRetryAfter(response.headers()) else null
                        attempt.retryAfter = retryAfter
                        if (stream && status.isTransientStatus()) {
                            throw geminiRejected(null, status, hasPrevious, retryAfter = retryAfter)
                        }
                        val error = readTransport { reader.readText() }.let(::geminiParseObject)
                        throw geminiRejected(
                            error?.get("error") as? JsonObject, status, hasPrevious, stream = stream, retryAfter = retryAfter,
                        )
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
                            attempt = attempt,
                        )
                    } else {
                        val rawBody = readTransport { reader.readText() }
                        val completedAt = timeSource.markNow()
                        val result = geminiParseObject(rawBody)
                            ?: geminiOutcomeUnknown("response is not a JSON object")
                        if (responseFormat != null) {
                            val rawError = result["error"]
                            if (rawError != null && rawError != JsonNull) {
                                throw geminiRejected(rawError as? JsonObject, httpStatus = null, hasPrevious = hasPrevious, stream = false)
                            }
                            val rawErrors = result["errors"]
                            if (rawErrors != null && rawErrors != JsonNull) {
                                val errors = rawErrors as? JsonArray
                                    ?: geminiOutcomeUnknown("invalid errors array")
                                if (errors.isNotEmpty()) {
                                    val rejections = errors.map {
                                        geminiRejected(it as? JsonObject, httpStatus = null, hasPrevious = hasPrevious, stream = false)
                                    }
                                    throw rejections.firstOrNull { it.kind == GeminiInteractionsErrorKind.OUTCOME_UNKNOWN }
                                        ?: rejections.first()
                                }
                            }
                        } else {
                            (result["error"] as? JsonObject)?.let {
                                throw geminiRejected(it, httpStatus = null, hasPrevious = hasPrevious)
                            }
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
    } catch (failure: GeminiInteractionsException) {
        if (!stream) throw failure
        val status = attempt.httpStatus ?: failure.httpStatus
        val retryAfter = failure.retryAfter ?: attempt.retryAfter
        // An interrupted error body cannot turn a definitive HTTP rejection into a retry.
        if (status != null && status !in 200..299 && failure.transient == GeminiTransient.TRANSPORT) {
            throw geminiRejected(null, status, previousInteractionId != null, retryAfter = attempt.retryAfter)
        }
        throw GeminiInteractionsException(
            failure.kind, failure.message.orEmpty(), status, failure.cause, failure.transient, attempt.createdId, retryAfter,
        )
    }

    fun discard(apiKey: String, id: String) {
        if (!SAFE_ID.matches(id)) return
        // No redirects, response payload, waiting or error propagation into the sampling turn.
        runCatching {
            val request = HttpRequest.newBuilder(URI.create("$ENDPOINT/$id"))
                .header("x-goog-api-key", apiKey)
                .timeout(java.time.Duration.ofSeconds(5))
                .DELETE().build()
            http.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream()).thenAccept { it.body().close() }
        }
    }

    private companion object {
        val SAFE_ID = Regex("[A-Za-z0-9_-][A-Za-z0-9._~-]*")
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

private fun Int.isTransientStatus() = this == 408 || this == 429 || this in 500..599

internal fun parseGeminiRetryAfter(headers: HttpHeaders): OpenAiRetryAfter? =
    headers.allValues("Retry-After").firstNotNullOfOrNull(::parseGeminiRetryAfterHeader)

internal fun parseGeminiRetryAfterHeader(rawHeader: String?): OpenAiRetryAfter? {
    val trimmed = rawHeader?.trim()?.takeIf(String::isNotEmpty) ?: return null
    if (trimmed.all { it in '0'..'9' }) {
        val seconds = trimmed.toLongOrNull() ?: return null
        return OpenAiRetryAfter.Delay(seconds.seconds)
    }
    return try {
        val instant = ZonedDateTime.parse(trimmed, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant()
        OpenAiRetryAfter.Until(Instant.fromEpochSeconds(instant.epochSecond, instant.nano))
    } catch (_: DateTimeParseException) {
        null
    }
}

internal fun geminiRejected(
    error: JsonObject?,
    httpStatus: Int?,
    hasPrevious: Boolean,
    responseStarted: Boolean = false,
    stream: Boolean = true,
    retryAfter: OpenAiRetryAfter? = null,
): GeminiInteractionsException {
    val transientHttp = stream && httpStatus?.isTransientStatus() == true
    val codes = listOfNotNull(error?.geminiString("code"), error?.geminiString("status"))
        .map { it.substringAfterLast('/').lowercase() }
    val invalidPrevious = codes.any {
        it in setOf("previous_interaction_not_found", "invalid_previous_interaction_id", "previous_interaction_expired")
    }
    val contextOverflow = codes.any {
        it in setOf("context_length_exceeded", "context_window_exceeded", "input_token_limit_exceeded")
    }
    val kind = when {
        responseStarted || transientHttp || (httpStatus != null && (httpStatus >= 500 || httpStatus == 408)) ||
            codes.any { it in setOf("deadline_exceeded", "gateway_timeout", "internal", "unavailable", "unknown") } ->
            GeminiInteractionsErrorKind.OUTCOME_UNKNOWN
        invalidPrevious && contextOverflow -> GeminiInteractionsErrorKind.REQUEST_REJECTED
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
    return GeminiInteractionsException(
        kind, "Gemini $reason$statusSuffix.", httpStatus,
        transient = GeminiTransient.HTTP.takeIf { transientHttp },
        retryAfter = retryAfter,
    )
}

internal fun geminiIdleTimeout(millis: Long): Nothing =
    geminiOutcomeUnknown("event stream made no progress for $millis ms", transient = GeminiTransient.SSE_IDLE)

internal fun geminiOutcomeUnknown(detail: String, cause: Throwable? = null, transient: GeminiTransient? = null): Nothing =
    throw GeminiInteractionsException(
        GeminiInteractionsErrorKind.OUTCOME_UNKNOWN,
        "Gemini interaction outcome is unknown: $detail.",
        cause = cause,
        transient = transient,
    )

internal suspend fun <T> readTransport(read: () -> T): T = try {
    runInterruptible(block = read)
} catch (cancelled: CancellationException) {
    currentCoroutineContext().ensureActive()
    throw cancelled
} catch (failure: IOException) {
    currentCoroutineContext().ensureActive()
    geminiOutcomeUnknown("connection or response read failed", failure, GeminiTransient.TRANSPORT)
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
