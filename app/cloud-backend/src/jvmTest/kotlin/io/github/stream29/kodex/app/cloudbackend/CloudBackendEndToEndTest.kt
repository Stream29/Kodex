@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.postgres.PostgresConfig
import io.github.stream29.kodex.agentstorage.postgres.PostgresCredentials
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresSslMode
import io.github.stream29.kodex.agentstorage.postgres.grantReadOnlySqlRole
import io.github.stream29.kodex.backend.BackendBusinessProtocol
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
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
import io.github.stream29.kodex.rpc.models.AgentSqlError
import io.github.stream29.kodex.rpc.models.OAuthTarget
import io.github.stream29.kodex.rpc.server.defaultBackendSettings
import io.github.stream29.kodex.rpc.server.withBackendServicesWithPersistence
import io.github.stream29.kodex.rpc.websocket.WebSocketRpcTransport
import io.github.stream29.kodex.utils.mq.rabbitmq.RabbitMqBroker
import io.github.stream29.kodex.utils.mq.rabbitmq.RabbitMqConfig
import io.github.stream29.kodex.utils.stream.redis.RedisStreamConfig
import io.github.stream29.kodex.utils.stream.redis.RedisStreamService
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.websocket.close
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import kotlinx.rpc.krpc.client.InitializedKrpcClient
import kotlinx.rpc.krpc.rpcClientConfig
import kotlinx.rpc.krpc.serialization.json.json
import kotlinx.rpc.withService
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.security.KeyStore
import java.security.cert.CertificateFactory
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private data class CloudE2eEnv(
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

private fun loadCloudE2eEnvOrNull(): CloudE2eEnv? {
    val pgHost = System.getenv("KODEX_TEST_CLOUD_PG_HOST")?.takeIf { it.isNotBlank() } ?: return null
    val redisUri = System.getenv("KODEX_TEST_CLOUD_REDIS_URI")?.takeIf { it.isNotBlank() } ?: return null
    val rabbitUri = System.getenv("KODEX_TEST_CLOUD_RABBITMQ_URI")?.takeIf { it.isNotBlank() } ?: return null
    return CloudE2eEnv(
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

private val E2eJson = Json { ignoreUnknownKeys = true }

val cloudBackendEndToEndTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("Direct TLS HTTPS/WSS serves pre-compressed Wasm, cookie auth, CSWSH gate, full kRPC + PG kodex_sql_ro, and token revocation") {
        val env = loadCloudE2eEnvOrNull() ?: return@test
        withTimeout(90.seconds) {
            val tempRoot = Files.createTempDirectory("kodex-cloud-e2e-tls-").toFile()
            val workspaceDir = File(tempRoot, "workspace").apply { mkdirs() }
            val certFile = File(tempRoot, "server.crt")
            val keyFile = File(tempRoot, "server.key")
            generateLoopbackSelfSignedCert(certFile, keyFile)

            val schemaName = "cloud_e2e_${System.nanoTime()}"
            try {
                withIsolatedCloudSchema(env, schemaName) { database ->
                    val tokenStore = PostgresDeviceTokenStore(database)
                    val oauthHub = CloudOAuthCallbackHub()
                    val redisConfig = RedisStreamConfig(
                        uri = env.redisUri,
                        keyPrefix = "kodex:e2e:$schemaName:",
                    )
                    val rabbitConfig = RabbitMqConfig(uri = env.rabbitMqUri)
                    RedisStreamService(redisConfig).use { streamService ->
                        RabbitMqBroker(rabbitConfig).use { broker ->
                            withBackendServicesWithPersistence(
                                home = Path(File(tempRoot, "home").absolutePath),
                                codexHome = Path(File(tempRoot, "codex").absolutePath),
                                agentsHome = Path(File(tempRoot, "agents").absolutePath),
                                defaults = defaultBackendSettings().copy(
                                    sessionTitle = SessionTitleSettings(enabled = false),
                                    newSession = KodexNewSessionSettings(model = OpenAiModelId("test-model")),
                                ),
                                createLoginClient = { E2eStubLoginClient },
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
                                    workingDirectory = workspaceDir.absolutePath,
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
                                    assertTrue(handle.isTls)
                                    val baseHttps = "https://127.0.0.1:${handle.boundPort}"
                                    val baseWss = "wss://127.0.0.1:${handle.boundPort}"
                                    val client = newTrustingHttpsClient(certFile)
                                    try {
                                        // 1. /healthz and /readyz over HTTPS
                                        val health = client.get("$baseHttps/healthz")
                                        assertEquals(HttpStatusCode.OK, health.status)
                                        val healthJson = E2eJson.parseToJsonElement(health.bodyAsText()).jsonObject
                                        assertEquals("ok", healthJson["status"]?.jsonPrimitive?.content)
                                        assertEquals(BackendBusinessProtocol, healthJson["business_protocol"]?.jsonPrimitive?.content)

                                        val ready = client.get("$baseHttps/readyz")
                                        assertEquals(HttpStatusCode.OK, ready.status)
                                        val readyJson = E2eJson.parseToJsonElement(ready.bodyAsText()).jsonObject
                                        assertEquals("ready", readyJson["status"]?.jsonPrimitive?.content)
                                        assertTrue(readyJson["postgres"]?.jsonPrimitive?.boolean == true)
                                        assertTrue(readyJson["redis"]?.jsonPrimitive?.boolean == true)
                                        assertTrue(readyJson["rabbitmq"]?.jsonPrimitive?.boolean == true)

                                        // 2. Embedded pre-compressed Wasm hosting + ETag + 304 + br/gzip + application/wasm
                                        val indexResp = client.get("$baseHttps/")
                                        assertEquals(HttpStatusCode.OK, indexResp.status)
                                        val etag = indexResp.headers[HttpHeaders.ETag]
                                        assertNotNull(etag, "Expected ETag header on GET /")
                                        assertTrue(indexResp.bodyAsText().contains("kodex-web.js"))

                                        val notModified = client.get("$baseHttps/") {
                                            header(HttpHeaders.IfNoneMatch, etag)
                                        }
                                        assertEquals(HttpStatusCode.NotModified, notModified.status)

                                        val jsBr = client.get("$baseHttps/kodex-web.js") {
                                            header(HttpHeaders.AcceptEncoding, "br")
                                        }
                                        assertEquals(HttpStatusCode.OK, jsBr.status)
                                        assertEquals("br", jsBr.headers[HttpHeaders.ContentEncoding])
                                        assertTrue(jsBr.bodyAsBytes().isNotEmpty())

                                        val jsGz = client.get("$baseHttps/kodex-web.js") {
                                            header(HttpHeaders.AcceptEncoding, "gzip")
                                        }
                                        assertEquals(HttpStatusCode.OK, jsGz.status)
                                        assertEquals("gzip", jsGz.headers[HttpHeaders.ContentEncoding])
                                        assertTrue(jsGz.bodyAsBytes().isNotEmpty())

                                        val wasmAssetName = findEmbeddedWasmFilename()
                                        assertNotNull(wasmAssetName, "Expected embedded .wasm file in static/web classpath resources")
                                        val wasmBr = client.get("$baseHttps/$wasmAssetName") {
                                            header(HttpHeaders.AcceptEncoding, "br")
                                        }
                                        assertEquals(HttpStatusCode.OK, wasmBr.status)
                                        assertEquals("application/wasm", wasmBr.headers[HttpHeaders.ContentType]?.substringBefore(';'))
                                        assertEquals("br", wasmBr.headers[HttpHeaders.ContentEncoding])
                                        assertTrue(wasmBr.bodyAsBytes().isNotEmpty())

                                        val wasmGz = client.get("$baseHttps/$wasmAssetName") {
                                            header(HttpHeaders.AcceptEncoding, "gzip")
                                        }
                                        assertEquals(HttpStatusCode.OK, wasmGz.status)
                                        assertEquals("application/wasm", wasmGz.headers[HttpHeaders.ContentType]?.substringBefore(';'))
                                        assertEquals("gzip", wasmGz.headers[HttpHeaders.ContentEncoding])
                                        assertTrue(wasmGz.bodyAsBytes().isNotEmpty())

                                        // 3. Device token creation + Browser Cookie Login
                                        val unauthSession = client.get("$baseHttps/api/v1/auth/session")
                                        assertEquals(HttpStatusCode.OK, unauthSession.status)
                                        assertFalse(
                                            E2eJson.parseToJsonElement(unauthSession.bodyAsText())
                                                .jsonObject["authenticated"]!!.jsonPrimitive.boolean,
                                        )

                                        val issued = tokenStore.createToken(label = "e2e-laptop")
                                        val listed = tokenStore.listTokens()
                                        assertTrue(listed.any { it.tokenId == issued.record.tokenId && it.label == "e2e-laptop" })

                                        val badLogin = client.post("$baseHttps/api/v1/auth/login") {
                                            contentType(ContentType.Application.Json)
                                            setBody("""{"token":"kdx_wrong_token"}""")
                                        }
                                        assertEquals(HttpStatusCode.Unauthorized, badLogin.status)

                                        val malformedLogin = client.post("$baseHttps/api/v1/auth/login") {
                                            contentType(ContentType.Application.Json)
                                            setBody("{malformed-json")
                                        }
                                        assertEquals(HttpStatusCode.BadRequest, malformedLogin.status)

                                        val oversizedLogin = client.post("$baseHttps/api/v1/auth/login") {
                                            contentType(ContentType.Application.Json)
                                            setBody("""{"token":"${"a".repeat(20_000)}"}""")
                                        }
                                        assertEquals(HttpStatusCode.PayloadTooLarge, oversizedLogin.status)

                                        val goodLogin = client.post("$baseHttps/api/v1/auth/login") {
                                            contentType(ContentType.Application.Json)
                                            setBody(buildJsonObject { put("token", issued.plaintextToken) }.toString())
                                        }
                                        assertEquals(HttpStatusCode.OK, goodLogin.status)
                                        val setCookieHeader = goodLogin.headers.getAll(HttpHeaders.SetCookie)?.singleOrNull()
                                        assertNotNull(setCookieHeader, "Expected Set-Cookie header on login")
                                        assertTrue(setCookieHeader.contains("kodex_session="))
                                        assertTrue(setCookieHeader.contains("HttpOnly", ignoreCase = true))
                                        assertTrue(setCookieHeader.contains("Secure", ignoreCase = true))
                                        assertTrue(setCookieHeader.contains("SameSite=Lax", ignoreCase = true))
                                        assertTrue(setCookieHeader.contains("Path=/", ignoreCase = true))
                                        val cookiePair = setCookieHeader.substringBefore(';')

                                        val loginBody = E2eJson.parseToJsonElement(goodLogin.bodyAsText()).jsonObject
                                        assertTrue(loginBody["authenticated"]!!.jsonPrimitive.boolean)
                                        assertEquals(BackendBusinessProtocol, loginBody["business_protocol"]!!.jsonPrimitive.content)
                                        assertEquals(workspaceDir.absolutePath, loginBody["working_directory"]!!.jsonPrimitive.content)
                                        assertEquals("e2e-laptop", loginBody["token_label"]!!.jsonPrimitive.content)

                                        val authSession = client.get("$baseHttps/api/v1/auth/session") {
                                            header(HttpHeaders.Cookie, cookiePair)
                                        }
                                        assertEquals(HttpStatusCode.OK, authSession.status)
                                        val authSessionJson = E2eJson.parseToJsonElement(authSession.bodyAsText()).jsonObject
                                        assertTrue(authSessionJson["authenticated"]!!.jsonPrimitive.boolean)
                                        assertEquals("e2e-laptop", authSessionJson["token_label"]!!.jsonPrimitive.content)

                                        // 4. Pre-upgrade WSS security gates: protocol mismatch (426), missing auth (401), CSWSH (403)
                                        val badProto = client.get("$baseHttps/rpc/v1?protocol=0.7.9") {
                                            header(HttpHeaders.Authorization, "Bearer ${issued.plaintextToken}")
                                        }
                                        assertEquals(HttpStatusCode.UpgradeRequired, badProto.status)

                                        val noAuthWs = client.get("$baseHttps/rpc/v1?protocol=$BackendBusinessProtocol")
                                        assertEquals(HttpStatusCode.Unauthorized, noAuthWs.status)

                                        val evilOriginWs = client.get("$baseHttps/rpc/v1?protocol=$BackendBusinessProtocol") {
                                            header(HttpHeaders.Cookie, cookiePair)
                                            header(HttpHeaders.Origin, "https://evil.example")
                                        }
                                        assertEquals(HttpStatusCode.Forbidden, evilOriginWs.status)

                                        val missingOriginWs = client.get("$baseHttps/rpc/v1?protocol=$BackendBusinessProtocol") {
                                            header(HttpHeaders.Cookie, cookiePair)
                                        }
                                        assertEquals(HttpStatusCode.Forbidden, missingOriginWs.status)

                                        // 5. Real kRPC over WSS using Bearer Token + PG kodex_sql_ro queryAgentSql!
                                        var createdSessionId = 0
                                        run {
                                            val socket = client.webSocketSession(
                                                urlString = "$baseWss/rpc/v1?protocol=$BackendBusinessProtocol",
                                                block = {
                                                    header(HttpHeaders.Authorization, "Bearer ${issued.plaintextToken}")
                                                },
                                            )
                                            var transport: WebSocketRpcTransport? = null
                                            try {
                                                val opened = WebSocketRpcTransport(socket, currentCoroutineContext())
                                                    .also { transport = it }
                                                val rawClient = object : InitializedKrpcClient(
                                                    rpcClientConfig { serialization { json { serializersModule = RpcWireSerializers } } },
                                                    opened,
                                                ) {}
                                                val rpcClient = RestoringRpcClient(rawClient)
                                                val global = rpcClient.withService<GlobalRpc>()
                                                val runtime = rpcClient.withService<AgentRuntimeRpc>()

                                                val sessionId = global.createSession(Path(workspaceDir.absolutePath))
                                                createdSessionId = sessionId.value
                                                assertTrue(global.isRootAgent(sessionId))

                                                val catalog = global.getSessionCatalog(includeArchived = false)
                                                assertTrue(catalog.any { it.rootAgentId == sessionId })

                                                runtime.keepAgentAlive(sessionId)

                                                // Real PG kodex_sql_ro query over WSS kRPC!
                                                val sqlRes = global.queryAgentSql(
                                                    "SELECT agent_id, root_agent_id FROM agents WHERE agent_id = ${sessionId.value}",
                                                )
                                                assertNull(sqlRes.error, "Expected SQL query to succeed: $sqlRes")
                                                assertEquals("postgresql", sqlRes.engine)
                                                assertEquals(listOf("agent_id", "root_agent_id"), sqlRes.columns)
                                                assertEquals(1, sqlRes.rows?.size)

                                                // Private table denied by kodex_sql_ro
                                                val deniedRes = global.queryAgentSql("SELECT * FROM schedules")
                                                assertEquals(AgentSqlError.DENIED, deniedRes.error?.code)
                                            } finally {
                                                withContext(NonCancellable) {
                                                    transport?.shutdown()
                                                    socket.close()
                                                }
                                            }
                                        }
                                        assertTrue(createdSessionId > 0)

                                        // 6. Real kRPC over WSS using same-origin Browser Cookie + matching Origin!
                                        run {
                                            val socket = client.webSocketSession(
                                                urlString = "$baseWss/rpc/v1?protocol=$BackendBusinessProtocol",
                                                block = {
                                                    header(HttpHeaders.Cookie, cookiePair)
                                                    header(HttpHeaders.Origin, baseHttps)
                                                },
                                            )
                                            var transport: WebSocketRpcTransport? = null
                                            try {
                                                val opened = WebSocketRpcTransport(socket, currentCoroutineContext())
                                                    .also { transport = it }
                                                val rawClient = object : InitializedKrpcClient(
                                                    rpcClientConfig { serialization { json { serializersModule = RpcWireSerializers } } },
                                                    opened,
                                                ) {}
                                                val rpcClient = RestoringRpcClient(rawClient)
                                                val global = rpcClient.withService<GlobalRpc>()
                                                val id = io.github.stream29.kodex.agentstorage.cleanmodels.AgentId(createdSessionId)
                                                assertTrue(global.isRootAgent(id))
                                                assertTrue(global.deleteSession(id))
                                                assertFalse(global.isRootAgent(id))
                                            } finally {
                                                withContext(NonCancellable) {
                                                    transport?.shutdown()
                                                    socket.close()
                                                }
                                            }
                                        }

                                        // 7. Revoking device token immediately invalidates BOTH Bearer token AND browser cookie!
                                        assertTrue(tokenStore.revokeToken(issued.record.tokenId))

                                        val revokedBearerSession = client.get("$baseHttps/api/v1/auth/session") {
                                            header(HttpHeaders.Authorization, "Bearer ${issued.plaintextToken}")
                                        }
                                        assertFalse(
                                            E2eJson.parseToJsonElement(revokedBearerSession.bodyAsText())
                                                .jsonObject["authenticated"]!!.jsonPrimitive.boolean,
                                        )

                                        val revokedCookieSession = client.get("$baseHttps/api/v1/auth/session") {
                                            header(HttpHeaders.Cookie, cookiePair)
                                        }
                                        assertFalse(
                                            E2eJson.parseToJsonElement(revokedCookieSession.bodyAsText())
                                                .jsonObject["authenticated"]!!.jsonPrimitive.boolean,
                                        )

                                        val revokedBearerWs = client.get("$baseHttps/rpc/v1?protocol=$BackendBusinessProtocol") {
                                            header(HttpHeaders.Authorization, "Bearer ${issued.plaintextToken}")
                                        }
                                        assertEquals(HttpStatusCode.Unauthorized, revokedBearerWs.status)

                                        val revokedCookieWs = client.get("$baseHttps/rpc/v1?protocol=$BackendBusinessProtocol") {
                                            header(HttpHeaders.Cookie, cookiePair)
                                            header(HttpHeaders.Origin, baseHttps)
                                        }
                                        assertEquals(HttpStatusCode.Unauthorized, revokedCookieWs.status)

                                        // 8. Logout revokes browser session and clears cookie
                                        val freshToken = tokenStore.createToken("e2e-logout")
                                        val login2 = client.post("$baseHttps/api/v1/auth/login") {
                                            contentType(ContentType.Application.Json)
                                            setBody(buildJsonObject { put("token", freshToken.plaintextToken) }.toString())
                                        }
                                        assertEquals(HttpStatusCode.OK, login2.status)
                                        val cookie2 = login2.headers.getAll(HttpHeaders.SetCookie)!!.single().substringBefore(';')

                                        val logoutResp = client.post("$baseHttps/api/v1/auth/logout") {
                                            header(HttpHeaders.Cookie, cookie2)
                                        }
                                        assertEquals(HttpStatusCode.NoContent, logoutResp.status)
                                        val clearCookie = logoutResp.headers.getAll(HttpHeaders.SetCookie)?.singleOrNull()
                                        assertNotNull(clearCookie)
                                        assertTrue(clearCookie.contains("Max-Age=0", ignoreCase = true))

                                        val postLogoutSession = client.get("$baseHttps/api/v1/auth/session") {
                                            header(HttpHeaders.Cookie, cookie2)
                                        }
                                        assertFalse(
                                            E2eJson.parseToJsonElement(postLogoutSession.bodyAsText())
                                                .jsonObject["authenticated"]!!.jsonPrimitive.boolean,
                                        )
                                    } finally {
                                        client.close()
                                    }
                                }
                            }
                        }
                    }
                }
            } finally {
                tempRoot.deleteRecursively()
            }
        }
    }

    test("Reverse proxy mode honors trusted X-Forwarded headers and ignores spoofed headers from untrusted peers") {
        val env = loadCloudE2eEnvOrNull() ?: return@test
        withTimeout(60.seconds) {
            val tempRoot = Files.createTempDirectory("kodex-cloud-e2e-proxy-").toFile()
            val workspaceDir = File(tempRoot, "workspace").apply { mkdirs() }
            val schemaName = "cloud_proxy_${System.nanoTime()}"
            try {
                withIsolatedCloudSchema(env, schemaName) { database ->
                    val tokenStore = PostgresDeviceTokenStore(database)
                    val issued = tokenStore.createToken("proxy-test")
                    val oauthHub = CloudOAuthCallbackHub()
                    RedisStreamService(RedisStreamConfig(env.redisUri, "kodex:e2e:$schemaName:")).use { streamService ->
                        RabbitMqBroker(RabbitMqConfig(uri = env.rabbitMqUri)).use { broker ->
                            withBackendServicesWithPersistence(
                                home = Path(File(tempRoot, "home").absolutePath),
                                codexHome = Path(File(tempRoot, "codex").absolutePath),
                                agentsHome = Path(File(tempRoot, "agents").absolutePath),
                                createLoginClient = { E2eStubLoginClient },
                                createClient = {
                                    mockOpenAiClient { listModels { OpenAiResult.Success(ModelsResponse(emptyList())) } }
                                },
                                broker = broker,
                                streamService = streamService,
                                createPersistence = { owner, deps, activeBroker, admission ->
                                    createPostgresBackendPersistence(owner, database, deps, activeBroker, admission)
                                },
                            ) { services ->
                                val httpClient = HttpClient(CIO) { install(WebSockets) }
                                try {
                                    // A. Trusted loopback proxy (127.0.0.1/32)
                                    withCloudBackendServer(
                                        config = CloudBackendServerConfig(
                                            host = "127.0.0.1",
                                            port = 0,
                                            trustedProxies = listOf("127.0.0.1/32"),
                                            workingDirectory = workspaceDir.absolutePath,
                                        ),
                                        database = database,
                                        tokenStore = tokenStore,
                                        services = services,
                                        oauthCallbackHub = oauthHub,
                                        checkRedisReady = { true },
                                        checkRabbitMqReady = { true },
                                    ) { handle ->
                                        assertFalse(handle.isTls)
                                        val base = "http://127.0.0.1:${handle.boundPort}"
                                        val loginResp = httpClient.post("$base/api/v1/auth/login") {
                                            contentType(ContentType.Application.Json)
                                            header(HttpHeaders.XForwardedProto, "https")
                                            header(HttpHeaders.XForwardedHost, "kodex.example.com")
                                            setBody(buildJsonObject { put("token", issued.plaintextToken) }.toString())
                                        }
                                        assertEquals(HttpStatusCode.OK, loginResp.status)
                                        val setCookie = loginResp.headers.getAll(HttpHeaders.SetCookie)?.singleOrNull()
                                        assertNotNull(setCookie)
                                        assertTrue(setCookie.contains("Secure", ignoreCase = true), "Expected Secure cookie behind trusted HTTPS proxy: $setCookie")
                                        assertTrue(setCookie.contains("HttpOnly", ignoreCase = true))
                                        assertTrue(setCookie.contains("SameSite=Lax", ignoreCase = true))

                                        val oauthCfg = httpClient.get("$base/api/v1/oauth/config") {
                                            header(HttpHeaders.Authorization, "Bearer ${issued.plaintextToken}")
                                            header(HttpHeaders.XForwardedProto, "https")
                                            header(HttpHeaders.XForwardedHost, "kodex.example.com")
                                        }
                                        assertEquals(HttpStatusCode.OK, oauthCfg.status)
                                        val cfgJson = E2eJson.parseToJsonElement(oauthCfg.bodyAsText()).jsonObject
                                        assertEquals(
                                            "https://kodex.example.com/oauth/mcp/callback",
                                            cfgJson["mcp_callback_url"]?.jsonPrimitive?.content,
                                        )

                                        val probe = httpClient.post("$base/api/v1/oauth/openai/probe") {
                                            header(HttpHeaders.Authorization, "Bearer ${issued.plaintextToken}")
                                            header(HttpHeaders.XForwardedProto, "https")
                                            header(HttpHeaders.XForwardedHost, "kodex.example.com")
                                        }
                                        assertEquals(HttpStatusCode.OK, probe.status)
                                        val probeJson = E2eJson.parseToJsonElement(probe.bodyAsText()).jsonObject
                                        assertEquals("https_callback", probeJson["mode"]?.jsonPrimitive?.content)
                                        assertEquals(
                                            "https://kodex.example.com/oauth/openai/callback",
                                            probeJson["callback_url"]?.jsonPrimitive?.content,
                                        )
                                    }

                                    // B. Untrusted proxy allowlist (10.99.0.0/16) -> loopback peer is UNTRUSTED, spoofed headers ignored!
                                    withCloudBackendServer(
                                        config = CloudBackendServerConfig(
                                            host = "127.0.0.1",
                                            port = 0,
                                            trustedProxies = listOf("10.99.0.0/16"),
                                            workingDirectory = workspaceDir.absolutePath,
                                        ),
                                        database = database,
                                        tokenStore = tokenStore,
                                        services = services,
                                        oauthCallbackHub = oauthHub,
                                        checkRedisReady = { true },
                                        checkRabbitMqReady = { true },
                                    ) { handle ->
                                        val base = "http://127.0.0.1:${handle.boundPort}"
                                        val loginResp = httpClient.post("$base/api/v1/auth/login") {
                                            contentType(ContentType.Application.Json)
                                            header(HttpHeaders.XForwardedProto, "https")
                                            header(HttpHeaders.XForwardedHost, "evil.example")
                                            setBody(buildJsonObject { put("token", issued.plaintextToken) }.toString())
                                        }
                                        assertEquals(HttpStatusCode.OK, loginResp.status)
                                        val setCookie = loginResp.headers.getAll(HttpHeaders.SetCookie)?.singleOrNull()
                                        assertNotNull(setCookie)
                                        assertFalse(
                                            setCookie.contains("Secure", ignoreCase = true),
                                            "Untrusted peer must not cause Secure flag via spoofed X-Forwarded-Proto: $setCookie",
                                        )

                                        val oauthCfg = httpClient.get("$base/api/v1/oauth/config") {
                                            header(HttpHeaders.Authorization, "Bearer ${issued.plaintextToken}")
                                            header(HttpHeaders.XForwardedProto, "https")
                                            header(HttpHeaders.XForwardedHost, "evil.example")
                                        }
                                        assertEquals(HttpStatusCode.OK, oauthCfg.status)
                                        val cfgJson = E2eJson.parseToJsonElement(oauthCfg.bodyAsText()).jsonObject
                                        val mcpUrl = cfgJson["mcp_callback_url"]?.jsonPrimitive?.content.orEmpty()
                                        assertFalse(mcpUrl.contains("evil.example"), "Untrusted X-Forwarded-Host must be ignored: $mcpUrl")
                                        assertTrue(mcpUrl.startsWith("http://127.0.0.1:${handle.boundPort}/oauth/mcp/callback"))

                                        val probe = httpClient.post("$base/api/v1/oauth/openai/probe") {
                                            header(HttpHeaders.Authorization, "Bearer ${issued.plaintextToken}")
                                            header(HttpHeaders.XForwardedProto, "https")
                                            header(HttpHeaders.XForwardedHost, "evil.example")
                                        }
                                        assertEquals(HttpStatusCode.OK, probe.status)
                                        val probeJson = E2eJson.parseToJsonElement(probe.bodyAsText()).jsonObject
                                        assertEquals("device_code", probeJson["mode"]?.jsonPrimitive?.content)
                                        assertNull(probeJson["callback_url"]?.jsonPrimitive?.contentOrNull)
                                    }
                                } finally {
                                    httpClient.close()
                                }
                            }
                        }
                    }
                }
            } finally {
                tempRoot.deleteRecursively()
            }
        }
    }

    test("Cloud OAuth endpoints deliver MCP HTTPS callback atomically and serve OpenAI probe + device code flow over HTTPS") {
        val env = loadCloudE2eEnvOrNull() ?: return@test
        withTimeout(60.seconds) {
            val tempRoot = Files.createTempDirectory("kodex-cloud-e2e-oauth-").toFile()
            val workspaceDir = File(tempRoot, "workspace").apply { mkdirs() }
            val certFile = File(tempRoot, "server.crt")
            val keyFile = File(tempRoot, "server.key")
            generateLoopbackSelfSignedCert(certFile, keyFile)

            val schemaName = "cloud_oauth_${System.nanoTime()}"
            var pollStep = 0
            val mockGateway = object : OpenAiDeviceAuthGateway {
                override suspend fun startDeviceAuth(): OpenAiDeviceAuthStartResponse = OpenAiDeviceAuthStartResponse(
                    deviceAuthId = "dev-e2e-01",
                    userCode = "KDX9-4242",
                    verificationUri = "https://auth.openai.com/codex/device",
                    intervalSeconds = 5,
                )

                override suspend fun pollDeviceAuth(
                    deviceAuthId: String,
                    userCode: String?,
                ): OpenAiDeviceAuthPollResponse {
                    pollStep++
                    return if (pollStep == 1) {
                        OpenAiDeviceAuthPollResponse(status = "pending")
                    } else {
                        OpenAiDeviceAuthPollResponse(status = "completed")
                    }
                }
            }

            try {
                withIsolatedCloudSchema(env, schemaName) { database ->
                    val tokenStore = PostgresDeviceTokenStore(database)
                    val issued = tokenStore.createToken("oauth-test")
                    val oauthHub = CloudOAuthCallbackHub()
                    RedisStreamService(RedisStreamConfig(env.redisUri, "kodex:e2e:$schemaName:")).use { streamService ->
                        RabbitMqBroker(RabbitMqConfig(uri = env.rabbitMqUri)).use { broker ->
                            withBackendServicesWithPersistence(
                                home = Path(File(tempRoot, "home").absolutePath),
                                codexHome = Path(File(tempRoot, "codex").absolutePath),
                                agentsHome = Path(File(tempRoot, "agents").absolutePath),
                                createLoginClient = { E2eStubLoginClient },
                                createClient = {
                                    mockOpenAiClient { listModels { OpenAiResult.Success(ModelsResponse(emptyList())) } }
                                },
                                broker = broker,
                                streamService = streamService,
                                openOAuthListener = { scope, target, candidates ->
                                    oauthHub.openListener(scope, target, candidates)
                                },
                                createPersistence = { owner, deps, activeBroker, admission ->
                                    createPostgresBackendPersistence(owner, database, deps, activeBroker, admission)
                                },
                            ) { services ->
                                withCloudBackendServer(
                                    config = CloudBackendServerConfig(
                                        host = "127.0.0.1",
                                        port = 0,
                                        tls = CloudTlsConfig(certFile.absolutePath, keyFile.absolutePath),
                                        workingDirectory = workspaceDir.absolutePath,
                                    ),
                                    database = database,
                                    tokenStore = tokenStore,
                                    services = services,
                                    oauthCallbackHub = oauthHub,
                                    checkRedisReady = { true },
                                    checkRabbitMqReady = { true },
                                    openAiDeviceAuthGateway = mockGateway,
                                ) { handle ->
                                    val baseHttps = "https://127.0.0.1:${handle.boundPort}"
                                    val client = newTrustingHttpsClient(certFile)
                                    try {
                                        // 1. MCP HTTPS callback delivered atomically to armed listener
                                        val listener = oauthHub.openListener(
                                            scope = this,
                                            target = OAuthTarget.Mcp("github"),
                                            candidates = oauthHub.candidateRedirectUris(baseHttps, OAuthTarget.Mcp("github")),
                                        )
                                        try {
                                            listener.armStateWithAdmission("mcp-state-xyz") { true }
                                            val callbackWaiter = async { listener.awaitCallback() }

                                            val cbResp = client.get("$baseHttps/oauth/mcp/callback?state=mcp-state-xyz&code=mcp-auth-code-99")
                                            assertEquals(HttpStatusCode.OK, cbResp.status)
                                            assertEquals("no-store", cbResp.headers[HttpHeaders.CacheControl])
                                            assertEquals("no-referrer", cbResp.headers["Referrer-Policy"])
                                            assertEquals(
                                                "$baseHttps/oauth/mcp/callback?state=mcp-state-xyz&code=mcp-auth-code-99",
                                                callbackWaiter.await(),
                                            )

                                            // Replay rejected (single-use)
                                            val replayResp = client.get("$baseHttps/oauth/mcp/callback?state=mcp-state-xyz&code=mcp-auth-code-99")
                                            assertEquals(HttpStatusCode.BadRequest, replayResp.status)
                                        } finally {
                                            listener.closeAndJoin()
                                        }

                                        // 2. OpenAI probe + device code start + poll over HTTPS
                                        val unauthProbe = client.post("$baseHttps/api/v1/oauth/openai/probe")
                                        assertEquals(HttpStatusCode.Unauthorized, unauthProbe.status)

                                        val probe = client.post("$baseHttps/api/v1/oauth/openai/probe") {
                                            header(HttpHeaders.Authorization, "Bearer ${issued.plaintextToken}")
                                        }
                                        assertEquals(HttpStatusCode.OK, probe.status)
                                        val probeJson = E2eJson.parseToJsonElement(probe.bodyAsText()).jsonObject
                                        assertEquals("https_callback", probeJson["mode"]?.jsonPrimitive?.content)
                                        assertEquals(
                                            "$baseHttps/oauth/openai/callback",
                                            probeJson["callback_url"]?.jsonPrimitive?.content,
                                        )
                                        assertTrue(probeJson["device_auth_supported"]?.jsonPrimitive?.boolean == true)

                                        val start = client.post("$baseHttps/api/v1/oauth/openai/device/start") {
                                            header(HttpHeaders.Authorization, "Bearer ${issued.plaintextToken}")
                                        }
                                        assertEquals(HttpStatusCode.OK, start.status)
                                        val startJson = E2eJson.parseToJsonElement(start.bodyAsText()).jsonObject
                                        assertEquals("dev-e2e-01", startJson["device_auth_id"]?.jsonPrimitive?.content)
                                        assertEquals("KDX9-4242", startJson["user_code"]?.jsonPrimitive?.content)

                                        val malformedPoll = client.post("$baseHttps/api/v1/oauth/openai/device/poll") {
                                            header(HttpHeaders.Authorization, "Bearer ${issued.plaintextToken}")
                                            contentType(ContentType.Application.Json)
                                            setBody("{malformed-poll")
                                        }
                                        assertEquals(HttpStatusCode.BadRequest, malformedPoll.status)

                                        val poll1 = client.post("$baseHttps/api/v1/oauth/openai/device/poll") {
                                            header(HttpHeaders.Authorization, "Bearer ${issued.plaintextToken}")
                                            contentType(ContentType.Application.Json)
                                            setBody("""{"device_auth_id":"dev-e2e-01","user_code":"KDX9-4242"}""")
                                        }
                                        assertEquals(HttpStatusCode.OK, poll1.status)
                                        assertEquals(
                                            "pending",
                                            E2eJson.parseToJsonElement(poll1.bodyAsText()).jsonObject["status"]?.jsonPrimitive?.content,
                                        )

                                        val poll2 = client.post("$baseHttps/api/v1/oauth/openai/device/poll") {
                                            header(HttpHeaders.Authorization, "Bearer ${issued.plaintextToken}")
                                            contentType(ContentType.Application.Json)
                                            setBody("""{"device_auth_id":"dev-e2e-01","user_code":"KDX9-4242"}""")
                                        }
                                        assertEquals(HttpStatusCode.OK, poll2.status)
                                        assertEquals(
                                            "completed",
                                            E2eJson.parseToJsonElement(poll2.bodyAsText()).jsonObject["status"]?.jsonPrimitive?.content,
                                        )
                                    } finally {
                                        client.close()
                                    }
                                }
                            }
                        }
                    }
                }
            } finally {
                tempRoot.deleteRecursively()
            }
        }
    }
}

private suspend fun withIsolatedCloudSchema(
    env: CloudE2eEnv,
    schemaName: String,
    block: suspend (PostgresDatabase) -> Unit,
) {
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
        val isolatedConfig = adminConfig.copy(schema = schemaName)
        PostgresDatabase.open(isolatedConfig, appCreds, roCreds).use { database ->
            ensureKodexCloudPostgresSchema(database)
            grantReadOnlySqlRole(database, env.pgRoUser, enforceReadOnlyRole = false)
            block(database)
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

private fun generateLoopbackSelfSignedCert(certFile: File, keyFile: File) {
    runOpenSsl(
        "req", "-x509", "-newkey", "rsa:2048", "-nodes",
        "-keyout", keyFile.absolutePath,
        "-out", certFile.absolutePath,
        "-days", "1",
        "-subj", "/CN=127.0.0.1",
        "-addext", "subjectAltName=IP:127.0.0.1,DNS:localhost",
    )
}

private fun newTrustingHttpsClient(certFile: File): HttpClient {
    val cert = ByteArrayInputStream(certFile.readBytes()).use { stream ->
        CertificateFactory.getInstance("X.509").generateCertificate(stream)
    }
    val trustStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
        load(null, null)
        setCertificateEntry("test-server", cert)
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

private fun findEmbeddedWasmFilename(): String? {
    val url = Thread.currentThread().contextClassLoader.getResource("static/web") ?: return null
    return when (url.protocol) {
        "file" -> File(url.toURI()).listFiles()
            ?.firstOrNull { it.isFile && it.name.endsWith(".wasm") }
            ?.name
        "jar" -> {
            val jarPath = url.path.substringAfter("file:").substringBefore("!")
            java.util.jar.JarFile(File(java.net.URI("file:$jarPath"))).use { jar ->
                jar.entries().asSequence()
                    .map { it.name }
                    .firstOrNull { it.startsWith("static/web/") && it.endsWith(".wasm") && '/' !in it.removePrefix("static/web/") }
                    ?.removePrefix("static/web/")
            }
        }
        else -> null
    }
}

private object E2eStubLoginClient : OpenAiLoginClient {
    override fun authorizationUrl(request: OpenAiLoginAuthorization): String = error("Unused in E2E")
    override suspend fun exchangeAuthorizationCode(
        request: OpenAiAuthorizationCodeExchange,
    ): OpenAiLoginResult<OpenAiSubscriptionTokens> = error("Unused in E2E")

    override suspend fun refreshSubscriptionTokens(
        refreshToken: String,
    ): OpenAiLoginResult<OpenAiSubscriptionTokenRefresh> = error("Unused in E2E")
}
