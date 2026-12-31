package io.github.stream29.kodex.agentstorage.postgres

import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlJson

import io.github.stream29.kodex.agentstate.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentstorage.cleanmodels.*
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.*
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentstorage.contract.ext.IndexedContinuation
import io.github.stream29.kodex.agentstorage.contract.ext.selectsRetention
import io.github.stream29.kodex.eventbus.contract.*
import io.github.stream29.kodex.eventbus.postgres.*
import io.github.stream29.kodex.eventing.router.DirectWakeup
import io.github.stream29.kodex.eventing.router.lateTerminalWakeup
import io.github.stream29.kodex.identity.AgentAction
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.currentUser
import io.github.stream29.kodex.scheduler.postgres.hintCatalogAfterCommit
import io.github.stream29.kodex.scheduler.contract.*
import io.github.stream29.kodex.scheduler.postgres.withJobs
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.tool.requestuserinput.requireValidRequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.requireValidRequestUserInputResponse
import io.github.stream29.kodex.tool.spawnterminal.ScriptRunRef
import io.github.stream29.kodex.tool.spawnterminal.TerminalExecutionStatus
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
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
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.longLiteral
import org.jetbrains.exposed.v1.core.max
import org.jetbrains.exposed.v1.core.notInList
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.core.wrapAsExpression
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.ArrayDeque
import kotlin.coroutines.CoroutineContext
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.toJavaInstant
import kotlin.time.toKotlinInstant

private data class WriteOutcome<out T>(
    val head: TimelineHead?,
    val result: T,
    val catalogChanged: Boolean = false,
    val changedTypes: Set<CommitType>? = null,
    val publishHead: Boolean = true,
)

private data class RawIndexedCommitRow(
    val index: Long,
    val partIndex: Int,
    val wireType: String,
    val payloadJson: String,
    val createdAt: Instant,
)

private fun ResultSet.rawIndexedCommitRow(index: Long = getLong("commit_index")): RawIndexedCommitRow =
    RawIndexedCommitRow(
        index = index,
        partIndex = getInt("part_index"),
        wireType = getString("commit_type"),
        payloadJson = getString("payload"),
        createdAt = getObject("created_at", OffsetDateTime::class.java).toInstant().toKotlinInstant(),
    )

private fun ResultSet.rawIndexedCommitRows(): ArrayDeque<RawIndexedCommitRow> {
    val rows = ArrayDeque<RawIndexedCommitRow>()
    while (next()) rows.addLast(rawIndexedCommitRow())
    return rows
}

internal fun PendingAwaitRecord.targets(): List<String> = when (this) {
    is PendingAwait -> arguments.eventIds.orEmpty()
    is PendingSpawnTerminalAwait -> listOf(DynamicEventId.Exited(terminalId).encode())
}

internal fun JdbcTransaction.deleteUnclaimedListenerWakeups(
    agent: AgentId,
    targets: Set<String>,
): Int {
    if (targets.isEmpty()) return 0
    val jdbc = connection.connection as Connection
    val commandIds = targets.map { "event:$it:$agent" }.toTypedArray()
    val hasCompletedTarget = targets.any { parseDynamicEventIdOrNull(it) is DynamicEventId.Completed }
    val commandArray = jdbc.createArrayOf("text", commandIds)
    val toDelete = try {
        jdbc.prepareStatement(
            """
            SELECT id, payload_json
            FROM pg_wakeup_outbox
            WHERE agent_id = ?
              AND claim_token IS NULL
              AND (command_id = ANY(?) OR (? AND command_id LIKE 'event:completion-commit:%'))
            ORDER BY id ASC
            FOR UPDATE
            """.trimIndent(),
        ).use { stmt ->
            stmt.setInt(1, agent.value)
            stmt.setArray(2, commandArray)
            stmt.setBoolean(3, hasCompletedTarget)
            stmt.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) {
                        val rowId = rs.getLong(1)
                        val payloadJson = rs.getString(2)
                        val control = runCatching {
                            TurnControlJson.decodeFromString(TurnControl.serializer(), payloadJson)
                        }.getOrNull() as? TurnControl.Steer ?: continue
                        val observed = control.events.singleOrNull() as? Work.Event.DynamicEventObserved ?: continue
                        if (observed.eventId in targets && control.ownerAgentId != agent) {
                            add(rowId)
                        }
                    }
                }
            }
        }
    } finally {
        commandArray.free()
    }
    if (toDelete.isEmpty()) return 0
    val idArray = jdbc.createArrayOf("int8", toDelete.toTypedArray())
    return try {
        jdbc.prepareStatement(
            "DELETE FROM pg_wakeup_outbox WHERE agent_id = ? AND id = ANY(?) AND claim_token IS NULL",
        ).use { stmt ->
            stmt.setInt(1, agent.value)
            stmt.setArray(2, idArray)
            stmt.executeUpdate()
        }
    } finally {
        idArray.free()
    }
}

private data class BuiltinAwaitJobChange(
    val jobKey: String,
    val ref: JobRef<AwaitTimeoutJobPayload>,
    val payload: AwaitTimeoutJobPayload,
    val cancelPrevious: Boolean,
    val nextDeadline: Instant?,
)

private data class AwaitSyncPlan(
    val enrichedItems: List<PendingRecord>,
    val removedTargets: Set<String>,
    val terminalImmediateWakeups: List<DirectWakeup>,
    val jobChanges: List<BuiltinAwaitJobChange>,
)

private fun cancelTimeoutJobChanges(
    agent: AgentId,
    revertClock: RevertClock,
    awaits: List<PendingAwaitRecord>,
): List<BuiltinAwaitJobChange> = awaits
    .asSequence()
    .filter { !it.hasImmediateOutcome && it.timeoutAt != null }
    .distinctBy { it.callId }
    .map { record ->
        val payload = AwaitTimeoutJobPayload(agent, AwaitTimeoutAnchor.Builtin(revertClock.value, record.callId))
        val key = AwaitTimeoutJob.key(payload)
        BuiltinAwaitJobChange(
            jobKey = key.value,
            ref = JobRef(AwaitTimeoutJob, key),
            payload = payload,
            cancelPrevious = true,
            nextDeadline = null,
        )
    }
    .toList()

/** Level 4 (`pending_events`) diff only: two pending calls may share the same listener. */
private fun JdbcTransaction.syncAwaitsLevel4(
    locked: LockedAgentMetadata,
    previous: List<PendingRecord>,
    next: List<PendingRecord>,
    alreadyUnlistened: Set<String> = emptySet(),
): AwaitSyncPlan {
    val old = previous.filterIsInstance<PendingAwaitRecord>()
    val current = next.filterIsInstance<PendingAwaitRecord>()
    if (old == current) return AwaitSyncPlan(next, emptySet(), emptyList(), emptyList())
    val agent = locked.agentId
    val priorByCallId = old.associateBy { it.callId }
    val activeBeforeTargets = old.filterNot { it.hasImmediateOutcome }.flatMap { it.targets() }.toSet()
    val candidateAfterTargets = current.filterNot { it.hasImmediateOutcome }.flatMap { it.targets() }.toSet()
    val registeringWaits = current.filter { !it.hasImmediateOutcome && it != priorByCallId[it.callId] }
    val newTerminalTargetIds = registeringWaits
        .filterIsInstance<PendingSpawnTerminalAwait>()
        .flatMap { it.targets() }
        .toSet()
    val jdbc = connection.connection as Connection
    val registering = registeringWaits.flatMapTo(mutableSetOf()) { it.targets() }
    // writeTimeline fenced the recipient before the tree lock. Never reacquire a membership
    // lock at level 4 or reuse the role captured at Turn startup.
    val recipient = if (registering.isEmpty()) null else activeAgentOwner(agent)
    val ledger = PostgresEventLedger(this, recipient = recipient)
    val visible = recipient?.let { jdbc.visibleEventIds(registering, it) }.orEmpty()
    val denied = (registering - visible).toMutableSet()
    val allowed = registeringWaits.filter { wait -> wait.targets().all { it in visible } }
        .flatMapTo(mutableSetOf()) { it.targets() }
    val occurredById = LinkedHashMap<String, PendingEvent>()
    val terminalImmediateWakeups = mutableListOf<DirectWakeup>()
    for (id in (activeBeforeTargets + candidateAfterTargets).sortedWith(CollateCComparator)) {
        when {
            id !in candidateAfterTargets -> {
                if (id !in alreadyUnlistened) ledger.unlisten(id, agent)
            }
            id in allowed -> {
                parseDynamicEventId(id)
                try {
                    ledger.listen(id, agent)?.let { occurredById[id] = it }
                } catch (failure: DynamicEventException) {
                    if (failure.code != DynamicEventErrorCode.NotFound) throw failure
                    denied += id
                }
            }
        }
    }
    for (id in newTerminalTargetIds) {
        if (id in denied) {
            val commandId = dynamicEventDeliveryCommandId(id, agent)
            terminalImmediateWakeups += DirectWakeup(agent, TurnControl.Steer(
                commandId = commandId,
                targetRevertClock = locked.revertClock,
                events = listOf(Work.Event.DynamicEventObserved(id, notice = "")),
                sourceEventId = commandId,
            ))
        } else {
            occurredById[id]?.let { terminalImmediateWakeups += it.lateTerminalWakeup(agent) }
        }
    }
    val enrichedNext = next.map { record ->
        if (record !is PendingAwait || record == priorByCallId[record.callId] || record.hasImmediateOutcome) return@map record
        // A marker with no private result is immediately ready and settles as Retired.
        if (record.targets().any { it in denied }) return@map record.frozenMarker()
        val hit = record.targets().firstNotNullOfOrNull { occurredById[it]?.toOccurredOrNull() }
        if (hit == null) record else record.copy(immediateOutcome = hit)
    }.let { if (it == next) next else it }
    val enrichedCurrent = enrichedNext.filterIsInstance<PendingAwaitRecord>()
    val effectiveAfterTargets = enrichedCurrent.filterNot { it.hasImmediateOutcome }.flatMap { it.targets() }.toSet()
    for (id in (candidateAfterTargets - effectiveAfterTargets).sortedWith(CollateCComparator)) {
        if (id !in occurredById && id !in alreadyUnlistened && (id in allowed || id in activeBeforeTargets)) {
            ledger.unlisten(id, agent)
        }
    }
    val removedTargets = activeBeforeTargets - effectiveAfterTargets
    val activeByCallId = enrichedCurrent.associateBy { it.callId }
    val jobChanges = buildList {
        for (call in (priorByCallId.keys + activeByCallId.keys)) {
            val prevDeadline = priorByCallId[call]?.takeUnless { it.hasImmediateOutcome }?.timeoutAt
            val nextDeadline = activeByCallId[call]?.takeUnless { it.hasImmediateOutcome }?.timeoutAt
            if (nextDeadline == prevDeadline) continue
            val payload = AwaitTimeoutJobPayload(agent, AwaitTimeoutAnchor.Builtin(locked.revertClock.value, call))
            val key = AwaitTimeoutJob.key(payload)
            add(
                BuiltinAwaitJobChange(
                    jobKey = key.value,
                    ref = JobRef(AwaitTimeoutJob, key),
                    payload = payload,
                    cancelPrevious = prevDeadline != null,
                    nextDeadline = nextDeadline,
                ),
            )
        }
    }
    return AwaitSyncPlan(enrichedNext, removedTargets, terminalImmediateWakeups, jobChanges)
}

/** Executes Level 5 (`pg_wakeup_outbox`, `agent_id` ascending) then Level 6 (`scheduled_jobs`, `COLLATE "C"` ascending). */
private fun JdbcTransaction.flushOutboxAndJobs(
    agent: AgentId,
    removedTargets: Set<String> = emptySet(),
    wakeups: List<DirectWakeup> = emptyList(),
    jobChanges: List<BuiltinAwaitJobChange> = emptyList(),
) {
    if (removedTargets.isNotEmpty() || wakeups.isNotEmpty()) {
        val ledger = PostgresEventLedger(this)
        val wakeupsByAgent = wakeups.groupBy { it.agentId }
        val targetAgents = buildSet {
            if (removedTargets.isNotEmpty()) add(agent)
            addAll(wakeupsByAgent.keys)
        }.sortedBy { it.value }
        for (targetAgent in targetAgents) {
            if (targetAgent == agent && removedTargets.isNotEmpty()) {
                deleteUnclaimedListenerWakeups(agent, removedTargets)
            }
            for (wakeup in wakeupsByAgent[targetAgent].orEmpty()) {
                ledger.enqueueDirectWakeup(wakeup.agentId, wakeup.command, wakeup.createdAt)
            }
        }
    }
    if (jobChanges.isNotEmpty()) {
        withJobs {
            for (change in jobChanges.sortedWith(compareBy(CollateCComparator) { it.jobKey })) {
                if (change.cancelPrevious) cancelIfPresent(change.ref)
                change.nextDeadline?.let { deadline ->
                    check(upsert(AwaitTimeoutJob, change.payload, ScheduleSpec.OneShot(deadline), Guard.Missing) is Mutation.Written)
                }
            }
        }
    }
}

/** One unclosed turn row returned by [scanUnclosedTurnAgents]. */
public data class UnclosedTurnAgentRow(
    public val agentId: AgentId,
    public val turnClock: TurnClock,
)

private val MaxCommitIndexExpr = AgentCommitsTable.commitIndex.max()
private val CoalescedMaxCommitIndexExpr = coalesce(MaxCommitIndexExpr, longLiteral(0L))
private val CountCommitIndexExpr = AgentCommitsTable.commitIndex.count()

/**
 * Correlated scalar subquery `(SELECT COALESCE(MAX(commit_index), 0) FROM agent_commits WHERE agent_id = agents.agent_id)`
 * so PostgreSQL executes a single O(log N) backward B-tree extremum lookup instead of scanning all commit entries.
 */
public fun correlatedLatestCommitIndexExpression(): org.jetbrains.exposed.v1.core.Expression<Long?> =
    wrapAsExpression<Long>(
        AgentCommitsTable
            .select(CoalescedMaxCommitIndexExpr)
            .where { AgentCommitsTable.agentId eq AgentsTable.agentId },
    )

private val NonMainTrackWireTypes = CommitType.NonMainTrackCommitTypes.map { it.wireName }
private val ProgressNoteLeafType: String = IndexEvent.NoSteer.ProgressNote.serializer().descriptor.serialName
private val SubagentCreatedLeafType = IndexEvent.NoSteer.SubagentCreated.serializer().descriptor.serialName
private val SubagentCompletedLeafType = StableSubagentCompletedEvent.serializer().descriptor.serialName
private val SubagentAskLeafType = StableSubagentAskEvent.serializer().descriptor.serialName
private val TerminalExitedLeafType = StableScriptRunExitedEvent.serializer().descriptor.serialName
private val SpawnTerminalLeafType = StableSpawnTerminal.serializer().descriptor.serialName
private val PendingSpawnTerminalAwaitLeafType = PendingSpawnTerminalAwait.serializer().descriptor.serialName
private val IndexEventNoSteerWireType: String = CommitType.IndexEventNoSteer.wireName
private val IndexEventSteerWireType: String = CommitType.IndexEventSteer.wireName
private val IndexWireTypes: Array<String> =
    CommitType.IndexCommitTypes.map { it.wireName }.toTypedArray()
private val OrdinaryIndexWireTypes: Array<String> =
    (CommitType.IndexCommitTypes - CommitType.IndexEventNoSteer - CommitType.IndexEventSteer)
        .map { it.wireName }.toTypedArray()
private val WorkWireTypes: Array<String> = CommitType.WorkCommitTypes.map { it.wireName }.toTypedArray()
private fun JdbcTransaction.readTimelineHeadFor(sqlAgentId: Int): TimelineHead =
    timelineHeadOrNull(sqlAgentId) ?: throw NoSuchElementException("Missing agent $sqlAgentId.")

private fun JdbcTransaction.timelineHeadOrNull(sqlAgentId: Int): TimelineHead? {
    val latestExpr = correlatedLatestCommitIndexExpression()
    val row = AgentsTable
        .select(latestExpr, AgentsTable.revertClock)
        .where { tenantAgent(AgentId(sqlAgentId)) }
        .singleOrNull() ?: return null
    return TimelineHead(
        revertClock = RevertClock(row[AgentsTable.revertClock]),
        headIndex = row[latestExpr] ?: 0L,
    )
}

internal fun tailUnsafe(sqlAgentId: Int, maxCommitIndex: Long? = null): Long =
    AgentCommitsTable
        .select(MaxCommitIndexExpr)
        .where {
            val base = AgentCommitsTable.agentId eq sqlAgentId
            if (maxCommitIndex == null) base else base and (AgentCommitsTable.commitIndex lessEq maxCommitIndex)
        }
        .singleOrNull()
        ?.get(MaxCommitIndexExpr) ?: 0L

internal fun latestSnapshot(sqlAgentId: Int, type: CommitType): AgentCommit? =
    AgentCommitsTable.select(AgentCommitsTable.payload)
        .where { (AgentCommitsTable.agentId eq sqlAgentId) and (AgentCommitsTable.commitType eq type.wireName) }
        .orderBy(AgentCommitsTable.commitIndex to SortOrder.DESC, AgentCommitsTable.partIndex to SortOrder.DESC)
        .limit(1)
        .singleOrNull()
        ?.let { type.decodePayloadJson(it[AgentCommitsTable.payload], OpenAiJsonCodec) }

internal fun latestAskUserEntriesAt(sqlAgentId: Int, throughIndex: Long): List<AskUserEntry> =
    AgentCommitsTable.select(AgentCommitsTable.payload)
        .where {
            (AgentCommitsTable.agentId eq sqlAgentId) and
                (AgentCommitsTable.commitType eq CommitType.SnapshotAskUser.wireName) and
                (AgentCommitsTable.commitIndex lessEq throughIndex)
        }
        .orderBy(AgentCommitsTable.commitIndex to SortOrder.DESC, AgentCommitsTable.partIndex to SortOrder.DESC)
        .limit(1)
        .singleOrNull()
        ?.let { (CommitType.SnapshotAskUser.decodePayloadJson(it[AgentCommitsTable.payload], OpenAiJsonCodec) as AskUserSnapshot).entries }
        .orEmpty()

private fun latestContinuationRow(sqlAgentId: Int, throughIndex: Long, after: HistoryPosition?): IndexedAgentCommit? =
    AgentCommitsTable
        .select(AgentCommitsTable.commitIndex, AgentCommitsTable.partIndex, AgentCommitsTable.payload)
        .where {
            (AgentCommitsTable.agentId eq sqlAgentId) and
                (AgentCommitsTable.commitType eq CommitType.Continuation.wireName) and
                AgentCommitsTable.commitIndex.between(after?.commitIndex ?: 1L, throughIndex) and
                (if (after == null) Op.TRUE else
                    (AgentCommitsTable.commitIndex greater after.commitIndex) or
                        ((AgentCommitsTable.commitIndex eq after.commitIndex) and
                            (AgentCommitsTable.partIndex greater after.partIndex)))
        }
        .orderBy(AgentCommitsTable.commitIndex to SortOrder.DESC, AgentCommitsTable.partIndex to SortOrder.DESC)
        .limit(1)
        .singleOrNull()
        ?.let { row ->
            IndexedAgentCommit(
                commitIndex = row[AgentCommitsTable.commitIndex],
                partIndex = row[AgentCommitsTable.partIndex],
                commit = CommitType.Continuation.decodePayloadJson(row[AgentCommitsTable.payload], OpenAiJsonCodec),
            )
        }

private fun latestCompactionPosition(
    sqlAgentId: Int,
    fromIndex: Long = 1L,
    throughIndex: Long = Long.MAX_VALUE,
): HistoryPosition? =
    AgentCommitsTable
        .select(AgentCommitsTable.commitIndex, AgentCommitsTable.partIndex)
        .where {
            (AgentCommitsTable.agentId eq sqlAgentId) and
                (AgentCommitsTable.commitType eq CommitType.CompactionPoint.wireName) and
                AgentCommitsTable.commitIndex.between(fromIndex, throughIndex)
        }
        .orderBy(AgentCommitsTable.commitIndex to SortOrder.DESC, AgentCommitsTable.partIndex to SortOrder.DESC)
        .limit(1)
        .singleOrNull()
        ?.let { HistoryPosition(it[AgentCommitsTable.commitIndex], it[AgentCommitsTable.partIndex]) }

private fun activeAcpContinuationInTx(
    sqlAgentId: Int,
    throughIndex: Long = Long.MAX_VALUE,
): IndexedContinuation<Continuation.Acp>? {
    val checkpoint = latestCompactionPosition(sqlAgentId, throughIndex = throughIndex)
    val row = latestContinuationRow(sqlAgentId, throughIndex, checkpoint) ?: return null
    val cursor = row.activeContinuationAfter(checkpoint) as? Continuation.Acp ?: return null
    return IndexedContinuation(row.commitIndex, row.partIndex, cursor)
}

private fun resolveNonCompactionAcpOriginInTx(
    sqlAgentId: Int,
    active: IndexedContinuation<Continuation.Acp>,
): IndexedContinuation<Continuation.Acp>? {
    var candidate = active
    while (true) {
        val hasCompactionInGroup = latestCompactionPosition(
            sqlAgentId = sqlAgentId,
            fromIndex = candidate.commitIndex,
            throughIndex = candidate.commitIndex,
        ) != null
        if (!hasCompactionInGroup) return candidate
        if (candidate.commitIndex <= 1L) return null
        val prev = activeAcpContinuationInTx(sqlAgentId, candidate.commitIndex - 1L) ?: return null
        val prevCursor = prev.cursor
        if (prevCursor.externalSessionId != active.cursor.externalSessionId ||
            prevCursor.clientConfigId != active.cursor.clientConfigId ||
            prevCursor.cwd != active.cursor.cwd ||
            prevCursor.waitingForAskIds != active.cursor.waitingForAskIds
        ) {
            return null
        }
        candidate = prev
    }
}

public fun latestAskUserEntries(sqlAgentId: Int): List<AskUserEntry> =
    (latestSnapshot(sqlAgentId, CommitType.SnapshotAskUser) as? AskUserSnapshot)?.entries.orEmpty()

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

private fun JdbcTransaction.queryCommittedSourceEventIdInRange(
    sqlAgentId: Int,
    range: LongRange,
    candidates: Set<String>,
): String? {
    if (candidates.isEmpty() || range.isEmpty()) return null
    val jdbc = connection.connection as Connection
    val array = jdbc.createArrayOf("text", candidates.toTypedArray())
    return try {
        jdbc.prepareStatement(
            """SELECT source_event_id FROM agent_commits
               WHERE agent_id = ? AND commit_index BETWEEN ? AND ? AND source_event_id = ANY(?)
               ORDER BY commit_index ASC, part_index ASC
               LIMIT 1""",
        ).use { stmt ->
            stmt.setInt(1, sqlAgentId)
            stmt.setLong(2, range.first)
            stmt.setLong(3, range.last)
            stmt.setArray(4, array)
            stmt.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
        }
    } finally {
        array.free()
    }
}

