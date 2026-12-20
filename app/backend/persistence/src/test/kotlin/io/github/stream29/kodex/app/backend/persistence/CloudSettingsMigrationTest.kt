package io.github.stream29.kodex.app.backend.persistence

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.disable
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentstorage.postgres.PostgresConfig
import io.github.stream29.kodex.agentstorage.postgres.PostgresCredentials
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresPoolConfig
import io.github.stream29.kodex.agentstorage.postgres.PostgresSchemaCatalog
import io.github.stream29.kodex.agentstorage.postgres.PostgresSslMode
import io.github.stream29.kodex.agentstorage.postgres.ensureKodexPostgresSchema
import io.github.stream29.kodex.agentstorage.postgres.foldLegacyFrontendSettingsJson
import io.github.stream29.kodex.agentstorage.postgres.initializeKodexPostgresSchema
import io.github.stream29.kodex.agentstorage.postgres.migrateCloudSettingsFrontendColumn
import io.github.stream29.kodex.agentstorage.postgres.requireKodexPostgresSchema
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.cli.settings.NewLineKey
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.models.NotificationHook
import io.github.stream29.kodex.rpc.models.NotificationHookType
import java.sql.Connection
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject

private val migrationJson = Json { encodeDefaults = true }

private fun defaultBackendSettings(
    hooks: List<NotificationHook> = emptyList(),
    newLineKey: NewLineKey = NewLineKey.ShiftEnter,
    frontendErrorHooks: List<NotificationHook> = emptyList(),
): BackendSettings = BackendSettings(
    contextSources = AgentContextSourceSettings(),
    newSession = KodexNewSessionSettings(),
    sessionTitle = SessionTitleSettings(),
    mcpServers = emptyMap(),
    hooks = hooks,
    newLineKey = newLineKey,
    frontendErrorHooks = frontendErrorHooks,
)

private fun legacyBackendJsonWithoutConvergedFields(settings: BackendSettings): String {
    val full = migrationJson.encodeToJsonElement(BackendSettings.serializer(), settings).jsonObject
    return JsonObject(full.filterKeys { it != "newLineKey" && it != "frontendErrorHooks" }).toString()
}

private fun legacyFrontendJson(
    newLineKey: String = "enter",
    hooks: List<NotificationHook>,
    includeNonEmptySidebars: Boolean = true,
): String = buildJsonObject {
    put("newLineKey", JsonPrimitive(newLineKey))
    if (includeNonEmptySidebars) {
        put(
            "sidebars",
            buildJsonObject {
                put("activeLeft", JsonPrimitive("sessions"))
                put("activeRight", JsonPrimitive("history_index"))
            },
        )
    }
    put("hooks", migrationJson.encodeToJsonElement(ListSerializer(NotificationHook.serializer()), hooks))
}.toString()

