package io.github.stream29.kodex.openai.client

import com.github.luben.zstd.Zstd
import com.github.luben.zstd.ZstdIOException
import com.github.luben.zstd.ZstdInputStream
import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.OpenAiResponsesProtocol
import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.engine.okhttp.OkHttpConfig
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.util.AttributeKey
import kotlinx.coroutines.CancellationException
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.RequestBody
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSink
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer
import okio.source
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.util.Collections
import java.util.IdentityHashMap
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipException

internal const val DefaultZstdCompressionLevel: Int = 3
internal const val InternalResponsesCompressionMarkerHeader: String = "X-Kodex-Internal-Responses-Compression"
internal const val InternalResponseEncodingMarkerHeader: String = "X-Kodex-Internal-Response-Encoding"
internal const val InternalOneShotRequestBodyHeader: String = "X-Kodex-Internal-One-Shot-Body"
internal const val UnsupportedContentEncodingErrorCode: String = "unsupported_content_encoding"

internal object OpenAiHttpEncoding {
    const val Identity: String = "identity"
    const val Gzip: String = "gzip"
    const val Zstd: String = "zstd"
    val Known: Set<String> = setOf(Identity, Gzip, Zstd)
}

internal object OpenAiCompressionDowngradeReason {
    const val EndpointRejected: String = "endpoint_rejected"
    const val ZstdUnavailable: String = "zstd_unavailable"
    const val NotSmaller: String = "not_smaller"
    const val Http415: String = "http_415"
    const val UnsupportedContentEncoding: String = "unsupported_content_encoding"
}

internal object OpenAiResponseEncodingErrorReason {
    const val Unsupported: String = "unsupported_response_encoding"
    const val Stacked: String = "stacked_response_encoding"
    const val ZstdUnavailable: String = "zstd_unavailable"
    const val DecodeFailed: String = "response_decode_failed"
}

internal val DefaultCodexResponsesEndpoint: OpenAiCompressionEndpoint =
    OpenAiCompressionEndpoint.parse("https://chatgpt.com/backend-api/codex")

internal val OpenAiPreparedRequestBodyKey: AttributeKey<PreparedResponsesRequestBody> =
    AttributeKey("OpenAiPreparedRequestBody")
internal val OpenAiPreparedRequestAppliedKey: AttributeKey<Unit> =
    AttributeKey("OpenAiPreparedRequestApplied")
internal val OpenAiCompressionDowngradeHandlerKey: AttributeKey<(OpenAiHttpStreamException) -> String?> =
    AttributeKey("OpenAiCompressionDowngradeHandler")
internal val OpenAiResponseDecodingFailureStoreKey: AttributeKey<OpenAiResponseDecodingFailureStore> =
    AttributeKey("OpenAiResponseDecodingFailureStore")
internal val OpenAiResponseAttemptTokenRefKey: AttributeKey<AtomicReference<String?>> =
    AttributeKey("OpenAiResponseAttemptTokenRef")
internal val OpenAiOneShotRequestBodyKey: AttributeKey<Unit> =
    AttributeKey("OpenAiOneShotRequestBody")

private val ResponsesCompressionAttemptCounter: AtomicLong = AtomicLong(0L)

internal fun nextResponsesCompressionAttemptToken(): String =
    ResponsesCompressionAttemptCounter.incrementAndGet().toString()

/**
 * Tracks mid-stream decompression failures per HTTP attempt so Ktor's SSE parser
 * (which treats generic [IOException] as clean EOF) cannot turn decode errors into empty success.
 */
internal class OpenAiResponseDecodingFailureStore {
    private val failures = ConcurrentHashMap<String, OpenAiResponseEncodingException>()

    fun record(attemptToken: String?, failure: OpenAiResponseEncodingException) {
        if (attemptToken.isNullOrEmpty()) return
        failures.putIfAbsent(attemptToken, failure)
    }

    fun consume(attemptToken: String?): OpenAiResponseEncodingException? {
        if (attemptToken.isNullOrEmpty()) return null
        return failures.remove(attemptToken)
    }

