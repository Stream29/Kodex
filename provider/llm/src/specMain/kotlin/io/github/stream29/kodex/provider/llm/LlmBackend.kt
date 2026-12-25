package io.github.stream29.kodex.provider.llm

import io.github.stream29.kodex.acp.backend.AcpClientConfigService
import io.github.stream29.kodex.acp.backend.AcpEnvironmentBridgeProvider
import io.github.stream29.kodex.agentruntime.contract.AcpBridgeRegistry
import io.github.stream29.kodex.agentstate.contract.GeminiExecutionTarget
import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.openai.ModelCatalogStatus
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiResponsesProtocol
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import kotlin.time.Clock
import kotlinx.coroutines.CoroutineScope

/** The cloud owner retains the registry; the runtime receives only the provider. */
public expect fun createLlmProvider(
    scope: CoroutineScope,
    configService: AcpClientConfigService,
    environments: AcpEnvironmentBridgeProvider,
    storageForAgent: suspend (AgentId) -> KodexAgentStorage,
    injectKodexSystemPrompt: Boolean,
    client: OpenAiClient,
    providerResolver: suspend (String) -> ProviderExecutionTarget?,
    geminiProviderResolver: suspend (String) -> GeminiExecutionTarget?,
    admission: ExecutionAdmission,
    clock: Clock,
    activeOwner: suspend (AgentId) -> UserContext?,
): Pair<LlmProvider, AcpBridgeRegistry>

/** Preserve the store's exact snapshot, including an authoritative empty catalog. */
public expect fun <S : Any> listModels(
    providerId: String,
    responsesProtocol: OpenAiResponsesProtocol?,
    extraModelIds: List<OpenAiModelId>,
    snapshot: S?,
    createSnapshot: (String, List<ModelInfo>, ModelCatalogStatus) -> S,
): S
