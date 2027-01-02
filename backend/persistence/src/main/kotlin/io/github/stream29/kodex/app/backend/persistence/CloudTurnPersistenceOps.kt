package io.github.stream29.kodex.app.backend.persistence

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentruntime.contract.AgentRuntime
import io.github.stream29.kodex.agentruntime.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentruntime.contract.TurnReportedFailures
import io.github.stream29.kodex.agentruntime.contract.canDeferProgressNotesSilently
import io.github.stream29.kodex.agentruntime.contract.isCurrentProgressNote
import io.github.stream29.kodex.agentruntime.contract.isResumePausedAt
import io.github.stream29.kodex.agentruntime.contract.wakesWithoutControls
import io.github.stream29.kodex.agentsession.BackendStopping
import io.github.stream29.kodex.agentsession.contract.KodexSessionRepository
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.hasImmediateOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Completed
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Snapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.decodePayloadJson
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.encodePayloadJson
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.TurnStatus
import io.github.stream29.kodex.agentstorage.contract.isPendingAcpNative
import io.github.stream29.kodex.agentstorage.contract.turnFailureReceiptSourceEventId
import io.github.stream29.kodex.agentstorage.contract.validateStoredCommitBatch
import io.github.stream29.kodex.agentstorage.postgres.AgentProjectionWriteSink
import io.github.stream29.kodex.agentstorage.postgres.AgentTurnSettlement
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.agentstorage.postgres.DefaultPostgresAcpCursorSchema
import io.github.stream29.kodex.agentstorage.postgres.PhysicalAgentSnapshot
import io.github.stream29.kodex.agentstorage.postgres.PostgresAcpCursorSchema
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresTransactionIsolation
import io.github.stream29.kodex.agentstorage.postgres.qualifiedPhysicalAgentCommits
import io.github.stream29.kodex.agentstorage.postgres.requirePhysicalSchema
import io.github.stream29.kodex.utils.coroutines.StorageHandoff
import io.github.stream29.kodex.agentstorage.postgres.acquireSessionTreeSharedLock
import io.github.stream29.kodex.agentstorage.postgres.agentState
import io.github.stream29.kodex.agentstorage.postgres.agentStateJoinSql
import io.github.stream29.kodex.agentstorage.postgres.captureAgentDurableSnapshot
import io.github.stream29.kodex.agentstorage.postgres.correlatedLatestCommitIndexExpression
import io.github.stream29.kodex.agentstorage.postgres.latestAskUserEntries
import io.github.stream29.kodex.agentstorage.postgres.lockAgentsAscending
import io.github.stream29.kodex.agentstorage.postgres.lockSingleAgentInTree
import io.github.stream29.kodex.agentstorage.postgres.parsePostgresTurnStatus
import io.github.stream29.kodex.agentstorage.postgres.physicalAgentSnapshot
import io.github.stream29.kodex.agentstorage.postgres.rootAgentIdSql
import io.github.stream29.kodex.agentstorage.postgres.settleAgentStopWithHead
import io.github.stream29.kodex.agentstorage.postgres.settleAndDispatchAgentProjectionInTx
import io.github.stream29.kodex.agentstorage.postgres.tenantAgent
import io.github.stream29.kodex.agentstorage.postgres.touchAgentTimestampsV34InTx
import io.github.stream29.kodex.agentturn.contract.RawControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.TurnAgentDeletedException
import io.github.stream29.kodex.agentturn.contract.TurnAlreadyActiveException
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnRecoveryPendingException
import io.github.stream29.kodex.agentturn.contract.TurnStartInvalidatedException
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.contract.WatchdogEntry
import io.github.stream29.kodex.agentturn.contract.isParkedStopLease
import io.github.stream29.kodex.agentturn.core.TurnAgentSnapshot
import io.github.stream29.kodex.agentturn.core.WatchdogAgentPhase
import io.github.stream29.kodex.agentturn.core.WatchdogClaimDisposition
import io.github.stream29.kodex.agentturn.core.WatchdogOwnerResolution
import io.github.stream29.kodex.eventbus.contract.DynamicEventBody
import io.github.stream29.kodex.eventbus.contract.DynamicEventId
import io.github.stream29.kodex.eventbus.contract.DynamicEventRecordPayload
import io.github.stream29.kodex.eventbus.contract.encode
import io.github.stream29.kodex.eventbus.postgres.CollateCComparator
import io.github.stream29.kodex.eventbus.postgres.LockOrderDriftException
import io.github.stream29.kodex.eventbus.postgres.LockedAgentMetadata
import io.github.stream29.kodex.eventbus.postgres.PostgresEventLedger
import io.github.stream29.kodex.eventbus.postgres.RowLockMode
import io.github.stream29.kodex.eventbus.postgres.suspendTransactionRetryingDrift
import io.github.stream29.kodex.eventing.router.DirectWakeup
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.UserId
import io.github.stream29.kodex.identity.currentUser
import io.github.stream29.kodex.identity.currentUserOrNull
import io.github.stream29.kodex.identity.userContextElement
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import java.sql.Connection
import java.sql.Types
import java.time.OffsetDateTime
import java.time.ZoneOffset
import kotlin.time.Instant
import kotlin.time.toJavaInstant
import kotlin.time.toKotlinInstant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.select

private val turnPersistenceLogger = KotlinLogging.logger {}
private const val MAX_WATCHDOG_DRIFT_RETRIES: Int = 4
private const val SetRecoveryRepeatableReadOnlySql: String =
    "SET TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY"
private val NonMainTrackWireTypes = CommitType.NonMainTrackCommitTypes.map { it.wireName }.toTypedArray()

private fun AgentState.toWatchdogAgentPhase(): WatchdogAgentPhase = when (this) {
    AgentState.Empty, is AgentState.Completed -> WatchdogAgentPhase.Parked
    is AgentState.AwaitPending -> if (hasImmediateOutcome) WatchdogAgentPhase.AwaitPendingImmediate else WatchdogAgentPhase.Parked
    is AgentState.ToolPending -> WatchdogAgentPhase.ToolPending
    AgentState.UserMessage, AgentState.AssistantCommentary, AgentState.ToolCompleted -> WatchdogAgentPhase.NeedsResume
    AgentState.Resuming -> WatchdogAgentPhase.Resuming
}

/** Durable PG cancellation-debt observation read in the same snapshot as [CloudDurableTurnState]. */
public sealed interface CloudCancellationDebtState {
    public data object Clear : CloudCancellationDebtState
    public data class Pending(public val turnClock: TurnClock? = null) : CloudCancellationDebtState
    public data object Unproven : CloudCancellationDebtState
}

/**
 * Same-snapshot primary-DB durable entry state for one Agent: three-state [turnStatus],
 * durable [cancellationDebt], and projected state/pause coordinates.
 */
public data class CloudDurableTurnState(
    public val revertClock: RevertClock,
    public val turnClock: TurnClock,
    public val turnStatus: TurnStatus,
    public val state: AgentState,
    public val stateCommitIndex: Long?,
    public val pausedThrough: Long?,
    public val cancellationDebt: CloudCancellationDebtState,
) {
    init {
        require(turnStatus == TurnStatus.Parked || turnClock.value > 0L) {
            "Non-parked turnStatus=$turnStatus requires positive turnClock, got ${turnClock.value}."
        }
    }
}

/**
 * Host-supplied same-snapshot repeatable-read reader combining D's 3-state `turn_status` column
 * and R5's durable cancellation-debt state. Returns `null` when [agentId] is deleted or its
 * owner/tenant is deleting or inaccessible under the current principal.
 */
public fun interface CloudDurableTurnStateReader {
    public suspend fun read(agentId: AgentId): CloudDurableTurnState?
}

/** One paginated PG candidate requiring unowned recovery handoff: non-parked turn or cancellation debt. */
public data class CloudTurnRecoveryCandidate(
    public val agentId: AgentId,
    public val turnClock: TurnClock,
    public val turnStatus: TurnStatus,
    public val hasCancellationDebt: Boolean,
) {
    init {
        require(turnStatus != TurnStatus.Parked || hasCancellationDebt) {
            "CloudTurnRecoveryCandidate must be non-parked or carry durable cancellation debt (agent=${agentId.value})."
        }
        require(turnStatus == TurnStatus.Parked || turnClock.value > 0L) {
            "Non-parked turnStatus=$turnStatus requires positive turnClock, got ${turnClock.value}."
        }
    }
}

/**
 * Host-supplied paginated primary-DB scanner covering `turn_status <> 'parked'` (`open` / `interrupted`)
 * and unsettled durable cancellation debt, ordered strictly by `agent_id ASC` after [afterAgentId].
 */
public fun interface CloudTurnRecoveryCandidateScanner {
    public suspend fun scan(limit: Int, afterAgentId: AgentId?): List<CloudTurnRecoveryCandidate>
}

/**
 * Narrow R5 §3.5 continuity proof supplied by root. Returns `true` ONLY when Redis run-generation
 * continuity is affirmatively proven; unknown, disconnected, or recovering states MUST return `false`.
 */
public fun interface CloudRunGenerationContinuityCheck {
    public suspend fun isContinuous(): Boolean
}

/**
 * Host-supplied opener for the single managed Turn executor (`LeaseAndLifecycleLayer`) configured
 * to acquire a real fresh lease via unconditional [TurnStore.startTurn] (never watchdog-member-gated
 * [TurnStore.startTurnForWakeup]), preserving the exact same owner-binding, managed survival,
 * deletion, recovery admission, and `verifyBeforeStart` fences as normal wakeups.
 */
public fun interface CloudFreshTurnRuntimeOpener {
    public suspend fun openFreshRuntime(agentId: AgentId): AgentRuntime?
}

/** Concrete RL33 §3 reason justifying entry into the single Turn executor. */
public enum class CloudTurnEntryReason {
    CancellationDebt,
    UnclosedOpenTurn,
    InterruptedTurn,
    EffectiveControls,
    ImmediateAwaitOutcome,
    UnpausedResuming,
}

/** Result of evaluating durable state + control queue before opening the single Turn executor. */
public sealed interface CloudTurnEntryDecision {
    public data class Enter(public val reason: CloudTurnEntryReason) : CloudTurnEntryDecision
    public data object SkipIdle : CloudTurnEntryDecision
    public data class Blocked(public val detail: String) : CloudTurnEntryDecision
}

