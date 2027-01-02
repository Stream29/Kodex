package io.github.stream29.kodex.agentturn.contract

import io.github.stream29.kodex.agentstorage.contract.TurnClock

/**
 * Shared namespace suffix for the Redis companion Hash (`<prefix>:watchdog:turn_phase_seq`) storing
 * canonical `"p:<turnClock>"` or `"i:<turnClock>:<phaseSeq>"` keyed by the existing Watchdog member
 * without modifying raw `{agent}:turn` or `watchdog:turn_states` JSON (§3.1).
 */
public const val WatchdogTurnPhaseSeqKeySuffix: String = "watchdog:turn_phase_seq"

/**
 * Typed companion-Hash transition instructions derived strictly from `(expected, next, confirmIssued)`
 * for atomic execution by Redis Lua (`LUA_TRANSITION_TURN`, `LUA_SEAL_TURN_STREAM`) and
 * `InMemoryTurnStore` (§3.1–3.2).
 *
 * [publicChanged] is always computed via [hasPublicLiveTurnChange] for bound same-clock transitions
 * and forced `false` for unbound or initial provisional (`null -> k`) reservations; callers never
 * supply ad-hoc booleans.
 */
public data class TurnStateTransitionSpec(
    public val expectedTurnClock: TurnClock?,
    public val nextTurnClock: TurnClock?,
    public val publicChanged: Boolean,
    public val confirmIssued: Boolean,
    /** True iff this CAS reserves a fresh positive turn clock (`null -> p:<k>`) without publishing `L`. */
    public val reservesProvisional: Boolean,
) {
    init {
        if (reservesProvisional) {
            require(expectedTurnClock == null && nextTurnClock != null && nextTurnClock.value > 0L) {
                "reservesProvisional requires expectedTurnClock == null and nextTurnClock > 0."
            }
            require(!confirmIssued) {
                "confirmIssued cannot be combined with initial provisional reservation (null -> k)."
            }
            require(!publicChanged) {
                "Initial provisional reservation (null -> k) never marks publicChanged."
            }
        }
        if (confirmIssued) {
            require(expectedTurnClock != null && expectedTurnClock.value > 0L && expectedTurnClock == nextTurnClock) {
                "confirmIssued requires an already-reserved matching positive turnClock."
            }
        }
        if (expectedTurnClock != null) {
            require(expectedTurnClock.value > 0L && nextTurnClock == expectedTurnClock) {
                "Bound expectedTurnClock ($expectedTurnClock) must be positive and match nextTurnClock ($nextTurnClock)."
            }
        } else if (!reservesProvisional) {
            require(nextTurnClock == null && !publicChanged && !confirmIssued) {
                "Unbound non-reserving transition requires nextTurnClock == null, publicChanged == false, confirmIssued == false."
            }
        }
    }
}

/** Result of deriving a [TurnStateTransitionSpec] from `(expected, next, confirmIssued)` before store CAS. */
public sealed interface TurnStateTransitionSpecResult {
    public data class Valid(public val spec: TurnStateTransitionSpec) : TurnStateTransitionSpecResult
    public data class Rejected(public val reason: LiveTurnRejection) : TurnStateTransitionSpecResult
}

/**
 * Authoritative outcome of [TurnStore.transitionTurnStateWithCompanion] (§3.1–3.2).
 *
 * Stores must pre-validate key types, companion integrity, and sequence exhaustion before mutating
 * core turn state so non-[Applied] results never leave partial Redis writes.
 */
public sealed interface TurnStateTransitionResult {
    /**
     * Raw CAS matched and committed atomically with `watchdog:turn_phase_seq`.
     *
     * - [companion] is `null` for unbound turns, [LiveTurnCompanionState.Provisional] before
     *   confirmation, and [LiveTurnCompanionState.Issued] once confirmed.
     * - [liveState] is non-null iff [companion] is [LiveTurnCompanionState.Issued].
     * - [companionChanged] is `true` iff `watchdog:turn_phase_seq` was written (`null -> p:k`,
     *   `p:k -> i:k:0`, or `i:k:s -> i:k:s+1`).
     */
    public data class Applied(
        public val companion: LiveTurnCompanionState?,
        public val liveState: LiveTurnState.Active?,
        public val companionChanged: Boolean,
    ) : TurnStateTransitionResult {
        init {
            if (liveState != null) {
                require(companion is LiveTurnCompanionState.Issued) {
                    "Applied liveState requires an Issued companion, got $companion."
                }
                require(liveState.turnClock == companion.turnClock && liveState.phaseSeq == companion.phaseSeq) {
                    "Applied liveState version ${liveState.version} must match companion ${companion.version}."
                }
            } else {
                require(companion !is LiveTurnCompanionState.Issued) {
                    "Applied Issued companion $companion must provide a projected LiveTurnState.Active."
                }
            }
        }
    }

    /** Live turn was missing, expired, or its raw bytes did not match `expected`; nothing was mutated. */
    public data object CasMismatch : TurnStateTransitionResult

    /** Transition violated [canTransitionTurnState], parked-stop, or confirmation rules; nothing was mutated. */
    public data class Rejected(public val reason: LiveTurnRejection) : TurnStateTransitionResult

    /** Issued sequence reached [LiveTurnState.MAX_ACTIVE_SEQ] on a public change; nothing was mutated. */
    public data class SequenceExhausted(public val current: LiveTurnCompanionState.Issued) : TurnStateTransitionResult

