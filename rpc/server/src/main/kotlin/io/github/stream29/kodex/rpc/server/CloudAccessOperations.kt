package io.github.stream29.kodex.rpc.server

import io.github.stream29.kodex.rpc.contract.GlobalRpc
import io.github.stream29.kodex.rpc.models.AccessDeviceToken
import io.github.stream29.kodex.rpc.models.AccessPasskey
import io.github.stream29.kodex.rpc.models.AccessPasswordChangeResult
import io.github.stream29.kodex.rpc.models.ChangeAccessPassword
import io.github.stream29.kodex.rpc.models.CreateAccessDeviceToken
import io.github.stream29.kodex.rpc.models.EnvironmentConnectCommand
import io.github.stream29.kodex.rpc.models.EnvironmentConnectRequest
import io.github.stream29.kodex.rpc.models.IssuedAccessDeviceToken

/** Cloud identity operations supplied by the authenticated transport; callers never provide transport identity. */
public interface CloudAccessOperations {
    public suspend fun listDeviceTokens(): List<AccessDeviceToken>
    public suspend fun createDeviceToken(request: CreateAccessDeviceToken): IssuedAccessDeviceToken
    public suspend fun revokeDeviceToken(id: String): Boolean
    public suspend fun createEnvironmentConnectCommand(request: EnvironmentConnectRequest): EnvironmentConnectCommand
    public suspend fun listPasskeys(): List<AccessPasskey>
    public suspend fun deletePasskey(id: String): Boolean
    public suspend fun changeAccessPassword(request: ChangeAccessPassword): AccessPasswordChangeResult
    public suspend fun logoutAllBrowserSessions()
}

internal fun cloudAccessUnavailable(): Nothing = error("Cloud access management is not available on this connection.")

internal class CloudGlobalRpc(
    global: GlobalRpc,
    private val access: CloudAccessOperations,
) : GlobalRpc by global {
    override suspend fun listDeviceTokens(): List<AccessDeviceToken> = access.listDeviceTokens()
    override suspend fun createDeviceToken(request: CreateAccessDeviceToken): IssuedAccessDeviceToken =
        access.createDeviceToken(request)
    override suspend fun revokeDeviceToken(id: String): Boolean = access.revokeDeviceToken(id)
    override suspend fun createEnvironmentConnectCommand(request: EnvironmentConnectRequest): EnvironmentConnectCommand =
        access.createEnvironmentConnectCommand(request)
    override suspend fun listPasskeys(): List<AccessPasskey> = access.listPasskeys()
    override suspend fun deletePasskey(id: String): Boolean = access.deletePasskey(id)
    override suspend fun changeAccessPassword(request: ChangeAccessPassword): AccessPasswordChangeResult =
        access.changeAccessPassword(request)
    override suspend fun logoutAllBrowserSessions(): Unit = access.logoutAllBrowserSessions()
}
