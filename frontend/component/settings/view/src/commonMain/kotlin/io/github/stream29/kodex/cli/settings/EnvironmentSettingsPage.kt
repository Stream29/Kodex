package io.github.stream29.kodex.cli.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import io.github.stream29.kodex.app.environmentsettings.EnvironmentShellDraft
import io.github.stream29.kodex.app.environmentsettings.EnvironmentSettingsDialog
import io.github.stream29.kodex.app.environmentsettings.EnvironmentSettingsRoute
import io.github.stream29.kodex.app.environmentsettings.EnvironmentSettingsViewModel
import io.github.stream29.kodex.app.environmentsettings.baseShellNames
import io.github.stream29.kodex.frontend.component.widgets.ui.SettingsRenderer
import io.github.stream29.kodex.rpc.contract.http.ResourceRef
import io.github.stream29.kodex.frontend.component.widgets.ui.TextInputCursorState
import io.github.stream29.kodex.frontend.component.widgets.ui.UiAction
import io.github.stream29.kodex.frontend.component.widgets.ui.UiActionRole
import io.github.stream29.kodex.frontend.component.widgets.ui.UiActions
import io.github.stream29.kodex.frontend.component.widgets.ui.UiBadgeTone
import io.github.stream29.kodex.frontend.component.widgets.ui.UiChoiceOption
import io.github.stream29.kodex.frontend.component.widgets.ui.UiColumn
import io.github.stream29.kodex.frontend.component.widgets.ui.UiEditor
import io.github.stream29.kodex.frontend.component.widgets.ui.UiProse
import io.github.stream29.kodex.frontend.component.widgets.ui.UiText
import io.github.stream29.kodex.frontend.component.widgets.ui.UiTextRole
import io.github.stream29.kodex.frontend.component.widgets.components.formatPopupTimestamp
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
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
    transferAction: ResourceScopeTransferAction?,
) {
    val state = viewModel.state.collectAsState().value
    if (state.closed) return
    key(viewModel) {
        when (val route = state.route) {
            EnvironmentSettingsRoute.Overview -> EnvironmentSettingsContent(
                environments = state.environments,
                renderer = renderer,
                onConnect = if (state.canWrite) viewModel::connect else null,
                onOpenDetails = { viewModel.openDetail(it.environmentId) },
                returnFocusEnvironmentId = state.returnFocusEnvironmentId,
            )
            is EnvironmentSettingsRoute.Detail -> {
                val environment = state.environments.firstOrNull { it.environmentId == route.environmentId }
                if (environment == null) {
                    EnvironmentSettingsContent(
                        environments = state.environments,
                        renderer = renderer,
                        onConnect = if (state.canWrite) viewModel::connect else null,
                        onOpenDetails = { viewModel.openDetail(it.environmentId) },
                        returnFocusEnvironmentId = state.returnFocusEnvironmentId,
                    )
                } else {
                    EnvironmentDetailPageContent(
                        environment = environment,
                        canWrite = state.canWrite && !environment.readOnly,
                        detail = route,
                        renderer = renderer,
                        onEdit = { viewModel.edit(environment.environmentId) },
                        onDelete = { viewModel.requestDelete(environment.environmentId) },
                        onRefreshShells = { viewModel.refreshShells(environment.environmentId) },
                        onAddShell = { viewModel.addShell(environment.environmentId) },
                        onEditShell = { name -> viewModel.editShell(environment.environmentId, name) },
                        onDeleteShell = { name -> viewModel.requestDeleteShell(environment.environmentId, name) },
                        transferAction = transferAction,
                    )
                }
            }
        }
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
    onConnect: (() -> Unit)?,
    onOpenDetails: (EnvironmentDescriptor) -> Unit,
    returnFocusEnvironmentId: EnvironmentId?,
) {
    UiColumn {
        renderer.SectionHeader("Execution environments") {
            if (onConnect != null) renderer.Action(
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
                    val label = env.displayName.takeIf(String::isNotBlank) ?: env.environmentId.value
                    val subtitle = buildList {
                        add(env.osPlatform.settingsLabel())
                        if (onConnect != null && !env.readOnly) env.hostname.takeIf(String::isNotBlank)?.let(::add)
                    }.joinToString(", ")
                    renderer.Entry(
                        label = label,
                        supportingText = subtitle,
                        trailingText = env.status.environmentBadgeLabel(),
                        trailingTone = env.status.environmentBadgeTone(),
                        enabled = true,
                        autoFocus = returnFocusEnvironmentId == env.environmentId,
                        trailingActions = null,
                    ) {
                        onOpenDetails(env)
                    }
                }
            }
        }
    }
}

