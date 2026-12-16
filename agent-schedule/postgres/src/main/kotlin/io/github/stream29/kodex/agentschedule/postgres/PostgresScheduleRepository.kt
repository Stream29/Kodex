@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.agentschedule.postgres

import io.github.stream29.kodex.agentstorage.postgres.eventrouter.defaultAcpControlEncoder
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentschedule.contract.ScheduleRepository
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.DynamicEventId
import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.encode
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.agentstorage.postgres.LockOrderDriftException
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.RowLockMode
import io.github.stream29.kodex.agentstorage.postgres.SchedulesTable
import io.github.stream29.kodex.agentstorage.postgres.PostgresSessionType
import io.github.stream29.kodex.agentstorage.postgres.TreeLockMode
import io.github.stream29.kodex.agentstorage.postgres.acquireSessionTreeSharedLock
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.DynamicEventAuthScope
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.DynamicEventBody
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.DynamicEventErrorCode
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.DynamicEventException
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.DynamicEventRecordPayload
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.EventAwaitRecord
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.emitDynamicEventInTx
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.ensurePendingDynamicEventInTx
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.lockDynamicEventsAscending
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.pgNotifyChannel
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.registerOwnerInterestInTx
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.retireEventsInStrictOrder
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.schedulesChangedChannel
import io.github.stream29.kodex.agentstorage.postgres.lockAgentsAscending
import io.github.stream29.kodex.agentstorage.postgres.pgClockTimestamp
import io.github.stream29.kodex.agentstorage.postgres.suspendTransactionRetryingDrift
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.scheduler.contract.CronExpression
import io.github.stream29.kodex.scheduler.contract.Guard
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.FireScheduleJob
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.scheduleFireJobRef
import io.github.stream29.kodex.scheduler.contract.JobRef
import io.github.stream29.kodex.scheduler.contract.JobStatus
import io.github.stream29.kodex.scheduler.contract.Mutation
import io.github.stream29.kodex.scheduler.contract.ScheduleSpec
import io.github.stream29.kodex.scheduler.contract.nextCronTriggerAt
import io.github.stream29.kodex.scheduler.contract.normalizeJobInstant
import io.github.stream29.kodex.scheduler.postgres.PgEffect
import io.github.stream29.kodex.scheduler.postgres.PgHandlers
import io.github.stream29.kodex.scheduler.postgres.withJobAdministration
import io.github.stream29.kodex.scheduler.postgres.withJobs
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.datetime.TimeZone
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.vendors.ForUpdateOption.PostgreSQL
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insertReturning
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.update
import java.sql.Connection
import java.sql.ResultSet
import java.time.OffsetDateTime
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.toKotlinInstant

/** A child agent cannot be the target of a schedule; map this to INVALID_SCHEDULE at ingress. */
public typealias NonRootScheduleTargetException = io.github.stream29.kodex.agentschedule.contract.NonRootScheduleTargetException

public fun fireScheduleJobRef(scheduleId: Long): JobRef<Long> = scheduleFireJobRef(scheduleId)

/** Binds the `schedule.fire` L0 handler onto a PostgreSQL scheduler engine. */
public fun PgHandlers.bindScheduleJob(schema: String) {
    bind(FireScheduleJob) { firing ->
        val scheduleId = firing.payload
        val fireSeq = firing.id.version.fireSeq
        val scheduledAt = firing.due
        PgEffect { now ->
            fireScheduleInTx(
                schema = schema,
                scheduleId = scheduleId,
                fireSeq = fireSeq,
                scheduledAt = scheduledAt,
                now = now,
            )
        }
    }
}

