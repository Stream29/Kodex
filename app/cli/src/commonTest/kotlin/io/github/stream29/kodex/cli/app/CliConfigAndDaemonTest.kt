package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.faketest.withFakeBackendServices
import io.github.stream29.kodex.cli.rpc.RpcServices
import io.github.stream29.kodex.clientagent.ClientAgentConfigStore
import io.github.stream29.kodex.clientagent.KodexAuthConfigEnvironmentVariable
import io.github.stream29.kodex.env.protocol.BackendInstanceId
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.mcp.contract.McpAuthenticationState
import io.github.stream29.kodex.mcp.contract.McpCatalogTool
import io.github.stream29.kodex.mcp.contract.McpClientState
import io.github.stream29.kodex.mcp.contract.McpManagedServerState
import io.github.stream29.kodex.mcp.contract.McpTransportKind
import io.github.stream29.kodex.openai.CallToolResult
import io.github.stream29.kodex.rpc.client.RestoringRpcClient
import io.github.stream29.kodex.rpc.contract.AgentRuntimeRpc
import io.github.stream29.kodex.rpc.contract.GlobalRpc
import io.github.stream29.kodex.rpc.inmemory.withInMemoryRpc
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineFileSystem
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import kotlinx.io.files.Path
import kotlinx.io.files.SystemTemporaryDirectory
import kotlinx.rpc.registerService
import kotlinx.schema.json.ObjectPropertyDefinition
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.random.Random
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

