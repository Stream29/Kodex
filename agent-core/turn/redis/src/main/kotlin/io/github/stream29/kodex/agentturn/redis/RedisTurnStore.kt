package io.github.stream29.kodex.agentturn.redis

import io.github.stream29.kodex.eventbus.contract.TimelineHeadBus
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentturn.contract.LiveTurnCompanionCorruption
import io.github.stream29.kodex.agentturn.contract.LiveTurnObservationSnapshot
import io.github.stream29.kodex.agentturn.contract.QueuedControlEntry
import io.github.stream29.kodex.agentturn.contract.TurnLease
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.contract.TurnStream
import io.github.stream29.kodex.agentturn.contract.TurnStreamRenewalResult
import io.github.stream29.kodex.agentturn.contract.TurnStreamSealResult
import io.github.stream29.kodex.agentturn.contract.WatchdogEntry
import io.github.stream29.kodex.utils.redis.RedisTurnWakeups
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import kotlinx.coroutines.flow.Flow
import kotlin.jvm.JvmInline

private const val DEFAULT_DEDUP_TTL_MS: Long = 86_400_000L

/** Canonical v0.24.0 Redis Turn execution root (leases, controls, Watchdog, `turn_phase_seq`, wakeups, streaming, and events). */
public const val DefaultTurnExecutionKeyPrefix: String = RedisTurnWakeups.DEFAULT_TURN_KEY_PREFIX

/** Preserved stable Redis root for per-Agent `:admission:{scope}:{commandId}` deduplication continuity across upgrades. */
public const val DefaultTurnAdmissionKeyPrefix: String = "kodex:turn"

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

/** Hard upper bound for atomic `HLEN` + `HKEYS watchdog:turn_states` full-set discovery (§3.3). */
public const val LiveDiscoveryMaxRetainedCandidates: Int = 1024

/** Hard upper bound for one atomic batch observation of live/retained turn candidates (§3.3). */
public const val LiveDiscoveryMaxBatchSize: Int = 128

/**
 * Verified Redis server `run_id` sampled from `INFO server` (observation and recovery boundary
 * identity only; never persisted or exposed as an Agent business epoch, §3.5).
 */
@JvmInline
public value class RedisServerRunId(public val value: String) {
    init {
        require(isValidRedisServerRunId(value)) {
            "RedisServerRunId must be a canonical 40-character lowercase hexadecimal string."
        }
    }
}

/**
 * Outcome of atomically discovering the complete `watchdog:turn_states` candidate set via
 * `HLEN` + `HKEYS` in one Redis Lua operation (§3.3).
 *
 * Never returns a truncated subset when `HLEN` exceeds the configured ceiling and never restricts
 * business Turn admission.
 */
public sealed interface LiveRetainedCandidatesResult {
    /** Complete deduplicated candidate set observed atomically at [observedAtMs]. */
    public data class Complete(
        public val agentIds: Set<AgentId>,
        public val observedAtMs: Long,
    ) : LiveRetainedCandidatesResult

    /**
     * `HLEN watchdog:turn_states` ([candidateCount]) exceeded [limit] before `HKEYS` ran; caller
     * must enter observation circuit-breaker and alert without fabricating a partial active set.
     */
    public data class CircuitBreakerTripped(
        public val candidateCount: Long,
        public val limit: Int,
        public val observedAtMs: Long,
    ) : LiveRetainedCandidatesResult {
        init {
            require(limit in 1..LiveDiscoveryMaxRetainedCandidates) {
                "CircuitBreakerTripped.limit must be in 1..$LiveDiscoveryMaxRetainedCandidates, got $limit."
            }
            require(candidateCount > limit.toLong()) {
                "CircuitBreakerTripped.candidateCount ($candidateCount) must exceed limit ($limit)."
            }
        }
    }

    /**
     * Underlying `watchdog:turn_states` key type or member encoding violated store invariants;
     * fail closed to §3.5 recovery without fabricating a complete set.
     */
    public data class Corrupted(
        public val reason: LiveTurnCompanionCorruption,
        public val observedAtMs: Long,
    ) : LiveRetainedCandidatesResult
}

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
 * Outcome of atomically clearing one stale Redis live/retained/claim/companion execution entry
 * matched strictly by `(expectedLeaseId, expectedTurnClock)` while preserving `:controls`,
 * `:controls_ver`, `:admission`, and `:cold_tickets` (§3.4–3.5).
 */
