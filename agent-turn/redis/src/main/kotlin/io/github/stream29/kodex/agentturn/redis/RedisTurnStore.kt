@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.agentturn.redis

import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.utils.stream.redis.RedisConnectionConfig
import io.github.stream29.kodex.utils.stream.redis.RedisTlsConfig
import io.github.stream29.kodex.utils.stream.redis.SharedRedisClient
import io.github.stream29.kodex.utils.stream.redis.redactRedisUri
import kotlin.time.Clock

/**
 * Configuration for [RedisTurnStore].
 *
 * Credentials supplied via [username]/[password], [tls], or embedded in [uri] are redacted from [toString].
 */
public data class RedisTurnStoreConfig(
    public val uri: String,
    public val keyPrefix: String = "kodex:turn",
    public val username: String? = null,
    public val password: String? = null,
    public val leaseTtlMs: Long = 5_000L,
    public val claimTtlMs: Long = 10_000L,
    public val streamTtlMs: Long = 1_800_000L,
    public val replyTtlMs: Long = 120_000L,
    public val streamReadBlockMs: Long = 250L,
    public val tls: RedisTlsConfig = RedisTlsConfig(),
) {
    init {
        require(uri.isNotBlank()) { "Redis URI must not be blank." }
        require(keyPrefix.trimEnd(':').isNotBlank()) { "Redis keyPrefix must not be blank." }
        require(leaseTtlMs > 0L) { "leaseTtlMs must be positive, got $leaseTtlMs." }
        require(claimTtlMs > 0L) { "claimTtlMs must be positive, got $claimTtlMs." }
        require(streamTtlMs > 0L) { "streamTtlMs must be positive, got $streamTtlMs." }
        require(replyTtlMs > 0L) { "replyTtlMs must be positive, got $replyTtlMs." }
        require(streamReadBlockMs > 0L) { "streamReadBlockMs must be positive, got $streamReadBlockMs." }
    }

    public fun toConnectionConfig(): RedisConnectionConfig = RedisConnectionConfig(
        uri = uri,
        username = username,
        password = password,
        tls = tls,
    )

    override fun toString(): String =
        "RedisTurnStoreConfig(uri=${redactRedisUri(uri)}, keyPrefix=$keyPrefix, " +
            "username=${if (username != null) "***" else "null"}, " +
            "password=${if (password != null) "***" else "null"}, " +
            "leaseTtlMs=$leaseTtlMs, claimTtlMs=$claimTtlMs, streamTtlMs=$streamTtlMs, " +
            "replyTtlMs=$replyTtlMs, streamReadBlockMs=$streamReadBlockMs, tls=$tls)"
}

/**
 * Creates a Lettuce-backed pure-Redis [TurnStore] owning its own [SharedRedisClient] and executing
 * all atomic guarantees via Lua scripts.
 */
public fun RedisTurnStore(
    config: RedisTurnStoreConfig,
    nowMs: () -> Long = { Clock.System.now().toEpochMilliseconds() },
): TurnStore = RedisTurnStoreImpl(
    sharedClient = SharedRedisClient.open(config.toConnectionConfig()),
    ownsClient = true,
    keys = RedisTurnKeys(config.keyPrefix),
    leaseTtlMs = config.leaseTtlMs,
    claimTtlMs = config.claimTtlMs,
    streamTtlMs = config.streamTtlMs,
    replyTtlMs = config.replyTtlMs,
    streamReadBlockMs = config.streamReadBlockMs,
    nowMs = nowMs,
)

/**
 * Creates a Lettuce-backed pure-Redis [TurnStore] borrowing an existing [SharedRedisClient].
 *
 * Closing the returned store releases only its own connections and does not shut down [client].
 */
public fun RedisTurnStore(
    client: SharedRedisClient,
    keyPrefix: String = "kodex:turn",
    leaseTtlMs: Long = 5_000L,
    claimTtlMs: Long = 10_000L,
    streamTtlMs: Long = 1_800_000L,
    replyTtlMs: Long = 120_000L,
    streamReadBlockMs: Long = 250L,
    nowMs: () -> Long = { Clock.System.now().toEpochMilliseconds() },
): TurnStore {
    require(keyPrefix.trimEnd(':').isNotBlank()) { "Redis keyPrefix must not be blank." }
    require(leaseTtlMs > 0L) { "leaseTtlMs must be positive, got $leaseTtlMs." }
    require(claimTtlMs > 0L) { "claimTtlMs must be positive, got $claimTtlMs." }
    require(streamTtlMs > 0L) { "streamTtlMs must be positive, got $streamTtlMs." }
    require(replyTtlMs > 0L) { "replyTtlMs must be positive, got $replyTtlMs." }
    require(streamReadBlockMs > 0L) { "streamReadBlockMs must be positive, got $streamReadBlockMs." }
    return RedisTurnStoreImpl(
        sharedClient = client,
        ownsClient = false,
        keys = RedisTurnKeys(keyPrefix),
        leaseTtlMs = leaseTtlMs,
        claimTtlMs = claimTtlMs,
        streamTtlMs = streamTtlMs,
        replyTtlMs = replyTtlMs,
        streamReadBlockMs = streamReadBlockMs,
        nowMs = nowMs,
    )
}
