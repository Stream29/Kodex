package io.github.stream29.kodex.cli.pathpicker

import androidx.compose.runtime.*
import io.github.stream29.kodex.app.pathpicker.contract.*
import io.github.stream29.kodex.env.protocol.formatWorkspaceDirectory

@Composable
public actual fun DirectoryPickerContent(
    viewModel: DirectoryPickerViewModel, renderer: DirectoryPickerRenderer,
    onDismissRequest: () -> Unit, onDirectorySelected: (String) -> Unit, closeOnDispose: Boolean,
    environmentLabel: String?,
    workspace: DirectoryPickerWorkspacePresentation?,
) {
    val state = key(viewModel) { viewModel.state.collectAsState().value }
    val currentSelected by rememberUpdatedState(onDirectorySelected)
    val currentViewModel by rememberUpdatedState(viewModel)
    DisposableEffect(viewModel) { onDispose { if (closeOnDispose) viewModel.close() } }
    LaunchedEffect(viewModel) {
        viewModel.effects.collect { effect ->
            when (effect) {
                is DirectoryPickerEffect.DirectorySelected -> if (currentViewModel === viewModel) currentSelected(effect.directory)
            }
        }
    }
    // Switching daemons replaces the browser but leaves the same modal mounted.
    key(if (workspace == null) viewModel else Unit) {
        val children = state.visibleChildren
        val query = state.filterQuery
        val canNavigate = workspace?.selectionEnabled != false
        val rows = buildList {
            workspace?.error?.let { add(DirectoryPickerRow("workspace-failure", it, DirectoryPickerRowRole.Error)) }
            if (state.canNavigateUp) add(DirectoryPickerRow(
                "parent", "..", DirectoryPickerRowRole.Parent, if (canNavigate) viewModel::navigateUp else null,
            ))
            when (val load = state.loadState) {
                is DirectoryPickerLoadState.Loading ->
                    add(DirectoryPickerRow("loading", "Loading directories…", DirectoryPickerRowRole.Text))
                is DirectoryPickerLoadState.Failed -> {
                    add(DirectoryPickerRow("failure-heading", "Unable to read directory", DirectoryPickerRowRole.Error))
                    add(DirectoryPickerRow("failure", load.failure.message(), DirectoryPickerRowRole.Error))
                }
                is DirectoryPickerLoadState.Ready -> if (children.isEmpty()) {
                    add(DirectoryPickerRow(
                        "empty", if (query.isEmpty()) "No child directories" else "No matching directories", DirectoryPickerRowRole.Text,
                    ))
                } else children.forEach { child ->
                    add(DirectoryPickerRow(
                        "directory:$child", "${load.childNames.getValue(child).ifEmpty { child }}/", DirectoryPickerRowRole.Directory,
                        onActivate = if (canNavigate) ({ viewModel.navigateTo(child) }) else null,
                        focusForFilter = query.isNotEmpty() && child == children.first(),
                    ))
                }
            }
        }
        val envId = if (workspace == null) viewModel.environmentId.trim() else ""
        val resolvedEnvLabel = environmentLabel?.takeIf(String::isNotBlank)
        val title = (resolvedEnvLabel ?: envId).takeIf(String::isNotBlank)
            ?.let { "Select directory ($it)" } ?: "Select directory"
        val loadedDirectory = (state.loadState as? DirectoryPickerLoadState.Ready)?.directory
        val listingIdentity = if (workspace == null) loadedDirectory else
            loadedDirectory?.let { "${viewModel.environmentId}\u0000$it" }
        renderer.Dialog(
            DirectoryPickerPresentation(
                title, if (workspace == null) state.currentDirectory else formatWorkspaceDirectory(resolvedEnvLabel, state.currentDirectory),
                listingIdentity,
                query, rows, "Select", "Cancel", envId, resolvedEnvLabel,
                workspace?.choices.orEmpty(), workspace?.onChooseEnvironment, workspace?.selectionEnabled ?: true,
                workspace?.onManageAcpClients,
            ),
            onDismiss = onDismissRequest,
            onEscape = { if (viewModel.state.value.filterQuery.isEmpty()) onDismissRequest() else viewModel.clearFilter() },
            onConfirm = { if (canNavigate) viewModel.confirm() },
            onNavigateUp = { if (canNavigate) viewModel.navigateUp() },
            onFilter = { if (canNavigate) viewModel.updateFilter(it) },
            onFilterLetter = { if (canNavigate) viewModel.updateFilter(viewModel.state.value.filterQuery + it) },
            onBackspace = {
                val current = viewModel.state.value.filterQuery
                if (!canNavigate || current.isEmpty()) false else { viewModel.updateFilter(current.dropLast(1)); true }
            },
        )
    }
}

private fun DirectoryPickerFailure.message(): String = when (this) {
    DirectoryPickerFailure.HomeDirectoryUnavailable -> "Cannot resolve ~ because the user home directory was not found."
    is DirectoryPickerFailure.NotDirectory -> "Not a directory: $directory"
    is DirectoryPickerFailure.FileSystem -> detail
}
