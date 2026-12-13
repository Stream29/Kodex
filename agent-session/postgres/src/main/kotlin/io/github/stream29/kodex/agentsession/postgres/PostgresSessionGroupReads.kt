package io.github.stream29.kodex.agentsession.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycleKind
import io.github.stream29.kodex.agentstorage.postgres.PostgresSessionCatalogRow
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.sql.Connection
import java.sql.Types
import java.time.OffsetDateTime
import kotlin.time.Instant

internal data class PostgresSessionGroupHead(
    val cwd: AgentCwd,
    val latestUpdatedAt: Instant?,
    val hasUnarchived: Boolean,
    val hasRunning: Boolean,
    val hasError: Boolean,
    val partitions: Map<SessionLifecycleKind, StoredSessionGroupPartition>,
)

internal data class PostgresSessionGroupPage(
    val entries: List<PostgresSessionCatalogRow>,
    val hiddenCount: Int,
)

internal fun JdbcTransaction.readSessionGroupHeads(running: Set<AgentId>): List<PostgresSessionGroupHead> {
    val jdbc = connection.connection as Connection
    val ids = jdbc.createArrayOf("integer", running.map { it.value }.toTypedArray())
    try {
        return jdbc.prepareStatement(
            """
            SELECT cwd_environment,
                   cwd_path,
                   lifecycle,
                   bool_or(running) AS has_running,
                   bool_or(has_error) AS has_error,
                   max(updated_at) AS latest_updated_at
            FROM (
                SELECT s.cwd_environment,
                       s.cwd_path,
                       s.updated_at,
                       CASE
                           WHEN s.archived_at IS NOT NULL THEN 'archived'
                           WHEN EXISTS (SELECT 1 FROM schedules sc WHERE sc.root_agent_id = s.root_agent_id) THEN 'scheduled'
                           ELSE 'active'
                       END AS lifecycle,
                       s.root_agent_id = ANY(?) AS running,
                       a.frontier_kind = 'error' AS has_error
                FROM sessions s JOIN agents a ON a.agent_id = s.root_agent_id
            ) roots
            GROUP BY cwd_environment, cwd_path, lifecycle
            """.trimIndent(),
        ).use { statement ->
            statement.setArray(1, ids)
            statement.executeQuery().use { rows ->
                val grouped = linkedMapOf<AgentCwd, MutableMap<SessionLifecycleKind, StoredSessionGroupPartition>>()
                while (rows.next()) {
                    val cwd = AgentCwd(rows.getString(1), rows.getString(2))
                    val kind = SessionLifecycleKind.fromWireName(rows.getString(3))
                    val latest = rows.getObject(6, OffsetDateTime::class.java)?.toInstant()?.let {
                        Instant.fromEpochSeconds(it.epochSecond, it.nano)
                    }
                    grouped.getOrPut(cwd) { linkedMapOf() }[kind] = StoredSessionGroupPartition(
                        hasRunning = rows.getBoolean(4),
                        hasError = rows.getBoolean(5),
                        latestUpdatedAt = latest,
                    )
                }
                grouped.map { (cwd, partitions) ->
                    PostgresSessionGroupHead(
                        cwd = cwd,
                        latestUpdatedAt = partitions.values.mapNotNull { it.latestUpdatedAt }.maxOrNull(),
                        hasUnarchived = SessionLifecycleKind.Active in partitions || SessionLifecycleKind.Scheduled in partitions,
                        hasRunning = partitions.values.any { it.hasRunning },
                        hasError = partitions.values.any { it.hasError },
                        partitions = partitions.toMap(),
                    )
                }.sortedWith(
                    compareByDescending<PostgresSessionGroupHead> { it.latestUpdatedAt }
                        .thenBy { it.cwd.environmentId }
                        .thenBy { it.cwd.path },
                )
            }
        }
    } finally {
        ids.free()
    }
}

/** One scalar rather than loading or diffing the workspace's catalog. */
internal fun JdbcTransaction.readSessionGroupFingerprint(cwd: AgentCwd, running: Set<AgentId>): Pair<Long, Long> {
    val jdbc = connection.connection as Connection
    val ids = jdbc.createArrayOf("integer", running.map { it.value }.toTypedArray())
    try {
        return jdbc.prepareStatement(
            """
            SELECT count(*), coalesce(bit_xor(hashtextextended(
                ROW(s.root_agent_id, s.archived_at, a.completion_status, a.frontier_kind, a.has_pending_ask,
                    EXISTS (SELECT 1 FROM schedules sc WHERE sc.root_agent_id = s.root_agent_id),
                    s.name, s.created_at, s.updated_at,
                    a.provider_config, s.root_agent_id = ANY(?))::text, 0)), 0)
            FROM sessions s JOIN agents a ON a.agent_id = s.root_agent_id
            WHERE s.cwd_environment = ? AND s.cwd_path = ?
            """.trimIndent(),
        ).use { statement ->
            statement.setArray(1, ids)
            statement.setString(2, cwd.environmentId)
            statement.setString(3, cwd.path)
            statement.executeQuery().use { rows ->
                check(rows.next())
                rows.getLong(1) to rows.getLong(2)
            }
        }
    } finally {
        ids.free()
    }
}

