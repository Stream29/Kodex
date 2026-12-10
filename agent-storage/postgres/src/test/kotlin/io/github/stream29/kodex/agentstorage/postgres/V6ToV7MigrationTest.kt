package io.github.stream29.kodex.agentstorage.postgres

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContinuationCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContinuationCursor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.decodePayloadJson
import io.github.stream29.kodex.agentstorage.contract.ext.latestActiveContinuation
import io.github.stream29.kodex.agentstorage.contract.getAskUsersAt
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.openai.OpenAiModelId
import kotlinx.serialization.json.Json
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun PostgresDatabase.seedV6() {
    val ddl = checkNotNull(javaClass.getResource("/postgres-v6-schema.sql")).readText()
    val sample = checkNotNull(javaClass.getResource("/postgres-v6-sample.sql")).readText()
    transaction {
        exec(ddl)
        exec(sample)
    }
}

private fun PostgresDatabase.migrateV6ToV7(): Pair<Int, String> {
    val env = readPgTestEnv()
    val script = generateSequence(File("").absoluteFile) { it.parentFile }
        .map { it.resolve("scripts/maintenance/v6-to-v7.sql") }
        .first { it.isFile }
    val process = ProcessBuilder(
        "psql", "-X", "-w", "-h", env.host, "-p", env.port.toString(), "-d", env.database,
        "-U", env.appCredentials.username, "-v", "target_schema=${config.schema}",
        "-v", "read_only_role=${env.roCredentials.username}", "-f", script.absolutePath,
    ).redirectErrorStream(true).apply {
        environment()["PGPASSWORD"] = env.appCredentials.password
        environment()["PGSSLMODE"] = "disable"
    }.start()
    val output = process.inputStream.bufferedReader().use { it.readText() }
    return process.waitFor() to output
}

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
            requireKodexPostgresSchema(db)
            assertEquals(0L, db.scalar("SELECT count(*) FROM agents WHERE turn_clock <> 0"))
            assertEquals(18L, db.scalar("SELECT count(DISTINCT id) FROM agent_commits"))
            assertEquals(1L, db.scalar("SELECT count(*) FROM schedules"))
            assertEquals(1L, db.scalar("SELECT count(*) FROM agents WHERE agent_id = 13 AND parent_agent_id = 12 AND root_agent_id = 12"))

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
                        assertEquals(18, decoded)
                    }
                }
            }
            val sql = PostgresAgentSql(db)
            assertNull(sql.query("SELECT preview FROM agent_timeline_preview_view WHERE agent_id = 12").error)
            assertV7InternalReadsDenied(db)

            val (retry, diagnostic) = db.migrateV6ToV7()
            assertNotEquals(0, retry, diagnostic)
            assertTrue("Expected PostgreSQL schema_version = 6, found 7" in diagnostic, diagnostic)
            assertEquals(18L, db.scalar("SELECT count(*) FROM agent_commits"))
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
}
