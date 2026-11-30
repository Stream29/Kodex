package io.github.stream29.kodex.agentsession.postgres

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertTrue

val postgresSessionGroupReadsTest by testSuite {
    test("group pages use explicit DESC NULLS LAST ordering, independent Session numbers, exact hidden count, and composite (environmentId, cwd) isolation") {
        withIsolatedSessionPostgres { db ->
            db.transaction { tx ->
                tx.execute(
                    """
                    INSERT INTO session_groups (environment_id, cwd_key, cwd, group_nonce) VALUES
                        ('local','p:/a','/a',3),
                        ('env-remote','p:/a','/a',9),
                        ('local','p:/archived','/archived',7),
                        ('local','null',NULL,1)
                    """.trimIndent(),
                )
                tx.execute(
                    """
                    INSERT INTO agents (agent_id, root_agent_id, completed)
                    VALUES (10,10,FALSE), (11,11,FALSE), (12,12,TRUE), (13,13,FALSE), (14,14,TRUE), (15,15,FALSE), (16,16,FALSE)
                    """.trimIndent(),
                )
                tx.execute(
                    """
                    INSERT INTO session_catalog_view (root_agent_id, environment_id, name, cwd, created_at, updated_at) VALUES
                        (10,'local','whole','/a',NULL,'2026-11-21T01:00:00.000000Z'),
                        (11,'local','millisecond','/a',NULL,'2026-11-21T01:00:00.001000Z'),
                        (12,'local','archived-tie','/a',NULL,'2026-11-21T01:00:00.001000Z'),
                        (13,'local','unknown','/a',NULL,NULL),
                        (14,'local','archived-group','/archived',NULL,'2026-11-21T01:00:00.002000Z'),
                        (15,'local','unset',NULL,NULL,'2026-11-21T01:00:00.003000Z'),
                        (16,'env-remote','remote-a','/a',NULL,'2026-11-21T01:00:00.004000Z')
                    """.trimIndent(),
                )
            }

            db.withConnection { conn ->
                assertEquals(
                    listOf(
                        "env-remote" to "/a",
                        "local" to "/archived",
                        "local" to "/a",
                        "local" to null,
                    ),
                    conn.readSessionGroupHeads().map { it.environmentId to it.cwd },
                )
                assertEquals(
                    mapOf(
                        ("env-remote" to "/a") to true,
                        ("local" to "/archived") to false,
                        ("local" to "/a") to true,
                        ("local" to null) to true,
                    ),
                    conn.readSessionGroupHeads().associate { (it.environmentId to it.cwd) to it.hasUnarchived },
                )
                conn.execute("UPDATE agents SET completed = TRUE WHERE agent_id = 15")
                assertEquals(false, conn.readSessionGroupHeads().single { it.cwd == null }.hasUnarchived)
                conn.execute("UPDATE agents SET completed = FALSE WHERE agent_id = 15")

                val limited = conn.readSessionGroupPage("/a", false, 2, environmentId = "local")
                assertEquals(3L, limited.nonce)
                assertEquals(listOf(11, 10), limited.rows.map { (it.first() as Number).toInt() })
                assertEquals(1, limited.hiddenCount)

                // Remote /a page is completely isolated from local /a!
                val remotePage = conn.readSessionGroupPage("/a", true, null, environmentId = "env-remote")
                assertEquals(9L, remotePage.nonce)
                assertEquals(listOf(16), remotePage.rows.map { (it.first() as Number).toInt() })
                assertEquals(0, remotePage.hiddenCount)

                // NULL updated_at (13) MUST sort LAST (NULLS LAST), never first!
                val all = conn.readSessionGroupPage("/a", true, null, environmentId = "local")
                assertEquals(listOf(12, 11, 10, 13), all.rows.map { (it.first() as Number).toInt() })
                assertEquals(0, all.hiddenCount)

                assertTrue(conn.readSessionGroupPage("/archived", false, 5).rows.isEmpty())
                assertEquals(listOf(15), conn.readSessionGroupPage(null, false, 5).rows.map { (it.first() as Number).toInt() })
                assertEquals(0L, conn.readSessionGroupPage("/missing", true, 5).nonce)
                assertEquals(0L, conn.readSessionGroupPage("/archived", true, 5, environmentId = "env-remote").nonce)
            }
        }
    }
}
