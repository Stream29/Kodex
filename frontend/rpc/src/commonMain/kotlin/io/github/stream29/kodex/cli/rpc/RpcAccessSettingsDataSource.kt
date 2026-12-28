package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.app.settings.contract.AccessSettingsDataSource
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.models.AccessPasswordChangeResult
import io.github.stream29.kodex.rpc.models.AccountEmailCodeRequest
import io.github.stream29.kodex.rpc.models.ChangeAccessPassword
import io.github.stream29.kodex.rpc.models.ConfirmEmailRequest
import io.github.stream29.kodex.rpc.models.CreateAccessDeviceToken

/** Bind each call to the current peer; never reissue a mutation across reconnect. */
internal class RpcAccessSettingsDataSource(
    private val rpc: () -> GlobalBusiness,
    private val runPasswordChange: (suspend (suspend () -> AccessPasswordChangeResult) -> AccessPasswordChangeResult)? = null,
) : AccessSettingsDataSource {
    override suspend fun listDeviceTokens() = rpc().listDeviceTokens()
    override suspend fun createDeviceToken(request: CreateAccessDeviceToken) = rpc().createDeviceToken(request)
    override suspend fun revokeDeviceToken(id: String) = rpc().revokeDeviceToken(id)
    override suspend fun listPasskeys() = rpc().listPasskeys()
    override suspend fun deletePasskey(id: String) = rpc().deletePasskey(id)
    override suspend fun changePassword(request: ChangeAccessPassword): AccessPasswordChangeResult {
        val call: suspend () -> AccessPasswordChangeResult = { rpc().changeAccessPassword(request) }
        return runPasswordChange?.invoke(call) ?: call()
    }
    override suspend fun logoutAllBrowserSessions() = rpc().logoutAllBrowserSessions()
    override suspend fun accountEmail() = rpc().accountEmail()
    override suspend fun sendAccountEmailCode(request: AccountEmailCodeRequest) = rpc().sendAccountEmailCode(request)
    override suspend fun confirmAccountEmail(request: ConfirmEmailRequest) = rpc().confirmAccountEmail(request)
}
