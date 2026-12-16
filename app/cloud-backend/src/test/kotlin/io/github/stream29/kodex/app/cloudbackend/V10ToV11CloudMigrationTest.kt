package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.agentstorage.postgres.ensureKodexPostgresSchema
import io.github.stream29.kodex.agentstorage.postgres.requireKodexPostgresSchema
import io.github.stream29.kodex.app.settings.contract.ProviderHealth
import io.github.stream29.kodex.app.settings.contract.ProviderImageModelPatch
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.app.settings.contract.ToolRoutingSettings
import io.github.stream29.kodex.app.settings.contract.UpdateProviderRequest
import io.github.stream29.kodex.app.settings.contract.UpsertApiKeyProviderRequest
import io.github.stream29.kodex.cli.auth.ProviderMutationResult
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.cli.settings.UnifiedSettings
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ProviderModelOverrideRule
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.models.CliFrontendSettings
import io.github.stream29.kodex.rpc.server.defaultBackendSettings
import java.io.File
import java.sql.Connection
import kotlinx.serialization.json.Json
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Clock

val cloudProvidersMigrationTest by testSuite(compartment = { TestCompartment.RealTime }) {
    val adminPool = testFixture { openCloudPostgresAdminPool() } closeWith { closeAsync() }
    val defaults = UnifiedSettings(defaultBackendSettings(), CliFrontendSettings())
    val settingsJson = Json { encodeDefaults = true }

    fun migrate(pool: CloudPostgresAdminPool, schema: String): Pair<Int, String> {
        val pg = pool.postgres
        val process = ProcessBuilder(
            "psql", "-X", "-w", "-h", pg.host, "-p", pg.port.toString(), "-d", pg.db, "-U", pg.user,
            "-v", "target_schema=$schema", "-v", "read_only_role=${pg.roUser}",
            "-f", checkNotNull(System.getProperty("kodex.test.migration.v10-to-v11")),
        ).redirectErrorStream(true).apply {
            environment()["PGPASSWORD"] = pg.password
            environment()["PGSSLMODE"] = "disable"
        }.start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        return process.waitFor() to output
    }

    test("fresh and offline-migrated schemas accept DeepSeek and preserve old rows and check identity on restart") {
        val pool = adminPool()
        val request = UpsertApiKeyProviderRequest(
            protocol = ProviderProtocol.DeepSeekResponses, label = "ds", apiKey = "synthetic-only",
        )
        val now = Clock.System.now()
        withIsolatedCloudPostgresSchema(pool, schemaPrefix = "fresh_protocol") { db, _ ->
            val repo = PostgresProviderRepository(db)
            val fresh = assertIs<ProviderMutationResult.Success>(repo.upsertApiKey(request, now)).record
            assertEquals(ProviderProtocol.DeepSeekResponses, fresh.protocol)
            assertTrue(repo.delete(fresh.id))
        }

        withIsolatedPostgresSchema(pool, schemaPrefix = "mig_protocol") { db, schema ->
            db.transaction { installCloudFixtures(connection.connection as Connection) }
            fun constraintId(): Long = db.transaction {
                exec(
                    """SELECT oid FROM pg_constraint WHERE conrelid='cloud_providers'::regclass
                        AND conname='chk_cloud_providers_protocol' AND contype='c' AND convalidated""",
                ) { rows -> check(rows.next()); rows.getLong(1) } ?: error("Missing validated protocol check")
            }

            val original = constraintId()
            val old = assertNotNull(PostgresProviderRepository(db).findById("relay"))
            assertEquals(ProviderProtocol.CodexApi, old.protocol)
            val (code, output) = migrate(pool, schema)
            assertEquals(0, code, output)
            val upgraded = constraintId()
            assertNotEquals(original, upgraded)

            val repo = PostgresProviderRepository(db)
            val ds = assertIs<ProviderMutationResult.Success>(repo.upsertApiKey(request, now)).record
            assertEquals(ProviderProtocol.DeepSeekResponses, ds.protocol)
            assertIs<ProviderMutationResult.Invalid>(
                repo.updateProvider(UpdateProviderRequest(ds.id, ds.generation, imageModel = ProviderImageModelPatch("img")), now),
            )
            assertIs<ProviderMutationResult.Invalid>(
                repo.upsertApiKey(request.copy(id = old.id, expectedGeneration = old.generation, label = old.label), now),
            )

            ensureKodexPostgresSchema(db)
            assertEquals(upgraded, constraintId())
            val restarted = PostgresProviderRepository(db)
            assertEquals(old, restarted.findById(old.id))
            assertEquals(ds, restarted.findById(ds.id))
        }
    }

    test("already migrated settings keep a replacement provider even when its label matches a deleted account") {
        val pool = adminPool()
        withIsolatedPostgresSchema(pool, schemaPrefix = "mig_cloud") { db, schema ->
            db.transaction {
                installCloudFixtures(connection.connection as Connection)
                exec("UPDATE cloud_providers SET label = 'Legacy'")
            }
            val (failure, error) = migrate(pool, schema)
            assertNotEquals(0, failure, error)
            assertTrue("Conflicting legacy credential and provider identity" in error, error)
            val replacement = defaults.backend.copy(
                toolRouting = ToolRoutingSettings(imageProviderId = "relay"),
                sessionTitle = SessionTitleSettings(providerId = "relay"),
            )
            val backendJson = settingsJson.encodeToString(BackendSettings.serializer(), replacement)
            db.transaction {
                (connection.connection as Connection).prepareStatement(
                    "UPDATE cloud_settings SET backend_json = ? WHERE singleton_key = 1",
                ).use { statement ->
                    statement.setString(1, backendJson)
                    assertEquals(1, statement.executeUpdate())
                }
            }
            val (code, output) = migrate(pool, schema)
            assertEquals(0, code, output)
            assertEquals(defaults.copy(backend = replacement, revision = 1), PostgresUnifiedSettingsPersistence(db).load(defaults))
            val repo = PostgresProviderRepository(db)
            assertEquals(null, repo.findById("legacy"))
            assertEquals("Legacy", assertNotNull(repo.findById("relay")).label)
        }
    }

    test("offline migration rolls back invalid models, then preserves credentials, routing and model overrides") {
        val pool = adminPool()
        withIsolatedPostgresSchema(pool, schemaPrefix = "mig_cloud") { db, schema ->
            db.transaction {
                installCloudFixtures(connection.connection as Connection)
                exec("ALTER TABLE cloud_providers DROP extra_models_json, DROP model_overrides_json, ADD custom_models_json TEXT NOT NULL DEFAULT '[]'")
                exec("""UPDATE cloud_providers SET custom_models_json = '[{"id":"bad*"}]'""")
            }

            val (failure, error) = migrate(pool, schema)
            assertNotEquals(0, failure, error)
            assertTrue("wildcard" in error && "relay" in error, error)
            db.transaction {
                exec("SELECT version, id FROM schema_version CROSS JOIN cloud_openai_credentials WHERE singleton") {
                    assertTrue(it.next())
                    assertEquals(10, it.getInt(1))
                    assertEquals("legacy", it.getString(2))
                }
                exec(
                    """
                    UPDATE cloud_providers SET custom_models_json = '[
                        {"id":"pure-id"},{"id":"windowed-id","contextWindowTokens":256000},
                        {"id":"pure-id"},{"id":"windowed-id","effectiveContextWindowPercent":90}
                    ]'
                    """.trimIndent(),
                )
            }
            val (code, output) = migrate(pool, schema)
            assertEquals(0, code, output)
            requireKodexPostgresSchema(db)
            val repo = PostgresProviderRepository(db)
            val migrated = assertNotNull(repo.findById("relay"))
            assertEquals(listOf(OpenAiModelId("pure-id"), OpenAiModelId("windowed-id")), migrated.extraModelIds)
            assertEquals(
                listOf(ProviderModelOverrideRule(pattern = "windowed-id", contextWindow = 256_000L, effectiveContextWindowPercent = 90L)),
                migrated.modelOverrides,
            )
            val legacy = assertNotNull(repo.findById("legacy"))
            assertEquals(7L, legacy.generation)
            assertEquals(ProviderHealth.RefreshFailed, legacy.health)
            assertEquals("fixture error", legacy.lastError)
            assertEquals("fixture-account", legacy.accountId)
            assertEquals("fixture-access", legacy.tokens?.accessToken)
            assertEquals("fixture-refresh", legacy.tokens?.refreshToken)
            assertEquals("fixture-id", legacy.tokens?.idToken)

            // Decode the persisted bytes strictly, before any startup or settings store could repair them.
            val backend = db.transaction {
                checkNotNull(exec("SELECT backend_json, revision FROM cloud_settings WHERE singleton_key = 1") {
                    assertTrue(it.next())
                    assertEquals(1L, it.getLong(2))
                    settingsJson.decodeFromString(BackendSettings.serializer(), it.getString(1))
                })
            }
            assertEquals("fixture", backend.newSession.defaultEnvironmentId)
            val selection = assertIs<AgentProviderSelection.Responses>(backend.newSession.providerConfig)
            assertEquals("legacy", selection.providerId)
            assertEquals(OpenAiModelId("fixture-model"), selection.model)
            assertEquals(SessionTitleSettings(providerId = "legacy"), backend.sessionTitle)
            assertEquals("legacy", backend.toolRouting.imageProviderId)
            assertEquals("legacy", backend.toolRouting.webSearchProviderId)
            assertFalse(backend.contextSources.gitRootEnabled)
            assertEquals(defaults.copy(backend = backend, revision = 1), PostgresUnifiedSettingsPersistence(db).load(defaults))
        }
    }
}

private fun installCloudFixtures(connection: Connection) {
    val script = File(checkNotNull(System.getProperty("kodex.test.migration.v10-to-v11")))
    val fixtures = script.parentFile.resolve("../../agent-storage/postgres/src/test/resources")
    connection.createStatement().use { stmt ->
        for (name in listOf("Core", "Cloud", "Legacy")) {
            stmt.execute(fixtures.resolve("V10ToV11$name.sql").readText())
        }
    }
}
