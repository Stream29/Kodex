package io.github.stream29.kodex.agentstorage.postgres

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SubagentCreationMode
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningContext
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ReasoningSummary
import io.github.stream29.kodex.openai.RequestUserInputMode
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.jetbrains.exposed.v1.jdbc.selectAll
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// Restore exactly the v4 layout at the relations changed by this migration. All other tables
// (including control settlements and owner fencing) are unchanged from the v4 baseline.
private fun PostgresDatabase.restoreV4(writeVersionMarker: Boolean) = transaction {
    createV6Layout()
    exec("ALTER TABLE agent_commits DROP CONSTRAINT agent_commits_responses_provider_id_check")
    exec("DROP VIEW session_catalog_view")
    exec("ALTER TABLE agents DROP COLUMN cwd_environment, DROP COLUMN cwd_path, DROP COLUMN provider_config")
    exec("ALTER TABLE sessions RENAME COLUMN cwd_environment TO environment_id")
    exec("ALTER TABLE sessions RENAME COLUMN cwd_path TO cwd")
    exec("ALTER TABLE sessions ALTER COLUMN cwd DROP NOT NULL")
    exec("ALTER TABLE sessions ADD COLUMN runner_kind TEXT NOT NULL CHECK (runner_kind IN ('responses', 'acp')), ADD COLUMN client_config_id TEXT")
    exec("ALTER TABLE sessions ADD CONSTRAINT sessions_runner_client_check CHECK ((runner_kind = 'responses' AND client_config_id IS NULL) OR (runner_kind = 'acp' AND client_config_id IS NOT NULL))")
    exec("CREATE INDEX idx_sessions_client_config ON sessions(client_config_id) WHERE client_config_id IS NOT NULL")
    exec("CREATE VIEW session_catalog_view AS SELECT root_agent_id, environment_id, runner_kind, client_config_id, name, cwd, archived, created_at, updated_at FROM sessions OFFSET 0")
    if (writeVersionMarker) exec("UPDATE schema_version SET version = 4") else exec("DROP TABLE schema_version")
    exec("CREATE TABLE cloud_settings (singleton_key INTEGER PRIMARY KEY CHECK (singleton_key = 1), backend_json TEXT NOT NULL, frontend_json TEXT NOT NULL, updated_at TIMESTAMPTZ NOT NULL)")
}

internal fun PostgresDatabase.psqlMigration(name: String, backfill: String? = null): Pair<Int, String> {
    val script = File(checkNotNull(System.getProperty("kodex.test.migration.$name")))
    val env = readPgTestEnv()
    val process = ProcessBuilder(buildList {
        addAll(listOf("psql", "-X", "-w", "-h", env.host, "-p", env.port.toString(),
            "-d", env.database, "-U", env.appCredentials.username, "-v", "target_schema=${config.schema}"))
        addAll(listOf("-v", "read_only_role=${env.roCredentials.username}"))
        if (backfill != null) addAll(listOf("-v", "backfill_provider_id=$backfill"))
        addAll(listOf("-f", script.absolutePath))
    }).redirectErrorStream(true).apply {
        environment()["PGPASSWORD"] = env.appCredentials.password
        environment()["PGSSLMODE"] = "disable"
    }.start()
    val output = process.inputStream.bufferedReader().use { it.readText() }
    return process.waitFor() to output
}

internal fun PostgresDatabase.migrate(name: String, backfill: String? = null) {
    val (exitCode, output) = psqlMigration(name, backfill)
    assertEquals(0, exitCode, output)
}

private const val cwdMigration = "agent-cwd-and-provider-config"
internal const val providerIdMigration = "require-responses-provider-id"

