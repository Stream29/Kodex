package io.github.stream29.kodex.cli.settings

import androidx.compose.runtime.*
import io.github.stream29.kodex.app.hooksettings.*
import io.github.stream29.kodex.frontend.component.widgets.ui.*
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.rpc.models.NotificationHook
import io.github.stream29.kodex.rpc.models.NotificationHookType

@Composable
public actual fun HookSettingsPage(
    viewModel: HookSettingsViewModel,
    renderer: SettingsRenderer,
    title: String,
) {
    val state = viewModel.state.collectAsState().value
    if (state.closed) return
    key(viewModel) {
        HookSettingsContent(
            title = title,
            hooks = state.hooks,
            environments = state.environments,
            renderer = renderer,
            onAdd = viewModel::add,
        ) { viewModel.details(it.name) }
    }
}

@Composable
public actual fun HookSettingsContent(
    title: String,
    hooks: List<NotificationHook>,
    environments: List<EnvironmentDescriptor>,
    renderer: SettingsRenderer,
    onAdd: () -> Unit,
    onOpenDetails: (NotificationHook) -> Unit,
) {
    val environmentLabels = remember(environments) {
        environments.associate { it.environmentId.value to it.settingsDisplayLabel() }
    }
    UiColumn {
        renderer.SectionHeader(title) {
            renderer.Action("Add", onClick = onAdd, enabled = true, autoFocus = false, role = UiActionRole.Secondary)
        }
        if (hooks.isEmpty()) UiText("None configured", UiTextRole.Supporting)
        hooks.forEach { hook ->
            key(hook.name) {
                val envLabel = environmentLabels[hook.environmentId] ?: hook.environmentId
                val commandPreview = hook.command.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty().let {
                    if (hook.command.contains('\n')) "$it …" else it
                }
                val supporting = if (commandPreview.isNotEmpty()) "$envLabel: $commandPreview" else envLabel
                val triggers = hook.types.joinToString(", ") { it.settingsLabel() }
                renderer.Entry(
                    label = hook.name,
                    supportingText = supporting,
                    trailingText = triggers,
                    trailingTone = UiBadgeTone.Neutral,
                    enabled = true,
                    autoFocus = false,
                    trailingActions = null,
                ) {
                    onOpenDetails(hook)
                }
            }
        }
    }
}

@Composable
public actual fun HookSettingsDialogHost(viewModel: HookSettingsViewModel, renderer: HookDialogRenderer) {
    val state = viewModel.state.collectAsState().value
    if (state.closed) return
    when (val dialog = state.dialog) {
        HookSettingsDialog.Hidden -> Unit
        is HookSettingsDialog.Details -> key(viewModel, dialog.token) {
            renderer.Details(
                dialog.hook, state.environments, dialog.error,
                { viewModel.dismiss(dialog.token) }, { viewModel.edit(dialog.token) }, { viewModel.requestDelete(dialog.token) },
            )
        }
        is HookSettingsDialog.Editing -> key(viewModel, dialog.token) {
            renderer.Editor(
                dialog, state.supportedTypes, state.environments, { viewModel.updateDraft(dialog.token, it) },
                { viewModel.dismiss(dialog.token) }, { viewModel.save(dialog.token) },
            )
        }
        is HookSettingsDialog.Deleting -> key(viewModel, dialog.token) {
            renderer.Deleting(dialog.original, dialog.error, dialog.deleting, { viewModel.dismiss(dialog.token) }, { viewModel.confirmDelete(dialog.token) })
        }
    }
}

