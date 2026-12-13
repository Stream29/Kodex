package io.github.stream29.kodex.agentstate.impl

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.*
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentstorage.contract.ext.*
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import kotlinx.coroutines.flow.flowOf
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.*
import kotlin.time.Instant

private val sourceConfig = AgentProviderConfig.Responses("source", OpenAiModelId("source-model"), ReasoningEffort.High)
private val sourceRunner = AgentRunnerSettings.Responses(sourceConfig)
private val sourceSettings = testResponsesSettings(runner = sourceRunner).copy(
    threadId = "fixture-thread", windowNumber = 7, windowId = "original", previousWindowId = "previous",
)
private val responsesCursor = ContinuationCursor.Responses(
    sourceConfig.providerId, sourceConfig.model, sourceSettings.cwd, turnState = "turn-original", previousResponseId = "resp-original",
)
private val acpConfig = AgentProviderConfig.Acp("offline-acp")
private val acpSettings = sourceSettings.copy(runner = AgentRunnerSettings.Acp(acpConfig))
private val acpCursor = ContinuationCursor.Acp(acpConfig.clientConfigId, sourceSettings.cwd, "existing")
private val switchUser = StableUserMessage(listOf(ContentItem.InputText("Original request")))
private val switchAssistant = StableAssistantMessage(listOf(ContentItem.OutputText("Original answer")))
private val switchReasoning = StableReasoning(ResponseItem.Reasoning(encryptedContent = "reasoning-ciphertext"))
private val switchTool = StableInvalidToolCall("tool-1", invocation = InvalidToolInvocation.Function("lookup", arguments = "{}"), message = "Readable tool result")
private val switchNative = StableContextCompaction(encryptedContent = "checkpoint-ciphertext", retainedItems = listOf(switchUser))
private val switchSummary = StableSummaryCompaction("legacy readable summary", retainedItems = listOf(switchUser))

