package io.github.stream29.kodex.agentstate.impl

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.AgentLlmProvider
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
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContinuationCursor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.InvalidToolInvocation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAcpPlanUpdate
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContextCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuationInvalid
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableInvalidToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReasoning
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSummaryCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.toResponseHistoryItems
import io.github.stream29.kodex.agentstorage.contract.ext.activeMessageWindowAt
import io.github.stream29.kodex.agentstorage.contract.ext.latestActiveContinuation
import io.github.stream29.kodex.agentstorage.contract.getAskUsersAt
import io.github.stream29.kodex.agentstorage.contract.getCommitAtOrBefore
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
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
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
private val sourceRunner = AgentRunnerSettings.Responses(sourceConfig)
private val sourceSettings = testResponsesSettings(runner = sourceRunner).copy(
    windowNumber = 7,
    windowId = "original",
    previousWindowId = "previous",
)
private val responsesCursor = ContinuationCursor.Responses(
    sourceConfig.providerId, sourceConfig.model, sourceSettings.cwd,
    turnState = "turn-original",
    previousResponseId = "resp-original",
)
private val acp = AgentProviderConfig.Acp("offline-acp")
private val acpSettings = sourceSettings.copy(runner = AgentRunnerSettings.Acp(acp))
private val acpCursor = ContinuationCursor.Acp(acp.clientConfigId, sourceSettings.cwd, "existing")
private val acpCodec = object : SwitchCodec {
    override suspend fun canReuseContinuation(
        source: KodexAgentSettings,
        continuation: ContinuationCursor,
        target: SwitchLlmRequest,
    ): Boolean = continuation is ContinuationCursor.Acp &&
        continuation.clientConfigId == (target.providerConfig as? AgentProviderConfig.Acp)?.clientConfigId &&
        continuation.cwd == target.cwd

    override suspend fun validateReplay(
        window: List<AgentCommit>,
        target: SwitchLlmRequest,
        targetSettings: KodexAgentSettings,
        nativeCheckpointProviderId: String?,
    ) = error("ACP switch must not preflight replay")
}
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
        scope().withSwitchFixture(before = listOf(user, reasoning, tool, assistant), cursor = responsesCursor) {
            val config = sourceConfig.copy(reasoningEffort = ReasoningEffort.XHigh, serviceTier = ServiceTier.Fast)
            val switched = apply(config)
            assertTrue(switched.continuationReused)
            assertSwitchBatch(switched, invalidated = false)
            assertEquals(responsesCursor, activeCursor())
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
                    val window = listOf(checkpoint ?: user, reasoning, tool, assistant)
                    scope().withSwitchFixture(before = window, cursor = responsesCursor.takeIf { hasCursor }) {
                        val switched = apply(target)
                        assertFalse(switched.continuationReused)
                        assertSwitchBatch(switched, invalidated = hasCursor)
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

    for (hasCursor in listOf(false, true)) {
        test("Responses to ACP atomically switches with cursor=$hasCursor") {
            scope().withSwitchFixture(before = listOf(native, assistant), cursor = responsesCursor.takeIf { hasCursor }) {
                assertSwitchBatch(apply(acp), invalidated = hasCursor)
                assertNull(activeCursor())
                assertEquals(acpSettings.runner, settings().runner)
                assertOriginalWindow()
            }
        }
        test("ACP to Responses atomically switches with cursor=$hasCursor") {
            scope().withSwitchFixture(initial = acpSettings, before = listOf(user, assistant), cursor = acpCursor.takeIf { hasCursor }) {
                assertSwitchBatch(apply(sourceConfig), invalidated = hasCursor)
                assertNull(activeCursor())
                assertEquals(sourceRunner, settings().runner)
                assertOriginalWindow()
            }
        }
        test("different ACP client atomically switches with cursor=$hasCursor") {
            scope().withSwitchFixture(initial = acpSettings, before = listOf(user, assistant), cursor = acpCursor.takeIf { hasCursor }) {
                val target = AgentProviderConfig.Acp("other-acp")
                assertSwitchBatch(apply(target), invalidated = hasCursor)
                assertNull(activeCursor())
                assertEquals(AgentRunnerSettings.Acp(target), settings().runner)
                assertOriginalWindow()
            }
        }
        test("different cwd atomically switches with cursor=$hasCursor") {
            scope().withSwitchFixture(before = listOf(user, assistant), cursor = responsesCursor.takeIf { hasCursor }) {
                val cwd = sourceSettings.cwd.copy(path = "/different")
                assertSwitchBatch(apply(sourceConfig, cwd), invalidated = hasCursor)
                assertNull(activeCursor())
                assertEquals(cwd, settings().cwd)
                assertOriginalWindow()
            }
        }
    }

    for (revert in listOf(false, true)) {
        test("an old cursor cannot be reused after ${if (revert) "revert" else "explicit invalidation"}") {
            scope().withSwitchFixture(before = listOf(user, assistant), cursor = responsesCursor) {
                val before = storage.currentFrontier()
                state.modify {
                    if (revert) {
                        it.commit(listOf(StableContinuationInvalid("to be reverted")))
                        it.revert(before.latestIndex + 1)
                    } else {
                        it.commit(listOf(StableContinuationInvalid("test")))
                    }
                }
                if (revert) assertTrue(storage.currentFrontier().epoch > before.epoch)
                val index = storage.latestIndex()
                val switched = apply(sourceConfig)
                assertFalse(switched.continuationReused)
                assertNull(activeCursor())
                assertEquals(index, switched.commitIndex)
            }
        }
    }

    test("same settings still commit if their active cursor is incompatible") {
        val incompatible = responsesCursor.copy(model = OpenAiModelId("different-model"))
        scope().withSwitchFixture(before = listOf(user, assistant), cursor = incompatible) {
            val index = storage.latestIndex()
            val original = settings()
            val switched = apply(sourceConfig)
            assertFalse(switched.continuationReused)
            assertEquals(index + 1, switched.commitIndex)
            assertSwitchBatch(switched, invalidated = true)
            assertEquals(original, settings())
        }
    }

    test("unchanged settings with a reusable cursor do not create a new index") {
        scope().withSwitchFixture(before = listOf(user, assistant), cursor = responsesCursor) {
            val before = storage.currentFrontier()
            val switched = apply(sourceConfig)
            assertTrue(switched.continuationReused)
            assertEquals(before.latestIndex, switched.commitIndex)
            assertEquals(before, storage.currentFrontier())
        }
    }

    test("switch succeeds while retaining an unanswered ask snapshot") {
        scope().withSwitchFixture(before = listOf(user, assistant), cursor = responsesCursor) {
            val ask = state.createAskUser(
                RequestUserInputArgs(listOf(RequestUserInputQuestion(id = "confirm", header = "Confirm", question = "Proceed?"))),
            )
            val snapshot = storage.getCommitAtOrBefore(storage.latestIndex(), AgentCommitType.AskUserTypes)
            assertIs<AskUserSnapshot>(snapshot?.commit)
            val switched = apply(acp)
            assertSwitchBatch(switched, invalidated = true)
            assertEquals(snapshot, storage.getCommitAtOrBefore(switched.commitIndex, AgentCommitType.AskUserTypes))
            assertEquals(listOf(ask), storage.getAskUsersAt(switched.commitIndex))
            assertNull(ask.answer)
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

    test("only the same ACP binding retains its cursor without replay preflight") {
        scope().withSwitchFixture(initial = acpSettings, before = listOf(user, assistant), cursor = acpCursor) {
            val target = acp.copy(configOverrides = mapOf("model" to "new"))
            val sameBinding = apply(target)
            assertTrue(sameBinding.continuationReused)
            assertSwitchBatch(sameBinding, invalidated = false)
            val differentCwd = apply(target, sourceSettings.cwd.copy(path = "/different"))
            assertFalse(differentCwd.continuationReused)
            assertSwitchBatch(differentCwd, invalidated = true)
            assertNull(activeCursor())
            assertOriginalWindow()
        }
    }

    test("offline ACP replays readable text, plans and tools alongside older built-in items") {
        val plan = StableAcpPlanUpdate(UpdatePlanArgs(plan = listOf(PlanItemArg("Keep the plan", StepStatus.InProgress))))
        val acpTool = StableAcpToolCall("private-id", "External lookup", summary = "Readable result", rawOutput = JsonPrimitive("private-raw"))
        val acpThought = StableReasoning(ResponseItem.Reasoning(encryptedContent = null))
        val readable = listOf(plan, acpTool, tool, assistant)
        scope().withSwitchFixture(before = listOf(native, reasoning, assistant)) {
            apply(acp)
            state.modify {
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
    private var beforeSwitchIndex = initialIndex

    suspend fun settings(): KodexAgentSettings = storage.getSettingsAt(storage.latestIndex())

    suspend fun apply(target: AgentProviderConfig, cwd: AgentCwd = initial.cwd): SwitchLlmResult.Applied {
        beforeSwitchIndex = storage.latestIndex()
        val result = assertIs<SwitchLlmResult.Applied>(
            state.switchLlm(SwitchLlmRequest(cwd, target), if (target is AgentProviderConfig.Acp) acpCodec else codec),
        )
        assertFalse(result.compacted)
        assertTrue(requests.isEmpty(), "A switch must not send a summary or sample")
        return result
    }

    suspend fun activeCursor(): ContinuationCursor? {
        val frontier = storage.currentFrontier()
        return storage.latestActiveContinuation(frontier.epoch, frontier.latestIndex)?.cursor
    }

    suspend fun assertSwitchBatch(result: SwitchLlmResult.Applied, invalidated: Boolean) {
        val expected = if (invalidated) setOf(settings(), StableContinuationInvalid("switch_llm")) else setOf(settings())
        assertEquals(beforeSwitchIndex + 1, result.commitIndex)
        val commits = storage.getCommitsIn(
            (beforeSwitchIndex + 1)..storage.latestIndex(),
            AgentCommitType.SettingsTypes + AgentCommitType.ContinuationTypes,
        )
        assertEquals(result.commitIndex, storage.latestIndex())
        assertEquals(expected.size, commits.size)
        assertEquals(expected, commits.map { it.commit }.toSet())
        assertTrue(commits.all { it.index == result.commitIndex })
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
    cursor: ContinuationCursor? = null,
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
    if (cursor != null) storage.commit(listOf(StableContinuation(cursor, storage.cacheNonce())))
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
