package io.github.stream29.kodex.rpc.models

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
    public val rootAgentId: AgentId
    public val agentId: AgentId

    /**
     * Emitted immediately when a new unanswered [AskUserEntry] is appended to [agentId]'s
     * `AskUserSnapshot` via `AgentRuntimeRpc.createAskUser` (`kodex ask create`), without waiting
     * for the Agent turn to stop.
     */
    @Serializable
    @SerialName("ask_user_created")
    public data class AskUserCreated(
        override val rootAgentId: AgentId,
        public val entry: AskUserEntry,
        @Required override val agentId: AgentId = rootAgentId,
    ) : Notification

    /** A persisted Agent stopped with an assistant message or final error. */
    @Serializable
    public sealed interface Stop : Notification {

        /** The assistant message responsible for this stop, not an arbitrary historical message. */
        @Serializable
        @SerialName("stop_assistant_message")
        public data class AssistantMessage(
            override val rootAgentId: AgentId,
            public val message: StableAssistantMessage,
            @Required override val agentId: AgentId = rootAgentId,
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
            override val rootAgentId: AgentId,
            public val message: String?,
            @Required override val agentId: AgentId = rootAgentId,
        ) : Stop
    }
}
