@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)
@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.agentsession.postgres

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agenteventbus.AfterCommitSignals
import io.github.stream29.kodex.agenteventbus.AgentNotificationSignal
import io.github.stream29.kodex.agenteventbus.BackendMqExchanges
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
import io.github.stream29.kodex.agentsession.contract.AgentForkSourceChanged
import io.github.stream29.kodex.agentsession.contract.IndexedAgentStopEvent
import io.github.stream29.kodex.agentsession.contract.KodexAgentDependencies
import io.github.stream29.kodex.agentsession.contract.KodexAgentSession
import io.github.stream29.kodex.agentsession.contract.KodexSessionEntry
import io.github.stream29.kodex.agentsession.contract.KodexSessionRepository
import io.github.stream29.kodex.agentsession.contract.RunningSubagentsPreventDeletion
import io.github.stream29.kodex.agentsession.contract.SessionResidencyTable
import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentsession.contract.pendingDeadline
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.archiveRoot
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.createChild
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.createRoot
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.discardUninitializedChild
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.get
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.idsInSession
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.lockAgent
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.markChildCompleted
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.requireRoot
import io.github.stream29.kodex.agentstate.impl.KodexAgentState
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.decodePayloadJson
import io.github.stream29.kodex.agentstorage.contract.UndeliveredAskUserAnswer
import io.github.stream29.kodex.agentstorage.postgres.AgentCommitsTable
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.agentstorage.postgres.DefaultSessionEnvironmentId
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.SessionCatalogGroup
import io.github.stream29.kodex.agentstorage.postgres.SessionCatalogViewTable
import io.github.stream29.kodex.agentstorage.postgres.recomputeSessionCatalog
import io.github.stream29.kodex.agentstorage.postgres.recordSessionGroupMutation
import io.github.stream29.kodex.agentstorage.postgres.requireKodexPostgresSchema
import io.github.stream29.kodex.agentstorage.postgres.sessionCatalogGroup
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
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
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.jetbrains.exposed.v1.core.CustomFunction
import org.jetbrains.exposed.v1.core.IntegerColumnType
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.between
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.innerJoin
import org.jetbrains.exposed.v1.core.intLiteral
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.max
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.core.not
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.core.stringLiteral
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import kotlin.time.Duration
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlin.uuid.Uuid

