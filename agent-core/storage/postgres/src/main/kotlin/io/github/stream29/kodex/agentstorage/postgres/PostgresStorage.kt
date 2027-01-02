package io.github.stream29.kodex.agentstorage.postgres

import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlJson
import io.github.stream29.kodex.agentturn.contract.CancellingHandoffSettlement
import io.github.stream29.kodex.agentturn.contract.CommittedPgTurn
import io.github.stream29.kodex.agentturn.contract.PreSealHandoffDecision
import io.github.stream29.kodex.agentturn.contract.TurnRecoveryPendingException
import io.github.stream29.kodex.agentturn.contract.TurnWorkBoundary
import io.github.stream29.kodex.agentturn.contract.decidePreSealCancellingHandoff
import io.github.stream29.kodex.agentturn.contract.evaluateMissingRetainedHandoffRecovery
import io.github.stream29.kodex.agentturn.contract.isTurnSuccessAfterBoundary

import io.github.stream29.kodex.agentstate.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentstate.contract.atSafePoint
import io.github.stream29.kodex.agentstorage.cleanmodels.*
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.*
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentstorage.contract.ext.selectsRetention
import io.github.stream29.kodex.eventbus.contract.*
import io.github.stream29.kodex.eventbus.postgres.*
import io.github.stream29.kodex.eventing.router.DirectWakeup
import io.github.stream29.kodex.eventing.router.lateTerminalWakeup
import io.github.stream29.kodex.identity.AgentAction
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.UserId
import io.github.stream29.kodex.identity.currentUser
import io.github.stream29.kodex.identity.currentUserOrNull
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
import java.sql.Types
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.ArrayDeque
import kotlin.coroutines.CoroutineContext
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
    val projectionWrite: Boolean = false,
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

/** Frozen 0.24.0 physical schema binding for `agent_acp_session_cursors` (`kodex-fresh-core-tables.sql`). */
public val DefaultPostgresAcpCursorSchema: PostgresAcpCursorSchema = PostgresAcpCursorSchema(
    tableName = "agent_acp_session_cursors",
    agentIdColumn = "agent_id",
    clientConfigIdColumn = "client_config_id",
    cwdEnvironmentColumn = "cwd_environment",
    cwdPathColumn = "cwd_path",
    externalSessionIdColumn = "external_session_id",
    throughCommitIndexColumn = "through_commit_index",
    throughPartIndexColumn = "through_part_index",
)

/** One unclosed turn row returned by [scanUnclosedTurnAgents]. */
public data class UnclosedTurnAgentRow(
    public val agentId: AgentId,
    public val turnClock: TurnClock,
)

/** Maximum bounded page size for [scanCancellingHandoffAgents] (`idx_agents_cancelling_handoff`, §3.5). */
public const val CancellingHandoffScanMaxLimit: Int = 256

/**
 * One `WHERE cancelling_handoff_pending` row returned by [scanCancellingHandoffAgents] (§3.5).
 * Carries immutable ownership (`tenantId`, `ownerUserId`) and authoritative PG turn clocks so the
 * recovery coordinator can enforce tenant isolation and exact `(revertClock, turnClock)` receipt
 * verification without scanning cold history or inferring `Idle` from `turnOpen == false`.
 */
public data class CancellingHandoffAgentRow(
    public val agentId: AgentId,
    public val tenantId: TenantId,
    public val ownerUserId: UserId,
    public val status: TurnHandoffStatus,
) {
    init {
        require(status.cancellingHandoffPending) {
            "CancellingHandoffAgentRow requires status.cancellingHandoffPending == true for $agentId."
        }
        require(status.turnClock.value > 0L) {
            "CancellingHandoffAgentRow requires positive turnClock for $agentId (got ${status.turnClock.value})."
        }
    }

    public val revertClock: RevertClock
        get() = status.revertClock

    public val turnClock: TurnClock
        get() = status.turnClock

    public val turnOpen: Boolean
        get() = status.turnOpen

    public val committedTurn: CommittedPgTurn
        get() = CommittedPgTurn(
            turnClock = status.turnClock,
            turnOpen = status.turnOpen,
            cancellingHandoffPending = status.cancellingHandoffPending,
        )
}

/** Bounded ascending-`agent_id` keyset page returned by [scanCancellingHandoffAgents] (§3.5). */
public data class CancellingHandoffScanPage(
    public val rows: List<CancellingHandoffAgentRow>,
    public val hasMore: Boolean,
) {
    init {
        require(!hasMore || rows.isNotEmpty()) {
            "CancellingHandoffScanPage.hasMore == true requires at least one row."
        }
    }

    public val nextAfterAgentId: AgentId?
        get() = rows.lastOrNull()?.agentId
}

/**
 * Authoritative result of §3.5 step 5 locked receipt recovery for a PG `cancelling_handoff_pending`
 * agent whose Redis live/retained/claim state was independently proven empty.
 *
 * Only [ClearedByReceipt] and [AlreadyCleared] prove `cancelling_handoff_pending == false` for the
 * expected positive `(revertClock, turnClock)`. [BlockedUnconfirmed], [ClockMismatch], and
 * [NotAccessible] never clear the flag and must keep execution and `Idle` blocked.
 */
public sealed interface MissingRetainedHandoffRecoveryResult {
    /** `true` iff this locked check proved `turnClock == expectedTurnClock && !cancellingHandoffPending`. */
    public val allowsRecoveryRelease: Boolean
        get() = this is ClearedByReceipt || this is AlreadyCleared

    /**
     * Locked `(revertClock, turnClock)` matched and a real committed `Completed.Failure` row with
     * `source_event_id == "turn-failure:<revertClock>:<turnClock>"` was verified; cleared
     * `cancelling_handoff_pending = false` in the same transaction without appending history,
     * emitting completion events, or advancing `durable_version`.
     */
    public data class ClearedByReceipt(
        public val revertClock: RevertClock,
        public val turnClock: TurnClock,
        public val receiptCommitIndex: Long,
    ) : MissingRetainedHandoffRecoveryResult {
        init {
            require(turnClock.value > 0L) {
                "ClearedByReceipt requires positive turnClock, got ${turnClock.value}."
            }
            require(receiptCommitIndex > 0L) {
                "ClearedByReceipt requires positive receiptCommitIndex, got $receiptCommitIndex."
            }
        }
    }

    /** Locked `(revertClock, turnClock)` matched and `cancelling_handoff_pending` was already `false`. */
    public data class AlreadyCleared(
        public val revertClock: RevertClock,
        public val turnClock: TurnClock,
    ) : MissingRetainedHandoffRecoveryResult {
        init {
            require(turnClock.value > 0L) {
                "AlreadyCleared requires positive turnClock, got ${turnClock.value}."
            }
        }
    }

    /**
     * Locked `(revertClock, turnClock)` matched with `cancelling_handoff_pending == true`, but
     * either Redis emptiness could not be confirmed or no matching `Completed.Failure` receipt
     * exists; flag remains `true` and recovery stays blocked.
     */
    public data class BlockedUnconfirmed(
        public val status: TurnHandoffStatus,
    ) : MissingRetainedHandoffRecoveryResult {
        init {
            require(status.cancellingHandoffPending) {
                "BlockedUnconfirmed requires status.cancellingHandoffPending == true."
            }
        }
    }

    /**
     * Locked agent exists in scope, but its current `(revertClock, turnClock)` disagreed with the
     * expected recovery target; flag was left untouched.
     */
    public data class ClockMismatch(
        public val actual: TurnHandoffStatus,
    ) : MissingRetainedHandoffRecoveryResult

    /**
     * Agent does not exist, owner/tenant is deleting, or caller authorization/tenant isolation
     * rejected access; no state was mutated or disclosed across tenant boundaries.
     */
    public data object NotAccessible : MissingRetainedHandoffRecoveryResult
}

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

private data class StoredCommitPartRow(
    val partIndex: Int,
    val wireType: String,
    val payloadJson: String,
    val createdAt: Instant,
    val sourceEventId: String?,
)

private fun JdbcTransaction.readCommitGroupWithSourcesInTx(
    sqlAgentId: Int,
    commitIndex: Long,
): List<StoredCommitPartRow> = (connection.connection as Connection).prepareStatement(
    "SELECT part_index, commit_type, payload, created_at, source_event_id " +
        "FROM agent_commits WHERE agent_id = ? AND commit_index = ? ORDER BY part_index ASC",
).use { stmt ->
    stmt.setInt(1, sqlAgentId)
    stmt.setLong(2, commitIndex)
    stmt.executeQuery().use { rs ->
        buildList {
            while (rs.next()) {
                add(
                    StoredCommitPartRow(
                        partIndex = rs.getInt(1),
                        wireType = rs.getString(2),
                        payloadJson = rs.getString(3),
                        createdAt = rs.getObject(4, OffsetDateTime::class.java).toInstant().toKotlinInstant().normalizeToPostgresMicros(),
                        sourceEventId = rs.getString(5),
                    ),
                )
            }
        }
    }
}

private fun JdbcTransaction.queryCommittedSourceEventIdsThrough(
    sqlAgentId: Int,
    throughIndex: Long,
    candidates: Set<String>,
): Set<String> {
    if (throughIndex <= 0L || candidates.isEmpty()) return emptySet()
    val jdbc = connection.connection as Connection
    val array = jdbc.createArrayOf("text", candidates.toTypedArray())
    return try {
        jdbc.prepareStatement(
            "SELECT source_event_id FROM agent_commits WHERE agent_id = ? AND commit_index <= ? AND source_event_id = ANY(?::text[])",
        ).use { stmt ->
            stmt.setInt(1, sqlAgentId)
            stmt.setLong(2, throughIndex)
            stmt.setArray(3, array)
            stmt.executeQuery().use { rs -> buildSet { while (rs.next()) add(rs.getString(1)) } }
        }
    } finally {
        array.free()
    }
}

private fun JdbcTransaction.queryFrozenOutcomeIndicesInTx(
    sqlAgentId: Int,
    commitIndex: Long,
    partIndex: Int,
): Set<Int> = (connection.connection as Connection).prepareStatement(
    "SELECT f.item_index FROM agent_frozen_outcomes f JOIN agent_commits c ON c.id = f.commit_id " +
        "WHERE c.agent_id = ? AND c.commit_index = ? AND c.part_index = ?",
).use { stmt ->
    stmt.setInt(1, sqlAgentId)
    stmt.setLong(2, commitIndex)
    stmt.setInt(3, partIndex)
    stmt.executeQuery().use { rs -> buildSet { while (rs.next()) add(rs.getInt(1)) } }
}

private fun JdbcTransaction.headPositionAtInTx(sqlAgentId: Int, throughIndex: Long): HistoryPosition? {
    if (throughIndex <= 0L) return null
    return (connection.connection as Connection).prepareStatement(
        "SELECT commit_index, part_index FROM agent_commits WHERE agent_id = ? AND commit_index <= ? ORDER BY commit_index DESC, part_index DESC LIMIT 1",
    ).use { stmt ->
        stmt.setInt(1, sqlAgentId)
        stmt.setLong(2, throughIndex)
        stmt.executeQuery().use { rs -> if (rs.next()) HistoryPosition(rs.getLong(1), rs.getInt(2)) else null }
    }
}

private fun JdbcTransaction.mainTrackIndexAtInTx(sqlAgentId: Int, throughIndex: Long): MainTrackCommitIndex {
    if (throughIndex <= 0L) return 0L
    val jdbc = connection.connection as Connection
    val excluded = jdbc.createArrayOf("text", NonMainTrackWireTypes.toTypedArray())
    return try {
        jdbc.prepareStatement(
            "SELECT COALESCE(MAX(commit_index), 0) FROM agent_commits WHERE agent_id = ? AND commit_index <= ? AND commit_type <> ALL(?::text[])",
        ).use { stmt ->
            stmt.setInt(1, sqlAgentId)
            stmt.setLong(2, throughIndex)
            stmt.setArray(3, excluded)
            stmt.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else 0L }
        }
    } finally {
        excluded.free()
    }
}

