@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.openai.RequestUserInputMode

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.disable
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.agentturn.contract.ExecutionRunnerTarget
import io.github.stream29.kodex.agentruntime.contract.AcpBridgeRegistry
import io.github.stream29.kodex.rpc.contract.http.AgentStatePosition
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContinuationCursor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCreatedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.contract.ext.latestActiveContinuation
import io.github.stream29.kodex.agentstorage.postgres.PostgresConfig
import io.github.stream29.kodex.agentstorage.postgres.PostgresCredentials
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresSslMode
import io.github.stream29.kodex.agentstorage.postgres.grantReadOnlySqlRole
import io.github.stream29.kodex.agentturn.core.asTurnWakeupSource
import io.github.stream29.kodex.agentturn.redis.RedisTurnStore
import io.github.stream29.kodex.app.settings.contract.UpsertCodexApiProviderRequest
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessCommandNonceHeader
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessError
import io.github.stream29.kodex.cli.auth.InMemoryProviderRepository
import io.github.stream29.kodex.cli.auth.ProviderMutationResult
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpEnvironmentSummary
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedTasksQuery
import io.github.stream29.kodex.clientagent.ClientAgentConfig
import io.github.stream29.kodex.clientagent.ClientAgentDaemon
import io.github.stream29.kodex.clientagent.ClientAgentSessionState
import io.github.stream29.kodex.clientagent.DefaultClientAgentExecutor
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.EnvironmentControlJson
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.FileReadOutcome
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.FileWriteOutcome
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.FileKind
import io.github.stream29.kodex.env.protocol.FileWriteCondition
import io.github.stream29.kodex.env.protocol.FileWriteConflictReason
import io.github.stream29.kodex.env.protocol.NotDispatchedReason
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.RemoteCallState
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.openai.ModelsResponse
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.OpenAiAuthorizationCodeExchange
import io.github.stream29.kodex.openai.OpenAiLoginAuthorization
import io.github.stream29.kodex.openai.OpenAiLoginResult
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiResult
import io.github.stream29.kodex.openai.OpenAiSubscriptionTokenRefresh
import io.github.stream29.kodex.openai.OpenAiSubscriptionTokens
import io.github.stream29.kodex.openai.client.OpenAiClient
import io.github.stream29.kodex.openai.client.contract.OpenAiLoginClient
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.rpc.server.BackendServices
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest
import io.github.stream29.kodex.rpc.models.SessionSpawnRejection
import io.github.stream29.kodex.rpc.models.SessionSpawnResult
import io.github.stream29.kodex.rpc.models.SessionSpawnSource
import io.github.stream29.kodex.rpc.models.SubagentSpawnRejection
import io.github.stream29.kodex.rpc.models.SubagentSpawnRequest
import io.github.stream29.kodex.rpc.models.SubagentSpawnResult
import io.github.stream29.kodex.rpc.server.defaultBackendSettings
import io.github.stream29.kodex.rpc.server.withBackendServicesWithPersistence
import io.github.stream29.kodex.utils.redis.RedisConnectionConfig
import io.github.stream29.kodex.utils.redis.RedisTurnWakeups
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.request.get
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.HttpResponse
import kotlinx.serialization.builtins.ListSerializer
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.engine.embeddedServer
import io.ktor.server.jetty.jakarta.Jetty
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNamingStrategy
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.util.UUID
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlin.random.Random
import kotlin.test.assertContentEquals
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

private typealias OrchestrationCloudEnv = CloudTestServices

private val OrchestrationJson: Json = Json { ignoreUnknownKeys = true }

@OptIn(ExperimentalSerializationApi::class)
private val AcpCliOutputJson: Json = Json { namingStrategy = JsonNamingStrategy.SnakeCase }

private object OrchestrationStubLoginClient : OpenAiLoginClient {
    override fun authorizationUrl(request: OpenAiLoginAuthorization): String = error("Unused in orchestration test")
    override suspend fun exchangeAuthorizationCode(
        request: OpenAiAuthorizationCodeExchange,
    ): OpenAiLoginResult<OpenAiSubscriptionTokens> = error("Unused in orchestration test")

    override suspend fun refreshSubscriptionTokens(
        refreshToken: String,
    ): OpenAiLoginResult<OpenAiSubscriptionTokenRefresh> = error("Unused in orchestration test")
}

private data class LiveTlsCloudContext(
    val tempRoot: File,
    val certFile: File,
    val database: PostgresDatabase,
    val tokenStore: PostgresDeviceTokenStore,
    val services: BackendServices,
    val acpBridges: AcpBridgeRegistry,
    val handle: CloudBackendHandle,
    val httpClient: HttpClient,
    val baseHttps: String,
)

