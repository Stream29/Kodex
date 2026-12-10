package io.github.stream29.kodex.openai.codexclistorage

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.openai.client.readTestCodexAuth
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

val codexCliAuthIntegrationTest by testSuite {
    test("reads codex auth") {
        val auth = readTestCodexAuth()
            ?: error("Expected Codex CLI auth.")

        val tokens = assertNotNull(auth.tokens, "Expected Codex CLI auth tokens.")
        assertTrue(tokens.accessToken.isNotBlank(), "Expected Codex CLI access token.")
        assertNotNull(tokens.accountId, "Expected Codex CLI ChatGPT account id.")
    }
}
