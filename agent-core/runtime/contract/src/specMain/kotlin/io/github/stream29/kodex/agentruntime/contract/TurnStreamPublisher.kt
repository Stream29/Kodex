package io.github.stream29.kodex.agentruntime.contract

import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnStream

/** Consumer of typed provider stream events; frame projection and offset storage belong to the consumer. */
public fun interface TurnStreamPublisher {
    public suspend fun publish(agentId: AgentId, stream: TurnStream, event: AgentStreamEvent)
}

/** Explicit outcome of publishing one provider event to a [TurnStreamSink]. */
public sealed interface TurnStreamPublishResult {
    /** Event produced no visible delta (no remote write performed). */
    public data object NoDelta : TurnStreamPublishResult

    /** New delta frames were appended; [nextOffset] is the confirmed next frame offset. */
    public data class Appended(public val nextOffset: ULong) : TurnStreamPublishResult

    /** Exact duplicate batch was already retained at [nextOffset]; idempotent no-op. */
    public data class DuplicateIdempotent(public val nextOffset: ULong) : TurnStreamPublishResult

    /** Lease lost/expired, turn cancelling, or active flow switched; caller must abort ownership. */
    public data object FencedRejected : TurnStreamPublishResult

    /** Stream log evicted, offset gap, or conflicting retained frame contents. */
    public data class GapOrConflict(public val reason: String) : TurnStreamPublishResult

    /** Transport failure with unknown outcome; sink keeps the frozen batch and start offset for retry. */
    public data class UnknownTransportFailure(public val cause: Throwable) : TurnStreamPublishResult
}

/**
 * Explicit lifecycle sink for a Turn's active display stream, replacing implicit TurnStore decoration.
 */
public interface TurnStreamSink : TurnStreamPublisher {
    public suspend fun openStream(agentId: AgentId, leaseId: TurnLeaseId, stream: TurnStream)

    public suspend fun publish(
        agentId: AgentId,
        leaseId: TurnLeaseId,
        stream: TurnStream,
        event: AgentStreamEvent,
    ): TurnStreamPublishResult

    public suspend fun renewStream(agentId: AgentId, leaseId: TurnLeaseId, stream: TurnStream): Boolean

    public suspend fun closeStream(agentId: AgentId, leaseId: TurnLeaseId)

    override suspend fun publish(agentId: AgentId, stream: TurnStream, event: AgentStreamEvent) {
        error("TurnStreamSink requires lease-fenced publish(agentId, leaseId, stream, event).")
    }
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
        entry: AskUserEntry,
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