    fun remove(attemptToken: String?) {
        if (attemptToken.isNullOrEmpty()) return
        failures.remove(attemptToken)
    }
}

private val ZstdSupportLogger: KLogger by lazy {
    KotlinLogging.logger("OpenAiHttpCompression")
}

private val ZstdProbeSample: ByteArray = byteArrayOf(0, 1, 2, 3)

/**
 * Non-retryable HTTP response content-encoding protocol or decode failure.
 *
 * Preserves the HTTP status code and finite failure reason without retrying or
 * fabricating a terminal SSE event.
 */
public class OpenAiResponseEncodingException internal constructor(
    public val httpStatus: Int,
    public val reason: String,
    message: String,
    public val requestId: String? = null,
    public val oaiRequestId: String? = null,
    public val cfRay: String? = null,
    public val responseEncoding: String? = null,
    cause: Throwable? = null,
) : IOException(message, cause) {
    internal val providerRequestId: String? get() = oaiRequestId ?: requestId
}

internal interface OpenAiZstdSupport {
    fun isAvailable(): Boolean
    fun compress(bytes: ByteArray, level: Int = DefaultZstdCompressionLevel): ByteArray
    fun openDecompressingStream(input: InputStream): InputStream
}

internal class ProbedOpenAiZstdSupport(
    private val probeNative: () -> Unit = {
        Zstd.compress(ZstdProbeSample, DefaultZstdCompressionLevel)
    },
    private val compressFn: (ByteArray, Int) -> ByteArray = { bytes, level ->
        Zstd.compress(bytes, level)
    },
    private val decompressStreamFn: (InputStream) -> InputStream = { input ->
        ZstdInputStream(input)
    },
    private val onUnavailable: (String) -> Unit = { reason ->
        ZstdSupportLogger.warn {
            "OpenAI HTTP zstd native library unavailable in this process ($reason); " +
                "disabling outbound zstd compression and zstd response negotiation."
        }
    },
) : OpenAiZstdSupport {
    private enum class ProbeState { Available, Unavailable }

    private val probeLock = Any()

    @Volatile
    private var state: ProbeState? = null

    override fun isAvailable(): Boolean {
        state?.let { return it == ProbeState.Available }
        synchronized(probeLock) {
            state?.let { return it == ProbeState.Available }
            return try {
                probeNative()
                state = ProbeState.Available
                true
            } catch (failure: Throwable) {
                val reason = failure.nativeLoadFailureReasonOrNull() ?: throw failure
                state = ProbeState.Unavailable
                onUnavailable(reason)
                false
            }
        }
    }

    override fun compress(bytes: ByteArray, level: Int): ByteArray {
        check(isAvailable()) { "zstd native support is unavailable in this process." }
        return compressFn(bytes, level)
    }

    override fun openDecompressingStream(input: InputStream): InputStream {
        if (!isAvailable()) {
            throw IOException("zstd native support is unavailable in this process.")
        }
        return decompressStreamFn(input)
    }
}

internal object ProcessOpenAiZstdSupport : OpenAiZstdSupport by ProbedOpenAiZstdSupport()

private fun Throwable.nativeLoadFailureReasonOrNull(): String? {
    val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    var current: Throwable? = this
    while (current != null && seen.add(current)) {
        if (current is CancellationException || current is VirtualMachineError) {
            return null
        }
        current = current.cause
    }
    return when (this) {
        is UnsatisfiedLinkError -> "UnsatisfiedLinkError"
        is ExceptionInInitializerError -> {
            val nestedName = cause?.javaClass?.simpleName?.takeIf(String::isNotEmpty)
            if (nestedName != null) "ExceptionInInitializerError: $nestedName" else "ExceptionInInitializerError"
        }
        is NoClassDefFoundError -> {
            if (message?.contains("com.github.luben.zstd", ignoreCase = true) == true) {
                "NoClassDefFoundError"
            } else {
                null
            }
        }
        else -> null
    }
}

