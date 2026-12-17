package io.github.stream29.kodex.acp.backend

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.contract.AcpConfigChoice
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentstorage.postgres.ensureKodexPostgresSchema
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import org.postgresql.ds.PGSimpleDataSource
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

val postgresAcpClientConfigStoreTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("current ACP bindings protect their config across completed subagents and archived roots until switched or deleted") {
        val schema = "acp_refs_${UUID.randomUUID().toString().replace("-", "")}"
        val source = PGSimpleDataSource().apply {
            serverNames = arrayOf(checkNotNull(System.getenv("KODEX_TEST_PG_HOST")))
            portNumbers = intArrayOf(checkNotNull(System.getenv("KODEX_TEST_PG_PORT")).toInt())
            databaseName = checkNotNull(System.getenv("KODEX_TEST_PG_DB"))
            user = checkNotNull(System.getenv("KODEX_TEST_PG_USER"))
            password = checkNotNull(System.getenv("KODEX_TEST_PG_PASSWORD"))
            sslMode = "disable"
        }
        source.connection.use { admin ->
            admin.createStatement().use { it.execute("CREATE SCHEMA $schema") }
            try {
                source.currentSchema = schema
                source.connection.use { conn ->
                    conn.autoCommit = false
                    ensureKodexPostgresSchema(conn)
                    conn.createStatement().use {
                        it.execute(
                            """
                            INSERT INTO agents(agent_id, session_type, parent_agent_id, cwd_environment, cwd_path, provider_config) VALUES
                            (1, 'Root.Active', NULL, 'root-env', '/root', '{"type":"responses","providerId":"test-provider","model":"model"}'),
                            (2, 'Subagent', 1, 'acp-env', '/child', '{"type":"acp","clientConfigId":"completed-child"}'),
                            (3, 'Subagent', 1, 'acp-env', '/other', '{"type":"acp","clientConfigId":"archived-root-child"}'),
                            (4, 'Root.Active', NULL, 'acp-env', '/archived-root', '{"type":"acp","clientConfigId":"archived-root"}')
                            """.trimIndent(),
                        )
                    }
                    conn.commit()
                }
                val store = PostgresAcpClientConfigStore(source)
                for (id in listOf("completed-child", "archived-root-child", "archived-root")) {
                    store.upsertClientConfig(id, id, "acp-env", "acp", emptyList(), emptyMap())
                    val conflict = assertFailsWith<AcpClientConfigConflict> { store.deleteClientConfig(id) }
                    val message = conflict.message.orEmpty()
                    assertFalse("active Agent" in message, message)
                    assertFalse("active sessions" in message, message)
                    assertTrue("archived" in message && "completed" in message, message)
                    assertNotNull(store.getClientConfig(id))
                }

                // Completing a subagent does NOT release ACP config protection.
                source.connection.use { conn ->
                    conn.createStatement().use {
                        it.executeUpdate(
                            """INSERT INTO agent_commits(agent_id, commit_index, ordinal, type, created_at, payload_json)
                               VALUES (2, 0, 0, 'agent_completed', now(), '{"outcome":"success"}')""",
                        )
                    }
                }
                assertFailsWith<AcpClientConfigConflict> { store.deleteClientConfig("completed-child") }
                assertNotNull(store.getClientConfig("completed-child"))

                // Archiving owning roots does NOT release ACP config protection for either root or child bindings.
                source.connection.use { conn ->
                    conn.createStatement().use {
                        it.executeUpdate("UPDATE agents SET session_type = 'Root.Archived', archived_at = now() WHERE agent_id IN (1, 4)")
                    }
                }
                assertFailsWith<AcpClientConfigConflict> { store.deleteClientConfig("completed-child") }
                assertFailsWith<AcpClientConfigConflict> { store.deleteClientConfig("archived-root-child") }
                assertFailsWith<AcpClientConfigConflict> { store.deleteClientConfig("archived-root") }

                // Switching a completed subagent away from the ACP config releases protection for that config.
                source.connection.use { conn ->
                    conn.createStatement().use {
                        it.executeUpdate(
                            """
                            UPDATE agents
                            SET provider_config = '{"type":"responses","providerId":"test-provider","model":"model"}'::jsonb
                            WHERE agent_id = 2
                            """.trimIndent(),
                        )
                    }
                }
                assertTrue(store.deleteClientConfig("completed-child"))
                assertNull(store.getClientConfig("completed-child"))
                assertFailsWith<AcpClientConfigConflict> { store.deleteClientConfig("archived-root-child") }
                assertFailsWith<AcpClientConfigConflict> { store.deleteClientConfig("archived-root") }

                // Deleting the owning Sessions releases the remaining ACP config bindings.
                source.connection.use { conn ->
                    conn.createStatement().use {
                        it.executeUpdate("DELETE FROM agents WHERE agent_id IN (1, 4)")
                    }
                }
                assertTrue(store.deleteClientConfig("archived-root-child"))
                assertNull(store.getClientConfig("archived-root-child"))
                assertTrue(store.deleteClientConfig("archived-root"))
                assertNull(store.getClientConfig("archived-root"))
            } finally {
                admin.createStatement().use { it.execute("DROP SCHEMA $schema CASCADE") }
            }
        }
    }

    test("atomic upsert compares jsonb args, interleaves with CAS, and resolves cross-environment conflicts") {
        val schema = "acp_upsert_${UUID.randomUUID().toString().replace("-", "")}"
        val source = PGSimpleDataSource().apply {
            serverNames = arrayOf(checkNotNull(System.getenv("KODEX_TEST_PG_HOST")))
            portNumbers = intArrayOf(checkNotNull(System.getenv("KODEX_TEST_PG_PORT")).toInt())
            databaseName = checkNotNull(System.getenv("KODEX_TEST_PG_DB"))
            user = checkNotNull(System.getenv("KODEX_TEST_PG_USER"))
            password = checkNotNull(System.getenv("KODEX_TEST_PG_PASSWORD"))
            sslMode = "disable"
        }
        source.connection.use { admin ->
            admin.createStatement().use { it.execute("CREATE SCHEMA $schema") }
            try {
                source.currentSchema = schema
                source.connection.use { conn ->
                    conn.autoCommit = false
                    ensureKodexPostgresSchema(conn)
                    conn.commit()
                }
                val store = PostgresAcpClientConfigStore(source)
                val initialArgs = listOf("acp", "--flag", "hello world", "", "--flag")
                val created = store.upsertClientConfig("pg-1", "Agy", "env-1", "agy", initialArgs, mapOf("model" to "m1"))
                assertEquals(initialArgs, created.args)
                assertTrue(created.cachedConfigOptions.isEmpty())

                val opts = listOf(
                    AcpConfigOption(
                        id = "model",
                        name = "Model",
                        currentValue = "m1",
                        options = listOf(AcpConfigChoice("m1", "Model 1")),
                    ),
                )
                val cached = assertNotNull(store.cacheClientConfigOptions(created, opts))
                assertEquals(opts, cached.cachedConfigOptions)

                // Same-environment metadata-only update preserves jsonb-matched cached options.
                val renamed = store.upsertClientConfig("pg-1", "Agy Renamed", "env-1", "agy", initialArgs, mapOf("model" to "m2"))
                assertEquals("Agy Renamed", renamed.name)
                assertEquals(mapOf("model" to "m2"), renamed.defaults)
                assertEquals(opts, renamed.cachedConfigOptions)

                // Cross-environment update throws AcpClientConfigConflict without echoing args or touching row.
                val conflict = assertFailsWith<AcpClientConfigConflict> {
                    store.upsertClientConfig("pg-1", "Moved", "env-2", "agy", listOf("--do-not-echo"), emptyMap())
                }
                assertTrue("pg-1" in conflict.message.orEmpty())
                assertFalse("--do-not-echo" in conflict.message.orEmpty())
                assertEquals(renamed, store.getClientConfig("pg-1"))

                // Reordering args changes jsonb array equality, succeeds in place, and clears cached options to [].
                val reorderedArgs = listOf("--flag", "acp", "hello world", "", "--flag")
                val argsEdited = store.upsertClientConfig("pg-1", "Agy Renamed", "env-1", "agy", reorderedArgs, mapOf("model" to "m2"))
                assertEquals(reorderedArgs, argsEdited.args)
                assertTrue(argsEdited.cachedConfigOptions.isEmpty())
                // Stale CAS from before args change returns null and does not backfill.
                assertNull(store.cacheClientConfigOptions(renamed, opts))
                assertTrue(store.getClientConfig("pg-1")!!.cachedConfigOptions.isEmpty())

                // Fresh CAS succeeds; subsequent command change clears cached options.
                assertNotNull(store.cacheClientConfigOptions(argsEdited, opts))
                val cmdEdited = store.upsertClientConfig("pg-1", "Codex", "env-1", "codex", reorderedArgs, emptyMap())
                assertEquals("codex", cmdEdited.command)
                assertTrue(cmdEdited.cachedConfigOptions.isEmpty())

                // Concurrent cross-environment creation race on the same explicit ID: exactly one wins, one conflicts.
                val outcomes = coroutineScope {
                    val a = async(Dispatchers.IO) {
                        runCatching { store.upsertClientConfig("race-id", "A", "env-a", "agy", emptyList(), emptyMap()) }
                    }
                    val b = async(Dispatchers.IO) {
                        runCatching { store.upsertClientConfig("race-id", "B", "env-b", "agy", emptyList(), emptyMap()) }
                    }
                    listOf(a.await(), b.await())
                }
                assertEquals(1, outcomes.count { it.isSuccess }, outcomes.toString())
                val failed = outcomes.single { it.isFailure }.exceptionOrNull()
                assertTrue(failed is AcpClientConfigConflict, failed.toString())
            } finally {
                admin.createStatement().use { it.execute("DROP SCHEMA $schema CASCADE") }
            }
        }
    }
}
