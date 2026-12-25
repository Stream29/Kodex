package io.github.stream29.kodex.frontend.component.pathpicker.view.pathpicker

import androidx.compose.runtime.*
import io.github.stream29.kodex.app.pathpicker.contract.*
import io.github.stream29.kodex.frontend.component.pathpicker.view.workingdirectory.workspaceDirectoryButtonLabel

@Composable
public actual fun DirectoryPickerContent(
    viewModel: DirectoryPickerViewModel, renderer: DirectoryPickerRenderer,
    onDismissRequest: () -> Unit, onDirectorySelected: (String) -> Unit, closeOnDispose: Boolean,
    environmentLabel: String?,
    workspace: DirectoryPickerWorkspacePresentation?,
) {
    DirectoryPickerContentImpl(
        viewModel, renderer, onDismissRequest, onDirectorySelected, closeOnDispose,
        environmentLabel, workspace, admit = { true },
    )
}

@Composable
internal fun DirectoryPickerContentImpl(
    viewModel: DirectoryPickerViewModel, renderer: DirectoryPickerRenderer,
    onDismissRequest: () -> Unit, onDirectorySelected: (String) -> Unit, closeOnDispose: Boolean,
    environmentLabel: String?, workspace: DirectoryPickerWorkspacePresentation?,
    admit: () -> Boolean,
) {
    val state = key(viewModel) { viewModel.state.collectAsState().value }
    val currentSelected by rememberUpdatedState(onDirectorySelected)
    val currentViewModel by rememberUpdatedState(viewModel)
    val mounted = remember(viewModel) { mutableStateOf(true) }
    DisposableEffect(viewModel) {
        onDispose {
            mounted.value = false
            if (closeOnDispose) viewModel.close()
        }
    }
    LaunchedEffect(viewModel) {
        viewModel.effects.collect { effect ->
            when (effect) {
                is DirectoryPickerEffect.DirectorySelected -> if (currentViewModel === viewModel) currentSelected(effect.directory)
            }
        }
    }
    // Switching daemons replaces the browser but leaves the same modal mounted.
    key(if (workspace == null) viewModel else Unit) {
        val unavailable = workspace?.currentEnvironmentUnavailable == true
        val query = if (unavailable) "" else state.filterQuery
        val canNavigate = !unavailable && workspace?.selectionEnabled != false
        val currentAdmission by rememberUpdatedState(admit)
        val enabled by rememberUpdatedState(canNavigate)
        val load = state.loadState
        val requestKey = remember(viewModel, load.requestId) { Any() }

        // Edits can arrive before recomposition. Select may span a load, but row actions cannot.
        fun currentRequest(): DirectoryPickerState? {
            if (!mounted.value || currentViewModel !== viewModel || !canNavigate || !enabled || !currentAdmission()) return null
            return viewModel.state.value.takeIf { it.loadState.requestId == load.requestId }
        }
        fun rowAction(action: () -> Unit): (() -> Unit)? {
            if (!canNavigate) return null
            return {
                val latest = currentRequest()
                if (latest != null && latest.loadState === load && latest.filterQuery == query) action()
            }
        }
        // Keep the action stable for the same target, but replace it with a new failure carrier.
        val navigateUp = remember(viewModel, load, query, canNavigate) {
            if (state.canNavigateUp) rowAction(viewModel::navigateUp) else null
        }
        val retry = remember(viewModel, load, query, canNavigate) {
            if (load is DirectoryPickerLoadState.Failed) rowAction(viewModel::retry) else null
        }
        val rows = remember(viewModel, load, query, canNavigate, unavailable, workspace?.error) {
            buildList {
                workspace?.error?.let { add(DirectoryPickerRow("workspace-failure", it, DirectoryPickerRowRole.Error)) }
                if (unavailable) return@buildList
                if (state.canNavigateUp) add(DirectoryPickerRow(
                    "parent:${state.parentDirectory}", "..", DirectoryPickerRowRole.Parent, navigateUp,
                ))
                when (load) {
                    is DirectoryPickerLoadState.Loading ->
                        add(DirectoryPickerRow("loading", "Loading directories…", DirectoryPickerRowRole.Text))
                    is DirectoryPickerLoadState.Failed -> {
                        add(DirectoryPickerRow(
                            "failure-heading", "Unable to read directory: ${load.requestedDirectory}", DirectoryPickerRowRole.Error,
                        ))
                        val message = load.details?.takeIf(String::isNotBlank) ?: load.failure.message()
                        add(DirectoryPickerRow("failure", message, DirectoryPickerRowRole.Error))
                        add(DirectoryPickerRow("retry", "Retry", DirectoryPickerRowRole.Action, retry))
                    }
                    is DirectoryPickerLoadState.Ready -> {
                        val children = state.visibleChildren
                        val filtering = query.isNotEmpty()
                        val firstReadable = if (filtering) children.indexOfFirst { it.readable } else -1
                        if (children.isEmpty() || filtering && firstReadable < 0) {
                            val hint = when {
                                !filtering -> "No child directories"
                                children.isEmpty() -> "No matching directories"
                                else -> "No readable matches"
                            }
                            add(DirectoryPickerRow(
                                "empty", hint, DirectoryPickerRowRole.Text, focusForFilter = canNavigate && filtering,
                            ))
                        }
                        children.forEachIndexed { index, child ->
                            val path = child.path
                            val label = "${child.pickerName}/"
                            add(DirectoryPickerRow(
                                "directory:$path", if (child.readable) label else "Not readable: $label",
                                DirectoryPickerRowRole.Directory,
                                onActivate = if (child.readable) rowAction { viewModel.navigateTo(path) } else null,
                                focusForFilter = canNavigate && index == firstReadable,
                            ))
                        }
                    }
                }
            }
        }
        val resolvedEnvLabel = environmentLabel?.takeIf(String::isNotBlank)
        val choices = workspace?.choices.orEmpty()
        val showEnvironmentField = choices.isNotEmpty() || unavailable
        renderer.Dialog(
            DirectoryPickerPresentation(
                title = if (choices.isEmpty()) "Select directory" else "Select workspace",
                directory = when {
                    showEnvironmentField -> state.currentDirectory
                    workspace != null || resolvedEnvLabel != null || viewModel.environmentId.isNotBlank() ->
                        workspaceDirectoryButtonLabel(resolvedEnvLabel, state.currentDirectory)
                    else -> state.currentDirectory
                },
                requestKey = requestKey,
                filter = query,
                rows = rows,
                selectLabel = "Select",
                cancelLabel = "Cancel",
                environmentLabel = resolvedEnvLabel,
                environmentChoices = choices,
                onChooseEnvironment = workspace?.onChooseEnvironment,
                selectionEnabled = canNavigate,
                currentEnvironmentUnavailable = unavailable,
                currentEnvironmentStatusLabel = workspace?.currentEnvironmentStatusLabel,
            ),
            onDismiss = onDismissRequest,
            onEscape = {
                val latest = viewModel.state.value
                if (unavailable || latest.filterQuery.isEmpty()) onDismissRequest()
                else if (currentRequest() != null) viewModel.clearFilter()
            },
            onConfirm = { if (currentRequest()?.filterQuery == query) viewModel.confirm() },
            onNavigateUp = navigateUp ?: {},
            onFilter = { if (currentRequest() != null) viewModel.updateFilter(it) },
            onFilterLetter = { letter -> currentRequest()?.let { viewModel.updateFilter(it.filterQuery + letter) } },
            onBackspace = {
                val current = currentRequest()?.filterQuery
                if (current.isNullOrEmpty()) false else { viewModel.updateFilter(current.dropLast(1)); true }
            },
        )
    }
}

private fun DirectoryPickerFailure.message(): String = when (this) {
    DirectoryPickerFailure.HomeDirectoryUnavailable -> "Cannot resolve ~ because the user home directory was not found."
    is DirectoryPickerFailure.NotDirectory -> "Directory validation failed"
    is DirectoryPickerFailure.FileSystem -> detail
}
