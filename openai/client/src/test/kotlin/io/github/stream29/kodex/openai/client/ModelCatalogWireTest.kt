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
                {"id": "   ", "object": "model"},
                {"id": 123},
                {"object": "model"},
                "not-an-object",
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
            """{"models":"not-an-array"}""",
            "[]",
            "<html>error</html>",
        )) {
            assertEquals(OpenAiModelCatalogFetchResult.DecodeFailure, decodeModelCatalogSuccessBody(bad), "Body: $bad")
        }
    }
}
