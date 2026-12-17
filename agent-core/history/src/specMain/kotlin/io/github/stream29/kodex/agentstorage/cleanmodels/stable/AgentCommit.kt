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
 * Fine-grained persisted commit discriminator matching `agent_commits.type`.
 */
@Serializable
public enum class AgentCommitType(
    public val wireName: String,
) {
    @SerialName("user_message")
    UserMessage("user_message"),

    @SerialName("assistant_message_commentary")
    AssistantMessageCommentary("assistant_message_commentary"),

    @SerialName("assistant_message_final")
    AssistantMessageFinal("assistant_message_final"),

    @SerialName("developer_message")
    DeveloperMessage("developer_message"),

    @SerialName("agent_message")
    AgentMessage("agent_message"),

    @SerialName("event_ask_user")
    EventAskUser("event_ask_user"),

    @SerialName("event_schedule")
    EventSchedule("event_schedule"),

    @SerialName("event_terminal_exited")
    EventTerminalExited("event_terminal_exited"),

    @SerialName("event_subagent_created")
    EventSubagentCreated("event_subagent_created"),

    @SerialName("event_subagent_completed")
    EventSubagentCompleted("event_subagent_completed"),

    @SerialName("event_subagent_ask")
    EventSubagentAsk("event_subagent_ask"),

    @SerialName("tool_spawn_terminal")
    ToolSpawnTerminal("tool_spawn_terminal"),

    @SerialName("tool_await_event")
    ToolAwaitEvent("tool_await_event"),

    @SerialName("tool_patch")
    ToolPatch("tool_patch"),

    @SerialName("tool_read_media")
    ToolReadMedia("tool_read_media"),

    @SerialName("fallback_json_tool")
    FallbackJsonTool("fallback_json_tool"),

    @SerialName("acp_tool_call")
    AcpToolCall("acp_tool_call"),

    @SerialName("tool_invalid_call")
    ToolInvalidCall("tool_invalid_call"),

    @SerialName("tool_server_search")
    ToolServerSearch("tool_server_search"),

    @SerialName("tool_hosted_web_search")
    ToolHostedWebSearch("tool_hosted_web_search"),

    @SerialName("tool_hosted_image_generation")
    ToolHostedImageGeneration("tool_hosted_image_generation"),

    @SerialName("reasoning")
    Reasoning("reasoning"),

    @SerialName("plan_update")
    PlanUpdate("plan_update"),

    @SerialName("acp_plan_update")
    AcpPlanUpdate("acp_plan_update"),

    @SerialName("compaction_replay")
    CompactionReplay("compaction_replay"),

    @SerialName("summary_compaction")
    SummaryCompaction("summary_compaction"),

    @SerialName("switch_boundary")
    SwitchBoundary("switch_boundary"),

    @SerialName("switch_handoff")
    SwitchHandoff("switch_handoff"),

    @SerialName("turn_aborted")
    TurnAborted("turn_aborted"),

    @SerialName("agent_completed")
    AgentCompleted("agent_completed"),
    @SerialName("agent_reopened")
    AgentReopened("agent_reopened"),
    @SerialName("resume")
    Resume("resume"),

    @SerialName("llm_request_meta_usage")
    LlmRequestMetaUsage("llm_request_meta_usage"),

    @SerialName("llm_request_meta_initialization")
    LlmRequestMetaInitialization("llm_request_meta_initialization"),

    @SerialName("llm_request_meta_compaction")
    LlmRequestMetaCompaction("llm_request_meta_compaction"),

    @SerialName("llm_request_meta_response")
    LlmRequestMetaResponse("llm_request_meta_response"),

    @SerialName("settings_snapshot")
    SettingsSnapshot("settings_snapshot"),

    @SerialName("unstable_snapshot")
    UnstableSnapshot("unstable_snapshot"),

    @SerialName("ask_user_snapshot")
    AskUserSnapshot("ask_user_snapshot"),

    @SerialName("continuation")
    Continuation("continuation"),

    @SerialName("continuation_invalid")
    ContinuationInvalid("continuation_invalid"),

    @SerialName("retry")
    Retry("retry"),

    @SerialName("responses_observation")
    ResponsesObservation("responses_observation"),

    @SerialName("gemini_model_steps")
    GeminiModelSteps("gemini_model_steps"),

    @SerialName("error")
    Error("error"),

    @SerialName("message_commit")
    MessageCommit("message_commit");

    public companion object {
        private val byWireName: Map<String, AgentCommitType> =
            AgentCommitType.entries.associateBy { it.wireName }

        public val All: Set<AgentCommitType> = entries.toSet()

        public val IndexTypes: Set<AgentCommitType> = setOf(
            UserMessage, AssistantMessageCommentary, AssistantMessageFinal, DeveloperMessage, AgentMessage,
            EventAskUser, EventSchedule, EventSubagentCreated, EventSubagentCompleted, EventSubagentAsk,
            PlanUpdate, AcpPlanUpdate, CompactionReplay, SummaryCompaction, SwitchBoundary,
            TurnAborted, AgentCompleted, AgentReopened, Resume, Error,
        )

        public val CompactionCheckpointTypes: Set<AgentCommitType> = setOf(
            CompactionReplay,
            SummaryCompaction,
            SwitchBoundary,
        )

        public val TurnTerminalTypes: Set<AgentCommitType> = setOf(
            AssistantMessageFinal,
            TurnAborted,
            Error,
        )

        public val TurnStartBoundaryTypes: Set<AgentCommitType> = setOf(
            UserMessage,
            EventAskUser,
            EventSchedule,
            EventSubagentCompleted,
            EventSubagentAsk,
            EventTerminalExited,
            AssistantMessageCommentary,
            AssistantMessageFinal,
            TurnAborted,
            Error,
        )

        public val CompactionRetainedTypes: Set<AgentCommitType> = setOf(
            UserMessage,
            EventAskUser,
            EventSchedule,
            PlanUpdate,
            AcpPlanUpdate,
            EventSubagentCreated,
        )

        public val WorkTypes: Set<AgentCommitType> = setOf(
            EventTerminalExited, ToolSpawnTerminal, ToolAwaitEvent, ToolPatch, ToolReadMedia,
            FallbackJsonTool, AcpToolCall, ToolInvalidCall, ToolServerSearch, ToolHostedWebSearch,
            ToolHostedImageGeneration, Reasoning,
        )
        public val MessageCommitTypes: Set<AgentCommitType> = setOf(MessageCommit)
        public val WorkSpanTypes: Set<AgentCommitType> = WorkTypes + MessageCommitTypes

        public val CleanEventTypes: Set<AgentCommitType> = IndexTypes + WorkTypes

        /**
         * Rows eligible to determine the execution position of their commit group.
         * [EventSubagentCreated] is an index anchor; [SwitchBoundary] only changes replay.
         */
        public val StateHistoryTypes: Set<AgentCommitType> =
            CleanEventTypes - EventSubagentCreated - SwitchBoundary

        /** A completion marker or failed turn seals pending snapshots at or before its group. */
        public val PendingSealingTypes: Set<AgentCommitType> = setOf(AgentCompleted, Error, TurnAborted)

        /** Result rows can publish a completion event when selected from a newly written group. */
        public val ExecutionResultTypes: Set<AgentCommitType> = TurnTerminalTypes + AgentCompleted

        /** Explicit decisions override ordinary ordered output within the same group. */
        public val GroupDecisionTypes: Set<AgentCommitType> = PendingSealingTypes + Resume

        /**
         * Inbound steerable commit types eligible for ACP catch-up delivery after a verified watermark.
         * Strictly excludes assistant messages (including silent `FinalAnswer` closure commits).
         */
        public val InboundSteerTypes: Set<AgentCommitType> = setOf(
            UserMessage,
            AgentMessage,
            EventAskUser,
            EventSchedule,
            EventTerminalExited,
            EventSubagentCompleted,
            EventSubagentAsk,
        )

        public val LlmRequestMetaTypes: Set<AgentCommitType> = setOf(
            LlmRequestMetaUsage, LlmRequestMetaInitialization, LlmRequestMetaCompaction, LlmRequestMetaResponse,
        )

        public val SettingsTypes: Set<AgentCommitType> = setOf(SettingsSnapshot)
        public val UnstableTypes: Set<AgentCommitType> = setOf(UnstableSnapshot)
        public val AskUserTypes: Set<AgentCommitType> = setOf(AskUserSnapshot)
        public val NonMainTrackTypes: Set<AgentCommitType> =
            AskUserTypes + MessageCommitTypes + EventSubagentCreated + ResponsesObservation
        public val MainTrackTypes: Set<AgentCommitType> = All - NonMainTrackTypes
        public val ContinuationTypes: Set<AgentCommitType> = setOf(Continuation, ContinuationInvalid)

        /** A batch containing any of these types replaces the active provider display stream. */
        public val DisplayStreamInvalidatingTypes: Set<AgentCommitType> =
            CleanEventTypes + SettingsTypes + SwitchHandoff + ContinuationTypes + UnstableTypes

        /**
         * Persisted commit types providing execution evidence for ACP cold-start boundary
         * calculation. Excludes inbound steers, compaction checkpoints, settings,
         * initialization/compaction metadata, retries, continuations, and non-main tracks.
         */
        public val ExecutionEvidenceTypes: Set<AgentCommitType> =
            (CleanEventTypes - InboundSteerTypes - CompactionCheckpointTypes - NonMainTrackTypes - Resume) +
                UnstableTypes +
                setOf(LlmRequestMetaResponse, LlmRequestMetaUsage)

        /**
         * Model-output commit types that invalidate an earlier [StableContinuation] when committed
         * at a strictly greater commit index.
         */
        public val ContinuationInvalidatingTypes: Set<AgentCommitType> = setOf(
            AssistantMessageCommentary,
            AssistantMessageFinal,
            TurnAborted,
            Reasoning,
            AcpToolCall,
            AcpPlanUpdate,
            ToolHostedWebSearch,
            ToolHostedImageGeneration,
        )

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

    /** Completed tool interactions that can be produced by a local or hosted built-in tool handler. */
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
            is StableSubagentAskEvent -> AgentCommitType.EventSubagentAsk
            is StableAssistantMessage -> when (phase) {
                MessagePhase.Commentary -> AgentCommitType.AssistantMessageCommentary
                MessagePhase.FinalAnswer, null -> AgentCommitType.AssistantMessageFinal
            }
            is StableDeveloperMessage -> AgentCommitType.DeveloperMessage
            is StableAgentMessage -> AgentCommitType.AgentMessage
            is StablePlanUpdate -> AgentCommitType.PlanUpdate
            is StableAcpPlanUpdate -> AgentCommitType.AcpPlanUpdate
            is StableContextCompaction -> if (handoff != null) AgentCommitType.SwitchBoundary else AgentCommitType.CompactionReplay
            is StableSummaryCompaction -> if (handoff != null) AgentCommitType.SwitchBoundary else AgentCommitType.SummaryCompaction
            is StableSwitchHandoff -> AgentCommitType.SwitchHandoff
            is StableTurnAborted -> AgentCommitType.TurnAborted
            is StableAgentCompleted -> AgentCommitType.AgentCompleted
            is StableAgentReopened -> AgentCommitType.AgentReopened
            is StableResume -> AgentCommitType.Resume
            is StableReasoning -> AgentCommitType.Reasoning
            is StableSpawnTerminal -> AgentCommitType.ToolSpawnTerminal
            is StableAwait -> AgentCommitType.ToolAwaitEvent
            is StablePatch -> AgentCommitType.ToolPatch
            is StableReadMedia -> AgentCommitType.ToolReadMedia
            is StableFallbackJsonTool -> AgentCommitType.FallbackJsonTool
            is StableAcpToolCall -> AgentCommitType.AcpToolCall
            is StableInvalidToolCall -> AgentCommitType.ToolInvalidCall
            is StableServerToolSearch -> AgentCommitType.ToolServerSearch
            is StableWebSearchCall -> AgentCommitType.ToolHostedWebSearch
            is StableImageGenerationCall -> AgentCommitType.ToolHostedImageGeneration
            is KodexAgentSettings -> AgentCommitType.SettingsSnapshot
            is LlmRequestMeta.Usage -> AgentCommitType.LlmRequestMetaUsage
            is LlmRequestMeta.Initialization -> AgentCommitType.LlmRequestMetaInitialization
            is LlmRequestMeta.Compaction -> AgentCommitType.LlmRequestMetaCompaction
            is LlmRequestMeta.Response -> AgentCommitType.LlmRequestMetaResponse
            is UnstableSnapshot -> AgentCommitType.UnstableSnapshot
            is AskUserSnapshot -> AgentCommitType.AskUserSnapshot
            is StableContinuation -> AgentCommitType.Continuation
            is StableContinuationInvalid -> AgentCommitType.ContinuationInvalid
            is StableRetry -> AgentCommitType.Retry
            is StableResponsesObservation -> AgentCommitType.ResponsesObservation
            is StableGeminiModelSteps -> AgentCommitType.GeminiModelSteps
            is StableError -> AgentCommitType.Error
            is StableMessageCommit -> AgentCommitType.MessageCommit
        }
}

