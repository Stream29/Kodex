package io.github.stream29.kodex.app.schedules.view

import androidx.compose.runtime.*
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.app.schedules.SchedulesCatalogState
import io.github.stream29.kodex.app.schedules.SchedulesCatalogViewModel
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionRef
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
public actual fun SchedulesCatalogContent(
    viewModel: SchedulesCatalogViewModel,
    onFailure: (Throwable) -> Unit,
    render: @Composable (SchedulesCatalogState, SchedulesCatalogActions) -> Unit,
) {
    key(viewModel) {
        val scope = rememberCoroutineScope()
        val report = rememberUpdatedState(onFailure)
        val actions = remember(viewModel) {
            object : SchedulesCatalogActions {
                private fun command(block: suspend () -> Unit) {
                    scope.launch {
                        try { block() }
                        catch (cancelled: CancellationException) { throw cancelled }
                        catch (failure: Exception) { report.value(failure) }
                    }
                }
                override fun refresh() = viewModel.refresh()
                override fun showArchived(enabled: Boolean) = viewModel.setShowArchived(enabled)
                override fun toggleSession(ref: SessionRef) = viewModel.toggleSession(ref)
                override fun openSession(ref: SessionRef) = command { viewModel.open(ref) }
                override fun renameSession(ref: SessionRef) = command { viewModel.rename(ref) }
                override fun archiveSession(ref: SessionRef, archived: Boolean) = command { viewModel.setArchived(ref, archived) }
                override fun deleteSession(ref: SessionRef) = command { viewModel.requestDelete(ref) }
                override fun updateSchedule(id: Long, trigger: ScheduleTriggerSpec?, description: String?) =
                    viewModel.updateSchedule(id, trigger, description)
                override fun deleteSchedule(id: Long) = viewModel.deleteSchedule(id)
            }
        }
        render(viewModel.state.collectAsState().value, actions)
    }
}
