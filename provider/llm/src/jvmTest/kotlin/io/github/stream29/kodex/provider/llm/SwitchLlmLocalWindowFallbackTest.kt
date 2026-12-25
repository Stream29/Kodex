package io.github.stream29.kodex.provider.llm

import io.github.stream29.kodex.provider.llm.deepseek.DeepSeekResponses
import io.github.stream29.kodex.provider.llm.gemini.GeminiLlmProvider
import io.github.stream29.kodex.provider.llm.responses.ResponsesSwitchCodec

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.AgentContextPrefixSource
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.ext.modelWindowAt
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.*
import kotlinx.serialization.json.JsonObject
import kotlin.test.*
import kotlin.time.Instant

val switchLlmLocalWindowFallbackTest by testSuite(compartment = { TestCompartment.Concurrent }) {
    test("local checkpoints project creations without changing the repair decision or container metadata") {
        val original = IndexEvent.NoSteer.SubagentCreated(AgentId(81), "worker", "private task")
        val projected = IndexEvent.NoSteer.SubagentCreated(AgentId(81), "worker")
        val legacy = IndexEvent.NoSteer.SubagentCreated(AgentId(82))
        val user = testUserMessage("keep")
        val through = HistoryPosition(25L, 2)
        fun containers(item: CompactionRetainedItem) = listOf(
            CompactionPoint.Summary("prior", listOf(user, item), "summary-id"),
            CompactionPoint.Native(encryptedContent = "opaque", retainedItems = listOf(item), commandId = "native-id"),
            CompactionPoint.Handoff(12L, 4, listOf(item, legacy)),
        )
        val nested = CompactionPoint.Repaired(listOf(CompactionPoint.Pruned(listOf(original) + containers(original))))
        val source = listOf(original, legacy, nested)
        val expected = listOf(projected, legacy, projected) + containers(projected)
        val local = LocalWindow(source)
        assertFalse(local.changed)
        assertEquals(expected, local.items)
        assertEquals(expected, LocalWindow(local.items).items)
        assertNull(LocalWindow(listOf(original, legacy)).prune(through))
        val readable = ResponseItem.Reasoning(summary = listOf(ReasoningItemReasoningSummary.SummaryText("fact")))
        val mixed = LocalWindow(source + StableReasoning(readable.copy(encryptedContent = "cipher")))
        assertTrue(mixed.changed)
        assertEquals(expected + StableReasoning(readable), mixed.items)
        assertEquals(listOf<AgentCommit>(
            projected, legacy, projected, CompactionPoint.Summary("prior", listOf(user, projected), "summary-id"),
            projected, projected, legacy, StableReasoning(readable), CompactionPoint.Handoff(25L, 2),
        ), assertNotNull(mixed.prune(through)).items)
        assertEquals("private task", original.prompt)
        assertEquals(listOf(original) + containers(original), (nested.items.single() as CompactionPoint.Pruned).items)
    }

    test("LocalWindow.prune strips completed tools, opaque checkpoints, and stale Handoffs while appending one fresh Handoff") {
        val through = HistoryPosition(42L, 3)
        val user1 = testUserMessage("initial goal")
        val progress = IndexEvent.NoSteer.ProgressNote("checkpoint note")
        val oldHandoff = CompactionPoint.Handoff(10L, 1, retainedItems = listOf(progress))
        val priorPruned = CompactionPoint.Pruned(listOf(user1, CompactionPoint.Handoff(5L, 0)))
        val nativeRetained = testUserMessage("kept from native")
        val native = CompactionPoint.Native(encryptedContent = "opaque", retainedItems = listOf(nativeRetained))
        val secretOnly = StableReasoning(ResponseItem.Reasoning(encryptedContent = "cipher-only"))
        val plainWithCipher = StableReasoning(ResponseItem.Reasoning(
            encryptedContent = "cipher",
            summary = listOf(ReasoningItemReasoningSummary.SummaryText("kept summary")),
        ))
        val tool = testCompletedTool(testFunctionCall("inspect", "call-1"), "payload")
        val unknown = UnknownWork(JsonObject(emptyMap()))
        val assistant = testAssistantMessage("working on it")

        val repaired = repairWindowForLocalFallback(listOf(priorPruned, secretOnly, plainWithCipher))
        assertEquals(
            listOf(user1, CompactionPoint.Handoff(5L, 0), StableReasoning(plainWithCipher.item.copy(encryptedContent = null))),
            repaired,
        )

        val pruned = assertNotNull(
            LocalWindow(
                listOf(priorPruned, oldHandoff, native, secretOnly, plainWithCipher, tool, unknown, assistant),
            ).prune(through),
        )
        assertEquals(
            CompactionPoint.Pruned(
                listOf(
                    user1,
                    progress,
                    nativeRetained,
                    StableReasoning(plainWithCipher.item.copy(encryptedContent = null)),
                    assistant,
                    CompactionPoint.Handoff(through.commitIndex, through.partIndex),
                ),
            ),
            pruned,
        )
        assertEquals(1, pruned.items.count { it is CompactionPoint.Handoff })
    }

    test("LocalWindow.prune returns null when nothing shrinks or no readable items remain") {
        val through = HistoryPosition(20L, 0)
        val user = testUserMessage("only text")
        val tool = testCompletedTool(testFunctionCall("read", "call-1"), "img")

        assertNull(LocalWindow(listOf(user)).prune(through))
        assertNull(LocalWindow(listOf(CompactionPoint.Pruned(listOf(user, CompactionPoint.Handoff(10L, 0))))).prune(through))
        assertNull(LocalWindow(listOf(tool)).prune(through))
    }

    test("switchCommits tier 4 deduplicates stale Handoffs and tier 5 preserves retained progress and omits Completed.Success when resume is false") {
        val settings = testResponsesSettings(autoCompactionTokenLimit = 512L)
        val through = HistoryPosition(99L, 2)
        val user = testUserMessage("keep me")
        val oldHandoff = CompactionPoint.Handoff(12L, 0)
        val tool = testCompletedTool(testFunctionCall("lookup", "c1"), "huge")
        val progress = IndexEvent.NoSteer.ProgressNote("step 2")
        val systemNote = IndexEvent.NoSteer.ProgressNote("system", systemNotice = true)

        val essential = listOf<CompactionRetainedItem>(user, progress, systemNote).essentialHandoffRetainedItems()
        assertEquals(listOf<CompactionRetainedItem>(progress), essential)

        val baseCodec = ResponsesSwitchCodec({ _, _ -> 512L }, emptyList(), OpenAiResponsesProtocol.CodexApi, agentId = AgentId(1))
        val rejectToolCodec = object : SwitchCodec by baseCodec {
            override fun canReplay(window: List<AgentCommit>, target: KodexAgentSettings): Boolean =
                tool !in window && baseCodec.canReplay(window, target)
        }

        val tier4NoResume = rejectToolCodec.switchCommits(
            source = settings,
            target = settings,
            window = listOf(CompactionPoint.Pruned(listOf(user, oldHandoff)), tool),
            through = through,
            continuation = null,
            resume = false,
            retainedItems = essential,
        )
        assertFalse(tier4NoResume.continuationReused)
        assertEquals(
            listOf(
                settings,
                CompactionPoint.Pruned(listOf(user, CompactionPoint.Handoff(through.commitIndex, through.partIndex))),
            ),
            tier4NoResume.commits,
        )

        val tier5Resume = baseCodec.switchCommits(
            source = settings,
            target = settings,
            window = listOf(testUserMessage("z".repeat(8096))),
            through = through,
            continuation = null,
            resume = true,
            retainedItems = essential,
        )
        assertFalse(tier5Resume.continuationReused)
        assertEquals(
            listOf(
                settings,
                CompactionPoint.Handoff(99L, 2, listOf(progress)),
                Resume(),
            ),
            tier5Resume.commits,
        )
    }

    test("ResponsesSwitchCodec and GeminiLlmProvider canReplay handle nested Handoff without prior expandWindow") {
        val user = testUserMessage("short message")
        val progress = IndexEvent.NoSteer.ProgressNote("progress")
        val nestedPruned = CompactionPoint.Pruned(listOf(user, progress, CompactionPoint.Handoff(50L, 1)))
        val nestedRepaired = CompactionPoint.Repaired(listOf(user, CompactionPoint.Handoff(50L, 1)))
        val nestedNative = CompactionPoint.Pruned(listOf(CompactionPoint.Native(encryptedContent = "opaque"), user))
        val nestedEncrypted = CompactionPoint.Repaired(listOf(StableReasoning(ResponseItem.Reasoning(encryptedContent = "secret")), user))

        val openAiSettings = testResponsesSettings(autoCompactionTokenLimit = 1024L)
        val openAiCodec = ResponsesSwitchCodec({ _, _ -> 1024L }, emptyList(), OpenAiResponsesProtocol.CodexApi, agentId = AgentId(1))
        assertTrue(openAiCodec.canReplay(listOf(nestedPruned), openAiSettings))
        assertTrue(openAiCodec.canReplay(listOf(nestedRepaired), openAiSettings))
        assertFalse(openAiCodec.canReplay(listOf(nestedNative), openAiSettings))
        assertFalse(openAiCodec.canReplay(listOf(nestedEncrypted), openAiSettings))

        val deepSeekConfig = AgentProviderConfig.Responses("ds", OpenAiModelId("deepseek-v4-pro"), ReasoningEffort.High)
        val deepSeekSettings = testResponsesSettings(
            autoCompactionTokenLimit = 1024L,
            runner = AgentRunnerSettings.Responses(deepSeekConfig),
        )
        val deepSeekCodec = ResponsesSwitchCodec({ _, _ -> 1024L }, emptyList(), OpenAiResponsesProtocol.DeepSeekResponses, agentId = AgentId(1))
        assertTrue(deepSeekCodec.canReplay(listOf(nestedPruned), deepSeekSettings))
        assertTrue(deepSeekCodec.canReplay(listOf(nestedRepaired), deepSeekSettings))
        assertFalse(deepSeekCodec.canReplay(listOf(nestedNative), deepSeekSettings))

        val geminiSettings = testGeminiSettings(autoCompactionTokenLimit = 128_000L)
        val geminiCodec = testGeminiProvider().replay
        suspend fun canReplayGemini(point: CompactionPoint): Boolean {
            val storage = InMemoryKodexAgentStorage(openAiSettings, agentId = AgentId(1))
            val head = storage.appendTestCommits(point)
            val frontier = storage.currentMainTrackFrontier()
            val rows = storage.modelWindowAt(head, frontier.revertClock)
            val frozen = FrozenSwitchWindow(
                storage, frontier, head, rows.last().position, rows,
                continuation = null, settled = emptyList(),
                prefixSource = AgentContextPrefixSource { _, _ -> testRootPrefix },
            )
            val prepared = geminiCodec.prepare(openAiSettings, geminiSettings, frozen)
            return prepared.canReplay(listOf(point), geminiSettings)
        }
        assertTrue(canReplayGemini(nestedPruned))
        assertTrue(canReplayGemini(nestedRepaired))
        assertFalse(canReplayGemini(nestedNative))
        assertFalse(canReplayGemini(nestedEncrypted))
    }

    test("CompactionPoint.Handoff keeps backward-compatible JSON encoding and refreshes retained progress on progressDrift") {
        val legacyJson = """{"type":"CompactionPoint.Handoff","through_commit_index":27,"through_part_index":0}"""
        val decodedLegacy = assertIs<CompactionPoint.Handoff>(CommitType.CompactionPoint.decodePayloadJson(legacyJson))
        assertEquals(CompactionPoint.Handoff(27L, 0, emptyList()), decodedLegacy)

        val progressNote = IndexEvent.NoSteer.ProgressNote("Saved state")
        val withRetained = CompactionPoint.Handoff(27L, 1, listOf(progressNote))
        val roundTripped = assertIs<CompactionPoint.Handoff>(
            CommitType.CompactionPoint.decodePayloadJson(withRetained.encodePayloadJson()),
        )
        assertEquals(withRetained, roundTripped)

        val storage = InMemoryKodexAgentStorage(testResponsesSettings(), agentId = AgentId(77))
        storage.appendTestCommits(testUserMessage("z".repeat(4096)))
        val (_, turn) = storage.beginTurn()
        val stamp = Instant.parse("2026-12-20T00:00:00Z")
        val firstNoteIdx = storage.appendProgressNoteIfAt(turn.revertClock, turn.turnClock, "first", "control:first", stamp)
        val firstNote = storage.getFirstCommitsIn(firstNoteIdx..firstNoteIdx).single()
        val initialHandoff = CompactionPoint.Handoff(
            throughCommitIndex = firstNote.commitIndex,
            throughPartIndex = firstNote.partIndex,
            retainedItems = listOf(firstNote.commit as IndexEvent.NoSteer.ProgressNote),
        )
        val driftedNoteIdx = storage.appendProgressNoteIfAt(turn.revertClock, turn.turnClock, "second", "control:second", stamp)
        val driftedNote = storage.getFirstCommitsIn(driftedNoteIdx..driftedNoteIdx).single()
        val committed = storage.commitRetainedView(listOf(initialHandoff, Resume()), firstNote.commitIndex, turn.revertClock) { batch, head ->
            storage.commitIfAt(turn.revertClock, turn.turnClock, turn.mainTrackIndex, batch, stamp, replayThrough = head)
        }
        val storedHandoff = assertIs<CompactionPoint.Handoff>(storage.modelWindowAt(committed, turn.revertClock).first().commit)
        assertEquals(driftedNote.commitIndex, storedHandoff.throughCommitIndex)
        assertEquals(driftedNote.partIndex, storedHandoff.throughPartIndex)
        assertTrue(storedHandoff.retainedItems.none { it is StableUserMessage })
        assertTrue(storedHandoff.retainedItems.any { it is IndexEvent.NoSteer.ProgressNote && it.message == "second" })
    }
}
