@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.cli.settings.UnifiedSettings
import io.github.stream29.kodex.cli.settings.UnifiedSettingsPersistence
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.models.CliFrontendSettings
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.time.Clock

private val cloudSettingsJson = Json {
    encodeDefaults = true
    ignoreUnknownKeys = false
}

/**
 * PostgreSQL-backed persistence for [UnifiedSettings] stored in `cloud_settings` (singleton row).
 *
 * Keeps the cloud-backend container stateless with no local `settings.yml` reads or writes.
 */
public class PostgresUnifiedSettingsPersistence(
    private val database: PostgresDatabase,
    private val clock: Clock = Clock.System,
) : UnifiedSettingsPersistence {

    override suspend fun load(defaults: UnifiedSettings): UnifiedSettings {
        migrateCloudProvidersAndSettingsBeforeLoad(database)
        return database.suspendTransaction(database.ioDispatcher) {
            val existing = CloudSettingsTable
                .selectAll()
                .where { CloudSettingsTable.singletonKey eq SINGLETON_KEY }
                .limit(1)
                .singleOrNull()
            if (existing != null) {
                return@suspendTransaction decodeRow(
                    backendRaw = existing[CloudSettingsTable.backendJson],
                    frontendRaw = existing[CloudSettingsTable.frontendJson],
                )
            }
            val now = clock.now()
            val defaultBackendJson = cloudSettingsJson.encodeToString(BackendSettings.serializer(), defaults.backend)
            val defaultFrontendJson = cloudSettingsJson.encodeToString(CliFrontendSettings.serializer(), defaults.frontend)
            CloudSettingsTable.insertIgnore {
                it[singletonKey] = SINGLETON_KEY
                it[backendJson] = defaultBackendJson
                it[frontendJson] = defaultFrontendJson
                it[updatedAt] = now
            }
            val row = CloudSettingsTable
                .selectAll()
                .where { CloudSettingsTable.singletonKey eq SINGLETON_KEY }
                .limit(1)
                .single()
            decodeRow(
                backendRaw = row[CloudSettingsTable.backendJson],
                frontendRaw = row[CloudSettingsTable.frontendJson],
            )
        }
    }

    override suspend fun save(value: UnifiedSettings) {
        val encodedBackend = cloudSettingsJson.encodeToString(BackendSettings.serializer(), value.backend)
        val encodedFrontend = cloudSettingsJson.encodeToString(CliFrontendSettings.serializer(), value.frontend)
        val now = clock.now()
        database.suspendTransaction(database.ioDispatcher) {
            val updated = CloudSettingsTable.update({ CloudSettingsTable.singletonKey eq SINGLETON_KEY }) {
                it[backendJson] = encodedBackend
                it[frontendJson] = encodedFrontend
                it[updatedAt] = now
            }
            if (updated == 0) {
                CloudSettingsTable.insertIgnore {
                    it[singletonKey] = SINGLETON_KEY
                    it[backendJson] = encodedBackend
                    it[frontendJson] = encodedFrontend
                    it[updatedAt] = now
                }
                CloudSettingsTable.update({ CloudSettingsTable.singletonKey eq SINGLETON_KEY }) {
                    it[backendJson] = encodedBackend
                    it[frontendJson] = encodedFrontend
                    it[updatedAt] = now
                }
            }
        }
    }

    private fun <T> decodeColumn(serializer: kotlinx.serialization.KSerializer<T>, raw: String, column: String): T =
        try {
            cloudSettingsJson.decodeFromString(serializer, raw)
        } catch (failure: IllegalArgumentException) {
            // Never attach a decoder exception that can quote a stored MCP credential.
            throw IllegalArgumentException("Invalid cloud_settings.$column: ${failure.serializationDiagnostic()} (${failure.javaClass.simpleName}).")
        }

    private fun decodeRow(backendRaw: String, frontendRaw: String): UnifiedSettings = UnifiedSettings(
        backend = decodeColumn(BackendSettings.serializer(), backendRaw, "backend_json"),
        frontend = decodeColumn(CliFrontendSettings.serializer(), frontendRaw, "frontend_json"),
    )

    private companion object {
        const val SINGLETON_KEY: Int = 1
    }
}
