package io.github.stream29.kodex.agentsession.postgres

import io.github.stream29.kodex.agentsession.contract.AgentCatalogItem
import io.github.stream29.kodex.agentsession.contract.AgentCatalogPage
import io.github.stream29.kodex.agentsession.contract.AgentCatalogQuery
import io.github.stream29.kodex.agentsession.contract.KodexSessionEntry
import io.github.stream29.kodex.agentsession.contract.SessionArchiveResult
import io.github.stream29.kodex.agentsession.contract.SessionCatalogSummary
import io.github.stream29.kodex.eventbus.contract.CatalogRefreshBus
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.archiveRootSession
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.requireRoot
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.unarchiveRootSession
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentSessionType
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.agentstorage.postgres.lookupRootAgentIds
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresTransactionIsolation
import io.github.stream29.kodex.agentstorage.postgres.PostgresSessionCatalogRow
import io.github.stream29.kodex.agentstorage.postgres.SessionCatalogViewTable
import io.github.stream29.kodex.agentstorage.postgres.readAgentState
import io.github.stream29.kodex.agentstorage.postgres.readAgentStates
import io.github.stream29.kodex.agentstorage.postgres.sessionCatalogSummaryColumns
import io.github.stream29.kodex.agentstorage.postgres.toPostgresSessionCatalogRow
import io.github.stream29.kodex.agentstorage.postgres.toPostgresSessionSummaryRow
import io.github.stream29.kodex.agentstorage.postgres.visibleAgents
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.identity.AgentAction
import io.github.stream29.kodex.identity.originalAgentCaller
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.anyFrom
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.exists
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.Query
import org.jetbrains.exposed.v1.jdbc.select
import java.sql.Connection
import kotlin.time.Clock

