package io.github.stream29.kodex.provider.llm

import io.github.stream29.kodex.provider.llm.deepseek.DeepSeekResponses
import io.github.stream29.kodex.provider.llm.gemini.projectGeminiHistory
import io.github.stream29.kodex.provider.llm.responses.*

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Continuation

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.ext.ModelWindow
import io.github.stream29.kodex.agentstorage.contract.ext.modelWindowAt
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.canPark
import io.github.stream29.kodex.agentstate.contract.canRequestLlm
import io.github.stream29.kodex.agentstate.contract.projectAgentState
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwaitRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolDraft
import io.github.stream29.kodex.agentstorage.contract.executionPositionInGroup
import io.github.stream29.kodex.provider.llm.deepseek.projectDeepSeekHistory
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.awaitevent.AwaitEventTools
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

val requestAndHistoryProjectionTest by testSuite(compartment = { TestCompartment.Concurrent }) {
    test("Responses sends full turn instructions separately from full history projection") {
        val prefix = "workspace-data".repeat(16)
        val evidence = ModelWindow(null, listOf(IndexedAgentCommit(2L, testUserMessage("question")))).responsesSlots()
        val targets: List<Pair<LlmConfig.Responses, OpenAiResponsesProtocol>> = listOf(
            LlmConfig.Codex("codex", OpenAiModelId("gpt-5"), ReasoningEffort.Medium) to OpenAiResponsesProtocol.ChatGptOAuth,
            LlmConfig.Codex("codex", OpenAiModelId("gpt-5"), ReasoningEffort.Medium) to OpenAiResponsesProtocol.CodexApi,
            LlmConfig.DeepSeek("ds", OpenAiModelId("deepseek-v4-pro"), ReasoningEffort.High) to OpenAiResponsesProtocol.DeepSeekResponses,
        )
        for ((config, protocol) in targets) {
            val settings = testResponsesSettings(
                runner = AgentRunnerSettings.Responses(Recorded.Current(config)),
            ).copy(instructions = "configured")
            val request = ResponsesWindow(settings, config, protocol, prefix, emptyList(), null, 0L).project(evidence)
            val user = assertIs<ResponseItem.Message>(request.input.single())
            assertEquals(MessageRole.User, user.role)
            assertEquals(listOf(ContentItem.InputText("question")), user.content)
            assertTrue(request.instructions.startsWith("configured") && request.instructions.endsWith(prefix))
            val blank = ResponsesWindow(settings, config, protocol, " ", emptyList(), null, 0L).project(evidence)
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
        // Unified CompactionPoint keeps retained history and active work strictly separated.
        val window = listOf<AgentCommit>(
            CompactionPoint(
                retainedItems = listOf(progress),
                artifact = CompactionPoint.Summary(""),
                active = listOf(fallback),
                windowState = CompactionWindowState(v = 1),
            ),
        )
        val responses = ModelHistoryProjection().project(window)
        assertEquals(3, responses.size)
        val progressMessage = assertIs<ResponseItem.Message>(responses.first())
        assertEquals(MessageRole.User, progressMessage.role)
        assertTrue(progress.message in assertIs<ContentItem.InputText>(progressMessage.content.single()).text)
        assertEquals("plan", responses.filterIsInstance<ResponseItem.FunctionCall>().single().callId)
        assertEquals("plan", responses.filterIsInstance<ResponseItem.FunctionCallOutput>().single().callId)
        // Active-only CompactionPoint omits ProgressNote from active replay while retaining tool pairs.
        val noBoundary = listOf<AgentCommit>(
            CompactionPoint(
                retainedItems = emptyList(),
                artifact = null,
                active = listOf(progress, fallback),
                windowState = CompactionWindowState(v = 1),
            ),
        )
        val activeResponses = ModelHistoryProjection().project(noBoundary)
        assertEquals(2, activeResponses.size)
        assertTrue(activeResponses.none { it is ResponseItem.Message })
        assertEquals("plan", activeResponses.filterIsInstance<ResponseItem.FunctionCall>().single().callId)
        assertEquals("plan", activeResponses.filterIsInstance<ResponseItem.FunctionCallOutput>().single().callId)
        val rows = listOf(IndexedAgentCommit(2L, window.single()))
        val part = projectGeminiHistory(rows, null).first().getValue("content").jsonArray.single().jsonObject
        assertTrue(progress.message in part.getValue("text").jsonPrimitive.content)
        fun handoff(id: Int, epoch: Long, commit: Long, partIndex: Int): String {
            val point = testCompactionPoint(CompactionPoint.Handoff(commit, partIndex))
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
        val checkpoint = CompactionPoint(
            retainedItems = listOf(before.commit as IndexEvent.NoSteer.ProgressNote),
            artifact = CompactionPoint.Native(encryptedContent = "opaque"),
            active = emptyList(),
            windowState = CompactionWindowState(v = 1),
        )
        storage.appendProgressNoteIfAt(turn.revertClock, turn.turnClock, "second", "control:second", stamp)
        storage.appendProgressNoteIfAt(turn.revertClock, turn.turnClock, "first", "control:third", stamp)
        val end = storage.commitRetainedView(listOf(checkpoint, Resume()), before.commitIndex, turn.revertClock) { batch, head ->
            storage.commitIfAt(turn.revertClock, turn.turnClock, turn.mainTrackIndex, batch, stamp, replayThrough = head)
        }
        val result = assertIs<CompactionPoint>(storage.modelWindowAt(end, turn.revertClock).first().commit)
        assertEquals(checkpoint.retainedItems, result.retainedItems)
        assertEquals(checkpoint.artifact, result.artifact)
        assertEquals(
            listOf<AgentCommit>(IndexEvent.NoSteer.ProgressNote("second"), IndexEvent.NoSteer.ProgressNote("first")),
            result.active,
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
        val binding = CompactionPrivateBinding(
            protocol = OpenAiResponsesProtocol.CodexApi.name,
            providerId = "test-provider",
            model = "test-model",
            cwd = settings.cwd,
            generation = "gen-1",
            agentId = AgentId(1),
            revertClock = 0L,
        )
        val checkpoint = CompactionPoint(
            retainedItems = listOf(user),
            artifact = CompactionPoint.Native(encryptedContent = "native checkpoint"),
            active = emptyList(),
            windowState = CompactionWindowState(v = 1, privateBinding = binding),
        )
        val cursor = Continuation.Gemini("remote", "scope", "digest")
        val note = IndexEvent.NoSteer.ProgressNote("operator note, not a model message")
        val projected = ModelHistoryProjection().project(
            ModelWindow(
                checkpoint = IndexedAgentCommit(1L, checkpoint),
                suffix = listOf(
                    IndexedAgentCommit(2L, settings),
                    IndexedAgentCommit(3L, Snapshot.PendingTools(emptyList())),
                    IndexedAgentCommit(4L, cursor),
                    IndexedAgentCommit(5L, StableRetry(1, "retry")),
                    IndexedAgentCommit(6L, LlmRequestMeta.Usage(42)),
                    IndexedAgentCommit(7L, AskUserSnapshot(emptyList())),
                    IndexedAgentCommit(8L, Completed.Failure("error")),
                    IndexedAgentCommit(9L, note),
                    IndexedAgentCommit(10L, Continuation.Invalid()),
                    IndexedAgentCommit(11L, user),
                ),
            ),
        )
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

    test("responseCommits truth table matches independent projection, ordering, settlement, group position and AgentState") {
        val idA = ResponseItemId("msg_a")
        val idB = ResponseItemId("msg_b")
        val idO1 = ResponseItemId("r_o1")
        val idO2 = ResponseItemId("r_o2")
        val idR = ResponseItemId("r_plain")
        val idEmpty = ResponseItemId("msg_empty")

        val content1 = listOf(ContentItem.OutputText("first"))
        val content2 = listOf(ContentItem.OutputText("second"))
        val userContent = listOf(ContentItem.InputText("user-in"))
        val emptyContent = emptyList<ContentItem>()

        val msgA = ResponseItem.Message(id = idA, role = MessageRole.Assistant, content = content1, phase = null)
        val msgA2 = ResponseItem.Message(id = idB, role = MessageRole.Assistant, content = content2, phase = null)
        val msgC = ResponseItem.Message(id = idA, role = MessageRole.Assistant, content = content1, phase = MessagePhase.Commentary)
        val msgC2 = ResponseItem.Message(id = idB, role = MessageRole.Assistant, content = content2, phase = MessagePhase.Commentary)
        val msgF = ResponseItem.Message(id = idA, role = MessageRole.Assistant, content = content1, phase = MessagePhase.FinalAnswer)
        val msgF2 = ResponseItem.Message(id = idB, role = MessageRole.Assistant, content = content2, phase = MessagePhase.FinalAnswer)
        val msgEmpty = ResponseItem.Message(id = idEmpty, role = MessageRole.Assistant, content = emptyContent, phase = MessagePhase.FinalAnswer)
        val msgU = ResponseItem.Message(id = ResponseItemId("msg_u"), role = MessageRole.User, content = userContent, phase = null)

        val rawO1 = ResponseItem.Reasoning(id = idO1, encryptedContent = "opaque-1")
        val rawO2 = ResponseItem.Reasoning(id = idO2, encryptedContent = "opaque-2")
        val rawR = ResponseItem.Reasoning(
            id = idR,
            summary = listOf(ReasoningItemReasoningSummary.SummaryText("readable")),
        )
        val toolCall = testFunctionCall("frame", "call_read")
        val toolCall2 = testFunctionCall("second", "call_read_2")
        val awaitCall = ResponseItem.FunctionCall(
            id = ResponseItemId("item_await"),
            name = AwaitEventTools.Name,
            arguments = """{"message":"wait","timeout":5}""",
            callId = "call_await",
        )
        val anchorTime = Instant.parse("2026-12-28T00:00:00Z")
        val logCommit = LlmRequestMeta.Usage(42)

        val commitC1 = AssistantMessage.Commentary(content1, idA)
        val commitF1 = AssistantMessage.Final(content1, idA, MessagePhase.FinalAnswer)
        val commitC2 = AssistantMessage.Commentary(content2, idB)
        val commitF2 = AssistantMessage.Final(content2, idB, MessagePhase.FinalAnswer)
        val commitEmptyC = AssistantMessage.Commentary(emptyContent, idEmpty)
        val commitO1 = StableReasoning(rawO1)
        val commitO2 = StableReasoning(rawO2)
        val commitR = StableReasoning(rawR)

        val wireC1 = ResponseItem.Message(id = idA, role = MessageRole.Assistant, content = content1, phase = MessagePhase.Commentary)
        val wireF1 = ResponseItem.Message(id = idA, role = MessageRole.Assistant, content = content1, phase = MessagePhase.FinalAnswer)
        val wireC2 = ResponseItem.Message(id = idB, role = MessageRole.Assistant, content = content2, phase = MessagePhase.Commentary)
        val wireF2 = ResponseItem.Message(id = idB, role = MessageRole.Assistant, content = content2, phase = MessagePhase.FinalAnswer)

        data class HostedFixture(
            val label: String,
            val wire: List<ResponseItem.HistoryItem>,
            val commit: AgentCommit,
            val replay: List<ResponseItem.HistoryItem>,
        )
        val searchCall = testSearchCall()
        val searchOutput = testSearchOutput()
        val webSearchItem = ResponseItem.WebSearchCall(
            id = ResponseItemId("ws_1"),
            status = "completed",
            action = WebSearchAction.Search(query = "kodex"),
        )
        val imageGenItem = ResponseItem.ImageGenerationCall(
            id = ResponseItemId("img_1"),
            status = "completed",
            result = "b64",
        )
        val hostedFixtures = listOf(
            HostedFixture("WebSearch", listOf(webSearchItem), StableWebSearchCall(webSearchItem), listOf(webSearchItem)),
            HostedFixture("ImageGen", listOf(imageGenItem), StableImageGenerationCall(imageGenItem), listOf(imageGenItem)),
            HostedFixture(
                "ServerToolSearch",
                listOf(searchCall, searchOutput),
                StableServerToolSearch(searchCall, searchOutput),
                listOf(searchCall, searchOutput),
            ),
        )

        data class TruthCase(
            val label: String,
            val items: List<ResponseItem.HistoryItem>,
            val endsTurn: Boolean = true,
            val expectedCommits: List<AgentCommit>,
            val expectedCallIds: List<String> = emptyList(),
            val expectedPosition: AgentCommit?,
            val expectedState: AgentState,
            val expectedReplay: List<ResponseItem.HistoryItem>,
            val expectCanRequestLlm: Boolean,
            val expectCanPark: Boolean,
            val verifyPendingExact: ((List<PendingRecord>) -> Unit)? = null,
        )

        fun verifyCase(protocol: OpenAiResponsesProtocol, case: TruthCase) {
            val (actualCommits, actualDrafts) = responseCommits(case.items, protocol, emptyList(), endsTurn = case.endsTurn)
            val ctx = "[${protocol.name}] ${case.label}"
            assertEquals(case.expectedCommits, actualCommits, ctx)
            assertEquals(case.expectedCallIds, actualDrafts.map { it.callId }, ctx)
            val anchoredPending = actualDrafts.map { draft ->
                when (draft) {
                    is PendingToolDraft.Ready -> draft.record
                    is PendingToolDraft.Await -> draft.intent.anchor(anchorTime)
                }
            }
            val group = buildList {
                addAll(actualCommits)
                add(logCommit)
                if (anchoredPending.isNotEmpty()) add(Snapshot.PendingTools(anchoredPending))
            }
            val actualPosition = group.executionPositionInGroup { it.commitType }
            assertEquals(case.expectedPosition, actualPosition, ctx)
            val actualState = projectAgentState(actualPosition?.commitType, anchoredPending) { checkNotNull(actualPosition) }
            val expectedState = when (val exp = case.expectedState) {
                is AgentState.ToolPending -> AgentState.ToolPending(anchoredPending)
                is AgentState.AwaitPending -> AgentState.AwaitPending(anchoredPending.filterIsInstance<PendingAwaitRecord>())
                else -> exp
            }
            assertEquals(expectedState, actualState, ctx)
            case.verifyPendingExact?.invoke(anchoredPending)
            assertEquals(case.expectCanRequestLlm, actualState.canRequestLlm, ctx)
            assertEquals(case.expectCanPark, actualState.canPark, ctx)
            assertEquals(case.expectedReplay, ModelHistoryProjection().project(group), ctx)
        }

        val dummyPending = listOf(testFunctionCall("frame", "call_read").toPendingToolDraft().let {
            (it as PendingToolDraft.Ready).record
        })
        val dummyAwait = listOf(
            PendingAwait(
                callId = "call_await",
                itemId = ResponseItemId("item_await"),
                arguments = AwaitEventArguments("wait", 5),
                timeoutAt = Instant.parse("2026-12-28T00:00:05Z"),
            ),
        )

        val coreCases = buildList {
            add(TruthCase("A", listOf(msgA), expectedCommits = listOf(commitF1), expectedPosition = commitF1, expectedState = AgentState.Completed.Success, expectedReplay = listOf(wireF1), expectCanRequestLlm = false, expectCanPark = true))
            add(TruthCase("f", listOf(msgF), expectedCommits = listOf(commitF1), expectedPosition = commitF1, expectedState = AgentState.Completed.Success, expectedReplay = listOf(wireF1), expectCanRequestLlm = false, expectCanPark = true))
            add(TruthCase("O,A,O", listOf(rawO1, msgA, rawO2), expectedCommits = listOf(commitO1, commitF1, commitO2, Completed.Success), expectedPosition = Completed.Success, expectedState = AgentState.Completed.Success, expectedReplay = listOf(rawO1, wireF1, rawO2), expectCanRequestLlm = false, expectCanPark = true))
            add(TruthCase("f,O,O", listOf(msgF, rawO1, rawO2), expectedCommits = listOf(commitF1, commitO1, commitO2, Completed.Success), expectedPosition = Completed.Success, expectedState = AgentState.Completed.Success, expectedReplay = listOf(wireF1, rawO1, rawO2), expectCanRequestLlm = false, expectCanPark = true))
            add(TruthCase("c", listOf(msgC), expectedCommits = listOf(commitC1, Completed.Success), expectedPosition = Completed.Success, expectedState = AgentState.Completed.Success, expectedReplay = listOf(wireC1), expectCanRequestLlm = false, expectCanPark = true))
            add(TruthCase("c,O", listOf(msgC, rawO1), expectedCommits = listOf(commitC1, commitO1, Completed.Success), expectedPosition = Completed.Success, expectedState = AgentState.Completed.Success, expectedReplay = listOf(wireC1, rawO1), expectCanRequestLlm = false, expectCanPark = true))
            add(TruthCase("A,R", listOf(msgA, rawR), expectedCommits = listOf(commitC1, commitR, Completed.Success), expectedPosition = Completed.Success, expectedState = AgentState.Completed.Success, expectedReplay = listOf(wireC1), expectCanRequestLlm = false, expectCanPark = true))
            add(TruthCase("A,O,R", listOf(msgA, rawO1, rawR), expectedCommits = listOf(commitC1, commitO1, commitR, Completed.Success), expectedPosition = Completed.Success, expectedState = AgentState.Completed.Success, expectedReplay = listOf(wireC1, rawO1), expectCanRequestLlm = false, expectCanPark = true))
            add(TruthCase("A,R,O", listOf(msgA, rawR, rawO1), expectedCommits = listOf(commitC1, commitR, commitO1, Completed.Success), expectedPosition = Completed.Success, expectedState = AgentState.Completed.Success, expectedReplay = listOf(wireC1, rawO1), expectCanRequestLlm = false, expectCanPark = true))
            add(TruthCase("f,R", listOf(msgF, rawR), expectedCommits = listOf(commitF1, commitR, Completed.Success), expectedPosition = Completed.Success, expectedState = AgentState.Completed.Success, expectedReplay = listOf(wireF1), expectCanRequestLlm = false, expectCanPark = true))
            add(TruthCase("f,O,R", listOf(msgF, rawO1, rawR), expectedCommits = listOf(commitF1, commitO1, commitR, Completed.Success), expectedPosition = Completed.Success, expectedState = AgentState.Completed.Success, expectedReplay = listOf(wireF1, rawO1), expectCanRequestLlm = false, expectCanPark = true))
            add(TruthCase("A,A", listOf(msgA, msgA2), expectedCommits = listOf(commitC1, commitF2), expectedPosition = commitF2, expectedState = AgentState.Completed.Success, expectedReplay = listOf(wireC1, wireF2), expectCanRequestLlm = false, expectCanPark = true))
            add(TruthCase("c,f", listOf(msgC, msgF2), expectedCommits = listOf(commitC1, commitF2), expectedPosition = commitF2, expectedState = AgentState.Completed.Success, expectedReplay = listOf(wireC1, wireF2), expectCanRequestLlm = false, expectCanPark = true))
            add(TruthCase("f,A", listOf(msgF, msgA2), expectedCommits = listOf(commitC1, commitF2), expectedPosition = commitF2, expectedState = AgentState.Completed.Success, expectedReplay = listOf(wireC1, wireF2), expectCanRequestLlm = false, expectCanPark = true))
            add(TruthCase("f,f", listOf(msgF, msgF2), expectedCommits = listOf(commitC1, commitF2), expectedPosition = commitF2, expectedState = AgentState.Completed.Success, expectedReplay = listOf(wireC1, wireF2), expectCanRequestLlm = false, expectCanPark = true))
            add(TruthCase("A,O,A,O", listOf(msgA, rawO1, msgA2, rawO2), expectedCommits = listOf(commitC1, commitO1, commitF2, commitO2, Completed.Success), expectedPosition = Completed.Success, expectedState = AgentState.Completed.Success, expectedReplay = listOf(wireC1, rawO1, wireF2, rawO2), expectCanRequestLlm = false, expectCanPark = true))
            add(TruthCase("f,A,R", listOf(msgF, msgA2, rawR), expectedCommits = listOf(commitC1, commitC2, commitR, Completed.Success), expectedPosition = Completed.Success, expectedState = AgentState.Completed.Success, expectedReplay = listOf(wireC1, wireC2), expectCanRequestLlm = false, expectCanPark = true))
            add(TruthCase("A,c", listOf(msgA, msgC2), expectedCommits = listOf(commitC1, commitC2, Completed.Success), expectedPosition = Completed.Success, expectedState = AgentState.Completed.Success, expectedReplay = listOf(wireC1, wireC2), expectCanRequestLlm = false, expectCanPark = true))
            add(TruthCase("c,c", listOf(msgC, msgC2), expectedCommits = listOf(commitC1, commitC2, Completed.Success), expectedPosition = Completed.Success, expectedState = AgentState.Completed.Success, expectedReplay = listOf(wireC1, wireC2), expectCanRequestLlm = false, expectCanPark = true))
            add(TruthCase("f,c", listOf(msgF, msgC2), expectedCommits = listOf(commitC1, commitC2, Completed.Success), expectedPosition = Completed.Success, expectedState = AgentState.Completed.Success, expectedReplay = listOf(wireC1, wireC2), expectCanRequestLlm = false, expectCanPark = true))
            add(TruthCase("empty-assistant,O", listOf(msgEmpty, rawO1), expectedCommits = listOf(commitEmptyC, commitO1, Completed.Success), expectedPosition = Completed.Success, expectedState = AgentState.Completed.Success, expectedReplay = listOf(rawO1), expectCanRequestLlm = false, expectCanPark = true))
            add(TruthCase("A,empty-assistant", listOf(msgA, msgEmpty), expectedCommits = listOf(commitC1, commitEmptyC, Completed.Success), expectedPosition = Completed.Success, expectedState = AgentState.Completed.Success, expectedReplay = listOf(wireC1), expectCanRequestLlm = false, expectCanPark = true))
            add(TruthCase("f,empty-assistant", listOf(msgF, msgEmpty), expectedCommits = listOf(commitC1, commitEmptyC, Completed.Success), expectedPosition = Completed.Success, expectedState = AgentState.Completed.Success, expectedReplay = listOf(wireC1), expectCanRequestLlm = false, expectCanPark = true))
            add(TruthCase("empty-assistant,A", listOf(msgEmpty, msgA2), expectedCommits = listOf(commitEmptyC, commitF2), expectedPosition = commitF2, expectedState = AgentState.Completed.Success, expectedReplay = listOf(wireF2), expectCanRequestLlm = false, expectCanPark = true))
            add(TruthCase("O", listOf(rawO1), expectedCommits = listOf(commitO1, Completed.Success), expectedPosition = Completed.Success, expectedState = AgentState.Completed.Success, expectedReplay = listOf(rawO1), expectCanRequestLlm = false, expectCanPark = true))
            add(TruthCase("R", listOf(rawR), expectedCommits = listOf(commitR, Completed.Success), expectedPosition = Completed.Success, expectedState = AgentState.Completed.Success, expectedReplay = emptyList(), expectCanRequestLlm = false, expectCanPark = true))

            // endTurn = false rows
            add(TruthCase("no-end A", listOf(msgA), endsTurn = false, expectedCommits = listOf(commitC1), expectedPosition = commitC1, expectedState = AgentState.AssistantCommentary, expectedReplay = listOf(wireC1), expectCanRequestLlm = true, expectCanPark = false))
            add(TruthCase("no-end f,O", listOf(msgF, rawO1), endsTurn = false, expectedCommits = listOf(commitC1, commitO1), expectedPosition = commitO1, expectedState = AgentState.AssistantCommentary, expectedReplay = listOf(wireC1, rawO1), expectCanRequestLlm = true, expectCanPark = false))
            add(TruthCase("no-end R", listOf(rawR), endsTurn = false, expectedCommits = listOf(commitR), expectedPosition = commitR, expectedState = AgentState.AssistantCommentary, expectedReplay = emptyList(), expectCanRequestLlm = true, expectCanPark = false))

            // Hosted tool rows across all 3 H types
            for (h in hostedFixtures) {
                add(TruthCase("${h.label},A", h.wire + msgA, expectedCommits = listOf(h.commit, commitF1), expectedPosition = commitF1, expectedState = AgentState.Completed.Success, expectedReplay = h.replay + wireF1, expectCanRequestLlm = false, expectCanPark = true))
                add(TruthCase("${h.label},f,O", h.wire + listOf<ResponseItem.HistoryItem>(msgF, rawO1), expectedCommits = listOf(h.commit, commitF1, commitO1, Completed.Success), expectedPosition = Completed.Success, expectedState = AgentState.Completed.Success, expectedReplay = h.replay + listOf<ResponseItem.HistoryItem>(wireF1, rawO1), expectCanRequestLlm = false, expectCanPark = true))
                add(TruthCase("A,${h.label}", listOf<ResponseItem.HistoryItem>(msgA) + h.wire, expectedCommits = listOf(commitC1, h.commit, Completed.Success), expectedPosition = Completed.Success, expectedState = AgentState.Completed.Success, expectedReplay = listOf<ResponseItem.HistoryItem>(wireC1) + h.replay, expectCanRequestLlm = false, expectCanPark = true))
                add(TruthCase("f,${h.label},O", listOf<ResponseItem.HistoryItem>(msgF) + h.wire + rawO1, expectedCommits = listOf(commitC1, h.commit, commitO1, Completed.Success), expectedPosition = Completed.Success, expectedState = AgentState.Completed.Success, expectedReplay = listOf<ResponseItem.HistoryItem>(wireC1) + h.replay + rawO1, expectCanRequestLlm = false, expectCanPark = true))
                add(TruthCase("A,${h.label},A", listOf<ResponseItem.HistoryItem>(msgA) + h.wire + msgA2, expectedCommits = listOf(commitC1, h.commit, commitF2), expectedPosition = commitF2, expectedState = AgentState.Completed.Success, expectedReplay = listOf<ResponseItem.HistoryItem>(wireC1) + h.replay + wireF2, expectCanRequestLlm = false, expectCanPark = true))
                add(TruthCase("only-${h.label}", h.wire, expectedCommits = listOf(h.commit, Completed.Success), expectedPosition = Completed.Success, expectedState = AgentState.Completed.Success, expectedReplay = h.replay, expectCanRequestLlm = false, expectCanPark = true))
                add(TruthCase("no-end ${h.label}", h.wire, endsTurn = false, expectedCommits = listOf(h.commit), expectedPosition = h.commit, expectedState = AgentState.ToolCompleted, expectedReplay = h.replay, expectCanRequestLlm = true, expectCanPark = false))
                for (endsTurn in listOf(true, false)) {
                    add(TruthCase("${h.label},T endsTurn=$endsTurn", h.wire + toolCall, endsTurn = endsTurn, expectedCommits = listOf(h.commit), expectedCallIds = listOf("call_read"), expectedPosition = h.commit, expectedState = AgentState.ToolPending(dummyPending), expectedReplay = h.replay, expectCanRequestLlm = false, expectCanPark = false))
                }
            }

            // Local pending tool rows for both endsTurn = true and endsTurn = false
            for (endsTurn in listOf(true, false)) {
                add(TruthCase("T endsTurn=$endsTurn", listOf(toolCall), endsTurn = endsTurn, expectedCommits = emptyList(), expectedCallIds = listOf("call_read"), expectedPosition = null, expectedState = AgentState.ToolPending(dummyPending), expectedReplay = emptyList(), expectCanRequestLlm = false, expectCanPark = false))
                add(TruthCase("A,T,O endsTurn=$endsTurn", listOf(msgA, toolCall, rawO1), endsTurn = endsTurn, expectedCommits = listOf(commitC1, commitO1), expectedCallIds = listOf("call_read"), expectedPosition = commitO1, expectedState = AgentState.ToolPending(dummyPending), expectedReplay = listOf(wireC1, rawO1), expectCanRequestLlm = false, expectCanPark = false))
                add(TruthCase("f,T endsTurn=$endsTurn", listOf(msgF, toolCall), endsTurn = endsTurn, expectedCommits = listOf(commitC1), expectedCallIds = listOf("call_read"), expectedPosition = commitC1, expectedState = AgentState.ToolPending(dummyPending), expectedReplay = listOf(wireC1), expectCanRequestLlm = false, expectCanPark = false))
                add(
                    TruthCase(
                        "T_await endsTurn=$endsTurn",
                        listOf(awaitCall),
                        endsTurn = endsTurn,
                        expectedCommits = emptyList(),
                        expectedCallIds = listOf("call_await"),
                        expectedPosition = null,
                        expectedState = AgentState.AwaitPending(dummyAwait),
                        expectedReplay = emptyList(),
                        expectCanRequestLlm = false,
                        expectCanPark = true,
                        verifyPendingExact = { pending -> assertEquals(dummyAwait, pending) },
                    ),
                )
                add(
                    TruthCase(
                        "mixed T,T_await endsTurn=$endsTurn",
                        listOf(toolCall, awaitCall),
                        endsTurn = endsTurn,
                        expectedCommits = emptyList(),
                        expectedCallIds = listOf("call_read", "call_await"),
                        expectedPosition = null,
                        expectedState = AgentState.ToolPending(dummyPending + dummyAwait),
                        expectedReplay = emptyList(),
                        expectCanRequestLlm = false,
                        expectCanPark = false,
                        verifyPendingExact = { pending ->
                            assertEquals(2, pending.size)
                            assertEquals("call_read", assertIs<PendingToolCall>(pending[0]).callId)
                            assertEquals(dummyAwait.single(), pending[1])
                        },
                    ),
                )
                // Ensure candidate uses stable commit index rather than wire index when tool calls precede assistant output.
                add(TruthCase("T1,f,T2,A,O endsTurn=$endsTurn", listOf(toolCall, msgF, toolCall2, msgA2, rawO1), endsTurn = endsTurn, expectedCommits = listOf(commitC1, commitC2, commitO1), expectedCallIds = listOf("call_read", "call_read_2"), expectedPosition = commitO1, expectedState = AgentState.ToolPending(dummyPending), expectedReplay = listOf(wireC1, wireC2, rawO1), expectCanRequestLlm = false, expectCanPark = false))
            }

            // Interleaved ServerToolSearch call -> assistant -> output still treats hosted tool as clearing candidate.
            add(
                TruthCase(
                    "ServerToolSearchCall,A,ServerToolSearchOutput",
                    listOf(searchCall, msgA, searchOutput),
                    expectedCommits = listOf(commitC1, StableServerToolSearch(searchCall, searchOutput), Completed.Success),
                    expectedPosition = Completed.Success,
                    expectedState = AgentState.Completed.Success,
                    expectedReplay = listOf(wireC1, searchCall, searchOutput),
                    expectCanRequestLlm = false,
                    expectCanPark = true,
                ),
            )
        }

        // RL33: responses with no semantic output (empty or lone blank assistant) or unexpected user-role items are rejected.
        val rejectedCases = listOf(
            Triple("empty-assistant", listOf<ResponseItem.HistoryItem>(msgEmpty), true),
            Triple("no-end empty-assistant", listOf<ResponseItem.HistoryItem>(msgEmpty), false),
            Triple("empty-output", emptyList(), true),
            Triple("no-end empty", emptyList(), false),
            Triple("U", listOf<ResponseItem.HistoryItem>(msgU), true),
            Triple("A,U,O", listOf<ResponseItem.HistoryItem>(msgA, msgU, rawO1), true),
            Triple("U,A,O", listOf<ResponseItem.HistoryItem>(msgU, msgA, rawO1), true),
            Triple("no-end U", listOf<ResponseItem.HistoryItem>(msgU), false),
        )
        for (protocol in listOf(OpenAiResponsesProtocol.CodexApi, OpenAiResponsesProtocol.ChatGptOAuth)) {
            for (case in coreCases) {
                verifyCase(protocol, case)
            }
            for ((label, items, endsTurn) in rejectedCases) {
                assertFailsWith<IllegalStateException>("[${protocol.name}] $label") {
                    responseCommits(items, protocol, emptyList(), endsTurn = endsTurn)
                }
            }
        }
    }

    test("responseCommits exhausts ContentItem validity, blank assistant clearing, and opaque vs readable reasoning") {
        val protocol = OpenAiResponsesProtocol.CodexApi
        val msgId = ResponseItemId("msg_content")
        val prior = ResponseItem.Message(
            id = ResponseItemId("msg_prior"),
            role = MessageRole.Assistant,
            content = listOf(ContentItem.OutputText("prior")),
            phase = MessagePhase.FinalAnswer,
        )
        val priorCommentary = AssistantMessage.Commentary(prior.content, prior.id)
        val priorFinal = AssistantMessage.Final(prior.content, prior.id, MessagePhase.FinalAnswer)
        val priorImplicit = ResponseItem.Message(
            id = ResponseItemId("msg_implicit"),
            role = MessageRole.Assistant,
            content = listOf(ContentItem.OutputText("implicit")),
            phase = null,
        )
        val priorImplicitCommentary = AssistantMessage.Commentary(priorImplicit.content, priorImplicit.id)

        // Valid ContentItem variants (including pure image where .text is empty)
        val imagePart = ContentItem.InputImage("data:image/png;base64,AA==", ImageDetail.Low)
        for (parts in listOf(
            listOf(ContentItem.InputText("ok")),
            listOf(ContentItem.OutputText("ok")),
            listOf(imagePart),
            listOf(ContentItem.OutputText("   "), imagePart),
        )) {
            val item = ResponseItem.Message(id = msgId, role = MessageRole.Assistant, content = parts, phase = null)
            val (commits, pending) = responseCommits(listOf(item), protocol, emptyList())
            assertTrue(pending.isEmpty())
            val finalCommit = assertIs<AssistantMessage.Final>(commits.single())
            assertEquals(parts, finalCommit.content)
            assertEquals(msgId, finalCommit.id)
            assertEquals(MessagePhase.FinalAnswer, finalCommit.phase)
            if (parts == listOf(imagePart)) {
                assertEquals("", finalCommit.text)
            }
            assertEquals(
                listOf(ResponseItem.Message(id = msgId, role = MessageRole.Assistant, content = parts, phase = MessagePhase.FinalAnswer)),
                ModelHistoryProjection().project(commits),
            )
        }

        // Empty and blank assistant variants (including explicit final_answer)
        val priorCommentaryWire = ResponseItem.Message(
            id = prior.id,
            role = MessageRole.Assistant,
            content = prior.content,
            phase = MessagePhase.Commentary,
        )
        for (blankParts in listOf(
            emptyList(),
            listOf(ContentItem.InputText("")),
            listOf(ContentItem.InputText(" \t\n ")),
            listOf(ContentItem.OutputText("")),
            listOf(ContentItem.OutputText("   ")),
            listOf(ContentItem.InputImage("")),
            listOf(ContentItem.InputImage("  ")),
            listOf(ContentItem.InputText(""), ContentItem.OutputText(" "), ContentItem.InputImage(" ")),
        )) {
            val blank = ResponseItem.Message(id = msgId, role = MessageRole.Assistant, content = blankParts, phase = MessagePhase.FinalAnswer)
            val expectedBlank = AssistantMessage.Commentary(blankParts, msgId)
            assertFailsWith<IllegalStateException> {
                responseCommits(listOf(blank), protocol, emptyList())
            }

            val (afterFinal, _) = responseCommits(listOf(prior, blank), protocol, emptyList())
            assertEquals(listOf(priorCommentary, expectedBlank, Completed.Success), afterFinal)
            val expectedBlankReplay = if (blankParts.isEmpty()) {
                emptyList()
            } else {
                listOf(ResponseItem.Message(id = msgId, role = MessageRole.Assistant, content = blankParts, phase = MessagePhase.Commentary))
            }
            assertEquals(listOf(priorCommentaryWire) + expectedBlankReplay, ModelHistoryProjection().project(afterFinal))
        }

        // Opaque reasoning variants: null or empty content with empty summary and non-blank ciphertext
        for (opaque in listOf(
            ResponseItem.Reasoning(id = ResponseItemId("o_null"), encryptedContent = "enc", summary = emptyList(), content = null),
            ResponseItem.Reasoning(id = ResponseItemId("o_empty"), encryptedContent = "enc", summary = emptyList(), content = emptyList()),
        )) {
            val (commits, _) = responseCommits(listOf(priorImplicit, opaque), protocol, emptyList())
            assertEquals(listOf(AssistantMessage.Final(priorImplicit.content, priorImplicit.id, MessagePhase.FinalAnswer), StableReasoning(opaque), Completed.Success), commits)
            assertEquals(
                listOf(ResponseItem.Message(id = priorImplicit.id, role = MessageRole.Assistant, content = priorImplicit.content, phase = MessagePhase.FinalAnswer), opaque),
                ModelHistoryProjection().project(commits),
            )
        }

        // Non-opaque reasoning variants (R): clear implicit A, preserve explicit f
        val nonOpaqueCases = listOf(
            ResponseItem.Reasoning(id = ResponseItemId("r_shell")) to null,
            ResponseItem.Reasoning(id = ResponseItemId("r_blank_enc"), encryptedContent = "   ") to null,
            ResponseItem.Reasoning(id = ResponseItemId("r_blank_sum"), encryptedContent = "enc", summary = listOf(ReasoningItemReasoningSummary.SummaryText(" "))) to "enc",
            ResponseItem.Reasoning(id = ResponseItemId("r_sum"), summary = listOf(ReasoningItemReasoningSummary.SummaryText("thought"))) to null,
            ResponseItem.Reasoning(id = ResponseItemId("r_blank_cnt"), encryptedContent = "enc", content = listOf(ReasoningItemContent.ReasoningText(" "))) to "enc",
            ResponseItem.Reasoning(id = ResponseItemId("r_empty_cnt"), encryptedContent = "enc", content = listOf(ReasoningItemContent.ReasoningText(""))) to "enc",
            ResponseItem.Reasoning(id = ResponseItemId("r_text"), content = listOf(ReasoningItemContent.Text("plain"))) to null,
            ResponseItem.Reasoning(id = ResponseItemId("r_both"), encryptedContent = "enc", summary = listOf(ReasoningItemReasoningSummary.SummaryText("s")), content = listOf(ReasoningItemContent.ReasoningText("t"))) to "enc",
        )
        for ((raw, normalizedEnc) in nonOpaqueCases) {
            val normalized = raw.copy(encryptedContent = normalizedEnc)
            val expectStandaloneSemantic = normalizedEnc != null || raw.id?.value in setOf("r_sum", "r_text")
            if (expectStandaloneSemantic) {
                assertEquals(
                    listOf(StableReasoning(normalized), Completed.Success),
                    responseCommits(listOf(raw), protocol, emptyList()).first,
                    raw.id?.value,
                )
            } else {
                assertFailsWith<IllegalStateException>(raw.id?.value) {
                    responseCommits(listOf(raw), protocol, emptyList())
                }
            }
            val (afterImplicit, _) = responseCommits(listOf(priorImplicit, raw), protocol, emptyList())
            assertEquals(listOf(priorImplicitCommentary, StableReasoning(normalized), Completed.Success), afterImplicit, raw.id?.value)

            val (afterExplicit, _) = responseCommits(listOf(prior, raw), protocol, emptyList())
            assertEquals(listOf(priorFinal, StableReasoning(normalized), Completed.Success), afterExplicit, raw.id?.value)
            val expectedReasoningReplay = if (normalizedEnc != null) listOf(normalized) else emptyList()
            assertEquals(
                listOf<ResponseItem.HistoryItem>(ResponseItem.Message(id = prior.id, role = MessageRole.Assistant, content = prior.content, phase = MessagePhase.FinalAnswer)) + expectedReasoningReplay,
                ModelHistoryProjection().project(afterExplicit),
                raw.id?.value,
            )
        }
    }

    test("responseCommits normalizes DeepSeek reasoning before classification and rejects unsupported DeepSeek outputs") {
        val deepSeek = OpenAiResponsesProtocol.DeepSeekResponses
        val model = OpenAiModelId("deepseek-v4-pro")
        val idA = ResponseItemId("ds_a")
        val idF = ResponseItemId("ds_f")
        val content = listOf(ContentItem.OutputText("answer"))
        val msgA = ResponseItem.Message(id = idA, role = MessageRole.Assistant, content = content, phase = null)
        val msgF = ResponseItem.Message(id = idF, role = MessageRole.Assistant, content = content, phase = MessagePhase.FinalAnswer)
        val opaque = ResponseItem.Reasoning(id = ResponseItemId("ds_r"), encryptedContent = "opaque-placeholder")
        val stripped = opaque.copy(encryptedContent = null)
        val plaintext = ResponseItem.Reasoning(
            id = ResponseItemId("ds_rt"),
            encryptedContent = "opaque-placeholder",
            content = listOf(ReasoningItemContent.ReasoningText("step")),
        )
        val strippedPlain = plaintext.copy(encryptedContent = null)

        // DeepSeek strips encryptedContent first, so opaque reasoning becomes R and clears implicit A.
        val (implicitWithOpaque, _) = responseCommits(listOf(msgA, opaque), deepSeek, emptyList())
        assertEquals(listOf(AssistantMessage.Commentary(content, idA), StableReasoning(stripped), Completed.Success), implicitWithOpaque)
        assertEquals(
            listOf(ResponseItem.Message(role = MessageRole.Assistant, content = content, phase = null)),
            projectDeepSeekHistory(implicitWithOpaque, model),
        )

        // Explicit final_answer still survives R after DeepSeek strips ciphertext.
        val (explicitWithOpaque, _) = responseCommits(listOf(msgF, opaque), deepSeek, emptyList())
        assertEquals(listOf(AssistantMessage.Final(content, idF, MessagePhase.FinalAnswer), StableReasoning(stripped), Completed.Success), explicitWithOpaque)
        assertEquals(
            listOf(ResponseItem.Message(id = idF, role = MessageRole.Assistant, content = content, phase = MessagePhase.FinalAnswer)),
            ModelHistoryProjection().project(explicitWithOpaque),
        )

        // Plaintext reasoning is preserved for DeepSeek replay and still clears implicit A.
        val (implicitWithPlain, _) = responseCommits(listOf(msgA, plaintext), deepSeek, emptyList())
        assertEquals(listOf(AssistantMessage.Commentary(content, idA), StableReasoning(strippedPlain), Completed.Success), implicitWithPlain)
        assertEquals(
            listOf(
                ResponseItem.Message(role = MessageRole.Assistant, content = content, phase = null),
                ResponseItem.Reasoning(content = listOf(ReasoningItemContent.ReasoningText("step"))),
            ),
            projectDeepSeekHistory(implicitWithPlain, model),
        )

        assertFailsWith<IllegalArgumentException> {
            responseCommits(listOf(ResponseItem.Message(role = MessageRole.User, content = listOf(ContentItem.InputText("u")))), deepSeek, emptyList())
        }
        assertFailsWith<IllegalStateException> {
            responseCommits(listOf(ResponseItem.WebSearchCall(status = "completed")), deepSeek, emptyList())
        }
        assertFailsWith<IllegalStateException> {
            responseCommits(listOf(ResponseItem.ImageGenerationCall(status = "completed", result = "b64")), deepSeek, emptyList())
        }
        assertFailsWith<IllegalStateException> {
            responseCommits(listOf(testSearchCall(), testSearchOutput()), deepSeek, emptyList())
        }
    }

    test("responseCommits rejects invalid roles, unexpected items, malformed search pairs, duplicate call ids, and unknown protocol") {
        val protocol = OpenAiResponsesProtocol.CodexApi
        assertFailsWith<IllegalStateException> {
            responseCommits(listOf(ResponseItem.Message(role = MessageRole.Developer, content = emptyList())), protocol, emptyList())
        }
        assertFailsWith<IllegalStateException> {
            responseCommits(listOf(ResponseItem.Message(role = MessageRole.Tool, content = emptyList())), protocol, emptyList())
        }
        assertFailsWith<IllegalStateException> {
            responseCommits(listOf(ResponseItem.AgentMessage(author = "a", recipient = "b", content = emptyList())), protocol, emptyList())
        }
        assertFailsWith<IllegalStateException> {
            responseCommits(listOf(testSearchOutput()), protocol, emptyList())
        }
        assertFailsWith<IllegalStateException> {
            responseCommits(listOf(testSearchCall()), protocol, emptyList())
        }
        assertFailsWith<IllegalStateException> {
            responseCommits(listOf(testSearchCall(), testSearchCall(), testSearchOutput()), protocol, emptyList())
        }
        assertFailsWith<IllegalArgumentException> {
            responseCommits(listOf(testFunctionCall("a", "dup"), testFunctionCall("b", "dup")), protocol, emptyList())
        }
        assertFailsWith<IllegalStateException> {
            responseCommits(
                listOf(ResponseItem.LocalShellCall(status = LocalShellStatus.Completed, action = LocalShellAction.Exec(command = listOf("pwd")))),
                protocol,
                emptyList(),
            )
        }
        assertFailsWith<IllegalStateException> {
            responseCommits(listOf(ResponseItem.Compaction(encryptedContent = "opaque")), protocol, emptyList())
        }
        assertFailsWith<IllegalStateException> {
            responseCommits(listOf(ResponseItem.FunctionCallOutput(callId = "c1", output = FunctionCallOutputPayload.fromText("ok"))), protocol, emptyList())
        }
        assertFailsWith<IllegalStateException> {
            responseCommits(emptyList(), OpenAiResponsesProtocol.Unknown, emptyList())
        }
    }
}
