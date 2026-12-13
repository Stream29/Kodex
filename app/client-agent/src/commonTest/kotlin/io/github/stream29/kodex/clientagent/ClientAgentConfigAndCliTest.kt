package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.BackendInstanceId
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
    fun malformedAuthConfigIsNotOverwrittenOrEchoed(): Unit = runBlocking {
        val directory = createTempTestDirectory("malformed-auth")
        val auth = Path(directory, "auth.yml")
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
        try {
            SystemCoroutineFileSystem.writeString(auth, malformed)
            val config = ClientAgentConfig("https://example.test", "new-daemon-token", EnvironmentId("runner"), "Runner")
            val readFailure = assertFailsWith<IllegalArgumentException> { ClientAgentConfigStore.loadAuth(auth) }
            val saveFailure = assertFailsWith<IllegalArgumentException> { ClientAgentConfigStore.save(auth, config) }
            val mergeFailure = assertFailsWith<IllegalArgumentException> {
                ClientAgentConfigStore.mergeClientAuth(malformed, config.backendUrl, "new-client-token", auth)
            }
            for (failure in listOf(readFailure, saveFailure, mergeFailure)) {
                val diagnostic = failure.stackTraceToString()
                assertTrue(auth.toString() in diagnostic, diagnostic)
                assertTrue("reconnect_delay_millis" in diagnostic, diagnostic)
                assertTrue("line " in diagnostic, diagnostic)
                assertFalse(secret in diagnostic)
                assertFalse("existing-daemon-token" in diagnostic)
            }
            assertEquals(malformed, SystemCoroutineFileSystem.readString(auth))
        } finally {
            deleteRecursively(directory)
        }
    }

    @Test
    fun legacyAuthYmlWithRemovedCapacityKeysLoadsLosslesslyAndOmitsThemOnSave(): Unit = runBlocking {
        val tempDir = createTempTestDirectory("kodex-legacy-auth")
        val authFile = Path(tempDir, "auth.yml")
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
        try {
            SystemCoroutineFileSystem.writeString(authFile, legacyYaml)
            val snapshot = ClientAgentConfigStore.loadAuth(authFile)
            assertEquals("https://kodex.example.com/api", snapshot?.backendUrl)
            assertEquals("legacy-client-token", snapshot?.clientToken)
            val daemon = snapshot?.daemon ?: error("Expected daemon section")
            assertEquals("legacy-daemon-token", daemon.token)
            assertEquals(EnvironmentId("env-legacy-01"), daemon.environmentId)
            assertEquals("Legacy Node", daemon.displayName)
            assertEquals("legacy.local", daemon.hostname)
            assertEquals(OsPlatform.Linux, daemon.osPlatform)
            assertEquals(2_500L, daemon.reconnectDelayMillis)

            ClientAgentConfigStore.save(authFile, daemon)
            val rewritten = SystemCoroutineFileSystem.readString(authFile)
            assertFalse("max_frame_bytes" in rewritten, rewritten)
            assertFalse("max_concurrent_calls" in rewritten, rewritten)
            assertEquals(daemon, ClientAgentConfigStore.load(authFile))
        } finally {
            deleteRecursively(tempDir)
        }
    }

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
                allowInsecureLoopback = false,
                reconnectDelayMillis = 2_500L,
                agentConfigFile = configFile,
            )

            // Verify token never appears in toString().
            val rendered = original.toString()
            assertFalse(secretToken in rendered, "ClientAgentConfig.toString() leaked token!")
            assertTrue("token=<redacted>" in rendered)

            ClientAgentConfigStore.save(configFile, original)
            val rawYaml = SystemCoroutineFileSystem.readString(configFile)
            assertFalse("max_frame_bytes" in rawYaml, rawYaml)
            assertFalse("max_concurrent_calls" in rawYaml, rawYaml)
            val loaded = ClientAgentConfigStore.load(configFile)
            assertEquals(original, loaded)
        } finally {
            deleteRecursively(tempDir)
        }
    }

    @Test
    fun unifiedAuthYmlMergesClientAndDaemonSectionsAndPreservesMatchingEndpoints(): Unit = runBlocking {
        val tempDir = createTempTestDirectory("kodex-unified-auth")
        try {
            val authPath = Path(tempDir, "auth.yml")
            val daemonCfg = ClientAgentConfig(
                backendUrl = "https://kodex.example.com/sub",
                token = "daemon-secret-tok",
                environmentId = EnvironmentId("env-unified-1"),
                displayName = "Unified Host",
                agentConfigFile = authPath,
            )

            // 1. Enrolled save writes both client_token and daemon atomically.
            ClientAgentConfigStore.saveEnrolled(authPath, daemonCfg, "client-1to1-tok")
            val snapshot1 = ClientAgentConfigStore.loadAuth(authPath)
            assertEquals("https://kodex.example.com/sub", snapshot1?.backendUrl)
            assertEquals("client-1to1-tok", snapshot1?.clientToken)
            assertEquals(daemonCfg, snapshot1?.daemon)
            assertFalse("client-1to1-tok" in snapshot1.toString())

            // 2. Client login on the same normalized endpoint updates client_token and keeps daemon untouched.
            val mergedSame = ClientAgentConfigStore.mergeClientAuth(
                existingYaml = SystemCoroutineFileSystem.readString(authPath),
                backendUrl = "HTTPS://KODEX.EXAMPLE.COM:443/sub/",
                clientToken = "updated-client-tok",
                sourcePath = authPath,
            )
            SystemCoroutineFileSystem.writeString(authPath, mergedSame)
            val snapshot2 = ClientAgentConfigStore.loadAuth(authPath)
            assertEquals("updated-client-tok", snapshot2?.clientToken)
            assertEquals(daemonCfg.environmentId, snapshot2?.daemon?.environmentId)

            // 3. Re-saving daemon preserves matching client_token.
            ClientAgentConfigStore.save(authPath, daemonCfg.copy(displayName = "Renamed Unified"))
            val snapshot3 = ClientAgentConfigStore.loadAuth(authPath)
            assertEquals("updated-client-tok", snapshot3?.clientToken)
            assertEquals("Renamed Unified", snapshot3?.daemon?.displayName)

            // 4. Clearing client_token keeps daemon intact; switching backend drops mismatched daemon.
            val cleared = ClientAgentConfigStore.clearClientAuth(
                SystemCoroutineFileSystem.readString(authPath),
                authPath,
            )
            val snapshot4 = ClientAgentConfigStore.decodeAuth(cleared!!, authPath)
            assertEquals(null, snapshot4.clientToken)
            assertEquals("Renamed Unified", snapshot4.daemon?.displayName)

            val mergedOther = ClientAgentConfigStore.mergeClientAuth(
                existingYaml = cleared,
                backendUrl = "https://other.example.com",
                clientToken = "other-client-tok",
                sourcePath = authPath,
            )
            val snapshot5 = ClientAgentConfigStore.decodeAuth(mergedOther, authPath)
            assertEquals("other-client-tok", snapshot5.clientToken)
            assertEquals(null, snapshot5.daemon)
            assertEquals(null, ClientAgentConfigStore.clearClientAuth(mergedOther, authPath))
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
        val configFile = Path(tempDir, "auth.yml")
        val envOverrideFile = Path(tempDir, "env-auth.yml")
        try {
            assertEquals(".kodex/auth.yml", DefaultKodexAuthRelativePath)
            assertEquals(
                envOverrideFile,
                defaultKodexAuthFile(env = mapOf(KodexAuthConfigEnvironmentVariable to envOverrideFile.toString())::get),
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

            // Verify KODEX_AUTH_CONFIG env var override when --config is omitted.
            val envExitCode = executeClientAgentRegister(
                options = ClientAgentDaemonOptions(
                    backendUrl = "https://backend.example.com",
                    token = secretToken,
                    envId = "env-from-auth-env",
                    displayName = "Env Override Node",
                ),
                output = { msg, _ -> assertFalse(secretToken in msg) },
                env = mapOf(KodexAuthConfigEnvironmentVariable to envOverrideFile.toString())::get,
            )
            assertEquals(0, envExitCode)
            val envLoaded = ClientAgentConfigStore.load(envOverrideFile)
            assertEquals(EnvironmentId("env-from-auth-env"), envLoaded.environmentId)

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
