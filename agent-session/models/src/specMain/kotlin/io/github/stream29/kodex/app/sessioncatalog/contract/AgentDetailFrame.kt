package io.github.stream29.kodex.app.sessioncatalog.contract

import io.github.stream29.kodex.acp.contract.AcpOptionsRevision
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnDetailSnapshot
import kotlinx.serialization.Serializable

/**
 * Personal-only A52 atomic detail frame upgrading legacy `ControlsSnapshot` on the same-version
 * 426 cutover (§4.3–§4.6, R5-U14-UNBLOCK-31).
 *
 * Wire boundary & atomicity:
 * - The first four fields ([controls], [queueVersion], [internalActiveOrReserved],
 *   [retainedOrClaimed]) MUST originate from one indivisible [TurnDetailSnapshot] capture (one
 *   Redis Lua read or one `InMemoryTurnStore` critical section):
 *   - [controls] and [queueVersion]: complete ordered FIFO control queue and its canonical
 *     non-negative monotonic version (`>= 0L`, serialized as a decimal string by `BusinessJson`);
 *   - [internalActiveOrReserved]: `true` iff any live unexpired internal turn lease or
 *     pre-publication reservation owns the Agent slot (unbound, `parked-stop:*`, provisional
 *     `p:<k>`, or issued `i:<k>:s`);
 *   - [retainedOrClaimed]: `true` iff any unreleased retained turn state (`watchdog:turn_states`)
 *     or active Watchdog recovery claim (`watchdog:claims`) still exists.
 * - [acpOptionsRevision] is a required explicit three-state [AcpOptionsRevision] (`Available`,
 *   `Unbound`, or `Unavailable`) supplied independently of Redis/TurnStore atomicity and never
 *   dependent on `TimelineHead` changes (§1.6, §4.4). It carries no default value, no nullable
 *   `Long?` fallback, and no legacy compatibility decoding.
 */
@Serializable
public data class AgentDetailFrame(
    public val controls: List<TurnControl>,
    public val queueVersion: Long,
    public val internalActiveOrReserved: Boolean,
    public val retainedOrClaimed: Boolean,
    public val acpOptionsRevision: AcpOptionsRevision,
) {
    init {
        require(queueVersion >= 0L) {
            "AgentDetailFrame.queueVersion must be non-negative, got $queueVersion."
        }
    }

    /** Projects the co-read `(queueVersion, controls)` pair back into [ControlsSnapshot]. */
    public val controlsSnapshot: ControlsSnapshot
        get() = ControlsSnapshot(version = queueVersion, commands = controls)

    /** True iff [acpOptionsRevision] is [AcpOptionsRevision.Available] (fresh confirmed bridge revision). */
    public val hasAvailableAcpOptions: Boolean
        get() = acpOptionsRevision is AcpOptionsRevision.Available

    /**
     * True iff neither live internal turn activity/reservation nor unreleased retained/claim state
     * remains (`!internalActiveOrReserved && !retainedOrClaimed`, §4.4 step 3).
     */
    public val isInternallyIdle: Boolean
        get() = !internalActiveOrReserved && !retainedOrClaimed

    /** True iff [commandId] is still present in the observed FIFO [controls]. */
    public fun containsCommand(commandId: String): Boolean =
        controls.any { it.commandId == commandId }

    /**
     * Projects the four store-atomic fields back into [TurnDetailSnapshot], dropping the
     * independent [acpOptionsRevision] so all causal settlement predicates reuse the atomic
     * [TurnDetailSnapshot] contract directly.
     */
    public fun toTurnDetailSnapshot(): TurnDetailSnapshot = TurnDetailSnapshot(
        controls = controls,
        queueVersion = queueVersion,
        internalActiveOrReserved = internalActiveOrReserved,
        retainedOrClaimed = retainedOrClaimed,
    )

    public companion object {
        /**
         * Assembles an [AgentDetailFrame] strictly from one atomic [TurnDetailSnapshot] plus an
         * explicit three-state [acpOptionsRevision] (required; never defaulted).
         */
        public fun fromTurnDetail(
            turnDetail: TurnDetailSnapshot,
            acpOptionsRevision: AcpOptionsRevision,
        ): AgentDetailFrame = AgentDetailFrame(
            controls = turnDetail.controls,
            queueVersion = turnDetail.queueVersion,
            internalActiveOrReserved = turnDetail.internalActiveOrReserved,
            retainedOrClaimed = turnDetail.retainedOrClaimed,
            acpOptionsRevision = acpOptionsRevision,
        )
    }
}

