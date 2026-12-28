package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ServiceTier
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** A complete selection. Availability and compatibility belong to the selected provider's exact model row. */
@Serializable
public sealed interface LlmConfig {
    @Serializable
    public sealed interface Structured : LlmConfig {
        public val providerId: String
        public val model: OpenAiModelId
    }

    @Serializable
    public sealed interface Responses : Structured {
        public val effort: ReasoningEffort.Known
    }

    @Serializable
    @SerialName("codex")
    public data class Codex(
        override val providerId: String,
        override val model: OpenAiModelId,
        override val effort: ReasoningEffort.Known,
        public val tier: ServiceTier? = null,
    ) : Responses {
        init {
            require(providerId.isNotBlank())
        }
    }

    @Serializable
    @SerialName("deepseek")
    public data class DeepSeek(
        override val providerId: String,
        override val model: OpenAiModelId,
        override val effort: ReasoningEffort.Known,
    ) : Responses {
        init {
            require(providerId.isNotBlank())
        }
    }

    @Serializable
    @SerialName("gemini_interactions")
    public data class Gemini(
        override val providerId: String,
        override val model: OpenAiModelId,
        public val thinkingLevel: ReasoningEffort.Known? = null,
    ) : Structured {
        init {
            require(providerId.isNotBlank())
        }
    }

    @Serializable
    @SerialName("acp")
    public data class Acp(
        public val clientConfigId: String,
        public val overrides: Map<String, String>,
    ) : LlmConfig {
        init {
            require(clientConfigId.isNotBlank())
        }
    }
}
