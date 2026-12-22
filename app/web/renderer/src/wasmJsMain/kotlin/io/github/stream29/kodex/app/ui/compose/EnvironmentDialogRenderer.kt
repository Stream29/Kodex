package io.github.stream29.kodex.app.ui.compose

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.app.environmentsettings.EnvironmentShellDraft
import io.github.stream29.kodex.app.environmentsettings.EnvironmentSettingsDialog
import io.github.stream29.kodex.cli.settings.EnvironmentConnectContent
import io.github.stream29.kodex.cli.settings.EnvironmentDeleteContent
import io.github.stream29.kodex.cli.settings.EnvironmentDialogRenderer
import io.github.stream29.kodex.cli.settings.EnvironmentEditorContent
import io.github.stream29.kodex.cli.settings.EnvironmentShellDeleteContent
import io.github.stream29.kodex.cli.settings.EnvironmentShellEditorContent
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor

internal fun createComposeEnvironmentDialogRenderer(
    modal: ComposeSettingsModalHost,
): EnvironmentDialogRenderer = ComposeEnvironmentDialogs(modal)

private class ComposeEnvironmentDialogs(
    private val modal: ComposeSettingsModalHost,
) : EnvironmentDialogRenderer {
    @Composable
    override fun Editor(
        editor: EnvironmentSettingsDialog.Editing,
        onDisplayNameChange: (String) -> Unit,
        onDismiss: () -> Unit,
        onSave: () -> Unit,
    ) {
        EnvironmentEditorContent(
            editor = editor,
            renderer = rememberComposeSettingsRenderer(),
            onDisplayNameChange = onDisplayNameChange,
            onDismiss = onDismiss,
            onSave = onSave,
        ) { title, dismiss, content ->
            modal(title, dismiss, "Environment dialog content", null, content)
        }
    }

    @Composable
    override fun Deleting(
        environment: EnvironmentDescriptor,
        deleting: Boolean,
        error: String?,
        onDismiss: () -> Unit,
        onConfirm: () -> Unit,
    ) {
        EnvironmentDeleteContent(
            environment = environment,
            deleting = deleting,
            error = error,
            onDismiss = onDismiss,
            onConfirm = onConfirm,
        ) { title, dismiss, content ->
            modal(title, dismiss, "Environment dialog content", null, content)
        }
    }

    @Composable
    override fun Connecting(
        connecting: EnvironmentSettingsDialog.Connecting,
        onDisplayNameChange: (String) -> Unit,
        onForegroundChange: (Boolean) -> Unit,
        onDismiss: () -> Unit,
        onGenerate: () -> Unit,
    ) {
        val renderer = rememberComposeSettingsRenderer()
        EnvironmentConnectContent(
            connecting = connecting,
            renderer = renderer,
            copyableText = { value, copyLabel -> ComposeCopyableText(renderer, value, copyLabel) },
            onDisplayNameChange = onDisplayNameChange,
            onForegroundChange = onForegroundChange,
            onDismiss = onDismiss,
            onGenerate = onGenerate,
        ) { title, dismiss, content ->
            modal(title, dismiss, "Environment dialog content", null, content)
        }
    }

    @Composable
    override fun ShellEditor(
        editor: EnvironmentSettingsDialog.EditingShell,
        onDraftChange: ((EnvironmentShellDraft) -> EnvironmentShellDraft) -> Unit,
        onDismiss: () -> Unit,
        onSave: () -> Unit,
    ) {
        EnvironmentShellEditorContent(
            editor = editor,
            renderer = rememberComposeSettingsRenderer(),
            onDraftChange = onDraftChange,
            onDismiss = onDismiss,
            onSave = onSave,
        ) { title, dismiss, footer, content ->
            modal(title, dismiss, "Environment dialog content", footer, content)
        }
    }

    @Composable
    override fun DeletingShell(
        deleting: EnvironmentSettingsDialog.DeletingShell,
        onDismiss: () -> Unit,
        onConfirm: () -> Unit,
    ) {
        EnvironmentShellDeleteContent(
            deleting = deleting,
            onDismiss = onDismiss,
            onConfirm = onConfirm,
        ) { title, dismiss, content ->
            modal(title, dismiss, "Environment dialog content", null, content)
        }
    }
}
