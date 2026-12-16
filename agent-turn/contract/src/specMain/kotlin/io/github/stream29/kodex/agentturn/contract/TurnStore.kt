package io.github.stream29.kodex.agentturn.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AwaitId
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart

import kotlin.time.Clock

private fun unsupportedAcpAwait(): Nothing = throw UnsupportedOperationException(
    "ACP prompt scope operations require a TurnStore implementation that supports L2 ACP awaits.",
)

/** Atomic runtime lease, single FIFO, and notifications. Durable business effects live in storage. */
public interface TurnStore : AutoCloseable {
    /** Authoritative deduplication window TTL (ms) configured on this store for Relay fence validation. */
    public val deduplicationTtlMs: Long
        get() = 86_400_000L

    /** Samples authoritative store clock in epoch milliseconds (Redis `TIME` in Redis backend). */
    public suspend fun currentTimeMs(): Long = Clock.System.now().toEpochMilliseconds()

    /**
     * Atomically acquires the unique Agent slot in the running phase, with no durable turn clock
     * bound yet, registers the Watchdog deadline, and clears the pending wakeup marker.
     * @throws TurnAlreadyActiveException if the slot is owned by a live lease.
     * @throws TurnRecoveryPendingException if an unprocessed expired turn or active Watchdog claim holds recovery.
     */
    public suspend fun startTurn(agentId: AgentId, leaseId: TurnLeaseId): TurnLease

    /**
     * Extends the exact active lease and its Watchdog deadline, without changing its state.
     * @throws TurnInvalidException if the lease no longer owns the slot.
     */
    public suspend fun heartbeatTurn(agentId: AgentId, leaseId: TurnLeaseId): TurnLease

    /**
     * Releases the exact lease and disarms Watchdog only if the FIFO is empty. With queued work
     * returns `false` and keeps the lease. An enqueue after release is responsible for its wakeup.
     * @throws TurnInvalidException if the lease no longer owns the slot.
     * @throws TurnCancellingException if Stop already won; use [releaseAndWake] for cleanup.
     */
    public suspend fun finishTurnIfIdle(agentId: AgentId, leaseId: TurnLeaseId): Boolean

    /**
     * Releases the exact lease and returns the phase observed atomically before release.
     * When cancelling, [stopSettled] must be `true` (proving the same lease's durable Stop error
     * has already been committed); otherwise throws [TurnCancellingException] without releasing or
     * disarming so Watchdog preserves Stop recovery. Never pops leading `FailTurn` commands.
     * If work remains queued, re-arms Watchdog and requests a coalesced wakeup; otherwise disarms
     * Watchdog. An unexpected worker loss instead lets the lease expire.
     * @throws TurnInvalidException if the lease no longer owns the slot.
     * @throws TurnCancellingException if the lease is cancelling and [stopSettled] is `false`.
     */
    public suspend fun releaseAndWake(
        agentId: AgentId,
        leaseId: TurnLeaseId,
        stopSettled: Boolean = false,
    ): TurnReleasePhase

    /**
     * Compare-and-set of the complete live state, including lease identity, without extending the
     * lease's TTL. The lease ID must be unchanged. The durable turn clock may bind once, from null
     * to the value returned by storage's `beginTurn`; it may not be cleared or replaced. A changed
     * state, cancellation, or loss of the lease returns `false` without writing. Cancellation may
     * only be set by [signalCancel]; a worker losing the lease must stop accepting callbacks.
     */
    public suspend fun transitionTurnState(
        agentId: AgentId,
        expected: TurnState.Active,
        next: TurnState.Active,
    ): Boolean

    public suspend fun getTurnState(agentId: AgentId): TurnState

    /** Returns a single observation of the live leases, optionally intersected with [agentIds]. */
    public suspend fun listActiveAgents(agentIds: Collection<AgentId>? = null): Set<AgentId>

    /** Subscribe before reading current state; publish idle on release/eviction and refetch on reconnect. */
    public fun subscribeTurnState(agentId: AgentId): Flow<TurnState>

    /**
     * Atomically changes the observed lease to cancelling. Null represents an idle observation:
     * never cancel a newly acquired lease. Does not mutate the FIFO, renew the lease, or wake work.
     * This operation and [dequeueHead] share the same ordering: if cancellation wins, no new
     * command can be removed; a command already removed is not requeued.
     */
    public suspend fun signalCancel(agentId: AgentId, expectedLeaseId: TurnLeaseId?): StopResult

    /** Verify RequestLlm state, FIFO version and previous seal, then advance promptSeq and open the scope. */
    public suspend fun openAcpPromptScope(
        agentId: AgentId,
        expectedState: TurnState.Active,
        expectedControlsVersion: Long,
        invocationId: String,
        attachmentGeneration: Long,
        epoch: RevertClock,
    ): AcpPromptScope? = unsupportedAcpAwait()

    public suspend fun inspectCurrentAcpPromptScope(agentId: AgentId): Pair<AcpPromptScope, AcpScopeStatus>? =
        unsupportedAcpAwait()

