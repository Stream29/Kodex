package io.github.stream29.kodex.agentstate.impl

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.ext.activeMessageWindowAt
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.openai.client.contract.ObservedResponseCompletion
import io.github.stream29.kodex.openai.client.contract.ObservedResponseEvent
import io.github.stream29.kodex.openai.client.contract.OpenAiResponseObservationSource
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlin.time.Duration.Companion.microseconds
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

val agentStateCompactionLifecycleTest by testSuite {
    test("context-limit terminal compacts and retries inside the provider; explicit end-turn finishes") {
        val storage = testStateStorage()
        val requests = mutableListOf<ResponsesApiRequest>()
        val compact = ResponseItem.Compaction(encryptedContent = "auto")
        val question = testUserMessage("Finish.")
        mockOpenAiClient {
            createResponse { request ->
                requests += request
                if (requests.size == 1) {
                    flowOf(
                        ResponsesStreamEvent.Failed(
                            FailedResponse(
                                ResponseError(
                                    message = "Context limit exceeded.",
                                    code = "context_length_exceeded",
                                    type = "invalid_request_error",
                                ),
                            ),
                        ),
                    )
                } else {
                    flowOf(ResponsesStreamEvent.Completed(Response(id = "end", endTurn = true)))
                }
            }
            createRemoteCompactionV2Response { request ->
                requests += request
                RemoteCompactionV2Response(compact, null)
            }
        }.use { client ->
            val execution = testResponsesExecution(client, storage)
            execution.state.consumeSteer(listOf(question))
            assertEquals(RequestFinish.Finish, execution.request())
        }
        val input = question.toResponseHistoryItems()
        assertEquals(listOf(input, input + ResponseItem.CompactionTrigger, input + compact), requests.map { it.input })
        val retry = assertIs<StableRetry>(storage.recordsOf(AgentCommitType.Retry).single())
        assertEquals(1, retry.attempt)
        assertContains(retry.message, "Context limit exceeded.")
        assertEquals(emptyList(), storage.recordsOf(AgentCommitType.Error))
    }

    test("manual compaction commits checkpoint, window, zero usage and cursor invalidation as a group") {
        for (usage in listOf(null, TokenUsage(10, 1, 11))) {
            val storage = testStateStorage()
            val native = ResponseItem.Compaction(encryptedContent = "compact")
            val question = testUserMessage("Compact this context.")
            storage.appendTestCommits(LlmRequestMeta.Usage(90L))
            mockOpenAiClient {
                createRemoteCompactionV2Response { request ->
                    val settings = storage.getSettingsAt(storage.currentHead().headIndex)
                    val thread = requireNotNull(request.clientMetadata?.threadId)
                    assertEquals(settings.codexRequestWindowId(thread), request.clientMetadata?.windowId)
                    assertEquals(question.toResponseHistoryItems() + ResponseItem.CompactionTrigger, request.input)
                    RemoteCompactionV2Response(native, Response(id = "compact_response", usage = usage))
                }
            }.use { client ->
                val execution = testResponsesExecution(client, storage)
                val userAt = execution.state.consumeSteer(listOf(question))
                val previous = storage.getSettingsAt(userAt)
                val compactAt = execution.manualCompact()
                val compact = StableContextCompaction(native.id, native.encryptedContent, listOf(question))
                val next = storage.getSettingsAt(compactAt)

                assertEquals(userAt + 1, compactAt)
                assertEquals(
                    listOf(compact, next, LlmRequestMeta.Compaction(0), StableContinuationInvalid("compaction")),
                    storage.groupAt(compactAt),
                )
                assertEquals(previous.windowId, next.previousWindowId)
                assertEquals(previous.windowNumber + 1, next.windowNumber)
                assertNotEquals(previous.windowId, next.windowId)
                assertEquals(listOf(compact), storage.activeMessageWindowAt(compactAt))
                assertEquals(
                    question.toResponseHistoryItems() + native,
                    storage.activeMessageWindowAt(compactAt).flatMap { it.toResponseHistoryItems() },
                )
                assertEquals(AgentState.Compacted, storage.testState())
            }
        }
    }

    test("recompaction retains prior and new retained events in order") {
        val storage = testStateStorage()
        val question = testUserMessage("Retain across both compactions.")
        val plan = StablePlanUpdate(
            callId = "plan-1",
            arguments = UpdatePlanArgs(
                explanation = "Keep the active plan.",
                plan = listOf(PlanItemArg("Retain clean events.", StepStatus.InProgress)),
            ),
        )
        val ask = StableAskUserEvent(
            askId = AskId(1),
            arguments = RequestUserInputArgs(listOf(RequestUserInputQuestion("scope", "Scope", "Which scope should be retained?"))),
            response = RequestUserInputResponse(mapOf("scope" to RequestUserInputAnswer(answers = listOf("all")))),
        )
        var compactions = 0
        mockOpenAiClient {
            createRemoteCompactionV2Response { _ ->
                RemoteCompactionV2Response(ResponseItem.Compaction(encryptedContent = "compact-${++compactions}"), null)
            }
        }.use { client ->
            val execution = testResponsesExecution(client, storage)
            execution.state.consumeSteer(listOf(question))
            execution.manualCompact()
            storage.appendTestCommits(plan, ask)
            val at = execution.manualCompact()

            val expected = StableContextCompaction(encryptedContent = "compact-2", retainedItems = listOf(question, plan, ask))
            assertEquals(expected, storage.groupAt(at).first())
            assertEquals(listOf(expected), storage.activeMessageWindowAt(at))
        }
    }

    test("settings CAS wins over in-flight compaction and a fresh compaction retains the update") {
        coroutineScope {
            val storage = testStateStorage()
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val question = testUserMessage("Compact before updating settings.")
            val native = ResponseItem.Compaction(encryptedContent = "queued-compaction")
            mockOpenAiClient {
                createRemoteCompactionV2Response { _ ->
                    started.complete(Unit)
                    release.await()
                    RemoteCompactionV2Response(native, null)
                }
            }.use { client ->
                val execution = testResponsesExecution(client, storage)
                val at = execution.state.consumeSteer(listOf(question))
                val previous = storage.getSettingsAt(at)
                val updated = previous.copy(name = "After compaction")
                val compaction = async { runCatching { execution.manualCompact() } }
                try {
                    started.await()
                    assertTrue(execution.state.compareAndSetSettings(previous, updated))
                    assertEquals(listOf(updated), storage.groupAt(at + 1))
                } finally {
                    release.complete(Unit)
                }
                assertIs<MainTrackFrontierMismatchException>(compaction.await().exceptionOrNull())
                assertEquals(at + 1, storage.currentHead().headIndex)
                assertEquals(emptyList(), storage.recordsOf(AgentCommitType.Error))
                assertEquals(AgentState.UserMessage, storage.testState())
                val compactedAt = execution.manualCompact()
                assertEquals(
                    StableContextCompaction(native.id, native.encryptedContent, listOf(question)),
                    storage.groupAt(compactedAt).first(),
                )
                assertEquals(updated.name, storage.getSettingsAt(compactedAt).name)
                assertEquals(AgentState.Compacted, storage.testState())
            }
        }
    }

    test("post-compaction sampling replays the checkpoint without a duplicate or old cursor") {
        val storage = testStateStorage()
        val question = testUserMessage("Before.")
        val answer = testAssistantMessage("After.")
        val compaction = ResponseItem.Compaction(encryptedContent = "compact")
        mockOpenAiClient {
            createRemoteCompactionV2Response { _ -> RemoteCompactionV2Response(compaction, null) }
            createResponse { request ->
                assertNull(request.previousResponseId)
                assertEquals(question.toResponseHistoryItems() + compaction, request.input)
                flowOf(ResponsesStreamEvent.Completed(Response(id = "response_1", output = answer.toResponseHistoryItems(), endTurn = true)))
            }
        }.use { client ->
            val execution = testResponsesExecution(client, storage)
            val at = execution.state.consumeSteer(listOf(question))
            val runner = storage.getSettingsAt(at).responsesRunner
            storage.appendTestCommits(
                StableContinuation(
                    ContinuationCursor.Responses(
                        runner.providerConfig.providerId,
                        runner.providerConfig.model,
                        storage.getSettingsAt(at).cwd,
                        null,
                        "old",
                    ),
                    storage.currentHead().revertClock.value,
                ),
            )
            val compactAt = execution.manualCompact()
            assertEquals(RequestFinish.Finish, execution.request())
            assertEquals(answer, storage.groupAt(compactAt + 1).first())
        }
    }

    test("large post-usage commits trigger proactive auto-compaction via local delta estimation while small commits do not") {
        // 1. Small delta stays below budget -> no compaction
        run {
            val storage = InMemoryKodexAgentStorage(testResponsesSettings(autoCompactionTokenLimit = 500L))
            storage.appendTestCommits(
                LlmRequestMeta.Response(
                    totalTokens = 300L,
                    elapsedNanoseconds = 1_000_000L,
                    outputTokens = 10L,
                    usage = TokenUsage(inputTokens = 290L, outputTokens = 10L, totalTokens = 300L),
                ),
            )
            var compactions = 0
            mockOpenAiClient {
                createRemoteCompactionV2Response { _ ->
                    compactions++
                    RemoteCompactionV2Response(ResponseItem.Compaction(encryptedContent = "unexpected"), null)
                }
                createResponse { _ ->
                    flowOf(ResponsesStreamEvent.Completed(Response(id = "ok", endTurn = true)))
                }
            }.use { client ->
                val execution = testResponsesExecution(client, storage)
                execution.state.consumeSteer(listOf(testUserMessage("short follow-up")))
                assertEquals(RequestFinish.Finish, execution.request())
            }
            assertEquals(0, compactions)
        }

        // 2. Large post-usage commit pushes baseline + delta over budget -> proactive compaction before sampling
        run {
            val storage = InMemoryKodexAgentStorage(testResponsesSettings(autoCompactionTokenLimit = 500L))
            storage.appendTestCommits(
                LlmRequestMeta.Response(
                    totalTokens = 300L,
                    elapsedNanoseconds = 1_000_000L,
                    outputTokens = 10L,
                    usage = TokenUsage(inputTokens = 290L, outputTokens = 10L, totalTokens = 300L),
                ),
            )
            val events = mutableListOf<String>()
            mockOpenAiClient {
                createRemoteCompactionV2Response { _ ->
                    events += "compact"
                    RemoteCompactionV2Response(ResponseItem.Compaction(encryptedContent = "proactive"), null)
                }
                createResponse { _ ->
                    events += "sample"
                    flowOf(ResponsesStreamEvent.Completed(Response(id = "ok", endTurn = true)))
                }
            }.use { client ->
                val execution = testResponsesExecution(client, storage)
                execution.state.consumeSteer(listOf(testUserMessage("x".repeat(1_200))))
                assertEquals(RequestFinish.Finish, execution.request())
            }
            assertEquals(listOf("compact", "sample"), events)
        }
    }

    test("completed responses without usage accumulate delta tokens across turns without mutating persisted usage") {
        fun Flow<ObservedResponseEvent>.asObservedWireFlow(): Flow<ResponsesStreamEvent> =
            object : Flow<ResponsesStreamEvent> by map({ it.event }), OpenAiResponseObservationSource {
                override val eventsWithObservations: Flow<ObservedResponseEvent> = this@asObservedWireFlow
            }

        val storage = InMemoryKodexAgentStorage(testResponsesSettings(autoCompactionTokenLimit = 400L))
        storage.appendTestCommits(
            LlmRequestMeta.Response(
                totalTokens = 150L,
                elapsedNanoseconds = 1_000_000L,
                outputTokens = 10L,
                usage = TokenUsage(inputTokens = 140L, outputTokens = 10L, totalTokens = 150L),
            ),
        )
        val events = mutableListOf<String>()
        val bigAssistant = testAssistantMessage("a".repeat(600))
        mockOpenAiClient {
            createRemoteCompactionV2Response { _ ->
                events += "compact"
                RemoteCompactionV2Response(ResponseItem.Compaction(encryptedContent = "after-missing-usage"), null)
            }
            createResponse { _ ->
                events += "sample"
                if (events.count { it == "sample" } == 1) {
                    // Omit usage so persisted LlmRequestMeta.Response retains previousTotal=150L.
                    flowOf(
                        ObservedResponseEvent(ResponsesStreamEvent.Created(Response(id = "no_usage"))),
                        ObservedResponseEvent(
                            ResponsesStreamEvent.Completed(
                                Response(
                                    id = "no_usage",
                                    output = bigAssistant.toResponseHistoryItems(),
                                    usage = null,
                                    endTurn = true,
                                ),
                            ),
                            ObservedResponseCompletion(500.microseconds, null, null),
                        ),
                    ).asObservedWireFlow()
                } else {
                    flowOf(ResponsesStreamEvent.Completed(Response(id = "after_compact", endTurn = true)))
                }
            }
        }.use { client ->
            val execution = testResponsesExecution(client, storage)
            // Turn 1: baseline 150 + user (~151) = ~301 < 400 -> samples directly, emits ~151 output without usage.
            execution.state.consumeSteer(listOf(testUserMessage("u".repeat(600))))
            assertEquals(RequestFinish.Finish, execution.request())
            assertEquals(listOf("sample"), events)
            val metaAfterTurn1 = assertIs<LlmRequestMeta.Response>(storage.recordsOf(AgentCommitType.LlmRequestMetaResponse).last())
            assertEquals(150L, metaAfterTurn1.totalTokens)
            assertNull(metaAfterTurn1.usage)

            // Turn 2: baseline stays at 150 (authoritative), delta covers user1 (~151) + assistant1 (~151) + user2 (~51) -> > 400.
            execution.state.consumeSteer(listOf(testUserMessage("v".repeat(200))))
            assertEquals(RequestFinish.Finish, execution.request())
            assertEquals(listOf("sample", "compact", "sample"), events)
        }
    }
}
