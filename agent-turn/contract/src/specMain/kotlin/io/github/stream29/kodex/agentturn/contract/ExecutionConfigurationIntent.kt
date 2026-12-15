package io.github.stream29.kodex.agentturn.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.Reasoning
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ResponseInclude
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.openai.TextControls
import io.github.stream29.kodex.openai.ToolChoice
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Caller-controlled changes, resolved against the committed settings when the command executes. */
@Serializable
public sealed interface ExecutionConfigurationIntent {
    @Serializable
    @SerialName("target")
    public data class Target(
        public val cwd: AgentCwd,
        public val runner: ExecutionRunnerTarget,
    ) : ExecutionConfigurationIntent

    /** Updates part of the current execution configuration without supplying a full target. */
    @Serializable
    public sealed interface Patch : ExecutionConfigurationIntent {
        /** Partial Responses selection; null fields are resolved only at the worker safe point. */
        @Serializable
        @SerialName("responses_patch")
        public data class Responses(
            public val cwd: AgentCwd? = null,
            public val providerId: String? = null,
            public val model: OpenAiModelId? = null,
            public val reasoningEffort: ReasoningEffort? = null,
            public val serviceTier: ServiceTier? = null,
        ) : Patch {
            init {
                require(providerId == null || providerId.isNotBlank()) { "Provider id must not be blank." }
            }
        }

        @Serializable
        @SerialName("model")
        public data class Model(public val value: OpenAiModelId) : Patch

        @Serializable
        @SerialName("provider")
        /** Null preserves the existing binding; a session cannot clear its provider. */
        public data class Provider(public val value: String?) : Patch

        @Serializable
        @SerialName("reasoning")
        public data class ReasoningOptions(public val value: Reasoning) : Patch

        @Serializable
        @SerialName("service_tier")
        public data class Tier(public val value: ServiceTier) : Patch

        @Serializable
        @SerialName("tool_choice")
        public data class Tools(public val value: ToolChoice) : Patch

        @Serializable
        @SerialName("parallel_tool_calls")
        public data class ParallelToolCalls(public val value: Boolean) : Patch

        @Serializable
        @SerialName("response_includes")
        public data class Includes(public val value: Set<ResponseInclude>) : Patch

        @Serializable
        @SerialName("text_controls")
        public data class Text(public val value: TextControls) : Patch

        @Serializable
        @SerialName("prompt_cache_key")
        public data class PromptCacheKey(public val value: String?) : Patch

        @Serializable
        @SerialName("acp_option")
        public data class AcpOption(public val id: String, public val value: String?) : Patch

        /** A null map value removes that option override. Unlisted keys are unchanged. */
        @Serializable
        @SerialName("acp_options")
        public data class AcpOptions(public val overrides: Map<String, String?>) : Patch

        @Serializable
        @SerialName("runner")
        public data class Runner(public val value: ExecutionRunnerTarget) : Patch

        /** Replaces the environment and path together without changing the runner. */
        @Serializable
        @SerialName("workspace")
        public data class Workspace(public val cwd: AgentCwd) : Patch

        @Serializable
        @SerialName("working_directory")
        public data class WorkingDirectory(public val value: String) : Patch
    }
}

/** User-selectable runner configuration. The worker derives runtime continuation identities. */
@Serializable
public sealed interface ExecutionRunnerTarget {
    @Serializable
    @SerialName("responses")
    public data class Responses(
        public val model: OpenAiModelId,
        /** Omission preserves a Responses binding, or selects a server default when entering Responses. */
        public val providerId: String? = null,
        public val reasoning: Reasoning = Reasoning(),
        public val serviceTier: ServiceTier = ServiceTier.Default,
        public val toolChoice: ToolChoice = ToolChoice.Auto,
        public val parallelToolCalls: Boolean = false,
        public val include: Set<ResponseInclude> = emptySet(),
        public val text: TextControls = TextControls(),
        public val promptCacheKey: String? = null,
    ) : ExecutionRunnerTarget

    @Serializable
    @SerialName("acp")
    public data class Acp(
        public val clientConfigId: String,
        public val configOverrides: Map<String, String> = emptyMap(),
    ) : ExecutionRunnerTarget
}
