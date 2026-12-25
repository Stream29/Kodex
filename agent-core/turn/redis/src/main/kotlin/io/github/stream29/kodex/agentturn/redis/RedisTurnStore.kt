package io.github.stream29.kodex.agentturn.redis

import io.github.stream29.kodex.eventbus.contract.TimelineHeadBus
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.contract.TurnStream
import io.github.stream29.kodex.agentturn.contract.TurnStreamRenewalResult
import io.github.stream29.kodex.agentturn.contract.TurnStreamSealResult
import io.github.stream29.kodex.utils.redis.RedisTurnWakeups
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import kotlinx.coroutines.flow.Flow

private const val DEFAULT_DEDUP_TTL_MS: Long = 86_400_000L

/** Explicit result algebra for an atomic, lease-fenced batch append to a Redis display stream. */
public sealed interface RedisTurnStreamAppendResult {
    /** New frames were appended atomically; [nextOffset] is the next unacknowledged offset. */
    public data class Appended(public val nextOffset: ULong) : RedisTurnStreamAppendResult

    /** All frames in `[startOffset, nextOffset)` were already identically retained (idempotent retry). */
    public data class DuplicateIdempotent(public val nextOffset: ULong) : RedisTurnStreamAppendResult

    /** Lease expired/lost, turn is cancelling, or active `RequestLlm` flow switched away. */
    public data object FencedRejected : RedisTurnStreamAppendResult

    /** Authoritative check confirmed the stream key is missing (no longer retained). */
    public data object StreamNotRetained : RedisTurnStreamAppendResult

    /**
     * Offset gap, non-empty tail missing retained frame, or conflicting data. Before writing, an
     * append may also reject the entire batch with `offset_overflow`, `frame_unrepresentable` or
     * `batch_expansion_limit`.
     */
    public data class GapOrConflict(public val reason: String) : RedisTurnStreamAppendResult

    /** Transport or Redis execution error with unknown server-side outcome; retain frozen batch for retry. */
    public data class UnknownTransportFailure(public val cause: Throwable) : RedisTurnStreamAppendResult
}

/** Check [stream] against the reader's full identity before inspecting the log. */
public class RedisTurnStreamBatch internal constructor(
    public val stream: TurnStream,
    /** Authoritative log tail offset observed in the same Lua read, or null when missing. */
    public val tailOffset: ULong? = null,
    /** Present when reading a valid sealed read-only segment rather than the active writable stream. */
    public val sealed: Sealed? = null,
    decodeRows: () -> List<Row>?,
) {
    /** Null means the log is missing; an empty list means it is retained but has no new rows. */
    public val rows: List<Row>? by lazy(decodeRows)

    public data class Sealed(
        public val finalOffset: ULong,
        public val commitIndex: Long,
        public val sealedThrough: Long,
    )

    public data class Row(public val id: String, public val delta: String)
}

/**
 * Redis-backed [TurnStore]. The lease and FIFO format requires a drained old namespace at cutover.
 */
public interface RedisTurnStoreHandle : TurnStore, TimelineHeadBus {
    public override fun headInvalidations(agentId: AgentId): Flow<Unit>

    /** Best-effort cleanup only after durable deletion. Watchdog remains the crash fallback. */
    public suspend fun clearDeletedAgentWork(agentId: AgentId)

    /** Reads up to 64 rows after [next] consumed deltas, or null without a live matching flow. */
    public suspend fun readTurnStreamBatch(
        agentId: AgentId,
        streamKey: String,
        flowId: String,
        next: ULong,
    ): RedisTurnStreamBatch?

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
     * Atomically verifies live lease ownership, non-cancelling state, and active
     * `RequestLlm(flowId)`, then refreshes [streamKey]'s TTL to [retentionMs] in a single Redis RTT.
     */
    public suspend fun renewTurnStream(
        agentId: AgentId,
        leaseId: TurnLeaseId,
        flowId: String,
        streamKey: String,
        retentionMs: Long,
    ): TurnStreamRenewalResult

    /**
     * Atomically verifies live lease ownership, non-cancelling state, active `RequestLlm(stream)`,
     * complete old [expectedState], retained log, and exact tail `1-[confirmedOffset]`, then clears
     * A51's current stream, registers the sealed segment carrying [commitIndex]/[sealedThrough]
     * with the log's remaining TTL, and wakes readers.
     */
    public suspend fun sealTurnStream(
        agentId: AgentId,
        leaseId: TurnLeaseId,
        stream: TurnStream,
        streamKey: String,
        wakeupChannel: String,
        expectedState: TurnState.Active,
        nextState: TurnState.Active,
        commitIndex: Long,
        sealedThrough: Long,
        confirmedOffset: ULong,
    ): TurnStreamSealResult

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
        keys = RedisTurnKeys(keyPrefix, wakeupStreamKey),
        leaseTtlMs = leaseTtlMs,
        claimTtlMs = claimTtlMs,
        dedupTtlMs = dedupTtlMs,
        nowMs = nowMs,
    )
}
