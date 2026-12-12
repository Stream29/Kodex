package io.github.stream29.kodex.cli.settings

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.app.mcpsettings.*
import io.github.stream29.kodex.app.settings.contract.McpServerSettingsState
import io.github.stream29.kodex.app.ui.SettingsRenderer
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import kotlinx.coroutines.flow.StateFlow

public typealias McpDialogFrameSlot = @Composable (title: String, onDismiss: () -> Unit, content: @Composable () -> Unit) -> Unit
public enum class McpChoiceField { Transport, TargetEnvironment }

/** Mounts shared forms only; modal geometry, menu anchors and scrolling stay in the renderer. */
public interface McpDialogRenderer {
    @Composable
    public fun Editor(
        editor: McpSettingsDialog.Editing,
        environments: List<EnvironmentDescriptor>,
        onDraftChange: ((McpEditorDraft) -> McpEditorDraft) -> Unit,
        onDismiss: () -> Unit,
        onSave: () -> Unit,
    ): Unit

    @Composable
    public fun Details(
        server: McpServerSettingsState,
        environments: List<EnvironmentDescriptor>,
        operationError: String?,
        settingEnabled: Boolean,
        onDismiss: () -> Unit,
        onEdit: () -> Unit,
        onDelete: () -> Unit,
        onSetEnabled: () -> Unit,
        onLogin: () -> Unit,
        onCancelLogin: () -> Unit,
        onLogout: () -> Unit,
        onReconnect: () -> Unit,
        manualAuthorization: McpManualAuthorization?,
    ): Unit

    @Composable
    public fun Deleting(
        server: McpServerSettingsState,
        error: String?,
        deleting: Boolean,
        onDismiss: () -> Unit,
        onConfirm: () -> Unit,
    ): Unit
}

@Composable
public expect fun McpSettingsPage(
    viewModel: McpSettingsViewModel,
    renderer: SettingsRenderer,
): Unit

@Composable
public expect fun McpSettingsDialogHost(
    viewModel: McpSettingsViewModel,
    renderer: McpDialogRenderer,
    environments: StateFlow<List<EnvironmentDescriptor>>,
): Unit

@Composable
public expect fun McpSettingsContent(
    servers: List<McpServerSettingsState>,
    renderer: SettingsRenderer,
    onAdd: () -> Unit,
    onOpenDetails: (McpServerSettingsState) -> Unit,
): Unit

/**
 * One consumer for the entire exact Settings owner, retained across temporary Login and return.
 * A failed launcher exposes the exact still-active attempt for manual opening. Cancellation
 * releases only the captured effect; launcher acceptance is not authentication completion.
 */
@Composable
public expect fun McpSettingsEffects(
    viewModel: McpSettingsViewModel,
    openUrl: suspend (String) -> Boolean,
): Unit

@Composable
public expect fun McpEditorContent(
    editor: McpSettingsDialog.Editing,
    renderer: PasswordSettingsRenderer,
    environments: List<EnvironmentDescriptor>,
    onDraftChange: ((McpEditorDraft) -> McpEditorDraft) -> Unit,
    onDismiss: () -> Unit,
    onSave: () -> Unit,
    frame: McpDialogFrameSlot,
): Unit

@Composable
public expect fun McpDetailsContent(
    server: McpServerSettingsState,
    environments: List<EnvironmentDescriptor> = emptyList(),
    operationError: String? = null,
    settingEnabled: Boolean = false,
    onDismiss: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onSetEnabled: () -> Unit,
    onLogin: () -> Unit,
    onCancelLogin: () -> Unit,
    onLogout: () -> Unit,
    onReconnect: () -> Unit,
    loginAvailable: Boolean = true,
    manualAuthorization: McpManualAuthorization? = null,
    frame: McpDialogFrameSlot,
): Unit

@Composable
public expect fun McpDeleteContent(
    server: McpServerSettingsState,
    error: String?,
    deleting: Boolean = false,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
    frame: McpDialogFrameSlot,
): Unit
