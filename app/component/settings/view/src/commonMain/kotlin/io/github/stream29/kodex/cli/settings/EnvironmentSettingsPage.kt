package io.github.stream29.kodex.cli.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.key
import io.github.stream29.kodex.app.environmentsettings.EnvironmentSettingsDialog
import io.github.stream29.kodex.app.environmentsettings.EnvironmentSettingsViewModel
import io.github.stream29.kodex.app.ui.SettingsRenderer
import io.github.stream29.kodex.app.ui.UiAction
import io.github.stream29.kodex.app.ui.UiActionRole
import io.github.stream29.kodex.app.ui.UiActions
import io.github.stream29.kodex.app.ui.UiColumn
import io.github.stream29.kodex.app.ui.UiText
import io.github.stream29.kodex.app.ui.UiTextRole
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import kotlin.time.Instant

@Composable
public actual fun EnvironmentSettingsPage(
    viewModel: EnvironmentSettingsViewModel,
    renderer: SettingsRenderer,
) {
    val state = viewModel.state.collectAsState().value
    if (state.closed) return
    key(viewModel) {
        EnvironmentSettingsContent(
            environments = state.environments,
            renderer = renderer,
            onConnect = viewModel::connect,
            onOpenDetails = { viewModel.details(it.environmentId) },
        )
    }
}

@Composable
public actual fun EnvironmentSettingsDialogHost(
    viewModel: EnvironmentSettingsViewModel,
    renderer: EnvironmentDialogRenderer,
) {
    val state = viewModel.state.collectAsState().value
    if (state.closed) return
    when (val dialog = state.dialog) {
        EnvironmentSettingsDialog.Hidden -> Unit
        is EnvironmentSettingsDialog.Details -> key(viewModel, dialog.token) {
            renderer.Details(
                environment = dialog.environment,
                onDismiss = { viewModel.dismiss(dialog.token) },
                onEdit = { viewModel.edit(dialog.token) },
                onDelete = { viewModel.requestDelete(dialog.token) },
            )
        }
        is EnvironmentSettingsDialog.Editing -> key(viewModel, dialog.token) {
            renderer.Editor(
                editor = dialog,
                onDisplayNameChange = { viewModel.updateDisplayName(dialog.token, it) },
                onDismiss = { viewModel.dismiss(dialog.token) },
                onSave = { viewModel.save(dialog.token) },
            )
        }
        is EnvironmentSettingsDialog.Deleting -> key(viewModel, dialog.token) {
            renderer.Deleting(
                environment = dialog.environment,
                deleting = dialog.deleting,
                error = dialog.error,
                onDismiss = { viewModel.dismiss(dialog.token) },
                onConfirm = { viewModel.confirmDelete(dialog.token) },
            )
        }
        is EnvironmentSettingsDialog.Connecting -> key(viewModel, dialog.token) {
            renderer.Connecting(
                connecting = dialog,
                onDisplayNameChange = { viewModel.updateConnectDisplayName(dialog.token, it) },
                onForegroundChange = { viewModel.setConnectForeground(dialog.token, it) },
                onDismiss = { viewModel.dismiss(dialog.token) },
                onGenerate = { viewModel.generateConnectCommand(dialog.token) },
            )
        }
    }
}

@Composable
public actual fun EnvironmentSettingsContent(
    environments: List<EnvironmentDescriptor>,
    renderer: SettingsRenderer,
    onConnect: () -> Unit,
    onOpenDetails: (EnvironmentDescriptor) -> Unit,
) {
    UiColumn {
        renderer.SectionHeader("Execution environments") {
            renderer.Action(
                label = "Connect",
                onClick = onConnect,
                enabled = true,
                autoFocus = false,
                role = UiActionRole.Secondary,
            )
        }
        if (environments.isEmpty()) {
            UiText("No execution environments available", UiTextRole.Supporting)
        } else {
            environments.forEach { env ->
                key(env.environmentId.value) {
                    val displayName = env.displayName.ifBlank { "Unnamed environment" }
                    renderer.Entry(
                        label = displayName,
                        supportingText = null,
                        trailingText = env.status.settingsLabel(),
                        enabled = true,
                    ) {
                        onOpenDetails(env)
                    }
                }
            }
        }
    }
}

@Composable
public actual fun EnvironmentDetailsContent(
    environment: EnvironmentDescriptor,
    onDismiss: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    frame: EnvironmentDialogFrameSlot,
) {
    val title = environment.displayName.ifBlank { "Environment" }
    frame(title, onDismiss) {
        EnvironmentDetail("Status", environment.status.settingsLabel())
        EnvironmentDetail("Platform", environment.osPlatform.settingsLabel())
        if (environment.hostname.isNotBlank()) {
            EnvironmentDetail("Hostname", environment.hostname)
        }
        environment.lastHeartbeatEpochMillis?.let { epochMillis ->
            EnvironmentDetail("Last heartbeat", Instant.fromEpochMilliseconds(epochMillis).toString())
        }
        EnvironmentDetail(
            "MCP stdio",
            if (environment.capabilities.mcpStdio) "Supported" else "Not supported",
        )
        EnvironmentDetail(
            "Max concurrent calls",
            environment.capabilities.maxConcurrentCalls.toString(),
        )
        EnvironmentDetail(
            "Max frame size",
            formatFrameBytes(environment.capabilities.maxFrameBytes),
        )
        UiActions {
            UiAction("Edit", onClick = onEdit)
            UiAction("Remove", onClick = onDelete, role = UiActionRole.Destructive)
            UiAction("Close", onClick = onDismiss)
        }
    }
}

