package io.github.stream29.kodex.openai.client

import io.github.stream29.kodex.openai.FunctionCallOutputBody
import io.github.stream29.kodex.openai.OpenAiFailureDiagnostic
import io.github.stream29.kodex.openai.OpenAiFailureDiagnosticCarrier
import io.github.stream29.kodex.openai.OpenAiFailureReason
import io.github.stream29.kodex.openai.OpenAiFailureTermination
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.Reasoning
import io.github.stream29.kodex.openai.ResponseInclude
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponsesApiRequest
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.ResponsesWsRequest
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.openai.TextControls
import io.github.stream29.kodex.openai.ToolChoice
import io.github.stream29.kodex.openai.ToolSpec
import io.github.stream29.kodex.openai.WebSearchAction
import io.github.stream29.kodex.openai.client.contract.ObservedResponseEvent
import io.github.stream29.kodex.openai.client.contract.OpenAiDiagnosticText
import io.github.stream29.kodex.openai.client.contract.OpenAiResponseHeaders
import io.github.stream29.kodex.openai.client.contract.TransportResponseStream
import io.github.stream29.kodex.openai.client.contract.isResponseTerminal
import io.github.stream29.kodex.openai.client.contract.OpenAiResponsesDispatch
import io.github.stream29.kodex.openai.OpenAiResponsesProtocol
import io.github.stream29.kodex.openai.client.contract.OpenAiResponsesRequestMode
import io.github.stream29.kodex.openai.client.contract.OpenAiResponsesTransport
import io.github.stream29.kodex.openai.client.contract.OpenAiResponsesTurnSession
import io.github.stream29.kodex.openai.client.contract.OpenAiResponsesWebSocketContext
import io.github.stream29.kodex.openai.client.contract.OpenAiResponsesWireSelection
import io.github.stream29.kodex.openai.client.contract.OpenAiRetryAfter
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.IOException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.serializer
import okhttp3.Headers as OkHttpHeaders
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.Buffer
import okio.ByteString
import okio.Timeout
import okio.utf8Size
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

internal const val HeaderOpenAiBeta: String = "OpenAI-Beta"
internal const val ResponsesWebSocketsV2BetaValue: String = "responses_websockets=2026-02-06"
internal const val HeaderCodexWebSocketMaxMessageBytes: String = "x-codex-websocket-max-message-bytes"
internal const val OkHttpWebSocketMaxMessageBytes: Long = 16L * 1024L * 1024L
internal const val DefaultWebSocketHandshakeTimeoutMillis: Long = 15_000L
internal const val DefaultWebSocketGracefulCloseTimeoutMillis: Long = 500L

/**
 * Malformed JSON or an unexpected binary frame after sending `response.create`.
 * Protocol corruption must never be retried, even for a stateless request.
 */
public class OpenAiWebSocketUnknownOutcomeException(
    public val reason: String,
    diagnostic: OpenAiFailureDiagnostic,
    cause: Throwable? = null,
) : IOException("OpenAI Responses WebSocket failed with unknown outcome ($reason).", cause),
    OpenAiFailureDiagnosticCarrier {
    override var failureDiagnostic: OpenAiFailureDiagnostic? = diagnostic
        internal set
    override var retries: Int? = null
        internal set
    override var operationId: Long? = null
        internal set
}

/**
 * Responses WebSocket pre-send degradation to HTTP SSE for the remainder of this turn session.
 * Never retries inline inside `createResponse`; the caller's retry layer counts this attempt and
 * the next `createResponse` call dispatches directly over HTTP SSE because
 * [OpenAiResponsesTurnSession.isWebSocketDisabledForTurn] is now `true`.
 */
public class OpenAiWebSocketFallbackException(
    public val reason: String,
    public val httpStatus: Int? = null,
    diagnostic: OpenAiFailureDiagnostic? = null,
    cause: Throwable? = null,
) : IOException("OpenAI Responses WebSocket fell back to HTTP SSE ($reason).", cause),
    OpenAiFailureDiagnosticCarrier {
    override var failureDiagnostic: OpenAiFailureDiagnostic? = diagnostic
        internal set
    override var retries: Int? = null
        internal set
    override var operationId: Long? = null
        internal set
}

internal sealed interface WebSocketPolicyDecision {
    data object Disabled : WebSocketPolicyDecision
    data class Enabled(
        val endpoint: OpenAiCompressionEndpoint,
        val wsUrl: String,
    ) : WebSocketPolicyDecision
}

internal fun selectResponsesWebSocketPolicy(
    configEnabled: Boolean,
    overrides: Map<OpenAiCompressionEndpoint, Boolean>,
    protocol: OpenAiResponsesProtocol,
    rawBaseUrl: String,
    store: Boolean,
    turnDisabled: Boolean,
): WebSocketPolicyDecision {
    if (!configEnabled || turnDisabled || store) return WebSocketPolicyDecision.Disabled
    if (protocol != OpenAiResponsesProtocol.ChatGptOAuth) return WebSocketPolicyDecision.Disabled
    val endpoint = OpenAiCompressionEndpoint.tryParseForRouting(rawBaseUrl)
        ?: return WebSocketPolicyDecision.Disabled
    if (endpoint.scheme != "https" && !endpoint.isLoopbackHttp) {
        return WebSocketPolicyDecision.Disabled
    }
    val explicit = overrides[endpoint]
    val enabled = when (explicit) {
        false -> false
        true -> endpoint == DefaultCodexResponsesEndpoint || endpoint.isLoopback
        null -> endpoint == DefaultCodexResponsesEndpoint
    }
    if (!enabled) return WebSocketPolicyDecision.Disabled
    return WebSocketPolicyDecision.Enabled(
        endpoint = endpoint,
        wsUrl = buildResponsesWebSocketUrl(endpoint),
    )
}

internal fun buildResponsesWebSocketUrl(endpoint: OpenAiCompressionEndpoint): String {
    val wsScheme = when {
        endpoint.scheme == "https" -> "wss"
        endpoint.isLoopbackHttp -> "ws"
        else -> throw IllegalArgumentException("WebSocket URL requires HTTPS or loopback HTTP endpoint.")
    }
    val defaultPort = if (wsScheme == "wss") 443 else 80
    val portSuffix = if (endpoint.effectivePort == defaultPort) "" else ":${endpoint.effectivePort}"
    val path = when {
        endpoint.basePath.isEmpty() -> "/responses"
        endpoint.basePath == "/responses" || endpoint.basePath.endsWith("/responses") -> endpoint.basePath
        else -> "${endpoint.basePath}/responses"
    }
    return "$wsScheme://${endpoint.host}$portSuffix$path"
}

internal fun parseNegotiatedWebSocketCompression(extensionHeaders: List<String>): String {
    for (header in extensionHeaders) {
        for (entry in header.split(',')) {
            val token = entry.substringBefore(';').trim()
            if (token.equals(OpenAiWebSocketCompression.PerMessageDeflate, ignoreCase = true)) {
                return OpenAiWebSocketCompression.PerMessageDeflate
            }
        }
    }
    return OpenAiWebSocketCompression.None
}

internal sealed interface WebSocketMaxMessageBytesHeader {
    data object Absent : WebSocketMaxMessageBytesHeader
    data class Valid(val bytes: Long) : WebSocketMaxMessageBytesHeader
    data object Invalid : WebSocketMaxMessageBytesHeader
}

internal fun parseWebSocketMaxMessageBytesHeader(headerValues: List<String>): WebSocketMaxMessageBytesHeader {
    if (headerValues.isEmpty()) return WebSocketMaxMessageBytesHeader.Absent
    if (headerValues.size > 1) return WebSocketMaxMessageBytesHeader.Invalid
    val trimmed = headerValues.single().trim()
    if (trimmed.isEmpty() || !trimmed.all { it in '0'..'9' }) {
        return WebSocketMaxMessageBytesHeader.Invalid
    }
    val parsed = trimmed.toLongOrNull() ?: return WebSocketMaxMessageBytesHeader.Invalid
    if (parsed <= 0L) return WebSocketMaxMessageBytesHeader.Invalid
    return WebSocketMaxMessageBytesHeader.Valid(parsed)
}

internal enum class WebSocketHandshakeInstallDecision {
    Install,
    SessionClosed,
    ConnectionReset,
    PreInstallDead,
}

internal fun decideWebSocketHandshakeInstall(
    sessionClosed: Boolean,
    clientClosed: Boolean,
    expectedGeneration: Long,
    currentGeneration: Long,
    connectionAlive: Boolean,
): WebSocketHandshakeInstallDecision = when {
    sessionClosed || clientClosed -> WebSocketHandshakeInstallDecision.SessionClosed
    currentGeneration != expectedGeneration -> WebSocketHandshakeInstallDecision.ConnectionReset
    !connectionAlive -> WebSocketHandshakeInstallDecision.PreInstallDead
    else -> WebSocketHandshakeInstallDecision.Install
}

internal data class WebSocketConnectionKey(
    val wsUrl: String,
    val accountId: String?,
    val tokenDigestHex: String,
)

internal sealed interface WsInboundFrame {
    data class Text(val text: String, val receivedAt: ComparableTimeMark) : WsInboundFrame
    data class Binary(val byteCount: Int, val receivedAt: ComparableTimeMark) : WsInboundFrame
    data class Closed(val code: Int, val reason: String) : WsInboundFrame
    data class Failed(val cause: Throwable) : WsInboundFrame
}

private data class WebSocketHandshakeMetadata(
    val turnState: String?,
    val rawRequestId: String?,
    val oaiRequestId: String?,
    val cfRay: String?,
) {
    val providerRequestId: String? get() = oaiRequestId ?: rawRequestId
}

