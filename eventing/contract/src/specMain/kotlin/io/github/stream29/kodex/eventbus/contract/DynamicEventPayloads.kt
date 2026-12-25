package io.github.stream29.kodex.eventbus.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.time.Instant

public val DynamicEventJson: Json = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    encodeDefaults = true
}

/** Stable domain error codes for dynamic event registration, and generation exhaustion. */
public enum class DynamicEventErrorCode(public val wireCode: String) {
    InvalidEventId("INVALID_EVENT_ID"),
    Forbidden("FORBIDDEN"),
    AskUnavailable("ASK_UNAVAILABLE"),
    NotFound("NOT_FOUND"),
    UnissuedGeneration("UNISSUED_GENERATION"),
    StaleGeneration("STALE_GENERATION"),
    EventExpired("EVENT_EXPIRED"),
    GenerationExhausted("GENERATION_EXHAUSTED"),
}

public class DynamicEventException(
    public val code: DynamicEventErrorCode,
    message: String,
) : IllegalStateException("${code.wireCode}: $message")

/** Freeze the owner before clearing listeners; only events with an owner body carry its ID. */
@Serializable
public data class DynamicEventRecordPayload(
    @SerialName("owner_agent_id") public val ownerAgentId: AgentId? = null,
    public val body: DynamicEventBody,
) {
    public fun deliveryEventKey(eventId: String): String = body.deliveryEventKey(eventId)
    public fun deliveryCommandId(eventId: String, recipient: AgentId): String = body.deliveryCommandId(eventId, recipient)
    public fun toObservedSteerable(eventId: String): Work.Event.DynamicEventObserved = body.toObservedSteerable(eventId)
    public fun toOwnerSteerableOrNull(): AgentCommit.Steerable? =
        if (ownerAgentId == null) null else body.toOwnerSteerableOrNull()
}

@Serializable
public sealed interface DynamicEventBody {
    /**
     * Per-occurrence delivery identity: uses [DynamicEventBody.SubagentCompleted.sourceEventId]
     * when present and non-blank so distinct completion commits never collide on the wait address.
     */
    public fun deliveryEventKey(eventId: String): String =
        (this as? SubagentCompleted)?.sourceEventId?.takeIf(String::isNotBlank) ?: eventId

    /** Command and `source_event_id` key for delivering this event to [recipient]. */
    public fun deliveryCommandId(eventId: String, recipient: AgentId): String =
        dynamicEventDeliveryCommandId(deliveryEventKey(eventId), recipient)

    /** Non-owner and stopped-turn delivery. Only the body belongs in listener history. */
    public fun toObservedSteerable(eventId: String): Work.Event.DynamicEventObserved {
        val detail = when (val event = this) {
            is DynamicEventBody.TerminalExited -> "Terminal ${event.name} ${event.status.name.lowercase()}" +
                (event.exitCode?.let { " with code $it" } ?: "")
            is DynamicEventBody.AskAnswered -> "Ask ${event.agentId}:${event.askId} answered: " +
                DynamicEventJson.encodeToString(RequestUserInputResponse.serializer(), event.response)
            is DynamicEventBody.SubagentCompleted -> "Agent #${event.childAgentId} completed (${event.outcome.wireName})" +
                (event.reason?.let { ": $it" } ?: "")
            is DynamicEventBody.AgentStopped -> "Agent #${event.agentId} stopped turn ${event.turnClock.value}"
            DynamicEventBody.TargetDeleted -> "Event target deleted"
        }
        return Work.Event.DynamicEventObserved(
            eventId = eventId,
            notice = "[$eventId] $detail",
            payload = publicPayloadElement(),
        )
    }

