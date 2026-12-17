package io.github.stream29.kodex.agentstate.impl

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.openai.client.contract.*
import kotlinx.coroutines.*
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

    val completion = timedCompletion(Response(id = "response", outputText = "output"), 7L, 17L)
    val failure = ObservedResponseEvent(
        ResponsesStreamEvent.Failed(FailedResponse(id = "response", error = ResponseError(code = "invalid_request_error"))),
    )

    test("WebSocket collection preserves duplicate and conflicting terminals for settlement checks") {
        for (tail in listOf(completion, failure)) {
            val delivered = mutableListOf<ObservedResponseEvent>()
            flowOf(completion, tail).asObservedWireFlow().collectResponseEvents(isWebSocket = { true }) {
                delivered += it
            }
            assertEquals(listOf(completion, tail), delivered)
        }
    }
}

private fun timedCompletion(response: Response, outputTokens: Long?, totalTokens: Long?) =
    ObservedResponseEvent(ResponsesStreamEvent.Completed(response), ObservedResponseCompletion(500.microseconds, outputTokens, totalTokens))
