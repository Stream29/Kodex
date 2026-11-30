package io.github.stream29.kodex.agentstorage.postgres

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import kotlinx.io.files.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

private fun PostgresSqlSession.rootAgent(id: Int) {
    execute("INSERT INTO agents(agent_id, root_agent_id, parent_agent_id) VALUES(?, ?, NULL)", listOf(id, id))
    execute("INSERT INTO session_catalog_view(root_agent_id) VALUES(?)", listOf(id))
}

private fun PostgresSqlSession.put(
    agent: Int,
    type: String,
    index: Int,
    payload: String,
    createdAt: Instant = Instant.fromEpochSeconds(0),
) {
    execute(
        "INSERT INTO agent_commits (agent_id, commit_index, type, created_at, payload_json) VALUES (?, ?, ?, ?, ?)",
        listOf(agent, index, type, createdAt, payload),
    )
}

private fun settingsPayload(name: String, cwd: String): String = OpenAiJsonCodec.encodeToString(
    KodexAgentSettings.serializer(),
    KodexAgentSettings(model = OpenAiModelId("synthetic"), name = name, cwd = Path(cwd)),
)

private fun PostgresSqlSession.catalog(id: Int): List<Any?> =
    query("SELECT root_agent_id, environment_id, name, cwd, created_at, updated_at FROM session_catalog_view WHERE root_agent_id = ?", listOf(id)).single()

