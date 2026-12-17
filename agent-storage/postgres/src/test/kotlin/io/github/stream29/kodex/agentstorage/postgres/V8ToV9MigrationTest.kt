package io.github.stream29.kodex.agentstorage.postgres

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuationInvalid
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.contract.ext.latestActiveContinuation
import io.github.stream29.kodex.agentstorage.contract.getCommitExact
import kotlinx.serialization.json.JsonPrimitive
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlin.time.toKotlinInstant
import java.time.OffsetDateTime

private fun PostgresDatabase.scalarLongV9(sql: String): Long =
    jdbcDataSource.connection.use { conn ->
        conn.createStatement().use { stmt ->
            stmt.executeQuery(sql).use { rows -> check(rows.next()); rows.getLong(1) }
        }
    }

val v8ToV9MigrationTest by testSuite {
    test("v8 to v9 migrates D5-1 lifecycles, clears all root completions, NUL-safely purges outbox, cleans dirty error tails without mutating updated_at, and matches sql schema") {
        withIsolatedPostgresDatabaseSuspend(initializeSchema = false, withReadOnlyPool = true) { db ->
            db.transaction { createV6Layout() }
            db.migrate(v6ToV7Migration)
            db.migrate(v7ToV8Migration)
            grantReadOnlySqlRole(db, readPgTestEnv().roCredentials.username, enforceReadOnlyRole = false)
            assertEquals(8L, db.scalarLongV9("SELECT version FROM schema_version"))

            val t1 = Instant.parse("2026-12-10T01:00:00Z")
            val t2 = Instant.parse("2026-12-10T02:00:00Z")
            val t5 = Instant.parse("2026-12-10T05:00:00Z")
            val steerNulWithMarker =
                """{"type":"steer","commandId":"steer-nul:6","targetEpoch":1,"events":[{"type":"user_message","content":[{"type":"input_text","text":"raw \u0000 payload and \"from_completion\": true"}]}]}"""
            val steerNulPlain =
                """{"type":"steer","commandId":"steer-nul-plain:6","targetEpoch":1,"events":[{"type":"user_message","content":[{"type":"input_text","text":"plain \u0000 steer"}]}]}"""

            db.transaction {
                for (root in listOf(1, 2, 3, 4, 5, 6, 9, 10)) {
                    insertTestAgent(root)
                    insertLegacySession(root)
                }
                insertTestAgent(7, root = 1, parent = 1)
                insertTestAgent(8, root = 3, parent = 3)

                exec("UPDATE sessions SET updated_at = '2026-12-10T01:00:00Z'::timestamptz WHERE root_agent_id = 1")
                exec("UPDATE sessions SET updated_at = '2026-12-10T02:00:00Z'::timestamptz WHERE root_agent_id = 2")
                exec("UPDATE sessions SET updated_at = '2026-12-10T05:00:00Z'::timestamptz WHERE root_agent_id = 5")

                // 1: v8 'success' root WITH schedule -> Scheduled, completion_status cleared
                exec("UPDATE agents SET completion_status = 'success' WHERE agent_id = 1")
                exec("INSERT INTO schedules (root_agent_id, trigger_at, description, created_at) VALUES (1, '2030-01-01T00:00:00Z', 'daily', now())")
                exec("""INSERT INTO agent_commits (agent_id, commit_index, ordinal, type, created_at, payload_json) VALUES (1, 0, 0, 'assistant_message_final', now(), '{"type":"assistant_message","content":[{"type":"output_text","text":"done"}],"phase":"final_answer"}')""")

                // 2: v8 'success' root WITHOUT schedule -> Archived, completion_status cleared
                exec("UPDATE agents SET completion_status = 'success' WHERE agent_id = 2")
                exec("""INSERT INTO agent_commits (agent_id, commit_index, ordinal, type, created_at, payload_json) VALUES (2, 0, 0, 'assistant_message_final', now(), '{"type":"assistant_message","content":[{"type":"output_text","text":"done"}],"phase":"final_answer"}')""")

                // 3: v8 'failure' root with error frontier followed by cancelled ask_user_snapshot tail -> unarchived, completion_status cleared
                exec("UPDATE agents SET completion_status = 'failure' WHERE agent_id = 3")
                exec("""INSERT INTO agent_commits (agent_id, commit_index, ordinal, type, created_at, payload_json) VALUES
                    (3, 0, 0, 'user_message', now(), '{"type":"user_message","content":[{"type":"input_text","text":"hi"}]}'),
                    (3, 1, 0, 'error', now(), '{"message":"provider timeout"}'),
                    (3, 2, 0, 'ask_user_snapshot', now(), '[{"ask_id":1,"questions":{"questions":[{"id":"q","header":"H","question":"Q?"}]},"created_at":"2026-12-10T00:00:00Z","cancelled":{"reason":"agent_completed","cancelled_at":"2026-12-10T00:01:00Z"}}]')""")

                // 4: v8 'failure' root with non-error frontier -> unarchived, completion_status STILL cleared under v9 root check
                exec("UPDATE agents SET completion_status = 'failure' WHERE agent_id = 4")
                exec("""INSERT INTO agent_commits (agent_id, commit_index, ordinal, type, created_at, payload_json) VALUES (4, 0, 0, 'assistant_message_final', now(), '{"type":"assistant_message","content":[{"type":"output_text","text":"manual fail"}],"phase":"final_answer"}')""")

                // 5: v8 'failure' root with error + dirty non-empty unstable_snapshot (both PendingTool + PendingAwait) + active Responses continuation + await-timeout outbox
                exec("UPDATE agents SET completion_status = 'failure' WHERE agent_id = 5")
                exec(
                    """
                    INSERT INTO agent_commits (agent_id, commit_index, ordinal, type, created_at, payload_json) VALUES
                    (5, 0, 0, 'settings_snapshot', now(), '{"cwd":{"environmentId":"$StorageTestDaemonId","path":"."},"runner":{"type":"responses","providerConfig":{"providerId":"test-provider","model":"synthetic"}}}'),
                    (5, 1, 0, 'continuation', now(), '{"type":"continuation","revertClock":1,"cursor":{"type":"responses","providerId":"test-provider","model":"synthetic","cwd":{"environmentId":"$StorageTestDaemonId","path":"."},"previousResponseId":"resp_stale_5"}}'),
                    (5, 2, 0, 'unstable_snapshot', now(), '[{"type":"read_media","call_id":"call_media_5","arguments":{"path":"chart.png"}},{"type":"await_event","call_id":"call_await_5","arguments":{"name":"wait","events":[{"type":"timeout","duration_ms":5000}]},"timeout_at":"2030-01-01T00:00:00Z"}]'),
                    (5, 3, 0, 'error', now(), '{"message":"stream dropped"}')
                    """.trimIndent(),
                )
                exec(
                    """
                    INSERT INTO pg_wakeup_outbox (agent_id, command_id, payload_json, created_at, deliver_after) VALUES
                    (5, 'await-timeout:1:call_await_5', '{}', now(), now() + interval '1 hour'),
                    (5, 'unrelated-5', '{"type":"resume","commandId":"unrelated-5","targetEpoch":1}', now(), now() + interval '1 hour'),
                    (6, 'completion-guard:pending:6', '{"allowed_pending_keys":["tool:c1"],"completion_head_index":1}', now(), now()),
                    (6, 'completion-guard:term:6:AAAAAAAAAAAAAAAAAAAAAA', '{"allowed_pending_keys":[],"completion_head_index":1}', now(), now()),
                    (6, 'complete-clear-pending:6:legacy-1', ${'$'}json${'$'}{"type":"clear_pending","commandId":"complete-clear-pending:6:legacy-1","targetEpoch":1,"include_awaits":true,"from_completion":true,"allowed_pending_keys":["search:json:{\"q\":\"a\u0000b\"}"],"completion_head_index":1}${'$'}json${'$'}, now(), now()),
                    (6, 'user-clear-pending:6', '{"type":"clear_pending","commandId":"user-clear-pending:6","targetEpoch":1,"include_awaits":true}', now(), now()),
                    (6, 'user-clear-pending-false:6', '{"type":"clear_pending","commandId":"user-clear-pending-false:6","targetEpoch":1,"from_completion":false}', now(), now()),
                    (6, 'user-clear-pending-string:6', '{"type":"clear_pending","commandId":"user-clear-pending-string:6","targetEpoch":1,"from_completion":"true"}', now(), now()),
                    (6, 'steer-nul:6', ${'$'}json${'$'}$steerNulWithMarker${'$'}json${'$'}, now(), now()),
                    (6, 'steer-nul-plain:6', ${'$'}json${'$'}$steerNulPlain${'$'}json${'$'}, now(), now())
                    """.trimIndent(),
                )

                // 6: root with \u0000 inside unstable_snapshot (spawn_terminal_await only -> await_pending) and ask_user_snapshot (pending ask)
                exec(
                    """
                    INSERT INTO agent_commits (agent_id, commit_index, ordinal, type, created_at, payload_json) VALUES
                    (6, 0, 0, 'user_message', now(), '{"type":"user_message","content":[{"type":"input_text","text":"go"}]}'),
                    (6, 1, 0, 'unstable_snapshot', now(), ${'$'}json${'$'}[{"type":"spawn_terminal_await","call_id":"term_await_6","arguments":{"cmd":"echo a\u0000b","name":"run","timeout":10,"notify_on_exit":true},"terminal_id":"AAAAAAAAAAAAAAAAAAAAAA","started_at":"2026-12-10T00:00:00Z","timeout_at":"2030-01-01T00:00:00Z"}]${'$'}json${'$'}),
                    (6, 2, 0, 'ask_user_snapshot', now(), ${'$'}json${'$'}[{"ask_id":1,"questions":{"questions":[{"id":"q","header":"H","question":"a\u0000b?"}]},"created_at":"2026-12-10T00:00:00Z"}]${'$'}json${'$'})
                    """.trimIndent(),
                )

                // 7: child with completion_status = 'success' -> retains completion_status
                exec("UPDATE agents SET completion_status = 'success' WHERE agent_id = 7")
                exec("""INSERT INTO agent_commits (agent_id, commit_index, ordinal, type, created_at, payload_json) VALUES (7, 0, 0, 'assistant_message_final', now(), '{"type":"assistant_message","content":[{"type":"output_text","text":"sub done"}],"phase":"final_answer"}')""")

                // 8: child with completion_status = 'failure' and dirty pending under error -> repaired, retains completion_status = 'failure'
                exec("UPDATE agents SET completion_status = 'failure' WHERE agent_id = 8")
                exec(
                    """
                    INSERT INTO agent_commits (agent_id, commit_index, ordinal, type, created_at, payload_json) VALUES
                    (8, 0, 0, 'unstable_snapshot', now(), '[{"type":"await_event","call_id":"call_child_8","arguments":{"name":"wait","events":[{"type":"timeout","duration_ms":5000}]},"timeout_at":"2030-01-01T00:00:00Z"}]'),
                    (8, 1, 0, 'error', now(), '{"message":"child failed"}')
                    """.trimIndent(),
                )
                exec("INSERT INTO pg_wakeup_outbox (agent_id, command_id, payload_json, created_at, deliver_after) VALUES (8, 'await-timeout:1:call_child_8', '{}', now(), now() + interval '1 hour')")

                // 9: root with error@0 followed by pending@1 (pIdx > sIdx -> tool_pending, NOT error, so not repaired)
                exec(
                    """
                    INSERT INTO agent_commits (agent_id, commit_index, ordinal, type, created_at, payload_json) VALUES
                    (9, 0, 0, 'error', now(), '{"message":"older error"}'),
                    (9, 1, 0, 'unstable_snapshot', now(), '[{"type":"read_media","call_id":"call_media_9","arguments":{"path":"chart.png"}}]')
                    """.trimIndent(),
                )

                // 10: empty v8 'success' root with NULL created_at & NULL updated_at and no schedule -> Archived via statement_timestamp()
                exec("UPDATE agents SET completion_status = 'success' WHERE agent_id = 10")
            }

            db.migrate(v8ToV9Migration)
            assertEquals(9L, db.scalarLongV9("SELECT version FROM schema_version"))
            val v10Gate = assertFailsWith<IllegalStateException> { requireKodexPostgresSchema(db) }
            assertTrue("v$PostgresSchemaVersion" in v10Gate.message.orEmpty(), v10Gate.message)

            // Re-running v8-to-v9 must fail closed.
            val (retryCode, retryOutput) = db.psqlMigration(v8ToV9Migration)
            assertNotEquals(0, retryCode, retryOutput)
            assertTrue("Expected PostgreSQL schema_version = 8, found 9" in retryOutput, retryOutput)

            // Verify agents_root_no_completion_check rejects any root completion_status after migration.
            for (status in listOf("success", "failure")) {
                assertEquals("23514", assertFailsWith<PostgresFailure> {
                    db.transaction { exec("UPDATE agents SET completion_status = '$status' WHERE agent_id = 4") }
                }.sqlState)
            }

            // Verify catalog rows and revised D5-1 backfill.
            data class CatalogEntry(
                val lifecycle: SessionLifecycle,
                val hasError: Boolean,
                val createdAt: Instant?,
                val updatedAt: Instant?,
            )
            val catalogByRoot = db.transaction {
                checkNotNull(exec("SELECT root_agent_id, session_lifecycle, archived_at, frontier_is_error, created_at, updated_at FROM session_catalog_view") { rows ->
                    fun instant(column: Int) = rows.getObject(column, OffsetDateTime::class.java)?.toInstant()?.toKotlinInstant()
                    buildMap {
                        while (rows.next()) {
                            val lifecycle = when (val value = rows.getString(2)) {
                                "active" -> SessionLifecycle.Active
                                "scheduled" -> SessionLifecycle.Scheduled
                                "archived" -> SessionLifecycle.Archived(checkNotNull(instant(3)))
                                else -> error("Invalid v9 lifecycle: $value")
                            }
                            put(rows.getInt(1), CatalogEntry(lifecycle, rows.getBoolean(4), instant(5), instant(6)))
                        }
                    }
                })
            }
            assertEquals(SessionLifecycle.Scheduled, catalogByRoot.getValue(1).lifecycle)
            assertEquals(t1, catalogByRoot.getValue(1).updatedAt)
            assertFalse(catalogByRoot.getValue(1).hasError)

            assertEquals(SessionLifecycle.Archived(t2), catalogByRoot.getValue(2).lifecycle)
            assertEquals(t2, catalogByRoot.getValue(2).updatedAt)

            assertEquals(SessionLifecycle.Active, catalogByRoot.getValue(3).lifecycle)
            assertTrue(catalogByRoot.getValue(3).hasError)

            assertEquals(SessionLifecycle.Active, catalogByRoot.getValue(4).lifecycle)
            assertFalse(catalogByRoot.getValue(4).hasError)

            // Dirty error repair on root 5 must NOT overwrite sessions.updated_at.
            assertEquals(SessionLifecycle.Active, catalogByRoot.getValue(5).lifecycle)
            assertEquals(t5, catalogByRoot.getValue(5).updatedAt)
            assertTrue(catalogByRoot.getValue(5).hasError)

            assertEquals(SessionLifecycle.Active, catalogByRoot.getValue(6).lifecycle)
            assertFalse(catalogByRoot.getValue(6).hasError)

            // Empty session with NULL timestamps backfilled archived_at from statement_timestamp().
            val archived10 = assertIs<SessionLifecycle.Archived>(catalogByRoot.getValue(10).lifecycle)
            assertTrue(assertNotNull(archived10.archivedAt) > t5)
            assertNull(catalogByRoot.getValue(10).createdAt)
            assertNull(catalogByRoot.getValue(10).updatedAt)

            // Verify agent-level projection columns, root completion clearing, and child completion preservation.
            data class AgentProjection(val completion: String?, val frontier: String, val errorClock: Long?, val pendingAsk: Boolean)
            val agents = db.transaction {
                checkNotNull(exec("SELECT agent_id, completion_status, frontier_kind, last_error_turn_clock, has_pending_ask FROM agents") { rows ->
                    buildMap {
                        while (rows.next()) put(rows.getInt(1), AgentProjection(
                            rows.getString(2), rows.getString(3), rows.getLong(4).let { if (rows.wasNull()) null else it }, rows.getBoolean(5),
                        ))
                    }
                })
            }
            assertEquals(AgentProjection(null, "assistant_final", null, false), agents[1])
            assertEquals(AgentProjection(null, "assistant_final", null, false), agents[2])
            assertEquals(AgentProjection(null, "error", null, false), agents[3])
            assertEquals(AgentProjection(null, "assistant_final", null, false), agents[4])
            assertEquals(AgentProjection(null, "error", null, false), agents[5])
            assertEquals(AgentProjection(null, "await_pending", null, true), agents[6])
            assertEquals(AgentProjection("success", "assistant_final", null, false), agents[7])
            assertEquals(AgentProjection("failure", "error", null, false), agents[8])
            assertEquals(AgentProjection(null, "tool_pending", null, false), agents[9])
            assertEquals(AgentProjection(null, "empty", null, false), agents[10])

            // Verify dirty pending repair on root 5 and child 8, continuation invalidation, and await-timeout cleanup.
            val storage5 = PostgresAgentStorage(db, AgentId(5))
            assertEquals(4, storage5.latestIndex())
            val repair5 = storage5.getCommitExact(4)
            assertEquals(listOf(0, 1), repair5.map { it.ordinal })
            assertEquals(UnstableSnapshot(emptyList()), assertIs<UnstableSnapshot>(repair5[0].commit))
            assertEquals(
                StableContinuationInvalid("v8_to_v9_clear_pending_under_error"),
                assertIs<StableContinuationInvalid>(repair5[1].commit),
            )
            assertNull(storage5.latestActiveContinuation(1L, 4))

            val storage8 = PostgresAgentStorage(db, AgentId(8))
            assertEquals(2, storage8.latestIndex())
            val repair8 = storage8.getCommitExact(2)
            assertEquals(listOf(0, 1), repair8.map { it.ordinal })
            assertEquals(UnstableSnapshot(emptyList()), repair8[0].commit)
            assertEquals(StableContinuationInvalid("v8_to_v9_clear_pending_under_error"), repair8[1].commit)

            // Agent 9 (pIdx > sIdx) must NOT have repair commits appended.
            assertEquals(1, PostgresAgentStorage(db, AgentId(9)).latestIndex())

            // Only await-timeout:* under error agents, completion-guard:*, and JSON-boolean from_completion=true ClearPending were deleted.
            val remainingOutbox = db.transaction {
                exec("SELECT agent_id, command_id, payload_json FROM pg_wakeup_outbox ORDER BY id") { rs ->
                    buildList { while (rs.next()) add(Triple(rs.getInt(1), rs.getString(2), rs.getString(3))) }
                }
            }.orEmpty()
            assertEquals(
                listOf(
                    5 to "unrelated-5",
                    6 to "user-clear-pending:6",
                    6 to "user-clear-pending-false:6",
                    6 to "user-clear-pending-string:6",
                    6 to "steer-nul:6",
                    6 to "steer-nul-plain:6",
                ),
                remainingOutbox.map { it.first to it.second },
            )
            assertEquals(steerNulWithMarker, remainingOutbox.single { it.second == "steer-nul:6" }.third)
            assertEquals(steerNulPlain, remainingOutbox.single { it.second == "steer-nul-plain:6" }.third)

            // Verify kodex_sql_ro can query the rebuilt session_catalog_view and schema metadata aligns with live catalogs.
            val sql = PostgresAgentSql(db)
            val roCatalog = sql.query(
                "SELECT root_agent_id::text AS root_id, session_lifecycle, frontier_is_error FROM session_catalog_view ORDER BY root_agent_id",
            )
            assertNull(roCatalog.error, roCatalog.toString())
            assertEquals(
                listOf(
                    listOf(JsonPrimitive("1"), JsonPrimitive("scheduled"), JsonPrimitive(false)),
                    listOf(JsonPrimitive("2"), JsonPrimitive("archived"), JsonPrimitive(false)),
                    listOf(JsonPrimitive("3"), JsonPrimitive("active"), JsonPrimitive(true)),
                    listOf(JsonPrimitive("4"), JsonPrimitive("active"), JsonPrimitive(false)),
                    listOf(JsonPrimitive("5"), JsonPrimitive("active"), JsonPrimitive(true)),
                    listOf(JsonPrimitive("6"), JsonPrimitive("active"), JsonPrimitive(false)),
                    listOf(JsonPrimitive("9"), JsonPrimitive("active"), JsonPrimitive(false)),
                    listOf(JsonPrimitive("10"), JsonPrimitive("archived"), JsonPrimitive(false)),
                ),
                roCatalog.rows,
            )

            val schema = sql.schema()
            val declaredAgentsCols = schema.relations.single { it.name == "agents" }.columns.map { it.name }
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
            assertEquals(actualAgentsCols, declaredAgentsCols)

            val declaredViewCols = schema.relations.single { it.name == "session_catalog_view" }.columns.map { it.name }
            val actualViewCols = db.transaction {
                exec(
                    """
                    SELECT column_name
                    FROM information_schema.columns
                    WHERE table_schema = current_schema() AND table_name = 'session_catalog_view'
                    ORDER BY ordinal_position
                    """.trimIndent(),
                ) { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
            }.orEmpty()
            assertEquals(actualViewCols, declaredViewCols)
            assertFalse("completion_status" in declaredViewCols)

            for (example in schema.examples) {
                val res = sql.query(example.sql)
                assertNull(res.error, "Migrated example '${example.title}' failed: ${res.error}")
            }
        }
    }
}
