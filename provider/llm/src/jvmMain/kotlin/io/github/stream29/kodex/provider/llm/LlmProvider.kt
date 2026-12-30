package io.github.stream29.kodex.provider.llm

import io.github.stream29.kodex.acp.backend.AcpClientConfigService
import io.github.stream29.kodex.acp.backend.AcpEnvironmentBridgeProvider
import io.github.stream29.kodex.acp.backend.AcpLocalCallClient
import io.github.stream29.kodex.agentstate.contract.AgentContextPrefixSource
import io.github.stream29.kodex.agentstate.contract.GeminiExecutionTarget
import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import io.github.stream29.kodex.agentstate.contract.SwitchLlmResult
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentturn.contract.SwitchDecision
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.openai.CompactionPhase
import io.github.stream29.kodex.openai.CompactionReason
import io.github.stream29.kodex.openai.CompactionTrigger
import io.github.stream29.kodex.openai.ToolSpec
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.provider.llm.acp.AcpLlmProvider
import io.github.stream29.kodex.provider.llm.gemini.GeminiLlmProvider
import io.github.stream29.kodex.provider.llm.responses.ResponsesLlmProvider
import kotlin.time.Clock

public actual fun createLlmProvider(
    configService: AcpClientConfigService,
    environments: AcpEnvironmentBridgeProvider,
    acpCalls: AcpLocalCallClient,
    injectKodexSystemPrompt: Boolean,
    client: OpenAiClient,
    providerResolver: suspend (String) -> ProviderExecutionTarget?,
    geminiProviderResolver: suspend (String) -> GeminiExecutionTarget?,
    admission: ExecutionAdmission,
    clock: Clock,
    activeOwner: suspend (AgentId) -> UserContext?,
    writeNewFormat: Boolean,
): LlmProvider = BackendLlmProvider(
    client = client,
    providerResolver = providerResolver,
    geminiProviderResolver = geminiProviderResolver,
    configService = configService,
    environments = environments,
    acpCalls = acpCalls,
    activeOwner = activeOwner,
    injectKodexSystemPrompt = injectKodexSystemPrompt,
    admission = admission,
    clock = clock,
    writeNewFormat = writeNewFormat,
)

private class BackendLlmProvider(
    private val client: OpenAiClient,
    private val providerResolver: suspend (String) -> ProviderExecutionTarget?,
    private val geminiProviderResolver: suspend (String) -> GeminiExecutionTarget?,
    private val configService: AcpClientConfigService,
    private val environments: AcpEnvironmentBridgeProvider,
    private val acpCalls: AcpLocalCallClient,
    private val activeOwner: suspend (AgentId) -> UserContext?,
    private val injectKodexSystemPrompt: Boolean,
    override val admission: ExecutionAdmission,
    private val clock: Clock,
    private val writeNewFormat: Boolean = UnifiedCompactionAndSwitchFormatGate.DEFAULT_ENABLED,
) : LlmProvider {
    override suspend fun retire(agentId: AgentId) {
        acpCalls.requestTermination(agentId)
    }

    override fun openTurn(
        agentId: AgentId,
        specs: List<ToolSpec>,
        writes: RequestWrites,
        control: RequestControl,
        remote: RemoteToolWrites,
    ): LlmTurn = object : LlmTurn {
        private val responses = lazy {
            ResponsesLlmProvider(client, specs, providerResolver, clock, writeNewFormat = writeNewFormat)
        }
        private val gemini by lazy { GeminiLlmProvider(geminiProviderResolver, specs, clock, writeNewFormat = writeNewFormat) }
        private val acp by lazy {
            AcpLlmProvider(
                agentId = agentId,
                configService = configService,
                envProvider = environments,
                callClient = acpCalls,
                activeOwner = activeOwner,
                injectKodexSystemPrompt = injectKodexSystemPrompt,
                writeWindowState = writeNewFormat,
            )
        }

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
        ): ModelResponse = when (val outcome = requestLlmStep(settings, turn, prefix, workspacePrefix, continuation = null)) {
            is SamplingOutcome.Finished -> outcome.response
            is SamplingOutcome.Yield -> ModelResponse(
                if (outcome.attempted) io.github.stream29.kodex.agentstate.contract.RequestFinish.Continue
                else io.github.stream29.kodex.agentstate.contract.RequestFinish.Deferred,
                null,
            )
        }

        override suspend fun requestLlmStep(
            settings: KodexAgentSettings,
            turn: ProviderTurn,
            prefix: AgentContextPrefixSource,
            workspacePrefix: AgentContextPrefixSource,
            continuation: SamplingContinuation?,
        ): SamplingOutcome = requestLlmStep(settings, turn, prefix, workspacePrefix, continuation, budget = null)

        override suspend fun requestLlmStep(
            settings: KodexAgentSettings,
            turn: ProviderTurn,
            prefix: AgentContextPrefixSource,
            workspacePrefix: AgentContextPrefixSource,
            continuation: SamplingContinuation?,
            budget: AutoMaintenanceBudget?,
        ): SamplingOutcome {
            val request = ModelRequest(writes, control, remote)
            val before = request.currentFrontier()
            val source = if (settings.runner is AgentRunnerSettings.Acp) prefix else workspacePrefix
            return when (val outcome = protocol(settings).requestLlmStep(request, turn, source, continuation, budget)) {
                is SamplingOutcome.Finished -> {
                    val finish = outcome.response.finish
                    SamplingOutcome.Finished(ModelResponse(finish, request.confirmedBatch(before, finish)))
                }
                is SamplingOutcome.Yield -> outcome
            }
        }

        override suspend fun maintainContext(
            settings: KodexAgentSettings,
            prefix: AgentContextPrefixSource,
            workspacePrefix: AgentContextPrefixSource,
            point: AutoMaintenancePoint,
            budget: AutoMaintenanceBudget,
            incomingEvents: List<AgentCommit.Steerable>,
        ): AutoMaintenanceOutcome {
            val source = if (settings.runner is AgentRunnerSettings.Acp) prefix else workspacePrefix
            return protocol(settings).maintainContext(
                ModelRequest(writes, control, remote),
                source,
                point,
                budget,
                incomingEvents,
            )
        }

        override suspend fun abandonSampling(continuation: SamplingContinuation) {
            val request = ModelRequest(writes, control, remote)
            if (responses.isInitialized()) responses.value.abandonSampling(request, continuation)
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

        override suspend fun compactManual(
            settings: KodexAgentSettings,
            prefix: AgentContextPrefixSource,
            commandId: String,
            checkpoint: CheckpointCommit,
            interruptedPending: Boolean,
            settledPendingCommits: List<AgentCommit.CompletedTool>,
        ): ManualCompactionStepResult = protocol(settings).compactManual(
            ModelRequest(
                writes = writes,
                control = control,
                remote = remote,
                compactionCommandId = commandId,
                checkpoint = checkpoint,
                interruptedPending = interruptedPending,
                settledPendingCommits = settledPendingCommits,
            ),
            prefix,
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
            revalidateTarget: (suspend () -> Unit)?,
            decision: SwitchDecision,
        ): SwitchLlmResult {
            val result = protocol(target).reconfigure(
                ModelRequest(writes, control, remote), frontier, source, target, prefixSource,
                frozenPending, settled, resume, commandId, revalidateTarget,
                writeNewFormat = writeNewFormat,
                decision = decision,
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
