package io.github.stream29.kodex.cli.settings

import androidx.compose.runtime.*
import io.github.stream29.kodex.app.environmentsettings.EnvironmentSettingsRoute
import io.github.stream29.kodex.app.mcpsettings.McpSettingsRoute
import io.github.stream29.kodex.app.providerssettings.ProvidersRoute
import io.github.stream29.kodex.app.settings.contract.*
import io.github.stream29.kodex.frontend.component.widgets.ui.SettingsRenderer
import io.github.stream29.kodex.frontend.component.widgets.ui.UiActionRole
import io.github.stream29.kodex.frontend.component.widgets.ui.UiActions
import io.github.stream29.kodex.frontend.component.widgets.ui.UiProse
import io.github.stream29.kodex.frontend.component.widgets.ui.UiText
import io.github.stream29.kodex.frontend.component.widgets.ui.UiTextRole
import io.github.stream29.kodex.cli.newsessiondefaults.NewSessionDefaultsContent
import io.github.stream29.kodex.cli.sessionsettings.SessionSettingsChildren
import io.github.stream29.kodex.cli.sessionsettings.SessionSettingsContent
import io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus

@Composable
public actual fun SettingsContent(
    viewModel: SettingsViewModel,
    renderer: SettingsRootRenderer,
    onDismissRequest: () -> Unit,
    onOpenLogin: (OpenAiOAuthTarget) -> Unit,
    capabilities: SettingsHostCapabilities,
) {
    key(viewModel) {
        val selectedPage = viewModel.selectedPage.collectAsState().value
        val sessionState = viewModel.session.state.collectAsState().value
        val showCurrentSession = sessionState.showsCurrentSessionPage()
        val navigationEntries = remember(showCurrentSession) {
            SettingsPage.entries
                .filter { it != SettingsPage.CurrentSession || showCurrentSession }
                .map { SettingsNavigationEntry(it, it.settingsLabel()) }
        }
        LaunchedEffect(viewModel, showCurrentSession, selectedPage) {
            if (!showCurrentSession && selectedPage == SettingsPage.CurrentSession) {
                viewModel.selectPage(SettingsPage.General)
            }
        }
        val providersState = viewModel.global.providersSettings.state.collectAsState().value
        val environmentsState = viewModel.global.environmentSettings.state.collectAsState().value
        val mcpState = viewModel.global.mcpSettings.state.collectAsState().value
        val allEnvironments = viewModel.global.environmentSettings.allEnvironments.collectAsState().value
        val failure = viewModel.global.operationFailure.collectAsState().value
        val clear = if (selectedPage == SettingsPage.General) {
            LocalBrowserDataClear.current?.let { action ->
                if (viewModel.global.applicationPreferences.state.collectAsState().value.closed) null
                else remember(action) { BrowserClearPresentation(viewModel, action) }
            }
        } else null
        if (clear != null) DisposableEffect(clear) { onDispose(clear::dispose) }
        val currentClear by rememberUpdatedState(clear)
        val currentOpenLogin by rememberUpdatedState(onOpenLogin)
        val loginAvailable by rememberUpdatedState(capabilities.providerLogin)
        val routeKey: Any = when (selectedPage) {
            SettingsPage.Providers ->
                if (providersState.route != ProvidersRoute.Overview) providersState.route else Unit
            SettingsPage.Environments ->
                (environmentsState.route as? EnvironmentSettingsRoute.Detail)?.environmentId ?: Unit
            SettingsPage.Mcp ->
                (mcpState.route as? McpSettingsRoute.Detail)?.serverName ?: Unit
            else -> Unit
        }
        val onEscape: () -> Unit = {
            currentClear?.dismiss()
            val handled = when (selectedPage) {
                SettingsPage.Providers -> viewModel.global.providersSettings.handleEscape()
                SettingsPage.Environments -> viewModel.global.environmentSettings.handleEscape()
                SettingsPage.Mcp -> viewModel.global.mcpSettings.handleEscape()
                else -> false
            }
            if (!handled) onDismissRequest()
        }
        LaunchedEffect(viewModel.global) {
            viewModel.global.effects.collect { effect ->
                when (effect) {
                    is GlobalSettingsEffect.OpenLogin -> if (loginAvailable) {
                        currentClear?.dismiss()
                        currentOpenLogin(effect.target)
                    }
                }
            }
        }
        renderer.PreparePage(selectedPage)
        val fields = renderer.fields
        val access = viewModel.access?.takeIf { selectedPage == SettingsPage.Access }
        val accessPresentation = if (selectedPage == SettingsPage.Access) remember { AccessPagePresentation() } else null
        val tokenReveal = access?.tokenReveal?.collectAsState()?.value
        if (access != null) DisposableEffect(access) { onDispose(access::dismissTokenReveal) }
        renderer.Frame(
            selectedPage,
            routeKey,
            navigationEntries,
            { page ->
                currentClear?.dismiss()
                viewModel.selectPage(page)
            },
            {
                currentClear?.dismiss()
                onDismissRequest()
            },
            onEscape,
            banner = { failure?.let { renderer.FailureBanner(it, viewModel.global::dismissOperationFailure) } },
        ) {
            when (selectedPage) {
                SettingsPage.General -> {
                    ApplicationPreferencesContent(
                        viewModel.global.applicationPreferences, fields.preferences,
                        showSidebarWidths = capabilities.sidebarWidths,
                    )
                    if (clear != null) key(clear) { clear.Section(fields.preferences) }
                }
                SettingsPage.Environments -> EnvironmentSettingsPage(viewModel.global.environmentSettings, fields.preferences)
                SettingsPage.ContextSources -> if (capabilities.contextPathEditing) {
                    ContextSourceSettingsContent(viewModel.global.contextSourceSettings, fields.preferences)
                } else UiText("Context source path editing is unavailable in this host.")
                SettingsPage.Providers -> ProvidersSettingsPage(
                    viewModel = viewModel.global.providersSettings,
                    renderer = fields.providers,
                    loginAvailable = capabilities.providerLogin,
                )
                SettingsPage.Access -> if (accessPresentation != null) {
                    LocalClientSignOutContent(renderer.access.fields, accessPresentation)
                    if (access != null) AccessSettingsContent(
                        viewModel = access,
                        renderer = renderer.access,
                        presentation = accessPresentation,
                        revealingToken = tokenReveal != null,
                        allEnvironments = allEnvironments,
                    )
                    else UiText("Access management is unavailable in this host.")
                }
                SettingsPage.Mcp -> McpSettingsPage(
                    viewModel = viewModel.global.mcpSettings,
                    renderer = fields.preferences,
                    dialogRenderer = renderer.mcp,
                    environments = viewModel.global.environmentSettings.allEnvironments,
                    loginAvailable = capabilities.providerLogin,
                )
                SettingsPage.Hooks -> {
                    HookSettingsPage(viewModel.global.hookSettings, fields.preferences, title = "Backend notifications")
                    if (capabilities.frontendErrorHooks) {
                        HookSettingsPage(
                            viewModel.global.frontendErrorHooks,
                            fields.preferences,
                            title = renderer.frontendErrorHooksLabel,
                        )
                    }
                }
                SettingsPage.CurrentSession -> SessionSettingsContent(viewModel.session, fields.session, capabilities.directoryBrowsing)
                SettingsPage.NewSession -> {
                    NewSessionDefaultsContent(viewModel.newSession, fields.defaults)
                    SessionTitleSettingsContent(viewModel.global.sessionTitleSettings, fields.title)
                }
            }
        }
        when (selectedPage) {
            SettingsPage.General -> {
                renderer.Menus(SettingsFieldGroup.Preferences)
                clear?.Confirmation(renderer)
            }
            SettingsPage.ContextSources -> if (capabilities.contextPathEditing) {
                ContextSourceSettingsDialogHost(viewModel.global.contextSourceSettings, fields.preferences) { title, dismiss, content ->
                    renderer.Modal(SettingsModalFrame.ContextSource, title, dismiss, content)
                }
            }
            SettingsPage.Providers -> {
                ProvidersSettingsDialogHost(
                    viewModel = viewModel.global.providersSettings,
                    renderer = fields.providers,
                    loginAvailable = capabilities.providerLogin,
                    frame = { title, dismiss, content ->
                        renderer.Modal(SettingsModalFrame.Providers, title, dismiss, content)
                    },
                    footerFrame = { title, dismiss, footer, content ->
                        renderer.Modal(SettingsModalFrame.Providers, title, dismiss, footer, content)
                    },
                    usageResetFrame = { title, dismiss, content ->
                        renderer.Modal(SettingsModalFrame.UsageReset, title, dismiss, content)
                    },
                )
                renderer.Menus(SettingsFieldGroup.Providers)
            }
            SettingsPage.Access -> if (accessPresentation != null) {
                AccessDialogHost(access, renderer, accessPresentation, tokenReveal, allEnvironments)
                renderer.Menus(SettingsFieldGroup.Access)
            }
            SettingsPage.CurrentSession -> {
                renderer.Menus(SettingsFieldGroup.Session)
                SessionSettingsChildren(
                    viewModel.session,
                    rename = { handle, dismiss -> renderer.Rename(handle.viewModel, dismiss) },
                    directory = { handle, dismiss -> renderer.Directory(handle.selection, dismiss) },
                )
            }
            SettingsPage.NewSession -> {
                renderer.Menus(SettingsFieldGroup.Defaults)
                renderer.Menus(SettingsFieldGroup.Title)
            }
            SettingsPage.Mcp, SettingsPage.Hooks, SettingsPage.Environments -> Unit
        }
        EnvironmentSettingsDialogHost(viewModel.global.environmentSettings, renderer.environments)
        McpSettingsDialogHost(viewModel.global.mcpSettings, renderer.mcp, viewModel.global.environmentSettings.environments)
        HookSettingsDialogHost(viewModel.global.hookSettings, renderer.hooks)
        if (capabilities.frontendErrorHooks) HookSettingsDialogHost(viewModel.global.frontendErrorHooks, renderer.hooks)
    }
}