/**
 * One [AgentCommit] at a logical storage [index], with its zero-based write order [ordinal] in
 * that index group and creation [createdAt] timestamp.
 */
@Serializable
public data class IndexedAgentCommit(
    public val index: Int,
    public val commit: AgentCommit,
    public val createdAt: Instant = Instant.DISTANT_PAST,
    public val ordinal: Int = 0,
) {
    public override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is IndexedAgentCommit) return false
        if (index != other.index) return false
        if (ordinal != other.ordinal) return false
        if (commit != other.commit) return false
        if (createdAt != Instant.DISTANT_PAST && other.createdAt != Instant.DISTANT_PAST && createdAt != other.createdAt) {
            return false
        }
        return true
    }

    public override fun hashCode(): Int {
        var result = index
        result = 31 * result + ordinal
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

private val UnstableEventListSerializer: KSerializer<List<PendingRecord>> =
    ListSerializer(PendingRecord.serializer())

private val AskUserEntryListSerializer: KSerializer<List<AskUserEntry>> =
    ListSerializer(AskUserEntry.serializer())

/**
 * Encodes the payload JSON stored in `agent_commits.payload_json`.
 */
public fun AgentCommit.encodePayloadJson(json: Json = OpenAiJsonCodec): String =
    when (this) {
        is StableError -> json.encodeToString(StableError.serializer(), this)
        is IndexCommit -> json.encodeToString(IndexCommit.serializer(), this)
        is WorkCommit -> json.encodeToString(WorkCommit.serializer(), this)
        is KodexAgentSettings -> {
            val fields = json.encodeToJsonElement(KodexAgentSettings.serializer(), this)
                as kotlinx.serialization.json.JsonObject
            kotlinx.serialization.json.JsonObject(fields - "name").toString()
        }
        is StableSwitchHandoff -> json.encodeToString(StableSwitchHandoff.serializer(), this)
        is LlmRequestMeta -> json.encodeToString(LlmRequestMeta.serializer(), this)
        is UnstableSnapshot -> json.encodeToString(UnstableEventListSerializer, events)
        is AskUserSnapshot -> json.encodeToString(AskUserEntryListSerializer, entries)
        is ContinuationCommit -> json.encodeToString(ContinuationCommit.serializer(), this)
        is StableRetry -> json.encodeToString(StableRetry.serializer(), this)
        is StableResponsesObservation -> json.encodeToString(StableResponsesObservation.serializer(), this)
        is StableGeminiModelSteps -> json.encodeToString(StableGeminiModelSteps.serializer(), this)
        is StableMessageCommit -> json.encodeToString(StableMessageCommit.serializer(), this)
    }

/**
 * Decodes `agent_commits.payload_json` for this [AgentCommitType].
 */
public fun AgentCommitType.decodePayloadJson(
    payloadJson: String,
    json: Json = OpenAiJsonCodec,
): AgentCommit {
    val decoded: AgentCommit = when (this) {
        AgentCommitType.Error -> json.decodeFromString(StableError.serializer(), payloadJson)
        in AgentCommitType.IndexTypes -> json.decodeFromString(IndexCommit.serializer(), payloadJson)
        in AgentCommitType.WorkTypes -> json.decodeFromString(WorkCommit.serializer(), payloadJson)
        AgentCommitType.SettingsSnapshot -> json.decodeFromString(KodexAgentSettings.serializer(), payloadJson)
        AgentCommitType.SwitchHandoff -> json.decodeFromString(StableSwitchHandoff.serializer(), payloadJson)
        AgentCommitType.LlmRequestMetaUsage ->
            json.decodeFromString(LlmRequestMeta.Usage.serializer(), payloadJson)
        AgentCommitType.LlmRequestMetaInitialization ->
            json.decodeFromString(LlmRequestMeta.Initialization.serializer(), payloadJson)
        AgentCommitType.LlmRequestMetaCompaction ->
            json.decodeFromString(LlmRequestMeta.Compaction.serializer(), payloadJson)
        AgentCommitType.LlmRequestMetaResponse ->
            json.decodeFromString(LlmRequestMeta.Response.serializer(), payloadJson)
        AgentCommitType.UnstableSnapshot -> UnstableSnapshot(json.decodeFromString(UnstableEventListSerializer, payloadJson))
        AgentCommitType.AskUserSnapshot -> AskUserSnapshot(json.decodeFromString(AskUserEntryListSerializer, payloadJson))
        AgentCommitType.Continuation -> json.decodeFromString(StableContinuation.serializer(), payloadJson)
        AgentCommitType.ContinuationInvalid -> json.decodeFromString(StableContinuationInvalid.serializer(), payloadJson)
        AgentCommitType.Retry -> json.decodeFromString(StableRetry.serializer(), payloadJson)
        AgentCommitType.ResponsesObservation -> json.decodeFromString(StableResponsesObservation.serializer(), payloadJson)
        AgentCommitType.GeminiModelSteps -> json.decodeFromString(StableGeminiModelSteps.serializer(), payloadJson)
        AgentCommitType.MessageCommit -> json.decodeFromString(StableMessageCommit.serializer(), payloadJson)
        else -> error("Unhandled AgentCommitType: $this")
    }
    require(decoded.commitType == this) {
        "Commit payload type mismatch: expected $wireName, decoded ${decoded.commitType.wireName}"
    }
    return decoded
}
