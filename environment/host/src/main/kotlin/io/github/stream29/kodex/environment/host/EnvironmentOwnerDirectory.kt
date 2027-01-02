package io.github.stream29.kodex.environment.host

import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.isVisibleTo
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.serialization.Serializable

/** Keep generation first in the JSON object: lease takeover compares its exact decimal digits. */
@Serializable
public data class EnvironmentOwner(
    public val generation: ConnectionGeneration,
    public val replicaId: String,
    public val kodexHome: String,
    public val envOwner: ResourceOwner,
) {
    init { require(envOwner != ResourceOwner.Platform) }

    public fun permits(caller: UserContext): Boolean = envOwner.isVisibleTo(caller)
}

/** Prefix for an active per-environment handshake lock value (`active:<token>`) permitting Redis claim. */
public const val HandshakeLockActivePrefix: String = "active:"

/**
 * Prefix for an aborted per-environment handshake lock value (`aborted:<token>`): continues to
 * exclude other replicas and preserves exclusive PG rollback authority while atomically blocking
 * Redis `claimWithHandshakeLock` (`P1-5 D2`).
 */
public const val HandshakeLockAbortedPrefix: String = "aborted:"

/**
 * A lease is immediately routable. Claim only an empty lease, an exact replay or a higher
 * generation; renewal and release must match the entire owner.
 */
public interface EnvironmentOwnerDirectory {
    public val changes: String
    public fun takeover(id: EnvironmentId): String
    public suspend fun current(id: EnvironmentId): EnvironmentOwner?
    public suspend fun snapshot(ids: List<EnvironmentId>): Map<EnvironmentId, EnvironmentOwner>
    public suspend fun signal(channel: String)
    public suspend fun claim(id: EnvironmentId, owner: EnvironmentOwner): Boolean
    /**
     * Atomically verifies the distributed handshake lock for [id] is still in the active state
     * (`active:<lockToken>`) and claims [owner] in a single Redis Lua script (`P1-5 C/D2`). If the
     * lock was aborted (`aborted:<lockToken>`), expired, deleted, or taken over by another replica,
     * returns `false` without mutating the owner key or publishing takeover.
     */
    public suspend fun claimWithHandshakeLock(id: EnvironmentId, owner: EnvironmentOwner, lockToken: String): Boolean
    public suspend fun renew(id: EnvironmentId, owner: EnvironmentOwner): Boolean
    public suspend fun release(id: EnvironmentId, owner: EnvironmentOwner): Boolean
    /**
     * Atomically acquires a short-TTL distributed per-environment handshake lock in the active state
     * (`SET NX PX` with value `active:<token>`) before mutating PG `next_connection_generation` so
     * concurrent cross-replica handshakes cannot stack unpublished generations (`P1-5 C/D2`).
     */
    public suspend fun tryAcquireHandshakeLock(id: EnvironmentId, token: String, ttlMillis: Long): Boolean
    /**
     * Verifies this exact handshake [token] still exclusively holds the distributed lock for [id]
     * in either `active:<token>` or `aborted:<token>` state (`P1-5 C/D2`).
     */
    public suspend fun isHandshakeLockHeld(id: EnvironmentId, token: String): Boolean
    /**
     * Atomically verifies the distributed handshake lock for [id] is still active (`active:<token>`)
     * and refreshes its TTL to [ttlMillis] (`P1-5 C/D2`). Returns `false` if aborted, expired,
     * deleted, or owned by another token.
     */
    public suspend fun renewHandshakeLock(id: EnvironmentId, token: String, ttlMillis: Long): Boolean
    /**
     * Atomically transitions a held handshake lock (`active:<token>` or `aborted:<token>`) to
     * `aborted:<token>` with TTL [ttlMillis] (`P1-5 D2`). Blocks any subsequent Redis
     * `claimWithHandshakeLock` for [token] while retaining exclusive authority for safe PG rollback.
     */
    public suspend fun abortHandshakeLock(id: EnvironmentId, token: String, ttlMillis: Long): Boolean
    /**
     * Atomically verifies the distributed handshake lock for [id] still belongs exclusively to
     * [token] (in either `active:<token>` or `aborted:<token>` state) and refreshes its TTL to
     * [ttlMillis] before executing PG rollback compensation (`P1-5 C/D2`).
     */
    public suspend fun renewHandshakeLockForRollback(id: EnvironmentId, token: String, ttlMillis: Long): Boolean
    /**
     * Returns `true` if ANY distributed per-environment handshake lock (`active:*` or `aborted:*`)
     * currently exists for [id] in Redis (`P1-5 B`). Allows another replica holding live session
     * `A` to detect an active cross-replica handshake/reconciliation without sharing in-memory state.
     */
    public suspend fun hasAnyHandshakeLock(id: EnvironmentId): Boolean
    /**
     * Releases the distributed handshake lock for [id] ONLY if its current value is
     * `active:<token>` or `aborted:<token>` (`P1-5 C/D2`).
     */
    public suspend fun releaseHandshakeLock(id: EnvironmentId, token: String): Boolean
    public suspend fun <T> withSubscription(channel: String, capacity: Int, block: suspend (ReceiveChannel<*>) -> T): T
}
