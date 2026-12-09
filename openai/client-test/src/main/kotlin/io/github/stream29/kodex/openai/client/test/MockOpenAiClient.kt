package io.github.stream29.kodex.openai.client.test

import io.github.stream29.kodex.openai.CodexAccountUsageResponse
import io.github.stream29.kodex.openai.CodexRateLimitResetConsumeRequest
import io.github.stream29.kodex.openai.CodexRateLimitResetConsumeResponse
import io.github.stream29.kodex.openai.CodexRateLimitResetCreditsResponse
import io.github.stream29.kodex.openai.CodexTokenUsageProfile
import io.github.stream29.kodex.openai.codexTurnClientMetadataOrNull
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.github.stream29.kodex.openai.ImageEditRequest
import io.github.stream29.kodex.openai.ImageGenerationRequest
import io.github.stream29.kodex.openai.ImageResponse
import io.github.stream29.kodex.openai.ModelsResponse
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiResponseResult
import io.github.stream29.kodex.openai.OpenAiSubscriptionAuthState
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.Reasoning
import io.github.stream29.kodex.openai.RemoteCompactionV2Response
import io.github.stream29.kodex.openai.ResponseInclude
import io.github.stream29.kodex.openai.ResponsesApiRequest
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.SearchRequest
import io.github.stream29.kodex.openai.SearchResponse
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.openai.TextControls
import io.github.stream29.kodex.openai.ToolChoice
import io.github.stream29.kodex.openai.ToolSpec
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.client.contract.OpenAiModelCatalogFetchResult
import io.github.stream29.kodex.openai.client.contract.OpenAiResponseHeaders
import kotlinx.coroutines.flow.Flow

public fun mockOpenAiClient(
    block: MockOpenAiClientBuilder.() -> Unit = {},
): OpenAiClient =
    MockOpenAiClientBuilderImpl().apply(block).build()

internal class MockOpenAiClientBuilderImpl : MockOpenAiClientBuilder {
    private var listModelsHandler: suspend (ProviderTarget?) -> OpenAiResponseResult<ModelsResponse> = {
        missingHandler("listModels")
    }
    private var fetchModelCatalogHandler: (suspend (ProviderTarget?) -> OpenAiModelCatalogFetchResult)? = null
    private var getCodexAccountUsageHandler:
        suspend (ProviderTarget?) -> OpenAiResponseResult<CodexAccountUsageResponse> = {
            missingHandler("getCodexAccountUsage")
        }
    private var listCodexRateLimitResetCreditsHandler:
        suspend (ProviderTarget?) -> OpenAiResponseResult<CodexRateLimitResetCreditsResponse> = {
            missingHandler("listCodexRateLimitResetCredits")
        }
    private var consumeCodexRateLimitResetCreditHandler:
        suspend (
            CodexRateLimitResetConsumeRequest,
            OpenAiSubscriptionAuthState,
            ProviderTarget?,
        ) -> OpenAiResponseResult<CodexRateLimitResetConsumeResponse> = { _, _, _ ->
            missingHandler("consumeCodexRateLimitResetCredit")
        }
    private var getCodexTokenUsageProfileHandler:
        suspend (ProviderTarget?) -> OpenAiResponseResult<CodexTokenUsageProfile> = {
            missingHandler("getCodexTokenUsageProfile")
        }
    private var createResponseHandler: suspend (ResponsesApiRequest) -> Flow<ResponsesStreamEvent> = {
        missingHandler("createResponse")
    }
    private var codexResponseHandler: (suspend (
        ResponsesApiRequest,
        suspend (OpenAiResponseHeaders) -> Unit,
        ProviderTarget?,
    ) -> Flow<ResponsesStreamEvent>)? = null
    private var createRemoteCompactionV2ResponseHandler:
        suspend (ResponsesApiRequest, ProviderTarget?) -> RemoteCompactionV2Response = { _, _ ->
            missingHandler("createRemoteCompactionV2Response")
        }
    private var generateImageHandler:
        suspend (ImageGenerationRequest, ProviderTarget?) -> OpenAiResponseResult<ImageResponse> = { _, _ ->
            missingHandler("generateImage")
        }
    private var editImageHandler:
        suspend (ImageEditRequest, ProviderTarget?) -> OpenAiResponseResult<ImageResponse> = { _, _ ->
            missingHandler("editImage")
        }
    private var searchHandler:
        suspend (SearchRequest, ProviderTarget?) -> OpenAiResponseResult<SearchResponse> = { _, _ ->
            missingHandler("search")
        }

