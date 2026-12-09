package io.github.stream29.kodex.app.schedules.view

import androidx.compose.runtime.*
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.schedules.SchedulesCatalogState
import io.github.stream29.kodex.app.schedules.SchedulesCatalogViewModel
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
                override fun toggleSession(rootAgentId: AgentId) = viewModel.toggleSession(rootAgentId)
                override fun openSession(rootAgentId: AgentId) = command { viewModel.open(rootAgentId) }
                override fun renameSession(rootAgentId: AgentId) = command { viewModel.rename(rootAgentId) }
                override fun archiveSession(rootAgentId: AgentId, archived: Boolean) = command { viewModel.setArchived(rootAgentId, archived) }
                override fun deleteSession(rootAgentId: AgentId) = command { viewModel.requestDelete(rootAgentId) }
                override fun updateSchedule(id: Long, trigger: ScheduleTriggerSpec?, description: String?) =
                    viewModel.updateSchedule(id, trigger, description)
                override fun deleteSchedule(id: Long) = viewModel.deleteSchedule(id)
            }
        }
        render(viewModel.state.collectAsState().value, actions)
    }
}
