package io.github.stream29.kodex.app.sessioncatalog.contract

import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycleKind
import io.github.stream29.kodex.backend.http.BusinessJson
import kotlinx.serialization.SerializationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Instant

class UnifiedSessionCatalogGoldenTest {
    @Test
    fun groupSummaryUsesUniqueLifecyclePartitionsWithoutDuplicateGroupTotals() {
        val t1 = Instant.parse("2026-12-13T01:00:00Z")
        val t2 = Instant.parse("2026-12-13T02:00:00Z")
        val summary = UnifiedSessionGroupSummary(
            environmentId = "env-1",
            cwd = "/repo",
            partitions = mapOf(
                SessionLifecycleKind.Active to UnifiedSessionGroupPartition(
                    hasRunning = false,
                    hasError = false,
                    latestUpdatedAt = t1,
                    hasAwaitingEvent = false,
                ),
                SessionLifecycleKind.Archived to UnifiedSessionGroupPartition(
                    hasRunning = true,
                    hasError = true,
                    latestUpdatedAt = t2,
                    hasAwaitingEvent = true,
                ),
            ),
        )
        val wire =
            """{"environmentId":"env-1","cwd":"/repo","partitions":{"active":{"hasRunning":false,"hasError":false,"latestUpdatedAt":"$t1","hasAwaitingEvent":false},"archived":{"hasRunning":true,"hasError":true,"latestUpdatedAt":"$t2","hasAwaitingEvent":true}}}"""
        val serializer = UnifiedSessionGroupSummary.serializer()
        assertEquals(wire, BusinessJson.encode(serializer, summary))
        assertEquals(summary, BusinessJson.decode(serializer, wire))
        val legacyWireWithoutAwaiting =
            """{"environmentId":"env-1","cwd":"/repo","partitions":{"active":{"hasRunning":false,"hasError":false,"latestUpdatedAt":"$t1"}}}"""
        assertEquals(
            UnifiedSessionGroupSummary(
                environmentId = "env-1",
                cwd = "/repo",
                partitions = mapOf(
                    SessionLifecycleKind.Active to UnifiedSessionGroupPartition(
                        hasRunning = false,
                        hasError = false,
                        latestUpdatedAt = t1,
                        hasAwaitingEvent = false,
                    ),
                ),
            ),
            BusinessJson.decode(serializer, legacyWireWithoutAwaiting),
        )
        assertEquals(setOf(SessionLifecycleKind.Active), summary.visiblePartitions(includeScheduled = false, includeArchived = false).keys)
        assertEquals(
            setOf(SessionLifecycleKind.Active, SessionLifecycleKind.Archived),
            summary.visiblePartitions(includeScheduled = false, includeArchived = true).keys,
        )

        assertFailsWith<IllegalArgumentException> {
            UnifiedSessionGroupSummary("env-1", "/repo", emptyMap())
        }
        assertFailsWith<SerializationException> {
            BusinessJson.decode(serializer, """{"environmentId":"env-1","cwd":"/repo","partitions":{}}""")
        }
        assertFailsWith<SerializationException> {
            BusinessJson.decode(
                serializer,
                """{"environmentId":"env-1","cwd":"/repo","partitions":{"active":{"hasRunning":false,"hasError":false,"latestUpdatedAt":null},"active":{"hasRunning":true,"hasError":false,"latestUpdatedAt":null}}}""",
            )
        }
    }

