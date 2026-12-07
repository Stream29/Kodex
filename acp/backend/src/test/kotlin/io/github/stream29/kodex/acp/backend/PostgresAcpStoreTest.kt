package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.acp.contract.AcpCommitType
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.acp.contract.AcpContextUsage
import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.acp.contract.AcpSubmitDisposition
import io.github.stream29.kodex.acp.contract.AcpSubmitReceipt
import io.github.stream29.kodex.acp.contract.AcpSubmitStatus
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.postgresql.ds.PGSimpleDataSource
import java.sql.SQLException
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class AcpPostgresFixture(val schema: String) {
    fun dataSource(readOnly: Boolean = false, schema: String = this.schema): PGSimpleDataSource = PGSimpleDataSource().apply {
        serverNames = arrayOf(System.getenv("KODEX_TEST_PG_HOST") ?: "127.0.0.1")
        portNumbers = intArrayOf(
            System.getenv("KODEX_TEST_PG_PORT")?.toIntOrNull()
                ?: error("KODEX_TEST_PG_PORT must be set to run ACP PostgreSQL tests."),
        )
        databaseName = System.getenv("KODEX_TEST_PG_DB") ?: "kodex_test"
        user = if (readOnly) System.getenv("KODEX_TEST_PG_RO_USER") ?: "kodex_sql_ro"
        else System.getenv("KODEX_TEST_PG_USER") ?: "kodex_app"
        password = if (readOnly) System.getenv("KODEX_TEST_PG_RO_PASSWORD") ?: "kodex_ro_secret_pw"
        else System.getenv("KODEX_TEST_PG_PASSWORD") ?: "kodex_app_secret_pw"
        currentSchema = schema
        sslMode = "disable"
    }

    val app = dataSource()

    fun execute(sql: String, source: PGSimpleDataSource = app) {
        source.connection.use { conn -> conn.createStatement().use { it.execute(sql) } }
    }

    fun scalar(sql: String, source: PGSimpleDataSource = app): String =
        source.connection.use { conn ->
            conn.createStatement().use { stmt ->
                stmt.executeQuery(sql).use { rs ->
                    check(rs.next())
                    rs.getString(1).also { check(!rs.next()) }
                }
            }
        }
}

private suspend fun withAcpPostgres(block: suspend AcpPostgresFixture.() -> Unit) {
    val fixture = AcpPostgresFixture("acp_test_${UUID.randomUUID().toString().replace("-", "")}")
    val admin = fixture.dataSource(schema = "public")
    fixture.execute("CREATE SCHEMA ${fixture.schema}", admin)
    try {
        fixture.block()
    } finally {
        fixture.execute("DROP SCHEMA ${fixture.schema} CASCADE", admin)
    }
}

class PostgresAcpStoreTest {
    @Test
    fun legacyPhysicalAcpTableAndIncompleteLayoutAreRejected() = runBlocking {
        withAcpPostgres {
            val store = PostgresAcpStore(app)
            execute("CREATE TABLE acp_sessions (acp_session_id INTEGER PRIMARY KEY)")
            val legacy = assertFailsWith<IllegalStateException> { store.ensureSchema() }
            assertTrue(legacy.message.orEmpty().contains("'acp_sessions' is not a compatibility view"))
            assertEquals("t", scalar("SELECT to_regclass('sessions') IS NULL"))
            execute("DROP TABLE acp_sessions")
            store.ensureSchema()
            store.ensureSchema()
            execute("ALTER TABLE acp_session_runtime DROP CONSTRAINT acp_session_runtime_session_fk")
            val missing = assertFailsWith<IllegalStateException> { store.ensureSchema() }
            assertTrue(missing.message.orEmpty().contains("acp_session_runtime_session_fk"))
        }
    }

