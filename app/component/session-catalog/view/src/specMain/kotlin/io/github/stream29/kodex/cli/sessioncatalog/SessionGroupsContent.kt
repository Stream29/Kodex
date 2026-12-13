package io.github.stream29.kodex.cli.sessioncatalog

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupFocus
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupKey
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupsState
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupsViewModel
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskEnvironmentKey
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor

/** Projects flat virtualized rows from [state], [focus], and optional [environments] metadata. */
public expect fun sessionGroupRows(
    state: SessionGroupsState,
    focus: SessionGroupFocus?,
    environments: List<EnvironmentDescriptor> = emptyList(),
): List<SessionGroupRow>

/** Mount only while the Sessions tool window has a visible panel. */
@Composable
public expect fun SessionGroupsContent(
    viewModel: SessionGroupsViewModel,
    focus: SessionGroupFocus?,
    renderer: SessionGroupsRenderer,
    onFailure: (Throwable) -> Unit,
    onCopyId: ((AgentId) -> Unit)? = null,
    onCollapse: (() -> Unit)? = null,
)

/** Shared rendering and row-menu lifecycle for Sessions, Tasks, and Subagents. */
@Composable
public expect fun SessionCatalogPanel(
    title: String,
    rows: List<SessionGroupRow>,
    showArchived: Boolean,
    onShowArchived: (Boolean) -> Unit,
    renderer: SessionGroupsRenderer,
    onFailure: (Throwable) -> Unit,
    onOpen: suspend (AgentId) -> Unit,
    onSetCompletion: (suspend (AgentId, AgentCompletionOutcome?) -> Unit)? = null,
    showArchivedLabel: String = "Show archived",
    onSetArchived: (suspend (AgentId, Boolean) -> Unit)? = null,
    showScheduled: Boolean = false,
    onShowScheduled: ((Boolean) -> Unit)? = null,
    onRename: (suspend (AgentId) -> Unit)? = null,
    onDelete: (suspend (AgentId) -> Unit)? = null,
    onCopyId: ((AgentId) -> Unit)? = null,
    copyIdLabel: String = "Copy session ID",
    newSession: (suspend (String?, String?) -> Unit)? = null,
    onToggleGroup: (SessionGroupKey) -> Unit = {},
    onToggleEnvironment: (String) -> Unit = {},
    onLimit: (SessionGroupRow.Limit) -> Unit = {},
    onToggleTaskEnvironment: (TaskEnvironmentKey) -> Unit = {},
    onIdleLimit: (SessionGroupRow.IdleLimit) -> Unit = {},
    onRetry: () -> Unit = {},
    onCollapse: (() -> Unit)? = null,
    current: (SessionGroupRow.Entry) -> Boolean,
)
