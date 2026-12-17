package io.github.stream29.kodex.clientagent

import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class DaemonControlFrameTest {
    @Test
    fun malformedControlFrameReportsTypeAndFieldWithoutCommandCredentials() {
        val secret = "private-fixture-password"
        val failure = assertFailsWith<IllegalStateException> {
            decodeDaemonControlFrame(
                """{"frame_type":"mcp_stdio_config_sync","generation":1,"servers":{"test":{"command":"PASSWORD=$secret tool"}}}""",
            )
        }
        val diagnostic = failure.stackTraceToString()
        assertTrue("mcp_stdio_config_sync" in diagnostic, diagnostic)
        assertTrue("revision" in diagnostic, diagnostic)
        assertNotNull(failure.cause)
        assertFalse(secret in diagnostic)
    }
}
