package io.github.stream29.kodex.cli.sessionsettings

import androidx.compose.runtime.*
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.app.settings.contract.*
import io.github.stream29.kodex.app.ui.*

@Composable
@Suppress("UNUSED_PARAMETER")
public actual fun SessionSettingsContent(
    viewModel: SessionSettingsViewModel,
    renderer: SettingsRenderer,
    directoryBrowsingAvailable: Boolean,
) {
    val state = viewModel.state.collectAsState().value
    DisposableEffect(viewModel) { onDispose(viewModel::hidePage) }
    key(viewModel) {
        when (state) {
            SessionSettingsDataState.Unavailable -> UiText("No selected session")
            is SessionSettingsDataState.Available -> UiColumn {
                val snapshot = state.snapshot
                if (snapshot.canRenameSession) {
                    renderer.Section("Identity") {
                        renderer.Item("Session name", snapshot.sessionName, enabled = true) {
                            renderer.Action(
                                label = "Rename",
                                onClick = { viewModel.requestRename(snapshot.revision) },
                                enabled = true,
                                autoFocus = false,
                                role = UiActionRole.Normal,
                            )
                        }
                    }
                }
                if (snapshot.settings.runner is AgentRunnerSettings.Responses) {
                    renderer.Section("Session behavior") {
                        AutoCompactionTokenLimit(snapshot, viewModel, renderer)
                    }
                }
            }
        }
    }
}

@Composable
private fun AutoCompactionTokenLimit(
    snapshot: SessionSettingsSnapshot,
    viewModel: SessionSettingsViewModel,
    renderer: SettingsRenderer,
) {
    val storedLimitText = snapshot.settings.autoCompactionTokenLimit?.toString().orEmpty()
    var editedLimit by remember { mutableStateOf<String?>(null) }
    var limitError by remember { mutableStateOf<String?>(null) }
    val limitDraft = editedLimit ?: storedLimitText
    if (editedLimit == storedLimitText) SideEffect { editedLimit = null }
    renderer.TextField(
        token = "auto-compaction-limit",
        label = "Auto-compaction token limit (optional)",
        value = limitDraft,
        autoFocus = false,
        onChange = { next ->
            editedLimit = next.takeUnless { it == storedLimitText }
            limitError = null
        },
    )
    UiText("Leave blank to use the model default.", UiTextRole.Supporting)
    limitError?.let { UiText(it, UiTextRole.Error) }
    UiActions {
        UiAction(
            label = "Apply limit",
            enabled = snapshot.editable && limitDraft.trim() != storedLimitText,
            onClick = {
                val trimmed = limitDraft.trim()
                val parsed = trimmed.toLongOrNull()
                if (trimmed.isNotEmpty() && (parsed == null || parsed <= 0L)) {
                    limitError = "Auto-compaction token limit must be a positive integer."
                } else {
                    limitError = null
                    editedLimit = trimmed
                    viewModel.updateAutoCompactionTokenLimit(snapshot.revision, parsed)
                }
            },
        )
        if (storedLimitText.isNotEmpty()) {
            UiAction(
                label = "Clear limit",
                enabled = snapshot.editable,
                onClick = {
                    editedLimit = ""
                    limitError = null
                    viewModel.updateAutoCompactionTokenLimit(snapshot.revision, null)
                },
            )
        }
    }
}

@Composable
@Suppress("UNUSED_PARAMETER")
public actual fun SessionSettingsChildren(
    viewModel: SessionSettingsViewModel,
    rename: @Composable (handle: SessionSettingsRename, onDismiss: () -> Unit) -> Unit,
    directory: @Composable (handle: SessionWorkingDirectoryPicker, onDismiss: () -> Unit) -> Unit,
) {
    val renameHandle by viewModel.rename.collectAsState()
    DisposableEffect(viewModel) { onDispose(viewModel::hidePage) }
    renameHandle?.let { handle ->
        key(viewModel, handle) { rename(handle) { viewModel.dismissRename(handle) } }
    }
}
