package io.github.stream29.kodex.agentstorage.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableError
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserAnswer
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserCancellation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserCancellationReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ExecutionFrontierKind
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableMessageCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.decodePayloadJson
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.determineExecutionFrontierKind
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.encodePayloadJson
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.pendingFrontierKind
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.stateFrontierKind
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwaitRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.completionScopeKey
import io.github.stream29.kodex.agentstorage.contract.AgentAlreadyCompletedException
import io.github.stream29.kodex.agentstorage.contract.AskUserAlreadyAnswered
import io.github.stream29.kodex.agentstorage.contract.AskUserAlreadyCancelled
import io.github.stream29.kodex.agentstorage.contract.AskUserEntryNotFound
import io.github.stream29.kodex.agentstorage.contract.MainTrackCommitIndex
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.MutableObservableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.PendingRecordMismatchException
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.TerminalCompletionPreemptedException
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.WorkIntervalRange
import io.github.stream29.kodex.agentstorage.contract.WorkIntervalSummary
import io.github.stream29.kodex.agentstorage.contract.validateCommitBatch
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.awaitTimeoutCommandId
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.outboxReadyChannel
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlJson
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.between
import org.jetbrains.exposed.v1.core.coalesce
import org.jetbrains.exposed.v1.core.count
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.inSubQuery
import org.jetbrains.exposed.v1.core.intLiteral
import org.jetbrains.exposed.v1.core.max
import org.jetbrains.exposed.v1.core.notInList
import org.jetbrains.exposed.v1.core.vendors.ForUpdateOption
import org.jetbrains.exposed.v1.core.wrapAsExpression
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.update
import java.sql.Connection
import kotlin.time.Clock
import kotlin.time.Instant

private data class WriteOutcome<T>(
    val head: TimelineHead?,
    val result: T,
    val catalogChanged: Boolean = false,
    val changedTypes: Set<AgentCommitType>? = null,
)
private data class LockedAgentRow(
    val revertClock: RevertClock,
    val turnClock: TurnClock,
    val isRoot: Boolean,
    val completed: Boolean,
    val frontierKind: ExecutionFrontierKind,
    val lastErrorTurnClock: TurnClock?,
    val hasPendingAsk: Boolean,
)

private data class BatchProjection(
    val frontierKind: ExecutionFrontierKind,
    val lastErrorTurnClock: TurnClock?,
    val hasPendingAsk: Boolean,
)

private data class RawIndexedCommitRow(
    val index: Int,
    val ordinal: Int,
    val wireType: String,
    val payloadJson: String,
    val createdAt: Instant,
)

private val MaxCommitIndexExpr = AgentCommitsTable.commitIndex.max()
private val CoalescedMaxCommitIndexExpr = coalesce(MaxCommitIndexExpr, intLiteral(-1))
private val CountCommitIndexExpr = AgentCommitsTable.commitIndex.count()

/**
 * Correlated scalar subquery `(SELECT COALESCE(MAX(commit_index), -1) FROM agent_commits WHERE agent_id = agents.agent_id)`
 * so PostgreSQL executes a single O(log N) backward B-tree extremum lookup instead of scanning all commit entries.
 */
public fun correlatedLatestCommitIndexExpression(): org.jetbrains.exposed.v1.core.Expression<Int?> =
    wrapAsExpression<Int>(
        AgentCommitsTable
            .select(CoalescedMaxCommitIndexExpr)
            .where { AgentCommitsTable.agentId eq AgentsTable.agentId },
    )

private val NonMainTrackWireTypes = AgentCommitType.NonMainTrackTypes.map { it.wireName }
private val StateHistoryWireTypes = AgentCommitType.StateHistoryTypes.map { it.wireName }

private fun JdbcTransaction.readTimelineHeadFor(sqlAgentId: Int): TimelineHead {
    val latestExpr = correlatedLatestCommitIndexExpression()
    val row = AgentsTable
        .select(latestExpr, AgentsTable.cacheNonce)
        .where { AgentsTable.agentId eq sqlAgentId }
        .single()
    return TimelineHead(
        revertClock = RevertClock(row[AgentsTable.cacheNonce]),
        headIndex = row[latestExpr] ?: -1,
    )
}

private fun JdbcTransaction.lockAgentRow(sqlAgentId: Int): LockedAgentRow {
    val row = AgentsTable
        .select(
            AgentsTable.cacheNonce,
            AgentsTable.turnClock,
            AgentsTable.parentAgentId,
            AgentsTable.completionStatus,
            AgentsTable.frontierKind,
            AgentsTable.lastErrorTurnClock,
            AgentsTable.hasPendingAsk,
        )
        .where { AgentsTable.agentId eq sqlAgentId }
        // Compatible with FK key-share locks taken by outbox inserts.
        .forUpdate(ForUpdateOption.PostgreSQL.ForNoKeyUpdate())
        .single()
    return LockedAgentRow(
        revertClock = RevertClock(row[AgentsTable.cacheNonce]),
        turnClock = TurnClock(row[AgentsTable.turnClock]),
        isRoot = row[AgentsTable.parentAgentId] == null,
        completed = row[AgentsTable.completionStatus] != null,
        frontierKind = ExecutionFrontierKind.fromWireName(row[AgentsTable.frontierKind]),
        lastErrorTurnClock = row[AgentsTable.lastErrorTurnClock]?.let(::TurnClock),
        hasPendingAsk = row[AgentsTable.hasPendingAsk],
    )
}

internal fun tailUnsafe(sqlAgentId: Int): Int =
    AgentCommitsTable
        .select(MaxCommitIndexExpr)
        .where { AgentCommitsTable.agentId eq sqlAgentId }
        .singleOrNull()
        ?.get(MaxCommitIndexExpr) ?: -1

internal fun latestSnapshot(sqlAgentId: Int, type: AgentCommitType): AgentCommit? =
    AgentCommitsTable.select(AgentCommitsTable.payloadJson)
        .where { (AgentCommitsTable.agentId eq sqlAgentId) and (AgentCommitsTable.type eq type.wireName) }
        .orderBy(AgentCommitsTable.commitIndex to SortOrder.DESC, AgentCommitsTable.ordinal to SortOrder.DESC)
        .limit(1)
        .singleOrNull()
        ?.let { type.decodePayloadJson(it[AgentCommitsTable.payloadJson], OpenAiJsonCodec) }

