package io.github.stream29.kodex.agentschedule.postgres

import io.github.stream29.kodex.agentschedule.LockedScheduleRoot
import io.github.stream29.kodex.agentschedule.ScheduleService
import io.github.stream29.kodex.agentschedule.ScheduleStore
import io.github.stream29.kodex.agentschedule.ScheduleTargetGuard
import io.github.stream29.kodex.agentschedule.ScheduleTargetStatus
import io.github.stream29.kodex.agentschedule.ScheduleTxContext
import io.github.stream29.kodex.agentschedule.ScheduleWakeupPort
import io.github.stream29.kodex.agentschedule.ScheduleWriteTransaction
import io.github.stream29.kodex.agentschedule.StoredScheduleRow
import io.github.stream29.kodex.agentschedule.StoredScheduleTrigger
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentschedule.contract.formatZonedCron
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresSessionType
import io.github.stream29.kodex.agentstorage.postgres.SchedulesTable
import io.github.stream29.kodex.agentstorage.postgres.acquireSessionTreeSharedLock
import io.github.stream29.kodex.agentstorage.postgres.lockAgentsAscending
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.eventbus.postgres.AgentTxLockPort
import io.github.stream29.kodex.eventbus.postgres.FireScheduleJob
import io.github.stream29.kodex.eventbus.postgres.LockOrderDriftException
import io.github.stream29.kodex.eventbus.postgres.PostgresEventLedger
import io.github.stream29.kodex.eventbus.postgres.RowLockMode
import io.github.stream29.kodex.eventbus.postgres.insertWakeupOutboxInTx
import io.github.stream29.kodex.eventbus.postgres.pgClockTimestamp
import io.github.stream29.kodex.eventbus.postgres.pgNotifyChannel
import io.github.stream29.kodex.eventbus.postgres.scheduleFireJobRef
import io.github.stream29.kodex.eventbus.postgres.schedulesChangedChannel
import io.github.stream29.kodex.eventbus.postgres.suspendTransactionRetryingDrift
import io.github.stream29.kodex.scheduler.contract.Guard
import io.github.stream29.kodex.scheduler.contract.JobSnapshot
import io.github.stream29.kodex.scheduler.contract.Mutation
import io.github.stream29.kodex.scheduler.contract.ScheduleSpec
import io.github.stream29.kodex.scheduler.contract.Version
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
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.statements.UpdateBuilder
import org.jetbrains.exposed.v1.core.vendors.ForUpdateOption.PostgreSQL
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insertReturning
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import java.sql.Connection
import java.sql.ResultSet
import java.time.OffsetDateTime
import kotlin.time.Instant
import kotlin.time.toKotlinInstant

/** Pure PostgreSQL schedule table persistence and L0 job binding backing [ScheduleService]. */
public class PostgresScheduleStore(
    private val database: PostgresDatabase,
    private val dispatcher: CoroutineDispatcher = database.ioDispatcher,
    private val requireAccess: () -> Unit = {},
    scope: CoroutineScope? = null,
    scheduleWakeups: Flow<Unit>? = null,
) : ScheduleStore, AutoCloseable {
    init {
        require(scheduleWakeups == null || scope != null) {
            "scheduleWakeups requires a CoroutineScope."
        }
    }

    private val schema: String = database.config.schema
    private val mutableChangesNonce = MutableStateFlow(0L)
    public val changesNonce: StateFlow<Long> = mutableChangesNonce.asStateFlow()
    private val wakeCollectorJob: Job? = scheduleWakeups?.let { flow ->
        checkNotNull(scope).launch { flow.collect { bumpChangesNonce() } }
    }

    public fun notifyChangesInTransaction(tx: JdbcTransaction) {
        tx.pgNotifyChannel(schedulesChangedChannel(schema))
    }

    public fun bumpChangesNonce() {
        mutableChangesNonce.update { it + 1L }
    }

    private suspend fun <T> read(block: JdbcTransaction.() -> T): T =
        database.suspendTransaction(dispatcher) {
            requireAccess()
            block()
        }

    public override suspend fun list(agentId: AgentId): List<ScheduleRecord> = read {
        querySchedulesJoined(rootAgentId = agentId)
    }

    public override suspend fun listAll(): List<ScheduleRecord> = read {
        querySchedulesJoined()
    }

    public override suspend fun get(scheduleId: Long): ScheduleRecord? = read {
        queryScheduleJoined(scheduleId)
    }

    public override suspend fun <T> write(block: ScheduleWriteTransaction.() -> T): T {
        currentCoroutineContext().ensureActive()
        return withContext(NonCancellable) {
            var committedChange = false
            val result = database.suspendTransactionRetryingDrift(dispatcher) {
                requireAccess()
                committedChange = false
                val txHandle = PgScheduleWriteTransaction(this, schema, pgClockTimestamp())
                block(txHandle).also {
                    committedChange = txHandle.changed
                }
            }
            if (committedChange) bumpChangesNonce()
            result
        }
    }

    public suspend fun closeAndJoin() {
        withContext(NonCancellable) { wakeCollectorJob?.cancelAndJoin() }
    }

    public override fun close() {
        wakeCollectorJob?.cancel()
    }
}

