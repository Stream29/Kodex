package io.github.stream29.kodex.app.application.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionCatalogRow
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskEnvironmentKey
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskSessionGroup
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.rpc.models.SubagentsQuery
import io.github.stream29.kodex.rpc.models.SubagentsSnapshot
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow

public sealed interface SubagentsCatalogEvent {
    /** Shared G87 revision, stable across replay but fresh after reconnect even for equal wire nonces. */
    public data class Refresh(public val revision: Long) : SubagentsCatalogEvent
    /** The subscription ended without an exception. */
    public data object Disconnected : SubagentsCatalogEvent
    /** The subscription was interrupted; recovery may emit [Refresh] on the same flow. */
    public data class Interrupted(public val cause: Throwable) : SubagentsCatalogEvent
}

public interface SubagentsSidebarPort {
    /** Independent SessionCatalog invalidations, not a sixth per-Agent kernel stream. */
    public fun changes(): Flow<SubagentsCatalogEvent>
    public suspend fun listSubagents(agentId: AgentId, query: SubagentsQuery = SubagentsQuery()): SubagentsSnapshot
    public fun observeEnvironments(): Flow<List<EnvironmentDescriptor>> = emptyFlow()
}

/** The application injects this port for the whole sidebar lifecycle. */
public interface SubagentsCatalogPort : SubagentsSidebarPort

public sealed interface SubagentsSidebarState {
    public data object Closed : SubagentsSidebarState
    public data object Draft : SubagentsSidebarState
    public data object Loading : SubagentsSidebarState
    /** The exact read or subscription failure, or a disconnect without an exception. */
    public data class Failed(
        public val message: String,
        public val cause: Throwable? = null,
    ) : SubagentsSidebarState
    public data class Ready(
        public val agentId: AgentId,
        /** Read-only navigation handle for the top AgentParentNavigation banner; never rendered as a catalog row or menu target. */
        public val parent: SessionCatalogRow?,
        public val groups: List<TaskSessionGroup>,
        public val includeCompleted: Boolean = true,
        public val idleLimit: Int = 20,
        public val hiddenIdleCount: Int = 0,
        public val collapsedEnvironments: Set<TaskEnvironmentKey> = emptySet(),
        public val failure: Failed? = null,
        public val selectedSessionLifecycle: SessionLifecycle? = null,
    ) : SubagentsSidebarState
}

public interface SubagentsSidebarViewModel {
    public val state: StateFlow<SubagentsSidebarState>
    public val environments: Flow<List<EnvironmentDescriptor>>
    public val includeCompleted: Flow<Boolean>
    public fun setVisible(visible: Boolean)
    public fun retry()
    public fun setIncludeCompleted(enabled: Boolean)
    public fun showMoreIdle()
    public fun showLessIdle()
    public fun toggleEnvironment(key: TaskEnvironmentKey)

    /** Activates a row from the displayed snapshot. True only if the target tab was selected. */
    public suspend fun activate(from: SubagentsSidebarState.Ready, target: AgentId): Boolean

    public suspend fun setCompletion(
        from: SubagentsSidebarState.Ready, target: AgentId, outcome: AgentCompletionOutcome?,
    )
}