/** Result of attempting to hand an Agent off to the single managed Turn executor on `turnScope`. */
public sealed interface CloudTurnHandoffOutcome {
    /** The single executor acquired the lease (`onLeaseAcquired` ran) and took ownership. */
    public data object HandedOff : CloudTurnHandoffOutcome
    /** Agent/owner missing, already idle/parked, or conditional wakeup saw no armed watchdog work. */
    public data object Skipped : CloudTurnHandoffOutcome
    /** Another worker already holds the live Turn slot (`TurnAlreadyActiveException`). */
    public data object AlreadyActive : CloudTurnHandoffOutcome
    /** An expired lease, retained state, or Watchdog claim still holds recovery (`TurnRecoveryPendingException`). */
    public data object RecoveryPending : CloudTurnHandoffOutcome
    /** Start eligibility was invalidated before lease acquisition (`TurnStartInvalidatedException`). */
    public data object StartInvalidated : CloudTurnHandoffOutcome
    /** Continuity, cancellation debt, or runtime admission guard blocked normal fresh handoff. */
    public data class Blocked(public val detail: String, public val cause: Throwable? = null) : CloudTurnHandoffOutcome
}

/**
 * Pure RL33 §3 entry classifier:
 * - Unproven cancellation debt fails closed ([CloudTurnEntryDecision.Blocked]).
 * - Pending cancellation debt, [TurnStatus.Open], and [TurnStatus.Interrupted] ALWAYS enter `L`
 *   even with an empty queue and terminal state (so `L` seals lingering `open -> parked`, runs or
 *   converges `interrupted`, or enforces debt settlement).
 * - [TurnStatus.Parked] enters ONLY on effective controls (excluding silently deferred
 *   current-generation `ProgressNote`s during terminal await), immediate [AgentState.AwaitPending]
 *   outcomes, or unpaused [AgentState.Resuming] — never legacy `canRequestLlm`.
 */
public fun classifyCloudTurnEntry(
    durable: CloudDurableTurnState,
    controls: RawControlsSnapshot,
): CloudTurnEntryDecision {
    when (durable.cancellationDebt) {
        CloudCancellationDebtState.Unproven ->
            return CloudTurnEntryDecision.Blocked("Durable cancellation debt status is unproven.")
        is CloudCancellationDebtState.Pending ->
            return CloudTurnEntryDecision.Enter(CloudTurnEntryReason.CancellationDebt)
        CloudCancellationDebtState.Clear -> Unit
    }
    when (durable.turnStatus) {
        TurnStatus.Open -> return CloudTurnEntryDecision.Enter(CloudTurnEntryReason.UnclosedOpenTurn)
        TurnStatus.Interrupted -> return CloudTurnEntryDecision.Enter(CloudTurnEntryReason.InterruptedTurn)
        TurnStatus.Parked -> Unit
    }
    val hasEffectiveControls = controls.entries.isNotEmpty() && !(
        durable.state.canDeferProgressNotesSilently() &&
            controls.entries.all { it.isCurrentProgressNote(durable.revertClock) }
    )
    return when {
        hasEffectiveControls -> CloudTurnEntryDecision.Enter(CloudTurnEntryReason.EffectiveControls)
        durable.state is AgentState.AwaitPending && durable.state.hasImmediateOutcome ->
            CloudTurnEntryDecision.Enter(CloudTurnEntryReason.ImmediateAwaitOutcome)
        durable.state == AgentState.Resuming && !isResumePausedAt(durable.stateCommitIndex, durable.pausedThrough) ->
            CloudTurnEntryDecision.Enter(CloudTurnEntryReason.UnpausedResuming)
        else -> CloudTurnEntryDecision.SkipIdle
    }
}

public suspend fun readCloudAgentFrontier(
    database: PostgresDatabase,
    dispatcher: CoroutineDispatcher,
    agentId: AgentId,
): TimelineHead? {
    val latestExpr = correlatedLatestCommitIndexExpression()
    return database.suspendTransaction(dispatcher) {
        val row = AgentsTable
            .select(AgentsTable.revertClock, latestExpr)
            .where { tenantAgent(agentId) }
            .singleOrNull() ?: return@suspendTransaction null
        TimelineHead(
            revertClock = RevertClock(row[AgentsTable.revertClock]),
            headIndex = row[latestExpr] ?: 0L,
        )
    }
}

/**
 * Reads the same-snapshot physical retention classification (active `owner`, `revert_clock`, and
 * durable [io.github.stream29.kodex.agentstate.contract.AgentState] via `agentStateJoinSql`) for
 * one orphaned non-empty managed-retention candidate using an independent short primary-pool query.
 */
public suspend fun inspectManagedRetentionAgentSnapshot(
    database: PostgresDatabase,
    agentId: AgentId,
    dispatcher: CoroutineDispatcher = database.ioDispatcher,
): PhysicalAgentSnapshot = database.physicalAgentSnapshot(agentId, dispatcher)

/**
 * Compatibility read-only snapshot over `agents.turn_status` (no `turn_open`) for
 * `CloudTurnRecoveryActions`. Returns `null` if [agentId] does not exist or its owner/tenant is deleting.
 */
public suspend fun inspectPostgresAgentSnapshot(
    database: PostgresDatabase,
    agentId: AgentId,
    dispatcher: CoroutineDispatcher = database.ioDispatcher,
): TurnAgentSnapshot? = database.suspendTransaction(dispatcher) {
    val jdbc = connection.connection as Connection
    val nonMainTrack = jdbc.createArrayOf("text", NonMainTrackWireTypes)
    try {
        jdbc.prepareStatement(
            """
            SELECT a.revert_clock,
                   a.turn_clock,
                   (
                       SELECT max(c.commit_index)
                       FROM agent_commits c
                       WHERE c.agent_id = a.agent_id
                         AND NOT (c.commit_type = ANY(?))
                   ) AS main_track_index,
                   a.turn_status,
                   (
                       SELECT (s.payload ->> 'paused_through')::bigint
                       FROM agent_commits s
                       WHERE s.agent_id = a.agent_id
                         AND s.commit_type = 'Snapshot.LlmSettings'
                       ORDER BY s.commit_index DESC, s.part_index DESC
                       LIMIT 1
                   ) AS paused_through,
                   agent_state.*
            FROM agents a
            JOIN users u ON u.user_id = a.owner_user_id AND u.tenant_id = a.tenant_id AND u.deleting_at IS NULL
            JOIN tenants t ON t.tenant_id = a.tenant_id AND t.deleting_at IS NULL
            ${agentStateJoinSql("a.agent_id")}
            WHERE a.agent_id = ?
            """.trimIndent(),
        ).use { statement ->
            statement.setArray(1, nonMainTrack)
            statement.setInt(2, agentId.value)
            statement.executeQuery().use { rows ->
                if (!rows.next()) return@suspendTransaction null
                val revertClock = RevertClock(rows.getLong(1))
                val turnClock = TurnClock(rows.getLong(2))
                parsePostgresTurnStatus(rows.getString("turn_status"), turnClock, agentId)
                val state = rows.agentState()
                val mainTrackIndex = rows.getLong(3)
                val stateCommitIndex = rows.getLong("state_index").takeUnless { rows.wasNull() }
                val pausedThrough = rows.getLong("paused_through").takeUnless { rows.wasNull() }
                val paused = isResumePausedAt(stateCommitIndex, pausedThrough)
                val frontier = MainTrackFrontier(revertClock, turnClock, mainTrackIndex)
                TurnAgentSnapshot(
                    frontier = frontier,
                    phase = state.toWatchdogAgentPhase(),
                    isError = state is AgentState.Completed.Failure,
                    paused = paused,
                )
            }
        }
    } finally {
        nonMainTrack.free()
    }
}

/**
 * Compatibility claimed Watchdog snapshot inspection retained for `CloudTurnRecoveryActions`.
 * Serializes past any in-flight `beginTurn` using `agents.turn_status` (`TurnStatus.Open`), never
 * the retired `turn_open` column.
 */
public suspend fun inspectClaimedPostgresAgentSnapshot(
    database: PostgresDatabase,
    entry: WatchdogEntry,
    turnStore: TurnStore,
    dispatcher: CoroutineDispatcher = database.ioDispatcher,
    onTurnSettled: (suspend (AgentId, AgentTurnSettlement) -> Unit)? = null,
): TurnAgentSnapshot? {
    val expired = entry.expiredTurn
    val clock = expired?.turnClock
    if (expired != null && clock != null && clock.value > 0L && expired.workBoundary == null) {
        val open = database.suspendTransactionRetryingDrift(dispatcher) {
            val locked = lockSingleAgentInTree(entry.agentId)
            locked != null && locked.turnClock == clock && locked.turnStatus == TurnStatus.Open
        }
        if (!open) return inspectPostgresAgentSnapshot(database, entry.agentId, dispatcher)
        val recovery = turnStore.inspectTurnRecoveryState(entry.agentId)
        val retained = recovery.retainedState
        if (recovery.liveTurn != null || !recovery.hasActiveClaim ||
            retained?.leaseId != expired.leaseId || retained.turnClock != clock
        ) return inspectPostgresAgentSnapshot(database, entry.agentId, dispatcher)
    }
    return sealAndInspectPostgresAgentSnapshot(database, entry, dispatcher, onTurnSettled)
}

/**
 * Only for callers that have established ownership of any positive clock to seal.
 * Watchdog claims must go through [inspectClaimedPostgresAgentSnapshot].
 */
public suspend fun sealAndInspectPostgresAgentSnapshot(
    database: PostgresDatabase,
    entry: WatchdogEntry,
    dispatcher: CoroutineDispatcher = database.ioDispatcher,
    onTurnSettled: (suspend (AgentId, AgentTurnSettlement) -> Unit)? = null,
): TurnAgentSnapshot? {
    val expired = entry.expiredTurn
    val clock = expired?.turnClock
    if (clock != null && clock.value > 0L) {
        val settlement = withContext(dispatcher) {
            database.settleAgentStopWithHead(
                agentId = entry.agentId,
                turnClock = clock,
                isCancelling = expired.phase is TurnPhase.Cancelling,
                workBoundary = expired.workBoundary,
            )
        }
        notifyTurnSettledBestEffort(entry.agentId, settlement, onTurnSettled)
    }
    return inspectPostgresAgentSnapshot(database, entry.agentId, dispatcher)
}

/**
 * Primary-PG paginated scanner covering non-parked turns (`turn_status <> 'parked'`, i.e. `open` /
 * `interrupted`) and durable cancellation debt (`cancelling_handoff_pending = TRUE`), ordered
 * strictly by `agent_id ASC`.
 */