internal fun latestStateHistoryCommit(sqlAgentId: Int): Pair<Int, AgentCommitType>? =
    AgentCommitsTable
        .select(AgentCommitsTable.commitIndex, AgentCommitsTable.type)
        .where { (AgentCommitsTable.agentId eq sqlAgentId) and (AgentCommitsTable.type inList StateHistoryWireTypes) }
        .orderBy(AgentCommitsTable.commitIndex to SortOrder.DESC, AgentCommitsTable.ordinal to SortOrder.DESC)
        .limit(1)
        .singleOrNull()
        ?.let { it[AgentCommitsTable.commitIndex] to AgentCommitType.fromWireName(it[AgentCommitsTable.type]) }

internal fun latestPendingSnapshotWithIndex(sqlAgentId: Int): Pair<Int, List<PendingRecord>>? =
    AgentCommitsTable
        .select(AgentCommitsTable.commitIndex, AgentCommitsTable.payloadJson)
        .where {
            (AgentCommitsTable.agentId eq sqlAgentId) and
                (AgentCommitsTable.type eq AgentCommitType.UnstableSnapshot.wireName)
        }
        .orderBy(AgentCommitsTable.commitIndex to SortOrder.DESC, AgentCommitsTable.ordinal to SortOrder.DESC)
        .limit(1)
        .singleOrNull()
        ?.let { row ->
            val snapshot = AgentCommitType.UnstableSnapshot.decodePayloadJson(
                row[AgentCommitsTable.payloadJson],
                OpenAiJsonCodec,
            ) as UnstableSnapshot
            row[AgentCommitsTable.commitIndex] to snapshot.events
        }

internal fun latestAskUserEntries(sqlAgentId: Int): List<AskUserEntry> =
    (latestSnapshot(sqlAgentId, AgentCommitType.AskUserSnapshot) as? AskUserSnapshot)?.entries.orEmpty()

private fun computeBatchProjection(
    sqlAgentId: Int,
    locked: LockedAgentRow,
    commitIndex: Int,
    commits: List<AgentCommit>,
): BatchProjection {
    val batchAsk = commits.filterIsInstance<AskUserSnapshot>().lastOrNull()
    val nextHasPendingAsk = batchAsk?.entries?.any { it.isPending } ?: locked.hasPendingAsk

    val batchStateType = commits.lastOrNull { it.commitType in AgentCommitType.StateHistoryTypes }?.commitType
    val batchPending = commits.filterIsInstance<UnstableSnapshot>().lastOrNull()

    val (nextFrontier, nextLastErrorTurnClock) = when {
        batchStateType == null && batchPending == null ->
            locked.frontierKind to locked.lastErrorTurnClock

        batchStateType != null && batchPending != null -> {
            val kind = determineExecutionFrontierKind(
                stateIndex = commitIndex,
                stateType = batchStateType,
                pendingIndex = commitIndex,
                pending = batchPending.events,
            )
            kind to locked.turnClock.takeIf { kind == ExecutionFrontierKind.Error }
        }

        batchStateType != null -> {
            if (batchStateType == AgentCommitType.Error) {
                ExecutionFrontierKind.Error to locked.turnClock
            } else if (locked.frontierKind.isPending) {
                locked.frontierKind to null
            } else if (locked.frontierKind == ExecutionFrontierKind.Error) {
                val priorPending = latestPendingSnapshotWithIndex(sqlAgentId)
                val kind = determineExecutionFrontierKind(
                    stateIndex = commitIndex,
                    stateType = batchStateType,
                    pendingIndex = priorPending?.first,
                    pending = priorPending?.second.orEmpty(),
                )
                kind to null
            } else {
                stateFrontierKind(batchStateType) to null
            }
        }

        else -> {
            val events = checkNotNull(batchPending).events
            if (events.isNotEmpty()) {
                pendingFrontierKind(events) to null
            } else if (locked.frontierKind.isPending) {
                val priorState = latestStateHistoryCommit(sqlAgentId)
                val kind = determineExecutionFrontierKind(
                    stateIndex = priorState?.first,
                    stateType = priorState?.second,
                    pendingIndex = commitIndex,
                    pending = emptyList(),
                )
                // Re-exposing an older Error by clearing orphan pending must clear last_error_turn_clock.
                kind to null
            } else {
                locked.frontierKind to locked.lastErrorTurnClock
            }
        }
    }

    return BatchProjection(
        frontierKind = nextFrontier,
        lastErrorTurnClock = nextLastErrorTurnClock,
        hasPendingAsk = nextHasPendingAsk,
    )
}

private fun <T> JdbcTransaction.appendBatch(
    sqlAgentId: Int,
    locked: LockedAgentRow,
    commitIndex: Int,
    commits: List<AgentCommit>,
    timestamp: Instant,
    result: T,
    clearArchivedAt: Boolean = false,
): WriteOutcome<T> {
    validateCommitBatch(commits)
    val projection = computeBatchProjection(sqlAgentId, locked, commitIndex, commits)
    val encoded = commits.map { it.commitType.wireName to it.encodePayloadJson(OpenAiJsonCodec) }
    AgentCommitsTable.batchInsert(encoded.withIndex().asIterable(), shouldReturnGeneratedValues = false) { row ->
        this[AgentCommitsTable.agentId] = sqlAgentId
        this[AgentCommitsTable.commitIndex] = commitIndex
        this[AgentCommitsTable.ordinal] = row.index
        this[AgentCommitsTable.type] = row.value.first
        this[AgentCommitsTable.createdAt] = timestamp
        this[AgentCommitsTable.payloadJson] = row.value.second
    }
    val settings = commits.filterIsInstance<KodexAgentSettings>().singleOrNull()
    val projectionChanged = projection.frontierKind != locked.frontierKind ||
        projection.lastErrorTurnClock != locked.lastErrorTurnClock ||
        projection.hasPendingAsk != locked.hasPendingAsk
    if (settings != null || projectionChanged) {
        AgentsTable.update({ AgentsTable.agentId eq sqlAgentId }) {
            if (settings != null) {
                it[cwdEnvironment] = settings.cwd.environmentId
                it[cwdPath] = settings.cwd.path
                it[providerConfig] = settings.runner.providerConfig
            }
            if (projectionChanged) {
                it[frontierKind] = projection.frontierKind.wireName
                it[lastErrorTurnClock] = projection.lastErrorTurnClock?.value
                it[hasPendingAsk] = projection.hasPendingAsk
            }
        }
    }
    if (locked.isRoot) appendSessionCatalog(sqlAgentId, commitIndex, timestamp, settings, clearArchivedAt = clearArchivedAt)
    return WriteOutcome(
        TimelineHead(locked.revertClock, commitIndex),
        result,
        catalogChanged = locked.isRoot,
        changedTypes = commits.mapTo(mutableSetOf()) { it.commitType },
    )
}

