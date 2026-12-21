package io.github.stream29.kodex.agentschedule

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentschedule.contract.NonRootScheduleTargetException
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentschedule.contract.ScheduleSummary
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentschedule.contract.formatZonedCron
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.GlobalOperationRejected
import io.github.stream29.kodex.eventbus.contract.CatalogRefreshBus
import io.github.stream29.kodex.scheduler.contract.CronExpression
import io.github.stream29.kodex.scheduler.contract.Guard
import io.github.stream29.kodex.scheduler.contract.JobSnapshot
import io.github.stream29.kodex.scheduler.contract.JobStatus
import io.github.stream29.kodex.scheduler.contract.Mutation
import io.github.stream29.kodex.scheduler.contract.ScheduleSpec
import io.github.stream29.kodex.scheduler.contract.Version
import io.github.stream29.kodex.scheduler.contract.nextCronTriggerAt
import io.github.stream29.kodex.scheduler.contract.normalizeJobInstant
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.datetime.TimeZone
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

private class SimulatedDriftException(message: String) : IllegalStateException(message)

private data class FakeWakeupDelivery(
    val agentId: AgentId,
    val command: TurnControl.Steer,
    val createdAt: Instant,
)

private data class FakeAgentState(
    val agentId: AgentId,
    val rootAgentId: AgentId,
    val parentAgentId: AgentId?,
    val lifecycle: SessionLifecycle,
    val revertClock: RevertClock = RevertClock(0L),
)

private data class FakeScheduleEntity(
    val scheduleId: Long,
    val rootAgentId: AgentId,
    val description: String,
    val message: String,
    val enabled: Boolean,
    val createdAt: Instant,
    val trigger: StoredScheduleTrigger,
    val fireSeq: Long = 0L,
)

private class FakeCatalogRefreshBus : CatalogRefreshBus {
    var publishCount: Int = 0
    var failNextPublish: Boolean = false
    private val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 16)

    override suspend fun publishChange() {
        if (failNextPublish) {
            failNextPublish = false
            throw IllegalStateException("Transient catalog bus outage")
        }
        publishCount += 1
        changes.tryEmit(Unit)
    }

    override fun subscribeChanges(): Flow<Unit> = changes
}

