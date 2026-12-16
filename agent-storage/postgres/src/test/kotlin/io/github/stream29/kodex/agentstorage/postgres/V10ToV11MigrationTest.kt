package io.github.stream29.kodex.agentstorage.postgres

import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import java.sql.Connection
import java.sql.SQLException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

internal val V10PrivateTables = setOf(
    "scheduled_jobs", "dynamic_events", "event_awaits", "event_interests",
    "sessions", "schedules", "pg_wakeup_outbox", "schema_version",
)

private fun PostgresDatabase.installV10Fixture(name: String) {
    val sql = checkNotNull(PostgresDatabase::class.java.getResource("/V10ToV11$name.sql")).readText()
    transaction {
        (connection.connection as Connection).createStatement().use { it.execute(sql) }
    }
}

internal fun PostgresDatabase.initializeFreshV10(roRole: String) {
    installV10Fixture("Core")
    val ro = quotePostgresIdentifier(roRole)
    val schema = quotePostgresIdentifier(config.schema)
    transaction {
        exec("REVOKE ALL ON ALL TABLES IN SCHEMA $schema FROM PUBLIC, $ro")
        exec("REVOKE ALL ON ALL SEQUENCES IN SCHEMA $schema FROM PUBLIC, $ro")
        exec("GRANT USAGE ON SCHEMA $schema TO $ro")
        exec("GRANT SELECT ON agents, agent_commits, session_catalog_view, agent_timeline_preview_view, acp_client_configs TO $ro")
    }
}

internal fun PostgresDatabase.assertV10RejectedByStartup() {
    for (gate in listOf<(PostgresDatabase) -> Unit>(::requireKodexPostgresSchema, ::ensureKodexPostgresSchema)) {
        val failure = assertFailsWith<IllegalStateException> { gate(this) }
        assertTrue("schema v11" in failure.message.orEmpty(), failure.message)
    }
    assertEquals(10L, scalarLongV10("SELECT version FROM schema_version WHERE singleton"))
}

internal fun PostgresDatabase.runV11Script(
    roRole: String = readPgTestEnv().roCredentials.username,
    appRole: String? = null,
): Pair<Int, String> =
    runMigrationPsql(File(checkNotNull(System.getProperty("kodex.test.migration.v10-to-v11"))), null, roRole, appRole)

internal fun PostgresDatabase.assertV11MigrationRejected(sourceVersion: Int) {
    val (code, output) = runV11Script()
    assertNotEquals(0, code, output)
    assertTrue("Expected PostgreSQL schema_version = 10, found $sourceVersion" in output, output)
    assertEquals(sourceVersion.toLong(), scalarLongV10("SELECT version FROM schema_version WHERE singleton"))
}

internal fun PostgresDatabase.migrateToV11(roRole: String, appRole: String? = null) {
    val (code, output) = runV11Script(roRole, appRole)
    assertEquals(0, code, output)
    assertEquals(11L, scalarLongV10("SELECT version FROM schema_version WHERE singleton"))
    requireKodexPostgresSchema(this)
    ensureKodexPostgresSchema(this)
    verifyReadOnlySqlRole(this, roRole)
    // Also exercised by the v9 → v10 → v11 dual-role fixture.
    transaction {
        if (appRole != null) exec("SET LOCAL ROLE ${quotePostgresIdentifier(appRole)}")
        exec(
            """
            SELECT pg_get_userbyid(relowner) = current_user AS is_owner,
                   has_table_privilege(oid, 'DELETE') AS can_delete,
                   has_table_privilege(oid, 'TRUNCATE') AS can_truncate
            FROM pg_class WHERE oid = 'cloud_settings'::regclass
            """.trimIndent(),
        ) { rows ->
            assertTrue(rows.next())
            assertEquals(rows.getBoolean("is_owner"), rows.getBoolean("can_delete"), "cloud_settings DELETE")
            assertEquals(rows.getBoolean("is_owner"), rows.getBoolean("can_truncate"), "cloud_settings TRUNCATE")
        }
    }
}

private fun PostgresDatabase.assertV11PrivateTables() {
    val cloudTables = transaction {
        exec("SELECT tablename FROM pg_tables WHERE schemaname = current_schema() AND starts_with(tablename, 'cloud_')") {
            buildSet { while (it.next()) add(it.getString(1)) }
        }
    }
    assertEquals(CorePrivateTables.filterTo(mutableSetOf()) { it.startsWith("cloud_") }, cloudTables)
    assertTrue(CorePrivateTables.containsAll(listOf("cloud_oauth_attempts", "cloud_device_auth", "cloud_passkey_challenges")))
    readOnlyDataSource!!.connection.use { ro ->
        for (name in CorePrivateTables + "schema_version") {
            val failure = assertFailsWith<SQLException>(name) {
                ro.createStatement().use { it.executeQuery("SELECT * FROM ${quotePostgresIdentifier(name)} LIMIT 0").close() }
            }
            assertEquals("42501", failure.sqlState, name)
            ro.rollback()
        }
    }
}

