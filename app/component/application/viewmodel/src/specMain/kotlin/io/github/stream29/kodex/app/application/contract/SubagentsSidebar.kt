package io.github.stream29.kodex.app.application.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskEnvironmentKey
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskSessionStatus
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.rpc.models.SubagentsQuery
import io.github.stream29.kodex.rpc.models.SubagentsSnapshot
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.SharedFlow

private val EmptySubagentsSidebarManualFolds: StateFlow<SubagentsSidebarManualFolds?> = MutableStateFlow(null)

/**
 * Host-local persisted manual environment fold state for the Subagents sidebar.
 * Intentionally excludes `includeCompleted`, `idleLimit`, and `hiddenIdleCount`.
 */
public data class SubagentsSidebarManualFolds(
    public val collapsedEnvironments: Set<TaskEnvironmentKey> = emptySet(),
) {
    public val isEmpty: Boolean
        get() = collapsedEnvironments.isEmpty()
}

public class SubagentReads(
    public val changes: SharedFlow<Long>,
    public val environments: Flow<List<EnvironmentDescriptor>>,
    public val list: suspend (AgentId, SubagentsQuery) -> SubagentsSnapshot,
)

public const val InitialSubagentsIdleLimit: Int = 20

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
        public val parentId: AgentId?,
        public val groups: Map<TaskSessionStatus, List<AgentId>>,
        public val suffixes: Map<AgentId, String>,
        public val includeCompleted: Boolean = true,
        public val idleLimit: Int = InitialSubagentsIdleLimit,
        public val hiddenIdleCount: Int = 0,
        public val collapsedEnvironments: Set<TaskEnvironmentKey> = emptySet(),
        public val failure: Failed? = null,
    ) : SubagentsSidebarState
}

public interface SubagentsSidebarViewModel {
    public val state: StateFlow<SubagentsSidebarState>
    public val environments: Flow<List<EnvironmentDescriptor>>
    public val includeCompleted: Flow<Boolean>
    /**
     * Latest user-toggled collapsed environment keys for host-local persistence, or `null` until
     * the user calls [toggleEnvironment]. Never emits for [restoreManualFolds], `setIncludeCompleted`,
     * or idle limit changes.
     */
    public val localFoldsPersistence: StateFlow<SubagentsSidebarManualFolds?>
        get() = EmptySubagentsSidebarManualFolds
    public fun setVisible(visible: Boolean)
    public fun retry()
    public fun setIncludeCompleted(enabled: Boolean)
    public fun showMoreIdle()
    public fun showLessIdle()
    public fun toggleEnvironment(key: TaskEnvironmentKey)
    /**
     * Applies host-local restored collapsed environment keys without modifying `includeCompleted`
     * or `idleLimit`. When [onlyIfUntouched] is `true`, ignores late restoration after the user
     * has already called [toggleEnvironment].
     */
    public fun restoreManualFolds(
        folds: SubagentsSidebarManualFolds,
        onlyIfUntouched: Boolean = false,
    ): Unit = Unit

    /** Activates a row from the displayed snapshot. True only if the target tab was selected. */
    public suspend fun activate(from: SubagentsSidebarState.Ready, target: AgentId): Boolean

    public suspend fun resume(from: SubagentsSidebarState.Ready, target: AgentId)
}
