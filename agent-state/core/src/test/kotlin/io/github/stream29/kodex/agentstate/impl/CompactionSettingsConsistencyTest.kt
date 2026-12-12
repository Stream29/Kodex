package io.github.stream29.kodex.agentstate.impl

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRequest
import io.github.stream29.kodex.agentstate.contract.SwitchLlmResult
import io.github.stream29.kodex.agentstate.tool.visibleToolSpecs
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContextCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuationInvalid
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableError
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.codexRequestWindowId
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.getCommitExact
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.CompactionPhase
import io.github.stream29.kodex.openai.CompactionReason
import io.github.stream29.kodex.openai.CompactionTrigger
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.RemoteCompactionV2Response
import io.github.stream29.kodex.openai.RequestUserInputMode
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponsesApiRequest
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

val compactionSettingsConsistencyTest by testSuite {
    for ((trigger, reason, phase) in listOf(
        Triple(CompactionTrigger.Auto, CompactionReason.ContextLimit, CompactionPhase.PreTurn),
        Triple(CompactionTrigger.Manual, CompactionReason.UserRequested, CompactionPhase.StandaloneTurn),
    )) {
        test("$trigger compaction keeps its request snapshot and cannot overwrite newer settings") {
            val storage = InMemoryKodexAgentStorage(
                testResponsesSettings(
                    name = "before",
                    runner = AgentRunnerSettings.Responses(
                        AgentProviderConfig.Responses(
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
            mockOpenAiClient {
                createRemoteCompactionV2Response { request ->
                    requests += request
                    entered.complete(Unit)
                    release.await()
                    RemoteCompactionV2Response(ResponseItem.Compaction(encryptedContent = "checkpoint"), null)
                }
            }.use { client ->
                val execution = testResponsesExecution(client, storage)
                val agent = execution.state
                val content = listOf(ContentItem.InputText("compact this"))
                val snapshotIndex = agent.consumeSteer(listOf(StableUserMessage(content)))
                val initial = storage.getSettingsAt(snapshotIndex)
                coroutineScope {
                    val running = async(start = CoroutineStart.UNDISPATCHED) {
                        runCatching { agent.compact(trigger, reason, phase) }
                    }
                    try {
                        entered.await()
                        assertEquals(AgentState.UserMessage, storage.testState())
                        val renamed = initial.copy(name = "automatic title")
                        assertTrue(agent.compareAndSetSettings(initial.copy(), renamed))
                        assertEquals(snapshotIndex + 1, storage.latestIndex())

                        val cwd = renamed.cwd.copy(path = "different-cwd")
                        val config = renamed.responsesRunner.providerConfig.copy(
                            model = OpenAiModelId("selected"),
                            serviceTier = ServiceTier.Fast,
                            reasoningEffort = ReasoningEffort.High,
                        )
                        val switched = assertIs<SwitchLlmResult.Applied>(
                            agent.switchLlm(SwitchLlmRequest(cwd, config), execution.provider.switchCodec),
                        )
                        assertEquals(snapshotIndex + 2, switched.commitIndex)
                        val selected = renamed.copy(cwd = cwd, runner = renamed.responsesRunner.copy(providerConfig = config))
                        assertEquals(selected, storage.getSettingsAt(switched.commitIndex))

                        val latest = selected.copy(
                            name = "manual title",
                            instructions = "manual instructions",
                            requestUserInputMode = RequestUserInputMode.NoQuestion,
                            autoCompactionTokenLimit = 321L,
                        )
                        assertTrue(agent.compareAndSetSettings(selected, latest))
                        val acceptedIndex = storage.latestIndex()
                        assertTrue(agent.compareAndSetSettings(latest.copy(), latest.copy()))
                        assertFalse(agent.compareAndSetSettings(initial, initial.copy(name = "stale")))
                        assertEquals(acceptedIndex, storage.latestIndex())
                        assertEquals(AgentState.UserMessage, storage.testState())
                        assertEquals(initial, storage.getSettingsAt(snapshotIndex))
                        assertEquals(
                            listOf(latest),
                            storage.getCommitExact(acceptedIndex, AgentCommitType.SettingsTypes).map { it.commit },
                        )

                        release.complete(Unit)
                        assertIs<MainTrackFrontierMismatchException>(running.await().exceptionOrNull())
                        assertCompactionRequest(initial, content, requests.single())
                        assertEquals(acceptedIndex, storage.latestIndex())
                        assertEquals(emptyList(), storage.recordsOf(AgentCommitType.Error))
                        assertEquals(AgentState.UserMessage, storage.testState())

                        val checkpoint = agent.compact(trigger, reason, phase)
                        assertEquals(acceptedIndex + 1, checkpoint)
                        assertEquals(checkpoint, storage.latestIndex())
                        val committed = storage.getSettingsAt(checkpoint)
                        assertNotEquals(initial.windowId, committed.windowId)
                        assertEquals(
                            latest.copy(
                                windowNumber = latest.windowNumber + 1,
                                previousWindowId = latest.windowId,
                                windowId = committed.windowId,
                            ),
                            committed,
                        )
                        assertEquals(
                            listOf(snapshotIndex + 1, switched.commitIndex, acceptedIndex, checkpoint),
                            storage.getCommitsIn((snapshotIndex + 1)..checkpoint, AgentCommitType.SettingsTypes).map { it.index },
                        )
                        assertEquals(
                            listOf(
                                StableContextCompaction(
                                    encryptedContent = "checkpoint",
                                    retainedItems = listOf(StableUserMessage(content)),
                                ),
                                committed,
                                LlmRequestMeta.Compaction(0),
                                StableContinuationInvalid("compaction"),
                            ),
                            storage.getCommitExact(checkpoint).map { it.commit },
                        )
                        assertEquals(AgentState.Compacted, storage.testState())
                        assertEquals(2, requests.size)
                        assertCompactionRequest(latest, content, requests.last())

                        val after = committed.copy(name = "after")
                        assertTrue(agent.compareAndSetSettings(committed, after))
                        assertEquals(checkpoint + 1, storage.latestIndex())
                        assertEquals(listOf(after), storage.getCommitExact(checkpoint + 1).map { it.commit })
                        assertEquals(
                            listOf(latest),
                            storage.getCommitExact(acceptedIndex, AgentCommitType.SettingsTypes).map { it.commit },
                        )
                        assertEquals(
                            listOf(committed),
                            storage.getCommitExact(checkpoint, AgentCommitType.SettingsTypes).map { it.commit },
                        )
                    } finally {
                        running.cancelAndJoin()
                    }
                }
            }
        }
    }

    for (cancelled in listOf(false, true)) {
        test("remote ${if (cancelled) "cancellation" else "failure"} preserves accepted settings without checkpoint") {
            val storage = InMemoryKodexAgentStorage(testResponsesSettings(model = OpenAiModelId("initial")))
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val failure = IllegalStateException("remote failure")
            mockOpenAiClient {
                createRemoteCompactionV2Response {
                    entered.complete(Unit)
                    release.await()
                    throw failure
                }
            }.use { client ->
                val agent = testResponsesExecution(client, storage).state
                agent.consumeSteer(listOf(StableUserMessage(listOf(ContentItem.InputText("compact")))))
                val before = storage.getSettingsAt(storage.latestIndex())
                coroutineScope {
                    val running = async(start = CoroutineStart.UNDISPATCHED) {
                        runCatching {
                            agent.compact(CompactionTrigger.Manual, CompactionReason.UserRequested, CompactionPhase.StandaloneTurn)
                        }.exceptionOrNull()
                    }
                    try {
                        entered.await()
                        val latest = before.copy(name = "accepted", instructions = "latest")
                        assertTrue(agent.compareAndSetSettings(before, latest))
                        val accepted = storage.currentHead()
                        if (cancelled) {
                            running.cancel()
                            assertFailsWith<CancellationException> { running.await() }
                            running.join()
                        } else {
                            release.complete(Unit)
                            assertSame(failure, running.await())
                        }
                        assertEquals(accepted.headIndex, storage.latestIndex())
                        assertEquals(latest, storage.getSettingsAt(accepted.headIndex))
                        assertEquals(0, storage.countCommitsIn(0..accepted.headIndex, AgentCommitType.CompactionCheckpointTypes))
                        assertEquals(AgentState.UserMessage, storage.testState())
                        assertTrue(agent.compareAndSetSettings(latest, latest.copy(name = "next")))
                    } finally {
                        running.cancelAndJoin()
                    }
                }
            }
        }
    }
}

private fun assertCompactionRequest(
    settings: KodexAgentSettings,
    content: List<ContentItem>,
    request: ResponsesApiRequest,
) {
    assertEquals(settings.responsesRunner.providerConfig.model, request.model)
    assertEquals(settings.responsesRunner.reasoning, request.reasoning)
    assertEquals(settings.responsesRunner.providerConfig.serviceTier, request.serviceTier)
    assertEquals(settings.instructions, request.instructions)
    assertEquals(visibleToolSpecs(), request.tools)
    val metadata = requireNotNull(request.clientMetadata)
    val threadId = requireNotNull(metadata.threadId)
    assertEquals(settings.codexRequestWindowId(threadId), metadata.windowId)
    assertEquals(settings.turnId, metadata.turnId)
    assertEquals(listOf(ResponseItem.Message(role = MessageRole.User, content = content), ResponseItem.CompactionTrigger), request.input)
}
