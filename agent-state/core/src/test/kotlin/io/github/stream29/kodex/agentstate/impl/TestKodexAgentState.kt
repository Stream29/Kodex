package io.github.stream29.kodex.agentstate.impl

import io.github.stream29.kodex.agentcontext.contract.AgentContextSettings
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentcontext.contract.RemoteContextScan
import io.github.stream29.kodex.agentstate.contract.KodexAgentState as KodexAgentStateContract
import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.utils.shellclient.Shell
import io.github.stream29.kodex.utils.shellclient.ShellType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.job
import kotlinx.io.files.Path
import kotlin.time.Clock

internal suspend fun CoroutineScope.KodexAgentState(
    client: OpenAiClient,
    storage: MutableKodexAgentStorage,
    contextSettings: StateFlow<AgentContextSettings> = TestAgentContextSettings,
    clock: Clock = Clock.System,
    remoteContextProvider: (suspend (agentId: AgentId, cwd: String, sources: AgentContextSourceSettings) -> RemoteContextScan?)? = null,
    providerResolver: (suspend (providerId: String?) -> ProviderExecutionTarget?)? = null,
): KodexAgentStateContract {
    val store = InMemoryTurnStore()
    return try {
        KodexAgentState(
            client = client,
            storage = storage,
            contextSettings = contextSettings,
            turnStore = store,
            clock = clock,
            remoteContextProvider = remoteContextProvider,
            providerResolver = providerResolver,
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
    cwd: AgentCwd = AgentCwd("test-env", "."),
    name: String = "",
    autoCompactionTokenLimit: Long? = null,
    runner: AgentRunnerSettings.Responses = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = model)),
): KodexAgentSettings = KodexAgentSettings(
    cwd = cwd,
    name = name,
    runner = runner,
    autoCompactionTokenLimit = autoCompactionTokenLimit,
)

internal fun KodexAgentSettings.withResponses(
    transform: AgentRunnerSettings.Responses.() -> AgentRunnerSettings.Responses,
): KodexAgentSettings {
    val current = runner as AgentRunnerSettings.Responses
    return copy(runner = current.transform())
}

internal val KodexAgentSettings.responsesRunner: AgentRunnerSettings.Responses
    get() = runner as AgentRunnerSettings.Responses

internal val TestAgentContextSettings: StateFlow<AgentContextSettings> =
    MutableStateFlow(
        object : AgentContextSettings {
            override val agentsHome: Path = Path(".")
            override val kodexHome: Path = Path(".")
            override val codexHome: Path = Path(".")
            override val shell: Shell = Shell(ShellType.Sh, Path("sh"))
            override val sources: AgentContextSourceSettings = AgentContextSourceSettings()
        },
    )

internal suspend fun KodexAgentStateContract.appendUserMessage(content: List<ContentItem>): Int {
    steer(listOf(StableUserMessage(content)))
    consumeSteer()
    return latestIndex.value
}
