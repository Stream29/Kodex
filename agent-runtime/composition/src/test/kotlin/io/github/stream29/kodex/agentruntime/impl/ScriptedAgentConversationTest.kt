package io.github.stream29.kodex.agentruntime.impl

import de.infix.testBalloon.framework.core.testSuite
import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstate.test.TestAgentContextSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContinuationCursor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.contract.ext.latestActiveContinuation
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.ModelsResponse
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiResult
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponsesApiRequest
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.openai.modelcatalog.ownedOpenAiModelCatalog
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.flowOf
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Instant

val scriptedAgentConversationTest by testSuite {
    test("conversation loop persists history in storage") {
        val scope = CoroutineScope(currentCoroutineContext())
        val provider = "conversation-test-provider"
        val cwd = AgentCwd("conversation-test-daemon", "/")
        val model = OpenAiModelId("test-model")
        val storage = InMemoryKodexAgentStorage(
            KodexAgentSettings(
                cwd = cwd,
                runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(provider, model)),
            ),
        )
        val user = ResponseItem.Message(role = MessageRole.User, content = listOf(ContentItem.InputText("Answer with a short greeting.")))
        val first = ResponseItem.Message(role = MessageRole.Assistant, content = listOf(ContentItem.OutputText("Preparing the greeting.")))
        val lastText = "Hello from the storage-backed loop."
        val last = ResponseItem.Message(role = MessageRole.Assistant, content = listOf(ContentItem.OutputText(lastText)))
        val requests = mutableListOf<ResponsesApiRequest>()
        mockOpenAiClient {
            listModels { OpenAiResult.Success(ModelsResponse()) }
            createResponse { request ->
                requests += request
                val (response, item) = when (requests.size) {
                    1 -> Response(id = "response_1", endTurn = false) to first
                    2 -> Response(id = "response_2", endTurn = true) to last
                    else -> fail("Unexpected extra sampling request.")
                }
                flowOf(ResponsesStreamEvent.OutputItemDone(0, item), ResponsesStreamEvent.Completed(response))
            }
        }.use { client ->
            scope.ownedOpenAiModelCatalog(client).use { catalog ->
                val agent = scope.KodexAgentState(client, storage, TestAgentContextSettings)
                try {
                    val runtime = agent.composeTestRuntime(catalog, KotlinLogging.logger {})
                    agent.modify { it.commit(StableUserMessage(user.content)) }
                    runtime.resume()

                    assertEquals(2, requests.size)
                    assertEquals(user, requests[0].input.last())
                    assertEquals("response_1", requests[1].previousResponseId)
                    assertEquals(listOf(user, first), requests[1].input.takeLast(2))
                    val latest = storage.latestIndex()
                    val history = storage.getCommitsIn(0..latest, AgentCommitType.IndexTypes)
                    assertEquals(3, history.size)
                    assertIs<StableUserMessage>(history[0].commit)
                    assertIs<StableAssistantMessage>(history[1].commit)
                    assertEquals(lastText, assertIs<StableAssistantMessage>(history[2].commit).text)
                    assertEquals(model, assertIs<AgentRunnerSettings.Responses>(storage.getSettingsAt(latest).runner).providerConfig.model)
                    val cursor = assertIs<ContinuationCursor.Responses>(
                        storage.latestActiveContinuation(storage.cacheNonce(), latest)?.cursor,
                    )
                    assertEquals("response_2", cursor.previousResponseId)
                    assertEquals(provider, cursor.providerId)
                    assertEquals(cwd, cursor.cwd)
                    assertTrue(history.last().createdAt > Instant.fromEpochSeconds(0))
                } finally {
                    agent.cancelAndJoin()
                }
            }
        }
    }
}
