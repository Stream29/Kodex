package io.github.stream29.kodex.frontend.component.application.viewmodel.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentIdentity
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentProjection
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentStateTargetBinding
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentStateWireInput
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentSummary
import io.github.stream29.kodex.app.sessioncatalog.contract.DisplaySubagentParentAggregate
import io.github.stream29.kodex.app.sessioncatalog.contract.DurableSubagentParentAggregate
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.frontend.component.session.contract.AgentTabViewModel
import io.github.stream29.kodex.rpc.models.SubagentsQuery
import io.github.stream29.kodex.rpc.models.SubagentsSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/** Default upper bound on consecutive follow-up G106 re-reads within one in-flight invalidation burst (§4.5). */
public const val DefaultManagerMaxInFlightRereads: Int = 4

/** Strict authorization & isolation boundary for a Subagents sidebar binding (§4.5, §6.3). */
public enum class SubagentsObservationMode {
    /** Personal workspace projection backed by normalized owner entities and `ActiveSet`. */
    Personal,

    /** Cross-owner manager read-only boundary backed strictly by isolated `G106` + `A72` recovery. */
    Manager,
}

/** Terminal revocation or deletion reason immediately clearing a manager cross-owner view (§4.5). */
public enum class ManagerObservationTermination {
    /** Target Observe/ListAgents permission was revoked or target identity verification failed. */
    TargetRevoked,

    /** Caller principal or tenant changed. */
    CallerChanged,

    /** Target owner is deleting or was deleted. */
    OwnerDeleting,

    /** Target agent was deleted (including A72 `AgentStateFrame.Deleted` or authoritative 404). */
    TargetDeleted,
}

/**
 * Inbound event delivered to an isolated §4.5 manager cross-owner observer.
 * Strictly excludes personal `H_agent`, personal `ActiveSet`, and G168 cursors.
 */
public sealed interface ManagerAgentObservationEvent {
    /** Target-scoped A72 wire input reduced strictly through `reduceAgentStateWireInput`. */
    public data class Wire(public val input: AgentStateWireInput) : ManagerAgentObservationEvent

    /** Authoritative revocation, caller change, owner deletion, or target deletion clearing display immediately. */
    public data class Terminated(
        public val reason: ManagerObservationTermination,
        public val message: String? = null,
    ) : ManagerAgentObservationEvent

    /** Transient transport interruption preserving bounded recovery obligation without personal fallback. */
    public data class Disconnected(
        public val message: String? = null,
        public val cause: Throwable? = null,
    ) : ManagerAgentObservationEvent
}

/** Loaded personal direct-child historical prefix slice for one parent from `PersonalQueryKey.SubagentsHistory` (§5.4, §6.3). */
public data class PersonalSubagentsHistorySlice(
    public val loadedChildIds: List<AgentId> = emptyList(),
    public val hasMore: Boolean = false,
    public val loading: Boolean = false,
    public val failure: SubagentsSidebarState.Failed? = null,
    public val knownHiddenCount: Int? = null,
)

/**
 * Single normalized personal workspace projection snapshot consumed directly by the personal
 * Subagents sidebar without creating a second observation stream or duplicate writable store (§5.2, §6.1, §6.3).
 */
public data class PersonalSubagentsWorkspaceProjection(
    public val agents: Map<AgentId, ProjectedSubagentEntity> = emptyMap(),
    public val activeAgents: List<AgentProjection> = emptyList(),
    public val environments: List<EnvironmentDescriptor> = emptyList(),
    public val subagentParents: Map<AgentId, DurableSubagentParentAggregate> = emptyMap(),
    public val historyByParent: Map<AgentId, PersonalSubagentsHistorySlice> = emptyMap(),
    public val deletedAgentIds: Set<AgentId> = emptySet(),
    public val aggregatesAligned: Boolean = true,
    public val connected: Boolean = true,
    public val loading: Boolean = false,
    public val failure: SubagentsSidebarState.Failed? = null,
)

/** Direct binding to a normalized personal workspace projection stream and on-demand history demand hook (§6.3). */
public class PersonalSubagentsProjectionSource(
    public val projection: StateFlow<PersonalSubagentsWorkspaceProjection>,
    public val onDemandChanged: (parentAgentId: AgentId?, query: SubagentsQuery) -> Unit = { _, _ -> },
    public val onRetry: (parentAgentId: AgentId, query: SubagentsQuery) -> Unit = { _, _ -> },
)

/**
 * Isolated §4.5 manager cross-owner observation source (`G106` bounded snapshot + `A72` target-scoped
 * state & `ChildrenChanged` invalidation stream).
 *
 * Strictly isolated from personal workspace `ActiveSet`, `H_agent`, `AgentSummaryStore`, and cursors.
 */
