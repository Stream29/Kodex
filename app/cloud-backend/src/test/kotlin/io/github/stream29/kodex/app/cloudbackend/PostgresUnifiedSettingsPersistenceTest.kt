@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentSql
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentSqlError
import io.github.stream29.kodex.mcp.contract.McpOAuthClient
import io.github.stream29.kodex.mcp.contract.McpOAuthConfiguration.Initialized
import io.github.stream29.kodex.mcp.contract.McpSecret
import io.github.stream29.kodex.mcp.contract.McpServerConfiguration.StreamableHttp
import io.github.stream29.kodex.utils.redis.RedisConnectionConfig
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import java.util.concurrent.atomic.AtomicInteger
import io.github.stream29.kodex.app.settings.contract.ToolRoutingSettings
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.cli.settings.UnifiedSettings
import io.github.stream29.kodex.cli.settings.UnifiedSettingsStore
import io.github.stream29.kodex.rpc.models.CliFrontendSettings
import io.github.stream29.kodex.rpc.models.NotificationHook
import io.github.stream29.kodex.rpc.models.NotificationHookType
import io.github.stream29.kodex.rpc.server.defaultBackendSettings
import kotlinx.coroutines.withTimeout
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

val postgresUnifiedSettingsPersistenceTest by testSuite(
    compartment = { CloudStorageConcurrentCompartment },
) {
    val adminPool = testFixture { openCloudPostgresAdminPool() } closeWith { closeAsync() }

    val redis = testFixture { openCloudSharedRedis() } closeWith { closeAsync() }

    test("empty reads are pure and concurrent insert and update each admit one writer, including ABA") {
        withIsolatedCloudStorage(adminPool(), redis(), prefix = "settings_cas") { lease ->
            val first = PostgresUnifiedSettingsPersistence(lease.database, lease.redis, lease.commandAdmissionNamespace)
            val second = PostgresUnifiedSettingsPersistence(lease.database, lease.redis, lease.commandAdmissionNamespace)
            val defaults = UnifiedSettings(defaultBackendSettings(), CliFrontendSettings())
            assertEquals(defaults, first.load(defaults))
            assertNull(second.read())
            suspend fun race(value: UnifiedSettings) = coroutineScope {
                val a = async { first.save(value) }
                val b = async { second.save(value) }
                assertEquals(listOf(value.revision + 1), listOfNotNull(a.await(), b.await()))
            }
            race(defaults)
            val old = first.load(defaults)
            race(old.copy(backend = old.backend.copy(toolRouting = ToolRoutingSettings(webSearchProviderId = "fixture"))))
            assertEquals(3L, second.save(old.copy(revision = 2)))
            assertNull(first.save(old))
            assertEquals(old.copy(revision = 3), first.read())
        }
    }

    test("Postgres cloud_settings persists both projections, adopts a conflicting revision and denies read-only SQL") {
        withTimeout(45.seconds) {
            withIsolatedCloudStorage(adminPool(), redis(), prefix = "settings", enableReadOnlyPool = true) { lease ->
                val database = lease.database
                val persistence = PostgresUnifiedSettingsPersistence(database, lease.redis, lease.commandAdmissionNamespace)
                val defaults = defaultBackendSettings()
                val store = UnifiedSettingsStore.open(persistence, defaults)
                assertEquals(defaults, store.current.backend)
                assertEquals(CliFrontendSettings(), store.current.frontend)

                val backendHook = NotificationHook(
                    name = "notify",
                    types = NotificationHookType.entries.toSet(),
                    command = "/home/stream/.kodex/hooks/notify",
                    environmentId = "thinkpad-ubuntu",
                )
                val frontendHook = NotificationHook(
                    name = "notify",
                    types = setOf(NotificationHookType.StopUnhandledError),
                    command = "/home/stream/.kodex/hooks/notify",
                    environmentId = "thinkpad-ubuntu",
                )
                assertTrue(
                    store.backendStore.compareAndSet(
                        store.current.backend,
                        store.current.backend.copy(hooks = listOf(backendHook)),
                    ),
                )
                assertTrue(
                    store.compareAndSetFrontend(
                        store.current.frontend,
                        store.current.frontend.copy(newLineKey = NewLineKey.Enter, hooks = listOf(frontendHook)),
                    ),
                )

                // Reopening a fresh store loads the persisted PostgreSQL row without touching local files.
                val reopened = UnifiedSettingsStore.open(persistence, defaults)
                assertEquals(listOf(backendHook), reopened.current.backend.hooks)
                assertEquals(listOf(frontendHook), reopened.current.frontend.hooks)
                assertEquals(NewLineKey.Enter, reopened.current.frontend.newLineKey)

                val external = reopened.current.copy(
                    backend = reopened.current.backend.copy(
                        toolRouting = ToolRoutingSettings(webSearchProviderId = "cred-from-db"),
                    ),
                    frontend = reopened.current.frontend,
                )
                assertEquals(3L, persistence.save(external))
                assertFalse(store.backendStore.compareAndSet(store.current.backend, defaults))
                assertEquals("cred-from-db", store.current.backend.toolRouting.webSearchProviderId)

                // Read-only Agent SQL role cannot read cloud_settings (contains MCP credentials).
                val roSql = PostgresAgentSql(database)
                val rejected = roSql.query("SELECT * FROM cloud_settings")
                assertEquals(PostgresAgentSqlError.DENIED, rejected.error?.code)
                assertNull(rejected.rows)
            }
        }
    }

    test("two replicas share one exchange, tolerate CAS races, and refresh again with an unchanged refresh token") {
        withTimeout(30.seconds) {
            withIsolatedCloudStorage(adminPool(), redis(), prefix = "settings_refresh") { lease ->
                SharedRedisClient.open(RedisConnectionConfig(lease.redisUri)).use { peerRedis ->
                    coroutineScope {
                        val namespace = lease.commandAdmissionNamespace
                        val first = PostgresUnifiedSettingsPersistence(lease.database, lease.redis, namespace)
                        val second = PostgresUnifiedSettingsPersistence(lease.database, peerRedis, namespace)
                        val old = Initialized(
                            client = McpOAuthClient(clientId = "fixture"),
                            resolvedAuthorizationEndpoint = "https://fixture.test/authorize",
                            resolvedTokenEndpoint = "https://fixture.test/token",
                            accessToken = McpSecret("old"),
                            refreshToken = McpSecret("stable"),
                        )
                        val server = StreamableHttp(url = "https://fixture.test/mcp", oauth = old)
                        val defaults = defaultBackendSettings().copy(mcpServers = mapOf("example" to server))
                        val winner = UnifiedSettingsStore.open(first, defaultBackendSettings())
                        assertEquals(1L, first.save(UnifiedSettings(defaults, CliFrontendSettings())))
                        val peer = UnifiedSettingsStore.open(second, defaults)
                        val calls = AtomicInteger()
                        val started = CompletableDeferred<Unit>()
                        val release = CompletableDeferred<Unit>()
                        suspend fun refresh(expected: Initialized): Initialized? =
                            PostgresMcpRefresh(first).coordinate("example", expected) {
                                val fresh = expected.copy(accessToken = McpSecret("new-${calls.incrementAndGet()}"))
                                started.complete(Unit)
                                release.await()
                                winner.backendStore.update { current ->
                                    assertEquals(expected, (current.mcpServers["example"] as? StreamableHttp)?.oauth)
                                    current.copy(mcpServers = mapOf("example" to server.copy(oauth = fresh)))
                                }
                                fresh
                            }
                        val observer = launch { peer.observeRevisions() }
                        try {
                            val owner = async { refresh(old) }
                            started.await()
                            val waiter = async {
                                PostgresMcpRefresh(second).coordinate("example", old) { error("duplicate exchange") }
                            }
                            val snapshot = checkNotNull(second.read())
                            assertEquals(2L, second.save(snapshot.copy(
                                backend = snapshot.backend.copy(toolRouting = ToolRoutingSettings(webSearchProviderId = "other")),
                            )))
                            release.complete(Unit)
                            val fresh = checkNotNull(owner.await())
                            assertEquals(fresh, waiter.await())
                            assertEquals(fresh, refresh(old))
                            assertEquals(1, calls.get())
                            val next = checkNotNull(refresh(fresh))
                            assertEquals(2, calls.get())
                            assertEquals(old.refreshToken, next.refreshToken)
                            val observed = peer.backendSettings.first { (it.mcpServers["example"] as StreamableHttp).oauth == next }
                            assertEquals("other", observed.toolRouting.webSearchProviderId)
                            assertEquals(4L, peer.current.revision)
                            val late = old.copy(accessToken = McpSecret("prior"))
                            assertEquals(next, PostgresMcpRefresh(second).coordinate("example", late) { error("duplicate exchange") })
                            assertEquals(4L, first.read()?.revision)
                            assertFailsWith<IllegalStateException> {
                                PostgresMcpRefresh(first).coordinate("example", next) {
                                    next.copy(accessToken = McpSecret("not-saved"))
                                }
                            }
                            assertFailsWith<IllegalStateException> {
                                PostgresMcpRefresh(second).coordinate("example", next) { calls.incrementAndGet(); next }
                            }
                            assertEquals(2, calls.get())
                        } finally {
                            observer.cancelAndJoin()
                        }
                    }
                }
            }
        }
    }
}