/**
 * Post-admission causal barrier anchor for one in-flight control command observed over an active
 * A52 observation round (§4.4 steps 1–5).
 *
 * - [admittedControlsVersion] is established at control admission (returned by admission or
 *   captured by a targeted post-admission atomic `readTurnDetailSnapshot` refresh); pre-admission
 *   or cached frames MUST NOT satisfy this barrier.
 * - [observationRoundToken] binds the barrier to the exact active A52 observation round; losing
 *   or rotating the observation round revokes idle-grace eligibility instead of falling back to
 *   cached Idle state.
 */
public data class AgentDetailCommandBarrier(
    public val commandId: String,
    public val admittedControlsVersion: Long,
    public val observationRoundToken: Long,
) {
    init {
        require(commandId.isNotBlank()) {
            "AgentDetailCommandBarrier.commandId must not be blank."
        }
        require(admittedControlsVersion >= 0L) {
            "AgentDetailCommandBarrier.admittedControlsVersion must be non-negative, got $admittedControlsVersion."
        }
        require(observationRoundToken >= 0L) {
            "AgentDetailCommandBarrier.observationRoundToken must be non-negative, got $observationRoundToken."
        }
    }
}

/**
 * Pure outcome of evaluating an active A52 detail stream state against [AgentDetailCommandBarrier]
 * (§4.4 steps 2–5).
 *
 * Only [EligibleForIdleGrace] permits starting or continuing the 2s idle grace timer, and idle
 * grace expiry still resolves to `Unknown` rather than command success (§4.4 step 6). Every other
 * outcome MUST cancel any active idle grace timer.
 */
public sealed interface AgentDetailBarrierDecision {
    /** True ONLY for [EligibleForIdleGrace]; every other variant MUST prevent or revoke idle grace. */
    public val mayStartOrContinueIdleGrace: Boolean

    /** Observation stream is absent or rotated away from [expectedRoundToken]; settle via recovery/Unknown. */
    public data class ObservationRoundLost(
        public val expectedRoundToken: Long,
        public val observedRoundToken: Long?,
    ) : AgentDetailBarrierDecision {
        public override val mayStartOrContinueIdleGrace: Boolean
            get() = false
    }

    /** Active round has not yet received its first atomic [AgentDetailFrame]; cached frames cannot prove idle. */
    public data class AwaitingFirstFrame(
        public val observationRoundToken: Long,
    ) : AgentDetailBarrierDecision {
        public override val mayStartOrContinueIdleGrace: Boolean
            get() = false
    }

    /** Current atomic frame predates [admittedControlsVersion] (`observedQueueVersion < admittedControlsVersion`). */
    public data class BeforeAdmissionBarrier(
        public val observedQueueVersion: Long,
        public val admittedControlsVersion: Long,
    ) : AgentDetailBarrierDecision {
        public override val mayStartOrContinueIdleGrace: Boolean
            get() = false
    }

    /** Target command is still present in the FIFO [AgentDetailFrame.controls]. */
    public data object CommandStillQueued : AgentDetailBarrierDecision {
        public override val mayStartOrContinueIdleGrace: Boolean
            get() = false
    }

    /**
     * Target command is no longer queued, but internal turn activity/reservation or unreleased
     * retained/Watchdog-claim state still holds the Agent slot (§4.4 step 3).
     */
    public data class InternallyBusy(
        public val internalActiveOrReserved: Boolean,
        public val retainedOrClaimed: Boolean,
    ) : AgentDetailBarrierDecision {
        init {
            require(internalActiveOrReserved || retainedOrClaimed) {
                "InternallyBusy requires internalActiveOrReserved or retainedOrClaimed to be true."
            }
        }

        public override val mayStartOrContinueIdleGrace: Boolean
            get() = false
    }

