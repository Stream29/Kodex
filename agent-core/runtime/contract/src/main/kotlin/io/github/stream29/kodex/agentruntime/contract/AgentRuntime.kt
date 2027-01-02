package io.github.stream29.kodex.agentruntime.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.CancellingHandoffSettlementReceipt
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentturn.contract.TurnLease
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId

/**
 * Narrow atomic takeover capability required by [AgentRuntime.settleRetainedCancellingHandoff].
 *
 * Unlike `TurnStore.startTurn`, implementations must never create a fresh non-cancelling
 * `TurnPhase.Running` turn, mutate `:controls`, or clear retained state when the exact target
 * retained cancelling entry is absent or changed.
 */
public fun interface RetainedCancellingTurnTakeover {
    /**
     * Atomically takes over an unexpired, unclaimed retained `TurnPhase.Cancelling` state for
     * [agentId] if and only if its retained `leaseId == expectedRetainedLeaseId` and
     * `turnClock == expectedTurnClock` (`> 0`).
     *
     * Implementations must preserve the `TurnStore.startTurn` / `acquireParkedStopLease`
     * preparation and [verifyBeforeStart] contract: prepare start invalidation fencing, invoke
     * [verifyBeforeStart] exactly once (even before a `null` miss return), call `ensureActive`,
     * recheck store open state, and pre-validate key types, `watchdog:turn_phase_seq` companion
     * integrity, and sequence exhaustion before mutating Redis state.
     *
     * On success, must preserve the retained `phase`, `turnClock`, `workBoundary`, and
     * `geminiDrainFrontier`, replace only `leaseId`, keep `p:<k>` unchanged or atomically advance
     * `i:<k>:s -> i:<k>:s+1`, revoke any sealed stream, clear pending wakeup marker, arm the
     * Watchdog deadline, and publish atomic turn and active-turn notifications.
     *
     * Returning `null` proves no matching retained cancelling state was taken over and nothing was
     * mutated. Live-lease conflicts must throw `TurnAlreadyActiveException`; pending expired-turn
     * or Watchdog claims must throw `TurnRecoveryPendingException`; invalidation must throw
     * `TurnStartInvalidatedException`; companion corruption or sequence exhaustion must fail closed
     * with `TurnCompanionCorruptedException` / `TurnLiveSequenceExhaustedException`.
     */
    public suspend fun takeOverRetainedCancellingTurn(
        agentId: AgentId,
        leaseId: TurnLeaseId,
        expectedRetainedLeaseId: TurnLeaseId,
        expectedTurnClock: TurnClock,
        verifyBeforeStart: suspend () -> Unit,
    ): TurnLease?
}

/** Structured result of cancelling-takeover-only handoff settlement via [AgentRuntime.settleRetainedCancellingHandoff]. */
public sealed interface RetainedCancellingHandoffResult {
    /**
     * Replacement [leaseId] atomically took over the exact retained cancelling turn for
     * [turnClock], confirmed companion issuance (`p:<k> -> i:<k>:0`), completed 4-branch durable
     * settlement proving `turnClock == expectedTurnClock && !cancellingHandoffPending` ([receipt]),
     * and released the Redis cancelling lease with `stopSettled = true`.
     */
    public data class Settled(
        public val turnClock: TurnClock,
        public val leaseId: TurnLeaseId,
        public val receipt: CancellingHandoffSettlementReceipt,
    ) : RetainedCancellingHandoffResult {
        init {
            require(turnClock.value > 0L) {
                "Settled cancelling handoff requires a positive turnClock, got ${turnClock.value}."
            }
            require(receipt !is CancellingHandoffSettlementReceipt.Unconfirmed && receipt.allowsStopSettledRelease) {
                "Settled cancelling handoff requires a confirmed receipt authorizing stopSettled release."
            }
        }
    }

    /**
     * Atomic takeover returned `null` because no retained cancelling state matching
     * `(expectedRetainedLeaseId, expectedTurnClock)` was present. No lease was acquired, no
     * `Running` turn was created, and no controls or history were mutated.
     */
    public data object NotMatched : RetainedCancellingHandoffResult

    /**
     * Active agent owner was absent or being removed before lease acquisition (`activeOwner == null`),
     * so no takeover was attempted and retained state remained untouched.
     */
    public data object OwnerUnavailable : RetainedCancellingHandoffResult

    /**
     * Durable handoff clearance or post-settlement release was not confirmed for [turnClock];
     * `releaseAndWake(..., stopSettled = true)` was not confirmed and any pending PG handoff
     * obligation / Redis retained state was preserved.
     */
    public data class Unconfirmed(
        public val turnClock: TurnClock?,
        public val receipt: CancellingHandoffSettlementReceipt.Unconfirmed? = null,
        public val detail: String,
    ) : RetainedCancellingHandoffResult {
        init {
            require(detail.isNotBlank()) { "Unconfirmed detail must not be blank." }
        }
    }
}

/** Execution for one Agent. Distributed observation and admission are owned by TurnStore. */
public interface AgentRuntime {
    /**
     * Acquires the execution lease and establishes the durable Turn fence before draining work.
     * Calls [onLeaseAcquired] only when this invocation owns the work and can take over wakeup
     * consumption. A wakeup is not itself an implicit Resume.
     */
    public suspend fun drainControls(onLeaseAcquired: () -> Unit = {})

    /**
     * Priority cancelling-takeover-only settlement bound to ([expectedRetainedLeaseId],
     * [expectedTurnClock]) through an explicit atomic [takeover] capability.
     *
     * Never invokes ordinary [drainControls], never creates a `Running` turn on empty takeover,
     * never advances other queued controls or new turns, and never releases Redis with
     * `stopSettled = true` until durable settlement confirms `cancellingHandoffPending == false`
     * for [expectedTurnClock].
     */
    public suspend fun settleRetainedCancellingHandoff(
        expectedRetainedLeaseId: TurnLeaseId,
        expectedTurnClock: TurnClock,
        takeover: RetainedCancellingTurnTakeover,
    ): RetainedCancellingHandoffResult
}
