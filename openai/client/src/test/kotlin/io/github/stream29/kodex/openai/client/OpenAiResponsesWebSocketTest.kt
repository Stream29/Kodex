package io.github.stream29.kodex.openai.client

import com.github.luben.zstd.ZstdInputStream
import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.FunctionCallOutputPayload
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.OpenAiFailureReason
import io.github.stream29.kodex.openai.OpenAiFailureTermination
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponsesApiTool
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.ResponsesWsRequest
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.openai.TokenUsage
import io.github.stream29.kodex.openai.client.contract.OpenAiResponseHeaders
import io.github.stream29.kodex.openai.client.contract.OpenAiResponsesDispatch
import io.github.stream29.kodex.openai.OpenAiResponsesProtocol
import io.github.stream29.kodex.openai.client.contract.OpenAiResponsesRequestMode
import io.github.stream29.kodex.openai.client.contract.OpenAiResponsesTransport
import io.github.stream29.kodex.openai.client.contract.OpenAiResponsesWireSelection
import io.github.stream29.kodex.openai.client.contract.OpenAiRetryAfter
import io.github.stream29.kodex.openai.client.contract.withReadObservations
import io.github.stream29.kodex.openai.isObservedCodelessInvalidPreviousResponseId
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withTimeout
import kotlinx.schema.json.ObjectPropertyDefinition
import kotlinx.schema.json.StringPropertyDefinition
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.Inflater
import kotlin.test.assertEquals
import kotlinx.coroutines.withContext
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private const val SyntheticWsToken = "sk-proj-synthetic-ws-v2-token-987654"
private const val SyntheticWsAccountId = "acct_synthetic_ws_42"
private const val SyntheticWsPromptDecoy = "private-ws-prompt-decoy-773311"
private const val SyntheticWsTurnState = "ts-synthetic-secret-state-551199"
private const val WsAcceptGuid = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

private val noWsRetry = OpenAiClientRetryConfig(
    maxRetries = 0,
    baseDelayMillis = 1,
    maxDelayMillis = 1,
    randomizationMillis = 0,
)

private val fastWsRetry = OpenAiClientRetryConfig(
    maxRetries = 2,
    baseDelayMillis = 1,
    maxDelayMillis = 2,
    randomizationMillis = 0,
)

val openAiResponsesWebSocketTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("WS routing truth table enforces ChatGptOAuth exact match, L0 locks, master switch, and canonical WS URLs") {
        val loopback = OpenAiCompressionEndpoint.parseLoopbackHttp("http://127.0.0.1:18080/backend-api/codex")
        val loopbackWithResponses = OpenAiCompressionEndpoint.parseLoopbackHttp("http://127.0.0.1:18080/responses")
        val ipv6Loopback = OpenAiCompressionEndpoint.parseLoopbackHttp("http://[::1]:18080/v1")

        val defaultEnabled = assertIs<WebSocketPolicyDecision.Enabled>(
            selectResponsesWebSocketPolicy(
                configEnabled = true,
                overrides = emptyMap(),
                protocol = OpenAiResponsesProtocol.ChatGptOAuth,
                rawBaseUrl = "HTTPS://CHATGPT.COM:443/backend-api/codex/",
                store = false,
                turnDisabled = false,
            ),
        )
        assertEquals("wss://chatgpt.com/backend-api/codex/responses", defaultEnabled.wsUrl)

        assertEquals(
            "ws://127.0.0.1:18080/backend-api/codex/responses",
            buildResponsesWebSocketUrl(loopback),
        )
        assertEquals(
            "ws://127.0.0.1:18080/responses",
            buildResponsesWebSocketUrl(loopbackWithResponses),
        )
        assertEquals(
            "ws://[::1]:18080/v1/responses",
            buildResponsesWebSocketUrl(ipv6Loopback),
        )

        // Master switch disabled always wins, even over explicit loopback override.
        assertEquals(
            WebSocketPolicyDecision.Disabled,
            selectResponsesWebSocketPolicy(
                configEnabled = false,
                overrides = mapOf(loopback to true, DefaultCodexResponsesEndpoint to true),
                protocol = OpenAiResponsesProtocol.ChatGptOAuth,
                rawBaseUrl = "https://chatgpt.com/backend-api/codex",
                store = false,
                turnDisabled = false,
            ),
        )

        // Explicit endpoint false disables default Codex endpoint.
        assertEquals(
            WebSocketPolicyDecision.Disabled,
            selectResponsesWebSocketPolicy(
                configEnabled = true,
                overrides = mapOf(DefaultCodexResponsesEndpoint to false),
                protocol = OpenAiResponsesProtocol.ChatGptOAuth,
                rawBaseUrl = "https://chatgpt.com/backend-api/codex",
                store = false,
                turnDisabled = false,
            ),
        )

        // CodexApi and Unknown are locked to L0 even on DefaultCodexResponsesEndpoint or loopback override.
        for (protocol in OpenAiResponsesProtocol.entries - OpenAiResponsesProtocol.ChatGptOAuth) {
            assertEquals(
                WebSocketPolicyDecision.Disabled,
                selectResponsesWebSocketPolicy(
                    configEnabled = true,
                    overrides = mapOf(DefaultCodexResponsesEndpoint to true, loopback to true),
                    protocol = protocol,
                    rawBaseUrl = "https://chatgpt.com/backend-api/codex",
                    store = false,
                    turnDisabled = false,
                ),
            )
            assertEquals(
                WebSocketPolicyDecision.Disabled,
                selectResponsesWebSocketPolicy(
                    configEnabled = true,
                    overrides = mapOf(loopback to true),
                    protocol = protocol,
                    rawBaseUrl = "http://127.0.0.1:18080/backend-api/codex",
                    store = false,
                    turnDisabled = false,
                ),
            )
        }

        // store=true and turnDisabled=true stay on HTTP SSE.
        assertEquals(
            WebSocketPolicyDecision.Disabled,
            selectResponsesWebSocketPolicy(
                configEnabled = true,
                overrides = emptyMap(),
                protocol = OpenAiResponsesProtocol.ChatGptOAuth,
                rawBaseUrl = "https://chatgpt.com/backend-api/codex",
                store = true,
                turnDisabled = false,
            ),
        )
        assertEquals(
            WebSocketPolicyDecision.Disabled,
            selectResponsesWebSocketPolicy(
                configEnabled = true,
                overrides = emptyMap(),
                protocol = OpenAiResponsesProtocol.ChatGptOAuth,
                rawBaseUrl = "https://chatgpt.com/backend-api/codex",
                store = false,
                turnDisabled = true,
            ),
        )

        // Spoofed domains, non-default ports/paths, relay hosts, and non-canonical URLs stay disabled.
        val rejectedUrls = listOf(
            "https://evil-chatgpt.com/backend-api/codex",
            "https://sub.chatgpt.com/backend-api/codex",
            "https://chatgpt.com.evil.test/backend-api/codex",
            "https://chatgpt.com:8443/backend-api/codex",
            "https://chatgpt.com/v1",
            "https://chatgpt.com/backend-api/codex/extra",
            "https://chatgpt.com/Backend-Api/codex",
            "http://chatgpt.com/backend-api/codex",
            "https://api.openai.com/v1",
            "https://code4ai.top/v1",
            "https://user:pass@chatgpt.com/backend-api/codex",
            "https://chatgpt.com/backend-api/codex?q=1",
            "https://chatgpt.com/backend-api/codex#frag",
            "https://*.chatgpt.com/backend-api/codex",
            "http://127.0.0.1:18080/backend-api/codex",
        )
        for (url in rejectedUrls) {
            assertEquals(
                WebSocketPolicyDecision.Disabled,
                selectResponsesWebSocketPolicy(
                    configEnabled = true,
                    overrides = emptyMap(),
                    protocol = OpenAiResponsesProtocol.ChatGptOAuth,
                    rawBaseUrl = url,
                    store = false,
                    turnDisabled = false,
                ),
                "Expected WS disabled for $url",
            )
        }
    }

    test("real loopback WS verifies handshake headers, proxy path, turnState, multi-round reuse, delta bytes, and clean socket close") {
        val server = LoopbackResponsesServer(
            onWsRequest = { ctx, _ ->
                val idx = ctx.requestIndex
                val respId = "resp_turn_$idx"
                ctx.sendText("""{"type":"codex.rate_limits","rate_limits":{"primary":{"used_percent":10.0}}}""")
                ctx.sendText("""{"type":"codex.response.metadata","headers":{"x-models-etag":"etag_ws"}}""")
                ctx.sendText("""{"type":"response.created","response":{"id":"$respId"}}""")
                ctx.sendText("""{"type":"response.output_text.delta","item_id":"msg_$idx","output_index":0,"content_index":0,"delta":"ok-$idx"}""")
                ctx.sendText("""{"type":"responsesapi.websocket_timing","timing_metrics":{"engine_service_total_ms":12}}""")
                ctx.sendText(
                    """{"type":"response.completed","response":{"id":"$respId","usage":{"input_tokens":100,"output_tokens":12,"total_tokens":112}}}""",
                )
            },
            handshakeResponseHeaders = mapOf(
                "x-codex-turn-state" to SyntheticWsTurnState,
                "x-oai-request-id" to "oai_ws_req_1",
                "x-request-id" to "raw_ws_req_1",
                "cf-ray" to "ray-ws-1",
                "x-codex-websocket-max-message-bytes" to "134217728",
            ),
        )
        val proxy = LoopbackHttpProxy()
        try {
            val baseUrl = "${server.baseUrl}/backend-api/codex"
            val endpoint = OpenAiCompressionEndpoint.parseLoopbackHttp(baseUrl)
            val mutableOverrides = mutableMapOf(endpoint to true)
            val observer = WsRecordingTransportObserver()
            val toolSpec = ResponsesApiTool(
                name = "probe_echo",
                description = "Echo fixture tool",
                parameters = ObjectPropertyDefinition(
                    properties = mapOf("tag" to StringPropertyDefinition()),
                    required = listOf("tag"),
                ),
            )
            OpenAiClient(
                config = OpenAiClientConfig(
                    baseUrl = baseUrl,
                    retry = noWsRetry,
                    responsesWebSocketEndpointOverrides = mutableOverrides,
                ),
                transportObserver = observer,
                zstdSupport = ProcessOpenAiZstdSupport,
                configureOkHttp = {
                    proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", proxy.port)))
                },
            ).use { client ->
                // Mutating caller map after client creation must not disable WS.
                mutableOverrides[endpoint] = false

                // Direct client.createResponse without Turn session stays on HTTP SSE (0 handshakes).
                val directEvents = withTimeout(10.seconds) {
                    client.createResponse(
                        model = OpenAiModelId("gpt-6.2-sol"),
                        input = listOf(userMessage("direct-sse")),
                        target = ProviderTarget(baseUrl, SyntheticWsToken, SyntheticWsAccountId),
                    ).toList()
                }
                assertIs<ResponsesStreamEvent.Completed>(directEvents.last())
                assertEquals(0, server.wsHandshakes.size)
                assertEquals(1, server.httpPosts.size)
                assertEquals(1, proxy.proxiedRequests.get())

                val session = client.openResponsesTurnSession()
                val firstHeaders = mutableListOf<OpenAiResponseHeaders>()
                val dispatches = mutableListOf<OpenAiResponsesDispatch>()
                val firstPrompt = "FIRST-MARKER-$SyntheticWsPromptDecoy " + "context-segment ".repeat(90)
                val round1Input = listOf<ResponseItem>(userMessage(firstPrompt))

                // Round 1: initial full create over WS via proxy
                val trace1 = ResponsesRequestTrace("ws-test")
                val round1Observed = withContext(trace1) { withTimeout(10.seconds) {
                    session.createResponse(
                        model = OpenAiModelId("gpt-6.2-sol"),
                        input = round1Input,
                        instructions = "stay concise",
                        store = false,
                        tools = listOf(toolSpec),
                        serviceTier = ServiceTier.Ultrafast,
                        installationId = "inst-1",
                        sessionId = "sess-1",
                        threadId = "thread-1",
                        turnId = "turn-1",
                        windowId = "win-1",
                        turnState = null,
                        onResponseHeaders = { firstHeaders += it },
                        protocol = OpenAiResponsesProtocol.ChatGptOAuth,
                        selectWireRequest = { ctx ->
                            assertFalse(ctx.connectionReused)
                            assertEquals(1L, ctx.connectionGeneration)
                            OpenAiResponsesWireSelection.Full
                        },
                        onDispatch = { dispatches += it },
                        target = ProviderTarget(baseUrl, SyntheticWsToken, SyntheticWsAccountId),
                    ).withReadObservations().toList()
                } }
                val full = trace1.snapshot().single()
                assertEquals(false, full.connectionReused)
                assertEquals(1L, full.connectionGeneration)
                assertNotNull(full.handshakeNs)
                assertEquals("full", full.requestMode)
                assertTrue(assertNotNull(full.enqueueNs) >= assertNotNull(full.submitNs))
                assertTrue(assertNotNull(full.firstProgressNs) >= assertNotNull(full.firstInboundNs))
                assertTrue(full.durationNs >= assertNotNull(full.responseEndNs))
                assertFalse(full.toString().contains(SyntheticWsPromptDecoy))

                assertEquals(1, server.wsHandshakes.size)
                assertEquals(2, proxy.proxiedRequests.get())
                val hs1 = server.wsHandshakes.single()
                assertEquals("/backend-api/codex/responses", hs1.path)
                assertEquals("websocket", hs1.header("upgrade")?.lowercase(Locale.ROOT))
                assertEquals("13", hs1.header("sec-websocket-version"))
                assertNotNull(hs1.header("sec-websocket-key"))
                assertTrue(hs1.header("sec-websocket-extensions").orEmpty().contains("permessage-deflate", ignoreCase = true))
                assertNull(hs1.header("content-encoding"))
                assertEquals("Bearer $SyntheticWsToken", hs1.header("authorization"))
                assertEquals(SyntheticWsAccountId, hs1.header("chatgpt-account-id"))
                assertEquals(DefaultCodexOriginator, hs1.header("originator"))
                assertEquals("codex_cli_rs/$KodexCompatibleApiClientVersion (Kodex)", hs1.header("user-agent"))
                assertEquals(ResponsesWebSocketsV2BetaValue, hs1.header("openai-beta"))
                assertEquals("inst-1", hs1.header("x-codex-installation-id"))
                assertEquals("win-1", hs1.header("x-codex-window-id"))
                assertNotNull(hs1.header("x-codex-turn-metadata"))
                assertEquals("model=gpt-6.2-sol;tier=ultrafast", hs1.header("x-codex-routing-hint"))
                assertNull(hs1.header("x-codex-turn-state"))

                assertEquals(SyntheticWsTurnState, firstHeaders.single().turnState)
                assertEquals("oai_ws_req_1", firstHeaders.single().requestId)
                assertEquals(101, firstHeaders.single().httpStatus)
                assertTrue(session.isConnectionOpen)
                assertEquals(1L, session.currentConnectionGeneration)

                val completed1 = assertIs<ResponsesStreamEvent.Completed>(round1Observed.last().event)
                assertEquals("resp_turn_1", completed1.response.id)
                assertNotNull(round1Observed.last().completion?.ttftNanoseconds)
                assertEquals(12L, round1Observed.last().completion?.reportedOutputTokens)

                val wire1 = server.wsFrames[0]
                assertTrue(wire1.rsv1, "Large first WS frame should be compressed with RSV1=1")
                assertTrue(wire1.rawWireBytes.size < wire1.decodedUtf8Bytes.size)
                assertFalse(wire1.decodedText.contains(SyntheticWsTurnState))
                val parsed1 = OpenAiJsonCodec.parseToJsonElement(wire1.decodedText).jsonObject
                assertEquals(JsonPrimitive("response.create"), parsed1["type"])
                assertFalse("response" in parsed1)
                assertFalse("previous_response_id" in parsed1)

                // Round 2: reuse SAME open socket with incremental delta
                val delta2 = listOf<ResponseItem>(
                    ResponseItem.FunctionCallOutput(
                        callId = "call_1",
                        output = FunctionCallOutputPayload.fromText("tool-ok"),
                    ),
                )
                val trace2 = ResponsesRequestTrace("ws-test")
                val round2Events = withContext(trace2) { withTimeout(10.seconds) {
                    session.createResponse(
                        model = OpenAiModelId("gpt-6.2-sol"),
                        input = round1Input + delta2,
                        instructions = "stay concise",
                        store = false,
                        tools = listOf(toolSpec),
                        serviceTier = ServiceTier.Ultrafast,
                        installationId = "inst-1",
                        sessionId = "sess-1",
                        threadId = "thread-1",
                        turnId = "turn-1",
                        windowId = "win-1",
                        turnState = SyntheticWsTurnState,
                        protocol = OpenAiResponsesProtocol.ChatGptOAuth,
                        selectWireRequest = { ctx ->
                            assertTrue(ctx.connectionReused)
                            assertEquals(1L, ctx.connectionGeneration)
                            OpenAiResponsesWireSelection.Incremental("resp_turn_1", delta2)
                        },
                        onDispatch = { dispatches += it },
                        target = ProviderTarget(baseUrl, SyntheticWsToken, SyntheticWsAccountId),
                    ).toList()
                } }
                assertIs<ResponsesStreamEvent.Completed>(round2Events.last())
                val incremental = trace2.snapshot().single()
                assertEquals(true, incremental.connectionReused)
                assertEquals(full.connectionGeneration, incremental.connectionGeneration)
                assertEquals("incremental", incremental.requestMode)
                assertNull(incremental.handshakeNs)
                assertTrue(assertNotNull(incremental.requestRawBytes) < assertNotNull(full.requestRawBytes))
                assertTrue(incremental.consumeCount > 0)
                assertEquals(1, server.wsHandshakes.size, "Round 2 must reuse existing WebSocket without re-handshaking")

                val wire2 = server.wsFrames[1]
                assertFalse(wire2.decodedText.contains("FIRST-MARKER"), "Incremental delta must not resend round 1 marker")
                assertFalse(wire2.decodedText.contains(SyntheticWsTurnState))
                val parsed2 = OpenAiJsonCodec.parseToJsonElement(wire2.decodedText).jsonObject
                assertEquals(JsonPrimitive("response.create"), parsed2["type"])
                assertEquals(JsonPrimitive("resp_turn_1"), parsed2["previous_response_id"])
                assertEquals(JsonPrimitive("stay concise"), parsed2["instructions"])
                assertTrue(wire2.decodedUtf8Bytes.size < wire1.decodedUtf8Bytes.size)
                assertEquals(2, dispatches.size)
                assertEquals(OpenAiResponsesTransport.WebSocketV2, dispatches[0].transport)
                assertEquals(OpenAiResponsesRequestMode.Full, dispatches[0].requestMode)
                assertEquals(1L, dispatches[0].connectionGeneration)
                assertFalse(dispatches[0].usedPreviousResponseId)
                assertEquals(OpenAiResponsesTransport.WebSocketV2, dispatches[1].transport)
                assertEquals(OpenAiResponsesRequestMode.Incremental, dispatches[1].requestMode)
                assertEquals(1L, dispatches[1].connectionGeneration)
                assertTrue(dispatches[1].usedPreviousResponseId)

                // Reset connection -> Round 3 re-handshakes with confirmed turnState
                session.resetConnection()
                waitForCondition { server.activeSockets.get() == 0 }
                assertFalse(session.isConnectionOpen)

                val round3Events = withTimeout(10.seconds) {
                    session.createResponse(
                        model = OpenAiModelId("gpt-6.2-sol"),
                        input = listOf(userMessage("after-reset")),
                        instructions = "stay concise",
                        store = false,
                        installationId = "inst-1",
                        threadId = "thread-1",
                        windowId = "win-1",
                        turnState = SyntheticWsTurnState,
                        protocol = OpenAiResponsesProtocol.ChatGptOAuth,
                        selectWireRequest = { ctx ->
                            assertFalse(ctx.connectionReused)
                            assertTrue(ctx.connectionGeneration > 1L)
                            OpenAiResponsesWireSelection.Full
                        },
                        target = ProviderTarget(baseUrl, SyntheticWsToken, SyntheticWsAccountId),
                    ).toList()
                }
                assertIs<ResponsesStreamEvent.Completed>(round3Events.last())
                assertEquals(2, server.wsHandshakes.size)
                assertEquals(SyntheticWsTurnState, server.wsHandshakes[1].header("x-codex-turn-state"))

                // Verify telemetry attempts & zero leakage
                val wsAttempts = observer.attempts.filter { it.transport == OpenAiTransportWireName.WebSocketV2 }
                assertEquals(3, wsAttempts.size)
                assertEquals(OpenAiRequestModeWireName.Full, wsAttempts[0].requestMode)
                assertEquals(OpenAiWebSocketCompression.PerMessageDeflate, wsAttempts[0].webSocketCompression)
                assertEquals(wire1.decodedUtf8Bytes.size.toLong(), wsAttempts[0].requestRawBytes)
                assertEquals(wire1.decodedUtf8Bytes.size.toLong(), wsAttempts[0].requestFullRawBytes)
                assertNull(wsAttempts[0].requestEncodedBytes)
                assertEquals(OpenAiCallOutcome.Success, wsAttempts[0].outcome)

                assertEquals(OpenAiRequestModeWireName.Incremental, wsAttempts[1].requestMode)
                assertEquals(wire2.decodedUtf8Bytes.size.toLong(), wsAttempts[1].requestRawBytes)
                assertTrue(requireNotNull(wsAttempts[1].requestRawBytes) < requireNotNull(wsAttempts[1].requestFullRawBytes))
                assertNull(wsAttempts[1].requestEncodedBytes)

                for (attempt in observer.attempts) {
                    val rendered = attempt.toString()
                    assertFalse(rendered.contains(SyntheticWsToken))
                    assertFalse(rendered.contains(SyntheticWsPromptDecoy))
                    assertFalse(rendered.contains(SyntheticWsTurnState))
                    assertFalse(rendered.contains(SyntheticWsAccountId))
                    assertFalse(rendered.contains("127.0.0.1"))
                }

                // Close session -> zero lingering sockets
                session.close()
                session.close() // idempotent
                waitForCondition { server.activeSockets.get() == 0 }
            }
        } finally {
            proxy.close()
            server.close()
        }
    }

    test("permessage-deflate refused by server still completes over uncompressed WS with RSV1=0") {
        val server = LoopbackResponsesServer(
            acceptPerMessageDeflate = false,
            onWsRequest = { ctx, _ ->
                ctx.sendText("""{"type":"response.created","response":{"id":"resp_plain"}}""")
                ctx.sendText("""{"type":"response.completed","response":{"id":"resp_plain"}}""")
            },
        )
        try {
            val endpoint = OpenAiCompressionEndpoint.parseLoopbackHttp(server.baseUrl)
            val observer = WsRecordingTransportObserver()
            OpenAiClient(
                config = OpenAiClientConfig(
                    baseUrl = server.baseUrl,
                    retry = noWsRetry,
                    responsesWebSocketEndpointOverrides = mapOf(endpoint to true),
                ),
                transportObserver = observer,
            ).use { client ->
                client.openResponsesTurnSession().use { session ->
                    val events = withTimeout(10.seconds) {
                        session.createResponse(
                            model = OpenAiModelId("gpt-6.2-sol"),
                            input = listOf(userMessage("large-uncompressed ".repeat(150))),
                            protocol = OpenAiResponsesProtocol.ChatGptOAuth,
                            target = ProviderTarget(server.baseUrl, SyntheticWsToken, SyntheticWsAccountId),
                        ).toList()
                    }
                    assertIs<ResponsesStreamEvent.Completed>(events.last())
                }
                val frame = server.wsFrames.single()
                assertFalse(frame.rsv1, "Frame must be uncompressed (RSV1=0) when server refuses permessage-deflate")
                assertEquals(frame.rawWireBytes.size, frame.decodedUtf8Bytes.size)
                assertEquals(OpenAiWebSocketCompression.None, observer.attempts.single().webSocketCompression)
                assertNull(observer.attempts.single().requestEncodedBytes)
            }
            waitForCondition { server.activeSockets.get() == 0 }
        } finally {
            server.close()
        }
    }

    test("x-codex-websocket-max-message-bytes enforces exact UTF-8 boundary with multi-byte chars, invalid values, and engine cap") {
        val multiByteText = "边界校验🚀你好世界-exact-utf8-check"
        val sampleRequest = projectResponsesApiRequest(
            model = OpenAiModelId("gpt-6.2-sol"),
            input = listOf(userMessage(multiByteText)),
        )
        val exactWireText = OpenAiJsonCodec.encodeToString(
            ResponsesWsRequest.serializer(),
            ResponsesWsRequest.ResponseCreate(sampleRequest),
        )
        val exactUtf8Bytes = exactWireText.encodeToByteArray().size.toLong()
        assertTrue(exactUtf8Bytes > exactWireText.length.toLong(), "Test payload must have multi-byte UTF-8 chars")

        // 1. Exact equal limit succeeds over WS with 0 HTTP POSTs
        run {
            val server = LoopbackResponsesServer(
                handshakeResponseHeaders = mapOf(HeaderCodexWebSocketMaxMessageBytes to exactUtf8Bytes.toString()),
                onWsRequest = { ctx, _ ->
                    ctx.sendText("""{"type":"response.completed","response":{"id":"resp_exact"}}""")
                },
            )
            try {
                val endpoint = OpenAiCompressionEndpoint.parseLoopbackHttp(server.baseUrl)
                OpenAiClient(
                    config = OpenAiClientConfig(
                        baseUrl = server.baseUrl,
                        retry = noWsRetry,
                        responsesWebSocketEndpointOverrides = mapOf(endpoint to true),
                    ),
                ).use { client ->
                    client.openResponsesTurnSession().use { session ->
                        val events = withTimeout(10.seconds) {
                            session.createResponse(
                                model = OpenAiModelId("gpt-6.2-sol"),
                                input = listOf(userMessage(multiByteText)),
                                protocol = OpenAiResponsesProtocol.ChatGptOAuth,
                                target = ProviderTarget(server.baseUrl, SyntheticWsToken, SyntheticWsAccountId),
                            ).toList()
                        }
                        assertEquals("resp_exact", assertIs<ResponsesStreamEvent.Completed>(events.last()).response.id)
                    }
                }
                assertEquals(1, server.wsFrames.size)
                assertEquals(0, server.httpPosts.size)
                waitForCondition { server.activeSockets.get() == 0 }
            } finally {
                server.close()
            }
        }

        // 2. 1 byte over UTF-8 limit -> 0 WS create frames, degrades to full SSE, unsent not counted as uploaded
        run {
            val server = LoopbackResponsesServer(
                handshakeResponseHeaders = mapOf(HeaderCodexWebSocketMaxMessageBytes to (exactUtf8Bytes - 1L).toString()),
            )
            try {
                val endpoint = OpenAiCompressionEndpoint.parseLoopbackHttp(server.baseUrl)
                val observer = WsRecordingTransportObserver()
                OpenAiClient(
                    config = OpenAiClientConfig(
                        baseUrl = server.baseUrl,
                        retry = noWsRetry,
                        responsesWebSocketEndpointOverrides = mapOf(endpoint to true),
                    ),
                    transportObserver = observer,
                ).use { client ->
                    client.openResponsesTurnSession().use { session ->
                        val fallback = ResponsesRequestTrace("ws-fallback")
                        val events = withContext(fallback) { withTimeout(10.seconds) {
                            session.createResponse(
                                model = OpenAiModelId("gpt-6.2-sol"),
                                input = listOf(userMessage(multiByteText)),
                                protocol = OpenAiResponsesProtocol.ChatGptOAuth,
                                target = ProviderTarget(server.baseUrl, SyntheticWsToken, SyntheticWsAccountId),
                            ).toList()
                        } }
                        assertIs<ResponsesStreamEvent.Completed>(events.last())
                        assertTrue(session.isWebSocketDisabledForTurn)
                        val pair = fallback.snapshot()
                        assertEquals(listOf("ws_v2", "http_sse"), pair.map { it.transport })
                        assertEquals("message_too_large", pair.first().reason)
                        assertEquals(exactUtf8Bytes, pair.first().requestFullRawBytes)
                        assertNull(pair.first().requestRawBytes)
                        assertNull(pair.first().submitNs)
                        assertNull(pair.first().enqueueNs)
                        assertEquals("Success", pair.last().outcome)
                        assertNotNull(pair.last().requestEncodedBytes)
                        assertEquals(listOf(1, 1), pair.map { it.providerInFlight })
                    }
                }
                assertEquals(1, server.wsHandshakes.size)
                assertEquals(0, server.wsFrames.size, "Oversized message must never be sent or split on WS")
                assertEquals(1, server.httpPosts.size)
                assertEquals(2, observer.attempts.size)
                assertEquals(OpenAiTransportWireName.WebSocketV2, observer.attempts[0].transport)
                assertEquals(OpenAiWebSocketFallbackReason.MessageTooLarge, observer.attempts[0].webSocketFallbackReason)
                assertEquals(exactUtf8Bytes, observer.attempts[0].requestFullRawBytes)
                assertNull(observer.attempts[0].requestRawBytes)
                assertNull(observer.attempts[0].requestEncodedBytes)
                assertEquals(OpenAiTransportWireName.HttpSse, observer.attempts[1].transport)
                assertEquals(OpenAiCallOutcome.Success, observer.attempts[1].outcome)
                waitForCondition { server.activeSockets.get() == 0 }
            } finally {
                server.close()
            }
        }

        // 3. Invalid max-message-bytes header values -> 0 WS create frames, degrades to full SSE
        for (badHeader in listOf("0", "-1", "not-a-number", "")) {
            val server = LoopbackResponsesServer(
                handshakeResponseHeaders = mapOf(HeaderCodexWebSocketMaxMessageBytes to badHeader),
            )
            try {
                val endpoint = OpenAiCompressionEndpoint.parseLoopbackHttp(server.baseUrl)
                val observer = WsRecordingTransportObserver()
                OpenAiClient(
                    config = OpenAiClientConfig(
                        baseUrl = server.baseUrl,
                        retry = noWsRetry,
                        responsesWebSocketEndpointOverrides = mapOf(endpoint to true),
                    ),
                    transportObserver = observer,
                ).use { client ->
                    client.openResponsesTurnSession().use { session ->
                        val events = withTimeout(10.seconds) {
                            session.createResponse(
                                model = OpenAiModelId("gpt-6.2-sol"),
                                input = listOf(userMessage("short")),
                                protocol = OpenAiResponsesProtocol.ChatGptOAuth,
                                target = ProviderTarget(server.baseUrl, SyntheticWsToken, SyntheticWsAccountId),
                            ).toList()
                        }
                        assertIs<ResponsesStreamEvent.Completed>(events.last())
                        assertTrue(session.isWebSocketDisabledForTurn)
                    }
                }
                assertEquals(0, server.wsFrames.size)
                assertEquals(1, server.httpPosts.size)
                assertEquals(OpenAiWebSocketFallbackReason.InvalidMaxMessageBytes, observer.attempts[0].webSocketFallbackReason)
                assertNull(observer.attempts[0].requestRawBytes)
                waitForCondition { server.activeSockets.get() == 0 }
            } finally {
                server.close()
            }
        }

        // 4. Absent server header uses engine cap (exact passes, -1 degrades to SSE)
        run {
            val server = LoopbackResponsesServer(
                handshakeResponseHeaders = emptyMap(),
                onWsRequest = { ctx, _ ->
                    ctx.sendText("""{"type":"response.completed","response":{"id":"resp_engine_cap"}}""")
                },
            )
            try {
                val endpoint = OpenAiCompressionEndpoint.parseLoopbackHttp(server.baseUrl)
                OpenAiClient(
                    config = OpenAiClientConfig(
                        baseUrl = server.baseUrl,
                        retry = noWsRetry,
                        responsesWebSocketEndpointOverrides = mapOf(endpoint to true),
                    ),
                    transportObserver = null,
                    zstdSupport = ProcessOpenAiZstdSupport,
                    webSocketEngineMaxMessageBytes = exactUtf8Bytes - 1L,
                ).use { client ->
                    client.openResponsesTurnSession().use { session ->
                        val events = withTimeout(10.seconds) {
                            session.createResponse(
                                model = OpenAiModelId("gpt-6.2-sol"),
                                input = listOf(userMessage(multiByteText)),
                                protocol = OpenAiResponsesProtocol.ChatGptOAuth,
                                target = ProviderTarget(server.baseUrl, SyntheticWsToken, SyntheticWsAccountId),
                            ).toList()
                        }
                        assertIs<ResponsesStreamEvent.Completed>(events.last())
                    }
                }
                assertEquals(0, server.wsFrames.size)
                assertEquals(1, server.httpPosts.size)
                waitForCondition { server.activeSockets.get() == 0 }
            } finally {
                server.close()
            }
        }
    }

    test("upgrade rejections (426/405/404/400/501/503), proxy disconnect, and handshake timeout degrade to full zstd SSE for the Turn and re-enable next Turn") {
        val cases = listOf(
            FallbackCase("426", HandshakeBehavior.HttpError(426, """{"error":{"message":"upgrade required"}}"""), OpenAiWebSocketFallbackReason.Http426),
            FallbackCase("405", HandshakeBehavior.HttpError(405, "Method Not Allowed"), OpenAiWebSocketFallbackReason.Http405),
            FallbackCase("404", HandshakeBehavior.HttpError(404, "Not Found"), OpenAiWebSocketFallbackReason.Http404),
            FallbackCase("400", HandshakeBehavior.HttpError(400, """{"error":{"type":"invalid_request_error","message":"ws unsupported"}}"""), OpenAiWebSocketFallbackReason.Http400),
            FallbackCase("501", HandshakeBehavior.HttpError(501, "Not Implemented"), OpenAiWebSocketFallbackReason.Http501),
            FallbackCase("503", HandshakeBehavior.HttpError(503, """{"error":{"code":"server_error"}}"""), OpenAiWebSocketFallbackReason.Http5xx),
            FallbackCase("drop", HandshakeBehavior.DropSocket, OpenAiWebSocketFallbackReason.HandshakeTransportError),
            FallbackCase("timeout", HandshakeBehavior.Stall(600L), OpenAiWebSocketFallbackReason.HandshakeTimeout, requestTimeoutMillis = 180L),
        )

        for (case in cases) {
            val allowWsAfterTurn1 = AtomicBoolean(false)
            val server = LoopbackResponsesServer(
                handshakeBehaviorProvider = {
                    if (allowWsAfterTurn1.get()) HandshakeBehavior.Accept else case.mode
                },
                onWsRequest = { ctx, _ ->
                    ctx.sendText("""{"type":"response.completed","response":{"id":"resp_next_turn"}}""")
                },
            )
            try {
                val endpoint = OpenAiCompressionEndpoint.parseLoopbackHttp(server.baseUrl)
                val observer = WsRecordingTransportObserver()
                val compressiblePrompt = "fallback-zstd-body ".repeat(80)
                OpenAiClient(
                    config = OpenAiClientConfig(
                        baseUrl = server.baseUrl,
                        requestTimeoutMillis = case.requestTimeoutMillis,
                        retry = noWsRetry,
                        requestCompressionOverrides = mapOf(endpoint to OpenAiRequestCompression.Zstd),
                        responsesWebSocketEndpointOverrides = mapOf(endpoint to true),
                    ),
                    transportObserver = observer,
                ).use { client ->
                    // Turn 1: 1 WS handshake -> degrades to zstd SSE; Round 2 in same Turn does 0 WS handshakes
                    client.openResponsesTurnSession().use { turn1 ->
                        val r1 = withTimeout(10.seconds) {
                            turn1.createResponse(
                                model = OpenAiModelId("gpt-6.2-sol"),
                                input = listOf(userMessage(compressiblePrompt)),
                                protocol = OpenAiResponsesProtocol.ChatGptOAuth,
                                target = ProviderTarget(server.baseUrl, SyntheticWsToken, SyntheticWsAccountId),
                            ).toList()
                        }
                        assertIs<ResponsesStreamEvent.Completed>(r1.last())
                        assertTrue(turn1.isWebSocketDisabledForTurn)
                        assertEquals(1, server.wsHandshakes.size, "Case ${case.label}: expected 1 WS handshake")
                        assertEquals(1, server.httpPosts.size, "Case ${case.label}: expected 1 SSE fallback POST")
                        assertEquals("zstd", server.httpPosts.single().header("content-encoding"))
                        val decodedFallback = OpenAiJsonCodec.parseToJsonElement(
                            decompressZstd(server.httpPosts.single().body).decodeToString(),
                        ).jsonObject
                        assertFalse("previous_response_id" in decodedFallback)

                        val r2 = withTimeout(10.seconds) {
                            turn1.createResponse(
                                model = OpenAiModelId("gpt-6.2-sol"),
                                input = listOf(userMessage(compressiblePrompt)),
                                protocol = OpenAiResponsesProtocol.ChatGptOAuth,
                                target = ProviderTarget(server.baseUrl, SyntheticWsToken, SyntheticWsAccountId),
                            ).toList()
                        }
                        assertIs<ResponsesStreamEvent.Completed>(r2.last())
                        assertEquals(1, server.wsHandshakes.size, "Case ${case.label}: Turn 1 Round 2 must not retry WS")
                        assertEquals(2, server.httpPosts.size)
                    }

                    assertEquals(case.expectedReason, observer.attempts[0].webSocketFallbackReason, "Case ${case.label}")
                    assertEquals(OpenAiTransportWireName.HttpSse, observer.attempts[1].transport)
                    assertEquals(OpenAiCallOutcome.Success, observer.attempts[1].outcome)

                    // Turn 2: fresh session re-enables WS
                    allowWsAfterTurn1.set(true)
                    client.openResponsesTurnSession().use { turn2 ->
                        val r3 = withTimeout(10.seconds) {
                            turn2.createResponse(
                                model = OpenAiModelId("gpt-6.2-sol"),
                                input = listOf(userMessage("next-turn")),
                                protocol = OpenAiResponsesProtocol.ChatGptOAuth,
                                target = ProviderTarget(server.baseUrl, SyntheticWsToken, SyntheticWsAccountId),
                            ).toList()
                        }
                        assertEquals("resp_next_turn", assertIs<ResponsesStreamEvent.Completed>(r3.last()).response.id)
                    }
                    assertEquals(2, server.wsHandshakes.size, "Case ${case.label}: next Turn must attempt WS again")
                }
                waitForCondition { server.activeSockets.get() == 0 }
            } finally {
                server.close()
            }
        }

        // Proxy abrupt disconnect during WS handshake degrades to full SSE through the same proxy
        val proxyDropServer = LoopbackResponsesServer()
        val droppingProxy = LoopbackHttpProxy(dropWebSocketUpgrades = true)
        try {
            val endpoint = OpenAiCompressionEndpoint.parseLoopbackHttp(proxyDropServer.baseUrl)
            val observer = WsRecordingTransportObserver()
            OpenAiClient(
                config = OpenAiClientConfig(
                    baseUrl = proxyDropServer.baseUrl,
                    retry = noWsRetry,
                    responsesWebSocketEndpointOverrides = mapOf(endpoint to true),
                ),
                transportObserver = observer,
                zstdSupport = ProcessOpenAiZstdSupport,
                configureOkHttp = {
                    proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", droppingProxy.port)))
                },
            ).use { client ->
                client.openResponsesTurnSession().use { session ->
                    val events = withTimeout(10.seconds) {
                        session.createResponse(
                            model = OpenAiModelId("gpt-6.2-sol"),
                            input = listOf(userMessage("proxy-drop")),
                            protocol = OpenAiResponsesProtocol.ChatGptOAuth,
                            target = ProviderTarget(proxyDropServer.baseUrl, SyntheticWsToken, SyntheticWsAccountId),
                        ).toList()
                    }
                    assertIs<ResponsesStreamEvent.Completed>(events.last())
                    assertTrue(session.isWebSocketDisabledForTurn)
                }
            }
            assertTrue(droppingProxy.proxiedRequests.get() >= 2)
            assertEquals(0, proxyDropServer.wsHandshakes.size)
            assertEquals(1, proxyDropServer.httpPosts.size)
            assertEquals(OpenAiWebSocketFallbackReason.HandshakeTransportError, observer.attempts[0].webSocketFallbackReason)
            assertEquals(OpenAiTransportWireName.HttpSse, observer.attempts[1].transport)
            assertEquals(OpenAiCallOutcome.Success, observer.attempts[1].outcome)
            waitForCondition { proxyDropServer.activeSockets.get() == 0 }
        } finally {
            droppingProxy.close()
            proxyDropServer.close()
        }
    }

    test("401/403, quota 429, transient 429, policy rejection, and 302 redirect never degrade to SSE") {
        // 1. 401 and 403 -> non-degrading OpenAiHttpStreamException
        for (status in listOf(401, 403)) {
            val server = LoopbackResponsesServer(
                handshakeBehaviorProvider = {
                    HandshakeBehavior.HttpError(status, """{"error":{"type":"authentication_error","message":"denied"}}""")
                },
            )
            try {
                val endpoint = OpenAiCompressionEndpoint.parseLoopbackHttp(server.baseUrl)
                OpenAiClient(
                    config = OpenAiClientConfig(
                        baseUrl = server.baseUrl,
                        retry = fastWsRetry,
                        responsesWebSocketEndpointOverrides = mapOf(endpoint to true),
                    ),
                ).use { client ->
                    client.openResponsesTurnSession().use { session ->
                        val failure = assertFailsWith<OpenAiHttpStreamException> {
                            session.createResponse(
                                model = OpenAiModelId("gpt-6.2-sol"),
                                input = listOf(userMessage("auth")),
                                protocol = OpenAiResponsesProtocol.ChatGptOAuth,
                                target = ProviderTarget(server.baseUrl, SyntheticWsToken, SyntheticWsAccountId),
                            ).toList()
                        }
                        assertEquals(status, failure.status)
                        assertFalse(session.isWebSocketDisabledForTurn)
                    }
                }
                assertEquals(1, server.wsHandshakes.size)
                assertEquals(0, server.httpPosts.size)
                waitForCondition { server.activeSockets.get() == 0 }
            } finally {
                server.close()
            }
        }

        // 2. 429 quota exhaustion -> 1 attempt, 0 retries, 0 SSE
        run {
            val server = LoopbackResponsesServer(
                handshakeBehaviorProvider = {
                    HandshakeBehavior.HttpError(
                        429,
                        """{"error":{"type":"usage_limit_reached","code":"insufficient_quota","message":"quota exhausted"}}""",
                    )
                },
            )
            try {
                val endpoint = OpenAiCompressionEndpoint.parseLoopbackHttp(server.baseUrl)
                OpenAiClient(
                    config = OpenAiClientConfig(
                        baseUrl = server.baseUrl,
                        retry = fastWsRetry,
                        responsesWebSocketEndpointOverrides = mapOf(endpoint to true),
                    ),
                ).use { client ->
                    client.openResponsesTurnSession().use { session ->
                        val failure = assertFailsWith<OpenAiHttpStreamException> {
                            session.createResponse(
                                model = OpenAiModelId("gpt-6.2-sol"),
                                input = listOf(userMessage("quota")),
                                protocol = OpenAiResponsesProtocol.ChatGptOAuth,
                                target = ProviderTarget(server.baseUrl, SyntheticWsToken, SyntheticWsAccountId),
                            ).toList()
                        }
                        assertEquals(429, failure.status)
                        assertEquals(OpenAiFailureReason.InsufficientQuota, failure.failureDiagnostic?.reason)
                    }
                }
                assertEquals(1, server.wsHandshakes.size)
                assertEquals(0, server.httpPosts.size)
            } finally {
                server.close()
            }
        }

        // 3. 429 transient rate limit -> honors retry budget, 0 SSE, surfaces Retry-After
        run {
            val server = LoopbackResponsesServer(
                handshakeBehaviorProvider = {
                    HandshakeBehavior.HttpError(
                        429,
                        """{"error":{"code":"rate_limit_exceeded","message":"slow down"}}""",
                        headers = mapOf("Retry-After" to "7", "x-request-id" to "req_429_ws"),
                    )
                },
            )
            try {
                val endpoint = OpenAiCompressionEndpoint.parseLoopbackHttp(server.baseUrl)
                val observer = WsRecordingTransportObserver()
                OpenAiClient(
                    config = OpenAiClientConfig(
                        baseUrl = server.baseUrl,
                        retry = fastWsRetry,
                        responsesWebSocketEndpointOverrides = mapOf(endpoint to true),
                    ),
                    transportObserver = observer,
                ).use { client ->
                    val reportedHeaders = mutableListOf<OpenAiResponseHeaders>()
                    client.openResponsesTurnSession().use { session ->
                        val events = session.createResponse(
                            model = OpenAiModelId("gpt-6.2-sol"),
                            input = listOf(userMessage("rate-limit")),
                            onResponseHeaders = { reportedHeaders += it },
                            protocol = OpenAiResponsesProtocol.ChatGptOAuth,
                            target = ProviderTarget(server.baseUrl, SyntheticWsToken, SyntheticWsAccountId),
                        ).toList()
                        assertTrue(events.isEmpty())
                    }
                    assertEquals(3, server.wsHandshakes.size)
                    assertEquals(0, server.httpPosts.size)
                    assertEquals(3, observer.attempts.size)
                    assertEquals(429, reportedHeaders.last().failure?.httpStatus)
                    assertEquals(OpenAiRetryAfter.Delay(7.seconds), reportedHeaders.last().retryAfter)
                }
            } finally {
                server.close()
            }
        }

        // 4. Policy rejection on 400 and 302 redirect -> never degrade, never follow redirect
        run {
            val redirectTargetHits = AtomicInteger(0)
            val redirectTarget = LoopbackResponsesServer(
                handshakeBehaviorProvider = {
                    redirectTargetHits.incrementAndGet()
                    HandshakeBehavior.Accept
                },
            )
            val server = LoopbackResponsesServer(
                handshakeBehaviorProvider = {
                    HandshakeBehavior.HttpError(
                        302,
                        "Found",
                        headers = mapOf("Location" to "${redirectTarget.baseUrl}/responses"),
                    )
                },
            )
            try {
                val endpoint = OpenAiCompressionEndpoint.parseLoopbackHttp(server.baseUrl)
                OpenAiClient(
                    config = OpenAiClientConfig(
                        baseUrl = server.baseUrl,
                        retry = noWsRetry,
                        responsesWebSocketEndpointOverrides = mapOf(endpoint to true),
                    ),
                ).use { client ->
                    client.openResponsesTurnSession().use { session ->
                        val err = assertFailsWith<OpenAiHttpStreamException> {
                            session.createResponse(
                                model = OpenAiModelId("gpt-6.2-sol"),
                                input = listOf(userMessage("redirect")),
                                protocol = OpenAiResponsesProtocol.ChatGptOAuth,
                                target = ProviderTarget(server.baseUrl, SyntheticWsToken, SyntheticWsAccountId),
                            ).toList()
                        }
                        assertEquals(302, err.status)
                    }
                }
                assertEquals(0, redirectTargetHits.get(), "Cross-target redirect must never be followed")
                assertEquals(0, server.httpPosts.size)
            } finally {
                server.close()
                redirectTarget.close()
            }
        }

        run {
            val server = LoopbackResponsesServer(
                handshakeBehaviorProvider = {
                    HandshakeBehavior.HttpError(
                        400,
                        """{"error":{"code":"content_policy_violation","message":"blocked"}}""",
                    )
                },
            )
            try {
                val endpoint = OpenAiCompressionEndpoint.parseLoopbackHttp(server.baseUrl)
                OpenAiClient(
                    config = OpenAiClientConfig(
                        baseUrl = server.baseUrl,
                        retry = noWsRetry,
                        responsesWebSocketEndpointOverrides = mapOf(endpoint to true),
                    ),
                ).use { client ->
                    client.openResponsesTurnSession().use { session ->
                        val err = assertFailsWith<OpenAiModerationBlockedException> {
                            session.createResponse(
                                model = OpenAiModelId("gpt-6.2-sol"),
                                input = listOf(userMessage("policy")),
                                protocol = OpenAiResponsesProtocol.ChatGptOAuth,
                                target = ProviderTarget(server.baseUrl, SyntheticWsToken, SyntheticWsAccountId),
                            ).toList()
                        }
                        assertEquals(OpenAiFailureReason.ContentPolicyViolation, err.failureDiagnostic?.reason)
                    }
                }
                assertEquals(0, server.httpPosts.size)
            } finally {
                server.close()
            }
        }
    }

    test("WS handles codeless error frame, wrapped error, failed/incomplete, malformed JSON, and unexpected binary without faking success") {
        // 1. Observed T07 top-level error, wrapped 429 error, failed, and incomplete preserve structured diagnostics
        run {
            val server = LoopbackResponsesServer(
                onWsRequest = { ctx, _ ->
                    when (ctx.requestIndex) {
                        1 -> ctx.sendText("""{"type":"invalid_request_error","message":"Invalid `previous_response_id`."}""")
                        2 -> ctx.sendText("""{"type":"error","status":429,"error":{"type":"usage_limit_reached","message":"Quota reached"},"headers":{"retry-after":"9"}}""")
                        3 -> ctx.sendText("""{"type":"response.failed","response":{"id":"resp_fail_ws","error":{"type":"invalid_request_error","code":"model_not_found","message":"missing"}}}""")
                        4 -> ctx.sendText("""{"type":"response.incomplete","response":{"id":"resp_inc_ws","incomplete_details":{"reason":"max_output_tokens"}}}""")
                        5 -> ctx.sendText("""{"type":"response.completed","response":{"id":"resp_recovered"}}""")
                    }
                },
            )
            try {
                val endpoint = OpenAiCompressionEndpoint.parseLoopbackHttp(server.baseUrl)
                OpenAiClient(
                    config = OpenAiClientConfig(
                        baseUrl = server.baseUrl,
                        retry = noWsRetry,
                        responsesWebSocketEndpointOverrides = mapOf(endpoint to true),
                    ),
                ).use { client ->
                    client.openResponsesTurnSession().use { session ->
                        val errEvents = withTimeout(10.seconds) {
                            session.createResponse(
                                model = OpenAiModelId("gpt-6.2-sol"),
                                input = listOf(userMessage("stale")),
                                protocol = OpenAiResponsesProtocol.ChatGptOAuth,
                                target = ProviderTarget(server.baseUrl, SyntheticWsToken, SyntheticWsAccountId),
                            ).toList()
                        }
                        val errEvent = assertIs<ResponsesStreamEvent.Error>(errEvents.single())
                        val diagnostic = assertNotNull(errEvent.toFailureDiagnostic())
                        assertTrue(diagnostic.isObservedCodelessInvalidPreviousResponseId())
                        assertTrue(session.isConnectionOpen)

                        val wrappedHeaders = mutableListOf<OpenAiResponseHeaders>()
                        val wrappedEvents = withTimeout(10.seconds) {
                            session.createResponse(
                                model = OpenAiModelId("gpt-6.2-sol"),
                                input = listOf(userMessage("wrapped-429")),
                                onResponseHeaders = { wrappedHeaders += it },
                                protocol = OpenAiResponsesProtocol.ChatGptOAuth,
                                target = ProviderTarget(server.baseUrl, SyntheticWsToken, SyntheticWsAccountId),
                            ).toList()
                        }
                        val wrappedError = assertIs<ResponsesStreamEvent.Error>(wrappedEvents.single())
                        assertEquals(429, wrappedError.status)
                        assertEquals(OpenAiFailureReason.InsufficientQuota, wrappedError.toFailureDiagnostic()?.reason)
                        assertEquals(OpenAiRetryAfter.Delay(9.seconds), wrappedHeaders.last().retryAfter)

                        val failedEvents = withTimeout(10.seconds) {
                            session.createResponse(
                                model = OpenAiModelId("gpt-6.2-sol"),
                                input = listOf(userMessage("failed")),
                                protocol = OpenAiResponsesProtocol.ChatGptOAuth,
                                target = ProviderTarget(server.baseUrl, SyntheticWsToken, SyntheticWsAccountId),
                            ).toList()
                        }
                        val failedEvent = assertIs<ResponsesStreamEvent.Failed>(failedEvents.single())
                        assertEquals(OpenAiFailureReason.ModelNotFound, failedEvent.toFailureDiagnostic()?.reason)

                        val incompleteEvents = withTimeout(10.seconds) {
                            session.createResponse(
                                model = OpenAiModelId("gpt-6.2-sol"),
                                input = listOf(userMessage("incomplete")),
                                protocol = OpenAiResponsesProtocol.ChatGptOAuth,
                                target = ProviderTarget(server.baseUrl, SyntheticWsToken, SyntheticWsAccountId),
                            ).toList()
                        }
                        val incompleteEvent = assertIs<ResponsesStreamEvent.Incomplete>(incompleteEvents.single())
                        assertEquals(OpenAiFailureReason.MaxOutputTokens, incompleteEvent.toFailureDiagnostic()?.reason)

                        // Healthy socket can immediately serve recovery full request
                        val recovered = withTimeout(10.seconds) {
                            session.createResponse(
                                model = OpenAiModelId("gpt-6.2-sol"),
                                input = listOf(userMessage("full")),
                                protocol = OpenAiResponsesProtocol.ChatGptOAuth,
                                target = ProviderTarget(server.baseUrl, SyntheticWsToken, SyntheticWsAccountId),
                            ).toList()
                        }
                        assertEquals("resp_recovered", assertIs<ResponsesStreamEvent.Completed>(recovered.last()).response.id)
                        assertEquals(1, server.wsHandshakes.size)
                    }
                }
                waitForCondition { server.activeSockets.get() == 0 }
            } finally {
                server.close()
            }
        }

        // 2. Malformed JSON, non-object JSON, and unexpected binary frame fail explicitly with unknown outcome and cancel socket
        for (mode in listOf("bad_json", "non_object_json", "binary")) {
            val server = LoopbackResponsesServer(
                onWsRequest = { ctx, _ ->
                    when (mode) {
                        "bad_json" -> ctx.sendText("{not-valid-json")
                        "non_object_json" -> ctx.sendText("[1,2,3]")
                        else -> ctx.sendBinary(byteArrayOf(0x01, 0x02, 0x03))
                    }
                },
            )
            try {
                val endpoint = OpenAiCompressionEndpoint.parseLoopbackHttp(server.baseUrl)
                OpenAiClient(
                    config = OpenAiClientConfig(
                        baseUrl = server.baseUrl,
                        retry = fastWsRetry,
                        responsesWebSocketEndpointOverrides = mapOf(endpoint to true),
                    ),
                ).use { client ->
                    client.openResponsesTurnSession().use { session ->
                        val failure = assertFailsWith<OpenAiWebSocketUnknownOutcomeException> {
                            session.createResponse(
                                model = OpenAiModelId("gpt-6.2-sol"),
                                input = listOf(userMessage("corrupt")),
                                protocol = OpenAiResponsesProtocol.ChatGptOAuth,
                                target = ProviderTarget(server.baseUrl, SyntheticWsToken, SyntheticWsAccountId),
                            ).toList()
                        }
                        assertEquals(
                            if (mode == "binary") "unexpected_binary_frame" else "malformed_json",
                            failure.reason,
                        )
                        assertEquals(OpenAiFailureTermination.StreamError, failure.failureDiagnostic?.termination)
                        assertFalse(session.isConnectionOpen)
                    }
                }
                assertEquals(0, server.httpPosts.size)
                waitForCondition { server.activeSockets.get() == 0 }
            } finally {
                server.close()
            }
        }
    }

    test("post-send disconnect, idle timeout (ignoring PING & extension events, excluding slow consumer), cancellation, late frames, and client close leave zero leaked sockets") {
        // 1. Post-send abrupt disconnect -> unknown outcome, 0 SSE fallback, 0 leaked sockets
        run {
            val server = LoopbackResponsesServer(
                onWsRequest = { ctx, _ ->
                    ctx.sendText("""{"type":"response.created","response":{"id":"resp_partial"}}""")
                    ctx.dropSocket()
                },
            )
            try {
                val endpoint = OpenAiCompressionEndpoint.parseLoopbackHttp(server.baseUrl)
                OpenAiClient(
                    config = OpenAiClientConfig(
                        baseUrl = server.baseUrl,
                        retry = fastWsRetry,
                        responsesWebSocketEndpointOverrides = mapOf(endpoint to true),
                    ),
                ).use { client ->
                    client.openResponsesTurnSession().use { session ->
                        val failure = assertFailsWith<OpenAiWebSocketUnknownOutcomeException> {
                            session.createResponse(
                                model = OpenAiModelId("gpt-6.2-sol"),
                                input = listOf(userMessage("drop-after-send")),
                                protocol = OpenAiResponsesProtocol.ChatGptOAuth,
                                target = ProviderTarget(server.baseUrl, SyntheticWsToken, SyntheticWsAccountId),
                            ).toList()
                        }
                        assertEquals("resp_partial", failure.failureDiagnostic?.responseId)
                        assertFalse(session.isConnectionOpen)
                    }
                }
                assertEquals(0, server.httpPosts.size)
                waitForCondition { server.activeSockets.get() == 0 }
            } finally {
                server.close()
            }
        }

        // 2. Idle timeout: PING and extension/metadata events do NOT extend; slow consumer IS excluded
        run {
            val mode = AtomicInteger(0) // 0 = ping + extension stall, 1 = fast producer + slow consumer
            val server = LoopbackResponsesServer(
                onWsRequest = { ctx, _ ->
                    if (mode.get() == 0) {
                        ctx.sendText("""{"type":"response.created","response":{"id":"resp_idle"}}""")
                        repeat(12) {
                            Thread.sleep(35)
                            ctx.sendPing(byteArrayOf(1, 2))
                            ctx.sendText("""{"type":"codex.rate_limits","rate_limits":{}}""")
                            ctx.sendText("""{"type":"response.metadata","response_id":"resp_idle"}""")
                        }
                    } else {
                        ctx.sendText("""{"type":"response.output_text.delta","item_id":"m1","output_index":0,"content_index":0,"delta":"hi"}""")
                        Thread.sleep(10)
                        ctx.sendText("""{"type":"response.completed","response":{"id":"resp_slow_ok"}}""")
                    }
                },
            )
            try {
                val endpoint = OpenAiCompressionEndpoint.parseLoopbackHttp(server.baseUrl)
                OpenAiClient(
                    config = OpenAiClientConfig(
                        baseUrl = server.baseUrl,
                        retry = noWsRetry,
                        sseIdleTimeoutMillis = 220L,
                        responsesWebSocketEndpointOverrides = mapOf(endpoint to true),
                    ),
                ).use { client ->
                    client.openResponsesTurnSession().use { session ->
                        mode.set(0)
                        val idleErr = withTimeout(10.seconds) {
                            assertFailsWith<OpenAiWebSocketUnknownOutcomeException> {
                                session.createResponse(
                                    model = OpenAiModelId("gpt-6.2-sol"),
                                    input = listOf(userMessage("idle")),
                                    protocol = OpenAiResponsesProtocol.ChatGptOAuth,
                                    target = ProviderTarget(server.baseUrl, SyntheticWsToken, SyntheticWsAccountId),
                                ).toList()
                            }
                        }
                        assertEquals("idle_timeout", idleErr.reason)
                        assertFalse(session.isConnectionOpen)
                        waitForCondition { server.activeSockets.get() == 0 }

                        mode.set(1)
                        val slowEvents = withTimeout(10.seconds) {
                            session.createResponse(
                                model = OpenAiModelId("gpt-6.2-sol"),
                                input = listOf(userMessage("slow-consumer")),
                                protocol = OpenAiResponsesProtocol.ChatGptOAuth,
                                target = ProviderTarget(server.baseUrl, SyntheticWsToken, SyntheticWsAccountId),
                            ).onEach { delay(320L) }.toList()
                        }
                        assertEquals("resp_slow_ok", assertIs<ResponsesStreamEvent.Completed>(slowEvents.last()).response.id)
                    }
                }
                waitForCondition { server.activeSockets.get() == 0 }
            } finally {
                server.close()
            }
        }

        // 3. Early cancellation (take(1)) and client.close() cleanup with late frame invalidation
        run {
            val midStreamHold = CountDownLatch(1)
            val server = LoopbackResponsesServer(
                onWsRequest = { ctx, _ ->
                    when (ctx.requestIndex) {
                        1 -> {
                            ctx.sendText("""{"type":"response.created","response":{"id":"resp_cancel"}}""")
                            midStreamHold.await(5, TimeUnit.SECONDS)
                        }
                        2 -> {
                            ctx.sendText("""{"type":"response.completed","response":{"id":"resp_with_late"}}""")
                            Thread.sleep(20)
                            // Unsolicited late duplicate frame after completion
                            ctx.sendText("""{"type":"response.completed","response":{"id":"resp_stray_late"}}""")
                        }
                        else -> {
                            ctx.sendText("""{"type":"response.completed","response":{"id":"resp_clean_${ctx.requestIndex}"}}""")
                        }
                    }
                },
            )
            try {
                val endpoint = OpenAiCompressionEndpoint.parseLoopbackHttp(server.baseUrl)
                val client = OpenAiClient(
                    config = OpenAiClientConfig(
                        baseUrl = server.baseUrl,
                        retry = noWsRetry,
                        responsesWebSocketEndpointOverrides = mapOf(endpoint to true),
                    ),
                )
                try {
                    val session = client.openResponsesTurnSession()
                    // Mid-stream cancellation via take(1) immediately cancels socket
                    val firstOnly = withTimeout(10.seconds) {
                        session.createResponse(
                            model = OpenAiModelId("gpt-6.2-sol"),
                            input = listOf(userMessage("cancel-me")),
                            protocol = OpenAiResponsesProtocol.ChatGptOAuth,
                            target = ProviderTarget(server.baseUrl, SyntheticWsToken, SyntheticWsAccountId),
                        ).take(1).toList()
                    }
                    assertIs<ResponsesStreamEvent.Created>(firstOnly.single())
                    midStreamHold.countDown()
                    waitForCondition { server.activeSockets.get() == 0 }
                    assertFalse(session.isConnectionOpen)

                    // Late stray frame invalidates socket so Round 3 opens fresh socket and never receives stray frame
                    val r2 = withTimeout(10.seconds) {
                        session.createResponse(
                            model = OpenAiModelId("gpt-6.2-sol"),
                            input = listOf(userMessage("late-frame")),
                            protocol = OpenAiResponsesProtocol.ChatGptOAuth,
                            target = ProviderTarget(server.baseUrl, SyntheticWsToken, SyntheticWsAccountId),
                        ).toList()
                    }
                    assertEquals("resp_with_late", assertIs<ResponsesStreamEvent.Completed>(r2.last()).response.id)
                    waitForCondition { !session.isConnectionOpen }

                    val r3 = withTimeout(10.seconds) {
                        session.createResponse(
                            model = OpenAiModelId("gpt-6.2-sol"),
                            input = listOf(userMessage("after-late")),
                            protocol = OpenAiResponsesProtocol.ChatGptOAuth,
                            target = ProviderTarget(server.baseUrl, SyntheticWsToken, SyntheticWsAccountId),
                        ).toList()
                    }
                    assertEquals("resp_clean_3", assertIs<ResponsesStreamEvent.Completed>(r3.last()).response.id)
                    assertTrue(session.isConnectionOpen)
                    // Deliberately leave session open and close client -> client.close() must reap active session socket!
                } finally {
                    client.close()
                }
                waitForCondition { server.activeSockets.get() == 0 }
            } finally {
                midStreamHold.countDown()
                server.close()
            }
        }
    }

    test("codex_api relay stays locked to L0 identity HTTP SSE even with loopback WS override") {
        val server = LoopbackResponsesServer()
        try {
            val endpoint = OpenAiCompressionEndpoint.parseLoopbackHttp(server.baseUrl)
            OpenAiClient(
                config = OpenAiClientConfig(
                    baseUrl = server.baseUrl,
                    retry = noWsRetry,
                    responsesWebSocketEndpointOverrides = mapOf(endpoint to true),
                ),
            ).use { client ->
                client.openResponsesTurnSession().use { session ->
                    val events = withTimeout(10.seconds) {
                        session.createResponse(
                            model = OpenAiModelId("gpt-6.2-sol"),
                            input = listOf(userMessage("relay-payload ".repeat(80))),
                            store = false,
                            target = ProviderTarget(server.baseUrl, SyntheticWsToken, chatGptAccountId = null),
                            protocol = OpenAiResponsesProtocol.CodexApi,
                        ).toList()
                    }
                    assertIs<ResponsesStreamEvent.Completed>(events.last())
                }
            }
            assertEquals(0, server.wsHandshakes.size)
            assertEquals(1, server.httpPosts.size)
            assertNull(server.httpPosts.single().header("content-encoding"))
            val bodyJson = OpenAiJsonCodec.parseToJsonElement(server.httpPosts.single().body.decodeToString()).jsonObject
            assertEquals(JsonPrimitive(false), bodyJson["store"])
            assertFalse("previous_response_id" in bodyJson)
        } finally {
            server.close()
        }
    }

    test("mid-handshake external cancellation aborts handshake without degrading to SSE") {
        val handshakeEntered = CompletableDeferred<Unit>()
        val releaseHandshake = CountDownLatch(1)
        val server = LoopbackResponsesServer(
            handshakeBehaviorProvider = {
                handshakeEntered.complete(Unit)
                HandshakeBehavior.BlockUntil(releaseHandshake)
            },
        )
        try {
            val endpoint = OpenAiCompressionEndpoint.parseLoopbackHttp(server.baseUrl)
            OpenAiClient(
                config = OpenAiClientConfig(
                    baseUrl = server.baseUrl,
                    requestTimeoutMillis = 10_000L,
                    retry = noWsRetry,
                    responsesWebSocketEndpointOverrides = mapOf(endpoint to true),
                ),
            ).use { client ->
                client.openResponsesTurnSession().use { session ->
                    coroutineScope {
                        val job = async(Dispatchers.Default) {
                            session.createResponse(
                                model = OpenAiModelId("gpt-6.2-sol"),
                                input = listOf(userMessage("cancel-handshake")),
                                protocol = OpenAiResponsesProtocol.ChatGptOAuth,
                                target = ProviderTarget(server.baseUrl, SyntheticWsToken, SyntheticWsAccountId),
                            ).toList()
                        }
                        withTimeout(5.seconds) { handshakeEntered.await() }
                        job.cancel()
                        assertFailsWith<CancellationException> { job.await() }
                        assertFalse(session.isWebSocketDisabledForTurn)
                    }
                }
            }
            releaseHandshake.countDown()
            assertEquals(0, server.httpPosts.size)
            waitForCondition { server.activeSockets.get() == 0 }
        } finally {
            releaseHandshake.countDown()
            server.close()
        }
    }
}

