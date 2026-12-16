package io.github.stream29.kodex.agentstorage.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableDeveloperMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingInvalidToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingInvalidToolInvocation
import io.github.stream29.kodex.agentstorage.contract.AcpWaitScopeKey
import io.github.stream29.kodex.agentstorage.contract.SealedAcpWaitConsumptionResult
import io.github.stream29.kodex.agentstorage.contract.UnconsumedAcpWaitRecord
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.*
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.AwaitId
import io.github.stream29.kodex.agentstorage.cleanmodels.DynamicEventId
import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.encode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserAnswer
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserCancellation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserCancellationReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSource
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ExecutionFrontierKind
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableError
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableMessageCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminalResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.decodePayloadJson
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.determineExecutionFrontierKind
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.encodePayloadJson
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.pendingFrontierKind
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.stateFrontierKind
import io.github.stream29.kodex.agentstorage.cleanmodels.toFailedToolEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolDraft
import io.github.stream29.kodex.agentstorage.contract.AskUserAlreadyAnswered
import io.github.stream29.kodex.agentstorage.contract.AskUserAlreadyCancelled
import io.github.stream29.kodex.agentstorage.contract.AskUserCreation
import io.github.stream29.kodex.agentstorage.contract.AskUserDisabledException
import io.github.stream29.kodex.agentstorage.contract.AskUserEntryNotFound
import io.github.stream29.kodex.agentstorage.contract.BoundPendingSpawnTerminal
import io.github.stream29.kodex.agentstorage.contract.BuiltinAwaitBatchSettlementResult
import io.github.stream29.kodex.agentstorage.contract.DynamicEventAgentStorage
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackCommitIndex
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.ManagedWaitSnapshot
import io.github.stream29.kodex.agentstorage.contract.MutableObservableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.PendingRecordMismatchException
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.TerminalAwaitTransition
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnBarrierMismatchException
import io.github.stream29.kodex.agentstorage.contract.TurnBarrierSnapshot
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.TurnStopResult
import io.github.stream29.kodex.agentstorage.contract.WorkIntervalRange
import io.github.stream29.kodex.agentstorage.contract.WorkIntervalSummary
import io.github.stream29.kodex.agentstorage.contract.validateCommitBatch
import io.github.stream29.kodex.scheduler.postgres.withJobs
import io.github.stream29.kodex.openai.RequestUserInputMode
import io.github.stream29.kodex.openai.ResponseItemId
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.tool.spawnterminal.TerminalExecutionStatus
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
import org.jetbrains.exposed.v1.core.wrapAsExpression
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.update
import java.sql.Connection
import java.time.ZoneOffset
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.toJavaInstant

