package io.github.stream29.kodex.agentruntime.impl

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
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
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.ModelsResponse
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiResult
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponsesApiRequest
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.github.stream29.kodex.openai.modelcatalog.ownedOpenAiModelCatalog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.flowOf
import kotlinx.serialization.json.jsonObject
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Instant

val scriptedAgentConversationTest by testSuite {
    test("a Responses child sends ancestry only as Developer input and omits the top-level override") {
        val scope = CoroutineScope(currentCoroutineContext())
        val child = AgentId(43)
        val storage = InMemoryKodexAgentStorage(testSettings.copy(instructions = ""), child)
        val requests = mutableListOf<ResponsesApiRequest>()
        mockOpenAiClient {
            listModels { OpenAiResult.Success(ModelsResponse()) }
            createResponse { request ->
                requests += request
                val reply = ResponseItem.Message(role = MessageRole.Assistant, content = listOf(ContentItem.OutputText("收到。")))
                flowOf(ResponsesStreamEvent.OutputItemDone(0, reply), ResponsesStreamEvent.Completed(Response(id = "child", endTurn = true)))
            }
        }.use { client ->
            scope.ownedOpenAiModelCatalog(client).use { catalog ->
                InMemoryTurnStore().use { store ->
                    val runtime = runtimeForTest(storage, store, catalog, client, loadAgentPath = { id ->
                        assertEquals(child, id)
                        listOf(2, 17, child.value)
                    })
                    store.enqueueControl(child, steer("请确认收到任务。"))
                    runtime.drainControls()
                }
            }
        }
        val request = requests.single()
        val wire = OpenAiJsonCodec.encodeToJsonElement(ResponsesApiRequest.serializer(), request).jsonObject
        assertFalse("instructions" in wire)
        val messages = request.input.filterIsInstance<ResponseItem.Message>()
        val developer = messages.single { it.role == MessageRole.Developer }
        val hierarchy = developer.content.filterIsInstance<ContentItem.InputText>().single { "You are subagent" in it.text }.text
        assertContains(hierarchy, "You are subagent #43, delegated by Agent #17.")
        assertContains(hierarchy, "Your Agent hierarchy (root to you) is 2 → 17 → 43.")
        assertContains(hierarchy, "Work from the task you received and match its language;")
        assertTrue(messages.filter { it.role != MessageRole.Developer }.none { ContentItem.InputText(hierarchy) in it.content })
    }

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
            testAgent,
        )
        val user = ResponseItem.Message(role = MessageRole.User, content = listOf(ContentItem.InputText("Answer with a short greeting.")))
        val first = ResponseItem.Message(role = MessageRole.Assistant, phase = MessagePhase.Commentary,
            content = listOf(ContentItem.OutputText("Preparing the greeting.")))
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
                InMemoryTurnStore().use { store ->
                    val runtime = runtimeForTest(storage, store, catalog, client)
                    store.enqueueControl(testAgent, steer("greeting").copy(events = listOf(StableUserMessage(user.content))))
                    runtime.drainControls()

                    assertEquals(2, requests.size)
                    assertTrue(requests.all { !it.store })
                    assertEquals(listOf(null, null), requests.map { it.previousResponseId })
                    assertEquals(user, requests[0].input.last())
                    assertEquals(listOf(user, first), requests[1].input.takeLast(2))
                    val latest = storage.latestIndex()
                    val history = storage.getCommitsIn(0..latest, setOf(
                        AgentCommitType.UserMessage, AgentCommitType.AssistantMessageCommentary, AgentCommitType.AssistantMessageFinal,
                    ))
                    assertEquals(3, history.size)
                    assertIs<StableUserMessage>(history[0].commit)
                    assertIs<StableAssistantMessage>(history[1].commit)
                    assertEquals(lastText, assertIs<StableAssistantMessage>(history[2].commit).text)
                    assertEquals(model, assertIs<AgentRunnerSettings.Responses>(storage.getSettingsAt(latest).runner).providerConfig.model)
                    assertNull(storage.latestActiveContinuation(storage.cacheNonce(), latest))
                    assertTrue(history.last().createdAt > Instant.fromEpochSeconds(0))
                }
            }
        }
    }
}
