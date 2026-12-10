package io.github.stream29.kodex.agentstate.impl

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import kotlin.test.assertEquals
import kotlin.test.assertNull

val responseOutputProjectionTest by testSuite {
    test("terminal output, streamed text, reasoning and tools each contribute at most once") {
        val estimate = ResponseOutputEstimate()
        estimate.observe(ResponsesStreamEvent.OutputTextDelta("msg", 0, 0, "stale delta"))
        estimate.observe(ResponsesStreamEvent.ContentPartDone("msg", 0, 0, ContentItem.OutputText("abcd")))
        estimate.observe(ResponsesStreamEvent.ReasoningSummaryTextDelta("reason", 1, "summary", 0))
        estimate.observe(ResponsesStreamEvent.ReasoningTextDone("reason", 1, "1234", 0))
        estimate.observe(ResponsesStreamEvent.OutputItemDone(2, ResponseItem.CustomToolCall(
            name = "fixture", callId = "tool", input = "xyz",
        )))

        val response = Response("response", output = listOf(
            ResponseItem.Message(role = MessageRole.Assistant, content = listOf(ContentItem.OutputText("hello"))),
            ResponseItem.Reasoning(encryptedContent = "ignored"),
        ), outputText = "hello")
        assertEquals(3L, estimate.estimatedTokens(response)) // ceil((5 + 4 + 3) / 4)
        assertNull(ResponseOutputEstimate().estimatedTokens(response.copy(
            output = listOf(ResponseItem.Reasoning(encryptedContent = "ignored")), outputText = null,
        )))
    }
}
