@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.environment.host

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.env.protocol.BackendInstanceId
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.DefaultEnvironmentDeadTimeoutMillis
import io.github.stream29.kodex.env.protocol.DefaultEnvironmentHeartbeatIntervalMillis
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.utils.shellclient.AutoDetectedShell
import kotlin.time.Duration
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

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

public interface EnvironmentStore {
    public val ioDispatcher: CoroutineDispatcher
    public fun listEnvironments(): List<PersistedEnvironmentRecord>
    public fun isEnvironmentRevoked(environmentId: EnvironmentId): Boolean
    /** Register metadata, detected shells and a fresh generation atomically, or return null if revoked. */
    public fun registerHandshake(
        environmentId: EnvironmentId,
        displayName: String,
        osPlatform: OsPlatform,
        hostname: String,
        discoveredShells: List<AutoDetectedShell>,
        hostDefaultShell: String?,
    ): ConnectionGeneration?
    public fun isCurrentGeneration(environmentId: EnvironmentId, generation: ConnectionGeneration): Boolean
    public fun updateEnvironmentHeartbeat(environmentId: EnvironmentId, heartbeatAt: Instant, generation: ConnectionGeneration): Boolean
    public fun getEnvironment(environmentId: EnvironmentId): PersistedEnvironmentRecord?
    /** Returns true if a non-revoked row matched, even for the same name. Errors propagate. */
    public fun renameEnvironment(environmentId: EnvironmentId, displayName: String): Boolean
}

/** One live daemon connection `(environmentId, tokenId)` pair to reverify in batch. */
public data class ActiveConnectionAuthCheck(
    public val environmentId: EnvironmentId,
    public val tokenId: String,
)

public interface EnvironmentAuthPort {
    public val backendInstanceId: BackendInstanceId
    public fun isTokenActive(tokenId: String): Boolean
    public fun findRevokedConnections(connections: Collection<ActiveConnectionAuthCheck>): Set<ActiveConnectionAuthCheck>
    public suspend fun issueEnrollment(token: String, enrollment: StoredEnvironmentEnrollment, ttl: Duration)
    public suspend fun consumeEnrollment(token: String): StoredEnvironmentEnrollment?
    public suspend fun issueDeviceTokens(environmentId: EnvironmentId, displayName: String): Pair<String, String>
}

/** Atomically revoke the node and its device tokens under the same admission lock as Hello. */
public fun interface OnEnvironmentRevoked {
    public fun revoke(environmentId: EnvironmentId): Pair<Boolean, List<String>>
}

public interface EnvironmentEnvInjector {
    public suspend fun inject(
        environmentId: EnvironmentId, operation: EnvironmentOperation.SpawnTerminal,
        agentId: AgentId, invocationId: String?,
    ): InjectedEnvironment
    public suspend fun revokeCredential(credentialId: String)
    public suspend fun revokeByEnvironment(environmentId: EnvironmentId, generation: ConnectionGeneration? = null)
}

public class InjectedEnvironment(public val credentialId: String, public val variables: Map<String, String>)
