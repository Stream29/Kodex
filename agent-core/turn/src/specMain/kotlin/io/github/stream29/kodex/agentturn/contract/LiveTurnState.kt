package io.github.stream29.kodex.agentturn.contract

import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Lexicographic version coordinate `(turnClock, phaseSeq)` for [LiveTurnState].
 * Compares strictly by `turnClock` first and `phaseSeq` second without subtraction overflow.
 */
@Serializable
public data class LiveTurnVersion(
    public val turnClock: TurnClock,
    public val phaseSeq: Long,
) : Comparable<LiveTurnVersion> {
    init {
        require(phaseSeq >= 0L) {
            "LiveTurnVersion.phaseSeq must be non-negative, got $phaseSeq."
        }
    }

    public val isFinal: Boolean
        get() = phaseSeq == LiveTurnState.FINAL_SEQ

    public override fun compareTo(other: LiveTurnVersion): Int {
        val turnComparison = turnClock.value.compareTo(other.turnClock.value)
        return if (turnComparison != 0) turnComparison else phaseSeq.compareTo(other.phaseSeq)
    }
}

/**
 * Bounded public cancellation reason exposed on [LiveTurnPhase.Cancelling].
 * Internal [TurnStopReason.Failed.message] text never leaves internal turn state or history.
 */
@Serializable
public enum class LiveCancelReason {
    @SerialName("cancelled")
    Cancelled,

    @SerialName("failed")
    Failed,
}

/** Public live execution phase for [LiveTurnState.Active], free of internal recovery fields. */
@Serializable
public sealed interface LiveTurnPhase {
    @Serializable
    @SerialName("running")
    public data object Running : LiveTurnPhase

    @Serializable
    @SerialName("request_llm")
    public data object RequestLlm : LiveTurnPhase

    @Serializable
    @SerialName("execute_tool")
    public data object ExecuteTool : LiveTurnPhase

    @Serializable
    @SerialName("compacting")
    public data object Compacting : LiveTurnPhase

    @Serializable
    @SerialName("cancelling")
    public data class Cancelling(
        public val reason: LiveCancelReason = LiveCancelReason.Cancelled,
    ) : LiveTurnPhase
}

/**
 * Versioned public live runtime state (`L`), orthogonal to durable PG state (`D`) and distinct
 * from internal [TurnState]. Contains no recovery context, work boundary, drain frontier, lease
 * deadline, handoff flag, parked-stop lease, or free-form failure text.
 */
@Serializable
public sealed interface LiveTurnState {
    public val turnClock: TurnClock
    public val phaseSeq: Long

    public val version: LiveTurnVersion
        get() = LiveTurnVersion(turnClock, phaseSeq)

    /** Terminal live state sealing [turnClock] at the unique [FINAL_SEQ]. */
    @Serializable
    @SerialName("idle")
    public data class Idle(
        override val turnClock: TurnClock,
        override val phaseSeq: Long = LiveTurnState.FINAL_SEQ,
    ) : LiveTurnState {
        init {
            require(phaseSeq == LiveTurnState.FINAL_SEQ) {
                "LiveTurnState.Idle.phaseSeq must equal FINAL_SEQ (${LiveTurnState.FINAL_SEQ}), got $phaseSeq."
            }
        }
    }

    /** Active public state for a PG-issued positive [turnClock], with sequence in `0..MAX_ACTIVE_SEQ`. */
    @Serializable
    @SerialName("active")
    public data class Active(
        override val turnClock: TurnClock,
        override val phaseSeq: Long,
        public val leaseId: TurnLeaseId,
        public val phase: LiveTurnPhase,
        public val streamRef: TurnStream? = null,
    ) : LiveTurnState {
        init {
            require(turnClock.value > 0L) {
                "LiveTurnState.Active.turnClock must be positive, got ${turnClock.value}."
            }
            require(phaseSeq in 0L..LiveTurnState.MAX_ACTIVE_SEQ) {
                "LiveTurnState.Active.phaseSeq must be in 0..${LiveTurnState.MAX_ACTIVE_SEQ}, got $phaseSeq."
            }
            require(!leaseId.isParkedStopLease()) {
                "Parked-stop leases must not be exposed in LiveTurnState."
            }
            if (streamRef != null) {
                require(phase == LiveTurnPhase.RequestLlm) {
                    "LiveTurnState.Active.streamRef is only allowed in LiveTurnPhase.RequestLlm."
                }
                require(streamRef.turnClock == turnClock) {
                    "LiveTurnState.Active.streamRef.turnClock (${streamRef.turnClock}) must match turnClock ($turnClock)."
                }
            }
        }
    }

    public companion object {
        /** Unique terminal sequence value for [Idle] (`9_223_372_036_854_775_807`). */
        public const val FINAL_SEQ: Long = Long.MAX_VALUE

        /** Highest sequence available to [Active] (`9_223_372_036_854_775_806`); never wraps. */
        public const val MAX_ACTIVE_SEQ: Long = FINAL_SEQ - 1L
    }
}

/**
 * Proven PG `(agents.turn_clock, agents.turn_open, agents.cancelling_handoff_pending)` snapshot
 * committed in PostgreSQL. Never construct from Redis pre-reservations or unverified client input.
 *
 * [cancellingHandoffPending] tracks only an unsettled cancellation-handoff obligation for the
 * committed positive [turnClock]; `turnOpen = false` alone does not authorize publishing `Idle`
 * while [cancellingHandoffPending] remains true (§3.4, §3.5).
 */
public data class CommittedPgTurn(
    public val turnClock: TurnClock,
    public val turnOpen: Boolean,
    public val cancellingHandoffPending: Boolean = false,
) {
    init {
        require(!turnOpen || turnClock.value > 0L) {
            "An open committed PG turn requires turnClock > 0, got ${turnClock.value}."
        }
        require(!cancellingHandoffPending || turnClock.value > 0L) {
            "A pending cancelling handoff requires turnClock > 0, got ${turnClock.value}."
        }
    }

    /** §3.4 write mutual exclusion for `beginTurn`: forbids only an unsettled cancelling handoff. */
    public val allowsBeginTurn: Boolean
        get() = !cancellingHandoffPending

    /** §3.4 write mutual exclusion for `settleParkedAwaitStopIfAt` and other closed-turn non-handoff writes. */
    public val allowsClosedNonHandoffWrite: Boolean
        get() = !turnOpen && !cancellingHandoffPending
}

/**
 * Bounded Redis fallback snapshot read only when `pg.turnOpen` (or `pg.cancellingHandoffPending`)
 * holds and published live state is missing or behind `pg.turnClock`.
 *
 * Retained for source compatibility with legacy companionless callers; companion-Hash discovery
 * must use [LiveTurnRedisObservation] and [resolveLiveTurnFromCompanion].
 */
public data class LiveTurnFallback(
    public val liveTurn: TurnState.Active?,
    public val liveLeaseDeadlineMs: Long?,
    public val retainedState: TurnState.Active?,
)

/**
 * Observation-boundary baseline semantics for applying a live snapshot (§1.5, §3.5).
 * Redis run identity belongs strictly to observation and recovery boundaries, never an Agent business epoch.
 */
@Serializable
public enum class LiveBaselineMode {
    /** Same valid Redis run generation: join strictly by [LiveTurnVersion] (`max_{v_L}`). */
    @SerialName("merge")
    Merge,

    /**
     * Redis run generation changed, restored from snapshot, or recovered from companion corruption:
     * prior `L` loses merge eligibility and is replaced unconditionally so an older higher `phaseSeq`
     * cannot shadow the verified replacement baseline.
     */
    @SerialName("replace")
    Replace,
}

/**
 * Companion Hash state stored in `watchdog:turn_phase_seq` alongside unchanged raw turn/retained JSON (§3.1–3.2).
 * Encodes strictly with canonical base-10 integers (`"p:<turnClock>"` or `"i:<turnClock>:<phaseSeq>"`)
 * so 64-bit versions never pass through Lua IEEE-754 doubles.
 */
