@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableCommandExecution
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableCommandExecutionResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatch
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatchToolExecutionResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReadMedia
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReadMediaResult
import io.github.stream29.kodex.agentstorage.postgres.PostgresConfig
import io.github.stream29.kodex.agentstorage.postgres.PostgresCredentials
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresSslMode
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.agentstorage.postgres.grantReadOnlySqlRole
import io.github.stream29.kodex.backend.BackendBusinessProtocol
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.clientagent.ClientAgentConfig
import io.github.stream29.kodex.clientagent.ClientAgentDaemon
import io.github.stream29.kodex.clientagent.ClientAgentSessionState
import io.github.stream29.kodex.clientagent.DefaultClientAgentExecutor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.ModelsResponse
import io.github.stream29.kodex.openai.OpenAiAuthorizationCodeExchange
import io.github.stream29.kodex.openai.OpenAiLoginAuthorization
import io.github.stream29.kodex.openai.OpenAiLoginResult
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiResult
import io.github.stream29.kodex.openai.OpenAiSubscriptionTokenRefresh
import io.github.stream29.kodex.openai.OpenAiSubscriptionTokens
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponseItemId
import io.github.stream29.kodex.openai.ResponsesApiRequest
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.client.contract.OpenAiLoginClient
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.rpc.client.RestoringRpcClient
import io.github.stream29.kodex.rpc.client.RpcWireSerializers
import io.github.stream29.kodex.rpc.contract.AgentRuntimeRpc
import io.github.stream29.kodex.rpc.contract.GlobalRpc
import io.github.stream29.kodex.rpc.models.DirectoryListResult
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest
import io.github.stream29.kodex.rpc.models.SessionSpawnResult
import io.github.stream29.kodex.rpc.models.SessionSpawnSource
import io.github.stream29.kodex.rpc.models.SubagentSpawnRequest
import io.github.stream29.kodex.rpc.models.SubagentSpawnResult
import io.github.stream29.kodex.rpc.server.defaultBackendSettings
import io.github.stream29.kodex.rpc.server.withBackendServicesWithPersistence
import io.github.stream29.kodex.rpc.websocket.WebSocketRpcTransport
import io.github.stream29.kodex.tool.applypatch.ApplyPatchTools
import io.github.stream29.kodex.tool.readmedia.ReadMediaTools
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecTools
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.websocket.close
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import kotlinx.rpc.krpc.client.InitializedKrpcClient
import kotlinx.rpc.krpc.rpcClientConfig
import kotlinx.rpc.krpc.serialization.json.json
import kotlinx.rpc.withService
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import javax.imageio.ImageIO
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private data class RemoteToolPgEnv(
    val host: String,
    val port: Int,
    val db: String,
    val user: String,
    val password: String,
    val roUser: String,
    val roPassword: String,
)

private fun loadRemoteToolPgEnvOrNull(): RemoteToolPgEnv? {
    val cloudHost = System.getenv("KODEX_TEST_CLOUD_PG_HOST")?.takeIf { it.isNotBlank() }
    val pgHost = System.getenv("KODEX_TEST_PG_HOST")?.takeIf { it.isNotBlank() }
    val host = cloudHost ?: pgHost ?: return null
    val useCloud = cloudHost != null
    fun env(cloudName: String, pgName: String, default: String): String {
        val primary = if (useCloud) System.getenv(cloudName) else System.getenv(pgName)
        val fallback = if (useCloud) System.getenv(pgName) else System.getenv(cloudName)
        return primary?.takeIf { it.isNotBlank() }
            ?: fallback?.takeIf { it.isNotBlank() }
            ?: default
    }
    return RemoteToolPgEnv(
        host = host,
        port = env("KODEX_TEST_CLOUD_PG_PORT", "KODEX_TEST_PG_PORT", "5432").toInt(),
        db = env("KODEX_TEST_CLOUD_PG_DB", "KODEX_TEST_PG_DB", "kodex_test"),
        user = env("KODEX_TEST_CLOUD_PG_USER", "KODEX_TEST_PG_USER", "postgres"),
        password = env("KODEX_TEST_CLOUD_PG_PASSWORD", "KODEX_TEST_PG_PASSWORD", "postgres"),
        roUser = env("KODEX_TEST_CLOUD_PG_RO_USER", "KODEX_TEST_PG_RO_USER", "kodex_sql_ro"),
        roPassword = env("KODEX_TEST_CLOUD_PG_RO_PASSWORD", "KODEX_TEST_PG_RO_PASSWORD", "kodex_ro_pass"),
    )
}

