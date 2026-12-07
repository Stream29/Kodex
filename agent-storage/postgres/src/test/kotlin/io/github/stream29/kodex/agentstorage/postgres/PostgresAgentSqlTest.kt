package io.github.stream29.kodex.agentstorage.postgres

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.jetbrains.exposed.v1.core.VarCharColumnType
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import kotlin.io.encoding.Base64
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant
import kotlin.time.TimeSource

val postgresAgentSqlTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("schema metadata declares postgresql dialect, whitelisted tables only, and runnable PG examples") {
        withIsolatedPostgresDatabaseSuspend(withReadOnlyPool = true) { db ->
            val engine = PostgresAgentSql(db)
            val schema = engine.schema()
            assertEquals("postgresql", schema.dialect)
            assertEquals("postgresql", schema.engine)
            assertEquals(PostgresAgentSqlQueryModelVersion, schema.queryModelVersion)
            assertEquals(setOf("agents", "agent_commits", "session_catalog_view"), schema.relations.map { it.name }.toSet())
            assertTrue(schema.examples.isNotEmpty())
            for (example in schema.examples) {
                val res = engine.query(example.sql)
                assertNull(res.error, "Example '${example.title}' failed: ${res.error}")
            }
        }
    }

    test("kodex_sql_ro allows public reads and rejects writes, DDL, private tables, multi-statement, and oversized SQL") {
        withIsolatedPostgresDatabaseSuspend(withReadOnlyPool = true) { db ->
            db.transaction {
                AgentsTable.insert {
                    it[agentId] = 12
                    it[rootAgentId] = 12
                }
                SessionsTable.insert {
                    it[kind] = BuiltInKind
                    it[rootAgentId] = 12
                    it[environmentId] = StorageTestDaemonId
                    it[name] = "demo"
                    it[cwd] = "/work"
                }
                AgentCommitsTable.insert {
                    it[agentId] = 12
                    it[commitIndex] = 0
                    it[type] = "settings_snapshot"
                    it[createdAt] = Instant.parse("2026-11-27T00:00:00Z")
                    it[payloadJson] = """{"model":"gpt-5","name":"demo","cwd":"/work"}"""
                }
                val session = SessionsTable.select(SessionsTable.sessionId)
                    .where { SessionsTable.rootAgentId eq 12 }.single()[SessionsTable.sessionId]
                SchedulesTable.insert {
                    it[sessionId] = session
                    it[triggerAt] = Instant.parse("2026-11-28T00:00:00Z")
                    it[description] = "private-schedule"
                    it[createdAt] = Instant.parse("2026-11-27T00:00:00Z")
                }
            }

            val engine = PostgresAgentSql(db)

            val ok = engine.query(
                "SELECT a.agent_id, a.completed, c.environment_id, c.name, (SELECT payload_json::json->>'cwd' FROM agent_commits WHERE agent_id = a.agent_id LIMIT 1) AS cwd " +
                    "FROM agents AS a JOIN session_catalog_view AS c ON c.root_agent_id = a.agent_id",
            )
            assertNull(ok.error, ok.toString())
            assertEquals(false, ok.truncated)
            assertEquals(listOf("agent_id", "completed", "environment_id", "name", "cwd"), ok.columns)
            assertEquals(
                listOf(
                    listOf(
                        buildJsonObject { put("type", "integer"); put("value", "12") },
                        JsonPrimitive(false),
                        JsonPrimitive(StorageTestDaemonId),
                        JsonPrimitive("demo"),
                        JsonPrimitive("/work"),
                    ),
                ),
                ok.rows,
            )

            // Reject private tables (schedules, agent_await_deadlines)
            assertEquals(PostgresAgentSqlError.DENIED, engine.query("SELECT * FROM schedules").error?.code)
            assertEquals(PostgresAgentSqlError.DENIED, engine.query("SELECT * FROM agent_await_deadlines").error?.code)
            assertEquals(PostgresAgentSqlError.DENIED, engine.query("SELECT * FROM sessions").error?.code)

            // Reject DML writes & DDL
            assertEquals(
                PostgresAgentSqlError.DENIED,
                engine.query("INSERT INTO agents(agent_id, root_agent_id) VALUES (99, 99)").error?.code,
            )
            assertEquals(
                PostgresAgentSqlError.DENIED,
                engine.query("UPDATE agents SET completed = TRUE WHERE agent_id = 12").error?.code,
            )
            assertEquals(
                PostgresAgentSqlError.DENIED,
                engine.query("DELETE FROM agents WHERE agent_id = 12").error?.code,
            )
            assertEquals(
                PostgresAgentSqlError.DENIED,
                engine.query("CREATE TABLE hacked(id INT)").error?.code,
            )
            assertEquals(
                PostgresAgentSqlError.DENIED,
                engine.query("DROP TABLE agents").error?.code,
            )

            // Reject multi-statement SQL while allowing semicolons inside string literals and optional trailing semicolon
            assertEquals(
                PostgresAgentSqlError.INVALID_INPUT,
                engine.query("SELECT 1; SELECT 2").error?.code,
            )
            assertEquals(
                PostgresAgentSqlError.INVALID_INPUT,
                engine.query("SELECT 1;;").error?.code,
            )
            val quotedSemicolons = engine.query("SELECT 'a;b' AS s1, \$tag\$c;d\$tag\$ AS s2;")
            assertNull(quotedSemicolons.error, quotedSemicolons.toString())
            assertEquals(listOf(listOf(JsonPrimitive("a;b"), JsonPrimitive("c;d"))), quotedSemicolons.rows)
            assertEquals(
                PostgresAgentSqlError.INVALID_INPUT,
                engine.query("   ").error?.code,
            )
            assertEquals(
                PostgresAgentSqlError.INVALID_INPUT,
                engine.query("SELECT '${"x".repeat(PostgresAgentSqlInputBytes)}'").error?.code,
            )
        }
    }

    test("enforces server-side 1000ms statement_timeout, Statement.cancel + evictConnection, and single-slot BUSY") {
        withIsolatedPostgresDatabaseSuspend(withReadOnlyPool = true) { db ->
            val engine = PostgresAgentSql(db, deadlineMillis = 1000L)

            // 1. Real 1000ms statement_timeout aborts pg_sleep(5) on the PG server and evicts the connection.
            val timeoutStart = TimeSource.Monotonic.markNow()
            val timedOut = engine.query("SELECT pg_sleep(5)")
            val timeoutElapsed = timeoutStart.elapsedNow()
            assertEquals(PostgresAgentSqlError.TIMEOUT, timedOut.error?.code)
            assertTrue(timeoutElapsed < 3500.milliseconds, "Expected ~1000ms server timeout, took $timeoutElapsed")

            // Pool remains healthy after evicting the timed-out connection.
            val afterTimeout = engine.query("SELECT 1 AS ok")
            assertNull(afterTimeout.error)
            assertEquals(1, afterTimeout.rows?.size)

            // 2. Single-concurrency BUSY rejection while another query is running.
            val slowEngine = PostgresAgentSql(db, deadlineMillis = 3000L)
            val first = async(Dispatchers.IO) { slowEngine.query("SELECT pg_sleep(0.5)") }
            delay(100.milliseconds)
            val second = slowEngine.query("SELECT 1")
            assertEquals(PostgresAgentSqlError.BUSY, second.error?.code)
            assertNull(first.await().error)

            // 3. Coroutine cancellation invokes Statement.cancel() + evictConnection and cancels PG backend query.
            val cancelEngine = PostgresAgentSql(db, deadlineMillis = 10_000L)
            val marker = "kodex_cancel_probe_${System.nanoTime()}"
            val job = launch(Dispatchers.IO) {
                cancelEngine.query("SELECT /* $marker */ pg_sleep(10)")
            }
            delay(200.milliseconds)
            val cancelStart = TimeSource.Monotonic.markNow()
            job.cancelAndJoin()
            val cancelElapsed = cancelStart.elapsedNow()
            assertTrue(cancelElapsed < 3000.milliseconds, "Statement.cancel() should abort promptly, took $cancelElapsed")

            // Verify the cancelled query is no longer active on PostgreSQL.
            delay(100.milliseconds)
            val stillRunning = db.transaction {
                exec(
                    "SELECT count(*) FROM pg_stat_activity WHERE state = 'active' AND query LIKE ?",
                    listOf(VarCharColumnType() to "%$marker%"),
                ) { rs ->
                    check(rs.next())
                    rs.getLong(1)
                }
            }
            assertEquals(0L, stillRunning, "Cancelled PG query must not remain active on server.")

            // Pool remains healthy after connection eviction.
            val afterCancel = cancelEngine.query("SELECT 42 AS answer")
            assertNull(afterCancel.error)
            assertEquals(
                listOf(listOf(buildJsonObject { put("type", "integer"); put("value", "42") })),
                afterCancel.rows,
            )
        }
    }

    test("enforces streaming budgets (1000 rows, 1 MiB JSON, 256 KiB cell) and typed JSON cell encodings") {
        withIsolatedPostgresDatabaseSuspend(withReadOnlyPool = true) { db ->
            val engine = PostgresAgentSql(db)

            // 1. 1,000-row streaming truncation (with fetchSize = 100 cursor)
            val rowsResult = engine.query("SELECT g FROM generate_series(1, 1500) AS g")
            assertNull(rowsResult.error)
            assertEquals(true, rowsResult.truncated)
            assertEquals(PostgresAgentSqlResultRows, rowsResult.rows?.size)
            assertEquals(
                buildJsonObject { put("type", "integer"); put("value", "1") },
                rowsResult.rows?.first()?.single(),
            )
            assertEquals(
                buildJsonObject { put("type", "integer"); put("value", "1000") },
                rowsResult.rows?.last()?.single(),
            )

            // 2. 1 MiB encoded JSON truncation (complete rows only)
            val bytesResult = engine.query("SELECT g, repeat('z', 20000) AS pad FROM generate_series(1, 100) AS g")
            assertNull(bytesResult.error)
            assertEquals(true, bytesResult.truncated)
            val encodedSize = PostgresAgentSqlResultJson.encodeToString(
                PostgresAgentSqlQueryResult.serializer(),
                bytesResult,
            ).encodeToByteArray().size
            assertTrue(encodedSize <= PostgresAgentSqlResultBytes, "Encoded JSON $encodedSize exceeded 1 MiB limit.")
            assertTrue((bytesResult.rows?.size ?: 0) in 40..60, "Expected ~50 rows of 20 KiB, got ${bytesResult.rows?.size}")

            // 3. 256 KiB single cell rejection
            val hugeCell = engine.query("SELECT repeat('a', ${PostgresAgentSqlCellBytes + 1024})")
            assertEquals(PostgresAgentSqlError.VALUE_TOO_LARGE, hugeCell.error?.code)

            // 4. Big integer, bytea blob, nonfinite reals, boolean, timestamptz, and null encodings
            val typed = engine.query(
                """
                SELECT
                    9007199254740993::bigint AS big_int,
                    E'\\xDEADBEEF'::bytea AS raw_blob,
                    'NaN'::float8 AS nan_val,
                    'Infinity'::float8 AS pos_inf,
                    '-Infinity'::float8 AS neg_inf,
                    3.25::float8 AS finite_real,
                    TRUE AS flag,
                    '2026-11-27T12:34:56Z'::timestamptz AS ts,
                    NULL::text AS empty_val
                """.trimIndent(),
            )
            assertNull(typed.error, typed.toString())
            val row = assertNotNull(typed.rows?.single())
            assertEquals(buildJsonObject { put("type", "integer"); put("value", "9007199254740993") }, row[0])
            assertEquals(
                buildJsonObject { put("type", "blob"); put("base64", Base64.Default.encode(byteArrayOf(0xDE.toByte(), 0xAD.toByte(), 0xBE.toByte(), 0xEF.toByte()))) },
                row[1],
            )
            assertEquals(buildJsonObject { put("type", "real"); put("value", "nan") }, row[2])
            assertEquals(buildJsonObject { put("type", "real"); put("value", "+infinity") }, row[3])
            assertEquals(buildJsonObject { put("type", "real"); put("value", "-infinity") }, row[4])
            assertEquals(JsonPrimitive(3.25), row[5])
            assertEquals(JsonPrimitive(true), row[6])
            assertEquals(JsonPrimitive("2026-11-27T12:34:56Z"), row[7])
            assertEquals(JsonNull, row[8])
            assertFalse(typed.truncated ?: true)
        }
    }
}
