package io.github.stream29.kodex.openai.client

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.FreeformTool
import io.github.stream29.kodex.openai.FreeformToolFormat
import io.github.stream29.kodex.openai.ImageDetail
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.OpenAiFailureReason
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiResponsesProtocol
import io.github.stream29.kodex.openai.OpenAiResult
import io.github.stream29.kodex.openai.OpenAiVerbosity
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.Reasoning
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ReasoningItemContent
import io.github.stream29.kodex.openai.ReasoningSummary
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.ResponseInclude
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponseItemId
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.SearchCommands
import io.github.stream29.kodex.openai.SearchQuery
import io.github.stream29.kodex.openai.SearchRequest
import io.github.stream29.kodex.openai.SearchResponse
import io.github.stream29.kodex.openai.SearchSettings
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.openai.TextControls
import io.github.stream29.kodex.openai.TextFormat
import io.github.stream29.kodex.openai.ToolChoice
import io.github.stream29.kodex.openai.TokenUsage
import io.github.stream29.kodex.openai.client.contract.OpenAiModelCatalogFetchResult
import io.github.stream29.kodex.openai.client.contract.OpenAiResponseHeaders
import io.github.stream29.kodex.openai.client.contract.collectResponseEvents
import io.github.stream29.kodex.openai.client.contract.encodeResponsesBody
import io.github.stream29.kodex.openai.client.contract.encodeResponsesTools
import io.github.stream29.kodex.openai.client.contract.mergeCompletedOutputs
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

// Synthetic frames model Gate A; no captured account data or external endpoint is used.
private val deepSeek = OpenAiResponsesProtocol.DeepSeekResponses
private val flash = OpenAiModelId("deepseek-flash")
private val gateway = ProviderTarget("https://relay.invalid/path", "fixture", protocol = deepSeek)
private val high = Reasoning(ReasoningEffort.High, summary = ReasoningSummary.Detailed)
private val patchTool = FreeformTool("apply_patch", "Local grammar", FreeformToolFormat("grammar", "lark", "local"))
private val thought = ResponseItem.Reasoning(
    id = ResponseItemId("r"),
    content = listOf(ReasoningItemContent.ReasoningText("preserve")),
    encryptedContent = "synthetic",
)
private val function = ResponseItem.FunctionCall(ResponseItemId("f"), "update_plan", arguments = "{}", callId = "one")
private val custom = ResponseItem.CustomToolCall(ResponseItemId("c"), callId = "two", name = "apply_patch", input = "patch")

val deepSeekResponsesTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("outgoing bytes omit defaults, private options and custom grammar, but preserve image detail and JSON format") {
        val image = ContentItem.InputImage("data:image/png;base64,AAAA", ImageDetail.Original)
        val snapshot = projectResponsesApiRequest(
            model = flash,
            input = listOf(thought, ResponseItem.Message(role = MessageRole.User, content = listOf(image))),
            reasoning = high,
            threadId = "ignored",
            promptCacheKey = "ignored",
            parallelToolCalls = true,
            protocol = deepSeek,
        )
        val plain = OpenAiJsonCodec.parseToJsonElement(snapshot.encodeResponsesBody(deepSeek).decodeToString()).jsonObject
        assertEquals(setOf("model", "input", "stream", "reasoning"), plain.keys)
        assertEquals("""{"effort":"high"}""", plain["reasoning"].toString())
        assertEquals("true", plain["stream"].toString())
        assertEquals(setOf("type", "content"), plain.getValue("input").jsonArray[0].jsonObject.keys)
        assertTrue(plain.getValue("input").toString().contains("\"detail\":\"original\""))
        val tools = listOf(patchTool)
        val body = snapshot.copy(
            instructions = "prompt",
            tools = tools,
            text = TextControls(format = TextFormat("session_title", JsonObject(emptyMap()))),
        ).encodeResponsesBody(deepSeek)
        val wire = OpenAiJsonCodec.parseToJsonElement(body.decodeToString()).jsonObject
        assertEquals(encodeResponsesTools(deepSeek, tools), wire["tools"].toString())
        assertEquals(setOf("type", "name"), wire.getValue("tools").jsonArray.single().jsonObject.keys)
        assertEquals("\"auto\"", wire["tool_choice"].toString())
        assertEquals(setOf("format"), wire.getValue("text").jsonObject.keys)
        for (bad in listOf(
            snapshot.copy(store = true),
            snapshot.copy(previousResponseId = "remote"),
            snapshot.copy(include = setOf(ResponseInclude.ReasoningEncryptedContent)),
            snapshot.copy(serviceTier = ServiceTier.Ultrafast),
            snapshot.copy(text = TextControls(OpenAiVerbosity.High)),
            snapshot.copy(tools = listOf(patchTool.copy(name = "unavailable"))),
            snapshot.copy(toolChoice = ToolChoice.Required),
        )) assertFailsWith<IllegalArgumentException> { bad.encodeResponsesBody(deepSeek) }
    }

    test("tool frames round trip and only final matching output can complete with a shifted reasoning slot") {
        val events = listOf(
            ResponsesStreamEvent.OutputItemDone(0, thought),
            ResponsesStreamEvent.OutputItemAdded(1, function.copy(arguments = "")),
            ResponsesStreamEvent.FunctionCallArgumentsDelta("f", "one", "{", 1),
            ResponsesStreamEvent.FunctionCallArgumentsDone("f", "one", "{}", 1),
            ResponsesStreamEvent.OutputItemDone(1, function),
            ResponsesStreamEvent.OutputItemAdded(2, custom.copy(input = "")),
            ResponsesStreamEvent.ToolCallInputDelta("c", "two", "pa", 2),
            ResponsesStreamEvent.ToolCallInputDone("c", "two", "patch", 2),
            ResponsesStreamEvent.OutputItemDone(2, custom),
            ResponsesStreamEvent.Completed(Response("resp", listOf(function, custom))),
        )
        var closed = false
        val delivered = mutableListOf<ResponsesStreamEvent>()
        withTimeout(3000) {
            flow {
                try {
                    for (event in events) {
                        val json = OpenAiJsonCodec.encodeToString(ResponsesStreamEvent.serializer(), event)
                        emit(decodeObservedResponseEvent(json).event)
                    }
                    awaitCancellation()
                } finally {
                    closed = true
                }
            }.collectResponseEvents(deepSeek) { delivered += it.event }
        }
        assertTrue(closed)
        assertEquals(events.dropLast(1), delivered.dropLast(1))
        assertEquals(listOf(thought, function, custom), assertIs<ResponsesStreamEvent.Completed>(delivered.last()).response.output)
        for (invalid in listOf(
            ResponsesStreamEvent.FunctionCallArgumentsDone("f", "other", "{}", 1),
            ResponsesStreamEvent.FunctionCallArgumentsDone("f", "one", "mismatch", 1),
            ResponsesStreamEvent.ToolCallInputDelta("c", "two", "fragment", 1),
        )) {
            assertFailsWith<IllegalStateException> {
                flowOf<ResponsesStreamEvent>(events[0], events[1], invalid, events[4], events[8], events.last())
                    .collectResponseEvents(deepSeek) {}
            }
        }
        val indexed = mapOf(0L to thought, 1L to function)
        for (invalid in listOf(
            listOf(thought.copy(encryptedContent = "different"), function),
            listOf(thought, function.copy(arguments = "mismatch")),
            listOf(thought, function, custom.copy(callId = "one")),
            listOf(thought, function, ResponseItem.Other),
        )) assertFailsWith<IllegalStateException> {
            mergeCompletedOutputs(indexed, invalid, protocol = deepSeek)
        }
        assertFailsWith<IllegalStateException> { mergeCompletedOutputs(mapOf(2L to custom), emptyList(), protocol = deepSeek) }
        assertFalse(mergeCompletedOutputs(indexed, listOf(function)).outputAligned)
    }

    test("only a structured DeepSeek Responses 400 refines the exact context limit sentence") {
        fun classify(message: String, protocol: OpenAiResponsesProtocol = deepSeek,
                     operation: ResponsesEndpoint = ResponsesEndpoint.Responses, status: Int = 400) =
            """{"error":{"message":"$message","type":"invalid_request_error","code":"invalid_request_error"}}"""
                .httpFailureDiagnostic(protocol = protocol, operation = operation, status = status)
        val example = "This model's maximum context length is 123456 tokens. Please reduce input."
        assertEquals(OpenAiFailureReason.ContextLengthExceeded, classify(example).reason)
        assertEquals(example, classify(example).errorMessage)
        assertEquals(OpenAiFailureReason.InvalidRequest, classify(example, OpenAiResponsesProtocol.CodexApi).reason)
        assertEquals(OpenAiFailureReason.InvalidRequest, classify(example, operation = ResponsesEndpoint.Search).reason)
        assertEquals(OpenAiFailureReason.InvalidRequest, classify(example, status = 413).reason)
        for (message in listOf("The reasoning_text in the thinking mode must be passed back to the API",
            "too many tokens", example.replace("123456", "0"), example.replace("tokens", "tokensExtra"))) {
            assertEquals(OpenAiFailureReason.InvalidRequest, classify(message).reason)
        }
    }

    test("explicit gateway protocol controls request bytes, first terminal, trace id and quota-aware retries") {
        val attempts = mutableListOf<OpenAiAttemptResult>()
        val shapes = mutableListOf<OpenAiRequestShape>()
        val observer = OpenAiTransportObserver { shape ->
            shapes += shape
            object : OpenAiCallObservation {
                override fun startAttempt(number: Int) = object : OpenAiAttemptObservation {
                    override fun stage(stage: OpenAiAttemptStage) = Unit
                    override fun finish(result: OpenAiAttemptResult) { attempts += result }
                }
                override fun finish(outcome: OpenAiCallOutcome, usage: TokenUsage?) = Unit
            }
        }
        val requests = mutableListOf<okhttp3.Request>()
        val bodies = mutableListOf<String>()
        var status = 200
        var payload = "data: {\"type\":\"response.completed\",\"response\":{\"id\":\"ok\"}}\n\n" +
            "data: {\"type\":\"error\",\"message\":\"late\"}\n\n"
        val config = OpenAiClientConfig(
            retry = OpenAiClientRetryConfig(maxRetries = 1, baseDelayMillis = 1, maxDelayMillis = 1, randomizationMillis = 0),
            requestCompressionOverrides = mapOf(OpenAiCompressionEndpoint.parse(gateway.baseUrl) to OpenAiRequestCompression.Gzip),
        )
        OpenAiClient(config, observer, ProcessOpenAiZstdSupport, configureOkHttp = {
            addInterceptor { chain ->
                val request = chain.request()
                requests += request
                val buffer = Buffer()
                request.body?.writeTo(buffer)
                bodies += buffer.readUtf8()
                val mediaType = when {
                    status != 200 -> "text/html"
                    request.url.encodedPath.endsWith("/alpha/search") -> "application/json"
                    else -> "text/event-stream"
                }
                okhttp3.Response.Builder().request(request).code(status).message("synthetic")
                    .protocol(Protocol.HTTP_1_1)
                    .header("Content-Type", mediaType)
                    .header("x-ds-trace-id", "trace-${requests.size}")
                    .header("x-request-id", "fallback")
                    .header("x-oai-request-id", "ignored-gateway-id")
                    .header("x-codex-turn-state", "ignored")
                    .body(payload.toResponseBody(mediaType.toMediaType())).build()
            }
        }).use { client ->
            var headers: OpenAiResponseHeaders? = null
            val response = client.createResponse(
                flash, emptyList(), instructions = "context".repeat(1000), reasoning = high, tools = listOf(patchTool),
                target = gateway, turnState = "ignored", onResponseHeaders = { headers = it },
            ).toList()
            assertIs<ResponsesStreamEvent.Completed>(response.single())
            assertNull(headers?.turnState)
            assertEquals("trace-1", headers?.requestId)
            assertEquals("deepseek", shapes.single().provider)
            assertFalse(shapes.single().sessionState)
            assertEquals("identity", attempts.single().requestEncoding)
            assertEquals("trace-1", attempts.single().requestId)
            assertNull(attempts.single().oaiRequestId)
            assertEquals(bodies.single().encodeToByteArray().size.toLong(), attempts.single().requestRawBytes)
            assertEquals("/path/responses", requests.single().url.encodedPath)
            status = 402
            payload = "<html>billing</html>"
            val quota = assertFailsWith<OpenAiHttpStreamException> {
                client.createResponse(flash, emptyList(), target = gateway).toList()
            }
            assertEquals(OpenAiFailureReason.InsufficientQuota, quota.failureDiagnostic?.reason)
            assertEquals("trace-2", quota.failureDiagnostic?.requestId)
            assertNull(quota.failureDiagnostic?.oaiRequestId)
            assertEquals("trace-2", attempts.last().requestId)
            assertNull(attempts.last().oaiRequestId)
            payload = ""
            val catalog = assertIs<OpenAiModelCatalogFetchResult.HttpFailure>(client.fetchModelCatalog(gateway))
            assertEquals(OpenAiFailureReason.InsufficientQuota, catalog.diagnostic?.reason)
            assertEquals(402, catalog.statusCode)
            status = 422
            payload = "{invalid"
            val invalid = assertFailsWith<OpenAiHttpStreamException> {
                client.createResponse(flash, emptyList(), target = gateway).toList()
            }
            assertEquals(422, invalid.status)
            assertEquals(4, requests.size)
            status = 503
            payload = """{"error":{"type":"insufficient_quota","message":"exhausted"}}"""
            val search = SearchRequest("synthetic", flash, high)
            val denied = client.search(search, gateway)
            assertTrue(denied is OpenAiResult.Failure)
            assertEquals(OpenAiFailureReason.InsufficientQuota, denied.error.diagnostic?.reason)
            assertEquals(503, denied.error.diagnostic?.httpStatus)
            assertEquals("trace-5", denied.error.diagnostic?.requestId)
            assertEquals(5, requests.size, "A structured quota failure must stop retries even on HTTP 503")
            payload = "<html>overloaded</html>"
            val busy = client.search(search, gateway)
            assertTrue(busy is OpenAiResult.Failure)
            assertEquals(503, busy.error.diagnostic?.httpStatus)
            assertEquals("trace-7", busy.error.diagnostic?.requestId)
            assertEquals(7, requests.size, "An unclassified HTTP 503 must consume the one available retry")
            status = 200
            payload = """{"output":"{\"answer\":1}","results":[]}"""
            val query = search.copy(
                commands = SearchCommands(searchQuery = listOf(SearchQuery("synthetic", recency = 5))),
                settings = SearchSettings(), maxOutputTokens = 10000L,
            )
            val result = client.search(query, gateway)
            assertTrue(result is OpenAiResult.Success)
            assertEquals(SearchResponse(output = """{"answer":1}"""), result.value)
            assertEquals("POST", requests.last().method)
            assertEquals("/path/alpha/search", requests.last().url.encodedPath)
            val sent = OpenAiJsonCodec.decodeFromString(SearchRequest.serializer(), bodies.last())
            assertEquals(query.copy(reasoning = Reasoning(ReasoningEffort.High)), sent)
            assertFailsWith<IllegalArgumentException> {
                client.search(query.copy(reasoning = Reasoning(ReasoningEffort.Auto)), gateway)
            }
            assertEquals(8, requests.size)
            for (request in requests) {
                assertEquals("Bearer fixture", request.header("Authorization"))
                assertNull(request.url.query)
                for (header in listOf("Content-Encoding", "version", "originator", "ChatGPT-Account-ID",
                    "x-codex-turn-state", "x-codex-routing-hint")) assertNull(request.header(header))
            }
        }
    }
}
