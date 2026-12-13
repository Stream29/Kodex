package io.github.stream29.kodex.app.sessioncatalog.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertNotNull
import kotlin.time.Instant

val sessionCatalogContractTest by testSuite {
    val json = Json { encodeDefaults = true }
    val serializer = SessionCatalogEntry.serializer()
    val cwd = AgentCwd("fixture", "/work")
    val provider = AgentProviderConfig.Acp("fixture-acp")

    test("hidden G84 partitions do not change the group's running state or sort timestamp") {
        val dates = (1..4).map { Instant.parse("2026-01-0${it}T00:00:00Z") }
        val mixed = UnifiedSessionGroupSummary(
            "env", "/mixed", dates[3], true, true, true, true, true,
            partitions = listOf(
                UnifiedSessionGroupPartition(false, false, false, dates[0]),
                UnifiedSessionGroupPartition(true, false, true, dates[1]),
                UnifiedSessionGroupPartition(false, true, false, dates[2]),
                UnifiedSessionGroupPartition(true, true, true, dates[3]),
            ),
        )
        val second = mixed.copy(cwd = "/other", partitions = listOf(
            UnifiedSessionGroupPartition(false, false, false, dates[1]),
        ))
        for ((index, filters) in listOf(false to false, true to false, false to true, true to true).withIndex()) {
            val visible = assertNotNull(SessionGroupsState(
                groups = listOf(mixed, second), showArchived = filters.first, showScheduled = filters.second,
            ).visibleGroups)
            val group = visible.single { it.key == mixed.key }
            assertEquals(dates[index], group.latestUpdatedAt)
            assertEquals(filters.first, group.hasRunning)
            assertEquals(if (index == 0) second.key else mixed.key, visible.first().key)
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
        val entry = SessionCatalogEntry(
            rootAgentId = AgentId(103), cwd = cwd, providerConfig = provider,
            name = "Thread",
            createdAt = Instant.parse("2026-01-01T00:00:00.123456789Z"),
            updatedAt = Instant.parse("2026-01-02T03:04:05.987654321Z"),
            archived = true,
            running = true,
            isActive = true,
        )
        val encoded = json.encodeToJsonElement(serializer, entry)

        assertEquals(
            setOf("rootAgentId", "name", "createdAt", "updatedAt", "completionStatus", "running", "isActive", "cwd", "providerConfig"),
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
        val decoded = json.decodeFromString(serializer, """{"rootAgentId":103,"cwd":{"environmentId":"fixture","path":"/work"},"providerConfig":{"type":"acp","clientConfigId":"fixture-acp"}}""")
        assertEquals(AgentId(103), decoded.rootAgentId)
        assertEquals(false, decoded.isActive)
        assertEquals(false, decoded.running)
    }

    test("catalogPreservesUnloadedIdleAndRunningSnapshotsRegardlessOfArchive") {
        for (archived in listOf(false, true)) {
            for ((active, running) in listOf(false to false, true to false, true to true)) {
                val entry = SessionCatalogEntry(
                    rootAgentId = AgentId(103), cwd = cwd, providerConfig = provider,
                    archived = archived,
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
        for (runner in SessionRunnerKind.entries) {
            for (hasPendingAsk in listOf(false, true)) {
                for (archived in listOf(false, true)) {
                    for (offline in listOf(false, true)) {
                        val idleWithTime = SessionCatalogRow(
                            rootAgentId = AgentId(10),
                            name = "Work",
                            cwd = "/repo",
                            environmentId = "macbook",
                            archived = archived,
                            hasSchedule = false,
                            running = false,
                            hasPendingAsk = hasPendingAsk,
                            offline = offline,
                            updatedAt = updatedAt,
                            createdAt = createdAt,
                            runnerKind = runner,
                        )
                        assertEquals(updatedAt, idleWithTime.visibleUpdatedAt)
                        assertEquals(updatedAt, idleWithTime.updatedAt)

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
    }
}