private data class WriteOutcome<out T>(
    val head: TimelineHead?,
    val result: T,
    val catalogChanged: Boolean = false,
    val changedTypes: Set<AgentCommitType>? = null,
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

/** Atomic Watchdog / eviction turn-barrier seal & snapshot returned by [stopAgentTurnIfLeaseMatches]. */
public data class WatchdogTurnBarrierSnapshot(
    public val agentId: AgentId,
    public val rootAgentId: AgentId,
    public val revertClock: RevertClock,
    public val turnClock: TurnClock,
    public val stoppedThrough: TurnClock,
    public val activeLeaseId: String?,
    public val sealedTurnClock: TurnClock?,
    public val transitioned: Boolean,
    public val frontierKind: ExecutionFrontierKind,
    public val lastErrorTurnClock: TurnClock?,
    public val mainTrackIndex: Int,
)

/** One unclosed turn row returned by [scanUnclosedTurnAgents]. */
public data class UnclosedTurnAgentRow(
    public val agentId: AgentId,
    public val turnClock: TurnClock,
    public val stoppedThrough: TurnClock,
    public val activeLeaseId: String,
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
private val ReplayDriftWireTypes =
    (AgentCommitType.CleanEventTypes intersect AgentCommitType.NonMainTrackTypes).map { it.wireName }
private val StateHistoryWireTypes = AgentCommitType.StateHistoryTypes.map { it.wireName }

private fun JdbcTransaction.readTimelineHeadFor(sqlAgentId: Int): TimelineHead =
    timelineHeadOrNull(sqlAgentId) ?: throw NoSuchElementException("Missing agent $sqlAgentId.")

private fun JdbcTransaction.timelineHeadOrNull(sqlAgentId: Int): TimelineHead? {
    val latestExpr = correlatedLatestCommitIndexExpression()
    val row = AgentsTable
        .select(latestExpr, AgentsTable.cacheNonce)
        .where { AgentsTable.agentId eq sqlAgentId }
        .singleOrNull() ?: return null
    return TimelineHead(
        revertClock = RevertClock(row[AgentsTable.cacheNonce]),
        headIndex = row[latestExpr] ?: -1,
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

public fun latestAskUserEntries(sqlAgentId: Int): List<AskUserEntry> =
    (latestSnapshot(sqlAgentId, AgentCommitType.AskUserSnapshot) as? AskUserSnapshot)?.entries.orEmpty()

private fun JdbcTransaction.queryCommittedSourceEventIds(sqlAgentId: Int, candidates: Set<String>): Set<String> {
    if (candidates.isEmpty()) return emptySet()
    val jdbc = connection.connection as Connection
    val array = jdbc.createArrayOf("text", candidates.toTypedArray())
    return try {
        jdbc.prepareStatement(
            "SELECT source_event_id FROM agent_commits WHERE agent_id = ? AND source_event_id = ANY(?)",
        ).use { stmt ->
            stmt.setInt(1, sqlAgentId)
            stmt.setArray(2, array)
            stmt.executeQuery().use { rs ->
                buildSet { while (rs.next()) add(rs.getString(1)) }
            }
        }
    } finally {
        array.free()
    }
}

private fun JdbcTransaction.resolveBatchSourceEventIds(
    sqlAgentId: Int,
    commits: List<AgentCommit>,
    explicitSourceEventIds: Map<Int, String>,
): Map<Int, String> {
    val candidatesByEvent = LinkedHashMap<String, MutableList<Pair<Int, Boolean>>>()
    for ((ordinal, commit) in commits.withIndex()) {
        val inferred: Pair<String, Boolean>? = when (commit) {
            is StableSpawnTerminal -> {
                val out = (commit.result as? StableSpawnTerminalResult.Output)?.value
                val ref = out?.terminalId
                if (ref != null && out.status != TerminalExecutionStatus.Running) {
                    DynamicEventId.Exited(ref).encode() to true
                } else null
            }
            is StableTerminalExitedEvent -> commit.terminalId?.let { DynamicEventId.Exited(it).encode() to false }
            is StableSubagentCompletedEvent -> commit.completionEventId?.let { it to false }
            else -> null
        }
        val eventId = explicitSourceEventIds[ordinal] ?: inferred?.first ?: continue
        val isTerminalToolAbsorber = inferred?.second == true && explicitSourceEventIds[ordinal] == null
        candidatesByEvent.getOrPut(eventId) { mutableListOf() }.add(ordinal to isTerminalToolAbsorber)
    }
    if (candidatesByEvent.isEmpty()) return emptyMap()
    val alreadyCommitted = queryCommittedSourceEventIds(sqlAgentId, candidatesByEvent.keys)
    val assigned = LinkedHashMap<Int, String>()
    for ((eventId, entries) in candidatesByEvent) {
        if (eventId in alreadyCommitted) continue
        // Prefer the first terminal-absorbing StableSpawnTerminal in stable tool order, else single main-track ordinal.
        val winner = entries.firstOrNull { it.second } ?: entries.first()
        assigned[winner.first] = eventId
    }
    return assigned
}

private fun computeBatchProjection(
    sqlAgentId: Int,
    locked: LockedAgentMetadata,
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
    locked: LockedAgentMetadata,
    commitIndex: Int,
    commits: List<AgentCommit>,
    timestamp: Instant,
    result: T,
    clearArchivedAt: Boolean = false,
    explicitSourceEventIds: Map<Int, String> = emptyMap(),
): WriteOutcome<T> {
    val normalizedTimestamp = timestamp.normalizeToPostgresMicros()
    validateCommitBatch(commits)
    val projection = computeBatchProjection(sqlAgentId, locked, commitIndex, commits)
    val resolvedSourceIds = resolveBatchSourceEventIds(sqlAgentId, commits, explicitSourceEventIds)
    val encoded = commits.map { it.commitType.wireName to it.encodePayloadJson(OpenAiJsonCodec) }
    AgentCommitsTable.batchInsert(encoded.withIndex().asIterable(), shouldReturnGeneratedValues = false) { row ->
        this[AgentCommitsTable.agentId] = sqlAgentId
        this[AgentCommitsTable.commitIndex] = commitIndex
        this[AgentCommitsTable.ordinal] = row.index
        this[AgentCommitsTable.type] = row.value.first
        this[AgentCommitsTable.createdAt] = normalizedTimestamp
        this[AgentCommitsTable.payloadJson] = row.value.second
        this[AgentCommitsTable.sourceEventId] = resolvedSourceIds[row.index]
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
    if (locked.isRoot) appendSessionCatalog(sqlAgentId, commitIndex, normalizedTimestamp, clearArchivedAt = clearArchivedAt)
    return WriteOutcome(
        TimelineHead(locked.revertClock, commitIndex),
        result,
        catalogChanged = locked.isRoot,
        changedTypes = commits.mapTo(mutableSetOf()) { it.commitType },
    )
}

private fun JdbcTransaction.emitAskCancelledEventInTx(
    schema: String,
    locked: LockedAgentMetadata,
    epoch: RevertClock,
    askId: AskId,
    reason: AskUserCancellationReason,
    cancelledAt: Instant,
) {
    val eventId = DynamicEventId.Resolved(locked.agentId, epoch, askId).encode()
    emitDynamicEventInTx(
        schema = schema,
        eventId = eventId,
        payload = DynamicEventRecordPayload(
            ownerAgentId = null, // Cancellation NEVER produces a Steer / Owner body (§二.3).
            authScope = DynamicEventAuthScope(
                rootAgentId = locked.rootAgentId,
                agentId = locked.agentId,
                parentAgentId = locked.parentAgentId,
            ),
            body = DynamicEventBody.AskCancelled(
                agentId = locked.agentId,
                epoch = epoch,
                askId = askId,
                reason = reason,
                cancelledAt = cancelledAt,
            ),
        ),
        now = cancelledAt,
        allowInsertOnEmit = true,
    )
}

private fun JdbcTransaction.cancelPendingAskUsersLocked(
    schema: String,
    locked: LockedAgentMetadata,
    reason: AskUserCancellationReason,
    timestamp: Instant,
): WriteOutcome<List<AskUserEntry>> {
    val normalizedTimestamp = timestamp.normalizeToPostgresMicros()
    val cancellation = AskUserCancellation(reason, normalizedTimestamp, resolvedEpoch = locked.revertClock)
    val cancelled = mutableListOf<AskUserEntry>()
    val updated = latestAskUserEntries(locked.agentId.value).map { entry ->
        if (entry.isPending) entry.copy(cancelled = cancellation).also { cancelled.add(it) } else entry
    }
    if (cancelled.isEmpty()) return WriteOutcome(head = null, result = emptyList())
    val outcome = appendBatch(
        locked.agentId.value,
        locked,
        nextIndex(tailUnsafe(locked.agentId.value)),
        listOf(AskUserSnapshot(updated)),
        normalizedTimestamp,
        cancelled,
    )
    for (entry in cancelled.sortedBy { it.askId.value }) {
        emitAskCancelledEventInTx(schema, locked, locked.revertClock, entry.askId, reason, normalizedTimestamp)
    }
    return outcome
}

/**
 * Locks [agentId]'s tree and timeline in §四.1 order and cancels its pending AskUsers inside the
 * caller's transaction, emitting `Resolved` cancellation facts (`ownerAgentId = null`).
 */
public fun JdbcTransaction.cancelPendingAskUsersInTransaction(
    agentId: AgentId,
    reason: AskUserCancellationReason,
    timestamp: Instant = Clock.System.now(),
    schema: String? = null,
): List<AskUserEntry> {
    val jdbc = connection.connection as Connection
    val effectiveSchema = schema ?: checkNotNull(jdbc.schema?.takeIf(String::isNotBlank))
    val locked = lockSingleAgentInTree(agentId, RowLockMode.NoKeyUpdate) ?: return emptyList()
    return cancelPendingAskUsersLocked(effectiveSchema, locked, reason, timestamp).result
}

/**
 * Watchdog / eviction pre-step (§四.2): inside ONE transaction obeying §四.1 lock order, seals
 * `stopped_through = turn_clock, active_lease_id = NULL` and emits `Stopped(agent, turn_clock)` iff
 * `active_lease_id == expectedLeaseId && stopped_through < turn_clock`, returning the matched turn
 * clock, transition flag, and consistent durable snapshot (or `null` if the agent does not exist).
 */
public suspend fun PostgresDatabase.stopAgentTurnIfLeaseMatches(
    agentId: AgentId,
    expectedLeaseId: String?,
): WatchdogTurnBarrierSnapshot? = suspendTransactionRetryingDrift {
    val locked = lockSingleAgentInTree(agentId, RowLockMode.NoKeyUpdate)
        ?: return@suspendTransactionRetryingDrift null
    val jdbc = connection.connection as Connection
    var stoppedThrough = locked.stoppedThrough
    var activeLeaseId = locked.activeLeaseId
    var sealedTurnClock: TurnClock? = null
    var transitioned = false

    if (expectedLeaseId != null &&
        locked.activeLeaseId == expectedLeaseId &&
        locked.stoppedThrough.value < locked.turnClock.value
    ) {
        jdbc.prepareStatement(
            "UPDATE agents SET stopped_through = turn_clock, active_lease_id = NULL WHERE agent_id = ? AND active_lease_id = ? AND stopped_through < turn_clock",
        ).use { stmt ->
            stmt.setInt(1, agentId.value)
            stmt.setString(2, expectedLeaseId)
            if (stmt.executeUpdate() == 1) {
                stoppedThrough = locked.turnClock
                activeLeaseId = null
                sealedTurnClock = locked.turnClock
                transitioned = true
                emitAgentStoppedInTx(config.schema, locked, locked.turnClock, pgClockTimestamp())
            }
        }
    }

    val mainTrackIndex = AgentCommitsTable.select(MaxCommitIndexExpr)
        .where { (AgentCommitsTable.agentId eq agentId.value) and (AgentCommitsTable.type notInList NonMainTrackWireTypes) }
        .single()[MaxCommitIndexExpr] ?: -1

    WatchdogTurnBarrierSnapshot(
        agentId = agentId,
        rootAgentId = locked.rootAgentId,
        revertClock = locked.revertClock,
        turnClock = locked.turnClock,
        stoppedThrough = stoppedThrough,
        activeLeaseId = activeLeaseId,
        sealedTurnClock = sealedTurnClock,
        transitioned = transitioned,
        frontierKind = locked.frontierKind,
        lastErrorTurnClock = locked.lastErrorTurnClock,
        mainTrackIndex = mainTrackIndex,
    )
}

/** Scans `idx_agents_unclosed_turn` for fallback unclosed-turn reconciliation (§四.2). */
public suspend fun PostgresDatabase.scanUnclosedTurnAgents(
    limit: Int = 100,
    afterAgentId: AgentId? = null,
): List<UnclosedTurnAgentRow> =
    suspendTransaction {
        val jdbc = connection.connection as Connection
        jdbc.prepareStatement(
            """
            SELECT agent_id, turn_clock, stopped_through, active_lease_id
            FROM agents
            WHERE stopped_through < turn_clock
              AND agent_id > ?
            ORDER BY agent_id ASC
            LIMIT ?
            """.trimIndent(),
        ).use { stmt ->
            stmt.setInt(1, afterAgentId?.value ?: Int.MIN_VALUE)
            stmt.setInt(2, limit)
            stmt.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) {
                        val lease = rs.getString(4) ?: continue
                        add(
                            UnclosedTurnAgentRow(
                                agentId = AgentId(rs.getInt(1)),
                                turnClock = TurnClock(rs.getLong(2)),
                                stoppedThrough = TurnClock(rs.getLong(3)),
                                activeLeaseId = lease,
                            ),
                        )
                    }
                }
            }
        }
    }

private fun JdbcTransaction.emitAgentStoppedInTx(
    schema: String,
    locked: LockedAgentMetadata,
    turnClock: TurnClock,
    now: Instant,
) {
    if (turnClock.value <= 0L) return
    val eventId = DynamicEventId.Stopped(locked.agentId, turnClock).encode()
    emitDynamicEventInTx(
        schema = schema,
        eventId = eventId,
        payload = DynamicEventRecordPayload(
            ownerAgentId = null,
            authScope = DynamicEventAuthScope(
                rootAgentId = locked.rootAgentId,
                agentId = locked.agentId,
                parentAgentId = locked.parentAgentId,
            ),
            body = DynamicEventBody.AgentStopped(locked.agentId, turnClock),
        ),
        now = now,
        allowInsertOnEmit = true,
    )
}

/** Borrows the caller's repeatable-read transaction; no second connection or observable state. */
public fun JdbcTransaction.agentSnapshotStorage(
    agentId: AgentId,
    requireReader: suspend () -> Unit,
): KodexAgentStorage? {
    val head = timelineHeadOrNull(agentId.value) ?: return null
    return object : AgentReads(agentId, head) {
        override suspend fun <T> read(expectedRevertClock: RevertClock?, block: JdbcTransaction.() -> T): T {
            requireReader()
            expectedRevertClock?.let { checkRevertClock(it, head.revertClock) }
            return block(this@agentSnapshotStorage)
        }
    }
}

private class StandaloneReads(
    agentId: AgentId,
    private val database: PostgresDatabase,
    private val dispatcher: CoroutineDispatcher,
    private val requireAccess: () -> Unit,
) : AgentReads(agentId) {
    override suspend fun <T> read(expectedRevertClock: RevertClock?, block: JdbcTransaction.() -> T): T =
        database.suspendTransaction(dispatcher) {
            if (expectedRevertClock != null) exec("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ")
            requireAccess()
            expectedRevertClock?.let { checkRevertClock(it, readRevertClock()) }
            block()
        }
}

/**
 * PostgreSQL-backed [MutableObservableKodexAgentStorage] for one [agentId].
 *
 * All in-tree writes enforce §四.1 global lock order (`acquireSessionTreeSharedLock` -> ascending
 * `agents` locks -> lower-level tables) and PG v10 turn-barrier / dynamic-event invariants.
 */
public class PostgresAgentStorage private constructor(
    private val database: PostgresDatabase,
    public override val agentId: AgentId,
    private val dispatcher: CoroutineDispatcher,
    private val requireAccess: () -> Unit,
    private val onHistoryChanged: ((Set<AgentCommitType>?) -> Unit)?,
    private val onSessionGroupsChanged: (() -> Unit)?,
    initialHead: TimelineHead,
    private val reads: StandaloneReads = StandaloneReads(agentId, database, dispatcher, requireAccess),
) : MutableObservableKodexAgentStorage, DynamicEventAgentStorage, KodexAgentStorage by reads {
    public constructor(
        database: PostgresDatabase,
        agentId: AgentId,
        dispatcher: CoroutineDispatcher = database.ioDispatcher,
        requireAccess: () -> Unit = {},
        onHistoryChanged: ((Set<AgentCommitType>?) -> Unit)? = null,
        onSessionGroupsChanged: (() -> Unit)? = null,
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
        public suspend fun open(
            database: PostgresDatabase,
            agentId: AgentId,
            dispatcher: CoroutineDispatcher = database.ioDispatcher,
            requireAccess: () -> Unit = {},
            onHistoryChanged: ((Set<AgentCommitType>?) -> Unit)? = null,
            onSessionGroupsChanged: (() -> Unit)? = null,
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
    private val schema: String = database.config.schema
    private val publishMutex = Mutex()
    private val observableTail = MutableStateFlow(initialHead.headIndex)
    private val observableNonce = MutableStateFlow(initialHead.revertClock.value)
    public override val latestIndexFlow: StateFlow<Int> = observableTail.asStateFlow()
    public override val cacheNonce: StateFlow<Long> = observableNonce.asStateFlow()

    private fun publishTimelineHead(head: TimelineHead) {
        observableNonce.value = head.revertClock.value
        observableTail.value = head.headIndex
    }

    public suspend fun refreshObservableState() {
        publishMutex.withLock { publishTimelineHead(currentHead()) }
    }

    private suspend fun <T> writeTimeline(
        lockParentAscending: Boolean = false,
        lockForWrite: (JdbcTransaction.() -> LockedAgentMetadata)? = null,
        block: JdbcTransaction.(LockedAgentMetadata) -> WriteOutcome<T>,
    ): T {
        currentCoroutineContext().ensureActive()
        return publishMutex.withLock {
            withContext(NonCancellable) {
                withContext(dispatcher) {
                    requireAccess()
                    val outcome = database.suspendTransactionRetryingDrift {
                        val locked = lockForWrite?.invoke(this) ?: lockSelfInTree(lockParentAscending)
                        block(locked)
                    }
                    outcome.head?.let(::publishTimelineHead)
                    if (outcome.catalogChanged) onSessionGroupsChanged?.invoke()
                    if (outcome.head != null) onHistoryChanged?.invoke(outcome.changedTypes)
                    outcome.result
                }
            }
        }
    }

    private fun JdbcTransaction.lockSelfInTree(lockParentAscending: Boolean): LockedAgentMetadata {
        val jdbc = connection.connection as Connection
        val pre = jdbc.prepareStatement("SELECT root_agent_id, parent_agent_id FROM agents WHERE agent_id = ?").use { stmt ->
            stmt.setInt(1, sqlAgentId)
            stmt.executeQuery().use { rs ->
                if (!rs.next()) throw NoSuchElementException("Missing agent $agentId.")
                val root = AgentId(rs.getInt(1))
                val parent = rs.getInt(2).let { if (rs.wasNull()) null else AgentId(it) }
                root to parent
            }
        }
        val (preRoot, preParent) = pre
        acquireSessionTreeSharedLock(preRoot)
        val agentLocks = LinkedHashMap<AgentId, RowLockMode>()
        if (lockParentAscending && preParent != null) {
            mergeRowLock(agentLocks, preParent, RowLockMode.KeyShare)
        }
        mergeRowLock(agentLocks, agentId, RowLockMode.NoKeyUpdate)
        val lockedMap = lockAgentsAscending(agentLocks)
        val self = lockedMap[agentId] ?: throw NoSuchElementException("Missing agent $agentId.")
        if (self.rootAgentId != preRoot || self.parentAgentId != preParent) {
            throw LockOrderDriftException("Agent $agentId hierarchy drifted during lock acquisition.")
        }
        return self
    }

    public suspend fun getWorkspace(): AgentCwd = reads.read {
        checkNotNull(queryAgentCwd(agentId)) { "Agent has no workspace." }
    }

    private fun mainTrackIndex(): MainTrackCommitIndex =
        AgentCommitsTable.select(MaxCommitIndexExpr)
            .where { (AgentCommitsTable.agentId eq sqlAgentId) and (AgentCommitsTable.type notInList NonMainTrackWireTypes) }
            .single()[MaxCommitIndexExpr] ?: -1

    public override suspend fun beginTurn(
        leaseId: String?,
        expectedTurnClock: TurnClock?,
        confirmedClosedLeaseId: String?,
    ): Pair<TimelineHead, MainTrackFrontier> = database.suspendTransactionRetryingDrift {
        requireAccess()
        val locked = lockSelfInTree(lockParentAscending = false)
        val jdbc = connection.connection as Connection
        val currentBarrier = TurnBarrierSnapshot(locked.turnClock, locked.stoppedThrough, locked.activeLeaseId)

        currentBarrier.checkStartLease(leaseId, expectedTurnClock)
        if (leaseId == null) {
            if (locked.turnClock.value == Long.MAX_VALUE) {
                throw DynamicEventException(DynamicEventErrorCode.GenerationExhausted, "Agent $agentId turn_clock is exhausted.")
            }
            val nextTurn = locked.turnClock.value + 1L
            val syntheticLease = "unmanaged:$nextTurn"
            jdbc.prepareStatement(
                "UPDATE agents SET stopped_through = turn_clock, turn_clock = ?, active_lease_id = ? WHERE agent_id = ?",
            ).use { stmt ->
                stmt.setLong(1, nextTurn)
                stmt.setString(2, syntheticLease)
                stmt.setInt(3, sqlAgentId)
                check(stmt.executeUpdate() == 1)
            }
            return@suspendTransactionRetryingDrift TimelineHead(locked.revertClock, tailUnsafe(sqlAgentId)) to
                MainTrackFrontier(locked.revertClock, TurnClock(nextTurn), mainTrackIndex())
        }

        // Idempotent re-read if this exact lease already activated the current open turn.
        if (locked.activeLeaseId == leaseId && locked.stoppedThrough.value < locked.turnClock.value) {
            return@suspendTransactionRetryingDrift TimelineHead(locked.revertClock, tailUnsafe(sqlAgentId)) to
                MainTrackFrontier(locked.revertClock, locked.turnClock, mainTrackIndex())
        }

        if (expectedTurnClock != null && expectedTurnClock != locked.turnClock) {
            throw TurnBarrierMismatchException(expectedTurnClock, leaseId, currentBarrier)
        }

        if (locked.stoppedThrough.value < locked.turnClock.value) {
            if (confirmedClosedLeaseId != null && locked.activeLeaseId == confirmedClosedLeaseId) {
                // Seal the confirmed-released prior turn before advancing to the new turn.
                jdbc.prepareStatement(
                    "UPDATE agents SET stopped_through = turn_clock, active_lease_id = NULL WHERE agent_id = ?",
                ).use { stmt ->
                    stmt.setInt(1, sqlAgentId)
                    check(stmt.executeUpdate() == 1)
                }
                emitAgentStoppedInTx(schema, locked, locked.turnClock, pgClockTimestamp())
            } else {
                throw TurnBarrierMismatchException(expectedTurnClock, leaseId, currentBarrier)
            }
        }

        if (locked.turnClock.value == Long.MAX_VALUE) {
            throw DynamicEventException(DynamicEventErrorCode.GenerationExhausted, "Agent $agentId turn_clock is exhausted.")
        }
        val nextTurn = locked.turnClock.value + 1L
        jdbc.prepareStatement(
            "UPDATE agents SET turn_clock = ?, active_lease_id = ? WHERE agent_id = ?",
        ).use { stmt ->
            stmt.setLong(1, nextTurn)
            stmt.setString(2, leaseId)
            stmt.setInt(3, sqlAgentId)
            check(stmt.executeUpdate() == 1)
        }
        TimelineHead(locked.revertClock, tailUnsafe(sqlAgentId)) to
            MainTrackFrontier(locked.revertClock, TurnClock(nextTurn), mainTrackIndex())
    }

    public override suspend fun stopTurn(
        turnClock: TurnClock,
        leaseId: String,
    ): TurnStopResult = database.suspendTransactionRetryingDrift {
        requireAccess()
        val locked = lockSelfInTree(lockParentAscending = false)
        val jdbc = connection.connection as Connection
        if (locked.turnClock == turnClock &&
            locked.activeLeaseId == leaseId &&
            locked.stoppedThrough.value < locked.turnClock.value
        ) {
            jdbc.prepareStatement(
                "UPDATE agents SET stopped_through = turn_clock, active_lease_id = NULL WHERE agent_id = ?",
            ).use { stmt ->
                stmt.setInt(1, sqlAgentId)
                check(stmt.executeUpdate() == 1)
            }
            emitAgentStoppedInTx(schema, locked, turnClock, pgClockTimestamp())
            TurnStopResult(turnClock = turnClock, stoppedThrough = turnClock, transitioned = true, matchedLease = true)
        } else {
            TurnStopResult(
                turnClock = locked.turnClock,
                stoppedThrough = locked.stoppedThrough,
                transitioned = false,
                matchedLease = false,
            )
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
        replayThrough: Int?,
        expectedLeaseId: String?,
        pendingDrafts: List<PendingToolDraft>?,
        sourceEventIds: Map<Int, String>,
    ): Int {
        if (replayThrough != null) {
            val expectedMain = requireNotNull(mainTrackIndex) {
                "replayThrough requires a non-null mainTrackIndex."
            }
            require(replayThrough >= expectedMain) {
                "replayThrough ($replayThrough) must be >= mainTrackIndex ($expectedMain)."
            }
        }
        val containsFailure = commits.any { it is StableError }
        val drafts = pendingDrafts.orEmpty().filterIsInstance<PendingToolDraft.Await>()
        val parsed = drafts.associateWith { draft ->
            try {
                Result.success(parseWaitTargets(draft.intent.arguments.eventIds.orEmpty()))
            } catch (error: DynamicEventException) {
                Result.failure(error)
            }
        }
        val targets = parsed.values.flatMap { it.getOrNull().orEmpty() }.distinctBy { it.first }
        var targetLocks: WaitTargetLocks? = null
        val lockBatch: (JdbcTransaction.() -> LockedAgentMetadata)? = if (targets.isEmpty()) null else ({
            val root = lookupRootAgentId(agentId) ?: throw NoSuchElementException("Missing agent $agentId")
            val agents = mutableMapOf(agentId to RowLockMode.NoKeyUpdate)
            if (containsFailure) {
                AgentsTable.select(AgentsTable.parentAgentId).where { AgentsTable.agentId eq sqlAgentId }
                    .singleOrNull()?.get(AgentsTable.parentAgentId)?.let { agents[AgentId(it)] = RowLockMode.KeyShare }
            }
            val locks = lockWaitTargets(targets, mapOf(root to TreeLockMode.Shared), agents) {
                val prior = activeBuiltinIds()
                lockEventAwaitsAscending(prior)
                findEventsByWaitsUnlocked(waitConnection, prior)
            }
            targetLocks = locks
            locks.agents[agentId] ?: throw NoSuchElementException("Missing agent $agentId")
        })
        return writeTimeline(lockParentAscending = containsFailure, lockForWrite = lockBatch) { locked ->
            checkWriteFrontier(locked, revertClock, turnClock, expectedLeaseId, mainTrackIndex)
            val currentHead = tailUnsafe(sqlAgentId)
            if (replayThrough != null && currentHead > replayThrough && ReplayDriftWireTypes.isNotEmpty()) {
                val drifted = AgentCommitsTable
                    .select(AgentCommitsTable.commitIndex)
                    .where {
                        (AgentCommitsTable.agentId eq sqlAgentId) and
                            AgentCommitsTable.commitIndex.between(replayThrough + 1, currentHead) and
                            (AgentCommitsTable.type inList ReplayDriftWireTypes)
                    }
                    .limit(1)
                    .singleOrNull() != null
                if (drifted) {
                    throw MainTrackFrontierMismatchException(
                        turnClock,
                        mainTrackIndex,
                        MainTrackFrontier(locked.revertClock, locked.turnClock, checkNotNull(mainTrackIndex)),
                        expectedReplayThrough = replayThrough,
                        actualHeadIndex = currentHead,
                    )
                }
            }

            // Materialize unanchored PendingAwaitIntents against PG's authoritative clock inside the write lock.
            val effectiveCommits = if (pendingDrafts != null) {
                require(commits.none { it is UnstableSnapshot }) {
                    "pendingDrafts cannot be combined with an explicit UnstableSnapshot."
                }
                val pgNow = pgClockTimestamp()
                val materialized = pendingDrafts.map { draft ->
                    when (draft) {
                        is PendingToolDraft.Ready -> draft.record
                        is PendingToolDraft.Await -> {
                            val args = draft.intent.arguments
                            val validated = try {
                                val ids = parsed.getValue(draft).getOrThrow()
                                if (ids.isEmpty()) emptyList() else validateWaitTargets(
                                    ids, builtinAuthorizer(locked), checkNotNull(targetLocks),
                                ).also { it.firstReadyOrThrow() }
                            } catch (error: DynamicEventException) {
                                return@map PendingInvalidToolCall(
                                    draft.callId, draft.intent.itemId,
                                    PendingInvalidToolInvocation.Function(
                                        "await_event", arguments = OpenAiJsonCodec.encodeToString(AwaitEventArguments.serializer(), args),
                                    ),
                                    error.message ?: error.code.wireCode,
                                )
                            }
                            val timeoutAt = args.timeoutAt(pgNow)
                            val (awaitId, _) = registerBuiltinWaitLockedInTx(
                                schema = schema,
                                agentId = agentId,
                                epoch = locked.revertClock,
                                callId = draft.intent.callId,
                                targetEventIds = args.eventIds.orEmpty(),
                                validatedTargets = validated,
                                expiresAt = timeoutAt,
                                now = pgNow,
                            )
                            draft.intent.anchor(pgNow, awaitId)
                        }
                    }
                }
                commits + UnstableSnapshot(materialized)
            } else {
                commits
            }

            val index = nextIndex(currentHead)
            val outcome = appendBatch(
                sqlAgentId = sqlAgentId,
                locked = locked,
                commitIndex = index,
                commits = effectiveCommits,
                timestamp = timestamp,
                result = index,
                explicitSourceEventIds = sourceEventIds,
            )

            // If this batch cleared waits (e.g. UnstableSnapshot(emptyList()) or StableError), terminate & close
            // any built-in waits no longer present in the new snapshot (preserving frozen result_json!).
            val snapshot = effectiveCommits.filterIsInstance<UnstableSnapshot>().lastOrNull()
            val failure = effectiveCommits.filterIsInstance<StableError>().lastOrNull()
            if (snapshot != null || failure != null) {
                val survivingAwaitIds = snapshot?.events.orEmpty()
                    .mapNotNull { record ->
                        when (record) {
                            is PendingAwait -> record.awaitId
                            is PendingSpawnTerminalAwait -> record.awaitId
                            else -> null
                        }
                    }
                    .toSet()
                if (failure != null) {
                    terminateActiveBuiltinWaitsInTx(
                        locked = locked,
                        survivingAwaitIds = emptySet(),
                        reason = "TURN_FAILED",
                    )
                    if (!locked.isRoot) {
                        checkNotNull(
                            markAgentCompletedInTransaction(agentId, AgentCompletionOutcome.Failure, failure.message, schema),
                        )
                    }
                } else if (snapshot != null) {
                    terminateActiveBuiltinWaitsInTx(
                        locked = locked,
                        survivingAwaitIds = survivingAwaitIds,
                        reason = "WAIT_CLEARED",
                    )
                }
            }
            outcome
        }
    }

    /**
     * Two-step durable pre-allocation for `PendingSpawnTerminal` (§四.4):
     * Atomically allocates `ref` from `terminal_ref_seq`, updates `PendingSpawnTerminal` with
     * `(terminalId = ref, dispatchTicket)`, inserts the terminal preparing ticket in `dynamic_events`,
     * and registers Owner interest iff `pending.arguments.notifyOnExit`.
     * Idempotent if `pending` is already bound to `(ref, ticket)`.
     */
    public override suspend fun bindPendingSpawnTerminalIfAt(
        revertClock: RevertClock,
        turnClock: TurnClock,
        expectedLeaseId: String?,
        pending: PendingSpawnTerminal,
        dispatchTicket: String,
        environmentId: String,
        prepareDeadline: Instant,
        timestamp: Instant,
    ): BoundPendingSpawnTerminal = writeTimeline { locked ->
        checkWriteFrontier(locked, revertClock, turnClock, expectedLeaseId)
        val previous = latestPending()
        val position = previous.indexOfFirst { it is PendingSpawnTerminal && it.callId == pending.callId && it.itemId == pending.itemId }
        if (position < 0) throw PendingRecordMismatchException()
        val existing = previous[position] as PendingSpawnTerminal
        if (existing.terminalId != null && existing.dispatchTicket != null) {
            return@writeTimeline WriteOutcome(
                head = null,
                result = BoundPendingSpawnTerminal(
                    updatedPending = existing,
                    terminalId = checkNotNull(existing.terminalId),
                    dispatchTicket = checkNotNull(existing.dispatchTicket),
                    commitIndex = null,
                ),
            )
        }
        val ref = allocateTerminalRef(schema)
        val bound = existing.copy(terminalId = ref, dispatchTicket = dispatchTicket)
        val updated = previous.toMutableList().apply { this[position] = bound }
        val index = nextIndex(tailUnsafe(sqlAgentId))
        val outcome = appendBatch(
            sqlAgentId = sqlAgentId,
            locked = locked,
            commitIndex = index,
            commits = listOf(UnstableSnapshot(updated)),
            timestamp = timestamp,
            result = BoundPendingSpawnTerminal(bound, ref, dispatchTicket, index),
        )
        insertTerminalPreparingEventInTx(
            ref = ref,
            payload = TerminalPreparingPayload(
                dispatchTicket = dispatchTicket,
                environmentId = environmentId,
                ownerAgentId = agentId.takeIf { existing.arguments.notifyOnExit },
                rootAgentId = locked.rootAgentId,
                notifyOnExit = existing.arguments.notifyOnExit,
                callId = existing.callId,
            ),
            deadline = prepareDeadline,
        )
        if (existing.arguments.notifyOnExit) {
            registerOwnerInterestInTx(DynamicEventId.Exited(ref).encode(), agentId, ownerEpoch = null)
        }
        outcome
    }

    /**
     * Atomically replaces `PendingSpawnTerminal` with `PendingSpawnTerminalAwait` AND registers the
     * managed `builtin` wait watching `terminal:<ref>:exited` + timeout in ONE PG transaction (§四.4).
     * Early-arrival terminal exit facts immediately freeze `result_json` and enqueue `wait:<awaitId>`.
     */
    public override suspend fun replacePendingWithTerminalAwaitIfAt(
        revertClock: RevertClock,
        turnClock: TurnClock,
        expectedLeaseId: String?,
        oldPending: PendingSpawnTerminal,
        startedAt: Instant,
        timeoutSeconds: Long,
        timestamp: Instant,
    ): TerminalAwaitTransition {
        require(timeoutSeconds > 0L) { "timeoutSeconds must be positive: $timeoutSeconds" }
        val ref = requireNotNull(oldPending.terminalId) { "PendingSpawnTerminal must be bound to a terminalId before awaiting." }
        return writeTimeline { locked ->
            checkWriteFrontier(locked, revertClock, turnClock, expectedLeaseId)
            val previous = latestPending()
            val position = previous.indexOf(oldPending)
            if (position < 0) throw PendingRecordMismatchException()
            val pgNow = pgClockTimestamp()
            val timeoutAt = (pgNow + timeoutSeconds.seconds).normalizeToPostgresMicros()
            val (awaitId, immediateOutcome) = registerBuiltinWaitLockedInTx(
                schema = schema,
                agentId = agentId,
                epoch = locked.revertClock,
                callId = oldPending.callId,
                targetEventIds = listOf(DynamicEventId.Exited(ref).encode()),
                expiresAt = timeoutAt,
                now = pgNow,
            )
            val newPending = PendingSpawnTerminalAwait(
                callId = oldPending.callId,
                itemId = oldPending.itemId,
                arguments = oldPending.arguments,
                terminalId = ref,
                startedAt = startedAt.normalizeToPostgresMicros(),
                timeoutAt = timeoutAt,
                awaitId = awaitId,
            )
            val records = previous.toMutableList().apply { this[position] = newPending }
            val index = nextIndex(tailUnsafe(sqlAgentId))
            appendBatch(
                sqlAgentId = sqlAgentId,
                locked = locked,
                commitIndex = index,
                commits = listOf(UnstableSnapshot(records)),
                timestamp = timestamp,
                result = TerminalAwaitTransition(index, awaitId, newPending, immediateOutcome),
            )
        }
    }

    /**
     * Atomically settles a batch of pending built-in waits (`PendingAwait` / `PendingSpawnTerminalAwait`)
     * under strict §四.1 lock order (`Tree Shared -> Agent -> batch Ws ascending -> competing events C ↑`):
     * - Re-reads every wait `W`: preserves already-frozen `result_json`; for unresolved `W`, runs the
     *   unified §五.1 `resolveWaitInTx` (checking visible real facts first before falling back to
     *   interruption).
     * - Marks every settled `W` consumed (`consumed_at = pgNow, retain_until`), cleans up its outbox
     *   obligations (`wait:<W>` & `wait-retry:<W>:%`), and runs `closeWaitsBatchInTx` (no extra outbox
     *   row emitted for directly consumed waits!).
     * - Appends the updated `UnstableSnapshot`, completed tool commits, and any trailing inbound commits
     *   in ONE transaction with `source_event_id` deduplication.
     */
    public override suspend fun settleBuiltinAwaitsBatchIfAt(
        revertClock: RevertClock,
        turnClock: TurnClock,
        expectedLeaseId: String?,
        targets: List<PendingRecord>,
        trailingCommits: List<AgentCommit>,
        trailingSourceEventIds: Map<Int, String>,
        buildCompletedCommit: (PendingRecord, EventOutcome?, Instant) -> AgentCommit.CompletedTool,
        timestamp: Instant,
    ): BuiltinAwaitBatchSettlementResult = writeTimeline { locked ->
        checkWriteFrontier(locked, revertClock, turnClock, expectedLeaseId)
        val previous = latestPending()
        val targetSet = targets.toSet()
        for (t in targets) {
            if (t !in previous) throw PendingRecordMismatchException()
        }
        val pgNow = pgClockTimestamp()
        val awaitIds = targets.mapNotNull { record ->
            when (record) {
                is PendingAwait -> record.awaitId
                is PendingSpawnTerminalAwait -> record.awaitId
                else -> null
            }
        }

        val jdbc = connection.connection as Connection
        // Level 5: lock batch Ws ascending.
        val lockedWaits = lockEventAwaitsAscending(awaitIds)
        // Level 6: lock all competing target events + private timeouts in COLLATE "C" ascending order.
        val allTargetEvents = findEventsByWaitsUnlocked(jdbc, lockedWaits.keys) +
            lockedWaits.keys.map { DynamicEventId.Timeout(it).encode() }
        val lockedEvents = lockDynamicEventsAscending(allTargetEvents)

        val resolvedOutcomes = LinkedHashMap<AwaitId, EventOutcome>()
        val consumedIds = LinkedHashSet<AwaitId>()
        val closedForJobCancel = LinkedHashSet<AwaitId>()
        for (awaitId in awaitIds.sortedBy { it.value }) {
            val wait = lockedWaits[awaitId] ?: continue
            val existing = wait.decodedOutcomeOrNull()
            if (existing != null) {
                resolvedOutcomes[awaitId] = existing
                if (wait.consumedAt == null) {
                    markManagedWaitConsumedInTx(jdbc, agentId, awaitId, pgNow)
                }
                consumedIds += awaitId
            } else {
                when (
                    val res = resolveWaitInTx(
                        schema = schema,
                        wait = wait,
                        lockedEvents = lockedEvents,
                        now = pgNow,
                        directConsume = true,
                        cancelExpiryJob = false,
                    )
                ) {
                    is WaitResolutionResult.Resolved -> {
                        resolvedOutcomes[awaitId] = res.outcome
                        consumedIds += awaitId
                        closedForJobCancel += awaitId
                    }
                    is WaitResolutionResult.AlreadyResolved -> {
                        resolvedOutcomes[awaitId] = res.outcome
                        markManagedWaitConsumedInTx(jdbc, agentId, awaitId, pgNow)
                        consumedIds += awaitId
                    }
                    WaitResolutionResult.StillPending -> {
                        // Still no visible fact: yield/interrupted settlement consumes W directly.
                        val interrupted = EventOutcome.DeliveryFailed("INTERRUPTED")
                        val encoded = DynamicEventJson.encodeToString(EventOutcome.serializer(), interrupted)
                        val retainUntil = (pgNow + DefaultAwaitResultRetention).normalizeToPostgresMicros()
                        jdbc.prepareStatement(
                            "UPDATE event_awaits SET result_json = ?, consumed_at = ?, retain_until = ? WHERE await_id = ? AND result_json IS NULL",
                        ).use { stmt ->
                            stmt.setString(1, encoded)
                            stmt.setObject(2, pgNow.toJavaInstant().atOffset(ZoneOffset.UTC))
                            stmt.setObject(3, retainUntil.toJavaInstant().atOffset(ZoneOffset.UTC))
                            stmt.setLong(4, awaitId.value)
                            stmt.executeUpdate()
                        }
                        cleanupWaitOutboxObligationsInTx(agentId, awaitId)
                        closeWaitsBatchInTx(listOf(awaitId), cancelExpiryJob = false)
                        consumedIds += awaitId
                        closedForJobCancel += awaitId
                    }
                }
            }
        }

        // Level 9: Cancel ALL closed ExpireAwait jobs in ONE strictly ascending (kind C, job_key C) pass.
        if (closedForJobCancel.isNotEmpty()) {
            val sortedRefs = closedForJobCancel.map { ExpireAwaitJob.ref(it.value) }.sortedBy { it.key.value }
            withJobs {
                for (ref in sortedRefs) cancelIfPresent(ref)
            }
        }

        val remaining = previous.filterNot { it in targetSet }
        val completedTools = targets.map { record ->
            val wId = when (record) {
                is PendingAwait -> record.awaitId
                is PendingSpawnTerminalAwait -> record.awaitId
                else -> null
            }
            buildCompletedCommit(record, wId?.let { resolvedOutcomes[it] }, pgNow)
        }
        val absorbedTerminalRefs = completedTools.filterIsInstance<StableSpawnTerminal>().mapNotNull { commit ->
            val out = (commit.result as? StableSpawnTerminalResult.Output)?.value
            if (out != null && out.status != TerminalExecutionStatus.Running) out.terminalId else null
        }.toSet()
        val absorbedEventIds = absorbedTerminalRefs.mapTo(LinkedHashSet()) { DynamicEventId.Exited(it).encode() }

        // Gather all candidate event IDs from trailing commits AND resolved Owner outcomes to deduplicate atomically.
        val candidateSourceIds = LinkedHashSet<String>()
        candidateSourceIds += trailingSourceEventIds.values
        for (commit in trailingCommits) {
            when (commit) {
                is StableTerminalExitedEvent -> commit.terminalId?.let { candidateSourceIds += DynamicEventId.Exited(it).encode() }
                is StableSubagentCompletedEvent -> commit.completionEventId?.let { candidateSourceIds += it }
                else -> Unit
            }
        }
        for (outcome in resolvedOutcomes.values) {
            if (outcome is EventOutcome.Occurred && outcome.ownerAgentId == agentId) {
                candidateSourceIds += outcome.eventId
            }
        }
        val alreadyCommitted = queryCommittedSourceEventIds(sqlAgentId, candidateSourceIds)
        val emittedSourceIds = LinkedHashSet<String>(alreadyCommitted.size + absorbedEventIds.size).apply {
            addAll(alreadyCommitted)
            addAll(absorbedEventIds)
        }

        val effectiveTrailing = mutableListOf<AgentCommit>()
        val effectiveTrailingSourceIds = LinkedHashMap<Int, String>()
        // 1. Keep non-duplicate caller trailing commits (e.g. from an inbound Steer that woke AwaitPending).
        for ((idx, commit) in trailingCommits.withIndex()) {
            val eventId = trailingSourceEventIds[idx] ?: when (commit) {
                is StableTerminalExitedEvent -> commit.terminalId?.let { DynamicEventId.Exited(it).encode() }
                is StableSubagentCompletedEvent -> commit.completionEventId
                else -> null
            }
            if (eventId != null && !emittedSourceIds.add(eventId)) continue
            val outIdx = effectiveTrailing.size
            effectiveTrailing += commit
            if (eventId != null) effectiveTrailingSourceIds[outIdx] = eventId
        }
        // 2. Supplement any Owner steerable body for directly-resolved Occurred outcomes where currentAgent == ownerAgentId
        //    and the body was neither already committed nor absorbed by a tool result / trailing commit (§五.1 item 5).
        for (outcome in resolvedOutcomes.values) {
            if (outcome !is EventOutcome.Occurred || outcome.ownerAgentId != agentId) continue
            if (outcome.eventId in emittedSourceIds) continue
            val decoded = runCatching {
                DynamicEventJson.decodeFromString(DynamicEventRecordPayload.serializer(), outcome.payloadJson)
            }.getOrNull() ?: continue
            val steerable = decoded.toOwnerSteerableOrNull(outcome.eventId) ?: continue
            emittedSourceIds += outcome.eventId
            val outIdx = effectiveTrailing.size
            effectiveTrailing += steerable
            effectiveTrailingSourceIds[outIdx] = outcome.eventId
        }

        val prefix = listOf<AgentCommit>(UnstableSnapshot(remaining)) + completedTools
        val shiftedTrailingSourceIds = effectiveTrailingSourceIds.mapKeys { (idx, _) -> idx + prefix.size }
        val index = nextIndex(tailUnsafe(sqlAgentId))
        appendBatch(
            sqlAgentId = sqlAgentId,
            locked = locked,
            commitIndex = index,
            commits = prefix + effectiveTrailing,
            timestamp = timestamp,
            result = BuiltinAwaitBatchSettlementResult(index, resolvedOutcomes, consumedIds, absorbedTerminalRefs),
            explicitSourceEventIds = shiftedTrailingSourceIds,
        )
    }

    /**
     * Authoritatively inspects a single managed `event_awaits` row (read-only) for `TurnRunner`
     * when processing a `BuiltinAwaitEvent` control or recovering an orphaned/corrupted head.
     */
    public override suspend fun inspectManagedWait(awaitId: AwaitId): ManagedWaitSnapshot? =
        inspectManagedWaits(listOf(awaitId))[awaitId]

    public override suspend fun inspectManagedWaits(awaitIds: Collection<AwaitId>): Map<AwaitId, ManagedWaitSnapshot> {
        if (awaitIds.isEmpty()) return emptyMap()
        return database.suspendTransaction(dispatcher) {
            requireAccess()
            val ids = waitConnection.createArrayOf("int8", awaitIds.map { it.value }.toTypedArray())
            try {
                waitConnection.prepareStatement(
                    "SELECT $WaitColumns FROM event_awaits WHERE agent_id = ? AND mode IN ('builtin','acp') AND await_id = ANY(?)",
                ).use {
                    it.setInt(1, sqlAgentId)
                    it.setArray(2, ids)
                    it.executeQuery().use { rs ->
                        buildMap {
                            while (rs.next()) {
                                val row = rs.readEventAwaitRecord()
                                put(row.awaitId, ManagedWaitSnapshot(row.awaitId, row.agentId, row.epoch, row.callId,
                                    row.decodedOutcomeOrNull(), row.consumedAt != null))
                            }
                        }
                    }
                }
            } finally {
                ids.free()
            }
        }
    }

    public override suspend fun listUnconsumedAcpWaits(): List<UnconsumedAcpWaitRecord> = database.suspendTransaction(dispatcher) {
        requireAccess()
        waitConnection.prepareStatement(
            "SELECT $WaitColumns FROM event_awaits WHERE agent_id = ? AND mode = 'acp' AND consumed_at IS NULL ORDER BY await_id",
        ).use {
            it.setInt(1, sqlAgentId)
            it.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) {
                        val row = rs.readEventAwaitRecord()
                        add(UnconsumedAcpWaitRecord(row.awaitId, row.scopeKey(), row.decodedOutcomeOrNull()))
                    }
                }
            }
        }
    }

    public override suspend fun closeArbitratedAcpWaits(
        closableWaits: Collection<Pair<AcpWaitScopeKey, AwaitId>>,
        terminationReason: String,
        timestamp: Instant,
    ): Set<AwaitId> = database.suspendTransactionRetryingDrift(dispatcher) {
        requireAccess()
        lockSelfInTree(false)
        val allowed = closableWaits.toSet()
        val rows = lockEventAwaitsAscending(allowed.map { it.second }).values.filter {
            it.agentId == agentId && it.mode == EventWaitMode.Acp && it.consumedAt == null && (it.scopeKey() to it.awaitId) in allowed
        }
        finishAcpWaits(rows, terminationReason)
        rows.mapTo(linkedSetOf()) { it.awaitId }
    }

    public override suspend fun consumeSealedAcpWaitIfAt(
        revertClock: RevertClock,
        turnClock: TurnClock,
        expectedLeaseId: String?,
        awaitId: AwaitId,
        outcome: EventOutcome,
        timestamp: Instant,
    ): SealedAcpWaitConsumptionResult = writeTimeline { locked ->
        checkWriteFrontier(locked, revertClock, turnClock, expectedLeaseId)
        val row = lockEventAwaitsAscending(listOf(awaitId))[awaitId]
        if (row == null || row.consumedAt != null) {
            return@writeTimeline WriteOutcome(null, SealedAcpWaitConsumptionResult(true, null))
        }
        check(row.mode == EventWaitMode.Acp && row.agentId == agentId && row.epoch == revertClock)
        check(row.decodedOutcomeOrNull() == outcome) { "Sealed outcome differs from wait $awaitId" }
        val owner = (outcome as? EventOutcome.Occurred)?.takeIf {
            it.ownerAgentId == agentId && queryCommittedSourceEventIds(sqlAgentId, setOf(it.eventId)).isEmpty()
        }
        val commit = if (owner != null) {
            val payload = DynamicEventJson.decodeFromString(DynamicEventRecordPayload.serializer(), owner.payloadJson)
            checkNotNull(payload.toOwnerSteerableOrNull(owner.eventId))
        } else {
            StableDeveloperMessage(listOf(ContentItem.InputText("event await ${awaitId.value}: ${row.resultJson}")))
        }
        val index = nextIndex(tailUnsafe(sqlAgentId))
        val result = appendBatch(sqlAgentId, locked, index, listOf(commit), timestamp,
            SealedAcpWaitConsumptionResult(false, index), explicitSourceEventIds = owner?.let { mapOf(0 to it.eventId) }.orEmpty())
        finishAcpWaits(listOf(row), "CONSUMED")
        result
    }

    /**
     * Marks a resolved managed wait consumed (or terminates an unresolved wait with a terminal reason
     * while preserving any already-frozen `result_json`) and cleans up its outbox obligations.
     */
    public override suspend fun markManagedWaitTerminatedOrConsumed(
        awaitId: AwaitId,
        terminationReason: String,
    ): Boolean = database.suspendTransactionRetryingDrift {
        requireAccess()
        val locked = lockSelfInTree(lockParentAscending = false)
        val jdbc = connection.connection as Connection
        val wait = lockEventAwaitsAscending(listOf(awaitId))[awaitId]
            ?: return@suspendTransactionRetryingDrift false
        if (wait.agentId != agentId || wait.mode != EventWaitMode.Builtin) return@suspendTransactionRetryingDrift false
        if (wait.consumedAt != null) return@suspendTransactionRetryingDrift true
        val pgNow = pgClockTimestamp()
        val events = findEventsByWaitsUnlocked(jdbc, listOf(awaitId)) + DynamicEventId.Timeout(awaitId).encode()
        lockDynamicEventsAscending(events)
        val retainUntil = (pgNow + DefaultAwaitResultRetention).normalizeToPostgresMicros()
        if (wait.resultJson == null) {
            val encoded = DynamicEventJson.encodeToString(
                EventOutcome.serializer(),
                EventOutcome.DeliveryFailed(terminationReason),
            )
            jdbc.prepareStatement(
                "UPDATE event_awaits SET result_json = ?, consumed_at = ?, retain_until = ? WHERE await_id = ? AND result_json IS NULL",
            ).use { stmt ->
                stmt.setString(1, encoded)
                stmt.setObject(2, pgNow.toJavaInstant().atOffset(ZoneOffset.UTC))
                stmt.setObject(3, retainUntil.toJavaInstant().atOffset(ZoneOffset.UTC))
                stmt.setLong(4, awaitId.value)
                stmt.executeUpdate()
            }
            closeWaitsBatchInTx(listOf(awaitId), cancelExpiryJob = true)
        } else {
            markManagedWaitConsumedInTx(jdbc, locked.agentId, awaitId, pgNow)
        }
        cleanupWaitOutboxObligationsInTx(locked.agentId, awaitId)
        true
    }

    private fun JdbcTransaction.markManagedWaitConsumedInTx(
        jdbc: Connection,
        agentId: AgentId,
        awaitId: AwaitId,
        now: Instant,
    ) {
        val retainUntil = (now + DefaultAwaitResultRetention).normalizeToPostgresMicros()
        jdbc.prepareStatement(
            "UPDATE event_awaits SET consumed_at = COALESCE(consumed_at, ?), retain_until = COALESCE(retain_until, ?) WHERE await_id = ?",
        ).use { stmt ->
            stmt.setObject(1, now.toJavaInstant().atOffset(ZoneOffset.UTC))
            stmt.setObject(2, retainUntil.toJavaInstant().atOffset(ZoneOffset.UTC))
            stmt.setLong(3, awaitId.value)
            stmt.executeUpdate()
        }
        cleanupWaitOutboxObligationsInTx(agentId, awaitId)
    }

    private fun builtinAuthorizer(self: LockedAgentMetadata) = DynamicEventAuthorizer { id, scope, root, agent ->
        // Authenticated Agent CLI and built-in tools share Home-wide status/ask/schedule access.
        // A terminal created without an Agent has no implicit Agent reader.
        id !is DynamicEventId.Timeout && (id !is DynamicEventId.Exited || agent == self.agentId ||
            root != null || scope?.parentAgentId == self.agentId)
    }

    private fun JdbcTransaction.activeBuiltinIds(): List<AwaitId> =
        waitConnection.prepareStatement(
            "SELECT await_id FROM event_awaits WHERE agent_id = ? AND mode = 'builtin' AND consumed_at IS NULL ORDER BY await_id ASC",
        ).use { stmt ->
            stmt.setInt(1, sqlAgentId)
            stmt.executeQuery().use { rs ->
                buildList { while (rs.next()) add(AwaitId(rs.getLong(1))) }
            }
        }

    private fun JdbcTransaction.terminateActiveBuiltinWaitsInTx(
        locked: LockedAgentMetadata,
        survivingAwaitIds: Set<AwaitId>,
        reason: String,
    ) {
        val jdbc = connection.connection as Connection
        val candidateIds = activeBuiltinIds().filterNot { it in survivingAwaitIds }
        if (candidateIds.isEmpty()) return

        val lockedWaits = lockEventAwaitsAscending(candidateIds)
        val eventsToLock = findEventsByWaitsUnlocked(jdbc, lockedWaits.keys) +
            lockedWaits.keys.map { DynamicEventId.Timeout(it).encode() }
        lockDynamicEventsAscending(eventsToLock)

        val pgNow = pgClockTimestamp()
        val retainUntil = (pgNow + DefaultAwaitResultRetention).normalizeToPostgresMicros()
        val toClose = mutableListOf<AwaitId>()
        for (wait in lockedWaits.values.sortedBy { it.awaitId.value }) {
            if (wait.consumedAt != null) continue
            if (wait.resultJson == null) {
                val encoded = DynamicEventJson.encodeToString(EventOutcome.serializer(), EventOutcome.DeliveryFailed(reason))
                jdbc.prepareStatement(
                    "UPDATE event_awaits SET result_json = ?, consumed_at = ?, retain_until = ? WHERE await_id = ? AND result_json IS NULL",
                ).use { stmt ->
                    stmt.setString(1, encoded)
                    stmt.setObject(2, pgNow.toJavaInstant().atOffset(ZoneOffset.UTC))
                    stmt.setObject(3, retainUntil.toJavaInstant().atOffset(ZoneOffset.UTC))
                    stmt.setLong(4, wait.awaitId.value)
                    stmt.executeUpdate()
                }
                toClose += wait.awaitId
            } else {
                // Preserve already-frozen result_json while marking terminated consumption (§五.2).
                jdbc.prepareStatement(
                    "UPDATE event_awaits SET consumed_at = ?, retain_until = ? WHERE await_id = ? AND consumed_at IS NULL",
                ).use { stmt ->
                    stmt.setObject(1, pgNow.toJavaInstant().atOffset(ZoneOffset.UTC))
                    stmt.setObject(2, retainUntil.toJavaInstant().atOffset(ZoneOffset.UTC))
                    stmt.setLong(3, wait.awaitId.value)
                    stmt.executeUpdate()
                }
            }
            cleanupWaitOutboxObligationsInTx(locked.agentId, wait.awaitId)
        }
        if (toClose.isNotEmpty()) {
            closeWaitsBatchInTx(toClose, cancelExpiryJob = true)
        }
    }

    private fun checkWriteFrontier(
        locked: LockedAgentMetadata,
        revertClock: RevertClock,
        turnClock: TurnClock,
        expectedLeaseId: String? = null,
        expectedMainTrackIndex: MainTrackCommitIndex? = null,
    ) {
        checkRevertClock(revertClock, locked.revertClock)
        TurnBarrierSnapshot(locked.turnClock, locked.stoppedThrough, locked.activeLeaseId)
            .checkWriteLease(expectedLeaseId, turnClock)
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
        expectedLeaseId: String?,
    ): Int = writeTimeline { locked ->
        checkWriteFrontier(locked, revertClock, turnClock, expectedLeaseId)
        val index = nextIndex(tailUnsafe(sqlAgentId))
        val previous = latestPending()
        val updated = previous + pending
        appendBatch(sqlAgentId, locked, index, listOf(UnstableSnapshot(updated)), timestamp, index)
    }

    public override suspend fun settlePendingIfAt(
        revertClock: RevertClock,
        turnClock: TurnClock,
        pending: PendingRecord,
        completed: AgentCommit.CompletedTool?,
        timestamp: Instant,
        trailingCommits: List<AgentCommit>,
        expectedLeaseId: String?,
        sourceEventIds: Map<Int, String>,
        patchSettings: ((KodexAgentSettings) -> KodexAgentSettings?)?,
    ): Int {
        require(trailingCommits.none { it is StableError }) { "StableError must only be written through commitIfAt." }
        return writeTimeline { locked ->
            checkWriteFrontier(locked, revertClock, turnClock, expectedLeaseId)
            val previous = latestPending()
            val position = previous.indexOf(pending)
            if (position < 0) throw PendingRecordMismatchException()
            val remaining = previous.toMutableList().apply { removeAt(position) }
            val settings = settingsPatch(patchSettings, trailingCommits)
            val prefix = listOfNotNull(UnstableSnapshot(remaining), completed, settings)
            val commits = prefix + trailingCommits
            require(commits.none { it is StableError }) { "StableError must only be written through commitIfAt." }
            val shiftedSourceIds = if (sourceEventIds.isEmpty()) {
                emptyMap()
            } else {
                sourceEventIds.mapKeys { (idx, _) -> idx + prefix.size }
            }
            val index = nextIndex(tailUnsafe(sqlAgentId))
            val outcome = appendBatch(sqlAgentId, locked, index, commits, timestamp, index, explicitSourceEventIds = shiftedSourceIds)
            val settledAwaitId = when (pending) {
                is PendingAwait -> pending.awaitId
                is PendingSpawnTerminalAwait -> pending.awaitId
                else -> null
            }
            if (settledAwaitId != null) {
                val surviving = remaining.mapNotNull { rec ->
                    when (rec) {
                        is PendingAwait -> rec.awaitId
                        is PendingSpawnTerminalAwait -> rec.awaitId
                        else -> null
                    }
                }.toSet()
                if (settledAwaitId !in surviving) {
                    terminateActiveBuiltinWaitsInTx(locked, surviving, reason = "WAIT_SETTLED")
                }
            }
            outcome
        }
    }

    public override suspend fun replacePendingIfAt(
        revertClock: RevertClock,
        turnClock: TurnClock,
        oldPending: PendingRecord,
        newPending: PendingRecord,
        timestamp: Instant,
        expectedLeaseId: String?,
    ): Int = writeTimeline { locked ->
        checkWriteFrontier(locked, revertClock, turnClock, expectedLeaseId)
        val previous = latestPending()
        val position = previous.indexOf(oldPending)
        if (position < 0) throw PendingRecordMismatchException()
        val records = previous.toMutableList().apply { this[position] = newPending }
        val index = nextIndex(tailUnsafe(sqlAgentId))
        appendBatch(sqlAgentId, locked, index, listOf(UnstableSnapshot(records)), timestamp, index)
    }

    private fun latestPending(): List<PendingRecord> =
        (latestSnapshot(sqlAgentId, AgentCommitType.UnstableSnapshot) as? UnstableSnapshot)?.events.orEmpty()

    public override suspend fun patchSettingsIfAt(
        expectedRevertClock: RevertClock,
        expectedTurnClock: TurnClock?,
        trailingCommits: List<AgentCommit>,
        timestamp: Instant,
        expectedLeaseId: String?,
        transform: (KodexAgentSettings) -> KodexAgentSettings?,
    ): Int? {
        require(trailingCommits.none { it is StableError }) { "StableError must only be written through commitIfAt." }
        return writeTimeline { locked ->
            if (expectedTurnClock == null) checkRevertClock(expectedRevertClock, locked.revertClock)
            else checkWriteFrontier(locked, expectedRevertClock, expectedTurnClock, expectedLeaseId)
            val commits = listOfNotNull(settingsPatch(transform, trailingCommits)) + trailingCommits
            require(commits.none { it is StableError }) { "StableError must only be written through commitIfAt." }
            if (commits.isEmpty()) return@writeTimeline WriteOutcome(head = null, result = null)
            val index = nextIndex(tailUnsafe(sqlAgentId))
            appendBatch<Int?>(sqlAgentId, locked, index, commits, timestamp, index)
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

    public override suspend fun appendMessageCommit(
        message: String,
        timestamp: Instant,
        expectedRevertClock: RevertClock?,
    ): IndexedAgentCommit = writeTimeline { locked ->
        expectedRevertClock?.let { checkRevertClock(it, locked.revertClock) }
        val normalizedTimestamp = timestamp.normalizeToPostgresMicros()
        val index = nextIndex(tailUnsafe(sqlAgentId))
        val commit = StableMessageCommit(message)
        appendBatch(
            sqlAgentId,
            locked,
            index,
            listOf(commit),
            normalizedTimestamp,
            IndexedAgentCommit(index, commit, normalizedTimestamp, ordinal = 0),
        )
    }

    public override suspend fun createAskUser(
        questions: RequestUserInputArgs,
        timestamp: Instant,
        deliveryMode: AskUserDeliveryMode,
        expectedRevertClock: RevertClock?,
        source: AskUserSource?,
    ): AskUserCreation = createAskLocked(questions, timestamp, deliveryMode, expectedRevertClock, source) { entry, _, eventId ->
        AskUserCreation(entry, created = eventId != null)
    }

    internal suspend fun createAskWithAttachment(
        source: PostgresDatabase,
        questions: RequestUserInputArgs,
        expectedRevertClock: RevertClock?,
        attach: JdbcTransaction.(AskUserEntry, RevertClock, String) -> CreatedAskWithCreatorWait,
    ): CreatedAskWithCreatorWait {
        require(source === database)
        return createAskLocked(questions, null, AskUserDeliveryMode.SynchronousCli, expectedRevertClock, source = null) { entry, epoch, eventId ->
            attach(entry, epoch, checkNotNull(eventId))
        }
    }

    private suspend fun <T> createAskLocked(
        questions: RequestUserInputArgs,
        timestamp: Instant?,
        deliveryMode: AskUserDeliveryMode,
        expectedRevertClock: RevertClock?,
        source: AskUserSource?,
        result: JdbcTransaction.(AskUserEntry, RevertClock, String?) -> T,
    ): T = writeTimeline { locked ->
        expectedRevertClock?.let { checkRevertClock(it, locked.revertClock) }
        val entries = latestAskUserEntries(sqlAgentId)
        if (source != null) {
            val existing = entries.firstOrNull { it.source == source }
            if (existing != null) return@writeTimeline WriteOutcome(null, result(existing, locked.revertClock, null))
        }
        val settings = latestSnapshot(sqlAgentId, AgentCommitType.SettingsSnapshot) as? KodexAgentSettings
        if (settings?.requestUserInputMode != RequestUserInputMode.AskUser) {
            throw AskUserDisabledException(agentId)
        }
        val normalizedTimestamp = (timestamp ?: pgClockTimestamp()).normalizeToPostgresMicros()
        val maxAskId = entries.maxOfOrNull { it.askId.value } ?: 0
        if (maxAskId == Int.MAX_VALUE) {
            throw DynamicEventException(DynamicEventErrorCode.GenerationExhausted, "Agent $agentId AskId is exhausted.")
        }
        val entry = AskUserEntry(AskId(maxAskId + 1), questions, createdAt = normalizedTimestamp, deliveryMode = deliveryMode, source = source)
        val outcome = appendBatch(sqlAgentId, locked, nextIndex(tailUnsafe(sqlAgentId)), listOf(AskUserSnapshot(entries + entry)), normalizedTimestamp, entry)
        // Register Resolved(agent, epoch, ask) Pending event + SteerTurn Owner interest in same tx (§二.3).
        val eventId = DynamicEventId.Resolved(agentId, locked.revertClock, entry.askId).encode()
        ensurePendingDynamicEventInTx(eventId)
        if (deliveryMode == AskUserDeliveryMode.SteerTurn) {
            registerOwnerInterestInTx(eventId, ownerAgentId = agentId, ownerEpoch = locked.revertClock)
        }
        WriteOutcome(outcome.head, result(entry, locked.revertClock, eventId), outcome.catalogChanged, outcome.changedTypes)
    }

    public override suspend fun answerAskUser(
        askId: AskId,
        response: RequestUserInputResponse,
        timestamp: Instant,
        expectedRevertClock: RevertClock?,
    ): AskUserEntry = answerAskUser(askId, response, timestamp, expectedRevertClock) { _, _ -> }

    /**
     * Unified write-lock first settlement for AskUser (§二.3):
     * - Locks `Tree(root)` Shared -> ascending `(parent, agentId)` so subagent soft-reopen never
     *   inverts parent FK lock order.
     * - Transitions `Pending -> Answered(response, ts, resolvedEpoch = locked.revertClock)`.
     * - Unarchives root or soft-reopens subagent (`completion_epoch + 1` + next-gen parent interest).
     * - Emits `DynamicEventId.Resolved(agentId, locked.revertClock, askId)` via the unified ledger
     *   (which writes the Owner outbox iff `SteerTurn`, never via dedicated `askUserAnswerSteer`!).
     */
    public suspend fun answerAskUser(
        askId: AskId,
        response: RequestUserInputResponse,
        timestamp: Instant,
        expectedRevertClock: RevertClock?,
        persistEffects: JdbcTransaction.(AskUserEntry, RevertClock) -> Unit,
    ): AskUserEntry = writeTimeline(lockParentAscending = true) { locked ->
        expectedRevertClock?.let { checkRevertClock(it, locked.revertClock) }
        val entries = latestAskUserEntries(sqlAgentId).toMutableList()
        val position = entries.indexOfFirst { it.askId == askId }
        if (position < 0) throw AskUserEntryNotFound(askId)
        val entry = entries[position]
        if (entry.cancelled != null) throw AskUserAlreadyCancelled(askId)
        if (entry.answer != null) throw AskUserAlreadyAnswered(askId)
        val normalizedTimestamp = timestamp.normalizeToPostgresMicros()
        val answered = entry.copy(
            answer = AskUserAnswer(response, normalizedTimestamp, resolvedEpoch = locked.revertClock),
        )
        entries[position] = answered
        if (!locked.isRoot) reopenAgentWithEpochInTransaction(agentId)
        val outcome = appendBatch(
            sqlAgentId = sqlAgentId,
            locked = locked,
            commitIndex = nextIndex(tailUnsafe(sqlAgentId)),
            commits = listOf(AskUserSnapshot(entries)),
            timestamp = normalizedTimestamp,
            result = answered,
            clearArchivedAt = locked.isRoot,
        )
        val eventId = DynamicEventId.Resolved(agentId, locked.revertClock, askId).encode()
        val ownerForDelivery = agentId.takeIf { entry.deliveryMode == AskUserDeliveryMode.SteerTurn }
        emitDynamicEventInTx(
            schema = schema,
            eventId = eventId,
            payload = DynamicEventRecordPayload(
                ownerAgentId = ownerForDelivery,
                authScope = DynamicEventAuthScope(
                    rootAgentId = locked.rootAgentId,
                    agentId = agentId,
                    parentAgentId = locked.parentAgentId,
                ),
                body = DynamicEventBody.AskAnswered(
                    agentId = agentId,
                    epoch = locked.revertClock,
                    askId = askId,
                    questions = entry.questions,
                    response = response,
                    answeredAt = normalizedTimestamp,
                ),
            ),
            now = normalizedTimestamp,
            allowInsertOnEmit = true,
            ownerTargetEpochOverride = locked.revertClock,
        )
        persistEffects(answered, locked.revertClock)
        outcome
    }

    public override suspend fun cancelAskUser(
        askId: AskId,
        reason: AskUserCancellationReason,
        timestamp: Instant,
        expectedRevertClock: RevertClock?,
    ): AskUserEntry? = writeTimeline { locked ->
        expectedRevertClock?.let { checkRevertClock(it, locked.revertClock) }
        cancelAskLocked(schema, locked, askId, reason, timestamp)
    }

    public override suspend fun cancelPendingAskUsers(
        reason: AskUserCancellationReason,
        timestamp: Instant,
    ): List<AskUserEntry> = writeTimeline { locked ->
        cancelPendingAskUsersLocked(schema, locked, reason, timestamp)
    }

    /**
     * Atomic revert (§二.3 & §五.2) with ZERO Redis I/O inside the PG lock:
     * 1. Settles old-generation pending asks (`Cancelled(Reverted)`, `ownerAgentId = null`).
     * 2. Closes all old-generation waits (`event_awaits`), interests, L0 expiry jobs, and wait outbox rows.
     * 3. Inspects suffix evidence (`commit_index > commitIndex`) BEFORE truncating so any reappearing
     *    `PendingSpawnTerminal` whose binding happened in the truncated suffix is never re-dispatched.
     * 4. Truncates commits `> commitIndex` and advances `cache_nonce`.
     * 5. On the new branch: re-registers retained `SteerTurn` pending asks, cancels retained
     *    `SynchronousCli` pending asks as `WaiterDisconnected`, and appends a normalized `UnstableSnapshot`
     *    stripping reappearing `PendingAwait` / `PendingSpawnTerminalAwait` / bound-or-proven-dispatched
     *    `PendingSpawnTerminal` (verifying outcomes strictly from PG suffix + `dynamic_events`, recording
     *    `UnknownOutcome` when unproven; writing even an empty snapshot so old waits never resurface).
     */
    public override suspend fun revertTo(
        expectedRevertClock: RevertClock,
        expectedTurnClock: TurnClock,
        commitIndex: Int,
        expectedLeaseId: String?,
    ): TimelineHead {
        require(commitIndex >= -1) { "Revert boundary $commitIndex must be >= -1." }
        return writeTimeline { locked ->
            checkWriteFrontier(locked, expectedRevertClock, expectedTurnClock, expectedLeaseId)
            if (locked.revertClock.value == Long.MAX_VALUE) {
                throw DynamicEventException(DynamicEventErrorCode.GenerationExhausted, "Agent $agentId revert clock is exhausted.")
            }
            val jdbc = connection.connection as Connection
            val pgNow = pgClockTimestamp()

            // Pre-truncation reads (before DELETE destroys suffix evidence!).
            val preTruncAsks = latestAskUserEntries(sqlAgentId)
            val retainedPendingAtCut = readLatestPendingAtOrBefore(commitIndex)
            val suffixEvidence = readSuffixSpawnEvidence(commitIndex)

            // Collect all old-generation waits and events to lock in Level 5 -> Level 6 ascending order.
            val oldWaitIds = jdbc.prepareStatement(
                "SELECT await_id FROM event_awaits WHERE agent_id = ? AND epoch = ? ORDER BY await_id ASC",
            ).use { stmt ->
                stmt.setInt(1, sqlAgentId)
                stmt.setLong(2, locked.revertClock.value)
                stmt.executeQuery().use { rs ->
                    buildList { while (rs.next()) add(AwaitId(rs.getLong(1))) }
                }
            }
            val lockedOldWaits = lockEventAwaitsAscending(oldWaitIds)

            val candidateEventIds = LinkedHashSet<String>()
            candidateEventIds += findEventsByWaitsUnlocked(jdbc, lockedOldWaits.keys)
            candidateEventIds += lockedOldWaits.keys.map { DynamicEventId.Timeout(it).encode() }
            for (ask in preTruncAsks) {
                if (ask.isPending) candidateEventIds += DynamicEventId.Resolved(agentId, locked.revertClock, ask.askId).encode()
            }
            for (rec in retainedPendingAtCut) {
                when (rec) {
                    is PendingSpawnTerminalAwait -> candidateEventIds += DynamicEventId.Exited(rec.terminalId).encode()
                    is PendingSpawnTerminal -> {
                        val ref = rec.terminalId ?: suffixEvidence.boundRefByCall[rec.callId to rec.itemId]
                        if (ref != null) candidateEventIds += DynamicEventId.Exited(ref).encode()
                    }
                    else -> Unit
                }
            }
            // Level 6: lock all touched dynamic_events in COLLATE "C" ascending order.
            val lockedEvents = lockDynamicEventsAscending(candidateEventIds)

            // 1. Settle old-generation pending asks as Cancelled(Reverted) (no Steer).
            val revertedAskEventIds = mutableListOf<String>()
            for (ask in preTruncAsks.filter { it.isPending }.sortedBy { it.askId.value }) {
                emitAskCancelledEventInTx(schema, locked, locked.revertClock, ask.askId, AskUserCancellationReason.Reverted, pgNow)
                revertedAskEventIds += DynamicEventId.Resolved(agentId, locked.revertClock, ask.askId).encode()
            }
            val updatedAskEvents = if (revertedAskEventIds.isEmpty()) emptyMap() else lockDynamicEventsAscending(revertedAskEventIds)

            // 2. Close & terminate all old-generation waits, interests, expiry jobs, and wait outbox obligations.
            val retainUntil = (pgNow + DefaultAwaitResultRetention).normalizeToPostgresMicros()
            val waitsToClose = mutableListOf<AwaitId>()
            for (w in lockedOldWaits.values.sortedBy { it.awaitId.value }) {
                if (w.resultJson == null) {
                    val outcome: EventOutcome = if (w.mode == EventWaitMode.AskCreator && w.askId != null) {
                        val eventId = DynamicEventId.Resolved(agentId, locked.revertClock, w.askId).encode()
                        val resolvedRow = updatedAskEvents[eventId] ?: lockedEvents[eventId]
                        if (resolvedRow?.occurredAt != null && resolvedRow.payloadJson != null) {
                            EventOutcome.Occurred(resolvedRow.eventId, resolvedRow.occurredAt, resolvedRow.payloadJson, ownerAgentId = null)
                        } else {
                            EventOutcome.DeliveryFailed("REVERTED")
                        }
                    } else {
                        EventOutcome.DeliveryFailed("REVERTED")
                    }
                    val encoded = DynamicEventJson.encodeToString(EventOutcome.serializer(), outcome)
                    if (w.mode.isManaged) {
                        jdbc.prepareStatement(
                            "UPDATE event_awaits SET result_json = ?, consumed_at = ?, retain_until = ?, attach_handle = NULL, active_until = NULL, attached_until = NULL WHERE await_id = ? AND result_json IS NULL",
                        ).use { stmt ->
                            stmt.setString(1, encoded)
                            stmt.setObject(2, pgNow.toJavaInstant().atOffset(ZoneOffset.UTC))
                            stmt.setObject(3, retainUntil.toJavaInstant().atOffset(ZoneOffset.UTC))
                            stmt.setLong(4, w.awaitId.value)
                            stmt.executeUpdate()
                        }
                    } else {
                        jdbc.prepareStatement(
                            "UPDATE event_awaits SET result_json = ?, retain_until = ?, attach_handle = NULL, active_until = NULL, attached_until = NULL WHERE await_id = ? AND result_json IS NULL",
                        ).use { stmt ->
                            stmt.setString(1, encoded)
                            stmt.setObject(2, retainUntil.toJavaInstant().atOffset(ZoneOffset.UTC))
                            stmt.setLong(3, w.awaitId.value)
                            stmt.executeUpdate()
                        }
                    }
                    waitsToClose += w.awaitId
                } else if (w.mode.isManaged && w.consumedAt == null) {
                    jdbc.prepareStatement(
                        "UPDATE event_awaits SET consumed_at = ?, retain_until = ?, attach_handle = NULL, active_until = NULL, attached_until = NULL WHERE await_id = ? AND consumed_at IS NULL",
                    ).use { stmt ->
                        stmt.setObject(1, pgNow.toJavaInstant().atOffset(ZoneOffset.UTC))
                        stmt.setObject(2, retainUntil.toJavaInstant().atOffset(ZoneOffset.UTC))
                        stmt.setLong(3, w.awaitId.value)
                        stmt.executeUpdate()
                    }
                }
            }
            closeWaitsBatchInTx(waitsToClose, cancelExpiryJob = false)
            // Clear any remaining old-generation Owner interests scoped to the old revertClock.
            jdbc.prepareStatement(
                "DELETE FROM event_interests WHERE owner_agent_id = ? AND owner_epoch = ?",
            ).use { stmt ->
                stmt.setInt(1, sqlAgentId)
                stmt.setLong(2, locked.revertClock.value)
                stmt.executeUpdate()
            }

            cleanupWaitOutboxObligationsInTx(agentId, oldWaitIds)
            cancelWaitExpiryJobs(oldWaitIds)

            // 3. Truncate commits > commitIndex and advance cache_nonce.
            val deleted = AgentCommitsTable.deleteWhere {
                (AgentCommitsTable.agentId eq sqlAgentId) and (AgentCommitsTable.commitIndex greater commitIndex)
            }
            val nextClock = RevertClock(locked.revertClock.value + 1L)
            AgentsTable.update({ AgentsTable.agentId eq sqlAgentId }) {
                it[cacheNonce] = nextClock.value
                it[lastErrorTurnClock] = null
            }

            // 4. Normalize retained AskUser snapshot on nextClock.
            val retainedAsks = latestAskUserEntries(sqlAgentId)
            var syncCancelled = false
            if (retainedAsks.any { it.isPending && it.deliveryMode == AskUserDeliveryMode.SynchronousCli }) {
                val cancellation = AskUserCancellation(
                    AskUserCancellationReason.WaiterDisconnected,
                    pgNow,
                    resolvedEpoch = nextClock,
                )
                val cancelledSyncAsks = mutableListOf<AskUserEntry>()
                val updatedAsks = retainedAsks.map { entry ->
                    if (entry.isPending && entry.deliveryMode == AskUserDeliveryMode.SynchronousCli) {
                        entry.copy(cancelled = cancellation).also { cancelledSyncAsks += it }
                    } else {
                        entry
                    }
                }
                val askCommitIdx = nextIndex(tailUnsafe(sqlAgentId))
                val snapshot = AskUserSnapshot(updatedAsks)
                AgentCommitsTable.batchInsert(listOf(snapshot), shouldReturnGeneratedValues = false) { commit ->
                    this[AgentCommitsTable.agentId] = sqlAgentId
                    this[AgentCommitsTable.commitIndex] = askCommitIdx
                    this[AgentCommitsTable.ordinal] = 0
                    this[AgentCommitsTable.type] = commit.commitType.wireName
                    this[AgentCommitsTable.createdAt] = pgNow
                    this[AgentCommitsTable.payloadJson] = commit.encodePayloadJson(OpenAiJsonCodec)
                    this[AgentCommitsTable.sourceEventId] = null
                }
                for (entry in cancelledSyncAsks.sortedBy { it.askId.value }) {
                    emitAskCancelledEventInTx(schema, locked, nextClock, entry.askId, AskUserCancellationReason.WaiterDisconnected, pgNow)
                }
                syncCancelled = true
            }
            // Re-register retained asynchronous (SteerTurn) pending asks on the new branch generation.
            for (entry in retainedAsks) {
                if (entry.isPending && entry.deliveryMode == AskUserDeliveryMode.SteerTurn) {
                    val newAskEventId = DynamicEventId.Resolved(agentId, nextClock, entry.askId).encode()
                    ensurePendingDynamicEventInTx(newAskEventId)
                    registerOwnerInterestInTx(newAskEventId, ownerAgentId = agentId, ownerEpoch = nextClock)
                }
            }

            // 5. Normalize reappearing PendingAwait / PendingSpawnTerminalAwait / bound PendingSpawnTerminal.
            var normalizedPending = false
            if (retainedPendingAtCut.isNotEmpty()) {
                val kept = mutableListOf<PendingRecord>()
                val synthesizedResults = mutableListOf<AgentCommit>()
                for (record in retainedPendingAtCut) {
                    when (record) {
                        is PendingAwait -> {
                            normalizedPending = true
                            synthesizedResults += record.toFailedToolEvent("await interrupted by revert")
                        }
                        is PendingSpawnTerminalAwait -> {
                            normalizedPending = true
                            synthesizedResults += synthesizeRevertedTerminalResult(
                                callId = record.callId,
                                itemId = record.itemId,
                                arguments = record.arguments,
                                ref = record.terminalId,
                                lockedEvents = lockedEvents,
                                suffixEvidence = suffixEvidence,
                            )
                        }
                        is PendingSpawnTerminal -> {
                            val key = record.callId to record.itemId
                            val boundRef = record.terminalId ?: suffixEvidence.boundRefByCall[key]
                            // A v9 crash could leave no binding or suffix after dispatch.
                            normalizedPending = true
                            synthesizedResults += synthesizeRevertedTerminalResult(
                                callId = record.callId,
                                itemId = record.itemId,
                                arguments = record.arguments,
                                ref = boundRef,
                                lockedEvents = lockedEvents,
                                suffixEvidence = suffixEvidence,
                            )
                        }
                        else -> kept += record
                    }
                }
                if (normalizedPending) {
                    val normIndex = nextIndex(tailUnsafe(sqlAgentId))
                    // Always write the updated UnstableSnapshot (even when empty!) so old waits never resurface.
                    val normBatch = listOf<AgentCommit>(UnstableSnapshot(kept)) + synthesizedResults
                    val resolvedSourceIds = resolveBatchSourceEventIds(sqlAgentId, normBatch, emptyMap())
                    val encoded = normBatch.map { it.commitType.wireName to it.encodePayloadJson(OpenAiJsonCodec) }
                    AgentCommitsTable.batchInsert(encoded.withIndex().asIterable(), shouldReturnGeneratedValues = false) { row ->
                        this[AgentCommitsTable.agentId] = sqlAgentId
                        this[AgentCommitsTable.commitIndex] = normIndex
                        this[AgentCommitsTable.ordinal] = row.index
                        this[AgentCommitsTable.type] = row.value.first
                        this[AgentCommitsTable.createdAt] = pgNow
                        this[AgentCommitsTable.payloadJson] = row.value.second
                        this[AgentCommitsTable.sourceEventId] = resolvedSourceIds[row.index]
                    }
                }
            }

            if (deleted != 0 || syncCancelled || normalizedPending) {
                recomputeAgentExecution(agentId, locked.isRoot)
            }
            val head = TimelineHead(nextClock, tailUnsafe(sqlAgentId))
            WriteOutcome(head, head, catalogChanged = (deleted != 0 || syncCancelled || normalizedPending) && locked.isRoot)
        }
    }

    private fun readLatestPendingAtOrBefore(commitIndex: Int): List<PendingRecord> {
        if (commitIndex < 0) return emptyList()
        return AgentCommitsTable
            .select(AgentCommitsTable.payloadJson)
            .where {
                (AgentCommitsTable.agentId eq sqlAgentId) and
                    (AgentCommitsTable.type eq AgentCommitType.UnstableSnapshot.wireName) and
                    (AgentCommitsTable.commitIndex.between(0, commitIndex))
            }
            .orderBy(AgentCommitsTable.commitIndex to SortOrder.DESC, AgentCommitsTable.ordinal to SortOrder.DESC)
            .limit(1)
            .singleOrNull()
            ?.let { row ->
                (AgentCommitType.UnstableSnapshot.decodePayloadJson(row[AgentCommitsTable.payloadJson], OpenAiJsonCodec) as UnstableSnapshot).events
            }
            .orEmpty()
    }

    private data class SuffixSpawnEvidence(
        val boundRefByCall: Map<Pair<String, ResponseItemId?>, EnvironmentTerminalRef>,
        val completedByCall: Map<Pair<String, ResponseItemId?>, StableSpawnTerminal>,
        val exitedByRef: Map<EnvironmentTerminalRef, StableTerminalExitedEvent>,
    )

    private fun readSuffixSpawnEvidence(
        commitIndex: Int,
    ): SuffixSpawnEvidence {
        val types = listOf(
            AgentCommitType.UnstableSnapshot.wireName,
            AgentCommitType.ToolSpawnTerminal.wireName,
            AgentCommitType.EventTerminalExited.wireName,
        )
        val rows = AgentCommitsTable
            .select(AgentCommitsTable.type, AgentCommitsTable.payloadJson)
            .where {
                (AgentCommitsTable.agentId eq sqlAgentId) and
                    (AgentCommitsTable.commitIndex greater commitIndex) and
                    (AgentCommitsTable.type inList types)
            }
            .orderBy(AgentCommitsTable.commitIndex to SortOrder.ASC, AgentCommitsTable.ordinal to SortOrder.ASC)
            .toList()
        val boundRefs = LinkedHashMap<Pair<String, ResponseItemId?>, EnvironmentTerminalRef>()
        val completed = LinkedHashMap<Pair<String, ResponseItemId?>, StableSpawnTerminal>()
        val exited = LinkedHashMap<EnvironmentTerminalRef, StableTerminalExitedEvent>()

        for (row in rows) {
            val type = AgentCommitType.fromWireName(row[AgentCommitsTable.type])
            val commit = type.decodePayloadJson(row[AgentCommitsTable.payloadJson], OpenAiJsonCodec)
            when (commit) {
                is UnstableSnapshot -> {
                    for (rec in commit.events) {
                        when (rec) {
                            is PendingSpawnTerminal -> {
                                val k = rec.callId to rec.itemId
                                val ref = rec.terminalId
                                if (ref != null) boundRefs[k] = ref
                            }
                            is PendingSpawnTerminalAwait -> {
                                val k = rec.callId to rec.itemId
                                boundRefs[k] = rec.terminalId
                            }
                            else -> Unit
                        }
                    }
                }
                is StableSpawnTerminal -> {
                    val k = commit.callId to commit.itemId
                    completed[k] = commit
                    val outRef = (commit.result as? StableSpawnTerminalResult.Output)?.value?.terminalId
                    if (outRef != null) boundRefs[k] = outRef
                }
                is StableTerminalExitedEvent -> {
                    commit.terminalId?.let { exited[it] = commit }
                }
                else -> Unit
            }
        }
        return SuffixSpawnEvidence(boundRefs, completed, exited)
    }

    private fun synthesizeRevertedTerminalResult(
        callId: String,
        itemId: ResponseItemId?,
        arguments: io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments,
        ref: EnvironmentTerminalRef?,
        lockedEvents: Map<String, DynamicEventRow>,
        suffixEvidence: SuffixSpawnEvidence,
    ): StableSpawnTerminal {
        val key = callId to itemId
        suffixEvidence.completedByCall[key]?.let { priorCompleted ->
            return priorCompleted
        }
        if (ref != null) {
            val eventRow = lockedEvents[DynamicEventId.Exited(ref).encode()]
            if (eventRow != null && eventRow.isOccurred && eventRow.payloadJson != null) {
                val decoded = DynamicEventJson.decodeFromString(DynamicEventRecordPayload.serializer(), eventRow.payloadJson)
                val body = decoded.body as? DynamicEventBody.TerminalExited
                if (body != null) {
                    val statusDesc = when (body.status) {
                        StableTerminalExitedEvent.Status.Exited -> "exited with code ${body.exitCode}"
                        StableTerminalExitedEvent.Status.Killed -> "was killed"
                        StableTerminalExitedEvent.Status.Disconnected -> "disconnected (exit code unknown)"
                    }
                    return StableSpawnTerminal(
                        callId = callId,
                        itemId = itemId,
                        arguments = arguments,
                        result = StableSpawnTerminalResult.Failure(
                            "Terminal ${ref.value} already $statusDesc before revert.",
                        ),
                    )
                }
            }
            suffixEvidence.exitedByRef[ref]?.let { priorExit ->
                return StableSpawnTerminal(
                    callId = callId,
                    itemId = itemId,
                    arguments = arguments,
                    result = StableSpawnTerminalResult.Failure(
                        "Terminal ${ref.value} already terminated before revert: ${priorExit.notice}",
                    ),
                )
            }
        }
        val refLabel = ref?.value ?: "unknown"
        return StableSpawnTerminal(
            callId = callId,
            itemId = itemId,
            arguments = arguments,
            result = StableSpawnTerminalResult.Failure(
                "UnknownOutcome: terminal $refLabel may have been dispatched before revert and will not be re-dispatched.",
            ),
        )
    }
}

public suspend fun readPostgresAgentCwd(
    database: PostgresDatabase,
    dispatcher: CoroutineDispatcher,
    agentId: AgentId,
): AgentCwd? = withContext(dispatcher) {
    database.transaction { queryAgentCwd(agentId) }
}

/** The transaction strategy is the only difference between a standalone and a snapshot read. */
private abstract class AgentReads(
    override val agentId: AgentId,
    private val snapshot: TimelineHead? = null,
) : KodexAgentStorage {
    private val sqlAgentId = agentId.value

    abstract suspend fun <T> read(
        expectedRevertClock: RevertClock? = null,
        block: JdbcTransaction.() -> T,
    ): T

    protected fun readRevertClock(): RevertClock = snapshot?.revertClock ?: RevertClock(
        AgentsTable.select(AgentsTable.cacheNonce)
            .where { AgentsTable.agentId eq sqlAgentId }
            .single()[AgentsTable.cacheNonce],
    )

    override suspend fun currentHead(): TimelineHead = read { snapshot ?: readTimelineHeadFor(sqlAgentId) }
    override suspend fun latestIndex(): Int = read { snapshot?.headIndex ?: tailUnsafe(sqlAgentId) }
    override suspend fun cacheNonce(): Long = read { readRevertClock().value }

    override suspend fun currentMainTrackFrontier(): MainTrackFrontier = read {
        val mainTrackExpr = wrapAsExpression<Int>(
            AgentCommitsTable.select(CoalescedMaxCommitIndexExpr)
                .where { (AgentCommitsTable.agentId eq AgentsTable.agentId) and (AgentCommitsTable.type notInList NonMainTrackWireTypes) },
        )
        val row = AgentsTable.select(AgentsTable.cacheNonce, AgentsTable.turnClock, mainTrackExpr)
            .where { AgentsTable.agentId eq sqlAgentId }
            .single()
        MainTrackFrontier(RevertClock(row[AgentsTable.cacheNonce]), TurnClock(row[AgentsTable.turnClock]), row[mainTrackExpr] ?: -1)
    }

    override suspend fun currentTurnBarrier(): TurnBarrierSnapshot = read {
        val row = AgentsTable
            .select(AgentsTable.turnClock, AgentsTable.stoppedThrough, AgentsTable.activeLeaseId)
            .where { AgentsTable.agentId eq sqlAgentId }
            .single()
        TurnBarrierSnapshot(
            turnClock = TurnClock(row[AgentsTable.turnClock]),
            stoppedThrough = TurnClock(row[AgentsTable.stoppedThrough]),
            activeLeaseId = row[AgentsTable.activeLeaseId],
        )
    }

    override suspend fun lastErrorTurnClock(): TurnClock? = read {
        AgentsTable.select(AgentsTable.lastErrorTurnClock)
            .where { AgentsTable.agentId eq sqlAgentId }
            .single()[AgentsTable.lastErrorTurnClock]
            ?.let(::TurnClock)
    }

    override suspend fun findCommittedSourceEventIds(
        sourceEventIds: Set<String>,
        expectedRevertClock: RevertClock?,
    ): Set<String> = read(expectedRevertClock) {
        queryCommittedSourceEventIds(sqlAgentId, sourceEventIds)
    }

    override suspend fun hasStopErrorCommand(
        stopCommandId: String,
        expectedRevertClock: RevertClock?,
    ): Boolean = read(expectedRevertClock) {
        val jdbc = connection.connection as Connection
        jdbc.prepareStatement(
            """
            SELECT EXISTS (
                SELECT 1 FROM agent_commits
                WHERE agent_id = ?
                  AND type = 'error'
                  AND payload_json::jsonb->>'stop_command_id' = ?
            )
            """.trimIndent(),
        ).use { stmt ->
            stmt.setInt(1, sqlAgentId)
            stmt.setString(2, stopCommandId)
            stmt.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
        }
    }

    private fun upperBound(index: Int): Int = snapshot?.let { minOf(index, it.headIndex) } ?: index

    override suspend fun countCommitsIn(
        range: IntRange,
        types: Set<AgentCommitType>,
        expectedRevertClock: RevertClock?,
    ): Int = read(expectedRevertClock) {
        if (range.isEmpty() || types.isEmpty()) return@read 0
        require(range.first >= 0) { "Index lower bound ${range.first} must be non-negative." }
        AgentCommitsTable.select(CountCommitIndexExpr)
            .where { commitFilter(sqlAgentId, range.first..upperBound(range.last), types) }
            .single()[CountCommitIndexExpr].toInt()
    }

    override suspend fun getFirstCommitsIn(
        range: IntRange,
        types: Set<AgentCommitType>,
        limit: Int,
        expectedRevertClock: RevertClock?,
    ): List<IndexedAgentCommit> = readCommitGroups(range, types, limit, expectedRevertClock, SortOrder.ASC)

    override suspend fun getLastCommitsIn(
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
            val filter = commitFilter(sqlAgentId, range.first..upperBound(range.last), types)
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

    override suspend fun summarizeWorkIntervals(ranges: List<WorkIntervalRange>): List<WorkIntervalSummary> {
        if (ranges.isEmpty()) return emptyList()
        return read {
            val jdbc = connection.connection as Connection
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
                stmt.setObject(1, IntArray(ranges.size) { ranges[it].startIndex })
                stmt.setObject(2, IntArray(ranges.size) { upperBound(ranges[it].endIndex) })
                stmt.setObject(3, AgentCommitType.WorkTypes.map { it.wireName }.toTypedArray())
                stmt.setObject(4, AgentCommitType.MessageCommitTypes.map { it.wireName }.toTypedArray())
                stmt.setInt(5, sqlAgentId)
                stmt.setObject(6, AgentCommitType.WorkSpanTypes.map { it.wireName }.toTypedArray())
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

internal fun JdbcTransaction.cancelDisconnectedAsk(schema: String, locked: LockedAgentMetadata, askId: AskId): TimelineHead? {
    val entry = latestAskUserEntries(locked.agentId.value).singleOrNull { it.askId == askId } ?: return null
    if (!entry.isPending || entry.deliveryMode != AskUserDeliveryMode.SynchronousCli) return null
    return cancelAskLocked(schema, locked, askId, AskUserCancellationReason.WaiterDisconnected, pgClockTimestamp()).head
}

private fun JdbcTransaction.cancelAskLocked(
    schema: String, locked: LockedAgentMetadata, askId: AskId, reason: AskUserCancellationReason, timestamp: Instant,
): WriteOutcome<AskUserEntry?> {
    val sqlAgentId = locked.agentId.value
    val entries = latestAskUserEntries(sqlAgentId)
    val position = entries.indexOfFirst { it.askId == askId && it.isPending }
    if (position < 0) return WriteOutcome(head = null, result = null)
    val normalizedTimestamp = timestamp.normalizeToPostgresMicros()
    val cancelled = entries[position].copy(
        cancelled = AskUserCancellation(reason, normalizedTimestamp, resolvedEpoch = locked.revertClock),
    )
    val updated = entries.toMutableList().apply { set(position, cancelled) }
    val outcome = appendBatch(
        sqlAgentId,
        locked,
        nextIndex(tailUnsafe(sqlAgentId)),
        listOf(AskUserSnapshot(updated)),
        normalizedTimestamp,
        cancelled,
    )
    emitAskCancelledEventInTx(schema, locked, locked.revertClock, askId, reason, normalizedTimestamp)
    return outcome
}
