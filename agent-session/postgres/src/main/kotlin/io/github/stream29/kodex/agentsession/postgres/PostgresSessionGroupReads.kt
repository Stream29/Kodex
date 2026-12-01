package io.github.stream29.kodex.agentsession.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.agentstorage.postgres.DefaultSessionEnvironmentId
import io.github.stream29.kodex.agentstorage.postgres.PostgresInstantColumnType
import io.github.stream29.kodex.agentstorage.postgres.SessionCatalogGroup
import io.github.stream29.kodex.agentstorage.postgres.SessionCatalogViewTable
import io.github.stream29.kodex.agentstorage.postgres.SessionGroupsTable
import io.github.stream29.kodex.agentstorage.postgres.sessionGroupCwdKey
import org.jetbrains.exposed.v1.core.AbstractQuery
import org.jetbrains.exposed.v1.core.ExpressionWithColumnType
import org.jetbrains.exposed.v1.core.IColumnType
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.QueryBuilder
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.alias
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.case
import org.jetbrains.exposed.v1.core.count
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.exists
import org.jetbrains.exposed.v1.core.innerJoin
import org.jetbrains.exposed.v1.core.intLiteral
import org.jetbrains.exposed.v1.core.isNotDistinctFrom
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.wrapAsExpression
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
    val nonce: Long,
    val latestUpdatedAt: Instant?,
    val hasUnarchived: Boolean,
)

internal data class PostgresSessionGroupPage(
    val nonce: Long,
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
    environmentId = row[SessionCatalogViewTable.environmentId].ifBlank { DefaultSessionEnvironmentId },
)

internal fun JdbcTransaction.readSessionGroupNonces(): Map<SessionCatalogGroup, Long> =
    SessionGroupsTable
        .select(
            SessionGroupsTable.environmentId,
            SessionGroupsTable.cwd,
            SessionGroupsTable.groupNonce,
        )
        .associate { row ->
            SessionCatalogGroup(
                cwd = row[SessionGroupsTable.cwd],
                environmentId = row[SessionGroupsTable.environmentId].ifBlank { DefaultSessionEnvironmentId },
            ) to row[SessionGroupsTable.groupNonce]
        }

internal fun JdbcTransaction.readSessionGroupNonce(group: SessionCatalogGroup): Long? {
    val envId = group.environmentId.ifBlank { DefaultSessionEnvironmentId }
    val key = sessionGroupCwdKey(group.cwd)
    return SessionGroupsTable
        .select(SessionGroupsTable.groupNonce)
        .where { (SessionGroupsTable.environmentId eq envId) and (SessionGroupsTable.cwdKey eq key) }
        .singleOrNull()
        ?.get(SessionGroupsTable.groupNonce)
}

private class TypedSubQueryExpression<T>(
    private val query: AbstractQuery<*>,
    override val columnType: IColumnType<T & Any>,
) : ExpressionWithColumnType<T>() {
    override fun toQueryBuilder(queryBuilder: QueryBuilder): Unit =
        wrapAsExpression<Any>(query).toQueryBuilder(queryBuilder)
}

internal fun JdbcTransaction.readSessionGroupHeads(): List<PostgresSessionGroupHead> {
    val latestExpr = TypedSubQueryExpression<Instant?>(
        query = SessionCatalogViewTable
            .select(SessionCatalogViewTable.updatedAt)
            .where {
                (SessionCatalogViewTable.environmentId eq SessionGroupsTable.environmentId) and
                    (SessionCatalogViewTable.cwd isNotDistinctFrom SessionGroupsTable.cwd)
            }
            .orderBy(
                SessionCatalogViewTable.updatedAt to SortOrder.DESC_NULLS_LAST,
                SessionCatalogViewTable.rootAgentId to SortOrder.DESC,
            )
            .limit(1),
        columnType = PostgresInstantColumnType().apply { nullable = true },
    ).alias("latest")

    val hasUnarchivedExpr = exists(
        SessionCatalogViewTable
            .innerJoin(AgentsTable, { rootAgentId }, { agentId })
            .select(intLiteral(1))
            .where {
                (SessionCatalogViewTable.environmentId eq SessionGroupsTable.environmentId) and
                    (SessionCatalogViewTable.cwd isNotDistinctFrom SessionGroupsTable.cwd) and
                    (AgentsTable.completed eq false)
            },
    )

    val cwdIsNullOrder = case()
        .When(SessionGroupsTable.cwd.isNull(), intLiteral(1))
        .Else(intLiteral(0))

    return SessionGroupsTable
        .select(
            SessionGroupsTable.environmentId,
            SessionGroupsTable.cwd,
            SessionGroupsTable.groupNonce,
            latestExpr,
            hasUnarchivedExpr,
        )
        .orderBy(
            cwdIsNullOrder to SortOrder.ASC,
            latestExpr to SortOrder.DESC_NULLS_LAST,
            SessionGroupsTable.environmentId to SortOrder.ASC,
            SessionGroupsTable.cwd to SortOrder.ASC,
        )
        .map { row ->
            PostgresSessionGroupHead(
                environmentId = row[SessionGroupsTable.environmentId].ifBlank { DefaultSessionEnvironmentId },
                cwd = row[SessionGroupsTable.cwd],
                nonce = row[SessionGroupsTable.groupNonce],
                latestUpdatedAt = row[latestExpr],
                hasUnarchived = row[hasUnarchivedExpr],
            )
        }
}

internal fun JdbcTransaction.readSessionGroupPage(
    cwd: String?,
    includeArchived: Boolean,
    limit: Int?,
    environmentId: String = DefaultSessionEnvironmentId,
): PostgresSessionGroupPage {
    require(limit == null || limit >= 0) { "Session group limit must not be negative." }
    require(cwd == null || cwd.isNotEmpty()) { "An empty cwd is reserved for the unset-directory key." }
    val normalizedEnv = environmentId.trim().ifEmpty { DefaultSessionEnvironmentId }
    val nonce = readSessionGroupNonce(SessionCatalogGroup(cwd = cwd, environmentId = normalizedEnv))
        ?: return PostgresSessionGroupPage(0L, emptyList(), 0)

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
    return PostgresSessionGroupPage(nonce, entries, hidden)
}
