package io.github.stream29.kodex.agentstorage.postgres

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTurnAborted
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.TurnAbortReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.encodePayloadJson
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import org.jetbrains.exposed.v1.core.LongColumnType
import org.jetbrains.exposed.v1.core.VarCharColumnType
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.count
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.intLiteral
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.max
import org.jetbrains.exposed.v1.core.vendors.ForUpdateOption
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

private fun JdbcTransaction.rootAgent(id: Int) {
    AgentsTable.insert {
        it[agentId] = id
        it[rootAgentId] = id
        it[parentAgentId] = null
    }
    SessionsTable.insert {
        it[rootAgentId] = id
        it[environmentId] = StorageTestDaemonId
        it[runnerKind] = SessionsTable.ResponsesKind
    }
}

private fun JdbcTransaction.put(
    agent: Int,
    type: String,
    index: Int,
    payload: String,
    createdAt: Instant = Instant.fromEpochSeconds(0),
) {
    AgentCommitsTable.insert {
        it[agentId] = agent
        it[commitIndex] = index
        it[AgentCommitsTable.type] = type
        it[AgentCommitsTable.createdAt] = createdAt
        it[payloadJson] = payload
    }
}

private fun settingsPayload(name: String, cwd: String): String = OpenAiJsonCodec.encodeToString(
    KodexAgentSettings.serializer(),
    KodexAgentSettings(
        environmentId = StorageTestDaemonId,
        cwd = cwd,
        name = name,
        runner = AgentRunnerSettings.Responses(model = OpenAiModelId("synthetic")),
    ),
)

private fun JdbcTransaction.catalog(id: Int): List<Any?> =
    SessionCatalogViewTable
        .selectAll()
        .where { SessionCatalogViewTable.rootAgentId eq id }
        .single()
        .let { row ->
            listOf(
                row[SessionCatalogViewTable.rootAgentId],
                row[SessionCatalogViewTable.environmentId],
                row[SessionCatalogViewTable.name],
                row[SessionCatalogViewTable.cwd],
                row[SessionCatalogViewTable.createdAt],
                row[SessionCatalogViewTable.updatedAt],
            )
        }

private fun JdbcTransaction.alignAgentIdSequenceForTest(minWatermark: Long? = null) {
    val maxExpr = AgentsTable.agentId.max()
    val countExpr = AgentsTable.agentId.count()
    val row = AgentsTable.select(maxExpr, countExpr).single()
    val maxId = if (row[countExpr] == 0L) null else row[maxExpr]?.toLong()
    val watermark = listOfNotNull(maxId, minWatermark).maxOrNull()
    if (watermark == null) {
        exec("SELECT setval(pg_get_serial_sequence('agents', 'agent_id'), 1, false)")
    } else {
        exec(
            "SELECT setval(pg_get_serial_sequence('agents', 'agent_id'), ?, true)",
            listOf(LongColumnType() to watermark),
        )
    }
}

