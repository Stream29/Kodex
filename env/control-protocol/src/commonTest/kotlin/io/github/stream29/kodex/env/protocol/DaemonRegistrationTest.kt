package io.github.stream29.kodex.env.protocol

import kotlin.test.Test
import kotlin.test.assertEquals

class DaemonRegistrationTest {
    @Test
    fun commandUsesThePublicBackendBaseAndNoCredentials() {
        assertEquals(
            "kodex daemon register --backend-url \"https://kodex.example:8443/control\" --env-id my-workstation",
            daemonRegistrationCommand("https://kodex.example:8443/control/"),
        )
        val generic = daemonRegistrationCommand(null)
        assertEquals(generic, daemonRegistrationCommand("https://user:password@kodex.example"))
        assertEquals(generic, daemonRegistrationCommand("https://kodex.example/control?token=password"))
    }

    @Test
    fun localHttpDevelopmentCommandIncludesTheExplicitOptIn() {
        assertEquals(
            "kodex daemon register --backend-url \"http://127.0.0.1:8080\" --env-id my-workstation --allow-insecure-local",
            daemonRegistrationCommand("http://127.0.0.1:8080"),
        )
        assertEquals(daemonRegistrationCommand(null), daemonRegistrationCommand("http://kodex.example"))
    }
}
