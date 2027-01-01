@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.agentstorage.postgres.CatalogHintKeys
import io.github.stream29.kodex.scheduler.postgres.hintAfterCommit
import io.github.stream29.kodex.scheduler.postgres.hintCatalogAfterCommit
import io.github.stream29.kodex.acp.backend.AcpClientConfigConflict
import io.github.stream29.kodex.acp.backend.AcpClientConfigStore
import io.github.stream29.kodex.acp.backend.AcpClientScopeTransferResult
import io.github.stream29.kodex.acp.backend.AcpLaunchKey
import io.github.stream29.kodex.acp.backend.acpEnvironmentChangeConflict
import io.github.stream29.kodex.acp.backend.launchKey
import io.github.stream29.kodex.acp.backend.validateAcpClientDefaults
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.acp.contract.AcpContractJson
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresErrorKind
import io.github.stream29.kodex.agentstorage.postgres.PostgresFailure
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.resolveResourceScopeTransfer
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Timestamp
import java.util.UUID
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer

private fun clientConfigIdOrNew(id: String?): String =
    id?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()

private const val VisibleConfig = "c.tenant_id = ? AND (c.owner_kind = 'tenant' OR c.user_id = ?)"
private const val OwnedConfig = "owner_kind = ? AND tenant_id = ? AND user_id IS NOT DISTINCT FROM ?"
private const val ClientConfigColumns =
    "owner_kind, tenant_id, user_id, config_id, name, environment_id, command, args_json, defaults_json, cached_config_options_json, updated_at"
private const val AliasedClientConfigColumns =
    "c.owner_kind, c.tenant_id, c.user_id, c.config_id, c.name, c.environment_id, c.command, c.args_json, c.defaults_json, c.cached_config_options_json, c.updated_at"

private fun PreparedStatement.bindOwner(start: Int, owner: ResourceOwner) {
    setString(start, owner.dbKind)
    setString(start + 1, owner.dbTenantId)
    setString(start + 2, owner.dbUserId)
}

