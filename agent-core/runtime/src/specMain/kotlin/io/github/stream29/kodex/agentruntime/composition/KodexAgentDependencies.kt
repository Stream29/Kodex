package io.github.stream29.kodex.agentruntime.composition

import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd

import io.github.stream29.kodex.agentcontext.contract.AgentContextSettings
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentcontext.contract.RemoteContextDocument
import io.github.stream29.kodex.agentstate.contract.AgentLlmProvider
import io.github.stream29.kodex.agentstate.contract.GeminiExecutionTarget
import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.modelcatalog.OpenAiModelCatalogStore
import io.github.stream29.kodex.tool.contract.Tool
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalClient
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlin.time.Clock

/**
 * Capabilities supplied by the host to compose an Agent runtime.
 * The runtime borrows shared services; their application owner closes them
 * after its Sessions and Workers have stopped.
 *
 * @property modelResolver Provider-specific model lookup, or null to use [modelCatalog].
 * @property modelCatalog Standalone catalog, or null to use the built-in catalog when [modelResolver] is absent.
 */
public data class KodexAgentDependencies(
    public val client: OpenAiClient,
    public val modelCatalog: OpenAiModelCatalogStore? = null,
    public val contextSettings: StateFlow<AgentContextSettings>,
    public val clock: Clock = Clock.System,
    public val turnStore: TurnStore? = null,
    public val toolSetFactory: ((storage: KodexAgentStorage, dependencies: KodexAgentDependencies, invocationId: String) -> Pair<List<Tool>, SpawnTerminalClient>?)? = null,
    public val cwdEnvironmentName: (environmentId: String) -> String,
    /** Ancestors from root to direct parent, excluding the caller. Only roots return an empty list. */
    public val loadAgentPath: suspend (AgentId) -> List<AgentId>,
    public val remoteContextProvider: (suspend (agentId: AgentId, cwd: AgentCwd, sources: AgentContextSourceSettings) -> List<RemoteContextDocument>?)? = null,
    public val providerResolver: (suspend (providerId: String) -> ProviderExecutionTarget?)? = null,
    /** Resolve only the supplied fields against the current provider catalog at the control safe point. */
    public val resolveResponses: (suspend (
        previous: AgentProviderConfig.Responses?,
        patch: ExecutionConfigurationIntent.RunnerPatch.ResponsesPatch,
    ) -> AgentProviderConfig.Responses?)? = null,
    public val modelResolver: ((providerId: String, model: OpenAiModelId) -> ModelInfo)? = null,
    /** Creates a resident ACP provider for a target binding, without attaching a remote session. */
    public val acpProviderFactory: AcpProviderFactory? = null,
    /** Reads the current durable position of a root or child without opening its runtime. */
    public val readAgentState: (suspend (AgentId) -> AgentState?)? = null,
    /** Reads the currently available shell names for a bound environment without triggering daemon RPCs. */
    public val availableShellsProvider: (suspend (environmentId: String) -> List<String>)? = null,
    public val readAcpHistoryBound: (suspend (AgentId, MainTrackFrontier) -> Long)? = null,
    public val geminiProviderResolver: (suspend (providerId: String) -> GeminiExecutionTarget?)? = null,
    public val workspaceMount: (() -> WorkspaceMount?)? = null,
)

/** Host-provided mounted workspace used by the runtime to observe and scan remote environments. */
public interface WorkspaceMount {
    public val channelIdentity: Any
    public val accepting: Boolean
    public fun changes(environmentId: String): Flow<Unit>
    public suspend fun lookup(environmentId: String): WorkspaceOwner?
    public suspend fun scan(
        agentId: AgentId,
        cwd: AgentCwd,
        sources: AgentContextSourceSettings,
        expectedGeneration: Long?,
    ): WorkspaceScan
}

/**
 * The current owner of a registered environment. A registered but offline environment has a null
 * [generation]; unknown and revoked environments are absent.
 */
public data class WorkspaceOwner(
    public val generation: Long?,
    public val displayName: String?,
)

/**
 * Result of a workspace scan. [documents] is null when the scan degraded, including a disconnect
 * with unknown outcome; [offlineBeforeDispatch] marks the explicit unsent offline outcome.
 */
public data class WorkspaceScan(
    public val documents: List<RemoteContextDocument>?,
    public val offlineBeforeDispatch: Boolean = false,
)

/** Construction seam for the composition root; execution receives only a ProviderHost. */
public fun interface AcpProviderFactory {
    public suspend fun create(
        agentId: AgentId,
        cwd: AgentCwd,
        providerConfig: AgentProviderConfig.Acp,
        dependencies: KodexAgentDependencies,
    ): AgentLlmProvider?
}
