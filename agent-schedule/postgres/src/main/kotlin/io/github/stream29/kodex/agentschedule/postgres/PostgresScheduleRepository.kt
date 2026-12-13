@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.agentschedule.postgres

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentschedule.contract.ScheduleRepository
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerStore
import io.github.stream29.kodex.scheduler.contract.CronExpression
import io.github.stream29.kodex.scheduler.contract.nextCronTriggerAt
import kotlinx.datetime.TimeZone
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresFailure
import io.github.stream29.kodex.agentstorage.postgres.SchedulesTable
import io.github.stream29.kodex.agentstorage.postgres.SessionsTable
import io.github.stream29.kodex.agentstorage.postgres.reopenAgentInTransaction
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlJson
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.outboxReadyChannel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.vendors.ForUpdateOption.PostgreSQL
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insertReturning
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import org.postgresql.PGConnection
import java.sql.Connection
import java.sql.SQLException
import java.time.OffsetDateTime
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

private val scheduleRepoLogger = KotlinLogging.logger {}
private const val ScheduleChangesChannel = "kodex_schedule_changes"
private const val NotificationWaitMillis = 1_000

/** A child agent cannot be the target of a schedule; map this to INVALID_SCHEDULE at ingress. */
public typealias NonRootScheduleTargetException = io.github.stream29.kodex.agentschedule.contract.NonRootScheduleTargetException

internal data class ScheduleProjectionSnapshot(
    val earliestTriggerAt: Instant?,
    val rowCount: Long,
    val contentHash: Long,
)

/**
 * PostgreSQL schedule management and atomic firing shared by all backend replicas.
 */
