package io.github.stream29.kodex.frontend.component.history.viewmodel

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStream
import kotlinx.coroutines.Job
import io.github.stream29.kodex.app.history.contract.HistoryStreamingItem
import io.github.stream29.kodex.app.history.contract.HistoryStreamingKind
import io.github.stream29.kodex.app.history.contract.HistoryStreamingOutput
import io.github.stream29.kodex.app.history.contract.HistoryStreamingPart
import io.github.stream29.kodex.app.history.contract.HistoryStreamingSegment
import io.github.stream29.kodex.app.history.contract.hasLeadingOpenWork
import io.github.stream29.kodex.app.history.contract.projectSegments
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.rpc.models.StreamingDelta
import kotlin.test.*

private val modelStream = TurnStream(RevertClock(0L), TurnClock(1L), "model-flow", 0L)

private fun started(index: UInt) = StreamingDelta.PartStarted(index)
private fun ended(index: UInt) = StreamingDelta.PartEnded(index)
private fun reasoning(index: UInt, text: String) = StreamingDelta.ReasoningDelta(index, text)
private fun message(index: UInt, phase: MessagePhase, text: String) = StreamingDelta.MessageDelta(index, phase, text)
private fun tool(index: UInt, callId: String, toolName: String, argsDelta: String) = StreamingDelta.ToolCallDelta(index, callId, toolName, argsDelta)

private fun expectedParts(deltas: List<StreamingDelta>): List<HistoryStreamingPart> {
    val order = deltas.filterIsInstance<StreamingDelta.PartStarted>().map { it.partIndex }
    val byIndex = deltas.filter { it !is StreamingDelta.PartStarted && it !is StreamingDelta.PartEnded }.groupBy { it.partIndex }
    return order.mapNotNull { index ->
        val payloads = byIndex[index] ?: return@mapNotNull null
        when (val first = payloads.first()) {
            is StreamingDelta.ReasoningDelta -> HistoryStreamingPart.Reasoning(index, payloads.joinToString("") { (it as StreamingDelta.ReasoningDelta).text })
            is StreamingDelta.MessageDelta -> HistoryStreamingPart.Message(index, first.phase, payloads.joinToString("") { (it as StreamingDelta.MessageDelta).text })
            is StreamingDelta.ToolCallDelta -> HistoryStreamingPart.ToolCall(index, first.callId, first.toolName, payloads.joinToString("") { (it as StreamingDelta.ToolCallDelta).argsDelta })
            else -> error("unexpected payload")
        }
    }
}

private fun StreamingPartFolder.applyBatch(deltas: List<StreamingDelta>): List<HistoryStreamingPart>? {
    var changed = false
    for (delta in deltas) if (apply(delta)) changed = true
    return if (changed) snapshot() else null
}

private fun HistoryStreamingOutput.item() = HistoryStreamingItem.Output(HistoryStreamingKind.Unknown, noLegacyStreamEvents, this)

