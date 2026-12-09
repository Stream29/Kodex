package io.github.stream29.kodex.app.schedules.view

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.schedules.SchedulesCatalogState
import io.github.stream29.kodex.app.schedules.SchedulesCatalogViewModel

/** Shared command wiring; Session actions never use Schedule IDs or raw numeric session IDs. */
public interface SchedulesCatalogActions {
    public fun refresh()
    public fun showArchived(enabled: Boolean)
    public fun toggleSession(rootAgentId: AgentId)
    public fun openSession(rootAgentId: AgentId)
    public fun renameSession(rootAgentId: AgentId)
    public fun archiveSession(rootAgentId: AgentId, archived: Boolean)
    public fun deleteSession(rootAgentId: AgentId)
    public fun updateSchedule(id: Long, trigger: ScheduleTriggerSpec?, description: String?)
    public fun deleteSchedule(id: Long)
}

/** Borrows the four-layer catalog. A Schedule row opens its parent with [SchedulesCatalogActions.openSession]. */
@Composable
public expect fun SchedulesCatalogContent(
    viewModel: SchedulesCatalogViewModel,
    onFailure: (Throwable) -> Unit,
    render: @Composable (SchedulesCatalogState, SchedulesCatalogActions) -> Unit,
)
