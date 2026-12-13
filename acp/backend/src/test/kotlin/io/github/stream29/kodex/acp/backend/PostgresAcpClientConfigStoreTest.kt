package io.github.stream29.kodex.acp.backend

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.postgres.ensureKodexPostgresSchema
import org.postgresql.ds.PGSimpleDataSource
import java.util.UUID
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

val postgresAcpClientConfigStoreTest by testSuite {
    test("current ACP bindings protect their config across completed subagents and archived roots until switched or deleted") {
        val schema = "acp_refs_${UUID.randomUUID().toString().replace("-", "")}"
        val source = PGSimpleDataSource().apply {
            serverNames = arrayOf(checkNotNull(System.getenv("KODEX_TEST_PG_HOST")))
            portNumbers = intArrayOf(checkNotNull(System.getenv("KODEX_TEST_PG_PORT")).toInt())
            databaseName = checkNotNull(System.getenv("KODEX_TEST_PG_DB"))
            user = checkNotNull(System.getenv("KODEX_TEST_PG_USER"))
            password = checkNotNull(System.getenv("KODEX_TEST_PG_PASSWORD"))
            sslMode = "disable"
        }
        source.connection.use { admin ->
            admin.createStatement().use { it.execute("CREATE SCHEMA $schema") }
            try {
                source.currentSchema = schema
                source.connection.use { conn ->
                    conn.autoCommit = false
                    ensureKodexPostgresSchema(conn)
                    conn.createStatement().use {
                        it.execute(
                            """
                            INSERT INTO agents(agent_id, root_agent_id, parent_agent_id, cwd_environment, cwd_path, provider_config) VALUES
                            (1, 1, NULL, 'root-env', '/root', '{"type":"responses","providerId":"test-provider","model":"model"}'),
                            (2, 1, 1, 'acp-env', '/child', '{"type":"acp","clientConfigId":"completed-child"}'),
                            (3, 1, 1, 'acp-env', '/other', '{"type":"acp","clientConfigId":"archived-root-child"}'),
                            (4, 4, NULL, 'acp-env', '/archived-root', '{"type":"acp","clientConfigId":"archived-root"}');
                            INSERT INTO sessions(root_agent_id, cwd_environment, cwd_path) VALUES
                            (1, 'root-env', '/root'),
                            (4, 'acp-env', '/archived-root')
                            """.trimIndent(),
                        )
                    }
                    conn.commit()
                }
                val store = PostgresAcpClientConfigStore(source)
                for (id in listOf("completed-child", "archived-root-child", "archived-root")) {
                    store.upsertClientConfig(id, id, "acp-env", "acp", emptyList(), emptyMap())
                    val conflict = assertFailsWith<AcpClientConfigConflict> { store.deleteClientConfig(id) }
                    val message = conflict.message.orEmpty()
                    assertFalse("active Agent" in message, message)
                    assertFalse("active sessions" in message, message)
                    assertTrue("archived" in message && "completed" in message, message)
                    assertNotNull(store.getClientConfig(id))
                }

                // Completing a subagent does NOT release ACP config protection.
                source.connection.use { conn ->
                    conn.createStatement().use {
                        it.executeUpdate("UPDATE agents SET completion_status = 'success' WHERE agent_id = 2")
                    }
                }
                assertFailsWith<AcpClientConfigConflict> { store.deleteClientConfig("completed-child") }
                assertNotNull(store.getClientConfig("completed-child"))

                // Archiving owning roots does NOT release ACP config protection for either root or child bindings.
                source.connection.use { conn ->
                    conn.createStatement().use {
                        it.executeUpdate("UPDATE sessions SET archived_at = now() WHERE root_agent_id IN (1, 4)")
                    }
                }
                assertFailsWith<AcpClientConfigConflict> { store.deleteClientConfig("completed-child") }
                assertFailsWith<AcpClientConfigConflict> { store.deleteClientConfig("archived-root-child") }
                assertFailsWith<AcpClientConfigConflict> { store.deleteClientConfig("archived-root") }

                // Switching a completed subagent away from the ACP config releases protection for that config.
                source.connection.use { conn ->
                    conn.createStatement().use {
                        it.executeUpdate(
                            """
                            UPDATE agents
                            SET provider_config = '{"type":"responses","providerId":"test-provider","model":"model"}'::jsonb
                            WHERE agent_id = 2
                            """.trimIndent(),
                        )
                    }
                }
                assertTrue(store.deleteClientConfig("completed-child"))
                assertNull(store.getClientConfig("completed-child"))
                assertFailsWith<AcpClientConfigConflict> { store.deleteClientConfig("archived-root-child") }
                assertFailsWith<AcpClientConfigConflict> { store.deleteClientConfig("archived-root") }

                // Deleting the owning Sessions releases the remaining ACP config bindings.
                source.connection.use { conn ->
                    conn.createStatement().use {
                        it.executeUpdate("DELETE FROM agents WHERE agent_id IN (1, 4)")
                    }
                }
                assertTrue(store.deleteClientConfig("archived-root-child"))
                assertNull(store.getClientConfig("archived-root-child"))
                assertTrue(store.deleteClientConfig("archived-root"))
                assertNull(store.getClientConfig("archived-root"))
            } finally {
                admin.createStatement().use { it.execute("DROP SCHEMA $schema CASCADE") }
            }
        }
    }
}
