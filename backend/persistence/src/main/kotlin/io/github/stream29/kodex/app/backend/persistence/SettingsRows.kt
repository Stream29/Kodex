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
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Types
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.statements.UpdateBuilder
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update

internal fun List<String>.normalizedDirs(): List<String> = mapTo(linkedSetOf(), ::normalizeContextPath).toList()

private const val SettingsPatchColumns = "u.settings_json, t.settings_json"
private const val SettingsSnapshotColumns =
    """d.user_settings_json, d.tenant_settings_json, d.context_dirs_json,
       d.rejected_tenant_context_dirs_json, d.custom_context_dirs_json, d.ur, d.tr"""
private const val SettingsSnapshotLateralJoin =
    """LEFT JOIN LATERAL (
           SELECT u.settings_json AS user_settings_json, t.settings_json AS tenant_settings_json,
                  t.context_dirs_json, u.rejected_tenant_context_dirs_json, u.custom_context_dirs_json,
                  coalesce(u.revision, 0) AS ur, coalesce(t.revision, 0) AS tr
       ) d ON ROW(d.ur, d.tr) IS DISTINCT FROM ROW(?::bigint, ?::bigint)"""
private const val SettingsMembershipFrom =
    """FROM users a LEFT JOIN user_shared_settings u ON u.user_id = a.user_id
       LEFT JOIN tenant_shared_settings t ON t.tenant_id = a.tenant_id"""
private const val SettingsMembershipWhere =
    "WHERE a.user_id = ? AND a.tenant_id = ? AND a.deleting_at IS NULL"

internal fun decodeSettingsPatch(raw: String?): SharedSettingsPatch =
    Json.decodeFromString<SharedSettingsPatch>(raw ?: "{}")

internal fun ResultSet.settingsDirs(index: Int): List<String> =
    Json.decodeFromString<List<String>>(getString(index) ?: "[]").normalizedDirs()

/** Unlocked baseline for comparison only. The conditional write still decides the CAS. */
internal fun JdbcTransaction.readSettingsBaseline(owner: ResourceOwner, expected: Long): SharedSettingsPatch? {
    if (expected == 0L) return SharedSettingsPatch()
    val raw = when (owner) {
        is ResourceOwner.User -> with(UserSharedSettingsTable) {
            select(settingsJson).where { (userId eq owner.userId.value) and (revision eq expected) }
                .singleOrNull()?.get(settingsJson)
        }
        is ResourceOwner.Tenant -> with(TenantSharedSettingsTable) {
            select(settingsJson).where { (tenantId eq owner.tenantId.value) and (revision eq expected) }
                .singleOrNull()?.get(settingsJson)
        }
        ResourceOwner.Platform -> error("Platform settings are not writable.")
    } ?: return null
    return try {
        decodeSettingsPatch(raw)
    } catch (_: IllegalArgumentException) {
        // A known-revision replacement can repair unreadable JSON, but no reference is grandfathered.
        SharedSettingsPatch()
    }
}

/** The user row anchors both optional settings rows in a single PostgreSQL snapshot. */
private fun <T> JdbcTransaction.readSettingsRow(
    caller: UserContext,
    columns: String,
    lateralJoin: String = "",
    bindLeading: (PreparedStatement) -> Int = { 1 },
    map: (ResultSet) -> T,
): T {
    val joinClause = if (lateralJoin.isEmpty()) "" else " $lateralJoin"
    return (connection.connection as Connection).prepareStatement(
        "SELECT $columns $SettingsMembershipFrom$joinClause $SettingsMembershipWhere",
    ).use { statement ->
        val callerIndex = bindLeading(statement)
        statement.setString(callerIndex, caller.userId.value)
        statement.setString(callerIndex + 1, caller.tenantId.value)
        statement.executeQuery().use { rows ->
            require(rows.next()) { "Membership is unavailable." }
            map(rows)
        }
    }
}

internal fun JdbcTransaction.readEffectiveSettings(caller: UserContext): EffectiveSharedSettings =
    readSettingsRow(caller, SettingsPatchColumns) { rows ->
        evalSharedSettings(decodeSettingsPatch(rows.getString(1)), decodeSettingsPatch(rows.getString(2)))
    }

internal fun JdbcTransaction.readSettings(caller: UserContext): SharedSettingsSnapshot =
    checkNotNull(readSettings(caller, seen = null))

internal fun JdbcTransaction.readSettings(
    caller: UserContext,
    seen: Pair<Long, Long>?,
): SharedSettingsSnapshot? = readSettingsRow(
    caller = caller,
    columns = SettingsSnapshotColumns,
    lateralJoin = SettingsSnapshotLateralJoin,
    bindLeading = { statement ->
        if (seen == null) {
            statement.setNull(1, Types.BIGINT)
            statement.setNull(2, Types.BIGINT)
        } else {
            statement.setLong(1, seen.first)
            statement.setLong(2, seen.second)
        }
        3
    },
) { rows ->
    val userRevision = rows.getLong(6)
    if (rows.wasNull()) return@readSettingsRow null
    val tenantRevision = rows.getLong(7)
    fun dirs(index: Int) = rows.settingsDirs(index)
    val user = decodeSettingsPatch(rows.getString(1))
    val tenant = decodeSettingsPatch(rows.getString(2))
    val inherited = dirs(3)
    val rejected = dirs(4)
    val custom = dirs(5)
    SharedSettingsSnapshot(
        user, tenant, evalSharedSettings(user, tenant), inherited, rejected, custom,
        effectiveContextDirs(inherited, rejected, custom), userRevision, tenantRevision,
    )
}

/** One bounded query, including the environment behind an ACP client. No credentials leave SQL. */
internal fun JdbcTransaction.bindResources(
    owner: ResourceOwner, settings: EffectiveSharedSettings, forWrite: Boolean,
    onLockedSearch: ((ResourceOwner, Long) -> Unit)? = null,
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
        p AS (SELECT id, owner_kind, tenant_id, user_id, capabilities_json, protocol, generation,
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
        SELECT 'provider', id, owner_kind, tenant_id, user_id, capabilities_json, protocol, generation FROM p WHERE usable OR ?
        UNION ALL SELECT 'acp', config_id, owner_kind, tenant_id, user_id, environment_id, NULL, NULL::bigint FROM c
        UNION ALL SELECT 'environment', environment_id, owner_kind, tenant_id, user_id, NULL, NULL, NULL::bigint FROM e"""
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
                        if (forWrite && id == webSearchProviderId) onLockedSearch?.invoke(target, rows.getLong(8))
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
        row[rejectedTenantContextDirsJson] = Json.encodeToString(rejected)
        row[customContextDirsJson] = Json.encodeToString(custom)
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
        row[contextDirsJson] = Json.encodeToString(dirs)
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
