package io.github.stream29.kodex.agentsession.contract

import io.github.stream29.kodex.agentcontext.contract.AgentContextSettings
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentcontext.contract.RemoteContextScan
import io.github.stream29.kodex.agentruntime.contract.AcpTurnDriver
import io.github.stream29.kodex.agentstate.contract.KodexAgentState
import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ToolSpec
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.modelcatalog.OpenAiModelCatalogStore
import io.github.stream29.kodex.tool.contract.Tool
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecClient
import io.github.stream29.kodex.utils.shellclient.ShellSettings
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
    public val shellSettings: StateFlow<ShellSettings>,
    public val clock: Clock = Clock.System,
    public val turnStore: TurnStore? = null,
    public val toolSetFactory: ((state: KodexAgentState, dependencies: KodexAgentDependencies, invocationId: String, environmentId: String) -> Pair<List<Tool>, UnifiedExecClient>?)? = null,
    public val acpDriverFactory: ((state: KodexAgentState, dependencies: KodexAgentDependencies) -> AcpTurnDriver?)? = null,
    public val remoteContextProvider: (suspend (agentId: AgentId, environmentId: String, cwd: String, sources: AgentContextSourceSettings) -> RemoteContextScan?)? = null,
    public val additionalToolSpecs: List<ToolSpec> = emptyList(),
    public val registeredEnvironmentNames: () -> Map<String, String> = { emptyMap() },
    public val providerResolver: (suspend (providerId: String?) -> ProviderExecutionTarget?)? = null,
    public val modelResolver: ((providerId: String?, model: OpenAiModelId) -> ModelInfo)? = null,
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
