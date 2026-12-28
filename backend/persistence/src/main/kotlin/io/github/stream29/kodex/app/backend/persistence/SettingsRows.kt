package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Recorded
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.eventbus.postgres.pgClockTimestamp
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.isDownwardClosedReference
import io.github.stream29.kodex.provider.BoundSharedResources
import io.github.stream29.kodex.provider.SharedAcpResource
import io.github.stream29.kodex.provider.SharedProviderResource
import io.github.stream29.kodex.provider.SharedSettingsResources
import io.github.stream29.kodex.provider.selectedValue
import io.github.stream29.kodex.provider.withoutProvider
import io.github.stream29.kodex.rpc.models.EffectiveSharedSettings
import io.github.stream29.kodex.rpc.models.SharedSettingsPatch
import io.github.stream29.kodex.rpc.models.SharedSettingsSnapshot
import io.github.stream29.kodex.rpc.models.evalSharedSettings
import io.github.stream29.kodex.rpc.models.requireSettingsDirectory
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

internal fun List<AgentCwd>.validatedDirs(): List<AgentCwd> =
    mapTo(linkedSetOf(), ::requireSettingsDirectory).toList()

internal sealed interface SettingsLayerBaseline {
    val patch: SharedSettingsPatch

    data class User(
        override val patch: SharedSettingsPatch,
        val rejectedTenantContextDirs: List<AgentCwd>,
        val userCustomContextDirs: List<AgentCwd>,
    ) : SettingsLayerBaseline

    data class Tenant(
        override val patch: SharedSettingsPatch,
        val tenantContextDirs: List<AgentCwd>,
    ) : SettingsLayerBaseline
}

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
    Json.decodeFromString<SharedSettingsPatch>(raw ?: "{}").also { patch ->
        patch.defaultWorkspace.selectedValue?.let(::requireSettingsDirectory)
    }

internal fun decodeSettingsDirsStrict(raw: String?): List<AgentCwd> {
    val decoded = Json.decodeFromString<List<AgentCwd>>(raw ?: "[]")
    val validated = decoded.validatedDirs()
    require(validated.size == decoded.size) { "Duplicate settings directory entry." }
    return validated
}

internal fun ResultSet.settingsDirs(index: Int): List<AgentCwd> =
    decodeSettingsDirsStrict(getString(index))

/** Unlocked baseline for comparison only. The conditional write still decides the CAS. */
internal fun JdbcTransaction.readSettingsBaseline(owner: ResourceOwner, expected: Long): SettingsLayerBaseline? =
    when (owner) {
        is ResourceOwner.User -> if (expected == 0L) {
            SettingsLayerBaseline.User(SharedSettingsPatch(), emptyList(), emptyList())
        } else with(UserSharedSettingsTable) {
            select(settingsJson, rejectedTenantContextDirsJson, customContextDirsJson)
                .where { (userId eq owner.userId.value) and (revision eq expected) }
                .singleOrNull()?.let { row ->
                    SettingsLayerBaseline.User(
                        patch = decodeSettingsPatch(row[settingsJson]),
                        rejectedTenantContextDirs = decodeSettingsDirsStrict(row[rejectedTenantContextDirsJson]),
                        userCustomContextDirs = decodeSettingsDirsStrict(row[customContextDirsJson]),
                    )
                }
        }
        is ResourceOwner.Tenant -> if (expected == 0L) {
            SettingsLayerBaseline.Tenant(SharedSettingsPatch(), emptyList())
        } else with(TenantSharedSettingsTable) {
            select(settingsJson, contextDirsJson)
                .where { (tenantId eq owner.tenantId.value) and (revision eq expected) }
                .singleOrNull()?.let { row ->
                    SettingsLayerBaseline.Tenant(
                        patch = decodeSettingsPatch(row[settingsJson]),
                        tenantContextDirs = decodeSettingsDirsStrict(row[contextDirsJson]),
                    )
                }
        }
        ResourceOwner.Platform -> error("Platform settings are not writable.")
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
    SharedSettingsSnapshot(
        userPatch = decodeSettingsPatch(rows.getString(1)),
        tenantPatch = decodeSettingsPatch(rows.getString(2)),
        tenantContextDirs = rows.settingsDirs(3),
        rejectedTenantContextDirs = rows.settingsDirs(4),
        userCustomContextDirs = rows.settingsDirs(5),
        userRevision = userRevision,
        tenantRevision = rows.getLong(7),
    )
}

private fun parseProviderProtocol(raw: String): ProviderProtocol = when (raw) {
    "chatgpt_oauth" -> ProviderProtocol.ChatGptOAuth
    "codex_api" -> ProviderProtocol.CodexApi
    "deepseek_responses" -> ProviderProtocol.DeepSeekResponses
    "gemini_interactions" -> ProviderProtocol.GeminiInteractions
    else -> error("Unknown provider protocol: $raw")
}