public fun postgresTurnRecoveryCandidateScanner(
    database: PostgresDatabase,
    dispatcher: CoroutineDispatcher = database.ioDispatcher,
): CloudTurnRecoveryCandidateScanner = CloudTurnRecoveryCandidateScanner { limit, afterAgentId ->
    require(limit > 0) { "Candidate scan limit must be positive, got $limit." }
    database.suspendTransaction(
        isolation = PostgresTransactionIsolation.RepeatableReadReadOnly,
        dispatcher = dispatcher,
    ) {
        val jdbc = connection.connection as Connection
        jdbc.prepareStatement(
            """
            SELECT agent_id, turn_clock, turn_status, cancelling_handoff_pending
            FROM agents
            WHERE (turn_status <> 'parked' OR cancelling_handoff_pending)
              AND agent_id > ?
            ORDER BY agent_id ASC
            LIMIT ?
            """.trimIndent(),
        ).use { stmt ->
            stmt.setInt(1, afterAgentId?.value ?: Int.MIN_VALUE)
            stmt.setInt(2, limit)
            stmt.executeQuery().use { rows ->
                buildList {
                    while (rows.next()) {
                        val agentId = AgentId(rows.getInt(1))
                        val turnClock = TurnClock(rows.getLong(2))
                        val turnStatus = parsePostgresTurnStatus(rows.getString(3), turnClock, agentId)
                        val hasCancellationDebt = rows.getBoolean(4)
                        add(
                            CloudTurnRecoveryCandidate(
                                agentId = agentId,
                                turnClock = turnClock,
                                turnStatus = turnStatus,
                                hasCancellationDebt = hasCancellationDebt,
                            ),
                        )
                    }
                }
            }
        }
    }
}

private data class ScopedWatchdogDurableSnapshot(
    val snapshot: CloudWatchdogDurableSnapshot,
    val tenantId: TenantId? = null,
    val ownerUserId: UserId? = null,
)

private suspend fun readPrimaryWatchdogDurableSnapshot(
    database: PostgresDatabase,
    dispatcher: CoroutineDispatcher,
    agentId: AgentId,
): ScopedWatchdogDurableSnapshot = database.suspendTransaction(
    isolation = PostgresTransactionIsolation.RepeatableReadReadOnly,
    dispatcher = dispatcher,
) {
    val jdbc = connection.connection as Connection
    jdbc.prepareStatement(
        """
        SELECT a.tenant_id,
               a.owner_user_id,
               a.revert_clock,
               a.turn_clock,
               a.turn_status,
               a.cancelling_handoff_pending,
               (u.user_id IS NOT NULL AND u.deleting_at IS NULL AND t.tenant_id IS NOT NULL AND t.deleting_at IS NULL) AS owner_active,
               (
                   SELECT s.payload::text
                   FROM agent_commits s
                   WHERE s.agent_id = a.agent_id
                     AND s.commit_type = 'Snapshot.LlmSettings'
                   ORDER BY s.commit_index DESC, s.part_index DESC
                   LIMIT 1
               ) AS settings_payload,
               agent_state.*
        FROM agents a
        LEFT JOIN users u ON u.user_id = a.owner_user_id AND u.tenant_id = a.tenant_id
        LEFT JOIN tenants t ON t.tenant_id = a.tenant_id
        ${agentStateJoinSql("a.agent_id")}
        WHERE a.agent_id = ?
        """.trimIndent(),
    ).use { stmt ->
        stmt.setInt(1, agentId.value)
        stmt.executeQuery().use { rows ->
            if (!rows.next()) {
                return@suspendTransaction ScopedWatchdogDurableSnapshot(
                    snapshot = CloudWatchdogDurableSnapshot.PhysicallyDeleted,
                )
            }
            if (!rows.getBoolean("owner_active")) {
                return@suspendTransaction ScopedWatchdogDurableSnapshot(
                    snapshot = CloudWatchdogDurableSnapshot.OwnerUnavailable,
                )
            }
            val tenantId = TenantId(rows.getString("tenant_id"))
            val ownerUserId = UserId(rows.getString("owner_user_id"))
            val revertClock = RevertClock(rows.getLong("revert_clock"))
            val turnClock = TurnClock(rows.getLong("turn_clock"))
            val turnStatus = parsePostgresTurnStatus(rows.getString("turn_status"), turnClock, agentId)
            val cancellingHandoffPending = rows.getBoolean("cancelling_handoff_pending")
            val state = rows.agentState()
            val stateCommitIndex = rows.getLong("state_index").takeUnless { rows.wasNull() }
            val settings = rows.getString("settings_payload")?.let { payload ->
                CommitType.SnapshotLlmSettings.decodePayloadJson(payload, OpenAiJsonCodec) as? KodexAgentSettings
                    ?: error("Unexpected Snapshot.LlmSettings payload type for agent=${agentId.value}.")
            }
            val cancellationDebt = if (cancellingHandoffPending) {
                CloudCancellationDebtState.Pending(turnClock.takeIf { it.value > 0L })
            } else {
                CloudCancellationDebtState.Clear
            }
            ScopedWatchdogDurableSnapshot(
                snapshot = CloudWatchdogDurableSnapshot.Active(
                    CloudWatchdogDurableState(
                        durable = CloudDurableTurnState(
                            revertClock = revertClock,
                            turnClock = turnClock,
                            turnStatus = turnStatus,
                            state = state,
                            stateCommitIndex = stateCommitIndex,
                            pausedThrough = settings?.pausedThrough,
                            cancellationDebt = cancellationDebt,
                        ),
                        runner = settings?.runner,
                    ),
                ),
                tenantId = tenantId,
                ownerUserId = ownerUserId,
            )
        }
    }
}

/**
 * Same-snapshot primary-PG `REPEATABLE READ READ ONLY` reader for Watchdog third-branch
 * reconciliation, distinguishing physical deletion from an unavailable/deleting owner and pairing
 * durable turn/debt state with the latest `Snapshot.LlmSettings` (`runner` + `pausedThrough`).
 */
public fun postgresWatchdogDurableStateReader(
    database: PostgresDatabase,
    dispatcher: CoroutineDispatcher = database.ioDispatcher,
): CloudWatchdogDurableStateReader = CloudWatchdogDurableStateReader { agentId ->
    readPrimaryWatchdogDurableSnapshot(database, dispatcher, agentId).snapshot
}

/**
 * Same-snapshot primary-PG `REPEATABLE READ READ ONLY` durable entry reader for RL33 wakeup and
 * unowned fallback handoff; returns `null` when the agent is deleted, owner/tenant is deleting, or
 * the bound principal does not match the active owner.
 */
public fun postgresDurableTurnStateReader(
    database: PostgresDatabase,
    dispatcher: CoroutineDispatcher = database.ioDispatcher,
): CloudDurableTurnStateReader = CloudDurableTurnStateReader { agentId ->
    val caller = currentUserOrNull()
    val read = readPrimaryWatchdogDurableSnapshot(database, dispatcher, agentId)
    val active = read.snapshot as? CloudWatchdogDurableSnapshot.Active ?: return@CloudDurableTurnStateReader null
    if (caller != null && (read.tenantId != caller.tenantId || read.ownerUserId != caller.userId)) {
        return@CloudDurableTurnStateReader null
    }
    active.state.durable
}

/**
 * Resolves Watchdog's 3-way physical existence and active-owner status using one primary-pool
 * [PhysicalAgentSnapshot] query so an existing row with a deleting owner is never discarded.
 */
public suspend fun resolveCloudWatchdogOwner(
    database: PostgresDatabase,
    agentId: AgentId,
    dispatcher: CoroutineDispatcher = database.ioDispatcher,
): WatchdogOwnerResolution = when (val physical = database.physicalAgentSnapshot(agentId, dispatcher)) {
    PhysicalAgentSnapshot.Missing -> WatchdogOwnerResolution.PhysicallyDeleted
    PhysicalAgentSnapshot.OwnerDeleting -> WatchdogOwnerResolution.OwnerUnavailable
    is PhysicalAgentSnapshot.Active -> WatchdogOwnerResolution.Active(physical.owner)
}

/**
 * Same-snapshot primary-DB durable state for Watchdog third-branch reconciliation, pairing L4's
 * [CloudDurableTurnState] with the effective [runner] (`Snapshot.LlmSettings.runner`) needed to
 * enforce §7 ACP ownership rules.
 */
public data class CloudWatchdogDurableState(
    public val durable: CloudDurableTurnState,
    public val runner: AgentRunnerSettings?,
)

/** Three-way primary-DB snapshot result for Watchdog claim reconciliation. */
public sealed interface CloudWatchdogDurableSnapshot {
    public data class Active(public val state: CloudWatchdogDurableState) : CloudWatchdogDurableSnapshot
    public data object OwnerUnavailable : CloudWatchdogDurableSnapshot
    public data object PhysicallyDeleted : CloudWatchdogDurableSnapshot
}

/**
 * Host-supplied same-snapshot repeatable-read reader combining D's 3-state `turn_status`, R5's
 * durable cancellation-debt state, `agent_history_position`, `Snapshot.LlmSettings` (`runner` +
 * `paused_through`), and physical/owner existence for Watchdog claim reconciliation.
 */
public fun interface CloudWatchdogDurableStateReader {
    public suspend fun read(agentId: AgentId): CloudWatchdogDurableSnapshot
}

/** Pure RL33 §3 branch 3 & §7 classification for one confirmed non-cancelling lost-owner open turn. */
public sealed interface CloudLostOwnerAction {
    public data object SealToParked : CloudLostOwnerAction
    public data object SealToInterrupted : CloudLostOwnerAction
    public data object SettleAcpFailure : CloudLostOwnerAction
    public data class Violation(public val detail: String) : CloudLostOwnerAction
}

/**
 * Pure RL33 §3 third-branch & §7 classifier over the real durable position of a confirmed
 * non-cancelling lost-owner open turn:
 * - `Empty`, `Completed.*`, paused states, and non-immediate `AwaitPending` -> [CloudLostOwnerAction.SealToParked].
 * - Local `ToolPending`, immediate `AwaitPending`, and unpaused built-in requestable states ->
 *   [CloudLostOwnerAction.SealToInterrupted] (wakes on `(e, k)` without synthetic `Resume`).
 * - Unpaused ACP requestable states and ACP-only `PendingAcpToolCall` -> [CloudLostOwnerAction.SettleAcpFailure].
 * - Mixed ACP/local pending records, runner/tool mismatch, or missing settings -> [CloudLostOwnerAction.Violation].
 */
public fun classifyLostOwnerTurn(snapshot: CloudWatchdogDurableState): CloudLostOwnerAction {
    val durable = snapshot.durable
    val state = durable.state
    val paused = isResumePausedAt(durable.stateCommitIndex, durable.pausedThrough)
    val runner = snapshot.runner
    val isAcp = runner is AgentRunnerSettings.Acp
    return when (state) {
        AgentState.Empty, is AgentState.Completed -> CloudLostOwnerAction.SealToParked
        is AgentState.AwaitPending ->
            if (state.hasImmediateOutcome) CloudLostOwnerAction.SealToInterrupted
            else CloudLostOwnerAction.SealToParked
        is AgentState.ToolPending -> {
            val hasAcpTool = state.events.any { it is PendingAcpToolCall }
            val hasNonAcpRecord = state.events.any { it !is PendingAcpToolCall }
            when {
                hasAcpTool && hasNonAcpRecord -> CloudLostOwnerAction.Violation(
                    "PendingTools mixes ACP tool calls with local tools or waits; refusing lost-owner settlement.",
                )
                hasAcpTool -> when {
                    runner == null -> CloudLostOwnerAction.Violation(
                        "Missing runner settings for residual ACP ToolPending state.",
                    )
                    !isAcp -> CloudLostOwnerAction.Violation(
                        "Residual ACP tool call found under non-ACP runner ${runner::class.simpleName}.",
                    )
                    else -> CloudLostOwnerAction.SettleAcpFailure
                }
                else -> when {
                    runner == null -> CloudLostOwnerAction.Violation(
                        "Missing runner settings for local ToolPending state.",
                    )
                    isAcp -> CloudLostOwnerAction.Violation(
                        "Local ToolPending records found under ACP runner; refusing mixed ownership settlement.",
                    )
                    else -> CloudLostOwnerAction.SealToInterrupted
                }
            }
        }
        AgentState.UserMessage,
        AgentState.AssistantCommentary,
        AgentState.ToolCompleted,
        AgentState.Resuming,
        -> when {
            paused -> CloudLostOwnerAction.SealToParked
            runner == null -> CloudLostOwnerAction.Violation(
                "Missing runner settings for unpaused requestable state ${state::class.simpleName}.",
            )
            isAcp -> CloudLostOwnerAction.SettleAcpFailure
            else -> CloudLostOwnerAction.SealToInterrupted
        }
    }
}

