@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.agentsession.postgres

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentruntime.contract.AgentResumeNotAdmittedException
import io.github.stream29.kodex.agentruntime.contract.AgentRuntime
import io.github.stream29.kodex.agentruntime.contract.AgentStopEvent
import io.github.stream29.kodex.agentruntime.contract.PendingAwaitDeadline
import io.github.stream29.kodex.agentruntime.impl.buildMasterAgentRuntime
import io.github.stream29.kodex.agentsession.contract.AgentForkCopy
import io.github.stream29.kodex.agentsession.contract.DefaultKodexSessionRenewalInterval
import io.github.stream29.kodex.agentsession.contract.DefaultKodexSessionTtl
import io.github.stream29.kodex.agentsession.contract.IndexedAgentStopEvent
import io.github.stream29.kodex.agentsession.contract.KodexAgentDependencies
import io.github.stream29.kodex.agentsession.contract.KodexAgentSession
import io.github.stream29.kodex.agentsession.contract.KodexSessionEntry
import io.github.stream29.kodex.agentsession.contract.KodexSessionRepository
import io.github.stream29.kodex.agentsession.contract.RunningSubagentsPreventDeletion
import io.github.stream29.kodex.agentsession.contract.SessionResidencyTable
import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.createChild
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.discardUninitializedChild
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.get
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.idsInSession
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.isRootManuallyRenamed
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.lockAgent
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.markChildCompleted
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.markRootManuallyRenamed
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.requireRoot
import io.github.stream29.kodex.agentstate.impl.KodexAgentState
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.decodePayloadJson
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.queryAgentAwaitDeadline
import io.github.stream29.kodex.agentstorage.postgres.requireKodexPostgresSchema
import io.github.stream29.kodex.agentstorage.postgres.sessionCatalogGroup
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.utils.coroutines.CoroutineCloseable
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.coroutines.closeOnFailure
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin as cancelJobAndJoin
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import kotlin.time.Duration
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlin.uuid.Uuid

private val RepositoryLogger = KotlinLogging.logger {}