internal data class CompressionPolicyDecision(
    val compression: OpenAiRequestCompression,
    val downgradeReason: String?,
)

internal fun selectResponsesRequestCompression(
    target: ProviderTarget,
    overrides: Map<OpenAiCompressionEndpoint, OpenAiRequestCompression>,
    rejectedEndpoints: Set<OpenAiCompressionEndpoint>,
    zstdSupport: OpenAiZstdSupport,
): CompressionPolicyDecision {
    if (target.protocol == OpenAiResponsesProtocol.DeepSeekResponses) {
        return CompressionPolicyDecision(OpenAiRequestCompression.Identity, downgradeReason = null)
    }
    val endpoint = OpenAiCompressionEndpoint.tryParseForRouting(target.baseUrl)
        ?: return CompressionPolicyDecision(OpenAiRequestCompression.Identity, downgradeReason = null)

    if (endpoint in rejectedEndpoints) {
        return CompressionPolicyDecision(
            compression = OpenAiRequestCompression.Identity,
            downgradeReason = OpenAiCompressionDowngradeReason.EndpointRejected,
        )
    }

    val explicit = overrides[endpoint]
    if (explicit != null) {
        return when (explicit) {
            OpenAiRequestCompression.Identity -> CompressionPolicyDecision(OpenAiRequestCompression.Identity, null)
            OpenAiRequestCompression.Gzip -> CompressionPolicyDecision(OpenAiRequestCompression.Gzip, null)
            OpenAiRequestCompression.Zstd -> if (zstdSupport.isAvailable()) {
                CompressionPolicyDecision(OpenAiRequestCompression.Zstd, null)
            } else {
                CompressionPolicyDecision(
                    compression = OpenAiRequestCompression.Identity,
                    downgradeReason = OpenAiCompressionDowngradeReason.ZstdUnavailable,
                )
            }
        }
    }

    val hasSubscriptionEvidence = !target.chatGptAccountId.isNullOrBlank()
    if (endpoint == DefaultCodexResponsesEndpoint && hasSubscriptionEvidence) {
        return if (zstdSupport.isAvailable()) {
            CompressionPolicyDecision(OpenAiRequestCompression.Zstd, null)
        } else {
            CompressionPolicyDecision(
                compression = OpenAiRequestCompression.Identity,
                downgradeReason = OpenAiCompressionDowngradeReason.ZstdUnavailable,
            )
        }
    }

    return CompressionPolicyDecision(OpenAiRequestCompression.Identity, downgradeReason = null)
}

internal class PreparedResponsesRequestBody internal constructor(
    val endpoint: OpenAiCompressionEndpoint?,
    val rawBytes: ByteArray,
    val wireBytes: ByteArray,
    val sentCompression: OpenAiRequestCompression,
    val downgradeReason: String?,
) {
    val rawByteCount: Long
        get() = rawBytes.size.toLong()

    val encodedByteCount: Long
        get() = wireBytes.size.toLong()
}