@Serializable
public sealed interface LiveTurnCompanionState {
    public val turnClock: TurnClock

    /** Encodes to the canonical Redis Hash value (`p:<k>` or `i:<k>:<seq>`). */
    public fun encode(): String

    /**
     * Internally reserved positive [turnClock] before PG issuance is confirmed (`p:<k>`).
     * Never publishable as public [LiveTurnState.Active].
     */
    @Serializable
    @SerialName("provisional")
    public data class Provisional(
        override val turnClock: TurnClock,
    ) : LiveTurnCompanionState {
        init {
            require(turnClock.value > 0L) {
                "LiveTurnCompanionState.Provisional.turnClock must be positive, got ${turnClock.value}."
            }
        }

        public override fun encode(): String = "p:${turnClock.value}"
    }

    /**
     * PG-confirmed issued turn clock with monotonic public sequence `0..MAX_ACTIVE_SEQ` (`i:<k>:<seq>`).
     */
    @Serializable
    @SerialName("issued")
    public data class Issued(
        override val turnClock: TurnClock,
        public val phaseSeq: Long,
    ) : LiveTurnCompanionState {
        init {
            require(turnClock.value > 0L) {
                "LiveTurnCompanionState.Issued.turnClock must be positive, got ${turnClock.value}."
            }
            require(phaseSeq in 0L..LiveTurnState.MAX_ACTIVE_SEQ) {
                "LiveTurnCompanionState.Issued.phaseSeq must be in 0..${LiveTurnState.MAX_ACTIVE_SEQ}, got $phaseSeq."
            }
        }

        public val version: LiveTurnVersion
            get() = LiveTurnVersion(turnClock, phaseSeq)

        public override fun encode(): String = "i:${turnClock.value}:$phaseSeq"
    }

    public companion object {
        /**
         * Parses a canonical companion string (`p:<k>` or `i:<k>:<seq>`), returning `null` for
         * any malformed, non-canonical, non-positive turn clock, or out-of-range sequence.
         */
        public fun parseOrNull(raw: String): LiveTurnCompanionState? {
            if (raw.startsWith("p:")) {
                val clock = parseCanonicalPositiveLong(raw.substring(2)) ?: return null
                return Provisional(TurnClock(clock))
            }
            if (raw.startsWith("i:")) {
                val secondColon = raw.indexOf(':', startIndex = 2)
                if (secondColon < 0) return null
                val clock = parseCanonicalPositiveLong(raw.substring(2, secondColon)) ?: return null
                val seq = parseCanonicalNonNegativeLong(raw.substring(secondColon + 1)) ?: return null
                if (seq > LiveTurnState.MAX_ACTIVE_SEQ) return null
                return Issued(TurnClock(clock), seq)
            }
            return null
        }
    }
}

/** Bounded fail-closed corruption reason for companion state validation (§3.2, §3.5). */
public enum class LiveTurnCompanionCorruption {
    /** Raw companion value is not canonical `p:<k>` or `i:<k>:<seq>`, or exceeds 64-bit active bounds. */
    MalformedEncoding,

    /** A bound positive-clock turn or retained state lacks a companion entry; never guess or reset to 0. */
    MissingForBoundTurn,

    /** An unbound turn, parked-stop lease, or absent turn unexpectedly carries a companion entry. */
    UnexpectedCompanionEntry,

    /** Companion `turnClock` disagrees with the bound turn/retained `turnClock`, or bound clock is 0. */
    TurnClockMismatch,

    /** Companion state regressed behind a previously confirmed version in the same Redis run generation. */
    VersionRegression,

    /** Underlying store key (such as `watchdog:turn_phase_seq` or turn/state key) has an unexpected type (§3.2). */
    KeyTypeMismatch,
}

/** Result of checking raw companion integrity against a Redis turn/retained state (§3.2). */
public sealed interface LiveTurnCompanionCheck {
    /** Valid absence: turn is null, unbound (`turnClock == null`), or parked-stop, and companion is absent. */
    public data object Absent : LiveTurnCompanionCheck

    /** Valid canonical companion matching the bound positive turn clock without regression. */
    public data class Valid(public val companion: LiveTurnCompanionState) : LiveTurnCompanionCheck

    /** Companion integrity violated; fail-closed and escalate to §3.5 recovery. */
    public data class Corrupted(public val reason: LiveTurnCompanionCorruption) : LiveTurnCompanionCheck
}

/**
 * Atomic Redis observation of one candidate agent for companion-based live discovery (§3.1–3.3, §3.5).
 * [rawCompanion] is always explicit so a missing companion entry on a bound positive turn fails closed.
 */
public data class LiveTurnRedisObservation(
    public val liveTurn: TurnState.Active?,
    public val liveLeaseDeadlineMs: Long?,
    public val retainedState: TurnState.Active?,
    public val rawCompanion: String?,
    public val hasActiveClaim: Boolean = false,
)

/** Locked PG pre-seal decision for `cancelling_handoff_pending` when sealing a turn (§3.4). */
public enum class PreSealHandoffDecision {
    /** Non-positive target clock or target does not match the locked PG `turn_clock`: do not mutate flags. */
    IgnoreClockMismatch,

    /** Non-cancelling turn or already terminally settled (receipt or proven success): seal with handoff false. */
    SealWithoutHandoff,

    /** Unsettled cancelling turn for the exact locked clock (or preserving existing pending handoff): seal with handoff true. */
    SealWithHandoffPending,
}

/**
 * Four-branch outcome of settling a persistent cancelling handoff obligation for turn `k` (§3.4).
 * Releasing Redis retained state with `stopSettled = true` is allowed only after PG confirms clearance.
 */
public enum class CancellingHandoffSettlement {
    /** Failure batch committed and `cancelling_handoff_pending` cleared in the same PG transaction. */
    Written,

    /** Existing `turn-failure:<revertClock>:<k>` receipt verified and flag conditionally cleared without appending. */
    AlreadySettled,

    /** `Completed.Success` strictly past the turn's valid work boundary verified and flag conditionally cleared. */
    SuccessWon,

    /** Ownership, terminal proof, or commit outcome is unproven; keep both PG flag and Redis retained state. */
    Unconfirmed;

    /** §3.4 pre-release invariant: `stopSettled = true` requires proven PG handoff clearance for `k`. */
    public val allowsRedisStopSettledRelease: Boolean
        get() = this != Unconfirmed
}

/** Outcome of joining two [LiveTurnState] observations strictly by [LiveTurnVersion]. */
public sealed interface LiveTurnMergeResult {
    public data class Accepted(public val state: LiveTurnState) : LiveTurnMergeResult

    /** Same `(turnClock, phaseSeq)` carried conflicting values; caller must rebuild baseline. */
    public data class RebuildRequired(
        public val version: LiveTurnVersion,
        public val current: LiveTurnState,
        public val incoming: LiveTurnState,
    ) : LiveTurnMergeResult
}

/** Bounded rejection reason for [LiveTurnTransitionResult.Rejected] and [LiveTurnCompanionMutationResult.Rejected]; carries no free text. */
public enum class LiveTurnRejection {
    UnboundTurnClock,
    ParkedStopLease,
    TurnClockMismatch,
    TurnClockRegression,
    TurnNotOpen,
    LeaseExpired,
    TurnAlreadySealed,
    LeaseChangedWithoutCancelling,
    CancellingStateImmutable,
    PhaseSeqNotAdvancing,
    InitialPhaseSeqNotZero,
    PhaseSeqWithoutPublicChange,
    InvalidStreamRef,
    InvalidTurnTransition,
    MissingPgProof,
    ProvisionalNotReserved,
    CancellingHandoffPending,
    LeaseMismatch,
}