    /**
     * Current active round observed an atomic [AgentDetailFrame] satisfying
     * `TurnDetailSnapshot.satisfiesSettlementIdleBarrier(commandId, admittedControlsVersion)`.
     * Permits starting or continuing the 2s idle grace timer only; never proves command success.
     */
    public data class EligibleForIdleGrace(
        public val observedQueueVersion: Long,
    ) : AgentDetailBarrierDecision {
        init {
            require(observedQueueVersion >= 0L) {
                "EligibleForIdleGrace.observedQueueVersion must be non-negative, got $observedQueueVersion."
            }
        }

        public override val mayStartOrContinueIdleGrace: Boolean
            get() = true
    }
}

/**
 * Pure classification of how the independent three-state [AgentDetailFrame.acpOptionsRevision]
 * transitioned between consecutive frames in one A52 observation round (§1.6, §4.4,
 * R5-U14-UNBLOCK-31).
 *
 * Invariants:
 * - Same `bridgeId` is strictly monotonically ordered: equal `configRev` is [Unchanged], higher
 *   `configRev` is [Advanced] (refresh), and lower `configRev` is [SameBridgeRegression].
 * - Changing `bridgeId` ([BridgeReplaced]) ALWAYS triggers refresh even when `configRev` is equal
 *   or lower on the replacement bridge.
 * - [Unavailable] is NEVER treated as unbinding ([shouldClearAcpOptions] is `false`), never clears
 *   UI options, and never claims freshness ([isAcpOptionsFresh] is `false`); recovering from
 *   [Unavailable] to [AcpOptionsRevision.Available] produces [Recovered] (`shouldRefreshAcpOptions = true`)
 *   so clients refetch even if the recovered `(bridgeId, configRev)` matches the pre-outage value.
 * - ONLY confirmed [Unbound] authorizes unbinding/clearing live ACP options ([shouldClearAcpOptions] is `true`).
 */
public sealed interface AgentDetailAcpOptionsTransition {
    /** True iff the client should refresh personal ACP options snapshot independently of `TimelineHead`. */
    public val shouldRefreshAcpOptions: Boolean

    /** True ONLY for confirmed [Unbound]; [Unavailable] NEVER authorizes clearing/unbinding UI options. */
    public val shouldClearAcpOptions: Boolean

    /** True iff live ACP options are currently confirmed fresh (`Available` and non-regressed). */
    public val isAcpOptionsFresh: Boolean

    /** Confirmed absence of a personal ACP options binding (sole transition authorizing UI clear/unbind). */
    public data class Unbound(
        public val wasBound: Boolean,
    ) : AgentDetailAcpOptionsTransition {
        public override val shouldRefreshAcpOptions: Boolean
            get() = false

        public override val shouldClearAcpOptions: Boolean
            get() = true

        public override val isAcpOptionsFresh: Boolean
            get() = false
    }

    /**
     * Personal ACP options proof is currently unavailable: never unbinds, never clears UI, and
     * never claims freshness until recovery produces [Recovered] or confirmed [Unbound].
     */
    public data class Unavailable(
        public val hadPreviousAvailable: Boolean,
    ) : AgentDetailAcpOptionsTransition {
        public override val shouldRefreshAcpOptions: Boolean
            get() = false

        public override val shouldClearAcpOptions: Boolean
            get() = false

        public override val isAcpOptionsFresh: Boolean
            get() = false
    }

    /** Opening frame or transition from confirmed [AcpOptionsRevision.Unbound] into [revision]. */
    public data class InitialAvailable(
        public val revision: AcpOptionsRevision.Available,
    ) : AgentDetailAcpOptionsTransition {
        public override val shouldRefreshAcpOptions: Boolean
            get() = true

        public override val shouldClearAcpOptions: Boolean
            get() = false

        public override val isAcpOptionsFresh: Boolean
            get() = true
    }

    /** Same live bridge stayed at the exact same `(bridgeId, configRev)`. */
    public data class Unchanged(
        public val revision: AcpOptionsRevision.Available,
    ) : AgentDetailAcpOptionsTransition {
        public override val shouldRefreshAcpOptions: Boolean
            get() = false

        public override val shouldClearAcpOptions: Boolean
            get() = false

        public override val isAcpOptionsFresh: Boolean
            get() = true
    }