/** Outcome of sealing one confirmed non-cancelling, non-ACP lost-owner open turn at exact `(e, k)`. */
public sealed interface CloudLostOwnerTurnSealOutcome {
    public data class Sealed(
        public val targetStatus: TurnStatus,
        public val settlement: AgentTurnSettlement,
    ) : CloudLostOwnerTurnSealOutcome {
        init {
            require(targetStatus == TurnStatus.Parked || targetStatus == TurnStatus.Interrupted) {
                "Lost-owner seal target must be Parked or Interrupted, got $targetStatus."
            }
        }
    }

    public data object SnapshotDrifted : CloudLostOwnerTurnSealOutcome

    public data class Unproven(
        public val detail: String,
        public val cause: Throwable? = null,
    ) : CloudLostOwnerTurnSealOutcome
}

/**
 * Narrow D-backed primary-DB port sealing a confirmed non-cancelling, non-ACP lost-owner open turn
 * at exact `(expectedRevertClock, expectedTurnClock)` to [targetStatus] (`Parked` or `Interrupted`)
 * without `resetCompletion` and without Redis I/O under PG locks.
 */
public fun interface CloudLostOwnerTurnSealer {
    public suspend fun sealLostOwnerTurn(
        agentId: AgentId,
        expectedRevertClock: RevertClock,
        expectedTurnClock: TurnClock,
        targetStatus: TurnStatus,
    ): CloudLostOwnerTurnSealOutcome
}

/** Outcome of the independent §7 conditional ACP lost-owner failure transaction at exact `(e, k)`. */
public sealed interface CloudAcpLostOwnerFailureOutcome {
    /** Exact `(e, k)` failure receipt and PG close (`Open -> Parked`) are durably proven. */
    public data class Settled(
        public val updatedHead: TimelineHead? = null,
        public val withdrawnAcpNativeAsks: Boolean = false,
    ) : CloudAcpLostOwnerFailureOutcome

    /** Durable snapshot drifted under lock; caller must re-read and re-classify. */
    public data object SnapshotDrifted : CloudAcpLostOwnerFailureOutcome

    /** Outcome or lost-response receipt/seal verification is unproven; caller must retain claim. */
    public data class Unproven(
        public val detail: String,
        public val cause: Throwable? = null,
    ) : CloudAcpLostOwnerFailureOutcome
}

/**
 * Narrow §7 port settling one confirmed non-cancelling lost-owner ACP turn at exact `(e, k)` in a
 * single conditional PG transaction (recipient -> tree shared -> ascending parent KeyShare / self
 * NoKeyUpdate; revokes K, withdraws unbound native asks, settles ACP observations without dispatch,
 * writes failureReceipt + parent outbox + projection, seals `k -> Parked`, no `resetCompletion`,
 * no Redis under PG lock, no ACP driver dependency; reconciles lost responses via `(e, k)` receipt
 * and actual PG seal status before confirming).
 */
public fun interface CloudAcpLostOwnerFailurePort {
    public suspend fun settleLostOwnerFailure(
        agentId: AgentId,
        expectedRevertClock: RevertClock,
        expectedTurnClock: TurnClock,
        expiredLeaseId: TurnLeaseId,
    ): CloudAcpLostOwnerFailureOutcome
}

/**
 * First-edge 0.24.0 primary-PostgreSQL implementation of RL33 §7 [CloudAcpLostOwnerFailurePort]:
 * - Enforces global lock order: unlocked `(root, parent)` plan -> Level 1 shared session-tree lock
 *   -> Level 2 ascending `agents` row locks (`parent KeyShare`, `self NoKeyUpdate`) with drift retry.
 * - Verifies active non-deleting owner/tenant, `cancelling_handoff_pending == false`, exact
 *   `(revert_clock, turn_clock)`, three-state `turn_status == 'open'`, and `classifyLostOwnerTurn == SettleAcpFailure`
 *   under lock (no `turn_open`, no Redis I/O under PG lock, no ACP driver dependency).
 * - Atomically revokes `agent_acp_session_cursors`, withdraws unbound pending ACP native asks,
 *   settles residual `PendingAcpToolCall`s as failed observations, writes `FailureNotice` +
 *   `Completed.Failure` anchored by `turn-failure:<e>:<k>`, advances timestamps, seals
 *   `turn_status = 'parked'` (without `resetCompletion`), emits Level 4 `SubagentCompleted` /
 *   `AgentStopped` in ascending `COLLATE "C"` order + Level 5 outbox wakeups in ascending
 *   `agent_id` order, and settles/flushes durable projection via [settleAndDispatchAgentProjectionInTx].
 * - Reconciles lost transaction responses in a clean `REPEATABLE READ READ ONLY` check confirming
 *   both the exact `(e, k)` failure receipt and `turn_status == 'parked'` before returning [CloudAcpLostOwnerFailureOutcome.Settled].
 */
