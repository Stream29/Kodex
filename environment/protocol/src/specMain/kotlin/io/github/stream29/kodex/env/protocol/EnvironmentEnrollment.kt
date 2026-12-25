package io.github.stream29.kodex.env.protocol

import io.github.stream29.kodex.identity.ResourceScope
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

public const val EnvironmentEnrollmentRedeemPath: String = "/api/v1/environments/connect/redeem"
public const val EnvironmentConnectUnixScriptPath: String = "/connect.sh"
public const val EnvironmentConnectWindowsScriptPath: String = "/connect.ps1"
public const val EnvironmentCliDownloadPrefix: String = "/downloads/cli"
public const val EnvironmentCliManifestPath: String = "$EnvironmentCliDownloadPrefix/manifest.json"
public const val EnvironmentCliManifestSchemaVersion: Int = 1

/** Boolean flag passed only by unsupervised `daemon enroll` installs so `daemon run` hands off on auto-update drain. */
public const val DaemonAutoUpdateHandoffFlag: String = "--auto-update-handoff"

/** Dedicated exit status returned by marked `daemon run` only after a clean auto-update drain and teardown. */
public const val DaemonAutoUpdateRestartExitCode: Int = 85

/** Set to `"1"` only by a Windows launcher armed with the auto-update restart loop; cleared otherwise. */
public const val LauncherDaemonAutoUpdateHandoffEnvVar: String = "KODEX_LAUNCHER_DAEMON_AUTO_UPDATE_HANDOFF"

@Serializable
public data class EnvironmentCliManifest(
    @SerialName("schema_version") public val schemaVersion: Int,
    public val version: String,
    @SerialName("business_protocol") public val businessProtocol: String,
    public val targets: Map<String, EnvironmentCliTarget>,
    @SerialName("static_base_url") public val staticBaseUrl: String? = null,
)

@Serializable
public data class EnvironmentCliTarget(
    public val core: EnvironmentCliCore,
    public val launcher: EnvironmentCliLauncher,
)

@Serializable
public data class EnvironmentCliCore(
    public val path: String,
    /** SHA-256 and size describe the executable after HTTP decoding. */
    public val sha256: String,
    public val size: Long,
    @SerialName("gzip_available") public val gzipAvailable: Boolean,
)

@Serializable
public data class EnvironmentCliLauncher(
    public val path: String,
    public val sha256: String,
)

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
    /** Optional assertion only. Redemption cannot change the owner bound at issuance. */
    public val scope: ResourceScope? = null,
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
