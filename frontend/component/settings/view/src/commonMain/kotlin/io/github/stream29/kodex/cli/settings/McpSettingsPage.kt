package io.github.stream29.kodex.cli.settings

import androidx.compose.runtime.*
import io.github.stream29.kodex.app.mcpsettings.*
import io.github.stream29.kodex.app.settings.contract.McpServerSettingsState
import io.github.stream29.kodex.app.settings.contract.McpServerSettingsStatus
import io.github.stream29.kodex.frontend.component.widgets.ui.*
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.mcp.contract.*
import io.github.stream29.kodex.rpc.contract.http.ResourceRef
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.StateFlow

@Composable
public actual fun McpSettingsPage(
    viewModel: McpSettingsViewModel,
    renderer: SettingsRenderer,
    dialogRenderer: McpDialogRenderer,
    environments: StateFlow<List<EnvironmentDescriptor>>,
    loginAvailable: Boolean,
    transferAction: ResourceScopeTransferAction?,
) {
    val state = viewModel.state.collectAsState().value
    if (state.closed) return
    val envList = viewModel.bindingTargets(environments.collectAsState().value)
    key(viewModel) {
        when (val route = state.route) {
            McpSettingsRoute.Overview -> McpSettingsContent(
                servers = state.servers,
                environments = envList,
                pendingServers = state.pendingServers,
                reconnectingServers = state.reconnectingServers,
                returnFocusServerName = state.returnFocusServerName,
                renderer = renderer,
                onAdd = if (state.canWrite) viewModel::add else null,
                onOpenDetails = { viewModel.openDetail(it.serverName) },
                onSetEnabled = viewModel::setEnabled,
                onReconnect = viewModel::reconnect,
            )
            is McpSettingsRoute.Detail -> {
                val server = state.servers.firstOrNull { it.serverName == route.serverName }
                if (server == null) {
                    McpSettingsContent(
                        servers = state.servers,
                        environments = envList,
                        pendingServers = state.pendingServers,
                        reconnectingServers = state.reconnectingServers,
                        returnFocusServerName = state.returnFocusServerName,
                        renderer = renderer,
                        onAdd = if (state.canWrite) viewModel::add else null,
                        onOpenDetails = { viewModel.openDetail(it.serverName) },
                        onSetEnabled = viewModel::setEnabled,
                        onReconnect = viewModel::reconnect,
                    )
                } else {
                    val manual = remember(state.authorizationRevision, server.serverName) {
                        viewModel.manualAuthorizations().firstOrNull {
                            it.serverName == server.serverName && it.isActive()
                        }
                    }?.takeIf { it.isActive() }
                    McpDetailPageContent(
                        server = server,
                        environments = envList,
                        operationError = route.error,
                        isPending = server.serverName in state.pendingServers,
                        isReconnecting = server.serverName in state.reconnectingServers,
                        loginAvailable = loginAvailable,
                        manualAuthorization = manual,
                        renderer = renderer,
                        dialogRenderer = dialogRenderer,
                        onDismissError = viewModel::dismissDetailError,
                        onEdit = { viewModel.edit(server) },
                        onDelete = { viewModel.requestDelete(server) },
                        onSetEnabled = { viewModel.setEnabled(server, !server.enabled) },
                        onLogin = { viewModel.login(server.serverName) },
                        onCancelLogin = {
                            manual?.takeIf { it.isActive() }?.cancel?.invoke()
                                ?: viewModel.cancelLogin(server.serverName)
                        },
                        onLogout = { viewModel.logout(server.serverName) },
                        onReconnect = { viewModel.reconnect(server) },
                        transferAction = transferAction,
                    )
                }
            }
        }
    }
}

