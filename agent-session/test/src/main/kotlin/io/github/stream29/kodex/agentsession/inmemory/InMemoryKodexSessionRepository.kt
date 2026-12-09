package io.github.stream29.kodex.agentsession.inmemory

import io.github.stream29.kodex.agentsession.test.TestDaemonId
import io.github.stream29.kodex.agentsession.test.withTestToolSet

import io.github.stream29.kodex.agentruntime.contract.AgentRuntime
import io.github.stream29.kodex.agentruntime.contract.AgentStopEvent
import io.github.stream29.kodex.agentruntime.contract.PendingAwaitDeadline
import io.github.stream29.kodex.agentruntime.impl.buildMasterAgentRuntime
import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentschedule.contract.ScheduleRepository
import io.github.stream29.kodex.agentsession.contract.AgentForkCacheNonceMismatch
import io.github.stream29.kodex.agentsession.contract.AgentForkCopy
import io.github.stream29.kodex.agentsession.contract.DefaultKodexSessionRenewalInterval
import io.github.stream29.kodex.agentsession.contract.DefaultKodexSessionTtl
import io.github.stream29.kodex.agentsession.contract.AgentForkSourceChanged
import io.github.stream29.kodex.agentsession.contract.IndexedAgentStopEvent
import io.github.stream29.kodex.agentsession.contract.KodexAgentDependencies
import io.github.stream29.kodex.agentsession.contract.KodexAgentSession
import io.github.stream29.kodex.agentsession.contract.KodexSessionEntry
import io.github.stream29.kodex.agentsession.contract.KodexSessionRepository
import io.github.stream29.kodex.agentsession.contract.RunningSubagentsPreventDeletion
import io.github.stream29.kodex.agentsession.contract.SessionResidencyTable
import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.earliestArmedAwait
import io.github.stream29.kodex.agentstate.impl.KodexAgentState
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.contract.MutableObservableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.StorageFrontier
import io.github.stream29.kodex.agentstorage.contract.ext.initialize
import io.github.stream29.kodex.agentstorage.contract.getCommitAtOrBefore
import io.github.stream29.kodex.agentstorage.contract.getCommitExact
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getSettingsAtOrNull
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionRunnerKind
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskSessionStatus
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionEntry
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.time.Duration
import kotlin.time.Instant
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/** Composite `(environmentId, cwd)` key identifying a session group in [InMemoryKodexSessionRepository]. */
public data class InMemorySessionGroupKey(
    public val environmentId: String = TestDaemonId,
    public val cwd: String?,
)

/** Shareable in-memory backing store for [InMemoryKodexSessionRepository] across restarts or peer graphs. */
public class InMemorySessionStore() {
    internal val mutex: Mutex = Mutex()
    internal val agents: MutableMap<AgentId, SessionNode> = linkedMapOf()
    internal var nextIdValue: Int = 0
    internal val entries: MutableStateFlow<List<AgentId>> = MutableStateFlow(emptyList())
    internal val deadlines: MutableStateFlow<Map<AgentId, PendingAwaitDeadline>> = MutableStateFlow(emptyMap())
    internal val turnStore: InMemoryTurnStore = InMemoryTurnStore()
}