    /** Same live bridge advanced monotonically (`current.bridgeId == previous.bridgeId && current.configRev > previous.configRev`). */
    public data class Advanced(
        public val previous: AcpOptionsRevision.Available,
        public val current: AcpOptionsRevision.Available,
    ) : AgentDetailAcpOptionsTransition {
        init {
            require(current.isSameBridgeAdvanceFrom(previous)) {
                "Advanced requires same bridgeId with strictly increasing configRev (got $previous -> $current)."
            }
        }

        public override val shouldRefreshAcpOptions: Boolean
            get() = true

        public override val shouldClearAcpOptions: Boolean
            get() = false

        public override val isAcpOptionsFresh: Boolean
            get() = true
    }

    /**
     * Live ACP bridge identity changed (`current.bridgeId != previous.bridgeId`): ALWAYS triggers
     * refresh even if `current.configRev == previous.configRev` or `current.configRev < previous.configRev`.
     */
    public data class BridgeReplaced(
        public val previous: AcpOptionsRevision.Available,
        public val current: AcpOptionsRevision.Available,
    ) : AgentDetailAcpOptionsTransition {
        init {
            require(!current.sameBridgeAs(previous)) {
                "BridgeReplaced requires distinct bridgeIds (got $previous -> $current)."
            }
        }

        public override val shouldRefreshAcpOptions: Boolean
            get() = true

        public override val shouldClearAcpOptions: Boolean
            get() = false

        public override val isAcpOptionsFresh: Boolean
            get() = true
    }

    /**
     * Recovered from [AcpOptionsRevision.Unavailable] to [current]: ALWAYS triggers refetch even if
     * [current] equals [previousAvailable] from before the unavailability window.
     */
    public data class Recovered(
        public val previousAvailable: AcpOptionsRevision.Available?,
        public val current: AcpOptionsRevision.Available,
    ) : AgentDetailAcpOptionsTransition {
        init {
            if (previousAvailable != null) {
                require(!current.isSameBridgeRegressionFrom(previousAvailable)) {
                    "Recovered forbids same-bridge configRev regression (got $previousAvailable -> $current)."
                }
            }
        }

        public override val shouldRefreshAcpOptions: Boolean
            get() = true

        public override val shouldClearAcpOptions: Boolean
            get() = false

        public override val isAcpOptionsFresh: Boolean
            get() = true
    }

    /**
     * Same-bridge `configRev` regression (`incomingConfigRev < previousConfigRev` for the same
     * [bridgeId]), violating same-bridge ordering. Rejected by [reduceAgentDetailWireInput].
     */
    public data class SameBridgeRegression(
        public val bridgeId: String,
        public val previousConfigRev: Long,
        public val incomingConfigRev: Long,
    ) : AgentDetailAcpOptionsTransition {
        init {
            require(bridgeId.isNotBlank()) {
                "SameBridgeRegression.bridgeId must not be blank."
            }
            require(previousConfigRev > 0L && incomingConfigRev > 0L && incomingConfigRev < previousConfigRev) {
                "SameBridgeRegression requires 0 < incomingConfigRev < previousConfigRev " +
                    "(got $incomingConfigRev < $previousConfigRev for bridgeId='$bridgeId')."
            }
        }

        public override val shouldRefreshAcpOptions: Boolean
            get() = false

        public override val shouldClearAcpOptions: Boolean
            get() = false

        public override val isAcpOptionsFresh: Boolean
            get() = false
    }
}

/**
 * Pure transport-level event fed into [reduceAgentDetailWireInput] without polluting the
 * `@Serializable` [AgentDetailFrame] wire payload (§4.3, §4.4).
 */
public sealed interface AgentDetailWireInput {
    /** A decoded [AgentDetailFrame] SSE event. */
    public data class Frame(
        public val frame: AgentDetailFrame,
    ) : AgentDetailWireInput

    /** An SSE comment keepalive (`: keepalive`). Rejected before the first legal business frame. */
    public data object Keepalive : AgentDetailWireInput

    /** Clean SSE EOF. Rejected as unavailable if observed before the first legal business frame. */
    public data object EndOfStream : AgentDetailWireInput
}

/** Deterministic wire-contract violation reason on an A52 detail stream (§4.3, §4.4). */
public sealed interface AgentDetailFrameRejection {
    /** SSE keepalive arrived before the first legal [AgentDetailFrame] established readiness. */
    public data object KeepaliveBeforeFirstFrame : AgentDetailFrameRejection