val v10ToV11MigrationTest by testSuite {
    test("migration refuses to guess when both credential sources exist without a settings marker") {
        val role = readPgTestEnv().roCredentials.username
        withIsolatedPostgresDatabase(initializeSchema = false, withReadOnlyPool = true) { db ->
            db.initializeFreshV10(role)
            db.installV10Fixture("Cloud")
            db.installV10Fixture("Legacy")
            db.transaction { exec("DELETE FROM cloud_settings") }
            val (code, output) = db.runV11Script()
            assertNotEquals(0, code, output)
            assertTrue("Ambiguous legacy credential layout" in output, output)
            assertEquals(10L, db.scalarLongV10("SELECT version FROM schema_version"))
            assertEquals(1L, db.scalarLongV10("SELECT count(*) FROM cloud_openai_credentials WHERE id = 'legacy'"))
            assertEquals(1L, db.scalarLongV10("SELECT count(*) FROM cloud_providers WHERE id = 'relay'"))
            // A deleted last provider is not evidence that the old table should be replayed.
            db.transaction {
                exec("DELETE FROM cloud_providers")
                exec("""INSERT INTO cloud_settings VALUES (1, '{"toolRouting":{}}', '{}', now())""")
            }
            db.migrateToV11(role)
            assertEquals(0L, db.scalarLongV10("SELECT count(*) FROM cloud_providers"))
            assertEquals(1L, db.scalarLongV10("SELECT count(*) WHERE to_regclass('cloud_openai_credentials') IS NULL"))
        }
    }

    test("fresh v11, full v10 and partially initialized cloud schemas converge including ACLs and constraints") {
        val role = readPgTestEnv().roCredentials.username
        withIsolatedPostgresDatabase(withReadOnlyPool = true) { fresh ->
            requireKodexPostgresSchema(fresh)
            verifyReadOnlySqlRole(fresh, role)
            fresh.assertV11PrivateTables()
            assertEquals(0L, fresh.scalarLongV10("SELECT count(*) FROM cloud_settings"))
            for (partial in listOf(false, true)) {
                withIsolatedPostgresDatabase(initializeSchema = false, withReadOnlyPool = true) { db ->
                    db.initializeFreshV10(role)
                    db.installV10Fixture("Cloud")
                    if (partial) {
                        db.installV10Fixture("Legacy")
                        db.transaction {
                            exec("DROP TABLE cloud_providers, cloud_admin_user, cloud_webauthn_credentials, cloud_environment_shells")
                            exec("ALTER TABLE cloud_environments DROP custom_display_name, DROP host_default_shell, DROP auto_detected_shells_json, DROP default_shell_override")
                            exec("ALTER TABLE cloud_device_tokens DROP role, DROP bound_environment_id")
                            exec("ALTER TABLE cloud_browser_sessions DROP last_seen_at, DROP auth_method, ALTER token_id SET NOT NULL")
                        }
                    }
                    db.transaction {
                        insertTestAgent(1, path = "/root")
                        insertTestAgent(2, root = 1, parent = 1, path = "/child")
                        exec("INSERT INTO sessions(root_agent_id, cwd_environment, cwd_path, name, manually_renamed) VALUES (1, 'stale', '/old', 'kept', true)")
                        val schema = quotePostgresIdentifier(db.config.schema)
                        exec("ALTER DEFAULT PRIVILEGES IN SCHEMA $schema GRANT SELECT ON TABLES TO PUBLIC, ${quotePostgresIdentifier(role)}")
                    }
                    db.assertV10RejectedByStartup()
                    db.migrateToV11(role)
                    db.assertSameCatalogAs(fresh, role)
                    db.assertV11PrivateTables()
                    db.assertV11MigrationRejected(sourceVersion = 11)
                    assertEquals(1L, db.scalarLongV10("SELECT count(*) FROM cloud_backend_metadata WHERE backend_instance_id = 'c56ca1b7-d78b-42d6-b77b-0a8a1f84b325'"))
                    assertEquals(1L, db.scalarLongV10("SELECT count(*) FROM cloud_settings WHERE revision = 1 AND frontend_json = '{\"hooks\":[]}'"))
                    assertEquals(1L, db.scalarLongV10("SELECT count(*) FROM cloud_environments WHERE environment_id = 'fixture' AND next_connection_generation = 0"))
                    assertEquals(1L, db.scalarLongV10("SELECT count(*) FROM cloud_browser_sessions JOIN cloud_device_tokens USING(token_id) WHERE role = 'FrontendClient' AND auth_method = 'device_token'"))
                    assertEquals(1L, db.scalarLongV10("SELECT count(*) FROM session_catalog_view WHERE root_agent_id = 1 AND name = 'kept' AND cwd_environment = '$StorageTestDaemonId' AND cwd_path = '/root'"))
                    assertEquals(1L, db.scalarLongV10("SELECT count(*) FROM agents WHERE agent_id = 2 AND cwd_path = '/child'"))
                    if (partial) {
                        assertEquals(1L, db.scalarLongV10("SELECT count(*) FROM cloud_providers WHERE id = 'legacy' AND generation = 7 AND health = 'refresh_failed'"))
                    } else {
                        assertEquals(1L, db.scalarLongV10("SELECT count(*) FROM cloud_environment_shells WHERE environment_id = 'fixture' AND name = 'bash'"))
                        assertEquals(1L, db.scalarLongV10("SELECT count(*) FROM cloud_providers WHERE id = 'relay' AND capabilities_json = '[\"llm\"]'"))
                    }
                }
            }
        }
    }
}