internal fun prepareResponsesRequestBodyBytes(
    rawBytes: ByteArray,
    target: ProviderTarget,
    overrides: Map<OpenAiCompressionEndpoint, OpenAiRequestCompression>,
    rejectedEndpoints: Set<OpenAiCompressionEndpoint>,
    zstdSupport: OpenAiZstdSupport,
): PreparedResponsesRequestBody {
    val endpoint = OpenAiCompressionEndpoint.tryParseForRouting(target.baseUrl)
    val decision = selectResponsesRequestCompression(
        target = target,
        overrides = overrides,
        rejectedEndpoints = rejectedEndpoints,
        zstdSupport = zstdSupport,
    )
    return when (decision.compression) {
        OpenAiRequestCompression.Identity -> PreparedResponsesRequestBody(
            endpoint = endpoint,
            rawBytes = rawBytes,
            wireBytes = rawBytes,
            sentCompression = OpenAiRequestCompression.Identity,
            downgradeReason = decision.downgradeReason,
        )

        OpenAiRequestCompression.Gzip -> {
            val compressed = gzipCompress(rawBytes)
            if (compressed.size < rawBytes.size) {
                PreparedResponsesRequestBody(
                    endpoint = endpoint,
                    rawBytes = rawBytes,
                    wireBytes = compressed,
                    sentCompression = OpenAiRequestCompression.Gzip,
                    downgradeReason = null,
                )
            } else {
                PreparedResponsesRequestBody(
                    endpoint = endpoint,
                    rawBytes = rawBytes,
                    wireBytes = rawBytes,
                    sentCompression = OpenAiRequestCompression.Identity,
                    downgradeReason = OpenAiCompressionDowngradeReason.NotSmaller,
                )
            }
        }

        OpenAiRequestCompression.Zstd -> {
            val compressed = zstdSupport.compress(rawBytes, DefaultZstdCompressionLevel)
            if (compressed.size < rawBytes.size) {
                PreparedResponsesRequestBody(
                    endpoint = endpoint,
                    rawBytes = rawBytes,
                    wireBytes = compressed,
                    sentCompression = OpenAiRequestCompression.Zstd,
                    downgradeReason = null,
                )
            } else {
                PreparedResponsesRequestBody(
                    endpoint = endpoint,
                    rawBytes = rawBytes,
                    wireBytes = rawBytes,
                    sentCompression = OpenAiRequestCompression.Identity,
                    downgradeReason = OpenAiCompressionDowngradeReason.NotSmaller,
                )
            }
        }
    }
}

internal fun gzipCompress(rawBytes: ByteArray): ByteArray {
    val output = ByteArrayOutputStream(rawBytes.size.coerceAtLeast(64))
    GZIPOutputStream(output).use { gzip ->
        gzip.write(rawBytes)
    }
    return output.toByteArray()
}

internal fun responsesAcceptEncodingHeader(zstdAvailable: Boolean): String =
    if (zstdAvailable) "${OpenAiHttpEncoding.Zstd}, ${OpenAiHttpEncoding.Gzip}" else OpenAiHttpEncoding.Gzip

internal fun HttpRequestBuilder.applyPreparedResponsesRequestBody(
    prepared: PreparedResponsesRequestBody,
    zstdAvailable: Boolean,
    downgradeHandler: ((OpenAiHttpStreamException) -> String?)? = null,
) {
    check(!attributes.contains(OpenAiPreparedRequestBodyKey)) {
        "OpenAI Responses request body has already been prepared and cannot be re-encoded."
    }
    check(!hasContentEncodingHeader()) {
        "Conflicting Content-Encoding header is already present on OpenAI Responses request."
    }
    attributes.put(OpenAiPreparedRequestBodyKey, prepared)
    if (downgradeHandler != null) {
        attributes.put(OpenAiCompressionDowngradeHandlerKey, downgradeHandler)
    }
    headers.remove(HttpHeaders.ContentLength)
    headers[HttpHeaders.AcceptEncoding] = responsesAcceptEncodingHeader(zstdAvailable)
    headers[InternalResponsesCompressionMarkerHeader] = "1"
    contentType(ContentType.Application.Json)
    setBody(prepared.wireBytes)
}

internal fun finalizeResponsesRequestEncodingHeaders(request: HttpRequestBuilder) {
    val prepared = request.attributes.getOrNull(OpenAiPreparedRequestBodyKey) ?: return
    if (request.attributes.contains(OpenAiPreparedRequestAppliedKey)) {
        return
    }
    check(!request.hasContentEncodingHeader()) {
        "Conflicting Content-Encoding header is already present on OpenAI Responses request."
    }
    request.attributes.put(OpenAiPreparedRequestAppliedKey, Unit)
    request.headers.remove(HttpHeaders.ContentLength)
    prepared.sentCompression.headerValue?.let { encoding ->
        request.headers[HttpHeaders.ContentEncoding] = encoding
    }
}

internal fun HttpRequestBuilder.hasContentEncodingHeader(): Boolean =
    headers.names().any { it.equals(HttpHeaders.ContentEncoding, ignoreCase = true) }

