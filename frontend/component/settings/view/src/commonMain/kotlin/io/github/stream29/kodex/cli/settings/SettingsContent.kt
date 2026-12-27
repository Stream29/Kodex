package io.github.stream29.kodex.cli.settings

import androidx.compose.runtime.*
import io.github.stream29.kodex.app.environmentsettings.EnvironmentSettingsRoute
import io.github.stream29.kodex.app.mcpsettings.McpSettingsRoute
import io.github.stream29.kodex.app.providerssettings.ProvidersRoute
import io.github.stream29.kodex.app.settings.contract.*
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.frontend.component.widgets.ui.*
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.rpc.models.UserNotificationHookKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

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
    val editable = nav.scope == SettingsScope.User || identity.role.canManageTenant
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
    val detail: Pair<Any, String>? = when (tab) {
        ResourcesTab.Providers, ResourcesTab.Acp -> {
            val state = global.providersSettings.state.collectAsState().value
            when (val route = state.route) {
                ProvidersRoute.Overview -> null
                is ProvidersRoute.ProviderDetail -> route to (state.providerCatalogs
                    .firstOrNull { it.provider.id == route.providerId }?.provider?.label?.takeIf(String::isNotBlank) ?: "Provider")
                is ProvidersRoute.AcpClientDetail -> route to (state.acpClients
                    .firstOrNull { it.id == route.clientId }?.name?.takeIf(String::isNotBlank) ?: "ACP client")
            }
        }
        ResourcesTab.Environments -> {
            val state = global.environmentSettings.state.collectAsState().value
            (state.route as? EnvironmentSettingsRoute.Detail)?.let { route ->
                route.environmentId to (state.environments.firstOrNull { it.environmentId == route.environmentId }
                    ?.displayName?.takeIf(String::isNotBlank) ?: "Environment")
            }
        }
        ResourcesTab.Mcp -> {
            val state = global.mcpSettings.state.collectAsState().value
            (state.route as? McpSettingsRoute.Detail)?.let { route ->
                route.serverName to (state.servers.firstOrNull { it.serverName == route.serverName }
                    ?.serverName?.takeIf(String::isNotBlank) ?: "MCP server")
            }
        }
        null -> null
    }
    val profile = nav.section == SettingsSectionId.Profile
    val caller = UserContext(identity.userId, identity.tenantId, identity.role)
    val governance = viewModel.governance
    val profileState = if (profile) governance.profile.mountedState(identity) else null
    val membersState = if (nav.section == SettingsSectionId.Members) governance.members.mountedState(identity) else null
    val hookKind = when {
        profile && capabilities.frontendErrorHooks -> UserNotificationHookKind.TuiLocalError
        nav.section == SettingsSectionId.Notifications -> UserNotificationHookKind.Notification
        else -> null
    }
    val hooks = hookKind?.let { governance.hooks(it).mountedState(identity) }
    val signOut = if (profile) LocalClientSignOutAction.current else null
    val signOutState = signOut?.state?.collectAsState()?.value
    var confirmingSignOut by remember(viewModel, caller, signOut) { mutableStateOf(false) }
    var pendingTransfer by remember(viewModel, caller) { mutableStateOf<PendingScopeTransfer?>(null) }
    LaunchedEffect(nav) {
        if (pendingTransfer?.busy != true) pendingTransfer = null
    }
    val transferScope = rememberCoroutineScope()
    val transferAction = remember(viewModel, caller) {
        if (!identity.role.canManageTenant) null
        else {
            ResourceScopeTransferAction(caller) { label, target, targetScope ->
                if (pendingTransfer == null) pendingTransfer = PendingScopeTransfer(label, target, targetScope)
            }
        }
    }
    val access = viewModel.access
    val environmentPage = tab == ResourcesTab.Environments && editable
    val owner = when (nav.scope) {
        SettingsScope.User -> ResourceOwner.User(identity.userId, identity.tenantId)
        SettingsScope.Tenant -> ResourceOwner.Tenant(identity.tenantId)
    }
    val environments = if (environmentPage) {
        val all by global.environmentSettings.allEnvironments.collectAsState()
        remember(all) { all.associateBy { it.environmentId.value } }
    } else emptyMap()
    val environmentId = detail?.first as? EnvironmentId
    val target = environmentId?.let { environments[it.value] }?.takeIf {
        it.owner == owner && it.status != EnvironmentStatus.Revoked && !it.readOnly
    }
    val accessState = if (profile || environmentPage) {
        access.state.collectAsState().value.takeIf { it.caller == caller && it.mountKey === access.state.value.mountKey }
    } else null
    if (environmentPage && accessState != null) key(accessState.mountKey, owner) {
        val revoked = remember(environments) {
            environments.values.filter { it.showsTokenHistoryFor(owner) }
                .mapTo(mutableSetOf()) { it.environmentId }
        }
        var previous by remember { mutableStateOf(revoked) }
        LaunchedEffect(revoked) {
            if (access.state.value.mountKey === accessState.mountKey && revoked.any { it !in previous }) access.refresh()
            previous = revoked
        }
    }
    val presentation = if (accessState != null && (profile || target != null)) {
        remember(viewModel, caller, accessState.mountKey, nav, target?.environmentId) {
            AccessPagePresentation(viewModel, caller, accessState.mountKey, nav, resourceScope, target?.environmentId)
        }
    } else null
    if (presentation != null) DisposableEffect(presentation) { onDispose { presentation.dispose() } }
    val clear = if (profile) LocalBrowserDataClear.current?.let { action ->
        remember(viewModel, caller, action) { BrowserClearPresentation(viewModel, action) }
    } else null
    if (clear != null) DisposableEffect(clear) { onDispose(clear::dispose) }
    val failure by global.operationFailure.collectAsState()
    val fields = renderer.fields.preferences
    val chrome = renderer.chrome
    val switch = { viewModel.navigate(switchScope(nav, if (nav.scope == SettingsScope.User) SettingsScope.Tenant else SettingsScope.User)) }
    renderer.PreparePage(nav)
    renderer.Frame(
        selectedPage = nav, routeKey = detail?.first ?: Unit,
        userLabel = identity.displayName.ifBlank { identity.userId.value },
        tenantLabel = identity.tenantName.ifBlank { identity.tenantId.value },
        detailTitle = detail?.second, navigation = entries, onSelect = viewModel::navigate, onDismiss = onDismissRequest,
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
        key(viewModel, nav, caller) {
            when (nav.section) {
                SettingsSectionId.Profile -> {
                    chrome.PageHeader(nav.section.settingsLabel(), null, null)
                    governance.profile.ProfileIdentityContent(checkNotNull(profileState), identity, chrome)
                    if (presentation != null && accessState != null) ProfileSecurity(access, renderer.access, presentation, accessState)
                    LocalBrowserSession.current?.let { session ->
                        fields.SessionSection(
                            title = if (session.request == null) "Host session" else "Browser session",
                            label = session.label, notice = session.notice, failure = session.failure,
                            pending = session.pending, canRequest = session.canRequest, request = session.request,
                        )
                    }
                    if (signOut != null) {
                        val pending = signOutState?.pending == true
                        fields.SessionSection(
                            title = "TUI session", label = null, notice = signOut.notice, failure = signOutState?.error,
                            pending = pending, canRequest = !pending && !confirmingSignOut,
                            request = signOut.confirm?.let {
                                { if (signOut.state?.value?.pending != true) confirmingSignOut = true }
                            },
                        )
                    }
                    if (presentation != null && accessState != null) DeviceTokens(access, renderer.access.fields, presentation, accessState, null)
                    LocalDocumentPreviewPreference.current?.let { preference ->
                        fields.Section("Local preferences") { preference(fields) }
                    }
                    if (capabilities.sidebarWidths) ApplicationPreferencesContent(global.applicationPreferences, fields, true)
                    if (hooks != null) NotificationHooksContent(governance, identity, fields, hookKind, hooks)
                    clear?.Section(fields)
                }
                SettingsSectionId.Notifications -> {
                    chrome.PageHeader(nav.section.settingsLabel(), null, null)
                    BrowserPushContent(fields)
                    NotificationHooksContent(governance, identity, fields, checkNotNull(hookKind), checkNotNull(hooks))
                }
                SettingsSectionId.Members -> {
                    chrome.PageHeader(nav.section.settingsLabel(), null, null)
                    TenantMembersContent(governance.members, checkNotNull(membersState), identity, renderer)
                }
                SettingsSectionId.SharedSettings -> SharedPreferencesContent(viewModel.shared, nav.scope, editable, renderer, switch)
                SettingsSectionId.Resources -> {
                    if (detail == null) {
                        chrome.PageHeader(nav.section.settingsLabel(), null) {
                            chrome.Action(if (nav.scope == SettingsScope.User) "Tenant shared" else "User private",
                                SettingsActionPresentation.Outlined, UiActionRole.Normal, true, switch)
                        }
                        if (!editable) chrome.InfoStrip("Only tenant owners or admins can change shared resources.", true, null)
                        chrome.ResourceTabs(nav, viewModel::navigate)
                    } else {
                        val overview: () -> Unit = when (nav.resourcesTab) {
                            ResourcesTab.Providers, ResourcesTab.Acp -> global.providersSettings::navigateToOverview
                            ResourcesTab.Environments -> global.environmentSettings::navigateToOverview
                            ResourcesTab.Mcp -> global.mcpSettings::navigateToOverview
                        }
                        chrome.PageHeader(detail.second, back = { UiAction("← ${nav.resourcesTab.tabLabel}", overview) }, actions = null)
                    }
                    when (nav.resourcesTab) {
                        ResourcesTab.Providers, ResourcesTab.Acp -> ProvidersSettingsPage(
                            global.providersSettings, renderer.fields.providers, loginAvailable, transferAction,
                        )
                        ResourcesTab.Environments -> {
                            EnvironmentSettingsPage(global.environmentSettings, fields, transferAction)
                            when {
                                detail != null && !editable -> chrome.InfoStrip(
                                    "Only tenant owners or admins can view or manage tenant daemon agent tokens.", true, null,
                                )
                                accessState != null && detail == null -> EnvironmentTokenHistory(
                                    access, renderer, accessState, owner, environments,
                                )
                                accessState != null && presentation != null && target != null ->
                                    DeviceTokens(access, renderer.access.fields, presentation, accessState, target)
                                else -> Unit
                            }
                        }
                        ResourcesTab.Mcp -> McpSettingsPage(
                            viewModel = global.mcpSettings, renderer = fields, dialogRenderer = renderer.mcp,
                            environments = global.environmentSettings.allEnvironments, loginAvailable = loginAvailable,
                            transferAction = transferAction,
                        )
                    }
                }
            }
        }
    }
    if (profileState != null) governance.profile.ProfileDialog(renderer, profileState)
    if (membersState != null && editable) governance.members.MemberDialog(membersState, renderer, access.backendUrl)
    if (hooks != null) HookDialog(renderer, governance, identity, hookKind, hooks)
    if (confirmingSignOut && signOut != null) {
        val pending = signOutState?.pending == true
        val dismiss = { if (signOut.state?.value?.pending != true) confirmingSignOut = false }
        renderer.Modal(
            SettingsModalFrame.Access, "Sign out of this device?", dismiss,
            footer = {
                UiActions {
                    UiAction("Cancel", onClick = dismiss, enabled = !pending, autoFocus = true)
                    UiAction(
                        if (pending) "Signing out…" else "Sign out",
                        onClick = {
                            if (confirmingSignOut && signOut.state?.value?.pending != true) signOut.confirm?.invoke()
                        },
                        enabled = !pending, role = UiActionRole.Destructive,
                    )
                }
            },
        ) {
            UiText(
                "This ends the current TUI workspace and clears its saved local login. " +
                    "The CLI also needs to sign in again when using this configuration. " +
                    "The daemon, running tasks, other clients, and server access are not affected.",
            )
            signOutState?.error?.let { UiText(it, UiTextRole.Error) }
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
    }
    if (presentation != null) key(presentation) { AccessDialogHost(access, renderer, presentation, target) }
    clear?.Confirmation(renderer)
    if (tab == ResourcesTab.Environments) EnvironmentSettingsDialogHost(global.environmentSettings, renderer.environments)
    if (tab == ResourcesTab.Mcp) McpSettingsDialogHost(global.mcpSettings, renderer.mcp, global.environmentSettings.allEnvironments)
    pendingTransfer?.let { pending ->
        val toTenant = pending.targetScope == ResourceScope.Tenant
        val actionLabel = if (toTenant) "Share to tenant" else "Move to private"
        val busyLabel = if (toTenant) "Sharing…" else "Moving…"
        val warning = if (toTenant) {
            "Share '${pending.label}' with this tenant? Ownership moves from your private scope to tenant shared. " +
                "Other tenant members will see it, and owners or admins can edit it. Existing references and settings " +
                "routes are not updated automatically and may fail on next use."
        } else {
            "Move '${pending.label}' to your private scope? Ownership moves from tenant shared to your account. " +
                "Other tenant members will no longer see it. Existing references, bound resources, and tenant settings " +
                "routes are not updated automatically and may fail on next use."
        }
        val dismiss = { if (pendingTransfer?.busy != true) pendingTransfer = null }
        renderer.Modal(
            SettingsModalFrame.Access, actionLabel, dismiss,
            footer = {
                UiActions {
                    UiAction("Cancel", onClick = dismiss, enabled = !pending.busy, autoFocus = true)
                    UiAction(
                        label = if (pending.busy) busyLabel else actionLabel,
                        onClick = {
                            val current = pendingTransfer ?: return@UiAction
                            if (current.busy) return@UiAction
                            pendingTransfer = current.copy(busy = true, error = null)
                            transferScope.launch {
                                try {
                                    global.transferResourceScope(current.target, current.targetScope)
                                    pendingTransfer = null
                                    when (current.target) {
                                        is SettingsTransferTarget.Provider -> global.providersSettings.navigateToOverview()
                                        is SettingsTransferTarget.AcpClient -> {
                                            global.providersSettings.refreshAcpClients()
                                            global.providersSettings.navigateToOverview()
                                        }
                                        is SettingsTransferTarget.Environment -> global.environmentSettings.navigateToOverview()
                                        is SettingsTransferTarget.McpServer -> global.mcpSettings.navigateToOverview()
                                    }
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (failure: Throwable) {
                                    if (pendingTransfer?.target == current.target &&
                                        pendingTransfer?.targetScope == current.targetScope
                                    ) {
                                        pendingTransfer = current.copy(
                                            busy = false,
                                            error = failure.settingsDiagnostic(actionLabel),
                                        )
                                    }
                                }
                            }
                        },
                        enabled = !pending.busy,
                        role = UiActionRole.Primary,
                    )
                }
            },
        ) {
            UiProse(warning, UiTextRole.Supporting)
            pending.error?.let { UiProse(it, UiTextRole.Error) }
        }
    }
    renderer.Menus(if (providerTab) SettingsFieldGroup.Providers else SettingsFieldGroup.Preferences)
    if (presentation != null) renderer.Menus(SettingsFieldGroup.Access)
}

@Composable
private fun SettingsRenderer.SessionSection(
    title: String, label: String?, notice: String?, failure: String?,
    pending: Boolean, canRequest: Boolean, request: (() -> Unit)?,
) {
    Section(title = title) {
        label?.let { UiProse(it, UiTextRole.Supporting) }
        notice?.let { UiProse(it, UiTextRole.Supporting) }
        failure?.let { UiProse(it, UiTextRole.Error) }
        if (request != null) Action(
            if (pending) "Signing out…" else "Sign out", request,
            enabled = canRequest, autoFocus = false, role = UiActionRole.Destructive,
        )
    }
}

private data class PendingScopeTransfer(
    val label: String,
    val target: SettingsTransferTarget,
    val targetScope: ResourceScope,
    val busy: Boolean = false,
    val error: String? = null,
)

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
