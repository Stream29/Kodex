@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.openai.client.contract.OpenAiModelCatalogFetchResult
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.openai.ModelsResponse
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.rpc.models.AccessDeviceRole
import io.github.stream29.kodex.rpc.models.AccessPasswordChangeResult
import io.github.stream29.kodex.rpc.models.AgentSqlError
import io.github.stream29.kodex.rpc.models.ChangeAccessPassword
import io.github.stream29.kodex.rpc.models.CreateAccessDeviceToken
import io.github.stream29.kodex.rpc.models.OAuthTarget
import io.github.stream29.kodex.rpc.server.defaultBackendSettings
import io.github.stream29.kodex.rpc.server.withBackendServicesWithPersistence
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
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.security.MessageDigest
import java.util.HexFormat
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private val E2eJson = Json { ignoreUnknownKeys = true }

private data class CloudTlsE2eHarness(
    val lease: IsolatedCloudStorageLease,
    val tokenStore: PostgresDeviceTokenStore,
    val oauthHub: CloudOAuthCallbackHub,
    val handle: CloudBackendHandle,
    val certFile: File,
    val client: HttpClient,
) {
    val baseHttps: String get() = "https://127.0.0.1:${handle.boundPort}"
    val baseWss: String get() = "wss://127.0.0.1:${handle.boundPort}"
}

private suspend fun withCloudTlsE2eServer(
    adminPool: CloudPostgresAdminPool,
    sharedRedis: CloudSharedRedisFixture,
    prefix: String,
    enableReadOnlyPool: Boolean = false,
    authReverifyIntervalMs: Long = 30_000L,
    block: suspend (CloudTlsE2eHarness) -> Unit,
) {
    withIsolatedCloudStorage(
        adminPool = adminPool,
        sharedRedis = sharedRedis,
        prefix = prefix,
        enableReadOnlyPool = enableReadOnlyPool,
    ) { lease ->
        val cert = createLoopbackTlsCert(lease.tempDir)
        val tokenStore = PostgresDeviceTokenStore(lease.database)
        val oauthHub = CloudOAuthCallbackHub()
        val environmentBridge = CloudEnvironmentRuntimeBridge(dispatcher = lease.database.ioDispatcher)
        withBackendServicesWithPersistence(
            home = Path(File(lease.tempDir, "home").absolutePath),
            codexHome = Path(File(lease.tempDir, "codex").absolutePath),
            agentsHome = Path(File(lease.tempDir, "agents").absolutePath),
            defaults = defaultBackendSettings().copy(
                sessionTitle = SessionTitleSettings(),
                newSession = KodexNewSessionSettings(
                    providerConfig = AgentProviderSelection.Responses(model = OpenAiModelId("test-model")),
                ),
            ),
            providerRepository = cloudTestProviderRepository(),
            createLoginClient = { StubOpenAiLoginClient },
            turnStore = InMemoryTurnStore(),
            createClient = {
                mockOpenAiClient {
                    fetchModelCatalog { OpenAiModelCatalogFetchResult.Success(ModelsResponse(emptyList())) }
                }
            },
            openOAuthListener = { scope, target, candidates ->
                oauthHub.openListener(scope, target, candidates)
            },
            createPersistence = { owner, deps, admission ->
                createPostgresBackendPersistence(
                    owner = owner,
                    database = lease.database,
                    dependencies = deps,
                    checkAdmission = admission,
                    environmentBridge = environmentBridge,
                )
            },
        ) { services ->
            val serverConfig = lease.namespaces.serverConfig(
                tls = cert.tlsConfig,
                authReverifyIntervalMs = authReverifyIntervalMs,
            )
            withCloudBackendServer(
                protocolVersion = TestBusinessProtocolVersion,
                config = serverConfig,
                database = lease.database,
                tokenStore = tokenStore,
                services = services,
                oauthCallbackHub = oauthHub,
                checkRedisReady = { lease.redis.ping() },
                checkTurnWakeupWorkerReady = { true },
                environmentBridge = environmentBridge,
                sharedRedis = lease.redis,
            ) { handle ->
                assertTrue(handle.isTls)
                val client = newTrustingHttpsClient(cert.certFile)
                try {
                    block(
                        CloudTlsE2eHarness(
                            lease = lease,
                            tokenStore = tokenStore,
                            oauthHub = oauthHub,
                            handle = handle,
                            certFile = cert.certFile,
                            client = client,
                        ),
                    )
                } finally {
                    client.close()
                }
            }
        }
    }
}

