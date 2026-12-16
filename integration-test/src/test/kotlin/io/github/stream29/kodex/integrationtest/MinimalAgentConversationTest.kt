@file:Suppress("DEPRECATION")

package io.github.stream29.kodex.integrationtest


import io.github.stream29.kodex.agentstate.contract.ResponsesCompactionMode
import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import io.github.stream29.kodex.openai.modelcatalog.ProviderCatalogConfig
import io.github.stream29.kodex.openai.client.contract.OpenAiModelCatalogFetchResult
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentruntime.contract.AgentRuntime
import io.github.stream29.kodex.agentruntime.composition.buildMasterAgentRuntime
import io.github.stream29.kodex.agentsession.contract.KodexAgentDependencies
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.getStateAt
import io.github.stream29.kodex.agentstate.test.TestAgentContextSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.toResponseHistoryItems
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContextCompaction
import io.github.stream29.kodex.agentstorage.contract.getCommitExact
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.FunctionCallOutputBody
import io.github.stream29.kodex.openai.FunctionCallOutputContentItem
import io.github.stream29.kodex.openai.ImageDetail
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ModelsResponse
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.Reasoning
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.ResponseInclude
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.RemoteCompactionV2Response
import io.github.stream29.kodex.openai.ResponsesApiRequest
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.openai.TextControls
import io.github.stream29.kodex.openai.ToolSpec
import io.github.stream29.kodex.openai.ToolChoice
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.client.contract.OpenAiResponseHeaders
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.openai.client.ResponsesTestModel
import io.github.stream29.kodex.openai.client.kodexTarget
import io.github.stream29.kodex.openai.client.OpenAiClient as RealOpenAiClient
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.github.stream29.kodex.openai.modelcatalog.OpenAiModelCatalogStore
import io.github.stream29.kodex.openai.modelcatalog.ownedProviderModelCatalog
import io.github.stream29.kodex.tool.readmedia.ReadMediaToolArguments
import io.github.stream29.kodex.tool.contract.typedTool
import io.github.stream29.kodex.tool.readmedia.MediaDetail
import io.github.stream29.kodex.tool.readmedia.ReadMediaToolOutput
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReadMedia
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReadMediaResult
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingReadMedia
import io.github.stream29.kodex.utils.images.PromptImageMode
import io.github.stream29.kodex.utils.images.codec.HostPromptImageTransformer
import io.github.stream29.kodex.utils.images.codec.readPromptImage
import io.github.stream29.kodex.tool.readmedia.ReadMediaTools
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalClient
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalProcessSession
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalStart
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalToolException
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path
import java.util.UUID
import kotlin.io.encoding.Base64
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

private class RecordingOpenAiClient(
    private val delegate: OpenAiClient,
) : OpenAiClient by delegate {
    val requests: MutableList<RecordedCodexResponse> = mutableListOf()
    val remoteCompactionV2Requests: MutableList<RecordedCodexResponse> = mutableListOf()

    override suspend fun createResponse(
        model: OpenAiModelId,
        input: List<ResponseItem>,
        instructions: String,
        store: Boolean,
        previousResponseId: String?,
        tools: List<ToolSpec>,
        toolChoice: ToolChoice,
        parallelToolCalls: Boolean,
        reasoning: Reasoning,
        include: Set<ResponseInclude>,
        serviceTier: ServiceTier,
        promptCacheKey: String?,
        text: TextControls,
        installationId: String?,
        sessionId: String?,
        threadId: String?,
        turnId: String?,
        windowId: String?,
        threadSource: String?,
        turnTrigger: String?,
        turnState: String?,
        onResponseHeaders: suspend (OpenAiResponseHeaders) -> Unit,
        target: ProviderTarget,
    ): Flow<ResponsesStreamEvent> {
        requests += RecordedCodexResponse(
            ResponsesApiRequest(
                model = model,
                input = input,
                instructions = instructions,
                store = store,
                previousResponseId = previousResponseId,
                tools = tools,
                toolChoice = toolChoice,
                parallelToolCalls = parallelToolCalls,
                reasoning = reasoning,
                include = include,
                serviceTier = serviceTier,
                promptCacheKey = promptCacheKey,
                text = text,
            ),
        )
        return delegate.createResponse(
            model = model,
            input = input,
            instructions = instructions,
            store = store,
            previousResponseId = previousResponseId,
            tools = tools,
            toolChoice = toolChoice,
            parallelToolCalls = parallelToolCalls,
            reasoning = reasoning,
            include = include,
            serviceTier = serviceTier,
            promptCacheKey = promptCacheKey,
            text = text,
            installationId = installationId,
            sessionId = sessionId,
            threadId = threadId,
            turnId = turnId,
            windowId = windowId,
            threadSource = threadSource,
            turnTrigger = turnTrigger,
            turnState = turnState,
            onResponseHeaders = onResponseHeaders,
            target = target,
        )
    }

    override suspend fun createRemoteCompactionV2Response(
        request: ResponsesApiRequest,
        target: ProviderTarget,
    ): RemoteCompactionV2Response {
        remoteCompactionV2Requests += RecordedCodexResponse(request)
        return delegate.createRemoteCompactionV2Response(request, target)
    }
}