public sealed interface StaleExecutionCleanupResult {
    /**
     * Exact `(expectedLeaseId, expectedTurnClock)` matched and stale execution state was cleared
     * atomically without touching `:controls`/`:controls_ver`/`:admission` (re-arming Watchdog and
     * queueing a wakeup iff `:controls` is non-empty).
     */
    public data object Cleared : StaleExecutionCleanupResult

    /**
     * No live/retained state existed or the stored state did not strictly match
     * `(expectedLeaseId, expectedTurnClock)`; nothing was mutated.
     */
    public data object NotMatched : StaleExecutionCleanupResult

    /**
     * Matched entry is in `Cancelling` phase and caller did not authorize clearing a proven older
     * positive clock (`allowOlderCancellingClock == true`); nothing was mutated.
     */
    public data object ProtectedCancelling : StaleExecutionCleanupResult

    /**
     * Companion integrity or key-type violation was detected before any mutation; fail closed to
     * §3.5 recovery without modifying storage.
     */
    public data class Corrupted(
        public val reason: LiveTurnCompanionCorruption,
    ) : StaleExecutionCleanupResult
}

/**
 * Redis-backed [TurnStore]. The lease and FIFO format requires a drained old namespace at cutover.
 */
public interface RedisTurnStoreHandle : TurnStore, TimelineHeadBus {
    /** Whether managed retention is enabled on this handle (same fact as `RedisTurnWakeups.managedRetention`). */
    public val managedRetention: Boolean
        get() = false

    public override fun headInvalidations(agentId: AgentId): Flow<Unit>

    /**
     * Samples the authoritative Redis server `run_id` from `INFO server` over the shared client
     * command channel without exposing the full `INFO` payload or creating a new client (§3.5).
     *
     * Strictly validates a unique canonical `run_id` inside the `# Server` section; missing,
     * malformed, duplicate, or unreadable responses fail closed without fabricating a run
     * generation, and coroutine cancellation propagates.
     *
     * @throws IllegalStateException if the store is already closed at entry.
     * @throws io.github.stream29.kodex.agentturn.contract.TurnStoreException if `INFO server` is
     *   missing, malformed, duplicated, or omits a valid `run_id`.
     * @throws kotlinx.coroutines.CancellationException if the caller coroutine is cancelled.
     */
    public suspend fun readServerRunId(): RedisServerRunId

    /**
     * Atomically checks `HLEN watchdog:turn_states` and executes `HKEYS watchdog:turn_states` only
     * when `HLEN <= maxCandidates` (`1..LiveDiscoveryMaxRetainedCandidates`, default `1024`) (§3.3).
     *
     * Returns [LiveRetainedCandidatesResult.CircuitBreakerTripped] without running `HKEYS` when
     * over limit, and [LiveRetainedCandidatesResult.Corrupted] on key-type or member encoding
     * corruption. Read-only; never restricts business Turn admission.
     *
     * @throws IllegalArgumentException if [maxCandidates] is outside `1..LiveDiscoveryMaxRetainedCandidates`.
     * @throws IllegalStateException if the store is already closed at entry.
     */
    public suspend fun listRetainedTurnCandidates(
        maxCandidates: Int = LiveDiscoveryMaxRetainedCandidates,
    ): LiveRetainedCandidatesResult

    /**
     * Atomically reads live turn, lease deadline, retained state, active Watchdog claim, raw
     * `watchdog:turn_phase_seq` companion (distinguishing missing from empty-byte values), and the
     * authoritative Redis server clock for up to [LiveDiscoveryMaxBatchSize] (`128`) candidates in
     * one Redis Lua call (§3.3).
     *
     * Reuses [LiveTurnObservationSnapshot] and U09 fail-closed companion/key-type boundaries:
     * global or per-agent key-type mismatches surface as `LiveTurnCompanionCheck.Corrupted` with
     * [LiveTurnCompanionCorruption.KeyTypeMismatch] without masking healthy peers, and corrupted
     * stored turn/retained JSON fails closed via [IllegalStateException]. Empty input returns an
     * empty map after verifying the store is open.
     *
     * @throws IllegalArgumentException if `agentIds.size > LiveDiscoveryMaxBatchSize`.
     * @throws IllegalStateException if the store is already closed at entry or stored turn JSON is corrupted.
     */
    public suspend fun inspectLiveTurnObservations(
        agentIds: Collection<AgentId>,
    ): Map<AgentId, LiveTurnObservationSnapshot>

