package io.github.stream29.kodex.provider

import io.github.stream29.kodex.agentstate.contract.GeminiExecutionTarget
import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.openai.ModelCatalogRowSource
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiResponsesProtocol
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.Reasoning
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.SearchCommands
import io.github.stream29.kodex.openai.SearchRequest
import io.github.stream29.kodex.openai.SearchResponse
import io.github.stream29.kodex.openai.SearchSettings
import io.github.stream29.kodex.openai.availableReasoningEfforts
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.getOrThrow
import io.github.stream29.kodex.openai.modelcatalog.ProviderCatalogSnapshot
import io.github.stream29.kodex.openai.supportsTextInput
import io.github.stream29.kodex.rpc.models.GeneratedImagePayload
import io.github.stream29.kodex.rpc.models.ImageGenToolArguments

public const val WebRunDefaultMaxOutputTokens: Long = 10_000L

private val DeepSeekSearchModels = listOf(OpenAiModelId("deepseek-flash"), OpenAiModelId("deepseek-v4-pro"))

internal data class WebSearchSelection(val model: OpenAiModelId, val effort: ReasoningEffort.Known?)

/** A cold catalog is distinct from a successful fetch with no eligible rows. */
internal fun ProviderCatalogSnapshot.requireWebSearchCandidateIfKnown(
    protocol: ProviderProtocol,
    capabilities: Set<ProviderCapability>,
) {
    if (rawRemoteModels != null) requireNotNull(selectWebSearchModel(protocol, capabilities))
}

internal fun ProviderCatalogSnapshot.selectWebSearchModel(
    protocol: ProviderProtocol,
    capabilities: Set<ProviderCapability>,
): WebSearchSelection? {
    if (ProviderCapability.WebSearch !in capabilities) return null
    val rows = rawRemoteModels ?: return null
    return when (protocol) {
        ProviderProtocol.ChatGptOAuth -> rows.asSequence().distinctBy { it.slug }
            .firstOrNull { it.supportsTextInput(ModelCatalogRowSource.Remote) }
            ?.let { WebSearchSelection(it.slug, null) }
        ProviderProtocol.DeepSeekResponses -> {
            val deduped = rows.distinctBy { it.slug }
            fun eligible(row: io.github.stream29.kodex.openai.ModelInfo): WebSearchSelection? {
                val effort = row.defaultReasoningLevel as? ReasoningEffort.Known ?: return null
                return if (effort in row.availableReasoningEfforts(OpenAiResponsesProtocol.DeepSeekResponses)) {
                    WebSearchSelection(row.slug, effort)
                } else null
            }
            DeepSeekSearchModels.firstNotNullOfOrNull { preferred ->
                deduped.firstOrNull { it.slug == preferred }?.let(::eligible)
            } ?: deduped.firstNotNullOfOrNull(::eligible)
        }
        ProviderProtocol.CodexApi, ProviderProtocol.GeminiInteractions -> null
    }
}

public data class WebSearchTarget(
    public val target: ProviderTarget,
    public val model: OpenAiModelId,
    public val reasoningEffort: ReasoningEffort?,
) {
    init {
        require(
            (target.protocol == OpenAiResponsesProtocol.ChatGptOAuth && reasoningEffort == null) ||
                (target.protocol == OpenAiResponsesProtocol.DeepSeekResponses && reasoningEffort is ReasoningEffort.Known),
        ) { "Web search requires an OAuth target without effort or a DeepSeek target with an explicit effort." }
    }
}

public suspend fun OpenAiClient.searchForCli(
    commands: SearchCommands,
    sessionId: String,
    route: WebSearchTarget,
): SearchResponse =
    search(
        request = SearchRequest(
            id = sessionId,
            model = route.model,
            reasoning = route.reasoningEffort?.let { Reasoning(it) },
            commands = commands,
            settings = SearchSettings(),
            maxOutputTokens = WebRunDefaultMaxOutputTokens,
        ),
        target = route.target,
    ).getOrThrow().copy(encryptedOutput = null)

public suspend fun OpenAiClient.generateImageForCli(
    arguments: ImageGenToolArguments,
    imageModel: String? = null,
    target: ProviderTarget,
): GeneratedImagePayload {
    val resolvedModel = imageModel?.trim()?.takeIf(String::isNotBlank)?.let(::OpenAiModelId)
        ?: ImageGenDefaultModel
    return ImageGenerationToolClient(
        client = this,
        model = resolvedModel,
        target = target,
    ).generatePayload(arguments)
}

public class AgentProviderFailed(message: String) : IllegalStateException(message)
public class AgentImageInputUnsupported(message: String) : IllegalArgumentException(message)

public sealed interface SessionTitleExecutionTarget {
    public class Responses(public val target: ProviderExecutionTarget) : SessionTitleExecutionTarget {
        override fun toString(): String = "SessionTitleExecutionTarget.Responses(providerId=${target.providerId})"
    }

    public class Gemini(public val target: GeminiExecutionTarget) : SessionTitleExecutionTarget {
        override fun toString(): String = "SessionTitleExecutionTarget.Gemini(providerId=${target.providerId})"
    }
}

public class SessionTitleTarget(
    public val config: LlmConfig.Structured,
    public val executionTarget: SessionTitleExecutionTarget,
    public val catalogIdentity: Any,
    public val rowSource: ModelCatalogRowSource,
) {
    override fun toString(): String = "SessionTitleTarget(config=$config, rowSource=$rowSource)"
}
