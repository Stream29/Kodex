package io.github.stream29.kodex.app.schedules.view

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.app.schedules.SchedulesCatalogState
import io.github.stream29.kodex.app.schedules.SchedulesCatalogViewModel
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionRef

/** Shared command wiring; Session actions never use Schedule IDs or numeric session IDs. */
public interface SchedulesCatalogActions {
    public fun refresh()
    public fun showArchived(enabled: Boolean)
    public fun toggleSession(ref: SessionRef)
    public fun openSession(ref: SessionRef)
    public fun renameSession(ref: SessionRef)
    public fun archiveSession(ref: SessionRef, archived: Boolean)
    public fun deleteSession(ref: SessionRef)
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