    @Test
    fun unifiedEntryComputesDeterministicTaskStatusAndRejectsLegacyFields() {
        val archivedAt = Instant.parse("2026-12-13T03:00:00Z")
        val entry = UnifiedSessionEntry(
            rootAgentId = AgentId(7),
            runnerKind = SessionRunnerKind.Acp,
            name = "Session 7",
            cwd = "/repo",
            environmentId = "env-1",
            lifecycle = SessionLifecycle.Archived(archivedAt),
            running = false,
            hasPendingAsk = true,
            awaitingEvent = false,
            hasError = true,
            environmentOnline = true,
            createdAt = archivedAt,
            updatedAt = archivedAt,
            clientConfigId = "acp-1",
        )
        assertEquals(
            listOf(
                TaskSessionStatus.AwaitingReply,
                TaskSessionStatus.Running,
                TaskSessionStatus.Error,
                TaskSessionStatus.Idle,
            ),
            TaskSessionStatus.entries,
        )
        assertEquals(TaskSessionStatus.AwaitingReply, entry.taskStatus)
        assertEquals(TaskSessionStatus.AwaitingReply, entry.copy(hasPendingAsk = true, awaitingEvent = true).taskStatus)
        assertEquals(TaskSessionStatus.Running, entry.copy(hasPendingAsk = false, running = true).taskStatus)
        assertEquals(TaskSessionStatus.Running, entry.copy(hasPendingAsk = false, awaitingEvent = true).taskStatus)
        assertEquals(TaskSessionStatus.Error, entry.copy(hasPendingAsk = false).taskStatus)
        assertEquals(TaskSessionStatus.Idle, entry.copy(hasPendingAsk = false, hasError = false).taskStatus)

        val projected = CatalogReadQuery.GroupsOnly.project(
            listOf(entry.copy(hasPendingAsk = false, running = false, awaitingEvent = true, hasError = false)),
        ) as CatalogReadResult.GroupsOnly
        val projectedPartition = projected.groups.single().partitions.getValue(SessionLifecycleKind.Archived)
        assertEquals(false, projectedPartition.hasRunning)
        assertEquals(true, projectedPartition.hasAwaitingEvent)

        val baseSummary = AgentSummary(AgentId(7), updatedAt = Known(archivedAt))
        assertEquals(true, baseSummary.copy(running = true, awaitingEvent = null).displayRunning)
        assertEquals(true, baseSummary.copy(running = null, awaitingEvent = true).displayRunning)
        assertEquals(true, baseSummary.copy(running = false, awaitingEvent = true).displayRunning)
        assertEquals(false, baseSummary.copy(running = false, awaitingEvent = false).displayRunning)
        assertEquals(null, baseSummary.copy(running = false, awaitingEvent = null).displayRunning)
        assertEquals(null, baseSummary.copy(running = null, awaitingEvent = false).displayRunning)
        assertEquals(null, baseSummary.displayRunning)

        assertEquals(TaskSessionStatus.AwaitingReply, baseSummary.copy(hasPendingAsk = true).taskStatus())
        assertEquals(null, baseSummary.copy(running = true).taskStatus())
        assertEquals(TaskSessionStatus.Running, baseSummary.copy(hasPendingAsk = false, running = true).taskStatus())
        assertEquals(TaskSessionStatus.Running, baseSummary.copy(hasPendingAsk = false, awaitingEvent = true).taskStatus())
        assertEquals(null, baseSummary.copy(hasPendingAsk = false, running = false, awaitingEvent = null, hasError = true).taskStatus())
        assertEquals(TaskSessionStatus.Error, baseSummary.copy(hasPendingAsk = false, running = false, awaitingEvent = false, hasError = true).taskStatus())
        assertEquals(TaskSessionStatus.Idle, baseSummary.copy(hasPendingAsk = false, running = false, awaitingEvent = false, hasError = false).taskStatus())
        assertEquals(null, baseSummary.copy(hasPendingAsk = false, running = false, awaitingEvent = false, hasError = null).taskStatus())

        assertEquals(archivedAt, baseSummary.copy(running = false, awaitingEvent = false).visibleUpdatedAt())
        assertEquals(null, baseSummary.copy(running = false, awaitingEvent = true).visibleUpdatedAt())
        assertEquals(null, baseSummary.copy(running = false, awaitingEvent = null).visibleUpdatedAt())
        assertEquals(
            listOf("Awaiting reply", "Running", "Awaiting event"),
            baseSummary.copy(hasPendingAsk = true, running = false, awaitingEvent = true).statusTokens(),
        )

        val serializer = UnifiedSessionEntry.serializer()
        val encoded = BusinessJson.encode(serializer, entry)
        assertEquals(entry, BusinessJson.decode(serializer, encoded))
        for (legacyField in listOf(
            """"taskStatus":"Idle"""",
            """"hasSchedule":false""",
            """"completionStatus":"success"""",
            """"archived":true""",
        )) {
            assertFailsWith<SerializationException>(legacyField) {
                BusinessJson.decode(serializer, encoded.dropLast(1) + ",$legacyField}")
            }
        }
    }

    @Test
    fun catalogEntryAndManagedScheduleEntryCarryIndependentLifecycleAndErrorFacts() {
        val t = Instant.parse("2026-12-13T04:00:00Z")
        val catalogEntry = SessionCatalogEntry(
            rootAgentId = AgentId(9),
            cwd = AgentCwd("env-1", "/repo"),
            providerConfig = AgentProviderConfig.Acp("acp-1"),
            name = "Scheduled root",
            createdAt = t,
            updatedAt = t,
            lifecycle = SessionLifecycle.Scheduled,
            hasError = true,
            running = false,
            isActive = true,
        )
        val catalogSerializer = SessionCatalogEntry.serializer()
        val catalogWire = BusinessJson.encode(catalogSerializer, catalogEntry)
        assertEquals(catalogEntry, BusinessJson.decode(catalogSerializer, catalogWire))
        for (legacyField in listOf(""""completionStatus":"failure"""", """"archived":false""")) {
            assertFailsWith<SerializationException>(legacyField) {
                BusinessJson.decode(catalogSerializer, catalogWire.dropLast(1) + ",$legacyField}")
            }
        }

        val schedule = ManagedScheduleEntry(
            record = ScheduleRecord(
                1L, AgentId(9), cron = "CRON_TZ=Asia/Shanghai 0 9 * * 1-5",
                description = "check", message = "Read mail", enabled = false, createdAt = t,
            ),
            sessionAwaitingEvent = true,
            sessionHasError = true,
        )
        val scheduleSerializer = ManagedScheduleEntry.serializer()
        val scheduleWire = BusinessJson.encode(scheduleSerializer, schedule)
        val recordWire = """{"schedule_id":"1","agent_id":9,"trigger_at":null,"cron":"CRON_TZ=Asia/Shanghai 0 9 * * 1-5","description":"check","message":"Read mail","enabled":false,"created_at":"$t"}"""
        assertEquals(recordWire, BusinessJson.encode(ScheduleRecord.serializer(), schedule.record))
        assertEquals(schedule, BusinessJson.decode(scheduleSerializer, scheduleWire))
        for (legacyField in listOf(""""sessionArchived":true""", """"sessionCompletionStatus":"success"""")) {
            assertFailsWith<SerializationException>(legacyField) {
                BusinessJson.decode(scheduleSerializer, scheduleWire.dropLast(1) + ",$legacyField}")
            }
        }
    }
}