/** PostgreSQL implementation of [ScheduleTargetGuard] enforcing Level 1/2 locking and `Root.Scheduled` sync. */
public class PostgresScheduleTargetGuard(
    private val database: PostgresDatabase,
    private val dispatcher: CoroutineDispatcher = database.ioDispatcher,
    private val requireAccess: () -> Unit = {},
) : ScheduleTargetGuard {
    public override suspend fun isChildAgent(agentId: AgentId): Boolean =
        database.suspendTransaction(dispatcher) {
            requireAccess()
            AgentsTable.select(AgentsTable.parentAgentId)
                .where { AgentsTable.agentId eq agentId.value }
                .singleOrNull()
                ?.get(AgentsTable.parentAgentId) != null
        }

    public override fun lockAndInspectCreateTarget(
        tx: ScheduleTxContext,
        agentId: AgentId,
    ): ScheduleTargetStatus = tx.requirePostgresTransaction().lockAndInspectCreateTargetInTx(agentId)

    public override fun lockRootForUpdate(
        tx: ScheduleTxContext,
        rootAgentId: AgentId,
    ): LockedScheduleRoot? = tx.requirePostgresTransaction().lockRootForUpdateInTx(rootAgentId)

    public override fun refreshSessionType(tx: ScheduleTxContext, rootAgentId: AgentId) {
        tx.requirePostgresTransaction().refreshScheduleSessionTypeInTx(rootAgentId)
    }
}

/** PostgreSQL wakeup outbox writer forwarding fired schedules through `eventbus-postgres`. */
public class PostgresScheduleWakeupPort(
    private val schema: String,
    private val agentLocks: AgentTxLockPort? = null,
) : ScheduleWakeupPort {
    public constructor(database: PostgresDatabase) : this(
        schema = database.config.schema,
        agentLocks = database.agentLocks,
    )

    public override fun enqueueScheduleWakeup(
        tx: ScheduleTxContext,
        agentId: AgentId,
        command: TurnControl.Steer,
        createdAt: Instant,
    ) {
        val pgTx = tx.requirePostgresTransaction()
        val locks = agentLocks
        if (locks != null) {
            PostgresEventLedger(pgTx, schema, locks).enqueueDirectWakeup(
                agentId = agentId,
                command = command,
                eventId = null,
                createdAt = createdAt,
            )
        } else {
            pgTx.insertWakeupOutboxInTx(
                schema = schema,
                agentId = agentId,
                command = command,
                eventId = null,
                createdAt = createdAt,
            )
        }
    }
}

/** Binds L0 `schedule.fire` job execution to [service] inside the scheduler's lease-verified transaction. */
public fun PgHandlers.bindScheduleJob(service: ScheduleService, schema: String) {
    bind(FireScheduleJob) { firing ->
        PgEffect { now ->
            service.fireInTransaction(
                tx = PgScheduleWriteTransaction(this, schema, now),
                scheduleId = firing.payload,
                now = now,
            )
        }
    }
}

/** L0 checks the lease after this effect and rolls back the whole transaction on lease loss. */
public fun JdbcTransaction.fireScheduleInTx(service: ScheduleService, schema: String, scheduleId: Long, now: Instant) {
    service.fireInTransaction(
        tx = PgScheduleWriteTransaction(this, schema, now),
        scheduleId = scheduleId,
        now = now,
    )
}

/** Shared with the session catalog, which adds session metadata to the same projection. */
public const val ScheduleColumns: String =
    "s.schedule_id, s.root_agent_id, s.description, s.message, s.created_at, s.enabled, " +
        "s.trigger_kind, s.trigger_at, s.cron, s.zone_id, j.scheduled_at, j.status, j.last_error"
public const val ScheduleJoin: String =
    "FROM schedules s LEFT JOIN scheduled_jobs j ON j.kind = 'schedule.fire' AND j.job_key = s.schedule_id::text"
public const val ScheduleOrder: String =
    "ORDER BY s.enabled DESC, CASE WHEN s.enabled THEN j.scheduled_at ELSE NULL END ASC NULLS LAST, s.schedule_id ASC"

