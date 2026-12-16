package io.github.stream29.kodex.rpc.server

/** Backend-owned effects used by the global service. */
internal interface BackendFrontendEffects {
    suspend fun removeAuthentication(credentialId: String)
    suspend fun logoutMcp(serverName: String)
    suspend fun reportFrontendError(message: String?)
}

internal class BackendFrontendEffectsImpl(
    private val oauth: BackendOAuth,
    private val reportError: suspend (String?) -> Unit,
) : BackendFrontendEffects {
    override suspend fun removeAuthentication(credentialId: String) = oauth.removeAuthentication(credentialId)
    override suspend fun logoutMcp(serverName: String) = oauth.logoutMcpServer(serverName)

    override suspend fun reportFrontendError(message: String?) = reportError(message)
}
