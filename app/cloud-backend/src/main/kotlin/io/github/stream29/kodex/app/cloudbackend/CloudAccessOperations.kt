package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.app.backend.persistence.PostgresAuthTokenStore
import io.github.stream29.kodex.auth.AuthService
import io.github.stream29.kodex.backend.http.DeviceTokenRecord
import io.github.stream29.kodex.backend.http.DeviceTokenTarget
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.environment.host.EnvironmentInventory
import io.github.stream29.kodex.rpc.models.AccessDeviceRole
import io.github.stream29.kodex.rpc.models.AccessDeviceToken
import io.github.stream29.kodex.rpc.models.AccessPasskey
import io.github.stream29.kodex.rpc.models.AccessPasswordChangeResult
import io.github.stream29.kodex.rpc.models.ChangeAccessPassword
import io.github.stream29.kodex.rpc.models.CreateAccessDeviceToken
import io.github.stream29.kodex.rpc.models.EnvironmentConnectCommand
import io.github.stream29.kodex.rpc.models.EnvironmentConnectRequest
import io.github.stream29.kodex.rpc.models.IssuedAccessDeviceToken
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlinx.coroutines.withContext

internal class CloudAccessOperations(
    private val tokenStore: PostgresAuthTokenStore,
    private val auth: AuthService,
    private val rateLimitIp: String,
    private val onTokenRevoked: (String) -> Unit,
    private val connectStore: EnvironmentInventory,
    private val backendBaseUrl: String = "",
) {
    suspend fun listDeviceTokens(): List<AccessDeviceToken> = withContext(tokenStore.ioDispatcher) {
        auth.listTokens().map { it.accessInfo() }
    }

    suspend fun createDeviceToken(request: CreateAccessDeviceToken): IssuedAccessDeviceToken {
        val wireRole = if (request.role == AccessDeviceRole.Frontend) "frontend" else "agent"
        val target = DeviceTokenTarget.parse(wireRole, request.label, request.environmentId)
            ?: throw IllegalArgumentException(
                "Use a device label and role frontend, or role agent with an environment ID.", InvalidAccessDeviceTarget(),
            )
        val expiresAt = request.expiresInDays?.let {
            if (it !in 1..3650) throw IllegalArgumentException("Device token lifetime must be 1–3650 days.", InvalidAccessDeviceTarget())
            Clock.System.now() + it.days
        }
        return withContext(tokenStore.ioDispatcher) {
            val issued = auth.createToken(target, expiresAt)
            IssuedAccessDeviceToken(issued.record.accessInfo(), issued.plaintextToken)
        }
    }

    suspend fun revokeDeviceToken(id: String): Boolean {
        val exactId = id.trim()
        val revoked = withContext(tokenStore.ioDispatcher) { auth.revokeToken(exactId) }
        if (revoked) onTokenRevoked(exactId)
        return revoked
    }

    suspend fun createEnvironmentConnectCommand(request: EnvironmentConnectRequest): EnvironmentConnectCommand =
        connectStore.createConnectCommand(backendBaseUrl, request)

    suspend fun listPasskeys(): List<AccessPasskey> = withContext(tokenStore.ioDispatcher) {
        auth.listPasskeys().map { AccessPasskey(it.id, it.label, it.createdAt, it.lastUsedAt) }
    }

    suspend fun deletePasskey(id: String): Boolean =
        withContext(tokenStore.ioDispatcher) { auth.deletePasskey(id) }

    suspend fun changeAccessPassword(request: ChangeAccessPassword): AccessPasswordChangeResult {
        val current = request.currentPassword.toCharArray()
        val replacement = request.newPassword.toCharArray()
        return try {
            withContext(tokenStore.ioDispatcher) { auth.changePassword(rateLimitIp, current, replacement) }
        } finally {
            current.fill('\u0000')
            replacement.fill('\u0000')
        }
    }

    suspend fun logoutAllBrowserSessions() {
        withContext(tokenStore.ioDispatcher) { auth.logoutAllBrowserSessions() }
    }
}

internal class InvalidAccessDeviceTarget : Exception()

private fun DeviceTokenRecord.accessInfo(): AccessDeviceToken = AccessDeviceToken(
    id = tokenId,
    label = label,
    role = when (role) {
        TokenRole.FrontendClient -> AccessDeviceRole.Frontend
        TokenRole.EnvironmentAgent -> AccessDeviceRole.Agent
        TokenRole.AgentCli -> error("CLI credentials are not durable device tokens.")
    },
    environmentId = boundEnvironmentId?.value,
    createdAt = createdAt,
    expiresAt = expiresAt,
    revokedAt = revokedAt,
)