/** PostgreSQL implementation of [AcpClientConfigStore] backed by `acp_client_configs`. */
public class PostgresAcpClientConfigStore(
    private val database: PostgresDatabase,
) : AcpClientConfigStore {
    private val configListSerializer = ListSerializer(AcpConfigOption.serializer())
    private val stringListSerializer = ListSerializer(String.serializer())
    private val stringMapSerializer = MapSerializer(String.serializer(), String.serializer())

    private suspend fun <T> withReadOnlyConnection(
        read: Connection.() -> T,
    ): T = database.suspendTransaction {
        val jdbc = connection.connection as Connection
        jdbc.isReadOnly = true
        jdbc.read()
    }

    override suspend fun listClientConfigs(caller: UserContext): List<AcpClientConfig> = withReadOnlyConnection {
        prepareStatement("SELECT $AliasedClientConfigColumns FROM acp_client_configs c WHERE $VisibleConfig ORDER BY name, config_id").use { ps ->
            ps.setString(1, caller.tenantId.value)
            ps.setString(2, caller.userId.value)
            ps.executeQuery().use { rs ->
                buildList { while (rs.next()) add(readClientConfig(rs)) }
            }
        }
    }

    override suspend fun bindClientConfig(caller: UserContext, id: String): AcpClientConfig? = withReadOnlyConnection {
        prepareStatement(
            """
            SELECT $AliasedClientConfigColumns FROM acp_client_configs c
            JOIN cloud_environments e ON e.environment_id = c.environment_id AND e.tenant_id = c.tenant_id
            WHERE c.config_id = ? AND $VisibleConfig AND e.revoked_at IS NULL
              AND (e.owner_kind = 'tenant' OR e.user_id = c.user_id)
            """.trimIndent(),
        ).use { ps ->
            ps.setString(1, id)
            ps.setString(2, caller.tenantId.value)
            ps.setString(3, caller.userId.value)
            ps.executeQuery().use { rs -> if (rs.next()) readClientConfig(rs) else null }
        }
    }

    override suspend fun upsertClientConfig(
        caller: UserContext,
        owner: ResourceOwner,
        id: String?,
        name: String,
        environmentId: String,
        command: String,
        args: List<String>,
        defaults: Map<String, String>,
    ): AcpClientConfig = try {
        require(name.isNotBlank()) { "ACP client name must not be blank." }
        val resolvedId = clientConfigIdOrNew(id)
        val trimmedName = name.trim()
        val nextLaunchKey = AcpLaunchKey(environmentId, command, args)
        val argsJson = AcpContractJson.encodeToString(stringListSerializer, args)
        val defaultsJson = AcpContractJson.encodeToString(stringMapSerializer, defaults)
        database.suspendTransaction {
            requireResourceWrite(caller, owner)
            requireEnvironmentBinding(owner, environmentId)
            val conn = connection.connection as Connection
            val saved = saveClientConfigLocked(
                conn = conn,
                owner = owner,
                resolvedId = resolvedId,
                trimmedName = trimmedName,
                nextLaunchKey = nextLaunchKey,
                argsJson = argsJson,
                defaults = defaults,
                defaultsJson = defaultsJson,
            )
            hintAfterCommit(ConfigHint.Acp)
            hintCatalogAfterCommit(CatalogHintKeys.acpConfig(saved.id))
            saved
        }
    } catch (failure: PostgresFailure) {
        if (failure.kind != PostgresErrorKind.UniqueViolation) throw failure
        throw AcpClientConfigConflict("ACP client name is already in use.")
    }

    private fun saveClientConfigLocked(
        conn: Connection,
        owner: ResourceOwner,
        resolvedId: String,
        trimmedName: String,
        nextLaunchKey: AcpLaunchKey,
        argsJson: String,
        defaults: Map<String, String>,
        defaultsJson: String,
    ): AcpClientConfig {
        repeat(2) {
            val existing = conn.prepareStatement(
                "SELECT $ClientConfigColumns FROM acp_client_configs WHERE config_id = ? FOR UPDATE",
            ).use { ps ->
                ps.setString(1, resolvedId)
                ps.executeQuery().use { rs -> if (rs.next()) readClientConfig(rs) else null }
            }
            if (existing != null) {
                if (existing.owner != owner) {
                    throw AcpClientConfigConflict("ACP client '$resolvedId' cannot be modified in this scope.")
                }
                if (existing.environmentId != nextLaunchKey.environmentId) {
                    throw acpEnvironmentChangeConflict(resolvedId)
                }
                validateAcpClientDefaults(existing, nextLaunchKey, defaults)
                val keepCache = existing.launchKey() == nextLaunchKey
                return conn.prepareStatement(
                    """
                    UPDATE acp_client_configs
                    SET name = ?,
                        command = ?,
                        args_json = ?,
                        defaults_json = ?,
                        cached_config_options_json = CASE WHEN ? THEN cached_config_options_json ELSE '[]' END,
                        updated_at = ?
                    WHERE config_id = ? AND environment_id = ? AND $OwnedConfig
                    RETURNING $ClientConfigColumns
                    """.trimIndent(),
                ).use { ps ->
                    ps.setString(1, trimmedName)
                    ps.setString(2, nextLaunchKey.command)
                    ps.setString(3, argsJson)
                    ps.setString(4, defaultsJson)
                    ps.setBoolean(5, keepCache)
                    ps.setTimestamp(6, Timestamp(Clock.System.now().toEpochMilliseconds()))
                    ps.setString(7, resolvedId)
                    ps.setString(8, nextLaunchKey.environmentId)
                    ps.bindOwner(9, owner)
                    ps.executeQuery().use { rs ->
                        check(rs.next()) { "Locked ACP client '$resolvedId' changed before update." }
                        readClientConfig(rs)
                    }
                }
            }
            validateAcpClientDefaults(existing = null, nextLaunchKey = nextLaunchKey, defaults = defaults)
            val inserted = conn.prepareStatement(
                """
                INSERT INTO acp_client_configs(config_id, name, environment_id, command, args_json, defaults_json, updated_at,
                                               owner_kind, tenant_id, user_id)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (config_id) DO NOTHING
                RETURNING $ClientConfigColumns
                """.trimIndent(),
            ).use { ps ->
                ps.setString(1, resolvedId)
                ps.setString(2, trimmedName)
                ps.setString(3, nextLaunchKey.environmentId)
                ps.setString(4, nextLaunchKey.command)
                ps.setString(5, argsJson)
                ps.setString(6, defaultsJson)
                ps.setTimestamp(7, Timestamp(Clock.System.now().toEpochMilliseconds()))
                ps.bindOwner(8, owner)
                ps.executeQuery().use { rs -> if (rs.next()) readClientConfig(rs) else null }
            }
            if (inserted != null) return inserted
        }
        throw AcpClientConfigConflict("ACP client '$resolvedId' changed concurrently.")
    }

    override suspend fun deleteClientConfig(caller: UserContext, owner: ResourceOwner, id: String): Boolean = database.suspendTransaction {
        requireResourceWrite(caller, owner)
        val conn = connection.connection as Connection
        val deleted = conn.prepareStatement("DELETE FROM acp_client_configs WHERE config_id = ? AND $OwnedConfig").use { ps ->
            ps.setString(1, id)
            ps.bindOwner(2, owner)
            ps.executeUpdate() > 0
        }
        if (deleted) {
            hintAfterCommit(ConfigHint.Acp)
            hintCatalogAfterCommit(CatalogHintKeys.acpConfig(id))
        }
        deleted
    }

    override suspend fun cacheClientConfigOptions(
        caller: UserContext,
        observed: AcpClientConfig,
        options: List<AcpConfigOption>,
    ): AcpClientConfig? = database.suspendTransaction {
        val owner = requireNotNull(observed.owner)
        requireResourceWrite(caller, owner)
        requireEnvironmentBinding(owner, observed.environmentId)
        val conn = connection.connection as Connection
        val updated = conn.prepareStatement(
            """
            UPDATE acp_client_configs SET cached_config_options_json = ?, updated_at = ?
            WHERE config_id = ? AND environment_id = ? AND command = ? AND args_json::jsonb = ?::jsonb
              AND $OwnedConfig
            RETURNING $ClientConfigColumns
            """.trimIndent(),
        ).use { ps ->
            ps.setString(1, AcpContractJson.encodeToString(configListSerializer, options))
            ps.setTimestamp(2, Timestamp(Clock.System.now().toEpochMilliseconds()))
            ps.setString(3, observed.id)
            ps.setString(4, observed.environmentId)
            ps.setString(5, observed.command)
            ps.setString(6, AcpContractJson.encodeToString(stringListSerializer, observed.args))
            ps.bindOwner(7, owner)
            ps.executeQuery().use { rs -> if (rs.next()) readClientConfig(rs) else null }
        }
        if (updated != null) {
            hintAfterCommit(ConfigHint.Acp)
            hintCatalogAfterCommit(CatalogHintKeys.acpConfig(updated.id))
        }
        updated
    }

    override suspend fun transferClientConfigScope(
        caller: UserContext,
        id: String,
        targetScope: ResourceScope,
    ): AcpClientScopeTransferResult = try {
        database.suspendTransaction {
            if (!hasScopeTransferAuthority(caller)) return@suspendTransaction AcpClientScopeTransferResult.Forbidden
            val conn = connection.connection as Connection
            val currentOwner = conn.prepareStatement(
                "SELECT owner_kind, tenant_id, user_id FROM acp_client_configs WHERE config_id = ? FOR UPDATE",
            ).use { ps ->
                ps.setString(1, id)
                ps.executeQuery().use { rs ->
                    if (!rs.next()) return@suspendTransaction AcpClientScopeTransferResult.NotFound
                    resourceOwner(rs.getString(1), rs.getString(2), rs.getString(3))
                }
            }
            val nextOwner = resolveResourceScopeTransfer(caller, currentOwner, targetScope)
                ?: return@suspendTransaction AcpClientScopeTransferResult.Forbidden
            if (nextOwner == currentOwner) {
                return@suspendTransaction AcpClientScopeTransferResult.Transferred(currentOwner, changed = false)
            }
            val updated = conn.prepareStatement(
                """UPDATE acp_client_configs SET owner_kind = ?, user_id = ?, updated_at = ?
                   WHERE config_id = ? AND $OwnedConfig""",
            ).use { ps ->
                ps.setString(1, nextOwner.dbKind)
                ps.setString(2, nextOwner.dbUserId)
                ps.setTimestamp(3, Timestamp(Clock.System.now().toEpochMilliseconds()))
                ps.setString(4, id)
                ps.bindOwner(5, currentOwner)
                ps.executeUpdate()
            }
            check(updated == 1)
            hintAfterCommit(ConfigHint.Acp)
            hintCatalogAfterCommit(CatalogHintKeys.acpConfig(id))
            hintCatalogAfterCommit(CatalogHintKeys.acpScope(caller.tenantId))
            AcpClientScopeTransferResult.Transferred(nextOwner, changed = true)
        }
    } catch (failure: PostgresFailure) {
        if (failure.kind == PostgresErrorKind.UniqueViolation) AcpClientScopeTransferResult.NameConflict else throw failure
    }

    private fun readClientConfig(rs: ResultSet): AcpClientConfig = AcpClientConfig(
        owner = resourceOwner(rs.getString("owner_kind"), rs.getString("tenant_id"), rs.getString("user_id")),
        id = rs.getString("config_id"),
        name = rs.getString("name"),
        environmentId = rs.getString("environment_id"),
        command = rs.getString("command"),
        args = AcpContractJson.decodeFromString(stringListSerializer, rs.getString("args_json")),
        defaults = AcpContractJson.decodeFromString(stringMapSerializer, rs.getString("defaults_json")),
        cachedConfigOptions = AcpContractJson.decodeFromString(configListSerializer, rs.getString("cached_config_options_json")),
        updatedAt = Instant.fromEpochMilliseconds(rs.getTimestamp("updated_at").time),
    )
}
