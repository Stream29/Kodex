@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentturn.core.TurnWatchdog
import io.github.stream29.kodex.env.protocol.BackendInstanceId
import io.github.stream29.kodex.env.protocol.DefaultEnvironmentDeadTimeoutMillis
import io.github.stream29.kodex.env.protocol.DefaultEnvironmentHeartbeatIntervalMillis
import io.github.stream29.kodex.env.protocol.EnvironmentCapabilities
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.TokenRole
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Instant

/** Direct TLS certificate and private key paths for Ktor Netty HTTPS/WSS serving. */
public data class CloudTlsConfig(
    public val certificatePath: String,
    public val privateKeyPath: String,
    public val privateKeyPassword: String? = null,
) {
    init {
        require(certificatePath.isNotBlank()) { "TLS certificate path must not be blank." }
        require(privateKeyPath.isNotBlank()) { "TLS private key path must not be blank." }
    }

    override fun toString(): String =
        "CloudTlsConfig(certificatePath=$certificatePath, privateKeyPath=$privateKeyPath, " +
            "privateKeyPassword=${if (privateKeyPassword != null) "<redacted>" else "null"})"
}

/** OpenAI Cloud Auth probe and Device Code Auth endpoint configuration. */
public data class CloudOAuthOpenAiConfig(
    public val deviceAuthStartUrl: String = DefaultOpenAiDeviceAuthStartUrl,
    public val deviceAuthPollUrl: String = DefaultOpenAiDeviceAuthPollUrl,
    public val verificationUri: String = DefaultOpenAiDeviceVerificationUri,
    public val clientId: String = DefaultOpenAiDeviceClientId,
) {
    init {
        require(deviceAuthStartUrl.isNotBlank()) { "OpenAI device auth start URL must not be blank." }
        require(deviceAuthPollUrl.isNotBlank()) { "OpenAI device auth poll URL must not be blank." }
        require(verificationUri.isNotBlank()) { "OpenAI verification URI must not be blank." }
        require(clientId.isNotBlank()) { "OpenAI client ID must not be blank." }
    }

    public companion object {
        public const val DefaultOpenAiDeviceAuthStartUrl: String =
            "https://auth.openai.com/api/accounts/deviceauth/usercode"
        public const val DefaultOpenAiDeviceAuthPollUrl: String =
            "https://auth.openai.com/api/accounts/deviceauth/token"
        public const val DefaultOpenAiDeviceVerificationUri: String =
            "https://auth.openai.com/codex/device"
        public const val DefaultOpenAiDeviceClientId: String =
            "app_EMoamEEZ73f0CkXaXp7hrann"
    }
}

/** Heartbeat and liveness watchdog configuration for Environment Agent WebSocket connections. */
public data class EnvironmentHubConfig(
    public val heartbeatIntervalMillis: Long = DefaultEnvironmentHeartbeatIntervalMillis,
    public val deadTimeoutMillis: Long = DefaultEnvironmentDeadTimeoutMillis,
    public val agentCliTokenTtlSeconds: Long = DefaultAgentCliTokenTtlSeconds,
) {
    init {
        require(heartbeatIntervalMillis > 0L) { "heartbeatIntervalMillis must be positive: $heartbeatIntervalMillis" }
        require(deadTimeoutMillis > heartbeatIntervalMillis) {
            "deadTimeoutMillis ($deadTimeoutMillis) must be greater than heartbeatIntervalMillis ($heartbeatIntervalMillis)"
        }
        require(agentCliTokenTtlSeconds > 0L) { "agentCliTokenTtlSeconds must be positive: $agentCliTokenTtlSeconds" }
    }

    public companion object {
        public const val DefaultAgentCliTokenTtlSeconds: Long = 15L * 60L
    }
}

/** Server transport, static hosting, and session configuration for [withCloudBackendServer]. */
public data class CloudBackendServerConfig(
    public val host: String = "127.0.0.1",
    public val port: Int = 8443,
    public val tls: CloudTlsConfig? = null,
    public val trustedProxies: List<String> = emptyList(),
    public val insecureHttp: Boolean = false,
    public val publicBaseUrl: String? = null,
    public val staticDir: String? = null,
    public val workingDirectory: String,
    public val sessionTtlSeconds: Long = DefaultBrowserSessionTtlSeconds,
    public val openAiOAuth: CloudOAuthOpenAiConfig = CloudOAuthOpenAiConfig(),
    public val environmentHub: EnvironmentHubConfig = EnvironmentHubConfig(),
    public val turnKeyPrefix: String = DefaultTurnKeyPrefix,
    public val turnLeaseTtlMs: Long = DefaultTurnLeaseTtlMs,
    public val turnClaimTtlMs: Long = DefaultTurnClaimTtlMs,
    public val turnWatchdogIntervalMs: Long = DefaultTurnWatchdogIntervalMs,
    public val turnWakeupPrefetch: Int = DefaultTurnWakeupPrefetch,
) {
    init {
        require(host.isNotBlank()) { "Bind host must not be blank." }
        require(port in 0..65535) { "Bind port must be in 0..65535: $port" }
        require(workingDirectory.isNotBlank() && '\u0000' !in workingDirectory) {
            "Working directory must be non-blank and free of NUL characters."
        }
        require(sessionTtlSeconds > 0L) { "sessionTtlSeconds must be positive: $sessionTtlSeconds" }
        require(turnKeyPrefix.trimEnd(':').isNotBlank()) { "turnKeyPrefix must not be blank." }
        require(turnLeaseTtlMs > 0L) { "turnLeaseTtlMs must be positive: $turnLeaseTtlMs" }
        require(turnClaimTtlMs > 0L) { "turnClaimTtlMs must be positive: $turnClaimTtlMs" }
        require(turnWatchdogIntervalMs > 0L) { "turnWatchdogIntervalMs must be positive: $turnWatchdogIntervalMs" }
        require(turnWakeupPrefetch >= 0) { "turnWakeupPrefetch must be non-negative: $turnWakeupPrefetch" }
    }

    public companion object {
        public const val DefaultBrowserSessionTtlSeconds: Long = 30L * 24L * 3600L
        public const val DefaultTurnKeyPrefix: String = "kodex:turn"
        public const val DefaultTurnLeaseTtlMs: Long = 5_000L
        public const val DefaultTurnClaimTtlMs: Long = 10_000L
        public const val DefaultTurnWatchdogIntervalMs: Long = 1_000L
        public const val DefaultTurnWakeupPrefetch: Int = 8
    }
}

