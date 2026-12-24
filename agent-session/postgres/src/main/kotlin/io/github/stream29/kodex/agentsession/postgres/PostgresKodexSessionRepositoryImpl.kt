package io.github.stream29.kodex.agentsession.postgres

import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead

import io.github.stream29.kodex.agentstorage.postgres.*
import io.github.stream29.kodex.eventbus.postgres.*

import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstorage.postgres.readAgentState
import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentruntime.composition.buildMasterAgentRuntime
import io.github.stream29.kodex.agentruntime.contract.AgentRuntime
import io.github.stream29.kodex.agentsession.contract.AgentCatalogPage
import io.github.stream29.kodex.agentsession.contract.AgentCatalogQuery
import io.github.stream29.kodex.agentsession.contract.AgentForkCopy
import io.github.stream29.kodex.agentsession.contract.AgentNeighborhood
import io.github.stream29.kodex.agentsession.contract.AgentSnapshotReadScope
import io.github.stream29.kodex.agentsession.contract.BackendAskReceipt
import io.github.stream29.kodex.agentsession.contract.InteractiveControlAdmissionResult
import io.github.stream29.kodex.agentsession.contract.KodexSessionEntry
import io.github.stream29.kodex.agentsession.contract.KodexSessionRepository
import io.github.stream29.kodex.agentsession.contract.normalizeNonBlankName
import io.github.stream29.kodex.agentsession.contract.RunningSubagentsPreventDeletion
import io.github.stream29.kodex.agentsession.contract.SessionArchiveResult
import io.github.stream29.kodex.agentsession.contract.SessionCatalogSummary
import io.github.stream29.kodex.eventbus.contract.CatalogRefreshBus
import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.createChild
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.createRoot
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.discardUninitializedChild
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.get
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.insertChildWithRevertClock
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.isUnnamedRootEligibleForAutoTitle as isUnnamedRootEligibleForAutoTitleInTx
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.lockAgentForChildInsert
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.readRootName
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.readUnnamedRootRevertClock as readUnnamedRootRevertClockInTx
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.readAgentName
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.renameAgent as renameAgentInTx
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.renameRoot
import io.github.stream29.kodex.agentstorage.postgres.unarchiveAgentIfArchived
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.setDefaultRootName
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.postgres.acquireSessionTreeSharedLock
import io.github.stream29.kodex.agentstorage.postgres.enqueueAgentTurnWakeup
import io.github.stream29.kodex.eventbus.postgres.cancelScheduleJobsInOrder
import io.github.stream29.kodex.eventbus.postgres.normalizeToPostgresMicros
import io.github.stream29.kodex.eventbus.postgres.suspendTransactionRetryingDrift
import io.github.stream29.kodex.agentstorage.postgres.touchAgentTimestamps
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.encodePayloadJson
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.postgres.AgentCommitsTable
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage
import io.github.stream29.kodex.agentstorage.postgres.agentSnapshotStorage
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.queryAgentCwd
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.contract.TurnStoreException
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.github.stream29.kodex.utils.coroutines.CoroutineCloseable
import io.github.stream29.kodex.utils.rpcexception.SessionNotFound
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin as cancelJobAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.max
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import java.sql.Connection
import java.sql.SQLException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private val RepositoryLogger = KotlinLogging.logger {}

