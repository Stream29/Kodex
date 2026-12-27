package io.github.stream29.kodex.app.schedules.view

import io.github.stream29.kodex.app.sessioncatalog.contract.*
import androidx.compose.runtime.Composable
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.schedules.ScheduleDialogState
import io.github.stream29.kodex.app.schedules.ScheduleSessionGroup
import io.github.stream29.kodex.app.schedules.SchedulesCatalogState
import io.github.stream29.kodex.app.schedules.SchedulesCatalogViewModel

@Composable
public expect fun ScheduleMessageInput(message: String, enabled: Boolean, onChange: (String) -> Unit)

@Composable
public expect fun ScheduleDialogActions(
    state: ScheduleDialogState,
    onDismiss: () -> Unit,
    onSubmit: () -> Unit,
)

/** Shared command wiring; Session actions never use Schedule IDs or raw numeric session IDs. */
public interface SchedulesCatalogActions {
    public fun refresh()
    public fun toggleSession(rootAgentId: AgentId)
    public fun openSession(rootAgentId: AgentId)

    /** Shared menu projection. Environment names come from inventory, never from a raw environment ID. */
    public fun sessionMenu(session: ScheduleSessionGroup, summary: AgentSummary, environmentName: String?, offline: Boolean): ScheduleSessionMenu

    /**
     * Resolves [key] synchronously using the current summary and capabilities for the root row
     * that opened the menu ([rootAgentId]). On null, do not consume the menu. Otherwise consume
     * that exact opening and invoke immediately for this input only. Never cache the command.
     */
    public fun sessionCommand(rootAgentId: AgentId, key: String): (() -> Unit)?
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
)

/** Borrows the three-layer catalog (Environment -> Session -> Schedule). A Schedule row opens its parent with [SchedulesCatalogActions.openSession]. */
@Composable
public expect fun SchedulesCatalogContent(
    viewModel: SchedulesCatalogViewModel,
    onFailure: (Throwable) -> Unit,
    onCopyId: ((text: String) -> Unit)? = null,
    render: @Composable (SchedulesCatalogState, SchedulesCatalogActions) -> Unit,
)
