package io.github.stream29.kodex.env.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DaemonRegistrationTest {
    @Test
    fun commandUsesThePublicBackendBaseAndNoCredentials() {
        val base = "https://kodex.example:8443/control"
        assertTrue(base in daemonRegistrationCommand("$base/"))
        val generic = daemonRegistrationCommand(null)
        assertFalse(base in generic)
        assertFalse("password" in generic)
        assertEquals(generic, daemonRegistrationCommand("https://user:password@kodex.example"))
        assertEquals(generic, daemonRegistrationCommand("https://kodex.example/control?token=password"))
    }

    @Test
    fun commandDoesNotImplyConsentToPlainHttp() {
        assertEquals(daemonRegistrationCommand(null), daemonRegistrationCommand("http://127.0.0.1:8080"))
        assertEquals(daemonRegistrationCommand(null), daemonRegistrationCommand("http://kodex.example"))
    }
}
