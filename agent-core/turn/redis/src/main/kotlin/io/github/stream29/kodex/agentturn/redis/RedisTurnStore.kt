package io.github.stream29.kodex.agentturn.redis

import io.github.stream29.kodex.eventbus.contract.TimelineHeadBus
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentturn.contract.QueuedControlEntry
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

/** Maximum number of control entries returned by one managed-retention queue slice. */
public const val ManagedRetentionControlsSliceMaxLimit: Int = 64

/** Default `SCAN COUNT` hint used by managed-retention candidate iteration. */
public const val ManagedRetentionScanDefaultCountHint: Int = 128

/** One Redis `SCAN` page of deduplicated candidate Agent IDs for managed retention. */
public data class ManagedRetentionCandidatePage(
    public val nextCursor: String,
    public val finished: Boolean,
    public val agentIds: List<AgentId>,
    public val skippedKeys: Int = 0,
)

/**
 * Atomic Redis state snapshot for one managed-retention candidate.
 *
 * Uses real `EXISTS turn` (not `liveTurn`) so expired-but-unclaimed turn keys are never mistaken
 * for absent keys. String watermarks are preserved as raw decimal text without rounding.
 */
public data class ManagedRetentionRedisSnapshot(
    public val agentId: AgentId,
    public val hasTurnKey: Boolean,
    public val hasRetainedState: Boolean,
    public val hasActiveClaim: Boolean,
    public val hasWatchdogMember: Boolean,
    public val controlsLength: Long,
    public val controlsVersion: String?,
    public val headValue: String?,
    public val typeMismatch: Boolean = false,
    public val versionCorrupt: Boolean = false,
) {
    /** True when no turn/state/claim/watchdog member exists and the queue is non-empty. */
    public val isOrphanedNonEmptyCandidate: Boolean
        get() = !typeMismatch &&
            !hasTurnKey &&
            !hasRetainedState &&
            !hasActiveClaim &&
            !hasWatchdogMember &&
            controlsLength > 0L

    /** True when no turn/state/claim/watchdog member exists and the queue is empty. */
    public val isIdleWatermarkCandidate: Boolean
        get() = !typeMismatch &&
            !hasTurnKey &&
            !hasRetainedState &&
            !hasActiveClaim &&
            !hasWatchdogMember &&
            controlsLength == 0L
}

/** One bounded, version-checked slice of a candidate's `:controls` list. */
public data class ManagedRetentionControlsSlice(
    public val version: String?,
    public val totalLength: Long,
    public val nextOffset: Long,
    public val entries: List<QueuedControlEntry>,
    public val typeMismatch: Boolean = false,
    public val versionCorrupt: Boolean = false,
    public val versionChanged: Boolean = false,
)

/** Result of atomically scheduling an orphaned non-empty queue into Watchdog (`ZADD NX`). */
public enum class ManagedRetentionWakeResult {
    Woken,
    Skipped,
    VersionChanged,
    TypeOrVersionError,
}

/** Result of atomically revoking cold tickets and retiring watermarks for a deleted idle Agent. */
public enum class ManagedRetentionRetireResult {
    Retired,
    Skipped,
    ValueChanged,
    TypeOrVersionError,
}

/**
 * Redis-backed [TurnStore]. The lease and FIFO format requires a drained old namespace at cutover.
 */
public interface RedisTurnStoreHandle : TurnStore, TimelineHeadBus {
    /** Whether managed retention is enabled on this handle (same fact as `RedisTurnWakeups.managedRetention`). */
    public val managedRetention: Boolean
        get() = false

    public override fun headInvalidations(agentId: AgentId): Flow<Unit>

    /** Best-effort cleanup only after durable deletion. Watchdog remains the crash fallback. */
    public suspend fun clearDeletedAgentWork(agentId: AgentId)

    /**
     * Invalidates temporary lease-start tokens for the complete set of already deletion-fenced
     * [agentIds] before draining begins.
     *
     * Runs serial `DEL` batches of at most 256 keys containing only each agent's lease-start token
     * key; zero deleted keys in a batch still succeeds, and an empty [agentIds] set performs no
     * Redis request. Never deletes live leases, control queues, control versions, or watchdog
     * claims. If a batch fails, times out, or is cancelled, earlier batches may already have been
     * invalidated; callers must not proceed to final deletion and must retry from the full
     * remaining fenced set.
     *
     * @throws IllegalStateException if this store is closed at entry or before any batch, or if a
     *   single batch (including borrowing the Redis connection) exceeds its 5-second timeout.
     * @throws kotlinx.coroutines.CancellationException if the caller coroutine is cancelled.
     */
    public suspend fun invalidateLeaseStarts(agentIds: Set<AgentId>)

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

