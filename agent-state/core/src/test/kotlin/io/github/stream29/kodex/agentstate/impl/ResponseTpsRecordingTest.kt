package io.github.stream29.kodex.agentstate.impl

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContinuationCursor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.contract.ext.latestActiveContinuation
import io.github.stream29.kodex.agentstorage.contract.getCommitAtOrBefore
import io.github.stream29.kodex.agentstorage.contract.getLlmRequestMetaAtOrNull
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.FailedResponse
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.ResponseError
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.TokenUsage
import io.github.stream29.kodex.openai.client.contract.ObservedResponseCompletion
import io.github.stream29.kodex.openai.client.contract.ObservedResponseEvent
import io.github.stream29.kodex.openai.client.contract.OpenAiResponseObservationSource
import io.github.stream29.kodex.openai.client.contract.OpenAiResponseHeaders
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.microseconds

val responseTpsRecordingTest by testSuite {
    test("fallback replaces text deltas with completed parts and distinguishes absent from visible empty output") {
        val estimate = ResponseOutputEstimate()
        assertNull(estimate.estimatedTokens(Response(id = "unknown", output = listOf(ResponseItem.Reasoning(encryptedContent = "hidden")))))
        assertEquals(0L, estimate.estimatedTokens(Response(id = "empty", outputText = "")))
        estimate.observe(ResponsesStreamEvent.OutputTextDelta("msg", 1, 0, "first"))
        estimate.observe(ResponsesStreamEvent.OutputTextDelta("msg", 1, 0, "second"))
        estimate.observe(ResponsesStreamEvent.OutputTextDone("msg", 1, 0, "whole"))
        assertEquals(2L, estimate.estimatedTokens(Response(id = "delta")))
    }

    testFixture { testSuiteCoroutineScope.supervisorChildScope() } closeWith { cancelAndJoin() } asContextForEach {
        test("completed response retains the adopted turn state after output without persisting previousResponseId when stateless") {
            val storage = responseTpsStorage()
            val message = ResponseItem.Message(role = MessageRole.Assistant, content = listOf(ContentItem.OutputText("Done")))
            var requests = 0
            val execution = testResponsesExecution(
                mockOpenAiClient {
                    createResponse { request, onResponseHeaders ->
                        val number = ++requests
                        assertFalse(request.store)
                        assertNull(request.previousResponseId)
                        onResponseHeaders(OpenAiResponseHeaders("turn-$number", "request-$number"))
                        flowOf(
                            ObservedResponseEvent(ResponsesStreamEvent.OutputItemDone(0, message)),
                            timedCompletion(Response(id = "response-$number", endTurn = true), 1L, 10L),
                        ).wireEvents()
                    }
                },
                storage,
            )
            try {
                execution.state.appendUserMessage(listOf(ContentItem.InputText("input")))
                for (number in 1..2) {
                    assertEquals(RequestFinish.Finish, execution.request())
                    val frontier = storage.currentMainTrackFrontier()
                    val cursor = storage.latestActiveContinuation(frontier.revertClock.value, frontier.mainTrackIndex)?.cursor
                    val responses = assertIs<ContinuationCursor.Responses>(cursor)
                    assertEquals("turn-1", responses.turnState)
                    assertNull(responses.previousResponseId)
                    val metadata = assertIs<LlmRequestMeta.Response>(storage.getLlmRequestMetaAtOrNull(frontier.mainTrackIndex))
                    val diagnostics = requireNotNull(metadata.diagnostics)
                    assertEquals(number == 2, diagnostics.turnStateSent)
                    assertEquals(true, diagnostics.turnStateReceived)
                    assertEquals(number == 1, diagnostics.turnStateAdopted)
                    assertEquals(frontier.mainTrackIndex, storage.getCommitAtOrBefore(
                        frontier.mainTrackIndex, setOf(AgentCommitType.LlmRequestMetaResponse),
                    )?.index)
                }
            } finally {
                execution.provider.close()
            }
        }

        test("successful completion prefers provider output including zero and keeps genuine usage") {
            for (reported in listOf(0L, 21L)) {
                val storage = responseTpsStorage()
                val usage = TokenUsage(inputTokens = 700, outputTokens = reported, totalTokens = 721)
                val response = Response(id = "ok", outputText = "never estimate over genuine usage", usage = usage)
                val stream = flowOf(timedCompletion(response, reported, usage.totalTokens))
                val execution = testResponsesExecution(mockOpenAiClient { createResponse { _ -> stream.wireEvents() } }, storage)
                try {
                    execution.state.appendUserMessage(listOf(ContentItem.InputText("not model output")))
                    assertEquals(RequestFinish.Finish, execution.request())
                    val saved = assertIs<LlmRequestMeta.Response>(storage.getLlmRequestMetaAtOrNull(storage.latestIndex()))
                    assertEquals(500_000L, saved.elapsedNanoseconds)
                    assertEquals(reported, saved.outputTokens)
                    assertEquals(usage, saved.usage)
                    assertEquals(721L, saved.totalTokens)
                } finally {
                    execution.provider.close()
                }
            }
        }

        test("non-empty reasoning_removals persist in TokenCountDiagnostics while empty maps stay null") {
            val cases = listOf(
                mapOf("prefix_mismatch" to 2L, "turn_boundary" to 1L) to mapOf("prefix_mismatch" to 2L, "turn_boundary" to 1L),
                emptyMap<String, Long>() to null,
                null to null,
            )
            for ((reported, expected) in cases) {
                val storage = responseTpsStorage()
                val usage = TokenUsage(inputTokens = 100, outputTokens = 10, totalTokens = 110)
                val response = Response(id = "ok", usage = usage)
                val stream = flowOf(
                    ObservedResponseEvent(
                        ResponsesStreamEvent.Completed(response),
                        ObservedResponseCompletion(
                            elapsed = 500.microseconds,
                            reportedOutputTokens = 10L,
                            reportedTotalTokens = 110L,
                            reasoningRemovals = reported,
                        ),
                    ),
                )
                val execution = testResponsesExecution(mockOpenAiClient { createResponse { _ -> stream.wireEvents() } }, storage)
                try {
                    execution.state.appendUserMessage(listOf(ContentItem.InputText("check removals")))
                    assertEquals(RequestFinish.Finish, execution.request())
                    val saved = assertIs<LlmRequestMeta.Response>(storage.getLlmRequestMetaAtOrNull(storage.latestIndex()))
                    assertEquals(expected, saved.diagnostics?.reasoningRemovals)
                } finally {
                    execution.provider.close()
                }
            }
        }

        test("missing output usage estimates message and tool strings once without replacing the context budget") {
            for (reportedTotal in listOf(null, 670L)) {
                val storage = responseTpsStorage()
                storage.appendTestCommits(LlmRequestMeta.Usage(totalTokens = 330L))
                val message = ResponseItem.Message(role = MessageRole.Assistant, content = listOf(ContentItem.OutputText("abcde")))
                val response = Response(
                    id = "estimated",
                    outputText = "abcde",
                    output = listOf(
                        message,
                        ResponseItem.FunctionCall(name = "fixture", arguments = """{"k":"v"}""", callId = "function"),
                        ResponseItem.CustomToolCall(name = "fixture", input = "xy", callId = "custom"),
                        ResponseItem.Reasoning(encryptedContent = "not model-visible output"),
                    ),
                )
                val stream = flowOf(
                    ObservedResponseEvent(ResponsesStreamEvent.OutputTextDelta("msg", 0, 0, "abcde")),
                    ObservedResponseEvent(ResponsesStreamEvent.OutputItemDone(0, message)),
                    timedCompletion(response, null, reportedTotal),
                )
                val execution = testResponsesExecution(mockOpenAiClient { createResponse { _ -> stream.wireEvents() } }, storage)
                try {
                    execution.state.appendUserMessage(listOf(ContentItem.InputText("never estimate me either")))
                    assertEquals(RequestFinish.Continue, execution.request())
                    val saved = assertIs<LlmRequestMeta.Response>(storage.getLlmRequestMetaAtOrNull(storage.latestIndex()))
                    assertEquals(4L, saved.outputTokens) // ceil((5 + 9 + 2) / 4)
                    assertNull(saved.usage)
                    assertEquals(reportedTotal ?: 330L, saved.totalTokens)
                } finally {
                    execution.provider.close()
                }
            }
        }

        test("a completed wire response without a start preserves only the reported context budget") {
            val storage = responseTpsStorage()
            val response = Response(id = "no-created", usage = TokenUsage(10, 0, 10))
            val execution = testResponsesExecution(
                mockOpenAiClient { createResponse { _ -> flowOf(ResponsesStreamEvent.Completed(response)) } },
                storage,
            )
            try {
                execution.state.appendUserMessage(listOf(ContentItem.InputText("input")))
                assertEquals(RequestFinish.Finish, execution.request())
                assertNull(storage.responseMeasurement())
                assertEquals(LlmRequestMeta.Usage(10), storage.getLlmRequestMetaAtOrNull(storage.latestIndex()))
                val cursor = storage.latestActiveContinuation(storage.currentHead().revertClock.value, storage.latestIndex())?.cursor
                assertNull(cursor)
            } finally {
                execution.provider.close()
            }
        }

        test("a trailing failure or cancellation before settlement emits no response measurement") {
            val completion = timedCompletion(Response(id = "not-settled", outputText = "output"), null, null)
            val failedStorage = responseTpsStorage()
            val failedStream = flowOf(completion, ObservedResponseEvent(ResponsesStreamEvent.Failed(
                FailedResponse(id = "not-settled", error = ResponseError(code = "invalid_request_error")),
            )))
            val failedExecution = testResponsesExecution(
                mockOpenAiClient { createResponse { _ -> failedStream.wireEvents() } }, failedStorage,
            )
            try {
                failedExecution.state.appendUserMessage(listOf(ContentItem.InputText("input")))
                assertFailsWith<IllegalStateException> { failedExecution.request() }
                assertNull(failedStorage.responseMeasurement())
                assertNull(failedStorage.latestActiveContinuation(failedStorage.currentHead().revertClock.value, failedStorage.latestIndex()))
            } finally {
                failedExecution.provider.close()
            }

            val cancelledStorage = responseTpsStorage()
            val completionDelivered = CompletableDeferred<Unit>()
            val cancelledStream = flow {
                emit(completion)
                completionDelivered.complete(Unit)
                awaitCancellation()
            }
            val cancelledExecution = testResponsesExecution(
                mockOpenAiClient { createResponse { _ -> cancelledStream.wireEvents() } }, cancelledStorage,
            )
            try {
                cancelledExecution.state.appendUserMessage(listOf(ContentItem.InputText("input")))
                val request = async { cancelledExecution.request() }
                completionDelivered.await()
                request.cancelAndJoin()
                assertNull(cancelledStorage.responseMeasurement())
            } finally {
                cancelledExecution.provider.close()
            }
        }
    }
}

private fun responseTpsStorage(): InMemoryKodexAgentStorage =
    InMemoryKodexAgentStorage(testResponsesSettings(model = OpenAiModelId("fixture")))

private fun timedCompletion(response: Response, outputTokens: Long?, totalTokens: Long?): ObservedResponseEvent =
    ObservedResponseEvent(ResponsesStreamEvent.Completed(response), ObservedResponseCompletion(500.microseconds, outputTokens, totalTokens))

@OptIn(ExperimentalCoroutinesApi::class)
private fun Flow<ObservedResponseEvent>.wireEvents(): Flow<ResponsesStreamEvent> =
    object : Flow<ResponsesStreamEvent> by map({ it.event }), OpenAiResponseObservationSource {
        override val eventsWithObservations = this@wireEvents
    }

private suspend fun InMemoryKodexAgentStorage.responseMeasurement(): LlmRequestMeta.Response? =
    getCommitAtOrBefore(latestIndex(), setOf(AgentCommitType.LlmRequestMetaResponse))?.commit as? LlmRequestMeta.Response
