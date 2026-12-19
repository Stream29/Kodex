package io.github.stream29.kodex.agentstate.impl

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.AgentContextPrefixSource
import io.github.stream29.kodex.agentstate.contract.GeminiExecutionTarget
import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import io.github.stream29.kodex.agentstate.contract.ResponsesCompactionMode
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRequest
import io.github.stream29.kodex.agentstate.contract.SwitchReplayInput
import io.github.stream29.kodex.agentstate.contract.SwitchReplaySelection
import io.github.stream29.kodex.agentstate.contract.SwitchReplaySource
import io.github.stream29.kodex.agentstate.test.OfflineModelClient
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalTools
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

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
        assertTrue(note.commitType !in AgentCommitType.DisplayStreamInvalidatingTypes)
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

    test("Responses and Gemini ReadHistory checkpoints reference kodex agent sql --query without --stdin") {
        val stamp = Instant.parse("2026-12-19T00:00:00Z")
        val responsesSettings = testResponsesSettings()
        val storage = InMemoryKodexAgentStorage(responsesSettings, agentId = AgentId(42))
        val (_, turn1) = storage.beginTurn()
        storage.commitIfAt(
            turn1.revertClock, turn1.turnClock, turn1.mainTrackIndex,
            listOf(StableUserMessage(listOf(ContentItem.InputText("x".repeat(40_000))))), stamp,
        )
        storage.stopTurn(turn1.turnClock)
        val (_, turn2) = storage.beginTurn()
        val through = storage.commitIfAt(
            turn2.revertClock, turn2.turnClock, turn2.mainTrackIndex,
            listOf(StableAssistantMessage(listOf(ContentItem.OutputText("done")), phase = MessagePhase.FinalAnswer)), stamp,
        )
        storage.stopTurn(turn2.turnClock)

        val head = storage.currentHead()
        val persisted = storage.getCommitsIn(0..through, AgentCommitType.CleanEventTypes, head.revertClock)
        val replay = SwitchReplayInput(
            window = persisted.map { it.commit },
            persisted = persisted,
            source = SwitchReplaySource(storage, through, head.revertClock) {},
            validateTurnPrefix = false,
        )

        val responsesTarget = ProviderExecutionTarget(
            providerId = "test-provider",
            target = ProviderTarget("https://example.invalid", "test-token"),
            compactionMode = ResponsesCompactionMode.Disabled,
        )
        val responsesCodec = ResponsesSwitchCodec(
            providerResolver = { responsesTarget },
            contextBudgetTokens = { _, _ -> 3_000L },
            client = OfflineModelClient,
            tools = listOf(SpawnTerminalTools.spec),
            prefix = { emptyList() },
            deliveredPrefix = { null },
        )
        val responsesSelection = assertIs<SwitchReplaySelection>(
            responsesCodec.validateReplay(
                replay = replay,
                target = SwitchLlmRequest(responsesSettings.cwd, responsesSettings.runner.providerConfig),
                targetSettings = responsesSettings,
                nativeCheckpointProviderId = null,
            ),
        )
        assertEquals(SwitchMode.ReadHistory, responsesSelection.handoff?.mode)
        val responsesSummary = assertIs<StableSummaryCompaction>(responsesSelection.checkpoint).summary
        assertEquals("Read prior work with kodex agent sql --query.", responsesSummary)
        assertFalse("--stdin" in responsesSummary)

        val geminiConfig = AgentProviderConfig.Gemini(providerId = "gemini", model = OpenAiModelId("gemini-2.5-flash"))
        val geminiSettings = KodexAgentSettings(
            cwd = responsesSettings.cwd,
            runner = AgentRunnerSettings.fresh(geminiConfig),
            autoCompactionTokenLimit = 3_000L,
        )
        val geminiProvider = GeminiLlmProvider(
            resolveTarget = { GeminiExecutionTarget("gemini", "test-key", store = false) },
            toolSpecs = listOf(SpawnTerminalTools.spec),
            prefixSource = AgentContextPrefixSource { _, _ -> error("unexpected prefix resolution") },
            localTools = testResponsesProvider(OfflineModelClient),
        )
        val geminiSelection = assertIs<SwitchReplaySelection>(
            geminiProvider.switchCodec.validateReplay(
                replay = replay,
                target = SwitchLlmRequest(geminiSettings.cwd, geminiConfig),
                targetSettings = geminiSettings,
                nativeCheckpointProviderId = null,
            ),
        )
        assertEquals(SwitchMode.ReadHistory, geminiSelection.handoff?.mode)
        val geminiSummary = assertIs<StableSummaryCompaction>(geminiSelection.checkpoint).summary
        assertEquals("Read prior work with kodex agent sql --query.", geminiSummary)
        assertFalse("--stdin" in geminiSummary)
    }

}