private const val ClearListedData = "Clear listed data"

private val BrowserDataClearUi.available: Boolean
    get() = this is BrowserDataClearUi.Idle || this is BrowserDataClearUi.Feedback

/** One mounted General page and one host action. Only the dialog belongs to Settings. */
private class BrowserClearPresentation(
    private val owner: SettingsViewModel,
    private val action: BrowserDataClearAction,
) {
    private var mounted = true
    private var pending by mutableStateOf<Any?>(null)

    fun dismiss() { pending = null }

    fun dispose() {
        mounted = false
        dismiss()
    }

    private fun available(): Boolean = mounted && owner.selectedPage.value == SettingsPage.General &&
        !owner.global.applicationPreferences.state.value.closed && action.state.value.available

    @Composable
    fun Section(fields: SettingsRenderer) {
        val ui = action.state.collectAsState().value
        if (!ui.available) SideEffect { dismiss() }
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
                label = if (ui == BrowserDataClearUi.Running) "Clearing listed data…" else ClearListedData,
                onClick = { if (pending == null && available()) pending = Any() },
                enabled = ui.available,
                autoFocus = false,
                role = UiActionRole.Destructive,
            )
        }
    }

    @Composable
    fun Confirmation(root: SettingsRootRenderer) {
        val ticket = pending ?: return
        key(ticket) {
            // DestructiveConfirm invokes dismiss synchronously before confirm, even on a stale click.
            // Each dismiss must overwrite this result, including a second dismiss after Cancel.
            var consumed = false
            root.DestructiveConfirm(
                root.fields.preferences,
                title = "Clear the listed browser data?",
                message = action.notice,
                confirmLabel = ClearListedData,
                onDismiss = {
                    consumed = pending === ticket
                    if (consumed) dismiss()
                },
                onConfirm = {
                    if (consumed && available()) action.confirm(owner)
                },
            )
        }
    }
}

@Composable
internal fun SettingsRootRenderer.DestructiveConfirm(
    actions: SettingsRenderer,
    title: String,
    message: String,
    confirmLabel: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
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

public actual fun SettingsPage.settingsLabel(): String = when (this) {
    SettingsPage.General -> "General"
    SettingsPage.Environments -> "Environments"
    SettingsPage.ContextSources -> "Context sources"
    SettingsPage.Providers -> "Providers"
    SettingsPage.Access -> "Access / Security"
    SettingsPage.Mcp -> "MCP"
    SettingsPage.Hooks -> "Hooks"
    SettingsPage.CurrentSession -> "Current session"
    SettingsPage.NewSession -> "New session"
}
