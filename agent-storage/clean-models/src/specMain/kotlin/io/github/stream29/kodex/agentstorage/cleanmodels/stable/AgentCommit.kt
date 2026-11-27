@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlin.time.Instant

/**
 * Storage commit family grouping fine-grained [AgentCommitType] entries.
 */
@Serializable
public enum class AgentCommitFamily {
    Index,
    Work,
    Settings,
    LlmRequestMeta,
    Unstable,
    Steer,
    AskUser,
}

/**
 * Fine-grained persisted commit discriminator matching `agent_commits.type`.
 */
@Serializable
public enum class AgentCommitType(
    public val wireName: String,
    public val family: AgentCommitFamily,
) {
    @SerialName("user_message")
    UserMessage("user_message", AgentCommitFamily.Index),

    @SerialName("assistant_message_commentary")
    AssistantMessageCommentary("assistant_message_commentary", AgentCommitFamily.Index),

    @SerialName("assistant_message_final")
    AssistantMessageFinal("assistant_message_final", AgentCommitFamily.Index),

    @SerialName("developer_message")
    DeveloperMessage("developer_message", AgentCommitFamily.Index),

    @SerialName("agent_message")
    AgentMessage("agent_message", AgentCommitFamily.Index),

    @SerialName("event_ask_user")
    EventAskUser("event_ask_user", AgentCommitFamily.Index),

    @SerialName("event_schedule")
    EventSchedule("event_schedule", AgentCommitFamily.Index),

    @SerialName("event_terminal_exited")
    EventTerminalExited("event_terminal_exited", AgentCommitFamily.Work),

    @SerialName("event_subagent_created")
    EventSubagentCreated("event_subagent_created", AgentCommitFamily.Index),

    @SerialName("event_subagent_completed")
    EventSubagentCompleted("event_subagent_completed", AgentCommitFamily.Index),

    @SerialName("tool_command_execution")
    ToolCommandExecution("tool_command_execution", AgentCommitFamily.Work),

    @SerialName("tool_await_event")
    ToolAwaitEvent("tool_await_event", AgentCommitFamily.Work),

    @SerialName("tool_patch")
    ToolPatch("tool_patch", AgentCommitFamily.Work),

    @SerialName("tool_read_media")
    ToolReadMedia("tool_read_media", AgentCommitFamily.Work),

    @SerialName("tool_json")
    ToolJson("tool_json", AgentCommitFamily.Work),

    @SerialName("tool_text")
    ToolText("tool_text", AgentCommitFamily.Work),

    @SerialName("tool_custom")
    ToolCustom("tool_custom", AgentCommitFamily.Work),

    @SerialName("tool_invalid_call")
    ToolInvalidCall("tool_invalid_call", AgentCommitFamily.Work),

    @SerialName("tool_server_search")
    ToolServerSearch("tool_server_search", AgentCommitFamily.Work),

    @SerialName("tool_hosted_web_search")
    ToolHostedWebSearch("tool_hosted_web_search", AgentCommitFamily.Work),

    @SerialName("tool_hosted_image_generation")
    ToolHostedImageGeneration("tool_hosted_image_generation", AgentCommitFamily.Work),

    @SerialName("reasoning")
    Reasoning("reasoning", AgentCommitFamily.Work),

    @SerialName("plan_update")
    PlanUpdate("plan_update", AgentCommitFamily.Index),

    @SerialName("compaction_replay")
    CompactionReplay("compaction_replay", AgentCommitFamily.Index),

    @SerialName("llm_request_meta_legacy")
    LlmRequestMetaLegacy("llm_request_meta_legacy", AgentCommitFamily.LlmRequestMeta),

    @SerialName("llm_request_meta_initialization")
    LlmRequestMetaInitialization("llm_request_meta_initialization", AgentCommitFamily.LlmRequestMeta),

    @SerialName("llm_request_meta_compaction")
    LlmRequestMetaCompaction("llm_request_meta_compaction", AgentCommitFamily.LlmRequestMeta),

    @SerialName("llm_request_meta_response")
    LlmRequestMetaResponse("llm_request_meta_response", AgentCommitFamily.LlmRequestMeta),

    @SerialName("settings_snapshot")
    SettingsSnapshot("settings_snapshot", AgentCommitFamily.Settings),

    @SerialName("unstable_snapshot")
    UnstableSnapshot("unstable_snapshot", AgentCommitFamily.Unstable),

    @SerialName("steer_snapshot")
    SteerSnapshot("steer_snapshot", AgentCommitFamily.Steer),

    @SerialName("ask_user_snapshot")
    AskUserSnapshot("ask_user_snapshot", AgentCommitFamily.AskUser);

    public companion object {
        private val byWireName: Map<String, AgentCommitType> =
            AgentCommitType.entries.associateBy { it.wireName }

        public val All: Set<AgentCommitType> = entries.toSet()

        public val IndexTypes: Set<AgentCommitType> = entries.filter { it.family == AgentCommitFamily.Index }.toSet()

        public val TurnStartBoundaryTypes: Set<AgentCommitType> = setOf(
            UserMessage,
            EventAskUser,
            EventSchedule,
            EventSubagentCompleted,
            EventTerminalExited,
            AssistantMessageCommentary,
            AssistantMessageFinal,
        )

        public val CompactionRetainedTypes: Set<AgentCommitType> = setOf(
            UserMessage,
            EventAskUser,
            EventSchedule,
            PlanUpdate,
            EventSubagentCreated,
        )

        public val WorkTypes: Set<AgentCommitType> = entries.filter { it.family == AgentCommitFamily.Work }.toSet()

        public val CleanEventTypes: Set<AgentCommitType> = IndexTypes + WorkTypes

        public val LlmRequestMetaTypes: Set<AgentCommitType> =
            entries.filter { it.family == AgentCommitFamily.LlmRequestMeta }.toSet()

        public val SettingsTypes: Set<AgentCommitType> = setOf(SettingsSnapshot)
        public val UnstableTypes: Set<AgentCommitType> = setOf(UnstableSnapshot)
        public val SteerTypes: Set<AgentCommitType> = setOf(SteerSnapshot)
        public val AskUserTypes: Set<AgentCommitType> = setOf(AskUserSnapshot)

        public fun fromWireName(wireName: String): AgentCommitType =
            byWireName[wireName] ?: throw IllegalArgumentException("Unknown AgentCommitType wireName: $wireName")
    }
}

