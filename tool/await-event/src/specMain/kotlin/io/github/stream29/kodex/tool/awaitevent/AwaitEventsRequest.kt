package io.github.stream29.kodex.tool.awaitevent

import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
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

/** An ANY wait with unique event targets and at most one timeout. */
@Serializable(with = AwaitEventsRequestSerializer::class)
public data class AwaitEventsRequest(public val events: List<CliAwaitEventInput>) {
    init {
        require(events.isNotEmpty()) { "`events` must not be empty." }
        val seen = mutableSetOf<AwaitEventKey>()
        for (event in events) {
            val key = when (event) {
                is CliAwaitEventInput.TerminalExited -> AwaitEventKey.TerminalExited(event.terminalId.value)
                is CliAwaitEventInput.AgentStopped -> AwaitEventKey.AgentStopped(event.agentId)
                is CliAwaitEventInput.AskUserAnswered -> AwaitEventKey.AskUserAnswered(event.agentId, event.askId)
                is CliAwaitEventInput.Timeout -> AwaitEventKey.Timeout
            }
            seen.requireUnique(key)
        }
    }

    public val timeoutDelay: Duration?
        get() = events.filterIsInstance<CliAwaitEventInput.Timeout>()
            .singleOrNull()?.durationMillis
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
        validateCliAwaitEventTokens(fields)
        return AwaitEventsRequest(Json.decodeFromJsonElement(AwaitEventsBody.serializer(), fields).events)
    }

    override fun serialize(encoder: Encoder, value: AwaitEventsRequest) {
        val tree = Json.encodeToJsonElement(AwaitEventsBody.serializer(), AwaitEventsBody(value.events))
        encoder.encodeSerializableValue(JsonElement.serializer(), tree)
    }
}

private val awaitInteger = Regex("0|-?[1-9][0-9]*")

private sealed interface AwaitEventKey {
    data class TerminalExited(val terminalId: String) : AwaitEventKey
    data class AgentStopped(val agentId: Int) : AwaitEventKey
    data class AskUserAnswered(val agentId: Int, val askId: Int) : AwaitEventKey
    data object Timeout : AwaitEventKey
}

private fun MutableSet<AwaitEventKey>.requireUnique(key: AwaitEventKey) {
    require(add(key)) {
        when (key) {
            is AwaitEventKey.TerminalExited -> "Duplicate `terminal_exited` event for terminal `${key.terminalId}` in `events`."
            is AwaitEventKey.AgentStopped -> "Duplicate `agent_stopped` event for agent ${key.agentId} in `events`."
            is AwaitEventKey.AskUserAnswered ->
                "Duplicate `ask_user_answered` event for agent ${key.agentId} ask ${key.askId} in `events`."
            AwaitEventKey.Timeout -> "Duplicate `timeout` event in `events`; specify at most one timeout."
        }
    }
}

/** The typed decoder checks allowed fields and tags; the request constructor enforces unique targets. */
private fun validateCliAwaitEventTokens(fields: JsonObject) {
    val events = fields["events"] as? JsonArray
        ?: throw IllegalArgumentException("`events` must be an array.")
    for (event in events) {
        val items = event as? JsonObject ?: throw IllegalArgumentException("Events must be objects.")
        when (items.requireString("type")) {
            "terminal_exited" -> {
                require("session_id" !in items) { "Use `terminal_id`, not the retired `session_id`." }
                items.requireString("terminal_id")
            }
            "agent_stopped" -> {
                items.requireInteger("agent_id", 0, Int.MAX_VALUE.toLong())
                if ("expected_cache_nonce" in items) items.requireInteger("expected_cache_nonce")
            }
            "ask_user_answered" -> {
                items.requireInteger("agent_id", 0, Int.MAX_VALUE.toLong())
                items.requireInteger("ask_id", 0, Int.MAX_VALUE.toLong())
            }
            "timeout" -> items.requireInteger("duration_ms", 1)
        }
    }
}

private fun JsonObject.requireString(key: String): String {
    val value = this[key] as? JsonPrimitive
    require(value?.isString == true) { "`$key` must be a JSON string." }
    return value.content
}

private fun JsonObject.requireInteger(key: String, minimum: Long = Long.MIN_VALUE, maximum: Long = Long.MAX_VALUE) {
    val value = this[key] as? JsonPrimitive
    val parsed = value?.takeIf { !it.isString && awaitInteger.matches(it.content) }?.content?.toLongOrNull()
    require(parsed != null && parsed in minimum..maximum) {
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
    require(deadline > timestamp && deadline - timestamp == it && deadline - it == timestamp) {
        "Wait timeout cannot be represented as a deadline."
    }
    deadline
}
