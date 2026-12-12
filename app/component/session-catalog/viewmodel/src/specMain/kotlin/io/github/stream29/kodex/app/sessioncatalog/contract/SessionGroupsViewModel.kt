package io.github.stream29.kodex.app.sessioncatalog.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/** Application-owned actions. Row metadata supplies display/initial tab values only. */
public interface SessionGroupActions {
    public suspend fun open(row: SessionCatalogRow)
    public suspend fun rename(row: SessionCatalogRow)
    public suspend fun setArchived(rootAgentId: AgentId, archived: Boolean)
    public suspend fun completeFailed(rootAgentId: AgentId): Unit = error("Failure completion is unavailable.")
    public suspend fun requestDelete(row: SessionCatalogRow)
    public suspend fun requestNewSession(environmentId: String?, cwd: String?)
}

/** Resolve the current row by typed identity before invoking the shared actions. */
public interface SessionRowActions {
    public suspend fun open(rootAgentId: AgentId)
    public suspend fun rename(rootAgentId: AgentId)
    public suspend fun setArchived(rootAgentId: AgentId, archived: Boolean)
    public suspend fun completeFailed(rootAgentId: AgentId): Unit = error("Failure completion is unavailable.")
    public suspend fun requestDelete(rootAgentId: AgentId)
}

public interface SessionGroupsViewModel : SessionRowActions, AutoCloseable {
    public val state: StateFlow<SessionGroupsState>
    public val environments: StateFlow<List<EnvironmentDescriptor>>
    public suspend fun observeGroups(focus: Flow<SessionGroupFocus?>, onFailure: (Throwable) -> Unit)
    public fun refresh()
    public fun setShowArchived(enabled: Boolean)
    public fun setShowScheduled(enabled: Boolean)
    public fun toggleEnvironment(environmentId: String, focus: SessionGroupFocus?)
    public fun toggleGroup(key: SessionGroupKey, focus: SessionGroupFocus?)
    public fun toggleLimit(key: SessionGroupKey)
    public suspend fun requestNewSession(environmentId: String?, cwd: String?)
}

public interface TasksCatalogViewModel : SessionRowActions, AutoCloseable {
    public val state: StateFlow<TasksCatalogState>
    public val environments: StateFlow<List<EnvironmentDescriptor>>
    public suspend fun observeTasks(onFailure: (Throwable) -> Unit)
    public fun refresh()
    public fun setShowArchived(enabled: Boolean)
    public fun setShowScheduled(enabled: Boolean)
    public fun toggleEnvironment(key: TaskEnvironmentKey)
}

public expect fun createSessionGroupsViewModel(
    scope: CoroutineScope, reads: SessionGroupReads, actions: SessionGroupActions,
): SessionGroupsViewModel

public expect fun createTasksCatalogViewModel(
    scope: CoroutineScope, reads: SessionGroupReads, actions: SessionGroupActions,
): TasksCatalogViewModel
