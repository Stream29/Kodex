package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.ResponseItem
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** A new question for the direct parent. The corresponding Ask lives on the child's timeline. */
@Serializable
@SerialName("IndexEvent.Steer.SubagentAsk")
public data class StableSubagentAskEvent(
    @SerialName("child_agent_id") public val childAgentId: AgentId,
    @SerialName("ask_id") public val askId: AskId,
    @SerialName("expected_epoch") public val expectedEpoch: RevertClock,
) : IndexEvent.Steer {
    public val askAddress: String get() = "$childAgentId:$askId"

    public val notice: String get() =
        "Subagent #$childAgentId asked you a question (Ask $askAddress, epoch ${expectedEpoch.value}). " +
            "Read it with `kodex ask get $askAddress` and answer with " +
            "`kodex ask answer $askAddress --expected-epoch ${expectedEpoch.value} --json ...`."

    public fun toResponseHistoryItems(): List<ResponseItem.HistoryItem> =
        listOf(ResponseItem.Message(role = MessageRole.User, content = listOf(ContentItem.InputText(notice))))
}

/** Notification and History Index anchor for the direct parent, not a result or acceptance. */
@Serializable
@SerialName("IndexEvent.Steer.SubagentCompleted")
public data class StableSubagentCompletedEvent(
    @SerialName("child_agent_id") public val childAgentId: AgentId,
    public val outcome: AgentCompletionOutcome = AgentCompletionOutcome.Success,
    @SerialName("error_message") public val errorMessage: String? = null,
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("completion_event_id")
    public val completionEventId: String? = null,
) : IndexEvent.Steer {
    public val notice: String get() = when (outcome) {
        AgentCompletionOutcome.Success -> "Subagent #$childAgentId completed (success)"
        AgentCompletionOutcome.Failure -> buildString {
            append("Subagent #$childAgentId failed")
            if (!errorMessage.isNullOrBlank()) append('\n').append(errorMessage)
        }
    }

    public fun toResponseHistoryItems(): List<ResponseItem.HistoryItem> =
        listOf(ResponseItem.Message(role = MessageRole.User, content = listOf(ContentItem.InputText(notice))))
}