/**
 * Transactional effect for `FireScheduleJob` (§三):
 * - Pre-locks current `Fired(scheduleId, n)` and (for recurring cron) next `Fired(scheduleId, n + 1)`
 *   in strictly ascending `COLLATE "C"` order after locking the root tree (Level 1), root agent
 *   (Level 2), and `schedules(scheduleId)` (Level 4).
 * - Emits `Fired(scheduleId, n)` to the unified ledger (creating root's Owner outbox without
 *   unarchiving or reopening).
 * - Registers root Owner interest for `n + 1` in the same transaction for recurring schedules;
 *   deletes ONLY the `schedules` row for one-shot schedules (NEVER mutates `scheduled_jobs`!).
 * - If L0's post-effect lease re-verification fails, the entire transaction rolls back cleanly.
 */
public fun JdbcTransaction.fireScheduleInTx(
    schema: String,
    scheduleId: Long,
    fireSeq: Long,
    scheduledAt: Instant,
    now: Instant,
) {
    val jdbc = connection.connection as Connection
    val preRoot = jdbc.prepareStatement("SELECT root_agent_id FROM schedules WHERE schedule_id = ?").use { stmt ->
        stmt.setLong(1, scheduleId)
        stmt.executeQuery().use { rs -> if (rs.next()) AgentId(rs.getInt(1)) else null }
    } ?: return

    val specType = jdbc.prepareStatement(
        "SELECT spec_type FROM scheduled_jobs WHERE kind = 'schedule.fire' AND job_key = ?",
    ).use { stmt ->
        stmt.setString(1, scheduleId.toString())
        stmt.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
    } ?: return
    val isRecurring = specType != "one_shot"

    // Level 1: Root tree Shared lock.
    acquireSessionTreeSharedLock(preRoot)
    // Level 2: Root agent KEY SHARE (for Owner outbox FK & cache_nonce).
    val lockedRoot = lockAgentsAscending(mapOf(preRoot to RowLockMode.NoKeyUpdate))[preRoot] ?: return
    if (lockedRoot.rootAgentId != preRoot) {
        throw LockOrderDriftException("Schedule $scheduleId root $preRoot drifted.")
    }

    // Level 4: schedules(schedule_id) FOR UPDATE.
    val row = jdbc.prepareStatement(
        "SELECT root_agent_id, description FROM schedules WHERE schedule_id = ? FOR UPDATE",
    ).use { stmt ->
        stmt.setLong(1, scheduleId)
        stmt.executeQuery().use { rs ->
            if (!rs.next()) null else AgentId(rs.getInt(1)) to rs.getString(2)
        }
    } ?: return
    val (rootAgentId, description) = row
    if (rootAgentId != preRoot) {
        throw LockOrderDriftException("Schedule $scheduleId root changed from $preRoot to $rootAgentId.")
    }

    val currentEventId = DynamicEventId.Fired(scheduleId, fireSeq).encode()
    val nextEventId = if (isRecurring) {
        if (fireSeq == Long.MAX_VALUE) {
            throw DynamicEventException(
                DynamicEventErrorCode.GenerationExhausted,
                "Schedule $scheduleId fire_seq is exhausted.",
            )
        }
        DynamicEventId.Fired(scheduleId, fireSeq + 1L).encode()
    } else {
        null
    }

    // Level 6: Pre-ensure & pre-lock current and next events strictly in COLLATE "C" ascending order.
    val eventsToLock = listOfNotNull(currentEventId, nextEventId).sorted()
    for (eventId in eventsToLock) ensurePendingDynamicEventInTx(eventId)
    lockDynamicEventsAscending(eventsToLock)

    // Ensure current Owner interest is present and emit Fired(scheduleId, fireSeq).
    registerOwnerInterestInTx(currentEventId, ownerAgentId = rootAgentId, ownerEpoch = null)
    emitDynamicEventInTx(
        schema = schema,
        eventId = currentEventId,
        payload = DynamicEventRecordPayload(
            ownerAgentId = rootAgentId,
            authScope = DynamicEventAuthScope(rootAgentId = rootAgentId, agentId = rootAgentId),
            body = DynamicEventBody.ScheduleFired(
                scheduleId = scheduleId,
                rootAgentId = rootAgentId,
                fireSeq = fireSeq,
                description = description,
                scheduledAt = scheduledAt,
            ),
        ),
        now = now,
        allowInsertOnEmit = true,
        ownerTargetEpochOverride = lockedRoot.revertClock,
    )

    if (isRecurring && nextEventId != null) {
        registerOwnerInterestInTx(nextEventId, ownerAgentId = rootAgentId, ownerEpoch = null)
    } else {
        // OneShot: delete ONLY the business schedules row; L0 JobStore.succeed deletes scheduled_jobs.
        SchedulesTable.deleteWhere { SchedulesTable.scheduleId eq scheduleId }
        refreshScheduleSessionType(rootAgentId)
    }

    pgNotifyChannel(schedulesChangedChannel(schema))
}