internal class PostgresSessionProjections(
    private val database: PostgresDatabase,
    private val dispatcher: CoroutineDispatcher,
    private val turnStore: TurnStore,
    private val clock: Clock,
    private val catalogNotifier: CatalogRefreshBus,
    private val requireOpen: () -> Unit,
    private val publish: suspend () -> Unit,
) {
    private val mutex = Mutex()

    @Volatile
    var closed: Boolean = false
        private set

    suspend fun markClosedLocked() {
        mutex.withLock { closed = true }
    }

    suspend fun <T> withLockOnDispatcher(block: suspend () -> T): T =
        mutex.withLock { withContext(dispatcher) { block() } }

    private fun Flow<Unit>.revisions(source: String): Flow<Long> = flow {
        var nonce = 0L
        collect { emit(++nonce) }
        check(closed) { "$source invalidations completed while the session repository was open" }
    }

    // Neither side emits until subscribed. A synthetic initial value would leave a read/subscribe gap.
    val catalogNonce: Flow<Long> = combine(
        catalogNotifier.subscribeChanges().revisions("Catalog"),
        turnStore.activeAgentInvalidations().revisions("Turn"),
    ) { catalog, turns -> catalog + turns }.conflate()

    private fun selectCatalogRows(includeArchived: Boolean, columns: List<Column<*>>): Query =
        SessionCatalogViewTable.select(columns)
            .where {
                val caller = originalAgentCaller()
                (SessionCatalogViewTable.tenantId eq caller.tenantId.value) and
                    (SessionCatalogViewTable.ownerUserId eq caller.userId.value) and
                    exists(AgentsTable.select(AgentsTable.agentId).where {
                        (AgentsTable.agentId eq SessionCatalogViewTable.rootAgentId) and visibleAgents(AgentAction.Personal)
                    }) and
                    (if (includeArchived) Op.TRUE else SessionCatalogViewTable.archivedAt.isNull())
            }
            .orderBy(
                SessionCatalogViewTable.updatedAt to SortOrder.DESC_NULLS_LAST,
                SessionCatalogViewTable.rootAgentId to SortOrder.DESC,
            )

    suspend fun listEntries(includeArchived: Boolean): List<KodexSessionEntry> {
        val (rows, states) = database.suspendTransaction(
            isolation = PostgresTransactionIsolation.RepeatableReadReadOnly,
            dispatcher = dispatcher,
        ) {
            requireOpen()
            val entries = selectCatalogRows(includeArchived, catalogColumns)
                .map { it.toPostgresSessionCatalogRow() }
            entries to (connection.connection as Connection).readAgentStates(entries.map { it.rootAgentId })
        }
        val running = runningAgents(states.keys)
        return rows.map { toEntry(it, states.getValue(it.rootAgentId), running) }
    }

    suspend fun listSessionSummaries(includeArchived: Boolean): List<SessionCatalogSummary> {
        val rows = database.suspendTransaction(
            isolation = PostgresTransactionIsolation.RepeatableReadReadOnly,
            dispatcher = dispatcher,
        ) {
            requireOpen()
            selectCatalogRows(includeArchived, summaryColumns)
                .map { it.toPostgresSessionSummaryRow() to it[SessionCatalogViewTable.frontierIsError] }
        }
        val running = runningAgents(rows.map { it.first.rootAgentId })
        return rows.map { (row, hasError) ->
            SessionCatalogSummary(
                rootAgentId = row.rootAgentId,
                name = row.name,
                lifecycle = row.lifecycle,
                hasError = hasError,
                running = row.rootAgentId in running,
                createdAt = row.createdAt,
                updatedAt = row.updatedAt,
            )
        }
    }

    suspend fun listAgents(query: AgentCatalogQuery): AgentCatalogPage {
        val (page, pageIds) = database.suspendTransaction(
            isolation = PostgresTransactionIsolation.RepeatableReadReadOnly,
            dispatcher = dispatcher,
        ) {
            requireOpen()
            val rows = with(AgentsTable) {
                val parent = query.parentAgentId?.let { parentAgentId eq it.value }
                val types = query.sessionTypes?.let { sessionType eq anyFrom(it.toList()) }
                val filter = when {
                    parent != null && types != null -> parent and types
                    parent != null -> parent
                    types != null -> types
                    else -> sessionType inList listOf(AgentSessionType.Active.wireName, AgentSessionType.Scheduled.wireName)
                }
                select(agentId, parentAgentId, sessionType, name, cwdEnvironment, cwdPath, createdAt, updatedAt)
                    .where { visibleAgents(AgentAction.ListAgents) and filter }
                    .orderBy(updatedAt to SortOrder.DESC_NULLS_LAST, agentId to SortOrder.DESC)
                    .limit(query.limit + 1).offset(query.offset.toLong()).toList()
            }
            val visible = rows.take(query.limit)
            val ids = visible.map { AgentId(it[AgentsTable.agentId]) }
            val parents = visible.mapNotNull { it[AgentsTable.parentAgentId]?.let(::AgentId) }
            val roots = lookupRootAgentIds(parents)
            val states = (connection.connection as Connection).readAgentStates(ids)
            val items = visible.mapIndexed { index, row ->
                val id = ids[index]
                val parent = row[AgentsTable.parentAgentId]?.let(::AgentId)
                AgentCatalogItem(
                    agentId = id,
                    rootAgentId = parent?.let(roots::getValue) ?: id,
                    parentAgentId = parent,
                    sessionType = row[AgentsTable.sessionType],
                    name = row[AgentsTable.name],
                    state = states.getValue(id),
                    running = false,
                    cwd = AgentCwd(row[AgentsTable.cwdEnvironment], row[AgentsTable.cwdPath]),
                    createdAt = row[AgentsTable.createdAt],
                    updatedAt = row[AgentsTable.updatedAt],
                )
            }
            AgentCatalogPage(items, hasMore = rows.size > query.limit) to ids
        }
        val running = runningAgents(pageIds)
        return page.copy(items = page.items.map { if (it.agentId in running) it.copy(running = true) else it })
    }

    suspend fun getEntry(rootAgentId: AgentId): KodexSessionEntry {
        val (row, state) = database.suspendTransaction(
            isolation = PostgresTransactionIsolation.RepeatableReadReadOnly,
            dispatcher = dispatcher,
        ) {
            requireOpen()
            requireRoot(rootAgentId)
            val entry = SessionCatalogViewTable.select(catalogColumns)
                .where {
                    (SessionCatalogViewTable.rootAgentId eq rootAgentId.value) and
                        (SessionCatalogViewTable.tenantId eq originalAgentCaller().tenantId.value)
                }
                .single().toPostgresSessionCatalogRow()
            entry to checkNotNull((connection.connection as Connection).readAgentState(rootAgentId))
        }
        return toEntry(row, state, runningAgents(listOf(rootAgentId)))
    }

    suspend fun runningAgents(agentIds: Collection<AgentId>? = null): Set<AgentId> =
        turnStore.listActiveAgents(agentIds)

    suspend fun archiveSession(rootAgentId: AgentId): SessionArchiveResult? =
        updateArchiveState { archiveRootSession(rootAgentId, clock.now()) }

    suspend fun unarchiveSession(rootAgentId: AgentId): SessionArchiveResult? =
        updateArchiveState { unarchiveRootSession(rootAgentId) }

    private suspend fun updateArchiveState(
        block: JdbcTransaction.() -> SessionArchiveResult?,
    ): SessionArchiveResult? = database.suspendTransactionWithAfterCommit(
        dispatcher = dispatcher,
        isolation = PostgresTransactionIsolation.ReadCommitted,
        block = {
            requireOpen()
            withProjectionChanges {
                block()
            }
        },
        afterCommit = { if (it?.changed == true) publish() },
    )

    private fun toEntry(row: PostgresSessionCatalogRow, position: AgentState, runningAgents: Set<AgentId>): KodexSessionEntry =
        object : KodexSessionEntry {
            override val rootAgentId = row.rootAgentId
            override val name = row.name
            override val createdAt = row.createdAt
            override val lastActivityAt = row.updatedAt
            override val lifecycle = row.lifecycle
            override val state = position
            override val running = rootAgentId in runningAgents
            override val cwd = row.cwd
            override val providerConfig = row.providerConfig
            override suspend fun archive() {
                archiveSession(rootAgentId)
                    ?: throw IllegalArgumentException("Session $rootAgentId does not exist.")
            }

            override suspend fun unarchive() {
                unarchiveSession(rootAgentId)
                    ?: throw IllegalArgumentException("Session $rootAgentId does not exist.")
            }
        }
}

private val catalogColumns = SessionCatalogViewTable.columns - SessionCatalogViewTable.frontierIsError
private val summaryColumns = sessionCatalogSummaryColumns + SessionCatalogViewTable.frontierIsError
