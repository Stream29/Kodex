@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.postgres.PostgresConfig
import io.github.stream29.kodex.agentstorage.postgres.PostgresCredentials
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresSslMode
import io.github.stream29.kodex.agentstorage.postgres.grantReadOnlySqlRole
import io.github.stream29.kodex.backend.BackendBusinessProtocol
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.clientagent.ClientAgentConfig
import io.github.stream29.kodex.clientagent.ClientAgentDaemon
import io.github.stream29.kodex.clientagent.ClientAgentSessionState
import io.github.stream29.kodex.clientagent.DefaultClientAgentExecutor
import io.github.stream29.kodex.env.protocol.ChunkStream
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentCapability
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.EnvironmentControlJson
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.NotDispatchedReason
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.RemoteCallState
import io.github.stream29.kodex.env.protocol.TokenRole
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
import io.github.stream29.kodex.rpc.client.RestoringRpcClient
import io.github.stream29.kodex.rpc.client.RpcWireSerializers
import io.github.stream29.kodex.rpc.contract.AgentRuntimeRpc
import io.github.stream29.kodex.rpc.contract.GlobalRpc
import io.github.stream29.kodex.rpc.server.BackendServices
import io.github.stream29.kodex.rpc.server.defaultBackendSettings
import io.github.stream29.kodex.rpc.server.withBackendServicesWithPersistence
import io.github.stream29.kodex.rpc.websocket.WebSocketRpcTransport
import io.github.stream29.kodex.utils.mq.rabbitmq.RabbitMqBroker
import io.github.stream29.kodex.utils.mq.rabbitmq.RabbitMqConfig
import io.github.stream29.kodex.utils.rpcexception.BackendLocalCredentialRequired
import io.github.stream29.kodex.utils.stream.redis.RedisStreamConfig
import io.github.stream29.kodex.utils.stream.redis.RedisStreamService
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
import io.ktor.websocket.close
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import kotlinx.rpc.krpc.client.InitializedKrpcClient
import kotlinx.rpc.krpc.rpcClientConfig
import kotlinx.rpc.krpc.serialization.json.json
import kotlinx.rpc.withService
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.util.Base64
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlin.random.Random
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private data class OrchestrationCloudEnv(
    val pgHost: String,
    val pgPort: Int,
    val pgDb: String,
    val pgUser: String,
    val pgPassword: String,
    val pgRoUser: String,
    val pgRoPassword: String,
    val redisUri: String,
    val rabbitMqUri: String,
)

private fun loadOrchestrationCloudEnvOrNull(): OrchestrationCloudEnv? {
    val pgHost = System.getenv("KODEX_TEST_CLOUD_PG_HOST")?.takeIf { it.isNotBlank() } ?: return null
    val redisUri = System.getenv("KODEX_TEST_CLOUD_REDIS_URI")?.takeIf { it.isNotBlank() } ?: return null
    val rabbitUri = System.getenv("KODEX_TEST_CLOUD_RABBITMQ_URI")?.takeIf { it.isNotBlank() } ?: return null
    return OrchestrationCloudEnv(
        pgHost = pgHost,
        pgPort = System.getenv("KODEX_TEST_CLOUD_PG_PORT")?.toIntOrNull() ?: 5432,
        pgDb = System.getenv("KODEX_TEST_CLOUD_PG_DB")?.takeIf { it.isNotBlank() } ?: "kodex_test",
        pgUser = System.getenv("KODEX_TEST_CLOUD_PG_USER")?.takeIf { it.isNotBlank() } ?: "postgres",
        pgPassword = System.getenv("KODEX_TEST_CLOUD_PG_PASSWORD") ?: "postgres",
        pgRoUser = System.getenv("KODEX_TEST_CLOUD_PG_RO_USER")?.takeIf { it.isNotBlank() } ?: "kodex_sql_ro",
        pgRoPassword = System.getenv("KODEX_TEST_CLOUD_PG_RO_PASSWORD") ?: "kodex_ro_pass",
        redisUri = redisUri,
        rabbitMqUri = rabbitUri,
    )
}

private val OrchestrationJson: Json = Json { ignoreUnknownKeys = true }

private object OrchestrationStubLoginClient : OpenAiLoginClient {
    override fun authorizationUrl(request: OpenAiLoginAuthorization): String = error("Unused in orchestration test")
    override suspend fun exchangeAuthorizationCode(
        request: OpenAiAuthorizationCodeExchange,
    ): OpenAiLoginResult<OpenAiSubscriptionTokens> = error("Unused in orchestration test")