/**
 * Collects all active schedule IDs and their current unfulfilled `Fired(scheduleId, n)` event IDs
 * for [rootAgentId] (used by `delete(root)` to retire schedules and cancel L0 jobs in total order).
 */
public fun JdbcTransaction.listRootScheduleIdsAndCurrentEvents(rootAgentId: AgentId): List<Pair<Long, String>> {
    val jdbc = connection.connection as Connection
    return jdbc.prepareStatement(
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
            buildList {
                while (rs.next()) {
                    val scheduleId = rs.getLong(1)
                    val fireSeq = rs.getLong(2).let { if (rs.wasNull() || it <= 0L) 1L else it }
                    add(scheduleId to DynamicEventId.Fired(scheduleId, fireSeq).encode())
                }
            }
        }
    }
}

/** Cancels all L0 `FireScheduleJob` entries for [scheduleIds] in strictly ascending `(kind C, job_key C)` order (Level 9). */
public fun JdbcTransaction.cancelScheduleJobsInOrder(scheduleIds: Collection<Long>) {
    if (scheduleIds.isEmpty()) return
    val refs = scheduleIds.toSet().map(::fireScheduleJobRef).sortedBy { it.key.value }
    withJobs {
        for (ref in refs) {
            cancelIfPresent(ref)
        }
    }
}

/**
 * PostgreSQL schedule repository backed by `schedules` + L0 `scheduled_jobs` + `dynamic_events`.
 *
 * Uses the shared [PostgresListenHub.scheduleWakeups] flow (zero dedicated LISTEN connection) to
 * advance [changesNonce] on remote mutations and reconnects.
 */
