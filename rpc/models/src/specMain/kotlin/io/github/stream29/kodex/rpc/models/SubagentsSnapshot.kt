package io.github.stream29.kodex.rpc.models

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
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
)

/** Direct children of the selected Agent, plus its immediate parent when it has one. */
@Serializable
public data class SubagentsSnapshot(
    public val children: List<SubagentSummary>,
    public val parent: SubagentSummary?,
    public val hiddenIdleCount: Int = 0,
    /** Metadata for the selected Agent when requested without its children. */
    public val selected: SubagentSummary? = null,
    /** Lifecycle state of the selected Agent when it is a root Session, or `null` for subagents. */
    public val selectedSessionLifecycle: SessionLifecycle? = null,
) {
    init {
        require(selectedSessionLifecycle == null || (parent == null && selected?.parentAgentId == null)) {
            "selectedSessionLifecycle is only populated when the selected Agent is a root Session."
        }
    }
}

/** The selected Agent, its parent and its children share the same execution model. */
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

    /** First matching status bucket in priority order, derived strictly from independent activity facts. */
    public val status: TaskSessionStatus
        get() = TaskSessionStatus.fromFacts(
            hasPendingAsk = hasPendingAsk,
            running = running,
            awaitingEvent = awaitingEvent,
            hasError = hasError,
        )
}
