package io.github.stream29.kodex.agentstate.impl

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentstorage.contract.ext.latestActiveContinuation
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.openai.client.contract.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlin.test.*
import kotlin.time.Duration.Companion.microseconds

val responseTpsRecordingTest by testSuite(compartment = { TestCompartment.Concurrent }) {
    test("output estimate counts terminal, streamed text, reasoning, and tools at most once and distinguishes absent vs empty") {
        val estimate = ResponseOutputEstimate()
        estimate.observe(ResponsesStreamEvent.OutputTextDelta("msg", 0, 0, "stale delta"))
        estimate.observe(ResponsesStreamEvent.ContentPartDone("msg", 0, 0, ContentItem.OutputText("abcd")))
        estimate.observe(ResponsesStreamEvent.ReasoningSummaryTextDelta("reason", 1, "summary", 0))
        estimate.observe(ResponsesStreamEvent.ReasoningTextDone("reason", 1, "1234", 0))
        estimate.observe(ResponsesStreamEvent.OutputItemDone(2, ResponseItem.CustomToolCall(name = "fixture", callId = "tool", input = "xyz")))
        val response = Response(
            "response",
            output = listOf(ResponseItem.Message(role = MessageRole.Assistant, content = listOf(ContentItem.OutputText("hello"))), ResponseItem.Reasoning(encryptedContent = "ignored")),
            outputText = "hello",
        )
        assertEquals(3L, estimate.estimatedTokens(response)) // ceil((5 + 4 + 3) / 4)
        assertNull(ResponseOutputEstimate().estimatedTokens(response.copy(output = listOf(ResponseItem.Reasoning(encryptedContent = "ignored")), outputText = null)))

        val fallback = ResponseOutputEstimate()
        assertNull(fallback.estimatedTokens(Response(id = "unknown", output = listOf(ResponseItem.Reasoning(encryptedContent = "hidden")))))
        assertEquals(0L, fallback.estimatedTokens(Response(id = "empty", outputText = "")))
        fallback.observe(ResponsesStreamEvent.OutputTextDelta("msg", 1, 0, "first"))
        fallback.observe(ResponsesStreamEvent.OutputTextDelta("msg", 1, 0, "second"))
        fallback.observe(ResponsesStreamEvent.OutputTextDone("msg", 1, 0, "whole"))
        assertEquals(2L, fallback.estimatedTokens(Response(id = "delta")))
    }

    test("completed response retains adopted turn state across stateless calls with accurate diagnostics") {
        val storage = responseTpsStorage()
        val message = ResponseItem.Message(role = MessageRole.Assistant, content = listOf(ContentItem.OutputText("Done")))
        var requests = 0
        withTestExecution(storage, mock = {
            createResponse { request, onHeaders ->
                val n = ++requests
                assertFalse(request.store)
                assertNull(request.previousResponseId)
                onHeaders(OpenAiResponseHeaders("turn-$n", "request-$n"))
                flowOf(ObservedResponseEvent(ResponsesStreamEvent.OutputItemDone(0, message)), timedCompletion(Response(id = "response-$n", endTurn = true), 1L, 10L)).asObservedWireFlow()
            }
        }) {
            state.appendUserMessage(listOf(ContentItem.InputText("input")))
            for (n in 1..2) {
                assertEquals(RequestFinish.Finish, request())
                val f = storage.currentMainTrackFrontier()
                val responses = assertIs<ContinuationCursor.Responses>(storage.latestActiveContinuation(f.revertClock.value, f.mainTrackIndex)?.cursor)
                assertEquals("turn-1", responses.turnState)
                assertNull(responses.previousResponseId)
                val diag = requireNotNull(assertIs<LlmRequestMeta.Response>(storage.getLlmRequestMetaAtOrNull(f.mainTrackIndex)).diagnostics)
                assertEquals(n == 2, diag.turnStateSent)
                assertEquals(true, diag.turnStateReceived)
                assertEquals(n == 1, diag.turnStateAdopted)
                assertEquals(f.mainTrackIndex, storage.getCommitAtOrBefore(f.mainTrackIndex, setOf(AgentCommitType.LlmRequestMetaResponse))?.index)
            }
        }
    }

    test("usage accounting table: reported output, reasoning_removals, missing-usage estimation, and no-start completion") {
        for (reported in listOf(0L, 21L)) {
            val s = responseTpsStorage()
            val usage = TokenUsage(700, reported, 721)
            val stream = flowOf(timedCompletion(Response(id = "ok", outputText = "never estimate over genuine usage", usage = usage), reported, usage.totalTokens))
            withTestExecution(s, mock = { createResponse { stream.asObservedWireFlow() } }) {
                state.appendUserMessage(listOf(ContentItem.InputText("not model output")))
                assertEquals(RequestFinish.Finish, request())
            }
            val saved = assertIs<LlmRequestMeta.Response>(s.getLlmRequestMetaAtOrNull(s.latestIndex()))
            assertEquals(500_000L, saved.elapsedNanoseconds)
            assertEquals(reported, saved.outputTokens)
            assertEquals(usage, saved.usage)
            assertEquals(721L, saved.totalTokens)
        }

        for ((reported, expected) in listOf(
            mapOf("prefix_mismatch" to 2L, "turn_boundary" to 1L) to mapOf("prefix_mismatch" to 2L, "turn_boundary" to 1L),
            emptyMap<String, Long>() to null, null to null,
        )) {
            val s = responseTpsStorage()
            val stream = flowOf(ObservedResponseEvent(ResponsesStreamEvent.Completed(Response(id = "ok", usage = TokenUsage(100, 10, 110))), ObservedResponseCompletion(500.microseconds, 10L, 110L, reasoningRemovals = reported)))
            withTestExecution(s, mock = { createResponse { stream.asObservedWireFlow() } }) {
                state.appendUserMessage(listOf(ContentItem.InputText("check removals")))
                assertEquals(RequestFinish.Finish, request())
            }
            assertEquals(expected, assertIs<LlmRequestMeta.Response>(s.getLlmRequestMetaAtOrNull(s.latestIndex())).diagnostics?.reasoningRemovals)
        }

        for (reportedTotal in listOf(null, 670L)) {
            val s = responseTpsStorage()
            s.appendTestCommits(LlmRequestMeta.Usage(totalTokens = 330L))
            val msg = ResponseItem.Message(role = MessageRole.Assistant, content = listOf(ContentItem.OutputText("abcde")))
            val resp = Response(id = "estimated", outputText = "abcde", output = listOf(
                msg, ResponseItem.FunctionCall(name = "fixture", arguments = """{"k":"v"}""", callId = "function"),
                ResponseItem.CustomToolCall(name = "fixture", input = "xy", callId = "custom"), ResponseItem.Reasoning(encryptedContent = "hidden"),
            ))
            val stream = flowOf(ObservedResponseEvent(ResponsesStreamEvent.OutputTextDelta("msg", 0, 0, "abcde")), ObservedResponseEvent(ResponsesStreamEvent.OutputItemDone(0, msg)), timedCompletion(resp, null, reportedTotal))
            withTestExecution(s, mock = { createResponse { stream.asObservedWireFlow() } }) {
                state.appendUserMessage(listOf(ContentItem.InputText("never estimate me either")))
                assertEquals(RequestFinish.Continue, request())
            }
            val saved = assertIs<LlmRequestMeta.Response>(s.getLlmRequestMetaAtOrNull(s.latestIndex()))
            assertEquals(4L, saved.outputTokens) // ceil((5 + 9 + 2) / 4)
            assertNull(saved.usage)
            assertEquals(reportedTotal ?: 330L, saved.totalTokens)
        }

        val noStart = responseTpsStorage()
        withTestExecution(noStart, mock = { createResponse { flowOf(ResponsesStreamEvent.Completed(Response(id = "no-created", usage = TokenUsage(10, 0, 10)))) } }) {
            state.appendUserMessage(listOf(ContentItem.InputText("input")))
            assertEquals(RequestFinish.Finish, request())
        }
        assertNull(noStart.responseMeasurement())
        assertEquals(LlmRequestMeta.Usage(10), noStart.getLlmRequestMetaAtOrNull(noStart.latestIndex()))
        assertNull(noStart.latestActiveContinuation(noStart.currentHead().revertClock.value, noStart.latestIndex())?.cursor)
    }

    val completion = timedCompletion(Response(id = "response", outputText = "output"), 7L, 17L)
    val failure = ObservedResponseEvent(
        ResponsesStreamEvent.Failed(FailedResponse(id = "response", error = ResponseError(code = "invalid_request_error"))),
    )

    test("HTTP settles the first completion without reading a trailing failure") {
        val storage = responseTpsStorage()
        var readTail = false
        val stream = flow {
            emit(completion)
            readTail = true
            emit(failure)
        }
        withTestExecution(storage, mock = { createResponse { stream.asObservedWireFlow() } }) {
            state.appendUserMessage(listOf(ContentItem.InputText("input")))
            assertEquals(RequestFinish.Finish, request())
        }
        assertFalse(readTail)
        val saved = assertNotNull(storage.responseMeasurement())
        assertEquals(500_000L, saved.elapsedNanoseconds)
        assertEquals(7L, saved.outputTokens)
        assertEquals(17L, saved.totalTokens)
    }

    test("HTTP propagates the first failure without reading or recording a trailing completion") {
        val storage = responseTpsStorage()
        var readTail = false
        val stream = flow {
            emit(failure)
            readTail = true
            emit(completion)
        }
        withTestExecution(storage, mock = { createResponse { stream.asObservedWireFlow() } }) {
            state.appendUserMessage(listOf(ContentItem.InputText("input")))
            val thrown = assertFailsWith<IllegalStateException> { request() }
            val diagnostic = assertNotNull(assertIs<OpenAiFailureDiagnosticCarrier>(thrown).failureDiagnostic)
            assertEquals("invalid_request_error", diagnostic.errorCode)
            assertEquals("response", diagnostic.responseId)
        }
        assertFalse(readTail)
        assertNull(storage.responseMeasurement())
        assertNull(storage.latestActiveContinuation(storage.currentHead().revertClock.value, storage.latestIndex()))
    }

    test("WebSocket collection preserves duplicate and conflicting terminals for settlement checks") {
        for (tail in listOf(completion, failure)) {
            val delivered = mutableListOf<ObservedResponseEvent>()
            flowOf(completion, tail).asObservedWireFlow().collectResponseEvents(isWebSocket = { true }) {
                delivered += it
            }
            assertEquals(listOf(completion, tail), delivered)
        }
    }

    test("cancelling HTTP after partial output but before a terminal records no measurement or continuation") {
        val storage = responseTpsStorage()
        val delivered = CompletableDeferred<Unit>()
        val stream = flow {
            emit(ObservedResponseEvent(ResponsesStreamEvent.OutputTextDelta("msg", 0, 0, "partial")))
            delivered.complete(Unit)
            awaitCancellation()
        }
        withTimeout(5_000) {
            withTestExecution(storage, mock = { createResponse { stream.asObservedWireFlow() } }) {
                state.appendUserMessage(listOf(ContentItem.InputText("input")))
                val req = async {
                    assertFailsWith<CancellationException> { request() }
                }
                delivered.await()
                req.cancelAndJoin()
            }
        }
        assertNull(storage.responseMeasurement())
        assertNull(storage.latestActiveContinuation(storage.currentHead().revertClock.value, storage.latestIndex()))
    }
}

private fun responseTpsStorage() = InMemoryKodexAgentStorage(testResponsesSettings(model = OpenAiModelId("fixture")))
private fun timedCompletion(response: Response, outputTokens: Long?, totalTokens: Long?) =
    ObservedResponseEvent(ResponsesStreamEvent.Completed(response), ObservedResponseCompletion(500.microseconds, outputTokens, totalTokens))
private suspend fun InMemoryKodexAgentStorage.responseMeasurement(): LlmRequestMeta.Response? =
    getCommitAtOrBefore(latestIndex(), setOf(AgentCommitType.LlmRequestMetaResponse))?.commit as? LlmRequestMeta.Response