val cliConfigAndDaemonTest by testSuite(compartment = { TestCompartment.RealTime }) {
    suspend fun deleteTree(path: Path) {
        val fs = SystemCoroutineFileSystem
        val meta = fs.metadataOrNull(path) ?: return
        if (meta.isDirectory) fs.list(path).forEach { deleteTree(it) }
        fs.delete(path, mustExist = false)
    }

    test("kodex config login, status, and logout manage auth.yml atomically without leaking tokens or querying MCP") {
        val sandbox = Path(SystemTemporaryDirectory, "kodex-cli-config-${Random.nextLong().toULong()}")
        val fakeHome = Path(sandbox, "home-kodex")
        val defaultAuthYml = Path(fakeHome, "auth.yml")
        val customAuthYml = Path(sandbox, "custom/auth.yml")
        val fs = SystemCoroutineFileSystem
        val secretToken = "super-secret-frontend-bearer-token"
        val envSecretToken = "super-secret-env-bearer-token"

        try {
            suspend fun runConfig(
                args: List<String>,
                envMap: Map<String, String> = emptyMap(),
                verify: suspend (String, String) -> Unit = { _, _ -> },
            ): String {
                val stdout = mutableListOf<String>()
                val exit = dispatchCli(
                    arguments = args,
                    output = { msg, _ -> fail("Unexpected parser output: $msg") },
                    withMcpDomains = { _, _ -> fail("kodex config must NEVER enter withMcpDomains: $args") },
                ) { leaf ->
                    executeCliConfigCommand(
                        command = assertIs<ConfigLeafCommand>(leaf),
                        env = envMap::get,
                        defaultHome = { fakeHome },
                        fileSystem = fs,
                        verifyConnection = verify,
                        writeStdout = stdout::add,
                    )
                }
                assertEquals(0, exit)
                val single = stdout.single()
                assertFalse(secretToken in single, "Config command leaked secret token: $single")
                assertFalse(envSecretToken in single, "Config command leaked env token: $single")
                return single
            }

            // 1. Initial status before any login or env vars -> source="none", configured=false, backend_url=null.
            val initialRaw = runConfig(listOf("config", "status"))
            val initialObj = Json.parseToJsonElement(initialRaw).jsonObject
            assertEquals(JsonNull, initialObj["backend_url"])
            val initialStatus = CliToolJson.decodeFromString(CliConfigStatusOutput.serializer(), initialRaw)
            assertFalse(initialStatus.configured)
            assertNull(initialStatus.backendUrl)
            assertEquals("none", initialStatus.source)
            assertEquals(defaultAuthYml.toString(), initialStatus.configPath)
            assertFalse(initialStatus.filePresent)

            // 2. Failed verification aborts BEFORE writing auth.yml.
            assertFailsWith<IllegalStateException> {
                runConfig(
                    listOf(
                        "config",
                        "login",
                        "--backend-url",
                        "https://kodex.example.com:8443/",
                        "--token",
                        secretToken,
                    ),
                    verify = { _, _ -> throw IllegalStateException("Cloud backend rejected authentication (HTTP 401).") },
                )
            }
            assertFalse(fs.exists(defaultAuthYml))

            // 3. Verified login calls getAuthentication() against real RPC service, normalizes URL, and saves auth.yml.
            val backendRoot = Path(sandbox, "fake-backend")
            fs.createDirectories(backendRoot)
            var verifiedCalls = 0
            withFakeBackendServices(home = backendRoot) { backend ->
                withInMemoryRpc(backend::register) { raw ->
                    val loginJson = runConfig(
                        listOf(
                            "config",
                            "login",
                            "--backend-url",
                            "https://kodex.example.com:8443/sub/",
                            "--token",
                            secretToken,
                        ),
                        verify = { url, tok ->
                            assertEquals("https://kodex.example.com:8443/sub", url)
                            assertEquals(secretToken, tok)
                            RpcServices(RestoringRpcClient(raw)).asFrontendBusiness().global.getAuthentication()
                            verifiedCalls++
                        },
                    )
                    val loginReceipt = CliToolJson.decodeFromString(CliConfigLoginOutput.serializer(), loginJson)
                    assertEquals("logged_in", loginReceipt.status)
                    assertEquals("https://kodex.example.com:8443/sub", loginReceipt.backendUrl)
                    assertEquals(defaultAuthYml.toString(), loginReceipt.configPath)
                    assertTrue(loginReceipt.verified)
                }
            }
            assertEquals(1, verifiedCalls)
            assertTrue(fs.exists(defaultAuthYml))
            assertTrue(fs.list(fakeHome).none { it.name.endsWith(".tmp") })

            // 4. Status with saved client.yml -> source="file", configured=true.
            val fileStatus = CliToolJson.decodeFromString(
                CliConfigStatusOutput.serializer(),
                runConfig(listOf("config", "status")),
            )
            assertTrue(fileStatus.configured)
            assertEquals("https://kodex.example.com:8443/sub", fileStatus.backendUrl)
            assertEquals("file", fileStatus.source)
            assertTrue(fileStatus.filePresent)

            // 5. Status with KODEX_BACKEND_URL in env + token from client.yml -> source="mixed".
            val mixedUrlStatus = CliToolJson.decodeFromString(
                CliConfigStatusOutput.serializer(),
                runConfig(
                    listOf("config", "status"),
                    envMap = mapOf(KodexBackendUrlEnvironmentVariable to "https://override.example.com/"),
                ),
            )
            assertTrue(mixedUrlStatus.configured)
            assertEquals("https://override.example.com", mixedUrlStatus.backendUrl)
            assertEquals("mixed", mixedUrlStatus.source)
            assertTrue(mixedUrlStatus.filePresent)

            // 6. Status with KODEX_BACKEND_TOKEN in env + URL from client.yml -> source="mixed".
            val mixedTokenStatus = CliToolJson.decodeFromString(
                CliConfigStatusOutput.serializer(),
                runConfig(
                    listOf("config", "status"),
                    envMap = mapOf(KodexBackendTokenEnvironmentVariable to envSecretToken),
                ),
            )
            assertTrue(mixedTokenStatus.configured)
            assertEquals("https://kodex.example.com:8443/sub", mixedTokenStatus.backendUrl)
            assertEquals("mixed", mixedTokenStatus.source)
            assertTrue(mixedTokenStatus.filePresent)

            // 7. Status with both env vars set -> source="env" while file_present remains true.
            val fullEnvStatus = CliToolJson.decodeFromString(
                CliConfigStatusOutput.serializer(),
                runConfig(
                    listOf("config", "status"),
                    envMap = mapOf(
                        KodexBackendUrlEnvironmentVariable to "https://env-only.example.com",
                        KodexBackendTokenEnvironmentVariable to envSecretToken,
                    ),
                ),
            )
            assertTrue(fullEnvStatus.configured)
            assertEquals("https://env-only.example.com", fullEnvStatus.backendUrl)
            assertEquals("env", fullEnvStatus.source)
            assertTrue(fullEnvStatus.filePresent)

            // 8. --no-verify skips RPC check and respects --config override over KODEX_AUTH_CONFIG.
            val noVerifyJson = runConfig(
                listOf(
                    "config",
                    "login",
                    "--backend-url",
                    "http://127.0.0.1:8080/",
                    "--token",
                    secretToken,
                    "--no-verify",
                    "--config",
                    customAuthYml.toString(),
                ),
                envMap = mapOf(KodexAuthConfigEnvironmentVariable to Path(sandbox, "ignored.yml").toString()),
                verify = { _, _ -> fail("--no-verify must not connect to backend") },
            )
            val noVerifyReceipt = CliToolJson.decodeFromString(CliConfigLoginOutput.serializer(), noVerifyJson)
            assertFalse(noVerifyReceipt.verified)
            assertEquals("http://127.0.0.1:8080", noVerifyReceipt.backendUrl)
            assertEquals(customAuthYml.toString(), noVerifyReceipt.configPath)
            assertTrue(fs.exists(customAuthYml))

            // 9. Atomic save failure cleans up temp file and leaves existing auth.yml intact.
            val failingFs = object : CoroutineFileSystem by fs {
                override suspend fun atomicMove(source: Path, destination: Path) {
                    throw IllegalStateException("Simulated atomicMove failure")
                }
            }
            assertFailsWith<IllegalStateException> {
                ClientConfigStore.save(defaultAuthYml, "https://broken.example.com", "new-token", failingFs)
            }
            assertTrue(fs.list(fakeHome).none { it.name.endsWith(".tmp") })
            assertEquals("https://kodex.example.com:8443/sub", ClientConfigStore.load(defaultAuthYml, fs).backendUrl)

            // 10. Idempotent logout removes file first time and reports removed=false second time.
            val firstLogout = CliToolJson.decodeFromString(
                CliConfigLogoutOutput.serializer(),
                runConfig(listOf("config", "logout")),
            )
            assertEquals("logged_out", firstLogout.status)
            assertTrue(firstLogout.removed)
            assertFalse(fs.exists(defaultAuthYml))

            val secondLogout = CliToolJson.decodeFromString(
                CliConfigLogoutOutput.serializer(),
                runConfig(listOf("config", "logout")),
            )
            assertEquals("logged_out", secondLogout.status)
            assertFalse(secondLogout.removed)
        } finally {
            deleteTree(sandbox)
        }
    }

    test("resolveCloudBackendConfig and dispatchCliWithToolRpc honor CLI flag > env var > auth.yml per field") {
        val sandbox = Path(SystemTemporaryDirectory, "kodex-cli-fallback-${Random.nextLong().toULong()}")
        val authYml = Path(sandbox, "auth.yml")
        val backendRoot = Path(sandbox, "backend")
        val fs = SystemCoroutineFileSystem
        try {
            fs.createDirectories(backendRoot)
            ClientConfigStore.save(
                path = authYml,
                backendUrl = "https://file-backend.example.com:8443/",
                token = "file-secret-token",
                fileSystem = fs,
            )
            val baseEnv = mapOf(KodexAuthConfigEnvironmentVariable to authYml.toString())

            // Pure file fallback
            val fromFile = resolveCloudBackendConfig(target = null, env = baseEnv::get, fileSystem = fs)
            assertEquals("https://file-backend.example.com:8443", fromFile.backendUrl)
            assertEquals("file-secret-token", fromFile.token)

            // Matching normalized (origin, basePath) reuses saved token from client.yml
            val matchingEnvUrlPlusFileToken = resolveCloudBackendConfig(
                target = null,
                env = (baseEnv + (KodexBackendUrlEnvironmentVariable to "HTTPS://FILE-BACKEND.EXAMPLE.COM:8443/"))::get,
                fileSystem = fs,
            )
            assertEquals("https://file-backend.example.com:8443", matchingEnvUrlPlusFileToken.backendUrl)
            assertEquals("file-secret-token", matchingEnvUrlPlusFileToken.token)

            // Mismatched (origin, basePath) refuses to leak saved token or implicit KODEX_BACKEND_TOKEN
            assertFailsWith<MissingCloudBackendConfigurationException> {
                resolveCloudBackendConfig(
                    target = null,
                    env = (baseEnv + (KodexBackendUrlEnvironmentVariable to "https://env-backend.example.com/"))::get,
                    fileSystem = fs,
                )
            }
            assertFailsWith<MissingCloudBackendConfigurationException> {
                resolveCloudBackendConfig(
                    target = CliBackendTarget(backendUrl = "https://other-backend.example.com"),
                    env = (
                        baseEnv +
                            (KodexBackendUrlEnvironmentVariable to "https://env-backend.example.com/") +
                            (KodexBackendTokenEnvironmentVariable to "env-secret-token")
                        )::get,
                    fileSystem = fs,
                )
            }

            // Explicit URL with matching KODEX_BACKEND_URL (or standalone KODEX_BACKEND_TOKEN) uses env token
            val cliUrlPlusEnvToken = resolveCloudBackendConfig(
                target = CliBackendTarget(backendUrl = "https://cli-backend.example.com"),
                env = (baseEnv + (KodexBackendTokenEnvironmentVariable to "env-secret-token"))::get,
                fileSystem = fs,
            )
            assertEquals("https://cli-backend.example.com", cliUrlPlusEnvToken.backendUrl)
            assertEquals("env-secret-token", cliUrlPlusEnvToken.token)

            // End-to-end dispatchCliWithToolRpc for both built-in `session list` and dynamic MCP `github ping`
            // using ONLY KODEX_CLIENT_CONFIG (client.yml) with default resolveBackend!
            withFakeBackendServices(home = backendRoot) { backend ->
                val mcpTool = McpCatalogTool(
                    serverName = "github",
                    serverInstructions = "GitHub tools.",
                    toolName = "ping",
                    description = "Ping GitHub.",
                    inputSchema = ObjectPropertyDefinition(),
                )
                withInMemoryRpc(backend::register) { baseRaw ->
                    val baseServices = RpcServices(RestoringRpcClient(baseRaw))
                    val customGlobal = object : GlobalRpc by baseServices.global {
                        override suspend fun getMcpServers(): List<McpManagedServerState> = listOf(
                            McpManagedServerState(
                                "github", McpTransportKind.StreamableHttp, true,
                                McpAuthenticationState.NotConfigured, McpClientState.Healthy, toolCount = 1,
                            ),
                        )
                        override suspend fun listMcpTools(): List<McpCatalogTool> = listOf(mcpTool)
                        override suspend fun callMcpTool(
                            serverName: String,
                            toolName: String,
                            arguments: JsonObject,
                        ): CallToolResult = CallToolResult(
                            content = listOf(
                                buildJsonObject {
                                    put("type", JsonPrimitive("text"))
                                    put("text", JsonPrimitive("pong"))
                                },
                            ),
                        )
                    }
                    withInMemoryRpc(registerServices = {
                        registerService<GlobalRpc> { customGlobal }
                        registerService<AgentRuntimeRpc> { baseServices.runtime }
                    }) { rpcRaw ->
                        val services = RpcServices(RestoringRpcClient(rpcRaw)).asFrontendBusiness()
                        val observedConfigs = mutableListOf<CloudBackendConfig>()

                        // 1) `kodex session list` resolves credentials from client.yml
                        val sessionOut = mutableListOf<String>()
                        val sessionExit = dispatchCliWithToolRpc(
                            arguments = listOf("session", "list"),
                            output = { msg, _ -> fail("Unexpected diagnostic: $msg") },
                            env = baseEnv::get,
                            openServices = { cfg, use ->
                                observedConfigs += cfg
                                use(services)
                            },
                            executeTool = { cmd, svc ->
                                executeCliToolCommand(cmd, svc, env = baseEnv::get, writeStdout = sessionOut::add)
                            },
                        ) { leaf, invokeTool ->
                            invokeTool(assertIs<KodexToolLeafCommand>(leaf))
                        }
                        assertEquals(0, sessionExit)
                        assertEquals(listOf(CloudBackendConfig("https://file-backend.example.com:8443", "file-secret-token")), observedConfigs)
                        assertTrue(CliToolJson.decodeFromString(CliOperationEnvelope.serializer(), sessionOut.single()).ok)

                        // 2) Dynamic MCP `kodex github ping --token cli-override-token` mixes CLI token + client.yml URL
                        observedConfigs.clear()
                        val mcpOut = mutableListOf<String>()
                        val mcpExit = dispatchCliWithToolRpc(
                            arguments = listOf("github", "ping", "--token", "cli-override-token"),
                            output = { msg, _ -> fail("Unexpected diagnostic: $msg") },
                            env = baseEnv::get,
                            openServices = { cfg, use ->
                                observedConfigs += cfg
                                use(services)
                            },
                            executeTool = { cmd, svc ->
                                executeCliToolCommand(cmd, svc, env = baseEnv::get, writeStdout = mcpOut::add)
                            },
                        ) { leaf, invokeTool ->
                            invokeTool(assertIs<KodexToolLeafCommand>(leaf))
                        }
                        assertEquals(0, mcpExit)
                        assertEquals(
                            listOf(CloudBackendConfig("https://file-backend.example.com:8443", "cli-override-token")),
                            observedConfigs,
                        )
                        assertContains(mcpOut.single(), "pong")

                        // 3) After auth.yml is removed (post-logout), zero-flag `kodex session list` emits a
                        // structured failure envelope carrying the actionable `kodex config login` message.
                        fs.delete(authYml, mustExist = true)
                        val missingOut = mutableListOf<String>()
                        val missingExit = dispatchCliWithToolRpc(
                            arguments = listOf("session", "list"),
                            output = { msg, err ->
                                assertFalse(err)
                                missingOut += msg
                            },
                            env = baseEnv::get,
                            resolveBackend = { tgt -> resolveCloudBackendConfig(tgt, env = baseEnv::get, fileSystem = fs) },
                            openServices = { _, _ -> fail("Must not openServices when unconfigured") },
                        ) { leaf, invokeTool ->
                            invokeTool(assertIs<KodexToolLeafCommand>(leaf))
                        }
                        assertEquals(1, missingExit)
                        val missingEnvelope = CliToolJson.decodeFromString(CliOperationEnvelope.serializer(), missingOut.single())
                        assertFalse(missingEnvelope.ok)
                        assertEquals("connect", missingEnvelope.error?.phase)
                        assertContains(missingEnvelope.error?.message.orEmpty(), "kodex config login")
                    }
                }
            }
        } finally {
            deleteTree(sandbox)
        }
    }

    test("kodex daemon register and run route through KodexCommand to app-client-agent without querying MCP") {
        val sandbox = Path(SystemTemporaryDirectory, "kodex-cli-daemon-${Random.nextLong().toULong()}")
        val authYml = Path(sandbox, "auth.yml")
        val secretAgentToken = "agent-daemon-secret-token"
        try {
            val registerMessages = mutableListOf<Pair<String, Boolean>>()
            val registerExit = dispatchCli(
                arguments = listOf(
                    "daemon",
                    "register",
                    "--backend-url",
                    "https://kodex.example.com:8443",
                    "--token",
                    secretAgentToken,
                    "--env-id",
                    "env-workstation-01",
                    "--name",
                    "Workstation 01",
                    "--backend-id",
                    "backend-main",
                    "--hostname",
                    "ws01.local",
                    "--reconnect-delay-ms",
                    "2500",
                ),
                output = { msg, _ -> fail("Unexpected parser output: $msg") },
                withMcpDomains = { _, _ -> fail("kodex daemon must NEVER enter withMcpDomains") },
            ) { leaf ->
                executeCliDaemonCommand(
                    command = assertIs<DaemonRegisterCommand>(leaf),
                    output = { msg, err -> registerMessages += msg to err },
                    env = mapOf(KodexAuthConfigEnvironmentVariable to authYml.toString())::get,
                )
            }
            assertEquals(0, registerExit)
            assertTrue(registerMessages.none { (msg, _) -> secretAgentToken in msg })
            assertTrue(registerMessages.any { (msg, err) -> !err && "env-workstation-01" in msg })

            val loaded = ClientAgentConfigStore.load(authYml)
            assertEquals("https://kodex.example.com:8443", loaded.backendUrl)
            assertEquals(secretAgentToken, loaded.token)
            assertEquals(EnvironmentId("env-workstation-01"), loaded.environmentId)
            assertEquals("Workstation 01", loaded.displayName)
            assertEquals(BackendInstanceId("backend-main"), loaded.expectedBackendInstanceId)
            assertEquals("ws01.local", loaded.hostname)
            assertEquals(2500L, loaded.reconnectDelayMillis)

            // Saving client auth and logging out on the same auth.yml preserves the registered daemon section.
            ClientConfigStore.save(authYml, "https://kodex.example.com:8443", "client-peer-tok")
            val logoutStdout = mutableListOf<String>()
            val logoutExit = dispatchCli(
                arguments = listOf("config", "logout"),
                output = { msg, _ -> fail("Unexpected parser output: $msg") },
                withMcpDomains = { _, _ -> fail("kodex config must NEVER enter withMcpDomains") },
            ) { leaf ->
                executeCliConfigCommand(
                    command = assertIs<ConfigLeafCommand>(leaf),
                    env = mapOf(KodexAuthConfigEnvironmentVariable to authYml.toString())::get,
                    writeStdout = logoutStdout::add,
                )
            }
            assertEquals(0, logoutExit)
            assertTrue(CliToolJson.decodeFromString(CliConfigLogoutOutput.serializer(), logoutStdout.single()).removed)
            val afterLogout = ClientAgentConfigStore.loadAuth(authYml)
            assertNull(afterLogout?.clientToken)
            assertEquals(EnvironmentId("env-workstation-01"), afterLogout?.daemon?.environmentId)

            // `kodex daemon run --config <nonexistent>` fails cleanly with nonzero exit code and stderr diagnostic.
            val missingConfigErrors = mutableListOf<Pair<String, Boolean>>()
            val missingExit = dispatchCli(
                arguments = listOf("daemon", "run", "--config", Path(sandbox, "missing-auth.yml").toString()),
                output = { msg, _ -> fail("Unexpected parser output: $msg") },
                withMcpDomains = { _, _ -> fail("kodex daemon must NEVER enter withMcpDomains") },
            ) { leaf ->
                executeCliDaemonCommand(
                    command = assertIs<DaemonRunCommand>(leaf),
                    output = { msg, err -> missingConfigErrors += msg to err },
                    env = { null },
                )
            }
            assertNotEquals(0, missingExit)
            assertTrue(missingConfigErrors.single().second)
            assertContains(missingConfigErrors.single().first, "does not exist")
        } finally {
            deleteTree(sandbox)
        }
    }
}
