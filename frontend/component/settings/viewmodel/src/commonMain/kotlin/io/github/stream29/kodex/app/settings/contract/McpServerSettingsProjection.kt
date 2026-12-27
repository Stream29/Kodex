package io.github.stream29.kodex.app.settings.contract

import io.github.stream29.kodex.mcp.contract.McpAuthenticationState
import io.github.stream29.kodex.mcp.contract.McpClientState
import io.github.stream29.kodex.mcp.contract.McpManagedServerState

public actual fun McpManagedServerState.asMcpServerSettingsState(): McpServerSettingsState =
    McpServerSettingsState(
        serverName = serverName,
        serverId = serverId,
        owner = owner,
        readOnly = readOnly,
        editGeneration = editGeneration,
        transport = transport,
        enabled = enabled,
        authentication = authentication,
        status = when {
            !enabled -> McpServerSettingsStatus.Disabled
            authentication.isBlocked() || connection == McpClientState.AuthenticationBlocked ->
                McpServerSettingsStatus.AuthenticationBlocked(
                    authentication, (connection as? McpClientState.Failed)?.diagnostic,
                )
            else -> when (val clientState = connection) {
                McpClientState.Initializing -> McpServerSettingsStatus.Initializing
                null, McpClientState.Connecting -> McpServerSettingsStatus.Connecting
                McpClientState.Healthy -> McpServerSettingsStatus.Healthy(toolCount)
                is McpClientState.Failed -> McpServerSettingsStatus.Failed(clientState.reason, clientState.diagnostic)
                McpClientState.Closed -> McpServerSettingsStatus.Closed
                McpClientState.AuthenticationBlocked -> McpServerSettingsStatus.AuthenticationBlocked(authentication)
            }
        },
        headerNames = headerNames,
        oauth = oauth,
        streamableHttpUrl = streamableHttpUrl,
        description = description,
        stdioEnvironmentId = stdioEnvironmentId,
        stdioCommand = stdioCommand,
    )

private fun McpAuthenticationState.isBlocked(): Boolean = when (this) {
    McpAuthenticationState.NotConfigured, McpAuthenticationState.Authorized -> false
    else -> true
}