/** Outcome of validating, advancing, sealing, or projecting a [LiveTurnState]. */
public sealed interface LiveTurnTransitionResult {
    public data class Advanced(public val state: LiveTurnState) : LiveTurnTransitionResult

    /** No public field changed; do not increment `phaseSeq` or emit a live change. */
    public data class Unchanged(public val state: LiveTurnState) : LiveTurnTransitionResult

    /** Active sequence reached [LiveTurnState.MAX_ACTIVE_SEQ]; never wrap or fabricate [LiveTurnState.Idle]. */
    public data class SequenceExhausted(public val current: LiveTurnState.Active) : LiveTurnTransitionResult

    public data class Rejected(public val reason: LiveTurnRejection) : LiveTurnTransitionResult
}

/**
 * Outcome of planning a companion-Hash state mutation or standalone issuance confirmation (§3.1–3.2).
 * Store implementations must validate before mutating core turn state so predictable corruption or
 * sequence exhaustion fails closed without partial Redis writes.
 */
public sealed interface LiveTurnCompanionMutationResult {
    /**
     * Mutation is valid. [companion] is the resulting companion entry (`null` when unbound),
     * [publicState] is non-null iff an [LiveTurnCompanionState.Issued] public [LiveTurnState.Active]
     * is proven, and [companionChanged] indicates whether `watchdog:turn_phase_seq` changes.
     */
    public data class Applied(
        public val companion: LiveTurnCompanionState?,
        public val publicState: LiveTurnState.Active?,
        public val companionChanged: Boolean,
    ) : LiveTurnCompanionMutationResult {
        init {
            if (publicState != null) {
                require(companion is LiveTurnCompanionState.Issued) {
                    "Public Active state requires an Issued companion, got $companion."
                }
                require(publicState.turnClock == companion.turnClock && publicState.phaseSeq == companion.phaseSeq) {
                    "Public Active version ${publicState.version} must match companion ${companion.version}."
                }
            }
        }
    }

    /** Active companion sequence reached [LiveTurnState.MAX_ACTIVE_SEQ]; never wrap or mutate core state. */
    public data class SequenceExhausted(public val current: LiveTurnCompanionState.Issued) : LiveTurnCompanionMutationResult

    /** Companion integrity violated (§3.2); fail-closed and escalate to §3.5 recovery. */
    public data class Corrupted(public val reason: LiveTurnCompanionCorruption) : LiveTurnCompanionMutationResult

    /** Transition rejected by turn, ownership, or PG-proof rules without granting publication. */
    public data class Rejected(public val reason: LiveTurnRejection) : LiveTurnCompanionMutationResult
}

/** Outcome of live read resolution / discovery over a proven PG cut and Redis evidence. */
public sealed interface LiveTurnResolution {
    public data class Resolved(
        public val state: LiveTurnState,
        public val needsInstall: Boolean = false,
    ) : LiveTurnResolution {
        init {
            require(!needsInstall || state is LiveTurnState.Active) {
                "Only an Active projection can require conditional live installation."
            }
        }
    }

    /** `pg.turnOpen` (or pending handoff) is active and live observation is missing or behind `pg.turnClock`; fetch one bounded fallback/reread. */
    public data object FallbackRequired : LiveTurnResolution

    /** Published or confirmed live state is ahead of `pg.turnClock`; re-read that Agent's PG cut before projecting. */
    public data object RefreshPgRequired : LiveTurnResolution

    /**
     * PG confirmed [turnClock] and an eligible turn/retained state still holds `p:<turnClock>`;
     * invoke standalone companion confirmation (`p:k -> i:k:0` or read concurrent winner) before publishing.
     * Never fabricate `Idle` for an unconfirmed turn (§3.2, §3.3).
     */
    public data class ConfirmIssuedRequired(public val turnClock: TurnClock) : LiveTurnResolution

    /**
     * Redis holds an uncommitted pre-reservation `p:<turnClock>` ahead of `pg.turnClock`;
     * never publish as `Active` and never fabricate `Idle(turnClock)` (§1.4, §3.2, §3.3).
     */
    public data class ProvisionalPending(public val turnClock: TurnClock) : LiveTurnResolution

    /** Companion integrity violated (§3.2); fail-closed and escalate to §3.5 recovery without fabricating `Idle`. */
    public data class Corrupted(public val reason: LiveTurnCompanionCorruption) : LiveTurnResolution

    /**
     * Unsettled PG `cancelling_handoff_pending` cannot be proven terminal or active from Redis
     * (e.g. missing retained state after AOF loss); escalate to §3.5 receipt verification without fabricating `Idle`.
     */
    public data class RecoveryRequired(public val turnClock: TurnClock) : LiveTurnResolution
}

/** Projects an internal [TurnStopReason] to the bounded [LiveCancelReason] without its message. */
public fun TurnStopReason.toLiveCancelReason(): LiveCancelReason = when (this) {
    TurnStopReason.Cancelled -> LiveCancelReason.Cancelled
    is TurnStopReason.Failed -> LiveCancelReason.Failed
}

/** Projects an internal [TurnPhase] to the public [LiveTurnPhase] without recovery metadata. */
public fun TurnPhase.toLiveTurnPhase(): LiveTurnPhase = when (this) {
    TurnPhase.Running -> LiveTurnPhase.Running
    is TurnPhase.RequestLlm -> LiveTurnPhase.RequestLlm
    TurnPhase.ExecuteTool -> LiveTurnPhase.ExecuteTool
    TurnPhase.Compacting -> LiveTurnPhase.Compacting
    is TurnPhase.Cancelling -> LiveTurnPhase.Cancelling(reason.toLiveCancelReason())
}

/**
 * Returns whether the outward public payload `(leaseId, phase, streamRef)` changed between
 * [expected] and [next], ignoring internal recovery fields (`workBoundary`, `geminiDrainFrontier`,
 * and `TurnStopReason.Failed.message`) (§1.4, §3.2).
 */
public fun hasPublicLiveTurnChange(
    expected: TurnState.Active,
    next: TurnState.Active,
): Boolean = expected.leaseId != next.leaseId ||
    expected.phase.toLiveTurnPhase() != next.phase.toLiveTurnPhase() ||
    expected.publicStreamRef() != next.publicStreamRef()

/**
 * Joins two observations of the same Agent's live state by [LiveTurnVersion].
 * Higher version wins; equal version with identical value is idempotent; equal version with
 * different value requires rebuilding the authoritative baseline.
 */
public fun mergeLiveTurnState(
    current: LiveTurnState,
    incoming: LiveTurnState,
): LiveTurnMergeResult {
    val comparison = incoming.version.compareTo(current.version)
    return when {
        comparison > 0 -> LiveTurnMergeResult.Accepted(incoming)
        comparison < 0 -> LiveTurnMergeResult.Accepted(current)
        current == incoming -> LiveTurnMergeResult.Accepted(current)
        else -> LiveTurnMergeResult.RebuildRequired(current.version, current, incoming)
    }
}

/**
 * Applies [incoming] to [current] under [mode] (§1.5, §3.5).
 * Under [LiveBaselineMode.Merge] (same valid Redis run generation), joins via [mergeLiveTurnState].
 * Under [LiveBaselineMode.Replace] (run generation replacement / companion recovery), discards
 * [current] unconditionally so a higher `phaseSeq` or `FINAL_SEQ` from an invalidated run cannot
 * shadow the verified replacement baseline.
 */
public fun applyLiveTurnBaseline(
    current: LiveTurnState?,
    incoming: LiveTurnState,
    mode: LiveBaselineMode,
): LiveTurnMergeResult = when {
    current == null || mode == LiveBaselineMode.Replace -> LiveTurnMergeResult.Accepted(incoming)
    else -> mergeLiveTurnState(current, incoming)
}

/**
 * Validates a direct transition from [current] to [next].
 * Same-turn sealing via [LiveTurnState.Idle] is permanent, new turns must start at `phaseSeq = 0`,
 * identical public payloads must keep `phaseSeq`, lease changes in the same turn are allowed only
 * while [LiveTurnPhase.Cancelling], and cancelling phase/reason cannot be reverted or mutated.
 */
