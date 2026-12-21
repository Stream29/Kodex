package io.github.stream29.kodex.agentstate.impl

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Completed

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentcontext.prefix.contract.AgentContextPrefix
import io.github.stream29.kodex.agentstate.contract.*
import io.github.stream29.kodex.agentstate.test.OfflineModelClient
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingReadMedia
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolDraft
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.openai.client.OpenAiHttpStreamException
import io.github.stream29.kodex.openai.client.OpenAiModerationBlockedException
import io.github.stream29.kodex.openai.client.OpenAiRetryableStreamException
import io.github.stream29.kodex.openai.client.OpenAiWebSocketUnknownOutcomeException
import io.github.stream29.kodex.openai.client.contract.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlin.test.*
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

val responsesLlmProviderRetryTest by testSuite {
    for (scenario in listOf(
        "connect", "idle", "idle after preview", "missing terminal", "408", "429", "502", "503", "504",
        "server_error", "Outbound.DeadlineExceeded",
    )) {
        test("stateless SSE resamples $scenario and only commits the successful history and tool") {
            val client = SamplingClient { attempt ->
                if (attempt == 1) {
                    when (scenario) {
                        "connect", "idle" -> throw transportFailure(scenario)
                        "idle after preview", "missing terminal", "server_error", "Outbound.DeadlineExceeded" -> {
                            emitPreview()
                            when (scenario) {
                                "idle after preview" -> throw transportFailure("idle", 200)
                                "missing terminal" -> Unit
                                else -> emit(failedEvent(scenario))
                            }
                        }
                        else -> throw httpFailure(scenario.toInt())
                    }
                } else {
                    emit(completionWithTool())
                }
            }
            withRetryHost(client) {
                assertEquals(RequestFinish.Continue, request())
                assertEquals(listOf(false, false), client.stores)
                assertEquals(1, delays.size)
                if (scenario == "429") assertEquals(7_000L, delays.single())
                assertEquals(listOf(if (scenario == "429") "Rejected" else "DispatchPending"), duringBackoff)
                assertEquals(1, modelCommits)
                val history = commits()
                assertEquals(1, history.filterIsInstance<StableRetry>().single().attempt)
                assertEquals(listOf(ContentItem.OutputText("final")), history.filterIsInstance<AssistantMessage>().single().content)
                val calls = history.filterIsInstance<Snapshot.PendingTools>().flatMap { it.items }
                assertEquals("accepted", assertIs<PendingReadMedia>(calls.single()).callId)
                val observations = history.mapNotNull { commit ->
                    when (commit) {
                        is StableResponsesObservation -> commit.diagnostics.responses
                        is LlmRequestMeta.Response -> commit.diagnostics?.responses
                        else -> null
                    }
                }
                assertEquals(1, observations.map { it.logicalRequestId }.distinct().size)
                assertEquals("Success", observations.last().outcome)
                if (scenario != "429") assertFalse(observations.any { it.outcome == "Rejected" })
                if (scenario in listOf("idle after preview", "missing terminal", "server_error", "Outbound.DeadlineExceeded")) {
                    assertTrue(previews > 0)
                }
            }
        }
    }

    for (reason in listOf("closed_before_terminal", "idle_timeout", "transport_failure_after_send")) {
        test("WebSocket $reason clears a confirmed incremental baseline and replays full input") {
            val socket = SamplingSession { attempt ->
                when (attempt) {
                    1 -> emit(ResponsesStreamEvent.Completed(Response("baseline", endTurn = false)))
                    2 -> {
                        emitPreview()
                        throw transportFailure(reason, 101)
                    }
                    else -> emit(completionWithTool())
                }
            }
            val client = SamplingClient(socket) { error("Unexpected HTTP fallback") }
            withRetryHost(client) {
                assertEquals(RequestFinish.Continue, request())
                assertEquals("baseline", session.currentBaselineForTest?.lastResponseId)
                memory.appendTestCommits(testUserMessage("next input"))
                assertEquals(RequestFinish.Continue, request())
                assertEquals(1, socket.resets)
                assertEquals(3, socket.selections.size)
                val incremental = assertIs<OpenAiResponsesWireSelection.Incremental>(socket.selections[1])
                assertEquals(testUserMessage("next input").toResponseHistoryItems(), incremental.deltaInput)
                val instructions = socket.sentInstructions.distinct().single()
                assertTrue("<environment_context>" in instructions)
                assertTrue(socket.inputs.none { "<environment_context>" in it.toString() })
                assertEquals(OpenAiResponsesWireSelection.Full, socket.selections.last())
                assertEquals(socket.inputs[1], socket.inputs.last())
                assertEquals(listOf(null, "routing", null), socket.turnStates)
                assertEquals(listOf("DispatchPending"), duringBackoff)
                assertEquals(2, modelCommits)
            }
        }
    }

    test("a corrupt WebSocket frame cannot be replayed") {
        val socket = SamplingSession {
            throw OpenAiWebSocketUnknownOutcomeException(
                "malformed_json", OpenAiFailureDiagnostic(OpenAiFailureTermination.StreamError, 101),
            )
        }
        withRetryHost(SamplingClient(socket) { error("Unexpected HTTP fallback") }) {
            assertFailsWith<OpenAiWebSocketUnknownOutcomeException> { request() }
            assertEquals(1, socket.selections.size)
            assertTrue(delays.isEmpty())
            assertEquals(0, modelCommits)
        }
    }

    for (reason in listOf(
        "usage_limit_reached",
        "content_policy_violation",
        "invalid_request_error",
        "model_not_found",
        "budget_reached",
        "invalid_access_program",
        "unsupported_access_program",
        "audio_too_large",
        "audio_too_short",
        "invalid_audio",
        "invalid_audio_data",
        "invalid_audio_format",
        "missing_audio_sample_rate",
        "flex_unavailable",
        "400",
    )) {
        test("$reason is never retried") {
            val client = SamplingClient {
                if (reason == "400") throw OpenAiHttpStreamException(400)
                emit(failedEvent(reason))
            }
            withRetryHost(client) {
                val failure = assertFailsWith<IllegalStateException> { request() }
                if (reason == "content_policy_violation") assertIs<OpenAiModerationBlockedException>(failure)
                assertEquals(1, client.stores.size)
                assertTrue(delays.isEmpty())
                assertEquals(0, modelCommits)
                assertTrue(commits().filterIsInstance<StableRetry>().isEmpty())
            }
        }
    }

    for (code in listOf("Outbound.EmptyResponse", "unknown_failure")) {
        for (store in listOf(false, true)) {
            test("SSE ResponseFailed($code) without visible output retries when store=$store and commits only successful output") {
                val client = SamplingClient { attempt ->
                    if (attempt == 1) {
                        emit(failedEvent(code, message = "上游聊天响应缺少完整内容或明确终止。"))
                    } else {
                        emit(completionWithTool())
                    }
                }
                withRetryHost(client, store = store) {
                    assertEquals(RequestFinish.Continue, request())
                    assertEquals(listOf(store, store), client.stores)
                    assertEquals(1, delays.size)
                    assertEquals(listOf("Rejected"), duringBackoff)
                    assertEquals(1, modelCommits)
                    val history = commits()
                    val retryCommit = history.filterIsInstance<StableRetry>().single()
                    assertEquals(1, retryCommit.attempt)
                    assertContains(retryCommit.message, code)
                    assertEquals(
                        listOf(ContentItem.OutputText("final")),
                        history.filterIsInstance<AssistantMessage>().single().content,
                    )
                    val calls = history.filterIsInstance<Snapshot.PendingTools>().flatMap { it.items }
                    assertEquals("accepted", assertIs<PendingReadMedia>(calls.single()).callId)
                    val observations = history.mapNotNull { commit ->
                        when (commit) {
                            is StableResponsesObservation -> commit.diagnostics.responses
                            is LlmRequestMeta.Response -> commit.diagnostics?.responses
                            else -> null
                        }
                    }
                    assertEquals(1, observations.map { it.logicalRequestId }.distinct().size)
                    assertTrue(observations.any { it.outcome == "Rejected" })
                    assertEquals("Success", observations.last().outcome)
                }
            }
        }

        test("WebSocket ResponseFailed($code) without visible output retries and commits only successful output") {
            val socket = SamplingSession { attempt ->
                if (attempt == 1) {
                    emit(failedEvent(code, message = "上游聊天响应缺少完整内容或明确终止。"))
                } else {
                    emit(completionWithTool())
                }
            }
            val client = SamplingClient(socket) { error("Unexpected HTTP fallback") }
            withRetryHost(client) {
                assertEquals(RequestFinish.Continue, request())
                assertEquals(2, socket.selections.size)
                assertEquals(
                    listOf<OpenAiResponsesWireSelection>(
                        OpenAiResponsesWireSelection.Full,
                        OpenAiResponsesWireSelection.Full,
                    ),
                    socket.selections,
                )
                assertEquals(1, delays.size)
                assertEquals(listOf("Rejected"), duringBackoff)
                assertEquals(1, modelCommits)
                val history = commits()
                assertEquals(1, history.filterIsInstance<StableRetry>().single().attempt)
                assertEquals(
                    listOf(ContentItem.OutputText("final")),
                    history.filterIsInstance<AssistantMessage>().single().content,
                )
                val calls = history.filterIsInstance<Snapshot.PendingTools>().flatMap { it.items }
                assertEquals("accepted", assertIs<PendingReadMedia>(calls.single()).callId)
                val observations = history.mapNotNull { commit ->
                    when (commit) {
                        is StableResponsesObservation -> commit.diagnostics.responses
                        is LlmRequestMeta.Response -> commit.diagnostics?.responses
                        else -> null
                    }
                }
                assertTrue(observations.any { it.outcome == "Rejected" })
                assertEquals("Success", observations.last().outcome)
            }
        }
    }

    for (status in listOf(null, 200)) {
        test("stream Error(status=$status, code=Outbound.EmptyResponse) retries and recovers") {
            val client = SamplingClient { attempt ->
                if (attempt == 1) {
                    emit(
                        ResponsesStreamEvent.Error(
                            error = ResponseError(
                                code = "Outbound.EmptyResponse",
                                message = "上游聊天响应缺少完整内容或明确终止。",
                            ),
                            status = status,
                        ),
                    )
                } else {
                    emit(completionWithTool())
                }
            }
            withRetryHost(client) {
                assertEquals(RequestFinish.Continue, request())
                assertEquals(listOf(false, false), client.stores)
                assertEquals(1, delays.size)
                assertEquals(listOf("Rejected"), duringBackoff)
                assertEquals(1, modelCommits)
                val history = commits()
                assertEquals(1, history.filterIsInstance<StableRetry>().single().attempt)
                assertEquals(
                    listOf(ContentItem.OutputText("final")),
                    history.filterIsInstance<AssistantMessage>().single().content,
                )
                val calls = history.filterIsInstance<Snapshot.PendingTools>().flatMap { it.items }
                assertEquals("accepted", assertIs<PendingReadMedia>(calls.single()).callId)
            }
        }
    }

    for (visibleKind in listOf("preview", "output_item_done")) {
        test("ResponseFailed(Outbound.EmptyResponse) after $visibleKind resamples when store=false without dispatching failed tools") {
            val client = SamplingClient { attempt ->
                if (attempt == 1) {
                    when (visibleKind) {
                        "preview" -> emitPreview()
                        else -> {
                            emit(ResponsesStreamEvent.Created(Response("discarded")))
                            emit(ResponsesStreamEvent.OutputItemDone(0, testFunctionCall("preview", "discarded")))
                        }
                    }
                    emit(failedEvent("Outbound.EmptyResponse", message = "上游聊天响应缺少完整内容或明确终止。"))
                } else {
                    emit(completionWithTool())
                }
            }
            withRetryHost(client, store = false) {
                assertEquals(RequestFinish.Continue, request())
                assertEquals(listOf(false, false), client.stores)
                assertEquals(1, delays.size)
                assertEquals(listOf("DispatchPending"), duringBackoff)
                assertEquals(1, modelCommits)
                if (visibleKind == "preview") assertTrue(previews > 0)
                val history = commits()
                assertEquals(1, history.filterIsInstance<StableRetry>().single().attempt)
                assertEquals(
                    listOf(ContentItem.OutputText("final")),
                    history.filterIsInstance<AssistantMessage>().single().content,
                )
                val calls = history.filterIsInstance<Snapshot.PendingTools>().flatMap { it.items }
                assertEquals(1, calls.size)
                assertEquals("accepted", assertIs<PendingReadMedia>(calls.single()).callId)
                val observations = history.mapNotNull { commit ->
                    when (commit) {
                        is StableResponsesObservation -> commit.diagnostics.responses
                        is LlmRequestMeta.Response -> commit.diagnostics?.responses
                        else -> null
                    }
                }
                assertFalse(observations.any { it.outcome == "Rejected" })
                assertEquals("Success", observations.last().outcome)
            }
        }

        test("ResponseFailed(Outbound.EmptyResponse) after $visibleKind never retries when store=true and records OutcomeUnconfirmed") {
            val client = SamplingClient {
                when (visibleKind) {
                    "preview" -> emitPreview()
                    else -> {
                        emit(ResponsesStreamEvent.Created(Response("discarded")))
                        emit(ResponsesStreamEvent.OutputItemDone(0, testFunctionCall("preview", "discarded")))
                    }
                }
                emit(failedEvent("Outbound.EmptyResponse", message = "上游聊天响应缺少完整内容或明确终止。"))
            }
            withRetryHost(client, store = true) {
                val failure = assertFailsWith<IllegalStateException> { request() }
                val diagnostic = assertNotNull(assertIs<OpenAiFailureDiagnosticCarrier>(failure).failureDiagnostic)
                assertEquals(OpenAiFailureTermination.ResponseFailed, diagnostic.termination)
                assertEquals(200, diagnostic.httpStatus)
                assertEquals(null, diagnostic.reason)
                assertEquals("Outbound.EmptyResponse", diagnostic.errorCode)
                assertEquals(listOf(true), client.stores)
                assertTrue(delays.isEmpty())
                assertEquals(0, modelCommits)
                val history = commits()
                assertTrue(history.filterIsInstance<StableRetry>().isEmpty())
                assertEquals("OutcomeUnconfirmed", lastOutcome())
                val observations = history.filterIsInstance<StableResponsesObservation>().mapNotNull { it.diagnostics.responses }
                assertFalse(observations.any { it.outcome == "Rejected" })
            }
        }
    }

    test("repeated ResponseFailed(Outbound.EmptyResponse) exhausts MAX_RETRIES and preserves original diagnostic") {
        val expectedMessage = "上游聊天响应缺少完整内容或明确终止。"
        val client = SamplingClient {
            emit(failedEvent("Outbound.EmptyResponse", message = expectedMessage))
        }
        withRetryHost(client) {
            val failure = assertFailsWith<IllegalStateException> { request() }
            assertEquals("ResponsesRetriesExhausted", failure::class.simpleName)
            assertContains(failure.message.orEmpty(), "Responses retries exhausted after $MAX_RETRIES retries.")
            val carrier = assertIs<OpenAiFailureDiagnosticCarrier>(failure)
            assertEquals(MAX_RETRIES, carrier.retries)
            val diagnostic = assertNotNull(carrier.failureDiagnostic)
            assertEquals(OpenAiFailureTermination.ResponseFailed, diagnostic.termination)
            assertEquals(200, diagnostic.httpStatus)
            assertEquals(null, diagnostic.reason)
            assertEquals("Outbound.EmptyResponse", diagnostic.errorCode)
            assertEquals(expectedMessage, diagnostic.errorMessage)
            assertEquals(MAX_RETRIES + 1, client.stores.size)
            assertEquals(MAX_RETRIES, delays.size)
            assertEquals(List(MAX_RETRIES) { "Rejected" }, duringBackoff)
            assertEquals((1..MAX_RETRIES).toList(), commits().filterIsInstance<StableRetry>().map { it.attempt })
            assertEquals("Rejected", lastOutcome())
            assertEquals(0, modelCommits)
        }
    }

    test("Outbound.EmptyResponse with terminal type invalid_request_error is never retried") {
        val client = SamplingClient {
            emit(failedEvent(code = "Outbound.EmptyResponse", type = "invalid_request_error"))
        }
        withRetryHost(client) {
            val failure = assertFailsWith<IllegalStateException> { request() }
            val diagnostic = assertNotNull(assertIs<OpenAiFailureDiagnosticCarrier>(failure).failureDiagnostic)
            assertEquals(OpenAiFailureReason.InvalidRequest, diagnostic.reason)
            assertEquals("Outbound.EmptyResponse", diagnostic.errorCode)
            assertEquals("invalid_request_error", diagnostic.errorType)
            assertEquals(1, client.stores.size)
            assertTrue(delays.isEmpty())
            assertTrue(commits().filterIsInstance<StableRetry>().isEmpty())
            assertEquals(0, modelCommits)
        }
    }

    for (incompleteReason in listOf("content_filter", "max_output_tokens")) {
        test("Failed with incompleteDetails($incompleteReason) is never retried") {
            val client = SamplingClient {
                emit(
                    failedEvent(
                        code = "Outbound.EmptyResponse",
                        incompleteDetails = IncompleteDetails(incompleteReason),
                    ),
                )
            }
            withRetryHost(client) {
                val failure = assertFailsWith<IllegalStateException> { request() }
                val diagnostic = assertNotNull(assertIs<OpenAiFailureDiagnosticCarrier>(failure).failureDiagnostic)
                assertEquals(
                    if (incompleteReason == "content_filter") OpenAiFailureReason.ContentFilter
                    else OpenAiFailureReason.MaxOutputTokens,
                    diagnostic.reason,
                )
                assertEquals(incompleteReason, diagnostic.incompleteReason)
                assertEquals(1, client.stores.size)
                assertTrue(delays.isEmpty())
                assertTrue(commits().filterIsInstance<StableRetry>().isEmpty())
                assertEquals(0, modelCommits)
            }
        }
    }

    test("stream Error with HTTP 400 status and Outbound.EmptyResponse is never retried") {
        val client = SamplingClient {
            emit(
                ResponsesStreamEvent.Error(
                    error = ResponseError(code = "Outbound.EmptyResponse", message = "bad request"),
                    status = 400,
                ),
            )
        }
        withRetryHost(client) {
            val failure = assertFailsWith<IllegalStateException> { request() }
            val diagnostic = assertNotNull(assertIs<OpenAiFailureDiagnosticCarrier>(failure).failureDiagnostic)
            assertEquals(OpenAiFailureTermination.HttpError, diagnostic.termination)
            assertEquals(400, diagnostic.httpStatus)
            assertEquals(null, diagnostic.reason)
            assertEquals("Outbound.EmptyResponse", diagnostic.errorCode)
            assertEquals(1, client.stores.size)
            assertTrue(delays.isEmpty())
            assertTrue(commits().filterIsInstance<StableRetry>().isEmpty())
            assertEquals(0, modelCommits)
        }
    }

    test("trailing stream Error after Completed does not overwrite completed result") {
        val client = SamplingClient {
            emit(completionWithTool())
            emit(
                ResponsesStreamEvent.Error(
                    error = ResponseError(code = "Outbound.EmptyResponse", message = "trailing error"),
                ),
            )
        }
        withRetryHost(client) {
            assertEquals(RequestFinish.Continue, request())
            assertEquals(listOf(false), client.stores)
            assertTrue(delays.isEmpty())
            assertEquals(1, modelCommits)
            val history = commits()
            assertTrue(history.filterIsInstance<StableRetry>().isEmpty())
            assertEquals(
                listOf(ContentItem.OutputText("final")),
                history.filterIsInstance<AssistantMessage>().single().content,
            )
            val calls = history.filterIsInstance<Snapshot.PendingTools>().flatMap { it.items }
            assertEquals("accepted", assertIs<PendingReadMedia>(calls.single()).callId)
        }
    }

    test("stored requests only retry an explicit rejection") {
        val client = SamplingClient { attempt ->
            if (attempt == 1) throw httpFailure(429)
            throw transportFailure("disconnect")
        }
        withRetryHost(client, store = true) {
            assertFailsWith<OpenAiRetryableStreamException> { request() }
            assertEquals(listOf(true, true), client.stores)
            assertEquals(listOf("Rejected"), duringBackoff)
            assertEquals("OutcomeUnconfirmed", lastOutcome())
        }
    }

    test("exhaustion keeps pending receipts during retries and fences a recovered turn") {
        val client = SamplingClient { throw transportFailure("disconnect") }
        withRetryHost(client) {
            val failure = assertFailsWith<IllegalStateException> { request() }
            assertEquals(6, assertIs<OpenAiFailureDiagnosticCarrier>(failure).retries)
            assertEquals(List(6) { "DispatchPending" }, duringBackoff)
            assertEquals("OutcomeUnconfirmed", lastOutcome())
            verifyRecoveryFence(client, "budget exhausted")
            assertEquals(7, client.stores.size)
        }
    }

    test("a rolled back pure request resumes with its retry count after reopening storage") {
        val client = SamplingClient { emit(completionWithTool()) }
        withRetryHost(client) {
            failCommit = true
            assertFailsWith<RecoverableTurnInterruptionException> { request() }
            assertEquals(1, modelCommits)
            assertEquals("DispatchPending", lastOutcome())
            withRetryHost(client, memory = memory.reopen()) {
                assertEquals(RequestFinish.Continue, recover())
                assertEquals(1, commits().filterIsInstance<LlmRequestMeta.Response>().single().retries)
                assertEquals(2, client.stores.size)
            }
        }
    }

    test("a stored request without a commit receipt is not resent") {
        val client = SamplingClient { emit(completionWithTool()) }
        withRetryHost(client, store = true) {
            failCommit = true
            assertFailsWith<RecoverableTurnInterruptionException> { request() }
            verifyRecoveryFence(client, "was not resent")
            assertEquals(listOf(true), client.stores)
        }
    }

    test("a durable model receipt resolves a lost acknowledgement without resampling") {
        val client = SamplingClient { emit(completionWithTool()) }
        withRetryHost(client, store = true) {
            loseAcknowledgement = true
            assertEquals(RequestFinish.Continue, request())
            assertEquals(1, commits().filterIsInstance<LlmRequestMeta.Response>().size)
            assertEquals(SamplingRecoveryDecision.Proceed(0), memory.assessSamplingRecovery(
                memory.currentMainTrackFrontier(), RemoteEffectMutability.Stateful, MAX_RETRIES,
            ))
            assertEquals(1, client.stores.size)
        }
    }

    test("cancellation during stored 429 backoff resumes the rejected attempt") {
        val client = SamplingClient { attempt ->
            if (attempt == 1) throw httpFailure(429)
            emit(completionWithTool())
        }
        withRetryHost(client, store = true) {
            cancelDuringBackoff = true
            assertFailsWith<CancellationException> { request() }
            assertEquals("Rejected", lastOutcome())
            withRetryHost(client, store = true, memory = memory.reopen()) {
                assertEquals(RequestFinish.Continue, recover())
                assertEquals(1, commits().filterIsInstance<LlmRequestMeta.Response>().single().retries)
                assertEquals(listOf(true, true), client.stores)
            }
        }
    }

    test("a cancelled stream and subsequent retries share one seven-attempt budget") {
        val client = SamplingClient { attempt ->
            if (attempt == 1) throw CancellationException("backend stopped")
            throw transportFailure("disconnect")
        }
        withRetryHost(client) {
            assertFailsWith<CancellationException> { request() }
            assertEquals("OutcomeUnconfirmed", lastOutcome())
            withRetryHost(client, memory = memory.reopen()) {
                val failure = assertFailsWith<IllegalStateException> { recover() }
                assertEquals(MAX_RETRIES, assertIs<OpenAiFailureDiagnosticCarrier>(failure).retries)
                assertEquals((2..MAX_RETRIES).toList(), commits().filterIsInstance<StableRetry>().map { it.attempt })
                verifyRecoveryFence(client, "budget exhausted")
                assertEquals(MAX_RETRIES + 1, client.stores.size)
            }
        }
    }

    test("HTTP 400 upstream_error records Log.Other.Retry and recovers on the next 200 response") {
        val client = SamplingClient { attempt ->
            if (attempt == 1) throw http400UpstreamErrorFailure()
            emit(completionWithTool())
        }
        withRetryHost(client) {
            assertEquals(RequestFinish.Continue, request())
            assertEquals(listOf(false, false), client.stores)
            assertEquals(1, delays.size)
            assertEquals(listOf("Rejected"), duringBackoff)
            assertEquals(1, modelCommits)
            val history = commits()
            val retryCommit = history.filterIsInstance<StableRetry>().single()
            assertEquals(1, retryCommit.attempt)
            assertContains(retryCommit.message, "HTTP 400")
            assertContains(retryCommit.message, "upstream_error")
            assertEquals(
                listOf(ContentItem.OutputText("final")),
                history.filterIsInstance<AssistantMessage>().single().content,
            )
            val calls = history.filterIsInstance<Snapshot.PendingTools>().flatMap { it.items }
            assertEquals("accepted", assertIs<PendingReadMedia>(calls.single()).callId)
            val observations = history.mapNotNull { commit ->
                when (commit) {
                    is StableResponsesObservation -> commit.diagnostics.responses
                    is LlmRequestMeta.Response -> commit.diagnostics?.responses
                    else -> null
                }
            }
            assertEquals(1, observations.map { it.logicalRequestId }.distinct().size)
            assertEquals("Success", observations.last().outcome)
            assertTrue(observations.any { it.outcome == "Rejected" })
        }
    }

    test("repeated HTTP 400 upstream_error exhausts MAX_RETRIES and fails with ResponsesRetriesExhausted") {
        val client = SamplingClient { throw http400UpstreamErrorFailure() }
        withRetryHost(client) {
            val failure = assertFailsWith<IllegalStateException> { request() }
            assertEquals("ResponsesRetriesExhausted", failure::class.simpleName)
            assertContains(failure.message.orEmpty(), "Responses retries exhausted after $MAX_RETRIES retries.")
            val carrier = assertIs<OpenAiFailureDiagnosticCarrier>(failure)
            assertEquals(MAX_RETRIES, carrier.retries)
            val diagnostic = assertNotNull(carrier.failureDiagnostic)
            assertEquals(OpenAiFailureTermination.HttpError, diagnostic.termination)
            assertEquals(400, diagnostic.httpStatus)
            assertEquals(OpenAiFailureReason.ServerError, diagnostic.reason)
            assertEquals("upstream_error", diagnostic.errorCode)
            assertEquals("upstream_error", diagnostic.errorType)
            assertEquals(MAX_RETRIES + 1, client.stores.size)
            assertEquals(MAX_RETRIES, delays.size)
            assertEquals(List(MAX_RETRIES) { "Rejected" }, duringBackoff)
            assertEquals((1..MAX_RETRIES).toList(), commits().filterIsInstance<StableRetry>().map { it.attempt })
            assertEquals("Rejected", lastOutcome())
            assertEquals(0, modelCommits)
        }
    }
}

