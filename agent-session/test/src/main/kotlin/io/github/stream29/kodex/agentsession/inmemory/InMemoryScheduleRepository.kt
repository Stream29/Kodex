@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.agentsession.inmemory

import io.github.stream29.kodex.agentschedule.contract.NonRootScheduleTargetException
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentschedule.contract.ScheduleRepository
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.scheduler.contract.CronExpression
import io.github.stream29.kodex.scheduler.contract.nextCronTriggerAt
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.TimeZone
import kotlin.time.Instant

private val scheduleOrder = compareBy<ScheduleRecord> { it.triggerAt }.thenBy { it.scheduleId }

/** Shared in-memory [ScheduleRepository] test fixture used across JVM backend test suites. */
public class InMemoryScheduleRepository(
    private val beforeListDue: suspend () -> Unit = {},
    private val store: InMemorySessionStore = InMemorySessionStore(),
    private val onSessionGroupsChanged: suspend (Set<AgentCwd>) -> Unit = {},
) : ScheduleRepository {
    public override val nextTriggerAt: StateFlow<Instant?> = store.nextTriggerAt.asStateFlow()
    public override val changesNonce: StateFlow<Long> = store.scheduleChangesNonce.asStateFlow()

    public override suspend fun create(
        agentId: AgentId,
        triggerAt: Instant,
        cron: String?,
        description: String,
        createdAt: Instant,
    ): ScheduleRecord {
        val (record, unarchivedCwd) = store.mutex.withLock {
            val node = store.agents[agentId]
            if (node != null && node.identity.parentAgentId != null) {
                throw NonRootScheduleTargetException(agentId)
            }
            val normalizedCron = normalizeCron(cron, createdAt)
            val unarchived = if (node != null && node.archivedAt != null) {
                node.archivedAt = null
                node.storage.getWorkspace()
            } else {
                null
            }
            val created = ScheduleRecord(
                scheduleId = store.nextScheduleId++,
                agentId = agentId,
                triggerAt = triggerAt,
                cron = normalizedCron,
                description = description,
                createdAt = createdAt,
            )
            store.schedules[created.scheduleId] = created
            store.publishScheduleChangeLocked()
            created to unarchived
        }
        unarchivedCwd?.let { onSessionGroupsChanged(setOf(it)) }
        return record
    }

    public override suspend fun list(agentId: AgentId): List<ScheduleRecord> = store.mutex.withLock {
        val node = store.agents[agentId]
        if (node != null && node.identity.parentAgentId != null) {
            throw NonRootScheduleTargetException(agentId)
        }
        store.schedules.values.filter { it.agentId == agentId }.sortedWith(scheduleOrder)
    }

    public override suspend fun listAll(): List<ScheduleRecord> = store.mutex.withLock {
        store.schedules.values.sortedWith(scheduleOrder)
    }

    public override suspend fun get(scheduleId: Long): ScheduleRecord? = store.mutex.withLock { store.schedules[scheduleId] }

    public override suspend fun update(scheduleId: Long, edit: (ScheduleRecord) -> ScheduleRecord): ScheduleRecord? =
        store.mutex.withLock {
            val current = store.schedules[scheduleId] ?: return@withLock null
            val updated = edit(current)
            val saved = current.copy(
                triggerAt = updated.triggerAt,
                cron = normalizeCron(updated.cron, current.createdAt),
                description = updated.description,
            )
            store.schedules[scheduleId] = saved
            store.publishScheduleChangeLocked()
            saved
        }

    public override suspend fun listDue(now: Instant): List<ScheduleRecord> {
        beforeListDue()
        return store.mutex.withLock {
            store.schedules.values
                .filter { it.triggerAt <= now }
                .sortedWith(scheduleOrder)
        }
    }

    public override suspend fun advance(scheduleId: Long, nextTriggerAt: Instant): Boolean = store.mutex.withLock {
        val existing = store.schedules[scheduleId] ?: return@withLock false
        store.schedules[scheduleId] = existing.copy(triggerAt = nextTriggerAt)
        store.publishScheduleChangeLocked()
        true
    }

    public override suspend fun delete(scheduleId: Long): Boolean = store.mutex.withLock {
        val removed = store.schedules.remove(scheduleId) != null
        if (removed) store.publishScheduleChangeLocked()
        removed
    }

    public suspend fun deleteForAgents(agentIds: Set<AgentId>) {
        if (agentIds.isEmpty()) return
        store.mutex.withLock {
            val removed = store.schedules.values.removeAll { it.agentId in agentIds }
            if (removed) store.publishScheduleChangeLocked()
        }
    }

    private fun normalizeCron(cron: String?, createdAt: Instant): String? =
        cron?.trim()?.also { nextCronTriggerAt(CronExpression(it), createdAt, TimeZone.currentSystemDefault()) }
}
