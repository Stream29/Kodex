@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.acp.contract.AcpContractJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import java.sql.ResultSet
import java.sql.Timestamp
import java.util.UUID
import javax.sql.DataSource
import kotlin.time.Clock
import kotlin.time.Instant

public class AcpClientConfigConflict(
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

internal data class AcpLaunchKey(
    val environmentId: String,
    val command: String,
    val args: List<String>,
)

internal fun AcpClientConfig.launchKey(): AcpLaunchKey = AcpLaunchKey(environmentId, command, args)

internal fun acpEnvironmentChangeConflict(configId: String): AcpClientConfigConflict =
    AcpClientConfigConflict(
        "Changing the environment of ACP client '$configId' requires creating a new ACP client configuration.",
    )

/** Persistent catalog of registered ACP client executables and their cached options. */
public interface AcpClientConfigStore {
    public suspend fun listClientConfigs(): List<AcpClientConfig>

    public suspend fun getClientConfig(id: String): AcpClientConfig?

    public suspend fun upsertClientConfig(
        id: String?,
        name: String,
        environmentId: String,
        command: String,
        args: List<String>,
        defaults: Map<String, String>,
    ): AcpClientConfig

    public suspend fun deleteClientConfig(id: String): Boolean

    /** Updates cached config options only if the launch identity is still unchanged. */
    public suspend fun cacheClientConfigOptions(
        observed: AcpClientConfig,
        options: List<AcpConfigOption>,
    ): AcpClientConfig?
}

private fun clientConfigIdOrNew(id: String?): String =
    id?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()

/** PostgreSQL implementation of [AcpClientConfigStore] backed by `acp_client_configs`. */
public class PostgresAcpClientConfigStore(
    private val dataSource: DataSource,
) : AcpClientConfigStore {
    private val configListSerializer = ListSerializer(AcpConfigOption.serializer())
    private val stringListSerializer = ListSerializer(String.serializer())
    private val stringMapSerializer = MapSerializer(String.serializer(), String.serializer())

    override suspend fun listClientConfigs(): List<AcpClientConfig> = withContext(Dispatchers.IO) {
        dataSource.connection.use { conn ->
            conn.prepareStatement("SELECT * FROM acp_client_configs ORDER BY name, config_id").use { ps ->
                ps.executeQuery().use { rs ->
                    buildList { while (rs.next()) add(readClientConfig(rs)) }
                }
            }
        }
    }

    override suspend fun getClientConfig(id: String): AcpClientConfig? = withContext(Dispatchers.IO) {
        dataSource.connection.use { conn ->
            conn.prepareStatement("SELECT * FROM acp_client_configs WHERE config_id = ?").use { ps ->
                ps.setString(1, id)
                ps.executeQuery().use { rs -> if (rs.next()) readClientConfig(rs) else null }
            }
        }
    }

    override suspend fun upsertClientConfig(
        id: String?,
        name: String,
        environmentId: String,
        command: String,
        args: List<String>,
        defaults: Map<String, String>,
    ): AcpClientConfig = withContext(Dispatchers.IO) {
        val resolvedId = clientConfigIdOrNew(id)
        dataSource.connection.use { conn ->
            conn.prepareStatement(
                """
                INSERT INTO acp_client_configs(config_id, name, environment_id, command, args_json, defaults_json, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (config_id) DO UPDATE
                SET name = EXCLUDED.name,
                    command = EXCLUDED.command,
                    args_json = EXCLUDED.args_json,
                    defaults_json = EXCLUDED.defaults_json,
                    cached_config_options_json = CASE
                        WHEN acp_client_configs.command = EXCLUDED.command
                         AND acp_client_configs.args_json::jsonb = EXCLUDED.args_json::jsonb
                        THEN acp_client_configs.cached_config_options_json ELSE '[]' END,
                    updated_at = EXCLUDED.updated_at
                WHERE acp_client_configs.environment_id = EXCLUDED.environment_id
                RETURNING *
                """.trimIndent(),
            ).use { ps ->
                ps.setString(1, resolvedId)
                ps.setString(2, name)
                ps.setString(3, environmentId)
                ps.setString(4, command)
                ps.setString(5, AcpContractJson.encodeToString(stringListSerializer, args))
                ps.setString(6, AcpContractJson.encodeToString(stringMapSerializer, defaults))
                ps.setTimestamp(7, Timestamp(Clock.System.now().toEpochMilliseconds()))
                ps.executeQuery().use { rs ->
                    if (!rs.next()) {
                        throw acpEnvironmentChangeConflict(resolvedId)
                    }
                    readClientConfig(rs)
                }
            }
        }
    }

    override suspend fun deleteClientConfig(id: String): Boolean = withContext(Dispatchers.IO) {
        dataSource.connection.use { conn ->
            val prevAutoCommit = conn.autoCommit
            conn.autoCommit = false
            try {
                // Check the current provider binding across all persisted Agents (including archived
                // Sessions and completed subagents) without enforcing a hard FK on historical Revert/Fork.
                val hasCurrentReference = conn.prepareStatement(
                    """
                    SELECT 1 FROM agents a
                    WHERE a.provider_config->>'type' = 'acp' AND a.provider_config->>'clientConfigId' = ?
                    LIMIT 1
                    """.trimIndent(),
                ).use { ps ->
                    ps.setString(1, id)
                    ps.executeQuery().use { it.next() }
                }
                if (hasCurrentReference) {
                    throw AcpClientConfigConflict(
                        "The ACP client configuration is still referenced by an existing Agent (including archived Sessions and completed subagents). Switch its configuration or delete the owning Session first.",
                    )
                }
                val deleted = conn.prepareStatement("DELETE FROM acp_client_configs WHERE config_id = ?").use { ps ->
                    ps.setString(1, id)
                    ps.executeUpdate() > 0
                }
                conn.commit()
                deleted
            } catch (failure: Throwable) {
                runCatching { conn.rollback() }.onFailure(failure::addSuppressed)
                throw failure
            } finally {
                conn.autoCommit = prevAutoCommit
            }
        }
    }

    override suspend fun cacheClientConfigOptions(
        observed: AcpClientConfig,
        options: List<AcpConfigOption>,
    ): AcpClientConfig? = withContext(Dispatchers.IO) {
        dataSource.connection.use { conn ->
            conn.prepareStatement(
                """
                UPDATE acp_client_configs SET cached_config_options_json = ?, updated_at = ?
                WHERE config_id = ? AND environment_id = ? AND command = ? AND args_json::jsonb = ?::jsonb
                RETURNING *
                """.trimIndent(),
            ).use { ps ->
                ps.setString(1, AcpContractJson.encodeToString(configListSerializer, options))
                ps.setTimestamp(2, Timestamp(Clock.System.now().toEpochMilliseconds()))
                ps.setString(3, observed.id)
                ps.setString(4, observed.environmentId)
                ps.setString(5, observed.command)
                ps.setString(6, AcpContractJson.encodeToString(stringListSerializer, observed.args))
                ps.executeQuery().use { rs -> if (rs.next()) readClientConfig(rs) else null }
            }
        }
    }

    private fun readClientConfig(rs: ResultSet): AcpClientConfig = AcpClientConfig(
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

/** In-memory [AcpClientConfigStore] for tests and isolated harnesses. */
public class InMemoryAcpClientConfigStore(
    private val hasActiveSessionReference: (String) -> Boolean = { false },
) : AcpClientConfigStore {
    private val mutex = Mutex()
    private val configs = linkedMapOf<String, AcpClientConfig>()

    override suspend fun listClientConfigs(): List<AcpClientConfig> = mutex.withLock {
        configs.values.sortedWith(compareBy<AcpClientConfig> { it.name }.thenBy { it.id })
    }

    override suspend fun getClientConfig(id: String): AcpClientConfig? = mutex.withLock {
        configs[id]
    }

    override suspend fun upsertClientConfig(
        id: String?,
        name: String,
        environmentId: String,
        command: String,
        args: List<String>,
        defaults: Map<String, String>,
    ): AcpClientConfig = mutex.withLock {
        val resolvedId = clientConfigIdOrNew(id)
        val existing = configs[resolvedId]
        if (existing != null && existing.environmentId != environmentId) {
            throw acpEnvironmentChangeConflict(resolvedId)
        }
        val nextArgs = args.toList()
        val sameLaunchKey = existing != null && existing.launchKey() == AcpLaunchKey(environmentId, command, nextArgs)
        val next = AcpClientConfig(
            id = resolvedId,
            name = name,
            environmentId = environmentId,
            command = command,
            args = nextArgs,
            defaults = defaults.toMap(),
            cachedConfigOptions = if (sameLaunchKey) existing.cachedConfigOptions.toList() else emptyList(),
            updatedAt = Clock.System.now(),
        )
        configs[resolvedId] = next
        next
    }

    override suspend fun deleteClientConfig(id: String): Boolean = mutex.withLock {
        if (hasActiveSessionReference(id)) {
            throw AcpClientConfigConflict(
                "The ACP client configuration is still referenced by an existing Agent (including archived Sessions and completed subagents). Switch its configuration or delete the owning Session first.",
            )
        }
        configs.remove(id) != null
    }

    override suspend fun cacheClientConfigOptions(
        observed: AcpClientConfig,
        options: List<AcpConfigOption>,
    ): AcpClientConfig? = mutex.withLock {
        val existing = configs[observed.id] ?: return@withLock null
        if (existing.launchKey() != observed.launchKey()) {
            return@withLock null
        }
        val updated = existing.copy(
            cachedConfigOptions = options.toList(),
            updatedAt = Clock.System.now(),
        )
        configs[observed.id] = updated
        updated
    }
}