@Composable
private fun EnvironmentDetailPageContent(
    environment: EnvironmentDescriptor,
    canWrite: Boolean,
    detail: EnvironmentSettingsRoute.Detail,
    renderer: SettingsRenderer,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onRefreshShells: () -> Unit,
    onAddShell: () -> Unit,
    onEditShell: (String) -> Unit,
    onDeleteShell: (String) -> Unit,
    transferAction: ResourceScopeTransferAction?,
) {
    val shellsBusy = detail.loadingShells || detail.refreshingShells
    val catalog = detail.shellCatalog
    UiColumn {
        renderer.Section("Overview") {
            EnvironmentDetail("Status", environment.status.environmentBadgeLabel())
            EnvironmentDetail("Platform", environment.osPlatform.settingsLabel())
            if (canWrite && environment.hostname.isNotBlank()) {
                EnvironmentDetail("Hostname", environment.hostname)
            }
            EnvironmentDetail("Environment ID", environment.environmentId.value)
            environment.lastHeartbeatEpochMillis?.let { epochMillis ->
                EnvironmentDetail(
                    "Last heartbeat",
                    formatPopupTimestamp(Instant.fromEpochMilliseconds(epochMillis), TimeZone.currentSystemDefault()),
                )
            }
            if (canWrite) UiActions {
                renderer.Action(
                    label = "Rename…",
                    onClick = onEdit,
                    enabled = true,
                    autoFocus = false,
                    role = UiActionRole.Normal,
                )
                transferAction?.labelFor(environment.owner)?.let { transferLabel ->
                    renderer.Action(
                        label = transferLabel,
                        onClick = {
                            val label = environment.displayName.takeIf(String::isNotBlank) ?: environment.environmentId.value
                            transferAction.request(label, ResourceRef.Environment(environment.environmentId), environment.owner)
                        },
                        enabled = true,
                        autoFocus = false,
                        role = UiActionRole.Secondary,
                    )
                }
                renderer.Action(
                    label = "Remove",
                    onClick = onDelete,
                    enabled = true,
                    autoFocus = false,
                    role = UiActionRole.Destructive,
                )
            }
        }

        renderer.SectionHeader("Scripts") {
            if (!canWrite) return@SectionHeader
            renderer.Action(
                label = if (detail.refreshingShells) "Refreshing…" else "Refresh",
                onClick = onRefreshShells,
                enabled = environment.status == EnvironmentStatus.Online && !shellsBusy,
                autoFocus = false,
                role = UiActionRole.Secondary,
            )
            renderer.Action(
                label = "Add custom script",
                onClick = onAddShell,
                enabled = !shellsBusy && !catalog?.baseShellNames.isNullOrEmpty(),
                autoFocus = false,
                role = UiActionRole.Secondary,
            )
        }
        if (detail.loadingShells && catalog == null) {
            UiText("Loading scripts…", UiTextRole.Supporting)
        } else if (catalog != null) {
            if (catalog.shells.isEmpty()) {
                UiText("No interpreters or custom scripts found", UiTextRole.Supporting)
            } else {
                catalog.shells.forEach { shell ->
                    key(shell.name) {
                        renderer.Item(
                            label = shell.settingsRowTitle(),
                            supportingText = shell.settingsSupportingText(),
                            enabled = !shellsBusy,
                        ) {
                            if (canWrite && shell.spec is EnvironmentShellSpec.Derived) {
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
        detail.shellError?.let { UiProse(it, UiTextRole.Error) }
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
        frame("Edit environment", { if (!editor.saving) onDismiss() }) {
            renderer.TextField(
                token = editor.token,
                label = "Display name",
                value = editor.displayName,
                autoFocus = true,
                enabled = !editor.saving,
                onSubmit = onSave,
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
    frame("Remove environment", { if (!deleting) onDismiss() }) {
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
        frame("Connect remote environment", { if (!connecting.generating) onDismiss() }) {
            UiText(
                "Generate a single-use 15-minute command to enroll a remote machine and start its daemon.",
                UiTextRole.Supporting,
            )
            renderer.TextField(
                token = connecting.token,
                label = "Display name (optional)",
                value = connecting.displayName,
                autoFocus = true,
                enabled = !connecting.generating,
                onSubmit = onGenerate,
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
    frame: EnvironmentFooterDialogFrameSlot,
) {
    key(editor.token) {
        val draft = editor.draft
        val title = if (editor.originalName == null) "Add custom script" else "Edit custom script"
        val bases = editor.catalog.baseShellNames
        val dismiss = { if (!editor.saving) onDismiss() }
        frame(
            title,
            dismiss,
            {
                UiActions {
                    UiAction("Cancel", onClick = dismiss, enabled = !editor.saving)
                    UiAction(
                        label = if (editor.saving) "Saving…" else "Save",
                        onClick = onSave,
                        enabled = !editor.saving,
                        role = UiActionRole.Primary,
                    )
                }
            },
        ) {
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
                label = "Base interpreter",
                options = bases.map { UiChoiceOption(it, it) },
                selectedKey = draft.base,
                onSelect = { base -> onDraftChange { it.copy(base = base) } },
                enabled = !editor.saving && bases.isNotEmpty(),
                supportingText = when {
                    bases.isEmpty() -> "No built-in interpreters detected. Refresh the scripts list."
                    draft.base !in bases -> "This base interpreter is unavailable. Select another interpreter."
                    else -> null
                },
            )
            ShellScriptField(
                value = draft.script,
                enabled = !editor.saving,
                autoFocus = editor.originalName != null,
                onChange = { value -> onDraftChange { it.copy(script = value) } },
            )
            UiText("Read the original script from the KODEX_CMD environment variable at runtime.", UiTextRole.Supporting)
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
    frame("Delete custom script", { if (!deleting.deleting) onDismiss() }) {
        UiText("Delete custom script '${deleting.shell.name}' from '$envName'?")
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
    val state = remember { TextInputCursorState(value) }
    UiEditor(
        text = value,
        cursorOffset = state.project(value, enabled),
        onChange = { next, offset ->
            if (state.observe(next, offset)) onChange(next)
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
        append("Built-in interpreter · ")
        append(shell.executable)
        if (!shell.version.isNullOrBlank()) append(" (${shell.version})")
    }
    is EnvironmentShellSpec.Derived -> buildString {
        append("Custom script · Base interpreter: ${shell.base}")
        if (!available && !unavailableReason.isNullOrBlank()) append("\n$unavailableReason")
        if (description.isNotBlank()) append("\n$description")
    }
}

private fun OsPlatform.settingsLabel(): String = when (this) {
    OsPlatform.Linux -> "Linux"
    OsPlatform.Macos -> "macOS"
    OsPlatform.Windows -> "Windows"
}

private fun EnvironmentStatus.environmentBadgeLabel(): String = when (this) {
    EnvironmentStatus.Online -> "Online"
    EnvironmentStatus.Offline -> "Offline"
    EnvironmentStatus.Revoked -> "Revoked"
}

private fun EnvironmentStatus.environmentBadgeTone(): UiBadgeTone = when (this) {
    EnvironmentStatus.Online -> UiBadgeTone.Positive
    EnvironmentStatus.Offline, EnvironmentStatus.Revoked -> UiBadgeTone.Error
}
