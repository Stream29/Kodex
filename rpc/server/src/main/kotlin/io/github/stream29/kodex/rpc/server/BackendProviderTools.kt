package io.github.stream29.kodex.rpc.server

import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.SearchCommands
import io.github.stream29.kodex.openai.SearchResponse
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.getOrThrow
import io.github.stream29.kodex.rpc.models.GeneratedImagePayload
import io.github.stream29.kodex.rpc.models.ImageGenToolArguments
import io.github.stream29.kodex.tool.imagegeneration.ImageGenerationToolClient
import io.github.stream29.kodex.tool.imagegeneration.ImagePayloadInputRejected
import io.github.stream29.kodex.tool.imagegeneration.ImagePayloadProviderFailed
import io.github.stream29.kodex.tool.webrun.WebRunToolClient

/** Session-independent provider operations. The HTTP layer authorizes callers before dispatch. */
public interface GlobalProviderTools {
    public suspend fun runGlobalWebSearch(commands: SearchCommands, model: String?): SearchResponse
    public suspend fun generateGlobalImage(arguments: ImageGenToolArguments): GeneratedImagePayload
}

internal suspend fun OpenAiClient.searchForCli(
    commands: SearchCommands,
    sessionId: String,
    model: OpenAiModelId,
): SearchResponse =
    WebRunToolClient(client = this, sessionId = sessionId, modelProvider = { model })
        .run(commands).getOrThrow().copy(encryptedOutput = null)

internal suspend fun OpenAiClient.generateImageForCli(arguments: ImageGenToolArguments): GeneratedImagePayload =
    try {
        ImageGenerationToolClient(client = this).generatePayload(arguments)
    } catch (failure: ImagePayloadInputRejected) {
        throw AgentImageInputUnsupported(failure.message.orEmpty())
    } catch (failure: ImagePayloadProviderFailed) {
        throw AgentProviderFailed(failure.message.orEmpty())
    }
