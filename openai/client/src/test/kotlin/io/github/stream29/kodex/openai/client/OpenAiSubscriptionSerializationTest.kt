package io.github.stream29.kodex.openai.client

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.openai.client.contract.encodeResponsesBody
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import kotlinx.schema.json.AdditionalPropertiesConstraint
import kotlinx.schema.json.ObjectPropertyDefinition
import kotlinx.schema.json.StringPropertyDefinition
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

private val json = OpenAiJsonCodec

private fun encodeTool(tool: ToolSpec): JsonElement =
    json.parseToJsonElement(json.encodeToString<ToolSpec>(tool))

val openAiSubscriptionSerializationTest by testSuite {
    test("HTTP, WebSocket and routing headers project the same requested tier") {
        for ((tier, wire, hint) in listOf(
            Triple(null, null, null),
            Triple(ServiceTier.Fast, "priority", null),
            Triple(ServiceTier.Flex, "flex", null),
            Triple(ServiceTier.Ultrafast, "ultrafast", "model=test-model;tier=ultrafast"),
        )) {
            val request = projectResponsesApiRequest(OpenAiModelId("test-model"), emptyList(), serviceTier = tier)
            val http = request.encodeResponsesBody(OpenAiResponsesProtocol.ChatGptOAuth).decodeToString()
            for (body in listOf(http, encodeResponsesWsRequestText(request))) {
                val fields = json.parseToJsonElement(body).jsonObject
                assertEquals(wire?.let { JsonPrimitive(it) }, fields["service_tier"])
            }
            val headers = buildMap<String, String> {
                applyCodexResponsesHeaders(request) { name, value -> put(name, value) }
            }
            assertEquals(hint, headers["x-codex-routing-hint"])
        }
    }

    test("ResponsesApiRequest encodes explicit wire names, forces stream=true, and omits default optional controls") {
        val minimal = ResponsesApiRequest(
            model = OpenAiModelId("test-model"),
            input = listOf(ResponseItem.Message(role = MessageRole.User, content = listOf(ContentItem.InputText("hello")))),
        )
        val minObj = json.parseToJsonElement(json.encodeToString(minimal)).jsonObject
        assertEquals(JsonPrimitive(true), minObj["stream"])
        assertEquals(JsonPrimitive("medium"), minObj["reasoning"]!!.jsonObject["effort"])
        assertFalse("instructions" in minObj || "service_tier" in minObj || "text" in minObj || "client_metadata" in minObj)
        val item = minObj["input"]!!.jsonArray.single().jsonObject
        assertEquals(JsonPrimitive("message"), item["type"])
        assertEquals(JsonPrimitive("user"), item["role"])
        assertEquals(JsonPrimitive("input_text"), item["content"]!!.jsonArray.single().jsonObject["type"])

        val full = minimal.copy(
            previousResponseId = "resp_1",
            toolChoice = ToolChoice.Required,
            parallelToolCalls = true,
            serviceTier = ServiceTier.Flex,
            promptCacheKey = "cache-key",
            clientMetadata = CodexResponsesClientMetadata("inst", "sess", "thread", "turn", "win", """{"request_kind":"turn"}"""),
        )
        val fullObj = json.parseToJsonElement(json.encodeToString(full)).jsonObject
        val meta = fullObj["client_metadata"]!!.jsonObject
        assertEquals(JsonPrimitive("resp_1"), fullObj["previous_response_id"])
        assertEquals(JsonPrimitive("required"), fullObj["tool_choice"])
        assertEquals(JsonPrimitive(true), fullObj["parallel_tool_calls"])
        assertEquals(JsonPrimitive("flex"), fullObj["service_tier"])
        assertEquals(JsonPrimitive("cache-key"), fullObj["prompt_cache_key"])
        assertEquals(JsonPrimitive("inst"), meta["x-codex-installation-id"])
        assertEquals(JsonPrimitive("sess"), meta["session_id"])
        assertEquals(JsonPrimitive("thread"), meta["thread_id"])
        assertEquals(JsonPrimitive("turn"), meta["turn_id"])
        assertEquals(JsonPrimitive("win"), meta["x-codex-window-id"])
        assertEquals(JsonPrimitive("""{"request_kind":"turn"}"""), meta["x-codex-turn-metadata"])
    }

    test("function call output and MCP tool call output wire shapes and payload conversions round trip") {
        val textOut = ResponseItem.FunctionCallOutput(callId = "call_1", output = FunctionCallOutputPayload.fromText("ok"))
        val textEncoded = json.encodeToString<ResponseItem>(textOut)
        assertEquals(JsonPrimitive("ok"), json.parseToJsonElement(textEncoded).jsonObject["output"])
        assertEquals("ok", ((json.decodeFromString<ResponseItem>(textEncoded) as ResponseItem.FunctionCallOutput).output.body as FunctionCallOutputBody.Text).text)

        val itemsOut = ResponseItem.FunctionCallOutput(callId = "call_1", output = FunctionCallOutputPayload(FunctionCallOutputBody.ContentItems(listOf(FunctionCallOutputContentItem.InputText("note")))))
        val itemsEncoded = json.encodeToString<ResponseItem>(itemsOut)
        assertEquals(JsonArray(listOf(json.parseToJsonElement("""{"type":"input_text","text":"note"}"""))), json.parseToJsonElement(itemsEncoded).jsonObject["output"])
        assertEquals("note", (((json.decodeFromString<ResponseItem>(itemsEncoded) as ResponseItem.FunctionCallOutput).output.body as FunctionCallOutputBody.ContentItems).items.single() as FunctionCallOutputContentItem.InputText).text)

        val mcpOut = ResponseItem.McpToolCallOutput(
            callId = "call_1",
            output = CallToolResult(
                content = listOf(json.parseToJsonElement("""{"type":"text","text":"ok"}""")),
                structuredContent = json.parseToJsonElement("""{"answer":1}"""),
                isError = false,
                meta = json.parseToJsonElement("""{"trace":"t"}"""),
            ),
        )
        val mcpObj = json.parseToJsonElement(json.encodeToString<ResponseItem>(mcpOut)).jsonObject
        assertEquals(JsonPrimitive("mcp_tool_call_output"), mcpObj["type"])
        assertEquals(json.parseToJsonElement("""{"trace":"t"}"""), mcpObj["output"]!!.jsonObject["_meta"])
        val reqMcp = json.parseToJsonElement(json.encodeToString(ResponsesApiRequest(OpenAiModelId("m"), listOf(mcpOut)))).jsonObject["input"]!!.jsonArray.single().jsonObject
        assertEquals(JsonPrimitive("mcp_tool_call_output"), reqMcp["type"])

        val imageConverted = CallToolResult(
            content = listOf(
                json.parseToJsonElement("""{"type":"text","text":"caption"}"""),
                json.parseToJsonElement("""{"type":"image","data":"BASE64","mimeType":"image/png","_meta":{"codex/imageDetail":"original"}}"""),
            ),
            isError = true,
        ).toFunctionCallOutputPayload(json)
        assertEquals(false, imageConverted.success)
        val body = imageConverted.body as FunctionCallOutputBody.ContentItems
        assertEquals("caption", (body.items[0] as FunctionCallOutputContentItem.InputText).text)
        val image = body.items[1] as FunctionCallOutputContentItem.InputImage
        assertEquals("data:image/png;base64,BASE64", image.imageUrl)
        assertEquals(ImageDetail.Original, image.detail)

        val textConverted = CallToolResult(listOf(json.parseToJsonElement("""{"type":"text","text":"ok"}"""))).toFunctionCallOutputPayload(json)
        assertEquals(
            json.parseToJsonElement("""[{"type":"text","text":"ok"}]"""),
            json.parseToJsonElement((textConverted.body as FunctionCallOutputBody.Text).text),
        )
        assertEquals(true, textConverted.success)
    }

    test("ResponsesStreamEvent tagged variants, partial payloads, and unknown fallback decode accurately") {
        assertEquals("hi", (json.decodeFromString<ResponsesStreamEvent>("""{"type":"response.output_text.delta","item_id":"m","output_index":0,"content_index":0,"delta":"hi"}""") as ResponsesStreamEvent.OutputTextDelta).delta)
        assertEquals("hi", (json.decodeFromString<ResponsesStreamEvent>("""{"type":"response.output_text.done","item_id":"m","output_index":0,"content_index":0,"text":"hi"}""") as ResponsesStreamEvent.OutputTextDone).text)
        assertEquals("hi", ((json.decodeFromString<ResponsesStreamEvent>("""{"type":"response.content_part.added","item_id":"m","output_index":0,"content_index":0,"part":{"type":"output_text","text":"hi"}}""") as ResponsesStreamEvent.ContentPartAdded).part as ContentItem.OutputText).text)
        assertEquals("ws_1", (json.decodeFromString<ResponsesStreamEvent>("""{"type":"response.web_search_call.in_progress","item_id":"ws_1","output_index":0}""") as ResponsesStreamEvent.WebSearchCallInProgress).itemId)
        assertEquals("ws_1", (json.decodeFromString<ResponsesStreamEvent>("""{"type":"response.web_search_call.searching","item_id":"ws_1","output_index":0}""") as ResponsesStreamEvent.WebSearchCallSearching).itemId)
        assertEquals("ws_1", (json.decodeFromString<ResponsesStreamEvent>("""{"type":"response.web_search_call.completed","item_id":"ws_1","output_index":0}""") as ResponsesStreamEvent.WebSearchCallCompleted).itemId)
        val other = json.decodeFromString<ResponsesStreamEvent>("""{"type":"response.future_event","value":1}""") as ResponsesStreamEvent.Other
        assertEquals(JsonPrimitive(1), other.payload.jsonObject["value"])

        val completed = (json.decodeFromString<ResponsesStreamEvent>("""{"type":"response.completed","response":{"id":"resp_1","end_turn":true,"usage":{"input_tokens":1,"output_tokens":2,"total_tokens":3}}}""") as ResponsesStreamEvent.Completed).response
        assertEquals("resp_1", completed.id)
        assertEquals(true, completed.endTurn)
        assertEquals(TokenUsage(1, 2, 3), completed.usage)

        val meta = json.decodeFromString<ResponsesStreamEvent>("""{"type":"response.metadata"}""") as ResponsesStreamEvent.Metadata
        assertNull(meta.responseId); assertNull(meta.headers); assertNull(meta.metadata)
        val delta = json.decodeFromString<ResponsesStreamEvent>("""{"type":"response.custom_tool_call_input.delta","call_id":"call_1","delta":"abc"}""") as ResponsesStreamEvent.ToolCallInputDelta
        assertNull(delta.itemId); assertEquals("call_1", delta.callId); assertEquals("abc", delta.delta)
        val failedErr = (json.decodeFromString<ResponsesStreamEvent>("""{"type":"response.failed","response":{"error":{"code":"invalid_prompt"}}}""") as ResponsesStreamEvent.Failed).response.error!!
        assertEquals("invalid_prompt", failedErr.code); assertNull(failedErr.message); assertNull(failedErr.type)
    }

    test("ResponseItem variants, strict shell/search actions, and unknown fallbacks decode accurately") {
        assertEquals("enc", (json.decodeFromString<ResponseItem>("""{"type":"compaction_summary","encrypted_content":"enc"}""") as ResponseItem.CompactionSummary).encryptedContent)
        assertEquals("hello", ((json.decodeFromString<ResponseItem>("""{"type":"agent_message","author":"a","recipient":"u","content":[{"type":"input_text","text":"hello"}]}""") as ResponseItem.AgentMessage).content.single() as AgentMessageInputContent.InputText).text)

        val reasoning = json.decodeFromString<ResponseItem>("""{"type":"reasoning","summary":[],"content":[{"type":"text","text":"plain"},{"type":"reasoning_text","text":"hidden"}],"encrypted_content":null}""") as ResponseItem.Reasoning
        assertNull(reasoning.id)
        assertEquals("plain", (reasoning.content!![0] as ReasoningItemContent.Text).text)
        assertEquals("hidden", (reasoning.content!![1] as ReasoningItemContent.ReasoningText).text)
        assertNull(json.parseToJsonElement(json.encodeToString<ResponseItem>(ResponseItem.Reasoning(summary = emptyList()))).jsonObject["id"])

        val shell = json.decodeFromString<ResponseItem>("""{"type":"local_shell_call","call_id":"c1","status":"completed","action":{"type":"exec","command":["bash","-lc","pwd"],"timeout_ms":1000,"working_directory":"/tmp","env":{"A":"B"},"user":"stream"}}""") as ResponseItem.LocalShellCall
        assertEquals(LocalShellStatus.Completed, shell.status)
        assertEquals(LocalShellAction.Exec(listOf("bash", "-lc", "pwd"), 1000, "/tmp", mapOf("A" to "B"), "stream"), shell.action)

        assertEquals("weather", ((json.decodeFromString<ResponseItem>("""{"type":"web_search_call","status":"completed","action":{"type":"search","query":"weather","queries":["a","b"]}}""") as ResponseItem.WebSearchCall).action as WebSearchAction.Search).query)
        assertEquals("https://example.com", ((json.decodeFromString<ResponseItem>("""{"type":"web_search_call","status":"completed","action":{"type":"open_page","url":"https://example.com"}}""") as ResponseItem.WebSearchCall).action as WebSearchAction.OpenPage).url)
        assertEquals("needle", ((json.decodeFromString<ResponseItem>("""{"type":"web_search_call","status":"completed","action":{"type":"find_in_page","url":"https://example.com","pattern":"needle"}}""") as ResponseItem.WebSearchCall).action as WebSearchAction.FindInPage).pattern)
        assertEquals(WebSearchAction.Other, (json.decodeFromString<ResponseItem>("""{"type":"web_search_call","status":"completed","action":{"type":"future_action"}}""") as ResponseItem.WebSearchCall).action)
        assertEquals(ResponseItem.Other, json.decodeFromString<ResponseItem>("""{"type":"future_item","value":1}"""))
    }

    test("ToolSpec and ClientToolSearchOutput wire shapes round trip cleanly") {
        val fnTool = ResponsesApiTool("demo", "A demo tool", parameters = ObjectPropertyDefinition(properties = mapOf("foo" to StringPropertyDefinition())))
        assertEquals(
            json.parseToJsonElement("""{"type":"function","name":"demo","description":"A demo tool","strict":false,"parameters":{"type":"object","properties":{"foo":{"type":"string"}}}}"""),
            encodeTool(fnTool),
        )
        val nsTool = ResponsesApiNamespace("mcp__demo__", "Demo tools", listOf(fnTool))
        assertEquals(JsonPrimitive("namespace"), encodeTool(nsTool).jsonObject["type"])
        val customTool = FreeformTool("apply_patch", "Apply a patch", FreeformToolFormat("grammar", "lark", "start: /.+/"))
        assertEquals(
            json.parseToJsonElement("""{"type":"custom","name":"apply_patch","description":"Apply a patch","format":{"type":"grammar","syntax":"lark","definition":"start: /.+/"}}"""),
            encodeTool(customTool),
        )

        val loadableFn = ResponsesApiTool(
            "lookup_order", "Look up an order", strict = false, deferLoading = true,
            parameters = ObjectPropertyDefinition(properties = mapOf("order_id" to StringPropertyDefinition()), required = listOf("order_id"), additionalProperties = AdditionalPropertiesConstraint.deny()),
        )
        val loadableNs = ResponsesApiNamespace(
            "mcp__calendar", "Calendar tools",
            listOf(ResponsesApiTool("create_event", "Create events", strict = false, deferLoading = true, parameters = ObjectPropertyDefinition(properties = mapOf("title" to StringPropertyDefinition()), required = listOf("title"), additionalProperties = AdditionalPropertiesConstraint.deny()))),
        )
        val searchOutput = ResponseItem.ClientToolSearchOutput(callId = "call_1", status = "completed", tools = listOf(loadableFn, loadableNs))
        val wire = json.encodeToString<ResponseItem>(searchOutput)
        val wireObj = json.parseToJsonElement(wire).jsonObject
        assertEquals(JsonPrimitive("tool_search_output"), wireObj["type"])
        assertEquals(JsonPrimitive("client"), wireObj["execution"])
        assertEquals(searchOutput, json.decodeFromString<ResponseItem>(wire))
    }
}
