package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.openai.Reasoning
import io.github.stream29.kodex.openai.ReasoningContext
import io.github.stream29.kodex.openai.ReasoningSummary
import io.github.stream29.kodex.openai.ResponseInclude
import io.github.stream29.kodex.openai.TextControls
import io.github.stream29.kodex.openai.ThreadGoal
import io.github.stream29.kodex.openai.ToolChoice
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonIgnoreUnknownKeys

/**
 * Self-contained agent-thread settings visible at an agent state index.
 *
 * Carries top-level `(cwd, name, runner)` with zero duplicated
 * OpenAI fields so subagents, reverts, forks, and session catalog projections
 * are 100% self-contained.
 */
@Serializable
@OptIn(ExperimentalSerializationApi::class)
@JsonIgnoreUnknownKeys
@SerialName("Snapshot.LlmSettings")
public data class KodexAgentSettings(
    public val cwd: AgentCwd,
    public val name: String = "",
    public val runner: AgentRunnerSettings,
    /**
     * Thread identity used by requests built from this settings snapshot.
     *
     * An empty value is accepted only for legacy/uninitialized payloads; new
     * storage initialization and forks supply a generated identity.
     */
    public val threadId: String = "",
    /**
     * Turn identity used by requests built from this settings snapshot.
     *
     * An empty value is accepted only for legacy/uninitialized payloads; new
     * storage initialization supplies a generated identity.
     */
    public val turnId: String = "",
    /** Monotonic context-window number for this settings snapshot. */
    public val windowNumber: Long = 0,
    /** First context-window id in this thread's lineage. */
    public val firstWindowId: String = "",
    /** Immediately preceding context-window id, if any. */
    public val previousWindowId: String? = null,
    /** Context-window id represented by this settings snapshot. */
    public val windowId: String = "",
    public val goal: ThreadGoal? = null,
    public val instructions: String = "",
    public val subagentCreationMode: SubagentCreationMode = SubagentCreationMode.AutoApprove,
    /** Derived inclusive bound for private content, not part of the user's provider selection. */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val privateInvalidThrough: HistoryPosition? = null,
    /** Derived inclusive commit bound suppressing older `Resume` entries; excluded from user config equality. */
    @SerialName("paused_through")
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val pausedThrough: Long? = null,
) : Snapshot

/** Stable environment identity and directory for an Agent's working location. */
@Serializable
public data class AgentCwd(
    public val environmentId: String,
    public val path: String,
) {
    init {
        require(environmentId.isNotBlank()) { "environmentId must not be blank." }
        require(path.isNotBlank()) { "path must not be blank." }
    }
}

/** Polymorphic execution runner settings bound to an agent window. */
@Serializable
public sealed interface AgentRunnerSettings {
    public val providerConfig: RecordedLlmConfig

    public companion object {
        public fun fresh(config: LlmConfig): AgentRunnerSettings =
            when (config) {
                is LlmConfig.Responses -> Responses(Recorded.Current(config))
                is LlmConfig.Gemini -> Gemini(Recorded.Current(config))
                is LlmConfig.Acp -> Acp(Recorded.Current(config))
            }
    }

    @Serializable
    @SerialName("responses")
    public data class Responses(
        @Serializable(with = RecordedResponsesSerializer::class)
        override val providerConfig: Recorded<LlmConfig.Responses, FixedLegacyResponses>,
        public val reasoningSummary: ReasoningSummary = ReasoningSummary.Auto,
        public val reasoningContext: ReasoningContext = ReasoningContext.Auto,
        public val toolChoice: ToolChoice = ToolChoice.Auto,
        @SerialName("allowParallelToolCalls")
        public val parallelToolCalls: Boolean = true,
        public val include: Set<ResponseInclude> = emptySet(),
        public val text: TextControls = TextControls(),
        public val promptCacheKey: String? = null,
        public val installationId: String? = null,
        public val sessionId: String? = null,
    ) : AgentRunnerSettings {
        public val reasoning: Reasoning
            get() = Reasoning(
                effort = when (val recorded = providerConfig) {
                    is Recorded.Current -> recorded.value.effort
                    is Recorded.Legacy -> recorded.value.effort
                },
                summary = reasoningSummary,
                context = reasoningContext,
            )
    }

    @Serializable
    @SerialName("gemini_interactions")
    public data class Gemini(
        @Serializable(with = RecordedGeminiSerializer::class)
        override val providerConfig: Recorded.Current<LlmConfig.Gemini>,
    ) : AgentRunnerSettings

    @Serializable
    @SerialName("acp")
    public data class Acp(
        @Serializable(with = RecordedAcpSerializer::class)
        override val providerConfig: Recorded.Current<LlmConfig.Acp>,
        public val lastKnownConfigOptions: List<AcpConfigOption> = emptyList(),
        public val frozenDefaultModel: String? = null,
    ) : AgentRunnerSettings
}

/** Runner discriminator shared by history and the provider_config column. */
public val AgentRunnerSettings.wireKind: String
    get() = when (this) {
        is AgentRunnerSettings.Responses -> "responses"
        is AgentRunnerSettings.Gemini -> "gemini_interactions"
        is AgentRunnerSettings.Acp -> "acp"
    }

/** The policy of the Agent whose live invocation is requesting a child. */
@Serializable
public enum class SubagentCreationMode {
    @SerialName("reject")
    Reject,

    @SerialName("auto_approve")
    AutoApprove,
}

/** Returns the provider-facing request-window identity for this snapshot. */
public fun KodexAgentSettings.codexRequestWindowId(threadId: String): String =
    "$threadId:$windowNumber"
