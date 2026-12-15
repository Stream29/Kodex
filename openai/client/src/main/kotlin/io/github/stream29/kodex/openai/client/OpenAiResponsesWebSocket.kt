package io.github.stream29.kodex.openai.client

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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.IOException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.Buffer
import okio.ByteString
import java.security.MessageDigest
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random
import kotlin.time.ComparableTimeMark

internal const val HeaderOpenAiBeta: String = "OpenAI-Beta"
internal const val ResponsesWebSocketsV2BetaValue: String = "responses_websockets=2026-02-06"
internal const val HeaderCodexWebSocketMaxMessageBytes: String = "x-codex-websocket-max-message-bytes"
internal const val OkHttpWebSocketMaxMessageBytes: Long = 16L * 1024L * 1024L
internal const val DefaultWebSocketHandshakeTimeoutMillis: Long = 15_000L
internal const val DefaultWebSocketGracefulCloseTimeoutMillis: Long = 500L

/**
 * Non-retryable WebSocket v2 failure raised after a `response.create` message
 * was already accepted for transmission (disconnect, missing terminal event,
 * idle timeout, malformed JSON, or unexpected binary frame).
 *
 * Because the remote execution outcome is unknown, neither the transport layer
 * nor outer retry loops may automatically resend the request.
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

private data class WebSocketConnectionKey(
    val wsUrl: String,
    val accountId: String?,
    val tokenDigestHex: String,
)

private sealed interface WsInboundFrame {
    data class Text(val text: String, val receivedAt: ComparableTimeMark) : WsInboundFrame
    data class Binary(val byteCount: Int, val receivedAt: ComparableTimeMark) : WsInboundFrame
    data class Closed(val code: Int, val reason: String) : WsInboundFrame
    data class Failed(val cause: Throwable) : WsInboundFrame
}

private sealed interface HandshakeOutcome {
    data class Opened(
        val connection: ManagedWebSocketConnection,
        val maxMessageBytesHeader: WebSocketMaxMessageBytesHeader,
    ) : HandshakeOutcome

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

    data class TransportFailed(val cause: Throwable) : HandshakeOutcome
}

private sealed interface HandshakeRejectionAction {
    data class Fallback(val reason: String) : HandshakeRejectionAction
    data object RateLimited429 : HandshakeRejectionAction
    data class Fail(val exception: Throwable) : HandshakeRejectionAction
}

private class ManagedWebSocketConnection(
    val generation: Long,
    val key: WebSocketConnectionKey,
    val webSocket: WebSocket,
    val negotiatedCompression: String,
    val effectiveMaxMessageBytes: Long,
    val handshakeTurnState: String?,
    val handshakeRequestId: String?,
    val handshakeOaiRequestId: String?,
    val handshakeRawRequestId: String?,
    val handshakeCfRay: String?,
    private val onDead: (ManagedWebSocketConnection) -> Unit,
) {
    private val lock = Any()

    @Volatile
    private var dead: Boolean = false
    private var closedByPeer: Boolean = false
    private var currentChannel: Channel<WsInboundFrame>? = null
    private var scheduledCancel: ScheduledFuture<*>? = null

    val isAlive: Boolean
        get() = !dead

    fun attachRequestChannel(): Channel<WsInboundFrame>? = synchronized(lock) {
        if (dead || currentChannel != null) return null
        val channel = Channel<WsInboundFrame>(Channel.UNLIMITED)
        currentChannel = channel
        channel
    }

    /** Detaches [channel] and returns `true` if any unexpected trailing frame was already queued after termination. */
    fun detachRequestChannel(channel: Channel<WsInboundFrame>, onTrailingText: ((String) -> Unit)? = null): Boolean {
        synchronized(lock) {
            if (currentChannel === channel) {
                currentChannel = null
            }
        }
        channel.close()
        var hadUnexpectedTrailing = false
        while (true) {
            val frame = channel.tryReceive().getOrNull() ?: break
            hadUnexpectedTrailing = true
            if (frame is WsInboundFrame.Text) onTrailingText?.invoke(frame.text)
        }
        return hadUnexpectedTrailing
    }

    fun onTextMessage(text: String, receivedAt: ComparableTimeMark) {
        val channel = synchronized(lock) {
            if (dead) return
            currentChannel
        }
        if (channel == null) {
            // Unsolicited or late frame outside an active request: invalidate socket.
            abortAndCancel()
            return
        }
        channel.trySend(WsInboundFrame.Text(text, receivedAt))
    }

    fun onBinaryMessage(byteCount: Int, receivedAt: ComparableTimeMark) {
        val channel = synchronized(lock) {
            if (dead) return
            currentChannel
        }
        if (channel == null) {
            abortAndCancel()
            return
        }
        channel.trySend(WsInboundFrame.Binary(byteCount, receivedAt))
    }

    fun onServerClosing(code: Int, reason: String) {
        val channel = markDeadAndTakeChannel(peerClosed = false)
        onDead(this)
        channel?.trySend(WsInboundFrame.Closed(code, reason))
        channel?.close()
        val replyCode = if (code in 1000..4999 && code != 1004 && code != 1005 && code != 1006 && code != 1015) {
            code
        } else {
            1000
        }
        runCatching { webSocket.close(replyCode, null) }
    }

    fun onServerClosed(code: Int, reason: String) {
        val channel = markDeadAndTakeChannel(peerClosed = true)
        onDead(this)
        channel?.trySend(WsInboundFrame.Closed(code, reason))
        channel?.close()
    }

    fun onTransportFailure(cause: Throwable) {
        val channel = markDeadAndTakeChannel(peerClosed = true)
        onDead(this)
        channel?.trySend(WsInboundFrame.Failed(cause))
        channel?.close()
    }

    fun abortAndCancel() {
        val channel = markDeadAndTakeChannel(peerClosed = true)
        onDead(this)
        channel?.close()
        runCatching { webSocket.cancel() }
    }

    fun closeGracefully(scheduler: ScheduledExecutorService) {
        val (channel, shouldGracefulClose) = synchronized(lock) {
            val wasDead = dead
            dead = true
            val existing = currentChannel
            currentChannel = null
            existing to (!wasDead && existing == null)
        }
        onDead(this)
        channel?.close()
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
            if (closedByPeer) {
                future?.cancel(false)
            } else {
                scheduledCancel = future
            }
        }
    }

    private fun markDeadAndTakeChannel(peerClosed: Boolean): Channel<WsInboundFrame>? {
        var cancelFuture: ScheduledFuture<*>? = null
        val channel = synchronized(lock) {
            dead = true
            if (peerClosed) {
                closedByPeer = true
                cancelFuture = scheduledCancel
                scheduledCancel = null
            }
            val existing = currentChannel
            currentChannel = null
            existing
        }
        cancelFuture?.cancel(false)
        return channel
    }
}

