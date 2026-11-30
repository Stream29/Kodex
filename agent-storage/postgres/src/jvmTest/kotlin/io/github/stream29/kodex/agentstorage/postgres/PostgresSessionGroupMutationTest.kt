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
            assertEquals(
                mapOf(SessionCatalogGroup(null) to true),
                db.changeRootGroup(AgentId(10)) { tx ->
                    tx.execute("INSERT INTO agents (agent_id, root_agent_id) VALUES (10, 10)")
                    tx.execute("INSERT INTO session_catalog_view (root_agent_id) VALUES (10)")
                },
            )
            assertEquals(SessionCatalogGroup(null), db.withConnection { it.sessionCatalogGroup(AgentId(10)) })
            assertEquals(listOf(listOf("local", "null", null, 1L)), db.groups())

            assertEquals(
                mapOf(SessionCatalogGroup(null) to false, SessionCatalogGroup("/a") to true),
                db.changeRootGroup(AgentId(10)) { tx ->
                    tx.execute("UPDATE session_catalog_view SET cwd = '/a' WHERE root_agent_id = 10")
                },
            )
            db.changeRootGroup(AgentId(11)) { tx ->
                tx.execute("INSERT INTO agents (agent_id, root_agent_id) VALUES (11, 11)")
                tx.execute("INSERT INTO session_catalog_view (root_agent_id, cwd) VALUES (11, '/a')")
            }
            db.changeRootGroup(AgentId(11)) { tx ->
                tx.execute("UPDATE agents SET completed = TRUE WHERE agent_id = 11")
            }
            assertEquals(
                mapOf(SessionCatalogGroup("/a") to true, SessionCatalogGroup("/b") to true),
                db.changeRootGroup(AgentId(10)) { tx ->
                    tx.execute("UPDATE session_catalog_view SET cwd = '/b' WHERE root_agent_id = 10")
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
                db.changeRootGroup(AgentId(11)) { tx ->
                    tx.execute("DELETE FROM agents WHERE agent_id = 11")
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
                db.changeRootGroup(AgentId(20)) { tx ->
                    tx.execute("INSERT INTO agents (agent_id, root_agent_id) VALUES (20, 20)")
                    tx.execute("INSERT INTO session_catalog_view (root_agent_id, environment_id, cwd) VALUES (20, 'env-a', '/workspace/repo')")
                },
            )
            assertEquals(
                mapOf(groupB to true),
                db.changeRootGroup(AgentId(21)) { tx ->
                    tx.execute("INSERT INTO agents (agent_id, root_agent_id) VALUES (21, 21)")
                    tx.execute("INSERT INTO session_catalog_view (root_agent_id, environment_id, cwd) VALUES (21, 'env-b', '/workspace/repo')")
                },
            )
            // Bump env-a nonce without touching env-b
            assertEquals(
                mapOf(groupA to true),
                db.changeRootGroup(AgentId(20)) { tx ->
                    tx.execute("UPDATE session_catalog_view SET name = 'renamed' WHERE root_agent_id = 20")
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
                db.changeRootGroup(AgentId(20)) { tx ->
                    tx.execute("DELETE FROM agents WHERE agent_id = 20")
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
            assertEquals(listOf(listOf("local", "p:/a", "/a", 1L)), db.groups())
            assertEquals(SessionCatalogGroup("/a"), db.withConnection { it.sessionCatalogGroup(AgentId(10)) })
            assertEquals(emptyMap(), db.changeRootGroup(AgentId(432)) {})
        }
    }
}

private fun PostgresDatabase.changeRootGroup(
    agentId: AgentId,
    write: (PostgresSqlSession) -> Unit,
): Map<SessionCatalogGroup, Boolean> = transaction { tx ->
    val before = tx.sessionCatalogGroup(agentId)
    write(tx)
    tx.recordSessionGroupMutation(before, tx.sessionCatalogGroup(agentId))
}

private fun PostgresDatabase.groups(): List<List<Any?>> = withConnection { conn ->
    conn.query("SELECT environment_id, cwd_key, cwd, group_nonce FROM session_groups ORDER BY environment_id, cwd_key")
}
