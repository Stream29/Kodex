package io.github.stream29.kodex.cli.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import io.github.stream29.kodex.app.environmentsettings.EnvironmentShellDraft
import io.github.stream29.kodex.app.environmentsettings.EnvironmentSettingsDialog
import io.github.stream29.kodex.app.environmentsettings.EnvironmentSettingsViewModel
import io.github.stream29.kodex.app.environmentsettings.baseShellNames
import io.github.stream29.kodex.app.ui.SettingsRenderer
import io.github.stream29.kodex.app.ui.UiAction
import io.github.stream29.kodex.app.ui.UiActionRole
import io.github.stream29.kodex.app.ui.UiActions
import io.github.stream29.kodex.app.ui.UiChoiceOption
import io.github.stream29.kodex.app.ui.UiColumn
import io.github.stream29.kodex.app.ui.UiEditor
import io.github.stream29.kodex.app.ui.UiProse
import io.github.stream29.kodex.app.ui.UiText
import io.github.stream29.kodex.app.ui.UiTextRole
import io.github.stream29.kodex.cli.components.formatPopupTimestamp
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.rpc.models.EnvironmentShellDescriptor
import io.github.stream29.kodex.rpc.models.EnvironmentShellSpec
import kotlinx.datetime.TimeZone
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
                details = dialog,
                onDismiss = { viewModel.dismiss(dialog.token) },
                onEdit = { viewModel.edit(dialog.token) },
                onDelete = { viewModel.requestDelete(dialog.token) },
                onRefreshShells = { viewModel.refreshShells(dialog.token) },
                onAddShell = { viewModel.addShell(dialog.token) },
                onEditShell = { name -> viewModel.editShell(dialog.token, name) },
                onDeleteShell = { name -> viewModel.requestDeleteShell(dialog.token, name) },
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
        is EnvironmentSettingsDialog.EditingShell -> key(viewModel, dialog.token) {
            renderer.ShellEditor(
                editor = dialog,
                onDraftChange = { transform -> viewModel.updateShellDraft(dialog.token, transform) },
                onDismiss = { viewModel.dismiss(dialog.token) },
                onSave = { viewModel.saveShell(dialog.token) },
            )
        }
        is EnvironmentSettingsDialog.DeletingShell -> key(viewModel, dialog.token) {
            renderer.DeletingShell(
                deleting = dialog,
                onDismiss = { viewModel.dismiss(dialog.token) },
                onConfirm = { viewModel.confirmDeleteShell(dialog.token) },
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
                    renderer.Entry(
                        label = env.settingsDisplayLabel(),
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
    details: EnvironmentSettingsDialog.Details,
    renderer: SettingsRenderer,
    onDismiss: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onRefreshShells: () -> Unit,
    onAddShell: () -> Unit,
    onEditShell: (String) -> Unit,
    onDeleteShell: (String) -> Unit,
    frame: EnvironmentDialogFrameSlot,
) {
    val environment = details.environment
    val title = environment.displayName.ifBlank { "Environment" }
    val shellsBusy = details.loadingShells || details.refreshingShells
    val catalog = details.shellCatalog
    frame(title, onDismiss) {
        when (environment.status) {
            EnvironmentStatus.Online -> Unit
            EnvironmentStatus.Offline -> EnvironmentDetail("Status", "Offline")
            EnvironmentStatus.Revoked -> EnvironmentDetail("Status", "Revoked")
        }
        EnvironmentDetail("Platform", environment.osPlatform.settingsLabel())
        if (environment.hostname.isNotBlank()) {
            EnvironmentDetail("Hostname", environment.hostname)
        }
        environment.lastHeartbeatEpochMillis?.let { epochMillis ->
            EnvironmentDetail(
                "Last heartbeat",
                formatPopupTimestamp(Instant.fromEpochMilliseconds(epochMillis), TimeZone.currentSystemDefault()),
            )
        }
        renderer.SectionHeader("Shells") {
            renderer.Action(
                label = if (details.refreshingShells) "Refreshing…" else "Refresh",
                onClick = onRefreshShells,
                enabled = environment.status == EnvironmentStatus.Online && !shellsBusy,
                autoFocus = false,
                role = UiActionRole.Secondary,
            )
            renderer.Action(
                label = "Add derived shell",
                onClick = onAddShell,
                enabled = !shellsBusy && !catalog?.baseShellNames.isNullOrEmpty(),
                autoFocus = false,
                role = UiActionRole.Secondary,
            )
        }
        if (details.loadingShells && catalog == null) {
            UiText("Loading shells…", UiTextRole.Supporting)
        } else if (catalog != null) {
            if (catalog.shells.isEmpty()) {
                UiText("No shells discovered or registered", UiTextRole.Supporting)
            } else {
                catalog.shells.forEach { shell ->
                    key(shell.name) {
                        renderer.Item(
                            label = shell.settingsRowTitle(),
                            supportingText = shell.settingsSupportingText(),
                            enabled = !shellsBusy,
                        ) {
                            if (shell.spec is EnvironmentShellSpec.Derived) {
                                renderer.Action(
                                    label = "Edit",
                                    onClick = { onEditShell(shell.name) },
                                    enabled = !shellsBusy,
                                    autoFocus = false,
                                    role = UiActionRole.Normal,
                                )
                                renderer.Action(
                                    label = "Delete",
                                    onClick = { onDeleteShell(shell.name) },
                                    enabled = !shellsBusy,
                                    autoFocus = false,
                                    role = UiActionRole.Destructive,
                                )
                            }
                        }
                    }
                }
            }
        }
        details.shellError?.let { UiProse(it, UiTextRole.Error) }
        UiActions {
            UiAction("Close", onClick = onDismiss, enabled = !details.refreshingShells)
            UiAction("Edit", onClick = onEdit, enabled = !details.refreshingShells)
            UiAction(
                "Remove",
                onClick = onDelete,
                enabled = !details.refreshingShells,
                role = UiActionRole.Destructive,
            )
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
            editor.error?.let { UiProse(it, UiTextRole.Error) }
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
        error?.let { UiProse(it, UiTextRole.Error) }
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
            connecting.error?.let { UiProse(it, UiTextRole.Error) }
            connecting.command?.let { issued ->
                UiText(
                    "Expires at ${formatPopupTimestamp(issued.expiresAt, TimeZone.currentSystemDefault())}. " +
                        "Do not share the token.",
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
public actual fun EnvironmentShellEditorContent(
    editor: EnvironmentSettingsDialog.EditingShell,
    renderer: SettingsRenderer,
    onDraftChange: ((EnvironmentShellDraft) -> EnvironmentShellDraft) -> Unit,
    onDismiss: () -> Unit,
    onSave: () -> Unit,
    frame: EnvironmentDialogFrameSlot,
) {
    key(editor.token) {
        val draft = editor.draft
        val title = if (editor.originalName == null) "Add derived shell" else "Edit derived shell"
        val bases = editor.catalog.baseShellNames
        frame(title, { if (!editor.saving) onDismiss() }) {
            renderer.TextField(
                token = editor.token,
                label = "Name",
                value = draft.name,
                autoFocus = editor.originalName == null,
                enabled = !editor.saving && editor.originalName == null,
                onSubmit = {},
                onChange = { value -> onDraftChange { it.copy(name = value) } },
            )
            renderer.Choice(
                fieldKey = EnvironmentShellBaseField,
                label = "Base shell",
                options = bases.map { UiChoiceOption(it, it) },
                selectedKey = draft.base,
                onSelect = { base -> onDraftChange { it.copy(base = base) } },
                enabled = !editor.saving && bases.isNotEmpty(),
                supportingText = when {
                    bases.isEmpty() -> "No base shells detected. Refresh the shell list."
                    draft.base !in bases -> "This base shell is unavailable. Select another shell."
                    else -> null
                },
            )
            ShellScriptField(
                value = draft.script,
                enabled = !editor.saving,
                autoFocus = editor.originalName != null,
                onChange = { value -> onDraftChange { it.copy(script = value) } },
            )
            UiText("Read the original command from the KODEX_CMD environment variable at runtime.", UiTextRole.Supporting)
            renderer.TextField(
                token = editor.token,
                label = "Description (optional)",
                value = draft.description,
                autoFocus = false,
                enabled = !editor.saving,
                onSubmit = onSave,
                onChange = { value -> onDraftChange { it.copy(description = value) } },
            )
            editor.error?.let { UiProse(it, UiTextRole.Error) }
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
public actual fun EnvironmentShellDeleteContent(
    deleting: EnvironmentSettingsDialog.DeletingShell,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
    frame: EnvironmentDialogFrameSlot,
) {
    val envName = deleting.environment.displayName.ifBlank { "this environment" }
    frame("Delete derived shell", { if (!deleting.deleting) onDismiss() }) {
        UiText("Delete shell '${deleting.shell.name}' from '$envName'?")
        deleting.error?.let { UiProse(it, UiTextRole.Error) }
        UiActions {
            UiAction("Cancel", onClick = onDismiss, enabled = !deleting.deleting, autoFocus = true)
            UiAction(
                label = if (deleting.deleting) "Deleting…" else "Delete",
                onClick = onConfirm,
                enabled = !deleting.deleting,
                role = UiActionRole.Destructive,
            )
        }
    }
}

@Composable
private fun ShellScriptField(
    value: String,
    enabled: Boolean,
    autoFocus: Boolean,
    onChange: (String) -> Unit,
) {
    val state = remember { MultilineCursorState(value) }
    UiEditor(
        text = value,
        cursorOffset = state.project(value, enabled),
        onChange = { next, offset ->
            if (state.observe(next, offset.coerceIn(0, next.length))) onChange(next)
            null
        },
        onSubmit = { _, _ -> },
        label = "Script",
        enabled = enabled,
        autoFocus = autoFocus,
        multiline = true,
        maximumLines = 6,
        submitKey = SubmitKey.CtrlEnter,
    )
}

private class MultilineCursorState(initialText: String) {
    private var cursor by mutableIntStateOf(initialText.length)
    private var externalText = initialText
    private var observedText = initialText

    fun project(text: String, enabled: Boolean): Int {
        if (text != externalText) {
            externalText = text
            observedText = text
        }
        if (!enabled) observedText = text
        return cursor.coerceIn(0, text.length)
    }

    fun observe(text: String, cursor: Int): Boolean {
        this.cursor = cursor
        if (text == observedText) return false
        observedText = text
        return true
    }
}

@Composable
private fun EnvironmentDetail(label: String, value: String) {
    UiText("$label: $value", UiTextRole.Supporting)
}

private fun EnvironmentShellDescriptor.settingsRowTitle(): String = when (spec) {
    is EnvironmentShellSpec.Direct -> if (isDefault) "$name (default)" else name
    is EnvironmentShellSpec.Derived -> if (available) "$name (available)" else "$name (unavailable)"
}

private fun EnvironmentShellDescriptor.settingsSupportingText(): String = when (val shell = spec) {
    is EnvironmentShellSpec.Direct -> buildString {
        append(shell.executable)
        if (!shell.version.isNullOrBlank()) append(" (${shell.version})")
    }
    is EnvironmentShellSpec.Derived -> buildString {
        append("Base shell: ${shell.base}")
        if (!available && !unavailableReason.isNullOrBlank()) append("\n$unavailableReason")
        if (description.isNotBlank()) append("\n$description")
    }
}

private fun OsPlatform.settingsLabel(): String = when (this) {
    OsPlatform.Linux -> "Linux"
    OsPlatform.Macos -> "macOS"
    OsPlatform.Windows -> "Windows"
}
