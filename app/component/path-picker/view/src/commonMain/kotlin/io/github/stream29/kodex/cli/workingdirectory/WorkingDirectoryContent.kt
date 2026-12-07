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
import io.github.stream29.kodex.app.workingdirectory.contract.TargetDirectoryViewModel
import io.github.stream29.kodex.app.workingdirectory.contract.WorkspaceTarget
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
    onManageAcpClients: (() -> Unit)?,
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
    if (viewModel is TargetDirectoryViewModel) {
        val draft by viewModel.draft.collectAsState()
        val targets by viewModel.targets.collectAsState()
        val captured = draft
        fun WorkspaceTarget.key(): String = when (this) {
            is WorkspaceTarget.BuiltIn -> "built-in:$environmentId"
            is WorkspaceTarget.AcpClient -> "acp:$clientConfigId"
        }
        val byKey = targets.associateBy { it.target.key() }
        val selected = targets.firstOrNull { it.target == captured.selectedTarget }
        DirectoryPickerContent(
            viewModel = captured.picker, renderer = renderer, onDismissRequest = onDismissRequest, closeOnDispose = false,
            environmentLabel = selected?.label,
            workspace = DirectoryPickerWorkspacePresentation(
                choices = targets.map { option ->
                    DirectoryPickerEnvironmentOption(option.target.key(), if (option.online) option.label else "${option.label} (offline)",
                        option.target == captured.selectedTarget, option.online && !captured.submitting)
                },
                onChooseEnvironment = { id -> byKey[id]?.target?.let(viewModel::chooseTarget) },
                selectionEnabled = !captured.submitting && (selected?.online == true ||
                    targets.isEmpty() && captured.selectedTarget == WorkspaceTarget.BuiltIn("")),
                error = captured.error,
                onManageAcpClients = onManageAcpClients,
            ),
            onDirectorySelected = { directory ->
                if (lifetime.present && viewModel.isActive) scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    if (viewModel.select(captured, directory) && lifetime.present) currentOnSelected()
                }
            },
        )
        return
    }
    if (viewModel is WorkspaceDirectoryViewModel) {
        val draft by viewModel.draft.collectAsState()
        val environments by viewModel.environments.collectAsState()
        val picker = draft.picker
        val environmentName = environments.firstOrNull { it.environmentId.value == draft.environmentId }
            ?.displayName?.takeIf(String::isNotBlank)
        val options = if (!viewModel.canChangeEnvironment) emptyList() else environments.map { entry ->
            val name = entry.displayName.ifBlank { "Unnamed environment" }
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

private class WorkingDirectoryRendererLifetime {
    var present: Boolean = true
}