private data class RecordedCodexResponse(
    val request: ResponsesApiRequest,
)

private fun integrationRuntime(
    storage: InMemoryKodexAgentStorage,
    turnStore: InMemoryTurnStore,
    client: OpenAiClient,
    modelCatalog: OpenAiModelCatalogStore,
    enableMedia: Boolean = false,
): AgentRuntime =
    buildMasterAgentRuntime(
        storage = storage,
        dependencies = KodexAgentDependencies(
            providerResolver = { id -> ProviderExecutionTarget(id, kodexTarget(), ResponsesCompactionMode.RemoteV2) },
            client = client,
            modelCatalog = modelCatalog,
            contextSettings = TestAgentContextSettings,
            toolSetFactory = { agentStorage, _, _ ->
                val tools = if (!enableMedia) emptyList() else listOf(typedTool(ReadMediaTools.spec, { it as? PendingReadMedia }) { pending ->
                    val root = agentStorage.getSettingsAt(agentStorage.latestIndex()).cwd.path
                    val image = SystemCoroutineFileSystem.readPromptImage(
                        Path(root, pending.arguments.path), PromptImageMode.ResizeToFit, HostPromptImageTransformer,
                    )
                    StableReadMedia(
                        pending.callId, pending.itemId, pending.arguments,
                        StableReadMediaResult.Success(ReadMediaToolOutput(image.toDataUrl(), MediaDetail.High)),
                    )
                })
                tools to IntegrationFixtureExecClient
            },
        ),
        turnStore = turnStore,
    )

private object IntegrationFixtureExecClient : SpawnTerminalClient {
    override val activeSessions = MutableStateFlow<Map<EnvironmentTerminalRef, SpawnTerminalProcessSession>>(emptyMap())

    override suspend fun spawnTerminal(
        arguments: SpawnTerminalArguments,
        terminalId: EnvironmentTerminalRef,
        dispatchTicket: String,
    ): SpawnTerminalStart =
        throw SpawnTerminalToolException("The integration fixture provides only media reading.")

    override fun close(): Unit = Unit
}

private suspend fun OpenAiClient.collectResponseProbe(input: List<ResponseItem>): List<ResponsesStreamEvent> =
    createResponse(
        model = testOpenAiModel(),
        input = input,
        store = false,
        target = kodexTarget(),
    ).toList()

internal suspend fun realOpenAiClient(): RealOpenAiClient =
    RealOpenAiClient()

