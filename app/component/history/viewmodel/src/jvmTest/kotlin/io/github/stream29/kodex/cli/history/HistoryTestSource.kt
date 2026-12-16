package io.github.stream29.kodex.cli.history

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryQuery
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryResult
import io.github.stream29.kodex.agentstorage.contract.Continuation
import io.github.stream29.kodex.agentstorage.contract.HistoryPaging
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.WindowQuery
import io.github.stream29.kodex.agentstorage.contract.WindowView
import io.github.stream29.kodex.agentstorage.contract.findTurnStartCommit
import io.github.stream29.kodex.agentstorage.contract.lastStreamInvalidatingIndex
import io.github.stream29.kodex.history.testing.historyProjection
import io.github.stream29.kodex.rpc.models.AgentCoreView
import io.github.stream29.kodex.rpc.models.AgentSnapshotResult
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.app.history.contract.AgentHistoryViewModel
import io.github.stream29.kodex.history.testing.HistoryTestStorage
import io.github.stream29.kodex.openai.OpenAiModelId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.*

internal class HistoryTestBinding(
    val storage: HistoryTestStorage = HistoryTestStorage(),
) {
    suspend fun <T> modify(block: suspend (HistoryTestStorage) -> T): T = block(storage)
}

private val fixtureSettings = KodexAgentSettings(
    cwd = AgentCwd("env-test", "."),
    runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses("test-provider", OpenAiModelId("test-model"))),
)

internal fun initializedHistoryTestBinding(): HistoryTestBinding = HistoryTestBinding(HistoryTestStorage(fixtureSettings))

/** Publish A67 independently of head delivery, including recovery without a new commit. */
internal suspend fun HistoryTestStorage.publishCore() {
    val at = currentHead()
    val pending = getLastCommitsIn(0..at.headIndex, AgentCommitType.UnstableTypes, 1, at.revertClock)
        .mapNotNull { it.commit as? UnstableSnapshot }.lastOrNull()?.events.orEmpty()
    publishedCore.value = AgentSnapshotResult.Core(at, AgentCoreView(
        state = AgentStateSnapshot.UserMessage,
        settings = fixtureSettings, settingsCommitIndex = 0, previousSettingsCwd = null,
        ask = null, pending = pending, llmRequestMeta = null, latestResponseTpsSample = null,
        lastStreamInvalidatingIndex = lastStreamInvalidatingIndex(at), lastCompactionIndex = null,
        activeTurnStart = findTurnStartCommit(at.headIndex, at.revertClock)?.createdAt, updatedAt = null,
    ))
}

internal suspend fun KodexAgentStorage.olderWindow(
    before: Int, size: Int = HistoryPaging.PageSize,
): WindowView {
    val port = historyProjection()
    val query = WindowQuery.Older(port.currentHead(), before, size)
    return (port.read(AgentHistoryQuery.Window(query)) as AgentHistoryResult.Window).window
}

internal suspend fun KodexAgentStorage.newerWindow(
    after: Int, size: Int = HistoryPaging.PageSize, previousOpenMessage: Int? = null,
): WindowView {
    val port = historyProjection()
    val query = WindowQuery.Newer(port.currentHead(), after, size, previousOpenMessage, emptyList())
    return (port.read(AgentHistoryQuery.Window(query)) as AgentHistoryResult.Window).window
}

internal val Continuation.resumeIndex: Int?
    get() = when (this) {
        Continuation.Exhausted -> null
        is Continuation.MoreVisible -> cursor
        is Continuation.ScanBudgetReached -> cursor
    }

internal fun createAgentHistoryViewModel(
    agentState: HistoryTestBinding,
    ownerScope: CoroutineScope,
    runningTurn: StateFlow<Job?> = MutableStateFlow(null),
): AgentHistoryViewModel = createAgentHistoryViewModel(
    AgentHistorySource(agentState.storage.projection),
    ownerScope,
    runningTurn.map { it != null }.stateIn(ownerScope, SharingStarted.Eagerly, runningTurn.value != null),
)
