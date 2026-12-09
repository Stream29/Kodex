package io.github.stream29.kodex.rpc.models

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import kotlinx.serialization.Required
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Backend-produced events for frontend-local notification Hooks.
 *
 * These are transient observations, not current state, replayable history, or control requests.
 * Hook results do not affect backend execution.
 */
@Serializable
public sealed interface Notification {
    public val rootAgentId: AgentId
    public val agentId: AgentId

    public val hookType: NotificationHookType
        get() = when (this) {
            is AskUserCreated -> NotificationHookType.AskUserCreated
            is Stop.AssistantMessage -> NotificationHookType.StopAssistantMessage
            is Stop.UnhandledError -> NotificationHookType.StopUnhandledError
        }

    /**
     * Emitted immediately when a new unanswered [AskUserEntry] is appended to [agentId]'s
     * `AskUserSnapshot` (`kodex ask create` or ACP native `ask_question`).
     */
    @Serializable
    @SerialName("ask_user_created")
    public data class AskUserCreated(
        public override val rootAgentId: AgentId,
        public val entry: AskUserEntry,
        @Required public override val agentId: AgentId = rootAgentId,
    ) : Notification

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
