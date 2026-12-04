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
import io.github.stream29.kodex.app.environmentsettings.EnvironmentSettingsDialog
import io.github.stream29.kodex.app.ui.UiText
import io.github.stream29.kodex.app.ui.UiTextRole
import io.github.stream29.kodex.app.ui.compose.EditorDialog as Dialog
import io.github.stream29.kodex.cli.settings.EnvironmentConnectContent
import io.github.stream29.kodex.cli.settings.EnvironmentDeleteContent
import io.github.stream29.kodex.cli.settings.EnvironmentDetailsContent
import io.github.stream29.kodex.cli.settings.EnvironmentDialogRenderer
import io.github.stream29.kodex.cli.settings.EnvironmentEditorContent
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor

@Composable
internal fun rememberComposeEnvironmentDialogRenderer(): EnvironmentDialogRenderer =
    remember { ComposeEnvironmentDialogs() }

private class ComposeEnvironmentDialogs : EnvironmentDialogRenderer {
    @Composable
    override fun Details(
        environment: EnvironmentDescriptor,
        onDismiss: () -> Unit,
        onEdit: () -> Unit,
        onDelete: () -> Unit,
    ) {
        EnvironmentDetailsContent(environment, onDismiss, onEdit, onDelete) { title, dismiss, content ->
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
    override fun CopyableText(value: String, copyLabel: String) {
        ComposeCopyableText(rememberComposeSettingsRenderer(), value, copyLabel)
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
            shape = RoundedCornerShape(4.dp),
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
