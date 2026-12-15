package io.github.stream29.kodex.tool.webrun

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite

import io.github.stream29.kodex.openai.FindOperation
import io.github.stream29.kodex.openai.OpenAiResult
import io.github.stream29.kodex.openai.OpenOperation
import io.github.stream29.kodex.openai.SearchCommands
import io.github.stream29.kodex.openai.SearchQuery
import io.github.stream29.kodex.openai.client.OpenAiClient
import io.github.stream29.kodex.openai.client.ResponsesTestModel
import io.github.stream29.kodex.openai.client.kodexAuthStore
import io.github.stream29.kodex.rpc.server.WebRunToolClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.random.Random
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

private const val OpenAiCodexPage: String = "https://openai.com/index/introducing-codex/"

private fun testSessionId(): String =
    "kodex-web-run-test-${Random.nextLong().toString().replace('-', '0')}"

private fun OpenAiClient.webRunClient(): WebRunToolClient =
    WebRunToolClient(
        client = this,
        sessionId = testSessionId(),
        modelProvider = { ResponsesTestModel },
    )

private suspend fun WebRunToolClient.runOutputOrFail(commands: SearchCommands): String {
    val response = withContext(Dispatchers.Default) { run(commands) }
    return when (response) {
        is OpenAiResult.Success -> response.value.output
        is OpenAiResult.Failure -> fail(
            "OpenAI web search failed: ${response.error.messageText ?: response.error}",
        )
    }
}

private fun String.firstPageReference(): String =
    Regex("""turn\d+(?:view|fetch)\d+""").find(this)?.value
        ?: fail("Expected a page reference in web.run output: ${take(500)}")

val webRunToolClientTest by testSuite {
    testFixture { OpenAiClient(authStore = kodexAuthStore()) } closeWith { close() } asParameterForEach {
        test(
            "run calls the real web search endpoint",
            testConfig = TestConfig.testScope(isEnabled = true, timeout = 120.seconds),
        ) { client ->
            val output = client.webRunClient().runOutputOrFail(
                SearchCommands(
                    searchQuery = listOf(
                        SearchQuery(
                            q = "OpenAI Codex official documentation",
                            domains = listOf("openai.com"),
                        ),
                    ),
                ),
            )

            assertTrue(
                Regex("""turn\d+search\d+""").containsMatchIn(output),
                "Expected a search reference in web.run output: ${output.take(500)}",
            )
        }

        test(
            "run opens a real page and finds text by page reference",
            testConfig = TestConfig.testScope(isEnabled = true, timeout = 120.seconds),
        ) { client ->
            val toolClient = client.webRunClient()
            val openedPage = toolClient.runOutputOrFail(
                SearchCommands(open = listOf(OpenOperation(OpenAiCodexPage))),
            )
            val pageReference = openedPage.firstPageReference()

            val foundText = toolClient.runOutputOrFail(
                SearchCommands(
                    find = listOf(
                        FindOperation(
                            refId = pageReference,
                            pattern = "How Codex works",
                        ),
                    ),
                ),
            )

            assertTrue("How Codex works" in foundText, "Expected the requested text in find output.")
        }
    }
}
