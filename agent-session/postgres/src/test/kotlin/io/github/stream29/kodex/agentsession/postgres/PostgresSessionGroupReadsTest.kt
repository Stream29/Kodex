package io.github.stream29.kodex.agentsession.postgres

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentsession.test.TestDaemonId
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
                AgentsTable.batchInsert(agentsSeed, shouldReturnGeneratedValues = false) { (id, _) ->
                    this[AgentsTable.agentId] = id
                    this[AgentsTable.rootAgentId] = id
                }

                data class CatalogSeed(
                    val rootId: Int,
                    val env: String,
                    val name: String,
                    val cwd: String?,
                    val updatedAt: Instant?,
                )
                val catalogSeed = listOf(
                    CatalogSeed(10, TestDaemonId, "whole", "/a", Instant.parse("2026-11-21T01:00:00.000000Z")),
                    CatalogSeed(11, TestDaemonId, "millisecond", "/a", Instant.parse("2026-11-21T01:00:00.001000Z")),
                    CatalogSeed(12, TestDaemonId, "archived-tie", "/a", Instant.parse("2026-11-21T01:00:00.001000Z")),
                    CatalogSeed(13, TestDaemonId, "unknown", "/a", null),
                    CatalogSeed(14, TestDaemonId, "archived-group", "/archived", Instant.parse("2026-11-21T01:00:00.002000Z")),
                    CatalogSeed(15, TestDaemonId, "unset", null, Instant.parse("2026-11-21T01:00:00.003000Z")),
                    CatalogSeed(16, "env-b", "other-a", "/a", Instant.parse("2026-11-21T01:00:00.004000Z")),
                )
                val archived = agentsSeed.toMap()
                SessionsTable.batchInsert(catalogSeed, shouldReturnGeneratedValues = false) { seed ->
                    this[SessionsTable.kind] = SessionsTable.BuiltInKind
                    this[SessionsTable.rootAgentId] = seed.rootId
                    this[SessionsTable.environmentId] = seed.env
                    this[SessionsTable.name] = seed.name
                    this[SessionsTable.cwd] = seed.cwd
                    this[SessionsTable.archived] = archived.getValue(seed.rootId)
                    this[SessionsTable.createdAt] = null
                    this[SessionsTable.updatedAt] = seed.updatedAt
                }
            }

            db.transaction {
                assertEquals(
                    listOf(
                        "env-b" to "/a",
                        TestDaemonId to "/archived",
                        TestDaemonId to "/a",
                        TestDaemonId to null,
                    ),
                    readSessionGroupHeads().map { it.environmentId to it.cwd },
                )
                assertEquals(
                    mapOf(
                        ("env-b" to "/a") to true,
                        (TestDaemonId to "/archived") to false,
                        (TestDaemonId to "/a") to true,
                        (TestDaemonId to null) to true,
                    ),
                    readSessionGroupHeads().associate { (it.environmentId to it.cwd) to it.hasUnarchived },
                )
                SessionsTable.update({ SessionsTable.rootAgentId eq 15 }) { it[archived] = true }
                assertEquals(false, readSessionGroupHeads().single { it.cwd == null }.hasUnarchived)
                SessionsTable.update({ SessionsTable.rootAgentId eq 15 }) { it[archived] = false }

                val limited = readSessionGroupPage("/a", false, 2, environmentId = TestDaemonId)
                assertEquals(listOf(11, 10), limited.entries.map { it.rootAgentId.value })
                assertEquals(1, limited.hiddenCount)

                // Identical paths on different daemons belong to separate pages.
                val otherPage = readSessionGroupPage("/a", true, null, environmentId = "env-b")
                assertEquals(listOf(16), otherPage.entries.map { it.rootAgentId.value })
                assertEquals(0, otherPage.hiddenCount)

                // NULL updated_at (13) MUST sort LAST (NULLS LAST), never first!
                val all = readSessionGroupPage("/a", true, null, environmentId = TestDaemonId)
                assertEquals(listOf(12, 11, 10, 13), all.entries.map { it.rootAgentId.value })
                assertEquals(0, all.hiddenCount)

                assertTrue(readSessionGroupPage("/archived", false, 5, TestDaemonId).entries.isEmpty())
                assertEquals(listOf(15), readSessionGroupPage(null, false, 5, TestDaemonId).entries.map { it.rootAgentId.value })
                assertTrue(readSessionGroupPage("/missing", true, 5, TestDaemonId).entries.isEmpty())
                assertEquals(0, readSessionGroupPage("/missing", true, 0, TestDaemonId).hiddenCount)
                assertTrue(readSessionGroupPage("/archived", true, 5, environmentId = "env-b").entries.isEmpty())
            }
        }
    }
}
