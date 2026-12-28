package io.github.stream29.kodex.frontend.component.session.contract

import io.github.stream29.kodex.frontend.component.agent.contract.AgentTurnObservations
import io.github.stream29.kodex.rpc.models.StreamingContentFrame
import io.github.stream29.kodex.rpc.models.StreamingCursor
import kotlinx.coroutines.flow.Flow

/**
 * The transport adapter owns Head, TurnState and ControlsSnapshot for one Agent.
 * The frontend's live error feed is independent of their readiness and recovery.
 * Neither reconnect nor closing a subscription
 * replays a command, requires a resident session, or stops backend execution.
 * Session catalog and ACP options remain independent of this kernel.
 */
public interface AgentSessionSubscriptions : AgentTurnObservations {
    /**
     * One ordered subscription attempt at the next unapplied offset of a single
     * `(revertClock, turnClock, flowId)`. Head/TurnState reconciliation belongs to the
     * binding, not to each renderer; an unrelated Head append is not a stream reset.
     */
    public fun observeStreamingContent(cursor: StreamingCursor): Flow<StreamingContentFrame>
}
