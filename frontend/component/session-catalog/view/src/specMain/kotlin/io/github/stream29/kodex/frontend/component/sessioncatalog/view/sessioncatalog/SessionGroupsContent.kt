package io.github.stream29.kodex.frontend.component.sessioncatalog.view.sessioncatalog

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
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
    onCopyId: ((text: String) -> Unit)? = null,
    onCollapse: (() -> Unit)? = null,
)

/**
 * Shared rendering and row-menu lifecycle for Sessions and Tasks.
 * Supply [currentShowArchived] to check the source catalog's filter between recompositions.
 */
@Composable
public expect fun SessionCatalogPanel(
    title: String,
    rows: List<SessionGroupRow>,
    showArchived: Boolean,
    onShowArchived: (Boolean) -> Unit,
    renderer: SessionGroupsRenderer,
    onFailure: (Throwable) -> Unit,
    onOpen: suspend (AgentId) -> Unit,
    onSetArchived: (suspend (AgentId, Boolean) -> Unit)? = null,
    showScheduled: Boolean = false,
    onShowScheduled: ((Boolean) -> Unit)? = null,
    onRename: (suspend (AgentId) -> Unit)? = null,
    onDelete: (suspend (AgentId) -> Unit)? = null,
    onCopyId: ((AgentId) -> Unit)? = null,
    newSession: (suspend (String?, String?) -> Unit)? = null,
    onToggleGroup: (SessionGroupKey) -> Unit = {},
    onToggleEnvironment: (String) -> Unit = {},
    onLimit: (SessionGroupRow.Limit) -> Unit = {},
    onToggleTaskEnvironment: (TaskEnvironmentKey) -> Unit = {},
    onIdleLimit: (SessionGroupRow.IdleLimit) -> Unit = {},
    onRetry: () -> Unit = {},
    onCollapse: (() -> Unit)? = null,
    currentShowArchived: () -> Boolean = { showArchived },
    current: (SessionGroupRow.Entry) -> Boolean,
)
