package io.github.stream29.kodex.agentruntime.contract

import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStream
import io.github.stream29.kodex.agentturn.contract.TurnStreamRenewalResult
import io.github.stream29.kodex.agentturn.contract.TurnStreamSealResult

/** Outcome of publishing an event or retrying a frozen batch. */
public sealed interface TurnStreamPublishResult {
    /** No new delta for this event, or no pending batch for an explicit retry. */
    public data object NoDelta : TurnStreamPublishResult

    /** New delta frames were appended; [nextOffset] is the confirmed next frame offset. */
    public data class Appended(public val nextOffset: ULong) : TurnStreamPublishResult

    /** Exact duplicate batch was already retained at [nextOffset]; idempotent no-op. */
    public data class DuplicateIdempotent(public val nextOffset: ULong) : TurnStreamPublishResult

    /** Writer closed or fenced by lease, turn phase or flow; caller must abort ownership. */
    public data object FencedRejected : TurnStreamPublishResult

    /** Authoritative check confirmed the stream key is missing (no longer retained). */
    public data object StreamNotRetained : TurnStreamPublishResult

    /** Offset gap, non-empty tail missing retained frame, pre-append rejection, or conflicting retained frame contents. */
    public data class GapOrConflict(public val reason: String) : TurnStreamPublishResult

    /** Transport failure with unknown outcome; sink keeps the frozen batch and start offset for retry. */
    public data class UnknownTransportFailure(public val cause: Throwable) : TurnStreamPublishResult
}

/**
 * Transient failure while initializing the preview log, before acquiring a writer.
 * The caller must revalidate execution ownership before continuing without a preview.
 * This signal says nothing about an append outcome or whether the log header was created.
 */
public class TurnStreamInitializationUnavailable(cause: Throwable) : Exception(cause)

public fun interface TurnStreamSink {
    /**
     * Initializes a fresh segment bound to [agentId] and [leaseId]. The returned writer's
     * [TurnStreamWriter.stream] is the supplied [stream]. Never reuse a flow ID, even on failure.
     *
     * @throws IllegalStateException if storage rejects a duplicate flow ID.
     * @throws TurnStreamInitializationUnavailable if preview initialization transiently fails.
     */
    public suspend fun openStream(agentId: AgentId, leaseId: TurnLeaseId, stream: TurnStream): TurnStreamWriter
}

/**
 * One segment's projection and confirmed offset. Serialize all operations except [renew].
 * After [close] or [TurnStreamPublishResult.FencedRejected], both publication and retry return
 * [TurnStreamPublishResult.FencedRejected], renewal returns [TurnStreamRenewalResult.Unconfirmed]
 * and closing never wakes readers again. After [TurnStreamPublishResult.StreamNotRetained] or
 * [abandonMissing], publication and retry return [TurnStreamPublishResult.StreamNotRetained] and
 * renewal stops sending remote requests and returns [TurnStreamRenewalResult.StreamMissing].
 */
public interface TurnStreamWriter {
    public val stream: TurnStream

    /**
     * Positive renewal cadence in milliseconds derived from this writer's effective log retention,
     * or null when callers should fall back to the turn lease renewal interval.
     */
    public val renewalIntervalMs: Long?
        get() = null

    /**
     * Retries any frozen batch before projecting [event]. [TurnStreamPublishResult.NoDelta]
     * concerns only this event: an equal-length TextReplace in the same slot can produce it
     * even after the previous batch was confirmed on retry.
     */
    public suspend fun publish(event: AgentStreamEvent): TurnStreamPublishResult

    /** Resends only the frozen batch at its original offset; returns NoDelta only if none exists. */
    public suspend fun retryPending(): TurnStreamPublishResult

    /** Renews only this segment, independently of publication and retirement. */
    public suspend fun renew(): TurnStreamRenewalResult

    /**
     * Called under the writer's serialization lock when renewal confirms the log key is missing:
     * stops further publication and renewal and releases any frozen batch or unsent tail.
     */
    public fun abandonMissing() {}

    /**
     * Settles any frozen batch and buffered unsent tail at its original offset, then atomically
     * transitions this segment from writable to sealed read-only at `(commitIndex, sealedThrough)`
     * while verifying [expectedState] and [nextState].
     */
    public suspend fun seal(
        expectedState: TurnState.Active,
        nextState: TurnState.Active,
        commitIndex: Long,
        sealedThrough: Long,
    ): TurnStreamSealResult = TurnStreamSealResult.Rejected("unsupported")

    /** Idempotently retires this writer. */
    public suspend fun close()
}

/**
 * Explicit runtime callbacks invoked at durable commit and lease termination points without
 * decorating [io.github.stream29.kodex.agentturn.contract.TurnStore] or reverse-querying storage.
 */
public interface TurnNotificationCallbacks {
    public fun onCommitsCommitted(
        agentId: AgentId,
        leaseId: TurnLeaseId,
        revertClock: RevertClock,
        commitIndex: Long,
        commits: List<AgentCommit>,
    ) {}

    public fun onAskUserCreated(
        agentId: AgentId,
        leaseId: TurnLeaseId,
        revertClock: RevertClock,
        askId: AskId,
    ) {}

    public fun onTurnFailed(
        agentId: AgentId,
        leaseId: TurnLeaseId,
        revertClock: RevertClock,
        error: TurnError,
    ) {}

    public fun onTurnReverted(
        agentId: AgentId,
        leaseId: TurnLeaseId,
    ) {}

    public fun onTurnCompleted(
        agentId: AgentId,
        leaseId: TurnLeaseId,
    ) {}

    public fun onTurnTerminated(
        agentId: AgentId,
        leaseId: TurnLeaseId,
    ) {}
}
