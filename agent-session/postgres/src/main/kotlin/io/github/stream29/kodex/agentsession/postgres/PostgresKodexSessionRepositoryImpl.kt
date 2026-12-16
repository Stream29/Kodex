package io.github.stream29.kodex.agentsession.postgres

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agenteventbus.AskUserAnswerTransaction
import io.github.stream29.kodex.agentruntime.composition.buildMasterAgentRuntime
import io.github.stream29.kodex.agentsession.contract.KodexAgentDependencies
import io.github.stream29.kodex.agentruntime.contract.AgentRuntime
import io.github.stream29.kodex.agentsession.contract.AgentForkCopy
import io.github.stream29.kodex.agentsession.contract.AgentNeighborhood
import io.github.stream29.kodex.agentsession.contract.AgentSnapshotReadScope
import io.github.stream29.kodex.agentsession.contract.AgentCompletionResult
import io.github.stream29.kodex.agentsession.contract.AgentReopenResult
import io.github.stream29.kodex.agentsession.contract.InteractiveControlAdmissionResult
import io.github.stream29.kodex.agentsession.contract.KodexAgentSession
import io.github.stream29.kodex.agentsession.contract.KodexSessionEntry
import io.github.stream29.kodex.agentsession.contract.KodexSessionRepository
import io.github.stream29.kodex.agentsession.contract.RunningSubagentsPreventDeletion
import io.github.stream29.kodex.agentsession.contract.SessionArchiveResult
import io.github.stream29.kodex.agentsession.contract.SessionResidencyTable
import io.github.stream29.kodex.agentsession.contract.SessionCatalogNotifier
import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.createChild
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.createRoot
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.discardUninitializedChild
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.get
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.idsInSession
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.insertChildWithRevertClock
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.lockAgentForChildInsert
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.readRootName
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.renameRoot
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.requireRoot
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.setDefaultRootName
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.DynamicEventId
import io.github.stream29.kodex.agentstorage.cleanmodels.encode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.postgres.LockOrderDriftException
import io.github.stream29.kodex.agentstorage.postgres.acquireSessionTreeSharedLock
import io.github.stream29.kodex.agentstorage.postgres.enqueueAgentTurnWakeup
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.DynamicEventErrorCode
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.DynamicEventException
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.retireEventsInStrictOrder
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.scheduleFireJobRef
import io.github.stream29.kodex.agentstorage.postgres.latestAskUserEntries
import io.github.stream29.kodex.agentstorage.postgres.markAgentCompletedInTransaction
import io.github.stream29.kodex.agentstorage.postgres.pgClockTimestamp
import io.github.stream29.kodex.agentstorage.postgres.reopenAgentWithEpochInTransaction
import io.github.stream29.kodex.agentstorage.postgres.suspendTransactionRetryingDrift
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
import io.github.stream29.kodex.agentstorage.postgres.agentSnapshotStorage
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
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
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
import java.sql.Connection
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
        database.suspendTransactionRetryingDrift(dispatcher) {
            requireOpen()
            block()
        }

    private fun requireOpen() {
        check(!projections.closed && coroutineContext[Job]?.isActive == true) { "Session repository is closed" }
    }

    public override suspend fun getAgentRecord(agentId: AgentId): StoredAgent? = dbTransaction { get(agentId) }

    public override suspend fun getAgentStorage(agentId: AgentId): KodexAgentStorage? =
        openAgentStorage(agentId) {}

    public override suspend fun <T> withAgentReadSnapshot(
        agentId: AgentId,
        block: suspend AgentSnapshotReadScope.() -> T,
    ): T? {
        val caller = currentCoroutineContext()[Job]
        return database.suspendTransaction(dispatcher) {
            exec("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY")
            requireOpen()
            val tx = this
            // Exposed binds this transaction to the JDBC thread. Keep the suspending storage API
            // on that thread and propagate cancellation without inheriting the caller's dispatcher.
            runBlocking(caller ?: kotlin.coroutines.EmptyCoroutineContext) {
                val owner = coroutineContext.job
                suspend fun requireReader() {
                    check(currentCoroutineContext()[Job] === owner) { "Agent snapshot requires a single reader." }
                    owner.ensureActive()
                    requireOpen()
                }
                val view = tx.agentSnapshotStorage(agentId, ::requireReader) ?: return@runBlocking null
                block(object : AgentSnapshotReadScope {
                    override val storage: KodexAgentStorage = view

                    override suspend fun readNeighborhood(
                        agentId: AgentId,
                        includeChildren: Boolean,
                        activeAgentIds: Set<AgentId>,
                    ): AgentNeighborhood? {
                        requireReader()
                        require(agentId == view.agentId)
                        return tx.readAgentNeighborhood(
                            agentId, includeCompleted = true, idleLimit = null,
                            running = activeAgentIds, includeChildren = includeChildren,
                            selectedHead = view.currentHead().headIndex,
                        )
                    }
                })
            }
        }
    }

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
        includeChildren: Boolean = true,
    ): AgentNeighborhood? =
        dbTransaction { readAgentNeighborhood(agentId, includeCompleted, idleLimit, running, includeChildren) }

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
        val removed = dbTransaction { discardUninitializedChild(agentId, schema = database.config.schema) != null }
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
            var lastDrift: LockOrderDriftException? = null
            var outcome: InteractiveControlAdmissionResult? = null
            var completed = false
            for (attempt in 0 until 16) {
                try {
                    val conn = try {
                        database.jdbcDataSource.connection
                    } catch (error: SQLException) {
                        throw database.mapJdbcFailure(error)
                    }
                    outcome = conn.use { jdbc ->
                        val previousAutoCommit = try {
                            jdbc.autoCommit.also { jdbc.autoCommit = false }
                        } catch (error: SQLException) {
                            throw database.mapJdbcFailure(error)
                        }
                        var committed = false
                        try {
                            // Unlocked pre-read of (root_agent_id, parent_agent_id) to plan Level 1 & Level 2 locks.
                            val pre = try {
                                jdbc.prepareStatement(
                                    "SELECT root_agent_id, parent_agent_id FROM agents WHERE agent_id = ?",
                                ).use { stmt ->
                                    stmt.setInt(1, agentId.value)
                                    stmt.executeQuery().use { rs ->
                                        if (!rs.next()) null else {
                                            val r = AgentId(rs.getInt(1))
                                            val p = rs.getInt(2).let { id -> if (rs.wasNull()) null else AgentId(id) }
                                            r to p
                                        }
                                    }
                                }
                            } catch (error: SQLException) {
                                throw database.mapJdbcFailure(error)
                            } ?: return@use null
                            val (preRoot, preParent) = pre
                            val observedRoot = preParent == null

                            // Level 1: Shared tree lock.
                            try {
                                jdbc.acquireSessionTreeSharedLock(preRoot)
                            } catch (error: SQLException) {
                                throw database.mapJdbcFailure(error)
                            }

                            // Level 2: Ascending agent locks:
                            // - Root: agentId FOR KEY SHARE.
                            // - Subagent: (parent FOR KEY SHARE, agentId FOR NO KEY UPDATE) in ascending agent_id order
                            //   so reopen inserting event_interests(owner_agent_id = parent) never takes a late lock!
                            var lockedRootId: AgentId? = null
                            var lockedParentId: AgentId? = null
                            var lockedCompletionStatus: String? = null
                            var lockedCompletionEpoch = 0L
                            var foundTarget = false
                            val toLock = if (observedRoot) {
                                listOf(agentId to "FOR KEY SHARE")
                            } else {
                                listOf(preParent to "FOR KEY SHARE", agentId to "FOR NO KEY UPDATE")
                                    .sortedBy { it.first.value }
                            }
                            try {
                                for ((lockId, clause) in toLock) {
                                    jdbc.prepareStatement(
                                        "SELECT root_agent_id, parent_agent_id, completion_status, completion_epoch FROM agents WHERE agent_id = ? $clause",
                                    ).use { stmt ->
                                        stmt.setInt(1, lockId.value)
                                        stmt.executeQuery().use { rs ->
                                            if (rs.next() && lockId == agentId) {
                                                foundTarget = true
                                                lockedRootId = AgentId(rs.getInt(1))
                                                lockedParentId = rs.getInt(2).let { id -> if (rs.wasNull()) null else AgentId(id) }
                                                lockedCompletionStatus = rs.getString(3)
                                                lockedCompletionEpoch = rs.getLong(4)
                                            }
                                        }
                                    }
                                }
                            } catch (error: SQLException) {
                                throw database.mapJdbcFailure(error)
                            }
                            if (!foundTarget) return@use null
                            if (lockedRootId != preRoot || lockedParentId != preParent) {
                                throw LockOrderDriftException("Agent $agentId hierarchy drifted during interactive control admission.")
                            }

                            // Reject exhausted subagent completion_epoch BEFORE touching Redis TurnStore!
                            if (!observedRoot && lockedCompletionStatus != null && lockedCompletionEpoch == Long.MAX_VALUE) {
                                throw DynamicEventException(
                                    DynamicEventErrorCode.GenerationExhausted,
                                    "Subagent $agentId completion_epoch is exhausted.",
                                )
                            }

                            // Level 3: Root sessions row FOR UPDATE.
                            if (observedRoot) {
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

                            // Bounded TurnStore admission under durable locks; never borrows a second PG connection.
                            val admission = withTimeout(admitTimeout) {
                                admit()
                            }

                            var reopened = false
                            var reopenedCompletionEventId: String? = null
                            var unarchived = false
                            try {
                                if (admission == ControlAdmission.Accepted) {
                                    if (observedRoot) {
                                        unarchived = jdbc.prepareStatement(
                                            "UPDATE sessions SET archived_at = NULL WHERE root_agent_id = ? AND archived_at IS NOT NULL",
                                        ).use { stmt ->
                                            stmt.setInt(1, agentId.value)
                                            stmt.executeUpdate() != 0
                                        }
                                    } else {
                                        val reopen = jdbc.reopenAgentWithEpochInTransaction(agentId)
                                        reopened = reopen.transitioned
                                        reopenedCompletionEventId = reopen.completionEventId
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
                                reopenedCompletionEventId = reopenedCompletionEventId,
                            )
                        } finally {
                            if (!committed) {
                                runCatching { jdbc.rollback() }
                            }
                            runCatching { jdbc.autoCommit = previousAutoCommit }
                        }
                    }
                    completed = true
                    break
                } catch (drift: LockOrderDriftException) {
                    lastDrift = drift
                }
            }
            if (!completed) throw checkNotNull(lastDrift)
            outcome
        }
        if (result != null && (result.reopenedAgent || result.unarchivedSession)) {
            publishCatalogChange()
        }
        return result
    }

    public override suspend fun reopenAgent(agentId: AgentId): Boolean =
        reopenAgentWithResult(agentId).transitioned

    public override suspend fun reopenAgentWithResult(agentId: AgentId): AgentReopenResult =
        dbTransaction {
            val record = get(agentId) ?: return@dbTransaction AgentReopenResult(transitioned = false)
            require(record.parentAgentId != null) {
                "Root Session $agentId cannot be reopened; use session unarchive instead."
            }
            val result = reopenAgentWithEpochInTransaction(agentId)
            AgentReopenResult(
                transitioned = result.transitioned,
                completionEpoch = result.completionEpoch,
                completionEventId = result.completionEventId,
            )
        }.also { if (it.transitioned) publishCatalogChange() }

    public override suspend fun completeAgent(
        agentId: AgentId,
        outcome: AgentCompletionOutcome,
        reason: String?,
    ): AgentCompletionResult = dbTransaction {
        val result = checkNotNull(
            markAgentCompletedInTransaction(agentId, outcome, reason, schema = database.config.schema),
        ) {
            "Agent $agentId does not exist."
        }
        AgentCompletionResult(
            outcome = result.outcome,
            transitioned = result.transitioned,
            completionEpoch = result.completionEpoch,
            completionEventId = result.completionEventId,
        )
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

    public suspend fun readRunningAgents(agentIds: Collection<AgentId>? = null): Set<AgentId> =
        projections.runningAgents(agentIds)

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
                        val onSchedulesDeleted = database.suspendTransactionRetryingDrift(dispatcher) {
                            requireOpen()
                            val prePlan = collectTreeDeletionPlan(rootAgentId)
                            val now = pgClockTimestamp()
                            retireEventsInStrictOrder(
                                schema = database.config.schema,
                                retiringEventIds = prePlan.retiringEventIds,
                                reason = "AGENT_DELETED",
                                now = now,
                                deletingRootAgentId = rootAgentId,
                                deletingAgentIds = prePlan.agentIds,
                                lockScheduleIds = prePlan.scheduleIds,
                                extraLevel9JobCancels = prePlan.scheduleIds.map(::scheduleFireJobRef),
                                verifyAfterLevel4 = { _, _ ->
                                    val confirmedPlan = collectTreeDeletionPlan(rootAgentId)
                                    if (confirmedPlan.agentIds != prePlan.agentIds ||
                                        confirmedPlan.scheduleIds != prePlan.scheduleIds ||
                                        confirmedPlan.retiringEventIds != prePlan.retiringEventIds
                                    ) {
                                        throw LockOrderDriftException("Session $rootAgentId tree state drifted before exclusive lock.")
                                    }
                                    true
                                },
                            )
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

internal data class TreeDeletionPlan(
    val agentIds: Set<AgentId>,
    val scheduleIds: Set<Long>,
    val retiringEventIds: Set<String>,
)

internal fun JdbcTransaction.collectTreeDeletionPlan(rootAgentId: AgentId, subtree: AgentId? = null): TreeDeletionPlan {
    val jdbc = connection.connection as Connection
    var foundRoot = false
    val agentIds = LinkedHashSet<AgentId>()
    val retiringEventIds = LinkedHashSet<String>()

    val source = if (subtree == null) "agents" else """
        (WITH RECURSIVE descendants AS (
            SELECT * FROM agents WHERE agent_id = ?
            UNION ALL
            SELECT a.* FROM agents a JOIN descendants d ON a.parent_agent_id = d.agent_id
        ) SELECT * FROM descendants) subtree
    """.trimIndent()
    jdbc.prepareStatement(
        """
        SELECT agent_id, parent_agent_id, completion_status, completion_epoch,
               cache_nonce, turn_clock, stopped_through, has_pending_ask
        FROM $source
        WHERE root_agent_id = ?
        ORDER BY agent_id ASC
        """.trimIndent(),
    ).use { stmt ->
        if (subtree != null) stmt.setInt(1, subtree.value)
        stmt.setInt(if (subtree == null) 1 else 2, rootAgentId.value)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val id = AgentId(rs.getInt(1))
                val parentId = rs.getInt(2).let { p -> if (rs.wasNull()) null else AgentId(p) }
                val completionStatus = rs.getString(3)
                val completionEpoch = rs.getLong(4)
                val revertClock = RevertClock(rs.getLong(5))
                val turnClock = TurnClock(rs.getLong(6))
                val stoppedThrough = TurnClock(rs.getLong(7))
                val hasPendingAsk = rs.getBoolean(8)

                if (id == rootAgentId) {
                    require(parentId == null) { "Agent $rootAgentId is a child agent, not a root Session." }
                    foundRoot = true
                }
                agentIds += id

                if (parentId != null && completionStatus == null) {
                    retiringEventIds += DynamicEventId.Completed(id, completionEpoch).encode()
                }
                if (stoppedThrough.value < turnClock.value) {
                    retiringEventIds += DynamicEventId.Stopped(id, turnClock).encode()
                } else if (turnClock.value < Long.MAX_VALUE) {
                    retiringEventIds += DynamicEventId.Stopped(id, TurnClock(turnClock.value + 1L)).encode()
                }
                if (hasPendingAsk) {
                    for (entry in latestAskUserEntries(id.value)) {
                        if (entry.isPending) {
                            retiringEventIds += DynamicEventId.Resolved(id, revertClock, entry.askId).encode()
                        }
                    }
                }
            }
        }
    }
    if (subtree != null) return TreeDeletionPlan(agentIds, emptySet(), retiringEventIds)
    require(foundRoot) { "Session $rootAgentId does not exist." }

    val scheduleIds = LinkedHashSet<Long>()
    jdbc.prepareStatement(
        """
        SELECT s.schedule_id, j.fire_seq
        FROM schedules s
        LEFT JOIN scheduled_jobs j ON j.kind = 'schedule.fire' AND j.job_key = s.schedule_id::text
        WHERE s.root_agent_id = ?
        ORDER BY s.schedule_id ASC
        """.trimIndent(),
    ).use { stmt ->
        stmt.setInt(1, rootAgentId.value)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val sid = rs.getLong(1)
                val fireSeq = rs.getLong(2).let { if (rs.wasNull() || it <= 0L) 1L else it }
                scheduleIds += sid
                retiringEventIds += DynamicEventId.Fired(sid, fireSeq).encode()
            }
        }
    }

    return TreeDeletionPlan(
        agentIds = agentIds,
        scheduleIds = scheduleIds,
        retiringEventIds = retiringEventIds,
    )
}
