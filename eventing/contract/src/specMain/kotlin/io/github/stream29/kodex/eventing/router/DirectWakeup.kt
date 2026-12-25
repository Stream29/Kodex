package io.github.stream29.kodex.eventing.router

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.eventbus.contract.PendingEvent
import kotlin.time.Instant

/** A command for one recipient, optionally timestamped at the source. */
public data class DirectWakeup(
    public val agentId: AgentId,
    public val command: TurnControl,
    public val createdAt: Instant? = null,
)

/** Route this frozen occurrence once per owner or pre-emission listener, in ascending agent order. */
public expect fun PendingEvent.emissionWakeups(listeners: List<AgentId>): List<DirectWakeup>

/** Only the newly registered terminal listener needs a wakeup; leave its creation time unset. */
public expect fun PendingEvent.lateTerminalWakeup(listener: AgentId): DirectWakeup
