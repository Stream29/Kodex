package io.github.stream29.kodex.agentsession.postgres

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentsession.test.TestDaemonId
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ExecutionFrontierKind
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycleKind
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.agentstorage.postgres.SchedulesTable
import io.github.stream29.kodex.agentstorage.postgres.SessionsTable
import io.github.stream29.kodex.openai.OpenAiModelId
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Instant

val postgresSessionGroupReadsTest by testSuite {
    test("group pages use explicit DESC NULLS LAST ordering, independent Session numbers, exact hidden count, 3-partition heads, and composite (environmentId, cwd) isolation") {
        withIsolatedSessionPostgres { db ->
            val archivedStamp = Instant.parse("2026-11-21T02:00:00Z")
            db.transaction {
                val agentsSeed = listOf(
                    10 to false,
                    11 to false,
                    12 to true,
                    13 to false,
                    14 to true,
                    15 to false,
                    16 to false,
                )
                data class CatalogSeed(
                    val rootId: Int,
                    val env: String,
                    val name: String,
                    val cwd: String,
                    val updatedAt: Instant?,
                )
                val catalogSeed = listOf(
                    CatalogSeed(10, TestDaemonId, "whole", "/a", Instant.parse("2026-11-21T01:00:00.000000Z")),
                    CatalogSeed(11, TestDaemonId, "millisecond", "/a", Instant.parse("2026-11-21T01:00:00.001000Z")),
                    CatalogSeed(12, TestDaemonId, "archived-tie", "/a", Instant.parse("2026-11-21T01:00:00.001000Z")),
                    CatalogSeed(13, TestDaemonId, "unknown", "/a", null),
                    CatalogSeed(14, TestDaemonId, "archived-group", "/archived", Instant.parse("2026-11-21T01:00:00.002000Z")),
                    CatalogSeed(15, TestDaemonId, "home", "~", Instant.parse("2026-11-21T01:00:00.003000Z")),
                    CatalogSeed(16, "env-b", "other-a", "/a", Instant.parse("2026-11-21T01:00:00.004000Z")),
                )
                val archived = agentsSeed.toMap()
                AgentsTable.batchInsert(catalogSeed, shouldReturnGeneratedValues = false) { seed ->
                    this[AgentsTable.agentId] = seed.rootId
                    this[AgentsTable.rootAgentId] = seed.rootId
                    this[AgentsTable.cwdEnvironment] = seed.env
                    this[AgentsTable.cwdPath] = seed.cwd
                    this[AgentsTable.providerConfig] = AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("test"))
                }
                SessionsTable.batchInsert(catalogSeed, shouldReturnGeneratedValues = false) { seed ->
                    this[SessionsTable.rootAgentId] = seed.rootId
                    this[SessionsTable.cwdEnvironment] = seed.env
                    this[SessionsTable.name] = seed.name
                    this[SessionsTable.cwdPath] = seed.cwd
                    this[SessionsTable.archivedAt] = archivedStamp.takeIf { archived.getValue(seed.rootId) }
                    this[SessionsTable.createdAt] = null
                    this[SessionsTable.updatedAt] = seed.updatedAt
                }
            }

            db.transaction {
                val heads = readSessionGroupHeads(setOf(AgentId(12)))
                assertEquals(
                    listOf(
                        AgentCwd("env-b", "/a"),
                        AgentCwd(TestDaemonId, "~"),
                        AgentCwd(TestDaemonId, "/archived"),
                        AgentCwd(TestDaemonId, "/a"),
                    ),
                    heads.map { it.cwd },
                )
                assertEquals(
                    mapOf(
                        AgentCwd("env-b", "/a") to true,
                        AgentCwd(TestDaemonId, "/archived") to false,
                        AgentCwd(TestDaemonId, "/a") to true,
                        AgentCwd(TestDaemonId, "~") to true,
                    ),
                    heads.associate { it.cwd to it.hasUnarchived },
                )
                assertEquals(listOf(AgentCwd(TestDaemonId, "/a")), heads.filter { it.hasRunning }.map { it.cwd })

                // Group /a has both Active and Archived partitions; running 12 is only in Archived partition.
                val groupA = heads.single { it.cwd == AgentCwd(TestDaemonId, "/a") }
                assertEquals(setOf(SessionLifecycleKind.Active, SessionLifecycleKind.Archived), groupA.partitions.keys)
                assertFalse(groupA.partitions.getValue(SessionLifecycleKind.Active).hasRunning)
                assertTrue(groupA.partitions.getValue(SessionLifecycleKind.Archived).hasRunning)

                // Archiving session 15 flips hasUnarchived to false; completing a child does NOT.
                AgentsTable.insert {
                    it[agentId] = 150
                    it[rootAgentId] = 15
                    it[parentAgentId] = 15
                    it[completionStatus] = "success"
                    it[cwdEnvironment] = TestDaemonId
                    it[cwdPath] = "~"
                    it[providerConfig] = AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("test"))
                }
                assertTrue(readSessionGroupHeads(emptySet()).single { it.cwd.path == "~" }.hasUnarchived)
                SessionsTable.update({ SessionsTable.rootAgentId eq 15 }) { it[archivedAt] = archivedStamp }
                assertFalse(readSessionGroupHeads(emptySet()).single { it.cwd.path == "~" }.hasUnarchived)
                SessionsTable.update({ SessionsTable.rootAgentId eq 15 }) { it[archivedAt] = null }

                // Scheduled partition and frontier_kind = error are tracked independently per partition and in fingerprint.
                val cwdA = AgentCwd(TestDaemonId, "/a")
                val fpBase = readSessionGroupFingerprint(cwdA, emptySet())
                SchedulesTable.insert {
                    it[rootAgentId] = 10
                    it[triggerAt] = Instant.parse("2030-01-01T00:00:00Z")
                    it[description] = "scheduled root"
                    it[createdAt] = archivedStamp
                }
                val fpScheduled = readSessionGroupFingerprint(cwdA, emptySet())
                assertNotEquals(fpBase, fpScheduled)
                val headsWithSchedule = readSessionGroupHeads(emptySet()).single { it.cwd == cwdA }
                assertEquals(
                    setOf(SessionLifecycleKind.Active, SessionLifecycleKind.Scheduled, SessionLifecycleKind.Archived),
                    headsWithSchedule.partitions.keys,
                )
                AgentsTable.update({ AgentsTable.agentId eq 12 }) { it[frontierKind] = ExecutionFrontierKind.Error.wireName }
                val fpError = readSessionGroupFingerprint(cwdA, emptySet())
                assertNotEquals(fpScheduled, fpError)
                val headsWithError = readSessionGroupHeads(emptySet()).single { it.cwd == cwdA }
                assertFalse(headsWithError.partitions.getValue(SessionLifecycleKind.Active).hasError)
                assertTrue(headsWithError.partitions.getValue(SessionLifecycleKind.Archived).hasError)
                AgentsTable.update({ AgentsTable.agentId eq 10 }) { it[hasPendingAsk] = true }
                assertNotEquals(fpError, readSessionGroupFingerprint(cwdA, emptySet()))
                // Clean up schedule/flags before page assertions.
                SchedulesTable.deleteWhere { SchedulesTable.rootAgentId eq 10 }
                AgentsTable.update({ AgentsTable.agentId eq 12 }) { it[frontierKind] = ExecutionFrontierKind.Empty.wireName }
                AgentsTable.update({ AgentsTable.agentId eq 10 }) { it[hasPendingAsk] = false }

                val limited = readSessionGroupPage(cwdA, false, 2)
                assertEquals(listOf(11, 10), limited.entries.map { it.rootAgentId.value })
                assertEquals(1, limited.hiddenCount)

                val countOnly = readSessionGroupPage(cwdA, false, 0)
                assertTrue(countOnly.entries.isEmpty())
                assertEquals(3, countOnly.hiddenCount)

                // Identical paths on different daemons belong to separate pages.
                val otherPage = readSessionGroupPage(AgentCwd("env-b", "/a"), true, null)
                assertEquals(listOf(16), otherPage.entries.map { it.rootAgentId.value })
                assertEquals(0, otherPage.hiddenCount)

                // NULL updated_at (13) MUST sort LAST (NULLS LAST), never first!
                val all = readSessionGroupPage(cwdA, true, null)
                assertEquals(listOf(12, 11, 10, 13), all.entries.map { it.rootAgentId.value })
                assertEquals(0, all.hiddenCount)

                assertTrue(readSessionGroupPage(AgentCwd(TestDaemonId, "/archived"), false, 5).entries.isEmpty())
                assertEquals(listOf(15), readSessionGroupPage(AgentCwd(TestDaemonId, "~"), false, 5).entries.map { it.rootAgentId.value })
                assertTrue(readSessionGroupPage(AgentCwd(TestDaemonId, "/missing"), true, 5).entries.isEmpty())
                assertEquals(0, readSessionGroupPage(AgentCwd(TestDaemonId, "/missing"), true, 0).hiddenCount)
                assertTrue(readSessionGroupPage(AgentCwd("env-b", "/archived"), true, 5).entries.isEmpty())
            }
        }
    }
}