private fun userMessage(text: String): ResponseItem.Message = ResponseItem.Message(
    role = MessageRole.User,
    content = listOf(ContentItem.InputText(text)),
)

private fun decompressZstd(bytes: ByteArray): ByteArray =
    ZstdInputStream(ByteArrayInputStream(bytes)).use { it.readAllBytes() }

private suspend fun waitForCondition(timeoutMillis: Long = 5_000L, predicate: () -> Boolean) {
    withTimeout(timeoutMillis) {
        while (!predicate()) {
            delay(15)
        }
    }
}

private class WsRecordingTransportObserver : OpenAiTransportObserver {
    val attempts = CopyOnWriteArrayList<OpenAiAttemptResult>()

    override fun start(request: OpenAiRequestShape): OpenAiCallObservation = object : OpenAiCallObservation {
        override fun startAttempt(number: Int): OpenAiAttemptObservation = object : OpenAiAttemptObservation {
            override fun stage(stage: OpenAiAttemptStage) = Unit
            override fun finish(result: OpenAiAttemptResult) {
                attempts += result
            }
        }

        override fun finish(outcome: OpenAiCallOutcome, usage: TokenUsage?) = Unit
    }
}

private data class FallbackCase(
    val label: String,
    val mode: HandshakeBehavior,
    val expectedReason: String,
    val requestTimeoutMillis: Long = 10_000L,
)

