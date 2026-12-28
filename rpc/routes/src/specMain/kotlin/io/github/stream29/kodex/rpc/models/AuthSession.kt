package io.github.stream29.kodex.rpc.models

import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.TenantRole
import io.github.stream29.kodex.identity.UserId
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/** Anonymous probes advertise server capabilities, never an account or a cache partition. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
public data class AuthSession(
    public val authenticated: Boolean,
    @SerialName("business_protocol") public val businessProtocol: String,
    @EncodeDefault(EncodeDefault.Mode.NEVER) @SerialName("token_label") public val tokenLabel: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) @SerialName("backend_instance_id") public val backendInstanceId: String? = null,
    @SerialName("passkey_available") public val passkeyAvailable: Boolean = false,
    @EncodeDefault(EncodeDefault.Mode.NEVER) @SerialName("user_id") public val userId: UserId? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) public val username: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) public val email: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) @SerialName("display_name") public val displayName: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) @SerialName("tenant_id") public val tenantId: TenantId? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) @SerialName("tenant_name") public val tenantName: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) public val role: TenantRole? = null,
) {
    init {
        if (authenticated) {
            require(!backendInstanceId.isNullOrBlank() && userId != null && username != null && displayName != null)
            require((parseLoginIdentity(username) as? LoginIdentity.Username)?.value == username)
            if (email != null) require((parseLoginIdentity(email) as? LoginIdentity.Email)?.value == email)
            require(normalizeDisplayName(displayName) == displayName)
            require(tenantId != null && !tenantName.isNullOrBlank() && role != null)
        } else {
            require(tokenLabel == null && backendInstanceId == null && userId == null && username == null)
            require(email == null && displayName == null && tenantId == null && tenantName == null && role == null)
        }
    }

    override fun toString(): String =
        "AuthSession(authenticated=$authenticated, businessProtocol=$businessProtocol, " +
            "tokenLabel=$tokenLabel, backendInstanceId=$backendInstanceId, passkeyAvailable=$passkeyAvailable, " +
            "userId=$userId, username=$username, email=${if (email != null) "<redacted>" else null}, " +
            "displayName=$displayName, tenantId=$tenantId, tenantName=$tenantName, role=$role)"
}

/** Result of accepting a tenant invitation. Never discloses why an attempt was rejected. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
public data class InvitationAcceptance(
    public val session: AuthSession? = null,
    @EncodeDefault(EncodeDefault.Mode.ALWAYS)
    public val status: String = if (session == null) "Rejected" else "Accepted",
) {
    init {
        if (session == null) {
            require(status == "Rejected")
        } else {
            require(session.authenticated)
            require(status == "Accepted")
        }
    }

    override fun toString(): String = "InvitationAcceptance(status=$status)"
}

@Serializable
public class PasswordLoginRequest(public val login: String, public val password: String) {
    override fun toString(): String = "PasswordLoginRequest(redacted)"
}

@Serializable
public class TokenLoginRequest(public val token: String)

@Serializable
public data class PasskeyLabelRequest(public val label: String)

@Serializable
public class VerifyPasskeyRequest(public val challenge: String, public val credential: JsonObject)

@Serializable
public data class StartDeviceAuthRequest(
    public val role: String,
    public val label: String,
    @SerialName("environment_id") public val environmentId: String? = null,
    @SerialName("os_platform") public val osPlatform: OsPlatform? = null,
    public val hostname: String? = null,
    /** Hint for the approval page only; the approver selects the actual owner. */
    public val scope: ResourceScope? = null,
)

@Serializable
public class StartDeviceAuthResponse(
    @SerialName("device_code") public val deviceCode: String,
    @SerialName("user_code") public val userCode: String,
    @SerialName("verification_uri") public val verificationUri: String,
    @SerialName("interval_seconds") public val intervalSeconds: Int,
)

@Serializable
public class PollDeviceAuthRequest(@SerialName("device_code") public val deviceCode: String)

@Serializable
public class PendingDeviceAuthRequest(@SerialName("user_code") public val userCode: String)

@Serializable
public class DecideDeviceAuthRequest(
    @SerialName("user_code") public val userCode: String,
    public val approved: Boolean,
    public val scope: ResourceScope? = null,
)

@Serializable
public class LookupTenantInvitationRequest(public val token: String) {
    override fun toString(): String = "LookupTenantInvitationRequest(redacted)"
}

@Serializable
public data class RevokeTenantInvitationRequest(public val inviteId: String)
