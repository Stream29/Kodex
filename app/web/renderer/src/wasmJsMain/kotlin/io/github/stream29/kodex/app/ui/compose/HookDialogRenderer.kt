package io.github.stream29.kodex.app.ui.compose

import androidx.compose.runtime.*
import io.github.stream29.kodex.app.hooksettings.*
import io.github.stream29.kodex.cli.settings.*
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.rpc.models.NotificationHook
import io.github.stream29.kodex.rpc.models.NotificationHookType

@Composable
public actual fun rememberComposeHookDialogRenderer(): HookDialogRenderer = remember {
    createComposeHookDialogRenderer { title, dismiss, description, footer, content ->
        ComposeSettingsModalFrame(title, dismiss, description, footer = footer, content = content)
    }
}

internal fun createComposeHookDialogRenderer(
    modal: ComposeSettingsModalHost,
): HookDialogRenderer = ComposeHookDialogs(modal)

private class ComposeHookDialogs(
    private val modal: ComposeSettingsModalHost,
) : HookDialogRenderer {
    @Composable override fun Editor(
        editor: HookSettingsDialog.Editing, supportedTypes: Set<NotificationHookType>,
        environments: List<EnvironmentDescriptor>,
        onDraftChange: ((HookEditorDraft) -> HookEditorDraft) -> Unit, onDismiss: () -> Unit, onSave: () -> Unit,
    ) {
        HookEditorContent(editor, rememberComposeSettingsRenderer(), supportedTypes, environments, onDraftChange, onDismiss, onSave) { title, dismiss, footer, content ->
            modal(title, dismiss, "Hook dialog content", footer, content)
        }
    }
    @Composable override fun Details(
        hook: NotificationHook, environments: List<EnvironmentDescriptor>, operationError: String?,
        onDismiss: () -> Unit, onEdit: () -> Unit, onDelete: () -> Unit,
    ) {
        HookDetailsContent(hook, environments, operationError, onDismiss, onEdit, onDelete) { title, dismiss, content ->
            modal(title, dismiss, "Hook dialog content", null, content)
        }
    }
    @Composable override fun Deleting(
        hook: NotificationHook, error: String?, deleting: Boolean, onDismiss: () -> Unit, onConfirm: () -> Unit,
    ) {
        HookDeleteContent(hook, error, deleting, onDismiss, onConfirm) { title, dismiss, content ->
            modal(title, dismiss, "Hook dialog content", null, content)
        }
    }
}
