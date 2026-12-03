package io.github.stream29.kodex.agentturn.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Shared JSON codec for [TurnControl], [TurnLeaseState], and [TurnWakeupEvent].
 *
 * Uses the same wire policy as `OpenAiJsonCodec` so embedded [AgentCommit.Steerable]
 * payloads serialize identically.
 */
public val TurnControlJson: Json = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    encodeDefaults = true
}

/**
 * Exclusive runtime lease identifying the active Turn owner and its Watchdog deadline.
 */
@Serializable
public data class TurnLease(
    public val turnId: String,
    public val deadlineEpochMs: Long,
)

/**
 * Minimal runtime lease state for an active Turn (nullable when idle).
 */
@Serializable
public data class TurnLeaseState(
    public val turnId: String,
    public val cancelling: Boolean = false,
)

/**
 * Persistent control command queued on an Agent's Redis control channel.
 */
@Serializable
public sealed interface TurnControl {
    public val commandId: String
    public val targetEpoch: Long?

    @Serializable
    @SerialName("steer")
    public data class Steer(
        override val commandId: String,
        override val targetEpoch: Long? = null,
        public val events: List<AgentCommit.Steerable>,
    ) : TurnControl

    @Serializable
    @SerialName("resume")
    public data class Resume(
        override val commandId: String,
        override val targetEpoch: Long? = null,
    ) : TurnControl
}

/**
 * Paired raw serialized control JSON and decoded [TurnControl] so queue acknowledgements and
 * removals can perform exact byte-level CAS matching against the backing queue.
 */
public data class TurnControlEnvelope(
    public val raw: String,
    public val control: TurnControl,
)

/**
 * Lightweight wakeup event payload identifying an Agent with queued work.
 */
@Serializable
public data class TurnWakeupEvent(
    public val agentId: AgentId,
)

/**
 * Watchdog lease entry claimed upon expiration, paired with the exact claim deadline score
 * required for conditional cleanup via [TurnStore.removeWatchdogIfClaimed].
 */
@Serializable
public data class WatchdogEntry(
    public val agentId: AgentId,
    public val expectedDeadlineMs: Long,
)
