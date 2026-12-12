package io.github.stream29.kodex.cli.settings

import androidx.compose.runtime.*
import io.github.stream29.kodex.app.mcpsettings.*
import io.github.stream29.kodex.app.settings.contract.McpServerSettingsState
import io.github.stream29.kodex.app.settings.contract.McpServerSettingsStatus
import io.github.stream29.kodex.app.ui.*
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.mcp.contract.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.StateFlow

@Composable
public actual fun McpSettingsPage(viewModel: McpSettingsViewModel, renderer: SettingsRenderer) {
    val state = viewModel.state.collectAsState().value
    if (state.closed) return
    key(viewModel) {
        McpSettingsContent(state.servers, renderer, viewModel::add) { viewModel.details(it.serverName) }
    }
}

@Composable
public actual fun McpSettingsContent(
    servers: List<McpServerSettingsState>,
    renderer: SettingsRenderer,
    onAdd: () -> Unit,
    onOpenDetails: (McpServerSettingsState) -> Unit,
) {
    UiColumn {
        renderer.SectionHeader("MCP servers") {
            renderer.Action("Add", onClick = onAdd, enabled = true, autoFocus = false, role = UiActionRole.Secondary)
        }
        if (servers.isEmpty()) UiText("None configured", UiTextRole.Supporting)
        servers.forEach { server ->
            key(server.serverName) {
                val description = server.description.lineSequence().firstOrNull { it.isNotBlank() }?.trim()
                renderer.Entry(
                    label = server.serverName,
                    supportingText = description,
                    trailingText = server.status.takeUnless { it is McpServerSettingsStatus.Healthy }?.settingsLabel(),
                    enabled = true,
                ) {
                    onOpenDetails(server)
                }
            }
        }
    }
}

@Composable
public actual fun McpSettingsDialogHost(
    viewModel: McpSettingsViewModel,
    renderer: McpDialogRenderer,
    environments: StateFlow<List<EnvironmentDescriptor>>,
) {
    val state = viewModel.state.collectAsState().value
    if (state.closed) return
    when (val dialog = state.dialog) {
        McpSettingsDialog.Hidden -> Unit
        is McpSettingsDialog.Details -> key(viewModel, dialog.token) {
            val inventory = if (dialog.server.stdioEnvironmentId != null) environments.collectAsState().value else emptyList()
            renderer.Details(
                dialog.server, inventory, dialog.error, dialog.settingEnabled,
                { viewModel.dismiss(dialog.token) }, { viewModel.edit(dialog.token) },
                { viewModel.requestDelete(dialog.token) }, { viewModel.setEnabled(dialog.token, !dialog.server.enabled) },
                { viewModel.login(dialog.token) }, { viewModel.cancelLogin(dialog.token) },
                { viewModel.logout(dialog.token) }, { viewModel.reconnect(dialog.token) },
                viewModel.manualAuthorizations().firstOrNull { it.serverName == dialog.server.serverName && it.isActive() },
            )
        }
        is McpSettingsDialog.Editing -> key(viewModel, dialog.token) {
            val inventory = if (dialog.draft.transport == McpTransportKind.Stdio) {
                environments.collectAsState().value
            } else emptyList()
            renderer.Editor(
                dialog, inventory, { viewModel.updateDraft(dialog.token, it) }, { viewModel.dismiss(dialog.token) },
                { viewModel.save(dialog.token, environments.value) },
            )
        }
        is McpSettingsDialog.Deleting -> key(viewModel, dialog.token) {
            renderer.Deleting(dialog.server, dialog.error, dialog.deleting, { viewModel.dismiss(dialog.token) }, { viewModel.confirmDelete(dialog.token) })
        }
    }
}

@Composable
public actual fun McpSettingsEffects(viewModel: McpSettingsViewModel, openUrl: suspend (String) -> Boolean) {
    val currentOpen by rememberUpdatedState(openUrl)
    LaunchedEffect(viewModel) {
        viewModel.effects.collect { effect ->
            when (effect) {
                is McpSettingsEffect.OpenAuthorizationUrl -> {
                    if (!effect.isActive()) return@collect
                    val diagnostic = try {
                        if (currentOpen(effect.url)) null
                        else "This host did not open the browser automatically."
                    } catch (cancelled: CancellationException) {
                        effect.cancel()
                        throw cancelled
                    } catch (failure: Throwable) {
                        formatMcpDiagnostic(failure, knownSecrets = listOf(effect.url))
                    }
                    if (diagnostic != null && effect.isActive()) {
                        effect.onLaunchFailed(diagnostic)
                    }
                }
            }
        }
    }
}

internal fun McpServerSettingsStatus.settingsLabel(): String = when (this) {
    McpServerSettingsStatus.Disabled -> "Disabled"
    is McpServerSettingsStatus.AuthenticationBlocked -> "Authentication: ${state.settingsLabel()}"
    McpServerSettingsStatus.Initializing -> "Initializing / syncing"
    McpServerSettingsStatus.Connecting -> "Connecting"
    is McpServerSettingsStatus.Healthy -> "Healthy ($toolCount ${if (toolCount == 1) "tool" else "tools"})"
    is McpServerSettingsStatus.Failed -> reason.settingsLabel()
    McpServerSettingsStatus.Closed -> "Closed"
}

internal fun McpAuthenticationState.settingsLabel(): String = when (this) {
    McpAuthenticationState.NotConfigured -> "Not configured"
    McpAuthenticationState.LoginRequired -> "Login required"
    McpAuthenticationState.ReauthorizationRequired -> "Login required again"
    McpAuthenticationState.Authorizing -> "Waiting for browser"
    McpAuthenticationState.Authorized -> "Authorized"
    McpAuthenticationState.Refreshing -> "Refreshing"
    is McpAuthenticationState.Failed -> message
}

internal fun McpTransportKind.settingsLabel(): String = when (this) {
    McpTransportKind.StreamableHttp -> "Streamable HTTP"
    McpTransportKind.Stdio -> "stdio"
}

private fun McpClientFailureReason.settingsLabel(): String = when (this) {
    McpClientFailureReason.Transport -> "Failed: Transport"
    McpClientFailureReason.Initialization -> "Failed: Initialization"
    McpClientFailureReason.ConnectionLost -> "Failed: Connection lost"
    McpClientFailureReason.ToolCatalog -> "Failed: Tool catalog"
    McpClientFailureReason.EnvironmentOffline -> "Environment offline"
    McpClientFailureReason.EnvironmentUnsupported -> "Environment unsupported"
}
