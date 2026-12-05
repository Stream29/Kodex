package io.github.stream29.kodex.env.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

public const val EnvironmentEnrollmentRedeemPath: String = "/api/v1/environments/connect/redeem"
public const val EnvironmentConnectUnixScriptPath: String = "/connect.sh"
public const val EnvironmentConnectWindowsScriptPath: String = "/connect.ps1"
public const val EnvironmentCliDownloadPrefix: String = "/downloads/cli"

/** Validates optional user-provided environment display names before persisting or embedding in commands. */
public fun normalizeOptionalEnvironmentDisplayName(raw: String?): String? {
    if (raw == null) return null
    val trimmed = raw.trim()
    require(trimmed.isNotEmpty()) { "Environment displayName must not be blank." }
    require(trimmed.length <= 128) { "Environment displayName exceeds maximum length of 128: ${trimmed.length}" }
    require(trimmed.none(Char::isISOControl)) { "Environment displayName must not contain control characters." }
    return trimmed
}

/** Exchanges a single-use enrollment token for paired [TokenRole.EnvironmentAgent] and 1:1 [TokenRole.FrontendClient] credentials. */
@Serializable
public data class EnvironmentEnrollmentRedeemRequest(
    @SerialName("enrollment_token")
    public val enrollmentToken: String,
    @SerialName("display_name")
    public val displayName: String? = null,
    public val hostname: String? = null,
    @SerialName("os_platform")
    public val osPlatform: OsPlatform? = null,
) {
    override fun toString(): String =
        "EnvironmentEnrollmentRedeemRequest(enrollmentToken=<redacted>, displayName=$displayName, hostname=$hostname, osPlatform=$osPlatform)"
}

/** Returned once over TLS when a remote daemon redeems an enrollment token. */
@Serializable
public data class EnvironmentEnrollmentRedeemResponse(
    @SerialName("environment_id")
    public val environmentId: EnvironmentId,
    @SerialName("display_name")
    public val displayName: String,
    @SerialName("agent_token")
    public val agentToken: String,
    @SerialName("client_token")
    public val clientToken: String,
    @SerialName("backend_url")
    public val backendUrl: String,
) {
    override fun toString(): String =
        "EnvironmentEnrollmentRedeemResponse(environmentId=$environmentId, displayName=$displayName, agentToken=<redacted>, clientToken=<redacted>, backendUrl=$backendUrl)"
}
