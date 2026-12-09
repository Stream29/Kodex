package io.github.stream29.kodex.agentsession.postgres

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentruntime.contract.PendingAwaitDeadline
import io.github.stream29.kodex.agentsession.contract.KodexAgentSession
import io.github.stream29.kodex.agentsession.contract.KodexSessionEntry
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.archiveRoot
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.lockAgent
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.requireRoot
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.SessionCatalogGroup
import io.github.stream29.kodex.agentstorage.postgres.SessionsTable
import io.github.stream29.kodex.agentstorage.postgres.StoredAgentAwaitDeadline
import io.github.stream29.kodex.agentstorage.postgres.queryAgentAwaitDeadline
import io.github.stream29.kodex.agentstorage.postgres.queryAllAgentAwaitDeadlines
import io.github.stream29.kodex.agentstorage.postgres.sessionCatalogGroup
import io.github.stream29.kodex.agentturn.contract.TurnStore
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.innerJoin
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.select

private val AwaitProjectionLogger = KotlinLogging.logger {}

internal data class RepositoryInventory(
    val deadlines: Map<AgentId, PendingAwaitDeadline>,
)

internal class PostgresSessionProjections(
    private val database: PostgresDatabase,
    private val dispatcher: CoroutineDispatcher,
    private val turnStore: TurnStore,
    private val openSessions: StateFlow<Map<AgentId, KodexAgentSession>>,
    private val requireOpen: () -> Unit,
    initialInventory: RepositoryInventory,
) {
    val mutex: Mutex = Mutex()

    private val mutableAwaitDeadlines = MutableStateFlow(initialInventory.deadlines)
    private val groupNonces = SessionGroupNonces()

    val pendingAwaitDeadlines: StateFlow<Map<AgentId, PendingAwaitDeadline>> = mutableAwaitDeadlines.asStateFlow()
    val sessionGroupsNonce: Flow<Long> = groupNonces.groups
    val sessionCatalogNonce: Flow<Long> = groupNonces.catalog

    @Volatile
    var closed: Boolean = false
        private set

    @Volatile
    private var lastKnownActiveTurnIds: Set<AgentId> = emptySet()

    suspend fun markClosedLocked() {
        mutex.withLock { closed = true }
    }

    suspend fun <T> withLockOnDispatcher(block: suspend () -> T): T =
        mutex.withLock { withContext(dispatcher) { block() } }

    suspend fun queryActiveTurnIds(): Set<AgentId> =
        turnStore.listActiveAgentIds().also { lastKnownActiveTurnIds = it }

    fun sessionGroupNonce(cwd: String?, environmentId: String): Flow<Long> =
        groupNonces.group(cwd, environmentId)

    fun removeDeadline(agentId: AgentId) {
        mutableAwaitDeadlines.update { it - agentId }
    }

    fun setDeadline(agentId: AgentId, deadline: PendingAwaitDeadline?) {
        mutableAwaitDeadlines.update { current ->
            if (deadline == null) current - agentId else current + (agentId to deadline)
        }
    }

    fun removeDeadlines(agentIds: Set<AgentId>) {
        if (agentIds.isEmpty()) return
        mutableAwaitDeadlines.update { it - agentIds }
    }

    fun refreshDeadline(agentId: AgentId) {
        val stored = try {
            database.transaction { queryAgentAwaitDeadline(agentId) }
        } catch (error: Exception) {
            AwaitProjectionLogger.error(error) { "Cannot refresh await_event deadline for Agent $agentId." }
            return
        }
        val deadline = stored?.toPendingAwaitDeadline()
        mutableAwaitDeadlines.update { current ->
            if (deadline == null) current - agentId else current + (agentId to deadline)
        }
    }

    fun publishGroupsCommitted(
        changes: Set<SessionCatalogGroup>,
        activeTurnIds: Set<AgentId> = lastKnownActiveTurnIds,
    ) {
        if (changes.isEmpty()) return
        val hasRunning = activeTurnIds.isNotEmpty() || openSessions.value.any { (id, session) ->
            id == session.rootAgentId && session.coroutineContext[Job]?.isActive == true && session.runtime.runningTurn.value != null
        }
        val running = if (hasRunning) {
            database.transaction { runningGroups(activeTurnIds) }
        } else {
            emptyMap()
        }
        groupNonces.committed(changes, running)
    }

    suspend fun observeRunningGroups() {
        combine(
            observedRunningFlow(),
            turnStore.subscribeActiveTurnAgents(),
        ) { localRunning, redisActive ->
            localRunning to redisActive
        }.distinctUntilChanged().collect { (_, redisActive) ->
            lastKnownActiveTurnIds = redisActive
            mutex.withLock {
                if (closed) return@withLock
                withContext(dispatcher) {
                    if (closed) return@withContext
                    database.suspendTransaction(dispatcher) {
                        groupNonces.runningChanged(runningGroups(redisActive))
                    }
                }
            }
        }
    }

    suspend fun resyncAll() {
        mutex.withLock {
            if (closed) return@withLock
            val activeTurnIds = queryActiveTurnIds()
            withContext(dispatcher) {
                if (!closed) {
                    val deadlines = database.suspendTransaction(dispatcher) {
                        val currentDeadlines = queryAwaitDeadlines()
                        groupNonces.resynced(runningGroups(activeTurnIds))
                        currentDeadlines
                    }
                    mutableAwaitDeadlines.update { deadlines }
                }
            }
        }
    }

    suspend fun listEntries(includeArchived: Boolean): List<KodexSessionEntry> {
        requireOpen()
        val activeSessions = openSessions.value
        val activeTurnIds = queryActiveTurnIds()
        return database.suspendTransaction(dispatcher) {
            requireOpen()
            SessionsTable
                .select(RootCatalogColumns)
                .where {
                    if (includeArchived) Op.TRUE else (SessionsTable.archived eq false)
                }
                .orderBy(SessionsTable.rootAgentId to SortOrder.ASC)
                .map { row -> toEntry(decodeCatalogEntryRow(row), activeSessions, activeTurnIds) }
        }
    }

    suspend fun getEntry(rootAgentId: AgentId): KodexSessionEntry {
        requireOpen()
        val activeSessions = openSessions.value
        val remoteRunning = turnStore.getTurnState(rootAgentId) != null
        val activeTurnIds = if (remoteRunning) setOf(rootAgentId) else emptySet()
        return database.suspendTransaction(dispatcher) {
            requireOpen()
            requireRoot(rootAgentId)
            val row = SessionsTable
                .select(RootCatalogColumns)
                .where { SessionsTable.rootAgentId eq rootAgentId.value }
                .single()
            toEntry(decodeCatalogEntryRow(row), activeSessions, activeTurnIds)
        }
    }

    suspend fun listSessionGroups(): List<StoredSessionGroup> = mutex.withLock {
        requireOpen()
        val activeTurnIds = queryActiveTurnIds()
        database.suspendTransaction(dispatcher) {
            requireOpen()
            val running = runningGroups(activeTurnIds).values.toSet()
            readSessionGroupHeads().map { row ->
                val groupKey = SessionCatalogGroup(cwd = row.cwd, environmentId = row.environmentId)
                StoredSessionGroup(
                    cwd = row.cwd,
                    latestUpdatedAt = row.latestUpdatedAt,
                    hasRunning = groupKey in running,
                    hasUnarchived = row.hasUnarchived,
                    environmentId = row.environmentId,
                )
            }
        }
    }

    suspend fun listSessionsInGroup(
        cwd: String?,
        includeArchived: Boolean,
        limit: Int?,
        environmentId: String,
    ): StoredSessionGroupPage = mutex.withLock {
        requireOpen()
        val active = openSessions.value
        val activeTurnIds = queryActiveTurnIds()
        val page = database.suspendTransaction(dispatcher) {
            requireOpen()
            readSessionGroupPage(cwd, includeArchived, limit, environmentId)
        }
        StoredSessionGroupPage(page.entries.map { toEntry(it, active, activeTurnIds) }, page.hiddenCount)
    }

    private suspend fun archive(rootAgentId: AgentId, value: Boolean): Unit = withLockOnDispatcher {
        requireOpen()
        val groupChanges = database.transaction {
            lockAgent(rootAgentId)
            requireRoot(rootAgentId)
            if (!archiveRoot(rootAgentId, value)) return@transaction emptySet()
            setOf(checkNotNull(sessionCatalogGroup(rootAgentId)))
        }
        publishGroupsCommitted(groupChanges)
    }

    private fun toEntry(
        row: CatalogEntryRow,
        activeSessions: Map<AgentId, KodexAgentSession>,
        activeTurnIds: Set<AgentId>,
    ): KodexSessionEntry {
        val rootId = row.rootAgentId
        val owner = activeSessions[rootId]?.takeIf { it.coroutineContext[Job]?.isActive == true }
        return object : KodexSessionEntry {
            override val rootAgentId = rootId
            override val archived = row.archived
            override val name = row.name
            override val createdAt = row.createdAt
            override val lastActivityAt = row.updatedAt
            override val isActive = owner != null
            override val running = (owner?.runtime?.runningTurn?.value != null) || (rootId in activeTurnIds)
            override val environmentId = row.environmentId
            override val runnerKind = row.runnerKind
            override val clientConfigId = row.clientConfigId
            override suspend fun archive() = archive(rootId, true)
            override suspend fun unarchive() = archive(rootId, false)
        }
    }

    private fun JdbcTransaction.runningGroups(
        activeTurnIds: Set<AgentId> = lastKnownActiveTurnIds,
    ): Map<AgentId, SessionCatalogGroup> {
        val runningAgentIds = buildSet {
            addAll(activeTurnIds)
            for ((id, owner) in openSessions.value) {
                if (id == owner.rootAgentId && owner.coroutineContext[Job]?.isActive == true && owner.runtime.runningTurn.value != null) {
                    add(id)
                }
            }
        }
        if (runningAgentIds.isEmpty()) return emptyMap()
        return SessionsTable
            .select(
                SessionsTable.rootAgentId,
                SessionsTable.cwd,
                SessionsTable.environmentId,
            )
            .where { SessionsTable.rootAgentId inList runningAgentIds.map { it.value } }
            .associate { row ->
                AgentId(row[SessionsTable.rootAgentId]) to SessionCatalogGroup(
                    cwd = row[SessionsTable.cwd],
                    environmentId = row[SessionsTable.environmentId],
                )
            }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun observedRunningFlow(): Flow<Set<AgentId>> =
        openSessions.flatMapLatest { sessions ->
            val roots = sessions.filter { (id, session) -> id == session.rootAgentId }
            if (roots.isEmpty()) {
                flowOf(emptySet())
            } else {
                combine(
                    roots.map { (id, session) ->
                        session.runtime.runningTurn.map { if (it != null) id else null }.distinctUntilChanged()
                    },
                ) { running -> running.filterNotNull().toSet() }
            }
        }.distinctUntilChanged()
}

internal fun StoredAgentAwaitDeadline.toPendingAwaitDeadline(): PendingAwaitDeadline = PendingAwaitDeadline(
    snapshotIndex = snapshotCommitIndex,
    callId = callId,
    timeoutAt = deadline,
)

internal fun JdbcTransaction.queryAgentEnvironmentId(agentId: AgentId): String? =
    AgentsTable
        .innerJoin(SessionsTable, { rootAgentId }, { rootAgentId })
        .select(SessionsTable.environmentId)
        .where { AgentsTable.agentId eq agentId.value }
        .singleOrNull()
        ?.get(SessionsTable.environmentId)

internal fun JdbcTransaction.queryAwaitDeadlines(): Map<AgentId, PendingAwaitDeadline> =
    queryAllAgentAwaitDeadlines().associate { stored ->
        stored.agentId to stored.toPendingAwaitDeadline()
    }