val switchLlmTest by testSuite(compartment = { TestCompartment.Concurrent }) {
    test("same-binding reasoning/tier retains cursor; model and alias switches replay full window across cursor x checkpoint matrix") {
        withSwitchFixture(before = listOf(switchUser, switchReasoning, switchTool, switchAssistant), cursor = responsesCursor, storeResponses = true) {
            val config = sourceConfig.copy(reasoningEffort = ReasoningEffort.XHigh, serviceTier = ServiceTier.Fast)
            val switched = apply(config)
            assertTrue(switched.continuationReused)
            assertSwitchBatch(switched, invalidated = false)
            assertEquals(responsesCursor, activeCursor())
            assertEquals(sourceRunner.copy(providerConfig = config), settings().runner)
            assertOriginalWindow()
            val followup = StableUserMessage(listOf(ContentItem.InputText("only send the new input")))
            assertEquals(RequestFinish.Finish, sample(followup))
            val req = requests.single()
            assertEquals("resp-original", req.previousResponseId)
            assertEquals(ReasoningEffort.XHigh, req.reasoning.effort)
            assertEquals(ServiceTier.Fast, req.serviceTier)
            assertEquals(followup.toResponseHistoryItems(), req.input)
            assertCacheIdentity(req)
        }

        for (hasCursor in listOf(false, true)) {
            for (target in listOf(sourceConfig.copy(model = OpenAiModelId("different-model")), sourceConfig.copy(providerId = "alias"))) {
                for (checkpoint in listOf<AgentCommit?>(null, switchNative, switchSummary)) {
                    val window = listOf(checkpoint ?: switchUser, switchReasoning, switchTool, switchAssistant)
                    withSwitchFixture(before = window, cursor = responsesCursor.takeIf { hasCursor }) {
                        append(StableMessageCommit("not included in switch preflight or replay"))
                        val switched = apply(target)
                        assertFalse(switched.continuationReused)
                        assertSwitchBatch(switched, invalidated = hasCursor)
                        assertEquals(AgentRunnerSettings.Responses(target), settings().runner)
                        assertOriginalWindow()
                        assertEquals(RequestFinish.Finish, sample())
                        val req = requests.single()
                        assertEquals(target.model, req.model)
                        assertNull(req.previousResponseId)
                        assertEquals(window.flatMap { it.toResponseHistoryItems() }, req.input)
                        assertCacheIdentity(req)
                    }
                }
            }
        }
    }

    test("cross-runner, cross-ACP-client, cross-cwd, and cursor-lifecycle truth table") {
        data class Edge(
            val initial: KodexAgentSettings, val before: List<AgentCommit>, val cursor: ContinuationCursor,
            val target: AgentProviderConfig, val cwd: AgentCwd = initial.cwd, val expectedRunner: AgentRunnerSettings,
        )
        val otherAcp = AgentProviderConfig.Acp("other-acp")
        val movedCwd = sourceSettings.cwd.copy(path = "/different")
        val edges = listOf(
            Edge(sourceSettings, listOf(switchNative, switchAssistant), responsesCursor, acpConfig, expectedRunner = acpSettings.runner),
            Edge(acpSettings, listOf(switchUser, switchAssistant), acpCursor, sourceConfig, expectedRunner = sourceRunner),
            Edge(acpSettings, listOf(switchUser, switchAssistant), acpCursor, otherAcp, expectedRunner = AgentRunnerSettings.Acp(otherAcp)),
            Edge(sourceSettings, listOf(switchUser, switchAssistant), responsesCursor, sourceConfig, movedCwd, sourceRunner),
        )
        for (hasCursor in listOf(false, true)) {
            for (edge in edges) {
                withSwitchFixture(initial = edge.initial, before = edge.before, cursor = edge.cursor.takeIf { hasCursor }) {
                    assertSwitchBatch(apply(edge.target, edge.cwd), invalidated = hasCursor)
                    assertNull(activeCursor())
                    assertEquals(edge.expectedRunner, settings().runner)
                    assertEquals(edge.cwd, settings().cwd)
                    assertOriginalWindow()
                }
            }
        }

        // Same ACP binding retains cursor on configOverrides; different cwd invalidates it.
        withSwitchFixture(initial = acpSettings, before = listOf(switchUser, switchAssistant), cursor = acpCursor) {
            val target = acpConfig.copy(configOverrides = mapOf("model" to "new"))
            assertTrue(apply(target).continuationReused)
            assertSwitchBatch(apply(target, movedCwd).also { assertFalse(it.continuationReused) }, invalidated = true)
            assertNull(activeCursor())
            assertOriginalWindow()
        }

        // Explicit invalidation & revert prevent cursor reuse; unchanged settings no-op vs incompatible cursor invalidation.
        for (revert in listOf(false, true)) {
            withSwitchFixture(before = listOf(switchUser, switchAssistant), cursor = responsesCursor) {
                val before = storage.currentMainTrackFrontier()
                append(StableContinuationInvalid("test"))
                if (revert) {
                    storage.revertTo(before.revertClock, before.turnClock, before.mainTrackIndex)
                    host.acquire()
                }
                val idx = storage.latestIndex()
                val switched = apply(sourceConfig)
                assertFalse(switched.continuationReused)
                assertEquals(idx, switched.commitIndex)
                assertEquals(RequestFinish.Finish, sample())
                assertNull(requests.single().previousResponseId)
                assertEquals(listOf(switchUser, switchAssistant).flatMap { it.toResponseHistoryItems() }, requests.single().input)
            }
        }
        withSwitchFixture(before = listOf(switchUser, switchAssistant), cursor = responsesCursor) {
            val before = storage.currentMainTrackFrontier()
            assertEquals(SwitchLlmResult.Applied(before.mainTrackIndex, false, true), apply(sourceConfig))
            assertEquals(before, storage.currentMainTrackFrontier())
        }
        withSwitchFixture(before = listOf(switchUser, switchAssistant), cursor = responsesCursor.copy(model = OpenAiModelId("different-model"))) {
            val idx = storage.latestIndex()
            val orig = settings()
            val switched = apply(sourceConfig)
            assertFalse(switched.continuationReused)
            assertEquals(idx + 1, switched.commitIndex)
            assertSwitchBatch(switched, invalidated = true)
            assertEquals(orig, settings())
        }

        // Empty session switch + StaleEpoch detail + pending AskUser retention + custom SwitchCodec rejection.
        val emptyStorage = InMemoryKodexAgentStorage(testResponsesSettings(cwd = AgentCwd("env-a", "/repo/a")))
        withTestExecution(emptyStorage) {
            val head = emptyStorage.currentHead()
            val before = emptyStorage.getSettingsAt(head.headIndex)
            val staleReq = SwitchLlmRequest(AgentCwd("env-b", "/repo/b"), AgentProviderConfig.Acp("acp-1"), RevertClock(head.revertClock.value + 1L))
            val stale = assertIs<SwitchLlmResult.Rejected>(state.switchLlm(staleReq, acpSwitchCodec(allowReuse = false)))
            assertEquals(SwitchLlmRejection.StaleEpoch, stale.reason)
            assertContains(stale.detail.orEmpty(), "expected ${head.revertClock.value + 1L}, actual ${head.revertClock.value}")
            assertEquals(SwitchLlmResult.Applied(head.headIndex + 1, false, false), state.switchLlm(staleReq.copy(expectedRevertClock = head.revertClock), acpSwitchCodec(allowReuse = false)))
            assertEquals(listOf(before.copy(cwd = staleReq.cwd, runner = AgentRunnerSettings.fresh(staleReq.providerConfig))), emptyStorage.groupAt(emptyStorage.latestIndex()))
            assertEquals(AgentState.Empty, emptyStorage.testState())
        }
        withSwitchFixture(before = listOf(switchUser, switchAssistant), cursor = responsesCursor) {
            val ask = state.createAskUser(RequestUserInputArgs(listOf(RequestUserInputQuestion("confirm", "Confirm", "Proceed?"))))
            val snapshot = storage.getCommitAtOrBefore(storage.latestIndex(), AgentCommitType.AskUserTypes)
            val switched = apply(acpConfig)
            assertSwitchBatch(switched, invalidated = true)
            assertEquals(snapshot, storage.getCommitAtOrBefore(switched.commitIndex, AgentCommitType.AskUserTypes))
            assertEquals(listOf(ask), storage.getAskUsersAt(switched.commitIndex))
            assertTrue(ask.isPending)

            val beforeCustom = storage.currentHead()
            val targetReq = SwitchLlmRequest(sourceSettings.cwd, sourceConfig.copy(providerId = "target"), beforeCustom.revertClock)
            val rejection = SwitchReplayRejection(SwitchReplayFailure.ContextBudgetExceeded, "target context is too small")
            val customCodec = object : SwitchCodec {
                override suspend fun canReuseContinuation(source: KodexAgentSettings, continuation: ContinuationCursor, target: SwitchLlmRequest) = false
                override suspend fun validateReplay(
                    window: List<AgentCommit>, target: SwitchLlmRequest, targetSettings: KodexAgentSettings, nativeCheckpointProviderId: String?,
                ): SwitchReplayRejection {
                    assertEquals(listOf(switchUser, switchAssistant), window)
                    assertEquals(targetReq, target)
                    return rejection
                }
            }
            assertEquals(SwitchLlmResult.Rejected(SwitchLlmRejection.MigrationFailed, rejection.detail, rejection.reason), state.switchLlm(targetReq, customCodec))
            assertEquals(beforeCustom, storage.currentHead())
        }
    }

    test("replay rejection truth table: unreadable checkpoints, over-budget prefix+instructions, and ModelInfo compactionThreshold") {
        withSwitchFixture(before = listOf(switchNative, switchReasoning, switchAssistant)) {
            assertRejected(sourceConfig.copy(providerId = "other-upstream"), SwitchReplayFailure.UnreadableNativeCheckpoint)
        }
        withSwitchFixture(before = listOf(switchNative.copy(encryptedContent = " "), switchAssistant)) {
            assertRejected(sourceConfig.copy(model = OpenAiModelId("other")), SwitchReplayFailure.UnreadableNativeCheckpoint)
        }
        withSwitchFixture(before = listOf(StableUserMessage(listOf(ContentItem.InputText("large history ".repeat(9_000))))), targetBudget = 10_000L) {
            assertRejected(sourceConfig.copy(model = OpenAiModelId("small")), SwitchReplayFailure.ContextBudgetExceeded)
        }
        withSwitchFixture(
            initial = sourceSettings.copy(instructions = "i".repeat(24_000)),
            before = listOf(switchUser, switchAssistant),
            replayPrefix = listOf(ResponseItem.Message(role = MessageRole.Developer, content = listOf(ContentItem.InputText("p".repeat(24_000))))),
            targetBudget = 10_000L,
        ) {
            assertRejected(sourceConfig.copy(model = OpenAiModelId("small")), SwitchReplayFailure.ContextBudgetExceeded)
        }

        val model = ModelInfo(OpenAiModelId("target-model"), "Target", contextWindow = 200_000L, effectiveContextWindowPercent = 80L, autoCompactionTokenLimit = 100_000L)
        val targetCfg = sourceConfig.copy(model = model.slug)
        val req = SwitchLlmRequest(sourceSettings.cwd, targetCfg)
        for ((estimated, sessionLimit, expectedFailure) in listOf(
            Triple(100_000L, null, null),
            Triple(100_001L, null, SwitchReplayFailure.ContextBudgetExceeded),
            Triple(150_000L, null, SwitchReplayFailure.ContextBudgetExceeded),
            Triple(150_000L, 170_000L, null),
            Triple(165_000L, 190_000L, SwitchReplayFailure.ContextBudgetExceeded),
        )) {
            val codec = ResponsesSwitchCodec(null, { _, limit -> model.compactionThreshold(limit) }) { _, _ -> estimated }
            assertEquals(
                expectedFailure,
                codec.validateReplay(emptyList(), req, sourceSettings.copy(runner = AgentRunnerSettings.Responses(targetCfg), autoCompactionTokenLimit = sessionLimit), null)?.reason,
            )
        }
    }

    test("offline ACP replay strips private metadata; LocalSummary two-step and plaintext handoff backtrack past encrypted checkpoint") {
        // 1. Offline ACP replays readable items alongside older built-in items and strips private metadata.
        val plan = StableAcpPlanUpdate(UpdatePlanArgs(plan = listOf(PlanItemArg("Keep the plan", StepStatus.InProgress))))
        val acpTool = StableAcpToolCall("private-id", "External lookup", summary = "Readable result", rawOutput = JsonPrimitive("private-raw"))
        val readable = listOf(plan, acpTool, switchTool, switchAssistant)
        withSwitchFixture(before = listOf(switchNative, switchReasoning, switchAssistant)) {
            apply(acpConfig)
            (listOf(StableReasoning(ResponseItem.Reasoning(encryptedContent = null))) + readable).forEach { append(it) }
            val mixedWindow = storage.activeMessageWindowAt(storage.latestIndex())
            assertFalse(apply(sourceConfig.copy(providerId = "alias")).continuationReused)
            assertEquals(mixedWindow, storage.activeMessageWindowAt(storage.latestIndex()))
            assertEquals(sourceSettings.windowNumber, settings().windowNumber)
            assertEquals(RequestFinish.Finish, sample())
            val req = requests.single()
            assertEquals((listOf(switchNative, switchReasoning, switchAssistant) + readable).flatMap { it.toResponseHistoryItems() }, req.input)
            assertFalse(req.input.toString().contains("private-"))
        }

        // 2. Explicit LocalSummary compaction advances window before cross-provider + cross-cwd switch.
        val src = AgentProviderConfig.Responses("provider-local", OpenAiModelId("main-model"))
        val dst = AgentProviderConfig.Responses("provider-b", OpenAiModelId("model-b"))
        val localStorage = InMemoryKodexAgentStorage(testResponsesSettings(cwd = AgentCwd("env-a", "/repo/a"), runner = AgentRunnerSettings.Responses(src)))
        val requests = mutableListOf<ResponsesApiRequest>()
        withTestExecution(
            storage = localStorage,
            providerResolver = { id ->
                when (id) {
                    src.providerId -> ProviderExecutionTarget(id, ProviderTarget("https://source.invalid/v1", "t"), ResponsesCompactionMode.LocalSummary(OpenAiModelId("summary-fast")))
                    dst.providerId -> ProviderExecutionTarget(id, ProviderTarget("https://target.invalid/v1", "t"), ResponsesCompactionMode.Disabled)
                    else -> null
                }
            },
            mock = {
                createResponse { req ->
                    requests += req
                    flowOf(
                        ResponsesStreamEvent.OutputTextDelta("msg-1", 0, 0, "Summary of "),
                        ResponsesStreamEvent.OutputTextDelta("msg-1", 0, 0, "work done."),
                        ResponsesStreamEvent.Completed(Response(id = "sum-1", endTurn = true)),
                    )
                }
            },
        ) {
            val user = testUserMessage("Implement unified runner.")
            state.consumeSteer(listOf(user))
            val before = localStorage.getSettingsAt(localStorage.seedContinuation())
            val compactIdx = manualCompact()
            val compacted = localStorage.getSettingsAt(compactIdx)
            val summary = StableSummaryCompaction("Summary of work done.", retainedItems = listOf(user))
            assertNotEquals(before.windowId, compacted.windowId)
            assertEquals(before.copy(windowNumber = before.windowNumber + 1, previousWindowId = before.windowId, windowId = compacted.windowId), compacted)
            assertEquals(listOf(summary, compacted, LlmRequestMeta.Compaction(0), StableContinuationInvalid("compaction_summary")), localStorage.groupAt(compactIdx))
            assertEquals(OpenAiModelId("summary-fast"), requests.single().model)
            assertFalse(requests.single().store)
            assertEquals(emptyList(), requests.single().tools)
            assertNull(localStorage.latestActiveContinuation(localStorage.cacheNonce(), compactIdx))

            val cursorIdx = localStorage.seedContinuation()
            val cwdB = AgentCwd("env-b", "/repo/b")
            val switched = assertIs<SwitchLlmResult.Applied>(state.switchLlm(SwitchLlmRequest(cwdB, dst, localStorage.currentHead().revertClock), provider.switchCodec))
            assertEquals(SwitchLlmResult.Applied(cursorIdx + 1, false, false), switched)
            assertEquals(listOf(compacted.copy(cwd = cwdB, runner = AgentRunnerSettings.Responses(dst)), StableContinuationInvalid("switch_llm")), localStorage.groupAt(switched.commitIndex))
            assertEquals(1, requests.size)
        }

        // 3. Explicit handoff backtracks past encrypted checkpoint that direct replay rejects, then switches cleanly to ACP.
        val openai = AgentProviderConfig.Responses("openai", OpenAiModelId("gpt-5"))
        val initSettings = testResponsesSettings(cwd = AgentCwd("env-a", "/repo/a"), runner = AgentRunnerSettings.Responses(openai))
        val early = testUserMessage("Very early user request")
        val priorSum = StableSummaryCompaction("Earlier plaintext milestone")
        val preUser = testUserMessage("Build the handoff path")
        val preAns = testAssistantMessage("Handoff path drafted")
        val postUser = testUserMessage("Now switch providers")

        val noPrior = InMemoryKodexAgentStorage(initSettings)
        noPrior.appendTestCommits(early, preAns)
        val f1 = noPrior.currentMainTrackFrontier()
        noPrior.appendCompaction(f1, StableContextCompaction(encryptedContent = "opaque-openai-blob", retainedItems = listOf(early)), Instant.fromEpochSeconds(10), "win-1", noPrior.getSettingsAt(f1.mainTrackIndex), null)
        noPrior.appendTestCommits(postUser)
        assertEquals(listOf(early, preAns, postUser), readPlaintextCommitsForHandoff(noPrior, noPrior.latestIndex()))

        val withSum = InMemoryKodexAgentStorage(initSettings)
        withSum.appendTestCommits(early, priorSum, preUser, preAns)
        val f2 = withSum.currentMainTrackFrontier()
        withSum.appendCompaction(f2, StableContextCompaction(encryptedContent = "opaque-openai-blob-2"), Instant.fromEpochSeconds(20), "win-2", withSum.getSettingsAt(f2.mainTrackIndex), null)
        withSum.appendTestCommits(postUser)
        val backtracked = readPlaintextCommitsForHandoff(withSum, withSum.latestIndex())
        assertEquals(listOf(priorSum, preUser, preAns, postUser), backtracked)
        val projected = projectPlaintextHistoryForCompaction(backtracked)
        assertTrue(projected.none { it is ResponseItem.Compaction })
        val rendered = projected.toString()
        assertFalse("opaque-openai-blob" in rendered || "Very early user request" in rendered)
        assertTrue("Earlier plaintext milestone" in rendered && "Build the handoff path" in rendered && "Now switch providers" in rendered)

        withTestExecution(withSum) {
            val before = withSum.currentMainTrackFrontier()
            val rejected = assertIs<SwitchLlmResult.Rejected>(state.switchLlm(SwitchLlmRequest(initSettings.cwd, openai.copy(providerId = "different-upstream")), provider.switchCodec))
            assertEquals(SwitchLlmRejection.MigrationFailed, rejected.reason)
            assertEquals(SwitchReplayFailure.UnreadableNativeCheckpoint, rejected.replayFailure)
            assertEquals(before, withSum.currentMainTrackFrontier())

            val summaryText = buildDeterministicPlaintextSummary(backtracked)
            assertFalse("opaque-openai-blob" in summaryText)
            assertTrue("Earlier plaintext milestone" in summaryText && "Now switch providers" in summaryText)
            val cp = StableSummaryCompaction(summaryText, withSum.buildCompactionRetainedItems(before.mainTrackIndex))
            val cpIdx = withSum.appendCompaction(before, cp, Instant.fromEpochSeconds(30), "handoff-window", withSum.getSettingsAt(before.mainTrackIndex), null)
            val compacted = withSum.getSettingsAt(cpIdx)
            val claude = AgentProviderConfig.Acp("claude-acp")
            assertEquals(SwitchLlmResult.Applied(cpIdx + 1, false, false), state.switchLlm(SwitchLlmRequest(initSettings.cwd, claude), acpSwitchCodec(allowReuse = false)))
            assertEquals(listOf(compacted.copy(runner = AgentRunnerSettings.Acp(claude))), withSum.groupAt(cpIdx + 1))
            assertEquals(listOf(cp), withSum.getCommitExact(cpIdx, AgentCommitType.CompactionCheckpointTypes).map { it.commit })
        }
    }
}

