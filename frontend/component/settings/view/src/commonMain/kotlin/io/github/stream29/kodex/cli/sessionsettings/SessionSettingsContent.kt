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
            }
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