public class PostgresScheduleRepository internal constructor(
    private val database: PostgresDatabase,
    private val dispatcher: CoroutineDispatcher,
    private val requireAccess: () -> Unit,
    scope: CoroutineScope,
    scheduleWakeups: Flow<Unit>?,
    private val acpControlEncoder: ((EventAwaitRecord, EventOutcome) -> TurnControl)?,
) : ScheduleRepository, AutoCloseable {
    private val schema = database.config.schema
    private val mutableChangesNonce = MutableStateFlow(0L)
    public override val changesNonce: StateFlow<Long> = mutableChangesNonce.asStateFlow()

    private val wakeCollectorJob: Job? = scheduleWakeups?.let { flow ->
        scope.launch {
            flow.collect {
                mutableChangesNonce.update { it + 1L }
            }
        }
    }

    /** Broadcasts a schedule-change notification on the caller's open transaction. */
    public fun notifyChangesInTransaction(tx: JdbcTransaction) {
        tx.pgNotifyChannel(schedulesChangedChannel(schema))
    }

    /** Advances local [changesNonce] after an external transaction (such as root deletion) committed. */
    public fun bumpChangesNonce() {
        mutableChangesNonce.update { it + 1L }
    }

    private suspend fun <T> read(block: JdbcTransaction.() -> T): T =
        database.suspendTransaction(dispatcher) {
            requireAccess()
            block()
        }

    public override suspend fun create(
        agentId: AgentId,
        trigger: ScheduleTriggerSpec,
        description: String,
        zone: TimeZone,
    ): ScheduleRecord {
        currentCoroutineContext().ensureActive()
        validateTriggerSpec(trigger, zone)
        return withContext(NonCancellable) {
            val created = database.suspendTransactionRetryingDrift {
                requireAccess()
                // Level 1 -> Level 2 -> Level 3: lock root tree, root agent, and session (unarchiving if needed).
                acquireSessionTreeSharedLock(agentId)
                lockRootForScheduleCreation(agentId)

                val pgNow = pgClockTimestamp()
                val scheduleId = SchedulesTable.insertReturning(listOf(SchedulesTable.scheduleId)) {
                    it[rootAgentId] = agentId.value
                    it[SchedulesTable.description] = description
                    it[createdAt] = pgNow
                }.single()[SchedulesTable.scheduleId]
                refreshScheduleSessionType(agentId)

                // Level 6 & 7: register Fired(scheduleId, 1) Pending + root Owner interest in the same tx.
                val firstEventId = DynamicEventId.Fired(scheduleId, 1L).encode()
                ensurePendingDynamicEventInTx(firstEventId)
                registerOwnerInterestInTx(firstEventId, ownerAgentId = agentId, ownerEpoch = null)

                // Level 9: register L0 scheduled_jobs row.
                val l0Spec = resolveL0ScheduleSpec(trigger, pgNow, zone)
                val mutation = withJobs {
                    upsert(FireScheduleJob, scheduleId, l0Spec, Guard.Missing)
                }
                check(mutation is Mutation.Written) { "Failed to register L0 job for new schedule $scheduleId: $mutation" }

                pgNotifyChannel(schedulesChangedChannel(schema))
                checkNotNull(queryScheduleJoined(scheduleId)) { "Newly inserted schedule $scheduleId missing." }
            }
            mutableChangesNonce.update { it + 1L }
            created
        }
    }

    public override suspend fun list(agentId: AgentId): List<ScheduleRecord> = read {
        querySchedulesJoined(rootAgentId = agentId)
    }

    public override suspend fun listAll(): List<ScheduleRecord> = read {
        querySchedulesJoined(rootAgentId = null)
    }

    public override suspend fun get(scheduleId: Long): ScheduleRecord? = read {
        queryScheduleJoined(scheduleId)
    }

    public override suspend fun update(
        scheduleId: Long,
        trigger: ScheduleTriggerSpec?,
        description: String?,
        zone: TimeZone,
    ): ScheduleRecord? {
        currentCoroutineContext().ensureActive()
        if (trigger != null) validateTriggerSpec(trigger, zone)
        return withContext(NonCancellable) {
            val updated = database.suspendTransactionRetryingDrift {
                requireAccess()
                val jdbc = connection.connection as Connection
                val preRoot = jdbc.prepareStatement("SELECT root_agent_id FROM schedules WHERE schedule_id = ?").use { stmt ->
                    stmt.setLong(1, scheduleId)
                    stmt.executeQuery().use { rs -> if (rs.next()) AgentId(rs.getInt(1)) else null }
                } ?: return@suspendTransactionRetryingDrift null

                // Level 1: Shared lock on root tree.
                acquireSessionTreeSharedLock(preRoot)
                // Level 4: schedules(schedule_id) FOR UPDATE.
                val lockedRoot = jdbc.prepareStatement(
                    "SELECT root_agent_id FROM schedules WHERE schedule_id = ? FOR UPDATE",
                ).use { stmt ->
                    stmt.setLong(1, scheduleId)
                    stmt.executeQuery().use { rs -> if (rs.next()) AgentId(rs.getInt(1)) else null }
                } ?: return@suspendTransactionRetryingDrift null
                if (lockedRoot != preRoot) {
                    throw LockOrderDriftException("Schedule $scheduleId root drifted during update.")
                }

                if (description != null) {
                    val count = SchedulesTable.update({ SchedulesTable.scheduleId eq scheduleId }) {
                        it[SchedulesTable.description] = description
                    }
                    check(count == 1) { "Locked schedule $scheduleId could not be updated." }
                }

                if (trigger != null) {
                    val pgNow = pgClockTimestamp()
                    val l0Spec = resolveL0ScheduleSpec(trigger, pgNow, zone)
                    val ref = fireScheduleJobRef(scheduleId)
                    // Level 9: replace revision while preserving current fire_seq and Fired(scheduleId, n) interest!
                    val existingJob = withJobs { inspect(ref) }
                        ?: return@suspendTransactionRetryingDrift null
                    val mutation = if (existingJob.status == JobStatus.DeadLetter) {
                        withJobAdministration {
                            replaceDeadLetter(ref, existingJob.version, scheduleId, l0Spec)
                        }
                    } else {
                        withJobs {
                            upsert(FireScheduleJob, scheduleId, l0Spec, Guard.At(existingJob.version))
                        }
                    }
                    if (mutation !is Mutation.Written) {
                        throw LockOrderDriftException("Concurrent L0 job mutation on schedule $scheduleId: $mutation")
                    }
                }

                pgNotifyChannel(schedulesChangedChannel(schema))
                queryScheduleJoined(scheduleId)
            }
            if (updated != null) mutableChangesNonce.update { it + 1L }
            updated
        }
    }

    public override suspend fun delete(scheduleId: Long): Boolean {
        currentCoroutineContext().ensureActive()
        return withContext(NonCancellable) {
            val deleted = database.suspendTransactionRetryingDrift {
                requireAccess()
                val jdbc = connection.connection as Connection
                val pre = jdbc.prepareStatement(
                    """
                    SELECT s.root_agent_id, j.fire_seq
                    FROM schedules s
                    LEFT JOIN scheduled_jobs j ON j.kind = 'schedule.fire' AND j.job_key = s.schedule_id::text
                    WHERE s.schedule_id = ?
                    """.trimIndent(),
                ).use { stmt ->
                    stmt.setLong(1, scheduleId)
                    stmt.executeQuery().use { rs ->
                        if (!rs.next()) null else AgentId(rs.getInt(1)) to rs.getLong(2).let { if (rs.wasNull() || it <= 0L) 1L else it }
                    }
                } ?: return@suspendTransactionRetryingDrift false
                val (preRoot, preFireSeq) = pre
                val currentEventId = DynamicEventId.Fired(scheduleId, preFireSeq).encode()

                // Level 1 -> Level 2 -> Level 4 -> Level 5 -> Level 6 -> Level 7/8 -> Level 9 strictly ascending!
                val now = pgClockTimestamp()
                val proceeded = retireEventsInStrictOrder(
                    schema = schema,
                    retiringEventIds = setOf(currentEventId),
                    reason = "SCHEDULE_DELETED",
                    now = now,
                    extraTreeLocks = mapOf(preRoot to TreeLockMode.Shared),
                    extraAgentLocks = mapOf(preRoot to RowLockMode.NoKeyUpdate),
                    lockScheduleIds = setOf(scheduleId),
                    extraLevel9JobCancels = listOf(fireScheduleJobRef(scheduleId)),
                    verifyAfterLevel4 = { _, lockedScheduleRoots ->
                        val lockedRoot = lockedScheduleRoots[scheduleId] ?: return@retireEventsInStrictOrder false
                        if (lockedRoot != preRoot) {
                            throw LockOrderDriftException("Schedule $scheduleId root drifted during delete.")
                        }
                        val currentSeq = jdbc.prepareStatement(
                            "SELECT fire_seq FROM scheduled_jobs WHERE kind = 'schedule.fire' AND job_key = ?",
                        ).use { stmt ->
                            stmt.setString(1, scheduleId.toString())
                            stmt.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else null }
                        }
                        if (currentSeq != null && currentSeq != preFireSeq) {
                            throw LockOrderDriftException("Schedule $scheduleId fire_seq advanced from $preFireSeq to $currentSeq.")
                        }
                        true
                    },
                    acpControlEncoder = acpControlEncoder,
                )
                if (!proceeded) return@suspendTransactionRetryingDrift false

                val removed = SchedulesTable.deleteWhere { SchedulesTable.scheduleId eq scheduleId }
                if (removed == 0) return@suspendTransactionRetryingDrift false
                refreshScheduleSessionType(preRoot)
                pgNotifyChannel(schedulesChangedChannel(schema))
                true
            }
            if (deleted) mutableChangesNonce.update { it + 1L }
            deleted
        }
    }

    public suspend fun closeAndJoin() {
        withContext(NonCancellable) {
            wakeCollectorJob?.cancelAndJoin()
        }
    }

    override fun close() {
        wakeCollectorJob?.cancel()
    }
}

