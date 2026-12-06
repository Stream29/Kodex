package io.github.stream29.kodex.rpc.models

import io.github.stream29.kodex.acp.contract.AcpAskUserEntry
import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Required

/**
 * Backend-produced events for frontend-local notification Hooks.
 *
 * These are transient observations, not current state, replayable history, or control requests.
 * Hook results do not affect backend execution. No event ID, acknowledgement or cache nonce
 * is introduced; publication and frontend Hook execution are not implemented here.
 */
@Serializable
public sealed interface Notification {
    /** Built-in Agent IDs; ACP sessions have their own identity. */
    public val rootAgentId: AgentId? get() = null
    public val agentId: AgentId? get() = null

    /** Selects existing hook configuration without conflating ACP and built-in payloads. */
    public val hookType: NotificationHookType
        get() = when (this) {
            is AskUserCreated, is AcpAskUserCreated -> NotificationHookType.AskUserCreated
            is Stop.AssistantMessage -> NotificationHookType.StopAssistantMessage
            is Stop.UnhandledError -> NotificationHookType.StopUnhandledError
            is AcpSessionStopped -> when (outcome) {
                is AcpSessionStopped.Outcome.TurnCompleted -> NotificationHookType.StopAssistantMessage
                is AcpSessionStopped.Outcome.AwaitingAnswer -> NotificationHookType.AskUserCreated
                is AcpSessionStopped.Outcome.TurnFailed -> NotificationHookType.StopUnhandledError
            }
        }

    /**
     * Emitted immediately when a new unanswered [AskUserEntry] is appended to [agentId]'s
     * `AskUserSnapshot` via `AgentRuntimeRpc.createAskUser` (`kodex ask create`), without waiting
     * for the Agent turn to stop.
     */
    @Serializable
    @SerialName("ask_user_created")
    public data class AskUserCreated(
        public override val rootAgentId: AgentId,
        public val entry: AskUserEntry,
        @Required public override val agentId: AgentId = rootAgentId,
    ) : Notification

    /** Emitted at ask creation even when an ACP session has no active turn or bridge. */
    @Serializable
    @SerialName("acp_ask_user_created")
    public data class AcpAskUserCreated(
        @SerialName("acp_session_id") public val acpSessionId: AcpSessionId,
        public val entry: AcpAskUserEntry,
        @SerialName("turn_id") public val turnId: String? = null,
    ) : Notification {
        init {
            require(entry.answer == null) { "An ask-created notification must not contain answers." }
        }
    }

    /** An ACP turn stop projected for notification hooks, not an Agent or an answer request. */
    @Serializable
    @SerialName("acp_session_stopped")
    public data class AcpSessionStopped(
        @SerialName("acp_session_id") public val acpSessionId: Int,
        @SerialName("turn_id") public val turnId: String,
        public val outcome: Outcome,
    ) : Notification {
        init {
            require(acpSessionId >= 1) { "ACP session ID must be positive." }
        }

        @Serializable
        public sealed interface Outcome {
            @Serializable
            @SerialName("turn_completed")
            public data class TurnCompleted(
                @SerialName("stop_reason") public val stopReason: String,
                @SerialName("last_assistant_text") public val lastAssistantText: String? = null,
            ) : Outcome

            /** Only the question prompts are needed to notify; answers belong to the ACP session. */
            @Serializable
            @SerialName("awaiting_answer")
            public data class AwaitingAnswer(public val questions: List<String>) : Outcome

            @Serializable
            @SerialName("turn_failed")
            public data class TurnFailed(public val message: String) : Outcome
        }
    }

    /** A persisted Agent stopped with an assistant message or final error. */
    @Serializable
    public sealed interface Stop : Notification {
        public override val rootAgentId: AgentId
        public override val agentId: AgentId

        /** The assistant message responsible for this stop, not an arbitrary historical message. */
        @Serializable
        @SerialName("stop_assistant_message")
        public data class AssistantMessage(
            public override val rootAgentId: AgentId,
            public val message: StableAssistantMessage,
            @Required public override val agentId: AgentId = rootAgentId,
        ) : Stop

        /**
         * A non-cancellation error that finally terminated accepted Agent execution.
         *
         * Internal retries, ordinary tool failure results, auxiliary title failures and unrelated
         * global operations are not Agent stops. Original failures remain in the backend log
         * and the applicable RPC failure channel.
         *
         * [message] is diagnostic text, possibly absent, not an encoded RemoteException to restore.
         */
        @Serializable
        @SerialName("stop_unhandled_error")
        public data class UnhandledError(
            public override val rootAgentId: AgentId,
            public val message: String?,
            @Required public override val agentId: AgentId = rootAgentId,
        ) : Stop
    }
}
