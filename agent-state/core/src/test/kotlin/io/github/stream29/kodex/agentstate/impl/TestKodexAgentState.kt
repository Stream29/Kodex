package io.github.stream29.kodex.agentstate.impl

import io.github.stream29.kodex.agentcontext.contract.AgentContextSettings
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentcontext.contract.RemoteContextDocument
import io.github.stream29.kodex.agentstate.contract.KodexAgentState as KodexAgentStateContract
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.openai.ContentItem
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
    remoteContextProvider: (suspend (agentId: AgentId, cwd: String, sources: AgentContextSourceSettings) -> List<RemoteContextDocument>?)? = null,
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
        ).also { state ->
            state.coroutineContext.job.invokeOnCompletion { store.close() }
        }
    } catch (failure: Throwable) {
        store.close()
        throw failure
    }
}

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