    /** Wake queue observers whenever the wait becomes live, even if the FIFO version did not change. */
    public suspend fun armOrResumeAcpWait(
        agentId: AgentId,
        scope: AcpPromptScope,
        awaitId: AwaitId,
        ticket: AcpWaitTicket,
        remainingActiveMs: Long,
    ): AcpWaitArmResult = unsupportedAcpAwait()

    /** Renew only the exact live ticket; never revive a paused or revoked attachment. */
    public suspend fun heartbeatAcpWait(
        agentId: AgentId,
        scope: AcpPromptScope,
        awaitId: AwaitId,
        ticket: AcpWaitTicket,
        remainingActiveMs: Long,
    ): AcpWaitHeartbeatResult = unsupportedAcpAwait()

    /** Pause the exact attachment before handoff or disconnect unless it already won. */
    public suspend fun pauseAcpWait(
        agentId: AgentId,
        scope: AcpPromptScope,
        awaitId: AwaitId,
        ticket: AcpWaitTicket,
    ): AcpWaitPauseResult = unsupportedAcpAwait()

    /** Revoke a matching wait without disturbing a winner, sealed or otherwise. */
    public suspend fun revokeAcpWait(
        agentId: AgentId,
        scope: AcpPromptScope,
        awaitId: AwaitId,
        expectedAttachVersion: Long? = null,
        expectedAttachSeq: Long? = null,
    ): AcpWaitRevokeResult = unsupportedAcpAwait()

    /** Admit new deliveries only for the active, non-cancelling scope and an unexpired live wait. */
    public suspend fun enqueueAcpAwaitControl(
        agentId: AgentId,
        control: TurnControl.AcpAwaitEvent,
        deduplicationScope: ControlDeduplicationScope = ControlDeduplicationScope.System,
        notAfterMs: Long? = null,
    ): AcpControlAdmission = unsupportedAcpAwait()

    public suspend fun inspectControlsAndAcpScope(
        agentId: AgentId,
        scope: AcpPromptScope,
    ): AcpPreemptionInspection = unsupportedAcpAwait()

    /** Recheck skipped waits alongside candidate liveness: resume does not change the FIFO version. */
    public suspend fun tryClaimAcpAwaitWinner(
        agentId: AgentId,
        scope: AcpPromptScope,
        expectedControlsVersion: Long,
        candidateIndex: Int,
        candidateRawToken: String,
        candidateAwaitId: AwaitId,
        candidateCommandId: String,
        skippedPrecedingAwaitIds: Set<AwaitId> = emptySet(),
    ): AcpWinnerClaimResult = unsupportedAcpAwait()

    /** Recheck lease, Stop and winner identity without requiring the winner to be live again. */
    public suspend fun checkAcpWinnerStillValid(
        agentId: AgentId,
        scope: AcpPromptScope,
        winnerAwaitId: AwaitId,
    ): Boolean = unsupportedAcpAwait()

    /** Single atomic decision for normal sealing, stale-scope recovery and explicit termination. */
    public suspend fun arbitrateAcpPromptScope(
        agentId: AgentId,
        mode: AcpScopeArbitrationMode,
    ): AcpScopeArbitrationResult = unsupportedAcpAwait()

    /** After durable closure, remove matching tickets and unsealed queue items only. */
    public suspend fun pruneClosedAcpWaits(
        agentId: AgentId,
        closedWaits: Collection<AcpClosableWait>,
    ): Int = unsupportedAcpAwait()

    /** Acknowledge matching items, including sealed winners, after durable Revert, FailTurn or Stop. */
    public suspend fun ackTerminatedAcpControls(
        agentId: AgentId,
        leaseId: TurnLeaseId,
        terminatedAwaitIds: Set<AwaitId>,
    ): Int = unsupportedAcpAwait()

    /**
     * In one atomic operation, check/record the fingerprint ([canonicalIdentity]) in a bounded TTL
     * deduplication window scoped by [deduplicationScope], append new work, increment the FIFO
     * version, publish the mutation, and request an Agent-coalesced wakeup/arm Watchdog if idle
     * and no expired turn recovery is pending.
     * When [notAfterMs] is supplied and the command was not already admitted, rejects packets whose
     * store clock exceeds [notAfterMs] with [ControlAdmission.WindowExpired] without mutating state.
     */
    public suspend fun enqueueControl(
        agentId: AgentId,
        control: TurnControl,
        deduplicationScope: ControlDeduplicationScope = ControlDeduplicationScope.Client,
        notAfterMs: Long? = null,
    ): ControlAdmission

    /**
     * Read-only probe checking whether [commandId] currently has an active admission deduplication
     * marker under [deduplicationScope] (or legacy unscoped fallback). Used after [notAfterMs]
     * expires to establish positive proof of non-admission.
     */
    public suspend fun hasAdmissionRecord(
        agentId: AgentId,
        deduplicationScope: ControlDeduplicationScope,
        commandId: String,
    ): Boolean = false

