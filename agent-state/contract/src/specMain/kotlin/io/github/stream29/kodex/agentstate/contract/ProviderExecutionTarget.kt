package io.github.stream29.kodex.agentstate.contract

import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ProviderTarget

/** Compaction mode resolved from a provider's configuration. */
public sealed interface ResponsesCompactionMode {
    public data object RemoteV2 : ResponsesCompactionMode
    public data class LocalSummary(public val summaryModel: OpenAiModelId? = null) : ResponsesCompactionMode
    public data object Disabled : ResponsesCompactionMode
}

/** Explicit upstream protocol reported by the provider registry (never inferred from URLs). */
public enum class ResponsesProviderProtocol {
    /** Verified ChatGPT OAuth subscription protocol (`chatgpt_oauth`). */
    ChatGptOAuth,

    /** OpenAI-compatible API-key or relay protocol (`codex_api`). */
    CodexApi,

    /** Protocol evidence was not supplied; treated conservatively as stateless HTTP SSE (L0). */
    Unknown,
}

/** Resolved upstream transport target + compaction mode for a `Responses` turn or compaction. */
public data class ProviderExecutionTarget(
    public val providerId: String,
    public val target: ProviderTarget,
    public val compactionMode: ResponsesCompactionMode,
    public val protocol: ResponsesProviderProtocol = ResponsesProviderProtocol.Unknown,
)

/** Thrown when the bound LLM provider is unavailable or has its `llm` capability disabled. */
public class ProviderUnavailableException(
    public val providerId: String,
    message: String = "Provider '$providerId' is unavailable or has LLM disabled.",
) : IllegalStateException(message)
