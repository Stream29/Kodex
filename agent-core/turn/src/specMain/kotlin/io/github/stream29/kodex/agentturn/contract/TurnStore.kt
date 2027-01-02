package io.github.stream29.kodex.agentturn.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart

import kotlin.time.Clock

public interface TurnStore : AutoCloseable {
    /** Authoritative deduplication window TTL (ms) configured on this store for Relay fence validation. */
    public val deduplicationTtlMs: Long
        get() = 86_400_000L

    /** Samples authoritative store clock in epoch milliseconds (Redis `TIME` in Redis backend). */
    public suspend fun currentTimeMs(): Long = Clock.System.now().toEpochMilliseconds()

    /**
     * Atomically acquires the unique Agent slot, registers the Watchdog deadline and clears the
     * pending wakeup marker. A fresh turn starts running without a clock. Cancellation takeover
     * preserves the cancelling phase, any proposed clock and any issued work boundary, keeps
     * `p:<k>` provisional unchanged, and advances an issued companion (`i:<k>:s -> i:<k>:s+1`) when
     * the lease changes atomically in `watchdog:turn_phase_seq`.
     *
     * Implementations verify the store is open and complete start preparation before invoking
     * [verifyBeforeStart] once; exceptions and cancellation from [verifyBeforeStart] propagate.
     * After [verifyBeforeStart] returns, implementations call `ensureActive`, recheck that the
     * store is still open, and then attempt lease acquisition.
     *
     * @throws TurnAlreadyActiveException if the slot is owned by a live lease.
     * @throws TurnRecoveryPendingException if an unprocessed expired turn or active Watchdog claim holds recovery.
     * @throws TurnStartInvalidatedException if start eligibility was confirmed invalidated before lease acquisition.
     * @throws TurnCompanionCorruptedException if a bound retained turn fails companion integrity or key-type checks before mutation.
     * @throws TurnLiveSequenceExhaustedException if an issued cancelling takeover reaches [LiveTurnState.MAX_ACTIVE_SEQ] before mutation.
     */
    public suspend fun startTurn(
        agentId: AgentId,
        leaseId: TurnLeaseId,
        verifyBeforeStart: suspend () -> Unit,
    ): TurnLease

    /**
     * Acquires the Agent slot on behalf of a wakeup consumer. Defaults to [startTurn] for stores
     * without duplicate-wakeup gating; managed Redis returns `null` without touching
     * `sealed_stream` or the wakeup marker when no turn key, retained state, Watchdog claim, or
     * Watchdog membership exists.
     *
     * Preserves the [verifyBeforeStart] contract from [startTurn]: when a wakeup precondition
     * fails before lease acquisition on managed Redis, returns `null` without throwing.
     *
     * @throws TurnAlreadyActiveException if the slot is owned by a live lease.
     * @throws TurnRecoveryPendingException if an unprocessed expired turn or active Watchdog claim holds recovery.
     * @throws TurnStartInvalidatedException if start eligibility was confirmed invalidated before lease acquisition.
     */
    public suspend fun startTurnForWakeup(
        agentId: AgentId,
        leaseId: TurnLeaseId,
        verifyBeforeStart: suspend () -> Unit = {},
    ): TurnLease? = startTurn(agentId, leaseId, verifyBeforeStart)

    /**
     * Atomically installs a short mutual-exclusion lease
     * (`TurnState.Active(leaseId, turnClock = null, phase = TurnPhase.Running)`, never `Cancelling`)
     * for settling a parked `AwaitPending` Stop. Succeeds only when no live lease exists, no
     * retained state exists, no active Watchdog claim exists, and either the control queue is
     * empty (when [expectedControlsVersion] is null) or the FIFO version still matches
     * [expectedControlsVersion]; never takes over historical cancellation and returns `null` if
     * any precondition fails.
     *
     * Callers must supply a [leaseId] in the dedicated parked-stop namespace
     * ([TurnLeaseId.isParkedStopLease]); implementations reject non-matching IDs via `require`.
     * Implementations validate the prefix, verify the store is open, and complete start
     * preparation before invoking [verifyBeforeStart] once; exceptions and cancellation from
     * [verifyBeforeStart] propagate. After [verifyBeforeStart] returns, implementations call
     * `ensureActive`, recheck that the store is still open, and then attempt lease acquisition.
     *
     * @throws TurnStartInvalidatedException if start eligibility was confirmed invalidated before lease acquisition.
     */
    public suspend fun acquireParkedStopLease(
        agentId: AgentId,
        leaseId: TurnLeaseId,
        expectedControlsVersion: Long? = null,
        verifyBeforeStart: suspend () -> Unit,
    ): TurnLease?

