package io.github.stream29.kodex.agentsession.postgres

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agenteventbus.AskUserAnswerTransaction
import io.github.stream29.kodex.agentruntime.composition.buildMasterAgentRuntime
import io.github.stream29.kodex.agentsession.contract.KodexAgentDependencies
import io.github.stream29.kodex.agentruntime.contract.AgentRuntime
import io.github.stream29.kodex.agentsession.contract.AgentForkCopy
import io.github.stream29.kodex.agentsession.contract.AgentNeighborhood
import io.github.stream29.kodex.agentsession.contract.AgentCompletionResult
import io.github.stream29.kodex.agentsession.contract.InteractiveControlAdmissionResult
import io.github.stream29.kodex.agentsession.contract.KodexAgentSession
import io.github.stream29.kodex.agentsession.contract.KodexSessionEntry
import io.github.stream29.kodex.agentsession.contract.KodexSessionRepository
import io.github.stream29.kodex.agentsession.contract.RunningSubagentsPreventDeletion
import io.github.stream29.kodex.agentsession.contract.SessionArchiveResult
import io.github.stream29.kodex.agentsession.contract.SessionResidencyTable
import io.github.stream29.kodex.agentsession.contract.SessionCatalogNotifier
import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.acquireSessionTreeExclusiveLock
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.createChild
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.createRoot
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.discardUninitializedChild
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.get
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.idsInSession
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.insertChildWithRevertClock
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.lockAgentForChildInsert
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.lockSessionTreeBottomUp
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.readRootName
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.renameRoot
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.requireRoot
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.setDefaultRootName
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.postgres.enqueueAgentTurnWakeup
import io.github.stream29.kodex.agentstorage.postgres.markAgentCompletedInTransaction
import io.github.stream29.kodex.agentstorage.postgres.reopenAgentInTransaction
import io.github.stream29.kodex.agentstorage.postgres.touchSessionCatalogTimestamp
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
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
import io.github.stream29.kodex.agentstorage.postgres.queryAgentCwd
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.utils.coroutines.CoroutineCloseable
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.max
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import java.sql.SQLException
import kotlin.time.Duration
import kotlin.time.TimeMark

private val RepositoryLogger = KotlinLogging.logger {}

