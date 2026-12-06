@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.agentsession.inmemory

import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentschedule.contract.ScheduleRepository
import io.github.stream29.kodex.agentschedule.contract.ScheduleTarget
import io.github.stream29.kodex.agentschedule.contract.nextCronTriggerAt
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Instant

private val scheduleOrder = compareBy<ScheduleRecord> { it.triggerAt }.thenBy { it.scheduleId }

/** Shared in-memory [ScheduleRepository] test fixture used across JVM backend test suites. */
public class InMemoryScheduleRepository(
    private val beforeListDue: suspend () -> Unit = {},
) : ScheduleRepository {
    private val mutex = Mutex()
    private val records = linkedMapOf<Long, ScheduleRecord>()
    private var nextId = 1L
    private val mutableNextTriggerAt = MutableStateFlow<Instant?>(null)
    private val mutableChangesNonce = MutableStateFlow(0L)
    public override val nextTriggerAt: StateFlow<Instant?> = mutableNextTriggerAt.asStateFlow()
    public override val changesNonce: StateFlow<Long> = mutableChangesNonce.asStateFlow()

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
            cron = normalizeCron(cron, createdAt),
            description = description,
            createdAt = createdAt,
        )
        records[record.scheduleId] = record
        publishChangeLocked()
        record
    }

    public override suspend fun list(target: ScheduleTarget): List<ScheduleRecord> = mutex.withLock {
        records.values.filter { it.target == target }.sortedWith(scheduleOrder)
    }

    public override suspend fun listAll(): List<ScheduleRecord> = mutex.withLock {
        records.values.sortedWith(scheduleOrder)
    }

    public override suspend fun get(scheduleId: Long): ScheduleRecord? = mutex.withLock { records[scheduleId] }

    public override suspend fun update(scheduleId: Long, edit: (ScheduleRecord) -> ScheduleRecord): ScheduleRecord? =
        mutex.withLock {
            val current = records[scheduleId] ?: return@withLock null
            val updated = edit(current)
            val saved = current.copy(
                triggerAt = updated.triggerAt,
                cron = normalizeCron(updated.cron, current.createdAt),
                description = updated.description,
            )
            records[scheduleId] = saved
            publishChangeLocked()
            saved
        }

    public override suspend fun listDue(now: Instant): List<ScheduleRecord> {
        beforeListDue()
        return mutex.withLock {
            records.values
                .filter { it.triggerAt <= now }
                .sortedWith(scheduleOrder)
        }
    }

    public override suspend fun advance(scheduleId: Long, nextTriggerAt: Instant): Boolean = mutex.withLock {
        val existing = records[scheduleId] ?: return@withLock false
        records[scheduleId] = existing.copy(triggerAt = nextTriggerAt)
        publishChangeLocked()
        true
    }

    public override suspend fun delete(scheduleId: Long): Boolean = mutex.withLock {
        val removed = records.remove(scheduleId) != null
        if (removed) publishChangeLocked()
        removed
    }

    public override suspend fun deleteForAcpSession(acpSessionId: AcpSessionId) {
        val target = ScheduleTarget.AcpSession(acpSessionId)
        mutex.withLock {
            if (records.values.removeAll { it.target == target }) publishChangeLocked()
        }
    }

    public suspend fun deleteForAgents(agentIds: Set<AgentId>) {
        if (agentIds.isEmpty()) return
        mutex.withLock {
            val removed = records.values.removeAll { it.agentId in agentIds }
            if (removed) publishChangeLocked()
        }
    }

    private fun publishChangeLocked() {
        mutableNextTriggerAt.value = records.values.minOfOrNull { it.triggerAt }
        mutableChangesNonce.value += 1L
    }

    private fun normalizeCron(cron: String?, createdAt: Instant): String? =
        cron?.trim()?.also { nextCronTriggerAt(it, createdAt) }
}
