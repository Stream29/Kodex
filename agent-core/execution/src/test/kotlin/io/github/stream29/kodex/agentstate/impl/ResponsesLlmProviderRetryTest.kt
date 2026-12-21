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
import kotlin.test.*
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

val responsesLlmProviderRetryTest by testSuite {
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

    test("terminal failures, incompleteDetails, non-upstream HTTP 400, and store=true post-output failures never retry; trailing Error after Completed is ignored") {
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

        // Visible output before ResponseFailed(Outbound.EmptyResponse): store=false resamples, store=true records OutcomeUnconfirmed without retrying.
        val stateful = SamplingClient { emitPreview(); emit(failedEvent("Outbound.EmptyResponse")) }
        withRetryHost(stateful, store = true) {
            assertFailsWith<IllegalStateException> { request() }
            assertEquals(listOf(true), stateful.stores)
            assertTrue(delays.isEmpty())
            assertEquals("OutcomeUnconfirmed", lastOutcome())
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

    test("exhaustion, stored rejection/receipt fences, rollback recovery, and shared cancellation budget uphold sampling invariants") {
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

        // 2. store=true retries only explicit rejection (429), not unconfirmed disconnect; durable receipt avoids resend on lost ack.
        val storedMixed = SamplingClient { attempt -> if (attempt == 1) throw httpFailure(429) else throw transportFailure("disconnect") }
        withRetryHost(storedMixed, store = true) {
            assertFailsWith<OpenAiRetryableStreamException> { request() }
            assertEquals(listOf(true, true), storedMixed.stores)
            assertEquals("OutcomeUnconfirmed", lastOutcome())
        }
        val lostAck = SamplingClient { emit(completionWithTool()) }
        withRetryHost(lostAck, store = true) {
            loseAcknowledgement = true
            assertEquals(RequestFinish.Continue, request())
            assertEquals(1, lostAck.stores.size)
            assertEquals(SamplingRecoveryDecision.Proceed(0), memory.assessSamplingRecovery(memory.currentMainTrackFrontier(), RemoteEffectMutability.Stateful, MAX_RETRIES))
        }

        // 3. Rolled-back pure request resumes with retry count; rolled-back stored request is fenced without resending.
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
        val storedRollback = SamplingClient { emit(completionWithTool()) }
        withRetryHost(storedRollback, store = true) {
            failCommit = true
            assertFailsWith<RecoverableTurnInterruptionException> { request() }
            verifyRecoveryFence(storedRollback, "was not resent")
            assertEquals(listOf(true), storedRollback.stores)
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
    store: Boolean = false,
    memory: InMemoryKodexAgentStorage? = null,
    block: suspend RetryHost.() -> Unit,
) {
    val resolvedMemory = memory ?: testStateStorage().apply { appendTestCommits(testUserMessage("sample")) }
    val delegate = TestProviderHost(resolvedMemory).also { it.acquire() }
    val host = RetryHost(delegate, resolvedMemory, client, store)
    try { host.block() } finally { host.session.close() }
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
    var modelCommits = 0

    private val provider = testResponsesProvider(
        client, storeResponses = store,
        providerResolver = { id ->
            ProviderExecutionTarget(
                id, ProviderTarget("https://example.invalid", "test-token", protocol = OpenAiResponsesProtocol.ChatGptOAuth),
                ResponsesCompactionMode.Disabled,
            )
        },
        retryDelay = { delays += it; duringBackoff += lastOutcome() },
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
        ObservedResponseEvent(event, if (event is ResponsesStreamEvent.Completed) ObservedResponseCompletion(1.milliseconds, null, null) else null)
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
