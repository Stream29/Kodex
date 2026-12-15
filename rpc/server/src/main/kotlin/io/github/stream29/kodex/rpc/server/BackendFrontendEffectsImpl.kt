package io.github.stream29.kodex.rpc.server

import io.github.stream29.kodex.rpc.models.FrontendErrorAdmission

/** Backend-owned effects used by the global service. */
internal interface BackendFrontendEffects {
    suspend fun removeAuthentication(credentialId: String)
    suspend fun logoutMcp(serverName: String)
    fun reportFrontendError(message: String?): FrontendErrorAdmission
}

internal class BackendFrontendEffectsImpl(
    private val oauth: BackendOAuth,
    private val errors: FrontendErrorQueue,
) : BackendFrontendEffects {
    override suspend fun removeAuthentication(credentialId: String) = oauth.removeAuthentication(credentialId)
    override suspend fun logoutMcp(serverName: String) = oauth.logoutMcpServer(serverName)

    override fun reportFrontendError(message: String?): FrontendErrorAdmission = errors.report(message)

    suspend fun closeAndJoin() {
        errors.closeAndJoin()
    }
}
