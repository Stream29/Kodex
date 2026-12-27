package io.github.stream29.kodex.frontend.component.application.viewmodel.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.app.sessioncatalog.contract.CatalogInvalidationSource
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.rpc.models.SubagentsQuery
import io.github.stream29.kodex.rpc.models.SubagentsSnapshot
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

public class SubagentReads(
    public val changes: SharedFlow<Long>,
    public val environments: Flow<List<EnvironmentDescriptor>>,
    public val invalidations: CatalogInvalidationSource? = null,
    public val list: suspend (AgentId, SubagentsQuery) -> SubagentsSnapshot,
)

public sealed interface SubagentsSidebarState {
    public data object Closed : SubagentsSidebarState
    public data object Draft : SubagentsSidebarState
    public data object Loading : SubagentsSidebarState
    /** The exact read or subscription failure, or a disconnect without an exception. */
    public data class Failed(
        public val message: String,
        public val cause: Throwable? = null,
    ) : SubagentsSidebarState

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
