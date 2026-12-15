package io.github.stream29.kodex.cli.sessiontitle

import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import kotlinx.serialization.json.JsonPrimitive

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.openai.OpenAiResponsesProtocol
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.ResponseError
import io.github.stream29.kodex.openai.CodexResponsesMetadata
import io.github.stream29.kodex.openai.CodexResponsesRequestKind
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponsesApiRequest
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertIs
import kotlin.test.assertTrue

val openAiSessionTitleGeneratorTest by testSuite {
    test("required target rejects before accessing the client") {
        val client = mockOpenAiClient { createResponse { error("Must not use fallback auth") } }
        val result = OpenAiSessionTitleGenerator(client) { null }
            .generateTitle("Title this.", OpenAiModelId("test"), ReasoningEffort.Low)
        assertEquals(SessionTitleGenerationResult.Rejected("No title provider is configured."), result)
    }

    test("a stale title selection is skipped and an error terminates collection before a later completion") {
        val model = OpenAiModelId("deepseek-flash")
        val selection = AgentProviderSelection.Responses("ds", model, ReasoningEffort.High)
        val target = ProviderTarget("https://gateway.invalid", "fixture", protocol = OpenAiResponsesProtocol.DeepSeekResponses)
        var requests = 0
        val client = mockOpenAiClient {
            createResponseWithTarget { _, _, actual ->
                assertEquals(target, actual)
                requests++
                flow {
                    emit(ResponsesStreamEvent.Error(ResponseError(message = "title failed")))
                    error("Title generation kept reading after a terminal error")
                }
            }
        }
        val generator = OpenAiSessionTitleGenerator(client) { SessionTitleTarget(target, selection) }
        assertIs<SessionTitleGenerationResult.Rejected>(generator.generateTitle("Title", model, ReasoningEffort.Low))
        assertIs<SessionTitleGenerationResult.Rejected>(
            generator.generateTitle("Title", OpenAiModelId("deepseek-v4-pro"), ReasoningEffort.High),
        )
        assertEquals(0, requests)
        assertEquals(
            SessionTitleGenerationResult.Rejected("title failed"),
            generator.generateTitle("Title", model, ReasoningEffort.High),
        )
        assertEquals(1, requests)
    }

    test("title requests explicitly encode medium and low effort") {
        for (effort in listOf(ReasoningEffort.Medium, ReasoningEffort.Low)) {
            lateinit var captured: ResponsesApiRequest
            val client = mockOpenAiClient {
                createResponse { request ->
                    captured = request
                    flowOf(ResponsesStreamEvent.Completed(Response(id = "title")))
                }
            }
            titleGenerator(client, OpenAiModelId("test"), effort).generateTitle("Title this.", OpenAiModelId("test"), effort)
            val encoded = io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
                .encodeToJsonElement(ResponsesApiRequest.serializer(), captured)
            assertEquals(
                JsonPrimitive(if (effort == ReasoningEffort.Medium) "medium" else "low"),
                encoded.jsonObject["reasoning"]!!.jsonObject["effort"],
            )
        }
    }

    test("projects the isolated title request and decodes structured output") {
        lateinit var captured: ResponsesApiRequest
        val client = mockOpenAiClient {
            createResponse { request ->
                captured = request
                flowOf(
                    ResponsesStreamEvent.OutputTextDelta(
                        itemId = "message_1",
                        outputIndex = 0,
                        contentIndex = 0,
                        delta = "unfinished draft",
                    ),
                    ResponsesStreamEvent.Completed(
                        Response(id = "response_1", outputText = "{\"title\":\"Add automatic session titles\"}"),
                    ),
                )
            }
        }

        val result = titleGenerator(client, OpenAiModelId("title-model"), ReasoningEffort.High).generateTitle(
            userText = "Please add automatic session titles.",
            model = OpenAiModelId("title-model"),
            reasoningEffort = ReasoningEffort.High,
        )

        assertEquals(
            SessionTitleGenerationResult.Generated("Add automatic session titles"),
            result,
        )
        val clientMetadata = assertNotNull(captured.clientMetadata)
        assertEquals("${clientMetadata.threadId}:0", clientMetadata.windowId)
        assertNotNull(clientMetadata.turnId)
        assertNotEquals(clientMetadata.threadId, clientMetadata.turnId)
        val metadata = OpenAiJsonCodec.decodeFromString(CodexResponsesMetadata.serializer(), clientMetadata.turnMetadata)
        assertEquals(CodexResponsesRequestKind.Turn, metadata.requestKind)
        assertEquals("thread_title", metadata.threadSource)
        assertNull(metadata.turnTrigger)
        assertEquals(clientMetadata.threadId, metadata.threadId)
        assertEquals(clientMetadata.turnId, metadata.turnId)
        assertEquals(clientMetadata.windowId, metadata.windowId)
        assertEquals(OpenAiModelId("title-model"), captured.model)
        assertEquals(false, captured.store)
        assertTrue(captured.tools.isEmpty())
        assertEquals(false, captured.parallelToolCalls)
        assertEquals(ReasoningEffort.High, captured.reasoning.effort)
        assertEquals(ServiceTier.Default, captured.serviceTier)
        assertFalse("service_tier" in io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
            .encodeToJsonElement(ResponsesApiRequest.serializer(), captured).jsonObject)
        val input = assertIs<ResponseItem.Message>(captured.input.single())
        assertEquals(MessageRole.User, input.role)
        assertEquals(
            "User prompt:\nPlease add automatic session titles.\n",
            assertIs<ContentItem.InputText>(input.content.single()).text,
        )
        val schema = captured.text.format?.schema ?: error("Missing title schema")
        assertEquals("object", schema.getValue("type").jsonPrimitive.content)
        assertEquals(false, schema.getValue("additionalProperties").jsonPrimitive.content.toBoolean())
        val titleSchema = schema.getValue("properties").jsonObject.getValue("title").jsonObject
        assertEquals("string", titleSchema.getValue("type").jsonPrimitive.content)
        assertFalse("minLength" in titleSchema)
        assertFalse("maxLength" in titleSchema)
        assertEquals("session_title", captured.text.format?.name)
        assertTrue(captured.instructions.contains("Write the title in the user's locale."))
        titleGenerator(client, OpenAiModelId("title-model"), ReasoningEffort.High).generateTitle(
            "Another title", OpenAiModelId("title-model"), ReasoningEffort.High,
        )
        assertNotEquals(clientMetadata.threadId, captured.clientMetadata?.threadId)
        assertNotEquals(clientMetadata.turnId, captured.clientMetadata?.turnId)
    }

    test("limits request input by Unicode scalar count") {
        lateinit var captured: ResponsesApiRequest
        val client = mockOpenAiClient {
            createResponse { request ->
                captured = request
                flowOf(
                    ResponsesStreamEvent.Completed(
                        Response(id = "response_1", outputText = "A sufficiently descriptive title"),
                    ),
                )
            }
        }
        val input = "😀".repeat(SessionTitleInputLimit + 1)

        titleGenerator(client, OpenAiModelId("title-model"), ReasoningEffort.Low).generateTitle(
            input,
            OpenAiModelId("title-model"),
            ReasoningEffort.Low,
        )

        val prompt = assertIs<ContentItem.InputText>(
            assertIs<ResponseItem.Message>(captured.input.single()).content.single(),
        ).text
        assertEquals("User prompt:\n" + "😀".repeat(SessionTitleInputLimit) + "\n", prompt)
    }

    test("accepts completed assistant output when no text deltas arrive") {
        val client = mockOpenAiClient {
            createResponse {
                flowOf(
                    ResponsesStreamEvent.OutputItemDone(
                        outputIndex = 0,
                        item = ResponseItem.Message(
                            role = MessageRole.Assistant,
                            content = listOf(ContentItem.OutputText("Title: Locate foo_bar creation?")),
                        ),
                    ),
                    ResponsesStreamEvent.Completed(Response(id = "response_1")),
                )
            }
        }

        assertEquals(
            SessionTitleGenerationResult.Generated("Locate foo_bar creation"),
            titleGenerator(client, OpenAiModelId("title-model"), ReasoningEffort.Low).generateTitle(
                "Where is foo_bar?",
                OpenAiModelId("title-model"),
                ReasoningEffort.Low,
            ),
        )
    }

    test("rejects a stream without a completed response") {
        val client = mockOpenAiClient {
            createResponse {
                flowOf(
                    ResponsesStreamEvent.OutputTextDelta(
                        itemId = "message_1",
                        outputIndex = 0,
                        contentIndex = 0,
                        delta = "A sufficiently descriptive title",
                    ),
                )
            }
        }

        assertIs<SessionTitleGenerationResult.Rejected>(
            titleGenerator(client, OpenAiModelId("title-model"), ReasoningEffort.Low).generateTitle(
                "Prompt",
                OpenAiModelId("title-model"),
                ReasoningEffort.Low,
            ),
        )
    }

    test("normalizes title prefix punctuation and length") {
        assertEquals("Investigate flaky test", sanitizeGeneratedSessionTitle("  \"Investigate flaky test.\"  "))
        assertEquals("Locate foo_bar creation", sanitizeGeneratedSessionTitle("TITLE  Locate foo_bar creation?"))
        assertEquals("Fix bug", sanitizeGeneratedSessionTitle("Fix bug"))
        assertEquals("Fix TypeScript", sanitizeGeneratedSessionTitle("Fix TypeScript\nschema"))
        assertEquals("排查线上400错误原因", sanitizeGeneratedSessionTitle("排查线上400错误原因"))
        assertEquals(null, sanitizeGeneratedSessionTitle("   "))
        assertEquals(null, sanitizeGeneratedSessionTitle("Title: \"...\""))
        assertEquals(
            "Refactor authentication middleware…",
            sanitizeGeneratedSessionTitle("Refactor authentication middleware configuration safely"),
        )
    }
}

private fun titleGenerator(client: OpenAiClient, model: OpenAiModelId, effort: ReasoningEffort.Known) =
    OpenAiSessionTitleGenerator(client) {
        SessionTitleTarget(ProviderTarget("https://example.invalid", "test"),
            AgentProviderSelection.Responses("test", model, effort))
    }
