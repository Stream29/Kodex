package io.github.stream29.kodex.agentstate.impl

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.ext.activeMessageWindowAt
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.flowOf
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
}