/** Metadata for one persisted cloud device token (never contains plaintext or hash). */
@Serializable
public data class DeviceTokenRecord(
    @SerialName("token_id") public val tokenId: String,
    public val label: String,
    public val role: TokenRole = TokenRole.FrontendClient,
    @SerialName("bound_environment_id") public val boundEnvironmentId: EnvironmentId? = null,
    @SerialName("created_at") public val createdAt: Instant,
    @SerialName("expires_at") public val expiresAt: Instant? = null,
    @SerialName("revoked_at") public val revokedAt: Instant? = null,
    @SerialName("last_used_at") public val lastUsedAt: Instant? = null,
)

/** Persisted metadata for one registered execution environment in `cloud_environments`. */
@Serializable
public data class PersistedEnvironmentRecord(
    @SerialName("environment_id") public val environmentId: EnvironmentId,
    @SerialName("display_name") public val displayName: String,
    @SerialName("os_platform") public val osPlatform: OsPlatform,
    public val hostname: String,
    public val capabilities: EnvironmentCapabilities,
    @SerialName("revoked_at") public val revokedAt: Instant? = null,
    @SerialName("last_heartbeat_at") public val lastHeartbeatAt: Instant? = null,
    @SerialName("created_at") public val createdAt: Instant,
)

/** One-time issuance response carrying [plaintextToken] (redacted in [toString]). */
@Serializable
public data class IssuedDeviceToken(
    public val record: DeviceTokenRecord,
    @SerialName("token") public val plaintextToken: String,
) {
    override fun toString(): String = "IssuedDeviceToken(record=$record, plaintextToken=<redacted>)"
}

/** Response payload for `GET /api/v1/auth/session` and `POST /api/v1/auth/login`. */
@Serializable
public data class CloudSessionAuthInfo(
    public val authenticated: Boolean,
    @SerialName("business_protocol") public val businessProtocol: String,
    @SerialName("working_directory") public val workingDirectory: String? = null,
    @SerialName("token_label") public val tokenLabel: String? = null,
    @SerialName("backend_instance_id") public val backendInstanceId: String? = null,
)

/** Response payload for `POST /api/v1/oauth/openai/probe`. */
@Serializable
public data class OpenAiCloudAuthProbeResponse(
    public val mode: String,
    @SerialName("callback_url") public val callbackUrl: String? = null,
    @SerialName("device_auth_supported") public val deviceAuthSupported: Boolean = true,
)

/** Response payload for `POST /api/v1/oauth/openai/device/start`. */
@Serializable
public data class OpenAiDeviceAuthStartResponse(
    @SerialName("device_auth_id") public val deviceAuthId: String,
    @SerialName("user_code") public val userCode: String,
    @SerialName("verification_uri") public val verificationUri: String,
    @SerialName("interval_seconds") public val intervalSeconds: Int,
)

/** Response payload for `POST /api/v1/oauth/openai/device/poll`. */
@Serializable
public data class OpenAiDeviceAuthPollResponse(
    public val status: String,
    public val error: String? = null,
)

/** Runtime handle for a started cloud backend HTTP/HTTPS server. */
public data class CloudBackendHandle(
    public val boundPort: Int,
    public val isTls: Boolean,
    public val backendInstanceId: BackendInstanceId,
    public val environmentHub: EnvironmentConnectionHub,
    public val turnWatchdog: TurnWatchdog? = null,
)

/** Gateway abstraction for OpenAI Device Code Auth so production HTTP and test mocks share one contract. */
public interface OpenAiDeviceAuthGateway {
    public suspend fun startDeviceAuth(): OpenAiDeviceAuthStartResponse
    public suspend fun pollDeviceAuth(deviceAuthId: String, userCode: String? = null): OpenAiDeviceAuthPollResponse
}
