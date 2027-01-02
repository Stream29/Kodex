package io.github.stream29.kodex.app.sessioncatalog.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentturn.contract.LiveTurnState
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow

/**
 * Normalized read-only Agent projection entry supplied by the single workspace projection store
 * for Tasks and Sessions derivation (§5.1–§5.4, §6.1, §6.3).
 *
 * [projection] is `null` when live turn discovery/termination is not yet confirmed (never fabricating `Idle`).
 */
public data class ProjectedAgentItem(
    public val durable: DurableAgentState,
    public val projection: AgentProjection? = null,
) {
    init {
        if (projection != null) {
            require(projection.durable == durable) {
                "ProjectedAgentItem.projection.durable must equal durable for agentId=${durable.identity.agentId}."
            }
        }
    }

    public val identity: AgentIdentity
        get() = durable.identity

    public val agentId: AgentId
        get() = durable.identity.agentId

    public val isActive: Boolean
        get() = projection?.live is LiveTurnState.Active

    public val displayRunning: Boolean
        get() = (projection?.live is LiveTurnState.Active) || durable.awaitingEvent

    /** Exclusive Tasks four-bucket classification (`AwaitingReply > Running > Error > Idle`), or `null` for subagents. */
    public fun displayTaskBucket(): TaskSessionStatus? =
        projection?.displayTaskBucket() ?: durable.durableTaskBucket()

    /** Explicit idle confirmation required before offering deletion; unconfirmed live state is never idle. */
    public val isConfirmedIdleForDeletion: Boolean
        get() = projection != null && !displayRunning
}

/**
 * Single immutable catalog projection snapshot emitted by the normalized workspace store
 * without double-sampling, `ObservedQuerySlot`, `ReadTicket`, `RepairTicket`, or `Protection` (§5.1–§5.6, §6.1–§6.3).
 */
public data class WorkspaceCatalogProjectionSnapshot(
    public val ready: Boolean = false,
    public val aligned: Boolean = false,
    public val agents: Map<AgentId, ProjectedAgentItem> = emptyMap(),
    public val activeSet: Set<AgentId> = emptySet(),
    public val environments: List<EnvironmentDescriptor> = emptyList(),
    public val tasksDurableByKey: Map<TasksAggregateKey, DurableBucketCounts> = emptyMap(),
    public val sessionGroupsDurableByKey: Map<SessionGroupAggregateKey, DurableSessionGroupAggregate> = emptyMap(),
    public val environmentSessionsDurableByKey: Map<WorkspaceEnvironmentSessionKey, DurableEnvironmentSessionAggregate> = emptyMap(),
    public val tasksCoverage: Map<PersonalQueryKey.TasksPartition, PersonalQueryCoverage<AgentId, DurableSortKey.UpdatedAtDescAgentKey>> = emptyMap(),
    public val sessionGroupsCoverage: Map<PersonalQueryKey.SessionGroups, PersonalQueryCoverage<AgentCwd, DurableSortKey.SessionGroupHeadKey>> = emptyMap(),
    public val sessionGroupsPrefixComplete: Map<PersonalQueryKey.SessionGroups, Boolean> = emptyMap(),
    public val sessionGroupPageCoverage: Map<PersonalQueryKey.SessionGroupPage, PersonalQueryCoverage<AgentId, DurableSortKey.UpdatedAtDescAgentKey>> = emptyMap(),
    public val failure: Throwable? = null,
) {
    public companion object {
        public val Loading: WorkspaceCatalogProjectionSnapshot = WorkspaceCatalogProjectionSnapshot()
    }
}

/**
 * Targeted pagination and resync command channel from projection-driven Tasks/Sessions ViewModels
 * to the single workspace projection host (§5.3–§5.6, §6.3).
 */
public interface ProjectedCatalogCommands {
    /** Requests the initial or continuation keyset page of Sessions group heads. */
    public suspend fun requestSessionGroupsPage(
        filter: RootLifecycleFilter,
        environmentId: String? = null,
        afterKey: DurableSortKey.SessionGroupHeadKey? = null,
        limit: Int = ProjectionCoverageBudgets.DEFAULT_PAGE_SIZE,
    ): Unit = Unit

