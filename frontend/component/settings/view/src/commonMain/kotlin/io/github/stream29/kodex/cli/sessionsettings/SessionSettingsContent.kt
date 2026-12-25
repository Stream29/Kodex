package io.github.stream29.kodex.cli.sessionsettings

import androidx.compose.runtime.*
import io.github.stream29.kodex.app.settings.contract.*
import io.github.stream29.kodex.frontend.component.widgets.ui.*

@Composable
@Suppress("UNUSED_PARAMETER")
public actual fun SessionSettingsContent(
    viewModel: SessionSettingsViewModel,
    renderer: SettingsRenderer,
    directoryBrowsingAvailable: Boolean,
) {
    DisposableEffect(viewModel) { onDispose(viewModel::hidePage) }
    key(viewModel) {
        val state = viewModel.state.collectAsState().value
        when (state) {
            SessionSettingsDataState.Unavailable -> UiText("No selected session")
            SessionSettingsDataState.Loading -> renderer.Section("Current session") {
                UiProse("Loading session settings…", UiTextRole.Supporting)
            }
            SessionSettingsDataState.Expired -> renderer.Section("Current session") {
                UiProse(
                    "This session is no longer available. It may have been closed or deleted.",
                    UiTextRole.Supporting,
                )
            }
            is SessionSettingsDataState.Available -> UiColumn {
                val snapshot = state.snapshot
                if (!snapshot.hasConfigurableSettings()) {
                    renderer.Section("Current session") {
                        UiProse(
                            "This session has no configurable session-level settings here. Manage runtime and workspace options from the session panel.",
                            UiTextRole.Supporting,
                        )
                    }
                }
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
                if (snapshot.settings.runner.supportsSessionLimit()) {
                    renderer.Section("Session behavior") {
                        key(snapshot.revision) { AutoCompactionTokenLimit(snapshot, viewModel, renderer) }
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
    val updateState by viewModel.limitUpdateState.collectAsState()
    val saving = updateState is SessionLimitUpdateState.Saving
    val storedLimitText = snapshot.settings.autoCompactionTokenLimit?.toString().orEmpty()
    var editedLimit by remember { mutableStateOf<String?>(null) }
    var limitError by remember { mutableStateOf<String?>(null) }
    var editedSinceSubmit by remember { mutableStateOf(false) }
    val limitDraft = editedLimit ?: storedLimitText
    if (editedLimit == storedLimitText && !saving) SideEffect { editedLimit = null }
    val applyLimit: () -> Unit = {
        if (snapshot.editable && !saving && limitDraft.trim() != storedLimitText) {
            val trimmed = limitDraft.trim()
            val parsed = trimmed.toLongOrNull()
            if (trimmed.isNotEmpty() && (parsed == null || parsed <= 0L)) {
                limitError = "Auto-compaction token limit must be a positive integer."
            } else if (parsed == snapshot.settings.autoCompactionTokenLimit) {
                editedLimit = null
                limitError = null
            } else {
                limitError = null
                editedLimit = trimmed
                editedSinceSubmit = false
                viewModel.updateAutoCompactionTokenLimit(snapshot.revision, parsed)
            }
        }
    }
    renderer.TextField(
        token = "auto-compaction-limit",
        label = "Auto-compaction token limit (optional)",
        value = limitDraft,
        autoFocus = false,
        enabled = snapshot.editable && !saving,
        onSubmit = applyLimit,
        onChange = { next ->
            editedLimit = next.takeUnless { it == storedLimitText }
            limitError = null
            editedSinceSubmit = true
        },
    )
    UiText("Leave blank to use the model limit. The usable window and 90% context cap still apply.", UiTextRole.Supporting)
    limitError?.let { UiText(it, UiTextRole.Error) }
    if (limitError == null) {
        when (val status = updateState) {
            SessionLimitUpdateState.Idle -> Unit
            is SessionLimitUpdateState.Saving -> UiText(
                if (status.requestedLimit == null) "Clearing auto-compaction limit…" else "Applying auto-compaction limit…",
                UiTextRole.Supporting,
            )
            is SessionLimitUpdateState.Applied -> if (!editedSinceSubmit) {
                UiText(
                    if (status.limit == null) "Current limit: model default."
                    else "Current session limit: ${status.limit} tokens.",
                    UiTextRole.Supporting,
                )
            }
            is SessionLimitUpdateState.Failed -> if (!editedSinceSubmit) {
                UiProse(status.message, UiTextRole.Error)
            }
        }
    }
    UiActions {
        UiAction(
            label = if (saving && (updateState as? SessionLimitUpdateState.Saving)?.requestedLimit != null) {
                "Applying…"
            } else {
                "Apply limit"
            },
            enabled = snapshot.editable && !saving && limitDraft.trim() != storedLimitText,
            onClick = applyLimit,
            role = UiActionRole.Primary,
        )
        if (storedLimitText.isNotEmpty()) {
            UiAction(
                label = if (saving && (updateState as? SessionLimitUpdateState.Saving)?.requestedLimit == null) {
                    "Clearing…"
                } else {
                    "Clear limit"
                },
                enabled = snapshot.editable && !saving,
                onClick = {
                    editedLimit = ""
                    limitError = null
                    editedSinceSubmit = false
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