val cloudBackendEndToEndTest by testSuite(compartment = { CloudStorageConcurrentCompartment }) {
    val adminPool = testFixture { openCloudPostgresAdminPool() } closeWith { closeAsync() }
    val sharedRedis = testFixture { openCloudSharedRedis() } closeWith { closeAsync() }

    // This is the sole leaf matching `*serves pre-compressed Wasm*` so staticWebStorageTest stays focused on Wasm/static hosting.
    test("Direct TLS HTTPS serves pre-compressed Wasm, ETag/304, br/gzip, and health/readiness probes") {
        withTimeout(60.seconds) {
            withCloudTlsE2eServer(
                adminPool = adminPool(),
                sharedRedis = sharedRedis(),
                prefix = "cloud_wasm",
                enableReadOnlyPool = false,
            ) { harness ->
                val client = harness.client
                val baseHttps = harness.baseHttps

                val health = client.get("$baseHttps/healthz")
                assertEquals(HttpStatusCode.OK, health.status)
                assertEquals("no-store", health.headers[HttpHeaders.CacheControl])
                val healthJson = E2eJson.parseToJsonElement(health.bodyAsText()).jsonObject
                assertEquals("ok", healthJson["status"]?.jsonPrimitive?.content)
                assertEquals(TestBusinessProtocolVersion, healthJson["business_protocol"]?.jsonPrimitive?.content)

                val ready = client.get("$baseHttps/readyz")
                assertEquals(HttpStatusCode.OK, ready.status)
                assertEquals("no-store", ready.headers[HttpHeaders.CacheControl])
                val readyJson = E2eJson.parseToJsonElement(ready.bodyAsText()).jsonObject
                assertEquals("ready", readyJson["status"]?.jsonPrimitive?.content)
                assertTrue(readyJson["postgres"]?.jsonPrimitive?.boolean == true)
                assertTrue(readyJson["redis"]?.jsonPrimitive?.boolean == true)
                assertTrue(readyJson["turn_wakeup_worker"]?.jsonPrimitive?.boolean == true)

                val manifestResp = client.get("$baseHttps/asset-manifest.json")
                assertEquals(HttpStatusCode.OK, manifestResp.status)
                assertEquals("no-cache", manifestResp.headers[HttpHeaders.CacheControl])
                assertEquals("Accept-Encoding", manifestResp.headers[HttpHeaders.Vary])
                assertNull(manifestResp.headers[HttpHeaders.LastModified])
                val manifest = E2eJson.decodeFromString<CloudWebAssetManifest>(manifestResp.bodyAsText())
                assertTrue(manifest.release.matches(Regex("^[0-9a-f]{64}$")))

                // GET /api/v1/auth/session must expose X-Kodex-Web-Release on both unauthenticated and authenticated 200 responses.
                val unauthSession = client.get("$baseHttps/api/v1/auth/session")
                assertEquals(HttpStatusCode.OK, unauthSession.status)
                assertEquals("no-store", unauthSession.headers[HttpHeaders.CacheControl])
                assertEquals(manifest.release, unauthSession.headers[KodexWebReleaseHeader])
                assertFalse(
                    E2eJson.parseToJsonElement(unauthSession.bodyAsText())
                        .jsonObject["authenticated"]!!.jsonPrimitive.boolean,
                )

                val staticSessionToken = harness.tokenStore.createToken(label = "static-e2e")
                val staticLogin = client.post("$baseHttps/api/v1/auth/login") {
                    contentType(ContentType.Application.Json)
                    setBody(buildJsonObject { put("token", staticSessionToken.plaintextToken) }.toString())
                }
                assertEquals(HttpStatusCode.OK, staticLogin.status)
                val staticCookie = assertNotNull(staticLogin.headers.getAll(HttpHeaders.SetCookie)?.singleOrNull())
                    .substringBefore(';')

                val authSession = client.get("$baseHttps/api/v1/auth/session") {
                    header(HttpHeaders.Cookie, staticCookie)
                }
                assertEquals(HttpStatusCode.OK, authSession.status)
                assertEquals("no-store", authSession.headers[HttpHeaders.CacheControl])
                assertEquals(manifest.release, authSession.headers[KodexWebReleaseHeader])
                val authSessionJson = E2eJson.parseToJsonElement(authSession.bodyAsText()).jsonObject
                assertTrue(authSessionJson["authenticated"]!!.jsonPrimitive.boolean)
                assertEquals("static-e2e", authSessionJson["token_label"]!!.jsonPrimitive.content)

                val indexResp = client.get("$baseHttps/")
                assertEquals(HttpStatusCode.OK, indexResp.status)
                assertEquals("no-cache", indexResp.headers[HttpHeaders.CacheControl])
                assertEquals("Accept-Encoding", indexResp.headers[HttpHeaders.Vary])
                assertEquals("strict-origin", indexResp.headers["Referrer-Policy"])
                assertEquals("nosniff", indexResp.headers["X-Content-Type-Options"])
                assertNull(indexResp.headers[HttpHeaders.LastModified])
                assertNull(indexResp.headers[HttpHeaders.ContentEncoding])
                val etag = indexResp.headers[HttpHeaders.ETag]
                assertNotNull(etag, "Expected ETag header on GET /")
                val indexBytes = indexResp.bodyAsBytes()
                assertEquals("\"${e2eSha256Hex(indexBytes)}\"", etag)
                assertTrue(indexBytes.toString(Charsets.UTF_8).contains("kodex-web.js"))

                val notModified = client.get("$baseHttps/") {
                    header(HttpHeaders.IfNoneMatch, etag)
                }
                assertEquals(HttpStatusCode.NotModified, notModified.status)
                assertEquals(etag, notModified.headers[HttpHeaders.ETag])
                assertEquals("no-cache", notModified.headers[HttpHeaders.CacheControl])
                assertEquals("Accept-Encoding", notModified.headers[HttpHeaders.Vary])
                assertEquals("strict-origin", notModified.headers["Referrer-Policy"])
                assertTrue(notModified.bodyAsBytes().isEmpty())

                // If-Modified-Since alone never produces 304.
                val imsOnly = client.get("$baseHttps/") {
                    header(HttpHeaders.IfModifiedSince, "Wed, 01 Jan 2099 00:00:00 GMT")
                }
                assertEquals(HttpStatusCode.OK, imsOnly.status)

                // Entry navigations with query parameters return no-store and bypass 304.
                for (queryEntryUrl in listOf("$baseHttps/?device=ABCD-EFGH", "$baseHttps/?kodex-recover=1")) {
                    val queryEntry = client.get(queryEntryUrl) { header(HttpHeaders.IfNoneMatch, etag) }
                    assertEquals(HttpStatusCode.OK, queryEntry.status)
                    assertEquals("no-store", queryEntry.headers[HttpHeaders.CacheControl])
                    assertEquals("strict-origin", queryEntry.headers["Referrer-Policy"])
                }

                val jsHead = client.head("$baseHttps/kodex-web.js") {
                    header(HttpHeaders.AcceptEncoding, "br")
                }
                assertEquals(HttpStatusCode.OK, jsHead.status)
                assertEquals("no-cache", jsHead.headers[HttpHeaders.CacheControl])
                assertEquals("Accept-Encoding", jsHead.headers[HttpHeaders.Vary])
                assertEquals("br", jsHead.headers[HttpHeaders.ContentEncoding])
                assertNull(jsHead.headers[HttpHeaders.LastModified])
                val jsEtag = assertNotNull(jsHead.headers[HttpHeaders.ETag])
                assertTrue(jsHead.bodyAsBytes().isEmpty())

                // Stale ETag + synthetic JAR epoch If-Modified-Since must serve 200, never 304.
                val staleReload = client.get("$baseHttps/kodex-web.js?v=0.10.1") {
                    header(HttpHeaders.AcceptEncoding, "br")
                    header(HttpHeaders.IfNoneMatch, "\"stale-etag\"")
                    header(HttpHeaders.IfModifiedSince, "Thu, 31 Jan 1980 16:00:00 GMT")
                }
                assertEquals(HttpStatusCode.OK, staleReload.status)
                assertEquals("no-cache", staleReload.headers[HttpHeaders.CacheControl])
                assertEquals(jsEtag, staleReload.headers[HttpHeaders.ETag])

                val jsNotModified = client.get("$baseHttps/kodex-web.js?v=0.10.1") {
                    header(HttpHeaders.AcceptEncoding, "br")
                    header(HttpHeaders.IfNoneMatch, jsEtag)
                    header(HttpHeaders.IfModifiedSince, "Thu, 31 Jan 1980 16:00:00 GMT")
                }
                assertEquals(HttpStatusCode.NotModified, jsNotModified.status)
                assertEquals("no-cache", jsNotModified.headers[HttpHeaders.CacheControl])
                assertEquals("Accept-Encoding", jsNotModified.headers[HttpHeaders.Vary])
                assertEquals(jsEtag, jsNotModified.headers[HttpHeaders.ETag])

                // Exact ?h= serves immutable with representation-specific strong ETag; bad ?h= returns 404 no-store.
                val appScriptAsset = manifest.model.assets.single { it.role == "app-script" }
                val jsImmBr = client.get("$baseHttps/${appScriptAsset.url}") {
                    header(HttpHeaders.AcceptEncoding, "br")
                }
                assertEquals(HttpStatusCode.OK, jsImmBr.status)
                assertEquals("public, max-age=31536000, immutable", jsImmBr.headers[HttpHeaders.CacheControl])
                assertEquals("Accept-Encoding", jsImmBr.headers[HttpHeaders.Vary])
                assertEquals("br", jsImmBr.headers[HttpHeaders.ContentEncoding])
                assertEquals(jsEtag, jsImmBr.headers[HttpHeaders.ETag])
                assertNotEquals("\"${appScriptAsset.sha256}\"", jsEtag)

                // Cross-encoding If-None-Match does not false-hit 304.
                val jsCrossEncoding = client.get("$baseHttps/${appScriptAsset.url}") {
                    header(HttpHeaders.AcceptEncoding, "gzip")
                    header(HttpHeaders.IfNoneMatch, jsEtag)
                }
                assertEquals(HttpStatusCode.OK, jsCrossEncoding.status)
                assertEquals("gzip", jsCrossEncoding.headers[HttpHeaders.ContentEncoding])
                assertNotEquals(jsEtag, jsCrossEncoding.headers[HttpHeaders.ETag])

                for (badHashUrl in listOf(
                    "$baseHttps/kodex-web.js?h=${"0".repeat(64)}",
                    "$baseHttps/kodex-web.js?h=",
                    "$baseHttps/kodex-web.js?h=${appScriptAsset.sha256}&v=1",
                    "$baseHttps/kodex-web.js?h=${appScriptAsset.sha256}&h=${appScriptAsset.sha256}",
                )) {
                    val badHashResp = client.get(badHashUrl)
                    assertEquals(HttpStatusCode.NotFound, badHashResp.status)
                    assertEquals("no-store", badHashResp.headers[HttpHeaders.CacheControl])
                }

                // RFC 9110 Accept-Encoding negotiation over TLS Jetty.
                val blankAe = client.get("$baseHttps/kodex-web.js") { header(HttpHeaders.AcceptEncoding, "") }
                assertEquals(HttpStatusCode.OK, blankAe.status)
                assertNull(blankAe.headers[HttpHeaders.ContentEncoding])
                assertEquals("\"${appScriptAsset.sha256}\"", blankAe.headers[HttpHeaders.ETag])

                val explicitOverStarZero = client.get("$baseHttps/kodex-web.js") {
                    header(HttpHeaders.AcceptEncoding, "gzip;q=1, *;q=0")
                }
                assertEquals(HttpStatusCode.OK, explicitOverStarZero.status)
                assertEquals("gzip", explicitOverStarZero.headers[HttpHeaders.ContentEncoding])

                val identityOverStarZero = client.get("$baseHttps/kodex-web.js") {
                    header(HttpHeaders.AcceptEncoding, "identity;q=1, *;q=0")
                }
                assertEquals(HttpStatusCode.OK, identityOverStarZero.status)
                assertNull(identityOverStarZero.headers[HttpHeaders.ContentEncoding])

                val qWeightedGzip = client.get("$baseHttps/kodex-web.js") {
                    header(HttpHeaders.AcceptEncoding, "gzip;q=1.0, br;q=0.5")
                }
                assertEquals(HttpStatusCode.OK, qWeightedGzip.status)
                assertEquals("gzip", qWeightedGzip.headers[HttpHeaders.ContentEncoding])

                val rejectedAll = client.get("$baseHttps/kodex-web.js") {
                    header(HttpHeaders.AcceptEncoding, "*;q=0")
                }
                assertEquals(HttpStatusCode.NotAcceptable, rejectedAll.status)
                assertEquals("no-store", rejectedAll.headers[HttpHeaders.CacheControl])
                assertEquals("Accept-Encoding", rejectedAll.headers[HttpHeaders.Vary])

                // Missing hashed Wasm assets and unmatched /api/* must return 404 no-store, never SPA text/html fallback.
                val missingWasm = client.get("$baseHttps/0f9f792f1e04f50557d7.wasm")
                assertEquals(HttpStatusCode.NotFound, missingWasm.status)
                assertEquals("no-store", missingWasm.headers[HttpHeaders.CacheControl])

                val missingApi = client.get("$baseHttps/api/not-a-real-route")
                assertEquals(HttpStatusCode.NotFound, missingApi.status)
                assertEquals("no-store", missingApi.headers[HttpHeaders.CacheControl])

                val swResp = client.get("$baseHttps/sw.js")
                assertEquals(HttpStatusCode.OK, swResp.status)
                assertEquals("text/javascript", swResp.headers[HttpHeaders.ContentType]?.substringBefore(';'))
                assertEquals("no-cache", swResp.headers[HttpHeaders.CacheControl])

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
                assertEquals("public, max-age=31536000, immutable", wasmBr.headers[HttpHeaders.CacheControl])
                assertEquals("Accept-Encoding", wasmBr.headers[HttpHeaders.Vary])
                assertTrue(wasmBr.bodyAsBytes().isNotEmpty())

                val wasmWithQuery = client.get("$baseHttps/$wasmAssetName?v=1")
                assertEquals(HttpStatusCode.NotFound, wasmWithQuery.status)
                assertEquals("no-store", wasmWithQuery.headers[HttpHeaders.CacheControl])

                val wasmGz = client.get("$baseHttps/$wasmAssetName") {
                    header(HttpHeaders.AcceptEncoding, "gzip")
                }
                assertEquals(HttpStatusCode.OK, wasmGz.status)
                assertEquals("application/wasm", wasmGz.headers[HttpHeaders.ContentType]?.substringBefore(';'))
                assertEquals("gzip", wasmGz.headers[HttpHeaders.ContentEncoding])
                assertEquals("public, max-age=31536000, immutable", wasmGz.headers[HttpHeaders.CacheControl])
                assertTrue(wasmGz.bodyAsBytes().isNotEmpty())

                val sqliteWasmAsset = manifest.model.assets.single { it.role == "sqlite-wasm" }
                val sqliteResp = client.get("$baseHttps/${sqliteWasmAsset.path}") {
                    header(HttpHeaders.AcceptEncoding, "br")
                }
                assertEquals(HttpStatusCode.OK, sqliteResp.status)
                assertEquals("application/wasm", sqliteResp.headers[HttpHeaders.ContentType]?.substringBefore(';'))
                assertEquals("public, max-age=31536000, immutable", sqliteResp.headers[HttpHeaders.CacheControl])
                val sqliteWithQuery = client.get("$baseHttps/${sqliteWasmAsset.path}?h=${sqliteWasmAsset.sha256}")
                assertEquals(HttpStatusCode.NotFound, sqliteWithQuery.status)
                assertEquals("no-store", sqliteWithQuery.headers[HttpHeaders.CacheControl])
            }
        }
    }

    test("Direct TLS HTTPS/WSS enforces cookie auth, /rpc/v1 426, Origin gate, Bearer/Cookie business with PG kodex_sql_ro, revocation, and logout") {
        withTimeout(90.seconds) {
            withCloudTlsE2eServer(
                adminPool = adminPool(),
                sharedRedis = sharedRedis(),
                prefix = "cloud_tls",
                enableReadOnlyPool = true,
            ) { harness ->
                val client = harness.client
                val baseHttps = harness.baseHttps
                val baseWss = harness.baseWss
                val tokenStore = harness.tokenStore
                val certFile = harness.certFile
                val handle = harness.handle
                val daemonCwd = "/fixture/tls-workspace"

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
                assertEquals(TestBusinessProtocolVersion, loginBody["business_protocol"]!!.jsonPrimitive.content)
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

                // Retired /rpc/v1 returns 426 Upgrade Required; HTTP /api/* enforces auth (401) and origin (403)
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

                // Business HTTP/SSE over HTTPS using Bearer Token + PG kodex_sql_ro queryAgentSql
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

                        val catalog = global.listTaskSessions().entries
                        assertTrue(catalog.any { it.rootAgentId == sessionId })
                        assertTrue(ports.turns.getHead(sessionId).headIndex >= 0)

                        // Real PG kodex_sql_ro query over Business HTTP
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

                // Business HTTP/SSE over HTTPS using same-origin Browser Cookie + matching Origin
                withTestCookieBusiness(baseHttps, cookiePair, certFile) { ports ->
                    val global = ports.global
                    val id = AgentId(createdSessionId)
                    assertTrue(global.isRootAgent(id))
                    assertTrue(global.deleteSession(id))
                    assertFalse(global.isRootAgent(id))
                }

                // Revoking device token immediately invalidates BOTH Bearer token AND browser cookie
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

                // Logout revokes browser session and clears cookie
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
            }
        }
    }

    test("Direct TLS HTTPS terminates active password-authenticated browser SSE stream on out-of-band password reset") {
        withTimeout(60.seconds) {
            withCloudTlsE2eServer(
                adminPool = adminPool(),
                sharedRedis = sharedRedis(),
                prefix = "cloud_pwd_sse",
                enableReadOnlyPool = false,
            ) { harness ->
                val client = harness.client
                val baseHttps = harness.baseHttps
                val certFile = harness.certFile
                val freshToken = harness.tokenStore.createToken("e2e-pwd-reset")
                val adminStore = CloudAdminStore(harness.lease.database)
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
            }
        }
    }

    test("Reverse proxy mode honors trusted X-Forwarded headers and ignores spoofed headers from untrusted peers") {
        withTimeout(60.seconds) {
            withIsolatedCloudStorage(
                adminPool = adminPool(),
                sharedRedis = sharedRedis(),
                prefix = "cloud_proxy",
                enableReadOnlyPool = false,
            ) { lease ->
                val tokenStore = PostgresDeviceTokenStore(lease.database)
                val issued = tokenStore.createToken("proxy-test")
                val oauthHub = CloudOAuthCallbackHub()
                withBackendServicesWithPersistence(
                    home = Path(File(lease.tempDir, "home").absolutePath),
                    codexHome = Path(File(lease.tempDir, "codex").absolutePath),
                    agentsHome = Path(File(lease.tempDir, "agents").absolutePath),
                    createLoginClient = { StubOpenAiLoginClient },
                    turnStore = InMemoryTurnStore(),
                    createClient = {
                        mockOpenAiClient { fetchModelCatalog { OpenAiModelCatalogFetchResult.Success(ModelsResponse(emptyList())) } }
                    },
                    openOAuthListener = { scope, target, candidates ->
                        oauthHub.openListener(scope, target, candidates)
                    },
                    createPersistence = { owner, deps, admission ->
                        createPostgresBackendPersistence(owner, lease.database, deps, admission)
                    },
                ) { services ->
                    val httpClient = HttpClient(CIO) { install(WebSockets) }
                    try {
                        // A. Trusted loopback proxy (127.0.0.1/32)
                        withCloudBackendServer(
                            protocolVersion = TestBusinessProtocolVersion,
                            config = lease.namespaces.serverConfig(trustedProxies = listOf("127.0.0.1/32")),
                            database = lease.database,
                            tokenStore = tokenStore,
                            services = services,
                            oauthCallbackHub = oauthHub,
                            checkRedisReady = { lease.redis.ping() },
                            checkTurnWakeupWorkerReady = { true },
                            sharedRedis = lease.redis,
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
                            protocolVersion = TestBusinessProtocolVersion,
                            config = lease.namespaces.serverConfig(trustedProxies = listOf("10.99.0.0/16")),
                            database = lease.database,
                            tokenStore = tokenStore,
                            services = services,
                            oauthCallbackHub = oauthHub,
                            checkRedisReady = { lease.redis.ping() },
                            checkTurnWakeupWorkerReady = { true },
                            sharedRedis = lease.redis,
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
        }
    }

    test("Cloud OAuth endpoints deliver MCP HTTPS callback atomically and serve OpenAI probe + device code flow over HTTPS") {
        withTimeout(60.seconds) {
            withCloudTlsE2eServer(
                adminPool = adminPool(),
                sharedRedis = sharedRedis(),
                prefix = "cloud_oauth",
                enableReadOnlyPool = false,
            ) { harness ->
                val baseHttps = harness.baseHttps
                val client = harness.client
                val issued = harness.tokenStore.createToken("oauth-test")

                // 1. MCP HTTPS callback delivered atomically to armed listener
                val listener = harness.oauthHub.openListener(
                    scope = this,
                    target = OAuthTarget.Mcp("github"),
                    candidates = harness.oauthHub.candidateRedirectUris(baseHttps, OAuthTarget.Mcp("github")),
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
            }
        }
    }
}

private fun e2eSha256Hex(bytes: ByteArray): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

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
