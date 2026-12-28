package io.github.stream29.kodex.cli.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.staticCompositionLocalOf
import io.github.stream29.kodex.app.settings.contract.GlobalSettingsEffect
import io.github.stream29.kodex.app.settings.contract.SettingsViewModel
import io.github.stream29.kodex.app.workingdirectory.contract.WorkingDirectoryViewModel
import io.github.stream29.kodex.frontend.component.widgets.ui.SettingsRenderer
import io.github.stream29.kodex.frontend.component.widgets.ui.UiTextRole
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.resolveResourceScopeTransfer
import io.github.stream29.kodex.rpc.contract.http.ResourceRef
import kotlinx.coroutines.flow.StateFlow

/** Host-provided intent to request a confirmed ownership transfer between private and tenant scopes. */
public class ResourceScopeTransferAction(
    public val caller: UserContext,
    public val onRequest: (label: String, target: ResourceRef.Selected, targetScope: ResourceScope) -> Unit,
) {
    public fun targetScopeFor(owner: ResourceOwner?): ResourceScope? {
        val candidate = when (owner) {
            is ResourceOwner.User -> ResourceScope.Tenant
            is ResourceOwner.Tenant -> ResourceScope.User
            ResourceOwner.Platform, null -> return null
        }
        return candidate.takeIf { resolveResourceScopeTransfer(caller, owner, it) != null }
    }

    public fun labelFor(owner: ResourceOwner?): String? = when (targetScopeFor(owner)) {
        ResourceScope.Tenant -> "Share to tenant"
        ResourceScope.User -> "Move to private"
        null -> null
    }

    public fun request(label: String, target: ResourceRef.Selected, owner: ResourceOwner?) {
        val targetScope = targetScopeFor(owner) ?: return
        onRequest(label, target, targetScope)
    }
}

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

/** Profile projection only. The host owns draft checks and confirmation beyond Settings. */
public data class BrowserSessionPresentation(
    public val label: String?,
    public val notice: String?,
    public val pending: Boolean,
    public val canRequest: Boolean,
    public val failure: String?,
    public val request: (() -> Unit)?,
)

public val LocalBrowserSession: ProvidableCompositionLocal<BrowserSessionPresentation?> =
    compositionLocalOf { null }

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
    public val providers: PasswordSettingsRenderer,
)

public data class SettingsNavigationEntry(public val page: SettingsSectionId, public val label: String) {
    private val keywords: String = when (page) {
        SettingsSectionId.Profile ->
            "identity security email verification password passkeys browser sessions sign out personal tokens PAT appearance default document preview local browser data cache clear sidebars local errors"
        SettingsSectionId.Notifications -> "browser web push notification hooks alerts"
        SettingsSectionId.Members -> "tenant identity workspace name id people roles invite invitations rbac"
        SettingsSectionId.SharedSettings ->
            "input new line key new session defaults default workspace default model reasoning effort service tier automatic session title " +
                "web search image generation routing provider preferences custom context directories reset all skills rules git root agents home"
        SettingsSectionId.Resources -> "providers compaction environments daemon agent tokens scripts interpreters ACP clients MCP"
    }

    public fun matches(query: String): Boolean {
        val term = query.trim()
        return label.contains(term, ignoreCase = true) || keywords.contains(term, ignoreCase = true)
    }
}

public val ResourcesTab.tabLabel: String
    get() = when (this) {
        ResourcesTab.Providers -> "Providers"
        ResourcesTab.Environments -> "Environments"
        ResourcesTab.Acp -> "ACP clients"
        ResourcesTab.Mcp -> "MCP"
    }

public enum class SettingsFieldGroup { Preferences, Providers, Access }
public enum class SettingsModalFrame { Providers, UsageReset, Access }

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
    public val chrome: SettingsChrome
    public val fields: SettingsPageFields
    public val mcp: McpDialogRenderer
    public val environments: EnvironmentDialogRenderer
    public val access: AccessSettingsRenderer

    @Composable
    public fun Frame(
        selectedPage: SettingsNavState,
        routeKey: Any,
        userLabel: String,
        tenantLabel: String,
        detailTitle: String?,
        navigation: List<SettingsNavigationEntry>,
        onSelect: (SettingsNavState) -> Unit,
        onDismiss: () -> Unit,
        onEscape: () -> Unit,
        banner: @Composable () -> Unit,
        content: @Composable () -> Unit,
    )

    /** Clears renderer-only menu/focus state when the selected page changes. */
    @Composable
    public fun PreparePage(page: SettingsNavState)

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
    @Composable public fun DirectoryPicker(
        viewModel: WorkingDirectoryViewModel,
        onDismissRequest: () -> Unit,
        onSelected: () -> Unit,
    )
}

public const val SettingsOperationFailureMessage: String =
    "Could not confirm a Settings operation. Check current values before retrying."

public expect fun SettingsSectionId.settingsLabel(): String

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
    onOpenLogin: (GlobalSettingsEffect.OpenLogin) -> Unit,
    capabilities: SettingsHostCapabilities = SettingsHostCapabilities(),
)
