package io.github.stream29.kodex.agentstorage.cleanmodels.unstable

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponseItemId
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Instant

/** `await_event` call with execution-only deadline and ACP turn anchors. */
@Serializable
@SerialName("await_event")
public data class PendingAwait(
    @SerialName("call_id")
    public override val callId: String,
    @SerialName("item_id")
    public override val itemId: ResponseItemId? = null,
    public val arguments: AwaitEventArguments,
    @SerialName("timeout_at")
    public val timeoutAt: Instant? = null,
    @SerialName("armed_for_agent_id")
    public val armedForAgentId: AgentId? = null,
    /** ACP session IDs mapped to the turn IDs observed when the wait was armed. */
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("acp_targets")
    public val acpTargets: Map<Int, String> = emptyMap(),
) : PendingToolCall {
    init {
        require((arguments.timeoutDelay != null) == (timeoutAt != null)) {
            "Pending await_event with timeout must carry its original timeout_at."
        }
        require(armedForAgentId == null || timeoutAt != null) {
            "Only pending await_event deadlines can be armed."
        }
    }

    public override val toolName: String = "await_event"
    public override val toolNamespace: String? = null

    public override fun toResponseHistoryItems(): List<ResponseItem.HistoryItem> =
        listOf(
            pendingFunctionCall(
                callId = callId,
                itemId = itemId,
                name = "await_event",
                serializer = AwaitEventArguments.serializer(),
                arguments = arguments,
            ),
        )
}
