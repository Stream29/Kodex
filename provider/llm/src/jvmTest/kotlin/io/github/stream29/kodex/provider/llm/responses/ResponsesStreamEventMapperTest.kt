package io.github.stream29.kodex.provider.llm.responses

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.openai.*
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

val responsesStreamEventMapperTest by testSuite(compartment = { TestCompartment.Concurrent }) {
    test("stream controls map to nothing and unknown items are neither open nor ended") {
        val mapper = ResponsesStreamEventMapper()
        val control = ResponsesStreamEvent.Other(buildJsonObject { put("type", "codex.rate_limits") })
        assertTrue(mapper.map(control).isEmpty())
        assertTrue(mapper.map(ResponsesStreamEvent.OutputItemDone(0, ResponseItem.Other)).isEmpty())
        assertTrue(mapper.map(ResponsesStreamEvent.OutputItemAdded(0, ResponseItem.Message(role = MessageRole.Assistant, content = emptyList()))).isEmpty())
        assertIs<AgentStreamEvent.UnknownItem>(
            mapper.map(ResponsesStreamEvent.OutputItemAdded(1, ResponseItem.Other)).single(),
        )
        assertTrue(mapper.map(ResponsesStreamEvent.OutputItemDone(1, ResponseItem.Other)).isEmpty())
        assertTrue(mapper.map(ResponsesStreamEvent.OutputTextDelta("m", 1, 0, "ignored")).isEmpty())
        assertFalse(mapper.hasOpenItems())
        assertEquals(
            listOf(AgentStreamEvent.ReasoningStarted(outputIndex = 2)),
            mapper.map(ResponsesStreamEvent.OutputItemAdded(2, ResponseItem.Reasoning())),
        )
        assertTrue(mapper.hasOpenItems())
    }

    test("interleaved messages preserve source ownership, phases, slots, and reverse-order closing") {
        val mapper = ResponsesStreamEventMapper()
        val commentary = ResponseItem.Message(ResponseItemId("comment"), MessageRole.Assistant, emptyList(), phase = MessagePhase.Commentary)
        val final = commentary.copy(id = ResponseItemId("final"), phase = MessagePhase.FinalAnswer)

        assertEquals(
            listOf(AgentStreamEvent.MessageStarted(phase = MessagePhase.Commentary, outputIndex = 5)),
            mapper.map(ResponsesStreamEvent.OutputItemAdded(5, commentary)),
        )
        assertEquals(
            listOf(AgentStreamEvent.MessageStarted(phase = MessagePhase.FinalAnswer, outputIndex = 2)),
            mapper.map(ResponsesStreamEvent.OutputItemAdded(2, final)),
        )

        val commentDelta = mapper.map(ResponsesStreamEvent.OutputTextDelta("comment", 5, 0, "In ")).single() as AgentStreamEvent.TextDelta
        val finalDelta = mapper.map(ResponsesStreamEvent.OutputTextDelta("final", 2, 0, "Done")).single() as AgentStreamEvent.TextDelta
        val commentSlot1 = mapper.map(ResponsesStreamEvent.OutputTextDelta("comment", 5, 1, "!")).single() as AgentStreamEvent.TextDelta
        assertEquals(5L, commentDelta.outputIndex)
        assertEquals(2L, finalDelta.outputIndex)
        assertEquals(5L, commentSlot1.outputIndex)
        assertEquals("In ", commentDelta.delta)
        assertEquals("Done", finalDelta.delta)
        assertEquals(3, setOf(commentDelta.slot, finalDelta.slot, commentSlot1.slot).size)

        // Compatible duplicate Added keeps the item open and projects same-slot snapshots.
        assertEquals(
            listOf(AgentStreamEvent.TextReplace(commentDelta.slot, "In ", outputIndex = 5)),
            mapper.map(ResponsesStreamEvent.OutputItemAdded(5, commentary.copy(content = listOf(ContentItem.OutputText("In "))))),
        )
        assertEquals(
            listOf(AgentStreamEvent.TextDelta(commentDelta.slot, "progress", outputIndex = 5)),
            mapper.map(ResponsesStreamEvent.OutputTextDelta("comment", 5, 0, "progress")),
        )
        // OutputTextDone and ContentPartDone do not close an item.
        assertEquals(
            listOf(AgentStreamEvent.TextReplace(finalDelta.slot, "Done.", outputIndex = 2)),
            mapper.map(ResponsesStreamEvent.OutputTextDone("final", 2, 0, "Done.")),
        )
        assertEquals(
            listOf(AgentStreamEvent.TextReplace(finalDelta.slot, "Done.", outputIndex = 2)),
            mapper.map(ResponsesStreamEvent.ContentPartDone("final", 2, 0, ContentItem.OutputText("Done."))),
        )
        assertTrue(mapper.hasOpenItems())

        // Closing index 2 leaves index 5 open; late fragments for index 2 drop.
        assertEquals(
            listOf(
                AgentStreamEvent.TextReplace(finalDelta.slot, "Done.", outputIndex = 2),
                AgentStreamEvent.ItemEnded(2),
            ),
            mapper.map(ResponsesStreamEvent.OutputItemDone(2, final.copy(content = listOf(ContentItem.OutputText("Done."))))),
        )
        assertTrue(mapper.map(ResponsesStreamEvent.OutputTextDelta("final", 2, 0, "late")).isEmpty())
        assertTrue(mapper.map(ResponsesStreamEvent.OutputItemDone(2, final)).isEmpty())
        assertTrue(mapper.hasOpenItems())

        assertEquals(
            listOf(
                AgentStreamEvent.TextReplace(commentDelta.slot, "In progress", outputIndex = 5),
                AgentStreamEvent.ItemEnded(5),
            ),
            mapper.map(ResponsesStreamEvent.OutputItemDone(5, commentary.copy(content = listOf(ContentItem.OutputText("In progress"))))),
        )
        assertFalse(mapper.hasOpenItems())
        assertTrue(mapper.map(ResponsesStreamEvent.OutputItemAdded(5, commentary)).isEmpty())
    }

    test("same-phase messages, agent messages, and empty items maintain independent lifecycles") {
        val mapper = ResponsesStreamEventMapper()
        val first = ResponseItem.Message(ResponseItemId("m1"), MessageRole.Assistant, emptyList(), phase = MessagePhase.Commentary)
        val second = ResponseItem.Message(ResponseItemId("m2"), MessageRole.Assistant, emptyList(), phase = MessagePhase.Commentary)
        val agent = ResponseItem.AgentMessage(
            id = null,
            author = "child",
            recipient = "parent",
            content = listOf(
                AgentMessageInputContent.InputText("draft"),
                AgentMessageInputContent.EncryptedContent("opaque"),
            ),
        )

        assertEquals(listOf(AgentStreamEvent.MessageStarted(phase = MessagePhase.Commentary, outputIndex = 7)), mapper.map(ResponsesStreamEvent.OutputItemAdded(7, first)))
        assertEquals(listOf(AgentStreamEvent.MessageStarted(phase = MessagePhase.Commentary, outputIndex = 3)), mapper.map(ResponsesStreamEvent.OutputItemAdded(3, second)))
        val d1 = mapper.map(ResponsesStreamEvent.OutputTextDelta("m1", 7, 0, "first")).single() as AgentStreamEvent.TextDelta
        val d2 = mapper.map(ResponsesStreamEvent.OutputTextDelta("m2", 3, 0, "second")).single() as AgentStreamEvent.TextDelta
        assertNotEquals(d1.slot, d2.slot)
        assertEquals(listOf(AgentStreamEvent.ItemEnded(3)), mapper.map(ResponsesStreamEvent.OutputItemDone(3, second)))
        assertEquals(listOf(AgentStreamEvent.ItemEnded(7)), mapper.map(ResponsesStreamEvent.OutputItemDone(7, first)))

        val agentAdded = mapper.map(ResponsesStreamEvent.OutputItemAdded(9, agent))
        assertEquals(3, agentAdded.size)
        assertEquals(AgentStreamEvent.AgentMessageStarted("child", "parent", outputIndex = 9), agentAdded[0])
        val agentText = agentAdded[1] as AgentStreamEvent.TextReplace
        val agentEnc = agentAdded[2] as AgentStreamEvent.TextReplace
        assertEquals(9L, agentText.outputIndex)
        assertEquals("draft", agentText.text)
        assertTrue(agentText.isText)
        assertEquals(9L, agentEnc.outputIndex)
        assertEquals("[encrypted content]", agentEnc.text)
        assertFalse(agentEnc.isText)
        assertNotEquals(agentText.slot, agentEnc.slot)

        // AgentMessage accepts matching text fragments, rejects Message snapshots and ContentPart frames, and binds missing itemId.
        assertTrue(mapper.map(ResponsesStreamEvent.ContentPartAdded("a9", 9, 0, ContentItem.OutputText("bad"))).isEmpty())
        assertTrue(mapper.map(ResponsesStreamEvent.OutputItemDone(9, first.copy(id = ResponseItemId("a9")))).isEmpty())
        assertEquals(
            listOf(AgentStreamEvent.TextDelta(agentText.slot, "!", outputIndex = 9)),
            mapper.map(ResponsesStreamEvent.OutputTextDelta("a9", 9, 0, "!")),
        )
        assertTrue(mapper.map(ResponsesStreamEvent.OutputTextDelta("other", 9, 0, "bad")).isEmpty())
        assertEquals(
            listOf(
                AgentStreamEvent.TextReplace(agentText.slot, "draft!", outputIndex = 9),
                AgentStreamEvent.ItemEnded(9),
            ),
            mapper.map(ResponsesStreamEvent.OutputItemDone(9, agent.copy(id = ResponseItemId("a9"), content = listOf(AgentMessageInputContent.InputText("draft!"))))),
        )
        assertFalse(mapper.hasOpenItems())
    }

    test("different start and close orders keep per-item slot equality and balanced boundaries") {
        val itemA = ResponseItem.Message(ResponseItemId("a"), MessageRole.Assistant, emptyList(), phase = MessagePhase.Commentary)
        val itemB = ResponseItem.Message(ResponseItemId("b"), MessageRole.Assistant, emptyList(), phase = MessagePhase.FinalAnswer)
        val traces = listOf(
            listOf(
                ResponsesStreamEvent.OutputItemAdded(10, itemA),
                ResponsesStreamEvent.OutputItemAdded(4, itemB),
                ResponsesStreamEvent.OutputTextDelta("b", 4, 0, "B1"),
                ResponsesStreamEvent.OutputTextDelta("a", 10, 0, "A1"),
                ResponsesStreamEvent.OutputTextDelta("a", 10, 0, "A2"),
                ResponsesStreamEvent.OutputItemDone(4, itemB),
                ResponsesStreamEvent.OutputItemDone(10, itemA),
            ),
            listOf(
                ResponsesStreamEvent.OutputItemAdded(4, itemB),
                ResponsesStreamEvent.OutputItemAdded(10, itemA),
                ResponsesStreamEvent.OutputTextDelta("a", 10, 0, "A1"),
                ResponsesStreamEvent.OutputTextDelta("b", 4, 0, "B1"),
                ResponsesStreamEvent.OutputTextDelta("a", 10, 0, "A2"),
                ResponsesStreamEvent.OutputItemDone(10, itemA),
                ResponsesStreamEvent.OutputItemDone(4, itemB),
            ),
        )
        for (trace in traces) {
            val mapper = ResponsesStreamEventMapper()
            val emitted = trace.flatMap(mapper::map)
            assertFalse(mapper.hasOpenItems())
            val aDeltas = emitted.filterIsInstance<AgentStreamEvent.TextDelta>().filter { it.outputIndex == 10L }
            val bDeltas = emitted.filterIsInstance<AgentStreamEvent.TextDelta>().filter { it.outputIndex == 4L }
            assertEquals(listOf("A1", "A2"), aDeltas.map { it.delta })
            assertEquals(listOf("B1"), bDeltas.map { it.delta })
            assertEquals(1, aDeltas.map { it.slot }.toSet().size)
            assertNotEquals(aDeltas.first().slot, bDeltas.single().slot)
            for (index in listOf(4L, 10L)) {
                val startPos = emitted.indexOfFirst { it is AgentStreamEvent.MessageStarted && it.outputIndex == index }
                val endPos = emitted.indexOfFirst { it is AgentStreamEvent.ItemEnded && it.outputIndex == index }
                assertTrue(startPos >= 0 && endPos > startPos)
            }
        }
    }

    test("reasoning summary parts stay separate across items and from raw reasoning at index zero") {
        val mapper = ResponsesStreamEventMapper()
        val summary = ReasoningItemReasoningSummary.SummaryText("Checking")
        assertEquals(
            listOf(AgentStreamEvent.ReasoningStarted(outputIndex = 0)),
            mapper.map(ResponsesStreamEvent.OutputItemAdded(0, ResponseItem.Reasoning())),
        )
        val initial = mapper.map(ResponsesStreamEvent.ReasoningSummaryPartAdded("rs1", 0, 0, summary)).single() as AgentStreamEvent.ReasoningReplace
        val other = mapper.map(ResponsesStreamEvent.ReasoningSummaryTextDelta("rs2", 1, "Validating", 0)).single() as AgentStreamEvent.ReasoningDelta
        val raw = mapper.map(ResponsesStreamEvent.ReasoningTextDelta("rs1", 0, "Raw", 0)).single() as AgentStreamEvent.ReasoningDelta
        assertEquals(0L, initial.outputIndex)
        assertEquals(1L, other.outputIndex)
        assertEquals(0L, raw.outputIndex)
        assertEquals("Checking", initial.text)
        assertEquals("Validating", other.delta)
        assertEquals("Raw", raw.delta)
        assertEquals(3, setOf(initial.slot, other.slot, raw.slot).size)
        assertEquals(
            listOf(AgentStreamEvent.ReasoningDelta(initial.slot, " result", outputIndex = 0)),
            mapper.map(ResponsesStreamEvent.ReasoningSummaryTextDelta("rs1", 0, " result", 0)),
        )
        assertEquals(
            listOf(AgentStreamEvent.ReasoningReplace(initial.slot, "Checking result", outputIndex = 0)),
            mapper.map(ResponsesStreamEvent.ReasoningSummaryTextDone("rs1", 0, "Checking result", 0)),
        )
        assertEquals(
            listOf(AgentStreamEvent.ReasoningReplace(raw.slot, "Raw!", outputIndex = 0)),
            mapper.map(ResponsesStreamEvent.ReasoningTextDone("rs1", 0, "Raw!", 0)),
        )
        // Done fragments do not close reasoning; only matching OutputItemDone does.
        assertTrue(mapper.hasOpenItems())
        assertTrue(mapper.map(ResponsesStreamEvent.OutputTextDelta("rs1", 0, 0, "wrong-kind")).isEmpty())
        assertTrue(mapper.map(ResponsesStreamEvent.ReasoningTextDelta("wrong-id", 0, "bad", 0)).isEmpty())
        assertEquals(
            listOf(
                AgentStreamEvent.ReasoningReplace(initial.slot, "Checking result", outputIndex = 0),
                AgentStreamEvent.ReasoningReplace(raw.slot, "Raw!", outputIndex = 0),
                AgentStreamEvent.ItemEnded(0),
            ),
            mapper.map(
                ResponsesStreamEvent.OutputItemDone(
                    0,
                    ResponseItem.Reasoning(
                        id = ResponseItemId("rs1"),
                        summary = listOf(ReasoningItemReasoningSummary.SummaryText("Checking result")),
                        content = listOf(ReasoningItemContent.ReasoningText("Raw!")),
                    ),
                ),
            ),
        )
        // Orphan index 1 was never opened, so hasOpenItems is false.
        assertFalse(mapper.hasOpenItems())
        assertTrue(mapper.map(ResponsesStreamEvent.ReasoningTextDelta("rs1", 0, "late", 0)).isEmpty())
    }

    test("orphan fragments propagate outputIndex without opening items and conflicts leave live items intact") {
        val mapper = ResponsesStreamEventMapper()
        val orphan = mapper.map(ResponsesStreamEvent.OutputTextDelta("ghost", 8, 0, "preview")).single() as AgentStreamEvent.TextDelta
        assertEquals(8L, orphan.outputIndex)
        assertEquals("preview", orphan.delta)
        assertFalse(mapper.hasOpenItems())

        val owner = ResponseItem.Message(ResponseItemId("taken"), MessageRole.Assistant, emptyList(), phase = MessagePhase.Commentary)
        val anonymous = ResponseItem.Message(id = null, role = MessageRole.Assistant, content = emptyList(), phase = MessagePhase.FinalAnswer)
        mapper.map(ResponsesStreamEvent.OutputItemAdded(1, owner))
        mapper.map(ResponsesStreamEvent.OutputItemAdded(2, anonymous))

        // Binding an itemId already held by another item fails without mutating the anonymous item.
        assertTrue(mapper.map(ResponsesStreamEvent.OutputTextDelta("taken", 2, 0, "steal")).isEmpty())
        assertTrue(mapper.map(ResponsesStreamEvent.OutputItemDone(2, anonymous.copy(id = ResponseItemId("taken")))).isEmpty())
        // Wrong itemId and wrong kind on Done leave item 1 open until its matching Done arrives.
        assertTrue(mapper.map(ResponsesStreamEvent.OutputItemDone(1, owner.copy(id = ResponseItemId("other")))).isEmpty())
        assertTrue(mapper.map(ResponsesStreamEvent.OutputItemDone(1, ResponseItem.Reasoning(id = ResponseItemId("taken")))).isEmpty())
        assertTrue(mapper.hasOpenItems())

        val ownDelta = mapper.map(ResponsesStreamEvent.OutputTextDelta("fresh", 2, 0, "ok")).single() as AgentStreamEvent.TextDelta
        assertEquals(2L, ownDelta.outputIndex)
        assertEquals(listOf(AgentStreamEvent.ItemEnded(1)), mapper.map(ResponsesStreamEvent.OutputItemDone(1, owner)))
        assertTrue(mapper.map(ResponsesStreamEvent.OutputItemDone(2, anonymous.copy(id = ResponseItemId("taken")))).isEmpty())
        assertEquals(listOf(AgentStreamEvent.ItemEnded(2)), mapper.map(ResponsesStreamEvent.OutputItemDone(2, anonymous.copy(id = ResponseItemId("fresh")))))
        assertFalse(mapper.hasOpenItems())
    }

    test("interleaved tool deltas correlate by index or unique identity, reject conflicts, and close only on ItemDone") {
        val mapper = ResponsesStreamEventMapper()
        val custom = ResponseItem.CustomToolCall(ResponseItemId("custom-item"), callId = "custom-call", name = "patch", namespace = "files", input = "")
        val function = ResponseItem.FunctionCall(ResponseItemId("function-item"), name = "search", arguments = "{", callId = "function-call")
        assertEquals(
            listOf(AgentStreamEvent.ToolCallStarted("custom-call", "files.patch", "custom", outputIndex = 1)),
            mapper.map(ResponsesStreamEvent.OutputItemAdded(1, custom)),
        )
        assertEquals(
            listOf(AgentStreamEvent.ToolCallStarted("function-call", "search", "function", initialInput = "{", outputIndex = 3)),
            mapper.map(ResponsesStreamEvent.OutputItemAdded(3, function)),
        )
        assertEquals(
            listOf(AgentStreamEvent.ToolInputDelta("custom-call", "<path>", outputIndex = 1)),
            mapper.map(ResponsesStreamEvent.ToolCallInputDelta(itemId = "custom-item", delta = "<path>")),
        )
        assertEquals(
            listOf(AgentStreamEvent.ToolInputDelta("function-call", "\"q\":", outputIndex = 3)),
            mapper.map(
                ResponsesStreamEvent.FunctionCallArgumentsDelta(
                    outputIndex = 3, itemId = "function-item", delta = "\"q\":",
                ),
            ),
        )
        assertTrue(
            mapper.map(
                ResponsesStreamEvent.FunctionCallArgumentsDone(
                    outputIndex = 3, callId = "function-call", arguments = "{\"q\":",
                ),
            ).isEmpty(),
        )
        assertTrue(
            mapper.map(
                ResponsesStreamEvent.ToolCallInputDone(
                    outputIndex = 1, itemId = "custom-item", input = "<path>",
                ),
            ).isEmpty(),
        )
        assertEquals(
            listOf(AgentStreamEvent.ToolInputDelta("custom-call", "\n", outputIndex = 1)),
            mapper.map(ResponsesStreamEvent.ToolCallInputDelta(callId = "custom-call", delta = "\n")),
        )
        assertTrue(mapper.map(ResponsesStreamEvent.ToolCallInputDelta(delta = "unknown")).isEmpty())
        assertTrue(mapper.map(ResponsesStreamEvent.ToolCallInputDelta(itemId = "missing", delta = "unknown")).isEmpty())
        assertTrue(mapper.map(ResponsesStreamEvent.ToolCallInputDelta("custom-item", "function-call", "conflict")).isEmpty())
        assertTrue(mapper.map(ResponsesStreamEvent.OutputItemDone(1, custom.copy(callId = "wrong-call"))).isEmpty())
        assertTrue(mapper.map(ResponsesStreamEvent.OutputItemDone(1, function.copy(id = ResponseItemId("custom-item"), callId = "custom-call"))).isEmpty())
        assertEquals(
            listOf(AgentStreamEvent.ItemEnded(1)),
            mapper.map(ResponsesStreamEvent.OutputItemDone(1, custom.copy(input = "<path>\n"))),
        )
        assertTrue(mapper.map(ResponsesStreamEvent.ToolCallInputDelta(callId = "custom-call", delta = "late")).isEmpty())
        assertTrue(mapper.hasOpenItems())
        assertEquals(
            listOf(
                AgentStreamEvent.ToolInputDelta("function-call", "1}", outputIndex = 3),
                AgentStreamEvent.ItemEnded(3),
            ),
            mapper.map(ResponsesStreamEvent.OutputItemDone(3, function.copy(arguments = "{\"q\":1}"))),
        )
        assertFalse(mapper.hasOpenItems())
    }

    test("same-kind tools sharing identity reject ambiguous keyless input after close while explicit index still routes") {
        val mapper = ResponsesStreamEventMapper()
        val toolA = ResponseItem.CustomToolCall(ResponseItemId("ia"), callId = "shared", name = "patch", input = "")
        val toolB = ResponseItem.CustomToolCall(ResponseItemId("ib"), callId = "shared", name = "patch", input = "")
        mapper.map(ResponsesStreamEvent.OutputItemAdded(1, toolA))
        mapper.map(ResponsesStreamEvent.OutputItemAdded(4, toolB))
        assertEquals(listOf(AgentStreamEvent.ItemEnded(1)), mapper.map(ResponsesStreamEvent.OutputItemDone(1, toolA)))

        assertTrue(mapper.map(ResponsesStreamEvent.ToolCallInputDelta(callId = "shared", delta = "ambiguous")).isEmpty())
        assertEquals(
            listOf(AgentStreamEvent.ToolInputDelta("shared", "ok", outputIndex = 4)),
            mapper.map(ResponsesStreamEvent.ToolCallInputDelta(outputIndex = 4, callId = "shared", delta = "ok")),
        )
        assertTrue(mapper.map(ResponsesStreamEvent.ToolCallInputDelta(outputIndex = 1, callId = "shared", delta = "closed")).isEmpty())
        assertTrue(mapper.map(ResponsesStreamEvent.ToolCallInputDelta(outputIndex = 4, itemId = "ia", callId = "shared", delta = "mismatch")).isEmpty())

        // Sharing itemId x across two same-kind tools behaves identically.
        val mapperByItem = ResponsesStreamEventMapper()
        val byItemA = ResponseItem.CustomToolCall(ResponseItemId("x"), callId = "c1", name = "patch", input = "")
        val byItemB = ResponseItem.CustomToolCall(ResponseItemId("x"), callId = "c2", name = "patch", input = "")
        mapperByItem.map(ResponsesStreamEvent.OutputItemAdded(2, byItemA))
        mapperByItem.map(ResponsesStreamEvent.OutputItemAdded(5, byItemB))
        assertEquals(listOf(AgentStreamEvent.ItemEnded(2)), mapperByItem.map(ResponsesStreamEvent.OutputItemDone(2, byItemA)))
        assertTrue(mapperByItem.map(ResponsesStreamEvent.ToolCallInputDelta(itemId = "x", delta = "ambiguous")).isEmpty())
        assertEquals(
            listOf(AgentStreamEvent.ToolInputDelta("c2", "ok", outputIndex = 5)),
            mapperByItem.map(ResponsesStreamEvent.ToolCallInputDelta(outputIndex = 5, itemId = "x", delta = "ok")),
        )
    }

    test("completed-only items, anonymous tools gaining ids, paired binding, and single-open web search status") {
        val m1 = ResponsesStreamEventMapper()
        val completedCall = ResponseItem.FunctionCall(name = "search", arguments = "{}", callId = "call")
        assertEquals(
            listOf(
                AgentStreamEvent.ToolCallStarted("call", "search", "function", initialInput = "{}", outputIndex = 0),
                AgentStreamEvent.ItemEnded(0),
            ),
            m1.map(ResponsesStreamEvent.OutputItemDone(0, completedCall)),
        )
        assertFalse(m1.hasOpenItems())
        assertTrue(m1.map(ResponsesStreamEvent.OutputItemDone(0, completedCall)).isEmpty())

        val completedMsg = ResponseItem.Message(ResponseItemId("cm"), MessageRole.Assistant, listOf(ContentItem.OutputText("only")), phase = MessagePhase.FinalAnswer)
        val msgEvents = m1.map(ResponsesStreamEvent.OutputItemDone(2, completedMsg))
        assertEquals(3, msgEvents.size)
        assertEquals(AgentStreamEvent.MessageStarted(phase = MessagePhase.FinalAnswer, outputIndex = 2), msgEvents[0])
        assertEquals("only", (msgEvents[1] as AgentStreamEvent.TextReplace).text)
        assertEquals(2L, (msgEvents[1] as AgentStreamEvent.TextReplace).outputIndex)
        assertEquals(AgentStreamEvent.ItemEnded(2), msgEvents[2])

        val m2 = ResponsesStreamEventMapper()
        m2.map(ResponsesStreamEvent.OutputItemAdded(0, ResponseItem.CustomToolCall(callId = "call", name = "patch", input = "")))
        assertTrue(m2.map(ResponsesStreamEvent.ToolCallInputDelta(itemId = "item", delta = "unbound")).isEmpty())
        assertEquals(
            listOf(AgentStreamEvent.ToolInputDelta("call", "first", outputIndex = 0)),
            m2.map(ResponsesStreamEvent.ToolCallInputDelta("item", "call", "first")),
        )
        assertEquals(
            listOf(AgentStreamEvent.ToolInputDelta("call", "second", outputIndex = 0)),
            m2.map(ResponsesStreamEvent.ToolCallInputDelta(itemId = "item", delta = "second")),
        )

        // Anonymous tool gaining ids on Done closes compatibly without synthesizing tail input.
        val m3 = ResponsesStreamEventMapper()
        val anonSearch = ResponseItem.ServerToolSearchCall(id = null, arguments = buildJsonObject { put("q", "a") })
        assertEquals(
            listOf(AgentStreamEvent.ToolCallStarted(null, "tool_search", "server_tool_search", initialInput = """{"q":"a"}""", outputIndex = 3)),
            m3.map(ResponsesStreamEvent.OutputItemAdded(3, anonSearch)),
        )
        assertEquals(
            listOf(AgentStreamEvent.ItemEnded(3)),
            m3.map(ResponsesStreamEvent.OutputItemDone(3, anonSearch.copy(id = ResponseItemId("ts-3"), arguments = buildJsonObject { put("q", "ab") }))),
        )
        assertFalse(m3.hasOpenItems())

        val anonShell = ResponseItem.LocalShellCall(id = null, callId = null, status = LocalShellStatus.InProgress, action = LocalShellAction.Exec(listOf("pwd")))
        assertEquals(
            listOf(AgentStreamEvent.ToolCallStarted(null, "local_shell", "local_shell", status = "inprogress", outputIndex = 4)),
            m3.map(ResponsesStreamEvent.OutputItemAdded(4, anonShell)),
        )
        assertEquals(
            listOf(AgentStreamEvent.ItemEnded(4)),
            m3.map(ResponsesStreamEvent.OutputItemDone(4, anonShell.copy(id = ResponseItemId("sh-4"), callId = "call-4", status = LocalShellStatus.Completed))),
        )
        assertFalse(m3.hasOpenItems())

        // Web search status fires only when it is the sole open tool; closed neighbors do not suppress it.
        val m4 = ResponsesStreamEventMapper()
        m4.map(ResponsesStreamEvent.OutputItemAdded(0, ResponseItem.CustomToolCall(ResponseItemId("c0"), callId = "c0", name = "patch", input = "")))
        m4.map(ResponsesStreamEvent.OutputItemAdded(2, ResponseItem.WebSearchCall(id = ResponseItemId("ws2"))))
        assertTrue(m4.map(ResponsesStreamEvent.WebSearchCallSearching("ws2", 2)).isEmpty())
        assertEquals(listOf(AgentStreamEvent.ItemEnded(0)), m4.map(ResponsesStreamEvent.OutputItemDone(0, ResponseItem.CustomToolCall(ResponseItemId("c0"), callId = "c0", name = "patch", input = ""))))
        assertEquals(listOf(AgentStreamEvent.ToolStatusChanged("searching")), m4.map(ResponsesStreamEvent.WebSearchCallSearching("ws2", 2)))
        assertEquals(listOf(AgentStreamEvent.ItemEnded(2)), m4.map(ResponsesStreamEvent.OutputItemDone(2, ResponseItem.WebSearchCall(id = ResponseItemId("ws2")))))
        assertTrue(m4.map(ResponsesStreamEvent.WebSearchCallCompleted("ws2", 2)).isEmpty())
    }
}