val agentCwdMigrationTest by testSuite {
    test("v3 snapshot history, ACP/Responses projections, control owners, defaults and read-only role migrate through v4 v5 v6 v7") {
        withIsolatedPostgresDatabaseSuspend(initializeSchema = false, withReadOnlyPool = true) { db ->
            db.restoreV4(writeVersionMarker = true)
            db.transaction {
                exec("DROP TABLE agent_control_settlements")
                exec("ALTER TABLE agents DROP COLUMN owner_revision, DROP COLUMN owner_lease_id")
                exec("UPDATE schema_version SET version = 3")
                exec("INSERT INTO agents(agent_id, root_agent_id, parent_agent_id) VALUES (10, 10, NULL), (11, 10, 10), (12, 12, NULL)")
                exec("INSERT INTO sessions(root_agent_id, environment_id, cwd, runner_kind, client_config_id, name, archived, created_at, updated_at, manually_renamed) VALUES (10, 'root-env', '/stale', 'responses', NULL, 'Root title', FALSE, now(), now(), TRUE), (12, 'acp-env', '/acp', 'acp', 'acp-root', 'Archived', TRUE, now(), now(), FALSE)")
                exec("INSERT INTO cloud_settings VALUES (1, '{\"newSession\":{\"providerId\":\"cloud-provider\",\"model\":\"model-default\",\"reasoningEffort\":\"high\",\"serviceTier\":\"flex\",\"requestUserInputMode\":\"no_question\"},\"other\":true}', '{}', now())")
                exec(
                    """
                    INSERT INTO agent_commits(agent_id, commit_index, type, created_at, payload_json) VALUES
                    (10, 0, 'settings_snapshot', now(), '{"environmentId":"root-env","cwd":"/start","runner":{"type":"responses","model":"model-0"}}'),
                    (10, 4, 'settings_snapshot', now(), '{"environmentId":"root-env","cwd":"/current","name":"Root title","threadId":"thread","turnId":"turn","windowNumber":5,"firstWindowId":"first","previousWindowId":"previous","windowId":"window","autoCompactionTokenLimit":4000,"requestUserInputMode":"no_question","plan":{"plan":[{"step":"retain step","status":"in_progress"}]},"goal":{"objective":"retain goal","status":"active","tokenBudget":8000},"instructions":"retain","subagentCreationMode":"reject","runner":{"type":"responses","providerId":"root-provider","model":"model-4","reasoning":{"effort":"high","summary":"detailed","context":"all_turns"},"serviceTier":"priority","turnState":"turn-state","previousResponseId":"response","parallelToolCalls":true,"promptCacheKey":"cache","installationId":"install","sessionId":"session"}}'),
                    (11, 0, 'settings_snapshot', now(), '{"environmentId":"child-env","cwd":"/child/start","runner":{"type":"responses","model":"child-model"}}'),
                    (11, 3, 'settings_snapshot', now(), '{"environmentId":"child-env","cwd":"/child/current","runner":{"type":"acp","clientConfigId":"acp-child","configOverrides":{"model":"override"},"externalSessionId":"external"}}'),
                    (12, 0, 'settings_snapshot', now(), '{"environmentId":"acp-env","cwd":"/acp","runner":{"type":"acp","clientConfigId":"acp-root"}}')
                    """.trimIndent(),
                )
            }
            assertFailsWith<IllegalStateException> { requireKodexPostgresSchema(db) }
            fun version() = db.transaction { exec("SELECT version FROM schema_version") { it.next(); it.getInt(1) } }
            assertEquals(3, version())
            db.migrate("agent-control-settlements")
            assertEquals(4, version())
            db.transaction {
                exec("UPDATE agents SET owner_revision = 3, owner_lease_id = 'active-lease' WHERE agent_id = 11")
                exec("INSERT INTO agent_control_settlements VALUES (11, 'command', 'fingerprint', '{\"type\":\"applied\",\"epoch\":1,\"commitIndex\":3}', now())")
            }
            db.migrate(cwdMigration)
            assertEquals(5, version())
            val (code, output) = db.psqlMigration(providerIdMigration)
            assertTrue(code != 0)
            assertTrue("agent_commits=2 and agents=0" in output, output)
            db.migrate(cwdMigration)
            db.migrate(providerIdMigration, "backfilled")
            db.migrate(providerIdMigration, "must-not-overwrite")
            assertEquals(6, version())
            val missingCount = db.transaction {
                exec(
                    """
                    SELECT
                        (SELECT count(*) FROM agents WHERE provider_config->>'type' = 'responses'
                            AND NULLIF(btrim(provider_config->>'providerId'), '') IS NULL) +
                        (SELECT count(*) FROM agent_commits WHERE type = 'settings_snapshot'
                            AND payload_json::jsonb#>>'{runner,type}' = 'responses'
                            AND NULLIF(btrim(payload_json::jsonb#>>'{runner,providerConfig,providerId}'), '') IS NULL)
                    """.trimIndent(),
                ) { it.next(); it.getLong(1) }
            }
            assertEquals(0L, missingCount)
            db.transaction {
                assertEquals(3L to "active-lease", exec("SELECT owner_revision, owner_lease_id FROM agents WHERE agent_id = 11") {
                    check(it.next()); it.getLong(1) to it.getString(2)
                })
                assertEquals(
                    Json.parseToJsonElement("""{"type":"applied","epoch":1,"commitIndex":3}"""),
                    exec("SELECT result_json FROM agent_control_settlements WHERE agent_id = 11 AND command_id = 'command' AND payload_fingerprint = 'fingerprint'") {
                        check(it.next()); Json.parseToJsonElement(it.getString(1))
                    },
                )
                val legacyCursors = exec("""
                    SELECT payload_json::jsonb->'runner' FROM agent_commits
                    WHERE type = 'settings_snapshot' ORDER BY agent_id, commit_index
                """.trimIndent()) { rows ->
                    buildList { while (rows.next()) add(Json.parseToJsonElement(rows.getString(1)).jsonObject) }
                }.orEmpty()
                assertEquals("turn-state", legacyCursors[1].getValue("turnState").jsonPrimitive.content)
                assertEquals("response", legacyCursors[1].getValue("previousResponseId").jsonPrimitive.content)
                assertEquals("external", legacyCursors[3].getValue("externalSessionId").jsonPrimitive.content)
                exec("UPDATE agents SET owner_lease_id = NULL WHERE agent_id = 11")
                exec("""
                    INSERT INTO acp_client_configs (config_id, name, environment_id, command, updated_at)
                    VALUES ('acp-child', 'Child', 'child-env', 'acp', now()),
                           ('acp-root', 'Root', 'acp-env', 'acp', now())
                """.trimIndent())
            }
            db.migrate(v6ToV7Migration)
            assertEquals(7, version())
            db.migrate(v7ToV8Migration)
            assertEquals(8, version())
            db.migrate(v8ToV9Migration)
            assertEquals(9, version())
            val v10Gate = assertFailsWith<IllegalStateException> { requireKodexPostgresSchema(db) }
            assertTrue("v$PostgresSchemaVersion" in v10Gate.message.orEmpty(), v10Gate.message)
            grantReadOnlySqlRole(db, readPgTestEnv().roCredentials.username, enforceReadOnlyRole = false)

            val sql = PostgresAgentSql(db)
            val agents = sql.query("SELECT agent_id, cwd_environment, cwd_path, provider_config::text FROM agents ORDER BY agent_id")
            assertNull(agents.error)
            val agentRows = assertNotNull(agents.rows)
            assertEquals(3, agentRows.size)
            val expectedProviders = listOf(
                AgentProviderConfig.Responses("root-provider", OpenAiModelId("model-4"), ReasoningEffort.High, ServiceTier.Fast),
                AgentProviderConfig.Acp("acp-child", mapOf("model" to "override")),
                AgentProviderConfig.Acp("acp-root"),
            )
            assertEquals(expectedProviders, agentRows.map { Json.decodeFromString<AgentProviderConfig>(it[3].jsonPrimitive.content) })
            assertEquals(
                expectedProviders.map { Json.parseToJsonElement(Json.encodeToString<AgentProviderConfig>(it)) },
                agentRows.map { Json.parseToJsonElement(it[3].jsonPrimitive.content) },
            )
            assertEquals(listOf("/current", "/child/current", "/acp"), agentRows.map { it[2].jsonPrimitive.content })
            val historical = sql.query("SELECT payload_json FROM agent_commits WHERE type = 'settings_snapshot' ORDER BY agent_id, commit_index")
            assertNull(historical.error)
            val historicalRows = assertNotNull(historical.rows)
            val snapshots = historicalRows.map { OpenAiJsonCodec.decodeFromString<KodexAgentSettings>(it.single().jsonPrimitive.content) }
            assertEquals(5, snapshots.size)
            assertEquals(listOf("backfilled", "root-provider", "backfilled"), snapshots
                .mapNotNull { (it.runner.providerConfig as? AgentProviderConfig.Responses)?.providerId })
            assertEquals(
                listOf("/start", "/current", "/child/start", "/child/current", "/acp"),
                snapshots.map { it.cwd.path },
            )
            val actualStorage = listOf(10, 11, 12).flatMap {
                PostgresAgentStorage(db, AgentId(it)).getFirstCommitsIn(0..Int.MAX_VALUE, setOf(AgentCommitType.SettingsSnapshot))
                    .map { row -> row.commit }
            }
            assertEquals(snapshots, actualStorage)
            assertEquals(AgentCwd("child-env", "/child/current"), PostgresAgentStorage(db, AgentId(11)).getWorkspace())
            val root = snapshots[1]
            assertEquals(listOf("thread", "turn", "first", "previous", "window", "retain"), listOf(root.threadId, root.turnId, root.firstWindowId, root.previousWindowId, root.windowId, root.instructions))
            assertEquals(5L, root.windowNumber)
            assertEquals(4000L, root.autoCompactionTokenLimit)
            assertEquals(RequestUserInputMode.NoQuestion, root.requestUserInputMode)
            assertEquals(SubagentCreationMode.Reject, root.subagentCreationMode)
            assertEquals("retain step", root.plan.plan.single().step)
            assertEquals("retain goal", root.goal?.objective)
            for (snapshot in listOf(root, snapshots[3])) {
                val encodedRunner = Json.parseToJsonElement(Json.encodeToString(snapshot)).jsonObject.getValue("runner").jsonObject
                assertTrue("type" in encodedRunner)
                assertTrue("type" !in encodedRunner.getValue("providerConfig").jsonObject)
            }
            val responses = root.runner as AgentRunnerSettings.Responses
            assertEquals(ReasoningSummary.Detailed, responses.reasoningSummary)
            assertEquals(ReasoningContext.AllTurns, responses.reasoningContext)
            assertEquals(listOf("cache", "install", "session"), listOf(responses.promptCacheKey, responses.installationId, responses.sessionId))
            assertTrue(responses.parallelToolCalls)

            val catalog = sql.query("SELECT cwd_environment, cwd_path, provider_config::text FROM session_catalog_view ORDER BY root_agent_id")
            assertNull(catalog.error)
            assertEquals(listOf(expectedProviders[0], expectedProviders[2]), assertNotNull(catalog.rows).map {
                Json.decodeFromString<AgentProviderConfig>(it[2].jsonPrimitive.content)
            })
            db.transaction {
                val rows = SessionCatalogViewTable.selectAll().map { it.toPostgresSessionCatalogRow() }.sortedBy { it.rootAgentId.value }
                assertEquals(listOf(AgentCwd("root-env", "/current"), AgentCwd("acp-env", "/acp")), rows.map { it.cwd })
                assertEquals(listOf("Root title", "Archived"), rows.map { it.name })
                assertEquals(listOf(expectedProviders[0], expectedProviders[2]), rows.map { it.providerConfig })
                assertEquals(SessionLifecycle.Active, rows[0].lifecycle)
                assertTrue(rows[1].lifecycle.isArchived)
                assertNull(exec("SELECT completion_status FROM agents WHERE agent_id = 12") { it.next(); it.getString(1) })
                assertEquals(true, exec("SELECT manually_renamed FROM sessions WHERE root_agent_id = 10") { it.next(); it.getBoolean(1) })
                val defaultSettings = exec("SELECT backend_json::jsonb->'newSession' FROM cloud_settings") {
                    it.next()
                    Json.decodeFromString<KodexNewSessionSettings>(it.getString(1))
                }
                assertEquals(
                    KodexNewSessionSettings(
                        providerConfig = AgentProviderConfig.Responses("cloud-provider", OpenAiModelId("model-default"), ReasoningEffort.High, ServiceTier.Flex).toSelection(),
                        requestUserInputMode = RequestUserInputMode.NoQuestion,
                    ),
                    defaultSettings,
                )
            }
            assertEquals(PostgresAgentSqlError.DENIED, sql.query("SELECT * FROM cloud_settings").error?.code)
        }
    }

    test("invalid historical snapshots roll back the whole migration") {
        withIsolatedPostgresDatabase(initializeSchema = false) { db ->
            db.restoreV4(writeVersionMarker = false)
            db.transaction {
                exec("INSERT INTO agents(agent_id, root_agent_id) VALUES (10, 10)")
                exec("INSERT INTO sessions(root_agent_id, environment_id, cwd, runner_kind) VALUES (10, 'env', '/old', 'responses')")
                exec("INSERT INTO agent_commits VALUES (10, 0, 'settings_snapshot', now(), '{\"environmentId\":\"env\",\"cwd\":\"/old\",\"runner\":{\"type\":\"responses\",\"model\":\"old\"}}'), (10, 1, 'settings_snapshot', now(), '{\"environmentId\":\"env\",\"cwd\":\"/new\",\"runner\":{\"type\":\"unknown\"}}')")
            }
            assertTrue(db.psqlMigration(cwdMigration).first != 0)
            db.transaction {
                assertEquals(true, exec("SELECT to_regclass('schema_version') IS NULL") { it.next(); it.getBoolean(1) })
                assertEquals("/old", exec("SELECT payload_json::jsonb->>'cwd' FROM agent_commits WHERE commit_index = 0") { it.next(); it.getString(1) })
            }
        }
    }

    test("v3 to v7 cutover can retry earlier migrations before v7") {
        withIsolatedPostgresDatabase(initializeSchema = false) { db ->
            db.restoreV4(writeVersionMarker = true)
            db.transaction {
                exec("DROP TABLE agent_control_settlements")
                exec("ALTER TABLE agents DROP COLUMN owner_revision, DROP COLUMN owner_lease_id")
                exec("UPDATE schema_version SET version = 3")
            }
            assertTrue(db.psqlMigration(cwdMigration).first != 0)
            repeat(2) {
                db.migrate("agent-control-settlements")
                db.migrate(cwdMigration)
                db.migrate(providerIdMigration)
            }
            db.migrate(v6ToV7Migration)
            db.migrate(v7ToV8Migration)
            db.migrate(v8ToV9Migration)
            val v10Gate = assertFailsWith<IllegalStateException> { requireKodexPostgresSchema(db) }
            assertTrue("v$PostgresSchemaVersion" in v10Gate.message.orEmpty(), v10Gate.message)
        }
    }
}
