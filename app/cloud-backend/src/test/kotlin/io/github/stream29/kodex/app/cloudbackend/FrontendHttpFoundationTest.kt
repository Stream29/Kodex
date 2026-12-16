package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentschedule.postgres.PostgresScheduleRepository
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.DynamicEventId
import io.github.stream29.kodex.agentstorage.cleanmodels.encode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.pgNotifyChannel
import io.github.stream29.kodex.scheduler.postgres.schedulerWakeupChannel
import io.github.stream29.kodex.agentturn.redis.RedisTurnStore
import io.github.stream29.kodex.backend.http.BusinessCommandNonceHeader
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessError
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.backend.http.BusinessSse
import io.github.stream29.kodex.backend.http.BusinessSseEvent
import io.github.stream29.kodex.backend.http.BusinessSseFrame
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.ModelsResponse
import io.github.stream29.kodex.openai.client.contract.OpenAiModelCatalogFetchResult
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.rpc.client.http.withBearerBusinessHttpClient
import io.github.stream29.kodex.rpc.contract.http.BusinessParameters
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes
import io.github.stream29.kodex.rpc.contract.http.decodeValue
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.rpc.contract.http.StatelessAgentRoutes
import io.github.stream29.kodex.rpc.models.StreamingContentFrame
import io.github.stream29.kodex.rpc.models.StreamingDelta
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import io.github.stream29.kodex.rpc.models.streamingCursor
import io.github.stream29.kodex.rpc.models.ChangeAccessPassword
import io.github.stream29.kodex.rpc.models.DirectoryListResult
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import io.github.stream29.kodex.rpc.models.SessionSpawnSource
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest
import io.github.stream29.kodex.rpc.server.BackendPersistence
import io.github.stream29.kodex.rpc.server.withBackendServicesWithPersistence
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.engine.cio.endpoint
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.request.preparePost
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.contentType
import io.ktor.http.content.OutgoingContent
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.readLineStrict
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.net.http.HttpClient as JdkHttpClient
import java.net.http.HttpRequest as JdkHttpRequest
import java.net.http.HttpResponse as JdkHttpResponse
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeSource

private val statePath = "/api/agents/${FixtureAgent.value}/history/head"
private val turnStatePath = "/api/agents/${FixtureAgent.value}/turn/state/changes"
private val contentPath = "/api/agents/${FixtureAgent.value}/streaming-content"
private val submitPath = "/api/agents/${FixtureAgent.value}/messages"
private val validatePath = "/api/directories/validate"
private val listPath = "/api/directories/list"
private val sqlPath = "/api/agent-sql/query"
private val modelsPath = GlobalBusinessRoutes.getProviderCatalogsFlow.pathTemplate
private val stateSerializer = StatelessAgentRoutes.turnState.responseSerializer
private val contentSerializer = StatelessAgentRoutes.streamingContent.responseSerializer
private val spawnPath = GlobalBusinessRoutes.spawnSession.pathTemplate
private fun contentRequest(offset: ULong = 0uL, flowId: String = FixtureStream.flowId): String =
    body(io.github.stream29.kodex.rpc.models.StreamingCursor.serializer(), FixtureStream.streamingCursor(offset).copy(flowId = flowId))