@Composable
public actual fun HookEditorContent(
    editor: HookSettingsDialog.Editing,
    renderer: SettingsRenderer,
    supportedTypes: Set<NotificationHookType>,
    environments: List<EnvironmentDescriptor>,
    onDraftChange: ((HookEditorDraft) -> HookEditorDraft) -> Unit,
    onDismiss: () -> Unit,
    onSave: () -> Unit,
    frame: HookFooterDialogFrameSlot,
) {
    key(editor.token) {
        val draft = editor.draft
        val options = environments.filter { it.status != EnvironmentStatus.Revoked }.map { environment ->
            UiChoiceOption(environment.environmentId.value, environment.settingsDisplayLabel())
        }
        val selectedEnv = draft.environmentId.trim()
        val dismiss = { if (!editor.saving) onDismiss() }
        frame(
            if (editor.originalName == null) "Add Hook" else "Edit Hook",
            dismiss,
            {
                UiActions {
                    UiAction("Cancel", onClick = dismiss, enabled = !editor.saving)
                    UiAction(
                        if (editor.saving) "Saving…" else "Save",
                        onClick = onSave,
                        enabled = !editor.saving,
                        role = UiActionRole.Primary,
                    )
                }
            },
        ) {
            renderer.TextField(editor.token, "Name", draft.name, autoFocus = true) { value ->
                onDraftChange { it.copy(name = value) }
            }
            renderer.Choice(
                "TargetEnvironment",
                "Target environment",
                options,
                selectedKey = when {
                    selectedEnv.isEmpty() -> "Select an environment"
                    options.any { it.key == selectedEnv } -> selectedEnv
                    else -> environments.firstOrNull { it.environmentId.value == selectedEnv }?.settingsDisplayLabel()
                        ?: "$selectedEnv (unavailable)"
                },
                onSelect = { value -> onDraftChange { it.copy(environmentId = value) } },
                enabled = !editor.saving && options.isNotEmpty(),
                supportingText = if (options.isEmpty()) "No registered environments are available." else null,
            )
            UiText("Types:")
            NotificationHookType.entries.filter { it in supportedTypes }.forEach { type ->
                key(type) {
                    renderer.Toggle(
                        label = type.settingsLabel(),
                        checked = type in draft.types,
                        onChange = {
                            onDraftChange { current ->
                                current.copy(types = if (type in current.types) current.types - type else current.types + type)
                            }
                        },
                        enabled = !editor.saving,
                        supportingText = null,
                    )
                }
            }
            renderer.TextField(editor.token, "Command", draft.command, autoFocus = false) { value ->
                onDraftChange { it.copy(command = value) }
            }
            editor.error?.let { UiProse(it, UiTextRole.Error) }
        }
    }
}

@Composable
public actual fun HookDetailsContent(
    hook: NotificationHook,
    environments: List<EnvironmentDescriptor>,
    operationError: String?,
    onDismiss: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    frame: @Composable (title: String, onDismiss: () -> Unit, content: @Composable () -> Unit) -> Unit,
) {
    val environmentLabel = environments.firstOrNull { it.environmentId.value == hook.environmentId }
        ?.settingsDisplayLabel() ?: hook.environmentId
    frame(hook.name, onDismiss) {
        UiText("Target environment: $environmentLabel", UiTextRole.Supporting)
        UiText("Types: ${hook.types.joinToString { it.settingsLabel() }}", UiTextRole.Supporting)
        UiText("Command", UiTextRole.Supporting)
        UiCodeBlock(hook.command, UiTextRole.Body)
        operationError?.let { UiProse(it, UiTextRole.Error) }
        UiActions {
            UiAction("Close", onClick = onDismiss)
            UiAction("Edit", onClick = onEdit)
            UiAction("Delete", onClick = onDelete, role = UiActionRole.Destructive)
        }
    }
}

@Composable
public actual fun HookDeleteContent(
    hook: NotificationHook, error: String?, deleting: Boolean, onDismiss: () -> Unit, onConfirm: () -> Unit,
    frame: @Composable (title: String, onDismiss: () -> Unit, content: @Composable () -> Unit) -> Unit,
) {
    frame("Delete Hook", { if (!deleting) onDismiss() }) {
        UiText("Delete '${hook.name}'?")
        error?.let { UiProse(it, UiTextRole.Error) }
        UiActions {
            UiAction("Cancel", onClick = onDismiss, enabled = !deleting, autoFocus = true)
            UiAction(if (deleting) "Deleting…" else "Delete", onClick = onConfirm,
                enabled = !deleting, role = UiActionRole.Destructive)
        }
    }
}

internal fun NotificationHookType.settingsLabel(): String = when (this) {
    NotificationHookType.StopAssistantMessage -> "Assistant message"
    NotificationHookType.AskUserCreated -> "Ask user created"
    NotificationHookType.StopUnhandledError -> "Unhandled error"
}