val postgresSchemaTest by testSuite {
    test("live DDL, PG 17 TOAST LZ4 compression, native types, and SQLSTATE constraints") {
        withIsolatedPostgresDatabase { db ->
            requireEmptyKodexPostgresSchema(db)
            db.withConnection { conn ->
                val tables = conn.query(
                    """
                    SELECT c.relname FROM pg_catalog.pg_class AS c
                    JOIN pg_catalog.pg_namespace AS n ON n.oid = c.relnamespace
                    WHERE n.nspname = ? AND c.relkind = 'r'
                    """.trimIndent(),
                    listOf(db.config.schema),
                ).map { it[0] as String }.toSet()
                assertEquals(setOf("agents", "agent_commits", "session_catalog_view", "session_groups", "schedules"), tables)
                assertFalse("sessions" in tables)

                val compression = conn.query(
                    """
                    SELECT a.attcompression
                    FROM pg_catalog.pg_class AS c
                    JOIN pg_catalog.pg_namespace AS n ON n.oid = c.relnamespace
                    JOIN pg_catalog.pg_attribute AS a ON a.attrelid = c.oid
                    WHERE n.nspname = ? AND c.relname = 'agent_commits' AND a.attname = 'payload_json'
                    """.trimIndent(),
                    listOf(db.config.schema),
                ).single()[0].toString()
                assertEquals("l", compression, "payload_json must use PostgreSQL TOAST LZ4 compression ('l')")

                conn.rootAgent(0)
                assertEquals(listOf(listOf(1L, false)), conn.query("SELECT cache_nonce, completed FROM agents WHERE agent_id = 0"))

                val checkNonce = assertFailsWith<PostgresFailure> {
                    conn.execute("UPDATE agents SET cache_nonce = 0 WHERE agent_id = 0")
                }
                assertEquals(PostgresErrorKind.CheckViolation, checkNonce.kind)
                assertEquals("23514", checkNonce.sqlState)

                val checkNeg = assertFailsWith<PostgresFailure> { conn.rootAgent(-1) }
                assertEquals(PostgresErrorKind.CheckViolation, checkNeg.kind)

                val fkMissing = assertFailsWith<PostgresFailure> { conn.put(999, "user_message", 0, "{}") }
                assertEquals(PostgresErrorKind.ForeignKeyViolation, fkMissing.kind)
                assertEquals("23503", fkMissing.sqlState)

                for (retired in listOf("missing", "index", "timestamp", "token_count_response")) {
                    val invalidType = assertFailsWith<PostgresFailure> { conn.put(0, retired, 0, "{}") }
                    assertEquals(PostgresErrorKind.CheckViolation, invalidType.kind)
                }

                val negIndex = assertFailsWith<PostgresFailure> { conn.put(0, "user_message", -1, "{}") }
                assertEquals(PostgresErrorKind.CheckViolation, negIndex.kind)

                // Verify TOAST LZ4 compresses large payloads (including JSON containing escaped \u0000!).
                val largePayload = """{"text":"${"kodex-lz4-payload-".repeat(1024)}","nul":"\u0000"}"""
                conn.put(0, "user_message", 0, largePayload)
                val toastMethod = conn.query(
                    "SELECT pg_column_compression(payload_json), payload_json FROM agent_commits WHERE agent_id = 0 AND commit_index = 0",
                ).single()
                assertEquals("lz4", toastMethod[0])
                assertEquals(largePayload, toastMethod[1])

                val dupPk = assertFailsWith<PostgresFailure> { conn.put(0, "user_message", 0, "{}") }
                assertEquals(PostgresErrorKind.UniqueViolation, dupPk.kind)
                assertEquals("23505", dupPk.sqlState)

                val badChildRoot = assertFailsWith<PostgresFailure> {
                    conn.execute("INSERT INTO agents(agent_id, root_agent_id, parent_agent_id) VALUES(5, 0, NULL)")
                }
                assertEquals(PostgresErrorKind.CheckViolation, badChildRoot.kind)

                val badChildSelfRoot = assertFailsWith<PostgresFailure> {
                    conn.execute("INSERT INTO agents(agent_id, root_agent_id, parent_agent_id) VALUES(6, 6, 0)")
                }
                assertEquals(PostgresErrorKind.CheckViolation, badChildSelfRoot.kind)

                val badParentFk = assertFailsWith<PostgresFailure> {
                    conn.execute("INSERT INTO agents(agent_id, root_agent_id, parent_agent_id) VALUES(99, 0, 888)")
                }
                assertEquals(PostgresErrorKind.ForeignKeyViolation, badParentFk.kind)
            }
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
                db.transaction { tx ->
                    tx.execute("SET LOCAL statement_timeout = '50ms'")
                    tx.query("SELECT pg_sleep(2)")
                }
            }
            assertEquals(PostgresErrorKind.QueryCanceled, canceled.kind)
            assertEquals("57014", canceled.sqlState)

            // Real 55P03 LockNotAvailable via SELECT ... FOR UPDATE NOWAIT
            db.withConnection { it.rootAgent(0) }
            db.transaction { tx1 ->
                tx1.query("SELECT cache_nonce FROM agents WHERE agent_id = 0 FOR UPDATE")
                val lockFailure = assertFailsWith<PostgresFailure> {
                    db.transaction { tx2 ->
                        tx2.query("SELECT cache_nonce FROM agents WHERE agent_id = 0 FOR UPDATE NOWAIT")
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
            db.withConnection { it.rootAgent(0) }
            requireKodexPostgresSchema(db)
            assertFailsWith<IllegalStateException> { requireEmptyKodexPostgresSchema(db) }

            db.withConnection { it.execute("DROP TABLE session_groups") }
            assertFailsWith<IllegalStateException> { requireKodexPostgresSchema(db) }
        }
    }

    test("ensureKodexPostgresSchema idempotently upgrades legacy single-column session_groups and preserves read-only denial") {
        withIsolatedPostgresDatabaseSuspend(withReadOnlyPool = true) { db ->
            db.transaction { tx ->
                tx.execute("INSERT INTO agents(agent_id, root_agent_id, parent_agent_id) VALUES (1, 1, NULL), (2, 2, NULL), (3, 3, NULL)")
                tx.execute(
                    """
                    INSERT INTO session_catalog_view(root_agent_id, environment_id, name, cwd) VALUES
                        (1, 'env-a', 'Alpha Repo', '/workspace/repo'),
                        (2, 'env-b', 'Beta Repo', '/workspace/repo'),
                        (3, 'local', 'Unset Local', NULL)
                    """.trimIndent(),
                )
                // Simulate a legacy database whose session_groups lacked environment_id and merged /workspace/repo.
                tx.execute("DROP TABLE session_groups")
                tx.execute(
                    """
                    CREATE TABLE session_groups (
                        cwd_key TEXT PRIMARY KEY,
                        cwd TEXT UNIQUE,
                        group_nonce BIGINT NOT NULL DEFAULT 1 CHECK (group_nonce >= 1)
                    )
                    """.trimIndent(),
                )
                tx.execute("INSERT INTO session_groups (cwd_key, cwd, group_nonce) VALUES ('/workspace/repo', '/workspace/repo', 9), ('', NULL, 3)")
            }

            // Unmigrated legacy table must be rejected by requireKodexPostgresSchema
            assertFailsWith<IllegalStateException> { requireKodexPostgresSchema(db) }

            // ensureKodexPostgresSchema migrates legacy session_groups cleanly and repopulates per-(environment_id, cwd) rows
            ensureKodexPostgresSchema(db)
            // Calling ensureKodexPostgresSchema a second time is a clean idempotent no-op
            ensureKodexPostgresSchema(db)

            val migratedRows = db.withConnection { conn ->
                conn.query("SELECT environment_id, cwd_key, cwd, group_nonce FROM session_groups ORDER BY environment_id, cwd_key")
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
            db.withConnection { conn ->
                conn.rootAgent(0)
                assertEquals(listOf(0, DefaultSessionEnvironmentId, null, null, null, null), conn.catalog(0))

                val defaultPayload = """{"model":"synthetic"}"""
                val t2 = Instant.fromEpochSeconds(100, 999_000)
                conn.put(0, "settings_snapshot", 2, defaultPayload, createdAt = t2)
                conn.recomputeSessionCatalog(AgentId(0))
                assertEquals(listOf("", "."), conn.catalog(0).subList(2, 4))
                assertNull(conn.catalog(0)[4]) // created_at requires exact commit_index 0.
                assertEquals(t2, conn.catalog(0)[5])

                val t0 = Instant.fromEpochSeconds(50, 123_000)
                val t15 = Instant.fromEpochSeconds(200, 456_000)
                conn.put(0, "user_message", 0, "{}", createdAt = t0)
                conn.put(0, "settings_snapshot", 12, settingsPayload("new", "/new"), createdAt = t2)
                conn.put(0, "user_message", 15, "{}", createdAt = t15)
                conn.recomputeSessionCatalog(AgentId(0))
                assertEquals(listOf(0, DefaultSessionEnvironmentId, "new", "/new", t0, t15), conn.catalog(0))

                conn.execute("DELETE FROM agent_commits WHERE agent_id = 0 AND commit_index >= 12")
                conn.recomputeSessionCatalog(AgentId(0))
                assertEquals(listOf(0, DefaultSessionEnvironmentId, "", ".", t0, t2), conn.catalog(0))

                conn.put(0, "assistant_message_final", 0, "{}", createdAt = t15)
                conn.execute("INSERT INTO agents(agent_id, root_agent_id, parent_agent_id) VALUES(100, 0, 0)")
                conn.put(100, "assistant_message_final", 0, "{}")
                conn.put(100, "settings_snapshot", 20, settingsPayload("child", "/child"), createdAt = Instant.fromEpochSeconds(1000))
                conn.recomputeSessionCatalog(AgentId(100))
                conn.recomputeSessionCatalog(AgentId(0))
                assertEquals(listOf(0, DefaultSessionEnvironmentId, "", ".", t15, t2), conn.catalog(0))
                assertTrue(conn.query("SELECT * FROM session_catalog_view WHERE root_agent_id = 100").isEmpty())
            }
        }
    }

    test("fork strict until, cascade delete, and monotonic agent_id sequence after root delete") {
        withIsolatedPostgresDatabase { db ->
            db.transaction { tx ->
                tx.rootAgent(0)
                val t0 = Instant.fromEpochSeconds(10, 7_000)
                val t9 = Instant.fromEpochSeconds(11, 9_000)
                tx.put(0, "settings_snapshot", 0, settingsPayload("original", "/old"), createdAt = t0)
                tx.put(0, "settings_snapshot", 4, settingsPayload("forkable", "/kept"), createdAt = t0)
                tx.put(0, "settings_snapshot", 9, settingsPayload("excluded", "/excluded"), createdAt = t9)

                tx.rootAgent(1)
                tx.execute(
                    """
                    INSERT INTO agent_commits (agent_id, commit_index, type, created_at, payload_json)
                    SELECT 1, commit_index, type, created_at, payload_json
                    FROM agent_commits WHERE agent_id = 0 AND commit_index < 9
                    """.trimIndent(),
                )
                tx.recomputeSessionCatalog(AgentId(1))
                assertEquals(listOf("forkable", "/kept", t0, t0), tx.catalog(1).subList(2, 6))

                tx.execute("INSERT INTO agents(agent_id, root_agent_id, parent_agent_id) VALUES(10, 0, 0)")
                tx.alignAgentIdSequence()
                tx.execute("DELETE FROM agents WHERE agent_id = 0")
                assertTrue(tx.query("SELECT * FROM agents WHERE agent_id = 10").isEmpty())
                assertTrue(tx.query("SELECT * FROM agent_commits WHERE agent_id = 0").isEmpty())
                assertTrue(tx.query("SELECT * FROM session_catalog_view WHERE root_agent_id = 0").isEmpty())

                val nextId = (tx.query("SELECT nextval(pg_get_serial_sequence('agents', 'agent_id'))::integer").single()[0] as Number).toInt()
                assertEquals(11, nextId)
            }
        }
    }
}
