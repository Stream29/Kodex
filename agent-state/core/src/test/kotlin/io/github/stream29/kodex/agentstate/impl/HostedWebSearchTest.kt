package io.github.stream29.kodex.agentstate.impl

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableWebSearchCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.contract.ext.activeMessageWindowAt
import io.github.stream29.kodex.agentstorage.contract.getCommitExact
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponsesApiRequest
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.WebSearchAction
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import kotlinx.coroutines.flow.flowOf
import kotlin.test.assertEquals
import kotlin.test.assertTrue

val hostedWebSearchTest by testSuite {
    testFixture {
        testSuiteCoroutineScope.supervisorChildScope()
    } closeWith {
        cancelAndJoin()
    } asContextForEach {
    test("hosted web search response items stay in history without a local tool runtime") {
        val webSearchCall = ResponseItem.WebSearchCall(
            status = "completed",
            action = WebSearchAction.Search(query = "current weather"),
        )
        val assistantMessage = ResponseItem.Message(
            role = MessageRole.Assistant,
            content = listOf(ContentItem.OutputText("The hosted search completed.")),
            phase = MessagePhase.FinalAnswer,
        )
        val requests = mutableListOf<ResponsesApiRequest>()
        val storage = InMemoryKodexAgentStorage(
            testResponsesSettings(model = OpenAiModelId("test-model")),
        )
        val execution = testResponsesExecution(
            client = mockOpenAiClient {
                createResponse { request ->
                    requests += request
                    flowOf(
                        ResponsesStreamEvent.OutputItemDone(0, webSearchCall),
                        ResponsesStreamEvent.OutputItemDone(1, assistantMessage),
                        ResponsesStreamEvent.Completed(Response(id = "response_1", endTurn = true)),
                    )
                }
            },
            storage = storage,
        )

        val inputIndex = execution.state.appendUserMessage(listOf(ContentItem.InputText("Find current weather.")))
        assertEquals(RequestFinish.Finish, execution.request())

        assertEquals(1, requests.size)
        val resultIndex = storage.latestIndex()
        assertEquals(inputIndex + 1, resultIndex)
        val group = storage.getCommitExact(resultIndex).map { it.commit }
        assertEquals(
            listOf(
                StableWebSearchCall(webSearchCall),
                StableAssistantMessage(assistantMessage.content, phase = MessagePhase.FinalAnswer),
            ),
            group.take(2),
        )
        assertEquals(AgentState.AssistantFinal, storage.testState())
        assertTrue(group.none { it is UnstableSnapshot })
        assertEquals(listOf(webSearchCall, assistantMessage), ModelHistoryProjection(emptyMap()).project(
            storage.activeMessageWindowAt(resultIndex),
        ).takeLast(2))
    }
    }
}
