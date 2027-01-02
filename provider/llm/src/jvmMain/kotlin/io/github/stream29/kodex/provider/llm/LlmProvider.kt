package io.github.stream29.kodex.provider.llm

import io.github.stream29.kodex.acp.backend.AcpClientConfigService
import io.github.stream29.kodex.acp.backend.AcpEnvironmentBridgeProvider
import io.github.stream29.kodex.acp.backend.AcpLocalCallClient
import io.github.stream29.kodex.agentstate.contract.GeminiExecutionTarget
import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSource
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.contract.AcpNativeAskDispatchFence
import io.github.stream29.kodex.agentstorage.contract.AcpQuestionObligations
import io.github.stream29.kodex.agentstorage.contract.AcpSessionCursor
import io.github.stream29.kodex.agentstorage.contract.AskUserCreation
import io.github.stream29.kodex.agentstorage.contract.ExecutionBoundary
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.openai.ToolSpec
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.provider.llm.acp.AcpEnvironmentWaitResult
import io.github.stream29.kodex.provider.llm.acp.AcpLlmProvider
import io.github.stream29.kodex.provider.llm.acp.AcpNativeAskPort
import io.github.stream29.kodex.provider.llm.acp.AcpNativeCompactResult
import io.github.stream29.kodex.provider.llm.acp.AcpTurnPreemptionSignals
import io.github.stream29.kodex.provider.llm.acp.awaitAcpEnvironmentOnline as awaitAcpEnvOnline
import io.github.stream29.kodex.provider.llm.gemini.GeminiLlmProvider
import io.github.stream29.kodex.provider.llm.responses.ResponsesLlmProvider
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import kotlinx.coroutines.flow.Flow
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
) : LlmProvider {
    override suspend fun retire(agentId: AgentId) {
        acpCalls.requestTermination(agentId)
    }

    override fun windowPlanner(specs: List<ToolSpec>): LlmWindowPlanner = createWindowPlanner(
        toolSpecs = specs,
        providerResolver = providerResolver,
        geminiProviderResolver = geminiProviderResolver,
        injectKodexSystemPrompt = injectKodexSystemPrompt,
    )

    override suspend fun awaitAcpEnvironmentOnline(
        agentId: AgentId,
        settings: KodexAgentSettings,
        verifyAuthority: suspend () -> Unit,
        currentControlsVersion: suspend () -> Long,
        observeControlsVersion: () -> Flow<Long>,
        baselineControlsVersion: Long?,
        observeDirectoryChanges: () -> Flow<Unit>,
    ): Boolean = awaitAcpEnvOnline(
        agentId = agentId,
        settings = settings,
        configService = configService,
        envProvider = environments,
        activeOwner = activeOwner,
        verifyAuthority = verifyAuthority,
        currentControlsVersion = currentControlsVersion,
        observeControlsVersion = observeControlsVersion,
        baselineControlsVersion = baselineControlsVersion,
        observeDirectoryChanges = observeDirectoryChanges,
    ) == AcpEnvironmentWaitResult.AlreadyOnline

    override fun openTurn(
        agentId: AgentId,
        specs: List<ToolSpec>,
        authority: ProviderAuthority,
    ): LlmTurn = object : LlmTurn {
        private val responses = lazy {
            ResponsesLlmProvider(
                client = client,
                toolSpecs = specs,
                providerResolver = providerResolver,
                clock = clock,
                agentId = agentId,
                authority = authority,
            )
        }
        private val gemini = lazy {
            GeminiLlmProvider(
                agentId = agentId,
                toolSpecs = specs,
                authority = authority,
                resolveTarget = geminiProviderResolver,
                clock = clock,
            )
        }
        private val acpNativeAskPort = object : AcpNativeAskPort {
            override suspend fun inspectObligations(expected: ExecutionBoundary?, cursor: AcpSessionCursor): AcpQuestionObligations =
                authority.inspectAcpQuestions(expected, cursor)
            override suspend fun createNativeAsk(
                questions: RequestUserInputArgs,
                source: AskUserSource.AcpNative,
                fence: AcpNativeAskDispatchFence,
            ): AskUserCreation = authority.createAcpNativeAsk(questions, source, fence)
            override suspend fun withdrawPendingNativeAsks(fence: AcpNativeAskDispatchFence): Boolean =
                authority.withdrawPendingAcpNativeAsks(fence)
        }
        private val acpPreemption = object : AcpTurnPreemptionSignals {
            override fun observePreemptingControls(): Flow<Unit> = authority.observePreemptingControls()
            override suspend fun hasValidPreemptingControl(): Boolean = authority.hasValidPreemptingControl()
            override suspend fun holdsTurnLease(): Boolean = authority.holdsTurnLease()
        }
        private val acp = lazy {
            AcpLlmProvider(
                agentId = agentId,
                authority = authority,
                nativeAskPort = acpNativeAskPort,
                configService = configService,
                envProvider = environments,
                callClient = acpCalls,
                activeOwner = activeOwner,
                preemption = acpPreemption,
                injectKodexSystemPrompt = injectKodexSystemPrompt,
            )
        }

        private fun driver(settings: KodexAgentSettings): LlmTurn = when (settings.runner) {
            is AgentRunnerSettings.Responses -> responses.value
            is AgentRunnerSettings.Gemini -> gemini.value
            is AgentRunnerSettings.Acp -> acp.value
        }

        override suspend fun price(input: ModelInput): WindowPrice = driver(input.settings).price(input)

        override suspend fun sampleOnce(input: ModelInput, preview: ProviderStreamSink): SampleGroup =
            driver(input.settings).sampleOnce(input, preview)

        override suspend fun compactOnce(input: ModelInput, commandId: String?): CompactionPoint.Artifact? =
            driver(input.settings).compactOnce(input, commandId)

        override suspend fun compactWindowOnce(input: ModelInput, commandId: String?): CompactionPoint? =
            driver(input.settings).compactWindowOnce(input, commandId)

        override suspend fun compactNativeAcpOnce(input: ModelInput, commandId: String): NativeAcpCompactionResult {
            if (input.settings.runner !is AgentRunnerSettings.Acp) return NativeAcpCompactionResult.Unsupported
            return when (val outcome = acp.value.compactNativeOnce(input, commandId)) {
                is AcpNativeCompactResult.RetainedCursor -> NativeAcpCompactionResult.RetainedCursor(
                    cursor = outcome.cursor,
                    usageTokens = outcome.usage?.used,
                )
                AcpNativeCompactResult.Unsupported -> NativeAcpCompactionResult.Unsupported
                AcpNativeCompactResult.NotAttempted -> NativeAcpCompactionResult.NotAttempted
                AcpNativeCompactResult.Unconfirmed -> NativeAcpCompactionResult.Unconfirmed
            }
        }

        override fun close() {
            if (responses.isInitialized()) responses.value.close()
            if (gemini.isInitialized()) gemini.value.close()
            if (acp.isInitialized()) acp.value.close()
        }
    }
}
