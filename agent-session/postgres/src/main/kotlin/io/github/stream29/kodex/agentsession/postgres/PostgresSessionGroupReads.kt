package io.github.stream29.kodex.agentsession.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.agentstorage.postgres.SessionCatalogViewTable
import org.jetbrains.exposed.v1.core.BooleanColumnType
import org.jetbrains.exposed.v1.core.CustomFunction
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.alias
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.case
import org.jetbrains.exposed.v1.core.count
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.innerJoin
import org.jetbrains.exposed.v1.core.intLiteral
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.max
import org.jetbrains.exposed.v1.core.not
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.select
import kotlin.time.Instant

internal data class CatalogEntryRow(
    val rootAgentId: AgentId,
    val archived: Boolean,
    val name: String?,
    val cwd: String?,
    val createdAt: Instant?,
    val updatedAt: Instant?,
    val environmentId: String,
)

internal data class PostgresSessionGroupHead(
    val environmentId: String,
    val cwd: String?,
    val latestUpdatedAt: Instant?,
    val hasUnarchived: Boolean,
)

internal data class PostgresSessionGroupPage(
    val entries: List<CatalogEntryRow>,
    val hiddenCount: Int,
)

internal val RootCatalogColumns = listOf(
    AgentsTable.agentId,
    AgentsTable.completed,
    SessionCatalogViewTable.name,
    SessionCatalogViewTable.cwd,
    SessionCatalogViewTable.createdAt,
    SessionCatalogViewTable.updatedAt,
    SessionCatalogViewTable.environmentId,
)

internal fun decodeCatalogEntryRow(row: ResultRow): CatalogEntryRow = CatalogEntryRow(
    rootAgentId = AgentId(row[AgentsTable.agentId]),
    archived = row[AgentsTable.completed],
    name = row[SessionCatalogViewTable.name],
    cwd = row[SessionCatalogViewTable.cwd],
    createdAt = row[SessionCatalogViewTable.createdAt],
    updatedAt = row[SessionCatalogViewTable.updatedAt],
    environmentId = row[SessionCatalogViewTable.environmentId],
)

internal fun JdbcTransaction.readSessionGroupHeads(): List<PostgresSessionGroupHead> {
    val latestExpr = SessionCatalogViewTable.updatedAt.max().alias("latest")
    val hasUnarchivedExpr = CustomFunction(
        "BOOL_OR",
        BooleanColumnType(),
        not(AgentsTable.completed),
    )
    val cwdIsNullOrder = case()
        .When(SessionCatalogViewTable.cwd.isNull(), intLiteral(1))
        .Else(intLiteral(0))

    return SessionCatalogViewTable
        .innerJoin(AgentsTable, { rootAgentId }, { agentId })
        .select(
            SessionCatalogViewTable.environmentId,
            SessionCatalogViewTable.cwd,
            latestExpr,
            hasUnarchivedExpr,
        )
        .groupBy(
            SessionCatalogViewTable.environmentId,
            SessionCatalogViewTable.cwd,
        )
        .orderBy(
            cwdIsNullOrder to SortOrder.ASC,
            latestExpr to SortOrder.DESC_NULLS_LAST,
            SessionCatalogViewTable.environmentId to SortOrder.ASC,
            SessionCatalogViewTable.cwd to SortOrder.ASC,
        )
        .map { row ->
            PostgresSessionGroupHead(
                environmentId = row[SessionCatalogViewTable.environmentId],
                cwd = row[SessionCatalogViewTable.cwd],
                latestUpdatedAt = row[latestExpr],
                hasUnarchived = row[hasUnarchivedExpr],
            )
        }
}

/** The read cannot reinterpret an empty cwd as the canonical null key. */
public class InvalidSessionGroupQuery internal constructor() : Exception()

internal fun JdbcTransaction.readSessionGroupPage(
    cwd: String?,
    includeArchived: Boolean,
    limit: Int?,
    environmentId: String,
): PostgresSessionGroupPage {
    if (limit != null && limit < 0) throw IllegalArgumentException("Session group limit must not be negative.", InvalidSessionGroupQuery())
    if (cwd != null && cwd.isEmpty()) throw IllegalArgumentException("An empty cwd is reserved for the unset-directory key.", InvalidSessionGroupQuery())
    val normalizedEnv = environmentId.trim()

    val cwdMatch: Op<Boolean> = if (cwd == null) {
        SessionCatalogViewTable.cwd.isNull()
    } else {
        SessionCatalogViewTable.cwd eq cwd
    }
    val filter = (SessionCatalogViewTable.environmentId eq normalizedEnv) and cwdMatch and
        if (includeArchived) Op.TRUE else (AgentsTable.completed eq false)

    val joined = SessionCatalogViewTable.innerJoin(AgentsTable, { rootAgentId }, { agentId })
    val baseQuery = joined
        .select(RootCatalogColumns)
        .where { filter }
        .orderBy(
            SessionCatalogViewTable.updatedAt to SortOrder.DESC_NULLS_LAST,
            SessionCatalogViewTable.rootAgentId to SortOrder.DESC,
        )
    val entries = (if (limit == null) baseQuery else baseQuery.limit(limit)).map(::decodeCatalogEntryRow)
    val hidden = if (entries.size != limit) {
        0
    } else {
        val countExpr = AgentsTable.agentId.count()
        val matching = joined.select(countExpr).where { filter }.single()[countExpr]
        (matching - entries.size).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }
    return PostgresSessionGroupPage(entries, hidden)
}