public fun decodeScheduleTriggerAndRecord(row: ResultSet): ScheduleRecord {
    val enabled = row.getBoolean("enabled")
    val time = if (enabled) "scheduled_at" else "trigger_at"
    return ScheduleRecord(
        scheduleId = row.getLong("schedule_id"),
        agentId = AgentId(row.getInt("root_agent_id")),
        triggerAt = row.getObject(time, OffsetDateTime::class.java)?.toInstant()?.toKotlinInstant(),
        cron = if (row.getString("trigger_kind") == "cron") formatZonedCron(row.getString("zone_id"), row.getString("cron")) else null,
        description = row.getString("description"),
        message = row.getString("message"),
        enabled = enabled,
        createdAt = row.getObject("created_at", OffsetDateTime::class.java).toInstant().toKotlinInstant(),
        deadLetterError = if (row.getString("status") == "dead_letter") row.getString("last_error") else null,
    )
}

internal class PgScheduleWriteTransaction(
    val tx: JdbcTransaction,
    private val schema: String,
    override val now: Instant,
) : ScheduleWriteTransaction {
    var changed: Boolean = false
        private set

    override fun markChanged() {
        if (!changed) {
            changed = true
            tx.pgNotifyChannel(schedulesChangedChannel(schema))
        }
    }

    override fun insertSchedule(
        rootAgentId: AgentId,
        description: String,
        message: String,
        createdAt: Instant,
        trigger: StoredScheduleTrigger,
    ): Long = SchedulesTable.insertReturning(listOf(SchedulesTable.scheduleId)) {
        it[SchedulesTable.rootAgentId] = rootAgentId.value
        it[SchedulesTable.description] = description
        it[SchedulesTable.message] = message
        it[SchedulesTable.createdAt] = createdAt
        it.setTrigger(trigger)
    }.single()[SchedulesTable.scheduleId]

    override fun lockScheduleTree(scheduleId: Long): AgentId? = tx.lockScheduleTreeInTx(scheduleId)

    override fun lockSchedule(scheduleId: Long, expectedRootAgentId: AgentId): StoredScheduleRow? =
        lockScheduleInTx(scheduleId, expectedRootAgentId)

    override fun updateScheduleRow(
        scheduleId: Long,
        description: String?,
        message: String?,
        enabled: Boolean,
        trigger: StoredScheduleTrigger?,
    ) {
        SchedulesTable.update({ SchedulesTable.scheduleId eq scheduleId }) {
            if (description != null) it[SchedulesTable.description] = description
            if (message != null) it[SchedulesTable.message] = message
            it[SchedulesTable.enabled] = enabled
            if (trigger != null) it.setTrigger(trigger)
        }
    }

    override fun incrementFireSeq(scheduleId: Long): Long =
        (tx.connection.connection as Connection).prepareStatement(
            "UPDATE schedules SET fire_seq = fire_seq + 1 WHERE schedule_id = ? RETURNING fire_seq",
        ).use { statement ->
            statement.setLong(1, scheduleId)
            statement.executeQuery().use { rows ->
                check(rows.next()) { "Missing schedule $scheduleId while incrementing fire_seq." }
                rows.getLong(1)
            }
        }

    override fun deleteLockedSchedule(scheduleId: Long) {
        check(SchedulesTable.deleteWhere { SchedulesTable.scheduleId eq scheduleId } == 1)
    }

    override fun queryScheduleRecord(scheduleId: Long): ScheduleRecord? =
        tx.queryScheduleJoined(scheduleId)

    override fun inspectJob(scheduleId: Long): JobSnapshot? =
        tx.withJobs { inspect(scheduleFireJobRef(scheduleId)) }

    override fun upsertJob(scheduleId: Long, spec: ScheduleSpec, guard: Guard): Mutation =
        tx.withJobs { upsert(FireScheduleJob, scheduleId, spec, guard) }

    override fun replaceDeadLetterJob(scheduleId: Long, expected: Version, spec: ScheduleSpec): Mutation =
        tx.withJobAdministration { replaceDeadLetter(scheduleFireJobRef(scheduleId), expected, scheduleId, spec) }

    override fun cancelJobIfPresent(scheduleId: Long): Mutation =
        tx.withJobs { cancelIfPresent(scheduleFireJobRef(scheduleId)) }

    override fun failConcurrentMutation(message: String): Nothing =
        throw LockOrderDriftException(message)
}

internal fun ScheduleTxContext.requirePostgresTransaction(): JdbcTransaction =
    (this as? PgScheduleWriteTransaction)?.tx
        ?: error("Expected a PostgreSQL schedule transaction context, got ${this::class.qualifiedName}.")

