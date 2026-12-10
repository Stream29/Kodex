package io.github.stream29.kodex.cli.history

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.app.history.contract.AgentHistoryViewModel
import io.github.stream29.kodex.history.testing.HistoryTestStorage
import io.github.stream29.kodex.openai.OpenAiModelId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.*

internal class HistoryTestBinding(
    val storage: HistoryTestStorage = HistoryTestStorage(),
) {
    val latestIndex = storage.latestIndexFlow
    val state = MutableStateFlow(false)

    suspend fun <T> modify(block: suspend (HistoryTestStorage) -> T): T {
        state.value = true
        try {
            return block(storage)
        } finally {
            state.value = false
        }
    }
}

internal fun initializedHistoryTestBinding(): HistoryTestBinding = HistoryTestBinding(
    HistoryTestStorage(KodexAgentSettings(
        cwd = AgentCwd("env-test", "."),
        runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses("test-provider", OpenAiModelId("test-model"))),
    )),
)

internal fun createAgentHistoryViewModel(
    agentState: HistoryTestBinding,
    ownerScope: CoroutineScope,
    runningTurn: StateFlow<Job?> = MutableStateFlow(null),
): AgentHistoryViewModel = createAgentHistoryViewModel(
    AgentHistorySource(agentState.storage, agentState.latestIndex, agentState.state),
    ownerScope,
    runningTurn.map { it != null }.stateIn(ownerScope, SharingStarted.Eagerly, runningTurn.value != null),
)
