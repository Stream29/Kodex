package io.github.stream29.kodex.provider.llm.deepseek

import io.github.stream29.kodex.provider.llm.*
import io.github.stream29.kodex.provider.llm.responses.*

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Continuation

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.*
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingReadMedia
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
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

private fun assertMediaPair(call: ResponseItem, output: ResponseItem, id: String, path: String) {
    val request = assertIs<ResponseItem.FunctionCall>(call)
    assertNull(request.id)
    assertEquals(id, request.callId)
    assertEquals("read_media", request.name)
    assertEquals(JsonPrimitive(path), OpenAiJsonCodec.parseToJsonElement(request.arguments).jsonObject["path"])
    val result = assertIs<ResponseItem.FunctionCallOutput>(output)
    assertEquals(id, result.callId)
    val body = assertIs<FunctionCallOutputBody.ContentItems>(result.output.body)
    assertIs<FunctionCallOutputContentItem.InputImage>(body.items.single())
}

val deepSeekResponsesProjectionTest by testSuite(compartment = { TestCompartment.Concurrent }) {
    test("normalization keeps source text but never replays a DeepSeek placeholder as OpenAI ciphertext") {
        val (stable, pending) = responseCommits(listOf(reasoning), deepSeek, emptyList(), endsTurn = false)
        assertTrue(pending.isEmpty())
        assertEquals(StableReasoning(reasoning.copy(encryptedContent = null)), stable.single())
        assertEquals(
            listOf(StableReasoning(reasoning.copy(encryptedContent = null)), Completed.Success),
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

    test("settlement order, side notices, images and failed custom calls survive replay") {
        val media = testCompletedTool(testFunctionCall("frame", "3"), "x".repeat(8192))
        val patch = StableInvalidToolCall("1", invocation = InvalidToolInvocation.Custom("apply_patch", input = "bad"), message = "invalid")
        val note = IndexEvent.NoSteer.SubagentCreated(AgentId(4), "private-name", "private-prompt")
        val commits = listOf(StableReasoning(reasoning), note, media, note, patch, testAssistantMessage("next"), media)
        val replay = projectDeepSeekHistory(commits, pro)
        assertEquals(10, replay.size)
        assertMediaPair(replay[1], replay[3], "3", "frame.png")
        val failed = assertIs<ResponseItem.CustomToolCall>(replay[2])
        assertEquals("1", failed.callId)
        assertEquals("apply_patch", failed.name)
        assertEquals("bad", failed.input)
        val result = assertIs<ResponseItem.CustomToolCallOutput>(replay[4])
        assertEquals("1", result.callId)
        assertEquals(false, result.output.success)
        for (event in replay.subList(5, 7)) {
            val notice = assertIs<ResponseItem.Message>(event)
            assertEquals(MessageRole.User, notice.role)
            val text = assertIs<ContentItem.InputText>(notice.content.single()).text
            assertTrue("4" in text)
            assertFalse("private-name" in text || "private-prompt" in text)
        }
        assertNull(assertIs<ResponseItem.Message>(replay[7]).phase)
        val pair = replay.takeLast(2)
        assertEquals(listOf(replay[1], replay[3]), pair)
        assertTrue(estimateHistoryItemsTokens(pair) < 500)
        assertTrue(estimateResponsesSuffixTokens(listOf(StableReasoning(reasoning)), deepSeek) > 0)
        assertFailsWith<ReplayProjectionFailure> { projectDeepSeekHistory(listOf(media, note, media), flash) }
    }

    test("active rounds cannot lose a known boundary; older rounds stay paired") {
        val media = testCompletedTool(testFunctionCall("image", "1"), "x")
        val window = ResponsesWindow(flashSettings, deepSeek, "", emptyList(), null, 0L)
        val pending = listOf(PendingReadMedia(media.callId, media.itemId, media.arguments))
        val first = ReplaySlot(media, generation = 1L, expected = pending)
        val second = first.copy(generation = 2L)
        val plain = StableReasoning(reasoning.copy(encryptedContent = null))
        fun checkBoundary(separator: AgentCommit) {
            val active = listOf(
                ReplaySlot(plain, generation = 1L), first,
                ReplaySlot(separator, generation = 2L), second,
            )
            assertEquals(3, assertFailsWith<ReplayProjectionFailure> { window.project(active) }.position)
        }
        val emptyReasoning = plain.copy(item = plain.item.copy(content = null))
        checkBoundary(emptyReasoning)
        checkBoundary(AssistantMessage.Final(emptyList()))

        val user = testUserMessage("new")
        val older = listOf(first, ReplaySlot(emptyReasoning, generation = 2L), second, ReplaySlot(user, inbound = true))
        val input = window.project(older).input
        assertEquals(5, input.size)
        assertMediaPair(input[0], input[1], "1", "image.png")
        assertMediaPair(input[2], input[3], "1", "image.png")
        assertEquals(ResponseItem.Message(role = MessageRole.User, content = listOf(ContentItem.InputText("new"))), input.last())
        val event = StableSubagentCompletedEvent(AgentId(3))
        val split = projectDeepSeekHistory(listOf(media, event, media), flash)
        assertEquals(5, split.size)
        assertMediaPair(split[0], split[1], "1", "image.png")
        val notice = assertIs<ResponseItem.Message>(split[2])
        assertEquals(MessageRole.User, notice.role)
        assertTrue("3" in assertIs<ContentItem.InputText>(notice.content.single()).text)
        assertMediaPair(split[3], split[4], "1", "image.png")
    }

    test("switch validation checks the target even without a budget and rejects native checkpoints and hosted tools") {
        val settings = flashSettings.withResponses { copy(providerConfig = flashConfig.copy(model = pro)) }
        val codec = ResponsesSwitchCodec({ _, _ -> null }, emptyList(), deepSeekTarget.protocol)
        assertFalse(codec.canReplay(listOf(CompactionPoint.Native(encryptedContent = "native")), settings))
        assertFalse(codec.canReplay(listOf(StableServerToolSearch(testSearchCall(), testSearchOutput())), settings))
        val developer = IndexEvent.NoSteer.LegacyDeveloperMessage(listOf(ContentItem.InputText("history")))
        assertFalse(codec.canReplay(listOf(developer), settings))
        val projected = assertIs<ResponseItem.Message>(projectDeepSeekHistory(listOf(developer), flash).single())
        assertEquals(MessageRole.Developer, projected.role)
        assertEquals(developer.content, projected.content)
        assertTrue(codec.canReplay(listOf(CompactionPoint.Summary("handoff")), settings))
        assertFalse(codec.canReuseContinuation(settings, Continuation.Responses(
            "ds", pro, settings.cwd, previousResponseId = "old",
        ), settings))
    }
}
