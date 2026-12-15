package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.cli.settings.UnifiedSettings
import io.github.stream29.kodex.cli.settings.UnifiedSettingsPersistence
import io.github.stream29.kodex.mcp.contract.McpClientState
import io.github.stream29.kodex.mcp.contract.McpOAuthClient
import io.github.stream29.kodex.mcp.contract.McpOAuthConfiguration.Initialized
import io.github.stream29.kodex.mcp.contract.McpSecret
import io.github.stream29.kodex.mcp.contract.McpServerConfiguration.StreamableHttp
import io.github.stream29.kodex.openai.ModelsResponse
import io.github.stream29.kodex.openai.client.contract.OpenAiModelCatalogFetchResult
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.rpc.models.CliFrontendSettings
import io.github.stream29.kodex.rpc.server.defaultBackendSettings
import io.github.stream29.kodex.rpc.server.withBackendServicesWithPersistence
import io.github.stream29.kodex.utils.redis.RedisPubSubBus
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.jetty.jakarta.Jetty
import io.ktor.server.request.receiveParameters
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

val postgresMcpRefreshHttpTest by testSuite(compartment = { CloudStorageConcurrentCompartment }) {
    val adminPool = testFixture { openCloudPostgresAdminPool() } closeWith { closeAsync() }
    val redis = testFixture { openCloudSharedRedis() } closeWith { closeAsync() }

    test("concurrent HTTP 401s share one exchange per access token and retry only the PG merge") {
        withTimeout(60.seconds) {
            withIsolatedCloudStorage(adminPool(), redis(), prefix = "mcp_refresh") { lease ->
                withRefreshPeer { origin, active ->
                    val db = PostgresUnifiedSettingsPersistence(lease.database)
                    val initial = Initialized(
                        client = McpOAuthClient(clientId = "fixture"),
                        resolvedAuthorizationEndpoint = "$origin/authorize",
                        resolvedTokenEndpoint = "$origin/token",
                        accessToken = McpSecret("access-0"),
                        refreshToken = McpSecret("stable"),
                    )
                    val server = StreamableHttp("$origin/mcp", oauth = initial)
                    val settings = defaultBackendSettings().copy(mcpServers = mapOf("probe" to server))
                    assertEquals(1L, db.save(UnifiedSettings(settings, CliFrontendSettings())))

                    suspend fun round(index: Int, conflicts: Int, expectedCas: List<Long?>, replay: Boolean = false) {
                        val wave = RefreshWave(index)
                        active.set(wave)
                        val old = initial.copy(accessToken = McpSecret("access-$index"))
                        val before = checkNotNull(db.read())
                        val committed = expectedCas.lastOrNull() != null
                        val results = CopyOnWriteArrayList<Long?>()
                        val writes = AtomicInteger()
                        val states = coroutineScope {
                            // Run the competing commit outside the claimant's coroutine context.
                            val writer = this
                            suspend fun compete(revision: Long) {
                                if (writes.incrementAndGet() > conflicts) return
                                writer.async {
                                    val current = checkNotNull(db.read())
                                    assertEquals(revision, current.revision)
                                    val backend = current.backend
                                    val probe = backend.mcpServers.getValue("probe") as StreamableHttp
                                    val edited = probe.copy(description = "peer-$revision")
                                    val next = backend.copy(mcpServers = backend.mcpServers + ("probe" to edited))
                                    assertEquals(revision + 1, db.save(current.copy(backend = next)))
                                }.await()
                            }
                            List(2) {
                                async { lease.refreshReplica(results, ::compete) }
                            }.awaitAll()
                        }
                        assertEquals(2, wave.rejected.get())
                        assertEquals(if (replay) 0 else 1, wave.exchanges.get())
                        assertEquals(expectedCas, results.toList())
                        val after = checkNotNull(db.read())
                        val expected = if (committed) old.copy(accessToken = McpSecret("access-${index + 1}")) else old
                        val probe = after.backend.mcpServers.getValue("probe") as StreamableHttp
                        assertEquals(expected, probe.oauth)
                        assertEquals(before.revision + expectedCas.size, after.revision)
                        val marker = if (conflicts == 0) before.backend.mcpServers.getValue("probe").description
                            else "peer-${before.revision + conflicts - 1}"
                        assertEquals(marker, probe.description)
                        if (committed) {
                            assertEquals(listOf(McpClientState.Healthy, McpClientState.Healthy), states)
                            assertEquals(2, wave.accepted.get())
                            // No bus: a late COMMITTED contender must return the PG value without subscribing.
                            assertEquals(expected, PostgresMcpRefresh(db).coordinate("probe", old) { error("late exchange") })
                        } else {
                            states.forEach { assertIs<McpClientState.Failed>(it) }
                            assertEquals(0, wave.accepted.get())
                        }
                    }

                    round(0, conflicts = 2, expectedCas = listOf(null, null, 4L))
                    round(1, conflicts = 0, expectedCas = listOf(5L))
                    round(2, conflicts = 3, expectedCas = listOf(null, null, null))
                    // Both replicas restart with the same rejected credential after the exhausted merge.
                    round(2, conflicts = 0, expectedCas = emptyList(), replay = true)
                }
            }
        }
    }
}

