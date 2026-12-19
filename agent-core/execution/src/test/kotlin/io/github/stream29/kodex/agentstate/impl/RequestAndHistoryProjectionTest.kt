package io.github.stream29.kodex.agentstate.impl

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Continuation
import io.github.stream29.kodex.openai.UpdatePlanArgs

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentcontext.prefix.contract.AgentContextPrefix
import io.github.stream29.kodex.agentcontext.prefix.render.render
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.ext.commitRetainedView
import io.github.stream29.kodex.agentstorage.contract.ext.modelWindowAt
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

val requestAndHistoryProjectionTest by testSuite(compartment = { TestCompartment.Concurrent }) {
    test("Responses sends full turn instructions separately from history and stored suffixes") {
        val model = OpenAiModelId("deepseek-pro")
        val settings = testResponsesSettings(model).copy(instructions = "configured")
        val prefix = AgentContextPrefix(".", availableShells = listOf("bash")).render()
        val instructions = "configured\n\n$prefix"
        val history = listOf(testUserMessage("question"))
        for (protocol in listOf(OpenAiResponsesProtocol.ChatGptOAuth, OpenAiResponsesProtocol.CodexApi,
            OpenAiResponsesProtocol.DeepSeekResponses)) {
            val request = projectResponsesRequestInput(settings, { history }, null, false, prefix, emptyList(), protocol)
            val expected = if (protocol == OpenAiResponsesProtocol.DeepSeekResponses) projectDeepSeekHistory(history, model)
                else ModelHistoryProjection().project(history)
            assertEquals(expected, request.input)
            assertEquals(instructions, request.instructions)
            assertEquals(estimateResponsesInputTokens(expected, instructions, emptyList(), protocol), request.cost(protocol))
            assertTrue(request.cost(protocol) > request.copy(instructions = settings.instructions).cost(protocol))
            if (!protocol.supportsContinuation) continue
            val tool = StableFallbackJsonTool("id", name = "example", arguments = JsonPrimitive("arg"),
                result = JsonPrimitive("result"), success = true)
            val cursor = Continuation.Responses("test-provider", model, settings.cwd, previousResponseId = "prior")
            val incremental = checkNotNull(resolveResponsesReplayCursor(cursor, listOf(tool), settings, true))
            val next = projectResponsesRequestInput(settings, { error("unexpected replay") }, incremental, true,
                prefix, emptyList(), protocol)
            assertEquals(instructions, next.instructions)
            assertIs<ResponseItem.FunctionCallOutput>(next.input.single())
        }
    }

    test("RemoteV2 projects only settings instructions and compactable history") {
        val settings = testResponsesSettings().copy(instructions = "configured")
        val metadata = settings.toResponsesMetadata(CodexResponsesRequestKind.Turn, "thread").toCodexClientMetadata()
        val history = testUserMessage("history").toResponseHistoryItems()
        val request = settings.toResponsesApiRequest(history + ResponseItem.CompactionTrigger, metadata, emptyList(), null)
        assertEquals("configured", request.instructions)
        assertEquals(history + ResponseItem.CompactionTrigger, request.input)
    }

    test("all projections replay retained progress, plan pairs, and current handoff identity") {
        val progress = IndexEvent.NoSteer.ProgressNote("latest", todo = emptyList())
        val plan = StablePlanUpdate("plan", arguments = UpdatePlanArgs(plan = emptyList()))
        val window = listOf(CompactionPoint.Repaired(listOf(progress, plan)))
        val responses = ModelHistoryProjection().project(window)
        assertTrue(responses.toString().contains("latest"))
        assertEquals("plan", responses.filterIsInstance<ResponseItem.FunctionCall>().single().callId)
        assertEquals("plan", responses.filterIsInstance<ResponseItem.FunctionCallOutput>().single().callId)
        val rows = listOf(IndexedAgentCommit(2L, window.single()))
        assertTrue(projectGeminiHistory(rows, null).toString().contains("latest"))
        val handoff = CompactionPoint.Handoff(12L, 3)
        for (id in listOf(AgentId(1), AgentId(2))) {
            val prompt = ModelHistoryProjection(id, 7L).project(listOf(handoff)).toString()
            assertTrue("kodex agent read --agent $id" in prompt && "--expected-epoch 7" in prompt)
            assertTrue("kodex agent sql --query" in prompt && "(12,3)" in prompt)
        }
    }

    test("checkpoint drift refreshes retention without replacing the encrypted result") {
        val storage = InMemoryKodexAgentStorage(testResponsesSettings())
        val (_, turn) = storage.beginTurn()
        val stamp = Instant.parse("2026-12-19T00:00:00Z")
        val old = listOf(PlanItemArg("previous", StepStatus.Pending))
        val before = storage.appendMessageCommit("first", stamp, turn.revertClock, old)
        val checkpoint = CompactionPoint.Native(encryptedContent = "opaque", retainedItems = listOf(before.commit as IndexEvent.NoSteer.ProgressNote))
        storage.appendMessageCommit("clear", stamp, turn.revertClock, emptyList())
        var attempts = 0
        val end = storage.commitRetainedView(listOf(checkpoint, Resume()), before.commitIndex, turn.revertClock) { batch, head ->
            attempts++
            storage.commitIfAt(turn.revertClock, turn.turnClock, turn.mainTrackIndex, batch, stamp, replayThrough = head)
        }
        assertEquals(2, attempts)
        val result = assertIs<CompactionPoint.Native>(storage.modelWindowAt(end, turn.revertClock).first().commit)
        assertEquals("opaque", result.encryptedContent)
        assertEquals(listOf(IndexEvent.NoSteer.ProgressNote("clear", todo = emptyList())),
            result.retainedItems.filterIsInstance<IndexEvent.NoSteer.ProgressNote>().filter { it.todo != null })
    }

    test("request projection routes replay and continuation to the same thread/window and preserves promptCacheKey overrides") {
        val settings = testResponsesSettings().copy(threadId = "stored-thread", windowNumber = 7)
        val metadata = settings.toResponsesMetadata(CodexResponsesRequestKind.Turn, "fallback").toCodexClientMetadata()
        val incremental = settings.toResponsesApiRequest(emptyList(), metadata, emptyList(), previousResponseId = "prior")
        val replay = settings.toResponsesApiRequest(emptyList(), metadata, emptyList(), previousResponseId = null)
        assertEquals("prior", incremental.previousResponseId)
        assertNull(replay.previousResponseId)
        assertEquals(incremental.copy(previousResponseId = null), replay)
        assertEquals("stored-thread", replay.promptCacheKey)
        assertEquals("stored-thread:7", replay.clientMetadata?.windowId)

        for (override in listOf(null, "", " ", "explicit")) {
            val s = testResponsesSettings(
                runner = AgentRunnerSettings.Responses(
                    providerConfig = AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("test")),
                    promptCacheKey = override,
                ),
            )
            for (thread in listOf("thread-a", "thread-b")) {
                for (window in listOf("0", "1")) {
                    for (kind in listOf("turn", "compaction")) {
                        val cm = CodexResponsesClientMetadata(threadId = thread, turnId = "turn-$window", windowId = "$thread:$window", turnMetadata = kind)
                        val req = s.toResponsesApiRequest(emptyList(), cm, emptyList(), previousResponseId = null)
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
        assertTrue(note.commitType !in CommitType.DisplayStreamInvalidatingTypes)
        val projected = ModelHistoryProjection().project(listOf(
            settings, Snapshot.PendingTools(emptyList()), cursor, checkpoint, StableRetry(1, "retry"),
            LlmRequestMeta.Usage(42), AskUserSnapshot(emptyList()), Completed.Failure("error"), note,
            Continuation.Invalid(), user,
        ))
        assertEquals(checkpoint.toResponseHistoryItems() + user.toResponseHistoryItems(), projected)

        val historical = StableSpawnTerminal(
            callId = "spawn-call",
            arguments = SpawnTerminalArguments(cmd = "pwd", name = "Inspect cwd", timeout = 1),
            result = StableSpawnTerminalResult.Failure("interrupted"),
        )
        val decoded = assertIs<StableSpawnTerminal>(historical.commitType.decodePayloadJson(historical.encodePayloadJson()))
        assertEquals(historical, decoded)
        val spawnProjected = ModelHistoryProjection().project(listOf(decoded))
        assertEquals("spawn_terminal", assertIs<ResponseItem.FunctionCall>(spawnProjected[0]).name)
        assertEquals(historical.callId, assertIs<ResponseItem.FunctionCallOutput>(spawnProjected[1]).callId)
    }
}
