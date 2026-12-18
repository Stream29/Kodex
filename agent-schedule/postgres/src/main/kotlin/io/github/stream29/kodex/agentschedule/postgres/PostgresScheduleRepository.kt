@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.agentschedule.postgres

import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentschedule.contract.ScheduleRepository
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentschedule.contract.formatZonedCron
import io.github.stream29.kodex.agentschedule.contract.parseZonedCron
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.agentstorage.postgres.LockOrderDriftException
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresSessionType
import io.github.stream29.kodex.agentstorage.postgres.RowLockMode
import io.github.stream29.kodex.agentstorage.postgres.SchedulesTable
import io.github.stream29.kodex.agentstorage.postgres.acquireSessionTreeSharedLock
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.FireScheduleJob
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.insertWakeupOutboxInTx
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.ownerEventCommandId
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.pgNotifyChannel
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.scheduleFireJobRef
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.schedulesChangedChannel
import io.github.stream29.kodex.agentstorage.postgres.lockAgentsAscending
import io.github.stream29.kodex.agentstorage.postgres.pgClockTimestamp
import io.github.stream29.kodex.agentstorage.postgres.suspendTransactionRetryingDrift
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.scheduler.contract.CronExpression
import io.github.stream29.kodex.scheduler.contract.Guard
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
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.toKotlinInstant

public typealias NonRootScheduleTargetException = io.github.stream29.kodex.agentschedule.contract.NonRootScheduleTargetException

public fun PgHandlers.bindScheduleJob(schema: String) {
    bind(FireScheduleJob) { firing ->
        PgEffect { now -> fireScheduleInTx(schema, firing.payload, now) }
    }
}

/** L0 checks the lease after this effect and rolls back the whole transaction on lease loss. */
public fun JdbcTransaction.fireScheduleInTx(schema: String, scheduleId: Long, now: Instant) {
    val root = lockScheduleTree(scheduleId) ?: return
    val lockedRoot = lockAgentsAscending(mapOf(root to RowLockMode.NoKeyUpdate))[root] ?: return
    if (lockedRoot.rootAgentId != root) throw LockOrderDriftException("Schedule $scheduleId root $root drifted.")
    val row = lockSchedule(scheduleId, root) ?: return
    if (!row[SchedulesTable.enabled]) return

    // Job versions restart on resume. Only the schedule owns the sequence used for delivery.
    val seq = (connection.connection as Connection).prepareStatement(
        "UPDATE schedules SET fire_seq = fire_seq + 1 WHERE schedule_id = ? RETURNING fire_seq",
    ).use { statement ->
        statement.setLong(1, scheduleId)
        statement.executeQuery().use { rows -> check(rows.next()); rows.getLong(1) }
    }
    val source = "schedule:$scheduleId:fire:$seq"
    val event = StableScheduleEvent(scheduleId, row[SchedulesTable.description], row[SchedulesTable.message])
    insertWakeupOutboxInTx(
        schema = schema,
        agentId = root,
        command = TurnControl.Steer(
            commandId = ownerEventCommandId(source, root),
            targetEpoch = lockedRoot.revertClock,
            events = listOf(event),
            sourceEventId = source,
            ownerAgentId = root,
        ),
        createdAt = now,
    )
    if (row[SchedulesTable.triggerKind] == "one_shot") {
        // JobStore.succeed owns deletion of the firing job.
        removeLockedSchedule(scheduleId, root)
    }
    pgNotifyChannel(schedulesChangedChannel(schema))
}

