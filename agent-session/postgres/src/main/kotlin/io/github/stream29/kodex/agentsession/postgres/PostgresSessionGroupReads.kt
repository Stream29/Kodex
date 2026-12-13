package io.github.stream29.kodex.agentsession.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.postgres.PostgresSessionCatalogRow
import io.github.stream29.kodex.agentstorage.postgres.SessionCatalogViewTable
import io.github.stream29.kodex.agentstorage.postgres.SessionCatalogViewTable as SessionsTable
import io.github.stream29.kodex.agentstorage.postgres.toPostgresSessionCatalogRow
import org.jetbrains.exposed.v1.core.BooleanColumnType
import org.jetbrains.exposed.v1.core.CustomFunction
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.alias
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.count
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.max
import org.jetbrains.exposed.v1.core.not
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.select
import kotlin.time.Instant
import java.sql.Connection

internal data class PostgresSessionGroupHead(
    val cwd: AgentCwd,
    val latestUpdatedAt: Instant?,
    val hasUnarchived: Boolean,
    val hasRunning: Boolean,
)

internal data class PostgresSessionGroupPage(
    val entries: List<PostgresSessionCatalogRow>,
    val hiddenCount: Int,
)

internal fun JdbcTransaction.readSessionGroupHeads(running: Set<AgentId>): List<PostgresSessionGroupHead> {
    val latestExpr = SessionsTable.updatedAt.max().alias("latest")
    val hasUnarchivedExpr = CustomFunction(
        "BOOL_OR",
        BooleanColumnType(),
        SessionsTable.completionStatus.isNull(),
    )
    val hasRunningExpr = CustomFunction(
        "BOOL_OR", BooleanColumnType(),
        if (running.isEmpty()) Op.FALSE else SessionsTable.rootAgentId inList running.map { it.value },
    )
    return SessionsTable
        .select(
            SessionsTable.cwdEnvironment,
            SessionsTable.cwdPath,
            latestExpr,
            hasUnarchivedExpr,
            hasRunningExpr,
        )
        .groupBy(
            SessionsTable.cwdEnvironment,
            SessionsTable.cwdPath,
        )
        .orderBy(
            latestExpr to SortOrder.DESC_NULLS_LAST,
            SessionsTable.cwdEnvironment to SortOrder.ASC,
            SessionsTable.cwdPath to SortOrder.ASC,
        )
        .map { row ->
            PostgresSessionGroupHead(
                cwd = AgentCwd(row[SessionsTable.cwdEnvironment], row[SessionsTable.cwdPath]),
                latestUpdatedAt = row[latestExpr],
                hasUnarchived = row[hasUnarchivedExpr],
                hasRunning = row[hasRunningExpr],
            )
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
                ROW(s.root_agent_id, a.completion_status, s.name, s.created_at, s.updated_at,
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
    val catalog = SessionCatalogViewTable
    val filter = (catalog.cwdEnvironment eq cwd.environmentId) and (catalog.cwdPath eq cwd.path) and
        if (includeArchived) Op.TRUE else catalog.completionStatus.isNull()

    val baseQuery = catalog
        .select(catalog.columns)
        .where { filter }
        .orderBy(
            catalog.updatedAt to SortOrder.DESC_NULLS_LAST,
            catalog.rootAgentId to SortOrder.DESC,
        )
    val entries = (if (limit == null) baseQuery else baseQuery.limit(limit)).map { it.toPostgresSessionCatalogRow() }
    val hidden = if (entries.size != limit) {
        0
    } else {
        val countExpr = catalog.rootAgentId.count()
        val matching = catalog.select(countExpr).where { filter }.single()[countExpr]
        (matching - entries.size).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }
    return PostgresSessionGroupPage(entries, hidden)
}
