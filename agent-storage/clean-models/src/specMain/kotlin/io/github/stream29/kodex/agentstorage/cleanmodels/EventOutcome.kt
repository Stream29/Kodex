package io.github.stream29.kodex.agentstorage.cleanmodels

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Instant

/**
 * Frozen durable outcome of one resolved wait (`event_awaits.result_json`) and
 * managed await control delivery (`BuiltinAwaitEvent`, `AcpAwaitEvent`).
 */
@Serializable
public sealed interface EventOutcome {
    @Serializable
    @SerialName("occurred")
    public data class Occurred(
        @SerialName("event_id")
        public val eventId: String,
        @SerialName("occurred_at")
        public val occurredAt: Instant? = null,
        @SerialName("payload_json")
        public val payloadJson: String,
        @OptIn(ExperimentalSerializationApi::class)
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        @SerialName("owner_agent_id")
        public val ownerAgentId: AgentId? = null,
    ) : EventOutcome

    @Serializable
    @SerialName("timed_out")
    public data class TimedOut(
        @SerialName("event_id")
        public val eventId: String,
        @SerialName("occurred_at")
        public val occurredAt: Instant,
    ) : EventOutcome

    @Serializable
    @SerialName("retired")
    public data class Retired(
        @SerialName("event_id")
        public val eventId: String,
        public val reason: String,
    ) : EventOutcome

    @Serializable
    @SerialName("delivery_failed")
    public data class DeliveryFailed(
        public val reason: String,
    ) : EventOutcome
}
