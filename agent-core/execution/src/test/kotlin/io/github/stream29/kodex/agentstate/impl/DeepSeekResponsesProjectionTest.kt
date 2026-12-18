package io.github.stream29.kodex.agentstate.impl

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.*
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.agentstate.test.OfflineModelClient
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
        val (stable, pending) = responseCommits(listOf(reasoning), deepSeek, emptyList(), endsTurn = false)
        assertTrue(pending.isEmpty())
        assertEquals(StableReasoning(reasoning.copy(encryptedContent = null)), stable.single())
        assertEquals(
            listOf(StableReasoning(reasoning.copy(encryptedContent = null)), StableAgentCompleted(AgentCompletionOutcome.Success)),
            responseCommits(listOf(reasoning), deepSeek, emptyList()).first,
        )
        assertTrue(ModelHistoryProjection().project(stable).isEmpty())
        val projected = projectDeepSeekHistory(stable, pro)
        assertEquals(projectDeepSeekHistory(listOf(StableReasoning(reasoning)), flash), projected)
        assertEquals(ResponseItem.Reasoning(content = listOf(
            ReasoningItemContent.ReasoningText("first"), ReasoningItemContent.ReasoningText("second"),
        )), projected.single())
        val (native, _) = responseCommits(
            listOf(reasoning, reasoning.copy(encryptedContent = " ")), OpenAiResponsesProtocol.CodexApi, emptyList(), endsTurn = false,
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
        run {
            val codec = testResponsesProvider(OfflineModelClient, providerResolver = { target }, storeResponses = true).switchCodec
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
}
