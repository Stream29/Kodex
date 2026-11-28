package io.github.stream29.kodex.agentturn.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * Pure-Redis (and in-memory parity) runtime store for exclusive Turn leases, TurnState CAS
 * transitions, replayable streaming buffers, persistent per-Agent control channels, cross-instance
 * command replies, and Watchdog lease reconciliation.
 */
public interface TurnStore : AutoCloseable {
    /**
     * Atomically claims the unique active Turn slot for [agentId] with [initialState] and registers
     * the initial Watchdog lease deadline.
     *
     * @throws TurnAlreadyActiveException if another Turn is already active for [agentId].
     */
    public suspend fun startTurn(
        agentId: AgentId,
        turnId: String,
        initialState: TurnState,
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

    /** Returns the current [TurnState] for [agentId], or [TurnState.NotActive] if idle. */
    public suspend fun getTurnState(agentId: AgentId): TurnState

    /**
     * Verifies that [turnId] still owns the active Turn for [agentId] and returns its current [TurnState].
     *
     * @throws TurnInvalidException if [turnId] no longer owns the active Turn.
     */
    public suspend fun checkTurn(
        agentId: AgentId,
        turnId: String,
    ): TurnState

    /** Returns the set of [AgentId]s that currently have an active Turn. */
    public suspend fun listActiveAgentIds(): Set<AgentId>

    /**
     * Atomically transitions the active Turn owned by [turnId] to [nextState], optionally checking
     * that the current `stateKind` equals [expectedKind] (when non-null and non-empty).
     *
     * @throws TurnInvalidException if [turnId] does not own the active Turn.
     * @throws TurnCancellingException if the Turn is already in a Cancelling state.
     * @throws TurnSteeredException if [expectedKind] failed because the Turn is in `RequestLlm.Steered`.
     * @throws TurnStateMismatchException if [expectedKind] does not match the current state kind.
     */
    public suspend fun transitionTurnState(
        agentId: AgentId,
        turnId: String,
        expectedKind: String?,
        nextState: TurnState,
    )

    /**
     * Atomically opens a new replayable display stream bound to ([epoch], [latestIndex], [streamingType])
     * while in `RequestLlm.Streaming`, invalidating any previous stream and returning an opaque `flowId`.
     *
     * @throws TurnInvalidException if [turnId] does not own the active Turn.
     * @throws TurnCancellingException if the Turn is in a Cancelling state.
     * @throws TurnSteeredException if the Turn is in `RequestLlm.Steered`.
     * @throws TurnStateMismatchException if the Turn is not in `RequestLlm.Streaming`.
     */
    public suspend fun openStreaming(
        agentId: AgentId,
        turnId: String,
        epoch: Long,
        latestIndex: Int,
        streamingType: TurnStreamingType,
    ): String

    /**
     * Appends [chunk] to the active stream identified by [flowId] if [turnId] still owns the
     * matching `RequestLlm.Streaming` state. Empty chunks are a no-op.
     *
     * @throws TurnInvalidException if [turnId] does not own the active Turn.
     * @throws TurnCancellingException if the Turn is in a Cancelling state.
     * @throws TurnSteeredException if the Turn is in `RequestLlm.Steered`.
     * @throws TurnNotLatestException if [flowId] is not the active streaming flow.
     */
    public suspend fun appendStreamChunk(
        agentId: AgentId,
        turnId: String,
        flowId: String,
        chunk: String,
    )

    /**
     * Subscribes to [TurnState] changes for [agentId], emitting the current state immediately and
     * subsequent transitions as they occur.
     */
    public fun subscribeTurnState(agentId: AgentId): Flow<TurnState>

    /**
     * Replays all existing chunks of [flowId] from the beginning and streams newly appended chunks
     * until [flowId] is no longer active or the collector cancels.
     */
    public fun subscribeStreamChunks(
        agentId: AgentId,
        flowId: String,
    ): Flow<String>

    /**
     * Atomically appends [control] to [agentId]'s persistent control queue, notifies subscribers,
     * and applies [interruptMode] to any active Turn. Returns the exact raw JSON string pushed.
     */
    public suspend fun enqueueControl(
        agentId: AgentId,
        control: TurnControl,
        interruptMode: TurnControlInterruptMode = TurnControlInterruptMode.None,
    ): String

    /**
     * Atomically appends [control] to [agentId]'s control queue ONLY if no active Turn exists.
     * Returns `true` if enqueued, `false` if a Turn is currently active.
     */
    public suspend fun enqueueControlIfIdle(
        agentId: AgentId,
        control: TurnControl,
    ): Boolean

    /**
     * Directly transitions an active Turn into its corresponding Cancelling state without queueing
     * a control command. Returns `true` if a state transition occurred, `false` if idle or already cancelling.
     */
    public suspend fun signalCancel(agentId: AgentId): Boolean

    /**
     * Atomically releases the active Turn owned by [turnId] and removes its Watchdog entry.
     * When [force] is `false`, fails with [TurnHasPendingControlsException] if any control commands
     * remain queued.
     *
     * @throws TurnInvalidException if [turnId] does not own the active Turn.
     * @throws TurnHasPendingControlsException if [force] is `false` and the control queue is non-empty.
     */
    public suspend fun finishTurn(
        agentId: AgentId,
        turnId: String,
        force: Boolean = false,
    )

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
     * Atomically drops queued control commands with `targetEpoch != null && targetEpoch <= maxEpoch`,
     * preserving null-epoch and newer-epoch commands. Returns the dropped commands in FIFO order.
     */
    public suspend fun pruneControls(
        agentId: AgentId,
        maxEpoch: Long,
    ): List<TurnControlEnvelope>

    /** Atomically drains and returns all queued control commands for [agentId] in FIFO order. */
    public suspend fun clearControls(agentId: AgentId): List<TurnControlEnvelope>

    /** Reports whether [agentId]'s control queue currently contains at least one command. */
    public suspend fun hasPendingControls(agentId: AgentId): Boolean

    /** Stores a short-TTL [reply] for [commandId] and wakes any concurrent waiters. */
    public suspend fun publishCommandReply(
        commandId: String,
        reply: TurnControlReply,
    )

    /**
     * Awaits the [TurnControlReply] for [commandId] up to [timeoutMs] milliseconds, returning
     * immediately if the reply was already published or `null` if the timeout elapses.
     */
    public suspend fun awaitCommandReply(
        commandId: String,
        timeoutMs: Long,
    ): TurnControlReply?

    /**
     * Atomically claims up to [limit] expired Watchdog entries, extends their score to `now + claimTtl`,
     * evicts their dead Turn keys (and active streams), and publishes [TurnState.NotActive].
     */
    public suspend fun claimExpiredWatchdog(limit: Int = 64): List<WatchdogEntry>

    /**
     * Atomically removes [entry] from the Watchdog set ONLY if no active Turn exists for
     * [WatchdogEntry.agentId] AND its current score still equals [WatchdogEntry.expectedDeadlineMs].
     */
    public suspend fun removeWatchdogIfClaimed(entry: WatchdogEntry): Boolean

    public override fun close()
}