    /** Companion integrity or key-type violation; fail closed to §3.5 recovery without mutating storage. */
    public data class Corrupted(public val reason: LiveTurnCompanionCorruption) : TurnStateTransitionResult
}

/**
 * Authoritative outcome of standalone [TurnStore.confirmLiveTurnIssued] (`p:<k> -> i:<k>:0`) (§3.2).
 *
 * Never rewrites raw `{agent}:turn` or `watchdog:turn_states` JSON and never rejects bound
 * `Cancelling` turns via `canTransitionTurnState`.
 */
public sealed interface LiveTurnConfirmResult {
    /** Atomically promoted `p:<k> -> i:<k>:0` in `watchdog:turn_phase_seq` and published live notification. */
    public data class Confirmed(
        public val companion: LiveTurnCompanionState.Issued,
        public val liveState: LiveTurnState.Active,
    ) : LiveTurnConfirmResult {
        init {
            require(companion.phaseSeq == 0L) {
                "Confirmed initial issuance must have phaseSeq == 0, got ${companion.phaseSeq}."
            }
            require(liveState.turnClock == companion.turnClock && liveState.phaseSeq == companion.phaseSeq) {
                "Confirmed liveState version ${liveState.version} must match companion ${companion.version}."
            }
        }
    }

    /**
     * A concurrent confirmer had already promoted turn `k`; returns the winning `i:<k>:s` without
     * resetting to `0` or mutating storage.
     */
    public data class AlreadyIssued(
        public val companion: LiveTurnCompanionState.Issued,
        public val liveState: LiveTurnState.Active,
    ) : LiveTurnConfirmResult {
        init {
            require(liveState.turnClock == companion.turnClock && liveState.phaseSeq == companion.phaseSeq) {
                "AlreadyIssued liveState version ${liveState.version} must match companion ${companion.version}."
            }
        }
    }

    /** Neither live turn nor retained state exists and companion is cleanly absent; nothing was mutated. */
    public data object NotFound : LiveTurnConfirmResult

    /** Turn/retained state existed with valid companion integrity, but PG/lease rules rejected confirmation. */
    public data class Rejected(public val reason: LiveTurnRejection) : LiveTurnConfirmResult

    /** Companion integrity or key-type violation; fail closed to §3.5 recovery without mutating storage. */
    public data class Corrupted(public val reason: LiveTurnCompanionCorruption) : LiveTurnConfirmResult
}

/**
 * Single-agent atomic snapshot returned by [TurnStore.inspectLiveTurnObservation] (§3.1–3.2, §3.5).
 *
 * Pairs [observation] (live turn, lease deadline, retained state, raw companion entry, active claim)
 * with the store's authoritative server clock [observedAtMs] sampled in the same atomic read and the
 * fail-closed [companionCheck] result (including [LiveTurnCompanionCorruption.KeyTypeMismatch] when
 * prevalidation detects an invalid Redis key type).
 */
public data class LiveTurnObservationSnapshot(
    public val observation: LiveTurnRedisObservation,
    public val observedAtMs: Long,
    public val companionCheck: LiveTurnCompanionCheck,
)

/**
 * Derives the typed [TurnStateTransitionSpec] for `(expected, next, confirmIssued)` using
 * [canTransitionTurnState] and [hasPublicLiveTurnChange] (§3.2).
 */
public expect fun prepareTurnStateTransitionSpec(
    expected: TurnState.Active,
    next: TurnState.Active,
    confirmIssued: Boolean = false,
): TurnStateTransitionSpecResult

/**
 * Projects an internal [TurnState.Active] coupled with its proven [LiveTurnCompanionState.Issued]
 * companion into the closed public [LiveTurnState.Active] (§1.4, §3.1–3.2).
 */
public expect fun TurnState.Active.toLiveTurnActive(
    companion: LiveTurnCompanionState.Issued,
): LiveTurnState.Active

/**
 * Validates companion integrity across both `liveTurn` and `retainedState` of an atomic
 * [LiveTurnRedisObservation] using [validateLiveTurnCompanion], failing closed on any missing,
 * malformed, unexpected, mismatched, or regressed companion entry (§3.2).
 */
public expect fun checkLiveTurnObservationCompanion(
    observation: LiveTurnRedisObservation,
    previousConfirmed: LiveTurnVersion? = null,
): LiveTurnCompanionCheck

/**
 * Pure standalone confirmation decision over an atomic [LiveTurnRedisObservation] and proven [pg]
 * (§3.2). Shared by `InMemoryTurnStore` and `RedisTurnStore` so live vs retained `Cancelling`
 * selection, `expectedLeaseId` verification, corruption fail-closed priority, and concurrent-winner
 * preservation (`Confirmed` vs `AlreadyIssued`) obey one single source of truth.
 */
public expect fun planLiveTurnConfirmation(
    observation: LiveTurnRedisObservation,
    pg: CommittedPgTurn,
    nowMs: Long,
    expectedLeaseId: TurnLeaseId? = null,
    previousConfirmed: LiveTurnVersion? = null,
): LiveTurnConfirmResult

/**
 * Resolves a [LiveTurnObservationSnapshot] against a proven [CommittedPgTurn], preserving any
 * store-level [LiveTurnCompanionCheck.Corrupted] (such as [LiveTurnCompanionCorruption.KeyTypeMismatch])
 * before delegating to [resolveLiveTurnFromCompanion] (§3.2, §3.5).
 */
public expect fun LiveTurnObservationSnapshot.resolveWith(
    pg: CommittedPgTurn,
    previousConfirmed: LiveTurnVersion? = null,
): LiveTurnResolution
