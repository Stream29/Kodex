package io.github.stream29.kodex.agentruntime.impl

import io.github.stream29.kodex.agentstate.contract.ResponsesCompactionMode
import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.modelcatalog.ProviderCatalogConfig
import io.github.stream29.kodex.openai.client.contract.OpenAiModelCatalogFetchResult
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentcontext.contract.RemoteContextScan
import io.github.stream29.kodex.agentruntime.contract.AcpBridgeRegistry
import io.github.stream29.kodex.agentruntime.contract.ExecutionReconfigureHooks
import io.github.stream29.kodex.agentruntime.contract.TurnNotificationCallbacks
import io.github.stream29.kodex.agentruntime.contract.TurnStreamSink
import io.github.stream29.kodex.agentsession.contract.AcpProviderFactory
import io.github.stream29.kodex.agentsession.contract.KodexAgentDependencies
import io.github.stream29.kodex.agentstate.contract.AgentContextPrefixSource
import io.github.stream29.kodex.agentstate.contract.AgentLlmProvider
import io.github.stream29.kodex.agentstate.contract.ProviderHost
import io.github.stream29.kodex.agentstate.contract.ProviderTurn
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstate.contract.SwitchCodec
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRequest
import io.github.stream29.kodex.agentstate.contract.SwitchReplayInput
import io.github.stream29.kodex.agentstate.contract.SwitchReplaySelection
import io.github.stream29.kodex.agentstate.impl.KodexAgentState
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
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
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.openai.CompactionPhase
import io.github.stream29.kodex.openai.CompactionReason
import io.github.stream29.kodex.openai.CompactionTrigger
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.ModelsResponse
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.openai.modelcatalog.OpenAiModelCatalogStore
import io.github.stream29.kodex.openai.modelcatalog.ownedProviderModelCatalog
import io.github.stream29.kodex.tool.contract.Tool
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalClient
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalProcessSession
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalStart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeSource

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

internal val testNow = Instant.parse("2026-12-11T00:00:00Z")

internal fun testClock(instant: () -> Instant = { testNow }): Clock = object : Clock {
    override fun now(): Instant = instant()
}

internal fun pendingAwait(id: String, timeout: Long = 1, now: Instant = testNow) = PendingAwait(
    id, arguments = AwaitEventArguments(message = "Wait for mailbox input", timeoutSeconds = timeout),
    timeoutAt = now + timeout.seconds,
)

internal fun runtimeForTest(
    storage: MutableKodexAgentStorage,
    store: TurnStore,
    catalog: OpenAiModelCatalogStore,
    client: OpenAiClient,
    provider: AgentLlmProvider? = null,
    tools: List<Tool> = emptyList(),
    publisher: TurnStreamPublisher? = null,
    clock: Clock = Clock.System,
    recoverInterrupted: Boolean = false,
    acpFactory: AcpProviderFactory? = null,
    execClient: SpawnTerminalClient = NoopSpawnTerminalClient,
    reconfigureHooks: ExecutionReconfigureHooks = ExecutionReconfigureHooks.NoOp,
    loadAgentPath: (suspend (AgentId) -> List<Int>)? = null,
    isSubagent: Boolean = false,
    readCompletionStatus: (suspend (AgentId) -> AgentCompletionOutcome?)? = null,
    acpBridgeRegistry: AcpBridgeRegistry? = null,
    streamSink: TurnStreamSink? = publisher as? TurnStreamSink,
    turnNotificationCallbacks: TurnNotificationCallbacks? = publisher as? TurnNotificationCallbacks,
    timeSource: TimeSource = TimeSource.Monotonic,
    remoteContextProvider: (suspend (AgentId, AgentCwd, AgentContextSourceSettings) -> RemoteContextScan?)? = null,
    availableShellsProvider: (suspend (String) -> List<String>)? = null,
) = KodexAgentState(storage, { _, _ -> error("No AskUser answer expected.") }).buildMasterAgentRuntime(
    dependencies = KodexAgentDependencies(
        providerResolver = { id -> ProviderExecutionTarget(id, ProviderTarget("https://example.invalid", "test-token"), ResponsesCompactionMode.RemoteV2) },
        client = client,
        modelCatalog = catalog,
        contextSettings = TestAgentContextSettings,
        toolSetFactory = { _, _, _ -> tools to execClient },
        remoteContextProvider = remoteContextProvider,
        clock = clock,
        acpProviderFactory = acpFactory,
        loadAgentPath = loadAgentPath,
        readCompletionStatus = readCompletionStatus,
        availableShellsProvider = availableShellsProvider,
    ),
    turnStore = store,
    responsesProvider = provider,
    streamPublisher = publisher,
    streamSink = streamSink,
    turnNotificationCallbacks = turnNotificationCallbacks,
    recoverInterruptedTurns = recoverInterrupted,
    executionReconfigureHooks = reconfigureHooks,
    acpBridgeRegistry = acpBridgeRegistry,
    isSubagent = isSubagent,
    timeSource = timeSource,
)