public class PostgresKodexSessionRepository internal constructor(
    scope: CoroutineScope,
    private val database: PostgresDatabase,
    private val dependencies: PostgresKodexSessionRepositoryDependencies,
    override val turnStore: TurnStore,
    private val dispatcher: CoroutineDispatcher,
    private val catalogNotifier: CatalogRefreshBus,
    private val onDeleteInTransaction: (tx: JdbcTransaction, rootAgentId: AgentId) -> (suspend () -> Unit),
    private val onTreeDeleted: suspend (Set<AgentId>) -> Unit,
    private val publishCatalogOnDelete: Boolean,
) : KodexSessionRepository, CoroutineCloseable, CoroutineScope by scope {
    private val historyInvalidations = Channel<Unit>(Channel.CONFLATED)
    private val enqueueHead = scope.postgresHeadPublisher(turnStore::publishHead)
    private val projections = PostgresSessionProjections(
        database = database,
        dispatcher = dispatcher,
        turnStore = turnStore,
        clock = dependencies.agent.clock,
        catalogNotifier = catalogNotifier,
        requireOpen = ::requireOpen,
        publish = ::publishCatalogChange,
    )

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
                withContext(NonCancellable) { projections.markClosedLocked() }
            }
            cleanupResult.complete(result)
            result.getOrThrow()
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

    public override suspend fun readAgentState(agentId: AgentId): AgentState? =
        dbTransaction { (connection.connection as Connection).readAgentState(agentId) }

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

    public override suspend fun readPendingChildAsks(parentAgentId: AgentId): List<BackendAskReceipt>? =
        dbTransaction { readPendingChildAsks(parentAgentId) }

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
            onHistoryChanged = { head, _ ->
                enqueueHead(record.agentId, head)
                if (record.parentAgentId != null) historyInvalidations.trySend(Unit)
            },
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
    ): StoredAgent =
        dbTransaction { createChild(parentAgentId, cwd, providerConfig) }
            .also { publishCatalogChange() }

    /** After failed creation, discard the subtree only if every member is uninitialized and has no commits. */
    internal suspend fun discardUninitializedChild(agentId: AgentId): Boolean {
        val removed = dbTransaction { discardUninitializedChild(agentId) != null }
        if (removed) publishCatalogChange()
        return removed
    }

    public override suspend fun archiveSession(rootAgentId: AgentId): SessionArchiveResult? =
        projections.archiveSession(rootAgentId)

    public override suspend fun unarchiveSession(rootAgentId: AgentId): SessionArchiveResult? =
        projections.unarchiveSession(rootAgentId)

    public override suspend fun admitInteractiveControl(
        agentId: AgentId,
        control: TurnControl,
        admitTimeout: Duration,
        admit: suspend () -> ControlAdmission,
    ): InteractiveControlAdmissionResult? {
        require(admitTimeout.isFinite() && admitTimeout.isPositive()) {
            "admitTimeout must be finite and positive: $admitTimeout"
        }
        val isRoot = withContext(dispatcher) {
            requireOpen()
            try {
                database.jdbcDataSource.connection.use { jdbc ->
                    jdbc.prepareStatement("SELECT parent_agent_id IS NULL FROM agents WHERE agent_id = ?").use { stmt ->
                        stmt.setInt(1, agentId.value)
                        stmt.executeQuery().use { rows -> if (rows.next()) rows.getBoolean(1) else null }
                    }
                }
            } catch (error: SQLException) {
                throw database.mapJdbcFailure(error)
            }
        } ?: return null
        if (!isRoot) {
            // Release the pre-read connection before queue I/O. The worker owns child history.
            val admission = withTimeout(admitTimeout) { admit() }
            return InteractiveControlAdmissionResult(admission = admission, unarchivedSession = false)
        }

        val result = withContext(dispatcher) {
            requireOpen()
            try {
                database.jdbcDataSource.connection.use { jdbc ->
                    jdbc.autoCommit = false
                    var committed = false
                    try {
                        jdbc.acquireSessionTreeSharedLock(agentId)
                        val revertClock = jdbc.prepareStatement(
                            "SELECT revert_clock FROM agents WHERE agent_id = ? AND parent_agent_id IS NULL FOR NO KEY UPDATE",
                        ).use { stmt ->
                            stmt.setInt(1, agentId.value)
                            stmt.executeQuery().use { rows -> if (rows.next()) rows.getLong(1) else null }
                        } ?: return@use null
                        val currentEpoch = control.targetEpoch?.let { it.value == revertClock } ?: true
                        val admission = withTimeout(admitTimeout) { admit() }
                        val unarchived = admission == ControlAdmission.Accepted && currentEpoch &&
                            jdbc.unarchiveAgentIfArchived(agentId)
                        jdbc.commit()
                        committed = true
                        InteractiveControlAdmissionResult(admission = admission, unarchivedSession = unarchived)
                    } finally {
                        if (!committed) runCatching { jdbc.rollback() }
                    }
                }
            } catch (error: SQLException) {
                throw database.mapJdbcFailure(error)
            }
        }
        if (result?.unarchivedSession == true) publishCatalogChange()
        return result
    }

    public override suspend fun spawnSubagent(
        parentAgentId: AgentId,
        settings: KodexAgentSettings,
        initialMessage: StableUserMessage,
    ): StoredAgent {
        currentCoroutineContext().ensureActive()
        val child = withContext(NonCancellable) {
            val (agent, head) = dbTransaction { insertSubagent(parentAgentId, settings, initialMessage) }
            enqueueHead(parentAgentId, head)
            agent
        }
        publishCatalogChange()
        return child
    }

    private fun JdbcTransaction.insertSubagent(
        parentAgentId: AgentId,
        settings: KodexAgentSettings,
        initialMessage: StableUserMessage,
    ): Pair<StoredAgent, TimelineHead> {
        val (parent, parentClock) = lockAgentForChildInsert(parentAgentId)
            ?: throw IllegalStateException("Parent Agent $parentAgentId does not exist.")
        val (agent, childRevertClock) = insertChildWithRevertClock(
            parent.agentId,
            parent.rootAgentId,
            settings.cwd,
            settings.runner.providerConfig,
            agentName = settings.name,
        )
        val timestamp = dependencies.agent.clock.now().normalizeToPostgresMicros()
        val maxIndex = AgentCommitsTable.commitIndex.max()
        val parentHead = AgentCommitsTable.select(maxIndex)
            .where { AgentCommitsTable.agentId eq parentAgentId.value }.single()[maxIndex]
        checkNotNull(parentHead) { "Parent Agent $parentAgentId is not initialized." }
        fun append(id: AgentId, index: Long, commit: AgentCommit) {
            AgentCommitsTable.insert { row ->
                row[AgentCommitsTable.agentId] = id.value
                row[AgentCommitsTable.commitIndex] = index
                row[AgentCommitsTable.partIndex] = 0
                row[AgentCommitsTable.commitType] = commit.commitType.wireName
                row[AgentCommitsTable.payload] = commit.encodePayloadJson()
                row[AgentCommitsTable.createdAt] = timestamp
            }
            touchAgentTimestamps(id, index, timestamp)
        }
        append(agent.agentId, 1L, settings)
        val index = Math.incrementExact(parentHead)
        append(parentAgentId, index,
            IndexEvent.NoSteer.SubagentCreated(agent.agentId, settings.name.orEmpty(), initialMessage.content.filterIsInstance<io.github.stream29.kodex.openai.ContentItem.InputText>().joinToString("\n") { it.text }),
        )
        enqueueAgentTurnWakeup(agent.agentId, TurnControl.Steer(
            "agent:${agent.agentId.value}:initial",
            childRevertClock,
            listOf(initialMessage),
        ))
        return agent to TimelineHead(parentClock, index)
    }

    public override suspend fun listEntries(includeArchived: Boolean): List<KodexSessionEntry> =
        projections.listEntries(includeArchived)

    public override suspend fun listSessionSummaries(includeArchived: Boolean): List<SessionCatalogSummary> =
        projections.listSessionSummaries(includeArchived)

    public override suspend fun listAgents(query: AgentCatalogQuery): AgentCatalogPage = projections.listAgents(query)

    public override suspend fun getEntry(rootAgentId: AgentId): KodexSessionEntry =
        projections.getEntry(rootAgentId)

    public suspend fun readRunningAgents(agentIds: Collection<AgentId>? = null): Set<AgentId> =
        projections.runningAgents(agentIds)

    public override suspend fun getAgentCwd(agentId: AgentId): AgentCwd? = dbTransaction { queryAgentCwd(agentId) }

    public override suspend fun getSessionName(rootAgentId: AgentId): String? =
        dbTransaction { readRootName(rootAgentId) }

    public override suspend fun readUnnamedRootRevertClock(rootAgentId: AgentId): RevertClock? =
        dbTransaction { readUnnamedRootRevertClockInTx(rootAgentId) }

    public override suspend fun isUnnamedRootEligibleForAutoTitle(
        rootAgentId: AgentId,
        expectedRevertClock: RevertClock,
    ): Boolean =
        dbTransaction { isUnnamedRootEligibleForAutoTitleInTx(rootAgentId, expectedRevertClock) }

    public override suspend fun getAgentName(agentId: AgentId): String? =
        dbTransaction { readAgentName(agentId) }

    public override suspend fun renameAgent(agentId: AgentId, name: String) {
        val trimmed = requireNotNull(normalizeNonBlankName(name)) { "Agent name must not be blank." }
        withContext(NonCancellable) {
            dbTransaction { renameAgentInTx(agentId, trimmed) }
            publishCatalogChange()
        }
    }

    public override suspend fun renameSession(rootAgentId: AgentId, name: String) {
        val trimmed = requireNotNull(normalizeNonBlankName(name)) { "Session name must not be blank." }
        withContext(NonCancellable) {
            dbTransaction { renameRoot(rootAgentId, trimmed) }
            publishCatalogChange()
        }
    }

    public override suspend fun compareAndSetDefaultSessionName(
        rootAgentId: AgentId,
        name: String,
        expectedRevertClock: RevertClock,
    ): Boolean {
        val trimmed = requireNotNull(normalizeNonBlankName(name)) { "Session name must not be blank." }
        return withContext(NonCancellable) {
            dbTransaction { setDefaultRootName(rootAgentId, trimmed, expectedRevertClock) }
                .also { if (it) publishCatalogChange() }
        }
    }

    public override suspend fun create(
        cwd: AgentCwd,
        providerConfig: AgentProviderConfig,
        name: String?,
    ): AgentId = projections.withLockOnDispatcher {
        requireOpen()
        val id = database.transaction { createRoot(cwd, providerConfig, name) }
        publishCatalogChange()
        id
    }

    public override suspend fun createAgentFork(
        sourceAgentId: AgentId,
        untilExclusive: Long?,
        expectedRevertClock: RevertClock?,
    ): AgentForkCopy? {
        val outcome = dbTransaction {
            executeAgentForkInTransaction(
                sourceAgentId = sourceAgentId,
                readSourceTurnState = { turnStore.getTurnState(sourceAgentId) },
                untilExclusive = untilExclusive,
                expectedRevertClock = expectedRevertClock,
                timestamp = dependencies.agent.clock.now(),
            )
        } ?: return null
        enqueueHead(outcome.targetAgent, outcome.finalHead)
        publishCatalogChange()
        return AgentForkCopy(outcome.targetAgent, outcome.boundarySettings)
    }

    /** Compatibility for callers still passing their execution owner during the RPC migration. */
    public override suspend fun newRuntime(agentId: AgentId): AgentRuntime? {
        val record = getAgentRecord(agentId) ?: return null
        return try {
            runtimeFor(openStorage(record, ::requireOpen), record)
        } catch (_: NoSuchElementException) {
            null
        }
    }

    private val runtimeDependencies = dependencies.agent.copy(
        readAgentState = dependencies.agent.readAgentState ?: ::readAgentState,
        readAcpHistoryBound = { agentId, frontier ->
            database.suspendTransaction(dispatcher) {
                val jdbc = connection.connection as Connection
                // The discriminator is finer than commit_type. Do not let another leaf mask a prior watermark.
                jdbc.prepareStatement(
                    """
                    SELECT a.revert_clock, coalesce(max(latest.bound), 0)
                    FROM agents a CROSS JOIN (VALUES
                        ('Continuation', 'Continuation.Invalid', 'historyUpperBound'),
                        ('Continuation', 'Continuation.Acp', 'lastDispatchedCommitIndex'),
                        ('CompactionPoint', 'CompactionPoint.Handoff', 'through_commit_index'),
                        ('AssistantMessage.Final', NULL, NULL), ('AssistantMessage.Commentary', NULL, NULL),
                        ('Work.CompletedTool', NULL, NULL), ('Work.Reasoning', NULL, NULL), ('Work.Unknown', NULL, NULL)
                    ) AS k(family, leaf, field)
                    LEFT JOIN LATERAL (
                        SELECT CASE WHEN k.field IS NULL THEN c.commit_index ELSE (c.payload->>k.field)::bigint END AS bound
                        FROM agent_commits c WHERE c.agent_id = a.agent_id AND c.commit_type = k.family
                            AND c.commit_index <= ? AND (k.leaf IS NULL OR c.payload->>'type' = k.leaf)
                        ORDER BY c.commit_index DESC, c.part_index DESC LIMIT 1
                    ) AS latest ON true
                    WHERE a.agent_id = ? GROUP BY a.agent_id, a.revert_clock
                    """.trimIndent(),
                ).use { query ->
                    query.setLong(1, frontier.mainTrackIndex)
                    query.setInt(2, agentId.value)
                    query.executeQuery().use { result ->
                        check(result.next()) { "Agent $agentId disappeared before ACP dispatch." }
                        val epoch = RevertClock(result.getLong(1))
                        if (epoch != frontier.revertClock) throw RevertClockMismatchException(frontier.revertClock, epoch)
                        result.getLong(2)
                    }
                }
            }
        },
    )

    private fun runtimeFor(storage: PostgresAgentStorage, record: StoredAgent): AgentRuntime = buildMasterAgentRuntime(
        storage = storage,
        dependencies = runtimeDependencies,
        turnStore = turnStore,
        recoverInterruptedTurns = true,
        acpBridgeRegistry = dependencies.acpBridgeRegistry,
        streamPublisher = dependencies.streamPublisher,
        executionReconfigureHooks = dependencies.executionReconfigureHooks,
        isSubagent = record.parentAgentId != null,
    )

    public override suspend fun delete(rootAgentId: AgentId): Boolean {
        val caller = currentCoroutineContext()
        // Once deletion commits, a concurrent lease holder cannot advance the deleted
        // durable frontier. Check running descendants under the same membership lock.
        return withContext(NonCancellable) {
            val (agentIds, notify) = dbTransaction {
                // Take a fresh statement snapshot after waiting for the tree lock.
                exec("SET TRANSACTION ISOLATION LEVEL READ COMMITTED")
                acquireSessionTreeExclusiveLock(rootAgentId)
                val agentIds = collectTreeAgentIds(rootAgentId)
                if (agentIds.isEmpty()) return@dbTransaction null
                lockTreeDeletionMembers(agentIds)
                val children = agentIds - rootAgentId
                if (children.isNotEmpty()) {
                    val running = runBlocking {
                        withTimeoutOrNull(admitDeleteCheckTimeout) { turnStore.hasAnyActiveAgent(children) }
                    } ?: run {
                        caller.ensureActive()
                        throw TurnStoreException("Timed out checking descendant leases before deleting Session $rootAgentId.")
                    }
                    if (running) throw RunningSubagentsPreventDeletion()
                }
                val scheduleIds = collectScheduleIds(rootAgentId)
                removeEventListeners(agentIds)
                cancelScheduleJobsInOrder(scheduleIds)
                val notify = onDeleteInTransaction(this, rootAgentId)
                check(AgentsTable.deleteWhere { AgentsTable.agentId eq rootAgentId.value } == 1)
                agentIds to notify
            } ?: return@withContext false
            if (publishCatalogOnDelete) publishCatalogChange()
            try {
                onTreeDeleted(agentIds)
            } finally {
                try {
                    notify()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    RepositoryLogger.warn(failure) { "Could not run post-delete catalog notification callback." }
                }
            }
            true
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

private val admitDeleteCheckTimeout = 2.seconds

private fun JdbcTransaction.lockTreeDeletionMembers(agentIds: Set<AgentId>) {
    val jdbc = connection.connection as Connection
    jdbc.prepareStatement(
        "SELECT 1 FROM agents WHERE agent_id = ANY(?) ORDER BY agent_id ASC FOR UPDATE",
    ).use { stmt ->
        stmt.setObject(1, agentIds.map { it.value }.toIntArray())
        stmt.executeQuery().use { rs ->
            var locked = 0
            while (rs.next()) locked++
            check(locked == agentIds.size) { "Locked $locked of ${agentIds.size} deletion members." }
        }
    }
}

internal fun JdbcTransaction.collectTreeAgentIds(rootAgentId: AgentId, subtree: AgentId? = null): Set<AgentId> {
    val jdbc = connection.connection as Connection
    val agentIds = LinkedHashSet<AgentId>()

    jdbc.prepareStatement(
        """
        WITH RECURSIVE target AS (
            SELECT agent_id, parent_agent_id IS NULL AS is_root FROM agents WHERE agent_id = ?
        ), descendants(agent_id) AS (
            SELECT a.agent_id FROM agents a JOIN target t ON a.parent_agent_id = t.agent_id
            WHERE t.is_root OR ?
            UNION ALL
            SELECT a.agent_id FROM agents a JOIN descendants d ON a.parent_agent_id = d.agent_id
        )
        SELECT agent_id, is_root FROM target
        UNION ALL
        SELECT agent_id, NULL::boolean FROM descendants
        ORDER BY agent_id ASC
        """.trimIndent(),
    ).use { stmt ->
        stmt.setInt(1, (subtree ?: rootAgentId).value)
        stmt.setBoolean(2, subtree != null)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val id = AgentId(rs.getInt(1))
                if (subtree == null && id == rootAgentId) {
                    val isRoot = rs.getBoolean(2)
                    check(!rs.wasNull())
                    if (!isRoot) throw SessionNotFound()
                }
                agentIds += id
            }
        }
    }
    if (subtree == null && agentIds.isNotEmpty()) check(rootAgentId in agentIds)
    return agentIds
}