private fun transportFailure(reason: String, status: Int? = null) = OpenAiRetryableStreamException(
    OpenAiFailureDiagnostic(
        if (reason == "closed_before_terminal") OpenAiFailureTermination.MissingTerminal
        else OpenAiFailureTermination.TransportError,
        httpStatus = status, errorMessage = reason,
    ),
)

private fun httpFailure(status: Int) = OpenAiRetryableStreamException(
    OpenAiFailureDiagnostic(OpenAiFailureTermination.HttpError, status),
    cause = OpenAiHttpStreamException(status),
    retryAfter = if (status == 429) OpenAiRetryAfter.Delay(7.seconds) else null,
)

private fun http400UpstreamErrorFailure() = OpenAiRetryableStreamException(
    OpenAiFailureDiagnostic(
        termination = OpenAiFailureTermination.HttpError,
        httpStatus = 400,
        reason = OpenAiFailureReason.ServerError,
        errorCode = "upstream_error",
        errorType = "upstream_error",
        errorMessage = "upstream_error",
    ),
    cause = OpenAiHttpStreamException(400),
)

private fun failedEvent(
    code: String? = null,
    type: String? = null,
    message: String? = null,
    incompleteDetails: IncompleteDetails? = null,
) = ResponsesStreamEvent.Failed(
    FailedResponse(
        error = if (code != null || type != null || message != null) {
            ResponseError(message = message, code = code, type = type)
        } else null,
        incompleteDetails = incompleteDetails,
    ),
)