private suspend fun InMemoryKodexAgentStorage.seedContinuation(): Int {
    val s = getSettingsAt(latestIndex())
    val cfg = s.responsesRunner.providerConfig
    return appendTestCommits(StableContinuation(ContinuationCursor.Responses(cfg.providerId, cfg.model, s.cwd, "old-turn", "old-response"), cacheNonce()))
}

private class SwitchFixture(
    val state: KodexAgentState,
    val storage: InMemoryKodexAgentStorage,
    val host: TestProviderHost,
    val provider: ResponsesLlmProvider,
    val requests: List<ResponsesApiRequest>,
    private val replayPrefix: List<ResponseItem.HistoryItem>,
    private val initial: KodexAgentSettings,
    private val originalWindow: List<AgentCommit>,
    private val initialIndex: Int,
) {
    private val acpCodec = acpSwitchCodec(allowReuse = true)
    private var beforeSwitchIndex = initialIndex

    suspend fun settings(): KodexAgentSettings = storage.getSettingsAt(storage.latestIndex())
    suspend fun activeCursor(): ContinuationCursor? =
        storage.currentMainTrackFrontier().let { storage.latestActiveContinuation(it.revertClock.value, it.mainTrackIndex)?.cursor }
    suspend fun append(vararg commits: AgentCommit): Int = host.commit(host.currentFrontier(), commits.toList())

    suspend fun apply(target: AgentProviderConfig, cwd: AgentCwd = initial.cwd): SwitchLlmResult.Applied {
        beforeSwitchIndex = storage.latestIndex()
        val result = assertIs<SwitchLlmResult.Applied>(
            state.switchLlm(SwitchLlmRequest(cwd, target), if (target is AgentProviderConfig.Acp) acpCodec else provider.switchCodec),
        )
        assertFalse(result.compacted)
        assertTrue(requests.isEmpty(), "A switch must not send a summary or sample")
        return result
    }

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
        val commits = storage.getCommitsIn((beforeSwitchIndex + 1)..storage.latestIndex(), AgentCommitType.SettingsTypes + AgentCommitType.ContinuationTypes)
        assertEquals(result.commitIndex, storage.latestIndex())
        assertEquals(expected, commits.map { it.commit }.toSet())
        assertTrue(commits.all { it.index == result.commitIndex })
    }

    suspend fun assertOriginalWindow() {
        val cur = settings()
        assertEquals(initial.threadId, cur.threadId)
        assertEquals(initial.windowNumber, cur.windowNumber)
        assertEquals(initial.windowId, cur.windowId)
        assertEquals(initial.previousWindowId, cur.previousWindowId)
        assertEquals(originalWindow, storage.activeMessageWindowAt(storage.latestIndex()))
        assertTrue(storage.getCommitsIn((initialIndex + 1)..storage.latestIndex(), AgentCommitType.CompactionCheckpointTypes).isEmpty())
    }

    suspend fun assertRejected(target: AgentProviderConfig.Responses, failure: SwitchReplayFailure) {
        val before = storage.currentMainTrackFrontier()
        val rejection = assertIs<SwitchLlmResult.Rejected>(state.switchLlm(SwitchLlmRequest(initial.cwd, target), provider.switchCodec))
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
    replayPrefix: List<ResponseItem.HistoryItem> = emptyList(),
    storeResponses: Boolean = false,
    block: suspend SwitchFixture.() -> Unit,
) {
    val storage = InMemoryKodexAgentStorage(initial)
    val host = TestProviderHost(storage).also { it.acquire() }
    val seeded = storage.getSettingsAt(0).copy(
        threadId = initial.threadId, windowNumber = initial.windowNumber, windowId = initial.windowId, previousWindowId = initial.previousWindowId,
    )
    host.commit(host.currentFrontier(), listOf(seeded))
    before.forEach { host.commit(host.currentFrontier(), listOf(it)) }
    if (cursor != null) host.commit(host.currentFrontier(), listOf(StableContinuation(cursor, storage.cacheNonce())))
    val originalIndex = storage.latestIndex()
    val requests = mutableListOf<ResponsesApiRequest>()
    mockOpenAiClient {
        createResponse { req -> requests += req; flowOf(ResponsesStreamEvent.Completed(Response(id = "next", endTurn = true))) }
    }.use { client ->
        val provider = testResponsesProvider(
            client = client,
            providerResolver = { id ->
                check(id != "offline-acp") { "Do not contact the source ACP" }
                ProviderExecutionTarget(id, ProviderTarget("https://${if (id == "other-upstream") "different" else "same"}.invalid/v1", "test"), ResponsesCompactionMode.Disabled)
            },
            contextBudgetTokens = { _, _ -> targetBudget },
            replayPrefix = { replayPrefix },
            storeResponses = storeResponses,
        )
        val state = KodexAgentState(storage, { id, ans -> storage.answerAskUser(id, ans) }, AgentStateExecution(provider, host))
        SwitchFixture(state, storage, host, provider, requests, replayPrefix, seeded, storage.activeMessageWindowAt(originalIndex), originalIndex).block()
    }
}
