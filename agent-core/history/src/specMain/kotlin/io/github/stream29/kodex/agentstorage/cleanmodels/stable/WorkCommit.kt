package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import io.github.stream29.kodex.tool.spawnterminal.publicScriptEventId
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

/** Complete stable event stored on the work timeline. */
@Serializable
public sealed interface WorkCommit : AgentCommit, HistoryDisplayEvent

public object Work {
    @Serializable
    public sealed interface Event : WorkCommit, AgentCommit.Steerable {
        public val notice: String

        @Serializable
        @SerialName("Work.Event.DynamicEventObserved")
        public data class DynamicEventObserved(
            @SerialName("event_id") public val eventId: String,
            override val notice: String,
            public val payload: JsonElement? = null,
        ) : Event

        @Serializable
        @SerialName("Work.Event.AwaitTimedOut")
        public data class AwaitTimedOut(
            public val message: String? = null,
            @SerialName("event_ids") public val eventIds: List<String> = emptyList(),
        ) : Event {
            override val notice: String
                get() = buildString {
                    append("Event wait timed out")
                    if (eventIds.isNotEmpty()) {
                        append(" for ").append(eventIds.joinToString(transform = ::publicScriptEventId))
                    }
                    message?.takeIf { it.isNotBlank() }?.let { append(": ").append(it) }
                }
        }
    }
}
