@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.utils.redis.CommandAdmissionRedisRoot
import io.github.stream29.kodex.agentturn.core.TurnWatchdog
import io.github.stream29.kodex.env.protocol.BackendInstanceId
import io.github.stream29.kodex.env.protocol.DefaultEnvironmentDeadTimeoutMillis
import io.github.stream29.kodex.env.protocol.DefaultEnvironmentHeartbeatIntervalMillis
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.TokenRole
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Instant

/** Direct TLS certificate and private key paths for Ktor Jetty HTTPS/WSS serving. */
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
    public val cliAssetsDir: String? = null,
    public val cliReleaseBaseUrl: String? = null,
    public val sessionTtlSeconds: Long = DefaultBrowserSessionTtlSeconds,
    public val environmentHub: EnvironmentHubConfig = EnvironmentHubConfig(),
    public val turnKeyPrefix: String = DefaultTurnKeyPrefix,
    public val turnLeaseTtlMs: Long = DefaultTurnLeaseTtlMs,
    public val turnClaimTtlMs: Long = DefaultTurnClaimTtlMs,
    public val turnWatchdogIntervalMs: Long = DefaultTurnWatchdogIntervalMs,
    public val turnWakeupPrefetch: Int = DefaultTurnWakeupPrefetch,
    public val authReverifyIntervalMs: Long = DefaultAuthReverifyIntervalMs,
    public val commandAdmissionNamespace: String = "default",
    public val injectKodexSystemPrompt: Boolean = true,
    public val sseMaxPerCredential: Int = DefaultSseMaxPerCredential,
    public val sseMaxPerInstance: Int = DefaultSseMaxPerInstance,
    /** Pin the front door's public clientAuth leaf on a private loopback HTTPS upstream. */
    public val ingressClientCertificatePath: String? = System.getenv("KODEX_INGRESS_CERT"),
) {
    init {
        if (ingressClientCertificatePath != null) {
            require(ingressClientCertificatePath.isNotBlank()) { "KODEX_INGRESS_CERT must not be blank." }
            require(host == "127.0.0.1" && tls != null && !insecureHttp) {
                "KODEX_INGRESS_CERT requires HTTPS on 127.0.0.1 with --tls-cert and --tls-key, without --insecure-http."
            }
        }
        require(sseMaxPerCredential > 0 && sseMaxPerCredential <= sseMaxPerInstance) {
            "SSE limits must satisfy 0 < sseMaxPerCredential <= sseMaxPerInstance."
        }
        require(host.isNotBlank()) { "Bind host must not be blank." }
        require(port in 0..65535) { "Bind port must be in 0..65535: $port" }
        require(sessionTtlSeconds > 0L) { "sessionTtlSeconds must be positive: $sessionTtlSeconds" }
        require(turnKeyPrefix.trimEnd(':').isNotBlank()) { "turnKeyPrefix must not be blank." }
        require(turnLeaseTtlMs > 0L) { "turnLeaseTtlMs must be positive: $turnLeaseTtlMs" }
        require(turnClaimTtlMs > 0L) { "turnClaimTtlMs must be positive: $turnClaimTtlMs" }
        require(turnWatchdogIntervalMs > 0L) { "turnWatchdogIntervalMs must be positive: $turnWatchdogIntervalMs" }
        require(turnWakeupPrefetch >= 0) { "turnWakeupPrefetch must be non-negative: $turnWakeupPrefetch" }
        require(authReverifyIntervalMs > 0L) { "authReverifyIntervalMs must be positive: $authReverifyIntervalMs" }
        require(commandAdmissionNamespace.matches(Regex("[A-Za-z0-9_-]{1,64}"))) { "Invalid command admission namespace." }
        val turnPrefix = turnKeyPrefix.trimEnd(':')
        val commandPrefix = "$CommandAdmissionRedisRoot:$commandAdmissionNamespace"
        require(turnPrefix != commandPrefix && !commandPrefix.startsWith("$turnPrefix:") &&
            !turnPrefix.startsWith("$commandPrefix:")) { "Redis turn and command admission prefixes must not overlap." }
    }

    public companion object {
        public const val DefaultBrowserSessionTtlSeconds: Long = 30L * 24L * 3600L
        public const val DefaultTurnKeyPrefix: String = "kodex:turn"
        public const val DefaultTurnLeaseTtlMs: Long = 5_000L
        public const val DefaultTurnClaimTtlMs: Long = 10_000L
        public const val DefaultTurnWatchdogIntervalMs: Long = 1_000L
        public const val DefaultTurnWakeupPrefetch: Int = 8
        public const val DefaultAuthReverifyIntervalMs: Long = 5_000L
        // Up to 134 direct subscriptions plus transient overlap during reconnects.
        public const val DefaultSseMaxPerCredential: Int = 192
        // Three such workspaces can share an instance with room for concurrent admissions.
        public const val DefaultSseMaxPerInstance: Int = 512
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
    @SerialName("token_label") public val tokenLabel: String? = null,
    @SerialName("backend_instance_id") public val backendInstanceId: String? = null,
    @SerialName("setup_required") public val setupRequired: Boolean = false,
    @SerialName("passkey_available") public val passkeyAvailable: Boolean = false,
    public val username: String? = null,
)

/** Runtime handle for a started cloud backend HTTP/HTTPS server. */
public data class CloudBackendHandle(
    public val boundPort: Int,
    public val isTls: Boolean,
    public val backendInstanceId: BackendInstanceId,
    public val environmentHub: EnvironmentConnectionHub,
    public val turnWatchdog: TurnWatchdog? = null,
    public val agentCliRegistry: AgentCliCredentialRegistry? = null,
)