private suspend fun FlowCollector<ResponsesStreamEvent>.emitPreview() {
    emit(ResponsesStreamEvent.Created(Response("discarded")))
    emit(ResponsesStreamEvent.OutputTextDelta("preview", 0, 0, "discarded"))
    emit(ResponsesStreamEvent.OutputItemDone(1, testFunctionCall("preview", "discarded")))
}

private fun completionWithTool() = ResponsesStreamEvent.Completed(Response("accepted", output = listOf(
    ResponseItem.Message(role = MessageRole.Assistant, content = listOf(ContentItem.OutputText("final"))),
    testFunctionCall("final", "accepted"),
)))

private suspend fun withRetryHost(
    client: SamplingClient,
    store: Boolean = false,
    memory: InMemoryKodexAgentStorage? = null,
    block: suspend RetryHost.() -> Unit,
) {
    val resolvedMemory = memory ?: testStateStorage().apply { appendTestCommits(testUserMessage("sample")) }
    val delegate = TestProviderHost(resolvedMemory)
    delegate.acquire()
    val host = RetryHost(delegate, resolvedMemory, client, store)
    try {
        host.block()
    } finally {
        host.session.close()
    }
}

private class RetryHost(
    private val delegate: TestProviderHost,
    val memory: InMemoryKodexAgentStorage,
    client: SamplingClient,
    private val store: Boolean,
) : ProviderHost by delegate {
    val session = ResponsesTurnSession(client)
    val delays = mutableListOf<Long>()
    val duringBackoff = mutableListOf<String>()
    var failCommit = false
    var loseAcknowledgement = false
    var cancelDuringBackoff = false
    var previews = 0
    var modelCommits = 0

    private val provider = testResponsesProvider(
        client, storeResponses = store,
        providerResolver = { id ->
            ProviderExecutionTarget(
                id, ProviderTarget("https://example.invalid", "test-token", protocol = OpenAiResponsesProtocol.ChatGptOAuth),
                ResponsesCompactionMode.Disabled,
            )
        },
        retryDelay = {
            delays += it
            duringBackoff += lastOutcome()
            if (cancelDuringBackoff) throw CancellationException("backend stopped")
        },
    )

    suspend fun request(turn: ProviderTurn = ProviderTurn()) =
        provider.requestLlm(this, turn, AgentContextPrefixSource { _, _ -> AgentContextPrefix(".") })

    suspend fun commits() = memory.getCommitsIn(1L..memory.currentHead().headIndex).map { it.commit }

    suspend fun lastOutcome() = checkNotNull(commits().filterIsInstance<StableResponsesObservation>().last().diagnostics.responses).outcome

    suspend fun recover(): RequestFinish {
        memory.appendTestCommits(Resume(ResumeReason.Recovery))
        return request(ProviderTurn(ResumeReason.Recovery))
    }

    suspend fun verifyRecoveryFence(client: SamplingClient, reason: String) {
        withRetryHost(client, store = store, memory = memory.reopen()) {
            val failure = assertFailsWith<IllegalStateException> { recover() }
            assertContains(failure.message.orEmpty(), reason)
        }
    }

    override fun turnSession(factory: () -> AgentLlmTurnSession?) = session

    override suspend fun <T> withStreamingOutput(block: suspend ProviderStreamSink.() -> T): T =
        block(ProviderStreamSink { previews++ })

    override suspend fun commitModelResponse(
        expected: MainTrackFrontier, commits: List<AgentCommit>, pendingDrafts: List<PendingToolDraft>?, replayThrough: Long?,
    ): Long {
        modelCommits++
        if (failCommit) error("Storage did not acknowledge the write")
        val index = delegate.commitModelResponse(expected, commits, pendingDrafts, replayThrough)
        if (loseAcknowledgement) error("Commit acknowledgement lost")
        return index
    }
}

