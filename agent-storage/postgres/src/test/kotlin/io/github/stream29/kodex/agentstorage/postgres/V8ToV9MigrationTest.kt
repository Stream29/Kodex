package io.github.stream29.kodex.agentstorage.postgres

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ExecutionFrontierKind
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuationInvalid
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.contract.ext.latestActiveContinuation
import io.github.stream29.kodex.agentstorage.contract.getCommitExact
import kotlinx.serialization.json.JsonPrimitive
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

private fun PostgresDatabase.scalarLongV9(sql: String): Long =
    jdbcDataSource.connection.use { conn ->
        conn.createStatement().use { stmt ->
            stmt.executeQuery(sql).use { rows -> check(rows.next()); rows.getLong(1) }
        }
    }

val v8ToV9MigrationTest by testSuite {
    test("v8 to v9 migrates D5-1 lifecycles, cleans dirty pending under error, handles \\u0000 payloads, and preserves read-only view grants") {
        withIsolatedPostgresDatabaseSuspend(initializeSchema = false, withReadOnlyPool = true) { db ->
            db.transaction { createV6Layout() }
            db.migrate(v6ToV7Migration)
            db.migrate(v7ToV8Migration)
            grantReadOnlySqlRole(db, readPgTestEnv().roCredentials.username, enforceReadOnlyRole = false)
            assertEquals(8L, db.scalarLongV9("SELECT version FROM schema_version"))

            val t1 = Instant.parse("2026-12-10T01:00:00Z")
            val t2 = Instant.parse("2026-12-10T02:00:00Z")

            db.transaction {
                for (root in listOf(1, 2, 3, 4, 5, 6, 9)) {
                    insertTestAgent(root)
                    insertTestSession(root)
                }
                insertTestAgent(7, root = 1, parent = 1)
                insertTestAgent(8, root = 3, parent = 3)

                exec("UPDATE sessions SET updated_at = '2026-12-10T01:00:00Z'::timestamptz WHERE root_agent_id = 1")
                exec("UPDATE sessions SET updated_at = '2026-12-10T02:00:00Z'::timestamptz WHERE root_agent_id = 2")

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

                // 4: v8 'failure' root with non-error frontier -> unarchived, keeps completion_status = 'failure'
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
                    (5, 'unrelated-5', '{}', now(), now() + interval '1 hour')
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
            }

            db.migrate(v8ToV9Migration)
            requireKodexPostgresSchema(db)
            assertEquals(9L, db.scalarLongV9("SELECT version FROM schema_version"))

            // Re-running v8-to-v9 must fail closed.
            val (retryCode, retryOutput) = db.psqlMigration(v8ToV9Migration)
            assertNotEquals(0, retryCode, retryOutput)
            assertTrue("Expected PostgreSQL schema_version = 8, found 9" in retryOutput, retryOutput)

            // Verify catalog rows and D5-1 backfill.
            val catalogByRoot = db.transaction {
                SessionCatalogViewTable.selectAll().map { it.toPostgresSessionCatalogRow() }.associateBy { it.rootAgentId.value }
            }
            assertEquals(SessionLifecycle.Scheduled, catalogByRoot.getValue(1).lifecycle)
            assertEquals(t1, catalogByRoot.getValue(1).updatedAt)
            assertNull(catalogByRoot.getValue(1).completionStatus)
            assertFalse(catalogByRoot.getValue(1).hasError)

            assertEquals(SessionLifecycle.Archived(t2), catalogByRoot.getValue(2).lifecycle)
            assertEquals(t2, catalogByRoot.getValue(2).updatedAt)
            assertNull(catalogByRoot.getValue(2).completionStatus)

            assertEquals(SessionLifecycle.Active, catalogByRoot.getValue(3).lifecycle)
            assertNull(catalogByRoot.getValue(3).completionStatus)
            assertTrue(catalogByRoot.getValue(3).hasError)

            assertEquals(SessionLifecycle.Active, catalogByRoot.getValue(4).lifecycle)
            assertEquals(AgentCompletionOutcome.Failure, catalogByRoot.getValue(4).completionStatus)
            assertFalse(catalogByRoot.getValue(4).hasError)

            assertEquals(SessionLifecycle.Active, catalogByRoot.getValue(5).lifecycle)
            assertNull(catalogByRoot.getValue(5).completionStatus)
            assertTrue(catalogByRoot.getValue(5).hasError)

            assertEquals(SessionLifecycle.Active, catalogByRoot.getValue(6).lifecycle)
            assertFalse(catalogByRoot.getValue(6).hasError)

            // Verify agent-level projection columns and child completion preservation.
            data class AgentProjection(val completion: String?, val frontier: String, val errorClock: Long?, val pendingAsk: Boolean)
            val agents = db.transaction {
                AgentsTable.select(
                    AgentsTable.agentId,
                    AgentsTable.completionStatus,
                    AgentsTable.frontierKind,
                    AgentsTable.lastErrorTurnClock,
                    AgentsTable.hasPendingAsk,
                ).associate { row ->
                    row[AgentsTable.agentId] to AgentProjection(
                        completion = row[AgentsTable.completionStatus],
                        frontier = row[AgentsTable.frontierKind],
                        errorClock = row[AgentsTable.lastErrorTurnClock],
                        pendingAsk = row[AgentsTable.hasPendingAsk],
                    )
                }
            }
            assertEquals(AgentProjection(null, ExecutionFrontierKind.AssistantFinal.wireName, null, false), agents[1])
            assertEquals(AgentProjection(null, ExecutionFrontierKind.AssistantFinal.wireName, null, false), agents[2])
            assertEquals(AgentProjection(null, ExecutionFrontierKind.Error.wireName, null, false), agents[3])
            assertEquals(AgentProjection("failure", ExecutionFrontierKind.AssistantFinal.wireName, null, false), agents[4])
            assertEquals(AgentProjection(null, ExecutionFrontierKind.Error.wireName, null, false), agents[5])
            assertEquals(AgentProjection(null, ExecutionFrontierKind.AwaitPending.wireName, null, true), agents[6])
            assertEquals(AgentProjection("success", ExecutionFrontierKind.AssistantFinal.wireName, null, false), agents[7])
            assertEquals(AgentProjection("failure", ExecutionFrontierKind.Error.wireName, null, false), agents[8])
            assertEquals(AgentProjection(null, ExecutionFrontierKind.ToolPending.wireName, null, false), agents[9])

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

            // Only await-timeout:* under error agents were removed; unrelated outbox survives.
            val remainingOutbox = db.transaction {
                exec("SELECT agent_id, command_id FROM pg_wakeup_outbox ORDER BY id") { rs ->
                    buildList { while (rs.next()) add(rs.getInt(1) to rs.getString(2)) }
                }
            }
            assertEquals(listOf(5 to "unrelated-5"), remainingOutbox)

            // Verify kodex_sql_ro can still query the rebuilt session_catalog_view and new agents columns.
            val sql = PostgresAgentSql(db)
            val roCatalog = sql.query(
                "SELECT root_agent_id::text, session_lifecycle, frontier_is_error FROM session_catalog_view ORDER BY root_agent_id",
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
                ),
                roCatalog.rows,
            )
        }
    }
}
