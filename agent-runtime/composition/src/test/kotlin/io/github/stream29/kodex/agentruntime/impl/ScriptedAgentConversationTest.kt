package io.github.stream29.kodex.agentruntime.impl

import io.github.stream29.kodex.agentstate.contract.ResponsesCompactionMode
import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.modelcatalog.ProviderCatalogConfig
import io.github.stream29.kodex.openai.client.contract.OpenAiModelCatalogFetchResult
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentcontext.contract.RemoteContextScan
import io.github.stream29.kodex.agentcontext.prefix.renderSubagentCompletionRequiredPrompt
import io.github.stream29.kodex.agentstate.impl.ResponsesLlmProvider
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstate.contract.AgentState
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
import io.github.stream29.kodex.openai.RemoteCompactionV2Response
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponsesApiRequest
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.github.stream29.kodex.openai.modelcatalog.ownedProviderModelCatalog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.withTimeout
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
    test("a Responses child stops on final output and only prompts again for an unfinished response") {
        val prompt = ResponseItem.Message(role = MessageRole.User,
            content = listOf(ContentItem.InputText(renderSubagentCompletionRequiredPrompt(waitingAction = "`await_event`", allowUserInput = true))))
        val initialOutputs = listOf(
            ResponseItem.Message(role = MessageRole.Assistant, phase = MessagePhase.FinalAnswer,
                content = listOf(ContentItem.OutputText("Completed the work."))),
            ResponseItem.Reasoning(encryptedContent = "reasoning-only"),
            null,
        )
        for (stored in listOf(false, true)) for (initial in initialOutputs) coroutineScope {
            val requests = mutableListOf<ResponsesApiRequest>()
            var outcome: AgentState? = null
            mockOpenAiClient {
                createResponse { request ->
                    requests += request
                    val count = requests.size
                    check(count <= 12) { "Completion must stop sampling" }
                    val item = initial.takeIf { count == 1 }
                    if (count == 12) outcome = AgentState.Completed.Failure("unfinished", cancelled = false)
                    val done = ResponsesStreamEvent.Completed(Response(id = "response_$count", endTurn = true))
                    if (item == null) flowOf(done) else flowOf(ResponsesStreamEvent.OutputItemDone(0, item), done)
                }
            }.use { client ->
                val provider = ResponsesLlmProvider(client, providerResolver = { id -> ProviderExecutionTarget(id, ProviderTarget("https://example.invalid", "test-token"), ResponsesCompactionMode.RemoteV2) }, storeResponses = stored)
                fixture(provider, isSubagent = true, readAgentState = { outcome }) { f ->
                    val input = steer("finish and explicitly complete")
                    withTimeout(5_000) { f.drain(input) }
                    assertEquals(if (initial is ResponseItem.Message) 1 else 12, requests.size)
                    assertTrue(requests.all { it.store == stored })
                    assertFalse(prompt in requests.first().input)
                    assertTrue(requests.drop(1).all { request -> request.input.last() == prompt && request.input.count { it == prompt } == 1 })
                    if (stored && requests.size > 1) assertEquals("response_1", requests[1].previousResponseId)
                    else assertTrue(requests.all { it.previousResponseId == null })
                    val history = f.storage.getCommitsIn(0..f.storage.latestIndex(), setOf(AgentCommitType.UserMessage))
                    assertEquals(input.events, history.map { it.commit })
                    f.assertCompletionQuiet()
                }
            }
        }
    }

    test("automatic compaction on a completion resume never sees the transient completion prompt") {
        coroutineScope {
            val requestOrder = mutableListOf<String>()
            val prompt = ContentItem.InputText(renderSubagentCompletionRequiredPrompt(waitingAction = "`await_event`", allowUserInput = true))
            var samples = 0
            var outcome: AgentState? = null
            val reply = ResponseItem.Message(role = MessageRole.Assistant, phase = MessagePhase.Commentary,
                content = listOf(ContentItem.OutputText("Reported the result.")))
            mockOpenAiClient {
                createResponse { request ->
                    when (++samples) {
                        1 -> {
                            requestOrder += "first sample"
                            assertTrue(request.input.filterIsInstance<ResponseItem.Message>().none { prompt in it.content })
                            flowOf(ResponsesStreamEvent.OutputItemDone(0, reply),
                                ResponsesStreamEvent.Completed(Response(id = "initial", endTurn = true)))
                        }
                        2 -> {
                            requestOrder += "completion sample"
                            assertEquals(listOf(prompt), assertIs<ResponseItem.Message>(request.input.last()).content)
                            outcome = AgentState.Completed.Success
                            flowOf(ResponsesStreamEvent.Completed(Response(id = "complete", endTurn = true)))
                        }
                        else -> fail("Unexpected extra Responses sample")
                    }
                }
                createRemoteCompactionV2Response { request ->
                    requestOrder += "autoCompact"
                    assertTrue(request.input.filterIsInstance<ResponseItem.Message>().none { prompt in it.content })
                    RemoteCompactionV2Response(ResponseItem.Compaction(encryptedContent = "checkpoint"), null)
                }
            }.use { client ->
                val provider = ResponsesLlmProvider(client, providerResolver = { id -> ProviderExecutionTarget(id, ProviderTarget("https://example.invalid", "test-token"), ResponsesCompactionMode.RemoteV2) }, contextBudgetTokens = { _, _ -> 1L.takeIf { samples == 1 } })
                fixture(provider, isSubagent = true, readAgentState = { outcome }) { f ->
                    f.drain(steer("initial task"))
                    assertEquals(listOf("first sample", "autoCompact", "completion sample"), requestOrder)
                    f.assertCompletionQuiet()
                }
            }
        }
    }

    test("a Responses child sends ancestry only as Developer input and omits the top-level override") {
        val scope = CoroutineScope(currentCoroutineContext())
        val child = AgentId(43)
        val storage = InMemoryKodexAgentStorage(testSettings.copy(instructions = ""), child)
        val requests = mutableListOf<ResponsesApiRequest>()
        mockOpenAiClient {
            fetchModelCatalog { OpenAiModelCatalogFetchResult.Success(ModelsResponse()) }
            createResponse { request ->
                requests += request
                val reply = ResponseItem.Message(role = MessageRole.Assistant, content = listOf(ContentItem.OutputText("收到。")))
                flowOf(ResponsesStreamEvent.OutputItemDone(0, reply), ResponsesStreamEvent.Completed(Response(id = "child", endTurn = true)))
            }
        }.use { client ->
            scope.ownedProviderModelCatalog(client, config = ProviderCatalogConfig("test", ProviderTarget("https://example.invalid", "test-token"))).use { catalog ->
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
            fetchModelCatalog { OpenAiModelCatalogFetchResult.Success(ModelsResponse()) }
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
            scope.ownedProviderModelCatalog(client, config = ProviderCatalogConfig("test", ProviderTarget("https://example.invalid", "test-token"))).use { catalog ->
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

    test("cross-environment switchLlm preflight resolves target settings.cwd instead of stale frontier") {
        val scope = CoroutineScope(currentCoroutineContext())
        val oldCwd = AgentCwd("env-old", "/old")
        val targetCwd = AgentCwd("env-new", "/new")
        val storage = InMemoryKodexAgentStorage(
            testSettings.copy(cwd = oldCwd, autoCompactionTokenLimit = 50_000L),
            testAgent,
        )
        storage.append(
            StableUserMessage(listOf(ContentItem.InputText("existing request"))),
            StableAssistantMessage(listOf(ContentItem.OutputText("existing answer")), phase = MessagePhase.FinalAnswer),
        )
        val scannedCwds = mutableListOf<AgentCwd>()
        val shellEnvs = mutableListOf<String>()
        mockOpenAiClient {
            fetchModelCatalog { OpenAiModelCatalogFetchResult.Success(ModelsResponse()) }
            createResponse { error("Preflight-only switch must not sample the model") }
        }.use { client ->
            scope.ownedProviderModelCatalog(client, config = ProviderCatalogConfig("test", ProviderTarget("https://example.invalid", "test-token"))).use { catalog ->
                InMemoryTurnStore().use { store ->
                    val runtime = runtimeForTest(
                        storage = storage,
                        store = store,
                        catalog = catalog,
                        client = client,
                        remoteContextProvider = { id, cwd, _ ->
                            assertEquals(testAgent, id)
                            scannedCwds += cwd
                            RemoteContextScan.Available(emptyList())
                        },
                        availableShellsProvider = { envId ->
                            shellEnvs += envId
                            listOf("bash")
                        },
                    )
                    val epoch = storage.currentHead().revertClock
                    store.enqueueControl(
                        testAgent,
                        TurnControl.ReconfigureExecution(
                            commandId = "cross-env-preflight",
                            targetEpoch = epoch,
                            intent = ExecutionConfigurationIntent.Workspace(targetCwd),
                        ),
                    )
                    runtime.drainControls()
                }
            }
        }
        assertEquals(listOf(targetCwd), scannedCwds)
        assertEquals(listOf("env-new"), shellEnvs)
        assertEquals(targetCwd, storage.getSettingsAt(storage.latestIndex()).cwd)
    }
}
