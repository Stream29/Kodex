package io.github.stream29.kodex.agentsession.postgres

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertTrue

val postgresSessionGroupReadsTest by testSuite {
    test("group pages use explicit DESC NULLS LAST ordering, independent Session numbers, and exact hidden count") {
        withIsolatedSessionPostgres { db ->
            db.transaction { tx ->
                tx.execute("INSERT INTO session_groups (cwd_key, cwd, group_nonce) VALUES ('/a','/a',3), ('/archived','/archived',7), ('',NULL,1)")
                tx.execute(
                    """
                    INSERT INTO agents (agent_id, root_agent_id, completed)
                    VALUES (10,10,FALSE), (11,11,FALSE), (12,12,TRUE), (13,13,FALSE), (14,14,TRUE), (15,15,FALSE)
                    """.trimIndent(),
                )
                tx.execute(
                    """
                    INSERT INTO session_catalog_view (root_agent_id, name, cwd, created_at, updated_at) VALUES
                        (10,'whole','/a',NULL,'2026-11-21T01:00:00.000000Z'),
                        (11,'millisecond','/a',NULL,'2026-11-21T01:00:00.001000Z'),
                        (12,'archived-tie','/a',NULL,'2026-11-21T01:00:00.001000Z'),
                        (13,'unknown','/a',NULL,NULL),
                        (14,'archived-group','/archived',NULL,'2026-11-21T01:00:00.002000Z'),
                        (15,'unset',NULL,NULL,'2026-11-21T01:00:00.003000Z')
                    """.trimIndent(),
                )
            }

            db.withConnection { conn ->
                assertEquals(listOf("/archived", "/a", null), conn.readSessionGroupHeads().map { it.cwd })
                assertEquals(
                    mapOf("/archived" to false, "/a" to true, null to true),
                    conn.readSessionGroupHeads().associate { it.cwd to it.hasUnarchived },
                )
                conn.execute("UPDATE agents SET completed = TRUE WHERE agent_id = 15")
                assertEquals(false, conn.readSessionGroupHeads().single { it.cwd == null }.hasUnarchived)
                conn.execute("UPDATE agents SET completed = FALSE WHERE agent_id = 15")

                val limited = conn.readSessionGroupPage("/a", false, 2)
                assertEquals(3L, limited.nonce)
                assertEquals(listOf(11, 10), limited.rows.map { (it.first() as Number).toInt() })
                assertEquals(1, limited.hiddenCount)

                // NULL updated_at (13) MUST sort LAST (NULLS LAST), never first!
                val all = conn.readSessionGroupPage("/a", true, null)
                assertEquals(listOf(12, 11, 10, 13), all.rows.map { (it.first() as Number).toInt() })
                assertEquals(0, all.hiddenCount)

                assertTrue(conn.readSessionGroupPage("/archived", false, 5).rows.isEmpty())
                assertEquals(listOf(15), conn.readSessionGroupPage(null, false, 5).rows.map { (it.first() as Number).toInt() })
                assertEquals(0L, conn.readSessionGroupPage("/missing", true, 5).nonce)
            }
        }
    }
}
