package io.github.stream29.kodex.agentruntime.impl

import io.github.stream29.kodex.agentstate.contract.ResponsesCompactionMode
import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.agentruntime.composition.KodexAgentDependencies
import io.github.stream29.kodex.agentruntime.contract.AcpBridgeRegistry
import io.github.stream29.kodex.agentruntime.contract.ExecutionReconfigureHooks
import io.github.stream29.kodex.agentruntime.contract.TurnNotificationCallbacks
import io.github.stream29.kodex.agentstate.contract.AgentContextPrefixSource
import io.github.stream29.kodex.agentstate.contract.AgentLlmProvider
import io.github.stream29.kodex.agentstate.contract.ProviderHost
import io.github.stream29.kodex.agentstate.contract.ProviderTurn
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstate.contract.SwitchCodec
import io.github.stream29.kodex.agentruntime.composition.buildMasterAgentRuntime
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Continuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstate.test.TestAgentContextSettings
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.openai.CompactionPhase
import io.github.stream29.kodex.openai.CompactionReason
import io.github.stream29.kodex.openai.CompactionTrigger
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.modelcatalog.OpenAiModelCatalogStore
import io.github.stream29.kodex.tool.contract.Tool
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalClient
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalProcessSession
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalStart
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

internal val testAgent = AgentId(101)
internal val testSettings = KodexAgentSettings(
    cwd = AgentCwd("test-env", "/test"),
    runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses("test-provider", OpenAiModelId("test-model"))),
)

internal suspend fun MutableKodexAgentStorage.append(vararg commits: AgentCommit): Long {
    val at = currentMainTrackFrontier()
    return commitIfAt(at.revertClock, at.turnClock, at.mainTrackIndex, commits.toList())
}

internal fun steer(id: String) = TurnControl.Steer(id, events = listOf(
    StableUserMessage(listOf(ContentItem.InputText(id))),
))

internal val testNow = Instant.parse("2026-12-11T00:00:00Z")

internal fun pendingAwait(id: String, timeout: Long = 1, now: Instant = testNow) = PendingAwait(
    id, arguments = AwaitEventArguments(message = "Wait for mailbox input", timeoutSeconds = timeout),
    timeoutAt = now + timeout.seconds,
)

internal fun runtimeForTest(
    storage: MutableKodexAgentStorage,
    store: TurnStore,
    catalog: OpenAiModelCatalogStore,
    client: OpenAiClient,
    provider: AgentLlmProvider,
    bridges: AcpBridgeRegistry? = null,
    executionReconfigureHooks: ExecutionReconfigureHooks = ExecutionReconfigureHooks.NoOp,
    tools: List<Tool> = emptyList(),
    spawnTerminalClient: SpawnTerminalClient = NoopSpawnTerminalClient,
    turnNotificationCallbacks: TurnNotificationCallbacks? = null,
) = buildMasterAgentRuntime(
    storage = storage,
    dependencies = KodexAgentDependencies(
        providerResolver = { id -> ProviderExecutionTarget(id, ProviderTarget("https://example.invalid", "test-token"), ResponsesCompactionMode.RemoteV2) },
        client = client,
        modelCatalog = catalog,
        contextSettings = TestAgentContextSettings,
        cwdEnvironmentName = { "test" },
        loadAgentPath = { emptyList() },
        toolSetFactory = { _, _, _ -> tools to spawnTerminalClient },
    ),
    turnStore = store,
    acpBridgeRegistry = bridges,
    executionReconfigureHooks = executionReconfigureHooks,
    turnNotificationCallbacks = turnNotificationCallbacks,
    responsesProvider = provider,
)

internal open class ScriptedProvider(
    private val sample: suspend ProviderHost.(ProviderTurn) -> RequestFinish = { RequestFinish.Finish },
) : AgentLlmProvider {
    override val switchCodec = object : SwitchCodec {
        override fun canReuseContinuation(
            source: KodexAgentSettings, continuation: Continuation, target: KodexAgentSettings,
        ): Boolean = false

        override fun canReplay(window: List<AgentCommit>, target: KodexAgentSettings): Boolean = true
    }

    override suspend fun requestLlm(
        host: ProviderHost, turn: ProviderTurn, prefix: AgentContextPrefixSource,
    ) = host.sample(turn)

    override suspend fun compact(
        host: ProviderHost, prefix: AgentContextPrefixSource, trigger: CompactionTrigger, reason: CompactionReason, phase: CompactionPhase,
    ): Long = error("Unexpected compaction.")

    override suspend fun completeToolCall(host: ProviderHost, completed: AgentCommit.CompletedTool): Long =
        error("Unexpected tool completion.")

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
