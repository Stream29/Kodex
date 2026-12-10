package io.github.stream29.kodex.agentturn.redis

import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.utils.redis.RedisConnectionConfig
import io.github.stream29.kodex.utils.redis.RedisTlsConfig
import io.github.stream29.kodex.utils.redis.RedisTurnWakeups
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.redactRedisUri

private const val DEFAULT_DEDUP_TTL_MS: Long = 86_400_000L

/**
 * Redis-backed [TurnStore]. The lease and FIFO format requires a drained old namespace at cutover.
 */
public interface RedisTurnStoreHandle : TurnStore {
    /** Removes retired `kodex:stream:*` keys; does not rearm parked queues or migrate old leases. */
    public suspend fun reconcileLegacyStateOnStartup()
}

/**
 * Configuration for [RedisTurnStore].
 *
 * Credentials supplied via [username]/[password], [tls], or embedded in [uri] are redacted from [toString].
 */
public data class RedisTurnStoreConfig(
    public val uri: String,
    public val keyPrefix: String = "kodex:turn",
    public val wakeupStreamKey: String = RedisTurnWakeups.DEFAULT_STREAM_KEY,
    public val username: String? = null,
    public val password: String? = null,
    public val leaseTtlMs: Long = 5_000L,
    public val claimTtlMs: Long = 10_000L,
    public val tls: RedisTlsConfig = RedisTlsConfig(),
    public val dedupTtlMs: Long = DEFAULT_DEDUP_TTL_MS,
) {
    init {
        require(uri.isNotBlank()) { "Redis URI must not be blank." }
        require(keyPrefix.trimEnd(':').isNotBlank()) { "Redis keyPrefix must not be blank." }
        require(leaseTtlMs > 0L) { "leaseTtlMs must be positive, got $leaseTtlMs." }
        require(claimTtlMs > 0L) { "claimTtlMs must be positive, got $claimTtlMs." }
        require(dedupTtlMs > 0L) { "dedupTtlMs must be positive, got $dedupTtlMs." }
    }

    public fun toConnectionConfig(): RedisConnectionConfig = RedisConnectionConfig(
        uri = uri,
        username = username,
        password = password,
        tls = tls,
    )

    override fun toString(): String =
        "RedisTurnStoreConfig(uri=${redactRedisUri(uri)}, keyPrefix=$keyPrefix, " +
            "wakeupStreamKey=$wakeupStreamKey, " +
            "username=${if (username != null) "***" else "null"}, " +
            "password=${if (password != null) "***" else "null"}, " +
            "leaseTtlMs=$leaseTtlMs, claimTtlMs=$claimTtlMs, dedupTtlMs=$dedupTtlMs, tls=$tls)"
}

/**
 * Creates a Lettuce-backed pure-Redis [RedisTurnStoreHandle] owning its own [SharedRedisClient]
 * and executing all atomic guarantees via Lua scripts.
 */
public fun RedisTurnStore(
    config: RedisTurnStoreConfig,
    nowMs: (() -> Long)? = null,
): RedisTurnStoreHandle = RedisTurnStoreImpl(
    sharedClient = SharedRedisClient.open(config.toConnectionConfig()),
    ownsClient = true,
    keys = RedisTurnKeys(config.keyPrefix, config.wakeupStreamKey),
    leaseTtlMs = config.leaseTtlMs,
    claimTtlMs = config.claimTtlMs,
    dedupTtlMs = config.dedupTtlMs,
    nowMs = nowMs,
)

/**
 * Creates a Lettuce-backed pure-Redis [RedisTurnStoreHandle] borrowing an existing [SharedRedisClient].
 *
 * Closing the returned store releases only its own connections and does not shut down [client].
 */
public fun RedisTurnStore(
    client: SharedRedisClient,
    keyPrefix: String = "kodex:turn",
    wakeupStreamKey: String = RedisTurnWakeups.DEFAULT_STREAM_KEY,
    leaseTtlMs: Long = 5_000L,
    claimTtlMs: Long = 10_000L,
    nowMs: (() -> Long)? = null,
    dedupTtlMs: Long = DEFAULT_DEDUP_TTL_MS,
): RedisTurnStoreHandle {
    require(keyPrefix.trimEnd(':').isNotBlank()) { "Redis keyPrefix must not be blank." }
    require(leaseTtlMs > 0L) { "leaseTtlMs must be positive, got $leaseTtlMs." }
    require(claimTtlMs > 0L) { "claimTtlMs must be positive, got $claimTtlMs." }
    require(dedupTtlMs > 0L) { "dedupTtlMs must be positive, got $dedupTtlMs." }
    return RedisTurnStoreImpl(
        sharedClient = client,
        ownsClient = false,
        keys = RedisTurnKeys(keyPrefix, wakeupStreamKey),
        leaseTtlMs = leaseTtlMs,
        claimTtlMs = claimTtlMs,
        dedupTtlMs = dedupTtlMs,
        nowMs = nowMs,
    )
}