private fun JdbcTransaction.queryCommittedCommitIndexBySourceEventId(
    sqlAgentId: Int,
    sourceEventId: String,
): Long? {
    val jdbc = connection.connection as Connection
    return jdbc.prepareStatement(
        "SELECT commit_index FROM agent_commits WHERE agent_id = ? AND source_event_id = ? LIMIT 1",
    ).use { stmt ->
        stmt.setInt(1, sqlAgentId)
        stmt.setString(2, sourceEventId)
        stmt.executeQuery().use { rs ->
            if (rs.next()) rs.getLong(1) else null
        }
    }
}

private fun JdbcTransaction.queryCommittedSourceRowByEventId(
    sqlAgentId: Int,
    sourceEventId: String,
): RawIndexedCommitRow? {
    val jdbc = connection.connection as Connection
    return jdbc.prepareStatement(
        """
        SELECT commit_index, part_index, commit_type, payload, created_at
        FROM agent_commits
        WHERE agent_id = ? AND source_event_id = ?
        LIMIT 1
        """.trimIndent(),
    ).use { stmt ->
        stmt.setInt(1, sqlAgentId)
        stmt.setString(2, sourceEventId)
        stmt.executeQuery().use { rs ->
            if (rs.next()) rs.rawIndexedCommitRow() else null
        }
    }
}

private fun JdbcTransaction.resolvePostgresBatchSourceEventIds(
    sqlAgentId: Int,
    commits: List<AgentCommit>,
    explicitSourceEventIds: Map<Int, String>,
    checkedSourceEventIds: Set<String>,
    knownCommittedSourceEventIds: Set<String>,
): Map<Int, String> {
    val inferSource: (AgentCommit) -> InferredSourceCandidate? = { commit ->
        inferTerminalExitSource(commit) { ref -> "event:${DynamicEventId.Exited(ref).encode()}:$sqlAgentId" }
    }
    val candidates = collectBatchSourceEventIdCandidates(
        commits = commits,
        explicitSourceEventIds = explicitSourceEventIds,
        inferSource = inferSource,
    )
    if (candidates.isEmpty()) return emptyMap()
    val unchecked = if (checkedSourceEventIds.isEmpty()) candidates else candidates - checkedSourceEventIds
    val alreadyCommitted = if (unchecked.isEmpty()) {
        knownCommittedSourceEventIds
    } else {
        knownCommittedSourceEventIds + queryCommittedSourceEventIds(sqlAgentId, unchecked)
    }
    return resolveBatchSourceEventIds(
        commits = commits,
        explicitSourceEventIds = explicitSourceEventIds,
        committedSourceEventIds = alreadyCommitted,
        inferSource = inferSource,
    )
}

private fun List<AgentCommit>.hasEffectiveCompletion(): Boolean = selectEffectiveCompletion() != null

private fun <T> JdbcTransaction.appendBatch(
    sqlAgentId: Int,
    locked: LockedAgentMetadata,
    commitIndex: Long,
    commits: List<AgentCommit>,
    timestamp: Instant,
    result: T,
    explicitSourceEventIds: Map<Int, String> = emptyMap(),
    alreadyUnlistened: Set<String> = emptySet(),
    publishCompletion: Boolean = false,
    preLockedCompletion: PendingEvent? = null,
    skipAwaitSync: Boolean = false,
    knownPreviousPending: List<PendingRecord>? = null,
    checkedSourceEventIds: Set<String> = emptySet(),
    knownCommittedSourceEventIds: Set<String> = emptySet(),
): WriteOutcome<T> = appendBatchWithResult(
    sqlAgentId = sqlAgentId,
    locked = locked,
    commitIndex = commitIndex,
    commits = commits,
    timestamp = timestamp,
    explicitSourceEventIds = explicitSourceEventIds,
    alreadyUnlistened = alreadyUnlistened,
    publishCompletion = publishCompletion,
    preLockedCompletion = preLockedCompletion,
    skipAwaitSync = skipAwaitSync,
    knownPreviousPending = knownPreviousPending,
    checkedSourceEventIds = checkedSourceEventIds,
    knownCommittedSourceEventIds = knownCommittedSourceEventIds,
    resultFor = { result },
)

private fun <T> JdbcTransaction.appendBatchWithResult(
    sqlAgentId: Int,
    locked: LockedAgentMetadata,
    commitIndex: Long,
    commits: List<AgentCommit>,
    timestamp: Instant,
    explicitSourceEventIds: Map<Int, String> = emptyMap(),
    alreadyUnlistened: Set<String> = emptySet(),
    publishCompletion: Boolean = false,
    preLockedCompletion: PendingEvent? = null,
    skipAwaitSync: Boolean = false,
    knownPreviousPending: List<PendingRecord>? = null,
    checkedSourceEventIds: Set<String> = emptySet(),
    knownCommittedSourceEventIds: Set<String> = emptySet(),
    resultFor: (List<AgentCommit>) -> T,
): WriteOutcome<T> {
    require(!skipAwaitSync || (!publishCompletion && preLockedCompletion == null)) {
        "skipAwaitSync cannot be combined with completion publishing."
    }
    val normalizedTimestamp = timestamp.normalizeToPostgresMicros()
    val previous by lazy {
        knownPreviousPending ?: (latestSnapshot(sqlAgentId, CommitType.SnapshotPendingTools) as? Snapshot.PendingTools)?.items.orEmpty()
    }
    val validatedBatch = validateCommitBatch(commits) { previous }
    val pendingSnapshot = validatedBatch.filterIsInstance<Snapshot.PendingTools>().singleOrNull()
    val selectedCompletion = if (publishCompletion) validatedBatch.selectEffectiveCompletion() else null

    fun persistCommitsAndMetadata(batch: List<AgentCommit>) {
        val resolvedSourceIds = resolvePostgresBatchSourceEventIds(
            sqlAgentId, batch, explicitSourceEventIds, checkedSourceEventIds, knownCommittedSourceEventIds,
        )
        val encoded = batch.map {
            val publicCommit = if (it is Snapshot.PendingTools) Snapshot.PendingTools(it.items.publicPending()) else it
            it.commitType.wireName to publicCommit.encodePayloadJson(OpenAiJsonCodec)
        }
        AgentCommitsTable.batchInsert(encoded.withIndex().asIterable(), shouldReturnGeneratedValues = false) { row ->
            this[AgentCommitsTable.agentId] = sqlAgentId
            this[AgentCommitsTable.commitIndex] = commitIndex
            this[AgentCommitsTable.partIndex] = row.index
            this[AgentCommitsTable.commitType] = row.value.first
            this[AgentCommitsTable.createdAt] = normalizedTimestamp
            this[AgentCommitsTable.payload] = row.value.second
            this[AgentCommitsTable.sourceEventId] = resolvedSourceIds[row.index]
        }
        val snapshot = batch.filterIsInstance<Snapshot.PendingTools>().singleOrNull()
        if (snapshot != null && snapshot.items.any { it is PendingAwait && it.hasImmediateOutcome }) {
            (connection.connection as Connection).saveFrozenOutcomes(locked.agentId, commitIndex, previous, snapshot)
        }
        val settings = commits.filterIsInstance<KodexAgentSettings>().singleOrNull()
        val workspaceChanged = if (settings != null) {
            val previousCwd = queryAgentCwd(locked.agentId)
            check(updateAgentExecutionBindingInTx(sqlAgentId, settings) == 1) { "Missing Agent ${locked.agentId}." }
            previousCwd != settings.cwd
        } else {
            false
        }
        touchAgentTimestamps(locked.agentId, commitIndex, normalizedTimestamp)
        hintCatalogAfterCommit(CatalogHintKeys.agentHistory(locked.agentId))
        if (workspaceChanged) {
            hintCatalogAfterCommit(CatalogHintKeys.agentWorkspace(locked.agentId))
        }
    }

    fun cleanupUnusedPreLockedCompletion() {
        if (preLockedCompletion != null && preLockedCompletion.payload == null && preLockedCompletion.listeners.isEmpty()) {
            (connection.connection as Connection).prepareStatement(
                "DELETE FROM pending_events WHERE event_id = ? AND tenant_id = ? AND payload IS NULL AND listeners = '{}'::integer[]",
            ).use { stmt ->
                stmt.setString(1, preLockedCompletion.eventId)
                stmt.setString(2, currentUser().tenantId.value)
                stmt.executeUpdate()
            }
        }
    }

    val batch = if (skipAwaitSync) {
        persistCommitsAndMetadata(validatedBatch)
        validatedBatch
    } else if (selectedCompletion != null) {
        val oldAwaits = if (pendingSnapshot != null) {
            check(pendingSnapshot.items.isEmpty()) { "Completion batch cannot retain non-empty pending tools." }
            previous.filterIsInstance<PendingAwaitRecord>()
        } else {
            emptyList()
        }
        persistCommitsAndMetadata(validatedBatch)
        val completion = resolveBatchCompletionInTx(locked, commitIndex, selectedCompletion)
        val activeBeforeTargets = oldAwaits.filterNot { it.hasImmediateOutcome }.flatMap { it.targets() }.toSet()
        val unlistenNeeded = activeBeforeTargets - alreadyUnlistened
        val jobChanges = cancelTimeoutJobChanges(locked.agentId, locked.revertClock, oldAwaits)
        var completionWakeups = emptyList<DirectWakeup>()
        val ledger = PostgresEventLedger(this)
        if (preLockedCompletion != null) {
            check(unlistenNeeded.isEmpty()) { "Pre-locked completion requires all live targets already unlistened." }
            check(completion.eventId == preLockedCompletion.eventId)
            completionWakeups = ledger.finishEmission(preLockedCompletion, completion.payload, pgClockTimestamp()).orEmpty()
        } else {
            val completionNow = pgClockTimestamp()
            val level4Keys = buildSet {
                addAll(unlistenNeeded)
                add(completion.eventId)
            }.sortedWith(CollateCComparator)
            for (id in level4Keys) {
                if (id in unlistenNeeded) ledger.unlisten(id, locked.agentId)
                if (id == completion.eventId) {
                    completionWakeups = ledger.recordEmission(
                        completion.eventId,
                        completion.payload,
                        completionNow,
                    ).orEmpty()
                }
            }
        }
        flushOutboxAndJobs(
            agent = locked.agentId,
            removedTargets = activeBeforeTargets,
            wakeups = completionWakeups,
            jobChanges = jobChanges,
        )
        validatedBatch
    } else {
        val plan = if (pendingSnapshot != null) {
            // A caller replaying the original draft must not thaw or replace an already frozen wait.
            val retained = previous.filterIsInstance<PendingAwait>().filter { it.outcomeFrozen }.toSet()
            val next = if (retained.isEmpty()) pendingSnapshot.items else pendingSnapshot.items.map { item ->
                if (item is PendingAwait) item.frozenMarker().takeIf { it in retained } ?: item else item
            }
            syncAwaitsLevel4(locked, previous, next, alreadyUnlistened)
        } else {
            null
        }
        cleanupUnusedPreLockedCompletion()
        val effectiveBatch = if (plan == null || plan.enrichedItems === pendingSnapshot?.items) {
            validatedBatch
        } else {
            validatedBatch.map { commit ->
                if (commit === pendingSnapshot) Snapshot.PendingTools(plan.enrichedItems) else commit
            }
        }
        persistCommitsAndMetadata(effectiveBatch)
        if (plan != null) {
            flushOutboxAndJobs(
                agent = locked.agentId,
                removedTargets = plan.removedTargets,
                wakeups = plan.terminalImmediateWakeups,
                jobChanges = plan.jobChanges,
            )
        }
        effectiveBatch
    }
    return WriteOutcome(
        TimelineHead(locked.revertClock, commitIndex),
        resultFor(batch),
        catalogChanged = locked.isRoot,
        changedTypes = batch.mapTo(mutableSetOf()) { it.commitType },
    )
}

/** Outcome of sealing one issued PostgreSQL turn, including optional Level 3 ask withdrawal head. */
public data class AgentTurnSettlement(
    public val stopped: Boolean,
    public val updatedHead: TimelineHead? = null,
    public val withdrawnAcpNativeAsks: Boolean = false,
    public val isSubagent: Boolean = false,
)

public suspend fun PostgresDatabase.settleAgentStopWithHead(
    agentId: AgentId,
    turnClock: TurnClock,
): AgentTurnSettlement = suspendTransactionRetryingDrift {
    exec("SET TRANSACTION ISOLATION LEVEL READ COMMITTED")
    val locked = lockSingleAgentInTree(agentId, RowLockMode.NoKeyUpdate)
        ?: return@suspendTransactionRetryingDrift AgentTurnSettlement(stopped = false)
    settleCurrentTurnInTx(locked, turnClock)
}

public suspend fun PostgresDatabase.settleAgentStop(
    agentId: AgentId,
    turnClock: TurnClock,
): Boolean = settleAgentStopWithHead(agentId, turnClock).stopped

private fun JdbcTransaction.settleCurrentTurnInTx(
    locked: LockedAgentMetadata,
    turnClock: TurnClock,
): AgentTurnSettlement {
    if (turnClock.value <= 0L || !locked.turnOpen || locked.turnClock != turnClock) {
        return AgentTurnSettlement(stopped = false)
    }
    val jdbc = connection.connection as Connection
    val tenant = jdbc.prepareStatement(
        "UPDATE agents SET turn_open = FALSE WHERE agent_id = ? AND turn_clock = ? AND turn_open RETURNING tenant_id",
    ).use { stmt ->
        stmt.setInt(1, locked.agentId.value)
        stmt.setLong(2, turnClock.value)
        stmt.executeQuery().use { rows ->
            check(rows.next()) { "Expected open turn ${turnClock.value} for agent ${locked.agentId.value}." }
            TenantId(rows.getString(1))
        }
    }
    var updatedHead: TimelineHead? = null
    var withdrawn = false
    val sqlAgentId = locked.agentId.value
    val active = activeAcpContinuationInTx(sqlAgentId)
    if (active != null && active.cursor.waitingForAskIds == emptySet<AskId>()) {
        val origin = resolveNonCompactionAcpOriginInTx(sqlAgentId, active)
        if (origin != null && origin.cursor.waitingForAskIds == emptySet<AskId>()) {
            val baselineIds = latestAskUserEntriesAt(sqlAgentId, origin.commitIndex).mapTo(HashSet()) { it.askId }
            val latestEntries = latestAskUserEntries(sqlAgentId)
            val filtered = filterPendingAcpNativeAsks(latestEntries, origin.cursor.externalSessionId, baselineIds)
            if (filtered != null) {
                val now = pgClockTimestamp()
                val index = nextIndex(tailUnsafe(sqlAgentId))
                val outcome = appendBatch(
                    sqlAgentId = sqlAgentId,
                    locked = locked,
                    commitIndex = index,
                    commits = listOf(AskUserSnapshot(filtered)),
                    timestamp = now,
                    result = Unit,
                    skipAwaitSync = true,
                )
                updatedHead = outcome.head
                withdrawn = true
            }
        }
    }
    // Level 3 Snapshot.AskUser above must commit/run before Level 4 AgentStopped emission.
    val stopped = emitAgentStoppedInTx(tenant, locked, turnClock, pgClockTimestamp())
    return AgentTurnSettlement(
        stopped = stopped,
        updatedHead = updatedHead,
        withdrawnAcpNativeAsks = withdrawn,
        isSubagent = !locked.isRoot,
    )
}