/** Process-local root and child session repository for tests and transient hosts. */
public class InMemoryKodexSessionRepository internal constructor(
    scope: CoroutineScope,
    private val dependencies: KodexAgentDependencies,
    sessionTtl: Duration,
    origin: TimeMark,
    onTurnActiveRenewal: suspend () -> Unit,
    turnRenewalInterval: () -> Duration,
    private val store: InMemorySessionStore,
    private val onDelete: suspend (Set<AgentId>) -> Unit,
    private val onStopEvent: suspend (StoredAgent, AgentStopEvent) -> Unit,
    private val onSessionGroupsChanged: suspend (Set<InMemorySessionGroupKey>) -> Unit,
) :
    KodexSessionRepository,
    CoroutineScope by scope {
    private val entriesMutex: Mutex get() = store.mutex
    private val sessions: MutableMap<AgentId, SessionNode> get() = store.agents
    private val effectiveTurnStore: TurnStore get() = dependencies.turnStore ?: store.turnStore
    private val residency = SessionResidencyTable(
        scope = this,
        mutex = entriesMutex,
        sessionTtl = sessionTtl,
        origin = origin,
        onTurnActiveRenewal = onTurnActiveRenewal,
        turnRenewalInterval = turnRenewalInterval,
    )
    private val mutableStopEvents = MutableSharedFlow<IndexedAgentStopEvent>(
        replay = 0,
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    override val turnStore: TurnStore get() = effectiveTurnStore
    override val openSessions: StateFlow<Map<AgentId, KodexAgentSession>> = residency.openSessions
    override val pendingAwaitDeadlines: StateFlow<Map<AgentId, PendingAwaitDeadline>> = store.deadlines.asStateFlow()
    override val stopEvents: Flow<IndexedAgentStopEvent> = mutableStopEvents.asSharedFlow()

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                withContext(NonCancellable) {
                    entriesMutex.withLock {
                        val handles = residency.detachAllLocked()
                        for (handle in handles) {
                            residency.drainDetached(handle)
                        }
                    }
                }
            }
        }
    }

    override suspend fun listEntries(
        includeArchived: Boolean,
    ): List<KodexSessionEntry> = entriesMutex.withLock {
        requireOpen()
        val activeTurnIds = effectiveTurnStore.listActiveAgentIds()
        store.entries.value.mapNotNull { rootAgentId ->
            val session = requireRootSession(rootAgentId)
            if (session.archived && !includeArchived) return@mapNotNull null
            session.toEntry(
                owner = residency.activeSessionOrNullLocked(rootAgentId),
                remoteRunning = rootAgentId in activeTurnIds,
                updateArchived = { updated -> updateArchived(rootAgentId, updated) },
            )
        }
    }

    /** Joins schedules with fixture session metadata without opening agents. */
    public suspend fun listManagedSchedules(
        schedules: ScheduleRepository,
        online: Set<String> = emptySet(),
    ): List<ManagedScheduleEntry> {
        val records = schedules.listAll()
        val catalog = unifiedEntries(schedules, online).associateBy { it.rootAgentId }
        return records.map { record ->
            val entry = ManagedScheduleEntry(record)
            val session = catalog.getValue(entry.rootAgentId)
            entry.copy(
                sessionName = session.name, cwd = session.cwd, environmentId = session.environmentId,
                sessionArchived = session.archived, sessionRunning = session.running,
                sessionHasPendingAsk = session.hasPendingAsk, environmentOnline = session.environmentOnline,
            )
        }
    }

    internal suspend fun unifiedEntries(
        schedules: ScheduleRepository,
        online: Set<String>,
    ): List<UnifiedSessionEntry> {
        val targets = schedules.listAll().mapTo(hashSetOf()) { it.agentId }
        val running = effectiveTurnStore.listActiveAgentIds()
        return entriesMutex.withLock {
            requireOpen()
            store.entries.value.asReversed().map { id ->
                val root = requireRootSession(id)
                val storage = root.storage
                val latest = storage.latestIndex()
                val settings = if (latest >= 0) storage.getSettingsAtOrNull(latest) else null
                val runner = settings?.runner
                val runnerKind = if (runner is AgentRunnerSettings.Acp) SessionRunnerKind.Acp else SessionRunnerKind.Responses
                val clientConfigId = (runner as? AgentRunnerSettings.Acp)?.clientConfigId ?: root.clientConfigId
                val effectiveEnvId = settings?.environmentId?.takeIf(String::isNotBlank) ?: root.environmentId
                val active = id in running || openSessions.value[id]?.runtime?.runningTurn?.value != null
                val ask = (storage.getCommitAtOrBefore(latest, AgentCommitType.AskUserTypes)?.commit as? AskUserSnapshot)
                    ?.entries?.any { it.answer == null } == true
                val wait = (storage.getCommitAtOrBefore(latest, setOf(AgentCommitType.UnstableSnapshot))?.commit as? UnstableSnapshot)
                    ?.events?.any { it is PendingAwait } == true
                UnifiedSessionEntry(
                    rootAgentId = id,
                    runnerKind = runnerKind,
                    name = settings?.name,
                    cwd = settings?.cwd,
                    environmentId = effectiveEnvId,
                    archived = root.archived,
                    hasSchedule = id in targets,
                    running = active,
                    hasPendingAsk = ask,
                    awaitingEvent = wait,
                    taskStatus = when {
                        ask -> TaskSessionStatus.AwaitingReply
                        active -> TaskSessionStatus.Running
                        wait -> TaskSessionStatus.AwaitingEvent
                        else -> TaskSessionStatus.Idle
                    },
                    environmentOnline = effectiveEnvId in online,
                    createdAt = if (latest >= 0) storage.getCommitExact(0)?.createdAt else null,
                    updatedAt = storage.getCommitAtOrBefore(latest)?.createdAt,
                    clientConfigId = clientConfigId,
                )
            }.sortedByDescending { it.updatedAt }
        }
    }

    override suspend fun getEntry(rootAgentId: AgentId): KodexSessionEntry =
        entriesMutex.withLock {
            requireOpen()
            val remoteRunning = effectiveTurnStore.getTurnState(rootAgentId) != null
            requireRootSession(rootAgentId).toEntry(
                owner = residency.activeSessionOrNullLocked(rootAgentId),
                remoteRunning = remoteRunning,
                updateArchived = { updated -> updateArchived(rootAgentId, updated) },
            )
        }

    private suspend fun updateArchived(
        rootAgentId: AgentId,
        archived: Boolean,
    ) {
        val changedGroup = entriesMutex.withLock {
            requireOpen()
            val node = requireRootSession(rootAgentId)
            if (node.archived == archived) return@withLock null
            node.archived = archived
            node.completed = archived
            InMemorySessionGroupKey(node.environmentId, node.currentCwdOrNull())
        }
        if (changedGroup != null) {
            onSessionGroupsChanged(setOf(changedGroup))
        }
    }

    override suspend fun create(): AgentId = create(environmentId = null, clientConfigId = null)

    override suspend fun create(environmentId: String?, clientConfigId: String?): AgentId {
        val resolvedEnvId = environmentId?.trim()?.takeIf(String::isNotEmpty) ?: TestDaemonId
        val rootAgentId = entriesMutex.withLock {
            requireOpen()
            val id = nextAgentId()
            val node = SessionNode(id, id, null, InMemoryKodexAgentStorage.empty(id)).also {
                it.environmentId = resolvedEnvId
                it.clientConfigId = clientConfigId
            }
            check(sessions.put(id, node) == null)
            store.entries.value = (store.entries.value + id).sorted()
            id
        }
        onSessionGroupsChanged(setOf(InMemorySessionGroupKey(resolvedEnvId, null)))
        return rootAgentId
    }

    override suspend fun getSessionEnvironmentId(agentId: AgentId): String? = entriesMutex.withLock {
        requireOpen()
        val node = sessions[agentId] ?: return@withLock null
        sessions[node.rootAgentId]?.environmentId
    }

    override suspend fun isManuallyRenamed(rootAgentId: AgentId): Boolean = entriesMutex.withLock {
        requireOpen()
        sessions[rootAgentId]?.takeIf { it.parentAgentId == null }?.manuallyRenamed == true
    }

    override suspend fun markManuallyRenamed(rootAgentId: AgentId): Unit = entriesMutex.withLock {
        requireOpen()
        sessions[rootAgentId]?.takeIf { it.parentAgentId == null }?.manuallyRenamed = true
    }

    override suspend fun createAgentFork(
        sourceAgentId: AgentId,
        expectedOwner: KodexAgentSession?,
        untilExclusive: Int?,
        expectedCacheNonce: Long?,
    ): AgentForkCopy? {
        var forkedGroupKey: InMemorySessionGroupKey? = null
        val result = entriesMutex.withLock {
            requireOpen()
            val source = sessions[sourceAgentId]?.storage ?: return@withLock null
            if (expectedCacheNonce != null && source.cacheNonce() != expectedCacheNonce) {
                throw AgentForkCacheNonceMismatch()
            }
            val activeOwner = residency.activeSessionOrNullLocked(sourceAgentId)
            if (activeOwner !== expectedOwner) throw AgentForkSourceChanged()
            val remoteRunning = effectiveTurnStore.getTurnState(sourceAgentId) != null
            require(activeOwner?.runtime?.runningTurn?.value == null && !remoteRunning) { "Cannot fork a running Agent." }
            val latest = source.latestIndex()
            require(latest >= 0 && source.getSettingsAtOrNull(0) != null) { "Cannot fork an uninitialized Agent." }
            require(untilExclusive == null || untilExclusive > 0 && untilExclusive - 1 <= latest) { "Invalid fork boundary." }
            val last = untilExclusive?.minus(1) ?: latest
            val settings = checkNotNull(source.getSettingsAtOrNull(last))
            val point = source.getCommitAtOrBefore(last, setOf(AgentCommitType.CompactionReplay))
            val from = point?.index ?: 0
            val commits = buildList {
                if (from > 0) addAll(source.getCommitsIn(0..0))
                addAll(source.getCommitsIn(from..last))
                if (from > 0 && point != null) {
                    for (type in listOf(AgentCommitType.SettingsSnapshot, AgentCommitType.AskUserSnapshot, AgentCommitType.UnstableSnapshot)) {
                        if (none { it.index == from && it.commit.commitType == type }) {
                            source.getCommitAtOrBefore(from - 1, setOf(type))
                                ?.let { add(it.copy(index = from, createdAt = point.createdAt)) }
                        }
                    }
                }
            }
            val rootAgentId = nextAgentId()
            val sourceRootEnv = checkNotNull(sessions[sourceAgentId]?.let { sessions[it.rootAgentId]?.environmentId })
            sessions[rootAgentId] = SessionNode(rootAgentId, rootAgentId, null, forkStorage(rootAgentId, commits)).also {
                it.environmentId = sourceRootEnv
            }
            store.entries.value = (store.entries.value + rootAgentId).sorted()
            forkedGroupKey = InMemorySessionGroupKey(sourceRootEnv, settings.cwd)
            AgentForkCopy(rootAgentId, settings)
        }
        forkedGroupKey?.let { onSessionGroupsChanged(setOf(it)) }
        return result
    }

    override suspend fun getAgentRecord(agentId: AgentId): StoredAgent? = entriesMutex.withLock {
        requireOpen()
        sessions[agentId]?.toStoredAgent()
    }

    override suspend fun openAgent(agentId: AgentId): KodexAgentSession? = entriesMutex.withLock {
        requireOpen()
        if (agentId in sessions) openAgentLocked(agentId) else null
    }

    override suspend fun openForAwaitDeadline(
        agentId: AgentId,
        expected: PendingAwaitDeadline,
    ): KodexAgentSession? = entriesMutex.withLock {
        if (store.deadlines.value[agentId] != expected || agentId !in sessions) return@withLock null
        openAgentLocked(agentId)
    }

    override suspend fun open(rootAgentId: AgentId): KodexAgentSession = entriesMutex.withLock {
        requireOpen()
        requireRootSession(rootAgentId)
        openAgentLocked(rootAgentId)
    }

    private suspend fun openAgentLocked(agentId: AgentId): KodexAgentSession {
        requireOpen()
        val node = requireNotNull(sessions[agentId]) { "No agent exists for $agentId." }
        residency.reuseOrCleanupLocked(agentId)?.let { return it }
        val storageScope = CoroutineScope(coroutineContext.minusKey(Job) + SupervisorJob())
        val sessionScope = supervisorChildScope()
        val guarded = node.storage.withAccess(
            requireAccess = {
                check(storageScope.isActive && !node.deleted.value) { "AgentSession timeline is closed." }
            },
            onUnstableChanged = { snapshot ->
                val deadline = snapshot?.let { snap ->
                    (snap.commit as UnstableSnapshot).earliestArmedAwait(agentId)?.let { pending ->
                        PendingAwaitDeadline(snap.index, pending.callId, checkNotNull(pending.timeoutAt))
                    }
                }
                store.deadlines.update { if (deadline == null) it - agentId else it + (agentId to deadline) }
            },
        )
        val storage: MutableObservableKodexAgentStorage = if (node.parentAgentId == null) {
            RootObservingStorage(guarded, { node.environmentId }, onSessionGroupsChanged)
        } else {
            guarded
        }
        val boundEnvironmentId = sessions[node.rootAgentId]?.environmentId
            ?.trim()
            ?.takeIf(String::isNotEmpty)
            ?: throw IllegalStateException("Missing environment binding for agent $agentId (root ${node.rootAgentId}).")
        return try {
            val effectiveTurnStore: TurnStore = dependencies.turnStore ?: store.turnStore
            val runtime = sessionScope.KodexAgentState(
                client = dependencies.client,
                storage = storage,
                contextSettings = dependencies.contextSettings,
                clock = dependencies.clock,
                turnStore = effectiveTurnStore,
                remoteContextProvider = dependencies.remoteContextProvider?.let { provider ->
                    { id, cwd, sources -> provider(id, boundEnvironmentId, cwd, sources) }
                },
                additionalToolSpecs = dependencies.additionalToolSpecs,
                registeredEnvironmentNames = dependencies.registeredEnvironmentNames,
                providerResolver = dependencies.providerResolver,
            ).buildMasterAgentRuntime(
                dependencies = dependencies.withTestToolSet(),
                turnStore = effectiveTurnStore,
                environmentId = boundEnvironmentId,
            )
            sessionScope.launch(start = CoroutineStart.UNDISPATCHED) {
                runtime.stopEvents.collect { event ->
                    mutableStopEvents.tryEmit(
                        IndexedAgentStopEvent(
                            rootAgentId = node.rootAgentId,
                            event = event,
                            agentId = agentId,
                        ),
                    )
                    onStopEvent(node.toStoredAgent(), event)
                }
            }
            val session = InMemoryKodexAgentSession(
                scope = sessionScope,
                rootAgentId = node.rootAgentId,
                storage = storage,
                runtime = runtime,
            )
            residency.installLocked(agentId, session, storageScope)
        } catch (failure: Throwable) {
            withContext(NonCancellable) {
                sessionScope.cancelAndJoin()
                storageScope.cancelAndJoin()
            }
            throw failure
        }
    }

    override suspend fun closeSession(rootAgentId: AgentId): Unit = entriesMutex.withLock {
        val node = sessions[rootAgentId] ?: return@withLock
        require(node.parentAgentId == null) { "Agent $rootAgentId is a child agent, not a root Session." }
        residency.closeLocked(rootAgentId)
    }

    override suspend fun closeAllSessions(): Unit = entriesMutex.withLock {
        residency.closeAllLocked()
    }

    override suspend fun delete(rootAgentId: AgentId) {
        val (deletedIds, handles, oldGroup) = entriesMutex.withLock {
            requireOpen()
            val root = requireRootSession(rootAgentId)
            val family = sessions.values.filter { it.rootAgentId == rootAgentId }
            val familyIds = family.map { it.agentId }.toSet()
            val activeTurnIds = effectiveTurnStore.listActiveAgentIds()
            if (familyIds.any { id ->
                    id != rootAgentId &&
                        (residency.activeSessionOrNullLocked(id)?.runtime?.runningTurn?.value != null || id in activeTurnIds)
                }
            ) {
                throw RunningSubagentsPreventDeletion()
            }
            if (rootAgentId in activeTurnIds) {
                runCatching { effectiveTurnStore.signalCancel(rootAgentId) }
            }
            val group = InMemorySessionGroupKey(root.environmentId, root.currentCwdOrNull())
            for (member in family) {
                member.deleted.value = true
                // Wait for writes that already passed the access guard before removing the deadline.
                withContext(NonCancellable) { member.storage.latestIndex() }
            }
            store.deadlines.update { it - familyIds }
            for (id in familyIds) {
                sessions.remove(id)
            }
            store.entries.value = store.entries.value - rootAgentId
            val detached = familyIds.mapNotNull { residency.detachLocked(it) }
            Triple(familyIds, detached, group)
        }
        withContext(NonCancellable) {
            for (handle in handles) {
                residency.drainDetached(handle)
            }
            onDelete(deletedIds)
        }
        onSessionGroupsChanged(setOf(oldGroup))
    }

    public suspend fun createChild(
        parentAgentId: AgentId,
        expectedOwner: KodexAgentSession? = null,
    ): StoredAgent = entriesMutex.withLock {
        requireOpen()
        val parent = requireNotNull(sessions[parentAgentId]) { "No parent agent exists for $parentAgentId." }
        if (expectedOwner != null) {
            val active = residency.activeSessionOrNullLocked(parentAgentId)
            check(active === expectedOwner) { "Parent agent $parentAgentId is not active." }
        }
        val childId = nextAgentId()
        val child = SessionNode(
            agentId = childId,
            rootAgentId = parent.rootAgentId,
            parentAgentId = parentAgentId,
            storage = InMemoryKodexAgentStorage.empty(childId),
        )
        check(sessions.put(childId, child) == null)
        child.toStoredAgent()
    }

    public suspend fun discardUninitializedChild(agentId: AgentId): Boolean {
        val handle = entriesMutex.withLock {
            requireOpen()
            val node = sessions[agentId] ?: return@withLock null to false
            if (node.parentAgentId == null) return@withLock null to false
            if (node.storage.latestIndex() >= 0) return@withLock null to false
            node.deleted.value = true
            store.deadlines.update { it - agentId }
            sessions.remove(agentId)
            residency.detachLocked(agentId) to true
        }
        if (handle.first != null) {
            withContext(NonCancellable) { residency.drainDetached(handle.first!!) }
        }
        return handle.second
    }

    public suspend fun markChildCompleted(agentId: AgentId): AgentId? = entriesMutex.withLock {
        requireOpen()
        val node = sessions[agentId] ?: return@withLock null
        val parentId = node.parentAgentId ?: return@withLock null
        if (node.completed) return@withLock null
        node.completed = true
        parentId
    }

    public suspend fun storageOrNull(agentId: AgentId): InMemoryKodexAgentStorage? = entriesMutex.withLock {
        requireOpen()
        sessions[agentId]?.storage
    }

    public suspend fun seedAgent(
        agentId: AgentId,
        rootAgentId: AgentId = agentId,
        parentAgentId: AgentId? = null,
        initialSettings: KodexAgentSettings? = null,
    ): StoredAgent {
        val (stored, cwd) = entriesMutex.withLock {
            requireOpen()
            if (store.nextIdValue <= agentId.value) {
                store.nextIdValue = agentId.value + 1
            }
            val storage = InMemoryKodexAgentStorage.empty(agentId)
            if (initialSettings != null) {
                storage.initialize(initialSettings)
            }
            val node = SessionNode(agentId, rootAgentId, parentAgentId, storage)
            check(sessions.put(agentId, node) == null) { "Agent $agentId already exists." }
            if (parentAgentId == null) {
                store.entries.value = (store.entries.value + agentId).sorted()
            }
            node.toStoredAgent() to initialSettings?.cwd
        }
        if (parentAgentId == null) {
            onSessionGroupsChanged(setOf(InMemorySessionGroupKey(TestDaemonId, cwd)))
        }
        return stored
    }

    private fun nextAgentId(): AgentId {
        val id = AgentId(store.nextIdValue)
        store.nextIdValue += 1
        return id
    }

    private fun requireRootSession(rootAgentId: AgentId): SessionNode {
        val node = requireNotNull(sessions[rootAgentId]) { "No session exists for root agent $rootAgentId." }
        require(node.parentAgentId == null) { "Agent $rootAgentId is a child agent, not a root Session." }
        return node
    }

    private fun requireOpen() {
        check(coroutineContext[Job]?.isActive == true) { "Session repository is closed." }
    }

    private fun forkStorage(
        agentId: AgentId,
        commits: List<IndexedAgentCommit>,
    ): InMemoryKodexAgentStorage {
        val filtered = commits.mapNotNull { row ->
            val commit = when (val original = row.commit) {
                is UnstableSnapshot -> UnstableSnapshot(original.events.map {
                    if (it is PendingAwait) it.copy(armedForAgentId = null) else it
                })
                else -> original.takeUnless { it.commitType == AgentCommitType.EventSubagentCreated }
            }
            commit?.let { row.copy(commit = it) }
        }
        return InMemoryKodexAgentStorage.importCommits(agentId, filtered)
    }
}

