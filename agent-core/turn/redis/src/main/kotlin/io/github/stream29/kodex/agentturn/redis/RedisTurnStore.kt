package io.github.stream29.kodex.agentturn.redis

import io.github.stream29.kodex.eventbus.contract.TimelineHeadBus
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.utils.redis.RedisConnectionConfig
import io.github.stream29.kodex.utils.redis.RedisTlsConfig
import io.github.stream29.kodex.utils.redis.RedisTurnWakeups
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.redactRedisUri

private const val DEFAULT_DEDUP_TTL_MS: Long = 86_400_000L

/** Summary of retired v8 completion-cleanup `ClearPending` entries drained during v8 -> v9 cutover. */
public data class LegacyCompletionClearPendingDrainResult(
    public val scannedControlsKeys: Int,
    public val modifiedControlsKeys: Int,
    public val removedCommands: Int,
)

/** Explicit result algebra for an atomic, lease-fenced batch append to a Redis display stream. */
public sealed interface RedisTurnStreamAppendResult {
    /** New frames were appended atomically; [nextOffset] is the next unacknowledged offset. */
    public data class Appended(public val nextOffset: ULong) : RedisTurnStreamAppendResult

    /** All frames in `[startOffset, nextOffset)` were already identically retained (idempotent retry). */
    public data class DuplicateIdempotent(public val nextOffset: ULong) : RedisTurnStreamAppendResult

    /** Lease expired/lost, turn is cancelling, or active `RequestLlm` flow switched away. */
    public data object FencedRejected : RedisTurnStreamAppendResult

    /** Stream log is missing/evicted, offset overflows/has a gap, or overlaps with conflicting data. */
    public data class GapOrConflict(public val reason: String) : RedisTurnStreamAppendResult

    /** Transport or Redis execution error with unknown server-side outcome; retain frozen batch for retry. */
    public data class UnknownTransportFailure(public val cause: Throwable) : RedisTurnStreamAppendResult
}

/**
 * Redis-backed [TurnStore]. The lease and FIFO format requires a drained old namespace at cutover.
 */
public interface RedisTurnStoreHandle : TurnStore, TimelineHeadBus {
    /** Best-effort cleanup only after durable deletion. Watchdog remains the crash fallback. */
    public suspend fun clearDeletedAgentWork(agentId: AgentId)

    /**
     * Drains retired v8 completion-cleanup `ClearPending` entries (`type == "clear_pending"` and JSON
     * boolean `from_completion == true`) from `<prefix>:{*}:controls` lists during v8 -> v9 cutover.
     * Increments `<prefix>:{<agentId>}:controls_ver` and publishes a controls invalidation only for
     * keys where at least one entry was removed. Preserves user `ClearPending` entries, remaining queue
     * order, legacy unscoped `admission:*` keys, and Watchdog keys.
     */
    public suspend fun drainLegacyCompletionClearPending(
        batchSize: Long = 200L,
    ): LegacyCompletionClearPendingDrainResult

    /**
     * Atomically verifies lease ownership (`ownedTurn`, non-cancelling, `request_llm` phase, matching
     * string `flowId` — never comparing 64-bit clocks in Lua), pre-validates the entire batch before
     * any `XADD`, and appends all opaque [payloads] starting at [startOffset] with TTL refresh and
     * wakeup publication in a single Redis RTT.
     */
    public suspend fun appendTurnStreamBatch(
        agentId: AgentId,
        leaseId: TurnLeaseId,
        flowId: String,
        streamKey: String,
        wakeupChannel: String,
        startOffset: ULong,
        payloads: List<String>,
        retentionMs: Long,
    ): RedisTurnStreamAppendResult

    /**
     * Atomically verifies lease ownership and active `RequestLlm(flowId)` and refreshes [streamKey]'s
     * TTL to [retentionMs] in a single Redis RTT.
     */
    public suspend fun renewTurnStream(
        agentId: AgentId,
        leaseId: TurnLeaseId,
        flowId: String,
        streamKey: String,
        retentionMs: Long,
    ): Boolean

    /**
     * Lease-fenced stream close signal: wakes readers on [wakeupChannel] if [streamKey] exists and
     * no replacement lease currently owns [agentId].
     */
    public suspend fun closeTurnStream(
        agentId: AgentId,
        leaseId: TurnLeaseId,
        flowId: String,
        streamKey: String,
        wakeupChannel: String,
    ): Boolean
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
 * Closing the returned store ends its subscriptions without shutting down [client] or its bus.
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

/**
 * Standalone v8 -> v9 maintenance primitive that drains retired completion-cleanup `ClearPending`
 * entries (`type == "clear_pending"` and JSON boolean `from_completion == true`) from all
 * `<keyPrefix>:{<agentId>}:controls` lists without requiring a live [RedisTurnStoreHandle].
 */
public suspend fun drainLegacyCompletionClearPending(
    client: SharedRedisClient,
    keyPrefix: String = "kodex:turn",
    batchSize: Long = 200L,
): LegacyCompletionClearPendingDrainResult {
    require(keyPrefix.trimEnd(':').isNotBlank()) { "Redis keyPrefix must not be blank." }
    require(batchSize > 0L) { "batchSize must be positive, got $batchSize." }
    val keys = RedisTurnKeys(keyPrefix)
    return drainLegacyCompletionClearPendingOnConnection(client.connectStrings(), keys, batchSize)
}
