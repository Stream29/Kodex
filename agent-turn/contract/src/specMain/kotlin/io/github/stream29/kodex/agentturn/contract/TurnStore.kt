package io.github.stream29.kodex.agentturn.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * Pure-Redis (and in-memory parity) runtime store for exclusive Turn leases, persistent
 * per-Agent control channels, atomic wakeup delivery, active-lease observation, and Watchdog
 * lease reconciliation.
 */
public interface TurnStore : AutoCloseable {
    /**
     * Atomically claims the unique active Turn slot for [agentId] with [turnId] and registers
     * the initial Watchdog lease deadline.
     *
     * @throws TurnAlreadyActiveException if another Turn is already active for [agentId].
     */
    public suspend fun startTurn(
        agentId: AgentId,
        turnId: String,
    ): TurnLease

    /**
     * Extends the Watchdog lease deadline for the active Turn owning [turnId].
     *
     * @throws TurnInvalidException if [turnId] no longer owns the active Turn.
     */
    public suspend fun heartbeatTurn(
        agentId: AgentId,
        turnId: String,
    ): TurnLease

    /** Returns the current [TurnLeaseState] for [agentId], or `null` if idle. */
    public suspend fun getTurnState(agentId: AgentId): TurnLeaseState?

    /** Returns the set of [AgentId]s that currently have an active Turn lease. */
    public suspend fun listActiveAgentIds(): Set<AgentId>

    /**
     * Subscribes to [TurnLeaseState] changes for [agentId], emitting the current state (`null` when idle)
     * immediately and subsequent transitions as they occur.
     */
    public fun subscribeTurnState(agentId: AgentId): Flow<TurnLeaseState?>

    /**
     * Subscribes to the set of [AgentId]s holding an active Turn lease (including `cancelling` leases,
     * excluding queued-only Watchdog members). Uses subscribe-before-read and retains the last valid
     * snapshot across transient read failures.
     */
    public fun subscribeActiveTurnAgents(): Flow<Set<AgentId>>

    /**
     * Atomically validates and appends [control] to [agentId]'s persistent control queue
     * (idempotent by [TurnControl.commandId]), publishes `controls_events`, and arms the Watchdog
     * and ensures a wakeup is queued when idle. Returns the exact raw JSON string in the queue.
     */
    public suspend fun enqueueControl(
        agentId: AgentId,
        control: TurnControl,
    ): String

    /** Clears the queued wakeup marker before inspecting the lease and queues for a received wakeup. */
    public suspend fun clearPendingWakeup(agentId: AgentId) {}

    /** Admits a pending command or reports a conflicting identity. Check durable results before and after admission. */
    public suspend fun submitControl(agentId: AgentId, control: TurnControl): ControlAdmission {
        val admitted = TurnControlJson.decodeFromString(TurnControl.serializer(), enqueueControl(agentId, control))
        return if (admitted.canonicalIdentity() == control.canonicalIdentity()) {
            ControlAdmission.Accepted
        } else {
            ControlAdmission.PayloadConflict
        }
    }

    public fun observeControls(agentId: AgentId): Flow<ControlQueueSnapshot> =
        subscribeControls(agentId).map { queue -> ControlQueueSnapshot(queue.map { it.control }) }

    public suspend fun peekHead(agentId: AgentId): TurnControlEnvelope? = peekControl(agentId)

    /** Checks ownership and reads the head without removing it. Cancelling leases cannot claim new work. */
    public suspend fun claimHead(agentId: AgentId, leaseId: TurnLeaseId): TurnControlEnvelope?

    /** Checks ownership and reads only the contiguous Steer prefix. */
    public suspend fun claimLeadingSteers(agentId: AgentId, leaseId: TurnLeaseId): List<TurnControlEnvelope>

    /** Acknowledges the exact head after durable settlement, including while the owner is cancelling. */
    public suspend fun ackHead(agentId: AgentId, leaseId: TurnLeaseId, commandId: String): Boolean

    /**
     * A null [expectedLeaseId] represents an idle observation. A changed lease is never cancelled.
     * With [StopInputPolicy.CancelQueuedUserInputs], already queued user-only inputs move to the
     * Stop settlement list. Later input stays in FIFO.
     */
    public suspend fun stop(
        agentId: AgentId,
        expectedLeaseId: TurnLeaseId?,
        inputPolicy: StopInputPolicy = StopInputPolicy.Preserve,
    ): StopResult