val cloudSettingsMigrationFoldTest by testSuite {
    val backendHook = NotificationHook(
        name = "alert",
        types = setOf(NotificationHookType.StopAssistantMessage, NotificationHookType.StopUnhandledError),
        command = "echo backend-alert",
        environmentId = "env-1",
    )
    val frontendHook1 = NotificationHook(
        name = "alert",
        types = setOf(NotificationHookType.StopUnhandledError),
        command = "echo frontend-1",
        environmentId = "env-1",
    )
    val frontendHook2 = NotificationHook(
        name = "pager",
        types = setOf(NotificationHookType.StopUnhandledError),
        command = "echo frontend-2",
        environmentId = "env-2",
    )

    test("legacy frontend_json folds newLineKey and hooks into backend_json while dropping sidebars") {
        val legacyBackend = legacyBackendJsonWithoutConvergedFields(defaultBackendSettings(hooks = listOf(backendHook)))
        val legacyFrontend = legacyFrontendJson(
            newLineKey = "enter",
            hooks = listOf(frontendHook1, frontendHook2),
            includeNonEmptySidebars = true,
        )

        val mergedRaw = assertNotNull(foldLegacyFrontendSettingsJson(legacyBackend, legacyFrontend))
        val mergedObj = Json.parseToJsonElement(mergedRaw).jsonObject
        assertFalse("sidebars" in mergedObj)
        val decoded = migrationJson.decodeFromString(BackendSettings.serializer(), mergedRaw)
        assertEquals(NewLineKey.Enter, decoded.newLineKey)
        assertEquals(listOf(frontendHook1, frontendHook2), decoded.frontendErrorHooks)
        assertEquals(listOf(backendHook), decoded.hooks)
    }

    test("explicit newLineKey and frontendErrorHooks in backend_json are never overwritten by legacy frontend_json") {
        val existingFrontendHook = NotificationHook(
            name = "keep-me",
            types = setOf(NotificationHookType.StopUnhandledError),
            command = "echo keep",
            environmentId = "env-keep",
        )
        val explicitBackend = migrationJson.encodeToString(
            BackendSettings.serializer(),
            defaultBackendSettings(
                newLineKey = NewLineKey.ShiftEnter,
                frontendErrorHooks = listOf(existingFrontendHook),
            ),
        )
        val legacyFrontend = legacyFrontendJson(
            newLineKey = "enter",
            hooks = listOf(frontendHook1, frontendHook2),
            includeNonEmptySidebars = true,
        )

        assertNull(foldLegacyFrontendSettingsJson(explicitBackend, legacyFrontend))
        val decoded = migrationJson.decodeFromString(BackendSettings.serializer(), explicitBackend)
        assertEquals(NewLineKey.ShiftEnter, decoded.newLineKey)
        assertEquals(listOf(existingFrontendHook), decoded.frontendErrorHooks)
    }

    test("partial explicit fields in backend_json preserve present fields and fold only missing ones") {
        val full = migrationJson.encodeToJsonElement(
            BackendSettings.serializer(),
            defaultBackendSettings(newLineKey = NewLineKey.ShiftEnter),
        ).jsonObject
        val onlyNewLineExplicit = JsonObject(full.filterKeys { it != "frontendErrorHooks" }).toString()
        val legacyFrontend = legacyFrontendJson(
            newLineKey = "enter",
            hooks = listOf(frontendHook1, frontendHook2),
        )

        val mergedRaw = assertNotNull(foldLegacyFrontendSettingsJson(onlyNewLineExplicit, legacyFrontend))
        val decoded = migrationJson.decodeFromString(BackendSettings.serializer(), mergedRaw)
        assertEquals(NewLineKey.ShiftEnter, decoded.newLineKey)
        assertEquals(listOf(frontendHook1, frontendHook2), decoded.frontendErrorHooks)
    }

    test("empty legacy frontend_json is a no-op and non-object JSON is rejected") {
        val legacyBackend = legacyBackendJsonWithoutConvergedFields(defaultBackendSettings())
        assertNull(foldLegacyFrontendSettingsJson(legacyBackend, "{}"))
        assertFailsWith<IllegalArgumentException> {
            foldLegacyFrontendSettingsJson("[]", "{}")
        }
        assertFailsWith<IllegalArgumentException> {
            foldLegacyFrontendSettingsJson(legacyBackend, "[]")
        }
    }
}

private fun migrationPgEnv(key: String): String? = System.getenv("KODEX_TEST_PG_$key")

private suspend fun withMigrationSchema(block: suspend (PostgresDatabase, String) -> Unit) {
    val schema = "settings_mig_${UUID.randomUUID().toString().replace("-", "")}"
    val config = PostgresConfig(
        host = migrationPgEnv("HOST") ?: "127.0.0.1",
        port = migrationPgEnv("PORT")?.toInt() ?: 5432,
        database = checkNotNull(migrationPgEnv("DATABASE")),
        schema = schema,
        sslMode = PostgresSslMode.Disable,
        appPool = PostgresPoolConfig(maximumPoolSize = 2),
    )
    val credentials = PostgresCredentials(
        migrationPgEnv("USER") ?: System.getProperty("user.name"),
        migrationPgEnv("PASSWORD").orEmpty(),
    )
    PostgresDatabase.open(config, credentials).use { db ->
        db.transaction { exec("CREATE SCHEMA $schema") }
        try {
            block(db, schema)
        } finally {
            db.transaction { exec("DROP SCHEMA IF EXISTS $schema CASCADE") }
        }
    }
}