private class ScheduleTestHarness(
    initialNow: Instant = Instant.parse("2026-12-06T00:00:00Z"),
    managedCatalog: ManagedScheduleCatalogPort? = null,
    checkAdmission: () -> Unit = {},
) {
    var now: Instant = initialNow
    var nextId: Long = 1L
    var failNextUpsertWithConflict: Boolean = false
    var committedChanges: Int = 0

    val agents: MutableMap<AgentId, FakeAgentState> = linkedMapOf()
    val schedules: MutableMap<Long, FakeScheduleEntity> = linkedMapOf()
    val jobs: MutableMap<Long, JobSnapshot> = linkedMapOf()
    val wakeups: MutableList<FakeWakeupDelivery> = mutableListOf()
    val catalogRefresh: FakeCatalogRefreshBus = FakeCatalogRefreshBus()

    fun addRoot(
        id: Int,
        lifecycle: SessionLifecycle = SessionLifecycle.Active,
        revertClock: Long = 0L,
    ): AgentId {
        val agentId = AgentId(id)
        agents[agentId] = FakeAgentState(
            agentId = agentId,
            rootAgentId = agentId,
            parentAgentId = null,
            lifecycle = lifecycle,
            revertClock = RevertClock(revertClock),
        )
        return agentId
    }

    fun addChild(id: Int, parent: AgentId): AgentId {
        val agentId = AgentId(id)
        val root = checkNotNull(agents[parent]).rootAgentId
        agents[agentId] = FakeAgentState(
            agentId = agentId,
            rootAgentId = root,
            parentAgentId = parent,
            lifecycle = SessionLifecycle.Active,
        )
        return agentId
    }

    fun markDeadLetter(scheduleId: Long, error: String) {
        val existing = checkNotNull(jobs[scheduleId])
        jobs[scheduleId] = existing.copy(
            status = JobStatus.DeadLetter,
            attempt = existing.attempt + 1,
            lastError = error,
        )
    }

    fun toRecord(entity: FakeScheduleEntity): ScheduleRecord {
        val job = jobs[entity.scheduleId]
        val triggerAt = if (entity.enabled) {
            job?.scheduledAt
        } else {
            (entity.trigger as? StoredScheduleTrigger.OneShot)?.triggerAt
        }
        val cron = (entity.trigger as? StoredScheduleTrigger.Cron)?.let {
            formatZonedCron(it.zoneId, it.expression)
        }
        val deadLetterError = job?.takeIf { it.status == JobStatus.DeadLetter }?.lastError
        return ScheduleRecord(
            scheduleId = entity.scheduleId,
            agentId = entity.rootAgentId,
            triggerAt = triggerAt,
            cron = cron,
            description = entity.description,
            message = entity.message,
            enabled = entity.enabled,
            createdAt = entity.createdAt,
            deadLetterError = deadLetterError,
        )
    }

    private fun specFirstTime(spec: ScheduleSpec): Instant = when (spec) {
        is ScheduleSpec.OneShot -> spec.at
        is ScheduleSpec.Cron -> spec.first
        is ScheduleSpec.FixedDelay -> spec.first
    }

    private val store: ScheduleStore = object : ScheduleStore {
        override suspend fun list(agentId: AgentId): List<ScheduleRecord> =
            schedules.values
                .filter { it.rootAgentId == agentId }
                .map(::toRecord)
                .sortedWith(ScheduleRecordComparator)

        override suspend fun listAll(): List<ScheduleRecord> =
            schedules.values
                .map(::toRecord)
                .sortedWith(ScheduleRecordComparator)

        override suspend fun get(scheduleId: Long): ScheduleRecord? =
            schedules[scheduleId]?.let(::toRecord)

        override suspend fun <T> write(block: ScheduleWriteTransaction.() -> T): T {
            var lastDrift: SimulatedDriftException? = null
            repeat(16) {
                val savedNextId = nextId
                val savedAgents = LinkedHashMap(agents)
                val savedSchedules = LinkedHashMap(schedules)
                val savedJobs = LinkedHashMap(jobs)
                val savedWakeups = ArrayList(wakeups)
                val tx = FakeWriteTx(now)
                try {
                    return block(tx).also {
                        if (tx.changed) committedChanges += 1
                    }
                } catch (drift: SimulatedDriftException) {
                    nextId = savedNextId
                    agents.clear()
                    agents.putAll(savedAgents)
                    schedules.clear()
                    schedules.putAll(savedSchedules)
                    jobs.clear()
                    jobs.putAll(savedJobs)
                    wakeups.clear()
                    wakeups.addAll(savedWakeups)
                    lastDrift = drift
                } catch (failure: Throwable) {
                    nextId = savedNextId
                    agents.clear()
                    agents.putAll(savedAgents)
                    schedules.clear()
                    schedules.putAll(savedSchedules)
                    jobs.clear()
                    jobs.putAll(savedJobs)
                    wakeups.clear()
                    wakeups.addAll(savedWakeups)
                    throw failure
                }
            }
            throw checkNotNull(lastDrift)
        }
    }

    private inner class FakeWriteTx(override val now: Instant) : ScheduleWriteTransaction {
        var changed: Boolean = false

        override fun markChanged() {
            changed = true
        }

        override fun insertSchedule(
            rootAgentId: AgentId,
            description: String,
            message: String,
            createdAt: Instant,
            trigger: StoredScheduleTrigger,
        ): Long {
            val id = nextId++
            schedules[id] = FakeScheduleEntity(
                scheduleId = id,
                rootAgentId = rootAgentId,
                description = description,
                message = message,
                enabled = true,
                createdAt = createdAt,
                trigger = trigger,
            )
            return id
        }

        override fun lockScheduleTree(scheduleId: Long): AgentId? =
            schedules[scheduleId]?.rootAgentId

        override fun lockSchedule(scheduleId: Long, expectedRootAgentId: AgentId): StoredScheduleRow? {
            val row = schedules[scheduleId] ?: return null
            if (row.rootAgentId != expectedRootAgentId) {
                failConcurrentMutation("Schedule $scheduleId root drifted.")
            }
            return StoredScheduleRow(
                scheduleId = row.scheduleId,
                rootAgentId = row.rootAgentId,
                description = row.description,
                message = row.message,
                enabled = row.enabled,
                createdAt = row.createdAt,
                trigger = row.trigger,
            )
        }

        override fun updateScheduleRow(
            scheduleId: Long,
            description: String?,
            message: String?,
            enabled: Boolean,
            trigger: StoredScheduleTrigger?,
        ) {
            val existing = checkNotNull(schedules[scheduleId])
            schedules[scheduleId] = existing.copy(
                description = description ?: existing.description,
                message = message ?: existing.message,
                enabled = enabled,
                trigger = trigger ?: existing.trigger,
            )
        }

        override fun incrementFireSeq(scheduleId: Long): Long {
            val existing = checkNotNull(schedules[scheduleId])
            val next = existing.fireSeq + 1L
            schedules[scheduleId] = existing.copy(fireSeq = next)
            return next
        }

        override fun deleteLockedSchedule(scheduleId: Long) {
            checkNotNull(schedules.remove(scheduleId))
        }

        override fun queryScheduleRecord(scheduleId: Long): ScheduleRecord? =
            schedules[scheduleId]?.let(::toRecord)

        override fun inspectJob(scheduleId: Long): JobSnapshot? = jobs[scheduleId]

        override fun upsertJob(scheduleId: Long, spec: ScheduleSpec, guard: Guard): Mutation {
            if (failNextUpsertWithConflict) {
                failNextUpsertWithConflict = false
                return Mutation.Conflict
            }
            val current = jobs[scheduleId]
            return when (guard) {
                Guard.Missing -> {
                    if (current != null) return Mutation.Conflict
                    val version = Version(revision = 1L, fireSeq = 1L)
                    jobs[scheduleId] = JobSnapshot(
                        version = version,
                        spec = spec,
                        scheduledAt = specFirstTime(spec),
                        status = JobStatus.Scheduled,
                        attempt = 0,
                        lastError = null,
                    )
                    Mutation.Written(version)
                }
                is Guard.At -> {
                    if (current == null) return Mutation.Absent
                    if (current.status == JobStatus.DeadLetter || current.version != guard.version) {
                        return Mutation.Conflict
                    }
                    val nextVersion = current.version.copy(revision = current.version.revision + 1L)
                    jobs[scheduleId] = current.copy(
                        version = nextVersion,
                        spec = spec,
                        scheduledAt = specFirstTime(spec),
                        status = JobStatus.Scheduled,
                        lastError = null,
                    )
                    Mutation.Written(nextVersion)
                }
            }
        }

        override fun replaceDeadLetterJob(
            scheduleId: Long,
            expected: Version,
            spec: ScheduleSpec,
        ): Mutation {
            val current = jobs[scheduleId] ?: return Mutation.Absent
            if (current.status != JobStatus.DeadLetter || current.version != expected) {
                return Mutation.Conflict
            }
            val nextVersion = current.version.copy(revision = current.version.revision + 1L)
            jobs[scheduleId] = JobSnapshot(
                version = nextVersion,
                spec = spec,
                scheduledAt = specFirstTime(spec),
                status = JobStatus.Scheduled,
                attempt = 0,
                lastError = null,
            )
            return Mutation.Written(nextVersion)
        }

        override fun cancelJobIfPresent(scheduleId: Long): Mutation =
            if (jobs.remove(scheduleId) != null) Mutation.Written(Version(1L, 1L)) else Mutation.Absent

        override fun failConcurrentMutation(message: String): Nothing =
            throw SimulatedDriftException(message)
    }

    private val targetGuard: ScheduleTargetGuard = object : ScheduleTargetGuard {
        override suspend fun isChildAgent(agentId: AgentId): Boolean =
            agents[agentId]?.parentAgentId != null

        override fun lockAndInspectCreateTarget(tx: ScheduleTxContext, agentId: AgentId): ScheduleTargetStatus {
            val agent = agents[agentId] ?: return ScheduleTargetStatus.NotFound
            if (agent.parentAgentId != null) return ScheduleTargetStatus.Subagent
            return when (agent.lifecycle) {
                is SessionLifecycle.Archived -> ScheduleTargetStatus.Archived
                SessionLifecycle.Active, SessionLifecycle.Scheduled -> ScheduleTargetStatus.Ready
            }
        }

        override fun lockRootForUpdate(tx: ScheduleTxContext, rootAgentId: AgentId): LockedScheduleRoot? {
            val agent = agents[rootAgentId] ?: return null
            return LockedScheduleRoot(agent.agentId, agent.rootAgentId, agent.revertClock)
        }

        override fun refreshSessionType(tx: ScheduleTxContext, rootAgentId: AgentId) {
            val agent = checkNotNull(agents[rootAgentId]) { "Missing root $rootAgentId" }
            check(agent.lifecycle == SessionLifecycle.Active || agent.lifecycle == SessionLifecycle.Scheduled) {
                "Schedule target $rootAgentId is not an active or scheduled session."
            }
            val hasSchedule = schedules.values.any { it.rootAgentId == rootAgentId }
            agents[rootAgentId] = agent.copy(
                lifecycle = if (hasSchedule) SessionLifecycle.Scheduled else SessionLifecycle.Active,
            )
        }
    }

    private val wakeupPort: ScheduleWakeupPort = ScheduleWakeupPort { _, agentId, command, createdAt ->
        wakeups += FakeWakeupDelivery(agentId, command, createdAt)
    }

    val service: ScheduleService = ScheduleService(
        store = store,
        targetGuard = targetGuard,
        wakeup = wakeupPort,
        catalogRefresh = catalogRefresh,
        managedCatalog = managedCatalog,
        checkAdmission = checkAdmission,
    )
}

