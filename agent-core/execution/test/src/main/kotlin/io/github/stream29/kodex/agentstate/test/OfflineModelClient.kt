package io.github.stream29.kodex.agentstate.test

import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.client.contract.RemoteCompactionPurpose
import io.github.stream29.kodex.openai.client.contract.OpenAiModelCatalogFetchResult
import io.github.stream29.kodex.openai.client.contract.OpenAiResponseHeaders

/** Sampling outcomes come from model actions. No transport is available during replay. */
public object OfflineModelClient : OpenAiClient {
    override suspend fun fetchModelCatalog(target: ProviderTarget): OpenAiModelCatalogFetchResult =
        OpenAiModelCatalogFetchResult.Success(ModelsResponse())

    override suspend fun createResponse(
        model: OpenAiModelId, input: List<ResponseItem>, instructions: String, store: Boolean,
        previousResponseId: String?, tools: List<ToolSpec>, toolChoice: ToolChoice, parallelToolCalls: Boolean,
        reasoning: Reasoning, include: Set<ResponseInclude>, serviceTier: ServiceTier, promptCacheKey: String?,
        text: TextControls, installationId: String?, sessionId: String?, threadId: String?, turnId: String?,
        windowId: String?, threadSource: String?, turnTrigger: String?, turnState: String?,
        onResponseHeaders: suspend (OpenAiResponseHeaders) -> Unit, target: ProviderTarget,
    ): Nothing = offline()

    override suspend fun createRemoteCompactionV2Response(
        request: ResponsesApiRequest,
        target: ProviderTarget,
        purpose: RemoteCompactionPurpose,
    ): Nothing = offline()
    override suspend fun generateImage(request: ImageGenerationRequest, target: ProviderTarget): Nothing = offline()
    override suspend fun editImage(request: ImageEditRequest, target: ProviderTarget): Nothing = offline()
    override suspend fun search(request: SearchRequest, target: ProviderTarget): Nothing = offline()
    override suspend fun getCodexAccountUsage(target: ProviderTarget): Nothing = offline()
    override suspend fun listCodexRateLimitResetCredits(target: ProviderTarget): Nothing = offline()
    override suspend fun consumeCodexRateLimitResetCredit(request: CodexRateLimitResetConsumeRequest, target: ProviderTarget): Nothing = offline()
    override suspend fun getCodexTokenUsageProfile(target: ProviderTarget): Nothing = offline()
    override fun close(): Unit = Unit

    private fun offline(): Nothing = error("Unexpected remote operation in a state-machine replay")
}
