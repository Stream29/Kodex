package io.github.stream29.kodex.agentstate.impl

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.KodexAgentStateValue
import io.github.stream29.kodex.agentstate.contract.forcedCompact
import io.github.stream29.kodex.agentstate.tool.visibleToolSpecs
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContextCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.codexRequestWindowId
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.CompactionPhase
import io.github.stream29.kodex.openai.CompactionReason
import io.github.stream29.kodex.openai.CompactionTrigger
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.Reasoning
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.RemoteCompactionV2Response
import io.github.stream29.kodex.openai.RequestUserInputMode
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponsesApiRequest
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.io.files.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

val compactionSettingsConsistencyTest by testSuite {
    testFixture {
        testSuiteCoroutineScope.supervisorChildScope()
    } closeWith {
        cancelAndJoin()
    } asContextForEach {
        for (forced in listOf(false, true)) {
            test("latest full settings survive multiple writes with forced=$forced and request stays fixed") {
                val storage = InMemoryKodexAgentStorage(
                    testResponsesSettings(
                        name = "before",
                        runner = AgentRunnerSettings.Responses(
                            providerConfig = AgentProviderConfig.Responses(
                                providerId = "test-provider",
                                model = OpenAiModelId("initial"),
                                serviceTier = ServiceTier.Ultrafast,
                            ),
                        ),
                    ),
                )
                val entered = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                val requests = mutableListOf<ResponsesApiRequest>()
                val agent = KodexAgentState(
                    mockOpenAiClient {
                        createRemoteCompactionV2Response { request ->
                            requests += request
                            entered.complete(Unit)
                            release.await()
                            RemoteCompactionV2Response(
                                ResponseItem.Compaction(encryptedContent = "checkpoint"), null,
                            )
                        }
                    }, storage,
                )
                val content = listOf(ContentItem.InputText("compact this"))
                agent.appendUserMessage(content)
                val snapshotIndex = agent.latestIndex.value
                val initial = storage.getSettingsAt(snapshotIndex)
                val running = async(start = CoroutineStart.UNDISPATCHED) {
                    if (forced) agent.forcedCompact()
                    else agent.compact(
                        CompactionTrigger.Auto, CompactionReason.ContextLimit,
                        CompactionPhase.PreTurn,
                    )
                }
                try {
                    entered.await()
                    assertEquals(KodexAgentStateValue.Compacting, agent.state.value)
                    val renamed = initial.copy(name = "automatic title")
                    assertTrue(agent.compareAndSetSettings(initial.copy(), renamed))
                    assertEquals(snapshotIndex + 1, agent.latestIndex.value)
                    val selected = renamed.copy(
                        requestUserInputMode = RequestUserInputMode.NoQuestion,
                        cwd = renamed.cwd.copy(path = "different-cwd"),
                        instructions = "next request only",
                        autoCompactionTokenLimit = 321L,
                        runner = renamed.responsesRunner.copy(
                            providerConfig = renamed.responsesRunner.providerConfig.copy(
                                model = OpenAiModelId("selected"),
                                serviceTier = ServiceTier.Fast,
                                reasoningEffort = ReasoningEffort.High,
                            ),
                            turnState = "latest-routing",
                        ),
                    )
                    assertEquals(snapshotIndex + 2, agent.updateSettings(selected))
                    val latest = selected.copy(name = "manual title", instructions = "manual instructions")
                    assertTrue(agent.compareAndSetSettings(selected, latest))
                    val acceptedIndex = agent.latestIndex.value
                    assertTrue(agent.compareAndSetSettings(latest.copy(), latest.copy()))
                    assertFalse(agent.compareAndSetSettings(initial, initial.copy(name = "stale")))
                    assertEquals(acceptedIndex, agent.latestIndex.value)
                    assertEquals(KodexAgentStateValue.Compacting, agent.state.value)
                    assertEquals(initial, storage.getSettingsAt(snapshotIndex))
                    assertEquals(latest, storage.getSettingsExact(acceptedIndex))
                    release.complete(Unit)
                    val checkpoint = running.await()

                    assertEquals(acceptedIndex + 1, checkpoint)
                    assertEquals(storage.latestIndex(), agent.latestIndex.value)
                    val committed = storage.getSettingsAt(checkpoint)
                    assertNotEquals(initial.windowId, committed.windowId)
                    assertEquals(latest.withResponses {
                        copy(turnState = null, previousResponseId = null)
                    }.copy(
                        windowNumber = latest.windowNumber + 1,
                        previousWindowId = latest.windowId,
                        windowId = committed.windowId,
                    ), committed)
                    assertEquals(listOf(snapshotIndex + 1, snapshotIndex + 2, acceptedIndex, checkpoint),
                        storage.getCommitsIn((snapshotIndex + 1)..checkpoint, AgentCommitType.SettingsTypes).map { it.index })
                    assertIs<StableContextCompaction>(storage.getIndexEntryExact(checkpoint))
                    assertEquals(0L, storage.getLlmRequestMetaAt(checkpoint).totalTokens)
                    assertEquals(KodexAgentStateValue.UserMessage, agent.state.value)
                    val request = requests.single()
                    assertEquals(initial.responsesRunner.providerConfig.model, request.model)
                    assertEquals(initial.responsesRunner.reasoning, request.reasoning)
                    assertEquals(initial.responsesRunner.providerConfig.serviceTier, request.serviceTier)
                    assertEquals(initial.instructions, request.instructions)
                    assertEquals(visibleToolSpecs(), request.tools)
                    val threadId = requireNotNull(request.clientMetadata?.threadId)
                    assertEquals(initial.codexRequestWindowId(threadId),
                        request.clientMetadata?.windowId)
                    assertEquals(initial.turnId, request.clientMetadata?.turnId)
                    assertEquals(listOf(
                        ResponseItem.Message(role = MessageRole.User, content = content),
                        ResponseItem.CompactionTrigger,
                    ), request.input)
                    // A write after the checkpoint is a new transition, not another checkpoint.
                    val after = committed.copy(name = "after")
                    assertTrue(agent.compareAndSetSettings(committed, after))
                    assertEquals(checkpoint + 1, agent.latestIndex.value)
                    assertEquals(latest, storage.getSettingsExact(acceptedIndex))
                    assertEquals(committed, storage.getSettingsExact(checkpoint))
                } finally {
                    release.complete(Unit)
                    running.cancelAndJoin()
                }
            }
        }

        for (cancelled in listOf(false, true)) {
            test("remote ${if (cancelled) "cancellation" else "failure"} preserves accepted settings without checkpoint") {
                val storage = InMemoryKodexAgentStorage(testResponsesSettings(model = OpenAiModelId("initial")))
                val entered = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                val failure = IllegalStateException("remote failure")
                val agent = KodexAgentState(mockOpenAiClient {
                    createRemoteCompactionV2Response {
                        entered.complete(Unit)
                        release.await()
                        throw failure
                    }
                }, storage)
                agent.appendUserMessage(listOf(ContentItem.InputText("compact")))
                val before = storage.getSettingsAt(agent.latestIndex.value)
                // Catch within the child so an injected failure cannot cancel the test owner.
                val running = async(start = CoroutineStart.UNDISPATCHED) {
                    runCatching { agent.forcedCompact() }.exceptionOrNull()
                }
                try {
                    entered.await()
                    val latest = before.copy(name = "accepted", instructions = "latest")
                    assertTrue(agent.compareAndSetSettings(before, latest))
                    val acceptedIndex = agent.latestIndex.value
                    if (cancelled) {
                        running.cancel()
                        assertFailsWith<CancellationException> { running.await() }
                        running.join()
                    } else {
                        release.complete(Unit)
                        assertSame(failure, running.await())
                    }
                    assertEquals(acceptedIndex, storage.latestIndex())
                    assertEquals(acceptedIndex, agent.latestIndex.value)
                    assertEquals(latest, storage.getSettingsAt(acceptedIndex))
                    assertEquals(0, storage.countCommitsIn(0..Int.MAX_VALUE, AgentCommitType.WorkTypes))
                    assertEquals(KodexAgentStateValue.UserMessage, agent.state.value)
                    assertTrue(agent.compareAndSetSettings(latest, latest.copy(name = "next")))
                } finally {
                    release.complete(Unit)
                    running.cancelAndJoin()
                }
            }
        }
    }
}
