package io.github.stream29.kodex.agentstate.impl

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.AgentLlmProvider
import io.github.stream29.kodex.agentstate.contract.ProviderContinuation
import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstate.contract.ResponsesCompactionMode
import io.github.stream29.kodex.agentstate.contract.SwitchCodec
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRejection
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRequest
import io.github.stream29.kodex.agentstate.contract.SwitchLlmResult
import io.github.stream29.kodex.agentstate.contract.SwitchReplayFailure
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.InvalidToolInvocation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAcpPlanUpdate
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContextCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableInvalidToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReasoning
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSummaryCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.toResponseHistoryItems
import io.github.stream29.kodex.agentstorage.contract.ext.activeMessageWindowAt
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.PlanItemArg
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponsesApiRequest
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.openai.StepStatus
import io.github.stream29.kodex.openai.UpdatePlanArgs
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.job
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

private val sourceConfig = AgentProviderConfig.Responses(
    providerId = "source",
    model = OpenAiModelId("source-model"),
    reasoningEffort = ReasoningEffort.High,
)
private val sourceRunner = AgentRunnerSettings.Responses(
    sourceConfig,
    previousResponseId = "resp-original",
    turnState = "turn-original",
)
private val sourceSettings = testResponsesSettings(runner = sourceRunner).copy(
    windowNumber = 7,
    windowId = "original",
    previousWindowId = "previous",
)
private val user = StableUserMessage(listOf(ContentItem.InputText("Original request")))
private val assistant = StableAssistantMessage(listOf(ContentItem.OutputText("Original answer")))
private val reasoning = StableReasoning(ResponseItem.Reasoning(encryptedContent = "reasoning-ciphertext"))
private val tool = StableInvalidToolCall(
    callId = "tool-1",
    invocation = InvalidToolInvocation.Function(name = "lookup", arguments = "{}"),
    message = "Readable tool result",
)
private val native = StableContextCompaction(encryptedContent = "checkpoint-ciphertext", retainedItems = listOf(user))
private val summary = StableSummaryCompaction("legacy readable summary", retainedItems = listOf(user))

