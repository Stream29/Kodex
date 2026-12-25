package io.github.stream29.kodex.frontend.component.application.viewmodel.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentSummary
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.rpc.models.SubagentsQuery
import kotlin.time.Instant

public enum class SubagentMainStatus { Running, Success, Failed, Cancelled, Completed }

/** Shared by child tabs and sidebar rows. Unknown facts do not imply a result. */
public expect fun AgentSummary.subagentMainStatus(): SubagentMainStatus?

/** Only [prefix] may be elided. Concatenation preserves the full disambiguated title. */
public data class SubagentTitle(
    public val prefix: String,
    public val separator: String,
    public val protectedSuffix: String,
)

public enum class SubagentEnvironmentIssue { Offline, Revoked }

public sealed interface SubagentWorkspaceDifference {
    public val text: String
    public data class DifferentEnvironment(override val text: String) : SubagentWorkspaceDifference
    public data class DifferentDirectory(override val text: String) : SubagentWorkspaceDifference
}

public data class SubagentRow(
    public val agentId: AgentId,
    public val title: SubagentTitle,
    public val mainStatus: SubagentMainStatus?,
    public val awaitingEvent: Boolean,
    public val pendingTools: Boolean,
    public val awaitingParentReply: Boolean,
    public val environmentName: String,
    public val environmentIssue: SubagentEnvironmentIssue?,
    public val directory: String?,
    public val workspaceDifference: SubagentWorkspaceDifference?,
    public val createdAt: Instant?,
    public val updatedAt: Instant?,
    public val visibleUpdatedAt: Instant?,
    public val hasCompletion: Boolean,
    public val canResume: Boolean,
)

/** Reads only the selected agent and candidates. No further sorting or filtering is needed. */
public expect fun projectSubagentRows(
    ready: SubagentsSidebarState.Ready,
    target: SubagentsQuery,
    environments: List<EnvironmentDescriptor>,
    readSummary: (AgentId) -> AgentSummary?,
): List<SubagentRow>

/** Null while unsynchronized or failed; only a synchronized page can confirm an empty list. */
public data class SubagentPageControls(
    public val showMoreCount: Int?,
    public val showLess: Boolean,
)

public expect fun SubagentsSidebarState.Ready.pageControls(target: SubagentsQuery): SubagentPageControls?
