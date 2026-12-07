@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SetCwdFailure
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableJsonTool
import kotlinx.serialization.json.JsonObject
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingFunctionToolCall
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentWorkspace
import io.github.stream29.kodex.app.application.contract.AgentPageActionTarget
import io.github.stream29.kodex.app.workingdirectory.contract.WorkspaceDirectoryViewModel
import io.github.stream29.kodex.cli.app.httpFrontendServices
import io.github.stream29.kodex.cli.app.withFrontendApplication
import io.github.stream29.kodex.rpc.models.AgentWorkspaceRejection
import io.github.stream29.kodex.rpc.models.AgentWorkspaceSnapshot
import io.github.stream29.kodex.rpc.models.AgentWorkspaceUpdateResult
import io.github.stream29.kodex.rpc.models.SubagentSpawnRequest
import io.github.stream29.kodex.rpc.models.SubagentSpawnResult
import io.github.stream29.kodex.tool.unifiedexec.ExecCommandArguments
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecToolException
import kotlinx.coroutines.flow.filterNotNull
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.postgres.PostgresConfig
import io.github.stream29.kodex.agentstorage.postgres.PostgresCredentials
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresSslMode
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.agentturn.redis.RedisTurnStore
import io.github.stream29.kodex.agentstorage.postgres.grantReadOnlySqlRole
import io.github.stream29.kodex.utils.redis.RedisConnectionConfig
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import org.jetbrains.exposed.v1.core.VarCharColumnType
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.env.protocol.AgentConnectWebSocketPath
import io.github.stream29.kodex.env.protocol.BackendInstanceId
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.DiscoveredContextFile
import io.github.stream29.kodex.env.protocol.DisconnectReason
import io.github.stream29.kodex.env.protocol.EnvironmentCallOutcome
import io.github.stream29.kodex.env.protocol.EnvironmentCapabilities
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.EnvironmentControlJson
import io.github.stream29.kodex.env.protocol.EnvironmentControlProtocolVersion
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.ExecutionCallId
import io.github.stream29.kodex.env.protocol.HandshakeErrorCode
import io.github.stream29.kodex.env.protocol.NotDispatchedReason
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.RemoteCallState
import io.github.stream29.kodex.env.protocol.RemoteStdioMcpState
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.mcp.contract.McpCatalogTool
import io.github.stream29.kodex.mcp.contract.McpClientState
import io.github.stream29.kodex.mcp.contract.McpServerConfiguration
import io.github.stream29.kodex.openai.CallToolResult
import io.github.stream29.kodex.openai.ModelsResponse
import io.github.stream29.kodex.openai.OpenAiAuthorizationCodeExchange
import io.github.stream29.kodex.openai.OpenAiLoginAuthorization
import io.github.stream29.kodex.openai.OpenAiLoginResult
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiResult
import io.github.stream29.kodex.openai.OpenAiSubscriptionTokenRefresh
import io.github.stream29.kodex.openai.OpenAiSubscriptionTokens
import io.github.stream29.kodex.openai.client.contract.OpenAiLoginClient
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.rpc.models.DirectoryListResult
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryQueryFailure
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import io.github.stream29.kodex.rpc.models.SessionSpawnRejection
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest
import io.github.stream29.kodex.rpc.models.SessionSpawnResult
import io.github.stream29.kodex.rpc.server.BackendServices
import io.github.stream29.kodex.rpc.server.defaultBackendSettings
import io.github.stream29.kodex.rpc.server.withBackendServicesWithPersistence
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.files.Path
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.schema.json.ObjectPropertyDefinition
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.Base64
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Clock

internal data class Stage404PgEnv(
    val host: String,
    val port: Int,
    val db: String,
    val user: String,
    val password: String,
    val roUser: String,
    val roPassword: String,
)

internal fun loadStage404PgEnvOrNull(): Stage404PgEnv? {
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
    return Stage404PgEnv(
        host = host,
        port = env("KODEX_TEST_CLOUD_PG_PORT", "KODEX_TEST_PG_PORT", "5432").toInt(),
        db = env("KODEX_TEST_CLOUD_PG_DB", "KODEX_TEST_PG_DB", "kodex_test"),
        user = env("KODEX_TEST_CLOUD_PG_USER", "KODEX_TEST_PG_USER", "postgres"),
        password = env("KODEX_TEST_CLOUD_PG_PASSWORD", "KODEX_TEST_PG_PASSWORD", "postgres"),
        roUser = env("KODEX_TEST_CLOUD_PG_RO_USER", "KODEX_TEST_PG_RO_USER", "kodex_sql_ro"),
        roPassword = env("KODEX_TEST_CLOUD_PG_RO_PASSWORD", "KODEX_TEST_PG_RO_PASSWORD", "kodex_ro_pass"),
    )
}

private val Stage404Json = Json { ignoreUnknownKeys = true }

private object Stage404StubLoginClient : OpenAiLoginClient {
    override fun authorizationUrl(request: OpenAiLoginAuthorization): String = error("Unused")
    override suspend fun exchangeAuthorizationCode(
        request: OpenAiAuthorizationCodeExchange,
    ): OpenAiLoginResult<OpenAiSubscriptionTokens> = error("Unused")

    override suspend fun refreshSubscriptionTokens(
        refreshToken: String,
    ): OpenAiLoginResult<OpenAiSubscriptionTokenRefresh> = error("Unused")
}

private suspend fun withIsolatedStage404Schema(
    env: Stage404PgEnv,
    block: suspend (PostgresDatabase, String) -> Unit,
) {
    val schemaName = "stage404_${Random.nextLong().toULong().toString(16)}"
    val adminConfig = PostgresConfig(
        host = env.host,
        port = env.port,
        database = env.db,
        schema = "public",
        sslMode = PostgresSslMode.Disable,
    )
    val appCreds = PostgresCredentials(env.user, env.password)
    val roCreds = PostgresCredentials(env.roUser, env.roPassword)
    PostgresDatabase.open(adminConfig, appCreds).use { adminDb ->
        adminDb.transaction {
            exec("""CREATE SCHEMA "$schemaName"""")
        }
    }
    try {
        val isolatedConfig = adminConfig.copy(schema = schemaName)
        PostgresDatabase.open(isolatedConfig, appCreds, roCreds).use { database ->
            ensureKodexCloudPostgresSchema(database)
            grantReadOnlySqlRole(database, env.roUser, enforceReadOnlyRole = false)
            block(database, schemaName)
        }
    } finally {
        runCatching {
            PostgresDatabase.open(adminConfig, appCreds).use { adminDb ->
                adminDb.transaction {
                    exec("""DROP SCHEMA IF EXISTS "$schemaName" CASCADE""")
                }
            }
        }
    }
}

internal suspend fun withStage404LiveServer(
    env: Stage404PgEnv,
    hubConfig: EnvironmentHubConfig = EnvironmentHubConfig(),
    onTerminalExited: (suspend (EnvironmentTerminalExitedEvent) -> Unit)? = null,
    useRedisTurns: Boolean = false,
    block: suspend (
        database: PostgresDatabase,
        tokenStore: PostgresDeviceTokenStore,
        services: BackendServices,
        handle: CloudBackendHandle,
        httpClient: HttpClient,
        baseHttp: String,
        baseWs: String,
    ) -> Unit,
) {
    val tempRoot = Files.createTempDirectory("kodex-stage404-").toFile()
    try {
        withIsolatedStage404Schema(env) { database, _ ->
            val tokenStore = PostgresDeviceTokenStore(database)
            val oauthHub = CloudOAuthCallbackHub()
            val sharedRedis = System.getenv("KODEX_TEST_CLOUD_REDIS_URI")?.takeIf { it.isNotBlank() }?.let {
                SharedRedisClient.open(RedisConnectionConfig(uri = it))
            }
            val environmentBridge = CloudEnvironmentRuntimeBridge(dispatcher = database.ioDispatcher, sharedRedis = sharedRedis)
            val turnPrefix = if (useRedisTurns) "kodex:catalog-test:${UUID.randomUUID()}"
                else CloudBackendServerConfig.DefaultTurnKeyPrefix
            val turnStore = if (useRedisTurns) {
                RedisTurnStore(checkNotNull(sharedRedis), keyPrefix = turnPrefix, leaseTtlMs = 60_000)
            } else InMemoryTurnStore()
            try {
            withBackendServicesWithPersistence(
                home = Path(File(tempRoot, "home").absolutePath),
                codexHome = Path(File(tempRoot, "codex").absolutePath),
                agentsHome = Path(File(tempRoot, "agents").absolutePath),
                defaults = defaultBackendSettings().copy(
                    sessionTitle = SessionTitleSettings(enabled = false),
                    newSession = KodexNewSessionSettings(model = OpenAiModelId("test-model")),
                ),
                createLoginClient = { Stage404StubLoginClient },
                createClient = {
                    mockOpenAiClient {
                        listModels { OpenAiResult.Success(ModelsResponse(emptyList())) }
                    }
                },
                turnStore = turnStore,
                mcpRuntime = environmentBridge.cloudMcpRuntime(tokenStore),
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
                var liveUrl = ""
                val customHub = if (onTerminalExited != null) {
                    EnvironmentConnectionHub(
                        tokenStore = tokenStore,
                        config = hubConfig,
                        backendUrlProvider = { liveUrl },
                        onTerminalExited = onTerminalExited,
                    )
                } else {
                    null
                }
                val serverConfig = CloudBackendServerConfig(
                    host = "127.0.0.1",
                    port = 0,
                    insecureHttp = true,
                    environmentHub = hubConfig,
                    turnKeyPrefix = turnPrefix,
                )
                withCloudBackendServer(
                    config = serverConfig,
                    database = database,
                    tokenStore = tokenStore,
                    services = services,
                    oauthCallbackHub = oauthHub,
                    checkRedisReady = { sharedRedis?.ping() ?: true },
                    checkTurnWakeupWorkerReady = { true },
                    environmentHub = customHub,
                    environmentBridge = environmentBridge,
                    sharedRedis = sharedRedis,
                ) { handle ->
                    val baseHttp = "http://127.0.0.1:${handle.boundPort}"
                    val baseWs = "ws://127.0.0.1:${handle.boundPort}"
                    liveUrl = baseHttp
                    val httpClient = HttpClient(CIO) {
                        followRedirects = false
                        install(WebSockets)
                    }
                    try {
                        block(database, tokenStore, services, handle, httpClient, baseHttp, baseWs)
                    } finally {
                        httpClient.close()
                    }
                }
            }
            } finally {
                sharedRedis?.close()
                turnStore.close()
            }
        }
    } finally {
        tempRoot.deleteRecursively()
    }
}

private suspend fun DefaultClientWebSocketSession.sendControlFrame(frame: EnvironmentControlFrame) {
    send(Frame.Text(EnvironmentControlJson.encodeToString(EnvironmentControlFrame.serializer(), frame)))
}

private suspend fun DefaultClientWebSocketSession.receiveNextControlFrameUnbounded(): EnvironmentControlFrame {
    while (true) {
        val frame = incoming.receive()
        if (frame is Frame.Text) {
            return EnvironmentControlJson.decodeFromString(
                EnvironmentControlFrame.serializer(),
                frame.readText(),
            )
        }
    }
}

private suspend fun DefaultClientWebSocketSession.receiveControlFrame(timeoutMs: Long = 5_000L): EnvironmentControlFrame =
    withTimeout(timeoutMs) { receiveNextControlFrameUnbounded() }

private suspend fun DefaultClientWebSocketSession.receiveNextNonHeartbeatFrame(
    timeoutMs: Long = 5_000L,
): EnvironmentControlFrame = withTimeout(timeoutMs) {
    while (true) {
        val frame = receiveNextControlFrameUnbounded()
        if (frame !is EnvironmentControlFrame.Heartbeat) {
            return@withTimeout frame
        }
    }
    @Suppress("UNREACHABLE_CODE")
    error("Unreachable")
}

private suspend fun DefaultClientWebSocketSession.receiveNextNonHeartbeatFrameOrNull(
    timeoutMs: Long = 250L,
): EnvironmentControlFrame? = withTimeoutOrNull(timeoutMs) {
    while (true) {
        val frame = receiveNextControlFrameUnbounded()
        if (frame !is EnvironmentControlFrame.Heartbeat) {
            return@withTimeoutOrNull frame
        }
    }
    @Suppress("UNREACHABLE_CODE")
    null
}

private suspend fun connectAgentAndWelcome(
    httpClient: HttpClient,
    baseWs: String,
    token: String,
    hello: EnvironmentControlFrame.AgentHello,
): Pair<DefaultClientWebSocketSession, EnvironmentControlFrame.BackendWelcome> {
    val socket = httpClient.webSocketSession(
        urlString = "$baseWs$AgentConnectWebSocketPath",
        block = { header(HttpHeaders.Authorization, "Bearer $token") },
    )
    socket.sendControlFrame(hello)
    val reply = socket.receiveControlFrame()
    val welcome = assertIs<EnvironmentControlFrame.BackendWelcome>(reply)
    return socket to welcome
}

private suspend fun DefaultClientWebSocketSession.replyToDirectoryValidation(
    expectedPath: String,
    result: EnvironmentOperationResult.DirectoryValidation,
) {
    val call = assertIs<EnvironmentControlFrame.DispatchCall>(receiveNextNonHeartbeatFrame())
    assertEquals(EnvironmentOperation.ValidateDirectory(expectedPath), call.operation)
    assertTrue(call.injectedEnv.isEmpty())
    sendControlFrame(
        EnvironmentControlFrame.CallResult(
            callId = call.callId,
            generation = call.generation,
            outcome = EnvironmentCallOutcome.Succeeded(result),
        ),
    )
}

private suspend fun <T> DefaultClientWebSocketSession.withDirectoryValidation(
    expectedPath: String,
    result: EnvironmentOperationResult.DirectoryValidation,
    request: suspend () -> T,
): T = coroutineScope {
    val response = async { request() }
    replyToDirectoryValidation(expectedPath, result)
    response.await()
}

val cloudRemoteDispatchUnitTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("formatRemoteCallFailureForAgent explicitly distinguishes FAILED_NOT_DISPATCHED vs FAILED_DISCONNECTED_UNKNOWN_OUTCOME") {
        val envId = EnvironmentId("env-unit-1")

        for (reason in NotDispatchedReason.entries) {
            val state = RemoteCallState.FailedNotDispatched(reason = reason, message = "reason=$reason")
            val msg = formatRemoteCallFailureForAgent(envId, state)
            assertFalse(state.sideEffectsPossible)
            assertTrue(msg.contains("FAILED_NOT_DISPATCHED"), "Missing FAILED_NOT_DISPATCHED in: $msg")
            assertTrue(msg.contains("no side effects occurred"), "Missing no-side-effects assurance in: $msg")
            assertTrue(msg.contains(envId.value))
        }

        for (reason in DisconnectReason.entries) {
            val state = RemoteCallState.FailedDisconnectedUnknownOutcome(
                generation = ConnectionGeneration(3L),
                reason = reason,
                message = "dropped",
            )
            val msg = formatRemoteCallFailureForAgent(envId, state)
            assertTrue(state.sideEffectsPossible)
            assertTrue(msg.contains("FAILED_DISCONNECTED_UNKNOWN_OUTCOME"), "Missing code in: $msg")
            assertTrue(msg.contains("generation 3"), "Missing generation in: $msg")
            assertTrue(msg.contains("side effects MAY have occurred"), "Missing side-effect warning in: $msg")
            assertTrue(msg.contains(reason.name), "Missing reason in: $msg")
        }

        val toolErr = formatRemoteCallFailureForAgent(
            envId,
            RemoteCallState.FailedToolError(message = "patch conflict", code = "PATCH_FAILED"),
        )
        assertTrue(toolErr.contains("FAILED_TOOL_ERROR") && toolErr.contains("PATCH_FAILED"))

        val cancelled = formatRemoteCallFailureForAgent(
            envId,
            RemoteCallState.CancelledByBackend(reason = "user aborted"),
        )
        assertTrue(cancelled.contains("CANCELLED_BY_BACKEND") && cancelled.contains("user aborted"))
    }

    test("EnvironmentHubConfig validation and CLI role/env subcommands work without Docker") {
        val defaults = EnvironmentHubConfig()
        assertEquals(15_000L, defaults.heartbeatIntervalMillis)
        assertEquals(40_000L, defaults.deadTimeoutMillis)
        assertEquals(900L, defaults.agentCliTokenTtlSeconds)

        assertFailsWith<IllegalArgumentException> {
            EnvironmentHubConfig(heartbeatIntervalMillis = 0L)
        }
        assertFailsWith<IllegalArgumentException> {
            EnvironmentHubConfig(heartbeatIntervalMillis = 500L, deadTimeoutMillis = 500L)
        }
        assertFailsWith<IllegalArgumentException> {
            EnvironmentHubConfig(agentCliTokenTtlSeconds = -1L)
        }

        assertEquals(TokenRole.FrontendClient, parseCliTokenRole("frontend"))
        assertEquals(TokenRole.FrontendClient, parseCliTokenRole("FrontendClient"))
        assertEquals(TokenRole.EnvironmentAgent, parseCliTokenRole("agent"))
        assertEquals(TokenRole.EnvironmentAgent, parseCliTokenRole("ENVIRONMENTAGENT"))
        assertFailsWith<IllegalArgumentException> { parseCliTokenRole("agentcli") }
        assertFailsWith<IllegalArgumentException> { parseCliTokenRole("admin") }

        val cli = buildCloudBackendCli()
        val subcommandNames = cli.registeredSubcommandNames().toSet()
        assertTrue("token" in subcommandNames)
        assertTrue("env" in subcommandNames)
    }
}

val cloudRemoteDispatchIntegrationTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("a connected daemon's invalid context root and 2 MiB cap remain explicit failures") {
        val env = loadStage404PgEnvOrNull() ?: return@test
        withTimeout(30.seconds) {
            withStage404LiveServer(env) { _, tokens, _, handle, http, baseHttp, _ ->
                val id = EnvironmentId("context-error-daemon")
                val token = tokens.createToken("context-error", TokenRole.EnvironmentAgent, id)
                val errorsByPath = mapOf(
                    "/invalid" to "Invalid context root",
                    "/too-large" to "Encoded context scan exceeds the 2 MiB cap",
                )
                withTrackOneCloudTestDaemon(baseHttp, handle, id, token.plaintextToken, httpClient = http,
                    handleOperation = { operation ->
                        if (operation is EnvironmentOperation.ScanEnvironmentContext) {
                            error(errorsByPath.getValue(operation.workingDirectory))
                        }
                        null
                    },
                ) {
                    val bridge = CloudEnvironmentRuntimeBridge(initialHub = handle.environmentHub)
                    for ((cwd, expected) in errorsByPath) {
                        val failure = assertFailsWith<IllegalStateException> {
                            bridge.provideRemoteContext(AgentId(0), id.value, cwd, AgentContextSourceSettings())
                        }
                        assertTrue(expected in failure.message.orEmpty(), failure.message)
                    }
                }
            }
        }
    }

    test("set_cwd validates on the chosen daemon, commits canonical paths and retires old managed terminals") {
        val env = loadStage404PgEnvOrNull() ?: return@test
        withTimeout(40.seconds) {
            withStage404LiveServer(env) { _, tokens, services, handle, http, baseHttp, _ ->
                val a = EnvironmentId("set-cwd-a")
                val b = EnvironmentId("set-cwd-b")
                val tokenA = tokens.createToken("set-cwd-a", TokenRole.EnvironmentAgent, a)
                val tokenB = tokens.createToken("set-cwd-b", TokenRole.EnvironmentAgent, b)
                val closed = CompletableDeferred<EnvironmentOperation.CloseShellSession>()
                withTrackOneCloudTestDaemon(baseHttp, handle, a, tokenA.plaintextToken, httpClient = http,
                    handleOperation = { operation ->
                        when (operation) {
                            is EnvironmentOperation.ValidateDirectory -> {
                                val resolved = mapOf("/start" to "/start", "/start/child" to "/canonical/child",
                                    "/absolute" to "/absolute", "~" to "/home/a")[operation.path]
                                EnvironmentOperationResult.DirectoryValidation(resolved != null, resolved)
                            }
                            is EnvironmentOperation.ExecCommand -> {
                                assertEquals("/home/a", operation.workingDirectory)
                                EnvironmentOperationResult.ShellOutput(1, "first-terminal", "A", null, true)
                            }
                            is EnvironmentOperation.CloseShellSession -> {
                                closed.complete(operation)
                                EnvironmentOperationResult.ShellOutput(1, "first-terminal", "", 0, false)
                            }
                            else -> null
                        }
                    },
                ) {
                    val id = services.global.createSession("/start", a.value)
                    val owner = services.sessionRepository.open(id)
                    val storage = assertIs<PostgresAgentStorage>(owner.storage)
                    val bridge = CloudEnvironmentRuntimeBridge(initialHub = handle.environmentHub)
                    val (tools, execClient) = bridge.createRemoteToolSet(owner.runtime, owner.runtime.invocationId, a.value, Clock.System)
                    val tool = tools.single { it.spec == SetCwdSpec }
                    suspend fun callSetCwd(arguments: JsonObject): StableJsonTool =
                        assertIs(tool.handle(PendingFunctionToolCall(
                            callId = "call-set-cwd",
                            name = "set_cwd",
                            arguments = arguments,
                        )))
                    suspend fun setCwd(cwd: String): StableJsonTool =
                        callSetCwd(buildJsonObject { put("cwd", cwd) })
                    suspend fun assertRejectedArgs(arguments: JsonObject, error: String) {
                        val before = storage.getWorkspace()
                        val index = storage.latestIndex()
                        val result = callSetCwd(arguments)
                        assertEquals(false, result.success)
                        assertTrue(result.result.jsonObject.getValue("error").jsonPrimitive.content.contains(error))
                        assertEquals(before, storage.getWorkspace())
                        assertEquals(index, storage.latestIndex())
                    }
                    suspend fun assertRejected(cwd: String, error: String) {
                        assertRejectedArgs(buildJsonObject { put("cwd", cwd) }, error)
                    }
                    val envAName = "Cloud test daemon ${a.value}"
                    val envBName = "Cloud test daemon ${b.value}"
                    try {
                        for ((path, canonical) in listOf("child" to "/canonical/child", "/absolute" to "/absolute", "~" to "/home/a")) {
                            val before = storage.getWorkspace().cwd
                            val result = setCwd("$envAName:$path")
                            assertEquals(true, result.success)
                            assertEquals(buildJsonObject {
                                put("previous_workspace", buildJsonObject {
                                    put("environment_id", a.value)
                                    put("path", before)
                                })
                                put("workspace", buildJsonObject {
                                    put("environment_id", a.value)
                                    put("path", canonical)
                                })
                            }, result.result)
                        }
                        assertRejectedArgs(buildJsonObject {
                            put("path", "/absolute")
                            put("environment_id", a.value)
                        }, "<env_name>:<path>")
                        assertRejected("no-colon", "<env_name>:<path>")
                        assertRejected("missing-env:/absolute", "registered with that exact name")
                        assertRejected("$envAName:/missing", "does not exist or is not a directory")
                        // Register B, disconnect it and verify it cannot be selected until it is online.
                        withTrackOneCloudTestDaemon(baseHttp, handle, b, tokenB.plaintextToken, httpClient = http) { }
                        services.global.getEnvironmentsFlow().first { list -> list.any {
                            it.environmentId == b && it.status == EnvironmentStatus.Offline
                        } }
                        assertRejected("$envBName:/new", "offline")

                        val exec = ExecCommandArguments("printf ok", "Check daemon", yieldTimeMillis = 1000)
                        val oldId = checkNotNull(execClient.execCommand(exec).terminalId)
                        val oldTerminal = execClient.activeSessions.value.values.single { it.terminalId == oldId }
                        withTrackOneCloudTestDaemon(baseHttp, handle, b, tokenB.plaintextToken, httpClient = http,
                            handleOperation = { op ->
                                when (op) {
                                    is EnvironmentOperation.ValidateDirectory ->
                                        EnvironmentOperationResult.DirectoryValidation(op.path == "~/new", "/home/b/new".takeIf { op.path == "~/new" })
                                    is EnvironmentOperation.ExecCommand -> {
                                        assertEquals("/home/b/new", op.workingDirectory)
                                        EnvironmentOperationResult.ShellOutput(1, "second-terminal", "B", null, true)
                                    }
                                    is EnvironmentOperation.CloseShellSession ->
                                        EnvironmentOperationResult.ShellOutput(1, "second-terminal", "", 0, false)
                                    else -> null
                                }
                            },
                        ) {
                            assertRejected("$envBName:child", "require an absolute path or ~")
                            val result = setCwd("$envBName:~/new")
                            assertEquals(true, result.success)
                            assertEquals(buildJsonObject {
                                put("previous_workspace", buildJsonObject {
                                    put("environment_id", a.value)
                                    put("path", "/home/a")
                                })
                                put("workspace", buildJsonObject {
                                    put("environment_id", b.value)
                                    put("path", "/home/b/new")
                                })
                            }, result.result)
                            assertEquals(PostgresAgentWorkspace(b.value, "/home/b/new"), storage.getWorkspace())
                            assertNotNull(oldTerminal.unavailableReason)
                            assertFailsWith<UnifiedExecToolException> { oldTerminal.writeStdin("ignored", false) }
                            assertEquals("first-terminal", closed.await().registrationNonce)
                            val newTerminal = execClient.execCommand(exec)
                            assertEquals("B", newTerminal.output)
                            assertNotEquals(oldId, assertNotNull(newTerminal.terminalId))
                            assertTrue(services.global.revokeEnvironment(a))
                            assertRejected("$envAName:/start", "revoked")
                            execClient.close()
                        }
                    } finally {
                        execClient.close()
                    }
                }
            }
        }
    }

    test("workspace change rejects a stale captured workspace without retiring terminals") {
        val env = loadStage404PgEnvOrNull() ?: return@test
        withTimeout(30.seconds) {
            withStage404LiveServer(env) { _, tokens, services, handle, http, baseHttp, _ ->
                val a = EnvironmentId("workspace-race-a")
                val b = EnvironmentId("workspace-race-b")
                val tokenA = tokens.createToken("workspace-race-a", TokenRole.EnvironmentAgent, a)
                val tokenB = tokens.createToken("workspace-race-b", TokenRole.EnvironmentAgent, b)
                val validating = CompletableDeferred<Unit>()
                val finishValidation = CompletableDeferred<Unit>()
                withTrackOneCloudTestDaemon(baseHttp, handle, a, tokenA.plaintextToken, httpClient = http) {
                    withTrackOneCloudTestDaemon(baseHttp, handle, b, tokenB.plaintextToken, httpClient = http,
                        handleOperation = { operation ->
                            if (operation is EnvironmentOperation.ValidateDirectory && operation.path == "/slow") {
                                validating.complete(Unit)
                                finishValidation.await()
                                EnvironmentOperationResult.DirectoryValidation(true, "/canonical/slow")
                            } else {
                                null
                            }
                        },
                    ) {
                        val id = services.global.createSession("/start", a.value)
                        val owner = services.sessionRepository.open(id)
                        val state = owner.runtime
                        val storage = assertIs<PostgresAgentStorage>(owner.storage)
                        val bridge = CloudEnvironmentRuntimeBridge(initialHub = handle.environmentHub)
                        val initial = state.captureWorkspace()
                        val retired = mutableListOf<EnvironmentId>()
                        val stale = async {
                            assertFailsWith<WorkspaceChangeRejected> {
                                bridge.changeWorkspace(state, initial, "/slow", b, Clock.System) { retired.add(it) }
                            }
                        }
                        validating.await()
                        val winner = bridge.changeWorkspace(state, initial, "next", null, Clock.System) { retired.add(it) }
                        val current = PostgresAgentWorkspace(a.value, "/start/next")
                        assertEquals(initial, winner.previous)
                        assertEquals(current, winner.updated)
                        val winningIndex = storage.latestIndex()
                        finishValidation.complete(Unit)
                        val rejected = stale.await()
                        assertEquals(SetCwdFailure.WorkspaceChanged, rejected.reason)
                        assertEquals(SetCwdFailure.WorkspaceChanged.description, rejected.message)
                        assertEquals(current, storage.getWorkspace())
                        assertEquals(winningIndex, storage.latestIndex())
                        assertEquals(emptyList(), retired)
                    }
                }
            }
        }
    }

    test("set_cwd omits the previous display name when the previous environment has no descriptor") {
        val env = loadStage404PgEnvOrNull() ?: return@test
        withTimeout(30.seconds) {
            withStage404LiveServer(env) { _, tokens, services, handle, http, baseHttp, _ ->
                val target = EnvironmentId("workspace-known-daemon")
                val token = tokens.createToken("workspace-known-daemon", TokenRole.EnvironmentAgent, target)
                withTrackOneCloudTestDaemon(baseHttp, handle, target, token.plaintextToken, httpClient = http) {
                    val id = services.global.createSession("/start", target.value)
                    val owner = services.sessionRepository.open(id)
                    val state = owner.runtime
                    val storage = assertIs<PostgresAgentStorage>(owner.storage)
                    val known = state.captureWorkspace()
                    // Seed a legacy binding with no registered descriptor so recovery must not invent a name.
                    val unmapped = known.copy(environmentId = "unmapped-daemon")
                    state.modify {
                        assertTrue(storage.compareAndSetWorkspace(known, unmapped, Clock.System.now()))
                    }
                    val bridge = CloudEnvironmentRuntimeBridge(initialHub = handle.environmentHub)
                    val tool = bridge.createSetCwdTool(state, Clock.System, assertIs(state.unifiedExecToolClient))
                    val result = assertIs<StableJsonTool>(tool.handle(PendingFunctionToolCall(
                        callId = "call-recover",
                        name = "set_cwd",
                        arguments = buildJsonObject {
                            put("cwd", "Cloud test daemon ${target.value}:/recovered")
                        },
                    )))
                    assertEquals(true, result.success)
                    assertEquals(buildJsonObject {
                        put("previous_workspace", buildJsonObject {
                            put("environment_id", unmapped.environmentId)
                            put("path", "/start")
                        })
                        put("workspace", buildJsonObject {
                            put("environment_id", target.value)
                            put("path", "/recovered")
                        })
                    }, result.result)
                }
            }
        }
    }

    test("HTTP workspace endpoints support same-path cross-env switch, baseline conflict, subagent guard, terminal retirement, and ApplicationViewModel binding") {
        val env = loadStage404PgEnvOrNull() ?: return@test
        withTimeout(60.seconds) {
            withStage404LiveServer(env) { _, tokens, services, handle, http, baseHttp, _ ->
                val a = EnvironmentId("ws-http-a")
                val b = EnvironmentId("ws-http-b")
                val feToken = tokens.createToken("ws-http-fe", TokenRole.FrontendClient)
                val tokenA = tokens.createToken("ws-http-a", TokenRole.EnvironmentAgent, a)
                val tokenB = tokens.createToken("ws-http-b", TokenRole.EnvironmentAgent, b)
                val sharedDir = "/shared/repo"
                val childDir = "/shared/repo/child"
                val dirs = setOf("/start", sharedDir, childDir)
                suspend fun handleWsOp(tag: String, op: EnvironmentOperation): EnvironmentOperationResult? = when (op) {
                    is EnvironmentOperation.ValidateDirectory ->
                        if (op.path in dirs) EnvironmentOperationResult.DirectoryValidation(true, op.path)
                        else EnvironmentOperationResult.DirectoryValidation(false, null, "missing ${op.path}")
                    is EnvironmentOperation.ListDirectories ->
                        EnvironmentOperationResult.DirectoryListing(op.path.orEmpty(), "/", listOf(childDir))
                    is EnvironmentOperation.ExecCommand ->
                        EnvironmentOperationResult.ShellOutput(
                            sessionId = if (tag == "A") 1 else 2,
                            registrationNonce = "ws-term-$tag",
                            output = tag,
                            exitCode = null,
                            running = true,
                            totalBytes = 1uL,
                        )
                    else -> null
                }
                withTrackOneCloudTestDaemon(baseHttp, handle, a, tokenA.plaintextToken, httpClient = http,
                    handleOperation = { op -> handleWsOp("A", op) },
                ) {
                    withTrackOneCloudTestDaemon(baseHttp, handle, b, tokenB.plaintextToken, httpClient = http,
                        handleOperation = { op -> handleWsOp("B", op) },
                    ) {
                        val rootId: Pair<AgentId, AgentId> = withTestBearerBusiness(baseHttp, feToken.plaintextToken) { ports ->
                            val created = ports.global.createSession(sharedDir, a.value)
                            ports.agent.keepAgentAlive(created)
                            val initial = ports.agent.getWorkspace(created)
                            assertEquals(AgentWorkspaceSnapshot(a.value, sharedDir), initial)

                            // Start a live terminal on environment A; cross-env switch must retire it.
                            val owner = checkNotNull(services.sessionRepository.openSessions.value[created])
                            val execClient = assertIs<RemoteUnifiedExecClient>(owner.runtime.unifiedExecToolClient)
                            val termA = execClient.execCommand(ExecCommandArguments("cat", "ws-term-a", yieldTimeMillis = 5))
                            val termAId = assertNotNull(termA.terminalId)
                            val oldTerminal = execClient.activeSessions.value.values.single { it.terminalId == termAId }

                            // Same logical path across environment A -> B succeeds atomically and moves group.
                            val switched = assertIs<AgentWorkspaceUpdateResult.Updated>(
                                ports.agent.compareAndSetWorkspace(
                                    created,
                                    initial,
                                    AgentWorkspaceSnapshot(b.value, sharedDir),
                                ),
                            )
                            assertEquals(AgentWorkspaceSnapshot(b.value, sharedDir), switched.workspace)
                            assertEquals(AgentWorkspaceSnapshot(b.value, sharedDir), ports.agent.getWorkspace(created))
                            val groups = ports.global.listSessionGroups()
                            assertTrue(groups.any { it.environmentId == b.value && it.cwd == sharedDir })
                            assertFalse(groups.any { it.environmentId == a.value && it.cwd == sharedDir })
                            assertFailsWith<UnifiedExecToolException> {
                                oldTerminal.writeStdin("after-switch", false)
                            }

                            // Stale baseline conflict rejects cleanly without mutation.
                            val stale = assertIs<AgentWorkspaceUpdateResult.Rejected>(
                                ports.agent.compareAndSetWorkspace(
                                    created,
                                    initial,
                                    AgentWorkspaceSnapshot(a.value, sharedDir),
                                ),
                            )
                            assertEquals(AgentWorkspaceRejection.BaselineMismatch, stale.reason)
                            assertEquals(AgentWorkspaceSnapshot(b.value, sharedDir), ports.agent.getWorkspace(created))

                            // Subagent cannot switch environments even with forged baseline, but can change cwd within B.
                            val parentOwner = checkNotNull(services.sessionRepository.openSessions.value[created])
                            val spawned = assertIs<SubagentSpawnResult.Created>(
                                ports.agent.spawnSubagent(
                                    SubagentSpawnRequest(
                                        source = io.github.stream29.kodex.rpc.models.SessionSpawnSource(
                                            created,
                                            parentOwner.runtime.invocationId,
                                        ),
                                        message = "child task",
                                        name = "worker",
                                    ),
                                ),
                            )
                            val childId = spawned.agentId
                            val childInitial = ports.agent.getWorkspace(childId)
                            assertEquals(AgentWorkspaceSnapshot(b.value, sharedDir), childInitial)
                            val crossChild = assertIs<AgentWorkspaceUpdateResult.Rejected>(
                                ports.agent.compareAndSetWorkspace(
                                    childId,
                                    childInitial,
                                    AgentWorkspaceSnapshot(a.value, sharedDir),
                                ),
                            )
                            assertEquals(AgentWorkspaceRejection.ChildEnvironmentChangeForbidden, crossChild.reason)
                            val forgedChild = assertIs<AgentWorkspaceUpdateResult.Rejected>(
                                ports.agent.compareAndSetWorkspace(
                                    childId,
                                    AgentWorkspaceSnapshot(a.value, sharedDir),
                                    AgentWorkspaceSnapshot(a.value, sharedDir),
                                ),
                            )
                            assertEquals(AgentWorkspaceRejection.ChildEnvironmentChangeForbidden, forgedChild.reason)
                            val sameEnvChild = assertIs<AgentWorkspaceUpdateResult.Updated>(
                                ports.agent.compareAndSetWorkspace(
                                    childId,
                                    childInitial,
                                    AgentWorkspaceSnapshot(b.value, childDir),
                                ),
                            )
                            assertEquals(AgentWorkspaceSnapshot(b.value, childDir), sameEnvChild.workspace)
                            assertEquals(AgentWorkspaceSnapshot(b.value, sharedDir), ports.agent.getWorkspace(created))

                            created to childId
                        }

                        // Verify shared ApplicationViewModel + httpFrontendServices UI binding end-to-end.
                        val (sessionId, childId) = rootId
                        withTestBearerBusiness(baseHttp, feToken.plaintextToken) { ports ->
                            withFrontendApplication(httpFrontendServices(ports.http), backendUrl = baseHttp) { frontend ->
                                val app = frontend.viewModel
                                app.newSession.environments.first { list ->
                                    list.any { it.environmentId == a && it.status == EnvironmentStatus.Online } &&
                                        list.any { it.environmentId == b && it.status == EnvironmentStatus.Online }
                                }
                                val sessionTab = app.openSession(sessionId)
                                val rootAgent = withTimeout(10.seconds) {
                                    sessionTab.rootAgent.filterNotNull().first()
                                }
                                assertEquals(
                                    AgentWorkspaceSnapshot(b.value, sharedDir),
                                    withTimeout(10.seconds) { rootAgent.workspace.filterNotNull().first() },
                                )
                                val rootPopup = checkNotNull(
                                    app.openAgentWorkingDirectoryPopup(AgentPageActionTarget(sessionTab, rootAgent) { true }),
                                )
                                val rootWsPicker = assertIs<WorkspaceDirectoryViewModel>(rootPopup.viewModel)
                                assertTrue(rootWsPicker.canChangeEnvironment)
                                rootWsPicker.chooseEnvironment(a.value)
                                assertTrue(rootWsPicker.select(rootWsPicker.picker, sharedDir))
                                assertEquals(
                                    AgentWorkspaceSnapshot(a.value, sharedDir),
                                    withTimeout(10.seconds) {
                                        rootAgent.workspace.first { it == AgentWorkspaceSnapshot(a.value, sharedDir) }
                                    },
                                )
                                assertEquals(a, rootAgent.environment.value?.environmentId)

                                val childTab = app.openAgent(childId)
                                val childAgent = withTimeout(10.seconds) {
                                    childTab.agent.filterNotNull().first()
                                }
                                assertEquals(
                                    AgentWorkspaceSnapshot(a.value, childDir),
                                    withTimeout(10.seconds) { childAgent.workspace.filterNotNull().first() },
                                )
                                val childPopup = checkNotNull(
                                    app.openAgentWorkingDirectoryPopup(AgentPageActionTarget(childTab, childAgent) { true }),
                                )
                                val childWsPicker = assertIs<WorkspaceDirectoryViewModel>(childPopup.viewModel)
                                assertFalse(childWsPicker.canChangeEnvironment)
                            }
                        }
                    }
                }
            }
        }
    }

    test("PG identity, schema upgrade idempotency, role-scoped token constraints, and environment revocation cascade") {
        val env = loadStage404PgEnvOrNull() ?: return@test
        withTimeout(60.seconds) {
            withIsolatedStage404Schema(env) { database, _ ->
                val store = PostgresDeviceTokenStore(database)
                val firstId = store.getBackendInstanceId()
                // Calling ensureCloudAuthSchema repeatedly preserves the immutable BackendInstanceId.
                ensureCloudAuthSchema(database)
                assertEquals(firstId, store.getBackendInstanceId())

                // Enforce role-to-environmentId binding invariants: EnvironmentAgent requires boundEnvironmentId;
                // FrontendClient may bind 1:1 to an enrolled EnvironmentId or stay unbound (pure frontend).
                assertFailsWith<IllegalArgumentException> {
                    store.createToken(label = "bad-agent", role = TokenRole.EnvironmentAgent, boundEnvironmentId = null)
                }

                val envId = EnvironmentId("env-pg-unit")
                val frontendTok = store.createToken(label = "fe", role = TokenRole.FrontendClient)
                val pairedFrontendTok = store.createToken(
                    label = "env-client-unit",
                    role = TokenRole.FrontendClient,
                    boundEnvironmentId = envId,
                )
                assertEquals(envId, pairedFrontendTok.record.boundEnvironmentId)
                val agentTok = store.createToken(
                    label = "ag",
                    role = TokenRole.EnvironmentAgent,
                    boundEnvironmentId = envId,
                )
                val cliRegistry = AgentCliCredentialRegistry()
                val cliTok = cliRegistry.issue(
                    hostKey = AgentCliHostKey(
                        agentId = AgentId(77),
                        invocationId = "inv-77",
                        environmentId = envId,
                        connectionGeneration = ConnectionGeneration(1L),
                    ),
                    ttl = 15.minutes,
                )

                assertEquals(TokenRole.FrontendClient, frontendTok.record.role)
                assertNull(frontendTok.record.boundEnvironmentId)
                assertEquals(TokenRole.EnvironmentAgent, agentTok.record.role)
                assertEquals(envId, agentTok.record.boundEnvironmentId)
                assertEquals(envId, cliTok.hostKey.environmentId)
                assertNotNull(cliRegistry.verify(cliTok.plaintextToken))

                val agentCtx = store.verifyTokenContext(agentTok.plaintextToken)
                assertNotNull(agentCtx)
                assertEquals(TokenRole.EnvironmentAgent, agentCtx.role)
                assertEquals(envId, agentCtx.boundEnvironmentId)
                assertFalse(agentCtx.revoked)

                val persisted = store.upsertEnvironment(
                    environmentId = envId,
                    displayName = "Build Box",
                    osPlatform = OsPlatform.Linux,
                    hostname = "build-01",
                    capabilities = EnvironmentCapabilities(),
                )
                assertEquals("Build Box", persisted.displayName)
                assertFalse(store.isEnvironmentRevoked(envId))

                // Revoking environment marks cloud_environments.revoked_at AND revokes all bound tokens!
                assertTrue(store.revokeEnvironment(envId))
                assertTrue(store.isEnvironmentRevoked(envId))

                val revokedAgentCtx = store.verifyTokenContext(agentTok.plaintextToken)
                assertNotNull(revokedAgentCtx)
                assertTrue(revokedAgentCtx.revoked)
                assertNull(store.verifyDeviceToken(agentTok.plaintextToken))
                assertNull(store.verifyDeviceToken(cliTok.plaintextToken))

                // Unrelated FrontendClient token remains unaffected.
                val stillValidFe = store.verifyTokenContext(frontendTok.plaintextToken)
                assertNotNull(stillValidFe)
                assertFalse(stillValidFe.revoked)
            }

            // Also verify seamless upgrade of legacy cloud_device_tokens schema (missing role / bound_environment_id).
            val upgradeSchema = "stage404_upgrade_${Random.nextLong().toULong().toString(16)}"
            val adminConfig = PostgresConfig(
                host = env.host,
                port = env.port,
                database = env.db,
                schema = "public",
                sslMode = PostgresSslMode.Disable,
            )
            val appCreds = PostgresCredentials(env.user, env.password)
            PostgresDatabase.open(adminConfig, appCreds).use { adminDb ->
                adminDb.transaction { exec("""CREATE SCHEMA "$upgradeSchema"""") }
            }
            try {
                PostgresDatabase.open(adminConfig.copy(schema = upgradeSchema), appCreds).use { db ->
                    db.transaction {
                        exec(
                            """
                            CREATE TABLE cloud_device_tokens (
                                token_id TEXT PRIMARY KEY,
                                label TEXT NOT NULL,
                                token_hash TEXT NOT NULL UNIQUE,
                                created_at TIMESTAMPTZ NOT NULL,
                                expires_at TIMESTAMPTZ,
                                revoked_at TIMESTAMPTZ,
                                last_used_at TIMESTAMPTZ
                            )
                            """.trimIndent(),
                        )
                        exec(
                            """
                            INSERT INTO cloud_device_tokens (token_id, label, token_hash, created_at)
                            VALUES ('tok_legacy', 'legacy-client', ?, NOW())
                            """.trimIndent(),
                            listOf(VarCharColumnType() to sha256Hex("kdx_legacy_secret")),
                        )
                    }
                    ensureCloudAuthSchema(db)
                    val upgradedStore = PostgresDeviceTokenStore(db)
                    val legacyCtx = upgradedStore.verifyTokenContext("kdx_legacy_secret")
                    assertNotNull(legacyCtx)
                    assertEquals(TokenRole.FrontendClient, legacyCtx.role)
                    assertNull(legacyCtx.boundEnvironmentId)
                    assertFalse(legacyCtx.revoked)
                }
            } finally {
                runCatching {
                    PostgresDatabase.open(adminConfig, appCreds).use { adminDb ->
                        adminDb.transaction {
                            exec("""DROP SCHEMA IF EXISTS "$upgradeSchema" CASCADE""")
                        }
                    }
                }
            }
        }
    }

    test("Role & handshake security matrix enforces /agent/v1/connect, retired /rpc/v1 426, /api/v1/auth/login, and browser cookie SQL restriction") {
        val env = loadStage404PgEnvOrNull() ?: return@test
        withTimeout(90.seconds) {
            withStage404LiveServer(env) { _, tokenStore, _, handle, httpClient, baseHttp, baseWs ->
                val envId = EnvironmentId("env-sec-matrix")
                val frontendTok = tokenStore.createToken(label = "sec-fe", role = TokenRole.FrontendClient)
                val agentTok = tokenStore.createToken(
                    label = "sec-agent",
                    role = TokenRole.EnvironmentAgent,
                    boundEnvironmentId = envId,
                )
                val cliRegistry = requireNotNull(handle.agentCliRegistry)
                val cliTok = cliRegistry.issue(
                    hostKey = AgentCliHostKey(
                        agentId = AgentId(1),
                        invocationId = "inv-1",
                        environmentId = envId,
                        connectionGeneration = ConnectionGeneration(1L),
                    ),
                )

                // 1. FrontendClient / AgentCli / missing / invalid token rejected on /agent/v1/connect
                assertEquals(
                    HttpStatusCode.Unauthorized,
                    httpClient.get("$baseHttp$AgentConnectWebSocketPath").status,
                )
                assertEquals(
                    HttpStatusCode.Unauthorized,
                    httpClient.get("$baseHttp$AgentConnectWebSocketPath") {
                        header(HttpHeaders.Authorization, "Bearer kdx_nonexistent")
                    }.status,
                )
                assertEquals(
                    HttpStatusCode.Forbidden,
                    httpClient.get("$baseHttp$AgentConnectWebSocketPath") {
                        header(HttpHeaders.Authorization, "Bearer ${frontendTok.plaintextToken}")
                    }.status,
                )
                assertEquals(
                    HttpStatusCode.Forbidden,
                    httpClient.get("$baseHttp$AgentConnectWebSocketPath") {
                        header(HttpHeaders.Authorization, "Bearer ${cliTok.plaintextToken}")
                    }.status,
                )

                // 2. Retired /rpc/v1 rejects both GET and WS upgrade with 426 Upgrade Required;
                //    EnvironmentAgent Bearer token rejected with 403 on /api/ and /api/v1/auth/login;
                //    AgentCli rejected with 403 on /api/v1/auth/session; deleted /api/v1/environments routes return 404.
                assertRpcV1Retired426(httpClient, baseHttp, baseWs) {
                    header(HttpHeaders.Authorization, "Bearer ${frontendTok.plaintextToken}")
                }
                assertRpcV1Retired426(httpClient, baseHttp, baseWs) {
                    header(HttpHeaders.Authorization, "Bearer ${agentTok.plaintextToken}")
                }
                assertEquals(
                    HttpStatusCode.Forbidden,
                    httpClient.get("$baseHttp/api/environments") {
                        header(HttpHeaders.Authorization, "Bearer ${agentTok.plaintextToken}")
                    }.status,
                )
                withTestBearerBusiness(baseHttp, agentTok.plaintextToken) { ports ->
                    val failure = assertFailsWith<BusinessCallException> {
                        ports.global.getEnvironments()
                    }
                    assertEquals(
                        BusinessErrorCode.FORBIDDEN,
                        assertIs<BusinessCallFailure.Reported>(failure.failure).error.code,
                    )
                }
                assertEquals(
                    HttpStatusCode.Forbidden,
                    httpClient.post("$baseHttp/api/v1/auth/login") {
                        contentType(ContentType.Application.Json)
                        setBody(buildJsonObject { put("token", agentTok.plaintextToken) }.toString())
                    }.status,
                )
                assertEquals(
                    HttpStatusCode.Forbidden,
                    httpClient.get("$baseHttp/api/v1/auth/session") {
                        header(HttpHeaders.Authorization, "Bearer ${cliTok.plaintextToken}")
                    }.status,
                )
                assertEquals(
                    HttpStatusCode.NotFound,
                    httpClient.get("$baseHttp/api/v1/environments") {
                        header(HttpHeaders.Authorization, "Bearer ${frontendTok.plaintextToken}")
                    }.status,
                )
                assertEquals(
                    HttpStatusCode.NotFound,
                    httpClient.post("$baseHttp/api/v1/environments/${envId.value}/revoke") {
                        header(HttpHeaders.Authorization, "Bearer ${frontendTok.plaintextToken}")
                    }.status,
                )

                // 3. Browser cookie session rejects queryAgentSql & getAgentSqlSchema with SQL_REQUIRES_OPERATOR_BEARER
                val loginResp = httpClient.post("$baseHttp/api/v1/auth/login") {
                    contentType(ContentType.Application.Json)
                    setBody(buildJsonObject { put("token", frontendTok.plaintextToken) }.toString())
                }
                assertEquals(HttpStatusCode.OK, loginResp.status)
                val cookiePair = loginResp.headers.getAll(HttpHeaders.SetCookie)!!.single().substringBefore(';')
                val sessionResp = httpClient.get("$baseHttp/api/v1/auth/session") {
                    header(HttpHeaders.Cookie, cookiePair)
                }
                assertEquals(HttpStatusCode.OK, sessionResp.status)
                val sessionInfo = Stage404Json.parseToJsonElement(sessionResp.bodyAsText()).jsonObject
                assertTrue(sessionInfo.getValue("authenticated").jsonPrimitive.boolean)
                assertFalse("working_directory" in sessionInfo)

                withTestCookieBusiness(baseHttp, cookiePair) { ports ->
                    assertTrue(ports.global.getSessionCatalog(includeArchived = false).isEmpty())
                    val queryFailure = assertFailsWith<BusinessCallException> {
                        ports.global.queryAgentSql("SELECT 1")
                    }
                    assertEquals(
                        BusinessErrorCode.SQL_REQUIRES_OPERATOR_BEARER,
                        assertIs<BusinessCallFailure.Reported>(queryFailure.failure).error.code,
                    )
                    val schemaFailure = assertFailsWith<BusinessCallException> {
                        ports.global.getAgentSqlSchema()
                    }
                    assertEquals(
                        BusinessErrorCode.SQL_REQUIRES_OPERATOR_BEARER,
                        assertIs<BusinessCallFailure.Reported>(schemaFailure.failure).error.code,
                    )
                }

                // 4. FrontendClient Bearer succeeds on queryAgentSql; AgentCli Bearer is default-denied on queryAgentSql
                withTestBearerBusiness(baseHttp, frontendTok.plaintextToken) { ports ->
                    val sqlRes = ports.global.queryAgentSql("SELECT COUNT(*) AS cnt FROM agents")
                    assertNull(sqlRes.error, "Expected SQL query to succeed for FrontendClient Bearer token: $sqlRes")
                    assertEquals("postgresql", sqlRes.engine)
                }
                // AgentCli credential whose bound Agent/invocation is not live is rejected before role checks.
                withTestBearerBusiness(baseHttp, cliTok.plaintextToken) { ports ->
                    val failure = assertFailsWith<BusinessCallException> {
                        ports.global.queryAgentSql("SELECT COUNT(*) AS cnt FROM agents")
                    }
                    assertEquals(
                        BusinessErrorCode.UNAUTHENTICATED,
                        assertIs<BusinessCallFailure.Reported>(failure.failure).error.code,
                    )
                }

                // 5. Handshake rejections on /agent/v1/connect -> HandshakeRejected + zero registration
                val baseHello = EnvironmentControlFrame.AgentHello(
                    protocolVersion = EnvironmentControlProtocolVersion,
                    expectedBackendInstanceId = handle.backendInstanceId,
                    environmentId = envId,
                    displayName = "Sec Test Host",
                    osPlatform = OsPlatform.Linux,
                    hostname = "sec-host",
                    capabilities = EnvironmentCapabilities(),
                )

                suspend fun assertHandshakeRejected(
                    hello: EnvironmentControlFrame.AgentHello,
                    expectedCode: HandshakeErrorCode,
                ) {
                    val ws = httpClient.webSocketSession(
                        urlString = "$baseWs$AgentConnectWebSocketPath",
                        block = { header(HttpHeaders.Authorization, "Bearer ${agentTok.plaintextToken}") },
                    )
                    try {
                        ws.sendControlFrame(hello)
                        val reply = assertIs<EnvironmentControlFrame.HandshakeRejected>(ws.receiveControlFrame())
                        assertEquals(expectedCode, reply.code)
                        // Socket closes cleanly after rejection
                        assertNull(withTimeoutOrNull(3_000L) { ws.incoming.receiveCatching().getOrNull() })
                    } finally {
                        runCatching { ws.close() }
                    }
                }

                assertHandshakeRejected(
                    hello = baseHello.copy(expectedBackendInstanceId = BackendInstanceId("wrong-backend-id")),
                    expectedCode = HandshakeErrorCode.BACKEND_INSTANCE_MISMATCH,
                )
                assertHandshakeRejected(
                    hello = baseHello.copy(environmentId = EnvironmentId("env-other-unowned")),
                    expectedCode = HandshakeErrorCode.ENVIRONMENT_MISMATCH,
                )
                assertHandshakeRejected(
                    hello = baseHello.copy(protocolVersion = 99),
                    expectedCode = HandshakeErrorCode.UNSUPPORTED_PROTOCOL,
                )

                // Rejected handshakes do not register anything.
                assertTrue(handle.environmentHub.refreshEnvironments().isEmpty())
                assertNull(tokenStore.getEnvironment(envId))
            }
        }
    }

    test("cloud MCP config, push, tool call, reconnect and revoke round-trip over the environment socket") {
        val env = loadStage404PgEnvOrNull() ?: return@test
        withTimeout(45.seconds) {
            withStage404LiveServer(env = env) { _, tokenStore, services, handle, httpClient, _, baseWs ->
                val id = EnvironmentId("mcp-workstation")
                val capabilities = EnvironmentCapabilities(mcpStdio = true)
                val global = services.global
                val initial = global.getSettings()
                val stdio = McpServerConfiguration.Stdio("never-run-in-cloud", id.value)
                val configured = initial.copy(mcpServers = mapOf(
                    "remote" to stdio, "disabled" to stdio.copy(enabled = false),
                ))
                assertFailsWith<IllegalArgumentException> { global.compareAndSetSettings(initial, configured) }
                tokenStore.upsertEnvironment(id, "MCP Workstation", OsPlatform.Linux, "mcp-host", capabilities)
                val agent = tokenStore.createToken("mcp-agent", TokenRole.EnvironmentAgent, id)
                assertTrue(global.compareAndSetSettings(initial, configured))

                suspend fun awaitState(expected: McpClientState) {
                    withTimeout(5.seconds) {
                        global.getMcpServersFlow().first { states ->
                            states.any { it.serverName == "remote" && it.connection == expected }
                        }
                    }
                }
                awaitState(StdioEnvironmentOffline)
                val (socket, welcome) = connectAgentAndWelcome(httpClient, baseWs, agent.plaintextToken,
                    EnvironmentControlFrame.AgentHello(
                        EnvironmentControlProtocolVersion, handle.backendInstanceId, id,
                        "MCP Workstation", OsPlatform.Linux, "mcp-host", capabilities,
                    ),
                )
                try {
                    val sync = assertIs<EnvironmentControlFrame.McpStdioConfigSync>(socket.receiveNextNonHeartbeatFrame())
                    assertEquals(welcome.connectionGeneration, sync.generation)
                    assertEquals(setOf("remote"), sync.servers.keys)
                    awaitState(McpClientState.Initializing)

                    val tool = McpCatalogTool("remote", toolName = "echo", inputSchema = ObjectPropertyDefinition())
                    val state = RemoteStdioMcpState(McpClientState.Healthy, 1, listOf(tool))
                    val push = EnvironmentControlFrame.McpStdioStatePush(sync.generation, sync.revision, mapOf("remote" to state))
                    socket.sendControlFrame(push)
                    awaitState(McpClientState.Healthy)
                    assertEquals(listOf(tool), global.listMcpTools())

                    val described = configured.copy(
                        mcpServers = configured.mcpServers + ("remote" to stdio.copy(description = "Updated description")),
                    )
                    assertTrue(global.compareAndSetSettings(configured, described))
                    val summary = withTimeout(10.seconds) {
                        global.getMcpServersFlow().first { rows ->
                            rows.any { it.serverName == "remote" && it.description == "Updated description" }
                        }.single { it.serverName == "remote" }
                    }
                    assertEquals("Updated description", summary.description)
                    assertEquals(McpClientState.Healthy, summary.connection)

                    coroutineScope {
                        val arguments = buildJsonObject { put("value", "remote-result") }
                        val result = CallToolResult(content = emptyList(), structuredContent = arguments)
                        val call = async { global.callMcpTool("remote", "echo", arguments) }
                        val frame = assertIs<EnvironmentControlFrame.DispatchCall>(socket.receiveNextNonHeartbeatFrame())
                        assertEquals(EnvironmentOperation.McpCallTool("remote", "echo", arguments), frame.operation)
                        socket.sendControlFrame(EnvironmentControlFrame.CallResult(
                            frame.callId, frame.generation,
                            EnvironmentCallOutcome.Succeeded(EnvironmentOperationResult.McpCallToolOutput(result)),
                        ))
                        assertEquals(result, call.await())

                        val reconnect = async { global.reconnectMcpServer("remote") }
                        val reconnectFrame = assertIs<EnvironmentControlFrame.DispatchCall>(socket.receiveNextNonHeartbeatFrame())
                        assertEquals(EnvironmentOperation.McpReconnect("remote"), reconnectFrame.operation)
                        socket.sendControlFrame(EnvironmentControlFrame.CallResult(
                            reconnectFrame.callId, reconnectFrame.generation,
                            EnvironmentCallOutcome.Succeeded(EnvironmentOperationResult.McpReconnectOutput),
                        ))
                        reconnect.await()
                    }

                    val edited = described.copy(mcpServers = described.mcpServers + ("remote" to stdio.copy(command = "new-command")))
                    assertTrue(global.compareAndSetSettings(described, edited))
                    val next = assertIs<EnvironmentControlFrame.McpStdioConfigSync>(socket.receiveNextNonHeartbeatFrame())
                    assertEquals(sync.revision + 1, next.revision, "Only the command change should trigger sync")
                    assertEquals("new-command", next.servers.getValue("remote").command)
                    socket.sendControlFrame(push)
                    awaitState(McpClientState.Initializing)
                    socket.sendControlFrame(push.copy(revision = next.revision))
                    awaitState(McpClientState.Healthy)

                    assertTrue(global.revokeEnvironment(id))
                    awaitState(StdioEnvironmentOffline)
                    assertEquals(listOf(tool), global.listMcpTools())
                    assertEquals(true, global.callMcpTool("remote", "echo", buildJsonObject {}).isError)
                    val afterRevoke = edited.copy(mcpServers = edited.mcpServers + ("remote" to stdio.copy(description = "retained")))
                    assertTrue(global.compareAndSetSettings(edited, afterRevoke))
                    assertFailsWith<IllegalArgumentException> {
                        global.compareAndSetSettings(afterRevoke, afterRevoke.copy(mcpServers = afterRevoke.mcpServers + ("new" to stdio)))
                    }
                } finally {
                    runCatching { socket.close() }
                }
            }
        }
    }

    test("Remote dispatch enforces offline immediate failure, capability/concurrency gates, streaming chunks, AgentCliToken injection, and TerminalExitedPush") {
        val env = loadStage404PgEnvOrNull() ?: return@test
        val receivedTerminalExits = mutableListOf<EnvironmentTerminalExitedEvent>()
        val terminalExitSignal = CompletableDeferred<EnvironmentTerminalExitedEvent>()
        withTimeout(90.seconds) {
            withStage404LiveServer(
                env = env,
                onTerminalExited = { ev ->
                    receivedTerminalExits.add(ev)
                    terminalExitSignal.complete(ev)
                },
            ) { _, tokenStore, services, handle, httpClient, baseHttp, baseWs ->
                val envId = EnvironmentId("env-happy-path")
                val frontendTok = tokenStore.createToken("happy-fe", TokenRole.FrontendClient)
                val agentTok = tokenStore.createToken("happy-agent", TokenRole.EnvironmentAgent, envId)
                val liveAgentId = services.sessionRepository.create(environmentId = envId.value)
                val liveAgentOwner = checkNotNull(services.sessionRepository.openAgent(liveAgentId))
                val gateway = RemoteEnvironmentExecutionGateway(
                    hub = handle.environmentHub,
                    environmentId = envId,
                    agentId = liveAgentId,
                    invocationId = liveAgentOwner.runtime.invocationId,
                )

                // 1. Offline dispatch fails immediately with FAILED_NOT_DISPATCHED (zero queueing!)
                val offlineResult = gateway.execCommand(
                    EnvironmentOperation.ExecCommand(command = "echo offline", workingDirectory = "/work"),
                )
                val offlineFailure = assertIs<RemoteExecutionResult.Failure>(offlineResult)
                val offlineState = assertIs<RemoteCallState.FailedNotDispatched>(offlineFailure.state)
                assertEquals(NotDispatchedReason.EnvironmentOffline, offlineState.reason)
                assertFalse(offlineFailure.sideEffectsPossible)
                assertTrue(offlineFailure.agentFacingMessage.contains("FAILED_NOT_DISPATCHED"))

                // 2. Connect Agent advertising Shell/Filesystem/Directory/ContextDiscovery (no LocalMcp/Hooks)
                val hello = EnvironmentControlFrame.AgentHello(
                    protocolVersion = EnvironmentControlProtocolVersion,
                    expectedBackendInstanceId = handle.backendInstanceId,
                    environmentId = envId,
                    displayName = "Dev Workstation",
                    osPlatform = OsPlatform.Linux,
                    hostname = "dev-box",
                    capabilities = EnvironmentCapabilities(
                        maxConcurrentCalls = 1,
                    ),
                )
                val (agentWs, welcome) = connectAgentAndWelcome(httpClient, baseWs, agentTok.plaintextToken, hello)
                try {
                    assertEquals(handle.backendInstanceId, welcome.backendInstanceId)
                    assertEquals(envId, welcome.environmentId)
                    assertEquals(ConnectionGeneration(1L), welcome.connectionGeneration)

                    // Earlier offline call was NOT queued and does NOT arrive upon connect!
                    val unexpectedQueued = agentWs.receiveNextNonHeartbeatFrameOrNull(250L)
                    assertNull(unexpectedQueued, "Offline call must never be queued or dispatched after connect")

                    // The successfully registered daemon is the entire environment inventory.
                    withTestBearerBusiness(baseHttp, frontendTok.plaintextToken) { ports ->
                        val daemon = ports.global.getEnvironments().single()
                        assertEquals(envId, daemon.environmentId)
                        assertEquals(EnvironmentStatus.Online, daemon.status)
                        assertEquals(ConnectionGeneration(1L), daemon.connectionGeneration)
                    }

                    // 3. Happy path ExecCommand + injectedEnv + ConcurrencyLimitReached gate!
                    val execDeferred = async {
                        gateway.execCommand(
                            operation = EnvironmentOperation.ExecCommand(
                                command = "echo hello",
                                workingDirectory = "/repo",
                            ),
                        )
                    }

                    val dispatch = assertIs<EnvironmentControlFrame.DispatchCall>(
                        agentWs.receiveNextNonHeartbeatFrame(),
                    )
                    assertEquals(ConnectionGeneration(1L), dispatch.generation)
                    assertEquals(liveAgentId, dispatch.agentId)
                    assertEquals(baseHttp, dispatch.injectedEnv["KODEX_BACKEND_URL"])
                    assertEquals(handle.backendInstanceId.value, dispatch.injectedEnv["KODEX_BACKEND_ID"])
                    assertEquals(liveAgentId.value.toString(), dispatch.injectedEnv["KODEX_AGENT_ID"])
                    val injectedToken = dispatch.injectedEnv["KODEX_BACKEND_TOKEN"]
                    assertNotNull(injectedToken, "Expected KODEX_BACKEND_TOKEN to be injected into ExecCommand")

                    // Verify concurrency limit (maxConcurrentCalls = 1) rejects 2nd concurrent call immediately!
                    val overLimit = gateway.validateDirectory(EnvironmentOperation.ValidateDirectory("/repo"))
                    val overLimitFail = assertIs<RemoteExecutionResult.Failure>(overLimit)
                    val limitState = assertIs<RemoteCallState.FailedNotDispatched>(overLimitFail.state)
                    assertEquals(NotDispatchedReason.ConcurrencyLimitReached, limitState.reason)
                    assertFalse(overLimitFail.sideEffectsPossible)

                    // The injected AgentCli Bearer represents the user, including read-only SQL.
                    withTestBearerBusiness(baseHttp, injectedToken) { ports ->
                        assertTrue(ports.global.listSchedules(liveAgentId).isEmpty())
                        val count = ports.global.queryAgentSql("SELECT COUNT(*) FROM agents")
                        assertNull(count.error)
                        assertEquals(listOf("count"), count.columns)
                    }

                    // Send Succeeded outcome
                    agentWs.sendControlFrame(
                        EnvironmentControlFrame.CallResult(
                            callId = dispatch.callId,
                            generation = ConnectionGeneration(1L),
                            outcome = EnvironmentCallOutcome.Succeeded(
                                EnvironmentOperationResult.ShellOutput(
                                    sessionId = 7,
                                    registrationNonce = "nonce-7",
                                    output = "hello world\n",
                                    exitCode = 0,
                                    running = false,
                                    totalBytes = 12uL,
                                ),
                            ),
                        ),
                    )

                    val execSuccess = assertIs<RemoteExecutionResult.Success<EnvironmentOperationResult.ShellOutput>>(
                        execDeferred.await(),
                    )
                    assertEquals("hello world\n", execSuccess.value.output)
                    assertEquals(0, execSuccess.value.exitCode)

                    // 5. Happy path ApplyPatch, ValidateDirectory, ScanEnvironmentContext
                    val responder = launch {
                        repeat(3) {
                            val req = assertIs<EnvironmentControlFrame.DispatchCall>(
                                agentWs.receiveNextNonHeartbeatFrame(),
                            )
                            // Non-ExecCommand operations must NOT inject AgentCliToken
                            assertTrue(req.injectedEnv.isEmpty())
                            val res: EnvironmentOperationResult = when (req.operation) {
                                is EnvironmentOperation.ApplyPatch -> EnvironmentOperationResult.PatchApplied(
                                    summary = "Updated 1 file",
                                    affectedFiles = listOf("README.md"),
                                )
                                is EnvironmentOperation.ValidateDirectory -> EnvironmentOperationResult.DirectoryValidation(
                                    valid = true,
                                    canonicalPath = "/repo",
                                )
                                is EnvironmentOperation.ScanEnvironmentContext -> EnvironmentOperationResult.EnvironmentContextScanned(
                                    canonicalWorkingDirectory = "/repo",
                                    files = listOf(
                                        DiscoveredContextFile(
                                            path = "/repo/AGENTS.md",
                                            scope = "project",
                                            kind = "agents_md",
                                            content = "# Repo Guide",
                                        ),
                                    ),
                                )
                                else -> error("Unexpected op: ${req.operation}")
                            }
                            agentWs.sendControlFrame(
                                EnvironmentControlFrame.CallResult(
                                    callId = req.callId,
                                    generation = ConnectionGeneration(1L),
                                    outcome = EnvironmentCallOutcome.Succeeded(res),
                                ),
                            )
                        }
                    }

                    val patchRes = assertIs<RemoteExecutionResult.Success<EnvironmentOperationResult.PatchApplied>>(
                        gateway.applyPatch(EnvironmentOperation.ApplyPatch("/repo", "*** Begin Patch\n*** End Patch")),
                    )
                    assertEquals(listOf("README.md"), patchRes.value.affectedFiles)

                    val dirRes = assertIs<RemoteExecutionResult.Success<EnvironmentOperationResult.DirectoryValidation>>(
                        gateway.validateDirectory(EnvironmentOperation.ValidateDirectory("/repo")),
                    )
                    assertTrue(dirRes.value.valid)
                    assertEquals("/repo", dirRes.value.canonicalPath)

                    val scanRes = assertIs<RemoteExecutionResult.Success<EnvironmentOperationResult.EnvironmentContextScanned>>(
                        gateway.scanEnvironmentContext(EnvironmentOperation.ScanEnvironmentContext("/repo")),
                    )
                    assertEquals(1, scanRes.value.files.size)
                    assertEquals("/repo/AGENTS.md", scanRes.value.files.single().path)
                    responder.join()

                    // 6. TerminalExitedPush forwarding (and stale generation ignored)
                    val flowEventDeferred = async { handle.environmentHub.terminalExitedEvents.first() }
                    // Stale generation (2 != 1) must be dropped!
                    agentWs.sendControlFrame(
                        EnvironmentControlFrame.TerminalExitedPush(
                            generation = ConnectionGeneration(2L),
                            agentId = AgentId(101),
                            sessionId = 999,
                            registrationNonce = "forged-nonce",
                            commandName = "forged",
                            tailOutput = "bad",
                            exitCode = 1,
                        ),
                    )
                    // Valid generation (1) must be forwarded!
                    agentWs.sendControlFrame(
                        EnvironmentControlFrame.TerminalExitedPush(
                            generation = ConnectionGeneration(1L),
                            agentId = AgentId(101),
                            sessionId = 7,
                            registrationNonce = "nonce-7",
                            commandName = "gradle test",
                            tailOutput = "BUILD SUCCESSFUL",
                            exitCode = 0,
                        ),
                    )
                    val fromFlow = withTimeout(5_000L) { flowEventDeferred.await() }
                    val fromCallback = withTimeout(5_000L) { terminalExitSignal.await() }
                    assertEquals(7, fromFlow.sessionId)
                    assertEquals("gradle test", fromFlow.commandName)
                    assertEquals(0, fromFlow.exitCode)
                    assertEquals(fromFlow, fromCallback)
                    assertEquals(1, receivedTerminalExits.size)
                } finally {
                    runCatching { agentWs.close() }
                }
            }
        }
    }

    test("Socket drop, AgentDraining, and heartbeat timeout mid-call terminate with FAILED_DISCONNECTED_UNKNOWN_OUTCOME and zero replay") {
        val env = loadStage404PgEnvOrNull() ?: return@test
        withTimeout(90.seconds) {
            withStage404LiveServer(
                env = env,
                hubConfig = EnvironmentHubConfig(
                    heartbeatIntervalMillis = 120L,
                    deadTimeoutMillis = 400L,
                ),
            ) { _, tokenStore, _, handle, httpClient, _, baseWs ->
                val envId = EnvironmentId("env-disconnect")
                val agentTok = tokenStore.createToken("disc-agent", TokenRole.EnvironmentAgent, envId)
                val hello = EnvironmentControlFrame.AgentHello(
                    protocolVersion = EnvironmentControlProtocolVersion,
                    expectedBackendInstanceId = handle.backendInstanceId,
                    environmentId = envId,
                    displayName = "Flaky Box",
                    osPlatform = OsPlatform.Macos,
                    hostname = "flaky-mac",
                    capabilities = EnvironmentCapabilities(),
                )

                // A. Abrupt socket drop mid-call -> FailedDisconnectedUnknownOutcome(SocketClosed), zero replay on reconnect
                val (ws1, welcome1) = connectAgentAndWelcome(httpClient, baseWs, agentTok.plaintextToken, hello)
                assertEquals(ConnectionGeneration(1L), welcome1.connectionGeneration)
                val call1 = async {
                    handle.environmentHub.dispatchCall(
                        environmentId = envId,
                        operation = EnvironmentOperation.ExecCommand("sleep 60", "/work"),
                        callId = ExecutionCallId("call-socket-drop"),
                    )
                }
                val dispatched1 = assertIs<EnvironmentControlFrame.DispatchCall>(ws1.receiveNextNonHeartbeatFrame())
                assertEquals(ExecutionCallId("call-socket-drop"), dispatched1.callId)
                ws1.close(CloseReason(CloseReason.Codes.INTERNAL_ERROR, "network drop"))

                val state1 = assertIs<RemoteCallState.FailedDisconnectedUnknownOutcome>(call1.await())
                assertEquals(ConnectionGeneration(1L), state1.generation)
                assertEquals(DisconnectReason.SocketClosed, state1.reason)
                assertTrue(state1.sideEffectsPossible)
                assertTrue(state1.message.contains("side effects may have occurred", ignoreCase = true))

                // B. Reconnect (G=2): verify call-socket-drop is NOT replayed, then test AgentDraining mid-call
                val (ws2, welcome2) = connectAgentAndWelcome(httpClient, baseWs, agentTok.plaintextToken, hello)
                try {
                    assertEquals(ConnectionGeneration(2L), welcome2.connectionGeneration)
                    assertNull(
                        ws2.receiveNextNonHeartbeatFrameOrNull(200L),
                        "Disconnected call must never be replayed upon reconnect",
                    )

                    val call2 = async {
                        handle.environmentHub.dispatchCall(
                            environmentId = envId,
                            operation = EnvironmentOperation.ExecCommand("npm run build", "/work"),
                            callId = ExecutionCallId("call-draining"),
                        )
                    }
                    assertIs<EnvironmentControlFrame.DispatchCall>(ws2.receiveNextNonHeartbeatFrame())
                    ws2.sendControlFrame(
                        EnvironmentControlFrame.AgentDraining(
                            generation = ConnectionGeneration(2L),
                            reason = "SIGTERM received",
                        ),
                    )
                    val state2 = assertIs<RemoteCallState.FailedDisconnectedUnknownOutcome>(call2.await())
                    assertEquals(ConnectionGeneration(2L), state2.generation)
                    assertEquals(DisconnectReason.AgentDraining, state2.reason)
                    assertTrue(state2.sideEffectsPossible)
                } finally {
                    runCatching { ws2.close() }
                }

                // Wait briefly for G=2 cleanup before G=3
                delay(100.milliseconds)

                // C. Heartbeat timeout mid-call (deadTimeoutMillis = 400ms): Agent goes completely silent!
                val (ws3, welcome3) = connectAgentAndWelcome(httpClient, baseWs, agentTok.plaintextToken, hello)
                try {
                    assertEquals(ConnectionGeneration(3L), welcome3.connectionGeneration)
                    val call3 = async {
                        handle.environmentHub.dispatchCall(
                            environmentId = envId,
                            operation = EnvironmentOperation.ExecCommand("hang-forever", "/work"),
                            callId = ExecutionCallId("call-hb-timeout"),
                        )
                    }
                    assertIs<EnvironmentControlFrame.DispatchCall>(ws3.receiveNextNonHeartbeatFrame())
                    // Do NOT send any Heartbeat or CallResult -> watchdog fires after deadTimeoutMillis=400ms!
                    val state3 = withTimeout(5_000L) {
                        assertIs<RemoteCallState.FailedDisconnectedUnknownOutcome>(call3.await())
                    }
                    assertEquals(ConnectionGeneration(3L), state3.generation)
                    assertEquals(DisconnectReason.HeartbeatTimeout, state3.reason)
                    assertTrue(state3.sideEffectsPossible)
                    assertNull(handle.environmentHub.activeGeneration(envId))
                } finally {
                    runCatching { ws3.close() }
                }
            }
        }
    }

    test("Generation preemption closes G=1, terminates G=1 calls with GenerationSuperseded, and drops forged/late G=1 frames") {
        val env = loadStage404PgEnvOrNull() ?: return@test
        withTimeout(60.seconds) {
            withStage404LiveServer(env) { _, tokenStore, _, handle, httpClient, _, baseWs ->
                val envId = EnvironmentId("env-preempt")
                val agentTok = tokenStore.createToken("preempt-agent", TokenRole.EnvironmentAgent, envId)
                val hello = EnvironmentControlFrame.AgentHello(
                    protocolVersion = EnvironmentControlProtocolVersion,
                    expectedBackendInstanceId = handle.backendInstanceId,
                    environmentId = envId,
                    displayName = "Preempt Box",
                    osPlatform = OsPlatform.Linux,
                    hostname = "preempt-host",
                    capabilities = EnvironmentCapabilities(),
                )

                val (ws1, welcome1) = connectAgentAndWelcome(httpClient, baseWs, agentTok.plaintextToken, hello)
                val call1Id = ExecutionCallId("call-preempted-g1")
                val call1Deferred = async {
                    handle.environmentHub.dispatchCall(
                        environmentId = envId,
                        operation = EnvironmentOperation.ExecCommand("slow-cmd", "/work"),
                        callId = call1Id,
                    )
                }
                assertEquals(ConnectionGeneration(1L), welcome1.connectionGeneration)
                assertIs<EnvironmentControlFrame.DispatchCall>(ws1.receiveNextNonHeartbeatFrame())

                // Connect generation G=2 for the same environmentId -> preempts G=1 immediately!
                val (ws2, welcome2) = connectAgentAndWelcome(httpClient, baseWs, agentTok.plaintextToken, hello)
                try {
                    assertEquals(ConnectionGeneration(2L), welcome2.connectionGeneration)

                    // 1. In-flight call on G=1 terminates immediately with GenerationSuperseded
                    val failed1 = withTimeout(3_000L) {
                        assertIs<RemoteCallState.FailedDisconnectedUnknownOutcome>(call1Deferred.await())
                    }
                    assertEquals(ConnectionGeneration(1L), failed1.generation)
                    assertEquals(DisconnectReason.GenerationSuperseded, failed1.reason)
                    assertTrue(failed1.sideEffectsPossible)

                    // 2. Old G=1 socket is closed by backend
                    val oldSocketClosed = withTimeoutOrNull(3_000L) {
                        while (true) {
                            if (ws1.incoming.receiveCatching().isClosed) return@withTimeoutOrNull true
                        }
                        @Suppress("UNREACHABLE_CODE")
                        false
                    }
                    assertEquals(true, oldSocketClosed, "Expected G=1 socket to be closed on preemption")

                    // 3. Inject forged/late CallResult carrying generation=1 over G=2 -> silently dropped!
                    ws2.sendControlFrame(
                        EnvironmentControlFrame.CallResult(
                            callId = call1Id,
                            generation = ConnectionGeneration(1L),
                            outcome = EnvironmentCallOutcome.Succeeded(
                                EnvironmentOperationResult.ShellOutput(
                                    sessionId = null,
                                    registrationNonce = null,
                                    output = "forged success",
                                    exitCode = 0,
                                    running = false,
                                ),
                            ),
                        ),
                    )

                    // 4. Subsequent legitimate call on G=2 succeeds cleanly, and call1Id state stays terminal!
                    val call2Deferred = async {
                        handle.environmentHub.dispatchCall(
                            environmentId = envId,
                            operation = EnvironmentOperation.ExecCommand("echo g2", "/work"),
                            callId = ExecutionCallId("call-g2-ok"),
                        )
                    }
                    val req2 = assertIs<EnvironmentControlFrame.DispatchCall>(ws2.receiveNextNonHeartbeatFrame())
                    assertEquals(ConnectionGeneration(2L), req2.generation)
                    ws2.sendControlFrame(
                        EnvironmentControlFrame.CallResult(
                            callId = req2.callId,
                            generation = ConnectionGeneration(2L),
                            outcome = EnvironmentCallOutcome.Succeeded(
                                EnvironmentOperationResult.ShellOutput(
                                    sessionId = null,
                                    registrationNonce = null,
                                    output = "g2 ok",
                                    exitCode = 0,
                                    running = false,
                                ),
                            ),
                        ),
                    )
                    val ok2 = assertIs<RemoteCallState.Succeeded>(call2Deferred.await())
                    assertEquals("g2 ok", assertIs<EnvironmentOperationResult.ShellOutput>(ok2.result).output)

                    // Verify forged G=1 result NEVER overwrote call1Id's terminal state!
                    val trackedState1 = assertIs<RemoteCallState.FailedDisconnectedUnknownOutcome>(
                        handle.environmentHub.callState(call1Id),
                    )
                    assertEquals(DisconnectReason.GenerationSuperseded, trackedState1.reason)
                } finally {
                    runCatching { ws1.close() }
                    runCatching { ws2.close() }
                }
            }
        }
    }

    test("Cancelling backend caller coroutine propagates CancelCall(callId, G) to connected Agent") {
        val env = loadStage404PgEnvOrNull() ?: return@test
        withTimeout(60.seconds) {
            withStage404LiveServer(env) { _, tokenStore, _, handle, httpClient, _, baseWs ->
                val envId = EnvironmentId("env-cancel")
                val agentTok = tokenStore.createToken("cancel-agent", TokenRole.EnvironmentAgent, envId)
                val hello = EnvironmentControlFrame.AgentHello(
                    protocolVersion = EnvironmentControlProtocolVersion,
                    expectedBackendInstanceId = handle.backendInstanceId,
                    environmentId = envId,
                    displayName = "Cancel Box",
                    osPlatform = OsPlatform.Linux,
                    hostname = "cancel-host",
                    capabilities = EnvironmentCapabilities(
                        maxConcurrentCalls = 1,
                    ),
                )
                val (ws, _) = connectAgentAndWelcome(httpClient, baseWs, agentTok.plaintextToken, hello)
                try {
                    val callId = ExecutionCallId("call-to-cancel")
                    val callerJob = launch {
                        handle.environmentHub.dispatchCall(
                            environmentId = envId,
                            operation = EnvironmentOperation.ExecCommand("sleep 300", "/work"),
                            callId = callId,
                        )
                    }
                    val dispatch = assertIs<EnvironmentControlFrame.DispatchCall>(ws.receiveNextNonHeartbeatFrame())
                    assertEquals(callId, dispatch.callId)

                    // Cancel backend caller coroutine -> CancelCall must be sent to Agent!
                    callerJob.cancelAndJoin()
                    val cancelFrame = assertIs<EnvironmentControlFrame.CancelCall>(ws.receiveNextNonHeartbeatFrame())
                    assertEquals(callId, cancelFrame.callId)
                    assertEquals(ConnectionGeneration(1L), cancelFrame.generation)
                    assertIs<RemoteCallState.Cancelling>(handle.environmentHub.callState(callId))

                    // Agent acknowledges cancellation -> state transitions to CancelledByBackend and frees slot!
                    ws.sendControlFrame(
                        EnvironmentControlFrame.CallResult(
                            callId = callId,
                            generation = ConnectionGeneration(1L),
                            outcome = EnvironmentCallOutcome.Cancelled("terminated process group"),
                        ),
                    )
                    // Wait until state reflects CancelledByBackend
                    withTimeout(3_000L) {
                        while (handle.environmentHub.callState(callId) !is RemoteCallState.CancelledByBackend) {
                            delay(20.milliseconds)
                        }
                    }
                    val cancelledState = assertIs<RemoteCallState.CancelledByBackend>(
                        handle.environmentHub.callState(callId),
                    )
                    assertEquals("terminated process group", cancelledState.reason)
                } finally {
                    runCatching { ws.close() }
                }
            }
        }
    }

    test("GlobalBusiness revocation disconnects the active daemon, fails in-flight calls, and rejects reconnect") {
        val env = loadStage404PgEnvOrNull() ?: return@test
        withTimeout(60.seconds) {
            withStage404LiveServer(env) { _, tokenStore, _, handle, httpClient, baseHttp, baseWs ->
                val envId = EnvironmentId("env-revoke-live")
                val frontendTok = tokenStore.createToken("rev-fe", TokenRole.FrontendClient)
                val agentTok = tokenStore.createToken("rev-agent", TokenRole.EnvironmentAgent, envId)
                val hello = EnvironmentControlFrame.AgentHello(
                    protocolVersion = EnvironmentControlProtocolVersion,
                    expectedBackendInstanceId = handle.backendInstanceId,
                    environmentId = envId,
                    displayName = "Revoke Box",
                    osPlatform = OsPlatform.Windows,
                    hostname = "win-box",
                    capabilities = EnvironmentCapabilities(),
                )
                val (ws, _) = connectAgentAndWelcome(httpClient, baseWs, agentTok.plaintextToken, hello)
                try {
                    val inFlight = async {
                        handle.environmentHub.dispatchCall(
                            environmentId = envId,
                            operation = EnvironmentOperation.ExecCommand("dir", "C:\\work"),
                            callId = ExecutionCallId("call-revoked"),
                        )
                    }
                    assertIs<EnvironmentControlFrame.DispatchCall>(ws.receiveNextNonHeartbeatFrame())

                    // Revoke environment via authenticated GlobalBusiness.revokeEnvironment
                    withTestBearerBusiness(baseHttp, frontendTok.plaintextToken) { ports ->
                        assertTrue(ports.global.revokeEnvironment(envId))

                        // 1. In-flight call immediately fails with EnvironmentRevoked
                        val failed = withTimeout(3_000L) {
                            assertIs<RemoteCallState.FailedDisconnectedUnknownOutcome>(inFlight.await())
                        }
                        assertEquals(DisconnectReason.EnvironmentRevoked, failed.reason)
                        assertTrue(failed.sideEffectsPossible)

                        // 2. Active Agent socket is closed immediately
                        val closed = withTimeoutOrNull(3_000L) {
                            while (true) {
                                if (ws.incoming.receiveCatching().isClosed) return@withTimeoutOrNull true
                            }
                            @Suppress("UNREACHABLE_CODE")
                            false
                        }
                        assertEquals(true, closed, "Expected revoked Agent socket to close immediately")

                        // 3. GlobalBusiness.getEnvironments shows Revoked status
                        val listed = ports.global.getEnvironments()
                        assertEquals(EnvironmentStatus.Revoked, listed.single { it.environmentId == envId }.status)
                    }

                    // 4. Reconnect with the old revoked token -> 401 Unauthorized
                    assertEquals(
                        HttpStatusCode.Unauthorized,
                        httpClient.get("$baseHttp$AgentConnectWebSocketPath") {
                            header(HttpHeaders.Authorization, "Bearer ${agentTok.plaintextToken}")
                        }.status,
                    )

                    // 5. Even if a fresh EnvironmentAgent token is minted for the revoked envId -> HandshakeRejected(ENVIRONMENT_REVOKED)
                    val freshTok = tokenStore.createToken("rev-agent-2", TokenRole.EnvironmentAgent, envId)
                    val ws2 = httpClient.webSocketSession(
                        urlString = "$baseWs$AgentConnectWebSocketPath",
                        block = { header(HttpHeaders.Authorization, "Bearer ${freshTok.plaintextToken}") },
                    )
                    try {
                        ws2.sendControlFrame(hello)
                        val rejected = assertIs<EnvironmentControlFrame.HandshakeRejected>(ws2.receiveControlFrame())
                        assertEquals(HandshakeErrorCode.ENVIRONMENT_REVOKED, rejected.code)
                    } finally {
                        runCatching { ws2.close() }
                    }
                } finally {
                    runCatching { ws.close() }
                }
            }
        }
    }

    test("Frontend HTTP/SSE disconnect does not stop Agent or in-flight calls, and single-session routing never fails over to another environment") {
        val env = loadStage404PgEnvOrNull() ?: return@test
        withTimeout(60.seconds) {
            withStage404LiveServer(env) { _, tokenStore, _, handle, httpClient, baseHttp, baseWs ->
                val envA = EnvironmentId("env-session-a")
                val envB = EnvironmentId("env-session-b")
                val frontendTok = tokenStore.createToken("fe-indep", TokenRole.FrontendClient)
                val tokA = tokenStore.createToken("agent-a", TokenRole.EnvironmentAgent, envA)
                val tokB = tokenStore.createToken("agent-b", TokenRole.EnvironmentAgent, envB)

                val helloA = EnvironmentControlFrame.AgentHello(
                    protocolVersion = EnvironmentControlProtocolVersion,
                    expectedBackendInstanceId = handle.backendInstanceId,
                    environmentId = envA,
                    displayName = "Env A",
                    osPlatform = OsPlatform.Linux,
                    hostname = "host-a",
                    capabilities = EnvironmentCapabilities(),
                )
                val helloB = helloA.copy(
                    environmentId = envB,
                    displayName = "Env B",
                    hostname = "host-b",
                )

                val (wsA, _) = connectAgentAndWelcome(httpClient, baseWs, tokA.plaintextToken, helloA)
                val (wsB, _) = connectAgentAndWelcome(httpClient, baseWs, tokB.plaintextToken, helloB)
                val cwd = "/work/a"
                val sessionReady = CompletableDeferred<Pair<AgentId, EnvironmentId>>()
                val feJob = launch {
                    try {
                        withTestBearerBusiness(baseHttp, frontendTok.plaintextToken) { ports ->
                            withTimeout(5.seconds) {
                                ports.global.getEnvironmentsFlow().first { environments ->
                                    environments.any { it.environmentId == envA && it.status == EnvironmentStatus.Online }
                                }
                            }
                            val sessionId = wsA.withDirectoryValidation(
                                expectedPath = cwd,
                                result = EnvironmentOperationResult.DirectoryValidation(valid = true, canonicalPath = cwd),
                            ) { ports.global.createSession(cwd, environmentId = envA.value) }
                            val boundEnvironment = EnvironmentId(ports.global.getSessionEnvironmentId(sessionId))
                            assertEquals(envA, boundEnvironment)
                            val sseJob = launch {
                                ports.agent.getLatestIndexFlow(sessionId).collect {}
                            }
                            sessionReady.complete(sessionId to boundEnvironment)
                            try {
                                awaitCancellation()
                            } finally {
                                sseJob.cancel()
                            }
                        }
                    } catch (t: Throwable) {
                        sessionReady.completeExceptionally(t)
                        if (t is CancellationException) throw t
                    }
                }
                try {
                    val (sessionId, boundEnvironment) = sessionReady.await()

                    val gatewayA = RemoteEnvironmentExecutionGateway(handle.environmentHub, boundEnvironment, sessionId)
                    val inFlightA = async {
                        gatewayA.execCommand(EnvironmentOperation.ExecCommand("echo still-alive", cwd))
                    }
                    val reqA = assertIs<EnvironmentControlFrame.DispatchCall>(wsA.receiveNextNonHeartbeatFrame())

                    // Abruptly cancel the Frontend BusinessHttpClient + SSE stream while env-A call is in flight!
                    feJob.cancelAndJoin()
                    delay(100.milliseconds)

                    // Agent env-A MUST remain connected and complete the in-flight call!
                    assertEquals(ConnectionGeneration(1L), handle.environmentHub.activeGeneration(envA))
                    wsA.sendControlFrame(
                        EnvironmentControlFrame.CallResult(
                            callId = reqA.callId,
                            generation = ConnectionGeneration(1L),
                            outcome = EnvironmentCallOutcome.Succeeded(
                                EnvironmentOperationResult.ShellOutput(
                                    sessionId = null,
                                    registrationNonce = null,
                                    output = "still-alive\n",
                                    exitCode = 0,
                                    running = false,
                                ),
                            ),
                        ),
                    )
                    val completedA = assertIs<RemoteExecutionResult.Success<EnvironmentOperationResult.ShellOutput>>(
                        inFlightA.await(),
                    )
                    assertEquals("still-alive\n", completedA.value.output)

                    // Now disconnect env-A while env-B remains ONLINE!
                    wsA.close()
                    withTimeout(3_000L) {
                        while (handle.environmentHub.activeGeneration(envA) != null) {
                            delay(20.milliseconds)
                        }
                    }
                    assertEquals(ConnectionGeneration(1L), handle.environmentHub.activeGeneration(envB))
                    assertNotEquals(envA, envB)

                    // An offline binding must fail immediately, without routing to env-B.
                    val offlineDir = assertIs<RemoteExecutionResult.Failure>(
                        gatewayA.validateDirectory(EnvironmentOperation.ValidateDirectory("/tmp")),
                    )
                    assertEquals(
                        NotDispatchedReason.EnvironmentOffline,
                        assertIs<RemoteCallState.FailedNotDispatched>(offlineDir.state).reason,
                    )
                    assertFalse(offlineDir.sideEffectsPossible)
                    assertNull(
                        wsB.receiveNextNonHeartbeatFrameOrNull(200L),
                        "Single-session routing must NEVER fail over from offline env-A to online env-B",
                    )
                } finally {
                    withContext(NonCancellable) {
                        feJob.cancelAndJoin()
                        runCatching { wsA.close() }
                        runCatching { wsB.close() }
                    }
                }
            }
        }
    }

    test("GlobalBusiness starts with no environments, routes to registered daemons, and isolates same-cwd session groups through revocation") {
        val env = loadStage404PgEnvOrNull() ?: return@test
        withTimeout(90.seconds) {
            withStage404LiveServer(env = env) { _, tokenStore, _, handle, httpClient, baseHttp, baseWs ->
                // The former reserved ID is now just another daemon ID, not a default or a fallback.
                val envMac = EnvironmentId("local")
                val envLinux = EnvironmentId("env-linuxbox")
                val sharedPath = "/workspace/shared"
                val frontendTok = tokenStore.createToken("multi-env-fe", TokenRole.FrontendClient)
                val tokMac = tokenStore.createToken("tok-mac", TokenRole.EnvironmentAgent, envMac)
                val tokLinux = tokenStore.createToken("tok-linux", TokenRole.EnvironmentAgent, envLinux)

                var wsMac: DefaultClientWebSocketSession? = null
                var wsLinux: DefaultClientWebSocketSession? = null
                try {
                    withTestBearerBusiness(baseHttp, frontendTok.plaintextToken) { ports ->
                        val global = ports.global

                    assertTrue(global.getEnvironments().isEmpty())
                    assertTrue(withTimeout(5.seconds) { global.getEnvironmentsFlow().first() }.isEmpty())
                    val directoryQuery = DirectoryQuery(path = sharedPath, launchBaseDirectory = "")
                    suspend fun assertDirectoryFailure(environmentId: String?, expected: DirectoryQueryFailure) {
                        val selected = directoryQuery.copy(environmentId = environmentId)
                        assertEquals(
                            DirectoryValidationResult.Failure(expected),
                            global.validateDirectory(selected),
                        )
                        assertEquals(
                            DirectoryListResult.Failure(expected),
                            global.listDirectories(selected),
                        )
                    }

                    assertDirectoryFailure(null, DirectoryQueryFailure.EnvironmentRequired)
                    assertDirectoryFailure(envMac.value, DirectoryQueryFailure.UnknownEnvironment)
                    assertEquals(
                        SessionSpawnResult.Rejected(SessionSpawnRejection.EnvironmentRequired),
                        global.spawnSession(SessionSpawnRequest(launchDirectory = sharedPath)),
                    )
                    assertEquals(
                        SessionSpawnResult.Rejected(SessionSpawnRejection.UnknownEnvironment),
                        global.spawnSession(
                            SessionSpawnRequest(launchDirectory = sharedPath, environmentId = envMac.value),
                        ),
                    )
                    assertFalse(global.revokeEnvironment(EnvironmentId("never-registered-no-token")))
                    assertTrue(global.listSessionGroups().isEmpty())

                    val (connectedMac, _) = connectAgentAndWelcome(
                        httpClient,
                        baseWs,
                        tokMac.plaintextToken,
                        EnvironmentControlFrame.AgentHello(
                            protocolVersion = EnvironmentControlProtocolVersion,
                            expectedBackendInstanceId = handle.backendInstanceId,
                            environmentId = envMac,
                            displayName = "MacBook Pro",
                            osPlatform = OsPlatform.Macos,
                            hostname = "dev.mac",
                            capabilities = EnvironmentCapabilities(),
                        ),
                    )
                    wsMac = connectedMac
                    val (connectedLinux, _) = connectAgentAndWelcome(
                        httpClient,
                        baseWs,
                        tokLinux.plaintextToken,
                        EnvironmentControlFrame.AgentHello(
                            protocolVersion = EnvironmentControlProtocolVersion,
                            expectedBackendInstanceId = handle.backendInstanceId,
                            environmentId = envLinux,
                            displayName = "Linux Box",
                            osPlatform = OsPlatform.Linux,
                            hostname = "dev.linux",
                            capabilities = EnvironmentCapabilities(),
                        ),
                    )
                    wsLinux = connectedLinux

                    withTimeout(10.seconds) {
                        global.getEnvironmentsFlow().first { environments ->
                            environments.associate { it.environmentId to it.status } == mapOf(
                                envMac to EnvironmentStatus.Online,
                                envLinux to EnvironmentStatus.Online,
                            )
                        }
                    }

                    // Create sessions at the same daemon path. Each validation must reach the selected socket.
                    val validDirectory = EnvironmentOperationResult.DirectoryValidation(
                        valid = true,
                        canonicalPath = sharedPath,
                    )
                    val macRoot = connectedMac.withDirectoryValidation(sharedPath, validDirectory) {
                        global.createSession(sharedPath, environmentId = envMac.value)
                    }
                    val linuxRoot = connectedLinux.withDirectoryValidation(sharedPath, validDirectory) {
                        global.createSession(sharedPath, environmentId = envLinux.value)
                    }

                    assertEquals(envMac.value, global.getSessionEnvironmentId(macRoot))
                    assertEquals(envLinux.value, global.getSessionEnvironmentId(linuxRoot))

                    val missingPath = "$sharedPath/missing"
                    connectedMac.withDirectoryValidation(
                        expectedPath = missingPath,
                        result = EnvironmentOperationResult.DirectoryValidation(valid = false, canonicalPath = null),
                    ) {
                        assertFailsWith<Exception> {
                            global.createSession(missingPath, environmentId = envMac.value)
                        }
                    }

                    // The (environmentId, cwd) key keeps the groups and their pages distinct.
                    val allGroups = global.listSessionGroups().filter { it.cwd == sharedPath }
                    assertEquals(2, allGroups.size)
                    assertEquals(
                        setOf(envMac.value, envLinux.value),
                        allGroups.map { it.environmentId }.toSet(),
                    )

                    val macPage = global.listSessionsInGroup(
                        cwd = sharedPath,
                        includeArchived = true,
                        limit = 10,
                        environmentId = envMac.value,
                    )
                    val linuxPage = global.listSessionsInGroup(
                        cwd = sharedPath,
                        includeArchived = true,
                        limit = 10,
                        environmentId = envLinux.value,
                    )
                    assertEquals(envMac.value, macPage.environmentId)
                    assertEquals(listOf(macRoot), macPage.entries.map { it.rootAgentId })
                    assertEquals(envLinux.value, linuxPage.environmentId)
                    assertEquals(listOf(linuxRoot), linuxPage.entries.map { it.rootAgentId })

                    // Revoking this daemon must not affect the other daemon or rebind its sessions.
                    assertTrue(global.revokeEnvironment(envMac))
                    val postRevoke = withTimeout(10.seconds) {
                        global.getEnvironmentsFlow().first { list ->
                            list.any { it.environmentId == envMac && it.status == EnvironmentStatus.Revoked }
                        }
                    }
                    assertEquals(EnvironmentStatus.Online, postRevoke.single { it.environmentId == envLinux }.status)
                    assertDirectoryFailure(envMac.value, DirectoryQueryFailure.EnvironmentRevoked)
                    assertEquals(envMac.value, global.getSessionEnvironmentId(macRoot))
                    assertNull(connectedLinux.receiveNextNonHeartbeatFrameOrNull())

                    connectedLinux.close()
                    withTimeout(10.seconds) {
                        global.getEnvironmentsFlow().first { environments ->
                            environments.any { it.environmentId == envLinux && it.status == EnvironmentStatus.Offline }
                        }
                    }
                    assertDirectoryFailure(envLinux.value, DirectoryQueryFailure.EnvironmentOffline)
                    assertEquals(envLinux.value, global.getSessionEnvironmentId(linuxRoot))
                    }
                } finally {
                    withContext(NonCancellable) {
                        runCatching { wsMac?.close() }
                        runCatching { wsLinux?.close() }
                    }
                }
            }
        }
    }

    test("Ephemeral AgentCli tokens are excluded from listTokens and deleted after ExecCommand finishes, and token/session touches throttle + prune") {
        val env = loadStage404PgEnvOrNull() ?: return@test
        withTimeout(90.seconds) {
            withStage404LiveServer(env) { database, tokenStore, _, handle, httpClient, _, baseWs ->
                val envId = EnvironmentId("env-ephemeral-cleanup")
                val agentTok = tokenStore.createToken(
                    label = "agent-daemon",
                    role = TokenRole.EnvironmentAgent,
                    boundEnvironmentId = envId,
                )
                val feTok = tokenStore.createToken(label = "user-laptop", role = TokenRole.FrontendClient)

                var daemonWs: DefaultClientWebSocketSession? = null
                var responderJob: kotlinx.coroutines.Job? = null
                    val observedInjectedToken = CompletableDeferred<String>()
                    val observedBgInjectedToken = CompletableDeferred<String>()
                    val releaseExec = CompletableDeferred<Unit>()

                try {
                    daemonWs = httpClient.webSocketSession("$baseWs$AgentConnectWebSocketPath") {
                        header(HttpHeaders.Authorization, "Bearer ${agentTok.plaintextToken}")
                    }
                    daemonWs.sendControlFrame(
                        EnvironmentControlFrame.AgentHello(
                            protocolVersion = EnvironmentControlProtocolVersion,
                            expectedBackendInstanceId = handle.backendInstanceId,
                            environmentId = envId,
                            displayName = "Cleanup Worker",
                            osPlatform = OsPlatform.Linux,
                            hostname = "worker-cleanup",
                            capabilities = EnvironmentCapabilities(),
                        ),
                    )
                    assertIs<EnvironmentControlFrame.BackendWelcome>(daemonWs.receiveControlFrame())

                    responderJob = launch {
                        for (frame in daemonWs.incoming) {
                            if (frame !is Frame.Text) continue
                            val decoded = EnvironmentControlJson.decodeFromString(
                                EnvironmentControlFrame.serializer(),
                                frame.readText(),
                            )
                            if (decoded is EnvironmentControlFrame.DispatchCall) {
                                val op = decoded.operation as EnvironmentOperation.ExecCommand
                                if (op.command == "bg-daemon") {
                                    observedBgInjectedToken.complete(decoded.injectedEnv.getValue("KODEX_BACKEND_TOKEN"))
                                    daemonWs.sendControlFrame(
                                        EnvironmentControlFrame.CallResult(
                                            callId = decoded.callId,
                                            generation = decoded.generation,
                                            outcome = EnvironmentCallOutcome.Succeeded(
                                                EnvironmentOperationResult.ShellOutput(
                                                    sessionId = 77,
                                                    registrationNonce = "nonce-bg",
                                                    output = "spawned",
                                                    exitCode = null,
                                                    running = true,
                                                    totalBytes = 7uL,
                                                ),
                                            ),
                                        ),
                                    )
                                } else {
                                    observedInjectedToken.complete(decoded.injectedEnv.getValue("KODEX_BACKEND_TOKEN"))
                                    releaseExec.await()
                                    daemonWs.sendControlFrame(
                                        EnvironmentControlFrame.CallResult(
                                            callId = decoded.callId,
                                            generation = decoded.generation,
                                            outcome = EnvironmentCallOutcome.Succeeded(
                                                EnvironmentOperationResult.ShellOutput(
                                                    sessionId = 1,
                                                    registrationNonce = "nonce-cleanup",
                                                    output = "done",
                                                    exitCode = 0,
                                                    running = false,
                                                    totalBytes = 4uL,
                                                ),
                                            ),
                                        ),
                                    )
                                }
                            }
                        }
                    }

                    val dispatchDeferred = async {
                        handle.environmentHub.dispatchCall(
                            environmentId = envId,
                            operation = EnvironmentOperation.ExecCommand(
                                command = "echo test",
                                workingDirectory = "/tmp",
                            ),
                            agentId = AgentId(42),
                        )
                    }

                    val cliRegistry = requireNotNull(handle.agentCliRegistry)
                    val cliPlaintext = withTimeout(10.seconds) { observedInjectedToken.await() }
                    // While ExecCommand is active, the in-memory AgentCli credential is valid and NEVER creates PG rows!
                    val activeCli = cliRegistry.verify(cliPlaintext)
                    assertNotNull(activeCli)
                    assertEquals(AgentId(42), activeCli.hostKey.agentId)
                    assertNull(tokenStore.verifyTokenContext(cliPlaintext))
                    assertTrue(tokenStore.listTokens().none { it.role == TokenRole.AgentCli })
                    assertTrue(tokenStore.listTokens().any { it.tokenId == feTok.record.tokenId })

                    // Finish ExecCommand -> finally block revokes the in-memory AgentCli credential immediately!
                    releaseExec.complete(Unit)
                    assertIs<RemoteCallState.Succeeded>(withTimeout(10.seconds) { dispatchDeferred.await() })
                    assertNull(cliRegistry.verify(cliPlaintext))

                    // Background shell (running = true) retains its in-memory AgentCli credential until TerminalExitedPush!
                    val bgState = handle.environmentHub.dispatchCall(
                        environmentId = envId,
                        operation = EnvironmentOperation.ExecCommand(
                            command = "bg-daemon",
                            workingDirectory = "/tmp",
                        ),
                        agentId = AgentId(42),
                    )
                    assertIs<RemoteCallState.Succeeded>(bgState)
                    val bgPlaintext = withTimeout(10.seconds) { observedBgInjectedToken.await() }
                    assertNotNull(cliRegistry.verify(bgPlaintext))

                    val exitedDeferred = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                        handle.environmentHub.terminalExitedEvents.first { it.sessionId == 77 }
                    }
                    daemonWs.sendControlFrame(
                        EnvironmentControlFrame.TerminalExitedPush(
                            generation = ConnectionGeneration(1L),
                            agentId = AgentId(42),
                            sessionId = 77,
                            registrationNonce = "nonce-77",
                            commandName = "bg-daemon",
                            tailOutput = "done",
                            exitCode = 0,
                        ),
                    )
                    withTimeout(5.seconds) { exitedDeferred.await() }
                    withTimeout(5.seconds) {
                        while (cliRegistry.verify(bgPlaintext) != null) {
                            delay(15.milliseconds)
                        }
                    }
                    assertNull(cliRegistry.verify(bgPlaintext))

                    // Verify token last_used_at & browser session last_seen_at write throttling + expired session pruning!
                    var currentInstant = kotlin.time.Instant.parse("2026-12-01T12:00:00Z")
                    val testClock = object : kotlin.time.Clock {
                        override fun now(): kotlin.time.Instant = currentInstant
                    }
                    val clockedStore = PostgresDeviceTokenStore(database, clock = testClock)
                    val throttledTok = clockedStore.createToken(label = "throttled-fe", role = TokenRole.FrontendClient)

                    // First verification writes last_used_at = 12:00:00Z
                    assertNotNull(clockedStore.verifyTokenContext(throttledTok.plaintextToken))
                    val firstDbLastUsed = clockedStore.listTokens().first { it.tokenId == throttledTok.record.tokenId }.lastUsedAt
                    assertEquals(currentInstant, firstDbLastUsed)

                    // 10s later (< 60s throttle window): verify succeeds as pure SELECT without updating DB last_used_at!
                    currentInstant += 10.seconds
                    assertNotNull(clockedStore.verifyTokenContext(throttledTok.plaintextToken))
                    val secondDbLastUsed = clockedStore.listTokens().first { it.tokenId == throttledTok.record.tokenId }.lastUsedAt
                    assertEquals(firstDbLastUsed, secondDbLastUsed)

                    // 65s after first write (>= 60s throttle window): DB last_used_at updates!
                    currentInstant += 55.seconds
                    assertNotNull(clockedStore.verifyTokenContext(throttledTok.plaintextToken))
                    val thirdDbLastUsed = clockedStore.listTokens().first { it.tokenId == throttledTok.record.tokenId }.lastUsedAt
                    assertEquals(currentInstant, thirdDbLastUsed)

                    // Create short-lived browser session, let it expire, and verify opportunistic pruning deletes it!
                    val shortSession = clockedStore.createBrowserSession(throttledTok.record.tokenId, ttlSeconds = 5L)
                    assertNotNull(clockedStore.verifyBrowserSession(shortSession))
                    currentInstant += 10.seconds
                    assertNull(clockedStore.verifyBrowserSession(shortSession))
                    val prunedCount = clockedStore.pruneExpiredBrowserSessions(currentInstant)
                    assertTrue(prunedCount >= 1)
                } finally {
                    withContext(NonCancellable) {
                        releaseExec.complete(Unit)
                        responderJob?.cancelAndJoin()
                        runCatching { daemonWs?.close() }
                    }
                }
            }
        }
    }
}
