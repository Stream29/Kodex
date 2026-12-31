package io.github.stream29.kodex.openai.client

import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.google.gson.stream.MalformedJsonException
import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.ModelsResponse
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.geminiInteractionModels
import io.github.stream29.kodex.openai.client.contract.OpenAiModelCatalogFetchResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.EOFException
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStreamReader
import java.io.InterruptedIOException
import java.nio.charset.CharacterCodingException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private val logger = KotlinLogging.logger {}
private val listModels = "https://generativelanguage.googleapis.com/v1beta/models?pageSize=1000".toHttpUrl()

/** Each owner has its own pool. Cancelling a request only cancels that request's call. */
internal class CatalogHttp(enableReferenceTrace: Boolean = false) : AutoCloseable {
    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(false)
        .followRedirects(false)
        .followSslRedirects(false)
        .apply {
            if (enableReferenceTrace) {
                addInterceptor { chain ->
                    val request = chain.request()
                    request.tag(ModelsDevReadTrace::class.java)?.markDispatch()
                    chain.proceed(request)
                }
            }
        }
        .addNetworkInterceptor { chain ->
            val response = chain.proceed(chain.request())
            // OkHttp can still follow up a 503 with Retry-After: 0 even with recovery disabled.
            if (response.code == 503) response.newBuilder().removeHeader("Retry-After").build() else response
        }
        .build()

    override fun close() {
        http.dispatcher.cancelAll()
        http.connectionPool.evictAll()
        http.dispatcher.executorService.shutdown()
    }

    suspend fun <T> read(request: Request, consume: (Response) -> T): T = suspendCancellableCoroutine { continuation ->
        val trace = request.tag(ModelsDevReadTrace::class.java)
        val call = http.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        if (!continuation.isActive) return@suspendCancellableCoroutine
        trace?.markEnqueue()
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                trace?.markCallback(ModelsDevCallbackKind.Failure)
                trace?.markResume()
                continuation.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                trace?.markCallback(ModelsDevCallbackKind.Response)
                val result = try {
                    response.use(consume)
                } catch (e: Exception) {
                    trace?.markResume()
                    continuation.resumeWithException(e)
                    return
                }
                trace?.markResume()
                continuation.resume(result)
            }
        })
    }
}

/** Cumulative decompressed bytes, per enumeration, before strict UTF-8 decoding. */
internal class CatalogBody(
    private val context: CoroutineContext,
    maxBytes: Int = 16 * 1024 * 1024,
    private val trace: ModelsDevReadTrace? = null,
) {
    private var remaining = maxBytes

    fun reader(response: Response): JsonReader {
        context.ensureActive()
        if (response.header("Content-Range") != null) throw InvalidPage("partial_response")
        if (response.body.contentLength() > remaining) throw InvalidPage("byte_limit")
        val input = object : FilterInputStream(response.body.byteStream()) {
            override fun read(bytes: ByteArray, off: Int, len: Int): Int {
                context.ensureActive()
                val count = if (trace != null) {
                    trace.markReadStart()
                    try {
                        super.read(bytes, off, minOf(len, remaining + 1))
                    } finally {
                        trace.markReadEnd()
                    }
                } else {
                    super.read(bytes, off, minOf(len, remaining + 1))
                }
                if (count > remaining) throw InvalidPage("byte_limit")
                if (count > 0) remaining -= count
                return count
            }
        }
        return JsonReader(InputStreamReader(input, Charsets.UTF_8.newDecoder())).apply {
            strictness = Strictness.STRICT
        }
    }
}

/**
 * Outcome of a complete Google `/models` enumeration.
 * Preserves [fetchResult] alongside per-name `thinking = false` facts for surviving rows
 * (including names excluded into `filteredOutIds`) so `member: allow` can distinguish
 * an explicitly negated effective generation name from another name or an unnegated filtered name.
 */
public data class GoogleModelCatalogFetchResult(
    public val fetchResult: OpenAiModelCatalogFetchResult,
    /**
     * Exact effective generation names whose surviving (non-redirected) rows reported
     * `thinking = false`, including names present only in `filteredOutIds`.
     * Resource-segment names redirected by `baseModelId` never inherit another name's negation.
     * Always empty unless [fetchResult] is [OpenAiModelCatalogFetchResult.Success].
     */
    public val thinkingDisabledIds: Set<OpenAiModelId> = emptySet(),
    public val http400Page: Int? = null,
) {
    init {
        require(fetchResult is OpenAiModelCatalogFetchResult.Success || thinkingDisabledIds.isEmpty()) {
            "thinkingDisabledIds is only valid for successful Google catalog fetches"
        }
    }
}

