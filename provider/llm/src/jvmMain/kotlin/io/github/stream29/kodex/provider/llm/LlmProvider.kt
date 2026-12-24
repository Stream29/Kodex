package io.github.stream29.kodex.provider.llm

import io.github.stream29.kodex.acp.backend.AcpClientConfigService
import io.github.stream29.kodex.acp.backend.AcpEnvironmentBridgeProvider
import io.github.stream29.kodex.agentruntime.contract.AcpBridgeRegistry
import io.github.stream29.kodex.agentstate.contract.AgentContextPrefixSource
import io.github.stream29.kodex.agentstate.contract.GeminiExecutionTarget
import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import io.github.stream29.kodex.agentstate.contract.SwitchLlmResult
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.openai.CompactionPhase
import io.github.stream29.kodex.openai.CompactionReason
import io.github.stream29.kodex.openai.CompactionTrigger
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ToolSpec
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.compactionThreshold
import io.github.stream29.kodex.provider.llm.acp.AcpLlmProvider
import io.github.stream29.kodex.provider.llm.acp.DefaultAcpBridgeRegistry
import io.github.stream29.kodex.provider.llm.gemini.GeminiLlmProvider
import io.github.stream29.kodex.provider.llm.responses.ResponsesLlmProvider
import kotlin.time.Clock
import kotlinx.coroutines.CoroutineScope

public actual fun createLlmProvider(
    scope: CoroutineScope,
    configService: AcpClientConfigService,
    environments: AcpEnvironmentBridgeProvider,
    storageForAgent: suspend (AgentId) -> KodexAgentStorage,
    injectKodexSystemPrompt: Boolean,
    client: OpenAiClient,
    providerResolver: suspend (String) -> ProviderExecutionTarget?,
    geminiProviderResolver: suspend (String) -> GeminiExecutionTarget?,
    modelResolver: (String, OpenAiModelId) -> ModelInfo,
    admission: ExecutionAdmission,
    clock: Clock,
): Pair<LlmProvider, AcpBridgeRegistry> {
    val registry = DefaultAcpBridgeRegistry(scope, configService, environments, storageForAgent, injectKodexSystemPrompt)
    return BackendLlmProvider(client, providerResolver, geminiProviderResolver, modelResolver, registry, admission, clock) to registry
}

private class BackendLlmProvider(
    private val client: OpenAiClient,
    private val providerResolver: suspend (String) -> ProviderExecutionTarget?,
    private val geminiProviderResolver: suspend (String) -> GeminiExecutionTarget?,
    private val modelResolver: (String, OpenAiModelId) -> ModelInfo,
    private val registry: DefaultAcpBridgeRegistry,
    override val admission: ExecutionAdmission,
    private val clock: Clock,
) : LlmProvider {
    override suspend fun retire(agentId: AgentId) = registry.closeAgent(agentId)

    override fun openTurn(
        agentId: AgentId,
        specs: List<ToolSpec>,
        readAcpHistoryBound: (suspend (AgentId, MainTrackFrontier) -> Long)?,
        writes: RequestWrites,
        control: RequestControl,
        remote: RemoteToolWrites,
    ): LlmTurn = object : LlmTurn {
        private val responses = lazy {
            ResponsesLlmProvider(client, specs, providerResolver, { config, sessionLimit ->
                modelResolver(config.providerId, config.model).compactionThreshold(sessionLimit)
            }, clock)
        }
        private val gemini by lazy { GeminiLlmProvider(geminiProviderResolver, specs, clock) }
        private val acp by lazy { AcpLlmProvider(agentId, registry, readAcpHistoryBound) }

        private fun protocol(settings: KodexAgentSettings): LlmProtocol = when (settings.runner) {
            is AgentRunnerSettings.Responses -> responses.value
            is AgentRunnerSettings.Gemini -> gemini
            is AgentRunnerSettings.Acp -> acp
        }

        override suspend fun beforeConsumeSteer(settings: KodexAgentSettings, controlsVersion: Long) =
            protocol(settings).beforeConsumeSteer(ModelRequest(writes, control, remote), settings, controlsVersion)

        override suspend fun requestLlm(
            settings: KodexAgentSettings,
            turn: ProviderTurn,
            prefix: AgentContextPrefixSource,
            workspacePrefix: AgentContextPrefixSource,
        ): ModelResponse {
            val request = ModelRequest(writes, control, remote)
            val before = request.currentFrontier()
            val source = if (settings.runner is AgentRunnerSettings.Acp) prefix else workspacePrefix
            val finish = protocol(settings).requestLlm(request, turn, source)
            return ModelResponse(finish, request.confirmedBatch(before, finish))
        }

        override suspend fun compact(
            settings: KodexAgentSettings,
            prefix: AgentContextPrefixSource,
            commandId: String,
            checkpoint: CheckpointCommit,
        ): Long = protocol(settings).compact(
            ModelRequest(writes, control, remote, commandId, checkpoint), prefix,
            CompactionTrigger.Manual, CompactionReason.UserRequested, CompactionPhase.StandaloneTurn,
        )

        override suspend fun reconfigure(
            frontier: MainTrackFrontier,
            source: KodexAgentSettings,
            target: KodexAgentSettings,
            prefixSource: AgentContextPrefixSource,
            frozenPending: List<PendingRecord>,
            settled: List<AgentCommit.CompletedTool>,
            resume: Boolean,
            commandId: String,
        ): SwitchLlmResult {
            val result = protocol(target).reconfigure(
                ModelRequest(writes, control, remote), frontier, source, target, prefixSource,
                frozenPending, settled, resume, commandId,
            )
            if (result is SwitchLlmResult.Applied && result.commitIndex > frontier.mainTrackIndex) reset()
            return result
        }

        override fun reset() {
            if (responses.isInitialized()) responses.value.resetTurnSession()
        }

        override fun close() {
            if (responses.isInitialized()) responses.value.close()
        }
    }
}