public class PostgresScheduleRepository internal constructor(
    private val database: PostgresDatabase,
    private val dispatcher: CoroutineDispatcher,
    private val requireAccess: () -> Unit,
    scope: CoroutineScope,
    scheduleWakeups: Flow<Unit>?,
) : ScheduleRepository, AutoCloseable {
    private val schema = database.config.schema
    private val mutableChangesNonce = MutableStateFlow(0L)
    public override val changesNonce: StateFlow<Long> = mutableChangesNonce.asStateFlow()
    private val wakeCollectorJob: Job? = scheduleWakeups?.let { flow ->
        scope.launch { flow.collect { bumpChangesNonce() } }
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

    /** A null result means no matching schedule and therefore no invalidation. */
    private suspend fun <T : Any> mutate(block: JdbcTransaction.() -> T?): T? {
        currentCoroutineContext().ensureActive()
        return withContext(NonCancellable) {
            val result = database.suspendTransactionRetryingDrift(dispatcher) {
                requireAccess()
                block()?.also { notifyChangesInTransaction(this) }
            }
            if (result != null) bumpChangesNonce()
            result
        }
    }

    public override suspend fun create(
        agentId: AgentId,
        trigger: ScheduleTriggerSpec,
        description: String,
        message: String,
    ): ScheduleRecord {
        validateText(description, message)
        return checkNotNull(mutate {
            acquireSessionTreeSharedLock(agentId)
            lockRootForScheduleCreation(agentId)
            val now = pgClockTimestamp()
            val spec = trigger.resolve(now)
            val id = SchedulesTable.insertReturning(listOf(SchedulesTable.scheduleId)) {
                it[rootAgentId] = agentId.value
                it[SchedulesTable.description] = description
                it[SchedulesTable.message] = message
                it[createdAt] = now
                it.setTrigger(spec)
            }.single()[SchedulesTable.scheduleId]
            refreshScheduleSessionType(agentId)
            val result = withJobs { upsert(FireScheduleJob, id, spec, Guard.Missing) }
            check(result is Mutation.Written) { "Failed to register schedule $id: $result" }
            checkNotNull(queryScheduleJoined(id))
        })
    }

    public override suspend fun list(agentId: AgentId): List<ScheduleRecord> = read {
        querySchedulesJoined(rootAgentId = agentId)
    }

    public override suspend fun listAll(): List<ScheduleRecord> = read { querySchedulesJoined() }

    public override suspend fun get(scheduleId: Long): ScheduleRecord? = read { queryScheduleJoined(scheduleId) }

    public override suspend fun update(
        scheduleId: Long,
        trigger: ScheduleTriggerSpec?,
        description: String?,
        message: String?,
        enabled: Boolean?,
    ): ScheduleRecord? {
        require(trigger != null || description != null || message != null || enabled != null) {
            "Provide a trigger, description, message or enabled state."
        }
        validateText(description, message)
        return mutate {
            val root = lockScheduleTree(scheduleId) ?: return@mutate null
            val row = lockSchedule(scheduleId, root) ?: return@mutate null
            val wasEnabled = row[SchedulesTable.enabled]
            val nextEnabled = enabled ?: wasEnabled
            val now = pgClockTimestamp()
            val changedSpec = trigger?.resolve(now)
            SchedulesTable.update({ SchedulesTable.scheduleId eq scheduleId }) {
                if (description != null) it[SchedulesTable.description] = description
                if (message != null) it[SchedulesTable.message] = message
                it[SchedulesTable.enabled] = nextEnabled
                if (changedSpec != null) it.setTrigger(changedSpec)
            }

            val ref = scheduleFireJobRef(scheduleId)
            if (!nextEnabled) {
                withJobs { cancelIfPresent(ref) }
            } else {
                val job = if (wasEnabled) withJobs { inspect(ref) } else null
                if (changedSpec != null || job == null || job.status == JobStatus.DeadLetter) {
                    val spec = changedSpec ?: row.resumeSpec(now)
                    val due = if (!wasEnabled && spec is ScheduleSpec.OneShot) {
                        spec.copy(at = maxOf(spec.at, normalizeJobInstant(now)))
                    } else spec
                    val result = when {
                        job == null -> withJobs { upsert(FireScheduleJob, scheduleId, due, Guard.Missing) }
                        job.status == JobStatus.DeadLetter -> withJobAdministration {
                            replaceDeadLetter(ref, job.version, scheduleId, due)
                        }
                        else -> withJobs { upsert(FireScheduleJob, scheduleId, due, Guard.At(job.version)) }
                    }
                    if (result !is Mutation.Written) {
                        throw LockOrderDriftException("Concurrent job mutation on schedule $scheduleId: $result")
                    }
                }
            }
            checkNotNull(queryScheduleJoined(scheduleId))
        }
    }

    public override suspend fun delete(scheduleId: Long): Boolean = mutate {
        val root = lockScheduleTree(scheduleId) ?: return@mutate null
        val agent = lockAgentsAscending(mapOf(root to RowLockMode.NoKeyUpdate))[root] ?: return@mutate null
        if (agent.rootAgentId != root) throw LockOrderDriftException("Schedule $scheduleId root $root drifted.")
        lockSchedule(scheduleId, root) ?: return@mutate null
        withJobs { cancelIfPresent(scheduleFireJobRef(scheduleId)) }
        removeLockedSchedule(scheduleId, root)
        true
    } ?: false

    public suspend fun closeAndJoin() {
        withContext(NonCancellable) { wakeCollectorJob?.cancelAndJoin() }
    }

    override fun close() {
        wakeCollectorJob?.cancel()
    }
}

public fun CoroutineScope.PostgresScheduleRepository(
    database: PostgresDatabase,
    dispatcher: CoroutineDispatcher = database.ioDispatcher,
    requireAccess: () -> Unit = {},
    scheduleWakeups: Flow<Unit>? = null,
): PostgresScheduleRepository = PostgresScheduleRepository(database, dispatcher, requireAccess, this, scheduleWakeups)

private fun validateText(description: String?, message: String?) {
    require(description == null || description.isNotBlank()) { "Schedule description must not be blank." }
    require(message == null || message.isNotBlank()) { "Schedule message must not be blank." }
}

private fun ScheduleTriggerSpec.resolve(now: Instant): ScheduleSpec = when (this) {
    is ScheduleTriggerSpec.At -> ScheduleSpec.OneShot(normalizeJobInstant(triggerAt))
    is ScheduleTriggerSpec.DelaySeconds -> ScheduleSpec.OneShot(normalizeJobInstant(now + seconds.seconds))
    is ScheduleTriggerSpec.Cron -> {
        val parsed = parseZonedCron(expression)
        cronSpec(parsed.cron, parsed.zoneId, now)
    }
}

private fun cronSpec(expression: CronExpression, zoneId: String, now: Instant): ScheduleSpec.Cron {
    val zone = TimeZone.of(zoneId)
    return ScheduleSpec.Cron(expression, zone, nextCronTriggerAt(expression, now, zone))
}

private fun ResultRow.resumeSpec(now: Instant): ScheduleSpec {
    val at = this[SchedulesTable.triggerAt]
    return if (at != null) ScheduleSpec.OneShot(normalizeJobInstant(at))
    else cronSpec(CronExpression(checkNotNull(this[SchedulesTable.cron])), checkNotNull(this[SchedulesTable.zoneId]), now)
}

private fun UpdateBuilder<*>.setTrigger(spec: ScheduleSpec) {
    val cron = spec as? ScheduleSpec.Cron
    this[SchedulesTable.triggerKind] = if (cron == null) "one_shot" else "cron"
    this[SchedulesTable.triggerAt] = (spec as? ScheduleSpec.OneShot)?.at
    this[SchedulesTable.cron] = cron?.expression?.value
    this[SchedulesTable.zoneId] = cron?.zone?.id
}

private fun JdbcTransaction.lockScheduleTree(id: Long): AgentId? {
    val row = SchedulesTable.select(SchedulesTable.rootAgentId)
        .where { SchedulesTable.scheduleId eq id }.singleOrNull() ?: return null
    val root = AgentId(row[SchedulesTable.rootAgentId])
    acquireSessionTreeSharedLock(root)
    return root
}

private fun lockSchedule(id: Long, root: AgentId): ResultRow? {
    val row = SchedulesTable.selectAll().where { SchedulesTable.scheduleId eq id }
        .forUpdate().singleOrNull() ?: return null
    if (row[SchedulesTable.rootAgentId] != root.value) throw LockOrderDriftException("Schedule $id root drifted.")
    return row
}

private fun JdbcTransaction.removeLockedSchedule(id: Long, root: AgentId) {
    check(SchedulesTable.deleteWhere { SchedulesTable.scheduleId eq id } == 1)
    refreshScheduleSessionType(root)
}

/** Shared with the session catalog, which adds session metadata to the same projection. */
public const val ScheduleColumns: String =
    "s.schedule_id, s.root_agent_id, s.description, s.message, s.created_at, s.enabled, " +
        "s.trigger_kind, s.trigger_at, s.cron, s.zone_id, j.scheduled_at, j.status, j.last_error"
public const val ScheduleJoin: String =
    "FROM schedules s LEFT JOIN scheduled_jobs j ON j.kind = 'schedule.fire' AND j.job_key = s.schedule_id::text"
public const val ScheduleOrder: String =
    "ORDER BY s.enabled DESC, CASE WHEN s.enabled THEN j.scheduled_at ELSE NULL END ASC NULLS LAST, s.schedule_id ASC"

private fun JdbcTransaction.queryScheduleJoined(scheduleId: Long): ScheduleRecord? =
    querySchedulesJoined(scheduleId = scheduleId).singleOrNull()

private fun JdbcTransaction.querySchedulesJoined(rootAgentId: AgentId? = null, scheduleId: Long? = null): List<ScheduleRecord> {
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
