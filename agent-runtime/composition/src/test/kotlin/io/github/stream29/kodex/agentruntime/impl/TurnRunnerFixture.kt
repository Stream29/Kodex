package io.github.stream29.kodex.agentruntime.impl

import io.github.stream29.kodex.agentruntime.contract.EventRouter
import io.github.stream29.kodex.agentruntime.contract.EventSelection
import io.github.stream29.kodex.agentruntime.contract.EventSelectionRequest
import io.github.stream29.kodex.agentruntime.contract.AwaitTarget
import io.github.stream29.kodex.agentsession.contract.AcpProviderFactory
import io.github.stream29.kodex.agentsession.contract.KodexAgentDependencies
import io.github.stream29.kodex.agentstate.contract.AgentLlmProvider
import io.github.stream29.kodex.agentstate.contract.ProviderHost
import io.github.stream29.kodex.agentstate.contract.ProviderTurn
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstate.contract.SwitchCodec
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRequest
import io.github.stream29.kodex.agentstate.impl.KodexAgentState
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContinuationCursor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.agentstate.test.TestAgentContextSettings
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.openai.CompactionPhase
import io.github.stream29.kodex.openai.CompactionReason
import io.github.stream29.kodex.openai.CompactionTrigger
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.ModelsResponse
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiResult
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.openai.modelcatalog.OpenAiModelCatalogStore
import io.github.stream29.kodex.openai.modelcatalog.ownedOpenAiModelCatalog
import io.github.stream29.kodex.tool.contract.Tool
import io.github.stream29.kodex.tool.unifiedexec.EnvironmentTerminalRef
import io.github.stream29.kodex.tool.unifiedexec.ExecCommandArguments
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecClient
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecOutput
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecProcessSession
import io.github.stream29.kodex.utils.shellclient.Shell
import io.github.stream29.kodex.utils.shellclient.ShellSettings
import io.github.stream29.kodex.utils.shellclient.ShellType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.io.files.Path
import kotlinx.serialization.json.JsonElement
import kotlin.time.Clock

internal val testAgent = AgentId(101)
internal val testSettings = KodexAgentSettings(
    cwd = AgentCwd("test-env", "/test"),
    runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses("test-provider", OpenAiModelId("test-model"))),
)

internal suspend fun MutableKodexAgentStorage.append(vararg commits: AgentCommit): Int {
    val at = currentMainTrackFrontier()
    return commitIfAt(at.revertClock, at.turnClock, at.mainTrackIndex, commits.toList())
}

internal fun steer(id: String) = TurnControl.Steer(id, events = listOf(
    StableUserMessage(listOf(ContentItem.InputText(id))),
))

internal fun runtimeForTest(
    storage: MutableKodexAgentStorage,
    store: TurnStore,
    router: EventRouter,
    catalog: OpenAiModelCatalogStore,
    client: OpenAiClient,
    provider: AgentLlmProvider? = null,
    tools: List<Tool> = emptyList(),
    publisher: TurnStreamPublisher? = null,
    clock: Clock = Clock.System,
    recoverInterrupted: Boolean = false,
    acpFactory: AcpProviderFactory? = null,
) = KodexAgentState(storage, { _, _ -> error("No AskUser answer expected.") }).buildMasterAgentRuntime(
    dependencies = KodexAgentDependencies(
        client = client,
        modelCatalog = catalog,
        contextSettings = TestAgentContextSettings,
        shellSettings = MutableStateFlow(object : ShellSettings {
            override val shell = Shell(ShellType.Sh, Path("/bin/sh"))
        }),
        toolSetFactory = { _, _, _ -> tools to NoopUnifiedExecClient },
        clock = clock,
        acpProviderFactory = acpFactory,
    ),
    eventRouter = router,
    turnStore = store,
    responsesProvider = provider,
    streamPublisher = publisher,
    recoverInterruptedTurns = recoverInterrupted,
)

