package io.github.stream29.kodex.cli.settings

import androidx.compose.runtime.*
import io.github.stream29.kodex.app.environmentsettings.EnvironmentSettingsRoute
import io.github.stream29.kodex.app.mcpsettings.McpSettingsRoute
import io.github.stream29.kodex.app.providerssettings.ProvidersRoute
import io.github.stream29.kodex.app.settings.contract.*
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.frontend.component.widgets.ui.*
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.identity.TenantRole
import io.github.stream29.kodex.rpc.models.AccessDeviceRole
import io.github.stream29.kodex.rpc.models.UserNotificationHookKind

@Composable
public actual fun SettingsContent(
    viewModel: SettingsViewModel,
    renderer: SettingsRootRenderer,
    onDismissRequest: () -> Unit,
    onOpenLogin: (GlobalSettingsEffect.OpenLogin) -> Unit,
    capabilities: SettingsHostCapabilities,
) {
    val nav by viewModel.navigation.collectAsState()
    val identity by viewModel.identity.collectAsState()
    val global = viewModel.global
    val login by rememberUpdatedState(onOpenLogin)
    val editable = nav.scope == SettingsScope.User || identity.role == TenantRole.Owner
    val resourceScope = if (nav.scope == SettingsScope.User) ResourceScope.User else ResourceScope.Tenant
    val tab = nav.resourcesTab.takeIf { nav.section == SettingsSectionId.Resources }
    val providerTab = tab == ResourcesTab.Providers || tab == ResourcesTab.Acp
    val loginAvailable = capabilities.providerLogin && editable
    LaunchedEffect(global, loginAvailable, resourceScope, tab) {
        global.effects.collect { effect ->
            if (effect is GlobalSettingsEffect.OpenLogin && effect.scope == resourceScope &&
                loginAvailable && tab == ResourcesTab.Providers
            ) login(effect)
        }
    }
    val entries = remember(nav.scope) {
        SettingsNavRegistry.sections(nav.scope).map { SettingsNavigationEntry(it, it.settingsLabel()) }
    }
    val route: Any = when (tab) {
        ResourcesTab.Providers, ResourcesTab.Acp -> global.providersSettings.state.collectAsState().value.route
            .takeUnless { it == ProvidersRoute.Overview } ?: Unit
        ResourcesTab.Environments ->
            (global.environmentSettings.state.collectAsState().value.route as? EnvironmentSettingsRoute.Detail)?.environmentId ?: Unit
        ResourcesTab.Mcp -> (global.mcpSettings.state.collectAsState().value.route as? McpSettingsRoute.Detail)?.serverName ?: Unit
        null -> Unit
    }
    val profile = nav.section == SettingsSectionId.Profile
    val credentials = profile || tab == ResourcesTab.Environments && route == Unit
    val role = if (profile) AccessDeviceRole.Frontend else AccessDeviceRole.Agent
    val presentation = if (credentials) remember(viewModel, nav, identity.role) {
        AccessPagePresentation(role, resourceScope, editable)
    } else null
    val environments = if (tab == ResourcesTab.Environments) {
        val owner = when (nav.scope) {
            SettingsScope.User -> ResourceOwner.User(identity.userId, identity.tenantId)
            SettingsScope.Tenant -> ResourceOwner.Tenant(identity.tenantId)
        }
        global.environmentSettings.allEnvironments.collectAsState().value.filter { it.owner == owner }
    } else emptyList()
    val access = viewModel.access
    val reveal = if (credentials) access.tokenReveal.collectAsState().value else null
    if (presentation != null) DisposableEffect(presentation) { onDispose(access::dismissTokenReveal) }
    val clear = if (profile) LocalBrowserDataClear.current?.let { action ->
        remember(viewModel, action) { BrowserClearPresentation(viewModel, action) }
    } else null
    if (clear != null) DisposableEffect(clear) { onDispose(clear::dispose) }
    val failure by global.operationFailure.collectAsState()
    val fields = renderer.fields.preferences
    renderer.PreparePage(nav)
    renderer.Frame(
        nav, route, entries, viewModel::navigate, onDismissRequest,
        onEscape = {
            val handled = when (tab) {
                ResourcesTab.Providers, ResourcesTab.Acp -> global.providersSettings.handleEscape()
                ResourcesTab.Environments -> global.environmentSettings.handleEscape()
                ResourcesTab.Mcp -> global.mcpSettings.handleEscape()
                null -> false
            }
            if (!handled) onDismissRequest()
        },
        banner = { failure?.let { renderer.FailureBanner(it, global::dismissOperationFailure) } },
    ) {
        key(viewModel, nav, identity.role) {
            when (nav.section) {
                SettingsSectionId.Profile -> {
                    ProfileIdentityContent(viewModel.governance, identity, fields)
                    AccessSettingsContent(access, renderer.access, checkNotNull(presentation), reveal != null, environments)
                    if (capabilities.sidebarWidths) ApplicationPreferencesContent(global.applicationPreferences, fields, true)
                    if (capabilities.frontendErrorHooks) NotificationHooksContent(
                        viewModel.governance, identity, fields, UserNotificationHookKind.TuiLocalError,
                    )
                    clear?.Section(fields)
                }
                SettingsSectionId.Notifications -> {
                    BrowserPushContent(fields)
                    NotificationHooksContent(viewModel.governance, identity, fields, UserNotificationHookKind.Notification)
                }
                SettingsSectionId.Members -> TenantMembersContent(
                    viewModel.governance, identity, fields, renderer.access, access.backendUrl,
                )
                SettingsSectionId.SharedSettings -> SharedPreferencesContent(viewModel.shared, nav.scope, editable, fields)
                SettingsSectionId.Resources -> when (nav.resourcesTab) {
                    ResourcesTab.Providers, ResourcesTab.Acp -> ProvidersSettingsPage(
                        global.providersSettings, renderer.fields.providers, loginAvailable,
                    )
                    ResourcesTab.Environments -> {
                        EnvironmentSettingsPage(global.environmentSettings, fields)
                        if (presentation != null) AccessSettingsContent(access, renderer.access, presentation, reveal != null, environments)
                    }
                    ResourcesTab.Mcp -> McpSettingsPage(
                        viewModel = global.mcpSettings, renderer = fields, dialogRenderer = renderer.mcp,
                        environments = global.environmentSettings.allEnvironments, loginAvailable = loginAvailable,
                    )
                }
            }
        }
    }
    if (providerTab) {
        ProvidersSettingsDialogHost(
            viewModel = global.providersSettings, renderer = renderer.fields.providers, loginAvailable = loginAvailable,
            frame = { title, dismiss, content -> renderer.Modal(SettingsModalFrame.Providers, title, dismiss, content) },
            footerFrame = { title, dismiss, footer, content ->
                renderer.Modal(SettingsModalFrame.Providers, title, dismiss, footer, content)
            },
            usageResetFrame = { title, dismiss, content -> renderer.Modal(SettingsModalFrame.UsageReset, title, dismiss, content) },
        )
        renderer.Menus(SettingsFieldGroup.Providers)
    } else renderer.Menus(SettingsFieldGroup.Preferences)
    if (presentation != null) {
        AccessDialogHost(access, renderer, presentation, reveal, environments)
        renderer.Menus(SettingsFieldGroup.Access)
    }
    clear?.Confirmation(renderer)
    if (tab == ResourcesTab.Environments) EnvironmentSettingsDialogHost(global.environmentSettings, renderer.environments)
    if (tab == ResourcesTab.Mcp) McpSettingsDialogHost(global.mcpSettings, renderer.mcp, global.environmentSettings.allEnvironments)
}

