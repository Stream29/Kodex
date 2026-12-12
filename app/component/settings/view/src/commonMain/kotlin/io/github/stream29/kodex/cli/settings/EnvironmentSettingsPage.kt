package io.github.stream29.kodex.cli.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import io.github.stream29.kodex.app.environmentsettings.EnvironmentShellDraft
import io.github.stream29.kodex.app.environmentsettings.EnvironmentShellFormMode
import io.github.stream29.kodex.app.environmentsettings.EnvironmentShellLoginChoice
import io.github.stream29.kodex.app.environmentsettings.EnvironmentSettingsDialog
import io.github.stream29.kodex.app.environmentsettings.EnvironmentSettingsViewModel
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
import io.github.stream29.kodex.rpc.models.EnvironmentShellSource
import io.github.stream29.kodex.utils.shellclient.ShellKind
import io.github.stream29.kodex.utils.shellclient.ShellLaunchSpec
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
                onSetDefaultShell = { name -> viewModel.setDefaultShell(dialog.token, name) },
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
    onSetDefaultShell: (String?) -> Unit,
    onAddShell: () -> Unit,
    onEditShell: (String) -> Unit,
    onDeleteShell: (String) -> Unit,
    frame: EnvironmentDialogFrameSlot,
) {
    val environment = details.environment
    val title = environment.displayName.ifBlank { "Environment" }
    val shellsBusy = details.loadingShells || details.refreshingShells || details.updatingDefaultShell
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
        renderer.SectionHeader("Shells") {
            renderer.Action(
                label = if (details.refreshingShells) "Refreshing…" else "Refresh",
                onClick = onRefreshShells,
                enabled = environment.status == EnvironmentStatus.Online && !shellsBusy,
                autoFocus = false,
                role = UiActionRole.Secondary,
            )
            renderer.Action(
                label = "Add shell",
                onClick = onAddShell,
                enabled = !shellsBusy,
                autoFocus = false,
                role = UiActionRole.Secondary,
            )
        }
        val catalog = details.shellCatalog
        if (details.loadingShells && catalog == null) {
            UiText("Loading shells…", UiTextRole.Supporting)
        } else if (catalog != null) {
            val defaultSummary = when {
                catalog.defaultShellOverride != null -> {
                    val hostLabel = catalog.hostDefaultShell ?: "none"
                    "${catalog.defaultShellOverride} (override, host default: $hostLabel)"
                }
                catalog.defaultShell != null -> "${catalog.defaultShell} (host default)"
                else -> "None"
            }
            if (catalog.defaultShellOverride != null) {
                renderer.Item(
                    label = "Default shell: $defaultSummary",
                    supportingText = null,
                    enabled = !shellsBusy,
                ) {
                    renderer.Action(
                        label = "Reset to host default",
                        onClick = { onSetDefaultShell(null) },
                        enabled = !shellsBusy,
                        autoFocus = false,
                        role = UiActionRole.Secondary,
                    )
                }
            } else {
                EnvironmentDetail("Default shell", defaultSummary)
            }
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
                            if (!shell.isDefault && shell.available) {
                                renderer.Action(
                                    label = "Set default",
                                    onClick = { onSetDefaultShell(shell.name) },
                                    enabled = !shellsBusy,
                                    autoFocus = false,
                                    role = UiActionRole.Secondary,
                                )
                            }
                            if (shell.source == EnvironmentShellSource.Registered) {
                                renderer.Action(
                                    label = "Edit",
                                    onClick = { onEditShell(shell.name) },
                                    enabled = !shellsBusy,
                                    autoFocus = false,
                                    role = UiActionRole.Normal,
                                )
                                renderer.Action(
                                    label = "Remove",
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
            UiAction("Close", onClick = onDismiss, enabled = !details.refreshingShells && !details.updatingDefaultShell)
            UiAction("Edit", onClick = onEdit, enabled = !details.refreshingShells && !details.updatingDefaultShell)
            UiAction(
                "Remove",
                onClick = onDelete,
                enabled = !details.refreshingShells && !details.updatingDefaultShell,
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
        val title = if (editor.originalName == null) "Add shell" else "Edit shell '${editor.originalName}'"
        val baseCandidates = editor.catalog.shells.filter { it.name != editor.originalName }
        val modeOptions = listOf(
            UiChoiceOption(EnvironmentShellFormMode.Direct.name, "Direct"),
            UiChoiceOption(EnvironmentShellFormMode.Derived.name, "Derived", enabled = baseCandidates.isNotEmpty()),
        )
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
                fieldKey = EnvironmentShellChoiceField.Mode.name,
                label = "Mode",
                options = modeOptions,
                selectedKey = draft.mode.name,
                onSelect = { key ->
                    val nextMode = EnvironmentShellFormMode.entries.firstOrNull { it.name == key } ?: return@Choice
                    onDraftChange { it.copy(mode = nextMode) }
                },
                enabled = !editor.saving,
                supportingText = if (baseCandidates.isEmpty()) {
                    "Discover or add a direct shell before creating a derived shell."
                } else {
                    null
                },
            )
            when (draft.mode) {
                EnvironmentShellFormMode.Direct -> {
                    renderer.Choice(
                        fieldKey = EnvironmentShellChoiceField.Kind.name,
                        label = "Kind",
                        options = ShellKind.entries.map { UiChoiceOption(it.name, it.settingsLabel()) },
                        selectedKey = draft.kind.name,
                        onSelect = { key ->
                            val nextKind = ShellKind.entries.firstOrNull { it.name == key } ?: return@Choice
                            onDraftChange { it.copy(kind = nextKind) }
                        },
                        enabled = !editor.saving,
                        supportingText = null,
                    )
                    renderer.TextField(
                        token = editor.token,
                        label = "Executable",
                        value = draft.executable,
                        autoFocus = editor.originalName != null,
                        enabled = !editor.saving,
                        onSubmit = {},
                        onChange = { value -> onDraftChange { it.copy(executable = value) } },
                    )
                    MultilineShellField(
                        token = editor.token,
                        fieldId = "args",
                        label = "Arguments (one per line)",
                        value = draft.argsText,
                        enabled = !editor.saving,
                        maximumLines = 4,
                        onChange = { value -> onDraftChange { it.copy(argsText = value) } },
                    )
                    MultilineShellField(
                        token = editor.token,
                        fieldId = "env",
                        label = "Environment variables (KEY=VALUE, one per line)",
                        value = draft.envText,
                        enabled = !editor.saving,
                        maximumLines = 4,
                        onChange = { value -> onDraftChange { it.copy(envText = value) } },
                    )
                    renderer.Choice(
                        fieldKey = EnvironmentShellChoiceField.Login.name,
                        label = "Login mode",
                        options = EnvironmentShellLoginChoice.entries.map { UiChoiceOption(it.name, it.settingsLabel()) },
                        selectedKey = draft.login.name,
                        onSelect = { key ->
                            val nextLogin = EnvironmentShellLoginChoice.entries.firstOrNull { it.name == key } ?: return@Choice
                            onDraftChange { it.copy(login = nextLogin) }
                        },
                        enabled = !editor.saving,
                        supportingText = null,
                    )
                    renderer.TextField(
                        token = editor.token,
                        label = "Description (optional)",
                        value = draft.description,
                        autoFocus = false,
                        enabled = !editor.saving,
                        onSubmit = onSave,
                        onChange = { value -> onDraftChange { it.copy(description = value) } },
                    )
                }
                EnvironmentShellFormMode.Derived -> {
                    val baseOptions = baseCandidates.map { candidate ->
                        UiChoiceOption(candidate.name, "${candidate.name} (${candidate.kind.settingsLabel()})")
                    }
                    val selectedBase = editor.catalog.shells.firstOrNull { it.name == draft.base }
                    val kindLockedToPython = selectedBase?.kind == ShellKind.Python
                    val kindOptions = if (kindLockedToPython) {
                        listOf(UiChoiceOption(ShellKind.Python.name, ShellKind.Python.settingsLabel()))
                    } else {
                        ShellKind.entries.map { UiChoiceOption(it.name, it.settingsLabel()) }
                    }
                    renderer.Choice(
                        fieldKey = EnvironmentShellChoiceField.Base.name,
                        label = "Base shell",
                        options = baseOptions,
                        selectedKey = draft.base.ifBlank { "Select a base shell" },
                        onSelect = { key -> onDraftChange { it.copy(base = key) } },
                        enabled = !editor.saving && baseOptions.isNotEmpty(),
                        supportingText = null,
                    )
                    renderer.Choice(
                        fieldKey = EnvironmentShellChoiceField.Kind.name,
                        label = "Kind",
                        options = kindOptions,
                        selectedKey = if (kindLockedToPython) ShellKind.Python.name else draft.kind.name,
                        onSelect = { key ->
                            val nextKind = ShellKind.entries.firstOrNull { it.name == key } ?: return@Choice
                            onDraftChange { it.copy(kind = nextKind) }
                        },
                        enabled = !editor.saving && !kindLockedToPython,
                        supportingText = if (kindLockedToPython) {
                            "Locked to Python because base shell '${selectedBase.name}' is Python."
                        } else {
                            null
                        },
                    )
                    MultilineShellField(
                        token = editor.token,
                        fieldId = "script",
                        label = "Init script",
                        value = draft.script,
                        enabled = !editor.saving,
                        maximumLines = 6,
                        onChange = { value -> onDraftChange { it.copy(script = value) } },
                    )
                    renderer.TextField(
                        token = editor.token,
                        label = "Description (optional)",
                        value = draft.description,
                        autoFocus = false,
                        enabled = !editor.saving,
                        onSubmit = onSave,
                        onChange = { value -> onDraftChange { it.copy(description = value) } },
                    )
                }
            }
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
    frame("Remove shell", { if (!deleting.deleting) onDismiss() }) {
        UiText("Remove shell '${deleting.shell.name}' from '$envName'?")
        UiText(
            "Derived shells depending on '${deleting.shell.name}' must be removed or updated first.",
            UiTextRole.Supporting,
        )
        deleting.error?.let { UiProse(it, UiTextRole.Error) }
        UiActions {
            UiAction("Cancel", onClick = onDismiss, enabled = !deleting.deleting, autoFocus = true)
            UiAction(
                label = if (deleting.deleting) "Removing…" else "Remove",
                onClick = onConfirm,
                enabled = !deleting.deleting,
                role = UiActionRole.Destructive,
            )
        }
    }
}

@Composable
private fun MultilineShellField(
    token: Any,
    fieldId: String,
    label: String,
    value: String,
    enabled: Boolean,
    maximumLines: Int,
    onChange: (String) -> Unit,
) {
    key(token, fieldId) {
        val state = remember { MultilineCursorState(value) }
        val cursor = state.project(value, enabled)
        UiEditor(
            text = value,
            cursorOffset = cursor,
            onChange = { next, offset ->
                val safeOffset = offset.coerceIn(0, next.length)
                if (state.observe(next, safeOffset)) onChange(next)
                null
            },
            onSubmit = { _, _ -> },
            label = label,
            enabled = enabled,
            autoFocus = false,
            multiline = true,
            maximumLines = maximumLines,
            submitKey = SubmitKey.CtrlEnter,
        )
    }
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

private fun EnvironmentShellDescriptor.settingsRowTitle(): String {
    val badges = buildList {
        add(kind.settingsLabel())
        add(source.settingsLabel())
        if (isDefault) add("default")
        if (!available) add("unavailable")
    }
    return "$name (${badges.joinToString(", ")})"
}

private fun EnvironmentShellDescriptor.settingsSupportingText(): String? {
    val parts = buildList {
        when (val currentSpec = spec) {
            is ShellLaunchSpec.Direct -> {
                val exe = if (!version.isNullOrBlank()) "${currentSpec.executable} ($version)" else currentSpec.executable
                add(exe)
            }
            is ShellLaunchSpec.Derived -> {
                add("Derived from ${currentSpec.base}")
            }
        }
        if (description.isNotBlank()) add(description)
        if (!unavailableReason.isNullOrBlank()) add("Unavailable: $unavailableReason")
    }
    return parts.takeIf { it.isNotEmpty() }?.joinToString(" - ")
}

private fun EnvironmentShellSource.settingsLabel(): String = when (this) {
    EnvironmentShellSource.AutoDetected -> "Auto-detected"
    EnvironmentShellSource.Registered -> "Registered"
}

private fun EnvironmentShellLoginChoice.settingsLabel(): String = when (this) {
    EnvironmentShellLoginChoice.Default -> "Default"
    EnvironmentShellLoginChoice.Login -> "Login shell"
    EnvironmentShellLoginChoice.NonLogin -> "Non-login shell"
}

private fun ShellKind.settingsLabel(): String = when (this) {
    ShellKind.Sh -> "sh"
    ShellKind.Bash -> "bash"
    ShellKind.Zsh -> "zsh"
    ShellKind.Fish -> "fish"
    ShellKind.Nushell -> "nu"
    ShellKind.PowerShell -> "powershell"
    ShellKind.Cmd -> "cmd"
    ShellKind.Python -> "python"
}

private fun formatFrameBytes(bytes: Int): String = when {
    bytes >= 1024 * 1024 && bytes % (1024 * 1024) == 0 -> "${bytes / (1024 * 1024)} MiB"
    bytes >= 1024 && bytes % 1024 == 0 -> "${bytes / 1024} KiB"
    else -> "$bytes B"
}

private fun OsPlatform.settingsLabel(): String = when (this) {
    OsPlatform.Linux -> "Linux"
    OsPlatform.Macos -> "macOS"
    OsPlatform.Windows -> "Windows"
}
