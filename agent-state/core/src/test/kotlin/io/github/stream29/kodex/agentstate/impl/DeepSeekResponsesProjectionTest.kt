package io.github.stream29.kodex.agentstate.impl

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.*
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import kotlinx.coroutines.flow.flowOf
import kotlin.test.*

private val deepSeek = OpenAiResponsesProtocol.DeepSeekResponses
private val flash = OpenAiModelId("deepseek-flash")
private val pro = OpenAiModelId("deepseek-v4-pro")
private val flashConfig = AgentProviderConfig.Responses("ds", flash, ReasoningEffort.High)
private val flashSettings = testResponsesSettings(runner = AgentRunnerSettings.Responses(flashConfig))
private val deepSeekTarget = ProviderExecutionTarget(
    "ds", ProviderTarget("https://gateway.invalid", "fixture", protocol = deepSeek),
    ResponsesCompactionMode.LocalSummary(pro), baseModels = deepSeek.builtInCatalog,
)
private val reasoning = ResponseItem.Reasoning(
    id = ResponseItemId("r"), encryptedContent = "opaque-placeholder",
    summary = listOf(ReasoningItemReasoningSummary.SummaryText("summary")),
    content = listOf(ReasoningItemContent.Text("first"), ReasoningItemContent.ReasoningText("second")),
)

