package io.github.stream29.kodex.agentstate.impl

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentcontext.prefix.contract.AgentContextPrefix
import io.github.stream29.kodex.agentcontext.prefix.render.render
import io.github.stream29.kodex.agentstate.contract.AgentContextPrefixSource
import io.github.stream29.kodex.agentstate.contract.FrozenSwitchWindow
import io.github.stream29.kodex.agentstate.contract.SwitchCodec
import io.github.stream29.kodex.agentstate.contract.pruneWindowWithHandoff
import io.github.stream29.kodex.agentstate.contract.pureHandoffCheckpoint
import io.github.stream29.kodex.agentstate.contract.repairWindowForLocalFallback
import io.github.stream29.kodex.agentstate.contract.switchCommits
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.ext.commitRetainedView
import io.github.stream29.kodex.agentstorage.contract.ext.essentialHandoffRetainedItems
import io.github.stream29.kodex.agentstorage.contract.ext.modelWindowAt
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.*
import kotlinx.serialization.json.JsonObject
import kotlin.test.*
import kotlin.time.Instant

val switchLlmLocalWindowFallbackTest by testSuite(compartment = { TestCompartment.Concurrent }) {
    test("pruneWindowWithHandoff strips completed tools, opaque checkpoints, and stale Handoffs while appending one fresh Handoff") {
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
            pruneWindowWithHandoff(
                listOf(priorPruned, oldHandoff, native, secretOnly, plainWithCipher, tool, unknown, assistant),
                through,
            ),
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

    test("pruneWindowWithHandoff returns null when nothing shrinks or no readable items remain") {
        val through = HistoryPosition(20L, 0)
        val user = testUserMessage("only text")
        val tool = testCompletedTool(testFunctionCall("read", "call-1"), "img")

        assertNull(pruneWindowWithHandoff(listOf(user), through))
        assertNull(pruneWindowWithHandoff(listOf(CompactionPoint.Pruned(listOf(user, CompactionPoint.Handoff(10L, 0)))), through))
        assertNull(pruneWindowWithHandoff(listOf(tool), through))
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

        val baseCodec = ResponsesSwitchCodec({ _, _ -> 512L }, emptyList(), OpenAiResponsesProtocol.Unknown, agentId = AgentId(1))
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
                pureHandoffCheckpoint(through, essential),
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

        // Gemini charges the rendered workspace prefix against the same budget as the replay.
        val prefix = AgentContextPrefix(".")
        val prefixTokens = (prefix.render().length.toLong() + 2L) / 3L
        val geminiSettings = testGeminiSettings(autoCompactionTokenLimit = prefixTokens + 1024L)
        val geminiCodec = testGeminiProvider().switchCodec
        suspend fun canReplayGemini(point: CompactionPoint): Boolean {
            val storage = InMemoryKodexAgentStorage(openAiSettings, agentId = AgentId(1))
            val head = storage.appendTestCommits(point)
            val frontier = storage.currentMainTrackFrontier()
            val rows = storage.modelWindowAt(head, frontier.revertClock)
            val frozen = FrozenSwitchWindow(
                storage, frontier, head, rows.last().position, rows,
                continuation = null, settled = emptyList(),
                prefixSource = AgentContextPrefixSource { _, _ -> prefix },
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

        val projected = ModelHistoryProjection(AgentId(77), 4L).project(listOf(roundTripped)).toString()
        assertTrue("[Progress Note] Saved state" in projected)
        assertTrue("--agent 77 --to 27 --expected-epoch 4" in projected)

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
        var attempts = 0
        val committed = storage.commitRetainedView(listOf(initialHandoff, Resume()), firstNote.commitIndex, turn.revertClock) { batch, head ->
            attempts++
            storage.commitIfAt(turn.revertClock, turn.turnClock, turn.mainTrackIndex, batch, stamp, replayThrough = head)
        }
        assertEquals(2, attempts)
        val storedHandoff = assertIs<CompactionPoint.Handoff>(storage.modelWindowAt(committed, turn.revertClock).first().commit)
        assertEquals(driftedNote.commitIndex, storedHandoff.throughCommitIndex)
        assertEquals(driftedNote.partIndex, storedHandoff.throughPartIndex)
        assertTrue(storedHandoff.retainedItems.none { it is StableUserMessage })
        assertTrue(storedHandoff.retainedItems.any { it is IndexEvent.NoSteer.ProgressNote && it.message == "second" })
    }
}
