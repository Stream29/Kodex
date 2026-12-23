package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.ResponseItem
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
public sealed interface IndexEvent : IndexCommit, HistoryIndexEvent {
    @Serializable
    public sealed interface Steer : IndexEvent, AgentCommit.Steerable {
        @Serializable
        @SerialName("IndexEvent.Steer.TurnAborted")
        public data class TurnAborted(
            @SerialName("abort_reason") public val abortReason: TurnAbortReason,
            public val message: String? = null,
            @SerialName("raw_stop_reason") public val rawStopReason: String? = null,
        ) : Steer
    }

    @Serializable
    public sealed interface NoSteer : IndexEvent {
        @OptIn(ExperimentalSerializationApi::class)
        @Serializable
        @SerialName("IndexEvent.NoSteer.ProgressNote")
        public data class ProgressNote(
            public val message: String,
            @EncodeDefault(EncodeDefault.Mode.NEVER) @SerialName("system_notice") public val systemNotice: Boolean = false,
        ) : NoSteer, CompactionRetainedItem

        @Serializable
        @SerialName("IndexEvent.NoSteer.FailureNotice")
        public data class FailureNotice(public val message: String) : NoSteer

        @Serializable
        @SerialName("IndexEvent.NoSteer.CompactionRejected")
        public data class CompactionRejected(
            public val message: String,
            public val compaction: ManualCompactionResult,
        ) : NoSteer {
            init { require(compaction.status != ManualCompactionResult.Status.Committed) }
        }

        /** Indexed work item. Creation alone does not start or steer a parent turn. */
        @Serializable
        @SerialName("IndexEvent.NoSteer.SubagentCreated")
        public data class SubagentCreated(
            @SerialName("child_agent_id") override val childAgentId: AgentId,
            @SerialName("child_name") public val childName: String = "",
            public val prompt: String = "",
        ) : NoSteer, CompactionRetainedItem, SubagentHistoryCommit {
            public val notice: String get() = if (childName.isEmpty()) modelNotice else "Subagent $childName created"
            private val modelNotice: String get() = "Subagent #$childAgentId created"

            public fun toResponseHistoryItems(): List<ResponseItem.HistoryItem> =
                listOf(ResponseItem.Message(role = MessageRole.Developer, content = listOf(ContentItem.InputText(modelNotice))))
        }

        /** Stable developer content; the OpenAI role is fixed during projection. */
        @Serializable
        @SerialName("IndexEvent.NoSteer.LegacyDeveloperMessage")
        public data class LegacyDeveloperMessage(
            public val content: List<ContentItem>,
        ) : NoSteer {
            public fun toResponseHistoryItems(): List<ResponseItem.HistoryItem> =
                listOf(
                    ResponseItem.Message(
                        role = MessageRole.Developer,
                        content = content,
                    ),
                )
        }
    }
}

public expect fun IndexEvent.NoSteer.ProgressNote.formatRetainedProgressNote(): String?
public expect fun progressNoteProblem(message: String): String?