/** A session group query has an invalid page limit. */
public class InvalidSessionGroupQuery internal constructor() : Exception()

internal fun JdbcTransaction.readSessionGroupPage(
    cwd: AgentCwd,
    includeArchived: Boolean,
    limit: Int?,
): PostgresSessionGroupPage {
    if (limit != null && limit < 0) throw IllegalArgumentException("Session group limit must not be negative.", InvalidSessionGroupQuery())
    val jdbc = connection.connection as Connection
    return jdbc.prepareStatement(
        """
        WITH matched AS (
            SELECT root_agent_id, cwd_environment, cwd_path, provider_config, name,
                   archived_at, session_lifecycle, completion_status, frontier_is_error,
                   created_at, updated_at
            FROM session_catalog_view
            WHERE cwd_environment = ? AND cwd_path = ? AND (? OR archived_at IS NULL)
        ), paged AS (
            SELECT * FROM matched
            ORDER BY updated_at DESC NULLS LAST, root_agent_id DESC
            LIMIT ?::integer
        )
        SELECT p.root_agent_id, p.cwd_environment, p.cwd_path, p.provider_config, p.name,
               p.archived_at, p.session_lifecycle, p.completion_status, p.frontier_is_error,
               p.created_at, p.updated_at,
               (SELECT count(*) FROM matched) AS total_count
        FROM (SELECT 1) AS anchor
        LEFT JOIN paged p ON TRUE
        ORDER BY p.updated_at DESC NULLS LAST, p.root_agent_id DESC
        """.trimIndent(),
    ).use { statement ->
        statement.setString(1, cwd.environmentId)
        statement.setString(2, cwd.path)
        statement.setBoolean(3, includeArchived)
        if (limit == null) statement.setNull(4, Types.INTEGER) else statement.setInt(4, limit)
        statement.executeQuery().use { rows ->
            val entries = mutableListOf<PostgresSessionCatalogRow>()
            var total = 0L
            while (rows.next()) {
                total = rows.getLong(12)
                val id = rows.getInt(1)
                if (rows.wasNull()) continue
                val archivedAt = rows.getObject(6, OffsetDateTime::class.java)?.toInstant()?.let {
                    Instant.fromEpochSeconds(it.epochSecond, it.nano)
                }
                val lifecycle = when (SessionLifecycleKind.fromWireName(rows.getString(7))) {
                    SessionLifecycleKind.Active -> SessionLifecycle.Active
                    SessionLifecycleKind.Scheduled -> SessionLifecycle.Scheduled
                    SessionLifecycleKind.Archived -> SessionLifecycle.Archived(
                        checkNotNull(archivedAt) { "Archived session_catalog_view row missing archived_at." },
                    )
                }
                val createdAt = rows.getObject(10, OffsetDateTime::class.java)?.toInstant()?.let {
                    Instant.fromEpochSeconds(it.epochSecond, it.nano)
                }
                val updatedAt = rows.getObject(11, OffsetDateTime::class.java)?.toInstant()?.let {
                    Instant.fromEpochSeconds(it.epochSecond, it.nano)
                }
                entries += PostgresSessionCatalogRow(
                    rootAgentId = AgentId(id),
                    cwd = AgentCwd(rows.getString(2), rows.getString(3)),
                    providerConfig = OpenAiJsonCodec.decodeFromString(AgentProviderConfig.serializer(), rows.getString(4)),
                    name = rows.getString(5)?.takeIf(String::isNotBlank),
                    completionStatus = rows.getString(8)?.let(AgentCompletionOutcome::fromWireName),
                    lifecycle = lifecycle,
                    hasError = rows.getBoolean(9),
                    createdAt = createdAt,
                    updatedAt = updatedAt,
                )
            }
            val hidden = (total - entries.size).coerceAtLeast(0L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            PostgresSessionGroupPage(entries, hidden)
        }
    }
}
