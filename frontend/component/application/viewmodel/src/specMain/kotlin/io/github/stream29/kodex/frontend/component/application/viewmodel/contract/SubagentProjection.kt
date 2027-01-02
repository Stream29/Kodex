package io.github.stream29.kodex.frontend.component.application.viewmodel.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentturn.contract.LiveTurnState
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentIdentity
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentProjection
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentSummary
import io.github.stream29.kodex.app.sessioncatalog.contract.DurableAgentState
import io.github.stream29.kodex.app.sessioncatalog.contract.DurablePhase
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.rpc.models.SubagentsQuery
import kotlin.time.Instant

public enum class SubagentMainStatus { Running, Success, Failed, Cancelled, Completed }

/** Shared by child tabs and sidebar rows. Unknown facts do not imply a result. */
public expect fun AgentSummary.subagentMainStatus(): SubagentMainStatus?

/** Derives child display status strictly from normalized durable + live planes (§6.3). */
public expect fun DurableAgentState.subagentMainStatus(live: LiveTurnState?): SubagentMainStatus?

/** Derives child display status strictly from a live-confirmed [AgentProjection] (§6.3). */
public expect fun AgentProjection.subagentMainStatus(): SubagentMainStatus?

/**
 * Read-only normalized Agent entity consumed by personal Subagents projection (§6.1, §6.3).
 *
 * Pairs authoritative PG durable state [durable] with an optional live-verified [projection]
 * (`null` when live turn discovery is unconfirmed, never fabricating `Idle`).
 */
public data class ProjectedSubagentEntity(
    public val durable: DurableAgentState,
    public val projection: AgentProjection? = null,
) {
    init {
        if (projection != null) {
            require(projection.durable == durable) {
                "ProjectedSubagentEntity.projection.durable must equal durable for agentId=${durable.identity.agentId}."
            }
        }
    }

    public val identity: AgentIdentity get() = durable.identity
    public val agentId: AgentId get() = durable.identity.agentId
    public val live: LiveTurnState? get() = projection?.live
    public val isLiveConfirmed: Boolean get() = projection != null

    /** §6.3 personal required predicate: durable `AwaitPending` union live `Active`. */
    public val isRequiredDirectChild: Boolean
        get() = durable.durablePhase == DurablePhase.AwaitPending || live is LiveTurnState.Active

    /** Subagent pending ask strictly represents awaiting parent reply and never enters root user Tasks (§6.3). */
    public val awaitingParentReply: Boolean
        get() = !durable.identity.isRoot && durable.hasPendingAsk

    public val canResumeSubagent: Boolean
        get() = !durable.identity.isRoot &&
            live is LiveTurnState.Idle &&
            !durable.awaitingEvent &&
            durable.durablePhase.isCompleted

    public companion object {
        public fun fromProjection(projection: AgentProjection): ProjectedSubagentEntity =
            ProjectedSubagentEntity(durable = projection.durable, projection = projection)
    }
}

/**
 * Pure §6.3 personal direct-child partition for [parentAgentId]:
 * - [required]: `durable AwaitPending ∪ Active` direct children, deduplicated and sorted by `agentId ASC`.
 * - [history]: remaining direct children excluding [required], deduplicated and sorted by
 *   `activityAt DESC NULLS LAST, agentId DESC`.
 */
public data class DirectSubagentsPartition(
    public val parentAgentId: AgentId,
    public val required: List<ProjectedSubagentEntity>,
    public val history: List<ProjectedSubagentEntity>,
) {
    public val ordered: List<ProjectedSubagentEntity>
        get() = when {
            required.isEmpty() -> history
            history.isEmpty() -> required
            else -> ArrayList<ProjectedSubagentEntity>(required.size + history.size).apply {
                addAll(required)
                addAll(history)
            }
        }

    public val orderedIds: List<AgentId>
        get() = ordered.map { it.agentId }
}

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
    public val activityAt: Instant? = updatedAt,
)

/**
 * Pure §6.3 personal direct-child partitioning:
 * `required = durable AwaitPending ∪ Active` ordered by `agentId ASC` (deduplicated), followed by
 * historical direct children excluding `required` ordered by `activityAt DESC NULLS LAST, agentId DESC`.
 */
public expect fun partitionPersonalDirectSubagents(
    parentAgentId: AgentId,
    entities: Collection<ProjectedSubagentEntity>,
    historyChildIds: List<AgentId>? = null,
    activeAgents: Collection<AgentProjection> = emptyList(),
): DirectSubagentsPartition

/** Projects [SubagentRow] display rows directly from normalized [ProjectedSubagentEntity] values (§6.3). */
public expect fun projectNormalizedSubagentRows(
    parentAgentId: AgentId,
    selectedCwd: AgentCwd?,
    entities: List<ProjectedSubagentEntity>,
    environments: List<EnvironmentDescriptor>,
    allowResume: Boolean = true,
): List<SubagentRow>

/**
 * Reads only the selected agent and candidates without leaking personal summaries into isolated
 * manager views. Applies §6.3 `required` (`agentId ASC`) + history (`activityAt/updatedAt DESC NULLS LAST, agentId DESC`)
 * ordering so no further sorting or filtering is needed.
 */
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