private fun JdbcTransaction.pendingBoundaryAtInTx(sqlAgentId: Int, throughIndex: Long): PendingBoundary {
    if (throughIndex <= 0L) return PendingBoundary(null, emptyList())
    return (connection.connection as Connection).prepareStatement(
        "SELECT commit_index, part_index, payload FROM agent_commits WHERE agent_id = ? AND commit_type = ? AND commit_index <= ? ORDER BY commit_index DESC, part_index DESC LIMIT 1",
    ).use { stmt ->
        stmt.setInt(1, sqlAgentId)
        stmt.setString(2, CommitType.SnapshotPendingTools.wireName)
        stmt.setLong(3, throughIndex)
        stmt.executeQuery().use { rs ->
            if (!rs.next()) PendingBoundary(null, emptyList()) else {
                val position = HistoryPosition(rs.getLong(1), rs.getInt(2))
                val snapshot = CommitType.SnapshotPendingTools
                    .decodePayloadJson(rs.getString(3), OpenAiJsonCodec) as Snapshot.PendingTools
                PendingBoundary(position, snapshot.items)
            }
        }
    }
}

private fun normalizePgCommitForComparison(commit: AgentCommit): AgentCommit {
    val publicCommit = if (commit is Snapshot.PendingTools) Snapshot.PendingTools(commit.items.publicPending()) else commit
    return publicCommit.commitType.decodePayloadJson(publicCommit.encodePayloadJson(OpenAiJsonCodec), OpenAiJsonCodec)
}

private fun JdbcTransaction.pendingSnapshotMatchesStoredInTx(
    sqlAgentId: Int,
    commitIndex: Long,
    partIndex: Int,
    expected: Snapshot.PendingTools,
    actual: Snapshot.PendingTools,
): Boolean {
    val expectedItems = (normalizePgCommitForComparison(expected) as Snapshot.PendingTools).items
    val actualItems = actual.items
    if (expectedItems.size != actualItems.size) return false
    val needsFrozenCheck = expectedItems.any { it is PendingAwait } || actualItems.any { it is PendingAwait }
    val frozenIndices = if (needsFrozenCheck) queryFrozenOutcomeIndicesInTx(sqlAgentId, commitIndex, partIndex) else emptySet()
    for (i in expectedItems.indices) {
        val exp = expectedItems[i]
        val act = actualItems[i]
        if (exp is PendingAwait && act is PendingAwait) {
            val matched = when {
                exp.outcomeFrozen -> act == exp && i in frozenIndices
                act.outcomeFrozen -> act == exp.frozenMarker() && i in frozenIndices
                else -> act == exp && i !in frozenIndices
            }
            if (!matched) return false
        } else if (act != exp) {
            return false
        }
    }
    return true
}

private fun Instant.isValidTerminalBindingInstant(): Boolean =
    this != Instant.DISTANT_PAST && this != Instant.DISTANT_FUTURE

private fun validateTerminalPendingReplacement(
    oldPending: PendingRecord,
    newPending: PendingRecord,
    commitTimestamp: Instant,
    compareTimestampMicros: Boolean = false,
) {
    when {
        oldPending is PendingSpawnTerminal && newPending is PendingSpawnTerminal -> {
            require(
                newPending.callId == oldPending.callId &&
                    newPending.itemId == oldPending.itemId &&
                    newPending.arguments == oldPending.arguments,
            ) {
                "PendingSpawnTerminal replacement must preserve call identity and arguments."
            }
            val oldRef = oldPending.terminalId
            val oldStartedAt = oldPending.startedAt
            val newRef = newPending.terminalId
            val newStartedAt = newPending.startedAt
            if (oldRef != null) {
                check(oldStartedAt != null && oldStartedAt.isValidTerminalBindingInstant()) {
                    "Persisted bound PendingSpawnTerminal missing valid startedAt for call=${oldPending.callId} terminal=${oldRef.value}."
                }
                require(
                    newRef == oldRef &&
                        newPending.dispatchTicket == oldPending.dispatchTicket &&
                        newStartedAt == oldStartedAt,
                ) {
                    "Already-bound PendingSpawnTerminal must not change terminalId, dispatchTicket, or startedAt."
                }
            } else if (newRef != null) {
                require(newStartedAt != null && newStartedAt.isValidTerminalBindingInstant()) {
                    "PendingSpawnTerminal binding requires a finite startedAt."
                }
                val matchesCommitTime = if (compareTimestampMicros) {
                    newStartedAt.normalizeToPostgresMicros() == commitTimestamp.normalizeToPostgresMicros()
                } else {
                    newStartedAt == commitTimestamp
                }
                require(matchesCommitTime) {
                    "PendingSpawnTerminal binding startedAt ($newStartedAt) must match commit timestamp ($commitTimestamp)."
                }
            }
        }
        oldPending is PendingSpawnTerminal && newPending is PendingSpawnTerminalAwait -> {
            val oldRef = requireNotNull(oldPending.terminalId) {
                "PendingSpawnTerminal must be bound before transitioning to PendingSpawnTerminalAwait."
            }
            val oldStartedAt = oldPending.startedAt
            check(oldStartedAt != null && oldStartedAt.isValidTerminalBindingInstant()) {
                "Persisted bound PendingSpawnTerminal missing valid startedAt for call=${oldPending.callId} terminal=${oldRef.value}."
            }
            require(
                newPending.callId == oldPending.callId &&
                    newPending.itemId == oldPending.itemId &&
                    newPending.arguments == oldPending.arguments &&
                    newPending.terminalId == oldRef,
            ) {
                "PendingSpawnTerminalAwait must preserve bound call identity, arguments, and terminalId."
            }
            require(newPending.startedAt == oldStartedAt) {
                "PendingSpawnTerminalAwait startedAt (${newPending.startedAt}) must preserve persisted binding startedAt ($oldStartedAt)."
            }
        }
        oldPending is PendingSpawnTerminalAwait && newPending is PendingSpawnTerminalAwait -> {
            check(oldPending.startedAt.isValidTerminalBindingInstant()) {
                "Persisted PendingSpawnTerminalAwait has invalid startedAt for call=${oldPending.callId} terminal=${oldPending.terminalId.value}."
            }
            require(
                newPending.callId == oldPending.callId &&
                    newPending.itemId == oldPending.itemId &&
                    newPending.arguments == oldPending.arguments &&
                    newPending.terminalId == oldPending.terminalId,
            ) {
                "PendingSpawnTerminalAwait replacement must preserve call identity, arguments, and terminalId."
            }
            require(newPending.startedAt == oldPending.startedAt) {
                "PendingSpawnTerminalAwait replacement must preserve persisted startedAt (${oldPending.startedAt})."
            }
        }
        oldPending is PendingSpawnTerminal -> {
            throw IllegalArgumentException(
                "PendingSpawnTerminal can only be bound or transitioned to PendingSpawnTerminalAwait.",
            )
        }
        oldPending is PendingSpawnTerminalAwait -> {
            throw IllegalArgumentException(
                "PendingSpawnTerminalAwait cannot be replaced with ${newPending::class.simpleName}.",
            )
        }
        newPending is PendingSpawnTerminal -> {
            val newStartedAt = newPending.startedAt
            if (newStartedAt != null) {
                require(newStartedAt.isValidTerminalBindingInstant()) {
                    "PendingSpawnTerminal requires a finite startedAt."
                }
            }
        }
        newPending is PendingSpawnTerminalAwait -> {
            require(newPending.startedAt.isValidTerminalBindingInstant()) {
                "PendingSpawnTerminalAwait requires a finite startedAt."
            }
        }
    }
}

private fun validateTerminalPendingSnapshotTransition(
    previous: () -> List<PendingRecord>,
    next: List<PendingRecord>,
    commitTimestamp: Instant,
    compareTimestampMicros: Boolean = false,
) {
    if (next.none { it is PendingSpawnTerminal || it is PendingSpawnTerminalAwait }) return
    val priorTerminals = previous().mapNotNull { record ->
        when (record) {
            is PendingSpawnTerminal -> (record.callId to record.itemId) to record
            is PendingSpawnTerminalAwait -> (record.callId to record.itemId) to record
            else -> null
        }
    }.groupBy({ it.first }, { it.second })
    for (item in next) {
        when (item) {
            is PendingSpawnTerminal -> {
                val prior = priorTerminals[item.callId to item.itemId]?.singleOrNull()
                if (prior != null) {
                    validateTerminalPendingReplacement(prior, item, commitTimestamp, compareTimestampMicros)
                } else {
                    val itemStartedAt = item.startedAt
                    if (itemStartedAt != null) {
                        require(itemStartedAt.isValidTerminalBindingInstant()) {
                            "PendingSpawnTerminal requires a finite startedAt."
                        }
                    }
                }
            }
            is PendingSpawnTerminalAwait -> {
                val prior = priorTerminals[item.callId to item.itemId]?.singleOrNull()
                if (prior != null) {
                    validateTerminalPendingReplacement(prior, item, commitTimestamp, compareTimestampMicros)
                } else {
                    require(item.startedAt.isValidTerminalBindingInstant()) {
                        "PendingSpawnTerminalAwait requires a finite startedAt."
                    }
                }
            }
            else -> Unit
        }
    }
}

private fun appendWithdrawAllPendingAcpNativeAsks(
    commits: List<AgentCommit>,
    latestEntries: List<AskUserEntry>,
): List<AgentCommit> {
    val index = commits.indexOfFirst { it is AskUserSnapshot }
    val entries = if (index < 0) latestEntries else (commits[index] as AskUserSnapshot).entries
    val changed = entries.filterNot { it.isPendingAcpNative() }.takeIf { it.size != entries.size } ?: return commits
    val snapshot = AskUserSnapshot(changed)
    return if (index < 0) commits + snapshot else commits.toMutableList().apply { set(index, snapshot) }
}

private data class LegacyPgAcpBatchResolution(
    val commits: List<AgentCommit>,
    val clearCursor: Boolean,
)

