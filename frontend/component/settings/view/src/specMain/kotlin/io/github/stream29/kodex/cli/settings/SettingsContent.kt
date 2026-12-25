package io.github.stream29.kodex.cli.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.staticCompositionLocalOf
import io.github.stream29.kodex.app.sessionrename.contract.SessionRenameViewModel
import io.github.stream29.kodex.app.settings.contract.SettingsPage
import io.github.stream29.kodex.app.settings.contract.SettingsViewModel
import io.github.stream29.kodex.frontend.component.widgets.ui.SettingsRenderer
import io.github.stream29.kodex.frontend.component.widgets.ui.UiTextRole
import io.github.stream29.kodex.app.workingdirectory.contract.WorkingDirectoryViewModel
import io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import kotlinx.coroutines.flow.StateFlow

/** Only a published workspace provides this action. Replace the instance to revoke outstanding confirmations. */
public val LocalBrowserDataClear: ProvidableCompositionLocal<BrowserDataClearAction?> =
    compositionLocalOf<BrowserDataClearAction?> { null }

/** Reference identity, with display state shared across Settings openings in this workspace. */
public interface BrowserDataClearAction {
    public val notice: String
    public val state: StateFlow<BrowserDataClearUi>

    /**
     * Called synchronously on the workspace dispatcher. Borrow [owner] only for admission;
     * reject stale callers without side effects. Returning does not indicate success.
     */
    public fun confirm(owner: SettingsViewModel): Unit
}

public sealed interface BrowserDataClearUi {
    public data object Idle : BrowserDataClearUi
    public data object Running : BrowserDataClearUi
    public data class Feedback(public val text: String, public val role: UiTextRole) : BrowserDataClearUi
    public data class Stopped(public val reason: String, public val feedback: Feedback?) : BrowserDataClearUi
}

public data class LocalClientSignOut(
    public val notice: String,
    public val confirm: (() -> Unit)? = null,
    public val state: StateFlow<LocalClientSignOutState>? = null,
)

public data class LocalClientSignOutState(public val pending: Boolean = false, public val error: String? = null)

/** Optional local host action; unrelated to the server's Access management or browser logout. */
public val LocalClientSignOutAction: ProvidableCompositionLocal<LocalClientSignOut?> =
    staticCompositionLocalOf { null }

public data class SettingsPageFields(
    public val preferences: SettingsRenderer,
    public val title: SettingsRenderer,
    public val defaults: SettingsRenderer,
    public val session: SettingsRenderer,
    public val providers: PasswordSettingsRenderer,
)

public data class SettingsNavigationEntry(public val page: SettingsPage, public val label: String)
public enum class SettingsFieldGroup { Preferences, Title, Defaults, Session, Providers, Access }
public enum class SettingsModalFrame { ContextSource, Providers, UsageReset, Access }

/** Actual host adapter readiness, not mutable Settings or backend authorization. */
public data class SettingsHostCapabilities(
    public val directoryBrowsing: Boolean = true,
    public val contextPathEditing: Boolean = true,
    public val providerLogin: Boolean = true,
    public val frontendErrorHooks: Boolean = true,
    public val sidebarWidths: Boolean = true,
)

/** Renderer state and component frames only; no Settings child ownership or page authority. */
public interface SettingsRootRenderer {
    public val fields: SettingsPageFields
    public val hooks: HookDialogRenderer
    public val mcp: McpDialogRenderer
    public val environments: EnvironmentDialogRenderer
    public val access: AccessSettingsRenderer
    public val frontendErrorHooksLabel: String

    @Composable
    public fun Frame(
        selectedPage: SettingsPage,
        navigation: List<SettingsNavigationEntry>,
        onSelect: (SettingsPage) -> Unit,
        onDismiss: () -> Unit,
        banner: @Composable () -> Unit,
        content: @Composable () -> Unit,
    )

    @Composable
    public fun Frame(
        selectedPage: SettingsPage,
        routeKey: Any,
        navigation: List<SettingsNavigationEntry>,
        onSelect: (SettingsPage) -> Unit,
        onDismiss: () -> Unit,
        onEscape: () -> Unit,
        banner: @Composable () -> Unit,
        content: @Composable () -> Unit,
    )

    /** Clears renderer-only menu/focus state when the selected page changes. */
    @Composable
    public fun PreparePage(page: SettingsPage)

    @Composable public fun Menus(group: SettingsFieldGroup)
    @Composable public fun FailureBanner(
        failure: io.github.stream29.kodex.app.settings.contract.SettingsOperationFailure,
        onDismiss: () -> Unit,
    )
    @Composable public fun Modal(
        kind: SettingsModalFrame,
        title: String,
        onDismiss: () -> Unit,
        content: @Composable () -> Unit,
    )
    @Composable public fun Modal(
        kind: SettingsModalFrame,
        title: String,
        onDismiss: () -> Unit,
        footer: @Composable () -> Unit,
        content: @Composable () -> Unit,
    )
    @Composable public fun Rename(viewModel: SessionRenameViewModel, onDismiss: () -> Unit)
    @Composable public fun Directory(viewModel: WorkingDirectoryViewModel, onDismiss: () -> Unit)
}

public const val SettingsOperationFailureMessage: String =
    "Could not confirm a Settings operation. Check current values before retrying."

public expect fun SettingsPage.settingsLabel(): String

public expect fun EnvironmentDescriptor.settingsDisplayLabel(): String

/**
 * Shared navigation and child composition. Borrows the exact owner; MCP URL effects
 * must be mounted separately under the retained Settings owner across Login.
 */
@Composable
public expect fun SettingsContent(
    viewModel: SettingsViewModel,
    renderer: SettingsRootRenderer,
    onDismissRequest: () -> Unit,
    onOpenLogin: (OpenAiOAuthTarget) -> Unit,
    capabilities: SettingsHostCapabilities = SettingsHostCapabilities(),
)