private fun List<ResponsesStreamEvent>.completedResponseOrFail(probeName: String): Response {
    filterIsInstance<ResponsesStreamEvent.Failed>().firstOrNull()?.let { event ->
        fail("$probeName failed: ${event.response.error?.message ?: event.response}")
    }
    filterIsInstance<ResponsesStreamEvent.Incomplete>().firstOrNull()?.let { event ->
        fail("$probeName was incomplete: ${event.response}")
    }
    return filterIsInstance<ResponsesStreamEvent.Completed>().lastOrNull()?.response
        ?: fail("$probeName did not emit response.completed. Events: $this")
}

private fun List<ResponsesStreamEvent>.assistantText(): String =
    filterIsInstance<ResponsesStreamEvent.OutputItemDone>()
        .mapNotNull { event -> event.item as? ResponseItem.Message }
        .filter { message -> message.role == MessageRole.Assistant }
        .joinToString(separator = "") { message -> message.text() }

private fun List<ResponsesStreamEvent>.outputItems(): List<ResponseItem> =
    filterIsInstance<ResponsesStreamEvent.OutputItemDone>()
        .map { event -> event.item }

private fun List<ResponseItem>.typeNames(): List<String> =
    map { item -> item.typeName() }

private fun ResponseItem.typeName(): String =
    when (this) {
        is ResponseItem.AdditionalTools -> "additional_tools"
        is ResponseItem.Message -> "message"
        is ResponseItem.AgentMessage -> "agent_message"
        is ResponseItem.Reasoning -> "reasoning"
        is ResponseItem.LocalShellCall -> "local_shell_call"
        is ResponseItem.FunctionCall -> "function_call"
        is ResponseItem.ClientToolSearchCall,
        is ResponseItem.ServerToolSearchCall,
            -> "tool_search_call"
        is ResponseItem.FunctionCallOutput -> "function_call_output"
        is ResponseItem.McpToolCallOutput -> "mcp_tool_call_output"
        is ResponseItem.CustomToolCall -> "custom_tool_call"
        is ResponseItem.CustomToolCallOutput -> "custom_tool_call_output"
        is ResponseItem.ClientToolSearchOutput,
        is ResponseItem.ServerToolSearchOutput,
            -> "tool_search_output"
        is ResponseItem.WebSearchCall -> "web_search_call"
        is ResponseItem.ImageGenerationCall -> "image_generation_call"
        is ResponseItem.Compaction -> "compaction"
        is ResponseItem.CompactionSummary -> "compaction_summary"
        ResponseItem.CompactionTrigger -> "compaction_trigger"
        is ResponseItem.ContextCompaction -> "context_compaction"
        ResponseItem.Other -> "other"
    }

internal fun testOpenAiModel(): OpenAiModelId = ResponsesTestModel

private val conversationAgentId = AgentId(1)

private suspend fun AgentRuntime.runControl(store: InMemoryTurnStore, control: TurnControl) {
    assertEquals(ControlAdmission.Accepted, store.enqueueControl(conversationAgentId, control))
    withContext(Dispatchers.Default) { drainControls() }
}

private suspend fun withConversationRuntime(
    storage: InMemoryKodexAgentStorage,
    client: OpenAiClient,
    enableMedia: Boolean = false,
    block: suspend (AgentRuntime, InMemoryTurnStore) -> Unit,
) = InMemoryTurnStore().use { store ->
    testModelCatalog().use { catalog ->
        block(integrationRuntime(storage, store, client, catalog, enableMedia), store)
    }
}

private suspend fun AgentRuntime.submit(store: InMemoryTurnStore, text: String) =
    runControl(store, TurnControl.Steer(UUID.randomUUID().toString(), events = listOf(
        StableUserMessage(listOf(ContentItem.InputText(text))),
    )))

private suspend fun InMemoryKodexAgentStorage.append(vararg commits: AgentCommit) {
    val frontier = currentMainTrackFrontier()
    commitIfAt(frontier.revertClock, frontier.turnClock, frontier.mainTrackIndex, commits.toList())
}

