package io.github.stream29.kodex.rpc.models

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskSessionStatus
import kotlinx.serialization.Serializable
import kotlin.time.Instant

@Serializable
public data class SubagentsQuery(
    public val includeCompleted: Boolean = true,
    /** Null uses the server's default Idle page size (20). */
    public val idleLimit: Int? = null,
    /** Reads the selected Agent and its immediate parent without querying children. */
    public val metadataOnly: Boolean = false,
)

/** Direct children of the selected Agent, plus its immediate parent when it has one. */
@Serializable
public data class SubagentsSnapshot(
    public val children: List<SubagentSummary>,
    public val parent: SubagentSummary?,
    public val hiddenIdleCount: Int = 0,
    /** Metadata for the selected Agent when requested without its children. */
    public val selected: SubagentSummary? = null,
    /** Lifecycle state of the selected Agent's owning root Session. */
    public val selectedSessionLifecycle: SessionLifecycle = SessionLifecycle.Active,
)

/** Completion is independent of activity: a completed Agent can still have an active status. */
@Serializable
public data class SubagentSummary(
    public val agentId: AgentId,
    public val parentAgentId: AgentId?,
    public val rootAgentId: AgentId,
    public val name: String?,
    public val cwd: AgentCwd,
    public val providerConfig: AgentProviderConfig,
    public val status: TaskSessionStatus,
    public val running: Boolean,
    public val completionStatus: AgentCompletionOutcome?,
    public val updatedAt: Instant?,
    public val online: Boolean,
    public val createdAt: Instant? = null,
    public val hasError: Boolean = false,
) {
    public val completed: Boolean get() = completionStatus != null

    public constructor(
        agentId: AgentId, parentAgentId: AgentId?, rootAgentId: AgentId, name: String?, cwd: AgentCwd,
        providerConfig: AgentProviderConfig, status: TaskSessionStatus, running: Boolean, completed: Boolean,
        updatedAt: Instant?, online: Boolean,
    ) : this(
        agentId, parentAgentId, rootAgentId, name, cwd, providerConfig, status, running,
        AgentCompletionOutcome.Success.takeIf { completed }, updatedAt, online,
    )
}