private fun JdbcTransaction.cancelPendingAskUsersLocked(
    sqlAgentId: Int,
    locked: LockedAgentRow,
    reason: AskUserCancellationReason,
    timestamp: Instant,
): WriteOutcome<List<AskUserEntry>> {
    val cancellation = AskUserCancellation(reason, timestamp)
    val cancelled = mutableListOf<AskUserEntry>()
    val updated = latestAskUserEntries(sqlAgentId).map { entry ->
        if (entry.isPending) entry.copy(cancelled = cancellation).also { cancelled.add(it) } else entry
    }
    if (cancelled.isEmpty()) return WriteOutcome(head = null, result = emptyList())
    return appendBatch(sqlAgentId, locked, nextIndex(tailUnsafe(sqlAgentId)), listOf(AskUserSnapshot(updated)), timestamp, cancelled)
}

/**
 * Locks [agentId]'s timeline and cancels its pending AskUsers inside the caller's transaction.
 * Returns the newly cancelled entries; an empty list means no snapshot was appended.
 * The caller owns commit/rollback and must publish the changed head only after commit.
 */
public fun JdbcTransaction.cancelPendingAskUsersInTransaction(
    agentId: AgentId,
    reason: AskUserCancellationReason,
    timestamp: Instant = Clock.System.now(),
): List<AskUserEntry> =
    cancelPendingAskUsersLocked(agentId.value, lockAgentRow(agentId.value), reason, timestamp).result

/**
 * PostgreSQL-backed [MutableObservableKodexAgentStorage] for one [agentId].
 *
 * Writers serialize on the agent row across handles and backend instances. The turn frontier
 * excludes non-main-track commits; allocation always uses the head of the whole timeline.
 *
 * [onHistoryChanged] runs after commit and after publishing observable state, for appends and
 * reverts (which always change the generation). It receives changed types or `null` for a revert.
 * [onSessionGroupsChanged] has the same after-commit boundary and is called only for roots
 * with a catalog change; the set reports affected `(environmentId, cwd)` group keys.
 */