/** Opens a [PostgresScheduleRepository] backed by L0 `scheduled_jobs` and the shared [scheduleWakeups] flow. */
public fun CoroutineScope.PostgresScheduleRepository(
    database: PostgresDatabase,
    dispatcher: CoroutineDispatcher = database.ioDispatcher,
    requireAccess: () -> Unit = {},
    scheduleWakeups: Flow<Unit>? = null,
    acpControlEncoder: ((EventAwaitRecord, EventOutcome) -> TurnControl)? = ::defaultAcpControlEncoder,
): PostgresScheduleRepository = PostgresScheduleRepository(
    database = database,
    dispatcher = dispatcher,
    requireAccess = requireAccess,
    scope = this,
    scheduleWakeups = scheduleWakeups,
    acpControlEncoder = acpControlEncoder,
)

private fun validateTriggerSpec(trigger: ScheduleTriggerSpec, zone: TimeZone) {
    when (trigger) {
        is ScheduleTriggerSpec.At -> Unit
        is ScheduleTriggerSpec.DelaySeconds -> require(trigger.seconds > 0L) {
            "Schedule delay must be positive: ${trigger.seconds}"
        }
        is ScheduleTriggerSpec.Cron -> {
            val expr = CronExpression(trigger.expression.trim())
            // Eagerly verify zone + cron syntax.
            require(zone.id.isNotBlank()) { "TimeZone must not be blank." }
            expr.value
        }
    }
}

