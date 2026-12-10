@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.agentsession.postgres

import io.github.stream29.kodex.agentsession.contract.AgentNeighborhood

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
import io.github.stream29.kodex.agentsession.contract.SessionCatalogNotifier
import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.createChild
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.createRoot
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
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCreatedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.encodePayloadJson
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.postgres.AgentCommitsTable
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.queryAgentAwaitDeadline
import io.github.stream29.kodex.agentstorage.postgres.queryAgentCwd
import io.github.stream29.kodex.agentstorage.postgres.recomputeAgentExecution
import io.github.stream29.kodex.agentstorage.postgres.requireKodexPostgresSchema
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnControl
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
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.max
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import kotlinx.serialization.json.JsonElement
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
    private val catalogNotifier: SessionCatalogNotifier,
    private val emitCompletionInTransaction: JdbcTransaction.(String, JsonElement) -> Unit,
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
        turnStore = turnStore,
    )
    private val historyInvalidations = Channel<Unit>(Channel.CONFLATED)
    private val projections = PostgresSessionProjections(
        database = database,
        dispatcher = dispatcher,
        turnStore = turnStore,
        catalogNotifier = catalogNotifier,
        requireOpen = ::requireOpen,
        publish = ::publishCatalogChange,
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
    public val sessionGroupsNonce: Flow<Long> = projections.catalogNonce
    /** Invalidates root and child catalog metadata, committed history and running state. */
    public val sessionCatalogNonce: Flow<Long> = projections.catalogNonce

    init {
        scope.launch {
            for (ignored in historyInvalidations) tryPublishCatalogChange()
        }
    }

    private suspend fun publishCatalogChange() {
        withContext(NonCancellable) { tryPublishCatalogChange() }
    }

    private suspend fun tryPublishCatalogChange() {
        try {
            catalogNotifier.publishChange()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            RepositoryLogger.warn(failure) { "Could not publish a committed session catalog change." }
        }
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

    public override suspend fun getAgentStorage(agentId: AgentId): KodexAgentStorage? =
        openAgentStorage(agentId) {}

    public suspend fun openAgentStorage(agentId: AgentId, requireAccess: () -> Unit): PostgresAgentStorage? {
        val record = getAgentRecord(agentId) ?: return null
        return try {
            openStorage(record) {
                requireOpen()
                requireAccess()
            }
        } catch (_: NoSuchElementException) {
            null
        }
    }

    private suspend fun openStorage(record: StoredAgent, requireAccess: () -> Unit): PostgresAgentStorage =
        PostgresAgentStorage.open(
            database = database,
            agentId = record.agentId,
            dispatcher = dispatcher,
            requireAccess = requireAccess,
            onHistoryChanged = { types ->
                if (record.parentAgentId != null) historyInvalidations.trySend(Unit)
                if (types == null || AgentCommitType.UnstableSnapshot in types) projections.refreshDeadline(record.agentId)
            },
            onSessionGroupsChanged = { historyInvalidations.trySend(Unit) },
        )

    /** Reads direct neighbors without acquiring a session owner; null means the selected Agent is missing. */
    public suspend fun readAgentNeighborhood(agentId: AgentId): AgentNeighborhood? =
        dbTransaction { readAgentNeighborhood(agentId) }

    /** Returns `true` if [agentId] exists and is a root Session Agent (`parent_agent_id IS NULL`). */
    public suspend fun isRootAgent(agentId: AgentId): Boolean =
        getAgentRecord(agentId)?.let { it.parentAgentId == null } == true

    /** Allocates an empty child in the persisted parent's Session without opening it. */
    public suspend fun createChild(
        parentAgentId: AgentId,
        cwd: AgentCwd,
        providerConfig: AgentProviderConfig,
        expectedOwner: KodexAgentSession? = null,
    ): StoredAgent =
        lifecycleMutex.withLock {
            if (expectedOwner != null && residency.activeSessionOrNullLocked(parentAgentId) !== expectedOwner) {
                throw AgentResumeNotAdmittedException()
            }
            dbTransaction { createChild(parentAgentId, cwd, providerConfig) }
                .also { publishCatalogChange() }
        }

    /** Deletes only an uninitialized child with no commits or children, after failed creation. */
    public suspend fun discardUninitializedChild(agentId: AgentId): Boolean = lifecycleMutex.withLock {
        val removed = dbTransaction { discardUninitializedChild(agentId) != null }
        if (removed) {
            publishCatalogChange()
            projections.removeDeadline(agentId)
            residency.closeLocked(agentId)
        }
        removed
    }

    /** Marks an existing child completed; returns its direct parent only if the marker changed. */
    public suspend fun markChildCompleted(agentId: AgentId): AgentId? =
        dbTransaction { markChildCompleted(agentId, emitCompletionInTransaction) }
            .also { if (it != null) publishCatalogChange() }

    public override suspend fun completeAgent(agentId: AgentId): StoredAgent {
        val record = checkNotNull(getAgentRecord(agentId)) { "Agent $agentId does not exist." }
        if (record.parentAgentId == null) {
            getEntry(agentId).archive()
            return record
        }
        markChildCompleted(agentId)
        return checkNotNull(getAgentRecord(agentId))
    }

    public override suspend fun spawnSubagent(
        parentAgentId: AgentId,
        settings: KodexAgentSettings,
        initialMessage: StableUserMessage,
    ): StoredAgent = dbTransaction {
        check(lockAgent(parentAgentId)) { "Parent Agent $parentAgentId does not exist." }
        val parent = checkNotNull(get(parentAgentId))
        check(!parent.completed) { "Parent Agent $parentAgentId is complete." }
        val agent = createChild(parentAgentId, settings.cwd, settings.runner.providerConfig)
        val timestamp = dependencies.clock.now()
        val maxIndex = AgentCommitsTable.commitIndex.max()
        val parentHead = AgentCommitsTable.select(maxIndex)
            .where { AgentCommitsTable.agentId eq parentAgentId.value }.single()[maxIndex]
        checkNotNull(parentHead) { "Parent Agent $parentAgentId is not initialized." }
        fun append(id: AgentId, index: Int, commit: AgentCommit) {
            AgentCommitsTable.insert { row ->
                row[AgentCommitsTable.agentId] = id.value
                row[AgentCommitsTable.commitIndex] = index
                row[AgentCommitsTable.ordinal] = 0
                row[AgentCommitsTable.type] = commit.commitType.wireName
                row[AgentCommitsTable.payloadJson] = commit.encodePayloadJson()
                row[AgentCommitsTable.createdAt] = timestamp
            }
        }
        append(agent.agentId, 0, settings)
        val index = Math.incrementExact(parentHead)
        append(parentAgentId, index,
            StableSubagentCreatedEvent(agent.agentId, settings.name.orEmpty()),
        )
        if (parent.parentAgentId == null) recomputeAgentExecution(parentAgentId, isRoot = true)
        enqueueTurnWakeup(agent.agentId, TurnControl.Steer(
            "agent:${agent.agentId.value}:initial",
            RevertClock(checkNotNull(PostgresAgentRecords.run { lockAgentCacheNonce(agent.agentId) })),
            listOf(initialMessage),
        ))
        agent
    }.also { publishCatalogChange() }

    public override suspend fun listEntries(includeArchived: Boolean): List<KodexSessionEntry> =
        projections.listEntries(includeArchived)

    public override suspend fun getEntry(rootAgentId: AgentId): KodexSessionEntry =
        projections.getEntry(rootAgentId)

    public fun sessionGroupNonce(cwd: AgentCwd): Flow<Long> = projections.catalogNonce
        .map { nonce -> nonce to projections.listSessionsInGroup(cwd, includeArchived = true, limit = null) }
        .distinctUntilChanged { old, new ->
            old.second.entries.map { it.catalogFacts() } == new.second.entries.map { it.catalogFacts() }
        }
        .map { it.first }

    public suspend fun readRunningAgents(agentIds: Collection<AgentId>): Set<AgentId> =
        projections.runningAgents(agentIds)

    public suspend fun listSessionGroups(): List<StoredSessionGroup> = projections.listSessionGroups()

    public suspend fun listSessionsInGroup(
        cwd: AgentCwd,
        includeArchived: Boolean,
        limit: Int?,
    ): StoredSessionGroupPage = projections.listSessionsInGroup(cwd, includeArchived, limit)

    public override suspend fun getAgentCwd(agentId: AgentId): AgentCwd? = dbTransaction { queryAgentCwd(agentId) }

    public override suspend fun isManuallyRenamed(rootAgentId: AgentId): Boolean = dbTransaction {
        isRootManuallyRenamed(rootAgentId)
    }

    public override suspend fun markManuallyRenamed(rootAgentId: AgentId) {
        dbTransaction { markRootManuallyRenamed(rootAgentId) }
    }

    public override suspend fun create(
        cwd: AgentCwd,
        providerConfig: AgentProviderConfig,
    ): AgentId = projections.withLockOnDispatcher {
        requireOpen()
        val id = database.transaction { createRoot(cwd, providerConfig) }
        publishCatalogChange()
        id
    }

    public override suspend fun createAgentFork(
        sourceAgentId: AgentId,
        untilExclusive: Int?,
        expectedRevertClock: RevertClock?,
    ): AgentForkCopy? {
        val running = turnStore.getTurnState(sourceAgentId) is TurnState.Active
        val outcome = dbTransaction {
            executeAgentForkInTransaction(sourceAgentId, running, untilExclusive, expectedRevertClock)
        } ?: return null
        publishCatalogChange()
        return AgentForkCopy(outcome.targetAgent, outcome.settings)
    }

    /** Compatibility for callers still passing their execution owner during the RPC migration. */
    public suspend fun createAgentFork(
        sourceAgentId: AgentId,
        expectedOwner: KodexAgentSession?,
        untilExclusive: Int?,
        expectedCacheNonce: Long? = null,
    ): AgentForkCopy? = lifecycleMutex.withLock {
        check(residency.activeSessionOrNullLocked(sourceAgentId) === expectedOwner) { "Fork source owner changed." }
        createAgentFork(sourceAgentId, untilExclusive, expectedCacheNonce?.let(::RevertClock))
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


        val storageScope = CoroutineScope(coroutineContext.minusKey(Job) + SupervisorJob())
        val sessionScope = supervisorChildScope()
        return try {
            val storage = openStorage(record) {
                requireOpen()
                check(storageScope.isActive) { "Session storage is closed" }
            }
            val state = sessionScope.KodexAgentState(
                client = dependencies.client,
                storage = storage,
                contextSettings = dependencies.contextSettings,
                clock = dependencies.clock,
                turnStore = turnStore,
                additionalToolSpecs = dependencies.additionalToolSpecs,
                registeredEnvironmentNames = dependencies.registeredEnvironmentNames,
                providerResolver = dependencies.providerResolver,
                modelResolver = dependencies.modelResolver,
                remoteContextProvider = dependencies.remoteContextProvider?.let { provider ->
                    { id, _, sources ->
                        provider(id, storage.getWorkspace(), sources)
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
            if (projections.runningAgents(agentIds - rootAgentId).isNotEmpty()) {
                throw RunningSubagentsPreventDeletion()
            }
            deletingRoots.add(rootAgentId)
            val activeRoot = turnStore.getTurnState(rootAgentId) as? TurnState.Active
            if (activeRoot != null) {
                runCatching { turnStore.signalCancel(rootAgentId, activeRoot.leaseId) }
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
                        val (deletedIds, onSchedulesDeleted) = database.suspendTransaction(dispatcher) {
                            lockAgent(rootAgentId)
                            requireRoot(rootAgentId)
                            val deletedIds = idsInSession(rootAgentId)
                            val onSchedulesDeleted = onDeleteInTransaction(this, rootAgentId)
                            AgentsTable.deleteWhere { AgentsTable.agentId eq rootAgentId.value }
                            deletedIds to onSchedulesDeleted
                        }
                        projections.removeDeadlines(deletedIds.toSet())
                        publishCatalogChange()
                        onSchedulesDeleted()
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

private fun KodexSessionEntry.catalogFacts() =
    listOf(rootAgentId, archived, name, createdAt, lastActivityAt, running, cwd, providerConfig)

private class PostgresSession(
    scope: CoroutineScope,
    override val rootAgentId: AgentId,
    override val storage: PostgresAgentStorage,
    override val runtime: AgentRuntime,
) : KodexAgentSession, CoroutineScope by scope
