package io.github.stream29.kodex.agentstate.impl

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
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.*
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

val responsesLlmProviderRetryTest by testSuite {
    test("visible output or item completion prevents rejection even after an unknown item") {
        val control = ResponsesStreamEvent.Other(buildJsonObject { put("type", "codex.rate_limits") })
        val unknown = ResponsesStreamEvent.OutputItemAdded(1, ResponseItem.Other)
        val visible = ResponsesStreamEvent.OutputTextDelta("preview", 0, 0, "text")
        val done = ResponsesStreamEvent.OutputItemDone(0, ResponseItem.Other)
        val cases = listOf(
            emptyList<ResponsesStreamEvent>() to "Rejected",
            listOf(control) to "Rejected",
            listOf(unknown) to "Rejected",
            listOf(visible, unknown) to "DispatchPending",
            listOf(done, unknown) to "DispatchPending",
        )
        for ((prefix, expected) in cases) {
            val client = SamplingClient { attempt ->
                if (attempt == 1) {
                    for (event in prefix) emit(event)
                    emit(failedEvent("Outbound.EmptyResponse"))
                } else emit(completionWithTool())
            }
            withRetryHost(client) {
                request()
                assertEquals(listOf(expected), duringBackoff, prefix.toString())
            }
        }
    }

    test("stateless SSE retries transient transport, 429 Retry-After, empty-response, and HTTP 400 upstream_error and commits only the successful output") {
        val scenarios: List<Triple<String, String, Sample>> = listOf(
            Triple("transport-after-preview", "DispatchPending") { attempt ->
                if (attempt == 1) { emitPreview(); throw transportFailure("idle", 200) } else emit(completionWithTool())
            },
            Triple("429", "Rejected") { attempt ->
                if (attempt == 1) throw httpFailure(429) else emit(completionWithTool())
            },
            Triple("response-failed-empty", "Rejected") { attempt ->
                if (attempt == 1) emit(failedEvent("Outbound.EmptyResponse")) else emit(completionWithTool())
            },
            Triple("http-400-upstream-error", "Rejected") { attempt ->
                if (attempt == 1) throw http400UpstreamErrorFailure() else emit(completionWithTool())
            },
        )
        for ((name, expectedBackoffOutcome, sample) in scenarios) {
            val client = SamplingClient(sample = sample)
            withRetryHost(client) {
                assertEquals(RequestFinish.Continue, request())
                assertEquals(listOf(false, false), client.stores, name)
                assertEquals(1, delays.size, name)
                if (name == "429") assertEquals(7_000L, delays.single())
                assertEquals(listOf(expectedBackoffOutcome), duringBackoff, name)
                assertEquals(1, modelCommits, name)
                val history = commits()
                assertEquals(1, history.filterIsInstance<StableRetry>().single().attempt, name)
                assertEquals("accepted", assertIs<PendingReadMedia>(history.filterIsInstance<Snapshot.PendingTools>().flatMap { it.items }.single()).callId)
                val observations = history.mapNotNull {
                    when (it) {
                        is StableResponsesObservation -> it.diagnostics.responses
                        is LlmRequestMeta.Response -> it.diagnostics?.responses
                        else -> null
                    }
                }
                assertEquals(1, observations.map { it.logicalRequestId }.distinct().size, name)
                assertEquals("Success", observations.last().outcome, name)
            }
        }
    }

    test("WebSocket disconnect resets confirmed incremental baseline and replays full input; corrupt frame never replays") {
        val socket = SamplingSession { attempt ->
            when (attempt) {
                1 -> emit(ResponsesStreamEvent.Completed(Response("baseline", endTurn = false)))
                2 -> { emitPreview(); throw transportFailure("closed_before_terminal", 101) }
                else -> emit(completionWithTool())
            }
        }
        withRetryHost(SamplingClient(socket) { error("Unexpected HTTP fallback") }) {
            assertEquals(RequestFinish.Continue, request())
            assertEquals("baseline", session.currentBaselineForTest?.lastResponseId)
            memory.appendTestCommits(testUserMessage("next input"))
            assertEquals(RequestFinish.Continue, request())
            assertEquals(1, socket.resets)
            assertIs<OpenAiResponsesWireSelection.Incremental>(socket.selections[1])
            assertEquals(OpenAiResponsesWireSelection.Full, socket.selections.last())
            assertEquals(socket.inputs[1], socket.inputs.last())
            assertEquals(listOf(null, "routing", null), socket.turnStates)
            assertEquals(2, modelCommits)
        }

        val corrupt = SamplingSession {
            throw OpenAiWebSocketUnknownOutcomeException("malformed_json", OpenAiFailureDiagnostic(OpenAiFailureTermination.StreamError, 101))
        }
        withRetryHost(SamplingClient(corrupt) { error("Unexpected HTTP fallback") }) {
            assertFailsWith<OpenAiWebSocketUnknownOutcomeException> { request() }
            assertEquals(1, corrupt.selections.size)
            assertTrue(delays.isEmpty())
            assertEquals(0, modelCommits)
        }
    }

    test("SSE and WS reject unsuccessful completions without publishing output or a continuation baseline") {
        for (ws in listOf(false, true)) {
            for ((response, termination, preview) in listOf(
                Triple(Response("r", status = "failed"), OpenAiFailureTermination.ResponseFailed, false),
                Triple(Response("r", incompleteDetails = IncompleteDetails("server_error")), OpenAiFailureTermination.ResponseIncomplete, false),
                Triple(Response("r", status = "cancelled"), OpenAiFailureTermination.StreamError, false),
                Triple(Response("r", status = "cancelled"), OpenAiFailureTermination.StreamError, true),
            )) {
                val sample: Sample = {
                    if (preview) emitPreview()
                    emit(ResponsesStreamEvent.Completed(response))
                }
                val socket = if (ws) SamplingSession(sample) else null
                val client = SamplingClient(socket, sample = sample)
                withRetryHost(client) {
                    val failure = assertFailsWith<IllegalStateException> { request() }
                    val diagnostic = assertNotNull(assertIs<OpenAiFailureDiagnosticCarrier>(failure).failureDiagnostic)
                    assertEquals(termination, diagnostic.termination)
                    assertEquals("request", diagnostic.requestId)
                    assertEquals("r", diagnostic.responseId)
                    assertEquals(if (ws) 101 else 200, diagnostic.httpStatus)
                    assertEquals(1, socket?.selections?.size ?: client.stores.size)
                    assertEquals(0, modelCommits)
                    assertTrue(commits().none { it == Completed.Success || it is StableRetry })
                    assertNull(session.currentBaselineForTest)
                    assertTrue(delays.isEmpty())
                    if (termination == OpenAiFailureTermination.StreamError) {
                        assertEquals(if (preview) "OutcomeUnconfirmed" else "Rejected", lastOutcome())
                        if (socket != null) assertEquals(1, socket.resets)
                    }
                }
            }
            val transient: Sample = { attempt ->
                val response = if (attempt == 1) Response("discard", error = ResponseError(code = "server_error"))
                else Response("accepted")
                emit(ResponsesStreamEvent.Completed(response))
            }
            val socket = if (ws) SamplingSession(transient) else null
            withRetryHost(SamplingClient(socket, sample = transient)) {
                assertEquals(RequestFinish.Finish, request())
                assertEquals(listOf("Rejected"), duringBackoff)
                assertEquals(1, modelCommits)
                assertEquals(1, commits().count { it == Completed.Success })
                if (socket != null) {
                    assertEquals(List<OpenAiResponsesWireSelection>(2) { OpenAiResponsesWireSelection.Full }, socket.selections)
                    assertEquals("accepted", session.currentBaselineForTest?.lastResponseId)
                }
            }
        }
    }

    test("terminal failures, incompleteDetails, and non-upstream HTTP 400 never retry; trailing Error after Completed is ignored") {
        val terminalCases: List<Pair<String, Sample>> = listOf(
            "content_policy_violation" to { emit(failedEvent("content_policy_violation")) },
            "invalid_request_error" to { emit(failedEvent("Outbound.EmptyResponse", type = "invalid_request_error")) },
            "incomplete_content_filter" to { emit(failedEvent("Outbound.EmptyResponse", incompleteDetails = IncompleteDetails("content_filter"))) },
            "http_400" to { throw OpenAiHttpStreamException(400) },
            "stream_error_400" to { emit(ResponsesStreamEvent.Error(ResponseError(code = "Outbound.EmptyResponse", message = "bad"), status = 400)) },
        )
        for ((label, sample) in terminalCases) {
            val client = SamplingClient(sample = sample)
            withRetryHost(client) {
                val failure = assertFailsWith<IllegalStateException>(label) { request() }
                if (label == "content_policy_violation") assertIs<OpenAiModerationBlockedException>(failure)
                assertEquals(1, client.stores.size, label)
                assertTrue(delays.isEmpty(), label)
                assertEquals(0, modelCommits, label)
                assertTrue(commits().filterIsInstance<StableRetry>().isEmpty(), label)
            }
        }

        // Trailing stream Error after Completed does not overwrite completed output.
        val trailing = SamplingClient {
            emit(completionWithTool())
            emit(ResponsesStreamEvent.Error(ResponseError(code = "Outbound.EmptyResponse", message = "trailing")))
        }
        withRetryHost(trailing) {
            assertEquals(RequestFinish.Continue, request())
            assertEquals(1, modelCommits)
            assertTrue(delays.isEmpty())
        }
    }

    test("provider separates mayResample from rejected, blocks special recovery on 401/403/quota, retries stream 502/408/400-upstream, and stops on pure quota message") {
        // 1. WS Error(429) followed by duplicate-terminal non-carrier exception must not replay using stale diagnostic.
        val dupAfter429 = SamplingSession {
            emit(ResponsesStreamEvent.Error(ResponseError(code = "rate_limit_exceeded"), status = 429))
            throw IllegalStateException("Multiple terminal events for one WebSocket response.")
        }
        withRetryHost(SamplingClient(dupAfter429) { error("Unexpected HTTP fallback") }) {
            assertFailsWith<IllegalStateException> { request() }
            assertEquals(1, dupAfter429.selections.size)
            assertTrue(delays.isEmpty())
            assertEquals(0, modelCommits)
            assertNull(session.currentBaselineForTest)
        }

        // 2. Stream Error(502/408) retries with DispatchPending and clears WS baseline + turnState even with invalid_turn_state.
        for (status in listOf(502, 408)) {
            val socket = SamplingSession { attempt ->
                when (attempt) {
                    1 -> emit(ResponsesStreamEvent.Completed(Response("baseline", endTurn = false)))
                    2 -> emit(ResponsesStreamEvent.Error(ResponseError(code = "invalid_turn_state"), status = status))
                    else -> emit(completionWithTool())
                }
            }
            withRetryHost(SamplingClient(socket) { error("Unexpected HTTP fallback") }) {
                assertEquals(RequestFinish.Continue, request())
                assertEquals("baseline", session.currentBaselineForTest?.lastResponseId)
                memory.appendTestCommits(testUserMessage("next input"))
                assertEquals(RequestFinish.Continue, request())
                assertEquals(listOf("DispatchPending"), duringBackoff, "HTTP $status")
                assertIs<OpenAiResponsesWireSelection.Incremental>(socket.selections[1])
                assertEquals(OpenAiResponsesWireSelection.Full, socket.selections.last())
                assertEquals(listOf(null, "routing", null), socket.turnStates, "HTTP $status")
                assertEquals(2, modelCommits, "HTTP $status")
            }
        }

        // 3. Stream Error(400, upstream_error) retries with Rejected outcome.
        val upstream400 = SamplingClient { attempt ->
            if (attempt == 1) {
                emit(ResponsesStreamEvent.Error(ResponseError(code = "upstream_error", type = "upstream_error"), status = 400))
            } else emit(completionWithTool())
        }
        withRetryHost(upstream400) {
            assertEquals(RequestFinish.Continue, request())
            assertEquals(listOf("Rejected"), duringBackoff)
            assertEquals(2, upstream400.stores.size)
            assertEquals(1, modelCommits)
        }

        // 4. Direct Failed(message="usage_limit_reached") without code/type stops immediately.
        val pureQuota = SamplingClient {
            emit(ResponsesStreamEvent.Failed(FailedResponse(error = ResponseError(message = "usage_limit_reached"))))
        }
        withRetryHost(pureQuota) {
            assertFailsWith<IllegalStateException> { request() }
            assertEquals(1, pureQuota.stores.size)
            assertTrue(delays.isEmpty())
            assertEquals(0, modelCommits)
        }

        // 5. blocksSpecialRecovery prevents context-length, encrypted-content, and missing-continuation recovery on 401/403/quota.
        val context403 = SamplingClient {
            emit(ResponsesStreamEvent.Error(ResponseError(code = "context_length_exceeded"), status = 403))
        }
        withRetryHost(context403, compactionMode = ResponsesCompactionMode.LocalSummary()) {
            assertFailsWith<IllegalStateException> { request() }
            assertEquals(1, context403.stores.size)
            assertTrue(delays.isEmpty())
            assertTrue(commits().filterIsInstance<CompactionPoint>().isEmpty())
        }

        val encryptedQuota = SamplingClient {
            emit(ResponsesStreamEvent.Failed(FailedResponse(error = ResponseError(code = "invalid_encrypted_content", message = "usage_limit_reached"))))
        }
        val encryptedMemory = testStateStorage().apply {
            appendTestCommits(
                StableReasoning(ResponseItem.Reasoning(encryptedContent = "enc")),
                testUserMessage("sample"),
            )
        }
        withRetryHost(encryptedQuota, memory = encryptedMemory, compactionMode = ResponsesCompactionMode.LocalSummary()) {
            assertFailsWith<IllegalStateException> { request() }
            assertEquals(1, encryptedQuota.stores.size)
            assertTrue(delays.isEmpty())
            assertTrue(commits().filterIsInstance<CompactionPoint>().isEmpty())
        }

        for (status in listOf(401, 403)) {
            val socket = SamplingSession { attempt ->
                when (attempt) {
                    1 -> emit(ResponsesStreamEvent.Completed(Response("baseline", endTurn = false)))
                    else -> emit(ResponsesStreamEvent.Error(ResponseError(code = "invalid_turn_state"), status = status))
                }
            }
            withRetryHost(SamplingClient(socket) { error("Unexpected HTTP fallback") }) {
                assertEquals(RequestFinish.Continue, request())
                memory.appendTestCommits(testUserMessage("next input"))
                assertFailsWith<IllegalStateException> { request() }
                assertEquals(2, socket.selections.size, "HTTP $status")
                assertTrue(delays.isEmpty(), "HTTP $status")
            }
        }

        // 6. RemoteV2 compact does not enter Handoff self-heal on 403 with invalid_encrypted_content text.
        val forbiddenEncrypted = object : IllegalStateException("forbidden"), OpenAiFailureDiagnosticCarrier {
            override val failureDiagnostic = OpenAiFailureDiagnostic(
                OpenAiFailureTermination.HttpError,
                httpStatus = 403,
                errorMessage = "invalid_encrypted_content",
            )
            override val retries: Int? = null
            override val operationId: Long? = null
        }
        val remote403 = object : OpenAiClient by OfflineModelClient {
            override suspend fun createRemoteCompactionV2Response(
                request: ResponsesApiRequest,
                target: ProviderTarget,
                purpose: RemoteCompactionPurpose,
            ): RemoteCompactionV2Response = throw forbiddenEncrypted
        }
        val nativeMemory = testStateStorage().apply {
            appendTestCommits(
                CompactionPoint.Native(encryptedContent = "enc", retainedItems = emptyList()),
                testUserMessage("sample"),
            )
        }
        val nativeHost = TestProviderHost(nativeMemory).also { it.acquire() }
        val nativeProvider = testResponsesProvider(
            remote403,
            providerResolver = { id ->
                ProviderExecutionTarget(
                    id, ProviderTarget("https://example.invalid", "test-token", protocol = OpenAiResponsesProtocol.ChatGptOAuth),
                    ResponsesCompactionMode.RemoteV2,
                )
            },
        )
        val compactFailure = assertFailsWith<IllegalStateException> {
            nativeProvider.compact(
                nativeHost,
                AgentContextPrefixSource { _, _ -> AgentContextPrefix(".") },
                CompactionTrigger.Manual,
                CompactionReason.UserRequested,
                CompactionPhase.StandaloneTurn,
            )
        }
        assertSame(forbiddenEncrypted, compactFailure)
    }

    test("partial counts select one success receipt without gating completion diagnostics on timing") {
        val removals = mapOf("prefix_mismatch" to 2L)
        val timed = ObservedResponseCompletion(1.milliseconds, 100, 500, 42, removals)
        val untimed = timed.copy(elapsed = null)
        val sample = LlmRequestMeta.Response(500, 1_000_000, 100, ttftNanoseconds = 42)
        val text = Response("r", model = "served", serviceTier = "raw", outputText = "text")
        val success = TokenCountDiagnostics(
            turnId = "turn", windowId = "thread:0", requestedModel = "test-model",
            requestedReasoningEffort = "medium", requestedServiceTier = "default",
            responseId = "r", requestId = "request", model = "served", serviceTier = "raw",
            turnStateSent = false, turnStateReceived = false, turnStateAdopted = false,
            reasoningRemovals = removals,
        )

        /**
         * @param observed null models a wire-only source.
         * @param meta null means the observation is the only measurement record.
         */
        suspend fun checkReceipt(
            observed: ObservedResponseCompletion?,
            meta: LlmRequestMeta?,
            response: Response = text,
            diagnostics: TokenCountDiagnostics = success,
        ) {
            val client = SamplingClient(completion = { observed }) { emit(ResponsesStreamEvent.Completed(response)) }
            withRetryHost(client) {
                memory.appendTestCommits(testResponsesSettings().copy(threadId = "thread", turnId = "turn", windowId = "local"))
                val before = commits().size
                assertEquals(RequestFinish.Finish, request())
                val records = commits().drop(before).filterNot { it is Completed.Success }
                val dispatch = assertNotNull(assertIs<StableResponsesObservation>(records.first()).diagnostics.responses)
                assertEquals("DispatchPending", dispatch.outcome)
                val summary = assertNotNull(when (val receipt = records.last()) {
                    is LlmRequestMeta.Response -> receipt.diagnostics?.responses
                    is StableResponsesObservation -> receipt.diagnostics.responses
                    else -> fail("Missing success receipt for $observed")
                })
                assertEquals("Success", summary.outcome)
                assertEquals(dispatch.logicalRequestId, summary.logicalRequestId)
                val expected = diagnostics.copy(responses = summary)
                val receipts = if (meta is LlmRequestMeta.Response) listOf(meta.copy(diagnostics = expected))
                    else listOfNotNull(meta, StableResponsesObservation(expected))
                assertEquals(receipts, records.drop(1), "$observed")
            }
        }

        checkReceipt(timed, sample)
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

    test("exhaustion, receipt recovery, rollback recovery, and shared cancellation budget uphold stateless sampling invariants") {
        // 1. Exhaustion reaches MAX_RETRIES and fences subsequent recovery.
        val alwaysFail = SamplingClient { throw transportFailure("disconnect") }
        withRetryHost(alwaysFail) {
            val failure = assertFailsWith<IllegalStateException> { request() }
            assertEquals(MAX_RETRIES, assertIs<OpenAiFailureDiagnosticCarrier>(failure).retries)
            assertEquals(List(MAX_RETRIES) { "DispatchPending" }, duringBackoff)
            assertEquals("OutcomeUnconfirmed", lastOutcome())
            verifyRecoveryFence(alwaysFail, "budget exhausted")
            assertEquals(MAX_RETRIES + 1, alwaysFail.stores.size)
        }

        // 2. Durable model receipt resolves a lost acknowledgement without resampling.
        for (observed in listOf(
            ObservedResponseCompletion(1.milliseconds, null, null),
            ObservedResponseCompletion(null, 100, 500),
            ObservedResponseCompletion(null, 100, null),
        )) {
            val lostAck = SamplingClient(completion = { observed }) { emit(completionWithTool()) }
            withRetryHost(lostAck) {
                loseAcknowledgement = true
                assertEquals(RequestFinish.Continue, request())
                assertEquals(1, lostAck.stores.size)
                val reopened = memory.reopen()
                assertEquals(SamplingRecoveryDecision.Proceed(0), reopened.assessSamplingRecovery(
                    reopened.currentMainTrackFrontier(), RemoteEffectMutability.Pure, MAX_RETRIES,
                ))
            }
        }

        // 3. Rolled-back pure request resumes with retry count.
        val pureRollback = SamplingClient { emit(completionWithTool()) }
        withRetryHost(pureRollback) {
            failCommit = true
            assertFailsWith<RecoverableTurnInterruptionException> { request() }
            withRetryHost(pureRollback, memory = memory.reopen()) {
                assertEquals(RequestFinish.Continue, recover())
                assertEquals(1, commits().filterIsInstance<LlmRequestMeta.Response>().single().retries)
                assertEquals(2, pureRollback.stores.size)
            }
        }

        // 4. Cancelled stream and subsequent retries share one seven-attempt budget.
        val cancelledThenFail = SamplingClient { attempt ->
            if (attempt == 1) throw CancellationException("backend stopped") else throw transportFailure("disconnect")
        }
        withRetryHost(cancelledThenFail) {
            assertFailsWith<CancellationException> { request() }
            withRetryHost(cancelledThenFail, memory = memory.reopen()) {
                val failure = assertFailsWith<IllegalStateException> { recover() }
                assertEquals(MAX_RETRIES, assertIs<OpenAiFailureDiagnosticCarrier>(failure).retries)
                assertEquals((2..MAX_RETRIES).toList(), commits().filterIsInstance<StableRetry>().map { it.attempt })
                verifyRecoveryFence(cancelledThenFail, "budget exhausted")
            }
        }
    }
}

private fun transportFailure(reason: String, status: Int? = null) = OpenAiRetryableStreamException(
    OpenAiFailureDiagnostic(
        if (reason == "closed_before_terminal") OpenAiFailureTermination.MissingTerminal else OpenAiFailureTermination.TransportError,
        httpStatus = status, errorMessage = reason,
    ),
)

private fun httpFailure(status: Int) = OpenAiRetryableStreamException(
    OpenAiFailureDiagnostic(OpenAiFailureTermination.HttpError, status),
    cause = OpenAiHttpStreamException(status),
    retryAfter = if (status == 429) OpenAiRetryAfter.Delay(7.seconds) else null,
)

private fun http400UpstreamErrorFailure() = OpenAiRetryableStreamException(
    OpenAiFailureDiagnostic(OpenAiFailureTermination.HttpError, 400, OpenAiFailureReason.ServerError, "upstream_error", "upstream_error", "upstream_error"),
    cause = OpenAiHttpStreamException(400),
)

private fun failedEvent(
    code: String? = null,
    type: String? = null,
    incompleteDetails: IncompleteDetails? = null,
) = ResponsesStreamEvent.Failed(
    FailedResponse(
        error = if (code != null || type != null) ResponseError(message = code, code = code, type = type) else null,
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
    memory: InMemoryKodexAgentStorage? = null,
    compactionMode: ResponsesCompactionMode = ResponsesCompactionMode.Disabled,
    block: suspend RetryHost.() -> Unit,
) {
    val resolvedMemory = memory ?: testStateStorage().apply { appendTestCommits(testUserMessage("sample")) }
    val delegate = TestProviderHost(resolvedMemory).also { it.acquire() }
    val host = RetryHost(delegate, resolvedMemory, client, compactionMode)
    try { host.block() } finally { host.session.close() }
}

private class RetryHost(
    private val delegate: TestProviderHost,
    val memory: InMemoryKodexAgentStorage,
    client: SamplingClient,
    compactionMode: ResponsesCompactionMode = ResponsesCompactionMode.Disabled,
) : ProviderHost by delegate {
    val session = ResponsesTurnSession(client)
    val delays = mutableListOf<Long>()
    val duringBackoff = mutableListOf<String>()
    var failCommit = false
    var loseAcknowledgement = false
    var modelCommits = 0

    private val provider = testResponsesProvider(
        client,
        providerResolver = { id ->
            ProviderExecutionTarget(
                id, ProviderTarget("https://example.invalid", "test-token", protocol = OpenAiResponsesProtocol.ChatGptOAuth),
                compactionMode,
            )
        },
        retryDelay = { delays += it; duringBackoff += lastOutcome() },
    )

    suspend fun request(turn: ProviderTurn = ProviderTurn()) =
        provider.requestLlm(this, turn, AgentContextPrefixSource { _, _ -> AgentContextPrefix(".") })

    suspend fun commits() = memory.getCommitsIn(1L..memory.currentHead().headIndex).map { it.commit }

    suspend fun lastOutcome(): String {
        val diagnostics = commits().filterIsInstance<StableResponsesObservation>().last().diagnostics
        val summary = assertNotNull(diagnostics.responses)
        if (summary.outcome != "Success") {
            assertEquals(TokenCountDiagnostics(
                turnId = diagnostics.turnId, windowId = diagnostics.windowId, requestedModel = "test-model", responses = summary,
            ), diagnostics)
        }
        return summary.outcome
    }

    suspend fun recover(): RequestFinish {
        memory.appendTestCommits(Resume(ResumeReason.Recovery))
        return request(ProviderTurn(ResumeReason.Recovery))
    }

    suspend fun verifyRecoveryFence(client: SamplingClient, reason: String) {
        withRetryHost(client, memory = memory.reopen()) {
            assertContains(assertFailsWith<IllegalStateException> { recover() }.message.orEmpty(), reason)
        }
    }

    override fun turnSession(factory: () -> AgentLlmTurnSession?) = session
    override suspend fun <T> withStreamingOutput(block: suspend ProviderStreamSink.() -> T): T = block(ProviderStreamSink { })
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

/** @property completion A null result leaves the completed event without a read observation. */
private class SamplingClient(
    private val socket: SamplingSession? = null,
    private val completion: (ResponsesStreamEvent.Completed) -> ObservedResponseCompletion? = {
        ObservedResponseCompletion(1.milliseconds, null, null)
    },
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
        ObservedResponseEvent(event, if (event is ResponsesStreamEvent.Completed) completion(event) else null)
    }.asObservedWireFlow()
}

private class SamplingSession(private val sample: Sample) : OpenAiResponsesTurnSession {
    var resets = 0
    val selections = mutableListOf<OpenAiResponsesWireSelection>()
    val inputs = mutableListOf<List<ResponseItem>>()
    val turnStates = mutableListOf<String?>()
    override val currentConnectionGeneration get() = resets + 1L
    override var isConnectionOpen = false
    override val isWebSocketDisabledForTurn = false
    override fun close() { isConnectionOpen = false }
    override fun resetConnection() { resets++; close() }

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
        val selected = checkNotNull(selectWireRequest)(OpenAiResponsesWebSocketContext(currentConnectionGeneration, isConnectionOpen, full))
        isConnectionOpen = true
        inputs += input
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
