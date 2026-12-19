package io.github.stream29.kodex.provider

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.SearchCommands
import io.github.stream29.kodex.openai.SearchResponse
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.getOrThrow
import io.github.stream29.kodex.rpc.models.GeneratedImagePayload
import io.github.stream29.kodex.rpc.models.ImageGenToolArguments

internal val DefaultWebSearchModel: OpenAiModelId = OpenAiModelId("gpt-6.2-sol")

public data class WebSearchTarget(
    public val target: ProviderTarget,
    public val model: OpenAiModelId,
    public val effort: ReasoningEffort.Known,
)

/** Session-independent provider operations. The HTTP layer authorizes callers before dispatch. */
public interface GlobalProviderTools {
    public suspend fun runGlobalWebSearch(commands: SearchCommands): SearchResponse
    public suspend fun generateGlobalImage(arguments: ImageGenToolArguments): GeneratedImagePayload
}

public suspend fun OpenAiClient.searchForCli(
    commands: SearchCommands,
    sessionId: String,
    route: WebSearchTarget,
): SearchResponse =
    WebRunToolClient(
        client = this,
        sessionId = sessionId,
        model = route.model,
        effort = route.effort,
        target = route.target,
    ).run(commands).getOrThrow().copy(encryptedOutput = null)

public suspend fun OpenAiClient.generateImageForCli(
    arguments: ImageGenToolArguments,
    imageModel: String? = null,
    target: ProviderTarget,
): GeneratedImagePayload =
    try {
        val resolvedModel = imageModel?.trim()?.takeIf(String::isNotBlank)?.let(::OpenAiModelId)
            ?: ImageGenDefaultModel
        ImageGenerationToolClient(
            client = this,
            model = resolvedModel,
            target = target,
        ).generatePayload(arguments)
    } catch (failure: ImagePayloadInputRejected) {
        throw AgentImageInputUnsupported(failure.message.orEmpty())
    } catch (failure: ImagePayloadProviderFailed) {
        throw AgentProviderFailed(failure.message.orEmpty())
    }

public class AgentProviderFailed(message: String) : IllegalStateException(message)
public class AgentImageInputUnsupported(message: String) : IllegalArgumentException(message)

public data class SessionTitleTarget(
    public val target: ProviderTarget,
    public val selection: AgentProviderSelection.Responses,
)
