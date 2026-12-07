package io.github.stream29.kodex.app.acp.view

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.app.acp.AcpConfigState
import io.github.stream29.kodex.app.acp.AcpConfigViewModel
import io.github.stream29.kodex.app.acp.AcpSessionTabState
import io.github.stream29.kodex.app.acp.AcpSessionTabViewModel

/**
 * All ACP content borrows its ViewModel. Unmounting a slot leaves drafts and ongoing commands with
 * the frontend owner. Slots own geometry, focus and drawing, not loading, submission or retries.
 */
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