/** Finds issued turns whose current stop fact has not yet been recorded. */
public suspend fun PostgresDatabase.scanUnclosedTurnAgents(
    limit: Int = 100,
    afterAgentId: AgentId? = null,
): List<UnclosedTurnAgentRow> =
    suspendTransaction {
        val jdbc = connection.connection as Connection
        jdbc.prepareStatement(
            """
            SELECT agent_id, turn_clock
            FROM agents
            WHERE turn_open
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
                        add(
                            UnclosedTurnAgentRow(
                                agentId = AgentId(rs.getInt(1)),
                                turnClock = TurnClock(rs.getLong(2)),
                            ),
                        )
                    }
                }
            }
        }
    }

private fun JdbcTransaction.emitAgentStoppedInTx(
    tenant: TenantId,
    locked: LockedAgentMetadata,
    turnClock: TurnClock,
    now: Instant,
): Boolean {
    if (turnClock.value <= 0L) return false
    val eventId = DynamicEventId.Stopped(locked.agentId, turnClock).encode()
    return PostgresEventLedger(this, tenant).emit(
        eventId = eventId,
        payload = DynamicEventRecordPayload(
            body = DynamicEventBody.AgentStopped(locked.agentId, turnClock),
        ),
        now = now,
    )
}

/** Borrows the caller's repeatable-read transaction; no second connection or observable state. */
public fun JdbcTransaction.agentSnapshotStorage(
    agentId: AgentId,
    requireReader: suspend () -> Unit,
): KodexAgentStorage? {
    val head = timelineHeadOrNull(agentId.value) ?: return null
    return object : AgentReads(agentId, head), CompletedToolSnapshot {
        override suspend fun <T> read(expectedRevertClock: RevertClock?, block: JdbcTransaction.() -> T): T {
            requireReader()
            expectedRevertClock?.let { checkRevertClock(it, head.revertClock) }
            return block(this@agentSnapshotStorage)
        }

        override suspend fun readOtherCompletedTools(
            range: LongRange,
            excludedIndex: Long,
            expectedRevertClock: RevertClock,
        ): List<IndexedAgentCommit> = decodeIndexedRows(
            readCommitGroups(
                range,
                setOf(CommitType.WorkCompletedTool),
                Int.MAX_VALUE,
                expectedRevertClock,
                SortOrder.ASC,
                excludedIndex = excludedIndex,
            ).second,
        )
    }
}

private class StandaloneReads(
    agentId: AgentId,
    private val database: PostgresDatabase,
    private val dispatcher: CoroutineDispatcher,
    private val requireAccess: () -> Unit,
) : AgentReads(agentId) {
    private val tenant = currentUser().tenantId

    override suspend fun <T> read(expectedRevertClock: RevertClock?, block: JdbcTransaction.() -> T): T =
        database.suspendTransaction(dispatcher) {
            if (currentUser().tenantId != tenant) throw NoSuchElementException("Missing agent $agentId.")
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
    private val onHistoryChanged: ((TimelineHead, Set<CommitType>?) -> Unit)?,
    private val onSessionGroupsChanged: (() -> Unit)?,
    initialHead: TimelineHead,
    private val reads: StandaloneReads = StandaloneReads(agentId, database, dispatcher, requireAccess),
) : MutableObservableKodexAgentStorage, DynamicEventAgentStorage, KodexAgentStorage by reads {
    public constructor(
        database: PostgresDatabase,
        agentId: AgentId,
        dispatcher: CoroutineDispatcher = database.ioDispatcher,
        requireAccess: () -> Unit = {},
        onHistoryChanged: ((TimelineHead, Set<CommitType>?) -> Unit)? = null,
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
            onHistoryChanged: ((TimelineHead, Set<CommitType>?) -> Unit)? = null,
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
    private val publishMutex = Mutex()
    private val observableTail = MutableStateFlow(initialHead.headIndex)
    private val observableRevertClock = MutableStateFlow(initialHead.revertClock.value)
    public override val latestIndexFlow: StateFlow<Long> = observableTail.asStateFlow()
    public override val revertClockFlow: StateFlow<Long> = observableRevertClock.asStateFlow()

    private fun publishTimelineHead(head: TimelineHead) {
        observableRevertClock.value = head.revertClock.value
        observableTail.value = head.headIndex
    }

    public suspend fun refreshObservableState() {
        publishMutex.withLock { publishTimelineHead(currentHead()) }
    }

    private suspend fun <T> writeTimeline(
        lockParentAscending: Boolean = false,
        lockRecipient: Boolean = false,
        callerAction: AgentAction? = null,
        lockForWrite: (JdbcTransaction.() -> LockedAgentMetadata)? = null,
        block: JdbcTransaction.(LockedAgentMetadata) -> WriteOutcome<T>,
    ): T {
        currentCoroutineContext().ensureActive()
        return publishMutex.withLock {
            withContext(NonCancellable) {
                withContext(dispatcher) {
                    requireAccess()
                    val outcome = database.suspendTransactionRetryingDrift {
                        exec("SET TRANSACTION ISOLATION LEVEL READ COMMITTED")
                        // Both paths lock the recipient before the tree. User writes also lock
                        // the caller, in the same user_id order as membership changes.
                        if (callerAction != null) {
                            if (lockAgentAccess(agentId, callerAction) == null) throw AgentWriteDenied()
                        } else if (lockRecipient) {
                            activeAgentOwner(agentId, lock = true) ?: throw NoSuchElementException("Missing agent $agentId.")
                        }
                        val locked = lockForWrite?.invoke(this) ?: lockSelfInTree(lockParentAscending)
                        block(locked)
                    }
                    outcome.head?.let { head ->
                        publishTimelineHead(head)
                        // These hooks only enqueue facts. Never do network I/O under publishMutex.
                        if (outcome.publishHead) onHistoryChanged?.invoke(head, outcome.changedTypes)
                        if (outcome.catalogChanged) onSessionGroupsChanged?.invoke()
                    }
                    outcome.result
                }
            }
        }
    }

    private fun JdbcTransaction.lockSelfInTree(lockParentAscending: Boolean): LockedAgentMetadata {
        val jdbc = connection.connection as Connection
        val pre = jdbc.prepareStatement(
            "SELECT ${rootAgentIdSql("a.agent_id")}, parent_agent_id FROM agents a WHERE agent_id = ? AND tenant_id = ?",
        ).use { stmt ->
            stmt.setInt(1, sqlAgentId)
            stmt.setString(2, currentUser().tenantId.value)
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
            .where { (AgentCommitsTable.agentId eq sqlAgentId) and (AgentCommitsTable.commitType notInList NonMainTrackWireTypes) }
            .single()[MaxCommitIndexExpr] ?: 0L

    public override suspend fun beginTurn(
        expectedTurnClock: TurnClock?,
        verifyLease: (() -> Unit)?,
    ): Pair<TimelineHead, MainTrackFrontier> = writeTimeline(lockRecipient = true) { locked ->
        val jdbc = connection.connection as Connection
        if (expectedTurnClock != null && expectedTurnClock != locked.turnClock) {
            throw MainTrackFrontierMismatchException(
                expectedTurnClock, null, MainTrackFrontier(locked.revertClock, locked.turnClock, mainTrackIndex()),
            )
        }

        if (locked.turnClock.value == Long.MAX_VALUE) {
            throw DynamicEventException(DynamicEventErrorCode.GenerationExhausted, "Agent $agentId turn_clock is exhausted.")
        }
        verifyLease?.invoke()
        // Settle the prior open turn (including Level 3 C-diff ask withdrawal) before Level 4 resetCompletion.
        val settlement = settleCurrentTurnInTx(locked, locked.turnClock)
        PostgresEventLedger(this).resetCompletion(agentId)
        val nextTurn = locked.turnClock.value + 1L
        jdbc.prepareStatement(
            "UPDATE agents SET turn_clock = ?, turn_open = TRUE WHERE agent_id = ?",
        ).use { stmt ->
            stmt.setLong(1, nextTurn)
            stmt.setInt(2, sqlAgentId)
            check(stmt.executeUpdate() == 1)
        }
        val result = TimelineHead(locked.revertClock, tailUnsafe(sqlAgentId)) to
            MainTrackFrontier(locked.revertClock, TurnClock(nextTurn), mainTrackIndex())
        WriteOutcome(
            head = settlement.updatedHead,
            result = result,
            catalogChanged = settlement.withdrawnAcpNativeAsks && locked.isRoot,
            changedTypes = if (settlement.withdrawnAcpNativeAsks) setOf(CommitType.SnapshotAskUser) else null,
        )
    }

    public override suspend fun stopTurn(turnClock: TurnClock): Boolean = writeTimeline { locked ->
        val settlement = settleCurrentTurnInTx(locked, turnClock)
        WriteOutcome(
            head = settlement.updatedHead,
            result = settlement.stopped,
            catalogChanged = settlement.withdrawnAcpNativeAsks && locked.isRoot,
            changedTypes = if (settlement.withdrawnAcpNativeAsks) setOf(CommitType.SnapshotAskUser) else null,
        )
    }

    public override suspend fun readBackAcpDispatch(
        before: MainTrackFrontier,
        expectedCursor: Continuation.Acp,
        verifyLease: () -> Unit,
    ): AcpDispatchReadback {
        require(before.mainTrackIndex >= 0L) { "Main track index ${before.mainTrackIndex} must be non-negative." }
        return writeTimeline(lockRecipient = false) { locked ->
            checkRevertClock(before.revertClock, locked.revertClock)
            val now = MainTrackFrontier(locked.revertClock, locked.turnClock, mainTrackIndex())
            val stopped = locked.turnClock == before.turnClock && before.turnClock.value > 0L && !locked.turnOpen
            if (locked.turnClock != before.turnClock || !locked.turnOpen) {
                throw MainTrackFrontierMismatchException(
                    before.turnClock,
                    before.mainTrackIndex,
                    now,
                    stopped = stopped,
                )
            }
            verifyLease()
            val readback = if (
                now.mainTrackIndex <= before.mainTrackIndex ||
                expectedCursor.waitingForAskIds != emptySet<AskId>() ||
                expectedCursor.lastDispatchedCommitIndex == null
            ) {
                AcpDispatchReadback.fromLockedParts(before, now, expectedCursor, emptyList())
            } else {
                val rows = AgentCommitsTable.select(
                    AgentCommitsTable.commitIndex,
                    AgentCommitsTable.partIndex,
                    AgentCommitsTable.commitType,
                    AgentCommitsTable.payload,
                    AgentCommitsTable.createdAt,
                ).where {
                    (AgentCommitsTable.agentId eq sqlAgentId) and
                        (AgentCommitsTable.commitIndex greater before.mainTrackIndex) and
                        (AgentCommitsTable.commitIndex lessEq now.mainTrackIndex) and
                        (AgentCommitsTable.commitType notInList NonMainTrackWireTypes)
                }.orderBy(
                    AgentCommitsTable.commitIndex to SortOrder.ASC,
                    AgentCommitsTable.partIndex to SortOrder.ASC,
                ).limit(2).toList()
                val parts = try {
                    rows.map { row ->
                        val type = CommitType.fromWireName(row[AgentCommitsTable.commitType])
                        IndexedAgentCommit(
                            commitIndex = row[AgentCommitsTable.commitIndex],
                            partIndex = row[AgentCommitsTable.partIndex],
                            commit = type.decodePayloadJson(row[AgentCommitsTable.payload], OpenAiJsonCodec),
                            createdAt = row[AgentCommitsTable.createdAt],
                        )
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                    return@writeTimeline WriteOutcome(
                        head = null,
                        result = AcpDispatchReadback.Unknown,
                        publishHead = false,
                    )
                }
                AcpDispatchReadback.fromLockedParts(before, now, expectedCursor, parts)
            }
            WriteOutcome(head = null, result = readback, publishHead = false)
        }
    }

    public override suspend fun commitInitial(
        expectedRevertClock: RevertClock,
        commits: List<AgentCommit>,
        timestamp: Instant,
    ) {
        val containsCompletion = commits.hasEffectiveCompletion()
        writeTimeline(lockParentAscending = containsCompletion, callerAction = AgentAction.Personal) { locked ->
            checkRevertClock(expectedRevertClock, locked.revertClock)
            check(mainTrackIndex() == 0L) { "Agent timeline is already initialized." }
            val index = nextIndex(tailUnsafe(sqlAgentId))
            appendBatch(
                sqlAgentId = sqlAgentId,
                locked = locked,
                commitIndex = index,
                commits = commits,
                timestamp = timestamp,
                result = Unit,
                publishCompletion = containsCompletion,
            )
        }
    }

    public override suspend fun commitIfAt(
        revertClock: RevertClock,
        turnClock: TurnClock,
        mainTrackIndex: MainTrackCommitIndex?,
        commits: List<AgentCommit>,
        timestamp: Instant,
        replayThrough: Long?,
        expectedLeaseId: String?,
        pendingDrafts: List<PendingToolDraft>?,
        sourceEventIds: Map<Int, String>,
        expectedPending: List<PendingRecord>?,
    ): Long {
        validateReplayThroughAndPendingFence(mainTrackIndex, replayThrough, expectedPending)
        val containsCompletion = commits.hasEffectiveCompletion()
        val settlingSwitch = !expectedPending.isNullOrEmpty() && commits.any { it is KodexAgentSettings }
        return writeTimeline(
            lockParentAscending = containsCompletion,
            lockRecipient = settlingSwitch || commits.any { it is Snapshot.PendingTools } ||
                pendingDrafts.orEmpty().any {
                    it is PendingToolDraft.Await || it is PendingToolDraft.Ready && it.record is PendingAwaitRecord
                },
        ) { locked ->
            checkWriteFrontier(locked, revertClock, turnClock, expectedLeaseId, mainTrackIndex)
            val currentHead = tailUnsafe(sqlAgentId)
            verifyPendingAndReplayDrift(locked, currentHead, turnClock, mainTrackIndex, replayThrough, expectedPending, settlingSwitch, commits)
            val batch = if (pendingDrafts == null) commits else {
                require(commits.none { it is Snapshot.PendingTools })
                val now = pgClockTimestamp()
                commits + Snapshot.PendingTools(pendingDrafts.map {
                    when (it) {
                        is PendingToolDraft.Ready -> it.record
                        is PendingToolDraft.Await -> it.intent.anchor(now)
                    }
                })
            }
            val effectiveBatch = if (batch.mayAffectAcpNativeAsks()) {
                val effect = classifyAcpNativeAskBatchEffect(activeAcpContinuationInTx(sqlAgentId)?.cursor, batch)
                if (effect == AcpNativeAskBatchEffect.None) batch
                else applyAcpNativeAskBatchEffect(batch, effect, latestAskUserEntries(sqlAgentId))
            } else {
                batch
            }
            val index = nextIndex(currentHead)
            appendBatch(
                sqlAgentId = sqlAgentId,
                locked = locked,
                commitIndex = index,
                commits = effectiveBatch,
                timestamp = timestamp,
                result = index,
                explicitSourceEventIds = sourceEventIds,
                publishCompletion = containsCompletion,
            )
        }
    }

    private fun JdbcTransaction.verifyPendingAndReplayDrift(
        locked: LockedAgentMetadata,
        currentHead: Long,
        turnClock: TurnClock,
        mainTrackIndex: MainTrackCommitIndex?,
        replayThrough: Long?,
        expectedPending: List<PendingRecord>?,
        settlingSwitch: Boolean,
        commits: List<AgentCommit>,
    ) {
        if (expectedPending != null) {
            val expectedHead = requireNotNull(replayThrough) {
                "expectedPending requires a non-null replayThrough."
            }
            val actualPending = latestPending()
            if (currentHead != expectedHead || actualPending != expectedPending.publicPending()) {
                throw MainTrackFrontierMismatchException(
                    turnClock,
                    mainTrackIndex,
                    MainTrackFrontier(locked.revertClock, locked.turnClock, mainTrackIndex()),
                    expectedReplayThrough = expectedHead.takeIf { currentHead != expectedHead },
                    actualHeadIndex = currentHead.takeIf { currentHead != expectedHead },
                )
            }
            if (settlingSwitch) {
                // A provider may have suspended between preparing the replay window and committing it.
                // Never rewrite a stale window in place: retry with the newly reviewed settlements.
                val outcomes = reviewReconfiguration(actualPending)
                for (commit in commits) {
                    val matches = when (commit) {
                        is StableAwait -> {
                            val output = (commit.result as? StableAwaitEventResult.Output)?.value
                            when (val outcome = outcomes[commit.callId]) {
                                is EventOutcome.Occurred -> output != null && output.eventId == outcome.eventId &&
                                    output.occurredAt == outcome.occurredAt && output.payload == outcome.publicPayloadElement()
                                is EventOutcome.Retired -> output?.retiredReason != null && output.payload == null
                                else -> output?.payload == null
                            }
                        }
                        is StableSpawnTerminal -> outcomes[commit.callId] !is EventOutcome.Retired ||
                            commit.result is StableSpawnTerminalResult.Failure
                        else -> true
                    }
                    if (!matches) throw RecoverableTurnInterruptionException("Await access changed before switch commit.")
                }
            }
        }
        if (replayThrough != null && currentHead > replayThrough && commits.selectsRetention) {
            val drift = AgentCommitsTable.select(AgentCommitsTable.payload).where {
                (AgentCommitsTable.agentId eq sqlAgentId) and (AgentCommitsTable.commitIndex greater replayThrough) and
                    (AgentCommitsTable.commitType eq CommitType.IndexEventNoSteer.wireName)
            }.any { CommitType.IndexEventNoSteer.decodePayloadJson(it[AgentCommitsTable.payload]) is CompactionRetainedItem }
            if (drift) throw MainTrackFrontierMismatchException(
                turnClock, mainTrackIndex, MainTrackFrontier(locked.revertClock, locked.turnClock, mainTrackIndex()),
                expectedReplayThrough = replayThrough, actualHeadIndex = currentHead, progressDrift = true,
            )
        }
    }

    public override suspend fun commitManualCompactionIfAt(
        commandId: String,
        targetRevertClock: Long?,
        resumeIntent: ResumeIntent,
        outcome: ManualCompactionWriteOutcome,
        executionFollowup: ManualCompactionFollowup,
        revertClock: RevertClock,
        turnClock: TurnClock,
        mainTrackIndex: MainTrackCommitIndex?,
        commits: List<AgentCommit>,
        timestamp: Instant,
        replayThrough: Long?,
        expectedLeaseId: String?,
        sourceEventIds: Map<Int, String>,
        pendingFence: ManualCompactionPendingFence?,
    ): ManualCompactionCommitResult {
        require(commandId.isNotBlank() && '\u0000' !in commandId) {
            "commandId must be non-blank without NUL."
        }
        require(targetRevertClock == null || targetRevertClock >= 0L) {
            "targetRevertClock must be null or non-negative: $targetRevertClock"
        }
        when (outcome) {
            ManualCompactionWriteOutcome.Compacted -> {
                require(commits.any { it is CompactionPoint }) {
                    "Compacted manual compaction commit must include a CompactionPoint."
                }
            }
            is ManualCompactionWriteOutcome.Unchanged -> {
                require(commits.none { it is CompactionPoint }) {
                    "Unchanged manual compaction commit must not include a CompactionPoint."
                }
                if (commits.isEmpty()) {
                    require(sourceEventIds.isEmpty()) {
                        "Receipt-only manual compaction commit must not carry sourceEventIds."
                    }
                }
            }
        }
        when (pendingFence) {
            is ManualCompactionPendingFence.CompareOnly -> require(commits.none { it is Snapshot.PendingTools }) {
                "CompareOnly pending fence forbids writing Snapshot.PendingTools."
            }
            is ManualCompactionPendingFence.Settle -> require(commits.any { it is Snapshot.PendingTools }) {
                "Settle pending fence requires Snapshot.PendingTools in commits."
            }
            null -> Unit
        }
        validateReplayThroughAndPendingFence(mainTrackIndex, replayThrough, pendingFence?.expected)
        val containsCompletion = commits.hasEffectiveCompletion()
        val settlingSwitch = pendingFence is ManualCompactionPendingFence.Settle &&
            pendingFence.expected.isNotEmpty() &&
            commits.any { it is KodexAgentSettings }
        return writeTimeline(
            lockParentAscending = containsCompletion,
            lockRecipient = settlingSwitch || commits.any { it is Snapshot.PendingTools },
        ) { locked ->
            val existing = readManualCompactionReceiptInTx(sqlAgentId, commandId, forUpdate = true)
            if (existing != null) {
                if (existing.resumeIntent != resumeIntent) {
                    throw ManualCompactionReceiptConflictException(agentId, commandId, existing.resumeIntent, resumeIntent)
                }
                return@writeTimeline WriteOutcome(
                    head = null,
                    result = ManualCompactionCommitResult(receipt = existing, commitIndex = null, replayed = true),
                    publishHead = false,
                )
            }
            checkWriteFrontier(locked, revertClock, turnClock, expectedLeaseId, mainTrackIndex)
            val currentHead = tailUnsafe(sqlAgentId)
            verifyPendingAndReplayDrift(
                locked = locked,
                currentHead = currentHead,
                turnClock = turnClock,
                mainTrackIndex = mainTrackIndex,
                replayThrough = replayThrough,
                expectedPending = pendingFence?.expected,
                settlingSwitch = settlingSwitch,
                commits = commits,
            )
            val normalizedTimestamp = timestamp.normalizeToPostgresMicros()
            if (commits.isEmpty()) {
                val unchanged = outcome as ManualCompactionWriteOutcome.Unchanged
                val receipt = ManualCompactionReceipt(
                    agentId = agentId,
                    commandId = commandId,
                    targetRevertClock = targetRevertClock,
                    executedRevertClock = locked.revertClock.value,
                    resumeIntent = resumeIntent,
                    outcome = ManualCompactionOutcome.Unchanged(unchanged.reason),
                    executionFollowup = executionFollowup,
                    createdAt = normalizedTimestamp,
                )
                insertManualCompactionReceiptInTx(receipt)
                return@writeTimeline WriteOutcome(
                    head = null,
                    result = ManualCompactionCommitResult(receipt = receipt, commitIndex = null, replayed = false),
                    publishHead = false,
                )
            }
            val effectiveBatch = if (commits.mayAffectAcpNativeAsks()) {
                val effect = classifyAcpNativeAskBatchEffect(activeAcpContinuationInTx(sqlAgentId)?.cursor, commits)
                if (effect == AcpNativeAskBatchEffect.None) commits
                else applyAcpNativeAskBatchEffect(commits, effect, latestAskUserEntries(sqlAgentId))
            } else {
                commits
            }
            val index = nextIndex(currentHead)
            val writeOutcome = appendBatch(
                sqlAgentId = sqlAgentId,
                locked = locked,
                commitIndex = index,
                commits = effectiveBatch,
                timestamp = normalizedTimestamp,
                result = index,
                explicitSourceEventIds = sourceEventIds,
                publishCompletion = containsCompletion,
            )
            val receiptOutcome = when (outcome) {
                ManualCompactionWriteOutcome.Compacted -> ManualCompactionOutcome.Compacted(index)
                is ManualCompactionWriteOutcome.Unchanged -> ManualCompactionOutcome.Unchanged(outcome.reason)
            }
            val receipt = ManualCompactionReceipt(
                agentId = agentId,
                commandId = commandId,
                targetRevertClock = targetRevertClock,
                executedRevertClock = locked.revertClock.value,
                resumeIntent = resumeIntent,
                outcome = receiptOutcome,
                executionFollowup = executionFollowup,
                createdAt = normalizedTimestamp,
            )
            insertManualCompactionReceiptInTx(receipt)
            WriteOutcome(
                head = writeOutcome.head,
                result = ManualCompactionCommitResult(receipt = receipt, commitIndex = index, replayed = false),
                catalogChanged = writeOutcome.catalogChanged,
                changedTypes = writeOutcome.changedTypes,
                publishHead = writeOutcome.publishHead,
            )
        }
    }

    public override suspend fun commitFailureBatchIfAt(
        revertClock: RevertClock,
        turnClock: TurnClock,
        mainTrackIndex: MainTrackCommitIndex,
        batch: FailureBatchInput,
        timestamp: Instant,
        expectedLeaseId: String?,
    ): FailureBatchReceipt {
        val completion = batch.commits.selectEffectiveCompletion()
        val containsCompletion = completion != null
        val abortReason = (completion?.value as? Completed.Failure)?.abortReason
        val stopping = abortReason == TurnAbortReason.Cancelled || abortReason == TurnAbortReason.Failed
        return writeTimeline(
            lockParentAscending = containsCompletion,
            lockRecipient = batch.commits.any { it is Snapshot.PendingTools && (it.items.isNotEmpty() || !stopping) },
        ) { locked ->
            checkWriteFrontier(locked, revertClock, turnClock, expectedLeaseId)
            val actualMainTrackIndex = mainTrackIndex()
            val checkedSourceIds = batch.sourceEventIds.values.toSet()
            val committedSourceIds = queryCommittedSourceEventIds(sqlAgentId, checkedSourceIds)
            when (val plan = prepareFailureBatch(batch, committedSourceIds)) {
                is FailureBatchPlan.AlreadyCommitted -> {
                    if (mainTrackIndex > actualMainTrackIndex) {
                        throw MainTrackFrontierMismatchException(
                            turnClock,
                            mainTrackIndex,
                            MainTrackFrontier(locked.revertClock, locked.turnClock, actualMainTrackIndex),
                        )
                    }
                    val existing = queryCommittedSourceRowByEventId(sqlAgentId, plan.primarySourceEventId)
                        ?: error("Committed failure source row disappeared for agent $agentId.")
                    if (existing.wireType != CommitType.CompletedFailure.wireName) {
                        throw DuplicateSourceEventException(plan.primarySourceEventId)
                    }
                    val decoded = CommitType.CompletedFailure.decodePayloadJson(existing.payloadJson, OpenAiJsonCodec)
                    if (decoded !is Completed.Failure) {
                        throw DuplicateSourceEventException(plan.primarySourceEventId)
                    }
                    WriteOutcome(
                        head = null,
                        result = FailureBatchReceipt.AlreadyCommitted(
                            commitIndex = existing.index,
                            ackableSourceEventIds = plan.ackableSourceEventIds,
                        ),
                        publishHead = false,
                    )
                }
                is FailureBatchPlan.Write -> {
                    if (mainTrackIndex != actualMainTrackIndex) {
                        throw MainTrackFrontierMismatchException(
                            turnClock,
                            mainTrackIndex,
                            MainTrackFrontier(locked.revertClock, locked.turnClock, actualMainTrackIndex),
                        )
                    }
                    val effectiveBatch = if (plan.commits.mayAffectAcpNativeAsks()) {
                        val effect = classifyAcpNativeAskBatchEffect(activeAcpContinuationInTx(sqlAgentId)?.cursor, plan.commits)
                        if (effect == AcpNativeAskBatchEffect.None) plan.commits
                        else applyAcpNativeAskBatchEffect(plan.commits, effect, latestAskUserEntries(sqlAgentId))
                    } else {
                        plan.commits
                    }
                    val index = nextIndex(tailUnsafe(sqlAgentId))
                    appendBatchWithResult<FailureBatchReceipt>(
                        sqlAgentId = sqlAgentId,
                        locked = locked,
                        commitIndex = index,
                        commits = effectiveBatch,
                        timestamp = timestamp,
                        explicitSourceEventIds = plan.sourceEventIds,
                        publishCompletion = containsCompletion,
                        checkedSourceEventIds = checkedSourceIds,
                        knownCommittedSourceEventIds = committedSourceIds,
                    ) { storedCommits ->
                        FailureBatchReceipt.Written(
                            commitIndex = index,
                            commits = storedCommits,
                            ackableSourceEventIds = plan.ackableSourceEventIds,
                        )
                    }
                }
            }
        }
    }

    public override suspend fun bindPendingSpawnTerminalIfAt(
        revertClock: RevertClock,
        turnClock: TurnClock,
        expectedLeaseId: String?,
        pending: PendingSpawnTerminal,
        dispatchTicket: String,
        timestamp: Instant,
    ): BoundPendingSpawnTerminal = writeTimeline { locked ->
        checkWriteFrontier(locked, revertClock, turnClock, expectedLeaseId)
        val previous = latestPending()
        val position = previous.indexOf(pending)
        if (position < 0 || (pending.dispatchTicket != null && pending.dispatchTicket != dispatchTicket)) {
            throw PendingRecordMismatchException()
        }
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
        val ref = allocateTerminalRef(PostgresAgentTransactions, database.schema, creator = agentId)
        val bound = existing.copy(terminalId = ref, dispatchTicket = dispatchTicket)
        val updated = previous.toMutableList().apply { this[position] = bound }
        val index = nextIndex(tailUnsafe(sqlAgentId))
        val outcome = appendBatch(
            sqlAgentId = sqlAgentId,
            locked = locked,
            commitIndex = index,
            commits = listOf(Snapshot.PendingTools(updated)),
            timestamp = timestamp,
            result = BoundPendingSpawnTerminal(bound, ref, dispatchTicket, index),
        )
        outcome
    }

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
        return writeTimeline(lockRecipient = true) { locked ->
            checkWriteFrontier(locked, revertClock, turnClock, expectedLeaseId)
            val previous = latestPending()
            val position = previous.indexOf(oldPending)
            if (position < 0) throw PendingRecordMismatchException()
            val pgNow = pgClockTimestamp()
            val timeoutAt = (pgNow + timeoutSeconds.seconds).normalizeToPostgresMicros()
            val newPending = PendingSpawnTerminalAwait(
                callId = oldPending.callId,
                itemId = oldPending.itemId,
                arguments = oldPending.arguments,
                terminalId = ref,
                startedAt = startedAt.normalizeToPostgresMicros(),
                timeoutAt = timeoutAt,
            )
            val records = previous.toMutableList().apply { this[position] = newPending }
            val index = nextIndex(tailUnsafe(sqlAgentId))
            appendBatch(
                sqlAgentId = sqlAgentId,
                locked = locked,
                commitIndex = index,
                commits = listOf(Snapshot.PendingTools(records)),
                timestamp = timestamp,
                result = TerminalAwaitTransition(index, newPending),
            )
        }
    }

    public override suspend fun reconfigureAwaitOutcomes(
        revertClock: RevertClock,
        pending: List<PendingRecord>,
    ): Map<String, EventOutcome> = reads.read(revertClock) {
        val current = latestPending()
        if (pending.publicPending() != current) throw PendingRecordMismatchException()
        reviewReconfiguration(current)
    }

    private fun JdbcTransaction.reviewReconfiguration(current: List<PendingRecord>): Map<String, EventOutcome> {
        val waits = current.filterIsInstance<PendingAwaitRecord>()
        val jdbc = connection.connection as Connection
        val live = waits.filterNot { it.hasImmediateOutcome }
        val visible = jdbc.visibleToRecipient(agentId, live.flatMapTo(mutableSetOf()) { it.targets() })
        return jdbc.reviewedAwaitOutcomes(agentId, current, waits, visible)
    }

    public override suspend fun settleBuiltinAwaitsBatchIfAt(
        revertClock: RevertClock,
        turnClock: TurnClock,
        expectedLeaseId: String?,
        targets: List<PendingRecord>,
        trailingCommits: List<AgentCommit>,
        trailingSourceEventIds: Map<Int, String>,
        buildCompletedCommit: (PendingRecord, EventOutcome?, Instant) -> AgentCommit.CompletedTool,
        timestamp: Instant,
        inboundOccurred: EventOutcome.Occurred?,
    ): BuiltinAwaitBatchSettlementResult = writeTimeline(
        lockParentAscending = trailingCommits.any { it.isExecutionResult() },
        lockRecipient = true,
    ) { locked ->
        checkWriteFrontier(locked, revertClock, turnClock, expectedLeaseId)
        val previous = latestPending()
        val currentTargets = targets.publicPending()
        val targetSet = currentTargets.toSet()
        if (!previous.containsAll(currentTargets)) throw PendingRecordMismatchException()
        val pgNow = pgClockTimestamp()
        val recipient = checkNotNull(activeAgentOwner(agentId))
        val ledger = PostgresEventLedger(this, recipient = recipient)
        val waits = currentTargets.filterIsInstance<PendingAwaitRecord>()
        val liveWaits = waits.filterNot { it.hasImmediateOutcome }
        val remaining = previous.filterNot { it in targetSet }
        val mayComplete = trailingCommits.any { it.isExecutionResult() }
        val completionSourceIds = if (mayComplete) trailingSourceEventIds.values.toSet() else emptySet()
        val committedExplicit = queryCommittedSourceEventIds(sqlAgentId, completionSourceIds)
        val willComplete = if (!mayComplete) {
            false
        } else {
            val seenExplicit = LinkedHashSet<String>(committedExplicit)
            val survivingTrailing = buildList {
                for ((idx, commit) in trailingCommits.withIndex()) {
                    val explicitId = trailingSourceEventIds[idx]
                    if (explicitId != null && !seenExplicit.add(explicitId)) continue
                    add(commit)
                }
            }
            val directComplete = survivingTrailing
                .filterNot { it.isTransparentSwitchCheckpoint() }
                .executionPositionInGroup { it.commitType }
                ?.commitType?.isExecutionResult() == true
            if (directComplete) {
                require(remaining.isEmpty()) { "Cannot complete with a non-empty pending snapshot." }
                true
            } else if (remaining.isEmpty()) {
                val targetTerminalIds = targets.filterIsInstance<PendingSpawnTerminalAwait>()
                    .mapTo(HashSet()) { it.terminalId }
                survivingTrailing
                    .filterNot { commit ->
                        commit.isTransparentSwitchCheckpoint() ||
                            (commit is StableScriptRunExitedEvent && commit.terminalId in targetTerminalIds)
                    }
                    .executionPositionInGroup { it.commitType }
                    ?.commitType?.isExecutionResult() == true
            } else {
                false
            }
        }
        val shared = remaining.filterIsInstance<PendingAwaitRecord>()
            .filterNot { it.hasImmediateOutcome }
            .flatMap { it.targets() }
            .toSet()
        val liveTargetSet = liveWaits.flatMap { it.targets() }.toSet()
        val completedEventId = DynamicEventId.Completed(agentId).encode()
        val needPreLockCompletion = willComplete &&
            liveTargetSet.any { CollateCComparator.compare(it, completedEventId) > 0 }
        val lockOrderIds = buildSet {
            addAll(liveTargetSet)
            if (needPreLockCompletion) add(completedEventId)
        }.sortedWith(CollateCComparator)
        val preUnlistened = LinkedHashSet<String>()
        var preLockedCompletion: PendingEvent? = null
        for (id in lockOrderIds) {
            if (id in liveTargetSet && id !in shared) {
                ledger.unlisten(id, agentId)
                preUnlistened += id
            }
            if (needPreLockCompletion && id == completedEventId) {
                preLockedCompletion = ledger.lockRowForEmission(completedEventId)
            }
        }
        val jdbc = connection.connection as Connection
        val trailingEvents = trailingCommits.map { commit ->
            when (commit) {
                is Work.Event.DynamicEventObserved -> commit.eventId
                is StableScriptRunExitedEvent -> commit.terminalId?.let { DynamicEventId.Exited(it).encode() }
                else -> null
            }
        }
        val visible = jdbc.visibleEventIds(buildSet {
            liveWaits.flatMapTo(this) { it.targets() }
            inboundOccurred?.let { add(it.eventId) }
            trailingEvents.filterNotNullTo(this)
        }, recipient)
        val resolvedOutcomes = jdbc.reviewedAwaitOutcomes(agentId, previous, waits, visible).toMutableMap()
        val eligible = liveWaits.filterNot { it.callId in resolvedOutcomes }
        val retainedIds = eligible.flatMapTo(mutableSetOf()) { it.targets() }
        // A reusable Completed address may already point to a different turn.
        inboundOccurred?.let { retainedIds.remove(it.eventId) }
        val retained = ledger.readOccurred(retainedIds)
        for (wait in eligible) {
            val occurred = wait.targets().firstNotNullOfOrNull { id ->
                inboundOccurred?.takeIf { it.eventId == id } ?: retained[id]?.toOccurredOrNull()
            }
            val timeout = wait.timeoutAt
            if (occurred != null) resolvedOutcomes[wait.callId] = occurred
            else if (timeout != null && timeout <= pgNow) {
                resolvedOutcomes[wait.callId] = EventOutcome.TimedOut("await.timeout:$agentId:${wait.callId}", timeout)
            }
        }
        val completedTools = currentTargets.map { record ->
            buildCompletedCommit(record, (record as? PendingAwaitRecord)?.callId?.let(resolvedOutcomes::get), pgNow)
        }
        val absorbedTerminalRefs = completedTools.filterIsInstance<StableSpawnTerminal>().mapNotNull { commit ->
            val out = (commit.result as? StableSpawnTerminalResult.Output)?.value
            if (out != null && out.status != TerminalExecutionStatus.Running) out.terminalId else null
        }.toSet()
        val absorbedEventIds = absorbedTerminalRefs.mapTo(LinkedHashSet()) { "event:${DynamicEventId.Exited(it).encode()}:$agentId" }

        // Gather all candidate event IDs from trailing commits AND resolved Owner outcomes to deduplicate atomically.
        val candidateSourceIds = LinkedHashSet<String>()
        candidateSourceIds += absorbedEventIds
        candidateSourceIds += trailingSourceEventIds.values
        for (commit in trailingCommits) {
            when (commit) {
                is StableScriptRunExitedEvent -> commit.terminalId?.let { candidateSourceIds += "event:${DynamicEventId.Exited(it).encode()}:$agentId" }
                else -> Unit
            }
        }
        val ownerOutcomes = resolvedOutcomes.values.mapNotNull { outcome ->
            if (outcome !is EventOutcome.Occurred || outcome.ownerAgentId != agentId) return@mapNotNull null
            val body = runCatching { outcome.decodeBody() }.getOrNull()
            if (body is DynamicEventBody.AskAnswered && body.resolvedRevertClock != locked.revertClock) return@mapNotNull null
            val sourceId = body?.deliveryCommandId(outcome.eventId, agentId) ?: "event:${outcome.eventId}:$agentId"
            body to sourceId
        }
        for ((_, sourceId) in ownerOutcomes) {
            candidateSourceIds += sourceId
        }
        val alreadyCommitted = committedExplicit + queryCommittedSourceEventIds(sqlAgentId, candidateSourceIds - completionSourceIds)
        val emittedSourceIds = LinkedHashSet<String>(alreadyCommitted.size + absorbedEventIds.size).apply {
            addAll(alreadyCommitted)
            addAll(absorbedEventIds)
        }

        val effectiveTrailing = mutableListOf<AgentCommit>()
        val effectiveTrailingSourceIds = LinkedHashMap<Int, String>()
        // 1. Keep non-duplicate caller trailing commits (e.g. from an inbound Steer that woke AwaitPending).
        for ((idx, commit) in trailingCommits.withIndex()) {
            if (inboundOccurred != null && inboundOccurred.eventId !in visible) continue
            if (trailingEvents[idx]?.let { it !in visible } == true) continue
            val eventId = trailingSourceEventIds[idx] ?: when (commit) {
                is StableScriptRunExitedEvent -> commit.terminalId?.let { "event:${DynamicEventId.Exited(it).encode()}:$agentId" }
                else -> null
            }
            if (eventId != null && !emittedSourceIds.add(eventId)) continue
            val outIdx = effectiveTrailing.size
            effectiveTrailing += commit
            if (eventId != null) effectiveTrailingSourceIds[outIdx] = eventId
        }
        // 2. Supplement any Owner steerable body for directly-resolved Occurred outcomes where currentAgent == ownerAgentId
        //    and the body was neither already committed nor absorbed by a tool result / trailing commit (§五.1 item 5).
        for ((body, sourceId) in ownerOutcomes) {
            if (sourceId in emittedSourceIds) continue
            val steerable = body?.toOwnerSteerableOrNull() ?: continue
            emittedSourceIds += sourceId
            val outIdx = effectiveTrailing.size
            effectiveTrailing += steerable
            effectiveTrailingSourceIds[outIdx] = sourceId
        }

        val prefix = listOf<AgentCommit>(Snapshot.PendingTools(remaining)) + completedTools
        val shiftedTrailingSourceIds = effectiveTrailingSourceIds.mapKeys { (idx, _) -> idx + prefix.size }
        val index = nextIndex(tailUnsafe(sqlAgentId))
        val commits = prefix + effectiveTrailing
        appendBatch(
            sqlAgentId = sqlAgentId,
            locked = locked,
            commitIndex = index,
            commits = commits,
            timestamp = timestamp,
            result = BuiltinAwaitBatchSettlementResult(index, resolvedOutcomes, absorbedTerminalRefs),
            explicitSourceEventIds = shiftedTrailingSourceIds,
            alreadyUnlistened = preUnlistened,
            publishCompletion = willComplete,
            preLockedCompletion = preLockedCompletion,
            knownPreviousPending = previous,
            checkedSourceEventIds = candidateSourceIds,
            knownCommittedSourceEventIds = alreadyCommitted,
        )
    }

    private fun JdbcTransaction.checkWriteFrontier(
        locked: LockedAgentMetadata,
        revertClock: RevertClock,
        turnClock: TurnClock,
        expectedLeaseId: String? = null,
        expectedMainTrackIndex: MainTrackCommitIndex? = null,
    ) {
        checkRevertClock(revertClock, locked.revertClock)
        val actualIndex = if (expectedMainTrackIndex != null) mainTrackIndex() else null
        val stopped = expectedLeaseId != null && locked.turnClock == turnClock && turnClock.value > 0 && !locked.turnOpen
        if (locked.turnClock != turnClock || expectedMainTrackIndex != actualIndex || stopped) {
            throw MainTrackFrontierMismatchException(
                turnClock,
                expectedMainTrackIndex,
                MainTrackFrontier(locked.revertClock, locked.turnClock, actualIndex ?: mainTrackIndex()),
                stopped = stopped,
            )
        }
    }

    public override suspend fun addPendingIfAt(
        revertClock: RevertClock,
        turnClock: TurnClock,
        pending: PendingRecord,
        timestamp: Instant,
        expectedLeaseId: String?,
    ): Long = writeTimeline(lockRecipient = pending is PendingAwaitRecord) { locked ->
        checkWriteFrontier(locked, revertClock, turnClock, expectedLeaseId)
        val index = nextIndex(tailUnsafe(sqlAgentId))
        val previous = latestPending()
        val updated = previous + pending
        appendBatch(sqlAgentId, locked, index, listOf(Snapshot.PendingTools(updated)), timestamp, index)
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
    ): Long {
        val containsCompletion = trailingCommits.hasEffectiveCompletion()
        return writeTimeline(lockParentAscending = containsCompletion) { locked ->
            checkWriteFrontier(locked, revertClock, turnClock, expectedLeaseId)
            val previous = latestPending()
            val position = previous.indexOf(pending.publicPendingRecord())
            if (position < 0) throw PendingRecordMismatchException()
            val remaining = previous.toMutableList().apply { removeAt(position) }
            val settings = settingsPatch(patchSettings, trailingCommits)
            val prefix = listOfNotNull(Snapshot.PendingTools(remaining), completed, settings)
            val commits = prefix + trailingCommits
            val shiftedSourceIds = sourceEventIds.mapKeys { it.key + prefix.size }
            val index = nextIndex(tailUnsafe(sqlAgentId))
            appendBatch(
                sqlAgentId = sqlAgentId,
                locked = locked,
                commitIndex = index,
                commits = commits,
                timestamp = timestamp,
                result = index,
                explicitSourceEventIds = shiftedSourceIds,
                publishCompletion = containsCompletion,
            )
        }
    }

    public override suspend fun replacePendingIfAt(
        revertClock: RevertClock,
        turnClock: TurnClock,
        oldPending: PendingRecord,
        newPending: PendingRecord,
        timestamp: Instant,
        expectedLeaseId: String?,
    ): Long = writeTimeline(lockRecipient = newPending is PendingAwaitRecord) { locked ->
        checkWriteFrontier(locked, revertClock, turnClock, expectedLeaseId)
        val previous = latestPending()
        val position = previous.indexOf(oldPending.publicPendingRecord())
        if (position < 0) throw PendingRecordMismatchException()
        val records = previous.toMutableList().apply { this[position] = newPending }
        val index = nextIndex(tailUnsafe(sqlAgentId))
        appendBatch(sqlAgentId, locked, index, listOf(Snapshot.PendingTools(records)), timestamp, index)
    }

    public override suspend fun settleParkedAwaitStopIfAt(
        expectedRevertClock: RevertClock,
        pendingSnapshotIndex: Long,
        expectedTurnClock: TurnClock,
        deferredProgressNotes: List<DeferredProgressNote>,
        verifyLease: (() -> Unit)?,
    ): Long? {
        if (pendingSnapshotIndex <= 0L) return null
        return writeTimeline(lockParentAscending = true, callerAction = AgentAction.Control) { locked ->
            if (locked.turnOpen) return@writeTimeline WriteOutcome(head = null, result = null)
            try {
                checkWriteFrontier(locked, expectedRevertClock, expectedTurnClock, expectedLeaseId = null)
            } catch (_: RevertClockMismatchException) {
                return@writeTimeline WriteOutcome(head = null, result = null)
            } catch (_: MainTrackFrontierMismatchException) {
                return@writeTimeline WriteOutcome(head = null, result = null)
            }
            if (latestAskUserEntries(sqlAgentId).any(AskUserEntry::isPending)) {
                return@writeTimeline WriteOutcome(head = null, result = null)
            }
            val waits = (connection.connection as Connection).readAgentStateRow(agentId) {
                val pendingIndex = getLong("pending_index")
                if (wasNull()) return@readAgentStateRow null
                val items = effectivePending()
                val stateType = getString("state_type")?.let(CommitType::fromWireName)
                val stoppableIndex = stoppableParkedAwaitSnapshotIndex(
                    pendingSnapshotIndex = pendingIndex,
                    pendingItems = items,
                    stateCommitIndex = getLong("state_index").takeUnless { wasNull() },
                    stateIsExecutionCompletion = stateType?.isEffectiveExecutionCompletion() == true,
                    hasPendingAsk = false,
                )
                if (stoppableIndex != pendingSnapshotIndex) return@readAgentStateRow null
                items.map { it as PendingAwaitRecord }
            } ?: return@writeTimeline WriteOutcome(head = null, result = null)
            val pgNow = pgClockTimestamp()
            val committedNoteIds = if (deferredProgressNotes.isEmpty()) {
                emptySet()
            } else {
                queryCommittedSourceEventIds(sqlAgentId, deferredProgressNotes.mapTo(mutableSetOf()) { it.sourceEventId })
            }
            val batch = buildParkedAwaitStopBatch(waits, deferredProgressNotes, committedNoteIds)
            val index = nextIndex(tailUnsafe(sqlAgentId))
            verifyLease?.invoke()
            appendBatch<Long?>(
                sqlAgentId = sqlAgentId,
                locked = locked,
                commitIndex = index,
                commits = batch.commits,
                timestamp = pgNow,
                result = index,
                explicitSourceEventIds = batch.explicitSourceEventIds,
                publishCompletion = true,
            )
        }
    }

    private fun JdbcTransaction.latestPending(): List<PendingRecord> =
        (connection.connection as Connection).readAgentStateRow(agentId) { effectivePending() }.orEmpty()

    public override suspend fun patchSettingsIfAt(
        expectedRevertClock: RevertClock,
        expectedTurnClock: TurnClock,
        trailingCommits: List<AgentCommit>,
        timestamp: Instant,
        expectedLeaseId: String?,
        transform: (KodexAgentSettings) -> KodexAgentSettings?,
    ): Long? {
        val containsCompletion = trailingCommits.hasEffectiveCompletion()
        return writeTimeline(lockParentAscending = containsCompletion) { locked ->
            checkWriteFrontier(locked, expectedRevertClock, expectedTurnClock, expectedLeaseId)
            val commits = listOfNotNull(settingsPatch(transform, trailingCommits)) + trailingCommits
            if (commits.isEmpty()) return@writeTimeline WriteOutcome(head = null, result = null)
            val index = nextIndex(tailUnsafe(sqlAgentId))
            appendBatch<Long?>(
                sqlAgentId = sqlAgentId,
                locked = locked,
                commitIndex = index,
                commits = commits,
                timestamp = timestamp,
                result = index,
                publishCompletion = containsCompletion,
            )
        }
    }

    private fun settingsPatch(
        transform: ((KodexAgentSettings) -> KodexAgentSettings?)?,
        trailingCommits: List<AgentCommit>,
    ): KodexAgentSettings? {
        require(trailingCommits.none { it is KodexAgentSettings }) { "Settings must be changed through the patch." }
        if (transform == null) return null
        val current = checkNotNull(latestSnapshot(sqlAgentId, CommitType.SnapshotLlmSettings) as? KodexAgentSettings) {
            "No settings snapshot to patch."
        }
        val updated = transform(current) ?: return null
        require(updated.cwd == current.cwd && updated.runner.providerConfig == current.runner.providerConfig) {
            "Settings patch must not change the execution binding."
        }
        return updated.takeUnless { it == current }
    }

    public override suspend fun appendProgressNoteIfAt(
        expectedRevertClock: RevertClock,
        expectedTurnClock: TurnClock,
        message: String,
        sourceEventId: String,
        timestamp: Instant,
        verifyLease: (() -> Unit)?,
    ): Long {
        require(sourceEventId.isNotBlank()) { "ProgressNote sourceEventId must not be blank." }
        return writeTimeline { locked ->
            checkWriteFrontier(locked, expectedRevertClock, expectedTurnClock, expectedLeaseId = null)
            verifyLease?.invoke()
            queryCommittedCommitIndexBySourceEventId(sqlAgentId, sourceEventId)?.let { existingIndex ->
                return@writeTimeline WriteOutcome(head = null, result = existingIndex, publishHead = false)
            }
            val normalizedTimestamp = timestamp.normalizeToPostgresMicros()
            val index = nextIndex(tailUnsafe(sqlAgentId))
            val commit = IndexEvent.NoSteer.ProgressNote(message)
            appendBatch(
                sqlAgentId = sqlAgentId,
                locked = locked,
                commitIndex = index,
                commits = listOf(commit),
                timestamp = normalizedTimestamp,
                result = index,
                explicitSourceEventIds = mapOf(0 to sourceEventId),
            )
        }
    }

    public override suspend fun readTerminalExits(
        refs: Set<ScriptRunRef>,
    ): Map<ScriptRunRef, EventOutcome.Occurred> {
        if (refs.isEmpty()) return emptyMap()
        val ids = refs.associateBy { DynamicEventId.Exited(it).encode() }
        return reads.read {
            val recipient = activeAgentOwner(agentId, lock = true) ?: return@read emptyMap()
            val rows = PostgresEventLedger(this, recipient = recipient).readOccurred(ids.keys)
            buildMap {
                for ((id, row) in rows) {
                    val ref = ids.getValue(id)
                    val occurred = row.toOccurredOrNull() ?: continue
                    val exit = occurred.decodeBody() as? DynamicEventBody.ScriptRunExited
                    if (occurred.eventId == id && exit?.terminalId == ref) put(ref, occurred)
                }
            }
        }
    }

    public override suspend fun isPendingSubagentAsk(event: StableSubagentAskEvent): Boolean = reads.read {
        (connection.connection as Connection).isPendingSubagentAsk(agentId, event)
    }

    // Both ask operations already have C's exact position. Resolve it under the
    // same agent lock as the clock checks and the write; E alone is reusable.
    private inline fun JdbcTransaction.requireOpenAcpDispatchOrigin(
        locked: LockedAgentMetadata,
        fence: AcpNativeAskDispatchFence,
        onMismatch: (AcpNativeAskCleanupOutcome) -> Nothing,
    ): IndexedContinuation<Continuation.Acp> {
        checkWriteFrontier(locked, fence.revertClock, fence.turnClock, expectedLeaseId = null)
        if (locked.turnClock.value <= 0L || !locked.turnOpen) {
            throw MainTrackFrontierMismatchException(
                fence.turnClock,
                expectedMainTrackIndex = null,
                actual = MainTrackFrontier(locked.revertClock, locked.turnClock, mainTrackIndex()),
                stopped = locked.turnClock.value > 0L && !locked.turnOpen,
            )
        }
        val active = activeAcpContinuationInTx(sqlAgentId)
        if (active == null || active.cursor.externalSessionId != fence.externalSessionId) {
            onMismatch(AcpNativeAskCleanupOutcome.CursorInvalidated)
        }
        // A handover must retain its asks. A legacy null wait set is not a dispatch.
        if (!active.cursor.waitingForAskIds.isNullOrEmpty()) {
            onMismatch(AcpNativeAskCleanupOutcome.HandoverRetained)
        }
        if (active.cursor.waitingForAskIds == null) {
            onMismatch(AcpNativeAskCleanupOutcome.CursorInvalidated)
        }
        val origin = resolveNonCompactionAcpOriginInTx(sqlAgentId, active)
            ?: onMismatch(AcpNativeAskCleanupOutcome.CursorInvalidated)
        if (origin.commitIndex != fence.cursorCommitIndex || origin.partIndex != fence.cursorPartIndex ||
            origin.cursor.externalSessionId != fence.externalSessionId || origin.cursor.waitingForAskIds != emptySet<AskId>()
        ) {
            onMismatch(AcpNativeAskCleanupOutcome.CursorInvalidated)
        }
        return origin
    }

    private fun JdbcTransaction.createAskUserInTx(
        locked: LockedAgentMetadata,
        questions: RequestUserInputArgs,
        timestamp: Instant,
        deliveryMode: AskUserDeliveryMode,
        source: AskUserSource?,
    ): WriteOutcome<AskUserCreation> {
        val entries = latestAskUserEntries(sqlAgentId)
        if (source != null) {
            val existing = entries.firstOrNull { it.source == source }
            if (existing != null) return WriteOutcome(null, AskUserCreation(existing, false, locked.revertClock))
        }
        requireValidRequestUserInputArgs(questions)
        val normalizedTimestamp = timestamp.normalizeToPostgresMicros()
        val maxAskId = AgentsTable.select(AgentsTable.askClock)
            .where { AgentsTable.agentId eq sqlAgentId }.single()[AgentsTable.askClock]
        if (maxAskId == Long.MAX_VALUE) {
            throw DynamicEventException(DynamicEventErrorCode.GenerationExhausted, "Agent $agentId AskId is exhausted.")
        }
        val entry = AskUserEntry(AskId(maxAskId + 1), questions, createdAt = normalizedTimestamp, deliveryMode = deliveryMode, source = source)
        AgentsTable.update({ AgentsTable.agentId eq sqlAgentId }) { it[askClock] = entry.askId.value }
        val outcome = appendBatch(sqlAgentId, locked, nextIndex(tailUnsafe(sqlAgentId)), listOf(AskUserSnapshot(entries + entry)), normalizedTimestamp, entry)
        enqueueSubagentAskInTx(locked, entry.askId, locked.revertClock, normalizedTimestamp)
        val revertClock = locked.revertClock
        val id = entry.askId
        val withdraw: (suspend (Instant) -> Boolean)? = if (deliveryMode == AskUserDeliveryMode.SynchronousCli) {
            { at -> withdrawSynchronousAsk(id, revertClock, at, callerAction = null) }
        } else null
        return WriteOutcome(outcome.head, AskUserCreation(entry, true, revertClock, withdraw), outcome.catalogChanged, outcome.changedTypes)
    }

    public override suspend fun createAskUser(
        questions: RequestUserInputArgs,
        timestamp: Instant,
        deliveryMode: AskUserDeliveryMode,
        expectedRevertClock: RevertClock?,
        source: AskUserSource?,
    ): AskUserCreation = writeTimeline(lockParentAscending = true, callerAction = AgentAction.Ask) { locked ->
        expectedRevertClock?.let { checkRevertClock(it, locked.revertClock) }
        require(source !is AskUserSource.AcpNative) {
            "ACP native ask creation requires an AcpNativeAskDispatchFence."
        }
        createAskUserInTx(locked, questions, timestamp, deliveryMode, source)
    }

    public override suspend fun createAskUser(
        questions: RequestUserInputArgs,
        timestamp: Instant,
        deliveryMode: AskUserDeliveryMode,
        expectedRevertClock: RevertClock?,
        source: AskUserSource.AcpNative,
        acpDispatchFence: AcpNativeAskDispatchFence,
    ): AskUserCreation {
        require(source.externalSessionId == acpDispatchFence.externalSessionId) {
            "ACP native ask source externalSessionId '${source.externalSessionId}' does not match dispatch fence '${acpDispatchFence.externalSessionId}'."
        }
        return writeTimeline(lockParentAscending = true) { locked ->
            expectedRevertClock?.let { checkRevertClock(it, locked.revertClock) }
            requireOpenAcpDispatchOrigin(locked, acpDispatchFence) {
                throw AcpNativeAskFenceMismatchException(
                    "ACP dispatch cursor (${acpDispatchFence.cursorCommitIndex}, ${acpDispatchFence.cursorPartIndex}, '${acpDispatchFence.externalSessionId}') is no longer active.",
                )
            }
            createAskUserInTx(locked, questions, timestamp, deliveryMode, source)
        }
    }

    public override suspend fun withdrawPendingAcpNativeAsksIfAtCursor(
        fence: AcpNativeAskDispatchFence,
        timestamp: Instant,
    ): AcpNativeAskCleanupOutcome = writeTimeline(lockParentAscending = false) { locked ->
        val origin = requireOpenAcpDispatchOrigin(locked, fence) { outcome ->
            return@writeTimeline WriteOutcome(head = null, result = outcome)
        }
        val baselineIds = latestAskUserEntriesAt(sqlAgentId, origin.commitIndex).mapTo(HashSet()) { it.askId }
        val latestEntries = latestAskUserEntries(sqlAgentId)
        val filtered = filterPendingAcpNativeAsks(latestEntries, origin.cursor.externalSessionId, baselineIds)
            ?: return@writeTimeline WriteOutcome(head = null, result = AcpNativeAskCleanupOutcome.NoDiff)
        val index = nextIndex(tailUnsafe(sqlAgentId))
        appendBatch(
            sqlAgentId = sqlAgentId,
            locked = locked,
            commitIndex = index,
            commits = listOf(AskUserSnapshot(filtered)),
            timestamp = timestamp,
            result = AcpNativeAskCleanupOutcome.Withdrawn,
            skipAwaitSync = true,
        )
    }

    /**
     * Unified write-lock first settlement for AskUser:
     * - Locks `Tree(root)` Shared and the asking Agent's row. No delivery targets its parent.
     * - Uses a single database timestamp for the answer, snapshot and event retention window.
     * - Unarchives an archived root without moving the execution position of any Agent.
     * - Emits `DynamicEventId.Resolved(agentId, locked.revertClock, askId)` via the unified ledger
     *   (which writes the Owner outbox iff `SteerTurn`).
     */
    public override suspend fun answerAskUser(
        askId: AskId,
        response: RequestUserInputResponse,
        timestamp: Instant,
        expectedRevertClock: RevertClock?,
    ): AskUserEntry = writeTimeline(callerAction = AgentAction.Ask) { locked ->
        expectedRevertClock?.let { checkRevertClock(it, locked.revertClock) }
        val entries = latestAskUserEntries(sqlAgentId).toMutableList()
        val position = entries.indexOfFirst { it.askId == askId }
        if (position < 0) throw AskUserUnavailable(askId)
        val entry = entries[position]
        if (entry.answer != null) throw AskUserAlreadyAnswered(askId)
        requireValidRequestUserInputResponse(entry.questions, response)
        val pgNow = pgClockTimestamp()
        val answered = entry.copy(
            answer = AskUserAnswer(response, pgNow, resolvedRevertClock = locked.revertClock),
        )
        entries[position] = answered
        val outcome = appendBatch(
            sqlAgentId = sqlAgentId,
            locked = locked,
            commitIndex = nextIndex(tailUnsafe(sqlAgentId)),
            commits = listOf(AskUserSnapshot(entries)),
            timestamp = pgNow,
            result = answered,
        )
        if (locked.isRoot) unarchiveAgentIfArchived(locked.agentId)
        val eventId = DynamicEventId.Resolved(agentId, locked.revertClock, askId).encode()
        PostgresEventLedger(this).emit(
            eventId = eventId,
            payload = DynamicEventRecordPayload(
                ownerAgentId = agentId.takeIf { entry.deliveryMode == AskUserDeliveryMode.SteerTurn },
                body = DynamicEventBody.AskAnswered(
                    agentId = agentId,
                    resolvedRevertClock = locked.revertClock,
                    askId = askId,
                    questions = entry.questions,
                    response = response,
                    answeredAt = pgNow,
                ),
            ),
            now = pgNow,
        )
        outcome
    }

    public override suspend fun removePendingAskUser(
        askId: AskId, expectedRevertClock: RevertClock, timestamp: Instant,
    ): Boolean = withdrawSynchronousAsk(askId, expectedRevertClock, timestamp, AgentAction.Ask)

    // Only the creation receipt can select recipient-only locking. The storage instance fixes the Agent.
    private suspend fun withdrawSynchronousAsk(
        askId: AskId, expectedRevertClock: RevertClock, timestamp: Instant, callerAction: AgentAction?,
    ): Boolean = writeTimeline(lockRecipient = true, callerAction = callerAction) { locked ->
        checkRevertClock(expectedRevertClock, locked.revertClock)
        val entries = latestAskUserEntries(sqlAgentId)
        val position = entries.indexOfFirst { it.askId == askId }
        if (position < 0) return@writeTimeline WriteOutcome(null, false)
        val entry = entries[position]
        if (!entry.isPending || entry.deliveryMode != AskUserDeliveryMode.SynchronousCli) {
            return@writeTimeline WriteOutcome(null, false)
        }
        val updated = AskUserSnapshot(entries.toMutableList().apply { removeAt(position) })
        appendBatch(sqlAgentId, locked, nextIndex(tailUnsafe(sqlAgentId)), listOf(updated), timestamp, true)
    }

    public override suspend fun revertTo(
        expectedRevertClock: RevertClock,
        expectedTurnClock: TurnClock,
        commitIndex: Long,
        expectedLeaseId: String?,
        resume: Boolean,
        commandId: String?,
        verifyLease: ((Long) -> Unit)?,
    ): TimelineHead {
        require(commitIndex >= 1L) { "Revert boundary $commitIndex must be >= 1." }
        return writeTimeline(lockParentAscending = true, lockRecipient = true) { locked ->
            checkWriteFrontier(locked, expectedRevertClock, expectedTurnClock, expectedLeaseId)
            val currentHead = tailUnsafe(sqlAgentId)
            if (commitIndex > currentHead) {
                throw InvalidHistoryBoundaryException(commitIndex, TimelineHead(locked.revertClock, currentHead))
            }
            val retainedHead = if (commitIndex == currentHead) currentHead else tailUnsafe(sqlAgentId, maxCommitIndex = commitIndex)
            verifyLease?.invoke(retainedHead)
            if (locked.revertClock.value == Long.MAX_VALUE) {
                throw DynamicEventException(DynamicEventErrorCode.GenerationExhausted, "Agent $agentId revert clock is exhausted.")
            }
            val jdbc = connection.connection as Connection
            val pgNow = pgClockTimestamp()

            // Pre-truncation reads (before DELETE destroys suffix evidence!).
            val hasInitialSettings = AgentCommitsTable
                .select(AgentCommitsTable.id)
                .where {
                    (AgentCommitsTable.agentId eq sqlAgentId) and
                        (AgentCommitsTable.commitIndex eq 1L) and
                        (AgentCommitsTable.commitType eq CommitType.SnapshotLlmSettings.wireName)
                }
                .limit(1)
                .any()
            val (retainedPendingAtCut, retainedState) = checkNotNull(jdbc.readAgentStateRow(agentId, commitIndex) {
                effectivePending() to getString("state_type")?.let(CommitType::fromWireName)
            })
            fun hasRetained(types: Set<CommitType>): Boolean = AgentCommitsTable
                .select(AgentCommitsTable.id)
                .where {
                    (AgentCommitsTable.agentId eq sqlAgentId) and (AgentCommitsTable.commitIndex lessEq commitIndex) and
                        (AgentCommitsTable.commitType inList types.map { it.wireName })
                }.limit(1).any()
            val decision = revertExecutionDecision(
                resume, retainedState,
                retainedSettings = hasInitialSettings,
                hasReplayableHistory = resume && hasRetained(CommitType.StateHistoryCommitTypes.filterNot { it.isLifecycleDecision }.toSet()),
                hasPending = retainedPendingAtCut.isNotEmpty(),
            )
            val preRevertPending = latestPending()
            val suffixEvidence = if (retainedPendingAtCut.any { it is PendingSpawnTerminal || it is PendingSpawnTerminalAwait }) {
                readSuffixSpawnEvidence(commitIndex)
            } else RevertedPendingEvidence(emptySequence())

            val ledger = PostgresEventLedger(this, recipient = checkNotNull(activeAgentOwner(agentId)))
            val nextClock = RevertClock(locked.revertClock.value + 1L)

            // Read retained-prefix AskUser snapshot, settings, and continuation cursor before DELETE.
            val retainedSettings = if (hasInitialSettings) {
                AgentCommitsTable
                    .select(AgentCommitsTable.payload)
                    .where {
                        (AgentCommitsTable.agentId eq sqlAgentId) and
                            (AgentCommitsTable.commitIndex lessEq commitIndex) and
                            (AgentCommitsTable.commitType eq CommitType.SnapshotLlmSettings.wireName)
                    }
                    .orderBy(AgentCommitsTable.commitIndex to SortOrder.DESC, AgentCommitsTable.partIndex to SortOrder.DESC)
                    .limit(1)
                    .singleOrNull()
                    ?.let {
                        CommitType.SnapshotLlmSettings.decodePayloadJson(
                            it[AgentCommitsTable.payload],
                            OpenAiJsonCodec,
                        ) as? KodexAgentSettings
                    }
            } else {
                null
            }
            val hasRetainedPrivateContent = hasRetained(RevertPrivateContentCommitTypes)
            val minInvalidThrough = HistoryPosition(commitIndex, Int.MAX_VALUE)
            val nextPrivateInvalidThrough = retainedSettings?.let {
                if (hasRetainedPrivateContent && (it.privateInvalidThrough == null || it.privateInvalidThrough!! < minInvalidThrough)) {
                    minInvalidThrough
                } else {
                    it.privateInvalidThrough
                }
            }
            val nextPausedThrough = retainedSettings?.pausedThrough?.takeIf { it <= commitIndex }
            val updatedSettings = retainedSettings?.takeIf {
                nextPrivateInvalidThrough != it.privateInvalidThrough || nextPausedThrough != it.pausedThrough
            }?.copy(
                privateInvalidThrough = nextPrivateInvalidThrough,
                pausedThrough = nextPausedThrough,
            )
            val retainedAsks = latestAskUserEntriesAt(sqlAgentId, commitIndex)
            val kept = filterRetainedAsksOnRevert(retainedAsks) ?: retainedAsks
            val askSnapshot = if (kept !== retainedAsks) AskUserSnapshot(kept) else null
            val cursorRow = AgentCommitsTable.select(AgentCommitsTable.payload, AgentCommitsTable.commitType)
                .where {
                    (AgentCommitsTable.agentId eq sqlAgentId) and
                        (AgentCommitsTable.commitIndex lessEq commitIndex) and
                        (AgentCommitsTable.commitType inList listOf(CommitType.Continuation.wireName, CommitType.CompactionPoint.wireName))
                }
                .orderBy(AgentCommitsTable.commitIndex to SortOrder.DESC, AgentCommitsTable.partIndex to SortOrder.DESC)
                .limit(1).singleOrNull()
            val cursor = cursorRow?.let { row ->
                CommitType.fromWireName(row[AgentCommitsTable.commitType])
                    .decodePayloadJson(row[AgentCommitsTable.payload], OpenAiJsonCodec)
            }

            val commits = buildList<AgentCommit> {
                if (cursor is Continuation && cursor !is Continuation.Invalid) {
                    add(Continuation.Invalid("revert", (cursor as? Continuation.Acp)?.lastDispatchedCommitIndex?.coerceAtMost(commitIndex)))
                } else if (cursor is CompactionPoint && cursor.windowState?.acp != null) {
                    add(Continuation.Invalid("revert"))
                }
                askSnapshot?.let(::add)
                if (retainedPendingAtCut.isNotEmpty()) {
                    add(Snapshot.PendingTools(emptyList()))
                    val ids = retainedPendingAtCut.mapNotNullTo(mutableSetOf()) { record ->
                        suffixEvidence.terminalRef(record)?.let { DynamicEventId.Exited(it).encode() }
                    }
                    val exits = ledger.readOccurred(ids)
                    retainedPendingAtCut.mapNotNullTo(this) { record ->
                        suffixEvidence.settle(record) { ref ->
                            exits[DynamicEventId.Exited(ref).encode()]?.terminalExitDescription()
                        }
                    }
                }
                updatedSettings?.let(::add)
                decision?.let(::add)
                if (isEmpty() && commandId != null) add(IndexEvent.NoSteer.ProgressNote("History reverted.", systemNotice = true))
            }
            val sourceIds = if (commits.isEmpty()) emptyMap() else revertedControlSourceIds(commits, commandId, decision)
            if (sourceIds.isNotEmpty()) {
                val seen = HashSet<String>(sourceIds.size)
                for (sourceEventId in sourceIds.values) {
                    if (!seen.add(sourceEventId)) throw DuplicateSourceEventException(sourceEventId)
                }
                queryCommittedSourceEventIdInRange(sqlAgentId, 1L..commitIndex, seen)?.let {
                    throw DuplicateSourceEventException(it)
                }
            }
            val appendIndex = if (commits.isEmpty()) null else nextIndex(retainedHead)

            // Destructive changes begin only after retained-prefix source validation passes.
            val deleted = AgentCommitsTable.deleteWhere {
                (AgentCommitsTable.agentId eq sqlAgentId) and (AgentCommitsTable.commitIndex greater commitIndex)
            }
            AgentsTable.update({ AgentsTable.agentId eq sqlAgentId }) {
                it[AgentsTable.revertClock] = nextClock.value
            }

            // 4. Normalize retained AskUser snapshot on nextClock.
            val retainedAskWakeups = kept.mapNotNull { entry ->
                if (entry.isPending && entry.deliveryMode == AskUserDeliveryMode.SteerTurn) {
                    subagentAskWakeup(locked, entry.askId, nextClock, pgNow)
                } else {
                    null
                }
            }
            val rewound = locked.copy(revertClock = nextClock)
            var completion: PreparedCompletionEmission? = null
            val appended = if (appendIndex == null) null else {
                appendBatch(
                    sqlAgentId = sqlAgentId,
                    locked = rewound,
                    commitIndex = appendIndex,
                    commits = commits,
                    timestamp = pgNow,
                    result = Unit,
                    explicitSourceEventIds = sourceIds,
                    skipAwaitSync = true,
                ).also {
                    commits.selectEffectiveCompletion()?.let { selected ->
                        completion = resolveBatchCompletionInTx(rewound, appendIndex, selected)
                    }
                }
            }
            if (deleted != 0) {
                val previousCwd = queryAgentCwd(agentId)
                recomputeAgentExecution(agentId, locked.isRoot)
                if (queryAgentCwd(agentId) != previousCwd) {
                    hintCatalogAfterCommit(CatalogHintKeys.agentWorkspace(agentId))
                }
            }
            // Always emit history hint even when deleted == 0 && appended == null (revert_clock advanced).
            hintCatalogAfterCommit(CatalogHintKeys.agentHistory(agentId))

            // Single unified tail: Level 4 (COLLATE "C" ascending) -> Level 5 (agent_id ascending) -> Level 6 (COLLATE "C" ascending).
            val allOldAwaits = (preRevertPending + retainedPendingAtCut).filterIsInstance<PendingAwaitRecord>()
            val unlistenTargets = allOldAwaits.filterNot { it.hasImmediateOutcome }.flatMap { it.targets() }.toSet()
            val completedEventId = DynamicEventId.Completed(agentId).encode()
            val level4Keys = buildSet {
                addAll(unlistenTargets)
                add(completedEventId)
            }.sortedWith(CollateCComparator)
            var completionWakeups = emptyList<DirectWakeup>()
            val resolvedCompletion = completion
            val completionNow = if (resolvedCompletion != null) pgClockTimestamp() else null
            for (id in level4Keys) {
                if (id in unlistenTargets) ledger.unlisten(id, agentId)
                if (id == completedEventId) {
                    ledger.resetCompletion(agentId)
                    if (resolvedCompletion != null) {
                        completionWakeups = ledger.recordEmission(
                            resolvedCompletion.eventId,
                            resolvedCompletion.payload,
                            checkNotNull(completionNow),
                        ).orEmpty()
                    }
                }
            }
            flushOutboxAndJobs(
                agent = agentId,
                removedTargets = unlistenTargets,
                wakeups = retainedAskWakeups + completionWakeups,
                jobChanges = cancelTimeoutJobChanges(agentId, locked.revertClock, allOldAwaits),
            )
            val head = appended?.head ?: TimelineHead(nextClock, retainedHead)
            WriteOutcome(
                head, head, catalogChanged = !locked.isRoot || deleted != 0 || appended != null,
                changedTypes = if (deleted == 0) appended?.changedTypes else null,
                // The runtime retires the ACP bridge before publishing the new generation.
                publishHead = false,
            )
        }
    }

    private fun readSuffixSpawnEvidence(commitIndex: Long): RevertedPendingEvidence {
        val types = RevertedPendingEvidence.types.map { it.wireName }
        val rows = AgentCommitsTable
            .select(AgentCommitsTable.commitType, AgentCommitsTable.payload)
            .where {
                (AgentCommitsTable.agentId eq sqlAgentId) and
                    (AgentCommitsTable.commitIndex greater commitIndex) and
                    (AgentCommitsTable.commitType inList types)
            }
            .orderBy(AgentCommitsTable.commitIndex to SortOrder.ASC, AgentCommitsTable.partIndex to SortOrder.ASC)
        return RevertedPendingEvidence(rows.asSequence().map { row ->
            val type = CommitType.fromWireName(row[AgentCommitsTable.commitType])
            type.decodePayloadJson(row[AgentCommitsTable.payload], OpenAiJsonCodec)
        })
    }

    private fun PendingEvent.terminalExitDescription(): String? {
        val body = payload?.body as? DynamicEventBody.ScriptRunExited ?: return null
        return when (body.status) {
            StableScriptRunExitedEvent.Status.Exited -> "exited with code ${body.exitCode}"
            StableScriptRunExitedEvent.Status.Killed -> "killed"
            StableScriptRunExitedEvent.Status.Disconnected -> "disconnected (exit code unknown)"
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

private fun JdbcTransaction.readManualCompactionReceiptInTx(
    sqlAgentId: Int,
    commandId: String,
    forUpdate: Boolean = false,
): ManualCompactionReceipt? {
    val query = AgentCompactReceiptsTable.selectAll().where {
        (AgentCompactReceiptsTable.agentId eq sqlAgentId) and
            (AgentCompactReceiptsTable.commandId eq commandId)
    }
    val row = (if (forUpdate) query.forUpdate() else query).singleOrNull() ?: return null
    val outcome = when (val kind = row[AgentCompactReceiptsTable.outcomeKind]) {
        "compacted" -> ManualCompactionOutcome.Compacted(
            checkNotNull(row[AgentCompactReceiptsTable.checkpointIndex]),
        )
        "unchanged" -> ManualCompactionOutcome.Unchanged(
            checkNotNull(row[AgentCompactReceiptsTable.unchangedReason]),
        )
        else -> error("Unknown manual compaction outcome_kind: $kind")
    }
    return ManualCompactionReceipt(
        agentId = AgentId(row[AgentCompactReceiptsTable.agentId]),
        commandId = row[AgentCompactReceiptsTable.commandId],
        targetRevertClock = row[AgentCompactReceiptsTable.targetRevertClock],
        executedRevertClock = row[AgentCompactReceiptsTable.executedRevertClock],
        resumeIntent = ResumeIntent.fromWireName(row[AgentCompactReceiptsTable.resumeIntent]),
        outcome = outcome,
        executionFollowup = ManualCompactionFollowup.fromWireName(row[AgentCompactReceiptsTable.executionFollowup]),
        createdAt = row[AgentCompactReceiptsTable.createdAt].normalizeToPostgresMicros(),
    )
}

private fun JdbcTransaction.insertManualCompactionReceiptInTx(receipt: ManualCompactionReceipt) {
    AgentCompactReceiptsTable.insert {
        it[agentId] = receipt.agentId.value
        it[commandId] = receipt.commandId
        it[targetRevertClock] = receipt.targetRevertClock
        it[executedRevertClock] = receipt.executedRevertClock
        it[resumeIntent] = receipt.resumeIntent.wireName
        when (val outcome = receipt.outcome) {
            is ManualCompactionOutcome.Compacted -> {
                it[outcomeKind] = outcome.wireKind
                it[checkpointIndex] = outcome.checkpointIndex
                it[unchangedReason] = null
            }
            is ManualCompactionOutcome.Unchanged -> {
                it[outcomeKind] = outcome.wireKind
                it[checkpointIndex] = null
                it[unchangedReason] = outcome.reason
            }
        }
        it[executionFollowup] = receipt.executionFollowup.wireName
        it[createdAt] = receipt.createdAt
    }
}

private fun validateReplayThroughAndPendingFence(
    mainTrackIndex: MainTrackCommitIndex?,
    replayThrough: Long?,
    expectedPending: List<PendingRecord>?,
) {
    if (replayThrough != null) {
        val expectedMain = requireNotNull(mainTrackIndex) {
            "replayThrough requires a non-null mainTrackIndex."
        }
        require(replayThrough >= expectedMain) {
            "replayThrough ($replayThrough) must be >= mainTrackIndex ($expectedMain)."
        }
    }
    if (expectedPending != null) {
        requireNotNull(mainTrackIndex) {
            "expectedPending requires a non-null mainTrackIndex."
        }
        requireNotNull(replayThrough) {
            "expectedPending requires a non-null replayThrough."
        }
    }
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
        AgentsTable.select(AgentsTable.revertClock)
            .where { AgentsTable.agentId eq sqlAgentId }
            .single()[AgentsTable.revertClock],
    )

    override suspend fun currentHead(): TimelineHead = read { snapshot ?: readTimelineHeadFor(sqlAgentId) }
    override suspend fun latestIndex(): Long = read { snapshot?.headIndex ?: tailUnsafe(sqlAgentId) }
    override suspend fun revertClock(): Long = read { readRevertClock().value }

    override suspend fun currentMainTrackFrontier(): MainTrackFrontier = read {
        val mainTrackExpr = wrapAsExpression<Long>(
            AgentCommitsTable.select(CoalescedMaxCommitIndexExpr)
                .where { (AgentCommitsTable.agentId eq AgentsTable.agentId) and (AgentCommitsTable.commitType notInList NonMainTrackWireTypes) },
        )
        val row = AgentsTable.select(AgentsTable.revertClock, AgentsTable.turnClock, mainTrackExpr)
            .where { AgentsTable.agentId eq sqlAgentId }
            .single()
        MainTrackFrontier(RevertClock(row[AgentsTable.revertClock]), TurnClock(row[AgentsTable.turnClock]), row[mainTrackExpr] ?: 0L)
    }

    override suspend fun currentTurnStop(): TurnStopSnapshot = read {
        (connection.connection as Connection).prepareStatement(
            "SELECT turn_clock, turn_open FROM agents WHERE agent_id = ?",
        ).use { stmt ->
            stmt.setInt(1, sqlAgentId)
            stmt.executeQuery().use { rs ->
                check(rs.next())
                val turn = rs.getLong(1)
                val open = rs.getBoolean(2)
                TurnStopSnapshot(TurnClock(turn), TurnClock(if (open) (turn - 1L).coerceAtLeast(0L) else turn))
            }
        }
    }

    override suspend fun findSourceRow(sourceEventId: String, through: TimelineHead): IndexedAgentCommit? {
        val rows = read(through.revertClock) {
            AgentCommitsTable.selectAll().where {
                (AgentCommitsTable.agentId eq sqlAgentId) and
                    (AgentCommitsTable.sourceEventId eq sourceEventId) and
                    (AgentCommitsTable.commitIndex lessEq upperBound(through.headIndex))
            }.mapTo(ArrayDeque()) { row ->
                RawIndexedCommitRow(
                    index = row[AgentCommitsTable.commitIndex],
                    partIndex = row[AgentCommitsTable.partIndex],
                    wireType = row[AgentCommitsTable.commitType],
                    payloadJson = row[AgentCommitsTable.payload],
                    createdAt = row[AgentCommitsTable.createdAt],
                )
            }
        }
        return if (rows.isEmpty()) null else decodeIndexedRows(rows).single()
    }

    override suspend fun findCommittedSourceEventIds(
        sourceEventIds: Set<String>,
        expectedRevertClock: RevertClock?,
    ): Set<String> = read(expectedRevertClock) {
        queryCommittedSourceEventIds(sqlAgentId, sourceEventIds)
    }

    override suspend fun getManualCompactionReceipt(
        agentId: AgentId,
        commandId: String,
    ): ManualCompactionReceipt? {
        require(agentId == this.agentId) {
            "Requested receipt agentId (${agentId.value}) does not match storage agentId (${this.agentId.value})."
        }
        require(commandId.isNotBlank() && '\u0000' !in commandId) {
            "commandId must be non-blank without NUL."
        }
        return read { readManualCompactionReceiptInTx(sqlAgentId, commandId) }
    }

    override suspend fun findAbsorbedTerminalRefs(
        revertClock: RevertClock,
        upperBound: Long,
        candidateRefs: Set<ScriptRunRef>,
    ): Set<ScriptRunRef> {
        if (upperBound < 0L || candidateRefs.isEmpty()) return emptySet()
        val callerContext = currentCoroutineContext()
        return read(revertClock) {
            callerContext.ensureActive()
            val upper = upperBound(upperBound)
            if (upper <= 0L) return@read emptySet()
            val jdbc = connection.connection as Connection
            val refByValue = candidateRefs.associateBy { it.value }
            val absorbed = HashSet<ScriptRunRef>()
            val remaining = candidateRefs.toMutableSet()

            fun queryMatchedRefs(sql: String, bind: (PreparedStatement, java.sql.Array) -> Unit) {
                val arr = jdbc.createArrayOf("text", remaining.map { it.value }.toTypedArray())
                try {
                    jdbc.prepareStatement(sql).use { stmt ->
                        bind(stmt, arr)
                        stmt.executeQuery().use { rs ->
                            while (rs.next()) {
                                val ref = rs.getString(1)?.let(refByValue::get) ?: continue
                                if (remaining.remove(ref)) absorbed += ref
                            }
                        }
                    }
                } finally {
                    arr.free()
                }
            }

            // 1. Direct prior TerminalExited work events (small table slice).
            queryMatchedRefs(
                """
                SELECT DISTINCT c.payload->>'terminal_id'
                FROM agent_commits c
                WHERE c.agent_id = ?
                  AND c.commit_index BETWEEN 1 AND ?
                  AND c.commit_type = ?
                  AND c.payload->>'type' = ?
                  AND c.payload->>'terminal_id' = ANY(?::text[])
                """.trimIndent(),
            ) { stmt, arr ->
                stmt.setInt(1, sqlAgentId)
                stmt.setLong(2, upper)
                stmt.setString(3, CommitType.WorkEvent.wireName)
                stmt.setString(4, TerminalExitedLeafType)
                stmt.setArray(5, arr)
            }
            if (remaining.isEmpty()) return@read absorbed
            callerContext.ensureActive()

            // 2. Completed SpawnTerminal outputs that either terminated or disabled exit notices.
            queryMatchedRefs(
                """
                SELECT DISTINCT c.payload->'result'->'value'->>'terminal_id'
                FROM agent_commits c
                WHERE c.agent_id = ?
                  AND c.commit_index BETWEEN 1 AND ?
                  AND c.commit_type = ?
                  AND c.payload->>'type' = ?
                  AND c.payload->'result'->>'type' = 'output'
                  AND c.payload->'result'->'value'->>'terminal_id' = ANY(?::text[])
                  AND (
                      COALESCE(c.payload->'result'->'value'->>'status', '') <> 'running'
                      OR (c.payload->'arguments'->'notify_on_exit') = 'false'::jsonb
                  )
                """.trimIndent(),
            ) { stmt, arr ->
                stmt.setInt(1, sqlAgentId)
                stmt.setLong(2, upper)
                stmt.setString(3, CommitType.WorkCompletedTool.wireName)
                stmt.setString(4, SpawnTerminalLeafType)
                stmt.setArray(5, arr)
            }
            if (remaining.isEmpty()) return@read absorbed
            callerContext.ensureActive()

            // 3. PendingSpawnTerminalAwait snapshots for remaining refs, to match later notify_on_exit=false failures.
            val earliestAwaitByKey = HashMap<Triple<ScriptRunRef, String, String?>, HistoryPosition>()
            val remainingArray = jdbc.createArrayOf("text", remaining.map { it.value }.toTypedArray())
            try {
                jdbc.prepareStatement(
                    """
                    SELECT c.commit_index,
                           c.part_index,
                           elem->>'terminal_id' AS terminal_id,
                           elem->>'call_id' AS call_id,
                           elem->>'item_id' AS item_id
                    FROM agent_commits c
                    CROSS JOIN LATERAL jsonb_array_elements(c.payload->'items') AS elem
                    WHERE c.agent_id = ?
                      AND c.commit_type = ?
                      AND c.commit_index BETWEEN 1 AND ?
                      AND elem->>'type' = ?
                      AND elem->>'terminal_id' = ANY(?::text[])
                    """.trimIndent(),
                ).use { stmt ->
                    stmt.setInt(1, sqlAgentId)
                    stmt.setString(2, CommitType.SnapshotPendingTools.wireName)
                    stmt.setLong(3, upper)
                    stmt.setString(4, PendingSpawnTerminalAwaitLeafType)
                    stmt.setArray(5, remainingArray)
                    stmt.executeQuery().use { rs ->
                        while (rs.next()) {
                            val ref = rs.getString("terminal_id")?.let(refByValue::get) ?: continue
                            val callId = rs.getString("call_id") ?: continue
                            val itemId = rs.getString("item_id")
                            val pos = HistoryPosition(rs.getLong("commit_index"), rs.getInt("part_index"))
                            val key = Triple(ref, callId, itemId)
                            val prev = earliestAwaitByKey[key]
                            if (prev == null || pos < prev) {
                                earliestAwaitByKey[key] = pos
                            }
                        }
                    }
                }
            } finally {
                remainingArray.free()
            }
            if (earliestAwaitByKey.isEmpty()) return@read absorbed
            callerContext.ensureActive()

            // 4. Match later SpawnTerminal failures with notify_on_exit=false on exact (callId, itemId).
            val minAwaitIndex = earliestAwaitByKey.values.minOf { it.commitIndex }
            val candidateCallIds = earliestAwaitByKey.keys.mapTo(HashSet()) { it.second }.toTypedArray()
            val awaitsByCall = earliestAwaitByKey.entries.groupBy { it.key.second to it.key.third }
            val callIdArray = jdbc.createArrayOf("text", candidateCallIds)
            try {
                jdbc.prepareStatement(
                    """
                    SELECT c.commit_index,
                           c.part_index,
                           c.payload->>'call_id' AS call_id,
                           c.payload->>'item_id' AS item_id
                    FROM agent_commits c
                    WHERE c.agent_id = ?
                      AND c.commit_type = ?
                      AND c.commit_index BETWEEN ? AND ?
                      AND c.payload->>'type' = ?
                      AND c.payload->'result'->>'type' = 'failure'
                      AND (c.payload->'arguments'->'notify_on_exit') = 'false'::jsonb
                      AND c.payload->>'call_id' = ANY(?::text[])
                    """.trimIndent(),
                ).use { stmt ->
                    stmt.setInt(1, sqlAgentId)
                    stmt.setString(2, CommitType.WorkCompletedTool.wireName)
                    stmt.setLong(3, minAwaitIndex)
                    stmt.setLong(4, upper)
                    stmt.setString(5, SpawnTerminalLeafType)
                    stmt.setArray(6, callIdArray)
                    stmt.executeQuery().use { rs ->
                        while (rs.next()) {
                            val callId = rs.getString("call_id") ?: continue
                            val itemId = rs.getString("item_id")
                            val failPos = HistoryPosition(rs.getLong("commit_index"), rs.getInt("part_index"))
                            for ((key, snapPos) in awaitsByCall[callId to itemId].orEmpty()) {
                                if (snapPos < failPos && remaining.remove(key.first)) {
                                    absorbed += key.first
                                    if (remaining.isEmpty()) return@read absorbed
                                }
                            }
                        }
                    }
                }
            } finally {
                callIdArray.free()
            }
            absorbed
        }
    }

    private fun upperBound(index: Long): Long = snapshot?.let { minOf(index, it.headIndex) } ?: index

    private fun clampSpan(span: PositionSpan): PositionSpan? {
        val head = snapshot?.headIndex ?: return span
        if (head <= 0L || span.firstInclusive.commitIndex > head) return null
        val last = if (span.lastInclusive.commitIndex > head) {
            HistoryPosition(head, Int.MAX_VALUE)
        } else {
            span.lastInclusive
        }
        return if (span.firstInclusive <= last) PositionSpan(span.firstInclusive, last) else null
    }

    override suspend fun countCommitsIn(
        range: LongRange,
        types: Set<CommitType>,
        expectedRevertClock: RevertClock?,
    ): Int = read(expectedRevertClock) {
        if (range.isEmpty() || types.isEmpty()) return@read 0
        require(range.first >= 0) { "Index lower bound ${range.first} must be non-negative." }
        AgentCommitsTable.select(CountCommitIndexExpr)
            .where { commitFilter(sqlAgentId, range.first..upperBound(range.last), types) }
            .single()[CountCommitIndexExpr].toInt()
    }

    override suspend fun getFirstCommitsIn(
        range: LongRange,
        types: Set<CommitType>,
        limit: Int,
        expectedRevertClock: RevertClock?,
    ): List<IndexedAgentCommit> =
        decodeIndexedRows(readCommitGroups(range, types, limit, expectedRevertClock, SortOrder.ASC).second)

    override suspend fun getLastCommitsIn(
        range: LongRange,
        types: Set<CommitType>,
        limit: Int,
        expectedRevertClock: RevertClock?,
    ): List<IndexedAgentCommit> =
        decodeIndexedRows(readCommitGroups(range, types, limit, expectedRevertClock, SortOrder.DESC).second)

    override suspend fun readLastCommitIndexAt(
        head: TimelineHead,
        types: Set<CommitType>,
    ): Long? = read(head.revertClock) {
        val upper = upperBound(head.headIndex)
        if (upper <= 0L || types.isEmpty()) return@read null
        val sql = """
            SELECT m.commit_index
            FROM unnest(?::text[]) AS t(commit_type)
            CROSS JOIN LATERAL (
                SELECT a.commit_index
                FROM agent_commits a
                WHERE a.agent_id = ?
                  AND a.commit_type = t.commit_type
                  AND a.commit_index BETWEEN 1 AND ?
                ORDER BY a.commit_index DESC
                LIMIT 1
            ) m
            ORDER BY m.commit_index DESC
            LIMIT 1
        """.trimIndent()
        val jdbc = connection.connection as Connection
        val typeArray = jdbc.createArrayOf("text", types.map { it.wireName }.toTypedArray())
        try {
            jdbc.prepareStatement(sql).use { stmt ->
                stmt.setArray(1, typeArray)
                stmt.setInt(2, sqlAgentId)
                stmt.setLong(3, upper)
                stmt.executeQuery().use { rs ->
                    if (!rs.next()) return@read null
                    val commitIndex = rs.getLong(1)
                    check(!rs.wasNull()) { "Last commit index query returned NULL commit_index." }
                    commitIndex
                }
            }
        } finally {
            typeArray.free()
        }
    }

    override suspend fun readCommitParts(
        through: TimelineHead,
        types: Set<CommitType>,
        afterExclusive: HistoryPosition?,
        throughPartIndex: Int,
        limit: Int,
        direction: CommitGroupPageDirection,
    ): List<IndexedAgentCommit> {
        val newest = direction == CommitGroupPageDirection.Last
        val rows = read(through.revertClock) {
            require(throughPartIndex >= 0 && limit >= 0)
            val upper = upperBound(through.headIndex)
            if (upper == 0L || types.isEmpty() || limit == 0) return@read ArrayDeque<RawIndexedCommitRow>()
            val last = HistoryPosition(upper, if (upper == through.headIndex) throughPartIndex else Int.MAX_VALUE)
            if (afterExclusive != null && afterExclusive >= last) return@read ArrayDeque<RawIndexedCommitRow>()
            val order = if (newest) "DESC" else "ASC"
            val sql = """
                SELECT commit_index, part_index, commit_type, payload, created_at
                FROM agent_commits
                WHERE agent_id = ?
                  AND (commit_index, part_index) > (?, ?)
                  AND (commit_index, part_index) <= (?, ?)
                  AND commit_type IN (${types.joinToString { "?" }})
                ORDER BY commit_index $order, part_index $order
                LIMIT ?
            """.trimIndent()
            val jdbc = connection.connection as Connection
            jdbc.prepareStatement(sql).use { stmt ->
                stmt.setInt(1, sqlAgentId)
                stmt.setLong(2, afterExclusive?.commitIndex ?: 0L)
                stmt.setInt(3, afterExclusive?.partIndex ?: 0)
                stmt.setLong(4, last.commitIndex)
                stmt.setInt(5, last.partIndex)
                var parameter = 6
                for (type in types) stmt.setString(parameter++, type.wireName)
                stmt.setInt(parameter, limit)
                stmt.executeQuery().use { rs -> rs.rawIndexedCommitRows() }
            }
        }
        val decoded = decodeIndexedRows(rows)
        return if (newest) decoded.asReversed() else decoded
    }

    override suspend fun readDispatchFactPage(
        through: TimelineHead,
        kinds: Set<DispatchFactKind>,
        afterExclusive: HistoryPosition?,
        throughPartIndex: Int,
        limit: Int,
        direction: CommitGroupPageDirection,
    ): DispatchFactPage {
        require(throughPartIndex >= 0) { "throughPartIndex must be non-negative: $throughPartIndex." }
        require(limit >= 0) { "Limit $limit must be non-negative." }
        val callerContext = currentCoroutineContext()
        val raw = read(through.revertClock) {
            callerContext.ensureActive()
            val last = clampDispatchReadUpperBound(
                through = through,
                actualHeadIndex = upperBound(through.headIndex),
                afterExclusive = afterExclusive,
                throughPartIndex = throughPartIndex,
            )
            if (kinds.isEmpty() || last == null) {
                return@read RawDispatchFactPage(ArrayDeque(), hasMore = false)
            }
            queryDispatchFactPage(
                jdbc = connection.connection as Connection,
                sqlAgentId = sqlAgentId,
                kinds = kinds,
                afterExclusive = afterExclusive,
                last = last,
                limit = limit,
                direction = direction,
            )
        }
        return decodeDispatchFactPage(raw, inSnapshot = snapshot != null)
    }

    private fun latestAskEntrySql(whereClause: String, orderByClause: String): String = """
        SELECT ask.entry::text
        FROM (
            SELECT c.payload
            FROM agent_commits c
            WHERE c.agent_id = ?
              AND c.commit_type = ?
              AND c.commit_index <= ?
            ORDER BY c.commit_index DESC, c.part_index DESC
            LIMIT 1
        ) latest
        CROSS JOIN LATERAL jsonb_array_elements(latest.payload->'entries') WITH ORDINALITY AS ask(entry, entry_ord)
        WHERE $whereClause
        ORDER BY $orderByClause
        LIMIT 1
    """.trimIndent()

    private fun decodeAskEntry(entryJson: String?): AskUserEntry? =
        entryJson?.let { OpenAiJsonCodec.decodeFromString(AskUserEntry.serializer(), it) }

    override suspend fun readAskUserAt(
        askId: AskId,
        head: TimelineHead,
    ): AskUserEntry? = decodeAskEntry(
        read(head.revertClock) {
            val upper = upperBound(head.headIndex)
            if (upper <= 0L) return@read null
            val jdbc = connection.connection as Connection
            jdbc.prepareStatement(
                latestAskEntrySql(
                    whereClause = "(ask.entry->>'ask_id')::bigint = ?",
                    orderByClause = "ask.entry_ord ASC",
                ),
            ).use { stmt ->
                stmt.setInt(1, sqlAgentId)
                stmt.setString(2, CommitType.SnapshotAskUser.wireName)
                stmt.setLong(3, upper)
                stmt.setLong(4, askId.value)
                stmt.executeQuery().use { rs ->
                    if (rs.next()) rs.getString(1) else null
                }
            }
        },
    )

    override suspend fun readEarliestPendingAskUserAt(
        head: TimelineHead,
    ): AskUserEntry? = decodeAskEntry(
        read(head.revertClock) {
            val upper = upperBound(head.headIndex)
            if (upper <= 0L) return@read null
            val jdbc = connection.connection as Connection
            jdbc.prepareStatement(
                latestAskEntrySql(
                    whereClause = pendingAskEntryPredicateSql("ask.entry"),
                    orderByClause = "(ask.entry->>'ask_id')::bigint ASC, ask.entry_ord ASC",
                ),
            ).use { stmt ->
                stmt.setInt(1, sqlAgentId)
                stmt.setString(2, CommitType.SnapshotAskUser.wireName)
                stmt.setLong(3, upper)
                stmt.executeQuery().use { rs ->
                    if (rs.next()) rs.getString(1) else null
                }
            }
        },
    )

    override suspend fun hasPendingAskUserAt(
        head: TimelineHead,
    ): Boolean = read(head.revertClock) {
        val upper = upperBound(head.headIndex)
        if (upper <= 0L) return@read false
        val jdbc = connection.connection as Connection
        jdbc.prepareStatement("SELECT ${pendingAskSql("?", "?")}").use { stmt ->
            stmt.setInt(1, sqlAgentId)
            stmt.setLong(2, upper)
            stmt.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
        }
    }

    override suspend fun readLatestCommitTimestampAt(
        head: TimelineHead,
    ): Instant? = read(head.revertClock) {
        val upper = upperBound(head.headIndex)
        if (upper <= 0L) return@read null
        val jdbc = connection.connection as Connection
        jdbc.prepareStatement(
            """
            SELECT c.created_at
            FROM agent_commits c
            WHERE c.agent_id = ?
              AND c.commit_index <= ?
            ORDER BY c.commit_index DESC, c.part_index DESC
            LIMIT 1
            """.trimIndent(),
        ).use { stmt ->
            stmt.setInt(1, sqlAgentId)
            stmt.setLong(2, upper)
            stmt.executeQuery().use { rs ->
                if (rs.next()) {
                    rs.getObject(1, OffsetDateTime::class.java).toInstant().toKotlinInstant()
                } else {
                    null
                }
            }
        }
    }

    override suspend fun readCommitGroupPage(
        range: LongRange,
        types: Set<CommitType>,
        limit: Int,
        direction: CommitGroupPageDirection,
        expectedRevertClock: RevertClock?,
    ): CommitGroupPage {
        require(limit >= 0) { "Limit $limit must be non-negative." }
        val (hasMore, rawRows) = read(expectedRevertClock) {
            val rows = ArrayDeque<RawIndexedCommitRow>()
            if (range.isEmpty() || types.isEmpty()) return@read false to rows
            require(range.first >= 0) { "Index lower bound ${range.first} must be non-negative." }
            val upper = upperBound(range.last)
            if (range.first > upper) return@read false to rows
            val jdbc = connection.connection as Connection
            val order = when (direction) {
                CommitGroupPageDirection.First -> "ASC"
                CommitGroupPageDirection.Last -> "DESC"
            }
            val wireTypes = types.map { it.wireName }
            val singleType = wireTypes.singleOrNull()
            val wireTypeArray = if (singleType == null) wireTypes.toTypedArray() else null
            val typePredicate = if (singleType != null) "commit_type = ?" else "commit_type = ANY(?::text[])"
            val qualifiedTypePredicate = if (singleType != null) "c.commit_type = ?" else "c.commit_type = ANY(?::text[])"
            val sql = """
                WITH probed AS MATERIALIZED (
                    SELECT DISTINCT commit_index
                    FROM agent_commits
                    WHERE agent_id = ?
                      AND commit_index BETWEEN ? AND ?
                      AND $typePredicate
                    ORDER BY commit_index $order
                    LIMIT ?
                ),
                visible AS (
                    SELECT commit_index
                    FROM probed
                    ORDER BY commit_index $order
                    LIMIT ?
                )
                SELECT (SELECT COUNT(*) > ? FROM probed) AS has_more,
                       c.commit_index,
                       c.part_index,
                       c.commit_type,
                       c.payload,
                       c.created_at
                FROM (SELECT 1) AS anchor
                LEFT JOIN (
                    SELECT c.commit_index, c.part_index, c.commit_type, c.payload, c.created_at
                    FROM agent_commits c
                    JOIN visible v ON v.commit_index = c.commit_index
                    WHERE c.agent_id = ?
                      AND $qualifiedTypePredicate
                ) c ON TRUE
                ORDER BY c.commit_index ASC, c.part_index ASC
            """.trimIndent()
            jdbc.prepareStatement(sql).use { stmt ->
                var idx = 1
                stmt.setInt(idx++, sqlAgentId)
                stmt.setLong(idx++, range.first)
                stmt.setLong(idx++, upper)
                if (singleType != null) {
                    stmt.setString(idx++, singleType)
                } else {
                    stmt.setObject(idx++, wireTypeArray)
                }
                stmt.setLong(idx++, limit.toLong() + 1L)
                stmt.setLong(idx++, limit.toLong())
                stmt.setLong(idx++, limit.toLong())
                stmt.setInt(idx++, sqlAgentId)
                if (singleType != null) {
                    stmt.setString(idx, singleType)
                } else {
                    stmt.setObject(idx, wireTypeArray)
                }
                stmt.executeQuery().use { rs ->
                    var hasMoreFlag = false
                    while (rs.next()) {
                        hasMoreFlag = rs.getBoolean("has_more")
                        val commitIndex = rs.getLong("commit_index")
                        if (!rs.wasNull()) {
                            rows.addLast(rs.rawIndexedCommitRow(commitIndex))
                        }
                    }
                    hasMoreFlag to rows
                }
            }
        }
        val groups = decodeIndexedRows(rawRows).groupBy { it.commitIndex }.values.toList()
        return CommitGroupPage(groups, hasMore)
    }

    override suspend fun readChildEventPage(
        span: PositionSpan,
        childId: AgentId,
        event: ChildKind,
        expectedRevertClock: RevertClock,
    ): ChildEventPage {
        val callerContext = currentCoroutineContext()
        val (rawRow, resumeCursor) = read(expectedRevertClock) {
            callerContext.ensureActive()
            val bounded = clampSpan(span) ?: return@read null to null
            val (coarseType, leafType) = when (event) {
                ChildKind.Creation -> IndexEventNoSteerWireType to SubagentCreatedLeafType
                ChildKind.Completion -> IndexEventSteerWireType to SubagentCompletedLeafType
            }
            val budget = HistoryPaging.MaxSize.toLong()
            val jdbc = connection.connection as Connection
            val probeSql = """
                WITH probed AS MATERIALIZED (
                    SELECT DISTINCT commit_index
                    FROM agent_commits
                    WHERE agent_id = ?
                      AND commit_index BETWEEN ? AND ?
                      AND commit_type = ?
                    ORDER BY commit_index DESC
                    LIMIT ?
                ),
                visible AS (
                    SELECT commit_index
                    FROM probed
                    ORDER BY commit_index DESC
                    LIMIT ?
                )
                SELECT CASE WHEN (SELECT COUNT(*) FROM probed) > ? THEN (SELECT MIN(commit_index) FROM visible) ELSE NULL END AS resume_cursor,
                       c.commit_index,
                       c.part_index,
                       (c.payload->'child_agent_id')::text AS child_agent_id_json
                FROM (SELECT 1) AS anchor
                LEFT JOIN (
                    SELECT c.commit_index, c.part_index, c.payload
                    FROM agent_commits c
                    JOIN visible v ON v.commit_index = c.commit_index
                    WHERE c.agent_id = ?
                      AND (c.commit_index, c.part_index) >= (?, ?)
                      AND (c.commit_index, c.part_index) <= (?, ?)
                      AND c.commit_type = ?
                      AND c.payload->>'type' = ?
                ) c ON TRUE
                ORDER BY c.commit_index DESC, c.part_index DESC
            """.trimIndent()
            var resume: Long? = null
            var matchedKey: Row? = null
            jdbc.prepareStatement(probeSql).use { stmt ->
                var idx = 1
                stmt.setInt(idx++, sqlAgentId)
                stmt.setLong(idx++, bounded.firstInclusive.commitIndex)
                stmt.setLong(idx++, bounded.lastInclusive.commitIndex)
                stmt.setString(idx++, coarseType)
                stmt.setLong(idx++, budget + 1L)
                stmt.setLong(idx++, budget)
                stmt.setLong(idx++, budget)
                stmt.setInt(idx++, sqlAgentId)
                stmt.setLong(idx++, bounded.firstInclusive.commitIndex)
                stmt.setInt(idx++, bounded.firstInclusive.partIndex)
                stmt.setLong(idx++, bounded.lastInclusive.commitIndex)
                stmt.setInt(idx++, bounded.lastInclusive.partIndex)
                stmt.setString(idx++, coarseType)
                stmt.setString(idx, leafType)
                stmt.executeQuery().use { rs ->
                    var seenBoundary = false
                    while (rs.next()) {
                        if (!seenBoundary) {
                            val rawResume = rs.getLong("resume_cursor")
                            if (!rs.wasNull()) resume = rawResume
                            seenBoundary = true
                        }
                        val commitIndex = rs.getLong("commit_index")
                        if (rs.wasNull()) continue
                        val partIndex = rs.getInt("part_index")
                        check(!rs.wasNull()) { "Child event candidate at commit $commitIndex is missing part_index." }
                        val childIdJson = rs.getString("child_agent_id_json")
                            ?: error("Child event candidate at ($commitIndex, $partIndex) is missing child_agent_id.")
                        if (OpenAiJsonCodec.decodeFromString(AgentId.serializer(), childIdJson) == childId) {
                            matchedKey = Row(commitIndex, partIndex)
                            break
                        }
                    }
                }
            }
            val key = matchedKey ?: return@read null to resume
            callerContext.ensureActive()
            val rowSql = """
                SELECT c.commit_index, c.part_index, c.commit_type, c.payload, c.created_at
                FROM agent_commits c
                WHERE c.agent_id = ?
                  AND c.commit_index = ?
                  AND c.part_index = ?
            """.trimIndent()
            val row = jdbc.prepareStatement(rowSql).use { stmt ->
                stmt.setInt(1, sqlAgentId)
                stmt.setLong(2, key.commitIndex)
                stmt.setInt(3, key.partIndex)
                stmt.executeQuery().use { rs ->
                    check(rs.next()) { "Matched child event row missing at (${key.commitIndex}, ${key.partIndex})." }
                    rs.rawIndexedCommitRow()
                }
            }
            row to resume
        }
        val row = rawRow?.let { hit ->
            decodeIndexedRows(ArrayDeque<RawIndexedCommitRow>(1).apply { addLast(hit) }).single()
        }
        return ChildEventPage(row, resumeCursor)
    }

    override suspend fun getFirstHistoryCommitsIn(
        range: LongRange,
        scope: HistoryProjectionScope,
        limit: Int,
        expectedRevertClock: RevertClock?,
    ): List<IndexedAgentCommit> = readHistoryCommitGroups(range, scope, limit, expectedRevertClock, SortOrder.ASC)

    override suspend fun getLastHistoryCommitsIn(
        range: LongRange,
        scope: HistoryProjectionScope,
        limit: Int,
        expectedRevertClock: RevertClock?,
    ): List<IndexedAgentCommit> = readHistoryCommitGroups(range, scope, limit, expectedRevertClock, SortOrder.DESC)

    override suspend fun getFirstHistoryCommitsIn(
        span: PositionSpan,
        scope: HistoryProjectionScope,
        limit: Int,
        expectedRevertClock: RevertClock?,
    ): List<IndexedAgentCommit> = decodeIndexedRows(
        readHistoryCommitGroups(span, scope, limit, expectedRevertClock, SortOrder.ASC),
    )

    override suspend fun getLastHistoryCommitsIn(
        span: PositionSpan,
        scope: HistoryProjectionScope,
        limit: Int,
        expectedRevertClock: RevertClock?,
    ): List<IndexedAgentCommit> = decodeIndexedRows(
        readHistoryCommitGroups(span, scope, limit, expectedRevertClock, SortOrder.DESC),
    )

    override suspend fun readHistoryDisplay(
        span: PositionSpan,
        scope: HistoryProjectionScope,
        limit: Int,
        direction: CommitGroupPageDirection,
        expectedRevertClock: RevertClock,
    ): List<HistoryDisplayRow> = decodeHistoryDisplayRows(
        readHistoryCommitGroups(
            span, scope, limit, expectedRevertClock, direction.groupOrder(), payloadSql = historyDisplayPayloadSql("c"),
        ),
    )

    override suspend fun readHistoryIndexDisplay(
        range: Span,
        limit: Int,
        direction: CommitGroupPageDirection,
        expectedRevertClock: RevertClock,
    ): HistoryIndexDisplayPage {
        require(limit >= 0) { "Limit $limit must be non-negative." }
        if (limit == 0) {
            val page = readCommitGroupPage(
                range.toLongRange(),
                CommitType.IndexCommitTypes,
                0,
                direction,
                expectedRevertClock,
            )
            return HistoryIndexDisplayPage(emptyList(), page.hasMore)
        }
        val (hasMore, rows) = readCommitGroups(
            range.toLongRange(),
            CommitType.IndexCommitTypes,
            limit,
            expectedRevertClock,
            direction.groupOrder(),
            indexDisplay = true,
        )
        return HistoryIndexDisplayPage(decodeHistoryDisplayRows(rows), hasMore)
    }

    override suspend fun firstIndexLocation(
        span: PositionSpan,
        deepest: HistoryIndexLocation.Level,
        expectedRevertClock: RevertClock,
    ): HistoryIndexLocation? {
        val callerContext = currentCoroutineContext()
        return read(expectedRevertClock) {
            callerContext.ensureActive()
            val bounded = clampSpan(span) ?: return@read null
            val whereScope = when (deepest) {
                HistoryIndexLocation.Level.Subagent -> null
                HistoryIndexLocation.Level.ProgressNote -> HistoryProjectionScope.HistoryBoundaries
                HistoryIndexLocation.Level.Anchor -> HistoryProjectionScope.OuterAnchors
            }
            val boundariesPredicate = HistoryProjectionScope.HistoryBoundaries.sqlPredicate("c")
            val progressNotePredicate = HistoryProjectionScope.ProgressNotes.sqlPredicate("c")
            val wherePredicate = whereScope?.sqlPredicate("c") ?: "c.commit_type = ANY(?::text[])"
            val sql = """
                SELECT c.commit_index,
                       c.part_index,
                       CASE
                           WHEN NOT ($boundariesPredicate) THEN '${HistoryIndexLocation.Level.Subagent.name}'
                           WHEN ($progressNotePredicate) THEN '${HistoryIndexLocation.Level.ProgressNote.name}'
                           ELSE '${HistoryIndexLocation.Level.Anchor.name}'
                       END AS location_level
                FROM agent_commits c
                WHERE c.agent_id = ?
                  AND (c.commit_index, c.part_index) >= (?, ?)
                  AND (c.commit_index, c.part_index) <= (?, ?)
                  AND $wherePredicate
                ORDER BY c.commit_index ASC, c.part_index ASC
                LIMIT 1
            """.trimIndent()
            val jdbc = connection.connection as Connection
            jdbc.prepareStatement(sql).use { stmt ->
                var idx = 1
                idx = HistoryProjectionScope.HistoryBoundaries.bindPredicate(stmt, idx)
                idx = HistoryProjectionScope.ProgressNotes.bindPredicate(stmt, idx)
                stmt.setInt(idx++, sqlAgentId)
                stmt.setLong(idx++, bounded.firstInclusive.commitIndex)
                stmt.setInt(idx++, bounded.firstInclusive.partIndex)
                stmt.setLong(idx++, bounded.lastInclusive.commitIndex)
                stmt.setInt(idx++, bounded.lastInclusive.partIndex)
                if (whereScope != null) {
                    whereScope.bindPredicate(stmt, idx)
                } else {
                    stmt.setObject(idx, IndexWireTypes)
                }
                stmt.executeQuery().use { rs ->
                    if (!rs.next()) return@read null
                    val commitIndex = rs.getLong("commit_index")
                    check(!rs.wasNull()) { "Index location query returned NULL commit_index." }
                    val partIndex = rs.getInt("part_index")
                    check(!rs.wasNull()) { "Index location query at commit $commitIndex returned NULL part_index." }
                    val levelName = rs.getString("location_level")
                        ?: error("Index location query at ($commitIndex, $partIndex) returned NULL location_level.")
                    val level = when (levelName) {
                        HistoryIndexLocation.Level.Anchor.name -> HistoryIndexLocation.Level.Anchor
                        HistoryIndexLocation.Level.ProgressNote.name -> HistoryIndexLocation.Level.ProgressNote
                        HistoryIndexLocation.Level.Subagent.name -> HistoryIndexLocation.Level.Subagent
                        else -> error("Unknown history index location level '$levelName' at ($commitIndex, $partIndex).")
                    }
                    HistoryIndexLocation(Row(commitIndex, partIndex), level)
                }
            }
        }
    }

    private suspend fun readHistoryCommitGroups(
        range: LongRange,
        scope: HistoryProjectionScope,
        limit: Int,
        expectedRevertClock: RevertClock?,
        groupOrder: SortOrder,
    ): List<IndexedAgentCommit> {
        require(limit >= 0) { "Limit $limit must be non-negative." }
        if (limit == 0 || range.isEmpty()) {
            return read(expectedRevertClock) { emptyList() }
        }
        require(range.first >= 0) { "Index lower bound ${range.first} must be non-negative." }
        if (range.last == 0L) {
            return read(expectedRevertClock) { emptyList() }
        }
        return decodeIndexedRows(
            readHistoryCommitGroups(
                PositionSpan.ofCommits(range.first.coerceAtLeast(1L), range.last),
                scope, limit, expectedRevertClock, groupOrder,
            ),
        )
    }

    /** @param expectedRevertClock null skips the generation check for unguarded raw reads. */
    private suspend fun readHistoryCommitGroups(
        span: PositionSpan,
        scope: HistoryProjectionScope,
        limit: Int,
        expectedRevertClock: RevertClock?,
        groupOrder: SortOrder,
        payloadSql: String = "c.payload",
    ): ArrayDeque<RawIndexedCommitRow> {
        require(limit >= 0) { "Limit $limit must be non-negative." }
        return read(expectedRevertClock) {
            if (limit == 0) return@read ArrayDeque()
            val bounded = clampSpan(span) ?: return@read ArrayDeque()
            val jdbc = connection.connection as Connection
            val sql = if (limit == Int.MAX_VALUE) {
                """
                SELECT c.commit_index, c.part_index, c.commit_type, $payloadSql AS payload, c.created_at
                FROM agent_commits c
                WHERE c.agent_id = ?
                  AND (c.commit_index, c.part_index) >= (?, ?)
                  AND (c.commit_index, c.part_index) <= (?, ?)
                  AND ${scope.sqlPredicate("c")}
                ORDER BY c.commit_index ASC, c.part_index ASC
                """.trimIndent()
            } else {
                val direction = if (groupOrder == SortOrder.DESC) "DESC" else "ASC"
                """
                SELECT c.commit_index, c.part_index, c.commit_type, $payloadSql AS payload, c.created_at
                FROM agent_commits c
                WHERE c.agent_id = ?
                  AND (c.commit_index, c.part_index) >= (?, ?)
                  AND (c.commit_index, c.part_index) <= (?, ?)
                  AND ${scope.sqlPredicate("c")}
                  AND c.commit_index IN (
                      SELECT DISTINCT g.commit_index
                      FROM agent_commits g
                      WHERE g.agent_id = ?
                        AND (g.commit_index, g.part_index) >= (?, ?)
                        AND (g.commit_index, g.part_index) <= (?, ?)
                        AND ${scope.sqlPredicate("g")}
                      ORDER BY g.commit_index $direction
                      LIMIT ?
                  )
                ORDER BY c.commit_index ASC, c.part_index ASC
                """.trimIndent()
            }
            jdbc.prepareStatement(sql).use { stmt ->
                var idx = 1
                stmt.setInt(idx++, sqlAgentId)
                stmt.setLong(idx++, bounded.firstInclusive.commitIndex)
                stmt.setInt(idx++, bounded.firstInclusive.partIndex)
                stmt.setLong(idx++, bounded.lastInclusive.commitIndex)
                stmt.setInt(idx++, bounded.lastInclusive.partIndex)
                idx = scope.bindPredicate(stmt, idx)
                if (limit != Int.MAX_VALUE) {
                    stmt.setInt(idx++, sqlAgentId)
                    stmt.setLong(idx++, bounded.firstInclusive.commitIndex)
                    stmt.setInt(idx++, bounded.firstInclusive.partIndex)
                    stmt.setLong(idx++, bounded.lastInclusive.commitIndex)
                    stmt.setInt(idx++, bounded.lastInclusive.partIndex)
                    idx = scope.bindPredicate(stmt, idx)
                    stmt.setInt(idx, limit)
                }
                stmt.executeQuery().use { rs -> rs.rawIndexedCommitRows() }
            }
        }
    }

    /**
     * @param expectedRevertClock null skips the generation check for unguarded raw reads.
     * @param excludedIndex Commit to skip in an unlimited raw read, or null to keep every matching group.
     */
    protected suspend fun readCommitGroups(
        range: LongRange,
        types: Set<CommitType>,
        limit: Int,
        expectedRevertClock: RevertClock?,
        groupOrder: SortOrder,
        indexDisplay: Boolean = false,
        excludedIndex: Long? = null,
    ): Pair<Boolean, ArrayDeque<RawIndexedCommitRow>> {
        require(limit >= 0) { "Limit $limit must be non-negative." }
        require(excludedIndex == null || (limit == Int.MAX_VALUE && !indexDisplay))
        return read(expectedRevertClock) {
            if (limit == 0 || range.isEmpty() || types.isEmpty()) return@read false to ArrayDeque()
            require(range.first >= 0) { "Index lower bound ${range.first} must be non-negative." }
            val upper = upperBound(range.last)
            if (range.first > upper) return@read false to ArrayDeque()
            val jdbc = connection.connection as Connection
            val wireTypes = types.map { it.wireName }.toTypedArray()
            val payloadSql = if (indexDisplay) historyDisplayPayloadSql("c") else "c.payload"
            val isSingleCommit = range.first == upper && excludedIndex == null
            val probeIndexDisplay = indexDisplay && !isSingleCommit && limit != Int.MAX_VALUE
            val sql = if (isSingleCommit) {
                """
                SELECT c.commit_index, c.part_index, c.commit_type, $payloadSql AS payload, c.created_at
                FROM agent_commits c
                WHERE c.agent_id = ?
                  AND c.commit_index = ?
                  AND c.commit_type = ANY(?::text[])
                ORDER BY c.commit_index ASC, c.part_index ASC
                """.trimIndent()
            } else if (limit == Int.MAX_VALUE) {
                val exclusion = if (excludedIndex == null) "" else " AND c.commit_index <> ?"
                """
                SELECT c.commit_index, c.part_index, c.commit_type, $payloadSql AS payload, c.created_at
                FROM agent_commits c
                WHERE c.agent_id = ?
                  AND c.commit_index BETWEEN ? AND ?
                  AND c.commit_type = ANY(?::text[])$exclusion
                ORDER BY c.commit_index ASC, c.part_index ASC
                """.trimIndent()
            } else if (probeIndexDisplay) {
                val direction = if (groupOrder == SortOrder.DESC) "DESC" else "ASC"
                """
                SELECT selected.has_more, c.commit_index, c.part_index, c.commit_type, $payloadSql AS payload, c.created_at
                FROM (
                    SELECT probed.commit_index, (COUNT(*) OVER () > ?) AS has_more
                    FROM (
                        SELECT DISTINCT m.commit_index
                        FROM unnest(?::text[]) AS t(commit_type)
                        CROSS JOIN LATERAL (
                            SELECT DISTINCT ON (a.commit_type, a.commit_index) a.commit_index
                            FROM agent_commits a
                            WHERE a.agent_id = ?
                              AND a.commit_type = t.commit_type
                              AND a.commit_index BETWEEN ? AND ?
                            ORDER BY a.commit_type $direction, a.commit_index $direction
                            LIMIT ?
                        ) m
                        ORDER BY m.commit_index $direction
                        LIMIT ?
                    ) probed
                    ORDER BY probed.commit_index $direction
                    LIMIT ?
                ) selected
                CROSS JOIN LATERAL (
                    SELECT c.commit_index, c.part_index, c.commit_type, c.payload, c.created_at
                    FROM agent_commits c
                    WHERE c.agent_id = ?
                      AND c.commit_index = selected.commit_index
                      AND c.commit_type = ANY(?::text[])
                    OFFSET 0
                ) c
                ORDER BY c.commit_index ASC, c.part_index ASC
                """.trimIndent()
            } else {
                val direction = if (groupOrder == SortOrder.DESC) "DESC" else "ASC"
                """
                SELECT c.commit_index, c.part_index, c.commit_type, $payloadSql AS payload, c.created_at
                FROM (
                    SELECT DISTINCT m.commit_index
                    FROM unnest(?::text[]) AS t(commit_type)
                    CROSS JOIN LATERAL (
                        SELECT DISTINCT ON (a.commit_type, a.commit_index) a.commit_index
                        FROM agent_commits a
                        WHERE a.agent_id = ?
                          AND a.commit_type = t.commit_type
                          AND a.commit_index BETWEEN ? AND ?
                        ORDER BY a.commit_type $direction, a.commit_index $direction
                        LIMIT ?
                    ) m
                    ORDER BY m.commit_index $direction
                    LIMIT ?
                ) selected
                CROSS JOIN LATERAL (
                    SELECT c.commit_index, c.part_index, c.commit_type, c.payload, c.created_at
                    FROM agent_commits c
                    WHERE c.agent_id = ?
                      AND c.commit_index = selected.commit_index
                      AND c.commit_type = ANY(?::text[])
                    OFFSET 0
                ) c
                ORDER BY c.commit_index ASC, c.part_index ASC
                """.trimIndent()
            }
            val typeArray = jdbc.createArrayOf("text", wireTypes)
            try {
                jdbc.prepareStatement(sql).use { stmt ->
                    var idx = 1
                    if (isSingleCommit) {
                        stmt.setInt(idx++, sqlAgentId)
                        stmt.setLong(idx++, range.first)
                        stmt.setArray(idx, typeArray)
                    } else if (limit == Int.MAX_VALUE) {
                        stmt.setInt(idx++, sqlAgentId)
                        stmt.setLong(idx++, range.first)
                        stmt.setLong(idx++, upper)
                        stmt.setArray(idx++, typeArray)
                        if (excludedIndex != null) stmt.setLong(idx, excludedIndex)
                    } else if (probeIndexDisplay) {
                        val probeLimit = limit.toLong() + 1L
                        stmt.setLong(idx++, limit.toLong())
                        stmt.setArray(idx++, typeArray)
                        stmt.setInt(idx++, sqlAgentId)
                        stmt.setLong(idx++, range.first)
                        stmt.setLong(idx++, upper)
                        stmt.setLong(idx++, probeLimit)
                        stmt.setLong(idx++, probeLimit)
                        stmt.setLong(idx++, limit.toLong())
                        stmt.setInt(idx++, sqlAgentId)
                        stmt.setArray(idx, typeArray)
                    } else {
                        stmt.setArray(idx++, typeArray)
                        stmt.setInt(idx++, sqlAgentId)
                        stmt.setLong(idx++, range.first)
                        stmt.setLong(idx++, upper)
                        stmt.setInt(idx++, limit)
                        stmt.setInt(idx++, limit)
                        stmt.setInt(idx++, sqlAgentId)
                        stmt.setArray(idx, typeArray)
                    }
                    stmt.executeQuery().use { rs ->
                        if (probeIndexDisplay) {
                            val rows = ArrayDeque<RawIndexedCommitRow>()
                            if (!rs.next()) {
                                false to rows
                            } else {
                                val hasMoreFlag = rs.getBoolean("has_more")
                                rows.addLast(rs.rawIndexedCommitRow())
                                while (rs.next()) rows.addLast(rs.rawIndexedCommitRow())
                                hasMoreFlag to rows
                            }
                        } else {
                            false to rs.rawIndexedCommitRows()
                        }
                    }
                }
            } finally {
                typeArray.free()
            }
        }
    }

    override suspend fun summarizeWorkIntervals(
        ranges: List<PositionSpan>,
        expectedRevertClock: RevertClock?,
    ): List<WorkIntervalSummary> {
        if (ranges.isEmpty()) {
            if (expectedRevertClock != null) read(expectedRevertClock) {}
            return emptyList()
        }
        return read(expectedRevertClock) {
            val clamped = ranges.map(::clampSpan)
            val activeIndices = clamped.indices.filter { clamped[it] != null }
            if (activeIndices.isEmpty()) return@read List(ranges.size) { WorkIntervalSummary() }
            val active = activeIndices.map { checkNotNull(clamped[it]) }
            val jdbc = connection.connection as Connection
            val workSpanPredicate = HistoryProjectionScope.WorkSpan.sqlPredicate("c")
            val sql = """
                SELECT
                    first_row.commit_index AS first_idx,
                    first_row.part_index AS first_part,
                    last_row.commit_index AS last_idx,
                    last_row.part_index AS last_part,
                    agg.total_count - agg.progress_note_count AS item_count,
                    agg.progress_note_count,
                    agg.last_created_at
                FROM unnest(?::int8[], ?::int4[], ?::int8[], ?::int4[]) WITH ORDINALITY
                    AS r(start_idx, start_part, end_idx, end_part, ord)
                CROSS JOIN LATERAL (
                    SELECT
                        COUNT(*) AS total_count,
                        COUNT(*) FILTER (WHERE ${HistoryProjectionScope.ProgressNotes.sqlPredicate("c")}) AS progress_note_count,
                        MAX(c.created_at) AS last_created_at
                    FROM agent_commits c
                    WHERE c.agent_id = ?
                      AND (c.commit_index, c.part_index) >= (r.start_idx, r.start_part)
                      AND (c.commit_index, c.part_index) <= (r.end_idx, r.end_part)
                      AND $workSpanPredicate
                ) agg
                LEFT JOIN LATERAL (
                    SELECT c.commit_index, c.part_index
                    FROM agent_commits c
                    WHERE c.agent_id = ?
                      AND (c.commit_index, c.part_index) >= (r.start_idx, r.start_part)
                      AND (c.commit_index, c.part_index) <= (r.end_idx, r.end_part)
                      AND $workSpanPredicate
                    ORDER BY c.commit_index ASC, c.part_index ASC
                    LIMIT 1
                ) first_row ON TRUE
                LEFT JOIN LATERAL (
                    SELECT c.commit_index, c.part_index
                    FROM agent_commits c
                    WHERE c.agent_id = ?
                      AND (c.commit_index, c.part_index) >= (r.start_idx, r.start_part)
                      AND (c.commit_index, c.part_index) <= (r.end_idx, r.end_part)
                      AND $workSpanPredicate
                    ORDER BY c.commit_index DESC, c.part_index DESC
                    LIMIT 1
                ) last_row ON TRUE
                ORDER BY r.ord ASC
            """.trimIndent()
            jdbc.prepareStatement(sql).use { stmt ->
                var idx = 1
                stmt.setObject(idx++, LongArray(active.size) { active[it].firstInclusive.commitIndex })
                stmt.setObject(idx++, IntArray(active.size) { active[it].firstInclusive.partIndex })
                stmt.setObject(idx++, LongArray(active.size) { active[it].lastInclusive.commitIndex })
                stmt.setObject(idx++, IntArray(active.size) { active[it].lastInclusive.partIndex })
                idx = HistoryProjectionScope.ProgressNotes.bindPredicate(stmt, idx)
                repeat(3) { // aggregate, first row, last row
                    stmt.setInt(idx++, sqlAgentId)
                    idx = HistoryProjectionScope.WorkSpan.bindPredicate(stmt, idx)
                }
                val results = MutableList(ranges.size) { WorkIntervalSummary() }
                stmt.executeQuery().use { rs ->
                    var activePos = 0
                    while (rs.next()) {
                        val targetIndex = activeIndices[activePos++]
                        val itemCount = rs.getInt("item_count")
                        val progressNoteCount = rs.getInt("progress_note_count")
                        if (itemCount > 0 || progressNoteCount > 0) {
                            val ts = rs.getObject("last_created_at", OffsetDateTime::class.java)?.toInstant()?.toKotlinInstant()
                            results[targetIndex] = WorkIntervalSummary(
                                firstPosition = HistoryPosition(rs.getLong("first_idx"), rs.getInt("first_part")),
                                lastPosition = HistoryPosition(rs.getLong("last_idx"), rs.getInt("last_part")),
                                itemCount = itemCount,
                                lastCreatedAt = ts,
                                progressNoteCount = progressNoteCount,
                            )
                        }
                    }
                    check(activePos == activeIndices.size) {
                        "Expected ${activeIndices.size} work interval summaries, got $activePos."
                    }
                }
                results
            }
        }
    }

    override suspend fun summarizeWorkIntervalsConditional(
        requests: List<ConditionalWorkIntervalRequest>,
        expectedRevertClock: RevertClock?,
    ): List<ConditionalWorkIntervalResult> {
        if (requests.isEmpty()) {
            if (expectedRevertClock != null) read(expectedRevertClock) {}
            return emptyList()
        }
        if (requests.none { it.expectedBounds != null }) {
            return summarizeWorkIntervals(requests.map(ConditionalWorkIntervalRequest::range), expectedRevertClock)
                .map(ConditionalWorkIntervalResult::Computed)
        }
        return read(expectedRevertClock) {
            val clamped = requests.map { clampSpan(it.range) }
            val activeIndices = clamped.indices.filter { clamped[it] != null }
            if (activeIndices.isEmpty()) {
                return@read List(requests.size) { ConditionalWorkIntervalResult.Computed(WorkIntervalSummary()) }
            }
            val activeSpans = activeIndices.map { checkNotNull(clamped[it]) }
            val activeExpected = activeIndices.map { reqIdx ->
                val clampedSpan = checkNotNull(clamped[reqIdx])
                requests[reqIdx].expectedBounds?.takeIf { expected ->
                    expected.firstInclusive >= clampedSpan.firstInclusive &&
                        expected.lastInclusive <= clampedSpan.lastInclusive
                }
            }
            val jdbc = connection.connection as Connection
            val workSpanPredicate = HistoryProjectionScope.WorkSpan.sqlPredicate("c")
            val progressNotesPredicate = HistoryProjectionScope.ProgressNotes.sqlPredicate("c")
            val reuseMatchPredicate = """
                r.expected_first_idx > 0
                AND first_row.commit_index = r.expected_first_idx
                AND first_row.part_index = r.expected_first_part
                AND last_row.commit_index = r.expected_last_idx
                AND last_row.part_index = r.expected_last_part
            """.trimIndent()
            val sql = """
                SELECT
                    first_row.commit_index AS first_idx,
                    first_row.part_index AS first_part,
                    last_row.commit_index AS last_idx,
                    last_row.part_index AS last_part,
                    COALESCE($reuseMatchPredicate, FALSE) AS reused,
                    agg.total_count - agg.progress_note_count AS item_count,
                    agg.progress_note_count,
                    agg.last_created_at
                FROM unnest(
                    ?::int8[], ?::int4[], ?::int8[], ?::int4[],
                    ?::int8[], ?::int4[], ?::int8[], ?::int4[]
                ) WITH ORDINALITY AS r(
                    start_idx, start_part, end_idx, end_part,
                    expected_first_idx, expected_first_part, expected_last_idx, expected_last_part,
                    ord
                )
                LEFT JOIN LATERAL (
                    SELECT c.commit_index, c.part_index
                    FROM agent_commits c
                    WHERE c.agent_id = ?
                      AND (c.commit_index, c.part_index) >= (r.start_idx, r.start_part)
                      AND (c.commit_index, c.part_index) <= (r.end_idx, r.end_part)
                      AND $workSpanPredicate
                    ORDER BY c.commit_index ASC, c.part_index ASC
                    LIMIT 1
                ) first_row ON TRUE
                LEFT JOIN LATERAL (
                    SELECT c.commit_index, c.part_index
                    FROM agent_commits c
                    WHERE c.agent_id = ?
                      AND (c.commit_index, c.part_index) >= (r.start_idx, r.start_part)
                      AND (c.commit_index, c.part_index) <= (r.end_idx, r.end_part)
                      AND $workSpanPredicate
                    ORDER BY c.commit_index DESC, c.part_index DESC
                    LIMIT 1
                ) last_row ON TRUE
                LEFT JOIN LATERAL (
                    SELECT
                        COUNT(*) AS total_count,
                        COUNT(*) FILTER (WHERE $progressNotesPredicate) AS progress_note_count,
                        MAX(c.created_at) AS last_created_at
                    FROM agent_commits c
                    WHERE first_row.commit_index IS NOT NULL
                      AND NOT COALESCE($reuseMatchPredicate, FALSE)
                      AND c.agent_id = ?
                      AND (c.commit_index, c.part_index) >= (r.start_idx, r.start_part)
                      AND (c.commit_index, c.part_index) <= (r.end_idx, r.end_part)
                      AND $workSpanPredicate
                ) agg ON TRUE
                ORDER BY r.ord ASC
            """.trimIndent()
            jdbc.prepareStatement(sql).use { stmt ->
                var idx = 1
                stmt.setObject(idx++, LongArray(activeSpans.size) { activeSpans[it].firstInclusive.commitIndex })
                stmt.setObject(idx++, IntArray(activeSpans.size) { activeSpans[it].firstInclusive.partIndex })
                stmt.setObject(idx++, LongArray(activeSpans.size) { activeSpans[it].lastInclusive.commitIndex })
                stmt.setObject(idx++, IntArray(activeSpans.size) { activeSpans[it].lastInclusive.partIndex })
                stmt.setObject(idx++, LongArray(activeExpected.size) { activeExpected[it]?.firstInclusive?.commitIndex ?: -1L })
                stmt.setObject(idx++, IntArray(activeExpected.size) { activeExpected[it]?.firstInclusive?.partIndex ?: -1 })
                stmt.setObject(idx++, LongArray(activeExpected.size) { activeExpected[it]?.lastInclusive?.commitIndex ?: -1L })
                stmt.setObject(idx++, IntArray(activeExpected.size) { activeExpected[it]?.lastInclusive?.partIndex ?: -1 })
                repeat(2) { // first_row, last_row
                    stmt.setInt(idx++, sqlAgentId)
                    idx = HistoryProjectionScope.WorkSpan.bindPredicate(stmt, idx)
                }
                // agg: FILTER (WHERE ProgressNotes) appears before WHERE (agent_id + WorkSpan)
                idx = HistoryProjectionScope.ProgressNotes.bindPredicate(stmt, idx)
                stmt.setInt(idx++, sqlAgentId)
                idx = HistoryProjectionScope.WorkSpan.bindPredicate(stmt, idx)
                val results = MutableList<ConditionalWorkIntervalResult>(requests.size) {
                    ConditionalWorkIntervalResult.Computed(WorkIntervalSummary())
                }
                stmt.executeQuery().use { rs ->
                    var activePos = 0
                    while (rs.next()) {
                        val targetIndex = activeIndices[activePos++]
                        if (rs.getBoolean("reused")) {
                            results[targetIndex] = ConditionalWorkIntervalResult.Reused
                        } else {
                            val itemCount = rs.getInt("item_count")
                            val progressNoteCount = rs.getInt("progress_note_count")
                            if (itemCount > 0 || progressNoteCount > 0) {
                                val ts = rs.getObject("last_created_at", OffsetDateTime::class.java)
                                    ?.toInstant()
                                    ?.toKotlinInstant()
                                results[targetIndex] = ConditionalWorkIntervalResult.Computed(
                                    WorkIntervalSummary(
                                        firstPosition = HistoryPosition(rs.getLong("first_idx"), rs.getInt("first_part")),
                                        lastPosition = HistoryPosition(rs.getLong("last_idx"), rs.getInt("last_part")),
                                        itemCount = itemCount,
                                        lastCreatedAt = ts,
                                        progressNoteCount = progressNoteCount,
                                    ),
                                )
                            }
                        }
                    }
                    check(activePos == activeIndices.size) {
                        "Expected ${activeIndices.size} conditional work interval summaries, got $activePos."
                    }
                }
                results
            }
        }
    }

    /** Takes ownership of [rows] and drops each raw JSON reference before decoding the next row. */
    private suspend fun <R> decodeRows(
        rows: ArrayDeque<RawIndexedCommitRow>,
        decode: (RawIndexedCommitRow) -> R,
    ): List<R> {
        if (rows.isEmpty()) return emptyList()
        fun drain(context: CoroutineContext): List<R> {
            val result = ArrayList<R>(rows.size)
            while (rows.isNotEmpty()) {
                context.ensureActive()
                result.add(decode(rows.removeFirst()))
            }
            return result
        }
        if (snapshot != null) return drain(currentCoroutineContext())
        return withContext(Dispatchers.Default) { drain(coroutineContext) }
    }

    private suspend fun decodeHistoryDisplayRows(rows: ArrayDeque<RawIndexedCommitRow>): List<HistoryDisplayRow> =
        decodeRows(rows) { row ->
            val type = CommitType.fromWireName(row.wireType)
            val event = if (type == CommitType.CompactionPoint) {
                OpenAiJsonCodec.decodeFromString(CompactionCut.serializer(), row.payloadJson)
            } else {
                type.decodePayloadJson(row.payloadJson, OpenAiJsonCodec) as HistoryDisplayEvent
            }
            HistoryDisplayRow(commitIndex = row.index, commit = event, createdAt = row.createdAt, partIndex = row.partIndex)
        }

    protected suspend fun decodeIndexedRows(rows: ArrayDeque<RawIndexedCommitRow>): List<IndexedAgentCommit> =
        decodeRows(rows) { row ->
            val type = CommitType.fromWireName(row.wireType)
            IndexedAgentCommit(
                commitIndex = row.index,
                partIndex = row.partIndex,
                commit = type.decodePayloadJson(row.payloadJson, OpenAiJsonCodec),
                createdAt = row.createdAt,
            )
        }
}

private fun CommitGroupPageDirection.groupOrder(): SortOrder = when (this) {
    CommitGroupPageDirection.First -> SortOrder.ASC
    CommitGroupPageDirection.Last -> SortOrder.DESC
}

// Keep malformed containers out of the result while making invalid cuts fail decoding, not disappear.
private fun historyDisplayPayloadSql(alias: String): String {
    val payload = "$alias.payload"
    val type = OpenAiJsonCodec.configuration.classDiscriminator
    val native = CompactionCut.Native.serializer().descriptor.serialName
    val pruned = CompactionCut.Pruned.serializer().descriptor.serialName
    val repaired = CompactionCut.Repaired.serializer().descriptor.serialName
    val summary = CompactionCut.Summary.serializer().descriptor
    val handoff = CompactionCut.Handoff.serializer().descriptor
    val text = summary.getElementName(0)
    val throughCommit = handoff.getElementName(0)
    val throughPart = handoff.getElementName(1)
    return """
        CASE WHEN $alias.commit_type <> '${CommitType.CompactionPoint.wireName}' THEN $payload
          WHEN $payload->>'$type' IN ('$native', '$pruned', '$repaired')
            THEN jsonb_build_object('$type', $payload->'$type')
          WHEN $payload->>'$type' = '${summary.serialName}' AND jsonb_typeof($payload->'$text') = 'string'
            THEN jsonb_build_object('$type', $payload->'$type', '$text', $payload->'$text')
          WHEN $payload->>'$type' = '${handoff.serialName}'
            AND jsonb_typeof($payload->'$throughCommit') IN ('number', 'string')
            AND jsonb_typeof($payload->'$throughPart') IN ('number', 'string')
            THEN jsonb_build_object('$type', $payload->'$type',
                                    '$throughCommit', $payload->'$throughCommit',
                                    '$throughPart', $payload->'$throughPart')
          ELSE '{}'::jsonb END
    """.trimIndent()
}

private fun HistoryProjectionScope.sqlPredicate(alias: String): String {
    val leaf = "COALESCE($alias.payload->>'type', '')"
    val note = "($leaf = ? AND COALESCE($alias.payload->>'system_notice', 'false') <> 'true')"
    val noSteer = when (this) {
        HistoryProjectionScope.ProgressNotes -> return "($alias.commit_type = ? AND $note)"
        HistoryProjectionScope.HistoryBoundaries -> "$leaf <> ?"
        HistoryProjectionScope.OuterAnchors -> "$leaf <> ? AND NOT $note"
        HistoryProjectionScope.WorkItems -> "$leaf = ?"
        HistoryProjectionScope.WorkSpan -> "$leaf = ? OR $note"
    }
    val exclude = if (this == HistoryProjectionScope.OuterAnchors || this == HistoryProjectionScope.HistoryBoundaries) "NOT " else ""
    return "($alias.commit_type = ANY(?::text[]) " +
        "OR ($alias.commit_type = ? AND ($noSteer)) " +
        "OR ($alias.commit_type = ? AND $leaf ${exclude}IN (?, ?)))"
}

private fun HistoryProjectionScope.bindPredicate(stmt: PreparedStatement, startIndex: Int): Int {
    var idx = startIndex
    val ordinary = when (this) {
        HistoryProjectionScope.ProgressNotes -> {
            stmt.setString(idx++, IndexEventNoSteerWireType)
            stmt.setString(idx++, ProgressNoteLeafType)
            return idx
        }
        HistoryProjectionScope.OuterAnchors, HistoryProjectionScope.HistoryBoundaries -> OrdinaryIndexWireTypes
        HistoryProjectionScope.WorkSpan, HistoryProjectionScope.WorkItems -> WorkWireTypes
    }
    stmt.setObject(idx++, ordinary)
    stmt.setString(idx++, IndexEventNoSteerWireType)
    stmt.setString(idx++, SubagentCreatedLeafType)
    if (this == HistoryProjectionScope.OuterAnchors || this == HistoryProjectionScope.WorkSpan) {
        stmt.setString(idx++, ProgressNoteLeafType)
    }
    stmt.setString(idx++, IndexEventSteerWireType)
    stmt.setString(idx++, SubagentCompletedLeafType)
    stmt.setString(idx++, SubagentAskLeafType)
    return idx
}

private fun commitFilter(agentId: Int, range: LongRange, types: Set<CommitType>): Op<Boolean> {
    val base = (AgentCommitsTable.agentId eq agentId) and
        AgentCommitsTable.commitIndex.between(range.first, range.last)
    val wireNames = types.map { it.wireName }
    return if (wireNames.size == 1) {
        base and (AgentCommitsTable.commitType eq wireNames.single())
    } else {
        base and (AgentCommitsTable.commitType inList wireNames)
    }
}

private fun nextIndex(headIndex: Long): Long {
    check(headIndex < Long.MAX_VALUE) { "Agent storage index is exhausted." }
    return headIndex + 1
}

private fun checkRevertClock(expected: RevertClock, actual: RevertClock) {
    if (expected != actual) throw RevertClockMismatchException(expected, actual)
}