public fun validateLiveTurnTransition(
    current: LiveTurnState,
    next: LiveTurnState,
): LiveTurnTransitionResult {
    if (next.turnClock.value < current.turnClock.value) {
        return LiveTurnTransitionResult.Rejected(LiveTurnRejection.TurnClockRegression)
    }
    return when (current) {
        is LiveTurnState.Idle -> when (next) {
            is LiveTurnState.Idle ->
                if (next.turnClock == current.turnClock) {
                    LiveTurnTransitionResult.Unchanged(current)
                } else {
                    LiveTurnTransitionResult.Advanced(next)
                }
            is LiveTurnState.Active -> when {
                next.turnClock == current.turnClock ->
                    LiveTurnTransitionResult.Rejected(LiveTurnRejection.TurnAlreadySealed)
                next.phaseSeq != 0L ->
                    LiveTurnTransitionResult.Rejected(LiveTurnRejection.InitialPhaseSeqNotZero)
                else -> LiveTurnTransitionResult.Advanced(next)
            }
        }
        is LiveTurnState.Active -> when (next) {
            is LiveTurnState.Idle -> LiveTurnTransitionResult.Advanced(next)
            is LiveTurnState.Active -> when {
                next.turnClock.value > current.turnClock.value ->
                    if (next.phaseSeq != 0L) {
                        LiveTurnTransitionResult.Rejected(LiveTurnRejection.InitialPhaseSeqNotZero)
                    } else {
                        LiveTurnTransitionResult.Advanced(next)
                    }
                current.phase is LiveTurnPhase.Cancelling && next.phase != current.phase ->
                    LiveTurnTransitionResult.Rejected(LiveTurnRejection.CancellingStateImmutable)
                current.phase !is LiveTurnPhase.Cancelling && next.leaseId != current.leaseId ->
                    LiveTurnTransitionResult.Rejected(LiveTurnRejection.LeaseChangedWithoutCancelling)
                current.hasSamePublicPayload(next.leaseId, next.phase, next.streamRef) ->
                    if (next.phaseSeq == current.phaseSeq) {
                        LiveTurnTransitionResult.Unchanged(current)
                    } else {
                        LiveTurnTransitionResult.Rejected(LiveTurnRejection.PhaseSeqWithoutPublicChange)
                    }
                next.phaseSeq <= current.phaseSeq ->
                    LiveTurnTransitionResult.Rejected(LiveTurnRejection.PhaseSeqNotAdvancing)
                else -> LiveTurnTransitionResult.Advanced(next)
            }
        }
    }
}

/**
 * Computes the next same-turn [LiveTurnState.Active] revision from [current].
 * Leaves [current] unchanged when `(leaseId, phase, streamRef)` are identical, enforces cancelling
 * handoff rules, and returns [LiveTurnTransitionResult.SequenceExhausted] at [LiveTurnState.MAX_ACTIVE_SEQ].
 */
public fun advanceLiveTurn(
    current: LiveTurnState.Active,
    leaseId: TurnLeaseId,
    phase: LiveTurnPhase,
    streamRef: TurnStream? = null,
): LiveTurnTransitionResult {
    if (leaseId.isParkedStopLease()) {
        return LiveTurnTransitionResult.Rejected(LiveTurnRejection.ParkedStopLease)
    }
    if (streamRef != null && (phase != LiveTurnPhase.RequestLlm || streamRef.turnClock != current.turnClock)) {
        return LiveTurnTransitionResult.Rejected(LiveTurnRejection.InvalidStreamRef)
    }
    if (current.phase is LiveTurnPhase.Cancelling && phase != current.phase) {
        return LiveTurnTransitionResult.Rejected(LiveTurnRejection.CancellingStateImmutable)
    }
    if (current.phase !is LiveTurnPhase.Cancelling && leaseId != current.leaseId) {
        return LiveTurnTransitionResult.Rejected(LiveTurnRejection.LeaseChangedWithoutCancelling)
    }
    if (current.hasSamePublicPayload(leaseId, phase, streamRef)) {
        return LiveTurnTransitionResult.Unchanged(current)
    }
    if (current.phaseSeq == LiveTurnState.MAX_ACTIVE_SEQ) {
        return LiveTurnTransitionResult.SequenceExhausted(current)
    }
    return LiveTurnTransitionResult.Advanced(
        LiveTurnState.Active(
            turnClock = current.turnClock,
            phaseSeq = current.phaseSeq + 1L,
            leaseId = leaseId,
            phase = phase,
            streamRef = streamRef,
        ),
    )
}

/**
 * Seals [current] at [turnClock] with [LiveTurnState.FINAL_SEQ] after execution settlement.
 * Never regresses `turnClock`; repeating the same terminal clock is a no-op.
 */
public fun sealLiveTurn(
    current: LiveTurnState,
    turnClock: TurnClock = current.turnClock,
): LiveTurnTransitionResult {
    if (turnClock.value < current.turnClock.value) {
        return LiveTurnTransitionResult.Rejected(LiveTurnRejection.TurnClockRegression)
    }
    if (current is LiveTurnState.Idle && turnClock == current.turnClock) {
        return LiveTurnTransitionResult.Unchanged(current)
    }
    return LiveTurnTransitionResult.Advanced(LiveTurnState.Idle(turnClock))
}

/**
 * Projects an internal [TurnState.Active] candidate into a publishable [LiveTurnState.Active]
 * strictly against a proven [CommittedPgTurn]. Unbound clocks, parked-stop leases, clock
 * mismatches (including uncommitted pre-reservations), non-cancelling closed turns, expired
 * non-cancelling leases, and already-sealed turns are rejected without granting publication.
 * Cancelling remains publishable for the committed `pg.turnClock` even after PG pre-seal or
 * lease expiry.
 */
public fun projectLiveTurnForPublish(
    pg: CommittedPgTurn,
    candidate: TurnState.Active,
    leaseDeadlineMs: Long?,
    nowMs: Long,
    current: LiveTurnState? = null,
): LiveTurnTransitionResult {
    rejectUnpublishable(pg, candidate, leaseDeadlineMs, nowMs)?.let { reason ->
        return LiveTurnTransitionResult.Rejected(reason)
    }
    val cancelling = candidate.phase is TurnPhase.Cancelling
    val targetPhase = candidate.phase.toLiveTurnPhase()
    val targetStream = if (cancelling) null else (candidate.phase as? TurnPhase.RequestLlm)?.stream
    if (current == null || current.turnClock.value < pg.turnClock.value) {
        return LiveTurnTransitionResult.Advanced(
            LiveTurnState.Active(
                turnClock = pg.turnClock,
                phaseSeq = 0L,
                leaseId = candidate.leaseId,
                phase = targetPhase,
                streamRef = targetStream,
            ),
        )
    }
    if (current.turnClock.value > pg.turnClock.value) {
        return LiveTurnTransitionResult.Rejected(LiveTurnRejection.TurnClockRegression)
    }
    return when (current) {
        is LiveTurnState.Idle ->
            LiveTurnTransitionResult.Rejected(LiveTurnRejection.TurnAlreadySealed)
        is LiveTurnState.Active ->
            advanceLiveTurn(current, candidate.leaseId, targetPhase, targetStream)
    }
}

/**
 * Applies the three-state live projection rule over a proven [CommittedPgTurn], the batch-read
 * [live] entry (with its external [liveLeaseDeadlineMs]), and an optional bounded [fallback].
 *
 * Returns [LiveTurnResolution.RefreshPgRequired] when published [live] is ahead of `pg.turnClock`,
 * [LiveTurnResolution.FallbackRequired] when `pg.turnOpen` and [live] is missing or older than
 * `pg.turnClock` with no [fallback] supplied, and [LiveTurnResolution.Resolved] otherwise.
 * Uncommitted pre-reservations in [fallback] ahead of `pg.turnClock` are ignored.
 */