private sealed interface HandshakeBehavior {
    data object Accept : HandshakeBehavior
    data class HttpError(
        val status: Int,
        val body: String,
        val headers: Map<String, String> = emptyMap(),
    ) : HandshakeBehavior

    data object DropSocket : HandshakeBehavior
    data class Stall(val millis: Long) : HandshakeBehavior
    data class BlockUntil(val latch: CountDownLatch) : HandshakeBehavior
}

private class CapturedHttpRequest(
    val method: String,
    val path: String,
    val headers: Map<String, List<String>>,
    val body: ByteArray,
) {
    fun header(name: String): String? = headers[name.lowercase(Locale.ROOT)]?.firstOrNull()
}

private class CapturedWsFrame(
    val rsv1: Boolean,
    val rawWireBytes: ByteArray,
    val decodedUtf8Bytes: ByteArray,
) {
    val decodedText: String
        get() = decodedUtf8Bytes.decodeToString()
}

private class WsServerContext(
    val requestIndex: Int,
    private val socket: Socket,
    private val output: OutputStream,
) {
    fun sendText(text: String) {
        writeServerWsFrame(output, opcode = 0x1, payload = text.encodeToByteArray())
    }

    fun sendBinary(bytes: ByteArray) {
        writeServerWsFrame(output, opcode = 0x2, payload = bytes)
    }

    fun sendPing(bytes: ByteArray) {
        writeServerWsFrame(output, opcode = 0x9, payload = bytes)
    }

    fun dropSocket() {
        runCatching { socket.close() }
    }
}