    override fun listModels(handler: suspend () -> OpenAiResponseResult<ModelsResponse>): Unit {
        listModelsHandler = { _ -> handler() }
    }

    override fun listModelsWithTarget(handler: suspend (ProviderTarget?) -> OpenAiResponseResult<ModelsResponse>): Unit {
        listModelsHandler = handler
    }

    override fun fetchModelCatalog(handler: suspend () -> OpenAiModelCatalogFetchResult): Unit {
        fetchModelCatalogHandler = { _ -> handler() }
    }

    override fun fetchModelCatalogWithTarget(handler: suspend (ProviderTarget?) -> OpenAiModelCatalogFetchResult): Unit {
        fetchModelCatalogHandler = handler
    }

    override fun getCodexAccountUsage(
        handler: suspend () -> OpenAiResponseResult<CodexAccountUsageResponse>,
    ): Unit {
        getCodexAccountUsageHandler = { _ -> handler() }
    }

    override fun getCodexAccountUsageWithTarget(
        handler: suspend (ProviderTarget?) -> OpenAiResponseResult<CodexAccountUsageResponse>,
    ): Unit {
        getCodexAccountUsageHandler = handler
    }

    override fun listCodexRateLimitResetCredits(
        handler: suspend () -> OpenAiResponseResult<CodexRateLimitResetCreditsResponse>,
    ): Unit {
        listCodexRateLimitResetCreditsHandler = { _ -> handler() }
    }

    override fun listCodexRateLimitResetCreditsWithTarget(
        handler: suspend (ProviderTarget?) -> OpenAiResponseResult<CodexRateLimitResetCreditsResponse>,
    ): Unit {
        listCodexRateLimitResetCreditsHandler = handler
    }

    override fun consumeCodexRateLimitResetCredit(
        handler:
            suspend (
                CodexRateLimitResetConsumeRequest,
                OpenAiSubscriptionAuthState,
            ) ->
                OpenAiResponseResult<CodexRateLimitResetConsumeResponse>,
    ): Unit {
        consumeCodexRateLimitResetCreditHandler = { request, expectedAccount, _ ->
            handler(request, expectedAccount)
        }
    }

    override fun consumeCodexRateLimitResetCreditWithTarget(
        handler:
            suspend (
                CodexRateLimitResetConsumeRequest,
                OpenAiSubscriptionAuthState,
                ProviderTarget?,
            ) ->
                OpenAiResponseResult<CodexRateLimitResetConsumeResponse>,
    ): Unit {
        consumeCodexRateLimitResetCreditHandler = handler
    }

    override fun getCodexTokenUsageProfile(
        handler: suspend () -> OpenAiResponseResult<CodexTokenUsageProfile>,
    ): Unit {
        getCodexTokenUsageProfileHandler = { _ -> handler() }
    }

    override fun getCodexTokenUsageProfileWithTarget(
        handler: suspend (ProviderTarget?) -> OpenAiResponseResult<CodexTokenUsageProfile>,
    ): Unit {
        getCodexTokenUsageProfileHandler = handler
    }

    override fun createResponse(handler: suspend (ResponsesApiRequest) -> Flow<ResponsesStreamEvent>): Unit {
        createResponseHandler = handler
    }

    override fun createResponse(
        handler: suspend (
            ResponsesApiRequest,
            suspend (OpenAiResponseHeaders) -> Unit,
        ) -> Flow<ResponsesStreamEvent>,
    ): Unit {
        codexResponseHandler = { request, onResponseHeaders, _ ->
            handler(request, onResponseHeaders)
        }
    }

    override fun createResponseWithTarget(
        handler: suspend (
            ResponsesApiRequest,
            suspend (OpenAiResponseHeaders) -> Unit,
            ProviderTarget?,
        ) -> Flow<ResponsesStreamEvent>,
    ): Unit {
        codexResponseHandler = handler
    }

    override fun createRemoteCompactionV2Response(
        handler: suspend (ResponsesApiRequest) -> RemoteCompactionV2Response,
    ): Unit {
        createRemoteCompactionV2ResponseHandler = { request, _ -> handler(request) }
    }

