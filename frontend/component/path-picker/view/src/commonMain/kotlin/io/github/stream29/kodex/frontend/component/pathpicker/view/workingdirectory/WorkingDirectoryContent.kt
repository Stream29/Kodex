package io.github.stream29.kodex.frontend.component.pathpicker.view.workingdirectory

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import io.github.stream29.kodex.app.workingdirectory.contract.WorkingDirectoryViewModel
import io.github.stream29.kodex.app.workingdirectory.contract.WorkspaceDirectoryViewModel
import io.github.stream29.kodex.app.workingdirectory.contract.isEnvironmentUnavailable
import io.github.stream29.kodex.frontend.component.pathpicker.view.pathpicker.DirectoryPickerContent
import io.github.stream29.kodex.frontend.component.pathpicker.view.pathpicker.DirectoryPickerContentImpl
import io.github.stream29.kodex.frontend.component.pathpicker.view.pathpicker.DirectoryPickerEnvironmentOption
import io.github.stream29.kodex.frontend.component.pathpicker.view.pathpicker.DirectoryPickerRenderer
import io.github.stream29.kodex.frontend.component.pathpicker.view.pathpicker.DirectoryPickerWorkspacePresentation
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.UnknownEnvironmentLabel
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
        val unavailable = viewModel.isEnvironmentUnavailable(draft.environmentId, environments)
        val options = if (!viewModel.canChangeEnvironment) emptyList() else environments.map { entry ->
            DirectoryPickerEnvironmentOption(
                id = entry.environmentId.value,
                label = entry.directoryLabel(),
                selected = entry.environmentId.value == draft.environmentId,
                enabled = !draft.submitting && entry.status == EnvironmentStatus.Online,
                supportingLabel = when (entry.osPlatform) {
                    OsPlatform.Linux -> "Linux"
                    OsPlatform.Macos -> "macOS"
                    OsPlatform.Windows -> "Windows"
                },
                status = entry.status,
            )
        }
        DirectoryPickerContentImpl(
            viewModel = picker, renderer = renderer, onDismissRequest = onDismissRequest, closeOnDispose = false,
            environmentLabel = environment?.directoryLabel() ?: UnknownEnvironmentLabel,
            admit = {
                val current = viewModel.draft.value
                lifetime.present && viewModel.isActive && current.picker === picker && !current.submitting &&
                    !viewModel.isEnvironmentUnavailable(current.environmentId, viewModel.environments.value)
            },
            workspace = DirectoryPickerWorkspacePresentation(
                choices = options,
                onChooseEnvironment = if (viewModel.canChangeEnvironment) viewModel::chooseEnvironment else null,
                selectionEnabled = !draft.submitting && !unavailable,
                error = draft.error,
                currentEnvironmentUnavailable = unavailable,
                currentEnvironmentStatusLabel = when (environment?.status) {
                    EnvironmentStatus.Offline -> "Offline"
                    EnvironmentStatus.Revoked -> "Revoked"
                    null -> if (unavailable) "Unavailable" else null
                    EnvironmentStatus.Online -> null
                },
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

private fun EnvironmentDescriptor.directoryLabel() =
    displayName.ifBlank { hostname.ifBlank { UnknownEnvironmentLabel } }

private class WorkingDirectoryRendererLifetime {
    var present: Boolean = true
}
