package io.github.stream29.kodex.agentturn.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.Reasoning
import io.github.stream29.kodex.openai.ReasoningContext
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ReasoningSummary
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
        /** Null keeps the workspace at dequeue. */
        public val cwd: ExecutionWorkspace? = null,
        public val runner: ExecutionRunnerChange,
    ) : ExecutionConfigurationIntent {
        public constructor(cwd: AgentCwd, runner: ExecutionRunnerChange) : this(ExecutionWorkspace(cwd), runner)

        init {
            require(cwd != null || runner is ExecutionRunnerTarget) { "Use RunnerPatch for a runner-only patch." }
        }
    }

    @Serializable
    @SerialName("workspace")
    public data class Workspace(public val cwd: ExecutionWorkspace) : ExecutionConfigurationIntent {
        public constructor(cwd: AgentCwd) : this(ExecutionWorkspace(cwd))
    }

    @Serializable
    @SerialName("auto_compaction_token_limit")
    public data class AutoCompactionTokenLimit(public val limit: Long?) : ExecutionConfigurationIntent {
        init {
            require(limit == null || limit > 0L) { "Auto-compaction token limit must be null or positive." }
        }
    }

    /** Updates only the specified runner fields, using the binding at dequeue. */
    @Serializable
    public sealed interface RunnerPatch : ExecutionConfigurationIntent, ExecutionRunnerChange {
        /** When entering Responses, omitted fields come from the selected compatible entry. */
        @Serializable
        @SerialName("patch_responses")
        public data class ResponsesPatch(
            public val providerId: String? = null,
            public val model: OpenAiModelId? = null,
            public val reasoningEffort: ReasoningEffort? = null,
            public val reasoningSummary: ReasoningSummary? = null,
            public val reasoningContext: ReasoningContext? = null,
            public val serviceTier: ServiceTier? = null,
            public val toolChoice: ToolChoice? = null,
            public val parallelToolCalls: Boolean? = null,
            public val include: Set<ResponseInclude>? = null,
            public val text: TextControls? = null,
            public val promptCacheKey: PromptCacheKeyChange? = null,
        ) : RunnerPatch {
            init {
                require(providerId == null || providerId.isNotBlank()) { "Provider id must not be blank." }
            }

            public fun applyTo(current: AgentRunnerSettings.Responses): AgentRunnerSettings.Responses = current.copy(
                providerConfig = current.providerConfig.copy(
                    providerId = providerId ?: current.providerConfig.providerId,
                    model = model ?: current.providerConfig.model,
                    reasoningEffort = reasoningEffort ?: current.providerConfig.reasoningEffort,
                    serviceTier = serviceTier ?: current.providerConfig.serviceTier,
                ),
                reasoningSummary = reasoningSummary ?: current.reasoningSummary,
                reasoningContext = reasoningContext ?: current.reasoningContext,
                toolChoice = toolChoice ?: current.toolChoice,
                parallelToolCalls = parallelToolCalls ?: current.parallelToolCalls,
                include = include ?: current.include,
                text = text ?: current.text,
                promptCacheKey = if (promptCacheKey == null) current.promptCacheKey else promptCacheKey.valueOrNull(),
            )
        }

        /** Changes only the specified Gemini fields on the current native binding at dequeue. */
        @Serializable
        @SerialName("patch_gemini")
        public data class GeminiPatch(
            public val model: OpenAiModelId? = null,
            @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
            public val reasoningEffort: GeminiReasoningEffortChange? = null,
        ) : RunnerPatch {
            init {
                require(model != null || reasoningEffort != null) { "Empty Gemini patch." }
            }

            public fun applyTo(current: AgentRunnerSettings.Gemini): AgentRunnerSettings.Gemini {
                val config = current.providerConfig
                val effort = when (val change = reasoningEffort) {
                    null -> config.reasoningEffort
                    GeminiReasoningEffortChange.Clear -> null
                    is GeminiReasoningEffortChange.Set -> change.value
                }
                return current.copy(providerConfig = config.copy(model = model ?: config.model, reasoningEffort = effort))
            }
        }

        /** A null map value removes that option override. Unlisted keys are unchanged. */
        @Serializable
        @SerialName("acp_options")
        public data class AcpOptions(public val overrides: Map<String, String?>) : RunnerPatch {
            public fun applyTo(current: AgentRunnerSettings.Acp): AgentRunnerSettings.Acp {
                val updated = current.providerConfig.configOverrides.toMutableMap()
                for ((key, value) in overrides) {
                    if (value == null) updated.remove(key) else updated[key] = value
                }
                val frozenDefaultModel = if ("model" in overrides) {
                    null
                } else {
                    current.frozenDefaultModel.takeUnless { "model" in updated }
                }
                return current.copy(
                    providerConfig = current.providerConfig.copy(configOverrides = updated),
                    frozenDefaultModel = frozenDefaultModel,
                )
            }
        }
    }
}

