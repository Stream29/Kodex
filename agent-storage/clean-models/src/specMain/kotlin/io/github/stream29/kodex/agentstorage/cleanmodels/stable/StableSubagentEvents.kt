package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.ResponseItem
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Parent History Index anchor. Creation alone does not start or steer a parent turn. */
@Serializable
@SerialName("event_subagent_created")
public data class StableSubagentCreatedEvent(
    @SerialName("child_agent_id") public val childAgentId: AgentId,
    @SerialName("child_name") public val childName: String = "",
    public val prompt: String = "",
) : CompactionRetainedItem, AgentCommit.ConversationMessage {
    public val notice: String get() = if (childName.isEmpty()) modelNotice else "Subagent $childName created"
    private val modelNotice: String get() = "Subagent #$childAgentId created"

    public fun toResponseHistoryItems(): List<ResponseItem.HistoryItem> =
        listOf(ResponseItem.Message(role = MessageRole.Developer, content = listOf(ContentItem.InputText(modelNotice))))
}

/** Notification and History Index anchor for the direct parent, not a result or acceptance. */
@Serializable
@SerialName("event_subagent_completed")
public data class StableSubagentCompletedEvent(
    @SerialName("child_agent_id") public val childAgentId: AgentId,
    public val outcome: AgentCompletionOutcome = AgentCompletionOutcome.Success,
    @SerialName("error_message") public val errorMessage: String? = null,
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("completion_event_id")
    public val completionEventId: String? = null,
) : IndexCommit, AgentCommit.Steerable {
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
