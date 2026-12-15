package io.github.stream29.kodex.agentstorage.postgres

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import kotlinx.serialization.json.Json
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

private fun idField(id: String): String = ",\"providerId\":${Json.encodeToString(id)}"

private val invalidIds = listOf("", ""","providerId":null""", idField(" \t"), ""","providerId":7""",
    ""","providerId":false""", ""","providerId":{}""", ""","providerId":[]""")

private fun responsesSettings(id: String): String =
    """{"cwd":{"environmentId":"test","path":"/home"},"runner":{"type":"responses","providerConfig":{"model":"m"$id}}}"""

private fun responsesConfig(id: String): String = """{"type":"responses","model":"m"$id}"""

private fun PostgresDatabase.assertProviderChecks() {
    transaction {
        insertTestAgent(1)
        exec("""UPDATE agents SET provider_config = '${responsesConfig(idField("deleted-upstream"))}' WHERE agent_id = 1""")
        exec("""INSERT INTO agent_commits (agent_id, commit_index, type, created_at, payload_json) VALUES (1,0,'settings_snapshot',now(),'${responsesSettings(idField("deleted-upstream"))}')""")
        exec("""UPDATE agents SET provider_config = '{"type":"acp","clientConfigId":"acp-client"}' WHERE agent_id = 1""")
        exec("""INSERT INTO agent_commits (agent_id, commit_index, type, created_at, payload_json) VALUES (1,1,'settings_snapshot',now(),'{"cwd":{"environmentId":"test","path":"/home"},"runner":{"type":"acp","providerConfig":{"clientConfigId":"acp-client"}}}')""")
    }
    for (id in invalidIds) {
        assertEquals("23514", assertFailsWith<PostgresFailure> {
            transaction { exec("""UPDATE agents SET provider_config = '${responsesConfig(id)}' WHERE agent_id = 1""") }
        }.sqlState, id)
        assertEquals("23514", assertFailsWith<PostgresFailure> {
            transaction { exec("""INSERT INTO agent_commits (agent_id, commit_index, type, created_at, payload_json) VALUES (1,2,'settings_snapshot',now(),'${responsesSettings(id)}')""") }
        }.sqlState, id)
        assertFails(id) { Json.decodeFromString<AgentProviderConfig>(responsesConfig(id)) }
        assertFails(id) { Json.decodeFromString<KodexAgentSettings>(responsesSettings(id)) }
    }
    transaction {
        assertEquals(0L to 0L, exec("""
            SELECT
                (SELECT count(*) FROM agent_commits WHERE type = 'settings_snapshot'
                    AND payload_json::jsonb #>> '{runner,type}' = 'responses'
                    AND (jsonb_typeof(payload_json::jsonb #> '{runner,providerConfig,providerId}') = 'string'
                        AND payload_json::jsonb #>> '{runner,providerConfig,providerId}' ~ '[^[:space:]]') IS NOT TRUE),
                (SELECT count(*) FROM agents WHERE provider_config->>'type' = 'responses'
                    AND (jsonb_typeof(provider_config->'providerId') = 'string'
                        AND provider_config->>'providerId' ~ '[^[:space:]]') IS NOT TRUE)
        """.trimIndent()) { rs -> check(rs.next()); rs.getLong(1) to rs.getLong(2) })
    }
}

val responsesProviderIdSchemaTest by testSuite {
    test("fresh schema checks both Responses IDs without requiring a registered provider; ACP still works") {
        withIsolatedPostgresDatabase { it.assertProviderChecks() }
    }

    test("v5 upgrade diagnoses missing IDs, backfills only invalid rows, and preserves strict decoding") {
        withIsolatedPostgresDatabaseSuspend(initializeSchema = false) { db ->
            db.transaction {
                createV6Layout()
                exec("UPDATE schema_version SET version = 5")
                exec("ALTER TABLE agent_commits DROP CONSTRAINT agent_commits_responses_provider_id_check")
                exec("ALTER TABLE agents DROP CONSTRAINT agents_provider_config_check")
                exec("""ALTER TABLE agents ADD CONSTRAINT agents_provider_config_check CHECK (
                    (provider_config->>'type' IN ('responses','acp') AND
                    (provider_config->>'type' <> 'acp' OR
                    (jsonb_typeof(provider_config->'clientConfigId') = 'string' AND
                    provider_config->>'clientConfigId' ~ '[^[:space:]]'))) IS TRUE)""")
                for ((index, invalid) in invalidIds.withIndex()) {
                    val agent = index + 10
                    insertTestAgent(agent)
                    exec("""UPDATE agents SET provider_config = '${responsesConfig(invalid)}' WHERE agent_id = $agent""")
                    exec("""INSERT INTO agent_commits VALUES ($agent,0,'settings_snapshot',now(),'${responsesSettings(invalid)}')""")
                }
                insertTestAgent(99)
                val explicit = idField("must-keep")
                exec("""UPDATE agents SET provider_config = '${responsesConfig(explicit)}' WHERE agent_id = 99""")
                exec("""INSERT INTO agent_commits VALUES (99,0,'settings_snapshot',now(),'${responsesSettings(explicit)}')""")
            }
            val (code, output) = db.psqlMigration(providerIdMigration)
            assertTrue(code != 0 && "agent_commits=${invalidIds.size} and agents=${invalidIds.size}" in output, output)
            db.transaction { assertEquals(5, exec("SELECT version FROM schema_version") { it.next(); it.getInt(1) }) }

            db.migrate(providerIdMigration, "explicit-backfill")
            db.migrate(providerIdMigration)
            db.migrate(v6ToV7Migration)
            db.migrate(v7ToV8Migration)
            db.migrate(v8ToV9Migration)
            val v10Gate = assertFailsWith<IllegalStateException> { requireKodexPostgresSchema(db) }
            assertTrue("v$PostgresSchemaVersion" in v10Gate.message.orEmpty(), v10Gate.message)
            for ((agent, id) in listOf(10 to "explicit-backfill", 99 to "must-keep")) {
                val bound = PostgresAgentStorage(db, AgentId(agent)).getSettingsAt(0).runner.providerConfig
                assertEquals(id, (bound as AgentProviderConfig.Responses).providerId)
                db.transaction {
                    assertEquals(id, exec("SELECT provider_config->>'providerId' FROM agents WHERE agent_id = $agent") {
                        it.next(); it.getString(1)
                    })
                }
            }
            db.assertProviderChecks()
        }
    }
}
