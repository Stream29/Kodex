package io.github.stream29.kodex.tool.awaitevent

import io.github.stream29.kodex.tool.unifiedexec.EnvironmentTerminalRef
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.time.Duration
import kotlin.time.DurationUnit
import kotlin.time.Instant
import kotlin.time.toDuration

/** An ANY wait. An omitted timeout leaves the wait open. */
@Serializable(with = AwaitEventsRequestSerializer::class)
public data class AwaitEventsRequest(public val events: List<CliAwaitEventInput>) {
    init {
        require(events.isNotEmpty()) { "`events` must not be empty." }
    }

    public val timeoutDelay: Duration?
        get() = events.filterIsInstance<CliAwaitEventInput.Timeout>()
            .minOfOrNull { it.durationMillis }
            ?.let(::checkedAwaitDuration)

    public fun timeoutAt(timestamp: Instant): Instant? = awaitDeadline(timestamp, timeoutDelay)
}

@Serializable
public sealed interface CliAwaitEventInput {
    @Serializable
    @SerialName("terminal_exited")
    public data class TerminalExited(
        @SerialName("terminal_id") public val terminalId: EnvironmentTerminalRef,
    ) : CliAwaitEventInput

    @Serializable
    @SerialName("acp_session_stopped")
    public data class AcpSessionStopped(
        @SerialName("acp_session_id") public val acpSessionId: Int,
        @SerialName("expected_turn_id") public val expectedTurnId: String? = null,
    ) : CliAwaitEventInput {
        init {
            require(acpSessionId > 0) { "`acp_session_id` must be positive." }
            require(expectedTurnId == null || expectedTurnId.isNotBlank()) { "`expected_turn_id` must not be blank." }
        }
    }

    @Serializable
    @SerialName("agent_stopped")
    public data class AgentStopped(
        @SerialName("agent_id") public val agentId: Int,
        @SerialName("expected_cache_nonce") public val expectedCacheNonce: Long? = null,
    ) : CliAwaitEventInput {
        init {
            require(agentId >= 0) { "`agent_id` must be nonnegative." }
        }
    }

    @Serializable
    @SerialName("ask_user_answered")
    public data class AskUserAnswered(
        @SerialName("agent_id") public val agentId: Int,
        @SerialName("ask_id") public val askId: Int,
    ) : CliAwaitEventInput {
        init {
            require(agentId >= 0 && askId >= 0) { "`agent_id` and `ask_id` must be nonnegative." }
        }
    }

    @Serializable
    @SerialName("timeout")
    public data class Timeout(
        @SerialName("duration_ms") public val durationMillis: Long,
    ) : CliAwaitEventInput {
        init {
            checkedAwaitDuration(durationMillis)
        }
    }
}

@Serializable
private data class AwaitEventsBody(val events: List<CliAwaitEventInput>)

internal object AwaitEventsRequestSerializer : KSerializer<AwaitEventsRequest> {
    // Own this JSON subtree: the business codec otherwise represents Long as a decimal string.
    override val descriptor: SerialDescriptor = JsonElement.serializer().descriptor

    override fun deserialize(decoder: Decoder): AwaitEventsRequest {
        val fields = decoder.decodeSerializableValue(JsonElement.serializer()) as? JsonObject
            ?: throw IllegalArgumentException("Expected an object with an `events` array.")
        validateAwaitEvents(fields, cli = true)
        return AwaitEventsRequest(Json.decodeFromJsonElement(AwaitEventsBody.serializer(), fields).events)
    }

    override fun serialize(encoder: Encoder, value: AwaitEventsRequest) {
        val tree = Json.encodeToJsonElement(AwaitEventsBody.serializer(), AwaitEventsBody(value.events))
        encoder.encodeSerializableValue(JsonElement.serializer(), tree)
    }
}

private val awaitInteger = Regex("0|-?[1-9][0-9]*")

internal fun validateAwaitEvents(fields: JsonObject, cli: Boolean) {
    val events = fields["events"] as? JsonArray
        ?: throw IllegalArgumentException("`events` must be an array.")
    require(events.isNotEmpty()) { "`events` must not be empty." }
    for (event in events) {
        val items = event as? JsonObject ?: throw IllegalArgumentException("Events must be objects.")
        when (items.requireString("type")) {
            "terminal_exited" -> {
                require("session_id" !in items) { "Use `terminal_id`, not the retired `session_id`." }
                items.requireString("terminal_id")
            }
            "acp_session_stopped" -> {
                items.requireInteger("acp_session_id", 1, Int.MAX_VALUE.toLong())
                if ("expected_turn_id" in items) items.requireString("expected_turn_id")
            }
            "agent_stopped" -> {
                items.requireInteger("agent_id", 0, Int.MAX_VALUE.toLong())
                if ("expected_cache_nonce" in items) items.requireInteger("expected_cache_nonce")
            }
            "ask_user_answered" -> if (cli) {
                items.requireInteger("agent_id", 0, Int.MAX_VALUE.toLong())
                items.requireInteger("ask_id", 0, Int.MAX_VALUE.toLong())
            }
            "timeout" -> items.requireInteger("duration_ms", 1)
        }
        // The typed sealed decoder also checks the allowed event tags and all property names.
    }
}

private fun JsonObject.requireString(key: String): String {
    val value = this[key] as? JsonPrimitive
    require(value?.isString == true) { "`$key` must be a JSON string." }
    return value.content
}

private fun JsonObject.requireInteger(key: String, minimum: Long = Long.MIN_VALUE, maximum: Long = Long.MAX_VALUE) {
    val value = this[key] as? JsonPrimitive
    require(value != null && !value.isString && awaitInteger.matches(value.content) &&
        value.content.toLongOrNull()?.let { it in minimum..maximum } == true) {
        "`$key` must be a JSON integer in range."
    }
}

internal fun checkedAwaitDuration(millis: Long): Duration {
    val duration = millis.toDuration(DurationUnit.MILLISECONDS)
    require(millis > 0 && duration.isFinite() && duration.inWholeMilliseconds == millis) {
        "`duration_ms` must be a representable positive integer."
    }
    return duration
}

internal fun awaitDeadline(timestamp: Instant, delay: Duration?): Instant? = delay?.let {
    val deadline = timestamp + it
    require(deadline > timestamp && deadline - timestamp == it) {
        "Wait timeout cannot be represented as a deadline."
    }
    deadline
}
