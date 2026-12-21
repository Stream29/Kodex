package io.github.stream29.kodex.app.sessioncatalog.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.rpc.models.SubagentSummary
import io.github.stream29.kodex.rpc.models.SubagentsSnapshot
import kotlinx.coroutines.flow.StateFlow

public interface AgentSummaryStore {
    public val summaries: StateFlow<Map<AgentId, AgentSummary>>
    public fun subscribe(observer: (Map<AgentId, AgentSummary>) -> Unit): AutoCloseable
    public fun openTab(owner: Any, seed: AgentSummary): Unit
    public fun missing(owner: Any): Unit
    public fun closeTab(owner: Any): Unit
    public fun closeTabs(owners: Collection<Any>): Unit
    public fun bind(owner: Any, incarnation: Any): Unit
    public fun live(owner: Any, incarnation: Any, fields: AgentSummary): Unit
    public fun rename(id: AgentId, name: String): Unit
    public fun lifecycle(id: AgentId, lifecycle: SessionLifecycle): Unit
    public fun deleteRoot(id: AgentId): Set<AgentId>
    public fun releaseCatalog(owner: Any): Unit
    public fun beginRead(): SummaryRead
}

/** Register immediately before I/O and close in finally. A closed ticket can never publish again. */
public interface SummaryRead : AutoCloseable {
    public val startSeq: Long
    public fun commit(rows: List<AgentSummary>, catalog: Any? = null, missing: Set<AgentId> = emptySet(), retained: Set<AgentId> = emptySet()): Set<AgentId>
}

public fun SubagentSummary.summary(lifecycle: SessionLifecycle? = null): AgentSummary = AgentSummary(
    agentId, rootAgentId, Known(parentAgentId), Known(name), Known(cwd),
    lifecycle = if (parentAgentId != null || lifecycle != null) Known(lifecycle) else null,
    running = running, durablePosition = state.durablePosition, hasPendingAsk = parentAgentId == null && hasPendingAsk,
    runnerKind = providerConfig.runnerKind(), clientConfigId = Known((providerConfig as? AgentProviderConfig.Acp)?.clientConfigId),
    updatedAt = Known(updatedAt), createdAt = Known(createdAt), online = online,
)

public fun SummaryRead.subagents(owner: Any, snapshot: SubagentsSnapshot): Set<AgentId> = commit(buildList {
    snapshot.parent?.let { add(it.summary()) }
    snapshot.selected?.let { add(it.summary(snapshot.selectedSessionLifecycle)) }
    snapshot.children.forEach { add(it.summary()) }
}, owner)

public expect fun createAgentSummaryStore(): AgentSummaryStore