internal fun classifyRequestCompressionRejection(
    prepared: PreparedResponsesRequestBody,
    failure: OpenAiHttpStreamException,
): String? {
    if (prepared.sentCompression == OpenAiRequestCompression.Identity) return null
    if (failure.findResponseEncodingException() != null) return null
    return when {
        failure.status == HttpStatusCode.UnsupportedMediaType.value ->
            OpenAiCompressionDowngradeReason.Http415
        failure.status == HttpStatusCode.BadRequest.value &&
            !failure.bodyLimitExceeded &&
            failure.failureDiagnostic?.errorCode == UnsupportedContentEncodingErrorCode ->
            OpenAiCompressionDowngradeReason.UnsupportedContentEncoding
        else -> null
    }
}

internal fun Throwable.findResponseEncodingException(): OpenAiResponseEncodingException? {
    val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    var current: Throwable? = this
    while (current != null && seen.add(current)) {
        if (current is OpenAiResponseEncodingException) return current
        current = current.cause
    }
    return null
}

internal const val DefaultOpenAiConnectTimeoutMillis: Long = 15_000L

internal class OpenAiPrivateEngine internal constructor(
    val httpClient: HttpClient,
    val baseOkHttpClient: OkHttpClient,
    val webSocketOkHttpClient: OkHttpClient,
) : AutoCloseable {
    override fun close() {
        var firstFailure: Throwable? = null
        fun closeStep(action: () -> Unit) {
            try {
                action()
            } catch (failure: Throwable) {
                if (firstFailure == null) {
                    firstFailure = failure
                } else {
                    firstFailure.addSuppressed(failure)
                }
            }
        }
        closeStep { httpClient.close() }
        closeStep { baseOkHttpClient.dispatcher.executorService.shutdown() }
        closeStep { baseOkHttpClient.connectionPool.evictAll() }
        if (firstFailure != null) {
            throw firstFailure
        }
    }
}