private suspend fun IsolatedCloudStorageLease.refreshReplica(
    results: MutableList<Long?>,
    beforeRefreshSave: suspend (Long) -> Unit,
): McpClientState = RedisPubSubBus(redis).use { bus ->
    val pg = PostgresUnifiedSettingsPersistence(database, redis, bus, commandAdmissionNamespace)
    val bridge = CloudEnvironmentRuntimeBridge(dispatcher = database.ioDispatcher, sharedRedis = redis)
    withBackendServicesWithPersistence(
        settingsPersistence = object : UnifiedSettingsPersistence by pg {
            override suspend fun save(value: UnifiedSettings): Long? {
                if (currentCoroutineContext()[RefreshClaim] == null) return pg.save(value)
                beforeRefreshSave(value.revision)
                return pg.save(value).also { results.add(it) }
            }
        },
        mcpRuntime = bridge.cloudMcpRuntime(PostgresDeviceTokenStore(database), pg),
        createClient = { mockOpenAiClient { fetchModelCatalog { OpenAiModelCatalogFetchResult.Success(ModelsResponse(emptyList())) } } },
        turnStore = InMemoryTurnStore(),
        providerRepository = PostgresProviderRepository(database),
        createPersistence = { owner, deps, admission ->
            createPostgresBackendPersistence(owner, database, deps, admission, environmentBridge = bridge)
        },
    ) { services ->
        val servers = services.global.getMcpServersFlow().first { snapshot ->
            snapshot.any {
                it.serverName == "probe" && (it.connection is McpClientState.Failed ||
                    (it.connection == McpClientState.Healthy && it.toolCount == 1))
            }
        }
        checkNotNull(servers.single { it.serverName == "probe" }.connection)
    }
}

private class RefreshWave(val index: Int) {
    val rejected = AtomicInteger()
    val accepted = AtomicInteger()
    val exchanges = AtomicInteger()
    val bothArrived = CompletableDeferred<Unit>()
}

/** Gate only initialize; the existing isolated peer handles the entire MCP protocol. */
private suspend fun withRefreshPeer(block: suspend (String, AtomicReference<RefreshWave>) -> Unit) {
    withGlobalMcpTestPeer { peer ->
        HttpClient(OkHttp).use { upstream ->
            val active = AtomicReference<RefreshWave>()
            val issuer = embeddedServer(Jetty, configure = {
                configureCloudJetty()
                connector { host = "127.0.0.1"; port = 0 }
            }) {
                routing {
                    post("/token") {
                        val wave = active.get()
                        wave.exchanges.incrementAndGet()
                        val form = call.receiveParameters()
                        check(form["grant_type"] == "refresh_token" && form["refresh_token"] == "stable")
                        check(form["client_id"] == "fixture")
                        call.respondText(
                            """{"access_token":"access-${wave.index + 1}","token_type":"Bearer"}""",
                            ContentType.Application.Json,
                        )
                    }
                    post("/mcp") {
                        val body = call.receiveText()
                        if (Json.parseToJsonElement(body).jsonObject.getValue("method").jsonPrimitive.content == "initialize") {
                            val wave = active.get()
                            val bearer = call.request.headers[HttpHeaders.Authorization]
                            if (bearer == "Bearer access-${wave.index}") {
                                if (wave.rejected.incrementAndGet() == 2) wave.bothArrived.complete(Unit)
                                withTimeout(15.seconds) { wave.bothArrived.await() }
                                call.respondText("expired", status = HttpStatusCode.Unauthorized)
                                return@post
                            }
                            check(bearer == "Bearer access-${wave.index + 1}")
                            wave.accepted.incrementAndGet()
                        }
                        val reply = upstream.post(peer.url) {
                            contentType(ContentType.Application.Json)
                            setBody(body)
                        }
                        call.respondText(reply.bodyAsText(), ContentType.Application.Json, reply.status)
                    }
                }
            }
            issuer.startSuspend(wait = false)
            try {
                block("http://127.0.0.1:${issuer.engine.resolvedConnectors().single().port}", active)
            } finally {
                withContext(NonCancellable) { issuer.stopSuspend(gracePeriodMillis = 0, timeoutMillis = 2_000) }
            }
        }
    }
}