@Composable
public actual fun EnvironmentEditorContent(
    editor: EnvironmentSettingsDialog.Editing,
    renderer: SettingsRenderer,
    onDisplayNameChange: (String) -> Unit,
    onDismiss: () -> Unit,
    onSave: () -> Unit,
    frame: EnvironmentDialogFrameSlot,
) {
    key(editor.token) {
        frame("Edit environment", onDismiss) {
            renderer.TextField(
                editor.token,
                "Display name",
                editor.displayName,
                autoFocus = true,
                onChange = onDisplayNameChange,
            )
            editor.error?.let { UiText(it, UiTextRole.Error) }
            UiActions {
                UiAction("Cancel", onClick = onDismiss, enabled = !editor.saving)
                UiAction(
                    label = if (editor.saving) "Saving…" else "Save",
                    onClick = onSave,
                    enabled = !editor.saving,
                    role = UiActionRole.Primary,
                )
            }
        }
    }
}

@Composable
public actual fun EnvironmentDeleteContent(
    environment: EnvironmentDescriptor,
    deleting: Boolean,
    error: String?,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
    frame: EnvironmentDialogFrameSlot,
) {
    val name = environment.displayName.ifBlank { "this environment" }
    frame("Remove environment", onDismiss) {
        UiText("Remove '$name'?")
        UiText(
            "Active connections and bound tokens will be revoked immediately, and this environment will be removed.",
            UiTextRole.Supporting,
        )
        error?.let { UiText(it, UiTextRole.Error) }
        UiActions {
            UiAction("Cancel", onClick = onDismiss, enabled = !deleting, autoFocus = true)
            UiAction(
                label = if (deleting) "Removing…" else "Remove",
                onClick = onConfirm,
                enabled = !deleting,
                role = UiActionRole.Destructive,
            )
        }
    }
}

@Composable
public actual fun EnvironmentConnectContent(
    connecting: EnvironmentSettingsDialog.Connecting,
    renderer: SettingsRenderer,
    copyableText: @Composable (value: String, copyLabel: String) -> Unit,
    onDisplayNameChange: (String) -> Unit,
    onForegroundChange: (Boolean) -> Unit,
    onDismiss: () -> Unit,
    onGenerate: () -> Unit,
    frame: EnvironmentDialogFrameSlot,
) {
    key(connecting.token) {
        frame("Connect remote environment", onDismiss) {
            UiText(
                "Generate a single-use 15-minute command to enroll a remote machine and start its daemon.",
                UiTextRole.Supporting,
            )
            renderer.TextField(
                connecting.token,
                "Display name (optional)",
                connecting.displayName,
                autoFocus = true,
                onChange = onDisplayNameChange,
            )
            renderer.Toggle(
                label = "Foreground mode",
                checked = connecting.foreground,
                onChange = onForegroundChange,
                enabled = !connecting.generating,
                supportingText = "Run in foreground instead of installing a background service.",
            )
            connecting.error?.let { UiText(it, UiTextRole.Error) }
            connecting.command?.let { issued ->
                UiText(
                    "Expires at ${issued.expiresAt}. Treat the token as sensitive and do not share it.",
                    UiTextRole.Supporting,
                )
                UiText("Linux / macOS (sh)", UiTextRole.Supporting)
                copyableText(issued.unixCommand, "Copy Unix command")
                UiText("Windows (PowerShell)", UiTextRole.Supporting)
                copyableText(issued.windowsCommand, "Copy PowerShell command")
            }
            UiActions {
                UiAction("Close", onClick = onDismiss, enabled = !connecting.generating)
                UiAction(
                    label = when {
                        connecting.generating -> "Generating…"
                        connecting.command == null -> "Generate command"
                        else -> "Regenerate command"
                    },
                    onClick = onGenerate,
                    enabled = !connecting.generating,
                    role = UiActionRole.Primary,
                )
            }
        }
    }
}

@Composable
private fun EnvironmentDetail(label: String, value: String) {
    UiText("$label: $value", UiTextRole.Supporting)
}

private fun formatFrameBytes(bytes: Int): String = when {
    bytes >= 1024 * 1024 && bytes % (1024 * 1024) == 0 -> "${bytes / (1024 * 1024)} MiB"
    bytes >= 1024 && bytes % 1024 == 0 -> "${bytes / 1024} KiB"
    else -> "$bytes B"
}

private fun EnvironmentStatus.settingsLabel(): String = when (this) {
    EnvironmentStatus.Online -> "Online"
    EnvironmentStatus.Offline -> "Offline"
    EnvironmentStatus.Revoked -> "Revoked"
}

private fun OsPlatform.settingsLabel(): String = when (this) {
    OsPlatform.Linux -> "Linux"
    OsPlatform.Macos -> "macOS"
    OsPlatform.Windows -> "Windows"
}
