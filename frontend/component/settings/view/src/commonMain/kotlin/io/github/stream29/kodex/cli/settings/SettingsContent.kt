package io.github.stream29.kodex.cli.settings

import androidx.compose.runtime.*
import io.github.stream29.kodex.app.environmentsettings.EnvironmentSettingsRoute
import io.github.stream29.kodex.app.environmentsettings.EnvironmentSettingsState
import io.github.stream29.kodex.app.mcpsettings.McpSettingsRoute
import io.github.stream29.kodex.app.mcpsettings.McpSettingsState
import io.github.stream29.kodex.app.providerssettings.ProvidersRoute
import io.github.stream29.kodex.app.providerssettings.ProvidersSettingsState
import io.github.stream29.kodex.app.settings.contract.*
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.frontend.component.widgets.ui.*
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.rpc.contract.http.ResourceRef
import io.github.stream29.kodex.rpc.models.UserNotificationHookKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
private fun GovernancePage<Unit, String>.ProfileIdentityContent(
    state: GovernanceState<Unit, String>,
    identity: SettingsIdentity,
    chrome: SettingsChrome,
    window: SettingsViewModel,
    caller: UserContext,
) {
    val checks = window.profileRoleCheck
    val check = checks?.let { flow -> flow.collectAsState().value.takeIf { it === flow.value } }
    val unavailable = when (check) {
        is ProfileRoleCheck.Unavailable -> check.diagnostic
        is ProfileRoleCheck.Verified -> {
            val live = window.identity.value
            if (check.caller != UserContext(live.userId, live.tenantId, live.role)) {
                "The workspace identity changed. Reopen Profile to check your role again."
            } else null
        }
        else -> null
    }
    val replacement = when {
        checks == null -> null
        unavailable != null -> "Role unavailable"
        check !is ProfileRoleCheck.Verified || check.caller != caller -> "Checking role…"
        else -> null
    }
    // Override only the badge. The existing identity content still owns the name and edit action.
    val profileChrome = if (replacement == null) chrome else {
        val roleBadge = "${identity.tenantName.ifBlank { UnavailableTenantLabel }} ($replacement)"
        remember(chrome, roleBadge) {
            object : SettingsChrome by chrome {
                @Composable
                override fun IdentityHero(
                    scope: SettingsScope, name: String, details: List<String>, badge: String, actions: @Composable () -> Unit,
                ) {
                    chrome.IdentityHero(scope, name, details, roleBadge, actions)
                }
            }
        }
    }
    ProfileIdentityContent(state, identity, profileChrome)
    unavailable?.let { UiProse(it, UiTextRole.Error) }
}