    /**
     * Extends the exact active lease and its Watchdog deadline, without changing its state.
     * @throws TurnInvalidException if the lease no longer owns the slot.
     */
    public suspend fun heartbeatTurn(agentId: AgentId, leaseId: TurnLeaseId): TurnLease

    /**
     * Releases the exact lease and disarms Watchdog only if the FIFO version still equals
     * [expectedControlsVersion], without re-arming Watchdog or emitting wakeups even if deferred
     * controls remain in the queue. If the version has changed, returns `false` and keeps the
     * lease. Disarming atomically deletes the agent's companion entry from
     * `watchdog:turn_phase_seq`. Any subsequent enqueue is responsible for its wakeup.
     * @throws TurnInvalidException if the lease no longer owns the slot.
     * @throws TurnCancellingException if Stop already won; use [releaseAndWake] for cleanup.
     */
    public suspend fun finishTurnIfIdle(
        agentId: AgentId,
        leaseId: TurnLeaseId,
        expectedControlsVersion: Long,
        preserveSealedStream: Boolean = false,
    ): Boolean

    public suspend fun releaseAndWake(
        agentId: AgentId,
        leaseId: TurnLeaseId,
        stopSettled: Boolean = false,
        wakeEvenIfIdle: Boolean = false,
        preserveSealedStream: Boolean = false,
    ): TurnReleasePhase

    /**
     * Conditionally revokes the agent's current sealed display stream when all non-null constraints
     * match, waking its readers. Default is a no-op for stores without sealed streams.
     */
    public suspend fun revokeSealedStream(
        agentId: AgentId,
        expectedLeaseId: TurnLeaseId? = null,
        expectedRevertClock: RevertClock? = null,
        expectedTurnClock: TurnClock? = null,
        expectedFlowId: String? = null,
    ): Boolean = false

    /**
     * Compare-and-set of the complete live state, including lease identity, without extending the
     * lease's TTL or altering raw `{agent}:turn` / `watchdog:turn_states` JSON encoding (§3.1–3.2).
     *
     * Implementations validate `(expected, next, confirmIssued)` via
     * [prepareTurnStateTransitionSpec] (deriving `publicChanged` strictly from
     * [hasPublicLiveTurnChange]), pre-check key types, companion integrity in
     * `watchdog:turn_phase_seq`, and sequence exhaustion before mutating core state, and atomically:
     * - reserve `p:<k>` when transitioning `turnClock` from `null -> k`;
     * - keep `p:<k>` unchanged on provisional same-turn transitions when [confirmIssued] is `false`;
     * - conditionally confirm `p:<k> -> i:<k>:0` when [confirmIssued] is `true` (preserving any
     *   concurrent winner `i:<k>:s`, or advancing `s -> s+1` if `publicChanged` is `true`);
     * - advance `i:<k>:s -> i:<k>:s+1` iff `publicChanged` is `true` on an issued turn;
     * - leave `i:<k>:s` unchanged on internal-only (`workBoundary` / `geminiDrainFrontier`) or
     *   identical transitions;
     * - publish live change notifications when state or companion changes without exposing
     *   provisional turns as public [LiveTurnState.Active].
     *
     * Bound `Cancelling` issuance confirmation must use standalone [confirmLiveTurnIssued] rather
     * than this CAS.
     */
    public suspend fun transitionTurnStateWithCompanion(
        agentId: AgentId,
        expected: TurnState.Active,
        next: TurnState.Active,
        confirmIssued: Boolean = false,
    ): TurnStateTransitionResult

    /**
     * Legacy boolean CAS facade delegating to [transitionTurnStateWithCompanion] with
     * `confirmIssued = false`. Fails closed by throwing [TurnCompanionCorruptedException] or
     * [TurnLiveSequenceExhaustedException] rather than masking companion corruption or exhaustion
     * as a CAS miss.
     */
    public suspend fun transitionTurnState(
        agentId: AgentId,
        expected: TurnState.Active,
        next: TurnState.Active,
    ): Boolean = when (
        val result = transitionTurnStateWithCompanion(
            agentId = agentId,
            expected = expected,
            next = next,
            confirmIssued = false,
        )
    ) {
        is TurnStateTransitionResult.Applied -> true
        TurnStateTransitionResult.CasMismatch,
        is TurnStateTransitionResult.Rejected,
        -> false
        is TurnStateTransitionResult.SequenceExhausted -> throw TurnLiveSequenceExhaustedException(
            agentId = agentId,
            current = result.current,
        )
        is TurnStateTransitionResult.Corrupted -> throw TurnCompanionCorruptedException(
            agentId = agentId,
            reason = result.reason,
        )
    }

