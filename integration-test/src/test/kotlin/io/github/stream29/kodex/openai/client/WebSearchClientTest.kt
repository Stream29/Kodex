package io.github.stream29.kodex.openai.client

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite

import io.github.stream29.kodex.openai.SearchCommands
import io.github.stream29.kodex.openai.SearchQuery
import io.github.stream29.kodex.openai.SearchRequest
import io.ktor.client.call.NoTransformationFoundException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.random.Random
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

private fun testSearchSessionId(): String =
    "kodex-web-search-test-${Random.nextLong().toString().replace('-', '0')}"

val openAiClientWebSearchTest by testSuite {
    testFixture {
        OpenAiClient(
            config = OpenAiClientConfig(),
        )
    } closeWith { close() } asParameterForEach {
        test(
            "search calls real endpoint with codex auth",
            testConfig = TestConfig.testScope(isEnabled = true, timeout = 120.seconds),
        ) { client ->
            val result = try {
                withContext(Dispatchers.Default) {
                    client.search(
                        target = kodexTarget(),
                        request = SearchRequest(
                            id = testSearchSessionId(),
                            model = ResponsesTestModel,
                            commands = SearchCommands(searchQuery = listOf(SearchQuery("OpenAI Codex"))),
                        ),
                    )
                }
            } catch (error: NoTransformationFoundException) {
                fail("Web search did not return the expected JSON response.", error)
            }

            val output = result.successOrFail().output.trimStart()
            assertTrue(output.isNotBlank(), "Expected web search output.")
            assertTrue(
                !output.startsWith("<!doctype html", ignoreCase = true) &&
                    !output.startsWith("<html", ignoreCase = true),
                "Web search returned an HTML error page instead of search output.",
            )
        }
    }
}
