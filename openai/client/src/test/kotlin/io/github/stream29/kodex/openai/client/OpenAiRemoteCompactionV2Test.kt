package io.github.stream29.kodex.openai.client

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.openai.OpenAiFailureReason
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponseItemId
import io.github.stream29.kodex.openai.ResponsesApiRequest
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.TokenUsage
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.sse.SSEClientException
import io.ktor.client.request.url
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

val openAiRemoteCompactionV2Test by testSuite {
    test("remote compaction v2 requires one output before completed") {
        val compaction = ResponseItem.Compaction(encryptedContent = "compact")

        val response = flowOf(
            RemoteCompactionStreamEvent.ResponseEvent(
                ResponsesStreamEvent.OutputItemDone(outputIndex = 0, item = compaction),
            ),
            RemoteCompactionStreamEvent.ResponseEvent(
                ResponsesStreamEvent.Completed(Response(id = "response")),
            ),
        ).collectRemoteCompactionV2Response()

        assertEquals(compaction, response.compactionOutput)
        assertEquals("response", response.completedResponse?.id)
    }

    test("remote compaction v2 stops collecting after completed") {
        val compaction = ResponseItem.Compaction(encryptedContent = "compact")
        val response = flow {
            emit(
                RemoteCompactionStreamEvent.ResponseEvent(
                    ResponsesStreamEvent.OutputItemDone(outputIndex = 0, item = compaction),
                ),
            )
            emit(
                RemoteCompactionStreamEvent.ResponseEvent(
                    ResponsesStreamEvent.Completed(Response(id = "response")),
                ),
            )
            error("The stream was read after response.completed.")
        }.collectRemoteCompactionV2Response()

        assertEquals(compaction, response.compactionOutput)
    }

    test("remote compaction v2 retries when the stream ends before completed") {
        val compaction = ResponseItem.Compaction(encryptedContent = "compact")
        var attempts = 0

        val response = retryOpenAiStreamingTransport(
            OpenAiClientRetryConfig(
                maxRetries = 1,
                baseDelayMillis = 1,
                maxDelayMillis = 1,
                randomizationMillis = 0,
            ),
        ) {
            attempts += 1
            if (attempts == 1) {
                flowOf<RemoteCompactionStreamEvent>().collectRemoteCompactionV2Response()
            } else {
                flowOf(
                    RemoteCompactionStreamEvent.ResponseEvent(
                        ResponsesStreamEvent.OutputItemDone(outputIndex = 0, item = compaction),
                    ),
                    RemoteCompactionStreamEvent.ResponseEvent(
                        ResponsesStreamEvent.Completed(Response(id = "response")),
                    ),
                ).collectRemoteCompactionV2Response()
            }
        }

        assertEquals(2, attempts)
        assertEquals(compaction, response.compactionOutput)
    }

    test("done after output is still an incomplete stream") {
        val compaction = ResponseItem.Compaction(encryptedContent = "compact")

        assertFailsWith<OpenAiRemoteCompactionV2StreamIncompleteException> {
            flowOf(
                RemoteCompactionStreamEvent.ResponseEvent(
                    ResponsesStreamEvent.OutputItemDone(outputIndex = 0, item = compaction),
                ),
                RemoteCompactionStreamEvent.Done,
            ).collectRemoteCompactionV2Response()
        }
    }

    test("multiple compaction outputs before completed are a protocol error") {
        val compaction = ResponseItem.Compaction(encryptedContent = "compact")

        assertFailsWith<OpenAiRemoteCompactionV2ProtocolException> {
            flowOf(
                RemoteCompactionStreamEvent.ResponseEvent(
                    ResponsesStreamEvent.OutputItemDone(outputIndex = 0, item = compaction),
                ),
                RemoteCompactionStreamEvent.ResponseEvent(
                    ResponsesStreamEvent.OutputItemDone(outputIndex = 1, item = compaction),
                ),
                RemoteCompactionStreamEvent.ResponseEvent(
                    ResponsesStreamEvent.Completed(Response(id = "response")),
                ),
            ).collectRemoteCompactionV2Response()
        }
    }

    test("completed without a compaction output is a protocol error") {
        assertFailsWith<OpenAiRemoteCompactionV2ProtocolException> {
            flowOf(
                RemoteCompactionStreamEvent.ResponseEvent(
                    ResponsesStreamEvent.Completed(Response(id = "response")),
                ),
            ).collectRemoteCompactionV2Response()
        }
    }

    test("failed and incomplete response events are retryable") {
        assertFailsWith<OpenAiRemoteCompactionV2StreamFailureException> {
            flowOf(
                RemoteCompactionStreamEvent.ResponseEvent(
                    ResponsesStreamEvent.Failed(
                        response = io.github.stream29.kodex.openai.FailedResponse(),
                    ),
                ),
            ).collectRemoteCompactionV2Response()
        }
        assertFailsWith<OpenAiRemoteCompactionV2StreamFailureException> {
            flowOf(
                RemoteCompactionStreamEvent.ResponseEvent(
                    ResponsesStreamEvent.Incomplete(
                        response = io.github.stream29.kodex.openai.IncompleteResponse(),
                    ),
                ),
            ).collectRemoteCompactionV2Response()
        }
    }

    test("cancellation is not retried") {
        var attempts = 0

        assertFailsWith<CancellationException> {
            retryOpenAiStreamingTransport(
                OpenAiClientRetryConfig(
                    maxRetries = 4,
                    baseDelayMillis = 1,
                    maxDelayMillis = 1,
                    randomizationMillis = 0,
                ),
            ) {
                attempts += 1
                throw CancellationException("cancelled")
            }
        }

        assertEquals(1, attempts)
    }

    test("SSE transport failures wrapped by Ktor remain retryable") {
        val failure = SSEClientException(cause = IOException("socket closed"))

        assertTrue(failure.isRetryableOpenAiTransportException(noRetryConfig().copy(retryTransport = true)))
    }

    test("wrapped SSE cancellation remains cancellation and is not retried") {
        var attempts = 0
        assertFailsWith<CancellationException> {
            retryOpenAiStreamingTransport(noRetryConfig().copy(maxRetries = 2)) {
                attempts++
                throw SSEClientException(cause = CancellationException("cancelled"))
            }
        }
        assertEquals(1, attempts)
    }

    test("compaction retry budget allows two retries") {
        var attempts = 0

        assertFailsWith<OpenAiRemoteCompactionV2StreamIncompleteException> {
            retryOpenAiStreamingTransportWithBudget(
                retry = noRetryConfig().copy(maxRetries = 2),
            ) {
                attempts += 1
                throw OpenAiRemoteCompactionV2StreamIncompleteException()
            }
        }

        assertEquals(3, attempts)
    }

    test("code4ai raw SSE fixture with keep-alive, missing output_tokens, and trailing Outbound.EmptyResponse succeeds with zero retries") {
        val rawSse = listOf(
            """event: response.output_text.delta
data: {"type":"response.output_text.delta","item_id":"SSE-Keep-Alive","output_index":0,"content_index":0,"delta":"","SSE-Keep-Alive":true}""",
            """event: response.compaction.compacting
data: {"type":"response.compaction.compacting","response_id":"resp_code4ai_compact_1"}""",
            """event: response.output_item.done
data: {"type":"response.output_item.done","output_index":0,"item":{"type":"compaction","id":"cmp_code4ai_1","encrypted_content":"gAAAAAB_code4ai_ciphertext"}}""",
            """event: response.completed
data: {"type":"response.completed","response":{"id":"resp_code4ai_compact_1","status":"completed","output":[{"type":"compaction","id":"cmp_code4ai_1","encrypted_content":"gAAAAAB_code4ai_ciphertext"}],"usage":{"input_tokens":1234,"total_tokens":1234}}}""",
            """event: error
data: {"type":"error","code":"Outbound.EmptyResponse","message":"empty response output_text"}""",
        ).joinToString(separator = "\n\n", postfix = "\n\n")

        var attempts = 0
        val attemptResults = mutableListOf<OpenAiAttemptResult>()
        var callOutcome: OpenAiCallOutcome? = null
        var callUsage: TokenUsage? = null
        val observer = OpenAiTransportObserver {
            object : OpenAiCallObservation {
                override fun startAttempt(number: Int): OpenAiAttemptObservation = object : OpenAiAttemptObservation {
                    override fun stage(stage: OpenAiAttemptStage) = Unit
                    override fun finish(result: OpenAiAttemptResult) {
                        attemptResults += result
                    }
                }

                override fun finish(outcome: OpenAiCallOutcome, usage: TokenUsage?) {
                    callOutcome = outcome
                    callUsage = usage
                }
            }
        }
        val retry = OpenAiClientRetryConfig(maxRetries = 2, baseDelayMillis = 1, maxDelayMillis = 1, randomizationMillis = 0)
        val request = ResponsesApiRequest(
            model = OpenAiModelId("gpt-6.2-sol"),
            input = listOf(ResponseItem.CompactionTrigger),
        )
        val target = ProviderTarget(baseUrl = "https://code4ai.top/v1", bearerToken = "sk-test-token")
        val observed = observer.begin(request, target, OpenAiOperation.Compaction, hasTurnState = false)

        HttpClient(SseMockEngine {
            attempts += 1
            respond(
                content = rawSse,
                status = HttpStatusCode.OK,
                headers = headersOf(
                    HttpHeaders.ContentType to listOf("text/event-stream"),
                    "x-request-id" to listOf("req_code4ai_1"),
                ),
            )
        }) {
            configureOpenAiClient(OpenAiClientConfig(retry = retry))
        }.use { client ->
            var finalFailure: Throwable? = null
            val response = try {
                retryOpenAiStreamingTransportWithBudget(retry) { budget ->
                    var attemptFailure: Throwable? = null
                    try {
                        client.streamRemoteCompactionEvents(
                            budget = budget,
                            socketTimeoutMillis = 10_000,
                            observed = observed,
                        ) {
                            url("https://code4ai.top/v1/responses")
                        }.collectRemoteCompactionV2Response()
                    } catch (failure: Throwable) {
                        attemptFailure = failure
                        throw failure
                    } finally {
                        observed.endAttempt(attemptFailure, budget.text)
                    }
                }
            } catch (failure: Throwable) {
                finalFailure = failure
                throw failure
            } finally {
                observed.finish(finalFailure)
            }

            assertEquals(ResponseItemId("cmp_code4ai_1"), response.compactionOutput.id)
            assertEquals("gAAAAAB_code4ai_ciphertext", response.compactionOutput.encryptedContent)
            assertEquals("resp_code4ai_compact_1", response.completedResponse?.id)
            assertNull(response.completedResponse?.usage)
        }

        assertEquals(1, attempts)
        assertEquals(OpenAiCallOutcome.Success, callOutcome)
        assertNull(callUsage)
        assertEquals(1, attemptResults.size)
        assertEquals(OpenAiCallOutcome.Success, attemptResults.single().outcome)
        assertEquals(200, attemptResults.single().status)
    }

    test("invalid_encrypted_content in compaction stream fails immediately without retrying") {
        val rawSse = """data: {"type":"response.failed","response":{"id":"resp_bad_cipher","error":{"type":"invalid_request_error","code":"invalid_encrypted_content","message":"The encrypted content could not be verified."}}}""" + "\n\n"
        var attempts = 0
        val retry = OpenAiClientRetryConfig(maxRetries = 3, baseDelayMillis = 1, maxDelayMillis = 1, randomizationMillis = 0)
        HttpClient(SseMockEngine {
            attempts += 1
            respond(
                content = rawSse,
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType to listOf("text/event-stream")),
            )
        }) {
            configureOpenAiClient(OpenAiClientConfig(retry = retry))
        }.use { client ->
            val failure = assertFailsWith<OpenAiRemoteCompactionV2StreamFailureException> {
                retryOpenAiStreamingTransportWithBudget(retry) { budget ->
                    client.streamRemoteCompactionEvents(
                        budget = budget,
                        socketTimeoutMillis = 10_000,
                    ) {
                        url("https://example.test/responses")
                    }.collectRemoteCompactionV2Response()
                }
            }
            assertEquals(0, failure.retries)
            assertEquals(OpenAiFailureReason.InvalidEncryptedContent, failure.failureDiagnostic?.reason)
            assertEquals("invalid_encrypted_content", failure.failureDiagnostic?.errorCode)
        }
        assertEquals(1, attempts)
    }

}

private fun noRetryConfig(): OpenAiClientRetryConfig = OpenAiClientRetryConfig(
    maxRetries = 0,
)
