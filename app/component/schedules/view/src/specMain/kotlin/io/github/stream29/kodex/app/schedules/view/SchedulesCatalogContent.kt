package io.github.stream29.kodex.app.schedules.view

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.app.schedules.ScheduleSessionGroup
import io.github.stream29.kodex.app.schedules.SchedulesCatalogState
import io.github.stream29.kodex.app.schedules.SchedulesCatalogViewModel

/** Shared command wiring; Session actions never use Schedule IDs or raw numeric session IDs. */
public interface SchedulesCatalogActions {
    public fun refresh()
    public fun showArchived(enabled: Boolean)
    public fun toggleSession(rootAgentId: AgentId)
    public fun openSession(rootAgentId: AgentId)
    public fun renameSession(rootAgentId: AgentId)
    public fun setCompletion(rootAgentId: AgentId, outcome: AgentCompletionOutcome?)
    public fun deleteSession(rootAgentId: AgentId)
    public fun sessionMenu(session: ScheduleSessionGroup, environmentName: String?): ScheduleSessionMenu
}

public data class ScheduleSessionMenu(
    public val lines: List<String>,
    public val actions: List<ScheduleSessionMenuAction>,
)

public data class ScheduleSessionMenuAction(
    public val key: String,
    public val label: String,
    public val enabled: Boolean = true,
    public val destructive: Boolean = false,
    public val onClick: () -> Unit,
)

/** Shared menu projection. Environment names come from inventory, never from a raw environment ID. */
public expect fun scheduleSessionMenu(
    session: ScheduleSessionGroup,
    environmentName: String?,
    deleteEnabled: Boolean,
    onCopyId: ((text: String, toast: String) -> Unit)?,
    onToggle: () -> Unit,
    onRename: () -> Unit,
    onSetCompletion: (AgentCompletionOutcome?) -> Unit,
    onDelete: () -> Unit,
): ScheduleSessionMenu

/** Borrows the four-layer catalog. A Schedule row opens its parent with [SchedulesCatalogActions.openSession]. */
@Composable
public expect fun SchedulesCatalogContent(
    viewModel: SchedulesCatalogViewModel,
    onFailure: (Throwable) -> Unit,
    onCopyId: ((text: String, toast: String) -> Unit)? = null,
    deleteEnabled: (AgentId) -> Boolean = { true },
    render: @Composable (SchedulesCatalogState, SchedulesCatalogActions) -> Unit,
)