private class LoopbackResponsesServer(
    private val acceptPerMessageDeflate: Boolean = true,
    private val handshakeResponseHeaders: Map<String, String> = emptyMap(),
    private val handshakeBehaviorProvider: () -> HandshakeBehavior = { HandshakeBehavior.Accept },
    private val onWsRequest: (WsServerContext, CapturedWsFrame) -> Unit = { ctx, _ ->
        ctx.sendText("""{"type":"response.completed","response":{"id":"resp_ws_${ctx.requestIndex}"}}""")
    },
) : AutoCloseable {
    private val serverSocket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val executor: ExecutorService = Executors.newCachedThreadPool()
    private val closed = AtomicBoolean(false)
    private val requestCounter = AtomicInteger(0)
    private val openSockets = CopyOnWriteArrayList<Socket>()

    val port: Int = serverSocket.localPort
    val baseUrl: String = "http://127.0.0.1:$port"
    val activeSockets = AtomicInteger(0)
    val wsHandshakes = CopyOnWriteArrayList<CapturedHttpRequest>()
    val wsFrames = CopyOnWriteArrayList<CapturedWsFrame>()
    val httpPosts = CopyOnWriteArrayList<CapturedHttpRequest>()

    init {
        executor.execute {
            while (!closed.get()) {
                val socket = try {
                    serverSocket.accept()
                } catch (_: Exception) {
                    break
                }
                openSockets += socket
                activeSockets.incrementAndGet()
                executor.execute {
                    handleConnection(socket)
                }
            }
        }
    }

    private fun handleConnection(socket: Socket) {
        try {
            socket.tcpNoDelay = true
            val input = socket.getInputStream()
            val output = socket.getOutputStream()
            while (!closed.get() && !socket.isClosed) {
                val req = readHttpRequest(input) ?: break
                val isUpgrade = req.method.equals("GET", ignoreCase = true) &&
                    req.header("upgrade")?.equals("websocket", ignoreCase = true) == true
                if (isUpgrade) {
                    wsHandshakes += req
                    handleWsUpgrade(socket, req, input, output)
                    break
                } else {
                    httpPosts += req
                    val sse = """data: {"type":"response.completed","response":{"id":"resp_sse_${httpPosts.size}"}}""" + "\n\n"
                    val bodyBytes = sse.encodeToByteArray()
                    val header = buildString {
                        append("HTTP/1.1 200 OK\r\n")
                        append("Content-Type: text/event-stream\r\n")
                        append("Content-Length: ${bodyBytes.size}\r\n")
                        append("Connection: close\r\n\r\n")
                    }
                    output.write(header.encodeToByteArray())
                    output.write(bodyBytes)
                    output.flush()
                    break
                }
            }
        } catch (_: Exception) {
            // Connection closed by peer or aborted during test.
        } finally {
            openSockets.remove(socket)
            runCatching { socket.close() }
            activeSockets.decrementAndGet()
        }
    }

    private fun handleWsUpgrade(
        socket: Socket,
        req: CapturedHttpRequest,
        input: InputStream,
        output: OutputStream,
    ) {
        when (val behavior = handshakeBehaviorProvider()) {
            HandshakeBehavior.DropSocket -> {
                runCatching { socket.close() }
                return
            }

            is HandshakeBehavior.Stall -> {
                Thread.sleep(behavior.millis)
                runCatching { socket.close() }
                return
            }

            is HandshakeBehavior.BlockUntil -> {
                behavior.latch.await(10, TimeUnit.SECONDS)
                runCatching { socket.close() }
                return
            }

            is HandshakeBehavior.HttpError -> {
                val bodyBytes = behavior.body.encodeToByteArray()
                val header = buildString {
                    append("HTTP/1.1 ${behavior.status} Error\r\n")
                    append("Content-Type: application/json\r\n")
                    append("Content-Length: ${bodyBytes.size}\r\n")
                    for ((k, v) in behavior.headers) {
                        append("$k: $v\r\n")
                    }
                    append("Connection: close\r\n\r\n")
                }
                output.write(header.encodeToByteArray())
                output.write(bodyBytes)
                output.flush()
                return
            }

            HandshakeBehavior.Accept -> {
                val key = req.header("sec-websocket-key") ?: return
                val accept = Base64.getEncoder().encodeToString(
                    MessageDigest.getInstance("SHA-1").digest((key.trim() + WsAcceptGuid).encodeToByteArray()),
                )
                val clientOfferedDeflate = req.header("sec-websocket-extensions")
                    .orEmpty()
                    .contains("permessage-deflate", ignoreCase = true)
                val negotiateDeflate = acceptPerMessageDeflate && clientOfferedDeflate
                val responseHeader = buildString {
                    append("HTTP/1.1 101 Switching Protocols\r\n")
                    append("Upgrade: websocket\r\n")
                    append("Connection: Upgrade\r\n")
                    append("Sec-WebSocket-Accept: $accept\r\n")
                    if (negotiateDeflate) {
                        append("Sec-WebSocket-Extensions: permessage-deflate\r\n")
                    }
                    for ((k, v) in handshakeResponseHeaders) {
                        append("$k: $v\r\n")
                    }
                    append("\r\n")
                }
                output.write(responseHeader.encodeToByteArray())
                output.flush()

                val inflater = Inflater(true)
                try {
                    while (!closed.get() && !socket.isClosed) {
                        val frame = readClientWsMessage(input, output, inflater, negotiateDeflate) ?: break
                        wsFrames += frame
                        val idx = requestCounter.incrementAndGet()
                        onWsRequest(WsServerContext(idx, socket, output), frame)
                    }
                } finally {
                    inflater.end()
                }
            }
        }
    }

    override fun close() {
        closed.set(true)
        runCatching { serverSocket.close() }
        for (socket in openSockets.toList()) {
            runCatching { socket.close() }
        }
        executor.shutdownNow()
    }
}

