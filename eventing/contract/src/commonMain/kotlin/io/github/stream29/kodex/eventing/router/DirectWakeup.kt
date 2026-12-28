package io.github.stream29.kodex.eventing.router

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.eventbus.contract.DynamicEventBody
import io.github.stream29.kodex.eventbus.contract.PendingEvent
import io.github.stream29.kodex.eventbus.contract.toOccurredOrNull
import kotlin.time.Instant

public actual fun PendingEvent.emissionWakeups(listeners: List<AgentId>): List<DirectWakeup> {
    val recipients = listeners.toMutableSet()
    checkNotNull(payload).ownerAgentId?.let { recipients.add(it) }
    return directWakeups(recipients.sorted(), createdAt = occurredAt)
}

public actual fun PendingEvent.lateTerminalWakeup(listener: AgentId): DirectWakeup =
    directWakeups(listOf(listener), createdAt = null).single()

private fun PendingEvent.directWakeups(recipients: List<AgentId>, createdAt: Instant?): List<DirectWakeup> {
    if (recipients.isEmpty()) return emptyList()
    val stored = checkNotNull(payload)
    val occurred = checkNotNull(toOccurredOrNull())
    val observed by lazy(LazyThreadSafetyMode.NONE) { stored.toObservedSteerable(eventId) }
    return recipients.map { agent ->
        val id = stored.deliveryCommandId(eventId, agent)
        val owner = if (agent == stored.ownerAgentId) stored.toOwnerSteerableOrNull() else null
        val steer = TurnControl.Steer(
            commandId = id,
            targetRevertClock = (stored.body as? DynamicEventBody.AskAnswered)?.resolvedRevertClock
                ?.takeIf { agent == stored.ownerAgentId },
            events = listOf(owner ?: observed),
            sourceEventId = id,
            ownerAgentId = stored.ownerAgentId,
            occurredEvent = occurred,
        )
        DirectWakeup(agent, steer, createdAt)
    }
}
