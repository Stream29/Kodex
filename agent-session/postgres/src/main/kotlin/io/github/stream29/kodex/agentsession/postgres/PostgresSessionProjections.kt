package io.github.stream29.kodex.agentsession.postgres

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentruntime.contract.PendingAwaitDeadline
import io.github.stream29.kodex.agentsession.contract.KodexSessionEntry
import io.github.stream29.kodex.agentsession.contract.SessionCatalogNotifier
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.archiveRoot
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.lockAgent
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.requireRoot
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresSessionCatalogRow
import io.github.stream29.kodex.agentstorage.postgres.SessionCatalogViewTable
import io.github.stream29.kodex.agentstorage.postgres.StoredAgentAwaitDeadline
import io.github.stream29.kodex.agentstorage.postgres.queryAgentAwaitDeadline
import io.github.stream29.kodex.agentstorage.postgres.queryAllAgentAwaitDeadlines
import io.github.stream29.kodex.agentstorage.postgres.toPostgresSessionCatalogRow
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStore
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.select

private val AwaitProjectionLogger = KotlinLogging.logger {}

internal data class RepositoryInventory(val deadlines: Map<AgentId, PendingAwaitDeadline>)

internal class PostgresSessionProjections(
    private val database: PostgresDatabase,
    private val dispatcher: CoroutineDispatcher,
    private val turnStore: TurnStore,
    private val catalogNotifier: SessionCatalogNotifier,
    private val requireOpen: () -> Unit,
    private val publish: suspend () -> Unit,
    initialInventory: RepositoryInventory,
) {
    val mutex: Mutex = Mutex()
    private val mutableAwaitDeadlines = MutableStateFlow(initialInventory.deadlines)
    val pendingAwaitDeadlines = mutableAwaitDeadlines.asStateFlow()

    @Volatile
    var closed: Boolean = false
        private set

    suspend fun markClosedLocked() {
        mutex.withLock { closed = true }
    }

    suspend fun <T> withLockOnDispatcher(block: suspend () -> T): T =
        mutex.withLock { withContext(dispatcher) { block() } }

    val catalogNonce: Flow<Long> = flow {
        var nonce = 0L
        catalogNotifier.subscribeChanges().collect { emit(nonce++) }
    }

    fun setDeadline(agentId: AgentId, deadline: PendingAwaitDeadline?) {
        mutableAwaitDeadlines.update { if (deadline == null) it - agentId else it + (agentId to deadline) }
    }

    fun removeDeadline(agentId: AgentId) = setDeadline(agentId, null)

    fun removeDeadlines(agentIds: Set<AgentId>) {
        mutableAwaitDeadlines.update { it - agentIds }
    }

    fun refreshDeadline(agentId: AgentId) {
        val deadline = try {
            database.transaction { queryAgentAwaitDeadline(agentId) }?.toPendingAwaitDeadline()
        } catch (error: Exception) {
            AwaitProjectionLogger.error(error) { "Cannot refresh await_event deadline for Agent $agentId." }
            return
        }
        setDeadline(agentId, deadline)
    }

    suspend fun resyncAll() {
        mutex.withLock {
            if (closed) return
            val deadlines = database.suspendTransaction(dispatcher) { queryAwaitDeadlines() }
            mutableAwaitDeadlines.value = deadlines
        }
        publish()
    }

    suspend fun listEntries(includeArchived: Boolean): List<KodexSessionEntry> {
        val rows = database.suspendTransaction(dispatcher) {
            requireOpen()
            SessionCatalogViewTable.select(SessionCatalogViewTable.columns)
                .where { if (includeArchived) Op.TRUE else (SessionCatalogViewTable.archived eq false) }
                .orderBy(SessionCatalogViewTable.rootAgentId to SortOrder.ASC)
                .map { it.toPostgresSessionCatalogRow() }
        }
        val running = runningAgents(rows.map { it.rootAgentId })
        return rows.map { toEntry(it, running) }
    }

    suspend fun getEntry(rootAgentId: AgentId): KodexSessionEntry {
        val row = database.suspendTransaction(dispatcher) {
            requireOpen()
            requireRoot(rootAgentId)
            SessionCatalogViewTable.select(SessionCatalogViewTable.columns)
                .where { SessionCatalogViewTable.rootAgentId eq rootAgentId.value }
                .single().toPostgresSessionCatalogRow()
        }
        return toEntry(row, runningAgents(listOf(rootAgentId)))
    }

    suspend fun listSessionGroups(): List<StoredSessionGroup> {
        val (heads, entries) = database.suspendTransaction(dispatcher) {
            requireOpen()
            readSessionGroupHeads() to SessionCatalogViewTable.select(
                SessionCatalogViewTable.rootAgentId, SessionCatalogViewTable.cwdEnvironment, SessionCatalogViewTable.cwdPath,
            ).associate {
                AgentId(it[SessionCatalogViewTable.rootAgentId]) to AgentCwd(
                    it[SessionCatalogViewTable.cwdEnvironment], it[SessionCatalogViewTable.cwdPath],
                )
            }
        }
        val running = runningAgents(entries.keys).mapTo(hashSetOf()) { entries.getValue(it) }
        return heads.map { row -> StoredSessionGroup(row.cwd, row.latestUpdatedAt, row.cwd in running, row.hasUnarchived) }
    }

    suspend fun listSessionsInGroup(cwd: AgentCwd, includeArchived: Boolean, limit: Int?): StoredSessionGroupPage {
        val page = database.suspendTransaction(dispatcher) {
            requireOpen()
            readSessionGroupPage(cwd, includeArchived, limit)
        }
        val running = runningAgents(page.entries.map { it.rootAgentId })
        return StoredSessionGroupPage(page.entries.map { toEntry(it, running) }, page.hiddenCount)
    }

    // The current TurnStore exposes per-agent lease reads, not a batch active-agent index.
    suspend fun runningAgents(agentIds: Collection<AgentId>): Set<AgentId> = buildSet {
        for (batch in agentIds.chunked(32)) {
            addAll(coroutineScope {
                batch.map { id -> async { id.takeIf { turnStore.getTurnState(id) is TurnState.Active } } }
                    .mapNotNull { it.await() }
            })
        }
    }

    private suspend fun archive(rootAgentId: AgentId, value: Boolean) {
        val changed = database.suspendTransaction(dispatcher) {
            requireOpen()
            lockAgent(rootAgentId)
            requireRoot(rootAgentId)
            archiveRoot(rootAgentId, value)
        }
        if (changed) publish()
    }

    private fun toEntry(row: PostgresSessionCatalogRow, runningAgents: Set<AgentId>): KodexSessionEntry =
        object : KodexSessionEntry {
            override val rootAgentId = row.rootAgentId
            override val archived = row.archived
            override val name = row.name
            override val createdAt = row.createdAt
            override val lastActivityAt = row.updatedAt
            override val running = rootAgentId in runningAgents
            override val cwd = row.cwd
            override val providerConfig = row.providerConfig
            override suspend fun archive() = archive(rootAgentId, true)
            override suspend fun unarchive() = archive(rootAgentId, false)
        }
}

internal fun StoredAgentAwaitDeadline.toPendingAwaitDeadline(): PendingAwaitDeadline =
    PendingAwaitDeadline(snapshotIndex = snapshotCommitIndex, callId = callId, timeoutAt = deadline)

internal fun JdbcTransaction.queryAwaitDeadlines(): Map<AgentId, PendingAwaitDeadline> =
    queryAllAgentAwaitDeadlines().associate { it.agentId to it.toPendingAwaitDeadline() }