    /** Requests the initial or continuation keyset page for one expanded `(environmentId, cwdPath)` group only. */
    public suspend fun requestSessionGroupPage(
        cwd: AgentCwd,
        filter: RootLifecycleFilter,
        afterKey: DurableSortKey.UpdatedAtDescAgentKey? = null,
        limit: Int = DefaultCatalogPageLimit,
    ): Unit = Unit

    /** Requests the initial or continuation keyset page for one Tasks durable bucket partition. */
    public suspend fun requestTasksBucketPage(
        bucket: TaskSessionStatus,
        filter: RootLifecycleFilter,
        environmentId: String? = null,
        afterKey: DurableSortKey.UpdatedAtDescAgentKey? = null,
        limit: Int = InitialTasksIdleLimit,
    ): Unit = Unit

    /** Requests explicit refresh/resync recovery when the user clicks Retry. */
    public suspend fun refreshCatalog(): Unit = Unit
}

/** Default no-op [ProjectedCatalogCommands] for purely in-memory/pre-hydrated snapshots and tests. */
public object NoOpProjectedCatalogCommands : ProjectedCatalogCommands

/** Row and sidebar actions for projection-driven Tasks/Sessions ViewModels without legacy [AgentSummaryStore] coupling. */
public interface ProjectedSessionCatalogActions : SessionRowActions {
    public suspend fun setArchived(rootAgentId: AgentId, archived: Boolean)
    public suspend fun requestNewSession(environmentId: String?, cwd: String?)
}

/**
 * Deterministically projects [TasksCatalogState] from a single [WorkspaceCatalogProjectionSnapshot] (§5.1–§5.2, §6.3):
 * - Root filter preserves `includeArchived` and `includeScheduled`.
 * - Mutually exclusive classification `AwaitingReply > Running > Error > Idle` with Segment 0 `ActiveSet` overlay.
 * - Four-bucket counts and per-environment collapsed hints use aligned `applyTasksLiveCorrection`,
 *   preserving independent `runningCount`, `durableAwaitCount`, and `durableErrorCount` even under Ask masking.
 * - `hiddenIdleCount` is strictly `max(0, totalIdle - loadedDistinctIdleIds.size)`, never substituting loaded row count.
 */
public expect fun projectTasksCatalogState(
    snapshot: WorkspaceCatalogProjectionSnapshot,
    previous: TasksCatalogState,
): TasksCatalogState

/**
 * Deterministically projects [SessionGroupsState] from a single [WorkspaceCatalogProjectionSnapshot] (§5.2, §5.4, §6.3):
 * - Group identity is strictly `(environmentId, cwdPath)`.
 * - Per-group and collapsed environment parent aggregates apply aligned `ActiveSet` live correction
 *   without summing `distinctCwdCount` across lifecycles or expanding all pages.
 * - Supports group-head keyset pagination (`hasMoreGroups`, `groupHeadTailKey`, `groupPrefixComplete`).
 * - Entity rename, cwd move, archive/unarchive, or timestamp change updates only affected entries/groups.
 */
public expect fun projectSessionGroupsState(
    snapshot: WorkspaceCatalogProjectionSnapshot,
    previous: SessionGroupsState,
    focus: SessionGroupFocus? = null,
): SessionGroupsState

/**
 * Creates a projection-driven [SessionGroupsViewModel] consuming the single workspace projection
 * state flow without `ObservedQuerySlot`, `AgentSummaryStore`, `ReadTicket`, `RepairTicket`, or `Protection`.
 */
public expect fun createProjectedSessionGroupsViewModel(
    scope: CoroutineScope,
    snapshots: StateFlow<WorkspaceCatalogProjectionSnapshot>,
    actions: ProjectedSessionCatalogActions,
    commands: ProjectedCatalogCommands = NoOpProjectedCatalogCommands,
    initialFolds: SessionCatalogManualFolds? = null,
): SessionGroupsViewModel

/**
 * Creates a projection-driven [TasksCatalogViewModel] consuming the single workspace projection
 * state flow without `ObservedQuerySlot`, `AgentSummaryStore`, `ReadTicket`, `RepairTicket`, or `Protection`.
 */
public expect fun createProjectedTasksCatalogViewModel(
    scope: CoroutineScope,
    snapshots: StateFlow<WorkspaceCatalogProjectionSnapshot>,
    actions: ProjectedSessionCatalogActions,
    commands: ProjectedCatalogCommands = NoOpProjectedCatalogCommands,
    initialFolds: TasksCatalogManualFolds? = null,
): TasksCatalogViewModel