    override fun createRemoteCompactionV2ResponseWithTarget(
        handler: suspend (ResponsesApiRequest, ProviderTarget?) -> RemoteCompactionV2Response,
    ): Unit {
        createRemoteCompactionV2ResponseHandler = handler
    }

    override fun generateImage(handler: suspend (ImageGenerationRequest) -> OpenAiResponseResult<ImageResponse>): Unit {
        generateImageHandler = { request, _ -> handler(request) }
    }

    override fun generateImageWithTarget(
        handler: suspend (ImageGenerationRequest, ProviderTarget?) -> OpenAiResponseResult<ImageResponse>,
    ): Unit {
        generateImageHandler = handler
    }

    override fun editImage(handler: suspend (ImageEditRequest) -> OpenAiResponseResult<ImageResponse>): Unit {
        editImageHandler = { request, _ -> handler(request) }
    }

    override fun editImageWithTarget(
        handler: suspend (ImageEditRequest, ProviderTarget?) -> OpenAiResponseResult<ImageResponse>,
    ): Unit {
        editImageHandler = handler
    }

    override fun search(handler: suspend (SearchRequest) -> OpenAiResponseResult<SearchResponse>): Unit {
        searchHandler = { request, _ -> handler(request) }
    }

    override fun searchWithTarget(
        handler: suspend (SearchRequest, ProviderTarget?) -> OpenAiResponseResult<SearchResponse>,
    ): Unit {
        searchHandler = handler
    }

    override fun build(): OpenAiClient {
        val simpleResponseHandler = createResponseHandler
        val responseHandler: suspend (
            ResponsesApiRequest,
            suspend (OpenAiResponseHeaders) -> Unit,
            ProviderTarget?,
        ) -> Flow<ResponsesStreamEvent> = codexResponseHandler ?: { request, _, _ ->
            simpleResponseHandler(request)
        }
        return MockOpenAiClient(
            listModelsHandler = listModelsHandler,
            fetchModelCatalogHandler = fetchModelCatalogHandler,
            getCodexAccountUsageHandler = getCodexAccountUsageHandler,
            listCodexRateLimitResetCreditsHandler = listCodexRateLimitResetCreditsHandler,
            consumeCodexRateLimitResetCreditHandler = consumeCodexRateLimitResetCreditHandler,
            getCodexTokenUsageProfileHandler = getCodexTokenUsageProfileHandler,
            codexResponseHandler = responseHandler,
            createRemoteCompactionV2ResponseHandler = createRemoteCompactionV2ResponseHandler,
            generateImageHandler = generateImageHandler,
            editImageHandler = editImageHandler,
            searchHandler = searchHandler,
        )
    }
}