    /** Best-effort cleanup only after durable deletion. Watchdog remains the crash fallback. */
    public suspend fun clearDeletedAgentWork(agentId: AgentId)

    /**
     * Atomically claims an expired Watchdog entry strictly for [agentId] (without scanning or
     * claiming other members), rechecking `ZSCORE watchdog <= now`, key types, companion integrity,
     * and strict `(expectedLeaseId, expectedTurnClock)` matching before evicting any expired `:turn`
     * key and advancing the claim deadline by `claimTtlMs` (§3.4–3.5).
     *
     * Matching rules:
     * - `expectedLeaseId == null && expectedTurnClock == null`: matches only a claim-only /
     *   queued-only entry with no live `:turn` and no retained `watchdog:turn_states` entry.
     * - `expectedLeaseId != null && expectedTurnClock == null`: matches only an unbound expired
     *   turn/retained entry with exact [expectedLeaseId] and `turnClock == null`.
     * - `expectedLeaseId != null && expectedTurnClock != null`: matches only a bound expired
     *   turn/retained entry with exact [expectedLeaseId] and exact positive [expectedTurnClock].
     *
     * Returns `null` without mutating storage when [agentId] is not due in Watchdog or does not
     * strictly match the expected state.
     *
     * @throws IllegalArgumentException if [expectedTurnClock] is non-null while [expectedLeaseId]
     *   is `null`, or if [expectedTurnClock] is non-positive.
     * @throws IllegalStateException if this store is closed or stored turn JSON is corrupted.
     * @throws io.github.stream29.kodex.agentturn.contract.TurnCompanionCorruptedException if key-type
     *   or companion integrity prevalidation fails before mutation.
     */
    public suspend fun claimExpiredWatchdogForAgent(
        agentId: AgentId,
        expectedLeaseId: TurnLeaseId? = null,
        expectedTurnClock: TurnClock? = null,
    ): WatchdogEntry?

    /**
     * Atomically clears stale Redis execution state (`:turn`, matching `:sealed_stream`,
     * `watchdog:turn_states`, `watchdog:claims`, `watchdog:turn_phase_seq`, `:wakeup_queued`) for
     * [agentId] ONLY when all present live/retained entries strictly match
     * `(expectedLeaseId, expectedTurnClock)` (§3.4–3.5).
     *
     * Preserves `:controls`, `:controls_ver`, `:admission`, `:cold_tickets`, `:head`, and
     * `:lease_start`; never scans other members; re-arms Watchdog and emits a wakeup iff `:controls`
     * is non-empty; publishes live turn change notifications on clear.
     *
     * Never clears a `Cancelling` entry unless [allowOlderCancellingClock] is `true` with a positive
     * [expectedTurnClock] already proven strictly older than PG's committed `turnClock` with
     * `cancelling_handoff_pending == false`.
     *
     * @throws IllegalArgumentException if [expectedTurnClock] is non-null and non-positive, or if
     *   [allowOlderCancellingClock] is `true` while [expectedTurnClock] is `null`.
     * @throws IllegalStateException if this store is closed or stored turn JSON is corrupted.
     */
    public suspend fun clearStaleExecutionIfMatching(
        agentId: AgentId,
        expectedLeaseId: TurnLeaseId,
        expectedTurnClock: TurnClock?,
        allowOlderCancellingClock: Boolean = false,
    ): StaleExecutionCleanupResult

