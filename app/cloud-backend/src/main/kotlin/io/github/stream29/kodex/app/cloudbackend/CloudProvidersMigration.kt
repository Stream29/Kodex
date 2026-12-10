@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import java.sql.Connection

private val MigrationJson = Json { ignoreUnknownKeys = true }

/**
 * Idempotent raw-SQL & raw-JSON startup migration executed BEFORE `PostgresUnifiedSettingsPersistence.load()`.
 *
 * 1. Revokes `PUBLIC` privileges on `cloud_providers` so `kodex_sql_ro` can never read provider secrets.
 * 2. Copies all `N >= 0` rows from legacy `cloud_openai_credentials` (when present) into `cloud_providers`
 *    preserving original UUIDs, labels, OAuth tokens, and refresh status.
 * 3. Upgrades raw `cloud_settings.backend_json` (which is later decoded with `ignoreUnknownKeys = false`):
 *    removes `activeCredentialId` and populates `toolRouting`, the creation preference, and `sessionTitle.providerId`.
 */
public suspend fun migrateCloudProvidersAndSettingsBeforeLoad(database: PostgresDatabase) {
    withContext(database.ioDispatcher) {
        database.jdbcDataSource.connection.use { conn ->
            val prevAutoCommit = conn.autoCommit
            conn.autoCommit = false
            try {
                migrateCloudProvidersAndSettings(conn)
                conn.commit()
            } catch (failure: Throwable) {
                runCatching { conn.rollback() }.onFailure(failure::addSuppressed)
                throw failure
            } finally {
                conn.autoCommit = prevAutoCommit
            }
        }
    }
}

internal fun migrateCloudProvidersAndSettings(conn: Connection) {
    conn.createStatement().use { stmt ->
        stmt.execute("REVOKE ALL PRIVILEGES ON TABLE cloud_providers FROM PUBLIC")
    }

    val hasLegacyCredentialsTable = conn.prepareStatement(
        "SELECT 1 FROM information_schema.tables WHERE table_schema = current_schema() AND table_name = 'cloud_openai_credentials'",
    ).use { ps -> ps.executeQuery().use { it.next() } }

    if (hasLegacyCredentialsTable) {
        conn.createStatement().use { stmt ->
            stmt.execute(
                """
                INSERT INTO cloud_providers (
                    id, label, protocol, capabilities_json, compaction_strategy_json,
                    base_url, api_key, image_model, custom_models_json,
                    account_id, email, subscription_plan,
                    access_token, refresh_token, id_token, expires_at, last_refresh_at,
                    health, last_error, generation, created_at, updated_at
                )
                SELECT
                    id,
                    label,
                    'chatgpt_oauth',
                    '["llm","web_search","image"]',
                    '{"type":"remote_v2"}',
                    NULL,
                    NULL,
                    NULL,
                    '[]',
                    account_id,
                    email,
                    subscription_plan,
                    access_token,
                    refresh_token,
                    id_token,
                    expires_at,
                    last_refresh_at,
                    CASE WHEN status = 'REFRESH_FAILED' THEN 'refresh_failed' ELSE 'active' END,
                    last_error,
                    generation,
                    created_at,
                    updated_at
                FROM cloud_openai_credentials
                ON CONFLICT (id) DO NOTHING
                """.trimIndent(),
            )
        }
    }

    val hasSettingsTable = conn.prepareStatement(
        "SELECT 1 FROM information_schema.tables WHERE table_schema = current_schema() AND table_name = 'cloud_settings'",
    ).use { ps -> ps.executeQuery().use { it.next() } }
    if (!hasSettingsTable) return

    val rawBackendJson = conn.prepareStatement(
        "SELECT backend_json FROM cloud_settings WHERE singleton_key = 1 FOR UPDATE",
    ).use { ps ->
        ps.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
    } ?: return

    val parsed = runCatching { MigrationJson.parseToJsonElement(rawBackendJson) as? JsonObject }.getOrNull() ?: return
    if (!parsed.containsKey("activeCredentialId") && parsed.containsKey("toolRouting")) return

    val legacyActiveId = (parsed["activeCredentialId"] as? JsonPrimitive)
        ?.contentOrNull
        ?.takeIf { it.isNotBlank() }

    val availableProviders = conn.prepareStatement(
        "SELECT id, protocol FROM cloud_providers ORDER BY created_at ASC, id ASC",
    ).use { ps ->
        ps.executeQuery().use { rs ->
            buildList {
                while (rs.next()) add(rs.getString(1) to rs.getString(2))
            }
        }
    }
    val providerProtocols = availableProviders.toMap()
    val defaultProviderId = legacyActiveId?.takeIf { it in providerProtocols }
        ?: availableProviders.firstOrNull()?.first
    val defaultWebSearchProviderId = defaultProviderId?.takeIf { providerProtocols[it] == "chatgpt_oauth" }
        ?: availableProviders.firstOrNull { it.second == "chatgpt_oauth" }?.first

    val upgraded = buildJsonObject {
        for ((key, value) in parsed) {
            if (key == "activeCredentialId") continue
            when (key) {
                "newSession" -> {
                    val ns = value as? JsonObject
                    if (ns != null && !ns.containsKey("providerConfig")) {
                        val legacyFields = setOf("providerId", "model", "reasoningEffort", "serviceTier")
                        val defaults = KodexNewSessionSettings().providerConfig as AgentProviderSelection.Responses
                        put(
                            key,
                            buildJsonObject {
                                for ((nk, nv) in ns) if (nk !in legacyFields) put(nk, nv)
                                put("providerConfig", buildJsonObject {
                                    put("type", "responses")
                                    put("model", ns["model"] ?: JsonPrimitive(defaults.model.value))
                                    for (field in legacyFields - "model") ns[field]?.let { put(field, it) }
                                    if ("providerId" !in ns) defaultProviderId?.let { put("providerId", it) }
                                })
                            },
                        )
                    } else {
                        put(key, value)
                    }
                }
                "sessionTitle" -> {
                    val st = value as? JsonObject
                    if (st != null && !st.containsKey("providerId")) {
                        put(
                            key,
                            buildJsonObject {
                                for ((sk, sv) in st) put(sk, sv)
                                put("providerId", defaultProviderId?.let(::JsonPrimitive) ?: JsonNull)
                            },
                        )
                    } else {
                        put(key, value)
                    }
                }
                else -> put(key, value)
            }
        }
        if (!parsed.containsKey("toolRouting")) {
            put(
                "toolRouting",
                buildJsonObject {
                    put("webSearchProviderId", defaultWebSearchProviderId?.let(::JsonPrimitive) ?: JsonNull)
                    put("imageProviderId", defaultProviderId?.let(::JsonPrimitive) ?: JsonNull)
                },
            )
        }
    }

    conn.prepareStatement(
        "UPDATE cloud_settings SET backend_json = ?, updated_at = NOW() WHERE singleton_key = 1",
    ).use { ps ->
        ps.setString(1, MigrationJson.encodeToString(JsonObject.serializer(), upgraded))
        ps.executeUpdate()
    }
}
