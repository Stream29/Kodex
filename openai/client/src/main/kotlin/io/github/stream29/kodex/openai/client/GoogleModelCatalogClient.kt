package io.github.stream29.kodex.openai.client

import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.google.gson.stream.MalformedJsonException
import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.ModelsResponse
import io.github.stream29.kodex.openai.OpenAiModelId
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

/** Dedicated to one catalog owner. The store bounds the entire enumeration, not individual pages. */
public class GoogleModelCatalogClient : AutoCloseable {
    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(false)
        .followRedirects(false)
        .followSslRedirects(false)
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

    public suspend fun fetch(
        apiKey: String,
        compatible: Map<OpenAiModelId, ModelInfo>,
    ): OpenAiModelCatalogFetchResult {
        val context = currentCoroutineContext()
        val listing = Listing(compatible, context)
        try {
            do {
                context.ensureActive()
                val url = listModels.newBuilder().apply {
                    listing.next?.let { addQueryParameter("pageToken", it) }
                }.build()
                val request = Request.Builder().url(url).header("x-goog-api-key", apiKey).build()
                context.ensureActive()
                readPage(request, listing)?.let { return it }
            } while (listing.next != null)
            context.ensureActive()
            return OpenAiModelCatalogFetchResult.Success(ModelsResponse(listing.matches.values.toList()))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            context.ensureActive()
            val reason = when (e) {
                is InvalidPage -> e.reason
                is MalformedJsonException, is CharacterCodingException, is EOFException, is IllegalStateException -> "invalid_json"
                else -> return OpenAiModelCatalogFetchResult.TransportFailure(timedOut = e is InterruptedIOException)
            }
            logger.warn { "Google model catalog decode failed: reason=$reason" }
            return OpenAiModelCatalogFetchResult.DecodeFailure
        }
    }

    private suspend fun readPage(
        request: Request,
        listing: Listing,
    ): OpenAiModelCatalogFetchResult.HttpFailure? = suspendCancellableCoroutine { continuation ->
        val call = http.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                continuation.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                val failure = try {
                    response.use {
                        if (it.code != 200) {
                            OpenAiModelCatalogFetchResult.HttpFailure(
                                statusCode = it.code,
                                retryAfter = if (it.code == 429) parseRetryAfterHeader(it.header("Retry-After")) else null,
                            )
                        } else {
                            listing.consume(it)
                            null
                        }
                    }
                } catch (e: Exception) {
                    continuation.resumeWithException(e)
                    return
                }
                continuation.resume(failure)
            }
        })
    }
}

private class InvalidPage(val reason: String) : IOException()

private class Listing(
    private val compatible: Map<OpenAiModelId, ModelInfo>,
    private val context: CoroutineContext,
) {
    private val tokens = hashSetOf<String>()
    private val explicitIds = hashMapOf<String, String>()
    val matches = linkedMapOf<OpenAiModelId, ModelInfo>()
    var next: String? = null
        private set
    private var remaining = 16 * 1024 * 1024 // Local cumulative limit before UTF-8 decoding.

    fun consume(response: Response) {
        context.ensureActive()
        if (response.header("Content-Range") != null) throw InvalidPage("partial_response")
        if (response.body.contentLength() > remaining) throw InvalidPage("byte_limit")
        val input = object : FilterInputStream(response.body.byteStream()) {
            override fun read(bytes: ByteArray, off: Int, len: Int): Int {
                context.ensureActive()
                val count = super.read(bytes, off, minOf(len, remaining + 1))
                if (count > remaining) throw InvalidPage("byte_limit")
                if (count > 0) remaining -= count
                return count
            }
        }
        JsonReader(InputStreamReader(input, Charsets.UTF_8.newDecoder())).use { json ->
            json.strictness = Strictness.STRICT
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
        json.beginObject()
        while (json.hasNext()) {
            when (json.nextName()) {
                "name" -> name = json.identity(name)
                "version" -> version = json.identity(version)
                "baseModelId" -> base = json.identity(base)
                else -> json.skipValue()
            }
        }
        json.endObject()
        if (version == null || name == null || !name.startsWith("models/")) throw InvalidPage("missing_identity")
        val segment = name.substringAfter('/')
        if (segment.isBlank() || '/' in segment) throw InvalidPage("invalid_resource")
        if (base != null) {
            val previous = explicitIds.putIfAbsent(name, base)
            if ((previous != null && previous != base) || (OpenAiModelId(segment) in compatible && segment != base)) {
                throw InvalidPage("identity_conflict")
            }
        }
        val id = OpenAiModelId(base ?: segment)
        compatible[id]?.let { matches.putIfAbsent(id, it) }
    }

    private fun JsonReader.identity(previous: String?): String {
        if (previous != null || peek() != JsonToken.STRING) throw InvalidPage("invalid_identity")
        return nextString().takeUnless { it.isBlank() } ?: throw InvalidPage("blank_identity")
    }
}
