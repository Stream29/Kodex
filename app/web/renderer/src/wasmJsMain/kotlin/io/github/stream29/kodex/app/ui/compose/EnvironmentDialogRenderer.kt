package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.app.environmentsettings.EnvironmentShellDraft
import io.github.stream29.kodex.app.environmentsettings.EnvironmentSettingsDialog
import io.github.stream29.kodex.app.ui.UiText
import io.github.stream29.kodex.app.ui.UiTextRole
import io.github.stream29.kodex.app.ui.compose.EditorDialog as Dialog
import io.github.stream29.kodex.cli.settings.EnvironmentConnectContent
import io.github.stream29.kodex.cli.settings.EnvironmentDeleteContent
import io.github.stream29.kodex.cli.settings.EnvironmentDetailsContent
import io.github.stream29.kodex.cli.settings.EnvironmentDialogRenderer
import io.github.stream29.kodex.cli.settings.EnvironmentEditorContent
import io.github.stream29.kodex.cli.settings.EnvironmentShellDeleteContent
import io.github.stream29.kodex.cli.settings.EnvironmentShellEditorContent
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor

@Composable
internal fun rememberComposeEnvironmentDialogRenderer(): EnvironmentDialogRenderer =
    remember { ComposeEnvironmentDialogs() }

private class ComposeEnvironmentDialogs : EnvironmentDialogRenderer {
    @Composable
    override fun Details(
        details: EnvironmentSettingsDialog.Details,
        onDismiss: () -> Unit,
        onEdit: () -> Unit,
        onDelete: () -> Unit,
        onRefreshShells: () -> Unit,
        onSetDefaultShell: (String?) -> Unit,
        onAddShell: () -> Unit,
        onEditShell: (String) -> Unit,
        onDeleteShell: (String) -> Unit,
    ) {
        EnvironmentDetailsContent(
            details = details,
            renderer = rememberComposeSettingsRenderer(),
            onDismiss = onDismiss,
            onEdit = onEdit,
            onDelete = onDelete,
            onRefreshShells = onRefreshShells,
            onSetDefaultShell = onSetDefaultShell,
            onAddShell = onAddShell,
            onEditShell = onEditShell,
            onDeleteShell = onDeleteShell,
        ) { title, dismiss, content ->
            EnvironmentDialogFrame(title, dismiss, content)
        }
    }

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
            EnvironmentDialogFrame(title, dismiss, content)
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
            EnvironmentDialogFrame(title, dismiss, content)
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
            EnvironmentDialogFrame(title, dismiss, content)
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
        ) { title, dismiss, content ->
            EnvironmentDialogFrame(title, dismiss, content)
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
            EnvironmentDialogFrame(title, dismiss, content)
        }
    }
}

@Composable
private fun EnvironmentDialogFrame(
    title: String,
    onDismiss: () -> Unit,
    body: @Composable () -> Unit,
) {
    Dialog(onDismissRequest = onDismiss) {
        Surface(
            modifier = Modifier.semantics { paneTitle = title },
            shape = RoundedCornerShape(8.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            Box(Modifier.widthIn(max = 640.dp).heightIn(max = 560.dp).padding(12.dp)) {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    UiText(title, UiTextRole.Title, maximumLines = 2)
                    Column(
                        Modifier.weight(1f, fill = false)
                            .semantics { contentDescription = "Environment dialog content" }
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) { body() }
                }
            }
        }
    }
}