    /** The caller checks the frozen owner before projecting a main-track commit. */
    public fun toOwnerSteerableOrNull(): AgentCommit.Steerable? {
        return when (val b = this) {
            is DynamicEventBody.TerminalExited -> StableTerminalExitedEvent(
                terminalId = b.terminalId,
                name = b.name,
                command = b.command,
                status = b.status,
                exitCode = b.exitCode,
            )
            is DynamicEventBody.AskAnswered -> StableAskUserEvent(
                askId = b.askId,
                arguments = b.questions,
                response = b.response,
            )
            is DynamicEventBody.SubagentCompleted -> StableSubagentCompletedEvent(
                childAgentId = b.childAgentId,
                outcome = b.outcome,
                errorMessage = b.reason,
                completionEventId = DynamicEventId.Completed(b.childAgentId).encode(),
            )
            is DynamicEventBody.AgentStopped,
            DynamicEventBody.TargetDeleted,
            -> null
        }
    }

    @Serializable
    @SerialName("terminal_exited")
    public data class TerminalExited(
        @SerialName("terminal_id") public val terminalId: EnvironmentTerminalRef,
        public val name: String,
        public val command: String,
        public val status: StableTerminalExitedEvent.Status,
        @SerialName("exit_code") public val exitCode: Int? = null,
    ) : DynamicEventBody

    @Serializable
    @SerialName("ask_answered")
    public data class AskAnswered(
        @SerialName("agent_id") public val agentId: AgentId,
        @SerialName("epoch") public val resolvedRevertClock: RevertClock,
        @SerialName("ask_id") public val askId: AskId,
        public val questions: RequestUserInputArgs,
        public val response: RequestUserInputResponse,
        @SerialName("answered_at") public val answeredAt: Instant,
    ) : DynamicEventBody

    @Serializable
    @SerialName("subagent_completed")
    public data class SubagentCompleted(
        @SerialName("child_agent_id") public val childAgentId: AgentId,
        @SerialName("parent_agent_id") public val parentAgentId: AgentId?,
        public val outcome: AgentCompletionOutcome,
        public val reason: String? = null,
        @SerialName("source_event_id") public val sourceEventId: String? = null,
    ) : DynamicEventBody

    @Serializable
    @SerialName("agent_stopped")
    public data class AgentStopped(
        @SerialName("agent_id") public val agentId: AgentId,
        @SerialName("turn_clock") public val turnClock: TurnClock,
    ) : DynamicEventBody

    @Serializable
    @SerialName("target_deleted")
    public data object TargetDeleted : DynamicEventBody
}

private fun DynamicEventBody.publicPayloadElement(): JsonElement =
    DynamicEventJson.encodeToJsonElement(DynamicEventBody.serializer(), this)

public fun DynamicEventBody.toOccurred(
    eventId: String,
    occurredAt: Instant? = null,
    ownerAgentId: AgentId? = null,
): EventOutcome.Occurred = EventOutcome.Occurred(eventId, occurredAt, publicPayloadElement().toString(), ownerAgentId)

public fun PendingEvent.toOccurredOrNull(): EventOutcome.Occurred? =
    payload?.let { it.body.toOccurred(eventId, occurredAt, it.ownerAgentId) }

/** Unwrap legacy frozen outcomes without decoding and re-encoding their public JSON value. */
public fun EventOutcome.Occurred.publicPayloadElement(): JsonElement {
    val value = DynamicEventJson.parseToJsonElement(payloadJson)
    return (value as? JsonObject)?.get("body") ?: value
}

/** Only wait results use the new key. Recovery and observation history retain the frozen wire name. */
public fun EventOutcome.Occurred.awaitPayloadElement(): JsonElement {
    val body = publicPayloadElement()
    if (body !is JsonObject || body["type"] != JsonPrimitive("ask_answered")) return body
    val clock = body["epoch"] ?: return body
    return JsonObject(body - "epoch" + ("resolved_revert_clock" to clock))
}

public fun EventOutcome.Occurred.decodeBody(): DynamicEventBody =
    DynamicEventJson.decodeFromJsonElement(DynamicEventBody.serializer(), publicPayloadElement())

public fun EventOutcome.Occurred.ownerSourceEventId(): String = decodeBody().deliveryEventKey(eventId)
