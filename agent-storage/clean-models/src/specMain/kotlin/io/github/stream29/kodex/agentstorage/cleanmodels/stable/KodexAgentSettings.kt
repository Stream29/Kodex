package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.Reasoning
import io.github.stream29.kodex.openai.RequestUserInputMode
import io.github.stream29.kodex.openai.ResponseInclude
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.openai.TextControls
import io.github.stream29.kodex.openai.ThreadGoal
import io.github.stream29.kodex.openai.ToolChoice
import io.github.stream29.kodex.openai.UpdatePlanArgs
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Self-contained agent-thread settings visible at an agent state index.
 *
 * Carries top-level `(environmentId, cwd, name, runner)` with zero duplicated
 * OpenAI fields so subagents, reverts, forks, and session catalog projections
 * are 100% self-contained.
 */
@Serializable
@SerialName("settings")
public data class KodexAgentSettings(
    public val environmentId: String,
    @EncodeDefault(EncodeDefault.Mode.ALWAYS)
    public val cwd: String = ".",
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
    public val requestUserInputMode: RequestUserInputMode = RequestUserInputMode.AskUser,
    public val plan: UpdatePlanArgs = UpdatePlanArgs(plan = emptyList()),
    public val goal: ThreadGoal? = null,
    public val instructions: String = "",
    public val subagentCreationMode: SubagentCreationMode = SubagentCreationMode.AutoApprove,
) : AgentCommit

/** Polymorphic execution runner settings bound to an agent window. */
@Serializable
public sealed interface AgentRunnerSettings {
    @Serializable
    @SerialName("responses")
    public data class Responses(
        public val providerId: String? = null,
        public val model: OpenAiModelId,
        public val reasoning: Reasoning = Reasoning(),
        public val serviceTier: ServiceTier = ServiceTier.Default,
        public val turnState: String? = null,
        public val previousResponseId: String? = null,
        public val toolChoice: ToolChoice = ToolChoice.Auto,
        public val parallelToolCalls: Boolean = false,
        public val include: Set<ResponseInclude> = emptySet(),
        public val text: TextControls = TextControls(),
        public val promptCacheKey: String? = null,
        public val installationId: String? = null,
        public val sessionId: String? = null,
    ) : AgentRunnerSettings

    @Serializable
    @SerialName("acp")
    public data class Acp(
        public val clientConfigId: String,
        public val configOverrides: Map<String, String> = emptyMap(),
        public val externalSessionId: String? = null,
    ) : AgentRunnerSettings
}

/** Wire runner discriminator persisted in `sessions.runner_kind`. */
public val AgentRunnerSettings.wireKind: String
    get() = when (this) {
        is AgentRunnerSettings.Responses -> "responses"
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
