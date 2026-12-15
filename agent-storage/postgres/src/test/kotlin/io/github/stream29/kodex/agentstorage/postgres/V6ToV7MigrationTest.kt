package io.github.stream29.kodex.agentstorage.postgres

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContinuationCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContinuationCursor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableFallbackJsonTool
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.decodePayloadJson
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingInvalidToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingInvalidToolInvocation
import io.github.stream29.kodex.agentstorage.contract.ext.latestActiveContinuation
import io.github.stream29.kodex.agentstorage.contract.getAskUsersAt
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ResponseItemId
import kotlinx.serialization.json.Json
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun PostgresDatabase.seedV6() {
    val sample = checkNotNull(javaClass.getResource("/postgres-v6-sample.sql")).readText()
    transaction {
        createV6Layout()
        exec(sample)
    }
}

private fun PostgresDatabase.migrateV6ToV7(): Pair<Int, String> = psqlMigration(v6ToV7Migration)

private fun PostgresDatabase.scalar(sql: String): Long =
    jdbcDataSource.connection.use { conn ->
        conn.createStatement().use { stmt ->
            stmt.executeQuery(sql).use { rows -> check(rows.next()); rows.getLong(1) }
        }
    }

val v6ToV7MigrationTest by testSuite {
    test("real v6 upgrades once, preserves all mixed history, and strictly decodes every commit") {
        withIsolatedPostgresDatabaseSuspend(initializeSchema = false, withReadOnlyPool = true) { db ->
            db.seedV6()
            val ro = quotePostgresIdentifier(readPgTestEnv().roCredentials.username)
            db.transaction {
                exec("GRANT USAGE ON SCHEMA ${quotePostgresIdentifier(db.config.schema)} TO $ro")
                exec("GRANT SELECT ON agents, agent_commits, session_catalog_view, acp_client_configs TO $ro")
                // Simulate a v6 owner with broad default grants to both PUBLIC and the SQL role.
                exec("ALTER DEFAULT PRIVILEGES IN SCHEMA ${quotePostgresIdentifier(db.config.schema)} GRANT SELECT ON TABLES TO PUBLIC, $ro")
            }
            assertEquals(6L, db.scalar("SELECT version FROM schema_version"))
            assertEquals(1L, db.scalar("SELECT count(*) FROM agent_control_settlements"))

            val (exit, output) = db.migrateV6ToV7()
            assertEquals(0, exit, output)
            assertEquals(7L, db.scalar("SELECT version FROM schema_version"))
            val (retry, diagnostic) = db.migrateV6ToV7()
            assertNotEquals(0, retry, diagnostic)
            assertTrue("Expected PostgreSQL schema_version = 6, found 7" in diagnostic, diagnostic)
            db.migrate(v7ToV8Migration)
            db.migrate(v8ToV9Migration)
            assertEquals(9L, db.scalar("SELECT version FROM schema_version"))
            val v10Gate = assertFailsWith<IllegalStateException> { requireKodexPostgresSchema(db) }
            assertTrue("v$PostgresSchemaVersion" in v10Gate.message.orEmpty(), v10Gate.message)
            assertEquals(1L, db.scalar("SELECT count(*) FROM agents WHERE agent_id = 12 AND frontier_kind = 'compacted' AND has_pending_ask = TRUE"))
            assertEquals(1L, db.scalar("SELECT count(*) FROM session_catalog_view WHERE root_agent_id = 12 AND session_lifecycle = 'scheduled'"))
            assertEquals(0L, db.scalar("SELECT count(*) FROM agents WHERE turn_clock <> 0"))
            assertEquals(21L, db.scalar("SELECT count(DISTINCT id) FROM agent_commits"))
            assertEquals(1L, db.scalar("SELECT count(*) FROM schedules"))
            assertEquals(1L, db.scalar("SELECT count(*) FROM agents WHERE agent_id = 13 AND parent_agent_id = 12 AND root_agent_id = 12"))
            assertEquals(0L, db.scalar(
                """
                SELECT count(*) FROM pg_class
                WHERE relnamespace = current_schema()::regnamespace AND relname IN (
                    'event_promises', 'await_select_groups', 'pending_event_waiters',
                    'idx_await_select_groups_pending_timeout', 'idx_pending_event_waiters_event_key',
                    'idx_pending_event_waiters_select_group', 'idx_pending_event_waiters_awake_agent'
                )
                """.trimIndent(),
            ))
            assertEquals(1L, db.scalar(
                """
                WITH wakeup AS (
                    INSERT INTO pg_wakeup_outbox (agent_id, command_id, payload_json, created_at)
                    VALUES (12, 'migration-check', '{}', statement_timestamp())
                    RETURNING deliver_after = created_at AS immediately_due
                )
                SELECT count(*) FROM wakeup WHERE immediately_due
                """.trimIndent(),
            ))
            assertEquals(0L, db.scalar("SELECT count(*) FROM agent_commits WHERE type = 'tool_set_cwd'"))

            val expectedCursors = mapOf(
                12 to StableContinuation(ContinuationCursor.Responses("provider", OpenAiModelId("model"), AgentCwd("env", "/responses"), "turn", "response"), 1),
                13 to StableContinuation(ContinuationCursor.Acp("client", AgentCwd("env", "/acp"), "external"), 1),
                18 to StableContinuation(ContinuationCursor.Responses("provider", OpenAiModelId("model"), AgentCwd("env", "/responses"), previousResponseId = "response-only"), 1),
            )
            for (agent in 12..18) {
                val storage = PostgresAgentStorage(db, AgentId(agent))
                val head = storage.currentHead()
                assertEquals(expectedCursors[agent], storage.latestActiveContinuation(head.revertClock.value, head.headIndex), "Agent $agent")
                val commits = storage.getCommitsIn(0..head.headIndex)
                if (agent == 12) {
                    val group = commits.filter { it.index == 4 }
                    assertEquals(
                        listOf("ask_user_snapshot", "settings_snapshot", "summary_compaction"),
                        group.map { it.commit.commitType.wireName },
                    )
                    assertEquals(listOf(0, 1, 2), group.map { it.ordinal })
                    assertEquals(5, head.headIndex)
                    assertEquals(AskId(7), storage.getAskUsersAt(head.headIndex).single().askId)
                    val archive = commits.map { it.commit }.filterIsInstance<StableFallbackJsonTool>()
                    assertEquals(listOf("completed-cwd", "failed-cwd", "raw-cwd"), archive.map { it.callId })
                    assertEquals(listOf("set_cwd", "set_cwd", "set_cwd"), archive.map { it.name })
                    assertEquals(listOf(true, false, false), archive.map { it.success })
                    assertEquals(ResponseItemId("item-completed"), archive[0].itemId)
                    assertEquals(Json.parseToJsonElement("""{"target":{"environment_id":"env","path":"/new"},"legacy":false}"""), archive[0].arguments)
                    assertEquals(
                        Json.parseToJsonElement("""{"type":"success","previous":{"environment_id":"env","path":"/old"},"updated":{"environment_id":"env","path":"/new"}}"""),
                        archive[0].result,
                    )
                    assertEquals(Json.parseToJsonElement("""{"legacy":true}"""), archive[1].arguments)
                    assertEquals(Json.parseToJsonElement("""{"type":"failure","failure":"NotDirectory","message":"Not a directory"}"""), archive[1].result)
                    assertEquals(Json.parseToJsonElement("""{"cwd":"env:/somewhere","nested":{"keep_null":null}}"""), archive[2].arguments)
                    assertEquals(Json.parseToJsonElement("""{"error":"missing"}"""), archive[2].result)

                    val pending = assertIs<UnstableSnapshot>(commits.single {
                        it.index == 2 && it.commit is UnstableSnapshot
                    }.commit).events
                    assertEquals(3, pending.size)
                    assertEquals("old-await", assertIs<PendingAwait>(pending[1]).callId)
                    for ((position, callId, cwd) in listOf(
                        Triple(0, "pending-cwd", "env:/repo/quoted \"dir\""),
                        Triple(2, "pending-cwd-relative", "../relative"),
                    )) {
                        val invalid = assertIs<PendingInvalidToolCall>(pending[position])
                        assertEquals(callId, invalid.callId)
                        assertEquals(if (position == 0) ResponseItemId("item-pending") else null, invalid.itemId)
                        val invocation = assertIs<PendingInvalidToolInvocation.Function>(invalid.invocation)
                        assertEquals("set_cwd", invocation.name)
                        assertEquals(Json.parseToJsonElement("""{"cwd":${Json.encodeToString(cwd)}}"""), Json.parseToJsonElement(invocation.arguments))
                        assertTrue("retired" in invalid.message)
                    }
                }
            }
            db.jdbcDataSource.connection.use { conn ->
                conn.createStatement().use { stmt ->
                    stmt.executeQuery("SELECT type, payload_json FROM agent_commits ORDER BY agent_id, commit_index, ordinal").use { rows ->
                        var decoded = 0
                        while (rows.next()) {
                            val type = AgentCommitType.fromWireName(rows.getString(1))
                            val payload = rows.getString(2)
                            val commit = if (type in AgentCommitType.ContinuationTypes) {
                                Json.decodeFromString(ContinuationCommit.serializer(), payload)
                            } else {
                                type.decodePayloadJson(payload, Json)
                            }
                            assertEquals(type, commit.commitType)
                            decoded++
                        }
                        assertEquals(21, decoded)
                    }
                }
            }
            val sql = PostgresAgentSql(db)
            assertNull(sql.query("SELECT preview FROM agent_timeline_preview_view WHERE agent_id = 12").error)
            assertV7InternalReadsDenied(db)

            assertEquals(21L, db.scalar("SELECT count(*) FROM agent_commits"))
        }
    }

    test("v6 cutover refuses undrained owner fences and armed awaits without changing history") {
        withIsolatedPostgresDatabase(initializeSchema = false) { db ->
            db.seedV6()
            db.transaction { exec("UPDATE agents SET owner_revision = 2, owner_lease_id = 'live' WHERE agent_id = 12") }
            val (ownerExit, ownerOutput) = db.migrateV6ToV7()
            assertNotEquals(0, ownerExit, ownerOutput)
            assertTrue("Drain v6 owner fences" in ownerOutput, ownerOutput)

            db.transaction {
                exec("UPDATE agents SET owner_lease_id = NULL WHERE agent_id = 12")
                exec("INSERT INTO agent_await_deadlines VALUES (12, 3, 'live-await', now())")
            }
            val (deadlineExit, deadlineOutput) = db.migrateV6ToV7()
            assertNotEquals(0, deadlineExit, deadlineOutput)
            assertTrue("Drain v6 armed awaits" in deadlineOutput, deadlineOutput)

            db.transaction {
                exec("DELETE FROM agent_await_deadlines")
                // A lost projection row must not hide a live armed record from preflight.
                exec("DELETE FROM agent_commits WHERE agent_id = 12 AND commit_index = 3 AND type = 'unstable_snapshot'")
            }
            val (awaitExit, awaitOutput) = db.migrateV6ToV7()
            assertNotEquals(0, awaitExit, awaitOutput)
            assertTrue("Drain v6 armed awaits" in awaitOutput, awaitOutput)
            assertEquals(6L, db.scalar("SELECT version FROM schema_version"))
            assertEquals(1L, db.scalar("SELECT count(*) FROM agent_control_settlements"))
            assertEquals(0L, db.scalar("SELECT count(*) FROM information_schema.columns WHERE table_schema = current_schema() AND table_name = 'agent_commits' AND column_name = 'ordinal'"))
        }
    }

    test("v6 cutover rejects mismatched and missing ACP environment bindings without changing history") {
        withIsolatedPostgresDatabase(initializeSchema = false) { db ->
            db.seedV6()
            db.transaction { exec("UPDATE acp_client_configs SET environment_id = 'other-env'") }
            val (mismatchExit, mismatchOutput) = db.migrateV6ToV7()
            assertNotEquals(0, mismatchExit, mismatchOutput)
            assertTrue("ACP environment parity check failed for Agent 13" in mismatchOutput, mismatchOutput)
            db.transaction { exec("DELETE FROM acp_client_configs") }
            val (missingExit, missingOutput) = db.migrateV6ToV7()
            assertNotEquals(0, missingExit, missingOutput)
            assertTrue("ACP environment parity check failed for Agent 13" in missingOutput, missingOutput)
            assertEquals(6L, db.scalar("SELECT version FROM schema_version"))
            assertEquals(3L, db.scalar("SELECT count(*) FROM agent_commits WHERE type = 'tool_set_cwd'"))
            assertEquals(0L, db.scalar("SELECT count(*) FROM pg_tables WHERE schemaname = current_schema() AND tablename = 'pg_wakeup_outbox'"))
        }
    }
}
