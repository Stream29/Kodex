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

    /** Return an existing result immediately; otherwise add the agent once. */
    public fun listen(eventId: String, agentId: AgentId): DynamicEventRecordPayload?

    public fun unlisten(eventId: String, agentId: AgentId)

    /** First occurrence stores the result for 24 hours, clears and wakes listeners, and calls pg_notify. */
    public fun emit(eventId: String, payload: DynamicEventRecordPayload, now: Instant): Boolean

    /** Reset the completion event when the next turn starts. */
    public fun resetCompletion(agentId: AgentId)

    /** Delete only occurred events whose deadline has passed. */
    public fun gc(now: Instant): Int

    public fun enqueueDirectWakeup(agentId: AgentId, command: TurnControl, createdAt: Instant? = null)
}

public data class WakeupOutboxEntry(
    public val id: Long,
    public val agentId: AgentId,
    public val commandId: String,
    public val payloadJson: String,
    public val claimToken: String,
    public val attempts: Int,
    public val notAfterMs: Long?,
)

/** Admission result for a claimed outbox entry. */
public sealed interface WakeupDeliveryOutcome {
    /** Admitted (`Accepted` or `AlreadyAccepted`) in Redis; relay may ACK-delete the outbox row. */
    public data object Admitted : WakeupDeliveryOutcome

    /** Redis `TIME > not_after_ms` and command was unseen in System dedup (Lua `WindowExpired`). */
    public data object WindowExpired : WakeupDeliveryOutcome

    /** Permanent payload conflict in Redis (`ControlAdmission.Conflict`). */
    public data object Conflict : WakeupDeliveryOutcome
}

public fun interface WakeupControlSink {
    public suspend fun deliver(entry: WakeupOutboxEntry, command: TurnControl): WakeupDeliveryOutcome
}
