package io.github.stream29.kodex.provider.llm

import io.github.stream29.kodex.provider.llm.deepseek.DeepSeekResponses
import io.github.stream29.kodex.provider.llm.gemini.projectGeminiHistory
import io.github.stream29.kodex.provider.llm.responses.*

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Continuation

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.ext.modelWindowAt
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

val requestAndHistoryProjectionTest by testSuite(compartment = { TestCompartment.Concurrent }) {
    test("Responses sends full turn instructions separately from full history projection") {
        val model = OpenAiModelId("deepseek-pro")
        val settings = testResponsesSettings(model).copy(instructions = "configured")
        val prefix = "workspace-data".repeat(16)
        val history = listOf(testUserMessage("question"))
        for (protocol in listOf(OpenAiResponsesProtocol.ChatGptOAuth, OpenAiResponsesProtocol.CodexApi,
            OpenAiResponsesProtocol.DeepSeekResponses)) {
            val request = projectResponsesRequestInput(settings, { history }, prefix, emptyList(), protocol)
            val user = assertIs<ResponseItem.Message>(request.input.single())
            assertEquals(MessageRole.User, user.role)
            assertEquals(listOf(ContentItem.InputText("question")), user.content)
            assertTrue(request.instructions.startsWith("configured") && request.instructions.endsWith(prefix))
            val blank = projectResponsesRequestInput(settings, { history }, " ", emptyList(), protocol)
            assertEquals("configured", blank.instructions)
            assertEquals(request.input, blank.input)
            assertTrue(request.cost(protocol) > blank.cost(protocol))
        }
    }

    test("RemoteV2 projects only settings instructions and compactable history") {
        val settings = testResponsesSettings().copy(instructions = "configured")
        val config = (settings.responsesRunner.providerConfig as Recorded.Current).value
        val metadata = settings.toResponsesMetadata(CodexResponsesRequestKind.Turn, "thread").toCodexClientMetadata()
        val history = testUserMessage("history").toResponseHistoryItems()
        val request = settings.toResponsesApiRequest(config, history + ResponseItem.CompactionTrigger, metadata, emptyList(), null)
        assertEquals("configured", request.instructions)
        assertEquals(history + ResponseItem.CompactionTrigger, request.input)
    }

    test("all projections replay retained progress, fallback tool pairs, and current handoff identity") {
        val progress = IndexEvent.NoSteer.ProgressNote("latest")
        val fallback = StableFallbackJsonTool(
            callId = "plan",
            name = "update_plan",
            arguments = kotlinx.serialization.json.JsonObject(emptyMap()),
            result = JsonPrimitive("Plan updated"),
            success = true,
        )
        // Single-boundary legacy Repaired places pre-boundary items in retained history and post-boundary items in active work.
        val window = listOf(CompactionPoint.Repaired(listOf(progress, CompactionPoint.Summary(""), fallback)))
        val responses = ModelHistoryProjection().project(window)
        assertEquals(3, responses.size)
        val progressMessage = assertIs<ResponseItem.Message>(responses.first())
        assertEquals(MessageRole.User, progressMessage.role)
        assertTrue(progress.message in assertIs<ContentItem.InputText>(progressMessage.content.single()).text)
        assertEquals("plan", responses.filterIsInstance<ResponseItem.FunctionCall>().single().callId)
        assertEquals("plan", responses.filterIsInstance<ResponseItem.FunctionCallOutput>().single().callId)
        // Without a boundary, legacy Repaired treats items as current-segment active work, so ProgressNote is omitted.
        val noBoundary = listOf(CompactionPoint.Repaired(listOf(progress, fallback)))
        val activeResponses = ModelHistoryProjection().project(noBoundary)
        assertEquals(2, activeResponses.size)
        assertTrue(activeResponses.none { it is ResponseItem.Message })
        assertEquals("plan", activeResponses.filterIsInstance<ResponseItem.FunctionCall>().single().callId)
        assertEquals("plan", activeResponses.filterIsInstance<ResponseItem.FunctionCallOutput>().single().callId)
        val rows = listOf(IndexedAgentCommit(2L, window.single()))
        val part = projectGeminiHistory(rows, null).first().getValue("content").jsonArray.single().jsonObject
        assertTrue(progress.message in part.getValue("text").jsonPrimitive.content)
        fun handoff(id: Int, epoch: Long, commit: Long, partIndex: Int): String {
            val point = CompactionPoint.Handoff(commit, partIndex)
            val item = assertIs<ResponseItem.Message>(ModelHistoryProjection(AgentId(id), epoch).project(listOf(point)).single())
            assertEquals(MessageRole.Developer, item.role)
            return assertIs<ContentItem.InputText>(item.content.single()).text
        }
        val current = handoff(3101, 7102L, 12103L, 304)
        assertTrue("3101" in current)
        assertTrue("3101" !in handoff(3105, 7102L, 12103L, 304))
    }

    test("progress after native coverage stays outside the original prefix, in order and with multiplicity") {
        val storage = InMemoryKodexAgentStorage(testResponsesSettings())
        val (_, turn) = storage.beginTurn()
        val stamp = Instant.parse("2026-12-19T00:00:00Z")
        val beforeIdx = storage.appendProgressNoteIfAt(turn.revertClock, turn.turnClock, "first", "control:first", stamp)
        val before = storage.getFirstCommitsIn(beforeIdx..beforeIdx).single()
        val checkpoint = CompactionPoint.Native(encryptedContent = "opaque", retainedItems = listOf(before.commit as IndexEvent.NoSteer.ProgressNote))
        storage.appendProgressNoteIfAt(turn.revertClock, turn.turnClock, "second", "control:second", stamp)
        storage.appendProgressNoteIfAt(turn.revertClock, turn.turnClock, "first", "control:third", stamp)
        val end = storage.commitRetainedView(listOf(checkpoint, Resume()), before.commitIndex, turn.revertClock) { batch, head ->
            storage.commitIfAt(turn.revertClock, turn.turnClock, turn.mainTrackIndex, batch, stamp, replayThrough = head)
        }
        val result = assertIs<CompactionPoint.Pruned>(storage.modelWindowAt(end, turn.revertClock).first().commit)
        assertEquals(
            listOf(checkpoint, IndexEvent.NoSteer.ProgressNote("second"), IndexEvent.NoSteer.ProgressNote("first")),
            result.items,
        )
    }

    test("request projection routes replay and continuation to the same thread/window and preserves promptCacheKey overrides") {
        val settings = testResponsesSettings().copy(threadId = "stored-thread", windowNumber = 7)
        val config = (settings.responsesRunner.providerConfig as Recorded.Current).value
        val metadata = settings.toResponsesMetadata(CodexResponsesRequestKind.Turn, "fallback").toCodexClientMetadata()
        val incremental = settings.toResponsesApiRequest(config, emptyList(), metadata, emptyList(), previousResponseId = "prior")
        val replay = settings.toResponsesApiRequest(config, emptyList(), metadata, emptyList(), previousResponseId = null)
        assertEquals("prior", incremental.previousResponseId)
        assertNull(replay.previousResponseId)
        assertEquals(incremental.copy(previousResponseId = null), replay)
        assertEquals("stored-thread", replay.promptCacheKey)
        assertEquals("stored-thread:7", replay.clientMetadata?.windowId)

        for (override in listOf(null, "", " ", "explicit")) {
            val s = testResponsesSettings(
                runner = AgentRunnerSettings.Responses(
                    providerConfig = Recorded.Current(
                        LlmConfig.Codex(providerId = "test-provider", model = OpenAiModelId("test"), effort = ReasoningEffort.Medium),
                    ),
                    promptCacheKey = override,
                ),
            )
            for (thread in listOf("thread-a", "thread-b")) {
                for (window in listOf("0", "1")) {
                    for (kind in listOf("turn", "compaction")) {
                        val cm = CodexResponsesClientMetadata(threadId = thread, turnId = "turn-$window", windowId = "$thread:$window", turnMetadata = kind)
                        val sConfig = (s.responsesRunner.providerConfig as Recorded.Current).value
                        val req = s.toResponsesApiRequest(sConfig, emptyList(), cm, emptyList(), previousResponseId = null)
                        val encoded = OpenAiJsonCodec.encodeToJsonElement(ResponsesApiRequest.serializer(), req).jsonObject
                        assertEquals(override ?: thread, req.promptCacheKey)
                        assertEquals(JsonPrimitive(override ?: thread), encoded["prompt_cache_key"])
                        assertEquals(override, s.responsesRunner.promptCacheKey)
                    }
                }
            }
        }
    }

    test("only state-track commits project into model input in order and persisted spawn_terminal replays cleanly") {
        val settings = testResponsesSettings()
        val user = StableUserMessage(listOf(ContentItem.InputText("real input")))
        val checkpoint = CompactionPoint.Native(encryptedContent = "native checkpoint", retainedItems = listOf(user))
        val cursor = Continuation.Responses("test-provider", OpenAiModelId("test-model"), settings.cwd, previousResponseId = "remote")
        val note = IndexEvent.NoSteer.ProgressNote("operator note, not a model message")
        val projected = ModelHistoryProjection().project(listOf(
            settings, Snapshot.PendingTools(emptyList()), cursor, checkpoint, StableRetry(1, "retry"),
            LlmRequestMeta.Usage(42), AskUserSnapshot(emptyList()), Completed.Failure("error"), note,
            Continuation.Invalid(), user,
        ))
        val input = ResponseItem.Message(role = MessageRole.User, content = listOf(ContentItem.InputText("real input")))
        assertEquals(listOf(input, ResponseItem.Compaction(encryptedContent = "native checkpoint"), input), projected)

        val historical = StableSpawnTerminal(
            callId = "spawn-call",
            arguments = SpawnTerminalArguments(cmd = "pwd", name = "Inspect cwd", timeout = 1),
            result = StableSpawnTerminalResult.Failure("interrupted"),
        )
        val decoded = assertIs<StableSpawnTerminal>(historical.commitType.decodePayloadJson(historical.encodePayloadJson()))
        assertEquals(historical, decoded)
        val spawnProjected = ModelHistoryProjection().project(listOf(decoded))
        assertEquals("spawn_script", assertIs<ResponseItem.FunctionCall>(spawnProjected[0]).name)
        assertEquals(historical.callId, assertIs<ResponseItem.FunctionCallOutput>(spawnProjected[1]).callId)
    }
}
