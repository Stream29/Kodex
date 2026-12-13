package io.github.stream29.kodex.agentsession.postgres

import io.github.stream29.kodex.agentsession.contract.KodexSessionEntry
import io.github.stream29.kodex.agentsession.contract.SessionArchiveResult
import io.github.stream29.kodex.agentsession.contract.SessionCatalogNotifier
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.archiveRootSession
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.requireRoot
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.unarchiveRootSession
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresSessionCatalogRow
import io.github.stream29.kodex.agentstorage.postgres.SessionCatalogViewTable
import io.github.stream29.kodex.agentstorage.postgres.toPostgresSessionCatalogRow
import io.github.stream29.kodex.agentturn.contract.TurnStore
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.jdbc.select
import kotlin.time.Clock

internal class PostgresSessionProjections(
    private val database: PostgresDatabase,
    private val dispatcher: CoroutineDispatcher,
    private val turnStore: TurnStore,
    private val clock: Clock,
    private val catalogNotifier: SessionCatalogNotifier,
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

    val catalogNonce: Flow<Long> = flow {
        var nonce = 0L
        catalogNotifier.subscribeChanges().collect { emit(nonce++) }
    }

    suspend fun listEntries(includeArchived: Boolean): List<KodexSessionEntry> {
        val rows = database.suspendTransaction(dispatcher) {
            requireOpen()
            SessionCatalogViewTable.select(SessionCatalogViewTable.columns)
                .where { if (includeArchived) Op.TRUE else SessionCatalogViewTable.archivedAt.isNull() }
                .orderBy(SessionCatalogViewTable.rootAgentId to SortOrder.ASC)
                .map { it.toPostgresSessionCatalogRow() }
        }
        val running = runningAgents()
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
        val running = runningAgents()
        val heads = database.suspendTransaction(dispatcher) {
            requireOpen()
            readSessionGroupHeads(running)
        }
        return heads.map { row ->
            StoredSessionGroup(
                cwd = row.cwd,
                latestUpdatedAt = row.latestUpdatedAt,
                hasRunning = row.hasRunning,
                hasUnarchived = row.hasUnarchived,
                hasError = row.hasError,
                partitions = row.partitions,
            )
        }
    }

    suspend fun groupFingerprint(cwd: AgentCwd): Pair<Long, Long> {
        val running = runningAgents()
        return database.suspendTransaction(dispatcher) {
            requireOpen()
            readSessionGroupFingerprint(cwd, running)
        }
    }

    suspend fun listSessionsInGroup(cwd: AgentCwd, includeArchived: Boolean, limit: Int?): StoredSessionGroupPage {
        val page = database.suspendTransaction(dispatcher) {
            requireOpen()
            readSessionGroupPage(cwd, includeArchived, limit)
        }
        val running = runningAgents()
        return StoredSessionGroupPage(page.entries.map { toEntry(it, running) }, page.hiddenCount)
    }

    suspend fun runningAgents(agentIds: Collection<AgentId>? = null): Set<AgentId> =
        turnStore.listActiveAgents(agentIds)

    suspend fun archiveSession(rootAgentId: AgentId): SessionArchiveResult? {
        val result = database.suspendTransaction(dispatcher) {
            requireOpen()
            archiveRootSession(rootAgentId, clock.now())
        }
        if (result?.changed == true) publish()
        return result
    }

    suspend fun unarchiveSession(rootAgentId: AgentId): SessionArchiveResult? {
        val result = database.suspendTransaction(dispatcher) {
            requireOpen()
            unarchiveRootSession(rootAgentId)
        }
        if (result?.changed == true) publish()
        return result
    }

    private fun toEntry(row: PostgresSessionCatalogRow, runningAgents: Set<AgentId>): KodexSessionEntry =
        object : KodexSessionEntry {
            override val rootAgentId = row.rootAgentId
            override val name = row.name
            override val createdAt = row.createdAt
            override val lastActivityAt = row.updatedAt
            override val lifecycle = row.lifecycle
            override val completionStatus = row.completionStatus
            override val hasError = row.hasError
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
