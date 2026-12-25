package io.github.stream29.kodex.cli.settings

import io.github.stream29.kodex.cli.sessiontitle.DefaultSessionTitleModel
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import kotlinx.serialization.Serializable

/**
 * Controls the one-shot title request for a newly materialized root session.
 *
 * @property providerId Explicit Responses provider with LLM capability, or `null` to disable generation.
 * @property model Model used for title generation.
 * @property reasoningEffort Reasoning effort sent with the title request.
 * @property autoBindFirstResponses Whether the backend should auto-bind the first newly connected
 * Responses LLM provider on its first remote catalog load. May only be `true` when [providerId] is `null`.
 */
@Serializable
public data class SessionTitleSettings(
    public val providerId: String? = null,
    public val model: OpenAiModelId = DefaultSessionTitleModel,
    public val reasoningEffort: ReasoningEffort = ReasoningEffort.Low,
    public val autoBindFirstResponses: Boolean = false,
) {
    init {
        require(providerId == null || providerId.isNotBlank()) {
            "Session title providerId must be null or non-blank."
        }
        require(providerId == null || !autoBindFirstResponses) {
            "Session title autoBindFirstResponses may only be true when providerId is null."
        }
    }
}
