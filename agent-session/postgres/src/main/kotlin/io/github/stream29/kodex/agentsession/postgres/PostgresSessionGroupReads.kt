package io.github.stream29.kodex.agentsession.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.postgres.SessionsTable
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
    val runnerKind: String,
    val clientConfigId: String?,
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
    SessionsTable.rootAgentId,
    SessionsTable.archived,
    SessionsTable.name,
    SessionsTable.cwd,
    SessionsTable.createdAt,
    SessionsTable.updatedAt,
    SessionsTable.environmentId,
    SessionsTable.runnerKind,
    SessionsTable.clientConfigId,
)

internal fun decodeCatalogEntryRow(row: ResultRow): CatalogEntryRow = CatalogEntryRow(
    rootAgentId = AgentId(row[SessionsTable.rootAgentId]),
    archived = row[SessionsTable.archived],
    name = row[SessionsTable.name],
    cwd = row[SessionsTable.cwd],
    createdAt = row[SessionsTable.createdAt],
    updatedAt = row[SessionsTable.updatedAt],
    environmentId = row[SessionsTable.environmentId],
    runnerKind = row[SessionsTable.runnerKind],
    clientConfigId = row[SessionsTable.clientConfigId],
)

internal fun JdbcTransaction.readSessionGroupHeads(): List<PostgresSessionGroupHead> {
    val latestExpr = SessionsTable.updatedAt.max().alias("latest")
    val hasUnarchivedExpr = CustomFunction(
        "BOOL_OR",
        BooleanColumnType(),
        not(SessionsTable.archived),
    )
    val cwdIsNullOrder = case()
        .When(SessionsTable.cwd.isNull(), intLiteral(1))
        .Else(intLiteral(0))

    return SessionsTable
        .select(
            SessionsTable.environmentId,
            SessionsTable.cwd,
            latestExpr,
            hasUnarchivedExpr,
        )
        .groupBy(
            SessionsTable.environmentId,
            SessionsTable.cwd,
        )
        .orderBy(
            cwdIsNullOrder to SortOrder.ASC,
            latestExpr to SortOrder.DESC_NULLS_LAST,
            SessionsTable.environmentId to SortOrder.ASC,
            SessionsTable.cwd to SortOrder.ASC,
        )
        .map { row ->
            PostgresSessionGroupHead(
                environmentId = row[SessionsTable.environmentId],
                cwd = row[SessionsTable.cwd],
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
        SessionsTable.cwd.isNull()
    } else {
        SessionsTable.cwd eq cwd
    }
    val filter = (SessionsTable.environmentId eq normalizedEnv) and cwdMatch and
        if (includeArchived) Op.TRUE else (SessionsTable.archived eq false)

    val baseQuery = SessionsTable
        .select(RootCatalogColumns)
        .where { filter }
        .orderBy(
            SessionsTable.updatedAt to SortOrder.DESC_NULLS_LAST,
            SessionsTable.rootAgentId to SortOrder.DESC,
        )
    val entries = (if (limit == null) baseQuery else baseQuery.limit(limit)).map(::decodeCatalogEntryRow)
    val hidden = if (entries.size != limit) {
        0
    } else {
        val countExpr = SessionsTable.rootAgentId.count()
        val matching = SessionsTable.select(countExpr).where { filter }.single()[countExpr]
        (matching - entries.size).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }
    return PostgresSessionGroupPage(entries, hidden)
}
