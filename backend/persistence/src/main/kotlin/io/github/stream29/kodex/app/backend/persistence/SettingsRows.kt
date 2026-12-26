package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.eventbus.postgres.pgClockTimestamp
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.provider.BoundSharedResources
import io.github.stream29.kodex.provider.SharedAcpResource
import io.github.stream29.kodex.provider.SharedProviderResource
import io.github.stream29.kodex.provider.SharedSettingsResources
import io.github.stream29.kodex.provider.selectedValue
import io.github.stream29.kodex.provider.withoutProvider
import io.github.stream29.kodex.rpc.models.EffectiveSharedSettings
import io.github.stream29.kodex.rpc.models.SharedRunnerDefault
import io.github.stream29.kodex.rpc.models.SharedSettingsPatch
import io.github.stream29.kodex.rpc.models.SharedSettingsSnapshot
import io.github.stream29.kodex.rpc.models.effectiveContextDirs
import io.github.stream29.kodex.rpc.models.evalSharedSettings
import io.github.stream29.kodex.rpc.models.normalizeContextPath
import java.sql.Connection
import java.sql.ResultSet
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.statements.UpdateBuilder
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update

internal fun List<String>.normalizedDirs(): List<String> = mapTo(linkedSetOf(), ::normalizeContextPath).toList()

private const val SettingsPatchColumns = "u.settings_json, t.settings_json"
private const val SettingsSnapshotExtraColumns =
    "t.context_dirs_json, u.rejected_tenant_context_dirs_json, u.custom_context_dirs_json, u.revision, t.revision"
private const val SettingsMembershipFrom =
    """FROM users a LEFT JOIN user_shared_settings u ON u.user_id = a.user_id
       LEFT JOIN tenant_shared_settings t ON t.tenant_id = a.tenant_id"""
private const val SettingsMembershipWhere =
    "WHERE a.user_id = ? AND a.tenant_id = ? AND a.deleting_at IS NULL"

private fun decodeSettingsPatch(raw: String?): SharedSettingsPatch =
    Json.decodeFromString<SharedSettingsPatch>(raw ?: "{}")

/** The user row anchors both optional settings rows in a single PostgreSQL snapshot. */
private fun <T> JdbcTransaction.readSettingsRow(
    caller: UserContext,
    extraColumns: String? = null,
    map: (user: SharedSettingsPatch, tenant: SharedSettingsPatch, rows: ResultSet) -> T,
): T {
    val columns = if (extraColumns == null) SettingsPatchColumns else "$SettingsPatchColumns, $extraColumns"
    return (connection.connection as Connection).prepareStatement(
        "SELECT $columns $SettingsMembershipFrom $SettingsMembershipWhere",
    ).use { statement ->
        statement.setString(1, caller.userId.value)
        statement.setString(2, caller.tenantId.value)
        statement.executeQuery().use { rows ->
            require(rows.next()) { "Membership is unavailable." }
            map(decodeSettingsPatch(rows.getString(1)), decodeSettingsPatch(rows.getString(2)), rows)
        }
    }
}

internal fun JdbcTransaction.readEffectiveSettings(caller: UserContext): EffectiveSharedSettings =
    readSettingsRow(caller) { user, tenant, _ -> evalSharedSettings(user, tenant) }

internal fun JdbcTransaction.readSettings(caller: UserContext): SharedSettingsSnapshot =
    readSettingsRow(caller, SettingsSnapshotExtraColumns) { user, tenant, rows ->
        fun dirs(index: Int) = Json.decodeFromString<List<String>>(rows.getString(index) ?: "[]").normalizedDirs()
        val inherited = dirs(3)
        val rejected = dirs(4).intersect(inherited.toSet()).toList()
        val custom = dirs(5)
        SharedSettingsSnapshot(
            user, tenant, evalSharedSettings(user, tenant), inherited, rejected, custom,
            effectiveContextDirs(inherited, rejected, custom), rows.getLong(6), rows.getLong(7),
        )
    }

