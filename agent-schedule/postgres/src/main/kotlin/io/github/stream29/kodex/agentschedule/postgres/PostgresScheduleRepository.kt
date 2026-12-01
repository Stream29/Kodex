@file:OptIn(kotlin.time.ExperimentalTime::class, kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.agentschedule.postgres

import io.github.stream29.kodex.agenteventbus.BackendMqExchanges
import io.github.stream29.kodex.agenteventbus.BackendSignalKeys
import io.github.stream29.kodex.agenteventbus.SignalDelivery
import io.github.stream29.kodex.agenteventbus.publishAfterCommit
import io.github.stream29.kodex.agenteventbus.subscribeSignals
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentschedule.contract.ScheduleRepository
import io.github.stream29.kodex.agentschedule.contract.nextCronTriggerAt
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.SchedulesTable
import io.github.stream29.kodex.utils.mq.DefaultMqTopicBufferCapacity
import io.github.stream29.kodex.utils.mq.MqBroker
import io.github.stream29.kodex.utils.mq.MqHeaders
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.inSubQuery
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.vendors.ForUpdateOption
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insertReturning
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.time.Instant
import kotlin.uuid.Uuid

/**
 * PostgreSQL-backed [ScheduleRepository] persisting the `schedules` table via Exposed DSL.
 */
public class PostgresScheduleRepository internal constructor(
    private val database: PostgresDatabase,
    private val dispatcher: CoroutineDispatcher,
    private val requireAccess: () -> Unit,
    initialNextTriggerAt: Instant?,
    private val broker: MqBroker,
    scope: CoroutineScope,
) : ScheduleRepository {
    private val originId = Uuid.random().toString()
    private val originHeaders = mapOf(MqHeaders.OriginId to originId)
    private val projectionMutex = Mutex()
    private val mutableNextTriggerAt: MutableStateFlow<Instant?> = MutableStateFlow(initialNextTriggerAt)

    public override val nextTriggerAt: StateFlow<Instant?> =
        mutableNextTriggerAt.asStateFlow()

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            broker.subscribeSignals(setOf(BackendSignalKeys.Schedules), DefaultMqTopicBufferCapacity).collect { delivery ->
                if (delivery is SignalDelivery.Signal && delivery.headers[MqHeaders.OriginId] == originId) return@collect
                projectionMutex.withLock {
                    mutableNextTriggerAt.value = database.suspendTransaction(dispatcher) {
                        requireAccess()
                        queryEarliestTrigger()
                    }
                }
            }
        }
    }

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
                broker.publishAfterCommit(originHeaders) { signals ->
                    update?.let { (result, earliest) ->
                        mutableNextTriggerAt.value = earliest
                        signals.add(BackendSignalKeys.Schedules)
                        result
                    }
                }
            }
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
            nextCronTriggerAt(expr, createdAt)
        }
        return checkNotNull(
            write {
                val nextId = SchedulesTable.insertReturning(listOf(SchedulesTable.scheduleId)) {
                    it[SchedulesTable.agentId] = agentId.value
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
            .where { SchedulesTable.agentId eq agentId.value }
            .orderBy(
                SchedulesTable.triggerAt to SortOrder.ASC_NULLS_LAST,
                SchedulesTable.scheduleId to SortOrder.ASC,
            )
            .map(::decodeScheduleRow)
    }

    public override suspend fun listDue(now: Instant): List<ScheduleRecord> = read {
        SchedulesTable
            .selectAll()
            .where { SchedulesTable.triggerAt lessEq now }
            .orderBy(
                SchedulesTable.triggerAt to SortOrder.ASC,
                SchedulesTable.scheduleId to SortOrder.ASC,
            )
            .map(::decodeScheduleRow)
    }

    /**
     * Atomically claims up to [limit] schedules with `triggerAt <= now` using PostgreSQL
     * `FOR UPDATE SKIP LOCKED`, advancing recurring cron schedules to their next trigger time and
     * deleting one-shot (or invalid-cron) schedules inside the same transaction so concurrent
     * ticks or replicas cannot double-fire the same due schedule.
     */
    public suspend fun claimDue(
        now: Instant,
        limit: Int = 64,
    ): List<ScheduleRecord> {
        require(limit > 0) { "claimDue limit must be positive, got $limit." }
        currentCoroutineContext().ensureActive()
        return withContext(NonCancellable) {
            val claimed = database.suspendTransaction(dispatcher) {
                requireAccess()
                val dueRows = SchedulesTable
                    .selectAll()
                    .where { SchedulesTable.triggerAt lessEq now }
                    .orderBy(
                        SchedulesTable.triggerAt to SortOrder.ASC,
                        SchedulesTable.scheduleId to SortOrder.ASC,
                    )
                    .limit(limit)
                    .forUpdate(ForUpdateOption.PostgreSQL.ForUpdate(ForUpdateOption.PostgreSQL.MODE.SKIP_LOCKED))
                    .map(::decodeScheduleRow)
                if (dueRows.isEmpty()) return@suspendTransaction emptyList()

                val idsToDelete = ArrayList<Long>()
                for (record in dueRows) {
                    val cronExpr = record.cron
                    if (cronExpr == null) {
                        idsToDelete.add(record.scheduleId)
                    } else {
                        val nextAt = runCatching {
                            nextCronTriggerAt(cronExpr, maxOf(now, record.triggerAt))
                        }.getOrNull()
                        if (nextAt == null) {
                            idsToDelete.add(record.scheduleId)
                        } else {
                            SchedulesTable.update({ SchedulesTable.scheduleId eq record.scheduleId }) {
                                it[triggerAt] = nextAt
                            }
                        }
                    }
                }
                if (idsToDelete.isNotEmpty()) {
                    SchedulesTable.deleteWhere { SchedulesTable.scheduleId inList idsToDelete }
                }
                dueRows
            }
            if (claimed.isNotEmpty()) {
                projectionMutex.withLock {
                    val earliest = database.suspendTransaction(dispatcher) {
                        requireAccess()
                        queryEarliestTrigger()
                    }
                    broker.publishAfterCommit(originHeaders) { signals ->
                        mutableNextTriggerAt.value = earliest
                        signals.add(BackendSignalKeys.Schedules)
                    }
                }
            }
            claimed
        }
    }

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

    /**
     * Deletes schedules targeting [rootAgentId] or any child `agents` row belonging to [rootAgentId]
     * inside an already-open Exposed [JdbcTransaction] [tx] (before `DELETE FROM agents` cascades).
     *
     * Returns an after-commit callback that updates local [nextTriggerAt] and publishes
     * `schedules` when at least one schedule was deleted (or a no-op otherwise). Call it only
     * after the enclosing transaction commits, never on rollback.
     */
    public fun deleteForSessionInTransaction(
        tx: JdbcTransaction,
        rootAgentId: AgentId,
    ): () -> Unit = with(tx) {
        val sessionAgents = AgentsTable
            .select(AgentsTable.agentId)
            .where { AgentsTable.rootAgentId eq rootAgentId.value }
        val deleted = SchedulesTable.deleteWhere {
            agentId inSubQuery sessionAgents
        }
        if (deleted == 0) return@with {}
        val earliest = queryEarliestTrigger()
        return@with {
            mutableNextTriggerAt.value = earliest
            try {
                broker.tryPublish(BackendMqExchanges.Broadcast, BackendSignalKeys.Schedules, byteArrayOf(), originHeaders)
            } catch (_: Exception) {
                // The transaction has already committed; invalidation is best effort.
            }
        }
    }
}

/**
 * Opens a [PostgresScheduleRepository] borrowing caller-owned [database], reading the
 * already-installed `schedules` schema to initialize [ScheduleRepository.nextTriggerAt]
 * and observing invalidations from [broker] until the receiver [CoroutineScope] is cancelled.
 */
public suspend fun CoroutineScope.PostgresScheduleRepository(
    database: PostgresDatabase,
    broker: MqBroker,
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
        broker = broker,
        scope = this@PostgresScheduleRepository,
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

private fun decodeScheduleRow(row: ResultRow): ScheduleRecord = ScheduleRecord(
    scheduleId = row[SchedulesTable.scheduleId],
    agentId = AgentId(row[SchedulesTable.agentId]),
    triggerAt = row[SchedulesTable.triggerAt],
    cron = row[SchedulesTable.cron],
    description = row[SchedulesTable.description],
    createdAt = row[SchedulesTable.createdAt],
)
