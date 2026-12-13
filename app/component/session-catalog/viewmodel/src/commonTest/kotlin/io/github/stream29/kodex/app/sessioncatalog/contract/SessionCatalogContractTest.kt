package io.github.stream29.kodex.app.sessioncatalog.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycleKind
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Instant

val sessionCatalogContractTest by testSuite {
    val json = Json { encodeDefaults = true }
    val serializer = SessionCatalogEntry.serializer()
    val cwd = AgentCwd("fixture", "/work")
    val provider = AgentProviderConfig.Acp("fixture-acp")

    test("hidden G84 partitions do not change the group's running, error, or sort timestamp") {
        val tActive = Instant.parse("2026-01-01T00:00:00Z")
        val tOther = Instant.parse("2026-01-02T00:00:00Z")
        val tScheduled = Instant.parse("2026-01-03T00:00:00Z")
        val tArchived = Instant.parse("2026-01-04T00:00:00Z")
        val mixed = UnifiedSessionGroupSummary(
            environmentId = "env",
            cwd = "/mixed",
            partitions = mapOf(
                SessionLifecycleKind.Active to UnifiedSessionGroupPartition(
                    hasRunning = false,
                    hasError = false,
                    latestUpdatedAt = tActive,
                ),
                SessionLifecycleKind.Scheduled to UnifiedSessionGroupPartition(
                    hasRunning = false,
                    hasError = true,
                    latestUpdatedAt = tScheduled,
                ),
                SessionLifecycleKind.Archived to UnifiedSessionGroupPartition(
                    hasRunning = true,
                    hasError = true,
                    latestUpdatedAt = tArchived,
                ),
            ),
        )
        val second = UnifiedSessionGroupSummary(
            environmentId = "env",
            cwd = "/other",
            partitions = mapOf(
                SessionLifecycleKind.Active to UnifiedSessionGroupPartition(
                    hasRunning = false,
                    hasError = false,
                    latestUpdatedAt = tOther,
                ),
            ),
        )
        val cases = listOf(
            Triple(false to false, tActive, false to false),
            Triple(false to true, tScheduled, false to true),
            Triple(true to false, tArchived, true to true),
            Triple(true to true, tArchived, true to true),
        )
        for ((filters, expectedTime, expectedFlags) in cases) {
            val visible = assertNotNull(SessionGroupsState(
                groups = listOf(mixed, second),
                showArchived = filters.first,
                showScheduled = filters.second,
            ).visibleGroups)
            val group = visible.single { it.key == mixed.key }
            assertEquals(expectedTime, group.latestUpdatedAt)
            assertEquals(expectedFlags.first, group.hasRunning)
            assertEquals(expectedFlags.second, group.hasError)
            assertEquals(if (filters == (false to false)) second.key else mixed.key, visible.first().key)
        }
    }

    test("entryKeepsPersistedIdentityAndValidatesDisplayName") {
        val entry = SessionCatalogEntry(
            rootAgentId = AgentId(103), cwd = cwd, providerConfig = provider,
            name = "Thread",
        )

        assertEquals(AgentId(103), entry.rootAgentId)
        assertEquals("Thread", entry.name)
        assertFailsWith<IllegalArgumentException> {
            entry.copy(rootAgentId = AgentId(-1))
        }
        assertFailsWith<IllegalArgumentException> {
            entry.copy(name = " ")
        }
    }

    test("catalogDatesRoundTripWithoutADuplicateActivityField") {
        val archivedAt = Instant.parse("2026-01-03T04:05:06Z")
        val entry = SessionCatalogEntry(
            rootAgentId = AgentId(103), cwd = cwd, providerConfig = provider,
            name = "Thread",
            createdAt = Instant.parse("2026-01-01T00:00:00.123456789Z"),
            updatedAt = Instant.parse("2026-01-02T03:04:05.987654321Z"),
            lifecycle = SessionLifecycle.Archived(archivedAt),
            hasError = true,
            running = true,
            isActive = true,
        )
        val encoded = json.encodeToJsonElement(serializer, entry)

        assertEquals(
            setOf(
                "rootAgentId", "name", "createdAt", "updatedAt",
                "lifecycle", "hasError", "running", "isActive", "cwd", "providerConfig",
            ),
            encoded.jsonObject.keys,
        )
        assertEquals(entry, json.decodeFromJsonElement(serializer, encoded))
    }

    test("catalogDatesAreIndependentlyNullableAndDefaultToAbsent") {
        val empty = SessionCatalogEntry(rootAgentId = AgentId(100), cwd = cwd, providerConfig = provider)
        assertNull(empty.createdAt)
        assertNull(empty.updatedAt)
        assertEquals(empty, json.decodeFromString(serializer, """{"rootAgentId":100,"cwd":{"environmentId":"fixture","path":"/work"},"providerConfig":{"type":"acp","clientConfigId":"fixture-acp"}}"""))
        val timestamp = Instant.parse("2026-01-02T03:04:05Z")
        for (created in listOf(null, timestamp)) {
            for (updated in listOf(null, timestamp)) {
                val entry = SessionCatalogEntry(rootAgentId = AgentId(101), cwd = cwd, providerConfig = provider, createdAt = created, updatedAt = updated)
                assertEquals(
                    entry,
                    json.decodeFromString(serializer, json.encodeToString(serializer, entry)),
                )
            }
        }
    }

    test("catalogActivityDefaultsToFalseWithoutInferringItFromMetadata") {
        val entry = SessionCatalogEntry(
            rootAgentId = AgentId(103), cwd = cwd, providerConfig = provider,
            name = "Persisted",
            updatedAt = Instant.parse("2026-01-02T03:04:05Z"),
        )
        assertEquals(false, entry.isActive)
        assertEquals(false, entry.running)
        assertEquals(false, entry.hasError)
        assertEquals(SessionLifecycle.Active, entry.lifecycle)
        val decoded = json.decodeFromString(serializer, """{"rootAgentId":103,"cwd":{"environmentId":"fixture","path":"/work"},"providerConfig":{"type":"acp","clientConfigId":"fixture-acp"}}""")
        assertEquals(AgentId(103), decoded.rootAgentId)
        assertEquals(false, decoded.isActive)
        assertEquals(false, decoded.running)
        assertEquals(false, decoded.hasError)
        assertEquals(SessionLifecycle.Active, decoded.lifecycle)
    }

    test("catalogPreservesUnloadedIdleAndRunningSnapshotsRegardlessOfLifecycle") {
        val lifecycles = listOf(
            SessionLifecycle.Active,
            SessionLifecycle.Scheduled,
            SessionLifecycle.Archived(Instant.parse("2026-01-03T00:00:00Z")),
        )
        for (lifecycle in lifecycles) {
            for ((active, running) in listOf(false to false, true to false, true to true)) {
                val entry = SessionCatalogEntry(
                    rootAgentId = AgentId(103), cwd = cwd, providerConfig = provider,
                    lifecycle = lifecycle,
                    running = running,
                    isActive = active,
                )
                assertEquals(
                    entry,
                    json.decodeFromString(serializer, json.encodeToString(serializer, entry)),
                )
            }
        }
    }

    test("catalogDateSnapshotsPreserveListOrderAndValues") {
        val entries = listOf(
            SessionCatalogEntry(
                rootAgentId = AgentId(108), cwd = cwd, providerConfig = provider,
                createdAt = Instant.parse("2026-01-02T00:00:00Z"),
                updatedAt = Instant.parse("2026-01-01T00:00:00Z"),
            ),
            SessionCatalogEntry(rootAgentId = AgentId(100), cwd = cwd, providerConfig = provider),
        )
        val listSerializer = ListSerializer(serializer)
        assertEquals(
            entries,
            json.decodeFromString(listSerializer, json.encodeToString(listSerializer, entries)),
        )
        assertEquals(emptyList(), json.decodeFromString(listSerializer, "[]"))
    }

    test("sessionCatalogRowVisibleUpdatedAtHidesTimeOnlyWhileRunningAndPreservesRawTimestamp") {
        val updatedAt = Instant.parse("2026-12-09T10:00:00Z")
        val createdAt = Instant.parse("2026-12-09T09:00:00Z")
        val lifecycles = listOf(
            SessionLifecycle.Active,
            SessionLifecycle.Scheduled,
            SessionLifecycle.Archived(updatedAt),
        )
        for (runner in SessionRunnerKind.entries) {
            for (hasPendingAsk in listOf(false, true)) {
                for (lifecycle in lifecycles) {
                    for (offline in listOf(false, true)) {
                        val idleWithTime = SessionCatalogRow(
                            rootAgentId = AgentId(10),
                            name = "Work",
                            cwd = "/repo",
                            environmentId = "macbook",
                            lifecycle = lifecycle,
                            running = false,
                            hasPendingAsk = hasPendingAsk,
                            hasError = false,
                            offline = offline,
                            updatedAt = updatedAt,
                            createdAt = createdAt,
                            runnerKind = runner,
                        )
                        assertEquals(updatedAt, idleWithTime.visibleUpdatedAt)
                        assertEquals(updatedAt, idleWithTime.updatedAt)
                        assertEquals(lifecycle.isArchived, idleWithTime.archived)
                        assertEquals(lifecycle.isScheduled, idleWithTime.hasSchedule)
                        assertNull(idleWithTime.completionStatus)

                        val runningWithTime = idleWithTime.copy(running = true)
                        assertNull(runningWithTime.visibleUpdatedAt)
                        assertEquals(updatedAt, runningWithTime.updatedAt)

                        val idleWithoutTime = idleWithTime.copy(updatedAt = null)
                        assertNull(idleWithoutTime.visibleUpdatedAt)

                        val runningWithoutTime = idleWithTime.copy(running = true, updatedAt = null)
                        assertNull(runningWithoutTime.visibleUpdatedAt)
                    }
                }
            }
        }
        val child = SessionCatalogRow(
            rootAgentId = AgentId(11),
            name = "Worker",
            cwd = "/repo",
            environmentId = "macbook",
            lifecycle = null,
            running = false,
            hasPendingAsk = false,
            awaitingEvent = true,
            hasError = true,
            offline = false,
            updatedAt = updatedAt,
            createdAt = createdAt,
            completionStatus = AgentCompletionOutcome.Success,
            isChild = true,
        )
        assertNull(child.lifecycle)
        assertFalse(child.archived)
        assertFalse(child.hasSchedule)
        assertTrue(child.awaitingEvent)
        assertTrue(child.hasError)
        assertEquals(AgentCompletionOutcome.Success, child.completionStatus)
        assertFailsWith<IllegalArgumentException> {
            child.copy(lifecycle = SessionLifecycle.Active)
        }
        assertFailsWith<IllegalArgumentException> {
            SessionCatalogRow(
                rootAgentId = AgentId(12),
                name = "Root",
                cwd = "/repo",
                environmentId = "macbook",
                lifecycle = SessionLifecycle.Active,
                running = false,
                hasPendingAsk = false,
                offline = false,
                updatedAt = updatedAt,
                createdAt = createdAt,
                completionStatus = AgentCompletionOutcome.Success,
                isChild = false,
            )
        }
    }
}
