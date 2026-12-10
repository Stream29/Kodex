@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.postgres.PostgresConfig
import io.github.stream29.kodex.agentstorage.postgres.PostgresCredentials
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresSslMode
import io.github.stream29.kodex.agentstorage.postgres.grantReadOnlySqlRole
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.backend.BackendBusinessProtocol
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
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
import io.github.stream29.kodex.rpc.models.AccessDeviceRole
import io.github.stream29.kodex.rpc.models.AccessPasswordChangeResult
import io.github.stream29.kodex.rpc.models.ChangeAccessPassword
import io.github.stream29.kodex.rpc.models.CreateAccessDeviceToken
import io.github.stream29.kodex.rpc.models.AgentSqlError
import io.github.stream29.kodex.rpc.models.OAuthTarget
import io.github.stream29.kodex.rpc.server.defaultBackendSettings
import io.github.stream29.kodex.rpc.server.withBackendServicesWithPersistence
import io.github.stream29.kodex.utils.redis.RedisConnectionConfig
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.request.get
import io.ktor.client.request.head
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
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
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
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
)

private fun loadCloudE2eEnvOrNull(): CloudE2eEnv? {
    val pgHost = System.getenv("KODEX_TEST_CLOUD_PG_HOST")?.takeIf { it.isNotBlank() } ?: return null
    val redisUri = System.getenv("KODEX_TEST_CLOUD_REDIS_URI")?.takeIf { it.isNotBlank() } ?: return null
    return CloudE2eEnv(
        pgHost = pgHost,
        pgPort = System.getenv("KODEX_TEST_CLOUD_PG_PORT")?.toIntOrNull() ?: 5432,
        pgDb = System.getenv("KODEX_TEST_CLOUD_PG_DB")?.takeIf { it.isNotBlank() } ?: "kodex_test",
        pgUser = System.getenv("KODEX_TEST_CLOUD_PG_USER")?.takeIf { it.isNotBlank() } ?: "postgres",
        pgPassword = System.getenv("KODEX_TEST_CLOUD_PG_PASSWORD") ?: "postgres",
        pgRoUser = System.getenv("KODEX_TEST_CLOUD_PG_RO_USER")?.takeIf { it.isNotBlank() } ?: "kodex_sql_ro",
        pgRoPassword = System.getenv("KODEX_TEST_CLOUD_PG_RO_PASSWORD") ?: "kodex_ro_pass",
        redisUri = redisUri,
    )
}

private val E2eJson = Json { ignoreUnknownKeys = true }

val cloudBackendEndToEndTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("Direct TLS HTTPS/WSS serves pre-compressed Wasm, cookie auth, CSWSH gate, full kRPC + PG kodex_sql_ro, and token revocation") {
        val env = loadCloudE2eEnvOrNull() ?: return@test
        withTimeout(90.seconds) {
            val tempRoot = Files.createTempDirectory("kodex-cloud-e2e-tls-").toFile()
            val daemonCwd = "/fixture/tls-workspace"
            val certFile = File(tempRoot, "server.crt")
            val keyFile = File(tempRoot, "server.key")
            generateLoopbackSelfSignedCert(certFile, keyFile)

            val schemaName = "cloud_e2e_${System.nanoTime()}"
            try {
                withIsolatedCloudSchema(env, schemaName) { database ->
                    val tokenStore = PostgresDeviceTokenStore(database)
                    val oauthHub = CloudOAuthCallbackHub()
                    val environmentBridge = CloudEnvironmentRuntimeBridge(dispatcher = database.ioDispatcher)
                    SharedRedisClient.open(RedisConnectionConfig(uri = env.redisUri)).use { sharedRedis ->
                        withBackendServicesWithPersistence(
                            home = Path(File(tempRoot, "home").absolutePath),
                            codexHome = Path(File(tempRoot, "codex").absolutePath),
                            agentsHome = Path(File(tempRoot, "agents").absolutePath),
                            defaults = defaultBackendSettings().copy(
                                sessionTitle = SessionTitleSettings(enabled = false),
                                newSession = KodexNewSessionSettings(providerConfig = AgentProviderSelection.Responses(model = OpenAiModelId("test-model"))),
                            ),
                            providerRepository = cloudTestProviderRepository(),
                            createLoginClient = { E2eStubLoginClient },
                            turnStore = InMemoryTurnStore(),
                            createClient = {
                                mockOpenAiClient {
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
                                )
                            },
                        ) { services ->
                            val serverConfig = CloudBackendServerConfig(
                                host = "127.0.0.1",
                                port = 0,
                                authReverifyIntervalMs = 30_000L,
                                tls = CloudTlsConfig(
                                    certificatePath = certFile.absolutePath,
                                    privateKeyPath = keyFile.absolutePath,
                                ),
                            )
                            withCloudBackendServer(
                                config = serverConfig,
                                database = database,
                                tokenStore = tokenStore,
                                services = services,
                                oauthCallbackHub = oauthHub,
                                checkRedisReady = { sharedRedis.ping() },
                                checkTurnWakeupWorkerReady = { true },
                                environmentBridge = environmentBridge,
                                sharedRedis = sharedRedis,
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
                                    assertTrue(readyJson["turn_wakeup_worker"]?.jsonPrimitive?.boolean == true)

                                        // 2. Embedded pre-compressed Wasm hosting + ETag + 304 + br/gzip + application/wasm
                                        val indexResp = client.get("$baseHttps/")
                                        assertEquals(HttpStatusCode.OK, indexResp.status)
                                        assertNull(indexResp.headers[HttpHeaders.LastModified])
                                        val etag = indexResp.headers[HttpHeaders.ETag]
                                        assertNotNull(etag, "Expected ETag header on GET /")
                                        assertTrue(indexResp.bodyAsText().contains("kodex-web.js"))

                                        val notModified = client.get("$baseHttps/") {
                                            header(HttpHeaders.IfNoneMatch, etag)
                                        }
                                        assertEquals(HttpStatusCode.NotModified, notModified.status)

                                        val jsHead = client.head("$baseHttps/kodex-web.js") {
                                            header(HttpHeaders.AcceptEncoding, "br")
                                        }
                                        assertEquals(HttpStatusCode.OK, jsHead.status)
                                        assertNull(jsHead.headers[HttpHeaders.LastModified])
                                        val jsEtag = assertNotNull(jsHead.headers[HttpHeaders.ETag])

                                        // Stale ETag + synthetic JAR epoch If-Modified-Since must serve 200, never 304.
                                        val staleReload = client.get("$baseHttps/kodex-web.js?v=0.10.1") {
                                            header(HttpHeaders.AcceptEncoding, "br")
                                            header(HttpHeaders.IfNoneMatch, "\"stale-etag\"")
                                            header(HttpHeaders.IfModifiedSince, "Thu, 31 Jan 1980 16:00:00 GMT")
                                        }
                                        assertEquals(HttpStatusCode.OK, staleReload.status)
                                        assertEquals(jsEtag, staleReload.headers[HttpHeaders.ETag])

                                        val jsNotModified = client.get("$baseHttps/kodex-web.js?v=0.10.1") {
                                            header(HttpHeaders.AcceptEncoding, "br")
                                            header(HttpHeaders.IfNoneMatch, jsEtag)
                                            header(HttpHeaders.IfModifiedSince, "Thu, 31 Jan 1980 16:00:00 GMT")
                                        }
                                        assertEquals(HttpStatusCode.NotModified, jsNotModified.status)

                                        // Missing hashed Wasm assets must return 404, never SPA text/html fallback.
                                        val missingWasm = client.get("$baseHttps/0f9f792f1e04f50557d7.wasm")
                                        assertEquals(HttpStatusCode.NotFound, missingWasm.status)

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
                                        assertTrue(setCookieHeader.contains("SameSite=Strict", ignoreCase = true))
                                        assertTrue(setCookieHeader.contains("Path=/", ignoreCase = true))
                                        val cookiePair = setCookieHeader.substringBefore(';')

                                        val loginBody = E2eJson.parseToJsonElement(goodLogin.bodyAsText()).jsonObject
                                        assertTrue(loginBody["authenticated"]!!.jsonPrimitive.boolean)
                                        assertEquals(BackendBusinessProtocol, loginBody["business_protocol"]!!.jsonPrimitive.content)
                                        assertFalse("working_directory" in loginBody)
                                        assertEquals("e2e-laptop", loginBody["token_label"]!!.jsonPrimitive.content)

                                        val authSession = client.get("$baseHttps/api/v1/auth/session") {
                                            header(HttpHeaders.Cookie, cookiePair)
                                        }
                                        assertEquals(HttpStatusCode.OK, authSession.status)
                                        val authSessionJson = E2eJson.parseToJsonElement(authSession.bodyAsText()).jsonObject
                                        assertTrue(authSessionJson["authenticated"]!!.jsonPrimitive.boolean)
                                        assertEquals("e2e-laptop", authSessionJson["token_label"]!!.jsonPrimitive.content)
                                        assertFalse("working_directory" in authSessionJson)

                                        // 4. Retired /rpc/v1 returns 426 Upgrade Required; HTTP /api/* enforces auth (401) and origin (403)
                                        assertRpcV1Retired426(client, baseHttps, baseWss) {
                                            header(HttpHeaders.Authorization, "Bearer ${issued.plaintextToken}")
                                        }

                                        val noAuthApi = client.get("$baseHttps/api/settings/backend")
                                        assertEquals(HttpStatusCode.Unauthorized, noAuthApi.status)

                                        val evilOriginApi = client.get("$baseHttps/api/settings/backend") {
                                            header(HttpHeaders.Cookie, cookiePair)
                                            header(HttpHeaders.Origin, "https://evil.example")
                                        }
                                        assertEquals(HttpStatusCode.Forbidden, evilOriginApi.status)

                                        val missingOriginApi = client.get("$baseHttps/api/settings/backend") {
                                            header(HttpHeaders.Cookie, cookiePair)
                                        }
                                        assertEquals(HttpStatusCode.Forbidden, missingOriginApi.status)

                                        // 5. Business HTTP/SSE over HTTPS using Bearer Token + PG kodex_sql_ro queryAgentSql!
                                        var createdSessionId = 0
                                        withTestBearerBusiness(baseHttps, issued.plaintextToken, certFile) { ports ->
                                            val global = ports.global
                                            val agent = ports.agent

                                            assertTrue(global.getEnvironments().isEmpty())
                                            assertTrue(global.listPasskeys().isEmpty())
                                            val rpcIssued = global.createDeviceToken(
                                                CreateAccessDeviceToken("issued via RPC", AccessDeviceRole.Frontend, expiresInDays = 7),
                                            )
                                            assertTrue(global.listDeviceTokens().any { it.id == rpcIssued.metadata.id && it.label == "issued via RPC" })
                                            assertEquals(rpcIssued.metadata.id, tokenStore.verifyDeviceToken(rpcIssued.token)?.tokenId)
                                            assertTrue(global.revokeDeviceToken(rpcIssued.metadata.id))
                                            assertNull(tokenStore.verifyDeviceToken(rpcIssued.token))
                                            val daemonId = EnvironmentId("tls-e2e-daemon")
                                            val daemonToken = global.createDeviceToken(
                                                CreateAccessDeviceToken("tls-e2e-daemon", AccessDeviceRole.Agent, daemonId.value),
                                            )
                                            withTrackOneCloudTestDaemon(
                                                backendUrl = baseHttps,
                                                handle = handle,
                                                daemonId = daemonId,
                                                token = daemonToken.token,
                                                acceptsDirectory = { it == daemonCwd },
                                                httpClient = client,
                                            ) {
                                                val environment = global.getEnvironments().single()
                                                assertEquals(daemonId, environment.environmentId)
                                                assertEquals(EnvironmentStatus.Online, environment.status)

                                                val sessionId = global.spawnTestSession(daemonCwd, daemonId.value)
                                                createdSessionId = sessionId.value
                                                assertTrue(global.isRootAgent(sessionId))
                                                assertEquals(daemonId.value, agent.getWorkspace(sessionId).environmentId)

                                                val catalog = global.getSessionCatalog(includeArchived = false)
                                                assertTrue(catalog.any { it.rootAgentId == sessionId })

                                                agent.keepAgentAlive(sessionId)

                                                // Real PG kodex_sql_ro query over Business HTTP!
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
                                                val authTable = global.queryAgentSql("SELECT * FROM cloud_admin_user")
                                                assertEquals(AgentSqlError.DENIED, authTable.error?.code)
                                                assertTrue(global.revokeDeviceToken(daemonToken.metadata.id))
                                                withTimeout(3.seconds) {
                                                    handle.environmentHub.environments.first { environments ->
                                                        environments.none {
                                                            it.environmentId == daemonId && it.status == EnvironmentStatus.Online
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                        assertTrue(createdSessionId > 0)

                                        // 6. Business HTTP/SSE over HTTPS using same-origin Browser Cookie + matching Origin!
                                        withTestCookieBusiness(baseHttps, cookiePair, certFile) { ports ->
                                            val global = ports.global
                                            val id = io.github.stream29.kodex.agentstorage.cleanmodels.AgentId(createdSessionId)
                                            assertTrue(global.isRootAgent(id))
                                            assertTrue(global.deleteSession(id))
                                            assertFalse(global.isRootAgent(id))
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

                                        val revokedBearerApi = client.get("$baseHttps/api/settings/backend") {
                                            header(HttpHeaders.Authorization, "Bearer ${issued.plaintextToken}")
                                        }
                                        assertEquals(HttpStatusCode.Unauthorized, revokedBearerApi.status)

                                        val revokedCookieApi = client.get("$baseHttps/api/settings/backend") {
                                            header(HttpHeaders.Cookie, cookiePair)
                                            header(HttpHeaders.Origin, baseHttps)
                                        }
                                        assertEquals(HttpStatusCode.Unauthorized, revokedCookieApi.status)

                                        withTestBearerBusiness(baseHttps, issued.plaintextToken, certFile) { ports ->
                                            val failure = assertFailsWith<BusinessCallException> {
                                                ports.global.getSettings()
                                            }
                                            val reported = assertIs<BusinessCallFailure.Reported>(failure.failure)
                                            assertEquals(BusinessErrorCode.UNAUTHENTICATED, reported.error.code)
                                        }
                                        withTestCookieBusiness(baseHttps, cookiePair, certFile) { ports ->
                                            val failure = assertFailsWith<BusinessCallException> {
                                                ports.global.getSettings()
                                            }
                                            val reported = assertIs<BusinessCallFailure.Reported>(failure.failure)
                                            assertEquals(BusinessErrorCode.UNAUTHENTICATED, reported.error.code)
                                        }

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

                                        // 9. Active password-authenticated browser SSE stream fails on an out-of-band password reset.
                                        val adminStore = CloudAdminStore(database)
                                        val currentPassword = "end to end old admin password"
                                        val nextPassword = "end to end new admin password"
                                        assertTrue(adminStore.initialize("admin", AdminPasswordHash.hash(currentPassword.toCharArray())))
                                        val passwordResponse = client.post("$baseHttps/api/v1/auth/login/password") {
                                            contentType(ContentType.Application.Json)
                                            setBody(WireJson.encodeToString(PasswordLoginRequest("admin", currentPassword)))
                                        }
                                        assertEquals(HttpStatusCode.OK, passwordResponse.status)
                                        val passwordCookie = passwordResponse.headers.getAll(HttpHeaders.SetCookie)!!.single().substringBefore(';')
                                        withTestCookieBusiness(baseHttps, passwordCookie, certFile) { browserPorts ->
                                            withTestBearerBusiness(baseHttps, freshToken.plaintextToken, certFile) { bearerPorts ->
                                                val browserGlobal = browserPorts.global
                                                val bearerGlobal = bearerPorts.global
                                                assertTrue(browserGlobal.listDeviceTokens().isNotEmpty())
                                                val firstModelsSnapshot = CompletableDeferred<Unit>()
                                                val browserSseFailure = async {
                                                    try {
                                                        browserGlobal.getProviderCatalogsFlow().collect {
                                                            firstModelsSnapshot.complete(Unit)
                                                        }
                                                        null
                                                    } catch (failure: BusinessCallException) {
                                                        failure
                                                    }
                                                }
                                                withTimeout(3.seconds) { firstModelsSnapshot.await() }
                                                assertEquals(
                                                    AccessPasswordChangeResult.WrongPassword,
                                                    bearerGlobal.changeAccessPassword(ChangeAccessPassword("wrong old password", nextPassword)),
                                                )
                                                assertTrue(adminStore.resetPassword(AdminPasswordHash.hash(nextPassword.toCharArray())))
                                                val streamFailure = assertNotNull(withTimeout(5.seconds) { browserSseFailure.await() })
                                                val streamReported = assertIs<BusinessCallFailure.Reported>(streamFailure.failure)
                                                assertEquals(BusinessErrorCode.UNAUTHENTICATED, streamReported.error.code)
                                                val callFailure = assertFailsWith<BusinessCallException> {
                                                    browserGlobal.getSettings()
                                                }
                                                val callReported = assertIs<BusinessCallFailure.Reported>(callFailure.failure)
                                                assertEquals(BusinessErrorCode.UNAUTHENTICATED, callReported.error.code)
                                                assertEquals(
                                                    AccessPasswordChangeResult.Changed,
                                                    bearerGlobal.changeAccessPassword(ChangeAccessPassword(nextPassword, currentPassword)),
                                                )
                                                bearerGlobal.logoutAllBrowserSessions()
                                                assertTrue(bearerGlobal.listDeviceTokens().isNotEmpty())
                                            }
                                        }
                                    } finally {
                                        client.close()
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
            val schemaName = "cloud_proxy_${System.nanoTime()}"
            try {
                withIsolatedCloudSchema(env, schemaName) { database ->
                    val tokenStore = PostgresDeviceTokenStore(database)
                    val issued = tokenStore.createToken("proxy-test")
                    val oauthHub = CloudOAuthCallbackHub()
                    withBackendServicesWithPersistence(
                        home = Path(File(tempRoot, "home").absolutePath),
                        codexHome = Path(File(tempRoot, "codex").absolutePath),
                        agentsHome = Path(File(tempRoot, "agents").absolutePath),
                        createLoginClient = { E2eStubLoginClient },
                        turnStore = InMemoryTurnStore(),
                        createClient = {
                            mockOpenAiClient { listModels { OpenAiResult.Success(ModelsResponse(emptyList())) } }
                        },
                        openOAuthListener = { scope, target, candidates ->
                            oauthHub.openListener(scope, target, candidates)
                        },
                        createPersistence = { owner, deps, admission ->
                            createPostgresBackendPersistence(owner, database, deps, admission)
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
                                ),
                                database = database,
                                tokenStore = tokenStore,
                                services = services,
                                oauthCallbackHub = oauthHub,
                                checkRedisReady = { true },
                                checkTurnWakeupWorkerReady = { true },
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
                                        assertTrue(setCookie.contains("SameSite=Strict", ignoreCase = true))
                                    }

                                    // B. Untrusted proxy allowlist (10.99.0.0/16) -> loopback peer is UNTRUSTED, spoofed headers ignored!
                                    withCloudBackendServer(
                                        config = CloudBackendServerConfig(
                                            host = "127.0.0.1",
                                            port = 0,
                                            trustedProxies = listOf("10.99.0.0/16"),
                                        ),
                                        database = database,
                                        tokenStore = tokenStore,
                                        services = services,
                                        oauthCallbackHub = oauthHub,
                                        checkRedisReady = { true },
                                        checkTurnWakeupWorkerReady = { true },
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
                                    }
                                } finally {
                                    httpClient.close()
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
            val certFile = File(tempRoot, "server.crt")
            val keyFile = File(tempRoot, "server.key")
            generateLoopbackSelfSignedCert(certFile, keyFile)

            val schemaName = "cloud_oauth_${System.nanoTime()}"

            try {
                withIsolatedCloudSchema(env, schemaName) { database ->
                    val tokenStore = PostgresDeviceTokenStore(database)
                    val issued = tokenStore.createToken("oauth-test")
                    val oauthHub = CloudOAuthCallbackHub()
                    withBackendServicesWithPersistence(
                        home = Path(File(tempRoot, "home").absolutePath),
                        codexHome = Path(File(tempRoot, "codex").absolutePath),
                        agentsHome = Path(File(tempRoot, "agents").absolutePath),
                        createLoginClient = { E2eStubLoginClient },
                        turnStore = InMemoryTurnStore(),
                        createClient = {
                            mockOpenAiClient { listModels { OpenAiResult.Success(ModelsResponse(emptyList())) } }
                        },
                        openOAuthListener = { scope, target, candidates ->
                            oauthHub.openListener(scope, target, candidates)
                        },
                        createPersistence = { owner, deps, admission ->
                            createPostgresBackendPersistence(owner, database, deps, admission)
                        },
                    ) { services ->
                        withCloudBackendServer(
                            config = CloudBackendServerConfig(
                                host = "127.0.0.1",
                                port = 0,
                                tls = CloudTlsConfig(certFile.absolutePath, keyFile.absolutePath),
                            ),
                            database = database,
                            tokenStore = tokenStore,
                            services = services,
                            oauthCallbackHub = oauthHub,
                            checkRedisReady = { true },
                            checkTurnWakeupWorkerReady = { true },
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

                                        // 2. Deleted OAuth device-auth & environment REST stubs are no longer wired
                                        assertEquals(
                                            HttpStatusCode.NotFound,
                                            client.post("$baseHttps/api/v1/oauth/openai/probe") {
                                                header(HttpHeaders.Authorization, "Bearer ${issued.plaintextToken}")
                                            }.status,
                                        )
                                        assertEquals(
                                            HttpStatusCode.NotFound,
                                            client.get("$baseHttps/api/v1/environments") {
                                                header(HttpHeaders.Authorization, "Bearer ${issued.plaintextToken}")
                                            }.status,
                                        )
                                    } finally {
                                        client.close()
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