internal suspend fun <T> CoroutineScope.fixture(
    provider: AgentLlmProvider? = null,
    storage: MutableKodexAgentStorage = InMemoryKodexAgentStorage(testSettings, testAgent),
    nowMs: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    tools: List<Tool> = emptyList(),
    publisher: TurnStreamPublisher? = null,
    recoverInterrupted: Boolean = false,
    clock: Clock = Clock.System,
    execClient: SpawnTerminalClient = NoopSpawnTerminalClient,
    reconfigureHooks: ExecutionReconfigureHooks = ExecutionReconfigureHooks.NoOp,
    acpFactory: AcpProviderFactory? = null,
    onWakeup: ((AgentId) -> Unit)? = null,
    isSubagent: Boolean = false,
    readCompletionStatus: (suspend (AgentId) -> AgentCompletionOutcome?)? = null,
    acpBridgeRegistry: AcpBridgeRegistry? = null,
    leaseTtlMs: Long = 5_000L,
    streamSink: TurnStreamSink? = publisher as? TurnStreamSink,
    turnNotificationCallbacks: TurnNotificationCallbacks? = publisher as? TurnNotificationCallbacks,
    timeSource: TimeSource = TimeSource.Monotonic,
    block: suspend (RuntimeFixture) -> T,
): T = InMemoryTurnStore(leaseTtlMs = leaseTtlMs, nowMs = nowMs, onWakeup = onWakeup).use { store ->
    mockOpenAiClient { fetchModelCatalog { OpenAiModelCatalogFetchResult.Success(ModelsResponse()) } }.use { client ->
        ownedProviderModelCatalog(client, config = ProviderCatalogConfig("test", ProviderTarget("https://example.invalid", "test-token"))).use { catalog ->
            val errors = mutableListOf<TurnError>()
            val recordingStore = object : TurnStore by store {
                override suspend fun publishTurnError(agentId: AgentId, error: TurnError) {
                    errors += error
                    store.publishTurnError(agentId, error)
                }
            }
            val runtime = runtimeForTest(storage, recordingStore, catalog, client, provider, tools, publisher,
                clock = clock, recoverInterrupted = recoverInterrupted, execClient = execClient,
                reconfigureHooks = reconfigureHooks, acpFactory = acpFactory, isSubagent = isSubagent,
                readCompletionStatus = readCompletionStatus, acpBridgeRegistry = acpBridgeRegistry,
                streamSink = streamSink, turnNotificationCallbacks = turnNotificationCallbacks,
                timeSource = timeSource)
            block(RuntimeFixture(runtime, store, storage, errors))
        }
    }
}

internal data class RuntimeFixture(
    val runtime: io.github.stream29.kodex.agentruntime.contract.AgentRuntime,
    val store: InMemoryTurnStore,
    val storage: MutableKodexAgentStorage,
    val errors: List<TurnError>,
)

internal open class ScriptedProvider(
    private val sample: suspend ProviderHost.(ProviderTurn) -> RequestFinish = { RequestFinish.Finish },
) : AgentLlmProvider {
    override val switchCodec = object : SwitchCodec {
        override suspend fun canReuseContinuation(
            source: KodexAgentSettings, continuation: ContinuationCursor, target: SwitchLlmRequest,
        ): Boolean = false

        override suspend fun validateReplay(
            replay: SwitchReplayInput, target: SwitchLlmRequest, targetSettings: KodexAgentSettings,
            nativeCheckpointProviderId: String?,
        ) = SwitchReplaySelection(replay.incremental != null)
    }

    override suspend fun requestLlm(
        host: ProviderHost, turn: ProviderTurn, prefix: AgentContextPrefixSource,
    ) = host.sample(turn)

    override suspend fun compact(
        host: ProviderHost, prefix: AgentContextPrefixSource, trigger: CompactionTrigger, reason: CompactionReason, phase: CompactionPhase,
    ): Int = error("Unexpected compaction.")

    override suspend fun completeToolCall(host: ProviderHost, completed: AgentCommit.CompletedTool): Int =
        error("Unexpected tool completion.")

    override suspend fun clearPending(
        host: ProviderHost, message: String, includeAwaits: Boolean, onCommitted: (Int) -> Unit,
    ): Int = error("Unexpected pending cleanup.")
}

internal object NoopSpawnTerminalClient : SpawnTerminalClient {
    override val activeSessions = MutableStateFlow<Map<EnvironmentTerminalRef, SpawnTerminalProcessSession>>(emptyMap())
    override suspend fun spawnTerminal(
        arguments: SpawnTerminalArguments,
        terminalId: EnvironmentTerminalRef,
        dispatchTicket: String,
    ): SpawnTerminalStart = error("Unexpected terminal execution.")
    override fun close() = Unit
}
