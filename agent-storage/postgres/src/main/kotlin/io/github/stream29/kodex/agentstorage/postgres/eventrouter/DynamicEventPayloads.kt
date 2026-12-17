package io.github.stream29.kodex.agentstorage.postgres.eventrouter

import io.github.stream29.kodex.agentstorage.cleanmodels.DynamicEventId
import io.github.stream29.kodex.agentstorage.cleanmodels.encode

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.AwaitId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserCancellationReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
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

/** Stable domain error codes for dynamic event registration, cursor lookup, and generation exhaustion. */
public enum class DynamicEventErrorCode(public val wireCode: String) {
    InvalidEventId("INVALID_EVENT_ID"),
    Forbidden("FORBIDDEN"),
    NotFound("NOT_FOUND"),
    UnissuedGeneration("UNISSUED_GENERATION"),
    StaleGeneration("STALE_GENERATION"),
    EventExpired("EVENT_EXPIRED"),
    CursorExpired("CURSOR_EXPIRED"),
    GenerationExhausted("GENERATION_EXHAUSTED"),
    ScheduleDeadLettered("SCHEDULE_DEAD_LETTERED"),
}

public class DynamicEventException(
    public val code: DynamicEventErrorCode,
    message: String,
) : IllegalStateException("${code.wireCode}: $message")

/** Minimal frozen authorization scope carried inside an occurred `dynamic_events.payload_json`. */
@Serializable
public data class DynamicEventAuthScope(
    @SerialName("root_agent_id") public val rootAgentId: AgentId? = null,
    @SerialName("agent_id") public val agentId: AgentId? = null,
    @SerialName("parent_agent_id") public val parentAgentId: AgentId? = null,
    @SerialName("creator_principal") public val creatorPrincipal: String? = null,
    @SerialName("environment_id") public val environmentId: String? = null,
)

/**
 * Frozen authoritative payload stored in `dynamic_events.payload_json` when an event transitions
 * to `Occurred`. [ownerAgentId] is frozen BEFORE removing Owner interest and is non-null ONLY
 * for an entity that genuinely owes an Owner body (never inferred from later Waits or cleared rows).
 */
@Serializable
public data class DynamicEventRecordPayload(
    @SerialName("owner_agent_id") public val ownerAgentId: AgentId? = null,
    @SerialName("auth_scope") public val authScope: DynamicEventAuthScope,
    public val body: DynamicEventBody,
) {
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
            is DynamicEventBody.ScheduleFired -> StableScheduleEvent(
                scheduleId = b.scheduleId,
                description = b.description,
            )
            is DynamicEventBody.AskCancelled,
            is DynamicEventBody.AgentStopped,
            is DynamicEventBody.AwaitTimeout,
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
    @SerialName("ask_cancelled")
    public data class AskCancelled(
        @SerialName("agent_id") public val agentId: AgentId,
        public val epoch: RevertClock,
        @SerialName("ask_id") public val askId: AskId,
        public val reason: AskUserCancellationReason,
        @SerialName("cancelled_at") public val cancelledAt: Instant,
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
    @SerialName("schedule_fired")
    public data class ScheduleFired(
        @SerialName("schedule_id") public val scheduleId: Long,
        @SerialName("root_agent_id") public val rootAgentId: AgentId,
        @SerialName("fire_seq") public val fireSeq: Long,
        public val description: String,
        @SerialName("scheduled_at") public val scheduledAt: Instant,
    ) : DynamicEventBody

    @Serializable
    @SerialName("await_timeout")
    public data class AwaitTimeout(
        @SerialName("await_id") public val awaitId: AwaitId,
    ) : DynamicEventBody
}

internal fun io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome.Occurred.ownerSourceEventId(): String {
    val payload = DynamicEventJson.decodeFromString(DynamicEventRecordPayload.serializer(), payloadJson)
    return (payload.body as? DynamicEventBody.SubagentCompleted)?.sourceEventId ?: eventId
}

/**
 * Payload persisted in a terminal preparing ticket row (`dynamic_events` where `occurred_at IS NULL`,
 * `deadline IS NOT NULL`, `starts_with(event_id, 'terminal:')`).
 */
@Serializable
public data class TerminalPreparingPayload(
    @SerialName("dispatch_ticket") public val dispatchTicket: String,
    @SerialName("environment_id") public val environmentId: String,
    @SerialName("owner_agent_id") public val ownerAgentId: AgentId? = null,
    @SerialName("root_agent_id") public val rootAgentId: AgentId? = null,
    @SerialName("creator_principal") public val creatorPrincipal: String? = null,
    @SerialName("notify_on_exit") public val notifyOnExit: Boolean = false,
    @SerialName("call_id") public val callId: String? = null,
)
