package io.github.stream29.kodex.agentstorage.postgres

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserAnswer
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.encodePayloadJson
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.awaitevent.AwaitEventInput
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlinx.io.files.Path
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.VarCharColumnType
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.intLiteral
import org.jetbrains.exposed.v1.core.less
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
    SessionCatalogViewTable.insert {
        it[rootAgentId] = id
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
    KodexAgentSettings(model = OpenAiModelId("synthetic"), name = name, cwd = Path(cwd)),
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

val postgresSchemaTest by testSuite {
    test("live DDL, PG 17 TOAST LZ4 compression, native types, and SQLSTATE constraints") {
        withIsolatedPostgresDatabase { db ->
            requireEmptyKodexPostgresSchema(db)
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
                    "session_catalog_view",
                    "session_groups",
                    "schedules",
                    "pending_ask_user_deliveries",
                    "agent_await_deadlines",
                ),
                tables,
            )
            assertFalse("sessions" in tables)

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

    test("schema verification rejects duplicate init, missing objects, and non-empty tables") {
        withIsolatedPostgresDatabase { db ->
            assertFailsWith<IllegalStateException> { initializeKodexPostgresSchema(db) }
            db.transaction { rootAgent(0) }
            requireKodexPostgresSchema(db)
            assertFailsWith<IllegalStateException> { requireEmptyKodexPostgresSchema(db) }

            db.transaction { exec("DROP TABLE session_groups") }
            assertFailsWith<IllegalStateException> { requireKodexPostgresSchema(db) }
        }
    }

    test("ensureKodexPostgresSchema idempotently upgrades legacy single-column session_groups and preserves read-only denial") {
        withIsolatedPostgresDatabaseSuspend(withReadOnlyPool = true) { db ->
            db.transaction {
                for (id in listOf(1, 2, 3)) {
                    AgentsTable.insert {
                        it[agentId] = id
                        it[rootAgentId] = id
                        it[parentAgentId] = null
                    }
                }
                SessionCatalogViewTable.insert {
                    it[rootAgentId] = 1
                    it[environmentId] = "env-a"
                    it[name] = "Alpha Repo"
                    it[cwd] = "/workspace/repo"
                }
                SessionCatalogViewTable.insert {
                    it[rootAgentId] = 2
                    it[environmentId] = "env-b"
                    it[name] = "Beta Repo"
                    it[cwd] = "/workspace/repo"
                }
                SessionCatalogViewTable.insert {
                    it[rootAgentId] = 3
                    it[environmentId] = "local"
                    it[name] = "Unset Local"
                    it[cwd] = null
                }
                // Simulate a legacy database whose session_groups lacked environment_id and merged /workspace/repo.
                exec("DROP TABLE session_groups")
                exec(
                    """
                    CREATE TABLE session_groups (
                        cwd_key TEXT PRIMARY KEY,
                        cwd TEXT UNIQUE,
                        group_nonce BIGINT NOT NULL DEFAULT 1 CHECK (group_nonce >= 1)
                    )
                    """.trimIndent(),
                )
                exec("INSERT INTO session_groups (cwd_key, cwd, group_nonce) VALUES ('/workspace/repo', '/workspace/repo', 9), ('', NULL, 3)")
            }

            // Unmigrated legacy table must be rejected by requireKodexPostgresSchema
            assertFailsWith<IllegalStateException> { requireKodexPostgresSchema(db) }

            // ensureKodexPostgresSchema migrates legacy session_groups cleanly and repopulates per-(environment_id, cwd) rows
            ensureKodexPostgresSchema(db)
            // Calling ensureKodexPostgresSchema a second time is a clean idempotent no-op
            ensureKodexPostgresSchema(db)

            val migratedRows = db.transaction {
                SessionGroupsTable
                    .selectAll()
                    .orderBy(
                        SessionGroupsTable.environmentId to SortOrder.ASC,
                        SessionGroupsTable.cwdKey to SortOrder.ASC,
                    )
                    .map { row ->
                        listOf(
                            row[SessionGroupsTable.environmentId],
                            row[SessionGroupsTable.cwdKey],
                            row[SessionGroupsTable.cwd],
                            row[SessionGroupsTable.groupNonce],
                        )
                    }
            }
            assertEquals(
                listOf(
                    listOf("env-a", "p:/workspace/repo", "/workspace/repo", 1L),
                    listOf("env-b", "p:/workspace/repo", "/workspace/repo", 1L),
                    listOf("local", "null", null, 1L),
                ),
                migratedRows,
            )

            // Recreated session_groups remains private and denied to kodex_sql_ro
            val sqlEngine = PostgresAgentSql(db)
            assertEquals(PostgresAgentSqlError.DENIED, sqlEngine.query("SELECT * FROM session_groups").error?.code)
        }
    }

    test("catalog exact zero, latest settings, archive, revert, and child isolation semantics") {
        withIsolatedPostgresDatabase { db ->
            db.transaction {
                rootAgent(0)
                assertEquals(listOf(0, DefaultSessionEnvironmentId, null, null, null, null), catalog(0))

                val defaultPayload = """{"model":"synthetic"}"""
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
                assertEquals(listOf(0, DefaultSessionEnvironmentId, "new", "/new", t0, t15), catalog(0))

                AgentCommitsTable.deleteWhere {
                    (agentId eq 0) and (commitIndex greaterEq 12)
                }
                recomputeSessionCatalog(AgentId(0))
                assertEquals(listOf(0, DefaultSessionEnvironmentId, "", ".", t0, t2), catalog(0))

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
                assertEquals(listOf(0, DefaultSessionEnvironmentId, "", ".", t15, t2), catalog(0))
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
                alignAgentIdSequence()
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

    test("ensureKodexPostgresSchema backfills missing projection tables from agent_commits, revokes kodex_sql_ro, and configures HikariCP/pgjdbc") {
        // Verify default HikariCP fixed-size pool + keepalive + pgjdbc reWriteBatchedInserts & tcpKeepAlive.
        val defaultPoolCfg = PostgresPoolConfig(poolName = "verify-defaults", maximumPoolSize = 6)
        assertEquals(6, defaultPoolCfg.minimumIdle)
        assertEquals(120_000L, defaultPoolCfg.keepaliveTimeMillis)

        withIsolatedPostgresDatabaseSuspend(withReadOnlyPool = true) { db ->
            assertEquals("true", db.appDataSource.dataSourceProperties.getProperty("reWriteBatchedInserts"))
            assertEquals("true", db.appDataSource.dataSourceProperties.getProperty("tcpKeepAlive"))
            assertEquals(120_000L, db.appDataSource.keepaliveTime)

            val q1 = RequestUserInputArgs(
                questions = listOf(RequestUserInputQuestion(id = "q1", header = "H1", question = "Proceed?")),
            )
            val q2 = RequestUserInputArgs(
                questions = listOf(RequestUserInputQuestion(id = "q2", header = "H2", question = "Deploy?")),
            )
            val resp1 = RequestUserInputResponse(answers = mapOf("q1" to RequestUserInputAnswer(listOf("yes"))))
            val resp2 = RequestUserInputResponse(answers = mapOf("q2" to RequestUserInputAnswer(listOf("ship"))))
            val t0 = Instant.parse("2026-12-01T10:00:00Z")
            val deadlineAt = Instant.parse("2026-12-01T10:05:00Z")
            val entry1 = AskUserEntry(AskId(1), q1, AskUserAnswer(resp1, t0), t0)
            val entry2 = AskUserEntry(AskId(2), q2, AskUserAnswer(resp2, t0), t0)

            db.transaction {
                rootAgent(7)
                // Simulate a pre-10-03 database that lacked pending_ask_user_deliveries, agent_await_deadlines, and idx_agents_roots.
                exec("DROP TABLE pending_ask_user_deliveries")
                exec("DROP TABLE agent_await_deadlines")
                exec("DROP INDEX idx_agents_roots")

                put(7, "settings_snapshot", 0, settingsPayload("legacy", "/legacy"), t0)
                put(7, "ask_user_snapshot", 1, AskUserSnapshot(listOf(entry1, entry2)).encodePayloadJson(OpenAiJsonCodec), t0)
                put(7, "event_ask_user", 2, StableAskUserEvent(AskId(1), q1, resp1).encodePayloadJson(OpenAiJsonCodec), t0)
                put(
                    7,
                    "unstable_snapshot",
                    3,
                    UnstableSnapshot(
                        listOf(
                            PendingAwait(
                                callId = "legacy-await",
                                arguments = AwaitEventArguments(
                                    listOf(AwaitEventInput.Timeout(300_000L)),
                                    name = "wait",
                                ),
                                timeoutAt = deadlineAt,
                                armedForAgentId = AgentId(7),
                            ),
                        ),
                    ).encodePayloadJson(OpenAiJsonCodec),
                    t0,
                )
            }

            assertFailsWith<IllegalStateException> { requireKodexPostgresSchema(db) }

            // Upgrade & backfill!
            ensureKodexPostgresSchema(db)
            requireKodexPostgresSchema(db)

            val storage = PostgresAgentStorage.open(db, AgentId(7))
            assertEquals(
                listOf( io.github.stream29.kodex.agentstorage.contract.UndeliveredAskUserAnswer(AgentId(7), entry2) ),
                storage.listUndeliveredAskUserAnswers(),
            )
            assertEquals(
                listOf(
                    StoredAgentAwaitDeadline(
                        agentId = AgentId(7),
                        snapshotCommitIndex = 3,
                        callId = "legacy-await",
                        deadline = deadlineAt,
                    ),
                ),
                db.transaction { queryAllAgentAwaitDeadlines() },
            )

            // Both recreated projection tables must be strictly DENIED to kodex_sql_ro!
            val sqlEngine = PostgresAgentSql(db)
            assertEquals(
                PostgresAgentSqlError.DENIED,
                sqlEngine.query("SELECT * FROM pending_ask_user_deliveries").error?.code,
            )
            assertEquals(
                PostgresAgentSqlError.DENIED,
                sqlEngine.query("SELECT * FROM agent_await_deadlines").error?.code,
            )
        }
    }
}