private suspend fun assertGlobalRejection(
    expectedCode: BusinessErrorCode,
    block: suspend () -> Unit,
): IllegalArgumentException {
    val failure = assertFailsWith<IllegalArgumentException> { block() }
    val marker = assertIs<GlobalOperationRejected>(failure.cause)
    assertEquals(expectedCode, marker.code)
    return failure
}

val scheduleServiceTest by testSuite {
    test("creates one-shot and zoned cron schedules, maintains Root.Scheduled, sorts lists, and publishes G87") {
        val harness = ScheduleTestHarness()
        val root = harness.addRoot(10)

        val delayRecord = harness.service.create(
            agentId = root,
            trigger = ScheduleTriggerSpec.DelaySeconds(60),
            description = "check inbox",
            message = "  line 1\nline 2  ",
        )
        assertEquals(harness.now + 60.seconds, delayRecord.triggerAt)
        assertNull(delayRecord.cron)
        assertTrue(delayRecord.enabled)
        assertEquals("  line 1\nline 2  ", delayRecord.message)
        assertEquals(SessionLifecycle.Scheduled, harness.agents[root]?.lifecycle)
        assertEquals(delayRecord.triggerAt, harness.jobs[delayRecord.scheduleId]?.scheduledAt)
        assertEquals(1, harness.catalogRefresh.publishCount)

        val cronRecord = harness.service.create(
            agentId = root,
            trigger = ScheduleTriggerSpec.Cron("  CRON_TZ=Asia/Shanghai   0 9 * * 1-5  "),
            description = "standup",
            message = "morning check",
        )
        assertEquals("CRON_TZ=Asia/Shanghai 0 9 * * 1-5", cronRecord.cron)
        val expectedNext = nextCronTriggerAt(
            CronExpression("0 9 * * 1-5"),
            harness.now,
            TimeZone.of("Asia/Shanghai"),
        )
        assertEquals(expectedNext, cronRecord.triggerAt)
        assertEquals(expectedNext, harness.jobs[cronRecord.scheduleId]?.scheduledAt)
        assertEquals(2, harness.catalogRefresh.publishCount)

        val earlier = harness.service.create(
            root,
            ScheduleTriggerSpec.At(harness.now + 30.seconds),
            "earlier",
            "ping",
        )
        val pausedLater = harness.service.create(
            root,
            ScheduleTriggerSpec.At(harness.now + 10.seconds),
            "paused",
            "later",
        )
        harness.service.update(pausedLater.scheduleId, enabled = false)

        val expectedOrder = listOf(earlier.scheduleId, delayRecord.scheduleId, cronRecord.scheduleId, pausedLater.scheduleId)
        assertEquals(expectedOrder, harness.service.list(root).map { it.scheduleId })
        assertEquals(expectedOrder, harness.service.listAll().map { it.record.scheduleId })
        assertEquals(cronRecord, harness.service.get(cronRecord.scheduleId))
        assertNull(harness.service.get(999L))
    }

    test("listAll delegates to ManagedScheduleCatalogPort when wired for GET /schedules") {
        val sample = ScheduleRecord(
            scheduleId = 42L,
            agentId = AgentId(7),
            triggerAt = Instant.parse("2026-12-06T09:00:00Z"),
            cron = "CRON_TZ=UTC 0 9 * * *",
            description = "daily",
            message = "ping",
            enabled = true,
            createdAt = Instant.parse("2026-12-06T00:00:00Z"),
        )
        val enriched = ManagedScheduleEntry(
            record = sample,
            sessionName = "Ops",
            cwd = "/workspace",
            environmentId = "env-1",
            sessionRunning = true,
            environmentOnline = true,
        )
        val harness = ScheduleTestHarness(
            managedCatalog = object : ManagedScheduleCatalogPort {
                override suspend fun listAll(): List<ManagedScheduleEntry> = listOf(enriched)
                override suspend fun listSummaries(): List<ScheduleSummary> =
                    error("listAll must not call listSummaries")
            },
        )
        assertEquals(listOf(enriched), harness.service.listAll())
    }

    test("listSummaries delegates to ManagedScheduleCatalogPort when wired without calling listAll") {
        val sample = ScheduleRecord(
            scheduleId = 43L,
            agentId = AgentId(7),
            triggerAt = Instant.parse("2026-12-06T09:00:00Z"),
            cron = "CRON_TZ=UTC 0 9 * * *",
            description = "daily",
            message = "ping",
            enabled = true,
            createdAt = Instant.parse("2026-12-06T00:00:00Z"),
        )
        val summary = ScheduleSummary(
            record = sample,
            sessionName = "Ops",
            cwd = "/workspace",
            environmentId = "env-1",
        )
        val harness = ScheduleTestHarness(
            managedCatalog = object : ManagedScheduleCatalogPort {
                override suspend fun listAll(): List<ManagedScheduleEntry> =
                    error("listSummaries must not call listAll")
                override suspend fun listSummaries(): List<ScheduleSummary> = listOf(summary)
            },
        )
        assertEquals(listOf(summary), harness.service.listSummaries())
    }

    test("listSummaries falls back to raw store records in canonical order when managedCatalog is unwired") {
        val harness = ScheduleTestHarness()
        val root = harness.addRoot(11)
        val later = harness.service.create(root, ScheduleTriggerSpec.At(harness.now + 120.seconds), "later", "body")
        val earlier = harness.service.create(root, ScheduleTriggerSpec.At(harness.now + 30.seconds), "earlier", "body")
        val paused = harness.service.create(root, ScheduleTriggerSpec.At(harness.now + 10.seconds), "paused", "body")
        val pausedUpdated = harness.service.update(paused.scheduleId, enabled = false)

        val expected = listOf(earlier, later, pausedUpdated).map { ScheduleSummary(record = it) }
        assertEquals(expected, harness.service.listSummaries())
        assertTrue(harness.service.listSummaries().all { it.sessionName == null && it.cwd == null && it.environmentId == "" })
    }

    test("listSummaries enforces checkAdmission before querying managedCatalog or store") {
        var catalogCalls = 0
        val wiredHarness = ScheduleTestHarness(
            managedCatalog = object : ManagedScheduleCatalogPort {
                override suspend fun listAll(): List<ManagedScheduleEntry> = error("Unexpected listAll")
                override suspend fun listSummaries(): List<ScheduleSummary> {
                    catalogCalls += 1
                    return emptyList()
                }
            },
            checkAdmission = { throw IllegalStateException("admission-denied-wired") },
        )
        val wiredFailure = assertFailsWith<IllegalStateException> { wiredHarness.service.listSummaries() }
        assertEquals("admission-denied-wired", wiredFailure.message)
        assertEquals(0, catalogCalls)

        val unwiredHarness = ScheduleTestHarness(
            checkAdmission = { throw IllegalStateException("admission-denied-unwired") },
        )
        val unwiredFailure = assertFailsWith<IllegalStateException> { unwiredHarness.service.listSummaries() }
        assertEquals("admission-denied-unwired", unwiredFailure.message)
    }

    test("pausing, editing, and resuming overdue one-shot clamps due time to now and fires immediately once") {
        val harness = ScheduleTestHarness()
        val root = harness.addRoot(1, revertClock = 4L)

        val created = harness.service.create(root, ScheduleTriggerSpec.DelaySeconds(60), "old", "old body")
        val id = created.scheduleId
        val paused = harness.service.update(id, enabled = false)
        assertFalse(paused.enabled)
        assertEquals(created.triggerAt, paused.triggerAt)
        assertNull(harness.jobs[id])
        assertEquals(SessionLifecycle.Scheduled, harness.agents[root]?.lifecycle)

        val past = harness.now - 1.days
        val edited = harness.service.update(id, ScheduleTriggerSpec.At(past), "updated", "run now")
        assertFalse(edited.enabled)
        assertEquals(past, edited.triggerAt)
        assertNull(harness.jobs[id])

        // Firing a paused schedule is a no-op and emits neither wakeup nor G87 refresh.
        val refreshesBeforePausedFire = harness.catalogRefresh.publishCount
        val changesBeforePausedFire = harness.committedChanges
        assertFalse(harness.service.fire(id, harness.now))
        assertTrue(harness.wakeups.isEmpty())
        assertEquals(refreshesBeforePausedFire, harness.catalogRefresh.publishCount)
        assertEquals(changesBeforePausedFire, harness.committedChanges)

        harness.now += 5.minutes
        val resumedAt = harness.now
        val resumed = harness.service.update(id, enabled = true)
        assertTrue(resumed.enabled)
        assertEquals(normalizeJobInstant(resumedAt), resumed.triggerAt)
        assertEquals(normalizeJobInstant(resumedAt), harness.jobs[id]?.scheduledAt)

        // Firing delivers StableScheduleEvent into wakeup outbox, removes one-shot row, and restores Root.Active.
        val refreshesBeforeFire = harness.catalogRefresh.publishCount
        assertTrue(harness.service.fire(id, harness.now))
        assertEquals(refreshesBeforeFire + 1, harness.catalogRefresh.publishCount)
        val delivery = harness.wakeups.single()
        assertEquals(root, delivery.agentId)
        assertEquals(harness.now, delivery.createdAt)
        assertEquals("schedule:$id:fire:1", delivery.command.sourceEventId)
        assertEquals("schedule:$id:fire:1", delivery.command.commandId)
        assertEquals(RevertClock(4L), delivery.command.targetEpoch)
        assertEquals(root, delivery.command.ownerAgentId)
        assertEquals(listOf(StableScheduleEvent(id, "updated", "run now")), delivery.command.events)
        assertNull(harness.service.get(id))
        assertEquals(SessionLifecycle.Active, harness.agents[root]?.lifecycle)
        // L0 JobStore.succeed owns job deletion, so fireInTransaction leaves the job row intact.
        assertNotNull(harness.jobs[id])
    }

    test("paused cron recalculates next future occurrence on resume with no catch-up and monotonic fire_seq") {
        val harness = ScheduleTestHarness(initialNow = Instant.parse("2026-12-06T00:00:00Z"))
        val root = harness.addRoot(2, revertClock = 2L)

        val created = harness.service.create(
            root,
            ScheduleTriggerSpec.Cron("CRON_TZ=UTC 0 9 * * *"),
            "daily",
            "first",
        )
        val id = created.scheduleId
        assertTrue(harness.service.fire(id, Instant.parse("2026-12-06T09:00:00Z")))
        assertNotNull(harness.service.get(id))
        assertEquals(SessionLifecycle.Scheduled, harness.agents[root]?.lifecycle)

        val paused = harness.service.update(id, enabled = false)
        assertFalse(paused.enabled)
        assertNull(paused.triggerAt)
        assertNull(harness.jobs[id])

        // Advance several days while paused; resuming must skip missed windows and pick the next future occurrence.
        harness.now = Instant.parse("2026-12-10T10:30:00Z")
        val edited = harness.service.update(id, ScheduleTriggerSpec.Cron("CRON_TZ=+08:00  5 8 * * *"), message = "second")
        assertFalse(edited.enabled)
        assertEquals("CRON_TZ=+08:00 5 8 * * *", edited.cron)
        assertNull(edited.triggerAt)
        assertNull(harness.jobs[id])

        val resumed = harness.service.update(id, enabled = true)
        val expectedNext = nextCronTriggerAt(CronExpression("5 8 * * *"), harness.now, TimeZone.of("+08:00"))
        assertTrue(resumed.enabled)
        assertEquals(expectedNext, resumed.triggerAt)
        assertEquals(expectedNext, harness.jobs[id]?.scheduledAt)

        assertTrue(harness.service.fire(id, expectedNext))
        assertEquals(2, harness.wakeups.size)
        assertEquals(listOf("first", "second"), harness.wakeups.map {
            assertIs<StableScheduleEvent>(it.command.events.single()).message
        })
        assertEquals(listOf("schedule:$id:fire:1", "schedule:$id:fire:2"), harness.wakeups.map { it.command.sourceEventId })
    }

    test("enabled edits preserve live jobs, recover dead letters, retry concurrent drift, and delete updates lifecycle") {
        val harness = ScheduleTestHarness()
        val root = harness.addRoot(3)

        val first = harness.service.create(root, ScheduleTriggerSpec.DelaySeconds(60), "one", "body")
        val second = harness.service.create(root, ScheduleTriggerSpec.DelaySeconds(120), "two", "body")
        val originalJob = checkNotNull(harness.jobs[first.scheduleId])

        // Metadata-only update on an enabled live schedule preserves its L0 job untouched.
        harness.service.update(first.scheduleId, message = "edited", enabled = true)
        assertEquals(originalJob, harness.jobs[first.scheduleId])

        // Trigger update retries cleanly when L0 reports a transient concurrent mutation conflict.
        harness.failNextUpsertWithConflict = true
        val rescheduled = harness.service.update(first.scheduleId, ScheduleTriggerSpec.DelaySeconds(300))
        assertEquals(harness.now + 300.seconds, rescheduled.triggerAt)
        assertEquals(originalJob.version.revision + 1L, harness.jobs[first.scheduleId]?.version?.revision)

        // Dead-letter replacement clears deadLetterError and restores Scheduled status.
        harness.markDeadLetter(first.scheduleId, "fixture-error")
        assertEquals("fixture-error", harness.service.get(first.scheduleId)?.deadLetterError)
        val recovered = harness.service.update(first.scheduleId, ScheduleTriggerSpec.Cron("CRON_TZ=UTC 0 9 * * *"))
        assertNull(recovered.deadLetterError)
        assertEquals(JobStatus.Scheduled, harness.jobs[first.scheduleId]?.status)

        // Deleting one of two schedules keeps Root.Scheduled; deleting the last restores Root.Active.
        assertTrue(harness.service.delete(first.scheduleId))
        assertNull(harness.jobs[first.scheduleId])
        assertEquals(SessionLifecycle.Scheduled, harness.agents[root]?.lifecycle)
        val refreshesBeforeNoopDelete = harness.catalogRefresh.publishCount
        assertFalse(harness.service.delete(first.scheduleId))
        assertEquals(refreshesBeforeNoopDelete, harness.catalogRefresh.publishCount)

        // Transient catalog bus failure after commit does not fail the committed mutation.
        harness.catalogRefresh.failNextPublish = true
        assertTrue(harness.service.delete(second.scheduleId))
        assertEquals(SessionLifecycle.Active, harness.agents[root]?.lifecycle)
        assertFalse(harness.service.fire(second.scheduleId, harness.now + 1.hours))
    }

    test("rejects missing agents, child agents, archived roots, blank text, invalid cron, and missing updates") {
        val harness = ScheduleTestHarness()
        val root = harness.addRoot(4)
        val child = harness.addChild(5, root)
        val archived = harness.addRoot(6, lifecycle = SessionLifecycle.Archived(harness.now))
        val timer = ScheduleTriggerSpec.DelaySeconds(60)

        assertGlobalRejection(BusinessErrorCode.AGENT_NOT_FOUND) {
            harness.service.create(AgentId(404), timer, "label", "body")
        }
        val childCreateError = assertGlobalRejection(BusinessErrorCode.INVALID_SCHEDULE) {
            harness.service.create(child, timer, "label", "body")
        }
        assertIs<NonRootScheduleTargetException>((childCreateError.cause as GlobalOperationRejected).cause)

        val childListError = assertGlobalRejection(BusinessErrorCode.INVALID_SCHEDULE) {
            harness.service.list(child)
        }
        assertIs<NonRootScheduleTargetException>((childListError.cause as GlobalOperationRejected).cause)

        val archivedError = assertGlobalRejection(BusinessErrorCode.INVALID_SCHEDULE) {
            harness.service.create(archived, timer, "label", "body")
        }
        assertTrue("Unarchive" in archivedError.message.orEmpty())

        assertGlobalRejection(BusinessErrorCode.INVALID_SCHEDULE) {
            harness.service.create(root, timer, "   ", "body")
        }
        assertGlobalRejection(BusinessErrorCode.INVALID_SCHEDULE) {
            harness.service.create(root, timer, "label", "\n\t")
        }
        assertGlobalRejection(BusinessErrorCode.INVALID_SCHEDULE) {
            harness.service.create(root, ScheduleTriggerSpec.Cron("0 9 * * *"), "label", "body")
        }
        assertGlobalRejection(BusinessErrorCode.INVALID_SCHEDULE) {
            harness.service.create(root, ScheduleTriggerSpec.Cron("CRON_TZ=Invalid/Zone 0 9 * * *"), "label", "body")
        }
        assertGlobalRejection(BusinessErrorCode.SCHEDULE_NOT_FOUND) {
            harness.service.update(999L, enabled = false)
        }
        assertNull(harness.service.updateOrNull(999L, enabled = false))
        assertEquals(0, harness.catalogRefresh.publishCount)
        assertEquals(0, harness.committedChanges)
        assertTrue(harness.service.list(AgentId(404)).isEmpty())

        val created = harness.service.create(root, timer, "label", "body")
        val jobBefore = harness.jobs[created.scheduleId]
        val refreshesBefore = harness.catalogRefresh.publishCount

        assertGlobalRejection(BusinessErrorCode.INVALID_SCHEDULE) {
            harness.service.update(created.scheduleId)
        }
        assertGlobalRejection(BusinessErrorCode.INVALID_SCHEDULE) {
            harness.service.update(created.scheduleId, description = " ")
        }
        assertGlobalRejection(BusinessErrorCode.INVALID_SCHEDULE) {
            harness.service.update(created.scheduleId, message = "\n")
        }
        assertGlobalRejection(BusinessErrorCode.INVALID_SCHEDULE) {
            harness.service.update(created.scheduleId, ScheduleTriggerSpec.Cron("CRON_TZ=Invalid/Zone 0 9 * * *"))
        }
        assertEquals(created, harness.service.get(created.scheduleId))
        assertEquals(jobBefore, harness.jobs[created.scheduleId])
        assertEquals(refreshesBefore, harness.catalogRefresh.publishCount)
    }
}
