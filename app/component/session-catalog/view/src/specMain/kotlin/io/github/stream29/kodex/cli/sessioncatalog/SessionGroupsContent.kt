package io.github.stream29.kodex.cli.sessioncatalog

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupFocus
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupKey
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupsState
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupsViewModel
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
    onNewSession: suspend () -> Unit,
    onNewInGroup: suspend (SessionGroupKey) -> Unit,
    onFailure: (Throwable) -> Unit,
    onNewInEnvironment: suspend (String) -> Unit,
)
