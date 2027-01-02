package io.github.stream29.kodex.agentsession.postgres

import io.github.stream29.kodex.agentstorage.contract.AgentCallerVerifier
import io.github.stream29.kodex.agentstorage.contract.AgentDerivationSource
import io.github.stream29.kodex.agentstorage.contract.AgentWriteDenied
import io.github.stream29.kodex.agentstorage.contract.AgentAccessDecision
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead

import io.github.stream29.kodex.agentstorage.postgres.*
import io.github.stream29.kodex.eventbus.postgres.*

import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstorage.postgres.readAgentState
import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentruntime.contract.AgentRuntimeFactory
import io.github.stream29.kodex.agentsession.contract.getAgentAncestry
import io.github.stream29.kodex.agentruntime.contract.AgentRuntime
import io.github.stream29.kodex.agentsession.contract.AgentCatalogPage
import io.github.stream29.kodex.agentsession.contract.AgentCatalogQuery
import io.github.stream29.kodex.agentsession.contract.AgentForkCopy
import io.github.stream29.kodex.agentsession.contract.AgentNeighborhood
import io.github.stream29.kodex.agentsession.contract.AgentSnapshotReadScope
import io.github.stream29.kodex.agentsession.contract.BackendAskReceipt
import io.github.stream29.kodex.agentsession.contract.InitialInputWaitTimeout
import io.github.stream29.kodex.agentsession.contract.InteractiveControlAdmissionResult
import io.github.stream29.kodex.agentsession.contract.KodexSessionEntry
import io.github.stream29.kodex.agentsession.contract.KodexSessionRepository
import io.github.stream29.kodex.agentsession.contract.normalizeNonBlankName
import io.github.stream29.kodex.agentsession.contract.RunningSubagentsPreventDeletion
import io.github.stream29.kodex.agentsession.contract.SessionArchiveResult
import io.github.stream29.kodex.agentsession.contract.SessionCatalogSummary
import io.github.stream29.kodex.eventbus.contract.CatalogRefreshBus
import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.createRoot
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.get
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.insertChildWithRevertClock
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.isUnnamedRootEligibleForAutoTitle as isUnnamedRootEligibleForAutoTitleInTx
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.lockAgentForChildInsert
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.readRootName
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.readUnnamedRootRevertClock as readUnnamedRootRevertClockInTx
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.readAgentName
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.renameAgent as renameAgentInTx
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.renameRoot
import io.github.stream29.kodex.agentsession.postgres.PostgresAgentRecords.setDefaultRootName
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.sessioncatalog.contract.RootIndexFacts
import io.github.stream29.kodex.app.sessioncatalog.contract.owner
import io.github.stream29.kodex.app.sessioncatalog.contract.toIndexFacts
import io.github.stream29.kodex.eventbus.contract.DynamicEventErrorCode
import io.github.stream29.kodex.eventbus.contract.DynamicEventException
import io.github.stream29.kodex.identity.AgentAction
import io.github.stream29.kodex.identity.AgentScope
import io.github.stream29.kodex.identity.currentUser
import io.github.stream29.kodex.identity.originalAgentCaller
import io.github.stream29.kodex.identity.originalAgentCallerElement
import io.github.stream29.kodex.identity.reviewAgentAccess
import io.github.stream29.kodex.identity.userContextElement
import io.github.stream29.kodex.scheduler.postgres.hintCatalogAfterCommit
import io.github.stream29.kodex.agentstorage.postgres.acquireSessionTreeSharedLock
import io.github.stream29.kodex.agentstorage.postgres.enqueueAgentTurnWakeup
import io.github.stream29.kodex.eventbus.postgres.cancelScheduleJobsInOrder
import io.github.stream29.kodex.eventbus.postgres.normalizeToPostgresMicros
import io.github.stream29.kodex.eventbus.postgres.suspendTransactionRetryingDrift
import io.github.stream29.kodex.agentstorage.postgres.touchAgentTimestampsV34InTx
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Recorded
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.encodePayloadJson
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.postgres.AgentCommitsTable
import io.github.stream29.kodex.agentstorage.postgres.PostgresTransactionIsolation
import io.github.stream29.kodex.agentstorage.postgres.qualifiedPhysicalAgentCommits
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage
import io.github.stream29.kodex.agentstorage.postgres.agentSnapshotStorage
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.queryAgentCwd
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.ControlDeduplicationScope
import io.github.stream29.kodex.agentturn.contract.TurnControlJson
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin as cancelJobAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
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
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.anyFrom
import org.jetbrains.exposed.v1.core.max
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import java.sql.Connection
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random
import java.time.ZoneOffset
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlin.time.toJavaInstant

