package io.github.stream29.kodex.eventbus.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart

/** Cursor and frame types belong to the transport, not the durable ledger. */
public interface TurnOutputStream<Cursor, Delta, Frame, Receipt> {
    public suspend fun append(agentId: AgentId, leaseId: TurnLeaseId, cursor: Cursor, delta: Delta): Receipt
    public fun follow(agentId: AgentId, cursor: Cursor): Flow<Frame>
}

public interface TimelineHeadBus {
    public suspend fun publishHead(agentId: AgentId, head: TimelineHead)
    public fun subscribeHead(agentId: AgentId): Flow<TimelineHead>

    /**
     * Wake a durable reader even when no Head has been published. Remote stores signal after
     * subscription confirmation and on every reconnect, including an unchanged cached Head.
     */
    public fun headInvalidations(agentId: AgentId): Flow<Unit> =
        subscribeHead(agentId).map { Unit }.onStart { emit(Unit) }
}
