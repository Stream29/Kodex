package io.github.stream29.kodex.agentstate.impl

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.KodexAgentStateValue
import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import io.github.stream29.kodex.agentstate.contract.ResponsesCompactionMode
import io.github.stream29.kodex.agentstate.contract.forcedCompact
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContinuationCursor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContextCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSummaryCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSetCwd
import io.github.stream29.kodex.agentstorage.contract.ext.appendCompaction
import io.github.stream29.kodex.agentstorage.contract.ext.buildCompactionRetainedItems
import io.github.stream29.kodex.agentstorage.contract.ext.latestActiveContinuation
import io.github.stream29.kodex.agentstorage.contract.getAskUsersAt
import io.github.stream29.kodex.agentstorage.contract.getLlmRequestMetaAtOrNull
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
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
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import kotlinx.coroutines.flow.flowOf
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

val reconfigureExecutionTest by testSuite {
    testFixture {
        testSuiteCoroutineScope.supervisorChildScope()
    } closeWith {
        cancelAndJoin()
    } asContextForEach {
        test("empty session reconfigures environment, cwd, and runner without advancing window and respects nonce fencing") {
            val initial = testResponsesSettings(
                cwd = AgentCwd("env-a", "/repo/a"),
                runner = AgentRunnerSettings.Responses(
                    AgentProviderConfig.Responses(providerId = "provider-a", model = OpenAiModelId("model-a")),
                ),
            )
            val storage = InMemoryKodexAgentStorage(initial)
            val agent = KodexAgentState(mockOpenAiClient(), storage)
            val before = storage.getSettingsAt(0)

            val stale = agent.reconfigureExecution(
                expectNonce = storage.cacheNonce() + 1L,
                targetEnvironmentId = "env-b",
                targetCwd = "/repo/b",
                targetRunner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp("acp-1")),
            )
            assertFalse(stale.matched)
            assertEquals(0, stale.committedIndex)
            assertEquals(before, storage.getSettingsAt(0))

            val targetRunner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp("acp-1"))
            val result = agent.reconfigureExecution(
                expectNonce = storage.cacheNonce(),
                targetEnvironmentId = "env-b",
                targetCwd = "/repo/b",
                targetRunner = targetRunner,
                advanceWindow = false,
                checkpoint = null,
            )
            assertTrue(result.matched)
            assertEquals(1, result.committedIndex)
            assertEquals(AgentCwd("env-b", "/repo/b"), result.settings.cwd)
            assertEquals(targetRunner, result.settings.runner)
            assertEquals(before.windowNumber, result.settings.windowNumber)
            assertEquals(before.windowId, result.settings.windowId)
            assertEquals(KodexAgentStateValue.Empty, agent.state.value)
        }

        test("same-provider reconfiguration updates model in place, preserves unanswered asks, and rejects ToolPending") {
            val initial = testResponsesSettings(
                cwd = AgentCwd("env-a", "/repo/a"),
                runner = AgentRunnerSettings.Responses(
                    AgentProviderConfig.Responses(providerId = "provider-a", model = OpenAiModelId("model-1")),
                ),
            )
            val storage = InMemoryKodexAgentStorage(initial)
            val agent = KodexAgentState(mockOpenAiClient(), storage)
            agent.appendUserMessage(listOf(ContentItem.InputText("Hello")))
            seedResponsesContinuation(agent, storage, initial)

            val currentRunner = storage.getSettingsAt(agent.latestIndex.value).responsesRunner
            val updatedRunner = currentRunner.copy(
                providerConfig = currentRunner.providerConfig.copy(model = OpenAiModelId("model-2")),
            )
            val result = agent.reconfigureExecution(
                expectNonce = storage.cacheNonce(),
                targetEnvironmentId = "env-a",
                targetCwd = "/repo/a",
                targetRunner = updatedRunner,
                advanceWindow = false,
            )
            assertTrue(result.matched)
            val committed = storage.getSettingsAt(result.committedIndex)
            assertEquals(OpenAiModelId("model-2"), committed.responsesRunner.providerConfig.model)
            assertNull(storage.latestActiveContinuation(storage.cacheNonce(), result.committedIndex))
            assertEquals(0L, committed.windowNumber)

            val ask = agent.createAskUser(
                RequestUserInputArgs(
                    listOf(RequestUserInputQuestion(id = "q1", header = "Confirm", question = "Proceed?")),
                ),
            )
            val moved = agent.reconfigureExecution(
                expectNonce = null,
                targetEnvironmentId = "env-a",
                targetCwd = "/repo/b",
                targetRunner = updatedRunner,
            )
            assertTrue(moved.matched)
            assertEquals("/repo/b", moved.settings.cwd.path)
            assertEquals(listOf(ask), storage.getAskUsersAt(moved.committedIndex))
            assertNull(ask.answer)

            // Reject when ToolPending.
            val pendingStorage = InMemoryKodexAgentStorage(initial)
            pendingStorage.commit(
                listOf(
                    StableUserMessage(listOf(ContentItem.InputText("Run tool"))),
                    UnstableSnapshot(listOf(PendingSetCwd(callId = "c1", rawCwd = "dev:/tmp"))),
                ),
            )
            val pendingAgent = KodexAgentState(mockOpenAiClient(), pendingStorage)
            assertIs<KodexAgentStateValue.ToolPending>(pendingAgent.state.value)
            assertFailsWith<KodexAgentStateInvalidTransitionException> {
                pendingAgent.reconfigureExecution(
                    expectNonce = null,
                    targetEnvironmentId = "env-a",
                    targetCwd = "/repo/b",
                    targetRunner = updatedRunner,
                )
            }
        }

        test("cross-provider LocalSummary compaction produces StableSummaryCompaction and reconfigureExecution advances window") {
            val initial = testResponsesSettings(
                cwd = AgentCwd("env-a", "/repo/a"),
                runner = AgentRunnerSettings.Responses(
                    AgentProviderConfig.Responses(providerId = "provider-local", model = OpenAiModelId("main-model")),
                ),
            )
            val storage = InMemoryKodexAgentStorage(initial)
            val capturedRequests = mutableListOf<ResponsesApiRequest>()
            val targetProvider = ProviderExecutionTarget(
                providerId = "provider-local",
                target = ProviderTarget(baseUrl = "https://example.invalid/v1", bearerToken = "test-token"),
                compactionMode = ResponsesCompactionMode.LocalSummary(summaryModel = OpenAiModelId("summary-fast")),
            )
            val agent = KodexAgentState(
                client = mockOpenAiClient {
                    createResponse { req ->
                        capturedRequests += req
                        flowOf(
                            ResponsesStreamEvent.OutputTextDelta("msg-1", 0, 0, "Summary of "),
                            ResponsesStreamEvent.OutputTextDelta("msg-1", 0, 0, "work done."),
                            ResponsesStreamEvent.Completed(Response(id = "sum-1", endTurn = true)),
                        )
                    }
                },
                storage = storage,
                providerResolver = { id -> if (id == "provider-local") targetProvider else null },
            )
            val userMsg = StableUserMessage(listOf(ContentItem.InputText("Implement unified runner.")))
            agent.appendUserMessage(userMsg.content)
            seedResponsesContinuation(agent, storage, initial)

            val compactIndex = agent.forcedCompact()
            val summaryCommit = assertIs<StableSummaryCompaction>(storage.getIndexEntryExact(compactIndex))
            assertEquals("Summary of work done.", summaryCommit.summary)
            assertEquals(listOf(userMsg), summaryCommit.retainedItems)
            assertEquals(OpenAiModelId("summary-fast"), capturedRequests.single().model)
            assertEquals(false, capturedRequests.single().store)
            assertEquals(emptyList(), capturedRequests.single().tools)
            assertEquals(0L, storage.getLlmRequestMetaAtOrNull(compactIndex)?.totalTokens)
            assertNull(storage.latestActiveContinuation(storage.cacheNonce(), compactIndex))

            val windowBefore = storage.getSettingsAt(compactIndex)
            seedResponsesContinuation(agent, storage, windowBefore)
            val handoffCheckpoint = StableSummaryCompaction(
                summary = "Handoff brief for provider-b",
                retainedItems = storage.buildCompactionRetainedItems(compactIndex),
            )
            val switched = agent.reconfigureExecution(
                expectNonce = storage.cacheNonce(),
                targetEnvironmentId = "env-b",
                targetCwd = "/repo/b",
                targetRunner = AgentRunnerSettings.Responses(
                    AgentProviderConfig.Responses(providerId = "provider-b", model = OpenAiModelId("model-b")),
                ),
                advanceWindow = true,
                checkpoint = handoffCheckpoint,
            )
            assertTrue(switched.matched)
            assertEquals(handoffCheckpoint, storage.getIndexEntryExact(switched.committedIndex))
            assertEquals(windowBefore.windowNumber + 1, switched.settings.windowNumber)
            assertEquals(windowBefore.windowId, switched.settings.previousWindowId)
            assertNotEquals(windowBefore.windowId, switched.settings.windowId)
            assertNull(storage.latestActiveContinuation(storage.cacheNonce(), switched.committedIndex))
            assertIs<LlmRequestMeta.Compaction>(storage.getLlmRequestMetaAtOrNull(switched.committedIndex))
        }

        test("backtracking past encrypted StableContextCompaction recovers plaintext history for cross-provider handoff") {
            val initial = testResponsesSettings(
                cwd = AgentCwd("env-a", "/repo/a"),
                runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "openai", model = OpenAiModelId("gpt-5"))),
            )
            val storage = InMemoryKodexAgentStorage(initial)
            val earlyUser = StableUserMessage(listOf(ContentItem.InputText("Very early user request")))
            val priorSummary = StableSummaryCompaction(summary = "Earlier plaintext milestone")
            val preEncryptUser = StableUserMessage(listOf(ContentItem.InputText("Build the handoff path")))
            val preEncryptAssistant = StableAssistantMessage(listOf(ContentItem.OutputText("Handoff path drafted")))
            val postEncryptUser = StableUserMessage(listOf(ContentItem.InputText("Now switch providers")))

            // Case 1: Backtracking without prior StableSummaryCompaction goes all the way to index 0.
            storage.commit(earlyUser)
            storage.commit(preEncryptAssistant)
            storage.appendCompaction(
                output = StableContextCompaction(encryptedContent = "opaque-openai-blob", retainedItems = listOf(earlyUser)),
                timestamp = Instant.fromEpochSeconds(10),
                nextWindowId = "win-1",
                previousSettings = storage.getSettingsAt(storage.latestIndex()),
            )
            storage.commit(postEncryptUser)

            val backtrackedToZero = readPlaintextCommitsForHandoff(storage, storage.latestIndex())
            assertTrue(backtrackedToZero.none { it is StableContextCompaction })
            assertEquals(listOf(earlyUser, preEncryptAssistant, postEncryptUser), backtrackedToZero)

            // Case 2: Backtracking stops at the most recent plaintext StableSummaryCompaction.
            val storageWithPlainSummary = InMemoryKodexAgentStorage(initial)
            storageWithPlainSummary.commit(earlyUser)
            storageWithPlainSummary.commit(priorSummary)
            storageWithPlainSummary.commit(preEncryptUser)
            storageWithPlainSummary.commit(preEncryptAssistant)
            storageWithPlainSummary.appendCompaction(
                output = StableContextCompaction(encryptedContent = "opaque-openai-blob-2"),
                timestamp = Instant.fromEpochSeconds(20),
                nextWindowId = "win-2",
                previousSettings = storageWithPlainSummary.getSettingsAt(storageWithPlainSummary.latestIndex()),
            )
            storageWithPlainSummary.commit(postEncryptUser)

            val backtrackedToSummary = readPlaintextCommitsForHandoff(
                storageWithPlainSummary,
                storageWithPlainSummary.latestIndex(),
            )
            assertTrue(backtrackedToSummary.none { it is StableContextCompaction })
            assertEquals(
                listOf(priorSummary, preEncryptUser, preEncryptAssistant, postEncryptUser),
                backtrackedToSummary,
            )

            val projected = projectPlaintextHistoryForCompaction(backtrackedToSummary)
            assertTrue(projected.none { it is ResponseItem.Compaction })
            val serialized = projected.toString()
            assertFalse("opaque-openai-blob" in serialized)
            assertFalse("Very early user request" in serialized)
            assertTrue("Earlier plaintext milestone" in serialized)
            assertTrue("Build the handoff path" in serialized)
            assertTrue("Now switch providers" in serialized)

            val agent = KodexAgentState(mockOpenAiClient(), storageWithPlainSummary)
            val checkpoint = StableSummaryCompaction(
                summary = buildDeterministicPlaintextSummary(backtrackedToSummary),
                retainedItems = storageWithPlainSummary.buildCompactionRetainedItems(storageWithPlainSummary.latestIndex()),
            )
            val reconfigured = agent.reconfigureExecution(
                expectNonce = storageWithPlainSummary.cacheNonce(),
                targetEnvironmentId = "env-a",
                targetCwd = "/repo/a",
                targetRunner = AgentRunnerSettings.Acp(AgentProviderConfig.Acp("claude-acp")),
                advanceWindow = true,
                checkpoint = checkpoint,
            )
            assertTrue(reconfigured.matched)
            val acpRunner = assertIs<AgentRunnerSettings.Acp>(reconfigured.settings.runner)
            assertEquals("claude-acp", acpRunner.providerConfig.clientConfigId)
            assertEquals(checkpoint, storageWithPlainSummary.getIndexEntryExact(reconfigured.committedIndex))
        }
    }
}

private suspend fun seedResponsesContinuation(
    agent: io.github.stream29.kodex.agentstate.contract.KodexAgentState,
    storage: InMemoryKodexAgentStorage,
    settings: io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings,
) {
    val config = settings.responsesRunner.providerConfig
    agent.modify {
        it.commit(
            listOf(
                StableContinuation(
                    ContinuationCursor.Responses(config.providerId, config.model, settings.cwd, "old-turn", "old-response"),
                    storage.cacheNonce(),
                ),
            ),
        )
    }
}
