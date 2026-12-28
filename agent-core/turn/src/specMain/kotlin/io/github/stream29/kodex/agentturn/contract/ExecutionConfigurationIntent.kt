package io.github.stream29.kodex.agentturn.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.openai.ReasoningContext
import io.github.stream29.kodex.openai.ReasoningSummary
import io.github.stream29.kodex.openai.ResponseInclude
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
        public val config: LlmConfig,
    ) : ExecutionConfigurationIntent {
        public constructor(cwd: AgentCwd, config: LlmConfig) : this(ExecutionWorkspace(cwd), config)
    }

    @Serializable
    @SerialName("workspace")
    public data class Workspace(public val cwd: ExecutionWorkspace) : ExecutionConfigurationIntent {
        public constructor(cwd: AgentCwd) : this(ExecutionWorkspace(cwd))
    }

    /** Updates only the specified preferences on the Responses binding at dequeue. */
    @Serializable
    @SerialName("responses_preferences")
    public data class ResponsesPreferences(
        public val reasoningSummary: ReasoningSummary? = null,
        public val reasoningContext: ReasoningContext? = null,
        public val toolChoice: ToolChoice? = null,
        public val parallelToolCalls: Boolean? = null,
        public val include: Set<ResponseInclude>? = null,
        public val text: TextControls? = null,
        public val promptCacheKey: PromptCacheKeyChange? = null,
    ) : ExecutionConfigurationIntent {
        public fun applyTo(current: AgentRunnerSettings.Responses): AgentRunnerSettings.Responses = current.copy(
            reasoningSummary = reasoningSummary ?: current.reasoningSummary,
            reasoningContext = reasoningContext ?: current.reasoningContext,
            toolChoice = toolChoice ?: current.toolChoice,
            parallelToolCalls = parallelToolCalls ?: current.parallelToolCalls,
            include = include ?: current.include,
            text = text ?: current.text,
            promptCacheKey = if (promptCacheKey == null) current.promptCacheKey else promptCacheKey.valueOrNull(),
        )
    }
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

/** An omitted change keeps the current cache key. Only [Clear] removes it. */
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
    is ExecutionConfigurationIntent.ResponsesPreferences -> null
}