    /**
     * Standalone companion-Hash confirmation primitive (`p:<k> -> i:<k>:0`) for `settleInherited`
     * and live-discovery fallback (§3.2).
     *
     * Atomically verifies the current live turn / retained state, [pg] issuance and handoff basis,
     * optional [expectedLeaseId], key types, and `watchdog:turn_phase_seq` integrity (including
     * optional monotonic guard [previousConfirmed]) using the rules of [planLiveTurnConfirmation].
     * Mutates only `watchdog:turn_phase_seq`, never rewrites raw turn/retained JSON, never applies
     * [canTransitionTurnState] to bound `Cancelling` turns, returns
     * [LiveTurnConfirmResult.AlreadyIssued] with the winning sequence when a concurrent confirmer
     * already promoted `p:<k>`, and fails closed with [LiveTurnConfirmResult.Corrupted] on any
     * companion integrity violation without mutating storage.
     */
    public suspend fun confirmLiveTurnIssued(
        agentId: AgentId,
        pg: CommittedPgTurn,
        expectedLeaseId: TurnLeaseId? = null,
        previousConfirmed: LiveTurnVersion? = null,
    ): LiveTurnConfirmResult

    /**
     * Atomically reads the agent's live turn, lease deadline, retained state, active Watchdog claim,
     * raw `watchdog:turn_phase_seq` companion value, and authoritative store clock in one snapshot
     * (§3.1–3.2, §3.5). Never fabricates a missing companion entry or guesses `phaseSeq = 0`.
     */
    public suspend fun inspectLiveTurnObservation(agentId: AgentId): LiveTurnObservationSnapshot

    public suspend fun getTurnState(agentId: AgentId): TurnState

    /**
     * Returns the complete, deduplicated intersection of [agentIds] and agents holding live leases
     * in one observation. Only `null` selects all agents; empty input returns an empty set.
     * Read failures propagate. Closing the store need not interrupt an in-flight query.
     * @throws IllegalStateException if the store is already closed at entry, even for empty input.
     */
    public suspend fun listActiveAgents(agentIds: Collection<AgentId>? = null): Set<AgentId>

    /**
     * Returns whether any of [agentIds] holds a live lease in one observation. Empty input returns
     * `false`. Read failures propagate. Closing the store need not interrupt an in-flight query.
     * @throws IllegalStateException if the store is already closed at entry, even for empty input.
     */
    public suspend fun hasAnyActiveAgent(agentIds: Collection<AgentId>): Boolean =
        listActiveAgents(agentIds).isNotEmpty()

    /**
     * Shared wakeup for lease, phase, issuance and retained-state changes, including cancellation
     * and Watchdog cleanup. Also emits on subscription and reconnect. Signals may coalesce;
     * reread the relevant state rather than counting frames or inferring public activity.
     */
    public fun activeAgentInvalidations(): Flow<Unit>

    /**
     * Identifies agents to recheck for [activeAgentInvalidations]. A hint may concern a provisional
     * or retained turn, not just a live lease. `null` requests a full resync, including on subscription,
     * reconnect, or when more than 256 distinct IDs coalesce before delivery.
     */
    public fun activeAgentIdInvalidations(): Flow<Set<AgentId>?> =
        activeAgentInvalidations().map { null }

    /** Subscribe before reading current state; publish idle on release/eviction and refetch on reconnect. */
    public fun subscribeTurnState(agentId: AgentId): Flow<TurnState>