private typealias Sample = suspend FlowCollector<ResponsesStreamEvent>.(Int) -> Unit

private class SamplingClient(
    private val socket: SamplingSession? = null,
    private val sample: Sample,
) : OpenAiClient by OfflineModelClient {
    val stores = mutableListOf<Boolean>()
    override fun openResponsesTurnSession() = socket

    override suspend fun createResponse(
        model: OpenAiModelId, input: List<ResponseItem>, instructions: String, store: Boolean,
        previousResponseId: String?, tools: List<ToolSpec>, toolChoice: ToolChoice, parallelToolCalls: Boolean,
        reasoning: Reasoning, include: Set<ResponseInclude>, serviceTier: ServiceTier, promptCacheKey: String?,
        text: TextControls, installationId: String?, sessionId: String?, threadId: String?, turnId: String?,
        windowId: String?, threadSource: String?, turnTrigger: String?, turnState: String?,
        onResponseHeaders: suspend (OpenAiResponseHeaders) -> Unit, target: ProviderTarget,
    ): Flow<ResponsesStreamEvent> = flow {
        stores += store
        onResponseHeaders(OpenAiResponseHeaders(null, "request", httpStatus = 200))
        sample(stores.size)
    }.map { event ->
        ObservedResponseEvent(
            event = event,
            completion = if (event is ResponsesStreamEvent.Completed) {
                ObservedResponseCompletion(1.milliseconds, null, null)
            } else null,
        )
    }.asObservedWireFlow()
}