private class LoopbackHttpProxy(
    private val dropWebSocketUpgrades: Boolean = false,
) : AutoCloseable {
    private val serverSocket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val executor: ExecutorService = Executors.newCachedThreadPool()
    private val closed = AtomicBoolean(false)
    private val openSockets = CopyOnWriteArrayList<Socket>()

    val port: Int = serverSocket.localPort
    val proxiedRequests = AtomicInteger(0)

    init {
        executor.execute {
            while (!closed.get()) {
                val clientSocket = try {
                    serverSocket.accept()
                } catch (_: Exception) {
                    break
                }
                openSockets += clientSocket
                executor.execute { handleProxyClient(clientSocket) }
            }
        }
    }

    private fun handleProxyClient(clientSocket: Socket) {
        var upstreamSocket: Socket? = null
        try {
            val clientIn = clientSocket.getInputStream()
            val clientOut = clientSocket.getOutputStream()
            val headerBytes = readRawHttpHeaderBytes(clientIn) ?: return
            val headerText = headerBytes.decodeToString()
            val lines = headerText.split("\r\n")
            val requestLine = lines.firstOrNull()?.split(' ') ?: return
            if (requestLine.size < 3) return
            val method = requestLine[0]
            val target = requestLine[1]
            val version = requestLine[2]
            proxiedRequests.incrementAndGet()
            if (dropWebSocketUpgrades && headerText.contains("upgrade: websocket", ignoreCase = true)) {
                runCatching { clientSocket.close() }
                return
            }

            if (method.equals("CONNECT", ignoreCase = true)) {
                val host = target.substringBefore(':')
                val targetPort = target.substringAfter(':').toInt()
                val upstream = Socket(host, targetPort)
                upstreamSocket = upstream
                openSockets += upstream
                clientOut.write("HTTP/1.1 200 Connection Established\r\n\r\n".encodeToByteArray())
                clientOut.flush()
                relayBidirectional(clientSocket, upstream)
            } else {
                val uri = URI(target)
                val targetHost = uri.host ?: "127.0.0.1"
                val targetPort = if (uri.port > 0) uri.port else 80
                val rawPath = (uri.rawPath ?: "/").ifEmpty { "/" }
                val rewrittenTarget = if (uri.rawQuery != null) "$rawPath?${uri.rawQuery}" else rawPath
                val upstream = Socket(targetHost, targetPort)
                upstreamSocket = upstream
                openSockets += upstream
                val rewrittenHeaders = buildString {
                    append("$method $rewrittenTarget $version\r\n")
                    for (line in lines.drop(1)) {
                        if (line.isEmpty()) break
                        if (line.startsWith("Proxy-Connection:", ignoreCase = true)) continue
                        append(line).append("\r\n")
                    }
                    append("\r\n")
                }
                upstream.getOutputStream().write(rewrittenHeaders.encodeToByteArray())
                upstream.getOutputStream().flush()
                relayBidirectional(clientSocket, upstream)
            }
        } catch (_: Exception) {
            // Proxy connection closed.
        } finally {
            openSockets.remove(clientSocket)
            runCatching { clientSocket.close() }
            upstreamSocket?.let {
                openSockets.remove(it)
                runCatching { it.close() }
            }
        }
    }

    private fun relayBidirectional(a: Socket, b: Socket) {
        val done = CountDownLatch(1)
        val pumpBtoA = executor.submit {
            try {
                copyBytes(b.getInputStream(), a.getOutputStream())
            } catch (_: Exception) {
                // ignore
            } finally {
                runCatching { a.shutdownOutput() }
                done.countDown()
            }
        }
        try {
            copyBytes(a.getInputStream(), b.getOutputStream())
        } catch (_: Exception) {
            // ignore
        } finally {
            runCatching { b.shutdownOutput() }
            done.await(500, TimeUnit.MILLISECONDS)
            runCatching { b.close() }
            pumpBtoA.cancel(true)
        }
    }

    private fun copyBytes(input: InputStream, output: OutputStream) {
        val buf = ByteArray(8192)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            output.write(buf, 0, n)
            output.flush()
        }
    }

    override fun close() {
        closed.set(true)
        runCatching { serverSocket.close() }
        for (socket in openSockets.toList()) {
            runCatching { socket.close() }
        }
        executor.shutdownNow()
    }
}