private fun resolveL0ScheduleSpec(
    trigger: ScheduleTriggerSpec,
    now: Instant,
    zone: TimeZone,
): ScheduleSpec = when (trigger) {
    is ScheduleTriggerSpec.At -> ScheduleSpec.OneShot(normalizeJobInstant(trigger.triggerAt))
    is ScheduleTriggerSpec.DelaySeconds -> ScheduleSpec.OneShot(normalizeJobInstant(now + trigger.seconds.seconds))
    is ScheduleTriggerSpec.Cron -> {
        val expr = CronExpression(trigger.expression.trim())
        val first = nextCronTriggerAt(expr, now, zone)
        ScheduleSpec.Cron(expr, zone, first)
    }
}

private fun JdbcTransaction.queryScheduleJoined(scheduleId: Long): ScheduleRecord? {
    val jdbc = connection.connection as Connection
    return jdbc.prepareStatement(
        """
        SELECT s.schedule_id, s.root_agent_id, s.description, s.created_at,
               j.scheduled_at, j.cron, j.zone_id, j.fire_seq, j.status, j.last_error
        FROM schedules s
        JOIN scheduled_jobs j ON j.kind = 'schedule.fire' AND j.job_key = s.schedule_id::text
        WHERE s.schedule_id = ?
        """.trimIndent(),
    ).use { stmt ->
        stmt.setLong(1, scheduleId)
        stmt.executeQuery().use { rs -> if (rs.next()) decodeScheduleTriggerAndRecord(rs) else null }
    }
}

