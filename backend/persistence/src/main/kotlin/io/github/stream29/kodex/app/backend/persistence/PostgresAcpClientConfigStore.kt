@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.acp.backend.AcpClientConfigStore
import io.github.stream29.kodex.acp.backend.acpEnvironmentChangeConflict
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.acp.contract.AcpContractJson
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.eventbus.postgres.acpClientConfigsChannel
import io.github.stream29.kodex.eventbus.postgres.pgNotifyChannel
import java.sql.Connection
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

/** PostgreSQL implementation of [AcpClientConfigStore] backed by `acp_client_configs`. */
public class PostgresAcpClientConfigStore(
    private val database: PostgresDatabase,
    private val notifyChannel: String? = acpClientConfigsChannel(database.schema),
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

    override suspend fun listClientConfigs(): List<AcpClientConfig> = withReadOnlyConnection {
        prepareStatement("SELECT * FROM acp_client_configs ORDER BY name, config_id").use { ps ->
            ps.executeQuery().use { rs ->
                buildList { while (rs.next()) add(readClientConfig(rs)) }
            }
        }
    }

    override suspend fun getClientConfig(id: String): AcpClientConfig? = withReadOnlyConnection {
        prepareStatement("SELECT * FROM acp_client_configs WHERE config_id = ?").use { ps ->
            ps.setString(1, id)
            ps.executeQuery().use { rs -> if (rs.next()) readClientConfig(rs) else null }
        }
    }

    override suspend fun upsertClientConfig(
        id: String?,
        name: String,
        environmentId: String,
        command: String,
        args: List<String>,
        defaults: Map<String, String>,
    ): AcpClientConfig {
        val resolvedId = clientConfigIdOrNew(id)
        return database.suspendTransaction {
            val conn = connection.connection as Connection
            val saved = conn.prepareStatement(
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
            notifyChannel?.let(::pgNotifyChannel)
            saved
        }
    }

    override suspend fun deleteClientConfig(id: String): Boolean = database.suspendTransaction {
        val conn = connection.connection as Connection
        val deleted = conn.prepareStatement("DELETE FROM acp_client_configs WHERE config_id = ?").use { ps ->
            ps.setString(1, id)
            ps.executeUpdate() > 0
        }
        if (deleted) notifyChannel?.let(::pgNotifyChannel)
        deleted
    }

    override suspend fun cacheClientConfigOptions(
        observed: AcpClientConfig,
        options: List<AcpConfigOption>,
    ): AcpClientConfig? = database.suspendTransaction {
        val conn = connection.connection as Connection
        val updated = conn.prepareStatement(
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
        if (updated != null) notifyChannel?.let(::pgNotifyChannel)
        updated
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
