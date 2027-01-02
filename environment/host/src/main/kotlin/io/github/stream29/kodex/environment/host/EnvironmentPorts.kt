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
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.identity.UserContext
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
    public val owner: ResourceOwner,
    @SerialName("display_name") public val displayName: String,
    @SerialName("os_platform") public val osPlatform: OsPlatform,
    public val hostname: String,
    @SerialName("revoked_at") public val revokedAt: Instant? = null,
    @SerialName("last_heartbeat_at") public val lastHeartbeatAt: Instant? = null,
    @SerialName("created_at") public val createdAt: Instant,
)

/**
 * Read-only preflight snapshot from `cloud_environments` before mutating `next_connection_generation`.
 * [currentGeneration] is `null` when PG's `next_connection_generation` is at its initial `0` value
 * so valid protocol [ConnectionGeneration] (`>= 1`) is never constructed from `0` (`P1-5 A`).
 */
public data class EnvironmentHandshakePreflight(
    public val owner: ResourceOwner,
    public val currentGeneration: ConnectionGeneration?,
    public val lastHeartbeatAt: Instant?,
) {
    init {
        require(owner != ResourceOwner.Platform) { "Registered environment owner must not be Platform." }
    }
}

/** Generation and owner returned from the same `cloud_environments` registration row. */
public data class EnvironmentHandshakeRegistration(
    public val generation: ConnectionGeneration,
    public val owner: ResourceOwner,
    public val previousGeneration: ConnectionGeneration? =
        if (generation.value > 1L) ConnectionGeneration(generation.value - 1L) else null,
) {
    init {
        require(owner != ResourceOwner.Platform) { "Registered environment owner must not be Platform." }
    }
}

/** Outcome of an atomic PG handshake generation registration attempt (`P1-5 B`). */
public sealed interface EnvironmentHandshakeRegisterResult {
    public data class Committed(public val registration: EnvironmentHandshakeRegistration) : EnvironmentHandshakeRegisterResult
    public data object Revoked : EnvironmentHandshakeRegisterResult
    public data class OwnerChanged(public val actualOwner: ResourceOwner) : EnvironmentHandshakeRegisterResult
    public data object AbortedBeforeCommit : EnvironmentHandshakeRegisterResult
}

public interface EnvironmentStore {
    public val ioDispatcher: CoroutineDispatcher
    /** Infrastructure snapshot for daemon inventory reconciliation, not a user catalog. */
    public fun listEnvironments(): List<PersistedEnvironmentRecord>
    /** Lists revoked and active environments visible to [caller] from committed storage. */
    public fun listVisibleEnvironments(caller: UserContext): List<PersistedEnvironmentRecord>
    public fun isEnvironmentRevoked(environmentId: EnvironmentId): Boolean
    /**
     * Read-only preflight check returning the active owner and current generation for an enrolled,
     * non-revoked environment without incrementing `next_connection_generation`.
     */
    public fun inspectHandshakeEnvironment(environmentId: EnvironmentId): EnvironmentHandshakePreflight?
    /**
     * Row-lock serialized inspection (`SET LOCAL lock_timeout` + `SELECT ... FOR UPDATE`) that
     * waits for any in-flight `registerHandshakeAttempt` transaction to release its row lock and
     * commit or roll back before reading the post-transaction generation snapshot (`P1-5 C`).
     */
    public fun inspectHandshakeEnvironmentLocked(environmentId: EnvironmentId): EnvironmentHandshakePreflight?
    /**
     * Update only an enrolled environment and return generation and owner from that same updated row.
     * Missing and revoked registrations both fail closed.
     */
    public fun registerHandshake(
        environmentId: EnvironmentId,
        displayName: String,
        osPlatform: OsPlatform,
        hostname: String,
        discoveredShells: List<AutoDetectedShell>,
        hostDefaultShell: String?,
    ): EnvironmentHandshakeRegistration?
    /**
     * Registers a handshake inside a single PG transaction that verifies [expectedOwner], optionally
     * enforces [expectedPreviousGeneration] when [checkExpectedPreviousGeneration] is true, and runs
     * non-suspending [beforeCommit] before JDBC `COMMIT`; returning `false` from [beforeCommit] or
     * observing owner/generation drift rolls back PG before any generation bump becomes visible (`P1-5 B/C`).
     */
    public fun registerHandshakeAttempt(
        environmentId: EnvironmentId,
        displayName: String,
        osPlatform: OsPlatform,
        hostname: String,
        discoveredShells: List<AutoDetectedShell>,
        hostDefaultShell: String?,
        expectedOwner: ResourceOwner? = null,
        expectedPreviousGeneration: ConnectionGeneration? = null,
        checkExpectedPreviousGeneration: Boolean = false,
        beforeCommit: ((EnvironmentHandshakeRegistration) -> Boolean)? = null,
    ): EnvironmentHandshakeRegisterResult
    /**
     * Atomically rolls back an unpublished handshake's `next_connection_generation` bump via exact
     * CAS on [expectedNewGeneration] (restoring [previousGeneration]?.value ?: 0L). Callers MUST
     * check the returned [Boolean] and record unsettled state if compensation is unconfirmed (`P1-5`).
     */
    public fun rollbackUnpublishedGeneration(
        environmentId: EnvironmentId,
        expectedNewGeneration: ConnectionGeneration,
        previousGeneration: ConnectionGeneration?,
    ): Boolean
    public fun isCurrentGeneration(environmentId: EnvironmentId, generation: ConnectionGeneration): Boolean
    public fun updateEnvironmentHeartbeat(environmentId: EnvironmentId, heartbeatAt: Instant, generation: ConnectionGeneration): Boolean
    /** Runtime binding checks the live registration rather than trusting a cached inventory. */
    public fun bindEnvironment(caller: UserContext, environmentId: EnvironmentId): PersistedEnvironmentRecord?
    /** Returns true if a non-revoked row matched [expectedOwner], even for the same name. Errors propagate. */
    public fun renameEnvironment(
        caller: UserContext,
        expectedOwner: ResourceOwner,
        environmentId: EnvironmentId,
        displayName: String,
    ): Boolean
    /** Atomically switches a non-revoked environment between the caller's private and tenant scopes. */
    public fun transferEnvironmentScope(
        caller: UserContext,
        environmentId: EnvironmentId,
        targetScope: ResourceScope,
    ): EnvironmentScopeTransferResult
}

public sealed interface EnvironmentScopeTransferResult {
    public data class Transferred(public val owner: ResourceOwner, public val changed: Boolean) : EnvironmentScopeTransferResult
    public data object NotFound : EnvironmentScopeTransferResult
    public data object Forbidden : EnvironmentScopeTransferResult
    public data object NameConflict : EnvironmentScopeTransferResult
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

/** Recheck the issuer and create the owned environment before issuing its tokens in the same transaction. */
public fun interface EnvironmentEnrollmentIssuer {
    public suspend fun issueDeviceTokens(
        caller: UserContext, owner: ResourceOwner, environmentId: EnvironmentId, displayName: String,
    ): Pair<String, String>
}

/** Atomically revoke the node and its device tokens under the same admission lock as Hello. */
public fun interface OnEnvironmentRevoked {
    public fun revoke(caller: UserContext, expectedOwner: ResourceOwner, environmentId: EnvironmentId): Pair<Boolean, List<String>>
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
