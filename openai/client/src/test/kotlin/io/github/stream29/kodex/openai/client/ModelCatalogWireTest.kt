package io.github.stream29.kodex.openai.client

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.client.contract.OpenAiModelCatalogFetchResult
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

val modelCatalogWireTest by testSuite {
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
