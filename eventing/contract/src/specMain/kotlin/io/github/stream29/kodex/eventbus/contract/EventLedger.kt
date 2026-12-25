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
    public val occurredAt: Instant? get() = deadline?.minus(DefaultOccurredEventRetention)

    init {
        require(eventId.isNotBlank())
        require((payload == null) == (deadline == null))
        require(payload == null || listeners.isEmpty())
        require(listeners.distinct().size == listeners.size)
    }
}

/** One write transaction. Listener registration and occurrence serialize on the same event row. */
public interface EventLedger {
    /** Return pending rows and occurrences whose deadline is strictly after the database statement time. */
    public fun read(eventId: String): PendingEvent?

    /**
     * Return a still-live occurrence immediately. Otherwise reset any expired occurrence and register
     * the agent once under the same row lock, returning null.
     */
    public fun listen(eventId: String, agentId: AgentId): PendingEvent?

    public fun unlisten(eventId: String, agentId: AgentId)

    /** Store each new occurrence until [now] + [DefaultOccurredEventRetention], clear and wake listeners, and notify. */
    public fun emit(eventId: String, payload: DynamicEventRecordPayload, now: Instant): Boolean

    /** Reset the completion event when the next turn starts. */
    public fun resetCompletion(agentId: AgentId)

    /** Delete expired occurred events and unreferenced empty pending rows (`payload IS NULL AND listeners = '{}'`). */
    public fun gc(now: Instant): Int

    public fun enqueueDirectWakeup(agentId: AgentId, command: TurnControl, createdAt: Instant? = null)
}