private suspend fun InMemoryKodexAgentStorage.lastAssistantMessage(): String? {
    var message: String? = null
    for ((_, event) in getCommitsIn(0..latestIndex(), AgentCommitType.IndexTypes)) {
        if (event is StableAssistantMessage) {
            message = event.text
        }
    }
    return message
}

private suspend fun InMemoryKodexAgentStorage.historyItems(): List<ResponseItem.HistoryItem> =
    getCommitsIn(0..latestIndex(), AgentCommitType.CleanEventTypes)
        .flatMap { it.commit.toResponseHistoryItems() }

private fun userMessage(text: String): ResponseItem.Message =
    ResponseItem.Message(
        role = MessageRole.User,
        content = listOf(ContentItem.InputText(text)),
    )

internal fun testModelCatalog(): OpenAiModelCatalogStore =
    CoroutineScope(SupervisorJob() + Dispatchers.Default).ownedProviderModelCatalog(
        config = ProviderCatalogConfig("test", ProviderTarget("https://example.invalid", "test-token")),
        client = mockOpenAiClient {
            fetchModelCatalog { OpenAiModelCatalogFetchResult.Success(ModelsResponse()) }
        },
    )

private fun assistantMessage(text: String): ResponseItem.Message =
    ResponseItem.Message(
        role = MessageRole.Assistant,
        content = listOf(ContentItem.OutputText(text)),
    )

private const val ReadMediaProbeFileName: String = "runtime-probe.png"
private const val ReadMediaProbeMarker: String = "READ_MEDIA_RUNTIME_COMPLETED"
private const val ReadMediaProbePngBase64: String =
    "iVBORw0KGgoAAAANSUhEUgAAAEAAAAAgCAYAAACinX6EAAAAgklEQVR4Xu3QoRHDABADQeNgY+MUkf6rcC82XxKskcASgZ/5Oz7n9TQ7HNosgEObBXBoswAObf4GuH/faP6jBXCQB9P4jxbAQR5M4z9aAAd5MI3/aAEc5ME0/qMFcJAH0/iPFsBBHkzjP1oAB3kwjf9oARzaLIBDmwVwaLMADm3qA7y8LuS12WzThwAAAABJRU5ErkJggg=="

private suspend fun createReadMediaProbeRoot(): Path {
    val root = Path(
        "build/tmp/read-media-agent-runtime-${Random.nextLong().toString().replace('-', '0')}",
    )
    SystemCoroutineFileSystem.createDirectories(root)
    SystemCoroutineFileSystem.writeBytes(
        Path(root, ReadMediaProbeFileName),
        Base64.decode(ReadMediaProbePngBase64),
    )
    return root
}

private suspend fun deleteReadMediaProbeRoot(path: Path) {
    val metadata = SystemCoroutineFileSystem.metadataOrNull(path) ?: return
    if (metadata.isDirectory) {
        for (child in SystemCoroutineFileSystem.list(path)) {
            deleteReadMediaProbeRoot(child)
        }
    }
    SystemCoroutineFileSystem.delete(path, mustExist = false)
}

private fun ResponseItem.Message.text(): String =
    content.joinToString(separator = "") { item ->
        when (item) {
            is ContentItem.InputText -> item.text
            is ContentItem.OutputText -> item.text
            is ContentItem.InputImage -> ""
        }
    }

private const val ConversationProviderId = "conversation-test-provider"
private val conversationCwd = AgentCwd("conversation-test-daemon", "/")