public fun resolveLiveTurnState(
    pg: CommittedPgTurn,
    live: LiveTurnState?,
    liveLeaseDeadlineMs: Long?,
    nowMs: Long,
    fallback: LiveTurnFallback? = null,
): LiveTurnResolution {
    if (live != null) {
        if (live.turnClock.value > pg.turnClock.value) {
            return LiveTurnResolution.RefreshPgRequired
        }
        if (live.turnClock == pg.turnClock) {
            return when (live) {
                is LiveTurnState.Idle ->
                    if (pg.cancellingHandoffPending) {
                        LiveTurnResolution.RecoveryRequired(pg.turnClock)
                    } else {
                        LiveTurnResolution.Resolved(live)
                    }
                is LiveTurnState.Active -> {
                    val isCancelling = live.phase is LiveTurnPhase.Cancelling
                    if (pg.cancellingHandoffPending && !isCancelling) {
                        return LiveTurnResolution.RecoveryRequired(pg.turnClock)
                    }
                    val isLive = isCancelling ||
                        (liveLeaseDeadlineMs != null && liveLeaseDeadlineMs > nowMs)
                    LiveTurnResolution.Resolved(
                        if (isLive) live else LiveTurnState.Idle(pg.turnClock),
                    )
                }
            }
        }
    }
    if (!pg.turnOpen && !pg.cancellingHandoffPending) {
        return LiveTurnResolution.Resolved(LiveTurnState.Idle(pg.turnClock))
    }
    if (fallback == null) {
        return LiveTurnResolution.FallbackRequired
    }
    val liveTurn = fallback.liveTurn
    val retained = fallback.retainedState
    val candidate =
        (if (liveTurn != null && liveTurn.phase is TurnPhase.Cancelling) {
            projectFallbackCandidate(pg, liveTurn, fallback.liveLeaseDeadlineMs, nowMs)
        } else {
            null
        }) ?: (if (retained != null && retained.phase is TurnPhase.Cancelling) {
            projectFallbackCandidate(pg, retained, leaseDeadlineMs = null, nowMs = nowMs)
        } else {
            null
        }) ?: (if (!pg.cancellingHandoffPending && liveTurn != null) {
            projectFallbackCandidate(pg, liveTurn, fallback.liveLeaseDeadlineMs, nowMs)
        } else {
            null
        })
    return when {
        candidate != null -> LiveTurnResolution.Resolved(candidate, needsInstall = true)
        pg.cancellingHandoffPending -> LiveTurnResolution.RecoveryRequired(pg.turnClock)
        else -> LiveTurnResolution.Resolved(LiveTurnState.Idle(pg.turnClock))
    }
}

/**
 * Validates raw companion entry integrity against a Redis turn/retained state and an optional
 * previously confirmed version in the same Redis run generation (§3.1–3.2).
 *
 * Any bound positive turn clock without a matching canonical `p:<k>` or `i:<k>:<seq>`, any
 * companion entry attached to an absent/unbound/parked-stop turn, or any version regression
 * fails closed as [LiveTurnCompanionCheck.Corrupted] without guessing or resetting to 0.
 */
public fun validateLiveTurnCompanion(
    turn: TurnState.Active?,
    rawCompanion: String?,
    previousConfirmed: LiveTurnVersion? = null,
): LiveTurnCompanionCheck {
    val parsed = if (rawCompanion != null) {
        LiveTurnCompanionState.parseOrNull(rawCompanion)
            ?: return LiveTurnCompanionCheck.Corrupted(LiveTurnCompanionCorruption.MalformedEncoding)
    } else {
        null
    }
    val boundClock = turn?.turnClock
    if (turn == null || turn.leaseId.isParkedStopLease() || boundClock == null) {
        return if (parsed != null) {
            LiveTurnCompanionCheck.Corrupted(LiveTurnCompanionCorruption.UnexpectedCompanionEntry)
        } else {
            LiveTurnCompanionCheck.Absent
        }
    }
    if (boundClock.value == 0L) {
        return LiveTurnCompanionCheck.Corrupted(LiveTurnCompanionCorruption.TurnClockMismatch)
    }
    if (parsed == null) {
        return LiveTurnCompanionCheck.Corrupted(LiveTurnCompanionCorruption.MissingForBoundTurn)
    }
    if (parsed.turnClock != boundClock) {
        return LiveTurnCompanionCheck.Corrupted(LiveTurnCompanionCorruption.TurnClockMismatch)
    }
    if (previousConfirmed != null) {
        val regressed = when (parsed) {
            is LiveTurnCompanionState.Provisional ->
                parsed.turnClock.value <= previousConfirmed.turnClock.value
            is LiveTurnCompanionState.Issued ->
                parsed.version < previousConfirmed
        }
        if (regressed) {
            return LiveTurnCompanionCheck.Corrupted(LiveTurnCompanionCorruption.VersionRegression)
        }
    }
    return LiveTurnCompanionCheck.Valid(parsed)
}

/**
 * Plans the companion-Hash outcome for a `transitionTurnState` (or stream-seal) CAS from [expected]
 * to [next] (§3.1–3.2):
 * - First positive clock reservation (`null -> k`) writes `p:<k>` without publishing `L`.
 * - Provisional same-turn transitions stay `p:<k>` unless [confirmIssued] is true with proven [pg].
 * - Coupled confirmation (`confirmIssued = true`) transitions `p:<k> -> i:<k>:0` only when [pg]
 *   and lease rules prove eligibility; if a concurrent writer already confirmed `i:<k>:s`, keeps
 *   `s` (or advances `s -> s+1` on public change) without resetting to 0.
 * - Issued public payload changes advance `i:<k>:s -> i:<k>:s+1`, failing with
 *   [LiveTurnCompanionMutationResult.SequenceExhausted] at [LiveTurnState.MAX_ACTIVE_SEQ].
 * - Internal-only updates (`workBoundary`, `geminiDrainFrontier`, identical payloads) do not advance `s`.
 * - Bound `Cancelling` confirmation must use standalone [confirmLiveTurnIssued] instead of `transitionTurnState`.
 */
