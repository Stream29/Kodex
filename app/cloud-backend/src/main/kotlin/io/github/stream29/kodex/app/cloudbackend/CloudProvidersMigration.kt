@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ProviderModelOverrideRule
import io.github.stream29.kodex.openai.validateExtraModelIds
import io.github.stream29.kodex.openai.validateModelOverrideRules
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.cli.sessiontitle.DefaultSessionTitleModel
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import java.sql.Connection

private val MigrationJson = Json { ignoreUnknownKeys = true }

@Serializable
private data class LegacyCustomModelSpec(
    val id: String,
    val contextWindowTokens: Long? = null,
    val effectiveContextWindowPercent: Long? = null,
)

private val LegacyCustomModelListSerializer = ListSerializer(LegacyCustomModelSpec.serializer())
private val MigratedExtraModelListSerializer = ListSerializer(OpenAiModelId.serializer())
private val MigratedOverrideRuleListSerializer = ListSerializer(ProviderModelOverrideRule.serializer())

/**
 * Idempotent raw-SQL & raw-JSON startup migration executed BEFORE `PostgresUnifiedSettingsPersistence.load()`.
 *
 * 1. Revokes `PUBLIC` privileges on `cloud_providers` so `kodex_sql_ro` can never read provider secrets.
 * 2. Ensures `extra_models_json` and `model_overrides_json` exist on `cloud_providers`.
 * 3. When legacy `custom_models_json` is still present, migrates every row inside this single
 *    transaction: deduplicated model IDs go to `extra_models_json` (rejecting any wildcard `*` IDs),
 *    entries with `contextWindowTokens != null || effectiveContextWindowPercent != null` become
 *    exact `ProviderModelOverrideRule(pattern = id, ...)` entries in `model_overrides_json`, and
 *    then drops `custom_models_json`.
 *    Semantic note: legacy `CustomModelSpec(id, ctx)` could implicitly apply to unlisted `id-suffix`
 *    models via prefix matching; migrated exact rules apply only to `id` (add explicit `id*` if
 *    prefix override behavior is desired).
 * 4. Copies all `N >= 0` rows from legacy `cloud_openai_credentials` (when present) into `cloud_providers`
 *    preserving original UUIDs, labels, OAuth tokens, and refresh status.
 * 5. Upgrades raw `cloud_settings.backend_json` (which is later decoded with `ignoreUnknownKeys = false`):
 *    removes retired `activeCredentialId` and `shell` keys and populates `toolRouting`, the creation
 *    preference, and `sessionTitle.providerId`.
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
        stmt.execute("ALTER TABLE cloud_providers ADD COLUMN IF NOT EXISTS extra_models_json TEXT NOT NULL DEFAULT '[]'")
        stmt.execute("ALTER TABLE cloud_providers ADD COLUMN IF NOT EXISTS model_overrides_json TEXT NOT NULL DEFAULT '[]'")
    }

    // PostgreSQL deparses the original TEXT IN check as = ANY (ARRAY[...]).
    // Match the whole legacy expression; never drop a custom or newer constraint.
    conn.createStatement().use { statement ->
        val legacyCheck = statement.executeQuery(
            """
            SELECT pg_get_expr(conbin, conrelid)
            FROM pg_constraint WHERE conrelid = 'cloud_providers'::regclass
              AND conname = 'chk_cloud_providers_protocol' AND contype = 'c'
            """.trimIndent(),
        ).use { rows ->
            rows.next() && rows.getString(1) == "(protocol = ANY (ARRAY['chatgpt_oauth'::text, 'codex_api'::text]))"
        }
        if (legacyCheck) {
            statement.execute(
                """
                ALTER TABLE cloud_providers
                  DROP CONSTRAINT chk_cloud_providers_protocol,
                  ADD CONSTRAINT chk_cloud_providers_protocol
                    CHECK (protocol IN ('chatgpt_oauth', 'codex_api', 'deepseek_responses'))
                """.trimIndent(),
            )
        }
    }

    val hasLegacyCustomModelsColumn = conn.prepareStatement(
        """
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = current_schema()
          AND table_name = 'cloud_providers'
          AND column_name = 'custom_models_json'
        """.trimIndent(),
    ).use { ps -> ps.executeQuery().use { it.next() } }

    if (hasLegacyCustomModelsColumn) {
        val rows = conn.prepareStatement(
            "SELECT id, custom_models_json FROM cloud_providers FOR UPDATE",
        ).use { ps ->
            ps.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) {
                        add(rs.getString(1) to (rs.getString(2) ?: "[]"))
                    }
                }
            }
        }
        conn.prepareStatement(
            "UPDATE cloud_providers SET extra_models_json = ?, model_overrides_json = ? WHERE id = ?",
        ).use { updatePs ->
            for ((providerId, rawJson) in rows) {
                val legacySpecs = MigrationJson.decodeFromString(LegacyCustomModelListSerializer, rawJson)
                val extraIds = linkedSetOf<OpenAiModelId>()
                val overridesByPattern = linkedMapOf<String, ProviderModelOverrideRule>()
                for (spec in legacySpecs) {
                    val trimmedId = spec.id.trim()
                    require(trimmedId.isNotEmpty()) {
                        "Cannot migrate blank custom model ID for provider '$providerId'."
                    }
                    require('*' !in trimmedId) {
                        "Cannot migrate custom model ID containing wildcard '*' for provider '$providerId': '$trimmedId'."
                    }
                    extraIds += OpenAiModelId(trimmedId)
                    if (spec.contextWindowTokens != null || spec.effectiveContextWindowPercent != null) {
                        val previous = overridesByPattern[trimmedId]
                        overridesByPattern[trimmedId] = ProviderModelOverrideRule(
                            pattern = trimmedId,
                            contextWindow = spec.contextWindowTokens ?: previous?.contextWindow,
                            effectiveContextWindowPercent = spec.effectiveContextWindowPercent
                                ?: previous?.effectiveContextWindowPercent,
                        )
                    }
                }
                val extraList = extraIds.toList()
                val overrideList = overridesByPattern.values.toList()
                validateExtraModelIds(extraList)
                validateModelOverrideRules(overrideList)
                updatePs.setString(1, MigrationJson.encodeToString(MigratedExtraModelListSerializer, extraList))
                updatePs.setString(2, MigrationJson.encodeToString(MigratedOverrideRuleListSerializer, overrideList))
                updatePs.setString(3, providerId)
                updatePs.executeUpdate()
            }
        }
        conn.createStatement().use { stmt ->
            stmt.execute("ALTER TABLE cloud_providers DROP COLUMN custom_models_json")
        }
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
                    base_url, api_key, image_model, extra_models_json, model_overrides_json,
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
    val title = parsed["sessionTitle"] as? JsonObject
    val upgradeTitle = title != null && ("enabled" in title || title["model"] == null || title["model"] == JsonNull)
    val legacyProviderLayout = "activeCredentialId" in parsed || "toolRouting" !in parsed
    val hasLegacyShell = "shell" in parsed
    if (!legacyProviderLayout && !upgradeTitle && !hasLegacyShell) return

    val legacyActiveId = (parsed["activeCredentialId"] as? JsonPrimitive)
        ?.contentOrNull
        ?.takeIf { it.isNotBlank() }

    val availableProviders = conn.prepareStatement(
        "SELECT id, capabilities_json FROM cloud_providers ORDER BY created_at ASC, id ASC",
    ).use { ps ->
        ps.executeQuery().use { rs ->
            buildMap {
                while (rs.next()) {
                    val caps = MigrationJson.parseToJsonElement(rs.getString(2)) as kotlinx.serialization.json.JsonArray
                    put(rs.getString(1), caps)
                }
            }
        }
    }
    fun firstEnabled(capability: String, preferred: String? = legacyActiveId): String? {
        val required = JsonPrimitive(capability)
        return preferred?.takeIf { required in availableProviders[it].orEmpty() }
            ?: availableProviders.entries.firstOrNull { required in it.value }?.key
    }
    val defaultProviderId = firstEnabled("llm")
    val defaultWebSearchProviderId = firstEnabled("web_search")
    val firstTitleProvider = if (upgradeTitle && title["enabled"] != JsonPrimitive(false) &&
        (title["providerId"] == null || title["providerId"] == JsonNull)
    ) {
        firstEnabled("llm", preferred = null)
    } else null

    val upgraded = buildJsonObject {
        for ((key, value) in parsed) {
            if (key == "activeCredentialId" || key == "shell") continue
            when (key) {
                "newSession" -> {
                    val ns = value as? JsonObject
                    if (legacyProviderLayout && ns != null && !ns.containsKey("providerConfig")) {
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
                    if (upgradeTitle) {
                        put(
                            key,
                            buildJsonObject {
                                for ((sk, sv) in title) if (sk != "enabled") put(sk, sv)
                                val provider = when {
                                    title["enabled"] == JsonPrimitive(false) -> JsonNull
                                    else -> title["providerId"]?.takeUnless { it == JsonNull }
                                        ?: firstTitleProvider?.let(::JsonPrimitive) ?: JsonNull
                                }
                                put("providerId", provider)
                                put(
                                    "model",
                                    title["model"]?.takeUnless { it == JsonNull }
                                        ?: JsonPrimitive(DefaultSessionTitleModel.value),
                                )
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
                    put("imageProviderId", firstEnabled("image")?.let(::JsonPrimitive) ?: JsonNull)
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
