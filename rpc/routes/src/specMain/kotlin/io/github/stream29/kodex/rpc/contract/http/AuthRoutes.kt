package io.github.stream29.kodex.rpc.contract.http

import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessErrorCode.*
import io.github.stream29.kodex.backend.http.DeviceTokenTarget
import io.github.stream29.kodex.backend.http.IssuedDeviceToken
import io.github.stream29.kodex.env.protocol.EnvironmentEnrollmentRedeemRequest
import io.github.stream29.kodex.env.protocol.EnvironmentEnrollmentRedeemResponse
import io.github.stream29.kodex.rpc.contract.http.BusinessBudget.Q
import io.github.stream29.kodex.rpc.contract.http.BusinessBudget.W
import io.github.stream29.kodex.rpc.models.*
import kotlinx.serialization.builtins.nullable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonObject
import kotlin.reflect.KFunction

/** Separate from authenticated business registration. Options and credentials are native WebAuthn JSON. */
public interface AuthBusiness {
    public suspend fun session(): AuthSession
    public suspend fun loginPassword(request: PasswordLoginRequest): AuthSession
    public suspend fun loginToken(request: TokenLoginRequest): AuthSession
    public suspend fun loginCliPassword(request: CliPasswordLoginRequest): IssuedDeviceToken
    public suspend fun logout()
    public suspend fun passkeyLoginOptions(): JsonObject
    public suspend fun verifyPasskeyLogin(request: VerifyPasskeyRequest): AuthSession
    public suspend fun passkeyRegistrationOptions(request: PasskeyLabelRequest): JsonObject
    public suspend fun verifyPasskeyRegistration(request: VerifyPasskeyRequest): AccessPasskey
    public suspend fun startDeviceAuth(request: StartDeviceAuthRequest): StartDeviceAuthResponse
    public suspend fun pollDeviceAuth(request: PollDeviceAuthRequest): IssuedDeviceToken
    public suspend fun pendingDeviceAuth(request: PendingDeviceAuthRequest): DeviceTokenTarget?
    public suspend fun decideDeviceAuth(request: DecideDeviceAuthRequest): Boolean
    public suspend fun redeemEnvironment(request: EnvironmentEnrollmentRedeemRequest): EnvironmentEnrollmentRedeemResponse
    public suspend fun lookupTenantInvitation(request: LookupTenantInvitationRequest): TenantInvitationPreview
    public suspend fun sendInvitationEmailCode(request: InviteEmailCodeRequest): EmailCodeResult
    /** Creates the user and starts a browser session in one transaction, or returns Rejected without details. */
    public suspend fun acceptTenantInvitation(request: AcceptTenantInvitationRequest): InvitationAcceptance
}

