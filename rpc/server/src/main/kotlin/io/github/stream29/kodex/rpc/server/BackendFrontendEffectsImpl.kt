package io.github.stream29.kodex.rpc.server

import io.github.stream29.kodex.provider.ProviderOAuth

/** Backend-owned effects used by the global service. */
internal interface BackendFrontendEffects {
    suspend fun removeAuthentication(credentialId: String)
    suspend fun logoutMcp(serverName: String)
    suspend fun reportFrontendError(message: String?)
}

internal class BackendFrontendEffectsImpl(
    private val oauth: ProviderOAuth,
    private val mcpLogin: McpLogin,
    private val reportError: suspend (String?) -> Unit,
) : BackendFrontendEffects {
    override suspend fun removeAuthentication(credentialId: String) = oauth.removeAuthentication(credentialId)
    override suspend fun logoutMcp(serverName: String) = mcpLogin.logoutMcpServer(serverName, oauth.attempts)

    override suspend fun reportFrontendError(message: String?) = reportError(message)
}
