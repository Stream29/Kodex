package io.github.stream29.kodex.eventbus.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentturn.contract.TurnControl
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

public val DefaultOccurredEventRetention: Duration = 24.hours
public const val PendingEventsChannel: String = "pending_events"

public data class PendingEvent(
    public val eventId: String,
    public val listeners: List<AgentId> = emptyList(),
    public val payload: DynamicEventRecordPayload? = null,
    public val deadline: Instant? = null,
) {
    init {
        require(eventId.isNotBlank())
        require((payload == null) == (deadline == null))
        require(payload == null || listeners.isEmpty())
        require(listeners.distinct().size == listeners.size)
    }
}

/** One write transaction. Listener registration and occurrence serialize on the same event row. */
public interface EventLedger {
    public fun read(eventId: String): PendingEvent?

    /** Return an existing occurred event immediately; otherwise add the agent once and return null. */
    public fun listen(eventId: String, agentId: AgentId): PendingEvent?

    public fun unlisten(eventId: String, agentId: AgentId)

    /** First occurrence stores the result for 24 hours, clears and wakes listeners, and calls pg_notify. */
    public fun emit(eventId: String, payload: DynamicEventRecordPayload, now: Instant): Boolean

    /** Reset the completion event when the next turn starts. */
    public fun resetCompletion(agentId: AgentId)

    /** Delete expired occurred events and unreferenced empty pending rows (`payload IS NULL AND listeners = '{}'`). */
    public fun gc(now: Instant): Int

    public fun enqueueDirectWakeup(agentId: AgentId, command: TurnControl, createdAt: Instant? = null)
}
