package io.github.stream29.kodex.agentturn.core

import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.identity.UserContext

/**
 * Physical existence and active-owner resolution for one claimed Watchdog Agent.
 * Distinguishes physical deletion from a deleting/unavailable owner so Watchdog never discards
 * queued controls or disarms while the physical Agent row still exists (§3).
 */
public sealed interface WatchdogOwnerResolution {
    /** Physical Agent row exists and has an active, non-deleting owner. */
    public data class Active(public val owner: UserContext) : WatchdogOwnerResolution

    /**
     * Physical Agent row still exists, while its owner or tenant is deleting or unavailable.
     * Watchdog MUST NOT discard queued controls or disarm this entry.
     */
    public data object OwnerUnavailable : WatchdogOwnerResolution

    /** Physical Agent row is authoritatively confirmed deleted. */
    public data object PhysicallyDeleted : WatchdogOwnerResolution
}

/**
 * Authoritative disposition of one claimed Watchdog entry after verifying run-generation
 * continuity, cancellation / durable cancellation-debt triage, exact clock ownership, and any
 * required durable sealing or §7 ACP lost-owner failure transaction.
 *
 * Watchdog never constructs synthetic `TurnControl.Resume(reason = ResumeReason.Recovery)`.
 */
public sealed interface WatchdogClaimDisposition {
    /**
     * Keep the Watchdog claim unreleased (fail-closed): continuity is unproven, cancellation or
     * ownership-loss ambiguity is unresolved, an invariant violation occurred, or durable
     * settlement is unproven. Watchdog must not wake, disarm, discard, or clean `acp:call`.
     */
    public data class Blocked(public val reason: String) : WatchdogClaimDisposition

    /**
     * Release the claim and emit a wakeup without synthesizing any `TurnControl.Resume`.
     * Used for expired `Cancelling` takeover, unissued expired leases handing back to fresh,
     * confirmed lost-owner turns sealed to `Interrupted`, and already-open/interrupted/immediate/
     * unpaused-resuming states.
     *
     * [cleanAcpCallLeaseId] is non-null only after proving the expired lease is sealed or unissued.
     */
    public data class WakeWithoutResume(
        public val cleanAcpCallLeaseId: TurnLeaseId? = null,
    ) : WatchdogClaimDisposition

    /**
     * Durable state is `Parked` with no empty-queue work (after proving any expired turn is sealed
     * or unissued). Wake only if queued controls exist; otherwise disarm the Watchdog claim.
     *
     * [cleanAcpCallLeaseId] is non-null only after proving the expired lease is sealed or unissued.
     */
    public data class WakeIfQueuedOrDisarm(
        public val cleanAcpCallLeaseId: TurnLeaseId? = null,
    ) : WatchdogClaimDisposition

    /**
     * Primary-DB verification confirmed the physical Agent row was deleted. Clean any matching
     * `acp:call` pin for the expired lease and discard queued work.
     */
    public data class DiscardPhysicallyDeleted(
        public val cleanAcpCallLeaseId: TurnLeaseId? = null,
    ) : WatchdogClaimDisposition
}

/**
 * Background reconciler for expired Turn leases and Watchdog claims (RL33 §3 branch 3 & §7).
 * Never synthesizes `TurnControl.Resume(reason = ResumeReason.Recovery)`.
 */
public interface TurnWatchdog {
    /**
     * Claims up to [limit] due Watchdog entries when admission and run-generation continuity are
     * proven, triages `Cancelling` before locking, reconciles exact lost-owner claims, cleans
     * `acp:call` only after proving closure or non-issuance, and releases/disarms claims without
     * synthesizing `TurnControl.Resume`.
     *
     * @return Number of claimed entries reconciled (woken, disarmed, or physically discarded).
     */
    public suspend fun reconcileExpired(limit: Int = 64): Int

    /**
     * Periodically executes [reconcileExpired] every [intervalMs] milliseconds until cancelled.
     */
    public suspend fun runLoop(intervalMs: Long = 1_000L)
}