/** One bounded query, including the environment behind an ACP client. No credentials leave SQL. */
internal fun JdbcTransaction.bindResources(
    owner: ResourceOwner,
    settings: EffectiveSharedSettings,
    forWrite: Boolean,
    extraEnvironmentIds: Collection<String> = emptyList(),
    onLockedProvider: ((String, ResourceOwner) -> Unit)? = null,
): BoundSharedResources {
    val runner = settings.defaultRunner.selectedValue
    val runnerProviderId = when (runner) {
        is Recorded.Current -> (runner.value as? LlmConfig.Structured)?.providerId
        is Recorded.Legacy -> runner.value.providerId
        null -> null
    }
    val sessionTitleProviderId = when (val title = settings.sessionTitle.selectedValue) {
        is Recorded.Current -> title.value.providerId
        is Recorded.Legacy -> title.value.providerId
        null -> null
    }
    val webSearchProviderId = settings.webSearchProvider.selectedValue
    val imageProviderId = settings.imageProvider.selectedValue
    val acpClientConfigId = when (runner) {
        is Recorded.Current -> (runner.value as? LlmConfig.Acp)?.clientConfigId
        is Recorded.Legacy, null -> null
    }
    val environmentIds = sortedSetOf<String>()
    settings.defaultWorkspace.selectedValue?.environmentId?.let(environmentIds::add)
    environmentIds.addAll(extraEnvironmentIds)
    if (runnerProviderId == null &&
        sessionTitleProviderId == null &&
        webSearchProviderId == null &&
        imageProviderId == null &&
        acpClientConfigId == null &&
        environmentIds.isEmpty()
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
                        WHEN protocol = 'gemini_interactions'
                        THEN nullif(btrim(api_key), '') IS NOT NULL AND gemini_store IS NOT NULL
                        ELSE nullif(btrim(api_key), '') IS NOT NULL AND nullif(btrim(base_url), '') IS NOT NULL END AS usable
              FROM cloud_providers, scope WHERE id IN (?, ?, ?, ?) AND
                  (owner_kind = 'platform' OR (tenant_id = tenant AND (user_id IS NULL OR user_id = principal)))
              ORDER BY id $lock),
        c AS (SELECT config_id, owner_kind, tenant_id, user_id, environment_id FROM acp_client_configs, scope
              WHERE config_id = ? AND tenant_id = tenant AND (user_id IS NULL OR user_id = principal)
              ORDER BY config_id $lock),
        e AS (SELECT environment_id, owner_kind, tenant_id, user_id FROM cloud_environments, scope
              WHERE (environment_id = ANY(?::text[]) OR environment_id IN (SELECT environment_id FROM c))
                AND tenant_id = tenant AND (user_id IS NULL OR user_id = principal) AND revoked_at IS NULL
              ORDER BY environment_id $lock)
        SELECT 'provider', id, owner_kind, tenant_id, user_id, capabilities_json, protocol FROM p WHERE usable OR ?
        UNION ALL SELECT 'acp', config_id, owner_kind, tenant_id, user_id, environment_id, NULL FROM c
        UNION ALL SELECT 'environment', environment_id, owner_kind, tenant_id, user_id, NULL, NULL FROM e"""
    val jdbc = connection.connection as Connection
    val environmentIdArray = jdbc.createArrayOf("text", environmentIds.toTypedArray())
    try {
        jdbc.prepareStatement(sql).use { statement ->
            statement.setString(1, owner.dbTenantId)
            statement.setString(2, owner.dbUserId)
            statement.setString(3, runnerProviderId)
            statement.setString(4, sessionTitleProviderId)
            statement.setString(5, webSearchProviderId)
            statement.setString(6, imageProviderId)
            statement.setString(7, acpClientConfigId)
            statement.setArray(8, environmentIdArray)
            statement.setBoolean(9, forWrite)
            statement.executeQuery().use { rows ->
                while (rows.next()) {
                    val id = rows.getString(2)
                    val target = resourceOwner(rows.getString(3), rows.getString(4), rows.getString(5))
                    when (rows.getString(1)) {
                        "provider" -> {
                            val capabilities = Json.decodeFromString<Set<ProviderCapability>>(rows.getString(6))
                            val protocol = parseProviderProtocol(rows.getString(7))
                            providers[id] = SharedProviderResource(target, capabilities, protocol)
                            if (forWrite) onLockedProvider?.invoke(id, target)
                        }
                        "acp" -> clients[id] = SharedAcpResource(target, rows.getString(6))
                        "environment" -> environments[id] = target
                    }
                }
            }
        }
    } finally {
        environmentIdArray.free()
    }
    if (extraEnvironmentIds.isNotEmpty()) {
        require(
            extraEnvironmentIds.all { envId ->
                val target = environments[envId]
                target != null && target != ResourceOwner.Platform && owner.isDownwardClosedReference(target)
            },
        ) {
            "A shared setting references an unavailable or incompatible resource."
        }
    }
    return SharedSettingsResources(providers, environments, clients).bind(owner, settings)
}

/** Lock the tenant settings row in shared mode after all resource locks; never lock resources afterward. */
internal fun JdbcTransaction.requireTenantContextDirsContain(
    owner: ResourceOwner.User,
    addedRejected: List<AgentCwd>,
) {
    if (addedRejected.isEmpty()) return
    val tenantDirs = (connection.connection as Connection).prepareStatement(
        "SELECT context_dirs_json FROM tenant_shared_settings WHERE tenant_id = ? FOR SHARE",
    ).use { statement ->
        statement.setString(1, owner.tenantId.value)
        statement.executeQuery().use { rows ->
            if (!rows.next()) emptyList() else decodeSettingsDirsStrict(rows.getString(1))
        }
    }
    val allowed = tenantDirs.toSet()
    require(addedRejected.all { it in allowed }) {
        "A rejected context directory is not present in tenant settings."
    }
}

internal fun JdbcTransaction.saveUserSettings(
    owner: ResourceOwner.User, expected: Long, patch: SharedSettingsPatch, rejected: List<AgentCwd>, custom: List<AgentCwd>,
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
    owner: ResourceOwner.Tenant, expected: Long, patch: SharedSettingsPatch, dirs: List<AgentCwd>,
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
        val patch = decodeSettingsPatch(row[settingsJson])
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
