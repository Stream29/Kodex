@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.auth.CloudTlsConfig
import io.github.stream29.kodex.environment.host.EnvironmentHubConfig
import io.github.stream29.kodex.app.backend.persistence.CommandAdmissionRedisRoot
import io.github.stream29.kodex.app.backend.persistence.validatePresealConfiguration
import io.github.stream29.kodex.agentturn.core.TurnWatchdog
import io.github.stream29.kodex.env.protocol.BackendInstanceId
import io.github.stream29.kodex.env.protocol.parseNormalizedBackendEndpoint
import java.net.URI

public enum class CloudBackendRole(public val wireValue: String) {
    Api("api"), Worker("worker"), All("all");

    internal val runsApi: Boolean get() = this != Worker
    internal val runsWorker: Boolean get() = this != Api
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
    /** Explicit opt-in for managed turn retention (`KODEX_TURN_MANAGED_RETENTION`); defaults off. */
    public val turnManagedRetention: Boolean = false,
    public val authReverifyIntervalMs: Long = DefaultAuthReverifyIntervalMs,
    public val commandAdmissionNamespace: String = "default",
    public val injectKodexSystemPrompt: Boolean = true,
    public val sseMaxPerCredential: Int = DefaultSseMaxPerCredential,
    public val sseMaxPerInstance: Int = DefaultSseMaxPerInstance,
    /** Pin the front door's public clientAuth leaf on a private loopback HTTPS upstream. */
    public val ingressClientCertificatePath: String? = System.getenv("KODEX_INGRESS_CERT"),
    public val publicStaticBaseUrl: String? = null,
    public val role: CloudBackendRole = CloudBackendRole.All,
    public val workerProbeHost: String = DefaultWorkerProbeHost,
    public val workerProbePort: Int = DefaultWorkerProbePort,
    public val turnDrainTimeoutMs: Long = DefaultTurnDrainTimeoutMs,
    public val smtpConfigPath: String? = null,
    /** Persistent read-only H3/maintenance pre-seal directive file path (API/All only; HU39 L50). */
    public val presealFilePath: String? = null,
    /** Writable disk emptyDir path persisting highest pre-seal generation across restarts (API/All only). */
    public val presealStateFilePath: String? = null,
    /** Optional local JSON status file path written atomically with pre-seal and in-flight join state (API/All only). */
    public val presealStatusFilePath: String? = null,
    /** Pinned image digest or artifact SHA-256 verified against pre-seal directives (required when pre-seal is set). */
    public val presealImageDigest: String? = null,
    /** Optional one-time trusted bootstrap anchor file path consumed on first clean idle initialization (API/All only). */
    public val presealBootstrapFilePath: String? = null,
) {
    init {
        if (role != CloudBackendRole.All) {
            val url = publicBaseUrl.orEmpty().trim()
            val uri = runCatching { URI(url) }.getOrNull()
            require(uri?.host != null && uri.scheme.equals("https", ignoreCase = true) &&
                runCatching { parseNormalizedBackendEndpoint(url) }.isSuccess
            ) { "--role ${role.wireValue} requires a valid HTTPS --public-base-url." }
        }
        require(workerProbeHost.isNotBlank()) { "--worker-probe-host must not be blank." }
        require(workerProbePort in 0..65535) { "Invalid --worker-probe-port: $workerProbePort" }
        require(turnDrainTimeoutMs >= 0) { "--turn-drain-timeout-ms must be non-negative." }
        if (publicStaticBaseUrl != null) {
            val uri = runCatching { URI(publicStaticBaseUrl) }.getOrNull()
            val host = uri?.host
            // Round-trip only the HTTPS authority: exclude credentials, paths, queries and fragments.
            require(uri != null && host != null && '%' !in host &&
                (uri.port == -1 || uri.port in 1..65535) &&
                publicStaticBaseUrl == "https://${host.lowercase()}" + if (uri.port == -1) "" else ":${uri.port}"
            ) { "--public-static-base-url must be an HTTPS origin (https://host[:port])." }
        }
        if (role.runsApi && ingressClientCertificatePath != null) {
            require(ingressClientCertificatePath.isNotBlank()) { "KODEX_INGRESS_CERT must not be blank." }
            require(host == "127.0.0.1" && tls != null && !insecureHttp) {
                "KODEX_INGRESS_CERT requires HTTPS on 127.0.0.1 with --tls-cert and --tls-key, without --insecure-http."
            }
        }
        if (role.runsApi && smtpConfigPath != null) {
            require(
                smtpConfigPath.isNotBlank() &&
                    smtpConfigPath.none { it <= '\u001F' || it == '\u007F' || it in '\u0080'..'\u009F' },
            ) {
                "--smtp-config / KODEX_SMTP_CONFIG must not be blank or contain control characters."
            }
        }
        if (role.runsApi) {
            validatePresealConfiguration(
                directivePath = presealFilePath,
                statePath = presealStateFilePath,
                statusPath = presealStatusFilePath,
                imageDigest = presealImageDigest,
                bootstrapAnchorPath = presealBootstrapFilePath,
            )
        } else {
            require(
                presealFilePath == null &&
                    presealStateFilePath == null &&
                    presealStatusFilePath == null &&
                    presealImageDigest == null &&
                    presealBootstrapFilePath == null,
            ) {
                "Pre-seal options apply only to API/All roles, not worker."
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
        public const val DefaultWorkerProbeHost: String = "0.0.0.0"
        public const val DefaultWorkerProbePort: Int = 8081
        public const val DefaultTurnDrainTimeoutMs: Long = 90_000L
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

/** Runtime handle for a started cloud backend HTTP/HTTPS server. */
public data class CloudBackendHandle(
    public val boundPort: Int,
    public val isTls: Boolean,
    public val backendInstanceId: BackendInstanceId,
    public val environmentHub: EnvironmentConnectionHub,
    public val turnWatchdog: TurnWatchdog? = null,
    public val agentCliRegistry: AgentCliCredentialRegistry? = null,
)
