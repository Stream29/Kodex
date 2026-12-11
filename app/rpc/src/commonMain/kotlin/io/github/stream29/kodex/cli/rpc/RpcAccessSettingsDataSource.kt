package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.app.settings.contract.AccessSettingsDataSource
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.models.ChangeAccessPassword
import io.github.stream29.kodex.rpc.models.CreateAccessDeviceToken

/** Bind each call to the current peer; never reissue a mutation across reconnect. */
internal class RpcAccessSettingsDataSource(private val rpc: () -> GlobalBusiness) : AccessSettingsDataSource {
    override suspend fun listDeviceTokens() = rpc().listDeviceTokens()
    override suspend fun createDeviceToken(request: CreateAccessDeviceToken) = rpc().createDeviceToken(request)
    override suspend fun revokeDeviceToken(id: String) = rpc().revokeDeviceToken(id)
    override suspend fun listPasskeys() = rpc().listPasskeys()
    override suspend fun deletePasskey(id: String) = rpc().deletePasskey(id)
    override suspend fun changePassword(request: ChangeAccessPassword) = rpc().changeAccessPassword(request)
    override suspend fun logoutAllBrowserSessions() = rpc().logoutAllBrowserSessions()
}
