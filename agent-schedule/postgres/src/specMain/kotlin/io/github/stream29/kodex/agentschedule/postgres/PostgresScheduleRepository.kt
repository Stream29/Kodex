@file:OptIn(kotlin.time.ExperimentalTime::class)
@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.agentschedule.postgres

import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentschedule.contract.ScheduleRepository
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresSqlSession
import io.github.stream29.kodex.utils.mq.MqBroker
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.StateFlow
import kotlin.time.Instant

/**
 * PostgreSQL-backed [ScheduleRepository] persisting the `schedules` table.
 */
public expect class PostgresScheduleRepository : ScheduleRepository {
    override val nextTriggerAt: StateFlow<Instant?>

    override suspend fun create(
        agentId: AgentId,
        triggerAt: Instant,
        cron: String?,
        description: String,
        createdAt: Instant,
    ): ScheduleRecord

    override suspend fun list(agentId: AgentId): List<ScheduleRecord>
    override suspend fun listDue(now: Instant): List<ScheduleRecord>
    override suspend fun advance(scheduleId: Long, nextTriggerAt: Instant): Boolean
    override suspend fun delete(scheduleId: Long): Boolean

    /**
     * Deletes schedules targeting [rootAgentId] or any child `agents` row belonging to [rootAgentId]
     * inside an already-open PostgreSQL transaction [tx] (before `DELETE FROM agents` cascades).
     *
     * Returns an after-commit callback that updates local [nextTriggerAt] and publishes
     * `schedules` when at least one schedule was deleted (or a no-op otherwise). Call it only
     * after the enclosing transaction commits, never on rollback.
     */
    public fun deleteForSessionInTransaction(tx: PostgresSqlSession, rootAgentId: AgentId): () -> Unit
}

/**
 * Opens a [PostgresScheduleRepository] borrowing caller-owned [database], reading the
 * already-installed `schedules` schema to initialize [ScheduleRepository.nextTriggerAt]
 * and observing invalidations from [broker] until the receiver [CoroutineScope] is cancelled.
 */
public expect suspend fun CoroutineScope.PostgresScheduleRepository(
    database: PostgresDatabase,
    broker: MqBroker,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    requireAccess: () -> Unit = {},
): PostgresScheduleRepository
