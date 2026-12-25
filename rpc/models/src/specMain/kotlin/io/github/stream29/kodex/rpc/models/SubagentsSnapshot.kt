package io.github.stream29.kodex.rpc.models

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import kotlinx.serialization.Serializable
import kotlin.time.Instant

@Serializable
public data class SubagentsQuery(
    public val includeCompleted: Boolean = false,
    public val completedLimit: Int = 20,
)

/** Direct children of the selected Agent and its current cwd. */
@Serializable
public data class SubagentsSnapshot(
    public val children: List<SubagentSummary>,
    public val hiddenCompletedCount: Int = 0,
    public val selectedCwd: AgentCwd? = null,
)

/** Identity, execution location, lifecycle facts and workspace of an Agent. */
@Serializable
public data class SubagentSummary(
    public val agentId: AgentId,
    public val parentAgentId: AgentId?,
    public val rootAgentId: AgentId,
    public val name: String?,
    public val cwd: AgentCwd,
    public val providerConfig: AgentProviderConfig,
    public val state: AgentStateValue,
    public val updatedAt: Instant?,
    public val online: Boolean,
    public val createdAt: Instant? = null,
    public val hasPendingAsk: Boolean = false,
) {
    public val running: Boolean get() = state is AgentStateValue.Running
    public val awaitingEvent: Boolean get() = state.awaitingEvent
    public val hasError: Boolean get() = state.hasError
}
