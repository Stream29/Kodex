package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.BackendInstanceId
import io.github.stream29.kodex.env.protocol.EnvironmentCapabilities
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineFileSystem
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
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
            val original = ClientAgentConfig(
                backendUrl = "https://kodex.example.com/api",
                token = secretToken,
                environmentId = EnvironmentId("env-macbook-pro"),
                displayName = "MacBook Pro Work",
                expectedBackendInstanceId = BackendInstanceId("backend-prod-01"),
                hostname = "mbp-work.local",
                osPlatform = OsPlatform.Macos,
                capabilities = EnvironmentCapabilities(
                    maxFrameBytes = 8 * 1024 * 1024,
                    maxConcurrentCalls = 16,
                ),
                allowInsecureLoopback = false,
                reconnectDelayMillis = 2_500L,
                agentConfigFile = configFile,
            )

            // Verify token never appears in toString().
            val rendered = original.toString()
            assertFalse(secretToken in rendered, "ClientAgentConfig.toString() leaked token!")
            assertTrue("token=<redacted>" in rendered)

            ClientAgentConfigStore.save(configFile, original)
            val loaded = ClientAgentConfigStore.load(configFile)
            assertEquals(original, loaded)
        } finally {
            deleteRecursively(tempDir)
        }
    }

    @Test
    fun legacyDaemonYamlCapabilitiesPreCheckFailsClosedOnRestrictedSubsetAndIgnoresLocalMcp(): Unit = runBlocking {
        val tempDir = createTempTestDirectory("kodex-legacy-yaml")
        try {
            // 1. Full remaining standard surface (including retired LocalMcp) + legacy local_mcp_servers -> allowed
            val fullLegacyPath = Path(tempDir, "full-legacy.yml")
            SystemCoroutineFileSystem.writeString(
                fullLegacyPath,
                """
                backend_url: https://kodex.example.com
                token: tok-legacy-full
                environment_id: env-legacy-1
                display_name: Legacy Full
                max_frame_bytes: 4194304
                max_concurrent_calls: 12
                capabilities:
                  - Shell
                  - Filesystem
                  - Directory
                  - ContextDiscovery
                  - LocalMcp
                  - Hooks
                local_mcp_servers:
                  idea:
                    type: stdio
                    command: /bin/echo
                """.trimIndent(),
            )
            val loadedFull = ClientAgentConfigStore.load(fullLegacyPath)
            assertEquals(4_194_304, loadedFull.capabilities.maxFrameBytes)
            assertEquals(12, loadedFull.capabilities.maxConcurrentCalls)

            // 2. Restricted non-empty subset -> MUST fail closed
            val restrictedPath = Path(tempDir, "restricted.yml")
            SystemCoroutineFileSystem.writeString(
                restrictedPath,
                """
                backend_url: https://kodex.example.com
                token: tok-legacy-restricted
                environment_id: env-legacy-2
                display_name: Legacy Restricted
                capabilities:
                  - Shell
                  - Directory
                """.trimIndent(),
            )
            val restrictedError = assertFailsWith<IllegalArgumentException> {
                ClientAgentConfigStore.load(restrictedPath)
            }
            assertTrue("capabilities" in restrictedError.message.orEmpty())

            // 3. Empty capabilities list -> MUST fail closed
            val emptyCapsPath = Path(tempDir, "empty-caps.yml")
            SystemCoroutineFileSystem.writeString(
                emptyCapsPath,
                """
                backend_url: https://kodex.example.com
                token: tok-legacy-empty
                environment_id: env-legacy-3
                display_name: Legacy Empty
                capabilities: []
                """.trimIndent(),
            )
            assertFailsWith<IllegalArgumentException> {
                ClientAgentConfigStore.load(emptyCapsPath)
            }
        } finally {
            deleteRecursively(tempDir)
        }
    }

    @Test
    fun sameTargetReRegisterMergesTuningOptionsWhileDifferentTargetResets() = runBlocking {
        val tempDir = createTempTestDirectory("kodex-reregister")
        val configFile = Path(tempDir, "daemon.yml")
        try {
            // Seed existing config with custom tuning options.
            ClientAgentConfigStore.save(
                configFile,
                ClientAgentConfig(
                    backendUrl = "https://backend.example.com",
                    token = "old-token",
                    environmentId = EnvironmentId("env-merge-01"),
                    displayName = "Old Name",
                    expectedBackendInstanceId = BackendInstanceId("backend-old"),
                    hostname = "custom-host.local",
                    capabilities = EnvironmentCapabilities(
                        maxFrameBytes = 4 * 1024 * 1024,
                        maxConcurrentCalls = 8,
                    ),
                    reconnectDelayMillis = 3_500L,
                    agentConfigFile = configFile,
                ),
            )

            // Same normalized endpoint + same environmentId -> preserves custom tuning options!
            val mergeExit = executeClientAgentRegister(
                options = ClientAgentDaemonOptions(
                    backendUrl = "https://backend.example.com/agent/v1/connect",
                    token = "rotated-token",
                    envId = "env-merge-01",
                    displayName = "Updated Name",
                    configPath = configFile.toString(),
                ),
                output = { _, _ -> },
                env = { null },
            )
            assertEquals(0, mergeExit)
            val merged = ClientAgentConfigStore.load(configFile)
            assertEquals("rotated-token", merged.token)
            assertEquals("Updated Name", merged.displayName)
            assertEquals(3_500L, merged.reconnectDelayMillis)
            assertEquals(4 * 1024 * 1024, merged.capabilities.maxFrameBytes)
            assertEquals(8, merged.capabilities.maxConcurrentCalls)
            assertEquals("custom-host.local", merged.hostname)

            // Different environmentId -> resets tuning options to defaults!
            val diffExit = executeClientAgentRegister(
                options = ClientAgentDaemonOptions(
                    backendUrl = "https://backend.example.com",
                    token = "new-env-token",
                    envId = "env-other-02",
                    displayName = "Other Node",
                    configPath = configFile.toString(),
                ),
                output = { _, _ -> },
                env = { null },
            )
            assertEquals(0, diffExit)
            val replaced = ClientAgentConfigStore.load(configFile)
            assertEquals(EnvironmentId("env-other-02"), replaced.environmentId)
            assertEquals(1_000L, replaced.reconnectDelayMillis)
            assertEquals(defaultClientAgentCapabilities(), replaced.capabilities)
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
        val tempDir = createTempTestDirectory("kodex-daemon-cli")
        val configFile = Path(tempDir, "daemon.yml")
        val envOverrideFile = Path(tempDir, "env-daemon.yml")
        try {
            assertEquals(".kodex/daemon.yml", DefaultClientAgentConfigRelativePath)
            assertEquals(
                envOverrideFile,
                defaultClientAgentConfigFile(env = mapOf(KodexDaemonConfigEnvironmentVariable to envOverrideFile.toString())::get),
            )

            val messages = mutableListOf<Pair<String, Boolean>>()
            val secretToken = "cli-register-secret-token"
            val exitCode = executeClientAgentRegister(
                options = ClientAgentDaemonOptions(
                    backendUrl = "https://backend.example.com",
                    token = secretToken,
                    envId = "env-cli-01",
                    displayName = "CLI Registered Node",
                    expectedBackendInstanceId = "backend-01",
                    configPath = configFile.toString(),
                ),
                output = { msg, err -> messages += msg to err },
                env = { null },
            )
            assertEquals(0, exitCode)
            assertTrue(messages.none { (msg, _) -> secretToken in msg }, "CLI output leaked token!")
            assertTrue(messages.any { (msg, err) -> !err && "env-cli-01" in msg })
            assertTrue(
                SystemCoroutineFileSystem.list(tempDir).none { it.name.endsWith(".tmp") },
                "Atomic save left temporary file behind",
            )

            val loaded = ClientAgentConfigStore.load(configFile)
            assertEquals("https://backend.example.com", loaded.backendUrl)
            assertEquals(secretToken, loaded.token)
            assertEquals(EnvironmentId("env-cli-01"), loaded.environmentId)
            assertEquals("CLI Registered Node", loaded.displayName)
            assertEquals(BackendInstanceId("backend-01"), loaded.expectedBackendInstanceId)
            assertEquals(configFile, loaded.agentConfigFile)

            // Verify KODEX_DAEMON_CONFIG env var override when --config is omitted.
            val envExitCode = executeClientAgentRegister(
                options = ClientAgentDaemonOptions(
                    backendUrl = "https://backend.example.com",
                    token = secretToken,
                    envId = "env-from-daemon-env",
                    displayName = "Env Override Node",
                ),
                output = { msg, _ -> assertFalse(secretToken in msg) },
                env = mapOf(KodexDaemonConfigEnvironmentVariable to envOverrideFile.toString())::get,
            )
            assertEquals(0, envExitCode)
            val envLoaded = ClientAgentConfigStore.load(envOverrideFile)
            assertEquals(EnvironmentId("env-from-daemon-env"), envLoaded.environmentId)

            // Verify atomic write cleans up temp file and preserves existing daemon.yml on move failure.
            val failingFs = object : CoroutineFileSystem by SystemCoroutineFileSystem {
                override suspend fun atomicMove(source: Path, destination: Path) {
                    throw IllegalStateException("Simulated atomicMove failure")
                }
            }
            assertFailsWith<IllegalStateException> {
                ClientAgentConfigStore.saveToFileSystem(
                    configFile,
                    loaded.copy(displayName = "Should Not Persist"),
                    failingFs,
                )
            }
            assertTrue(SystemCoroutineFileSystem.list(tempDir).none { it.name.endsWith(".tmp") })
            assertEquals("CLI Registered Node", ClientAgentConfigStore.load(configFile).displayName)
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
