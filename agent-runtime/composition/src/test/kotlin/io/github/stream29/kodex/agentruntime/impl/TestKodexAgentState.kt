package io.github.stream29.kodex.agentruntime.impl

import io.github.oshai.kotlinlogging.KLogger
import io.github.stream29.kodex.agentsession.contract.KodexAgentDependencies
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.openai.modelcatalog.OpenAiModelCatalogStore
import io.github.stream29.kodex.tool.contract.Tool
import io.github.stream29.kodex.utils.shellclient.Shell
import io.github.stream29.kodex.utils.shellclient.ShellSettings
import io.github.stream29.kodex.utils.shellclient.ShellType
import kotlinx.coroutines.flow.MutableStateFlow
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig

import io.github.stream29.kodex.agentcontext.contract.AgentContextSettings
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentcontext.contract.RemoteContextScan
import io.github.stream29.kodex.agentstate.contract.KodexAgentState as KodexAgentStateContract
import io.github.stream29.kodex.agentstate.contract.AgentLlmProvider
import io.github.stream29.kodex.agentstate.impl.KodexAgentState as ProductionKodexAgentState
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.job
import kotlinx.io.files.Path
import kotlin.time.Clock

internal suspend fun CoroutineScope.KodexAgentState(
    client: OpenAiClient,
    storage: MutableKodexAgentStorage,
    contextSettings: StateFlow<AgentContextSettings>,
    clock: Clock = Clock.System,
    remoteContextProvider: (suspend (agentId: AgentId, cwd: String, sources: AgentContextSourceSettings) -> RemoteContextScan?)? = null,
): KodexAgentStateContract {
    val store = InMemoryTurnStore()
    return try {
        ProductionKodexAgentState(
            client = client,
            storage = storage,
            contextSettings = contextSettings,
            turnStore = store,
            clock = clock,
            remoteContextProvider = remoteContextProvider,
        ).also { state ->
            state.coroutineContext.job.invokeOnCompletion { store.close() }
        }
    } catch (failure: Throwable) {
        store.close()
        throw failure
    }
}

internal fun testResponsesSettings(
    model: OpenAiModelId = OpenAiModelId("test-model"),
    environmentId: String = "test-env",
    cwd: String = ".",
    autoCompactionTokenLimit: Long? = null,
): KodexAgentSettings = KodexAgentSettings(
    cwd = AgentCwd(environmentId, cwd),
    runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = model)),
    autoCompactionTokenLimit = autoCompactionTokenLimit,
)

internal suspend fun KodexAgentStateContract.appendUserMessage(content: List<ContentItem>): Int {
    steer(listOf(StableUserMessage(content)))
    consumeSteer()
    return latestIndex.value
}

internal fun KodexAgentStateContract.composeTestRuntime(
    modelCatalog: OpenAiModelCatalogStore,
    logger: KLogger,
    tools: List<Tool> = emptyList(),
    responsesProvider: AgentLlmProvider = LegacyResponsesProvider(this),
) = composeRuntime(
    dependencies = KodexAgentDependencies(
        client = mockOpenAiClient {},
        modelCatalog = modelCatalog,
        contextSettings = io.github.stream29.kodex.agentstate.test.TestAgentContextSettings,
        shellSettings = MutableStateFlow(object : ShellSettings {
            override val shell: Shell = Shell(ShellType.Sh, Path("/bin/sh"))
        }),
    ),
    fixedTools = KodexAgentFixedTools(tools, NoopUnifiedExecClient()),
    logger = logger,
    invocationId = "test-invocation",
    responsesProvider = responsesProvider,
)