    /**
     * Takes a candidate observation under the exact active lease. This does not reserve or remove
     * the command. Null means no eligible candidate; lease loss or cancellation are distinct.
     * @throws TurnInvalidException if the lease no longer owns the slot.
     * @throws TurnCancellingException if the lease is cancelling.
     */
    public suspend fun claimHead(
        agentId: AgentId,
        leaseId: TurnLeaseId,
        selection: ControlSelection = ControlSelection.Head,
    ): ControlClaim?

    /**
     * Under the exact live, non-cancelling lease, atomically checks the FIFO version and the
     * selected command ID, removes that command, increments the version, and notifies observers.
     * A changed version or candidate returns `false`; reload the snapshot before retrying.
     * Only a successful removal permits execution. A crash before removal leaves work queued;
     * a crash after removal may leave the effect unknown and does not permit replay.
     * @throws TurnInvalidException if the lease no longer owns the slot.
     * @throws TurnCancellingException if the lease is cancelling.
     */
    public suspend fun dequeueHead(agentId: AgentId, leaseId: TurnLeaseId, claim: ControlClaim): Boolean

    /**
     * Non-destructively peeks the eligible FIFO entry under [leaseId], preserving its exact raw
     * wire representation for conditional ACK via [ackControl] and isolating permanently corrupted
     * entries as [QueuedControlEntry.Corrupted].
     *
     * When [allowCancellingForFailTurn] is `true`, a cancelling lease may still inspect the head
     * entry to consume or ACK an existing [TurnControl.FailTurn].
     */
    public suspend fun peekHeadEntry(
        agentId: AgentId,
        leaseId: TurnLeaseId,
        selection: ControlSelection = ControlSelection.Head,
        allowCancellingForFailTurn: Boolean = false,
    ): PeekedControlEntry? = claimHead(agentId, leaseId, selection)?.let { claim ->
        PeekedControlEntry(
            entry = QueuedControlEntry.Valid(claim.rawToken, claim.index, claim.control, claim.sealedScope),
            version = claim.version,
            selection = claim.selection,
        )
    }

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

    /**
     * Non-destructive verification of a validated head [TurnControl.FailTurn] under [leaseId]
     * (active or cancelling). Does not pop the element and does not mutate the lease phase;
     * callers commit durable error storage first and then remove the exact head via [ackControl].
     *
     * @throws TurnInvalidException if the lease no longer owns the slot.
     */
    public suspend fun dequeueFailTurn(agentId: AgentId, leaseId: TurnLeaseId, claim: ControlClaim): Boolean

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

    /** Live only, no initial or reconnect replay. Subscribe before submitting a control. */
    public fun subscribeTurnErrors(agentId: AgentId): Flow<TurnError>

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
    public suspend fun clearPendingWakeup(agentId: AgentId) {}

    /**
     * Atomically reserve up to [limit] due Watchdog entries by changing the claim ID and moving
     * their deadline to a short recovery TTL. Recheck expiry in that same operation: never evict
     * a live or renewed lease. Evict expired leases and notify idle, retaining their state in the
     * claim so recovery can distinguish explicit Stop and emit the evicted turn's stopped edge.
     * An abandoned claim becomes eligible again when its recovery TTL expires.
     */
    public suspend fun claimExpiredWatchdog(limit: Int = 64): List<WatchdogEntry>

    /**
     * Under this exact unexpired claim and with no active lease, atomically request a coalesced
     * wakeup for queued work. [recovery] may be a `Resume`, `ClearPending`, or `FailTurn`, appended
     * after existing FIFO entries under [ControlDeduplicationScope.System] deduplication and
     * versioning rules. After an explicit Stop:
     * - If [recovery] is non-null, only a `FailTurn` or `ClearPending` recovery is permitted.
     * - If [recovery] is null (the Stop was already durably settled), atomically pops consecutive
     *   leading `FailTurn` commands before checking whether remaining work requires a wakeup.
     * Returns `false` when recovery is disallowed, there is no work to wake, the claim is stale,
     * or a new lease exists.
     */
    public suspend fun wakeWatchdogWorkIfClaimed(
        entry: WatchdogEntry,
        recovery: TurnControl? = null,
    ): Boolean

    /**
     * Under this exact unexpired claim and with no active lease, disarm Watchdog if the queue is
     * empty. Do not mutate the FIFO or its version. New admission of work for an idle Agent must
     * supersede a claim rather than losing wakeups.
     */
    public suspend fun removeWatchdogIfClaimed(entry: WatchdogEntry): Boolean

    /**
     * For a missing Agent, under this exact unexpired claim and with no active lease,
     * atomically discard queued work and disarm Watchdog. Notify observers if the FIFO changed.
     * Do not wake work or clear bounded deduplication markers. A stale claim changes nothing.
     */
    public suspend fun discardWatchdogWorkIfClaimed(entry: WatchdogEntry): Boolean

    public override fun close()
}