@Composable
public actual fun McpSettingsContent(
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
) {
    val environmentLabels = remember(environments) {
        environments.associate { it.environmentId.value to it.settingsDisplayLabel() }
    }
    UiColumn {
        renderer.SectionHeader("MCP servers") {
            if (onAdd != null) renderer.Action("Add", onClick = onAdd, enabled = true, autoFocus = false, role = UiActionRole.Secondary)
        }
        if (servers.isEmpty()) UiText("None configured", UiTextRole.Supporting)
        servers.forEach { server ->
            key(server.owner, server.serverId ?: server.serverName) {
                val isPending = server.serverName in pendingServers
                val isReconnecting = server.serverName in reconnectingServers
                val transportSummary = when (server.transport) {
                    McpTransportKind.StreamableHttp -> {
                        val endpoint = server.streamableHttpUrl?.let(::extractUrlHost) ?: server.streamableHttpUrl
                        if (endpoint.isNullOrBlank()) "HTTP" else "HTTP ($endpoint)"
                    }
                    McpTransportKind.Stdio -> {
                        val envLabel = server.stdioEnvironmentId?.let { id -> environmentLabels[id] ?: id }
                        if (envLabel.isNullOrBlank()) "stdio" else "stdio ($envLabel)"
                    }
                }
                val descriptionLine = server.description.lineSequence().firstOrNull { it.isNotBlank() }?.trim()
                val supporting = listOfNotNull(transportSummary, descriptionLine).joinToString("\n")
                renderer.Entry(
                    label = server.serverName,
                    supportingText = supporting,
                    trailingText = if (isPending) "Updating…" else server.status.settingsLabel(),
                    trailingTone = if (isPending) UiBadgeTone.Warning else server.status.settingsTone(),
                    enabled = true,
                    autoFocus = returnFocusServerName == server.serverName,
                    trailingActions = if (server.readOnly) null else ({
                        renderer.InlineToggle(
                            label = "Enabled",
                            contentDescription = "${server.serverName}: Enabled",
                            checked = server.enabled,
                            onChange = { next -> onSetEnabled(server, next) },
                            enabled = !isPending,
                        )
                        if (server.status is McpServerSettingsStatus.Failed) {
                            renderer.Action(
                                label = if (isReconnecting) "Reconnecting…" else "Reconnect",
                                onClick = { onReconnect(server) },
                                enabled = !isReconnecting,
                                autoFocus = false,
                                role = UiActionRole.Secondary,
                            )
                        }
                    }),
                ) {
                    onOpenDetails(server)
                }
            }
        }
    }
}