public class PostgresScheduleRepository internal constructor(
    private val database: PostgresDatabase,
    private val dispatcher: CoroutineDispatcher,
    private val requireAccess: () -> Unit,
    initialSnapshot: ScheduleProjectionSnapshot,
) : ScheduleRepository, ScheduleTriggerStore {
    private val wakeupChannel = outboxReadyChannel(database.config.schema)

    /** Serializes canonical reads with their local publication; never held across a mutation. */
    private val projectionMutex = Mutex()
    private var lastProjectionSnapshot: ScheduleProjectionSnapshot = initialSnapshot
    private val mutableNextTriggerAt: MutableStateFlow<Instant?> = MutableStateFlow(initialSnapshot.earliestTriggerAt)
    private val mutableChangesNonce = MutableStateFlow(0L)

    public override val nextTriggerAt: StateFlow<Instant?> =
        mutableNextTriggerAt.asStateFlow()
    public override val changesNonce: StateFlow<Long> = mutableChangesNonce.asStateFlow()

    /** Broadcasts a schedule-change notification on the caller's open transaction (for example on root deletion). */
    public fun notifyChangesInTransaction(tx: JdbcTransaction) {
        tx.notify(ScheduleChangesChannel, database.config.schema)
    }

    private suspend fun <T> read(block: JdbcTransaction.() -> T): T =
        database.suspendTransaction(dispatcher) {
            requireAccess()
            block()
        }

    private suspend fun <T : Any> write(
        refreshOnNoChange: Boolean = false,
        block: JdbcTransaction.() -> T?,
    ): T? {
        currentCoroutineContext().ensureActive()
        return withContext(NonCancellable) {
            val result = read {
                block()?.also { notify(ScheduleChangesChannel, database.config.schema) }
            }
            if (result != null) {
                refreshProjectionWithRetry(invalidate = true)
            } else if (refreshOnNoChange) {
                // A caller interpreting false needs the current minimum, not the old wake target.
                refreshProjection(invalidate = false)
            }
            result
        }
    }

    public override suspend fun create(
        agentId: AgentId,
        triggerAt: Instant,
        cron: String?,
        description: String,
        createdAt: Instant,
    ): ScheduleRecord {
        val normalizedCron = cron?.trim()?.also { expr ->
            nextCronTriggerAt(CronExpression(expr), createdAt, TimeZone.currentSystemDefault())
        }
        return checkNotNull(
            write {
                lockAndUnarchiveRootSession(agentId)
                val nextId = SchedulesTable.insertReturning(listOf(SchedulesTable.scheduleId)) {
                    it[rootAgentId] = agentId.value
                    it[SchedulesTable.triggerAt] = triggerAt
                    it[SchedulesTable.cron] = normalizedCron
                    it[SchedulesTable.description] = description
                    it[SchedulesTable.createdAt] = createdAt
                }.single()[SchedulesTable.scheduleId]
                ScheduleRecord(
                    scheduleId = nextId,
                    agentId = agentId,
                    triggerAt = triggerAt,
                    cron = normalizedCron,
                    description = description,
                    createdAt = createdAt,
                )
            },
        )
    }

    public override suspend fun list(agentId: AgentId): List<ScheduleRecord> = read {
        SchedulesTable
            .selectAll()
            .where { SchedulesTable.rootAgentId eq agentId.value }
            .orderBy(
                SchedulesTable.triggerAt to SortOrder.ASC_NULLS_LAST,
                SchedulesTable.scheduleId to SortOrder.ASC,
            )
            .map(::decodeScheduleRow)
    }

    public override suspend fun listAll(): List<ScheduleRecord> = read {
        SchedulesTable.selectAll()
            .orderBy(SchedulesTable.triggerAt to SortOrder.ASC_NULLS_LAST, SchedulesTable.scheduleId to SortOrder.ASC)
            .map(::decodeScheduleRow)
    }

    public override suspend fun get(scheduleId: Long): ScheduleRecord? = read { findSchedule(scheduleId) }

    public override suspend fun update(scheduleId: Long, edit: (ScheduleRecord) -> ScheduleRecord): ScheduleRecord? =
        write {
            val current = SchedulesTable.selectAll()
                .where { SchedulesTable.scheduleId eq scheduleId }
                .forUpdate(PostgreSQL.ForUpdate())
                .singleOrNull()
                ?.let(::decodeScheduleRow)
                ?: return@write null
            val updated = edit(current)
            val normalizedCron = updated.cron?.trim()?.also {
                nextCronTriggerAt(CronExpression(it), current.createdAt, TimeZone.currentSystemDefault())
            }
            val count = SchedulesTable.update({ SchedulesTable.scheduleId eq scheduleId }) {
                it[triggerAt] = updated.triggerAt
                it[cron] = normalizedCron
                it[description] = updated.description
            }
            check(count == 1) { "Locked schedule $scheduleId could not be updated." }
            checkNotNull(findSchedule(scheduleId))
        }

    public override suspend fun listDue(now: Instant): List<ScheduleRecord> = read { dueSchedules(now).map(::decodeScheduleRow) }

    public override suspend fun claimAndFireDue(now: Instant): Boolean = write(refreshOnNoChange = true) {
        val claimed = dueSchedules(now)
            .limit(1)
            .forUpdate(PostgreSQL.ForUpdate(mode = PostgreSQL.MODE.SKIP_LOCKED))
            .singleOrNull()
            ?.let(::decodeScheduleRow)
            // PostgreSQL rounds bound timestamps to microseconds, so verify the stored Instant.
            ?.takeIf { it.triggerAt <= now }
            ?: return@write null

        // Upgrade to FOR NO KEY UPDATE SKIP LOCKED so reopening completion_status needs no
        // mid-transaction lock upgrade and never blocks on an agent deletion cascading onto schedules.
        val agentRow = AgentsTable.select(AgentsTable.agentId, AgentsTable.completionStatus)
            .where { AgentsTable.agentId eq claimed.agentId.value }
            .forUpdate(PostgreSQL.ForNoKeyUpdate(mode = PostgreSQL.MODE.SKIP_LOCKED))
            .singleOrNull()
            ?: return@write null
        if (agentRow[AgentsTable.completionStatus] != null) {
            reopenAgentInTransaction(claimed.agentId)
        }

        val currentTrigger = (SchedulesTable.scheduleId eq claimed.scheduleId) and
            (SchedulesTable.triggerAt eq claimed.triggerAt) and (SchedulesTable.cron eq claimed.cron)
        val nextAt = claimed.cron?.let { nextCronTriggerAt(CronExpression(it), now, TimeZone.currentSystemDefault()) }
        val settled = if (nextAt == null) {
            SchedulesTable.deleteWhere { currentTrigger }
        } else {
            SchedulesTable.update({ currentTrigger }) { it[triggerAt] = nextAt }
        }
        check(settled == 1) { "Locked schedule ${claimed.scheduleId} no longer matches its claimed trigger." }

        val commandId = "schedule:${claimed.scheduleId}:${claimed.triggerAt}"
        enqueueScheduleWakeup(claimed, commandId)
        notify(wakeupChannel, "")
        Unit
    } != null

    public override suspend fun advance(
        scheduleId: Long,
        nextTriggerAt: Instant,
    ): Boolean = write {
        val updated = SchedulesTable.update({ SchedulesTable.scheduleId eq scheduleId }) {
            it[triggerAt] = nextTriggerAt
        }
        Unit.takeIf { updated != 0 }
    } != null

    public override suspend fun delete(scheduleId: Long): Boolean = write {
        val deleted = SchedulesTable.deleteWhere { SchedulesTable.scheduleId eq scheduleId }
        Unit.takeIf { deleted != 0 }
    } != null

    /** Rereads the canonical minimum, including changes made outside this repository. */
    public suspend fun refreshNextTriggerAt(): Unit = refreshProjectionWithRetry(invalidate = true)

    private suspend fun refreshProjection(invalidate: Boolean) {
        projectionMutex.withLock {
            val snapshot = read { queryProjectionSnapshot() }
            val changed = snapshot != lastProjectionSnapshot
            lastProjectionSnapshot = snapshot
            mutableNextTriggerAt.value = snapshot.earliestTriggerAt
            if (invalidate || changed) mutableChangesNonce.value += 1L
        }
    }

    private suspend fun refreshProjectionWithRetry(invalidate: Boolean) {
        for (attempt in 1..3) {
            try {
                refreshProjection(invalidate)
                return
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (failure: Exception) {
                if (attempt == 3) {
                    scheduleRepoLogger.error(failure) { "Failed to refresh schedule nextTriggerAt after $attempt attempts." }
                    return
                }
                delay((50L * attempt).milliseconds)
            }
        }
    }

    /**
     * Keeps [nextTriggerAt] current until cancelled. Listen before refreshing to cover commits
     * during startup and reconnect. Small pools use short reads rather than reserving a lease.
     */
    public suspend fun listenForChanges() {
        if (database.config.appPool.maximumPoolSize <= 2) {
            // Leave one connection available for transactions even with a browser revocation listener.
            while (true) {
                refreshProjectionWithRetry(invalidate = false)
                delay(1.seconds)
            }
        }

        withContext(database.ioDispatcher) {
            while (true) {
                currentCoroutineContext().ensureActive()
                try {
                    listenForChangesOnConnection()
                } catch (_: SQLException) {
                    scheduleRepoLogger.warn { "Schedule change listener disconnected; reconnecting." }
                } catch (_: PostgresFailure) {
                    scheduleRepoLogger.warn { "Could not refresh the schedule projection; reconnecting." }
                }
                delay(1.seconds)
            }
        }
    }

    private suspend fun listenForChangesOnConnection() {
        database.jdbcDataSource.connection.use { connection ->
            val pg = connection.unwrap(PGConnection::class.java)
            connection.createStatement().use { it.execute("LISTEN $ScheduleChangesChannel") }
            try {
                refreshProjection(invalidate = true)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val notifications = pg.getNotifications(NotificationWaitMillis)
                    currentCoroutineContext().ensureActive()
                    if (notifications.orEmpty().any { it.parameter == database.config.schema }) {
                        refreshProjection(invalidate = true)
                    }
                }
            } finally {
                connection.createStatement().use { it.execute("UNLISTEN $ScheduleChangesChannel") }
            }
        }
    }
}