    /**
     * Atomically changes the observed lease to cancelling. Null represents an idle observation:
     * never cancel a newly acquired lease. Leases in the parked-stop namespace
     * ([TurnLeaseId.isParkedStopLease]) are never transitioned to cancelling and always return
     * [StopResult.LeaseChanged]. The first request's [reason] survives renewal and
     * expiry; later requests do not change it. Does not mutate the FIFO, renew the lease, or wake work.
     *
     * Companion maintenance (§3.2): unbound turns keep `watchdog:turn_phase_seq` absent,
     * provisional turns keep `p:<k>`, repeated requests (`AlreadyRequested`) keep sequence
     * unchanged, and the first cancellation of an issued turn atomically advances
     * `i:<k>:s -> i:<k>:s+1` after pre-validating key types, companion integrity, and sequence
     * exhaustion before mutating core state.
     *
     * @throws TurnCompanionCorruptedException if companion integrity or key-type prevalidation fails.
     * @throws TurnLiveSequenceExhaustedException if an issued turn is already at [LiveTurnState.MAX_ACTIVE_SEQ].
     */
    public suspend fun signalCancel(
        agentId: AgentId,
        expectedLeaseId: TurnLeaseId?,
        reason: TurnStopReason = TurnStopReason.Cancelled,
    ): StopResult

    /**
     * True only while the admission for this Agent, scope and command ID matches the
     * [enqueueControl] fingerprint, even after consumption. Does not renew TTL or wake work.
     */
    public suspend fun hasControlAdmission(
        agentId: AgentId,
        control: TurnControl,
        deduplicationScope: ControlDeduplicationScope,
    ): Boolean

    public suspend fun enqueueControl(
        agentId: AgentId,
        control: TurnControl,
        deduplicationScope: ControlDeduplicationScope = ControlDeduplicationScope.Client,
        notAfterMs: Long? = null,
    ): ControlAdmission

    /**
     * Atomically removes one exact queued element identified by [rawToken] while [leaseId] still
     * owns the active slot (including if `signalCancel` transitioned the lease to cancelling after
     * durable PG settlement already committed under [leaseId]). Never deletes any other element.
     * When [expectedVersion] is non-null, requires the FIFO version to still equal [expectedVersion].
     * When supplied, [expectedIndex] must still contain [rawToken] at that zero-based position.
     * @throws TurnInvalidException if [leaseId] no longer owns the live slot.
     */
    public suspend fun ackControl(
        agentId: AgentId,
        leaseId: TurnLeaseId,
        rawToken: String,
        expectedVersion: Long? = null,
        expectedIndex: Int? = null,
    ): Boolean = false

    public suspend fun listControlsWithVersion(agentId: AgentId): ControlsSnapshot

    /** Versioned raw FIFO view isolating malformed entries instead of failing the entire read. */
    public suspend fun listRawControlsWithVersion(agentId: AgentId): RawControlsSnapshot =
        listControlsWithVersion(agentId).let { snap ->
            RawControlsSnapshot(
                version = snap.version,
                entries = snap.commands.mapIndexed { idx, cmd ->
                    QueuedControlEntry.Valid(rawToken = "", index = idx, control = cmd)
                },
            )
        }

    /** Atomically reads live lease, retained expired state, and active Watchdog claim presence. */
    public suspend fun inspectTurnRecoveryState(agentId: AgentId): TurnRecoveryStatus =
        TurnRecoveryStatus(
            liveTurn = getTurnState(agentId) as? TurnState.Active,
            retainedState = null,
            hasActiveClaim = false,
        )

    /**
     * Atomically reads the Agent's four store-authoritative A52 detail facts in one indivisible
     * store operation (one Redis Lua script or one `InMemoryTurnStore` critical section, §4.4):
     * 1. Ordered FIFO [TurnDetailSnapshot.controls] and canonical non-negative
     *    [TurnDetailSnapshot.queueVersion] (`>= 0L`), preserving the full control version legal
     *    domain and managed-retention guards of [listControlsWithVersion];
     * 2. [TurnDetailSnapshot.internalActiveOrReserved], covering all live unexpired internal
     *    leases and pre-publication reservations (unbound `turnClock == null`, parked-stop leases,
     *    provisional `p:<k>` reservations before PG confirmation, and issued `i:<k>:s` live
     *    leases — never narrowed to publicly visible [LiveTurnState.Active]);
     * 3. [TurnDetailSnapshot.retainedOrClaimed], covering any unreleased retained turn state
     *    (`watchdog:turn_states`) or active Watchdog recovery claim (`watchdog:claims`).
     *
     * Implementations must execute as one atomic read rather than assembling multiple separate
     * reads, and intentionally omit cross-store `acpOptionsRevision` (synthesized independently by
     * Cloud). Intentionally abstract with no default implementation.
     *
     * @throws IllegalStateException if the store is already closed at entry or if any raw queued
     * control entry fails decoding (never silently dropping unreadable commands).
     * @throws TurnAgentDeletedException in managed mode when `controls_ver` is absent on an empty
     * queue and authoritative physical existence confirms the Agent was deleted (never fabricating
     * version `0` or an idle snapshot).
     * @throws TurnNotAdmittedException when `controls_ver` is missing on a non-empty queue,
     * non-canonical, negative, corrupted, or overflowing, or when control/version key types mismatch.
     * @throws TurnCompanionCorruptedException when turn/watchdog/companion keys fail key-type or
     * companion integrity checks before reporting idle flags.
     */
    public suspend fun readTurnDetailSnapshot(agentId: AgentId): TurnDetailSnapshot