private class RootObservingStorage(
    private val delegate: MutableObservableKodexAgentStorage,
    private val environmentIdProvider: () -> String,
    private val onSessionGroupsChanged: suspend (Set<InMemorySessionGroupKey>) -> Unit,
) : MutableObservableKodexAgentStorage by delegate {
    private suspend fun currentCwd(): String? {
        val latest = delegate.latestIndex()
        return if (latest >= 0) delegate.getSettingsAtOrNull(latest)?.cwd else null
    }

    private fun groupKey(cwd: String?): InMemorySessionGroupKey =
        InMemorySessionGroupKey(environmentId = environmentIdProvider(), cwd = cwd)

    private suspend fun notifyIfGroupChanged(
        commits: List<AgentCommit>,
        beforeCwd: String?,
    ) {
        val afterCwd = currentCwd()
        if (commits.isNotEmpty() || beforeCwd != afterCwd) {
            onSessionGroupsChanged(setOf(groupKey(beforeCwd), groupKey(afterCwd)))
        }
    }

    override suspend fun commit(commits: List<AgentCommit>): Int {
        val beforeCwd = currentCwd()
        val index = delegate.commit(commits)
        notifyIfGroupChanged(commits, beforeCwd)
        return index
    }

    override suspend fun commit(commits: List<AgentCommit>, timestamp: Instant): Int {
        val beforeCwd = currentCwd()
        val index = delegate.commit(commits, timestamp)
        notifyIfGroupChanged(commits, beforeCwd)
        return index
    }

    override suspend fun commitIfAt(expected: StorageFrontier, commits: List<AgentCommit>): Int {
        val beforeCwd = currentCwd()
        val index = delegate.commitIfAt(expected, commits)
        notifyIfGroupChanged(commits, beforeCwd)
        return index
    }

    override suspend fun commitIfAt(expected: StorageFrontier, commits: List<AgentCommit>, timestamp: Instant): Int {
        val beforeCwd = currentCwd()
        val index = delegate.commitIfAt(expected, commits, timestamp)
        notifyIfGroupChanged(commits, beforeCwd)
        return index
    }

    override suspend fun revert(untilExclusive: Int) {
        val beforeCwd = currentCwd()
        delegate.revert(untilExclusive)
        val afterCwd = currentCwd()
        onSessionGroupsChanged(setOf(groupKey(beforeCwd), groupKey(afterCwd)))
    }

    override suspend fun revertIfAt(expectedEpoch: Long, untilExclusive: Int): Long {
        val beforeCwd = currentCwd()
        val nextEpoch = delegate.revertIfAt(expectedEpoch, untilExclusive)
        val afterCwd = currentCwd()
        onSessionGroupsChanged(setOf(groupKey(beforeCwd), groupKey(afterCwd)))
        return nextEpoch
    }
}