@Serializable
public sealed interface GeminiReasoningEffortChange {
    @Serializable
    @SerialName("set")
    public data class Set(public val value: ReasoningEffort) : GeminiReasoningEffortChange

    @Serializable
    @SerialName("clear")
    public data object Clear : GeminiReasoningEffortChange
}

/** A path on the selected daemon; an omitted environment uses the workspace at dequeue. */
@Serializable
public data class ExecutionWorkspace(
    public val path: String,
    public val environmentId: String? = null,
) {
    public constructor(cwd: AgentCwd) : this(cwd.path, cwd.environmentId)

    init {
        require(environmentId == null || environmentId.isNotBlank()) { "Environment id must not be blank." }
    }
}

/** Null on the patch means keep; only the nullable cache key can be explicitly cleared. */
@Serializable
public sealed interface PromptCacheKeyChange {
    @Serializable
    @SerialName("set")
    public data class Set(public val value: String) : PromptCacheKeyChange

    @Serializable
    @SerialName("clear")
    public data object Clear : PromptCacheKeyChange

    public fun valueOrNull(): String? = when (this) {
        is Set -> value
        Clear -> null
    }
}

public fun ExecutionConfigurationIntent.workspaceOrNull(): ExecutionWorkspace? = when (this) {
    is ExecutionConfigurationIntent.Target -> cwd
    is ExecutionConfigurationIntent.Workspace -> cwd
    is ExecutionConfigurationIntent.AutoCompactionTokenLimit,
    is ExecutionConfigurationIntent.RunnerPatch -> null
}

public fun ExecutionConfigurationIntent.runnerChangeOrNull(): ExecutionRunnerChange? = when (this) {
    is ExecutionConfigurationIntent.Target -> runner
    is ExecutionConfigurationIntent.Workspace,
    is ExecutionConfigurationIntent.AutoCompactionTokenLimit -> null
    is ExecutionConfigurationIntent.RunnerPatch -> this
}

public fun ExecutionConfigurationIntent.responsesPatchOrNull(): ExecutionConfigurationIntent.RunnerPatch.ResponsesPatch? =
    runnerChangeOrNull() as? ExecutionConfigurationIntent.RunnerPatch.ResponsesPatch

@Serializable
public sealed interface ExecutionRunnerChange

/** User-selectable runner configuration. The worker derives runtime continuation identities. */
@Serializable
public sealed interface ExecutionRunnerTarget : ExecutionRunnerChange {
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
    @SerialName("gemini_interactions")
    public data class Gemini(
        public val providerId: String,
        public val model: OpenAiModelId,
        @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
        public val reasoningEffort: ReasoningEffort? = null,
    ) : ExecutionRunnerTarget

    @Serializable
    @SerialName("acp")
    public data class Acp(
        public val clientConfigId: String,
        public val configOverrides: Map<String, String> = emptyMap(),
    ) : ExecutionRunnerTarget
}