val openAiStoryContinuationProbeTest by testSuite {
    testFixture {
        RecordingOpenAiClient(realOpenAiClient())
    } closeWith { close() } asParameterForEach {
        test(
            "real client continues story from storage",
            testConfig = TestConfig.testScope(isEnabled = true, timeout = 180.seconds),
        ) { client ->
            val storage = InMemoryKodexAgentStorage(
                KodexAgentSettings(
                    cwd = conversationCwd,
                    runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(ConversationProviderId, testOpenAiModel())),
                ),
                conversationAgentId,
            )
            withConversationRuntime(storage, client) { runtime, store ->
                runtime.submit(store, "请用中文讲一个两句以内的微型故事，只讲故事本身。")
                val firstStory = storage.lastAssistantMessage()
                    ?: fail("Expected the first response to contain an assistant story.")
                runtime.submit(store, "请基于上一段故事继续写两句以内，不要重讲开头。")
                val continuation = storage.lastAssistantMessage()
                    ?: fail("Expected the second response to contain a continuation.")

                println("story probe first response: $firstStory")
                println("story probe continuation: $continuation")

                assertEquals(2, client.requests.size)
                assertTrue(firstStory.isNotBlank(), "Expected a non-empty first story.")
                assertTrue(continuation.isNotBlank(), "Expected a non-empty continuation.")
                assertNotEquals(firstStory, continuation, "Expected the continuation to add new text.")
                assertTrue(storage.latestIndex() >= 3, "Expected both turns to be persisted.")
                assertTrue(
                    client.requests[1].request.input.any { item ->
                        item is ResponseItem.Message &&
                            item.role == MessageRole.Assistant &&
                            item.text() == firstStory
                    },
                    "Expected the second request to include the first assistant story from storage.",
                )
            }
        }
    }
}

val openAiReadMediaToolRuntimeProbeTest by testSuite {
    testFixture {
        val client = RecordingOpenAiClient(realOpenAiClient())
        val root = try {
            createReadMediaProbeRoot()
        } catch (failure: Throwable) {
            client.close()
            throw failure
        }
        object {
            val imageRoot = root
            val openAiClient = client
        }
    } closeWith {
        try {
            openAiClient.close()
        } finally {
            deleteReadMediaProbeRoot(imageRoot)
        }
    } asContextForEach {
        test(
            "real tool runtime invokes static read_media and reads a local image",
            testConfig = TestConfig.testScope(isEnabled = true, timeout = 180.seconds),
        ) {
            val storage = InMemoryKodexAgentStorage(
                KodexAgentSettings(
                    cwd = conversationCwd.copy(path = imageRoot.toString()),
                    runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(ConversationProviderId, testOpenAiModel())),
                ),
                conversationAgentId,
            )
            withConversationRuntime(storage, openAiClient, enableMedia = true) { runtime, store ->
                runtime.submit(store,
                    "Use the available media-reading tool named `read_media` to inspect the local " +
                        "image at relative path `$ReadMediaProbeFileName`. You must read the image " +
                        "with that tool before answering. Then reply with exactly $ReadMediaProbeMarker.",
                )
                val history = storage.historyItems()
                val readMediaCall = history
                    .filterIsInstance<ResponseItem.FunctionCall>()
                    .single { call -> call.namespace == null && call.name == ReadMediaTools.Name }
                val arguments = OpenAiJsonCodec.decodeFromString(
                    ReadMediaToolArguments.serializer(),
                    readMediaCall.arguments,
                )
                assertEquals(ReadMediaProbeFileName, arguments.path)

                val output = history
                    .filterIsInstance<ResponseItem.FunctionCallOutput>()
                    .single { item -> item.callId == readMediaCall.callId }
                assertEquals(true, output.output.success)
                val body = assertIs<FunctionCallOutputBody.ContentItems>(output.output.body)
                val image = assertIs<FunctionCallOutputContentItem.InputImage>(body.items.single())
                assertTrue(image.imageUrl.startsWith("data:image/png;base64,"))
                assertEquals(ImageDetail.High, image.detail)
                assertTrue(
                    openAiClient.requests.any { request -> output in request.request.input },
                    "Expected the image output to be sent back to the model.",
                )
                assertTrue(
                    storage.lastAssistantMessage().orEmpty().contains(ReadMediaProbeMarker),
                    "Expected a final assistant response after the image tool result.",
                )
                val head = storage.currentMainTrackFrontier()
                assertEquals(AgentState.AssistantFinal, storage.getStateAt(head.revertClock, head.mainTrackIndex))
            }
        }
    }
}