/**
 * Atomic persisted commit unit in an Agent's commit history.
 */
@Serializable
public sealed interface AgentCommit {
    /** Text-like clean events that can be read independently of a tool disclosure. */
    @Serializable
    public sealed interface ConversationMessage : AgentCommit

    /** Input that can be delivered to an Agent during a logical turn. */
    @Serializable
    public sealed interface Steerable : ConversationMessage

    /** Completed tool interactions that can be produced by a tool handler. */
    @Serializable
    public sealed interface CompletedTool : AgentCommit

    public val commitType: AgentCommitType
        get() = when (this) {
            is StableUserMessage -> AgentCommitType.UserMessage
            is StableAskUserEvent -> AgentCommitType.EventAskUser
            is StableScheduleEvent -> AgentCommitType.EventSchedule
            is StableTerminalExitedEvent -> AgentCommitType.EventTerminalExited
            is StableSubagentCreatedEvent -> AgentCommitType.EventSubagentCreated
            is StableSubagentCompletedEvent -> AgentCommitType.EventSubagentCompleted
            is StableAssistantMessage -> when (phase) {
                MessagePhase.Commentary -> AgentCommitType.AssistantMessageCommentary
                MessagePhase.FinalAnswer, null -> AgentCommitType.AssistantMessageFinal
            }
            is StableDeveloperMessage -> AgentCommitType.DeveloperMessage
            is StableAgentMessage -> AgentCommitType.AgentMessage
            is StablePlanUpdate -> AgentCommitType.PlanUpdate
            is StableContextCompaction -> AgentCommitType.CompactionReplay
            is StableReasoning -> AgentCommitType.Reasoning
            is StableCommandExecution -> AgentCommitType.ToolCommandExecution
            is StableAwait -> AgentCommitType.ToolAwaitEvent
            is StablePatch -> AgentCommitType.ToolPatch
            is StableReadMedia -> AgentCommitType.ToolReadMedia
            is StableInvalidToolCall -> AgentCommitType.ToolInvalidCall
            is StableServerToolSearch -> AgentCommitType.ToolServerSearch
            is StableWebSearchCall -> AgentCommitType.ToolHostedWebSearch
            is StableImageGenerationCall -> AgentCommitType.ToolHostedImageGeneration
            is StableJsonTool -> AgentCommitType.ToolJson
            is StableTextTool -> AgentCommitType.ToolText
            is StableCustomTool -> AgentCommitType.ToolCustom
            is KodexAgentSettings -> AgentCommitType.SettingsSnapshot
            is LlmRequestMeta.Legacy -> AgentCommitType.LlmRequestMetaLegacy
            is LlmRequestMeta.Initialization -> AgentCommitType.LlmRequestMetaInitialization
            is LlmRequestMeta.Compaction -> AgentCommitType.LlmRequestMetaCompaction
            is LlmRequestMeta.Response -> AgentCommitType.LlmRequestMetaResponse
            is UnstableSnapshot -> AgentCommitType.UnstableSnapshot
            is SteerSnapshot -> AgentCommitType.SteerSnapshot
            is AskUserSnapshot -> AgentCommitType.AskUserSnapshot
        }
}

