package io.github.stream29.kodex.openai.client

import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiResponsesProtocol
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.client.contract.OpenAiModelCatalogFetchResult
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import java.io.IOException
import java.io.StringReader
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun reference(document: String, vararg slugs: String) = JsonReader(StringReader(document)).use { json ->
    json.strictness = Strictness.STRICT
    readModelsDev(json, slugs.mapTo(linkedSetOf()) { OpenAiModelId(it) }).mapKeys { it.key.value }
}

private fun catalog(openai: String, deepseek: String = "", google: String = "", others: String = "") =
    """{"openai":{"models":{$openai}},"deepseek":{"models":{$deepseek}},"google":{"models":{$google}}$others}"""

private fun reasoning(fields: String) = """{"capabilities":{"reasoning":{$fields}}}"""

private fun CatalogBody.readPage(bytes: Int) {
    val data = Buffer().writeUtf8("{}")
    val spaces = ByteArray(8192) { 32 }
    while (data.size < bytes) data.write(spaces, 0, minOf(spaces.size, bytes - data.size.toInt()))
    Response.Builder()
        .request(Request.Builder().url("https://example.invalid/").build())
        .protocol(Protocol.HTTP_1_1)
        .code(200)
        .message("OK")
        .body(data.asResponseBody(contentLength = -1L))
        .build().use { response ->
            reader(response).use { json ->
                json.beginObject()
                json.endObject()
                assertEquals(JsonToken.END_DOCUMENT, json.peek())
            }
        }
}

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

    test("reference windows prefer input over context by exact model name") {
        val withInput = """{"models":{"a":{"limit":{"input":922000,"context":1050000}}}}"""
        val contextOnly = """{"models":{"a":{"limit":{"context":1050000}}}}"""
        fun window(models: String) =
            reference("""{"openai":$models,"deepseek":$models,"google":$models}""", "a")["a"]?.contextWindow
        assertEquals(922_000L, window(withInput))
        assertEquals(1_050_000L, window(contextOnly))
    }

    test("only model-level v2 effort contributes, preserving raw strings and first occurrences") {
        val row = """
            {
              "api":{"capabilities":{"reasoning":{"supported":true,"effort":["low"]}}},
              "reasoning_options":[{"type":"effort","values":["medium"]}],
              "capabilities":{"reasoning":{
                "effort":["high","new","high"," new ","new"],"default":null,"supported":true
              }}
            }
        """
        val levels = assertNotNull(reference(catalog(""""a":$row"""), "a")["a"]).supportedReasoningLevels
        assertEquals(listOf("high", "new", " new "), levels.map { it.wireName })
        assertEquals(ReasoningEffort.High, levels.first())
        assertIs<ReasoningEffort.Custom>(levels[1])
    }

    test("absent effort does not vote against another vendor but an explicit empty set does") {
        val peer = """"a":${reasoning(""""supported":true,"effort":["high"]""")}"""
        for (row in listOf(
            "{}", """{"capabilities":{}}""", reasoning(""""supported":false"""),
            reasoning(""""supported":true"""), reasoning(""""budget":{},"toggle":null,"supported":true"""),
        )) {
            val hit = assertNotNull(reference(catalog(""""a":$row""", peer), "a")["a"])
            assertEquals(listOf("high"), hit.supportedReasoningLevels.map { it.wireName })
            assertFalse(hit.effortBlocked)
        }
        val empty = reasoning(""""supported":true,"effort":[]""")
        val conflict = assertNotNull(reference(catalog(""""a":$empty""", peer), "a")["a"])
        assertTrue(conflict.supportedReasoningLevels.isEmpty())
        assertFalse(conflict.effortBlocked)
    }

    test("equal raw effort sets use the least contributing vendor; aliases conflict before filtering") {
        fun vendor(levels: String, alias: String) = """
            "same":{"capabilities":{"reasoning":{"supported":true,"effort":$levels}}},
            "alias":{"limit":{"input":81,"output":7},"capabilities":{"reasoning":{"supported":true,"effort":["$alias"]}}}
        """
        val rows = reference(
            catalog(
                vendor("""["low","medium","high"]""", "ultra"),
                vendor("""["medium","high","low"]""", "max"),
                vendor("""["high","low","medium"]""", "ultra"),
            ),
            "same", "alias",
        )
        val same = assertNotNull(rows["same"])
        assertEquals(listOf("medium", "high", "low"), same.supportedReasoningLevels.map { it.wireName })
        val alias = assertNotNull(rows["alias"])
        assertTrue(alias.supportedReasoningLevels.isEmpty())
        assertEquals(81L, alias.contextWindow)
        assertEquals(7L, alias.maxOutputTokens)
    }

    test("invalid rows consume their values and leave the next exact slug readable") {
        val invalid = mutableListOf(
            """{"capabilities":null}""", """{"capabilities":{"reasoning":[]}}""",
            """{"capabilities":{},"capabilities":{}}""",
            """{"capabilities":{"reasoning":{"supported":true},"reasoning":{"supported":false}}}""",
            reasoning(""), reasoning(""""effort":["high"]"""), reasoning(""""supported":"true""""),
            reasoning(""""supported":null"""), reasoning(""""supported":true,"supported":true"""),
            reasoning(""""supported":false,"effort":[]"""), reasoning(""""effort":[],"supported":false"""),
            reasoning(""""supported":false,"effort":["high"]"""),
            reasoning(""""supported":true,"effort":null"""), reasoning(""""supported":true,"effort":{}"""),
            reasoning(""""supported":true,"effort":[],"effort":[]"""),
            reasoning(""""supported":true,"effort":[" "]"""), reasoning(""""effort":[{},1,"ok"],"supported":true"""),
            """{"limit":{"context":2,"context":2}}""", """{"limit":{"input":1,"context":92233720368547759}}""",
            """{"limit":{"input":92233720368547759}}""",
        )
        for (bad in listOf("0", "-1", "null", "\"1\"", "1.2", "1e3", "9223372036854775808")) {
            invalid += """{"limit":{"input":$bad}}"""
            invalid += """{"limit":{"input":2,"context":$bad}}"""
            invalid += """{"limit":{"output":$bad}}"""
        }
        for (row in invalid) {
            val rows = reference(catalog(""""bad":$row,"next":{"limit":{"output":9}}"""), "bad", "next")
            assertTrue(rows.containsKey("bad"), row)
            assertNull(rows["bad"], row)
            assertEquals(9L, rows["next"]?.maxOutputTokens, row)
        }
    }

    test("official hits never fall back and malformed fallback vendors affect only fallback names") {
        val official = """"v/a":{"id":"a"},"bad":null,"dup":{},"dup":{},"ok":{"limit":{"output":7}}"""
        val other = ""","other":{"models":{"v/a":{"limit":{"input":1}},"bad":{},"ok":null,"x":{"limit":{"output":2}}}}"""
        val rows = reference(catalog(official, others = other), "v/a", "a", "V/a", "bad", "dup", "ok", "x")
        assertTrue(rows.containsKey("v/a"))
        val empty = assertNotNull(rows["v/a"])
        assertNull(empty.contextWindow)
        assertNull(empty.maxOutputTokens)
        assertTrue(empty.supportedReasoningLevels.isEmpty())
        assertFalse(rows.containsKey("a"))
        assertFalse(rows.containsKey("V/a"))
        for (name in listOf("bad", "dup")) {
            assertTrue(rows.containsKey(name))
            assertNull(rows[name])
        }
        assertEquals(7L, rows["ok"]?.maxOutputTokens)
        assertEquals(2L, rows["x"]?.maxOutputTokens)
        for (broken in listOf(""","broken":{}""", ""","other":{"models":{}}""")) {
            val partial = reference(catalog(official, others = other + broken), "ok", "x")
            assertEquals(7L, partial["ok"]?.maxOutputTokens)
            assertTrue(partial.containsKey("x"))
            assertNull(partial["x"])
        }
    }

    test("official partitions and end of document are mandatory") {
        assertFailsWith<IllegalStateException> { reference("""{"openai":{"models":{}},"google":{"models":{}}}""", "a") }
        assertFailsWith<IllegalStateException> { reference(catalog("", others = ""","google":{"models":{}}"""), "a") }
        assertFailsWith<IOException> { reference(catalog("") + " {}", "a") }
    }

    test("unknown-length decoded bytes fit exactly at the reference and cumulative Google limits") {
        val mib = 1024 * 1024
        CatalogBody(EmptyCoroutineContext, ModelsDevMaxBytes).readPage(24 * mib)
        assertFailsWith<IOException> { CatalogBody(EmptyCoroutineContext, ModelsDevMaxBytes).readPage(24 * mib + 1) }
        fun twoPages(extra: Int) {
            val body = CatalogBody(EmptyCoroutineContext)
            body.readPage(8 * mib)
            body.readPage(8 * mib + extra)
        }
        twoPages(0)
        assertFailsWith<IOException> { twoPages(1) }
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
