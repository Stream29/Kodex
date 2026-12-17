package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.OsPlatform
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.io.files.Path

class ClientAgentConfigAndCliTest {
    @Test
    fun malformedAuthYamlRetainsTheFieldWithoutEchoingTokens() {
        val auth = Path("auth.yml")
        val secret = "existing-private-fixture-token"
        val malformed = """
            backend_url: https://example.test
            client_token: $secret
            daemon:
              token: existing-daemon-token
              environment_id: runner
              display_name: Runner
              reconnect_delay_millis: not-an-integer
        """.trimIndent()
        val readFailure = assertFailsWith<IllegalArgumentException> { ClientAgentConfigStore.decodeAuth(malformed, auth) }
        val mergeFailure = assertFailsWith<IllegalArgumentException> {
            ClientAgentConfigStore.mergeClientAuth(malformed, "https://example.test", "new-client-token", auth)
        }
        for (failure in listOf(readFailure, mergeFailure)) {
            val diagnostic = failure.stackTraceToString()
            assertTrue(auth.toString() in diagnostic, diagnostic)
            assertTrue("reconnect_delay_millis" in diagnostic, diagnostic)
            assertTrue("line " in diagnostic, diagnostic)
            assertFalse(secret in diagnostic)
            assertFalse("existing-daemon-token" in diagnostic)
        }
    }

    @Test
    fun authYamlPreservesDaemonOnlyForTheSameEndpoint() {
        val legacyYaml = """
            backend_url: https://kodex.example.com/api
            client_token: legacy-client-token
            daemon:
              token: legacy-daemon-token
              environment_id: env-legacy-01
              display_name: Legacy Node
              hostname: legacy.local
              os_platform: Linux
              allow_insecure_loopback: false
              reconnect_delay_millis: 2500
              max_frame_bytes: 8388608
              max_concurrent_calls: 16
        """.trimIndent()
        val snapshot = ClientAgentConfigStore.decodeAuth(legacyYaml)
        assertEquals("https://kodex.example.com/api", snapshot.backendUrl)
        assertEquals("legacy-client-token", snapshot.clientToken)
        val daemon = snapshot.daemon ?: error("Expected daemon section")
        assertEquals("legacy-daemon-token", daemon.token)
        assertEquals(EnvironmentId("env-legacy-01"), daemon.environmentId)
        assertEquals("Legacy Node", daemon.displayName)
        assertEquals("legacy.local", daemon.hostname)
        assertEquals(OsPlatform.Linux, daemon.osPlatform)
        assertEquals(2_500L, daemon.reconnectDelayMillis)

        val rewritten = ClientAgentConfigStore.mergeClientAuth(legacyYaml, "https://kodex.example.com/api", "legacy-client-token")
        assertFalse("max_frame_bytes" in rewritten, rewritten)
        assertFalse("max_concurrent_calls" in rewritten, rewritten)
        assertEquals(daemon, ClientAgentConfigStore.decodeAuth(rewritten).daemon)
        assertFalse(daemon.token in daemon.toString())
        assertFalse("legacy-client-token" in snapshot.toString())

        val mergedSame = ClientAgentConfigStore.mergeClientAuth(
            existingYaml = rewritten,
            backendUrl = "HTTPS://KODEX.EXAMPLE.COM:443/api/",
            clientToken = "updated-client-token",
        )
        val snapshot2 = ClientAgentConfigStore.decodeAuth(mergedSame)
        assertEquals("updated-client-token", snapshot2.clientToken)
        assertEquals(daemon.environmentId, snapshot2.daemon?.environmentId)

        val cleared = ClientAgentConfigStore.clearClientAuth(mergedSame)!!
        val snapshot4 = ClientAgentConfigStore.decodeAuth(cleared)
        assertEquals(null, snapshot4.clientToken)
        assertEquals(daemon.displayName, snapshot4.daemon?.displayName)

        val mergedOther = ClientAgentConfigStore.mergeClientAuth(
            existingYaml = cleared,
            backendUrl = "https://other.example.com",
            clientToken = "other-client-tok",
        )
        val snapshot5 = ClientAgentConfigStore.decodeAuth(mergedOther)
        assertEquals("other-client-tok", snapshot5.clientToken)
        assertEquals(null, snapshot5.daemon)
        assertEquals(null, ClientAgentConfigStore.clearClientAuth(mergedOther))
    }

