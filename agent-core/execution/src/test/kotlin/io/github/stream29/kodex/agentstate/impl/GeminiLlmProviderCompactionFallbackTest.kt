package io.github.stream29.kodex.agentstate.impl

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentcontext.prefix.contract.AgentContextPrefix
import io.github.stream29.kodex.agentcontext.prefix.render.render
import io.github.stream29.kodex.agentstate.contract.*
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.agentstorage.contract.ext.modelWindowAt
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.*
import kotlin.time.Instant

val geminiLlmProviderCompactionFallbackTest by testSuite(compartment = { TestCompartment.Concurrent }) {
    test("Gemini CONTEXT_WINDOW_EXCEEDED degrades Pruned+Handoff -> pure Handoff and unprojectable Native recovers locally") {
        val prefixTokens = (AgentContextPrefix(".").render().length.toLong() + 2L) / 3L
        // Exclude the primary summary. Each rejected projection must have a strictly smaller successor:
        // discard the answered turn's tool payload first, then its prose, never the unanswered input.
        val storage = geminiStorage(AgentId(602), autoCompactionTokenLimit = prefixTokens + 1L)
        storage.appendTestCommits(testUserMessage("inspect the previous picture"))
        storage.appendTestCommits(testCompletedTool(testFunctionCall("pic", "c1"), "AAAA".repeat(2048)))
        storage.appendTestCommits(testAssistantMessage("previous answer"))
        val unanswered = testUserMessage("short")
        storage.appendTestCommits(unanswered)
        val frontier = storage.currentMainTrackFrontier()
        storage.appendProgressNoteIfAt(
            frontier.revertClock,
            frontier.turnClock,
            "gemini progress note",
            "control:gemini-note",
            Instant.parse("2026-12-20T02:00:00Z"),
        )
        var dispatches = 0
        val finish = testGeminiProvider().requestLlm(
            geminiStubHost(storage) {
                dispatches++
                if (dispatches <= 2) throw GeminiInteractionsException(GeminiInteractionsErrorKind.CONTEXT_WINDOW_EXCEEDED, "overflow", httpStatus = 400)
                geminiCompleted("recovered")
            },
            ProviderTurn(),
            geminiPrefix(),
        )
        assertEquals(RequestFinish.Finish, finish)
        assertEquals(3, dispatches)
        val checkpoints = storage.getCommitsIn(1L..storage.currentHead().headIndex).map { it.commit }.filterIsInstance<CompactionPoint>()
        assertEquals(2, checkpoints.size)
        val first = assertIs<CompactionPoint.Pruned>(checkpoints[0])
        assertIs<CompactionPoint.Handoff>(first.items.last())
        assertEquals(1, first.items.count { it == unanswered })
        val handoff = assertIs<CompactionPoint.Handoff>(checkpoints[1])
        assertEquals(1, handoff.retainedItems.count { it == unanswered })
        assertTrue(handoff.retainedItems.any { it is IndexEvent.NoSteer.ProgressNote && it.message == "gemini progress note" })

        val opaqueStorage = geminiStorage(AgentId(603), autoCompactionTokenLimit = 10L)
        opaqueStorage.appendTestCommits(
            CompactionPoint.Native(encryptedContent = "opaque-openai", retainedItems = listOf(testUserMessage("kept text"))),
            testCompletedTool(testFunctionCall("read", "c1"), "img"),
        )
        assertEquals(
            RequestFinish.Finish,
            testGeminiProvider().requestLlm(geminiStubHost(opaqueStorage) { geminiCompleted("ok") }, ProviderTurn(), geminiPrefix()),
        )
        val pruned = assertIs<CompactionPoint.Pruned>(opaqueStorage.modelWindowAt(opaqueStorage.currentHead().headIndex, opaqueStorage.currentHead().revertClock).first().commit)
        assertTrue(pruned.items.any { it == testUserMessage("kept text") })
        assertIs<CompactionPoint.Handoff>(pruned.items.last())
    }

    test("GeminiLlmProvider settles PendingSpawnTerminalAwait directly via shared completeLocalToolCall") {
        val storage = geminiStorage(AgentId(604), autoCompactionTokenLimit = null)
        storage.appendTestCommits(testUserMessage("run command"))
        val host = TestProviderHost(storage).also { it.acquire() }
        val args = SpawnTerminalArguments(cmd = "echo hi", name = "hi", timeout = 30L)
        val pending = PendingSpawnTerminalAwait(
            callId = "call-term-1",
            arguments = args,
            terminalId = EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA"),
            startedAt = Instant.parse("2026-12-20T03:00:00Z"),
            timeoutAt = Instant.parse("2026-12-20T03:00:30Z"),
        )
        host.addPending(pending)
        val completed = StableSpawnTerminal(
            callId = "call-term-1",
            arguments = args,
            result = StableSpawnTerminalResult.Failure("done"),
        )
        val settledIndex = testGeminiProvider().completeToolCall(host, completed)
        assertTrue(settledIndex > 0L)
        assertEquals(AgentState.ToolCompleted, storage.testState())
        assertTrue(storage.getCommitsIn(1L..settledIndex).any { it.commit == completed })
    }
}

private fun geminiStorage(agentId: AgentId, autoCompactionTokenLimit: Long?): InMemoryKodexAgentStorage =
    InMemoryKodexAgentStorage(testGeminiSettings(autoCompactionTokenLimit), agentId = agentId)

private fun geminiPrefix(): AgentContextPrefixSource = AgentContextPrefixSource { _, _ -> AgentContextPrefix(".") }

private fun geminiCompleted(text: String): GeminiInteractionsResponse = GeminiInteractionsResponse(
    "interaction-ok",
    GeminiInteractionsStatus.COMPLETED,
    listOf(Json.parseToJsonElement("""{"type":"model_output","content":[{"type":"text","text":"$text"}]}""").jsonObject),
    null,
)

private suspend fun geminiStubHost(storage: InMemoryKodexAgentStorage, onStream: suspend () -> GeminiInteractionsResponse): ProviderHost {
    val delegate = TestProviderHost(storage).also { it.acquire() }
    return object : ProviderHost by delegate {
        @Suppress("UNCHECKED_CAST")
        override suspend fun <T> withStreamingOutput(block: suspend ProviderStreamSink.() -> T): T = onStream() as T
    }
}
