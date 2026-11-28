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
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresSqlSession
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
                        mutableNextTriggerAt.value = database.withConnection { queryEarliestTrigger(it) }
                    }
                }
            }
        }
    }

    private suspend fun <T> read(block: (PostgresSqlSession) -> T): T {
        currentCoroutineContext().ensureActive()
        return withContext(dispatcher) {
            requireAccess()
            database.withConnection(block)
        }
    }

    private suspend fun <T : Any> write(block: (PostgresSqlSession) -> T?): T? {
        currentCoroutineContext().ensureActive()
        return projectionMutex.withLock {
            withContext(NonCancellable) {
                withContext(dispatcher) {
                    requireAccess()
                    broker.publishAfterCommit(originHeaders) { signals ->
                        val update = database.transaction { tx ->
                            block(tx)?.let { it to queryEarliestTrigger(tx) }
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
            write { tx ->
                val nextId = (tx.query(
                    """
                    INSERT INTO schedules (agent_id, trigger_at, cron, description, created_at)
                    VALUES (?, ?, ?, ?, ?)
                    RETURNING schedule_id
                    """.trimIndent(),
                    listOf(agentId.value, triggerAt, normalizedCron, description, createdAt),
                ).single()[0] as Number).toLong()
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

    public actual override suspend fun list(agentId: AgentId): List<ScheduleRecord> = read { conn ->
        conn.query(
            """
            SELECT schedule_id, agent_id, trigger_at, cron, description, created_at
            FROM schedules
            WHERE agent_id = ?
            ORDER BY trigger_at ASC NULLS LAST, schedule_id ASC
            """.trimIndent(),
            listOf(agentId.value),
        ).map(::decodeScheduleRow)
    }

    public actual override suspend fun listDue(now: Instant): List<ScheduleRecord> = read { conn ->
        conn.query(
            """
            SELECT schedule_id, agent_id, trigger_at, cron, description, created_at
            FROM schedules
            WHERE trigger_at <= ?
            ORDER BY trigger_at ASC, schedule_id ASC
            """.trimIndent(),
            listOf(now),
        ).map(::decodeScheduleRow)
    }

    public actual override suspend fun advance(
        scheduleId: Long,
        nextTriggerAt: Instant,
    ): Boolean = write { tx ->
        val updated = tx.execute(
            "UPDATE schedules SET trigger_at = ? WHERE schedule_id = ?",
            listOf(nextTriggerAt, scheduleId),
        )
        Unit.takeIf { updated != 0 }
    } != null

    public actual override suspend fun delete(scheduleId: Long): Boolean = write { tx ->
        val deleted = tx.execute(
            "DELETE FROM schedules WHERE schedule_id = ?",
            listOf(scheduleId),
        )
        Unit.takeIf { deleted != 0 }
    } != null

    public actual fun deleteForSessionInTransaction(
        tx: PostgresSqlSession,
        rootAgentId: AgentId,
    ): () -> Unit {
        val deleted = tx.execute(
            "DELETE FROM schedules WHERE agent_id IN (SELECT agent_id FROM agents WHERE root_agent_id = ?)",
            listOf(rootAgentId.value),
        )
        if (deleted == 0) return {}
        val earliest = queryEarliestTrigger(tx)
        return {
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
        val initial = database.withConnection { queryEarliestTrigger(it) }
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

private fun queryEarliestTrigger(session: PostgresSqlSession): Instant? =
    session.query(
        """
        SELECT trigger_at
        FROM schedules
        WHERE trigger_at IS NOT NULL
        ORDER BY trigger_at ASC, schedule_id ASC
        LIMIT 1
        """.trimIndent(),
    ).firstOrNull()?.get(0) as Instant?

private fun decodeScheduleRow(row: List<Any?>): ScheduleRecord = ScheduleRecord(
    scheduleId = (row[0] as Number).toLong(),
    agentId = AgentId((row[1] as Number).toInt()),
    triggerAt = checkNotNull(row[2] as Instant?) { "Schedule row ${row[0]} has null trigger_at." },
    cron = row[3] as String?,
    description = row[4] as String,
    createdAt = row[5] as Instant,
)
