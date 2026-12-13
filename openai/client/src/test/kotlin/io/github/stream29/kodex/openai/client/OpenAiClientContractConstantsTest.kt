package io.github.stream29.kodex.openai.client

import de.infix.testBalloon.framework.core.testSuite
import io.ktor.http.HttpHeaders
import kotlin.test.assertEquals

private const val CompatibleApiClientVersion: String = KodexCompatibleApiClientVersion

val openAiClientContractConstantsTest by testSuite {
    test("API compatibility version remains a compile-time constant") {
        assertEquals(KodexCompatibleApiClientVersion, CompatibleApiClientVersion)
        assertEquals(CompatibleApiClientVersion, OpenAiClientConfig().clientVersion)
    }

    test("OpenAI header wire names match protocol values") {
        assertEquals("originator", HttpHeaders.CodexOriginator)
        assertEquals("ChatGPT-Account-ID", HttpHeaders.ChatGptAccountId)
        assertEquals("version", HttpHeaders.OpenAiSearchVersion)
    }
}