private fun readRawHttpHeaderBytes(input: InputStream): ByteArray? {
    val out = ByteArrayOutputStream()
    var b3 = -1
    var b2 = -1
    var b1 = -1
    while (true) {
        val b = input.read()
        if (b < 0) return null
        out.write(b)
        if (b3 == '\r'.code && b2 == '\n'.code && b1 == '\r'.code && b == '\n'.code) {
            return out.toByteArray()
        }
        b3 = b2
        b2 = b1
        b1 = b
    }
}

private fun readHttpRequest(input: InputStream): CapturedHttpRequest? {
    val headerBytes = readRawHttpHeaderBytes(input) ?: return null
    val lines = headerBytes.decodeToString().split("\r\n")
    val requestParts = lines.firstOrNull()?.split(' ') ?: return null
    if (requestParts.size < 2) return null
    val method = requestParts[0]
    val path = requestParts[1]
    val headers = linkedMapOf<String, MutableList<String>>()
    for (line in lines.drop(1)) {
        if (line.isEmpty()) break
        val sep = line.indexOf(':')
        if (sep <= 0) continue
        val key = line.substring(0, sep).trim().lowercase(Locale.ROOT)
        val value = line.substring(sep + 1).trim()
        headers.getOrPut(key) { mutableListOf() }.add(value)
    }
    val transferEncoding = headers["transfer-encoding"]?.joinToString(",").orEmpty()
    val body = when {
        transferEncoding.contains("chunked", ignoreCase = true) -> readChunkedBody(input)
        else -> {
            val length = headers["content-length"]?.firstOrNull()?.toIntOrNull() ?: 0
            if (length > 0) readExactBytes(input, length) else ByteArray(0)
        }
    }
    return CapturedHttpRequest(method = method, path = path, headers = headers, body = body)
}