private class SamplingSession(private val sample: Sample) : OpenAiResponsesTurnSession {
    var resets = 0
    val selections = mutableListOf<OpenAiResponsesWireSelection>()
    val inputs = mutableListOf<List<ResponseItem>>()
    val sentInstructions = mutableListOf<String>()
    val turnStates = mutableListOf<String?>()
    override val currentConnectionGeneration get() = resets + 1L
    override var isConnectionOpen = false
    override val isWebSocketDisabledForTurn = false
    override fun close() { isConnectionOpen = false }
    override fun resetConnection() {
        resets++
        close()
    }

    override suspend fun createResponse(
        model: OpenAiModelId, input: List<ResponseItem>, instructions: String, store: Boolean,
        previousResponseId: String?, tools: List<ToolSpec>, toolChoice: ToolChoice, parallelToolCalls: Boolean,
        reasoning: Reasoning, include: Set<ResponseInclude>, serviceTier: ServiceTier, promptCacheKey: String?,
        text: TextControls, installationId: String?, sessionId: String?, threadId: String?, turnId: String?,
        windowId: String?, threadSource: String?, turnTrigger: String?, turnState: String?,
        onResponseHeaders: suspend (OpenAiResponseHeaders) -> Unit, target: ProviderTarget,
        protocol: OpenAiResponsesProtocol,
        selectWireRequest: ((OpenAiResponsesWebSocketContext) -> OpenAiResponsesWireSelection)?,
        onDispatch: suspend (OpenAiResponsesDispatch) -> Unit,
    ): Flow<ResponsesStreamEvent> = flow {
        val full = ResponsesApiRequest(model, input, instructions, store)
        val context = OpenAiResponsesWebSocketContext(currentConnectionGeneration, isConnectionOpen, full)
        val selected = checkNotNull(selectWireRequest)(context)
        isConnectionOpen = true
        inputs += input
        sentInstructions += instructions
        selections += selected
        turnStates += turnState
        val incremental = selected is OpenAiResponsesWireSelection.Incremental
        onDispatch(OpenAiResponsesDispatch(
            OpenAiResponsesTransport.WebSocketV2,
            if (incremental) OpenAiResponsesRequestMode.Incremental else OpenAiResponsesRequestMode.Full,
            currentConnectionGeneration, full, incremental,
        ))
        onResponseHeaders(OpenAiResponseHeaders("routing", "request", httpStatus = 101))
        sample(selections.size)
    }
}