val openAiForcedCompactProbeTest by testSuite {
    testFixture {
        RecordingOpenAiClient(realOpenAiClient())
    } closeWith { close() } asParameterForEach {
        test(
            "real client forced compact installs server compaction output",
            testConfig = TestConfig.testScope(isEnabled = true, timeout = 180.seconds),
        ) { client ->
            val model = testOpenAiModel()
            val storage = InMemoryKodexAgentStorage(
                KodexAgentSettings(
                    cwd = conversationCwd,
                    runner = AgentRunnerSettings.Responses(
                        providerConfig = AgentProviderConfig.Responses(ConversationProviderId, model),
                        promptCacheKey = "kodex-forced-compact-probe",
                    ),
                    instructions = "Summarize the conversation into a compact continuation context.",
                ),
                conversationAgentId,
            )
            storage.append(LlmRequestMeta.Initialization(0L))
            storage.append(
                StableUserMessage(
                    userMessage(
                        "请记住：项目代号是 Cedar，目标是把 Kotlin agent state 的上下文压缩链路跑通。",
                    ).content,
                ),
            )
            storage.append(
                StableAssistantMessage(
                    assistantMessage("已记录 Cedar 项目的目标。").content,
                ),
            )
            withConversationRuntime(storage, client) { runtime, store ->
                runtime.runControl(store, TurnControl.Compact(UUID.randomUUID().toString(), targetEpoch = null))

                assertEquals(1, client.remoteCompactionV2Requests.size)
                val request = client.remoteCompactionV2Requests.single()
                assertEquals(model, request.request.model)
                assertEquals(
                    ResponseItem.CompactionTrigger,
                    request.request.input.last(),
                    "AgentState should project the remote-compaction trigger into the wire request.",
                )
                val contextCompaction = storage.getCommitExact(storage.latestIndex(), AgentCommitType.IndexTypes)
                    .map { it.commit }.filterIsInstance<StableContextCompaction>().single()
                assertTrue(contextCompaction.encryptedContent.isNotEmpty())
            }
        }
    }
}

val openAiModelInputProjectionProbeTest by testSuite {
    testFixture { realOpenAiClient() } closeWith { close() } asParameterForEach {
        test(
            "real client accepts empty reasoning input item",
            testConfig = TestConfig.testScope(isEnabled = true, timeout = 180.seconds),
        ) { client ->
            val marker = "EMPTY_REASONING_INPUT_ACCEPTED"
            val events = client.collectResponseProbe(
                input = listOf(
                    ResponseItem.Reasoning(summary = emptyList()),
                    userMessage("Reply with exactly this marker and nothing else: $marker"),
                ),
            )
            val outputText = events.assistantText()

            println("empty reasoning input probe output: $outputText")

            events.completedResponseOrFail("empty reasoning input")
            assertTrue(
                outputText.contains(marker),
                "Expected empty reasoning input probe output to contain $marker.",
            )
        }
    }
}

val openAiCompactionItemProbeTest by testSuite {
    testFixture { realOpenAiClient() } closeWith { close() } asParameterForEach {
        test(
            "real normal response does not emit compaction item",
            testConfig = TestConfig.testScope(isEnabled = true, timeout = 180.seconds),
        ) { client ->
            val marker = "NORMAL_RESPONSE_WITHOUT_COMPACTION_ITEM"
            val events = client.collectResponseProbe(
                input = listOf(
                    userMessage("Reply with exactly this marker and nothing else: $marker"),
                ),
            )
            val outputItems = events.outputItems()

            println("normal response output item types: ${outputItems.typeNames()}")
            println("normal response output text: ${events.assistantText()}")

            events.completedResponseOrFail("normal response")
            assertTrue(
                outputItems.none { item -> item is ResponseItem.CompactionItem },
                "Normal response must not emit compaction items. Output items: $outputItems",
            )
            assertTrue(
                events.assistantText().contains(marker),
                "Expected normal response output to contain $marker.",
            )
        }
    }
}
