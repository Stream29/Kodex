package io.github.stream29.kodex.agentsession.postgres

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.agentstorage.postgres.SessionCatalogViewTable
import io.github.stream29.kodex.agentstorage.postgres.SessionGroupsTable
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
                val groupsSeed = listOf(
                    Triple("local", "p:/a" to "/a", 3L),
                    Triple("env-remote", "p:/a" to "/a", 9L),
                    Triple("local", "p:/archived" to "/archived", 7L),
                    Triple("local", "null" to null, 1L),
                )
                SessionGroupsTable.batchInsert(groupsSeed, shouldReturnGeneratedValues = false) { (env, cwdPair, nonce) ->
                    this[SessionGroupsTable.environmentId] = env
                    this[SessionGroupsTable.cwdKey] = cwdPair.first
                    this[SessionGroupsTable.cwd] = cwdPair.second
                    this[SessionGroupsTable.groupNonce] = nonce
                }

                val agentsSeed = listOf(
                    10 to false,
                    11 to false,
                    12 to true,
                    13 to false,
                    14 to true,
                    15 to false,
                    16 to false,
                )
                AgentsTable.batchInsert(agentsSeed, shouldReturnGeneratedValues = false) { (id, completed) ->
                    this[AgentsTable.agentId] = id
                    this[AgentsTable.rootAgentId] = id
                    this[AgentsTable.completed] = completed
                }

                data class CatalogSeed(
                    val rootId: Int,
                    val env: String,
                    val name: String,
                    val cwd: String?,
                    val updatedAt: Instant?,
                )
                val catalogSeed = listOf(
                    CatalogSeed(10, "local", "whole", "/a", Instant.parse("2026-11-21T01:00:00.000000Z")),
                    CatalogSeed(11, "local", "millisecond", "/a", Instant.parse("2026-11-21T01:00:00.001000Z")),
                    CatalogSeed(12, "local", "archived-tie", "/a", Instant.parse("2026-11-21T01:00:00.001000Z")),
                    CatalogSeed(13, "local", "unknown", "/a", null),
                    CatalogSeed(14, "local", "archived-group", "/archived", Instant.parse("2026-11-21T01:00:00.002000Z")),
                    CatalogSeed(15, "local", "unset", null, Instant.parse("2026-11-21T01:00:00.003000Z")),
                    CatalogSeed(16, "env-remote", "remote-a", "/a", Instant.parse("2026-11-21T01:00:00.004000Z")),
                )
                SessionCatalogViewTable.batchInsert(catalogSeed, shouldReturnGeneratedValues = false) { seed ->
                    this[SessionCatalogViewTable.rootAgentId] = seed.rootId
                    this[SessionCatalogViewTable.environmentId] = seed.env
                    this[SessionCatalogViewTable.name] = seed.name
                    this[SessionCatalogViewTable.cwd] = seed.cwd
                    this[SessionCatalogViewTable.createdAt] = null
                    this[SessionCatalogViewTable.updatedAt] = seed.updatedAt
                }
            }

            db.transaction {
                assertEquals(
                    listOf(
                        "env-remote" to "/a",
                        "local" to "/archived",
                        "local" to "/a",
                        "local" to null,
                    ),
                    readSessionGroupHeads().map { it.environmentId to it.cwd },
                )
                assertEquals(
                    mapOf(
                        ("env-remote" to "/a") to true,
                        ("local" to "/archived") to false,
                        ("local" to "/a") to true,
                        ("local" to null) to true,
                    ),
                    readSessionGroupHeads().associate { (it.environmentId to it.cwd) to it.hasUnarchived },
                )
                AgentsTable.update({ AgentsTable.agentId eq 15 }) { it[completed] = true }
                assertEquals(false, readSessionGroupHeads().single { it.cwd == null }.hasUnarchived)
                AgentsTable.update({ AgentsTable.agentId eq 15 }) { it[completed] = false }

                val limited = readSessionGroupPage("/a", false, 2, environmentId = "local")
                assertEquals(3L, limited.nonce)
                assertEquals(listOf(11, 10), limited.entries.map { it.rootAgentId.value })
                assertEquals(1, limited.hiddenCount)

                // Remote /a page is completely isolated from local /a!
                val remotePage = readSessionGroupPage("/a", true, null, environmentId = "env-remote")
                assertEquals(9L, remotePage.nonce)
                assertEquals(listOf(16), remotePage.entries.map { it.rootAgentId.value })
                assertEquals(0, remotePage.hiddenCount)

                // NULL updated_at (13) MUST sort LAST (NULLS LAST), never first!
                val all = readSessionGroupPage("/a", true, null, environmentId = "local")
                assertEquals(listOf(12, 11, 10, 13), all.entries.map { it.rootAgentId.value })
                assertEquals(0, all.hiddenCount)

                assertTrue(readSessionGroupPage("/archived", false, 5).entries.isEmpty())
                assertEquals(listOf(15), readSessionGroupPage(null, false, 5).entries.map { it.rootAgentId.value })
                assertEquals(0L, readSessionGroupPage("/missing", true, 5).nonce)
                assertEquals(0L, readSessionGroupPage("/archived", true, 5, environmentId = "env-remote").nonce)
            }
        }
    }
}
