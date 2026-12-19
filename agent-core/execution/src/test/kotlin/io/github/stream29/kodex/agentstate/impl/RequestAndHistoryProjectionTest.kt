package io.github.stream29.kodex.agentstate.impl

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentcontext.prefix.contract.AgentContextPrefix
import io.github.stream29.kodex.agentcontext.prefix.render.render
import io.github.stream29.kodex.agentstate.contract.AgentContextPrefixSource
import io.github.stream29.kodex.agentstate.contract.GeminiExecutionTarget
import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import io.github.stream29.kodex.agentstate.contract.ResponsesCompactionMode
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRequest
import io.github.stream29.kodex.agentstate.contract.SwitchReplayInput
import io.github.stream29.kodex.agentstate.contract.SwitchReplayRejection
import io.github.stream29.kodex.agentstate.contract.SwitchReplaySelection
import io.github.stream29.kodex.agentstate.contract.SwitchReplaySource
import io.github.stream29.kodex.agentstate.test.OfflineModelClient
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.ext.commitRetainedView
import io.github.stream29.kodex.agentstorage.contract.ext.modelWindowAt
import io.github.stream29.kodex.agentstorage.contract.ext.withHandoffProgress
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
            val cursor = ContinuationCursor.Responses("test-provider", model, settings.cwd, previousResponseId = "prior")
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

    test("Gemini replay budgets both configured instructions and the complete rendered system prefix") {
        val config = AgentProviderConfig.Gemini("gemini", OpenAiModelId("gemini-2.5-flash"))
        val settings = KodexAgentSettings(cwd = testResponsesSettings().cwd, runner = AgentRunnerSettings.fresh(config),
            instructions = "configured".repeat(50))
        val storage = InMemoryKodexAgentStorage(settings)
        val message = testUserMessage("history")
        val through = storage.appendTestCommits(message)
        val row = IndexedAgentCommit(through, message)
        val replay = SwitchReplayInput(listOf(message), persisted = listOf(row),
            source = SwitchReplaySource(storage, through, storage.currentHead().revertClock) {})
        val prefix = AgentContextPrefix(".", availableShells = listOf("bash"))
        val codec = GeminiLlmProvider(
            resolveTarget = { GeminiExecutionTarget("gemini", "test-key", store = false) }, toolSpecs = emptyList(),
            prefixSource = AgentContextPrefixSource { _, _ -> prefix }, localTools = testResponsesProvider(OfflineModelClient),
        ).switchCodec
        val chars = "${settings.instructions}\n\n${prefix.render()}".length +
            projectGeminiHistory(listOf(row), null).sumOf { it.toString().length }
        val limit = (chars + 2L) / 3
        suspend fun select(budget: Long) = codec.validateReplay(replay, SwitchLlmRequest(settings.cwd, config),
            settings.copy(autoCompactionTokenLimit = budget), null)
        assertIs<SwitchReplaySelection>(select(limit))
        assertIs<SwitchReplayRejection>(select(limit - 1))
    }

    test("all projections preserve frozen notes, supersede old todos and ignore ordinary observations") {
        val old = StableMessageCommit("initial", todo = listOf(PlanItemArg("obsolete", StepStatus.Pending)))
        val note = StableMessageCommit("frozen", todo = emptyList())
        val marker = StableSwitchHandoff(SwitchMode.Clip, 2, through = HistoryPosition(3, 0),
            clipped = listOf(HistoryPosition(2, 0)), progress = listOf(note))
        val rows = listOf(
            IndexedAgentCommit(1, StableSummaryCompaction("summary", listOf(old))),
            IndexedAgentCommit(4, StableMessageCommit("hidden")),
        ).withHandoffProgress(marker)
        val window = rows.map { it.commit }
        val deepSeek = projectDeepSeekHistory(window, OpenAiModelId("deepseek-pro"))
        assertTrue(deepSeek.filterIsInstance<ResponseItem.Message>().all { it.role == MessageRole.User })
        for (projection in listOf(ModelHistoryProjection().project(window), deepSeek, projectGeminiHistory(rows, null))) {
            val text = projection.toString()
            assertTrue("[Todo] Cleared" in text && "initial" in text)
            assertFalse("obsolete" in text || "hidden" in text)
            assertEquals(2, text.split("frozen").size)
        }
        assertTrue(projectGeminiHistory(rows, null, after = HistoryPosition(3, 0)).isEmpty())
        assertTrue("obsolete" in ModelHistoryProjection().project(listOf(
            StableContextCompaction(encryptedContent = "opaque", retainedItems = listOf(old)),
        )).toString())
    }

    test("Clip costs and replays the same frozen view on retry and restart") {
        val settings = testResponsesSettings()
        val storage = InMemoryKodexAgentStorage(settings, agentId = AgentId(42))
        val (_, turn) = storage.beginTurn()
        val stamp = Instant.parse("2026-12-19T00:00:00Z")
        val tool = StableFallbackJsonTool("id", name = "example", arguments = JsonPrimitive("args"),
            result = JsonPrimitive("x".repeat(40_000)), success = true)
        val answer = StableAssistantMessage(listOf(ContentItem.OutputText("done")), phase = MessagePhase.FinalAnswer)
        val main = storage.commitIfAt(turn.revertClock, turn.turnClock, turn.mainTrackIndex, listOf(tool, answer), stamp)
        val note = storage.appendMessageCommit("frozen", stamp, turn.revertClock, listOf(PlanItemArg("task", StepStatus.Pending)))
        val persisted = storage.getCommitsIn(0..note.index, AgentCommitType.CleanEventTypes, turn.revertClock)
        val replay = SwitchReplayInput(persisted.map { it.commit }, persisted = persisted,
            source = SwitchReplaySource(storage, note.index, turn.revertClock) {})
        val tools = listOf(SpawnTerminalTools.spec)
        val codec = ResponsesSwitchCodec(
            providerResolver = { ProviderExecutionTarget(it, ProviderTarget("https://example.invalid", "test-token"), ResponsesCompactionMode.Disabled) },
            contextBudgetTokens = { _, _ -> 3000L }, client = OfflineModelClient, tools = tools,
            prefix = { "turn instructions" },
        )
        val choice = assertIs<SwitchReplaySelection>(codec.validateReplay(replay,
            SwitchLlmRequest(settings.cwd, settings.runner.providerConfig), settings, null))
        val marker = checkNotNull(choice.handoff)
        assertEquals(SwitchMode.Clip, marker.mode)
        assertEquals(listOf(note.commit), marker.progress)
        val first = storage.commitIfAt(turn.revertClock, turn.turnClock, main, listOf(marker), stamp, replayThrough = note.index)
        suspend fun request(head: Int) = projectResponsesRequestInput(settings,
            { storage.modelWindowAt(head, turn.revertClock).map { it.commit } }, null, false, "turn instructions", tools,
            OpenAiResponsesProtocol.Unknown)
        val initial = request(first)
        assertEquals("turn instructions", initial.instructions)
        assertTrue(initial.cost(OpenAiResponsesProtocol.Unknown) <= 3000L)
        assertTrue("frozen" in initial.input.toString() && "Details omitted" in initial.input.toString())
        val accepted = marker.copy(through = HistoryPosition(first, 0), retriesRemaining = 1, accepted = true)
        val decoded = accepted.commitType.decodePayloadJson(accepted.encodePayloadJson())
        storage.commitIfAt(turn.revertClock, turn.turnClock, first, listOf(decoded), stamp)
        val after = storage.appendMessageCommit("later", stamp, turn.revertClock, emptyList())
        assertEquals(initial, request(after.index))
    }

    test("checkpoint drift refreshes retention without replacing the encrypted result") {
        val storage = InMemoryKodexAgentStorage(testResponsesSettings())
        val (_, turn) = storage.beginTurn()
        val stamp = Instant.parse("2026-12-19T00:00:00Z")
        val old = listOf(PlanItemArg("previous", StepStatus.Pending))
        val before = storage.appendMessageCommit("first", stamp, turn.revertClock, old)
        val checkpoint = StableContextCompaction(encryptedContent = "opaque", retainedItems = listOf(before.commit as StableMessageCommit))
        storage.appendMessageCommit("clear", stamp, turn.revertClock, emptyList())
        var attempts = 0
        val end = storage.commitRetainedView(listOf(checkpoint, StableResume()), before.index, turn.revertClock) { batch, head ->
            attempts++
            storage.commitIfAt(turn.revertClock, turn.turnClock, turn.mainTrackIndex, batch, stamp, replayThrough = head)
        }
        assertEquals(2, attempts)
        val result = assertIs<StableContextCompaction>(storage.modelWindowAt(end, turn.revertClock).first().commit)
        assertEquals("opaque", result.encryptedContent)
        assertEquals(listOf(StableMessageCommit("clear", todo = emptyList())),
            result.retainedItems.filterIsInstance<StableMessageCommit>().filter { it.todo != null })
    }

    test("ACP native trailing progress is frozen once for direct Responses and Gemini replay") {
        val responses = testResponsesSettings()
        val storage = InMemoryKodexAgentStorage(responses.copy(runner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp("peer"))))
        val (_, turn) = storage.beginTurn()
        val stamp = Instant.parse("2026-12-19T00:00:00Z")
        val native = StableMessageCommit("external", todo = listOf(PlanItemArg("active", StepStatus.InProgress)), acpNative = true)
        val through = storage.commitIfAt(turn.revertClock, turn.turnClock, null, listOf(native), stamp)
        val gemini = responses.copy(runner = AgentRunnerSettings.fresh(AgentProviderConfig.Gemini("gemini", OpenAiModelId("gemini-2.5-flash"))))
        val geminiCodec = GeminiLlmProvider(
            resolveTarget = { GeminiExecutionTarget("gemini", "test-key", store = false) }, toolSpecs = emptyList(),
            prefixSource = AgentContextPrefixSource { _, _ -> error("unexpected prefix") }, localTools = testResponsesProvider(OfflineModelClient),
        ).switchCodec
        val codec = ResponsesSwitchCodec(
            providerResolver = { ProviderExecutionTarget(it, ProviderTarget("https://example.invalid", "test-token"), ResponsesCompactionMode.Disabled) },
            contextBudgetTokens = { _, _ -> 3000L }, client = OfflineModelClient, tools = emptyList(),
            prefix = { "" },
        )
        for ((head, expected) in listOf(through to listOf(native),
            storage.appendMessageCommit("cli", stamp, turn.revertClock, native.todo).index to emptyList())) {
            val replay = SwitchReplayInput(emptyList(), source = SwitchReplaySource(storage, head, turn.revertClock) {},
                validateTurnPrefix = false, fromAcp = true)
            for ((target, driver) in listOf(responses to codec, gemini to geminiCodec)) {
                val choice = assertIs<SwitchReplaySelection>(driver.validateReplay(replay,
                    SwitchLlmRequest(target.cwd, target.runner.providerConfig), target, null))
                assertEquals(SwitchMode.Replay, choice.handoff?.mode)
                assertEquals(expected, choice.handoff?.progress)
            }
        }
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
            prefix = { "" },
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
