@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.openai.client

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.openai.OpenAiFailureReason
import io.github.stream29.kodex.openai.OpenAiFailureTermination
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiResponsesProtocol
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.client.contract.ObservedResponseEvent
import io.github.stream29.kodex.openai.client.contract.OpenAiRetryAfter
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.request.HttpRequestPipeline
import io.ktor.client.request.url
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.net.SocketException
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLHandshakeException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private val streamModel = OpenAiModelId("test-model")
private val streamTarget = ProviderTarget(
    "https://chatgpt.com/backend-api/codex", "test-token", protocol = OpenAiResponsesProtocol.ChatGptOAuth,
)

val openAiStreamingIdleAndFailureChannelTest by testSuite {
    test("200s progress intervals outlive all total timeouts, and a silent terminal tail is retired") {
        runTest {
            val events = flow {
                repeat(6) {
                    delay(200_000)
                    emit(ObservedResponseEvent(ResponsesStreamEvent.InProgress(Response("r"))))
                }
                emit(ObservedResponseEvent(ResponsesStreamEvent.Completed(Response("r"))))
                awaitCancellation()
            }.withSseIdleTimeout(DefaultSseIdleTimeoutMillis, clock = testScheduler.timeSource).toList()
            assertEquals(1_200_000L, testScheduler.currentTime)
            assertEquals(7, events.size)
            assertIs<ResponsesStreamEvent.Completed>(events.last().event)
        }
    }

    test("control frames do not renew silence and downstream work consumes none of it") {
        runTest {
            val stream = flow {
                delay(200_000)
                emit(ObservedResponseEvent(ResponsesStreamEvent.Created(Response("r"))))
                delay(100_000)
                emit(ObservedResponseEvent(ResponsesStreamEvent.Metadata()))
                delay(100_000)
                emit(ObservedResponseEvent(ResponsesStreamEvent.Other(JsonPrimitive("keep-alive"))))
                awaitCancellation()
            }
            assertFailsWith<OpenAiSseIdleTimeoutException> {
                stream.withSseIdleTimeout(DefaultSseIdleTimeoutMillis, clock = testScheduler.timeSource).collect {
                    if (it.event is ResponsesStreamEvent.Other) delay(300_000)
                }
            }
            assertEquals(740_000L, testScheduler.currentTime)
        }
    }

    test("SSE silence before headers throws one structured idle failure") {
        runTest {
            HttpClient(OkHttp) { configureOpenAiClient(OpenAiClientConfig()) }.use { client ->
                client.requestPipeline.intercept(HttpRequestPipeline.Before) { awaitCancellation() }
                val failure = assertFailsWith<OpenAiRetryableStreamException> {
                    client.streamObservedResponseEvents(
                        socketTimeoutMillis = 600_000L,
                        retry = OpenAiClientRetryConfig(),
                        clock = testScheduler.timeSource,
                        onResponseHeaders = { error("Unexpected headers") },
                    ) { url("https://example.invalid/responses") }.collect()
                }
                assertIs<OpenAiSseIdleTimeoutException>(failure.cause)
                assertEquals(OpenAiFailureTermination.TransportError, failure.diagnostic.termination)
                assertEquals(240_000L, testScheduler.currentTime)
            }
        }
    }

    for (scenario in listOf("handshake", "broken pipe", "429", "503")) {
        test("ordinary SSE $scenario issues a single call with the configured socket floor") {
            val calls = AtomicInteger()
            val readTimeout = AtomicInteger()
            val trace = ResponsesRequestTrace("test")
            OpenAiClient(
                config = OpenAiClientConfig(sseIdleTimeoutMillis = 300_000L, sseSocketTimeoutMillis = 50_000L),
                transportObserver = null,
                zstdSupport = ProcessOpenAiZstdSupport,
                configureOkHttp = {
                    addInterceptor { chain ->
                        calls.incrementAndGet()
                        readTimeout.set(chain.readTimeoutMillis())
                        when (scenario) {
                            "handshake" -> throw SSLHandshakeException("handshake failed")
                            "broken pipe" -> throw SocketException("Broken pipe")
                            else -> testResponse(chain.request(), scenario.toInt())
                        }
                    }
                },
            ).use { client ->
                val failure = assertFailsWith<OpenAiRetryableStreamException> {
                    withContext(Dispatchers.Default + trace) {
                        client.createResponse(
                            streamModel, emptyList(), target = streamTarget,
                            onResponseHeaders = { error("Rejected requests have no accepted headers") },
                        ).collect()
                    }
                }
                val status = scenario.toIntOrNull()
                assertEquals(status, failure.diagnostic.httpStatus)
                if (status == null) {
                    assertEquals(OpenAiFailureTermination.TransportError, failure.diagnostic.termination)
                    assertTrue(failure.diagnostic.errorMessage.orEmpty().contains(scenario, ignoreCase = true))
                } else {
                    assertEquals(OpenAiFailureTermination.HttpError, failure.diagnostic.termination)
                    assertEquals(OpenAiRetryAfter.Delay(7.seconds), failure.retryAfter)
                    assertIs<OpenAiHttpStreamException>(failure.cause)
                }
                assertEquals(1, calls.get())
                assertEquals(300_000, readTimeout.get())
                assertEquals(1, trace.snapshot().size)
            }
        }
    }

    test("SSE HTTP 400 upstream_error wraps into OpenAiRetryableStreamException when retryServerErrors is enabled") {
        for (body in listOf(
            """{"error":{"code":"upstream_error","type":"upstream_error","message":"upstream_error"}}""",
            """{"error":{"code":"upstream_error","message":"gateway failed"}}""",
            """{"error":{"type":"upstream_error","message":"gateway failed"}}""",
        )) {
            val calls = AtomicInteger()
            OpenAiClient(
                config = OpenAiClientConfig(retry = OpenAiClientRetryConfig(retryServerErrors = true)),
                transportObserver = null,
                zstdSupport = ProcessOpenAiZstdSupport,
                configureOkHttp = {
                    addInterceptor { chain ->
                        calls.incrementAndGet()
                        testResponse(chain.request(), 400, body)
                    }
                },
            ).use { client ->
                val failure = assertFailsWith<OpenAiRetryableStreamException>(body) {
                    withContext(Dispatchers.Default) {
                        client.createResponse(
                            streamModel, emptyList(), target = streamTarget,
                            onResponseHeaders = { error("Rejected requests have no accepted headers") },
                        ).collect()
                    }
                }
                assertEquals(OpenAiFailureTermination.HttpError, failure.diagnostic.termination, body)
                assertEquals(400, failure.diagnostic.httpStatus, body)
                assertEquals(OpenAiFailureReason.ServerError, failure.diagnostic.reason, body)
                assertTrue(
                    failure.diagnostic.errorCode == "upstream_error" || failure.diagnostic.errorType == "upstream_error",
                    body,
                )
                assertEquals(OpenAiRetryAfter.Delay(7.seconds), failure.retryAfter, body)
                assertIs<OpenAiHttpStreamException>(failure.cause, body)
                assertEquals(1, calls.get(), body)
            }
        }
    }

    test("SSE HTTP 400 upstream_error stays non-retryable when retryServerErrors is disabled") {
        val calls = AtomicInteger()
        OpenAiClient(
            config = OpenAiClientConfig(retry = OpenAiClientRetryConfig(retryServerErrors = false)),
            transportObserver = null,
            zstdSupport = ProcessOpenAiZstdSupport,
            configureOkHttp = {
                addInterceptor { chain ->
                    calls.incrementAndGet()
                    testResponse(
                        chain.request(),
                        400,
                        """{"error":{"code":"upstream_error","type":"upstream_error","message":"upstream_error"}}""",
                    )
                }
            },
        ).use { client ->
            val failure = assertFailsWith<OpenAiHttpStreamException> {
                withContext(Dispatchers.Default) {
                    client.createResponse(
                        streamModel, emptyList(), target = streamTarget,
                        onResponseHeaders = { error("Rejected requests have no accepted headers") },
                    ).collect()
                }
            }
            assertEquals(400, failure.status)
            assertEquals(OpenAiFailureReason.ServerError, failure.failureDiagnostic?.reason)
            assertEquals("upstream_error", failure.failureDiagnostic?.errorCode)
            assertEquals("upstream_error", failure.failureDiagnostic?.errorType)
            assertEquals(1, calls.get())
        }
    }

    test("SSE HTTP 400 non-upstream errors and bodyLimitExceeded stay non-retryable") {
        val oversizedUpstreamBody =
            """{"error":{"code":"upstream_error","type":"upstream_error","message":"${"a".repeat(MaxOpenAiErrorBodyBytes.toInt() + 64)}"}}"""
        for ((label, body, expectBodyLimitExceeded) in listOf(
            Triple(
                "invalid_request_error",
                """{"error":{"code":"invalid_request_error","type":"invalid_request_error","message":"bad request"}}""",
                false,
            ),
            Triple(
                "unknown_error",
                """{"error":{"code":"unknown_error","type":"unknown_error","message":"unknown"}}""",
                false,
            ),
            Triple("empty_body", "", false),
            Triple("body_limit_exceeded", oversizedUpstreamBody, true),
            Triple("message_only_upstream_error", """{"error":{"message":"upstream_error"}}""", false),
        )) {
            val calls = AtomicInteger()
            OpenAiClient(
                config = OpenAiClientConfig(retry = OpenAiClientRetryConfig(retryServerErrors = true)),
                transportObserver = null,
                zstdSupport = ProcessOpenAiZstdSupport,
                configureOkHttp = {
                    addInterceptor { chain ->
                        calls.incrementAndGet()
                        testResponse(chain.request(), 400, body)
                    }
                },
            ).use { client ->
                val failure = assertFailsWith<OpenAiHttpStreamException>(label) {
                    withContext(Dispatchers.Default) {
                        client.createResponse(
                            streamModel, emptyList(), target = streamTarget,
                            onResponseHeaders = { error("Rejected requests have no accepted headers") },
                        ).collect()
                    }
                }
                assertEquals(400, failure.status, label)
                assertEquals(expectBodyLimitExceeded, failure.bodyLimitExceeded, label)
                assertEquals(1, calls.get(), label)
            }
        }
    }

    for (reason in listOf(
        "429", "closed_before_terminal", "transport_failure_after_send", "idle_timeout",
        "malformed_json", "unexpected_binary_frame",
    )) {
        test("WebSocket v2 classifies $reason and never replays a frame") {
            runTest {
                val transport = ScriptedSocketFactory(reason)
                OpenAiClient(
                    config = OpenAiClientConfig(), transportObserver = null,
                    zstdSupport = ProcessOpenAiZstdSupport, clock = testScheduler.timeSource,
                ).use { client ->
                    OpenAiResponsesTurnSessionImpl(client, transport) {}.use { session ->
                        var headers = 0
                        val stream = session.createResponse(
                            streamModel, emptyList(), target = streamTarget, protocol = streamTarget.protocol,
                            onResponseHeaders = { headers++ },
                        )
                        if (reason == "malformed_json" || reason == "unexpected_binary_frame") {
                            val failure = assertFailsWith<OpenAiWebSocketUnknownOutcomeException> { stream.collect() }
                            assertEquals(reason, failure.reason)
                        } else {
                            val failure = assertFailsWith<OpenAiRetryableStreamException> { stream.collect() }
                            val diagnostic = failure.diagnostic
                            if (reason == "429") {
                                assertEquals(429, diagnostic.httpStatus)
                                assertEquals(OpenAiRetryAfter.Delay(7.seconds), failure.retryAfter)
                            } else {
                                assertEquals(101, diagnostic.httpStatus)
                                assertEquals("oai-test", diagnostic.requestId)
                                assertEquals("oai-test", diagnostic.oaiRequestId)
                                assertEquals("ray-test", diagnostic.cfRay)
                                assertEquals("r", diagnostic.responseId)
                                assertTrue(reason in diagnostic.errorMessage.orEmpty())
                                assertEquals(
                                    if (reason == "closed_before_terminal") OpenAiFailureTermination.MissingTerminal
                                    else OpenAiFailureTermination.TransportError,
                                    diagnostic.termination,
                                )
                                if (reason == "idle_timeout") {
                                    assertIs<OpenAiSseIdleTimeoutException>(failure.cause)
                                    assertEquals(240_000L, testScheduler.currentTime)
                                }
                            }
                        }
                        assertEquals(1, transport.handshakes)
                        assertEquals(if (reason == "429") 0 else 1, transport.sends)
                        assertEquals(transport.sends, headers)
                        assertFalse(session.isConnectionOpen)
                        if (reason != "429") assertTrue(transport.cancelled)
                    }
                }
            }
        }
    }
}