public class ManagerSubagentsSource(
    public val environments: Flow<List<EnvironmentDescriptor>>,
    public val observeTarget: (AgentStateTargetBinding) -> Flow<ManagerAgentObservationEvent>,
    public val readSnapshot: suspend (AgentId, SubagentsQuery) -> SubagentsSnapshot,
    public val expectedIdentity: (AgentId) -> AgentIdentity? = { null },
    public val allowResume: Boolean = false,
    public val maxInFlightInvalidationRereads: Int = DefaultManagerMaxInFlightRereads,
) {
    init {
        require(maxInFlightInvalidationRereads >= 1) {
            "ManagerSubagentsSource.maxInFlightInvalidationRereads must be >= 1 (got $maxInFlightInvalidationRereads)."
        }
    }
}

public sealed interface SubagentsSidebarState {
    public data object Closed : SubagentsSidebarState
    public data object Draft : SubagentsSidebarState
    public data object Loading : SubagentsSidebarState

    /** The exact read, subscription, or terminal revocation/deletion failure. */
    public data class Failed(
        public val message: String,
        public val cause: Throwable? = null,
        public val termination: ManagerObservationTermination? = null,
    ) : SubagentsSidebarState {
        public val isTerminalRevocationOrDeletion: Boolean
            get() = termination != null
    }

    /** Identity is the command source. Keep this exact instance, not just the selected ID. */
    public class Ready(
        public val agentId: AgentId,
        public val childIds: List<AgentId>,
        public val selectedCwd: AgentCwd?,
        /** Parameters and count from the same accepted response, never the outstanding request. */
        public val query: SubagentsQuery,
        public val hiddenCompletedCount: Int,
        public val refreshing: Boolean = false,
        public val failure: Failed? = null,
        public val mode: SubagentsObservationMode = SubagentsObservationMode.Personal,
        public val allowResume: Boolean = mode == SubagentsObservationMode.Personal,
        public val isolatedChildren: Map<AgentId, ProjectedSubagentEntity>? = null,
        public val isolatedSummaries: Map<AgentId, AgentSummary>? = null,
        public val parentAggregate: DisplaySubagentParentAggregate? = null,
    ) : SubagentsSidebarState
}

public interface SubagentsSidebarViewModel {
    public val state: StateFlow<SubagentsSidebarState>
    public val environments: Flow<List<EnvironmentDescriptor>>
    /** Current target. Only the filter survives a change of tab or mount. */
    public val queryState: StateFlow<SubagentsQuery>
    public fun setVisible(visible: Boolean)
    public fun retry()
    public fun setIncludeCompleted(enabled: Boolean)
    public fun showMoreCompleted()
    public fun showLessCompleted()

    /** Recheck the exact source and live visibility before showing a menu or copying. */
    public fun current(from: SubagentsSidebarState.Ready, target: AgentId): Boolean

    /** True only if the target tab was selected. Command failures propagate to the caller. */
    public suspend fun activate(from: SubagentsSidebarState.Ready, target: AgentId): Boolean
    public suspend fun resume(from: SubagentsSidebarState.Ready, target: AgentId)
}

/**
 * Creates a [SubagentsSidebarViewModel] bound directly to the unified personal workspace projection
 * stream ([personalSource]) and/or isolated §4.5 cross-owner manager observation ([managerSource]).
 *
 * Personal and manager observations stay strictly separated: manager tabs never touch personal
 * `ActiveSet`, `H_agent`, cursors, or summaries, and revocation/deletion immediately clears display.
 */
public expect fun createProjectedSubagentsSidebarViewModel(
    scope: CoroutineScope,
    selectedTab: StateFlow<AgentTabViewModel?>,
    personalSource: PersonalSubagentsProjectionSource? = null,
    managerSource: ManagerSubagentsSource? = null,
    modeForTab: (AgentTabViewModel) -> SubagentsObservationMode = {
        if (personalSource != null) SubagentsObservationMode.Personal else SubagentsObservationMode.Manager
    },
    resumeAgent: suspend (AgentId) -> Unit,
    navigate: suspend (AgentTabViewModel, AgentId, Pair<AgentId, AgentId>, () -> Boolean) -> Boolean,
): SubagentsSidebarViewModel

/**
 * Creates an isolated §4.5 manager-only [SubagentsSidebarViewModel] backed strictly by
 * `G106` bounded snapshots and `A72` target state/invalidation streams with zero personal state coupling.
 */
public expect fun createManagerSubagentsSidebarViewModel(
    scope: CoroutineScope,
    selectedTab: StateFlow<AgentTabViewModel?>,
    managerSource: ManagerSubagentsSource,
    resumeAgent: suspend (AgentId) -> Unit = {},
    navigate: suspend (AgentTabViewModel, AgentId, Pair<AgentId, AgentId>, () -> Boolean) -> Boolean,
): SubagentsSidebarViewModel