val frontendHttpFoundationTest by testSuite(
    compartment = { CloudStorageConcurrentCompartment },
) {
    val adminPool = testFixture { openCloudPostgresAdminPool() } closeWith { closeAsync() }
    val sharedRedis = testFixture { openCloudSharedRedis() } closeWith { closeAsync() }

    suspend fun <R> withFixture(
        recheckInterval: kotlin.time.Duration = 15.seconds,
        timing: BusinessIoTiming = BusinessIoTiming(),
        perCredential: Int = CloudBackendServerConfig.DefaultSseMaxPerCredential,
        perInstance: Int = CloudBackendServerConfig.DefaultSseMaxPerInstance,
        frameBudget: Int = io.github.stream29.kodex.backend.http.BusinessSseInFlightBytes,
        listen: Boolean = true,
        tls: Boolean = false,
        dedicatedRedis: Boolean = false,
        enableReadOnlyPool: Boolean = false,
        block: suspend (FrontendHttpFixture) -> R,
    ): R = withFrontendHttpFixture(
        recheckInterval = recheckInterval,
        timing = timing,
        perCredential = perCredential,
        perInstance = perInstance,
        frameBudget = frameBudget,
        listen = listen,
        tls = tls,
        adminPool = adminPool(),
        sharedRedis = sharedRedis(),
        dedicatedRedis = dedicatedRedis,
        enableReadOnlyPool = enableReadOnlyPool,
        block = block,
    )

    test("AUTH-01 Cookie Origin and CSRF, no Bearer fallback, exact roles and PostgreSQL SQL") {
        withFixture(enableReadOnlyPool = true) { f ->
            HttpClient(CIO).use { client ->
                val browser = f.login(client)
                val directory = body(DirectoryQuery.serializer(), DirectoryQuery(".", ".", "fixture"))
                assertEquals(200, f.http(client, statePath, cookie = browser, origin = f.baseUrl).status.value)
                assertEquals(200, f.http(client, statePath, cookie = browser, fetchSite = "same-origin").status.value)
                assertError(BusinessErrorCode.FORBIDDEN, f.http(client, statePath, cookie = browser))
                assertError(BusinessErrorCode.FORBIDDEN, f.http(client, statePath, cookie = browser, origin = "https://other.invalid"))
                assertError(BusinessErrorCode.UPGRADE_REQUIRED, f.http(client, validatePath, HttpMethod.Post,
                    cookie = browser, origin = f.baseUrl, csrf = false, json = directory))
                assertError(BusinessErrorCode.UPGRADE_REQUIRED, f.http(client, "$statePath?protocol=$TestBusinessProtocolVersion", csrf = false))
                assertError(BusinessErrorCode.UPGRADE_REQUIRED, f.http(client, statePath, bearer = "invalid") {
                    header(BusinessCsrfHeader, TestBusinessProtocolVersion)
                })
                assertError(BusinessErrorCode.FORBIDDEN, f.http(client, validatePath, HttpMethod.Post, cookie = browser, csrf = true, json = directory))
                assertEquals(200, f.http(client, validatePath, HttpMethod.Post, cookie = browser, origin = f.baseUrl, csrf = true, json = directory).status.value)
                assertError(BusinessErrorCode.UNAUTHENTICATED, f.http(client, statePath, bearer = "invalid", cookie = browser, origin = f.baseUrl))
                for (headerValue in listOf("Basic Zml4dHVyZQ==", "Bearer ", "Bearer ,")) {
                    val response = f.http(client, statePath, cookie = browser, origin = f.baseUrl) {
                        header(HttpHeaders.Authorization, headerValue)
                    }
                    assertError(BusinessErrorCode.UNAUTHENTICATED, response)
                }
                assertError(BusinessErrorCode.FORBIDDEN, f.http(client, statePath, bearer = f.environment.plaintextToken))
                assertError(BusinessErrorCode.UNAUTHENTICATED, f.http(client, statePath))
                assertEquals(200, f.http(client, "/api/providers/catalogs", bearer = f.cli.plaintextToken).status.value)
                assertEquals(200, f.http(client, "/api/mcp/servers", bearer = f.cli.plaintextToken).status.value)
                assertEquals(200, f.http(client, validatePath, HttpMethod.Post, bearer = f.cli.plaintextToken, json = directory).status.value)

                val sql = body(BusinessRequests.QuerySql.serializer(), BusinessRequests.QuerySql("SELECT count(*) AS n FROM agents"))
                assertError(BusinessErrorCode.SQL_REQUIRES_OPERATOR_BEARER,
                    f.http(client, sqlPath, HttpMethod.Post, cookie = browser, origin = f.baseUrl, csrf = true, json = sql))
                assertError(BusinessErrorCode.SQL_REQUIRES_OPERATOR_BEARER,
                    f.http(client, "/api/agent-sql/schema", cookie = browser, origin = f.baseUrl))
                assertError(BusinessErrorCode.FORBIDDEN, f.http(client, sqlPath, HttpMethod.Post, bearer = f.environment.plaintextToken, json = sql))
                // Same Cloud identity used by the authenticated loopback relay upstream. The relay's
                // actual loopback auth/forwarding is FHP-08, not simulated as trustworthy headers.
                val direct = f.http(client, sqlPath, HttpMethod.Post, bearer = f.operator.plaintextToken, json = sql)
                val upstream = f.http(client, sqlPath, HttpMethod.Post, bearer = f.operator.plaintextToken, json = sql) {
                    header(HttpHeaders.Origin, "http://127.0.0.1:9998")
                }
                val process = f.http(client, sqlPath, HttpMethod.Post, bearer = f.cli.plaintextToken, json = sql)
                for (reply in listOf(direct, upstream, process)) {
                    assertEquals(200, reply.status.value)
                    val json = reply.bodyAsText()
                    val parsed = GlobalBusinessRoutes.queryAgentSql.decodeValue(json.encodeToByteArray())
                    assertNull(parsed.error, parsed.error?.code.toString())
                    assertEquals(listOf("n"), parsed.columns)
                    assertFalse(Json.parseToJsonElement(json).jsonObject.getValue("elapsed_ms").jsonPrimitive.isString)
                }
                assertEquals(200, f.http(client, "/api/agent-sql/schema", bearer = f.operator.plaintextToken).status.value)
            }
        }
    }

    test("Agent CLI authenticates its live host without rewriting explicit targets and invocations") {
        withFixture { f ->
            HttpClient(CIO).use { client ->
                val cli = f.cli.plaintextToken
                val complete = "/api/agents/${FixtureAgent.value}/complete"
                assertEquals(200, f.http(client, statePath, bearer = cli).status.value)
                assertError(BusinessErrorCode.AGENT_NOT_FOUND, f.http(client, "/api/agents/38/history/head", bearer = cli))
                assertEquals(202, f.http(client, submitPath, HttpMethod.Post, bearer = cli, json = """{"commandId":"fixture-submit","content":[]}""").status.value)
                assertEquals(200, f.http(client, complete, HttpMethod.Post, bearer = cli, json = """{"outcome":"success","expectedInvocationId":"explicit"}""",
                    commandNonce = newNonce()).status.value)
                assertEquals("explicit", f.boundInvocation.get())
                val source = SessionSpawnSource(AgentId(38), "cross-agent")
                val spawn = SessionSpawnRequest(source = source)
                f.boundInvocation.set(null)
                assertEquals(200, f.http(client, spawnPath, HttpMethod.Post, bearer = cli, json = body(SessionSpawnRequest.serializer(), spawn),
                    commandNonce = newNonce()).status.value)
                assertEquals(source.invocationId, f.boundInvocation.get())
                val wrongEnv = f.registry.issue(f.host.copy(environmentId = io.github.stream29.kodex.env.protocol.EnvironmentId("other")))
                assertError(BusinessErrorCode.UNAUTHENTICATED, f.http(client, "/api/providers/catalogs", bearer = wrongEnv.plaintextToken))
                f.liveHost.set(f.host.copy(invocationId = "replaced"))
                assertError(BusinessErrorCode.UNAUTHENTICATED, f.http(client, statePath, bearer = cli))
                assertError(BusinessErrorCode.UNAUTHENTICATED, f.http(client, "/api/providers/catalogs", bearer = cli))
            }
        }
    }

    test("AUTH-01 Cookie same-origin works on real HTTP/2 authority without a separate Host header") {
        withFixture(tls = true) { f ->
            val cookie = "$CloudSessionCookieName=${f.tokens.createBrowserSession(f.operator.record.tokenId, 60)}"
            JdkHttpClient.newBuilder().version(JdkHttpClient.Version.HTTP_2).sslContext(checkNotNull(f.tlsClientContext)).build().use { client ->
                val req = JdkHttpRequest.newBuilder(URI(f.baseUrl + statePath))
                    .header("Origin", f.baseUrl)
                    .header("Cookie", cookie)
                    .header(BusinessCsrfHeader, TestBusinessProtocolVersion)
                    .GET().build()
                val response = withContext(Dispatchers.IO) { client.send(req, JdkHttpResponse.BodyHandlers.ofString()) }
                assertEquals(JdkHttpClient.Version.HTTP_2, response.version())
                assertEquals(200, response.statusCode())
                assertEquals(io.github.stream29.kodex.agentstorage.contract.TimelineHead(FixtureStream.revertClock, 0),
                    StatelessAgentRoutes.head.decodeValue(response.body().encodeToByteArray()))
                val bodyWithNoLength = JdkHttpRequest.newBuilder(URI(f.baseUrl + statePath))
                    .header("Origin", f.baseUrl)
                    .header("Cookie", cookie)
                    .header(BusinessCsrfHeader, TestBusinessProtocolVersion)
                    .method("GET", JdkHttpRequest.BodyPublishers.ofInputStream { "{}".byteInputStream() })
                    .build()
                val denied = withContext(Dispatchers.IO) { client.send(bodyWithNoLength, JdkHttpResponse.BodyHandlers.ofString()) }
                assertEquals(JdkHttpClient.Version.HTTP_2, denied.version())
                assertEquals(400, denied.statusCode())
                assertEquals(BusinessErrorCode.INVALID_REQUEST, BusinessJson.decode(BusinessError.serializer(), denied.body()).code)
            }
        }
    }

    test("WIRE-01 explicit routes, separate login cap, request/response byte limits and safe observations") {
        withFixture { f ->
            HttpClient(CIO).use { client ->
                val bearer = f.operator.plaintextToken
                val uuid = UUID.randomUUID().toString()
                val privateMarker = "fixture-sensitive-tag"
                val octets = body(DirectoryQuery.serializer(), DirectoryQuery("x".repeat(18 * 1024) + privateMarker, ".", "fixture"))
                val legal = f.http(client, validatePath, HttpMethod.Post, bearer = bearer, json = octets) { header(HttpHeaders.XRequestId, uuid) }
                assertEquals(200, legal.status.value)
                assertEquals(uuid, legal.headers[HttpHeaders.XRequestId])
                assertIs<DirectoryValidationResult.Failure>(GlobalBusinessRoutes.validateDirectory.decodeValue(legal.bodyAsText().encodeToByteArray()))
                assertEquals(1, f.directoryCalls.get())
                eventually { f.observations.any { it.requestId == uuid && it.stage == BusinessStage.End } }
                val stageTrace = f.observations.filter { it.requestId == uuid }
                assertEquals(listOf(BusinessStage.Auth, BusinessStage.Daemon, BusinessStage.Handler, BusinessStage.End), stageTrace.map { it.stage })
                assertTrue(stageTrace.all { it.operation == "G08" && it.route == validatePath && privateMarker !in it.toString() && bearer !in it.toString() })
                val replacedId = f.http(client, statePath, bearer = bearer) { header(HttpHeaders.XRequestId, privateMarker) }
                assertTrue(replacedId.headers[HttpHeaders.XRequestId] != privateMarker)

                val unknown = "/api/$privateMarker"
                assertEquals(200, f.http(client, "/").status.value)
                for (path in listOf("/api", unknown)) {
                    val response = f.http(client, path)
                    assertEquals(404, response.status.value)
                    assertEquals("no-store", response.headers[HttpHeaders.CacheControl])
                    assertFalse(response.bodyAsText().contains("FHP wire fixture"))
                }
                assertTrue(f.http(client, statePath, HttpMethod.Post, bearer = bearer).status.value in setOf(404, 405))
                assertError(BusinessErrorCode.INVALID_REQUEST, f.http(client, statePath, bearer = bearer, json = "{}"))
                val logoutAll = "/api/access/browser-sessions/logout-all"
                assertError(BusinessErrorCode.INVALID_REQUEST, f.http(client, logoutAll, HttpMethod.Post, bearer = bearer, json = "{}"))
                assertError(BusinessErrorCode.INVALID_REQUEST, f.http(client, logoutAll, HttpMethod.Post, bearer = bearer) {
                    setBody(chunked("{}"))
                })
                assertError(BusinessErrorCode.UNSUPPORTED_MEDIA_TYPE, f.http(client, validatePath, HttpMethod.Post, bearer = bearer, json = octets) {
                    header(HttpHeaders.ContentEncoding, "gzip")
                })
                assertError(BusinessErrorCode.INVALID_REQUEST, f.http(client, validatePath, HttpMethod.Post, bearer = bearer, json = "{}"))
                assertError(BusinessErrorCode.INVALID_REQUEST, f.http(client, statePath + "?unexpected=1", bearer = bearer))
                assertError(BusinessErrorCode.REQUEST_TOO_LARGE, f.http(client, validatePath, HttpMethod.Post, bearer = bearer, json = "x".repeat(256 * 1024 + 1)))
                assertError(BusinessErrorCode.REQUEST_TOO_LARGE, f.http(client, validatePath, HttpMethod.Post, bearer = bearer) {
                    setBody(chunked("x".repeat(256 * 1024 + 1)))
                })
                val loginTooLarge = f.http(client, "/api/v1/auth/login", HttpMethod.Post, json = """{"token":"${"x".repeat(17 * 1024)}"}""")
                assertEquals(413, loginTooLarge.status.value)
                assertContains(loginTooLarge.bodyAsText(), "16384")
                assertNotNull(f.login(client))
                f.oversizedDirectory.set(true)
                assertError(BusinessErrorCode.RESPONSE_LIMIT, f.http(client, listPath, HttpMethod.Post, bearer = bearer,
                    json = body(DirectoryQuery.serializer(), DirectoryQuery(".", "."))))
            }
        }
    }

    test("G08 G09 and A57 isolated wait cancellation and accepted command with lost receipt") {
        withFixture { f ->
            HttpClient(CIO).use { client ->
                coroutineScope {
                    val bearer = f.operator.plaintextToken
                    val directory = body(DirectoryQuery.serializer(), DirectoryQuery(".", ".", "fixture"))
                    fun submit() = body(TurnControlRequests.Submit.serializer(),
                        TurnControlRequests.Submit(UUID.randomUUID().toString(), listOf(ContentItem.InputText("x".repeat(20 * 1024)))))
                    f.control("block-list")
                    val blocked = launch { f.http(client, listPath, HttpMethod.Post, bearer = bearer, json = directory) }
                    withTimeout(4.seconds) { f.listEntered.await() }
                    withTimeout(2.seconds) { assertEquals(200, f.http(client, validatePath, HttpMethod.Post, bearer = bearer, json = directory).status.value) }
                    blocked.cancelAndJoin()
                    withTimeout(4.seconds) { f.listCancelled.await() }
                    f.control("release-list")
                    val listing = f.http(client, listPath, HttpMethod.Post, bearer = bearer, json = directory)
                    assertContains(assertIs<DirectoryListResult.Directories>(
                        GlobalBusinessRoutes.listDirectories.decodeValue(listing.bodyAsText().encodeToByteArray()),
                    ).children.map { it.name }, "目录")

                    f.control("hold-work")
                    f.control("pause-submit")
                    val waiter = launch { f.http(client, submitPath, HttpMethod.Post, bearer = bearer, json = submit()) }
                    withTimeout(4.seconds) { f.receiptEntered.await() }
                    waiter.cancelAndJoin()
                    withTimeout(4.seconds) { f.receiptCancelled.await() }
                    assertEquals(1, f.accepted.get())
                    assertEquals(0, f.completed.get())
                    f.control("release-work")
                    eventually { f.completed.get() == 1 }
                    f.control("release-submit")
                    assertEquals(204, f.http(client, "/__fixture/control/drop-submit", HttpMethod.Post, bearer = bearer).status.value)
                    val dropped = runCatching { f.http(client, submitPath, HttpMethod.Post, bearer = bearer, json = submit()) }
                    assertIs<IOException>(dropped.exceptionOrNull())
                    eventually { f.completed.get() == 2 }
                    assertEquals(2, f.accepted.get())
                }
            }
        }
    }

    test("D1 concurrent same nonce uses one Lua winner despite different request IDs, resource and operation") {
        withFixture { f ->
            HttpClient(CIO).use { client ->
                val nonce = newNonce()
                val bearer = f.operator.plaintextToken
                val start = CompletableDeferred<Unit>()
                val requests = coroutineScope {
                    List(8) {
                        async {
                            start.await()
                            f.http(client, spawnPath, HttpMethod.Post, bearer = bearer, json = spawnBody, commandNonce = nonce) {
                                header(HttpHeaders.XRequestId, UUID.randomUUID().toString())
                            }
                        }
                    }.also { start.complete(Unit) }.awaitAll()
                }
                assertEquals(8, requests.map { it.headers[HttpHeaders.XRequestId] }.toSet().size)
                assertEquals(1, requests.count { it.status.value == 200 })
                requests.filter { it.status.value != 200 }.forEach { assertUnconfirmed(BusinessErrorCode.COMMAND_ATTEMPT_UNCONFIRMED, it) }
                for (id in listOf(38, FixtureAgent.value)) {
                    assertUnconfirmed(BusinessErrorCode.COMMAND_ATTEMPT_UNCONFIRMED,
                        f.http(client, "/api/agents/$id/complete", HttpMethod.Post, bearer = bearer, commandNonce = nonce, json = """{"outcome":"success"}"""))
                }
                assertEquals(1, f.accepted.get())
                assertEquals(1, f.observations.count { it.stage == BusinessStage.Handler })
                // Reusing a correlation ID with distinct command nonces is legal.
                val sameId = UUID.randomUUID().toString()
                repeat(2) {
                    assertEquals(200, f.http(client, spawnPath, HttpMethod.Post, bearer = bearer,
                        json = spawnBody, commandNonce = newNonce()) { header(HttpHeaders.XRequestId, sameId) }.status.value)
                }
                assertEquals(3, f.accepted.get())
            }
        }
    }

    test("D1 real Redis expiry reaches end of age window, never extends on duplicate or resurrects") {
        withFixture { f ->
            HttpClient(CIO).use { client ->
                f.redis.connectStrings().async().let { commands ->
                    val time = commands.time().awaitRedisCancellable()
                    val now = time[0].toLong() * 1000 + time[1].toLong() / 1000
                    val nonce = newNonce(now - 115_000)
                    val key = commandAdmissionKey(f.admissionNamespace, nonce)
                    suspend fun send(n: String) = f.http(client, spawnPath, HttpMethod.Post, bearer = f.operator.plaintextToken,
                        json = spawnBody, commandNonce = n)
                    assertEquals(200, send(nonce).status.value)
                    assertEquals(now + 5_001, commands.pexpiretime(key).awaitRedisCancellable())
                    assertUnconfirmed(BusinessErrorCode.COMMAND_ATTEMPT_UNCONFIRMED, send(nonce))
                    assertEquals(now + 5_001, commands.pexpiretime(key).awaitRedisCancellable())
                    withTimeout(8.seconds) {
                        while (commands.exists(key).awaitRedisCancellable() != 0L) delay(50)
                    }
                    assertUnconfirmed(BusinessErrorCode.COMMAND_ATTEMPT_UNCONFIRMED, send(nonce))
                    assertEquals(0L, commands.exists(key).awaitRedisCancellable())
                    val future = newNonce(now + 60_000)
                    assertUnconfirmed(BusinessErrorCode.COMMAND_ATTEMPT_UNCONFIRMED, send(future))
                    assertEquals(0L, commands.exists(commandAdmissionKey(f.admissionNamespace, future)).awaitRedisCancellable())
                    val withinSkew = newNonce(now + 14_000)
                    val futureKey = commandAdmissionKey(f.admissionNamespace, withinSkew)
                    assertEquals(200, send(withinSkew).status.value)
                    assertEquals(now + 134_001, commands.pexpiretime(futureKey).awaitRedisCancellable())
                    assertEquals(2, f.accepted.get())
                }
            }
        }
    }

    test("D1 auth and validation precede Redis; CLI can delete any stored schedule") {
        withFixture { f ->
            HttpClient(CIO).use { client ->
                val nonce = newNonce()
                val bearer = f.operator.plaintextToken
                val cli = f.cli.plaintextToken
                val path = "/api/schedules/delete"
                suspend fun submit(token: String? = bearer, n: String? = nonce, payload: String = spawnBody) =
                    f.http(client, spawnPath, HttpMethod.Post, bearer = token, json = payload, commandNonce = n)
                assertUnconfirmed(BusinessErrorCode.UNAUTHENTICATED, submit(null, null))
                assertUnconfirmed(BusinessErrorCode.FORBIDDEN, submit(f.environment.plaintextToken))
                assertUnconfirmed(BusinessErrorCode.INVALID_REQUEST, submit(payload = """{"source":{"agentId":37}}"""))
                assertUnconfirmed(BusinessErrorCode.INVALID_REQUEST, submit(n = null))
                for (bad in listOf(nonce.uppercase(), "${nonce.substringBefore('.')}.00000000-0000-1000-8000-000000000000",
                    "0$nonce", "9223372036854775808.${nonce.substringAfter('.')}", "$nonce,$nonce")) {
                    assertUnconfirmed(BusinessErrorCode.INVALID_REQUEST, submit(n = bad))
                }
                assertUnconfirmed(BusinessErrorCode.INVALID_REQUEST,
                    f.http(client, spawnPath, HttpMethod.Post, bearer = bearer, json = spawnBody, commandNonce = nonce) {
                        header(BusinessCommandNonceHeader, nonce)
                    })
                // G50 uses the real schedule repository and its Session foreign key.
                f.seedScheduleSessions()
                val other = f.schedules.create(AgentId(38), ScheduleTriggerSpec.At(Clock.System.now() + 60.seconds), "fixture")
                val own = f.schedules.create(FixtureAgent, ScheduleTriggerSpec.At(Clock.System.now() + 60.seconds), "fixture")
                suspend fun delete(id: Long, n: String?) = f.http(client, path, HttpMethod.Post, bearer = cli,
                    commandNonce = n, json = body(BusinessRequests.DeleteSchedule.serializer(), BusinessRequests.DeleteSchedule(id)))
                assertUnconfirmed(BusinessErrorCode.INVALID_REQUEST, delete(Long.MAX_VALUE, null))
                val commands = f.redis.connectStrings().async()
                assertEquals(0L, commands.exists(commandAdmissionKey(f.admissionNamespace, nonce)).awaitRedisCancellable())
                assertEquals("true", delete(other.scheduleId, nonce).bodyAsText())
                assertTrue(f.schedules.list(AgentId(38)).isEmpty())
                assertEquals("true", delete(own.scheduleId, newNonce()).bodyAsText())
                assertEquals("false", delete(own.scheduleId, newNonce()).bodyAsText())
                assertUnconfirmed(BusinessErrorCode.COMMAND_ATTEMPT_UNCONFIRMED, submit())
                assertEquals(0, f.accepted.get())
                assertEquals(3, f.observations.count { it.stage == BusinessStage.Handler && it.operation == "G50" })
                assertTrue(f.observations.none { nonce in it.toString() })
            }
        }
    }

    test("G72 G73 G74 share catalog reads and schedule edits between user Bearers") {
        withFixture { f ->
            HttpClient(CIO).use { client ->
                val operator = f.operator.plaintextToken
                val cli = f.cli.plaintextToken
                val catalogPath = "/api/schedules"
                val changesPath = "$catalogPath/changes"
                f.seedScheduleSessions()
                val now = Clock.System.now()
                val own = f.schedules.create(FixtureAgent, ScheduleTriggerSpec.At(now + 120.seconds), "own")
                val other = f.schedules.create(AgentId(38), ScheduleTriggerSpec.At(now + 60.seconds), "other")

                val catalog = f.http(client, catalogPath, bearer = cli)
                assertEquals(200, catalog.status.value)
                val expectedIds = listOf(other.scheduleId, own.scheduleId)
                assertEquals(expectedIds, GlobalBusinessRoutes.listAllSchedules.decodeValue(catalog.bodyAsText().encodeToByteArray())
                    .map { it.record.scheduleId })

                suspend fun edit(token: String, update: BusinessRequests.UpdateSchedule, nonce: String = newNonce()) =
                    f.http(client, "$catalogPath/update", HttpMethod.Post, bearer = token, commandNonce = nonce,
                        json = body(BusinessRequests.UpdateSchedule.serializer(), update))
                assertError(BusinessErrorCode.SCHEDULE_NOT_FOUND,
                    edit(cli, BusinessRequests.UpdateSchedule(Long.MAX_VALUE, description = "missing")))
                assertError(BusinessErrorCode.INVALID_SCHEDULE,
                    edit(operator, BusinessRequests.UpdateSchedule(own.scheduleId)))
                assertError(BusinessErrorCode.INVALID_SCHEDULE,
                    edit(operator, BusinessRequests.UpdateSchedule(own.scheduleId, trigger = ScheduleTriggerSpec.Cron("invalid"))))
                assertError(BusinessErrorCode.INVALID_SCHEDULE,
                    edit(operator, BusinessRequests.UpdateSchedule(own.scheduleId, trigger = ScheduleTriggerSpec.Cron(" "))))

                client.prepareGet(f.baseUrl + changesPath) { header(BusinessCsrfHeader, TestBusinessProtocolVersion); bearerAuth(cli) }.execute { response ->
                    assertEquals(200, response.status.value)
                    val source = response.bodyAsChannel()
                    val serializer = GlobalBusinessRoutes.getSchedulesFlow.responseSerializer
                    val initial = assertIs<BusinessSseFrame.Value<List<ManagedScheduleEntry>>>(source.nextFrame(BusinessSseEvent.Snapshot, serializer))
                    assertEquals(expectedIds, initial.value.map { it.record.scheduleId })
                    val cliEdit = edit(cli, BusinessRequests.UpdateSchedule(other.scheduleId, description = "cli edit"))
                    assertEquals(200, cliEdit.status.value)
                    assertEquals("cli edit", GlobalBusinessRoutes.updateSchedule.decodeValue(cliEdit.bodyAsText().encodeToByteArray()).description)
                    val changed = assertIs<BusinessSseFrame.Value<List<ManagedScheduleEntry>>>(source.nextFrame(BusinessSseEvent.Snapshot, serializer))
                    assertEquals("cli edit", changed.value.single { it.record.scheduleId == other.scheduleId }.record.description)
                    val otherEdit = edit(operator, BusinessRequests.UpdateSchedule(other.scheduleId, description = "operator edit"))
                    assertEquals(200, otherEdit.status.value)
                    assertEquals("operator edit", GlobalBusinessRoutes.updateSchedule.decodeValue(otherEdit.bodyAsText().encodeToByteArray()).description)
                }
            }
        }
    }

    test("production G73 publishes joined PG snapshots and edited triggers hand off exactly once to Redis") {
        withTimeout(30.seconds) {
            withFixture(listen = false) { f ->
                val now = Clock.System.now()
                RedisTurnStore(
                    client = f.redis,
                    keyPrefix = f.namespaces.turnKeyPrefix,
                    wakeupStreamKey = f.namespaces.wakeupStreamKey,
                ).use { turns ->
                    lateinit var persistence: BackendPersistence
                    withBackendServicesWithPersistence(
                        settingsPersistence = PostgresUnifiedSettingsPersistence(f.database, f.redis, f.admissionNamespace),
                        clock = Clock.System,
                        turnStore = turns,
                        createClient = { mockOpenAiClient { fetchModelCatalog { OpenAiModelCatalogFetchResult.Success(ModelsResponse(emptyList())) } } },
                        createPersistence = { owner, deps, admission ->
                            createPostgresBackendPersistence(owner, f.database, deps, admission).also { persistence = it }
                        },
                    ) { services ->
                        val settings = cloudResponsesSettings("schedule-fixture", "/fixture/work")
                        val rootId = services.sessionRepository.create(settings.cwd, settings.runner.providerConfig)
                        val recurringRootId = services.sessionRepository.create(settings.cwd, settings.runner.providerConfig)
                        f.database.transaction {
                            exec("UPDATE sessions SET name = 'Test session' WHERE root_agent_id = ${rootId.value}")
                        }
                        withCloudBackendServer(
                            protocolVersion = TestBusinessProtocolVersion,
                            config = f.namespaces.serverConfig(),
                            database = f.database,
                            tokenStore = f.tokens,
                            services = services,
                            checkRedisReady = { f.redis.ping() },
                            enableTurnWakeupWorker = false,
                            enableTurnWatchdog = false,
                            sharedRedis = f.redis,
                        ) { cloud ->
                            val scheduleRepository = persistence.scheduleRepository as PostgresScheduleRepository
                            withTestBearerBusiness("http://127.0.0.1:${cloud.boundPort}", f.operator.plaintextToken) { ports ->
                                val global = ports.global
                                val snapshots = Channel<List<ManagedScheduleEntry>>(Channel.UNLIMITED)
                                val observer = launch { global.getSchedulesFlow().collect { snapshots.send(it) } }
                                try {
                                    assertTrue(snapshots.receive().isEmpty())
                                    val future = services.global.createSchedule(rootId, ScheduleTriggerSpec.At(now + 3_600.seconds), "old description")
                                    assertEquals(DynamicEventId.Fired(future.scheduleId, 1L).encode(), future.nextFireEventId)
                                    val entry = snapshots.receive().single()
                                    assertEquals(
                                        ManagedScheduleEntry(future, sessionName = "Test session", cwd = "/fixture/work", environmentId = "schedule-fixture"),
                                        entry,
                                    )
                                    assertEquals(listOf(entry), global.listAllSchedules())
                                    assertTrue(turns.listControlsWithVersion(rootId).commands.isEmpty())

                                    val renamed = global.updateSchedule(future.scheduleId, description = "updated description")
                                    assertEquals(future.copy(description = "updated description"), renamed)
                                    assertEquals(renamed, snapshots.receive().single().record)
                                    val cron = global.updateSchedule(future.scheduleId, trigger = ScheduleTriggerSpec.Cron("* * * * *"))
                                    assertEquals("* * * * *", cron.cron)
                                    assertNotNull(cron.zoneId)
                                    assertEquals(DynamicEventId.Fired(future.scheduleId, 1L).encode(), cron.nextFireEventId)
                                    assertEquals(renamed.description, cron.description)
                                    assertEquals(cron, snapshots.receive().single().record)
                                    // Shortening the trigger wakes the L0 scheduler promptly; converting to one-shot deletes it.
                                    val dueOneShot = global.updateSchedule(
                                        future.scheduleId,
                                        trigger = ScheduleTriggerSpec.At(Clock.System.now() - 1.seconds),
                                    )
                                    assertNull(dueOneShot.cron)
                                    var afterFire = snapshots.receive()
                                    while (afterFire.isNotEmpty()) afterFire = snapshots.receive()
                                    assertTrue(afterFire.isEmpty())
                                    val rootControls = turns.subscribeControls(rootId).first { it.commands.isNotEmpty() }
                                    assertEquals(
                                        listOf(StableScheduleEvent(future.scheduleId, "updated description")),
                                        rootControls.commands.filterIsInstance<TurnControl.Steer>().flatMap { it.events },
                                    )

                                    // Observe recurring cron advancement via L0 scheduler without waiting a full wall-clock minute.
                                    val recurring = scheduleRepository.create(recurringRootId, ScheduleTriggerSpec.Cron("* * * * *"), "recurring")
                                    assertEquals(DynamicEventId.Fired(recurring.scheduleId, 1L).encode(), recurring.nextFireEventId)
                                    f.database.transaction {
                                        exec(
                                            """
                                            UPDATE scheduled_jobs
                                            SET scheduled_at = clock_timestamp() - interval '1 second',
                                                ready_at = clock_timestamp() - interval '1 second'
                                            WHERE kind = 'schedule.fire' AND job_key = '${recurring.scheduleId}'
                                            """.trimIndent(),
                                        )
                                        pgNotifyChannel(schedulerWakeupChannel(f.database.config.schema))
                                    }
                                    val expectedSecondFireEventId = DynamicEventId.Fired(recurring.scheduleId, 2L).encode()
                                    var advanced = snapshots.receive().singleOrNull { it.record.scheduleId == recurring.scheduleId }
                                    while (advanced == null || advanced.record.nextFireEventId != expectedSecondFireEventId) {
                                        advanced = snapshots.receive().singleOrNull { it.record.scheduleId == recurring.scheduleId }
                                    }
                                    assertEquals(recurringRootId, advanced.rootAgentId)
                                    assertEquals(recurring.scheduleId, advanced.record.scheduleId)
                                    assertEquals(expectedSecondFireEventId, advanced.record.nextFireEventId)
                                    assertTrue(advanced.record.triggerAt > Clock.System.now() - 5.seconds)
                                    assertTrue(global.deleteSchedule(recurring.scheduleId))
                                    var afterDelete = snapshots.receive()
                                    while (afterDelete.isNotEmpty()) afterDelete = snapshots.receive()
                                    assertTrue(afterDelete.isEmpty())
                                    val recurringControls = turns.subscribeControls(recurringRootId).first { it.commands.isNotEmpty() }
                                    assertEquals(
                                        listOf(StableScheduleEvent(recurring.scheduleId, "recurring")),
                                        recurringControls.commands.filterIsInstance<TurnControl.Steer>().flatMap { it.events },
                                    )
                                    assertEquals(1, turns.listControlsWithVersion(rootId).commands.size)
                                } finally {
                                    observer.cancelAndJoin()
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    test("D1 committed Lua reservation with lost receipt and disconnected Redis both fail closed") {
        withFixture(dedicatedRedis = true) { f ->
            HttpClient(CIO).use { client ->
                val nonce = newNonce()
                val bearer = f.operator.plaintextToken
                suspend fun send(n: String) = f.http(client, spawnPath, HttpMethod.Post, bearer = bearer, json = spawnBody, commandNonce = n)
                f.dropAdmissionReceipt.set(true)
                assertUnconfirmed(BusinessErrorCode.UNAVAILABLE, send(nonce))
                assertEquals(1, f.droppedAdmissionReceipts.get())
                val commands = f.redis.connectStrings().async()
                assertEquals("1", commands.get(commandAdmissionKey(f.admissionNamespace, nonce)).awaitRedisCancellable())
                assertUnconfirmed(BusinessErrorCode.COMMAND_ATTEMPT_UNCONFIRMED, send(nonce))
                f.redis.close()
                assertUnconfirmed(BusinessErrorCode.UNAVAILABLE, send(newNonce()))
                assertEquals(200, f.http(client, statePath, bearer = bearer).status.value)
                val directory = body(DirectoryQuery.serializer(), DirectoryQuery(".", ".", "fixture"))
                assertEquals(200, f.http(client, validatePath, HttpMethod.Post, bearer = bearer, json = directory).status.value)
                client.prepareGet(f.baseUrl + turnStatePath) { header(BusinessCsrfHeader, TestBusinessProtocolVersion); bearerAuth(bearer) }.execute { stream ->
                    assertIs<BusinessSseFrame.Value<TurnState>>(
                        stream.bodyAsChannel().nextFrame(BusinessSseEvent.Snapshot, stateSerializer),
                    )
                }
                assertTrue(f.observations.none { it.stage == BusinessStage.Handler && it.operation == GlobalBusinessRoutes.spawnSession.id })
                assertEquals(0, f.accepted.get())
            }
        }
    }

    test("D1 a committed browser revocation with lost HTTP receipt leaves replay 401 Unknown") {
        withFixture { f ->
            HttpClient(CIO).use { client ->
                val cookie = f.login(client)
                val nonce = newNonce()
                val path = "/api/access/browser-sessions/logout-all"
                val request = JdkHttpRequest.newBuilder(URI(f.baseUrl + path)).header("Cookie", cookie)
                    .header("Origin", f.baseUrl).header(BusinessCsrfHeader, TestBusinessProtocolVersion)
                    .header(BusinessCommandNonceHeader, nonce).POST(JdkHttpRequest.BodyPublishers.noBody()).build()
                f.control("drop-logout-all")
                assertFailsWith<IOException> {
                    withContext(Dispatchers.IO) { JdkHttpClient.newHttpClient().use { it.send(request, JdkHttpResponse.BodyHandlers.discarding()) } }
                }
                assertUnconfirmed(BusinessErrorCode.UNAUTHENTICATED, f.http(client, path, HttpMethod.Post,
                    cookie = cookie, origin = f.baseUrl, csrf = true, commandNonce = nonce))
                assertEquals(1, f.observations.count { it.operation == "G07" && it.stage == BusinessStage.Handler })
                assertEquals(1, f.observations.count { it.operation == "G07" && it.stage == BusinessStage.Admission })
            }
        }
    }

    test("QS real HTTP deadline includes stalled handler and never asserts the absence of an effect") {
        withFixture(enableReadOnlyPool = true) { f ->
            HttpClient(CIO).use { client ->
                f.stallSql.set(true)
                val started = TimeSource.Monotonic.markNow()
                val req = body(BusinessRequests.QuerySql.serializer(), BusinessRequests.QuerySql("SELECT count(*) FROM agents"))
                val response = withTimeout(9.seconds) {
                    f.http(client, sqlPath, HttpMethod.Post, bearer = f.operator.plaintextToken, json = req)
                }
                assertError(BusinessErrorCode.DEADLINE_EXCEEDED, response)
                assertTrue(started.elapsedNow() >= 4.5.seconds)
                assertNull(BusinessJson.decode(BusinessError.serializer(), response.bodyAsText()).effect)
                assertTrue(f.observations.any { it.operation == "G46" && it.outcome == BusinessOutcome.Timeout && it.status == 504 })
            }
        }
    }

    test("A51 A53 structured pre/post headers and resume after real partial SSE frame") {
        withFixture { f ->
            HttpClient(CIO).use { client ->
                val bearer = f.operator.plaintextToken
                f.control("before-state-error")
                assertError(BusinessErrorCode.AGENT_NOT_FOUND, f.http(client, turnStatePath, bearer = bearer))
                f.control("after-state-error")
                client.prepareGet(f.baseUrl + turnStatePath) { header(BusinessCsrfHeader, TestBusinessProtocolVersion); bearerAuth(bearer) }.execute { stream ->
                    assertEquals(200, stream.status.value)
                    assertEquals("no-store", stream.headers[HttpHeaders.CacheControl])
                    val source = stream.bodyAsChannel()
                    assertEquals(f.activeState(), assertIs<BusinessSseFrame.Value<TurnState>>(source.nextFrame(BusinessSseEvent.Snapshot, stateSerializer)).value)
                    assertEquals(BusinessErrorCode.AGENT_NOT_FOUND, assertIs<BusinessSseFrame.Error>(source.nextFrame(BusinessSseEvent.Snapshot, stateSerializer)).error.code)
                    assertNull(source.readLineStrict())
                }
                assertError(BusinessErrorCode.OFFSET_OUT_OF_RANGE,
                    f.http(client, contentPath, HttpMethod.Post, bearer = bearer, json = contentRequest(65535uL)))
                assertError(BusinessErrorCode.STREAM_NOT_CURRENT,
                    f.http(client, contentPath, HttpMethod.Post, bearer = bearer, json = contentRequest(flowId = "other")))
                f.control("tear-content")
                suspend fun requestContent(offset: ULong, read: suspend (HttpResponse) -> ULong): ULong =
                    client.preparePost(f.baseUrl + contentPath) {
                        header(BusinessCsrfHeader, TestBusinessProtocolVersion)
                        bearerAuth(bearer)
                        contentType(ContentType.Application.Json)
                        setBody(contentRequest(offset))
                    }.execute(read)
                val nextOffset = requestContent(0uL) { stream ->
                    val source = stream.bodyAsChannel()
                    assertEquals(StreamingContentFrame.Snapshot(FixtureStream.streamingCursor(), 4uL), source.nextContent())
                    assertEquals(StreamingDelta.PartStarted(0u), assertIs<StreamingContentFrame.Delta>(source.nextContent()).delta)
                    val value = assertIs<StreamingContentFrame.Delta>(source.nextContent())
                    assertEquals(FixtureFirstText, assertIs<StreamingDelta.MessageDelta>(value.delta).text)
                    assertEquals("event: snapshot", source.readLineStrict())
                    assertNull(source.readLineStrict()) // no data line or terminating blank line
                    value.cursor.offset + 1uL
                }
                assertEquals(1, f.contentTears.get())
                assertEquals(2uL, nextOffset)
                requestContent(nextOffset) { response ->
                    val source = response.bodyAsChannel()
                    assertEquals(StreamingContentFrame.Snapshot(FixtureStream.streamingCursor(nextOffset), 4uL), source.nextContent())
                    val frame = assertIs<StreamingContentFrame.Delta>(source.nextContent())
                    assertEquals(nextOffset, frame.cursor.offset)
                    assertEquals(FixtureSecondText, assertIs<StreamingDelta.MessageDelta>(frame.delta).text)
                    assertEquals(StreamingDelta.PartEnded(0u), assertIs<StreamingContentFrame.Delta>(source.nextContent()).delta)
                    f.control("retire-content")
                    assertEquals(BusinessErrorCode.STREAM_NOT_CURRENT,
                        assertIs<BusinessSseFrame.Error>(source.nextFrame(BusinessSseEvent.Snapshot, contentSerializer)).error.code)
                    nextOffset
                }
                assertError(BusinessErrorCode.STREAM_NOT_CURRENT,
                    f.http(client, contentPath, HttpMethod.Post, bearer = bearer, json = contentRequest(nextOffset)))
                assertTrue(f.observations.any { it.operation == "A51" && it.stage == BusinessStage.FirstSse })
            }
        }
    }

    test("AUTH-01 register-before-recheck race shuts the exact CLI stream before its first value") {
        withFixture { f ->
            HttpClient(CIO).use { client ->
                coroutineScope {
                    val recheckEntered = CompletableDeferred<Unit>()
                    val attempt = AtomicInteger()
                    f.liveHostHook.set {
                        if (attempt.incrementAndGet() == 2) {
                            recheckEntered.complete(Unit)
                            awaitCancellation()
                        }
                    }
                    val response = async { f.http(client, modelsPath, bearer = f.cli.plaintextToken) }
                    withTimeout(3.seconds) { recheckEntered.await() }
                    assertTrue(f.registry.revokeByCredentialId(f.cli.credentialId))
                    assertError(BusinessErrorCode.UNAUTHENTICATED, withTimeout(3.seconds) { response.await() })
                    val operation = GlobalBusinessRoutes.getProviderCatalogsFlow.id
                    assertTrue(f.observations.none { it.operation == operation && it.stage == BusinessStage.FirstSse })
                    assertTrue(f.observations.any { it.operation == operation && it.outcome == BusinessOutcome.Revoked })
                }
            }
        }
    }

    test("AUTH-01 one authoritative check for two active readers on the same Agent CLI credential") {
        withFixture(listen = false) { f ->
            HttpClient(CIO).use { client ->
                val key = f.cli.plaintextToken
                client.prepareGet(f.baseUrl + turnStatePath) { header(BusinessCsrfHeader, TestBusinessProtocolVersion); bearerAuth(key) }.execute { a ->
                    val sourceA = a.bodyAsChannel()
                    assertIs<BusinessSseFrame.Value<TurnState>>(sourceA.nextFrame(BusinessSseEvent.Snapshot, stateSerializer))
                    client.prepareGet(f.baseUrl + turnStatePath) { header(BusinessCsrfHeader, TestBusinessProtocolVersion); bearerAuth(key) }.execute { b ->
                        val sourceB = b.bodyAsChannel()
                        assertIs<BusinessSseFrame.Value<TurnState>>(sourceB.nextFrame(BusinessSseEvent.Snapshot, stateSerializer))
                        val before = f.revocationChecks.get()
                        f.recheckNow()
                        assertEquals(before + 1, f.revocationChecks.get())
                        assertTrue(f.registry.revokeByCredentialId(f.cli.credentialId))
                        for (source in listOf(sourceA, sourceB)) {
                            assertEquals(BusinessErrorCode.UNAUTHENTICATED,
                                assertIs<BusinessSseFrame.Error>(source.nextFrame(BusinessSseEvent.Snapshot, stateSerializer)).error.code)
                        }
                    }
                }
            }
        }
    }

    test("AUTH-01 active browser logout/password/all, durable device revoke, no notification and hard expiry") {
        withFixture(recheckInterval = 6.seconds, listen = true) { f ->
            HttpClient(CIO).use { client ->
                val keep = f.operator.plaintextToken
                for (action in listOf("logout", "password", "logout-all", "device")) {
                    val device = f.tokens.createToken("fixture-removable")
                    val browser = f.login(client, device.plaintextToken)
                    // Notifications must close the selected Cookie stream while the device not involved
                    // in revocation stays authorized. Deadline is less than the periodic recheck.
                    client.prepareGet(f.baseUrl + turnStatePath) {
                        header(BusinessCsrfHeader, TestBusinessProtocolVersion)
                        header(HttpHeaders.Cookie, browser); header(HttpHeaders.Origin, f.baseUrl)
                    }.execute { stream ->
                        val source = stream.bodyAsChannel()
                        assertIs<BusinessSseFrame.Value<TurnState>>(source.nextFrame(BusinessSseEvent.Snapshot, stateSerializer))
                        when (action) {
                            "logout" -> assertEquals(204, f.http(client, "/api/v1/auth/logout", HttpMethod.Post, cookie = browser, origin = f.baseUrl).status.value)
                            "password" -> {
                                val data = ChangeAccessPassword(FixturePassword, "fixture new clean password")
                                val response = f.http(client, "/api/access/password/change", HttpMethod.Post,
                                    bearer = keep, json = body(ChangeAccessPassword.serializer(), data), commandNonce = newNonce())
                                assertEquals(200, response.status.value)
                                assertContains(response.bodyAsText(), "changed", ignoreCase = true)
                            }
                            "logout-all" -> assertEquals(204, f.http(client, "/api/access/browser-sessions/logout-all",
                                HttpMethod.Post, bearer = keep, commandNonce = newNonce()).status.value)
                            "device" -> assertEquals("true", f.http(client, "/api/access/device-tokens/revoke", HttpMethod.Post,
                                bearer = keep, json = body(BusinessRequests.AccessId.serializer(), BusinessRequests.AccessId(device.record.tokenId)),
                                commandNonce = newNonce()).bodyAsText())
                        }
                        val terminal = withTimeout(4.seconds) { source.nextFrame(BusinessSseEvent.Snapshot, stateSerializer) }
                        assertEquals(BusinessErrorCode.UNAUTHENTICATED, assertIs<BusinessSseFrame.Error>(terminal).error.code)
                        assertEquals(200, f.http(client, statePath, bearer = keep).status.value)
                    }
                }
                val expires = f.tokens.createToken("fixture-expiry", expiresAt = Clock.System.now() + 1.3.seconds)
                client.prepareGet(f.baseUrl + turnStatePath) { header(BusinessCsrfHeader, TestBusinessProtocolVersion); bearerAuth(expires.plaintextToken) }.execute { stream ->
                    val source = stream.bodyAsChannel()
                    assertIs<BusinessSseFrame.Value<TurnState>>(source.nextFrame(BusinessSseEvent.Snapshot, stateSerializer))
                    val end = withTimeout(3.seconds) { source.nextFrame(BusinessSseEvent.Snapshot, stateSerializer) }
                    assertEquals(BusinessErrorCode.UNAUTHENTICATED, assertIs<BusinessSseFrame.Error>(end).error.code)
                    assertTrue(f.observations.any { it.outcome == BusinessOutcome.Expired })
                }
            }
        }
        withFixture(recheckInterval = 350.milliseconds, listen = false) { f ->
            HttpClient(CIO).use { client ->
                val bearer = f.operator.plaintextToken
                client.prepareGet(f.baseUrl + turnStatePath) { header(BusinessCsrfHeader, TestBusinessProtocolVersion); bearerAuth(bearer) }.execute { stream ->
                    val source = stream.bodyAsChannel()
                    assertIs<BusinessSseFrame.Value<TurnState>>(source.nextFrame(BusinessSseEvent.Snapshot, stateSerializer))
                    // Direct store update intentionally bypasses the in-process on-revoked callback.
                    assertTrue(withContext(f.database.ioDispatcher) { f.tokens.revokeToken(f.operator.record.tokenId) })
                    val end = withTimeout(3.seconds) { source.nextFrame(BusinessSseEvent.Snapshot, stateSerializer) }
                    assertEquals(BusinessErrorCode.UNAUTHENTICATED, assertIs<BusinessSseFrame.Error>(end).error.code)
                    assertError(BusinessErrorCode.UNAUTHENTICATED, f.http(client, statePath, bearer = bearer))
                }
            }
        }
    }

    test("SSE credential N/N+1 returns 429 while another credential opens; disconnect frees a slot") {
        withFixture(perCredential = 2, perInstance = 4) { f ->
            HttpClient(CIO).use { client ->
                val bearer = f.operator.plaintextToken
                val other = f.tokens.createToken("fixture-other-credential").plaintextToken
                coroutineScope {
                    val same = List(2) { holdModels(f, client, bearer) }
                    same.forEach { withTimeout(5.seconds) { it.second.await() } }
                    f.expectSseBusy(client, bearer, BusinessSseLimitReason.CredentialFull)
                    val unrelated = holdModels(f, client, other)
                    withTimeout(5.seconds) { unrelated.second.await() }
                    same.first().first.cancelAndJoin()
                    eventually { f.subscriptions.snapshot().open == 2 }
                    val replacement = holdModels(f, client, bearer)
                    withTimeout(5.seconds) { replacement.second.await() }
                    (same + unrelated + replacement).forEach { it.first.cancelAndJoin() }
                    eventually { f.subscriptions.isIdle() }
                }
            }
        }
    }

    test("SSE instance N/N+1 returns 429 while unary calls remain usable; disconnect frees a slot") {
        withFixture(perCredential = 2, perInstance = 3) { f ->
            HttpClient(CIO).use { client ->
                val bearers = listOf(f.operator.plaintextToken) +
                    List(3) { f.tokens.createToken("fixture-instance-$it").plaintextToken }
                coroutineScope {
                    val streams = bearers.take(3).map { holdModels(f, client, it) }
                    streams.forEach { withTimeout(5.seconds) { it.second.await() } }
                    f.expectSseBusy(client, bearers.last(), BusinessSseLimitReason.InstanceFull)
                    assertEquals(200, f.http(client, "/api/providers/catalogs", bearer = bearers.last()).status.value)
                    streams.first().first.cancelAndJoin()
                    eventually { f.subscriptions.snapshot().open == 2 }
                    val replacement = holdModels(f, client, bearers.last())
                    withTimeout(5.seconds) { replacement.second.await() }
                    (streams + replacement).forEach { it.first.cancelAndJoin() }
                    eventually { f.subscriptions.isIdle() }
                }
            }
        }
    }

    test("SSE encoded-frame budget can be exhausted and reclaimed independently of the stream caps") {
        val budget = 1024
        withFixture(frameBudget = budget, perCredential = 2, perInstance = 4) { f ->
            HttpClient(CIO).use { client ->
                val bearer = f.operator.plaintextToken
                // Stand in for an encoded frame whose write is still in progress. Avoid relying
                // on kernel buffering to hit this particular budget boundary.
                f.subscriptions.reserveFrame(budget).use {
                    f.expectSseBusy(client, bearer, BusinessSseLimitReason.FrameBudget)
                    assertEquals(0, f.subscriptions.snapshot().open)
                    assertEquals(budget, f.subscriptions.snapshot().inFlightBytes)
                }
                coroutineScope {
                    val reopened = holdModels(f, client, bearer)
                    withTimeout(5.seconds) { reopened.second.await() }
                    reopened.first.cancelAndJoin()
                }
                eventually { f.subscriptions.isIdle() }
                assertEquals(budget, f.subscriptions.snapshot().peakInFlightBytes)
            }
        }
    }

    test("SSE real HTTP/1.1 slow reader loses only its stream") {
        withFixture(timing = BusinessIoTiming(keepalive = 150.milliseconds, write = 800.milliseconds)) { f ->
            HttpClient(CIO).use { client ->
                val bearer = f.operator.plaintextToken
                client.prepareGet(f.baseUrl + modelsPath) { header(BusinessCsrfHeader, TestBusinessProtocolVersion); bearerAuth(bearer) }.execute { good ->
                    val source = good.bodyAsChannel()
                    source.nextFrame(BusinessSseEvent.Snapshot, GlobalBusinessRoutes.getProviderCatalogsFlow.responseSerializer)
                    assertTrue(f.control("slow-state"))
                    withContext(Dispatchers.IO) {
                        val port = URI.create(f.baseUrl).port
                        Socket().use { socket ->
                            socket.receiveBufferSize = 1024
                            socket.connect(InetSocketAddress("127.0.0.1", port), 2_000)
                            socket.getOutputStream().write(("GET $turnStatePath HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n" +
                                "$BusinessCsrfHeader: $TestBusinessProtocolVersion\r\n" +
                                "Authorization: Bearer $bearer\r\n\r\n").encodeToByteArray())
                            socket.getOutputStream().flush()
                            // Do not consume the 12 MiB response on this connection.
                            eventually { f.subscriptions.snapshot().inFlightBytes > 0 }
                            assertEquals(200, f.http(client, "/api/providers/catalogs", bearer = bearer).status.value)
                            eventually(10.seconds) {
                                f.observations.any { it.operation == "A51" && it.sseLimit == BusinessSseLimitReason.SlowWriter }
                            }
                            eventually { f.subscriptions.snapshot().let { it.open == 1 && it.pending == 0 && it.inFlightBytes == 0 } }
                            withTimeout(3.seconds) { assertEquals(": keepalive", source.readLineStrict()) }
                            assertTrue(f.control("restore-state"))
                            client.prepareGet(f.baseUrl + turnStatePath) { header(BusinessCsrfHeader, TestBusinessProtocolVersion); bearerAuth(bearer) }.execute { result ->
                                assertIs<BusinessSseFrame.Value<TurnState>>(result.bodyAsChannel().nextFrame(BusinessSseEvent.Snapshot, stateSerializer))
                            }
                        }
                    }
                }
                eventually { f.subscriptions.isIdle() }
            }
        }
    }

    test("multiplexed SSE serves 10+ concurrent streams and unary calls under 3-connection HTTP/1.1 cap and perCredential = 1") {
        withFixture(perCredential = 1) { f ->
            val bearer = f.operator.plaintextToken
            withBearerBusinessHttpClient(
                baseUrl = f.baseUrl,
                token = bearer,
                protocolVersion = TestBusinessProtocolVersion,
                createClient = { cfg ->
                    HttpClient(CIO) {
                        engine {
                            maxConnectionsCount = 3
                            endpoint {
                                maxConnectionsPerRoute = 3
                            }
                        }
                        cfg()
                    }
                },
                multiplexSubscriptions = true,
            ) { http ->
                // Open 10 concurrent long-lived subscriptions while capped at 3 total HTTP/1.1 connections and 1 SSE lease.
                val ready = List(8) { CompletableDeferred<Long>() }
                val stateReady = CompletableDeferred<TurnState>()
                val modelsReady = CompletableDeferred<Int>()
                val subJobs = buildList {
                    for (idx in 0 until 8) {
                        add(launch {
                            http.snapshots(
                                GlobalBusinessRoutes.unifiedSessionCatalogNonce,
                                Unit,
                                Unit,
                            ).collect { nonce ->
                                ready[idx].complete(nonce)
                            }
                        })
                    }
                    add(launch {
                        http.snapshots(
                            StatelessAgentRoutes.turnState,
                            BusinessParameters.Agent(FixtureAgent),
                            Unit,
                        ).collect { snap ->
                            stateReady.complete(snap)
                        }
                    })
                    add(launch {
                        http.snapshots(
                            GlobalBusinessRoutes.getProviderCatalogsFlow,
                            Unit,
                            Unit,
                        ).collect { list ->
                            modelsReady.complete(list.size)
                        }
                    })
                }
                try {
                    withTimeout(5.seconds) {
                        assertEquals(List(8) { FixtureNonce }, ready.map { it.await() })
                        assertEquals(f.activeState(), stateReady.await())
                        assertEquals(0, modelsReady.await())

                        // Unary calls still succeed immediately without deadlocking on the 3-connection pool.
                        assertEquals(emptyList(), http.unary(GlobalBusinessRoutes.getProviderCatalogs, Unit, Unit))
                        assertIs<DirectoryValidationResult.Directory>(
                            http.unary(GlobalBusinessRoutes.validateDirectory, Unit, DirectoryQuery(".", ".", "fixture")),
                        )

                        // SubError on a missing agent is isolated and does not tear down the multiplexed stream.
                        val notFound = runCatching {
                            var received: TurnState? = null
                            http.snapshots(
                                StatelessAgentRoutes.turnState,
                                BusinessParameters.Agent(AgentId(999)),
                                Unit,
                            ).collect { received = it }
                            received
                        }.exceptionOrNull()
                        assertIs<io.github.stream29.kodex.backend.http.BusinessCallException>(notFound)

                        // Ordered content frames share the same mux connection as the ten live snapshots.
                        val content = http.snapshots(
                            StatelessAgentRoutes.streamingContent, BusinessParameters.Agent(FixtureAgent), FixtureStream.streamingCursor(),
                        ).take(5).toList()
                        assertEquals(listOf(0uL, 1uL, 2uL, 3uL),
                            content.filterIsInstance<StreamingContentFrame.Delta>().map { it.cursor.offset })
                        assertEquals(FixtureFirstText + FixtureSecondText,
                            content.filterIsInstance<StreamingContentFrame.Delta>().map { it.delta }
                                .filterIsInstance<StreamingDelta.MessageDelta>().joinToString("") { it.text })
                    }
                } finally {
                    subJobs.forEach { it.cancel() }
                }
            }
        }
    }
}

private fun <T> body(serializer: KSerializer<T>, input: T) = BusinessJson.encode(serializer, input)
private fun newNonce(millis: Long = System.currentTimeMillis()) = "$millis.${UUID.randomUUID()}"

private fun FrontendHttpFixture.seedScheduleSessions() {
    database.transaction {
        val config = """'{"type":"responses","providerId":"test-provider","model":"test-model"}'::jsonb"""
        exec("INSERT INTO agents (agent_id, root_agent_id, cwd_environment, cwd_path, provider_config) " +
            "VALUES (37, 37, 'fixture', '/work', $config), (38, 38, 'fixture', '/work', $config)")
        exec("INSERT INTO sessions (root_agent_id) VALUES (37), (38)")
    }
}
private val spawnBody = body(SessionSpawnRequest.serializer(),
    SessionSpawnRequest(source = SessionSpawnSource(FixtureAgent, "fixture-invocation")))

private suspend fun ByteReadChannel.nextContent(): StreamingContentFrame =
    assertIs<BusinessSseFrame.Value<StreamingContentFrame>>(nextFrame(BusinessSseEvent.Snapshot, contentSerializer)).value

private suspend fun FrontendHttpFixture.http(
    client: HttpClient, path: String, method: HttpMethod = HttpMethod.Get, bearer: String? = null,
    cookie: String? = null, origin: String? = null, csrf: Boolean = true,
    fetchSite: String? = null, json: String? = null, commandNonce: String? = null, configure: HttpRequestBuilder.() -> Unit = {},
): HttpResponse = client.request(baseUrl + path) {
    this.method = method
    bearer?.let { bearerAuth(it) }
    cookie?.let { header(HttpHeaders.Cookie, it) }
    origin?.let { header(HttpHeaders.Origin, it) }
    fetchSite?.let { header("Sec-Fetch-Site", it) }
    if (csrf) header(BusinessCsrfHeader, TestBusinessProtocolVersion)
    commandNonce?.let { header(BusinessCommandNonceHeader, it) }
    json?.let {
        header(HttpHeaders.ContentType, ContentType.Application.Json)
        setBody(it)
    }
    configure()
}

private suspend fun FrontendHttpFixture.login(client: HttpClient, bearer: String = operator.plaintextToken): String {
    val response = http(client, "/api/v1/auth/login", HttpMethod.Post, origin = baseUrl, json = """{"token":"$bearer"}""")
    assertEquals(200, response.status.value)
    return assertNotNull(response.headers[HttpHeaders.SetCookie]).substringBefore(';')
}

private suspend fun assertError(expected: BusinessErrorCode, response: HttpResponse): BusinessError {
    assertEquals(expected.status, response.status.value)
    assertEquals("no-store", response.headers[HttpHeaders.CacheControl])
    val err = BusinessJson.decode(BusinessError.serializer(), response.bodyAsText())
    assertEquals(expected, err.code)
    assertEquals(response.headers[HttpHeaders.XRequestId], err.requestId)
    return err
}

private suspend fun assertUnconfirmed(expected: BusinessErrorCode, response: HttpResponse) {
    assertEquals(BusinessEffect.Unknown, assertError(expected, response).effect)
}

private suspend fun <T> ByteReadChannel.nextFrame(event: BusinessSseEvent, serializer: KSerializer<T>): BusinessSseFrame<T> =
    withTimeout(8.seconds) {
        while (true) {
            val lines = StringBuilder()
            while (true) {
                val line = readLineStrict() ?: error("SSE ended before a complete event")
                lines.append(line).append('\n')
                if (line.isEmpty()) break
            }
            BusinessSse.decodeFrame(lines.toString().encodeToByteArray(), event, serializer)?.let { return@withTimeout it }
        }
        error("Unreachable")
    }

private fun chunked(text: String) = object : OutgoingContent.WriteChannelContent() {
    override val contentType = ContentType.Application.Json
    override suspend fun writeTo(channel: ByteWriteChannel) { channel.writeFully(text.encodeToByteArray()) }
}

private suspend fun eventually(timeout: kotlin.time.Duration = 4.seconds, done: () -> Boolean) = withTimeout(timeout) {
    while (!done()) delay(10.milliseconds)
}

internal fun CloudBusinessSubscriptions.isIdle(): Boolean =
    snapshot().let { it.pending == 0 && it.open == 0 && it.inFlightBytes == 0 }

private fun CoroutineScope.holdModels(f: FrontendHttpFixture, client: HttpClient, bearer: String) =
    CompletableDeferred<Unit>().let { ready ->
        launch {
            client.prepareGet(f.baseUrl + modelsPath) { header(BusinessCsrfHeader, TestBusinessProtocolVersion); bearerAuth(bearer) }.execute { stream ->
                assertEquals(200, stream.status.value)
                assertIs<BusinessSseFrame.Value<*>>(
                    stream.bodyAsChannel().nextFrame(BusinessSseEvent.Snapshot, GlobalBusinessRoutes.getProviderCatalogsFlow.responseSerializer),
                )
                ready.complete(Unit)
                awaitCancellation()
            }
        } to ready
    }

private suspend fun FrontendHttpFixture.expectSseBusy(client: HttpClient, bearer: String, reason: BusinessSseLimitReason) {
    val response = http(client, modelsPath, bearer = bearer)
    assertError(BusinessErrorCode.BUSY, response)
    assertFalse(response.headers[HttpHeaders.ContentType].orEmpty().startsWith("text/event-stream"))
    assertTrue(observations.any { it.requestId == response.headers[HttpHeaders.XRequestId] && it.sseLimit == reason })
}
