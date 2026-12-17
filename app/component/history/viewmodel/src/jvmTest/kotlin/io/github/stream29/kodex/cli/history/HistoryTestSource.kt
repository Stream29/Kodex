package io.github.stream29.kodex.cli.history

import io.github.stream29.kodex.agentstorage.contract.AgentHistoryQuery
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryResult
import io.github.stream29.kodex.agentstorage.contract.Continuation
import io.github.stream29.kodex.agentstorage.contract.HistoryPaging
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.WindowQuery
import io.github.stream29.kodex.agentstorage.contract.WindowView
import io.github.stream29.kodex.history.testing.historyProjection
import io.github.stream29.kodex.app.history.contract.AgentHistoryViewModel
import io.github.stream29.kodex.history.testing.HistoryTestStorage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.*

internal class HistoryTestBinding(
    val storage: HistoryTestStorage = HistoryTestStorage(),
) {
    suspend fun <T> modify(block: suspend (HistoryTestStorage) -> T): T = block(storage)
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
