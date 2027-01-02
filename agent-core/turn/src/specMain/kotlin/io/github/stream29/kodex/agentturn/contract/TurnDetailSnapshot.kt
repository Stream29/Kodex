package io.github.stream29.kodex.agentturn.contract

import kotlinx.serialization.Serializable

/**
 * Single-Agent atomic snapshot of the four store-authoritative A52 detail facts captured in one
 * indivisible store operation (one Redis Lua script or one `InMemoryTurnStore` critical section,
 * §4.4).
 *
 * Carries strictly the four store-side atomic fields; cross-store `acpOptionsRevision` is excluded
 * here and combined independently by Cloud from personal ACP observation:
 * - [controls] and [queueVersion]: the complete FIFO control queue and its canonical non-negative
 *   monotonic version (`>= 0L`, reusing [TurnControl] and [ControlsSnapshot] from `ControlQueue.kt`);
 * - [internalActiveOrReserved]: `true` iff any live, unexpired internal turn lease or
 *   pre-publication reservation owns the Agent slot, including unbound leases (`turnClock == null`),
 *   parked-stop mutual-exclusion leases ([TurnLeaseId.isParkedStopLease]), provisional `p:<k>`
 *   clock reservations before PG confirmation, and issued `i:<k>:s` live leases — never narrowed
 *   to publicly visible [LiveTurnState.Active];
 * - [retainedOrClaimed]: `true` iff any unreleased retained turn state (`watchdog:turn_states`) or
 *   active Watchdog recovery claim (`watchdog:claims`) still exists for the Agent.
 */
@Serializable
public data class TurnDetailSnapshot(
    public val controls: List<TurnControl>,
    public val queueVersion: Long,
    public val internalActiveOrReserved: Boolean,
    public val retainedOrClaimed: Boolean,
) {
    init {
        require(queueVersion >= 0L) {
            "TurnDetailSnapshot.queueVersion must be non-negative, got $queueVersion."
        }
    }

    /** Projects the co-read `(queueVersion, controls)` pair back into [ControlsSnapshot]. */
    public val controlsSnapshot: ControlsSnapshot
        get() = ControlsSnapshot(version = queueVersion, commands = controls)

    /** True iff [commandId] is still present in the observed FIFO [controls]. */
    public fun containsCommand(commandId: String): Boolean =
        controls.any { it.commandId == commandId }

    /**
     * True iff neither live internal turn activity/reservation nor unreleased retained/claim state
     * remains (`!internalActiveOrReserved && !retainedOrClaimed`, §4.4 step 3).
     */
    public val isInternallyIdle: Boolean
        get() = !internalActiveOrReserved && !retainedOrClaimed

    /**
     * Evaluates the §4.4 steps 2–3 post-admission causal idle precondition for [commandId] against
     * [admittedControlsVersion]: requires `queueVersion >= admittedControlsVersion`, [commandId]
     * absent from [controls], and `!internalActiveOrReserved && !retainedOrClaimed`.
     */
    public fun satisfiesSettlementIdleBarrier(
        commandId: String,
        admittedControlsVersion: Long,
    ): Boolean {
        require(commandId.isNotBlank()) {
            "TurnDetailSnapshot.satisfiesSettlementIdleBarrier requires non-blank commandId."
        }
        require(admittedControlsVersion >= 0L) {
            "admittedControlsVersion must be non-negative, got $admittedControlsVersion."
        }
        return queueVersion >= admittedControlsVersion &&
            !containsCommand(commandId) &&
            isInternallyIdle
    }

    public companion object {
        /**
         * Constructs a [TurnDetailSnapshot] from an atomically co-read [ControlsSnapshot] and the
         * co-read [internalActiveOrReserved] and [retainedOrClaimed] flags.
         */
        public fun fromControlsSnapshot(
            controlsSnapshot: ControlsSnapshot,
            internalActiveOrReserved: Boolean,
            retainedOrClaimed: Boolean,
        ): TurnDetailSnapshot = TurnDetailSnapshot(
            controls = controlsSnapshot.commands,
            queueVersion = controlsSnapshot.version,
            internalActiveOrReserved = internalActiveOrReserved,
            retainedOrClaimed = retainedOrClaimed,
        )
    }
}