private fun readChunkedBody(input: InputStream): ByteArray {
    val out = ByteArrayOutputStream()
    while (true) {
        val lineBuf = ByteArrayOutputStream()
        var prev = -1
        while (true) {
            val b = input.read()
            if (b < 0) return out.toByteArray()
            if (prev == '\r'.code && b == '\n'.code) break
            if (prev != -1) lineBuf.write(prev)
            prev = b
        }
        val sizeHex = lineBuf.toByteArray().decodeToString().substringBefore(';').trim()
        val size = sizeHex.toIntOrNull(16) ?: 0
        if (size == 0) {
            // Drain trailing CRLF
            input.read()
            input.read()
            return out.toByteArray()
        }
        out.write(readExactBytes(input, size))
        // Drain chunk CRLF
        input.read()
        input.read()
    }
}

private fun readExactBytes(input: InputStream, count: Int): ByteArray {
    val buf = ByteArray(count)
    var offset = 0
    while (offset < count) {
        val n = input.read(buf, offset, count - offset)
        if (n < 0) break
        offset += n
    }
    return if (offset == count) buf else buf.copyOf(offset)
}

private fun readClientWsMessage(
    input: InputStream,
    output: OutputStream,
    inflater: Inflater,
    perMessageDeflateNegotiated: Boolean,
): CapturedWsFrame? {
    val assembled = ByteArrayOutputStream()
    var firstRsv1 = false
    var started = false
    while (true) {
        val b0 = input.read()
        if (b0 < 0) return null
        val b1 = input.read()
        if (b1 < 0) return null
        val fin = (b0 and 0x80) != 0
        val rsv1 = (b0 and 0x40) != 0
        val opcode = b0 and 0x0F
        val masked = (b1 and 0x80) != 0
        val len7 = b1 and 0x7F
        val payloadLen: Long = when {
            len7 <= 125 -> len7.toLong()
            len7 == 126 -> {
                val hi = input.read()
                val lo = input.read()
                if (hi < 0 || lo < 0) return null
                ((hi shl 8) or lo).toLong()
            }
            else -> {
                var value = 0L
                repeat(8) {
                    val b = input.read()
                    if (b < 0) return null
                    value = (value shl 8) or (b.toLong() and 0xFFL)
                }
                value
            }
        }
        val maskKey = if (masked) readExactBytes(input, 4) else null
        val payload = readExactBytes(input, payloadLen.toInt())
        if (maskKey != null) {
            for (i in payload.indices) {
                payload[i] = (payload[i].toInt() xor maskKey[i % 4].toInt()).toByte()
            }
        }

        when (opcode) {
            0x8 -> {
                // Close control frame: reply Close cleanly and stop reading.
                runCatching { writeServerWsFrame(output, opcode = 0x8, payload = byteArrayOf(0x03, 0xE8.toByte())) }
                return null
            }

            0x9 -> {
                // Ping -> Pong
                runCatching { writeServerWsFrame(output, opcode = 0xA, payload = payload) }
            }

            0xA -> {
                // Pong -> ignore
            }

            else -> {
                if (!started) {
                    started = true
                    firstRsv1 = rsv1
                }
                assembled.write(payload)
                if (fin) {
                    val rawWire = assembled.toByteArray()
                    val decoded = if (firstRsv1 && perMessageDeflateNegotiated) {
                        inflateRfc7692(inflater, rawWire)
                    } else {
                        rawWire
                    }
                    return CapturedWsFrame(
                        rsv1 = firstRsv1,
                        rawWireBytes = rawWire,
                        decodedUtf8Bytes = decoded,
                    )
                }
            }
        }
    }
}

private fun inflateRfc7692(inflater: Inflater, compressed: ByteArray): ByteArray {
    val withTrailer = ByteArray(compressed.size + 4)
    compressed.copyInto(withTrailer)
    withTrailer[compressed.size] = 0x00
    withTrailer[compressed.size + 1] = 0x00
    withTrailer[compressed.size + 2] = 0xFF.toByte()
    withTrailer[compressed.size + 3] = 0xFF.toByte()
    inflater.setInput(withTrailer)
    val out = ByteArrayOutputStream()
    val buf = ByteArray(4096)
    while (!inflater.needsInput()) {
        val count = inflater.inflate(buf)
        if (count > 0) {
            out.write(buf, 0, count)
        } else if (inflater.finished() || inflater.needsDictionary()) {
            break
        } else {
            break
        }
    }
    return out.toByteArray()
}

private fun writeServerWsFrame(output: OutputStream, opcode: Int, payload: ByteArray) {
    synchronized(output) {
        output.write(0x80 or (opcode and 0x0F))
        val len = payload.size
        when {
            len <= 125 -> output.write(len)
            len <= 65535 -> {
                output.write(126)
                output.write((len ushr 8) and 0xFF)
                output.write(len and 0xFF)
            }
            else -> {
                output.write(127)
                val len64 = len.toLong()
                for (shift in 56 downTo 0 step 8) {
                    output.write(((len64 ushr shift) and 0xFFL).toInt())
                }
            }
        }
        output.write(payload)
        output.flush()
    }
}