internal fun createOpenAiPrivateEngine(
    config: OpenAiClientConfig,
    zstdSupport: OpenAiZstdSupport = ProcessOpenAiZstdSupport,
    configureOkHttp: OkHttpClient.Builder.() -> Unit = {},
    extraConfig: HttpClientConfig<OkHttpConfig>.() -> Unit = {},
): OpenAiPrivateEngine {
    val decodingFailures = OpenAiResponseDecodingFailureStore()
    val connectTimeoutMillis = minOf(DefaultOpenAiConnectTimeoutMillis, config.requestTimeoutMillis)
    val baseOkHttpClient = OkHttpClient.Builder()
        .connectTimeout(connectTimeoutMillis, TimeUnit.MILLISECONDS)
        .apply(configureOkHttp)
        .build()
    val httpOkHttpClient = baseOkHttpClient.newBuilder()
        .addInterceptor(OpenAiResponsesCompressionInterceptor(zstdSupport, decodingFailures))
        .build()
    val webSocketOkHttpClient = baseOkHttpClient.newBuilder()
        .connectTimeout(connectTimeoutMillis, TimeUnit.MILLISECONDS)
        .readTimeout(0L, TimeUnit.MILLISECONDS)
        .writeTimeout(config.sseSocketTimeoutMillis, TimeUnit.MILLISECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()
    val httpClient = HttpClient(OkHttp) {
        configureOpenAiClient(config)
        engine {
            preconfigured = httpOkHttpClient
        }
        extraConfig()
    }.also { client ->
        client.attributes.put(OpenAiResponseDecodingFailureStoreKey, decodingFailures)
    }
    return OpenAiPrivateEngine(
        httpClient = httpClient,
        baseOkHttpClient = baseOkHttpClient,
        webSocketOkHttpClient = webSocketOkHttpClient,
    )
}

internal fun createOpenAiOkHttpClient(
    config: OpenAiClientConfig,
    zstdSupport: OpenAiZstdSupport = ProcessOpenAiZstdSupport,
    extraConfig: HttpClientConfig<OkHttpConfig>.() -> Unit = {},
): HttpClient {
    val decodingFailures = OpenAiResponseDecodingFailureStore()
    return HttpClient(OkHttp) {
        configureOpenAiClient(config)
        engine {
            addInterceptor(OpenAiResponsesCompressionInterceptor(zstdSupport, decodingFailures))
        }
        extraConfig()
    }.also { client ->
        client.attributes.put(OpenAiResponseDecodingFailureStoreKey, decodingFailures)
    }
}

internal class OpenAiResponsesCompressionInterceptor(
    private val zstdSupport: OpenAiZstdSupport,
    private val decodingFailures: OpenAiResponseDecodingFailureStore = OpenAiResponseDecodingFailureStore(),
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val incomingRequest = chain.request()
        val attemptToken = incomingRequest.header(InternalResponsesCompressionMarkerHeader)
        val hasInternalMarker = attemptToken != null
        val isOneShotBody = incomingRequest.header(InternalOneShotRequestBodyHeader) != null
        val outboundRequest = if (hasInternalMarker || isOneShotBody) {
            incomingRequest.newBuilder()
                .removeHeader(InternalResponsesCompressionMarkerHeader)
                .removeHeader(InternalOneShotRequestBodyHeader)
                .apply {
                    val body = incomingRequest.body
                    if (isOneShotBody && body != null) {
                        method(incomingRequest.method, OneShotRequestBody(body))
                    }
                }
                .build()
        } else {
            incomingRequest
        }
        val shouldHandleResponse = hasInternalMarker &&
            outboundRequest.method.equals("POST", ignoreCase = true) &&
            outboundRequest.url.pathSegments.lastOrNull() == "responses" &&
            outboundRequest.header("Accept-Encoding") != null
        if (!shouldHandleResponse) {
            return chain.proceed(outboundRequest)
        }

        val response = chain.proceed(outboundRequest)
        val deepSeek = attemptToken.startsWith("ds:")
        val oaiRequestId = if (deepSeek) null else response.headers("x-oai-request-id").firstOrNull(String::isNotBlank)
        val traceId = if (deepSeek) response.headers("x-ds-trace-id").firstOrNull(String::isNotBlank) else null
        val requestId = traceId ?: response.headers("x-request-id").firstOrNull(String::isNotBlank)
        val cfRay = response.headers("cf-ray").firstOrNull(String::isNotBlank)

        if (!response.promisesEntityBody()) {
            return response.newBuilder()
                .removeHeader(InternalResponseEncodingMarkerHeader)
                .build()
        }

        val encodings = response.headers("Content-Encoding")
            .flatMap { value -> value.split(',') }
            .map { it.trim().lowercase(Locale.ROOT) }
            .filter { it.isNotEmpty() }

        if (encodings.size > 1) {
            val status = response.code
            response.close()
            throw OpenAiResponseEncodingException(
                httpStatus = status,
                reason = OpenAiResponseEncodingErrorReason.Stacked,
                message = "Stacked OpenAI response Content-Encoding is not supported (HTTP $status).",
                requestId = requestId,
                oaiRequestId = oaiRequestId,
                cfRay = cfRay,
                responseEncoding = null,
            )
        }

        val encoding = encodings.singleOrNull()
        if (encoding == null || encoding == OpenAiHttpEncoding.Identity) {
            return response.newBuilder()
                .removeHeader(InternalResponseEncodingMarkerHeader)
                .header(InternalResponseEncodingMarkerHeader, OpenAiHttpEncoding.Identity)
                .build()
        }

        return when (encoding) {
            OpenAiHttpEncoding.Gzip -> wrapDecodedResponse(
                response = response,
                encodingName = OpenAiHttpEncoding.Gzip,
                attemptToken = attemptToken,
                requestId = requestId,
                oaiRequestId = oaiRequestId,
                cfRay = cfRay,
                openStream = { input -> GZIPInputStream(input) },
            )

            OpenAiHttpEncoding.Zstd -> {
                if (!zstdSupport.isAvailable()) {
                    val status = response.code
                    response.close()
                    throw OpenAiResponseEncodingException(
                        httpStatus = status,
                        reason = OpenAiResponseEncodingErrorReason.ZstdUnavailable,
                        message = "OpenAI response used zstd Content-Encoding, " +
                            "but zstd native decompression is unavailable in this process (HTTP $status).",
                        requestId = requestId,
                        oaiRequestId = oaiRequestId,
                        cfRay = cfRay,
                        responseEncoding = OpenAiHttpEncoding.Zstd,
                    )
                }
                wrapDecodedResponse(
                    response = response,
                    encodingName = OpenAiHttpEncoding.Zstd,
                    attemptToken = attemptToken,
                    requestId = requestId,
                    oaiRequestId = oaiRequestId,
                    cfRay = cfRay,
                    openStream = { input -> zstdSupport.openDecompressingStream(input) },
                )
            }

            else -> {
                val status = response.code
                response.close()
                throw OpenAiResponseEncodingException(
                    httpStatus = status,
                    reason = OpenAiResponseEncodingErrorReason.Unsupported,
                    message = "Unsupported OpenAI response Content-Encoding (HTTP $status).",
                    requestId = requestId,
                    oaiRequestId = oaiRequestId,
                    cfRay = cfRay,
                    responseEncoding = null,
                )
            }
        }
    }

    private fun wrapDecodedResponse(
        response: Response,
        encodingName: String,
        attemptToken: String?,
        requestId: String?,
        oaiRequestId: String?,
        cfRay: String?,
        openStream: (InputStream) -> InputStream,
    ): Response {
        val builder = response.newBuilder()
            .removeHeader(InternalResponseEncodingMarkerHeader)
            .removeHeader("Content-Encoding")
            .removeHeader("Content-Length")
            .header(InternalResponseEncodingMarkerHeader, encodingName)

        if (response.isZeroLengthEntity()) {
            return builder.build()
        }

        val wrappedBody = LazyDecodingResponseBody(
            delegate = response.body,
            encodingName = encodingName,
            httpStatus = response.code,
            requestId = requestId,
            oaiRequestId = oaiRequestId,
            cfRay = cfRay,
            openStream = openStream,
            onDecodeFailure = { failure -> decodingFailures.record(attemptToken, failure) },
        )
        return builder.body(wrappedBody).build()
    }
}

