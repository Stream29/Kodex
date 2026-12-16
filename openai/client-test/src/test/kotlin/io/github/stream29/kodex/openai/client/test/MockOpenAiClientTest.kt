package io.github.stream29.kodex.openai.client.test

import io.github.stream29.kodex.openai.client.contract.OpenAiModelCatalogFetchResult
import de.infix.testBalloon.framework.core.testSuite

import io.github.stream29.kodex.openai.ImageData
import io.github.stream29.kodex.openai.ImageGenerationRequest
import io.github.stream29.kodex.openai.ImageResponse
import io.github.stream29.kodex.openai.ModelsResponse
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiResult
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.CodexResponsesClientMetadata
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.RemoteCompactionV2Response
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponsesApiRequest
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith



val mockOpenAiClientTest by testSuite {
    test("configured handlers return dsl values") {
        val client = mockOpenAiClient {
            fetchModelCatalog { OpenAiModelCatalogFetchResult.Success(ModelsResponse()) }
            generateImage { request ->
                OpenAiResult.Success(
                    ImageResponse(
                        created = 1,
                        data = listOf(ImageData("image:${request.prompt}")),
                    ),
                )
            }
        }

        assertEquals(OpenAiModelCatalogFetchResult.Success(ModelsResponse()), client.fetchModelCatalog(ProviderTarget("https://example.invalid", "test")))
        assertEquals(
            OpenAiResult.Success(ImageResponse(created = 1, data = listOf(ImageData("image:draw")))),
            client.generateImage(ImageGenerationRequest(prompt = "draw", model = OpenAiModelId("gpt-image-2")), target = ProviderTarget("https://example.invalid", "test")),
        )
    }

    test("stream handler returns flow") {
        val completed = ResponsesStreamEvent.Completed(Response(id = "done"))
        val request = ResponsesApiRequest(model = OpenAiModelId("model"), input = emptyList())
        val client = mockOpenAiClient {
            createResponse { flowOf(completed) }
        }

        assertEquals(
            listOf(completed),
            client.createResponse(
                model = request.model,
                input = request.input,
                target = ProviderTarget("https://example.invalid", "test"),
            ).toList(),
        )
    }

    test("built simple response handlers are independent of later builder mutation") {
        val builder = MockOpenAiClientBuilderImpl()
        val firstEvent = ResponsesStreamEvent.Completed(Response(id = "first"))
        val secondEvent = ResponsesStreamEvent.Completed(Response(id = "second"))
        builder.createResponse { _: ResponsesApiRequest -> flowOf(firstEvent) }
        val first = builder.build()
        builder.createResponse { _: ResponsesApiRequest -> flowOf(secondEvent) }
        val second = builder.build()

        assertEquals(
            listOf(firstEvent),
            first.createResponse(OpenAiModelId("model"), emptyList(), target = ProviderTarget("https://example.invalid", "test")).toList(),
        )
        assertEquals(
            listOf(secondEvent),
            second.createResponse(OpenAiModelId("model"), emptyList(), target = ProviderTarget("https://example.invalid", "test")).toList(),
        )
    }

    test("built full response handlers are independent and retain explicit override") {
        val builder = MockOpenAiClientBuilderImpl()
        val firstEvent = ResponsesStreamEvent.Completed(Response(id = "full-first"))
        val secondEvent = ResponsesStreamEvent.Completed(Response(id = "full-second"))
        builder.createResponse { _, _ -> flowOf(firstEvent) }
        val first = builder.build()
        builder.createResponse { _: ResponsesApiRequest -> error("Full handler should take precedence") }
        builder.createResponse { _, _ -> flowOf(secondEvent) }
        val second = builder.build()

        assertEquals(
            listOf(firstEvent),
            first.createResponse(OpenAiModelId("model"), emptyList(), target = ProviderTarget("https://example.invalid", "test")).toList(),
        )
        assertEquals(
            listOf(secondEvent),
            second.createResponse(OpenAiModelId("model"), emptyList(), target = ProviderTarget("https://example.invalid", "test")).toList(),
        )
    }

    test("remote compaction v2 handler receives request-owned transport values") {
        val completed = ResponsesStreamEvent.Completed(Response(id = "done"))
        val request = ResponsesApiRequest(
            model = OpenAiModelId("model"),
            input = emptyList(),
            clientMetadata = CodexResponsesClientMetadata(
                installationId = "install",
                threadId = "thread",
                windowId = "thread:0",
                turnMetadata = "metadata",
            ),
        )
        var observedRequest: ResponsesApiRequest? = null
        val client = mockOpenAiClient {
            createRemoteCompactionV2Response { rawRequest ->
                observedRequest = rawRequest
                RemoteCompactionV2Response(
                    compactionOutput = ResponseItem.Compaction(encryptedContent = "compact"),
                    completedResponse = completed.response,
                )
            }
        }

        assertEquals(
            completed.response,
            client.createRemoteCompactionV2Response(request, target = ProviderTarget("https://example.invalid", "test")).completedResponse,
        )
        assertEquals(request, observedRequest)
        assertEquals("install", observedRequest?.clientMetadata?.installationId)
        assertEquals("metadata", observedRequest?.clientMetadata?.turnMetadata)
        assertEquals("thread:0", observedRequest?.clientMetadata?.windowId)
    }

    test("unconfigured handlers fail clearly") {
        val client = mockOpenAiClient()

        assertFailsWith<IllegalStateException> {
            client.fetchModelCatalog(ProviderTarget("https://example.invalid", "test"))
        }
    }

    test("target-aware handlers receive per-request ProviderTarget") {
        val relay = ProviderTarget(baseUrl = "https://relay.example.com/v1", bearerToken = "sk-relay")
        var observedListTarget: ProviderTarget? = null
        var observedResponseTarget: ProviderTarget? = null
        val completed = ResponsesStreamEvent.Completed(Response(id = "done"))

        val client = mockOpenAiClient {
            fetchModelCatalogWithTarget { target ->
                observedListTarget = target
                OpenAiModelCatalogFetchResult.Success(ModelsResponse())
            }
            createResponseWithTarget { _, _, target ->
                observedResponseTarget = target
                flowOf(completed)
            }
        }

        assertEquals(OpenAiModelCatalogFetchResult.Success(ModelsResponse()), client.fetchModelCatalog(target = relay))
        assertEquals(relay, observedListTarget)
        assertEquals(
            listOf(completed),
            client.createResponse(OpenAiModelId("gpt-6.2-sol"), emptyList(), target = relay).toList(),
        )
        assertEquals(relay, observedResponseTarget)
    }
}
