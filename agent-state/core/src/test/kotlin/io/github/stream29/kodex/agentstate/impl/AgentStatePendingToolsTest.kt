package io.github.stream29.kodex.agentstate.impl

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.ext.activeMessageWindowAt
import io.github.stream29.kodex.agentstorage.contract.getUnstableAtOrNull
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponseItemId
import io.github.stream29.kodex.openai.ResponsesApiRequest
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

val agentStatePendingToolsTest by testSuite {
    test("a provider hands off closed pending calls and completion writes the result with the new snapshot") {
        val storage = testStateStorage()
        val call = testFunctionCall("echo", "call_1", """{"path":"hello.png"}""")
        mockOpenAiClient {
            createResponse { _ -> testToolResponse(call) }
        }.use { client ->
            val execution = testResponsesExecution(client, storage)
            val at = execution.state.consumeSteer(listOf(testUserMessage("Use a tool.")))
            assertEquals(RequestFinish.Continue, execution.request())
            assertEquals(listOf(testPendingTool(call)), storage.getUnstableAtOrNull(at + 1))
            assertEquals(AgentState.ToolPending(listOf(testPendingTool(call))), storage.testState())

            val completed = testCompletedTool(call, "hello")
            val completedAt = execution.state.completeToolCall(completed)
            assertEquals(at + 2, completedAt)
            assertEquals(listOf(UnstableSnapshot(emptyList()), completed), storage.groupAt(completedAt))
            assertEquals(AgentState.ToolCompleted, storage.testState())
        }
    }

    test("tools cannot complete before a streaming response closes its call set") {
        coroutineScope {
            val storage = testStateStorage()
            val call = testFunctionCall("echo", "call_queued")
            val emitted = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            mockOpenAiClient {
                createResponse { _ ->
                    flow {
                        emit(ResponsesStreamEvent.OutputItemDone(0, call))
                        emitted.complete(Unit)
                        release.await()
                        emit(ResponsesStreamEvent.Completed(Response(id = "response_queued", endTurn = false)))
                    }
                }
            }.use { client ->
                val execution = testResponsesExecution(client, storage)
                val at = execution.state.consumeSteer(listOf(testUserMessage("Queue the tool output.")))
                val response = async { execution.request() }
                val completed = testCompletedTool(call, "queued result")
                try {
                    emitted.await()
                    assertFailsWith<IllegalArgumentException> { execution.state.completeToolCall(completed) }
                    assertEquals(at, storage.currentHead().headIndex)
                    assertEquals(AgentState.UserMessage, storage.testState())
                } finally {
                    release.complete(Unit)
                }
                assertEquals(RequestFinish.Continue, response.await())
                assertEquals(AgentState.ToolPending(listOf(testPendingTool(call))), storage.testState())
                assertEquals(
                    listOf(UnstableSnapshot(emptyList()), completed),
                    storage.groupAt(execution.state.completeToolCall(completed)),
                )
                assertEquals(AgentState.ToolCompleted, storage.testState())
            }
        }
    }

    test("clear pending durably interrupts every call in order and reports each group once") {
        val storage = testStateStorage()
        val first = testFunctionCall("first", "call_first")
        val second = testFunctionCall("second", "call_second")
        mockOpenAiClient {
            createResponse { _ -> testToolResponse(first, second) }
        }.use { client ->
            val execution = testResponsesExecution(client, storage)
            execution.state.consumeSteer(listOf(testUserMessage("Run both.")))
            execution.request()
            val before = storage.currentHead().headIndex
            val callbacks = mutableListOf<Int>()
            val cleared = execution.state.clearPending(includeAwaits = true) { callbacks += it }
            val interrupted = "tool execution interrupted before completion"

            assertEquals(before + 2, cleared)
            assertEquals(listOf(cleared - 1, cleared), callbacks)
            assertEquals(
                listOf(UnstableSnapshot(listOf(testPendingTool(second))), testToolResult(first, StableReadMediaResult.Failure(interrupted))),
                storage.groupAt(cleared - 1),
            )
            assertEquals(
                listOf(UnstableSnapshot(emptyList()), testToolResult(second, StableReadMediaResult.Failure(interrupted))),
                storage.groupAt(cleared),
            )
            assertEquals(AgentState.ToolCompleted, storage.testState())
            assertEquals(cleared, execution.state.clearPending(includeAwaits = true) { error("Already cleared") })
        }
    }

    test("tool completions may arrive out of order without losing another pending call") {
        val storage = testStateStorage()
        val first = testFunctionCall("first", "call_first")
        val second = testFunctionCall("second", "call_second")
        mockOpenAiClient {
            createResponse { _ -> testToolResponse(first, second) }
        }.use { client ->
            val execution = testResponsesExecution(client, storage)
            execution.state.consumeSteer(listOf(testUserMessage("Run both.")))
            execution.request()
            val secondCompleted = testCompletedTool(second, "second result")
            val secondAt = execution.state.completeToolCall(secondCompleted)
            assertEquals(AgentState.ToolPending(listOf(testPendingTool(first))), storage.testState())
            assertEquals(listOf(UnstableSnapshot(listOf(testPendingTool(first))), secondCompleted), storage.groupAt(secondAt))

            val firstCompleted = testCompletedTool(first, "first result")
            val firstAt = execution.state.completeToolCall(firstCompleted)
            assertEquals(secondAt + 1, firstAt)
            assertEquals(listOf(UnstableSnapshot(emptyList()), firstCompleted), storage.groupAt(firstAt))
            assertEquals(AgentState.ToolCompleted, storage.testState())
        }
    }

    test("continuation sends only stable tool output, while full replay sends the completed pair once") {
        for (responseId in listOf("response_1", "")) {
            val storage = testStateStorage()
            val call = testFunctionCall("echo", "call_1")
            val completed = testCompletedTool(call, "result")
            val question = testUserMessage("Run.")
            val requests = mutableListOf<ResponsesApiRequest>()
            mockOpenAiClient {
                createResponse { request ->
                    requests += request
                    if (requests.size == 1) {
                        flowOf(
                            ResponsesStreamEvent.OutputItemDone(0, call),
                            ResponsesStreamEvent.Completed(Response(id = responseId, endTurn = false)),
                        )
                    } else {
                        flowOf(
                            ResponsesStreamEvent.Completed(
                                Response(
                                    id = "response_2",
                                    output = testAssistantMessage("Finished.").toResponseHistoryItems(),
                                    endTurn = true,
                                ),
                            ),
                        )
                    }
                }
            }.use { client ->
                val execution = testResponsesExecution(client, storage, storeResponses = true)
                execution.state.consumeSteer(listOf(question))
                assertEquals(RequestFinish.Continue, execution.request())
                execution.state.completeToolCall(completed)
                assertEquals(RequestFinish.Finish, execution.request())
            }
            val replay = requests[1]
            assertEquals(responseId.takeIf(String::isNotEmpty), replay.previousResponseId)
            val completion = completed.toResponseHistoryItems()
            assertEquals(
                if (responseId.isEmpty()) question.toResponseHistoryItems() + completion
                else completion.filterIsInstance<ResponseItem.ToolCallOutput>(),
                replay.input,
            )
        }
    }

    test("hosted server tool search is stored as one paired stable event in the response group") {
        val storage = testStateStorage()
        val call = testSearchCall().copy(id = ResponseItemId("search_call"), status = "completed")
        val output = testSearchOutput()
        val answer = testAssistantMessage("No tool found.")
        mockOpenAiClient {
            createResponse { _ ->
                flowOf(
                    ResponsesStreamEvent.OutputItemDone(0, call),
                    ResponsesStreamEvent.OutputItemDone(1, output),
                    ResponsesStreamEvent.OutputItemDone(2, answer.toResponseHistoryItems().single()),
                    ResponsesStreamEvent.Completed(Response(id = "response_1")),
                )
            }
        }.use { client ->
            val execution = testResponsesExecution(client, storage)
            val at = execution.state.consumeSteer(listOf(testUserMessage("Search tools.")))
            assertEquals(RequestFinish.Finish, execution.request())
            assertEquals(listOf(StableServerToolSearch(call, output), answer), storage.groupAt(at + 1).take(2))
        }
        assertEquals(emptyList(), storage.recordsOf(AgentCommitType.UnstableSnapshot))
        assertEquals(AgentState.AssistantFinal, storage.testState())
    }

    test("unpaired hosted search fails without publishing partial history or pending work") {
        val storage = testStateStorage()
        mockOpenAiClient {
            createResponse { _ ->
                flowOf(
                    ResponsesStreamEvent.OutputItemDone(0, testAssistantMessage("Do not publish me.").toResponseHistoryItems().single()),
                    ResponsesStreamEvent.OutputItemDone(1, testSearchCall()),
                    ResponsesStreamEvent.Completed(Response(id = "response_1")),
                )
            }
        }.use { client ->
            val execution = testResponsesExecution(client, storage)
            val question = testUserMessage("Search tools.")
            val at = execution.state.consumeSteer(listOf(question))
            val failure = assertFailsWith<IllegalStateException> { execution.request() }
            assertEquals("Server tool-search call completed without an output.", failure.message)
            assertIs<StableError>(storage.groupAt(at + 1).single())
            assertEquals(listOf(question), storage.activeMessageWindowAt(storage.currentHead().headIndex))
            assertEquals(emptyList(), storage.recordsOf(AgentCommitType.UnstableSnapshot))
        }
        assertEquals(AgentState.UserMessage, storage.testState())
    }
}