    /** Oldest Stop-scoped input awaiting durable settlement, accessible to current and recovery owners. */
    public suspend fun peekStoppedInput(agentId: AgentId, leaseId: TurnLeaseId): TurnControlEnvelope?

    /** Remove a Stop-scoped input only after checking its durable result or recording cancellation. */
    public suspend fun ackStoppedInput(agentId: AgentId, leaseId: TurnLeaseId, commandId: String): Boolean

    /** Leaves the lease in place if either queue has work. Enqueue after release publishes its own wakeup. */
    public suspend fun releaseIfIdle(agentId: AgentId, leaseId: TurnLeaseId): TurnReleaseResult

    /** Releases the exact lease, also when cancelling, and atomically wakes outstanding work. */
    public suspend fun releaseAndWake(agentId: AgentId, leaseId: TurnLeaseId): TurnReleaseResult

    /**
     * Atomically appends [control] to [agentId]'s control queue ONLY if no active Turn exists
     * (idempotent by [TurnControl.commandId]), arming Watchdog and ensuring a wakeup is queued.
     * Returns `true` if enqueued (or already present by `commandId`), `false` if a Turn is active.
     */
    public suspend fun enqueueControlIfIdle(
        agentId: AgentId,
        control: TurnControl,
    ): Boolean

    /**
     * Atomically records a non-FIFO schedule trigger receipt [receiptKey] (outside `:controls` so
     * `consumeSteer` and `revert` never interact with it) and enqueues [control] if [receiptKey]
     * was not already recorded, ensuring a wakeup is queued when idle. Returns `true` if newly recorded and enqueued,
     * `false` if [receiptKey] was already recorded.
     */
    public suspend fun enqueueScheduleTriggerIfNotRecorded(
        agentId: AgentId,
        receiptKey: String,
        control: TurnControl.Steer,
    ): Boolean {
        enqueueControl(agentId, control)
        return true
    }

    /** Removes a previously recorded schedule trigger receipt after conditional PG settlement. */
    public suspend fun clearScheduleTriggerReceipt(
        agentId: AgentId,
        receiptKey: String,
    ) {}

    /**
     * Marks an active Turn as `cancelling = true`. When [expectedTurnId] is non-null, verifies
     * atomically that the active lease owns [expectedTurnId].
     * Returns `true` if a transition from `cancelling = false` to `true` occurred, `false` otherwise.
     */
    public suspend fun signalCancel(
        agentId: AgentId,
        expectedTurnId: String? = null,
    ): Boolean

    /**
     * Atomically releases the active Turn owned by [turnId] and updates its Watchdog entry.
     *
     * When [force] is `false`:
     * - fails with [TurnCancellingException] if the lease is marked `cancelling == true`
     * - fails with [TurnHasPendingControlsException] if any control commands remain queued
     *
     * When [force] is `true`:
     * - releases the lease even if `cancelling == true` or controls remain queued
     * - if controls remain queued, atomically re-arms the Watchdog ZSET score and emits a wakeup
     *
     * @throws TurnInvalidException if [turnId] does not own the active Turn.
     * @throws TurnCancellingException if [force] is `false` and the lease is cancelling.
     * @throws TurnHasPendingControlsException if [force] is `false` and the control queue is non-empty.
     */
    public suspend fun finishTurn(
        agentId: AgentId,
        turnId: String,
        force: Boolean = false,
    )

    /**
     * Releases a normally completed [turnId] and atomically wakes queued controls for a new Turn.
     * Like non-forced [finishTurn], rejects a Stop that already marked this lease as cancelling.
     */
    public suspend fun finishTurnAndWake(agentId: AgentId, turnId: String)

    /**
     * Releases [turnId] and makes its Watchdog entry immediately claimable, even without controls.
     * The Watchdog decides from durable state whether to resume; this operation queues no command.
     *
     * @throws TurnInvalidException if [turnId] does not own the active Turn.
     * @throws TurnCancellingException if an explicit Stop already marked the lease as cancelling.
     */
    public suspend fun releaseTurnForRecovery(agentId: AgentId, turnId: String)

    /** Returns the head (oldest) control command without removing it, or `null` if empty. */
    public suspend fun peekControl(agentId: AgentId): TurnControlEnvelope?

    /** Returns a non-destructive FIFO snapshot of all queued control commands. */
    public suspend fun listControls(agentId: AgentId): List<TurnControlEnvelope>