public fun postgresAcpLostOwnerFailurePort(
    database: PostgresDatabase,
    dispatcher: CoroutineDispatcher = database.ioDispatcher,
    projectionWriteSink: AgentProjectionWriteSink? = null,
    acpCursorSchema: PostgresAcpCursorSchema = DefaultPostgresAcpCursorSchema,
): CloudAcpLostOwnerFailurePort = CloudAcpLostOwnerFailurePort { agentId, expectedRevertClock, expectedTurnClock, expiredLeaseId ->
    require(expectedTurnClock.value > 0L) {
        "ACP lost-owner failure requires positive expectedTurnClock, got ${expectedTurnClock.value}."
    }
    require(!expiredLeaseId.isParkedStopLease()) {
        "ACP lost-owner failure rejects parked-stop leaseId '${expiredLeaseId.value}'."
    }
    val failureReceipt = turnFailureReceiptSourceEventId(expectedRevertClock, expectedTurnClock)
    val failureMessage = "ACP turn ownership lost before completion " +
        "(lease=${expiredLeaseId.value}, turnClock=${expectedTurnClock.value})."
    val pendingFailureMessage = "UNKNOWN_OUTCOME: ACP tool call interrupted after turn ownership loss; " +
        "external side effects may have occurred and will not be re-dispatched."
    try {
        database.suspendTransactionRetryingDrift(
            dispatcher = dispatcher,
            isolationSql = PostgresTransactionIsolation.ReadCommitted.sqlClause,
        ) {
            val jdbc = connection.connection as Connection
            val plan = lookupAcpLockPlan(jdbc, agentId)
                ?: return@suspendTransactionRetryingDrift CloudAcpLostOwnerFailureOutcome.SnapshotDrifted
            acquireSessionTreeSharedLock(plan.rootAgentId)
            val lockRequests = LinkedHashMap<AgentId, RowLockMode>(2)
            plan.parentAgentId?.let { lockRequests[it] = RowLockMode.KeyShare }
            lockRequests[agentId] = RowLockMode.NoKeyUpdate
            val lockedMap = lockAgentsAscending(lockRequests)
            val locked = lockedMap[agentId]
                ?: return@suspendTransactionRetryingDrift CloudAcpLostOwnerFailureOutcome.SnapshotDrifted
            if (locked.rootAgentId != plan.rootAgentId || locked.parentAgentId != plan.parentAgentId) {
                throw LockOrderDriftException(
                    "Agent ${agentId.value} topology drifted before lock: " +
                        "(${plan.rootAgentId.value}, ${plan.parentAgentId?.value}) -> " +
                        "(${locked.rootAgentId.value}, ${locked.parentAgentId?.value}).",
                )
            }
            val ownerCheck = readLockedOwnerAndDebt(jdbc, agentId)
                ?: return@suspendTransactionRetryingDrift CloudAcpLostOwnerFailureOutcome.SnapshotDrifted
            if (!ownerCheck.ownerActive) {
                return@suspendTransactionRetryingDrift CloudAcpLostOwnerFailureOutcome.Unproven(
                    "Owner or tenant is deleting/unavailable under lock for agent=${agentId.value}.",
                )
            }
            if (ownerCheck.cancellingHandoffPending) {
                return@suspendTransactionRetryingDrift CloudAcpLostOwnerFailureOutcome.Unproven(
                    "Durable cancelling_handoff_pending=true under lock for agent=${agentId.value}; " +
                        "refusing ordinary ACP lost-owner failure.",
                )
            }
            if (locked.revertClock != expectedRevertClock || locked.turnClock != expectedTurnClock) {
                return@suspendTransactionRetryingDrift CloudAcpLostOwnerFailureOutcome.SnapshotDrifted
            }
            val existingReceipt = findLockedSourceReceipt(jdbc, agentId, failureReceipt)
            if (existingReceipt != null) {
                if (existingReceipt.commitType != CommitType.CompletedFailure.wireName) {
                    return@suspendTransactionRetryingDrift CloudAcpLostOwnerFailureOutcome.Unproven(
                        "Conflicting non-failure commit (${existingReceipt.commitType}) holds $failureReceipt for agent=${agentId.value}.",
                    )
                }
                return@suspendTransactionRetryingDrift when (locked.turnStatus) {
                    TurnStatus.Parked -> CloudAcpLostOwnerFailureOutcome.Settled(
                        updatedHead = TimelineHead(expectedRevertClock, readLatestCommitIndex(jdbc, agentId)),
                        withdrawnAcpNativeAsks = hasAskSnapshotAtCommitIndex(jdbc, agentId, existingReceipt.commitIndex),
                    )
                    TurnStatus.Interrupted -> CloudAcpLostOwnerFailureOutcome.SnapshotDrifted
                    TurnStatus.Open -> sealOpenWithExistingFailureReceiptInTx(
                        database = database,
                        jdbc = jdbc,
                        tenant = ownerCheck.tenantId,
                        locked = locked,
                        existingReceipt = existingReceipt,
                        failureMessage = failureMessage,
                        acpCursorSchema = acpCursorSchema,
                        projectionWriteSink = projectionWriteSink,
                    )
                }
            }
            if (locked.turnStatus != TurnStatus.Open) {
                return@suspendTransactionRetryingDrift CloudAcpLostOwnerFailureOutcome.SnapshotDrifted
            }
            val lockedDurable = readLockedAcpWatchdogState(jdbc, agentId, locked)
                ?: return@suspendTransactionRetryingDrift CloudAcpLostOwnerFailureOutcome.SnapshotDrifted
            when (val action = classifyLostOwnerTurn(lockedDurable)) {
                CloudLostOwnerAction.SettleAcpFailure -> Unit
                is CloudLostOwnerAction.Violation ->
                    return@suspendTransactionRetryingDrift CloudAcpLostOwnerFailureOutcome.Unproven(
                        "Locked ACP lost-owner invariant violation for agent=${agentId.value}: ${action.detail}",
                    )
                CloudLostOwnerAction.SealToParked,
                CloudLostOwnerAction.SealToInterrupted,
                -> return@suspendTransactionRetryingDrift CloudAcpLostOwnerFailureOutcome.SnapshotDrifted
            }
            val latestPending = readLatestPendingTools(jdbc, agentId)
            val pendingAcpTools = ArrayList<PendingAcpToolCall>(latestPending.size)
            for (item in latestPending) {
                if (item !is PendingAcpToolCall) {
                    return@suspendTransactionRetryingDrift CloudAcpLostOwnerFailureOutcome.Unproven(
                        "Non-ACP pending record (${item::class.simpleName}) found under lock for agent=${agentId.value}; " +
                            "refusing ACP lost-owner failure.",
                    )
                }
                pendingAcpTools += item
            }

            val before = captureAgentDurableSnapshot(agentId)
            revokeAcpSessionCursorInTx(jdbc, agentId, acpCursorSchema)
            val latestAsks = latestAskUserEntries(agentId.value)
            val filteredAsks = latestAsks.filterNot { it.isPendingAcpNative() }.takeIf { it.size != latestAsks.size }
            val withdrawnAsks = filteredAsks != null

            val commits = ArrayList<AgentCommit>(pendingAcpTools.size + 4)
            for (pending in pendingAcpTools) {
                commits += pending.toFailedStableToolCall(pendingFailureMessage)
            }
            if (pendingAcpTools.isNotEmpty()) {
                commits += Snapshot.PendingTools(emptyList())
            }
            if (filteredAsks != null) {
                commits += AskUserSnapshot(filteredAsks)
            }
            commits += IndexEvent.NoSteer.FailureNotice(failureMessage)
            val failurePartIndex = commits.size
            commits += Completed.Failure(message = failureMessage, abortReason = null)
            validateStoredCommitBatch(commits)

            val now = readPgClockTimestamp(jdbc)
            val nextCommitIndex = readLatestCommitIndex(jdbc, agentId) + 1L
            val failureCommitId = insertCommitBatchReturningTargetId(
                jdbc = jdbc,
                agentId = agentId,
                commitIndex = nextCommitIndex,
                commits = commits,
                timestamp = now,
                sourcePartIndex = failurePartIndex,
                sourceEventId = failureReceipt,
            )
            touchAgentTimestampsV34InTx(agentId, nextCommitIndex, now)
            sealOpenTurnToParkedInTx(jdbc, agentId, expectedRevertClock, expectedTurnClock)
            emitAcpFailureAndStopEventsInTx(
                tenant = ownerCheck.tenantId,
                locked = locked,
                failureCommitId = failureCommitId,
                failureMessage = failureMessage,
                now = now,
            )
            settleAndDispatchAgentProjectionInTx(
                database = database,
                agentId = agentId,
                before = before,
                explicitSink = projectionWriteSink,
            )
            CloudAcpLostOwnerFailureOutcome.Settled(
                updatedHead = TimelineHead(expectedRevertClock, nextCommitIndex),
                withdrawnAcpNativeAsks = withdrawnAsks,
            )
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (handoff: StorageHandoff) {
        throw handoff
    } catch (failure: Exception) {
        currentCoroutineContext().ensureActive()
        reconcileLostAcpFailureResponse(
            database = database,
            dispatcher = dispatcher,
            agentId = agentId,
            expectedRevertClock = expectedRevertClock,
            expectedTurnClock = expectedTurnClock,
            failureReceipt = failureReceipt,
            originalFailure = failure,
        )
    }
}

private data class AcpLockPlan(
    val rootAgentId: AgentId,
    val parentAgentId: AgentId?,
)

private data class LockedOwnerAndDebt(
    val tenantId: TenantId,
    val cancellingHandoffPending: Boolean,
    val ownerActive: Boolean,
)

private data class LockedSourceReceipt(
    val commitId: Long,
    val commitIndex: Long,
    val commitType: String,
)

private fun lookupAcpLockPlan(jdbc: Connection, agentId: AgentId): AcpLockPlan? =
    jdbc.prepareStatement(
        """
        SELECT ${rootAgentIdSql("a.agent_id")}, a.parent_agent_id
        FROM agents a
        WHERE a.agent_id = ?
        """.trimIndent(),
    ).use { stmt ->
        stmt.setInt(1, agentId.value)
        stmt.executeQuery().use { rs ->
            if (!rs.next()) return null
            val rootRaw = rs.getInt(1)
            if (rs.wasNull()) return null
            val parentRaw = rs.getInt(2)
            val parent = if (rs.wasNull()) null else AgentId(parentRaw)
            AcpLockPlan(rootAgentId = AgentId(rootRaw), parentAgentId = parent)
        }
    }

private fun readLockedOwnerAndDebt(jdbc: Connection, agentId: AgentId): LockedOwnerAndDebt? =
    jdbc.prepareStatement(
        """
        SELECT a.tenant_id,
               a.cancelling_handoff_pending,
               (u.user_id IS NOT NULL) AS owner_active
        FROM agents a
        LEFT JOIN (
            users u
            JOIN tenants t
              ON t.tenant_id = u.tenant_id
             AND t.deleting_at IS NULL
        ) ON u.user_id = a.owner_user_id
         AND u.tenant_id = a.tenant_id
         AND u.deleting_at IS NULL
        WHERE a.agent_id = ?
        """.trimIndent(),
    ).use { stmt ->
        stmt.setInt(1, agentId.value)
        stmt.executeQuery().use { rs ->
            if (!rs.next()) return null
            val tenant = TenantId(checkNotNull(rs.getString(1)) { "agents.tenant_id returned NULL for agent=${agentId.value}." })
            val handoffPending = rs.getBoolean(2)
            check(!rs.wasNull()) { "agents.cancelling_handoff_pending returned NULL for agent=${agentId.value}." }
            val ownerActive = rs.getBoolean(3) && !rs.wasNull()
            LockedOwnerAndDebt(tenant, handoffPending, ownerActive)
        }
    }

private fun findLockedSourceReceipt(
    jdbc: Connection,
    agentId: AgentId,
    sourceEventId: String,
): LockedSourceReceipt? =
    jdbc.prepareStatement(
        """
        SELECT id, commit_index, commit_type
        FROM agent_commits
        WHERE agent_id = ? AND source_event_id = ?
        ORDER BY commit_index DESC, part_index DESC
        LIMIT 1
        """.trimIndent(),
    ).use { stmt ->
        stmt.setInt(1, agentId.value)
        stmt.setString(2, sourceEventId)
        stmt.executeQuery().use { rs ->
            if (!rs.next()) null
            else LockedSourceReceipt(
                commitId = rs.getLong(1),
                commitIndex = rs.getLong(2),
                commitType = checkNotNull(rs.getString(3)),
            )
        }
    }

private fun readLatestCommitIndex(jdbc: Connection, agentId: AgentId): Long =
    jdbc.prepareStatement(
        "SELECT COALESCE(MAX(commit_index), 0) FROM agent_commits WHERE agent_id = ?",
    ).use { stmt ->
        stmt.setInt(1, agentId.value)
        stmt.executeQuery().use { rs ->
            check(rs.next())
            rs.getLong(1)
        }
    }

private fun hasAskSnapshotAtCommitIndex(jdbc: Connection, agentId: AgentId, commitIndex: Long): Boolean =
    jdbc.prepareStatement(
        """
        SELECT 1
        FROM agent_commits
        WHERE agent_id = ?
          AND commit_index = ?
          AND commit_type = 'Snapshot.AskUser'
        LIMIT 1
        """.trimIndent(),
    ).use { stmt ->
        stmt.setInt(1, agentId.value)
        stmt.setLong(2, commitIndex)
        stmt.executeQuery().use { it.next() }
    }

private fun readLockedAcpWatchdogState(
    jdbc: Connection,
    agentId: AgentId,
    locked: LockedAgentMetadata,
): CloudWatchdogDurableState? =
    jdbc.prepareStatement(
        """
        SELECT (
                   SELECT s.payload::text
                   FROM agent_commits s
                   WHERE s.agent_id = a.agent_id
                     AND s.commit_type = 'Snapshot.LlmSettings'
                   ORDER BY s.commit_index DESC, s.part_index DESC
                   LIMIT 1
               ) AS settings_payload,
               agent_state.*
        FROM agents a
        ${agentStateJoinSql("a.agent_id")}
        WHERE a.agent_id = ?
        """.trimIndent(),
    ).use { stmt ->
        stmt.setInt(1, agentId.value)
        stmt.executeQuery().use { rs ->
            if (!rs.next()) return null
            val settingsJson = rs.getString("settings_payload")
            val settings = settingsJson?.let {
                CommitType.SnapshotLlmSettings.decodePayloadJson(it, OpenAiJsonCodec) as KodexAgentSettings
            }
            val state = rs.agentState()
            val stateCommitIndex = rs.getLong("state_index").takeUnless { rs.wasNull() }
            CloudWatchdogDurableState(
                durable = CloudDurableTurnState(
                    revertClock = locked.revertClock,
                    turnClock = locked.turnClock,
                    turnStatus = locked.turnStatus,
                    state = state,
                    stateCommitIndex = stateCommitIndex,
                    pausedThrough = settings?.pausedThrough,
                    cancellationDebt = CloudCancellationDebtState.Clear,
                ),
                runner = settings?.runner,
            )
        }
    }

private fun readLatestPendingTools(
    jdbc: Connection,
    agentId: AgentId,
): List<PendingRecord> =
    jdbc.prepareStatement(
        """
        SELECT payload::text
        FROM agent_commits
        WHERE agent_id = ?
          AND commit_type = 'Snapshot.PendingTools'
        ORDER BY commit_index DESC, part_index DESC
        LIMIT 1
        """.trimIndent(),
    ).use { stmt ->
        stmt.setInt(1, agentId.value)
        stmt.executeQuery().use { rs ->
            if (!rs.next()) emptyList()
            else (CommitType.SnapshotPendingTools.decodePayloadJson(rs.getString(1), OpenAiJsonCodec) as Snapshot.PendingTools).items
        }
    }

private fun revokeAcpSessionCursorInTx(
    jdbc: Connection,
    agentId: AgentId,
    schema: PostgresAcpCursorSchema,
): String? = jdbc.prepareStatement(
    "DELETE FROM ${schema.tableName} WHERE ${schema.agentIdColumn} = ? RETURNING ${schema.externalSessionIdColumn}",
).use { stmt ->
    stmt.setInt(1, agentId.value)
    stmt.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
}

private fun readPgClockTimestamp(jdbc: Connection): Instant =
    jdbc.prepareStatement("SELECT pg_catalog.clock_timestamp()").use { stmt ->
        stmt.executeQuery().use { rs ->
            check(rs.next()) { "SELECT pg_catalog.clock_timestamp() returned no rows." }
            checkNotNull(rs.getObject(1, OffsetDateTime::class.java)) {
                "SELECT pg_catalog.clock_timestamp() returned NULL."
            }.toInstant().toKotlinInstant()
        }
    }

private fun insertCommitBatchReturningTargetId(
    jdbc: Connection,
    agentId: AgentId,
    commitIndex: Long,
    commits: List<AgentCommit>,
    timestamp: Instant,
    sourcePartIndex: Int?,
    sourceEventId: String?,
): Long {
    val pgTs = timestamp.toJavaInstant().atOffset(ZoneOffset.UTC)
    val physicalCommitsTable = qualifiedPhysicalAgentCommits(jdbc.requirePhysicalSchema())
    var targetCommitId: Long? = null
    jdbc.prepareStatement(
        """
        INSERT INTO $physicalCommitsTable (
            agent_id, commit_index, part_index, commit_type, created_at, payload, source_event_id
        ) VALUES (?, ?, ?, ?, ?, ?::jsonb, ?)
        RETURNING id
        """.trimIndent(),
    ).use { stmt ->
        for ((partIndex, commit) in commits.withIndex()) {
            stmt.setInt(1, agentId.value)
            stmt.setLong(2, commitIndex)
            stmt.setInt(3, partIndex)
            stmt.setString(4, commit.commitType.wireName)
            stmt.setObject(5, pgTs)
            stmt.setString(6, commit.encodePayloadJson(OpenAiJsonCodec))
            if (partIndex == sourcePartIndex && sourceEventId != null) {
                stmt.setString(7, sourceEventId)
            } else {
                stmt.setNull(7, Types.VARCHAR)
            }
            stmt.executeQuery().use { rs ->
                check(rs.next()) { "INSERT INTO agent_commits did not return id for agent=${agentId.value}." }
                val id = rs.getLong(1)
                if (partIndex == sourcePartIndex) targetCommitId = id
            }
        }
    }
    return targetCommitId ?: 0L
}

private fun sealOpenTurnToParkedInTx(
    jdbc: Connection,
    agentId: AgentId,
    expectedRevertClock: RevertClock,
    expectedTurnClock: TurnClock,
) {
    val updated = jdbc.prepareStatement(
        """
        UPDATE agents
        SET turn_status = '${TurnStatus.Parked.wireName}'
        WHERE agent_id = ?
          AND revert_clock = ?
          AND turn_clock = ?
          AND turn_status = '${TurnStatus.Open.wireName}'
          AND NOT cancelling_handoff_pending
        """.trimIndent(),
    ).use { stmt ->
        stmt.setInt(1, agentId.value)
        stmt.setLong(2, expectedRevertClock.value)
        stmt.setLong(3, expectedTurnClock.value)
        stmt.executeUpdate()
    }
    check(updated == 1) {
        "Expected open turn (revertClock=${expectedRevertClock.value}, turnClock=${expectedTurnClock.value}) " +
            "for agent=${agentId.value} during ACP lost-owner settlement."
    }
}

private fun JdbcTransaction.emitAcpFailureAndStopEventsInTx(
    tenant: TenantId,
    locked: LockedAgentMetadata,
    failureCommitId: Long,
    failureMessage: String,
    now: Instant,
) {
    val ledger = PostgresEventLedger(this, tenant)
    val emissions = ArrayList<Pair<String, DynamicEventRecordPayload>>(2)
    if (!locked.isRoot) {
        val completionSourceId = "completion-commit:$failureCommitId"
        emissions += DynamicEventId.Completed(locked.agentId).encode() to DynamicEventRecordPayload(
            ownerAgentId = locked.parentAgentId,
            body = DynamicEventBody.SubagentCompleted(
                childAgentId = locked.agentId,
                parentAgentId = locked.parentAgentId,
                outcome = AgentCompletionOutcome.Failure,
                reason = failureMessage,
                sourceEventId = completionSourceId,
            ),
        )
    }
    emissions += DynamicEventId.Stopped(locked.agentId, locked.turnClock).encode() to DynamicEventRecordPayload(
        body = DynamicEventBody.AgentStopped(locked.agentId, locked.turnClock),
    )
    emissions.sortWith(compareBy(CollateCComparator) { it.first })
    val wakeups = ArrayList<DirectWakeup>()
    for ((eventId, payload) in emissions) {
        ledger.recordEmission(eventId, payload, now)?.let { wakeups.addAll(it) }
    }
    wakeups.sortBy { it.agentId.value }
    for (wakeup in wakeups) {
        ledger.enqueueDirectWakeup(wakeup.agentId, wakeup.command, wakeup.createdAt)
    }
}

private fun JdbcTransaction.sealOpenWithExistingFailureReceiptInTx(
    database: PostgresDatabase,
    jdbc: Connection,
    tenant: TenantId,
    locked: LockedAgentMetadata,
    existingReceipt: LockedSourceReceipt,
    failureMessage: String,
    acpCursorSchema: PostgresAcpCursorSchema,
    projectionWriteSink: AgentProjectionWriteSink?,
): CloudAcpLostOwnerFailureOutcome.Settled {
    val before = captureAgentDurableSnapshot(locked.agentId)
    revokeAcpSessionCursorInTx(jdbc, locked.agentId, acpCursorSchema)
    val latestAsks = latestAskUserEntries(locked.agentId.value)
    val filteredAsks = latestAsks.filterNot { it.isPendingAcpNative() }.takeIf { it.size != latestAsks.size }
    val now = readPgClockTimestamp(jdbc)
    val updatedIndex = if (filteredAsks != null) {
        val nextIndex = readLatestCommitIndex(jdbc, locked.agentId) + 1L
        val askCommits = listOf<AgentCommit>(AskUserSnapshot(filteredAsks))
        validateStoredCommitBatch(askCommits)
        insertCommitBatchReturningTargetId(
            jdbc = jdbc,
            agentId = locked.agentId,
            commitIndex = nextIndex,
            commits = askCommits,
            timestamp = now,
            sourcePartIndex = null,
            sourceEventId = null,
        )
        touchAgentTimestampsV34InTx(locked.agentId, nextIndex, now)
        nextIndex
    } else {
        readLatestCommitIndex(jdbc, locked.agentId)
    }
    sealOpenTurnToParkedInTx(jdbc, locked.agentId, locked.revertClock, locked.turnClock)
    emitAcpFailureAndStopEventsInTx(
        tenant = tenant,
        locked = locked,
        failureCommitId = existingReceipt.commitId,
        failureMessage = failureMessage,
        now = now,
    )
    settleAndDispatchAgentProjectionInTx(
        database = database,
        agentId = locked.agentId,
        before = before,
        explicitSink = projectionWriteSink,
    )
    return CloudAcpLostOwnerFailureOutcome.Settled(
        updatedHead = TimelineHead(locked.revertClock, updatedIndex),
        withdrawnAcpNativeAsks = filteredAsks != null,
    )
}

private suspend fun reconcileLostAcpFailureResponse(
    database: PostgresDatabase,
    dispatcher: CoroutineDispatcher,
    agentId: AgentId,
    expectedRevertClock: RevertClock,
    expectedTurnClock: TurnClock,
    failureReceipt: String,
    originalFailure: Exception,
): CloudAcpLostOwnerFailureOutcome = try {
    database.suspendTransaction(
        isolation = PostgresTransactionIsolation.RepeatableReadReadOnly,
        dispatcher = dispatcher,
    ) {
        val jdbc = connection.connection as Connection
        val row = jdbc.prepareStatement(
            """
            SELECT a.revert_clock,
                   a.turn_clock,
                   a.turn_status,
                   a.cancelling_handoff_pending,
                   c.commit_index,
                   c.commit_type,
                   COALESCE((SELECT MAX(ac.commit_index) FROM agent_commits ac WHERE ac.agent_id = a.agent_id), 0) AS latest_index,
                   EXISTS (
                       SELECT 1
                       FROM agent_commits ask
                       WHERE ask.agent_id = a.agent_id
                         AND ask.commit_index = c.commit_index
                         AND ask.commit_type = 'Snapshot.AskUser'
                   ) AS has_ask_snapshot
            FROM agents a
            LEFT JOIN agent_commits c
              ON c.agent_id = a.agent_id
             AND c.source_event_id = ?
            WHERE a.agent_id = ?
            LIMIT 1
            """.trimIndent(),
        ).use { stmt ->
            stmt.setString(1, failureReceipt)
            stmt.setInt(2, agentId.value)
            stmt.executeQuery().use { rs ->
                if (!rs.next()) {
                    null
                } else {
                    val revertClock = RevertClock(rs.getLong(1))
                    val turnClock = TurnClock(rs.getLong(2))
                    val turnStatus = parsePostgresTurnStatus(rs.getString(3), turnClock, agentId)
                    val handoffPending = rs.getBoolean(4)
                    val receiptIndex = rs.getLong(5).takeUnless { rs.wasNull() }
                    val receiptType = rs.getString(6)
                    val latestIndex = rs.getLong(7)
                    val hasAskSnapshot = rs.getBoolean(8) && !rs.wasNull()
                    if (revertClock == expectedRevertClock &&
                        turnClock == expectedTurnClock &&
                        turnStatus == TurnStatus.Parked &&
                        !handoffPending &&
                        receiptIndex != null &&
                        receiptType == CommitType.CompletedFailure.wireName
                    ) {
                        CloudAcpLostOwnerFailureOutcome.Settled(
                            updatedHead = TimelineHead(expectedRevertClock, latestIndex),
                            withdrawnAcpNativeAsks = hasAskSnapshot,
                        )
                    } else {
                        null
                    }
                }
            }
        }
        row ?: CloudAcpLostOwnerFailureOutcome.Unproven(
            detail = "ACP lost-owner failure transaction outcome unproven for agent=${agentId.value} " +
                "turn=${expectedTurnClock.value}: ${originalFailure.message ?: originalFailure::class.simpleName}",
            cause = originalFailure,
        )
    }
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (handoff: StorageHandoff) {
    throw handoff
} catch (reconcileFailure: Exception) {
    originalFailure.addSuppressed(reconcileFailure)
    CloudAcpLostOwnerFailureOutcome.Unproven(
        detail = "Could not verify lost ACP lost-owner failure response for agent=${agentId.value} " +
            "turn=${expectedTurnClock.value}: ${originalFailure.message ?: originalFailure::class.simpleName}",
        cause = originalFailure,
    )
}

/**
 * Required bindings for Watchdog third-branch reconciliation (§3 branch 3 & §7).
 * Carries no fabricated defaults for PG 3-state sealing, R5 continuity, durable state/debt reads,
 * or §7 ACP lost-owner failure settlement.
 */
public class CloudWatchdogReconciliationDependencies(
    public val database: PostgresDatabase,
    public val turnStore: TurnStore,
    public val durableStateReader: CloudWatchdogDurableStateReader,
    public val continuityCheck: CloudRunGenerationContinuityCheck,
    public val checkAdmission: () -> Unit,
    public val turnSealer: CloudLostOwnerTurnSealer,
    public val acpLostOwnerFailure: CloudAcpLostOwnerFailurePort,
    public val dispatcher: CoroutineDispatcher = database.ioDispatcher,
    public val onTurnSettled: (suspend (AgentId, AgentTurnSettlement) -> Unit)? = null,
)

private suspend fun notifyTurnSettledBestEffort(
    agentId: AgentId,
    settlement: AgentTurnSettlement,
    onTurnSettled: (suspend (AgentId, AgentTurnSettlement) -> Unit)?,
) {
    if (!settlement.withdrawnAcpNativeAsks || settlement.updatedHead == null || onTurnSettled == null) return
    try {
        onTurnSettled(agentId, settlement)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (handoff: StorageHandoff) {
        throw handoff
    } catch (failure: Exception) {
        turnPersistenceLogger.warn(failure) {
            "Failed to publish ACP ask withdrawal after Watchdog turn settlement for agent=${agentId.value}."
        }
    }
}

private fun dispositionForVerifiedDurableState(
    durable: CloudDurableTurnState,
    cleanAcpCallLeaseId: TurnLeaseId?,
): WatchdogClaimDisposition {
    when (val debt = durable.cancellationDebt) {
        CloudCancellationDebtState.Unproven ->
            return WatchdogClaimDisposition.Blocked("Durable cancellation debt status is unproven.")
        is CloudCancellationDebtState.Pending ->
            return WatchdogClaimDisposition.Blocked(
                "Durable cancellation debt pending (turnClock=${debt.turnClock?.value}); refusing ordinary claim release.",
            )
        CloudCancellationDebtState.Clear -> Unit
    }
    return when (durable.turnStatus) {
        TurnStatus.Open,
        TurnStatus.Interrupted,
        -> WatchdogClaimDisposition.WakeWithoutResume(cleanAcpCallLeaseId = cleanAcpCallLeaseId)
        TurnStatus.Parked -> {
            if (durable.state.wakesWithoutControls(durable.stateCommitIndex, durable.pausedThrough)) {
                WatchdogClaimDisposition.WakeWithoutResume(cleanAcpCallLeaseId = cleanAcpCallLeaseId)
            } else {
                WatchdogClaimDisposition.WakeIfQueuedOrDisarm(cleanAcpCallLeaseId = cleanAcpCallLeaseId)
            }
        }
    }
}

/**
 * Reconciles one claimed [WatchdogEntry] under RL33 §3 branch 3 & §7:
 * 1. Fails closed when admission is closed or run-generation continuity is unproven.
 * 2. Diverts `Cancelling` and durable cancellation debt before any lost-owner sealing.
 * 3. Excludes unissued expirations (`turnClock == null` or pre-bound higher clock after serializing
 *    past any in-flight `beginTurn` without Redis calls under PG lock) from lost-owner failure,
 *    verifying prior state and handing back to fresh (`L`) without synthetic `Resume`.
 * 4. For confirmed non-cancelling lost-owner open clock `k`, seals via [CloudLostOwnerTurnSealer]
 *    (`Parked` / `Interrupted`) or routes unsettled ACP to [CloudAcpLostOwnerFailurePort].
 * 5. Returns `cleanAcpCallLeaseId` ONLY after proving `k` is sealed, unissued, or physically deleted.
 */
public suspend fun reconcileClaimedWatchdogEntry(
    entry: WatchdogEntry,
    dependencies: CloudWatchdogReconciliationDependencies,
): WatchdogClaimDisposition {
    dependencies.checkAdmission()
    if (!dependencies.continuityCheck.isContinuous()) {
        return WatchdogClaimDisposition.Blocked(
            "Redis run generation continuity is unproven before Watchdog reconciliation for agent=${entry.agentId.value}.",
        )
    }
    val expired = entry.expiredTurn
    if (expired != null && expired.phase is TurnPhase.Cancelling) {
        return WatchdogClaimDisposition.WakeWithoutResume(cleanAcpCallLeaseId = null)
    }
    val proposedClock = expired?.takeUnless { it.leaseId.isParkedStopLease() }?.turnClock
    if (expired != null && proposedClock != null && proposedClock.value > 0L && expired.workBoundary == null) {
        // Serialize after any in-flight beginTurn on agents(agentId); never call Redis under PG lock.
        dependencies.database.suspendTransactionRetryingDrift(dependencies.dispatcher) {
            lockSingleAgentInTree(entry.agentId)
        }
        val recovery = dependencies.turnStore.inspectTurnRecoveryState(entry.agentId)
        val retained = recovery.retainedState
        if (recovery.liveTurn != null || !recovery.hasActiveClaim ||
            retained?.leaseId != expired.leaseId || retained.turnClock != proposedClock
        ) {
            return WatchdogClaimDisposition.Blocked(
                "Watchdog claim superseded during in-flight beginTurn barrier for agent=${entry.agentId.value} lease=${expired.leaseId.value}.",
            )
        }
    }
    repeat(MAX_WATCHDOG_DRIFT_RETRIES) {
        currentCoroutineContext().ensureActive()
        dependencies.checkAdmission()
        if (!dependencies.continuityCheck.isContinuous()) {
            return WatchdogClaimDisposition.Blocked(
                "Redis run generation continuity lost during Watchdog reconciliation for agent=${entry.agentId.value}.",
            )
        }
        val snapshot = when (val read = dependencies.durableStateReader.read(entry.agentId)) {
            CloudWatchdogDurableSnapshot.PhysicallyDeleted -> {
                val cleanLease = expired?.leaseId?.takeUnless { it.isParkedStopLease() }
                return WatchdogClaimDisposition.DiscardPhysicallyDeleted(cleanAcpCallLeaseId = cleanLease)
            }
            CloudWatchdogDurableSnapshot.OwnerUnavailable ->
                return WatchdogClaimDisposition.Blocked(
                    "Physical agent=${entry.agentId.value} still exists while owner is unavailable; refusing discard.",
                )
            is CloudWatchdogDurableSnapshot.Active -> read.state
        }
        val durable = snapshot.durable
        when (val debt = durable.cancellationDebt) {
            CloudCancellationDebtState.Unproven ->
                return WatchdogClaimDisposition.Blocked(
                    "Durable cancellation debt status is unproven for agent=${entry.agentId.value}.",
                )
            is CloudCancellationDebtState.Pending ->
                return WatchdogClaimDisposition.Blocked(
                    "Durable cancellation debt pending for agent=${entry.agentId.value} " +
                        "turnClock=${debt.turnClock?.value}; refusing ordinary lost-owner handling.",
                )
            CloudCancellationDebtState.Clear -> Unit
        }
        if (expired == null || expired.leaseId.isParkedStopLease()) {
            return dispositionForVerifiedDurableState(durable, cleanAcpCallLeaseId = null)
        }
        val clock = expired.turnClock
        if (clock == null || clock.value <= 0L) {
            // Unissued empty-clock expiration: verify prior state and hand back to fresh without lost-owner failure.
            return dispositionForVerifiedDurableState(durable, cleanAcpCallLeaseId = expired.leaseId)
        }
        if (durable.turnClock.value < clock.value) {
            return if (expired.workBoundary == null) {
                // Unissued pre-bound higher clock: verify prior state and hand back to fresh without sealing prior clock.
                dispositionForVerifiedDurableState(durable, cleanAcpCallLeaseId = expired.leaseId)
            } else {
                WatchdogClaimDisposition.Blocked(
                    "Bound expired turnClock=${clock.value} exceeds PG turn_clock=${durable.turnClock.value} for agent=${entry.agentId.value}.",
                )
            }
        }
        if (durable.turnClock.value > clock.value || durable.turnStatus != TurnStatus.Open) {
            // Exact expired clock is already sealed or superseded; never touch successor.
            return dispositionForVerifiedDurableState(durable, cleanAcpCallLeaseId = expired.leaseId)
        }
        if (!dependencies.continuityCheck.isContinuous()) {
            return WatchdogClaimDisposition.Blocked(
                "Redis run generation continuity unproven before sealing lost-owner turn=${clock.value} for agent=${entry.agentId.value}.",
            )
        }
        when (val action = classifyLostOwnerTurn(snapshot)) {
            is CloudLostOwnerAction.Violation ->
                return WatchdogClaimDisposition.Blocked(
                    "Lost-owner invariant violation for agent=${entry.agentId.value} turn=${clock.value}: ${action.detail}",
                )
            CloudLostOwnerAction.SealToParked,
            CloudLostOwnerAction.SealToInterrupted,
            -> {
                val target = if (action is CloudLostOwnerAction.SealToInterrupted) TurnStatus.Interrupted else TurnStatus.Parked
                when (val outcome = dependencies.turnSealer.sealLostOwnerTurn(entry.agentId, durable.revertClock, clock, target)) {
                    is CloudLostOwnerTurnSealOutcome.Sealed -> {
                        notifyTurnSettledBestEffort(entry.agentId, outcome.settlement, dependencies.onTurnSettled)
                        return if (outcome.targetStatus == TurnStatus.Interrupted) {
                            WatchdogClaimDisposition.WakeWithoutResume(cleanAcpCallLeaseId = expired.leaseId)
                        } else {
                            WatchdogClaimDisposition.WakeIfQueuedOrDisarm(cleanAcpCallLeaseId = expired.leaseId)
                        }
                    }
                    CloudLostOwnerTurnSealOutcome.SnapshotDrifted -> Unit
                    is CloudLostOwnerTurnSealOutcome.Unproven ->
                        return WatchdogClaimDisposition.Blocked(
                            "Lost-owner seal unproven for agent=${entry.agentId.value} turn=${clock.value}: ${outcome.detail}",
                        )
                }
            }
            CloudLostOwnerAction.SettleAcpFailure -> {
                when (
                    val outcome = dependencies.acpLostOwnerFailure.settleLostOwnerFailure(
                        agentId = entry.agentId,
                        expectedRevertClock = durable.revertClock,
                        expectedTurnClock = clock,
                        expiredLeaseId = expired.leaseId,
                    )
                ) {
                    is CloudAcpLostOwnerFailureOutcome.Settled -> {
                        if (outcome.withdrawnAcpNativeAsks && outcome.updatedHead != null) {
                            notifyTurnSettledBestEffort(
                                agentId = entry.agentId,
                                settlement = AgentTurnSettlement(
                                    stopped = true,
                                    updatedHead = outcome.updatedHead,
                                    withdrawnAcpNativeAsks = true,
                                ),
                                onTurnSettled = dependencies.onTurnSettled,
                            )
                        }
                        return WatchdogClaimDisposition.WakeIfQueuedOrDisarm(cleanAcpCallLeaseId = expired.leaseId)
                    }
                    CloudAcpLostOwnerFailureOutcome.SnapshotDrifted -> Unit
                    is CloudAcpLostOwnerFailureOutcome.Unproven ->
                        return WatchdogClaimDisposition.Blocked(
                            "ACP lost-owner failure unproven for agent=${entry.agentId.value} turn=${clock.value}: ${outcome.detail}",
                        )
                }
            }
        }
    }
    return WatchdogClaimDisposition.Blocked(
        "Watchdog durable snapshot drifted repeatedly for agent=${entry.agentId.value}; retaining claim.",
    )
}

private suspend fun launchManagedCloudTurn(
    agentId: AgentId,
    turnScope: CoroutineScope,
    openRuntime: suspend (AgentId) -> AgentRuntime?,
    checkAdmission: () -> Unit,
    diagnosticContext: String,
    onStorageHandoff: () -> Unit = {},
): CloudTurnHandoffOutcome {
    checkAdmission()
    val runtime = openRuntime(agentId) ?: return CloudTurnHandoffOutcome.Skipped
    checkAdmission()
    val handoff = CompletableDeferred<CloudTurnHandoffOutcome>()
    val reportedFailures = TurnReportedFailures()
    // turnScope outlives the caller; carry the resolved active owner across the handoff.
    val turn = turnScope.async(
        CoroutineName("cloud-turn-agent-${agentId.value}") + reportedFailures + userContextElement(currentUser()),
    ) {
        runtime.drainControls(onLeaseAcquired = { handoff.complete(CloudTurnHandoffOutcome.HandedOff) })
    }
    turn.invokeOnCompletion { failure ->
        when {
            failure == null -> handoff.complete(CloudTurnHandoffOutcome.Skipped)
            failure is TurnAlreadyActiveException -> handoff.complete(CloudTurnHandoffOutcome.AlreadyActive)
            failure is StorageHandoff -> {
                // Close worker admission both before and after lease handoff; before handoff, fail
                // the pending handoff exceptionally so TurnWakeup returns false and leaves the PEL entry.
                runCatching { onStorageHandoff() }
                handoff.completeExceptionally(failure)
            }
            failure is TurnRecoveryPendingException -> handoff.complete(CloudTurnHandoffOutcome.RecoveryPending)
            failure is TurnStartInvalidatedException -> handoff.complete(CloudTurnHandoffOutcome.StartInvalidated)
            failure is RecoverableTurnInterruptionException ->
                handoff.complete(CloudTurnHandoffOutcome.Blocked(failure.message ?: "Recoverable turn interruption.", failure))
            failure is BackendStopping -> handoff.completeExceptionally(failure)
            else -> {
                val recordedBeforeHandoff = handoff.completeExceptionally(failure)
                if (!recordedBeforeHandoff && failure !is CancellationException) {
                    if (reportedFailures.isReported(failure)) {
                        turnPersistenceLogger.debug(failure) {
                            "$diagnosticContext Turn failed after lease handoff for agent=${agentId.value} (already logged by runtime)."
                        }
                    } else {
                        turnPersistenceLogger.warn(failure) {
                            "$diagnosticContext Turn failed after lease handoff for agent=${agentId.value}."
                        }
                    }
                }
            }
        }
    }
    return handoff.await()
}

/**
 * Single-agent managed fresh-lease handoff for RL33 §3's second branch (unowned non-parked turn or
 * durable cancellation debt). Excludes live leases, retained states, and active Watchdog claims;
 * refuses normal fresh handoff when run-generation continuity is unproven; never interprets an
 * absent Redis owner as lost ownership and never directly seals PG. Competes for the exact same
 * fresh lease as normal wakeups via [freshRuntimeOpener] (`TurnStore.startTurn`, never
 * `startTurnForWakeup`) on [turnScope].
 */
public suspend fun handoffUnownedCloudTurn(
    agentId: AgentId,
    turnStore: TurnStore,
    turnScope: CoroutineScope,
    durableStateReader: CloudDurableTurnStateReader,
    continuityCheck: CloudRunGenerationContinuityCheck,
    freshRuntimeOpener: CloudFreshTurnRuntimeOpener,
    checkAdmission: () -> Unit,
    onStorageHandoff: () -> Unit = {},
): CloudTurnHandoffOutcome {
    checkAdmission()
    if (!continuityCheck.isContinuous()) {
        return CloudTurnHandoffOutcome.Blocked(
            "Redis run generation continuity is unproven before unowned fresh handoff for agent=${agentId.value}.",
        )
    }
    val recovery = turnStore.inspectTurnRecoveryState(agentId)
    if (recovery.liveTurn != null) return CloudTurnHandoffOutcome.AlreadyActive
    if (recovery.retainedState != null || recovery.hasActiveClaim) {
        return CloudTurnHandoffOutcome.RecoveryPending
    }
    val controls = try {
        turnStore.listRawControlsWithVersion(agentId)
    } catch (_: TurnAgentDeletedException) {
        return CloudTurnHandoffOutcome.Skipped
    }
    val durable = durableStateReader.read(agentId) ?: return CloudTurnHandoffOutcome.Skipped
    when (val decision = classifyCloudTurnEntry(durable, controls)) {
        CloudTurnEntryDecision.SkipIdle -> return CloudTurnHandoffOutcome.Skipped
        is CloudTurnEntryDecision.Blocked -> return CloudTurnHandoffOutcome.Blocked(decision.detail)
        is CloudTurnEntryDecision.Enter -> Unit
    }
    if (!continuityCheck.isContinuous()) {
        return CloudTurnHandoffOutcome.Blocked(
            "Redis run generation continuity lost before launching fresh handoff for agent=${agentId.value}.",
        )
    }
    return try {
        launchManagedCloudTurn(
            agentId = agentId,
            turnScope = turnScope,
            openRuntime = freshRuntimeOpener::openFreshRuntime,
            checkAdmission = checkAdmission,
            diagnosticContext = "Unowned-recovery",
            onStorageHandoff = onStorageHandoff,
        )
    } catch (cancellation: CancellationException) {
        currentCoroutineContext().ensureActive()
        CloudTurnHandoffOutcome.Blocked(
            "Unowned fresh handoff cancelled before lease acquisition for agent=${agentId.value}.",
            cancellation,
        )
    }
}

public suspend fun handleCloudTurnWakeup(
    agentId: AgentId,
    turnStore: TurnStore,
    sessionRepository: KodexSessionRepository,
    turnScope: CoroutineScope,
    durableStateReader: CloudDurableTurnStateReader,
    continuityCheck: CloudRunGenerationContinuityCheck,
    freshRuntimeOpener: CloudFreshTurnRuntimeOpener,
    checkAdmission: () -> Unit,
    onStorageHandoff: () -> Unit = {},
) {
    try {
        checkAdmission()
        if (!continuityCheck.isContinuous()) {
            throw RecoverableTurnInterruptionException(
                "Redis run generation continuity is unproven before wakeup handoff for agent=${agentId.value}.",
            )
        }
        turnStore.clearWakeup(agentId)
        val recovery = turnStore.inspectTurnRecoveryState(agentId)
        if (recovery.liveTurn != null) return
        val retained = recovery.retainedState
        if (recovery.hasActiveClaim || (retained != null && retained.phase !is TurnPhase.Cancelling)) {
            throw TurnRecoveryPendingException(
                "Pending Watchdog recovery holds agent=${agentId.value} before wakeup handoff.",
            )
        }
        val openRuntime: suspend (AgentId) -> AgentRuntime? = if (retained != null) {
            // A released Stop is work even when no control was queued.
            sessionRepository::newRuntime
        } else {
            val controls = try {
                turnStore.listRawControlsWithVersion(agentId)
            } catch (_: TurnAgentDeletedException) {
                return
            }
            val durable = durableStateReader.read(agentId) ?: return
            when (val decision = classifyCloudTurnEntry(durable, controls)) {
                CloudTurnEntryDecision.SkipIdle -> return
                is CloudTurnEntryDecision.Blocked ->
                    throw RecoverableTurnInterruptionException(
                        "Wakeup blocked for agent=${agentId.value}: ${decision.detail}",
                    )
                is CloudTurnEntryDecision.Enter -> when (decision.reason) {
                    CloudTurnEntryReason.UnclosedOpenTurn,
                    CloudTurnEntryReason.InterruptedTurn,
                    CloudTurnEntryReason.CancellationDebt,
                    -> {
                        if (!continuityCheck.isContinuous()) {
                            throw RecoverableTurnInterruptionException(
                                "Redis run generation continuity lost before fresh wakeup handoff for agent=${agentId.value} (${decision.reason}).",
                            )
                        }
                        freshRuntimeOpener::openFreshRuntime
                    }
                    CloudTurnEntryReason.EffectiveControls,
                    CloudTurnEntryReason.ImmediateAwaitOutcome,
                    CloudTurnEntryReason.UnpausedResuming,
                    -> sessionRepository::newRuntime
                }
            }
        }
        when (val outcome = launchManagedCloudTurn(agentId, turnScope, openRuntime, checkAdmission, "Wakeup-driven", onStorageHandoff)) {
            CloudTurnHandoffOutcome.HandedOff,
            CloudTurnHandoffOutcome.Skipped,
            CloudTurnHandoffOutcome.AlreadyActive,
            -> Unit
            CloudTurnHandoffOutcome.RecoveryPending ->
                throw TurnRecoveryPendingException("Expired turn recovery is pending for agent=${agentId.value}.")
            CloudTurnHandoffOutcome.StartInvalidated ->
                throw TurnStartInvalidatedException("Turn start eligibility invalidated for agent=${agentId.value}.")
            is CloudTurnHandoffOutcome.Blocked ->
                throw (outcome.cause as? RecoverableTurnInterruptionException)
                    ?: RecoverableTurnInterruptionException(outcome.detail, outcome.cause)
        }
    } catch (cancellation: CancellationException) {
        currentCoroutineContext().ensureActive()
        // The worker treats cancellation as business Stop. Before handoff, leave the wakeup pending instead.
        throw IllegalStateException("Wakeup cancelled before lease handoff for agent=${agentId.value}.", cancellation)
    }
}
