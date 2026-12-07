@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.agentschedule.postgres

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentschedule.contract.ScheduleRepository
import io.github.stream29.kodex.agentschedule.contract.ScheduleTarget
import io.github.stream29.kodex.agentschedule.contract.nextCronTriggerAt
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.SchedulesTable
import io.github.stream29.kodex.agentstorage.postgres.SessionsTable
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
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.innerJoin
import org.jetbrains.exposed.v1.core.inSubQuery
import org.jetbrains.exposed.v1.core.intLiteral
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insertReturning
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

private val scheduleRepoLogger = KotlinLogging.logger {}

/** A child agent cannot be the target of a schedule; map this to INVALID_SCHEDULE at ingress. */
public class NonRootScheduleTargetException(public val agentId: AgentId) :
    IllegalArgumentException("Agent ${agentId.value} is a child agent. Schedules require a root Session.")

private val ScheduleSessions = SchedulesTable.innerJoin(SessionsTable, { sessionId }, { sessionId })

/**
 * PostgreSQL-backed single-instance [ScheduleRepository] persisting the `schedules` table via Exposed DSL.
 */
public class PostgresScheduleRepository internal constructor(
    private val database: PostgresDatabase,
    private val dispatcher: CoroutineDispatcher,
    private val requireAccess: () -> Unit,
    initialNextTriggerAt: Instant?,
) : ScheduleRepository {
    /** Serializes edits and deletion against durable scheduler trigger handoff and settlement. */
    private val handoffMutex = Mutex()
    /** Serializes PG schedule mutations with publication of the trigger projection and changes nonce. */
    private val projectionMutex = Mutex()
    private val mutableNextTriggerAt: MutableStateFlow<Instant?> = MutableStateFlow(initialNextTriggerAt)
    private val mutableChangesNonce = MutableStateFlow(0L)

    public override val nextTriggerAt: StateFlow<Instant?> =
        mutableNextTriggerAt.asStateFlow()
    public override val changesNonce: StateFlow<Long> = mutableChangesNonce.asStateFlow()

    /**
     * Executes [block] serialized against [delete] and [update]. The runner holds this across both
     * durable handoff and conditional PG settlement.
     */
    public suspend fun <T> withHandoffLock(block: suspend () -> T): T =
        handoffMutex.withLock { block() }

    private suspend fun <T> read(block: JdbcTransaction.() -> T): T =
        database.suspendTransaction(dispatcher) {
            requireAccess()
            block()
        }

    private suspend fun <T : Any> write(block: JdbcTransaction.() -> T?): T? {
        currentCoroutineContext().ensureActive()
        return projectionMutex.withLock {
            withContext(NonCancellable) {
                val update = database.suspendTransaction(dispatcher) {
                    requireAccess()
                    block()?.let { it to queryEarliestTrigger() }
                }
                update?.let { (result, earliest) ->
                    publishChange(earliest)
                    result
                }
            }
        }
    }

    private fun publishChange(earliest: Instant?) {
        mutableNextTriggerAt.value = earliest
        mutableChangesNonce.value += 1L
    }

    public override suspend fun create(
        target: ScheduleTarget,
        triggerAt: Instant,
        cron: String?,
        description: String,
        createdAt: Instant,
    ): ScheduleRecord {
        val normalizedCron = cron?.trim()?.also { expr ->
            nextCronTriggerAt(expr, createdAt)
        }
        return checkNotNull(
            write {
                val session = resolveSessionId(target)
                    ?: throw IllegalArgumentException("Schedule target $target does not exist.")
                val nextId = SchedulesTable.insertReturning(listOf(SchedulesTable.scheduleId)) {
                    it[sessionId] = session
                    it[SchedulesTable.triggerAt] = triggerAt
                    it[SchedulesTable.cron] = normalizedCron
                    it[SchedulesTable.description] = description
                    it[SchedulesTable.createdAt] = createdAt
                }.single()[SchedulesTable.scheduleId]
                ScheduleRecord(
                    scheduleId = nextId,
                    target = target,
                    triggerAt = triggerAt,
                    cron = normalizedCron,
                    description = description,
                    createdAt = createdAt,
                )
            },
        )
    }

    public override suspend fun list(target: ScheduleTarget): List<ScheduleRecord> = read {
        val sessionId = resolveSessionId(target) ?: return@read emptyList()
        ScheduleSessions
            .selectAll()
            .where { SchedulesTable.sessionId eq sessionId }
            .orderBy(
                SchedulesTable.triggerAt to SortOrder.ASC_NULLS_LAST,
                SchedulesTable.scheduleId to SortOrder.ASC,
            )
            .map(::decodeScheduleRow)
    }

    public override suspend fun listAll(): List<ScheduleRecord> = read {
        ScheduleSessions.selectAll()
            .orderBy(SchedulesTable.triggerAt to SortOrder.ASC_NULLS_LAST, SchedulesTable.scheduleId to SortOrder.ASC)
            .map(::decodeScheduleRow)
    }

    public override suspend fun get(scheduleId: Long): ScheduleRecord? = read { findSchedule(scheduleId) }

    public override suspend fun update(scheduleId: Long, edit: (ScheduleRecord) -> ScheduleRecord): ScheduleRecord? =
        handoffMutex.withLock {
            write {
                val current = findSchedule(scheduleId) ?: return@write null
                val updated = edit(current)
                val normalizedCron = updated.cron?.trim()?.also { nextCronTriggerAt(it, current.createdAt) }
                val count = SchedulesTable.update({ SchedulesTable.scheduleId eq scheduleId }) {
                    it[triggerAt] = updated.triggerAt
                    it[cron] = normalizedCron
                    it[description] = updated.description
                }
                if (count == 0) null else findSchedule(scheduleId)
            }
        }

    public override suspend fun listDue(now: Instant): List<ScheduleRecord> = read {
        ScheduleSessions
            .selectAll()
            .where { SchedulesTable.triggerAt lessEq now }
            .orderBy(
                SchedulesTable.triggerAt to SortOrder.ASC,
                SchedulesTable.scheduleId to SortOrder.ASC,
            )
            .map(::decodeScheduleRow)
    }

    /** Returns `true` if [scheduleId] currently exists with exact [expectedTriggerAt]. */
    public suspend fun existsAt(scheduleId: Long, expectedTriggerAt: Instant): Boolean = read {
        SchedulesTable
            .select(intLiteral(1))
            .where { (SchedulesTable.scheduleId eq scheduleId) and (SchedulesTable.triggerAt eq expectedTriggerAt) }
            .limit(1)
            .firstOrNull() != null
    }

    /**
     * Conditionally advances [scheduleId] to [nextTriggerAt] only if its current `trigger_at` equals
     * [expectedTriggerAt], then rereads and publishes `MIN(trigger_at)` under [projectionMutex].
     */
    public suspend fun advanceIfAt(
        scheduleId: Long,
        expectedTriggerAt: Instant,
        nextTriggerAt: Instant,
    ): Boolean = write {
        val updated = SchedulesTable.update({
            (SchedulesTable.scheduleId eq scheduleId) and (SchedulesTable.triggerAt eq expectedTriggerAt)
        }) {
            it[triggerAt] = nextTriggerAt
        }
        Unit.takeIf { updated != 0 }
    } != null

    /**
     * Conditionally deletes [scheduleId] only if its current `trigger_at` equals [expectedTriggerAt],
     * then rereads and publishes `MIN(trigger_at)` under [projectionMutex].
     */
    public suspend fun deleteIfAt(
        scheduleId: Long,
        expectedTriggerAt: Instant,
    ): Boolean = write {
        val deleted = SchedulesTable.deleteWhere {
            (SchedulesTable.scheduleId eq scheduleId) and (SchedulesTable.triggerAt eq expectedTriggerAt)
        }
        Unit.takeIf { deleted != 0 }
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

    public override suspend fun delete(scheduleId: Long): Boolean = handoffMutex.withLock {
        write {
            val deleted = SchedulesTable.deleteWhere { SchedulesTable.scheduleId eq scheduleId }
            Unit.takeIf { deleted != 0 }
        } != null
    }

    /**
     * Refreshes the local projection after an ACP delete (whose foreign key already cascaded).
     * Also supports explicit removal for callers of the schedule repository contract. Do not take
     * [handoffMutex]: the runner holds it before entering the ACP service's session lock.
     */
    public override suspend fun deleteForAcpSession(acpSessionId: AcpSessionId) {
        write {
            val session = SessionsTable.select(SessionsTable.sessionId).where { SessionsTable.acpSessionId eq acpSessionId.value }
            SchedulesTable.deleteWhere { sessionId inSubQuery session }
            Unit
        }
    }

    /**
     * Executes a canonical reread of `MIN(trigger_at)` inside [projectionMutex] (including `null`
     * for empty set), retrying on transient read failure so [nextTriggerAt] never publishes a stale
     * captured minimum outside [projectionMutex].
     */
    public suspend fun refreshNextTriggerAt() {
        projectionMutex.withLock {
            var attempt = 0
            while (true) {
                try {
                    val earliest = database.suspendTransaction(dispatcher) {
                        requireAccess()
                        queryEarliestTrigger()
                    }
                    publishChange(earliest)
                    return
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (failure: Exception) {
                    attempt += 1
                    if (attempt >= 3) {
                        scheduleRepoLogger.error(failure) { "Failed to refresh schedule nextTriggerAt after $attempt attempts." }
                        return
                    }
                    scheduleRepoLogger.warn(failure) { "Retrying schedule nextTriggerAt refresh (attempt $attempt)." }
                    delay((50L * attempt).milliseconds)
                }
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
        queryEarliestTrigger()
    }
    return PostgresScheduleRepository(
        database = database,
        dispatcher = dispatcher,
        requireAccess = requireAccess,
        initialNextTriggerAt = initial,
    )
}

private fun JdbcTransaction.queryEarliestTrigger(): Instant? =
    SchedulesTable
        .select(SchedulesTable.triggerAt)
        .where { SchedulesTable.triggerAt.isNotNull() }
        .orderBy(
            SchedulesTable.triggerAt to SortOrder.ASC,
            SchedulesTable.scheduleId to SortOrder.ASC,
        )
        .limit(1)
        .firstOrNull()
        ?.getOrNull(SchedulesTable.triggerAt)

private fun findSchedule(scheduleId: Long): ScheduleRecord? =
    ScheduleSessions.selectAll()
        .where { SchedulesTable.scheduleId eq scheduleId }
        .singleOrNull()
        ?.let(::decodeScheduleRow)

private fun resolveSessionId(target: ScheduleTarget): Long? {
    val sessionId = SessionsTable.select(SessionsTable.sessionId)
        .where {
            when (target) {
                is ScheduleTarget.BuiltInAgent -> SessionsTable.rootAgentId eq target.agentId.value
                is ScheduleTarget.AcpSession -> SessionsTable.acpSessionId eq target.acpSessionId.value
            }
        }
        .singleOrNull()?.get(SessionsTable.sessionId)
    if (sessionId == null && target is ScheduleTarget.BuiltInAgent) {
        val parent = AgentsTable.select(AgentsTable.parentAgentId)
            .where { AgentsTable.agentId eq target.agentId.value }.singleOrNull()?.get(AgentsTable.parentAgentId)
        if (parent != null) throw NonRootScheduleTargetException(target.agentId)
    }
    return sessionId
}

/** Decodes a row from `schedules JOIN sessions`, using the typed target ID, not `session_id`. */
public fun decodeScheduleRow(row: ResultRow): ScheduleRecord = ScheduleRecord(
    scheduleId = row[SchedulesTable.scheduleId],
    target = when (val kind = row[SessionsTable.kind]) {
        SessionsTable.BuiltInKind -> ScheduleTarget.BuiltInAgent(AgentId(checkNotNull(row[SessionsTable.rootAgentId])))
        SessionsTable.AcpKind ->
            ScheduleTarget.AcpSession(AcpSessionId(checkNotNull(row[SessionsTable.acpSessionId])))
        else -> error("Unknown session kind '$kind'.")
    },
    triggerAt = checkNotNull(row[SchedulesTable.triggerAt]) { "Schedule ${row[SchedulesTable.scheduleId]} has no trigger time." },
    cron = row[SchedulesTable.cron],
    description = row[SchedulesTable.description],
    createdAt = row[SchedulesTable.createdAt],
)
