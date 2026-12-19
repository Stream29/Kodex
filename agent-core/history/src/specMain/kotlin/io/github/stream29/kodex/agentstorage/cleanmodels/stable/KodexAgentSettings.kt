package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.Reasoning
import io.github.stream29.kodex.openai.ReasoningContext
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ReasoningSummary
import io.github.stream29.kodex.openai.ResponseInclude
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.openai.TextControls
import io.github.stream29.kodex.openai.ThreadGoal
import io.github.stream29.kodex.openai.ToolChoice
import io.github.stream29.kodex.openai.UpdatePlanArgs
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
@SerialName("settings")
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
    public val autoCompactionTokenLimit: Long? = null,
    /** Read legacy snapshots only. New todo snapshots belong to [StableMessageCommit]. */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val plan: UpdatePlanArgs = UpdatePlanArgs(plan = emptyList()),
    public val goal: ThreadGoal? = null,
    public val instructions: String = "",
    public val subagentCreationMode: SubagentCreationMode = SubagentCreationMode.AutoApprove,
) : AgentCommit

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

/** User-selected execution provider configuration, without driver continuation state. */
@Serializable
public sealed interface AgentProviderConfig {
    @Serializable
    @SerialName("responses")
    public data class Responses(
        public val providerId: String,
        public val model: OpenAiModelId,
        public val reasoningEffort: ReasoningEffort = ReasoningEffort.Medium,
        public val serviceTier: ServiceTier = ServiceTier.Default,
    ) : AgentProviderConfig {
        init {
            require(providerId.isNotBlank()) { "Responses providerId must not be blank." }
        }

        public fun toSelection(): AgentProviderSelection.Responses =
            AgentProviderSelection.Responses(providerId, model, reasoningEffort, serviceTier)
    }

    @Serializable
    @SerialName("gemini_interactions")
    public data class Gemini(
        public val providerId: String,
        public val model: OpenAiModelId,
    ) : AgentProviderConfig, AgentProviderSelection {
        init {
            require(providerId.isNotBlank()) { "Gemini providerId must not be blank." }
        }
    }

    @Serializable
    @SerialName("acp")
    public data class Acp(
        public val clientConfigId: String,
        public val configOverrides: Map<String, String> = emptyMap(),
    ) : AgentProviderConfig, AgentProviderSelection
}

/** New-session preferences and creation input, before the backend binds an execution provider. */
@Serializable
public sealed interface AgentProviderSelection {
    @Serializable
    @SerialName("responses")
    public data class Responses(
        public val providerId: String? = null,
        public val model: OpenAiModelId,
        public val reasoningEffort: ReasoningEffort = ReasoningEffort.Medium,
        public val serviceTier: ServiceTier = ServiceTier.Default,
    ) : AgentProviderSelection {
        public fun bind(providerId: String): AgentProviderConfig.Responses =
            AgentProviderConfig.Responses(providerId, model, reasoningEffort, serviceTier)
    }
}

/** Polymorphic execution runner settings bound to an agent window. */
@Serializable
public sealed interface AgentRunnerSettings {
    public val providerConfig: AgentProviderConfig

    public companion object {
        public fun fresh(providerConfig: AgentProviderConfig): AgentRunnerSettings =
            when (providerConfig) {
                is AgentProviderConfig.Responses -> Responses(providerConfig)
                is AgentProviderConfig.Gemini -> Gemini(providerConfig)
                is AgentProviderConfig.Acp -> Acp(providerConfig)
            }
    }

    @Serializable
    @SerialName("responses")
    public data class Responses(
        override val providerConfig: AgentProviderConfig.Responses,
        public val reasoningSummary: ReasoningSummary = ReasoningSummary.Auto,
        public val reasoningContext: ReasoningContext = ReasoningContext.Auto,
        public val toolChoice: ToolChoice = ToolChoice.Auto,
        public val parallelToolCalls: Boolean = false,
        public val include: Set<ResponseInclude> = emptySet(),
        public val text: TextControls = TextControls(),
        public val promptCacheKey: String? = null,
        public val installationId: String? = null,
        public val sessionId: String? = null,
    ) : AgentRunnerSettings {
        public val reasoning: Reasoning
            get() = Reasoning(
                effort = providerConfig.reasoningEffort,
                summary = reasoningSummary,
                context = reasoningContext,
            )
    }

    @Serializable
    @SerialName("gemini_interactions")
    public data class Gemini(override val providerConfig: AgentProviderConfig.Gemini) : AgentRunnerSettings

    @Serializable
    @SerialName("acp")
    public data class Acp(
        override val providerConfig: AgentProviderConfig.Acp,
        public val lastKnownConfigOptions: List<AcpConfigOption> = emptyList(),
    ) : AgentRunnerSettings
}

/** Wire runner discriminator persisted in `sessions.runner_kind`. */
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
