package io.github.stream29.kodex.agentstorage.postgres

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminalResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatch
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatchToolExecutionResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ResponsesRequestDiagnostics
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableResponsesObservation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.TokenCountDiagnostics
import io.github.stream29.kodex.openai.ResponsesAttemptDiagnostics
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.encodePayloadJson
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import io.github.stream29.kodex.utils.applypatch.Patch
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.jetbrains.exposed.v1.core.VarCharColumnType
import org.jetbrains.exposed.v1.jdbc.insert
import java.sql.SQLException
import java.sql.SQLTransientConnectionException
import javax.net.ssl.SSLException
import kotlin.io.encoding.Base64
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant
import kotlin.time.TimeSource

internal suspend fun assertV7InternalReadsDenied(db: PostgresDatabase) {
    val engine = PostgresAgentSql(db)
    val role = readPgTestEnv().roCredentials.username
    assertEquals(listOf(listOf(JsonPrimitive(role))), engine.query("SELECT current_user").rows)
    assertTrue(engine.schema().relations.none { it.name in V7PrivateRelations })
    for (table in V7PrivateRelations) {
        db.readOnlyDataSource!!.connection.use { conn ->
            conn.createStatement().use { stmt ->
                val error = assertFailsWith<SQLException> { stmt.executeQuery("SELECT * FROM $table") }
                assertEquals("42501", error.sqlState, table)
            }
        }
        assertEquals(PostgresAgentSqlError.DENIED, engine.query("SELECT * FROM $table").error?.code, table)
    }
}

private val V7PrivateRelations = listOf("pg_wakeup_outbox")

val postgresAgentSqlTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("connection diagnostics retain pool and TLS reasons without credentials") {
        val poolSecret = "test-pool-secret"
        val tlsSecret = "test-tls-secret"
        val failure = SQLTransientConnectionException("No connection available ($poolSecret)", "08001").apply {
            initCause(SSLException("Certificate for db.example could not be verified ($tlsSecret)"))
        }
        val error = postgresAgentSqlDiagnostic(IllegalStateException("Connection checkout failed", failure), listOf(poolSecret, tlsSecret))

        assertEquals(PostgresAgentSqlError.UNAVAILABLE, error.code)
        assertTrue("SQLSTATE 08001" in error.message, error.message)
        assertTrue("No connection available" in error.message, error.message)
        assertTrue("SSLException: Certificate for db.example could not be verified" in error.message, error.message)
        assertFalse(poolSecret in error.message)
        assertFalse(tlsSecret in error.message)
    }

    test("syntax, permission, and lock errors retain the PostgreSQL diagnostic") {
        withIsolatedPostgresDatabaseSuspend(withReadOnlyPool = true) { db ->
            val engine = PostgresAgentSql(db, deadlineMillis = 5_000L)
            val syntax = assertNotNull(engine.query("SELECT )").error)
            assertEquals(PostgresAgentSqlError.INVALID_INPUT, syntax.code)
            assertTrue("SQLSTATE 42601" in syntax.message, syntax.message)
            assertTrue("syntax error at or near" in syntax.message, syntax.message)
            assertTrue(Regex("position:? 8\\b", RegexOption.IGNORE_CASE).containsMatchIn(syntax.message), syntax.message)

            val denied = assertNotNull(engine.query("SELECT * FROM schedules").error)
            assertEquals(PostgresAgentSqlError.DENIED, denied.code)
            assertTrue("SQLSTATE 42501" in denied.message, denied.message)
            assertTrue("permission denied for table schedules" in denied.message, denied.message)

            db.jdbcDataSource.connection.use { owner ->
                owner.autoCommit = false
                try {
                    owner.createStatement().use { it.execute("LOCK TABLE agents IN ACCESS EXCLUSIVE MODE") }
                    val locked = assertNotNull(engine.query("SELECT * FROM agents").error)
                    assertEquals(PostgresAgentSqlError.TIMEOUT, locked.code)
                    assertTrue("SQLSTATE 55P03" in locked.message, locked.message)
                    assertTrue("lock timeout" in locked.message, locked.message)
                } finally {
                    owner.rollback()
                }
            }
            assertNull(engine.query("SELECT 1").error)
        }
    }

    test("schema metadata declares postgresql dialect, whitelisted tables only, and runnable PG examples") {
        withIsolatedPostgresDatabaseSuspend(withReadOnlyPool = true) { db ->
            val engine = PostgresAgentSql(db)
            val schema = engine.schema()
            assertEquals("postgresql", schema.dialect)
            assertEquals("postgresql", schema.engine)
            assertEquals(PostgresAgentSqlQueryModelVersion, schema.queryModelVersion)
            assertEquals(
                setOf("agents", "agent_commits", "agent_timeline_preview_view", "session_catalog_view", "acp_client_configs"),
                schema.relations.map { it.name }.toSet(),
            )
            val commits = schema.relations.single { it.name == "agent_commits" }
            assertEquals(listOf("id"), commits.primaryKey)
            assertTrue(commits.columns.contains(PostgresAgentSqlColumn("ordinal", "INTEGER", false)))
            assertTrue(commits.columns.contains(PostgresAgentSqlColumn("source_event_id", "TEXT", true)))
            val agents = schema.relations.single { it.name == "agents" }
            assertTrue(agents.columns.contains(PostgresAgentSqlColumn("turn_clock", "BIGINT", false)))
            assertTrue(agents.columns.contains(PostgresAgentSqlColumn("completion_status", "TEXT", true)))
            assertTrue(agents.columns.contains(PostgresAgentSqlColumn("completion_epoch", "BIGINT", false)))
            assertTrue(agents.columns.contains(PostgresAgentSqlColumn("stopped_through", "BIGINT", false)))
            assertTrue(agents.columns.contains(PostgresAgentSqlColumn("active_lease_id", "TEXT", true)))
            assertTrue(agents.columns.contains(PostgresAgentSqlColumn("frontier_kind", "TEXT", false)))
            assertTrue(agents.columns.contains(PostgresAgentSqlColumn("last_error_turn_clock", "BIGINT", true)))
            assertTrue(agents.columns.contains(PostgresAgentSqlColumn("has_pending_ask", "BOOLEAN", false)))
            val actualAgentsCols = db.transaction {
                exec(
                    """
                    SELECT column_name
                    FROM information_schema.columns
                    WHERE table_schema = current_schema() AND table_name = 'agents'
                    ORDER BY ordinal_position
                    """.trimIndent(),
                ) { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
            }.orEmpty()
            assertEquals(actualAgentsCols.toSet(), agents.columns.map { it.name }.toSet())
            val actualCommitCols = db.transaction {
                exec(
                    """
                    SELECT column_name
                    FROM information_schema.columns
                    WHERE table_schema = current_schema() AND table_name = 'agent_commits'
                    ORDER BY ordinal_position
                    """.trimIndent(),
                ) { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
            }.orEmpty()
            assertEquals(actualCommitCols.toSet(), commits.columns.map { it.name }.toSet())
            val catalog = schema.relations.single { it.name == "session_catalog_view" }
            assertTrue(catalog.columns.contains(PostgresAgentSqlColumn("archived_at", "TIMESTAMPTZ", true)))
            // PostgreSQL does not propagate table NOT NULL constraints to view attributes.
            assertTrue(catalog.derived)
            assertTrue(catalog.columns.contains(PostgresAgentSqlColumn("session_lifecycle", "TEXT", true)))
            assertFalse(catalog.columns.any { it.name == "completion_status" })
            assertTrue(catalog.columns.contains(PostgresAgentSqlColumn("frontier_is_error", "BOOLEAN", true)))
            assertTrue(agents.indices.any { "idx_agents_roots_cwd" in it })
            db.transaction { exec("ALTER TABLE agents ADD COLUMN sql_discovery_probe TEXT") }
            assertEquals(
                PostgresAgentSqlColumn("sql_discovery_probe", "TEXT", true),
                engine.schema().relations.single { it.name == "agents" }.columns.last(),
            )
            assertTrue(schema.payloadPaths.keys.containsAll(listOf("continuation", "continuation_invalid", "retry", "error")))
            assertEquals(listOf("$.message"), schema.payloadPaths["message_commit"])
            val preview = schema.relations.single { it.name == "agent_timeline_preview_view" }
            assertEquals(emptyList(), preview.primaryKey)
            assertTrue(schema.examples.isNotEmpty())
            for (example in schema.examples) {
                val res = engine.query(example.sql)
                assertNull(res.error, "Example '${example.title}' failed: ${res.error}")
            }
        }
    }

    test("Responses SQL example preserves attempt order and distinguishes missing telemetry") {
        withIsolatedPostgresDatabaseSuspend(withReadOnlyPool = true) { db ->
            val sample = StableResponsesObservation(TokenCountDiagnostics(responses = ResponsesRequestDiagnostics(
                "logical-1", "test-provider", "2026-12-15T18:01:00Z", 140, "Cancelled", listOf(
                    ResponsesAttemptDiagnostics(0, "ws_v2", "Fallback", "ResponseHeaders", "http_426", durationNs = 20),
                    ResponsesAttemptDiagnostics(25, "http_sse", "Cancelled", "Send", submitNs = 8, durationNs = 110),
                ),
            )))
            db.transaction {
                insertTestAgent(12)
                insertTestSession(12)
                AgentCommitsTable.insert {
                    it[agentId] = 12
                    it[commitIndex] = 0
                    it[type] = "responses_observation"
                    it[createdAt] = Instant.parse("2026-12-15T18:01:00Z")
                    it[payloadJson] = sample.encodePayloadJson()
                }
            }
            val engine = PostgresAgentSql(db)
            val example = engine.schema().examples.single { it.title.startsWith("Responses attempts") }
            val result = engine.query(example.sql)
            assertNull(result.error)
            val columns = checkNotNull(result.columns)
            val rows = checkNotNull(result.rows).map { columns.zip(it).toMap() }
            assertEquals(listOf("ws_v2", "http_sse"), rows.map { it.getValue("transport").jsonPrimitive.content })
            assertTrue(rows.all { it["request_id"] == JsonPrimitive("logical-1") && it["wait_ns"] == JsonNull })
        }
    }

    test("message commits are readable through the SQL role and timeline preview") {
        withIsolatedPostgresDatabaseSuspend(withReadOnlyPool = true) { db ->
            db.transaction {
                insertTestAgent(12)
                insertTestSession(12)
            }
            val message = PostgresAgentStorage.open(db, AgentId(12)).appendMessageCommit("Configure\nthen verify")
            val engine = PostgresAgentSql(db)
            assertEquals(
                listOf(listOf(JsonPrimitive("Configure\nthen verify"))),
                engine.query("SELECT payload_json::json->>'message' FROM agent_commits WHERE agent_id = 12 AND type = 'message_commit'").rows,
            )
            assertEquals(
                listOf(listOf(JsonPrimitive(message.index.toString()))),
                engine.query("SELECT commit_index::text FROM agent_timeline_preview_view WHERE agent_id = 12 AND type = 'message_commit'").rows,
            )
        }
    }

    test("kodex_sql_ro allows public reads and rejects writes, DDL, private tables, multi-statement, and oversized SQL") {
        withIsolatedPostgresDatabaseSuspend(withReadOnlyPool = true) { db ->
            db.transaction {
                insertTestAgent(12, path = "/work")
                SessionsTable.insert {
                    it[rootAgentId] = 12
                    it[name] = "demo"
                }
                AgentCommitsTable.insert {
                    it[agentId] = 12
                    it[commitIndex] = 0
                    it[type] = "settings_snapshot"
                    it[createdAt] = Instant.parse("2026-11-27T00:00:00Z")
                    it[payloadJson] = """{"runner":{"type":"responses","providerConfig":{"providerId":"${StorageTestProvider.providerId}","model":"synthetic"}},"name":"demo","cwd":{"environmentId":"$StorageTestDaemonId","path":"/work"}}"""
                }
                SchedulesTable.insert {
                    it[rootAgentId] = 12
                    it[description] = "private-schedule"
                    it[createdAt] = Instant.parse("2026-11-27T00:00:00Z")
                }
            }

            val engine = PostgresAgentSql(db)

            val ok = engine.query(
                "SELECT a.agent_id, a.completion_status, c.cwd_environment, c.name, (SELECT payload_json::json#>>'{cwd,path}' FROM agent_commits WHERE agent_id = a.agent_id LIMIT 1) AS cwd " +
                    "FROM agents AS a JOIN session_catalog_view AS c ON c.root_agent_id = a.agent_id",
            )
            assertNull(ok.error, ok.toString())
            assertEquals(false, ok.truncated)
            assertEquals(listOf("agent_id", "completion_status", "cwd_environment", "name", "cwd"), ok.columns)
            assertEquals(
                listOf(
                    listOf(
                        buildJsonObject { put("type", "integer"); put("value", "12") },
                        JsonNull,
                        JsonPrimitive(StorageTestDaemonId),
                        JsonPrimitive("demo"),
                        JsonPrimitive("/work"),
                    ),
                ),
                ok.rows,
            )

            // PostgreSQL rejects every core private table and schema_version even on the read-only pool directly.
            assertV7InternalReadsDenied(db)
            verifyReadOnlySqlRole(db, readPgTestEnv().roCredentials.username)
            val visible = engine.schema().relations.map { it.name }
            assertTrue(CorePrivateTables.containsAll(listOf("cloud_oauth_attempts", "cloud_device_auth", "cloud_passkey_challenges")))
            for (privateTable in CorePrivateTables + CorePrivateSequences + "schema_version") {
                assertFalse(privateTable in visible, privateTable)
                assertEquals(PostgresAgentSqlError.DENIED, engine.query("SELECT * FROM $privateTable").error?.code, privateTable)
            }
            assertEquals(
                listOf(listOf(JsonPrimitive("on"), JsonPrimitive("on"))),
                engine.query("SELECT current_setting('default_transaction_read_only'), current_setting('transaction_read_only')").rows,
            )
            for (sql in listOf(
                "SET ROLE NONE", "RESET ROLE", "SET TRANSACTION READ WRITE", "COMMIT",
                "SELECT pg_catalog.\"set_config\" /* test */ ('application_name', 'changed', false)",
                "SELECT pg_notify('test', 'changed')",
                "SELECT pg_try_advisory_lock(42)",
                "WITH changed AS (DELETE FROM agents RETURNING *) SELECT * FROM changed",
            )) {
                assertEquals(PostgresAgentSqlError.DENIED, engine.query(sql).error?.code, sql)
            }
            assertNull(engine.query("WITH sessions AS (SELECT 'pg_notify(' AS name) SELECT * FROM sessions").error)
            for (sql in listOf("-- nothing", "SELECT '\u0000'", "SELECT 1; /* test */ SELECT 2")) {
                assertEquals(PostgresAgentSqlError.INVALID_INPUT, engine.query(sql).error?.code, sql)
            }

            // Reject DML writes & DDL
            assertEquals(
                PostgresAgentSqlError.DENIED,
                engine.query("INSERT INTO agents(agent_id, root_agent_id) VALUES (99, 99)").error?.code,
            )
            assertEquals(
                PostgresAgentSqlError.DENIED,
                engine.query("UPDATE agents SET completion_status = 'success' WHERE agent_id = 12").error?.code,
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

    test("previews redact every image across commit types, truncate long text, and allow full payload drill-down") {
        withIsolatedPostgresDatabaseSuspend(withReadOnlyPool = true) { db ->
            db.transaction {
                insertTestAgent(12)
                insertTestSession(12)
            }
            val storage = PostgresAgentStorage(db, AgentId(12))
            val image = "data:image/png;base64,Ab+/123="
            val commits = listOf(
                StableUserMessage(listOf(ContentItem.InputImage(image), ContentItem.InputImage("DATA:IMAGE/JPEG;BASE64,Zz=="))),
                StablePatch("patch", diff = Patch("$image ${"界".repeat(1400)}", emptyList()), result = StablePatchToolExecutionResult.Failure("fixture")),
                StableSpawnTerminal(
                    "command",
                    arguments = SpawnTerminalArguments("echo preview", "preview fixture", timeout = 1),
                    result = StableSpawnTerminalResult.Failure(image),
                ),
                StableAskUserEvent(
                    AskId(1),
                    RequestUserInputArgs(listOf(RequestUserInputQuestion("id", "Image", "Which image?"))),
                    RequestUserInputResponse(mapOf("id" to RequestUserInputAnswer(listOf(image)))),
                ),
            )
            val (revertClock, turnClock) = storage.currentMainTrackFrontier()
            for ((index, commit) in commits.withIndex()) {
                assertEquals(index, storage.commitIfAt(revertClock, turnClock, null, listOf(commit)))
            }
            val engine = PostgresAgentSql(db)
            val result = engine.query(
                "SELECT type, payload_bytes, preview FROM agent_timeline_preview_view WHERE agent_id = 12 ORDER BY commit_index, type",
            )
            assertNull(result.error, result.toString())
            val rows = assertNotNull(result.rows)
            assertEquals(commits.map { it.commitType.wireName }, rows.map { it[0].jsonPrimitive.content })
            for ((index, row) in rows.withIndex()) {
                val payload = commits[index].encodePayloadJson()
                assertEquals(payload.encodeToByteArray().size.toString(), row[1].jsonObject.getValue("value").jsonPrimitive.content)
                val preview = row[2].jsonPrimitive.content
                assertFalse("Ab+/123=" in preview)
                assertFalse("Zz==" in preview)
                assertEquals(if (index == 0) 2 else 1, preview.split("[data:image redacted]").size - 1)
                assertEquals(
                    payload.replace(image, "[data:image redacted]")
                        .replace("DATA:IMAGE/JPEG;BASE64,Zz==", "[data:image redacted]")
                        .take(1200),
                    preview,
                )
                val full = engine.query(
                    "SELECT payload_json FROM agent_commits WHERE agent_id = 12 AND commit_index = $index AND type = '${commits[index].commitType.wireName}'",
                )
                assertNull(full.error)
                assertEquals(listOf(listOf(JsonPrimitive(payload))), full.rows)
            }
        }
    }

    test("a leaked private column grant blocks query and discovery until revoked") {
        withIsolatedPostgresDatabaseSuspend(withReadOnlyPool = true) { db ->
            val engine = PostgresAgentSql(db)
            val role = quotePostgresIdentifier(readPgTestEnv().roCredentials.username)
            db.transaction { exec("GRANT SELECT (name) ON sessions TO $role") }
            try {
                assertEquals(PostgresAgentSqlError.DENIED, engine.query("SELECT name FROM sessions").error?.code)
                assertFailsWith<IllegalStateException> { engine.schema() }
            } finally {
                db.transaction { exec("REVOKE SELECT (name) ON sessions FROM $role") }
            }
            assertNull(engine.query("SELECT 1").error)
        }
    }

    test("query and schema fail closed without the dedicated role") {
        withIsolatedPostgresDatabaseSuspend { db ->
            val engine = PostgresAgentSql(db)
            assertEquals(PostgresAgentSqlError.UNAVAILABLE, engine.query("SELECT 1").error?.code)
            assertFailsWith<IllegalStateException> { engine.schema() }
        }
    }

    test("pool checkout queues and counts against the query deadline") {
        withIsolatedPostgresDatabaseSuspend(withReadOnlyPool = true) { db ->
            val pool = checkNotNull(db.readOnlyDataSource)
            val held = mutableListOf<java.sql.Connection>()
            try {
                repeat(pool.maximumPoolSize) { held += pool.connection }
                val engine = PostgresAgentSql(db, deadlineMillis = 2000L)
                val queued = async(start = CoroutineStart.UNDISPATCHED) { engine.query("SELECT 1") }
                val start = TimeSource.Monotonic.markNow()
                val expired = PostgresAgentSql(db, deadlineMillis = 100L).query("SELECT 2")
                assertEquals(PostgresAgentSqlError.TIMEOUT, expired.error?.code)
                assertTrue(start.elapsedNow() < 1500.milliseconds)
                assertFalse(queued.isCompleted)
                held.removeAt(0).close()
                assertNull(queued.await().error)
            } finally {
                held.forEach { it.close() }
            }
        }
    }

    test("enforces server-side 1000ms statement_timeout and Statement.cancel + evictConnection") {
        withIsolatedPostgresDatabaseSuspend(withReadOnlyPool = true) { db ->
            val engine = PostgresAgentSql(db, deadlineMillis = 1000L)

            // 1. Real 1000ms statement_timeout aborts pg_sleep(5) on the PG server and evicts the connection.
            val timeoutStart = TimeSource.Monotonic.markNow()
            val timedOut = engine.query("SELECT pg_sleep(5)")
            val timeoutElapsed = timeoutStart.elapsedNow()
            val timeoutError = assertNotNull(timedOut.error)
            assertEquals(PostgresAgentSqlError.TIMEOUT, timeoutError.code)
            // Server and caller enforce the same deadline. Either cancellation can win the race.
            assertTrue("SQLSTATE 57014" in timeoutError.message || "deadline exceeded" in timeoutError.message, timeoutError.message)
            assertTrue(timeoutElapsed < 3500.milliseconds, "Expected ~1000ms server timeout, took $timeoutElapsed")

            // Pool remains healthy after evicting the timed-out connection.
            val afterTimeout = engine.query("SELECT 1 AS ok")
            assertNull(afterTimeout.error)
            assertEquals(1, afterTimeout.rows?.size)

            // 2. Coroutine cancellation invokes Statement.cancel() + evictConnection and cancels PG backend query.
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

    test("enforces streaming budgets (1000 rows, 1 MiB JSON) and typed JSON cell encodings") {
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

            // 3. Large cells may use the available row budget, including JSON escaping.
            assertNull(engine.query("SELECT repeat('a', 300000)").error)
            assertEquals(PostgresAgentSqlError.VALUE_TOO_LARGE, engine.query("SELECT repeat(chr(10), 600000)").error?.code)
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
