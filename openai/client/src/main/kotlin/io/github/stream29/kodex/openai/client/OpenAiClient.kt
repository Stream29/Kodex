package io.github.stream29.kodex.openai.client

import io.github.stream29.kodex.openai.CodexAccountUsageResponse
import io.github.stream29.kodex.openai.CodexRateLimitResetConsumeRequest
import io.github.stream29.kodex.openai.CodexRateLimitResetConsumeResponse
import io.github.stream29.kodex.openai.CodexRateLimitResetCreditsResponse
import io.github.stream29.kodex.openai.CodexTokenUsageProfile
import io.github.stream29.kodex.openai.ImageEditRequest
import io.github.stream29.kodex.openai.ImageGenerationRequest
import io.github.stream29.kodex.openai.ImageResponse
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.ModelsResponse
import io.github.stream29.kodex.openai.OpenAiResponsesProtocol
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ReasoningEffortPreset
import io.github.stream29.kodex.openai.normalizeEffort
import io.github.stream29.kodex.openai.OpenAiError
import io.github.stream29.kodex.openai.OpenAiErrorResponse
import io.github.stream29.kodex.openai.OpenAiFailureDiagnostic
import io.github.stream29.kodex.openai.OpenAiFailureDiagnosticCarrier
import io.github.stream29.kodex.openai.codexTurnClientMetadataOrNull
import io.github.stream29.kodex.openai.escapeOpenAiDiagnosticText
import io.github.stream29.kodex.openai.OpenAiFailureTermination
import io.github.stream29.kodex.openai.OpenAiFailureReason
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiResult
import io.github.stream29.kodex.openai.OpenAiResultSerializer
import io.github.stream29.kodex.openai.OpenAiResponseResult
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.RemoteCompactionV2Response
import io.github.stream29.kodex.openai.Reasoning
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.ResponseInclude
import io.github.stream29.kodex.openai.ResponsesApiRequest
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.SearchRequest
import io.github.stream29.kodex.openai.SearchResponse
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.openai.TextControls
import io.github.stream29.kodex.openai.ToolChoice
import io.github.stream29.kodex.openai.ToolSpec
import io.github.stream29.kodex.openai.client.contract.ObservedResponseEvent
import io.github.stream29.kodex.openai.client.contract.OpenAiDiagnosticText
import io.github.stream29.kodex.openai.client.contract.OpenAiClient as OpenAiClientContract
import io.github.stream29.kodex.openai.client.contract.CatalogTransportDiagnostic
import io.github.stream29.kodex.openai.client.contract.CatalogTransportDiagnostic.ExceptionGroup
import io.github.stream29.kodex.openai.client.contract.OpenAiModelCatalogFetchResult
import io.github.stream29.kodex.openai.client.contract.OpenAiResponseHeaders
import io.github.stream29.kodex.openai.client.contract.TransportResponseStream
import io.github.stream29.kodex.openai.client.contract.encodeResponsesBody
import io.github.stream29.kodex.openai.client.contract.isResponseTerminal
import io.github.stream29.kodex.openai.client.contract.wireReasoning
import io.github.stream29.kodex.openai.client.contract.OpenAiResponsesTurnSession
import io.github.stream29.kodex.openai.client.contract.OpenAiRetryAfter
import io.github.stream29.kodex.openai.client.contract.RemoteCompactionPurpose
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.github.stream29.kodex.utils.ktorclientext.SseCompatibility
import io.github.stream29.kodex.utils.ktorclientext.postSseEventsWithHeaders
import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.call.body
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.client.plugins.HttpRequestRetry
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.api.createClientPlugin
import io.ktor.client.plugins.api.Send
import io.ktor.client.plugins.timeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.cookies.AcceptAllCookiesStorage
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.plugins.sse.SSE
import io.ktor.client.plugins.sse.SSEClientException
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.HttpRequestPipeline
import io.ktor.client.request.accept
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.prepareGet
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.request.url
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.request
import io.ktor.client.utils.unwrapCancellationException
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.sse.ServerSentEvent
import io.ktor.util.AttributeKey
import io.ktor.utils.io.InternalAPI
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.cancel
import io.ktor.utils.io.core.remaining
import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlin.coroutines.ContinuationInterceptor
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.transformWhile
import kotlinx.io.Buffer
import kotlinx.io.IOException
import kotlinx.io.InternalIoApi
import kotlinx.io.readByteArray
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.OkHttpClient
import java.net.ConnectException
import java.net.UnknownHostException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLException
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeSource

private val OpenAiStreamingRequestKey = AttributeKey<Unit>("OpenAiStreamingRequest")
private val OpenAiStreamingOwnerKey = AttributeKey<Job>("OpenAiStreamingOwner")
private val CompactionAttemptKey = AttributeKey<CompactionAttempt>("RemoteCompactionAttempt")
private val OpenAiResponseAttemptStartKey = AttributeKey<() -> Unit>("OpenAiResponseAttemptStart")
private val OpenAiTransportKey = AttributeKey<String>("OpenAiTransport")
private val OpenAiRequestModeKey = AttributeKey<String>("OpenAiRequestMode")
internal enum class ResponsesEndpoint { Responses, Models, Search }
private val EndpointKey = AttributeKey<ResponsesEndpoint>("ResponsesEndpoint")
private val ProtocolKey = AttributeKey<OpenAiResponsesProtocol>("ResponsesProtocol")
private fun interface OpenAiBeforeSendCheck {
    suspend fun check()
}

private val JsonHttpFailureKey = AttributeKey<OpenAiHttpStreamException>("OpenAiJsonHttpFailure")
private val OpenAiBeforeSendKey = AttributeKey<OpenAiBeforeSendCheck>("OpenAiBeforeSend")

private class OpenAiBeforeSendRejectedException(override val cause: Throwable) : RuntimeException(cause)

internal const val MaxOpenAiErrorBodyBytes: Long = 1024 * 1024
internal const val MaxOpenAiErrorJsonDepth: Int = 64
private const val MaxOpenAiErrorPreviewChars: Int = 512

// This interceptor runs inside HttpRequestRetry, where the response body is
// still available before a retry decision. Read it once and pass only the
// selected diagnostics to Ktor's retry classifier and to the stream consumer.
@OptIn(InternalAPI::class)
private val OpenAiPolicyGuard = createClientPlugin("OpenAiPolicyGuard") {
    client.requestPipeline.intercept(HttpRequestPipeline.State) {
        finalizeResponsesRequestEncodingHeaders(context)
    }
    on(Send) { request ->
        val text = request.diagnosticText()
        val owner = request.attributes.getOrNull(OpenAiStreamingOwnerKey)
        val observed = request.attributes.getOrNull(ObservedOpenAiCallKey)
        val attempt = request.attributes.getOrNull(CompactionAttemptKey)
        attempt?.bind(checkNotNull(owner), currentCoroutineContext().job)
        fun observe(action: ObservedOpenAiCall.() -> Unit) {
            if (observed == null) return
            if (attempt == null) observed.action() else attempt.update { observed.action() }
        }
        observe {
            beginAttempt(
                transport = request.attributes.getOrNull(OpenAiTransportKey),
                requestMode = request.attributes.getOrNull(OpenAiRequestModeKey),
            )
        }
        if (request.attributes.contains(NoClientResponsesRetryKey)) {
            request.headers[InternalOneShotRequestBodyHeader] = "1"
        }
        val decodingFailures = client.attributes.getOrNull(OpenAiResponseDecodingFailureStoreKey)
        val attemptToken = if (request.attributes.contains(OpenAiPreparedRequestBodyKey)) {
            val token = nextResponsesCompressionAttemptToken().let {
                if (request.attributes.getOrNull(ProtocolKey) == OpenAiResponsesProtocol.DeepSeekResponses) "ds:$it" else it
            }
            request.headers[InternalResponsesCompressionMarkerHeader] = token
            request.attributes.getOrNull(OpenAiResponseAttemptTokenRefKey)
                ?.getAndSet(token)
                ?.let { previous -> decodingFailures?.remove(previous) }
            token
        } else {
            null
        }
        request.attributes.getOrNull(OpenAiPreparedRequestBodyKey)?.let { prepared ->
            val requestMode = request.attributes.getOrNull(OpenAiRequestModeKey) ?: OpenAiRequestModeWireName.Full
            observe { requestCompression(
                rawBytes = prepared.rawByteCount,
                encodedBytes = prepared.encodedByteCount,
                encoding = prepared.sentCompression.wireName,
                downgradeReason = prepared.downgradeReason,
                requestMode = requestMode,
                fullRawBytes = prepared.rawByteCount.takeIf { requestMode == OpenAiRequestModeWireName.Full },
            ) }
        }
        try {
            val call = try {
                request.attributes.getOrNull(OpenAiBeforeSendKey)?.let { check ->
                    try {
                        check.check()
                    } catch (rejected: Throwable) {
                        if (rejected is CancellationException) throw rejected
                        throw OpenAiBeforeSendRejectedException(rejected)
                    }
                }
                request.attributes.getOrNull(OpenAiResponseAttemptStartKey)?.invoke()
                if (attempt != null) {
                    attempt.publish(client.attributes[CompactionListenersKey], checkNotNull(attemptToken))
                    currentCoroutineContext().ensureActive()
                }
                proceed(request)
            } catch (cause: Exception) {
                currentCoroutineContext().ensureActive()
                if (cause is CancellationException || cause is OpenAiBeforeSendRejectedException) throw cause
                val encodingFailure = cause.findResponseEncodingException()
                if (encodingFailure != null) {
                    observe { responseEncodingFailure(encodingFailure, text) }
                    attempt?.update { completedFailure = encodingFailure }
                    throw encodingFailure
                }
                val response = cause.openAiHttpResponse()
                if (response != null) {
                    observe { headers(
                        response.status.value,
                        response.headers,
                        text,
                        readResponseEncoding = request.attributes.contains(OpenAiPreparedRequestBodyKey),
                    ) }
                    if (request.attributes.contains(OpenAiStreamingRequestKey) && response.status.value !in 200..299) {
                        handleStreamingNonSuccessResponse(request, response, text, cause, owner, observed)
                    }
                }
                throw cause
            }
            val response = call.response
            observe { headers(
                response.status.value,
                response.headers,
                text,
                readResponseEncoding = request.attributes.contains(OpenAiPreparedRequestBodyKey),
            ) }
            if (response.status.value !in 200..299) {
                if (request.attributes.contains(OpenAiStreamingRequestKey)) {
                    handleStreamingNonSuccessResponse(request, response, text, owner = owner, observed = observed)
                } else if (request.attributes.contains(EndpointKey)) {
                    // Keep the HTTP status path (including Retry-After) and read the body once,
                    // before HttpRequestRetry decides whether to issue a second request.
                    response.request.attributes.put(JsonHttpFailureKey, response.httpFailure(text))
                }
            }
            call
        } catch (failure: Throwable) {
            decodingFailures?.remove(attemptToken)
            // Ordinary streams finalize once, after the collector has classified the failure.
            if (!request.attributes.contains(NoClientResponsesRetryKey)) observed?.endAttempt(failure, text)
            throw failure
        } finally {
            attempt?.unpublish()
        }
    }
}

private suspend fun handleStreamingNonSuccessResponse(
    request: HttpRequestBuilder,
    response: HttpResponse,
    text: OpenAiDiagnosticText,
    cause: Throwable? = null,
    owner: Job? = null,
    observed: ObservedOpenAiCall? = null,
): Nothing {
    val attempt = request.attributes.getOrNull(CompactionAttemptKey)
    val failure = response.httpFailure(text, cause, owner, attempt)
    fun recordDowngrade() {
        val reason = request.attributes.getOrNull(OpenAiCompressionDowngradeHandlerKey)?.invoke(failure)
        if (reason != null) observed?.compressionDowngrade(reason)
    }
    if (attempt == null) recordDowngrade() else attempt.update { recordDowngrade() }
    throw failure.asModerationFailureOrSelf()
}