private class InMemoryKodexAgentSession(
    scope: CoroutineScope,
    override val rootAgentId: AgentId,
    override val storage: MutableObservableKodexAgentStorage,
    override val runtime: AgentRuntime,
) : KodexAgentSession, CoroutineScope by scope

/** Creates an in-memory session repository owned by this scope. */
public fun CoroutineScope.InMemoryKodexSessionRepository(
    dependencies: KodexAgentDependencies,
    sessionTtl: Duration = DefaultKodexSessionTtl,
    timeSource: TimeSource = TimeSource.Monotonic,
    onTurnActiveRenewal: suspend () -> Unit = {},
    turnRenewalInterval: () -> Duration = { DefaultKodexSessionRenewalInterval },
    store: InMemorySessionStore = InMemorySessionStore(),
    onDelete: suspend (Set<AgentId>) -> Unit = {},
    onStopEvent: suspend (StoredAgent, AgentStopEvent) -> Unit = { _, _ -> },
    onSessionGroupsChanged: suspend (Set<InMemorySessionGroupKey>) -> Unit = {},
): InMemoryKodexSessionRepository {
    require(sessionTtl.isPositive()) { "sessionTtl must be positive: $sessionTtl" }
    return InMemoryKodexSessionRepository(
        scope = supervisorChildScope(),
        dependencies = dependencies,
        sessionTtl = sessionTtl,
        origin = timeSource.markNow(),
        onTurnActiveRenewal = onTurnActiveRenewal,
        turnRenewalInterval = turnRenewalInterval,
        store = store,
        onDelete = onDelete,
        onStopEvent = onStopEvent,
        onSessionGroupsChanged = onSessionGroupsChanged,
    )
}