private fun testResponse(
    request: Request,
    code: Int,
    body: String = """{"error":{"message":"busy"}}""",
): okhttp3.Response = okhttp3.Response.Builder()
    .request(request)
    .protocol(Protocol.HTTP_1_1)
    .code(code)
    .message("fixture")
    .header("Content-Type", "application/json")
    .header("Retry-After", "7")
    .header("x-oai-request-id", "oai-test")
    .header("cf-ray", "ray-test")
    .body(body.toResponseBody())
    .build()

private class ScriptedSocketFactory(private val reason: String) : WebSocket.Factory {
    var handshakes = 0
    var sends = 0
    var cancelled = false

    override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
        handshakes++
        val socket = object : WebSocket {
            override fun request() = request
            override fun queueSize() = 0L
            override fun close(code: Int, reason: String?) = true
            override fun cancel() { cancelled = true }
            override fun send(bytes: ByteString): Boolean = error("Expected a text request")
            override fun send(text: String): Boolean {
                sends++
                listener.onMessage(this, """{"type":"response.created","response":{"id":"r"}}""")
                when (reason) {
                    "closed_before_terminal" -> listener.onClosed(this, 1000, "")
                    "transport_failure_after_send" -> listener.onFailure(this, SocketException("Broken pipe"), null)
                    "malformed_json" -> listener.onMessage(this, "{")
                    "unexpected_binary_frame" -> listener.onMessage(this, ByteString.EMPTY)
                    "idle_timeout" -> Unit
                    else -> error("Unexpected send")
                }
                return true
            }
        }
        if (reason == "429") listener.onFailure(socket, SocketException("upgrade"), testResponse(request, 429))
        else listener.onOpen(socket, testResponse(request, 101))
        return socket
    }
}
