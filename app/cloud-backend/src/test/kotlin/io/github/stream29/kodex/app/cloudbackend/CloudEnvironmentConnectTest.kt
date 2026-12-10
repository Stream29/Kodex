@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.disable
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
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentCliDownloadPrefix
import io.github.stream29.kodex.env.protocol.EnvironmentCliManifest
import io.github.stream29.kodex.env.protocol.EnvironmentCliManifestPath
import io.github.stream29.kodex.env.protocol.EnvironmentConnectUnixScriptPath
import io.github.stream29.kodex.env.protocol.EnvironmentConnectWindowsScriptPath
import io.github.stream29.kodex.env.protocol.EnvironmentEnrollmentRedeemPath
import io.github.stream29.kodex.env.protocol.EnvironmentEnrollmentRedeemRequest
import io.github.stream29.kodex.env.protocol.EnvironmentEnrollmentRedeemResponse
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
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
import io.github.stream29.kodex.rpc.client.http.OAuthAttemptBusiness
import io.github.stream29.kodex.rpc.client.http.httpGlobalBusiness
import io.github.stream29.kodex.rpc.client.http.withBearerBusinessHttpClient
import io.github.stream29.kodex.rpc.models.AttemptRef
import io.github.stream29.kodex.rpc.models.EnvironmentConnectRequest
import io.github.stream29.kodex.rpc.models.OAuthTarget
import io.github.stream29.kodex.rpc.server.defaultBackendSettings
import io.github.stream29.kodex.rpc.server.withBackendServicesWithPersistence
import io.github.stream29.kodex.utils.redis.RedisConnectionConfig
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.WebSockets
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
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import kotlinx.serialization.json.Json
import java.io.File
import java.net.URLClassLoader
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.GZIPOutputStream
import kotlin.test.assertContentEquals
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private val ConnectTestJson = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = true }

val cloudEnvironmentConnectAssetsTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("serves connect scripts, allowlisted local CLI archives, synthesized checksums, and rejects invalid/missing assets") {
        val tempRoot = Files.createTempDirectory("kodex-cli-assets-test-").toFile()
        try {
            val archiveBytes = "fake-kodex-tar-gz".encodeToByteArray()
            val archiveFile = File(tempRoot, "kodex-0.9.1-linux-x64.tar.gz")
            archiveFile.writeBytes(archiveBytes)
            val expectedSha = MessageDigest.getInstance("SHA-256")
                .digest(archiveBytes)
                .joinToString("") { "%02x".format(it) }

            val config = CloudBackendServerConfig(
                publicBaseUrl = "https://kodex.example/base",
                cliAssetsDir = tempRoot.absolutePath,
                insecureHttp = true,
            )
            val proxies = TrustedProxyAllowlist(emptyList())
            val cliAssets = CloudCliAssetService(cliAssetsDir = tempRoot, releaseBaseUrl = null, version = "0.9.1")
            testApplication {
                application {
                    installCloudJsonAndStatusPages()
                    routing {
                        installCloudEnvironmentConnectRoutes(config, proxies, null, cliAssets)
                    }
                }
                val http = createClient { followRedirects = false }
                val sh = http.get(EnvironmentConnectUnixScriptPath)
                assertEquals(HttpStatusCode.OK, sh.status)
                assertEquals("no-store", sh.headers[HttpHeaders.CacheControl])
                val shBody = sh.bodyAsText()
                assertContains(shBody, "https://kodex.example/base")
                assertContains(shBody, "daemon enroll")
                assertContains(shBody, "chmod 0755 \"\$BIN_TMP\"")
                assertContains(shBody, "\"\$HOME/.local/bin/kodex\" daemon enroll --backend-url \"\$BACKEND_URL\" --token \"\$TOKEN\" --kodex-bin \"\$HOME/.local/bin/kodex\"")

                val ps1 = http.get(EnvironmentConnectWindowsScriptPath)
                assertEquals(HttpStatusCode.OK, ps1.status)
                assertEquals("no-store", ps1.headers[HttpHeaders.CacheControl])
                val ps1Body = ps1.bodyAsText()
                assertContains(ps1Body, "https://kodex.example/base")
                assertContains(ps1Body, "\"daemon\", \"enroll\"")
                assertContains(ps1Body, """Join-Path ${'$'}env:LOCALAPPDATA "kodex\bin"""")
                assertContains(ps1Body, """"--backend-url", ${'$'}BackendUrl, "--token", ${'$'}Token, "--kodex-bin", ${'$'}exeDst""")
                assertContains(ps1Body, "& \$exeDst @args")
                assertContains(ps1Body, "exit \$LASTEXITCODE")

                val dl = http.get("$EnvironmentCliDownloadPrefix/kodex-linux-x64.tar.gz")
                assertEquals(HttpStatusCode.OK, dl.status)
                assertEquals(archiveBytes.decodeToString(), dl.bodyAsBytes().decodeToString())

                val sums = http.get("$EnvironmentCliDownloadPrefix/kodex-0.9.1-SHA256SUMS.txt")
                assertEquals(HttpStatusCode.OK, sums.status)
                assertContains(sums.bodyAsText(), "$expectedSha  kodex-0.9.1-linux-x64.tar.gz")

                val bad = http.get("$EnvironmentCliDownloadPrefix/evil-script.sh")
                assertEquals(HttpStatusCode.BadRequest, bad.status)

                val missing = http.get("$EnvironmentCliDownloadPrefix/kodex-macos-arm64.tar.gz")
                assertEquals(HttpStatusCode.NotFound, missing.status)
            }
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    test("publishes a content-tagged local manifest and negotiates gzip and identity core bytes") {
        val dir = Files.createTempDirectory("kodex-cli-manifest-").toFile()
        try {
            val raw = "raw core binary".encodeToByteArray()
            val archive = File(dir, "kodex-0.9.1-linux-x64.tar.gz").apply { writeText("launcher archive") }
            val core = "kodex-core-0.9.1-linux-x64"
            val gz = File(dir, "$core.gz")
            fun stageGzip(bytes: ByteArray) = GZIPOutputStream(gz.outputStream()).use { it.write(bytes) }
            stageGzip(raw)
            val win = "kodex-core-0.9.1-windows-x64.exe"
            File(dir, win).writeBytes(raw)
            File(dir, "kodex-0.9.1-windows-x64.zip").writeText("launcher zip")
            val config = CloudBackendServerConfig(insecureHttp = true, cliAssetsDir = dir.path)
            testApplication {
                application {
                    installCloudJsonAndStatusPages()
                    installCloudCallObservabilityAndCompression()
                    routing {
                        installCloudEnvironmentConnectRoutes(
                            config, TrustedProxyAllowlist(emptyList()), null,
                            CloudCliAssetService(config.cliAssetsDir?.let(::File), null, version = "0.9.1"),
                        )
                    }
                }
                val manifest = client.get(EnvironmentCliManifestPath)
                assertEquals(HttpStatusCode.OK, manifest.status)
                assertEquals("no-cache", manifest.headers[HttpHeaders.CacheControl])
                assertEquals("application/json; charset=utf-8", manifest.headers[HttpHeaders.ContentType])
                val body = manifest.bodyAsBytes()
                val tag = "\"${testAssetSha256(body)}\""
                assertEquals(tag, manifest.headers[HttpHeaders.ETag])
                val decoded = Json.decodeFromString<EnvironmentCliManifest>(body.decodeToString())
                assertEquals(1, decoded.schemaVersion)
                assertEquals("0.9.1", decoded.version)
                assertEquals(BackendBusinessProtocol, decoded.businessProtocol)
                assertEquals(setOf("linux-x64", "windows-x64"), decoded.targets.keys)
                val linux = decoded.targets.getValue("linux-x64")
                assertEquals("$EnvironmentCliDownloadPrefix/$core", linux.core.path)
                assertEquals(testAssetSha256(raw), linux.core.sha256)
                assertEquals(raw.size.toLong(), linux.core.size)
                assertTrue(linux.core.gzipAvailable)
                assertEquals("$EnvironmentCliDownloadPrefix/${archive.name}", linux.launcher.path)
                assertEquals(testAssetSha256(archive.readBytes()), linux.launcher.sha256)
                assertFalse(decoded.targets.getValue("windows-x64").core.gzipAvailable)
                val notModified = client.get(EnvironmentCliManifestPath) {
                    header(HttpHeaders.IfNoneMatch, "\"other\", W/$tag")
                }
                assertEquals(HttpStatusCode.NotModified, notModified.status)
                assertEquals(tag, notModified.headers[HttpHeaders.ETag])
                assertEquals("no-cache", notModified.headers[HttpHeaders.CacheControl])
                assertTrue(notModified.bodyAsBytes().isEmpty())
                assertEquals(HttpStatusCode.MethodNotAllowed, client.post(EnvironmentCliManifestPath).status)

                val compressed = client.get(linux.core.path) { header(HttpHeaders.AcceptEncoding, "gzip") }
                assertEquals(HttpStatusCode.OK, compressed.status)
                assertEquals("gzip", compressed.headers[HttpHeaders.ContentEncoding])
                assertEquals(HttpHeaders.AcceptEncoding, compressed.headers[HttpHeaders.Vary])
                assertContentEquals(gz.readBytes(), compressed.bodyAsBytes())
                for (encoding in listOf(null, "br, gzip;q=0, *;q=1")) {
                    val identity = client.get(linux.core.path) {
                        encoding?.let { header(HttpHeaders.AcceptEncoding, it) }
                    }
                    assertEquals(HttpStatusCode.OK, identity.status)
                    assertNull(identity.headers[HttpHeaders.ContentEncoding])
                    assertContentEquals(raw, identity.bodyAsBytes())
                }
                val rawOnly = client.get("$EnvironmentCliDownloadPrefix/$win") { header(HttpHeaders.AcceptEncoding, "gzip") }
                assertEquals(HttpStatusCode.OK, rawOnly.status)
                assertNull(rawOnly.headers[HttpHeaders.ContentEncoding])
                assertContentEquals(raw, rawOnly.bodyAsBytes())
                assertEquals(HttpStatusCode.NotFound, client.get("$EnvironmentCliDownloadPrefix/kodex-core-0.9.1-linux-arm64").status)

                stageGzip("a freshly staged core".encodeToByteArray())
                val updated = client.get(EnvironmentCliManifestPath) { header(HttpHeaders.IfNoneMatch, tag) }
                assertEquals(HttpStatusCode.OK, updated.status)
                assertTrue(tag != updated.headers[HttpHeaders.ETag])
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    test("a development backend with no CLI assets returns 404 for the manifest") {
        testApplication {
            application {
                installCloudJsonAndStatusPages()
                routing {
                    installCloudEnvironmentConnectRoutes(
                        CloudBackendServerConfig(insecureHttp = true), TrustedProxyAllowlist(emptyList()), null,
                        CloudCliAssetService(null, null),
                    )
                }
            }
            assertEquals(HttpStatusCode.NotFound, client.get(EnvironmentCliManifestPath).status)
        }
    }

    test("a core-only override keeps the embedded launcher and other targets in the manifest") {
        val root = Files.createTempDirectory("kodex-cli-overlay-").toFile()
        try {
            val version = "0.9.1"
            val static = root.resolve("static/cli").apply { mkdirs() }
            val mac = "kodex-core-$version-macos-arm64"
            val launcher = "kodex-$version-macos-arm64.tar.gz"
            for (name in listOf(mac, launcher, "kodex-core-$version-windows-x64.exe", "kodex-$version-windows-x64.zip")) {
                static.resolve(name).writeText("embedded $name")
            }
            val original = assertNotNull(CloudCliAssetService(static, null, version).resolveManifest())
            static.resolve("manifest.json").writeBytes(original.bytes)
            val local = root.resolve("local").apply { mkdir() }
            val newCore = "new macOS executable".encodeToByteArray()
            val override = local.resolve("$mac.gz")
            GZIPOutputStream(override.outputStream()).use { it.write(newCore) }
            URLClassLoader(arrayOf(root.toURI().toURL()), null).use { assets ->
                val service = CloudCliAssetService(local, null, version, assetClassLoader = assets)
                val updated = assertNotNull(service.resolveManifest())
                val before = Json.decodeFromString<EnvironmentCliManifest>(original.bytes.decodeToString())
                val after = Json.decodeFromString<EnvironmentCliManifest>(updated.bytes.decodeToString())
                assertTrue(original.etag != updated.etag)
                assertEquals(before.targets.keys, after.targets.keys)
                assertEquals(before.targets.getValue("windows-x64"), after.targets.getValue("windows-x64"))
                val target = after.targets.getValue("macos-arm64")
                assertEquals(before.targets.getValue("macos-arm64").launcher, target.launcher)
                assertEquals("$EnvironmentCliDownloadPrefix/$mac", target.core.path)
                assertEquals(testAssetSha256(newCore), target.core.sha256)
                assertEquals(newCore.size.toLong(), target.core.size)
                assertTrue(target.core.gzipAvailable)
                val streamed = assertNotNull(service.resolveCore(mac, acceptGzip = true))
                assertTrue(streamed.gzip)
                assertContentEquals(override.readBytes(), streamed.open().use { it.readBytes() })
                assertContentEquals(
                    static.resolve(launcher).readBytes(),
                    assertIs<CliAssetResolution.Bytes>(service.resolveAsset(launcher)).bytes,
                )
                assertTrue(override.delete())
                assertContentEquals(original.bytes, assertNotNull(service.resolveManifest()).bytes)
            }
        } finally {
            root.deleteRecursively()
        }
    }
}

private fun testAssetSha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()

val cloudEnvironmentConnectIntegrationTest by testSuite(
    compartment = { TestCompartment.RealTime },
    testConfig = if (System.getenv("KODEX_TEST_CLOUD_PG_HOST") == null) TestConfig.disable() else TestConfig,
) {
    test("issues connect command, redeems single-use token via Redis GETDEL, enforces replay/AgentCli limits, and connects daemon") {
        val pgHost = checkNotNull(System.getenv("KODEX_TEST_CLOUD_PG_HOST"))
        val pgPort = System.getenv("KODEX_TEST_CLOUD_PG_PORT")?.toIntOrNull() ?: 5432
        val pgDb = System.getenv("KODEX_TEST_CLOUD_PG_DB") ?: "kodex_test"
        val pgUser = System.getenv("KODEX_TEST_CLOUD_PG_USER") ?: "postgres"
        val pgPassword = System.getenv("KODEX_TEST_CLOUD_PG_PASSWORD") ?: "postgres"
        val pgRoUser = System.getenv("KODEX_TEST_CLOUD_PG_RO_USER") ?: "kodex_sql_ro"
        val pgRoPassword = System.getenv("KODEX_TEST_CLOUD_PG_RO_PASSWORD") ?: "kodex_ro_pass"
        val redisUri = checkNotNull(System.getenv("KODEX_TEST_CLOUD_REDIS_URI"))

        withTimeout(90.seconds) {
            val tempRoot = Files.createTempDirectory("kodex-connect-e2e-").toFile()
            val schemaName = "cloud_connect_${System.nanoTime()}"
            val adminConfig = PostgresConfig(host = pgHost, port = pgPort, database = pgDb, schema = "public", sslMode = PostgresSslMode.Disable)
            val appCreds = PostgresCredentials(pgUser, pgPassword)
            val roCreds = PostgresCredentials(pgRoUser, pgRoPassword)
            PostgresDatabase.open(adminConfig, appCreds).use { adminDb ->
                adminDb.transaction { exec("""CREATE SCHEMA "$schemaName"""") }
            }
            try {
                PostgresDatabase.open(adminConfig.copy(schema = schemaName), appCreds, roCreds).use { database ->
                    ensureKodexCloudPostgresSchema(database)
                    grantReadOnlySqlRole(database, pgRoUser, enforceReadOnlyRole = false)
                    val tokenStore = PostgresDeviceTokenStore(database)
                    val registry = AgentCliCredentialRegistry()
                    val oauthHub = CloudOAuthCallbackHub()
                    val environmentBridge = CloudEnvironmentRuntimeBridge(dispatcher = database.ioDispatcher)
                    SharedRedisClient.open(RedisConnectionConfig(uri = redisUri)).use { sharedRedis ->
                        withBackendServicesWithPersistence(
                            home = Path(File(tempRoot, "home").absolutePath),
                            codexHome = Path(File(tempRoot, "codex").absolutePath),
                            agentsHome = Path(File(tempRoot, "agents").absolutePath),
                            defaults = defaultBackendSettings().copy(
                                sessionTitle = SessionTitleSettings(enabled = false),
                                newSession = KodexNewSessionSettings(providerConfig = AgentProviderSelection.Responses(model = OpenAiModelId("test-model"))),
                            ),
                            providerRepository = cloudTestProviderRepository(),
                            createLoginClient = { ConnectStubLoginClient },
                            turnStore = InMemoryTurnStore(),
                            createClient = { mockOpenAiClient { listModels { OpenAiResult.Success(ModelsResponse(emptyList())) } } },
                            openOAuthListener = { scope, target, candidates -> oauthHub.openListener(scope, target, candidates) },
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
                            withCloudBackendServer(
                                config = CloudBackendServerConfig(host = "127.0.0.1", port = 0, insecureHttp = true),
                                database = database,
                                tokenStore = tokenStore,
                                services = services,
                                oauthCallbackHub = oauthHub,
                                agentCliRegistry = registry,
                                checkRedisReady = { sharedRedis.ping() },
                                checkTurnWakeupWorkerReady = { true },
                                environmentBridge = environmentBridge,
                                sharedRedis = sharedRedis,
                            ) { handle ->
                                val baseUrl = "http://127.0.0.1:${handle.boundPort}"
                                val operatorToken = tokenStore.createToken("connect-op", TokenRole.FrontendClient).plaintextToken
                                val http = HttpClient(CIO) {
                                    followRedirects = false
                                    install(WebSockets)
                                }
                                try {
                                    withBearerBusinessHttpClient(baseUrl, operatorToken, { HttpClient(CIO, it) }) { businessClient ->
                                        val global = httpGlobalBusiness(businessClient, ConnectNoOAuth)
                                        val issued = global.createEnvironmentConnectCommand(
                                            EnvironmentConnectRequest(displayName = "Remote Studio", foreground = true),
                                        )
                                        assertContains(issued.unixCommand, "$baseUrl$EnvironmentConnectUnixScriptPath")
                                        assertContains(issued.unixCommand, "--name 'Remote Studio'")
                                        assertContains(issued.unixCommand, "--foreground")
                                        assertContains(issued.windowsCommand, "$baseUrl$EnvironmentConnectWindowsScriptPath")
                                        assertContains(issued.windowsCommand, "-Foreground")

                                        val tokenMatch = Regex("--token\\s+([^\\s]+)").find(issued.unixCommand)
                                        val enrollToken = assertNotNull(tokenMatch).groupValues[1]

                                        // First redeem succeeds and binds EnvironmentAgent token
                                        val redeemResp = http.post("$baseUrl$EnvironmentEnrollmentRedeemPath") {
                                            contentType(ContentType.Application.Json)
                                            setBody(
                                                ConnectTestJson.encodeToString(
                                                    EnvironmentEnrollmentRedeemRequest.serializer(),
                                                    EnvironmentEnrollmentRedeemRequest(
                                                        enrollmentToken = enrollToken,
                                                        hostname = "studio-host",
                                                        osPlatform = OsPlatform.Linux,
                                                    ),
                                                ),
                                            )
                                        }
                                        assertEquals(HttpStatusCode.OK, redeemResp.status)
                                        val redeemed = ConnectTestJson.decodeFromString(
                                            EnvironmentEnrollmentRedeemResponse.serializer(),
                                            redeemResp.bodyAsText(),
                                        )
                                        assertEquals("Remote Studio", redeemed.displayName)
                                        assertEquals(baseUrl, redeemed.backendUrl)
                                        assertTrue(redeemed.clientToken.isNotBlank())

                                        // 1:1 paired clientToken authenticates as FrontendClient on frontend business routes
                                        withBearerBusinessHttpClient(baseUrl, redeemed.clientToken, { HttpClient(CIO, it) }) { pairedHttp ->
                                            val pairedGlobal = httpGlobalBusiness(pairedHttp, ConnectNoOAuth)
                                            assertNotNull(pairedGlobal.getEnvironments())
                                        }

                                        // Non-operator EnvironmentAgent token cannot issue connect commands (403 FORBIDDEN on server + typed client fails)
                                        val forbiddenRaw = http.post("$baseUrl/api/environments/connect-command") {
                                            header(HttpHeaders.Authorization, "Bearer ${redeemed.agentToken}")
                                            contentType(ContentType.Application.Json)
                                            setBody("{}")
                                        }
                                        assertEquals(HttpStatusCode.Forbidden, forbiddenRaw.status)
                                        withBearerBusinessHttpClient(baseUrl, redeemed.agentToken, { HttpClient(CIO, it) }) { agentHttp ->
                                            val agentGlobal = httpGlobalBusiness(agentHttp, ConnectNoOAuth)
                                            assertFailsWith<BusinessCallException> {
                                                agentGlobal.createEnvironmentConnectCommand(EnvironmentConnectRequest())
                                            }
                                        }

                                        // Second redeem of same single-use token is rejected with 401
                                        val replayResp = http.post("$baseUrl$EnvironmentEnrollmentRedeemPath") {
                                            contentType(ContentType.Application.Json)
                                            setBody(
                                                ConnectTestJson.encodeToString(
                                                    EnvironmentEnrollmentRedeemRequest.serializer(),
                                                    EnvironmentEnrollmentRedeemRequest(
                                                        enrollmentToken = enrollToken,
                                                        hostname = "studio-host",
                                                        osPlatform = OsPlatform.Linux,
                                                    ),
                                                ),
                                            )
                                        }
                                        assertEquals(HttpStatusCode.Unauthorized, replayResp.status)

                                        // Issued agentToken connects WS daemon cleanly -> Online -> rename -> remove
                                        withTrackOneCloudTestDaemon(
                                            backendUrl = baseUrl,
                                            handle = handle,
                                            daemonId = redeemed.environmentId,
                                            token = redeemed.agentToken,
                                            httpClient = http,
                                        ) {
                                            val online = global.getEnvironments().single { it.environmentId == redeemed.environmentId }
                                            assertEquals(EnvironmentStatus.Online, online.status)

                                            // AgentCli is permitted to list environments and issue connect onboarding commands, while revoke/rename remain forbidden
                                            val rootId = global.spawnTestSession(tempRoot.absolutePath, redeemed.environmentId.value)
                                            val rootInv = services.sessionRepository.openSessions.value.getValue(rootId).runtime.invocationId
                                            val cliCred = registry.issue(
                                                AgentCliHostKey(
                                                    rootId,
                                                    rootInv,
                                                    redeemed.environmentId,
                                                    checkNotNull(online.connectionGeneration),
                                                ),
                                            )
                                            withBearerBusinessHttpClient(baseUrl, cliCred.plaintextToken, { HttpClient(CIO, it) }) { cliHttp ->
                                                val cliGlobal = httpGlobalBusiness(cliHttp, ConnectNoOAuth)
                                                assertTrue(cliGlobal.getEnvironments().any { it.environmentId == redeemed.environmentId })
                                                val cliIssued = cliGlobal.createEnvironmentConnectCommand(
                                                    EnvironmentConnectRequest(displayName = "Agent Paired"),
                                                )
                                                assertEquals("Agent Paired", cliIssued.displayName)
                                                assertContains(cliIssued.unixCommand, "$baseUrl$EnvironmentConnectUnixScriptPath")
                                            }

                                            val renamed = global.renameEnvironment(redeemed.environmentId, "Renamed Studio")
                                            assertEquals("Renamed Studio", renamed.displayName)
                                            assertTrue(global.revokeEnvironment(redeemed.environmentId))
                                            val after = global.getEnvironments().firstOrNull { it.environmentId == redeemed.environmentId }
                                            assertTrue(after == null || after.status == EnvironmentStatus.Revoked)
                                        }

                                        // Revoking the environment also revokes its 1:1 paired clientToken, while unbound operatorToken remains valid
                                        withBearerBusinessHttpClient(baseUrl, redeemed.clientToken, { HttpClient(CIO, it) }) { revokedClientHttp ->
                                            val revokedClientGlobal = httpGlobalBusiness(revokedClientHttp, ConnectNoOAuth)
                                            assertFailsWith<BusinessCallException> {
                                                revokedClientGlobal.getEnvironments()
                                            }
                                        }
                                        assertTrue(global.getEnvironments().none { it.environmentId == redeemed.environmentId && it.status == EnvironmentStatus.Online })

                                        // Rate limit triggers 429 on bursts
                                        var gotRateLimited = false
                                        repeat(25) {
                                            val burst = http.post("$baseUrl$EnvironmentEnrollmentRedeemPath") {
                                                contentType(ContentType.Application.Json)
                                                setBody(
                                                    ConnectTestJson.encodeToString(
                                                        EnvironmentEnrollmentRedeemRequest.serializer(),
                                                        EnvironmentEnrollmentRedeemRequest(
                                                            enrollmentToken = "bad-token-$it",
                                                            hostname = "burst",
                                                            osPlatform = OsPlatform.Linux,
                                                        ),
                                                    ),
                                                )
                                            }
                                            if (burst.status == HttpStatusCode.TooManyRequests) {
                                                gotRateLimited = true
                                                return@repeat
                                            }
                                        }
                                        assertTrue(gotRateLimited, "Expected HTTP 429 after repeated failed redemptions")
                                    }
                                } finally {
                                    http.close()
                                }
                            }
                        }
                    }
                }
            } finally {
                runCatching {
                    PostgresDatabase.open(adminConfig, appCreds).use { adminDb ->
                        adminDb.transaction { exec("""DROP SCHEMA IF EXISTS "$schemaName" CASCADE""") }
                    }
                }
                tempRoot.deleteRecursively()
            }
        }
    }
}

private object ConnectNoOAuth : OAuthAttemptBusiness {
    override suspend fun startOAuthAttempt(target: OAuthTarget) = error("Unused")
    override suspend fun getOAuthAttempt(ref: AttemptRef) = error("Unused")
    override fun observeOAuthAttempt(ref: AttemptRef) = error("Unused")
    override suspend fun releasePendingOAuthAttempt(ref: AttemptRef): Unit = error("Unused")
    override suspend fun cancelOAuthAttempt(ref: AttemptRef): Unit = error("Unused")
}

private object ConnectStubLoginClient : OpenAiLoginClient {
    override fun authorizationUrl(request: OpenAiLoginAuthorization): String = error("Unused")
    override suspend fun exchangeAuthorizationCode(request: OpenAiAuthorizationCodeExchange): OpenAiLoginResult<OpenAiSubscriptionTokens> = error("Unused")
    override suspend fun refreshSubscriptionTokens(refreshToken: String): OpenAiLoginResult<OpenAiSubscriptionTokenRefresh> = error("Unused")
}
