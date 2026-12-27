package io.github.stream29.kodex.openai.client

import com.google.gson.stream.JsonReader
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiResponsesProtocol
import io.github.stream29.kodex.openai.client.contract.OpenAiModelCatalogFetchResult
import java.io.StringReader
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

val modelCatalogWireTest by testSuite {
    test("DeepSeek accepts only positive Long compaction hints without weakening other fields or replacing first rows") {
        fun decode(fields: String) = decodeModelCatalogSuccessBody(
            """{"data":[{"id":"a","context_window":1048576$fields},{"id":"a","auto_compact_token_limit":1}]}""",
            protocol = OpenAiResponsesProtocol.DeepSeekResponses,
        )
        val ignored = listOf(null, "null", "0", "-1", "\"700000\"", "1.0", "1e3", "9223372036854775808", "true", "{}", "[]")
        for (hint in ignored) {
            val result = decode(hint?.let { ",\"auto_compact_token_limit\":$it" }.orEmpty())
            val row = assertIs<OpenAiModelCatalogFetchResult.Success>(result).response.models.single()
            assertEquals(ModelInfo(OpenAiModelId("a"), "a", contextWindow = 1_048_576L), row, hint)
        }
        for (limit in listOf(1L, 700_000L, Long.MAX_VALUE)) {
            val result = decode(",\"auto_compact_token_limit\":$limit")
            val row = assertIs<OpenAiModelCatalogFetchResult.Success>(result).response.models.single()
            assertEquals(limit, row.autoCompactionTokenLimit)
        }
        for (bad in listOf("\"max_context_window\":null", "\"effort\":{\"supported_levels\":null}")) {
            assertEquals(OpenAiModelCatalogFetchResult.DecodeFailure, decode(",$bad"))
        }
    }

    test("reference windows prefer input only in the OpenAI partition") {
        val id = OpenAiModelId("a")
        val models = """{"models":{"a":{"limit":{"input":922000,"context":1050000}}}}"""
        val body = """{"openai":$models,"deepseek":$models,"google":$models}"""
        fun window(protocol: OpenAiResponsesProtocol?) = JsonReader(StringReader(body)).use {
            readModelsDev(it, protocol, setOf(id))[id]?.contextWindow
        }
        assertEquals(922_000L, window(OpenAiResponsesProtocol.CodexApi))
        assertEquals(922_000L, window(OpenAiResponsesProtocol.ChatGptOAuth))
        assertEquals(1_050_000L, window(OpenAiResponsesProtocol.DeepSeekResponses))
        assertEquals(1_050_000L, window(null))
    }

    test("decodeModelCatalogSuccessBody supports Codex models and OpenAI list data while rejecting invalid payloads") {
        val openAiList = """
            {
              "object": "list",
              "data": [
                {"id": "gpt-6.2-sol", "object": "model", "owned_by": "openai"},
                {"id": "gpt-6.2-sol", "object": "model"},
                {"id": "custom/relay-model", "object": "model"}
              ]
            }
        """.trimIndent()
        val parsed = assertIs<OpenAiModelCatalogFetchResult.Success>(decodeModelCatalogSuccessBody(openAiList))
        assertEquals(
            listOf(
                ModelInfo(slug = OpenAiModelId("gpt-6.2-sol"), displayName = "gpt-6.2-sol"),
                ModelInfo(slug = OpenAiModelId("custom/relay-model"), displayName = "custom/relay-model"),
            ),
            parsed.response.models,
        )

        val emptyOpenAiList = assertIs<OpenAiModelCatalogFetchResult.Success>(
            decodeModelCatalogSuccessBody("""{"object":"list","data":[]}"""),
        )
        assertTrue(emptyOpenAiList.response.models.isEmpty())

        for (bad in listOf(
            "",
            "{}",
            """{"data":null}""",
            """{"data":"not-an-array"}""",
            """{"models":null}""",
            """{"models":null,"data":[{"id":"gpt-6.2-sol"}]}""",
            """{"models":"not-an-array"}""",
            """{"data":[{"id":"gpt-6.2-sol"},{"id":"   "}]}""",
            """{"data":[{"id":" gpt-6.2-sol "}]}""",
            """{"data":[{"id":123}]}""",
            """{"data":[{"object":"model"}]}""",
            """{"data":["not-an-object"]}""",
            """{"data":[{"id":"gpt-6.2-sol"}],"has_more":true}""",
            """{"data":[{"id":"gpt-6.2-sol"}],"next_page_token":"tok"}""",
            """{"error":{"message":"boom"},"data":[{"id":"gpt-6.2-sol"}]}""",
            "[]",
            "<html>error</html>",
        )) {
            assertEquals(OpenAiModelCatalogFetchResult.DecodeFailure, decodeModelCatalogSuccessBody(bad), "Body: $bad")
        }
    }
}