public object AuthRoutes {
    public val session: BusinessHttpRoute<Unit, Unit, AuthSession> =
        auth("AU01", AuthBusiness::session, "/auth/session").get(AuthSession.serializer(), Q)
    public val loginPassword: BusinessHttpRoute<Unit, PasswordLoginRequest, AuthSession> =
        auth("AU02", AuthBusiness::loginPassword, "/auth/login/password", UNAUTHENTICATED, BUSY)
            .post(PasswordLoginRequest.serializer(), AuthSession.serializer(), W)
    public val loginToken: BusinessHttpRoute<Unit, TokenLoginRequest, AuthSession> =
        auth("AU03", AuthBusiness::loginToken, "/auth/login", UNAUTHENTICATED)
            .post(TokenLoginRequest.serializer(), AuthSession.serializer(), W)
    public val loginCliPassword: BusinessHttpRoute<Unit, CliPasswordLoginRequest, IssuedDeviceToken> =
        auth("AU04", AuthBusiness::loginCliPassword, "/auth/cli/login/password", UNAUTHENTICATED, BUSY, INVALID_ACCESS_TARGET)
            .route(BusinessHttpMethod.POST, noUrl, CliPasswordLoginRequest.serializer(), IssuedDeviceToken.serializer(),
                BusinessHttpResponse.Json, W, successStatus = 201)
    public val logout: BusinessHttpRoute<Unit, Unit, Unit> =
        auth("AU05", AuthBusiness::logout, "/auth/logout").command(noUrl, W)
    public val passkeyLoginOptions: BusinessHttpRoute<Unit, Unit, JsonObject> =
        auth("AU06", AuthBusiness::passkeyLoginOptions, "/auth/passkey/login/options").post(noUrl, JsonObject.serializer(), W)
    public val verifyPasskeyLogin: BusinessHttpRoute<Unit, VerifyPasskeyRequest, AuthSession> =
        auth("AU07", AuthBusiness::verifyPasskeyLogin, "/auth/passkey/login/verify", UNAUTHENTICATED)
            .post(VerifyPasskeyRequest.serializer(), AuthSession.serializer(), W)
    public val passkeyRegistrationOptions: BusinessHttpRoute<Unit, PasskeyLabelRequest, JsonObject> =
        auth("AU08", AuthBusiness::passkeyRegistrationOptions, "/auth/passkey/register/options", INVALID_REQUEST)
            .post(PasskeyLabelRequest.serializer(), JsonObject.serializer(), W)
    public val verifyPasskeyRegistration: BusinessHttpRoute<Unit, VerifyPasskeyRequest, AccessPasskey> =
        auth("AU09", AuthBusiness::verifyPasskeyRegistration, "/auth/passkey/register/verify", INVALID_REQUEST)
            .route(BusinessHttpMethod.POST, noUrl, VerifyPasskeyRequest.serializer(), AccessPasskey.serializer(),
                BusinessHttpResponse.Json, W, successStatus = 201)
    public val startDeviceAuth: BusinessHttpRoute<Unit, StartDeviceAuthRequest, StartDeviceAuthResponse> =
        auth("AU10", AuthBusiness::startDeviceAuth, "/auth/device/start", INVALID_ACCESS_TARGET, BUSY)
            .post(StartDeviceAuthRequest.serializer(), StartDeviceAuthResponse.serializer(), W)
    public val pollDeviceAuth: BusinessHttpRoute<Unit, PollDeviceAuthRequest, IssuedDeviceToken> =
        auth("AU11", AuthBusiness::pollDeviceAuth, "/auth/device/poll",
            DEVICE_AUTH_PENDING, DEVICE_AUTH_EXPIRED, DEVICE_AUTH_DENIED, DEVICE_AUTH_SLOW_DOWN)
            .post(PollDeviceAuthRequest.serializer(), IssuedDeviceToken.serializer(), W)
    public val decideDeviceAuth: BusinessHttpRoute<Unit, DecideDeviceAuthRequest, Boolean> =
        auth("AU12", AuthBusiness::decideDeviceAuth, "/auth/device/decide", FORBIDDEN_SCOPE, INVALID_ACCESS_TARGET)
            .post(DecideDeviceAuthRequest.serializer(), Boolean.serializer(), W)
    public val redeemEnvironment: BusinessHttpRoute<Unit, EnvironmentEnrollmentRedeemRequest, EnvironmentEnrollmentRedeemResponse> =
        auth("AU13", AuthBusiness::redeemEnvironment, "/environments/connect/redeem", INVALID_ACCESS_TARGET)
            .post(EnvironmentEnrollmentRedeemRequest.serializer(), EnvironmentEnrollmentRedeemResponse.serializer(), W)
    public val lookupTenantInvitation: BusinessHttpRoute<Unit, LookupTenantInvitationRequest, TenantInvitationPreview> =
        auth("AU14", AuthBusiness::lookupTenantInvitation, "/auth/invitations/lookup", INVALID_INVITATION)
            .post(LookupTenantInvitationRequest.serializer(), TenantInvitationPreview.serializer(), Q)
    public val sendInvitationEmailCode: BusinessHttpRoute<Unit, InviteEmailCodeRequest, EmailCodeResult> =
        auth("AU17", AuthBusiness::sendInvitationEmailCode, "/auth/invitations/email-code",
            INVALID_INVITATION, EMAIL_VERIFICATION_DISABLED, BUSY)
            .post(InviteEmailCodeRequest.serializer(), EmailCodeResult.serializer(), W)
    public val acceptTenantInvitation: BusinessHttpRoute<Unit, AcceptTenantInvitationRequest, InvitationAcceptance> =
        auth("AU15", AuthBusiness::acceptTenantInvitation, "/auth/invitations/accept",
            INVALID_INVITATION, EMAIL_VERIFICATION_DISABLED, RESOURCE_NAME_CONFLICT, BUSY)
            .post(AcceptTenantInvitationRequest.serializer(), InvitationAcceptance.serializer(), W)

    public val pendingDeviceAuth: BusinessHttpRoute<Unit, PendingDeviceAuthRequest, DeviceTokenTarget?> =
        auth("AU16", AuthBusiness::pendingDeviceAuth, "/auth/device/pending")
            .post(PendingDeviceAuthRequest.serializer(), DeviceTokenTarget.serializer().nullable, Q)

    /** These operations require a current user, not just an origin check. */
    public val authenticated: List<BusinessHttpRoute<*, *, *>> = listOf(
        passkeyRegistrationOptions, verifyPasskeyRegistration, pendingDeviceAuth, decideDeviceAuth,
    )
    public val all: List<BusinessHttpRoute<*, *, *>> = authenticated + listOf(
        session, loginPassword, loginToken, loginCliPassword, logout, passkeyLoginOptions, verifyPasskeyLogin,
        startDeviceAuth, pollDeviceAuth, redeemEnvironment, lookupTenantInvitation, sendInvitationEmailCode,
        acceptTenantInvitation,
    )
}

private fun auth(id: String, function: KFunction<*>, path: String, vararg errors: BusinessErrorCode): BusinessOperation =
    BusinessOperation(BusinessFamily.Auth, id, function.name, "/v1$path", BusinessScope.Access, errors.toSet() + RATE_LIMITED + FORBIDDEN)