val streamingPartsModelTest by testSuite {
    test("folds indexed parts in start order across batches") {
        val deltas = listOf(
            started(0u), started(1u),
            tool(1u, "call-1", "tool-1", ""),
            tool(0u, "call-0", "tool-0", "a"),
            tool(0u, "call-0", "tool-0", "b"),
            ended(0u),
        )
        val full = assertNotNull(StreamingPartFolder().applyBatch(deltas))
        assertEquals(expectedParts(deltas), full)
        assertEquals(HistoryStreamingPart.ToolCall(0u, "call-0", "tool-0", "ab"), full[0])
        assertEquals(HistoryStreamingPart.ToolCall(1u, "call-1", "tool-1", ""), full[1])

        val split = StreamingPartFolder()
        val first = assertNotNull(split.applyBatch(deltas.subList(0, 3)))
        assertEquals(expectedParts(deltas.subList(0, 3)), first)
        val second = assertNotNull(split.applyBatch(deltas.subList(3, 4)))
        assertEquals(expectedParts(deltas.subList(0, 4)), second)
        val secondSnapshot = HistoryStreamingOutput(modelStream, second)
        val secondSegments = secondSnapshot.item().projectSegments()
        val third = assertNotNull(split.applyBatch(deltas.subList(4, 6)))
        assertEquals(full, third)
        assertEquals(expectedParts(deltas.subList(0, 4)), secondSnapshot.parts)
        assertEquals(secondSegments, secondSnapshot.item().projectSegments())
    }

    test("stages pending fragments and interleaves kinds across batches") {
        val batch1 = listOf(
            started(0u), started(1u), started(2u), started(3u),
            reasoning(0u, "a"), reasoning(0u, "b"), reasoning(0u, "c"), reasoning(0u, ""), reasoning(0u, "d"),
            message(1u, MessagePhase.Commentary, "m1"),
            tool(2u, "call-2", "tool-2", "t2a"), tool(3u, "call-3", "tool-3", ""),
            message(1u, MessagePhase.Commentary, ""),
            tool(2u, "call-2", "tool-2", "t2b"),
        )
        val batch2 = listOf(
            started(4u), started(5u), started(6u),
            message(4u, MessagePhase.Commentary, "m4"), message(5u, MessagePhase.FinalAnswer, "m5"),
            reasoning(6u, "r6"),
        )
        val batch3 = listOf(
            message(4u, MessagePhase.Commentary, "!"), reasoning(6u, "x"), reasoning(6u, "y"),
            started(7u), tool(7u, "call-7", "tool-7", ""),
            ended(0u), ended(2u),
        )
        val folder = StreamingPartFolder()
        val first = assertNotNull(folder.applyBatch(batch1))
        assertEquals(expectedParts(batch1), first)
        assertEquals(HistoryStreamingPart.Reasoning(0u, "abcd"), first[0])
        val second = assertNotNull(folder.applyBatch(batch2))
        assertEquals(expectedParts(batch1 + batch2), second)
        val secondSnapshot = HistoryStreamingOutput(modelStream, second)
        val secondSegments = secondSnapshot.item().projectSegments()
        val third = assertNotNull(folder.applyBatch(batch3))
        assertEquals(expectedParts(batch1 + batch2 + batch3), third)
        assertEquals(HistoryStreamingPart.Reasoning(6u, "r6xy"), third[6])
        assertEquals(expectedParts(batch1 + batch2), secondSnapshot.parts)
        assertEquals(secondSegments, secondSnapshot.item().projectSegments())
    }

    test("handles empty payloads, boundaries and invalid sequences") {
        val boundary = StreamingPartFolder()
        assertNull(boundary.applyBatch(listOf(started(0u))))
        assertNull(boundary.applyBatch(listOf(ended(0u))))
        assertEquals(listOf(HistoryStreamingPart.Reasoning(1u, "ok")), assertNotNull(boundary.applyBatch(listOf(started(1u), reasoning(1u, "ok")))))

        val tool = StreamingPartFolder()
        val empty = assertNotNull(tool.applyBatch(listOf(started(0u), tool(0u, "call-0", "tool-0", ""))))
        assertEquals(listOf(HistoryStreamingPart.ToolCall(0u, "call-0", "tool-0", "")), empty)
        assertEquals(empty, assertNotNull(tool.applyBatch(listOf(tool(0u, "call-0", "tool-0", "")))))
        assertEquals(listOf(HistoryStreamingPart.ToolCall(0u, "call-0", "tool-0", "x")), assertNotNull(tool.applyBatch(listOf(tool(0u, "call-0", "tool-0", "x")))))
        assertEquals(listOf(HistoryStreamingPart.ToolCall(0u, "call-0", "tool-0", "xy")), assertNotNull(tool.applyBatch(listOf(tool(0u, "call-0", "tool-0", "y")))))

        val closed = StreamingPartFolder()
        val payload = listOf(started(0u), tool(0u, "call-0", "tool-0", "t"))
        assertNotNull(closed.applyBatch(payload))
        assertNull(closed.applyBatch(listOf(ended(0u))))
        assertEquals(expectedParts(payload + ended(0u) + started(1u) + reasoning(1u, "r")), assertNotNull(closed.applyBatch(listOf(started(1u), reasoning(1u, "r")))))

        val invalid = listOf(
            listOf(started(1u)),
            listOf(ended(0u)),
            listOf(started(0u), started(2u)),
            listOf(started(0u), ended(0u), started(0u)),
            listOf(started(0u), reasoning(0u, "a"), ended(0u), ended(0u)),
            listOf(started(0u), reasoning(0u, "a"), ended(0u), reasoning(0u, "")),
            listOf(started(0u), reasoning(0u, "a"), message(0u, MessagePhase.Commentary, "")),
            listOf(started(0u), message(0u, MessagePhase.Commentary, "a"), message(0u, MessagePhase.FinalAnswer, "")),
            listOf(started(0u), tool(0u, "call-0", "tool-0", "a"), tool(0u, "call-x", "tool-0", "")),
            listOf(started(0u), tool(0u, "call-0", "tool-0", "a"), tool(0u, "call-0", "tool-x", "")),
        )
        for (deltas in invalid) {
            assertFailsWith<InvalidHistoryStreamFrame> { StreamingPartFolder().applyBatch(deltas) }
        }
    }

    test("projects shared ordered segments, stable ordinary lists and isolated subsets") {
        val deltas = listOf(
            started(0u), started(1u), started(2u), started(3u), started(4u), started(5u), started(6u),
            reasoning(0u, "r0"), message(1u, MessagePhase.Commentary, "m1"), message(2u, MessagePhase.FinalAnswer, "m2"),
            tool(3u, "call-3", "tool-3", "t3"), tool(4u, "call-4", "tool-4", "t4"),
            message(5u, MessagePhase.Commentary, "m5"), reasoning(6u, "r6"),
        )
        val parts = assertNotNull(StreamingPartFolder().applyBatch(deltas))
        val expected = expectedParts(deltas)
        assertEquals(expected, parts)
        val segments = listOf(
            HistoryStreamingSegment.Work(listOf(expected[0]), null),
            HistoryStreamingSegment.Message(expected[1] as HistoryStreamingPart.Message, true),
            HistoryStreamingSegment.Message(expected[2] as HistoryStreamingPart.Message, false),
            HistoryStreamingSegment.Work(listOf(expected[3], expected[4]), 2u),
            HistoryStreamingSegment.Message(expected[5] as HistoryStreamingPart.Message, true),
            HistoryStreamingSegment.Work(listOf(expected[6]), 5u),
        )
        val snapshot = HistoryStreamingOutput(modelStream, parts)
        val snapshotItem = snapshot.item()
        assertEquals(segments, snapshotItem.projectSegments())
        assertEquals(snapshotItem.projectSegments(), segments)
        assertTrue(snapshotItem.hasLeadingOpenWork())
        val plain = HistoryStreamingOutput(modelStream, expected)
        assertEquals(snapshot, plain)
        assertEquals(plain, snapshot)

        val shuffled = listOf(expected[4], expected[1], expected[6], expected[0], expected[5], expected[2], expected[3])
        assertEquals(segments, HistoryStreamingOutput(modelStream, shuffled).item().projectSegments())
        val tieA = HistoryStreamingPart.Reasoning(7u, "first")
        val tieB = HistoryStreamingPart.Reasoning(7u, "second")
        val tied = HistoryStreamingOutput(modelStream, listOf(tieB, HistoryStreamingPart.Reasoning(3u, "lead"), tieA)).item()
        assertEquals(listOf(HistoryStreamingSegment.Work(listOf(HistoryStreamingPart.Reasoning(3u, "lead"), tieB, tieA), null)), tied.projectSegments())

        val messageSubset = snapshot.copy(parts = parts.subList(1, 3)).item()
        assertEquals(
            listOf(HistoryStreamingSegment.Message(expected[1] as HistoryStreamingPart.Message, true), HistoryStreamingSegment.Message(expected[2] as HistoryStreamingPart.Message, false)),
            messageSubset.projectSegments(),
        )
        assertFalse(messageSubset.hasLeadingOpenWork())
        val workSubset = snapshot.copy(parts = parts.subList(3, 6)).item()
        assertEquals(
            listOf(HistoryStreamingSegment.Work(listOf(expected[3], expected[4]), null), HistoryStreamingSegment.Message(expected[5] as HistoryStreamingPart.Message, true)),
            workSubset.projectSegments(),
        )
        assertTrue(workSubset.hasLeadingOpenWork())

        assertEquals(listOf(HistoryStreamingSegment.LeadingStatus(HistoryStreamingItem.Started)), HistoryStreamingItem.Started.projectSegments())
        assertEquals(listOf(HistoryStreamingSegment.LeadingStatus(HistoryStreamingItem.Compacting)), HistoryStreamingItem.Compacting.projectSegments())
        assertTrue(HistoryStreamingItem.Started.hasLeadingOpenWork() && HistoryStreamingItem.Compacting.hasLeadingOpenWork())
        val empty = HistoryStreamingOutput(modelStream, emptyList()).item()
        assertEquals(emptyList<HistoryStreamingSegment>(), empty.projectSegments())
        assertFalse(empty.hasLeadingOpenWork())

        val legacyMessage = HistoryStreamingSegment.Message(part = null, showHeading = true)
        assertEquals(listOf(legacyMessage), HistoryStreamingItem.Output(HistoryStreamingKind.Message, noLegacyStreamEvents).projectSegments())
        assertEquals(listOf(legacyMessage), HistoryStreamingItem.Output(HistoryStreamingKind.AgentMessage, noLegacyStreamEvents).projectSegments())
        assertFalse(HistoryStreamingItem.Output(HistoryStreamingKind.Message, noLegacyStreamEvents).hasLeadingOpenWork())
        for (kind in listOf(HistoryStreamingKind.Reasoning, HistoryStreamingKind.ToolCall, HistoryStreamingKind.Unknown)) {
            val legacy = HistoryStreamingItem.Output(kind, noLegacyStreamEvents)
            assertEquals(listOf(HistoryStreamingSegment.Work(parts = emptyList(), afterMessagePartIndex = null)), legacy.projectSegments())
            assertTrue(legacy.hasLeadingOpenWork())
        }
    }

    test("folds PartStarted.pendingTool into tool calls without affecting other kinds") {
        val deltas = listOf(
            StreamingDelta.PartStarted(0u, pendingTool = true),
            StreamingDelta.PartStarted(1u, pendingTool = false),
            StreamingDelta.PartStarted(2u, pendingTool = true),
            tool(0u, "call-local", "run", "{"),
            tool(0u, "call-local", "run", "}"),
            tool(1u, "call-local", "tool_search", "{}"),
            reasoning(2u, "thought"),
        )
        val parts = assertNotNull(StreamingPartFolder().applyBatch(deltas))
        assertEquals(HistoryStreamingPart.ToolCall(0u, "call-local", "run", "{}", pendingTool = true), parts[0])
        assertEquals(HistoryStreamingPart.ToolCall(1u, "call-local", "tool_search", "{}", pendingTool = false), parts[1])
        assertEquals(HistoryStreamingPart.Reasoning(2u, "thought"), parts[2])
    }

    test("classifies TurnState signals and sealed preview invalidation predicate") {
        val lease = TurnLeaseId("lease-1")
        val stream = TurnStream(RevertClock(3L), TurnClock(2L), "flow-1", 10L)
        assertEquals(TurnStateSignal.AmbiguousHint, TurnState.NotActive.toStreamSignal())
        assertEquals(TurnStateSignal.AmbiguousHint, TurnState.Active(lease, stream.turnClock, TurnPhase.Running).toStreamSignal())
        assertEquals(TurnStateSignal.AmbiguousHint, TurnState.Active(lease, stream.turnClock, TurnPhase.ExecuteTool).toStreamSignal())
        assertEquals(TurnStateSignal.AmbiguousHint, TurnState.Active(lease, stream.turnClock, TurnPhase.RequestLlm(null)).toStreamSignal())
        assertEquals(
            TurnStateSignal.ActiveStream(StreamBinding(lease, stream)),
            TurnState.Active(lease, stream.turnClock, TurnPhase.RequestLlm(stream)).toStreamSignal(),
        )
        assertEquals(TurnStateSignal.ExplicitRevoke, TurnState.Active(lease, stream.turnClock, TurnPhase.Compacting).toStreamSignal())
        assertEquals(TurnStateSignal.ExplicitRevoke, TurnState.Active(lease, stream.turnClock, TurnPhase.Cancelling()).toStreamSignal())

        val activeJob = Job()
        val binding = StreamBinding(lease, stream)
        val output = HistoryStreamingOutput(stream, emptyList())
        val unsealed = HistoryPreview(binding, output, PreviewLifetime(activeJob), sealed = null)
        assertTrue(unsealed.isAllowedAt(generation = 3L, lastInvalidatingIndex = 10L))
        assertFalse(unsealed.isAllowedAt(generation = 3L, lastInvalidatingIndex = 11L))
        assertFalse(unsealed.isAllowedAt(generation = 4L, lastInvalidatingIndex = 10L))

        val sealed = HistoryPreview(binding, output, PreviewLifetime(activeJob), SealedTailProof(4uL, commitIndex = 12L, sealedThrough = 14L))
        assertTrue(sealed.isAllowedAt(generation = 3L, lastInvalidatingIndex = 10L))
        assertFalse(sealed.isAllowedAt(generation = 3L, lastInvalidatingIndex = 11L))
        assertTrue(sealed.isAllowedAt(generation = 3L, lastInvalidatingIndex = 12L))
        assertFalse(sealed.isAllowedAt(generation = 3L, lastInvalidatingIndex = 13L))
        assertTrue(sealed.isAllowedAt(generation = 3L, lastInvalidatingIndex = 14L))
        assertFalse(sealed.isAllowedAt(generation = 3L, lastInvalidatingIndex = 15L))
        assertFalse(sealed.isAllowedAt(generation = 4L, lastInvalidatingIndex = 12L))

        activeJob.cancel()
        assertFalse(sealed.isAllowedAt(generation = 3L, lastInvalidatingIndex = 12L))
    }

    test("deduplicates handed-off parts by source without mutating the complete fold") {
        val local = HistoryStreamingPart.ToolCall(0u, "shared-id", "tool_search", "{}", pendingTool = true)
        val hostedSameId = HistoryStreamingPart.ToolCall(1u, "shared-id", "tool_search", "{}", pendingTool = false)
        val reasoning = HistoryStreamingPart.Reasoning(2u, "r")
        val text = HistoryStreamingPart.Message(3u, MessagePhase.FinalAnswer, "done")
        val full = HistoryStreamingOutput(modelStream, listOf(local, hostedSameId, reasoning, text))

        assertSame(full, full.withoutHandedOff(historyHandedOff = false, pendingCallIds = null))
        assertSame(full, full.withoutHandedOff(historyHandedOff = false, pendingCallIds = setOf("other")))

        // Core arrives first with shared-id: removes only pendingTool=true, never hostedSameId.
        assertEquals(
            HistoryStreamingOutput(modelStream, listOf(hostedSameId, reasoning, text)),
            full.withoutHandedOff(historyHandedOff = false, pendingCallIds = setOf("shared-id")),
        )
        // Window arrives first: removes non-pendingTool parts, keeps local pendingTool=true.
        assertEquals(
            HistoryStreamingOutput(modelStream, listOf(local)),
            full.withoutHandedOff(historyHandedOff = true, pendingCallIds = null),
        )
        // Both arrived: exits completely, while original fold stays intact.
        assertNull(full.withoutHandedOff(historyHandedOff = true, pendingCallIds = setOf("shared-id")))
        assertEquals(listOf(local, hostedSameId, reasoning, text), full.parts)

        // Pure local tool segment exits immediately when Core covers its callId.
        val pureLocal = HistoryStreamingOutput(modelStream, listOf(local))
        assertNull(pureLocal.withoutHandedOff(historyHandedOff = false, pendingCallIds = setOf("shared-id")))
        assertSame(pureLocal, pureLocal.withoutHandedOff(historyHandedOff = true, pendingCallIds = null))
    }
}