private suspend fun withLiveTlsCloudBackend(
    env: OrchestrationCloudEnv,
    hubConfig: EnvironmentHubConfig = EnvironmentHubConfig(
        heartbeatIntervalMillis = 500L,
        deadTimeoutMillis = 5_000L,
    ),
    responsesBaseUrl: String? = null,
    block: suspend CoroutineScope.(LiveTlsCloudContext) -> Unit,
) {
    val tempRoot = Files.createTempDirectory("kodex-c3-orchestration-").toFile()
    val certFile = File(tempRoot, "server.crt")
    val keyFile = File(tempRoot, "server.key")
    generateOrchestrationLoopbackCert(certFile, keyFile)

    val schemaName = "cloud_c3_${Random.nextLong().toULong().toString(16)}"
    val adminConfig = PostgresConfig(
        host = env.pgHost,
        port = env.pgPort,
        database = env.pgDb,
        schema = "public",
        sslMode = PostgresSslMode.Disable,
    )
    val appCreds = PostgresCredentials(env.pgUser, env.pgPassword)
    val roCreds = PostgresCredentials(env.pgRoUser, env.pgRoPassword)
    PostgresDatabase.open(adminConfig, appCreds).use { adminDb ->
        adminDb.transaction {
            exec("""CREATE SCHEMA "$schemaName"""")
        }
    }

    try {
        PostgresDatabase.open(adminConfig.copy(schema = schemaName), appCreds, roCreds).use { database ->
            ensureKodexCloudPostgresSchema(database)
            grantReadOnlySqlRole(database, env.pgRoUser, enforceReadOnlyRole = false)

            val tokenStore = PostgresDeviceTokenStore(database)
            val oauthHub = CloudOAuthCallbackHub()
            SharedRedisClient.open(RedisConnectionConfig(uri = env.redisUri)).use { sharedRedis ->
                val turnPrefix = "kodex:test:$schemaName"
                val wakeupStream = "$turnPrefix:wakeups"
                RedisTurnStore(sharedRedis, keyPrefix = turnPrefix, wakeupStreamKey = wakeupStream).use { turns ->
                RedisTurnWakeups(sharedRedis, streamKey = wakeupStream).use { wakeups ->
                val environmentBridge = CloudEnvironmentRuntimeBridge(dispatcher = database.ioDispatcher)
                lateinit var acpBridges: AcpBridgeRegistry
                withBackendServicesWithPersistence(
                    home = Path(File(tempRoot, "home").absolutePath),
                    codexHome = Path(File(tempRoot, "codex").absolutePath),
                    agentsHome = Path(File(tempRoot, "agents").absolutePath),
                    defaults = defaultBackendSettings().copy(
                        sessionTitle = SessionTitleSettings(),
                        newSession = KodexNewSessionSettings(providerConfig = AgentProviderSelection.Responses(model = OpenAiModelId("test-model"))),
                    ),
                    providerRepository = if (responsesBaseUrl == null) {
                        cloudTestProviderRepository()
                    } else {
                        InMemoryProviderRepository().apply {
                            assertIs<ProviderMutationResult.Success>(
                                upsertCodexApi(
                                    UpsertCodexApiProviderRequest(
                                        label = "Loopback Responses",
                                        baseUrl = responsesBaseUrl,
                                        apiKey = "loopback-only",
                                    ),
                                    now = Clock.System.now(),
                                ),
                            )
                        }
                    },
                    createLoginClient = { OrchestrationStubLoginClient },
                    turnStore = turns,
                    createClient = { auth ->
                        if (responsesBaseUrl != null) OpenAiClient(auth)
                        else mockOpenAiClient {
                            listModels { OpenAiResult.Success(ModelsResponse(emptyList())) }
                        }
                    },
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
                        ).also { acpBridges = checkNotNull(it.acpBridgeRegistry) }
                    },
                ) { services ->
                    val serverConfig = CloudBackendServerConfig(
                        host = "127.0.0.1",
                        port = 0,
                        tls = CloudTlsConfig(
                            certificatePath = certFile.absolutePath,
                            privateKeyPath = keyFile.absolutePath,
                        ),
                        environmentHub = hubConfig,
                        turnKeyPrefix = turnPrefix,
                    )
                    withCloudBackendServer(
                        protocolVersion = TestBusinessProtocolVersion,
                        config = serverConfig,
                        database = database,
                        tokenStore = tokenStore,
                        services = services,
                        oauthCallbackHub = oauthHub,
                        checkRedisReady = { sharedRedis.ping() },
                        environmentBridge = environmentBridge,
                        acpBridges = acpBridges,
                        sharedRedis = sharedRedis,
                        turnStore = turns,
                        turnWakeupSource = wakeups.asTurnWakeupSource(),
                        drainSessionsOnShutdown = services::shutdownSessions,
                    ) { handle ->
                        assertTrue(handle.isTls, "Expected Direct TLS HTTPS/WSS server")
                        val baseHttps = "https://127.0.0.1:${handle.boundPort}"
                        val httpClient = newOrchestrationTrustingClient(certFile)
                        try {
                            block(
                                LiveTlsCloudContext(
                                    tempRoot = tempRoot,
                                    certFile = certFile,
                                    database = database,
                                    tokenStore = tokenStore,
                                    services = services,
                                    acpBridges = acpBridges,
                                    handle = handle,
                                    httpClient = httpClient,
                                    baseHttps = baseHttps,
                                ),
                            )
                        } finally {
                            httpClient.close()
                        }
                    }
                }
                }
                }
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

private suspend fun loginForBrowserCookie(
    httpClient: HttpClient,
    baseHttps: String,
    frontendToken: String,
): String {
    val resp = httpClient.post("$baseHttps/api/v1/auth/login") {
        contentType(ContentType.Application.Json)
        setBody(buildJsonObject { put("token", frontendToken) }.toString())
    }
    assertEquals(HttpStatusCode.OK, resp.status, "Browser login failed: ${resp.bodyAsText()}")
    val setCookie = resp.headers.getAll(HttpHeaders.SetCookie)?.singleOrNull()
    assertNotNull(setCookie, "Expected Set-Cookie header on login")
    assertTrue(setCookie.contains("kodex_session="))
    assertTrue(setCookie.contains("Secure", ignoreCase = true))
    assertTrue(setCookie.contains("HttpOnly", ignoreCase = true))
    return setCookie.substringBefore(';')
}

private suspend fun fetchEnvironmentsApi(
    baseHttps: String,
    bearerToken: String,
    certFile: File,
): List<EnvironmentDescriptor> = withTestBearerBusiness(baseHttps, bearerToken, certFile) { ports ->
    ports.global.getEnvironments()
}

private fun generateOrchestrationLoopbackCert(certFile: File, keyFile: File) {
    runOpenSsl(
        "req", "-x509", "-newkey", "rsa:2048", "-nodes",
        "-keyout", keyFile.absolutePath,
        "-out", certFile.absolutePath,
        "-days", "1",
        "-subj", "/CN=127.0.0.1",
        "-addext", "subjectAltName=IP:127.0.0.1,DNS:localhost",
    )
}

private fun newOrchestrationTrustingClient(certFile: File): HttpClient {
    val cert = ByteArrayInputStream(certFile.readBytes()).use { stream ->
        CertificateFactory.getInstance("X.509").generateCertificate(stream)
    }
    val trustStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
        load(null, null)
        setCertificateEntry("c3-test-server", cert)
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

private suspend fun awaitPidFromFile(pidFile: File): Long = withTimeout(10.seconds) {
    while (true) {
        if (pidFile.isFile) {
            val parsed = runCatching { pidFile.readText().trim().toLongOrNull() }.getOrNull()
            if (parsed != null && parsed > 0L) return@withTimeout parsed
        }
        delay(25L)
    }
    @Suppress("UNREACHABLE_CODE")
    error("Unreachable")
}

private fun minimalPngBytes(): ByteArray = byteArrayOf(
    0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
    0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
    0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01,
    0x08, 0x06, 0x00, 0x00, 0x00, 0x1F, 0x15, 0xC4.toByte(), 0x89.toByte(),
)

private fun minimalJpegBytes(): ByteArray = byteArrayOf(
    0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(),
    0x00, 0x10, 0x4A, 0x46, 0x49, 0x46, 0x00, 0x01,
    0xFF.toByte(), 0xD9.toByte(),
)


private suspend fun LiveTlsCloudContext.readRunner(agentId: AgentId): AgentRunnerSettings {
    val storage = assertNotNull(services.sessionRepository.getAgentStorage(agentId))
    return storage.getSettingsAt(storage.latestIndex()).runner
}

private suspend inline fun <reified T> LiveTlsCloudContext.postAcpCommand(
    operator: String,
    route: String,
    body: T,
): HttpResponse = httpClient.post("$baseHttps/api/$route") {
    bearerAuth(operator)
    header(BusinessCommandNonceHeader, "${System.currentTimeMillis()}.${UUID.randomUUID()}")
    contentType(ContentType.Application.Json)
    setBody(OrchestrationJson.encodeToString(body))
}

private suspend fun HttpResponse.assertAcpRejection(expected: BusinessErrorCode) {
    val body = bodyAsText()
    assertEquals(expected.status, status.value, body)
    val error = OrchestrationJson.decodeFromString<BusinessError>(body)
    assertEquals(expected, error.code)
    assertEquals(BusinessEffect.NotApplied, error.effect)
}

private fun ControlledAcpPeer.Request.systemPromptAppend(): String {
    val prompt = params.getValue("systemPrompt").jsonObject
    assertEquals("append", prompt.getValue("mode").jsonPrimitive.content)
    return prompt.getValue("content").jsonArray.single().jsonObject.getValue("text").jsonPrimitive.content
}

private fun EnvironmentControlFrame.AcpBridgeOpen.spawnSource(): SessionSpawnSource =
    SessionSpawnSource(
        AgentId(environment.getValue("KODEX_AGENT_ID").toInt()),
        environment.getValue("KODEX_INVOCATION_ID"),
    )

private suspend fun <R> LiveTlsCloudContext.withBridgeBusiness(
    open: EnvironmentControlFrame.AcpBridgeOpen,
    block: suspend (TestBusinessPorts) -> R,
): R = withTestBearerBusiness(
    open.environment.getValue("KODEX_BACKEND_URL"),
    open.environment.getValue("KODEX_BACKEND_TOKEN"),
    certFile,
) { block(it) }

val cloudAcpNewSessionTest by testSuite(
    compartment = { TestCompartment.RealTime },
) {
    val services = testFixture { CloudTestServices.fromEnvironment() }
    test("cross-environment ACP bridge credentials follow the child host and completion wakes the parent") {
        withTimeout(60.seconds) {
            withLiveTlsCloudBackend(services()) { ctx ->
                val environment = EnvironmentId("acp-delegation")
                val childEnvironment = EnvironmentId("acp-delegation-child")
                val daemon = ctx.tokenStore.createToken("ACP daemon", TokenRole.EnvironmentAgent, environment)
                val childDaemon = ctx.tokenStore.createToken("ACP child daemon", TokenRole.EnvironmentAgent, childEnvironment)
                val operator = ctx.tokenStore.createToken("ACP operator", TokenRole.FrontendClient).plaintextToken
                val peer = ControlledAcpPeer(ctx.certFile, supportsSystemPromptAppend = true)
                val childPeer = ControlledAcpPeer(ctx.certFile, supportsSystemPromptAppend = true)
                val repository = ctx.services.sessionRepository

                peer.connected(ctx.handle, environment, daemon.plaintextToken) {
                    childPeer.connected(ctx.handle, childEnvironment, childDaemon.plaintextToken) {
                    withTestBearerBusiness(ctx.baseHttps, operator, ctx.certFile) { api ->
                        // Both controlled peers advertise the same default display name.
                        api.global.renameEnvironment(childEnvironment, "ACP child fixture")
                        val profile = api.global.upsertAcpClientConfig(
                            null, "Fixture ACP", environment.value, "fixture-acp", emptyList(), emptyMap(),
                        )
                        val childProfile = api.global.upsertAcpClientConfig(
                            null, "Child ACP", childEnvironment.value, "fixture-acp", emptyList(), emptyMap(),
                        )
                        val root = api.global.spawnTestSession("/fixture", environment.value, AgentProviderConfig.Acp(profile.id))
                        api.turns.submitTestInput(root, "First parent turn")
                        val firstOpen = peer.bridgeOpens.receive()
                        assertEquals(root, firstOpen.spawnSource().agentId)
                        assertEquals(ctx.baseHttps, firstOpen.environment.getValue("KODEX_BACKEND_URL"))
                        assertTrue(firstOpen.environment.getValue("KODEX_BACKEND_TOKEN").isNotBlank())
                        val newSession = peer.sessionOpens.receive()
                        assertEquals(firstOpen.bridgeId, newSession.bridgeId)
                        assertEquals("session/new", newSession.method)
                        val rootInstructions = newSession.systemPromptAppend()
                        assertContains(rootInstructions, "`kodex agent spawn --name NAME (--message TEXT | --stdin)`")
                        assertFalse("run `kodex agent complete` before finishing" in rootInstructions)
                        val firstPrompt = peer.requests.receive()
                        peer.finish(firstPrompt)
                        api.turns.observeTurnState(root).first { it == TurnState.NotActive }

                        // The wakeup worker does not open a resident session. Retire just this agent's bridge.
                        ctx.acpBridges.closeAgent(root)
                        assertEquals(firstOpen.bridgeId, peer.bridgeCloses.receive().bridgeId)
                        api.turns.submitTestInput(root, "Delegate a short task")
                        val parentOpen = peer.bridgeOpens.receive()
                        val parentSource = parentOpen.spawnSource()
                        assertTrue(parentOpen.bridgeId != firstOpen.bridgeId)
                        assertEquals(firstOpen.generation, parentOpen.generation)
                        assertEquals(ctx.baseHttps, parentOpen.environment.getValue("KODEX_BACKEND_URL"))
                        assertEquals(root, parentSource.agentId)
                        assertTrue(firstOpen.spawnSource().invocationId != parentSource.invocationId)
                        assertTrue(firstOpen.environment.getValue("KODEX_BACKEND_TOKEN") != parentOpen.environment.getValue("KODEX_BACKEND_TOKEN"))
                        val resumed = peer.sessionOpens.receive()
                        assertEquals(parentOpen.bridgeId, resumed.bridgeId)
                        assertEquals("session/resume", resumed.method)
                        assertEquals(firstPrompt.sessionId, resumed.sessionId)
                        assertEquals(rootInstructions, resumed.systemPromptAppend())
                        val parentPrompt = peer.requests.receive()

                        val task = "Inspect the fixture and report its status."
                        val name = "Fixture reviewer"
                        val request = SubagentSpawnRequest(
                            parentSource, name, task,
                            cwd = AgentCwd(childEnvironment.value, "/fixture"),
                            providerConfig = AgentProviderConfig.Acp(childProfile.id),
                            requestUserInputMode = RequestUserInputMode.NoQuestion,
                        )
                        val childEnvironmentName = api.global.getEnvironments()
                            .single { it.environmentId == childEnvironment }.displayName
                        fun bridgeCli(open: EnvironmentControlFrame.AcpBridgeOpen) = TestCloudCliCommands(
                            ctx.httpClient,
                            open.environment.getValue("KODEX_BACKEND_URL"),
                            open.environment.getValue("KODEX_BACKEND_TOKEN"),
                        )
                        val spawnArgs = arrayOf(
                            "agent", "spawn", "--name", name, "--message", task,
                            "--acp-client", childProfile.id, "--request-user-input-mode", "no_question",
                        )
                        bridgeCli(firstOpen).run(*spawnArgs, "--cwd", "$childEnvironmentName:/fixture")
                            .assertBusinessError(BusinessErrorCode.UNAUTHENTICATED)
                        assertEquals(SubagentSpawnResult.Rejected(SubagentSpawnRejection.InvalidConfiguration),
                            ctx.services.agent.spawnSubagent(request.copy(providerConfig = null)))
                        assertEquals(SubagentSpawnResult.Rejected(SubagentSpawnRejection.InvalidDirectory),
                            ctx.services.agent.spawnSubagent(request.copy(cwd = AgentCwd(childEnvironment.value, "relative"))))
                        val receipt = bridgeCli(parentOpen).run(*spawnArgs, "--cwd", "$childEnvironmentName:/fixture")
                            .spawnedSubagent()
                        assertEquals(root, receipt.rootAgentId)
                        assertEquals(root, receipt.parentAgentId)
                        val child = receipt.agentId
                        assertTrue(child != root)
                        val childRecord = assertNotNull(repository.getAgentRecord(child))
                        assertEquals(root, childRecord.parentAgentId)
                        assertEquals(root, childRecord.rootAgentId)
                        assertIs<TurnPhase.RequestLlm>(assertIs<TurnState.Active>(repository.turnStore.getTurnState(root)).phase)
                        val parentStorage = assertNotNull(repository.getAgentStorage(root))
                        val created = parentStorage.getCommitsIn(0..parentStorage.latestIndex(), setOf(AgentCommitType.EventSubagentCreated)).single()
                        assertEquals(StableSubagentCreatedEvent(child, name), created.commit)

                        val childOpen = childPeer.bridgeOpens.receive()
                        assertEquals(child, childOpen.spawnSource().agentId)
                        assertEquals(ctx.baseHttps, childOpen.environment.getValue("KODEX_BACKEND_URL"))
                        val childSession = childPeer.sessionOpens.receive()
                        assertEquals(childOpen.bridgeId, childSession.bridgeId)
                        assertEquals("session/new", childSession.method)
                        val childInstructions = childSession.systemPromptAppend()
                        assertContains(childInstructions, "You are subagent #$child, delegated by Agent #$root.")
                        assertContains(childInstructions, "Your Agent hierarchy (root to you) is $root → $child.")
                        assertContains(childInstructions, "Work from the task you received and match its language;")
                        assertContains(childInstructions, "run `kodex agent complete --success`")
                        val childPrompt = childPeer.requests.receive()
                        assertEquals(childOpen.bridgeId, childPrompt.bridgeId)
                        assertEquals(2, childPrompt.texts.size)
                        assertContains(childPrompt.texts[0], "<acp_runtime_state>")
                        assertContains(childPrompt.texts[0], "NoQuestion")
                        assertFalse("kodex ask" in childPrompt.texts[0])
                        assertEquals(listOf(task), childPrompt.businessTexts)
                        val childStorage = assertNotNull(repository.getAgentStorage(child))
                        assertEquals(RequestUserInputMode.NoQuestion, childStorage.getSettingsAt(0).requestUserInputMode)
                        assertEquals(AgentCwd(childEnvironment.value, "/fixture"), api.agent.getWorkspace(child))
                        val input = childStorage.getCommitsIn(0..childStorage.latestIndex(), setOf(AgentCommitType.UserMessage)).single()
                        assertEquals(StableUserMessage(listOf(ContentItem.InputText(task))), input.commit)

                        peer.finish(parentPrompt)
                        api.turns.observeTurnState(root).first { it == TurnState.NotActive }
                        ctx.withBridgeBusiness(childOpen) {
                            val source = childOpen.spawnSource()
                            assertEquals(AgentCwd(childEnvironment.value, "/fixture"), it.agent.getWorkspace(child))
                            it.turns.completeAgent(source.agentId, BusinessRequests.CompleteAgent(source.invocationId))
                        }
                        val completed = StableSubagentCompletedEvent(child)
                        assertTrue(assertNotNull(repository.getAgentRecord(child)).completed)
                        val completionPrompt = peer.requests.receive()
                        assertEquals(parentOpen.bridgeId, completionPrompt.bridgeId)
                        assertEquals(listOf("[${completed.notice}]"), completionPrompt.texts)
                        val completion = parentStorage.getCommitsIn(0..parentStorage.latestIndex(), setOf(AgentCommitType.EventSubagentCompleted)).single()
                        assertEquals(completed, completion.commit)
                        assertTrue(completion.index > created.index)
                        childPeer.finish(childPrompt)
                        peer.finish(completionPrompt)
                        api.turns.observeTurnState(child).first { it == TurnState.NotActive }
                        api.turns.observeTurnState(root).first { it == TurnState.NotActive }
                    }
                    }
                }
            }
        }
    }

    test("G45 spawns a root from a non-local default ACP configuration and reconnects on its new generation") {
        withTimeout(60.seconds) {
            lateinit var cloud: LiveTlsCloudContext
            val environmentId = EnvironmentId("new-session-acp")
            withLiveTlsCloudBackend(services()) { ctx ->
                cloud = ctx
                val daemon = ctx.tokenStore.createToken("acp-daemon", TokenRole.EnvironmentAgent, environmentId)
                val operator = ctx.tokenStore.createToken("acp-operator", TokenRole.FrontendClient).plaintextToken
                val peer = ControlledAcpPeer(ctx.certFile)
                val cwd = "/fixture"
                lateinit var configId: String
                lateinit var external: String
                var root = AgentId(0)
                peer.connected(ctx.handle, environmentId, daemon.plaintextToken) {
                    withTestBearerBusiness(ctx.baseHttps, operator, ctx.certFile) { api ->
                        val stored = api.global.upsertAcpClientConfig(
                            null, "Fixture ACP", environmentId.value, "fixture-acp", listOf("--test"), mapOf("default" to "stored"),
                        )
                        val selected = api.global.listAcpClientConfigs().single()
                        configId = selected.id
                        assertEquals(stored.id, selected.id)
                        assertTrue(selected.online)
                        val acpEnvsOutput = TestCloudCliCommands(ctx.httpClient, ctx.baseHttps, operator)
                            .run("acp", "envs").requireSuccess()
                        val acpEnvironments = AcpCliOutputJson.decodeFromString(
                            ListSerializer(AcpEnvironmentSummary.serializer()), acpEnvsOutput,
                        )
                        assertEquals(listOf(AcpEnvironmentSummary(selected.environmentName, online = true)), acpEnvironments)
                        val probed = api.global.probeAcpClientConfigOptions(selected.id, cwd)
                        assertEquals(selected.id, probed.id)
                        assertEquals("fixture-option", probed.cachedConfigOptions.single().id)
                        assertEquals(probed.cachedConfigOptions, api.global.listAcpClientConfigs().single().cachedConfigOptions)
                        val probeOpen = peer.bridgeOpens.receive()
                        assertEquals(probeOpen.bridgeId, peer.bridgeCloses.receive().bridgeId)
                        assertTrue(probeOpen.environment.isEmpty())

                        val settings = api.global.getSettings()
                        val acpDefaults = KodexNewSessionSettings(
                            environmentId.value, AgentProviderConfig.Acp(configId, mapOf("parent" to "retained")),
                        )
                        val invalid = assertFailsWith<BusinessCallException> {
                            api.global.compareAndSetSettings(settings, settings.copy(
                                newSession = acpDefaults.copy(defaultEnvironmentId = "other-env"),
                            ))
                        }
                        assertEquals(BusinessErrorCode.INVALID_SETTINGS, invalid.reportedError?.code)
                        assertEquals(settings, api.global.getSettings())
                        assertTrue(api.global.compareAndSetSettings(settings, settings.copy(newSession = acpDefaults)))
                        root = assertIs<SessionSpawnResult.Created>(api.global.spawnSession(SessionSpawnRequest())).rootAgentId
                        assertEquals(root, api.global.listTaskSessions().entries.single().rootAgentId)
                        assertEquals(AgentCwd(environmentId.value, cwd), api.agent.getWorkspace(root))
                        assertEquals(AgentProviderConfig.Acp(configId, mapOf("default" to "stored", "parent" to "retained")),
                            ctx.readRunner(root).providerConfig)
                        synchronized(ctx.handle.environmentHub.stateLock) {
                            assertTrue(ctx.handle.environmentHub.liveSessions.getValue(environmentId).acpBridges.isEmpty())
                        }

                        api.turns.submitTestInput(root, "first prompt")
                        val opened = peer.bridgeOpens.receive()
                        assertEquals(probeOpen.generation, opened.generation)
                        assertEquals(stored.command, opened.command)
                        assertEquals(stored.args, opened.args)
                        assertEquals(ctx.baseHttps, opened.environment["KODEX_BACKEND_URL"])
                        assertEquals(root.value.toString(), opened.environment["KODEX_AGENT_ID"])
                        assertTrue(opened.environment.getValue("KODEX_BACKEND_TOKEN").isNotBlank())
                        val prompt = peer.requests.receive()
                        assertEquals(opened.bridgeId, prompt.bridgeId, "G45 itself should not open a separate bridge")
                        assertEquals("session/prompt", prompt.method)
                        assertEquals(listOf("first prompt"), prompt.businessTexts)
                        external = prompt.sessionId
                        peer.finish(prompt)
                        api.turns.observeTurnState(root).first { it == TurnState.NotActive }
                        val storage = assertNotNull(ctx.services.sessionRepository.getAgentStorage(root))
                        assertEquals(external, assertIs<ContinuationCursor.Acp>(
                            storage.latestActiveContinuation(storage.cacheNonce(), storage.latestIndex())?.cursor,
                        ).externalSessionId)
                    }
                }
                ctx.handle.environmentHub.environments.first { it.single().status == EnvironmentStatus.Offline }
                withTestBearerBusiness(ctx.baseHttps, operator, ctx.certFile) { api ->
                    val offline = api.global.listAcpClientConfigs().single()
                    assertEquals(configId, offline.id)
                    assertFalse(offline.online)
                    ctx.postAcpCommand(operator, "acp/clients/probe", BusinessRequests.ProbeAcpClientConfig(configId, cwd))
                        .assertAcpRejection(BusinessErrorCode.UNAVAILABLE)
                    assertEquals(SessionSpawnResult.Rejected(SessionSpawnRejection.EnvironmentOffline),
                        api.global.spawnSession(SessionSpawnRequest()))
                    assertEquals(root, api.global.listTaskSessions().entries.single().rootAgentId)
                }
                val replacement = ControlledAcpPeer(ctx.certFile)
                replacement.connected(ctx.handle, environmentId, daemon.plaintextToken) {
                    withTestBearerBusiness(ctx.baseHttps, operator, ctx.certFile) { api ->
                        assertTrue(api.global.listAcpClientConfigs().single().online)
                        api.turns.submitTestInput(root, "after reconnect")
                        val opened = replacement.bridgeOpens.receive()
                        assertEquals(ConnectionGeneration(2L), opened.generation)
                        val prompt = replacement.requests.receive()
                        assertEquals(opened.bridgeId, prompt.bridgeId)
                        assertEquals(external, prompt.sessionId)
                        assertEquals(listOf("after reconnect"), prompt.businessTexts)

                        ctx.services.shutdownSessions()
                        assertTrue(ctx.services.sessionRepository.openSessions.value.isEmpty())
                        // The registry owns the active bridge independently of session residency.
                        ctx.acpBridges.close()
                        assertEquals(opened.bridgeId, replacement.bridgeCloses.receive().bridgeId)
                    }
                }
            }
            assertTrue(cloud.services.sessionRepository.openSessions.value.isEmpty())
            assertNull(cloud.handle.environmentHub.activeGeneration(environmentId))
        }
    }

    test("disconnecting an ACP child's environment leaves the other environment's active parent bridge intact") {
        withTimeout(60.seconds) {
            withLiveTlsCloudBackend(services()) { ctx ->
                val alpha = EnvironmentId("isolation-parent")
                val beta = EnvironmentId("isolation-child")
                val alphaToken = ctx.tokenStore.createToken("parent daemon", TokenRole.EnvironmentAgent, alpha).plaintextToken
                val betaToken = ctx.tokenStore.createToken("child daemon", TokenRole.EnvironmentAgent, beta).plaintextToken
                val operator = ctx.tokenStore.createToken("isolation operator", TokenRole.FrontendClient).plaintextToken
                val parentPeer = ControlledAcpPeer(ctx.certFile)
                val childPeer = ControlledAcpPeer(ctx.certFile)
                parentPeer.connected(ctx.handle, alpha, alphaToken) {
                    withTestBearerBusiness(ctx.baseHttps, operator, ctx.certFile) { api ->
                        val parentProfile = api.global.upsertAcpClientConfig(
                            null, "Parent", alpha.value, "fixture-acp", emptyList(), emptyMap(),
                        )
                        val parent = api.global.spawnTestSession("/fixture", alpha.value, AgentProviderConfig.Acp(parentProfile.id))
                        api.turns.submitTestInput(parent, "Parent stays active")
                        val parentOpen = parentPeer.bridgeOpens.receive()
                        val parentPrompt = parentPeer.requests.receive()
                        var child: AgentId? = null
                        childPeer.connected(ctx.handle, beta, betaToken) {
                            val childProfile = api.global.upsertAcpClientConfig(
                                null, "Child", beta.value, "fixture-acp", emptyList(), emptyMap(),
                            )
                            child = assertIs<SubagentSpawnResult.Created>(ctx.services.agent.spawnSubagent(SubagentSpawnRequest(
                                parentOpen.spawnSource(), "child", "Child interrupted",
                                cwd = AgentCwd(beta.value, "~"), providerConfig = AgentProviderConfig.Acp(childProfile.id),
                            ))).agentId
                            val open = childPeer.bridgeOpens.receive()
                            assertEquals(child, open.spawnSource().agentId)
                            assertEquals(open.bridgeId, childPeer.requests.receive().bridgeId)
                            assertIs<TurnState.Active>(api.turns.observeTurnState(checkNotNull(child)).first())
                        }
                        ctx.handle.environmentHub.environments.first { rows ->
                            rows.any { it.environmentId == beta && it.status == EnvironmentStatus.Offline }
                        }
                        api.turns.observeTurnState(checkNotNull(child)).first { it == TurnState.NotActive }
                        assertIs<TurnState.Active>(api.turns.observeTurnState(parent).first())
                        assertEquals(parentOpen.generation, ctx.handle.environmentHub.activeGeneration(alpha))
                        assertEquals(AgentCwd(alpha.value, "/fixture"), api.agent.getWorkspace(parent))
                        parentPeer.finish(parentPrompt)
                        api.turns.observeTurnState(parent).first { it == TurnState.NotActive }
                        assertTrue(parentPeer.bridgeCloses.tryReceive().isFailure)
                    }
                }
            }
        }
    }

    test("Session spawn, subagent spawn and A61 validate the registered ACP binding before writing") {
        withTimeout(60.seconds) {
            withLiveTlsCloudBackend(services()) { ctx ->
                val environment = EnvironmentId("acp-binding")
                val other = EnvironmentId("acp-binding-other")
                val daemon = ctx.tokenStore.createToken("binding daemon", TokenRole.EnvironmentAgent, environment)
                val otherDaemon = ctx.tokenStore.createToken("other binding daemon", TokenRole.EnvironmentAgent, other)
                val operator = ctx.tokenStore.createToken("binding operator", TokenRole.FrontendClient).plaintextToken
                val peer = ControlledAcpPeer(ctx.certFile)
                val cwd = "/fixture"
                peer.connected(ctx.handle, environment, daemon.plaintextToken) {
                    ControlledAcpPeer(ctx.certFile).connected(ctx.handle, other, otherDaemon.plaintextToken) {
                        withTestBearerBusiness(ctx.baseHttps, operator, ctx.certFile) { api ->
                            val configured = api.global.upsertAcpClientConfig(
                                "chosen", "Chosen", environment.value, "fixture-acp", emptyList(), mapOf("shared" to "default"),
                            )
                            val wrong = api.global.upsertAcpClientConfig(
                                "other-profile", "Other", other.value, "fixture-other", emptyList(), emptyMap(),
                            )
                            val workspace = AgentCwd(environment.value, cwd)
                            val parentConfig = AgentProviderConfig.Acp(configured.id, mapOf("parent" to "only", "shared" to "parent"))
                            val root = api.global.spawnTestSession(cwd, environment.value, parentConfig)
                            val builtIn = api.global.spawnTestSession(cwd, environment.value)
                            val originalBuiltIn = assertIs<AgentRunnerSettings.Responses>(ctx.readRunner(builtIn))
                            api.turns.submitTestInput(root, "parent")
                            val parentOpen = peer.bridgeOpens.receive()
                            val parentPrompt = peer.requests.receive()
                            val source = parentOpen.spawnSource()
                            assertEquals(root, source.agentId)
                            val spawn = SessionSpawnRequest(workspace, source = source)
                            val child = SubagentSpawnRequest(source, "child", "delegated")
                            suspend fun switch(id: String): String {
                                val command = TurnControlRequests.SwitchLlm(java.util.UUID.randomUUID().toString(), null,
                                    ExecutionConfigurationIntent.Target(workspace, ExecutionRunnerTarget.Acp(id, mapOf("switch" to "only"))))
                                return api.turns.switchLlm(builtIn, command).commandId
                            }

                            val before = api.global.queryAgentSql("SELECT agent_id FROM agents ORDER BY agent_id")
                            assertNotNull(before.rows)
                            for (id in listOf("missing-profile", wrong.id)) {
                                assertEquals(SessionSpawnResult.Rejected(SessionSpawnRejection.InvalidConfiguration),
                                    api.global.spawnSession(spawn.copy(providerConfig = AgentProviderConfig.Acp(id))))
                                assertEquals(SubagentSpawnResult.Rejected(SubagentSpawnRejection.InvalidConfiguration),
                                    ctx.services.agent.spawnSubagent(child.copy(providerConfig = AgentProviderConfig.Acp(id))))
                            }
                            assertEquals(SessionSpawnResult.Rejected(SessionSpawnRejection.InvalidConfiguration),
                                api.global.spawnSession(spawn.copy(cwd = AgentCwd(other.value, cwd))))
                            assertEquals(before.rows, api.global.queryAgentSql("SELECT agent_id FROM agents ORDER BY agent_id").rows)
                            assertEquals(originalBuiltIn, ctx.readRunner(builtIn))
                            assertEquals(workspace, api.agent.getWorkspace(builtIn))

                            val explicitOptions = mapOf("shared" to "request")
                            for ((selection, expected) in listOf(AgentProviderConfig.Acp(configured.id, explicitOptions) to explicitOptions,
                                null to parentConfig.configOverrides)) {
                                val spawned = assertIs<SessionSpawnResult.Created>(api.global.spawnSession(spawn.copy(providerConfig = selection)))
                                assertEquals(AgentProviderConfig.Acp(configured.id, expected), ctx.readRunner(spawned.rootAgentId).providerConfig)
                                val spawnedChild = assertIs<SubagentSpawnResult.Created>(ctx.services.agent.spawnSubagent(child.copy(providerConfig = selection)))
                                var childPrompt = peer.requests.receive()
                                while (childPrompt.method == "session/cancel") childPrompt = peer.requests.receive()
                                assertEquals("session/prompt", childPrompt.method)
                                assertEquals(listOf("delegated"), childPrompt.businessTexts)
                                assertTrue(childPrompt.sessionId != parentPrompt.sessionId)
                                val runner = assertIs<AgentRunnerSettings.Acp>(ctx.readRunner(spawnedChild.agentId))
                                assertEquals(AgentProviderConfig.Acp(configured.id, expected), runner.providerConfig)
                                api.turns.completeAgent(spawnedChild.agentId, BusinessRequests.CompleteAgent())
                                peer.finish(childPrompt)
                                api.turns.observeTurnState(spawnedChild.agentId).first { it == TurnState.NotActive }
                            }
                            peer.finish(parentPrompt)
                            val drainRoot = launch {
                                while (true) {
                                    val req = peer.requests.receive()
                                    if (req.method == "session/prompt") peer.finish(req)
                                }
                            }
                            try {
                                api.turns.observeTurnState(root).first { it == TurnState.NotActive }
                            } finally {
                                drainRoot.cancelAndJoin()
                            }
                            val previousHead = api.turns.getHead(builtIn)
                            switch(configured.id)
                            api.turns.observeHead(builtIn).first { it.headIndex > previousHead.headIndex }
                            assertEquals(AgentProviderConfig.Acp(configured.id, mapOf("shared" to "default", "switch" to "only")), ctx.readRunner(builtIn).providerConfig)
                            assertTrue(api.global.deleteAcpClientConfig(wrong.id))
                            assertEquals(configured.id, api.global.listAcpClientConfigs().single().id)
                        }
                    }
                }
            }
        }
    }

    test("in-place ACP client launch edit, cross-env 409, referenced-delete 409, mid-probe launch change, and CLI diagnostics work end-to-end") {
        withTimeout(60.seconds) {
            withLiveTlsCloudBackend(services()) { ctx ->
                val envA = EnvironmentId("acp-edit-env-a")
                val envB = EnvironmentId("acp-edit-env-b")
                val daemonA = ctx.tokenStore.createToken("edit daemon a", TokenRole.EnvironmentAgent, envA)
                val daemonB = ctx.tokenStore.createToken("edit daemon b", TokenRole.EnvironmentAgent, envB)
                val operator = ctx.tokenStore.createToken("edit operator", TokenRole.FrontendClient).plaintextToken
                var probeGate: CompletableDeferred<Unit>? = null
                val peerA = ControlledAcpPeer(
                    trustCertFile = ctx.certFile,
                    beforeBridgeReady = { probeGate?.await() },
                )
                val peerB = ControlledAcpPeer(ctx.certFile)
                val cli = TestCloudCliCommands(ctx.httpClient, ctx.baseHttps, operator)

                peerA.connected(ctx.handle, envA, daemonA.plaintextToken) {
                    peerB.connected(ctx.handle, envB, daemonB.plaintextToken) {
                        withTestBearerBusiness(ctx.baseHttps, operator, ctx.certFile) { api ->
                            // 1) Create profile, probe to populate cache, then rename-only edit preserves cache.
                            val created = api.global.upsertAcpClientConfig(
                                id = "acp-edit-1",
                                name = "Initial ACP",
                                environmentId = envA.value,
                                command = "fixture-acp",
                                args = listOf("--v1"),
                                defaults = mapOf("model" to "m1"),
                            )
                            val probed = api.global.probeAcpClientConfigOptions(created.id, "/fixture")
                            assertEquals("fixture-option", probed.cachedConfigOptions.single().id)
                            val firstProbeOpen = peerA.bridgeOpens.receive()
                            assertEquals(firstProbeOpen.bridgeId, peerA.bridgeCloses.receive().bridgeId)

                            val renamed = api.global.upsertAcpClientConfig(
                                id = "acp-edit-1",
                                name = "Renamed ACP",
                                environmentId = envA.value,
                                command = "fixture-acp",
                                args = listOf("--v1"),
                                defaults = mapOf("model" to "m2"),
                            )
                            assertEquals(probed.cachedConfigOptions, renamed.cachedConfigOptions)

                            // 2) Same-ID in-place command/args edit via CLI updates profile and clears stale cache.
                            val cliEditedJson = cli.run(
                                "acp", "client", "add",
                                "--id", "acp-edit-1",
                                "--name", "Edited ACP",
                                "--env", envA.value,
                                "--command", "fixture-acp",
                                "--arg", "--v2",
                                "--arg", "with space",
                                "--default", "model=m3",
                            ).requireSuccess()
                            val cliEdited = AcpCliOutputJson.decodeFromString(AcpClientConfig.serializer(), cliEditedJson)
                            assertEquals("acp-edit-1", cliEdited.id)
                            assertEquals(envA.value, cliEdited.environmentId)
                            assertEquals(listOf("--v2", "with space"), cliEdited.args)
                            assertEquals(mapOf("model" to "m3"), cliEdited.defaults)
                            assertTrue(cliEdited.cachedConfigOptions.isEmpty())

                            // 3) G103 cross-environment conflict via HTTP returns 409 + details + requestId + NotApplied + zero side effects.
                            val crossEnvHttp = ctx.postAcpCommand(
                                operator,
                                "acp/clients",
                                BusinessRequests.UpsertAcpClientConfig(
                                    id = "acp-edit-1",
                                    name = "Moved",
                                    environmentId = envB.value,
                                    command = "fixture-acp",
                                    args = listOf("--v2"),
                                    defaults = emptyMap(),
                                ),
                            )
                            val crossEnvBody = crossEnvHttp.bodyAsText()
                            assertEquals(HttpStatusCode.Conflict.value, crossEnvHttp.status.value, crossEnvBody)
                            val crossEnvError = OrchestrationJson.decodeFromString<BusinessError>(crossEnvBody)
                            assertEquals(BusinessErrorCode.ACP_CLIENT_CONFIG_CONFLICT, crossEnvError.code)
                            assertEquals(BusinessEffect.NotApplied, crossEnvError.effect)
                            assertTrue(crossEnvError.requestId.isNotBlank())
                            val crossDetails = assertNotNull(crossEnvError.details).jsonObject
                            assertTrue("acp-edit-1" in crossDetails["message"]?.jsonPrimitive?.content.orEmpty(), crossEnvBody)
                            assertTrue(crossDetails["cause"]?.jsonPrimitive?.content.orEmpty().isNotBlank(), crossEnvBody)

                            // 4) Cross-environment conflict via real /api/cli returns 409 diagnostic (not 500 INTERNAL).
                            val crossEnvCli = cli.run(
                                "acp", "client", "add",
                                "--id", "acp-edit-1",
                                "--name", "Moved CLI",
                                "--env", envB.value,
                                "--command", "fixture-acp",
                            )
                            assertEquals(HttpStatusCode.Conflict, crossEnvCli.status, crossEnvCli.body)
                            assertEquals(1, crossEnvCli.exitCode, crossEnvCli.body)
                            assertTrue(crossEnvCli.body.startsWith("ACP_CLIENT_CONFIG_CONFLICT (HTTP 409): "), crossEnvCli.body)
                            assertTrue("acp-edit-1" in crossEnvCli.body, crossEnvCli.body)

                            // Existing ID -> unknown env is 409 conflict; new ID -> unknown env is 400 INVALID_REQUEST.
                            ctx.postAcpCommand(
                                operator,
                                "acp/clients",
                                BusinessRequests.UpsertAcpClientConfig(
                                    id = "acp-edit-1",
                                    name = "Unknown Env Move",
                                    environmentId = "does-not-exist",
                                    command = "fixture-acp",
                                ),
                            ).assertAcpRejection(BusinessErrorCode.ACP_CLIENT_CONFIG_CONFLICT)
                            ctx.postAcpCommand(
                                operator,
                                "acp/clients",
                                BusinessRequests.UpsertAcpClientConfig(
                                    id = "brand-new-acp",
                                    name = "Unknown Env New",
                                    environmentId = "does-not-exist",
                                    command = "fixture-acp",
                                ),
                            ).assertAcpRejection(BusinessErrorCode.INVALID_REQUEST)
                            assertEquals(cliEdited, api.global.listAcpClientConfigs().single())

                            // 5) G105 mid-probe launch change rejects with UNAVAILABLE and does not write stale cache.
                            val gate = CompletableDeferred<Unit>()
                            probeGate = gate
                            val staleProbe = async {
                                ctx.postAcpCommand(
                                    operator,
                                    "acp/clients/probe",
                                    BusinessRequests.ProbeAcpClientConfig("acp-edit-1", "/fixture"),
                                )
                            }
                            val midProbeOpen = peerA.bridgeOpens.receive()
                            val bumped = api.global.upsertAcpClientConfig(
                                id = "acp-edit-1",
                                name = "Edited ACP",
                                environmentId = envA.value,
                                command = "fixture-acp",
                                args = listOf("--v3"),
                                defaults = mapOf("model" to "m3"),
                            )
                            assertEquals(listOf("--v3"), bumped.args)
                            gate.complete(Unit)
                            probeGate = null
                            val staleProbeResp = staleProbe.await()
                            staleProbeResp.assertAcpRejection(BusinessErrorCode.UNAVAILABLE)
                            assertEquals(midProbeOpen.bridgeId, peerA.bridgeCloses.receive().bridgeId)
                            assertTrue(api.global.listAcpClientConfigs().single().cachedConfigOptions.isEmpty())

                            // 6) G104 referenced-delete 409 over HTTP and CLI, then clean delete after session deletion.
                            val referencingRoot = api.global.spawnTestSession(
                                cwd = "/fixture",
                                environmentId = envA.value,
                                providerConfig = AgentProviderConfig.Acp("acp-edit-1"),
                            )
                            val deleteConflictHttp = ctx.postAcpCommand(
                                operator,
                                "acp/clients/delete",
                                BusinessRequests.DeleteAcpClientConfig("acp-edit-1"),
                            )
                            val deleteConflictBody = deleteConflictHttp.bodyAsText()
                            assertEquals(HttpStatusCode.Conflict.value, deleteConflictHttp.status.value, deleteConflictBody)
                            val deleteConflictErr = OrchestrationJson.decodeFromString<BusinessError>(deleteConflictBody)
                            assertEquals(BusinessErrorCode.ACP_CLIENT_CONFIG_CONFLICT, deleteConflictErr.code)
                            assertEquals(BusinessEffect.NotApplied, deleteConflictErr.effect)
                            assertTrue(deleteConflictErr.requestId.isNotBlank())
                            val deleteDetails = assertNotNull(deleteConflictErr.details).jsonObject
                            assertTrue(deleteDetails["message"]?.jsonPrimitive?.content.orEmpty().isNotBlank(), deleteConflictBody)
                            assertTrue(deleteDetails["cause"]?.jsonPrimitive?.content.orEmpty().isNotBlank(), deleteConflictBody)

                            val deleteConflictCli = cli.run("acp", "client", "delete", "--id", "acp-edit-1")
                            assertEquals(HttpStatusCode.Conflict, deleteConflictCli.status, deleteConflictCli.body)
                            assertEquals(1, deleteConflictCli.exitCode, deleteConflictCli.body)
                            assertTrue(deleteConflictCli.body.startsWith("ACP_CLIENT_CONFIG_CONFLICT (HTTP 409): "), deleteConflictCli.body)
                            assertEquals(1, api.global.listAcpClientConfigs().size)

                            assertTrue(api.global.deleteSession(referencingRoot))
                            assertTrue(api.global.deleteAcpClientConfig("acp-edit-1"))
                            assertTrue(api.global.listAcpClientConfigs().isEmpty())
                        }
                    }
                }
            }
        }
    }
}

val cloudOrchestrationEndToEndTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("built-in Responses child sends persisted ancestry as developer input and omits top-level instructions") {
        val env = CloudTestServices.fromEnvironment()
        val childRequest = CompletableDeferred<JsonObject>()
        val upstream = embeddedServer(Jetty, host = "127.0.0.1", port = 0) {
            routing {
                get("/models") { call.respondText("""{"models":[]}""", ContentType.Application.Json) }
                post("/responses") {
                    childRequest.complete(OrchestrationJson.parseToJsonElement(call.receiveText()).jsonObject)
                    call.respondText(
                        """
                        event: response.output_item.done
                        data: {"type":"response.output_item.done","output_index":0,"item":{"type":"message","id":"msg-child","role":"assistant","content":[{"type":"output_text","text":"完成"}],"phase":"final_answer"}}

                        event: response.completed
                        data: {"type":"response.completed","response":{"id":"resp-child","end_turn":true}}
                        """.trimIndent() + "\n\n",
                        ContentType.Text.EventStream,
                    )
                }
            }
        }
        try {
            withTimeout(60.seconds) {
                upstream.startSuspend()
                val baseUrl = "http://127.0.0.1:${upstream.engine.resolvedConnectors().single().port}"
                withLiveTlsCloudBackend(env, responsesBaseUrl = baseUrl) { ctx ->
                    val environment = EnvironmentId("responses-delegation")
                    val daemon = ctx.tokenStore.createToken("delegation daemon", TokenRole.EnvironmentAgent, environment)
                    val operator = ctx.tokenStore.createToken("delegation operator", TokenRole.FrontendClient).plaintextToken
                    val peer = ControlledAcpPeer(ctx.certFile)
                    val repository = ctx.services.sessionRepository
                    peer.connected(ctx.handle, environment, daemon.plaintextToken) {
                        withTestBearerBusiness(ctx.baseHttps, operator, ctx.certFile) { api ->
                            val profile = api.global.upsertAcpClientConfig(
                                null, "Fixture ACP", environment.value, "fixture-acp", emptyList(), emptyMap(),
                            )
                            val root = api.global.spawnTestSession("/fixture", environment.value, AgentProviderConfig.Acp(profile.id))
                            api.turns.submitTestInput(root, "Delegate to a parent agent")
                            val rootOpen = peer.bridgeOpens.receive()
                            val rootPrompt = peer.requests.receive()
                            val parent = assertIs<SubagentSpawnResult.Created>(ctx.services.agent.spawnSubagent(
                                SubagentSpawnRequest(rootOpen.spawnSource(), "Parent", "Delegate to a Responses child"),
                            )).agentId
                            val parentOpen = peer.bridgeOpens.receive()
                            assertEquals(parent, parentOpen.spawnSource().agentId)
                            val parentPrompt = peer.requests.receive()

                            val task = "请检查夹具并报告状态。"
                            val child = assertIs<SubagentSpawnResult.Created>(ctx.services.agent.spawnSubagent(
                                SubagentSpawnRequest(
                                    parentOpen.spawnSource(), "Responses child", task,
                                    providerConfig = AgentProviderSelection.Responses(model = OpenAiModelId("test-model")),
                                ),
                            )).agentId
                            val childRecord = assertNotNull(repository.getAgentRecord(child))
                            assertEquals(root, childRecord.rootAgentId)
                            assertEquals(parent, childRecord.parentAgentId)
                            val childStorage = assertNotNull(repository.getAgentStorage(child))
                            assertEquals("", childStorage.getSettingsAt(0).instructions)

                            val wire = childRequest.await()
                            assertFalse("instructions" in wire, "Empty instructions must be absent from the wire request")
                            val input = wire.getValue("input").jsonArray.map { it.jsonObject }
                            val developerText = input.filter { it["role"]?.jsonPrimitive?.content == "developer" }
                                .flatMap { it.getValue("content").jsonArray }
                                .joinToString("\n") { it.jsonObject.getValue("text").jsonPrimitive.content }
                            assertContains(developerText, "You are subagent #$child, delegated by Agent #$parent.")
                            assertContains(developerText, "Your Agent hierarchy (root to you) is $root → $parent → $child.")
                            assertContains(developerText, "Work from the task you received and match its language;")
                            assertContains(developerText, "run `kodex agent complete --success`")
                            val userText = input.filter { it["role"]?.jsonPrimitive?.content == "user" }
                                .flatMap { it.getValue("content").jsonArray }
                                .map { it.jsonObject.getValue("text").jsonPrimitive.content }
                            assertContains(userText, task)

                            val final = withTimeout(15.seconds) {
                                api.turns.observeHead(child).first { head ->
                                    childStorage.getCommitsIn(
                                        0..head.headIndex, setOf(AgentCommitType.AssistantMessageFinal),
                                    ).isNotEmpty()
                                }
                                childStorage.getCommitsIn(
                                    0..childStorage.latestIndex(), setOf(AgentCommitType.AssistantMessageFinal),
                                ).first()
                            }
                            api.turns.completeAgent(child, BusinessRequests.CompleteAgent())
                            api.turns.observeTurnState(child).first { it == TurnState.NotActive }
                            assertEquals(listOf(ContentItem.OutputText("完成")), assertIs<StableAssistantMessage>(final.commit).content)
                            api.turns.completeAgent(parent, BusinessRequests.CompleteAgent())
                            peer.finish(parentPrompt)
                            val drainPrompts = launch {
                                while (true) {
                                    val req = peer.requests.receive()
                                    if (req.method == "session/prompt") peer.finish(req)
                                }
                            }
                            try {
                                api.turns.observeTurnState(parent).first { it == TurnState.NotActive }
                                peer.finish(rootPrompt)
                                api.turns.observeTurnState(root).first { it == TurnState.NotActive }
                            } finally {
                                drainPrompts.cancelAndJoin()
                            }
                        }
                    }
                }
            }
        } finally {
            withContext(NonCancellable) { upstream.stopSuspend(0, 2_000) }
        }
    }

    test("Dual real ClientAgentDaemons over Direct TLS WSS isolate tools, context, patch, media, dirs, hooks, AgentCliToken PG SQL, and Browser Cookie SQL gate") {
        val env = CloudTestServices.fromEnvironment()
        withTimeout(120.seconds) {
            withLiveTlsCloudBackend(env) { ctx ->
                val envAlphaId = EnvironmentId("env-alpha")
                val envBetaId = EnvironmentId("env-beta")

                val alphaToken = ctx.tokenStore.createToken(
                    label = "agent-alpha",
                    role = TokenRole.EnvironmentAgent,
                    boundEnvironmentId = envAlphaId,
                )
                val betaToken = ctx.tokenStore.createToken(
                    label = "agent-beta",
                    role = TokenRole.EnvironmentAgent,
                    boundEnvironmentId = envBetaId,
                )
                val frontend1Token = ctx.tokenStore.createToken(
                    label = "frontend-1",
                    role = TokenRole.FrontendClient,
                )
                val frontend2Token = ctx.tokenStore.createToken(
                    label = "frontend-2",
                    role = TokenRole.FrontendClient,
                )

                // Verify immutable BackendInstanceId persisted in PG matches handle & /healthz.
                assertEquals(ctx.tokenStore.getBackendInstanceId(), ctx.handle.backendInstanceId)
                val healthJson = OrchestrationJson.parseToJsonElement(
                    ctx.httpClient.get("${ctx.baseHttps}/healthz").bodyAsText(),
                ).jsonObject
                assertEquals(ctx.handle.backendInstanceId.value, healthJson["backend_instance_id"]?.jsonPrimitive?.content)

                // Prepare two completely distinct host workspaces & user homes.
                val alphaHome = File(ctx.tempRoot, "alpha-home").apply { mkdirs() }
                val alphaWork = File(ctx.tempRoot, "alpha-workspace").apply { mkdirs() }
                File(alphaHome, ".kodex/skills/alpha-user-skill").mkdirs()
                File(alphaHome, ".kodex/AGENTS.md").writeText("ALPHA_USER_INSTRUCTIONS")
                File(alphaHome, ".kodex/skills/alpha-user-skill/SKILL.md").writeText(
                    "---\nname: alpha-user-skill\ndescription: Alpha user skill\n---\nAlpha user steps.",
                )
                File(alphaWork, ".git").mkdirs()
                File(alphaWork, "skills/alpha-repo-skill").mkdirs()
                File(alphaWork, "AGENTS.md").writeText("ALPHA_PROJECT_AGENTS")
                File(alphaWork, "skills/alpha-repo-skill/SKILL.md").writeText(
                    "---\nname: alpha-repo-skill\ndescription: Alpha repo skill\n---\nAlpha repo steps.",
                )
                File(alphaWork, "alpha-sub-1").mkdirs()
                File(alphaWork, "alpha-sub-2").mkdirs()
                File(alphaWork, "notes.txt").writeText("header\nalpha_original\nfooter\n")
                val pngBytes = minimalPngBytes()
                File(alphaWork, "pixel.png").writeBytes(pngBytes)

                val betaHome = File(ctx.tempRoot, "beta-home").apply { mkdirs() }
                val betaWork = File(ctx.tempRoot, "beta-workspace").apply { mkdirs() }
                File(betaHome, ".kodex/skills/beta-user-skill").mkdirs()
                File(betaHome, ".kodex/AGENTS.md").writeText("BETA_USER_INSTRUCTIONS")
                File(betaHome, ".kodex/skills/beta-user-skill/SKILL.md").writeText(
                    "---\nname: beta-user-skill\ndescription: Beta user skill\n---\nBeta user steps.",
                )
                File(betaWork, ".git").mkdirs()
                File(betaWork, ".agents/skills/beta-repo-skill").mkdirs()
                File(betaWork, "AGENTS.md").writeText("BETA_PROJECT_AGENTS")
                File(betaWork, ".agents/skills/beta-repo-skill/SKILL.md").writeText(
                    "---\nname: beta-repo-skill\ndescription: Beta repo skill\n---\nBeta repo steps.",
                )
                File(betaWork, "beta-sub-1").mkdirs()
                File(betaWork, "beta-sub-2").mkdirs()
                File(betaWork, "notes.txt").writeText("header\nbeta_original\nfooter\n")
                val jpgBytes = minimalJpegBytes()
                File(betaWork, "photo.jpg").writeBytes(jpgBytes)

                val alphaExecutor = DefaultClientAgentExecutor(
                    osPlatform = OsPlatform.Linux,
                    userHomeOverride = Path(alphaHome.absolutePath),
                    defaultWorkingDirectory = Path(alphaWork.absolutePath),
                )
                val betaExecutor = DefaultClientAgentExecutor(
                    osPlatform = OsPlatform.Linux,
                    userHomeOverride = Path(betaHome.absolutePath),
                    defaultWorkingDirectory = Path(betaWork.absolutePath),
                )

                val daemonAlpha = ClientAgentDaemon(
                    protocolVersion = CloudBackendBuildInfo.version,
                    config = ClientAgentConfig(
                        backendUrl = ctx.baseHttps,
                        token = alphaToken.plaintextToken,
                        environmentId = envAlphaId,
                        displayName = "Alpha Workstation",
                        expectedBackendInstanceId = ctx.handle.backendInstanceId,
                        hostname = "alpha-host.local",
                        osPlatform = OsPlatform.Linux,
                        allowInsecureLoopback = false,
                        reconnectDelayMillis = 150L,
                    ),
                    executor = alphaExecutor,
                    httpClient = ctx.httpClient,
                )
                val daemonBeta = ClientAgentDaemon(
                    protocolVersion = CloudBackendBuildInfo.version,
                    config = ClientAgentConfig(
                        backendUrl = ctx.baseHttps,
                        token = betaToken.plaintextToken,
                        environmentId = envBetaId,
                        displayName = "Beta Workstation",
                        expectedBackendInstanceId = ctx.handle.backendInstanceId,
                        hostname = "beta-host.local",
                        osPlatform = OsPlatform.Linux,
                        allowInsecureLoopback = false,
                        reconnectDelayMillis = 150L,
                    ),
                    executor = betaExecutor,
                    httpClient = ctx.httpClient,
                )

                daemonAlpha.start()
                daemonBeta.start()
                try {
                    val alphaConnected = withTimeout(15.seconds) {
                        daemonAlpha.state.first { it is ClientAgentSessionState.Connected }
                    }
                    val betaConnected = withTimeout(15.seconds) {
                        daemonBeta.state.first { it is ClientAgentSessionState.Connected }
                    }
                    assertEquals(
                        ClientAgentSessionState.Connected(ctx.handle.backendInstanceId, ConnectionGeneration(1L)),
                        alphaConnected,
                    )
                    assertEquals(
                        ClientAgentSessionState.Connected(ctx.handle.backendInstanceId, ConnectionGeneration(1L)),
                        betaConnected,
                    )

                    // 1. GlobalBusiness.getEnvironments reports BOTH environments Online with generation 1, hostnames, and full capabilities.
                    val envs = fetchEnvironmentsApi(ctx.baseHttps, frontend1Token.plaintextToken, ctx.certFile)
                    val envAlphaDesc = envs.single { it.environmentId == envAlphaId }
                    val envBetaDesc = envs.single { it.environmentId == envBetaId }
                    assertEquals(EnvironmentStatus.Online, envAlphaDesc.status)
                    assertEquals(ConnectionGeneration(1L), envAlphaDesc.connectionGeneration)
                    assertEquals("alpha-host.local", envAlphaDesc.hostname)

                    assertEquals(EnvironmentStatus.Online, envBetaDesc.status)
                    assertEquals(ConnectionGeneration(1L), envBetaDesc.connectionGeneration)
                    assertEquals("beta-host.local", envBetaDesc.hostname)

                    // Create a real persisted Session in PG via frontend-1 so `agents` table has a row.
                    val sessionId = withTestBearerBusiness(ctx.baseHttps, frontend1Token.plaintextToken, ctx.certFile) { fe1 ->
                        fe1.global.spawnTestSession(alphaWork.absolutePath, envAlphaId.value).also {
                            assertEquals(envAlphaId.value, fe1.agent.getWorkspace(it).environmentId)
                        }
                    }
                    val sessionOwner = ctx.services.sessionRepository.open(sessionId)

                    val gatewayAlpha = RemoteEnvironmentExecutionGateway(
                        hub = ctx.handle.environmentHub,
                        environmentId = envAlphaId,
                        agentId = sessionId,
                        invocationId = sessionOwner.runtime.invocationId,
                    )
                    val gatewayBeta = RemoteEnvironmentExecutionGateway(
                        hub = ctx.handle.environmentHub,
                        environmentId = envBetaId,
                        agentId = sessionId,
                    )

                    // 2. VFS metadata stays on the selected environment.
                    val valAlpha = assertIs<RemoteExecutionResult.Success<*>>(
                        gatewayAlpha.statFile(EnvironmentOperation.StatFile(alphaWork.absolutePath)),
                    ).value as io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.FileStat
                    assertTrue(valAlpha.exists)
                    assertEquals(alphaWork.canonicalPath, valAlpha.canonicalPath)

                    val valBeta = assertIs<RemoteExecutionResult.Success<*>>(
                        gatewayBeta.statFile(EnvironmentOperation.StatFile(betaWork.absolutePath)),
                    ).value as io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.FileStat
                    assertTrue(valBeta.exists)
                    assertEquals(betaWork.canonicalPath, valBeta.canonicalPath)

                    val listAlpha = assertIs<RemoteExecutionResult.Success<*>>(
                        gatewayAlpha.listDirectory(EnvironmentOperation.ListDirectory(alphaWork.absolutePath, directoriesOnly = true)),
                    ).value as io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.DirectoryEntries
                    val alphaDirNames = listAlpha.entries.map { it.name }
                    assertTrue("alpha-sub-1" in alphaDirNames && "alpha-sub-2" in alphaDirNames)
                    assertFalse("beta-sub-1" in alphaDirNames)

                    val listBeta = assertIs<RemoteExecutionResult.Success<*>>(
                        gatewayBeta.listDirectory(EnvironmentOperation.ListDirectory(betaWork.absolutePath, directoriesOnly = true)),
                    ).value as io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.DirectoryEntries
                    val betaDirNames = listBeta.entries.map { it.name }
                    assertTrue("beta-sub-1" in betaDirNames && "beta-sub-2" in betaDirNames)
                    assertFalse("alpha-sub-1" in betaDirNames)

                    // 3. ScanEnvironmentContext (first full scan + second scan with knownFingerprints).
                    val scanAlpha1 = assertIs<RemoteExecutionResult.Success<*>>(
                        gatewayAlpha.scanEnvironmentContext(
                            EnvironmentOperation.ScanEnvironmentContext(alphaWork.absolutePath),
                        ),
                    ).value as io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.EnvironmentContextScanned
                    val scanBeta1 = assertIs<RemoteExecutionResult.Success<*>>(
                        gatewayBeta.scanEnvironmentContext(
                            EnvironmentOperation.ScanEnvironmentContext(betaWork.absolutePath),
                        ),
                    ).value as io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.EnvironmentContextScanned

                    val alphaContextText = scanAlpha1.files.joinToString("\n") { it.content }
                    val betaContextText = scanBeta1.files.joinToString("\n") { it.content }
                    assertTrue("ALPHA_USER_INSTRUCTIONS" in alphaContextText)
                    assertTrue("ALPHA_PROJECT_AGENTS" in alphaContextText)
                    assertTrue("alpha-user-skill" in alphaContextText && "alpha-repo-skill" in alphaContextText)
                    assertFalse("BETA_" in alphaContextText)

                    assertTrue("BETA_USER_INSTRUCTIONS" in betaContextText)
                    assertTrue("BETA_PROJECT_AGENTS" in betaContextText)
                    assertTrue("beta-user-skill" in betaContextText && "beta-repo-skill" in betaContextText)
                    assertFalse("ALPHA_" in betaContextText)

                    // 4. ApplyPatch isolation on both environments.
                    val alphaPatch = """
                        *** Begin Patch
                        *** Update File: notes.txt
                        @@
                         header
                        -alpha_original
                        +alpha_patched_v2
                         footer
                        *** End Patch
                    """.trimIndent()
                    val betaPatch = """
                        *** Begin Patch
                        *** Update File: notes.txt
                        @@
                         header
                        -beta_original
                        +beta_patched_v2
                         footer
                        *** End Patch
                    """.trimIndent()
                    val alphaPatchRes = assertIs<RemoteExecutionResult.Success<*>>(
                        gatewayAlpha.applyPatch(
                            EnvironmentOperation.ApplyPatch(
                                workingDirectory = alphaWork.absolutePath,
                                patch = alphaPatch,
                            ),
                        ),
                    ).value as io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.PatchApplied
                    val betaPatchRes = assertIs<RemoteExecutionResult.Success<*>>(
                        gatewayBeta.applyPatch(
                            EnvironmentOperation.ApplyPatch(
                                workingDirectory = betaWork.absolutePath,
                                patch = betaPatch,
                            ),
                        ),
                    ).value as io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.PatchApplied
                    assertTrue(alphaPatchRes.affectedFiles.any { it.endsWith("notes.txt") })
                    assertTrue(betaPatchRes.affectedFiles.any { it.endsWith("notes.txt") })
                    assertEquals("header\nalpha_patched_v2\nfooter\n", File(alphaWork, "notes.txt").readText())
                    assertEquals("header\nbeta_patched_v2\nfooter\n", File(betaWork, "notes.txt").readText())

                    // 5. File bytes flow over HTTP on both environments.
                    val alphaMedia = assertIs<RemoteExecutionResult.Success<RemoteFileBytes>>(
                        gatewayAlpha.readFileBytes("pixel.png", 1024L * 1024L, alphaWork.absolutePath),
                    ).value
                    assertContentEquals(pngBytes, alphaMedia.bytes)

                    val betaMedia = assertIs<RemoteExecutionResult.Success<RemoteFileBytes>>(
                        gatewayBeta.readFileBytes("photo.jpg", 1024L * 1024L, betaWork.absolutePath),
                    ).value
                    assertContentEquals(jpgBytes, betaMedia.bytes)

                    val cwd = alphaWork.absolutePath
                    val editDir = "vfs-edits"
                    val initialPath = "$editDir/initial.txt"
                    val movedPath = "$editDir/moved.txt"
                    val created = assertIs<RemoteExecutionResult.Success<EnvironmentOperationResult.FileStat>>(
                        gatewayAlpha.createDirectory(EnvironmentOperation.CreateDirectory(editDir, cwd)),
                    )
                    assertEquals(FileKind.Directory, created.value.kind)
                    assertIs<RemoteExecutionResult.Failure>(
                        gatewayAlpha.createDirectory(EnvironmentOperation.CreateDirectory("missing/deep", cwd, createParents = false)),
                    )
                    val before = "first revision".encodeToByteArray()
                    val after = "second revision".encodeToByteArray()
                    val written = assertIs<FileWriteOutcome.Written>(
                        assertIs<RemoteExecutionResult.Success<FileWriteOutcome>>(
                            gatewayAlpha.writeFileBytes(initialPath, before, FileWriteCondition.CreateNew, cwd),
                        ).value,
                    )
                    assertEquals(fixtureSha256(before), written.sha256)
                    assertEquals(
                        FileWriteConflictReason.AlreadyExists,
                        assertIs<FileWriteOutcome.Conflict>(
                            assertIs<RemoteExecutionResult.Success<FileWriteOutcome>>(
                                gatewayAlpha.writeFileBytes(initialPath, after, FileWriteCondition.CreateNew, cwd),
                            ).value,
                        ).reason,
                    )
                    assertIs<FileWriteOutcome.Written>(
                        assertIs<RemoteExecutionResult.Success<FileWriteOutcome>>(
                            gatewayAlpha.writeFileBytes(initialPath, after, FileWriteCondition.IfMatch(written.sha256), cwd),
                        ).value,
                    )
                    assertEquals(
                        FileWriteConflictReason.RevisionMismatch,
                        assertIs<FileWriteOutcome.Conflict>(
                            assertIs<RemoteExecutionResult.Success<FileWriteOutcome>>(
                                gatewayAlpha.writeFileBytes(initialPath, before, FileWriteCondition.IfMatch(written.sha256), cwd),
                            ).value,
                        ).reason,
                    )
                    assertContentEquals(after, File(alphaWork, initialPath).readBytes())
                    assertFalse(File(betaWork, editDir).exists())
                    val slice = assertIs<RemoteExecutionResult.Success<RemoteFileBytes>>(
                        gatewayAlpha.readFileBytes(initialPath, 128, cwd, offset = 1, length = 3, ifMatchSha256 = fixtureSha256(after)),
                    ).value
                    assertContentEquals(after.copyOfRange(1, 4), slice.bytes)
                    assertIs<FileReadOutcome.RevisionMismatch>(
                        assertIs<RemoteExecutionResult.Success<RemoteFileBytes>>(
                            gatewayAlpha.readFileBytes(initialPath, 128, cwd, ifMatchSha256 = written.sha256),
                        ).value.outcome,
                    )
                    assertIs<RemoteExecutionResult.Failure>(
                        gatewayAlpha.moveFile(EnvironmentOperation.MoveFile("$editDir/missing", movedPath, cwd)),
                    )
                    assertIs<RemoteExecutionResult.Success<EnvironmentOperationResult.FileStat>>(
                        gatewayAlpha.moveFile(EnvironmentOperation.MoveFile(initialPath, movedPath, cwd)),
                    )
                    assertFalse(File(alphaWork, initialPath).exists())
                    assertContentEquals(after, File(alphaWork, movedPath).readBytes())
                    assertIs<RemoteExecutionResult.Failure>(gatewayAlpha.deleteFile(EnvironmentOperation.DeleteFile(editDir, cwd)))
                    assertEquals(
                        EnvironmentOperationResult.FileDeleted(true),
                        assertIs<RemoteExecutionResult.Success<EnvironmentOperationResult.FileDeleted>>(
                            gatewayAlpha.deleteFile(EnvironmentOperation.DeleteFile(editDir, cwd, recursive = true)),
                        ).value,
                    )
                    assertEquals(
                        EnvironmentOperationResult.FileDeleted(false),
                        assertIs<RemoteExecutionResult.Success<EnvironmentOperationResult.FileDeleted>>(
                            gatewayAlpha.deleteFile(EnvironmentOperation.DeleteFile(editDir, cwd, mustExist = false)),
                        ).value,
                    )

                    // 6. SpawnTerminal on env-alpha verifies real injected KODEX_BACKEND_* vars and uses EXACT AgentCliToken for PG kodex_sql_ro while running, then revokes it upon completion!
                    val cliEnvFile = File(alphaWork, ".cli_env").apply { delete() }
                    val cliDoneFile = File(alphaWork, ".cli_sql_done").apply { delete() }
                    val cliTurns = ctx.services.sessionRepository.turnStore
                    val cliLease = TurnLeaseId("orchestration-cli-fixture")
                    cliTurns.startTurn(sessionId, cliLease)
                    val termStore = checkNotNull(ctx.handle.environmentHub.terminalStore)
                    val alphaTermRef = io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef.random()
                    val alphaShell = ctx.handle.environmentHub.resolveShell(envAlphaId)
                    termStore.createPendingRunning(
                        ref = alphaTermRef,
                        environmentId = envAlphaId,
                        environmentName = "Alpha Node",
                        agentId = sessionId,
                        name = "Verify injected CLI env",
                        command = "verify-env",
                        cwd = alphaWork.absolutePath,
                        shell = alphaShell.name,
                        notifyOnExit = false,
                    )
                    assertIs<RemoteExecutionResult.Success<io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.SpawnTerminalStarted>>(
                        gatewayAlpha.spawnTerminal(
                            operation = EnvironmentOperation.SpawnTerminal(
                                terminalId = alphaTermRef,
                                command = "printf 'URL=%s\\nID=%s\\nAGENT=%s\\nTOKEN=%s\\nPWD=%s\\n' " +
                                    "\"\$KODEX_BACKEND_URL\" \"\$KODEX_BACKEND_ID\" \"\$KODEX_AGENT_ID\" \"\$KODEX_BACKEND_TOKEN\" \"\$(pwd)\" " +
                                    "| tee .cli_env.tmp && mv .cli_env.tmp .cli_env && " +
                                    "while [ ! -f .cli_sql_done ]; do sleep 0.02; done",
                                workingDirectory = alphaWork.absolutePath,
                                shellSpec = alphaShell,
                                login = false,
                                tty = false,
                            ),
                        ),
                    )
                    lateinit var injectedCliToken: String
                    try {
                        withTimeout(10.seconds) {
                            while (!cliEnvFile.isFile) {
                                delay(15L)
                            }
                        }
                        val envMap = cliEnvFile.readText().lineSequence()
                            .mapNotNull { line ->
                                val idx = line.indexOf('=')
                                if (idx <= 0) null else line.substring(0, idx) to line.substring(idx + 1).trim()
                            }
                            .toMap()
                        assertEquals(ctx.baseHttps, envMap["URL"])
                        assertEquals(ctx.handle.backendInstanceId.value, envMap["ID"])
                        assertEquals(sessionId.value.toString(), envMap["AGENT"])
                        assertEquals(alphaWork.canonicalPath, envMap["PWD"])
                        injectedCliToken = assertNotNull(envMap["TOKEN"])
                        assertTrue(injectedCliToken.startsWith("kdx_cli_"), "Expected injected in-memory AgentCli token, got: $injectedCliToken")

                        // The injected credential acts as the user only while its execution host remains live.
                        withTestBearerBusiness(ctx.baseHttps, injectedCliToken, ctx.certFile) { cliPorts ->
                            val schedules = TestCloudCliCommands(ctx.httpClient, ctx.baseHttps, injectedCliToken)
                                .run("schedule", "list", "--agent", sessionId.value.toString()).requireSuccess()
                            assertTrue(OrchestrationJson.parseToJsonElement(schedules).jsonArray.isEmpty())
                            val rows = cliPorts.global.queryAgentSql("SELECT agent_id, root_agent_id FROM agents")
                            assertNull(rows.error)
                            assertEquals(listOf("agent_id", "root_agent_id"), rows.columns)
                            cliPorts.global.getSettings()
                        }
                    } finally {
                        cliDoneFile.writeText("done")
                        withContext(NonCancellable) { cliTurns.releaseAndWake(sessionId, cliLease) }
                    }
                    val alphaSummary = withTimeout(10.seconds) {
                        termStore.observe(alphaTermRef).first {
                            it?.lifecycle is io.github.stream29.kodex.rpc.models.TerminalLifecycle.Exited
                        }
                    }
                    assertEquals(
                        io.github.stream29.kodex.rpc.models.TerminalLifecycle.Exited(0),
                        alphaSummary?.lifecycle,
                    )
                    assertNull(
                        ctx.handle.agentCliRegistry?.verify(injectedCliToken),
                        "In-memory AgentCli credential must be revoked immediately once remote terminal exits",
                    )

                    // One-shot command on env-beta runs strictly in betaWork.
                    val betaExec = assertIs<RemoteExecutionResult.Success<*>>(
                        gatewayBeta.runOneShotCommand(
                            EnvironmentOperation.RunOneShotCommand(
                                executable = "/bin/sh",
                                arguments = listOf("-c", "pwd"),
                                workingDirectory = betaWork.absolutePath,
                                timeoutMillis = 5_000L,
                            ),
                        ),
                    ).value as io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.OneShotCommandOutput
                    assertEquals(0, betaExec.exitCode)
                    assertEquals(betaWork.canonicalPath, betaExec.output.trim())

                    // Same-origin Browser Cookie (kodex_session) rejects queryAgentSql with SQL_REQUIRES_OPERATOR_BEARER,
                    // while createSession / getSessionCatalog / isRootAgent succeed!
                    val cookiePair = loginForBrowserCookie(ctx.httpClient, ctx.baseHttps, frontend2Token.plaintextToken)
                    withTestCookieBusiness(ctx.baseHttps, cookiePair, ctx.certFile) { browserPorts ->
                        val sqlFailure = assertFailsWith<BusinessCallException> {
                            browserPorts.global.queryAgentSql("SELECT agent_id, root_agent_id FROM agents")
                        }
                        assertEquals(
                            BusinessErrorCode.SQL_REQUIRES_OPERATOR_BEARER,
                            assertIs<BusinessCallFailure.Reported>(sqlFailure.failure).error.code,
                        )
                        val cookieSessionId = browserPorts.global.spawnTestSession(betaWork.absolutePath, envBetaId.value)
                        assertTrue(browserPorts.global.isRootAgent(cookieSessionId))
                        assertEquals(envBetaId.value, browserPorts.agent.getWorkspace(cookieSessionId).environmentId)
                        val catalog = browserPorts.global.listTaskSessions().entries
                        assertTrue(catalog.any { it.rootAgentId == sessionId })
                        assertTrue(catalog.any { it.rootAgentId == cookieSessionId })
                    }

                    // 7. InvokeEnvironmentHook isolation on both environments.
                    val hookAlpha = assertIs<RemoteExecutionResult.Success<*>>(
                        gatewayAlpha.invokeEnvironmentHook(
                            EnvironmentOperation.InvokeEnvironmentHook(
                                hookName = "on_turn_complete",
                                command = "cd '${alphaWork.absolutePath}' && cat > hook-out.json",
                                payloadJson = """{"env":"alpha","session":${sessionId.value}}""",
                            ),
                        ),
                    ).value as io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.HookInvoked
                    val hookBeta = assertIs<RemoteExecutionResult.Success<*>>(
                        gatewayBeta.invokeEnvironmentHook(
                            EnvironmentOperation.InvokeEnvironmentHook(
                                hookName = "on_turn_complete",
                                command = "cd '${betaWork.absolutePath}' && cat > hook-out.json && exit 2",
                                payloadJson = """{"env":"beta","session":${sessionId.value}}""",
                            ),
                        ),
                    ).value as io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.HookInvoked
                    assertEquals(0, hookAlpha.exitCode)
                    assertEquals(2, hookBeta.exitCode)
                    assertEquals(
                        """{"env":"alpha","session":${sessionId.value}}""",
                        File(alphaWork, "hook-out.json").readText(),
                    )
                    assertEquals(
                        """{"env":"beta","session":${sessionId.value}}""",
                        File(betaWork, "hook-out.json").readText(),
                    )
                } finally {
                    daemonAlpha.shutdown("test-complete")
                    daemonBeta.shutdown("test-complete")
                    alphaExecutor.close()
                    betaExecutor.close()
                }
            }
        }
    }

    test("Multi-frontend persistence continuity and independence keep frontend-2 and both ClientAgentDaemons operational after frontend-1 drops abruptly") {
        val env = CloudTestServices.fromEnvironment()
        withTimeout(120.seconds) {
            withLiveTlsCloudBackend(env) { ctx ->
                val envAlphaId = EnvironmentId("env-alpha")
                val envBetaId = EnvironmentId("env-beta")

                val alphaToken = ctx.tokenStore.createToken("mf-alpha", TokenRole.EnvironmentAgent, envAlphaId)
                val betaToken = ctx.tokenStore.createToken("mf-beta", TokenRole.EnvironmentAgent, envBetaId)
                val fe1Token = ctx.tokenStore.createToken("frontend-1", TokenRole.FrontendClient)
                val fe2Token = ctx.tokenStore.createToken("frontend-2", TokenRole.FrontendClient)

                val alphaWork = File(ctx.tempRoot, "mf-alpha-work").apply { mkdirs() }
                val betaWork = File(ctx.tempRoot, "mf-beta-work").apply { mkdirs() }

                val alphaExec = DefaultClientAgentExecutor(defaultWorkingDirectory = Path(alphaWork.absolutePath))
                val betaExec = DefaultClientAgentExecutor(defaultWorkingDirectory = Path(betaWork.absolutePath))
                val daemonAlpha = ClientAgentDaemon(
                    protocolVersion = CloudBackendBuildInfo.version,
                    config = ClientAgentConfig(
                        backendUrl = ctx.baseHttps,
                        token = alphaToken.plaintextToken,
                        environmentId = envAlphaId,
                        displayName = "Alpha MF Node",
                        expectedBackendInstanceId = ctx.handle.backendInstanceId,
                        hostname = "mf-alpha.local",
                        reconnectDelayMillis = 150L,
                    ),
                    executor = alphaExec,
                    httpClient = ctx.httpClient,
                )
                val daemonBeta = ClientAgentDaemon(
                    protocolVersion = CloudBackendBuildInfo.version,
                    config = ClientAgentConfig(
                        backendUrl = ctx.baseHttps,
                        token = betaToken.plaintextToken,
                        environmentId = envBetaId,
                        displayName = "Beta MF Node",
                        expectedBackendInstanceId = ctx.handle.backendInstanceId,
                        hostname = "mf-beta.local",
                        reconnectDelayMillis = 150L,
                    ),
                    executor = betaExec,
                    httpClient = ctx.httpClient,
                )

                daemonAlpha.start()
                daemonBeta.start()
                try {
                    withTimeout(15.seconds) {
                        daemonAlpha.state.first { it is ClientAgentSessionState.Connected }
                        daemonBeta.state.first { it is ClientAgentSessionState.Connected }
                    }

                    // Frontend 1 creates a session and opens a live SSE observation.
                    val fe1Ready = CompletableDeferred<Pair<AgentId, Int>>()
                    val fe1Job = launch {
                        try {
                            withTestBearerBusiness(ctx.baseHttps, fe1Token.plaintextToken, ctx.certFile) { fe1 ->
                                val sessionId = fe1.global.spawnTestSession(alphaWork.absolutePath, envAlphaId.value)
                                val head = fe1.turns.getHead(sessionId)
                                val nonce1 = head.revertClock.value
                                val latestIdx1 = head.headIndex
                                assertTrue(latestIdx1 >= 0)
                                val initialState = fe1.turns.getStateAt(AgentStatePosition(sessionId, head.revertClock, latestIdx1))
                                assertNotNull(initialState)
                                val initialCommits = fe1.agent.getFirstCommitsIn(
                                    agentId = sessionId,
                                    cacheNonce = nonce1,
                                    fromInclusive = 0,
                                    toInclusive = latestIdx1,
                                )
                                assertTrue(initialCommits.isNotEmpty())
                                val sseJob = launch { fe1.global.getEnvironmentsFlow().collect {} }
                                fe1Ready.complete(sessionId to latestIdx1)
                                try {
                                    awaitCancellation()
                                } finally {
                                    sseJob.cancel()
                                }
                            }
                        } catch (t: Throwable) {
                            fe1Ready.completeExceptionally(t)
                            if (t is CancellationException) throw t
                        }
                    }

                    try {
                        val (sessionId, latestIdx1) = fe1Ready.await()

                        // 2. frontend-2 connects independently via same-origin Browser Cookie HTTP/SSE to the SAME Cloud Backend.
                        val fe2Client = newOrchestrationTrustingClient(ctx.certFile)
                        try {
                            val fe2Cookie = loginForBrowserCookie(fe2Client, ctx.baseHttps, fe2Token.plaintextToken)
                            withTestCookieBusiness(ctx.baseHttps, fe2Cookie, ctx.certFile) { fe2 ->
                                val fe2Catalog = fe2.global.listTaskSessions().entries
                                val matchingEntry = fe2Catalog.singleOrNull { it.rootAgentId == sessionId }
                                assertNotNull(matchingEntry, "frontend-2 must see session $sessionId persisted by frontend-1")
                                assertTrue(fe2.global.isRootAgent(sessionId))
                                assertEquals(latestIdx1, fe2.turns.getHead(sessionId).headIndex)
                                assertEquals(
                                    latestIdx1,
                                    withTimeout(5.seconds) { fe2.turns.observeHead(sessionId).first { it.headIndex == latestIdx1 }.headIndex },
                                )
                                withTimeout(5.seconds) {
                                    fe2.global.getEnvironmentsFlow().first { envs ->
                                        envs.any { it.environmentId == envAlphaId && it.status == EnvironmentStatus.Online } &&
                                            envs.any { it.environmentId == envBetaId && it.status == EnvironmentStatus.Online }
                                    }
                                }

                                // 3. frontend-1 disconnects abruptly!
                                fe1Job.cancelAndJoin()
                                delay(150L)

                                // 4. frontend-2 remains 100% operational and sees persisted session state!
                                assertTrue(fe2.global.isRootAgent(sessionId))
                                val fe2CatalogAfterDrop = fe2.global.listTaskSessions().entries
                                assertTrue(fe2CatalogAfterDrop.any { it.rootAgentId == sessionId })
                                val rootComplete = assertFailsWith<BusinessCallException> {
                                    fe2.turns.completeAgent(sessionId, BusinessRequests.CompleteAgent())
                                }
                                assertEquals(BusinessErrorCode.INVALID_REQUEST, rootComplete.reportedError?.code)
                                assertTrue(fe2.global.listTaskSessions().entries.any { it.rootAgentId == sessionId })
                                assertTrue(fe2.global.archiveSession(sessionId).lifecycle.isArchived)
                                assertTrue(fe2.global.listTaskSessions().entries.none { it.rootAgentId == sessionId })
                                assertTrue(fe2.global.listTaskSessions(UnifiedTasksQuery(includeArchived = true)).entries.any { it.rootAgentId == sessionId })
                                assertFalse(fe2.global.unarchiveSession(sessionId).lifecycle.isArchived)
                                val rootReopen = assertFailsWith<BusinessCallException> {
                                    fe2.turns.reopenAgent(sessionId)
                                }
                                assertEquals(BusinessErrorCode.INVALID_REQUEST, rootReopen.reportedError?.code)
                                assertTrue(fe2.global.listTaskSessions().entries.any { it.rootAgentId == sessionId })

                                // 5. BOTH ClientAgentDaemons remain 100% Online and execute commands cleanly!
                                val liveEnvs = fetchEnvironmentsApi(ctx.baseHttps, fe2Token.plaintextToken, ctx.certFile)
                                assertEquals(EnvironmentStatus.Online, liveEnvs.single { it.environmentId == envAlphaId }.status)
                                assertEquals(EnvironmentStatus.Online, liveEnvs.single { it.environmentId == envBetaId }.status)

                                val gwAlpha = RemoteEnvironmentExecutionGateway(ctx.handle.environmentHub, envAlphaId, sessionId)
                                val gwBeta = RemoteEnvironmentExecutionGateway(ctx.handle.environmentHub, envBetaId, sessionId)
                                val outAlpha = assertIs<RemoteExecutionResult.Success<*>>(
                                    gwAlpha.runOneShotCommand(
                                        EnvironmentOperation.RunOneShotCommand(
                                            executable = "/bin/sh",
                                            arguments = listOf("-c", "echo ALPHA_STILL_ALIVE"),
                                            workingDirectory = alphaWork.absolutePath,
                                        ),
                                    ),
                                ).value as io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.OneShotCommandOutput
                                val outBeta = assertIs<RemoteExecutionResult.Success<*>>(
                                    gwBeta.runOneShotCommand(
                                        EnvironmentOperation.RunOneShotCommand(
                                            executable = "/bin/sh",
                                            arguments = listOf("-c", "echo BETA_STILL_ALIVE"),
                                            workingDirectory = betaWork.absolutePath,
                                        ),
                                    ),
                                ).value as io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.OneShotCommandOutput
                                assertEquals("ALPHA_STILL_ALIVE", outAlpha.output.trim())
                                assertEquals("BETA_STILL_ALIVE", outBeta.output.trim())
                            }
                        } finally {
                            fe2Client.close()
                        }
                    } finally {
                        fe1Job.cancelAndJoin()
                    }
                } finally {
                    daemonAlpha.shutdown("test-complete")
                    daemonBeta.shutdown("test-complete")
                    alphaExec.close()
                    betaExec.close()
                }
            }
        }
    }

    test("CancelCall terminates real shell process, abrupt daemon drop fails with FailedDisconnectedUnknownOutcome without failover or replay, and revoke permanently rejects env-beta") {
        val env = CloudTestServices.fromEnvironment()
        withTimeout(120.seconds) {
            withLiveTlsCloudBackend(env) { ctx ->
                val envAlphaId = EnvironmentId("env-alpha")
                val envBetaId = EnvironmentId("env-beta")

                val alphaToken = ctx.tokenStore.createToken("reg-alpha", TokenRole.EnvironmentAgent, envAlphaId)
                val betaToken = ctx.tokenStore.createToken("reg-beta", TokenRole.EnvironmentAgent, envBetaId)
                val frontendToken = ctx.tokenStore.createToken("reg-frontend", TokenRole.FrontendClient)

                val alphaWork = File(ctx.tempRoot, "reg-alpha-work").apply { mkdirs() }
                val betaWork = File(ctx.tempRoot, "reg-beta-work").apply { mkdirs() }

                val alphaExec1 = DefaultClientAgentExecutor(defaultWorkingDirectory = Path(alphaWork.absolutePath))
                val betaExec = DefaultClientAgentExecutor(defaultWorkingDirectory = Path(betaWork.absolutePath))

                val alphaConfig = ClientAgentConfig(
                    backendUrl = ctx.baseHttps,
                    token = alphaToken.plaintextToken,
                    environmentId = envAlphaId,
                    displayName = "Alpha Regression Node",
                    expectedBackendInstanceId = ctx.handle.backendInstanceId,
                    hostname = "reg-alpha.local",
                    reconnectDelayMillis = 120L,
                )
                val daemonAlpha1 = ClientAgentDaemon(
                    protocolVersion = CloudBackendBuildInfo.version,
                    config = alphaConfig,
                    executor = alphaExec1,
                    httpClient = ctx.httpClient,
                )
                val daemonBeta = ClientAgentDaemon(
                    protocolVersion = CloudBackendBuildInfo.version,
                    config = ClientAgentConfig(
                        backendUrl = ctx.baseHttps,
                        token = betaToken.plaintextToken,
                        environmentId = envBetaId,
                        displayName = "Beta Regression Node",
                        expectedBackendInstanceId = ctx.handle.backendInstanceId,
                        hostname = "reg-beta.local",
                        reconnectDelayMillis = 120L,
                    ),
                    executor = betaExec,
                    httpClient = ctx.httpClient,
                )

                var daemonAlpha2: ClientAgentDaemon? = null
                var alphaExec2: DefaultClientAgentExecutor? = null

                daemonAlpha1.start()
                daemonBeta.start()
                try {
                    withTimeout(15.seconds) {
                        assertEquals(
                            ClientAgentSessionState.Connected(ctx.handle.backendInstanceId, ConnectionGeneration(1L)),
                            daemonAlpha1.state.first { it is ClientAgentSessionState.Connected },
                        )
                        assertEquals(
                            ClientAgentSessionState.Connected(ctx.handle.backendInstanceId, ConnectionGeneration(1L)),
                            daemonBeta.state.first { it is ClientAgentSessionState.Connected },
                        )
                    }

                    val gwAlpha = RemoteEnvironmentExecutionGateway(ctx.handle.environmentHub, envAlphaId, AgentId(1))
                    val gwBeta = RemoteEnvironmentExecutionGateway(ctx.handle.environmentHub, envBetaId, AgentId(1))

                    // A. Launch real long-running `sleep 30` on env-alpha, cancel from backend -> CancelCall terminates OS process cleanly!
                    val cancelPidFile = File(alphaWork, "cancel-sleep.pid")
                    val cancelJob = async {
                        gwAlpha.runOneShotCommand(
                            EnvironmentOperation.RunOneShotCommand(
                                executable = "/bin/sh",
                                arguments = listOf("-c", "echo \$\$ > \"${cancelPidFile.absolutePath}\" && exec sleep 30"),
                                workingDirectory = alphaWork.absolutePath,
                                timeoutMillis = 25_000L,
                            ),
                        )
                    }
                    val cancelledPid = awaitPidFromFile(cancelPidFile)
                    assertTrue(
                        ProcessHandle.of(cancelledPid).map { it.isAlive }.orElse(false),
                        "Expected sleep process PID $cancelledPid to be alive before cancel",
                    )

                    cancelJob.cancelAndJoin()

                    // Wait for CancelCall to reach env-alpha and terminate the real OS process cleanly.
                    withTimeout(10.seconds) {
                        while (ProcessHandle.of(cancelledPid).map { it.isAlive }.orElse(false)) {
                            delay(50L)
                        }
                    }
                    assertFalse(
                        ProcessHandle.of(cancelledPid).map { it.isAlive }.orElse(false),
                        "Expected cancelled process PID $cancelledPid to be terminated",
                    )
                    // Confirm env-alpha itself confirms PID is dead and remains healthy on gen 1.
                    val verifyDead = assertIs<RemoteExecutionResult.Success<*>>(
                        gwAlpha.runOneShotCommand(
                            EnvironmentOperation.RunOneShotCommand(
                                executable = "/bin/sh",
                                arguments = listOf("-c", "if kill -0 $cancelledPid 2>/dev/null; then echo ALIVE; else echo DEAD; fi"),
                                workingDirectory = alphaWork.absolutePath,
                                timeoutMillis = 5_000L,
                            ),
                        ),
                    ).value as io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.OneShotCommandOutput
                    assertEquals("DEAD", verifyDead.output.trim())

                    // B. Launch real `sleep 30` on env-alpha, abruptly close env-alpha -> FailedDisconnectedUnknownOutcome(sideEffectsPossible=true),
                    //    no failover to env-beta, and no auto-replay when env-alpha reconnects with ConnectionGeneration(2)!
                    val dropPidFile = File(alphaWork, "drop-sleep.pid")
                    val replayMarkerFile = File(alphaWork, "replay-marker.log")
                    val inFlightCall = async {
                        gwAlpha.runOneShotCommand(
                            EnvironmentOperation.RunOneShotCommand(
                                executable = "/bin/sh",
                                arguments = listOf(
                                    "-c",
                                    "echo \$\$ > \"${dropPidFile.absolutePath}\" && " +
                                        "echo RUN >> \"${replayMarkerFile.absolutePath}\" && exec sleep 30",
                                ),
                                workingDirectory = alphaWork.absolutePath,
                                timeoutMillis = 25_000L,
                            ),
                        )
                    }
                    val droppedPid = awaitPidFromFile(dropPidFile)

                    // Abruptly close daemonAlpha1 (terminating the socket while call is in flight).
                    daemonAlpha1.close()

                    val dropOutcome = withTimeout(10.seconds) { inFlightCall.await() }
                    val dropFailure = assertIs<RemoteExecutionResult.Failure>(dropOutcome)
                    val dropState = assertIs<RemoteCallState.FailedDisconnectedUnknownOutcome>(dropFailure.state)
                    assertTrue(dropState.sideEffectsPossible)
                    assertTrue(dropFailure.sideEffectsPossible)
                    assertEquals(ConnectionGeneration(1L), dropState.generation)
                    assertTrue(dropFailure.agentFacingMessage.contains("FAILED_DISCONNECTED_UNKNOWN_OUTCOME"))

                    // Ensure dropped process is cleaned up and did NOT fail over to env-beta.
                    withTimeout(10.seconds) {
                        while (ProcessHandle.of(droppedPid).map { it.isAlive }.orElse(false)) {
                            delay(50L)
                        }
                    }
                    assertFalse(File(betaWork, "replay-marker.log").exists(), "Call must never fail over to env-beta")
                    val betaHealthyCheck = assertIs<RemoteExecutionResult.Success<*>>(
                        gwBeta.runOneShotCommand(
                            EnvironmentOperation.RunOneShotCommand(
                                executable = "/bin/sh",
                                arguments = listOf("-c", "echo BETA_UNAFFECTED"),
                                workingDirectory = betaWork.absolutePath,
                            ),
                        ),
                    ).value as io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.OneShotCommandOutput
                    assertEquals("BETA_UNAFFECTED", betaHealthyCheck.output.trim())

                    // Wait for daemonAlpha1 to finish closing, then reconnect env-alpha via a fresh daemon -> ConnectionGeneration(2)!
                    withTimeout(10.seconds) {
                        daemonAlpha1.state.first { it is ClientAgentSessionState.Closed }
                    }
                    alphaExec1.close()

                    alphaExec2 = DefaultClientAgentExecutor(defaultWorkingDirectory = Path(alphaWork.absolutePath))
                    daemonAlpha2 = ClientAgentDaemon(
                        protocolVersion = CloudBackendBuildInfo.version,
                        config = alphaConfig,
                        executor = alphaExec2,
                        httpClient = ctx.httpClient,
                    )
                    daemonAlpha2.start()

                    val reconnectedState = withTimeout(15.seconds) {
                        daemonAlpha2.state.first { it is ClientAgentSessionState.Connected }
                    }
                    assertEquals(
                        ClientAgentSessionState.Connected(ctx.handle.backendInstanceId, ConnectionGeneration(2L)),
                        reconnectedState,
                    )
                    assertEquals(ConnectionGeneration(2L), ctx.handle.environmentHub.activeGeneration(envAlphaId))

                    // Verify failed in-flight call was NOT auto-replayed on generation 2!
                    delay(350L)
                    val markerLines = replayMarkerFile.readLines().filter { it.isNotBlank() }
                    assertEquals(listOf("RUN"), markerLines, "In-flight call must never auto-replay after reconnect")

                    val gen2Check = assertIs<RemoteExecutionResult.Success<*>>(
                        gwAlpha.runOneShotCommand(
                            EnvironmentOperation.RunOneShotCommand(
                                executable = "/bin/sh",
                                arguments = listOf("-c", "echo ALPHA_GEN2_OK"),
                                workingDirectory = alphaWork.absolutePath,
                            ),
                        ),
                    ).value as io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.OneShotCommandOutput
                    assertEquals("ALPHA_GEN2_OK", gen2Check.output.trim())

                    // C. Revoke env-beta via GlobalBusiness.revokeEnvironment ->
                    //    env-beta immediately disconnects & fails to reconnect (Rejected), while env-alpha remains unaffected!
                    withTestBearerBusiness(ctx.baseHttps, frontendToken.plaintextToken, ctx.certFile) { ports ->
                        assertTrue(ports.global.revokeEnvironment(envBetaId))
                    }

                    // daemonBeta immediately disconnects and enters terminal Rejected state upon reconnect attempt!
                    val rejectedState = withTimeout(15.seconds) {
                        daemonBeta.state.first { it is ClientAgentSessionState.Rejected }
                    }
                    assertIs<ClientAgentSessionState.Rejected>(rejectedState)

                    // GlobalBusiness.getEnvironments shows env-beta Revoked and env-alpha Online (gen 2).
                    val postRevokeEnvs = fetchEnvironmentsApi(ctx.baseHttps, frontendToken.plaintextToken, ctx.certFile)
                    val betaPost = postRevokeEnvs.single { it.environmentId == envBetaId }
                    val alphaPost = postRevokeEnvs.single { it.environmentId == envAlphaId }
                    assertEquals(EnvironmentStatus.Revoked, betaPost.status)
                    assertNull(betaPost.connectionGeneration)
                    assertEquals(EnvironmentStatus.Online, alphaPost.status)
                    assertEquals(ConnectionGeneration(2L), alphaPost.connectionGeneration)

                    // Dispatching to revoked env-beta fails immediately without dispatch.
                    val betaAfterRevoke = assertIs<RemoteExecutionResult.Failure>(
                        gwBeta.runOneShotCommand(
                            EnvironmentOperation.RunOneShotCommand(
                                executable = "/bin/sh",
                                arguments = listOf("-c", "echo SHOULD_NOT_RUN"),
                                workingDirectory = betaWork.absolutePath,
                            ),
                        ),
                    )
                    val betaOfflineState = assertIs<RemoteCallState.FailedNotDispatched>(betaAfterRevoke.state)
                    assertEquals(NotDispatchedReason.EnvironmentOffline, betaOfflineState.reason)
                    assertFalse(betaAfterRevoke.sideEffectsPossible)

                    // env-alpha continues working 100% unaffected!
                    val alphaStillWorks = assertIs<RemoteExecutionResult.Success<*>>(
                        gwAlpha.runOneShotCommand(
                            EnvironmentOperation.RunOneShotCommand(
                                executable = "/bin/sh",
                                arguments = listOf("-c", "echo ALPHA_UNAFFECTED_BY_BETA_REVOKE"),
                                workingDirectory = alphaWork.absolutePath,
                            ),
                        ),
                    ).value as io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.OneShotCommandOutput
                    assertEquals("ALPHA_UNAFFECTED_BY_BETA_REVOKE", alphaStillWorks.output.trim())
                } finally {
                    daemonAlpha1.shutdown("test-complete")
                    daemonAlpha2?.shutdown("test-complete")
                    daemonBeta.shutdown("test-complete")
                    alphaExec1.close()
                    alphaExec2?.close()
                    betaExec.close()
                }
            }
        }
    }
}