public class PostgresKodexSessionRepository internal constructor(
    scope: CoroutineScope,
    private val database: PostgresDatabase,
    private val dependencies: PostgresKodexSessionRepositoryDependencies,
    override val turnStore: TurnStore,
    private val dispatcher: CoroutineDispatcher,
    private val catalogNotifier: SessionCatalogNotifier,
    private val answerAskUser: AskUserAnswerTransaction,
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
        clock = dependencies.agent.clock,
        catalogNotifier = catalogNotifier,
        requireOpen = ::requireOpen,
        publish = ::publishCatalogChange,
    )

    public override val openSessions: StateFlow<Map<AgentId, KodexAgentSession>> = residency.openSessions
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
            onHistoryChanged = { if (record.parentAgentId != null) historyInvalidations.trySend(Unit) },
            onSessionGroupsChanged = { historyInvalidations.trySend(Unit) },
        )

    /** Reads direct neighbors without acquiring a session owner; null means the selected Agent is missing. */
    public suspend fun readAgentNeighborhood(
        agentId: AgentId,
        includeCompleted: Boolean = true,
        idleLimit: Int? = null,
        running: Set<AgentId> = emptySet(),
        metadataOnly: Boolean = false,
    ): AgentNeighborhood? =
        dbTransaction { readAgentNeighborhood(agentId, includeCompleted, idleLimit, running, metadataOnly) }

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
            check(expectedOwner == null || residency.activeSessionOrNullLocked(parentAgentId) === expectedOwner) {
                "Parent Agent $parentAgentId session owner changed."
            }
            dbTransaction { createChild(parentAgentId, cwd, providerConfig) }
                .also { publishCatalogChange() }
        }

    /** Deletes only an uninitialized child with no commits or children, after failed creation. */
    public suspend fun discardUninitializedChild(agentId: AgentId): Boolean = lifecycleMutex.withLock {
        val removed = dbTransaction { discardUninitializedChild(agentId) != null }
        if (removed) {
            publishCatalogChange()
            residency.closeLocked(agentId)
        }
        removed
    }

    public override suspend fun archiveSession(rootAgentId: AgentId): SessionArchiveResult? =
        projections.archiveSession(rootAgentId)

    public override suspend fun unarchiveSession(rootAgentId: AgentId): SessionArchiveResult? =
        projections.unarchiveSession(rootAgentId)

    public override suspend fun admitInteractiveControl(
        agentId: AgentId,
        admitTimeout: Duration,
        admit: suspend () -> ControlAdmission,
    ): InteractiveControlAdmissionResult? {
        require(admitTimeout.isFinite() && admitTimeout.isPositive()) {
            "admitTimeout must be finite and positive: $admitTimeout"
        }
        currentCoroutineContext().ensureActive()
        val result = withContext(dispatcher) {
            requireOpen()
            val conn = try {
                database.jdbcDataSource.connection
            } catch (error: SQLException) {
                throw database.mapJdbcFailure(error)
            }
            conn.use { jdbc ->
                val previousAutoCommit = try {
                    jdbc.autoCommit.also { jdbc.autoCommit = false }
                } catch (error: SQLException) {
                    throw database.mapJdbcFailure(error)
                }
                var committed = false
                try {
                    // parent_agent_id is immutable for the lifetime of an agent row. Reading it
                    // first lets roots take FOR KEY SHARE on agents (blocking deleteSession's
                    // FOR UPDATE without contending with beginTurn/commitIfAt's FOR NO KEY UPDATE
                    // across the Redis admission call) while subagents take FOR NO KEY UPDATE to
                    // serialize completion_status updates.
                    val observedRoot = try {
                        jdbc.prepareStatement(
                            "SELECT parent_agent_id FROM agents WHERE agent_id = ?",
                        ).use { stmt ->
                            stmt.setInt(1, agentId.value)
                            stmt.executeQuery().use { rs ->
                                if (!rs.next()) null else rs.getObject(1) == null
                            }
                        }
                    } catch (error: SQLException) {
                        throw database.mapJdbcFailure(error)
                    } ?: return@withContext null

                    val lockSql = if (observedRoot) {
                        "SELECT parent_agent_id FROM agents WHERE agent_id = ? FOR KEY SHARE"
                    } else {
                        "SELECT parent_agent_id FROM agents WHERE agent_id = ? FOR NO KEY UPDATE"
                    }
                    val isRoot = try {
                        jdbc.prepareStatement(lockSql).use { stmt ->
                            stmt.setInt(1, agentId.value)
                            stmt.executeQuery().use { rs ->
                                if (!rs.next()) null else rs.getObject(1) == null
                            }
                        }
                    } catch (error: SQLException) {
                        throw database.mapJdbcFailure(error)
                    } ?: return@withContext null
                    check(isRoot == observedRoot) {
                        "Agent $agentId root status changed unexpectedly during interactive control admission."
                    }

                    if (isRoot) {
                        try {
                            jdbc.prepareStatement(
                                "SELECT 1 FROM sessions WHERE root_agent_id = ? FOR UPDATE",
                            ).use { stmt ->
                                stmt.setInt(1, agentId.value)
                                stmt.executeQuery().use { rs ->
                                    check(rs.next()) { "Missing session catalog row for root agent $agentId." }
                                }
                            }
                        } catch (error: SQLException) {
                            throw database.mapJdbcFailure(error)
                        }
                    }

                    // Bounded TurnStore admission under the durable lock; never borrows a second PG connection.
                    val admission = withTimeout(admitTimeout) {
                        admit()
                    }

                    var reopened = false
                    var unarchived = false
                    try {
                        if (admission == ControlAdmission.Accepted) {
                            if (isRoot) {
                                unarchived = jdbc.prepareStatement(
                                    "UPDATE sessions SET archived_at = NULL WHERE root_agent_id = ? AND archived_at IS NOT NULL",
                                ).use { stmt ->
                                    stmt.setInt(1, agentId.value)
                                    stmt.executeUpdate() != 0
                                }
                            } else {
                                reopened = jdbc.reopenAgentInTransaction(agentId)
                            }
                        }
                        jdbc.commit()
                        committed = true
                    } catch (error: SQLException) {
                        throw database.mapJdbcFailure(error)
                    }

                    InteractiveControlAdmissionResult(
                        admission = admission,
                        reopenedAgent = reopened,
                        unarchivedSession = unarchived,
                    )
                } finally {
                    if (!committed) {
                        runCatching { jdbc.rollback() }
                    }
                    runCatching { jdbc.autoCommit = previousAutoCommit }
                }
            }
        }
        if (result != null && (result.reopenedAgent || result.unarchivedSession)) {
            publishCatalogChange()
        }
        return result
    }

    public override suspend fun reopenAgent(agentId: AgentId): Boolean =
        dbTransaction {
            val record = get(agentId) ?: return@dbTransaction false
            require(record.parentAgentId != null) {
                "Root Session $agentId cannot be reopened; use session unarchive instead."
            }
            reopenAgentInTransaction(agentId)
        }.also { if (it) publishCatalogChange() }

    public override suspend fun completeAgent(
        agentId: AgentId,
        outcome: AgentCompletionOutcome,
        reason: String?,
    ): AgentCompletionResult = dbTransaction {
        val result = checkNotNull(markAgentCompletedInTransaction(agentId, outcome, reason)) {
            "Agent $agentId does not exist."
        }
        AgentCompletionResult(result.outcome, result.transitioned)
    }.also { if (it.transitioned) publishCatalogChange() }

    public override suspend fun spawnSubagent(
        parentAgentId: AgentId,
        settings: KodexAgentSettings,
        initialMessage: StableUserMessage,
    ): StoredAgent = dbTransaction {
        val parent = lockAgentForChildInsert(parentAgentId)
            ?: throw IllegalStateException("Parent Agent $parentAgentId does not exist.")
        val (agent, childRevertClock) = insertChildWithRevertClock(
            parent.agentId,
            parent.rootAgentId,
            settings.cwd,
            settings.runner.providerConfig,
        )
        val timestamp = dependencies.agent.clock.now()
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
        if (parent.parentAgentId == null) touchSessionCatalogTimestamp(parentAgentId, timestamp)
        enqueueAgentTurnWakeup(agent.agentId, TurnControl.Steer(
            "agent:${agent.agentId.value}:initial",
            childRevertClock,
            listOf(initialMessage),
        ))
        agent
    }.also { publishCatalogChange() }

    public override suspend fun listEntries(includeArchived: Boolean): List<KodexSessionEntry> =
        projections.listEntries(includeArchived)

    public override suspend fun getEntry(rootAgentId: AgentId): KodexSessionEntry =
        projections.getEntry(rootAgentId)

    public fun sessionGroupNonce(cwd: AgentCwd): Flow<Long> = projections.catalogNonce
        .map { nonce -> nonce to projections.groupFingerprint(cwd) }
        .distinctUntilChanged { old, new -> old.second == new.second }
        .map { it.first }

    public suspend fun readRunningAgents(agentIds: Collection<AgentId>? = null): Set<AgentId> =
        projections.runningAgents(agentIds)

    public suspend fun listSessionGroups(): List<StoredSessionGroup> = projections.listSessionGroups()

    public suspend fun listSessionsInGroup(
        cwd: AgentCwd,
        includeArchived: Boolean,
        limit: Int?,
    ): StoredSessionGroupPage = projections.listSessionsInGroup(cwd, includeArchived, limit)

    public override suspend fun getAgentCwd(agentId: AgentId): AgentCwd? = dbTransaction { queryAgentCwd(agentId) }

    public override suspend fun getSessionName(rootAgentId: AgentId): String? =
        dbTransaction { readRootName(rootAgentId) }

    public override suspend fun renameSession(rootAgentId: AgentId, name: String) {
        val trimmed = name.trim()
        require(trimmed.isNotEmpty()) { "Session name must not be blank." }
        withContext(NonCancellable) {
            dbTransaction { renameRoot(rootAgentId, trimmed) }
            publishCatalogChange()
        }
    }

    public override suspend fun compareAndSetDefaultSessionName(rootAgentId: AgentId, name: String): Boolean {
        val trimmed = name.trim()
        require(trimmed.isNotEmpty()) { "Session name must not be blank." }
        return withContext(NonCancellable) {
            dbTransaction { setDefaultRootName(rootAgentId, trimmed) }
                .also { if (it) publishCatalogChange() }
        }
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

    /** Opens an uncached TurnRunner facade without taking or renewing session residency. */
    public suspend fun newRuntime(agentId: AgentId): AgentRuntime? = lifecycleMutex.withLock {
        val record = dbTransaction { get(agentId) } ?: return@withLock null
        if (record.rootAgentId in deletingRoots) return@withLock null
        runtimeFor(openStorage(record, ::requireOpen), record)
    }

    private val runtimeDependencies = dependencies.agent.let { base ->
        if (base.readCompletionStatus != null) base
        else KodexAgentDependencies(
            client = base.client,
            modelCatalog = base.modelCatalog,
            contextSettings = base.contextSettings,
            clock = base.clock,
            turnStore = base.turnStore,
            toolSetFactory = base.toolSetFactory,
            remoteContextProvider = base.remoteContextProvider,
            additionalToolSpecs = base.additionalToolSpecs,
            registeredEnvironmentNames = base.registeredEnvironmentNames,
            providerResolver = base.providerResolver,
            modelResolver = base.modelResolver,
            acpProviderFactory = base.acpProviderFactory,
            loadAgentPath = base.loadAgentPath,
            readCompletionStatus = { id -> getAgentRecord(id)?.completionStatus },
            availableShellsProvider = base.availableShellsProvider,
        )
    }

    private fun runtimeFor(storage: PostgresAgentStorage, record: StoredAgent): AgentRuntime = buildMasterAgentRuntime(
        storage = storage,
        answerAskUser = { askId, response -> answerAskUser.answer(storage, askId, response) },
        dependencies = runtimeDependencies,
        turnStore = turnStore,
        recoverInterruptedTurns = true,
        acpBridgeRegistry = dependencies.acpBridgeRegistry,
        streamPublisher = dependencies.streamPublisher,
        executionReconfigureHooks = dependencies.executionReconfigureHooks,
        isSubagent = record.parentAgentId != null,
    )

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
            val session = PostgresSession(sessionScope, record.rootAgentId, storage, runtimeFor(storage, record))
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
            publishCatalogChange()
        }
    }

    private suspend fun refreshTimelineLocked(agentId: AgentId) {
        val session = residency.activeSessionOrNullLocked(agentId) as? PostgresSession ?: return
        try {
            session.storage.refreshObservableState()
        } catch (error: NoSuchElementException) {
            val exists = database.suspendTransaction(dispatcher) { get(agentId) != null }
            if (exists) throw error
            residency.closeLocked(agentId)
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
                        val onSchedulesDeleted = database.suspendTransaction(dispatcher) {
                            acquireSessionTreeExclusiveLock(rootAgentId)
                            lockSessionTreeBottomUp(rootAgentId)
                            requireRoot(rootAgentId)
                            val onSchedulesDeleted = onDeleteInTransaction(this, rootAgentId)
                            AgentsTable.deleteWhere { AgentsTable.agentId eq rootAgentId.value }
                            onSchedulesDeleted
                        }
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

private class PostgresSession(
    scope: CoroutineScope,
    override val rootAgentId: AgentId,
    override val storage: PostgresAgentStorage,
    override val runtime: AgentRuntime,
) : KodexAgentSession, CoroutineScope by scope
