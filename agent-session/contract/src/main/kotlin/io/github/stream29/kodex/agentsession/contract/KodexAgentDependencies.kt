package io.github.stream29.kodex.agentsession.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd

import io.github.stream29.kodex.agentcontext.contract.AgentContextSettings
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentcontext.contract.RemoteContextScan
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
import io.github.stream29.kodex.openai.ToolSpec
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.modelcatalog.OpenAiModelCatalogStore
import io.github.stream29.kodex.tool.contract.Tool
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalClient
import kotlinx.coroutines.flow.StateFlow
import kotlin.time.Clock

/**
 * Owns the process-wide services shared by composed Agent sessions.
 *
 * Sessions and runtime composition borrow this dependency set and must not
 * close it. The application composition root closes it after every dependent
 * Session has stopped.
 */
public class KodexAgentDependencies(
    public val client: OpenAiClient,
    public val modelCatalog: OpenAiModelCatalogStore,
    public val contextSettings: StateFlow<AgentContextSettings>,
    public val clock: Clock = Clock.System,
    public val turnStore: TurnStore? = null,
    public val toolSetFactory: ((storage: KodexAgentStorage, dependencies: KodexAgentDependencies, invocationId: String) -> Pair<List<Tool>, SpawnTerminalClient>?)? = null,
    public val remoteContextProvider: (suspend (agentId: AgentId, cwd: AgentCwd, sources: AgentContextSourceSettings) -> RemoteContextScan?)? = null,
    public val additionalToolSpecs: List<ToolSpec> = emptyList(),
    public val providerResolver: (suspend (providerId: String) -> ProviderExecutionTarget?)? = null,
    /** Resolve only the supplied fields against the current provider catalog at the control safe point. */
    public val resolveResponses: (suspend (
        previous: AgentProviderConfig.Responses?,
        patch: ExecutionConfigurationIntent.RunnerPatch.ResponsesPatch,
    ) -> AgentProviderConfig.Responses?)? = null,
    public val modelResolver: ((providerId: String, model: OpenAiModelId) -> ModelInfo)? = null,
    /** Creates a resident ACP provider for a target binding, without attaching a remote session. */
    public val acpProviderFactory: AcpProviderFactory? = null,
    /** Reads the stored root-to-Agent ancestry for prompt projection. */
    public val loadAgentPath: (suspend (AgentId) -> List<Int>)? = null,
    /** Reads the current durable position of a root or child without opening its runtime. */
    public val readAgentState: (suspend (AgentId) -> AgentState?)? = null,
    /** Reads the currently available shell names for a bound environment without triggering daemon RPCs. */
    public val availableShellsProvider: (suspend (environmentId: String) -> List<String>)? = null,
    public val geminiProviderResolver: (suspend (providerId: String) -> GeminiExecutionTarget?)? = null,
) : AutoCloseable {
    /**
     * Stops higher-level consumers before closing the OpenAI client they use.
     *
     * Every close operation is attempted. The first failure remains primary and
     * later failures are attached as suppressed exceptions.
     */
    override fun close() {
        val failures = listOf<() -> Unit>(
            modelCatalog::close,
            client::close,
        )
            .map { close -> runCatching(close) }
            .filter(Result<Unit>::isFailure)
        if (failures.isEmpty()) return

        val primaryFailure = requireNotNull(failures.first().exceptionOrNull())
        failures.drop(1).forEach { failure ->
            primaryFailure.addSuppressed(requireNotNull(failure.exceptionOrNull()))
        }
        throw primaryFailure
    }
}

/** Construction seam for the composition root; execution receives only a ProviderHost. */
public fun interface AcpProviderFactory {
    public suspend fun create(
        agentId: AgentId,
        cwd: AgentCwd,
        providerConfig: AgentProviderConfig.Acp,
        dependencies: KodexAgentDependencies,
    ): AgentLlmProvider?
}