private class MockOpenAiClient(
    private val listModelsHandler: suspend (ProviderTarget?) -> OpenAiResponseResult<ModelsResponse>,
    private val fetchModelCatalogHandler: (suspend (ProviderTarget?) -> OpenAiModelCatalogFetchResult)?,
    private val getCodexAccountUsageHandler: suspend (ProviderTarget?) -> OpenAiResponseResult<CodexAccountUsageResponse>,
    private val listCodexRateLimitResetCreditsHandler:
        suspend (ProviderTarget?) -> OpenAiResponseResult<CodexRateLimitResetCreditsResponse>,
    private val consumeCodexRateLimitResetCreditHandler:
        suspend (
            CodexRateLimitResetConsumeRequest,
            OpenAiSubscriptionAuthState,
            ProviderTarget?,
        ) -> OpenAiResponseResult<CodexRateLimitResetConsumeResponse>,
    private val getCodexTokenUsageProfileHandler: suspend (ProviderTarget?) -> OpenAiResponseResult<CodexTokenUsageProfile>,
    private val codexResponseHandler:
        suspend (
            ResponsesApiRequest,
            suspend (OpenAiResponseHeaders) -> Unit,
            ProviderTarget?,
        ) -> Flow<ResponsesStreamEvent>,
    private val createRemoteCompactionV2ResponseHandler:
        suspend (ResponsesApiRequest, ProviderTarget?) -> RemoteCompactionV2Response,
    private val generateImageHandler:
        suspend (ImageGenerationRequest, ProviderTarget?) -> OpenAiResponseResult<ImageResponse>,
    private val editImageHandler:
        suspend (ImageEditRequest, ProviderTarget?) -> OpenAiResponseResult<ImageResponse>,
    private val searchHandler: suspend (SearchRequest, ProviderTarget?) -> OpenAiResponseResult<SearchResponse>,
) : OpenAiClient {
    override suspend fun listModels(target: ProviderTarget?): OpenAiResponseResult<ModelsResponse> =
        listModelsHandler(target)

    override suspend fun fetchModelCatalog(target: ProviderTarget?): OpenAiModelCatalogFetchResult =
        fetchModelCatalogHandler?.invoke(target) ?: super.fetchModelCatalog(target)

    override suspend fun getCodexAccountUsage(
        target: ProviderTarget?,
    ): OpenAiResponseResult<CodexAccountUsageResponse> =
        getCodexAccountUsageHandler(target)

    override suspend fun listCodexRateLimitResetCredits(
        target: ProviderTarget?,
    ): OpenAiResponseResult<CodexRateLimitResetCreditsResponse> =
        listCodexRateLimitResetCreditsHandler(target)

    override suspend fun consumeCodexRateLimitResetCredit(
        request: CodexRateLimitResetConsumeRequest,
        expectedAccount: OpenAiSubscriptionAuthState,
        target: ProviderTarget?,
    ): OpenAiResponseResult<CodexRateLimitResetConsumeResponse> =
        consumeCodexRateLimitResetCreditHandler(request, expectedAccount, target)

    override suspend fun getCodexTokenUsageProfile(
        target: ProviderTarget?,
    ): OpenAiResponseResult<CodexTokenUsageProfile> =
        getCodexTokenUsageProfileHandler(target)

    override suspend fun createResponse(
        model: OpenAiModelId,
        input: List<io.github.stream29.kodex.openai.ResponseItem>,
        instructions: String,
        store: Boolean,
        previousResponseId: String?,
        tools: List<ToolSpec>,
        toolChoice: ToolChoice,
        parallelToolCalls: Boolean,
        reasoning: Reasoning,
        include: Set<ResponseInclude>,
        serviceTier: ServiceTier,
        promptCacheKey: String?,
        text: TextControls,
        installationId: String?,
        sessionId: String?,
        threadId: String?,
        turnId: String?,
        windowId: String?,
        threadSource: String?,
        turnTrigger: String?,
        turnState: String?,
        onResponseHeaders: suspend (OpenAiResponseHeaders) -> Unit,
        target: ProviderTarget?,
    ): Flow<ResponsesStreamEvent> =
        codexResponseHandler(
            ResponsesApiRequest(
                model = model,
                input = input,
                instructions = instructions,
                store = store,
                previousResponseId = previousResponseId,
                tools = tools,
                toolChoice = toolChoice,
                parallelToolCalls = parallelToolCalls,
                reasoning = reasoning,
                include = include,
                serviceTier = serviceTier,
                promptCacheKey = promptCacheKey ?: threadId,
                text = text,
                clientMetadata = codexTurnClientMetadataOrNull(
                    json = OpenAiJsonCodec,
                    installationId = installationId,
                    sessionId = sessionId,
                    threadId = threadId,
                    turnId = turnId,
                    windowId = windowId,
                    threadSource = threadSource,
                    turnTrigger = turnTrigger,
                    turnState = turnState,
                ),
            ),
            onResponseHeaders,
            target,
        )

    override suspend fun createRemoteCompactionV2Response(
        request: ResponsesApiRequest,
        target: ProviderTarget?,
    ): RemoteCompactionV2Response =
        createRemoteCompactionV2ResponseHandler(request, target)

    override suspend fun generateImage(
        request: ImageGenerationRequest,
        target: ProviderTarget?,
    ): OpenAiResponseResult<ImageResponse> =
        generateImageHandler(request, target)

    override suspend fun editImage(
        request: ImageEditRequest,
        target: ProviderTarget?,
    ): OpenAiResponseResult<ImageResponse> =
        editImageHandler(request, target)

    override suspend fun search(
        request: SearchRequest,
        target: ProviderTarget?,
    ): OpenAiResponseResult<SearchResponse> =
        searchHandler(request, target)
}

private fun <T> missingHandler(name: String): T =
    throw IllegalStateException("MockOpenAiClient handler is not configured for `$name`.")
