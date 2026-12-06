package io.github.stream29.kodex.tool.awaitevent

import io.github.stream29.kodex.tool.intentname.isValidIntentName
import io.github.stream29.kodex.tool.unifiedexec.EnvironmentTerminalRef
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.time.Duration
import kotlin.time.Instant

/** Any listed event can finish the wait. Existing direct user, ask and schedule wakes also participate. */
@Serializable
public data class AwaitEventArguments(
    public val events: List<AwaitEventInput>,
    public val name: String,
) {
    init {
        require(events.isNotEmpty()) { "await_event requires at least one event." }
        require(name.isValidIntentName()) { "`name` must be nonblank, single-line text." }
    }

    public val terminalIds: Set<EnvironmentTerminalRef>
        get() = events.filterIsInstance<AwaitEventInput.TerminalExited>().mapNotNullTo(linkedSetOf()) { it.terminalId }

    /** Only present in records written before terminal references were unified. */
    public val legacyTerminalIds: Set<Int>
        get() = events.filterIsInstance<AwaitEventInput.TerminalExited>().mapNotNullTo(linkedSetOf()) { it.sessionId }

    public val timeoutDelay: Duration?
        get() = events.filterIsInstance<AwaitEventInput.Timeout>()
            .minOfOrNull { it.durationMillis }
            ?.let(::checkedAwaitDuration)

    /** Anchors the shortest timeout to the timestamp of the initial pending commit. */
    public fun timeoutAt(timestamp: Instant): Instant? = awaitDeadline(timestamp, timeoutDelay)
}

@Serializable
public sealed interface AwaitEventInput {
    @Serializable
    @SerialName("user_message")
    public data object UserMessage : AwaitEventInput

    @Serializable
    @SerialName("ask_user_answered")
    public data object AskUserAnswered : AwaitEventInput

    @Serializable
    @SerialName("schedule_triggered")
    public data object ScheduleTriggered : AwaitEventInput

    @Serializable
    @SerialName("terminal_exited")
    public data class TerminalExited(
        @SerialName("terminal_id") public val terminalId: EnvironmentTerminalRef? = null,
        @SerialName("session_id") public val sessionId: Int? = null,
    ) : AwaitEventInput {
        init {
            require((terminalId == null) != (sessionId == null)) { "Exactly one terminal identifier is required." }
        }

        public constructor(sessionId: Int) : this(terminalId = null, sessionId = sessionId)
    }

    @Serializable
    @SerialName("acp_session_stopped")
    public data class AcpSessionStopped(
        @SerialName("acp_session_id") public val acpSessionId: Int,
        @SerialName("expected_turn_id") public val expectedTurnId: String? = null,
    ) : AwaitEventInput {
        init {
            require(acpSessionId >= 1) { "await_event acp_session_id must be a positive Int." }
            require(expectedTurnId == null || expectedTurnId.isNotBlank()) { "expected_turn_id must not be blank." }
        }
    }

    @Serializable
    @SerialName("agent_stopped")
    public data class AgentStopped(
        @SerialName("agent_id") public val agentId: Int,
        @SerialName("expected_cache_nonce") public val expectedCacheNonce: Long? = null,
    ) : AwaitEventInput {
        init {
            require(agentId >= 0) { "agent_id must be nonnegative." }
        }
    }

    @Serializable
    @SerialName("timeout")
    public data class Timeout(
        @SerialName("duration_ms") public val durationMillis: Long,
    ) : AwaitEventInput {
        init {
            checkedAwaitDuration(durationMillis)
        }
    }
}

/** Parses a new model call, not a historical record. Unknown fields and quoted integers are invalid. */
public fun decodeAwaitEventArguments(input: String): AwaitEventArguments {
    val json = Json.parseToJsonElement(input)
    val fields = json as? JsonObject
        ?: throw IllegalArgumentException("await_event requires an arguments object.")
    val name = fields["name"] as? JsonPrimitive
    require(name?.isString == true && name.content.isValidIntentName()) {
        "`name` must be nonblank, single-line text."
    }
    validateAwaitEvents(fields, cli = false)
    return Json.decodeFromJsonElement(AwaitEventArguments.serializer(), json)
}

/**
 * Output returned by `await_event` when the Agent is woken.
 *
 * Lifecycle conditions checked by the runtime are reported in [triggered]. Direct user messages,
 * ask answers, schedules, and legacy wake events retain their steer payloads.
 */
@Serializable
@OptIn(ExperimentalSerializationApi::class)
public data class AwaitEventOutput(
    public val timestamp: Instant,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val triggered: List<AwaitEventTrigger> = emptyList(),
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("timed_out") public val timedOut: Boolean = false,
)

@Serializable
public sealed interface AwaitEventTrigger {
    @Serializable
    @SerialName("terminal_exited")
    public data class TerminalExited(
        @SerialName("terminal_id") public val terminalId: EnvironmentTerminalRef,
        public val status: Status,
        @SerialName("exit_code") public val exitCode: Int?,
    ) : AwaitEventTrigger {
        @Serializable
        public enum class Status {
            @SerialName("exited") Exited,
            @SerialName("disconnected") Disconnected,
        }
    }

    @Serializable
    @SerialName("agent_stopped")
    public data class AgentStopped(
        @SerialName("agent_id") public val agentId: Int,
        @SerialName("cache_nonce") public val cacheNonce: Long,
    ) : AwaitEventTrigger

    @Serializable
    @SerialName("acp_session_stopped")
    public data class AcpSessionStopped(
        @SerialName("acp_session_id") public val acpSessionId: Int,
        @SerialName("turn_id") public val turnId: String?,
    ) : AwaitEventTrigger
}
