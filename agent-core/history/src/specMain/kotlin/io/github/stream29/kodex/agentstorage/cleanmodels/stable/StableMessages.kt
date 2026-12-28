package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.openai.AgentMessageInputContent
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponseItemId
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Stable user content; the OpenAI role is fixed during projection. */
@Serializable
@SerialName("IndexEvent.Steer.UserMessage")
public data class StableUserMessage(
    public val content: List<ContentItem>,
    @SerialName("author_agent_id")
    public val authorAgentId: AgentId? = null,
    @SerialName("author_name")
    public val authorName: String? = null,
) : IndexEvent.Steer, CompactionRetainedItem {
    public fun toResponseHistoryItems(): List<ResponseItem.HistoryItem> =
        listOf(
            ResponseItem.Message(
                role = MessageRole.User,
                content = content,
            ),
        )
}

@Serializable
public sealed interface AssistantMessage : IndexCommit, HistoryIndexEvent, CompactionRetainedItem {
    public val content: List<ContentItem>
    public val id: ResponseItemId?
    public val phase: MessagePhase?
    public val alertKind: String?

    @Serializable
    @SerialName("AssistantMessage.Commentary")
    public data class Commentary(
        override val content: List<ContentItem>,
        override val id: ResponseItemId? = null,
        @SerialName("alert_kind") override val alertKind: String? = null,
    ) : AssistantMessage {
        override val phase: MessagePhase get() = MessagePhase.Commentary
    }

    @Serializable
    @SerialName("AssistantMessage.Final")
    public data class Final(
        override val content: List<ContentItem>,
        override val id: ResponseItemId? = null,
        override val phase: MessagePhase? = null,
        @SerialName("alert_kind") override val alertKind: String? = null,
    ) : AssistantMessage {
        init { require(phase != MessagePhase.Commentary) }
    }

    public val text: String
        get() = content.mapNotNull { part ->
            when (part) {
                is ContentItem.InputText -> part.text
                is ContentItem.OutputText -> part.text
                is ContentItem.InputImage -> null
            }
        }.joinToString(separator = "")

    public fun toResponseHistoryItems(): List<ResponseItem.HistoryItem> =
        if (content.isEmpty()) emptyList() else listOf(
            ResponseItem.Message(
                id = id,
                role = MessageRole.Assistant,
                content = content,
                phase = phase,
            ),
        )
}

/** Stable inter-Agent delivery fields. */
@Serializable
@SerialName("IndexEvent.Steer.AgentMessage")
public data class StableAgentMessage(
    public val author: String,
    public val recipient: String,
    public val content: List<AgentMessageInputContent>,
) : IndexEvent.Steer {
    public fun toResponseHistoryItems(): List<ResponseItem.HistoryItem> =
        listOf(
            ResponseItem.AgentMessage(
                author = author,
                recipient = recipient,
                content = content,
            ),
        )
}
