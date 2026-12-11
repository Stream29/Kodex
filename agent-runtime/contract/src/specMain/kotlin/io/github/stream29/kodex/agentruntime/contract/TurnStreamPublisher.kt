package io.github.stream29.kodex.agentruntime.contract

import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentturn.contract.TurnStream

/** The runtime owns each stream's offsets; publication and storage of frames belong to the consumer. */
public fun interface TurnStreamPublisher {
    public suspend fun publish(agentId: AgentId, stream: TurnStream, offset: Long, event: AgentStreamEvent)
}
