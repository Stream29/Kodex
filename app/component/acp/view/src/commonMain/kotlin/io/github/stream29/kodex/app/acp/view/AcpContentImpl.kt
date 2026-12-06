package io.github.stream29.kodex.app.acp.view

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.key
import io.github.stream29.kodex.app.acp.AcpCatalogState
import io.github.stream29.kodex.app.acp.AcpCatalogViewModel
import io.github.stream29.kodex.app.acp.AcpClientDialog
import io.github.stream29.kodex.app.acp.AcpConfigState
import io.github.stream29.kodex.app.acp.AcpConfigViewModel
import io.github.stream29.kodex.app.acp.AcpSessionTabState
import io.github.stream29.kodex.app.acp.AcpSessionTabViewModel
import io.github.stream29.kodex.app.acp.NewAcpSessionState
import io.github.stream29.kodex.app.acp.NewAcpSessionViewModel

@Composable
public actual fun AcpCatalogContent(
    viewModel: AcpCatalogViewModel,
    render: @Composable (AcpCatalogState, AcpCatalogViewModel) -> Unit,
) {
    key(viewModel) { render(viewModel.state.collectAsState().value, viewModel) }
}

@Composable
public actual fun NewAcpSessionContent(
    viewModel: NewAcpSessionViewModel,
    render: @Composable (NewAcpSessionState, NewAcpSessionViewModel, onSubmit: () -> Unit) -> Unit,
) {
    key(viewModel) {
        val state = viewModel.state.collectAsState().value
        render(state, viewModel) { viewModel.submit(state.revision) }
    }
}

@Composable
public actual fun AcpSessionContent(
    viewModel: AcpSessionTabViewModel,
    render: @Composable (AcpSessionTabState, AcpSessionTabViewModel, onSubmit: () -> Unit) -> Unit,
) {
    key(viewModel) {
        val state = viewModel.state.collectAsState().value
        val draft = viewModel.composer.state.collectAsState().value
        render(state, viewModel) { viewModel.composer.submit(draft.revision) }
    }
}

@Composable
public actual fun AcpConfigContent(
    viewModel: AcpConfigViewModel,
    render: @Composable (AcpConfigState, AcpConfigViewModel, onSave: () -> Unit) -> Unit,
) {
    key(viewModel) {
        val state = viewModel.state.collectAsState().value
        val editing = state.dialog as? AcpClientDialog.Editing
        render(state, viewModel) { editing?.let { viewModel.save(it.token) } }
    }
}