    /** Projects all pending [TurnControl.Steer] events from [listControls] in FIFO order. */
    public suspend fun listPendingSteers(agentId: AgentId): List<AgentCommit.Steerable> =
        listControls(agentId).flatMap { envelope ->
            (envelope.control as? TurnControl.Steer)?.events.orEmpty()
        }

    /**
     * Subscribes to mutations of [agentId]'s control queue, emitting the current FIFO snapshot
     * immediately and updated snapshots on every queue mutation.
     */
    public fun subscribeControls(agentId: AgentId): Flow<List<TurnControlEnvelope>>

    /** Subscribes to FIFO pending [TurnControl.Steer] events projected from [subscribeControls]. */
    public fun subscribePendingSteers(agentId: AgentId): Flow<List<AgentCommit.Steerable>> =
        subscribeControls(agentId).map { controls ->
            controls.flatMap { envelope ->
                (envelope.control as? TurnControl.Steer)?.events.orEmpty()
            }
        }

    /**
     * Atomically pops the head of [agentId]'s control queue ONLY if its raw JSON equals [expectedRaw].
     * Returns `true` if popped, `false` otherwise.
     */
    public suspend fun ackControlHead(
        agentId: AgentId,
        expectedRaw: String,
    ): Boolean

    /**
     * Atomically removes the first queued control item whose raw JSON equals [targetRaw].
     * Returns `true` if removed, `false` otherwise.
     */
    public suspend fun removeControlMatching(
        agentId: AgentId,
        targetRaw: String,
    ): Boolean

    /**
     * Atomically removes one occurrence of each raw item in [targetsRaw] and publishes a single
     * queue-change notification if any item was removed. Returns the total count removed.
     */
    public suspend fun removeControlsBatch(
        agentId: AgentId,
        targetsRaw: List<String>,
    ): Int

    /**
     * Atomically drops queued control commands with `targetEpoch != null && targetEpoch <= maxEpoch`
     * using lossless decimal comparison, preserving null-epoch and newer-epoch commands.
     * Returns the dropped commands in FIFO order.
     */
    public suspend fun pruneControls(
        agentId: AgentId,
        maxEpoch: Long,
    ): List<TurnControlEnvelope>

    /** Atomically drains and returns all queued control commands for [agentId] in FIFO order. */
    public suspend fun clearControls(agentId: AgentId): List<TurnControlEnvelope>

    /** Reports whether [agentId]'s control queue currently contains at least one command. */
    public suspend fun hasPendingControls(agentId: AgentId): Boolean

    /**
     * Atomically claims up to [limit] expired Watchdog entries, extends their score to `now + claimTtl`,
     * evicts their dead Turn keys, and publishes idle & active-lease updates. Expired cancelling
     * leases with no queued controls are removed without a recovery claim.
     */
    public suspend fun claimExpiredWatchdog(limit: Int = 64): List<WatchdogEntry>

    /**
     * Atomically wakes an idle Agent with work under this exact Watchdog claim. With no
     * [recovery], neither queue is changed. An interrupted-inference marker is appended after
     * existing work, unless Stop settlement or a Resume for the same epoch already covers it.
     */
    public suspend fun wakeWatchdogWorkIfClaimed(
        entry: WatchdogEntry,
        recovery: TurnControl.Resume? = null,
    ): Boolean

    /**
     * Atomically removes [entry] from the Watchdog set ONLY if no active Turn exists for
     * [WatchdogEntry.agentId], both work queues are empty, AND its current score
     * still equals [WatchdogEntry.expectedDeadlineMs] under the same claim identity.
     */
    public suspend fun removeWatchdogIfClaimed(entry: WatchdogEntry): Boolean

    /**
     * For a missing or terminal Agent, atomically discards queued controls and pending Stop
     * settlements and disarms Watchdog. A live Turn or a changed Watchdog claim leaves state
     * untouched and returns `false`. Does not publish a wakeup or delete durable receipts.
     */
    public suspend fun discardWatchdogWorkIfClaimed(entry: WatchdogEntry): Boolean

    /**
     * Discards queued work for a terminal Agent without waiting for a Watchdog claim.
     * Preserves receipts and leaves any active Turn and its work untouched.
     */
    public suspend fun discardTerminalWorkIfIdle(agentId: AgentId)

    /**
     * Atomically deletes all TurnStore state (lease, controls, watchdog entry) for a deleted Agent
     * and publishes idle / active-lease updates.
     */
    public suspend fun deleteAgentState(agentId: AgentId)

    public override fun close()
}
