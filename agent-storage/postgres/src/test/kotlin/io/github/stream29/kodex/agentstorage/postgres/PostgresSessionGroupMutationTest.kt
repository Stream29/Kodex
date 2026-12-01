package io.github.stream29.kodex.agentstorage.postgres

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

val postgresSessionGroupMutationTest by testSuite {
    test("touches old and new cwd once, removes a deleted last member, and retains archived members") {
        withIsolatedPostgresDatabase { db ->
            assertNull(db.transaction { sessionCatalogGroup(AgentId(10)) })
            assertEquals(
                mapOf(SessionCatalogGroup(null) to true),
                db.changeRootGroup(AgentId(10)) {
                    AgentsTable.insert {
                        it[agentId] = 10
                        it[rootAgentId] = 10
                    }
                    SessionCatalogViewTable.insert {
                        it[rootAgentId] = 10
                    }
                },
            )
            assertEquals(SessionCatalogGroup(null), db.transaction { sessionCatalogGroup(AgentId(10)) })
            assertEquals(listOf(listOf("local", "null", null, 1L)), db.groups())

            assertEquals(
                mapOf(SessionCatalogGroup(null) to false, SessionCatalogGroup("/a") to true),
                db.changeRootGroup(AgentId(10)) {
                    SessionCatalogViewTable.update({ SessionCatalogViewTable.rootAgentId eq 10 }) {
                        it[cwd] = "/a"
                    }
                },
            )
            db.changeRootGroup(AgentId(11)) {
                AgentsTable.insert {
                    it[agentId] = 11
                    it[rootAgentId] = 11
                }
                SessionCatalogViewTable.insert {
                    it[rootAgentId] = 11
                    it[cwd] = "/a"
                }
            }
            db.changeRootGroup(AgentId(11)) {
                AgentsTable.update({ AgentsTable.agentId eq 11 }) {
                    it[completed] = true
                }
            }
            assertEquals(
                mapOf(SessionCatalogGroup("/a") to true, SessionCatalogGroup("/b") to true),
                db.changeRootGroup(AgentId(10)) {
                    SessionCatalogViewTable.update({ SessionCatalogViewTable.rootAgentId eq 10 }) {
                        it[cwd] = "/b"
                    }
                },
            )
            assertEquals(
                listOf(
                    listOf("local", "p:/a", "/a", 4L),
                    listOf("local", "p:/b", "/b", 1L),
                ),
                db.groups(),
            )

            assertEquals(
                mapOf(SessionCatalogGroup("/a") to false),
                db.changeRootGroup(AgentId(11)) {
                    AgentsTable.deleteWhere { agentId eq 11 }
                },
            )
            assertEquals(listOf(listOf("local", "p:/b", "/b", 1L)), db.groups())
        }
    }

    test("identical cwd across distinct environments never merges nonces or orphan cleanup") {
        withIsolatedPostgresDatabase { db ->
            val groupA = SessionCatalogGroup("/workspace/repo", "env-a")
            val groupB = SessionCatalogGroup("/workspace/repo", "env-b")

            assertEquals(
                mapOf(groupA to true),
                db.changeRootGroup(AgentId(20)) {
                    AgentsTable.insert {
                        it[agentId] = 20
                        it[rootAgentId] = 20
                    }
                    SessionCatalogViewTable.insert {
                        it[rootAgentId] = 20
                        it[environmentId] = "env-a"
                        it[cwd] = "/workspace/repo"
                    }
                },
            )
            assertEquals(
                mapOf(groupB to true),
                db.changeRootGroup(AgentId(21)) {
                    AgentsTable.insert {
                        it[agentId] = 21
                        it[rootAgentId] = 21
                    }
                    SessionCatalogViewTable.insert {
                        it[rootAgentId] = 21
                        it[environmentId] = "env-b"
                        it[cwd] = "/workspace/repo"
                    }
                },
            )
            // Bump env-a nonce without touching env-b
            assertEquals(
                mapOf(groupA to true),
                db.changeRootGroup(AgentId(20)) {
                    SessionCatalogViewTable.update({ SessionCatalogViewTable.rootAgentId eq 20 }) {
                        it[name] = "renamed"
                    }
                },
            )
            assertEquals(
                listOf(
                    listOf("env-a", "p:/workspace/repo", "/workspace/repo", 2L),
                    listOf("env-b", "p:/workspace/repo", "/workspace/repo", 1L),
                ),
                db.groups(),
            )

            // Deleting the sole session in env-a removes only env-a's group row; env-b stays intact
            assertEquals(
                mapOf(groupA to false),
                db.changeRootGroup(AgentId(20)) {
                    AgentsTable.deleteWhere { agentId eq 20 }
                },
            )
            assertEquals(
                listOf(listOf("env-b", "p:/workspace/repo", "/workspace/repo", 1L)),
                db.groups(),
            )
        }
    }

    test("failed root and group writes roll back together; absent root is not the null group") {
        withIsolatedPostgresDatabase { db ->
            db.changeRootGroup(AgentId(10)) {
                AgentsTable.insert {
                    it[agentId] = 10
                    it[rootAgentId] = 10
                }
                SessionCatalogViewTable.insert {
                    it[rootAgentId] = 10
                    it[cwd] = "/a"
                }
            }
            assertFailsWith<IllegalStateException> {
                db.transaction {
                    val before = sessionCatalogGroup(AgentId(10))
                    SessionCatalogViewTable.update({ SessionCatalogViewTable.rootAgentId eq 10 }) {
                        it[cwd] = "/b"
                    }
                    recordSessionGroupMutation(before, sessionCatalogGroup(AgentId(10)))
                    error("Rollback")
                }
            }
            assertEquals(listOf(listOf("local", "p:/a", "/a", 1L)), db.groups())
            assertEquals(SessionCatalogGroup("/a"), db.transaction { sessionCatalogGroup(AgentId(10)) })
            assertEquals(emptyMap(), db.changeRootGroup(AgentId(432)) {})
        }
    }
}

private fun PostgresDatabase.changeRootGroup(
    agentId: AgentId,
    write: JdbcTransaction.() -> Unit,
): Map<SessionCatalogGroup, Boolean> = transaction {
    val before = sessionCatalogGroup(agentId)
    write()
    recordSessionGroupMutation(before, sessionCatalogGroup(agentId))
}

private fun PostgresDatabase.groups(): List<List<Any?>> = transaction {
    SessionGroupsTable
        .selectAll()
        .orderBy(
            SessionGroupsTable.environmentId to SortOrder.ASC,
            SessionGroupsTable.cwdKey to SortOrder.ASC,
        )
        .map { row ->
            listOf(
                row[SessionGroupsTable.environmentId],
                row[SessionGroupsTable.cwdKey],
                row[SessionGroupsTable.cwd],
                row[SessionGroupsTable.groupNonce],
            )
        }
}