@OptIn(InternalAPI::class, InternalIoApi::class)
internal suspend fun ByteReadChannel.readBoundedErrorBody(): ByteArray {
    val buffer = Buffer()
    while (buffer.size <= MaxOpenAiErrorBodyBytes && awaitContent()) {
        val count = minOf(readBuffer.remaining, MaxOpenAiErrorBodyBytes + 1 - buffer.size)
        readBuffer.readTo(buffer, count)
    }
    return buffer.readByteArray()
}

private fun HttpRequestBuilder.diagnosticText(): OpenAiDiagnosticText =
    OpenAiDiagnosticText(headers[HttpHeaders.Authorization]?.substringAfter(' ', ""))

internal fun HttpClientConfig<*>.installOpenAiRetry(retry: OpenAiClientRetryConfig) {
    install(HttpRequestRetry) {
        maxRetries = retry.maxRetries
        retryIf { request, response ->
            val failure = response.request.attributes.getOrNull(JsonHttpFailureKey)
            val catalogBackoff = request.attributes.getOrNull(EndpointKey) == ResponsesEndpoint.Models &&
                response.status == HttpStatusCode.TooManyRequests && failure?.retryAfter != null
            if (request.attributes.contains(NoClientResponsesRetryKey) ||
                catalogBackoff || failure?.bodyLimitExceeded == true ||
                failure?.failureDiagnostic?.reason?.isTerminalNonRetryable() == true) {
                false
            } else {
                response.status.isRetryableOpenAiStatus(retry)
            }
        }
        retryOnExceptionIf { request, cause ->
            if (cause is OpenAiBeforeSendRejectedException || request.attributes.contains(NoClientResponsesRetryKey)) {
                false
            } else {
                cause.isRetryableOpenAiException(retry)
            }
        }
        exponentialDelay(
            baseDelayMs = retry.baseDelayMillis,
            maxDelayMs = retry.maxDelayMillis,
            randomizationMs = retry.randomizationMillis,
        )
    }
    install(OpenAiPolicyGuard)
}

// Disable Ktor retries and post-send OkHttp body replay without disabling connection recovery.
private val NoClientResponsesRetryKey = AttributeKey<Unit>("NoClientResponsesRetry")

internal fun HttpClientConfig<*>.configureOpenAiClient(config: OpenAiClientConfig) {
    installOpenAiRetry(config.retry)
    install(HttpTimeout) {
        connectTimeoutMillis = 15_000
        requestTimeoutMillis = config.requestTimeoutMillis
        socketTimeoutMillis = config.requestTimeoutMillis
    }
    install(ContentNegotiation) {
        json(OpenAiJsonCodec)
    }
    install(HttpCookies) {
        storage = AcceptAllCookiesStorage()
    }
    install(SSE)
    install(SseCompatibility)
    defaultRequest {
        if (HttpHeaders.UserAgent !in headers) headers[HttpHeaders.UserAgent] = config.userAgent
    }
}

