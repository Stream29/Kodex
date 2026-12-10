package io.github.stream29.kodex.acp.backend

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.postgres.ensureKodexPostgresSchema
import org.postgresql.ds.PGSimpleDataSource
import java.util.UUID
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

val postgresAcpClientConfigStoreTest by testSuite {
    test("an active ACP child protects its config until completion or root archive") {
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
                            (3, 1, 1, 'acp-env', '/other', '{"type":"acp","clientConfigId":"archived-child"}');
                            INSERT INTO sessions(root_agent_id, cwd_environment, cwd_path) VALUES (1, 'root-env', '/root')
                            """.trimIndent(),
                        )
                    }
                    conn.commit()
                }
                val store = PostgresAcpClientConfigStore(source)
                for (id in listOf("completed-child", "archived-child")) {
                    store.upsertClientConfig(id, id, "acp-env", "acp", emptyList(), emptyMap())
                    assertFailsWith<AcpClientConfigConflict> { store.deleteClientConfig(id) }
                    assertNotNull(store.getClientConfig(id))
                }
                source.connection.use { conn ->
                    conn.createStatement().use { it.executeUpdate("UPDATE agents SET completed = TRUE WHERE agent_id = 2") }
                }
                assertTrue(store.deleteClientConfig("completed-child"))
                assertNull(store.getClientConfig("completed-child"))
                assertFailsWith<AcpClientConfigConflict> { store.deleteClientConfig("archived-child") }
                source.connection.use { conn ->
                    conn.createStatement().use { it.executeUpdate("UPDATE sessions SET archived = TRUE WHERE root_agent_id = 1") }
                }
                assertTrue(store.deleteClientConfig("archived-child"))
                assertNull(store.getClientConfig("archived-child"))
            } finally {
                admin.createStatement().use { it.execute("DROP SCHEMA $schema CASCADE") }
            }
        }
    }
}
