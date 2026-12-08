package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.acp.contract.AcpCommitType
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.acp.contract.AcpContextUsage
import io.github.stream29.kodex.acp.contract.AcpSessionId
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.postgresql.ds.PGSimpleDataSource
import java.nio.file.Files
import java.nio.file.Path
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
    fun dataSource(
        readOnly: Boolean = false, schema: String = this.schema, database: String? = null,
    ): PGSimpleDataSource = PGSimpleDataSource().apply {
        serverNames = arrayOf(System.getenv("KODEX_TEST_PG_HOST") ?: "127.0.0.1")
        portNumbers = intArrayOf(
            System.getenv("KODEX_TEST_PG_PORT")?.toIntOrNull()
                ?: error("KODEX_TEST_PG_PORT must be set to run ACP PostgreSQL tests."),
        )
        databaseName = database ?: System.getenv("KODEX_TEST_PG_DB") ?: "kodex_test"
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

private fun runFixtureTool(vararg command: String, password: String? = null): String {
    val process = ProcessBuilder(*command).redirectErrorStream(true).apply {
        environment().keys.removeAll { it.startsWith("PG") }
        if (password != null) environment()["PGPASSWORD"] = password
    }.start()
    try {
        val output = process.inputStream.bufferedReader().use { it.readText() }
        assertEquals(0, process.waitFor(), "${command.first()} failed:\n$output")
        return output
    } finally {
        process.destroyForcibly()
    }
}

class PostgresAcpStoreTest {
    @Test
    fun postgres17MigrationMatchesFreshSchemaCreatedByKotlin() {
        val fixture = AcpPostgresFixture("public")
        val version = fixture.scalar("SHOW server_version_num").toInt()
        assertEquals(17, version / 10_000, "Run this migration test against isolated PostgreSQL 17.")
        assertTrue(runFixtureTool("pg_dump", "--version").contains(" 17."))
        val maintenance = generateSequence(Path.of("").toAbsolutePath()) { it.parent }
            .map { it.resolve("scripts/maintenance") }
            .first { Files.isRegularFile(it.resolve("acp-control-queue-and-stopped.sql")) }
        val legacyDdl = runFixtureTool(
            "bash", maintenance.resolve("test-acp-control-queue-and-stopped.sh").toString(), "--emit-v0.11.5-ddl",
        )
        val suffix = UUID.randomUUID().toString().replace("-", "")
        val oldDb = "acp_v0115_$suffix"
        val newDb = "acp_fresh_$suffix"
        val created = mutableListOf<String>()
        try {
            for (name in listOf(oldDb, newDb)) {
                fixture.execute("CREATE DATABASE $name TEMPLATE template0")
                created += name
            }
            val legacy = fixture.dataSource(database = oldDb)
            val fresh = fixture.dataSource(database = newDb)
            fun tool(program: String, source: PGSimpleDataSource, vararg args: String): String =
                runFixtureTool(
                    program, "--host=${source.serverNames.single()}", "--port=${source.portNumbers.single()}",
                    "--dbname=${source.databaseName}", "--username=${source.user}", "--no-password",
                    *args, password = source.password,
                )
            fun schema(source: PGSimpleDataSource): String =
                tool("pg_dump", source, "--schema-only").lineSequence().filterNot {
                    it.startsWith("\\restrict ") || it.startsWith("\\unrestrict ")
                }.joinToString("\n")

            fixture.execute(legacyDdl, legacy)
            val before = schema(legacy)
            val rejected = assertFailsWith<IllegalStateException> {
                legacy.connection.use(PostgresAcpSchema::ensureSchema)
            }
            assertTrue(rejected.message.orEmpty().contains("Unexpected columns for 'sessions'"))
            assertEquals(before, schema(legacy), "Startup must not mutate the legacy schema")
            tool("psql", legacy, "-X", "-v", "target_schema=public", "-f", maintenance.resolve("acp-control-queue-and-stopped.sql").toString())
            val preRenameSchema = schema(legacy)
            val missingManuallyRenamed = assertFailsWith<IllegalStateException> {
                legacy.connection.use(PostgresAcpSchema::ensureSchema)
            }
            assertTrue(missingManuallyRenamed.message.orEmpty().contains("Unexpected columns for 'sessions'"))
            assertEquals(preRenameSchema, schema(legacy), "Startup must not mutate pre-manually_renamed schema")
            tool("psql", legacy, "-X", "-v", "target_schema=public", "-f", maintenance.resolve("sessions-manually-renamed.sql").toString())

            legacy.connection.use(PostgresAcpSchema::ensureSchema)
            fresh.connection.use(PostgresAcpSchema::ensureSchema)
            assertEquals(schema(fresh), schema(legacy), "Migrated and fresh Kotlin schemas must have identical pg_dump output")
        } finally {
            for (name in created.asReversed()) fixture.execute("DROP DATABASE $name")
        }
    }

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
    fun legacySubmitTableAndOldCommitConstraintAreRejected() = runBlocking {
        withAcpPostgres {
            val store = PostgresAcpStore(app)
            store.ensureSchema()
            execute("CREATE TABLE acp_submit_commands (id integer)")
            assertTrue(assertFailsWith<IllegalStateException> { store.ensureSchema() }.message.orEmpty().contains("acp_submit_commands"))
            execute("DROP TABLE acp_submit_commands")
            execute("ALTER TABLE acp_session_commits DROP CONSTRAINT acp_session_commits_type_check")
            execute("ALTER TABLE acp_session_commits ADD CONSTRAINT acp_session_commits_type_check CHECK (type IN ('user_message'))")
            assertFailsWith<IllegalStateException> { store.ensureSchema() }
        }
    }

    @Test
    fun batchedTailStatesRespectSequenceAndDiagnosticErrors() = runBlocking {
        withAcpPostgres {
            val store = PostgresAcpStore(app)
            store.ensureSchema()
            val client = store.upsertClientConfig("client", "Client", "remote", "command", emptyList(), emptyMap())
            val id = store.createSession(client, "external", "/work", "test").sessionId
            store.appendCommit(id, AcpCommitType.UserMessage, """{"submit_command_id":"old"}""")
            store.appendCommit(id, AcpCommitType.Error, """{"interrupted":true}""")
            store.appendCommit(id, AcpCommitType.Error, """{"schedule_id":"s"}""")
            assertTrue(store.deriveTailState(id).interrupted)
            store.appendCommit(id, AcpCommitType.Stopped, """{"reason":"user_stop"}""")
            assertTrue(store.deriveTailState(id).stopped)
            assertTrue(store.deriveTailStatesBatch(mapOf(id to 2)).getValue(id).interrupted)
            store.appendCommit(id, AcpCommitType.UserMessage, "{}")
            store.appendCommit(id, AcpCommitType.Error, "{}")
            assertEquals(AcpTailState(), store.deriveTailState(id))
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
            assertEquals(false, snapshots.manuallyRenamed)
            assertEquals("auto title", store.updateAutoTitle(reserved, "auto title")?.title)
            assertNull(store.updateAutoTitle(reserved, "auto title"))
            assertEquals(false, store.getSession(reserved)?.manuallyRenamed)
            val renamed = assertNotNull(store.renameSession(reserved, "renamed"))
            assertEquals("renamed", renamed.title)
            assertEquals(true, renamed.manuallyRenamed)
            assertNull(store.updateAutoTitle(reserved, "stale client title"))
            assertEquals("renamed", store.getSession(reserved)?.title)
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
            assertEquals("0", scalar("SELECT count(*) FROM acp_session_runtime"))
            assertEquals("built_in", scalar("SELECT description FROM schedules"))
            assertEquals("built-in renamed", scalar("SELECT name FROM session_catalog_view"))
            assertTrue(store.deleteClientConfig(client.id))
        }
    }
}