    override suspend fun refreshSubscriptionTokens(
        refreshToken: String,
    ): OpenAiLoginResult<OpenAiSubscriptionTokenRefresh> = error("Unused in orchestration test")
}

private class OrchestrationRpcSession(
    val socket: DefaultClientWebSocketSession,
    val transport: WebSocketRpcTransport,
    val global: GlobalRpc,
    val runtime: AgentRuntimeRpc,
) {
    suspend fun closeCleanly() {
        withContext(NonCancellable) {
            runCatching { transport.shutdown() }
            runCatching { socket.close() }
        }
    }

    suspend fun disconnectAbruptly() {
        withContext(NonCancellable) {
            runCatching { socket.close() }
            runCatching { transport.shutdown() }
        }
    }
}

private data class LiveTlsCloudContext(
    val tempRoot: File,
    val certFile: File,
    val database: PostgresDatabase,
    val tokenStore: PostgresDeviceTokenStore,
    val services: BackendServices,
    val handle: CloudBackendHandle,
    val httpClient: HttpClient,
    val baseHttps: String,
    val baseWss: String,
)

private suspend fun withLiveTlsCloudBackend(
    env: OrchestrationCloudEnv,
    hubConfig: EnvironmentHubConfig = EnvironmentHubConfig(
        heartbeatIntervalMillis = 500L,
        deadTimeoutMillis = 5_000L,
    ),
    block: suspend CoroutineScope.(LiveTlsCloudContext) -> Unit,
) {
    val tempRoot = Files.createTempDirectory("kodex-c3-orchestration-").toFile()
    val defaultWorkspace = File(tempRoot, "server-workspace").apply { mkdirs() }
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
            RedisStreamService(
                RedisStreamConfig(
                    uri = env.redisUri,
                    keyPrefix = "kodex:c3:$schemaName:",
                ),
            ).use { streamService ->
                RabbitMqBroker(RabbitMqConfig(uri = env.rabbitMqUri)).use { broker ->
                    withBackendServicesWithPersistence(
                        home = Path(File(tempRoot, "home").absolutePath),
                        codexHome = Path(File(tempRoot, "codex").absolutePath),
                        agentsHome = Path(File(tempRoot, "agents").absolutePath),
                        defaults = defaultBackendSettings().copy(
                            sessionTitle = SessionTitleSettings(enabled = false),
                            newSession = KodexNewSessionSettings(model = OpenAiModelId("test-model")),
                        ),
                        createLoginClient = { OrchestrationStubLoginClient },
                        createClient = {
                            mockOpenAiClient {
                                listModels { OpenAiResult.Success(ModelsResponse(emptyList())) }
                            }
                        },
                        broker = broker,
                        streamService = streamService,
                        openOAuthListener = { scope, target, candidates ->
                            oauthHub.openListener(scope, target, candidates)
                        },
                        createPersistence = { owner, deps, activeBroker, admission ->
                            createPostgresBackendPersistence(
                                owner = owner,
                                database = database,
                                dependencies = deps,
                                broker = activeBroker,
                                checkAdmission = admission,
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
                            workingDirectory = defaultWorkspace.absolutePath,
                            environmentHub = hubConfig,
                        )
                        withCloudBackendServer(
                            config = serverConfig,
                            database = database,
                            tokenStore = tokenStore,
                            services = services,
                            oauthCallbackHub = oauthHub,
                            checkRedisReady = {
                                streamService.exists("__kodex_readyz__")
                                true
                            },
                            checkRabbitMqReady = {
                                broker.publish("kodex.readyz", "readyz.ping", ByteArray(0))
                                true
                            },
                        ) { handle ->
                            assertTrue(handle.isTls, "Expected Direct TLS HTTPS/WSS server")
                            val baseHttps = "https://127.0.0.1:${handle.boundPort}"
                            val baseWss = "wss://127.0.0.1:${handle.boundPort}"
                            val httpClient = newOrchestrationTrustingClient(certFile)
                            try {
                                block(
                                    LiveTlsCloudContext(
                                        tempRoot = tempRoot,
                                        certFile = certFile,
                                        database = database,
                                        tokenStore = tokenStore,
                                        services = services,
                                        handle = handle,
                                        httpClient = httpClient,
                                        baseHttps = baseHttps,
                                        baseWss = baseWss,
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

private suspend fun openBearerRpcSession(
    httpClient: HttpClient,
    baseWss: String,
    bearerToken: String,
): OrchestrationRpcSession {
    val socket = httpClient.webSocketSession(
        urlString = "$baseWss/rpc/v1?protocol=$BackendBusinessProtocol",
        block = { header(HttpHeaders.Authorization, "Bearer $bearerToken") },
    )
    val transport = WebSocketRpcTransport(socket, currentCoroutineContext())
    val rawClient = object : InitializedKrpcClient(
        rpcClientConfig { serialization { json { serializersModule = RpcWireSerializers } } },
        transport,
    ) {}
    val rpcClient = RestoringRpcClient(rawClient)
    return OrchestrationRpcSession(
        socket = socket,
        transport = transport,
        global = rpcClient.withService<GlobalRpc>(),
        runtime = rpcClient.withService<AgentRuntimeRpc>(),
    )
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

private suspend fun openCookieRpcSession(
    httpClient: HttpClient,
    baseHttps: String,
    baseWss: String,
    cookiePair: String,
): OrchestrationRpcSession {
    val socket = httpClient.webSocketSession(
        urlString = "$baseWss/rpc/v1?protocol=$BackendBusinessProtocol",
        block = {
            header(HttpHeaders.Cookie, cookiePair)
            header(HttpHeaders.Origin, baseHttps)
        },
    )
    val transport = WebSocketRpcTransport(socket, currentCoroutineContext())
    val rawClient = object : InitializedKrpcClient(
        rpcClientConfig { serialization { json { serializersModule = RpcWireSerializers } } },
        transport,
    ) {}
    val rpcClient = RestoringRpcClient(rawClient)
    return OrchestrationRpcSession(
        socket = socket,
        transport = transport,
        global = rpcClient.withService<GlobalRpc>(),
        runtime = rpcClient.withService<AgentRuntimeRpc>(),
    )
}

private suspend fun fetchEnvironmentsApi(
    httpClient: HttpClient,
    baseHttps: String,
    bearerToken: String,
): List<EnvironmentDescriptor> {
    val resp = httpClient.get("$baseHttps/api/v1/environments") {
        header(HttpHeaders.Authorization, "Bearer $bearerToken")
    }
    assertEquals(HttpStatusCode.OK, resp.status, "GET /api/v1/environments failed: ${resp.bodyAsText()}")
    return EnvironmentControlJson.decodeFromString(
        ListSerializer(EnvironmentDescriptor.serializer()),
        resp.bodyAsText(),
    )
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

val cloudOrchestrationEndToEndTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("Dual real ClientAgentDaemons over Direct TLS WSS isolate tools, context, patch, media, dirs, hooks, AgentCliToken PG SQL, and Browser Cookie SQL gate") {
        val env = loadOrchestrationCloudEnvOrNull() ?: return@test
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

                    // 1. GET /api/v1/environments reports BOTH environments Online with generation 1, hostnames, and full capabilities.
                    val envs = fetchEnvironmentsApi(ctx.httpClient, ctx.baseHttps, frontend1Token.plaintextToken)
                    val envAlphaDesc = envs.single { it.environmentId == envAlphaId }
                    val envBetaDesc = envs.single { it.environmentId == envBetaId }
                    assertEquals(EnvironmentStatus.Online, envAlphaDesc.status)
                    assertEquals(ConnectionGeneration(1L), envAlphaDesc.connectionGeneration)
                    assertEquals("alpha-host.local", envAlphaDesc.hostname)
                    assertEquals(EnvironmentCapability.entries.toSet(), envAlphaDesc.capabilities.capabilities)

                    assertEquals(EnvironmentStatus.Online, envBetaDesc.status)
                    assertEquals(ConnectionGeneration(1L), envBetaDesc.connectionGeneration)
                    assertEquals("beta-host.local", envBetaDesc.hostname)
                    assertEquals(EnvironmentCapability.entries.toSet(), envBetaDesc.capabilities.capabilities)

                    // Create a real persisted Session in PG via frontend-1 so `agents` table has a row.
                    val sessionId = run {
                        val fe1 = openBearerRpcSession(ctx.httpClient, ctx.baseWss, frontend1Token.plaintextToken)
                        try {
                            fe1.global.createSession(Path(alphaWork.absolutePath))
                        } finally {
                            fe1.closeCleanly()
                        }
                    }

                    val gatewayAlpha = RemoteEnvironmentExecutionGateway(
                        hub = ctx.handle.environmentHub,
                        environmentId = envAlphaId,
                        agentId = sessionId,
                    )
                    val gatewayBeta = RemoteEnvironmentExecutionGateway(
                        hub = ctx.handle.environmentHub,
                        environmentId = envBetaId,
                        agentId = sessionId,
                    )

                    // 2. ValidateDirectory & ListDirectories isolation.
                    val valAlpha = assertIs<RemoteExecutionResult.Success<*>>(
                        gatewayAlpha.validateDirectory(EnvironmentOperation.ValidateDirectory(alphaWork.absolutePath)),
                    ).value as io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.DirectoryValidation
                    assertTrue(valAlpha.valid)
                    assertEquals(alphaWork.canonicalPath, valAlpha.canonicalPath)

                    val valBeta = assertIs<RemoteExecutionResult.Success<*>>(
                        gatewayBeta.validateDirectory(EnvironmentOperation.ValidateDirectory(betaWork.absolutePath)),
                    ).value as io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.DirectoryValidation
                    assertTrue(valBeta.valid)
                    assertEquals(betaWork.canonicalPath, valBeta.canonicalPath)

                    val listAlpha = assertIs<RemoteExecutionResult.Success<*>>(
                        gatewayAlpha.listDirectories(EnvironmentOperation.ListDirectories(alphaWork.absolutePath)),
                    ).value as io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.DirectoryListing
                    val alphaDirNames = listAlpha.entries.map { File(it).name }
                    assertTrue("alpha-sub-1" in alphaDirNames && "alpha-sub-2" in alphaDirNames)
                    assertFalse("beta-sub-1" in alphaDirNames)

                    val listBeta = assertIs<RemoteExecutionResult.Success<*>>(
                        gatewayBeta.listDirectories(EnvironmentOperation.ListDirectories(betaWork.absolutePath)),
                    ).value as io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.DirectoryListing
                    val betaDirNames = listBeta.entries.map { File(it).name }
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

                    val alphaContextText = scanAlpha1.files.mapNotNull { it.content }.joinToString("\n")
                    val betaContextText = scanBeta1.files.mapNotNull { it.content }.joinToString("\n")
                    assertTrue("ALPHA_USER_INSTRUCTIONS" in alphaContextText)
                    assertTrue("ALPHA_PROJECT_AGENTS" in alphaContextText)
                    assertTrue("alpha-user-skill" in alphaContextText && "alpha-repo-skill" in alphaContextText)
                    assertFalse("BETA_" in alphaContextText)
                    assertTrue(scanAlpha1.files.all { !it.unchanged && it.content != null })

                    assertTrue("BETA_USER_INSTRUCTIONS" in betaContextText)
                    assertTrue("BETA_PROJECT_AGENTS" in betaContextText)
                    assertTrue("beta-user-skill" in betaContextText && "beta-repo-skill" in betaContextText)
                    assertFalse("ALPHA_" in betaContextText)
                    assertTrue(scanBeta1.files.all { !it.unchanged && it.content != null })

                    val alphaFingerprints = scanAlpha1.files.associate { it.path to it.fingerprint }
                    val scanAlpha2 = assertIs<RemoteExecutionResult.Success<*>>(
                        gatewayAlpha.scanEnvironmentContext(
                            EnvironmentOperation.ScanEnvironmentContext(
                                workingDirectory = alphaWork.absolutePath,
                                knownFingerprints = alphaFingerprints,
                            ),
                        ),
                    ).value as io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.EnvironmentContextScanned
                    assertEquals(scanAlpha1.files.size, scanAlpha2.files.size)
                    assertTrue(scanAlpha2.files.all { it.unchanged && it.content == null })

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

                    // 5. ReadMedia isolation & chunk streaming on both environments.
                    val alphaMediaChunks = mutableListOf<EnvironmentControlFrame.CallChunk>()
                    val alphaMedia = assertIs<RemoteExecutionResult.Success<*>>(
                        gatewayAlpha.readMedia(
                            operation = EnvironmentOperation.ReadMedia(
                                path = "pixel.png",
                                workingDirectory = alphaWork.absolutePath,
                                maxBytes = 1024L * 1024L,
                            ),
                            onChunk = { chunk -> alphaMediaChunks.add(chunk) },
                        ),
                    ).value as io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.MediaRead
                    assertEquals("image/png", alphaMedia.mimeType)
                    assertContentEquals(pngBytes, Base64.getDecoder().decode(alphaMedia.dataBase64))
                    assertTrue(alphaMediaChunks.isNotEmpty() && alphaMediaChunks.all { it.stream == ChunkStream.MediaBytes })

                    val betaMedia = assertIs<RemoteExecutionResult.Success<*>>(
                        gatewayBeta.readMedia(
                            EnvironmentOperation.ReadMedia(
                                path = "photo.jpg",
                                workingDirectory = betaWork.absolutePath,
                                maxBytes = 1024L * 1024L,
                            ),
                        ),
                    ).value as io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.MediaRead
                    assertEquals("image/jpeg", betaMedia.mimeType)
                    assertContentEquals(jpgBytes, Base64.getDecoder().decode(betaMedia.dataBase64))

                    // 6. ExecCommand on env-alpha verifies real injected KODEX_BACKEND_* vars and uses EXACT AgentCliToken for PG kodex_sql_ro while running, then revokes it upon completion!
                    val cliEnvFile = File(alphaWork, ".cli_env").apply { delete() }
                    val cliDoneFile = File(alphaWork, ".cli_sql_done").apply { delete() }
                    val stdoutChunks = java.util.Collections.synchronizedList(mutableListOf<EnvironmentControlFrame.CallChunk>())
                    val alphaExecDeferred = async {
                        gatewayAlpha.execCommand(
                            operation = EnvironmentOperation.ExecCommand(
                                command = "printf 'URL=%s\\nID=%s\\nAGENT=%s\\nTOKEN=%s\\nPWD=%s\\n' " +
                                    "\"\$KODEX_BACKEND_URL\" \"\$KODEX_BACKEND_ID\" \"\$KODEX_AGENT_ID\" \"\$KODEX_BACKEND_TOKEN\" \"\$(pwd)\" " +
                                    "| tee .cli_env.tmp && mv .cli_env.tmp .cli_env && " +
                                    "while [ ! -f .cli_sql_done ]; do sleep 0.02; done",
                                workingDirectory = alphaWork.absolutePath,
                                tty = false,
                                yieldTimeMillis = 15_000L,
                            ),
                            onChunk = { chunk -> stdoutChunks.add(chunk) },
                        )
                    }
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
                        assertTrue(injectedCliToken.startsWith("kdx_"), "Expected injected AgentCliToken, got: $injectedCliToken")

                        // Open a REAL /rpc/v1 WebSocket using that EXACT injected AgentCliToken while ExecCommand is in-flight -> execute PG kodex_sql_ro query!
                        val cliRpc = openBearerRpcSession(ctx.httpClient, ctx.baseWss, injectedCliToken)
                        try {
                            val sqlRes = cliRpc.global.queryAgentSql("SELECT agent_id, root_agent_id FROM agents")
                            assertNull(sqlRes.error, "Expected AgentCliToken SQL query to succeed: $sqlRes")
                            assertEquals("postgresql", sqlRes.engine)
                            assertEquals(listOf("agent_id", "root_agent_id"), sqlRes.columns)
                            val rows = assertNotNull(sqlRes.rows)
                            assertTrue(
                                rows.any { row ->
                                    val cell = row.firstOrNull()?.jsonObject
                                    cell?.get("type")?.jsonPrimitive?.content == "integer" &&
                                        cell["value"]?.jsonPrimitive?.content == sessionId.value.toString()
                                },
                                "Expected agents table query to contain session ${sessionId.value}, got: $rows",
                            )
                        } finally {
                            cliRpc.closeCleanly()
                        }
                    } finally {
                        cliDoneFile.writeText("done")
                    }
                    val alphaExec = assertIs<RemoteExecutionResult.Success<*>>(alphaExecDeferred.await())
                        .value as io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.ShellOutput
                    assertEquals(0, alphaExec.exitCode)
                    assertFalse(alphaExec.running)
                    assertTrue(stdoutChunks.any { it.stream == ChunkStream.Stdout })
                    assertNull(
                        ctx.tokenStore.verifyTokenContext(injectedCliToken),
                        "Ephemeral AgentCli token must be deleted immediately once ExecCommand completes",
                    )

                    // ExecCommand on env-beta runs strictly in betaWork.
                    val betaExec = assertIs<RemoteExecutionResult.Success<*>>(
                        gatewayBeta.execCommand(
                            EnvironmentOperation.ExecCommand(
                                command = "pwd",
                                workingDirectory = betaWork.absolutePath,
                                tty = false,
                                yieldTimeMillis = 5_000L,
                            ),
                        ),
                    ).value as io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.ShellOutput
                    assertEquals(0, betaExec.exitCode)
                    assertEquals(betaWork.canonicalPath, betaExec.output.trim())

                    // Same-origin Browser Cookie (kodex_session) rejects queryAgentSql with BackendLocalCredentialRequired,
                    // while createSession / getSessionCatalog / isRootAgent succeed!
                    val cookiePair = loginForBrowserCookie(ctx.httpClient, ctx.baseHttps, frontend2Token.plaintextToken)
                    val browserRpc = openCookieRpcSession(ctx.httpClient, ctx.baseHttps, ctx.baseWss, cookiePair)
                    try {
                        assertFailsWith<BackendLocalCredentialRequired> {
                            browserRpc.global.queryAgentSql("SELECT agent_id, root_agent_id FROM agents")
                        }
                        val cookieSessionId = browserRpc.global.createSession(Path(betaWork.absolutePath))
                        assertTrue(browserRpc.global.isRootAgent(cookieSessionId))
                        val catalog = browserRpc.global.getSessionCatalog(includeArchived = false)
                        assertTrue(catalog.any { it.rootAgentId == sessionId })
                        assertTrue(catalog.any { it.rootAgentId == cookieSessionId })
                    } finally {
                        browserRpc.closeCleanly()
                    }

                    // 7. InvokeEnvironmentHook isolation on both environments.
                    val hookAlpha = assertIs<RemoteExecutionResult.Success<*>>(
                        gatewayAlpha.invokeEnvironmentHook(
                            EnvironmentOperation.InvokeEnvironmentHook(
                                hookName = "on_turn_complete",
                                command = "cat > hook-out.json",
                                workingDirectory = alphaWork.absolutePath,
                                payloadJson = """{"env":"alpha","session":${sessionId.value}}""",
                            ),
                        ),
                    ).value as io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.HookInvoked
                    val hookBeta = assertIs<RemoteExecutionResult.Success<*>>(
                        gatewayBeta.invokeEnvironmentHook(
                            EnvironmentOperation.InvokeEnvironmentHook(
                                hookName = "on_turn_complete",
                                command = "cat > hook-out.json && exit 2",
                                workingDirectory = betaWork.absolutePath,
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
        val env = loadOrchestrationCloudEnvOrNull() ?: return@test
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

                    // 1. frontend-1 connects via Bearer /rpc/v1, creates a Session, keeps alive, and mutates persisted settings.
                    val fe1 = openBearerRpcSession(ctx.httpClient, ctx.baseWss, fe1Token.plaintextToken)
                    val sessionId = fe1.global.createSession(Path(alphaWork.absolutePath))
                    fe1.runtime.keepAgentAlive(sessionId)
                    val nonce1 = fe1.runtime.getCacheNonce(sessionId)
                    val latestIdx1 = fe1.runtime.getLatestIndex(sessionId)
                    assertTrue(latestIdx1 >= 0)
                    val initialState = fe1.runtime.getState(sessionId)
                    assertNotNull(initialState)
                    val initialCommits = fe1.runtime.getFirstCommitsIn(
                        agentId = sessionId,
                        cacheNonce = nonce1,
                        fromInclusive = 0,
                        toInclusive = latestIdx1,
                    )
                    assertTrue(initialCommits.isNotEmpty())

                    // 2. frontend-2 connects independently via same-origin Browser Cookie /rpc/v1 to the SAME Cloud Backend.
                    val fe2Client = newOrchestrationTrustingClient(ctx.certFile)
                    try {
                        val fe2Cookie = loginForBrowserCookie(fe2Client, ctx.baseHttps, fe2Token.plaintextToken)
                        val fe2 = openCookieRpcSession(fe2Client, ctx.baseHttps, ctx.baseWss, fe2Cookie)
                        try {
                            val fe2Catalog = fe2.global.getSessionCatalog(includeArchived = false)
                            val matchingEntry = fe2Catalog.singleOrNull { it.rootAgentId == sessionId }
                            assertNotNull(matchingEntry, "frontend-2 must see session $sessionId persisted by frontend-1")
                            assertTrue(fe2.global.isRootAgent(sessionId))
                            fe2.runtime.keepAgentAlive(sessionId)
                            assertEquals(latestIdx1, fe2.runtime.getLatestIndex(sessionId))

                            // 3. frontend-1 disconnects abruptly!
                            fe1.disconnectAbruptly()
                            delay(150L)

                            // 4. frontend-2 remains 100% operational and sees persisted session state!
                            assertTrue(fe2.global.isRootAgent(sessionId))
                            val fe2CatalogAfterDrop = fe2.global.getSessionCatalog(includeArchived = false)
                            assertTrue(fe2CatalogAfterDrop.any { it.rootAgentId == sessionId })
                            fe2.global.archiveSession(sessionId)
                            assertTrue(fe2.global.getSessionCatalog(includeArchived = false).none { it.rootAgentId == sessionId })
                            assertTrue(fe2.global.getSessionCatalog(includeArchived = true).any { it.rootAgentId == sessionId })
                            fe2.global.unarchiveSession(sessionId)
                            assertTrue(fe2.global.getSessionCatalog(includeArchived = false).any { it.rootAgentId == sessionId })

                            // 5. BOTH ClientAgentDaemons remain 100% Online and execute commands cleanly!
                            val liveEnvs = fetchEnvironmentsApi(fe2Client, ctx.baseHttps, fe2Token.plaintextToken)
                            assertEquals(EnvironmentStatus.Online, liveEnvs.single { it.environmentId == envAlphaId }.status)
                            assertEquals(EnvironmentStatus.Online, liveEnvs.single { it.environmentId == envBetaId }.status)

                            val gwAlpha = RemoteEnvironmentExecutionGateway(ctx.handle.environmentHub, envAlphaId, sessionId)
                            val gwBeta = RemoteEnvironmentExecutionGateway(ctx.handle.environmentHub, envBetaId, sessionId)
                            val outAlpha = assertIs<RemoteExecutionResult.Success<*>>(
                                gwAlpha.execCommand(
                                    EnvironmentOperation.ExecCommand(
                                        command = "echo ALPHA_STILL_ALIVE",
                                        workingDirectory = alphaWork.absolutePath,
                                        tty = false,
                                    ),
                                ),
                            ).value as io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.ShellOutput
                            val outBeta = assertIs<RemoteExecutionResult.Success<*>>(
                                gwBeta.execCommand(
                                    EnvironmentOperation.ExecCommand(
                                        command = "echo BETA_STILL_ALIVE",
                                        workingDirectory = betaWork.absolutePath,
                                        tty = false,
                                    ),
                                ),
                            ).value as io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.ShellOutput
                            assertEquals("ALPHA_STILL_ALIVE", outAlpha.output.trim())
                            assertEquals("BETA_STILL_ALIVE", outBeta.output.trim())
                        } finally {
                            fe2.closeCleanly()
                        }
                    } finally {
                        fe2Client.close()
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
        val env = loadOrchestrationCloudEnvOrNull() ?: return@test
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
                    config = alphaConfig,
                    executor = alphaExec1,
                    httpClient = ctx.httpClient,
                )
                val daemonBeta = ClientAgentDaemon(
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
                        gwAlpha.execCommand(
                            EnvironmentOperation.ExecCommand(
                                command = "echo \$\$ > \"${cancelPidFile.absolutePath}\" && exec sleep 30",
                                workingDirectory = alphaWork.absolutePath,
                                tty = false,
                                yieldTimeMillis = 25_000L,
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
                        gwAlpha.execCommand(
                            EnvironmentOperation.ExecCommand(
                                command = "if kill -0 $cancelledPid 2>/dev/null; then echo ALIVE; else echo DEAD; fi",
                                workingDirectory = alphaWork.absolutePath,
                                tty = false,
                                yieldTimeMillis = 5_000L,
                            ),
                        ),
                    ).value as io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.ShellOutput
                    assertEquals("DEAD", verifyDead.output.trim())

                    // B. Launch real `sleep 30` on env-alpha, abruptly close env-alpha -> FailedDisconnectedUnknownOutcome(sideEffectsPossible=true),
                    //    no failover to env-beta, and no auto-replay when env-alpha reconnects with ConnectionGeneration(2)!
                    val dropPidFile = File(alphaWork, "drop-sleep.pid")
                    val replayMarkerFile = File(alphaWork, "replay-marker.log")
                    val inFlightCall = async {
                        gwAlpha.execCommand(
                            EnvironmentOperation.ExecCommand(
                                command = "echo \$\$ > \"${dropPidFile.absolutePath}\" && " +
                                    "echo RUN >> \"${replayMarkerFile.absolutePath}\" && exec sleep 30",
                                workingDirectory = alphaWork.absolutePath,
                                tty = false,
                                yieldTimeMillis = 25_000L,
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
                        gwBeta.execCommand(
                            EnvironmentOperation.ExecCommand(
                                command = "echo BETA_UNAFFECTED",
                                workingDirectory = betaWork.absolutePath,
                                tty = false,
                            ),
                        ),
                    ).value as io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.ShellOutput
                    assertEquals("BETA_UNAFFECTED", betaHealthyCheck.output.trim())

                    // Wait for daemonAlpha1 to finish closing, then reconnect env-alpha via a fresh daemon -> ConnectionGeneration(2)!
                    withTimeout(10.seconds) {
                        daemonAlpha1.state.first { it is ClientAgentSessionState.Closed }
                    }
                    alphaExec1.close()

                    alphaExec2 = DefaultClientAgentExecutor(defaultWorkingDirectory = Path(alphaWork.absolutePath))
                    daemonAlpha2 = ClientAgentDaemon(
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
                        gwAlpha.execCommand(
                            EnvironmentOperation.ExecCommand(
                                command = "echo ALPHA_GEN2_OK",
                                workingDirectory = alphaWork.absolutePath,
                                tty = false,
                            ),
                        ),
                    ).value as io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.ShellOutput
                    assertEquals("ALPHA_GEN2_OK", gen2Check.output.trim())

                    // C. Revoke env-beta via POST /api/v1/environments/env-beta/revoke ->
                    //    env-beta immediately disconnects & fails to reconnect (Rejected), while env-alpha remains unaffected!
                    val revokeResp = ctx.httpClient.post("${ctx.baseHttps}/api/v1/environments/${envBetaId.value}/revoke") {
                        header(HttpHeaders.Authorization, "Bearer ${frontendToken.plaintextToken}")
                    }
                    assertEquals(HttpStatusCode.OK, revokeResp.status, "Revoke failed: ${revokeResp.bodyAsText()}")
                    val revokeJson = OrchestrationJson.parseToJsonElement(revokeResp.bodyAsText()).jsonObject
                    assertEquals(envBetaId.value, revokeJson["environment_id"]?.jsonPrimitive?.content)
                    assertTrue(revokeJson["revoked"]?.jsonPrimitive?.boolean == true)

                    // daemonBeta immediately disconnects and enters terminal Rejected state upon reconnect attempt!
                    val rejectedState = withTimeout(15.seconds) {
                        daemonBeta.state.first { it is ClientAgentSessionState.Rejected }
                    }
                    assertIs<ClientAgentSessionState.Rejected>(rejectedState)

                    // GET /api/v1/environments shows env-beta Revoked and env-alpha Online (gen 2).
                    val postRevokeEnvs = fetchEnvironmentsApi(ctx.httpClient, ctx.baseHttps, frontendToken.plaintextToken)
                    val betaPost = postRevokeEnvs.single { it.environmentId == envBetaId }
                    val alphaPost = postRevokeEnvs.single { it.environmentId == envAlphaId }
                    assertEquals(EnvironmentStatus.Revoked, betaPost.status)
                    assertNull(betaPost.connectionGeneration)
                    assertEquals(EnvironmentStatus.Online, alphaPost.status)
                    assertEquals(ConnectionGeneration(2L), alphaPost.connectionGeneration)

                    // Dispatching to revoked env-beta fails immediately without dispatch.
                    val betaAfterRevoke = assertIs<RemoteExecutionResult.Failure>(
                        gwBeta.execCommand(
                            EnvironmentOperation.ExecCommand(
                                command = "echo SHOULD_NOT_RUN",
                                workingDirectory = betaWork.absolutePath,
                                tty = false,
                            ),
                        ),
                    )
                    val betaOfflineState = assertIs<RemoteCallState.FailedNotDispatched>(betaAfterRevoke.state)
                    assertEquals(NotDispatchedReason.EnvironmentOffline, betaOfflineState.reason)
                    assertFalse(betaAfterRevoke.sideEffectsPossible)

                    // env-alpha continues working 100% unaffected!
                    val alphaStillWorks = assertIs<RemoteExecutionResult.Success<*>>(
                        gwAlpha.execCommand(
                            EnvironmentOperation.ExecCommand(
                                command = "echo ALPHA_UNAFFECTED_BY_BETA_REVOKE",
                                workingDirectory = alphaWork.absolutePath,
                                tty = false,
                            ),
                        ),
                    ).value as io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.ShellOutput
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