private sealed interface HandshakeFirstOutcome

private sealed interface HandshakeOutcome {
    data class Opened(
        val connection: ManagedWebSocketConnection,
        val maxMessageBytesHeader: WebSocketMaxMessageBytesHeader,
        val handshakeMetadata: WebSocketHandshakeMetadata,
    ) : HandshakeOutcome, HandshakeFirstOutcome

    data class HttpRejected(
        val status: Int,
        val rawRequestId: String?,
        val requestId: String?,
        val oaiRequestId: String?,
        val cfRay: String?,
        val retryAfter: OpenAiRetryAfter?,
        val diagnostic: OpenAiFailureDiagnostic,
        val bodyLimitExceeded: Boolean,
        val cause: Throwable?,
    ) : HandshakeOutcome

    data class TransportFailed(val cause: Throwable) : HandshakeOutcome, HandshakeFirstOutcome
}

private data class HttpRejectedHead(
    val status: Int,
    val headers: OkHttpHeaders,
    val originalCause: Throwable,
    val body: CompletableDeferred<Result<ByteArray>>?,
) : HandshakeFirstOutcome

private sealed interface HandshakeRejectionAction {
    data class Fallback(val reason: String) : HandshakeRejectionAction
    data object Retry : HandshakeRejectionAction
    data class Fail(val exception: Throwable) : HandshakeRejectionAction
}

internal sealed interface HandshakeRejectionDecision {
    data class Fallback(val reason: String) : HandshakeRejectionDecision
    data object Retry : HandshakeRejectionDecision
    data object FailModeration : HandshakeRejectionDecision
    data object Fail : HandshakeRejectionDecision
}

internal class ManagedWebSocketConnection(
    val generation: Long,
    val key: WebSocketConnectionKey,
    val webSocket: WebSocket,
    val negotiatedCompression: String,
    val effectiveMaxMessageBytes: Long,
    private val onDead: (ManagedWebSocketConnection) -> Unit,
) {
    private val lock = Any()

    @Volatile
    private var dead: Boolean = false

    @Volatile
    var failureCause: Throwable? = null
        private set

    private var closedByPeer: Boolean = false
    private var currentFrames: ArrayDeque<WsInboundFrame>? = null
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var scheduledCancel: ScheduledFuture<*>? = null

    val isAlive: Boolean
        get() = !dead

    fun attachRequestFrames(): ArrayDeque<WsInboundFrame>? = synchronized(lock) {
        if (dead || currentFrames != null) return null
        ArrayDeque<WsInboundFrame>().also { currentFrames = it }
    }

    /** Detaches [frames] and returns `true` if any unexpected trailing frame was already queued after termination. */
    fun detachRequestFrames(frames: ArrayDeque<WsInboundFrame>, onTrailingText: ((String) -> Unit)? = null): Boolean {
        val detached: Boolean
        val trailingFrames = synchronized(lock) {
            detached = if (currentFrames === frames) {
                currentFrames = null
                true
            } else {
                false
            }
            if (frames.isEmpty()) emptyList() else frames.toList().also { frames.clear() }
        }
        if (detached) {
            wake.trySend(Unit)
        }
        for (frame in trailingFrames) {
            if (frame is WsInboundFrame.Text) onTrailingText?.invoke(frame.text)
        }
        return trailingFrames.isNotEmpty()
    }

    suspend fun nextFrame(frames: ArrayDeque<WsInboundFrame>): WsInboundFrame? {
        while (true) {
            currentCoroutineContext().ensureActive()
            synchronized(lock) {
                frames.removeFirstOrNull()?.let { return it }
                if (currentFrames !== frames) return null
            }
            wake.receiveCatching()
        }
    }

    fun onTextMessage(text: String, receivedAt: ComparableTimeMark) =
        deliverInboundFrame(WsInboundFrame.Text(text, receivedAt)) {
            IOException("WebSocket received unexpected text frame outside an active request.")
        }

    fun onBinaryMessage(byteCount: Int, receivedAt: ComparableTimeMark) =
        deliverInboundFrame(WsInboundFrame.Binary(byteCount, receivedAt)) {
            IOException("WebSocket received unexpected binary frame ($byteCount bytes) outside an active request.")
        }

    private inline fun deliverInboundFrame(frame: WsInboundFrame, unexpectedCause: () -> IOException) {
        val enqueued = synchronized(lock) {
            if (dead) return
            val active = currentFrames
            if (active == null) {
                // An idle frame must invalidate the connection before another request can attach.
                // Since dead was false here, closeGracefully cannot have scheduled a cancel timer.
                failureCause = unexpectedCause()
                dead = true
                false
            } else {
                active.addLast(frame)
                true
            }
        }
        if (enqueued) {
            wake.trySend(Unit)
            return
        }
        onDead(this)
        wake.close()
        runCatching { webSocket.cancel() }
    }

    private fun peerCloseException(code: Int, reason: String): IOException? {
        if (!isAlive) return null
        val detail = reason.trim().takeIf(String::isNotEmpty)?.let { ", reason=$it" }.orEmpty()
        return IOException("WebSocket closed by peer (code=$code$detail).")
    }

    fun onServerClosing(code: Int, reason: String) {
        markDead(
            peerClosed = false,
            terminalFrame = WsInboundFrame.Closed(code, reason),
            cause = peerCloseException(code, reason),
        )
        val replyCode = if (code in 1000..4999 && code != 1004 && code != 1005 && code != 1006 && code != 1015) {
            code
        } else {
            1000
        }
        runCatching { webSocket.close(replyCode, null) }
    }

    fun onServerClosed(code: Int, reason: String) {
        markDead(
            peerClosed = true,
            terminalFrame = WsInboundFrame.Closed(code, reason),
            cause = peerCloseException(code, reason),
        )
    }

    fun onTransportFailure(cause: Throwable) {
        markDead(
            peerClosed = true,
            terminalFrame = WsInboundFrame.Failed(cause),
            cause = cause,
        )
    }

    fun abortAndCancel() {
        markDead(peerClosed = true)
        runCatching { webSocket.cancel() }
    }

    fun closeGracefully(scheduler: ScheduledExecutorService) {
        val shouldGracefulClose = synchronized(lock) {
            val wasDead = dead
            markDeadLocked(peerClosed = false)
            val existing = currentFrames
            currentFrames = null
            !wasDead && existing == null
        }
        onDead(this)
        wake.close()
        if (!shouldGracefulClose) {
            runCatching { webSocket.cancel() }
            return
        }
        val initiated = runCatching { webSocket.close(1000, "turn_end") }.getOrDefault(false)
        if (!initiated) {
            runCatching { webSocket.cancel() }
            return
        }
        val future = runCatching {
            scheduler.schedule(
                { runCatching { webSocket.cancel() } },
                DefaultWebSocketGracefulCloseTimeoutMillis,
                TimeUnit.MILLISECONDS,
            )
        }.getOrNull()
        synchronized(lock) {
            if (!closedByPeer) {
                scheduledCancel = future
                return
            }
        }
        future?.cancel(false)
    }

    private fun markDeadLocked(peerClosed: Boolean, cause: Throwable? = null): ScheduledFuture<*>? {
        // Publish the first cause before dead. A local close permanently leaves it null.
        if (!dead && cause != null) failureCause = cause
        dead = true
        if (!peerClosed) return null
        closedByPeer = true
        return scheduledCancel.also { scheduledCancel = null }
    }

    private fun markDead(
        peerClosed: Boolean,
        terminalFrame: WsInboundFrame? = null,
        cause: Throwable? = null,
    ) {
        val cancelFuture = synchronized(lock) {
            val future = markDeadLocked(peerClosed, cause)
            val existing = currentFrames
            currentFrames = null
            if (existing != null && terminalFrame != null) {
                existing.addLast(terminalFrame)
            }
            future
        }
        cancelFuture?.cancel(false)
        onDead(this)
        wake.close()
    }
}