internal suspend fun <T> CoroutineScope.fixture(
    provider: AgentLlmProvider? = null,
    storage: MutableKodexAgentStorage = InMemoryKodexAgentStorage(testSettings, testAgent),
    router: RecordingEventRouter = RecordingEventRouter(),
    nowMs: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    tools: List<Tool> = emptyList(),
    publisher: TurnStreamPublisher? = null,
    recoverInterrupted: Boolean = false,
    block: suspend (RuntimeFixture) -> T,
): T = InMemoryTurnStore(nowMs = nowMs).use { store ->
    mockOpenAiClient { listModels { OpenAiResult.Success(ModelsResponse()) } }.use { client ->
        ownedOpenAiModelCatalog(client).use { catalog ->
            val runtime = runtimeForTest(storage, store, router, catalog, client, provider, tools, publisher,
                recoverInterrupted = recoverInterrupted)
            block(RuntimeFixture(runtime, store, storage, router))
        }
    }
}

internal data class RuntimeFixture(
    val runtime: io.github.stream29.kodex.agentruntime.contract.AgentRuntime,
    val store: InMemoryTurnStore,
    val storage: MutableKodexAgentStorage,
    val router: RecordingEventRouter,
)

internal class RecordingEventRouter : EventRouter {
    data class Group(val request: EventSelectionRequest, val selection: EventSelection)
    private val selections = MutableStateFlow<Map<String, Group>>(emptyMap())
    val groups get() = selections.value.values.toList()
    val emitted = mutableListOf<String>()
    var onAwait: suspend () -> Unit = {}

    override suspend fun await(request: EventSelectionRequest): EventSelection {
        onAwait()
        return synchronized(this) {
            selections.value[request.groupId]?.selection ?: EventSelection.Pending.also {
                selections.value += request.groupId to Group(request, it)
            }
        }
    }

    override fun observe(groupId: String) = selections.map { it[groupId]?.selection }

    override suspend fun emit(key: String, payload: JsonElement) = synchronized(this) {
        emitted += key
        selections.value = selections.value.mapValues { (_, group) ->
            if (group.selection == EventSelection.Pending && key in group.request.eventKeys) {
                group.copy(selection = EventSelection.Won.Event(key, payload))
            } else group
        }
    }

    override suspend fun cancelWaitersForAgent(agentId: AgentId, target: AwaitTarget?) = synchronized(this) {
        selections.value = selections.value.mapValues { (_, group) ->
            if (group.selection == EventSelection.Pending &&
                group.request.target?.agentId == agentId && (target == null || group.request.target == target)
            ) group.copy(selection = EventSelection.Cancelled) else group
        }
    }
}

internal open class ScriptedProvider(
    private val sample: suspend ProviderHost.(ProviderTurn) -> RequestFinish = { RequestFinish.Finish },
) : AgentLlmProvider {
    override val switchCodec = object : SwitchCodec {
        override suspend fun canReuseContinuation(
            source: KodexAgentSettings, continuation: ContinuationCursor, target: SwitchLlmRequest,
        ): Boolean = false

        override suspend fun validateReplay(
            window: List<AgentCommit>, target: SwitchLlmRequest, targetSettings: KodexAgentSettings,
            nativeCheckpointProviderId: String?,
        ) = null
    }

    override suspend fun requestLlm(
        host: ProviderHost, turn: ProviderTurn, prefix: suspend (KodexAgentSettings) -> List<ResponseItem.HistoryItem>,
    ) = host.sample(turn)

    override suspend fun compact(
        host: ProviderHost, turn: ProviderTurn, trigger: CompactionTrigger, reason: CompactionReason, phase: CompactionPhase,
    ): Int = error("Unexpected compaction.")

    override suspend fun completeToolCall(host: ProviderHost, completed: AgentCommit.CompletedTool): Int =
        error("Unexpected tool completion.")

    override suspend fun clearPending(
        host: ProviderHost, message: String, includeAwaits: Boolean, onCommitted: (Int) -> Unit,
    ): Int = error("Unexpected pending cleanup.")
}

private object NoopUnifiedExecClient : UnifiedExecClient {
    override val activeSessions = MutableStateFlow<Map<EnvironmentTerminalRef, UnifiedExecProcessSession>>(emptyMap())
    override suspend fun execCommand(arguments: ExecCommandArguments): UnifiedExecOutput = error("Unexpected terminal execution.")
    override fun close() = Unit
}
