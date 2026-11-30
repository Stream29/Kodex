package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.BackendInstanceId
import io.github.stream29.kodex.env.protocol.EnvironmentCapabilities
import io.github.stream29.kodex.env.protocol.EnvironmentCapability
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.mcp.contract.McpSecret
import io.github.stream29.kodex.mcp.contract.McpServerConfiguration
import kotlinx.coroutines.runBlocking
import kotlinx.io.files.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ClientAgentConfigAndCliTest {

    @Test
    fun configYamlRoundTripPreservesFieldsAndRedactsSecretsInToString() = runBlocking {
        val tempDir = createTempTestDirectory("kodex-agent-config")
        val configFile = Path(tempDir, "nested/agent.yml")
        try {
            val secretToken = "super-secret-agent-bearer-token"
            val mcpSecret = "super-secret-mcp-env-value"
            val original = ClientAgentConfig(
                backendUrl = "https://kodex.example.com/api",
                token = secretToken,
                environmentId = EnvironmentId("env-macbook-pro"),
                displayName = "MacBook Pro Work",
                expectedBackendInstanceId = BackendInstanceId("backend-prod-01"),
                hostname = "mbp-work.local",
                osPlatform = OsPlatform.Macos,
                capabilities = EnvironmentCapabilities(
                    capabilities = setOf(
                        EnvironmentCapability.Shell,
                        EnvironmentCapability.Filesystem,
                        EnvironmentCapability.LocalMcp,
                    ),
                    maxFrameBytes = 8 * 1024 * 1024,
                    maxConcurrentCalls = 16,
                ),
                allowInsecureLoopback = false,
                reconnectDelayMillis = 2_500L,
                localMcpServers = mapOf(
                    "idea" to McpServerConfiguration.Stdio(
                        command = "/usr/local/bin/idea-mcp",
                        args = listOf("--stdio"),
                        environment = mapOf("API_KEY" to McpSecret(mcpSecret)),
                        workingDirectory = Path("/workspace"),
                        enabled = true,
                    ),
                ),
                agentConfigFile = configFile,
            )

            // Verify token and MCP secret never appear in toString().
            val rendered = original.toString()
            assertFalse(secretToken in rendered, "ClientAgentConfig.toString() leaked token!")
            assertFalse(mcpSecret in rendered, "ClientAgentConfig.toString() leaked MCP secret!")
            assertTrue("token=<redacted>" in rendered)

            ClientAgentConfigStore.save(configFile, original)
            val loaded = ClientAgentConfigStore.load(configFile)
            assertEquals(original, loaded)
        } finally {
            deleteRecursively(tempDir)
        }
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
    fun cliRegisterCommandSavesConfigWithoutLeakingToken() = runBlocking {
        val tempDir = createTempTestDirectory("kodex-agent-cli")
        val configFile = Path(tempDir, "agent.yml")
        try {
            val messages = mutableListOf<Pair<String, Boolean>>()
            val secretToken = "cli-register-secret-token"
            val exitCode = runClientAgentCli(
                args = listOf(
                    "register",
                    "--backend-url", "https://backend.example.com",
                    "--token", secretToken,
                    "--env-id", "env-cli-01",
                    "--name", "CLI Registered Node",
                    "--backend-id", "backend-01",
                    "--config", configFile.toString(),
                ),
                output = { msg, err -> messages += msg to err },
            )
            assertEquals(0, exitCode)
            assertTrue(messages.none { (msg, _) -> secretToken in msg }, "CLI output leaked token!")
            assertTrue(messages.any { (msg, err) -> !err && "env-cli-01" in msg })

            val loaded = ClientAgentConfigStore.load(configFile)
            assertEquals("https://backend.example.com", loaded.backendUrl)
            assertEquals(secretToken, loaded.token)
            assertEquals(EnvironmentId("env-cli-01"), loaded.environmentId)
            assertEquals("CLI Registered Node", loaded.displayName)
            assertEquals(BackendInstanceId("backend-01"), loaded.expectedBackendInstanceId)
            assertEquals(configFile, loaded.agentConfigFile)
        } finally {
            deleteRecursively(tempDir)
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
}
