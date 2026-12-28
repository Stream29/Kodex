@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ServiceTier
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

/** A source-specific historical value is not an executable selection. */
@Serializable
public sealed interface Recorded<out C, out L> {
    @Serializable
    @SerialName("current")
    public data class Current<out C>(public val value: C) : Recorded<C, Nothing>

    @Serializable
    @SerialName("legacy")
    public data class Legacy<out L>(public val value: L) : Recorded<Nothing, L>
}

/** Pre-family Responses history. Only the original provider's protocol can resolve the family. */
@Serializable
public data class FixedLegacyResponses(
    public val providerId: String,
    public val model: OpenAiModelId,
    @SerialName("reasoningEffort") public val effort: ReasoningEffort = ReasoningEffort.Medium,
    @SerialName("serviceTier") public val tier: ServiceTier? = null,
) {
    init {
        require(providerId.isNotBlank())
    }
}

public typealias RecordedLlmConfig = Recorded<LlmConfig, FixedLegacyResponses>

/** The standalone provider_config column carries the runner kind; snapshots already have it on the runner. */
public expect object RecordedLlmConfigSerializer : KSerializer<RecordedLlmConfig> {
    public override val descriptor: SerialDescriptor
    public override fun serialize(encoder: Encoder, value: RecordedLlmConfig)
    public override fun deserialize(decoder: Decoder): RecordedLlmConfig
}

internal expect object RecordedResponsesSerializer : KSerializer<Recorded<LlmConfig.Responses, FixedLegacyResponses>> {
    override val descriptor: SerialDescriptor
    override fun serialize(encoder: Encoder, value: Recorded<LlmConfig.Responses, FixedLegacyResponses>)
    override fun deserialize(decoder: Decoder): Recorded<LlmConfig.Responses, FixedLegacyResponses>
}

internal expect object RecordedGeminiSerializer : KSerializer<Recorded.Current<LlmConfig.Gemini>> {
    override val descriptor: SerialDescriptor
    override fun serialize(encoder: Encoder, value: Recorded.Current<LlmConfig.Gemini>)
    override fun deserialize(decoder: Decoder): Recorded.Current<LlmConfig.Gemini>
}

internal expect object RecordedAcpSerializer : KSerializer<Recorded.Current<LlmConfig.Acp>> {
    override val descriptor: SerialDescriptor
    override fun serialize(encoder: Encoder, value: Recorded.Current<LlmConfig.Acp>)
    override fun deserialize(decoder: Decoder): Recorded.Current<LlmConfig.Acp>
}
