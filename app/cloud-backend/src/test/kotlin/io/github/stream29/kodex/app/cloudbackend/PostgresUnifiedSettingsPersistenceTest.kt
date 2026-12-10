@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.disable
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentSql
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentSqlError
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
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
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

val postgresUnifiedSettingsPersistenceTest by testSuite(
    compartment = { TestCompartment.RealTime },
    testConfig = if (System.getenv("KODEX_TEST_CLOUD_PG_HOST") == null) TestConfig.disable() else TestConfig,
) {
    test("legacy credential migration leaves a nested Responses preference and disabled routes intact") {
        withFrontendHttpFixture(listen = false) { fix ->
            val persistence = PostgresUnifiedSettingsPersistence(fix.database)
            val defaults = UnifiedSettings(defaultBackendSettings(), CliFrontendSettings())
            persistence.load(defaults)
            fix.database.transaction {
                exec("""UPDATE cloud_settings SET backend_json = (
                    backend_json::jsonb || '{"activeCredentialId":null,"toolRouting":{},"newSession":{
                        "providerConfig":{"type":"responses","providerId":"explicit","model":"fixture"}}}'::jsonb
                    )::text""")
            }
            val nested = persistence.load(defaults)
            assertEquals("explicit", assertIs<AgentProviderSelection.Responses>(nested.backend.newSession.providerConfig).providerId)
            assertEquals(ToolRoutingSettings(), nested.backend.toolRouting)
            assertEquals(nested, persistence.load(defaults))
        }
    }

    test("Postgres cloud_settings initializes defaults, persists CAS updates, reloads, and denies read-only SQL") {
        withTimeout(45.seconds) {
            withFrontendHttpFixture(listen = false) { fix ->
                val persistence = PostgresUnifiedSettingsPersistence(fix.database)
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

                // External DB write is picked up by readCandidate + acceptReload.
                val external = UnifiedSettings(
                    backend = reopened.current.backend.copy(
                        toolRouting = ToolRoutingSettings(webSearchProviderId = "cred-from-db"),
                    ),
                    frontend = reopened.current.frontend,
                )
                persistence.save(external)
                val candidate = store.readCandidate()
                assertEquals("cred-from-db", candidate.backend.toolRouting.webSearchProviderId)
                assertTrue(store.acceptReload(store.current, candidate) { _, _ -> })
                assertEquals("cred-from-db", store.current.backend.toolRouting.webSearchProviderId)

                // Read-only Agent SQL role cannot read cloud_settings (contains MCP credentials).
                val roSql = PostgresAgentSql(fix.database)
                val rejected = roSql.query("SELECT * FROM cloud_settings")
                assertEquals(PostgresAgentSqlError.DENIED, rejected.error?.code)
                assertNull(rejected.rows)
            }
        }
    }
}
