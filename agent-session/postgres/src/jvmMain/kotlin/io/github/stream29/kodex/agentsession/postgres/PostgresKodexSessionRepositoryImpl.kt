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
import io.github.stream29.kodex.agentstate.impl.KodexAgentState
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.decodePayloadJson
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.encodePayloadJson
import io.github.stream29.kodex.agentstorage.contract.UndeliveredAskUserAnswer
import io.github.stream29.kodex.agentstorage.postgres.DefaultSessionEnvironmentId
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresSqlSession
import io.github.stream29.kodex.agentstorage.postgres.SessionCatalogGroup
import io.github.stream29.kodex.agentstorage.postgres.recomputeSessionCatalog
import io.github.stream29.kodex.agentstorage.postgres.recordSessionGroupMutation
import io.github.stream29.kodex.agentstorage.postgres.requireKodexPostgresSchema
import io.github.stream29.kodex.agentstorage.postgres.sessionCatalogGroup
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
import kotlin.time.Duration
import kotlin.time.Instant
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
    private val onDeleteInTransaction: (tx: PostgresSqlSession, rootAgentId: AgentId) -> () -> Unit,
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
                    database.withConnection { conn ->
                        groupNonces.runningChanged(runningGroups(conn, activeTurnIds))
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
        database.withConnection { PostgresAgentRecords.get(it, agentId) }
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
                    database.transaction { tx ->
                        PostgresAgentRecords.createChild(tx, parentAgentId).also {
                            signals.add(BackendSignalKeys.agentTimeline(it.agentId))
                        }
                    }
                }
            }
        }

    public actual suspend fun discardUninitializedChild(agentId: AgentId): Boolean = lifecycleMutex.withLock {
        val discarded = withDb {
            val removed = broker.publishAfterCommit(originHeaders) { signals ->
                database.transaction { tx ->
                    (PostgresAgentRecords.discardUninitializedChild(tx, agentId) != null).also {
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
        database.transaction { tx -> PostgresAgentRecords.markChildCompleted(tx, agentId) }
    }

    public actual override suspend fun list(): List<AgentId> = withDb {
        database.withConnection { querySessionInventory(it) }
    }

    public actual override suspend fun listEntries(includeArchived: Boolean): List<KodexSessionEntry> {
        requireOpen()
        val activeSessions = openSessions.value
        val activeTurnIds = queryActiveTurnIds()
        return withDb {
            database.withConnection { conn ->
                conn.query(rootCatalogQuery(includeArchived)).map { row -> entry(row, activeSessions, activeTurnIds) }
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
            database.withConnection { conn ->
                val running = runningGroups(conn, activeTurnIds).values.toSet()
                conn.readSessionGroupHeads().map { row ->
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
            val page = database.withConnection { it.readSessionGroupPage(cwd, includeArchived, limit, environmentId) }
            StoredSessionGroupPage(page.nonce, page.rows.map { entry(it, active, activeTurnIds) }, page.hiddenCount)
        }
    }

    private fun runningGroups(
        session: PostgresSqlSession,
        activeTurnIds: Set<AgentId> = lastKnownActiveTurnIds,
    ): Map<AgentId, SessionCatalogGroup> = buildMap {
        val runningAgentIds = buildSet {
            addAll(activeTurnIds)
            for ((id, owner) in openSessions.value) {
                if (owner.coroutineContext[Job]?.isActive == true && owner.runtime.runningTurn.value != null) {
                    add(id)
                }
            }
        }
        if (runningAgentIds.isEmpty()) return@buildMap
        val placeholders = runningAgentIds.joinToString(",") { "?" }
        val rows = session.query(
            """
            SELECT DISTINCT a.root_agent_id, c.cwd, c.environment_id
            FROM agents AS a
            JOIN session_catalog_view AS c ON c.root_agent_id = a.root_agent_id
            WHERE a.agent_id IN ($placeholders)
            """.trimIndent(),
            runningAgentIds.map { it.value },
        )
        for (row in rows) {
            val envId = (row[2] as String?)?.takeIf(String::isNotBlank) ?: DefaultSessionEnvironmentId
            put(AgentId((row[0] as Number).toInt()), SessionCatalogGroup(cwd = row[1] as String?, environmentId = envId))
        }
    }

    private fun publishGroupsCommitted(
        changes: Map<SessionCatalogGroup, Boolean>,
        activeTurnIds: Set<AgentId> = lastKnownActiveTurnIds,
    ) {
        if (changes.isNotEmpty()) {
            database.withConnection { conn ->
                groupNonces.committed(
                    changes.mapValues { (group, exists) ->
                        if (exists) conn.readSessionGroupNonce(group) else null
                    },
                    runningGroups(conn, activeTurnIds),
                )
            }
        }
    }

    private fun refreshGroupsLocked(activeTurnIds: Set<AgentId>) {
        database.withConnection { conn ->
            mutableEntries.value = querySessionInventory(conn)
            groupNonces.reconcile(conn.readSessionGroupNonces(), runningGroups(conn, activeTurnIds))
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
                        database.withConnection { conn ->
                            groupNonces.runningChanged(runningGroups(conn, activeTurnIds))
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
                        database.withConnection { conn ->
                            mutableAwaitDeadlines.value = queryAwaitDeadlines(conn)
                            mutableEntries.value = querySessionInventory(conn)
                            groupNonces.reconcile(conn.readSessionGroupNonces(), runningGroups(conn, activeTurnIds))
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
                database.withConnection { PostgresAgentRecords.get(it, agentId) != null }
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
            database.withConnection { conn ->
                PostgresAgentRecords.requireRoot(conn, rootAgentId)
                entry(
                    conn.query("$RootCatalog AND root.agent_id = ?", listOf(rootAgentId.value)).single(),
                    activeSessions,
                    activeTurnIds,
                )
            }
        }
    }

    private fun entry(
        row: List<Any?>,
        activeSessions: Map<AgentId, KodexAgentSession>,
        activeTurnIds: Set<AgentId>,
    ): KodexSessionEntry {
        val rootId = AgentId((row[0] as Number).toInt())
        val owner = activeSessions[rootId]?.takeIf { it.coroutineContext[Job]?.isActive == true }
        val resolvedEnvId = (row.getOrNull(6) as String?)?.takeIf(String::isNotBlank) ?: DefaultSessionEnvironmentId
        return object : KodexSessionEntry {
            override val rootAgentId = rootId
            override val archived = row[1] as Boolean
            override val name = row[2] as String?
            override val createdAt = row[4] as Instant?
            override val lastActivityAt = row[5] as Instant?
            override val isActive = owner != null
            override val running = (owner?.runtime?.runningTurn?.value != null) || (rootId in activeTurnIds)
            override val environmentId = resolvedEnvId
            override suspend fun archive() = archive(rootId, true)
            override suspend fun unarchive() = archive(rootId, false)
        }
    }

    private suspend fun archive(rootAgentId: AgentId, value: Boolean): Unit = withProjectionLock {
        requireOpen()
        val groupChanges = broker.publishAfterCommit(originHeaders) { signals ->
            database.transaction { tx ->
                PostgresAgentRecords.lockAgent(tx, rootAgentId)
                PostgresAgentRecords.requireRoot(tx, rootAgentId)
                if (!PostgresAgentRecords.archiveRoot(tx, rootAgentId, value)) return@transaction emptyMap()
                val group = checkNotNull(tx.sessionCatalogGroup(rootAgentId))
                signals.add(BackendSignalKeys.SessionGroups)
                tx.recordSessionGroupMutation(group, group)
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
        database.withConnection { queryAgentEnvironmentId(it, agentId) }
    }

    public actual override suspend fun createFork(sourceRootAgentId: AgentId): AgentId = withProjectionLock {
        requireOpen()
        database.withConnection { PostgresAgentRecords.requireRoot(it, sourceRootAgentId) }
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
            val outcome = broker.publishAfterCommit(originHeaders) { signals ->
                database.transaction { tx ->
                    if (!PostgresAgentRecords.lockAgent(tx, sourceAgentId)) return@transaction null
                    if (activeOwner !== expectedOwner) throw AgentForkSourceChanged()
                    require(activeOwner?.runtime?.runningTurn?.value == null && !remoteRunning) { "Cannot fork a running Agent." }
                    val source = sourceAgentId.value
                    val latest = (tx.query(
                        "SELECT max(commit_index) FROM agent_commits WHERE agent_id = ?",
                        listOf(source),
                    ).single()[0] as Number?)?.toInt()
                    require(latest != null) { "Cannot fork an uninitialized Agent." }
                    val last = if (untilExclusive == null) latest else untilExclusive - 1
                    require(last in 0..latest) { "Invalid fork boundary." }
                    val settingsType = AgentCommitType.SettingsSnapshot.wireName
                    require(
                        tx.query(
                            "SELECT 1 FROM agent_commits WHERE agent_id = ? AND type = ? AND commit_index = 0",
                            listOf(source, settingsType),
                        ).isNotEmpty(),
                    ) { "Cannot fork an uninitialized Agent." }
                    val payload = tx.query(
                        """
                        SELECT payload_json FROM agent_commits
                        WHERE agent_id = ? AND type = ? AND commit_index <= ?
                        ORDER BY commit_index DESC LIMIT 1
                        """.trimIndent(),
                        listOf(source, settingsType, last),
                    ).single()[0] as String
                    val settings = AgentCommitType.SettingsSnapshot.decodePayloadJson(payload) as KodexAgentSettings
                    val checkpoint = (tx.query(
                        "SELECT max(commit_index) FROM agent_commits WHERE agent_id = ? AND type = ? AND commit_index <= ?",
                        listOf(source, AgentCommitType.CompactionReplay.wireName, last),
                    ).single()[0] as Number?)?.toInt() ?: 0

                    val (targetAgent, groups) = createCopyInTransaction(tx, sourceAgentId, checkpoint..last, signals)
                    Triple(targetAgent, settings, groups)
                }
            } ?: return@withContext null

            val (targetAgent, settings, groups) = outcome
            publishGroupsCommitted(groups)
            refreshDeadlineLocked(targetAgent)
            mutableEntries.value = database.withConnection { querySessionInventory(it) }
            AgentForkCopy(targetAgent, settings)
        }
    }

    private fun createCopyLocked(
        sourceAgent: AgentId?,
        window: IntRange? = null,
        environmentIdOverride: String? = null,
    ): AgentId {
        val (targetAgent, groups) = broker.publishAfterCommit(originHeaders) { signals ->
            database.transaction { tx ->
                if (sourceAgent != null) {
                    PostgresAgentRecords.lockAgent(tx, sourceAgent)
                }
                createCopyInTransaction(tx, sourceAgent, window, signals, environmentIdOverride)
            }
        }
        publishGroupsCommitted(groups)
        if (sourceAgent != null) refreshDeadlineLocked(targetAgent)
        mutableEntries.value = database.withConnection { querySessionInventory(it) }
        return targetAgent
    }

    private fun createCopyInTransaction(
        tx: PostgresSqlSession,
        sourceAgent: AgentId?,
        window: IntRange?,
        signals: AfterCommitSignals,
        environmentIdOverride: String? = null,
    ): Pair<AgentId, Map<SessionCatalogGroup, Boolean>> {
        val resolvedEnvironmentId = environmentIdOverride?.trim()?.takeIf(String::isNotEmpty)
            ?: sourceAgent?.let { queryAgentEnvironmentId(tx, it) }
            ?: environmentId
        val targetAgent = PostgresAgentRecords.createRoot(tx, resolvedEnvironmentId)
        if (sourceAgent != null) {
            val source = sourceAgent.value
            val target = targetAgent.value
            val rangeFilter = if (window == null) "" else " AND (commit_index = 0 OR commit_index BETWEEN ? AND ?)"
            copyForkRowsLocked(
                tx,
                target,
                "SELECT type, commit_index, payload_json, created_at FROM agent_commits WHERE agent_id = ?$rangeFilter",
                listOf(source) + if (window == null) emptyList() else listOf(window.first, window.last),
            )
            if (window != null && window.first > 0) {
                carryForkSnapshotsLocked(tx, source, target, window.first)
            }
            tx.recomputeSessionCatalog(targetAgent)
            signals.add(BackendSignalKeys.agentAwaitDeadline(targetAgent))
        }
        signals.add(BackendSignalKeys.SessionGroups)
        val group = checkNotNull(tx.sessionCatalogGroup(targetAgent))
        return targetAgent to tx.recordSessionGroupMutation(null, group)
    }

    private fun carryForkSnapshotsLocked(tx: PostgresSqlSession, source: Int, target: Int, checkpoint: Int) {
        for (type in listOf(AgentCommitType.SettingsSnapshot, AgentCommitType.AskUserSnapshot, AgentCommitType.UnstableSnapshot)) {
            copyForkRowsLocked(
                tx,
                target,
                """
                SELECT prior.type, ?::integer AS commit_index, prior.payload_json, checkpoint.created_at
                FROM agent_commits AS prior
                JOIN agent_commits AS checkpoint
                    ON checkpoint.agent_id = prior.agent_id AND checkpoint.type = ? AND checkpoint.commit_index = ?
                WHERE prior.agent_id = ? AND prior.type = ? AND prior.commit_index < ?
                    AND NOT EXISTS (
                        SELECT 1 FROM agent_commits AS own
                        WHERE own.agent_id = prior.agent_id AND own.type = prior.type AND own.commit_index = ?
                    )
                ORDER BY prior.commit_index DESC
                LIMIT 1
                """.trimIndent(),
                listOf(checkpoint, AgentCommitType.CompactionReplay.wireName, checkpoint, source, type.wireName, checkpoint, checkpoint),
            )
        }
    }

    private fun copyForkRowsLocked(
        tx: PostgresSqlSession,
        target: Int,
        selection: String,
        parameters: List<Any?>,
    ) {
        val subagentCreatedWire = AgentCommitType.EventSubagentCreated.wireName
        val unstableWire = AgentCommitType.UnstableSnapshot.wireName

        tx.execute(
            """
            INSERT INTO agent_commits (agent_id, commit_index, type, created_at, payload_json)
            SELECT ?, src.commit_index, src.type, src.created_at, src.payload_json
            FROM ($selection) AS src
            WHERE src.type <> ?
              AND NOT (src.type = ? AND strpos(src.payload_json, '"armed_for_agent_id"') > 0)
            """.trimIndent(),
            listOf(target) + parameters + listOf(subagentCreatedWire, unstableWire),
        )

        val armedRows = tx.query(
            """
            SELECT src.commit_index, src.created_at, src.payload_json
            FROM ($selection) AS src
            WHERE src.type = ? AND strpos(src.payload_json, '"armed_for_agent_id"') > 0
            """.trimIndent(),
            parameters + listOf(unstableWire),
        )
        for (row in armedRows) {
            val commitIndex = (row[0] as Number).toInt()
            val createdAt = row[1] as Instant
            val stripped = stripArmedAgentIds(row[2] as String)
            tx.execute(
                """
                INSERT INTO agent_commits (agent_id, commit_index, type, created_at, payload_json)
                VALUES (?, ?, ?, ?, ?)
                """.trimIndent(),
                listOf(target, commitIndex, unstableWire, createdAt, stripped),
            )
        }
    }

    public actual override suspend fun open(rootAgentId: AgentId): KodexAgentSession = lifecycleMutex.withLock {
        val record = withDb {
            database.withConnection { PostgresAgentRecords.requireRoot(it, rootAgentId) }
        }
        openLocked(record)
    }

    public actual override suspend fun openAgent(agentId: AgentId): KodexAgentSession? = lifecycleMutex.withLock {
        val record = withDb {
            database.withConnection { PostgresAgentRecords.get(it, agentId) }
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
            database.withConnection { PostgresAgentRecords.get(it, agentId) }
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
        val record = withDb { database.withConnection { PostgresAgentRecords.get(it, rootAgentId) } } ?: return@withLock
        require(record.parentAgentId == null) { "Agent $rootAgentId is a child agent, not a root Session." }
        residency.closeLocked(rootAgentId)
    }

    public actual override suspend fun closeAllSessions(): Unit = lifecycleMutex.withLock {
        residency.closeAllLocked()
    }

    public actual override suspend fun delete(rootAgentId: AgentId): Unit = lifecycleMutex.withLock {
        val agentIds = withDb {
            database.withConnection { conn ->
                PostgresAgentRecords.requireRoot(conn, rootAgentId)
                PostgresAgentRecords.idsInSession(conn, rootAgentId)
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
                    database.transaction { tx ->
                        PostgresAgentRecords.lockAgent(tx, rootAgentId)
                        val group = checkNotNull(tx.sessionCatalogGroup(rootAgentId))
                        val deletedIds = PostgresAgentRecords.idsInSession(tx, rootAgentId)
                        val onSchedulesDeleted = onDeleteInTransaction(tx, rootAgentId)
                        tx.execute("DELETE FROM agents WHERE agent_id = ?", listOf(rootAgentId.value))
                        signals.add(BackendSignalKeys.SessionGroups)
                        for (id in deletedIds) {
                            signals.add(BackendSignalKeys.agentDeleted(id))
                            signals.add(BackendSignalKeys.agentAwaitDeadline(id))
                        }
                        Triple(tx.recordSessionGroupMutation(group, null), deletedIds, onSchedulesDeleted)
                    }
                }
                onSchedulesDeleted()
                publishGroupsCommitted(groupChanges)
                mutableAwaitDeadlines.value -= deletedIds.toSet()
                mutableEntries.value = database.withConnection { querySessionInventory(it) }
            }
        }
    }

    public actual override suspend fun listUndeliveredAskUserAnswers(limit: Int): List<UndeliveredAskUserAnswer> {
        require(limit >= 0) { "Limit $limit must be non-negative." }
        return withDb {
            if (limit == 0) return@withDb emptyList()
            database.withConnection { conn ->
                val rows = conn.query(
                    """
                    WITH latest_snapshots AS (
                        SELECT DISTINCT ON (agent_id)
                            agent_id,
                            payload_json
                        FROM agent_commits
                        WHERE type = ?
                        ORDER BY agent_id ASC, commit_index DESC
                    ),
                    answered_entries AS (
                        SELECT
                            ls.agent_id,
                            t.ord,
                            (t.elem->>'ask_id')::integer AS ask_id,
                            t.elem::text AS entry_json
                        FROM latest_snapshots AS ls,
                        LATERAL json_array_elements(ls.payload_json::json) WITH ORDINALITY AS t(elem, ord)
                        WHERE t.elem->'answer' IS NOT NULL
                          AND json_typeof(t.elem->'answer') <> 'null'
                    )
                    SELECT ae.agent_id, ae.entry_json
                    FROM answered_entries AS ae
                    WHERE NOT EXISTS (
                        SELECT 1
                        FROM agent_commits AS ev
                        WHERE ev.agent_id = ae.agent_id
                          AND ev.type = ?
                          AND (ev.payload_json::json->>'ask_id')::integer = ae.ask_id
                    )
                    ORDER BY ae.agent_id ASC, ae.ord ASC
                    LIMIT ?
                    """.trimIndent(),
                    listOf(
                        AgentCommitType.AskUserSnapshot.wireName,
                        AgentCommitType.EventAskUser.wireName,
                        limit,
                    ),
                )
                rows.map { row ->
                    val id = AgentId((row[0] as Number).toInt())
                    val entry = OpenAiJsonCodec.decodeFromString(AskUserEntry.serializer(), row[1] as String)
                    UndeliveredAskUserAnswer(agentId = id, entry = entry)
                }
            }
        }
    }

    public actual override suspend fun close(): Unit = closeAndJoin()

    private fun refreshDeadlineLocked(agentId: AgentId) {
        val deadline = try {
            database.withConnection { conn ->
                conn.query(
                    """
                    SELECT commit_index, payload_json
                    FROM agent_commits
                    WHERE agent_id = ? AND type = 'unstable_snapshot'
                    ORDER BY commit_index DESC
                    LIMIT 1
                    """.trimIndent(),
                    listOf(agentId.value),
                ).singleOrNull()?.let { row ->
                    decodeAwaitDeadline(agentId, (row[0] as Number).toInt(), row[1] as String)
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
    onDeleteInTransaction: (tx: PostgresSqlSession, rootAgentId: AgentId) -> () -> Unit,
): PostgresKodexSessionRepository {
    require(sessionTtl.isPositive()) { "sessionTtl must be positive: $sessionTtl" }
    require(environmentId.isNotBlank()) { "environmentId must not be blank." }
    return supervisorChildScope().closeOnFailure(CoroutineScope::cancelAndJoin) { scope ->
        withContext(dispatcher) {
            requireKodexPostgresSchema(database)
            val initialInventory = database.withConnection { readInventory(it) }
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

private fun readInventory(session: PostgresSqlSession): RepositoryInventory = RepositoryInventory(
    entries = querySessionInventory(session),
    deadlines = queryAwaitDeadlines(session),
    groupNonces = session.readSessionGroupNonces(),
)

private const val RootCatalog = """
    SELECT root.agent_id, root.completed, c.name, c.cwd, c.created_at, c.updated_at, c.environment_id
    FROM agents AS root JOIN session_catalog_view AS c ON c.root_agent_id = root.agent_id
    WHERE root.parent_agent_id IS NULL
"""

private fun queryAgentEnvironmentId(session: PostgresSqlSession, agentId: AgentId): String? =
    session.query(
        """
        SELECT scv.environment_id
        FROM agents AS a
        JOIN session_catalog_view AS scv ON scv.root_agent_id = a.root_agent_id
        WHERE a.agent_id = ?
        """.trimIndent(),
        listOf(agentId.value),
    ).singleOrNull()?.get(0) as String?

internal fun rootCatalogQuery(includeArchived: Boolean): String =
    "$RootCatalog " + (if (includeArchived) "" else "AND root.completed = FALSE ") + "ORDER BY root.agent_id ASC"

private fun querySessionInventory(session: PostgresSqlSession): List<AgentId> =
    session.query("SELECT agent_id FROM agents WHERE parent_agent_id IS NULL ORDER BY agent_id ASC")
        .map { AgentId((it[0] as Number).toInt()) }

private fun queryAwaitDeadlines(session: PostgresSqlSession): Map<AgentId, PendingAwaitDeadline> = buildMap {
    var after = -1
    while (true) {
        val rows = session.query(
            """
            SELECT a.agent_id, c.commit_index, c.payload_json
            FROM (SELECT agent_id FROM agents WHERE agent_id > ? ORDER BY agent_id ASC LIMIT 256) AS a
            LEFT JOIN LATERAL (
                SELECT u.commit_index, u.payload_json
                FROM agent_commits AS u
                WHERE u.agent_id = a.agent_id AND u.type = 'unstable_snapshot'
                ORDER BY u.commit_index DESC
                LIMIT 1
            ) AS c ON TRUE
            ORDER BY a.agent_id ASC
            """.trimIndent(),
            listOf(after),
        )
        for (row in rows) {
            val agentId = AgentId((row[0] as Number).toInt())
            val rawIndex = row[1] as Number?
            val payload = row[2] as String?
            if (rawIndex != null && payload != null) {
                decodeAwaitDeadline(agentId, rawIndex.toInt(), payload)?.let { put(agentId, it) }
            }
        }
        if (rows.size < 256) break
        after = (rows.last()[0] as Number).toInt()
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
