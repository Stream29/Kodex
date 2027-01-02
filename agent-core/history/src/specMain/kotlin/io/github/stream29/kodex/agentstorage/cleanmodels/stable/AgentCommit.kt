package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlin.time.Instant

/** PostgreSQL commit_type. Leaf names belong to the payload discriminator. */
@Serializable
public enum class CommitType(public val wireName: String) {
    @SerialName("IndexEvent.Steer") IndexEventSteer("IndexEvent.Steer"),
    @SerialName("IndexEvent.NoSteer") IndexEventNoSteer("IndexEvent.NoSteer"),
    @SerialName("AssistantMessage.Commentary") AssistantMessageCommentary("AssistantMessage.Commentary"),
    @SerialName("AssistantMessage.Final") AssistantMessageFinal("AssistantMessage.Final"),
    @SerialName("CompactionPoint") CompactionPoint("CompactionPoint"),
    @SerialName("Continuation") Continuation("Continuation"),
    @SerialName("Completed.Success") CompletedSuccess("Completed.Success"),
    @SerialName("Completed.Failure") CompletedFailure("Completed.Failure"),
    @SerialName("Resume") Resume("Resume"),
    @SerialName("Work.CompletedTool") WorkCompletedTool("Work.CompletedTool"),
    @SerialName("Work.Event") WorkEvent("Work.Event"),
    @SerialName("Work.Reasoning") WorkReasoning("Work.Reasoning"),
    @SerialName("Work.Unknown") WorkUnknown("Work.Unknown"),
    @SerialName("Snapshot.LlmSettings") SnapshotLlmSettings("Snapshot.LlmSettings"),
    @SerialName("Snapshot.PendingTools") SnapshotPendingTools("Snapshot.PendingTools"),
    @SerialName("Snapshot.AskUser") SnapshotAskUser("Snapshot.AskUser"),
    @SerialName("Log.ProviderRequest") LogProviderRequest("Log.ProviderRequest"),
    @SerialName("Log.Other") LogOther("Log.Other");

    public val isLifecycleDecision: Boolean
        get() = this == CompletedSuccess || this == CompletedFailure || this == Resume

    public companion object {
        private val byWireName = entries.associateBy { it.wireName }
        public fun fromWireName(wireName: String): CommitType =
            requireNotNull(byWireName[wireName]) { "Unknown commit_type: $wireName" }

        public val IndexCommitTypes: Set<CommitType> = setOf(
            IndexEventSteer, IndexEventNoSteer, AssistantMessageCommentary, AssistantMessageFinal, CompactionPoint,
        )
        public val WorkCommitTypes: Set<CommitType> = setOf(WorkCompletedTool, WorkEvent, WorkReasoning, WorkUnknown)
        public val StateHistoryCommitTypes: Set<CommitType> =
            IndexCommitTypes - IndexEventNoSteer - CompactionPoint + WorkCommitTypes + CompletedSuccess + CompletedFailure + Resume
        public val NonMainTrackCommitTypes: Set<CommitType> =
            setOf(IndexEventNoSteer, SnapshotAskUser, LogProviderRequest, LogOther)
        public val DisplayStreamInvalidatingTypes: Set<CommitType> = entries.toSet() - NonMainTrackCommitTypes
    }
}

/** A work record or index entry visible in history. Checkpoints expose only their cut. */
@Serializable
public sealed interface HistoryDisplayEvent

/** Index events, assistant messages and [CompactionCut], never a full [CompactionPoint]. */
@Serializable
public sealed interface HistoryIndexEvent : HistoryDisplayEvent

@Serializable
public sealed interface AgentCommit {
    @Serializable
    public sealed interface Steerable : AgentCommit

    @Serializable
    public sealed interface CompletedTool : WorkCommit

    public val commitType: CommitType
        get() = when (this) {
            is IndexEvent.Steer -> CommitType.IndexEventSteer
            is IndexEvent.NoSteer -> CommitType.IndexEventNoSteer
            is AssistantMessage.Commentary -> CommitType.AssistantMessageCommentary
            is AssistantMessage.Final -> CommitType.AssistantMessageFinal
            is CompactionPoint -> CommitType.CompactionPoint
            is Continuation -> CommitType.Continuation
            is Completed.Success -> CommitType.CompletedSuccess
            is Completed.Failure -> CommitType.CompletedFailure
            is Resume -> CommitType.Resume
            is CompletedTool -> CommitType.WorkCompletedTool
            is StableScriptRunExitedEvent, is Work.Event -> CommitType.WorkEvent
            is StableReasoning -> CommitType.WorkReasoning
            is UnknownWork -> CommitType.WorkUnknown
            is KodexAgentSettings -> CommitType.SnapshotLlmSettings
            is Snapshot.PendingTools -> CommitType.SnapshotPendingTools
            is Snapshot.AskUser -> CommitType.SnapshotAskUser
            is LlmRequestMeta -> CommitType.LogProviderRequest
            is StableGeminiModelSteps, is StableRetry, is StableResponsesObservation, is ArchivedLog -> CommitType.LogOther
        }
}

@Serializable
public data class IndexedAgentCommit(
    public val commitIndex: Long,
    public val commit: AgentCommit,
    public val createdAt: Instant = Instant.DISTANT_PAST,
    public val partIndex: Int = 0,
) {
    init {
        require(commitIndex > 0L && partIndex >= 0)
    }

    public val position: HistoryPosition get() = HistoryPosition(commitIndex, partIndex)
}

@Serializable
public data class HistoryPosition(public val commitIndex: Long, public val partIndex: Int) : Comparable<HistoryPosition> {
    init {
        require(commitIndex > 0L && partIndex >= 0)
    }

    override fun compareTo(other: HistoryPosition): Int =
        commitIndex.compareTo(other.commitIndex).takeIf { it != 0 } ?: partIndex.compareTo(other.partIndex)
}

public expect fun AgentCommit.encodePayloadJson(json: Json = OpenAiJsonCodec): String
public expect fun CommitType.decodePayloadJson(payloadJson: String, json: Json = OpenAiJsonCodec): AgentCommit
public expect fun String.sanitizePostgresText(): String

/**
 * Encodes this commit payload as a sanitized JSON tree using [json] (defaulting to [OpenAiJsonCodec]).
 *
 * Strips the top-level `"name"` field for [KodexAgentSettings] and recursively replaces real NUL
 * (`\u0000`) characters with `\uFFFD` in object keys and string values.
 */
public expect fun AgentCommit.encodePayloadJsonElement(json: Json = OpenAiJsonCodec): JsonElement