private val RepositoryLogger = KotlinLogging.logger {}

/** Non-sensitive per-request timing breakdown for [PostgresKodexSessionRepository.readRunningAgents]. */
public class RunningAgentsTiming {
    public var redisMs: Long = -1L
        internal set
    public var tenantFilterMs: Long = -1L
        internal set
    public var activeCount: Int = -1
        internal set
    public var failedStage: String? = null
        internal set
}

private fun initialCommandId(agentId: AgentId): String = "agent:${agentId.value}:initial"

public class PostgresKodexSessionRepository internal constructor(
    scope: CoroutineScope,
    private val database: PostgresDatabase,
    private val clock: Clock,
    private val runtimeFactory: AgentRuntimeFactory,
    override val turnStore: TurnStore,
    private val dispatcher: CoroutineDispatcher,
    private val catalogNotifier: CatalogRefreshBus,
    private val onDeleteInTransaction: (tx: JdbcTransaction, rootAgentId: AgentId) -> (suspend () -> Unit),
    private val onTreeDeleted: suspend (Set<AgentId>) -> Unit,
    private val publishCatalogOnDelete: Boolean,
) : KodexSessionRepository, CoroutineCloseable, CoroutineScope by scope {
    private val historyInvalidations = Channel<Unit>(Channel.CONFLATED)
    private val pendingHeads = ConcurrentHashMap<AgentId, TimelineHead>()
    private val activeHeadPublishers = ConcurrentHashMap.newKeySet<AgentId>()
    private val projections = PostgresSessionProjections(
        database = database,
        dispatcher = dispatcher,
        turnStore = turnStore,
        clock = clock,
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

    private suspend fun publishCommittedHead(agentId: AgentId, head: TimelineHead) {
        try {
            turnStore.publishHead(agentId, head)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            RepositoryLogger.warn(failure) { "Could not publish committed head $head for Agent $agentId." }
        }
    }

    /**
     * On-demand coalescing post-commit head dispatch for non-suspend storage callbacks (no idle
     * background worker or network I/O under `PostgresAgentStorage.publishMutex`).
     */
    private fun notifyCommittedHead(agentId: AgentId, head: TimelineHead) {
        pendingHeads.compute(agentId) { _, old ->
            if (old == null || head.revertClock.value > old.revertClock.value ||
                (head.revertClock == old.revertClock && head.headIndex > old.headIndex)
            ) head else old
        }
        if (!activeHeadPublishers.add(agentId)) return
        val started = runCatching {
            launch(Dispatchers.Default) {
                try {
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val next = pendingHeads[agentId] ?: break
                        publishCommittedHead(agentId, next)
                        if (pendingHeads.remove(agentId, next)) break
                    }
                } finally {
                    activeHeadPublishers.remove(agentId)
                    if (!isActive) {
                        pendingHeads.remove(agentId)
                    } else if (pendingHeads.containsKey(agentId)) {
                        pendingHeads[agentId]?.let { remaining -> notifyCommittedHead(agentId, remaining) }
                    }
                }
            }
        }
        if (started.isFailure) {
            activeHeadPublishers.remove(agentId)
            pendingHeads.remove(agentId)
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
                withContext(NonCancellable) {
                    pendingHeads.clear()
                    projections.markClosedLocked()
                }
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

    private suspend fun <T> dbProjectionWriteTransaction(block: JdbcTransaction.() -> T): T =
        database.suspendTransactionRetryingDrift(
            dispatcher = dispatcher,
            isolationSql = PostgresTransactionIsolation.ReadCommitted.sqlClause,
        ) {
            requireOpen()
            withProjectionChanges {
                block()
            }
        }

    private fun requireOpen() {
        check(!projections.closed && coroutineContext[Job]?.isActive == true) { "Session repository is closed" }
    }

    public override suspend fun getAgentRecord(agentId: AgentId): StoredAgent? = dbTransaction { get(agentId) }

    public override suspend fun currentRevertClock(agentId: AgentId): RevertClock? =
        dbTransaction {
            AgentsTable
                .select(AgentsTable.revertClock)
                .where { tenantAgent(agentId) }
                .singleOrNull()
                ?.get(AgentsTable.revertClock)
                ?.let { RevertClock(it) }
        }

    public override suspend fun readAgentState(agentId: AgentId): AgentState? =
        dbTransaction { (connection.connection as Connection).readAgentState(agentId) }

    public override suspend fun getAgentStorage(agentId: AgentId): KodexAgentStorage? =
        openAgentStorage(agentId) {}

    public override suspend fun <T> withAgentReadSnapshot(
        agentId: AgentId,
        block: suspend AgentSnapshotReadScope.() -> T,
    ): T? {
        val original = originalAgentCaller()
        val principal = userContextElement(currentUser()) + originalAgentCallerElement(original)
        val caller = currentCoroutineContext()[Job]
        return database.suspendTransaction(
            isolation = PostgresTransactionIsolation.RepeatableReadReadOnly,
            dispatcher = dispatcher,
        ) {
            requireOpen()
            if (reviewAgentTarget(agentId, AgentAction.History) !is AgentAccessDecision.Allowed) {
                return@suspendTransaction null
            }
            val tx = this
            // Exposed binds this transaction to the JDBC thread. Keep the suspending storage API
            // on that thread and propagate cancellation without inheriting the caller's dispatcher.
            runBlocking((caller ?: kotlin.coroutines.EmptyCoroutineContext) + principal) {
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
                            agentId, includeCompleted = true, completedLimit = null,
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
                notifyCommittedHead(record.agentId, head)
                if (record.parentAgentId != null) historyInvalidations.trySend(Unit)
            },
            onSessionGroupsChanged = { historyInvalidations.trySend(Unit) },
        )

    /** Reads direct neighbors without acquiring a session owner; null means the selected Agent is missing. */
    public suspend fun readAgentNeighborhood(
        agentId: AgentId,
        includeCompleted: Boolean = true,
        completedLimit: Int? = null,
        running: Set<AgentId> = emptySet(),
        includeChildren: Boolean = true,
    ): AgentNeighborhood? =
        dbTransaction { readAgentNeighborhood(agentId, includeCompleted, completedLimit, running, includeChildren) }

    /** Returns `true` if [agentId] exists and is a root Session Agent (`parent_agent_id IS NULL`). */
    public suspend fun isRootAgent(agentId: AgentId): Boolean =
        getAgentRecord(agentId)?.let { it.parentAgentId == null } == true

    public override suspend fun archiveSession(rootAgentId: AgentId): SessionArchiveResult? =
        projections.archiveSession(rootAgentId)

    public override suspend fun unarchiveSession(rootAgentId: AgentId): SessionArchiveResult? =
        projections.unarchiveSession(rootAgentId)

    private data class AdmissionTarget(
        val isRoot: Boolean,
        val revertClock: Long,
        val initialPayload: String?,
        val notAfterMs: Long?,
    )

    private data class CommittedInteractiveAdmission(
        val result: InteractiveControlAdmissionResult,
        val projectionHints: ProjectionCommitHintTargets?,
    )

    private suspend fun readAdmissionTarget(
        agentId: AgentId, steer: Boolean, action: AgentAction,
    ): AdmissionTarget? = withContext(dispatcher) {
        requireOpen()
        val sql = if (steer) {
            """
            SELECT a.parent_agent_id IS NULL, a.revert_clock, o.payload_json, o.not_after_ms
            FROM agents a
            JOIN users u ON u.user_id = a.owner_user_id AND u.tenant_id = a.tenant_id AND u.deleting_at IS NULL
            LEFT JOIN pg_wakeup_outbox o ON a.parent_agent_id IS NOT NULL
                AND o.agent_id = a.agent_id AND o.command_id = ?
            WHERE a.agent_id = ? AND ${agentScopeSql("a")}
            """.trimIndent()
        } else {
            """SELECT a.parent_agent_id IS NULL, a.revert_clock, NULL, NULL FROM agents a
               JOIN users u ON u.user_id = a.owner_user_id AND u.tenant_id = a.tenant_id AND u.deleting_at IS NULL
               WHERE a.agent_id = ? AND ${agentScopeSql("a")}"""
        }
        database.withCancelableConnection(
            dispatcher = dispatcher,
            prepare = { jdbc ->
                jdbc.prepareStatement(sql).use { stmt ->
                    if (steer) stmt.setString(1, initialCommandId(agentId))
                    stmt.setInt(if (steer) 2 else 1, agentId.value)
                    stmt.bindAgentScope(if (steer) 3 else 2, action)
                    stmt.executeQuery().use { rows ->
                        if (!rows.next()) null else AdmissionTarget(
                            rows.getBoolean(1), rows.getLong(2), rows.getString(3),
                            rows.getLong(4).takeUnless { rows.wasNull() },
                        )
                    }
                }
            },
            afterPrepare = { _, target -> target },
        )
    }

    private suspend fun AdmissionTarget.initialInputPending(agentId: AgentId): Boolean {
        val payload = initialPayload ?: return false
        // The worker can still enqueue at the exact deadline, even after losing its claim.
        if (notAfterMs != null && turnStore.currentTimeMs() > notAfterMs) return false
        val initial = try {
            TurnControlJson.decodeFromString(TurnControl.serializer(), payload)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return true
        }
        if (initial !is TurnControl.Steer || initial.commandId != initialCommandId(agentId) || initial.events.isEmpty()) {
            return true
        }
        if (initial.targetRevertClock?.let { it.value < revertClock } == true) return false
        return notAfterMs == null || !turnStore.hasControlAdmission(agentId, initial, ControlDeduplicationScope.System)
    }

    private suspend fun awaitInitialInput(agentId: AgentId, first: AdmissionTarget, timeout: Duration): Duration? {
        val start = TimeSource.Monotonic.markNow()
        val exists = withTimeoutOrNull(timeout) {
            var target = first
            var backoffMs = 10L
            while (target.initialInputPending(agentId)) {
                val remaining = timeout - start.elapsedNow()
                if (!remaining.isPositive()) return@withTimeoutOrNull null
                val pause = Random.nextLong(backoffMs, backoffMs * 2 + 1).milliseconds
                delay(minOf(pause, remaining))
                backoffMs = minOf(backoffMs * 2, 100L)
                target = readAdmissionTarget(agentId, steer = true, action = AgentAction.Control)
                    ?: return@withTimeoutOrNull false
            }
            true
        }
        currentCoroutineContext().ensureActive()
        requireOpen()
        if (exists == false) return null
        val remaining = timeout - start.elapsedNow()
        if (exists == null || !remaining.isPositive()) throw InitialInputWaitTimeout()
        return remaining
    }

    public override suspend fun admitInteractiveControl(
        agentId: AgentId,
        control: TurnControl,
        admitTimeout: Duration,
        admit: suspend () -> ControlAdmission,
    ): InteractiveControlAdmissionResult? {
        require(admitTimeout.isFinite() && admitTimeout.isPositive()) {
            "admitTimeout must be finite and positive: $admitTimeout"
        }
        val interactive = control is TurnControl.Steer || control is TurnControl.Resume
        val action = if (control is TurnControl.ReconfigureExecution) AgentAction.Configure else AgentAction.Control
        if (reviewAgentAccess(originalAgentCaller(), action) == AgentScope.None) return null
        val target = readAdmissionTarget(agentId, control is TurnControl.Steer, action) ?: return null
        // Never hold a membership lock while waiting for a child's initial command.
        val remaining = if (target.initialPayload == null) admitTimeout
            else awaitInitialInput(agentId, target, admitTimeout) ?: return null

        val rootRowLocked = target.isRoot && interactive
        currentCoroutineContext()[AgentCallerVerifier]?.verify?.invoke()
        val committed = withContext(dispatcher) {
            requireOpen()
            database.withCancelableConnection(
                dispatcher = dispatcher,
                prepare = prepare@{ jdbc ->
                    jdbc.autoCommit = false
                    jdbc.transactionIsolation = Connection.TRANSACTION_READ_COMMITTED
                    jdbc.lockAgentAccess(agentId, action) ?: return@prepare null
                    if (!rootRowLocked) return@prepare target.revertClock
                    jdbc.acquireSessionTreeSharedLock(agentId)
                    jdbc.prepareStatement(
                        "SELECT revert_clock FROM agents WHERE agent_id = ? AND parent_agent_id IS NULL FOR NO KEY UPDATE",
                    ).use { stmt ->
                        stmt.setInt(1, agentId.value)
                        stmt.executeQuery().use { rows -> if (rows.next()) rows.getLong(1) else null }
                    }
                },
                afterPrepare = { jdbc, revertClock ->
                    if (revertClock == null) {
                        jdbc.rollback()
                        null
                    } else {
                        val currentRevertClock = control.targetRevertClock?.let { it.value == revertClock } ?: true
                        val admission = withTimeout(remaining) {
                            database.withInteractivePhysicalAgentExistence(
                                agentId = agentId,
                                remainingBudget = remaining,
                                rootRowLocked = rootRowLocked,
                                connection = jdbc,
                                dispatcher = dispatcher,
                            ) {
                                currentCoroutineContext().ensureActive()
                                admit()
                            }
                        }
                        val unarchivedHints = if (
                            interactive && target.isRoot && rootRowLocked &&
                            admission == ControlAdmission.Accepted && currentRevertClock
                        ) {
                            jdbc.unarchiveLockedRootWithProjection(agentId, expectedRevertClock = revertClock)
                        } else {
                            null
                        }
                        jdbc.commit()
                        CommittedInteractiveAdmission(
                            result = InteractiveControlAdmissionResult(
                                admission = admission,
                                unarchivedSession = unarchivedHints != null,
                            ),
                            projectionHints = unarchivedHints,
                        )
                    }
                },
            )?.also { outcome ->
                val hints = outcome.projectionHints
                if (hints != null && !hints.isEmpty) {
                    database.offerProjectionCommitHintsAfterCommit(hints)
                }
            }
        }
        val result = committed?.result
        if (result?.unarchivedSession == true) {
            database.offerCatalogHintAfterCommit(CatalogHintKeys.rootLifecycle(agentId, 'r', 'a'))
            publishCatalogChange()
        }
        return result
    }

    public override suspend fun spawnSubagent(
        parentAgentId: AgentId,
        settings: KodexAgentSettings,
        initialMessage: StableUserMessage,
    ): StoredAgent? {
        currentCoroutineContext().ensureActive()
        val child = withContext(NonCancellable) {
            val (agent, head) = dbProjectionWriteTransaction { insertSubagent(parentAgentId, settings, initialMessage) }
                ?: return@withContext null
            publishCommittedHead(parentAgentId, head)
            agent
        } ?: return null
        publishCatalogChange()
        return child
    }

    /**
     * @return the inserted child and parent head, or `null` only before the first write when
     * [parentAgentId] is missing under the tree lock.
     */
    private fun JdbcTransaction.insertSubagent(
        parentAgentId: AgentId,
        settings: KodexAgentSettings,
        initialMessage: StableUserMessage,
    ): Pair<StoredAgent, TimelineHead>? {
        assertNoProjectionLaneLocked("insertSubagent")
        val owner = lockAgentAccess(parentAgentId, AgentAction.Derive) ?: return null
        val (parent, parentClock) = lockAgentForChildInsert(parentAgentId) ?: return null
        val beforeParent = captureAgentDurableSnapshot(parentAgentId)
        if (beforeParent.durableVersion == Long.MAX_VALUE) {
            throw DynamicEventException(
                DynamicEventErrorCode.GenerationExhausted,
                "Agent $parentAgentId durable_version is exhausted.",
            )
        }
        Math.incrementExact(beforeParent.childCount)
        val maxIndex = AgentCommitsTable.commitIndex.max()
        val parentHead = AgentCommitsTable.select(maxIndex)
            .where { AgentCommitsTable.agentId eq parentAgentId.value }.single()[maxIndex]
        checkNotNull(parentHead) { "Parent Agent $parentAgentId is not initialized." }
        val parentCommitIndex = Math.incrementExact(parentHead)
        val (agent, childRevertClock) = insertChildWithRevertClock(
            parent.agentId,
            parent.rootAgentId,
            settings.cwd,
            settings.runner.providerConfig,
            agentName = settings.name,
            owner = owner,
        )
        val timestamp = clock.now().normalizeToPostgresMicros()
        val jdbc = connection.connection as Connection
        val physicalCommitsTable = qualifiedPhysicalAgentCommits(database.schema)
        val pgTimestamp = timestamp.toJavaInstant().atOffset(ZoneOffset.UTC)
        fun append(id: AgentId, index: Long, commit: AgentCommit) {
            jdbc.prepareStatement(
                """
                INSERT INTO $physicalCommitsTable (
                    agent_id, commit_index, part_index, commit_type, created_at, payload
                ) VALUES (?, ?, 0, ?, ?, ?::jsonb)
                """.trimIndent(),
            ).use { stmt ->
                stmt.setInt(1, id.value)
                stmt.setLong(2, index)
                stmt.setString(3, commit.commitType.wireName)
                stmt.setObject(4, pgTimestamp)
                stmt.setString(5, commit.encodePayloadJson())
                check(stmt.executeUpdate() == 1) {
                    "Physical INSERT INTO $physicalCommitsTable failed for agent=${id.value}, index=$index."
                }
            }
            touchAgentTimestampsV34InTx(id, index, timestamp)
        }
        append(agent.agentId, 1L, settings)
        append(parentAgentId, parentCommitIndex,
            IndexEvent.NoSteer.SubagentCreated(agent.agentId, settings.name.orEmpty(), initialMessage.content.filterIsInstance<io.github.stream29.kodex.openai.ContentItem.InputText>().joinToString("\n") { it.text }),
        )
        incrementLockedParentChildCountInTx(parentAgentId, expectedChildCount = beforeParent.childCount)
        val parentDelta = checkNotNull(
            settleAgentDurableProjectionInTx(
                agentId = parentAgentId,
                before = beforeParent,
                initialCreation = false,
            ),
        ) { "Expected durable projection delta for parent Agent $parentAgentId after spawning ${agent.agentId}." }
        val childDelta = checkNotNull(
            settleAgentDurableProjectionInTx(
                agentId = agent.agentId,
                before = null,
                initialCreation = true,
            ),
        ) { "Expected initial durable projection delta for spawned child Agent ${agent.agentId}." }
        enqueueAgentTurnWakeup(agent.agentId, TurnControl.Steer(
            initialCommandId(agent.agentId),
            childRevertClock,
            listOf(initialMessage),
        ))
        val changes = currentProjectionChanges()
        changes.record(parentDelta.toProjectionChange())
        changes.record(childDelta.toProjectionChange())
        hintCatalogAfterCommit(CatalogHintKeys.agentHistory(parentAgentId))
        return agent to TimelineHead(parentClock, parentCommitIndex)
    }

    public override suspend fun listEntries(includeArchived: Boolean): List<KodexSessionEntry> =
        projections.listEntries(includeArchived)

    public override suspend fun listSessionSummaries(includeArchived: Boolean): List<SessionCatalogSummary> =
        projections.listSessionSummaries(includeArchived)

    public override suspend fun listAgents(query: AgentCatalogQuery): AgentCatalogPage = projections.listAgents(query)

    public override suspend fun getEntry(rootAgentId: AgentId): KodexSessionEntry =
        projections.getEntry(rootAgentId)

    public suspend fun readRootLifecycle(rootAgentId: AgentId): SessionLifecycle = dbTransaction {
        val row = AgentsTable
            .select(AgentsTable.sessionType, AgentsTable.archivedAt)
            .where { tenantAgent(rootAgentId) }
            .singleOrNull()
        requireNotNull(row) { "Session $rootAgentId does not exist." }
        val type = PostgresSessionType.fromWireName(row[AgentsTable.sessionType])
        require(type != PostgresSessionType.Subagent) {
            "Agent $rootAgentId is a child agent, not a root Session."
        }
        type.rootLifecycle(row[AgentsTable.archivedAt])
    }

    public suspend fun readRunningAgents(
        agentIds: Collection<AgentId>? = null,
        timing: RunningAgentsTiming? = null,
    ): Set<AgentId> {
        suspend fun visibleIds(ids: Collection<AgentId>): Set<AgentId> {
            if (ids.isEmpty()) {
                timing?.tenantFilterMs = 0L
                return emptySet()
            }
            val filterStart = TimeSource.Monotonic.markNow()
            return try {
                dbTransaction {
                    AgentsTable.select(AgentsTable.agentId).where {
                        visibleAgents(AgentAction.ListAgents) and (AgentsTable.agentId eq anyFrom(ids.map { it.value }))
                    }.mapTo(hashSetOf()) { AgentId(it[AgentsTable.agentId]) }
                }
            } catch (failure: Throwable) {
                timing?.failedStage = "running_tenant_filter"
                throw failure
            } finally {
                timing?.tenantFilterMs = filterStart.elapsedNow().inWholeMilliseconds
            }
        }

        originalAgentCaller()
        // For an unbounded request intersect the small active index, not the entire Agent history.
        val targets = if (agentIds == null) null else visibleIds(agentIds)
        val redisStart = TimeSource.Monotonic.markNow()
        val active = try {
            projections.runningAgents(targets)
        } catch (failure: Throwable) {
            timing?.redisMs = redisStart.elapsedNow().inWholeMilliseconds
            timing?.failedStage = "running_redis"
            throw failure
        }
        timing?.redisMs = redisStart.elapsedNow().inWholeMilliseconds
        val visible = if (targets == null) visibleIds(active) else active
        timing?.activeCount = visible.size
        return visible
    }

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
            dbProjectionWriteTransaction { renameAgentInTx(agentId, trimmed) }
            publishCatalogChange()
        }
    }

    public override suspend fun renameSession(rootAgentId: AgentId, name: String) {
        val trimmed = requireNotNull(normalizeNonBlankName(name)) { "Session name must not be blank." }
        withContext(NonCancellable) {
            dbProjectionWriteTransaction { renameRoot(rootAgentId, trimmed) }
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
            dbProjectionWriteTransaction { setDefaultRootName(rootAgentId, trimmed, expectedRevertClock) }
                .also { if (it) publishCatalogChange() }
        }
    }

    public override suspend fun create(
        cwd: AgentCwd,
        providerConfig: LlmConfig,
        name: String?,
    ): AgentId = projections.withLockOnDispatcher {
        requireOpen()
        val source = currentCoroutineContext()[AgentDerivationSource]
        val id = database.transaction(isolation = PostgresTransactionIsolation.ReadCommitted) {
            withProjectionChanges {
                val owner = originalAgentCaller()
                if (source == null) lockActiveUser()
                else lockAgentAccess(source.agentId, AgentAction.Derive) ?: throw AgentWriteDenied()
                createRoot(cwd, Recorded.Current(providerConfig), name, owner)
            }
        }
        publishCatalogChange()
        id
    }

    public override suspend fun createAgentFork(
        sourceAgentId: AgentId,
        untilExclusive: Long?,
        expectedRevertClock: RevertClock?,
    ): AgentForkCopy? {
        val outcome = database.suspendTransactionRetryingDrift(
            dispatcher = dispatcher,
            isolationSql = PostgresTransactionIsolation.ReadCommitted.sqlClause,
        ) {
            requireOpen()
            withProjectionChanges {
                executeAgentForkInTransaction(
                    sourceAgentId = sourceAgentId,
                    readSourceTurnState = { turnStore.getTurnState(sourceAgentId) },
                    untilExclusive = untilExclusive,
                    expectedRevertClock = expectedRevertClock,
                    timestamp = clock.now(),
                )
            }
        } ?: return null
        withContext(NonCancellable) {
            publishCommittedHead(outcome.targetAgent, outcome.finalHead)
        }
        publishCatalogChange()
        return AgentForkCopy(outcome.targetAgent, outcome.boundarySettings)
    }

    public override suspend fun newRuntime(agentId: AgentId): AgentRuntime? {
        val record = getAgentRecord(agentId) ?: return null
        return try {
            runtimeFactory.create(
                storage = openStorage(record, ::requireOpen),
                isSubagent = record.parentAgentId != null,
                loadAgentPath = this::getAgentAncestry,
                readAgentState = ::readAgentState,
            )
        } catch (_: NoSuchElementException) {
            null
        }
    }

    public override suspend fun delete(rootAgentId: AgentId): Boolean {
        val caller = currentCoroutineContext()
        // Once deletion commits, a concurrent lease holder cannot advance the deleted
        // durable frontier. Check running descendants under the same membership lock.
        return withContext(NonCancellable) {
            val (agentIds, notify) = dbProjectionWriteTransaction {
                // Take a fresh statement snapshot after waiting for the tree lock.
                assertNoProjectionLaneLocked("delete")
                val owner = lockAgentAccess(rootAgentId, AgentAction.Control) ?: return@dbProjectionWriteTransaction null
                acquireSessionTreeExclusiveLock(rootAgentId)
                val agentIds = collectTreeAgentIds(rootAgentId)
                if (agentIds.isEmpty()) return@dbProjectionWriteTransaction null
                lockTreeDeletionMembers(agentIds)
                val lockedRoot = captureAgentDurableSnapshot(rootAgentId).toDurableAgentState()
                check(lockedRoot.identity.isRoot) {
                    "Expected locked root Agent $rootAgentId during deletion, found ${lockedRoot.identity}."
                }
                check(lockedRoot.identity.tenantId == owner.tenantId && lockedRoot.identity.ownerUserId == owner.userId) {
                    "Root Agent $rootAgentId owner mismatch during deletion."
                }
                val previousRootIndexFacts = checkNotNull(lockedRoot.toIndexFacts() as? RootIndexFacts) {
                    "Expected RootIndexFacts for root Agent $rootAgentId during deletion."
                }
                val oldLifecycleCode = CatalogHintKeys.lifecycleCode(previousRootIndexFacts.lifecycleKind)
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
                hintCatalogAfterCommit(
                    CatalogHintKeys.deletedRoot(
                        owner.tenantId, owner.userId, rootAgentId, oldLifecycleCode, scheduleIds.isNotEmpty(),
                    ),
                )
                for (descendant in children) {
                    hintCatalogAfterCommit(CatalogHintKeys.deletedAgent(owner.tenantId, owner.userId, descendant))
                }
                check(AgentsTable.deleteWhere { tenantAgent(rootAgentId) } == 1)
                currentProjectionChanges().recordTreeRemoved(
                    owner = lockedRoot.identity.owner,
                    rootAgentId = rootAgentId,
                    previousRootIndexFacts = previousRootIndexFacts,
                )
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

private fun Connection.unarchiveLockedRootWithProjection(
    agentId: AgentId,
    expectedRevertClock: Long,
): ProjectionCommitHintTargets? {
    assertNoProjectionLaneLocked("admitInteractiveControl.unarchive")
    val beforeSnapshot = captureAgentDurableSnapshot(agentId)
    val before = beforeSnapshot.toDurableAgentState()
    if (!before.identity.isRoot || before.head.revertClock.value != expectedRevertClock) return null
    if (before.lifecycle !is SessionLifecycle.Archived) return null
    val expected = checkNotNull(
        advanceDurableStateOrThrow(
            previous = before,
            candidate = before.copy(lifecycle = SessionLifecycle.Active),
        ),
    )
    val updated = prepareStatement(
        """
        UPDATE agents
        SET session_type = 'Root.Active',
            archived_at = NULL,
            durable_version = ?
        WHERE agent_id = ?
          AND parent_agent_id IS NULL
          AND session_type = 'Root.Archived'
          AND revert_clock = ?
          AND durable_version = ?
          AND current_setting('transaction_isolation') = 'read committed'
        """.trimIndent(),
    ).use { stmt ->
        stmt.setLong(1, expected.durableVersion)
        stmt.setInt(2, agentId.value)
        stmt.setLong(3, expectedRevertClock)
        stmt.setLong(4, before.durableVersion)
        stmt.executeUpdate()
    }
    check(updated == 1) {
        "Failed to auto-unarchive locked root Agent $agentId at durable_version=${before.durableVersion} (updated=$updated)."
    }
    return withProjectionChanges { changes ->
        changes.recordAgentUpsert(
            identity = expected.identity,
            previousIndexFacts = before.toIndexFacts(),
            durable = expected,
            committedTurnClock = beforeSnapshot.committedTurnClock,
        )
        changes.flush()
        changes.flushedHintTargets
    }
}

private fun JdbcTransaction.incrementLockedParentChildCountInTx(
    parentAgentId: AgentId,
    expectedChildCount: Long,
) {
    val jdbc = connection.connection as Connection
    val updated = jdbc.prepareStatement(
        """
        UPDATE agents
        SET child_count = child_count + 1
        WHERE agent_id = ?
          AND child_count = ?
          AND current_setting('transaction_isolation') = 'read committed'
        """.trimIndent(),
    ).use { stmt ->
        stmt.setInt(1, parentAgentId.value)
        stmt.setLong(2, expectedChildCount)
        stmt.executeUpdate()
    }
    check(updated == 1) {
        "Failed to increment child_count for locked parent Agent $parentAgentId from $expectedChildCount (updated=$updated)."
    }
}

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

private fun JdbcTransaction.collectTreeAgentIds(rootAgentId: AgentId): Set<AgentId> {
    val jdbc = connection.connection as Connection
    val agentIds = LinkedHashSet<AgentId>()

    jdbc.prepareStatement(
        """
        WITH RECURSIVE target AS (
            SELECT agent_id, parent_agent_id IS NULL AS is_root FROM agents WHERE agent_id = ? AND tenant_id = ?
        ), descendants(agent_id) AS (
            SELECT a.agent_id FROM agents a JOIN target t ON a.parent_agent_id = t.agent_id
            WHERE t.is_root
            UNION ALL
            SELECT a.agent_id FROM agents a JOIN descendants d ON a.parent_agent_id = d.agent_id
        )
        SELECT agent_id, is_root FROM target
        UNION ALL
        SELECT agent_id, NULL::boolean FROM descendants
        ORDER BY agent_id ASC
        """.trimIndent(),
    ).use { stmt ->
        stmt.setInt(1, rootAgentId.value)
        stmt.setString(2, currentUser().tenantId.value)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val id = AgentId(rs.getInt(1))
                if (id == rootAgentId) {
                    val isRoot = rs.getBoolean(2)
                    check(!rs.wasNull())
                    if (!isRoot) throw SessionNotFound()
                }
                agentIds += id
            }
        }
    }
    if (agentIds.isNotEmpty()) check(rootAgentId in agentIds)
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

private fun JdbcTransaction.removeEventListeners(agents: Set<AgentId>) {
    if (agents.isEmpty()) return
    val jdbc = connection.connection as Connection
    val ids = jdbc.createArrayOf("integer", agents.map { it.value }.toTypedArray())
    try {
        jdbc.prepareStatement(
            """WITH targets AS (
                   SELECT event_id
                   FROM pending_events
                   WHERE payload IS NULL AND listeners && ? AND tenant_id = ?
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
            it.setString(2, currentUser().tenantId.value)
            it.setArray(3, ids)
            it.setArray(4, ids)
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
            SELECT agent_id FROM agents WHERE agent_id = ? AND ${agentScopeSql("")}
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
        stmt.bindAgentScope(2, AgentAction.Ask)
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
