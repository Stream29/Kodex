package io.github.stream29.kodex.rpc.client.http

import io.github.stream29.kodex.env.protocol.EnvironmentEnrollmentRedeemRequest
import io.github.stream29.kodex.rpc.contract.http.AuthBusiness
import io.github.stream29.kodex.rpc.contract.http.AuthRoutes as A
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpRoute
import io.github.stream29.kodex.rpc.models.*

public actual fun httpAuthBusiness(client: BusinessHttpClient): AuthBusiness = HttpAuthBusiness(client)

private class HttpAuthBusiness(private val http: BusinessHttpClient) : AuthBusiness {
    private suspend fun <B, R> call(route: BusinessHttpRoute<Unit, B, R>, request: B) = http.unary(route, Unit, request)

    override suspend fun session() = call(A.session, Unit)
    override suspend fun loginPassword(request: PasswordLoginRequest) = call(A.loginPassword, request)
    override suspend fun loginToken(request: TokenLoginRequest) = call(A.loginToken, request)
    override suspend fun loginCliPassword(request: CliPasswordLoginRequest) = call(A.loginCliPassword, request)
    override suspend fun logout() = call(A.logout, Unit)
    override suspend fun passkeyLoginOptions() = call(A.passkeyLoginOptions, Unit)
    override suspend fun verifyPasskeyLogin(request: VerifyPasskeyRequest) = call(A.verifyPasskeyLogin, request)
    override suspend fun passkeyRegistrationOptions(request: PasskeyLabelRequest) = call(A.passkeyRegistrationOptions, request)
    override suspend fun verifyPasskeyRegistration(request: VerifyPasskeyRequest) = call(A.verifyPasskeyRegistration, request)
    override suspend fun startDeviceAuth(request: StartDeviceAuthRequest) = call(A.startDeviceAuth, request)
    override suspend fun pollDeviceAuth(request: PollDeviceAuthRequest) = call(A.pollDeviceAuth, request)
    override suspend fun pendingDeviceAuth(request: PendingDeviceAuthRequest) = call(A.pendingDeviceAuth, request)
    override suspend fun decideDeviceAuth(request: DecideDeviceAuthRequest) = call(A.decideDeviceAuth, request)
    override suspend fun redeemEnvironment(request: EnvironmentEnrollmentRedeemRequest) = call(A.redeemEnvironment, request)
    override suspend fun lookupTenantInvitation(request: LookupTenantInvitationRequest) = call(A.lookupTenantInvitation, request)
    override suspend fun sendInvitationEmailCode(request: InviteEmailCodeRequest) = call(A.sendInvitationEmailCode, request)
    override suspend fun acceptTenantInvitation(request: AcceptTenantInvitationRequest) = call(A.acceptTenantInvitation, request)
}