public class PostgresAgentStorage private constructor(
    private val database: PostgresDatabase,
    public override val agentId: AgentId,
    private val dispatcher: CoroutineDispatcher,
    private val requireAccess: () -> Unit,
    private val onHistoryChanged: ((Set<AgentCommitType>?) -> Unit)?,
    private val onSessionGroupsChanged: ((Set<AgentCwd>) -> Unit)?,
    initialHead: TimelineHead,
) : MutableObservableKodexAgentStorage {
    public constructor(
        database: PostgresDatabase,
        agentId: AgentId,
        dispatcher: CoroutineDispatcher = database.ioDispatcher,
        requireAccess: () -> Unit = {},
        onHistoryChanged: ((Set<AgentCommitType>?) -> Unit)? = null,
        onSessionGroupsChanged: ((Set<AgentCwd>) -> Unit)? = null,
    ) : this(
        database = database,
        agentId = agentId.also { require(it.value >= 0) { "Agent ID must be non-negative: $it" } },
        dispatcher = dispatcher,
        requireAccess = requireAccess,
        onHistoryChanged = onHistoryChanged,
        onSessionGroupsChanged = onSessionGroupsChanged,
        initialHead = database.transaction { readTimelineHeadFor(agentId.value) },
    )

    public companion object {
        /**
         * Opens a [PostgresAgentStorage] for [agentId] without blocking the caller thread, reading
         * initial timeline metadata via [PostgresDatabase.suspendTransaction].
         */
        public suspend fun open(
            database: PostgresDatabase,
            agentId: AgentId,
            dispatcher: CoroutineDispatcher = database.ioDispatcher,
            requireAccess: () -> Unit = {},
            onHistoryChanged: ((Set<AgentCommitType>?) -> Unit)? = null,
            onSessionGroupsChanged: ((Set<AgentCwd>) -> Unit)? = null,
        ): PostgresAgentStorage {
            require(agentId.value >= 0) { "Agent ID must be non-negative: $agentId" }
            val initialHead = database.suspendTransaction(dispatcher) {
                requireAccess()
                readTimelineHeadFor(agentId.value)
            }
            return PostgresAgentStorage(
                database = database,
                agentId = agentId,
                dispatcher = dispatcher,
                requireAccess = requireAccess,
                onHistoryChanged = onHistoryChanged,
                onSessionGroupsChanged = onSessionGroupsChanged,
                initialHead = initialHead,
            )
        }
    }

    private val sqlAgentId: Int = agentId.value
    private val wakeupChannel = outboxReadyChannel(database.config.schema)
    private val publishMutex = Mutex()
    private val observableTail = MutableStateFlow(initialHead.headIndex)
    private val observableNonce = MutableStateFlow(initialHead.revertClock.value)
    public override val latestIndexFlow: StateFlow<Int> = observableTail.asStateFlow()
    public override val cacheNonce: StateFlow<Long> = observableNonce.asStateFlow()

    private fun publishTimelineHead(head: TimelineHead) {
        observableNonce.value = head.revertClock.value
        observableTail.value = head.headIndex
    }

    /** Refreshes the published tail and nonce from PostgreSQL without emitting a timeline callback. */
    public suspend fun refreshObservableState() {
        publishMutex.withLock { publishTimelineHead(currentHead()) }
    }

    private suspend fun <T> read(
        expectedRevertClock: RevertClock? = null,
        block: JdbcTransaction.() -> T,
    ): T =
        database.suspendTransaction(dispatcher) {
            if (expectedRevertClock != null) exec("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ")
            requireAccess()
            expectedRevertClock?.let { checkRevertClock(it, readRevertClock()) }
            block()
        }

    private suspend fun <T> writeTimeline(
        block: JdbcTransaction.(LockedAgentRow) -> WriteOutcome<T>,
    ): T {
        currentCoroutineContext().ensureActive()
        return publishMutex.withLock {
            withContext(NonCancellable) {
                withContext(dispatcher) {
                    requireAccess()
                    val (outcome, groups) = database.suspendTransaction(dispatcher) {
                        val locked = lockAgentRow(sqlAgentId)
                        val notifyCatalog = onSessionGroupsChanged != null
                        val before = if (notifyCatalog) sessionCatalogGroup(agentId) else null
                        val outcome = block(locked)
                        val groups = if (outcome.catalogChanged && notifyCatalog) {
                            val after = sessionCatalogGroup(agentId)
                            setOfNotNull(before, after)
                        } else {
                            emptySet()
                        }
                        outcome to groups
                    }
                    outcome.head?.let(::publishTimelineHead)
                    if (groups.isNotEmpty()) onSessionGroupsChanged?.invoke(groups)
                    if (outcome.head != null) onHistoryChanged?.invoke(outcome.changedTypes)
                    outcome.result
                }
            }
        }
    }

    public override suspend fun latestIndex(): Int = read { tailUnsafe(sqlAgentId) }

    /** Reads the durable routing binding, rather than capturing an environment at runtime open. */
    public suspend fun getWorkspace(): AgentCwd = read {
        checkNotNull(queryAgentCwd(agentId)) { "Agent has no workspace." }
    }

    private fun readRevertClock(): RevertClock = RevertClock(
        AgentsTable
            .select(AgentsTable.cacheNonce)
            .where { AgentsTable.agentId eq sqlAgentId }
            .single()[AgentsTable.cacheNonce],
    )

    public override suspend fun cacheNonce(): Long = read { readRevertClock().value }

    public override suspend fun currentHead(): TimelineHead = read { readTimelineHeadFor(sqlAgentId) }

    private fun mainTrackIndex(): MainTrackCommitIndex =
        AgentCommitsTable.select(MaxCommitIndexExpr)
            .where { (AgentCommitsTable.agentId eq sqlAgentId) and (AgentCommitsTable.type notInList NonMainTrackWireTypes) }
            .single()[MaxCommitIndexExpr] ?: -1

    public override suspend fun currentMainTrackFrontier(): MainTrackFrontier = read {
        val mainTrackExpr = wrapAsExpression<Int>(
            AgentCommitsTable.select(CoalescedMaxCommitIndexExpr)
                .where { (AgentCommitsTable.agentId eq AgentsTable.agentId) and (AgentCommitsTable.type notInList NonMainTrackWireTypes) },
        )
        val row = AgentsTable.select(AgentsTable.cacheNonce, AgentsTable.turnClock, mainTrackExpr)
            .where { AgentsTable.agentId eq sqlAgentId }
            .single()
        MainTrackFrontier(RevertClock(row[AgentsTable.cacheNonce]), TurnClock(row[AgentsTable.turnClock]), row[mainTrackExpr] ?: -1)
    }

    public override suspend fun lastErrorTurnClock(): TurnClock? = read {
        AgentsTable
            .select(AgentsTable.lastErrorTurnClock)
            .where { AgentsTable.agentId eq sqlAgentId }
            .single()[AgentsTable.lastErrorTurnClock]
            ?.let(::TurnClock)
    }

    public override suspend fun beginTurn(): Pair<TimelineHead, MainTrackFrontier> = read {
        val jdbc = connection.connection as Connection
        val (revertClock, turnClock) = jdbc.prepareStatement(
            "UPDATE agents SET turn_clock = turn_clock + 1 WHERE agent_id = ? RETURNING cache_nonce, turn_clock",
        ).use { stmt ->
            stmt.setInt(1, sqlAgentId)
            stmt.executeQuery().use {
                check(it.next()) { "Missing agent $agentId." }
                RevertClock(it.getLong(1)) to TurnClock(it.getLong(2))
            }
        }
        // Read after acquiring the lock: UPDATE's statement snapshot may predate a writer it waited for.
        TimelineHead(revertClock, tailUnsafe(sqlAgentId)) to MainTrackFrontier(revertClock, turnClock, mainTrackIndex())
    }

    public override suspend fun countCommitsIn(
        range: IntRange,
        types: Set<AgentCommitType>,
        expectedRevertClock: RevertClock?,
    ): Int = read(expectedRevertClock) {
        if (range.isEmpty() || types.isEmpty()) return@read 0
        require(range.first >= 0) { "Index lower bound ${range.first} must be non-negative." }
        AgentCommitsTable
            .select(CountCommitIndexExpr)
            .where { commitFilter(sqlAgentId, range, types) }
            .single()[CountCommitIndexExpr]
            .toInt()
    }

    public override suspend fun getFirstCommitsIn(
        range: IntRange,
        types: Set<AgentCommitType>,
        limit: Int,
        expectedRevertClock: RevertClock?,
    ): List<IndexedAgentCommit> = readCommitGroups(range, types, limit, expectedRevertClock, SortOrder.ASC)

    public override suspend fun getLastCommitsIn(
        range: IntRange,
        types: Set<AgentCommitType>,
        limit: Int,
        expectedRevertClock: RevertClock?,
    ): List<IndexedAgentCommit> = readCommitGroups(range, types, limit, expectedRevertClock, SortOrder.DESC)

    private suspend fun readCommitGroups(
        range: IntRange,
        types: Set<AgentCommitType>,
        limit: Int,
        expectedRevertClock: RevertClock?,
        groupOrder: SortOrder,
    ): List<IndexedAgentCommit> {
        require(limit >= 0) { "Limit $limit must be non-negative." }
        val rawRows = read(expectedRevertClock) {
            if (limit == 0 || range.isEmpty() || types.isEmpty()) return@read emptyList()
            require(range.first >= 0) { "Index lower bound ${range.first} must be non-negative." }
            val filter = commitFilter(sqlAgentId, range, types)
            val pageFilter = if (limit == Int.MAX_VALUE) {
                filter
            } else {
                val groups = AgentCommitsTable.select(AgentCommitsTable.commitIndex)
                    .where { filter }
                    .withDistinct()
                    .orderBy(AgentCommitsTable.commitIndex to groupOrder)
                    .limit(limit)
                filter and (AgentCommitsTable.commitIndex inSubQuery groups)
            }
            AgentCommitsTable
                .select(
                    AgentCommitsTable.commitIndex,
                    AgentCommitsTable.ordinal,
                    AgentCommitsTable.type,
                    AgentCommitsTable.payloadJson,
                    AgentCommitsTable.createdAt,
                )
                .where { pageFilter }
                .orderBy(
                    AgentCommitsTable.commitIndex to SortOrder.ASC,
                    AgentCommitsTable.ordinal to SortOrder.ASC,
                )
                .map { row ->
                    RawIndexedCommitRow(
                        index = row[AgentCommitsTable.commitIndex],
                        ordinal = row[AgentCommitsTable.ordinal],
                        wireType = row[AgentCommitsTable.type],
                        payloadJson = row[AgentCommitsTable.payloadJson],
                        createdAt = row[AgentCommitsTable.createdAt],
                    )
                }
        }
        return decodeIndexedRows(rawRows)
    }

    public override suspend fun summarizeWorkIntervals(
        ranges: List<WorkIntervalRange>,
    ): List<WorkIntervalSummary> {
        if (ranges.isEmpty()) return emptyList()
        return read {
            val jdbc = connection.connection as java.sql.Connection
            val starts = jdbc.createArrayOf("int4", ranges.map { it.startIndex }.toTypedArray())
            val ends = jdbc.createArrayOf("int4", ranges.map { it.endIndex }.toTypedArray())
            val workTypes = jdbc.createArrayOf("text", AgentCommitType.WorkTypes.map { it.wireName }.toTypedArray())
            val messageTypes = jdbc.createArrayOf("text", AgentCommitType.MessageCommitTypes.map { it.wireName }.toTypedArray())
            val spanTypes = jdbc.createArrayOf("text", AgentCommitType.WorkSpanTypes.map { it.wireName }.toTypedArray())
            val sql = """
                SELECT agg.first_idx, agg.last_idx, agg.item_count, agg.message_commit_count, agg.last_created_at
                FROM unnest(?::int4[], ?::int4[]) WITH ORDINALITY AS r(start_idx, end_idx, ord)
                CROSS JOIN LATERAL (
                    SELECT
                        MIN(c.commit_index) AS first_idx,
                        MAX(c.commit_index) AS last_idx,
                        COUNT(*) FILTER (WHERE c.type = ANY(?::text[])) AS item_count,
                        COUNT(*) FILTER (WHERE c.type = ANY(?::text[])) AS message_commit_count,
                        MAX(c.created_at) AS last_created_at
                    FROM agent_commits c
                    WHERE c.agent_id = ?
                      AND c.commit_index BETWEEN r.start_idx AND r.end_idx
                      AND c.type = ANY(?::text[])
                ) agg
                ORDER BY r.ord ASC
            """.trimIndent()
            jdbc.prepareStatement(sql).use { stmt ->
                stmt.setArray(1, starts)
                stmt.setArray(2, ends)
                stmt.setArray(3, workTypes)
                stmt.setArray(4, messageTypes)
                stmt.setInt(5, sqlAgentId)
                stmt.setArray(6, spanTypes)
                stmt.executeQuery().use { rs ->
                    buildList(ranges.size) {
                        while (rs.next()) {
                            val count = rs.getInt("item_count")
                            val messageCount = rs.getInt("message_commit_count")
                            if (count == 0 && messageCount == 0) {
                                add(WorkIntervalSummary())
                            } else {
                                val ts = rs.getTimestamp("last_created_at")?.toInstant()
                                add(
                                    WorkIntervalSummary(
                                        firstIndex = rs.getInt("first_idx"),
                                        lastIndex = rs.getInt("last_idx"),
                                        itemCount = count,
                                        messageCommitCount = messageCount,
                                        lastCreatedAt = ts?.let { Instant.fromEpochSeconds(it.epochSecond, it.nano) },
                                    ),
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    public override suspend fun commitInitial(
        expectedRevertClock: RevertClock,
        commits: List<AgentCommit>,
        timestamp: Instant,
    ) {
        require(commits.none { it is StableError }) { "StableError must only be written through commitIfAt." }
        writeTimeline { locked ->
            checkRevertClock(expectedRevertClock, locked.revertClock)
            check(tailUnsafe(sqlAgentId) == -1) { "Agent timeline is not empty." }
            appendBatch(sqlAgentId, locked, 0, commits, timestamp, Unit)
        }
    }

    public override suspend fun commitIfAt(
        revertClock: RevertClock,
        turnClock: TurnClock,
        mainTrackIndex: MainTrackCommitIndex?,
        commits: List<AgentCommit>,
        timestamp: Instant,
    ): Int = writeTimeline { locked ->
        checkWriteFrontier(locked, revertClock, turnClock, mainTrackIndex)
        val index = nextIndex(tailUnsafe(sqlAgentId))
        val outcome = appendBatch(sqlAgentId, locked, index, commits, timestamp, index)
        enqueueSnapshotTimeouts(revertClock, commits)
        if (commits.any { it is UnstableSnapshot && it.events.isEmpty() }) deleteCompletionGuards(agentId)
        val failure = commits.filterIsInstance<StableError>().lastOrNull()
        if (failure == null) outcome else {
            exec(
                "DELETE FROM pg_wakeup_outbox WHERE agent_id = ? AND command_id LIKE 'await-timeout:%'",
                args = listOf(AgentsTable.agentId.columnType to sqlAgentId),
            )
            if (locked.isRoot) {
                outcome.copy(catalogChanged = true)
            } else {
                val completion = checkNotNull(markAgentCompletedInTransaction(
                    agentId, AgentCompletionOutcome.Failure, failure.message, timestamp, enqueueSelfCleanup = false,
                ))
                outcome.copy(
                    head = TimelineHead(revertClock, tailUnsafe(sqlAgentId)),
                    catalogChanged = true,
                    changedTypes = outcome.changedTypes.orEmpty() + if (completion.askUsersCancelled)
                        setOf(AgentCommitType.AskUserSnapshot) else emptySet(),
                )
            }
        }
    }

    private fun checkWriteFrontier(
        locked: LockedAgentRow,
        revertClock: RevertClock,
        turnClock: TurnClock,
        expectedMainTrackIndex: MainTrackCommitIndex? = null,
    ) {
        checkRevertClock(revertClock, locked.revertClock)
        val actualIndex = if (expectedMainTrackIndex != null) mainTrackIndex() else null
        if (locked.turnClock != turnClock || expectedMainTrackIndex != actualIndex) {
            throw MainTrackFrontierMismatchException(
                turnClock,
                expectedMainTrackIndex,
                MainTrackFrontier(locked.revertClock, locked.turnClock, actualIndex ?: mainTrackIndex()),
            )
        }
    }

    public override suspend fun addPendingIfAt(
        revertClock: RevertClock,
        turnClock: TurnClock,
        pending: PendingRecord,
        timestamp: Instant,
    ): Int = writeTimeline { locked ->
        checkWriteFrontier(locked, revertClock, turnClock)
        val index = nextIndex(tailUnsafe(sqlAgentId))
        val snapshot = UnstableSnapshot(latestPending() + pending)
        val outcome = appendBatch(sqlAgentId, locked, index, listOf(snapshot), timestamp, index)
        if (pending is PendingAwaitRecord) enqueueAwaitTimeout(revertClock, pending)
        outcome
    }

    public override suspend fun settlePendingIfAt(
        revertClock: RevertClock,
        turnClock: TurnClock,
        pending: PendingRecord,
        completed: AgentCommit.CompletedTool?,
        timestamp: Instant,
        trailingCommits: List<AgentCommit>,
        patchSettings: ((KodexAgentSettings) -> KodexAgentSettings?)?,
    ): Int = settlePending(revertClock, turnClock, pending, completed, timestamp, trailingCommits, patchSettings)

    public override suspend fun settlePendingIfNotCompletedByTerminal(
        revertClock: RevertClock,
        turnClock: TurnClock,
        pending: PendingRecord,
        completed: AgentCommit.CompletedTool?,
        timestamp: Instant,
        trailingCommits: List<AgentCommit>,
        patchSettings: ((KodexAgentSettings) -> KodexAgentSettings?)?,
        rejectIfTerminalGuarded: EnvironmentTerminalRef,
        rejectIfCompleted: Boolean,
    ): Int = settlePending(
        revertClock, turnClock, pending, completed, timestamp, trailingCommits, patchSettings,
        rejectIfTerminalGuarded, rejectIfCompleted,
    )

    private suspend fun settlePending(
        revertClock: RevertClock,
        turnClock: TurnClock,
        pending: PendingRecord,
        completed: AgentCommit.CompletedTool?,
        timestamp: Instant,
        trailingCommits: List<AgentCommit>,
        patchSettings: ((KodexAgentSettings) -> KodexAgentSettings?)?,
        rejectIfTerminalGuarded: EnvironmentTerminalRef? = null,
        rejectIfCompleted: Boolean = false,
    ): Int {
        require(trailingCommits.none { it is StableError }) { "StableError must only be written through commitIfAt." }
        return writeTimeline { locked ->
            checkWriteFrontier(locked, revertClock, turnClock)
            if (rejectIfTerminalGuarded != null &&
                ((rejectIfCompleted && locked.completed) || hasTerminalCompletionGuard(agentId, rejectIfTerminalGuarded))
            ) {
                throw TerminalCompletionPreemptedException(rejectIfTerminalGuarded)
            }
            val remaining = editLatestPending(pending) { removeAt(it) }
            val settings = settingsPatch(patchSettings, trailingCommits)
            val commits = listOfNotNull(UnstableSnapshot(remaining), completed, settings) + trailingCommits
            require(commits.none { it is StableError }) { "StableError must only be written through commitIfAt." }
            val index = nextIndex(tailUnsafe(sqlAgentId))
            val outcome = appendBatch(sqlAgentId, locked, index, commits, timestamp, index)
            if (pending is PendingAwaitRecord) deleteAwaitTimeout(revertClock, pending.callId)
            if (remaining.isEmpty()) deleteCompletionGuards(agentId)
            else if (pending is PendingSpawnTerminalAwait) deleteCompletionGuard(agentId, pending.terminalId)
            outcome
        }
    }

    public override suspend fun replacePendingIfAt(
        revertClock: RevertClock,
        turnClock: TurnClock,
        oldPending: PendingRecord,
        newPending: PendingRecord,
        timestamp: Instant,
    ): Int = writeTimeline { locked ->
        checkWriteFrontier(locked, revertClock, turnClock)
        val records = editLatestPending(oldPending) { this[it] = newPending }
        val index = nextIndex(tailUnsafe(sqlAgentId))
        val outcome = appendBatch(sqlAgentId, locked, index, listOf(UnstableSnapshot(records)), timestamp, index)
        if (oldPending is PendingAwaitRecord &&
            (newPending !is PendingAwaitRecord || newPending.callId != oldPending.callId || newPending.timeoutAt == null)
        ) {
            deleteAwaitTimeout(revertClock, oldPending.callId)
        }
        if (newPending is PendingAwaitRecord) enqueueAwaitTimeout(revertClock, newPending)
        outcome
    }

    private fun latestPending(): List<PendingRecord> =
        (latestSnapshot(sqlAgentId, AgentCommitType.UnstableSnapshot) as? UnstableSnapshot)?.events.orEmpty()

    private fun editLatestPending(
        pending: PendingRecord,
        edit: MutableList<PendingRecord>.(Int) -> Unit,
    ): List<PendingRecord> {
        val records = latestPending().toMutableList()
        val position = records.indexOf(pending)
        if (position < 0) throw PendingRecordMismatchException()
        return records.apply { edit(position) }
    }

    public override suspend fun patchSettingsIfAt(
        expectedRevertClock: RevertClock,
        expectedTurnClock: TurnClock?,
        trailingCommits: List<AgentCommit>,
        timestamp: Instant,
        transform: (KodexAgentSettings) -> KodexAgentSettings?,
    ): Int? {
        require(trailingCommits.none { it is StableError }) { "StableError must only be written through commitIfAt." }
        return writeTimeline { locked ->
            if (expectedTurnClock == null) checkRevertClock(expectedRevertClock, locked.revertClock)
            else checkWriteFrontier(locked, expectedRevertClock, expectedTurnClock)
            val commits = listOfNotNull(settingsPatch(transform, trailingCommits)) + trailingCommits
            require(commits.none { it is StableError }) { "StableError must only be written through commitIfAt." }
            if (commits.isEmpty()) return@writeTimeline WriteOutcome(head = null, result = null)
            val index = nextIndex(tailUnsafe(sqlAgentId))
            val outcome = appendBatch<Int?>(sqlAgentId, locked, index, commits, timestamp, index)
            enqueueSnapshotTimeouts(expectedRevertClock, commits)
            outcome
        }
    }

    private fun settingsPatch(
        transform: ((KodexAgentSettings) -> KodexAgentSettings?)?,
        trailingCommits: List<AgentCommit>,
    ): KodexAgentSettings? {
        require(trailingCommits.none { it is KodexAgentSettings }) { "Settings must be changed through the patch." }
        if (transform == null) return null
        val current = checkNotNull(latestSnapshot(sqlAgentId, AgentCommitType.SettingsSnapshot) as? KodexAgentSettings) {
            "No settings snapshot to patch."
        }
        val updated = transform(current) ?: return null
        require(updated.cwd == current.cwd && updated.runner.providerConfig == current.runner.providerConfig) {
            "Settings patch must not change the execution binding."
        }
        return updated.takeUnless { it == current }
    }

    private fun JdbcTransaction.enqueueSnapshotTimeouts(revertClock: RevertClock, commits: List<AgentCommit>) {
        commits.filterIsInstance<UnstableSnapshot>().forEach { snapshot ->
            snapshot.events.filterIsInstance<PendingAwaitRecord>().forEach { enqueueAwaitTimeout(revertClock, it) }
        }
    }

    private fun JdbcTransaction.enqueueAwaitTimeout(revertClock: RevertClock, pending: PendingAwaitRecord) {
        val deadline = pending.timeoutAt ?: return
        val commandId = awaitTimeoutCommandId(revertClock, pending.callId)
        val payload = TurnControlJson.encodeToString(
            TurnControl.serializer(),
            TurnControl.AwaitTimeout(commandId, revertClock, pending.callId),
        )
        exec(
            """
            INSERT INTO pg_wakeup_outbox (agent_id, command_id, payload_json, deliver_after, created_at)
            VALUES (?, ?, ?, ?, statement_timestamp())
            ON CONFLICT (agent_id, command_id) DO NOTHING
            """.trimIndent(),
            args = listOf(
                AgentsTable.agentId.columnType to sqlAgentId,
                TextColumnType() to commandId,
                TextColumnType() to payload,
                WakeupOutboxTable.deliverAfter.columnType to deadline,
            ),
        )
        exec("SELECT pg_notify(?, '')", args = listOf(TextColumnType() to wakeupChannel))
    }

    private fun JdbcTransaction.deleteAwaitTimeout(revertClock: RevertClock, callId: String) {
        WakeupOutboxTable.deleteWhere {
            (agentId eq sqlAgentId) and (commandId eq awaitTimeoutCommandId(revertClock, callId))
        }
    }

    public override suspend fun appendMessageCommit(
        message: String,
        timestamp: Instant,
        expectedRevertClock: RevertClock?,
    ): IndexedAgentCommit = writeTimeline { locked ->
        expectedRevertClock?.let { checkRevertClock(it, locked.revertClock) }
        val index = nextIndex(tailUnsafe(sqlAgentId))
        val commit = StableMessageCommit(message)
        appendBatch(sqlAgentId, locked, index, listOf(commit), timestamp, IndexedAgentCommit(index, commit, timestamp, ordinal = 0))
    }

    public override suspend fun createAskUser(
        questions: RequestUserInputArgs,
        timestamp: Instant,
        deliveryMode: AskUserDeliveryMode,
        expectedRevertClock: RevertClock?,
    ): AskUserEntry = writeTimeline { locked ->
        expectedRevertClock?.let { checkRevertClock(it, locked.revertClock) }
        if (locked.completed) throw AgentAlreadyCompletedException(agentId)
        val entries = latestAskUserEntries(sqlAgentId)
        val maxAskId = entries.maxOfOrNull { it.askId.value } ?: 0
        check(maxAskId < Int.MAX_VALUE) { "Agent AskId is exhausted." }
        val entry = AskUserEntry(AskId(maxAskId + 1), questions, createdAt = timestamp, deliveryMode = deliveryMode)
        appendBatch(sqlAgentId, locked, nextIndex(tailUnsafe(sqlAgentId)), listOf(AskUserSnapshot(entries + entry)), timestamp, entry)
    }

    public override suspend fun answerAskUser(
        askId: AskId,
        response: RequestUserInputResponse,
        timestamp: Instant,
        expectedRevertClock: RevertClock?,
    ): AskUserEntry = answerAskUser(askId, response, timestamp, expectedRevertClock) { _, _ -> }

    /** Persists the answer and its durable event/outbox effects in one transaction. */
    public suspend fun answerAskUser(
        askId: AskId,
        response: RequestUserInputResponse,
        timestamp: Instant,
        expectedRevertClock: RevertClock?,
        persistEffects: JdbcTransaction.(AskUserEntry, RevertClock) -> Unit,
    ): AskUserEntry = writeTimeline { locked ->
        expectedRevertClock?.let { checkRevertClock(it, locked.revertClock) }
        val entries = latestAskUserEntries(sqlAgentId).toMutableList()
        val position = entries.indexOfFirst { it.askId == askId }
        if (position < 0) throw AskUserEntryNotFound(askId)
        val entry = entries[position]
        if (entry.cancelled != null) throw AskUserAlreadyCancelled(askId)
        if (entry.answer != null) throw AskUserAlreadyAnswered(askId)
        val answered = entry.copy(answer = AskUserAnswer(response, timestamp))
        entries[position] = answered
        val reopened = reopenAgentInTransaction(agentId)
        val outcome = appendBatch(
            sqlAgentId = sqlAgentId,
            locked = locked,
            commitIndex = nextIndex(tailUnsafe(sqlAgentId)),
            commits = listOf(AskUserSnapshot(entries)),
            timestamp = timestamp,
            result = answered,
            clearArchivedAt = locked.isRoot,
        )
        persistEffects(answered, locked.revertClock)
        outcome.copy(catalogChanged = outcome.catalogChanged || reopened)
    }

    public override suspend fun cancelAskUser(
        askId: AskId,
        reason: AskUserCancellationReason,
        timestamp: Instant,
        expectedRevertClock: RevertClock?,
    ): AskUserEntry? = writeTimeline { locked ->
        expectedRevertClock?.let { checkRevertClock(it, locked.revertClock) }
        val entries = latestAskUserEntries(sqlAgentId)
        val position = entries.indexOfFirst { it.askId == askId && it.isPending }
        if (position < 0) return@writeTimeline WriteOutcome(head = null, result = null)
        val cancelled = entries[position].copy(cancelled = AskUserCancellation(reason, timestamp))
        val updated = entries.toMutableList().apply { set(position, cancelled) }
        appendBatch(sqlAgentId, locked, nextIndex(tailUnsafe(sqlAgentId)), listOf(AskUserSnapshot(updated)), timestamp, cancelled)
    }

    public override suspend fun cancelPendingAskUsers(
        reason: AskUserCancellationReason,
        timestamp: Instant,
    ): List<AskUserEntry> = writeTimeline { locked ->
        cancelPendingAskUsersLocked(sqlAgentId, locked, reason, timestamp)
    }

    public override suspend fun revertTo(
        expectedRevertClock: RevertClock,
        expectedTurnClock: TurnClock,
        commitIndex: Int,
    ): TimelineHead {
        require(commitIndex >= -1) { "Revert boundary $commitIndex must be >= -1." }
        return writeTimeline { locked ->
            checkWriteFrontier(locked, expectedRevertClock, expectedTurnClock)
            check(locked.revertClock.value < Long.MAX_VALUE) { "Agent storage revert clock is exhausted." }
            val guards = readCompletionGuards(agentId)
            // Read before truncating: a missing record in a deleted snapshot still breaks continuity.
            val frames = if (locked.completed && guards.isNotEmpty()) {
                val boundaries = guards.values.map { it.completionHeadIndex } + commitIndex
                readCompletionFrames(boundaries.min(), boundaries.max())
            } else emptyList()
            val deleted = AgentCommitsTable.deleteWhere {
                (AgentCommitsTable.agentId eq sqlAgentId) and (AgentCommitsTable.commitIndex greater commitIndex)
            }
            val nextClock = RevertClock(locked.revertClock.value + 1)
            AgentsTable.update({ AgentsTable.agentId eq sqlAgentId }) {
                it[cacheNonce] = nextClock.value
                it[lastErrorTurnClock] = null
            }
            exec(
                "DELETE FROM pg_wakeup_outbox WHERE agent_id = ? AND command_id LIKE 'await-timeout:%'",
                args = listOf(AgentsTable.agentId.columnType to sqlAgentId),
            )
            if (deleted != 0) {
                recomputeAgentExecution(agentId, locked.isRoot)
            }
            val head = TimelineHead(nextClock, tailUnsafe(sqlAgentId))
            if (guards.isNotEmpty()) renewCompletionGuards(guards, frames, head, locked.completed)
            WriteOutcome(head, head, catalogChanged = deleted != 0 && locked.isRoot)
        }
    }

    private fun readCompletionFrames(lower: Int, upper: Int): List<Pair<Int, Set<String>>> {
        if (lower >= upper) return emptyList()
        val type = AgentCommitType.UnstableSnapshot
        return AgentCommitsTable.select(AgentCommitsTable.commitIndex, AgentCommitsTable.payloadJson)
            .where { commitFilter(sqlAgentId, (lower + 1)..upper, setOf(type)) }
            .map { row ->
                val snapshot = type.decodePayloadJson(row[AgentCommitsTable.payloadJson], OpenAiJsonCodec) as UnstableSnapshot
                row[AgentCommitsTable.commitIndex] to snapshot.events.mapTo(mutableSetOf()) { it.completionScopeKey() }
            }
    }

    private fun JdbcTransaction.renewCompletionGuards(
        guards: Map<EnvironmentTerminalRef?, CompletionAuthorization>,
        frames: List<Pair<Int, Set<String>>>,
        head: TimelineHead,
        completed: Boolean,
    ) {
        val surviving = latestPending()
        val terminals = surviving.filterIsInstance<PendingSpawnTerminalAwait>().mapTo(mutableSetOf()) { it.terminalId }
        val renewed = linkedMapOf<EnvironmentTerminalRef?, MutableSet<String>>()
        for ((terminal, authorization) in guards) {
            val preservedTerm = terminal?.takeIf { it in terminals }
            val preservedKeys = if (completed) {
                val allowed = authorization.allowedPendingKeys.toHashSet()
                val lower = minOf(head.headIndex, authorization.completionHeadIndex)
                val upper = maxOf(head.headIndex, authorization.completionHeadIndex)
                val intervening = frames.filter { (index, _) -> index > lower && index <= upper }
                surviving.mapNotNull { pending ->
                    pending.completionScopeKey().takeIf { key ->
                        key in allowed && (pending is PendingSpawnTerminalAwait || intervening.all { (_, keys) -> key in keys })
                    }
                }
            } else emptyList()
            if (preservedTerm != null || preservedKeys.isNotEmpty()) {
                renewed.getOrPut(preservedTerm) { mutableSetOf() }.addAll(preservedKeys)
            }
        }
        for (terminal in guards.keys - renewed.keys) deleteCompletionGuard(agentId, terminal)
        for ((terminal, keys) in renewed) {
            val authorization = CompletionAuthorization(keys.sorted(), head.headIndex)
            putCompletionGuard(agentId, terminal, authorization)
            enqueueCompletionCleanup(agentId, head.revertClock, terminal, authorization)
        }
    }
}

public suspend fun readPostgresAgentCwd(
    database: PostgresDatabase,
    dispatcher: CoroutineDispatcher,
    agentId: AgentId,
): AgentCwd? = withContext(dispatcher) {
    database.transaction { queryAgentCwd(agentId) }
}

private fun commitFilter(agentId: Int, range: IntRange, types: Set<AgentCommitType>): Op<Boolean> {
    val base = (AgentCommitsTable.agentId eq agentId) and
        AgentCommitsTable.commitIndex.between(range.first, range.last)
    val wireNames = types.map { it.wireName }
    return if (wireNames.size == 1) {
        base and (AgentCommitsTable.type eq wireNames.single())
    } else {
        base and (AgentCommitsTable.type inList wireNames)
    }
}

private fun nextIndex(headIndex: Int): Int {
    check(headIndex < Int.MAX_VALUE) { "Agent storage index is exhausted." }
    return headIndex + 1
}

private fun checkRevertClock(expected: RevertClock, actual: RevertClock) {
    if (expected != actual) throw RevertClockMismatchException(expected, actual)
}

private fun decodeIndexedRows(rows: List<RawIndexedCommitRow>): List<IndexedAgentCommit> {
    if (rows.isEmpty()) return emptyList()
    return rows.map { row ->
        val type = AgentCommitType.fromWireName(row.wireType)
        IndexedAgentCommit(
            index = row.index,
            ordinal = row.ordinal,
            commit = type.decodePayloadJson(row.payloadJson, OpenAiJsonCodec),
            createdAt = row.createdAt,
        )
    }
}
