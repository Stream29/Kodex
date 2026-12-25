package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.BackendInstanceId
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.parseNormalizedBackendEndpoint
import io.github.stream29.kodex.env.protocol.validateBackendEndpoint
import kotlinx.io.files.Path

/**
 * Returns the host operating system platform of the current runtime.
 */
public expect fun currentOsPlatform(): OsPlatform

/**
 * Returns the default hostname reported during Environment Agent registration and handshake.
 */
public expect fun defaultHostname(): String

/**
 * Resolves the outbound WebSocket URL (`<ws|wss>://<host>[:port][<base>]/agent/v1/connect`)
 * after enforcing [validateBackendEndpoint].
 *
 * @throws IllegalArgumentException if [backendUrl] violates transport security or URL syntax rules.
 */
public expect fun clientAgentWebSocketUrl(
    backendUrl: String,
    allowInsecureLoopback: Boolean = false,
): String

/**
 * Local runtime configuration for a Client Agent execution node.
 *
 * Holds only connection identity, authentication credential, and transport tuning;
 * a Client Agent never creates a business Home directory or replicates Backend databases.
 *
 * [toString] strictly redacts [token] so credentials never leak into logs.
 */
public data class ClientAgentConfig(
    public val backendUrl: String,
    public val token: String,
    public val environmentId: EnvironmentId,
    public val displayName: String,
    public val expectedBackendInstanceId: BackendInstanceId? = null,
    public val hostname: String = defaultHostname(),
    public val osPlatform: OsPlatform = currentOsPlatform(),
    public val allowInsecureLoopback: Boolean = false,
    public val reconnectDelayMillis: Long = 1_000L,
    public val agentConfigFile: Path? = null,
) {
    internal val endpoint = validateBackendEndpoint(backendUrl, allowInsecureLoopback, stripAgentConnectSuffix = true)

    public fun matchesTarget(url: String, environment: String): Boolean =
        environmentId.value == environment && endpoint == parseNormalizedBackendEndpoint(url, stripAgentConnectSuffix = true)

    init {
        require(token.isNotBlank() && token.none { it <= ' ' }) {
            "ClientAgentConfig.token must be non-blank and contain no whitespace"
        }
        require(displayName.isNotBlank()) { "ClientAgentConfig.displayName must not be blank" }
        require(hostname.isNotBlank()) { "ClientAgentConfig.hostname must not be blank" }
        require(reconnectDelayMillis > 0L) {
            "ClientAgentConfig.reconnectDelayMillis must be positive: $reconnectDelayMillis"
        }
    }

    override fun toString(): String =
        "ClientAgentConfig(" +
            "backendUrl=$backendUrl, " +
            "token=<redacted>, " +
            "environmentId=$environmentId, " +
            "displayName=$displayName, " +
            "expectedBackendInstanceId=$expectedBackendInstanceId, " +
            "hostname=$hostname, " +
            "osPlatform=$osPlatform, " +
            "allowInsecureLoopback=$allowInsecureLoopback, " +
            "reconnectDelayMillis=$reconnectDelayMillis, " +
            "agentConfigFile=$agentConfigFile" +
            ")"
}
