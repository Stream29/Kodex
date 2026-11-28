@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.agentsession.inmemory

import io.github.stream29.kodex.agentruntime.contract.AgentRuntime
import io.github.stream29.kodex.agentruntime.contract.PendingAwaitDeadline
import io.github.stream29.kodex.agentruntime.impl.buildMasterAgentRuntime
import io.github.stream29.kodex.agentsession.contract.AgentForkCopy
import io.github.stream29.kodex.agentsession.contract.AgentForkSourceChanged
import io.github.stream29.kodex.agentsession.contract.IndexedAgentStopEvent
import io.github.stream29.kodex.agentsession.contract.KodexAgentDependencies
import io.github.stream29.kodex.agentsession.contract.KodexAgentSession
import io.github.stream29.kodex.agentsession.contract.KodexSessionEntry
import io.github.stream29.kodex.agentsession.contract.KodexSessionRepository
import io.github.stream29.kodex.agentsession.contract.SessionResidencyTable
import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentsession.contract.pendingDeadline
import io.github.stream29.kodex.agentstate.impl.KodexAgentState
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SteerSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.contract.MutableObservableKodexAgentStorage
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

/** Process-local root session repository for tests and transient hosts. */
public actual class InMemoryKodexSessionRepository internal constructor(
    scope: CoroutineScope,
    private val dependencies: KodexAgentDependencies,
    sessionTtl: Duration,
    origin: TimeMark,
    onTurnActiveRenewal: suspend () -> Unit,
    turnRenewalInterval: () -> Duration,
) :
    KodexSessionRepository,
    CoroutineScope by scope {
    private val entriesMutex: Mutex = Mutex()
    private val sessions: MutableMap<AgentId, SessionNode> = linkedMapOf()
    private var nextIdValue: Int = 0
    private val residency = SessionResidencyTable(
        scope = this,
        mutex = entriesMutex,
        sessionTtl = sessionTtl,
        origin = origin,
        onTurnActiveRenewal = onTurnActiveRenewal,
        turnRenewalInterval = turnRenewalInterval,
    )
    private val mutableEntries = MutableStateFlow<List<AgentId>>(emptyList())
    private val mutableAwaitDeadlines = MutableStateFlow<Map<AgentId, PendingAwaitDeadline>>(emptyMap())
    private val mutableStopEvents = MutableSharedFlow<IndexedAgentStopEvent>(
        replay = 0,
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    actual override val entries: StateFlow<List<AgentId>> = mutableEntries.asStateFlow()
    actual override val openSessions: StateFlow<Map<AgentId, KodexAgentSession>> = residency.openSessions
    actual override val pendingAwaitDeadlines: StateFlow<Map<AgentId, PendingAwaitDeadline>> = mutableAwaitDeadlines.asStateFlow()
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
        entries.value
    }

    actual override suspend fun listEntries(
        includeArchived: Boolean,
    ): List<KodexSessionEntry> = entriesMutex.withLock {
        requireOpen()
        entries.value.mapNotNull { rootAgentId ->
            val session = requireSession(rootAgentId)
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
            requireSession(rootAgentId).toEntry(
                owner = residency.activeSessionOrNullLocked(rootAgentId),
                updateArchived = { updated -> updateArchived(rootAgentId, updated) },
            )
        }

    private suspend fun updateArchived(
        rootAgentId: AgentId,
        archived: Boolean,
    ): Unit = entriesMutex.withLock {
        requireOpen()
        requireSession(rootAgentId).archived = archived
    }

    actual override suspend fun create(): AgentId = entriesMutex.withLock {
        requireOpen()
        val rootAgentId = nextAgentId()
        check(sessions.put(rootAgentId, SessionNode(InMemoryKodexAgentStorage.empty(rootAgentId))) == null)
        mutableEntries.value = (entries.value + rootAgentId).sorted()
        rootAgentId
    }

    actual override suspend fun createFork(sourceRootAgentId: AgentId): AgentId = entriesMutex.withLock {
        requireOpen()
        val source = requireSession(sourceRootAgentId).storage
        val rootAgentId = nextAgentId()
        val commits = source.getCommitsIn(0..source.latestIndex())
        sessions[rootAgentId] = SessionNode(forkStorage(rootAgentId, commits))
        mutableEntries.value = (entries.value + rootAgentId).sorted()
        rootAgentId
    }

    actual override suspend fun createAgentFork(
        sourceAgentId: AgentId,
        expectedOwner: KodexAgentSession?,
        untilExclusive: Int?,
    ): AgentForkCopy? = entriesMutex.withLock {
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
        sessions[rootAgentId] = SessionNode(forkStorage(rootAgentId, commits))
        mutableEntries.value = (entries.value + rootAgentId).sorted()
        AgentForkCopy(rootAgentId, settings)
    }

    actual override suspend fun getAgentRecord(agentId: AgentId): StoredAgent? = entriesMutex.withLock {
        requireOpen()
        sessions[agentId]?.let { StoredAgent(agentId, agentId, null, false) }
    }

    actual override suspend fun openAgent(agentId: AgentId): KodexAgentSession? = entriesMutex.withLock {
        requireOpen()
        if (agentId in sessions) openRootLocked(agentId) else null
    }

    actual override suspend fun openForAwaitDeadline(
        agentId: AgentId,
        expected: PendingAwaitDeadline,
    ): KodexAgentSession? = entriesMutex.withLock {
        if (mutableAwaitDeadlines.value[agentId] != expected || agentId !in sessions) return@withLock null
        openRootLocked(agentId)
    }

    actual override suspend fun open(rootAgentId: AgentId): KodexAgentSession = entriesMutex.withLock {
        openRootLocked(rootAgentId)
    }

    private suspend fun openRootLocked(rootAgentId: AgentId): KodexAgentSession {
        requireOpen()
        val root = requireSession(rootAgentId)
        residency.reuseOrCleanupLocked(rootAgentId)?.let { return it }
        val storageScope = CoroutineScope(coroutineContext.minusKey(Job) + SupervisorJob())
        val sessionScope = supervisorChildScope()
        val storage = root.storage.withAccess(
            requireAccess = {
                check(storageScope.isActive && !root.deleted.value) { "AgentSession timeline is closed." }
            },
            onUnstableChanged = { snapshot ->
                val deadline = snapshot?.let { (it.commit as UnstableSnapshot).pendingDeadline(rootAgentId, it.index) }
                mutableAwaitDeadlines.update { if (deadline == null) it - rootAgentId else it + (rootAgentId to deadline) }
            },
        )
        return try {
            val runtime = sessionScope.KodexAgentState(
                client = dependencies.client,
                storage = storage,
                contextSettings = dependencies.contextSettings,
                clock = dependencies.clock,
            ).buildMasterAgentRuntime(dependencies)
            sessionScope.launch(start = CoroutineStart.UNDISPATCHED) {
                runtime.stopEvents.collect { event ->
                    mutableStopEvents.tryEmit(IndexedAgentStopEvent(rootAgentId = rootAgentId, event = event))
                }
            }
            val session = InMemoryKodexAgentSession(
                scope = sessionScope,
                rootAgentId = rootAgentId,
                storage = storage,
                runtime = runtime,
            )
            residency.installLocked(rootAgentId, session, storageScope)
        } catch (failure: Throwable) {
            withContext(NonCancellable) {
                sessionScope.cancelAndJoin()
                storageScope.cancelAndJoin()
            }
            throw failure
        }
    }

    actual override suspend fun closeSession(rootAgentId: AgentId): Unit = entriesMutex.withLock {
        residency.closeLocked(rootAgentId)
    }

    actual override suspend fun closeAllSessions(): Unit = entriesMutex.withLock {
        residency.closeAllLocked()
    }

    actual override suspend fun delete(rootAgentId: AgentId) {
        val handle = entriesMutex.withLock {
            requireOpen()
            val root = requireSession(rootAgentId)
            root.deleted.value = true
            // Wait for writes that already passed the access guard before removing the deadline.
            withContext(NonCancellable) { root.storage.latestIndex() }
            mutableAwaitDeadlines.update { it - rootAgentId }
            sessions.remove(rootAgentId)
            mutableEntries.value = entries.value - rootAgentId
            residency.detachLocked(rootAgentId)
        }
        if (handle != null) {
            withContext(NonCancellable) {
                residency.drainDetached(handle)
            }
        }
    }

    private fun nextAgentId(): AgentId {
        val id = AgentId(nextIdValue)
        nextIdValue += 1
        return id
    }

    private fun requireSession(rootAgentId: AgentId): SessionNode =
        requireNotNull(sessions[rootAgentId]) { "No session exists for root agent $rootAgentId." }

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
): InMemoryKodexSessionRepository {
    require(sessionTtl.isPositive()) { "sessionTtl must be positive: $sessionTtl" }
    return InMemoryKodexSessionRepository(
        scope = supervisorChildScope(),
        dependencies = dependencies,
        sessionTtl = sessionTtl,
        origin = timeSource.markNow(),
        onTurnActiveRenewal = onTurnActiveRenewal,
        turnRenewalInterval = turnRenewalInterval,
    )
}

private class SessionNode(
    val storage: InMemoryKodexAgentStorage,
) {
    val deleted = MutableStateFlow(false)
    var archived: Boolean = false
}

private suspend fun SessionNode.toEntry(
    owner: KodexAgentSession?,
    updateArchived: suspend (Boolean) -> Unit,
): KodexSessionEntry {
    val latest = storage.latestIndex()
    val sessionName = if (latest >= 0) storage.getSettingsAtOrNull(latest)?.name else null
    val createdAt = if (latest >= 0) storage.getCommitExact(0)?.createdAt?.takeIf { it != Instant.DISTANT_PAST } else null
    val lastActivityAt = if (latest >= 0) storage.getCommitAtOrBefore(latest)?.createdAt?.takeIf { it != Instant.DISTANT_PAST } else null
    val agentId = checkNotNull(storage.agentId)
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