val deepSeekResponsesProjectionTest by testSuite(compartment = { TestCompartment.Concurrent }) {
    test("normalization keeps source text but never replays a DeepSeek placeholder as OpenAI ciphertext") {
        val (stable, pending) = responseCommits(listOf(reasoning), deepSeek, emptyList())
        assertTrue(pending.isEmpty())
        assertEquals(StableReasoning(reasoning.copy(encryptedContent = null)), stable.single())
        assertTrue(ModelHistoryProjection().project(stable).isEmpty())
        val projected = projectDeepSeekHistory(stable, pro)
        assertEquals(projectDeepSeekHistory(listOf(StableReasoning(reasoning)), flash), projected)
        assertEquals(ResponseItem.Reasoning(content = listOf(
            ReasoningItemContent.ReasoningText("first"), ReasoningItemContent.ReasoningText("second"),
        )), projected.single())
        val (native, _) = responseCommits(
            listOf(reasoning, reasoning.copy(encryptedContent = " ")), OpenAiResponsesProtocol.CodexApi, emptyList(),
        )
        assertEquals(listOf(reasoning), ModelHistoryProjection().project(native))
        assertNull(assertIs<StableReasoning>(native.last()).item.encryptedContent)
    }

    test("settlement order, side notices, images and failed custom calls survive replay and summary") {
        val media = testCompletedTool(testFunctionCall("frame", "3"), "x".repeat(8192))
        val patch = StableInvalidToolCall("1", invocation = InvalidToolInvocation.Custom("apply_patch", input = "bad"), message = "invalid")
        val note = StableSubagentCreatedEvent(AgentId(4), "private-name", "private-prompt")
        val commits = listOf(StableReasoning(reasoning), note, media, note, patch, testAssistantMessage("next"), media)
        val replay = projectDeepSeekHistory(commits, pro)
        val pair = media.toResponseHistoryItems()
        val failed = patch.toResponseHistoryItems()
        assertEquals(listOf(pair.first(), failed.first(), pair.last(), failed.last()), replay.subList(1, 5))
        for (event in replay.subList(5, 7)) {
            val notice = assertIs<ResponseItem.Message>(event)
            assertEquals(MessageRole.User, notice.role)
            assertEquals(listOf(ContentItem.InputText("[Event] Subagent #4 created")), notice.content)
        }
        assertNull(assertIs<ResponseItem.Message>(replay[7]).phase)
        assertEquals(pair, replay.takeLast(2))
        assertEquals(replay.drop(1), projectDeepSeekHistory(commits, pro, summary = true))
        assertTrue(estimateHistoryItemsTokens(pair) < 500)
        assertTrue(estimateResponsesSuffixTokens(listOf(StableReasoning(reasoning)), deepSeek) > 0)
        assertFailsWith<ReplayProjectionFailure> { projectDeepSeekHistory(listOf(media, note, media), flash) }
    }

    test("active rounds cannot lose a known boundary; older rounds stay paired") {
        val media = testCompletedTool(testFunctionCall("image", "1"), "x")
        val turns = listOf(media, StableReasoning(reasoning.copy(content = null)), media)
        assertEquals(2, assertFailsWith<ReplayProjectionFailure> { projectDeepSeekHistory(turns, flash) }.position)
        assertEquals(5, projectDeepSeekHistory(turns + testUserMessage("new"), flash).size)
        assertEquals(5, projectDeepSeekHistory(listOf(media, StableSubagentCompletedEvent(AgentId(3)), media), flash).size)
        assertFailsWith<ReplayProjectionFailure> {
            projectDeepSeekHistory(listOf(media, StableAssistantMessage(emptyList()), media), flash)
        }
    }

    test("switch validation checks the target even without a budget and rejects native checkpoints and hosted tools") {
        val target = deepSeekTarget.copy(baseModels = null)
        val settings = flashSettings.withResponses { copy(providerConfig = flashConfig.copy(model = pro)) }
        val request = SwitchLlmRequest(settings.cwd, settings.runner.providerConfig)
        mockOpenAiClient {}.use { client ->
            val codec = testResponsesProvider(client, providerResolver = { target }, storeResponses = true).switchCodec
            suspend fun rejection(commit: AgentCommit) = when (
                val decision = codec.validateReplay(SwitchReplayInput(listOf(commit)), request, settings, "ds")
            ) {
                is SwitchReplayRejection -> decision.reason
                is SwitchReplaySelection -> null
            }
            assertEquals(SwitchReplayFailure.UnreadableNativeCheckpoint, rejection(StableContextCompaction(encryptedContent = "native")))
            assertEquals(SwitchReplayFailure.IncompatibleHistory, rejection(StableServerToolSearch(testSearchCall(), testSearchOutput())))
            val developer = StableDeveloperMessage(listOf(ContentItem.InputText("history")))
            assertEquals(SwitchReplayFailure.IncompatibleHistory, rejection(developer))
            assertEquals(developer.toResponseHistoryItems(), projectDeepSeekHistory(listOf(developer), flash))
            assertNull(rejection(StableSummaryCompaction("handoff")))
            assertFalse(codec.canReuseContinuation(settings, ContinuationCursor.Responses(
                "ds", pro, settings.cwd, previousResponseId = "old",
            ), request))
        }
    }

    test("a restarted request uses plaintext history and folds only transient developer instructions") {
        val storage = InMemoryKodexAgentStorage(flashSettings)
        val requests = mutableListOf<ResponsesApiRequest>()
        repeat(2) { attempt ->
            withTestExecution(storage, providerResolver = { deepSeekTarget }, storeResponses = true, mock = {
                createResponse { req ->
                    requests += req
                    flowOf(ResponsesStreamEvent.Completed(Response(id = "response-$attempt", output = listOf(
                        reasoning, ResponseItem.Message(role = MessageRole.Assistant, content = listOf(ContentItem.OutputText("reply"))),
                    ))))
                }
            }) {
                state.consumeSteer(listOf(testUserMessage("question $attempt")))
                request()
            }
        }
        val request = requests.last()
        assertFalse(request.store)
        assertNull(request.previousResponseId)
        assertTrue(request.instructions.isNotBlank())
        assertTrue(request.input.filterIsInstance<ResponseItem.Message>().none { it.role == MessageRole.Developer })
        assertNull(request.input.filterIsInstance<ResponseItem.Reasoning>().single().encryptedContent)
        assertTrue(storage.recordsOf(AgentCommitType.Reasoning).all { (it as StableReasoning).item.encryptedContent == null })
        assertTrue(storage.recordsOf(AgentCommitType.Continuation).isEmpty())
    }

    test("only a reduced, completed summary can recover an input overflow once") {
        for (scenario in listOf("recover", "same", "partial", "visible", "disabled", "repeat")) {
            val storage = InMemoryKodexAgentStorage(flashSettings)
            storage.appendTestCommits(testAssistantMessage("before ".repeat(200)), testUserMessage("continue"))
            val target = if (scenario == "disabled") deepSeekTarget.copy(compactionMode = ResponsesCompactionMode.Disabled)
                else deepSeekTarget
            val overflow = ResponsesStreamEvent.Failed(FailedResponse(
                ResponseError("original diagnostic", "context_length_exceeded", "invalid_request_error"),
            ))
            val requests = mutableListOf<ResponsesApiRequest>()
            withTestExecution(storage, providerResolver = { target }, mock = {
                createResponse { req ->
                    requests += req
                    when (requests.size) {
                        1 -> if (scenario == "visible") flowOf(ResponsesStreamEvent.OutputTextDelta("id", 0, 0, "sent"), overflow)
                            else flowOf(overflow)
                        2 -> {
                            assertEquals(pro, req.model)
                            assertEquals(ReasoningEffort.High, req.reasoning.effort)
                            assertTrue(req.tools.isEmpty())
                            when (scenario) {
                                "partial" -> flowOf(ResponsesStreamEvent.OutputTextDelta("id", 0, 0, "partial"))
                                "same" -> flowOf(summaryCompletion("long".repeat(1000)))
                                else -> flowOf(summaryCompletion("short"))
                            }
                        }
                        3 -> if (scenario == "repeat") flowOf(overflow) else flowOf(summaryCompletion("answer"))
                        else -> error("Unexpected retry")
                    }
                }
            }) {
                if (scenario == "recover") request() else {
                    val failure = assertFailsWith<IllegalStateException> { request() }
                    assertContains(failure.message.orEmpty(), "original diagnostic")
                }
            }
            val count = when (scenario) {
                "visible", "disabled" -> 1
                "recover", "repeat" -> 3
                else -> 2
            }
            assertEquals(count, requests.size)
            assertEquals(if (count == 3) 1 else 0, storage.recordsOf(AgentCommitType.SummaryCompaction).size)
        }
    }
}
