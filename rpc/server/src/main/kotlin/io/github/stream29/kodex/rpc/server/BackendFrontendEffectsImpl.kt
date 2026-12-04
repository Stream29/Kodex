package io.github.stream29.kodex.rpc.server

import io.github.stream29.kodex.mcp.contract.McpOperationRejected
import io.github.stream29.kodex.rpc.models.FrontendErrorAdmission
import io.github.stream29.kodex.rpc.models.OAuthLoginEvent
import io.github.stream29.kodex.rpc.models.OAuthTarget
import io.github.stream29.kodex.rpc.models.OpenAiOAuthTarget
import kotlinx.coroutines.flow.Flow

/** Backend-owned effects used by the global service. */
internal interface BackendFrontendEffects {
    fun startOAuth(target: OAuthTarget): Flow<OAuthLoginEvent>
    suspend fun cancelOAuth(attemptId: Long)
    suspend fun removeAuthentication(credentialId: String)
    suspend fun logoutMcp(serverName: String)
    fun reportFrontendError(message: String?): FrontendErrorAdmission
}

internal class BackendFrontendEffectsImpl(
    private val owned: BackendOwnedOAuth,
    private val oauth: BackendOAuth,
    private val errors: FrontendErrorQueue,
) : BackendFrontendEffects {
    override fun startOAuth(target: OAuthTarget): Flow<OAuthLoginEvent> = owned.start(target)
    override suspend fun cancelOAuth(attemptId: Long) = owned.cancel(attemptId)

    override suspend fun removeAuthentication(credentialId: String) {
        if (credentialId.isNotBlank()) {
            owned.cancelTarget(OAuthTarget.OpenAi(OpenAiOAuthTarget.Relogin(credentialId)))
        }
        oauth.removeAuthentication(credentialId)
    }

    override suspend fun logoutMcp(serverName: String) {
        if (owned.isTargetBusy(OAuthTarget.Mcp(serverName))) {
            throw IllegalArgumentException(
                "MCP server '$serverName' is currently authorizing.",
                McpOperationRejected.oauthBusy(),
            )
        }
        oauth.logoutMcpServer(serverName)
    }

    override fun reportFrontendError(message: String?): FrontendErrorAdmission = when (errors.admit(message)) {
        FrontendErrorQueue.Admission.ADMITTED -> FrontendErrorAdmission.Admitted
        FrontendErrorQueue.Admission.OVERLOADED -> FrontendErrorAdmission.RejectedOverload
        FrontendErrorQueue.Admission.CLOSED -> error("Frontend error owner is closed.")
    }

    suspend fun closeAndJoin() {
        closeBackendResources(null, { owned.closeAndJoin() }, { errors.closeAndJoin() })
    }
}
