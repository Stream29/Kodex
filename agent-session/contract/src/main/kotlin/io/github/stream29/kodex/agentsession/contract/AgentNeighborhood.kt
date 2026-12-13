package io.github.stream29.kodex.agentsession.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ExecutionFrontierKind
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import kotlin.time.Instant

/** Persisted direct neighbors of an Agent, independent of runtime residency. */
public data class AgentNeighborhood(
    public val children: List<StoredAgentSummary>,
    public val parent: StoredAgentSummary?,
    public val hiddenIdleCount: Int = 0,
    public val selected: StoredAgentSummary? = null,
    public val selectedSessionLifecycle: SessionLifecycle = SessionLifecycle.Active,
)

public data class StoredAgentSummary(
    public val identity: StoredAgent,
    public val name: String?,
    public val cwd: AgentCwd,
    public val providerConfig: AgentProviderConfig,
    public val updatedAt: Instant?,
    public val createdAt: Instant? = null,
    public val frontierKind: ExecutionFrontierKind = ExecutionFrontierKind.Empty,
    public val hasPendingAsk: Boolean = false,
) {
    public val hasError: Boolean get() = frontierKind.isError
    public val awaitingEvent: Boolean get() = frontierKind.isAwaitPending
}