    /** Stream closed with zero business frames before establishing readiness. */
    public data object ZeroFrameEofBeforeFirstFrame : AgentDetailFrameRejection

    /**
     * Incoming [AgentDetailFrame.queueVersion] regressed behind [previousVersion] within the same
     * observation round; fail closed and rotate the observation round instead of trusting stale
     * barrier versions.
     */
    public data class ControlsVersionRegression(
        public val previousVersion: Long,
        public val incomingVersion: Long,
    ) : AgentDetailFrameRejection {
        init {
            require(previousVersion >= 0L && incomingVersion >= 0L && incomingVersion < previousVersion) {
                "ControlsVersionRegression requires 0 <= incomingVersion < previousVersion " +
                    "(got $incomingVersion < $previousVersion)."
            }
        }
    }

    /**
     * Incoming [AcpOptionsRevision.Available.configRev] regressed behind [previousConfigRev] on the
     * exact same [bridgeId] within one observation round (including across an [AcpOptionsRevision.Unavailable]
     * window).
     */
    public data class AcpOptionsRevisionRegression(
        public val bridgeId: String,
        public val previousConfigRev: Long,
        public val incomingConfigRev: Long,
    ) : AgentDetailFrameRejection {
        init {
            require(bridgeId.isNotBlank()) {
                "AcpOptionsRevisionRegression.bridgeId must not be blank."
            }
            require(previousConfigRev > 0L && incomingConfigRev > 0L && incomingConfigRev < previousConfigRev) {
                "AcpOptionsRevisionRegression requires 0 < incomingConfigRev < previousConfigRev " +
                    "(got $incomingConfigRev < $previousConfigRev for bridgeId='$bridgeId')."
            }
        }
    }
}

/**
 * Pure per-round state of one personal A52 detail stream (§4.4).
 *
 * [AwaitingFirstFrame] intentionally carries no cached [AgentDetailFrame] from prior rounds so a
 * reconnecting stream can never satisfy a post-admission causal barrier with cached state.
 */
public sealed interface AgentDetailStreamState {
    public val observationRoundToken: Long
    public val isReady: Boolean
    public val currentFrame: AgentDetailFrame?
    public val lastAvailableAcpRevision: AcpOptionsRevision.Available?

    /** Stream opened for [observationRoundToken] and has not yet received its opening atomic frame. */
    public data class AwaitingFirstFrame(
        public override val observationRoundToken: Long,
    ) : AgentDetailStreamState {
        init {
            require(observationRoundToken >= 0L) {
                "AgentDetailStreamState.observationRoundToken must be non-negative, got $observationRoundToken."
            }
        }

        public override val isReady: Boolean
            get() = false

        public override val currentFrame: AgentDetailFrame?
            get() = null

        public override val lastAvailableAcpRevision: AcpOptionsRevision.Available?
            get() = null
    }

    /**
     * Stream established readiness in [observationRoundToken] with authoritative [currentFrame].
     *
     * [lastAvailableAcpRevision] preserves the last confirmed [AcpOptionsRevision.Available] across
     * [AcpOptionsRevision.Unavailable] windows (so same-bridge ordering holds on recovery and UI is
     * never cleared prematurely) and is cleared ONLY upon confirmed [AcpOptionsRevision.Unbound].
     */
    public data class Ready(
        public override val observationRoundToken: Long,
        public override val currentFrame: AgentDetailFrame,
        public override val lastAvailableAcpRevision: AcpOptionsRevision.Available? =
            currentFrame.acpOptionsRevision as? AcpOptionsRevision.Available,
    ) : AgentDetailStreamState {
        init {
            require(observationRoundToken >= 0L) {
                "AgentDetailStreamState.observationRoundToken must be non-negative, got $observationRoundToken."
            }
            when (val currentAcp = currentFrame.acpOptionsRevision) {
                is AcpOptionsRevision.Available -> require(lastAvailableAcpRevision == currentAcp) {
                    "Ready.lastAvailableAcpRevision ($lastAvailableAcpRevision) must equal " +
                        "currentFrame.acpOptionsRevision ($currentAcp)."
                }
                AcpOptionsRevision.Unbound -> require(lastAvailableAcpRevision == null) {
                    "Ready.lastAvailableAcpRevision must be null when currentFrame.acpOptionsRevision is Unbound."
                }
                AcpOptionsRevision.Unavailable -> Unit
            }
        }

        public override val isReady: Boolean
            get() = true

        /** True iff [currentFrame] currently proves fresh live ACP options (`Available`). */
        public val isAcpOptionsFresh: Boolean
            get() = currentFrame.acpOptionsRevision is AcpOptionsRevision.Available
    }
}

