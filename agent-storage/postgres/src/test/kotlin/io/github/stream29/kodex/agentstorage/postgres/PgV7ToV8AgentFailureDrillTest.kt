package io.github.stream29.kodex.agentstorage.postgres

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableError
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.decodePayloadJson
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

val PgV7ToV8AgentFailureDrillTest by testSuite {
    test("v7 completion facts and legacy error survive migration with read-only catalog access") {
        withIsolatedPostgresDatabaseSuspend(initializeSchema = false, withReadOnlyPool = true) { db ->
            val root = generateSequence(File("").absoluteFile) { it.parentFile }
                .first { it.resolve("scripts/maintenance/v7-to-v8.sql").isFile }
            val combined = root.resolve("scripts/maintenance/v7-to-v8.sql")
            db.transaction { createV6Layout() }
            db.migrate(v6ToV7Migration)
            db.transaction {
                insertTestAgent(1)
                insertTestAgent(2)
                insertTestAgent(3, root = 1, parent = 1)
                insertTestAgent(4, root = 2, parent = 2)
                insertLegacySession(1)
                insertLegacySession(2)
                exec("UPDATE sessions SET archived = TRUE WHERE root_agent_id = 1")
                exec("UPDATE agents SET completed = TRUE WHERE agent_id = 3")
                exec("""INSERT INTO agent_commits(agent_id, commit_index, type, created_at, payload_json)
                    VALUES (3, 0, 'error', now(), '{"message":"legacy failure"}')""")
            }
            grantReadOnlySqlRole(db, readPgTestEnv().roCredentials.username, enforceReadOnlyRole = false)
            val source = combined.readText()
            fun migrate(): Pair<Int, String> {
                val env = readPgTestEnv()
                val psql = ProcessBuilder(
                    "psql", "-X", "-w", "-h", env.host, "-p", env.port.toString(),
                    "-d", env.database, "-U", env.appCredentials.username,
                    "-v", "target_schema=${db.config.schema}", "-v", "read_only_role=${env.roCredentials.username}",
                ).redirectErrorStream(true).apply {
                    environment()["PGPASSWORD"] = env.appCredentials.password
                    environment()["PGSSLMODE"] = "disable"
                }.start()
                psql.outputStream.bufferedWriter().use { it.write(source); it.newLine() }
                val output = psql.inputStream.bufferedReader().use { it.readText() }
                return psql.waitFor() to output
            }
            val (code, output) = migrate()
            assertEquals(0, code, output)
            val sql = PostgresAgentSql(db)
            val catalog = sql.query("SELECT root_agent_id::text FROM session_catalog_view WHERE completion_status = 'success'")
            assertEquals(listOf(listOf(JsonPrimitive("1"))), catalog.rows)
            val completed = sql.query("SELECT agent_id::text FROM agents WHERE completion_status = 'success' ORDER BY agent_id")
            assertEquals(listOf(listOf(JsonPrimitive("1")), listOf(JsonPrimitive("3"))), completed.rows)
            val open = sql.query("SELECT agent_id::text FROM agents WHERE completion_status IS NULL ORDER BY agent_id")
            assertEquals(listOf(listOf(JsonPrimitive("2")), listOf(JsonPrimitive("4"))), open.rows)
            val legacyPayload = db.transaction {
                exec("SELECT payload_json FROM agent_commits WHERE type = 'error'") { it.next(); it.getString(1) }
            }
            assertEquals(StableError("legacy failure"), AgentCommitType.Error.decodePayloadJson(checkNotNull(legacyPayload)))
            assertTrue(migrate().first != 0)

            db.migrate(v8ToV9Migration)
            val v10Gate = assertFailsWith<IllegalStateException> { ensureKodexPostgresSchema(db) }
            assertTrue("v$PostgresSchemaVersion" in v10Gate.message.orEmpty(), v10Gate.message)
            val v9Archived = sql.query("SELECT root_agent_id::text, session_lifecycle FROM session_catalog_view ORDER BY root_agent_id")
            assertEquals(
                listOf(
                    listOf(JsonPrimitive("1"), JsonPrimitive("archived")),
                    listOf(JsonPrimitive("2"), JsonPrimitive("active")),
                ),
                v9Archived.rows,
            )
            val v9Completed = sql.query("SELECT agent_id::text, frontier_kind FROM agents WHERE completion_status = 'success' ORDER BY agent_id")
            assertEquals(listOf(listOf(JsonPrimitive("3"), JsonPrimitive("error"))), v9Completed.rows)
        }
    }
}
