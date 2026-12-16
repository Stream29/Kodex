package io.github.stream29.kodex.history.testing

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryQuery
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryResult
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.readHistory
import io.github.stream29.kodex.cli.history.HistoryProjectionPort
import io.github.stream29.kodex.rpc.models.AgentSnapshotResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** A68 uses the same read kernel and generation checks as the server. */
internal class InMemoryHistoryProjectionPort(
    private val storage: KodexAgentStorage,
    override val head: StateFlow<TimelineHead>,
    override val initialWindow: AgentHistoryResult.Window? = null,
    override val publishedCore: StateFlow<AgentSnapshotResult?> = MutableStateFlow(null),
) : HistoryProjectionPort {
    override val agentId: AgentId = storage.agentId ?: AgentId(1)

    override suspend fun read(query: AgentHistoryQuery): AgentHistoryResult =
        storage.readHistory(query, currentHead())
}

internal suspend fun KodexAgentStorage.historyProjection(): InMemoryHistoryProjectionPort =
    InMemoryHistoryProjectionPort(this, MutableStateFlow(currentHead()))