/** Atomic step outcome of reducing one [AgentDetailWireInput] against [AgentDetailStreamState]. */
public sealed interface AgentDetailStreamStep {
    /** Opening atomic [AgentDetailFrame] transitioned [AgentDetailStreamState.AwaitingFirstFrame] to [state]. */
    public data class ReadyEstablished(
        public val state: AgentDetailStreamState.Ready,
        public val acpTransition: AgentDetailAcpOptionsTransition,
    ) : AgentDetailStreamStep

    /** Subsequent atomic [AgentDetailFrame] updated [state] without regressing `queueVersion`. */
    public data class Updated(
        public val state: AgentDetailStreamState.Ready,
        public val controlsVersionAdvanced: Boolean,
        public val acpTransition: AgentDetailAcpOptionsTransition,
    ) : AgentDetailStreamStep

    /** Post-readiness keepalive ignored without altering [state]. */
    public data class KeepaliveIgnored(
        public val state: AgentDetailStreamState.Ready,
    ) : AgentDetailStreamStep

    /** Stream closed cleanly after readiness; caller MUST treat this observation round as lost. */
    public data class Closed(
        public val state: AgentDetailStreamState.Ready,
    ) : AgentDetailStreamStep

    /** Wire input violated A52 opening-frame or monotonic `queueVersion` invariants. */
    public data class Rejected(
        public val reason: AgentDetailFrameRejection,
    ) : AgentDetailStreamStep
}

/**
 * Constructs an [AgentDetailFrame] strictly from one atomic [TurnDetailSnapshot] plus an
 * explicit independent three-state [acpOptionsRevision] (required, no default, §4.4).
 */
public expect fun buildAgentDetailFrame(
    turnDetail: TurnDetailSnapshot,
    acpOptionsRevision: AcpOptionsRevision,
): AgentDetailFrame

/**
 * Pure classifier for independent three-state personal ACP options revision transitions between
 * [previous] (null on the opening frame of a round) and [current], with optional [lastAvailable]
 * preserved across [AcpOptionsRevision.Unavailable] windows (§1.6, §4.4, R5-U14-UNBLOCK-31).
 */
public expect fun classifyAcpOptionsTransition(
    previous: AcpOptionsRevision?,
    current: AcpOptionsRevision,
    lastAvailable: AcpOptionsRevision.Available? = previous as? AcpOptionsRevision.Available,
): AgentDetailAcpOptionsTransition

/**
 * Evaluates the §4.4 steps 2–5 post-admission causal idle precondition for [barrier] against the
 * current A52 [state] (`null` if disconnected), delegating atomically to
 * [TurnDetailSnapshot.satisfiesSettlementIdleBarrier]. Never accepts stale rounds, unready rounds,
 * pre-admission frames, queued commands, or active/reserved/retained/claimed slots.
 */
public expect fun evaluateAgentDetailSettlementBarrier(
    state: AgentDetailStreamState?,
    barrier: AgentDetailCommandBarrier,
): AgentDetailBarrierDecision

/**
 * Pure A52 wire reducer enforcing first-frame legality (no keepalive or zero-frame EOF before
 * opening atomic [AgentDetailFrame]), non-regressing `queueVersion` within one observation round,
 * same-bridge monotonic [AcpOptionsRevision.Available.configRev] ordering (including across
 * [AcpOptionsRevision.Unavailable] windows), bridge-replacement refresh even on equal `configRev`,
 * non-clearing [AcpOptionsRevision.Unavailable] with refetch on recovery, and unbind strictly on
 * confirmed [AcpOptionsRevision.Unbound] (§4.3–§4.4, R5-U14-UNBLOCK-31).
 */
public expect fun reduceAgentDetailWireInput(
    state: AgentDetailStreamState,
    input: AgentDetailWireInput,
): AgentDetailStreamStep
