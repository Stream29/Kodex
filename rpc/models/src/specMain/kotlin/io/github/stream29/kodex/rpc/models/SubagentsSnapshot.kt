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
    /** Lifecycle state of the selected Agent when it is a root Session, or `null` for subagents. */
    public val selectedSessionLifecycle: SessionLifecycle? = null,
) {
    init {
        require(selectedSessionLifecycle == null || (parent == null && selected?.parentAgentId == null)) {
            "selectedSessionLifecycle is only populated when the selected Agent is a root Session."
        }
    }
}

/**
 * Summary of one Agent in a neighborhood snapshot (`children`, `parent`, or `selected`).
 *
 * Completion applies exclusively to subagents (`parentAgentId != null`); root entries always carry
 * `completionStatus = null`. Activity facts ([hasPendingAsk], [running], [awaitingEvent], [hasError])
 * are orthogonal to [completionStatus], and [status] is deterministically derived from them.
 */
@Serializable
public data class SubagentSummary(
    public val agentId: AgentId,
    public val parentAgentId: AgentId?,
    public val rootAgentId: AgentId,
    public val name: String?,
    public val cwd: AgentCwd,
    public val providerConfig: AgentProviderConfig,
    public val running: Boolean,
    public val completionStatus: AgentCompletionOutcome? = null,
    public val updatedAt: Instant?,
    public val online: Boolean,
    public val createdAt: Instant? = null,
    public val hasPendingAsk: Boolean = false,
    public val awaitingEvent: Boolean = false,
    public val hasError: Boolean = false,
) {
    init {
        require(parentAgentId != null || completionStatus == null) {
            "Root Agent $agentId cannot carry completionStatus."
        }
    }

    /** First matching status bucket in priority order, derived strictly from independent activity facts. */
    public val status: TaskSessionStatus
        get() = TaskSessionStatus.fromFacts(
            hasPendingAsk = hasPendingAsk,
            running = running,
            awaitingEvent = awaitingEvent,
            hasError = hasError,
        )

    public val completed: Boolean get() = completionStatus != null
}
