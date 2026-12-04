package io.github.stream29.kodex.cli.settings

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.app.environmentsettings.EnvironmentSettingsDialog
import io.github.stream29.kodex.app.environmentsettings.EnvironmentSettingsViewModel
import io.github.stream29.kodex.app.ui.SettingsRenderer
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor

public typealias EnvironmentDialogFrameSlot =
    @Composable (title: String, onDismiss: () -> Unit, content: @Composable () -> Unit) -> Unit

/** Mounts shared environment forms only; modal geometry and scrolling stay in the renderer. */
public interface EnvironmentDialogRenderer {
    @Composable
    public fun Details(
        environment: EnvironmentDescriptor,
        onDismiss: () -> Unit,
        onEdit: () -> Unit,
        onDelete: () -> Unit,
    ): Unit

    @Composable
    public fun Editor(
        editor: EnvironmentSettingsDialog.Editing,
        onDisplayNameChange: (String) -> Unit,
        onDismiss: () -> Unit,
        onSave: () -> Unit,
    ): Unit

    @Composable
    public fun Deleting(
        environment: EnvironmentDescriptor,
        deleting: Boolean,
        error: String?,
        onDismiss: () -> Unit,
        onConfirm: () -> Unit,
    ): Unit

    @Composable
    public fun Connecting(
        connecting: EnvironmentSettingsDialog.Connecting,
        onDisplayNameChange: (String) -> Unit,
        onForegroundChange: (Boolean) -> Unit,
        onDismiss: () -> Unit,
        onGenerate: () -> Unit,
    ): Unit

    @Composable
    public fun CopyableText(
        value: String,
        copyLabel: String,
    ): Unit
}

@Composable
public expect fun EnvironmentSettingsPage(
    viewModel: EnvironmentSettingsViewModel,
    renderer: SettingsRenderer,
): Unit

@Composable
public expect fun EnvironmentSettingsDialogHost(
    viewModel: EnvironmentSettingsViewModel,
    renderer: EnvironmentDialogRenderer,
): Unit

@Composable
public expect fun EnvironmentSettingsContent(
    environments: List<EnvironmentDescriptor>,
    renderer: SettingsRenderer,
    onConnect: () -> Unit,
    onOpenDetails: (EnvironmentDescriptor) -> Unit,
): Unit

@Composable
public expect fun EnvironmentDetailsContent(
    environment: EnvironmentDescriptor,
    onDismiss: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    frame: EnvironmentDialogFrameSlot,
): Unit

@Composable
public expect fun EnvironmentEditorContent(
    editor: EnvironmentSettingsDialog.Editing,
    renderer: SettingsRenderer,
    onDisplayNameChange: (String) -> Unit,
    onDismiss: () -> Unit,
    onSave: () -> Unit,
    frame: EnvironmentDialogFrameSlot,
): Unit

@Composable
public expect fun EnvironmentDeleteContent(
    environment: EnvironmentDescriptor,
    deleting: Boolean,
    error: String?,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
    frame: EnvironmentDialogFrameSlot,
): Unit

@Composable
public expect fun EnvironmentConnectContent(
    connecting: EnvironmentSettingsDialog.Connecting,
    renderer: SettingsRenderer,
    copyableText: @Composable (value: String, copyLabel: String) -> Unit,
    onDisplayNameChange: (String) -> Unit,
    onForegroundChange: (Boolean) -> Unit,
    onDismiss: () -> Unit,
    onGenerate: () -> Unit,
    frame: EnvironmentDialogFrameSlot,
): Unit