public fun planLiveTurnStateTransition(
    expected: TurnState.Active,
    next: TurnState.Active,
    rawCompanion: String?,
    confirmIssued: Boolean = false,
    pg: CommittedPgTurn? = null,
    leaseDeadlineMs: Long? = null,
    nowMs: Long = 0L,
): LiveTurnCompanionMutationResult {
    val checked = validateLiveTurnCompanion(expected, rawCompanion)
    if (checked is LiveTurnCompanionCheck.Corrupted) {
        return LiveTurnCompanionMutationResult.Corrupted(checked.reason)
    }
    if (expected.leaseId.isParkedStopLease() || next.leaseId.isParkedStopLease()) {
        return LiveTurnCompanionMutationResult.Rejected(LiveTurnRejection.ParkedStopLease)
    }
    val expectedClock = expected.turnClock
    val nextClock = next.turnClock
    if (!canTransitionTurnState(expected, next)) {
        val reason = when {
            expected.leaseId != next.leaseId -> LiveTurnRejection.LeaseChangedWithoutCancelling
            expected.phase is TurnPhase.Cancelling && next.phase != expected.phase ->
                LiveTurnRejection.CancellingStateImmutable
            expectedClock != null && nextClock != expectedClock ->
                if (nextClock != null && nextClock.value < expectedClock.value) {
                    LiveTurnRejection.TurnClockRegression
                } else {
                    LiveTurnRejection.TurnClockMismatch
                }
            else -> LiveTurnRejection.InvalidTurnTransition
        }
        return LiveTurnCompanionMutationResult.Rejected(reason)
    }
    if (expectedClock == null) {
        if (nextClock == null) {
            if (confirmIssued) {
                return LiveTurnCompanionMutationResult.Rejected(LiveTurnRejection.UnboundTurnClock)
            }
            return LiveTurnCompanionMutationResult.Applied(
                companion = null,
                publicState = null,
                companionChanged = false,
            )
        }
        if (nextClock.value == 0L) {
            return LiveTurnCompanionMutationResult.Rejected(LiveTurnRejection.TurnClockMismatch)
        }
        if (confirmIssued) {
            return LiveTurnCompanionMutationResult.Rejected(LiveTurnRejection.ProvisionalNotReserved)
        }
        return LiveTurnCompanionMutationResult.Applied(
            companion = LiveTurnCompanionState.Provisional(nextClock),
            publicState = null,
            companionChanged = true,
        )
    }
    val currentCompanion = when (checked) {
        is LiveTurnCompanionCheck.Valid -> checked.companion
        LiveTurnCompanionCheck.Absent ->
            return LiveTurnCompanionMutationResult.Corrupted(LiveTurnCompanionCorruption.MissingForBoundTurn)
        is LiveTurnCompanionCheck.Corrupted ->
            return LiveTurnCompanionMutationResult.Corrupted(checked.reason)
    }
    val publicChanged = hasPublicLiveTurnChange(expected, next)
    if (confirmIssued) {
        val provenPg = pg ?: return LiveTurnCompanionMutationResult.Rejected(LiveTurnRejection.MissingPgProof)
        rejectUnpublishable(provenPg, next, leaseDeadlineMs, nowMs)?.let { reason ->
            return LiveTurnCompanionMutationResult.Rejected(reason)
        }
    } else if (pg != null && pg.turnClock != expectedClock) {
        return LiveTurnCompanionMutationResult.Rejected(LiveTurnRejection.TurnClockMismatch)
    }
    return when (currentCompanion) {
        is LiveTurnCompanionState.Provisional -> {
            if (!confirmIssued) {
                LiveTurnCompanionMutationResult.Applied(
                    companion = currentCompanion,
                    publicState = null,
                    companionChanged = false,
                )
            } else {
                val issued = LiveTurnCompanionState.Issued(expectedClock, 0L)
                LiveTurnCompanionMutationResult.Applied(
                    companion = issued,
                    publicState = projectActiveState(next, issued),
                    companionChanged = true,
                )
            }
        }
        is LiveTurnCompanionState.Issued -> {
            if (!publicChanged) {
                LiveTurnCompanionMutationResult.Applied(
                    companion = currentCompanion,
                    publicState = projectActiveState(next, currentCompanion),
                    companionChanged = false,
                )
            } else if (currentCompanion.phaseSeq == LiveTurnState.MAX_ACTIVE_SEQ) {
                LiveTurnCompanionMutationResult.SequenceExhausted(currentCompanion)
            } else {
                val advanced = LiveTurnCompanionState.Issued(expectedClock, currentCompanion.phaseSeq + 1L)
                LiveTurnCompanionMutationResult.Applied(
                    companion = advanced,
                    publicState = projectActiveState(next, advanced),
                    companionChanged = true,
                )
            }
        }
    }
}

/**
 * Standalone companion-Hash confirmation primitive (`p:<k> -> i:<k>:0`) used by `settleInherited`
 * and discovery fallback (§3.2).
 *
 * Verifies companion integrity, PG issuance proof, and ownership/cancelling basis without invoking
 * `canTransitionTurnState` or rewriting raw turn JSON (so `Cancelling` confirms cleanly). If a
 * concurrent confirmer already promoted `p:<k>` to `i:<k>:s`, returns the winning `s` without
 * resetting to 0.
 */
public fun confirmLiveTurnIssued(
    pg: CommittedPgTurn,
    turn: TurnState.Active,
    leaseDeadlineMs: Long?,
    nowMs: Long,
    rawCompanion: String?,
    previousConfirmed: LiveTurnVersion? = null,
): LiveTurnCompanionMutationResult {
    val checked = validateLiveTurnCompanion(turn, rawCompanion, previousConfirmed)
    if (checked is LiveTurnCompanionCheck.Corrupted) {
        return LiveTurnCompanionMutationResult.Corrupted(checked.reason)
    }
    rejectUnpublishable(pg, turn, leaseDeadlineMs, nowMs)?.let { reason ->
        return LiveTurnCompanionMutationResult.Rejected(reason)
    }
    val currentCompanion = when (checked) {
        is LiveTurnCompanionCheck.Valid -> checked.companion
        LiveTurnCompanionCheck.Absent ->
            return LiveTurnCompanionMutationResult.Corrupted(LiveTurnCompanionCorruption.MissingForBoundTurn)
        is LiveTurnCompanionCheck.Corrupted ->
            return LiveTurnCompanionMutationResult.Corrupted(checked.reason)
    }
    return when (currentCompanion) {
        is LiveTurnCompanionState.Provisional -> {
            val issued = LiveTurnCompanionState.Issued(pg.turnClock, 0L)
            LiveTurnCompanionMutationResult.Applied(
                companion = issued,
                publicState = projectActiveState(turn, issued),
                companionChanged = true,
            )
        }
        is LiveTurnCompanionState.Issued -> {
            LiveTurnCompanionMutationResult.Applied(
                companion = currentCompanion,
                publicState = projectActiveState(turn, currentCompanion),
                companionChanged = false,
            )
        }
    }
}

/**
 * Plans the companion-Hash outcome for `signalCancel` on [current] (§3.2).
 * Parked-stop leases are rejected; repeated cancellation (`AlreadyRequested`) keeps the original
 * reason and sequence unchanged; provisional turns stay `p:<k>` without publishing; first issued
 * cancellation advances `i:<k>:s -> i:<k>:s+1` (or returns [LiveTurnCompanionMutationResult.SequenceExhausted]).
 */
public fun planLiveTurnCancel(
    current: TurnState.Active,
    reason: TurnStopReason,
    rawCompanion: String?,
): LiveTurnCompanionMutationResult {
    val checked = validateLiveTurnCompanion(current, rawCompanion)
    if (checked is LiveTurnCompanionCheck.Corrupted) {
        return LiveTurnCompanionMutationResult.Corrupted(checked.reason)
    }
    if (current.leaseId.isParkedStopLease()) {
        return LiveTurnCompanionMutationResult.Rejected(LiveTurnRejection.ParkedStopLease)
    }
    if (current.phase is TurnPhase.Cancelling) {
        val currentCompanion = (checked as? LiveTurnCompanionCheck.Valid)?.companion
        val publicState = (currentCompanion as? LiveTurnCompanionState.Issued)?.let { projectActiveState(current, it) }
        return LiveTurnCompanionMutationResult.Applied(
            companion = currentCompanion,
            publicState = publicState,
            companionChanged = false,
        )
    }
    val currentCompanion = when (checked) {
        LiveTurnCompanionCheck.Absent -> return LiveTurnCompanionMutationResult.Applied(
            companion = null,
            publicState = null,
            companionChanged = false,
        )
        is LiveTurnCompanionCheck.Corrupted ->
            return LiveTurnCompanionMutationResult.Corrupted(checked.reason)
        is LiveTurnCompanionCheck.Valid -> checked.companion
    }
    val cancelledTurn = current.copy(
        phase = TurnPhase.Cancelling(reason),
    )
    return when (currentCompanion) {
        is LiveTurnCompanionState.Provisional -> LiveTurnCompanionMutationResult.Applied(
            companion = currentCompanion,
            publicState = null,
            companionChanged = false,
        )
        is LiveTurnCompanionState.Issued -> {
            if (currentCompanion.phaseSeq == LiveTurnState.MAX_ACTIVE_SEQ) {
                LiveTurnCompanionMutationResult.SequenceExhausted(currentCompanion)
            } else {
                val advanced = LiveTurnCompanionState.Issued(
                    currentCompanion.turnClock,
                    currentCompanion.phaseSeq + 1L,
                )
                LiveTurnCompanionMutationResult.Applied(
                    companion = advanced,
                    publicState = projectActiveState(cancelledTurn, advanced),
                    companionChanged = true,
                )
            }
        }
    }
}