private fun JdbcTransaction.querySchedulesJoined(rootAgentId: AgentId?): List<ScheduleRecord> {
    val jdbc = connection.connection as Connection
    val where = if (rootAgentId != null) "WHERE s.root_agent_id = ?" else ""
    return jdbc.prepareStatement(
        """
        SELECT s.schedule_id, s.root_agent_id, s.description, s.created_at,
               j.scheduled_at, j.cron, j.zone_id, j.fire_seq, j.status, j.last_error
        FROM schedules s
        JOIN scheduled_jobs j ON j.kind = 'schedule.fire' AND j.job_key = s.schedule_id::text
        $where
        ORDER BY j.scheduled_at ASC, s.schedule_id ASC
        """.trimIndent(),
    ).use { stmt ->
        if (rootAgentId != null) stmt.setInt(1, rootAgentId.value)
        stmt.executeQuery().use { rs ->
            buildList { while (rs.next()) add(decodeScheduleTriggerAndRecord(rs)) }
        }
    }
}

public fun decodeScheduleTriggerAndRecord(row: ResultSet): ScheduleRecord {
    val scheduleId = row.getLong("schedule_id")
    val agentId = AgentId(row.getInt("root_agent_id"))
    val description = row.getString("description")
    val createdAt = row.getObject("created_at", OffsetDateTime::class.java).toInstant().toKotlinInstant()
    val triggerAt = row.getObject("scheduled_at", OffsetDateTime::class.java).toInstant().toKotlinInstant()
    val cron = row.getString("cron")
    val zoneId = row.getString("zone_id")
    val fireSeq = row.getLong("fire_seq")
    val status = row.getString("status")
    val lastError = row.getString("last_error")
    return ScheduleRecord(
        scheduleId = scheduleId,
        agentId = agentId,
        triggerAt = triggerAt,
        cron = cron,
        description = description,
        createdAt = createdAt,
        zoneId = zoneId,
        nextFireEventId = DynamicEventId.Fired(scheduleId, fireSeq).encode(),
        deadLetterError = if (status == "dead_letter") lastError else null,
    )
}

/** Caller holds the tree lock; the root row serializes membership with archive and fire. */
private fun JdbcTransaction.lockRootForScheduleCreation(agentId: AgentId) {
    val agentRow = AgentsTable.select(AgentsTable.sessionType)
        .where { AgentsTable.agentId eq agentId.value }
        .forUpdate(PostgreSQL.ForNoKeyUpdate())
        .singleOrNull()
        ?: throw IllegalArgumentException("Schedule target agent ${agentId.value} does not exist.")
    when (PostgresSessionType.fromWireName(agentRow[AgentsTable.sessionType])) {
        PostgresSessionType.Subagent -> throw NonRootScheduleTargetException(agentId)
        PostgresSessionType.Archived -> throw IllegalArgumentException("Unarchive session ${agentId.value} before adding a schedule.")
        PostgresSessionType.Active, PostgresSessionType.Scheduled -> Unit
    }
}

private fun JdbcTransaction.refreshScheduleSessionType(agentId: AgentId) {
    val jdbc = connection.connection as Connection
    jdbc.prepareStatement(
        """
        UPDATE agents SET session_type = CASE
            WHEN EXISTS (SELECT 1 FROM schedules WHERE root_agent_id = ?) THEN 'Root.Scheduled'
            ELSE 'Root.Active' END
        WHERE agent_id = ? AND session_type IN ('Root.Active', 'Root.Scheduled')
        """.trimIndent(),
    ).use { stmt ->
        stmt.setInt(1, agentId.value)
        stmt.setInt(2, agentId.value)
        check(stmt.executeUpdate() == 1) { "Schedule target $agentId is not an active or scheduled session." }
    }
}
