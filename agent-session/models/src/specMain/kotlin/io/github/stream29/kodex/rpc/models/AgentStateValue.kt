package io.github.stream29.kodex.rpc.models

import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwaitRecord
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Execution state at one history position. The live Turn stream supplies active output markers. */
@Serializable
public sealed interface AgentStateValue {
    /** The durable position beneath the live turn, including its result or pending records. */
    public val durablePosition: AgentStateValue get() = if (this is Running) position else this
    public val completion: Completed? get() = durablePosition as? Completed
    public val hasError: Boolean get() = completion is Completed.Failure
    public val awaitingEvent: Boolean get() = durablePosition is AwaitPending

    @Serializable
    @SerialName("empty")
    public data object Empty : AgentStateValue

    @Serializable
    @SerialName("user_message")
    public data object UserMessage : AgentStateValue

    @Serializable
    @SerialName("assistant_message")
    public data object AssistantMessage : AgentStateValue

    @Serializable @SerialName("resuming")
    public data object Resuming : AgentStateValue

    @Serializable @SerialName("running")
    public data class Running(public val position: AgentStateValue) : AgentStateValue

    @Serializable @SerialName("completed")
    public sealed interface Completed : AgentStateValue {
        @Serializable @SerialName("completed_success")
        public data object Success : Completed

        @Serializable @SerialName("completed_failure")
        public data class Failure(public val reason: String?, public val cancelled: Boolean) : Completed
    }

    @Serializable
    @SerialName("tool_pending")
    public data class ToolPending(
        public val events: List<PendingRecord>,
    ) : AgentStateValue {
        init {
            require(events.any { it !is PendingAwaitRecord }) {
                "ToolPending requires at least one ordinary pending record."
            }
        }
    }

    @Serializable @SerialName("await_pending")
    public data class AwaitPending(public val events: List<PendingAwaitRecord>) : AgentStateValue {
        init {
            require(events.isNotEmpty())
        }
    }

    @Serializable
    @SerialName("tool_completed")
    public data object ToolCompleted : AgentStateValue

    @Serializable
    @SerialName("external_write")
    public data object ExternalWrite : AgentStateValue

    @Serializable
    @SerialName("compacting")
    public data object Compacting : AgentStateValue

    /**
     * One active Responses request. Started has no output stream.
     * Each other branch identifies one current output stream instance; retries and subsequent
     * output items receive fresh random markers. Deltas within that instance keep its marker.
     * Markers are neither ordered counters nor credentials; all Long values are representable.
     */
    @Serializable
    public sealed interface RequestResponse : AgentStateValue {
        @Serializable
        @SerialName("request_started")
        public data object Started : RequestResponse

        @Serializable
        @SerialName("request_message")
        public data class Message(public val nonce: Long) : RequestResponse

        @Serializable
        @SerialName("request_agent_message")
        public data class AgentMessage(public val nonce: Long) : RequestResponse

        @Serializable
        @SerialName("request_reasoning")
        public data class Reasoning(public val nonce: Long) : RequestResponse

        @Serializable
        @SerialName("request_tool_call")
        public data class ToolCall(public val nonce: Long) : RequestResponse

        @Serializable
        @SerialName("request_unknown")
        public data class Unknown(public val nonce: Long) : RequestResponse
    }
}
