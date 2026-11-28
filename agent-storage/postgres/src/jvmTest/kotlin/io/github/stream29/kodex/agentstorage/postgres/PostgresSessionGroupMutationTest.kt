package io.github.stream29.kodex.agentstorage.postgres

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

val postgresSessionGroupMutationTest by testSuite {
    test("touches old and new cwd once, removes a deleted last member, and retains archived members") {
        withIsolatedPostgresDatabase { db ->
            assertNull(db.withConnection { it.sessionCatalogGroup(AgentId(10)) })
            assertEquals(mapOf<String?, Boolean>(null to true), db.changeRootGroup(AgentId(10)) { tx ->
                tx.execute("INSERT INTO agents (agent_id, root_agent_id) VALUES (10, 10)")
                tx.execute("INSERT INTO session_catalog_view (root_agent_id) VALUES (10)")
            })
            assertEquals(SessionCatalogGroup(null), db.withConnection { it.sessionCatalogGroup(AgentId(10)) })
            assertEquals(listOf(listOf("", null, 1L)), db.groups())

            assertEquals(mapOf(null to false, "/a" to true), db.changeRootGroup(AgentId(10)) { tx ->
                tx.execute("UPDATE session_catalog_view SET cwd = '/a' WHERE root_agent_id = 10")
            })
            db.changeRootGroup(AgentId(11)) { tx ->
                tx.execute("INSERT INTO agents (agent_id, root_agent_id) VALUES (11, 11)")
                tx.execute("INSERT INTO session_catalog_view (root_agent_id, cwd) VALUES (11, '/a')")
            }
            db.changeRootGroup(AgentId(11)) { tx ->
                tx.execute("UPDATE agents SET completed = TRUE WHERE agent_id = 11")
            }
            assertEquals(mapOf<String?, Boolean>("/a" to true, "/b" to true), db.changeRootGroup(AgentId(10)) { tx ->
                tx.execute("UPDATE session_catalog_view SET cwd = '/b' WHERE root_agent_id = 10")
            })
            assertEquals(listOf(listOf("/a", "/a", 4L), listOf("/b", "/b", 1L)), db.groups())

            assertEquals(mapOf<String?, Boolean>("/a" to false), db.changeRootGroup(AgentId(11)) { tx ->
                tx.execute("DELETE FROM agents WHERE agent_id = 11")
            })
            assertEquals(listOf(listOf("/b", "/b", 1L)), db.groups())
        }
    }

    test("failed root and group writes roll back together; absent root is not the null group") {
        withIsolatedPostgresDatabase { db ->
            db.changeRootGroup(AgentId(10)) { tx ->
                tx.execute("INSERT INTO agents (agent_id, root_agent_id) VALUES (10, 10)")
                tx.execute("INSERT INTO session_catalog_view (root_agent_id, cwd) VALUES (10, '/a')")
            }
            assertFailsWith<IllegalStateException> {
                db.transaction { tx ->
                    val before = tx.sessionCatalogGroup(AgentId(10))
                    tx.execute("UPDATE session_catalog_view SET cwd = '/b' WHERE root_agent_id = 10")
                    tx.recordSessionGroupMutation(before, tx.sessionCatalogGroup(AgentId(10)))
                    error("Rollback")
                }
            }
            assertEquals(listOf(listOf("/a", "/a", 1L)), db.groups())
            assertEquals(SessionCatalogGroup("/a"), db.withConnection { it.sessionCatalogGroup(AgentId(10)) })
            assertEquals(emptyMap(), db.changeRootGroup(AgentId(432)) {})
        }
    }
}

private fun PostgresDatabase.changeRootGroup(
    agentId: AgentId,
    write: (PostgresSqlSession) -> Unit,
): Map<String?, Boolean> = transaction { tx ->
    val before = tx.sessionCatalogGroup(agentId)
    write(tx)
    tx.recordSessionGroupMutation(before, tx.sessionCatalogGroup(agentId))
}

private fun PostgresDatabase.groups(): List<List<Any?>> = withConnection { conn ->
    conn.query("SELECT cwd_key, cwd, group_nonce FROM session_groups ORDER BY cwd_key")
}
