package io.github.stream29.kodex.rpc.models

import io.github.stream29.kodex.acp.contract.AcpSessionStateValue
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Instant

@Serializable
public data class AwaitEventsResult(
    public val triggered: List<AwaitTriggeredEvent>,
    @SerialName("timed_out") public val timedOut: Boolean,
    public val timestamp: Instant,
)

@Serializable
public sealed interface AwaitTriggeredEvent {
    @Serializable
    @SerialName("terminal_exited")
    public data class TerminalExited(
        @SerialName("terminal_id") public val terminalId: EnvironmentTerminalRef,
        public val status: EnvironmentTerminalStatus,
        @SerialName("exit_code") public val exitCode: Int?,
    ) : AwaitTriggeredEvent

    @Serializable
    @SerialName("acp_session_stopped")
    public data class AcpSessionStopped(
        @SerialName("acp_session_id") public val acpSessionId: Int,
        public val state: AcpSessionStateValue,
        @SerialName("turn_id") public val turnId: String?,
        @SerialName("stop_reason") public val stopReason: String?,
        @SerialName("latest_seq") public val latestSeq: Int,
    ) : AwaitTriggeredEvent

    @Serializable
    @SerialName("agent_stopped")
    public data class AgentStopped(
        @SerialName("agent_id") public val agentId: Int,
        public val state: AwaitAgentPhase,
        @SerialName("cache_nonce") public val cacheNonce: Long,
    ) : AwaitTriggeredEvent

    @Serializable
    @SerialName("ask_user_answered")
    public data class AskUserAnswered(
        @SerialName("agent_id") public val agentId: Int,
        @SerialName("ask_id") public val askId: Int,
        public val response: RequestUserInputResponse,
    ) : AwaitTriggeredEvent
}

/** State for lifecycle observers, without tool arguments or active output identifiers. */
@Serializable
public enum class AwaitAgentPhase {
    @SerialName("empty") Empty,
    @SerialName("user_message") UserMessage,
    @SerialName("assistant_message") AssistantMessage,
    @SerialName("tool_pending") ToolPending,
    @SerialName("tool_completed") ToolCompleted,
    @SerialName("external_write") ExternalWrite,
    @SerialName("compacting") Compacting,
    @SerialName("request_response") RequestResponse,
}
