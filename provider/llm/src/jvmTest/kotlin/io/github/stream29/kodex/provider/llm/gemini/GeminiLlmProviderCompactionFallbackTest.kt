package io.github.stream29.kodex.provider.llm.gemini

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.*
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.CompactionTrigger
import io.github.stream29.kodex.provider.llm.*
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import kotlinx.serialization.json.JsonObject
import kotlin.test.*
import kotlin.time.Instant

val geminiLlmProviderCompactionFallbackTest by testSuite {
    suspend fun replayRejectedWindows(drift: Boolean) {
        val settings = testGeminiSettings()
        val storage = InMemoryKodexAgentStorage(settings, agentId = AgentId(602))
        storage.appendTestCommits(testUserMessage("previous input"))
        storage.appendTestCommits(testCompletedTool(testFunctionCall("pic", "c1"), "AAAA".repeat(2048)))
        storage.appendTestCommits(testAssistantMessage("previous answer".repeat(100)))
        val unanswered = testUserMessage("short")
        storage.appendTestCommits(unanswered)
        val owner = TestTurnOwner(storage)
        val frontier = owner.acquire()
        val stamp = Instant.parse("2026-12-20T02:00:00Z")
        suspend fun note(message: String, source: String) =
            storage.appendProgressNoteIfAt(frontier.revertClock, frontier.turnClock, message, source, stamp)
        note("progress", "control:note")
        val window = recoveryWindow(owner, settings)
        suspend fun input(): List<JsonObject> {
            val head = storage.currentHead()
            return assertNotNull(safeProjection(storage.geminiWindow(head.headIndex, head.revertClock), null))
        }
        for (stage in 1..2) {
            val before = input()
            window.rejected(before)
            assertFailsWith<IllegalStateException> { window.checkRetry(before) }
            val captured = storage.currentMainTrackFrontier()
            val extra = if (drift && stage == 2) {
                val index = note("next", "control:next")
                storage.getFirstCommitsIn(index..index).single()
            } else null
            assertTrue(window.forced(captured, settings))
            val after = input()
            window.checkRetry(after)
            assertTrue(after.sumOf { it.toString().length } < before.sumOf { it.toString().length })
            val point = storage.groupAt(storage.currentMainTrackFrontier().mainTrackIndex).filterIsInstance<CompactionPoint>().single()
            if (stage == 1) {
                val items = assertIs<CompactionPoint.Pruned>(point).items
                assertIs<CompactionPoint.Handoff>(items.last())
                assertEquals(1, items.count { it == unanswered })
            } else {
                val handoff = assertIs<CompactionPoint.Handoff>(point)
                if (extra != null) {
                    assertEquals(extra.commitIndex, handoff.throughCommitIndex)
                    assertEquals(extra.partIndex, handoff.throughPartIndex)
                }
                assertEquals(listOfNotNull<CompactionRetainedItem>(
                    unanswered,
                    IndexEvent.NoSteer.ProgressNote("progress"),
                    extra?.let { IndexEvent.NoSteer.ProgressNote("next") },
                ), handoff.retainedItems)
            }
        }
        window.rejected(input())
        assertFalse(window.forced(storage.currentMainTrackFrontier(), settings))
    }

    test("rejected windows descend from pruned to handoff without duplicating unanswered input") {
        replayRejectedWindows(drift = false)
        replayRejectedWindows(drift = true)
    }

    test("an opaque checkpoint keeps its readable retained input") {
        val settings = testGeminiSettings()
        val storage = InMemoryKodexAgentStorage(settings, agentId = AgentId(603))
        val kept = testUserMessage("kept text")
        storage.appendTestCommits(CompactionPoint.Native(encryptedContent = "opaque", retainedItems = listOf(kept)),
            testCompletedTool(testFunctionCall("read", "c1"), "img"))
        val owner = TestTurnOwner(storage)
        val frontier = owner.acquire()
        val window = recoveryWindow(owner, settings)
        assertFailsWith<IllegalStateException> { window.primary(CompactionTrigger.Manual) }
        assertEquals(frontier, storage.currentMainTrackFrontier())
        assertTrue(window.forced(frontier, settings))
        val point = storage.groupAt(storage.currentMainTrackFrontier().mainTrackIndex).filterIsInstance<CompactionPoint.Pruned>().single()
        assertEquals(1, point.items.count { it == kept })
        assertIs<CompactionPoint.Handoff>(point.items.last())
    }

    test("direct terminal settlement removes the pending record and publishes the completed tool together") {
        val storage = testStateStorage()
        storage.appendTestCommits(testUserMessage("input"))
        val frontier = storage.beginTurn().second
        val args = SpawnTerminalArguments(cmd = "echo hi", name = "hi", timeout = 30L)
        val now = Instant.parse("2026-12-20T03:00:00Z")
        val pending = PendingSpawnTerminalAwait(
            callId = "call-term-1", arguments = args, terminalId = EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA"),
            startedAt = now, timeoutAt = Instant.parse("2026-12-20T03:00:30Z"),
        )
        storage.addPendingIfAt(frontier.revertClock, frontier.turnClock, pending, now)
        val completed = StableSpawnTerminal(callId = "call-term-1", arguments = args,
            result = StableSpawnTerminalResult.Failure("done"))
        val index = storage.settlePendingIfAt(frontier.revertClock, frontier.turnClock, pending, completed, now)
        assertEquals(listOf<AgentCommit>(Snapshot.PendingTools(emptyList()), completed), storage.groupAt(index))
        assertEquals(AgentState.ToolCompleted, storage.testState())
    }
}

private suspend fun recoveryWindow(owner: TestTurnOwner, settings: KodexAgentSettings): GeminiRecoveryWindow {
    val config = (settings.runner as AgentRunnerSettings.Gemini).providerConfig
    val target = GeminiExecutionTarget(config.providerId, "test-key", false,
        baseModels = listOf(ModelInfo(slug = config.model, displayName = "model", contextWindow = 4096L)),
        catalogIdentity = Any())
    val recovery = GeminiRecovery({ target }, emptyList())
    val host = owner.modelRequest()
    // No summary fits; the local stages must still make progress.
    val context = RequestContext("", JsonObject(emptyMap()), emptyList(), 1L)
    return GeminiRecoveryWindow(recovery, host).apply {
        prepare(host.currentFrontier(), settings, recovery.binding(settings), context, host.storage.currentHead().headIndex)
    }
}