val postgresCloudSettingsMigrationTest by testSuite(
    testConfig = if (migrationPgEnv("DATABASE").isNullOrBlank()) {
        TestConfig.disable()
    } else {
        TestConfig.testScope(isEnabled = false)
    },
) {
    val defaults = defaultBackendSettings()
    val backendHook = NotificationHook(
        name = "backend-hook",
        types = setOf(NotificationHookType.StopAssistantMessage),
        command = "echo backend",
        environmentId = "env-1",
    )
    val frontendHook1 = NotificationHook(
        name = "fe-1",
        types = setOf(NotificationHookType.StopUnhandledError),
        command = "echo fe-1",
        environmentId = "env-1",
    )
    val frontendHook2 = NotificationHook(
        name = "fe-2",
        types = setOf(NotificationHookType.StopUnhandledError),
        command = "echo fe-2",
        environmentId = "env-2",
    )

    test("legacy cloud_settings with non-default frontend_json migrates, drops column, and is idempotent on restart") {
        withMigrationSchema { db, schema ->
            initializeKodexPostgresSchema(db)
            val legacyBackend = legacyBackendJsonWithoutConvergedFields(
                defaultBackendSettings(hooks = listOf(backendHook)),
            )
            val legacyFrontend = legacyFrontendJson(
                newLineKey = "enter",
                hooks = listOf(frontendHook1, frontendHook2),
                includeNonEmptySidebars = true,
            )
            db.transaction {
                val jdbc = connection.connection as Connection
                jdbc.createStatement().use { stmt ->
                    stmt.execute("ALTER TABLE cloud_settings ADD COLUMN frontend_json TEXT NOT NULL DEFAULT '{}'")
                }
                jdbc.prepareStatement(
                    "INSERT INTO cloud_settings(singleton_key, backend_json, frontend_json, updated_at, revision) " +
                        "VALUES (1, ?, ?, now(), 3)",
                ).use { stmt ->
                    stmt.setString(1, legacyBackend)
                    stmt.setString(2, legacyFrontend)
                    stmt.executeUpdate()
                }
                assertTrue(PostgresSchemaCatalog(jdbc, schema).hasColumn("cloud_settings", "frontend_json"))
            }

            ensureKodexPostgresSchema(db)

            db.transaction {
                val jdbc = connection.connection as Connection
                assertFalse(PostgresSchemaCatalog(jdbc, schema).hasColumn("cloud_settings", "frontend_json"))
                jdbc.createStatement().use { stmt ->
                    stmt.executeQuery("SELECT backend_json FROM cloud_settings WHERE singleton_key = 1").use { rs ->
                        assertTrue(rs.next())
                        val raw = rs.getString(1)
                        assertFalse("sidebars" in Json.parseToJsonElement(raw).jsonObject)
                    }
                }
            }

            val firstStore = PostgresUnifiedSettingsStore.open(db, defaults)
            assertEquals(NewLineKey.Enter, firstStore.current.backend.newLineKey)
            assertEquals(listOf(frontendHook1, frontendHook2), firstStore.current.backend.frontendErrorHooks)
            assertEquals(listOf(backendHook), firstStore.current.backend.hooks)
            assertEquals(3L, firstStore.current.revision)

            // Repeated startup is fully idempotent.
            assertFalse(migrateCloudSettingsFrontendColumn(db))
            ensureKodexPostgresSchema(db)
            requireKodexPostgresSchema(db)
            val secondStore = PostgresUnifiedSettingsStore.open(db, defaults)
            assertEquals(firstStore.current, secondStore.current)
        }
    }

    test("legacy migration does not overwrite explicit backend_json fields and handles empty cloud_settings") {
        withMigrationSchema { db, schema ->
            initializeKodexPostgresSchema(db)
            val existingFrontendHook = NotificationHook(
                name = "existing-fe",
                types = setOf(NotificationHookType.StopUnhandledError),
                command = "echo existing",
                environmentId = "env-keep",
            )
            val explicitBackend = migrationJson.encodeToString(
                BackendSettings.serializer(),
                defaultBackendSettings(
                    newLineKey = NewLineKey.ShiftEnter,
                    frontendErrorHooks = listOf(existingFrontendHook),
                ),
            )
            val legacyFrontend = legacyFrontendJson(
                newLineKey = "enter",
                hooks = listOf(frontendHook1, frontendHook2),
                includeNonEmptySidebars = true,
            )
            db.transaction {
                val jdbc = connection.connection as Connection
                jdbc.createStatement().use { stmt ->
                    stmt.execute("ALTER TABLE cloud_settings ADD COLUMN frontend_json TEXT NOT NULL DEFAULT '{}'")
                }
                jdbc.prepareStatement(
                    "INSERT INTO cloud_settings(singleton_key, backend_json, frontend_json, updated_at, revision) " +
                        "VALUES (1, ?, ?, now(), 1)",
                ).use { stmt ->
                    stmt.setString(1, explicitBackend)
                    stmt.setString(2, legacyFrontend)
                    stmt.executeUpdate()
                }
            }

            val store = PostgresUnifiedSettingsStore.open(db, defaults)
            assertEquals(NewLineKey.ShiftEnter, store.current.backend.newLineKey)
            assertEquals(listOf(existingFrontendHook), store.current.backend.frontendErrorHooks)
            db.transaction {
                val jdbc = connection.connection as Connection
                assertFalse(PostgresSchemaCatalog(jdbc, schema).hasColumn("cloud_settings", "frontend_json"))
            }
            requireKodexPostgresSchema(db)
        }

        withMigrationSchema { db, schema ->
            initializeKodexPostgresSchema(db)
            db.transaction {
                val jdbc = connection.connection as Connection
                jdbc.createStatement().use { stmt ->
                    stmt.execute("ALTER TABLE cloud_settings ADD COLUMN frontend_json TEXT NOT NULL DEFAULT '{}'")
                }
            }
            ensureKodexPostgresSchema(db)
            db.transaction {
                val jdbc = connection.connection as Connection
                assertFalse(PostgresSchemaCatalog(jdbc, schema).hasColumn("cloud_settings", "frontend_json"))
            }
            val store = PostgresUnifiedSettingsStore.open(db, defaults)
            val updated = defaults.copy(
                newLineKey = NewLineKey.Enter,
                frontendErrorHooks = listOf(frontendHook1),
            )
            assertTrue(store.compareAndSet(defaults, updated))
            val reloaded = PostgresUnifiedSettingsStore.open(db, defaults)
            assertEquals(updated, reloaded.current.backend)
        }
    }
}
