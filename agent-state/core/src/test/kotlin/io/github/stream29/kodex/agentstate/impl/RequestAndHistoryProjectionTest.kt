package io.github.stream29.kodex.agentstate.impl

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.ProviderTurn
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRequest
import io.github.stream29.kodex.agentstate.contract.SwitchLlmResult
import io.github.stream29.kodex.agentstate.contract.getStateAt
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import kotlinx.coroutines.flow.flowOf
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull

val requestAndHistoryProjectionTest by testSuite(compartment = { TestCompartment.Concurrent }) {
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
        val checkpoint = StableContextCompaction(encryptedContent = "native checkpoint", retainedItems = listOf(user))
        val cursor = StableContinuation(
            ContinuationCursor.Responses("test-provider", OpenAiModelId("test-model"), settings.cwd, previousResponseId = "remote"),
            revertClock = 1,
        )
        val note = StableMessageCommit("operator note, not a model message")
        assertEquals(AgentCommitTrack.Observation, note.commitType.track)
        val projected = ModelHistoryProjection().project(listOf(
            settings, UnstableSnapshot(emptyList()), cursor, checkpoint, StableRetry(1, "retry"),
            LlmRequestMeta.Usage(42), AskUserSnapshot(emptyList()), StableError("error"), note,
            StableContinuationInvalid(), user,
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

    test("ACP silent final remains terminal when switching to Responses, without a replay item") {
        val target = AgentProviderConfig.Responses("test-provider", OpenAiModelId("switched-model"))
        val source = testResponsesSettings().copy(runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp("test-acp")))
        val storage = InMemoryKodexAgentStorage(source)
        val host = TestProviderHost(storage).also { it.acquire() }
        val prompt = StableUserMessage(listOf(ContentItem.InputText("Work")))
        val commentary = StableAssistantMessage(listOf(ContentItem.OutputText("Working")), phase = MessagePhase.Commentary)
        val silentFinal = StableAssistantMessage(emptyList(), phase = MessagePhase.FinalAnswer)
        host.append(listOf(prompt))
        host.append(listOf(commentary))
        host.append(listOf(
            silentFinal,
            StableContinuation(ContinuationCursor.Acp("test-acp", source.cwd, "external"), host.currentFrontier().revertClock.value),
        ))
        val before = host.currentFrontier()
        assertEquals(AgentState.AssistantFinal, storage.getStateAt(before.revertClock, before.mainTrackIndex))

        var requests = 0
        mockOpenAiClient {
            createResponse { req ->
                requests++
                assertEquals(target.model, req.model)
                assertNull(req.previousResponseId)
                assertEquals(
                    listOf(
                        ResponseItem.Message(role = MessageRole.User, content = prompt.content),
                        ResponseItem.Message(role = MessageRole.Assistant, content = commentary.content, phase = MessagePhase.Commentary),
                    ),
                    req.input.withoutRenderedPrefix(),
                )
                flowOf(ResponsesStreamEvent.Completed(Response(id = "after-switch")))
            }
        }.use { client ->
            val provider = testResponsesProvider(client)
            val state = KodexAgentState(storage, { _, _ -> error("Unexpected AskUser answer") }, AgentStateExecution(provider, host))
            val switched = assertIs<SwitchLlmResult.Applied>(state.switchLlm(SwitchLlmRequest(source.cwd, target), provider.switchCodec))
            assertFalse(switched.continuationReused)
            val after = host.currentFrontier()
            assertEquals(AgentState.AssistantFinal, storage.getStateAt(after.revertClock, after.mainTrackIndex))
            assertEquals(RequestFinish.Finish, provider.requestLlm(host, ProviderTurn(), EmptyTestPrefixSource))
        }
        assertEquals(1, requests)
    }
}