internal class OpenAiResponsesTurnSessionImpl(
    private val client: OpenAiClient,
    private val webSocketFactory: WebSocket.Factory = client.webSocketClient,
    private val onClose: (OpenAiResponsesTurnSessionImpl) -> Unit,
) : OpenAiResponsesTurnSession {
    private val stateLock = Any()
    private val generationCounter = AtomicLong(0L)
    private val inFlight = AtomicBoolean(false)

    @Volatile
    private var closed: Boolean = false

    @Volatile
    private var wsDisabledForTurn: Boolean = false

    private var activeConnection: ManagedWebSocketConnection? = null
    private var lastSentInputCache: WsInputBytesCache? = null
    private var pendingHandshakeSocket: WebSocket? = null

    private fun setActiveConnectionLocked(next: ManagedWebSocketConnection?) {
        if (activeConnection !== next) {
            activeConnection = next
            lastSentInputCache = null
        }
    }

    override val currentConnectionGeneration: Long
        get() = synchronized(stateLock) {
            activeConnection?.takeIf { it.isAlive }?.generation ?: 0L
        }

    override val isConnectionOpen: Boolean
        get() = synchronized(stateLock) {
            activeConnection?.isAlive == true
        }

    override val isWebSocketDisabledForTurn: Boolean
        get() = wsDisabledForTurn

    override fun resetConnection() {
        val (connection, pending) = synchronized(stateLock) {
            generationCounter.incrementAndGet()
            val conn = activeConnection
            setActiveConnectionLocked(null)
            val pendingWs = pendingHandshakeSocket
            pendingHandshakeSocket = null
            conn to pendingWs
        }
        runCatching { pending?.cancel() }
        connection?.closeGracefully(client.webSocketCloseScheduler())
    }

    override fun close() {
        closeInternal(immediate = false)
    }

    internal fun closeImmediately() {
        closeInternal(immediate = true)
    }

    private fun closeInternal(immediate: Boolean) {
        val (connection, pending, firstClose) = synchronized(stateLock) {
            val wasClosed = closed
            closed = true
            generationCounter.incrementAndGet()
            val conn = activeConnection
            setActiveConnectionLocked(null)
            val pendingWs = pendingHandshakeSocket
            pendingHandshakeSocket = null
            Triple(conn, pendingWs, !wasClosed)
        }
        runCatching { pending?.cancel() }
        if (connection != null) {
            if (immediate) {
                connection.abortAndCancel()
            } else {
                connection.closeGracefully(client.webSocketCloseScheduler())
            }
        }
        if (firstClose) {
            onClose(this)
        }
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
        protocol: OpenAiResponsesProtocol,
        selectWireRequest: ((OpenAiResponsesWebSocketContext) -> OpenAiResponsesWireSelection)?,
        onDispatch: suspend (OpenAiResponsesDispatch) -> Unit,
        beforeSend: (suspend () -> Unit)?,
    ): Flow<ResponsesStreamEvent> {
        val effectiveProtocol = target.protocol.takeUnless { it == OpenAiResponsesProtocol.Unknown } ?: protocol
        require(effectiveProtocol != OpenAiResponsesProtocol.DeepSeekResponses ||
            target.protocol == OpenAiResponsesProtocol.DeepSeekResponses) { "DeepSeek requires an explicit target." }
        val fullRequest = projectResponsesApiRequest(
            protocol = effectiveProtocol,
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
        val observed = streamTurnObservedResponseEvents(
            fullRequest = fullRequest,
            turnState = turnState.takeUnless { effectiveProtocol == OpenAiResponsesProtocol.DeepSeekResponses },
            onResponseHeaders = onResponseHeaders,
            target = target,
            protocol = effectiveProtocol,
            selectWireRequest = selectWireRequest,
            onDispatch = onDispatch,
            beforeSend = beforeSend,
        )
        val wire = observed.map { it.event }
        return object : Flow<ResponsesStreamEvent> by wire, TransportResponseStream {
            override val eventsWithObservations: Flow<ObservedResponseEvent> = observed
        }
    }

    private fun streamTurnObservedResponseEvents(
        fullRequest: ResponsesApiRequest,
        turnState: String?,
        onResponseHeaders: suspend (OpenAiResponseHeaders) -> Unit,
        target: ProviderTarget,
        protocol: OpenAiResponsesProtocol,
        selectWireRequest: ((OpenAiResponsesWebSocketContext) -> OpenAiResponsesWireSelection)?,
        onDispatch: suspend (OpenAiResponsesDispatch) -> Unit,
        beforeSend: (suspend () -> Unit)?,
    ): Flow<ObservedResponseEvent> = flow {
        check(!closed && !client.isClosed()) { "OpenAiResponsesTurnSession is closed." }
        check(inFlight.compareAndSet(false, true)) {
            "Only one in-flight Responses request is allowed per Turn session."
        }
        val telemetry = client.beginResponsesObservation(
            request = fullRequest,
            target = target,
            hasTurnState = turnState != null,
        )
        var finalFailure: Throwable? = null
        val diagnosticText = OpenAiDiagnosticText(target.bearerToken)
        try {
            val rawBaseUrl = target.baseUrl
            val policy = selectResponsesWebSocketPolicy(
                configEnabled = client.clientConfig.responsesWebSocketEnabled,
                overrides = client.wsEndpointOverridesSnapshot,
                protocol = protocol,
                rawBaseUrl = rawBaseUrl,
                store = fullRequest.store,
                turnDisabled = wsDisabledForTurn,
            )
            val enabledPolicy = when (policy) {
                WebSocketPolicyDecision.Disabled -> {
                    if (isConnectionOpen) {
                        resetConnection()
                    }
                    emitAll(
                        executeHttpSseFallback(
                            fullRequest = fullRequest,
                            turnState = turnState,
                            onResponseHeaders = onResponseHeaders,
                            target = target,
                            telemetry = telemetry,
                            onDispatch = onDispatch,
                            beforeSend = beforeSend,
                        ),
                    )
                    return@flow
                }
                is WebSocketPolicyDecision.Enabled -> policy
            }
            val connectionKey = WebSocketConnectionKey(
                wsUrl = enabledPolicy.wsUrl,
                accountId = target.chatGptAccountId?.takeIf(String::isNotBlank),
                tokenDigestHex = sha256Hex(target.bearerToken),
            )

            val wsResult = executeWebSocketOrDetermineFallback(
                wsUrl = enabledPolicy.wsUrl,
                connectionKey = connectionKey,
                auth = target,
                diagnosticText = diagnosticText,
                fullRequest = fullRequest,
                turnState = turnState,
                onResponseHeaders = onResponseHeaders,
                selectWireRequest = selectWireRequest,
                onDispatch = onDispatch,
                telemetry = telemetry,
                beforeSend = beforeSend,
            )
            when (wsResult) {
                is WsAttemptOutcome.Stream -> emitAll(wsResult.flow)
                is WsAttemptOutcome.FallbackToSse -> {
                    val context = currentCoroutineContext()
                    synchronized(stateLock) {
                        checkCurrentAttempt(wsResult.generation)
                        context.ensureActive()
                        wsDisabledForTurn = true
                    }
                    throw OpenAiWebSocketFallbackException(
                        reason = wsResult.reason,
                        httpStatus = wsResult.httpStatus,
                        diagnostic = wsResult.diagnostic,
                        cause = wsResult.cause,
                    )
                }
            }
        } catch (failure: Throwable) {
            finalFailure = failure
            throw failure
        } finally {
            inFlight.set(false)
            telemetry?.finish(finalFailure, diagnosticText)
        }
    }

    private sealed interface WsAttemptOutcome {
        data class Stream(val flow: Flow<ObservedResponseEvent>) : WsAttemptOutcome
        data class FallbackToSse(
            val generation: Long,
            val reason: String,
            val cause: Throwable,
            val httpStatus: Int? = null,
            val diagnostic: OpenAiFailureDiagnostic? = null,
        ) : WsAttemptOutcome
    }

    private fun checkCurrentAttempt(generation: Long) {
        check(!closed && !client.isClosed()) { "OpenAiResponsesTurnSession is closed." }
        check(generationCounter.get() == generation) {
            "OpenAiResponsesTurnSession connection was reset during WebSocket attempt."
        }
    }

    private suspend fun executeHttpSseFallback(
        fullRequest: ResponsesApiRequest,
        turnState: String?,
        onResponseHeaders: suspend (OpenAiResponseHeaders) -> Unit,
        target: ProviderTarget,
        telemetry: ObservedOpenAiCall?,
        onDispatch: suspend (OpenAiResponsesDispatch) -> Unit,
        beforeSend: (suspend () -> Unit)?,
    ): Flow<ObservedResponseEvent> {
        val requestMode = if (fullRequest.previousResponseId.isNullOrBlank()) {
            OpenAiResponsesRequestMode.Full
        } else {
            OpenAiResponsesRequestMode.Incremental
        }
        onDispatch(
            OpenAiResponsesDispatch(
                transport = OpenAiResponsesTransport.HttpSse,
                requestMode = requestMode,
                connectionGeneration = null,
                fullRequest = fullRequest,
                usedPreviousResponseId = !fullRequest.previousResponseId.isNullOrBlank(),
            ),
        )
        return client.streamResponsesOverHttpSse(
            request = fullRequest,
            turnState = turnState,
            onResponseHeaders = onResponseHeaders,
            target = target,
            existingObservation = telemetry,
            beforeSend = beforeSend,
        )
    }

    private suspend fun executeWebSocketOrDetermineFallback(
        wsUrl: String,
        connectionKey: WebSocketConnectionKey,
        auth: ProviderTarget,
        diagnosticText: OpenAiDiagnosticText,
        fullRequest: ResponsesApiRequest,
        turnState: String?,
        onResponseHeaders: suspend (OpenAiResponseHeaders) -> Unit,
        selectWireRequest: ((OpenAiResponsesWebSocketContext) -> OpenAiResponsesWireSelection)?,
        onDispatch: suspend (OpenAiResponsesDispatch) -> Unit,
        telemetry: ObservedOpenAiCall?,
        beforeSend: (suspend () -> Unit)?,
    ): WsAttemptOutcome {
        val existingConnection = takeReusableConnection(connectionKey)
        val connectionReused = existingConnection != null
        val (connection, handshakeMetadata) = if (existingConnection != null) {
            telemetry?.beginAttempt(transport = OpenAiTransportWireName.WebSocketV2)
            telemetry?.connection(existingConnection.generation, reused = true)
            telemetry?.webSocketHandshake(
                status = 101,
                requestId = null,
                oaiRequestId = null,
                cfRay = null,
                compression = existingConnection.negotiatedCompression,
                text = diagnosticText,
            )
            ConnectResult.Connected(existingConnection, handshakeMetadata = null)
        } else {
            when (
                val connectOutcome = establishWebSocketConnection(
                    wsUrl = wsUrl,
                    connectionKey = connectionKey,
                    auth = auth,
                    diagnosticText = diagnosticText,
                    fullRequest = fullRequest,
                    turnState = turnState,
                    telemetry = telemetry,
                    beforeSend = beforeSend,
                )
            ) {
                is ConnectResult.Connected -> connectOutcome
                is ConnectResult.FallbackToSse -> return WsAttemptOutcome.FallbackToSse(
                    generation = connectOutcome.generation,
                    reason = connectOutcome.reason,
                    cause = connectOutcome.cause,
                    httpStatus = connectOutcome.httpStatus,
                    diagnostic = connectOutcome.diagnostic,
                )
            }
        }

        val selection = try {
            selectWireRequest?.invoke(
                OpenAiResponsesWebSocketContext(
                    connectionGeneration = connection.generation,
                    connectionReused = connectionReused,
                    fullRequest = fullRequest,
                ),
            ) ?: OpenAiResponsesWireSelection.Full
        } catch (failure: Throwable) {
            telemetry?.endAttempt(failure, diagnosticText)
            throw failure
        }

        val inputSnapshot = fullRequest.input.toList()
        val (requestMode, wireRequest, usedPreviousResponseId) = when (selection) {
            OpenAiResponsesWireSelection.Full -> Triple(
                OpenAiResponsesRequestMode.Full,
                fullRequest.copy(previousResponseId = null, input = inputSnapshot),
                false,
            )

            is OpenAiResponsesWireSelection.Incremental -> Triple(
                OpenAiResponsesRequestMode.Incremental,
                fullRequest.copy(
                    previousResponseId = selection.previousResponseId,
                    input = selection.deltaInput.toList(),
                ),
                true,
            )
        }

        val wireText = encodeResponsesWsRequestText(wireRequest)
        val wireRawBytes = wireText.utf8Size()
        val fullRawBytes: Long
        var initialCandidateCache: WsInputBytesCache? = null
        var computeFullCache: (() -> WsInputBytesCache?)? = null
        if (telemetry != null && selection is OpenAiResponsesWireSelection.Incremental) {
            val cached = synchronized(stateLock) {
                lastSentInputCache.takeIf { activeConnection === connection }
            }
            val result = computeIncrementalWsFullRawBytes(
                wireRawBytes = wireRawBytes,
                previousResponseId = selection.previousResponseId,
                deltaInput = wireRequest.input,
                inputSnapshot = inputSnapshot,
                cached = cached,
            )
            fullRawBytes = result.fullRawBytes
            initialCandidateCache = result.candidateCache
        } else {
            fullRawBytes = wireRawBytes
            if (telemetry != null) {
                computeFullCache = {
                    buildFullWsInputBytesCache(wireRequest, wireRawBytes, inputSnapshot)
                }
            }
        }

        val queuedBytes = runCatching { connection.webSocket.queueSize() }.getOrDefault(0L)
        val context = currentCoroutineContext()
        try {
            context.ensureActive()
            checkCurrentAttempt(connection.generation)
        } catch (failure: Throwable) {
            discardConnection(connection, abort = true)
            throw failure
        }
        if (wireRawBytes > connection.effectiveMaxMessageBytes ||
            queuedBytes + wireRawBytes > client.webSocketEngineMaxMessageBytes
        ) {
            val cause = IllegalStateException(
                "WebSocket message exceeded maximum allowed UTF-8 size ($wireRawBytes > ${connection.effectiveMaxMessageBytes}).",
            )
            discardConnection(connection, abort = false)
            telemetry?.webSocketFallback(
                reason = OpenAiWebSocketFallbackReason.MessageTooLarge,
                requestMode = requestMode.wireName,
                fullRawBytes = fullRawBytes,
            )
            telemetry?.endAttempt(cause, diagnosticText)
            return WsAttemptOutcome.FallbackToSse(
                generation = connection.generation,
                reason = OpenAiWebSocketFallbackReason.MessageTooLarge,
                cause = cause,
            )
        }

        fun sendRejected(cause: Throwable): WsAttemptOutcome.FallbackToSse {
            discardConnection(connection, abort = true)
            context.ensureActive()
            checkCurrentAttempt(connection.generation)
            telemetry?.webSocketFallback(
                reason = OpenAiWebSocketFallbackReason.SendRejected,
                requestMode = requestMode.wireName,
                fullRawBytes = fullRawBytes,
            )
            telemetry?.endAttempt(cause, diagnosticText)
            return WsAttemptOutcome.FallbackToSse(
                generation = connection.generation,
                reason = OpenAiWebSocketFallbackReason.SendRejected,
                cause = diagnosticText.cause(cause),
            )
        }

        val requestFrames = connection.attachRequestFrames() ?: return sendRejected(
            connection.failureCause ?: IOException("WebSocket connection was no longer open before sending response.create."),
        )
        if (beforeSend != null) {
            try {
                beforeSend()
            } catch (rejected: Throwable) {
                connection.detachRequestFrames(requestFrames)
                telemetry?.endAttempt(rejected, diagnosticText)
                throw rejected
            }
        }
        val observation = ResponseAttemptObservation()
        observation.requestSentAt = client.clock.markNow().also { telemetry?.submitting(it) }
        val accepted = runCatching { connection.webSocket.send(wireText) }.getOrDefault(false)
        if (!accepted) {
            return sendRejected(IOException("WebSocket rejected outbound response.create before transmission."))
        }

        telemetry?.enqueued()
        telemetry?.webSocketRequestSent(
            requestMode = requestMode.wireName,
            fullRawBytes = fullRawBytes,
            sentRawBytes = wireRawBytes,
        )

        val stream = buildPostSendWebSocketFlow(
            connection = connection,
            handshakeMetadata = handshakeMetadata,
            requestFrames = requestFrames,
            observation = observation,
            diagnosticText = diagnosticText,
            requestMode = requestMode,
            fullRequest = fullRequest,
            usedPreviousResponseId = usedPreviousResponseId,
            onResponseHeaders = onResponseHeaders,
            onDispatch = onDispatch,
            telemetry = telemetry,
            initialCandidateCache = initialCandidateCache,
            computeFullCache = computeFullCache,
        )
        return WsAttemptOutcome.Stream(stream)
    }

    private sealed interface ConnectResult {
        data class Connected(
            val connection: ManagedWebSocketConnection,
            val handshakeMetadata: WebSocketHandshakeMetadata?,
        ) : ConnectResult

        data class FallbackToSse(
            val generation: Long,
            val reason: String,
            val cause: Throwable,
            val httpStatus: Int? = null,
            val diagnostic: OpenAiFailureDiagnostic? = null,
        ) : ConnectResult
    }

    private suspend fun establishWebSocketConnection(
        wsUrl: String,
        connectionKey: WebSocketConnectionKey,
        auth: ProviderTarget,
        diagnosticText: OpenAiDiagnosticText,
        fullRequest: ResponsesApiRequest,
        turnState: String?,
        telemetry: ObservedOpenAiCall?,
        beforeSend: (suspend () -> Unit)?,
    ): ConnectResult {
        currentCoroutineContext().ensureActive()
        check(!closed && !client.isClosed()) { "OpenAiResponsesTurnSession is closed." }
        telemetry?.beginAttempt(transport = OpenAiTransportWireName.WebSocketV2)
        val generation = generationCounter.incrementAndGet()
        val request = buildWebSocketHandshakeRequest(
            wsUrl = wsUrl,
            auth = auth,
            config = client.clientConfig,
            fullRequest = fullRequest,
            turnState = turnState,
        )
        telemetry?.connection(generation, reused = false)
        val outcome = performSingleHandshake(
            request = request,
            generation = generation,
            connectionKey = connectionKey,
            diagnosticText = diagnosticText,
            timeoutMillis = minOf(DefaultWebSocketHandshakeTimeoutMillis, client.clientConfig.requestTimeoutMillis),
            beforeSend = beforeSend,
        )
        telemetry?.handshakeFinished()
        return when (outcome) {
            is HandshakeOutcome.Opened -> {
                val conn = outcome.connection
                telemetry?.webSocketHandshake(
                    status = 101,
                    requestId = outcome.handshakeMetadata.rawRequestId,
                    oaiRequestId = outcome.handshakeMetadata.oaiRequestId,
                    cfRay = outcome.handshakeMetadata.cfRay,
                    compression = conn.negotiatedCompression,
                    text = diagnosticText,
                )
                val context = currentCoroutineContext()
                if (!context.isActive) {
                    conn.abortAndCancel()
                    context.ensureActive()
                }
                val invalidHeader = outcome.maxMessageBytesHeader is WebSocketMaxMessageBytesHeader.Invalid
                val decision = synchronized(stateLock) {
                    val result = decideWebSocketHandshakeInstall(
                        sessionClosed = closed,
                        clientClosed = client.isClosed(),
                        expectedGeneration = generation,
                        currentGeneration = generationCounter.get(),
                        connectionAlive = conn.isAlive,
                    )
                    if (result == WebSocketHandshakeInstallDecision.Install && !invalidHeader) {
                        setActiveConnectionLocked(conn)
                    }
                    result
                }
                when {
                    decision == WebSocketHandshakeInstallDecision.SessionClosed -> {
                        conn.abortAndCancel()
                        throw IllegalStateException("OpenAiResponsesTurnSession was closed during WebSocket handshake.")
                    }
                    decision == WebSocketHandshakeInstallDecision.ConnectionReset -> {
                        conn.abortAndCancel()
                        throw IllegalStateException("OpenAiResponsesTurnSession connection was reset during WebSocket handshake.")
                    }
                    invalidHeader -> {
                        val cause = IllegalStateException("Invalid $HeaderCodexWebSocketMaxMessageBytes handshake header.")
                        conn.closeGracefully(client.webSocketCloseScheduler())
                        telemetry?.webSocketFallback(reason = OpenAiWebSocketFallbackReason.InvalidMaxMessageBytes)
                        telemetry?.endAttempt(cause, diagnosticText)
                        ConnectResult.FallbackToSse(
                            generation = generation,
                            reason = OpenAiWebSocketFallbackReason.InvalidMaxMessageBytes,
                            cause = cause,
                            httpStatus = 101,
                        )
                    }
                    decision == WebSocketHandshakeInstallDecision.PreInstallDead -> {
                        val cause = conn.failureCause ?: IOException("WebSocket connection closed before handshake installation.")
                        conn.abortAndCancel()
                        telemetry?.webSocketFallback(reason = OpenAiWebSocketFallbackReason.HandshakeTransportError)
                        telemetry?.endAttempt(cause, diagnosticText)
                        ConnectResult.FallbackToSse(
                            generation = generation,
                            reason = OpenAiWebSocketFallbackReason.HandshakeTransportError,
                            cause = diagnosticText.cause(cause),
                        )
                    }
                    else -> ConnectResult.Connected(conn, outcome.handshakeMetadata)
                }
            }

            is HandshakeOutcome.TransportFailed -> {
                val reason = outcome.fallbackReason()
                telemetry?.webSocketFallback(reason = reason)
                telemetry?.endAttempt(outcome.cause, diagnosticText)
                ConnectResult.FallbackToSse(
                    generation = generation,
                    reason = reason,
                    cause = diagnosticText.cause(outcome.cause),
                )
            }

            is HandshakeOutcome.HttpRejected -> {
                telemetry?.webSocketHandshake(
                    status = outcome.status,
                    requestId = outcome.rawRequestId,
                    oaiRequestId = outcome.oaiRequestId,
                    cfRay = outcome.cfRay,
                    compression = null,
                    text = diagnosticText,
                )
                when (val action = classifyHandshakeRejection(outcome, client.clientConfig.retry, diagnosticText)) {
                    is HandshakeRejectionAction.Fallback -> {
                        val httpFailure = outcome.toHttpStreamException(diagnosticText)
                        telemetry?.webSocketFallback(reason = action.reason)
                        telemetry?.endAttempt(httpFailure, diagnosticText)
                        ConnectResult.FallbackToSse(
                            generation = generation,
                            reason = action.reason,
                            cause = httpFailure,
                            httpStatus = outcome.status,
                            diagnostic = outcome.diagnostic,
                        )
                    }

                    is HandshakeRejectionAction.Fail -> {
                        telemetry?.endAttempt(action.exception, diagnosticText)
                        throw action.exception
                    }

                    HandshakeRejectionAction.Retry -> {
                        val httpFailure = outcome.toHttpStreamException(diagnosticText)
                        telemetry?.endAttempt(httpFailure, diagnosticText)
                        throw OpenAiRetryableStreamException(outcome.diagnostic, httpFailure, outcome.retryAfter)
                    }
                }
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun performSingleHandshake(
        request: Request,
        generation: Long,
        connectionKey: WebSocketConnectionKey,
        diagnosticText: OpenAiDiagnosticText,
        timeoutMillis: Long,
        beforeSend: (suspend () -> Unit)?,
    ): HandshakeOutcome {
        val startedAt = client.clock.markNow()
        val totalBudget = timeoutMillis.milliseconds
        val first = CompletableDeferred<HandshakeFirstOutcome>()
        val managedConnection = AtomicReference<ManagedWebSocketConnection?>(null)
        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (first.isCompleted) {
                    runCatching { webSocket.cancel() }
                    return
                }
                var openedConnection: ManagedWebSocketConnection? = null
                try {
                    val negotiated = parseNegotiatedWebSocketCompression(response.headers("Sec-WebSocket-Extensions"))
                    val maxHeader = parseWebSocketMaxMessageBytesHeader(response.headers(HeaderCodexWebSocketMaxMessageBytes))
                    val effectiveMaxBytes = when (maxHeader) {
                        is WebSocketMaxMessageBytesHeader.Valid -> minOf(maxHeader.bytes, client.webSocketEngineMaxMessageBytes)
                        WebSocketMaxMessageBytesHeader.Absent -> client.webSocketEngineMaxMessageBytes
                        WebSocketMaxMessageBytesHeader.Invalid -> client.webSocketEngineMaxMessageBytes
                    }
                    val metadata = WebSocketHandshakeMetadata(
                        turnState = response.firstNonBlankHeader(HeaderCodexTurnState),
                        rawRequestId = response.firstNonBlankHeader("x-request-id")?.let(diagnosticText::clean),
                        oaiRequestId = response.firstNonBlankHeader("x-oai-request-id")?.let(diagnosticText::clean),
                        cfRay = response.firstNonBlankHeader("cf-ray")?.let(diagnosticText::clean),
                    )
                    val conn = ManagedWebSocketConnection(
                        generation = generation,
                        key = connectionKey,
                        webSocket = webSocket,
                        negotiatedCompression = negotiated,
                        effectiveMaxMessageBytes = effectiveMaxBytes,
                        onDead = ::detachDeadConnection,
                    )
                    openedConnection = conn
                    managedConnection.set(conn)
                    if (!first.complete(HandshakeOutcome.Opened(conn, maxHeader, metadata))) {
                        conn.abortAndCancel()
                    }
                } catch (failure: Throwable) {
                    if (openedConnection != null) {
                        openedConnection.abortAndCancel()
                    } else {
                        runCatching { webSocket.cancel() }
                    }
                    first.completeExceptionally(failure)
                    if (failure is Error) throw failure
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                managedConnection.get()?.onTextMessage(text, client.clock.markNow())
                    ?: runCatching { webSocket.cancel() }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                managedConnection.get()?.onBinaryMessage(bytes.size, client.clock.markNow())
                    ?: runCatching { webSocket.cancel() }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                managedConnection.get()?.onServerClosing(code, reason)
                    ?: runCatching { webSocket.cancel() }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                managedConnection.get()?.onServerClosed(code, reason)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val existing = managedConnection.get()
                if (existing != null) {
                    runCatching { response?.close() }
                    existing.onTransportFailure(t)
                    return
                }
                if (response == null) {
                    if (!first.complete(HandshakeOutcome.TransportFailed(t))) {
                        val opened = managedConnection.get()
                        if (opened != null) {
                            opened.onTransportFailure(t)
                        } else {
                            runCatching { webSocket.cancel() }
                        }
                    }
                    return
                }
                var bodyDeferred: CompletableDeferred<Result<ByteArray>>? = null
                try {
                    val status = response.code
                    val isMalformed101 = status == 101
                    val knownZeroLength = !isMalformed101 && response.body.contentLength() == 0L
                    val bodySlot = when {
                        isMalformed101 -> null
                        knownZeroLength -> CompletableDeferred(Result.success(ByteArray(0)))
                        else -> CompletableDeferred()
                    }
                    bodyDeferred = bodySlot
                    if (!first.complete(HttpRejectedHead(status, response.headers, t, bodySlot))) {
                        runCatching { webSocket.cancel() }
                        runCatching { response.close() }
                        return
                    }
                    if (isMalformed101) {
                        runCatching { webSocket.cancel() }
                        runCatching { response.close() }
                        return
                    }
                    if (knownZeroLength) {
                        runCatching { response.close() }
                        return
                    }
                    readBoundedOkHttpErrorBodyInto(
                        response = response,
                        webSocket = webSocket,
                        startedAt = startedAt,
                        totalBudget = totalBudget,
                        timeoutMillis = timeoutMillis,
                        target = bodySlot!!,
                    )
                } catch (failure: Throwable) {
                    runCatching { webSocket.cancel() }
                    runCatching { response.close() }
                    if (!first.completeExceptionally(failure) && bodyDeferred != null) {
                        if (failure is Error) {
                            bodyDeferred.completeExceptionally(failure)
                        } else {
                            bodyDeferred.complete(Result.failure(failure))
                        }
                    }
                    if (failure is Error) throw failure
                }
            }
        }

        beforeSend?.invoke()
        val ws = webSocketFactory.newWebSocket(request, listener)
        fun abortHandshake(cause: CancellationException? = null) {
            first.cancel(cause)
            if (first.isCompleted && !first.isCancelled && first.getCompletionExceptionOrNull() == null) {
                (first.getCompleted() as? HttpRejectedHead)?.body?.cancel(cause)
            }
            runCatching { ws.cancel() }
            managedConnection.get()?.abortAndCancel()
        }
        val registered = synchronized(stateLock) {
            if (closed || client.isClosed()) {
                false
            } else {
                pendingHandshakeSocket = ws
                true
            }
        }
        if (!registered) {
            abortHandshake()
            currentCoroutineContext().ensureActive()
            throw IllegalStateException("OpenAiResponsesTurnSession is closed.")
        }

        return try {
            val remaining = remainingBudget(startedAt, totalBudget)
            val firstOutcome = (
                if (remaining > Duration.ZERO) {
                    withTimeoutOrNull(remaining) { first.await() }
                } else {
                    null
                }
                ) ?: run {
                val timeout = HandshakeOutcome.TransportFailed(WebSocketHandshakeTimeoutException(timeoutMillis))
                if (first.complete(timeout)) {
                    runCatching { ws.cancel() }
                    timeout
                } else {
                    currentCoroutineContext().ensureActive()
                    first.await()
                }
            }
            currentCoroutineContext().ensureActive()
            when (firstOutcome) {
                is HandshakeOutcome.Opened,
                is HandshakeOutcome.TransportFailed,
                -> firstOutcome

                is HttpRejectedHead -> {
                    val bodyResult = firstOutcome.body?.await()
                    currentCoroutineContext().ensureActive()
                    val rejected = buildHttpRejectedOutcome(firstOutcome, bodyResult, diagnosticText)
                    currentCoroutineContext().ensureActive()
                    rejected
                }
            }
        } catch (cancelled: CancellationException) {
            abortHandshake(cancelled)
            throw cancelled
        } finally {
            synchronized(stateLock) {
                if (pendingHandshakeSocket === ws) {
                    pendingHandshakeSocket = null
                }
            }
        }
    }

    private fun buildPostSendWebSocketFlow(
        connection: ManagedWebSocketConnection,
        handshakeMetadata: WebSocketHandshakeMetadata?,
        requestFrames: ArrayDeque<WsInboundFrame>,
        observation: ResponseAttemptObservation,
        diagnosticText: OpenAiDiagnosticText,
        requestMode: OpenAiResponsesRequestMode,
        fullRequest: ResponsesApiRequest,
        usedPreviousResponseId: Boolean,
        onResponseHeaders: suspend (OpenAiResponseHeaders) -> Unit,
        onDispatch: suspend (OpenAiResponsesDispatch) -> Unit,
        telemetry: ObservedOpenAiCall?,
        initialCandidateCache: WsInputBytesCache?,
        computeFullCache: (() -> WsInputBytesCache?)?,
    ): Flow<ObservedResponseEvent> = flow {
        var observedResponseId: String? = null
        var terminalDelivered = false
        var completedTerminalDelivered = false
        var attemptFailure: Throwable? = null
        var candidateCache: WsInputBytesCache? = initialCandidateCache
        try {
            if (computeFullCache != null) {
                candidateCache = try {
                    computeFullCache()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                }
            }
            onDispatch(
                OpenAiResponsesDispatch(
                    transport = OpenAiResponsesTransport.WebSocketV2,
                    requestMode = requestMode,
                    connectionGeneration = connection.generation,
                    fullRequest = fullRequest,
                    usedPreviousResponseId = usedPreviousResponseId,
                ),
            )
            var currentHeaders = OpenAiResponseHeaders(
                turnState = handshakeMetadata?.turnState,
                requestId = handshakeMetadata?.providerRequestId,
                httpStatus = 101,
            )
            onResponseHeaders(currentHeaders)

            val decodedStream: Flow<ObservedResponseEvent> = flow {
                while (true) {
                    val frame = connection.nextFrame(requestFrames) ?: break
                    when (frame) {
                        is WsInboundFrame.Text -> {
                            telemetry?.inbound(frame.receivedAt)
                            val decoded = try {
                                decodeObservedWebSocketEvent(frame.text)
                            } catch (failure: SerializationException) {
                                throw postSendFailure(
                                    reason = "malformed_json",
                                    termination = OpenAiFailureTermination.StreamError,
                                    handshakeMetadata = handshakeMetadata,
                                    responseId = observedResponseId,
                                    text = diagnosticText,
                                    cause = failure,
                                )
                            }
                            val event = decoded.event
                            telemetry?.event(event, diagnosticText, frame.receivedAt)
                            val responseId = event.responseIdentifier()
                            if (!responseId.isNullOrEmpty() && responseId != observedResponseId) {
                                observedResponseId = diagnosticText.clean(responseId)
                            }
                            event.moderationFailureOrNull(
                                httpStatus = 101,
                                requestId = handshakeMetadata?.providerRequestId,
                                responseId = observedResponseId?.takeIf(String::isNotEmpty),
                                text = diagnosticText,
                            )?.let { throw it }

                            when (event) {
                                is ResponsesStreamEvent.Metadata -> {
                                    event.headers?.firstNonBlankHeader(HeaderCodexTurnState)?.let { updated ->
                                        currentHeaders = currentHeaders.copy(turnState = updated)
                                        onResponseHeaders(currentHeaders)
                                    }
                                }
                                is ResponsesStreamEvent.Error -> {
                                    event.headers?.extractRetryAfterHeader()?.let { retryAfter ->
                                        currentHeaders = currentHeaders.copy(retryAfter = retryAfter)
                                        onResponseHeaders(currentHeaders)
                                    }
                                }
                                else -> Unit
                            }

                            val observedEvent = observation.observe(decoded, frame.receivedAt)
                            emit(observedEvent)
                            if (event.isResponseTerminal()) {
                                break
                            }
                        }

                        is WsInboundFrame.Binary -> {
                            telemetry?.inbound(frame.receivedAt)
                            throw postSendFailure(
                                reason = "unexpected_binary_frame",
                                termination = OpenAiFailureTermination.StreamError,
                                handshakeMetadata = handshakeMetadata,
                                responseId = observedResponseId,
                                text = diagnosticText,
                                detail = "Received unexpected binary WebSocket frame (${frame.byteCount} bytes).",
                            )
                        }

                        is WsInboundFrame.Closed -> {
                            throw postSendFailure(
                                reason = "closed_before_terminal",
                                termination = OpenAiFailureTermination.MissingTerminal,
                                handshakeMetadata = handshakeMetadata,
                                responseId = observedResponseId,
                                text = diagnosticText,
                                detail = "WebSocket closed before terminal response event (code=${frame.code}).",
                            )
                        }

                        is WsInboundFrame.Failed -> {
                            throw postSendFailure(
                                reason = "transport_failure_after_send",
                                termination = OpenAiFailureTermination.TransportError,
                                handshakeMetadata = handshakeMetadata,
                                responseId = observedResponseId,
                                text = diagnosticText,
                                cause = frame.cause,
                            )
                        }
                    }
                }
            }

            decodedStream
                .withSseIdleTimeout(client.clientConfig.sseIdleTimeoutMillis, telemetry, client.clock)
                .collect { observedEvent ->
                    emit(observedEvent)
                    if (observedEvent.event.isResponseTerminal()) {
                        terminalDelivered = true
                        completedTerminalDelivered = observedEvent.event is ResponsesStreamEvent.Completed
                    }
                }

            if (!terminalDelivered) {
                throw postSendFailure(
                    reason = "closed_before_terminal",
                    termination = OpenAiFailureTermination.MissingTerminal,
                    handshakeMetadata = handshakeMetadata,
                    responseId = observedResponseId,
                    text = diagnosticText,
                    detail = "WebSocket stream ended without a terminal response event.",
                )
            }
        } catch (cancelled: CancellationException) {
            attemptFailure = cancelled
            throw cancelled
        } catch (idle: OpenAiSseIdleTimeoutException) {
            val wrapped = postSendFailure(
                reason = "idle_timeout",
                termination = OpenAiFailureTermination.TransportError,
                handshakeMetadata = handshakeMetadata,
                responseId = observedResponseId,
                text = diagnosticText,
                cause = idle,
            )
            attemptFailure = wrapped
            throw wrapped
        } catch (failure: Throwable) {
            attemptFailure = failure
            throw failure
        } finally {
            var duplicate: IllegalStateException? = null
            val hadUnexpectedTrailing = connection.detachRequestFrames(requestFrames) { text ->
                if (terminalDelivered && attemptFailure == null && duplicate == null) {
                    val trailing = try {
                        decodeObservedWebSocketEvent(text).event
                    } catch (_: IllegalArgumentException) {
                        null
                    }
                    if (trailing?.isResponseTerminal() == true) {
                        duplicate = IllegalStateException("Multiple terminal events for one WebSocket response.")
                    }
                }
            }
            if (!terminalDelivered || attemptFailure != null || hadUnexpectedTrailing || !connection.isAlive) {
                discardConnection(connection, abort = true)
            } else if (completedTerminalDelivered && candidateCache != null) {
                synchronized(stateLock) {
                    if (activeConnection === connection && connection.isAlive) {
                        lastSentInputCache = candidateCache
                    }
                }
            } else {
                synchronized(stateLock) {
                    if (activeConnection === connection) {
                        lastSentInputCache = null
                    }
                }
            }
            telemetry?.endAttempt(attemptFailure ?: duplicate, diagnosticText)
            duplicate?.let { throw it }
        }
    }

    private fun takeReusableConnection(key: WebSocketConnectionKey): ManagedWebSocketConnection? {
        val stale = synchronized(stateLock) {
            val current = activeConnection ?: return null
            if (current.isAlive && current.key == key) {
                return current
            }
            setActiveConnectionLocked(null)
            current
        }
        stale.closeGracefully(client.webSocketCloseScheduler())
        return null
    }

    private fun detachDeadConnection(connection: ManagedWebSocketConnection) {
        synchronized(stateLock) {
            if (activeConnection === connection) {
                setActiveConnectionLocked(null)
            }
        }
    }

    private fun discardConnection(connection: ManagedWebSocketConnection, abort: Boolean) {
        synchronized(stateLock) {
            if (activeConnection === connection) {
                setActiveConnectionLocked(null)
            }
        }
        if (abort) {
            connection.abortAndCancel()
        } else {
            connection.closeGracefully(client.webSocketCloseScheduler())
        }
    }
}

private const val PreviousResponseIdWirePrefix: String = ",\"previous_response_id\":"

internal class WsInputBytesCache(
    val items: List<ResponseItem?>,
    val cachedEntryBytes: Long,
)

internal data class WsIncrementalBytesResult(
    val fullRawBytes: Long,
    val candidateCache: WsInputBytesCache,
)

internal fun encodeResponsesWsRequestText(request: ResponsesApiRequest): String =
    OpenAiJsonCodec.encodeToString(
        ResponsesWsRequest.serializer(),
        ResponsesWsRequest.ResponseCreate(request),
    )

internal fun responseItemEntryBytes(item: ResponseItem): Long =
    OpenAiJsonCodec.encodeToString(ResponseItem.serializer(), item).utf8Size() + 1L

private fun innerBytesFromEntryBytes(entryBytes: Long): Long =
    (entryBytes - 1L).coerceAtLeast(0L)

private fun previousResponseIdFieldBytes(previousResponseId: String): Long =
    PreviousResponseIdWirePrefix.length.toLong() +
        OpenAiJsonCodec.encodeToString(String.serializer(), previousResponseId).utf8Size()

/**
 * Returns a deeply immutable copy of [item] when Kotlin structural equality implies
 * byte-for-byte JSON equality, or `null` when the item must be re-measured each turn.
 */
internal fun freezeForBytesCache(item: ResponseItem): ResponseItem? = when (item) {
    is ResponseItem.FunctionCall,
    is ResponseItem.CustomToolCall,
    is ResponseItem.ImageGenerationCall,
    is ResponseItem.Compaction,
    is ResponseItem.CompactionSummary,
    ResponseItem.CompactionTrigger,
    is ResponseItem.ContextCompaction,
    ResponseItem.Other,
    -> item

    is ResponseItem.Message -> item.copy(content = item.content.toList())
    is ResponseItem.AgentMessage -> item.copy(content = item.content.toList())
    is ResponseItem.Reasoning -> item.copy(
        summary = item.summary.toList(),
        content = item.content?.toList(),
    )
    is ResponseItem.FunctionCallOutput -> when (val body = item.output.body) {
        is FunctionCallOutputBody.ContentItems -> item.copy(
            output = item.output.copy(body = body.copy(items = body.items.toList())),
        )
        is FunctionCallOutputBody.Text -> item
    }
    is ResponseItem.CustomToolCallOutput -> when (val body = item.output.body) {
        is FunctionCallOutputBody.ContentItems -> item.copy(
            output = item.output.copy(body = body.copy(items = body.items.toList())),
        )
        is FunctionCallOutputBody.Text -> item
    }
    is ResponseItem.WebSearchCall -> {
        val action = item.action
        if (action is WebSearchAction.Search) {
            val queries = action.queries
            if (queries != null) item.copy(action = action.copy(queries = queries.toList())) else item
        } else {
            item
        }
    }

    is ResponseItem.LocalShellCall,
    is ResponseItem.AdditionalTools,
    is ResponseItem.ClientToolSearchCall,
    is ResponseItem.ServerToolSearchCall,
    is ResponseItem.McpToolCallOutput,
    is ResponseItem.ClientToolSearchOutput,
    is ResponseItem.ServerToolSearchOutput,
    -> null
}

internal fun buildFullWsInputBytesCache(
    wireRequest: ResponsesApiRequest,
    wireRawBytes: Long,
    inputSnapshot: List<ResponseItem>,
): WsInputBytesCache? {
    if (inputSnapshot.isEmpty()) {
        return WsInputBytesCache(emptyList(), 0L)
    }
    val frozenItems = ArrayList<ResponseItem?>(inputSnapshot.size)
    var uncachedBytes = 0L
    for (item in inputSnapshot) {
        val frozen = freezeForBytesCache(item)
        frozenItems.add(frozen)
        if (frozen == null) {
            uncachedBytes += responseItemEntryBytes(item)
        }
    }
    val emptyTemplateBytes = encodeResponsesWsRequestText(wireRequest.copy(input = emptyList())).utf8Size()
    val pInner = wireRawBytes - emptyTemplateBytes
    if (pInner < 2L) return null
    val cachedEntryBytes = (pInner + 1L) - uncachedBytes
    if (cachedEntryBytes < 0L) return null
    return WsInputBytesCache(frozenItems, cachedEntryBytes)
}

internal fun computeIncrementalWsFullRawBytes(
    wireRawBytes: Long,
    previousResponseId: String,
    deltaInput: List<ResponseItem>,
    inputSnapshot: List<ResponseItem>,
    cached: WsInputBytesCache?,
): WsIncrementalBytesResult {
    val deltaEntryBytes = LongArray(deltaInput.size)
    var bDelta = 0L
    for (i in deltaInput.indices) {
        val entryBytes = responseItemEntryBytes(deltaInput[i])
        deltaEntryBytes[i] = entryBytes
        bDelta += entryBytes
    }

    val prefixSize = cached?.items?.size ?: 0
    var recomputedUncached = 0L
    var prefixMatched = cached != null && inputSnapshot.size >= prefixSize
    if (prefixMatched && cached != null) {
        for (i in 0 until prefixSize) {
            val cachedItem = cached.items[i]
            val currentItem = inputSnapshot[i]
            if (cachedItem != null) {
                if (cachedItem != currentItem) {
                    prefixMatched = false
                    break
                }
            } else {
                recomputedUncached += responseItemEntryBytes(currentItem)
            }
        }
    }

    val nextItems = ArrayList<ResponseItem?>(inputSnapshot.size)
    var fullEntryBytes = 0L
    var nextCachedEntryBytes = 0L

    fun append(entryBytes: Long, frozen: ResponseItem?) {
        nextItems.add(frozen)
        fullEntryBytes += entryBytes
        if (frozen != null) nextCachedEntryBytes += entryBytes
    }

    if (prefixMatched && cached != null) {
        nextItems.addAll(cached.items)
        nextCachedEntryBytes = cached.cachedEntryBytes
        fullEntryBytes = nextCachedEntryBytes + recomputedUncached
        val suffix = inputSnapshot.subList(prefixSize, inputSnapshot.size)
        val deltaStartInSuffix = suffix.size - deltaInput.size
        var deltaMatchesSuffixTail = deltaStartInSuffix >= 0 && deltaInput.isNotEmpty()
        val frozenTail = if (deltaMatchesSuffixTail) arrayOfNulls<ResponseItem>(deltaInput.size) else null
        if (deltaMatchesSuffixTail && frozenTail != null) {
            for (j in deltaInput.indices) {
                val s = suffix[deltaStartInSuffix + j]
                val d = deltaInput[j]
                val frozenS = freezeForBytesCache(s)
                if (s !== d && (frozenS == null || s != d)) {
                    deltaMatchesSuffixTail = false
                    break
                }
                frozenTail[j] = frozenS
            }
        }
        if (deltaMatchesSuffixTail && frozenTail != null) {
            for (i in 0 until deltaStartInSuffix) {
                val item = suffix[i]
                val entryBytes = responseItemEntryBytes(item)
                val frozen = freezeForBytesCache(item)
                append(entryBytes, frozen)
            }
            for (j in deltaInput.indices) {
                append(deltaEntryBytes[j], frozenTail[j])
            }
        } else {
            for (item in suffix) {
                val entryBytes = responseItemEntryBytes(item)
                val frozen = freezeForBytesCache(item)
                append(entryBytes, frozen)
            }
        }
    } else {
        for (item in inputSnapshot) {
            val entryBytes = responseItemEntryBytes(item)
            val frozen = freezeForBytesCache(item)
            append(entryBytes, frozen)
        }
    }

    val prevIdFieldBytes = previousResponseIdFieldBytes(previousResponseId)
    val fullRawBytes = wireRawBytes -
        prevIdFieldBytes -
        innerBytesFromEntryBytes(bDelta) +
        innerBytesFromEntryBytes(fullEntryBytes)
    return WsIncrementalBytesResult(
        fullRawBytes = fullRawBytes,
        candidateCache = WsInputBytesCache(nextItems, nextCachedEntryBytes),
    )
}

private class WebSocketHandshakeTimeoutException(timeoutMillis: Long) :
    IOException("OpenAI Responses WebSocket handshake timed out after $timeoutMillis ms.")

private fun HandshakeOutcome.TransportFailed.fallbackReason(): String =
    if (cause is WebSocketHandshakeTimeoutException) {
        OpenAiWebSocketFallbackReason.HandshakeTimeout
    } else {
        OpenAiWebSocketFallbackReason.HandshakeTransportError
    }

private fun buildWebSocketHandshakeRequest(
    wsUrl: String,
    auth: ProviderTarget,
    config: OpenAiClientConfig,
    fullRequest: ResponsesApiRequest,
    turnState: String?,
): Request {
    val builder = Request.Builder()
        .url(wsUrl)
        .header(HttpHeaders.Authorization, "Bearer ${auth.bearerToken}")
        .header(HttpHeaders.CodexOriginator, config.originator)
        .header(HttpHeaders.UserAgent, config.userAgent)
        .header(HeaderOpenAiBeta, ResponsesWebSocketsV2BetaValue)
    auth.chatGptAccountId?.takeIf(String::isNotBlank)?.let { accountId ->
        builder.header(HttpHeaders.ChatGptAccountId, accountId)
    }
    applyCodexResponsesHeaders(fullRequest, turnState) { name, value -> builder.header(name, value) }
    // Deliberately omit Sec-WebSocket-Extensions and Content-Encoding so OkHttp negotiates
    // RFC 7692 permessage-deflate natively without HTTP entity compression.
    return builder.build()
}

private fun remainingBudget(startedAt: ComparableTimeMark, totalBudget: Duration): Duration =
    (totalBudget - startedAt.elapsedNow()).coerceIn(Duration.ZERO, totalBudget)

private fun buildHttpRejectedOutcome(
    head: HttpRejectedHead,
    bodyResult: Result<ByteArray>?,
    text: OpenAiDiagnosticText,
): HandshakeOutcome.HttpRejected {
    val rawRequestId = head.headers.firstNonBlankHeader("x-request-id")?.let(text::clean)
    val oaiRequestId = head.headers.firstNonBlankHeader("x-oai-request-id")?.let(text::clean)
    val requestId = oaiRequestId ?: rawRequestId
    val cfRay = head.headers.firstNonBlankHeader("cf-ray")?.let(text::clean)
    val retryAfter = parseRetryAfterHeader(head.headers.firstNonBlankHeader(HttpHeaders.RetryAfter))
    val baseDiagnostic: OpenAiFailureDiagnostic
    val limited: Boolean
    val cause: Throwable
    when {
        bodyResult == null -> {
            baseDiagnostic = httpBodyIssue(text.summary(head.originalCause))
            limited = false
            cause = head.originalCause
        }
        bodyResult.isFailure -> {
            val readFailure = bodyResult.exceptionOrNull() ?: head.originalCause
            baseDiagnostic = httpBodyIssue("Could not read HTTP error body: ${text.summary(readFailure)}")
            limited = false
            cause = readFailure
        }
        else -> {
            val bytes = bodyResult.getOrThrow()
            val tooLarge = bytes.size > MaxOpenAiErrorBodyBytes
            val bodyText = bytes.decodeToString()
            val tooDeep = !tooLarge && !bodyText.hasSafeJsonDepth()
            limited = tooLarge || tooDeep
            baseDiagnostic = when {
                tooLarge -> httpBodyIssue("HTTP error body exceeded $MaxOpenAiErrorBodyBytes bytes", bodyText, text, truncated = true)
                tooDeep -> httpBodyIssue("HTTP error body exceeded JSON depth $MaxOpenAiErrorJsonDepth", bodyText, text)
                else -> bodyText.httpFailureDiagnostic(text)
            }
            cause = head.originalCause
        }
    }
    val diagnostic = baseDiagnostic.copy(
        httpStatus = head.status,
        requestId = rawRequestId,
        oaiRequestId = oaiRequestId,
        cfRay = cfRay,
    )
    return HandshakeOutcome.HttpRejected(
        status = head.status,
        rawRequestId = rawRequestId,
        requestId = requestId,
        oaiRequestId = oaiRequestId,
        cfRay = cfRay,
        retryAfter = retryAfter,
        diagnostic = diagnostic,
        bodyLimitExceeded = limited,
        cause = cause,
    )
}

private fun readBoundedOkHttpErrorBodyInto(
    response: Response,
    webSocket: WebSocket,
    startedAt: ComparableTimeMark,
    totalBudget: Duration,
    timeoutMillis: Long,
    target: CompletableDeferred<Result<ByteArray>>,
) {
    var consumedCleanly = false
    try {
        if (target.isCompleted) return
        val remainingNanos = remainingBudget(startedAt, totalBudget).inWholeNanoseconds
        if (remainingNanos <= 0L) {
            target.complete(
                Result.failure(
                    SocketTimeoutException(
                        "Timed out reading WebSocket handshake HTTP error body after $timeoutMillis ms.",
                    ),
                ),
            )
            return
        }
        val source = response.body.source()
        val out = Buffer()
        val limit = MaxOpenAiErrorBodyBytes + 1L
        var total = 0L
        source.timeout().intersectWith(Timeout().deadline(remainingNanos, TimeUnit.NANOSECONDS)) {
            while (total < limit && !target.isCompleted) {
                val read = source.read(out, minOf(8192L, limit - total))
                if (read < 0L) break
                total += read
            }
        }
        if (target.isCompleted) return
        val bytes = out.readByteArray()
        if (bytes.size <= MaxOpenAiErrorBodyBytes) {
            consumedCleanly = true
        }
        target.complete(Result.success(bytes))
    } catch (cancelled: CancellationException) {
        target.completeExceptionally(cancelled)
    } catch (failure: Exception) {
        target.complete(Result.failure(failure))
    } catch (error: Error) {
        target.completeExceptionally(error)
        throw error
    } finally {
        if (!consumedCleanly) {
            runCatching { webSocket.cancel() }
        }
        runCatching { response.close() }
    }
}

private fun HandshakeOutcome.HttpRejected.toHttpStreamException(
    text: OpenAiDiagnosticText,
): OpenAiHttpStreamException = OpenAiHttpStreamException(
    status = status,
    requestId = requestId,
    cause = cause?.let(text::cause),
).apply {
    bodyLimitExceeded = this@toHttpStreamException.bodyLimitExceeded
    retryAfter = this@toHttpStreamException.retryAfter
    failureDiagnostic = this@toHttpStreamException.diagnostic
}

private val NonDegradingProtocolReasons: Set<OpenAiFailureReason> = setOf(
    OpenAiFailureReason.AuthenticationError,
    OpenAiFailureReason.FlexUnavailable,
    OpenAiFailureReason.InferenceHookDenied,
    OpenAiFailureReason.AccessProgramNotEnabled,
    OpenAiFailureReason.ModelNotFound,
    OpenAiFailureReason.ContextLengthExceeded,
    OpenAiFailureReason.InvalidEncryptedContent,
)

private fun OpenAiFailureDiagnostic?.isInvalidTurnState(): Boolean =
    this != null && (errorCode == "invalid_turn_state" || errorType == "invalid_turn_state")

internal fun decideHandshakeRejection(
    status: Int,
    diagnostic: OpenAiFailureDiagnostic,
    bodyLimitExceeded: Boolean,
    retry: OpenAiClientRetryConfig,
): HandshakeRejectionDecision {
    val reason = diagnostic.reason
    // Priority 1: Explicit policy or moderation rejections never degrade to SSE.
    if (reason?.isPolicyBlock() == true) {
        return HandshakeRejectionDecision.FailModeration
    }
    // Priority 2: Auth, quota/billing exhaustion, and explicit non-upgrade business errors never degrade.
    if (reason?.isBillingOrQuotaExhausted() == true ||
        status == 401 ||
        status == 403 ||
        reason in NonDegradingProtocolReasons
    ) {
        return HandshakeRejectionDecision.Fail
    }
    // W1: 408 and 429 share finite retry classification via the single HTTP status truth table.
    if (status == 408 || status == 429) {
        return if (!bodyLimitExceeded && HttpStatusCode.fromValue(status).isRetryableOpenAiStatus(retry, diagnostic)) {
            HandshakeRejectionDecision.Retry
        } else {
            HandshakeRejectionDecision.Fail
        }
    }
    // A rejected routing hint is not a rejected upgrade. Let the provider recover without the hint.
    if (status in 400..499 && !bodyLimitExceeded && diagnostic.isInvalidTurnState()) {
        return HandshakeRejectionDecision.Fail
    }
    // Priority 3: Explicit upgrade rejection statuses and 5xx degrade this Turn to full HTTP SSE.
    val fallbackReason = when (status) {
        426 -> OpenAiWebSocketFallbackReason.Http426
        405 -> OpenAiWebSocketFallbackReason.Http405
        404 -> OpenAiWebSocketFallbackReason.Http404
        400 -> OpenAiWebSocketFallbackReason.Http400
        501 -> OpenAiWebSocketFallbackReason.Http501
        in 500..599 -> OpenAiWebSocketFallbackReason.Http5xx
        else -> null
    }
    if (fallbackReason != null) {
        return HandshakeRejectionDecision.Fallback(fallbackReason)
    }
    // Priority 4: Unknown rejections (including 3xx redirects and other 4xx) preserve the original error.
    return HandshakeRejectionDecision.Fail
}

private fun classifyHandshakeRejection(
    outcome: HandshakeOutcome.HttpRejected,
    retry: OpenAiClientRetryConfig,
    text: OpenAiDiagnosticText,
): HandshakeRejectionAction = when (
    val decision = decideHandshakeRejection(
        status = outcome.status,
        diagnostic = outcome.diagnostic,
        bodyLimitExceeded = outcome.bodyLimitExceeded,
        retry = retry,
    )
) {
    is HandshakeRejectionDecision.Fallback -> HandshakeRejectionAction.Fallback(decision.reason)
    HandshakeRejectionDecision.Retry -> HandshakeRejectionAction.Retry
    HandshakeRejectionDecision.FailModeration -> HandshakeRejectionAction.Fail(
        OpenAiModerationBlockedException(
            reason = outcome.diagnostic.reason,
            httpStatus = outcome.status,
            requestId = outcome.requestId,
            diagnostic = outcome.diagnostic,
            cause = outcome.cause?.let(text::cause),
        ),
    )
    HandshakeRejectionDecision.Fail -> HandshakeRejectionAction.Fail(outcome.toHttpStreamException(text))
}

private fun postSendFailure(
    reason: String,
    termination: OpenAiFailureTermination,
    handshakeMetadata: WebSocketHandshakeMetadata?,
    responseId: String?,
    text: OpenAiDiagnosticText,
    detail: String? = null,
    cause: Throwable? = null,
): IOException {
    val safeCause = cause?.let(text::cause)
    val message = detail?.let(text::clean) ?: cause?.let(text::rawCauseSummary)
    val diagnostic = OpenAiFailureDiagnostic(
        termination = termination,
        httpStatus = 101,
        requestId = handshakeMetadata?.rawRequestId,
        responseId = responseId?.takeIf(String::isNotEmpty),
        errorMessage = listOfNotNull(reason, message).joinToString(": "),
        oaiRequestId = handshakeMetadata?.oaiRequestId,
        cfRay = handshakeMetadata?.cfRay,
    ).cleanWith(text)
    return if (termination == OpenAiFailureTermination.StreamError) {
        OpenAiWebSocketUnknownOutcomeException(reason, diagnostic, safeCause)
    } else {
        OpenAiRetryableStreamException(diagnostic, safeCause)
    }
}

private fun sha256Hex(value: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(value.encodeToByteArray())
    return buildString(digest.size * 2) {
        for (byte in digest) {
            val unsigned = byte.toInt() and 0xFF
            append(HexDigits[unsigned ushr 4])
            append(HexDigits[unsigned and 0x0F])
        }
    }
}

private const val HexDigits: String = "0123456789abcdef"
