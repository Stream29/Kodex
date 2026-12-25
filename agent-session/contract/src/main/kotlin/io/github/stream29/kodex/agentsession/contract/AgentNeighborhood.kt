package io.github.stream29.kodex.agentsession.contract

import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import kotlin.time.Instant

/** Persisted direct neighbors of an Agent, independent of runtime residency. */
public data class AgentNeighborhood(
    public val children: List<StoredAgentSummary>,
    public val parent: StoredAgentSummary?,
    public val hiddenCompletedCount: Int = 0,
    public val selectedCwd: AgentCwd? = null,
    public val selected: StoredAgentSummary? = null,
    /** Lifecycle state of the selected Agent when it is a root Session, or `null` for subagents. */
    public val selectedSessionLifecycle: SessionLifecycle? = null,
) {
    init {
        require(selectedSessionLifecycle == null || (parent == null && selected?.identity?.parentAgentId == null)) {
            "selectedSessionLifecycle is only populated when the selected Agent is a root Session."
        }
    }
}

public data class StoredAgentSummary(
    public val identity: StoredAgent,
    public val name: String?,
    public val cwd: AgentCwd,
    public val providerConfig: AgentProviderConfig,
    public val updatedAt: Instant?,
    public val createdAt: Instant? = null,
    public val state: AgentState,
    /**
     * Whether a pending `Snapshot.AskUser` entry exists at this summary's evaluated cut,
     * unredacted for both root Agents and subagents.
     */
    public val hasPendingAsk: Boolean = false,
) {
    public val hasError: Boolean get() = state is AgentState.Completed.Failure
    public val awaitingEvent: Boolean get() = state is AgentState.AwaitPending
}
