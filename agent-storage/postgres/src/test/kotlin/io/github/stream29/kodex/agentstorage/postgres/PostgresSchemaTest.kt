package io.github.stream29.kodex.agentstorage.postgres

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ExecutionFrontierKind
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTurnAborted
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.TurnAbortReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.encodePayloadJson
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
    insertTestAgent(id)
    insertTestSession(id)
}

private fun JdbcTransaction.put(
    agent: Int,
    type: String,
    index: Int,
    payload: String,
    createdAt: Instant = Instant.fromEpochSeconds(0),
    ordinal: Int = 0,
) {
    AgentCommitsTable.insert {
        it[agentId] = agent
        it[commitIndex] = index
        it[AgentCommitsTable.ordinal] = ordinal
        it[AgentCommitsTable.type] = type
        it[AgentCommitsTable.createdAt] = createdAt
        it[payloadJson] = payload
    }
}

private fun settingsPayload(name: String, cwd: String): String = OpenAiJsonCodec.encodeToString(
    KodexAgentSettings.serializer(),
    KodexAgentSettings(
        cwd = AgentCwd(StorageTestDaemonId, cwd),
        name = name,
        runner = AgentRunnerSettings.Responses(StorageTestProvider),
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
                row[SessionCatalogViewTable.cwdEnvironment],
                row[SessionCatalogViewTable.name],
                row[SessionCatalogViewTable.cwdPath],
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
                    "schema_version",
                    "agent_commits",
                    "acp_client_configs",
                ) + CorePrivateTables,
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
                val agentRow = AgentsTable.select(
                    AgentsTable.cacheNonce,
                    AgentsTable.completionStatus,
                    AgentsTable.completionEpoch,
                    AgentsTable.turnClock,
                    AgentsTable.stoppedThrough,
                    AgentsTable.activeLeaseId,
                    AgentsTable.frontierKind,
                    AgentsTable.lastErrorTurnClock,
                    AgentsTable.hasPendingAsk,
                )
                    .where { AgentsTable.agentId eq 0 }
                    .single()
                assertEquals(1L, agentRow[AgentsTable.cacheNonce])
                assertEquals(null, agentRow[AgentsTable.completionStatus])
                assertEquals(0L, agentRow[AgentsTable.completionEpoch])
                assertEquals(0L, agentRow[AgentsTable.turnClock])
                assertEquals(0L, agentRow[AgentsTable.stoppedThrough])
                assertNull(agentRow[AgentsTable.activeLeaseId])
                assertEquals(ExecutionFrontierKind.Empty.wireName, agentRow[AgentsTable.frontierKind])
                assertNull(agentRow[AgentsTable.lastErrorTurnClock])
                assertFalse(agentRow[AgentsTable.hasPendingAsk])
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

            assertEquals("23514", assertFailsWith<PostgresFailure> {
                db.transaction { exec("UPDATE agents SET turn_clock = -1 WHERE agent_id = 0") }
            }.sqlState)

            assertEquals("23514", assertFailsWith<PostgresFailure> {
                db.transaction { exec("UPDATE agents SET frontier_kind = 'bogus_frontier' WHERE agent_id = 0") }
            }.sqlState)

            assertEquals("23514", assertFailsWith<PostgresFailure> {
                db.transaction { exec("UPDATE agents SET last_error_turn_clock = 0 WHERE agent_id = 0") }
            }.sqlState)

            assertEquals("23514", assertFailsWith<PostgresFailure> {
                db.transaction { exec("UPDATE agents SET frontier_kind = 'error', last_error_turn_clock = 1 WHERE agent_id = 0") }
            }.sqlState)

            db.transaction {
                exec("UPDATE agents SET frontier_kind = 'error', last_error_turn_clock = 0 WHERE agent_id = 0")
                val row = SessionCatalogViewTable.selectAll().where { SessionCatalogViewTable.rootAgentId eq 0 }.single()
                assertTrue(row[SessionCatalogViewTable.frontierIsError])
                assertEquals("active", row[SessionCatalogViewTable.sessionLifecycle])
                assertNull(row[SessionCatalogViewTable.archivedAt])
                exec("UPDATE agents SET frontier_kind = 'empty', last_error_turn_clock = NULL WHERE agent_id = 0")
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
                    insertTestAgent(5, root = 0)
                }
            }
            assertEquals(PostgresErrorKind.CheckViolation, badChildRoot.kind)

            val badChildSelfRoot = assertFailsWith<PostgresFailure> {
                db.transaction {
                    insertTestAgent(6, parent = 0)
                }
            }
            assertEquals(PostgresErrorKind.CheckViolation, badChildSelfRoot.kind)

            val badParentFk = assertFailsWith<PostgresFailure> {
                db.transaction {
                    insertTestAgent(99, root = 0, parent = 888)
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

            db.transaction { exec("DROP TABLE schedules CASCADE") }
            assertFailsWith<IllegalStateException> { requireKodexPostgresSchema(db) }
        }
    }

    test("v7 does not hard-code commit types and rejects a reintroduced v6 type check") {
        withIsolatedPostgresDatabase { db ->
            val aborted = StableTurnAborted(reason = TurnAbortReason.NonMessageStop, rawStopReason = "end_turn")
            val legacyTypes = (AgentCommitType.entries - aborted.commitType).joinToString(", ") { "'${it.wireName}'" }
            db.transaction {
                rootAgent(1)
                put(1, aborted.commitType.wireName, 0, aborted.encodePayloadJson())
                put(1, "a_future_wire_type", 1, "{}")
                AgentCommitsTable.deleteWhere { AgentCommitsTable.agentId eq 1 }
                exec(
                    """
                    ALTER TABLE agent_commits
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

    test("outbox tables revoke PUBLIC defaults and are inaccessible to the SQL role") {
        withIsolatedPostgresDatabase(initializeSchema = false, withReadOnlyPool = true) { db ->
            val role = readPgTestEnv().roCredentials.username
            db.transaction { exec("ALTER DEFAULT PRIVILEGES IN SCHEMA ${quotePostgresIdentifier(db.config.schema)} GRANT SELECT ON TABLES TO PUBLIC") }
            initializeKodexPostgresSchema(db)
            grantReadOnlySqlRole(db, role, enforceReadOnlyRole = false)
            db.readOnlyDataSource!!.connection.use { connection ->
                connection.createStatement().use { stmt ->
                    val rejected = assertFailsWith<java.sql.SQLException> { stmt.executeQuery("SELECT * FROM pg_wakeup_outbox").close() }
                    assertEquals("42501", rejected.sqlState)
                }
                connection.rollback()
                connection.createStatement().use { stmt ->
                    stmt.executeQuery("SELECT * FROM agent_timeline_preview_view").use { assertFalse(it.next()) }
                }
            }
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
                insertTestAgent(9, 1, 1)
                exec("UPDATE agents SET completion_status = 'success' WHERE agent_id = 9")
            }
            fun reject(sql: String, state: String) =
                assertEquals(state, assertFailsWith<PostgresFailure> { db.transaction { exec(sql) } }.sqlState)
            reject("INSERT INTO sessions (root_agent_id) VALUES (9)", "23503")
            reject("INSERT INTO schedules (root_agent_id, description, created_at) VALUES (9, 'child', now())", "23503")
            reject("UPDATE agents SET completion_status = 'success' WHERE agent_id = 1", "23514")
            reject("UPDATE agents SET completion_status = 'failure' WHERE agent_id = 1", "23514")
            reject("UPDATE agents SET completion_status = 'unknown' WHERE agent_id = 9", "23514")
            reject("UPDATE agents SET cwd_environment = E' \\t' WHERE agent_id = 1", "23514")
            reject("UPDATE agents SET cwd_path = '' WHERE agent_id = 1", "23514")
            reject("UPDATE agents SET provider_config = '{}' WHERE agent_id = 1", "23514")
            reject("""UPDATE agents SET provider_config = '{"type":"acp"}' WHERE agent_id = 1""", "23514")
            reject("""UPDATE agents SET provider_config = '{"type":"acp","clientConfigId":"  "}' WHERE agent_id = 1""", "23514")
            reject("UPDATE session_catalog_view SET name = 'forbidden' WHERE root_agent_id = 1", "55000")
            db.transaction {
                val catalogRow = SessionCatalogViewTable.selectAll().single().toPostgresSessionCatalogRow()
                assertEquals(AgentId(1), catalogRow.rootAgentId)
                assertEquals(SessionLifecycle.Active, catalogRow.lifecycle)
                assertFalse(catalogRow.hasError)
            }
        }
    }

    test("catalog exact zero, latest settings, archive, revert, and child isolation semantics") {
        withIsolatedPostgresDatabase { db ->
            db.transaction {
                rootAgent(0)
                assertEquals(listOf(0, StorageTestDaemonId, null, ".", null, null), catalog(0))

                val defaultPayload = """{"cwd":{"environmentId":"$StorageTestDaemonId","path":"."},"runner":{"type":"responses","providerConfig":{"model":"synthetic","providerId":"${StorageTestProvider.providerId}"}}}"""
                val t2 = Instant.fromEpochSeconds(100, 999_000)
                put(0, "settings_snapshot", 2, defaultPayload, createdAt = t2)
                recomputeAgentExecution(AgentId(0), isRoot = true)
                assertEquals(listOf(null, "."), catalog(0).subList(2, 4))
                exec("UPDATE sessions SET name = 'independent title' WHERE root_agent_id = 0")
                assertNull(catalog(0)[4]) // created_at requires exact commit_index 0.
                assertEquals(t2, catalog(0)[5])

                val t0 = Instant.fromEpochSeconds(50, 123_000)
                val t15 = Instant.fromEpochSeconds(200, 456_000)
                put(0, "user_message", 0, "{}", createdAt = t0)
                put(0, "settings_snapshot", 12, settingsPayload("new", "/new"), createdAt = t2)
                put(0, "user_message", 15, "{}", createdAt = t15)
                recomputeAgentExecution(AgentId(0), isRoot = true)
                assertEquals(listOf(0, StorageTestDaemonId, "independent title", "/new", t0, t15), catalog(0))

                AgentCommitsTable.deleteWhere {
                    (agentId eq 0) and (commitIndex greaterEq 12)
                }
                recomputeAgentExecution(AgentId(0), isRoot = true)
                assertEquals(listOf(0, StorageTestDaemonId, "independent title", ".", t0, t2), catalog(0))

                put(0, "assistant_message_final", 0, "{}", createdAt = t15, ordinal = 1)
                insertTestAgent(100, 0, 0)
                put(100, "assistant_message_final", 0, "{}")
                put(100, "settings_snapshot", 20, settingsPayload("child", "/child"), createdAt = Instant.fromEpochSeconds(1000))
                recomputeAgentExecution(AgentId(100), isRoot = false)
                recomputeAgentExecution(AgentId(0), isRoot = true)
                assertEquals(listOf(0, StorageTestDaemonId, "independent title", ".", t0, t2), catalog(0))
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
                put(0, "user_message", 4, "{}", createdAt = t0, ordinal = 1)
                put(0, "settings_snapshot", 9, settingsPayload("excluded", "/excluded"), createdAt = t9)

                rootAgent(1)
                AgentCommitsTable.insert(
                    AgentCommitsTable.select(
                        intLiteral(1),
                        AgentCommitsTable.commitIndex,
                        AgentCommitsTable.ordinal,
                        AgentCommitsTable.type,
                        AgentCommitsTable.createdAt,
                        AgentCommitsTable.payloadJson,
                    ).where { (AgentCommitsTable.agentId eq 0) and (AgentCommitsTable.commitIndex less 9) },
                    columns = listOf(
                        AgentCommitsTable.agentId,
                        AgentCommitsTable.commitIndex,
                        AgentCommitsTable.ordinal,
                        AgentCommitsTable.type,
                        AgentCommitsTable.createdAt,
                        AgentCommitsTable.payloadJson,
                    ),
                )
                recomputeAgentExecution(AgentId(1), isRoot = true)
                assertEquals(listOf(null, "/kept", t0, t0), catalog(1).subList(2, 6))
                assertEquals(3, AgentCommitsTable.selectAll().where { AgentCommitsTable.agentId eq 1 }.map { it[AgentCommitsTable.id] }.distinct().size)

                insertTestAgent(10, 0, 0)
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
            db.transaction { exec("DROP INDEX idx_sessions_unarchived_updated") }
            val missingUnarchivedIndex = assertFailsWith<IllegalStateException> { ensureKodexPostgresSchema(db) }
            assertTrue(missingUnarchivedIndex.message.orEmpty().contains("idx_sessions_unarchived_updated"))
            db.transaction { exec("DROP INDEX idx_agents_acp_client_config") }
            val missingIndex = assertFailsWith<IllegalStateException> { ensureKodexPostgresSchema(db) }
            assertTrue(missingIndex.message.orEmpty().contains("idx_agents_acp_client_config"))
            db.transaction { exec("ALTER TABLE agents DROP CONSTRAINT agents_provider_config_check") }
            val missingCheck = assertFailsWith<IllegalStateException> { ensureKodexPostgresSchema(db) }
            assertTrue(missingCheck.message.orEmpty().contains("agents_provider_config_check"))
            db.transaction { exec("ALTER TABLE agents DROP CONSTRAINT agents_last_error_turn_clock_check") }
            val missingErrorClockCheck = assertFailsWith<IllegalStateException> { ensureKodexPostgresSchema(db) }
            assertTrue(missingErrorClockCheck.message.orEmpty().contains("agents_last_error_turn_clock_check"))
            db.transaction { exec("ALTER TABLE agents DROP CONSTRAINT agents_root_no_completion_check") }
            val missingRootCompletionCheck = assertFailsWith<IllegalStateException> { ensureKodexPostgresSchema(db) }
            assertTrue(missingRootCompletionCheck.message.orEmpty().contains("agents_root_no_completion_check"))
        }
    }

    test("v11 fresh cloud schema keeps settings absent, checks protocol credentials and accepts nullable OAuth states") {
        withIsolatedPostgresDatabase { db ->
            db.transaction {
                assertEquals(true, exec("SELECT NOT EXISTS (SELECT FROM cloud_settings)") { rs -> check(rs.next()); rs.getBoolean(1) })
                exec("INSERT INTO cloud_settings (singleton_key, backend_json, frontend_json, updated_at) VALUES (1, '{}', '{}', now())")
                assertEquals(1L, exec("SELECT revision FROM cloud_settings") { rs -> check(rs.next()); rs.getLong(1) })
                exec(
                    """INSERT INTO cloud_environments (environment_id, display_name, os_platform, hostname, created_at)
                       VALUES ('env', 'host', 'Linux', 'host', now())""",
                )
                assertEquals(0L, exec("SELECT next_connection_generation FROM cloud_environments") { rs -> check(rs.next()); rs.getLong(1) })
                exec(
                    """INSERT INTO cloud_providers
                       (id, label, protocol, capabilities_json, compaction_strategy_json, base_url, api_key, created_at, updated_at)
                       VALUES ('ds', 'ds', 'deepseek_responses', '[]', '{}', 'https://example.org', 'synthetic', now(), now())""",
                )
                exec(
                    """INSERT INTO cloud_oauth_attempts (attempt_id, target_json, context_json, status, expires_at, updated_at)
                       VALUES ('a', '{}', '{}', 'PENDING', now(), now()), ('b', '{}', '{}', 'PENDING', now(), now())""",
                )
            }
            for (sql in listOf(
                "UPDATE cloud_settings SET revision = 0",
                "UPDATE cloud_environments SET next_connection_generation = -1",
                "UPDATE cloud_providers SET protocol = 'chatgpt_oauth'",
                "UPDATE cloud_providers SET api_key = NULL",
            )) {
                assertEquals("23514", assertFailsWith<PostgresFailure> { db.transaction { exec(sql) } }.sqlState, sql)
            }
            assertEquals("23505", assertFailsWith<PostgresFailure> {
                db.transaction { exec("UPDATE cloud_oauth_attempts SET state = 'same'") }
            }.sqlState)
        }
    }

    test("validate-only startup never initializes, upgrades, or repairs incomplete cloud schemas") {
        withIsolatedPostgresDatabase(initializeSchema = false) { db ->
            assertFailsWith<IllegalStateException> { requireKodexPostgresSchema(db) }
            initializeKodexPostgresSchema(db)
            db.transaction { exec("UPDATE schema_version SET version = 10") }
            assertTrue("v11" in assertFailsWith<IllegalStateException> { ensureKodexPostgresSchema(db) }.message.orEmpty())
            db.transaction {
                exec("UPDATE schema_version SET version = 11")
                exec("ALTER TABLE cloud_device_auth DROP CONSTRAINT cloud_device_auth_user_code_key")
            }
            val missing = assertFailsWith<IllegalStateException> { ensureKodexPostgresSchema(db) }
            assertTrue("UNIQUE (user_code)" in missing.message.orEmpty(), missing.message)
            db.transaction { exec("DROP TABLE cloud_passkey_challenges") }
            val incomplete = assertFailsWith<IllegalStateException> { requireKodexPostgresSchema(db) }
            assertTrue("cloud_passkey_challenges" in incomplete.message.orEmpty(), incomplete.message)
        }
    }

    test("v11 constraints, NO CYCLE sequences, and verifyReadOnlySqlRole strict privilege audit reject leaked grants") {
        withIsolatedPostgresDatabase(initializeSchema = false, withReadOnlyPool = true) { db ->
            val role = readPgTestEnv().roCredentials.username
            val schemaIdent = quotePostgresIdentifier(db.config.schema)
            val roleIdent = quotePostgresIdentifier(role)

            // Broad PUBLIC defaults prior to schema init must still be locked down by init + grantReadOnlySqlRole.
            db.transaction {
                exec("ALTER DEFAULT PRIVILEGES IN SCHEMA $schemaIdent GRANT SELECT ON TABLES TO PUBLIC")
                exec("ALTER DEFAULT PRIVILEGES IN SCHEMA $schemaIdent GRANT USAGE, SELECT ON SEQUENCES TO PUBLIC")
            }
            initializeKodexPostgresSchema(db)
            assertEquals(11, db.transaction {
                exec("SELECT version FROM schema_version WHERE singleton") { rs -> check(rs.next()); rs.getInt(1) }
            })
            assertTrue(canGrantReadOnlySqlRole(db, role, enforceReadOnlyRole = false))
            grantReadOnlySqlRole(db, role, enforceReadOnlyRole = false)
            verifyReadOnlySqlRole(db, role)

            // Verify all three independent NO CYCLE BIGINT sequences exist.
            val sequences = db.transaction {
                exec(
                    """
                    SELECT c.relname, s.seqcycle
                    FROM pg_catalog.pg_class c
                    JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
                    JOIN pg_catalog.pg_sequence s ON s.seqrelid = c.oid
                    WHERE n.nspname = ? AND c.relkind = 'S'
                      AND c.relname IN ('scheduler_ticket_seq', 'terminal_ref_seq', 'event_await_id_seq')
                    ORDER BY c.relname
                    """.trimIndent(),
                    listOf(VarCharColumnType() to db.config.schema),
                ) { rs ->
                    buildMap {
                        while (rs.next()) put(rs.getString(1), rs.getBoolean(2))
                    }
                }.orEmpty()
            }
            assertEquals(
                mapOf(
                    "event_await_id_seq" to false,
                    "scheduler_ticket_seq" to false,
                    "terminal_ref_seq" to false,
                ),
                sequences,
            )

            // Verify v10 CHECK constraints: agents_turn_barrier_check, dynamic_events_shape_check, event_interests_shape_check.
            db.transaction { rootAgent(1) }
            fun rejectCheck(sql: String) =
                assertEquals("23514", assertFailsWith<PostgresFailure> { db.transaction { exec(sql) } }.sqlState, sql)
            rejectCheck("UPDATE agents SET turn_clock = 1, stopped_through = 0, active_lease_id = NULL WHERE agent_id = 1")
            rejectCheck("UPDATE agents SET turn_clock = 1, stopped_through = 1, active_lease_id = 'lease-1' WHERE agent_id = 1")
            rejectCheck("UPDATE agents SET turn_clock = 2, stopped_through = 0, active_lease_id = 'lease-1' WHERE agent_id = 1")
            rejectCheck("UPDATE agents SET completion_epoch = -1 WHERE agent_id = 1")
            rejectCheck("INSERT INTO dynamic_events (event_id, payload_json, occurred_at, deadline) VALUES ('agent:1:stopped:1', '{}', NULL, now())")
            rejectCheck("INSERT INTO dynamic_events (event_id, payload_json) VALUES ('agent:1:stopped:1', '{}')")
            db.transaction {
                exec("""INSERT INTO dynamic_events (event_id, payload_json) VALUES ('terminal:running:exited', '{"dispatchTicket":"t"}')""")
            }
            for (binding in listOf("""{"attachmentGeneration":1}""", """{"invocationId":"inv"}""", """{"invocationId":"inv","attachmentGeneration":0.5}""")) {
                rejectCheck(
                    """INSERT INTO event_awaits (await_id,mode,principal,host_binding,agent_id,epoch,turn_clock,lease_id,prompt_seq,expires_at,attach_seq,attached_until)
                       VALUES (101,'acp','agent','$binding',1,1,1,'lease',1,now(),1,now())""",
                )
            }
            for (binding in listOf("{}", """{"invocationId":null}""", """{"invocationId":" "}""", """{"invocationId":1}""")) {
                rejectCheck(
                    """INSERT INTO event_awaits (await_id,mode,principal,host_binding,agent_id,epoch,ask_id,attach_seq,attached_until)
                       VALUES (102,'ask_creator','agent','$binding',1,1,1,1,now())""",
                )
            }
            rejectCheck("INSERT INTO dynamic_events (event_id, payload_json, occurred_at, deadline) VALUES ('agent:1:stopped:1', '{}', now(), now() - interval '1 second')")
            rejectCheck("INSERT INTO pg_wakeup_outbox (agent_id, command_id, payload_json, claim_token, created_at) VALUES (1, 'bad-claim', '{}', 'tok-only', now())")

            for (grantee in listOf(roleIdent, "PUBLIC")) {
                for ((table, privilege) in listOf("dynamic_events" to "SELECT(payload_json)", "agents" to "UPDATE(turn_clock)")) {
                    db.transaction { exec("GRANT $privilege ON TABLE $schemaIdent.$table TO $grantee") }
                    val err = assertFailsWith<IllegalStateException> { verifyReadOnlySqlRole(db, role) }
                    assertTrue(table in err.message.orEmpty() && "column" in err.message.orEmpty(), err.message)
                    if (grantee == "PUBLIC") assertTrue("PUBLIC" in err.message.orEmpty(), err.message)
                    db.transaction { exec("REVOKE $privilege ON TABLE $schemaIdent.$table FROM $grantee") }
                    verifyReadOnlySqlRole(db, role)
                }
            }

            // 1. Leaked private table SELECT to RO role -> verifyReadOnlySqlRole rejects startup.
            for (privateTable in CorePrivateTables + "schema_version") {
                val tbl = "$schemaIdent.${quotePostgresIdentifier(privateTable)}"
                db.transaction { exec("GRANT SELECT ON TABLE $tbl TO $roleIdent") }
                val err = assertFailsWith<IllegalStateException> { verifyReadOnlySqlRole(db, role) }
                assertTrue(privateTable in err.message.orEmpty(), err.message)
                db.transaction { exec("REVOKE SELECT ON TABLE $tbl FROM $roleIdent") }
            }
            verifyReadOnlySqlRole(db, role)

            // 2. Leaked private table SELECT to PUBLIC -> verifyReadOnlySqlRole rejects startup.
            db.transaction { exec("GRANT SELECT ON TABLE $schemaIdent.dynamic_events TO PUBLIC") }
            val publicTableErr = assertFailsWith<IllegalStateException> { verifyReadOnlySqlRole(db, role) }
            assertTrue("PUBLIC" in publicTableErr.message.orEmpty() && "dynamic_events" in publicTableErr.message.orEmpty(), publicTableErr.message)
            db.transaction { exec("REVOKE SELECT ON TABLE $schemaIdent.dynamic_events FROM PUBLIC") }
            verifyReadOnlySqlRole(db, role)

            // 3. Leaked sequence privilege to RO role or PUBLIC -> verifyReadOnlySqlRole rejects startup.
            for (seq in listOf("terminal_ref_seq", "event_await_id_seq", "scheduler_ticket_seq")) {
                db.transaction { exec("GRANT USAGE ON SEQUENCE $schemaIdent.$seq TO $roleIdent") }
                val seqErr = assertFailsWith<IllegalStateException> { verifyReadOnlySqlRole(db, role) }
                assertTrue(seq in seqErr.message.orEmpty(), seqErr.message)
                db.transaction { exec("REVOKE USAGE ON SEQUENCE $schemaIdent.$seq FROM $roleIdent") }
            }
            db.transaction { exec("GRANT SELECT ON SEQUENCE $schemaIdent.terminal_ref_seq TO PUBLIC") }
            val publicSeqErr = assertFailsWith<IllegalStateException> { verifyReadOnlySqlRole(db, role) }
            assertTrue("PUBLIC" in publicSeqErr.message.orEmpty() && "terminal_ref_seq" in publicSeqErr.message.orEmpty(), publicSeqErr.message)
            db.transaction { exec("REVOKE SELECT ON SEQUENCE $schemaIdent.terminal_ref_seq FROM PUBLIC") }
            verifyReadOnlySqlRole(db, role)

            // 4. Leaked CREATE on schema or write privilege on public relation -> rejected.
            db.transaction { exec("GRANT CREATE ON SCHEMA $schemaIdent TO $roleIdent") }
            val createErr = assertFailsWith<IllegalStateException> { verifyReadOnlySqlRole(db, role) }
            assertTrue("CREATE" in createErr.message.orEmpty(), createErr.message)
            db.transaction { exec("REVOKE CREATE ON SCHEMA $schemaIdent FROM $roleIdent") }

            db.transaction { exec("GRANT INSERT ON TABLE $schemaIdent.agents TO $roleIdent") }
            val writeErr = assertFailsWith<IllegalStateException> { verifyReadOnlySqlRole(db, role) }
            assertTrue("INSERT" in writeErr.message.orEmpty(), writeErr.message)
            db.transaction { exec("REVOKE INSERT ON TABLE $schemaIdent.agents FROM $roleIdent") }

            // PUBLIC access must be rejected even while the read-only role has its own grant.
            db.transaction { exec("GRANT SELECT ON TABLE $schemaIdent.session_catalog_view TO PUBLIC") }
            val publicViewErr = assertFailsWith<IllegalStateException> { verifyReadOnlySqlRole(db, role) }
            assertTrue(
                "PUBLIC" in publicViewErr.message.orEmpty() && "session_catalog_view" in publicViewErr.message.orEmpty(),
                publicViewErr.message,
            )
            grantReadOnlySqlRole(db, role, enforceReadOnlyRole = false)
            verifyReadOnlySqlRole(db, role)

            // Missing required SELECT on a public relation -> rejected.
            db.transaction { exec("REVOKE SELECT ON TABLE $schemaIdent.session_catalog_view FROM $roleIdent") }
            val missingErr = assertFailsWith<IllegalStateException> { verifyReadOnlySqlRole(db, role) }
            assertTrue("session_catalog_view" in missingErr.message.orEmpty(), missingErr.message)
            db.transaction { exec("GRANT SELECT ON TABLE $schemaIdent.session_catalog_view TO $roleIdent") }

            verifyReadOnlySqlRole(db, role)
        }
    }
}
