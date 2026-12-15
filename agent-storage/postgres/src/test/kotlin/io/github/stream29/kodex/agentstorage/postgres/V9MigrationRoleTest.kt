package io.github.stream29.kodex.agentstorage.postgres

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import java.sql.SQLException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

val v9MigrationRoleTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("an explicitly named missing reader fails closed; an empty reader still permits migration") {
        withIsolatedPostgresDatabase(initializeSchema = false) { db ->
            db.transaction { createRealV9Schema(db.config.schema, readOnlyRole = null) }
            db.exportV9Manifest().useV9Manifest { (exportCode, exportOutput, staging) ->
                assertEquals(0, exportCode, exportOutput)
                val missing = "${db.config.schema}_missing"
                val (code, output) = db.runV9ToV10Psql(staging, readOnlyRole = missing)
                assertNotEquals(0, code, output)
                assertTrue("Configured read_only_role \"$missing\" does not exist." in output, output)
                assertEquals(9L, db.scalarLongV10("SELECT version FROM schema_version"))

                val (retryCode, retryOutput) = db.runV9ToV10Psql(staging, readOnlyRole = "")
                assertEquals(0, retryCode, retryOutput)
                db.assertV10RejectedByStartup()
                val (upgrade, result) = db.runV11Script(roRole = "")
                assertEquals(0, upgrade, result)
                requireKodexPostgresSchema(db)
            }
        }
    }

    test("inherited app grants roll back the cutover; owner pre-grants support non-owner startup") {
        // Pin SET ROLE to this fixture's only physical connection, including across startup transactions.
        withIsolatedPostgresDatabase(initializeSchema = false, maxPoolSize = 1) { db ->
            val schema = db.config.schema
            val app = "${schema}_app"
            val reader = "${schema}_reader"
            db.transaction {
                exec("CREATE ROLE $app NOLOGIN")
                exec("CREATE ROLE $reader NOLOGIN")
                exec("GRANT $app, $reader TO CURRENT_USER WITH SET TRUE, INHERIT FALSE")
                exec("GRANT $app TO $reader WITH INHERIT TRUE")
            }
            try {
                db.transaction {
                    createRealV9Schema(schema, reader)
                    exec("CREATE TABLE cloud_openai_credentials (id text PRIMARY KEY)")
                    exec("GRANT SELECT ON cloud_openai_credentials TO PUBLIC, $reader")
                    exec(
                        """
                        INSERT INTO agents (agent_id, root_agent_id, cwd_environment, cwd_path, provider_config)
                        VALUES (1, 1, '$StorageTestDaemonId', '.', '{"type":"responses","providerId":"test-provider"}')
                        """.trimIndent(),
                    )
                    exec("INSERT INTO sessions (root_agent_id, cwd_environment, cwd_path) VALUES (1, '$StorageTestDaemonId', '.')")
                    exec(
                        """
                        INSERT INTO schedules (root_agent_id, trigger_at, description, created_at)
                        VALUES (1, '2030-06-01T12:00:00Z', '保留日程', now())
                        """.trimIndent(),
                    )
                    exec("GRANT SELECT, USAGE, UPDATE ON ALL SEQUENCES IN SCHEMA $schema TO PUBLIC, $reader")
                }
                db.exportV9Manifest().useV9Manifest { (exportCode, exportOutput, staging) ->
                    assertEquals(0, exportCode, exportOutput)
                    val (code, output) = db.runV9ToV10Psql(staging, reader, app)
                    assertNotEquals(0, code, output)
                    assertTrue("Privilege verification failed" in output, output)
                    assertTrue("role $reader must not have SELECT on private table $schema.scheduled_jobs" in output, output)
                    assertTrue("role $reader must not have USAGE on sequence $schema.scheduler_ticket_seq" in output, output)
                    assertEquals(9L, db.scalarLongV10("SELECT version FROM schema_version"))
                    assertEquals(
                        "保留日程",
                        db.scalarStringV10("SELECT description FROM schedules WHERE trigger_at = '2030-06-01T12:00:00Z' AND cron IS NULL"),
                    )
                    assertEquals(
                        0L,
                        db.scalarLongV10(
                            """
                            SELECT count(*) FROM pg_class WHERE relnamespace = current_schema()::regnamespace
                            AND relname IN ('scheduled_jobs','dynamic_events','event_awaits','event_interests',
                                            'scheduler_ticket_seq','terminal_ref_seq','event_await_id_seq')
                            """.trimIndent(),
                        ),
                    )
                    assertEquals(0L, db.scalarLongV10("SELECT has_table_privilege('$app', 'agents', 'INSERT')::int"))
                    assertEquals(1L, db.scalarLongV10("SELECT has_sequence_privilege('$reader', 'schedules_schedule_id_seq', 'UPDATE')::int"))

                    db.transaction { exec("REVOKE $app FROM $reader") }
                    val (retryCode, retryOutput) = db.runV9ToV10Psql(staging, reader, app)
                    assertEquals(0, retryCode, retryOutput)
                }

                db.assertV10RejectedByStartup()
                assertEquals(0L, db.scalarLongV10("SELECT has_table_privilege('$reader', 'cloud_openai_credentials', 'SELECT')::int"))
                val (missingWriter, reason) = db.runV11Script(reader)
                assertNotEquals(0, missingWriter, reason)
                assertTrue("app_role" in reason, reason)
                db.assertV10RejectedByStartup()
                db.migrateToV11(reader, app)

                assertEquals(
                    0L,
                    db.scalarLongV10(
                        """
                        SELECT count(*) FROM pg_class WHERE relnamespace = current_schema()::regnamespace
                        AND relkind IN ('r', 'S') AND relowner <> (SELECT relowner FROM pg_class WHERE oid = 'schema_version'::regclass)
                        """.trimIndent(),
                    ),
                )
                val sequences = db.transaction {
                    exec("SELECT relname FROM pg_class WHERE relnamespace = current_schema()::regnamespace AND relkind = 'S'") { rows ->
                        buildList { while (rows.next()) add(rows.getString(1)) }
                    }!!
                }
                assertEquals(7, sequences.size) // Four v9 identities and three standalone sequences.
                db.asMigrationRole(app) {
                    ensureKodexPostgresSchema(db)
                    assertFalse(canGrantReadOnlySqlRole(db, reader, enforceReadOnlyRole = false))
                    verifyReadOnlySqlRole(db, reader)
                    assertEquals(0L, db.scalarLongV10("SELECT has_schema_privilege(current_schema(), 'CREATE')::int"))
                    assertEquals(1L, db.scalarLongV10("SELECT count(*) FROM scheduled_jobs WHERE kind = 'schedule.fire' AND job_key = '1'"))
                    for (sequence in sequences) {
                        assertTrue(db.scalarLongV10("SELECT nextval('$sequence')") > 0, sequence)
                        assertEquals(0L, db.scalarLongV10("SELECT has_sequence_privilege('$sequence', 'UPDATE')::int"), sequence)
                    }
                }
                db.asMigrationRole(reader) {
                    assertEquals(1L, db.scalarLongV10("SELECT * FROM agents"))
                    db.jdbcDataSource.connection.use { connection ->
                        connection.createStatement().use { statement ->
                            for (relation in CorePrivateTables + "schema_version" + sequences) {
                                val failure = assertFailsWith<SQLException>(relation) {
                                    statement.executeQuery("SELECT * FROM ${quotePostgresIdentifier(relation)}").close()
                                }
                                assertEquals("42501", failure.sqlState, relation)
                            }
                        }
                    }
                }
                db.transaction { exec("GRANT $app TO $reader WITH INHERIT TRUE") }
                db.asMigrationRole(app) {
                    val failure = assertFailsWith<IllegalStateException> { verifyReadOnlySqlRole(db, reader) }
                    assertTrue("failed privilege verification" in failure.message.orEmpty(), failure.message)
                }
            } finally {
                db.transaction {
                    // Remove schema-local ACLs and default privileges before dropping the cluster-wide roles.
                    exec("DROP SCHEMA IF EXISTS ${quotePostgresIdentifier(schema)} CASCADE")
                    exec("DROP ROLE $reader, $app")
                }
            }
        }
    }
}

private fun PostgresDatabase.asMigrationRole(role: String, block: () -> Unit) {
    transaction { exec("SET ROLE $role") }
    try {
        assertEquals(role, scalarStringV10("SELECT current_user"))
        block()
        assertEquals(role, scalarStringV10("SELECT current_user"))
    } finally {
        transaction { exec("RESET ROLE") }
    }
}
