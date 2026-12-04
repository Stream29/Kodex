package io.github.stream29.kodex.app.settings.contract

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

val openAiLoginContractTest by testSuite {
    test("attempt state and effects require positive identities") {
        for (id in listOf(0L, -1L)) {
            assertFailsWith<IllegalArgumentException> { OpenAiLoginState.WaitingForAuthorization(id) }
            assertFailsWith<IllegalArgumentException> {
                OpenAiLoginState.WaitingForDeviceCode(id, "https://auth.openai.com/codex/device", "ABCD-1234")
            }
            assertFailsWith<IllegalArgumentException> { OpenAiLoginState.BrowserOpenFailed(id) }
            assertFailsWith<IllegalArgumentException> {
                OpenAiLoginEffect.OpenExternalUrl(id, "https://example.invalid")
            }
        }
    }

    test("failure messages, URLs, and device codes must not be blank and userCode is redacted") {
        for (blank in listOf("", " ", "\n")) {
            assertFailsWith<IllegalArgumentException> { OpenAiLoginState.Failed(blank) }
            assertFailsWith<IllegalArgumentException> { OpenAiLoginEffect.OpenExternalUrl(1L, blank) }
            assertFailsWith<IllegalArgumentException> {
                OpenAiLoginState.WaitingForDeviceCode(1L, blank, "ABCD-1234")
            }
            assertFailsWith<IllegalArgumentException> {
                OpenAiLoginState.WaitingForDeviceCode(1L, "https://auth.openai.com/codex/device", blank)
            }
        }
        val device = OpenAiLoginState.WaitingForDeviceCode(1L, "https://auth.openai.com/codex/device", "SECRET-CODE")
        assertFalse("SECRET-CODE" in device.toString())
    }
}