private fun JdbcTransaction.resolveLegacyPgAcpBatchInTx(
    agentId: AgentId,
    commits: List<AgentCommit>,
    schema: PostgresAcpCursorSchema?,
): LegacyPgAcpBatchResolution {
    val sqlAgentId = agentId.value
    if (commits.any { it is IndexEvent.Steer.TurnAborted }) {
        return LegacyPgAcpBatchResolution(
            commits = appendWithdrawAllPendingAcpNativeAsks(commits, latestAskUserEntries(sqlAgentId)),
            clearCursor = schema != null,
        )
    }
    if (schema == null) return LegacyPgAcpBatchResolution(commits, clearCursor = false)
    val invalidation = commits.filterIsInstance<Continuation.Invalid>().lastOrNull()
    if (invalidation != null) {
        val cursor = readAcpCursorInTx(agentId, schema, forUpdate = true)
        val adjusted = if (cursor != null) {
            val effect = if (invalidation.reason == SwitchLlmInvalidationReason) {
                AcpNativeAskBatchEffect.Unbind(cursor.externalSessionId)
            } else {
                AcpNativeAskBatchEffect.Withdraw(cursor.externalSessionId)
            }
            applyAcpNativeAskBatchEffect(commits, effect, latestAskUserEntries(sqlAgentId))
        } else if (invalidation.reason == SwitchLlmInvalidationReason) {
            commits
        } else {
            appendWithdrawAllPendingAcpNativeAsks(commits, latestAskUserEntries(sqlAgentId))
        }
        return LegacyPgAcpBatchResolution(adjusted, clearCursor = true)
    }
    if (commits.any { it is Completed.Failure } && readAcpCursorInTx(agentId, schema, forUpdate = true) == null) {
        return LegacyPgAcpBatchResolution(
            commits = appendWithdrawAllPendingAcpNativeAsks(commits, latestAskUserEntries(sqlAgentId)),
            clearCursor = false,
        )
    }
    return LegacyPgAcpBatchResolution(commits, clearCursor = false)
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
    if (pendingSnapshot != null) {
        validateTerminalPendingSnapshotTransition(
            previous = { previous },
            next = pendingSnapshot.items,
            commitTimestamp = normalizedTimestamp,
            compareTimestampMicros = true,
        )
    }
    val selectedCompletion = if (publishCompletion) validatedBatch.selectEffectiveCompletion() else null

    fun persistCommitsAndMetadata(batch: List<AgentCommit>) {
        val resolvedSourceIds = resolvePostgresBatchSourceEventIds(
            sqlAgentId, batch, explicitSourceEventIds, checkedSourceEventIds, knownCommittedSourceEventIds,
        )
        val encoded = batch.map {
            val publicCommit = if (it is Snapshot.PendingTools) Snapshot.PendingTools(it.items.publicPending()) else it
            it.commitType.wireName to publicCommit.encodePayloadJson(OpenAiJsonCodec)
        }
        val jdbc = connection.connection as Connection
        val physicalCommitsTable = qualifiedPhysicalAgentCommits(jdbc.requirePhysicalSchema())
        val pgTimestamp = normalizedTimestamp.toJavaInstant().atOffset(ZoneOffset.UTC)
        jdbc.prepareStatement(
            """
            INSERT INTO $physicalCommitsTable (
                agent_id, commit_index, part_index, commit_type, created_at, payload, source_event_id
            ) VALUES (?, ?, ?, ?, ?, ?::jsonb, ?)
            """.trimIndent(),
        ).use { stmt ->
            for ((partIndex, entry) in encoded.withIndex()) {
                stmt.setInt(1, sqlAgentId)
                stmt.setLong(2, commitIndex)
                stmt.setInt(3, partIndex)
                stmt.setString(4, entry.first)
                stmt.setObject(5, pgTimestamp)
                stmt.setString(6, entry.second)
                val sourceId = resolvedSourceIds[partIndex]
                if (sourceId != null) {
                    stmt.setString(7, sourceId)
                } else {
                    stmt.setNull(7, Types.VARCHAR)
                }
                stmt.addBatch()
            }
            stmt.executeBatch()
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
        touchAgentTimestampsV34InTx(locked.agentId, commitIndex, normalizedTimestamp)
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
        projectionWrite = true,
    )
}

/**
 * Outcome of sealing one issued PostgreSQL turn, including optional Level 3 ask withdrawal head
 * and the same-lock §3.4 `cancelling_handoff_pending` pre-seal disposition.
 */
public data class AgentTurnSettlement(
    public val stopped: Boolean,
    public val updatedHead: TimelineHead? = null,
    public val withdrawnAcpNativeAsks: Boolean = false,
    public val isSubagent: Boolean = false,
    public val handoffDecision: PreSealHandoffDecision = PreSealHandoffDecision.IgnoreClockMismatch,
    public val cancellingHandoffPending: Boolean = false,
)

private fun JdbcTransaction.readLockedCancellingHandoffPending(agentId: AgentId): Boolean =
    (connection.connection as Connection).prepareStatement(
        "SELECT cancelling_handoff_pending FROM agents WHERE agent_id = ?",
    ).use { stmt ->
        stmt.setInt(1, agentId.value)
        stmt.executeQuery().use { rs ->
            check(rs.next()) { "Missing locked Agent $agentId when reading cancelling_handoff_pending." }
            val pending = rs.getBoolean(1)
            check(!rs.wasNull()) { "agents.cancelling_handoff_pending returned NULL for $agentId." }
            pending
        }
    }

private fun JdbcTransaction.readLockedCommittedPgTurn(locked: LockedAgentMetadata): CommittedPgTurn =
    CommittedPgTurn(
        turnClock = locked.turnClock,
        turnOpen = locked.turnOpen,
        cancellingHandoffPending = readLockedCancellingHandoffPending(locked.agentId),
    )

private fun JdbcTransaction.clearCancellingHandoffPendingForTurnInTx(
    locked: LockedAgentMetadata,
    turnClock: TurnClock,
) {
    require(turnClock.value > 0L && locked.turnClock == turnClock) {
        "Cannot clear cancelling_handoff_pending for mismatched or non-positive turnClock " +
            "(expected=${turnClock.value}, locked=${locked.turnClock.value}, agent=${locked.agentId})."
    }
    val jdbc = connection.connection as Connection
    jdbc.prepareStatement(
        """
        UPDATE agents
        SET cancelling_handoff_pending = FALSE
        WHERE agent_id = ?
          AND turn_clock = ?
          AND cancelling_handoff_pending
        """.trimIndent(),
    ).use { stmt ->
        stmt.setInt(1, locked.agentId.value)
        stmt.setLong(2, turnClock.value)
        stmt.executeUpdate()
    }
}

private fun JdbcTransaction.findMatchingFailureReceiptCommitIndexInTx(
    locked: LockedAgentMetadata,
    turnClock: TurnClock,
): Long? {
    if (turnClock.value <= 0L) return null
    val receiptId = turnFailureReceiptSourceEventId(locked.revertClock, turnClock)
    val existing = queryCommittedSourceRowByEventId(locked.agentId.value, receiptId) ?: return null
    if (existing.index <= 0L || existing.wireType != CommitType.CompletedFailure.wireName) return null
    val validFailure = try {
        CommitType.CompletedFailure.decodePayloadJson(existing.payloadJson, OpenAiJsonCodec) is Completed.Failure
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }
    return if (validFailure) existing.index else null
}

private fun JdbcTransaction.findLatestCompletedSuccessCommitIndexInTx(
    locked: LockedAgentMetadata,
): MainTrackCommitIndex? {
    val jdbc = connection.connection as Connection
    return jdbc.prepareStatement(
        "SELECT state_index, state_type, pending_payload FROM agent_history_position(?, 9223372036854775807)",
    ).use { stmt ->
        stmt.setInt(1, locked.agentId.value)
        stmt.executeQuery().use { rs ->
            if (!rs.next()) return@use null
            val pendingEmpty = try {
                rs.effectivePending().isEmpty()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return@use null
            }
            if (!pendingEmpty) return@use null
            val stateType = try {
                rs.getString("state_type")?.let(CommitType::fromWireName)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return@use null
            }
            if (stateType?.atSafePoint() != CommitType.CompletedSuccess) return@use null
            rs.getLong("state_index").takeUnless { rs.wasNull() }?.takeIf { it > 0L }
        }
    }
}

private fun JdbcTransaction.hasProvenSuccessWonInTx(
    locked: LockedAgentMetadata,
    workBoundary: TurnWorkBoundary?,
): Boolean {
    if (workBoundary == null) return false
    val successCommitIndex = findLatestCompletedSuccessCommitIndexInTx(locked) ?: return false
    return isTurnSuccessAfterBoundary(
        workBoundary = workBoundary,
        currentRevertClock = locked.revertClock,
        successCommitIndex = successCommitIndex,
    )
}

private fun JdbcTransaction.evaluatePreSealHandoffDecisionInTx(
    locked: LockedAgentMetadata,
    turnClock: TurnClock,
    currentHandoffPending: Boolean,
    isCancelling: Boolean,
    workBoundary: TurnWorkBoundary?,
): PreSealHandoffDecision {
    if (turnClock.value <= 0L || locked.turnClock != turnClock) {
        return PreSealHandoffDecision.IgnoreClockMismatch
    }
    // Pre-seal never clears an already-pending handoff flag; dedicated settlement / recovery clears it (§3.4–3.5).
    if (currentHandoffPending) {
        return PreSealHandoffDecision.SealWithHandoffPending
    }
    if (!isCancelling) {
        return PreSealHandoffDecision.SealWithoutHandoff
    }
    val hasMatchingFailureReceipt = findMatchingFailureReceiptCommitIndexInTx(locked, turnClock) != null
    val hasProvenSuccessWon = if (hasMatchingFailureReceipt) {
        false
    } else {
        hasProvenSuccessWonInTx(locked, workBoundary)
    }
    return decidePreSealCancellingHandoff(
        lockedTurnClock = locked.turnClock,
        targetTurnClock = turnClock,
        isCancelling = true,
        hasMatchingFailureReceipt = hasMatchingFailureReceipt,
        hasProvenSuccessWon = hasProvenSuccessWon,
        currentHandoffPending = false,
    )
}

/**
 * Seals issued PostgreSQL [turnClock] under the agent's `NoKeyUpdate` lock and atomically decides
 * `agents.cancelling_handoff_pending` per §3.4 using explicit [isCancelling] and [workBoundary].
 *
 * Never defaults an expired `Cancelling` handoff to `false` and never clears an already-pending
 * handoff obligation during pre-seal; transitioning `turn_status` to `'parked'` alone does not
 * authorize public `Idle`.
 */
public suspend fun PostgresDatabase.settleAgentStopWithHead(
    agentId: AgentId,
    turnClock: TurnClock,
    isCancelling: Boolean,
    workBoundary: TurnWorkBoundary?,
    projectionWriteSink: AgentProjectionWriteSink? = null,
    acpCursorSchema: PostgresAcpCursorSchema? = DefaultPostgresAcpCursorSchema,
): AgentTurnSettlement = suspendTransactionRetryingDrift(
    isolationSql = PostgresTransactionIsolation.ReadCommitted.sqlClause,
) {
    val locked = lockSingleAgentInTree(agentId, RowLockMode.NoKeyUpdate)
        ?: return@suspendTransactionRetryingDrift AgentTurnSettlement(stopped = false)
    val committedTurn = readLockedCommittedPgTurn(locked)
    if (turnClock.value <= 0L || locked.turnClock != turnClock) {
        return@suspendTransactionRetryingDrift AgentTurnSettlement(
            stopped = false,
            isSubagent = !locked.isRoot,
            handoffDecision = PreSealHandoffDecision.IgnoreClockMismatch,
            cancellingHandoffPending = committedTurn.cancellingHandoffPending,
        )
    }
    val decision = evaluatePreSealHandoffDecisionInTx(
        locked = locked,
        turnClock = turnClock,
        currentHandoffPending = committedTurn.cancellingHandoffPending,
        isCancelling = isCancelling,
        workBoundary = workBoundary,
    )
    if (locked.turnStatus == TurnStatus.Parked) {
        val markHandoffPending = !committedTurn.cancellingHandoffPending &&
            decision == PreSealHandoffDecision.SealWithHandoffPending
        if (markHandoffPending) {
            setCancellingHandoffPending(agentId, pending = true)
        }
        return@suspendTransactionRetryingDrift AgentTurnSettlement(
            stopped = false,
            isSubagent = !locked.isRoot,
            handoffDecision = decision,
            cancellingHandoffPending = committedTurn.cancellingHandoffPending || markHandoffPending,
        )
    }
    val before = captureAgentDurableSnapshot(agentId)
    val settlement = settleCurrentTurnInTx(
        locked = locked,
        turnClock = turnClock,
        currentHandoffPending = committedTurn.cancellingHandoffPending,
        handoffDecision = decision,
        targetStatus = TurnStatus.Parked,
        acpCursorSchema = acpCursorSchema,
    )
    if (settlement.withdrawnAcpNativeAsks) {
        settleAndDispatchAgentProjectionInTx(
            database = this@settleAgentStopWithHead,
            agentId = agentId,
            before = before,
            explicitSink = projectionWriteSink,
        )
    }
    settlement
}

public suspend fun PostgresDatabase.settleAgentStop(
    agentId: AgentId,
    turnClock: TurnClock,
    isCancelling: Boolean,
    workBoundary: TurnWorkBoundary?,
    projectionWriteSink: AgentProjectionWriteSink? = null,
    acpCursorSchema: PostgresAcpCursorSchema? = DefaultPostgresAcpCursorSchema,
): Boolean = settleAgentStopWithHead(
    agentId = agentId,
    turnClock = turnClock,
    isCancelling = isCancelling,
    workBoundary = workBoundary,
    projectionWriteSink = projectionWriteSink,
    acpCursorSchema = acpCursorSchema,
).stopped

private fun JdbcTransaction.settleCurrentTurnInTx(
    locked: LockedAgentMetadata,
    turnClock: TurnClock,
    currentHandoffPending: Boolean,
    handoffDecision: PreSealHandoffDecision,
    targetStatus: TurnStatus = TurnStatus.Parked,
    acpCursorSchema: PostgresAcpCursorSchema? = DefaultPostgresAcpCursorSchema,
): AgentTurnSettlement {
    require(targetStatus != TurnStatus.Open) { "settleCurrentTurnInTx targetStatus must be Parked or Interrupted." }
    if (turnClock.value <= 0L || locked.turnClock != turnClock) {
        return AgentTurnSettlement(
            stopped = false,
            isSubagent = !locked.isRoot,
            handoffDecision = PreSealHandoffDecision.IgnoreClockMismatch,
            cancellingHandoffPending = currentHandoffPending,
        )
    }
    val illegalTransition = when (targetStatus) {
        TurnStatus.Interrupted -> locked.turnStatus != TurnStatus.Open || currentHandoffPending
        TurnStatus.Parked -> locked.turnStatus == TurnStatus.Parked
        TurnStatus.Open -> true
    }
    if (illegalTransition) {
        return AgentTurnSettlement(
            stopped = false,
            isSubagent = !locked.isRoot,
            handoffDecision = handoffDecision,
            cancellingHandoffPending = currentHandoffPending,
        )
    }
    val nextHandoffPending = currentHandoffPending ||
        (targetStatus == TurnStatus.Parked && handoffDecision == PreSealHandoffDecision.SealWithHandoffPending)
    val jdbc = connection.connection as Connection
    val updateSql = when {
        targetStatus == TurnStatus.Interrupted ->
            "UPDATE agents SET turn_status = '${TurnStatus.Interrupted.wireName}' " +
                "WHERE agent_id = ? AND turn_clock = ? AND turn_status = '${TurnStatus.Open.wireName}' " +
                "AND NOT cancelling_handoff_pending RETURNING tenant_id"
        nextHandoffPending && !currentHandoffPending ->
            "UPDATE agents SET turn_status = '${TurnStatus.Parked.wireName}', cancelling_handoff_pending = TRUE " +
                "WHERE agent_id = ? AND turn_clock = ? AND turn_status <> '${TurnStatus.Parked.wireName}' RETURNING tenant_id"
        else ->
            "UPDATE agents SET turn_status = '${TurnStatus.Parked.wireName}' " +
                "WHERE agent_id = ? AND turn_clock = ? AND turn_status <> '${TurnStatus.Parked.wireName}' RETURNING tenant_id"
    }
    val tenant = jdbc.prepareStatement(updateSql).use { stmt ->
        stmt.setInt(1, locked.agentId.value)
        stmt.setLong(2, turnClock.value)
        stmt.executeQuery().use { rows ->
            if (!rows.next()) {
                return AgentTurnSettlement(
                    stopped = false,
                    isSubagent = !locked.isRoot,
                    handoffDecision = handoffDecision,
                    cancellingHandoffPending = currentHandoffPending,
                )
            }
            TenantId(rows.getString(1))
        }
    }
    var updatedHead: TimelineHead? = null
    var withdrawn = false
    val sqlAgentId = locked.agentId.value
    if (acpCursorSchema != null && readAcpCursorInTx(locked.agentId, acpCursorSchema, forUpdate = true) == null) {
        val latestEntries = latestAskUserEntries(sqlAgentId)
        val filtered = latestEntries.filterNot { it.isPendingAcpNative() }.takeIf { it.size != latestEntries.size }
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
    // Level 3 Snapshot.AskUser above must commit/run before Level 4 AgentStopped emission.
    val stopped = if (targetStatus == TurnStatus.Parked) {
        emitAgentStoppedInTx(tenant, locked, turnClock, pgClockTimestamp())
    } else {
        true
    }
    return AgentTurnSettlement(
        stopped = stopped,
        updatedHead = updatedHead,
        withdrawnAcpNativeAsks = withdrawn,
        isSubagent = !locked.isRoot,
        handoffDecision = handoffDecision,
        cancellingHandoffPending = nextHandoffPending,
    )
}

/** Finds issued turns whose current stop fact has not yet been recorded (`turn_status <> 'parked'`). */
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
            WHERE turn_status <> '${TurnStatus.Parked.wireName}'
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

/**
 * Bounded ascending-`agent_id` keyset scan over `WHERE cancelling_handoff_pending` hitting partial
 * index `idx_agents_cancelling_handoff` independently of [scanUnclosedTurnAgents] and without
 * scanning cold history (§2.1, §3.5).
 *
 * Enforces caller authorization and tenant isolation via [agentScopeSql] when a `UserContext` is
 * bound (`currentUserOrNull()`); background system recovery runs without a user context, excludes
 * deleting owners/tenants, and returns explicit `(tenantId, ownerUserId, status)` facts.
 */
public suspend fun PostgresDatabase.scanCancellingHandoffAgents(
    limit: Int = 100,
    afterAgentId: AgentId? = null,
    tenantId: TenantId? = null,
    dispatcher: CoroutineDispatcher = ioDispatcher,
): CancellingHandoffScanPage {
    require(limit in 1..CancellingHandoffScanMaxLimit) {
        "scanCancellingHandoffAgents limit must be in 1..$CancellingHandoffScanMaxLimit, got $limit."
    }
    val caller = currentUserOrNull()
    if (caller != null && tenantId != null) {
        require(tenantId == caller.tenantId) {
            "Requested tenantId does not match caller tenant."
        }
    }
    val effectiveTenantId = caller?.tenantId ?: tenantId
    return suspendTransaction(dispatcher) {
        val jdbc = connection.connection as Connection
        val sql = if (caller != null) {
            """
            SELECT a.agent_id,
                   a.tenant_id,
                   a.owner_user_id,
                   a.revert_clock,
                   a.turn_clock,
                   a.turn_status,
                   a.cancelling_handoff_pending
            FROM agents a
            WHERE a.cancelling_handoff_pending
              AND a.agent_id > ?
              AND ${agentScopeSql("a")}
            ORDER BY a.agent_id ASC
            LIMIT ?
            """.trimIndent()
        } else {
            val tenantFilter = if (effectiveTenantId != null) "\n              AND a.tenant_id = ?" else ""
            """
            SELECT a.agent_id,
                   a.tenant_id,
                   a.owner_user_id,
                   a.revert_clock,
                   a.turn_clock,
                   a.turn_status,
                   a.cancelling_handoff_pending
            FROM agents a
            JOIN tenants t
              ON t.tenant_id = a.tenant_id
             AND t.deleting_at IS NULL
            JOIN users u
              ON u.tenant_id = a.tenant_id
             AND u.user_id = a.owner_user_id
             AND u.deleting_at IS NULL
            WHERE a.cancelling_handoff_pending
              AND a.agent_id > ?$tenantFilter
            ORDER BY a.agent_id ASC
            LIMIT ?
            """.trimIndent()
        }
        jdbc.prepareStatement(sql).use { stmt ->
            var param = 1
            stmt.setInt(param++, afterAgentId?.value ?: Int.MIN_VALUE)
            if (caller != null) {
                param = stmt.bindAgentScope(param, AgentAction.Control)
            } else if (effectiveTenantId != null) {
                stmt.setString(param++, effectiveTenantId.value)
            }
            stmt.setInt(param, limit + 1)
            stmt.executeQuery().use { rs ->
                val collected = ArrayList<CancellingHandoffAgentRow>(limit + 1)
                while (rs.next()) {
                    val rawAgentId = rs.getInt(1)
                    check(!rs.wasNull()) { "agents.agent_id returned NULL during cancelling handoff scan." }
                    val rowAgentId = AgentId(rawAgentId)
                    val rowTenant = checkNotNull(rs.getString(2)) {
                        "agents.tenant_id returned NULL for agent $rawAgentId."
                    }
                    val rowOwner = checkNotNull(rs.getString(3)) {
                        "agents.owner_user_id returned NULL for agent $rawAgentId."
                    }
                    val revertClock = rs.getLong(4)
                    check(!rs.wasNull()) { "agents.revert_clock returned NULL for agent $rawAgentId." }
                    val turnClock = rs.getLong(5)
                    check(!rs.wasNull()) { "agents.turn_clock returned NULL for agent $rawAgentId." }
                    val turnStatus = parsePostgresTurnStatus(rs.getString(6), TurnClock(turnClock), rowAgentId)
                    val handoffPending = rs.getBoolean(7)
                    check(!rs.wasNull()) { "agents.cancelling_handoff_pending returned NULL for agent $rawAgentId." }
                    collected.add(
                        CancellingHandoffAgentRow(
                            agentId = rowAgentId,
                            tenantId = TenantId(rowTenant),
                            ownerUserId = UserId(rowOwner),
                            status = TurnHandoffStatus(
                                revertClock = RevertClock(revertClock),
                                turnClock = TurnClock(turnClock),
                                turnOpen = turnStatus != TurnStatus.Parked,
                                cancellingHandoffPending = handoffPending,
                            ),
                        ),
                    )
                }
                val hasMore = collected.size > limit
                val rows = if (hasMore) collected.subList(0, limit).toList() else collected
                CancellingHandoffScanPage(rows = rows, hasMore = hasMore)
            }
        }
    }
}

/**
 * §3.5 step 5 locked receipt-verified recovery entry point for a PG `cancelling_handoff_pending`
 * agent whose Redis live turn, retained state, and Watchdog claim have been independently proven
 * empty (e.g. after Redis AOF loss or run-generation change).
 *
 * Enforces §2.3 lock order (membership `FOR SHARE OF u` -> shared tree lock -> `agents(agentId)
 * FOR NO KEY UPDATE`), verifies exact `(expectedRevertClock, expectedTurnClock)`, checks for a
 * real committed `Completed.Failure` row carrying
 * `source_event_id == "turn-failure:<expectedRevertClock>:<expectedTurnClock>"`, re-verifies Redis
 * absence via [verifyRedisRetainedAbsent] before mutating, and only then conditionally clears
 * `cancelling_handoff_pending = false` for `turn_clock = expectedTurnClock` without appending
 * history, emitting completion events, or advancing `durable_version`. Empty Redis alone or
 * `turn_status == 'parked'` never clears the flag.
 */
public suspend fun PostgresDatabase.recoverMissingRetainedCancellingHandoff(
    agentId: AgentId,
    expectedRevertClock: RevertClock,
    expectedTurnClock: TurnClock,
    expectedTenantId: TenantId? = null,
    dispatcher: CoroutineDispatcher = ioDispatcher,
    verifyRedisRetainedAbsent: suspend () -> Boolean,
): MissingRetainedHandoffRecoveryResult {
    require(expectedTurnClock.value > 0L) {
        "recoverMissingRetainedCancellingHandoff requires positive expectedTurnClock, got ${expectedTurnClock.value}."
    }
    val caller = currentUserOrNull()
    if (caller != null && expectedTenantId != null) {
        require(expectedTenantId == caller.tenantId) {
            "Requested expectedTenantId does not match caller tenant."
        }
    }
    val maxDriftAttempts = 16
    var lastDrift: LockOrderDriftException? = null
    repeat(maxDriftAttempts) {
        currentCoroutineContext().ensureActive()
        try {
            return withCancelableLogicalTransaction(
                dispatcher = dispatcher,
                isolation = PostgresTransactionIsolation.ReadCommitted,
                autoCommitAfterPrepare = false,
                prepare = prepare@{ jdbc ->
                    val expectedOwnerTenant = if (caller != null) {
                        val allowedOwner = jdbc.lockAgentAccess(agentId, AgentAction.Control)
                            ?: return@prepare MissingRetainedHandoffRecoveryResult.NotAccessible to null
                        allowedOwner.tenantId
                    } else {
                        val activeOwner = jdbc.activeAgentOwner(agentId, lock = true)
                            ?: return@prepare MissingRetainedHandoffRecoveryResult.NotAccessible to null
                        if (expectedTenantId != null && activeOwner.tenantId != expectedTenantId) {
                            return@prepare MissingRetainedHandoffRecoveryResult.NotAccessible to null
                        }
                        activeOwner.tenantId
                    }
                    val preRoot = jdbc.lookupRootAgentId(agentId)
                        ?: return@prepare MissingRetainedHandoffRecoveryResult.NotAccessible to null
                    jdbc.acquireSessionTreeSharedLock(preRoot)
                    val lockedRow = jdbc.prepareStatement(
                        """
                        SELECT ${rootAgentIdSql("a.agent_id")},
                               a.tenant_id,
                               a.revert_clock,
                               a.turn_clock,
                               a.turn_status,
                               a.cancelling_handoff_pending
                        FROM agents a
                        WHERE a.agent_id = ?
                        ${RowLockMode.NoKeyUpdate.sqlClause}
                        """.trimIndent(),
                    ).use { stmt ->
                        stmt.setInt(1, agentId.value)
                        stmt.executeQuery().use { rs ->
                            if (!rs.next()) {
                                null
                            } else {
                                val rawRootId = rs.getInt(1)
                                check(!rs.wasNull()) { "Root agent_id returned NULL for locked $agentId." }
                                val rowTenant = TenantId(
                                    checkNotNull(rs.getString(2)) { "agents.tenant_id returned NULL for $agentId." },
                                )
                                val revertClock = rs.getLong(3)
                                check(!rs.wasNull()) { "agents.revert_clock returned NULL for $agentId." }
                                val turnClock = rs.getLong(4)
                                check(!rs.wasNull()) { "agents.turn_clock returned NULL for $agentId." }
                                val turnStatus = parsePostgresTurnStatus(rs.getString(5), TurnClock(turnClock), agentId)
                                val handoffPending = rs.getBoolean(6)
                                check(!rs.wasNull()) {
                                    "agents.cancelling_handoff_pending returned NULL for $agentId."
                                }
                                Triple(
                                    AgentId(rawRootId),
                                    rowTenant,
                                    TurnHandoffStatus(
                                        revertClock = RevertClock(revertClock),
                                        turnClock = TurnClock(turnClock),
                                        turnOpen = turnStatus != TurnStatus.Parked,
                                        cancellingHandoffPending = handoffPending,
                                    ),
                                )
                            }
                        }
                    } ?: return@prepare MissingRetainedHandoffRecoveryResult.NotAccessible to null
                    val (lockedRoot, lockedTenant, status) = lockedRow
                    if (lockedRoot != preRoot) {
                        throw LockOrderDriftException("Agent $agentId root drifted from $preRoot to $lockedRoot.")
                    }
                    val tenantActive = lockedTenant == expectedOwnerTenant && jdbc.prepareStatement(
                        "SELECT 1 FROM tenants WHERE tenant_id = ? AND deleting_at IS NULL",
                    ).use { stmt ->
                        stmt.setString(1, lockedTenant.value)
                        stmt.executeQuery().use { rs -> rs.next() }
                    }
                    if (!tenantActive) {
                        return@prepare MissingRetainedHandoffRecoveryResult.NotAccessible to null
                    }
                    if (status.revertClock != expectedRevertClock || status.turnClock != expectedTurnClock) {
                        return@prepare MissingRetainedHandoffRecoveryResult.ClockMismatch(status) to null
                    }
                    if (!status.cancellingHandoffPending) {
                        return@prepare MissingRetainedHandoffRecoveryResult.AlreadyCleared(
                            revertClock = status.revertClock,
                            turnClock = status.turnClock,
                        ) to null
                    }
                    val receiptId = turnFailureReceiptSourceEventId(status.revertClock, expectedTurnClock)
                    val receiptCommitIndex = jdbc.prepareStatement(
                        """
                        SELECT commit_index, commit_type, payload
                        FROM agent_commits
                        WHERE agent_id = ? AND source_event_id = ?
                        LIMIT 1
                        """.trimIndent(),
                    ).use { stmt ->
                        stmt.setInt(1, agentId.value)
                        stmt.setString(2, receiptId)
                        stmt.executeQuery().use { rs ->
                            if (!rs.next()) {
                                null
                            } else {
                                val index = rs.getLong(1).takeUnless { rs.wasNull() }
                                val wireType = rs.getString(2)
                                val payloadJson = rs.getString(3)
                                if (index == null || index <= 0L ||
                                    wireType != CommitType.CompletedFailure.wireName ||
                                    payloadJson == null
                                ) {
                                    null
                                } else {
                                    val validFailure = try {
                                        CommitType.CompletedFailure.decodePayloadJson(
                                            payloadJson,
                                            OpenAiJsonCodec,
                                        ) is Completed.Failure
                                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                        throw cancelled
                                    } catch (_: Exception) {
                                        false
                                    }
                                    if (validFailure) index else null
                                }
                            }
                        }
                    }
                    val committedTurn = CommittedPgTurn(
                        turnClock = status.turnClock,
                        turnOpen = status.turnOpen,
                        cancellingHandoffPending = status.cancellingHandoffPending,
                    )
                    val decision = evaluateMissingRetainedHandoffRecovery(
                        pg = committedTurn,
                        hasMatchingFailureReceipt = receiptCommitIndex != null,
                    )
                    if (decision != CancellingHandoffSettlement.AlreadySettled || receiptCommitIndex == null) {
                        return@prepare MissingRetainedHandoffRecoveryResult.BlockedUnconfirmed(status) to null
                    }
                    MissingRetainedHandoffRecoveryResult.BlockedUnconfirmed(status) to receiptCommitIndex
                },
                afterPrepare = { jdbc, (immediateResult, receiptCommitIndex) ->
                    if (receiptCommitIndex == null) {
                        jdbc.rollback()
                        immediateResult
                    } else {
                        currentCoroutineContext().ensureActive()
                        if (!verifyRedisRetainedAbsent()) {
                            jdbc.rollback()
                            immediateResult
                        } else {
                            currentCoroutineContext().ensureActive()
                            jdbc.prepareStatement(
                                """
                                UPDATE agents
                                SET cancelling_handoff_pending = FALSE
                                WHERE agent_id = ?
                                  AND turn_clock = ?
                                  AND cancelling_handoff_pending
                                """.trimIndent(),
                            ).use { stmt ->
                                stmt.setInt(1, agentId.value)
                                stmt.setLong(2, expectedTurnClock.value)
                                stmt.executeUpdate()
                            }
                            jdbc.commit()
                            MissingRetainedHandoffRecoveryResult.ClearedByReceipt(
                                revertClock = expectedRevertClock,
                                turnClock = expectedTurnClock,
                                receiptCommitIndex = receiptCommitIndex,
                            )
                        }
                    }
                },
            )
        } catch (drift: LockOrderDriftException) {
            lastDrift = drift
        }
    }
    throw checkNotNull(lastDrift)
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
        database.suspendTransaction(
            isolation = if (expectedRevertClock != null) {
                PostgresTransactionIsolation.RepeatableRead
            } else {
                PostgresTransactionIsolation.Default
            },
            dispatcher = dispatcher,
        ) {
            if (currentUser().tenantId != tenant) throw NoSuchElementException("Missing agent $agentId.")
            requireAccess()
            expectedRevertClock?.let { checkRevertClock(it, readRevertClock()) }
            block()
        }

    suspend fun <T> readRepeatableReadOnly(block: JdbcTransaction.() -> T): T =
        database.suspendTransaction(
            isolation = PostgresTransactionIsolation.RepeatableReadReadOnly,
            dispatcher = dispatcher,
        ) {
            if (currentUser().tenantId != tenant) throw NoSuchElementException("Missing agent $agentId.")
            requireAccess()
            block()
        }
}

/**
 * PostgreSQL-backed [MutableKodexAgentStorage] for one [agentId].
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
    private val projectionWriteSink: AgentProjectionWriteSink? = null,
    private val acpCursorSchema: PostgresAcpCursorSchema? = DefaultPostgresAcpCursorSchema,
    private val reads: StandaloneReads = StandaloneReads(agentId, database, dispatcher, requireAccess),
) : MutableKodexAgentStorage, DynamicEventAgentStorage, KodexAgentStorage by reads {
    public constructor(
        database: PostgresDatabase,
        agentId: AgentId,
        dispatcher: CoroutineDispatcher = database.ioDispatcher,
        requireAccess: () -> Unit = {},
        onHistoryChanged: ((TimelineHead, Set<CommitType>?) -> Unit)? = null,
        onSessionGroupsChanged: (() -> Unit)? = null,
        projectionWriteSink: AgentProjectionWriteSink? = null,
        acpCursorSchema: PostgresAcpCursorSchema? = DefaultPostgresAcpCursorSchema,
    ) : this(
        database = database,
        agentId = agentId.also {
            require(it.value >= 0) { "Agent ID must be non-negative: $it" }
            database.transaction { readTimelineHeadFor(it.value) }
        },
        dispatcher = dispatcher,
        requireAccess = requireAccess,
        onHistoryChanged = onHistoryChanged,
        onSessionGroupsChanged = onSessionGroupsChanged,
        projectionWriteSink = projectionWriteSink,
        acpCursorSchema = acpCursorSchema,
        reads = StandaloneReads(agentId, database, dispatcher, requireAccess),
    )

    public companion object {
        public suspend fun open(
            database: PostgresDatabase,
            agentId: AgentId,
            dispatcher: CoroutineDispatcher = database.ioDispatcher,
            requireAccess: () -> Unit = {},
            onHistoryChanged: ((TimelineHead, Set<CommitType>?) -> Unit)? = null,
            onSessionGroupsChanged: (() -> Unit)? = null,
            projectionWriteSink: AgentProjectionWriteSink? = null,
            acpCursorSchema: PostgresAcpCursorSchema? = DefaultPostgresAcpCursorSchema,
        ): PostgresAgentStorage {
            require(agentId.value >= 0) { "Agent ID must be non-negative: $agentId" }
            database.suspendTransaction(dispatcher) {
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
                projectionWriteSink = projectionWriteSink,
                acpCursorSchema = acpCursorSchema,
            )
        }
    }

    private val sqlAgentId: Int = agentId.value
    private val publishMutex = Mutex()

    private suspend fun <T> writeTimeline(
        lockParentAscending: Boolean = false,
        lockRecipient: Boolean = false,
        callerAction: AgentAction? = null,
        lockForWrite: (JdbcTransaction.() -> LockedAgentMetadata)? = null,
        captureDurableProjection: Boolean = true,
        block: JdbcTransaction.(LockedAgentMetadata) -> WriteOutcome<T>,
    ): T {
        currentCoroutineContext().ensureActive()
        return publishMutex.withLock {
            withContext(NonCancellable) {
                withContext(dispatcher) {
                    requireAccess()
                    val outcome = database.suspendTransactionRetryingDrift(
                        isolationSql = PostgresTransactionIsolation.ReadCommitted.sqlClause,
                    ) {
                        // Both paths lock the recipient before the tree. User writes also lock
                        // the caller, in the same user_id order as membership changes.
                        if (callerAction != null) {
                            if (lockAgentAccess(agentId, callerAction) == null) throw AgentWriteDenied()
                        } else if (lockRecipient) {
                            activeAgentOwner(agentId, lock = true) ?: throw NoSuchElementException("Missing agent $agentId.")
                        }
                        val locked = lockForWrite?.invoke(this) ?: lockSelfInTree(lockParentAscending)
                        val before = if (captureDurableProjection) captureAgentDurableSnapshot(agentId) else null
                        val writeOutcome = block(locked)
                        if (writeOutcome.projectionWrite) {
                            settleAndDispatchAgentProjectionInTx(
                                database = database,
                                agentId = agentId,
                                before = before,
                                explicitSink = projectionWriteSink,
                            )
                        }
                        writeOutcome
                    }
                    outcome.head?.let { head ->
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

    public override suspend fun executionBoundary(): ExecutionBoundary = reads.readRepeatableReadOnly {
        readExecutionBoundaryInTx(agentId)
    }

    public override suspend fun readAcpCursor(expected: ExecutionBoundary): AcpSessionCursor? =
        requireBoundAcpCursorSchema(acpCursorSchema).let { schema ->
            reads.readRepeatableReadOnly {
                val actual = readExecutionBoundaryInTx(agentId)
                requireExecutionBoundaryMatches(expected, actual)
                readAcpCursorInTx(agentId, schema, forUpdate = false)
            }
        }

    public override suspend fun readAcpQuestions(
        expected: ExecutionBoundary,
        cursor: AcpSessionCursor,
    ): AcpQuestionObligations = reads.readRepeatableReadOnly {
        val actual = readExecutionBoundaryInTx(agentId)
        requireExecutionBoundaryMatches(expected, actual)
        readAcpQuestionsInTx(agentId, expected, cursor)
    }

    public override suspend fun takeAcpCursorIfAt(
        expected: ExecutionBoundary,
        cursor: AcpSessionCursor,
        expectedLeaseId: String,
        preReclaim: ManualCompactionPreReclaimSource?,
    ) {
        require(expected.status == TurnStatus.Open) { "takeAcpCursorIfAt requires an Open ExecutionBoundary." }
        require(expectedLeaseId.isNotBlank()) { "expectedLeaseId must not be blank." }
        val schema = requireBoundAcpCursorSchema(acpCursorSchema)
        writeTimeline(lockParentAscending = false, lockRecipient = true) { locked ->
            val actual = readExecutionBoundaryInTx(agentId, locked = locked)
            requireExecutionBoundaryMatches(expected, actual, requireOpen = true)
            val currentCursor = readAcpCursorInTx(agentId, schema, forUpdate = true)
            if (currentCursor != cursor) {
                throw MainTrackFrontierMismatchException(
                    expected.frontier.turnClock,
                    expected.frontier.mainTrackIndex,
                    actual.frontier,
                )
            }
            val obligations = readAcpQuestionsInTx(agentId, expected, cursor)
            if (!obligations.clear) {
                throw AcpNativeAskFenceMismatchException(
                    "Cannot take ACP cursor for '${cursor.externalSessionId}': " +
                        "unanswered=${obligations.unanswered.size}, undelivered=${obligations.undelivered.size}.",
                )
            }
            if (!deleteAcpCursorExactInTx(agentId, cursor, schema)) {
                throw MainTrackFrontierMismatchException(
                    expected.frontier.turnClock,
                    expected.frontier.mainTrackIndex,
                    actual.frontier,
                )
            }
            if (preReclaim == null) {
                WriteOutcome(head = null, result = Unit, publishHead = false)
            } else {
                val orderedPreReclaimIds = manualCompactionPreReclaimSourceIds(preReclaim.commandId).values
                val checkedIds = orderedPreReclaimIds.toSet()
                val committedPreReclaim = queryCommittedSourceEventIds(sqlAgentId, checkedIds)
                val existingConflict = preReclaim.sourceEventId.takeIf { it in committedPreReclaim }
                    ?: orderedPreReclaimIds.firstOrNull { it in committedPreReclaim }
                if (existingConflict != null) {
                    throw DuplicateSourceEventException(existingConflict)
                }
                val preCommits = listOf(Continuation.Invalid(CompactionDetachInvalidationReason))
                val preSources = manualCompactionPreReclaimSourceMap(preCommits, preReclaim)
                val index = nextIndex(expected.head?.commitIndex ?: 0L)
                appendBatch(
                    sqlAgentId = sqlAgentId,
                    locked = locked,
                    commitIndex = index,
                    commits = preCommits,
                    timestamp = pgClockTimestamp(),
                    result = Unit,
                    explicitSourceEventIds = preSources,
                    skipAwaitSync = true,
                    knownPreviousPending = expected.pending.items,
                    checkedSourceEventIds = checkedIds,
                    knownCommittedSourceEventIds = emptySet(),
                )
            }
        }
    }

    public override suspend fun commitExecutionIfAt(write: ExecutionWrite): Long {
        require(write.pendingDrafts == null || write.commits.none { it is Snapshot.PendingTools }) {
            "pendingDrafts cannot be combined with an explicit Snapshot.PendingTools."
        }
        val acpChange = write.acp
        val schema = if (acpChange != null) requireBoundAcpCursorSchema(acpCursorSchema) else null
        val containsCompletion = write.commits.hasEffectiveCompletion()
        val hasPendingAwaits = write.pendingDrafts.orEmpty().any {
            it is PendingToolDraft.Await || (it is PendingToolDraft.Ready && it.record is PendingAwaitRecord)
        }
        val hasPendingSnapshotCommit = write.commits.any { it is Snapshot.PendingTools }
        val settlingSwitch = write.expected.pending.items.isNotEmpty() && write.commits.any { it is KodexAgentSettings }
        val clearingPendingOnCompletion = containsCompletion && write.expected.pending.items.isNotEmpty()
        val lockRecipient = settlingSwitch || clearingPendingOnCompletion || hasPendingSnapshotCommit ||
            hasPendingAwaits || acpChange != null
        return writeTimeline(
            lockParentAscending = containsCompletion,
            lockRecipient = lockRecipient,
        ) { locked ->
            val actual = readExecutionBoundaryInTx(agentId, locked = locked)
            requireExecutionBoundaryMatches(write.expected, actual, requireOpen = true)
            val now = pgClockTimestamp()
            val pendingDrafts = write.pendingDrafts
            val baseCommits = if (pendingDrafts == null) {
                write.commits
            } else {
                write.commits + Snapshot.PendingTools(
                    pendingDrafts.map { draft ->
                        when (draft) {
                            is PendingToolDraft.Ready -> draft.record
                            is PendingToolDraft.Await -> draft.intent.anchor(now)
                        }
                    },
                )
            }
            val withAskEffects = if (acpChange != null && acpChange.questions != AcpNativeAskBatchEffect.None) {
                applyAcpNativeAskBatchEffect(baseCommits, acpChange.questions, latestAskUserEntries(sqlAgentId))
            } else {
                baseCommits
            }
            val persistedPreview = validateCommitBatch(withAskEffects) { actual.pending.items }
            val index = nextIndex(actual.head?.commitIndex ?: 0L)
            if (acpChange != null) {
                applyAcpCursorChangeInTx(
                    agentId = agentId,
                    change = acpChange,
                    maxHead = HistoryPosition(index, persistedPreview.lastIndex),
                    expected = write.expected,
                    actualFrontier = actual.frontier,
                    schema = checkNotNull(schema),
                )
            }
            appendBatch(
                sqlAgentId = sqlAgentId,
                locked = locked,
                commitIndex = index,
                commits = withAskEffects,
                timestamp = now,
                result = index,
                explicitSourceEventIds = write.sourceEventIds,
                publishCompletion = containsCompletion,
                knownPreviousPending = actual.pending.items,
            )
        }
    }

    public override suspend fun reconcileExecution(write: ExecutionWrite): ExecutionWriteResult {
        require(write.pendingDrafts == null || write.commits.none { it is Snapshot.PendingTools }) {
            "pendingDrafts cannot be combined with an explicit Snapshot.PendingTools."
        }
        val acpChange = write.acp
        val schema = if (acpChange != null) requireBoundAcpCursorSchema(acpCursorSchema) else null
        return writeTimeline(lockParentAscending = false, lockRecipient = false, captureDurableProjection = false) { locked ->
            val expected = write.expected
            val actual = readExecutionBoundaryInTx(agentId, locked = locked)
            val outcome: ExecutionWriteResult = when {
                actual.frontier.revertClock != expected.frontier.revertClock -> ExecutionWriteResult.Unknown
                actual.head == expected.head ->
                    if (actual.frontier.mainTrackIndex == expected.frontier.mainTrackIndex &&
                        actual.pending == expected.pending
                    ) ExecutionWriteResult.NotWritten else ExecutionWriteResult.Unknown
                actual.frontier.turnClock != expected.frontier.turnClock -> ExecutionWriteResult.Unknown
                else -> reconcileCommittedCandidateInTx(write, actual, schema)
            }
            WriteOutcome(head = null, result = outcome, publishHead = false, projectionWrite = false)
        }
    }

    private fun JdbcTransaction.reconcileCommittedCandidateInTx(
        write: ExecutionWrite,
        actual: ExecutionBoundary,
        schema: PostgresAcpCursorSchema?,
    ): ExecutionWriteResult {
        val expected = write.expected
        val expectedHeadIndex = expected.head?.commitIndex ?: 0L
        if ((actual.head?.commitIndex ?: 0L) <= expectedHeadIndex) return ExecutionWriteResult.Unknown
        if (headPositionAtInTx(sqlAgentId, expectedHeadIndex) != expected.head ||
            mainTrackIndexAtInTx(sqlAgentId, expectedHeadIndex) != expected.frontier.mainTrackIndex ||
            pendingBoundaryAtInTx(sqlAgentId, expectedHeadIndex) != expected.pending
        ) {
            return ExecutionWriteResult.Unknown
        }
        val candidateIndex = expectedHeadIndex + 1L
        val candidateRows = readCommitGroupWithSourcesInTx(sqlAgentId, candidateIndex)
        if (candidateRows.isEmpty()) return ExecutionWriteResult.Unknown
        val candidateTimestamp = candidateRows.first().createdAt
        val pendingDrafts = write.pendingDrafts
        val baseCommits = if (pendingDrafts == null) {
            write.commits
        } else {
            write.commits + Snapshot.PendingTools(
                pendingDrafts.map { draft ->
                    when (draft) {
                        is PendingToolDraft.Ready -> draft.record
                        is PendingToolDraft.Await -> draft.intent.anchor(candidateTimestamp)
                    }
                },
            )
        }
        val acpChange = write.acp
        val withAskEffects = if (acpChange != null && acpChange.questions != AcpNativeAskBatchEffect.None) {
            applyAcpNativeAskBatchEffect(baseCommits, acpChange.questions, latestAskUserEntriesAt(sqlAgentId, expectedHeadIndex))
        } else {
            baseCommits
        }
        val expectedPersisted = try {
            validateCommitBatch(withAskEffects) { expected.pending.items }
        } catch (_: IllegalArgumentException) {
            null
        }
        val inferSource: (AgentCommit) -> InferredSourceCandidate? = { commit ->
            inferTerminalExitSource(commit) { ref -> "event:${DynamicEventId.Exited(ref).encode()}:$sqlAgentId" }
        }
        val expectedSources = expectedPersisted?.let { persisted ->
            try {
                val candidates = collectBatchSourceEventIdCandidates(persisted, write.sourceEventIds, inferSource)
                if (candidates.isEmpty()) emptyMap() else resolveBatchSourceEventIds(
                    commits = persisted,
                    explicitSourceEventIds = write.sourceEventIds,
                    committedSourceEventIds = queryCommittedSourceEventIdsThrough(sqlAgentId, expectedHeadIndex, candidates),
                    inferSource = inferSource,
                )
            } catch (_: DuplicateSourceEventException) {
                null
            }
        }
        val actualSources = buildMap {
            for (row in candidateRows) {
                row.sourceEventId?.let { put(row.partIndex, it) }
            }
        }
        val groupMatches = expectedPersisted != null &&
            expectedSources != null &&
            candidateRows.size == expectedPersisted.size &&
            actualSources == expectedSources &&
            expectedPersisted.indices.all { partIndex ->
                val row = candidateRows[partIndex]
                val expectedCommit = expectedPersisted[partIndex]
                if (row.partIndex != partIndex || row.wireType != expectedCommit.commitType.wireName) {
                    false
                } else {
                    val actualCommit = expectedCommit.commitType.decodePayloadJson(row.payloadJson, OpenAiJsonCodec)
                    if (expectedCommit is Snapshot.PendingTools && actualCommit is Snapshot.PendingTools) {
                        pendingSnapshotMatchesStoredInTx(sqlAgentId, candidateIndex, partIndex, expectedCommit, actualCommit)
                    } else {
                        actualCommit == normalizePgCommitForComparison(expectedCommit)
                    }
                }
            }
        if (groupMatches) {
            if (acpChange == null) return ExecutionWriteResult.Written(candidateIndex)
            val candidateHead = HistoryPosition(candidateIndex, candidateRows.last().partIndex)
            if (actual.head == candidateHead || actual.frontier.mainTrackIndex == mainTrackIndexAtInTx(sqlAgentId, candidateIndex)) {
                val currentK = readAcpCursorInTx(agentId, checkNotNull(schema), forUpdate = true)
                return if (currentK == acpChange.replacement) {
                    ExecutionWriteResult.Written(candidateIndex)
                } else {
                    ExecutionWriteResult.Unknown
                }
            }
            return if (write.sourceEventIds.isNotEmpty()) {
                ExecutionWriteResult.Written(candidateIndex)
            } else {
                ExecutionWriteResult.Unknown
            }
        }
        if (write.sourceEventIds.isNotEmpty() &&
            queryCommittedSourceEventIds(sqlAgentId, write.sourceEventIds.values.toSet()).isNotEmpty()
        ) {
            return ExecutionWriteResult.Unknown
        }
        return ExecutionWriteResult.NotWritten
    }

    public override suspend fun sealTurnIfAt(
        expected: ExecutionBoundary,
        target: TurnStatus,
    ): Boolean {
        require(target != TurnStatus.Open) { "sealTurnIfAt target must be Parked or Interrupted." }
        return writeTimeline(lockParentAscending = false, lockRecipient = false) { locked ->
            val actual = readExecutionBoundaryInTx(agentId, locked = locked)
            if (actual != expected || readLockedCancellingHandoffPending(agentId)) {
                return@writeTimeline WriteOutcome(
                    head = null,
                    result = false,
                    publishHead = false,
                    projectionWrite = false,
                )
            }
            val legalTransition = when (expected.status) {
                TurnStatus.Open -> true
                TurnStatus.Interrupted -> target == TurnStatus.Parked
                TurnStatus.Parked -> false
            }
            if (!legalTransition) {
                return@writeTimeline WriteOutcome(
                    head = null,
                    result = false,
                    publishHead = false,
                    projectionWrite = false,
                )
            }
            val settlement = settleCurrentTurnInTx(
                locked = locked,
                turnClock = expected.frontier.turnClock,
                currentHandoffPending = false,
                handoffDecision = PreSealHandoffDecision.SealWithoutHandoff,
                targetStatus = target,
                acpCursorSchema = acpCursorSchema,
            )
            WriteOutcome(
                head = settlement.updatedHead,
                result = settlement.stopped,
                catalogChanged = settlement.withdrawnAcpNativeAsks && locked.isRoot,
                changedTypes = if (settlement.withdrawnAcpNativeAsks) setOf(CommitType.SnapshotAskUser) else null,
                publishHead = settlement.updatedHead != null,
                projectionWrite = settlement.withdrawnAcpNativeAsks,
            )
        }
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
        val committedTurn = readLockedCommittedPgTurn(locked)
        if (!committedTurn.allowsBeginTurn) {
            throw TurnRecoveryPendingException(
                "Agent $agentId has an unsettled cancelling handoff obligation for turn ${locked.turnClock.value}.",
            )
        }

        if (locked.turnClock.value == Long.MAX_VALUE) {
            throw DynamicEventException(DynamicEventErrorCode.GenerationExhausted, "Agent $agentId turn_clock is exhausted.")
        }
        verifyLease?.invoke()
        // Settle the prior non-parked turn (including Level 3 K-empty ask withdrawal) before Level 4 resetCompletion.
        val settlement = settleCurrentTurnInTx(
            locked = locked,
            turnClock = locked.turnClock,
            currentHandoffPending = false,
            handoffDecision = PreSealHandoffDecision.SealWithoutHandoff,
            targetStatus = TurnStatus.Parked,
            acpCursorSchema = acpCursorSchema,
        )
        PostgresEventLedger(this).resetCompletion(agentId)
        val nextTurn = locked.turnClock.value + 1L
        jdbc.prepareStatement(
            "UPDATE agents SET turn_clock = ?, turn_status = '${TurnStatus.Open.wireName}' WHERE agent_id = ? AND NOT cancelling_handoff_pending",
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
            projectionWrite = true,
        )
    }

    public override suspend fun stopTurn(turnClock: TurnClock): Boolean = writeTimeline { locked ->
        val committedTurn = readLockedCommittedPgTurn(locked)
        val decision = evaluatePreSealHandoffDecisionInTx(
            locked = locked,
            turnClock = turnClock,
            currentHandoffPending = committedTurn.cancellingHandoffPending,
            isCancelling = false,
            workBoundary = null,
        )
        val settlement = settleCurrentTurnInTx(
            locked = locked,
            turnClock = turnClock,
            currentHandoffPending = committedTurn.cancellingHandoffPending,
            handoffDecision = decision,
            targetStatus = TurnStatus.Parked,
            acpCursorSchema = acpCursorSchema,
        )
        WriteOutcome(
            head = settlement.updatedHead,
            result = settlement.stopped,
            catalogChanged = settlement.withdrawnAcpNativeAsks && locked.isRoot,
            changedTypes = if (settlement.withdrawnAcpNativeAsks) setOf(CommitType.SnapshotAskUser) else null,
            projectionWrite = settlement.withdrawnAcpNativeAsks,
        )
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
            val legacyAcp = resolveLegacyPgAcpBatchInTx(agentId, batch, acpCursorSchema)
            val index = nextIndex(currentHead)
            val outcome = appendBatch(
                sqlAgentId = sqlAgentId,
                locked = locked,
                commitIndex = index,
                commits = legacyAcp.commits,
                timestamp = timestamp,
                result = index,
                explicitSourceEventIds = sourceEventIds,
                publishCompletion = containsCompletion,
            )
            if (legacyAcp.clearCursor) {
                acpCursorSchema?.let { deleteAcpCursorUnconditionalInTx(agentId, it) }
            }
            outcome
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
        acp: AcpCursorChange?,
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
        val schema = if (acp != null) requireBoundAcpCursorSchema(acpCursorSchema) else null
        val containsCompletion = commits.hasEffectiveCompletion()
        val settlingSwitch = pendingFence is ManualCompactionPendingFence.Settle &&
            pendingFence.expected.isNotEmpty() &&
            commits.any { it is KodexAgentSettings }
        return writeTimeline(
            lockParentAscending = containsCompletion,
            lockRecipient = settlingSwitch || commits.any { it is Snapshot.PendingTools } || acp != null,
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
            val actualBoundary = if (acp != null) readExecutionBoundaryInTx(agentId, locked = locked) else null
            val effectiveCommits = if (acp != null && acp.questions != AcpNativeAskBatchEffect.None) {
                applyAcpNativeAskBatchEffect(commits, acp.questions, latestAskUserEntries(sqlAgentId))
            } else {
                commits
            }
            if (effectiveCommits.isEmpty()) {
                if (acp != null) {
                    val boundary = checkNotNull(actualBoundary)
                    applyAcpCursorChangeInTx(
                        agentId = agentId,
                        change = acp,
                        maxHead = boundary.head ?: HistoryPosition(0L, 0),
                        expected = boundary,
                        actualFrontier = boundary.frontier,
                        schema = checkNotNull(schema),
                    )
                }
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
            val index = nextIndex(currentHead)
            val writeOutcome = if (acp != null) {
                val boundary = checkNotNull(actualBoundary)
                val persistedPreview = validateCommitBatch(effectiveCommits) { boundary.pending.items }
                applyAcpCursorChangeInTx(
                    agentId = agentId,
                    change = acp,
                    maxHead = HistoryPosition(index, persistedPreview.lastIndex),
                    expected = boundary,
                    actualFrontier = boundary.frontier,
                    schema = checkNotNull(schema),
                )
                appendBatch(
                    sqlAgentId = sqlAgentId,
                    locked = locked,
                    commitIndex = index,
                    commits = effectiveCommits,
                    timestamp = normalizedTimestamp,
                    result = index,
                    explicitSourceEventIds = sourceEventIds,
                    publishCompletion = containsCompletion,
                )
            } else {
                val legacyAcp = resolveLegacyPgAcpBatchInTx(agentId, effectiveCommits, acpCursorSchema)
                val outcome = appendBatch(
                    sqlAgentId = sqlAgentId,
                    locked = locked,
                    commitIndex = index,
                    commits = legacyAcp.commits,
                    timestamp = normalizedTimestamp,
                    result = index,
                    explicitSourceEventIds = sourceEventIds,
                    publishCompletion = containsCompletion,
                )
                if (legacyAcp.clearCursor) {
                    acpCursorSchema?.let { deleteAcpCursorUnconditionalInTx(agentId, it) }
                }
                outcome
            }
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
                projectionWrite = writeOutcome.projectionWrite,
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
        verifyLease: (() -> Unit)?,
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
            verifyLease?.invoke()
            val clearsCancellingHandoff = turnClock.value > 0L &&
                batch.primarySourceEventId == turnFailureReceiptSourceEventId(revertClock, turnClock)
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
                    if (clearsCancellingHandoff) {
                        clearCancellingHandoffPendingForTurnInTx(locked, turnClock)
                    }
                    WriteOutcome(
                        head = null,
                        result = FailureBatchReceipt.AlreadyCommitted(
                            commitIndex = existing.index,
                            ackableSourceEventIds = plan.ackableSourceEventIds,
                            cancellingHandoffCleared = clearsCancellingHandoff,
                        ),
                        publishHead = false,
                        projectionWrite = false,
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
                    val legacyAcp = resolveLegacyPgAcpBatchInTx(agentId, plan.commits, acpCursorSchema)
                    val index = nextIndex(tailUnsafe(sqlAgentId))
                    val outcome = appendBatchWithResult<FailureBatchReceipt>(
                        sqlAgentId = sqlAgentId,
                        locked = locked,
                        commitIndex = index,
                        commits = legacyAcp.commits,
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
                            cancellingHandoffCleared = clearsCancellingHandoff,
                        )
                    }
                    if (legacyAcp.clearCursor) {
                        acpCursorSchema?.let { deleteAcpCursorUnconditionalInTx(agentId, it) }
                    }
                    if (clearsCancellingHandoff) {
                        clearCancellingHandoffPendingForTurnInTx(locked, turnClock)
                    }
                    outcome
                }
            }
        }
    }

    public override suspend fun settleCancellingHandoffByEvidence(
        turnClock: TurnClock,
        verifyLease: () -> Unit,
        successLowerBoundFor: (RevertClock) -> MainTrackCommitIndex?,
    ): CancellingHandoffSettlementReceipt.NonWrite {
        require(turnClock.value > 0L) {
            "settleCancellingHandoffByEvidence requires a positive turnClock, got ${turnClock.value}."
        }
        return writeTimeline(
            lockParentAscending = false,
            lockRecipient = false,
            captureDurableProjection = false,
        ) { locked ->
            val committedTurn = readLockedCommittedPgTurn(locked)
            if (locked.turnClock != turnClock) {
                return@writeTimeline WriteOutcome(
                    head = null,
                    result = CancellingHandoffSettlementReceipt.Unconfirmed(
                        actualRevertClock = locked.revertClock,
                        actualTurnClock = locked.turnClock,
                        cancellingHandoffPending = committedTurn.cancellingHandoffPending,
                    ),
                    publishHead = false,
                    projectionWrite = false,
                )
            }
            verifyLease()
            val receiptCommitIndex = findMatchingFailureReceiptCommitIndexInTx(locked, turnClock)
            if (receiptCommitIndex != null) {
                clearCancellingHandoffPendingForTurnInTx(locked, turnClock)
                return@writeTimeline WriteOutcome(
                    head = null,
                    result = CancellingHandoffSettlementReceipt.AlreadySettled(
                        revertClock = locked.revertClock,
                        turnClock = turnClock,
                        commitIndex = receiptCommitIndex,
                    ),
                    publishHead = false,
                    projectionWrite = false,
                )
            }
            val lowerBound = successLowerBoundFor(locked.revertClock)
            if (lowerBound != null && lowerBound >= 0L) {
                val successCommitIndex = findLatestCompletedSuccessCommitIndexInTx(locked)
                if (successCommitIndex != null && successCommitIndex > lowerBound) {
                    clearCancellingHandoffPendingForTurnInTx(locked, turnClock)
                    return@writeTimeline WriteOutcome(
                        head = null,
                        result = CancellingHandoffSettlementReceipt.SuccessWon(
                            revertClock = locked.revertClock,
                            turnClock = turnClock,
                            successCommitIndex = successCommitIndex,
                        ),
                        publishHead = false,
                        projectionWrite = false,
                    )
                }
            }
            WriteOutcome(
                head = null,
                result = CancellingHandoffSettlementReceipt.Unconfirmed(
                    actualRevertClock = locked.revertClock,
                    actualTurnClock = locked.turnClock,
                    cancellingHandoffPending = committedTurn.cancellingHandoffPending,
                ),
                publishHead = false,
                projectionWrite = false,
            )
        }
    }

    public override suspend fun currentTurnHandoffStatus(): TurnHandoffStatus = reads.read {
        (connection.connection as Connection).prepareStatement(
            "SELECT revert_clock, turn_clock, turn_status, cancelling_handoff_pending FROM agents WHERE agent_id = ?",
        ).use { stmt ->
            stmt.setInt(1, sqlAgentId)
            stmt.executeQuery().use { rs ->
                check(rs.next()) { "Missing Agent $agentId when reading turn handoff status." }
                val revertClock = rs.getLong(1)
                check(!rs.wasNull()) { "agents.revert_clock returned NULL for $agentId." }
                val turnClock = rs.getLong(2)
                check(!rs.wasNull()) { "agents.turn_clock returned NULL for $agentId." }
                val turnStatus = parsePostgresTurnStatus(rs.getString(3), TurnClock(turnClock), agentId)
                val cancellingHandoffPending = rs.getBoolean(4)
                check(!rs.wasNull()) { "agents.cancelling_handoff_pending returned NULL for $agentId." }
                TurnHandoffStatus(
                    revertClock = RevertClock(revertClock),
                    turnClock = TurnClock(turnClock),
                    turnOpen = turnStatus != TurnStatus.Parked,
                    cancellingHandoffPending = cancellingHandoffPending,
                )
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
    ): BoundPendingSpawnTerminal {
        require(dispatchTicket.isNotBlank()) { "PendingSpawnTerminal dispatchTicket must not be blank." }
        return writeTimeline { locked ->
            checkWriteFrontier(locked, revertClock, turnClock, expectedLeaseId)
            val previous = latestPending()
            val position = previous.indexOf(pending)
            if (position < 0 || (pending.dispatchTicket != null && pending.dispatchTicket != dispatchTicket)) {
                throw PendingRecordMismatchException()
            }
            val existing = previous[position] as PendingSpawnTerminal
            val existingRef = existing.terminalId
            if (existingRef != null) {
                val existingTicket = checkNotNull(existing.dispatchTicket)
                val existingStartedAt = existing.startedAt
                check(existingStartedAt != null && existingStartedAt.isValidTerminalBindingInstant()) {
                    "Persisted bound PendingSpawnTerminal missing valid startedAt for call=${existing.callId} terminal=${existingRef.value}."
                }
                return@writeTimeline WriteOutcome(
                    head = null,
                    result = BoundPendingSpawnTerminal(
                        updatedPending = existing,
                        terminalId = existingRef,
                        dispatchTicket = existingTicket,
                        commitIndex = null,
                    ),
                    publishHead = false,
                )
            }
            val ref = allocateTerminalRef(PostgresAgentTransactions, database.schema, creator = agentId)
            val boundAt = pgClockTimestamp()
            val bound = existing.copy(terminalId = ref, dispatchTicket = dispatchTicket, startedAt = boundAt)
            val updated = previous.toMutableList().apply { this[position] = bound }
            val index = nextIndex(tailUnsafe(sqlAgentId))
            appendBatch(
                sqlAgentId = sqlAgentId,
                locked = locked,
                commitIndex = index,
                commits = listOf(Snapshot.PendingTools(updated)),
                timestamp = boundAt,
                result = BoundPendingSpawnTerminal(bound, ref, dispatchTicket, index),
                knownPreviousPending = previous,
            )
        }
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
        val boundStartedAt = requireNotNull(oldPending.startedAt) {
            "PendingSpawnTerminal must carry persisted startedAt before awaiting."
        }
        require(boundStartedAt.isValidTerminalBindingInstant()) {
            "PendingSpawnTerminal has invalid startedAt for call=${oldPending.callId} terminal=${ref.value}."
        }
        require(startedAt == boundStartedAt) {
            "Await transition must preserve persisted startedAt=$boundStartedAt, got $startedAt."
        }
        return writeTimeline(lockRecipient = true) { locked ->
            checkWriteFrontier(locked, revertClock, turnClock, expectedLeaseId)
            val previous = latestPending()
            val position = previous.indexOf(oldPending)
            if (position < 0) throw PendingRecordMismatchException()
            val existing = previous[position] as PendingSpawnTerminal
            val persistedStartedAt = existing.startedAt
            check(persistedStartedAt != null && persistedStartedAt.isValidTerminalBindingInstant()) {
                "Persisted bound PendingSpawnTerminal missing valid startedAt for call=${existing.callId} terminal=${ref.value}."
            }
            val pgNow = pgClockTimestamp()
            val timeoutAt = (pgNow + timeoutSeconds.seconds).normalizeToPostgresMicros()
            val newPending = PendingSpawnTerminalAwait(
                callId = existing.callId,
                itemId = existing.itemId,
                arguments = existing.arguments,
                terminalId = ref,
                startedAt = persistedStartedAt,
                timeoutAt = timeoutAt,
            )
            val records = previous.toMutableList().apply { this[position] = newPending }
            val index = nextIndex(tailUnsafe(sqlAgentId))
            appendBatch(
                sqlAgentId = sqlAgentId,
                locked = locked,
                commitIndex = index,
                commits = listOf(Snapshot.PendingTools(records)),
                timestamp = pgNow,
                result = TerminalAwaitTransition(index, newPending),
                knownPreviousPending = previous,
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
        val stopped = expectedLeaseId != null && locked.turnClock == turnClock && turnClock.value > 0 && locked.turnStatus != TurnStatus.Open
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
        validateTerminalPendingReplacement(previous[position], newPending, timestamp, compareTimestampMicros = true)
        val records = previous.toMutableList().apply { this[position] = newPending }
        val index = nextIndex(tailUnsafe(sqlAgentId))
        appendBatch(
            sqlAgentId = sqlAgentId,
            locked = locked,
            commitIndex = index,
            commits = listOf(Snapshot.PendingTools(records)),
            timestamp = timestamp,
            result = index,
            knownPreviousPending = previous,
        )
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
            val committedTurn = readLockedCommittedPgTurn(locked)
            if (!committedTurn.allowsClosedNonHandoffWrite) {
                return@writeTimeline WriteOutcome(head = null, result = null)
            }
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

    private fun JdbcTransaction.requireOpenAcpTurnInTx(
        locked: LockedAgentMetadata,
        fence: AcpNativeAskDispatchFence,
    ) {
        checkWriteFrontier(locked, fence.revertClock, fence.turnClock, expectedLeaseId = null)
        if (locked.turnClock.value <= 0L || locked.turnStatus != TurnStatus.Open) {
            throw MainTrackFrontierMismatchException(
                fence.turnClock,
                expectedMainTrackIndex = null,
                actual = MainTrackFrontier(locked.revertClock, locked.turnClock, mainTrackIndex()),
                stopped = locked.turnClock.value > 0L && locked.turnStatus != TurnStatus.Open,
            )
        }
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
        val outcome = appendBatch(
            sqlAgentId = sqlAgentId,
            locked = locked,
            commitIndex = nextIndex(tailUnsafe(sqlAgentId)),
            commits = listOf(AskUserSnapshot(entries + entry)),
            timestamp = normalizedTimestamp,
            result = entry,
            skipAwaitSync = true,
        )
        enqueueSubagentAskInTx(locked, entry.askId, locked.revertClock, normalizedTimestamp)
        val revertClock = locked.revertClock
        val id = entry.askId
        val withdraw: (suspend (Instant) -> Boolean)? = if (deliveryMode == AskUserDeliveryMode.SynchronousCli) {
            { at -> withdrawSynchronousAsk(id, revertClock, at, callerAction = null) }
        } else null
        return WriteOutcome(
            head = outcome.head,
            result = AskUserCreation(entry, true, revertClock, withdraw),
            catalogChanged = outcome.catalogChanged,
            changedTypes = outcome.changedTypes,
            projectionWrite = outcome.projectionWrite,
        )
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
        require(deliveryMode == AskUserDeliveryMode.SteerTurn) {
            "ACP native ask requires SteerTurn delivery mode."
        }
        val schema = requireBoundAcpCursorSchema(acpCursorSchema)
        return writeTimeline(lockParentAscending = true) { locked ->
            expectedRevertClock?.let { checkRevertClock(it, locked.revertClock) }
            requireOpenAcpTurnInTx(locked, acpDispatchFence)
            if (readAcpCursorInTx(agentId, schema, forUpdate = true) != null) {
                throw AcpNativeAskFenceMismatchException(
                    "ACP native ask requires empty K for session '${acpDispatchFence.externalSessionId}'.",
                )
            }
            createAskUserInTx(locked, questions, timestamp, deliveryMode, source)
        }
    }

    public override suspend fun withdrawPendingAcpNativeAsksIfOwned(
        fence: AcpNativeAskDispatchFence,
        timestamp: Instant,
    ): Boolean {
        val schema = requireBoundAcpCursorSchema(acpCursorSchema)
        return writeTimeline(lockParentAscending = false) { locked ->
            requireOpenAcpTurnInTx(locked, fence)
            if (readAcpCursorInTx(agentId, schema, forUpdate = true) != null) {
                return@writeTimeline WriteOutcome(head = null, result = false, publishHead = false)
            }
            val latestEntries = latestAskUserEntries(sqlAgentId)
            val filtered = filterPendingAcpNativeAsks(latestEntries, fence.externalSessionId)
                ?: return@writeTimeline WriteOutcome(head = null, result = false, publishHead = false)
            val index = nextIndex(tailUnsafe(sqlAgentId))
            appendBatch(
                sqlAgentId = sqlAgentId,
                locked = locked,
                commitIndex = index,
                commits = listOf(AskUserSnapshot(filtered)),
                timestamp = timestamp,
                result = true,
                skipAwaitSync = true,
            )
        }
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
            skipAwaitSync = true,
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
        appendBatch(
            sqlAgentId = sqlAgentId,
            locked = locked,
            commitIndex = nextIndex(tailUnsafe(sqlAgentId)),
            commits = listOf(updated),
            timestamp = timestamp,
            result = true,
            skipAwaitSync = true,
        )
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
            val physicalCommitsTable = qualifiedPhysicalAgentCommits(database.schema)
            val deleted = (connection.connection as Connection).prepareStatement(
                "DELETE FROM $physicalCommitsTable WHERE agent_id = ? AND commit_index > ?",
            ).use { stmt ->
                stmt.setInt(1, sqlAgentId)
                stmt.setLong(2, commitIndex)
                stmt.executeUpdate()
            }
            acpCursorSchema?.let { deleteAcpCursorUnconditionalInTx(agentId, it) }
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
                recomputeAgentExecutionV34InTx(agentId, locked.isRoot)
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
                projectionWrite = true,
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
            "SELECT turn_clock, turn_status FROM agents WHERE agent_id = ?",
        ).use { stmt ->
            stmt.setInt(1, sqlAgentId)
            stmt.executeQuery().use { rs ->
                check(rs.next())
                val turn = rs.getLong(1)
                val status = parsePostgresTurnStatus(rs.getString(2), TurnClock(turn), agentId)
                TurnStopSnapshot(
                    TurnClock(turn),
                    TurnClock(if (status == TurnStatus.Open) (turn - 1L).coerceAtLeast(0L) else turn),
                )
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
    val window = CompactionPoint.serializer().descriptor.serialName
    val artifact = CompactionPoint.serializer().descriptor.getElementName(1)
    val artExpr = "$payload->'$artifact'"
    val artNative = CompactionPoint.Native.serializer().descriptor.serialName
    val artSummary = CompactionPoint.Summary.serializer().descriptor
    val artHandoff = CompactionPoint.Handoff.serializer().descriptor
    val cutNone = CompactionCut.None.serializer().descriptor.serialName
    val cutNative = CompactionCut.Native.serializer().descriptor.serialName
    val cutSummary = CompactionCut.Summary.serializer().descriptor
    val cutHandoff = CompactionCut.Handoff.serializer().descriptor
    val artText = artSummary.getElementName(0)
    val cutText = cutSummary.getElementName(0)
    val artThroughCommit = artHandoff.getElementName(0)
    val artThroughPart = artHandoff.getElementName(1)
    val cutThroughCommit = cutHandoff.getElementName(0)
    val cutThroughPart = cutHandoff.getElementName(1)
    return """
        CASE WHEN $alias.commit_type <> '${CommitType.CompactionPoint.wireName}' THEN $payload
          WHEN $payload->>'$type' = '$window'
            AND (jsonb_typeof($artExpr) IS NULL OR jsonb_typeof($artExpr) = 'null')
            THEN jsonb_build_object('$type', '$cutNone')
          WHEN $payload->>'$type' = '$window'
            AND jsonb_typeof($artExpr) = 'object'
            AND $artExpr->>'$type' = '$artNative'
            THEN jsonb_build_object('$type', '$cutNative')
          WHEN $payload->>'$type' = '$window'
            AND jsonb_typeof($artExpr) = 'object'
            AND $artExpr->>'$type' = '${artSummary.serialName}'
            AND jsonb_typeof($artExpr->'$artText') = 'string'
            THEN jsonb_build_object('$type', '${cutSummary.serialName}', '$cutText', $artExpr->'$artText')
          WHEN $payload->>'$type' = '$window'
            AND jsonb_typeof($artExpr) = 'object'
            AND $artExpr->>'$type' = '${artHandoff.serialName}'
            AND jsonb_typeof($artExpr->'$artThroughCommit') IN ('number', 'string')
            AND jsonb_typeof($artExpr->'$artThroughPart') IN ('number', 'string')
            THEN jsonb_build_object('$type', '${cutHandoff.serialName}',
                                    '$cutThroughCommit', $artExpr->'$artThroughCommit',
                                    '$cutThroughPart', $artExpr->'$artThroughPart')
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
