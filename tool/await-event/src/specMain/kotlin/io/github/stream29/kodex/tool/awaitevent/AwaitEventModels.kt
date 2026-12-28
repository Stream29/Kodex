package io.github.stream29.kodex.tool.awaitevent

import io.github.stream29.kodex.tool.intentname.isValidIntentName
import io.github.stream29.kodex.tool.spawnterminal.ScriptRunRef
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNames
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

/** Wait for an event, a selected event, or a timeout. [events] is retained for historical records only. */
@Serializable
@OptIn(ExperimentalSerializationApi::class)
public data class AwaitEventArguments(
    @JsonNames("name") public val message: String,
    @SerialName("timeout")
    @Serializable(with = AwaitEventTimeoutSecondsSerializer::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val timeoutSeconds: Long? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val events: List<AwaitEventInput> = emptyList(),
    @SerialName("event_ids")
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val eventIds: List<String>? = null,
) {
    /** Source compatibility for callers representing a historical event-list wait. */
    public constructor(events: List<AwaitEventInput>, name: String) : this(message = name, events = events)

    init {
        require(message.isValidIntentName()) { "`message` must be nonblank, single-line text." }
        if (eventIds != null) {
            require(events.isEmpty()) { "`events` and `event_ids` are mutually exclusive." }
            require(eventIds.isNotEmpty() && eventIds.all { it.isNotBlank() }) {
                "`event_ids` must be a nonempty array of nonblank strings."
            }
            require(eventIds.toSet().size == eventIds.size) { "Duplicate event ID in `event_ids`." }
        }
        if (timeoutSeconds == null) {
            require(events.isNotEmpty() || !eventIds.isNullOrEmpty()) { "await_event requires `timeout` or `event_ids`." }
        } else {
            require(events.isEmpty()) { "Only historical await_event arguments may contain `events`." }
            require(timeoutSeconds > 0 && timeoutSeconds.seconds.isFinite()) {
                "`timeout` must be a representable positive integer in seconds."
            }
        }
    }

    public val displayMessage: String get() = message

    /** Source-compatible name for historical renderers; new callers use [message]. */
    public val name: String get() = message

    public val terminalIds: Set<ScriptRunRef>
        get() = events.filterIsInstance<AwaitEventInput.ScriptRunExited>().mapNotNullTo(linkedSetOf()) { it.terminalId }

    public val timeoutDelay: Duration?
        get() = timeoutSeconds?.seconds ?: events.filterIsInstance<AwaitEventInput.Timeout>()
            .minOfOrNull { it.durationMillis }
            ?.let(::checkedAwaitDuration)

    /** Anchors the timeout (the shortest for historical calls with multiple) to the initial pending commit. */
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
    public data class ScriptRunExited(
        @SerialName("terminal_id") public val terminalId: ScriptRunRef? = null,
        @SerialName("session_id") public val sessionId: Int? = null,
    ) : AwaitEventInput {
        init {
            require((terminalId == null) != (sessionId == null)) { "Exactly one terminal identifier is required." }
        }

        public constructor(sessionId: Int) : this(terminalId = null, sessionId = sessionId)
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

/** Parses new model calls only; historical arguments are read via [AwaitEventArguments.serializer]. */
public fun decodeAwaitEventArguments(input: String): AwaitEventArguments {
    val fields = Json.parseToJsonElement(input) as? JsonObject
        ?: throw IllegalArgumentException("await_event requires an arguments object.")
    require(fields.keys.all { it == "message" || it == "timeout" || it == "event_ids" }) {
        "await_event accepts only `message`, `timeout`, and `event_ids`."
    }
    val message = fields["message"] as? JsonPrimitive
    require(message?.isString == true) { "`message` must be nonblank, single-line text." }
    val timeoutElement = fields["timeout"] ?: throw IllegalArgumentException("`timeout` is required.")
    val eventIds = fields["event_ids"]?.let { ids ->
        require(ids is JsonArray) { "`event_ids` must be an array." }
        ids.map { id ->
            require(id is JsonPrimitive && id.isString) { "`event_ids` must contain only strings." }
            id.content
        }
    }
    return AwaitEventArguments(message.content, parseTimeoutSeconds(timeoutElement), eventIds = eventIds)
}

private fun checkedAwaitDuration(millis: Long): Duration {
    val duration = millis.milliseconds
    require(millis > 0 && duration.isFinite() && duration.inWholeMilliseconds == millis) {
        "`duration_ms` must be a representable positive integer."
    }
    return duration
}

private fun awaitDeadline(timestamp: Instant, delay: Duration?): Instant? = delay?.let {
    val deadline = timestamp + it
    require(deadline > timestamp && deadline - timestamp == it && deadline - it == timestamp) {
        "Wait timeout cannot be represented as a deadline."
    }
    deadline
}

private val positiveTimeoutInteger = Regex("[1-9][0-9]*")

private fun parseTimeoutSeconds(element: JsonElement): Long {
    val token = element as? JsonPrimitive
    val seconds = token?.takeIf { !it.isString && positiveTimeoutInteger.matches(it.content) }
        ?.content?.toLongOrNull()
    require(seconds != null) { "`timeout` must be a positive JSON integer in seconds." }
    return seconds
}

internal object AwaitEventTimeoutSecondsSerializer : KSerializer<Long> {
    // The model wire shape is an unquoted number, even in the business codec.
    override val descriptor: SerialDescriptor = JsonPrimitive.serializer().descriptor

    override fun deserialize(decoder: Decoder): Long =
        parseTimeoutSeconds(decoder.decodeSerializableValue(JsonPrimitive.serializer()))

    override fun serialize(encoder: Encoder, value: Long) {
        encoder.encodeSerializableValue(JsonPrimitive.serializer(), JsonPrimitive(value))
    }
}

/**
 * Records when the wait ended and whether the timeout elapsed.
 * [triggered] is retained for historical results only.
 */
@Serializable
@OptIn(ExperimentalSerializationApi::class)
public data class AwaitEventOutput(
    public val timestamp: Instant,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val triggered: List<AwaitEventTrigger> = emptyList(),
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("timed_out") public val timedOut: Boolean = false,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("event_id") public val eventId: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("occurred_at") public val occurredAt: Instant? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("payload") public val payload: JsonElement? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("retired_reason") public val retiredReason: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("delivery_failed_reason") public val deliveryFailedReason: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("interrupted") public val interrupted: Boolean = false,
    /** Original explicit targets, still usable after an event interruption. */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("event_ids") public val eventIds: List<String>? = null,
)

@Serializable
public sealed interface AwaitEventTrigger {
    @Serializable
    @SerialName("terminal_exited")
    public data class ScriptRunExited(
        @SerialName("terminal_id") public val terminalId: ScriptRunRef,
        public val status: Status,
        @SerialName("exit_code") public val exitCode: Int?,
    ) : AwaitEventTrigger {
        @Serializable
        @SerialName("io.github.stream29.kodex.tool.awaitevent.AwaitEventTrigger.TerminalExited.Status")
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
}