/**
 * Plans the companion-Hash outcome for same-turn lease inheritance (`startTurn` takeover of a
 * retained `Cancelling` turn) (§1.4, §3.2).
 * Only `Cancelling` turns may change lease on the same turn clock; provisional turns stay `p:<k>`
 * without publishing; issued takeover with a new [nextLeaseId] advances `i:<k>:s -> i:<k>:s+1`
 * (or returns [LiveTurnCompanionMutationResult.SequenceExhausted]).
 */
public fun planLiveTurnTakeover(
    retained: TurnState.Active,
    nextLeaseId: TurnLeaseId,
    rawCompanion: String?,
): LiveTurnCompanionMutationResult {
    val checked = validateLiveTurnCompanion(retained, rawCompanion)
    if (checked is LiveTurnCompanionCheck.Corrupted) {
        return LiveTurnCompanionMutationResult.Corrupted(checked.reason)
    }
    if (retained.leaseId.isParkedStopLease() || nextLeaseId.isParkedStopLease()) {
        return LiveTurnCompanionMutationResult.Rejected(LiveTurnRejection.ParkedStopLease)
    }
    if (retained.phase !is TurnPhase.Cancelling) {
        return LiveTurnCompanionMutationResult.Rejected(LiveTurnRejection.LeaseChangedWithoutCancelling)
    }
    val currentCompanion = when (checked) {
        LiveTurnCompanionCheck.Absent -> return LiveTurnCompanionMutationResult.Applied(
            companion = null,
            publicState = null,
            companionChanged = false,
        )
        is LiveTurnCompanionCheck.Corrupted ->
            return LiveTurnCompanionMutationResult.Corrupted(checked.reason)
        is LiveTurnCompanionCheck.Valid -> checked.companion
    }
    return when (currentCompanion) {
        is LiveTurnCompanionState.Provisional -> LiveTurnCompanionMutationResult.Applied(
            companion = currentCompanion,
            publicState = null,
            companionChanged = false,
        )
        is LiveTurnCompanionState.Issued -> {
            if (nextLeaseId == retained.leaseId) {
                LiveTurnCompanionMutationResult.Applied(
                    companion = currentCompanion,
                    publicState = projectActiveState(retained, currentCompanion),
                    companionChanged = false,
                )
            } else if (currentCompanion.phaseSeq == LiveTurnState.MAX_ACTIVE_SEQ) {
                LiveTurnCompanionMutationResult.SequenceExhausted(currentCompanion)
            } else {
                val advanced = LiveTurnCompanionState.Issued(
                    currentCompanion.turnClock,
                    currentCompanion.phaseSeq + 1L,
                )
                LiveTurnCompanionMutationResult.Applied(
                    companion = advanced,
                    publicState = projectActiveState(retained.copy(leaseId = nextLeaseId), advanced),
                    companionChanged = true,
                )
            }
        }
    }
}

/**
 * Companion-Hash live discovery and resolution rule over a proven [CommittedPgTurn] and atomic
 * [LiveTurnRedisObservation] (§3.1–3.5).
 *
 * Enforces proof-gated publication:
 * - Missing, malformed, mismatched, dangling, or regressed companion state fails closed as
 *   [LiveTurnResolution.Corrupted].
 * - Uncommitted `p:<k>` ahead of `pg.turnClock` yields [LiveTurnResolution.ProvisionalPending]
 *   (or [LiveTurnResolution.RefreshPgRequired] when an older handoff flag may be stale) and never
 *   publishes `Active` or fabricates `Idle(k)`.
 * - PG-committed `p:<k>` with an eligible live or cancelling turn yields
 *   [LiveTurnResolution.ConfirmIssuedRequired] so the caller runs [confirmLiveTurnIssued].
 * - Unsettled `pg.cancellingHandoffPending` without matching cancelling evidence yields
 *   [LiveTurnResolution.RecoveryRequired] and never fabricates `Idle`.
 */
public fun resolveLiveTurnFromCompanion(
    pg: CommittedPgTurn,
    observation: LiveTurnRedisObservation,
    nowMs: Long,
    previousConfirmed: LiveTurnVersion? = null,
): LiveTurnResolution {
    val liveTurn = observation.liveTurn
    val retained = observation.retainedState
    if (liveTurn == null && retained == null) {
        val absentCheck = validateLiveTurnCompanion(null, observation.rawCompanion, previousConfirmed)
        if (absentCheck is LiveTurnCompanionCheck.Corrupted) {
            return LiveTurnResolution.Corrupted(absentCheck.reason)
        }
        if (pg.cancellingHandoffPending) {
            return LiveTurnResolution.RecoveryRequired(pg.turnClock)
        }
        if (previousConfirmed != null && previousConfirmed.turnClock.value > pg.turnClock.value) {
            return LiveTurnResolution.RefreshPgRequired
        }
        return LiveTurnResolution.Resolved(LiveTurnState.Idle(pg.turnClock))
    }
    val liveCheck = liveTurn?.let { validateLiveTurnCompanion(it, observation.rawCompanion, previousConfirmed) }
    if (liveCheck is LiveTurnCompanionCheck.Corrupted) {
        return LiveTurnResolution.Corrupted(liveCheck.reason)
    }
    val retainedCheck = retained?.let { validateLiveTurnCompanion(it, observation.rawCompanion, previousConfirmed) }
    if (retainedCheck is LiveTurnCompanionCheck.Corrupted) {
        return LiveTurnResolution.Corrupted(retainedCheck.reason)
    }
    val chosen: TurnState.Active
    val effectiveDeadlineMs: Long?
    val checked: LiveTurnCompanionCheck
    when {
        liveTurn != null && liveTurn.phase is TurnPhase.Cancelling -> {
            chosen = liveTurn
            effectiveDeadlineMs = observation.liveLeaseDeadlineMs
            checked = liveCheck ?: LiveTurnCompanionCheck.Absent
        }
        retained != null && retained.phase is TurnPhase.Cancelling -> {
            chosen = retained
            effectiveDeadlineMs = null
            checked = retainedCheck ?: LiveTurnCompanionCheck.Absent
        }
        liveTurn != null -> {
            chosen = liveTurn
            effectiveDeadlineMs = observation.liveLeaseDeadlineMs
            checked = liveCheck ?: LiveTurnCompanionCheck.Absent
        }
        else -> {
            chosen = retained ?: return LiveTurnResolution.Resolved(LiveTurnState.Idle(pg.turnClock))
            effectiveDeadlineMs = null
            checked = retainedCheck ?: LiveTurnCompanionCheck.Absent
        }
    }
    val companion = when (checked) {
        LiveTurnCompanionCheck.Absent -> {
            if (pg.cancellingHandoffPending) {
                return LiveTurnResolution.RecoveryRequired(pg.turnClock)
            }
            if (previousConfirmed != null && previousConfirmed.turnClock.value > pg.turnClock.value) {
                return LiveTurnResolution.RefreshPgRequired
            }
            return LiveTurnResolution.Resolved(LiveTurnState.Idle(pg.turnClock))
        }
        is LiveTurnCompanionCheck.Corrupted -> return LiveTurnResolution.Corrupted(checked.reason)
        is LiveTurnCompanionCheck.Valid -> checked.companion
    }
    val k = companion.turnClock
    if (k.value > pg.turnClock.value) {
        return when (companion) {
            is LiveTurnCompanionState.Issued -> LiveTurnResolution.RefreshPgRequired
            is LiveTurnCompanionState.Provisional ->
                if (pg.cancellingHandoffPending) {
                    LiveTurnResolution.RefreshPgRequired
                } else {
                    LiveTurnResolution.ProvisionalPending(k)
                }
        }
    }
    if (k.value < pg.turnClock.value) {
        return when {
            pg.cancellingHandoffPending -> LiveTurnResolution.RecoveryRequired(pg.turnClock)
            pg.turnOpen -> LiveTurnResolution.FallbackRequired
            else -> LiveTurnResolution.Resolved(LiveTurnState.Idle(pg.turnClock))
        }
    }
    val cancelling = chosen.phase is TurnPhase.Cancelling
    val leaseLive = effectiveDeadlineMs != null && effectiveDeadlineMs > nowMs
    val eligible = cancelling || (pg.turnOpen && leaseLive)
    if (!eligible) {
        return if (pg.cancellingHandoffPending) {
            LiveTurnResolution.RecoveryRequired(pg.turnClock)
        } else {
            LiveTurnResolution.Resolved(LiveTurnState.Idle(pg.turnClock))
        }
    }
    if (pg.cancellingHandoffPending && !cancelling) {
        return LiveTurnResolution.RecoveryRequired(pg.turnClock)
    }
    return when (companion) {
        is LiveTurnCompanionState.Provisional -> LiveTurnResolution.ConfirmIssuedRequired(k)
        is LiveTurnCompanionState.Issued ->
            LiveTurnResolution.Resolved(projectActiveState(chosen, companion))
    }
}