internal class OpenAiResponsesTurnSessionImpl(
    private val client: OpenAiClient,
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
    private var pendingHandshakeSocket: WebSocket? = null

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
            activeConnection = null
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
            activeConnection = null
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
        serviceTier: ServiceTier,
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
        target: ProviderTarget?,
        protocol: OpenAiResponsesProtocol,
        selectWireRequest: ((OpenAiResponsesWebSocketContext) -> OpenAiResponsesWireSelection)?,
        onDispatch: suspend (OpenAiResponsesDispatch) -> Unit,
    ): Flow<ResponsesStreamEvent> {
        val effectiveProtocol = target?.protocol?.takeUnless { it == OpenAiResponsesProtocol.Unknown } ?: protocol
        require(effectiveProtocol != OpenAiResponsesProtocol.DeepSeekResponses ||
            target?.protocol == OpenAiResponsesProtocol.DeepSeekResponses) { "DeepSeek requires an explicit target." }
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
        target: ProviderTarget?,
        protocol: OpenAiResponsesProtocol,
        selectWireRequest: ((OpenAiResponsesWebSocketContext) -> OpenAiResponsesWireSelection)?,
        onDispatch: suspend (OpenAiResponsesDispatch) -> Unit,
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
        var diagnosticText = OpenAiDiagnosticText(target?.bearerToken)
        try {
            val rawBaseUrl = target?.baseUrl ?: client.clientConfig.baseUrl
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
                        ),
                    )
                    return@flow
                }
                is WebSocketPolicyDecision.Enabled -> policy
            }
            val auth = client.resolveAuth(target)
            diagnosticText = OpenAiDiagnosticText(auth.bearerToken)
            val connectionKey = WebSocketConnectionKey(
                wsUrl = enabledPolicy.wsUrl,
                accountId = auth.chatGptAccountId,
                tokenDigestHex = sha256Hex(auth.bearerToken),
            )

            val wsResult = executeWebSocketOrDetermineFallback(
                wsUrl = enabledPolicy.wsUrl,
                connectionKey = connectionKey,
                auth = auth,
                diagnosticText = diagnosticText,
                fullRequest = fullRequest,
                turnState = turnState,
                onResponseHeaders = onResponseHeaders,
                selectWireRequest = selectWireRequest,
                onDispatch = onDispatch,
                telemetry = telemetry,
            )
            when (wsResult) {
                is WsAttemptOutcome.Stream -> emitAll(wsResult.flow)
                is WsAttemptOutcome.RateLimitedExhausted -> Unit
                is WsAttemptOutcome.FallbackToSse -> {
                    wsDisabledForTurn = true
                    emitAll(
                        executeHttpSseFallback(
                            fullRequest = fullRequest.copy(previousResponseId = null),
                            turnState = turnState,
                            onResponseHeaders = onResponseHeaders,
                            target = target,
                            telemetry = telemetry,
                            onDispatch = onDispatch,
                        ),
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
        data object RateLimitedExhausted : WsAttemptOutcome
        data object FallbackToSse : WsAttemptOutcome
    }

    private suspend fun executeHttpSseFallback(
        fullRequest: ResponsesApiRequest,
        turnState: String?,
        onResponseHeaders: suspend (OpenAiResponseHeaders) -> Unit,
        target: ProviderTarget?,
        telemetry: ObservedOpenAiCall?,
        onDispatch: suspend (OpenAiResponsesDispatch) -> Unit,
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
        )
    }

    private suspend fun executeWebSocketOrDetermineFallback(
        wsUrl: String,
        connectionKey: WebSocketConnectionKey,
        auth: OpenAiResolvedAuth,
        diagnosticText: OpenAiDiagnosticText,
        fullRequest: ResponsesApiRequest,
        turnState: String?,
        onResponseHeaders: suspend (OpenAiResponseHeaders) -> Unit,
        selectWireRequest: ((OpenAiResponsesWebSocketContext) -> OpenAiResponsesWireSelection)?,
        onDispatch: suspend (OpenAiResponsesDispatch) -> Unit,
        telemetry: ObservedOpenAiCall?,
    ): WsAttemptOutcome {
        val existingConnection = takeReusableConnection(connectionKey)
        val connectionReused = existingConnection != null
        val connection: ManagedWebSocketConnection = if (existingConnection != null) {
            telemetry?.beginAttempt(transport = OpenAiTransportWireName.WebSocketV2)
            telemetry?.connection(existingConnection.generation, reused = true)
            telemetry?.webSocketHandshake(
                status = 101,
                requestId = existingConnection.handshakeRawRequestId,
                oaiRequestId = existingConnection.handshakeOaiRequestId,
                cfRay = existingConnection.handshakeCfRay,
                compression = existingConnection.negotiatedCompression,
                text = diagnosticText,
            )
            existingConnection
        } else {
            when (
                val connectOutcome = establishWebSocketConnection(
                    wsUrl = wsUrl,
                    connectionKey = connectionKey,
                    auth = auth,
                    diagnosticText = diagnosticText,
                    fullRequest = fullRequest,
                    turnState = turnState,
                    onResponseHeaders = onResponseHeaders,
                    telemetry = telemetry,
                )
            ) {
                is ConnectResult.Connected -> connectOutcome.connection
                is ConnectResult.FallbackToSse -> return WsAttemptOutcome.FallbackToSse
                is ConnectResult.RateLimitedExhausted -> return WsAttemptOutcome.RateLimitedExhausted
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

        val (requestMode, wireRequest, usedPreviousResponseId) = when (selection) {
            OpenAiResponsesWireSelection.Full -> Triple(
                OpenAiResponsesRequestMode.Full,
                fullRequest.copy(previousResponseId = null),
                false,
            )

            is OpenAiResponsesWireSelection.Incremental -> Triple(
                OpenAiResponsesRequestMode.Incremental,
                fullRequest.copy(
                    previousResponseId = selection.previousResponseId,
                    input = selection.deltaInput,
                ),
                true,
            )
        }

        val wireText = OpenAiJsonCodec.encodeToString(
            ResponsesWsRequest.serializer(),
            ResponsesWsRequest.ResponseCreate(wireRequest),
        )
        val wireRawBytes = wireText.encodeToByteArray().size.toLong()
        val fullRawBytes = if (requestMode == OpenAiResponsesRequestMode.Full) {
            wireRawBytes
        } else {
            OpenAiJsonCodec.encodeToString(
                ResponsesWsRequest.serializer(),
                ResponsesWsRequest.ResponseCreate(fullRequest.copy(previousResponseId = null)),
            ).encodeToByteArray().size.toLong()
        }

        val queuedBytes = runCatching { connection.webSocket.queueSize() }.getOrDefault(0L)
        if (wireRawBytes > connection.effectiveMaxMessageBytes ||
            queuedBytes + wireRawBytes > client.webSocketEngineMaxMessageBytes
        ) {
            discardConnection(connection, abort = false)
            telemetry?.webSocketFallback(
                reason = OpenAiWebSocketFallbackReason.MessageTooLarge,
                requestMode = requestMode.wireName,
                fullRawBytes = fullRawBytes,
            )
            telemetry?.endAttempt(
                IllegalStateException("WebSocket message exceeded maximum allowed UTF-8 size ($wireRawBytes > ${connection.effectiveMaxMessageBytes})."),
                diagnosticText,
            )
            return WsAttemptOutcome.FallbackToSse
        }

        if (closed || client.isClosed()) {
            discardConnection(connection, abort = true)
            throw IllegalStateException("OpenAiResponsesTurnSession is closed.")
        }

        val requestChannel = connection.attachRequestChannel()
        if (requestChannel == null) {
            discardConnection(connection, abort = true)
            telemetry?.webSocketFallback(
                reason = OpenAiWebSocketFallbackReason.SendRejected,
                requestMode = requestMode.wireName,
                fullRawBytes = fullRawBytes,
            )
            telemetry?.endAttempt(
                IOException("WebSocket connection was no longer open before sending response.create."),
                diagnosticText,
            )
            return WsAttemptOutcome.FallbackToSse
        }

        val observation = ResponseAttemptObservation()
        observation.requestSentAt = client.clock.markNow().also { telemetry?.submitting(it) }
        val accepted = runCatching { connection.webSocket.send(wireText) }.getOrDefault(false)
        if (!accepted) {
            connection.detachRequestChannel(requestChannel)
            discardConnection(connection, abort = true)
            telemetry?.webSocketFallback(
                reason = OpenAiWebSocketFallbackReason.SendRejected,
                requestMode = requestMode.wireName,
                fullRawBytes = fullRawBytes,
            )
            telemetry?.endAttempt(
                IOException("WebSocket rejected outbound response.create before transmission."),
                diagnosticText,
            )
            return WsAttemptOutcome.FallbackToSse
        }

        telemetry?.enqueued()
        telemetry?.webSocketRequestSent(
            requestMode = requestMode.wireName,
            fullRawBytes = fullRawBytes,
            sentRawBytes = wireRawBytes,
        )

        val stream = buildPostSendWebSocketFlow(
            connection = connection,
            requestChannel = requestChannel,
            observation = observation,
            diagnosticText = diagnosticText,
            requestMode = requestMode,
            fullRequest = fullRequest,
            usedPreviousResponseId = usedPreviousResponseId,
            onResponseHeaders = onResponseHeaders,
            onDispatch = onDispatch,
            telemetry = telemetry,
        )
        return WsAttemptOutcome.Stream(stream)
    }

    private sealed interface ConnectResult {
        data class Connected(val connection: ManagedWebSocketConnection) : ConnectResult
        data object FallbackToSse : ConnectResult
        data object RateLimitedExhausted : ConnectResult
    }

    private suspend fun establishWebSocketConnection(
        wsUrl: String,
        connectionKey: WebSocketConnectionKey,
        auth: OpenAiResolvedAuth,
        diagnosticText: OpenAiDiagnosticText,
        fullRequest: ResponsesApiRequest,
        turnState: String?,
        onResponseHeaders: suspend (OpenAiResponseHeaders) -> Unit,
        telemetry: ObservedOpenAiCall?,
    ): ConnectResult {
        val retry = client.clientConfig.retry
        val maxAttempts = if (retry.retryRateLimited) retry.maxRetries + 1 else 1
        var attemptIndex = 0
        while (true) {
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
            val handshakeTimeoutMillis = minOf(DefaultWebSocketHandshakeTimeoutMillis, client.clientConfig.requestTimeoutMillis)
            telemetry?.connection(generation, reused = false)
            val outcome = performSingleHandshake(
                request = request,
                generation = generation,
                connectionKey = connectionKey,
                diagnosticText = diagnosticText,
                timeoutMillis = handshakeTimeoutMillis,
            )
            telemetry?.handshakeFinished()

            when (outcome) {
                is HandshakeOutcome.Opened -> {
                    val conn = outcome.connection
                    telemetry?.webSocketHandshake(
                        status = 101,
                        requestId = conn.handshakeRawRequestId,
                        oaiRequestId = conn.handshakeOaiRequestId,
                        cfRay = conn.handshakeCfRay,
                        compression = conn.negotiatedCompression,
                        text = diagnosticText,
                    )
                    if (outcome.maxMessageBytesHeader is WebSocketMaxMessageBytesHeader.Invalid) {
                        conn.closeGracefully(client.webSocketCloseScheduler())
                        telemetry?.webSocketFallback(reason = OpenAiWebSocketFallbackReason.InvalidMaxMessageBytes)
                        telemetry?.endAttempt(
                            IllegalStateException("Invalid $HeaderCodexWebSocketMaxMessageBytes handshake header."),
                            diagnosticText,
                        )
                        return ConnectResult.FallbackToSse
                    }
                    val installed = synchronized(stateLock) {
                        if (closed || !conn.isAlive) {
                            false
                        } else {
                            activeConnection = conn
                            true
                        }
                    }
                    if (!installed) {
                        conn.abortAndCancel()
                        throw IllegalStateException("OpenAiResponsesTurnSession was closed during WebSocket handshake.")
                    }
                    return ConnectResult.Connected(conn)
                }

                is HandshakeOutcome.TransportFailed -> {
                    telemetry?.webSocketFallback(reason = outcome.fallbackReason())
                    telemetry?.endAttempt(outcome.cause, diagnosticText)
                    return ConnectResult.FallbackToSse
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
                    when (val action = classifyHandshakeRejection(outcome, diagnosticText)) {
                        is HandshakeRejectionAction.Fallback -> {
                            telemetry?.webSocketFallback(reason = action.reason)
                            telemetry?.endAttempt(outcome.toHttpStreamException(diagnosticText), diagnosticText)
                            return ConnectResult.FallbackToSse
                        }

                        is HandshakeRejectionAction.Fail -> {
                            telemetry?.endAttempt(action.exception, diagnosticText)
                            throw action.exception
                        }

                        HandshakeRejectionAction.RateLimited429 -> {
                            val httpFailure = outcome.toHttpStreamException(diagnosticText)
                            telemetry?.endAttempt(httpFailure, diagnosticText)
                            if (!retry.retryRateLimited) {
                                throw httpFailure
                            }
                            if (attemptIndex + 1 >= maxAttempts) {
                                onResponseHeaders(
                                    OpenAiResponseHeaders(
                                        turnState = null,
                                        requestId = null,
                                        failure = outcome.diagnostic,
                                        retryAfter = outcome.retryAfter,
                                    ),
                                )
                                return ConnectResult.RateLimitedExhausted
                            }
                            val backoffMillis = computeWebSocket429BackoffMillis(attemptIndex, retry)
                            attemptIndex += 1
                            delay(backoffMillis)
                        }
                    }
                }
            }
        }
    }

    private suspend fun performSingleHandshake(
        request: Request,
        generation: Long,
        connectionKey: WebSocketConnectionKey,
        diagnosticText: OpenAiDiagnosticText,
        timeoutMillis: Long,
    ): HandshakeOutcome {
        val deferred = CompletableDeferred<HandshakeOutcome>()
        var managedConnection: ManagedWebSocketConnection? = null
        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val negotiated = parseNegotiatedWebSocketCompression(response.headers("Sec-WebSocket-Extensions"))
                val maxHeader = parseWebSocketMaxMessageBytesHeader(response.headers(HeaderCodexWebSocketMaxMessageBytes))
                val effectiveMaxBytes = when (maxHeader) {
                    is WebSocketMaxMessageBytesHeader.Valid -> minOf(maxHeader.bytes, client.webSocketEngineMaxMessageBytes)
                    WebSocketMaxMessageBytesHeader.Absent -> client.webSocketEngineMaxMessageBytes
                    WebSocketMaxMessageBytesHeader.Invalid -> client.webSocketEngineMaxMessageBytes
                }
                val rawRequestId = response.header("x-request-id")?.takeIf(String::isNotEmpty)?.let(diagnosticText::clean)
                val oaiRequestId = response.header("x-oai-request-id")?.takeIf(String::isNotEmpty)?.let(diagnosticText::clean)
                val cfRay = response.header("cf-ray")?.takeIf(String::isNotEmpty)?.let(diagnosticText::clean)
                val conn = ManagedWebSocketConnection(
                    generation = generation,
                    key = connectionKey,
                    webSocket = webSocket,
                    negotiatedCompression = negotiated,
                    effectiveMaxMessageBytes = effectiveMaxBytes,
                    handshakeTurnState = response.header(HeaderCodexTurnState),
                    handshakeRequestId = oaiRequestId ?: rawRequestId,
                    handshakeOaiRequestId = oaiRequestId,
                    handshakeRawRequestId = rawRequestId,
                    handshakeCfRay = cfRay,
                    onDead = ::detachDeadConnection,
                )
                managedConnection = conn
                if (!deferred.complete(HandshakeOutcome.Opened(conn, maxHeader))) {
                    conn.abortAndCancel()
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                managedConnection?.onTextMessage(text, client.clock.markNow())
                    ?: runCatching { webSocket.cancel() }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                managedConnection?.onBinaryMessage(bytes.size, client.clock.markNow())
                    ?: runCatching { webSocket.cancel() }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                managedConnection?.onServerClosing(code, reason)
                    ?: runCatching { webSocket.cancel() }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                managedConnection?.onServerClosed(code, reason)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val existing = managedConnection
                if (existing != null) {
                    runCatching { response?.close() }
                    existing.onTransportFailure(t)
                    return
                }
                val outcome = if (response != null) {
                    buildHttpRejectedHandshakeOutcome(response, t, diagnosticText)
                } else {
                    HandshakeOutcome.TransportFailed(t)
                }
                if (!deferred.complete(outcome)) {
                    runCatching { webSocket.cancel() }
                }
            }
        }

        val ws = client.webSocketClient.newWebSocket(request, listener)
        val registered = synchronized(stateLock) {
            if (closed) {
                false
            } else {
                pendingHandshakeSocket = ws
                true
            }
        }
        if (!registered) {
            runCatching { ws.cancel() }
            throw IllegalStateException("OpenAiResponsesTurnSession is closed.")
        }

        return try {
            val result = withTimeoutOrNull(timeoutMillis) {
                deferred.await()
            }
            if (result == null) {
                runCatching { ws.cancel() }
                HandshakeOutcome.TransportFailed(WebSocketHandshakeTimeoutException(timeoutMillis))
            } else {
                result
            }
        } catch (cancelled: CancellationException) {
            runCatching { ws.cancel() }
            managedConnection?.abortAndCancel()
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
        requestChannel: Channel<WsInboundFrame>,
        observation: ResponseAttemptObservation,
        diagnosticText: OpenAiDiagnosticText,
        requestMode: OpenAiResponsesRequestMode,
        fullRequest: ResponsesApiRequest,
        usedPreviousResponseId: Boolean,
        onResponseHeaders: suspend (OpenAiResponseHeaders) -> Unit,
        onDispatch: suspend (OpenAiResponsesDispatch) -> Unit,
        telemetry: ObservedOpenAiCall?,
    ): Flow<ObservedResponseEvent> = flow {
        var observedResponseId: String? = null
        var terminalDelivered = false
        var attemptFailure: Throwable? = null
        try {
            onDispatch(
                OpenAiResponsesDispatch(
                    transport = OpenAiResponsesTransport.WebSocketV2,
                    requestMode = requestMode,
                    connectionGeneration = connection.generation,
                    fullRequest = fullRequest,
                    usedPreviousResponseId = usedPreviousResponseId,
                ),
            )
            onResponseHeaders(
                OpenAiResponseHeaders(
                    turnState = connection.handshakeTurnState,
                    requestId = connection.handshakeRequestId,
                    httpStatus = 101,
                ),
            )

            val decodedStream: Flow<ObservedResponseEvent> = flow {
                for (frame in requestChannel) {
                    when (frame) {
                        is WsInboundFrame.Text -> {
                            telemetry?.inbound(frame.receivedAt)
                            val decoded = try {
                                decodeObservedWebSocketEvent(frame.text)
                            } catch (failure: SerializationException) {
                                throw unknownOutcomeException(
                                    reason = "malformed_json",
                                    connection = connection,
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
                                requestId = connection.handshakeRequestId,
                                responseId = observedResponseId?.takeIf(String::isNotEmpty),
                                text = diagnosticText,
                            )?.let { throw it }

                            if (event is ResponsesStreamEvent.Error) {
                                event.headers?.extractRetryAfterHeader()?.let { retryAfter ->
                                    onResponseHeaders(
                                        OpenAiResponseHeaders(
                                            turnState = connection.handshakeTurnState,
                                            requestId = connection.handshakeRequestId,
                                            httpStatus = 101,
                                            retryAfter = retryAfter,
                                        ),
                                    )
                                }
                            }

                            val observedEvent = observation.observe(decoded, frame.receivedAt)
                            emit(observedEvent)
                            if (event.isResponseTerminal()) {
                                break
                            }
                        }

                        is WsInboundFrame.Binary -> {
                            telemetry?.inbound(frame.receivedAt)
                            throw unknownOutcomeException(
                                reason = "unexpected_binary_frame",
                                connection = connection,
                                responseId = observedResponseId,
                                text = diagnosticText,
                                detail = "Received unexpected binary WebSocket frame (${frame.byteCount} bytes).",
                            )
                        }

                        is WsInboundFrame.Closed -> {
                            throw unknownOutcomeException(
                                reason = "closed_before_terminal",
                                connection = connection,
                                responseId = observedResponseId,
                                text = diagnosticText,
                                detail = "WebSocket closed before terminal response event (code=${frame.code}).",
                            )
                        }

                        is WsInboundFrame.Failed -> {
                            throw unknownOutcomeException(
                                reason = "transport_failure_after_send",
                                connection = connection,
                                responseId = observedResponseId,
                                text = diagnosticText,
                                cause = frame.cause,
                            )
                        }
                    }
                }
            }

            decodedStream
                .withSseIdleTimeout(client.clientConfig.sseIdleTimeoutMillis, telemetry)
                .collect { observedEvent ->
                    emit(observedEvent)
                    if (observedEvent.event.isResponseTerminal()) {
                        terminalDelivered = true
                    }
                }

            if (!terminalDelivered) {
                throw unknownOutcomeException(
                    reason = "closed_before_terminal",
                    connection = connection,
                    responseId = observedResponseId,
                    text = diagnosticText,
                    detail = "WebSocket stream ended without a terminal response event.",
                )
            }
        } catch (cancelled: CancellationException) {
            attemptFailure = cancelled
            throw cancelled
        } catch (idle: OpenAiSseIdleTimeoutException) {
            val wrapped = unknownOutcomeException(
                reason = "idle_timeout",
                connection = connection,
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
            val hadUnexpectedTrailing = connection.detachRequestChannel(requestChannel) { text ->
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
            activeConnection = null
            current
        }
        stale.closeGracefully(client.webSocketCloseScheduler())
        return null
    }

    private fun detachDeadConnection(connection: ManagedWebSocketConnection) {
        synchronized(stateLock) {
            if (activeConnection === connection) {
                activeConnection = null
            }
        }
    }

    private fun discardConnection(connection: ManagedWebSocketConnection, abort: Boolean) {
        synchronized(stateLock) {
            if (activeConnection === connection) {
                activeConnection = null
            }
        }
        if (abort) {
            connection.abortAndCancel()
        } else {
            connection.closeGracefully(client.webSocketCloseScheduler())
        }
    }
}

private class WebSocketHandshakeTimeoutException(timeoutMillis: Long) :
    IOException("OpenAI Responses WebSocket handshake timed out after $timeoutMillis ms.")

private fun HandshakeOutcome.TransportFailed.fallbackReason(): String =
    if (cause is WebSocketHandshakeTimeoutException) {
        OpenAiWebSocketFallbackReason.HandshakeTimeout
    } else {
        OpenAiWebSocketFallbackReason.HandshakeTransportError
    }

private fun JsonObject.extractRetryAfterHeader(): OpenAiRetryAfter? {
    for ((name, value) in entries) {
        if (name.equals("retry-after", ignoreCase = true)) {
            val raw = (value as? JsonPrimitive)?.contentOrNull ?: continue
            parseRetryAfterHeader(raw)?.let { return it }
        }
    }
    return null
}

private fun buildWebSocketHandshakeRequest(
    wsUrl: String,
    auth: OpenAiResolvedAuth,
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
    fullRequest.clientMetadata?.installationId?.let { builder.header(HeaderCodexInstallationId, it) }
    fullRequest.clientMetadata?.turnMetadata?.let { builder.header(HeaderCodexTurnMetadata, it) }
    fullRequest.clientMetadata?.windowId?.let { builder.header(HeaderCodexWindowId, it) }
    turnState?.let { builder.header(HeaderCodexTurnState, it) }
    if (fullRequest.serviceTier == ServiceTier.Ultrafast) {
        builder.header(
            HeaderCodexRoutingHint,
            "model=${fullRequest.model.value};tier=${fullRequest.serviceTier.requestValue}",
        )
    }
    // Deliberately omit Sec-WebSocket-Extensions and Content-Encoding so OkHttp negotiates
    // RFC 7692 permessage-deflate natively without HTTP entity compression.
    return builder.build()
}

private fun buildHttpRejectedHandshakeOutcome(
    response: Response,
    cause: Throwable,
    text: OpenAiDiagnosticText,
): HandshakeOutcome.HttpRejected {
    val status = response.code
    val rawRequestId = response.header("x-request-id")?.takeIf(String::isNotEmpty)?.let(text::clean)
    val oaiRequestId = response.header("x-oai-request-id")?.takeIf(String::isNotEmpty)?.let(text::clean)
    val requestId = oaiRequestId ?: rawRequestId
    val cfRay = response.header("cf-ray")?.takeIf(String::isNotEmpty)?.let(text::clean)
    val retryAfter = parseRetryAfterHeader(response.header(HttpHeaders.RetryAfter))
    val (bytes, tooLarge) = readBoundedOkHttpErrorBody(response)
    val bodyText = bytes.decodeToString()
    val tooDeep = !tooLarge && !bodyText.hasSafeJsonDepth()
    val limited = tooLarge || tooDeep
    val baseDiagnostic = when {
        tooLarge -> httpBodyIssue("HTTP error body exceeded $MaxOpenAiErrorBodyBytes bytes", bodyText, text, truncated = true)
        tooDeep -> httpBodyIssue("HTTP error body exceeded JSON depth $MaxOpenAiErrorJsonDepth", bodyText, text)
        else -> bodyText.httpFailureDiagnostic(text)
    }
    val diagnostic = baseDiagnostic.copy(
        httpStatus = status,
        requestId = requestId,
        oaiRequestId = oaiRequestId,
        cfRay = cfRay,
    )
    return HandshakeOutcome.HttpRejected(
        status = status,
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

private fun readBoundedOkHttpErrorBody(response: Response): Pair<ByteArray, Boolean> =
    try {
        val source = response.body.source()
        val out = Buffer()
        val limit = MaxOpenAiErrorBodyBytes + 1L
        var total = 0L
        while (total < limit) {
            val read = source.read(out, minOf(8192L, limit - total))
            if (read < 0L) break
            total += read
        }
        val bytes = out.readByteArray()
        bytes to (bytes.size > MaxOpenAiErrorBodyBytes)
    } catch (_: Exception) {
        ByteArray(0) to false
    } finally {
        runCatching { response.close() }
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

private fun classifyHandshakeRejection(
    outcome: HandshakeOutcome.HttpRejected,
    text: OpenAiDiagnosticText,
): HandshakeRejectionAction {
    val reason = outcome.diagnostic.reason
    // Priority 1: Explicit policy or moderation rejections never degrade to SSE.
    if (reason?.isPolicyBlock() == true) {
        return HandshakeRejectionAction.Fail(
            OpenAiModerationBlockedException(
                reason = reason,
                httpStatus = outcome.status,
                requestId = outcome.requestId,
                diagnostic = outcome.diagnostic,
                cause = outcome.cause?.let(text::cause),
            ),
        )
    }
    // Priority 2: Auth, quota/billing exhaustion, rate limits, and explicit non-upgrade business errors never degrade.
    if (reason?.isBillingOrQuotaExhausted() == true ||
        outcome.status == 401 ||
        outcome.status == 403 ||
        reason in NonDegradingProtocolReasons
    ) {
        return HandshakeRejectionAction.Fail(outcome.toHttpStreamException(text))
    }
    if (outcome.status == 429) {
        return if (reason?.isTerminalNonRetryable() == true || outcome.bodyLimitExceeded) {
            HandshakeRejectionAction.Fail(outcome.toHttpStreamException(text))
        } else {
            HandshakeRejectionAction.RateLimited429
        }
    }
    // Priority 3: Explicit upgrade rejection statuses and 5xx degrade this Turn to full HTTP SSE.
    val fallbackReason = when (outcome.status) {
        426 -> OpenAiWebSocketFallbackReason.Http426
        405 -> OpenAiWebSocketFallbackReason.Http405
        404 -> OpenAiWebSocketFallbackReason.Http404
        400 -> OpenAiWebSocketFallbackReason.Http400
        501 -> OpenAiWebSocketFallbackReason.Http501
        in 500..599 -> OpenAiWebSocketFallbackReason.Http5xx
        else -> null
    }
    if (fallbackReason != null) {
        return HandshakeRejectionAction.Fallback(fallbackReason)
    }
    // Priority 4: Unknown rejections (including 3xx redirects and other 4xx) preserve the original error.
    return HandshakeRejectionAction.Fail(outcome.toHttpStreamException(text))
}

private fun computeWebSocket429BackoffMillis(
    retryIndex: Int,
    retry: OpenAiClientRetryConfig,
): Long {
    var delayMillis = retry.baseDelayMillis
    repeat(retryIndex.coerceAtLeast(0)) {
        delayMillis = (delayMillis * 2L).coerceAtMost(retry.maxDelayMillis)
    }
    val jitter = if (retry.randomizationMillis > 0L) {
        Random.nextLong(from = 0L, until = retry.randomizationMillis + 1L)
    } else {
        0L
    }
    return (delayMillis + jitter).coerceAtMost(retry.maxDelayMillis)
}

private fun unknownOutcomeException(
    reason: String,
    connection: ManagedWebSocketConnection,
    responseId: String?,
    text: OpenAiDiagnosticText,
    detail: String? = null,
    cause: Throwable? = null,
): OpenAiWebSocketUnknownOutcomeException {
    val safeCause = cause?.let(text::cause)
    val message = detail?.let(text::clean) ?: cause?.let(text::summary)
    val diagnostic = OpenAiFailureDiagnostic(
        termination = OpenAiFailureTermination.StreamError,
        httpStatus = 101,
        requestId = connection.handshakeRequestId,
        responseId = responseId?.takeIf(String::isNotEmpty),
        errorMessage = message,
        oaiRequestId = connection.handshakeOaiRequestId,
        cfRay = connection.handshakeCfRay,
    ).cleanWith(text)
    return OpenAiWebSocketUnknownOutcomeException(
        reason = reason,
        diagnostic = diagnostic,
        cause = safeCause,
    )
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
