@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.agentsession.inmemory

import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentschedule.contract.ScheduleRepository
import io.github.stream29.kodex.agentschedule.contract.ScheduleTarget
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Instant

/** Shared in-memory [ScheduleRepository] test fixture used across JVM backend test suites. */
public class InMemoryScheduleRepository(
    private val beforeListDue: suspend () -> Unit = {},
) : ScheduleRepository {
    private val mutex = Mutex()
    private val records = linkedMapOf<Long, ScheduleRecord>()
    private var nextId = 1L
    private val mutableNextTriggerAt = MutableStateFlow<Instant?>(null)
    public override val nextTriggerAt: StateFlow<Instant?> = mutableNextTriggerAt.asStateFlow()

    public override suspend fun create(
        target: ScheduleTarget,
        triggerAt: Instant,
        cron: String?,
        description: String,
        createdAt: Instant,
    ): ScheduleRecord = mutex.withLock {
        val record = ScheduleRecord(
            scheduleId = nextId++,
            target = target,
            triggerAt = triggerAt,
            cron = cron,
            description = description,
            createdAt = createdAt,
        )
        records[record.scheduleId] = record
        recomputeNextLocked()
        record
    }

    public override suspend fun list(target: ScheduleTarget): List<ScheduleRecord> = mutex.withLock {
        records.values.filter { it.target == target }.sortedBy { it.triggerAt }
    }

    public override suspend fun get(scheduleId: Long): ScheduleRecord? = mutex.withLock { records[scheduleId] }

    public override suspend fun listDue(now: Instant): List<ScheduleRecord> {
        beforeListDue()
        return mutex.withLock {
            records.values
                .filter { it.triggerAt <= now }
                .sortedWith(compareBy<ScheduleRecord> { it.triggerAt }.thenBy { it.scheduleId })
        }
    }

    public override suspend fun advance(scheduleId: Long, nextTriggerAt: Instant): Boolean = mutex.withLock {
        val existing = records[scheduleId] ?: return@withLock false
        records[scheduleId] = existing.copy(triggerAt = nextTriggerAt)
        recomputeNextLocked()
        true
    }

    public override suspend fun delete(scheduleId: Long): Boolean = mutex.withLock {
        val removed = records.remove(scheduleId) != null
        if (removed) recomputeNextLocked()
        removed
    }

    public override suspend fun deleteForAcpSession(acpSessionId: AcpSessionId) {
        val target = ScheduleTarget.AcpSession(acpSessionId)
        mutex.withLock {
            if (records.values.removeAll { it.target == target }) recomputeNextLocked()
        }
    }

    public suspend fun deleteForAgents(agentIds: Set<AgentId>) {
        if (agentIds.isEmpty()) return
        mutex.withLock {
            val removed = records.values.removeAll { it.agentId in agentIds }
            if (removed) recomputeNextLocked()
        }
    }

    private fun recomputeNextLocked() {
        mutableNextTriggerAt.value = records.values.minOfOrNull { it.triggerAt }
    }
}
