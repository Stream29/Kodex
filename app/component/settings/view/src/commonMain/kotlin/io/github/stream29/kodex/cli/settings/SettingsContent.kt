package io.github.stream29.kodex.cli.settings

import androidx.compose.runtime.*
import io.github.stream29.kodex.app.settings.contract.*
import io.github.stream29.kodex.app.ui.UiText
import io.github.stream29.kodex.app.ui.UiTextRole
import io.github.stream29.kodex.cli.accountusage.AccountUsageComponent
import io.github.stream29.kodex.cli.authenticationsettings.AuthenticationLogoutHost
import io.github.stream29.kodex.cli.authenticationsettings.AuthenticationSettingsPage
import io.github.stream29.kodex.cli.modelcatalog.ModelCatalogStatusComponent
import io.github.stream29.kodex.cli.newsessiondefaults.NewSessionDefaultsContent
import io.github.stream29.kodex.cli.sessionsettings.SessionSettingsChildren
import io.github.stream29.kodex.cli.sessionsettings.SessionSettingsContent
import io.github.stream29.kodex.cli.usagereset.UsageResetContent
import io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget

@Composable
public actual fun SettingsContent(
    viewModel: SettingsViewModel, renderer: SettingsRootRenderer,
    onDismissRequest: () -> Unit, onOpenLogin: (OpenAiOAuthTarget) -> Unit,
    capabilities: SettingsHostCapabilities,
) {
    key(viewModel) {
        val selectedPage = viewModel.selectedPage.collectAsState().value
        val failed = viewModel.global.operationFailure.collectAsState().value
        val currentOpenLogin by rememberUpdatedState(onOpenLogin)
        val loginAvailable by rememberUpdatedState(capabilities.providerLogin)
        LaunchedEffect(viewModel.global) {
            viewModel.global.effects.collect { effect ->
                when (effect) {
                    is GlobalSettingsEffect.OpenLogin -> if (loginAvailable) currentOpenLogin(effect.target)
                }
            }
        }
        renderer.PreparePage(selectedPage)
        val fields = renderer.fields
        val access = viewModel.access?.takeIf { selectedPage == SettingsPage.Access }
        val accessPresentation = access?.let { remember(it) { AccessPagePresentation() } }
        val tokenReveal = access?.tokenReveal?.collectAsState()?.value
        if (access != null) DisposableEffect(access) { onDispose(access::dismissTokenReveal) }
        renderer.Frame(
            selectedPage, SettingsPage.entries.map { SettingsNavigationEntry(it, it.settingsLabel()) },
            viewModel::selectPage, onDismissRequest,
            banner = { if (failed) renderer.FailureBanner(viewModel.global::dismissOperationFailure) },
        ) {
            when (selectedPage) {
                SettingsPage.General -> ApplicationPreferencesContent(viewModel.global.applicationPreferences, fields.preferences)
                SettingsPage.Environments -> EnvironmentSettingsPage(viewModel.global.environmentSettings, fields.preferences)
                SettingsPage.ContextSources -> if (capabilities.contextPathEditing) {
                    ContextSourceSettingsContent(viewModel.global.contextSourceSettings, fields.preferences)
                } else UiText("Context source path editing is unavailable in this host.")
                SettingsPage.OpenAi -> fields.authentication.Section("Account") {
                    AuthenticationSettingsPage(viewModel.global.authenticationSettings, fields.authentication, capabilities.providerLogin)
                    ModelCatalogStatusComponent(viewModel.global.modelCatalog)
                    AccountUsageComponent(viewModel.global.accountUsage)
                }
                SettingsPage.Access -> if (access != null && accessPresentation != null) {
                    AccessSettingsContent(access, renderer.access, accessPresentation, tokenReveal != null)
                } else UiText("Access management is unavailable in this host.")
                SettingsPage.Mcp -> McpSettingsPage(viewModel.global.mcpSettings, fields.preferences)
                SettingsPage.Hooks -> {
                    fields.preferences.Section("Backend notifications") {
                        HookSettingsPage(viewModel.global.hookSettings, fields.preferences)
                    }
                    fields.preferences.Section(renderer.frontendErrorHooksLabel) {
                        if (capabilities.frontendErrorHooks) HookSettingsPage(viewModel.global.frontendErrorHooks, fields.preferences)
                        else UiText("Frontend shell hooks are unavailable in this host.", UiTextRole.Supporting)
                    }
                }
                SettingsPage.CurrentSession -> SessionSettingsContent(viewModel.session, fields.session, capabilities.directoryBrowsing)
                SettingsPage.NewSession -> {
                    NewSessionDefaultsContent(viewModel.newSession, fields.defaults)
                    SessionTitleSettingsContent(viewModel.global.sessionTitleSettings, fields.title)
                }
                SettingsPage.Acp -> UiText(
                    if (viewModel.acp == null) "ACP settings are unavailable in this host."
                    else "This renderer does not display ACP settings yet.",
                )
            }
        }
        when (selectedPage) {
            SettingsPage.General -> renderer.Menus(SettingsFieldGroup.Preferences)
            SettingsPage.ContextSources -> if (capabilities.contextPathEditing) {
                ContextSourceSettingsDialogHost(viewModel.global.contextSourceSettings, fields.preferences) { title, dismiss, content ->
                    renderer.Modal(SettingsModalFrame.ContextSource, title, dismiss, content)
                }
            }
            SettingsPage.OpenAi -> {
                renderer.Menus(SettingsFieldGroup.Authentication)
                AuthenticationLogoutHost(viewModel.global.authenticationSettings) { title, dismiss, content ->
                    renderer.Modal(SettingsModalFrame.Logout, title, dismiss, content)
                }
                UsageResetContent(viewModel.global.usageReset) { title, dismiss, content ->
                    renderer.Modal(SettingsModalFrame.UsageReset, title, dismiss, content)
                }
            }
            SettingsPage.Access -> if (access != null && accessPresentation != null) {
                renderer.Menus(SettingsFieldGroup.Access)
                AccessDialogHost(access, renderer, accessPresentation, tokenReveal)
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
            SettingsPage.Mcp, SettingsPage.Hooks, SettingsPage.Environments, SettingsPage.Acp -> Unit
        }
        EnvironmentSettingsDialogHost(viewModel.global.environmentSettings, renderer.environments)
        McpSettingsDialogHost(viewModel.global.mcpSettings, renderer.mcp, viewModel.global.environmentSettings.environments)
        HookSettingsDialogHost(viewModel.global.hookSettings, renderer.hooks)
        if (capabilities.frontendErrorHooks) HookSettingsDialogHost(viewModel.global.frontendErrorHooks, renderer.hooks)
    }
}

public actual fun SettingsPage.settingsLabel(): String = when (this) {
    SettingsPage.General -> "General"
    SettingsPage.Environments -> "Environments"
    SettingsPage.ContextSources -> "Context sources"
    SettingsPage.OpenAi -> "OpenAI"
    SettingsPage.Access -> "Access / Security"
    SettingsPage.Mcp -> "MCP"
    SettingsPage.Hooks -> "Hooks"
    SettingsPage.CurrentSession -> "Current session"
    SettingsPage.NewSession -> "New session"
    SettingsPage.Acp -> "ACP"
}
