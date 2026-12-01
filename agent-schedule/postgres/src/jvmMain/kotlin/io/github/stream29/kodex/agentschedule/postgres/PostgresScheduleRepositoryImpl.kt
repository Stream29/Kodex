@file:OptIn(kotlin.time.ExperimentalTime::class, kotlin.uuid.ExperimentalUuidApi::class)
@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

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
import org.jetbrains.exposed.v1.core.inSubQuery
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insertReturning
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.time.Instant
import kotlin.uuid.Uuid

public actual class PostgresScheduleRepository internal constructor(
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

    public actual override val nextTriggerAt: StateFlow<Instant?> =
        mutableNextTriggerAt.asStateFlow()

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            broker.subscribeSignals(setOf(BackendSignalKeys.Schedules), DefaultMqTopicBufferCapacity).collect { delivery ->
                if (delivery is SignalDelivery.Signal && delivery.headers[MqHeaders.OriginId] == originId) return@collect
                projectionMutex.withLock {
                    withContext(dispatcher) {
                        requireAccess()
                        mutableNextTriggerAt.value = database.transaction { queryEarliestTrigger() }
                    }
                }
            }
        }
    }

    private suspend fun <T> read(block: JdbcTransaction.() -> T): T {
        currentCoroutineContext().ensureActive()
        return withContext(dispatcher) {
            requireAccess()
            database.transaction(block)
        }
    }

    private suspend fun <T : Any> write(block: JdbcTransaction.() -> T?): T? {
        currentCoroutineContext().ensureActive()
        return projectionMutex.withLock {
            withContext(NonCancellable) {
                withContext(dispatcher) {
                    requireAccess()
                    broker.publishAfterCommit(originHeaders) { signals ->
                        val update = database.transaction {
                            block()?.let { it to queryEarliestTrigger() }
                        }
                        update?.let { (result, earliest) ->
                            mutableNextTriggerAt.value = earliest
                            signals.add(BackendSignalKeys.Schedules)
                            result
                        }
                    }
                }
            }
        }
    }

    public actual override suspend fun create(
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

    public actual override suspend fun list(agentId: AgentId): List<ScheduleRecord> = read {
        SchedulesTable
            .selectAll()
            .where { SchedulesTable.agentId eq agentId.value }
            .orderBy(
                SchedulesTable.triggerAt to SortOrder.ASC_NULLS_LAST,
                SchedulesTable.scheduleId to SortOrder.ASC,
            )
            .map(::decodeScheduleRow)
    }

    public actual override suspend fun listDue(now: Instant): List<ScheduleRecord> = read {
        SchedulesTable
            .selectAll()
            .where { SchedulesTable.triggerAt lessEq now }
            .orderBy(
                SchedulesTable.triggerAt to SortOrder.ASC,
                SchedulesTable.scheduleId to SortOrder.ASC,
            )
            .map(::decodeScheduleRow)
    }

    public actual override suspend fun advance(
        scheduleId: Long,
        nextTriggerAt: Instant,
    ): Boolean = write {
        val updated = SchedulesTable.update({ SchedulesTable.scheduleId eq scheduleId }) {
            it[triggerAt] = nextTriggerAt
        }
        Unit.takeIf { updated != 0 }
    } != null

    public actual override suspend fun delete(scheduleId: Long): Boolean = write {
        val deleted = SchedulesTable.deleteWhere { SchedulesTable.scheduleId eq scheduleId }
        Unit.takeIf { deleted != 0 }
    } != null

    public actual fun deleteForSessionInTransaction(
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

public actual suspend fun CoroutineScope.PostgresScheduleRepository(
    database: PostgresDatabase,
    broker: MqBroker,
    dispatcher: CoroutineDispatcher,
    requireAccess: () -> Unit,
): PostgresScheduleRepository {
    currentCoroutineContext().ensureActive()
    return withContext(dispatcher) {
        requireAccess()
        val initial = database.transaction { queryEarliestTrigger() }
        PostgresScheduleRepository(
            database = database,
            dispatcher = dispatcher,
            requireAccess = requireAccess,
            initialNextTriggerAt = initial,
            broker = broker,
            scope = this@PostgresScheduleRepository,
        )
    }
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