val switchLlmTest by testSuite {
    val scope = { testSuiteCoroutineScope }
    test("reasoning and tier changes on the same model retain the cursor and original history") {
        scope().withSwitchFixture(before = listOf(user, reasoning, tool, assistant)) {
            val config = sourceConfig.copy(reasoningEffort = ReasoningEffort.XHigh, serviceTier = ServiceTier.Fast)
            assertTrue(apply(config).continuationReused)
            assertEquals(sourceRunner.copy(providerConfig = config), settings().runner)
            assertOriginalWindow()
            assertEquals(RequestFinish.Finish, state.requestResponseApi())
            val request = requests.single()
            assertEquals("resp-original", request.previousResponseId)
            assertEquals(ReasoningEffort.XHigh, request.reasoning.effort)
            assertEquals(ServiceTier.Fast, request.serviceTier)
            assertHistory(request, listOf(user, reasoning, tool, assistant))
        }
    }

    for (hasCursor in listOf(false, true)) {
        for ((label, target) in listOf(
            "model" to sourceConfig.copy(model = OpenAiModelId("different-model")),
            "provider" to sourceConfig.copy(providerId = "alias"),
        )) {
            for ((checkpointLabel, checkpoint) in listOf("no" to null, "native" to native, "legacy summary" to summary)) {
                test("$label switch with cursor=$hasCursor and $checkpointLabel checkpoint replays the original window") {
                    val initial = if (hasCursor) sourceSettings else sourceSettings.copy(
                        runner = sourceRunner.copy(previousResponseId = null, turnState = null),
                    )
                    val window = listOf(checkpoint ?: user, reasoning, tool, assistant)
                    scope().withSwitchFixture(initial = initial, before = window) {
                        assertFalse(apply(target).continuationReused)
                        assertEquals(AgentRunnerSettings.Responses(target), settings().runner)
                        assertOriginalWindow()
                        assertEquals(RequestFinish.Finish, state.requestResponseApi())
                        val request = requests.single()
                        assertEquals(target.model, request.model)
                        assertNull(request.previousResponseId)
                        assertHistory(request, window)
                    }
                }
            }
        }
    }

    test("rejects an opaque checkpoint for a different upstream without changing the frontier") {
        scope().withSwitchFixture(before = listOf(native, reasoning, assistant)) {
            assertRejected(sourceConfig.copy(providerId = "other-upstream"), SwitchReplayFailure.UnreadableNativeCheckpoint)
        }
    }

    test("rejects an over-budget projected window without changing the frontier") {
        val oversized = StableUserMessage(listOf(ContentItem.InputText("large history ".repeat(9_000))))
        scope().withSwitchFixture(before = listOf(oversized), targetBudget = 10_000L) {
            assertRejected(sourceConfig.copy(model = OpenAiModelId("small")), SwitchReplayFailure.ContextBudgetExceeded)
        }
    }

    test("checks required prefix and instructions even when the durable text alone fits") {
        scope().withSwitchFixture(
            initial = sourceSettings.copy(instructions = "instructions ".repeat(10_000)),
            before = listOf(user, assistant),
            targetBudget = 10_000L,
        ) {
            assertRejected(sourceConfig.copy(model = OpenAiModelId("small")), SwitchReplayFailure.ContextBudgetExceeded)
        }
    }

    test("entering ACP does not consult migration paths and only the same ACP binding retains its cursor") {
        scope().withSwitchFixture(before = listOf(native, assistant)) {
            val acp = AgentProviderConfig.Acp("offline-acp")
            val unusedCodec = object : SwitchCodec {
                override suspend fun canReuseContinuation(
                    source: KodexAgentSettings,
                    continuation: ProviderContinuation,
                    target: SwitchLlmRequest,
                ): Boolean = error("ACP binding is decided by state without consulting a provider")
            }
            val request = SwitchLlmRequest(sourceSettings.cwd, acp)
            assertFalse(assertIs<SwitchLlmResult.Applied>(state.switchLlm(request, unusedCodec)).continuationReused)
            val acpSettings = settings().copy(runner = AgentRunnerSettings.Acp(acp, externalSessionId = "existing"))
            state.modify { storage.commit(listOf(acpSettings)) }
            val sameBinding = request.copy(providerConfig = acp.copy(configOverrides = mapOf("model" to "new")))
            assertTrue(assertIs<SwitchLlmResult.Applied>(state.switchLlm(sameBinding, unusedCodec)).continuationReused)
            assertFalse(assertIs<SwitchLlmResult.Applied>(
                state.switchLlm(sameBinding.copy(cwd = request.cwd.copy(path = "/different")), unusedCodec),
            ).continuationReused)
            assertNull(assertIs<AgentRunnerSettings.Acp>(settings().runner).externalSessionId)
            assertOriginalWindow()
        }
    }

    test("offline ACP replays readable text, plans and tools alongside older built-in items") {
        val acp = AgentProviderConfig.Acp("offline-acp")
        val plan = StableAcpPlanUpdate(UpdatePlanArgs(plan = listOf(PlanItemArg("Keep the plan", StepStatus.InProgress))))
        val acpTool = StableAcpToolCall("private-id", "External lookup", summary = "Readable result", rawOutput = JsonPrimitive("private-raw"))
        val acpThought = StableReasoning(ResponseItem.Reasoning(encryptedContent = null))
        val readable = listOf(plan, acpTool, tool, assistant)
        scope().withSwitchFixture(before = listOf(native, reasoning, assistant)) {
            val unusedCodec = object : SwitchCodec {
                override suspend fun canReuseContinuation(
                    source: KodexAgentSettings, continuation: ProviderContinuation, target: SwitchLlmRequest,
                ): Boolean = error("No ACP adapter is available")
            }
            assertIs<SwitchLlmResult.Applied>(state.switchLlm(SwitchLlmRequest(sourceSettings.cwd, acp), unusedCodec))
            state.modify {
                storage.commit(listOf(settings().copy(runner = AgentRunnerSettings.Acp(acp, externalSessionId = "offline"))))
                (listOf(acpThought) + readable).forEach { storage.commit(listOf(it)) }
            }
            val mixedWindow = storage.activeMessageWindowAt(storage.latestIndex())
            val target = sourceConfig.copy(providerId = "alias")
            assertFalse(apply(target).continuationReused)
            assertEquals(mixedWindow, storage.activeMessageWindowAt(storage.latestIndex()))
            assertEquals(sourceSettings.windowNumber, settings().windowNumber)
            assertEquals(RequestFinish.Finish, state.requestResponseApi())
            val request = requests.single()
            assertHistory(request, listOf(native, reasoning, assistant) + readable)
            assertFalse(request.input.toString().contains("private-"))
        }
    }
}