@Composable
private fun McpDetailPageContent(
    server: McpServerSettingsState,
    environments: List<EnvironmentDescriptor>,
    operationError: String?,
    isPending: Boolean,
    isReconnecting: Boolean,
    loginAvailable: Boolean,
    manualAuthorization: McpManualAuthorization?,
    renderer: SettingsRenderer,
    dialogRenderer: McpDialogRenderer,
    onDismissError: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onSetEnabled: () -> Unit,
    onLogin: () -> Unit,
    onCancelLogin: () -> Unit,
    onLogout: () -> Unit,
    onReconnect: () -> Unit,
    transferAction: ResourceScopeTransferAction?,
) {
    val status = server.status
    UiColumn {
        if (server.readOnly) {
            McpDetailRow("Transport", server.transport.settingsLabel())
            McpDetailRow("Status", status.settingsLabel())
            McpDetailRow("Authentication", server.authentication.settingsLabel())
            return@UiColumn
        }

        if (manualAuthorization != null && manualAuthorization.isActive()) {
            renderer.Section("Browser authorization") {
                dialogRenderer.ManualAuthorization(
                    authorization = manualAuthorization,
                    showCancel = server.authentication != McpAuthenticationState.Authorizing,
                )
            }
        }

        if (operationError != null) {
            UiProse(operationError, UiTextRole.Error)
            UiActions {
                renderer.Action(
                    label = "Dismiss",
                    onClick = onDismissError,
                    enabled = true,
                    autoFocus = false,
                    role = UiActionRole.Normal,
                )
            }
        }

        renderer.Section("Overview") {
            if (server.description.isNotBlank()) UiProse("Description: ${server.description}", UiTextRole.Supporting)
            McpDetailRow("Transport", server.transport.settingsLabel())
            when (status) {
                is McpServerSettingsStatus.Healthy -> McpDetailRow("Tools", "${status.toolCount}")
                else -> McpDetailRow("Status", status.settingsLabel())
            }
            if (server.authentication !in listOf(McpAuthenticationState.Authorized, McpAuthenticationState.NotConfigured)) {
                McpDetailRow("Authentication", server.authentication.settingsLabel())
            }
            server.streamableHttpUrl?.let { McpDetailRow("URL", it) }
            server.stdioEnvironmentId?.let { id ->
                McpDetailRow(
                    "Target environment",
                    environments.firstOrNull { it.environmentId.value == id }?.settingsDisplayLabel() ?: id,
                )
            }
            server.stdioCommand?.let { command ->
                val isLongCommand = command.contains('\n') || command.length > 120
                var commandExpanded by remember(server.serverName, command) { mutableStateOf(!isLongCommand) }
                renderer.SectionHeader("Command") {
                    if (isLongCommand) {
                        renderer.Action(
                            label = if (commandExpanded) "Hide" else "Show full",
                            onClick = { commandExpanded = !commandExpanded },
                            enabled = true,
                            autoFocus = false,
                            role = UiActionRole.Normal,
                        )
                    }
                    dialogRenderer.CopyAction("Copy", command)
                }
                if (commandExpanded) {
                    UiCodeBlock(command, UiTextRole.Body)
                } else {
                    val preview = command.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
                    UiCodeBlock(if (preview.length > 120) preview.take(120) + "…" else "$preview …", UiTextRole.Body)
                }
            }
            if (server.headerNames.isNotEmpty()) {
                McpDetailRow("Headers", "${server.headerNames.joinToString()} (values hidden)")
            }
            server.oauth?.let { oauth ->
                McpDetailRow("OAuth client", oauth.clientId ?: "Dynamic registration pending")
                McpDetailRow("OAuth client secret", if (oauth.hasClientSecret) "Configured" else "None")
                oauth.resource?.let { McpDetailRow("OAuth resource", it) }
                if (oauth.scopes.isNotEmpty()) McpDetailRow("OAuth scopes", oauth.scopes.joinToString())
            }
        }

        renderer.Section("Actions") {
            UiActions {
                when (server.authentication) {
                    McpAuthenticationState.LoginRequired,
                    McpAuthenticationState.ReauthorizationRequired,
                    is McpAuthenticationState.Failed,
                    -> renderer.Action(
                        label = "Log in",
                        onClick = onLogin,
                        enabled = loginAvailable,
                        autoFocus = false,
                        role = UiActionRole.Primary,
                    )
                    McpAuthenticationState.Authorized,
                    McpAuthenticationState.Refreshing,
                    -> renderer.Action(
                        label = "Log out",
                        onClick = onLogout,
                        enabled = true,
                        autoFocus = false,
                        role = UiActionRole.Normal,
                    )
                    McpAuthenticationState.Authorizing -> renderer.Action(
                        label = "Cancel login",
                        onClick = onCancelLogin,
                        enabled = true,
                        autoFocus = false,
                        role = UiActionRole.Normal,
                    )
                    McpAuthenticationState.NotConfigured -> Unit
                }
                if (status is McpServerSettingsStatus.Failed) {
                    renderer.Action(
                        label = if (isReconnecting) "Reconnecting…" else "Reconnect",
                        onClick = onReconnect,
                        enabled = !isReconnecting,
                        autoFocus = false,
                        role = UiActionRole.Secondary,
                    )
                }
                renderer.Action(
                    label = if (isPending) "Updating…" else if (server.enabled) "Disable" else "Enable",
                    onClick = onSetEnabled,
                    enabled = !isPending,
                    autoFocus = false,
                    role = UiActionRole.Secondary,
                )
                renderer.Action(
                    label = "Edit",
                    onClick = onEdit,
                    enabled = !isPending,
                    autoFocus = false,
                    role = UiActionRole.Normal,
                )
                server.serverId?.takeIf(String::isNotBlank)?.let { serverId ->
                    transferAction?.labelFor(server.owner)?.let { transferLabel ->
                        renderer.Action(
                            label = transferLabel,
                            onClick = {
                                transferAction.request(server.serverName, ResourceRef.McpServerById(serverId), server.owner)
                            },
                            enabled = !isPending,
                            autoFocus = false,
                            role = UiActionRole.Secondary,
                        )
                    }
                }
                renderer.Action(
                    label = "Delete",
                    onClick = onDelete,
                    enabled = !isPending,
                    autoFocus = false,
                    role = UiActionRole.Destructive,
                )
            }
            if (!loginAvailable) {
                UiText("Provider sign-in is unavailable in this host. Use the Native client.", UiTextRole.Supporting)
            }
        }

        status.connectionFailureDiagnostic()?.takeIf(String::isNotBlank)?.let { diagnostic ->
            val escaped = remember(diagnostic) {
                buildString {
                    diagnostic.forEach { char ->
                        if (char != '\n' && char != '\t' && char.isISOControl()) {
                            append("\\u").append(char.code.toString(16).padStart(4, '0'))
                        } else append(char)
                    }
                }
            }
            val isLong = escaped.contains('\n') || escaped.length > 120
            var expanded by remember(server.serverName, escaped) { mutableStateOf(!isLong) }
            renderer.SectionHeader("Failure details") {
                if (isLong) {
                    renderer.Action(
                        label = if (expanded) "Collapse" else "Expand",
                        onClick = { expanded = !expanded },
                        enabled = true,
                        autoFocus = false,
                        role = UiActionRole.Normal,
                    )
                }
                dialogRenderer.CopyAction("Copy", escaped)
            }
            if (expanded) {
                UiCodeBlock(escaped, UiTextRole.Error)
            } else {
                val firstLine = escaped.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
                val summary = if (firstLine.length > 120) firstLine.take(120) + "…" else firstLine
                UiText(summary, UiTextRole.Error, maximumLines = 2)
            }
        }
    }
}

