package io.github.stream29.kodex.eventbus.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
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

/** Minimal frozen authorization scope carried inside an occurred `pending_events.payload`. */
@Serializable
public data class DynamicEventAuthScope(
    @SerialName("root_agent_id") public val rootAgentId: AgentId? = null,
    @SerialName("agent_id") public val agentId: AgentId? = null,
    @SerialName("parent_agent_id") public val parentAgentId: AgentId? = null,
    @SerialName("creator_principal") public val creatorPrincipal: String? = null,
    @SerialName("environment_id") public val environmentId: String? = null,
)

/** Freeze the owner before clearing listeners; only events with an owner body carry its ID. */
@Serializable
public data class DynamicEventRecordPayload(
    @SerialName("owner_agent_id") public val ownerAgentId: AgentId? = null,
    @SerialName("auth_scope") public val authScope: DynamicEventAuthScope,
    public val body: DynamicEventBody,
) {
    /**
     * Per-occurrence delivery identity: uses [DynamicEventBody.SubagentCompleted.sourceEventId]
     * when present and non-blank so distinct completion commits never collide on the wait address.
     */
    public fun deliveryEventKey(eventId: String): String =
        (body as? DynamicEventBody.SubagentCompleted)?.sourceEventId?.takeIf(String::isNotBlank) ?: eventId

    /** Command and `source_event_id` key for delivering this event to [recipient]. */
    public fun deliveryCommandId(eventId: String, recipient: AgentId): String =
        "event:${deliveryEventKey(eventId)}:$recipient"

    /** Non-owner and stopped-turn delivery. Keep authorization metadata out of listener history. */
    public fun toObservedSteerable(eventId: String): Work.Event.DynamicEventObserved {
        val detail = when (val event = body) {
            is DynamicEventBody.TerminalExited -> "Terminal ${event.name} ${event.status.name.lowercase()}" +
                (event.exitCode?.let { " with code $it" } ?: "")
            is DynamicEventBody.AskAnswered -> "Ask ${event.agentId}:${event.askId} answered: " +
                DynamicEventJson.encodeToString(RequestUserInputResponse.serializer(), event.response)
            is DynamicEventBody.SubagentCompleted -> "Agent #${event.childAgentId} completed (${event.outcome.wireName})" +
                (event.reason?.let { ": $it" } ?: "")
            is DynamicEventBody.AgentStopped -> "Agent #${event.agentId} stopped turn ${event.turnClock.value}"
        }
        return Work.Event.DynamicEventObserved(
            eventId = eventId,
            notice = "[$eventId] $detail",
            payload = DynamicEventJson.encodeToJsonElement(DynamicEventBody.serializer(), body),
        )
    }

    /**
     * Converts this occurred event's body into the Owner's main-track steerable commit when
     * [ownerAgentId] is non-null, or `null` for events that never produce an Owner body.
     */
    public fun toOwnerSteerableOrNull(): AgentCommit.Steerable? {
        if (ownerAgentId == null) return null
        return when (val b = body) {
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
            -> null
        }
    }
}

@Serializable
public sealed interface DynamicEventBody {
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
        public val epoch: RevertClock,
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

}

public fun io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome.Occurred.ownerSourceEventId(): String {
    val payload = DynamicEventJson.decodeFromString(DynamicEventRecordPayload.serializer(), payloadJson)
    return payload.deliveryEventKey(eventId)
}
