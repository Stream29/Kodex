package io.github.stream29.kodex.cli.workingdirectory

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import io.github.stream29.kodex.app.workingdirectory.contract.WorkingDirectoryViewModel
import io.github.stream29.kodex.app.workingdirectory.contract.WorkspaceDirectoryViewModel
import io.github.stream29.kodex.cli.pathpicker.DirectoryPickerContent
import io.github.stream29.kodex.cli.pathpicker.DirectoryPickerEnvironmentOption
import io.github.stream29.kodex.cli.pathpicker.DirectoryPickerRenderer
import io.github.stream29.kodex.cli.pathpicker.DirectoryPickerWorkspacePresentation
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch

@Composable
public actual fun WorkingDirectoryContent(
    viewModel: WorkingDirectoryViewModel,
    renderer: DirectoryPickerRenderer,
    onDismissRequest: () -> Unit,
    onSelected: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val lifetime = remember(viewModel) { WorkingDirectoryRendererLifetime() }
    val currentOnSelected by rememberUpdatedState(onSelected)
    DisposableEffect(viewModel) {
        onDispose {
            lifetime.present = false
            viewModel.close()
        }
    }
    if (viewModel is WorkspaceDirectoryViewModel) {
        val draft by viewModel.draft.collectAsState()
        val environments by viewModel.environments.collectAsState()
        val picker = draft.picker
        val environment = environments.firstOrNull { it.environmentId.value == draft.environmentId }
        val environmentName = environment?.directoryLabel()
        val options = if (!viewModel.canChangeEnvironment) emptyList() else environments.map { entry ->
            val name = entry.directoryLabel()
            val label = when (entry.status) {
                EnvironmentStatus.Online -> name
                EnvironmentStatus.Offline -> "$name (offline)"
                EnvironmentStatus.Revoked -> "$name (revoked)"
            }
            DirectoryPickerEnvironmentOption(
                entry.environmentId.value, label, entry.environmentId.value == draft.environmentId,
                !draft.submitting && entry.status == EnvironmentStatus.Online,
            )
        }
        DirectoryPickerContent(
            viewModel = picker, renderer = renderer, onDismissRequest = onDismissRequest, closeOnDispose = false,
            environmentLabel = environmentName,
            workspace = DirectoryPickerWorkspacePresentation(
                choices = options,
                onChooseEnvironment = if (viewModel.canChangeEnvironment) viewModel::chooseEnvironment else null,
                selectionEnabled = !draft.submitting,
                error = draft.error,
            ),
            onDirectorySelected = { directory ->
                if (lifetime.present && viewModel.isActive) {
                    scope.launch(start = CoroutineStart.UNDISPATCHED) {
                        if (viewModel.select(picker, directory) && lifetime.present) currentOnSelected()
                    }
                }
            },
        )
        return
    }
    DirectoryPickerContent(
        viewModel = viewModel.picker,
        renderer = renderer,
        onDismissRequest = onDismissRequest,
        closeOnDispose = false,
        onDirectorySelected = { directory ->
            if (lifetime.present && viewModel.isActive) {
                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    viewModel.select(directory)
                    if (lifetime.present) currentOnSelected()
                }
            }
        },
    )
}

private fun io.github.stream29.kodex.env.protocol.EnvironmentDescriptor.directoryLabel() =
    displayName.ifBlank { hostname.ifBlank { environmentId.value } }

private class WorkingDirectoryRendererLifetime {
    var present: Boolean = true
}