public actual class PostgresKodexSessionRepository internal constructor(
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
    actual override val turnStore: TurnStore get() = effectiveTurnStore

    init {
        ownedTurnStore?.let { owned ->
            scope.coroutineContext.job.invokeOnCompletion { owned.close() }
        }
    }

    private val originId = Uuid.random().toString()
    private val originHeaders = mapOf(MqHeaders.OriginId to originId)
    private val lifecycleMutex = Mutex()
    private val projectionMutex = Mutex()
    private val residency = SessionResidencyTable(
        scope = this,
        mutex = lifecycleMutex,
        sessionTtl = sessionTtl,
        origin = origin,
        onTurnActiveRenewal = onTurnActiveRenewal,
        turnRenewalInterval = turnRenewalInterval,
    )
    private val mutableEntries = MutableStateFlow(initialInventory.entries)
    private val mutableAwaitDeadlines = MutableStateFlow(initialInventory.deadlines)
    private val mutableStopEvents = MutableSharedFlow<IndexedAgentStopEvent>(
        replay = 0,
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    public actual override val entries: StateFlow<List<AgentId>> = mutableEntries.asStateFlow()
    public actual override val openSessions: StateFlow<Map<AgentId, KodexAgentSession>> = residency.openSessions
    public actual override val pendingAwaitDeadlines: StateFlow<Map<AgentId, PendingAwaitDeadline>> = mutableAwaitDeadlines.asStateFlow()
    public actual override val stopEvents: Flow<IndexedAgentStopEvent> = mutableStopEvents.asSharedFlow()

    @Volatile
    private var closed = false
    @Volatile
    private var lastKnownActiveTurnIds: Set<AgentId> = emptySet()
    private val groupNonces = SessionGroupNonces(initialInventory.groupNonces)
    public actual val sessionGroupsNonce: Flow<Long> = groupNonces.groups

    private suspend fun queryActiveTurnIds(): Set<AgentId> =
        effectiveTurnStore.listActiveAgentIds().also { lastKnownActiveTurnIds = it }

    @OptIn(ExperimentalCoroutinesApi::class)
    private val runningGroupObservation = scope.launch {
        var previouslyRunning = emptySet<AgentId>()
        openSessions.flatMapLatest { sessions ->
            if (sessions.isEmpty()) {
                flowOf(emptySet())
            } else {
                combine(sessions.map { (id, session) ->
                    session.runtime.runningTurn.map { if (it != null) id else null }.distinctUntilChanged()
                }) { running -> running.filterNotNull().toSet() }
            }
        }.distinctUntilChanged().collect { observedRunning ->
            projectionMutex.withLock {
                if (closed) return@withLock
                val activeTurnIds = queryActiveTurnIds()
                withContext(dispatcher) {
                    if (closed) return@withContext
                    database.transaction {
                        groupNonces.runningChanged(runningGroups(activeTurnIds))
                    }
                    val changed = (observedRunning - previouslyRunning) + (previouslyRunning - observedRunning)
                    previouslyRunning = observedRunning
                    changed.forEach { tryPublishSignal(BackendSignalKeys.agentRunning(it)) }
                }
            }
        }
    }

    private val signalObservation = scope.launch(start = CoroutineStart.UNDISPATCHED) {
        broker.subscribeSignals(RepositoryBindings, DefaultMqTopicBufferCapacity).collect { delivery ->
            when (delivery) {
                is SignalDelivery.Signal -> if (delivery.headers[MqHeaders.OriginId] != originId) {
                    handleExternalSignal(delivery.routingKey)
                }
                is SignalDelivery.ResyncRequired -> resync()
            }
        }
    }

    private val cleanupResult = CompletableDeferred<Result<Unit>>()
    private val cleanup = scope.launch(start = CoroutineStart.UNDISPATCHED) {
        try {
            awaitCancellation()
        } finally {
            val result = runCatching {
                withContext(NonCancellable) {
                    drainRepository()
                }
            }
            cleanupResult.complete(result)
            result.getOrThrow()
        }
    }

    private suspend fun drainRepository() = lifecycleMutex.withLock {
        projectionMutex.withLock { closed = true }
        for (handle in residency.detachAllLocked()) {
            residency.drainDetached(handle)
        }
    }

    private suspend fun <T> withDb(block: () -> T): T {
        currentCoroutineContext().ensureActive()
        return withContext(dispatcher) {
            requireOpen()
            block()
        }
    }

    private suspend fun <T> withProjectionLock(block: () -> T): T =
        projectionMutex.withLock { withContext(dispatcher) { block() } }

    private fun requireOpen() {
        check(!closed && coroutineContext[Job]?.isActive == true) { "Session repository is closed" }
    }

    public actual override suspend fun getAgentRecord(agentId: AgentId): StoredAgent? = withDb {
        database.transaction { get(agentId) }
    }

    public actual suspend fun isRootAgent(agentId: AgentId): Boolean =
        getAgentRecord(agentId)?.let { it.parentAgentId == null } == true

    public actual suspend fun createChild(parentAgentId: AgentId, expectedOwner: KodexAgentSession?): StoredAgent =
        lifecycleMutex.withLock {
            if (expectedOwner != null && residency.activeSessionOrNullLocked(parentAgentId) !== expectedOwner) {
                throw AgentResumeNotAdmittedException()
            }
            withDb {
                broker.publishAfterCommit(originHeaders) { signals ->
                    database.transaction {
                        createChild(parentAgentId).also {
                            signals.add(BackendSignalKeys.agentTimeline(it.agentId))
                        }
                    }
                }
            }
        }

    public actual suspend fun discardUninitializedChild(agentId: AgentId): Boolean = lifecycleMutex.withLock {
        val discarded = withDb {
            val removed = broker.publishAfterCommit(originHeaders) { signals ->
                database.transaction {
                    (discardUninitializedChild(agentId) != null).also {
                        if (it) signals.add(BackendSignalKeys.agentDeleted(agentId))
                    }
                }
            }
            if (removed) mutableAwaitDeadlines.value -= agentId
            removed
        }
        if (discarded) residency.closeLocked(agentId)
        discarded
    }

    public actual suspend fun markChildCompleted(agentId: AgentId): AgentId? = withDb {
        database.transaction { markChildCompleted(agentId) }
    }

    public actual override suspend fun list(): List<AgentId> = withDb {
        database.transaction { querySessionInventory() }
    }

    public actual override suspend fun listEntries(includeArchived: Boolean): List<KodexSessionEntry> {
        requireOpen()
        val activeSessions = openSessions.value
        val activeTurnIds = queryActiveTurnIds()
        return withDb {
            database.transaction {
                AgentsTable
                    .innerJoin(SessionCatalogViewTable, { agentId }, { rootAgentId })
                    .select(RootCatalogColumns)
                    .where {
                        AgentsTable.parentAgentId.isNull() and
                            if (includeArchived) Op.TRUE else (AgentsTable.completed eq false)
                    }
                    .orderBy(AgentsTable.agentId to SortOrder.ASC)
                    .map { row -> entry(decodeCatalogEntryRow(row), activeSessions, activeTurnIds) }
            }
        }
    }

    public actual fun sessionGroupNonce(cwd: String?, environmentId: String): Flow<Long> =
        groupNonces.group(cwd, environmentId)

    public actual suspend fun listSessionGroups(): List<StoredSessionGroup> = projectionMutex.withLock {
        requireOpen()
        val activeTurnIds = queryActiveTurnIds()
        withContext(dispatcher) {
            requireOpen()
            database.transaction {
                val running = runningGroups(activeTurnIds).values.toSet()
                readSessionGroupHeads().map { row ->
                    val groupKey = SessionCatalogGroup(cwd = row.cwd, environmentId = row.environmentId)
                    StoredSessionGroup(
                        cwd = row.cwd,
                        groupNonce = row.nonce,
                        latestUpdatedAt = row.latestUpdatedAt,
                        hasRunning = groupKey in running,
                        hasUnarchived = row.hasUnarchived,
                        environmentId = row.environmentId,
                    )
                }
            }
        }
    }

    public actual suspend fun listSessionsInGroup(
        cwd: String?,
        includeArchived: Boolean,
        limit: Int?,
        environmentId: String,
    ): StoredSessionGroupPage = projectionMutex.withLock {
        requireOpen()
        val active = openSessions.value
        val activeTurnIds = queryActiveTurnIds()
        withContext(dispatcher) {
            requireOpen()
            val page = database.transaction { readSessionGroupPage(cwd, includeArchived, limit, environmentId) }
            StoredSessionGroupPage(page.nonce, page.entries.map { entry(it, active, activeTurnIds) }, page.hiddenCount)
        }
    }

    private fun JdbcTransaction.runningGroups(
        activeTurnIds: Set<AgentId> = lastKnownActiveTurnIds,
    ): Map<AgentId, SessionCatalogGroup> {
        val runningAgentIds = buildSet {
            addAll(activeTurnIds)
            for ((id, owner) in openSessions.value) {
                if (owner.coroutineContext[Job]?.isActive == true && owner.runtime.runningTurn.value != null) {
                    add(id)
                }
            }
        }
        if (runningAgentIds.isEmpty()) return emptyMap()
        return AgentsTable
            .innerJoin(SessionCatalogViewTable, { rootAgentId }, { rootAgentId })
            .select(
                AgentsTable.rootAgentId,
                SessionCatalogViewTable.cwd,
                SessionCatalogViewTable.environmentId,
            )
            .withDistinct()
            .where { AgentsTable.agentId inList runningAgentIds.map { it.value } }
            .associate { row ->
                val envId = row[SessionCatalogViewTable.environmentId].ifBlank { DefaultSessionEnvironmentId }
                AgentId(row[AgentsTable.rootAgentId]) to SessionCatalogGroup(
                    cwd = row[SessionCatalogViewTable.cwd],
                    environmentId = envId,
                )
            }
    }

    private fun publishGroupsCommitted(
        changes: Map<SessionCatalogGroup, Boolean>,
        activeTurnIds: Set<AgentId> = lastKnownActiveTurnIds,
    ) {
        if (changes.isNotEmpty()) {
            database.transaction {
                groupNonces.committed(
                    changes.mapValues { (group, exists) ->
                        if (exists) readSessionGroupNonce(group) else null
                    },
                    runningGroups(activeTurnIds),
                )
            }
        }
    }

    private fun refreshGroupsLocked(activeTurnIds: Set<AgentId>) {
        database.transaction {
            mutableEntries.value = querySessionInventory()
            groupNonces.reconcile(readSessionGroupNonces(), runningGroups(activeTurnIds))
        }
    }

    private suspend fun handleExternalSignal(key: String) {
        if (key == BackendSignalKeys.SessionGroups) {
            projectionMutex.withLock {
                if (closed) return@withLock
                val activeTurnIds = queryActiveTurnIds()
                withContext(dispatcher) {
                    if (!closed) refreshGroupsLocked(activeTurnIds)
                }
            }
            return
        }
        val parts = key.split('.')
        if (parts.size != 3 || parts[0] != "agent") return
        val agentId = parts[1].toIntOrNull()?.takeIf { it >= 0 }?.let(::AgentId) ?: return
        when (key) {
            BackendSignalKeys.agentRunning(agentId) -> projectionMutex.withLock {
                if (closed) return@withLock
                val activeTurnIds = queryActiveTurnIds()
                withContext(dispatcher) {
                    if (!closed) {
                        database.transaction {
                            groupNonces.runningChanged(runningGroups(activeTurnIds))
                        }
                    }
                }
            }
            BackendSignalKeys.agentTimeline(agentId) -> lifecycleMutex.withLock { refreshTimelineLocked(agentId) }
            BackendSignalKeys.agentAwaitDeadline(agentId) -> withProjectionLock { if (!closed) refreshDeadlineLocked(agentId) }
            BackendSignalKeys.agentDeleted(agentId) -> lifecycleMutex.withLock { evictDeletedLocked(agentId) }
        }
    }

    private suspend fun resync() {
        lifecycleMutex.withLock {
            for (agentId in openSessions.value.keys) refreshTimelineLocked(agentId)
            projectionMutex.withLock {
                if (closed) return@withLock
                val activeTurnIds = queryActiveTurnIds()
                withContext(dispatcher) {
                    if (!closed) {
                        database.transaction {
                            mutableAwaitDeadlines.value = queryAwaitDeadlines()
                            mutableEntries.value = querySessionInventory()
                            groupNonces.reconcile(readSessionGroupNonces(), runningGroups(activeTurnIds))
                        }
                    }
                }
            }
        }
    }

    private suspend fun refreshTimelineLocked(agentId: AgentId) {
        val session = residency.activeSessionOrNullLocked(agentId) as? PostgresSession ?: return
        try {
            session.storage.refreshObservableState()
        } catch (error: NoSuchElementException) {
            val exists = withContext(dispatcher) {
                database.transaction { get(agentId) != null }
            }
            if (exists) throw error
            evictDeletedLocked(agentId)
        }
    }

    private suspend fun evictDeletedLocked(agentId: AgentId) {
        residency.closeLocked(agentId)
        withProjectionLock { mutableAwaitDeadlines.value -= agentId }
    }

    public actual override suspend fun getEntry(rootAgentId: AgentId): KodexSessionEntry {
        requireOpen()
        val activeSessions = openSessions.value
        val remoteRunning = effectiveTurnStore.getTurnState(rootAgentId).isActive
        val activeTurnIds = if (remoteRunning) setOf(rootAgentId) else emptySet()
        return withDb {
            database.transaction {
                requireRoot(rootAgentId)
                val row = AgentsTable
                    .innerJoin(SessionCatalogViewTable, { AgentsTable.agentId }, { SessionCatalogViewTable.rootAgentId })
                    .select(RootCatalogColumns)
                    .where { AgentsTable.parentAgentId.isNull() and (AgentsTable.agentId eq rootAgentId.value) }
                    .single()
                entry(decodeCatalogEntryRow(row), activeSessions, activeTurnIds)
            }
        }
    }

    private fun entry(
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
            override suspend fun archive() = archive(rootId, true)
            override suspend fun unarchive() = archive(rootId, false)
        }
    }

    private suspend fun archive(rootAgentId: AgentId, value: Boolean): Unit = withProjectionLock {
        requireOpen()
        val groupChanges = broker.publishAfterCommit(originHeaders) { signals ->
            database.transaction {
                lockAgent(rootAgentId)
                requireRoot(rootAgentId)
                if (!archiveRoot(rootAgentId, value)) return@transaction emptyMap()
                val group = checkNotNull(sessionCatalogGroup(rootAgentId))
                signals.add(BackendSignalKeys.SessionGroups)
                recordSessionGroupMutation(group, group)
            }
        }
        publishGroupsCommitted(groupChanges)
    }

    public actual override suspend fun create(): AgentId = create(environmentId = null)

    public actual override suspend fun create(environmentId: String?): AgentId = withProjectionLock {
        requireOpen()
        createCopyLocked(sourceAgent = null, environmentIdOverride = environmentId)
    }

    public actual override suspend fun getSessionEnvironmentId(agentId: AgentId): String? = withDb {
        database.transaction { queryAgentEnvironmentId(agentId) }
    }

    public actual override suspend fun createFork(sourceRootAgentId: AgentId): AgentId = withProjectionLock {
        requireOpen()
        database.transaction { requireRoot(sourceRootAgentId) }
        createCopyLocked(sourceAgent = sourceRootAgentId)
    }

    public actual override suspend fun createAgentFork(
        sourceAgentId: AgentId,
        expectedOwner: KodexAgentSession?,
        untilExclusive: Int?,
    ): AgentForkCopy? = projectionMutex.withLock {
        requireOpen()
        val remoteRunning = effectiveTurnStore.getTurnState(sourceAgentId).isActive
        withContext(dispatcher) {
            requireOpen()
            val activeOwner = openSessions.value[sourceAgentId]?.takeIf { it.coroutineContext.job.isActive }
            val maxIdxExpr = AgentCommitsTable.commitIndex.max()
            val outcome = broker.publishAfterCommit(originHeaders) { signals ->
                database.transaction {
                    if (!lockAgent(sourceAgentId)) return@transaction null
                    if (activeOwner !== expectedOwner) throw AgentForkSourceChanged()
                    require(activeOwner?.runtime?.runningTurn?.value == null && !remoteRunning) { "Cannot fork a running Agent." }
                    val source = sourceAgentId.value
                    val latest = AgentCommitsTable
                        .select(maxIdxExpr)
                        .where { AgentCommitsTable.agentId eq source }
                        .singleOrNull()
                        ?.get(maxIdxExpr)
                    require(latest != null) { "Cannot fork an uninitialized Agent." }
                    val last = if (untilExclusive == null) latest else untilExclusive - 1
                    require(last in 0..latest) { "Invalid fork boundary." }
                    val settingsType = AgentCommitType.SettingsSnapshot.wireName
                    val hasInitSettings = AgentCommitsTable
                        .select(intLiteral(1))
                        .where {
                            (AgentCommitsTable.agentId eq source) and
                                (AgentCommitsTable.type eq settingsType) and
                                (AgentCommitsTable.commitIndex eq 0)
                        }
                        .limit(1)
                        .firstOrNull() != null
                    require(hasInitSettings) { "Cannot fork an uninitialized Agent." }
                    val payload = AgentCommitsTable
                        .select(AgentCommitsTable.payloadJson)
                        .where {
                            (AgentCommitsTable.agentId eq source) and
                                (AgentCommitsTable.type eq settingsType) and
                                (AgentCommitsTable.commitIndex lessEq last)
                        }
                        .orderBy(AgentCommitsTable.commitIndex to SortOrder.DESC)
                        .limit(1)
                        .single()[AgentCommitsTable.payloadJson]
                    val settings = AgentCommitType.SettingsSnapshot.decodePayloadJson(payload) as KodexAgentSettings
                    val checkpoint = AgentCommitsTable
                        .select(maxIdxExpr)
                        .where {
                            (AgentCommitsTable.agentId eq source) and
                                (AgentCommitsTable.type eq AgentCommitType.CompactionReplay.wireName) and
                                (AgentCommitsTable.commitIndex lessEq last)
                        }
                        .singleOrNull()
                        ?.get(maxIdxExpr) ?: 0

                    val (targetAgent, groups) = createCopyInTransaction(sourceAgentId, checkpoint..last, signals)
                    Triple(targetAgent, settings, groups)
                }
            } ?: return@withContext null

            val (targetAgent, settings, groups) = outcome
            publishGroupsCommitted(groups)
            refreshDeadlineLocked(targetAgent)
            mutableEntries.value = database.transaction { querySessionInventory() }
            AgentForkCopy(targetAgent, settings)
        }
    }

    private fun createCopyLocked(
        sourceAgent: AgentId?,
        window: IntRange? = null,
        environmentIdOverride: String? = null,
    ): AgentId {
        val (targetAgent, groups) = broker.publishAfterCommit(originHeaders) { signals ->
            database.transaction {
                if (sourceAgent != null) {
                    lockAgent(sourceAgent)
                }
                createCopyInTransaction(sourceAgent, window, signals, environmentIdOverride)
            }
        }
        publishGroupsCommitted(groups)
        if (sourceAgent != null) refreshDeadlineLocked(targetAgent)
        mutableEntries.value = database.transaction { querySessionInventory() }
        return targetAgent
    }

    private fun JdbcTransaction.createCopyInTransaction(
        sourceAgent: AgentId?,
        window: IntRange?,
        signals: AfterCommitSignals,
        environmentIdOverride: String? = null,
    ): Pair<AgentId, Map<SessionCatalogGroup, Boolean>> {
        val resolvedEnvironmentId = environmentIdOverride?.trim()?.takeIf(String::isNotEmpty)
            ?: sourceAgent?.let { queryAgentEnvironmentId(it) }
            ?: environmentId
        val targetAgent = createRoot(resolvedEnvironmentId)
        if (sourceAgent != null) {
            val source = sourceAgent.value
            val target = targetAgent.value
            val rangeFilter: Op<Boolean> = if (window == null) {
                AgentCommitsTable.agentId eq source
            } else {
                (AgentCommitsTable.agentId eq source) and
                    ((AgentCommitsTable.commitIndex eq 0) or AgentCommitsTable.commitIndex.between(window.first, window.last))
            }
            copyForkRangeLocked(target, rangeFilter)
            if (window != null && window.first > 0) {
                carryForkSnapshotsLocked(source, target, window.first)
            }
            recomputeSessionCatalog(targetAgent)
            signals.add(BackendSignalKeys.agentAwaitDeadline(targetAgent))
        }
        signals.add(BackendSignalKeys.SessionGroups)
        val group = checkNotNull(sessionCatalogGroup(targetAgent))
        return targetAgent to recordSessionGroupMutation(null, group)
    }

    private fun JdbcTransaction.copyForkRangeLocked(target: Int, rangeCondition: Op<Boolean>) {
        val subagentCreatedWire = AgentCommitType.EventSubagentCreated.wireName
        val unstableWire = AgentCommitType.UnstableSnapshot.wireName
        val armedPos = CustomFunction(
            "strpos",
            IntegerColumnType(),
            AgentCommitsTable.payloadJson,
            stringLiteral("\"armed_for_agent_id\""),
        )
        val isArmedUnstable = (AgentCommitsTable.type eq unstableWire) and (armedPos greater 0)

        AgentCommitsTable.insert(
            AgentCommitsTable.select(
                intLiteral(target),
                AgentCommitsTable.commitIndex,
                AgentCommitsTable.type,
                AgentCommitsTable.createdAt,
                AgentCommitsTable.payloadJson,
            ).where {
                rangeCondition and
                    (AgentCommitsTable.type neq subagentCreatedWire) and
                    not(isArmedUnstable)
            },
            columns = listOf(
                AgentCommitsTable.agentId,
                AgentCommitsTable.commitIndex,
                AgentCommitsTable.type,
                AgentCommitsTable.createdAt,
                AgentCommitsTable.payloadJson,
            ),
        )

        val armedRows = AgentCommitsTable
            .select(
                AgentCommitsTable.commitIndex,
                AgentCommitsTable.createdAt,
                AgentCommitsTable.payloadJson,
            )
            .where { rangeCondition and isArmedUnstable }
            .toList()
        if (armedRows.isNotEmpty()) {
            AgentCommitsTable.batchInsert(armedRows, shouldReturnGeneratedValues = false) { row ->
                this[AgentCommitsTable.agentId] = target
                this[AgentCommitsTable.commitIndex] = row[AgentCommitsTable.commitIndex]
                this[AgentCommitsTable.type] = unstableWire
                this[AgentCommitsTable.createdAt] = row[AgentCommitsTable.createdAt]
                this[AgentCommitsTable.payloadJson] = stripArmedAgentIds(row[AgentCommitsTable.payloadJson])
            }
        }
    }

    private fun JdbcTransaction.carryForkSnapshotsLocked(source: Int, target: Int, checkpoint: Int) {
        val checkpointCreatedAt = AgentCommitsTable
            .select(AgentCommitsTable.createdAt)
            .where {
                (AgentCommitsTable.agentId eq source) and
                    (AgentCommitsTable.type eq AgentCommitType.CompactionReplay.wireName) and
                    (AgentCommitsTable.commitIndex eq checkpoint)
            }
            .singleOrNull()
            ?.get(AgentCommitsTable.createdAt) ?: return

        val snapshotTypes = listOf(
            AgentCommitType.SettingsSnapshot.wireName,
            AgentCommitType.AskUserSnapshot.wireName,
            AgentCommitType.UnstableSnapshot.wireName,
        )
        val existingAtCheckpoint = AgentCommitsTable
            .select(AgentCommitsTable.type)
            .where {
                (AgentCommitsTable.agentId eq source) and
                    (AgentCommitsTable.commitIndex eq checkpoint) and
                    (AgentCommitsTable.type inList snapshotTypes)
            }
            .mapTo(HashSet()) { it[AgentCommitsTable.type] }

        val unstableWire = AgentCommitType.UnstableSnapshot.wireName
        for (wireType in snapshotTypes) {
            if (wireType in existingAtCheckpoint) continue
            val priorPayload = AgentCommitsTable
                .select(AgentCommitsTable.payloadJson)
                .where {
                    (AgentCommitsTable.agentId eq source) and
                        (AgentCommitsTable.type eq wireType) and
                        (AgentCommitsTable.commitIndex less checkpoint)
                }
                .orderBy(AgentCommitsTable.commitIndex to SortOrder.DESC)
                .limit(1)
                .singleOrNull()
                ?.get(AgentCommitsTable.payloadJson) ?: continue

            val payload = if (wireType == unstableWire && "\"armed_for_agent_id\"" in priorPayload) {
                stripArmedAgentIds(priorPayload)
            } else {
                priorPayload
            }
            AgentCommitsTable.insert {
                it[agentId] = target
                it[commitIndex] = checkpoint
                it[type] = wireType
                it[createdAt] = checkpointCreatedAt
                it[payloadJson] = payload
            }
        }
    }

    public actual override suspend fun open(rootAgentId: AgentId): KodexAgentSession = lifecycleMutex.withLock {
        val record = withDb {
            database.transaction { requireRoot(rootAgentId) }
        }
        openLocked(record)
    }

    public actual override suspend fun openAgent(agentId: AgentId): KodexAgentSession? = lifecycleMutex.withLock {
        val record = withDb {
            database.transaction { get(agentId) }
        } ?: return@withLock null
        openLocked(record)
    }

    public actual override suspend fun openForAwaitDeadline(
        agentId: AgentId,
        expected: PendingAwaitDeadline,
    ): KodexAgentSession? = lifecycleMutex.withLock {
        if (mutableAwaitDeadlines.value[agentId] != expected) return@withLock null
        val record = withProjectionLock {
            requireOpen()
            if (mutableAwaitDeadlines.value[agentId] != expected) return@withProjectionLock null
            database.transaction { get(agentId) }
        } ?: return@withLock null
        openLocked(record)
    }

    private suspend fun openLocked(record: StoredAgent): KodexAgentSession {
        val agentId = record.agentId
        residency.reuseOrCleanupLocked(agentId)?.let { return it }

        val storageScope = CoroutineScope(coroutineContext.minusKey(Job) + SupervisorJob())
        val sessionScope = supervisorChildScope()
        return try {
            val storage = withDb {
                PostgresAgentStorage(
                    database = database,
                    agentId = agentId,
                    dispatcher = dispatcher,
                    requireAccess = { check(!closed && storageScope.isActive) { "Session storage is closed" } },
                    onHistoryChanged = { changedTypes ->
                        tryPublishSignal(BackendSignalKeys.agentTimeline(agentId))
                        if (changedTypes == null || AgentCommitType.UnstableSnapshot in changedTypes) {
                            refreshDeadlineLocked(agentId)
                            tryPublishSignal(BackendSignalKeys.agentAwaitDeadline(agentId))
                        }
                    },
                    onSessionGroupsChanged = { changes ->
                        publishGroupsCommitted(changes)
                        tryPublishSignal(BackendSignalKeys.SessionGroups)
                    },
                )
            }
            val state = sessionScope.KodexAgentState(
                client = dependencies.client,
                storage = storage,
                contextSettings = dependencies.contextSettings,
                clock = dependencies.clock,
                turnStore = effectiveTurnStore,
                remoteContextProvider = dependencies.remoteContextProvider,
            )
            val runtime = state.buildMasterAgentRuntime(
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
            sessionScope.launch(start = CoroutineStart.UNDISPATCHED) {
                runtime.stopEvents.collect { stopEvent ->
                    mutableStopEvents.tryEmit(IndexedAgentStopEvent(record.rootAgentId, stopEvent, agentId))
                    publishStopNotification(record, stopEvent)
                }
            }
            val session = PostgresSession(sessionScope, record.rootAgentId, storage, runtime)
            withDb { /* verify repository is still open before install */ }
            residency.installLocked(agentId, session, storageScope)
        } catch (failure: Throwable) {
            withContext(NonCancellable) {
                sessionScope.cancelAndJoin()
                storageScope.cancelAndJoin()
            }
            throw failure
        }
    }

    private fun tryPublishSignal(routingKey: String) {
        try {
            broker.tryPublish(BackendMqExchanges.Broadcast, routingKey, byteArrayOf(), originHeaders)
        } catch (_: Exception) {
            // The mutation has already committed or completed; invalidation is best effort.
        }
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

    public actual override suspend fun closeSession(rootAgentId: AgentId): Unit = lifecycleMutex.withLock {
        val record = withDb { database.transaction { get(rootAgentId) } } ?: return@withLock
        require(record.parentAgentId == null) { "Agent $rootAgentId is a child agent, not a root Session." }
        residency.closeLocked(rootAgentId)
    }

    public actual override suspend fun closeAllSessions(): Unit = lifecycleMutex.withLock {
        residency.closeAllLocked()
    }

    public actual override suspend fun delete(rootAgentId: AgentId): Unit = lifecycleMutex.withLock {
        val agentIds = withDb {
            database.transaction {
                requireRoot(rootAgentId)
                idsInSession(rootAgentId)
            }
        }
        val activeTurnIds = queryActiveTurnIds()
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
            withProjectionLock {
                requireOpen()
                val (groupChanges, deletedIds, onSchedulesDeleted) = broker.publishAfterCommit(originHeaders) { signals ->
                    database.transaction {
                        lockAgent(rootAgentId)
                        val group = checkNotNull(sessionCatalogGroup(rootAgentId))
                        val deletedIds = idsInSession(rootAgentId)
                        val onSchedulesDeleted = onDeleteInTransaction(this, rootAgentId)
                        AgentsTable.deleteWhere { AgentsTable.agentId eq rootAgentId.value }
                        signals.add(BackendSignalKeys.SessionGroups)
                        for (id in deletedIds) {
                            signals.add(BackendSignalKeys.agentDeleted(id))
                            signals.add(BackendSignalKeys.agentAwaitDeadline(id))
                        }
                        Triple(recordSessionGroupMutation(group, null), deletedIds, onSchedulesDeleted)
                    }
                }
                onSchedulesDeleted()
                publishGroupsCommitted(groupChanges)
                mutableAwaitDeadlines.value -= deletedIds.toSet()
                mutableEntries.value = database.transaction { querySessionInventory() }
            }
        }
    }

    public actual override suspend fun listUndeliveredAskUserAnswers(limit: Int): List<UndeliveredAskUserAnswer> {
        require(limit >= 0) { "Limit $limit must be non-negative." }
        return withDb {
            if (limit == 0) return@withDb emptyList()
            database.transaction {
                val latestSnapshots = AgentCommitsTable
                    .select(AgentCommitsTable.agentId, AgentCommitsTable.payloadJson)
                    .withDistinctOn(AgentCommitsTable.agentId)
                    .where { AgentCommitsTable.type eq AgentCommitType.AskUserSnapshot.wireName }
                    .orderBy(
                        AgentCommitsTable.agentId to SortOrder.ASC,
                        AgentCommitsTable.commitIndex to SortOrder.DESC,
                    )
                    .toList()

                val results = ArrayList<UndeliveredAskUserAnswer>(minOf(limit, 16))
                for (row in latestSnapshots) {
                    val agentIdVal = row[AgentCommitsTable.agentId]
                    val snapshot = AgentCommitType.AskUserSnapshot.decodePayloadJson(
                        row[AgentCommitsTable.payloadJson],
                        OpenAiJsonCodec,
                    ) as AskUserSnapshot
                    val answered = snapshot.entries.filter { it.answer != null }
                    if (answered.isEmpty()) continue

                    val deliveredAskIds = AgentCommitsTable
                        .select(AgentCommitsTable.payloadJson)
                        .where {
                            (AgentCommitsTable.agentId eq agentIdVal) and
                                (AgentCommitsTable.type eq AgentCommitType.EventAskUser.wireName)
                        }
                        .mapTo(HashSet()) { evRow ->
                            (AgentCommitType.EventAskUser.decodePayloadJson(
                                evRow[AgentCommitsTable.payloadJson],
                                OpenAiJsonCodec,
                            ) as StableAskUserEvent).askId
                        }

                    for (entry in answered) {
                        if (entry.askId !in deliveredAskIds) {
                            results.add(UndeliveredAskUserAnswer(agentId = AgentId(agentIdVal), entry = entry))
                            if (results.size >= limit) return@transaction results
                        }
                    }
                }
                results
            }
        }
    }

    public actual override suspend fun close(): Unit = closeAndJoin()

    private fun refreshDeadlineLocked(agentId: AgentId) {
        val deadline = try {
            database.transaction {
                AgentCommitsTable
                    .select(AgentCommitsTable.commitIndex, AgentCommitsTable.payloadJson)
                    .where {
                        (AgentCommitsTable.agentId eq agentId.value) and
                            (AgentCommitsTable.type eq AgentCommitType.UnstableSnapshot.wireName)
                    }
                    .orderBy(AgentCommitsTable.commitIndex to SortOrder.DESC)
                    .limit(1)
                    .singleOrNull()
                    ?.let { row ->
                        decodeAwaitDeadline(
                            agentId,
                            row[AgentCommitsTable.commitIndex],
                            row[AgentCommitsTable.payloadJson],
                        )
                    }
            }
        } catch (error: Exception) {
            AwaitProjectionLogger.error(error) { "Cannot refresh await_event deadline for Agent $agentId." }
            return
        }
        mutableAwaitDeadlines.value = if (deadline == null) {
            mutableAwaitDeadlines.value - agentId
        } else {
            mutableAwaitDeadlines.value + (agentId to deadline)
        }
    }

    public actual suspend fun closeAndJoin() {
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

public actual suspend fun CoroutineScope.PostgresKodexSessionRepository(
    database: PostgresDatabase,
    dependencies: KodexAgentDependencies,
    broker: MqBroker,
    environmentId: String,
    sessionTtl: Duration,
    timeSource: TimeSource,
    onTurnActiveRenewal: suspend () -> Unit,
    turnRenewalInterval: () -> Duration,
    dispatcher: CoroutineDispatcher,
    onDeleteInTransaction: (tx: JdbcTransaction, rootAgentId: AgentId) -> () -> Unit,
): PostgresKodexSessionRepository {
    require(sessionTtl.isPositive()) { "sessionTtl must be positive: $sessionTtl" }
    require(environmentId.isNotBlank()) { "environmentId must not be blank." }
    return supervisorChildScope().closeOnFailure(CoroutineScope::cancelAndJoin) { scope ->
        withContext(dispatcher) {
            requireKodexPostgresSchema(database)
            val initialInventory = database.transaction { readInventory() }
            currentCoroutineContext().ensureActive()
            scope.coroutineContext.ensureActive()
            PostgresKodexSessionRepository(
                scope = scope,
                database = database,
                dependencies = dependencies,
                environmentId = environmentId,
                dispatcher = dispatcher,
                initialInventory = initialInventory,
                sessionTtl = sessionTtl,
                origin = timeSource.markNow(),
                onTurnActiveRenewal = onTurnActiveRenewal,
                turnRenewalInterval = turnRenewalInterval,
                onDeleteInTransaction = onDeleteInTransaction,
                broker = broker,
            )
        }
    }
}

private fun stripArmedAgentIds(payloadJson: String): String {
    val parsed = OpenAiJsonCodec.parseToJsonElement(payloadJson)
    if (parsed !is JsonArray) return payloadJson
    val updated = JsonArray(parsed.map { item ->
        if (item is JsonObject && (item["type"] as? JsonPrimitive)?.contentOrNull == "await_event") {
            JsonObject(item.filterKeys { it != "armed_for_agent_id" })
        } else {
            item
        }
    })
    return OpenAiJsonCodec.encodeToString(JsonArray.serializer(), updated)
}

private val RepositoryBindings = setOf(
    BackendSignalKeys.SessionGroups,
    BackendSignalKeys.AllAgentRunning,
    BackendSignalKeys.AllAgentTimelines,
    BackendSignalKeys.AllAgentAwaitDeadlines,
    BackendSignalKeys.AllAgentDeleted,
)

internal data class RepositoryInventory(
    val entries: List<AgentId>,
    val deadlines: Map<AgentId, PendingAwaitDeadline>,
    val groupNonces: Map<SessionCatalogGroup, Long>,
)

private fun JdbcTransaction.readInventory(): RepositoryInventory = RepositoryInventory(
    entries = querySessionInventory(),
    deadlines = queryAwaitDeadlines(),
    groupNonces = readSessionGroupNonces(),
)

private fun JdbcTransaction.queryAgentEnvironmentId(agentId: AgentId): String? =
    AgentsTable
        .innerJoin(SessionCatalogViewTable, { rootAgentId }, { rootAgentId })
        .select(SessionCatalogViewTable.environmentId)
        .where { AgentsTable.agentId eq agentId.value }
        .singleOrNull()
        ?.get(SessionCatalogViewTable.environmentId)

private fun JdbcTransaction.querySessionInventory(): List<AgentId> =
    AgentsTable
        .select(AgentsTable.agentId)
        .where { AgentsTable.parentAgentId.isNull() }
        .orderBy(AgentsTable.agentId to SortOrder.ASC)
        .map { AgentId(it[AgentsTable.agentId]) }

private fun JdbcTransaction.queryAwaitDeadlines(): Map<AgentId, PendingAwaitDeadline> = buildMap {
    var after = -1
    while (true) {
        val rows = AgentCommitsTable
            .select(
                AgentCommitsTable.agentId,
                AgentCommitsTable.commitIndex,
                AgentCommitsTable.payloadJson,
            )
            .withDistinctOn(AgentCommitsTable.agentId)
            .where {
                (AgentCommitsTable.agentId greater after) and
                    (AgentCommitsTable.type eq AgentCommitType.UnstableSnapshot.wireName)
            }
            .orderBy(
                AgentCommitsTable.agentId to SortOrder.ASC,
                AgentCommitsTable.commitIndex to SortOrder.DESC,
            )
            .limit(256)
            .toList()
        for (row in rows) {
            val agentId = AgentId(row[AgentCommitsTable.agentId])
            decodeAwaitDeadline(
                agentId,
                row[AgentCommitsTable.commitIndex],
                row[AgentCommitsTable.payloadJson],
            )?.let { put(agentId, it) }
        }
        if (rows.size < 256) break
        after = rows.last()[AgentCommitsTable.agentId]
    }
}

private fun decodeAwaitDeadline(agentId: AgentId, index: Int, payload: String): PendingAwaitDeadline? =
    try {
        (AgentCommitType.UnstableSnapshot.decodePayloadJson(payload) as UnstableSnapshot).pendingDeadline(agentId, index)
    } catch (error: IllegalArgumentException) {
        AwaitProjectionLogger.warn(error) { "Invalid current unstable snapshot for Agent $agentId at index $index." }
        null
    }

private val AwaitProjectionLogger = KotlinLogging.logger {}
private val RepositoryLogger = KotlinLogging.logger {}
