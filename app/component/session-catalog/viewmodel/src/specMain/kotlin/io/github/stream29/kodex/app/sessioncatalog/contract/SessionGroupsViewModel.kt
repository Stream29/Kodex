package io.github.stream29.kodex.app.sessioncatalog.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

private val EmptySessionCatalogManualFolds: StateFlow<SessionCatalogManualFolds?> = MutableStateFlow(null)
private val EmptyTasksCatalogManualFolds: StateFlow<TasksCatalogManualFolds?> = MutableStateFlow(null)

public interface SessionGroupActions : SessionRowActions {
    public val store: AgentSummaryStore
    public suspend fun setArchived(rootAgentId: AgentId, archived: Boolean)
    public suspend fun requestNewSession(environmentId: String?, cwd: String?)
}

/** Resolve the current root Session row by typed identity before invoking the shared actions. */
public interface SessionRowActions {
    public suspend fun open(rootAgentId: AgentId)
    public suspend fun rename(rootAgentId: AgentId)
    public suspend fun requestDelete(rootAgentId: AgentId)
}

public interface SessionGroupsViewModel : SessionRowActions, AutoCloseable {
    public val state: StateFlow<SessionGroupsState>
    public val environments: StateFlow<List<EnvironmentDescriptor>>
    /**
     * Latest user-edited manual fold overrides for host-local persistence, or `null` until the
     * user toggles an environment or directory. Never emits for [restoreManualFolds] or for
     * transient toggles (`showArchived`, `showScheduled`, `pageLimits`).
     */
    public val localFoldsPersistence: StateFlow<SessionCatalogManualFolds?>
        get() = EmptySessionCatalogManualFolds
    public suspend fun observeGroups(focus: Flow<SessionGroupFocus?>, onFailure: (Throwable) -> Unit)
    public fun refresh()
    public fun setShowArchived(enabled: Boolean)
    public fun setShowScheduled(enabled: Boolean)
    public fun toggleEnvironment(environmentId: String, focus: SessionGroupFocus?)
    public fun toggleGroup(key: SessionGroupKey, focus: SessionGroupFocus?)
    /**
     * Applies host-local restored manual fold overrides without changing `showArchived`,
     * `showScheduled`, or `pageLimits`. When [onlyIfUntouched] is `true`, ignores late restoration
     * after the user has already toggled an environment or directory.
     */
    public fun restoreManualFolds(
        folds: SessionCatalogManualFolds,
        onlyIfUntouched: Boolean = false,
    ): Unit = Unit
    public fun showMore(key: SessionGroupKey)
    public fun showLess(key: SessionGroupKey)
    public suspend fun setArchived(rootAgentId: AgentId, archived: Boolean)
    public suspend fun requestNewSession(environmentId: String?, cwd: String?)
}

public interface TasksCatalogViewModel : SessionRowActions, AutoCloseable {
    public val state: StateFlow<TasksCatalogState>
    public val environments: StateFlow<List<EnvironmentDescriptor>>
    /**
     * Latest user-edited manual environment fold overrides for host-local persistence, or `null`
     * until the user toggles a task environment group. Never emits for [restoreManualFolds] or
     * transient toggles (`showArchived`, `showScheduled`, `idleLimit`).
     */
    public val localFoldsPersistence: StateFlow<TasksCatalogManualFolds?>
        get() = EmptyTasksCatalogManualFolds
    public suspend fun observeTasks(onFailure: (Throwable) -> Unit)
    public fun refresh()
    public fun setShowArchived(enabled: Boolean)
    public fun setShowScheduled(enabled: Boolean)
    public fun toggleEnvironment(key: TaskEnvironmentKey)
    /**
     * Applies host-local restored manual environment fold overrides without changing
     * `showArchived`, `showScheduled`, `idleLimit`, or `hiddenIdleCount`. When [onlyIfUntouched]
     * is `true`, ignores late restoration after the user has already toggled a group.
     */
    public fun restoreManualFolds(
        folds: TasksCatalogManualFolds,
        onlyIfUntouched: Boolean = false,
    ): Unit = Unit
    public fun showMoreIdle()
    public fun showLessIdle()
    public suspend fun setArchived(rootAgentId: AgentId, archived: Boolean)
}

public expect fun createSessionGroupsViewModel(
    scope: CoroutineScope, reads: SessionGroupReads, actions: SessionGroupActions,
    initialFolds: SessionCatalogManualFolds? = null,
): SessionGroupsViewModel

public expect fun createTasksCatalogViewModel(
    scope: CoroutineScope, reads: SessionGroupReads, actions: SessionGroupActions,
    initialFolds: TasksCatalogManualFolds? = null,
): TasksCatalogViewModel
