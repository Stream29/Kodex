@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.agentsession.inmemory

import io.github.stream29.kodex.agentschedule.contract.NonRootScheduleTargetException
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentschedule.contract.ScheduleRepository
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.DynamicEventId
import io.github.stream29.kodex.agentstorage.cleanmodels.encode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.scheduler.contract.CronExpression
import io.github.stream29.kodex.scheduler.contract.nextCronTriggerAt
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.TimeZone
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

private val scheduleOrder = compareBy<ScheduleRecord> { it.triggerAt }.thenBy { it.scheduleId }

/** Shared in-memory [ScheduleRepository] test fixture used across JVM backend test suites. */
public class InMemoryScheduleRepository(
    private val clock: Clock = Clock.System,
    private val store: InMemorySessionStore = InMemorySessionStore(),
    private val onSessionGroupsChanged: suspend (Set<AgentCwd>) -> Unit = {},
) : ScheduleRepository {
    public override val changesNonce: StateFlow<Long> = store.scheduleChangesNonce.asStateFlow()

    public override suspend fun create(
        agentId: AgentId,
        trigger: ScheduleTriggerSpec,
        description: String,
        zone: TimeZone,
    ): ScheduleRecord {
        val (record, unarchivedCwd) = store.mutex.withLock {
            val node = store.agents[agentId]
            if (node != null && node.identity.parentAgentId != null) {
                throw NonRootScheduleTargetException(agentId)
            }
            val now = clock.now()
            val (triggerAt, cron, zoneId) = resolveTrigger(trigger, now, zone)
            val unarchived = if (node != null && node.archivedAt != null) {
                node.archivedAt = null
                node.storage.getWorkspace()
            } else {
                null
            }
            val id = store.nextScheduleId++
            val created = ScheduleRecord(
                scheduleId = id,
                agentId = agentId,
                triggerAt = triggerAt,
                cron = cron,
                description = description,
                createdAt = now,
                zoneId = zoneId,
                nextFireEventId = DynamicEventId.Fired(id, 1L).encode(),
            )
            store.schedules[id] = created
            store.scheduleFireSeqs[id] = 1L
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

    public override suspend fun update(
        scheduleId: Long,
        trigger: ScheduleTriggerSpec?,
        description: String?,
        zone: TimeZone,
    ): ScheduleRecord? = store.mutex.withLock {
        val current = store.schedules[scheduleId] ?: return@withLock null
        val now = clock.now()
        val saved = if (trigger != null) {
            val (triggerAt, cron, zoneId) = resolveTrigger(trigger, now, zone)
            current.copy(
                triggerAt = triggerAt,
                cron = cron,
                zoneId = zoneId,
                description = description ?: current.description,
                deadLetterError = null,
            )
        } else {
            current.copy(description = description ?: current.description)
        }
        store.schedules[scheduleId] = saved
        store.publishScheduleChangeLocked()
        saved
    }

    public override suspend fun delete(scheduleId: Long): Boolean = store.mutex.withLock {
        val removed = store.schedules.remove(scheduleId) != null
        store.scheduleFireSeqs.remove(scheduleId)
        if (removed) store.publishScheduleChangeLocked()
        removed
    }

    public suspend fun deleteForAgents(agentIds: Set<AgentId>) {
        if (agentIds.isEmpty()) return
        store.mutex.withLock {
            val removedIds = store.schedules.values.filter { it.agentId in agentIds }.map { it.scheduleId }
            val removed = store.schedules.values.removeAll { it.agentId in agentIds }
            removedIds.forEach(store.scheduleFireSeqs::remove)
            if (removed) store.publishScheduleChangeLocked()
        }
    }

    /** Test helper to simulate L0 firing a schedule in-memory (advances `fireSeq` for cron, deletes one-shot). */
    public suspend fun fireNow(scheduleId: Long, now: Instant = clock.now()): ScheduleRecord? = store.mutex.withLock {
        val current = store.schedules[scheduleId] ?: return@withLock null
        val seq = store.scheduleFireSeqs[scheduleId] ?: 1L
        val cron = current.cron
        if (cron != null) {
            val zone = current.zoneId?.let(TimeZone::of) ?: TimeZone.UTC
            val nextAt = nextCronTriggerAt(CronExpression(cron), now, zone)
            val nextSeq = seq + 1L
            store.scheduleFireSeqs[scheduleId] = nextSeq
            store.schedules[scheduleId] = current.copy(
                triggerAt = nextAt,
                nextFireEventId = DynamicEventId.Fired(scheduleId, nextSeq).encode(),
            )
        } else {
            store.schedules.remove(scheduleId)
            store.scheduleFireSeqs.remove(scheduleId)
        }
        store.publishScheduleChangeLocked()
        current
    }

    private fun resolveTrigger(
        trigger: ScheduleTriggerSpec,
        now: Instant,
        zone: TimeZone,
    ): Triple<Instant, String?, String?> = when (trigger) {
        is ScheduleTriggerSpec.At -> Triple(trigger.triggerAt, null, null)
        is ScheduleTriggerSpec.DelaySeconds -> {
            require(trigger.seconds > 0L) { "Schedule delay must be positive: ${trigger.seconds}" }
            Triple(now + trigger.seconds.seconds, null, null)
        }
        is ScheduleTriggerSpec.Cron -> {
            val trimmed = trigger.expression.trim()
            val next = nextCronTriggerAt(CronExpression(trimmed), now, zone)
            Triple(next, trimmed, zone.id)
        }
    }
}
