@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.agentsession.inmemory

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
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SteerSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.contract.MutableObservableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.ext.initialize
import io.github.stream29.kodex.agentstorage.contract.getCommitAtOrBefore
import io.github.stream29.kodex.agentstorage.contract.getCommitExact
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getSettingsAtOrNull
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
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

/** Shareable in-memory backing store for [InMemoryKodexSessionRepository] across restarts or peer graphs. */
public actual class InMemorySessionStore public actual constructor() {
    internal val mutex: Mutex = Mutex()
    internal val agents: MutableMap<AgentId, SessionNode> = linkedMapOf()
    internal var nextIdValue: Int = 0
    internal val entries: MutableStateFlow<List<AgentId>> = MutableStateFlow(emptyList())
    internal val deadlines: MutableStateFlow<Map<AgentId, PendingAwaitDeadline>> = MutableStateFlow(emptyMap())
}

/** Process-local root and child session repository for tests and transient hosts. */
public actual class InMemoryKodexSessionRepository internal constructor(
    scope: CoroutineScope,
    private val dependencies: KodexAgentDependencies,
    sessionTtl: Duration,
    origin: TimeMark,
    onTurnActiveRenewal: suspend () -> Unit,
    turnRenewalInterval: () -> Duration,
    private val store: InMemorySessionStore,
    private val onDelete: suspend (Set<AgentId>) -> Unit,
    private val onStopEvent: suspend (StoredAgent, AgentStopEvent) -> Unit,
    private val onSessionGroupsChanged: suspend (Set<String?>) -> Unit,
) :
    KodexSessionRepository,
    CoroutineScope by scope {
    private val entriesMutex: Mutex get() = store.mutex
    private val sessions: MutableMap<AgentId, SessionNode> get() = store.agents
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

    actual override val entries: StateFlow<List<AgentId>> = store.entries.asStateFlow()
    actual override val openSessions: StateFlow<Map<AgentId, KodexAgentSession>> = residency.openSessions
    actual override val pendingAwaitDeadlines: StateFlow<Map<AgentId, PendingAwaitDeadline>> = store.deadlines.asStateFlow()
    actual override val stopEvents: Flow<IndexedAgentStopEvent> = mutableStopEvents.asSharedFlow()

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

    actual override suspend fun list(): List<AgentId> = entriesMutex.withLock {
        requireOpen()
        store.entries.value
    }

    actual override suspend fun listEntries(
        includeArchived: Boolean,
    ): List<KodexSessionEntry> = entriesMutex.withLock {
        requireOpen()
        store.entries.value.mapNotNull { rootAgentId ->
            val session = requireRootSession(rootAgentId)
            if (session.archived && !includeArchived) return@mapNotNull null
            session.toEntry(
                owner = residency.activeSessionOrNullLocked(rootAgentId),
                updateArchived = { updated -> updateArchived(rootAgentId, updated) },
            )
        }
    }

    actual override suspend fun getEntry(rootAgentId: AgentId): KodexSessionEntry =
        entriesMutex.withLock {
            requireOpen()
            requireRootSession(rootAgentId).toEntry(
                owner = residency.activeSessionOrNullLocked(rootAgentId),
                updateArchived = { updated -> updateArchived(rootAgentId, updated) },
            )
        }

    private suspend fun updateArchived(
        rootAgentId: AgentId,
        archived: Boolean,
    ) {
        val changedCwd = entriesMutex.withLock {
            requireOpen()
            val node = requireRootSession(rootAgentId)
            if (node.archived == archived) return@withLock null to false
            node.archived = archived
            node.completed = archived
            node.currentCwdOrNull() to true
        }
        if (changedCwd.second) {
            onSessionGroupsChanged(setOf(changedCwd.first))
        }
    }

    actual override suspend fun create(): AgentId {
        val rootAgentId = entriesMutex.withLock {
            requireOpen()
            val id = nextAgentId()
            check(sessions.put(id, SessionNode(id, id, null, InMemoryKodexAgentStorage.empty(id))) == null)
            store.entries.value = (store.entries.value + id).sorted()
            id
        }
        onSessionGroupsChanged(setOf(null))
        return rootAgentId
    }

    actual override suspend fun createFork(sourceRootAgentId: AgentId): AgentId {
        val (rootAgentId, cwd) = entriesMutex.withLock {
            requireOpen()
            val source = requireRootSession(sourceRootAgentId).storage
            val id = nextAgentId()
            val commits = source.getCommitsIn(0..source.latestIndex())
            val forked = forkStorage(id, commits)
            sessions[id] = SessionNode(id, id, null, forked)
            store.entries.value = (store.entries.value + id).sorted()
            val latest = forked.latestIndex()
            val cwd = if (latest >= 0) forked.getSettingsAtOrNull(latest)?.cwd?.toString() else null
            id to cwd
        }
        onSessionGroupsChanged(setOf(cwd))
        return rootAgentId
    }

    actual override suspend fun createAgentFork(
        sourceAgentId: AgentId,
        expectedOwner: KodexAgentSession?,
        untilExclusive: Int?,
    ): AgentForkCopy? {
        val result = entriesMutex.withLock {
            requireOpen()
            val source = sessions[sourceAgentId]?.storage ?: return@withLock null
            val activeOwner = residency.activeSessionOrNullLocked(sourceAgentId)
            if (activeOwner !== expectedOwner) throw AgentForkSourceChanged()
            require(activeOwner?.runtime?.runningTurn?.value == null) { "Cannot fork a running Agent." }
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
            sessions[rootAgentId] = SessionNode(rootAgentId, rootAgentId, null, forkStorage(rootAgentId, commits))
            store.entries.value = (store.entries.value + rootAgentId).sorted()
            AgentForkCopy(rootAgentId, settings)
        }
        if (result != null) {
            onSessionGroupsChanged(setOf(result.boundarySettings.cwd.toString()))
        }
        return result
    }

    actual override suspend fun getAgentRecord(agentId: AgentId): StoredAgent? = entriesMutex.withLock {
        requireOpen()
        sessions[agentId]?.toStoredAgent()
    }

    actual override suspend fun openAgent(agentId: AgentId): KodexAgentSession? = entriesMutex.withLock {
        requireOpen()
        if (agentId in sessions) openAgentLocked(agentId) else null
    }

    actual override suspend fun openForAwaitDeadline(
        agentId: AgentId,
        expected: PendingAwaitDeadline,
    ): KodexAgentSession? = entriesMutex.withLock {
        if (store.deadlines.value[agentId] != expected || agentId !in sessions) return@withLock null
        openAgentLocked(agentId)
    }

    actual override suspend fun open(rootAgentId: AgentId): KodexAgentSession = entriesMutex.withLock {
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
                val deadline = snapshot?.let { (it.commit as UnstableSnapshot).pendingDeadline(agentId, it.index) }
                store.deadlines.update { if (deadline == null) it - agentId else it + (agentId to deadline) }
            },
        )
        val storage: MutableObservableKodexAgentStorage = if (node.parentAgentId == null) {
            RootObservingStorage(guarded, onSessionGroupsChanged)
        } else {
            guarded
        }
        return try {
            val runtime = sessionScope.KodexAgentState(
                client = dependencies.client,
                storage = storage,
                contextSettings = dependencies.contextSettings,
                clock = dependencies.clock,
            ).buildMasterAgentRuntime(dependencies)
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

    actual override suspend fun closeSession(rootAgentId: AgentId): Unit = entriesMutex.withLock {
        val node = sessions[rootAgentId] ?: return@withLock
        require(node.parentAgentId == null) { "Agent $rootAgentId is a child agent, not a root Session." }
        residency.closeLocked(rootAgentId)
    }

    actual override suspend fun closeAllSessions(): Unit = entriesMutex.withLock {
        residency.closeAllLocked()
    }

    actual override suspend fun delete(rootAgentId: AgentId) {
        val (deletedIds, handles, oldCwd) = entriesMutex.withLock {
            requireOpen()
            val root = requireRootSession(rootAgentId)
            val family = sessions.values.filter { it.rootAgentId == rootAgentId }
            val familyIds = family.map { it.agentId }.toSet()
            if (familyIds.any { id -> id != rootAgentId && residency.activeSessionOrNullLocked(id)?.runtime?.runningTurn?.value != null }) {
                throw RunningSubagentsPreventDeletion()
            }
            val cwd = root.currentCwdOrNull()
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
            Triple(familyIds, detached, cwd)
        }
        withContext(NonCancellable) {
            for (handle in handles) {
                residency.drainDetached(handle)
            }
            onDelete(deletedIds)
        }
        onSessionGroupsChanged(setOf(oldCwd))
    }

    public actual suspend fun createChild(
        parentAgentId: AgentId,
        expectedOwner: KodexAgentSession?,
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

    public actual suspend fun discardUninitializedChild(agentId: AgentId): Boolean {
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

    public actual suspend fun markChildCompleted(agentId: AgentId): AgentId? = entriesMutex.withLock {
        requireOpen()
        val node = sessions[agentId] ?: return@withLock null
        val parentId = node.parentAgentId ?: return@withLock null
        if (node.completed) return@withLock null
        node.completed = true
        parentId
    }

    public actual suspend fun storageOrNull(agentId: AgentId): InMemoryKodexAgentStorage? = entriesMutex.withLock {
        requireOpen()
        sessions[agentId]?.storage
    }

    public actual suspend fun seedAgent(
        agentId: AgentId,
        rootAgentId: AgentId,
        parentAgentId: AgentId?,
        initialSettings: KodexAgentSettings?,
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
            node.toStoredAgent() to initialSettings?.cwd?.toString()
        }
        if (parentAgentId == null) {
            onSessionGroupsChanged(setOf(cwd))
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
                is SteerSnapshot -> SteerSnapshot(emptyList())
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
    private val onSessionGroupsChanged: suspend (Set<String?>) -> Unit,
) : MutableObservableKodexAgentStorage by delegate {
    private suspend fun currentCwd(): String? {
        val latest = delegate.latestIndex()
        return if (latest >= 0) delegate.getSettingsAtOrNull(latest)?.cwd?.toString() else null
    }

    override suspend fun commit(commits: List<AgentCommit>): Int {
        val beforeCwd = currentCwd()
        val index = delegate.commit(commits)
        val afterCwd = currentCwd()
        if (commits.any { it.commitType == AgentCommitType.SettingsSnapshot || it.commitType in AgentCommitType.IndexTypes } || beforeCwd != afterCwd) {
            onSessionGroupsChanged(setOf(beforeCwd, afterCwd))
        }
        return index
    }

    override suspend fun commit(commits: List<AgentCommit>, timestamp: Instant): Int {
        val beforeCwd = currentCwd()
        val index = delegate.commit(commits, timestamp)
        val afterCwd = currentCwd()
        if (commits.any { it.commitType == AgentCommitType.SettingsSnapshot || it.commitType in AgentCommitType.IndexTypes } || beforeCwd != afterCwd) {
            onSessionGroupsChanged(setOf(beforeCwd, afterCwd))
        }
        return index
    }

    override suspend fun revert(untilExclusive: Int) {
        val beforeCwd = currentCwd()
        delegate.revert(untilExclusive)
        val afterCwd = currentCwd()
        onSessionGroupsChanged(setOf(beforeCwd, afterCwd))
    }
}

private class InMemoryKodexAgentSession(
    scope: CoroutineScope,
    override val rootAgentId: AgentId,
    override val storage: MutableObservableKodexAgentStorage,
    override val runtime: AgentRuntime,
) : KodexAgentSession, CoroutineScope by scope

/** Creates an in-memory session repository owned by this scope. */
public actual fun CoroutineScope.InMemoryKodexSessionRepository(
    dependencies: KodexAgentDependencies,
    sessionTtl: Duration,
    timeSource: TimeSource,
    onTurnActiveRenewal: suspend () -> Unit,
    turnRenewalInterval: () -> Duration,
    store: InMemorySessionStore,
    onDelete: suspend (Set<AgentId>) -> Unit,
    onStopEvent: suspend (StoredAgent, AgentStopEvent) -> Unit,
    onSessionGroupsChanged: suspend (Set<String?>) -> Unit,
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
    var completed: Boolean = false

    fun toStoredAgent(): StoredAgent = StoredAgent(agentId, rootAgentId, parentAgentId, completed)

    suspend fun currentCwdOrNull(): String? {
        val latest = storage.latestIndex()
        return if (latest >= 0) storage.getSettingsAtOrNull(latest)?.cwd?.toString() else null
    }
}

private suspend fun SessionNode.toEntry(
    owner: KodexAgentSession?,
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
        override val running: Boolean = owner?.runtime?.runningTurn?.value != null
        override suspend fun archive(): Unit = updateArchived(true)
        override suspend fun unarchive(): Unit = updateArchived(false)
    }
}
