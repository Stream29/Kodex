@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.agentsession.postgres

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agenteventbus.AfterCommitSignals
import io.github.stream29.kodex.agenteventbus.AgentNotificationSignal
import io.github.stream29.kodex.agenteventbus.BackendSignalKeys
import io.github.stream29.kodex.agenteventbus.SignalDelivery
import io.github.stream29.kodex.agenteventbus.publishAfterCommit
import io.github.stream29.kodex.agenteventbus.publishNotification
import io.github.stream29.kodex.agenteventbus.subscribeSignals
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
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.lockAgent
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.markChildCompleted
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.requireRoot
import io.github.stream29.kodex.agentstate.impl.KodexAgentState
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.decodePayloadJson
import io.github.stream29.kodex.agentstorage.contract.UndeliveredAskUserAnswer
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.agentstorage.postgres.DefaultSessionEnvironmentId
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.recordSessionGroupMutation
import io.github.stream29.kodex.agentstorage.postgres.requireKodexPostgresSchema
import io.github.stream29.kodex.agentstorage.postgres.sessionCatalogGroup
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.utils.coroutines.CoroutineCloseable
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.coroutines.closeOnFailure
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import io.github.stream29.kodex.utils.mq.DefaultMqTopicBufferCapacity
import io.github.stream29.kodex.utils.mq.MqBroker
import io.github.stream29.kodex.utils.mq.MqHeaders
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
    private val environmentId: String,
    private val dispatcher: CoroutineDispatcher,
    initialInventory: RepositoryInventory,
    sessionTtl: Duration,
    origin: TimeMark,
    onTurnActiveRenewal: suspend () -> Unit,
    turnRenewalInterval: () -> Duration,
    private val onDeleteInTransaction: (tx: JdbcTransaction, rootAgentId: AgentId) -> () -> Unit,
    private val broker: MqBroker,
) : KodexSessionRepository, CoroutineCloseable, CoroutineScope by scope {
    private val ownedTurnStore: InMemoryTurnStore? = if (dependencies.turnStore == null) InMemoryTurnStore() else null
    private val effectiveTurnStore: TurnStore = dependencies.turnStore ?: checkNotNull(ownedTurnStore)
    override val turnStore: TurnStore get() = effectiveTurnStore

    init {
        ownedTurnStore?.let { owned ->
            scope.coroutineContext.job.invokeOnCompletion { owned.close() }
        }
    }

    private val originId = Uuid.random().toString()
    private val originHeaders = mapOf(MqHeaders.OriginId to originId)
    private val lifecycleMutex = Mutex()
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
        turnStore = effectiveTurnStore,
        broker = broker,
        originHeaders = originHeaders,
        openSessions = residency.openSessions,
        requireOpen = ::requireOpen,
        initialInventory = initialInventory,
    )
    private val mutableStopEvents = MutableSharedFlow<IndexedAgentStopEvent>(
        replay = 0,
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    public override val entries: StateFlow<List<AgentId>> = projections.entries
    public override val openSessions: StateFlow<Map<AgentId, KodexAgentSession>> = residency.openSessions
    public override val pendingAwaitDeadlines: StateFlow<Map<AgentId, PendingAwaitDeadline>> = projections.pendingAwaitDeadlines
    public override val stopEvents: Flow<IndexedAgentStopEvent> = mutableStopEvents.asSharedFlow()
    public val sessionGroupsNonce: Flow<Long> = projections.sessionGroupsNonce

    init {
        scope.launch { projections.observeRunningGroups() }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            broker.subscribeSignals(RepositoryBindings, DefaultMqTopicBufferCapacity).collect { delivery ->
                when (delivery) {
                    is SignalDelivery.Signal -> if (delivery.headers[MqHeaders.OriginId] != originId) {
                        projections.handleExternalSignal(
                            key = delivery.routingKey,
                            onTimelineSignal = { agentId -> lifecycleMutex.withLock { refreshTimelineLocked(agentId) } },
                            onDeletedSignal = { agentId -> lifecycleMutex.withLock { evictDeletedLocked(agentId) } },
                        )
                    }
                    is SignalDelivery.ResyncRequired -> resync()
                }
            }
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

    /** Returns `true` if [agentId] exists and is a root Session Agent (`parent_agent_id IS NULL`). */
    public suspend fun isRootAgent(agentId: AgentId): Boolean =
        getAgentRecord(agentId)?.let { it.parentAgentId == null } == true

    /** Allocates an empty child in the persisted parent's Session without opening it. */
    public suspend fun createChild(parentAgentId: AgentId, expectedOwner: KodexAgentSession? = null): StoredAgent =
        lifecycleMutex.withLock {
            if (expectedOwner != null && residency.activeSessionOrNullLocked(parentAgentId) !== expectedOwner) {
                throw AgentResumeNotAdmittedException()
            }
            val created = dbTransaction { createChild(parentAgentId) }
            broker.publishAfterCommit(originHeaders) { signals ->
                signals.add(BackendSignalKeys.agentTimeline(created.agentId))
                created
            }
        }

    /** Deletes only an uninitialized child with no commits or children, after failed creation. */
    public suspend fun discardUninitializedChild(agentId: AgentId): Boolean = lifecycleMutex.withLock {
        val removed = dbTransaction { discardUninitializedChild(agentId) != null }
        if (removed) {
            broker.publishAfterCommit(originHeaders) { signals ->
                signals.add(BackendSignalKeys.agentDeleted(agentId))
            }
            projections.removeDeadline(agentId)
            residency.closeLocked(agentId)
        }
        removed
    }

    /** Marks an existing child completed; returns its direct parent only if the marker changed. */
    public suspend fun markChildCompleted(agentId: AgentId): AgentId? = dbTransaction { markChildCompleted(agentId) }

    public override suspend fun list(): List<AgentId> = dbTransaction { querySessionInventory() }

    public override suspend fun listEntries(includeArchived: Boolean): List<KodexSessionEntry> =
        projections.listEntries(includeArchived)

    public override suspend fun getEntry(rootAgentId: AgentId): KodexSessionEntry =
        projections.getEntry(rootAgentId)

    public fun sessionGroupNonce(cwd: String?, environmentId: String = DefaultSessionEnvironmentId): Flow<Long> =
        projections.sessionGroupNonce(cwd, environmentId)

    public suspend fun listSessionGroups(): List<StoredSessionGroup> = projections.listSessionGroups()

    public suspend fun listSessionsInGroup(
        cwd: String?,
        includeArchived: Boolean,
        limit: Int?,
        environmentId: String = DefaultSessionEnvironmentId,
    ): StoredSessionGroupPage = projections.listSessionsInGroup(cwd, includeArchived, limit, environmentId)

    public override suspend fun listUndeliveredAskUserAnswers(limit: Int): List<UndeliveredAskUserAnswer> =
        projections.listUndeliveredAskUserAnswers(limit)

    public override suspend fun getSessionEnvironmentId(agentId: AgentId): String? = dbTransaction {
        queryAgentEnvironmentId(agentId)
    }

    public override suspend fun create(): AgentId = create(environmentId = null)

    public override suspend fun create(environmentId: String?): AgentId = projections.withLockOnDispatcher {
        requireOpen()
        createCopyLocked(sourceAgent = null, environmentIdOverride = environmentId)
    }

    public override suspend fun createFork(sourceRootAgentId: AgentId): AgentId = projections.withLockOnDispatcher {
        requireOpen()
        database.suspendTransaction(dispatcher) { requireRoot(sourceRootAgentId) }
        createCopyLocked(sourceAgent = sourceRootAgentId)
    }

    public override suspend fun createAgentFork(
        sourceAgentId: AgentId,
        expectedOwner: KodexAgentSession?,
        untilExclusive: Int?,
    ): AgentForkCopy? = projections.mutex.withLock {
        requireOpen()
        val remoteRunning = effectiveTurnStore.getTurnState(sourceAgentId).isActive
        withContext(dispatcher) {
            requireOpen()
            val activeOwner = openSessions.value[sourceAgentId]?.takeIf { it.coroutineContext.job.isActive }
            val collectedSignals = linkedSetOf<String>()
            val outcome = database.suspendTransaction(dispatcher) {
                executeAgentForkInTransaction(
                    sourceAgentId = sourceAgentId,
                    activeOwner = activeOwner,
                    expectedOwner = expectedOwner,
                    remoteRunning = remoteRunning,
                    untilExclusive = untilExclusive,
                    defaultEnvironmentId = environmentId,
                    signals = AfterCommitSignals { collectedSignals.add(it) },
                )
            } ?: return@withContext null

            broker.publishAfterCommit(originHeaders) { signals ->
                collectedSignals.forEach(signals::add)
            }
            val settings = AgentCommitType.SettingsSnapshot.decodePayloadJson(outcome.settingsPayload) as KodexAgentSettings
            projections.publishGroupsCommitted(outcome.groupChanges)
            projections.refreshDeadline(outcome.targetAgent)
            projections.updateEntries(database.suspendTransaction(dispatcher) { querySessionInventory() })
            AgentForkCopy(outcome.targetAgent, settings)
        }
    }

    private fun createCopyLocked(
        sourceAgent: AgentId?,
        window: IntRange? = null,
        environmentIdOverride: String? = null,
    ): AgentId {
        val (targetAgent, groups) = broker.publishAfterCommit(originHeaders) { signals ->
            database.transaction {
                if (sourceAgent != null) lockAgent(sourceAgent)
                createCopyInTransaction(
                    sourceAgent = sourceAgent,
                    window = window,
                    signals = signals,
                    defaultEnvironmentId = environmentId,
                    environmentIdOverride = environmentIdOverride,
                )
            }
        }
        projections.publishGroupsCommitted(groups)
        if (sourceAgent != null) projections.refreshDeadline(targetAgent)
        projections.updateEntries(database.transaction { querySessionInventory() })
        return targetAgent
    }

    public override suspend fun open(rootAgentId: AgentId): KodexAgentSession = lifecycleMutex.withLock {
        val record = dbTransaction { requireRoot(rootAgentId) }
        openLocked(record)
    }

    public override suspend fun openAgent(agentId: AgentId): KodexAgentSession? = lifecycleMutex.withLock {
        val record = dbTransaction { get(agentId) } ?: return@withLock null
        openLocked(record)
    }

    public override suspend fun openForAwaitDeadline(
        agentId: AgentId,
        expected: PendingAwaitDeadline,
    ): KodexAgentSession? = lifecycleMutex.withLock {
        if (pendingAwaitDeadlines.value[agentId] != expected) return@withLock null
        val record = projections.withLockOnDispatcher {
            requireOpen()
            if (pendingAwaitDeadlines.value[agentId] != expected) return@withLockOnDispatcher null
            database.suspendTransaction(dispatcher) { get(agentId) }
        } ?: return@withLock null
        openLocked(record)
    }

    private suspend fun openLocked(record: StoredAgent): KodexAgentSession {
        val agentId = record.agentId
        residency.reuseOrCleanupLocked(agentId)?.let { return it }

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
                    projections.tryPublishSignal(BackendSignalKeys.agentTimeline(agentId))
                    if (changedTypes == null || AgentCommitType.UnstableSnapshot in changedTypes) {
                        projections.refreshDeadline(agentId)
                        projections.tryPublishSignal(BackendSignalKeys.agentAwaitDeadline(agentId))
                    }
                },
                onSessionGroupsChanged = { changes ->
                    projections.publishGroupsCommitted(changes)
                    projections.tryPublishSignal(BackendSignalKeys.SessionGroups)
                },
            )
            val state = sessionScope.KodexAgentState(
                client = dependencies.client,
                storage = storage,
                contextSettings = dependencies.contextSettings,
                clock = dependencies.clock,
                turnStore = effectiveTurnStore,
                remoteContextProvider = dependencies.remoteContextProvider,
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
                    turnStore = effectiveTurnStore,
                    mqBroker = broker,
                )
            }
            sessionScope.launch(start = CoroutineStart.UNDISPATCHED) {
                runtime.stopEvents.collect { stopEvent ->
                    mutableStopEvents.tryEmit(IndexedAgentStopEvent(record.rootAgentId, stopEvent, agentId))
                    publishStopNotification(record, stopEvent)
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

    private suspend fun resync() {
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

    private suspend fun publishStopNotification(record: StoredAgent, event: AgentStopEvent) {
        try {
            val notification = when (event) {
                is AgentStopEvent.AssistantMessage ->
                    AgentNotificationSignal.StopAssistantMessage(record.rootAgentId, record.agentId, event.commitIndex)
                is AgentStopEvent.UnhandledError ->
                    AgentNotificationSignal.StopUnhandledError(record.rootAgentId, record.agentId, event.message)
            }
            broker.publishNotification(notification, originHeaders)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            RepositoryLogger.warn(error) { "Cannot publish stop notification for Agent ${record.agentId}." }
        }
    }

    public override suspend fun closeSession(rootAgentId: AgentId): Unit = lifecycleMutex.withLock {
        val record = dbTransaction { get(rootAgentId) } ?: return@withLock
        require(record.parentAgentId == null) { "Agent $rootAgentId is a child agent, not a root Session." }
        residency.closeLocked(rootAgentId)
    }

    public override suspend fun closeAllSessions(): Unit = lifecycleMutex.withLock {
        residency.closeAllLocked()
    }

    public override suspend fun delete(rootAgentId: AgentId): Unit = lifecycleMutex.withLock {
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
        if (rootAgentId in activeTurnIds) {
            runCatching { effectiveTurnStore.signalCancel(rootAgentId) }
        }
        val handles = agentIds.mapNotNull(residency::detachLocked)
        withContext(NonCancellable) {
            handles.forEach { residency.drainDetached(it) }
            projections.withLockOnDispatcher {
                requireOpen()
                val collectedSignals = linkedSetOf<String>()
                val (groupChanges, deletedIds, onSchedulesDeleted) = database.suspendTransaction(dispatcher) {
                    lockAgent(rootAgentId)
                    val group = checkNotNull(sessionCatalogGroup(rootAgentId))
                    val deletedIds = idsInSession(rootAgentId)
                    val onSchedulesDeleted = onDeleteInTransaction(this, rootAgentId)
                    AgentsTable.deleteWhere { AgentsTable.agentId eq rootAgentId.value }
                    collectedSignals.add(BackendSignalKeys.SessionGroups)
                    for (id in deletedIds) {
                        collectedSignals.add(BackendSignalKeys.agentDeleted(id))
                        collectedSignals.add(BackendSignalKeys.agentAwaitDeadline(id))
                    }
                    Triple(recordSessionGroupMutation(group, null), deletedIds, onSchedulesDeleted)
                }
                broker.publishAfterCommit(originHeaders) { signals ->
                    collectedSignals.forEach(signals::add)
                }
                onSchedulesDeleted()
                projections.publishGroupsCommitted(groupChanges)
                projections.removeDeadlines(deletedIds.toSet())
                projections.updateEntries(database.suspendTransaction(dispatcher) { querySessionInventory() })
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
