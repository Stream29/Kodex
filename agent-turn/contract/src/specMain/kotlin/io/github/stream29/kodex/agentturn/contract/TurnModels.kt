package io.github.stream29.kodex.agentturn.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Shared JSON codec for [TurnControl], [TurnControlReply], [TurnState], and [TurnWakeupEvent].
 *
 * Uses the same wire policy as `OpenAiJsonCodec` so embedded [AgentCommit.Steerable],
 * [StableUserMessage], and [KodexAgentSettings] payloads serialize identically.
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
 * Display stream modality for an active [TurnState.RequestLlm.Streaming] flow.
 */
@Serializable
public enum class TurnStreamingType {
    @SerialName("Reasoning")
    Reasoning,

    @SerialName("AssistantMessage")
    AssistantMessage,

    @SerialName("AgentMessage")
    AgentMessage,

    @SerialName("ToolCall")
    ToolCall,

    @SerialName("Unknown")
    Unknown,
}

/**
 * Distributed runtime lifecycle state of an Agent's active Turn.
 */
@Serializable
public sealed interface TurnState {
    /** Canonical state kind string shared with Redis Lua CAS scripts. */
    public val stateKind: String
        get() = when (this) {
            NotActive -> KIND_NOT_ACTIVE
            is RequestLlm.Streaming -> KIND_REQUEST_LLM_STREAMING
            is RequestLlm.Steered -> KIND_REQUEST_LLM_STEERED
            is RequestLlm.Cancelling -> KIND_REQUEST_LLM_CANCELLING
            is ExecuteTool.Dispatched -> KIND_EXECUTE_TOOL_DISPATCHED
            is ExecuteTool.Executing -> KIND_EXECUTE_TOOL_EXECUTING
            is ExecuteTool.Cancelling -> KIND_EXECUTE_TOOL_CANCELLING
            is Compacting.Running -> KIND_COMPACTING_RUNNING
            is Compacting.Cancelling -> KIND_COMPACTING_CANCELLING
        }

    /** Whether the Turn is in any cooperative cancellation state. */
    public val isCancelling: Boolean
        get() = this is RequestLlm.Cancelling ||
            this is ExecuteTool.Cancelling ||
            this is Compacting.Cancelling

    /** Whether an active Turn currently exists. */
    public val isActive: Boolean
        get() = this !is NotActive

    @Serializable
    @SerialName("NotActive")
    public data object NotActive : TurnState

    @Serializable
    public sealed interface RequestLlm : TurnState {
        public val epoch: Long
        public val latestIndex: Int

        @Serializable
        @SerialName("RequestLlm.Streaming")
        public data class Streaming(
            override val epoch: Long,
            override val latestIndex: Int,
            public val streamingType: TurnStreamingType? = null,
            public val flowId: String? = null,
        ) : RequestLlm

        @Serializable
        @SerialName("RequestLlm.Steered")
        public data class Steered(
            override val epoch: Long,
            override val latestIndex: Int,
        ) : RequestLlm

        @Serializable
        @SerialName("RequestLlm.Cancelling")
        public data class Cancelling(
            override val epoch: Long,
            override val latestIndex: Int,
        ) : RequestLlm
    }

    @Serializable
    public sealed interface ExecuteTool : TurnState {
        public val epoch: Long
        public val latestIndex: Int

        @Serializable
        @SerialName("ExecuteTool.Dispatched")
        public data class Dispatched(
            override val epoch: Long,
            override val latestIndex: Int,
        ) : ExecuteTool

        @Serializable
        @SerialName("ExecuteTool.Executing")
        public data class Executing(
            override val epoch: Long,
            override val latestIndex: Int,
        ) : ExecuteTool

        @Serializable
        @SerialName("ExecuteTool.Cancelling")
        public data class Cancelling(
            override val epoch: Long,
            override val latestIndex: Int,
        ) : ExecuteTool
    }

    @Serializable
    public sealed interface Compacting : TurnState {
        public val epoch: Long
        public val latestIndex: Int

        @Serializable
        @SerialName("Compacting.Running")
        public data class Running(
            override val epoch: Long,
            override val latestIndex: Int,
        ) : Compacting

        @Serializable
        @SerialName("Compacting.Cancelling")
        public data class Cancelling(
            override val epoch: Long,
            override val latestIndex: Int,
        ) : Compacting
    }

    public companion object {
        public const val KIND_NOT_ACTIVE: String = "NotActive"
        public const val KIND_REQUEST_LLM_STREAMING: String = "RequestLlm.Streaming"
        public const val KIND_REQUEST_LLM_STEERED: String = "RequestLlm.Steered"
        public const val KIND_REQUEST_LLM_CANCELLING: String = "RequestLlm.Cancelling"
        public const val KIND_EXECUTE_TOOL_DISPATCHED: String = "ExecuteTool.Dispatched"
        public const val KIND_EXECUTE_TOOL_EXECUTING: String = "ExecuteTool.Executing"
        public const val KIND_EXECUTE_TOOL_CANCELLING: String = "ExecuteTool.Cancelling"
        public const val KIND_COMPACTING_RUNNING: String = "Compacting.Running"
        public const val KIND_COMPACTING_CANCELLING: String = "Compacting.Cancelling"
    }
}

/**
 * Interrupt behavior applied atomically alongside [TurnStore.enqueueControl].
 */
@Serializable
public enum class TurnControlInterruptMode(public val wireValue: String) {
    @SerialName("none")
    None("none"),

    @SerialName("steer")
    Steer("steer"),

    @SerialName("cancel")
    Cancel("cancel"),
}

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

    @Serializable
    @SerialName("compact")
    public data class Compact(
        override val commandId: String,
        override val targetEpoch: Long? = null,
    ) : TurnControl

    @Serializable
    @SerialName("clear_pending")
    public data class ClearPending(
        override val commandId: String,
        override val targetEpoch: Long? = null,
    ) : TurnControl

    @Serializable
    @SerialName("revert_to")
    public data class RevertTo(
        override val commandId: String,
        override val targetEpoch: Long? = null,
        public val expectedEpoch: Long,
        public val untilExclusive: Int,
        public val replyNeeded: Boolean = false,
    ) : TurnControl

    @Serializable
    @SerialName("update_settings")
    public data class UpdateSettings(
        override val commandId: String,
        override val targetEpoch: Long? = null,
        public val expectedSettings: KodexAgentSettings,
        public val newSettings: KodexAgentSettings,
        public val replyNeeded: Boolean = false,
    ) : TurnControl

    @Serializable
    @SerialName("append_user_message")
    public data class AppendUserMessage(
        override val commandId: String,
        override val targetEpoch: Long? = null,
        public val commit: StableUserMessage,
        public val replyNeeded: Boolean = false,
    ) : TurnControl

    @Serializable
    @SerialName("complete_await")
    public data class CompleteAwait(
        override val commandId: String,
        override val targetEpoch: Long? = null,
        public val callId: String,
        public val reason: String,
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
 * Cross-instance reply payload published for synchronous control commands.
 */
@Serializable
public data class TurnControlReply(
    public val ok: Boolean,
    public val newEpoch: Long? = null,
    public val latestIndex: Int? = null,
    public val errorCode: String? = null,
    public val errorMessage: String? = null,
)

/**
 * Global competing-consumer MQ queue used to wake worker nodes for Agents with queued controls.
 */
public const val TurnWakeupQueue: String = "kodex.turn.wakeups"

/**
 * Lightweight wakeup event published to the global MQ when an Agent has queued work.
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
