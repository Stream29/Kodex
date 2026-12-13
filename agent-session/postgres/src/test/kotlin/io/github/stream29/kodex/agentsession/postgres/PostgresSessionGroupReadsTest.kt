package io.github.stream29.kodex.agentsession.postgres

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentsession.test.TestDaemonId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.agentstorage.postgres.SessionsTable
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant

val postgresSessionGroupReadsTest by testSuite {
    test("group pages use explicit DESC NULLS LAST ordering, independent Session numbers, exact hidden count, and composite (environmentId, cwd) isolation") {
        withIsolatedSessionPostgres { db ->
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
                    this[AgentsTable.completionStatus] = "success".takeIf { archived.getValue(seed.rootId) }
                    this[AgentsTable.providerConfig] = AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("test"))
                }
                SessionsTable.batchInsert(catalogSeed, shouldReturnGeneratedValues = false) { seed ->
                    this[SessionsTable.rootAgentId] = seed.rootId
                    this[SessionsTable.cwdEnvironment] = seed.env
                    this[SessionsTable.name] = seed.name
                    this[SessionsTable.cwdPath] = seed.cwd
                    this[SessionsTable.createdAt] = null
                    this[SessionsTable.updatedAt] = seed.updatedAt
                }
            }

            db.transaction {
                val heads = readSessionGroupHeads(setOf(io.github.stream29.kodex.agentstorage.cleanmodels.AgentId(12)))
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
                AgentsTable.update({ AgentsTable.agentId eq 15 }) { it[completionStatus] = "success" }
                assertEquals(false, readSessionGroupHeads(emptySet()).single { it.cwd.path == "~" }.hasUnarchived)
                AgentsTable.update({ AgentsTable.agentId eq 15 }) { it[completionStatus] = null }

                val limited = readSessionGroupPage(AgentCwd(TestDaemonId, "/a"), false, 2)
                assertEquals(listOf(11, 10), limited.entries.map { it.rootAgentId.value })
                assertEquals(1, limited.hiddenCount)

                // Identical paths on different daemons belong to separate pages.
                val otherPage = readSessionGroupPage(AgentCwd("env-b", "/a"), true, null)
                assertEquals(listOf(16), otherPage.entries.map { it.rootAgentId.value })
                assertEquals(0, otherPage.hiddenCount)

                // NULL updated_at (13) MUST sort LAST (NULLS LAST), never first!
                val all = readSessionGroupPage(AgentCwd(TestDaemonId, "/a"), true, null)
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
