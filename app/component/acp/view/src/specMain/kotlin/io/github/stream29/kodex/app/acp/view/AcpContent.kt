package io.github.stream29.kodex.app.acp.view

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.app.acp.AcpCatalogState
import io.github.stream29.kodex.app.acp.AcpCatalogViewModel
import io.github.stream29.kodex.app.acp.AcpConfigState
import io.github.stream29.kodex.app.acp.AcpConfigViewModel
import io.github.stream29.kodex.app.acp.AcpSessionTabState
import io.github.stream29.kodex.app.acp.AcpSessionTabViewModel
import io.github.stream29.kodex.app.acp.AcpTimelineItem
import io.github.stream29.kodex.app.acp.NewAcpSessionState
import io.github.stream29.kodex.app.acp.NewAcpSessionViewModel

/**
 * All ACP content borrows its ViewModel. Unmounting a slot leaves drafts and ongoing commands with
 * the frontend owner. Slots own geometry, focus and drawing, not loading, submission or retries.
 */
@Composable
public expect fun AcpCatalogContent(
    viewModel: AcpCatalogViewModel,
    render: @Composable (AcpCatalogState, AcpCatalogViewModel) -> Unit,
)

/** The provided submit action addresses the displayed creation draft revision. */
@Composable
public expect fun NewAcpSessionContent(
    viewModel: NewAcpSessionViewModel,
    render: @Composable (NewAcpSessionState, NewAcpSessionViewModel, onSubmit: () -> Unit) -> Unit,
)

/** The provided submit action addresses the displayed composer revision and question. */
@Composable
public expect fun AcpSessionContent(
    viewModel: AcpSessionTabViewModel,
    render: @Composable (AcpSessionTabState, AcpSessionTabViewModel, onSubmit: () -> Unit) -> Unit,
)

/** The provided save action addresses the displayed editor's token. */
@Composable
public expect fun AcpConfigContent(
    viewModel: AcpConfigViewModel,
    render: @Composable (AcpConfigState, AcpConfigViewModel, onSave: () -> Unit) -> Unit,
)

/** Collapsed tool group copy; the slot chooses how to expand and display individual actions. */
public expect fun acpToolGroupLabel(group: AcpTimelineItem.ToolGroup): String