private class OneShotRequestBody(
    private val delegate: RequestBody,
) : RequestBody() {
    override fun contentType(): MediaType? = delegate.contentType()

    override fun contentLength(): Long = delegate.contentLength()

    override fun isOneShot(): Boolean = true

    override fun writeTo(sink: BufferedSink) {
        delegate.writeTo(sink)
    }
}

private fun Response.promisesEntityBody(): Boolean {
    if (request.method.equals("HEAD", ignoreCase = true)) return false
    if (code in 100..199 || code == 204 || code == 304) return false
    return true
}

private fun Response.isZeroLengthEntity(): Boolean {
    val isChunked = headers("Transfer-Encoding").any { value ->
        value.split(',').any { it.trim().equals("chunked", ignoreCase = true) }
    }
    return !isChunked && body.contentLength() == 0L
}

private class LazyDecodingResponseBody(
    private val delegate: ResponseBody,
    encodingName: String,
    httpStatus: Int,
    requestId: String?,
    oaiRequestId: String?,
    cfRay: String?,
    openStream: (InputStream) -> InputStream,
    onDecodeFailure: (OpenAiResponseEncodingException) -> Unit = {},
) : ResponseBody() {
    private val lazySource = LazyDecompressingSource(
        rawSource = delegate.source(),
        encodingName = encodingName,
        httpStatus = httpStatus,
        requestId = requestId,
        oaiRequestId = oaiRequestId,
        cfRay = cfRay,
        openStream = openStream,
        onDecodeFailure = onDecodeFailure,
    )
    private val bufferedSource: BufferedSource = lazySource.buffer()

    override fun contentType(): MediaType? = delegate.contentType()

    override fun contentLength(): Long = -1L

    override fun source(): BufferedSource = bufferedSource

    override fun close() {
        var firstFailure: Throwable? = null
        try {
            lazySource.close()
        } catch (failure: Throwable) {
            firstFailure = failure
        }
        try {
            delegate.close()
        } catch (failure: Throwable) {
            if (firstFailure == null) {
                firstFailure = failure
            } else {
                firstFailure.addSuppressed(failure)
            }
        }
        if (firstFailure != null) {
            throw firstFailure
        }
    }
}

