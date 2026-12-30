package io.github.stream29.kodex.provider.llm.responses

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.openai.client.OpenAiWebSocketUnknownOutcomeException
import io.github.stream29.kodex.openai.client.toFailureDiagnostic
import io.github.stream29.kodex.openai.client.contract.*
import io.github.stream29.kodex.provider.llm.*
import io.github.stream29.kodex.provider.llm.openai.*
import kotlin.test.*
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

val responsesLlmProviderRetryTest by testSuite {
    test("incremental rejection concerns only the dispatched delta; HTTP fallback uses the full request") {
        val native = ResponseItem.Compaction(encryptedContent = "native")
        val reasoning = ResponseItem.Reasoning(encryptedContent = "reasoning")
        val text = ResponseItem.Message(role = MessageRole.User, content = listOf(ContentItem.InputText("input")))
        val full = ResponsesApiRequest(model = OpenAiModelId("model"), input = listOf(native, reasoning, text))
        val incremental = OpenAiResponsesDispatch(
            OpenAiResponsesTransport.WebSocketV2, OpenAiResponsesRequestMode.Incremental, 1L, full, true,
        )
        val delta = OpenAiResponsesWireSelection.Incremental("id", listOf(text))
        assertFalse(incremental.sentPrivateInput(delta))
        assertFalse(incremental.sentPrivateInput(OpenAiResponsesWireSelection.Full))
        assertTrue(incremental.sentPrivateInput(delta.copy(deltaInput = listOf(reasoning, text))))
        val fallback = OpenAiResponsesDispatch(
            OpenAiResponsesTransport.HttpSse, OpenAiResponsesRequestMode.Full, null, full, false,
        )
        assertTrue(fallback.sentPrivateInput(delta))
    }

    test("the first retry honors a 429 Retry-After above the jitter range") {
        val failure = ResponsesAttemptFailure(OpenAiFailureDiagnostic(OpenAiFailureTermination.HttpError, 429),
            mayResample = true, retryAfter = OpenAiRetryAfter.Delay(7.seconds))
        val retry = assertNotNull(failure.nextRetry(0))
        assertEquals(1, retry.attempt)
        assertEquals(7_000L, failure.delayMillis(retry, OracleClock))
    }

    test("visible output and completed items survive later unknown events") {
        val unknown = ResponsesStreamEvent.OutputItemAdded(1, ResponseItem.Other)
        val visible = ResponsesStreamEvent.OutputTextDelta("preview", 0, 0, "text")
        val done = ResponsesStreamEvent.OutputItemDone(0, ResponseItem.Other)
        val diagnostic = OpenAiFailureDiagnostic(OpenAiFailureTermination.HttpError, 429)
        for ((events, rejected) in listOf(listOf(unknown) to true, listOf(visible, unknown) to false,
            listOf(done, unknown) to false)) {
            val mapper = ResponsesStreamEventMapper()
            val evidence = ResponsesAttemptEvidence()
            for (event in events) {
                mapper.map(event).forEach { evidence.observe(it) }
                evidence.observe(ObservedResponseEvent(event), false)
            }
            val failure = ResponsesAttemptFailure(diagnostic, mayResample = true, emittedVisibleOutput = evidence.visible)
            assertEquals(rejected, failure.rejected)
            assertTrue(failure.retryable)
        }
    }

    test("HTTP rejection, resampling permission and special recovery are independent") {
        val http = OpenAiFailureTermination.HttpError
        for ((status, rejected, transient) in listOf(Triple(400, true, false), Triple(408, false, true),
            Triple(429, true, true), Triple(502, false, true))) {
            val diagnostic = OpenAiFailureDiagnostic(http, status)
            for (allowed in listOf(false, true)) {
                val failure = ResponsesAttemptFailure(diagnostic, mayResample = allowed)
                assertEquals(rejected, failure.rejected)
                assertEquals(allowed && transient, failure.retryable)
            }
        }
        val upstream = OpenAiFailureDiagnostic(http, 400, OpenAiFailureReason.ServerError, errorCode = "upstream_error")
        assertTrue(ResponsesAttemptFailure(upstream, mayResample = true).retryable)
        val encrypted = OpenAiFailureDiagnostic(http, 400, errorCode = "invalid_encrypted_content")
        assertFalse(encrypted.blocksSpecialRecovery())
        assertTrue(ResponsesAttemptFailure(encrypted).isInvalidEncryptedContentFailure())
        assertFalse(ResponsesAttemptFailure(encrypted.copy(errorCode = null, errorMessage = "invalid_encrypted_content"))
            .isInvalidEncryptedContentFailure())
        assertFalse(ResponsesAttemptFailure(encrypted.copy(reason = OpenAiFailureReason.ContextLengthExceeded))
            .isInvalidEncryptedContentFailure())
        assertFalse(ResponsesAttemptFailure(encrypted, emittedVisibleOutput = true).isInvalidEncryptedContentFailure())
        for (diagnostic in listOf(encrypted.copy(httpStatus = 401), encrypted.copy(httpStatus = 403),
            encrypted.copy(reason = OpenAiFailureReason.InsufficientQuota),
            encrypted.copy(reason = OpenAiFailureReason.SpendLimitExceeded))) {
            assertTrue(diagnostic.blocksSpecialRecovery())
            val failure = ResponsesAttemptFailure(diagnostic, mayResample = true)
            assertFalse(failure.retryable)
            assertFalse(failure.isInvalidEncryptedContentFailure())
        }
        val unknown = ResponsesAttemptFailure(encrypted, OpenAiWebSocketUnknownOutcomeException("frame", encrypted))
        assertFalse(unknown.rejected)
        assertFalse(unknown.retryable)
    }

    test("unsuccessful completions and conflicting WebSocket terminals cannot settle as success") {
        for ((response, termination) in listOf(
            Response("r", status = "failed") to OpenAiFailureTermination.ResponseFailed,
            Response("r", incompleteDetails = IncompleteDetails("server_error")) to OpenAiFailureTermination.ResponseIncomplete,
            Response("r", status = "cancelled") to OpenAiFailureTermination.StreamError,
        )) {
            assertEquals(termination, ResponsesStreamEvent.Completed(response).toFailureDiagnostic()?.termination)
        }
        val completed = ObservedResponseEvent(ResponsesStreamEvent.Completed(Response("r")))
        val failed = ObservedResponseEvent(ResponsesStreamEvent.Failed(FailedResponse(
            ResponseError(code = "server_error", message = "failed"))))
        for (other in listOf(completed, failed)) {
            val evidence = ResponsesAttemptEvidence()
            assertFalse(evidence.observe(completed, true))
            assertTrue(evidence.observe(other, true))
            assertTrue(evidence.conflict)
        }
    }

    test("only the staged candidate on the confirmed frontier and open generation becomes a baseline") {
        val settings = testResponsesSettings()
        val frontier = testStateStorage().currentMainTrackFrontier()
        val scope = ResponsesTurnScopeIdentity("endpoint", "provider", null, OpenAiResponsesProtocol.CodexApi,
            "window", settings.cwd, 0, 1)
        val request = ResponsesApiRequest(model = OpenAiModelId("model"), input = emptyList())
        val candidate = ResponsesTurnCandidate(scope, 3, 4, frontier, request, "accepted", emptyList())
        assertNull(candidate.confirmedBaseline(candidate, frontier, 4, scope.copy(privateBindingGeneration = "new")) { 3L })
        assertNull(candidate.confirmedBaseline(null, frontier, 4, scope) { 3L })
        assertNull(candidate.confirmedBaseline(candidate, frontier, 4, scope) { null })
        assertNull(candidate.confirmedBaseline(candidate, frontier, 4, scope) { 5L })
        assertNull(candidate.confirmedBaseline(candidate, frontier.copy(mainTrackIndex = frontier.mainTrackIndex + 1), 4, scope) { 3L })
        assertEquals(ResponsesTurnBaseline(scope, 3, request, "accepted", emptyList()),
            candidate.confirmedBaseline(candidate, frontier, 4, scope) { 3L })
    }

    test("partial counts select one success receipt without gating completion diagnostics on timing") {
        val removals = mapOf("prefix_mismatch" to 2L)
        val timed = ObservedResponseCompletion(1.milliseconds, 100, 500, 42, removals)
        val untimed = timed.copy(elapsed = null)
        val sample = LlmRequestMeta.Response(500, 1_000_000, 100, ttftNanoseconds = 42)
        val text = Response("r", model = "served", serviceTier = "raw", outputText = "text")
        val summary = ResponsesRequestDiagnostics("a", "provider", "2026-12-20T00:00:00Z", 1, "Success", emptyList())
        val success = TokenCountDiagnostics(
            turnId = "turn", windowId = "thread:0", requestedModel = "test-model",
            requestedReasoningEffort = "medium", requestedServiceTier = null,
            responseId = "r", requestId = "request", model = "served", serviceTier = "raw",
            turnStateSent = false, turnStateReceived = false, turnStateAdopted = false,
            reasoningRemovals = removals, responses = summary,
        )
        val settings = testResponsesSettings().copy(threadId = "thread", turnId = "turn", windowId = "local")
        fun checkReceipt(observed: ObservedResponseCompletion?, meta: LlmRequestMeta?,
                         response: Response = text, diagnostics: TokenCountDiagnostics = success, retries: Int = 0) {
            val attempt = CompletedAttempt(response, emptyList(), observed, ResponseOutputEstimate().estimatedTokens(response),
                OpenAiResponseHeaders(null, "request"), null, "thread:0", null, null)
            val actual = attempt.diagnostics(
                settings,
                (settings.responsesRunner.providerConfig as Recorded.Current).value,
                summary,
            )
            val expected = if (meta is LlmRequestMeta.Response) listOf(meta.copy(diagnostics = diagnostics))
                else listOfNotNull(meta, StableResponsesObservation(diagnostics))
            assertEquals(expected, samplingRecords(attempt.requestMeta(retries, actual), actual))
        }
        checkReceipt(timed, sample)
        val memory = testStateStorage()
        memory.appendTestCommits(StableResponsesObservation(success.copy(responses = summary.copy(outcome = "OutcomeUnconfirmed"))))
        val recovered = memory.assessSamplingRecovery(memory.currentMainTrackFrontier(), RemoteEffectMutability.Pure, MAX_RETRIES)
        checkReceipt(timed, sample.copy(retries = 1), retries = recovered.requireRetries("Responses"))
        checkReceipt(timed.copy(reportedOutputTokens = 0), sample.copy(outputTokens = 0))
        checkReceipt(timed.copy(reportedOutputTokens = null), sample.copy(outputTokens = 1))
        checkReceipt(timed.copy(reportedOutputTokens = -1), LlmRequestMeta.Usage(500))
        checkReceipt(timed.copy(reportedTotalTokens = null), sample.copy(totalTokens = null))
        checkReceipt(timed.copy(reportedTotalTokens = -1), sample.copy(totalTokens = null))
        checkReceipt(untimed, LlmRequestMeta.Usage(500))
        checkReceipt(untimed.copy(reportedTotalTokens = -1), null)
        checkReceipt(untimed.copy(reportedTotalTokens = null, reasoningRemovals = emptyMap()), null,
            text.copy(id = " "), success.copy(responseId = null, reasoningRemovals = null))
        checkReceipt(timed.copy(reportedOutputTokens = null), LlmRequestMeta.Usage(500), text.copy(outputText = null))
        checkReceipt(null, null, diagnostics = success.copy(reasoningRemovals = null))
    }
}