internal class SessionNode(
    val agentId: AgentId,
    val rootAgentId: AgentId,
    val parentAgentId: AgentId?,
    val storage: InMemoryKodexAgentStorage,
) {
    val deleted = MutableStateFlow(false)
    var archived: Boolean = false
    var manuallyRenamed: Boolean = false
    var completed: Boolean = false
    var environmentId: String = TestDaemonId
    var clientConfigId: String? = null

    fun toStoredAgent(): StoredAgent = StoredAgent(agentId, rootAgentId, parentAgentId, completed)

    suspend fun currentCwdOrNull(): String? {
        val latest = storage.latestIndex()
        return if (latest >= 0) storage.getSettingsAtOrNull(latest)?.cwd else null
    }
}

private suspend fun SessionNode.toEntry(
    owner: KodexAgentSession?,
    remoteRunning: Boolean,
    updateArchived: suspend (Boolean) -> Unit,
): KodexSessionEntry {
    val latest = storage.latestIndex()
    val sessionName = if (latest >= 0) storage.getSettingsAtOrNull(latest)?.name else null
    val createdAt = if (latest >= 0) storage.getCommitExact(0)?.createdAt?.takeIf { it != Instant.DISTANT_PAST } else null
    val lastActivityAt = if (latest >= 0) storage.getCommitAtOrBefore(latest)?.createdAt?.takeIf { it != Instant.DISTANT_PAST } else null
    return object : KodexSessionEntry {
        override val rootAgentId: AgentId = agentId
        override val name: String? = sessionName
        override val createdAt: Instant? = createdAt
        override val lastActivityAt: Instant? = lastActivityAt
        override val archived: Boolean = this@toEntry.archived
        override val isActive: Boolean = owner != null
        override val running: Boolean = (owner?.runtime?.runningTurn?.value != null) || remoteRunning
        override val environmentId: String? = this@toEntry.environmentId
        override val runnerKind: String = if (this@toEntry.clientConfigId != null) "acp" else "responses"
        override val clientConfigId: String? = this@toEntry.clientConfigId
        override suspend fun archive(): Unit = updateArchived(true)
        override suspend fun unarchive(): Unit = updateArchived(false)
    }
}