@Composable
private fun McpDetailRow(label: String, value: String) {
    UiText("$label: $value", UiTextRole.Supporting)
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
        is McpSettingsDialog.Editing -> key(viewModel, dialog.token) {
            val token = dialog.token
            val isReadOnly = {
                val latest = viewModel.state.value
                val current = latest.dialog
                latest.closed || current !is McpSettingsDialog.Editing || current.token !== token || current.saving
            }
            val inventory = if (dialog.draft.transport == McpTransportKind.Stdio) {
                viewModel.bindingTargets(environments.collectAsState().value)
            } else emptyList()
            renderer.Editor(
                dialog, inventory, isReadOnly, { viewModel.updateDraft(token, it) }, { viewModel.dismiss(token) },
                { viewModel.save(token, environments.value) },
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
                        else "Could not confirm whether the browser opened. Check your browser before retrying."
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
    is McpServerSettingsStatus.Healthy -> "$toolCount ${if (toolCount == 1) "tool" else "tools"}"
    is McpServerSettingsStatus.Failed -> reason.settingsLabel()
    McpServerSettingsStatus.Closed -> "Closed"
}

internal fun McpServerSettingsStatus.settingsTone(): UiBadgeTone = when (this) {
    is McpServerSettingsStatus.Healthy -> UiBadgeTone.Positive
    McpServerSettingsStatus.Disabled, McpServerSettingsStatus.Closed -> UiBadgeTone.Neutral
    McpServerSettingsStatus.Initializing,
    McpServerSettingsStatus.Connecting,
    is McpServerSettingsStatus.AuthenticationBlocked,
    -> UiBadgeTone.Warning
    is McpServerSettingsStatus.Failed -> UiBadgeTone.Error
}

private fun McpServerSettingsStatus.connectionFailureDiagnostic(): String? = when (this) {
    is McpServerSettingsStatus.Failed -> diagnostic
    is McpServerSettingsStatus.AuthenticationBlocked -> connectionDiagnostic
    else -> null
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
}