/** Dedicated to one catalog owner. The store bounds the entire enumeration, not individual pages. */
public class GoogleModelCatalogClient : AutoCloseable {
    private val http = CatalogHttp()

    override fun close(): Unit = http.close()

    public suspend fun fetch(apiKey: String): GoogleModelCatalogFetchResult {
        val context = currentCoroutineContext()
        val listing = Listing(context)
        try {
            do {
                context.ensureActive()
                val url = listModels.newBuilder().apply {
                    listing.next?.let { addQueryParameter("pageToken", it) }
                }.build()
                val request = Request.Builder().url(url).header("x-goog-api-key", apiKey).build()
                context.ensureActive()
                http.read(request) {
                    if (it.code != 200) {
                        OpenAiModelCatalogFetchResult.HttpFailure(
                            statusCode = it.code,
                            retryAfter = if (it.code == 429) parseRetryAfterHeader(it.header("Retry-After")) else null,
                        )
                    } else {
                        listing.consume(it)
                        null
                    }
                }?.let { failure ->
                    return GoogleModelCatalogFetchResult(
                        failure,
                        http400Page = if (failure.statusCode == 400) listing.pageNumber else null,
                    )
                }
            } while (listing.next != null)
            context.ensureActive()
            return listing.result()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            context.ensureActive()
            val reason = when (e) {
                is InvalidPage -> e.reason
                is MalformedJsonException, is CharacterCodingException, is EOFException, is IllegalStateException -> "invalid_json"
                else -> return GoogleModelCatalogFetchResult(
                    OpenAiModelCatalogFetchResult.TransportFailure(timedOut = e is InterruptedIOException),
                )
            }
            logger.warn { "Google model catalog decode failed: reason=$reason" }
            return GoogleModelCatalogFetchResult(OpenAiModelCatalogFetchResult.DecodeFailure)
        }
    }

}

private class InvalidPage(val reason: String) : IOException()

internal fun classifyCatalogReferenceException(cause: Throwable): String = when (cause) {
    is InvalidPage -> when (cause.reason) {
        "partial_response", "byte_limit" -> cause.reason
        else -> "io"
    }
    is CharacterCodingException -> "coding"
    is MalformedJsonException -> "malformed"
    is EOFException -> "eof"
    is IllegalStateException -> "state"
    is IOException -> "io"
    else -> "other"
}

private class Listing(private val context: CoroutineContext) {
    private val tokens = hashSetOf<String>()
    val pageNumber: Int get() = tokens.size + 1
    private val explicitIds = hashMapOf<String, String>()
    private class Row(
        val segment: String,
        val base: String?,
        val generates: Boolean?,
        val displayName: String?,
        val thinkingDisabled: Boolean,
    )

    private val rows = mutableListOf<Row>()
    var next: String? = null
        private set
    private val body = CatalogBody(context)

    fun consume(response: Response) {
        body.reader(response).use { json ->
            var modelsSeen = false
            next = null
            json.beginObject()
            while (json.hasNext()) {
                context.ensureActive()
                when (json.nextName()) {
                    "error" -> throw InvalidPage("error_envelope")
                    "models" -> {
                        if (modelsSeen) throw InvalidPage("duplicate_models")
                        modelsSeen = true
                        json.beginArray()
                        while (json.hasNext()) {
                            context.ensureActive()
                            consumeRow(json)
                        }
                        json.endArray()
                    }
                    "nextPageToken" -> {
                        if (next != null || json.peek() != JsonToken.STRING) throw InvalidPage("invalid_token")
                        next = json.nextString()
                    }
                    else -> json.skipValue()
                }
            }
            json.endObject()
            if (!modelsSeen || json.peek() != JsonToken.END_DOCUMENT) throw InvalidPage("invalid_page")
            next = next?.takeIf { it.isNotEmpty() }?.also {
                if (it.isBlank() || !Charsets.UTF_8.newEncoder().canEncode(it)) throw InvalidPage("invalid_token")
                if (!tokens.add(it)) throw InvalidPage("token_cycle")
            }
        }
    }