private fun JdbcTransaction.collectScheduleIds(rootAgentId: AgentId): Set<Long> {
    val jdbc = connection.connection as Connection
    val scheduleIds = LinkedHashSet<Long>()
    jdbc.prepareStatement(
        """
        SELECT schedule_id FROM schedules WHERE root_agent_id = ?
        """.trimIndent(),
    ).use { stmt ->
        stmt.setInt(1, rootAgentId.value)
        stmt.executeQuery().use { rs ->
            while (rs.next()) scheduleIds += rs.getLong(1)
        }
    }

    return scheduleIds
}

internal fun JdbcTransaction.removeEventListeners(agents: Set<AgentId>) {
    if (agents.isEmpty()) return
    val jdbc = connection.connection as Connection
    val ids = jdbc.createArrayOf("integer", agents.map { it.value }.toTypedArray())
    try {
        jdbc.prepareStatement(
            """WITH targets AS (
                   SELECT event_id
                   FROM pending_events
                   WHERE payload IS NULL AND listeners && ?
                   ORDER BY event_id COLLATE "C" ASC
                   FOR UPDATE
               )
               UPDATE pending_events p
               SET listeners = ARRAY(SELECT x FROM unnest(p.listeners) x WHERE x <> ALL(?)),
                   updated_at = now()
               FROM targets t
               WHERE p.event_id = t.event_id AND p.payload IS NULL AND p.listeners && ?""",
        ).use {
            it.setArray(1, ids)
            it.setArray(2, ids)
            it.setArray(3, ids)
            it.executeUpdate()
        }
    } finally {
        ids.free()
    }
}