private const val ClearListedData = "Clear local browser data"

private val BrowserDataClearUi.available: Boolean
    get() = this is BrowserDataClearUi.Idle || this is BrowserDataClearUi.Feedback

private class BrowserClearPresentation(
    private val owner: SettingsViewModel,
    private val action: BrowserDataClearAction,
) {
    private var mounted = true
    private var pending by mutableStateOf<Any?>(null)

    fun dispose() {
        mounted = false
        pending = null
    }

    private fun available(): Boolean = mounted && owner.navigation.value.section == SettingsSectionId.Profile &&
        !owner.global.applicationPreferences.state.value.closed && action.state.value.available

    @Composable
    fun Section(fields: SettingsRenderer) {
        val ui = action.state.collectAsState().value
        if (!ui.available) SideEffect { pending = null }
        fields.Section(title = "Local browser data") {
            UiProse(action.notice, UiTextRole.Supporting)
            when (ui) {
                is BrowserDataClearUi.Feedback -> UiProse(ui.text, ui.role)
                is BrowserDataClearUi.Stopped -> {
                    ui.feedback?.let { UiProse(it.text, it.role) }
                    UiProse(ui.reason, UiTextRole.Error)
                }
                BrowserDataClearUi.Idle, BrowserDataClearUi.Running -> Unit
            }
            fields.Action(
                label = if (ui == BrowserDataClearUi.Running) "Clearing local browser data…" else ClearListedData,
                onClick = { if (pending == null && available()) pending = Any() },
                enabled = ui.available, autoFocus = false, role = UiActionRole.Destructive,
            )
        }
    }

    @Composable
    fun Confirmation(root: SettingsRootRenderer) {
        val ticket = pending ?: return
        key(ticket) {
            var consumed = false
            root.DestructiveConfirm(
                root.fields.preferences, title = "Clear local data for this account?", message = action.notice,
                confirmLabel = ClearListedData,
                onDismiss = {
                    consumed = pending === ticket
                    if (consumed) pending = null
                },
                onConfirm = { if (consumed && available()) action.confirm(owner) },
            )
        }
    }
}

@Composable
internal fun SettingsRootRenderer.DestructiveConfirm(
    actions: SettingsRenderer, title: String, message: String, confirmLabel: String,
    onDismiss: () -> Unit, onConfirm: () -> Unit,
) {
    Modal(SettingsModalFrame.Access, title, onDismiss) {
        UiText(message)
        UiActions {
            actions.Action("Cancel", onDismiss, enabled = true, autoFocus = true, role = UiActionRole.Normal)
            actions.Action(confirmLabel, onClick = {
                onDismiss()
                onConfirm()
            }, enabled = true, autoFocus = false, role = UiActionRole.Destructive)
        }
    }
}

public actual fun EnvironmentDescriptor.settingsDisplayLabel(): String {
    val name = displayName.takeIf(String::isNotBlank) ?: environmentId.value
    return when (status) {
        EnvironmentStatus.Online -> name
        EnvironmentStatus.Offline -> "$name (offline)"
        EnvironmentStatus.Revoked -> "$name (revoked)"
    }
}

public actual fun SettingsSectionId.settingsLabel(): String = when (this) {
    SettingsSectionId.Profile -> "Profile"
    SettingsSectionId.Notifications -> "Notifications"
    SettingsSectionId.Members -> "Members"
    SettingsSectionId.SharedSettings -> "Shared settings"
    SettingsSectionId.Resources -> "Resources"
}
