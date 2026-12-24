package io.github.stream29.kodex.agentstate.contract

import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.OpenAiResponsesProtocol
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.ProviderModelOverrideRule

/** Compaction mode resolved from a provider's configuration. */
public sealed interface ResponsesCompactionMode {
    public data object RemoteV2 : ResponsesCompactionMode
    /** Local Handoff. The legacy argument is ignored, including on targets built by older callers. */
    public data class LocalSummary(public val summaryModel: OpenAiModelId? = null) : ResponsesCompactionMode
    public data object Disabled : ResponsesCompactionMode
}

/** Resolved upstream transport target + compaction mode for a `Responses` turn or compaction. */
public data class ProviderExecutionTarget(
    public val providerId: String,
    public val target: ProviderTarget,
    public val compactionMode: ResponsesCompactionMode,
    /** Null only for callers without a catalog. An empty successful catalog is authoritative. */
    public val baseModels: List<ModelInfo>? = null,
    public val modelOverrides: List<ProviderModelOverrideRule> = emptyList(),
) {
    public val protocol: OpenAiResponsesProtocol get() = target.protocol
}

/** Private, resolved runtime target for the fixed Google Gemini Interactions endpoint. */
public class GeminiExecutionTarget(
    public val providerId: String,
    public val apiKey: String,
    public val store: Boolean,
    public val baseModels: List<ModelInfo>? = null,
    public val modelOverrides: List<ProviderModelOverrideRule> = emptyList(),
    /** Process-local identity, compared by reference only. */
    public val catalogIdentity: Any? = null,
    /** Only ordinary sampling with a missing bound model may join the initial attempt. Never starts a refresh. */
    public val awaitInitial: (suspend () -> GeminiExecutionTarget?)? = null,
)

/** Thrown when the bound LLM provider is unavailable or has its `llm` capability disabled. */
public class ProviderUnavailableException(
    public val providerId: String,
    message: String = "Provider '$providerId' is unavailable or has LLM disabled.",
) : IllegalStateException(message)