public class PostgresKodexSessionRepository internal constructor(
    scope: CoroutineScope,
    private val database: PostgresDatabase,
    private val dependencies: KodexAgentDependencies,
    override val turnStore: TurnStore,
    private val dispatcher: CoroutineDispatcher,
    initialInventory: RepositoryInventory,
    sessionTtl: Duration,
    origin: TimeMark,
    onTurnActiveRenewal: suspend () -> Unit,
    turnRenewalInterval: () -> Duration,
    private val onDeleteInTransaction: (tx: JdbcTransaction, rootAgentId: AgentId) -> (suspend () -> Unit),
) : KodexSessionRepository, CoroutineCloseable, CoroutineScope by scope {
    private val lifecycleMutex = Mutex()
    private val deletingRoots = mutableSetOf<AgentId>()
    private val residency = SessionResidencyTable(
        scope = this,
        mutex = lifecycleMutex,
        sessionTtl = sessionTtl,
        origin = origin,
        onTurnActiveRenewal = onTurnActiveRenewal,
        turnRenewalInterval = turnRenewalInterval,
    )
    private val projections = PostgresSessionProjections(
        database = database,
        dispatcher = dispatcher,
        turnStore = turnStore,
        openSessions = residency.openSessions,
        requireOpen = ::requireOpen,
        initialInventory = initialInventory,
    )
    private val mutableStopEvents = MutableSharedFlow<IndexedAgentStopEvent>(
        replay = 0,
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    public override val openSessions: StateFlow<Map<AgentId, KodexAgentSession>> = residency.openSessions
    public override val pendingAwaitDeadlines: StateFlow<Map<AgentId, PendingAwaitDeadline>> = projections.pendingAwaitDeadlines
    public override val stopEvents: Flow<IndexedAgentStopEvent> = mutableStopEvents.asSharedFlow()
    public val sessionGroupsNonce: Flow<Long> = projections.sessionGroupsNonce
    /** Invalidates root metadata, committed history (including ask/unstable snapshots), and per-root running. */
    public val sessionCatalogNonce: Flow<Long> = projections.sessionCatalogNonce

    init {
        scope.launch { projections.observeRunningGroups() }
    }

    private val cleanupResult = CompletableDeferred<Result<Unit>>()
    private val cleanup = scope.launch(start = CoroutineStart.UNDISPATCHED) {
        try {
            awaitCancellation()
        } finally {
            val result = runCatching {
                withContext(NonCancellable) { drainRepository() }
            }
            cleanupResult.complete(result)
            result.getOrThrow()
        }
    }

    private suspend fun drainRepository() = lifecycleMutex.withLock {
        projections.markClosedLocked()
        for (handle in residency.detachAllLocked()) {
            residency.drainDetached(handle)
        }
    }

    private suspend fun <T> dbTransaction(block: JdbcTransaction.() -> T): T =
        database.suspendTransaction(dispatcher) {
            requireOpen()
            block()
        }

    private fun requireOpen() {
        check(!projections.closed && coroutineContext[Job]?.isActive == true) { "Session repository is closed" }
    }

    public override suspend fun getAgentRecord(agentId: AgentId): StoredAgent? = dbTransaction { get(agentId) }

    /** Returns `true` if [agentId] exists and is a root Session Agent (`parent_agent_id IS NULL`). */
    public suspend fun isRootAgent(agentId: AgentId): Boolean =
        getAgentRecord(agentId)?.let { it.parentAgentId == null } == true

    /** Allocates an empty child in the persisted parent's Session without opening it. */
    public suspend fun createChild(parentAgentId: AgentId, expectedOwner: KodexAgentSession? = null): StoredAgent =
        lifecycleMutex.withLock {
            if (expectedOwner != null && residency.activeSessionOrNullLocked(parentAgentId) !== expectedOwner) {
                throw AgentResumeNotAdmittedException()
            }
            dbTransaction { createChild(parentAgentId) }
        }

    /** Deletes only an uninitialized child with no commits or children, after failed creation. */
    public suspend fun discardUninitializedChild(agentId: AgentId): Boolean = lifecycleMutex.withLock {
        val removed = dbTransaction { discardUninitializedChild(agentId) != null }
        if (removed) {
            projections.removeDeadline(agentId)
            residency.closeLocked(agentId)
        }
        removed
    }

    /** Marks an existing child completed; returns its direct parent only if the marker changed. */
    public suspend fun markChildCompleted(agentId: AgentId): AgentId? = dbTransaction { markChildCompleted(agentId) }

    public override suspend fun listEntries(includeArchived: Boolean): List<KodexSessionEntry> =
        projections.listEntries(includeArchived)

    public override suspend fun getEntry(rootAgentId: AgentId): KodexSessionEntry =
        projections.getEntry(rootAgentId)

    public fun sessionGroupNonce(cwd: String?, environmentId: String): Flow<Long> =
        projections.sessionGroupNonce(cwd, environmentId)

    public suspend fun listSessionGroups(): List<StoredSessionGroup> = projections.listSessionGroups()

    public suspend fun listSessionsInGroup(
        cwd: String?,
        includeArchived: Boolean,
        limit: Int?,
        environmentId: String,
    ): StoredSessionGroupPage = projections.listSessionsInGroup(cwd, includeArchived, limit, environmentId)

    public override suspend fun getSessionEnvironmentId(agentId: AgentId): String? = dbTransaction {
        queryAgentEnvironmentId(agentId)
    }

    public override suspend fun isManuallyRenamed(rootAgentId: AgentId): Boolean = dbTransaction {
        isRootManuallyRenamed(rootAgentId)
    }

    public override suspend fun markManuallyRenamed(rootAgentId: AgentId) {
        dbTransaction { markRootManuallyRenamed(rootAgentId) }
    }

    public override suspend fun create(): AgentId = create(environmentId = null, clientConfigId = null)

    public override suspend fun create(
        environmentId: String?,
        clientConfigId: String?,
    ): AgentId = projections.withLockOnDispatcher {
        requireOpen()
        createRootLocked(environmentIdOverride = environmentId, clientConfigIdOverride = clientConfigId)
    }

    public override suspend fun createAgentFork(
        sourceAgentId: AgentId,
        expectedOwner: KodexAgentSession?,
        untilExclusive: Int?,
        expectedCacheNonce: Long?,
    ): AgentForkCopy? = lifecycleMutex.withLock {
        projections.mutex.withLock {
            requireOpen()
            val remoteRunning = turnStore.getTurnState(sourceAgentId) != null
            withContext(dispatcher) {
                requireOpen()
                val activeOwner = openSessions.value[sourceAgentId]?.takeIf { it.coroutineContext.job.isActive }
                val outcome = database.suspendTransaction(dispatcher) {
                    executeAgentForkInTransaction(
                        sourceAgentId = sourceAgentId,
                        activeOwner = activeOwner,
                        expectedOwner = expectedOwner,
                        remoteRunning = remoteRunning,
                        untilExclusive = untilExclusive,
                        expectedCacheNonce = expectedCacheNonce,
                    )
                } ?: return@withContext null

                val settings = AgentCommitType.SettingsSnapshot.decodePayloadJson(outcome.settingsPayload) as KodexAgentSettings
                // Keep committed target allocation receipt independent of post-commit projection refreshes.
                runCatching { projections.publishGroupsCommitted(outcome.groupChanges) }
                    .onFailure { RepositoryLogger.warn(it) { "Post-fork group invalidation failed for target ${outcome.targetAgent}." } }
                runCatching { projections.refreshDeadline(outcome.targetAgent) }
                    .onFailure { RepositoryLogger.warn(it) { "Post-fork deadline refresh failed for target ${outcome.targetAgent}." } }
                AgentForkCopy(outcome.targetAgent, settings)
            }
        }
    }

    private fun createRootLocked(
        environmentIdOverride: String? = null,
        clientConfigIdOverride: String? = null,
    ): AgentId {
        val (targetAgent, groups) = database.transaction {
            createCopyInTransaction(
                sourceAgent = null,
                window = null,
                environmentIdOverride = environmentIdOverride,
                clientConfigIdOverride = clientConfigIdOverride,
            )
        }
        projections.publishGroupsCommitted(groups)
        return targetAgent
    }

    public override suspend fun open(rootAgentId: AgentId): KodexAgentSession = lifecycleMutex.withLock {
        check(rootAgentId !in deletingRoots) { "Session $rootAgentId is being deleted." }
        val record = dbTransaction { requireRoot(rootAgentId) }
        openLocked(record)
    }

    public override suspend fun openAgent(agentId: AgentId): KodexAgentSession? = lifecycleMutex.withLock {
        val record = dbTransaction { get(agentId) } ?: return@withLock null
        if (record.rootAgentId in deletingRoots) return@withLock null
        openLocked(record)
    }

    public override suspend fun openForAwaitDeadline(
        agentId: AgentId,
        expected: PendingAwaitDeadline,
    ): KodexAgentSession? = lifecycleMutex.withLock {
        if (pendingAwaitDeadlines.value[agentId] != expected) return@withLock null
        val (record, persistedDeadline) = projections.withLockOnDispatcher {
            requireOpen()
            if (pendingAwaitDeadlines.value[agentId] != expected) return@withLockOnDispatcher null to null
            database.suspendTransaction(dispatcher) {
                val rec = get(agentId)
                val stored = if (rec != null) queryAgentAwaitDeadline(agentId)?.toPendingAwaitDeadline() else null
                rec to stored
            }
        }
        if (record == null || record.rootAgentId in deletingRoots) {
            projections.removeDeadline(agentId)
            return@withLock null
        }
        if (persistedDeadline != expected) {
            projections.setDeadline(agentId, persistedDeadline)
            return@withLock null
        }
        openLocked(record)
    }

    private suspend fun openLocked(record: StoredAgent): KodexAgentSession {
        val agentId = record.agentId
        residency.reuseOrCleanupLocked(agentId)?.let { return it }

        val boundEnvironmentId = dbTransaction { queryAgentEnvironmentId(agentId) }
            ?.trim()
            ?.takeIf(String::isNotEmpty)
            ?: throw IllegalStateException("Missing environment binding for agent $agentId (root ${record.rootAgentId}).")

        val storageScope = CoroutineScope(coroutineContext.minusKey(Job) + SupervisorJob())
        val sessionScope = supervisorChildScope()
        return try {
            val storage = PostgresAgentStorage.open(
                database = database,
                agentId = agentId,
                dispatcher = dispatcher,
                requireAccess = {
                    requireOpen()
                    check(storageScope.isActive) { "Session storage is closed" }
                },
                onHistoryChanged = { changedTypes ->
                    if (changedTypes == null || AgentCommitType.UnstableSnapshot in changedTypes) {
                        projections.refreshDeadline(agentId)
                    }
                },
                onSessionGroupsChanged = { changes ->
                    projections.publishGroupsCommitted(changes)
                },
            )
            val state = sessionScope.KodexAgentState(
                client = dependencies.client,
                storage = storage,
                contextSettings = dependencies.contextSettings,
                clock = dependencies.clock,
                turnStore = turnStore,
                additionalToolSpecs = dependencies.additionalToolSpecs,
                registeredEnvironmentNames = dependencies.registeredEnvironmentNames,
                providerResolver = dependencies.providerResolver,
                remoteContextProvider = dependencies.remoteContextProvider?.let { provider ->
                    { id, _, sources ->
                        val workspace = storage.getWorkspace()
                        provider(id, workspace.environmentId, workspace.cwd, sources)
                    }
                },
            )
            val runtime = withContext(dispatcher) {
                requireOpen()
                state.buildMasterAgentRuntime(
                    dependencies = dependencies,
                    admitTurn = { claim ->
                        lifecycleMutex.withLock {
                            val owner = residency.activeSessionOrNullLocked(agentId)
                            if (owner?.coroutineContext?.get(Job) !== sessionScope.coroutineContext[Job]) {
                                throw AgentResumeNotAdmittedException()
                            }
                            claim()
                        }
                    },
                    turnStore = turnStore,
                    environmentId = boundEnvironmentId,
                    recoverInterruptedTurns = true,
                )
            }
            sessionScope.launch(start = CoroutineStart.UNDISPATCHED) {
                runtime.stopEvents.collect { stopEvent ->
                    mutableStopEvents.tryEmit(IndexedAgentStopEvent(record.rootAgentId, stopEvent, agentId))
                }
            }
            val session = PostgresSession(sessionScope, record.rootAgentId, storage, runtime)
            residency.installLocked(agentId, session, storageScope)
        } catch (failure: Throwable) {
            withContext(NonCancellable) {
                sessionScope.cancelAndJoin()
                storageScope.cancelAndJoin()
            }
            throw failure
        }
    }

    public suspend fun resync() {
        lifecycleMutex.withLock {
            for (agentId in openSessions.value.keys) refreshTimelineLocked(agentId)
            projections.resyncAll()
        }
    }

    private suspend fun refreshTimelineLocked(agentId: AgentId) {
        val session = residency.activeSessionOrNullLocked(agentId) as? PostgresSession ?: return
        try {
            session.storage.refreshObservableState()
        } catch (error: NoSuchElementException) {
            val exists = database.suspendTransaction(dispatcher) { get(agentId) != null }
            if (exists) throw error
            evictDeletedLocked(agentId)
        }
    }

    private suspend fun evictDeletedLocked(agentId: AgentId) {
        residency.closeLocked(agentId)
        projections.withLockOnDispatcher { projections.removeDeadline(agentId) }
    }

    public override suspend fun closeSession(rootAgentId: AgentId): Unit = lifecycleMutex.withLock {
        val record = dbTransaction { get(rootAgentId) } ?: return@withLock
        require(record.parentAgentId == null) { "Agent $rootAgentId is a child agent, not a root Session." }
        residency.closeLocked(rootAgentId)
    }

    public override suspend fun closeAllSessions(): Unit = lifecycleMutex.withLock {
        residency.closeAllLocked()
    }

    public override suspend fun delete(rootAgentId: AgentId) {
        // Phase 1: mark deleting and detach handles under admission lock.
        val handles = lifecycleMutex.withLock {
            val agentIds = dbTransaction {
                requireRoot(rootAgentId)
                idsInSession(rootAgentId)
            }
            val activeTurnIds = projections.queryActiveTurnIds()
            if (agentIds.any { id ->
                    id != rootAgentId &&
                        (residency.activeSessionOrNullLocked(id)?.runtime?.runningTurn?.value != null || id in activeTurnIds)
                }
            ) {
                throw RunningSubagentsPreventDeletion()
            }
            deletingRoots.add(rootAgentId)
            if (rootAgentId in activeTurnIds) {
                runCatching { turnStore.signalCancel(rootAgentId) }
            }
            agentIds.mapNotNull(residency::detachLocked)
        }
        // Phase 2: drain detached sessions OUTSIDE all locks.
        // Phase 3: finalize in fixed lock order (lifecycleMutex -> projections.mutex) and clean up Redis keys.
        withContext(NonCancellable) {
            try {
                handles.forEach { residency.drainDetached(it) }
                lifecycleMutex.withLock {
                    projections.withLockOnDispatcher {
                        requireOpen()
                        val (groupChanges, deletedIds, onSchedulesDeleted) = database.suspendTransaction(dispatcher) {
                            lockAgent(rootAgentId)
                            val group = checkNotNull(sessionCatalogGroup(rootAgentId))
                            val deletedIds = idsInSession(rootAgentId)
                            val onSchedulesDeleted = onDeleteInTransaction(this, rootAgentId)
                            AgentsTable.deleteWhere { AgentsTable.agentId eq rootAgentId.value }
                            Triple(setOf(group), deletedIds, onSchedulesDeleted)
                        }
                        for (id in deletedIds) {
                            runCatching { turnStore.deleteAgentState(id) }
                        }
                        onSchedulesDeleted()
                        projections.publishGroupsCommitted(groupChanges)
                        projections.removeDeadlines(deletedIds.toSet())
                    }
                }
            } finally {
                lifecycleMutex.withLock {
                    deletingRoots.remove(rootAgentId)
                }
            }
        }
    }

    public override suspend fun close(): Unit = closeAndJoin()

    public suspend fun closeAndJoin() {
        withContext(NonCancellable) {
            this@PostgresKodexSessionRepository.coroutineContext[Job]?.cancelJobAndJoin()
            cleanup.join()
            cleanupResult.await().getOrThrow()
        }
    }
}

private class PostgresSession(
    scope: CoroutineScope,
    override val rootAgentId: AgentId,
    override val storage: PostgresAgentStorage,
    override val runtime: AgentRuntime,
) : KodexAgentSession, CoroutineScope by scope
