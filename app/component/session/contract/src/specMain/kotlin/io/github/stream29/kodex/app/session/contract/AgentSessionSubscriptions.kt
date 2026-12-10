package io.github.stream29.kodex.app.session.contract

import io.github.stream29.kodex.app.agent.contract.AgentTurnObservations
import io.github.stream29.kodex.rpc.models.StreamingContentFrame
import io.github.stream29.kodex.rpc.models.StreamingCursor
import kotlinx.coroutines.flow.Flow

/**
 * The five v0.15 kernel subscriptions for one Agent address.
 *
 * The transport adapter owns the binding and feeds one atomic Head, TurnState, and
 * ControlsSnapshot to the Agent's children. TurnErrors is live-only and must be
 * connected before admissions. Neither reconnect nor closing a subscription
 * replays a command, requires a resident session, or stops backend execution.
 * Session catalog and ACP options remain independent of this kernel.
 */
public interface AgentSessionSubscriptions : AgentTurnObservations {
    /**
     * One ordered subscription attempt at the next unapplied offset of a single
     * `(epoch, turnClock, flowId)`. Head/TurnState reconciliation belongs to the
     * binding, not to each renderer; an unrelated Head append is not a stream reset.
     */
    public fun observeStreamingContent(cursor: StreamingCursor): Flow<StreamingContentFrame>
}
