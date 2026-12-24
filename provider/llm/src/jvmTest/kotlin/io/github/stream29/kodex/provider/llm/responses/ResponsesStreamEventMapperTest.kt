package io.github.stream29.kodex.provider.llm.responses

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.openai.*
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

val responsesStreamEventMapperTest by testSuite(compartment = { TestCompartment.Concurrent }) {
    test("stream controls map to nothing and unknown items leave other output indices intact") {
        val mapper = ResponsesStreamEventMapper()
        val control = ResponsesStreamEvent.Other(buildJsonObject { put("type", "codex.rate_limits") })
        assertTrue(mapper.map(control).isEmpty())
        assertTrue(mapper.map(ResponsesStreamEvent.OutputItemDone(0, ResponseItem.Other)).isEmpty())
        assertIs<AgentStreamEvent.UnknownItem>(
            mapper.map(ResponsesStreamEvent.OutputItemAdded(1, ResponseItem.Other)).single(),
        )
        assertEquals(
            listOf(AgentStreamEvent.ReasoningStarted()),
            mapper.map(ResponsesStreamEvent.OutputItemAdded(2, ResponseItem.Reasoning())),
        )
    }

    test("interleaved messages retain their phases and each output part gets a distinct slot") {
        val mapper = ResponsesStreamEventMapper()
        val commentary = ResponseItem.Message(ResponseItemId("comment"), MessageRole.Assistant, emptyList(), phase = MessagePhase.Commentary)
        val final = commentary.copy(id = ResponseItemId("final"), phase = MessagePhase.FinalAnswer)

        assertEquals(listOf(AgentStreamEvent.MessageStarted(phase = MessagePhase.Commentary)), mapper.map(ResponsesStreamEvent.OutputItemAdded(2, commentary)))
        assertEquals(listOf(AgentStreamEvent.MessageStarted(phase = MessagePhase.FinalAnswer)), mapper.map(ResponsesStreamEvent.OutputItemAdded(4, final)))

        val commentDelta = mapper.map(ResponsesStreamEvent.OutputTextDelta("comment", 2, 0, "In ")).single() as AgentStreamEvent.TextDelta
        val finalDelta = mapper.map(ResponsesStreamEvent.OutputTextDelta("final", 4, 0, "Done")).single() as AgentStreamEvent.TextDelta
        assertEquals("In ", commentDelta.delta)
        assertEquals("Done", finalDelta.delta)
        assertNotEquals(commentDelta.slot, finalDelta.slot)
        assertEquals(listOf(AgentStreamEvent.TextDelta(commentDelta.slot, "progress")), mapper.map(ResponsesStreamEvent.OutputTextDelta("comment", 2, 0, "progress")))
        assertEquals(listOf(AgentStreamEvent.TextReplace(finalDelta.slot, "Done.")), mapper.map(ResponsesStreamEvent.OutputTextDone("final", 4, 0, "Done.")))
        assertEquals(
            listOf(AgentStreamEvent.TextReplace(commentDelta.slot, "In progress")),
            mapper.map(ResponsesStreamEvent.OutputItemDone(2, commentary.copy(content = listOf(ContentItem.OutputText("In progress"))))),
        )
    }

    test("reasoning summary parts stay separate across items and from raw reasoning at the same index") {
        val mapper = ResponsesStreamEventMapper()
        val summary = ReasoningItemReasoningSummary.SummaryText("Checking")
        assertEquals(listOf(AgentStreamEvent.ReasoningStarted()), mapper.map(ResponsesStreamEvent.OutputItemAdded(0, ResponseItem.Reasoning())))
        val initial = mapper.map(ResponsesStreamEvent.ReasoningSummaryPartAdded("rs1", 0, 0, summary)).single() as AgentStreamEvent.ReasoningReplace
        val other = mapper.map(ResponsesStreamEvent.ReasoningSummaryTextDelta("rs2", 1, "Validating", 0)).single() as AgentStreamEvent.ReasoningDelta
        val raw = mapper.map(ResponsesStreamEvent.ReasoningTextDelta("rs1", 0, "Raw", 0)).single() as AgentStreamEvent.ReasoningDelta
        assertEquals("Checking", initial.text)
        assertEquals("Validating", other.delta)
        assertEquals("Raw", raw.delta)
        assertEquals(3, setOf(initial.slot, other.slot, raw.slot).size)
        assertEquals(listOf(AgentStreamEvent.ReasoningDelta(initial.slot, " result")), mapper.map(ResponsesStreamEvent.ReasoningSummaryTextDelta("rs1", 0, " result", 0)))
        assertEquals(listOf(AgentStreamEvent.ReasoningReplace(initial.slot, "Checking result")), mapper.map(ResponsesStreamEvent.ReasoningSummaryTextDone("rs1", 0, "Checking result", 0)))
    }

    test("interleaved tool deltas correlate by item ID or call ID, reject conflicts, and stop after completion") {
        val mapper = ResponsesStreamEventMapper()
        val custom = ResponseItem.CustomToolCall(ResponseItemId("custom-item"), callId = "custom-call", name = "patch", namespace = "files", input = "")
        val function = ResponseItem.FunctionCall(ResponseItemId("function-item"), name = "search", arguments = "{", callId = "function-call")
        assertEquals(listOf(AgentStreamEvent.ToolCallStarted("custom-call", "files.patch", "custom")), mapper.map(ResponsesStreamEvent.OutputItemAdded(1, custom)))
        assertEquals(listOf(AgentStreamEvent.ToolCallStarted("function-call", "search", "function", initialInput = "{")), mapper.map(ResponsesStreamEvent.OutputItemAdded(3, function)))
        assertEquals(listOf(AgentStreamEvent.ToolInputDelta("custom-call", "<path>")), mapper.map(ResponsesStreamEvent.ToolCallInputDelta(itemId = "custom-item", delta = "<path>")))
        assertEquals(
            listOf(AgentStreamEvent.ToolInputDelta("function-call", "\"q\":")),
            mapper.map(ResponsesStreamEvent.FunctionCallArgumentsDelta(
                outputIndex = 3, itemId = "function-item", delta = "\"q\":",
            )),
        )
        assertTrue(mapper.map(ResponsesStreamEvent.FunctionCallArgumentsDone(
            outputIndex = 3, callId = "function-call", arguments = "{\"q\":",
        )).isEmpty())
        assertTrue(mapper.map(ResponsesStreamEvent.ToolCallInputDone(
            outputIndex = 1, itemId = "custom-item", input = "<path>",
        )).isEmpty())
        assertEquals(listOf(AgentStreamEvent.ToolInputDelta("custom-call", "\n")), mapper.map(ResponsesStreamEvent.ToolCallInputDelta(callId = "custom-call", delta = "\n")))
        assertTrue(mapper.map(ResponsesStreamEvent.ToolCallInputDelta(delta = "unknown")).isEmpty())
        assertTrue(mapper.map(ResponsesStreamEvent.ToolCallInputDelta(itemId = "missing", delta = "unknown")).isEmpty())
        assertTrue(mapper.map(ResponsesStreamEvent.ToolCallInputDelta("custom-item", "function-call", "conflict")).isEmpty())
        assertTrue(mapper.map(ResponsesStreamEvent.OutputItemDone(1, custom.copy(input = "<path>\n"))).isEmpty())
        assertTrue(mapper.map(ResponsesStreamEvent.ToolCallInputDelta(callId = "custom-call", delta = "late")).isEmpty())
        assertEquals(listOf(AgentStreamEvent.ToolInputDelta("function-call", "1}")), mapper.map(ResponsesStreamEvent.OutputItemDone(3, function.copy(arguments = "{\"q\":1}"))))
    }

    test("completed-only items expose output once and tools without an initial item ID bind on first paired delta") {
        val m1 = ResponsesStreamEventMapper()
        val completedCall = ResponseItem.FunctionCall(name = "search", arguments = "{}", callId = "call")
        assertEquals(listOf(AgentStreamEvent.ToolCallStarted("call", "search", "function", initialInput = "{}")), m1.map(ResponsesStreamEvent.OutputItemDone(0, completedCall)))
        assertTrue(m1.map(ResponsesStreamEvent.OutputItemDone(0, completedCall)).isEmpty())

        val m2 = ResponsesStreamEventMapper()
        m2.map(ResponsesStreamEvent.OutputItemAdded(0, ResponseItem.CustomToolCall(callId = "call", name = "patch", input = "")))
        assertTrue(m2.map(ResponsesStreamEvent.ToolCallInputDelta(itemId = "item", delta = "unbound")).isEmpty())
        assertEquals(listOf(AgentStreamEvent.ToolInputDelta("call", "first")), m2.map(ResponsesStreamEvent.ToolCallInputDelta("item", "call", "first")))
        assertEquals(listOf(AgentStreamEvent.ToolInputDelta("call", "second")), m2.map(ResponsesStreamEvent.ToolCallInputDelta(itemId = "item", delta = "second")))
    }
}
