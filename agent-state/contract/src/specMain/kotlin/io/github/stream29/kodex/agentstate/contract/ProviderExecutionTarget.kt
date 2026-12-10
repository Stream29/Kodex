package io.github.stream29.kodex.agentstate.contract

import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ProviderTarget

/** Compaction mode resolved from a provider's configuration. */
public sealed interface ResponsesCompactionMode {
    public data object RemoteV2 : ResponsesCompactionMode
    public data class LocalSummary(public val summaryModel: OpenAiModelId? = null) : ResponsesCompactionMode
    public data object Disabled : ResponsesCompactionMode
}

/** Resolved upstream transport target + compaction mode for a `Responses` turn or compaction. */
public data class ProviderExecutionTarget(
    public val providerId: String,
    public val target: ProviderTarget,
    public val compactionMode: ResponsesCompactionMode,
)

/** Thrown when the bound LLM provider is unavailable or has its `llm` capability disabled. */
public class ProviderUnavailableException(
    public val providerId: String,
    message: String = "Provider '$providerId' is unavailable or has LLM disabled.",
) : IllegalStateException(message)