/**
 * One [AgentCommit] paired with its logical storage [index] and creation [createdAt] timestamp.
 */
@Serializable
public data class IndexedAgentCommit(
    public val index: Int,
    public val commit: AgentCommit,
    public val createdAt: Instant = Instant.DISTANT_PAST,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is IndexedAgentCommit) return false
        if (index != other.index) return false
        if (commit != other.commit) return false
        if (createdAt != Instant.DISTANT_PAST && other.createdAt != Instant.DISTANT_PAST && createdAt != other.createdAt) {
            return false
        }
        return true
    }

    override fun hashCode(): Int {
        var result = index
        result = 31 * result + commit.hashCode()
        return result
    }
}

/**
 * Persisted snapshot of pending unstable events at a logical storage index.
 */
@Serializable
@SerialName("unstable")
public data class UnstableSnapshot(
    public val events: List<PendingRecord>,
) : AgentCommit

/**
 * Persisted snapshot of unconsumed steerable events at a logical storage index.
 */
@Serializable
@SerialName("steer")
public data class SteerSnapshot(
    public val events: List<AgentCommit.Steerable>,
) : AgentCommit

private val UnstableEventListSerializer: KSerializer<List<PendingRecord>> =
    ListSerializer(PendingRecord.serializer())

private val SteerableEventListSerializer: KSerializer<List<AgentCommit.Steerable>> =
    ListSerializer(AgentCommit.Steerable.serializer())

private val AskUserEntryListSerializer: KSerializer<List<AskUserEntry>> =
    ListSerializer(AskUserEntry.serializer())

/**
 * Encodes the payload JSON stored in `agent_commits.payload_json` and `.kodex/sessions` mirror files.
 */
public fun AgentCommit.encodePayloadJson(json: Json = OpenAiJsonCodec): String =
    when (this) {
        is IndexCommit -> json.encodeToString(IndexCommit.serializer(), this)
        is WorkCommit -> json.encodeToString(WorkCommit.serializer(), this)
        is KodexAgentSettings -> json.encodeToString(KodexAgentSettings.serializer(), this)
        is LlmRequestMeta -> json.encodeToString(LlmRequestMeta.serializer(), this)
        is UnstableSnapshot -> json.encodeToString(UnstableEventListSerializer, events)
        is SteerSnapshot -> json.encodeToString(SteerableEventListSerializer, events)
        is AskUserSnapshot -> json.encodeToString(AskUserEntryListSerializer, entries)
    }

/**
 * Decodes `agent_commits.payload_json` for this [AgentCommitType].
 */
public fun AgentCommitType.decodePayloadJson(
    payloadJson: String,
    json: Json = OpenAiJsonCodec,
): AgentCommit {
    val decoded: AgentCommit = when (this) {
        in AgentCommitType.IndexTypes -> json.decodeFromString(IndexCommit.serializer(), payloadJson)
        in AgentCommitType.WorkTypes -> json.decodeFromString(WorkCommit.serializer(), payloadJson)
        AgentCommitType.SettingsSnapshot -> json.decodeFromString(KodexAgentSettings.serializer(), payloadJson)
        AgentCommitType.LlmRequestMetaLegacy ->
            json.decodeFromString(LlmRequestMeta.Legacy.serializer(), payloadJson)
        AgentCommitType.LlmRequestMetaInitialization ->
            json.decodeFromString(LlmRequestMeta.Initialization.serializer(), payloadJson)
        AgentCommitType.LlmRequestMetaCompaction ->
            json.decodeFromString(LlmRequestMeta.Compaction.serializer(), payloadJson)
        AgentCommitType.LlmRequestMetaResponse ->
            json.decodeFromString(LlmRequestMeta.Response.serializer(), payloadJson)
        AgentCommitType.UnstableSnapshot -> UnstableSnapshot(json.decodeFromString(UnstableEventListSerializer, payloadJson))
        AgentCommitType.SteerSnapshot -> SteerSnapshot(json.decodeFromString(SteerableEventListSerializer, payloadJson))
        AgentCommitType.AskUserSnapshot -> AskUserSnapshot(json.decodeFromString(AskUserEntryListSerializer, payloadJson))
        else -> error("Unhandled AgentCommitType: $this")
    }
    require(decoded.commitType == this) {
        "Commit payload type mismatch: expected $wireName, decoded ${decoded.commitType.wireName}"
    }
    return decoded
}