    /**
     * Subscribe before reading the initial FIFO and version in one snapshot. Emit full snapshots;
     * each mutation advances the version, even when notifications coalesce. Refetch on reconnect
     * or a version gap. Emptying or expiring the FIFO must not reuse an observable version.
     */
    public fun subscribeControls(agentId: AgentId): Flow<ControlsSnapshot>

    /**
     * After durable Revert, atomically remove queued commands targeting [oldRevertClock] or
     * earlier, preserving unscoped and newer commands. Return removals in FIFO order, publish
     * one new version if anything changed, and retain admission deduplication. A stale command
     * arriving after pruning is still fenced by its target clock at execution.
     */
    public suspend fun pruneControls(agentId: AgentId, oldRevertClock: RevertClock): List<TurnControl>

    public suspend fun publishTurnError(agentId: AgentId, error: TurnError)

    /** Live errors across all agents in this store. No initial value or reconnect replay. */
    public fun subscribeTurnErrors(): Flow<AgentTurnError>

    /**
     * Atomically merge and notify only a strictly newer Head, ordered by revert clock first and
     * index second. A new revert clock wins even if its index is lower. Durable storage is the
     * authority; a delayed publication cannot regress the notification state.
     */
    public suspend fun publishHead(agentId: AgentId, head: TimelineHead)

    /** Subscribe before reading the latest published Head, if any; resync on reconnect. */
    public fun subscribeHead(agentId: AgentId): Flow<TimelineHead>

    /**
     * Wake a durable reader even when no Head has been published. Remote stores signal after
     * subscription confirmation and on every reconnect, including an unchanged cached Head.
     */
    public fun headInvalidations(agentId: AgentId): Flow<Unit> =
        subscribeHead(agentId).map { Unit }.onStart { emit(Unit) }

    /** Clear the coalescing marker before checking work at the wakeup consumer. */
    public suspend fun clearWakeup(agentId: AgentId) {}

    /**
     * Atomically reserve up to [limit] due Watchdog entries by changing the claim ID and moving
     * their deadline to a short recovery TTL. Recheck expiry in that same operation: never evict
     * a live or renewed lease. Evict expired leases and notify idle, retaining their state in the
     * claim so recovery can distinguish explicit Stop and emit the evicted turn's stopped edge.
     * An abandoned claim becomes eligible again when its recovery TTL expires.
     */
    public suspend fun claimExpiredWatchdog(limit: Int = 64): List<WatchdogEntry>

    public suspend fun wakeWatchdogWorkIfClaimed(
        entry: WatchdogEntry,
        recovery: TurnControl.Resume? = null,
        wakeEvenIfIdle: Boolean = false,
    ): Boolean

    /**
     * Under this exact unexpired claim and with no active lease, disarm Watchdog if the queue is
     * empty. Do not mutate the FIFO or its version. New admission of work for an idle Agent must
     * supersede a claim rather than losing wakeups. Disarming atomically deletes the agent's
     * `watchdog:turn_phase_seq` companion entry and publishes live change notification when clearing
     * retained/companion state (§3.1–3.2).
     */
    public suspend fun removeWatchdogIfClaimed(entry: WatchdogEntry): Boolean

    /**
     * For a missing Agent, under this exact unexpired claim and with no active lease,
     * atomically discard queued work and disarm Watchdog. Notify observers if the FIFO changed.
     * Do not wake work or clear bounded deduplication markers. A stale claim changes nothing.
     * Disarming atomically deletes the agent's `watchdog:turn_phase_seq` companion entry and
     * publishes live change notification when clearing retained/companion state (§3.1–3.2).
     */
    public suspend fun discardWatchdogWorkIfClaimed(entry: WatchdogEntry): Boolean

    public override fun close()
}