val postgresSchemaTest by testSuite {
    test("live DDL, PG 17 TOAST LZ4 compression, native types, and SQLSTATE constraints") {
        withIsolatedPostgresDatabase { db ->
            requireKodexPostgresSchema(db)
            val tables = db.transaction {
                exec(
                    """
                    SELECT c.relname FROM pg_catalog.pg_class AS c
                    JOIN pg_catalog.pg_namespace AS n ON n.oid = c.relnamespace
                    WHERE n.nspname = ? AND c.relkind = 'r'
                    """.trimIndent(),
                    listOf(VarCharColumnType() to db.config.schema),
                ) { rs ->
                    buildSet {
                        while (rs.next()) add(rs.getString(1))
                    }
                }.orEmpty()
            }
            assertEquals(
                setOf(
                    "agents",
                    "agent_commits",
                    "acp_client_configs",
                    "sessions",
                    "schedules",
                    "agent_await_deadlines",
                ),
                tables,
            )

            val compression = db.transaction {
                exec(
                    """
                    SELECT a.attcompression
                    FROM pg_catalog.pg_class AS c
                    JOIN pg_catalog.pg_namespace AS n ON n.oid = c.relnamespace
                    JOIN pg_catalog.pg_attribute AS a ON a.attrelid = c.oid
                    WHERE n.nspname = ? AND c.relname = 'agent_commits' AND a.attname = 'payload_json'
                    """.trimIndent(),
                    listOf(VarCharColumnType() to db.config.schema),
                ) { rs ->
                    check(rs.next())
                    rs.getString(1)
                }
            }
            assertEquals("l", compression, "payload_json must use PostgreSQL TOAST LZ4 compression ('l')")

            db.transaction {
                rootAgent(0)
                val agentRow = AgentsTable.select(AgentsTable.cacheNonce, AgentsTable.completed)
                    .where { AgentsTable.agentId eq 0 }
                    .single()
                assertEquals(1L to false, agentRow[AgentsTable.cacheNonce] to agentRow[AgentsTable.completed])
            }

            val checkNonce = assertFailsWith<PostgresFailure> {
                db.transaction {
                    AgentsTable.update({ AgentsTable.agentId eq 0 }) {
                        it[cacheNonce] = 0L
                    }
                }
            }
            assertEquals(PostgresErrorKind.CheckViolation, checkNonce.kind)
            assertEquals("23514", checkNonce.sqlState)

            val checkNeg = assertFailsWith<PostgresFailure> {
                db.transaction { rootAgent(-1) }
            }
            assertEquals(PostgresErrorKind.CheckViolation, checkNeg.kind)

            val fkMissing = assertFailsWith<PostgresFailure> {
                db.transaction { put(999, "user_message", 0, "{}") }
            }
            assertEquals(PostgresErrorKind.ForeignKeyViolation, fkMissing.kind)
            assertEquals("23503", fkMissing.sqlState)

            for (retired in listOf("missing", "index", "timestamp", "token_count_response")) {
                val invalidType = assertFailsWith<PostgresFailure> {
                    db.transaction { put(0, retired, 0, "{}") }
                }
                assertEquals(PostgresErrorKind.CheckViolation, invalidType.kind)
            }

            val negIndex = assertFailsWith<PostgresFailure> {
                db.transaction { put(0, "user_message", -1, "{}") }
            }
            assertEquals(PostgresErrorKind.CheckViolation, negIndex.kind)

            // Verify TOAST LZ4 compresses large payloads (including JSON containing escaped \u0000!).
            val largePayload = """{"text":"${"kodex-lz4-payload-".repeat(1024)}","nul":"\u0000"}"""
            val toastMethod = db.transaction {
                put(0, "user_message", 0, largePayload)
                exec("SELECT pg_column_compression(payload_json), payload_json FROM agent_commits WHERE agent_id = 0 AND commit_index = 0") { rs ->
                    check(rs.next())
                    rs.getString(1) to rs.getString(2)
                }!!
            }
            assertEquals("lz4", toastMethod.first)
            assertEquals(largePayload, toastMethod.second)

            val dupPk = assertFailsWith<PostgresFailure> {
                db.transaction { put(0, "user_message", 0, "{}") }
            }
            assertEquals(PostgresErrorKind.UniqueViolation, dupPk.kind)
            assertEquals("23505", dupPk.sqlState)

            val badChildRoot = assertFailsWith<PostgresFailure> {
                db.transaction {
                    AgentsTable.insert {
                        it[agentId] = 5
                        it[rootAgentId] = 0
                        it[parentAgentId] = null
                    }
                }
            }
            assertEquals(PostgresErrorKind.CheckViolation, badChildRoot.kind)

            val badChildSelfRoot = assertFailsWith<PostgresFailure> {
                db.transaction {
                    AgentsTable.insert {
                        it[agentId] = 6
                        it[rootAgentId] = 6
                        it[parentAgentId] = 0
                    }
                }
            }
            assertEquals(PostgresErrorKind.CheckViolation, badChildSelfRoot.kind)

            val badParentFk = assertFailsWith<PostgresFailure> {
                db.transaction {
                    AgentsTable.insert {
                        it[agentId] = 99
                        it[rootAgentId] = 0
                        it[parentAgentId] = 888
                    }
                }
            }
            assertEquals(PostgresErrorKind.ForeignKeyViolation, badParentFk.kind)
        }
    }

    test("SQLSTATE mapping covers 23505, 23503, 57014, 55P03, 40001, and 08* without leaking credentials") {
        assertEquals(PostgresErrorKind.UniqueViolation, classifyPostgresSqlState("23505"))
        assertEquals(PostgresErrorKind.ForeignKeyViolation, classifyPostgresSqlState("23503"))
        assertEquals(PostgresErrorKind.QueryCanceled, classifyPostgresSqlState("57014"))
        assertEquals(PostgresErrorKind.LockNotAvailable, classifyPostgresSqlState("55P03"))
        assertEquals(PostgresErrorKind.SerializationFailure, classifyPostgresSqlState("40001"))
        assertEquals(PostgresErrorKind.ConnectionException, classifyPostgresSqlState("08001"))
        assertEquals(PostgresErrorKind.ConnectionException, classifyPostgresSqlState("08006"))

        val secret = "super-secret-pg-pass-98765"
        val creds = PostgresCredentials("kodex_app", secret)
        assertFalse(secret in creds.toString(), creds.toString())
        assertTrue("<redacted>" in creds.toString())

        withIsolatedPostgresDatabase { db ->
            // Real 57014 QueryCanceled via statement_timeout
            val canceled = assertFailsWith<PostgresFailure> {
                db.transaction {
                    exec("SET LOCAL statement_timeout = '50ms'")
                    exec("SELECT pg_sleep(2)") { rs -> rs.next() }
                }
            }
            assertEquals(PostgresErrorKind.QueryCanceled, canceled.kind)
            assertEquals("57014", canceled.sqlState)

            // Real 55P03 LockNotAvailable via SELECT ... FOR UPDATE NOWAIT
            db.transaction { rootAgent(0) }
            db.transaction {
                AgentsTable
                    .select(AgentsTable.cacheNonce)
                    .where { AgentsTable.agentId eq 0 }
                    .forUpdate()
                    .single()
                val lockFailure = assertFailsWith<PostgresFailure> {
                    db.transaction {
                        AgentsTable
                            .select(AgentsTable.cacheNonce)
                            .where { AgentsTable.agentId eq 0 }
                            .forUpdate(ForUpdateOption.PostgreSQL.ForUpdate(mode = ForUpdateOption.PostgreSQL.MODE.NO_WAIT))
                            .single()
                    }
                }
                assertEquals(PostgresErrorKind.LockNotAvailable, lockFailure.kind)
                assertEquals("55P03", lockFailure.sqlState)
            }
        }

        // Real 08* / ConnectionException with password redaction
        val badConfig = PostgresConfig(
            host = "127.0.0.1",
            port = 1,
            database = "nonexistent",
            sslMode = PostgresSslMode.Disable,
            channelBinding = PostgresChannelBinding.Disable,
            connectTimeoutSeconds = 1,
            appPool = PostgresPoolConfig(poolName = "bad-conn", maximumPoolSize = 1, minimumIdle = 0, connectionTimeoutMillis = 1000),
        )
        val connError = assertFailsWith<PostgresFailure> {
            PostgresDatabase.open(badConfig, creds)
        }
        assertEquals(PostgresErrorKind.ConnectionException, connError.kind)
        assertFalse(secret in (connError.message ?: ""))
    }

    test("schema verification rejects duplicate init and missing objects") {
        withIsolatedPostgresDatabase { db ->
            assertFailsWith<IllegalStateException> { initializeKodexPostgresSchema(db) }
            db.transaction { rootAgent(0) }
            requireKodexPostgresSchema(db)

            db.transaction { exec("DROP TABLE schedules") }
            assertFailsWith<IllegalStateException> { requireKodexPostgresSchema(db) }
        }
    }

    test("current schema accepts turn_aborted commits and refuses to rewrite a stale type check") {
        withIsolatedPostgresDatabase { db ->
            val aborted = StableTurnAborted(reason = TurnAbortReason.NonMessageStop, rawStopReason = "end_turn")
            val legacyTypes = (AgentCommitType.entries - aborted.commitType).joinToString(", ") { "'${it.wireName}'" }
            db.transaction {
                rootAgent(1)
                put(1, aborted.commitType.wireName, 0, aborted.encodePayloadJson())
                AgentCommitsTable.deleteWhere { AgentCommitsTable.agentId eq 1 }
                exec(
                    """
                    ALTER TABLE agent_commits
                        DROP CONSTRAINT agent_commits_type_check,
                        ADD CONSTRAINT agent_commits_type_check CHECK (type IN ($legacyTypes))
                    """.trimIndent(),
                )
                put(1, "settings_snapshot", 0, settingsPayload("existing", "/workspace"))
            }
            assertEquals("23514", assertFailsWith<PostgresFailure> {
                db.transaction { put(1, aborted.commitType.wireName, 1, aborted.encodePayloadJson()) }
            }.sqlState)

            assertFailsWith<IllegalStateException> { ensureKodexPostgresSchema(db) }
            assertEquals("23514", assertFailsWith<PostgresFailure> {
                db.transaction { put(1, "unknown_commit", 2, "{}") }
            }.sqlState)
        }
    }

    test("startup refuses either legacy physical catalog before creating any objects") {
        val cases = listOf(
            "session_catalog_view" to "'session_catalog_view' is not a compatibility view",
            "acp_sessions" to "Retired legacy ACP relation 'acp_sessions' still exists",
        )
        for ((legacy, expectedMessage) in cases) {
            withIsolatedPostgresDatabase(initializeSchema = false) { db ->
                db.transaction {
                    exec("CREATE TABLE $legacy (id INTEGER)")
                    exec("INSERT INTO $legacy VALUES (7)")
                }
                val failure = assertFailsWith<IllegalStateException> { ensureKodexPostgresSchema(db) }
                assertTrue(failure.message.orEmpty().contains(expectedMessage), failure.message)
                db.transaction {
                    assertEquals(7, exec("SELECT id FROM $legacy") { rs -> check(rs.next()); rs.getInt(1) })
                    assertEquals(true, exec("SELECT to_regclass('sessions') IS NULL") { rs -> check(rs.next()); rs.getBoolean(1) })
                }
            }
        }
    }

    test("database enforces root-only membership, child-only completion and read-only compatibility") {
        withIsolatedPostgresDatabase { db ->
            db.transaction {
                rootAgent(1)
                exec("INSERT INTO agents (agent_id, root_agent_id, parent_agent_id, completed) VALUES (9, 1, 1, TRUE)")
            }
            fun reject(sql: String, state: String) =
                assertEquals(state, assertFailsWith<PostgresFailure> { db.transaction { exec(sql) } }.sqlState)
            reject("INSERT INTO sessions (root_agent_id, environment_id, runner_kind) VALUES (9, 'env', 'responses')", "23503")
            reject("INSERT INTO schedules (root_agent_id, description, created_at) VALUES (9, 'child', now())", "23503")
            reject("UPDATE agents SET completed = TRUE WHERE agent_id = 1", "23514")
            reject("UPDATE session_catalog_view SET name = 'forbidden' WHERE root_agent_id = 1", "55000")
            db.transaction { assertEquals(1, SessionCatalogViewTable.selectAll().single()[SessionCatalogViewTable.rootAgentId]) }
        }
    }

    test("catalog exact zero, latest settings, archive, revert, and child isolation semantics") {
        withIsolatedPostgresDatabase { db ->
            db.transaction {
                rootAgent(0)
                assertEquals(listOf(0, StorageTestDaemonId, null, null, null, null), catalog(0))

                val defaultPayload = """{"environmentId":"$StorageTestDaemonId","runner":{"type":"responses","model":"synthetic"}}"""
                val t2 = Instant.fromEpochSeconds(100, 999_000)
                put(0, "settings_snapshot", 2, defaultPayload, createdAt = t2)
                recomputeSessionCatalog(AgentId(0))
                assertEquals(listOf("", "."), catalog(0).subList(2, 4))
                assertNull(catalog(0)[4]) // created_at requires exact commit_index 0.
                assertEquals(t2, catalog(0)[5])

                val t0 = Instant.fromEpochSeconds(50, 123_000)
                val t15 = Instant.fromEpochSeconds(200, 456_000)
                put(0, "user_message", 0, "{}", createdAt = t0)
                put(0, "settings_snapshot", 12, settingsPayload("new", "/new"), createdAt = t2)
                put(0, "user_message", 15, "{}", createdAt = t15)
                recomputeSessionCatalog(AgentId(0))
                assertEquals(listOf(0, StorageTestDaemonId, "new", "/new", t0, t15), catalog(0))

                AgentCommitsTable.deleteWhere {
                    (agentId eq 0) and (commitIndex greaterEq 12)
                }
                recomputeSessionCatalog(AgentId(0))
                assertEquals(listOf(0, StorageTestDaemonId, "", ".", t0, t2), catalog(0))

                put(0, "assistant_message_final", 0, "{}", createdAt = t15)
                AgentsTable.insert {
                    it[agentId] = 100
                    it[rootAgentId] = 0
                    it[parentAgentId] = 0
                }
                put(100, "assistant_message_final", 0, "{}")
                put(100, "settings_snapshot", 20, settingsPayload("child", "/child"), createdAt = Instant.fromEpochSeconds(1000))
                recomputeSessionCatalog(AgentId(100))
                recomputeSessionCatalog(AgentId(0))
                assertEquals(listOf(0, StorageTestDaemonId, "", ".", t15, t2), catalog(0))
                assertTrue(
                    SessionCatalogViewTable
                        .selectAll()
                        .where { SessionCatalogViewTable.rootAgentId eq 100 }
                        .empty(),
                )
            }
        }
    }

    test("fork strict until, cascade delete, and monotonic agent_id sequence after root delete") {
        withIsolatedPostgresDatabase { db ->
            db.transaction {
                rootAgent(0)
                val t0 = Instant.fromEpochSeconds(10, 7_000)
                val t9 = Instant.fromEpochSeconds(11, 9_000)
                put(0, "settings_snapshot", 0, settingsPayload("original", "/old"), createdAt = t0)
                put(0, "settings_snapshot", 4, settingsPayload("forkable", "/kept"), createdAt = t0)
                put(0, "settings_snapshot", 9, settingsPayload("excluded", "/excluded"), createdAt = t9)

                rootAgent(1)
                AgentCommitsTable.insert(
                    AgentCommitsTable.select(
                        intLiteral(1),
                        AgentCommitsTable.commitIndex,
                        AgentCommitsTable.type,
                        AgentCommitsTable.createdAt,
                        AgentCommitsTable.payloadJson,
                    ).where { (AgentCommitsTable.agentId eq 0) and (AgentCommitsTable.commitIndex less 9) },
                    columns = listOf(
                        AgentCommitsTable.agentId,
                        AgentCommitsTable.commitIndex,
                        AgentCommitsTable.type,
                        AgentCommitsTable.createdAt,
                        AgentCommitsTable.payloadJson,
                    ),
                )
                recomputeSessionCatalog(AgentId(1))
                assertEquals(listOf("forkable", "/kept", t0, t0), catalog(1).subList(2, 6))

                AgentsTable.insert {
                    it[agentId] = 10
                    it[rootAgentId] = 0
                    it[parentAgentId] = 0
                }
                alignAgentIdSequenceForTest()
                AgentsTable.deleteWhere { agentId eq 0 }
                assertTrue(AgentsTable.selectAll().where { AgentsTable.agentId eq 10 }.empty())
                assertTrue(AgentCommitsTable.selectAll().where { AgentCommitsTable.agentId eq 0 }.empty())
                assertTrue(SessionCatalogViewTable.selectAll().where { SessionCatalogViewTable.rootAgentId eq 0 }.empty())

                val nextId = exec("SELECT nextval(pg_get_serial_sequence('agents', 'agent_id'))::integer") { rs ->
                    check(rs.next())
                    rs.getInt(1)
                }
                assertEquals(11, nextId)
            }
        }
    }

    test("startup validates missing indexes and constraints without silently repairing them") {
        val defaultPoolCfg = PostgresPoolConfig(poolName = "verify-defaults", maximumPoolSize = 6)
        assertEquals(6, defaultPoolCfg.minimumIdle)
        assertEquals(120_000L, defaultPoolCfg.keepaliveTimeMillis)

        withIsolatedPostgresDatabase(initializeSchema = false) { db ->
            assertEquals("true", db.appDataSource.dataSourceProperties.getProperty("reWriteBatchedInserts"))
            assertEquals("true", db.appDataSource.dataSourceProperties.getProperty("tcpKeepAlive"))
            assertEquals(120_000L, db.appDataSource.keepaliveTime)

            ensureKodexPostgresSchema(db)
            ensureKodexPostgresSchema(db)
            db.transaction { exec("DROP INDEX idx_schedules_root_agent_id") }
            val missingIndex = assertFailsWith<IllegalStateException> { ensureKodexPostgresSchema(db) }
            assertTrue(missingIndex.message.orEmpty().contains("idx_schedules_root_agent_id"))
            db.transaction { exec("ALTER TABLE sessions DROP CONSTRAINT sessions_runner_client_check") }
            val missingCheck = assertFailsWith<IllegalStateException> { ensureKodexPostgresSchema(db) }
            assertTrue(missingCheck.message.orEmpty().contains("sessions_runner_client_check"))
        }
    }
}
