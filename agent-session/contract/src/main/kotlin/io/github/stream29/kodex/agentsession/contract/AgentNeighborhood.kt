package io.github.stream29.kodex.agentsession.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import kotlin.time.Instant

/** Persisted direct neighbors of an Agent, independent of runtime residency. */
public data class AgentNeighborhood(
    public val children: List<StoredAgentSummary>,
    public val parent: StoredAgentSummary?,
    public val hiddenIdleCount: Int = 0,
    public val selected: StoredAgentSummary? = null,
)

public data class StoredAgentSummary(
    public val identity: StoredAgent,
    public val name: String?,
    public val cwd: AgentCwd,
    public val providerConfig: AgentProviderConfig,
    public val updatedAt: Instant?,
    public val createdAt: Instant? = null,
)