/** One bounded query, including the environment behind an ACP client. No credentials leave SQL. */
internal fun JdbcTransaction.bindResources(
    owner: ResourceOwner, settings: EffectiveSharedSettings, forWrite: Boolean,
): BoundSharedResources {
    val runner = settings.defaultRunner.selectedValue
    val responsesProviderId = (runner as? SharedRunnerDefault.Responses)?.providerId
    val sessionTitleProviderId = settings.sessionTitle.selectedValue?.providerId
    val webSearchProviderId = settings.webSearchProvider.selectedValue
    val imageProviderId = settings.imageProvider.selectedValue
    val acpClientConfigId = (runner as? SharedRunnerDefault.Acp)?.clientConfigId
    val defaultEnvironmentId = settings.defaultEnvironment.selectedValue
    if (!forWrite &&
        responsesProviderId == null &&
        sessionTitleProviderId == null &&
        webSearchProviderId == null &&
        imageProviderId == null &&
        acpClientConfigId == null &&
        defaultEnvironmentId == null
    ) {
        return SharedSettingsResources(emptyMap(), emptyMap(), emptyMap()).bind(owner, settings)
    }
    val lock = if (forWrite) "FOR SHARE" else ""
    val providers = mutableMapOf<String, SharedProviderResource>()
    val clients = mutableMapOf<String, SharedAcpResource>()
    val environments = mutableMapOf<String, ResourceOwner>()
    val sql = """WITH scope AS (SELECT ?::text AS tenant, ?::text AS principal),
        p AS (SELECT id, owner_kind, tenant_id, user_id, capabilities_json, protocol,
                    health = 'active' AND CASE WHEN protocol = 'chatgpt_oauth'
                        THEN nullif(btrim(access_token), '') IS NOT NULL
                        ELSE nullif(btrim(api_key), '') IS NOT NULL END AS usable
              FROM cloud_providers, scope WHERE id IN (?, ?, ?, ?) AND
                  (owner_kind = 'platform' OR (tenant_id = tenant AND (user_id IS NULL OR user_id = principal)))
              ORDER BY id $lock),
        c AS (SELECT config_id, owner_kind, tenant_id, user_id, environment_id FROM acp_client_configs, scope
              WHERE config_id = ? AND tenant_id = tenant AND (user_id IS NULL OR user_id = principal) $lock),
        e AS (SELECT environment_id, owner_kind, tenant_id, user_id FROM cloud_environments, scope
              WHERE (environment_id = ? OR environment_id IN (SELECT environment_id FROM c))
                AND tenant_id = tenant AND (user_id IS NULL OR user_id = principal) AND revoked_at IS NULL
              ORDER BY environment_id $lock)
        SELECT 'provider', id, owner_kind, tenant_id, user_id, capabilities_json, protocol FROM p WHERE usable OR ?
        UNION ALL SELECT 'acp', config_id, owner_kind, tenant_id, user_id, environment_id, NULL FROM c
        UNION ALL SELECT 'environment', environment_id, owner_kind, tenant_id, user_id, NULL, NULL FROM e"""
    (connection.connection as Connection).prepareStatement(sql).use { statement ->
        statement.setString(1, owner.dbTenantId)
        statement.setString(2, owner.dbUserId)
        statement.setString(3, responsesProviderId)
        statement.setString(4, sessionTitleProviderId)
        statement.setString(5, webSearchProviderId)
        statement.setString(6, imageProviderId)
        statement.setString(7, acpClientConfigId)
        statement.setString(8, defaultEnvironmentId)
        statement.setBoolean(9, forWrite)
        statement.executeQuery().use { rows ->
            while (rows.next()) {
                val id = rows.getString(2)
                val target = resourceOwner(rows.getString(3), rows.getString(4), rows.getString(5))
                when (rows.getString(1)) {
                    "provider" -> {
                        val capabilities = Json.decodeFromString<Set<ProviderCapability>>(rows.getString(6))
                        // Both LLM settings select Responses, not Gemini Interactions.
                        val supported = if (rows.getString(7) == "gemini_interactions") {
                            capabilities - ProviderCapability.Llm
                        } else capabilities
                        providers[id] = SharedProviderResource(target, supported)
                    }
                    "acp" -> clients[id] = SharedAcpResource(target, rows.getString(6))
                    "environment" -> environments[id] = target
                }
            }
        }
    }
    return SharedSettingsResources(providers, environments, clients).bind(owner, settings)
}

internal fun JdbcTransaction.saveUserSettings(
    owner: ResourceOwner.User, expected: Long, patch: SharedSettingsPatch, rejected: List<String>, custom: List<String>,
): Boolean = with(UserSharedSettingsTable) {
    val now = pgClockTimestamp()
    fun write(row: UpdateBuilder<*>) {
        row[settingsJson] = Json.encodeToString(patch)
        row[rejectedTenantContextDirsJson] = Json.encodeToString(rejected.normalizedDirs())
        row[customContextDirsJson] = Json.encodeToString(custom.normalizedDirs())
        row[revision] = expected + 1
        row[updatedAt] = now
    }
    if (expected == 0L) insertIgnore { it[userId] = owner.userId.value; write(it) }.insertedCount == 1
    else update({ (userId eq owner.userId.value) and (revision eq expected) }) { write(it) } == 1
}

internal fun JdbcTransaction.saveTenantSettings(
    owner: ResourceOwner.Tenant, expected: Long, patch: SharedSettingsPatch, dirs: List<String>,
): Boolean = with(TenantSharedSettingsTable) {
    val now = pgClockTimestamp()
    fun write(row: UpdateBuilder<*>) {
        row[settingsJson] = Json.encodeToString(patch)
        row[contextDirsJson] = Json.encodeToString(dirs.normalizedDirs())
        row[revision] = expected + 1
        row[updatedAt] = now
    }
    if (expected == 0L) insertIgnore { it[tenantId] = owner.tenantId.value; write(it) }.insertedCount == 1
    else update({ (tenantId eq owner.tenantId.value) and (revision eq expected) }) { write(it) } == 1
}

/** Provider row first, settings row second, as in the write path. Never touch a user's patch. */
internal fun JdbcTransaction.clearTenantProviderRoutes(owner: ResourceOwner.Tenant, providerId: String) {
    with(TenantSharedSettingsTable) {
        val row = selectAll().where { tenantId eq owner.tenantId.value }.forUpdate().singleOrNull() ?: return
        val patch = Json.decodeFromString<SharedSettingsPatch>(row[settingsJson])
        val cleared = patch.withoutProvider(providerId)
        if (cleared == patch) return
        val now = pgClockTimestamp()
        update({ tenantId eq owner.tenantId.value }) {
            it[settingsJson] = Json.encodeToString(cleared)
            it[revision] = row[revision] + 1
            it[updatedAt] = now
        }
    }
}