    @Test
    fun sameNumericIdsKeepMetadataHistoryAndViewsIsolated() = runBlocking {
        withAcpPostgres {
            val store = PostgresAcpStore(app)
            store.ensureSchema()
            execute("INSERT INTO agents (agent_id, root_agent_id) VALUES (1, 1)")
            execute("INSERT INTO sessions (kind, root_agent_id, environment_id, name) VALUES ('built_in', 1, 'local', 'built in')")
            val client = store.upsertClientConfig("one", "Client", "remote", "command", listOf("arg"), emptyMap())
            val other = store.upsertClientConfig("two", "Other", "local", "command", emptyList(), emptyMap())
            val reserved = store.allocateSessionId()
            assertEquals(AcpSessionId(1), reserved)
            assertNull(store.getSession(reserved))
            val session = store.createSession(client, "external", "/work", "new", sessionId = reserved)
            assertEquals(reserved, session.sessionId)
            assertEquals("remote", session.environmentId)
            assertEquals("Client", session.clientName)

            fun reject(sql: String, state: String) =
                assertEquals(state, assertFailsWith<SQLException> { execute(sql) }.sqlState)
            reject("DELETE FROM acp_client_configs WHERE config_id = 'one'", "23503")
            reject("UPDATE acp_session_runtime SET client_config_id = '${other.id}' WHERE acp_session_id = 1", "23503")
            reject("UPDATE sessions SET environment_id = 'wrong' WHERE acp_session_id = 1", "23514")
            reject("UPDATE acp_sessions SET title = 'illegal' WHERE acp_session_id = 1", "55000")
            assertFailsWith<AcpClientConfigConflict> { store.deleteClientConfig(client.id) }
            assertEquals("23505", assertFailsWith<SQLException> {
                store.createSession(client, "external", "/duplicate", "duplicate")
            }.sqlState)
            assertEquals("1", scalar("SELECT count(*) FROM sessions WHERE kind = 'acp'"))
            assertEquals("1", scalar("SELECT count(*) FROM acp_session_runtime"))

            val usage = AcpContextUsage(10, 100)
            val config = listOf(AcpConfigOption("model", "Model", currentValue = "test"))
            val snapshots = assertNotNull(store.updateSessionSnapshots(reserved, lastUsage = usage, lastConfig = config))
            assertEquals(usage, snapshots.lastUsage)
            assertEquals(config, snapshots.lastConfig)
            assertEquals("renamed", store.renameSession(reserved, "renamed")?.title)
            execute("UPDATE sessions SET name = 'built-in renamed', archived = TRUE WHERE root_agent_id = 1")
            assertEquals("renamed", store.getSession(reserved)?.title)
            assertEquals(false, store.getSession(reserved)?.archived)
            assertEquals(true, store.setArchived(reserved, true)?.archived)
            assertTrue(store.listSessions().isEmpty())
            assertEquals(reserved, store.listSessions("remote", includeArchived = true).single().sessionId)
            assertEquals(false, store.setArchived(reserved, false)?.archived)
            assertEquals(0, store.appendCommit(reserved, AcpCommitType.UserMessage, "{}").commitIndex)
            assertNotNull(store.appendScheduleFailure(reserved, "schedule-receipt", "{}"))
            assertNull(store.appendScheduleFailure(reserved, "schedule-receipt", "{}"))
            val command = AcpSubmitCommand(
                receipt = AcpSubmitReceipt(reserved, "command", AcpSubmitDisposition.Queued, AcpSubmitStatus.Starting),
                fingerprint = "test", owner = "test", operationId = "op", deadlineMs = 0,
            )
            assertTrue(store.submitLedger.insert(command))
            assertFalse(store.submitLedger.insert(command))
            assertEquals(command, store.submitLedger.get(reserved, "command"))
            execute("INSERT INTO schedules (session_id, description, created_at) SELECT session_id, kind, now() FROM sessions")

            val reader = dataSource(readOnly = true)
            val role = "\"${checkNotNull(reader.user).replace("\"", "\"\"")}\""
            execute("GRANT USAGE ON SCHEMA $schema TO $role")
            execute("GRANT SELECT ON acp_sessions TO $role")
            assertEquals("renamed", scalar("SELECT title FROM acp_sessions", reader))
            for (relation in listOf("sessions", "acp_session_runtime", "session_catalog_view", "schedules", "agent_await_deadlines")) {
                assertEquals("42501", assertFailsWith<SQLException> { scalar("SELECT count(*) FROM $relation", reader) }.sqlState)
            }
            val sql = AcpSqlQueryService(app)
            assertEquals(listOf(listOf(JsonPrimitive(1), JsonPrimitive("renamed"))), sql.query("SELECT acp_session_id, title FROM acp_sessions").rows)
            assertFailsWith<IllegalArgumentException> { sql.query("SELECT name FROM sessions") }
            assertFailsWith<IllegalArgumentException> { sql.query("SELECT name FROM session_catalog_view") }
            assertEquals("built-in renamed", scalar("SELECT name FROM session_catalog_view"))

            assertTrue(store.deleteSession(reserved))
            assertNull(store.getSession(reserved))
            assertEquals(-1, store.latestSeq(reserved))
            assertNull(store.submitLedger.get(reserved, "command"))
            assertEquals("0", scalar("SELECT count(*) FROM acp_session_runtime"))
            assertEquals("built_in", scalar("SELECT description FROM schedules"))
            assertEquals("built-in renamed", scalar("SELECT name FROM session_catalog_view"))
            assertTrue(store.deleteClientConfig(client.id))
        }
    }
}
