package io.github.stream29.kodex.cli.settings

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.app.mcpsettings.*
import io.github.stream29.kodex.app.settings.contract.McpServerSettingsState
import io.github.stream29.kodex.frontend.component.widgets.ui.SettingsRenderer
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import kotlinx.coroutines.flow.StateFlow

public typealias McpDialogFrameSlot = @Composable (title: String, onDismiss: () -> Unit, content: @Composable () -> Unit) -> Unit
public typealias McpFooterDialogFrameSlot =
    @Composable (title: String, onDismiss: () -> Unit, footer: @Composable () -> Unit, content: @Composable () -> Unit) -> Unit
public enum class McpChoiceField { Transport, TargetEnvironment }

/** Mounts shared MCP forms and host-specific manual authorization / clipboard leaves. */
public interface McpDialogRenderer {
    @Composable
    public fun Editor(
        editor: McpSettingsDialog.Editing,
        environments: List<EnvironmentDescriptor>,
        isReadOnly: () -> Boolean,
        onDraftChange: ((McpEditorDraft) -> McpEditorDraft) -> Unit,
        onDismiss: () -> Unit,
        onSave: () -> Unit,
    ): Unit

    @Composable
    public fun Deleting(
        server: McpServerSettingsState,
        error: String?,
        deleting: Boolean,
        onDismiss: () -> Unit,
        onConfirm: () -> Unit,
    ): Unit

    /** Renders host-specific manual OAuth authorization controls inside MCP L2 in-page detail. */
    @Composable
    public fun ManualAuthorization(
        authorization: McpManualAuthorization,
        showCancel: Boolean,
    ): Unit

    /** Compact one-click copy action for diagnostics and commands on the active host. */
    @Composable
    public fun CopyAction(
        label: String,
        value: String,
    ): Unit
}

@Composable
public expect fun McpSettingsPage(
    viewModel: McpSettingsViewModel,
    renderer: SettingsRenderer,
    dialogRenderer: McpDialogRenderer,
    environments: StateFlow<List<EnvironmentDescriptor>>,
    loginAvailable: Boolean = true,
    transferAction: ResourceScopeTransferAction? = null,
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
    environments: List<EnvironmentDescriptor>,
    pendingServers: Set<String>,
    reconnectingServers: Set<String>,
    returnFocusServerName: String?,
    renderer: SettingsRenderer,
    onAdd: (() -> Unit)?,
    onOpenDetails: (McpServerSettingsState) -> Unit,
    onSetEnabled: (McpServerSettingsState, Boolean) -> Unit,
    onReconnect: (McpServerSettingsState) -> Unit,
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
    isReadOnly: () -> Boolean,
    onDraftChange: ((McpEditorDraft) -> McpEditorDraft) -> Unit,
    onDismiss: () -> Unit,
    onSave: () -> Unit,
    frame: McpFooterDialogFrameSlot,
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