    @Test
    fun webSocketUrlEnforcesTransportSecurityRules() {
        assertEquals(
            "wss://kodex.example.com/agent/v1/connect",
            clientAgentWebSocketUrl("https://kodex.example.com"),
        )
        assertEquals(
            "wss://kodex.example.com/subpath/agent/v1/connect",
            clientAgentWebSocketUrl("https://kodex.example.com/subpath/"),
        )
        assertEquals(
            "wss://kodex.example.com/agent/v1/connect",
            clientAgentWebSocketUrl("wss://kodex.example.com/agent/v1/connect"),
        )
        assertEquals(
            "ws://127.0.0.1:8080/agent/v1/connect",
            clientAgentWebSocketUrl("http://127.0.0.1:8080", allowInsecureLoopback = true),
        )

        // Rejects insecure remote URLs even with allowInsecureLoopback = true.
        assertFailsWith<IllegalArgumentException> {
            clientAgentWebSocketUrl("http://kodex.example.com", allowInsecureLoopback = true)
        }
        // Rejects insecure loopback without opt-in flag.
        assertFailsWith<IllegalArgumentException> {
            clientAgentWebSocketUrl("http://127.0.0.1:8080", allowInsecureLoopback = false)
        }
        // Rejects token in query string.
        assertFailsWith<IllegalArgumentException> {
            clientAgentWebSocketUrl("https://kodex.example.com?token=leaked")
        }
    }

    @Test
    fun shellEnvironmentInjectsBackendUrlFallbackAndExecutableDirOnPath() {
        val enriched = buildClientAgentShellEnvironment(
            frameInjectedEnv = mapOf(
                "KODEX_BACKEND_URL" to "https://0.0.0.0:8443",
                "KODEX_BACKEND_TOKEN" to "short-lived-cli-token",
                "KODEX_AGENT_ID" to "7",
                "KODEX_INVOCATION_ID" to "inv-123",
            ),
            backendUrl = "https://192.168.10.20:8443",
            osPlatform = OsPlatform.Macos,
            executableDir = "/Users/stream/kodex-bin",
            hostPath = "/usr/local/bin:/usr/bin:/bin",
        )
        assertEquals("https://192.168.10.20:8443", enriched["KODEX_BACKEND_URL"])
        assertEquals("/Users/stream/kodex-bin:/usr/local/bin:/usr/bin:/bin", enriched["PATH"])
        assertEquals("inv-123", enriched["KODEX_INVOCATION_ID"])
    }

    @Test
    fun resolveKodexCliDirectoryPrefersLauncherParentOverCoreCacheDir() {
        assertEquals(
            "/Users/stream/.local/bin",
            resolveKodexCliDirectory(
                launcherBin = "/Users/stream/.local/bin/kodex",
                fallbackExecutableDir = "/Users/stream/.kodex/cache/bin/5b56df1f",
            ),
        )
        assertEquals(
            "/Users/stream/.kodex/cache/bin/5b56df1f",
            resolveKodexCliDirectory(
                launcherBin = null,
                fallbackExecutableDir = "/Users/stream/.kodex/cache/bin/5b56df1f",
            ),
        )
        assertEquals(
            "/Users/stream/.kodex/cache/bin/5b56df1f",
            resolveKodexCliDirectory(
                launcherBin = "kodex",
                fallbackExecutableDir = "/Users/stream/.kodex/cache/bin/5b56df1f",
            ),
        )
        assertEquals(
            "/",
            resolveKodexCliDirectory(
                launcherBin = "/kodex",
                fallbackExecutableDir = "/Users/stream/.kodex/cache/bin/5b56df1f",
            ),
        )
        assertEquals(
            "C:\\Users\\stream\\AppData\\Local\\kodex\\bin",
            resolveKodexCliDirectory(
                launcherBin = "C:\\Users\\stream\\AppData\\Local\\kodex\\bin\\kodex.exe",
                fallbackExecutableDir = "C:\\Users\\stream\\.kodex\\cache\\bin\\5b56df1f",
            ),
        )
        assertEquals(
            "C:\\",
            resolveKodexCliDirectory(
                launcherBin = "C:\\kodex.exe",
                fallbackExecutableDir = null,
            ),
        )
    }
}