private fun UpdateBuilder<*>.setTrigger(trigger: StoredScheduleTrigger) {
    when (trigger) {
        is StoredScheduleTrigger.OneShot -> {
            this[SchedulesTable.triggerKind] = "one_shot"
            this[SchedulesTable.triggerAt] = trigger.triggerAt
            this[SchedulesTable.cron] = null
            this[SchedulesTable.zoneId] = null
        }
        is StoredScheduleTrigger.Cron -> {
            this[SchedulesTable.triggerKind] = "cron"
            this[SchedulesTable.triggerAt] = null
            this[SchedulesTable.cron] = trigger.expression
            this[SchedulesTable.zoneId] = trigger.zoneId
        }
    }
}

private fun JdbcTransaction.lockScheduleTreeInTx(id: Long): AgentId? {
    val row = SchedulesTable.select(SchedulesTable.rootAgentId)
        .where { SchedulesTable.scheduleId eq id }.singleOrNull() ?: return null
    val root = AgentId(row[SchedulesTable.rootAgentId])
    acquireSessionTreeSharedLock(root)
    return root
}

private fun lockScheduleInTx(id: Long, root: AgentId): StoredScheduleRow? {
    val row = SchedulesTable.selectAll().where { SchedulesTable.scheduleId eq id }
        .forUpdate().singleOrNull() ?: return null
    if (row[SchedulesTable.rootAgentId] != root.value) throw LockOrderDriftException("Schedule $id root drifted.")
    return row.toStoredScheduleRow()
}

private fun ResultRow.toStoredScheduleRow(): StoredScheduleRow {
    val trigger = when (val kind = this[SchedulesTable.triggerKind]) {
        "one_shot" -> StoredScheduleTrigger.OneShot(checkNotNull(this[SchedulesTable.triggerAt]))
        "cron" -> StoredScheduleTrigger.Cron(
            expression = checkNotNull(this[SchedulesTable.cron]),
            zoneId = checkNotNull(this[SchedulesTable.zoneId]),
        )
        else -> error("Unknown schedule trigger_kind: $kind")
    }
    return StoredScheduleRow(
        scheduleId = this[SchedulesTable.scheduleId],
        rootAgentId = AgentId(this[SchedulesTable.rootAgentId]),
        description = this[SchedulesTable.description],
        message = this[SchedulesTable.message],
        enabled = this[SchedulesTable.enabled],
        createdAt = this[SchedulesTable.createdAt],
        trigger = trigger,
    )
}

private fun JdbcTransaction.queryScheduleJoined(scheduleId: Long): ScheduleRecord? =
    querySchedulesJoined(scheduleId = scheduleId).singleOrNull()

private fun JdbcTransaction.querySchedulesJoined(
    rootAgentId: AgentId? = null,
    scheduleId: Long? = null,
): List<ScheduleRecord> {
    val where = when {
        scheduleId != null -> "WHERE s.schedule_id = ?"
        rootAgentId != null -> "WHERE s.root_agent_id = ?"
        else -> ""
    }
    return (connection.connection as Connection).prepareStatement(
        "SELECT $ScheduleColumns $ScheduleJoin $where $ScheduleOrder",
    ).use { stmt ->
        if (scheduleId != null) stmt.setLong(1, scheduleId)
        else if (rootAgentId != null) stmt.setInt(1, rootAgentId.value)
        stmt.executeQuery().use { rows ->
            buildList { while (rows.next()) add(decodeScheduleTriggerAndRecord(rows)) }
        }
    }
}

/** Caller runs inside the write transaction; acquires Level 1 tree lock then Level 2 root row lock. */
private fun JdbcTransaction.lockAndInspectCreateTargetInTx(agentId: AgentId): ScheduleTargetStatus {
    acquireSessionTreeSharedLock(agentId)
    val agentRow = AgentsTable.select(AgentsTable.sessionType)
        .where { AgentsTable.agentId eq agentId.value }
        .forUpdate(PostgreSQL.ForNoKeyUpdate())
        .singleOrNull()
        ?: return ScheduleTargetStatus.NotFound
    return when (PostgresSessionType.fromWireName(agentRow[AgentsTable.sessionType])) {
        PostgresSessionType.Subagent -> ScheduleTargetStatus.Subagent
        PostgresSessionType.Archived -> ScheduleTargetStatus.Archived
        PostgresSessionType.Active, PostgresSessionType.Scheduled -> ScheduleTargetStatus.Ready
    }
}

private fun JdbcTransaction.lockRootForUpdateInTx(rootAgentId: AgentId): LockedScheduleRoot? {
    val locked = lockAgentsAscending(mapOf(rootAgentId to RowLockMode.NoKeyUpdate))[rootAgentId] ?: return null
    return LockedScheduleRoot(
        agentId = locked.agentId,
        rootAgentId = locked.rootAgentId,
        revertClock = locked.revertClock,
    )
}

private fun JdbcTransaction.refreshScheduleSessionTypeInTx(agentId: AgentId) {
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
