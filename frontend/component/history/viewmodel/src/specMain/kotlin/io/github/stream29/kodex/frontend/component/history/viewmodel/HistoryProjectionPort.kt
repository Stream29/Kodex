package io.github.stream29.kodex.frontend.component.history.viewmodel

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryQuery
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryResult
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.rpc.models.AgentSnapshotResult
import kotlinx.coroutines.flow.StateFlow

/** One binding's observed head, Open seed and independently advancing core and history projections. */
public interface HistoryProjectionPort {
    public val agentId: AgentId
    public val head: StateFlow<TimelineHead>
    public fun currentHead(): TimelineHead = head.value
    public val initialWindow: AgentHistoryResult.Window?
    public val publishedCore: StateFlow<AgentSnapshotResult?>
    public suspend fun read(query: AgentHistoryQuery): AgentHistoryResult
    public fun onOlderResultSettled(result: AgentHistoryResult, accepted: Boolean): Unit = Unit
}
