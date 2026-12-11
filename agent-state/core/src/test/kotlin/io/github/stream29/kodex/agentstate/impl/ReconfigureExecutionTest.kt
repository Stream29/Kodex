package io.github.stream29.kodex.agentstate.impl

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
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
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContinuationCursor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContextCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuationInvalid
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSummaryCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSetCwd
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.ext.appendCompaction
import io.github.stream29.kodex.agentstorage.contract.ext.buildCompactionRetainedItems
import io.github.stream29.kodex.agentstorage.contract.ext.latestActiveContinuation
import io.github.stream29.kodex.agentstorage.contract.getAskUsersAt
import io.github.stream29.kodex.agentstorage.contract.getCommitAtOrBefore
import io.github.stream29.kodex.agentstorage.contract.getCommitExact
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.CompactionPhase
import io.github.stream29.kodex.openai.CompactionReason
import io.github.stream29.kodex.openai.CompactionTrigger
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponsesApiRequest
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import kotlinx.coroutines.flow.flowOf
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

val reconfigureExecutionTest by testSuite {
    test("empty session switches environment, cwd, and runner without advancing its window and rejects a stale epoch") {
        val initial = testResponsesSettings(
            cwd = AgentCwd("env-a", "/repo/a"),
            runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses("provider-a", OpenAiModelId("model-a"))),
        )
        val storage = InMemoryKodexAgentStorage(initial)
        mockOpenAiClient().use { client ->
            val agent = testResponsesExecution(client, storage).state
            val head = storage.currentHead()
            val before = storage.getSettingsAt(head.headIndex)
            val request = SwitchLlmRequest(
                AgentCwd("env-b", "/repo/b"),
                AgentProviderConfig.Acp("acp-1"),
                expectedRevertClock = RevertClock(head.revertClock.value + 1L),
            )

            val stale = assertIs<SwitchLlmResult.Rejected>(agent.switchLlm(request, freshAcpCodec))
            assertEquals(SwitchLlmRejection.StaleEpoch, stale.reason)
            assertContains(stale.detail.orEmpty(), "expected ${head.revertClock.value + 1L}, actual ${head.revertClock.value}")
            assertEquals(head, storage.currentHead())
            assertEquals(before, storage.getSettingsAt(head.headIndex))

            val result = agent.switchLlm(request.copy(expectedRevertClock = head.revertClock), freshAcpCodec)
            assertEquals(SwitchLlmResult.Applied(head.headIndex + 1, false, false), result)
            val committed = before.copy(cwd = request.cwd, runner = AgentRunnerSettings.fresh(request.providerConfig))
            assertEquals(listOf(committed), storage.getCommitExact(storage.latestIndex()).map { it.commit })
            assertEquals(AgentState.Empty, storage.testState())
        }
    }

    test("same-provider switch invalidates a changed model's cursor, preserves unanswered asks, and rejects ToolPending") {
        val source = AgentProviderConfig.Responses("provider-a", OpenAiModelId("model-1"))
        val initial = testResponsesSettings(cwd = AgentCwd("env-a", "/repo/a"), runner = AgentRunnerSettings.Responses(source))
        val storage = InMemoryKodexAgentStorage(initial)
        mockOpenAiClient().use { client ->
            val execution = testResponsesExecution(client, storage)
            val agent = execution.state
            val codec = execution.provider.switchCodec
            agent.appendUserMessage(listOf(ContentItem.InputText("Hello")))
            val cursorIndex = storage.seedReconfigureContinuation()
            val before = storage.getSettingsAt(cursorIndex)
            val target = source.copy(model = OpenAiModelId("model-2"))
            val request = SwitchLlmRequest(before.cwd, target, storage.currentHead().revertClock)
            val result = assertIs<SwitchLlmResult.Applied>(agent.switchLlm(request, codec))
            val committed = before.copy(runner = before.responsesRunner.copy(providerConfig = target))
            assertEquals(SwitchLlmResult.Applied(cursorIndex + 1, false, false), result)
            assertEquals(
                listOf(committed, StableContinuationInvalid("switch_llm")),
                storage.getCommitExact(result.commitIndex).map { it.commit },
            )
            assertNull(storage.latestActiveContinuation(storage.cacheNonce(), result.commitIndex))

            val ask = agent.createAskUser(RequestUserInputArgs(
                listOf(RequestUserInputQuestion(id = "q1", header = "Confirm", question = "Proceed?")),
            ))
            val askSnapshot = storage.getCommitAtOrBefore(storage.latestIndex(), AgentCommitType.AskUserTypes)
            val cwd = before.cwd.copy(path = "/repo/b")
            val moved = assertIs<SwitchLlmResult.Applied>(
                agent.switchLlm(SwitchLlmRequest(cwd, target), codec),
            )
            assertEquals(committed.copy(cwd = cwd), storage.getSettingsAt(moved.commitIndex))
            assertEquals(askSnapshot, storage.getCommitAtOrBefore(moved.commitIndex, AgentCommitType.AskUserTypes))
            assertEquals(listOf(ask), storage.getAskUsersAt(moved.commitIndex))
            assertNull(ask.answer)

            val pending = PendingSetCwd(callId = "c1", rawCwd = "dev:/tmp")
            storage.appendTestCommits(UnstableSnapshot(listOf(pending)))
            val pendingHead = storage.currentHead()
            assertEquals(AgentState.ToolPending(listOf(pending)), storage.testState())
            assertEquals(
                SwitchLlmResult.Rejected(SwitchLlmRejection.PendingTools),
                agent.switchLlm(SwitchLlmRequest(before.cwd, target), codec),
            )
            assertEquals(pendingHead, storage.currentHead())
        }
    }

    test("explicit LocalSummary compaction advances the window before a cross-provider switch") {
        val source = AgentProviderConfig.Responses("provider-local", OpenAiModelId("main-model"))
        val target = AgentProviderConfig.Responses("provider-b", OpenAiModelId("model-b"))
        val initial = testResponsesSettings(cwd = AgentCwd("env-a", "/repo/a"), runner = AgentRunnerSettings.Responses(source))
        val storage = InMemoryKodexAgentStorage(initial)
        val requests = mutableListOf<ResponsesApiRequest>()
        mockOpenAiClient {
            createResponse { request ->
                requests += request
                flowOf(
                    ResponsesStreamEvent.OutputTextDelta("msg-1", 0, 0, "Summary of "),
                    ResponsesStreamEvent.OutputTextDelta("msg-1", 0, 0, "work done."),
                    ResponsesStreamEvent.Completed(Response(id = "sum-1", endTurn = true)),
                )
            }
        }.use { client ->
            val execution = testResponsesExecution(client, storage, providerResolver = { id ->
                when (id) {
                    source.providerId -> ProviderExecutionTarget(
                        id, ProviderTarget("https://source.invalid/v1", "test-token"),
                        ResponsesCompactionMode.LocalSummary(OpenAiModelId("summary-fast")),
                    )
                    target.providerId -> ProviderExecutionTarget(
                        id, ProviderTarget("https://target.invalid/v1", "test-token"), ResponsesCompactionMode.Disabled,
                    )
                    else -> null
                }
            })
            val agent = execution.state
            val user = StableUserMessage(listOf(ContentItem.InputText("Implement unified runner.")))
            agent.consumeSteer(listOf(user))
            val before = storage.getSettingsAt(storage.seedReconfigureContinuation())
            val compactIndex = agent.compact(CompactionTrigger.Manual, CompactionReason.UserRequested, CompactionPhase.StandaloneTurn)
            val compacted = storage.getSettingsAt(compactIndex)
            val summary = StableSummaryCompaction("Summary of work done.", retainedItems = listOf(user))
            assertNotEquals(before.windowId, compacted.windowId)
            assertEquals(
                before.copy(windowNumber = before.windowNumber + 1, previousWindowId = before.windowId, windowId = compacted.windowId),
                compacted,
            )
            assertEquals(
                listOf(summary, compacted, LlmRequestMeta.Compaction(0), StableContinuationInvalid("compaction_summary")),
                storage.getCommitExact(compactIndex).map { it.commit },
            )
            val request = requests.single()
            assertEquals(OpenAiModelId("summary-fast"), request.model)
            assertFalse(request.store)
            assertEquals(emptyList(), request.tools)
            assertNull(storage.latestActiveContinuation(storage.cacheNonce(), compactIndex))

            val cursorIndex = storage.seedReconfigureContinuation()
            val cwd = AgentCwd("env-b", "/repo/b")
            val switched = assertIs<SwitchLlmResult.Applied>(agent.switchLlm(
                SwitchLlmRequest(cwd, target, storage.currentHead().revertClock), execution.provider.switchCodec,
            ))
            assertEquals(SwitchLlmResult.Applied(cursorIndex + 1, false, false), switched)
            assertEquals(
                listOf(
                    compacted.copy(cwd = cwd, runner = AgentRunnerSettings.Responses(target)),
                    StableContinuationInvalid("switch_llm"),
                ),
                storage.getCommitExact(switched.commitIndex).map { it.commit },
            )
            assertNull(storage.latestActiveContinuation(storage.cacheNonce(), switched.commitIndex))
            assertEquals(listOf(summary), storage.getCommitExact(compactIndex, AgentCommitType.CompactionCheckpointTypes).map { it.commit })
            assertEquals(1, requests.size)
        }
    }

    test("explicit handoff summary backtracks past an encrypted checkpoint that direct replay rejects") {
        val source = AgentProviderConfig.Responses("openai", OpenAiModelId("gpt-5"))
        val initial = testResponsesSettings(cwd = AgentCwd("env-a", "/repo/a"), runner = AgentRunnerSettings.Responses(source))
        val storage = InMemoryKodexAgentStorage(initial)
        val earlyUser = StableUserMessage(listOf(ContentItem.InputText("Very early user request")))
        val priorSummary = StableSummaryCompaction(summary = "Earlier plaintext milestone")
        val preEncryptUser = StableUserMessage(listOf(ContentItem.InputText("Build the handoff path")))
        val preEncryptAssistant = StableAssistantMessage(listOf(ContentItem.OutputText("Handoff path drafted")))
        val postEncryptUser = StableUserMessage(listOf(ContentItem.InputText("Now switch providers")))

        storage.appendTestCommits(earlyUser, preEncryptAssistant)
        val frontier = storage.currentMainTrackFrontier()
        storage.appendCompaction(
            expected = frontier,
            output = StableContextCompaction(encryptedContent = "opaque-openai-blob", retainedItems = listOf(earlyUser)),
            timestamp = Instant.fromEpochSeconds(10),
            nextWindowId = "win-1",
            previousSettings = storage.getSettingsAt(frontier.mainTrackIndex),
            continuation = null,
        )
        storage.appendTestCommits(postEncryptUser)
        assertEquals(
            listOf(earlyUser, preEncryptAssistant, postEncryptUser),
            readPlaintextCommitsForHandoff(storage, storage.latestIndex()),
        )

        val withSummary = InMemoryKodexAgentStorage(initial)
        withSummary.appendTestCommits(earlyUser, priorSummary, preEncryptUser, preEncryptAssistant)
        val withSummaryFrontier = withSummary.currentMainTrackFrontier()
        withSummary.appendCompaction(
            expected = withSummaryFrontier,
            output = StableContextCompaction(encryptedContent = "opaque-openai-blob-2"),
            timestamp = Instant.fromEpochSeconds(20),
            nextWindowId = "win-2",
            previousSettings = withSummary.getSettingsAt(withSummaryFrontier.mainTrackIndex),
            continuation = null,
        )
        withSummary.appendTestCommits(postEncryptUser)

        val backtracked = readPlaintextCommitsForHandoff(withSummary, withSummary.latestIndex())
        assertEquals(listOf(priorSummary, preEncryptUser, preEncryptAssistant, postEncryptUser), backtracked)
        val projected = projectPlaintextHistoryForCompaction(backtracked)
        assertTrue(projected.none { it is ResponseItem.Compaction })
        val rendered = projected.toString()
        assertFalse("opaque-openai-blob" in rendered)
        assertFalse("Very early user request" in rendered)
        assertTrue("Earlier plaintext milestone" in rendered)
        assertTrue("Build the handoff path" in rendered)
        assertTrue("Now switch providers" in rendered)

        mockOpenAiClient().use { client ->
            val execution = testResponsesExecution(client, withSummary)
            val before = withSummary.currentMainTrackFrontier()
            val otherResponses = SwitchLlmRequest(initial.cwd, source.copy(providerId = "different-upstream"))
            val rejected = assertIs<SwitchLlmResult.Rejected>(
                execution.state.switchLlm(otherResponses, execution.provider.switchCodec),
            )
            assertEquals(SwitchLlmRejection.MigrationFailed, rejected.reason)
            assertEquals(SwitchReplayFailure.UnreadableNativeCheckpoint, rejected.replayFailure)
            assertEquals(before, withSummary.currentMainTrackFrontier())

            val summary = buildDeterministicPlaintextSummary(backtracked)
            assertFalse("opaque-openai-blob" in summary)
            assertTrue("Earlier plaintext milestone" in summary)
            assertTrue("Now switch providers" in summary)
            val checkpoint = StableSummaryCompaction(summary, withSummary.buildCompactionRetainedItems(before.mainTrackIndex))
            val checkpointIndex = withSummary.appendCompaction(
                expected = before,
                output = checkpoint,
                timestamp = Instant.fromEpochSeconds(30),
                nextWindowId = "handoff-window",
                previousSettings = withSummary.getSettingsAt(before.mainTrackIndex),
                continuation = null,
            )
            val compacted = withSummary.getSettingsAt(checkpointIndex)
            val acp = AgentProviderConfig.Acp("claude-acp")
            val switched = execution.state.switchLlm(SwitchLlmRequest(initial.cwd, acp), freshAcpCodec)
            assertEquals(SwitchLlmResult.Applied(checkpointIndex + 1, false, false), switched)
            assertEquals(
                listOf(compacted.copy(runner = AgentRunnerSettings.Acp(acp))),
                withSummary.getCommitExact(checkpointIndex + 1).map { it.commit },
            )
            assertEquals(
                listOf(checkpoint),
                withSummary.getCommitExact(checkpointIndex, AgentCommitType.CompactionCheckpointTypes).map { it.commit },
            )
        }
    }
}

private suspend fun InMemoryKodexAgentStorage.seedReconfigureContinuation(): Int {
    val settings = getSettingsAt(latestIndex())
    val config = settings.responsesRunner.providerConfig
    return appendTestCommits(StableContinuation(
        ContinuationCursor.Responses(config.providerId, config.model, settings.cwd, "old-turn", "old-response"),
        cacheNonce(),
    ))
}

private val freshAcpCodec = object : SwitchCodec {
    override suspend fun canReuseContinuation(
        source: KodexAgentSettings,
        continuation: ContinuationCursor,
        target: SwitchLlmRequest,
    ): Boolean = false

    override suspend fun validateReplay(
        window: List<AgentCommit>,
        target: SwitchLlmRequest,
        targetSettings: KodexAgentSettings,
        nativeCheckpointProviderId: String?,
    ) = error("Fresh ACP bindings onboard history rather than preflighting Responses replay")
}