/**
 * Canonical durable `source_event_id` proving that positive [turnClock] in timeline generation
 * [revertClock] committed its `Completed.Failure` settlement receipt (§3.4, §3.5).
 */
public fun liveTurnFailureReceiptId(
    revertClock: RevertClock,
    turnClock: TurnClock,
): String {
    require(turnClock.value > 0L) {
        "Turn failure receipt requires a positive turnClock, got ${turnClock.value}."
    }
    return "turn-failure:${revertClock.value}:${turnClock.value}"
}

/**
 * Evaluates whether a `Completed.Success` at ([currentRevertClock], [successCommitIndex]) strictly
 * supersedes [workBoundary] for the same turn without overflow (§3.4).
 * Missing boundaries or missing lower bounds always return `false`.
 */
public fun isTurnSuccessAfterBoundary(
    workBoundary: TurnWorkBoundary?,
    currentRevertClock: RevertClock,
    successCommitIndex: Long?,
): Boolean {
    if (workBoundary == null || successCommitIndex == null) return false
    val lowerBound = when {
        currentRevertClock == workBoundary.revertClock -> workBoundary.mainTrackIndex
        workBoundary.revertClock.value < Long.MAX_VALUE &&
            currentRevertClock.value == workBoundary.revertClock.value + 1L -> workBoundary.revertedHeadIndex
        else -> null
    } ?: return false
    return successCommitIndex > lowerBound
}

/**
 * Evaluates the locked PG pre-seal decision for `cancelling_handoff_pending` (§3.4).
 * Wrong or non-positive turn clocks are ignored; proven terminal settlement seals without handoff;
 * unsettled cancelling for the exact locked clock sets handoff pending; stale non-cancelling
 * observations never clear an existing [currentHandoffPending].
 */
public fun decidePreSealCancellingHandoff(
    lockedTurnClock: TurnClock,
    targetTurnClock: TurnClock,
    isCancelling: Boolean,
    hasMatchingFailureReceipt: Boolean,
    hasProvenSuccessWon: Boolean,
    currentHandoffPending: Boolean = false,
): PreSealHandoffDecision {
    if (targetTurnClock.value <= 0L || lockedTurnClock != targetTurnClock) {
        return PreSealHandoffDecision.IgnoreClockMismatch
    }
    if (hasMatchingFailureReceipt || hasProvenSuccessWon) {
        return PreSealHandoffDecision.SealWithoutHandoff
    }
    if (isCancelling || currentHandoffPending) {
        return PreSealHandoffDecision.SealWithHandoffPending
    }
    return PreSealHandoffDecision.SealWithoutHandoff
}

/**
 * Evaluates §3.5 step 5 recovery when PG holds `cancelling_handoff_pending = true` while Redis
 * retained state is absent (e.g. Redis AOF loss).
 * Only a confirmed `turn-failure:<revertClock>:<k>` receipt allows clearing the flag as
 * [CancellingHandoffSettlement.AlreadySettled]; empty Redis alone stays [CancellingHandoffSettlement.Unconfirmed].
 */
public fun evaluateMissingRetainedHandoffRecovery(
    pg: CommittedPgTurn,
    hasMatchingFailureReceipt: Boolean,
): CancellingHandoffSettlement = when {
    !pg.cancellingHandoffPending -> CancellingHandoffSettlement.AlreadySettled
    hasMatchingFailureReceipt -> CancellingHandoffSettlement.AlreadySettled
    else -> CancellingHandoffSettlement.Unconfirmed
}

private fun parseCanonicalNonNegativeLong(text: String): Long? {
    if (text.isEmpty()) return null
    if (text == "0") return 0L
    if (text[0] !in '1'..'9') return null
    for (index in 1 until text.length) {
        if (text[index] !in '0'..'9') return null
    }
    return text.toLongOrNull()
}

private fun parseCanonicalPositiveLong(text: String): Long? =
    parseCanonicalNonNegativeLong(text)?.takeIf { it > 0L }

private fun TurnState.Active.publicStreamRef(): TurnStream? =
    (phase as? TurnPhase.RequestLlm)?.stream

private fun projectActiveState(
    turn: TurnState.Active,
    companion: LiveTurnCompanionState.Issued,
): LiveTurnState.Active {
    val cancelling = turn.phase is TurnPhase.Cancelling
    return LiveTurnState.Active(
        turnClock = companion.turnClock,
        phaseSeq = companion.phaseSeq,
        leaseId = turn.leaseId,
        phase = turn.phase.toLiveTurnPhase(),
        streamRef = if (cancelling) null else turn.publicStreamRef(),
    )
}

private fun LiveTurnState.Active.hasSamePublicPayload(
    leaseId: TurnLeaseId,
    phase: LiveTurnPhase,
    streamRef: TurnStream?,
): Boolean = this.leaseId == leaseId && this.phase == phase && this.streamRef == streamRef

private fun rejectUnpublishable(
    pg: CommittedPgTurn,
    candidate: TurnState.Active,
    leaseDeadlineMs: Long?,
    nowMs: Long,
): LiveTurnRejection? {
    val candidateClock = candidate.turnClock ?: return LiveTurnRejection.UnboundTurnClock
    if (candidate.leaseId.isParkedStopLease()) return LiveTurnRejection.ParkedStopLease
    if (candidateClock.value == 0L || candidateClock != pg.turnClock) {
        return LiveTurnRejection.TurnClockMismatch
    }
    val cancelling = candidate.phase is TurnPhase.Cancelling
    if (!cancelling && pg.cancellingHandoffPending) return LiveTurnRejection.CancellingHandoffPending
    if (!cancelling && !pg.turnOpen) return LiveTurnRejection.TurnNotOpen
    if (!cancelling && (leaseDeadlineMs == null || leaseDeadlineMs <= nowMs)) {
        return LiveTurnRejection.LeaseExpired
    }
    return null
}

private fun projectFallbackCandidate(
    pg: CommittedPgTurn,
    candidate: TurnState.Active,
    leaseDeadlineMs: Long?,
    nowMs: Long,
): LiveTurnState.Active? {
    if (rejectUnpublishable(pg, candidate, leaseDeadlineMs, nowMs) != null) return null
    val cancelling = candidate.phase is TurnPhase.Cancelling
    return LiveTurnState.Active(
        turnClock = pg.turnClock,
        phaseSeq = 0L,
        leaseId = candidate.leaseId,
        phase = candidate.phase.toLiveTurnPhase(),
        streamRef = if (cancelling) null else (candidate.phase as? TurnPhase.RequestLlm)?.stream,
    )
}