/**
 * Opens a [PostgresScheduleRepository] borrowing caller-owned [database], reading the
 * already-installed `schedules` schema to initialize [ScheduleRepository.nextTriggerAt].
 */
public suspend fun CoroutineScope.PostgresScheduleRepository(
    database: PostgresDatabase,
    dispatcher: CoroutineDispatcher = database.ioDispatcher,
    requireAccess: () -> Unit = {},
): PostgresScheduleRepository {
    val initial = database.suspendTransaction(dispatcher) {
        requireAccess()
        queryProjectionSnapshot()
    }
    return PostgresScheduleRepository(
        database = database,
        dispatcher = dispatcher,
        requireAccess = requireAccess,
        initialSnapshot = initial,
    )
}

private fun JdbcTransaction.queryProjectionSnapshot(): ScheduleProjectionSnapshot {
    val jdbc = connection.connection as Connection
    return jdbc.prepareStatement(
        """
        SELECT min(trigger_at),
               count(*),
               coalesce(bit_xor(hashtextextended(
                   ROW(schedule_id, root_agent_id, trigger_at, cron, description, created_at)::text, 0
               )), 0)
        FROM schedules
        """.trimIndent(),
    ).use { stmt ->
        stmt.executeQuery().use { rs ->
            check(rs.next())
            val earliest = rs.getObject(1, OffsetDateTime::class.java)?.toInstant()?.let {
                Instant.fromEpochSeconds(it.epochSecond, it.nano)
            }
            ScheduleProjectionSnapshot(
                earliestTriggerAt = earliest,
                rowCount = rs.getLong(2),
                contentHash = rs.getLong(3),
            )
        }
    }
}