    /**
     * Atomically takes over a released retained `Cancelling` turn strictly matching both
     * [expectedRetainedLeaseId] and positive [expectedTurnClock] (§3.2, §3.4–3.5).
     *
     * Reuses the existing lease-start deletion-fence token (`prepareLeaseStart`), [verifyBeforeStart]
     * hook, atomic Redis clock, companion preservation/progression (`p:<k>` kept provisional;
     * `i:<k>:s -> i:<k>:s+1` on lease change), raw JSON format, and live-change notifications.
     *
     * Unlike [TurnStore.startTurn], never creates a new `Running` turn and never takes over a
     * different retained turn: returns `null` without mutating Redis when no retained state exists,
     * when the retained state is non-cancelling, or when its `(leaseId, turnClock)` no longer
     * matches `(expectedRetainedLeaseId, expectedTurnClock)`.
     *
     * @throws IllegalArgumentException if [leaseId] or [expectedRetainedLeaseId] is a parked-stop
     *   lease, or if [expectedTurnClock] is non-positive.
     * @throws IllegalStateException if this store is closed or stored turn JSON is corrupted.
     * @throws io.github.stream29.kodex.agentturn.contract.TurnStartInvalidatedException if the
     *   deletion-fence lease-start token was invalidated before atomic acquisition.
     * @throws io.github.stream29.kodex.agentturn.contract.TurnAlreadyActiveException if a live lease
     *   currently owns [agentId].
     * @throws io.github.stream29.kodex.agentturn.contract.TurnRecoveryPendingException if an active
     *   Watchdog claim holds [agentId] or the matched retained cancelling entry is expired/unhanded-off
     *   (`ZSCORE watchdog <= now` or absent).
     * @throws io.github.stream29.kodex.agentturn.contract.TurnCompanionCorruptedException if key-type
     *   or `watchdog:turn_phase_seq` integrity prevalidation fails before mutation.
     * @throws io.github.stream29.kodex.agentturn.contract.TurnLiveSequenceExhaustedException if an
     *   issued companion reached `LiveTurnState.MAX_ACTIVE_SEQ` before mutation.
     */
    public suspend fun takeOverRetainedCancellingTurn(
        agentId: AgentId,
        leaseId: TurnLeaseId,
        expectedRetainedLeaseId: TurnLeaseId,
        expectedTurnClock: TurnClock,
        verifyBeforeStart: suspend () -> Unit,
    ): TurnLease?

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
 * @param keyPrefix Turn execution root for leases, controls, Watchdog (`active_turns`/`turn_states`/
 *   `claims`/`turn_phase_seq`), head/sealed-stream/cold-tickets, and events (defaults to
 *   [DefaultTurnExecutionKeyPrefix], `v24:kodex:turn`).
 * @param wakeupStreamKey Redis Stream key for competing-worker wakeups under the execution root
 *   (defaults to `RedisTurnWakeups.streamKeyFor(keyPrefix)`).
 * @param agentExists Optional physical primary-DB existence reader for `agents.agent_id`;
 *   `null` keeps pure-Redis mode with managed retention disabled.
 * @param admissionKeyPrefix Preserved stable root for `:admission:{scope}:{commandId}` deduplication
 *   keys (defaults to [DefaultTurnAdmissionKeyPrefix], `kodex:turn`), decoupled from [keyPrefix] so
 *   scope, fingerprint, and TTL continuity survive execution-root cutovers.
 *
 * Closing the returned store ends its subscriptions without shutting down [client] or its bus.
 */
public fun RedisTurnStore(
    client: SharedRedisClient,
    keyPrefix: String = DefaultTurnExecutionKeyPrefix,
    wakeupStreamKey: String = RedisTurnWakeups.streamKeyFor(keyPrefix),
    leaseTtlMs: Long = 5_000L,
    claimTtlMs: Long = 10_000L,
    nowMs: (() -> Long)? = null,
    dedupTtlMs: Long = DEFAULT_DEDUP_TTL_MS,
    agentExists: (suspend (AgentId) -> Boolean)? = null,
    admissionKeyPrefix: String = DefaultTurnAdmissionKeyPrefix,
): RedisTurnStoreHandle {
    require(keyPrefix.trimEnd(':').isNotBlank()) { "Redis keyPrefix must not be blank." }
    require(wakeupStreamKey.isNotBlank()) { "Redis wakeupStreamKey must not be blank." }
    require(admissionKeyPrefix.trimEnd(':').isNotBlank()) { "Redis admissionKeyPrefix must not be blank." }
    require(leaseTtlMs > 0L) { "leaseTtlMs must be positive, got $leaseTtlMs." }
    require(claimTtlMs > 0L) { "claimTtlMs must be positive, got $claimTtlMs." }
    require(dedupTtlMs > 0L) { "dedupTtlMs must be positive, got $dedupTtlMs." }
    return RedisTurnStoreImpl(
        sharedClient = client,
        keys = RedisTurnKeys(keyPrefix, wakeupStreamKey, admissionKeyPrefix),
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