private class SwitchFixture(
    val state: io.github.stream29.kodex.agentstate.contract.KodexAgentState,
    val storage: InMemoryKodexAgentStorage,
    val requests: List<ResponsesApiRequest>,
    private val initial: KodexAgentSettings,
    private val originalWindow: List<AgentCommit>,
    private val initialIndex: Int,
) {
    private val codec get() = (state as AgentLlmProvider).switchCodec

    suspend fun settings(): KodexAgentSettings = storage.getSettingsAt(storage.latestIndex())

    suspend fun apply(target: AgentProviderConfig.Responses): SwitchLlmResult.Applied {
        val result = assertIs<SwitchLlmResult.Applied>(state.switchLlm(SwitchLlmRequest(initial.cwd, target), codec))
        assertFalse(result.compacted)
        assertTrue(requests.isEmpty(), "A switch must not send a summary or sample")
        return result
    }

    suspend fun assertOriginalWindow() {
        val current = settings()
        assertEquals(initial.windowNumber, current.windowNumber)
        assertEquals(initial.windowId, current.windowId)
        assertEquals(initial.previousWindowId, current.previousWindowId)
        assertEquals(originalWindow, storage.activeMessageWindowAt(storage.latestIndex()))
        assertTrue(storage.getCommitsIn((initialIndex + 1)..storage.latestIndex(), AgentCommitType.CompactionCheckpointTypes).isEmpty())
    }

    suspend fun assertRejected(target: AgentProviderConfig.Responses, failure: SwitchReplayFailure) {
        val before = storage.currentFrontier()
        val rejection = assertIs<SwitchLlmResult.Rejected>(state.switchLlm(SwitchLlmRequest(initial.cwd, target), codec))
        assertEquals(SwitchLlmRejection.MigrationFailed, rejection.reason)
        assertEquals(failure, rejection.replayFailure)
        assertTrue(rejection.detail?.isNotBlank() == true)
        assertEquals(before, storage.currentFrontier())
        assertEquals(initial, settings())
        assertOriginalWindow()
        assertTrue(requests.isEmpty())
    }
}

private suspend fun CoroutineScope.withSwitchFixture(
    initial: KodexAgentSettings = sourceSettings,
    before: List<AgentCommit>,
    targetBudget: Long = 128_000L,
    block: suspend SwitchFixture.() -> Unit,
) {
    val storage = InMemoryKodexAgentStorage(initial)
    val seeded = storage.getSettingsAt(0).copy(
        windowNumber = initial.windowNumber,
        windowId = initial.windowId,
        previousWindowId = initial.previousWindowId,
    )
    storage.commit(listOf(seeded))
    before.forEach { storage.commit(listOf(it)) }
    val originalIndex = storage.latestIndex()
    val requests = mutableListOf<ResponsesApiRequest>()
    val client = mockOpenAiClient {
        createResponse { request ->
            requests += request
            flowOf(ResponsesStreamEvent.Completed(Response(id = "next", endTurn = true)))
        }
    }
    val turns = InMemoryTurnStore()
    try {
        val state = KodexAgentState(
            client = client,
            storage = storage,
            contextSettings = TestAgentContextSettings,
            turnStore = turns,
            providerResolver = { id ->
                check(id != "offline-acp") { "Do not contact the source ACP" }
                ProviderExecutionTarget(
                    id,
                    ProviderTarget("https://${if (id == "other-upstream") "different" else "same"}.invalid/v1", "test"),
                    ResponsesCompactionMode.Disabled,
                )
            },
            modelResolver = { _, model -> ModelInfo(model, "test", contextWindow = targetBudget) },
        )
        try {
            SwitchFixture(state, storage, requests, seeded, storage.activeMessageWindowAt(originalIndex), originalIndex).block()
        } finally {
            state.coroutineContext.job.cancelAndJoin()
        }
    } finally {
        turns.close()
    }
}

private fun assertHistory(request: ResponsesApiRequest, history: List<AgentCommit>) {
    val expected = history.flatMap { it.toResponseHistoryItems() }
    assertEquals(expected, request.input.takeLast(expected.size))
}