    /**
     * Scans one page of managed-retention candidates matching the escaped turn prefix and strictly
     * byte-round-tripped `{canonicalNonNegativeInt}:head|controls_ver|controls` keys built through
     * `RedisTurnKeys`. An empty [ManagedRetentionCandidatePage.agentIds] with `finished == false`
     * means callers must continue advancing [ManagedRetentionCandidatePage.nextCursor] until `0`.
     */
    public suspend fun scanManagedRetentionCandidates(
        cursor: String = "0",
        countHint: Int = ManagedRetentionScanDefaultCountHint,
    ): ManagedRetentionCandidatePage

    /**
     * Atomically inspects real turn key absence, `states`/`claims`/`watchdog` membership, queue
     * length, key types, and raw `controls_ver`/`head` values for one candidate.
     */
    public suspend fun inspectManagedRetentionCandidate(
        agentId: AgentId,
    ): ManagedRetentionRedisSnapshot

    /**
     * Reads up to [limit] (clamped to `1..64`) entries starting at [offset] from `:controls` while
     * verifying key types, canonical version format, and optional exact [expectedVersion].
     */
    public suspend fun sliceManagedRetentionControls(
        agentId: AgentId,
        offset: Long = 0L,
        limit: Int = ManagedRetentionControlsSliceMaxLimit,
        expectedVersion: String? = null,
    ): ManagedRetentionControlsSlice

    /**
     * Re-verifies real `EXISTS turn == 0`, absent `states`/`claims`/`watchdog` member, valid key
     * types, non-empty `:controls`, and exact canonical [expectedVersion] in one Lua call, then
     * executes `ZADD watchdog NX now member` without mutating controls or synthesizing work.
     */
    public suspend fun wakeOrphanedControlsIfUnchanged(
        agentId: AgentId,
        expectedVersion: String,
    ): ManagedRetentionWakeResult

    /**
     * Re-verifies real `EXISTS turn == 0`, absent `states`/`claims`/`watchdog` member, empty
     * `:controls`, valid key types, canonical `controls_ver` (when present), and exact unchanged
     * raw values for [expectedControlsVersion] and [expectedHead] in one Lua call. When all
     * checks pass, atomically deletes `cold_tickets`, `controls_ver`, and `head`, and publishes
     * existing invalidation notifications for each retired watermark without touching `:admission`.
     *
     * @param expectedControlsVersion Raw canonical `controls_ver` captured in the same candidate
     *   inspection snapshot, or `null` when the key was absent.
     * @param expectedHead Raw `head` string captured in the same candidate inspection snapshot, or
     *   `null` when the key was absent.
     */
    public suspend fun retireDeletedWatermarksIfUnchanged(
        agentId: AgentId,
        expectedControlsVersion: String?,
        expectedHead: String?,
    ): ManagedRetentionRetireResult
}

/**
 * Creates a Lettuce-backed [RedisTurnStoreHandle] borrowing an existing [SharedRedisClient].
 *
 * Omitting [agentExists] preserves the pure-Redis standalone mode (`managedRetention == false`).
 * Supplying a physical primary-DB existence reader enables the shared managed-retention fact
 * without passing JDBC connections into Redis; callers must not substitute tenant-scoped or
 * `activeAgentOwner` lookups.
 *
 * @param agentExists Optional physical primary-DB existence reader for `agents.agent_id`;
 *   `null` keeps pure-Redis mode with managed retention disabled.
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
    agentExists: (suspend (AgentId) -> Boolean)? = null,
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
        agentExists = agentExists,
    )
}

/**
 * Returns the complete, deduplicated intersection of [targets] and agents holding live leases.
 * [targets] must be a stable, fast-lookup complete set for this drain round.
 *
 * On this module's Redis adapter, large target sets first probe a bounded global active-index read
 * and fall back once to [TurnStore.listActiveAgents] on explicit overflow (discarding the probe);
 * smaller sets (including empty sets), in-memory stores, and wrappers delegate directly to
 * [TurnStore.listActiveAgents]. Result, closing, and read-failure semantics match
 * [TurnStore.listActiveAgents].
 *
 * @throws IllegalStateException if the store is already closed at entry, even for empty input.
 */
public suspend fun TurnStore.listActiveAgentsForDrain(targets: Set<AgentId>): Set<AgentId> =
    if (this is RedisTurnStoreImpl) readActiveAgentsForDrain(targets) else listActiveAgents(targets)