internal class LazyDecompressingSource(
    private val rawSource: BufferedSource,
    private val encodingName: String,
    private val httpStatus: Int,
    private val requestId: String?,
    private val oaiRequestId: String?,
    private val cfRay: String?,
    private val openStream: (InputStream) -> InputStream,
    private val onDecodeFailure: (OpenAiResponseEncodingException) -> Unit = {},
) : Source {
    private val stateLock = Any()

    @Volatile
    private var closed: Boolean = false
    private var decodedStream: InputStream? = null
    private var decodedSource: Source? = null

    override fun read(sink: Buffer, byteCount: Long): Long {
        require(byteCount >= 0L) { "byteCount < 0: $byteCount" }
        if (byteCount == 0L) return 0L
        if (closed) throw IOException("Stream is closed.")

        return try {
            val source = ensureDecodedSource()
            source.read(sink, byteCount)
        } catch (failure: IOException) {
            if (closed) throw failure
            if (failure.isDecompressionFailure(encodingName)) {
                val encodingFailure = OpenAiResponseEncodingException(
                    httpStatus = httpStatus,
                    reason = OpenAiResponseEncodingErrorReason.DecodeFailed,
                    message = "Failed to decode $encodingName OpenAI response stream (HTTP $httpStatus).",
                    requestId = requestId,
                    oaiRequestId = oaiRequestId,
                    cfRay = cfRay,
                    responseEncoding = encodingName,
                    cause = failure,
                )
                onDecodeFailure(encodingFailure)
                runCatching { close() }
                throw encodingFailure
            }
            throw failure
        }
    }

    private fun ensureDecodedSource(): Source {
        synchronized(stateLock) {
            if (closed) throw IOException("Stream is closed.")
            decodedSource?.let { return it }
        }
        // Open outside stateLock so concurrent close() can abort rawSource without deadlocking
        // if the decoder header read blocks on socket I/O (e.g. GZIPInputStream).
        val createdStream = openStream(rawSource.inputStream())
        val createdSource = createdStream.source()
        synchronized(stateLock) {
            if (closed) {
                runCatching { createdStream.close() }
                runCatching { rawSource.close() }
                throw IOException("Stream is closed.")
            }
            decodedSource?.let { existing ->
                runCatching { createdStream.close() }
                return existing
            }
            decodedStream = createdStream
            decodedSource = createdSource
            return createdSource
        }
    }

    override fun timeout(): Timeout = rawSource.timeout()

    override fun close() {
        val streamToClose = synchronized(stateLock) {
            closed = true
            val existing = decodedStream
            decodedStream = null
            decodedSource = null
            existing
        }
        var firstFailure: Throwable? = null
        // Close rawSource first so any blocked native/GZIP read unblocks before stream.close()
        // acquires the decoder's internal monitor and frees JNI / Inflater resources.
        try {
            rawSource.close()
        } catch (failure: Throwable) {
            firstFailure = failure
        }
        if (streamToClose != null) {
            try {
                streamToClose.close()
            } catch (failure: Throwable) {
                if (firstFailure == null) {
                    firstFailure = failure
                } else {
                    firstFailure.addSuppressed(failure)
                }
            }
        }
        if (firstFailure != null) {
            throw firstFailure
        }
    }
}

private fun IOException.isDecompressionFailure(encodingName: String): Boolean = when {
    this is ZipException || this is EOFException -> true
    encodingName == OpenAiHttpEncoding.Zstd && this is ZstdIOException -> true
    else -> false
}