    private fun consumeRow(json: JsonReader) {
        var name: String? = null
        var version: String? = null
        var base: String? = null
        var methodsSeen = false
        var generates: Boolean? = null
        var thinkingSeen = false
        var thinkingDisabled = false
        var displayName: String? = null
        json.beginObject()
        while (json.hasNext()) {
            when (json.nextName()) {
                "name" -> name = json.identity(name)
                "version" -> version = json.text(version)
                "baseModelId" -> base = json.identity(base)
                "supportedGenerationMethods" -> {
                    if (methodsSeen) throw InvalidPage("duplicate_methods")
                    methodsSeen = true
                    if (json.peek() == JsonToken.NULL) json.nextNull() else generates = json.generatesContent()
                }
                "thinking" -> {
                    if (thinkingSeen) throw InvalidPage("duplicate_thinking")
                    thinkingSeen = true
                    when (json.peek()) {
                        JsonToken.NULL -> json.nextNull()
                        JsonToken.BOOLEAN -> thinkingDisabled = !json.nextBoolean()
                        else -> throw InvalidPage("invalid_thinking")
                    }
                }
                "displayName" -> {
                    if (displayName == null && json.peek() == JsonToken.STRING) {
                        displayName = json.nextString().takeUnless { it.isBlank() }
                    } else json.skipValue()
                }
                else -> json.skipValue()
            }
        }
        json.endObject()
        if (version == null || name == null || !name.startsWith("models/")) throw InvalidPage("missing_identity")
        val segment = name.substringAfter('/')
        if (segment.isEmpty() || '/' in segment || base?.contains('/') == true) throw InvalidPage("invalid_resource")
        if (base != null) {
            val previous = explicitIds.putIfAbsent(segment, base)
            if ((previous != null && previous != base) || (segment != base && OpenAiModelId(segment) in geminiInteractionModels)) {
                throw InvalidPage("identity_conflict")
            }
        }
        rows.add(Row(segment, base, generates, displayName, thinkingDisabled))
    }

    fun result(): GoogleModelCatalogFetchResult {
        val matches = linkedMapOf<OpenAiModelId, String?>()
        val excluded = hashSetOf<OpenAiModelId>()
        val noThinking = linkedSetOf<OpenAiModelId>()
        val allSeenNames = hashSetOf<OpenAiModelId>()
        for (row in rows) {
            context.ensureActive()
            allSeenNames.add(OpenAiModelId(row.segment))
            if (row.base != null) {
                allSeenNames.add(OpenAiModelId(row.base))
            }
            // A later explicit alias invalidates omitted rows, including their capability evidence.
            if (row.base == null && (explicitIds[row.segment] ?: row.segment) != row.segment) continue
            val id = OpenAiModelId(row.base ?: row.segment)
            if (row.thinkingDisabled) noThinking.add(id)
            when (row.generates) {
                true -> if (id !in matches) matches[id] = row.displayName
                false -> excluded.add(id)
                null -> Unit
            }
        }
        val candidates = matches.map { (id, label) ->
            context.ensureActive()
            if (id in excluded) throw InvalidPage("method_conflict")
            ModelInfo(id, label ?: geminiInteractionModels[id]?.displayName ?: id.value)
        }
        val filteredOut = allSeenNames.filterTo(LinkedHashSet()) { it !in matches }
        return GoogleModelCatalogFetchResult(
            fetchResult = OpenAiModelCatalogFetchResult.Success(
                ModelsResponse(candidates),
                filteredOutIds = filteredOut,
                enrichableEffortModelIds = matches.keys - noThinking,
            ),
            thinkingDisabledIds = noThinking,
        )
    }

    private fun JsonReader.generatesContent(): Boolean {
        if (peek() != JsonToken.BEGIN_ARRAY) throw InvalidPage("invalid_methods")
        beginArray()
        var generates = false
        while (hasNext()) {
            context.ensureActive()
            if (peek() != JsonToken.STRING) throw InvalidPage("invalid_method")
            val method = nextString()
            if (method.isBlank()) throw InvalidPage("invalid_method")
            if (method == "generateContent") generates = true
        }
        endArray()
        return generates
    }

    private fun JsonReader.identity(previous: String?): String {
        val value = text(previous)
        if (value.any { it.isWhitespace() || it.isISOControl() }) throw InvalidPage("invalid_identity")
        return value
    }

    private fun JsonReader.text(previous: String?): String {
        if (previous != null || peek() != JsonToken.STRING) throw InvalidPage("invalid_identity")
        val value = nextString()
        if (value.isBlank() || !Charsets.UTF_8.newEncoder().canEncode(value)) throw InvalidPage("invalid_identity")
        return value
    }
}
