package io.github.stream29.kodex.app.settings.contract

import io.github.stream29.kodex.mcp.contract.McpAuthenticationState
import io.github.stream29.kodex.mcp.contract.McpClientState
import io.github.stream29.kodex.mcp.contract.McpManagedServerState

public actual fun McpManagedServerState.asMcpServerSettingsState(): McpServerSettingsState =
    McpServerSettingsState(
        serverName = serverName,
        transport = transport,
        enabled = enabled,
        authentication = authentication,
        status = when {
            !enabled -> McpServerSettingsStatus.Disabled
            authentication.isBlocked() || connection == McpClientState.AuthenticationBlocked ->
                McpServerSettingsStatus.AuthenticationBlocked(authentication)
            else -> when (val clientState = connection) {
                McpClientState.Initializing -> McpServerSettingsStatus.Initializing
                null, McpClientState.Connecting -> McpServerSettingsStatus.Connecting
                McpClientState.Healthy -> McpServerSettingsStatus.Healthy(toolCount)
                is McpClientState.Failed -> McpServerSettingsStatus.Failed(clientState.reason)
                McpClientState.Closed -> McpServerSettingsStatus.Closed
                McpClientState.AuthenticationBlocked -> McpServerSettingsStatus.AuthenticationBlocked(authentication)
            }
        },
        headerNames = headerNames,
        environmentNames = environmentNames,
        oauth = oauth,
        streamableHttpUrl = streamableHttpUrl,
        stdioCommand = stdioCommand,
        stdioArguments = stdioArguments,
        stdioWorkingDirectory = stdioWorkingDirectory,
        description = description,
        stdioEnvironmentId = stdioEnvironmentId,
    )

private fun McpAuthenticationState.isBlocked(): Boolean = when (this) {
    McpAuthenticationState.NotConfigured, McpAuthenticationState.Authorized -> false
    else -> true
}