@Composable
public actual fun SettingsContent(
    viewModel: SettingsViewModel,
    renderer: SettingsRootRenderer,
    onDismissRequest: () -> Unit,
    onOpenLogin: (GlobalSettingsEffect.OpenLogin) -> Unit,
    capabilities: SettingsHostCapabilities,
) {
    val nav by key(viewModel) { viewModel.navigation.collectAsState() }
    val identity by key(viewModel) { viewModel.identity.collectAsState() }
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
    val detail = when (tab) {
        ResourcesTab.Providers, ResourcesTab.Acp -> {
            val state = global.providersSettings.state.collectAsState().value
            projectResourceDetail(nav, global, providersState = state)
        }
        ResourcesTab.Environments -> {
            val state = global.environmentSettings.state.collectAsState().value
            projectResourceDetail(nav, global, environmentState = state)
        }
        ResourcesTab.Mcp -> {
            val state = global.mcpSettings.state.collectAsState().value
            projectResourceDetail(nav, global, mcpState = state)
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
    val hookTargets = if (hooks?.data != null) rememberHookTargets(governance, caller) else null
    val signOut = if (profile) LocalClientSignOutAction.current else null
    val signOutState = signOut?.state?.collectAsState()?.value
    var confirmingSignOut by remember(viewModel, caller, signOut) { mutableStateOf(false) }
    val pendingTransferState = remember(viewModel, caller) { mutableStateOf<ScopeTransferSlot?>(null) }
    val transferScope = rememberCoroutineScope()
    val transferKey = detail?.transferKey
    val transferSource = if (transferKey != null) {
        remember(viewModel, caller, nav, transferKey) {
            ScopeTransferSource(viewModel, caller, nav, transferKey, pendingTransferState)
        }
    } else null
    if (transferSource != null) {
        DisposableEffect(transferSource) {
            onDispose(transferSource::dispose)
        }
    }
    val transferAction = transferSource?.action
    val access = viewModel.access
    val environmentPage = tab == ResourcesTab.Environments && editable
    val owner = when (nav.scope) {
        SettingsScope.User -> ResourceOwner.User(identity.userId, identity.tenantId)
        SettingsScope.Tenant -> ResourceOwner.Tenant(identity.tenantId)
    }
    val allEnvironments = if (environmentPage) {
        global.environmentSettings.allEnvironments.collectAsState().value
    } else emptyList()
    val environments = if (environmentPage) {
        remember(allEnvironments) { allEnvironments.associateBy { it.environmentId.value } }
    } else emptyMap()
    val environmentProjection = if (environmentPage) {
        remember(allEnvironments) { managedEnvironmentProjection(allEnvironments) }
    } else null
    val environmentId = detail?.routeKey as? EnvironmentId
    val target = environmentId?.let { environments[it.value] }?.takeIf {
        it.owner == owner && it.status != EnvironmentStatus.Revoked && !it.readOnly
    }
    val accessState = if (profile || environmentPage) {
        access.state.collectAsState().value.takeIf { it.caller == caller && it.mountKey === access.state.value.mountKey }
    } else null
    val observedEnvironments = if (environmentPage) accessState?.observedEnvironments else null
    val environmentsChanged = environmentPage &&
        environmentProjection != null &&
        observedEnvironments != null &&
        environmentProjection != observedEnvironments
    val accessRefreshPending = accessState?.refreshPending == true || environmentsChanged
    val presentation = if (accessState != null && (profile || target != null)) {
        remember(viewModel, caller, accessState.mountKey, nav, target?.environmentId) {
            AccessPagePresentation(viewModel, caller, accessState.mountKey, nav, resourceScope, target?.environmentId)
        }
    } else null
    if (presentation != null) DisposableEffect(presentation) { onDispose { presentation.dispose() } }
    if (environmentsChanged && accessState != null) {
        val mountKey = accessState.mountKey
        SideEffect {
            if (viewModel.navigation.value == nav &&
                access.state.value.mountKey === mountKey &&
                managedEnvironmentProjection(global.environmentSettings.allEnvironments.value) == environmentProjection
            ) {
                access.onEnvironmentsChanged(
                    mountKey = mountKey,
                    observedEnvironments = environmentProjection,
                    deferRefresh = presentation?.dialog != null,
                )
            }
        }
    }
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
        selectedPage = nav, routeKey = detail?.routeKey ?: Unit,
        userLabel = identity.displayName.ifBlank { identity.username.ifBlank { UnavailableAccountLabel } },
        tenantLabel = identity.tenantName.ifBlank { UnavailableTenantLabel },
        detailTitle = detail?.title, navigation = entries, onSelect = viewModel::navigate, onDismiss = onDismissRequest,
        onEscape = {
            val handled = when (tab) {
                ResourcesTab.Providers, ResourcesTab.Acp -> global.providersSettings.handleEscape()
                ResourcesTab.Environments -> global.environmentSettings.handleEscape()
                ResourcesTab.Mcp -> global.mcpSettings.handleEscape()
                null -> if (nav.section == SettingsSectionId.SharedSettings) {
                    viewModel.shared.dismissActiveDirectoryPicker()
                } else false
            }
            if (!handled) onDismissRequest()
        },
        banner = { failure?.let { renderer.FailureBanner(it, global::dismissOperationFailure) } },
    ) {
        key(viewModel, nav, caller) {
            when (nav.section) {
                SettingsSectionId.Profile -> {
                    chrome.PageHeader(nav.section.settingsLabel(), null, null)
                    governance.profile.ProfileIdentityContent(checkNotNull(profileState), identity, chrome, viewModel, caller)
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
                    if (hooks != null) NotificationHooksContent(governance, hookTargets, fields, hookKind, hooks)
                    clear?.Section(fields)
                }
                SettingsSectionId.Notifications -> {
                    chrome.PageHeader(nav.section.settingsLabel(), null, null)
                    BrowserPushContent(fields)
                    NotificationHooksContent(governance, hookTargets, fields, checkNotNull(hookKind), checkNotNull(hooks))
                }
                SettingsSectionId.Members -> {
                    chrome.PageHeader(nav.section.settingsLabel(), null, null)
                    TenantMembersContent(governance.members, checkNotNull(membersState), identity, renderer)
                }
                SettingsSectionId.SharedSettings -> SharedPreferencesContent(
                    viewModel.shared, nav.scope, editable, renderer, switch, caller, capabilities.directoryBrowsing,
                )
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
                        chrome.PageHeader(detail.title, back = { UiAction("← ${nav.resourcesTab.tabLabel}", overview) }, actions = null)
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
                                    access, renderer, accessState, owner, environments, accessRefreshPending,
                                )
                                accessState != null && presentation != null && target != null ->
                                    DeviceTokens(
                                        access, renderer.access.fields, presentation, accessState, target,
                                        accessRefreshPending,
                                    )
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
    if (hooks != null) HookDialog(renderer, governance, hookTargets, hookKind, hooks)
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
    val sharedDirectoryPicker = if (nav.section == SettingsSectionId.SharedSettings) {
        viewModel.shared.state.collectAsState().value.activeDirectoryPicker
    } else null
    if (sharedDirectoryPicker != null) {
        if (nav.section == SettingsSectionId.SharedSettings &&
            sharedDirectoryPicker.scope == nav.scope &&
            editable &&
            capabilities.directoryBrowsing
        ) {
            key(viewModel.shared, sharedDirectoryPicker) {
                renderer.DirectoryPicker(
                    viewModel = sharedDirectoryPicker.viewModel,
                    onDismissRequest = { viewModel.shared.dismissDirectoryPicker(sharedDirectoryPicker) },
                    onSelected = { viewModel.shared.dismissDirectoryPicker(sharedDirectoryPicker) },
                )
            }
        } else {
            SideEffect { viewModel.shared.dismissDirectoryPicker(sharedDirectoryPicker) }
        }
    }
    val modalSlot = pendingTransferState.value
    if (modalSlot != null) {
        val activeConfirm = when (modalSlot) {
            is ScopeTransferSlot.Confirm -> modalSlot.takeIf { it.source === transferSource && it.source.isValid() }
            is ScopeTransferSlot.Busy -> modalSlot.confirmation
            is ScopeTransferSlot.DetachedError -> null
        }
        if (modalSlot !is ScopeTransferSlot.Confirm || activeConfirm != null) {
            key(modalSlot.modalId) {
                val title = when (modalSlot) {
                    is ScopeTransferSlot.Confirm, is ScopeTransferSlot.Busy ->
                        if (checkNotNull(activeConfirm).targetScope == ResourceScope.Tenant) "Share to tenant" else "Move to private"
                    is ScopeTransferSlot.DetachedError -> modalSlot.title
                }
                val dismiss: () -> Unit = {
                    if (modalSlot !is ScopeTransferSlot.Busy && pendingTransferState.value === modalSlot) {
                        pendingTransferState.value = null
                    }
                }
                val actionKey: Any = activeConfirm ?: modalSlot
                renderer.Modal(
                    SettingsModalFrame.Access, title, dismiss,
                    footer = {
                        key(actionKey) {
                            UiActions {
                                when (modalSlot) {
                                    is ScopeTransferSlot.Confirm, is ScopeTransferSlot.Busy -> {
                                        val confirm = checkNotNull(activeConfirm)
                                        val busy = modalSlot is ScopeTransferSlot.Busy
                                        val toTenant = confirm.targetScope == ResourceScope.Tenant
                                        val busyLabel = if (toTenant) "Sharing…" else "Moving…"
                                        UiAction("Cancel", onClick = dismiss, enabled = !busy, autoFocus = true)
                                        UiAction(
                                            label = if (busy) busyLabel else title,
                                            onClick = {
                                                if (busy || pendingTransferState.value !== confirm) return@UiAction
                                                if (!confirm.source.isValid()) {
                                                    pendingTransferState.value = null
                                                    return@UiAction
                                                }
                                                val inFlight = ScopeTransferSlot.Busy(confirm)
                                                pendingTransferState.value = inFlight
                                                transferScope.launch {
                                                    try {
                                                        global.transferResourceScope(confirm.target, confirm.targetScope)
                                                        if (pendingTransferState.value === inFlight) {
                                                            pendingTransferState.value = null
                                                            when (confirm.target) {
                                                                is ResourceRef.Provider -> global.providersSettings.navigateToOverview()
                                                                is ResourceRef.AcpClient -> Unit
                                                                is ResourceRef.Environment -> global.environmentSettings.navigateToOverview()
                                                                is ResourceRef.McpServerById -> global.mcpSettings.navigateToOverview()
                                                            }
                                                        }
                                                    } catch (cancelled: CancellationException) {
                                                        throw cancelled
                                                    } catch (failure: Throwable) {
                                                        if (pendingTransferState.value === inFlight) {
                                                            val diagnostic = failure.settingsDiagnostic(title)
                                                            pendingTransferState.value = if (confirm.source.isValid()) {
                                                                ScopeTransferSlot.Confirm(
                                                                    source = confirm.source,
                                                                    label = confirm.label,
                                                                    target = confirm.target,
                                                                    targetScope = confirm.targetScope,
                                                                    error = diagnostic,
                                                                    modalId = confirm.modalId,
                                                                )
                                                            } else {
                                                                ScopeTransferSlot.DetachedError(
                                                                    modalId = confirm.modalId,
                                                                    title = title,
                                                                    diagnostic = diagnostic,
                                                                )
                                                            }
                                                        }
                                                    }
                                                }
                                            },
                                            enabled = !busy,
                                            role = UiActionRole.Primary,
                                        )
                                    }
                                    is ScopeTransferSlot.DetachedError -> {
                                        UiAction("Close", onClick = dismiss, enabled = true, autoFocus = true)
                                    }
                                }
                            }
                        }
                    },
                ) {
                    when (modalSlot) {
                        is ScopeTransferSlot.Confirm, is ScopeTransferSlot.Busy -> {
                            val confirm = checkNotNull(activeConfirm)
                            val busy = modalSlot is ScopeTransferSlot.Busy
                            val warning = if (confirm.targetScope == ResourceScope.Tenant) {
                                "Share '${confirm.label}' with this tenant? Ownership moves from your private scope to tenant shared. " +
                                    "Other tenant members will see it, and owners or admins can edit it. Existing references and settings " +
                                    "routes are not updated automatically and may fail on next use."
                            } else {
                                "Move '${confirm.label}' to your private scope? Ownership moves from tenant shared to your account. " +
                                    "Other tenant members will no longer see it. Existing references, bound resources, and tenant settings " +
                                    "routes are not updated automatically and may fail on next use."
                            }
                            UiProse(warning, UiTextRole.Supporting)
                            if (!busy) confirm.error?.let { UiProse(it, UiTextRole.Error) }
                        }
                        is ScopeTransferSlot.DetachedError -> {
                            UiProse(modalSlot.diagnostic, UiTextRole.Error)
                        }
                    }
                }
            }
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

private sealed interface ResourceTransferKey {
    data class Provider(val route: ProvidersRoute.ProviderDetail) : ResourceTransferKey
    data class AcpClient(val route: ProvidersRoute.AcpClientDetail) : ResourceTransferKey
    data class Environment(val environmentId: EnvironmentId) : ResourceTransferKey
    data class McpServer(val serverId: String) : ResourceTransferKey
}

private class ResourceDetailProjection(
    val routeKey: Any,
    val title: String,
    val transferKey: ResourceTransferKey?,
) {
    fun matchesTransferTarget(target: ResourceRef.Selected): Boolean = when (val key = transferKey) {
        is ResourceTransferKey.Provider -> target is ResourceRef.Provider && target.providerId == key.route.providerId
        is ResourceTransferKey.AcpClient -> target is ResourceRef.AcpClient && target.clientId == key.route.clientId
        is ResourceTransferKey.Environment -> target is ResourceRef.Environment && target.environmentId == key.environmentId
        is ResourceTransferKey.McpServer -> target is ResourceRef.McpServerById && target.serverId == key.serverId
        null -> false
    }
}

private fun projectResourceDetail(
    nav: SettingsNavState,
    global: GlobalSettingsViewModel,
    providersState: ProvidersSettingsState? = null,
    environmentState: EnvironmentSettingsState? = null,
    mcpState: McpSettingsState? = null,
): ResourceDetailProjection? {
    if (nav.section != SettingsSectionId.Resources) return null
    return when (nav.resourcesTab) {
        ResourcesTab.Providers, ResourcesTab.Acp -> projectProvidersDetail(
            nav.resourcesTab,
            providersState ?: global.providersSettings.state.value,
        )
        ResourcesTab.Environments -> projectEnvironmentDetail(
            environmentState ?: global.environmentSettings.state.value,
        )
        ResourcesTab.Mcp -> projectMcpDetail(
            mcpState ?: global.mcpSettings.state.value,
        )
    }
}

private fun projectProvidersDetail(
    tab: ResourcesTab,
    state: ProvidersSettingsState,
): ResourceDetailProjection? = when (val route = state.route) {
    ProvidersRoute.Overview -> null
    is ProvidersRoute.ProviderDetail -> {
        val provider = state.providerCatalogs.firstOrNull { it.provider.id == route.providerId }?.provider
        val transferKey = if (!state.closed && tab == ResourcesTab.Providers && state.tab == ResourcesTab.Providers && provider != null) {
            ResourceTransferKey.Provider(route)
        } else null
        ResourceDetailProjection(
            routeKey = route,
            title = provider?.label?.takeIf(String::isNotBlank) ?: "Provider",
            transferKey = transferKey,
        )
    }
    is ProvidersRoute.AcpClientDetail -> {
        val client = state.acpClients.firstOrNull { it.id == route.clientId }
        val transferKey = if (!state.closed && tab == ResourcesTab.Acp && state.tab == ResourcesTab.Acp && client != null) {
            ResourceTransferKey.AcpClient(route)
        } else null
        ResourceDetailProjection(
            routeKey = route,
            title = client?.name?.takeIf(String::isNotBlank) ?: "ACP client",
            transferKey = transferKey,
        )
    }
}

private fun projectEnvironmentDetail(
    state: EnvironmentSettingsState,
): ResourceDetailProjection? {
    val route = state.route as? EnvironmentSettingsRoute.Detail ?: return null
    val environment = state.environments.firstOrNull { it.environmentId == route.environmentId }
    val transferKey = if (!state.closed && environment != null) {
        ResourceTransferKey.Environment(route.environmentId)
    } else null
    return ResourceDetailProjection(
        routeKey = route.environmentId,
        title = environment?.displayName?.takeIf(String::isNotBlank) ?: "Environment",
        transferKey = transferKey,
    )
}

private fun projectMcpDetail(
    state: McpSettingsState,
): ResourceDetailProjection? {
    val route = state.route as? McpSettingsRoute.Detail ?: return null
    val server = state.servers.firstOrNull { it.serverName == route.serverName }
    val serverId = route.serverId?.takeIf(String::isNotBlank)
    val transferKey = if (!state.closed && serverId != null && server?.serverId == serverId) {
        ResourceTransferKey.McpServer(serverId)
    } else null
    return ResourceDetailProjection(
        routeKey = route.serverName,
        title = server?.serverName?.takeIf(String::isNotBlank) ?: "MCP server",
        transferKey = transferKey,
    )
}

private class ScopeTransferSource(
    private val viewModel: SettingsViewModel,
    private val caller: UserContext,
    private val nav: SettingsNavState,
    private val transferKey: ResourceTransferKey,
    private val slot: MutableState<ScopeTransferSlot?>,
) {
    private var mounted = true

    val action: ResourceScopeTransferAction = ResourceScopeTransferAction(caller) { label, target, targetScope ->
        if (slot.value != null) return@ResourceScopeTransferAction
        val live = liveProjection() ?: return@ResourceScopeTransferAction
        if (!live.matchesTransferTarget(target)) return@ResourceScopeTransferAction
        slot.value = ScopeTransferSlot.Confirm(
            source = this,
            label = label,
            target = target,
            targetScope = targetScope,
            error = null,
            modalId = Any(),
        )
    }

    fun liveProjection(): ResourceDetailProjection? {
        if (!mounted) return null
        val liveNav = viewModel.navigation.value
        val identity = viewModel.identity.value
        if (liveNav != nav || UserContext(identity.userId, identity.tenantId, identity.role) != caller) return null
        return projectResourceDetail(liveNav, viewModel.global)?.takeIf { it.transferKey == transferKey }
    }

    fun isValid(): Boolean = liveProjection() != null

    fun dispose() {
        mounted = false
        val current = slot.value
        if (current is ScopeTransferSlot.Confirm && current.source === this) {
            slot.value = null
        }
    }
}

private sealed interface ScopeTransferSlot {
    val modalId: Any

    class Confirm(
        val source: ScopeTransferSource,
        val label: String,
        val target: ResourceRef.Selected,
        val targetScope: ResourceScope,
        val error: String? = null,
        override val modalId: Any,
    ) : ScopeTransferSlot

    class Busy(
        val confirmation: Confirm,
    ) : ScopeTransferSlot {
        override val modalId: Any get() = confirmation.modalId
    }

    class DetachedError(
        override val modalId: Any,
        val title: String,
        val diagnostic: String,
    ) : ScopeTransferSlot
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
