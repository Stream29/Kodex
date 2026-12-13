package io.github.stream29.kodex.agentstate.impl

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.KodexAgentState
import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import io.github.stream29.kodex.agentstate.contract.ProviderHost
import io.github.stream29.kodex.agentstate.contract.ProviderStreamSink
import io.github.stream29.kodex.agentstate.contract.ProviderTurn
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
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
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
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableError
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableInvalidToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableMessageCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReasoning
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableRetry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSummaryCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.toResponseHistoryItems
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.ext.activeMessageWindowAt
import io.github.stream29.kodex.agentstorage.contract.ext.latestActiveContinuation
import io.github.stream29.kodex.agentstorage.contract.getAskUsersAt
import io.github.stream29.kodex.agentstorage.contract.getCommitAtOrBefore
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.FailedResponse
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.PlanItemArg
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.compactionThreshold
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.ResponseError
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponsesApiRequest
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.openai.StepStatus
import io.github.stream29.kodex.openai.UpdatePlanArgs
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock

private val sourceConfig = AgentProviderConfig.Responses(
    providerId = "source",
    model = OpenAiModelId("source-model"),
    reasoningEffort = ReasoningEffort.High,
)
private val sourceRunner = AgentRunnerSettings.Responses(sourceConfig)
private val sourceSettings = testResponsesSettings(runner = sourceRunner).copy(
    threadId = "fixture-thread",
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
    test("reasoning and tier changes on the same model retain the cursor and original history") {
        withSwitchFixture(before = listOf(user, reasoning, tool, assistant), cursor = responsesCursor, storeResponses = true) {
            val config = sourceConfig.copy(reasoningEffort = ReasoningEffort.XHigh, serviceTier = ServiceTier.Fast)
            val switched = apply(config)
            assertTrue(switched.continuationReused)
            assertSwitchBatch(switched, invalidated = false)
            assertEquals(responsesCursor, activeCursor())
            assertEquals(sourceRunner.copy(providerConfig = config), settings().runner)
            assertOriginalWindow()
            val followup = StableUserMessage(listOf(ContentItem.InputText("only send the new input")))
            assertEquals(RequestFinish.Finish, sample(followup))
            val request = requests.single()
            assertEquals("resp-original", request.previousResponseId)
            assertEquals(ReasoningEffort.XHigh, request.reasoning.effort)
            assertEquals(ServiceTier.Fast, request.serviceTier)
            assertEquals(followup.toResponseHistoryItems(), request.input)
            assertCacheIdentity(request)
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
                    withSwitchFixture(before = window, cursor = responsesCursor.takeIf { hasCursor }) {
                        append(StableMessageCommit("not included in switch preflight or replay"))
                        val switched = apply(target)
                        assertFalse(switched.continuationReused)
                        assertSwitchBatch(switched, invalidated = hasCursor)
                        assertEquals(AgentRunnerSettings.Responses(target), settings().runner)
                        assertOriginalWindow()
                        assertEquals(RequestFinish.Finish, sample())
                        val request = requests.single()
                        assertEquals(target.model, request.model)
                        assertNull(request.previousResponseId)
                        assertHistory(request, window)
                        assertCacheIdentity(request)
                    }
                }
            }
        }
    }

    for (hasCursor in listOf(false, true)) {
        test("Responses to ACP atomically switches with cursor=$hasCursor") {
            withSwitchFixture(before = listOf(native, assistant), cursor = responsesCursor.takeIf { hasCursor }) {
                assertSwitchBatch(apply(acp), invalidated = hasCursor)
                assertNull(activeCursor())
                assertEquals(acpSettings.runner, settings().runner)
                assertOriginalWindow()
            }
        }
        test("ACP to Responses atomically switches with cursor=$hasCursor") {
            withSwitchFixture(initial = acpSettings, before = listOf(user, assistant), cursor = acpCursor.takeIf { hasCursor }) {
                assertSwitchBatch(apply(sourceConfig), invalidated = hasCursor)
                assertNull(activeCursor())
                assertEquals(sourceRunner, settings().runner)
                assertOriginalWindow()
            }
        }
        test("different ACP client atomically switches with cursor=$hasCursor") {
            withSwitchFixture(initial = acpSettings, before = listOf(user, assistant), cursor = acpCursor.takeIf { hasCursor }) {
                val target = AgentProviderConfig.Acp("other-acp")
                assertSwitchBatch(apply(target), invalidated = hasCursor)
                assertNull(activeCursor())
                assertEquals(AgentRunnerSettings.Acp(target), settings().runner)
                assertOriginalWindow()
            }
        }
        test("different cwd atomically switches with cursor=$hasCursor") {
            withSwitchFixture(before = listOf(user, assistant), cursor = responsesCursor.takeIf { hasCursor }) {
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
            withSwitchFixture(before = listOf(user, assistant), cursor = responsesCursor) {
                val before = storage.currentMainTrackFrontier()
                append(StableContinuationInvalid("test"))
                if (revert) {
                    storage.revertTo(before.revertClock, before.turnClock, before.mainTrackIndex)
                    assertTrue(storage.currentHead().revertClock.value > before.revertClock.value)
                    host.acquire()
                }
                val index = storage.latestIndex()
                val switched = apply(sourceConfig)
                assertFalse(switched.continuationReused)
                assertNull(activeCursor())
                assertEquals(index, switched.commitIndex)
                assertEquals(RequestFinish.Finish, sample())
                assertNull(requests.single().previousResponseId)
                assertHistory(requests.single(), listOf(user, assistant))
            }
        }
    }

    test("same settings still commit if their active cursor is incompatible") {
        val incompatible = responsesCursor.copy(model = OpenAiModelId("different-model"))
        withSwitchFixture(before = listOf(user, assistant), cursor = incompatible) {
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
        withSwitchFixture(before = listOf(user, assistant), cursor = responsesCursor) {
            val before = storage.currentMainTrackFrontier()
            val switched = apply(sourceConfig)
            assertTrue(switched.continuationReused)
            assertEquals(before.mainTrackIndex, switched.commitIndex)
            assertEquals(before, storage.currentMainTrackFrontier())
        }
    }

    test("switch succeeds while retaining a pending ask snapshot") {
        withSwitchFixture(before = listOf(user, assistant), cursor = responsesCursor) {
            val ask = state.createAskUser(
                RequestUserInputArgs(listOf(RequestUserInputQuestion(id = "confirm", header = "Confirm", question = "Proceed?"))),
            )
            val snapshot = storage.getCommitAtOrBefore(storage.latestIndex(), AgentCommitType.AskUserTypes)
            assertIs<AskUserSnapshot>(snapshot?.commit)
            val switched = apply(acp)
            assertSwitchBatch(switched, invalidated = true)
            assertEquals(snapshot, storage.getCommitAtOrBefore(switched.commitIndex, AgentCommitType.AskUserTypes))
            assertEquals(listOf(ask), storage.getAskUsersAt(switched.commitIndex))
            assertTrue(ask.isPending)
        }
    }

    test("rejects an opaque checkpoint for a different upstream without changing the frontier") {
        withSwitchFixture(before = listOf(native, reasoning, assistant)) {
            assertRejected(sourceConfig.copy(providerId = "other-upstream"), SwitchReplayFailure.UnreadableNativeCheckpoint)
        }
    }

    test("rejects a blank native checkpoint even on the same upstream") {
        withSwitchFixture(before = listOf(native.copy(encryptedContent = " "), assistant)) {
            assertRejected(sourceConfig.copy(model = OpenAiModelId("other")), SwitchReplayFailure.UnreadableNativeCheckpoint)
        }
    }

    test("rejects an over-budget projected window without changing the frontier") {
        val oversized = StableUserMessage(listOf(ContentItem.InputText("large history ".repeat(9_000))))
        withSwitchFixture(before = listOf(oversized), targetBudget = 10_000L) {
            assertRejected(sourceConfig.copy(model = OpenAiModelId("small")), SwitchReplayFailure.ContextBudgetExceeded)
        }
    }

    test("checks required prefix and instructions together even when the durable text alone fits") {
        withSwitchFixture(
            initial = sourceSettings.copy(instructions = "i".repeat(24_000)),
            before = listOf(user, assistant),
            replayPrefix = listOf(ResponseItem.Message(
                role = MessageRole.Developer,
                content = listOf(ContentItem.InputText("p".repeat(24_000))),
            )),
            targetBudget = 10_000L,
        ) {
            assertRejected(sourceConfig.copy(model = OpenAiModelId("small")), SwitchReplayFailure.ContextBudgetExceeded)
        }
    }

    test("only the same ACP binding retains its cursor without replay preflight") {
        withSwitchFixture(initial = acpSettings, before = listOf(user, assistant), cursor = acpCursor) {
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
        withSwitchFixture(before = listOf(native, reasoning, assistant)) {
            apply(acp)
            (listOf(acpThought) + readable).forEach { append(it) }
            val mixedWindow = storage.activeMessageWindowAt(storage.latestIndex())
            val target = sourceConfig.copy(providerId = "alias")
            assertFalse(apply(target).continuationReused)
            assertEquals(mixedWindow, storage.activeMessageWindowAt(storage.latestIndex()))
            assertEquals(sourceSettings.windowNumber, settings().windowNumber)
            assertEquals(RequestFinish.Finish, sample())
            val request = requests.single()
            assertHistory(request, listOf(native, reasoning, assistant) + readable)
            assertFalse(request.input.toString().contains("private-"))
        }
    }

    test("missing remote response replays the full checkpoint window without recording a retry") {
        val window = listOf(native, assistant)
        val followup = StableUserMessage(listOf(ContentItem.InputText("Continue after the lost cursor")))
        withSwitchFixture(before = window, cursor = responsesCursor, rejectContinuation = true, storeResponses = true) {
            append(StableRetry(1, "old observation"), StableError("old error"))
            val before = storage.latestIndex()
            assertEquals(RequestFinish.Finish, sample(followup))
            assertEquals(2, requests.size)
            val (incremental, replay) = requests
            assertEquals("resp-original", incremental.previousResponseId)
            assertEquals(followup.toResponseHistoryItems(), incremental.input)
            assertNull(replay.previousResponseId)
            assertHistory(replay, window + followup)
            assertCacheIdentity(incremental)
            assertCacheIdentity(replay)
            assertTrue(storage.getCommitsIn((before + 1)..storage.latestIndex(), setOf(
                AgentCommitType.Retry, AgentCommitType.Error,
            )).isEmpty())
            assertEquals(window + StableError("old error") + followup, storage.activeMessageWindowAt(storage.latestIndex()))
        }
    }

    test("ResponsesSwitchCodec evaluates target replay budget with compactionThreshold(targetSettings.autoCompactionTokenLimit)") {
        val model = ModelInfo(
            slug = OpenAiModelId("target-model"),
            displayName = "Target",
            contextWindow = 200_000L,
            effectiveContextWindowPercent = 80L,
            autoCompactionTokenLimit = 100_000L,
        )
        val codec = ResponsesSwitchCodec(
            providerResolver = null,
            contextBudgetTokens = { _, sessionLimit -> model.compactionThreshold(sessionLimit) },
            estimateRequestInput = { _, _ -> 150_000L },
        )
        val targetConfig = sourceConfig.copy(model = model.slug)
        val request = SwitchLlmRequest(sourceSettings.cwd, targetConfig)

        // Default model auto limit = 100k < 150k estimated -> rejected
        val rejectedDefault = codec.validateReplay(
            window = emptyList(),
            target = request,
            targetSettings = sourceSettings.copy(
                runner = AgentRunnerSettings.Responses(targetConfig),
                autoCompactionTokenLimit = null,
            ),
            nativeCheckpointProviderId = null,
        )
        assertEquals(SwitchReplayFailure.ContextBudgetExceeded, rejectedDefault?.reason)

        // Explicit session limit = 170k replaces model auto 100k, capped by effectiveContextWindow = 160k >= 150k -> accepted!
        val acceptedSessionRaise = codec.validateReplay(
            window = emptyList(),
            target = request,
            targetSettings = sourceSettings.copy(
                runner = AgentRunnerSettings.Responses(targetConfig),
                autoCompactionTokenLimit = 170_000L,
            ),
            nativeCheckpointProviderId = null,
        )
        assertNull(acceptedSessionRaise)

        // Even with session limit = 190k, effectiveContextWindow = 160k caps compactionThreshold at 160k < 165k -> rejected!
        val codecOverEffective = ResponsesSwitchCodec(
            providerResolver = null,
            contextBudgetTokens = { _, sessionLimit -> model.compactionThreshold(sessionLimit) },
            estimateRequestInput = { _, _ -> 165_000L },
        )
        val rejectedEffectiveCap = codecOverEffective.validateReplay(
            window = emptyList(),
            target = request,
            targetSettings = sourceSettings.copy(
                runner = AgentRunnerSettings.Responses(targetConfig),
                autoCompactionTokenLimit = 190_000L,
            ),
            nativeCheckpointProviderId = null,
        )
        assertEquals(SwitchReplayFailure.ContextBudgetExceeded, rejectedEffectiveCap?.reason)
    }
}

private class SwitchFixture(
    val state: KodexAgentState,
    val storage: InMemoryKodexAgentStorage,
    val host: ProjectionTestHost,
    private val provider: ResponsesLlmProvider,
    val requests: List<ResponsesApiRequest>,
    private val replayPrefix: List<ResponseItem.HistoryItem>,
    private val initial: KodexAgentSettings,
    private val originalWindow: List<AgentCommit>,
    private val initialIndex: Int,
) {
    private val codec get() = provider.switchCodec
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
        val frontier = storage.currentMainTrackFrontier()
        return storage.latestActiveContinuation(frontier.revertClock.value, frontier.mainTrackIndex)?.cursor
    }

    suspend fun append(vararg commits: AgentCommit): Int = host.commit(host.currentFrontier(), commits.toList())

    suspend fun sample(vararg inputs: AgentCommit.Steerable): RequestFinish {
        val before = if (inputs.isNotEmpty()) host.currentFrontier().mainTrackIndex else null
        state.consumeSteer(inputs.toList())
        return provider.requestLlm(host, ProviderTurn(beforeInputsIndex = before)) { replayPrefix }
    }

    fun assertCacheIdentity(request: ResponsesApiRequest) {
        val metadata = requireNotNull(request.clientMetadata)
        assertEquals(initial.threadId, request.promptCacheKey)
        assertEquals(initial.threadId, metadata.threadId)
        assertEquals("${initial.threadId}:${initial.windowNumber}", metadata.windowId)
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
        assertEquals(initial.threadId, current.threadId)
        assertEquals(initial.windowNumber, current.windowNumber)
        assertEquals(initial.windowId, current.windowId)
        assertEquals(initial.previousWindowId, current.previousWindowId)
        assertEquals(originalWindow, storage.activeMessageWindowAt(storage.latestIndex()))
        assertTrue(storage.getCommitsIn((initialIndex + 1)..storage.latestIndex(), AgentCommitType.CompactionCheckpointTypes).isEmpty())
    }

    suspend fun assertRejected(target: AgentProviderConfig.Responses, failure: SwitchReplayFailure) {
        val before = storage.currentMainTrackFrontier()
        val rejection = assertIs<SwitchLlmResult.Rejected>(state.switchLlm(SwitchLlmRequest(initial.cwd, target), codec))
        assertEquals(SwitchLlmRejection.MigrationFailed, rejection.reason)
        assertEquals(failure, rejection.replayFailure)
        assertTrue(rejection.detail?.isNotBlank() == true)
        assertEquals(before, storage.currentMainTrackFrontier())
        assertEquals(initial, settings())
        assertOriginalWindow()
        assertTrue(requests.isEmpty())
    }
}

private suspend fun withSwitchFixture(
    initial: KodexAgentSettings = sourceSettings,
    before: List<AgentCommit>,
    cursor: ContinuationCursor? = null,
    targetBudget: Long = 128_000L,
    rejectContinuation: Boolean = false,
    replayPrefix: List<ResponseItem.HistoryItem> = emptyList(),
    storeResponses: Boolean = false,
    block: suspend SwitchFixture.() -> Unit,
) {
    val storage = InMemoryKodexAgentStorage(initial)
    val host = ProjectionTestHost(storage)
    host.acquire()
    val seeded = storage.getSettingsAt(0).copy(
        threadId = initial.threadId,
        windowNumber = initial.windowNumber,
        windowId = initial.windowId,
        previousWindowId = initial.previousWindowId,
    )
    host.commit(host.currentFrontier(), listOf(seeded))
    before.forEach { host.commit(host.currentFrontier(), listOf(it)) }
    if (cursor != null) host.commit(host.currentFrontier(), listOf(StableContinuation(cursor, storage.cacheNonce())))
    val originalIndex = storage.latestIndex()
    val requests = mutableListOf<ResponsesApiRequest>()
    mockOpenAiClient {
        createResponse { request ->
            requests += request
            if (rejectContinuation && request.previousResponseId != null) {
                flowOf(ResponsesStreamEvent.Failed(FailedResponse(
                    error = ResponseError(code = "previous_response_not_found", message = "Cursor not found"),
                )))
            } else {
                flowOf(ResponsesStreamEvent.Completed(Response(id = "next", endTurn = true)))
            }
        }
    }.use { client ->
        val provider = ResponsesLlmProvider(
            client = client,
            providerResolver = { id ->
                check(id != "offline-acp") { "Do not contact the source ACP" }
                ProviderExecutionTarget(
                    id,
                    ProviderTarget("https://${if (id == "other-upstream") "different" else "same"}.invalid/v1", "test"),
                    ResponsesCompactionMode.Disabled,
                )
            },
            contextBudgetTokens = { _, _ -> targetBudget },
            replayPrefix = { replayPrefix },
            storeResponses = storeResponses,
        )
        val state = KodexAgentState(storage, { id, answer -> storage.answerAskUser(id, answer) }, AgentStateExecution(provider, host))
        val window = storage.activeMessageWindowAt(originalIndex)
        SwitchFixture(state, storage, host, provider, requests, replayPrefix, seeded, window, originalIndex).block()
    }
}

private fun assertHistory(request: ResponsesApiRequest, history: List<AgentCommit>) {
    val expected = history.flatMap { it.toResponseHistoryItems() }
    assertEquals(expected, request.input)
}

internal class ProjectionTestHost(override val storage: InMemoryKodexAgentStorage) : ProviderHost {
    private lateinit var owner: MainTrackFrontier

    suspend fun acquire() {
        owner = storage.beginTurn().second
    }

    override suspend fun currentFrontier(): MainTrackFrontier = storage.currentMainTrackFrontier()

    override suspend fun requireActiveTurn() {
        val latest = currentFrontier()
        check(latest.revertClock == owner.revertClock && latest.turnClock == owner.turnClock)
    }

    override fun observePreemptingControl() = emptyFlow<Unit>()
    override suspend fun hasValidPreemptingControl() = false

    override suspend fun <T> withStreamingOutput(
        block: suspend ProviderStreamSink.() -> T,
    ): T {
        requireActiveTurn()
        return ProviderStreamSink {}.block()
    }

    override suspend fun commit(expected: MainTrackFrontier, commits: List<AgentCommit>): Int {
        requireActiveTurn()
        return storage.commitIfAt(expected.revertClock, expected.turnClock, expected.mainTrackIndex, commits)
    }

    override suspend fun append(commits: List<AgentCommit>, patchSettings: ((KodexAgentSettings) -> KodexAgentSettings?)?): Int {
        requireActiveTurn()
        return if (patchSettings == null) storage.commitIfAt(owner.revertClock, owner.turnClock, null, commits)
        else storage.patchSettingsIfAt(owner.revertClock, owner.turnClock, commits, Clock.System.now(), patchSettings)
            ?: currentFrontier().mainTrackIndex
    }

    override suspend fun addPending(pending: PendingRecord): Int = error("Unexpected pending addition")

    override suspend fun settlePending(
        pending: PendingRecord, completed: AgentCommit.CompletedTool?, trailingCommits: List<AgentCommit>,
        patchSettings: ((KodexAgentSettings) -> KodexAgentSettings?)?,
    ): Int =
        error("Unexpected pending settlement")

    override suspend fun replacePending(oldPending: PendingRecord, newPending: PendingRecord): Int =
        error("Unexpected pending replacement")

    override suspend fun createAskUser(questions: RequestUserInputArgs, deliveryMode: AskUserDeliveryMode) =
        storage.createAskUser(questions, deliveryMode = deliveryMode)

    override suspend fun rollbackAcpContinuationIfPresent(
        externalSessionId: String,
        created: Boolean,
        expectedNextWatermark: Int,
        previousWatermark: Int?,
    ): Boolean = storage.rollbackAcpContinuationAt(
        owner, externalSessionId, created, expectedNextWatermark, previousWatermark, Clock.System.now(),
    )

    override suspend fun invalidateAcpContinuationIfCurrent(
        externalSessionId: String,
        reason: String,
    ): Boolean = storage.invalidateAcpContinuationAt(owner, externalSessionId, reason, Clock.System.now())
}
