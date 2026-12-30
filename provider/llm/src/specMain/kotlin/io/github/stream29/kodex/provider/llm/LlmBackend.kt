package io.github.stream29.kodex.provider.llm

import io.github.stream29.kodex.acp.backend.AcpClientConfigService
import io.github.stream29.kodex.acp.backend.AcpEnvironmentBridgeProvider
import io.github.stream29.kodex.acp.backend.AcpLocalCallClient
import io.github.stream29.kodex.agentstate.contract.GeminiExecutionTarget
import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.openai.ModelCatalogStatus
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiResponsesProtocol
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import kotlin.time.Clock

/**
 * Single unified Phase 1 / Phase 2 write gate for R6 single-window checkpoints, D5
 * `window_state`, Responses/Gemini `privateBinding` & `privateInvalidThrough`, and ACP
 * `window_state`. Keep [DEFAULT_ENABLED] `false` for Phase 1 closed-state delivery; flip this
 * single constant (or explicitly pass `writeNewFormat = true`) only after Phase 2 release gates
 * and fallback compatibility are confirmed.
 */
public object UnifiedCompactionAndSwitchFormatGate {
    public const val DEFAULT_ENABLED: Boolean = false
}

/** Creates the stateless LLM provider delegating ACP calls to Daemon via [acpCalls]. */
public expect fun createLlmProvider(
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
    writeNewFormat: Boolean = UnifiedCompactionAndSwitchFormatGate.DEFAULT_ENABLED,
): LlmProvider

/** Preserve the store's exact snapshot, including an authoritative empty catalog. */
public expect fun <S : Any> listModels(
    providerId: String,
    responsesProtocol: OpenAiResponsesProtocol?,
    extraModelIds: List<OpenAiModelId>,
    snapshot: S?,
    createSnapshot: (String, List<ModelInfo>, ModelCatalogStatus) -> S,
): S