private object RemoteToolStubLoginClient : OpenAiLoginClient {
    override fun authorizationUrl(request: OpenAiLoginAuthorization): String = error("Unused")
    override suspend fun exchangeAuthorizationCode(
        request: OpenAiAuthorizationCodeExchange,
    ): OpenAiLoginResult<OpenAiSubscriptionTokens> = error("Unused")

    override suspend fun refreshSubscriptionTokens(
        refreshToken: String,
    ): OpenAiLoginResult<OpenAiSubscriptionTokenRefresh> = error("Unused")
}

val cloudRemoteToolExecutionEndToEndTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("Bound remote environment routes directory queries, context scan, exec_command, write_stdin, apply_patch, read_media, subagent inheritance, and disconnect states over private-CA WSS") {
        val pgEnv = loadRemoteToolPgEnvOrNull() ?: return@test
        withTimeout(120.seconds) {
            val tempRoot = Files.createTempDirectory("kodex-remote-tools-e2e-").toFile()
            val serverWorkspace = File(tempRoot, "cloud-host-workspace").apply { mkdirs() }
            val remoteWorkspace = File(tempRoot, "remote-agent-workspace").apply { mkdirs() }
            val remoteSubdir = File(remoteWorkspace, "subproject").apply { mkdirs() }
            val certFile = File(tempRoot, "ca-server.crt")
            val keyFile = File(tempRoot, "ca-server.key")
            runOpenSsl(
                "req", "-x509", "-newkey", "rsa:2048", "-nodes",
                "-keyout", keyFile.absolutePath,
                "-out", certFile.absolutePath,
                "-days", "1",
                "-subj", "/CN=127.0.0.1",
                "-addext", "subjectAltName=IP:127.0.0.1,DNS:localhost",
            )

            // Seed remote AGENTS.md, SKILL.md, and sample PNG ONLY in remoteWorkspace (never in serverWorkspace).
            File(remoteWorkspace, "AGENTS.md").writeText("# Remote Agents\nREMOTE_AGENTS_SENTINEL_991\n")
            val skillDir = File(remoteWorkspace, ".agents/skills/remote-demo").apply { mkdirs() }
            File(skillDir, "SKILL.md").writeText(
                """
                ---
                name: remote-demo-skill
                description: REMOTE_SKILL_SENTINEL_992
                ---
                Body of remote demo skill.
                """.trimIndent(),
            )
            val pngFile = File(remoteWorkspace, "diagram.png")
            val img = BufferedImage(4, 4, BufferedImage.TYPE_INT_ARGB).apply {
                setRGB(0, 0, 0xFF112233.toInt())
            }
            check(ImageIO.write(img, "png", pngFile)) { "Failed to write sample PNG" }

            val schemaName = "remote_e2e_${Random.nextLong().toULong().toString(16)}"
            val adminConfig = PostgresConfig(
                host = pgEnv.host,
                port = pgEnv.port,
                database = pgEnv.db,
                schema = "public",
                sslMode = PostgresSslMode.Disable,
            )
            val appCreds = PostgresCredentials(pgEnv.user, pgEnv.password)
            val roCreds = PostgresCredentials(pgEnv.roUser, pgEnv.roPassword)
            PostgresDatabase.open(adminConfig, appCreds).use { adminDb ->
                adminDb.transaction {
                    exec("""CREATE SCHEMA "$schemaName"""")
                }
            }

            try {
                PostgresDatabase.open(adminConfig.copy(schema = schemaName), appCreds, roCreds).use { database ->
                    ensureKodexCloudPostgresSchema(database)
                    grantReadOnlySqlRole(database, pgEnv.roUser, enforceReadOnlyRole = false)

                    val tokenStore = PostgresDeviceTokenStore(database)
                    val oauthHub = CloudOAuthCallbackHub()

                    val capturedRequests = CopyOnWriteArrayList<ResponsesApiRequest>()
                    val rootTurnStep = AtomicInteger(0)
                    val childTurnFinished = CompletableDeferred<Unit>()
                    val interactiveSessionReady = CompletableDeferred<Int>()
                    val interactiveStdoutCaptured = CompletableDeferred<String>()
                    val disconnectStartedFile = File(remoteWorkspace, "inflight-started.pid")
                    val readyForOfflineTest = CompletableDeferred<Unit>()
                    val offlineTestReady = CompletableDeferred<Unit>()
                    val readyForReconnectDisconnectTest = CompletableDeferred<Unit>()
                    val reconnectReady = CompletableDeferred<Unit>()

                    val openAiClient: OpenAiClient = mockOpenAiClient {
                        listModels { OpenAiResult.Success(ModelsResponse(emptyList())) }
                        createResponse { request ->
                            val serializedInput = request.input.toString()
                            if (serializedInput.contains("SUBAGENT_BOOTSTRAP_PROMPT")) {
                                childTurnFinished.complete(Unit)
                                return@createResponse flowOf(
                                    ResponsesStreamEvent.OutputItemDone(
                                        0,
                                        ResponseItem.Message(
                                            id = ResponseItemId("msg-child"),
                                            role = MessageRole.Assistant,
                                            content = listOf(ContentItem.OutputText("child complete")),
                                        ),
                                    ),
                                    ResponsesStreamEvent.Completed(Response(id = "resp-child", endTurn = true)),
                                )
                            }

                            capturedRequests.add(request)
                            when (val step = rootTurnStep.incrementAndGet()) {
                                1 -> {
                                    val args = buildJsonObject {
                                        put(
                                            "cmd",
                                            "printf '%s|%s|%s' \"\$KODEX_BACKEND_URL\" \"\$KODEX_AGENT_ID\" \"\$KODEX_INVOCATION_ID\"",
                                        )
                                        put("name", "Check remote shell env")
                                        put("yield_time_ms", 5_000L)
                                    }.toString()
                                    flowOf(
                                        ResponsesStreamEvent.OutputItemDone(
                                            0,
                                            ResponseItem.FunctionCall(
                                                id = ResponseItemId("fc-1"),
                                                callId = "call-env-check",
                                                name = UnifiedExecTools.ExecCommandName,
                                                arguments = args,
                                            ),
                                        ),
                                        ResponsesStreamEvent.Completed(Response(id = "resp-1", endTurn = false)),
                                    )
                                }

                                2 -> {
                                    val interactiveArgs = buildJsonObject {
                                        put("cmd", "read line && printf 'STDIN_ECHO:%s\\n' \"\$line\"")
                                        put("name", "Interactive remote shell")
                                        put("tty", false)
                                        put("yield_time_ms", 250L)
                                    }.toString()
                                    flowOf(
                                        ResponsesStreamEvent.OutputItemDone(
                                            0,
                                            ResponseItem.FunctionCall(
                                                id = ResponseItemId("fc-2"),
                                                callId = "call-interactive-start",
                                                name = UnifiedExecTools.ExecCommandName,
                                                arguments = interactiveArgs,
                                            ),
                                        ),
                                        ResponsesStreamEvent.Completed(Response(id = "resp-2", endTurn = false)),
                                    )
                                }

                                3 -> {
                                    // Extract session_id from previous FunctionCallOutput
                                    val lastOutput = request.input.filterIsInstance<ResponseItem.FunctionCallOutput>()
                                        .last { it.callId == "call-interactive-start" }
                                        .output.toString()
                                    val sessionIdMatch = Regex("""Process running with session ID (\d+)""")
                                        .find(lastOutput)
                                        ?: Regex(""""session_id"\s*:\s*(\d+)""").find(lastOutput)
                                    val sessionId = checkNotNull(sessionIdMatch) {
                                        "Expected active session ID in output: $lastOutput"
                                    }.groupValues[1].toInt()
                                    interactiveSessionReady.complete(sessionId)

                                    val awaitArgs = """{"name":"Wait for interactive shell","events":[{"type":"terminal_exited","session_id":$sessionId},{"type":"timeout","duration_ms":10000}]}"""
                                    val patchInput = """
                                        *** Begin Patch
                                        *** Add File: created-remotely.txt
                                        +line-one
                                        +line-two
                                        *** End Patch
                                    """.trimIndent()
                                    val mediaArgs = buildJsonObject {
                                        put("path", "diagram.png")
                                    }.toString()

                                    flowOf(
                                        ResponsesStreamEvent.OutputItemDone(
                                            0,
                                            ResponseItem.CustomToolCall(
                                                id = ResponseItemId("fc-3a"),
                                                callId = "call-patch-ok",
                                                name = ApplyPatchTools.Name,
                                                input = patchInput,
                                            ),
                                        ),
                                        ResponsesStreamEvent.OutputItemDone(
                                            1,
                                            ResponseItem.FunctionCall(
                                                id = ResponseItemId("fc-3b"),
                                                callId = "call-media-ok",
                                                name = ReadMediaTools.Name,
                                                arguments = mediaArgs,
                                            ),
                                        ),
                                        ResponsesStreamEvent.OutputItemDone(
                                            2,
                                            ResponseItem.FunctionCall(
                                                id = ResponseItemId("fc-3c"),
                                                callId = "call-await-terminal",
                                                name = "await_event",
                                                arguments = awaitArgs,
                                            ),
                                        ),
                                        ResponsesStreamEvent.Completed(Response(id = "resp-3", endTurn = false)),
                                    )
                                }

                                4 -> flow {
                                    readyForOfflineTest.complete(Unit)
                                    offlineTestReady.await()
                                    val offlineExecArgs = buildJsonObject {
                                        put("cmd", "echo SHOULD_NOT_DISPATCH")
                                        put("name", "Offline exec")
                                        put("yield_time_ms", 2_000L)
                                    }.toString()
                                    val offlinePatch = """
                                        *** Begin Patch
                                        *** Add File: offline-never.txt
                                        +nope
                                        *** End Patch
                                    """.trimIndent()
                                    val offlineMediaArgs = buildJsonObject {
                                        put("path", "diagram.png")
                                    }.toString()
                                    emit(
                                        ResponsesStreamEvent.OutputItemDone(
                                            0,
                                            ResponseItem.FunctionCall(
                                                id = ResponseItemId("fc-4a"),
                                                callId = "call-offline-exec",
                                                name = UnifiedExecTools.ExecCommandName,
                                                arguments = offlineExecArgs,
                                            ),
                                        ),
                                    )
                                    emit(
                                        ResponsesStreamEvent.OutputItemDone(
                                            1,
                                            ResponseItem.CustomToolCall(
                                                id = ResponseItemId("fc-4b"),
                                                callId = "call-offline-patch",
                                                name = ApplyPatchTools.Name,
                                                input = offlinePatch,
                                            ),
                                        ),
                                    )
                                    emit(
                                        ResponsesStreamEvent.OutputItemDone(
                                            2,
                                            ResponseItem.FunctionCall(
                                                id = ResponseItemId("fc-4c"),
                                                callId = "call-offline-media",
                                                name = ReadMediaTools.Name,
                                                arguments = offlineMediaArgs,
                                            ),
                                        ),
                                    )
                                    emit(ResponsesStreamEvent.Completed(Response(id = "resp-4", endTurn = false)))
                                }

                                5 -> flow {
                                    val slowArgs = buildJsonObject {
                                        put(
                                            "cmd",
                                            "echo \$\$ > '${disconnectStartedFile.absolutePath}' && sleep 30",
                                        )
                                        put("name", "Mid-flight disconnect command")
                                        put("yield_time_ms", 10_000L)
                                    }.toString()
                                    emit(
                                        ResponsesStreamEvent.OutputItemDone(
                                            0,
                                            ResponseItem.FunctionCall(
                                                id = ResponseItemId("fc-5"),
                                                callId = "call-midflight-drop",
                                                name = UnifiedExecTools.ExecCommandName,
                                                arguments = slowArgs,
                                            ),
                                        ),
                                    )
                                    emit(ResponsesStreamEvent.Completed(Response(id = "resp-5", endTurn = false)))
                                }

                                6 -> flowOf(
                                    ResponsesStreamEvent.OutputItemDone(
                                        0,
                                        ResponseItem.Message(
                                            id = ResponseItemId("msg-final"),
                                            role = MessageRole.Assistant,
                                            content = listOf(ContentItem.OutputText("all remote tool checks verified")),
                                        ),
                                    ),
                                    ResponsesStreamEvent.Completed(Response(id = "resp-6", endTurn = true)),
                                )

                                else -> error("Unexpected root turn step $step")
                            }
                        }
                    }

                    val environmentBridge = CloudEnvironmentRuntimeBridge(dispatcher = database.ioDispatcher)
                    val turnStore = InMemoryTurnStore()
                    try {
                    withBackendServicesWithPersistence(
                        home = Path(File(tempRoot, "home").absolutePath),
                        codexHome = Path(File(tempRoot, "codex").absolutePath),
                        agentsHome = Path(File(tempRoot, "agents").absolutePath),
                        defaults = defaultBackendSettings().copy(
                            sessionTitle = SessionTitleSettings(enabled = false),
                            newSession = KodexNewSessionSettings(model = OpenAiModelId("test-model")),
                        ),
                        createLoginClient = { RemoteToolStubLoginClient },
                        createClient = { openAiClient },
                        turnStore = turnStore,
                        openOAuthListener = { scope, target, candidates ->
                            oauthHub.openListener(scope, target, candidates)
                        },
                        createPersistence = { owner, deps, admission ->
                            createPostgresBackendPersistence(
                                owner = owner,
                                database = database,
                                dependencies = deps,
                                checkAdmission = admission,
                                environmentBridge = environmentBridge,
                            )
                        },
                    ) { services ->
                        val serverConfig = CloudBackendServerConfig(
                            host = "127.0.0.1",
                            port = 0,
                            tls = CloudTlsConfig(
                                certificatePath = certFile.absolutePath,
                                privateKeyPath = keyFile.absolutePath,
                            ),
                            workingDirectory = serverWorkspace.absolutePath,
                        )
                        withCloudBackendServer(
                            config = serverConfig,
                            database = database,
                            tokenStore = tokenStore,
                            services = services,
                            oauthCallbackHub = oauthHub,
                            checkRedisReady = { true },
                            checkTurnWakeupWorkerReady = { true },
                            environmentBridge = environmentBridge,
                        ) { handle ->
                            val baseHttps = "https://127.0.0.1:${handle.boundPort}"
                            val baseWss = "wss://127.0.0.1:${handle.boundPort}"
                            val remoteEnvId = EnvironmentId("env-remote-node")

                            val frontendToken = tokenStore.createToken(
                                label = "cli-frontend",
                                role = TokenRole.FrontendClient,
                            )
                            val envAgentToken = tokenStore.createToken(
                                label = "remote-node",
                                role = TokenRole.EnvironmentAgent,
                                boundEnvironmentId = remoteEnvId,
                            )

                            val agentConfig = ClientAgentConfig(
                                backendUrl = baseHttps,
                                token = envAgentToken.plaintextToken,
                                environmentId = remoteEnvId,
                                displayName = "Remote Linux Node",
                            )

                            val rpcHttpClient = newRemoteToolTrustingClient(certFile)

                            val initialExec = DefaultClientAgentExecutor(
                                defaultWorkingDirectory = Path(remoteWorkspace.absolutePath),
                            )
                            val initialDaemon = ClientAgentDaemon(
                                config = agentConfig,
                                executor = initialExec,
                                httpClient = rpcHttpClient,
                            )
                            var exec1: DefaultClientAgentExecutor? = initialExec
                            var daemon1: ClientAgentDaemon? = initialDaemon
                            var exec2: DefaultClientAgentExecutor? = null
                            var daemon2: ClientAgentDaemon? = null

                            try {
                                initialDaemon.start()
                                withTimeout(15.seconds) {
                                    initialDaemon.state.first { it is ClientAgentSessionState.Connected }
                                }

                                val rpcSocket = rpcHttpClient.webSocketSession(
                                    urlString = "$baseWss/rpc/v1?protocol=$BackendBusinessProtocol",
                                    block = {
                                        header(HttpHeaders.Authorization, "Bearer ${frontendToken.plaintextToken}")
                                    },
                                )
                                val transport = WebSocketRpcTransport(rpcSocket, kotlin.coroutines.coroutineContext)
                                val rawRpc = object : InitializedKrpcClient(
                                    rpcClientConfig { serialization { json { serializersModule = RpcWireSerializers } } },
                                    transport,
                                ) {}
                                val restoringRpc = RestoringRpcClient(rawRpc)
                                val globalRpc = restoringRpc.withService<GlobalRpc>()
                                val runtimeRpc = restoringRpc.withService<AgentRuntimeRpc>()

                                try {
                                    // 1. Remote directory validation and listing over GlobalRpc with environmentId
                                    val validatedDir = globalRpc.validateDirectory(
                                        DirectoryQuery(
                                            path = "subproject",
                                            launchBaseDirectory = remoteWorkspace.absolutePath,
                                            environmentId = remoteEnvId.value,
                                        ),
                                    )
                                    assertEquals(
                                        DirectoryValidationResult.Directory(remoteSubdir.canonicalPath),
                                        validatedDir,
                                    )

                                    val listedDirs = assertIs<DirectoryListResult.Directories>(
                                        globalRpc.listDirectories(
                                            DirectoryQuery(
                                                path = ".",
                                                launchBaseDirectory = remoteWorkspace.absolutePath,
                                                environmentId = remoteEnvId.value,
                                            ),
                                        ),
                                    )
                                    assertTrue(listedDirs.children.any { it.name == "subproject" })

                                    // 2. Spawn session bound to remoteEnvId
                                    val spawned = assertIs<SessionSpawnResult.Created>(
                                        globalRpc.spawnSession(
                                            SessionSpawnRequest(
                                                launchDirectory = remoteWorkspace.absolutePath,
                                                workingDirectory = remoteWorkspace.absolutePath,
                                                environmentId = remoteEnvId.value,
                                            ),
                                        ),
                                    )
                                    val rootAgentId: AgentId = spawned.rootAgentId
                                    assertEquals(
                                        remoteEnvId.value,
                                        services.sessionRepository.getSessionEnvironmentId(rootAgentId),
                                    )
                                    val groupPage = globalRpc.listSessionsInGroup(
                                        cwd = remoteWorkspace.canonicalPath,
                                        includeArchived = true,
                                        limit = 20,
                                        environmentId = remoteEnvId.value,
                                    )
                                    val catalogEntry = groupPage.entries.single { it.rootAgentId == rootAgentId }
                                    assertEquals(remoteEnvId.value, catalogEntry.environmentId)

                                    // 3. Spawn child subagent with remote subdirectory override; inherits environmentId
                                    val subSpawn = assertIs<SubagentSpawnResult.Created>(
                                        runtimeRpc.spawnSubagent(
                                            SubagentSpawnRequest(
                                                source = SessionSpawnSource(rootAgentId, spawned.invocationId),
                                                message = "SUBAGENT_BOOTSTRAP_PROMPT",
                                                name = "remote-worker",
                                                workingDirectory = remoteSubdir.absolutePath,
                                            ),
                                        ),
                                    )
                                    assertEquals(
                                        remoteEnvId.value,
                                        services.sessionRepository.getSessionEnvironmentId(subSpawn.agentId),
                                    )
                                    withTimeout(15.seconds) {
                                        childTurnFinished.await()
                                        runtimeRpc.getRunningTurnFlow(subSpawn.agentId).first { !it }
                                    }

                                    // Orchestrate interactive stdin + offline + reconnect/mid-flight-drop phases in background while root turn runs
                                    val orchestratorJob = launch {
                                        val activeShellId = interactiveSessionReady.await()
                                        runtimeRpc.writeShellSessionStdin(
                                            agentId = rootAgentId,
                                            shellSessionId = activeShellId,
                                            chars = "remote-ping\n",
                                            closeInput = true,
                                        )
                                        var combinedSlice = ""
                                        withTimeout(10.seconds) {
                                            while (!combinedSlice.contains("STDIN_ECHO:remote-ping")) {
                                                val slice = runtimeRpc.readShellSessionOutput(
                                                    agentId = rootAgentId,
                                                    shellSessionId = activeShellId,
                                                    offset = 0uL,
                                                    limit = 4096u,
                                                    expectedRegistrationNonce = null,
                                                )
                                                combinedSlice = slice.head.decodeToString() + slice.tail.decodeToString()
                                                if (!combinedSlice.contains("STDIN_ECHO:remote-ping")) {
                                                    delay(30L)
                                                }
                                            }
                                        }
                                        interactiveStdoutCaptured.complete(combinedSlice)

                                        readyForOfflineTest.await()
                                        initialDaemon.shutdown("simulate-offline")
                                        withTimeout(10.seconds) {
                                            initialDaemon.state.first { it is ClientAgentSessionState.Closed }
                                        }
                                        initialExec.close()
                                        daemon1 = null
                                        exec1 = null
                                        offlineTestReady.complete(Unit)
                                    }

                                    // 4. Submit root turn: Steps 1-4 run, then daemon goes offline so offline tools fail
                                    //    with FAILED_NOT_DISPATCHED and the next LLM context scan fails explicitly (no stale cache).
                                    runtimeRpc.submit(
                                        rootAgentId,
                                        listOf(ContentItem.InputText("Run remote verification suite")),
                                    )
                                    withTimeout(45.seconds) {
                                        runtimeRpc.getRunningTurnFlow(rootAgentId).first { it }
                                        runtimeRpc.getRunningTurnFlow(rootAgentId).first { !it }
                                    }
                                    orchestratorJob.join()

                                    // 5. Reconnect daemon2, resume for Step 5, and abruptly drop daemon2 mid-flight.
                                    val secondExec = DefaultClientAgentExecutor(
                                        defaultWorkingDirectory = Path(remoteWorkspace.absolutePath),
                                    )
                                    val secondDaemon = ClientAgentDaemon(
                                        config = agentConfig,
                                        executor = secondExec,
                                        httpClient = rpcHttpClient,
                                    )
                                    exec2 = secondExec
                                    daemon2 = secondDaemon
                                    secondDaemon.start()
                                    withTimeout(15.seconds) {
                                        secondDaemon.state.first { it is ClientAgentSessionState.Connected }
                                    }

                                    val midflightDropJob = launch {
                                        withTimeout(15.seconds) {
                                            while (!disconnectStartedFile.isFile || disconnectStartedFile.readText().isBlank()) {
                                                delay(25L)
                                            }
                                        }
                                        val droppedPid = disconnectStartedFile.readText().trim().toLong()
                                        secondDaemon.shutdown("simulate-midflight-drop")
                                        secondExec.close()
                                        daemon2 = null
                                        exec2 = null
                                        withTimeout(10.seconds) {
                                            while (ProcessHandle.of(droppedPid).map { it.isAlive }.orElse(false)) {
                                                delay(50L)
                                            }
                                        }
                                    }
                                    assertFailsWith<io.github.stream29.kodex.utils.rpcexception.AgentRunFailureReported> {
                                        runtimeRpc.resume(rootAgentId)
                                    }
                                    withTimeout(45.seconds) {
                                        runtimeRpc.getRunningTurnFlow(rootAgentId).first { !it }
                                    }
                                    midflightDropJob.join()

                                    // 6. Reconnect daemon3 so Step 6's live remote context scan succeeds and finishes the turn.
                                    val thirdExec = DefaultClientAgentExecutor(
                                        defaultWorkingDirectory = Path(remoteWorkspace.absolutePath),
                                    )
                                    val thirdDaemon = ClientAgentDaemon(
                                        config = agentConfig,
                                        executor = thirdExec,
                                        httpClient = rpcHttpClient,
                                    )
                                    exec2 = thirdExec
                                    daemon2 = thirdDaemon
                                    thirdDaemon.start()
                                    withTimeout(15.seconds) {
                                        thirdDaemon.state.first { it is ClientAgentSessionState.Connected }
                                    }
                                    runtimeRpc.resume(rootAgentId)
                                    withTimeout(45.seconds) {
                                        runtimeRpc.getRunningTurnFlow(rootAgentId).first { !it }
                                    }

                                    // Verify remote context (AGENTS.md + SKILL.md) was injected into request 1
                                    assertEquals(6, capturedRequests.size)
                                    val firstPromptText = capturedRequests.first().input.toString()
                                    assertTrue(
                                        firstPromptText.contains("REMOTE_AGENTS_SENTINEL_991"),
                                        "Expected remote AGENTS.md content in LLM input",
                                    )
                                    assertTrue(
                                        firstPromptText.contains("remote-demo-skill") &&
                                            firstPromptText.contains("REMOTE_SKILL_SENTINEL_992"),
                                        "Expected remote SKILL.md metadata in LLM input",
                                    )
                                    assertFalse(File(serverWorkspace, "AGENTS.md").exists())
                                    assertFalse(File(serverWorkspace, "created-remotely.txt").exists())
                                    assertEquals(
                                        "line-one\nline-two\n",
                                        File(remoteWorkspace, "created-remotely.txt").readText(),
                                    )
                                    assertFalse(File(remoteWorkspace, "offline-never.txt").exists())

                                    // Verify committed tool events in PostgreSQL storage
                                    val rootSession = services.sessionRepository.open(rootAgentId)
                                    val latestIdx = rootSession.storage.latestIndex()
                                    val commits = rootSession.storage
                                        .getFirstCommitsIn(0..latestIdx, AgentCommitType.WorkTypes, 200)
                                        .map { it.commit }

                                    val cmdCommits = commits.filterIsInstance<StableCommandExecution>()
                                        .associateBy { it.callId }
                                    val envOut = assertIs<StableCommandExecutionResult.Output>(
                                        cmdCommits.getValue("call-env-check").result,
                                    ).value.output
                                    assertEquals(
                                        "$baseHttps|${rootAgentId.value}|${spawned.invocationId}",
                                        envOut.trim(),
                                    )

                                    assertTrue(
                                        interactiveStdoutCaptured.await().contains("STDIN_ECHO:remote-ping"),
                                    )

                                    val offlineExecFailure = assertIs<StableCommandExecutionResult.Failure>(
                                        cmdCommits.getValue("call-offline-exec").result,
                                    )
                                    assertTrue(offlineExecFailure.message.contains("FAILED_NOT_DISPATCHED"))
                                    assertTrue(offlineExecFailure.message.contains("no side effects occurred"))

                                    val midflightFailure = assertIs<StableCommandExecutionResult.Failure>(
                                        cmdCommits.getValue("call-midflight-drop").result,
                                    )
                                    assertTrue(
                                        midflightFailure.message.contains("FAILED_DISCONNECTED_UNKNOWN_OUTCOME"),
                                        "Unexpected midflight failure message: ${midflightFailure.message}",
                                    )
                                    assertTrue(midflightFailure.message.contains("side effects MAY have occurred"))

                                    val patchCommits = commits.filterIsInstance<StablePatch>()
                                        .associateBy { it.callId }
                                    assertIs<StablePatchToolExecutionResult.Success>(
                                        patchCommits.getValue("call-patch-ok").result,
                                    )
                                    val offlinePatchFailure = assertIs<StablePatchToolExecutionResult.Failure>(
                                        patchCommits.getValue("call-offline-patch").result,
                                    )
                                    assertTrue(offlinePatchFailure.reason.contains("FAILED_NOT_DISPATCHED"))

                                    val mediaCommits = commits.filterIsInstance<StableReadMedia>()
                                        .associateBy { it.callId }
                                    val mediaOk = assertIs<StableReadMediaResult.Success>(
                                        mediaCommits.getValue("call-media-ok").result,
                                    )
                                    assertTrue(mediaOk.output.imageUrl.startsWith("data:image/png;base64,"))
                                    val offlineMediaFailure = assertIs<StableReadMediaResult.Failure>(
                                        mediaCommits.getValue("call-offline-media").result,
                                    )
                                    assertTrue(offlineMediaFailure.message.contains("FAILED_NOT_DISPATCHED"))
                                    assertNotNull(mediaOk.output)
                                } finally {
                                    withContext(NonCancellable) {
                                        runCatching { transport.shutdown() }
                                        runCatching { rpcSocket.close() }
                                    }
                                }
                            } finally {
                                daemon1?.shutdown("cleanup")
                                daemon2?.shutdown("cleanup")
                                exec1?.close()
                                exec2?.close()
                                rpcHttpClient.close()
                            }
                        }
                    }
                    } finally {
                        turnStore.close()
                    }
                }
            } finally {
                runCatching {
                    PostgresDatabase.open(adminConfig, appCreds).use { adminDb ->
                        adminDb.transaction {
                            exec("""DROP SCHEMA IF EXISTS "$schemaName" CASCADE""")
                        }
                    }
                }
                tempRoot.deleteRecursively()
            }
        }
    }
}

private fun newRemoteToolTrustingClient(certFile: File): HttpClient {
    val cert = ByteArrayInputStream(certFile.readBytes()).use { stream ->
        CertificateFactory.getInstance("X.509").generateCertificate(stream)
    }
    val trustStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
        load(null, null)
        setCertificateEntry("remote-tool-test-server", cert)
    }
    val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
        init(trustStore)
    }
    val trustManager = tmf.trustManagers.filterIsInstance<X509TrustManager>().first()
    return HttpClient(CIO) {
        followRedirects = false
        install(WebSockets)
        engine {
            https {
                this.trustManager = trustManager
            }
        }
    }
}