private fun dueSchedules(now: Instant) = SchedulesTable.selectAll()
    .where { SchedulesTable.triggerAt lessEq now }
    .orderBy(SchedulesTable.triggerAt to SortOrder.ASC, SchedulesTable.scheduleId to SortOrder.ASC)

private fun JdbcTransaction.enqueueScheduleWakeup(claimed: ScheduleRecord, commandId: String) {
    val control = TurnControl.Steer(
        commandId = commandId,
        events = listOf(StableScheduleEvent(claimed.scheduleId, claimed.description)),
    )
    exec(
        """
        INSERT INTO pg_wakeup_outbox (agent_id, command_id, payload_json, created_at)
        VALUES (?, ?, ?, statement_timestamp())
        ON CONFLICT (agent_id, command_id) DO NOTHING
        """.trimIndent(),
        args = listOf(
            AgentsTable.agentId.columnType to claimed.agentId.value,
            TextColumnType() to commandId,
            TextColumnType() to TurnControlJson.encodeToString(TurnControl.serializer(), control),
        ),
    )
}

private fun JdbcTransaction.notify(channel: String, payload: String) {
    exec("SELECT pg_notify(?, ?)", args = listOf(TextColumnType() to channel, TextColumnType() to payload))
}

private fun findSchedule(scheduleId: Long): ScheduleRecord? =
    SchedulesTable.selectAll()
        .where { SchedulesTable.scheduleId eq scheduleId }
        .singleOrNull()
        ?.let(::decodeScheduleRow)

/**
 * Acquires locks in global DAG order (`agents -> sessions`) before inserting a schedule,
 * validating root membership and clearing `sessions.archived_at` if archived so the invariant
 * `Archived => schedules = empty` holds atomically.
 */
private fun JdbcTransaction.lockAndUnarchiveRootSession(agentId: AgentId) {
    val agentRow = AgentsTable.select(AgentsTable.parentAgentId)
        .where { AgentsTable.agentId eq agentId.value }
        .forUpdate(PostgreSQL.ForNoKeyUpdate())
        .singleOrNull()
        ?: throw IllegalArgumentException("Schedule target agent ${agentId.value} does not exist.")
    if (agentRow[AgentsTable.parentAgentId] != null) throw NonRootScheduleTargetException(agentId)

    val sessionRow = SessionsTable.select(SessionsTable.archivedAt)
        .where { SessionsTable.rootAgentId eq agentId.value }
        .forUpdate(PostgreSQL.ForUpdate())
        .singleOrNull()
        ?: throw IllegalArgumentException("Schedule target session ${agentId.value} does not exist.")
    if (sessionRow[SessionsTable.archivedAt] != null) {
        SessionsTable.update({ SessionsTable.rootAgentId eq agentId.value }) {
            it[archivedAt] = null
        }
    }
}

/** Decodes a row from `schedules`. */
public fun decodeScheduleRow(row: ResultRow): ScheduleRecord = ScheduleRecord(
    scheduleId = row[SchedulesTable.scheduleId],
    agentId = AgentId(row[SchedulesTable.rootAgentId]),
    triggerAt = checkNotNull(row[SchedulesTable.triggerAt]) { "Schedule ${row[SchedulesTable.scheduleId]} has no trigger time." },
    cron = row[SchedulesTable.cron],
    description = row[SchedulesTable.description],
    createdAt = row[SchedulesTable.createdAt],
)