private fun JdbcTransaction.readPendingChildAsks(parentAgentId: AgentId): List<BackendAskReceipt>? {
    val jdbc = connection.connection as Connection
    return jdbc.prepareStatement(
        """
        WITH parent AS (
            SELECT agent_id FROM agents WHERE agent_id = ?
        ), pending_entries AS (
            SELECT child.agent_id,
                   child.revert_clock,
                   ask.entry::text AS entry_json,
                   ask.entry_ord
            FROM parent p
            JOIN agents child ON child.parent_agent_id = p.agent_id
            JOIN LATERAL (
                SELECT c.payload
                FROM agent_commits c
                WHERE c.agent_id = child.agent_id
                  AND c.commit_type = 'Snapshot.AskUser'
                ORDER BY c.commit_index DESC, c.part_index DESC
                LIMIT 1
            ) latest ON TRUE
            CROSS JOIN LATERAL jsonb_array_elements(latest.payload->'entries') WITH ORDINALITY AS ask(entry, entry_ord)
            WHERE ${pendingAskEntryPredicateSql("ask.entry")}
        )
        SELECT pe.agent_id, pe.revert_clock, pe.entry_json
        FROM parent p
        LEFT JOIN pending_entries pe ON TRUE
        LEFT JOIN LATERAL (
            SELECT c.created_at
            FROM agent_commits c
            WHERE c.agent_id = pe.agent_id
            ORDER BY c.commit_index DESC, c.part_index DESC
            LIMIT 1
        ) activity ON pe.agent_id IS NOT NULL
        ORDER BY activity.created_at DESC NULLS LAST, pe.agent_id DESC, pe.entry_ord ASC
        """.trimIndent(),
    ).use { stmt ->
        stmt.setInt(1, parentAgentId.value)
        stmt.executeQuery().use result@{ rows ->
            if (!rows.next()) return@result null
            val receipts = mutableListOf<BackendAskReceipt>()
            do {
                val childId = rows.getInt(1)
                if (rows.wasNull()) continue
                val revertClock = RevertClock(rows.getLong(2))
                val entry = OpenAiJsonCodec.decodeFromString(AskUserEntry.serializer(), rows.getString(3))
                receipts += BackendAskReceipt(AgentId(childId), entry, revertClock)
            } while (rows.next())
            receipts
        }
    }
}