public class OpenAiClient internal constructor(
    private val config: OpenAiClientConfig,
    private val transportObserver: OpenAiTransportObserver?,
    private val zstdSupport: OpenAiZstdSupport,
    internal val clock: TimeSource.WithComparableMarks = TimeSource.Monotonic,
    internal val webSocketEngineMaxMessageBytes: Long = OkHttpWebSocketMaxMessageBytes,
    configureOkHttp: OkHttpClient.Builder.() -> Unit = {},
) : OpenAiClientContract {
    public constructor(
        config: OpenAiClientConfig = OpenAiClientConfig(),
        transportObserver: OpenAiTransportObserver? = null,
    ) : this(
        config = config,
        transportObserver = transportObserver,
        zstdSupport = ProcessOpenAiZstdSupport,
    )

    internal val clientConfig: OpenAiClientConfig
        get() = config

    private val requestCompressionOverrides: Map<OpenAiCompressionEndpoint, OpenAiRequestCompression> =
        Collections.unmodifiableMap(LinkedHashMap(config.requestCompressionOverrides))

    internal val wsEndpointOverridesSnapshot: Map<OpenAiCompressionEndpoint, Boolean> =
        Collections.unmodifiableMap(LinkedHashMap(config.responsesWebSocketEndpointOverrides))

    private val rejectedCompressionEndpoints: MutableSet<OpenAiCompressionEndpoint> =
        ConcurrentHashMap.newKeySet()

    private val privateEngine: OpenAiPrivateEngine = createOpenAiPrivateEngine(
        config = config,
        zstdSupport = zstdSupport,
        configureOkHttp = configureOkHttp,
    )

    private val httpClient: HttpClient
        get() = privateEngine.httpClient

    internal val webSocketClient: OkHttpClient
        get() = privateEngine.webSocketOkHttpClient

    private val closed: AtomicBoolean = AtomicBoolean(false)
    private val activeTurnSessions: MutableSet<OpenAiResponsesTurnSessionImpl> = ConcurrentHashMap.newKeySet()
    private val closeSchedulerLazy: Lazy<ScheduledExecutorService> = lazy {
        Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "kodex-openai-ws-close").apply { isDaemon = true }
        }
    }

    internal fun isClosed(): Boolean = closed.get()

    internal fun webSocketCloseScheduler(): ScheduledExecutorService = closeSchedulerLazy.value

    override suspend fun fetchModelCatalog(target: ProviderTarget): OpenAiModelCatalogFetchResult {
        var text = OpenAiDiagnosticText(target.bearerToken)
        var stage = CatalogTransportDiagnostic.Stage.Prepare
        return try {
            val request = httpClient.prepareGet(endpoint(target, "models")) {
                authenticate(target, endpoint = ResponsesEndpoint.Models)
                text = diagnosticText()
                accept(ContentType.Application.Json)
                if (shouldSendCodexClientVersion(target)) {
                    parameter("client_version", config.clientVersion)
                }
            }
            stage = CatalogTransportDiagnostic.Stage.Execute
            request.execute { response ->
                stage = CatalogTransportDiagnostic.Stage.Response
                if (response.status == HttpStatusCode.OK) {
                    if (response.headers[HttpHeaders.ContentRange] != null) {
                        reportModelCatalogDecodeFailure("Unexpected Content-Range header on HTTP 200 /models response.")
                    } else {
                        decodeModelCatalogSuccessBody(
                            response.bodyAsText(), text, target.protocol,
                        )
                    }
                } else if (response.status.value in 200..299) {
                    reportModelCatalogDecodeFailure("Expected HTTP 200 for /models response, got ${response.status.value}.")
                } else {
                    val failure = response.request.attributes[JsonHttpFailureKey]
                    OpenAiModelCatalogFetchResult.HttpFailure(
                        statusCode = response.status.value,
                        retryAfter = if (response.status == HttpStatusCode.TooManyRequests) {
                            failure.retryAfter
                        } else null,
                        diagnostic = failure.failureDiagnostic,
                    )
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            modelCatalogTransportFailure(failure, text, stage)
        }
    }

    override suspend fun getCodexAccountUsage(target: ProviderTarget): OpenAiResponseResult<CodexAccountUsageResponse> {
        val response = httpClient.get(accountEndpoint(target, "wham/usage")) {
            authenticate(target)
            accept(ContentType.Application.Json)
        }
        return response.httpStatusResponseResult(CodexAccountUsageResponse.serializer())
    }

    override suspend fun listCodexRateLimitResetCredits(
        target: ProviderTarget,
    ): OpenAiResponseResult<CodexRateLimitResetCreditsResponse> {
        val response = httpClient.get(accountEndpoint(target, "wham/rate-limit-reset-credits")) {
            authenticate(target)
            accept(ContentType.Application.Json)
        }
        return response.httpStatusResponseResult(CodexRateLimitResetCreditsResponse.serializer())
    }

    override suspend fun consumeCodexRateLimitResetCredit(
        request: CodexRateLimitResetConsumeRequest,
        target: ProviderTarget,
    ): OpenAiResponseResult<CodexRateLimitResetConsumeResponse> {
        val response = httpClient.post(accountEndpoint(target, "wham/rate-limit-reset-credits/consume")) {
            authenticate(target)
            // Neither Ktor nor OkHttp may replay a reset after an ambiguous response.
            attributes.put(NoClientResponsesRetryKey, Unit)
            accept(ContentType.Application.Json)
            contentType(ContentType.Application.Json)
            setBody(request)
        }
        return response.httpStatusResponseResult(CodexRateLimitResetConsumeResponse.serializer())
    }

    override suspend fun getCodexTokenUsageProfile(target: ProviderTarget): OpenAiResponseResult<CodexTokenUsageProfile> {
        val response = httpClient.get(accountEndpoint(target, "wham/profiles/me")) {
            authenticate(target)
            accept(ContentType.Application.Json)
        }
        return response.httpStatusResponseResult(CodexTokenUsageProfile.serializer())
    }

    override fun openResponsesTurnSession(): OpenAiResponsesTurnSession {
        check(!closed.get()) { "OpenAiClient is closed." }
        val session = OpenAiResponsesTurnSessionImpl(
            client = this,
            onClose = { activeTurnSessions.remove(it) },
        )
        activeTurnSessions.add(session)
        if (closed.get()) {
            activeTurnSessions.remove(session)
            session.closeImmediately()
            throw IllegalStateException("OpenAiClient is closed.")
        }
        return session
    }

    override suspend fun createResponse(
        model: OpenAiModelId,
        input: List<ResponseItem>,
        instructions: String,
        store: Boolean,
        previousResponseId: String?,
        tools: List<ToolSpec>,
        toolChoice: ToolChoice,
        parallelToolCalls: Boolean,
        reasoning: Reasoning,
        include: Set<ResponseInclude>,
        serviceTier: ServiceTier?,
        promptCacheKey: String?,
        text: TextControls,
        installationId: String?,
        sessionId: String?,
        threadId: String?,
        turnId: String?,
        windowId: String?,
        threadSource: String?,
        turnTrigger: String?,
        turnState: String?,
        onResponseHeaders: suspend (OpenAiResponseHeaders) -> Unit,
        target: ProviderTarget,
        beforeSend: (suspend () -> Unit)?,
    ): Flow<ResponsesStreamEvent> {
        val request = projectResponsesApiRequest(
            protocol = target.protocol,
            model = model,
            input = input,
            instructions = instructions,
            store = store,
            previousResponseId = previousResponseId,
            tools = tools,
            toolChoice = toolChoice,
            parallelToolCalls = parallelToolCalls,
            reasoning = reasoning,
            include = include,
            serviceTier = serviceTier,
            promptCacheKey = promptCacheKey,
            text = text,
            installationId = installationId,
            sessionId = sessionId,
            threadId = threadId,
            turnId = turnId,
            windowId = windowId,
            threadSource = threadSource,
            turnTrigger = turnTrigger,
            turnState = turnState,
        )
        val observed = streamResponsesOverHttpSse(
            request = request,
            turnState = turnState.takeUnless { target.protocol == OpenAiResponsesProtocol.DeepSeekResponses },
            onResponseHeaders = onResponseHeaders,
            target = target,
            existingObservation = null,
            beforeSend = beforeSend,
        )
        val wire = observed.map { it.event }
        return object : Flow<ResponsesStreamEvent> by wire, TransportResponseStream {
            override val eventsWithObservations: Flow<ObservedResponseEvent> = observed
        }
    }

    internal suspend fun beginResponsesObservation(
        request: ResponsesApiRequest,
        target: ProviderTarget,
        hasTurnState: Boolean,
    ): ObservedOpenAiCall? {
        val context = currentCoroutineContext()
        val trace = context[ResponsesRequestTrace]
        if (trace == null && transportObserver == null) return null
        val operation = context[OpenAiOperationContext]?.operation ?: OpenAiOperation.Responses
        return transportObserver.begin(request, target, operation, hasTurnState, trace, clock)
    }

    internal fun streamResponsesOverHttpSse(
        request: ResponsesApiRequest,
        turnState: String?,
        onResponseHeaders: suspend (OpenAiResponseHeaders) -> Unit,
        target: ProviderTarget,
        existingObservation: ObservedOpenAiCall? = null,
        beforeSend: (suspend () -> Unit)? = null,
    ): Flow<ObservedResponseEvent> = flow {
        val requestMode = if (request.previousResponseId.isNullOrBlank()) {
            OpenAiRequestModeWireName.Full
        } else {
            OpenAiRequestModeWireName.Incremental
        }
        val ownsObservation = existingObservation == null
        val telemetry = existingObservation ?: beginResponsesObservation(request, target, turnState != null)
        var finalFailure: Throwable? = null
        var text = OpenAiDiagnosticText()
        var acceptedStatus: Int? = null
        var providerRequestId: String? = null
        var currentHeaders: OpenAiResponseHeaders? = null
        var observedResponseId: String? = null
        var protocol = OpenAiResponsesProtocol.Unknown
        val observation = ResponseAttemptObservation()
        try {
            telemetry?.prepareSse()
            val prepared = prepareResponsesRequest(request, target)
            val zstdAvailable = zstdSupport.isAvailable()
            val beforeSendContext = currentCoroutineContext().minusKey(Job).minusKey(ContinuationInterceptor)
            val events = httpClient.postResponsesSseFrames(
                socketTimeoutMillis = maxOf(config.sseSocketTimeoutMillis, config.sseIdleTimeoutMillis),
                observed = telemetry,
                onResponseStatus = { acceptedStatus = it.value },
                onResponseHeaders = { headers ->
                    providerRequestId = headers.providerRequestId(protocol)?.let(text::clean)
                    val snapshot = OpenAiResponseHeaders(
                        turnState = headers.firstNonBlank(HeaderCodexTurnState)
                            .takeUnless { protocol == OpenAiResponsesProtocol.DeepSeekResponses },
                        requestId = providerRequestId,
                        httpStatus = acceptedStatus,
                        retryAfter = parseRetryAfterHeader(headers.firstNonBlank(HttpHeaders.RetryAfter)),
                    )
                    currentHeaders = snapshot
                    onResponseHeaders(snapshot)
                },
                transformOnRead = { frame ->
                    val receivedAt = clock.markNow()
                    telemetry?.inbound(receivedAt)
                    ReceivedResponseFrame(receivedAt, frame.data)
                },
            ) {
                authenticate(target, endpoint = ResponsesEndpoint.Responses)
                url(endpoint(target, "responses"))
                attributes.put(OpenAiRequestModeKey, requestMode)
                applyCodexResponsesHeaders(request, turnState) { name, value -> headers[name] = value }
                applyResponsesCompression(prepared, zstdAvailable)
                if (beforeSend != null) {
                    attributes.put(OpenAiBeforeSendKey, OpenAiBeforeSendCheck { withContext(beforeSendContext) { beforeSend() } })
                }
                protocol = attributes.getOrNull(ProtocolKey) ?: OpenAiResponsesProtocol.Unknown
                text = diagnosticText()
                attributes.put(OpenAiResponseAttemptStartKey) {
                    val at = clock.markNow()
                    observation.requestSentAt = at
                    telemetry?.submitting(at)
                }
            }
                .takeWhile { it.data != "[DONE]" }
                .mapNotNull { frame ->
                    val data = frame.data ?: return@mapNotNull null
                    val decoded = decodeObservedResponseEvent(data)
                    val event = decoded.event
                    telemetry?.event(event, text, frame.receivedAt)
                    val responseId = event.responseIdentifier()
                    if (!responseId.isNullOrEmpty() && responseId != observedResponseId) {
                        observedResponseId = text.clean(responseId)
                    }
                    event.moderationFailureOrNull(
                        httpStatus = acceptedStatus,
                        requestId = providerRequestId,
                        responseId = observedResponseId?.takeIf { it.isNotEmpty() },
                        text = text,
                    )?.let { throw it }
                    if (event is ResponsesStreamEvent.Metadata && protocol != OpenAiResponsesProtocol.DeepSeekResponses) {
                        event.headers?.firstNonBlankHeader(HeaderCodexTurnState)?.let { updated ->
                            val snapshot = (currentHeaders ?: OpenAiResponseHeaders(null, providerRequestId, acceptedStatus))
                                .copy(turnState = updated)
                            currentHeaders = snapshot
                            onResponseHeaders(snapshot)
                        }
                    }
                    observation.observe(decoded, frame.receivedAt)
                }
                .transformWhile { observed ->
                    emit(observed)
                    !observed.event.isResponseTerminal()
                }
                .withSseIdleTimeout(config.sseIdleTimeoutMillis, telemetry, clock)
                .catch { cause ->
                    currentCoroutineContext().ensureActive()
                    if (cause is CancellationException) throw cause
                    if (cause is OpenAiBeforeSendRejectedException) throw cause.cause
                    val root = cause.openAiRootCause()
                    if (root is CancellationException) throw root
                    if (root is OpenAiBeforeSendRejectedException) throw root.cause
                    if (cause !is Exception) throw cause
                    if (cause is OpenAiModerationBlockedException) throw cause
                    if (root is OpenAiModerationBlockedException) throw root
                    val failure = cause.normalizedStreamingFailure(text)
                    val http = failure as? OpenAiHttpStreamException
                    if (failure is OpenAiModerationBlockedException) throw failure
                    if (failure.isRetryableOpenAiException(config.retry)) {
                        val diagnostic = http?.failureDiagnostic ?: OpenAiFailureDiagnostic(
                            termination = OpenAiFailureTermination.TransportError,
                            httpStatus = acceptedStatus,
                            requestId = providerRequestId,
                            responseId = observedResponseId,
                            errorMessage = text.rawCauseSummary(failure),
                        )
                        throw OpenAiRetryableStreamException(
                            diagnostic = diagnostic,
                            cause = failure,
                            retryAfter = http?.retryAfter,
                        )
                    }
                    if (http != null) throw http
                    val encodingFailure = failure.findResponseEncodingException()
                    val failureStatus = acceptedStatus ?: encodingFailure?.httpStatus
                    val failureRequestId = providerRequestId
                        ?: encodingFailure?.providerRequestId?.takeIf(String::isNotEmpty)?.let(text::clean)
                    val safeCause = encodingFailure?.sanitizedWith(text) ?: text.cause(failure)
                    throw OpenAiStreamException(failureStatus, safeCause).apply {
                        failureDiagnostic = failureDiagnostic?.copy(
                            requestId = failureRequestId,
                            responseId = observedResponseId,
                            errorMessage = text.rawCauseSummary(failure),
                        )
                    }
                }
            emitAll(events)
        } catch (failure: Throwable) {
            finalFailure = failure
            throw failure
        } finally {
            if (ownsObservation) {
                telemetry?.finish(finalFailure, text)
            } else {
                telemetry?.endAttempt(finalFailure, text)
            }
        }
    }

    override suspend fun createRemoteCompactionV2Response(
        request: ResponsesApiRequest,
        target: ProviderTarget,
        purpose: RemoteCompactionPurpose,
        beforeSend: (suspend () -> Unit)?,
    ): RemoteCompactionV2Response {
        val protocol = target.protocol
        require(protocol != OpenAiResponsesProtocol.DeepSeekResponses) { "DeepSeek does not support remote compaction." }
        val wireRequest = request.copy(reasoning = protocol.wireReasoning(request.reasoning))
        val prepared = prepareResponsesRequest(wireRequest, target)
        val zstdAvailable = zstdSupport.isAvailable()
        val diagnosticText = OpenAiDiagnosticText(target.bearerToken)
        val observed = transportObserver?.begin(wireRequest, target, OpenAiOperation.Compaction, false, clock = clock)
        var finalFailure: Throwable? = null
        try {
            return retryOpenAiStreamingTransportWithBudget(
                retry = config.retry.copy(maxRetries = minOf(
                    config.remoteCompactionMaxRetries,
                    if (purpose == RemoteCompactionPurpose.Manual) 1 else 0,
                )),
            ) { budget ->
                budget.text = diagnosticText
                val attempt = CompactionAttempt(purpose, prepared, clock.markNow())
                budget.attempt = attempt
                var attemptFailure: Throwable? = null
                val beforeSendContext = currentCoroutineContext().minusKey(Job).minusKey(ContinuationInterceptor)
                try {
                    httpClient.streamRemoteCompactionEvents(
                        budget = budget,
                        attempt = attempt,
                        socketTimeoutMillis = maxOf(config.sseSocketTimeoutMillis, config.sseIdleTimeoutMillis),
                        observed = observed,
                        idleTimeoutMillis = config.sseIdleTimeoutMillis,
                        clock = clock,
                    ) {
                        authenticate(target)
                        url(endpoint(target, "responses"))
                        headers[HeaderCodexBetaFeatures] = RemoteCompactionV2Feature
                        applyCodexResponsesHeaders(wireRequest) { name, value -> headers[name] = value }
                        applyResponsesCompression(prepared, zstdAvailable)
                        if (beforeSend != null) {
                            attributes.put(OpenAiBeforeSendKey, OpenAiBeforeSendCheck { withContext(beforeSendContext) { beforeSend() } })
                        }
                    }.collectRemoteCompactionV2Response(text = diagnosticText)
                } catch (failure: Throwable) {
                    try {
                        currentCoroutineContext().ensureActive()
                    } catch (cancelled: CancellationException) {
                        attemptFailure = cancelled
                        throw cancelled
                    }
                    if (failure is OpenAiBeforeSendRejectedException) {
                        attemptFailure = failure.cause
                        throw failure.cause
                    }
                    val resolved = attempt.resolve(failure)
                    attemptFailure = resolved
                    throw resolved
                } finally {
                    attempt.close()
                    observed?.endAttempt(attemptFailure?.openAiRootCause(), budget.text)
                }
            }
        } catch (failure: Throwable) {
            finalFailure = failure
            throw failure
        } finally {
            observed?.finish(finalFailure)
        }
    }

    override suspend fun generateImage(
        request: ImageGenerationRequest,
        target: ProviderTarget,
    ): OpenAiResponseResult<ImageResponse> {
        val response = httpClient.post(endpoint(target, "images", "generations")) {
            imageRequestTimeout()
            authenticate(target)
            accept(ContentType.Application.Json)
            contentType(ContentType.Application.Json)
            setBody(request)
        }
        return response.openAiResponseResult(ImageResponse.serializer())
    }

    override suspend fun editImage(
        request: ImageEditRequest,
        target: ProviderTarget,
    ): OpenAiResponseResult<ImageResponse> {
        val response = httpClient.post(endpoint(target, "images", "edits")) {
            imageRequestTimeout()
            authenticate(target)
            accept(ContentType.Application.Json)
            contentType(ContentType.Application.Json)
            setBody(request)
        }
        return response.openAiResponseResult(ImageResponse.serializer())
    }

    override suspend fun search(
        request: SearchRequest,
        target: ProviderTarget,
    ): OpenAiResponseResult<SearchResponse> {
        val protocol = target.protocol
        require(protocol != OpenAiResponsesProtocol.DeepSeekResponses || request.reasoning != null) {
            "DeepSeek search requires an explicit reasoning effort."
        }
        val reasoning = request.reasoning?.let(protocol::wireReasoning)
        return httpClient.preparePost(endpoint(target, "alpha", "search")) {
            authenticate(target, endpoint = ResponsesEndpoint.Search)
            accept(ContentType.Application.Json)
            contentType(ContentType.Application.Json)
            if (protocol != OpenAiResponsesProtocol.DeepSeekResponses) {
                headers[HttpHeaders.OpenAiSearchVersion] = config.clientVersion
            }
            setBody(request.copy(reasoning = reasoning))
        }.execute { response ->
            val result = response.openAiResponseResult(SearchResponse.serializer())
            if (result !is OpenAiResult.Failure || result.error.diagnostic != null) return@execute result
            // A 2xx JSON error bypasses the HTTP failure interceptor. Preserve its headers and
            // protect every selected field before it can enter an exception or a CLI diagnostic.
            val text = OpenAiDiagnosticText(target.bearerToken)
            val error = result.error
            val diagnostic = OpenAiFailureDiagnostic(
                termination = OpenAiFailureTermination.ResponseFailed,
                httpStatus = response.status.value,
                requestId = if (protocol == OpenAiResponsesProtocol.DeepSeekResponses) response.headers.providerRequestId(protocol)
                    else response.headers.firstNonBlank("x-request-id"),
                oaiRequestId = response.headers.firstNonBlank("x-oai-request-id"),
                cfRay = response.headers.firstNonBlank("cf-ray"),
            ).cleanWith(text)
            OpenAiResult.Failure(error.copy(
                diagnostic = diagnostic,
                error = error.error?.let {
                    OpenAiError(it.message?.let(text::clean), it.code?.let(text::clean), it.type?.let(text::clean))
                },
                code = error.code?.let(text::clean),
                type = error.type?.let(text::clean),
                message = error.message?.let(text::clean),
                detail = error.detail?.let(text::clean),
            ))
        }
    }

    override fun close() {
        closed.set(true)
        val sessions = activeTurnSessions.toList()
        activeTurnSessions.clear()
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
        for (session in sessions) {
            closeStep { session.closeImmediately() }
        }
        if (closeSchedulerLazy.isInitialized()) {
            closeStep { closeSchedulerLazy.value.shutdownNow() }
        }
        closeStep { privateEngine.close() }
        if (firstFailure != null) {
            throw firstFailure
        }
    }

    private fun prepareResponsesRequest(
        request: ResponsesApiRequest,
        target: ProviderTarget,
    ): PreparedResponsesRequestBody {
        return prepareResponsesRequestBodyBytes(
            rawBytes = request.encodeResponsesBody(target.protocol),
            target = target,
            overrides = requestCompressionOverrides,
            rejectedEndpoints = rejectedCompressionEndpoints,
            zstdSupport = zstdSupport,
        )
    }

    private fun HttpRequestBuilder.applyResponsesCompression(
        prepared: PreparedResponsesRequestBody,
        zstdAvailable: Boolean = zstdSupport.isAvailable(),
    ) {
        val endpoint = prepared.endpoint
        val downgradeHandler: ((OpenAiHttpStreamException) -> String?)? =
            if (prepared.sentCompression != OpenAiRequestCompression.Identity && endpoint != null) {
                { failure ->
                    classifyRequestCompressionRejection(prepared, failure)?.also {
                        if (endpoint == DefaultCodexResponsesEndpoint || endpoint in requestCompressionOverrides) {
                            rejectedCompressionEndpoints.add(endpoint)
                        }
                    }
                }
            } else {
                null
            }
        applyPreparedResponsesRequestBody(
            prepared = prepared,
            zstdAvailable = zstdAvailable,
            downgradeHandler = downgradeHandler,
        )
    }

    private fun endpoint(target: ProviderTarget, vararg pathSegments: String): String {
        val base = target.baseUrl.trimEnd('/')
        val suffix = pathSegments.joinToString("/") { it.trim('/') }.trimStart('/')
        return if (suffix.isEmpty()) base else "$base/$suffix"
    }

    private fun accountEndpoint(target: ProviderTarget, path: String): String {
        val base = (target.accountBaseUrl ?: config.accountBaseUrl).trimEnd('/')
        return "$base/${path.trimStart('/')}"
    }

    private fun shouldSendCodexClientVersion(target: ProviderTarget): Boolean =
        target.protocol != OpenAiResponsesProtocol.DeepSeekResponses && !target.chatGptAccountId.isNullOrBlank()

    private fun HttpRequestBuilder.imageRequestTimeout() {
        timeout {
            requestTimeoutMillis = config.imageRequestTimeoutMillis
            socketTimeoutMillis = config.imageRequestTimeoutMillis
        }
    }

    private fun HttpRequestBuilder.authenticate(
        target: ProviderTarget,
        endpoint: ResponsesEndpoint? = null,
    ) {
        if (endpoint != null) attributes.put(EndpointKey, endpoint)
        attributes.put(ProtocolKey, target.protocol)
        bearerAuth(target.bearerToken)
        if (target.protocol == OpenAiResponsesProtocol.DeepSeekResponses) {
            headers[HttpHeaders.UserAgent] = "Kodex"
            return
        }
        headers[HttpHeaders.CodexOriginator] = config.originator
        target.chatGptAccountId?.takeIf(String::isNotBlank)?.let { accountId ->
            headers[HttpHeaders.ChatGptAccountId] = accountId
        }
    }
}

/** @param serviceTier Special Codex routing, or `null` to omit `service_tier`. */
internal fun projectResponsesApiRequest(
    model: OpenAiModelId,
    input: List<ResponseItem>,
    instructions: String = "",
    store: Boolean = false,
    previousResponseId: String? = null,
    tools: List<ToolSpec> = emptyList(),
    toolChoice: ToolChoice = ToolChoice.Auto,
    parallelToolCalls: Boolean = false,
    reasoning: Reasoning = Reasoning(),
    include: Set<ResponseInclude> = emptySet(),
    serviceTier: ServiceTier? = null,
    promptCacheKey: String? = null,
    text: TextControls = TextControls(),
    installationId: String? = null,
    sessionId: String? = null,
    threadId: String? = null,
    turnId: String? = null,
    windowId: String? = null,
    threadSource: String? = null,
    turnTrigger: String? = null,
    turnState: String? = null,
    protocol: OpenAiResponsesProtocol = OpenAiResponsesProtocol.ChatGptOAuth,
): ResponsesApiRequest = ResponsesApiRequest(
    model = model,
    input = input,
    instructions = instructions,
    store = store,
    previousResponseId = previousResponseId,
    tools = tools,
    toolChoice = toolChoice,
    parallelToolCalls = parallelToolCalls && protocol != OpenAiResponsesProtocol.DeepSeekResponses,
    reasoning = protocol.wireReasoning(reasoning),
    include = include,
    serviceTier = serviceTier,
    promptCacheKey = if (protocol == OpenAiResponsesProtocol.DeepSeekResponses) null else promptCacheKey ?: threadId,
    text = text,
    clientMetadata = if (protocol == OpenAiResponsesProtocol.DeepSeekResponses) null else codexTurnClientMetadataOrNull(
        json = OpenAiJsonCodec,
        installationId = installationId,
        sessionId = sessionId,
        threadId = threadId,
        turnId = turnId,
        windowId = windowId,
        threadSource = threadSource,
        turnTrigger = turnTrigger,
        turnState = turnState,
    ),
)

private const val RemoteCompactionV2Feature: String = "remote_compaction_v2"
private const val HeaderCodexBetaFeatures: String = "x-codex-beta-features"
private const val HeaderCodexRoutingHint: String = "x-codex-routing-hint"
private const val HeaderCodexInstallationId: String = "x-codex-installation-id"
private const val HeaderCodexTurnMetadata: String = "x-codex-turn-metadata"
private const val HeaderCodexWindowId: String = "x-codex-window-id"
internal const val HeaderCodexTurnState: String = "x-codex-turn-state"

/** Derive attribution and routing from the body snapshot; turn state is transport-only. */
internal fun applyCodexResponsesHeaders(
    request: ResponsesApiRequest,
    turnState: String? = null,
    putHeader: (name: String, value: String) -> Unit,
) {
    request.clientMetadata?.installationId?.let { putHeader(HeaderCodexInstallationId, it) }
    request.clientMetadata?.turnMetadata?.let { putHeader(HeaderCodexTurnMetadata, it) }
    request.clientMetadata?.windowId?.let { putHeader(HeaderCodexWindowId, it) }
    turnState?.let { putHeader(HeaderCodexTurnState, it) }
    val tier = request.serviceTier
    if (tier == ServiceTier.Ultrafast) {
        putHeader(HeaderCodexRoutingHint, "model=${request.model.value};tier=${tier.requestValue}")
    }
}

private fun <T> HttpClient.postResponsesSseFrames(
    socketTimeoutMillis: Long,
    observed: ObservedOpenAiCall?,
    onResponseStatus: suspend (HttpStatusCode) -> Unit,
    onResponseHeaders: suspend (Headers) -> Unit,
    transformOnRead: (ServerSentEvent) -> T,
    configureRequest: HttpRequestBuilder.() -> Unit,
): Flow<T> = flow {
    val decodingFailures = attributes.getOrNull(OpenAiResponseDecodingFailureStoreKey)
    val attemptTokenRef = AtomicReference<String?>(null)
    // The idle-timeout producer owns the read, including any blocked HTTP error body.
    val owner = currentCoroutineContext().job
    try {
        emitAll(
            postSseEventsWithHeaders(
                socketTimeoutMillis = socketTimeoutMillis,
                onResponseStatus = onResponseStatus,
                onResponseHeaders = onResponseHeaders,
                transformOnRead = transformOnRead,
                configureRequest = {
                    configureRequest()
                    attributes.put(NoClientResponsesRetryKey, Unit)
                    attributes.put(OpenAiStreamingRequestKey, Unit)
                    attributes.put(OpenAiStreamingOwnerKey, owner)
                    attributes.put(OpenAiResponseAttemptTokenRefKey, attemptTokenRef)
                    attributes.put(OpenAiTransportKey, OpenAiTransportWireName.HttpSse)
                    observed?.let { attributes.put(ObservedOpenAiCallKey, it) }
                },
            ),
        )
        // Ktor SSE can report an in-stream decompression failure as a clean EOF.
        attemptTokenRef.getAndSet(null)?.let { token ->
            decodingFailures?.consume(token)?.let { throw it }
        }
    } finally {
        attemptTokenRef.getAndSet(null)?.let { token ->
            decodingFailures?.remove(token)
        }
    }
}

private val RemoteCompactionLogger: KLogger by lazy {
    KotlinLogging.logger {}
}

/** Ktor creates the SSE session in the client scope. That job may outlive its waiting producer. */
internal class CompactionAttempt(
    private val purpose: RemoteCompactionPurpose,
    prepared: PreparedResponsesRequestBody,
    private val start: ComparableTimeMark,
) : okhttp3.EventListener() {
    private val rawBytes = prepared.rawByteCount
    private val encodedBytes = prepared.encodedByteCount
    private val encoding = prepared.sentCompression.wireName
    private var closed = false
    private var owner: Job? = null
    private var removeListener: (() -> Unit)? = null
    private var phase = "started"
    private val times = mutableMapOf<String, Long>()
    private var written: Long? = null
    private var status: Int? = null
    private var bodyResult: String? = null
    private var pendingHttp: ((OpenAiSseIdleTimeoutException) -> OpenAiHttpStreamException)? = null
    var completedFailure: Throwable? = null

    @OptIn(InternalCoroutinesApi::class)
    @Synchronized
    fun bind(producer: Job, execution: Job) {
        if (closed) throw CancellationException("Compaction attempt closed")
        producer.ensureActive()
        execution.ensureActive()
        owner = producer
        val bridge = producer.invokeOnCompletion(onCancelling = true) { cause ->
            if (cause != null) execution.cancel()
        }
        execution.invokeOnCompletion { bridge.dispose() }
        producer.ensureActive()
    }

    @Synchronized
    fun publish(listeners: ConcurrentHashMap<String, okhttp3.EventListener>, token: String) {
        if (closed) throw CancellationException("Compaction attempt closed")
        checkNotNull(owner).ensureActive()
        listeners[token] = this
        removeListener = { listeners.remove(token, this) }
    }

    @Synchronized
    fun unpublish() {
        removeListener?.invoke()
        removeListener = null
    }

    @Synchronized
    fun update(block: CompactionAttempt.() -> Unit) {
        if (!closed && owner?.isCancelled != true) block()
    }

    private fun mark(name: String, ms: Long = start.elapsedNow().inWholeMilliseconds) {
        phase = name
        times[name] = ms
    }

    override fun connectionAcquired(call: okhttp3.Call, connection: okhttp3.Connection) = update {
        mark("connection_acquired")
    }

    override fun requestBodyStart(call: okhttp3.Call) = update { mark("request_body_start") }

    override fun requestBodyEnd(call: okhttp3.Call, byteCount: Long) = update {
        written = byteCount
        mark("request_body_end")
    }

    override fun responseHeadersEnd(call: okhttp3.Call, response: okhttp3.Response) = update {
        status = response.code
        mark("response_headers")
    }

    fun startErrorBody(failure: (OpenAiSseIdleTimeoutException) -> OpenAiHttpStreamException) = update {
        pendingHttp = failure
        bodyResult = "reading"
        mark("error_body_start")
    }

    fun endErrorBody(result: String) = update {
        bodyResult = result
        mark("error_body_end")
    }

    fun ready() = update { mark("sse_ready") }

    fun progress(at: ComparableTimeMark) = update {
        if ("first_progress" !in times) mark("first_progress", (at - start).inWholeMilliseconds)
    }

    @Synchronized
    fun close() {
        closed = true
        unpublish()
        owner = null
        pendingHttp = null
        completedFailure = null
    }

    @Synchronized
    fun resolve(failure: Throwable): Throwable {
        closed = true
        if (failure !is OpenAiSseIdleTimeoutException) return failure
        completedFailure?.let { return it }
        val pending = pendingHttp ?: return failure
        if (bodyResult == "reading") bodyResult = "idle_timeout"
        return pending(failure).also {
            it.bodyLimitExceeded = bodyResult == "byte_limit" || bodyResult == "depth_limit"
        }
    }

    @Synchronized
    fun diagnostics(): String = buildString {
        append("purpose=$purpose phase=$phase ")
        for (key in listOf("connection_acquired", "request_body_start", "request_body_end", "response_headers",
            "error_body_start", "error_body_end", "sse_ready", "first_progress")) {
            append("${key}_ms=${times[key] ?: "-"} ")
        }
        append("headers_status=${status ?: "-"} error_body_result=${bodyResult ?: "-"} ")
        append("raw_bytes=$rawBytes encoded_bytes=$encodedBytes encoding=$encoding written_bytes=${written ?: "-"} ")
    }
}

internal class RemoteCompactionRetryBudget(
    private val retry: OpenAiClientRetryConfig,
    private val logger: KLogger = RemoteCompactionLogger,
    private val wallClock: Clock = Clock.System,
) {
    val operationId: Long = Random.nextLong()
    var attempt: CompactionAttempt? = null
    var retries: Int = 0
        private set
    private var lastEvent: String = "none"
    private var lastHttpStatus: Int? = null
    private var lastFailure: OpenAiFailureDiagnostic? = null
    private var lastCause: String? = null
    internal var text = OpenAiDiagnosticText()
    private var responseId: String? = null
    private var requestId: String? = null
    private val operationStartedAt = TimeSource.Monotonic.markNow()
    private var attemptStartedAt = operationStartedAt

    fun beginAttempt() {
        attempt = null
        attemptStartedAt = TimeSource.Monotonic.markNow()
        lastEvent = "none"
        lastHttpStatus = null
        lastFailure = null
        lastCause = null
        responseId = null
        requestId = null
    }

    fun recordEvent(event: String) {
        lastEvent = event
    }

    fun recordFailure(diagnostic: OpenAiFailureDiagnostic?) {
        if (diagnostic != null) lastFailure = diagnostic.cleanWith(text)
    }

    fun recordAttemptFailure(failure: Throwable) {
        val root = failure.openAiRootCause()
        val diagnostic = (root as? OpenAiFailureDiagnosticCarrier)?.failureDiagnostic
        (diagnostic?.httpStatus ?: root.openAiHttpStatus())?.let(::recordHttpStatus)
        (diagnostic?.oaiRequestId ?: diagnostic?.requestId ?: failure.findResponseEncodingException()?.providerRequestId)
            ?.let(::recordRequestId)
        diagnostic?.responseId?.let(::recordResponseId)
        recordFailure(diagnostic)
        val cause = if (root is OpenAiHttpStreamException || root is OpenAiModerationBlockedException) root.cause else root
        lastCause = cause?.let(text::rawCauseSummary)
    }

    fun clearFailure() {
        lastFailure = null
    }

    fun recordRequestId(value: String?) {
        requestId = value?.takeIf(String::isNotEmpty)?.let(text::clean)
    }

    fun recordResponseId(value: String?) {
        if (!value.isNullOrEmpty() && value != responseId) {
            responseId = text.clean(value)
        }
    }

    fun recordHttpStatus(status: Int) {
        lastHttpStatus = status
    }

    fun attachFailure(failure: Throwable): Throwable {
        val diagnostic = lastFailure?.copy(
            httpStatus = lastHttpStatus,
            requestId = requestId,
            responseId = responseId,
        ) ?: OpenAiFailureDiagnostic(
            termination = if (failure is OpenAiRemoteCompactionV2StreamIncompleteException) {
                OpenAiFailureTermination.MissingTerminal
            } else if (lastHttpStatus != null) {
                OpenAiFailureTermination.HttpError
            } else {
                OpenAiFailureTermination.StreamError
            },
            httpStatus = lastHttpStatus,
            requestId = requestId,
            responseId = responseId,
        )
        when (failure) {
            is OpenAiRemoteCompactionV2StreamIncompleteException -> {
                failure.failureDiagnostic = diagnostic
                failure.retries = retries
                failure.operationId = operationId
            }
            is OpenAiRemoteCompactionV2StreamFailureException -> {
                failure.failureDiagnostic = diagnostic
                failure.retries = retries
                failure.operationId = operationId
            }
            is OpenAiModerationBlockedException -> {
                failure.failureDiagnostic = (lastFailure ?: failure.failureDiagnostic)?.copy(
                    termination = OpenAiFailureTermination.ModerationBlocked,
                    reason = failure.failureDiagnostic?.reason,
                    httpStatus = lastHttpStatus,
                    requestId = requestId,
                    responseId = responseId,
                )
                failure.retries = retries
                failure.operationId = operationId
            }
            is OpenAiHttpStreamException -> {
                failure.failureDiagnostic = (lastFailure ?: failure.failureDiagnostic)?.copy(
                    requestId = requestId,
                    responseId = responseId,
                )
                failure.retries = retries
                failure.operationId = operationId
            }
            is OpenAiRetryableStreamException -> {
                failure.failureDiagnostic = failure.failureDiagnostic?.copy(
                    httpStatus = lastHttpStatus,
                    requestId = requestId,
                    responseId = responseId,
                )
                failure.retries = retries
                failure.operationId = operationId
            }
            is OpenAiStreamException -> {
                failure.failureDiagnostic = failure.failureDiagnostic?.copy(
                    httpStatus = lastHttpStatus,
                    requestId = requestId,
                    responseId = responseId,
                    errorMessage = lastFailure?.errorMessage ?: lastCause,
                )
                failure.retries = retries
                failure.operationId = operationId
            }
        }
        return failure
    }

    fun reserveRetry(
        termination: String,
        httpStatus: Int? = null,
        retryAfter: OpenAiRetryAfter? = null,
    ): Long? {
        if (httpStatus != null) lastHttpStatus = httpStatus
        if (retries >= retry.maxRetries) return null
        val retryIndex = retries
        retries += 1
        val localDelay = nextDelayMillis(retryIndex)
        val serverDelayMillis = when (retryAfter) {
            is OpenAiRetryAfter.Delay -> retryAfter.duration.inWholeMilliseconds.coerceAtLeast(0L)
            is OpenAiRetryAfter.Until -> (retryAfter.instant - wallClock.now()).inWholeMilliseconds.coerceAtLeast(0L)
            null -> 0L
        }
        val delayMillis = minOf(retry.maxDelayMillis, maxOf(localDelay, serverDelayMillis))
        logger.warn {
            diagnosticMessage(
                attempt = retryIndex + 1,
                retry = retry,
                termination = termination,
                nextDelayMillis = delayMillis,
            )
        }
        return delayMillis
    }

    private fun nextDelayMillis(
        retryIndex: Int = retries - 1,
    ): Long {
        var delayMillis = retry.baseDelayMillis
        repeat(retryIndex.coerceAtLeast(0)) {
            delayMillis = (delayMillis * 2).coerceAtMost(retry.maxDelayMillis)
        }
        val randomizedDelayMillis = if (retry.randomizationMillis > 0) {
            delayMillis + Random.nextLong(from = 0, until = retry.randomizationMillis + 1)
        } else {
            delayMillis
        }
        return randomizedDelayMillis.coerceAtMost(retry.maxDelayMillis)
    }

    fun logSuccess() {
        logger.debug {
            diagnosticMessage(
                attempt = retries + 1,
                retry = retry,
                termination = "response.completed",
            )
        }
    }

    fun logFinalFailure(termination: String, retryable: Boolean) {
        logger.warn {
            diagnosticMessage(
                attempt = retries + 1,
                retry = retry,
                termination = termination,
                retryable = retryable,
            )
        }
    }

    private fun diagnosticMessage(
        attempt: Int,
        retry: OpenAiClientRetryConfig,
        termination: String,
        nextDelayMillis: Long? = null,
        retryable: Boolean? = null,
    ): String = buildString {
        append("operation=remote_compaction_v2 ")
        append("operation_id=").append(operationId).append(' ')
        append("attempt=").append(attempt).append('/').append(retry.maxRetries + 1).append(' ')
        this@RemoteCompactionRetryBudget.attempt?.let { append(it.diagnostics()) }
        append("attempt_duration_ms=").append(attemptStartedAt.elapsedNow().inWholeMilliseconds).append(' ')
        append("cumulative_duration_ms=").append(operationStartedAt.elapsedNow().inWholeMilliseconds).append(' ')
        append("termination=").append(termination).append(' ')
        append("last_event=").append(lastEvent).append(' ')
        append("http_status=").append(lastHttpStatus ?: "-")
        append(" request_id=").append(requestId?.let(::escapeOpenAiDiagnosticText) ?: "-")
        append(" response_id=").append(responseId?.let(::escapeOpenAiDiagnosticText) ?: "-")
        lastFailure?.let {
            append(" failure_termination=").append(it.termination)
            append(" reason=").append(it.reason ?: "-")
            it.errorCode?.let { value -> append(" error_code=").append(escapeOpenAiDiagnosticText(value)) }
            it.errorType?.let { value -> append(" error_type=").append(escapeOpenAiDiagnosticText(value)) }
            it.errorMessage?.let { value -> append(" error_message=").append(escapeOpenAiDiagnosticText(value)) }
        }
        lastCause?.let { append(" cause=").append(escapeOpenAiDiagnosticText(it)) }
        nextDelayMillis?.let { append(" next_delay_ms=").append(it) }
        retryable?.let { append(" retryable=").append(it) }
    }
}

private fun HttpClient.streamRemoteCompactionEvents(
    budget: RemoteCompactionRetryBudget,
    attempt: CompactionAttempt,
    socketTimeoutMillis: Long,
    observed: ObservedOpenAiCall?,
    idleTimeoutMillis: Long,
    clock: TimeSource.WithComparableMarks,
    configureRequest: HttpRequestBuilder.() -> Unit,
): Flow<ResponsesStreamEvent> = postResponsesSseFrames(
    socketTimeoutMillis = socketTimeoutMillis,
    observed = observed,
    onResponseStatus = { status ->
        attempt.update {
            ready()
            budget.recordHttpStatus(status.value)
        }
    },
    onResponseHeaders = { headers ->
        attempt.update { budget.recordRequestId(headers.providerRequestId(OpenAiResponsesProtocol.ChatGptOAuth)) }
    },
    transformOnRead = { ReceivedResponseFrame(clock.markNow(), it.data) },
    configureRequest = {
        configureRequest()
        attributes.put(CompactionAttemptKey, attempt)
        attributes.put(OpenAiRequestModeKey, OpenAiRequestModeWireName.Full)
    },
)
    .takeWhile { event ->
        if (event.data == "[DONE]") {
            budget.recordEvent("done")
            false
        } else {
            true
        }
    }
    .mapNotNull { event ->
        val data = event.data ?: return@mapNotNull null
        val responseEvent = try {
            decodeObservedResponseEvent(data).event
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Exception) {
            throw OpenAiRemoteCompactionV2ProtocolException(
                "Remote compaction v2 received an invalid event.",
                budget.text.cause(failure),
            )
        }
        if (responseEvent.advancesResponse()) attempt.progress(event.receivedAt)
        observed?.event(responseEvent, budget.text)
        budget.recordEvent(responseEvent::class.simpleName ?: "unknown")
        budget.recordResponseId(responseEvent.responseIdentifier())
        val failure = responseEvent.toFailureDiagnostic()
        if (responseEvent is ResponsesStreamEvent.Completed && failure == null) budget.clearFailure()
        budget.recordFailure(failure)
        ObservedResponseEvent(responseEvent)
    }
    .transformWhile { item ->
        emit(item)
        !item.event.isResponseTerminal()
    }
    .withSseIdleTimeout(idleTimeoutMillis, observed, clock)
    .map { it.event }

internal suspend fun Flow<ResponsesStreamEvent>.collectRemoteCompactionV2Response(
    text: OpenAiDiagnosticText = OpenAiDiagnosticText(),
): RemoteCompactionV2Response {
    var outputItemCount = 0
    var compactionCount = 0
    var compactionOutput: ResponseItem.Compaction? = null
    var completedResponse: Response? = null

    onEach { event ->
        when (event) {
            is ResponsesStreamEvent.OutputItemDone -> {
                outputItemCount += 1
                val item = event.item
                if (item is ResponseItem.Compaction) {
                    compactionCount += 1
                    if (compactionOutput == null) {
                        compactionOutput = item
                    }
                }
            }

            is ResponsesStreamEvent.Completed -> {
                val failure = event.toFailureDiagnostic()
                if (failure != null) {
                    event.moderationFailureOrNull(text = text, failure = failure)?.let { throw it }
                    throw OpenAiRemoteCompactionV2StreamFailureException().apply {
                        failureDiagnostic = failure.cleanWith(text)
                        allowTransportRetryFallback = false
                    }
                }
                if (compactionCount != 1) {
                    throw OpenAiRemoteCompactionV2ProtocolException(
                        "Remote compaction v2 expected exactly one compaction output item " +
                            "before response.completed, got $compactionCount from " +
                            "$outputItemCount output items.",
                    )
                }
                completedResponse = event.response
            }

            is ResponsesStreamEvent.Failed, is ResponsesStreamEvent.Incomplete, is ResponsesStreamEvent.Error -> {
                event.moderationFailureOrNull(text = text)?.let { throw it }
                throw OpenAiRemoteCompactionV2StreamFailureException().apply {
                    failureDiagnostic = event.toFailureDiagnostic()?.cleanWith(text)
                    retryAfter = (event as? ResponsesStreamEvent.Error)?.headers?.extractRetryAfterHeader()
                }
            }

            else -> {
                event.moderationFailureOrNull(text = text)?.let { throw it }
            }
        }
    }.takeWhile { completedResponse == null }.collect()

    if (completedResponse == null) {
        throw OpenAiRemoteCompactionV2StreamIncompleteException()
    }

    return RemoteCompactionV2Response(
        compactionOutput = checkNotNull(compactionOutput),
        completedResponse = completedResponse,
    )
}

private suspend fun <Success> HttpResponse.openAiResponseResult(
    successSerializer: KSerializer<Success>,
): OpenAiResponseResult<Success> {
    if (status.value !in 200..299 && request.attributes.contains(JsonHttpFailureKey)) return jsonHttpFailure()
    return decodeOpenAiResponseResult(
        status = status,
        payload = body<JsonElement>(),
        successSerializer = successSerializer,
    )
}

private fun HttpResponse.jsonHttpFailure(): OpenAiResult.Failure<OpenAiErrorResponse> {
    val diagnostic = checkNotNull(request.attributes[JsonHttpFailureKey].failureDiagnostic)
    return OpenAiResult.Failure(OpenAiErrorResponse(
        error = OpenAiError(diagnostic.errorMessage, diagnostic.errorCode, diagnostic.errorType),
        diagnostic = diagnostic,
        retryAfter = headers.firstNonBlank(HttpHeaders.RetryAfter),
    ))
}

private suspend fun <Success> HttpResponse.httpStatusResponseResult(
    successSerializer: KSerializer<Success>,
): OpenAiResponseResult<Success> {
    val text = OpenAiDiagnosticText(request.headers[HttpHeaders.Authorization]?.substringAfter(' ', ""))
    return try {
        when (val result = decodeHttpStatusResponseResult(status, body<JsonElement>(), successSerializer)) {
            is OpenAiResult.Success -> result
            is OpenAiResult.Failure -> OpenAiResult.Failure(result.error.copy(
                message = "HTTP ${status.value}" + (result.error.messageText?.let { ": ${text.clean(it)}" } ?: ""),
                detail = result.error.detail?.let(text::clean),
                code = result.error.code?.let(text::clean),
                type = result.error.type?.let(text::clean),
                error = result.error.error?.let {
                    it.copy(
                        message = "HTTP ${status.value}" + (it.message?.let { value -> ": ${text.clean(value)}" } ?: ""),
                        code = it.code?.let(text::clean),
                        type = it.type?.let(text::clean),
                    )
                },
            ))
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        throw IllegalStateException("Could not read or decode OpenAI account response (HTTP ${status.value}).", text.cause(failure))
    }
}

internal fun <Success> decodeHttpStatusResponseResult(
    status: HttpStatusCode,
    payload: JsonElement,
    successSerializer: KSerializer<Success>,
): OpenAiResponseResult<Success> {
    if (status.value !in 200..299) {
        return OpenAiResult.Failure(
            OpenAiJsonCodec.decodeFromJsonElement(OpenAiErrorResponse.serializer(), payload),
        )
    }
    return OpenAiResult.Success(
        OpenAiJsonCodec.decodeFromJsonElement(successSerializer, payload),
    )
}

internal fun <Success> decodeOpenAiResponseResult(
    status: HttpStatusCode,
    payload: JsonElement,
    successSerializer: KSerializer<Success>,
): OpenAiResponseResult<Success> {
    if (status.value !in 200..299) {
        return OpenAiResult.Failure(
            OpenAiJsonCodec.decodeFromJsonElement(OpenAiErrorResponse.serializer(), payload),
        )
    }
    return OpenAiJsonCodec.decodeFromJsonElement(
        OpenAiResultSerializer(successSerializer, OpenAiErrorResponse.serializer()),
        payload,
    )
}

internal suspend fun <T> retryOpenAiStreamingTransportWithBudget(
    retry: OpenAiClientRetryConfig,
    block: suspend (RemoteCompactionRetryBudget) -> T,
): T {
    val budget = RemoteCompactionRetryBudget(retry)
    suspend fun runAttempts(): T {
        while (true) {
            budget.beginAttempt()
            try {
                return block(budget).also { budget.logSuccess() }
            } catch (cause: Throwable) {
                currentCoroutineContext().ensureActive()
                if (cause is CancellationException) throw cause
                val root = cause.openAiRootCause()
                if (root is CancellationException) throw root
                if (cause !is Exception) throw cause
                val failure = cause.normalizedStreamingFailure(budget.text)
                budget.recordAttemptFailure(failure)
                if (failure is OpenAiModerationBlockedException) {
                    budget.logFinalFailure("moderation_blocked", retryable = false)
                    throw budget.attachFailure(failure)
                }
                val retryable = failure.isRetryableOpenAiException(retry)
                val termination = failure.remoteCompactionTermination()
                val httpStatus = failure.openAiHttpStatus()
                if (!retryable) {
                    budget.logFinalFailure(termination, retryable = false)
                    val safeCause = failure.findResponseEncodingException()?.sanitizedWith(budget.text)
                        ?: budget.text.cause(failure)
                    throw budget.attachFailure(when (failure) {
                        is OpenAiHttpStreamException,
                        is OpenAiRemoteCompactionV2ProtocolException,
                        is OpenAiRemoteCompactionV2StreamFailureException -> failure
                        else -> OpenAiStreamException(httpStatus, safeCause)
                    })
                }
                val retryAfter = when (val failureRoot = failure.openAiRootCause()) {
                    is OpenAiHttpStreamException -> failureRoot.retryAfter
                    is OpenAiRemoteCompactionV2StreamFailureException -> failureRoot.retryAfter
                    else -> null
                }
                val delayMillis = budget.reserveRetry(termination, httpStatus, retryAfter)
                if (delayMillis == null) {
                    budget.logFinalFailure(termination, retryable = true)
                    throw budget.attachFailure(when (failure) {
                        is OpenAiHttpStreamException,
                        is OpenAiRemoteCompactionV2StreamFailureException,
                        is OpenAiRemoteCompactionV2StreamIncompleteException -> failure
                        else -> OpenAiRetryableStreamException(
                            OpenAiFailureDiagnostic(
                                OpenAiFailureTermination.TransportError,
                                httpStatus = httpStatus,
                                errorMessage = budget.text.rawCauseSummary(failure),
                            ),
                            budget.text.cause(failure),
                        )
                    })
                }
                delay(delayMillis.milliseconds)
            }
        }
    }

    return runAttempts()
}

private fun Throwable.remoteCompactionTermination(): String = when (this) {
    is OpenAiRemoteCompactionV2ProtocolException -> "protocol_error"
    is OpenAiRemoteCompactionV2StreamIncompleteException -> "stream_incomplete"
    is OpenAiRemoteCompactionV2StreamFailureException -> "stream_failed"
    is OpenAiModerationBlockedException -> "moderation_blocked"
    else -> if (openAiHttpStatus()?.let { it !in 200..299 } == true) "http_status" else "transport_error"
}

internal fun ResponsesStreamEvent.moderationFailureOrNull(
    httpStatus: Int? = null,
    requestId: String? = null,
    responseId: String? = null,
    text: OpenAiDiagnosticText = OpenAiDiagnosticText(),
    failure: OpenAiFailureDiagnostic? = null,
): OpenAiModerationBlockedException? {
    val reason = explicitModerationReason() ?: return null
    val diagnostic = (failure ?: toFailureDiagnostic())?.cleanWith(text)
    return OpenAiModerationBlockedException(
        reason = reason,
        httpStatus = diagnostic?.httpStatus ?: httpStatus,
        requestId = diagnostic?.requestId?.takeIf(String::isNotBlank) ?: requestId,
        responseId = diagnostic?.responseId?.takeIf(String::isNotBlank) ?: responseId,
        diagnostic = diagnostic,
    )
}

internal fun ResponsesStreamEvent.responseIdentifier(): String? = when (this) {
    is ResponsesStreamEvent.Metadata -> responseId
    is ResponsesStreamEvent.Created -> response.id
    is ResponsesStreamEvent.InProgress -> response.id
    is ResponsesStreamEvent.Completed -> response.id
    is ResponsesStreamEvent.Failed -> response.id
    is ResponsesStreamEvent.Incomplete -> response.id
    is ResponsesStreamEvent.Error -> responseId
    else -> null
}

internal fun Throwable.isRetryableOpenAiException(
    retry: OpenAiClientRetryConfig,
): Boolean {
    val cause = openAiRootCause()
    if (cause is CancellationException) return false
    if (cause is OpenAiModerationBlockedException) return false
    if (cause is OpenAiWebSocketUnknownOutcomeException) return false
    if (findResponseEncodingException() != null) return false
    if (cause is OpenAiRemoteCompactionV2StreamFailureException && !cause.allowTransportRetryFallback &&
        (cause.failureDiagnostic?.termination != OpenAiFailureTermination.ResponseFailed ||
            cause.failureDiagnostic?.reason?.isRetryableProtocolReason() != true)
    ) return false
    if (cause is OpenAiFailureDiagnosticCarrier &&
        cause.failureDiagnostic?.reason?.isTerminalNonRetryable() == true
    ) return false
    if (cause is OpenAiHttpStreamException && cause.bodyLimitExceeded) return false
    val status = openAiHttpStatus()
    if (status != null && status !in 200..299) {
        val diagnostic = (cause as? OpenAiFailureDiagnosticCarrier)?.failureDiagnostic
        return HttpStatusCode.fromValue(status).isRetryableOpenAiStatus(retry, diagnostic)
    }
    return cause.isRetryableOpenAiTransportException(retry)
}

private fun Throwable.openAiHttpStatus(): Int? {
    val root = openAiRootCause()
    return (root as? OpenAiHttpStreamException)?.status
        ?: findResponseEncodingException()?.httpStatus
        ?: (root as? OpenAiFailureDiagnosticCarrier)?.failureDiagnostic
            ?.takeIf { it.termination == OpenAiFailureTermination.HttpError }?.httpStatus
        ?: openAiHttpResponse()?.status?.value
}

private fun Throwable.openAiHttpResponse(): HttpResponse? {
    var current: Throwable? = this
    var successfulResponse: HttpResponse? = null
    while (current != null) {
        val response = when (current) {
            is SSEClientException -> current.response
            is io.ktor.client.plugins.ResponseException -> current.response
            else -> null
        }
        if (response != null) {
            if (response.status.value !in 200..299) return response
            if (successfulResponse == null) successfulResponse = response
        }
        current = current.cause
    }
    return successfulResponse
}

private suspend fun Throwable.normalizedStreamingFailure(text: OpenAiDiagnosticText): Throwable {
    val root = openAiRootCause()
    if (root is OpenAiHttpStreamException || root is OpenAiModerationBlockedException) return root
    val response = openAiHttpResponse()?.takeIf { it.status.value !in 200..299 } ?: return this
    return response.httpFailure(text, this).asModerationFailureOrSelf()
}

private fun OpenAiHttpStreamException.asModerationFailureOrSelf(): Throwable {
    val diagnostic = failureDiagnostic ?: return this
    if (diagnostic.reason?.isPolicyBlock() != true) return this
    return OpenAiModerationBlockedException(
        reason = diagnostic.reason,
        httpStatus = status,
        requestId = diagnostic.oaiRequestId ?: diagnostic.requestId,
        diagnostic = diagnostic,
        cause = cause,
    )
}

@OptIn(InternalAPI::class, InternalCoroutinesApi::class)
private suspend fun HttpResponse.httpFailure(
    text: OpenAiDiagnosticText,
    originalFailure: Throwable? = null,
    owner: Job? = null,
    attempt: CompactionAttempt? = null,
): OpenAiHttpStreamException {
    val protocol = request.attributes.getOrNull(ProtocolKey) ?: OpenAiResponsesProtocol.Unknown
    val operation = request.attributes.getOrNull(EndpointKey)
    val requestId = headers.providerRequestId(protocol)?.let(text::clean)
    val retryDirective = parseRetryAfterHeader(headers.firstNonBlank(HttpHeaders.RetryAfter))
    val content = rawContent
    // The send interceptor can run in a different job from the SSE collector.
    // Abort this call promptly even when its engine is blocked on socket input.
    val cancellation = (owner ?: currentCoroutineContext().job).invokeOnCompletion(onCancelling = true) { failure ->
        if (failure != null) {
            coroutineContext.cancel()
            content.cancel(failure)
        }
    }
    var limited = false
    var readFailure: Throwable? = null
    val diagnostic = try {
        owner?.ensureActive()
        if (attempt != null && status.value !in 200..299) {
            val code = status.value
            val facts = OpenAiFailureDiagnostic(
                OpenAiFailureTermination.HttpError,
                httpStatus = code,
                requestId = headers.firstNonBlank("x-request-id")?.let(text::clean),
                oaiRequestId = headers.firstNonBlank("x-oai-request-id")?.let(text::clean),
            )
            attempt.startErrorBody { idle ->
                OpenAiHttpStreamException(code, requestId, idle).apply {
                    retryAfter = retryDirective
                    failureDiagnostic = facts.copy(errorMessage = "Could not read HTTP error body: ${idle.message}")
                }
            }
        }
        val bytes = content.readBoundedErrorBody()
        attempt?.endErrorBody(if (bytes.size > MaxOpenAiErrorBodyBytes) "byte_limit" else "read")
        owner?.ensureActive()
        currentCoroutineContext().ensureActive()
        val body = bytes.decodeToString()
        val tooLarge = bytes.size > MaxOpenAiErrorBodyBytes
        val tooDeep = !tooLarge && !body.hasSafeJsonDepth()
        limited = tooLarge || tooDeep
        if (tooDeep) attempt?.endErrorBody("depth_limit")
        val previewBody = body.takeUnless { operation == ResponsesEndpoint.Search }
        if (tooLarge) {
            content.cancel()
            httpBodyIssue("HTTP error body exceeded $MaxOpenAiErrorBodyBytes bytes", previewBody, text, truncated = true)
        } else if (tooDeep) {
            httpBodyIssue("HTTP error body exceeded JSON depth $MaxOpenAiErrorJsonDepth", previewBody, text)
        } else {
            body.httpFailureDiagnostic(text, protocol, operation, status.value)
        }
    } catch (cancellation: CancellationException) {
        coroutineContext.cancel(cancellation)
        content.cancel(cancellation)
        throw cancellation
    } catch (failure: Exception) {
        attempt?.endErrorBody(if (failure.findResponseEncodingException() != null) "decode_failed" else "read_failed")
        content.cancel(failure)
        readFailure = failure
        httpBodyIssue("Could not read HTTP error body: ${text.rawCauseSummary(failure)}")
    } finally {
        cancellation.dispose()
    }
    return OpenAiHttpStreamException(status.value, requestId, (readFailure ?: originalFailure)?.let(text::cause)).apply {
        bodyLimitExceeded = limited
        retryAfter = retryDirective
        failureDiagnostic = diagnostic.copy(
            reason = if (protocol == OpenAiResponsesProtocol.DeepSeekResponses && status == 402) {
                OpenAiFailureReason.InsufficientQuota
            } else diagnostic.reason,
            httpStatus = status,
            requestId = if (protocol == OpenAiResponsesProtocol.DeepSeekResponses) requestId
                else headers.firstNonBlank("x-request-id")?.let(text::clean),
            oaiRequestId = if (protocol == OpenAiResponsesProtocol.DeepSeekResponses) null
                else headers.firstNonBlank("x-oai-request-id")?.let(text::clean),
            cfRay = headers.firstNonBlank("cf-ray")?.let(text::clean),
        )
    }.also { failure ->
        attempt?.update { completedFailure = failure.asModerationFailureOrSelf() }
    }
}

private val DeepSeekContextLimit = Regex("""\bmaximum context length is [1-9][0-9]* tokens\b""")

internal fun String.httpFailureDiagnostic(
    text: OpenAiDiagnosticText = OpenAiDiagnosticText(),
    protocol: OpenAiResponsesProtocol = OpenAiResponsesProtocol.Unknown,
    operation: ResponsesEndpoint? = null,
    status: Int? = null,
): OpenAiFailureDiagnostic {
    if (isBlank()) return httpBodyIssue("HTTP error body was empty")
    val quotaMarker = trim().removeSurrounding("\"")
    val quotaMarkerReason = safeFailureReason(quotaMarker)?.takeIf(OpenAiFailureReason::isBillingOrQuotaExhausted)
    if (quotaMarkerReason != null) {
        return OpenAiFailureDiagnostic(
            OpenAiFailureTermination.HttpError,
            reason = quotaMarkerReason,
            errorMessage = quotaMarker,
        )
    }
    val previewBody = takeUnless { operation == ResponsesEndpoint.Search }
    return try {
        val payload = OpenAiJsonCodec.parseToJsonElement(this) as? JsonObject
            ?: return httpBodyIssue("HTTP error body was not a JSON error object", previewBody, text)
        val error = (payload["error"] as? JsonObject) ?: (payload["detail"] as? JsonObject) ?: payload
        fun field(name: String): String? =
            (error[name] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
                ?: (payload[name] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        val code = field("code")
        val type = field("type")
        val detail = field("detail")
        val message = field("message") ?: detail ?: field("error")
        val param = field("param")
        if (code == null && type == null && message == null && param == null &&
            error.keys.none { it in setOf("code", "type", "message", "detail", "param") }
        ) {
            return httpBodyIssue("HTTP error JSON had no recognized diagnostic fields")
        }
        val structured = providerFailureReason(code, type)
        val reason = if (protocol == OpenAiResponsesProtocol.DeepSeekResponses &&
            operation == ResponsesEndpoint.Responses && status == 400 &&
            structured == OpenAiFailureReason.InvalidRequest &&
            code == "invalid_request_error" && type == "invalid_request_error" &&
            error === payload["error"] && (error["message"] as? JsonPrimitive)?.isString == true &&
            message != null && DeepSeekContextLimit.containsMatchIn(message)
        ) OpenAiFailureReason.ContextLengthExceeded else structured
        val diagnostic = OpenAiFailureDiagnostic(
            OpenAiFailureTermination.HttpError,
            reason = reason.withExactQuotaMessage(message),
            errorCode = code,
            errorType = type,
            errorMessage = message,
            errorParam = param,
        ).cleanWith(text)
        if (operation == ResponsesEndpoint.Search && detail != null && detail != message) {
            // Sanitize separately: an authorization value on the last line must not swallow the detail.
            diagnostic.copy(errorMessage = "${diagnostic.errorMessage}; detail=${text.clean(detail)}")
        } else diagnostic
    } catch (failure: SerializationException) {
        httpBodyIssue("Could not decode HTTP error body: ${text.rawCauseSummary(failure)}", previewBody, text)
    }
}

internal fun httpBodyIssue(
    reason: String,
    body: String? = null,
    text: OpenAiDiagnosticText = OpenAiDiagnosticText(),
    truncated: Boolean = false,
): OpenAiFailureDiagnostic = OpenAiFailureDiagnostic(
    OpenAiFailureTermination.HttpError,
    errorMessage = if (body == null) reason else {
        val cleaned = text.clean(body)
        val preview = cleaned.take(MaxOpenAiErrorPreviewChars)
        "$reason; preview${if (truncated || cleaned.length > preview.length) " (truncated)" else ""}: $preview"
    },
)

internal fun OpenAiFailureDiagnostic.cleanWith(text: OpenAiDiagnosticText): OpenAiFailureDiagnostic = copy(
    requestId = requestId?.let(text::clean),
    responseId = responseId?.let(text::clean),
    errorCode = errorCode?.let(text::clean),
    errorType = errorType?.let(text::clean),
    errorMessage = errorMessage?.let(text::clean),
    errorParam = errorParam?.let(text::clean),
    oaiRequestId = oaiRequestId?.let(text::clean),
    cfRay = cfRay?.let(text::clean),
    incompleteReason = incompleteReason?.let(text::clean),
)

internal fun String.hasSafeJsonDepth(): Boolean {
    var depth = 0
    var quoted = false
    var escaped = false
    for (character in this) {
        if (quoted) {
            when {
                escaped -> escaped = false
                character == '\\' -> escaped = true
                character == '"' -> quoted = false
            }
        } else {
            when (character) {
                '"' -> quoted = true
                '{', '[' -> if (++depth > MaxOpenAiErrorJsonDepth) return false
                '}', ']' -> depth--
            }
        }
    }
    return true
}

internal fun Throwable.isRetryableOpenAiTransportException(retry: OpenAiClientRetryConfig): Boolean {
    if (!retry.retryTransport) {
        return false
    }
    if (findResponseEncodingException() != null) {
        return false
    }
    val cause = openAiRootCause()
    return cause !is CancellationException && cause is IOException
}

private fun OpenAiResponseEncodingException.sanitizedWith(
    text: OpenAiDiagnosticText,
): OpenAiResponseEncodingException {
    val cleanCause = cause?.let(text::cause)
    val cleanRequestId = requestId?.takeIf(String::isNotEmpty)?.let(text::clean)
    val cleanOaiRequestId = oaiRequestId?.takeIf(String::isNotEmpty)?.let(text::clean)
    val cleanCfRay = cfRay?.takeIf(String::isNotEmpty)?.let(text::clean)
    val cleanMessage = message?.let(text::clean) ?: "OpenAI response encoding failure (HTTP $httpStatus)."
    if (cleanCause === cause &&
        cleanRequestId == requestId &&
        cleanOaiRequestId == oaiRequestId &&
        cleanCfRay == cfRay &&
        cleanMessage == message
    ) {
        return this
    }
    return OpenAiResponseEncodingException(
        httpStatus = httpStatus,
        reason = reason,
        message = cleanMessage,
        requestId = cleanRequestId,
        oaiRequestId = cleanOaiRequestId,
        cfRay = cleanCfRay,
        responseEncoding = responseEncoding,
        cause = cleanCause,
    )
}

private fun Throwable.openAiRootCause(): Throwable {
    var current = unwrapCancellationException()
    while (current is SSEClientException) {
        val nested = current.cause ?: break
        current = nested.unwrapCancellationException()
    }
    return current
}

internal fun decodeModelCatalogSuccessBody(
    rawBody: String,
    text: OpenAiDiagnosticText = OpenAiDiagnosticText(),
    protocol: OpenAiResponsesProtocol = OpenAiResponsesProtocol.ChatGptOAuth,
): OpenAiModelCatalogFetchResult {
    if (rawBody.isBlank()) return reportModelCatalogDecodeFailure("The response body was empty.")
    if (!rawBody.hasSafeJsonDepth()) {
        return reportModelCatalogDecodeFailure("The response exceeded JSON depth $MaxOpenAiErrorJsonDepth.")
    }
    return try {
        val element = OpenAiJsonCodec.parseToJsonElement(rawBody)
        val obj = element as? JsonObject ?: return reportModelCatalogDecodeFailure("Expected a JSON object.")
        decodeModelsResponseOrNull(obj, protocol)
            ?: return reportModelCatalogDecodeFailure("Expected a 'models' or 'data' array.")
    } catch (failure: IllegalArgumentException) {
        reportModelCatalogDecodeFailure(text.summary(failure))
    }
}

private val ModelCatalogLogger: KLogger by lazy { KotlinLogging.logger("OpenAiModelCatalog") }

internal fun reportModelCatalogDecodeFailure(detail: String): OpenAiModelCatalogFetchResult.DecodeFailure {
    ModelCatalogLogger.warn { "Could not decode OpenAI /models response: $detail" }
    return OpenAiModelCatalogFetchResult.DecodeFailure
}

internal fun modelCatalogTransportFailure(
    failure: Throwable,
    text: OpenAiDiagnosticText,
    stage: CatalogTransportDiagnostic.Stage,
): OpenAiModelCatalogFetchResult.TransportFailure {
    val group = failure.modelCatalogExceptionGroupUnlessTimeout()
    return OpenAiModelCatalogFetchResult.TransportFailure(
        timedOut = group == null,
        detail = text.summary(failure),
        diagnostic = group?.let { CatalogTransportDiagnostic(stage, it) },
    )
}

private fun hasIncompletePaginationIndicator(obj: JsonObject): Boolean {
    val hasMore = obj["has_more"]
    if (hasMore != null && hasMore !is JsonNull) {
        val primitive = hasMore as? JsonPrimitive ?: return true
        if (primitive.isString || primitive.content != "false") return true
    }
    for (key in listOf("next_page_token", "nextPageToken", "next_cursor", "nextCursor")) {
        val token = obj[key]
        if (token != null && token !is JsonNull) {
            val primitive = token as? JsonPrimitive ?: return true
            if (!primitive.isString || primitive.content.isNotEmpty()) return true
        }
    }
    return false
}

private val SelectedResponsesModelKeysBase: Set<String> = setOf(
    "slug",
    "display_name",
    "default_reasoning_level",
    "supported_reasoning_levels",
    "service_tiers",
    "context_window",
    "max_context_window",
    "auto_compact_token_limit",
    "effective_context_window_percent",
    "max_output_tokens",
    "input_modalities",
)

private fun validateInputModalitiesField(row: JsonObject): Boolean {
    val field = row["input_modalities"] ?: return true
    if (field is JsonNull) return true
    val arr = field as? JsonArray ?: return false
    return arr.all { it is JsonPrimitive && it.isString }
}

private fun validateSupportedInApiField(row: JsonObject): Boolean {
    val field = row["supported_in_api"] ?: return true
    if (field is JsonNull) return true
    val prim = field as? JsonPrimitive ?: return false
    return !prim.isString && (prim.content == "true" || prim.content == "false")
}

private fun decodeResponsesModelRowOrNull(
    row: JsonObject,
    protocol: OpenAiResponsesProtocol,
    fromDataList: Boolean,
): ModelInfo? {
    val idKey = if (fromDataList) "id" else "slug"
    val id = (row[idKey] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
    if (id.isBlank() || id != id.trim()) return null
    if (!validateInputModalitiesField(row)) return null
    if ("supported_reasoning_levels" in row && row["supported_reasoning_levels"] !is JsonArray) return null
    val includeSupportedInApi = protocol == OpenAiResponsesProtocol.CodexApi
    if (includeSupportedInApi && !validateSupportedInApiField(row)) return null

    val displayField = row["display_name"]
    val explicitDisplay = if (displayField != null && displayField !is JsonNull) {
        val prim = displayField as? JsonPrimitive ?: return null
        if (!prim.isString) return null
        prim.content.takeIf(String::isNotBlank)
    } else null

    val projected = buildMap<String, JsonElement>(SelectedResponsesModelKeysBase.size + 1) {
        for (key in SelectedResponsesModelKeysBase) {
            row[key]?.let { put(key, it) }
        }
        if (includeSupportedInApi) {
            row["supported_in_api"]?.let { put("supported_in_api", it) }
        }
        put("slug", JsonPrimitive(id))
        if (fromDataList && explicitDisplay == null) {
            put("display_name", JsonPrimitive(id))
        }
    }
    val model = try {
        OpenAiJsonCodec.decodeFromJsonElement(ModelInfo.serializer(), JsonObject(projected))
    } catch (_: Exception) {
        return null
    }
    return model.copy(
        defaultReasoningLevel = model.defaultReasoningLevel?.let(protocol::normalizeEffort),
        supportedReasoningLevels = model.supportedReasoningLevels.map {
            it.copy(effort = protocol.normalizeEffort(it.effort))
        }.distinctBy { it.effort },
        supportedInApi = if (includeSupportedInApi) model.supportedInApi else null,
    )
}

private fun decodeModelsResponseOrNull(
    obj: JsonObject,
    protocol: OpenAiResponsesProtocol,
): OpenAiModelCatalogFetchResult.Success? {
    if ("error" in obj || hasIncompletePaginationIndicator(obj)) return null
    val enrichable = mutableSetOf<OpenAiModelId>()
    val seen = mutableSetOf<OpenAiModelId>()
    val models = mutableListOf<ModelInfo>()
    if (protocol == OpenAiResponsesProtocol.DeepSeekResponses) {
        val data = obj["data"] as? JsonArray ?: return null
        for (item in data) {
            val row = item as? JsonObject ?: return null
            val id = (row["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
            if (id.isBlank() || id != id.trim()) return null
            val slug = OpenAiModelId(id)
            val effort = row["effort"]?.let { it as? JsonObject ?: return null }
            val levels = effort?.get("supported_levels")?.let { it as? JsonArray ?: return null }
            fun decodeEffort(value: JsonElement): ReasoningEffort {
                require(value is JsonPrimitive && value.isString && value.content.isNotBlank()) { "Invalid catalog effort." }
                return OpenAiJsonCodec.decodeFromJsonElement(ReasoningEffort.serializer(), value)
            }
            fun limit(key: String): Long? = row[key]?.let { value ->
                require(value is JsonPrimitive && !value.isString) { "Invalid catalog $key." }
                requireNotNull(value.content.toLongOrNull()?.takeIf { it > 0L }) { "Invalid catalog $key." }
            }
            val name = row["name"]?.let { value ->
                require(value is JsonPrimitive && value.isString) { "Invalid model name." }
                value.content.takeIf(String::isNotBlank)
            }
            val decoded = ModelInfo(
                slug = slug,
                displayName = name ?: id,
                contextWindow = limit("context_window"),
                maxContextWindow = limit("max_context_window"),
                // A malformed optional hint must not invalidate the catalog.
                autoCompactionTokenLimit = (row["auto_compact_token_limit"] as? JsonPrimitive)
                    ?.takeUnless { it.isString }?.content?.toLongOrNull()?.takeIf { it > 0L },
                maxOutputTokens = limit("max_output_tokens"),
                defaultReasoningLevel = effort?.get("default_level")?.let(::decodeEffort),
                supportedReasoningLevels = levels.orEmpty().map(::decodeEffort).distinct().map {
                    ReasoningEffortPreset(it, it.wireName)
                },
            )
            if (seen.add(slug)) {
                models += decoded
                if (levels == null) enrichable += slug
            }
        }
        return OpenAiModelCatalogFetchResult.Success(ModelsResponse(models), enrichableEffortModelIds = enrichable)
    }
    val fromDataList = "models" !in obj
    val dataArray = obj[if (fromDataList) "data" else "models"] as? JsonArray ?: return null
    for (item in dataArray) {
        val row = item as? JsonObject ?: return null
        val decoded = decodeResponsesModelRowOrNull(row, protocol, fromDataList) ?: return null
        if (seen.add(decoded.slug)) {
            models += decoded
            if ("supported_reasoning_levels" !in row) enrichable += decoded.slug
        }
    }
    return OpenAiModelCatalogFetchResult.Success(
        ModelsResponse(models),
        rawModelCount = if (fromDataList) models.size else dataArray.size,
        enrichableEffortModelIds = enrichable,
    )
}

internal fun parseRetryAfterHeader(rawHeader: String?): OpenAiRetryAfter? {
    val trimmed = rawHeader?.trim()?.takeIf(String::isNotEmpty) ?: return null
    if (trimmed.all(Char::isDigit)) {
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

internal fun JsonObject.extractRetryAfterHeader(): OpenAiRetryAfter? {
    for ((name, value) in entries) {
        if (name.equals("retry-after", ignoreCase = true)) {
            val raw = (value as? JsonPrimitive)?.contentOrNull ?: continue
            parseRetryAfterHeader(raw)?.let { return it }
        }
    }
    return null
}

private fun Throwable.modelCatalogExceptionGroupUnlessTimeout(): ExceptionGroup? {
    var current: Throwable? = this
    var specific: ExceptionGroup? = null
    var fallback = ExceptionGroup.Other
    while (current != null) {
        if (current is HttpRequestTimeoutException ||
            current is SocketTimeoutException ||
            current is ConnectTimeoutException ||
            current is java.net.SocketTimeoutException
        ) {
            return null
        }
        if (specific == null) {
            when (current) {
                is UnknownHostException -> specific = ExceptionGroup.Dns
                is ConnectException -> specific = ExceptionGroup.Connect
                is SSLException -> specific = ExceptionGroup.Tls
                is IOException -> fallback = ExceptionGroup.Io
            }
        }
        current = current.cause?.takeIf { it !== current }
    }
    return specific ?: fallback
}
