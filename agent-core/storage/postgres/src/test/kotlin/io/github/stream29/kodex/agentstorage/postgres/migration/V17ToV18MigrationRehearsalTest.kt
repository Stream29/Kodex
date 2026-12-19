package io.github.stream29.kodex.agentstorage.postgres.migration

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.disable
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.postgres.CorePrivateTables
import io.github.stream29.kodex.agentstorage.postgres.ReadOnlyFunctions
import io.github.stream29.kodex.agentstorage.postgres.ensureKodexPostgresSchema
import io.github.stream29.kodex.eventbus.contract.DynamicEventBody
import io.github.stream29.kodex.eventbus.contract.DynamicEventJson
import io.github.stream29.kodex.eventbus.contract.DynamicEventRecordPayload
import java.sql.DriverManager
import java.sql.SQLException
import java.sql.Statement
import java.util.UUID
import kotlin.test.*

private fun pg(key: String) = System.getenv("KODEX_TEST_PG_$key")
private val database = pg("DATABASE")
private val role = pg("RO_USER") ?: "kodex_sql_ro"
private val app = pg("USER") ?: System.getProperty("user.name")
private val password = pg("PASSWORD").orEmpty()
private val url = "jdbc:postgresql://${pg("HOST") ?: "127.0.0.1"}:${pg("PORT") ?: "5432"}/$database"

private fun enabled(): Boolean {
    if (database.isNullOrBlank()) return false
    if (pg("RO_USER") != null) return true
    return DriverManager.getConnection(url, app, password).use { db ->
        db.createStatement().use { stmt ->
            stmt.executeQuery("SELECT 1 FROM pg_roles WHERE rolname = 'kodex_sql_ro'").use { it.next() }
        }
    }
}

private fun Statement.scalar(sql: String): String = executeQuery(sql).use {
    assertTrue(it.next(), sql)
    it.getString(1)
}

internal val v17ToV18MigrationRehearsalTest by testSuite(
    testConfig = if (enabled()) TestConfig else TestConfig.disable(),
) {
    test("PG17 nonempty upgrade, second run, real SQL login, privacy and both history indexes") {
        val schema = "migration_${UUID.randomUUID().toString().replace("-", "")}"
        val target = "$url?currentSchema=$schema"
        DriverManager.getConnection(url, app, password).use { db ->
            assertEquals(17, db.metaData.databaseMajorVersion)
            db.createStatement().use { owner ->
                owner.execute("CREATE SCHEMA $schema")
                try {
                    db.autoCommit = false
                    owner.execute("SET search_path TO $schema, pg_catalog, pg_temp")
                    ensureKodexPostgresSchema(db, schema)
                    owner.restoreV17()
                    db.commit()
                    db.autoCommit = true
                    val args = arrayOf("--jdbc-url", target, "--user", app, "--password", password, "--ro-role", role)
                    V17ToV18MigrationMain.main(args)
                    val before = owner.scalar("SELECT count(*) FROM agent_commits")
                    V17ToV18MigrationMain.main(args)
                    assertEquals(before, owner.scalar("SELECT count(*) FROM agent_commits"))
                    assertEquals("18", owner.scalar("SELECT version FROM schema_version"))
                    assertEquals("3", owner.scalar("SELECT revert_clock FROM agents WHERE agent_id=1"))
                    assertEquals("0", owner.scalar("SELECT count(*) FROM scheduled_jobs WHERE kind='await.expire'"))
                    assertEquals("kept", owner.scalar("SELECT command_id FROM pg_wakeup_outbox"))
                    assertEquals("1", owner.scalar("SELECT count(*) FROM agent_commits WHERE payload->>'type'='Log.Other.GeminiModelSteps'"))
                    assertEquals("a\uFFFDb\\u0000", owner.scalar("SELECT payload#>>'{content,0,text}' FROM agent_commits WHERE id=1"))
                    assertEquals("8", owner.scalar("SELECT payload->>'lastDispatchedCommitIndex' FROM agent_commits WHERE payload->>'type'='Continuation.Acp'"))
                    assertEquals("2", owner.scalar("SELECT count(*) FROM agent_commits WHERE payload->>'type'='CompactionPoint.Handoff'"))
                    assertEquals("1", owner.scalar("SELECT count(*) FROM pending_events WHERE payload IS NULL AND event_id='agent:1:ask:3:1:resolved'"))
                    assertEquals("3", owner.scalar("SELECT count(*) FROM pending_events"))
                    assertEquals("agent:1:stopped:1", owner.scalar("SELECT event_id FROM pending_events WHERE payload#>>'{body,type}'='agent_stopped'"))
                    val completion = DynamicEventJson.decodeFromString(DynamicEventRecordPayload.serializer(),
                        owner.scalar("SELECT payload FROM pending_events WHERE event_id='agent:1:completed'"))
                    assertEquals("completion-commit:44", assertIs<DynamicEventBody.SubagentCompleted>(completion.body).sourceEventId)
                    assertEquals("cmd", owner.scalar("SELECT payload->>'command_id' FROM agent_commits WHERE agent_id=2 AND commit_type='CompactionPoint'"))
                    assertEquals("1", owner.scalar("SELECT count(*) FROM agent_commits WHERE agent_id=2 AND commit_index=1"))
                    owner.execute("ANALYZE agent_commits")
                    DriverManager.getConnection(target, role, pg("RO_PASSWORD").orEmpty()).use { ro ->
                        ro.createStatement().use { sql ->
                            assertEquals(role, sql.scalar("SELECT current_user"))
                            for (relation in listOf("agents", "session_catalog_view", "agent_timeline_preview_view")) {
                                sql.executeQuery("SELECT * FROM $relation LIMIT 1").use { assertTrue(it.next()) }
                            }
                            assertEquals("completed_success", sql.scalar("SELECT agent_history_frontier(1)"))
                            assertEquals("error", sql.scalar("SELECT agent_history_frontier(1,42)"))
                            assertEquals("0", sql.scalar("SELECT count(*) FROM agent_commits WHERE payload->>'type'='Log.Other.GeminiModelSteps'"))
                            assertEquals("0", sql.scalar("SELECT count(*) FROM agent_timeline_preview_view WHERE preview LIKE '%GeminiModelSteps%'"))
                            for (privateTable in CorePrivateTables + "schema_version") {
                                val denied = assertFailsWith<SQLException> { sql.execute("SELECT * FROM $privateTable LIMIT 1") }
                                assertEquals("42501", denied.sqlState, privateTable)
                            }
                            sql.expectIndex("idx_agent_commits_agent_index_part", "agent_id=2 AND commit_index > 2500")
                            sql.expectIndex("idx_agent_commits_agent_type_index", "agent_id=2 AND commit_type='CompactionPoint'")
                        }
                    }
                } finally {
                    if (!db.autoCommit) {
                        db.rollback()
                        db.autoCommit = true
                    }
                    owner.execute("DROP SCHEMA $schema CASCADE")
                }
            }
        }
    }
}

private fun Statement.expectIndex(name: String, where: String) {
    val query = "SELECT commit_index,part_index,commit_type FROM agent_commits WHERE $where ORDER BY commit_index,part_index LIMIT 8"
    val plan = executeQuery("EXPLAIN (ANALYZE, FORMAT TEXT) $query").use { rows ->
        buildString { while (rows.next()) appendLine(rows.getString(1)) }
    }
    assertContains(plan, name)
    assertContains(plan, "actual time")
}

// Keep all unchanged tables, constraints, sequences, triggers and cloud objects from the real initializer.
private fun Statement.restoreV17() {
    execute("DROP VIEW session_catalog_view, agent_timeline_preview_view")
    execute("DROP TABLE agent_commits, pending_events")
    ReadOnlyFunctions.asReversed().forEach { execute("DROP FUNCTION $it") }
    execute(
        """
        UPDATE schema_version SET version=17;
        ALTER TABLE agents DROP CONSTRAINT agents_revert_clock_check, ALTER COLUMN revert_clock SET DEFAULT 1,
            ADD CONSTRAINT agents_revert_clock_check CHECK(revert_clock >= 1);
        CREATE TABLE agent_commits (
            id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
            agent_id INTEGER NOT NULL REFERENCES agents(agent_id) ON DELETE CASCADE,
            commit_index INTEGER NOT NULL CHECK(commit_index >= 0), ordinal INTEGER NOT NULL DEFAULT 0,
            type TEXT NOT NULL, created_at TIMESTAMPTZ NOT NULL, payload_json TEXT COMPRESSION lz4 NOT NULL,
            source_event_id TEXT COLLATE "C",
            CONSTRAINT agent_commits_responses_provider_id_check CHECK (CASE WHEN type='settings_snapshot' THEN
                CASE WHEN payload_json::jsonb#>>'{runner,type}'='responses' THEN (
                    jsonb_typeof(payload_json::jsonb#>'{runner,providerConfig,providerId}')='string'
                    AND payload_json::jsonb#>>'{runner,providerConfig,providerId}' ~ '[^[:space:]]'
                ) IS TRUE ELSE TRUE END ELSE TRUE END),
            CONSTRAINT idx_agent_commits_agent_index_ordinal UNIQUE(agent_id,commit_index,ordinal)
        );
        CREATE INDEX idx_agent_commits_agent_type_index ON agent_commits(agent_id,type,commit_index,ordinal);
        CREATE UNIQUE INDEX idx_agent_commits_source_event ON agent_commits(agent_id,source_event_id) WHERE source_event_id IS NOT NULL;
        CREATE TABLE dynamic_events(event_id TEXT COLLATE "C" PRIMARY KEY,payload_json TEXT,occurred_at TIMESTAMPTZ,deadline TIMESTAMPTZ,
            CHECK ((payload_json IS NULL AND occurred_at IS NULL AND deadline IS NULL)
                OR (occurred_at IS NULL AND starts_with(event_id,'terminal:') AND payload_json IS NOT NULL)
                OR (occurred_at IS NOT NULL AND payload_json IS NOT NULL AND deadline IS NOT NULL AND deadline >= occurred_at)));
        CREATE INDEX idx_dynamic_events_gc ON dynamic_events(deadline) WHERE occurred_at IS NOT NULL;
        CREATE INDEX idx_terminal_preparing ON dynamic_events(deadline) WHERE occurred_at IS NULL AND deadline IS NOT NULL;
        CREATE SEQUENCE event_await_id_seq AS bigint NO CYCLE;
        CREATE TABLE event_awaits(
            await_id BIGINT PRIMARY KEY CHECK(await_id>0),mode TEXT NOT NULL CHECK(mode IN ('builtin','acp','external','ask_creator')),
            principal TEXT,host_binding JSONB,agent_id INTEGER REFERENCES agents(agent_id) ON DELETE CASCADE,
            epoch BIGINT,ask_id BIGINT,turn_clock BIGINT,lease_id TEXT,prompt_seq BIGINT,call_id TEXT,expires_at TIMESTAMPTZ,
            attach_version BIGINT NOT NULL DEFAULT 0,attach_seq BIGINT NOT NULL DEFAULT 0,attach_claimed BOOLEAN NOT NULL DEFAULT FALSE,
            attach_handle TEXT,active_until TIMESTAMPTZ,attached_until TIMESTAMPTZ,result_json TEXT,consumed_at TIMESTAMPTZ,retain_until TIMESTAMPTZ);
        CREATE UNIQUE INDEX idx_event_awaits_ask_creator_pending ON event_awaits(agent_id,epoch,ask_id) WHERE mode='ask_creator' AND result_json IS NULL;
        CREATE INDEX idx_event_awaits_managed_pending ON event_awaits(await_id) WHERE result_json IS NULL AND mode IN ('builtin','acp');
        CREATE INDEX idx_event_awaits_managed_agent_unconsumed ON event_awaits(agent_id,await_id) WHERE consumed_at IS NULL AND mode IN ('builtin','acp');
        CREATE INDEX idx_event_awaits_managed_resolved_unconsumed ON event_awaits(await_id) WHERE result_json IS NOT NULL AND consumed_at IS NULL AND mode IN ('builtin','acp');
        CREATE INDEX idx_event_awaits_attached_until ON event_awaits(attached_until) WHERE attached_until IS NOT NULL;
        CREATE INDEX idx_event_awaits_retain_until ON event_awaits(retain_until) WHERE retain_until IS NOT NULL;
        CREATE TABLE event_interests(
            event_id TEXT COLLATE "C" NOT NULL REFERENCES dynamic_events(event_id) ON DELETE RESTRICT,
            owner_agent_id INTEGER REFERENCES agents(agent_id) ON DELETE CASCADE,
            await_id BIGINT REFERENCES event_awaits(await_id) ON DELETE CASCADE,owner_epoch BIGINT,position INTEGER,
            CHECK(num_nonnulls(owner_agent_id,await_id)=1), UNIQUE(await_id,position), UNIQUE NULLS NOT DISTINCT(event_id,owner_agent_id,await_id));
        CREATE INDEX idx_event_interests_owner ON event_interests(owner_agent_id,event_id) WHERE owner_agent_id IS NOT NULL;
        CREATE INDEX idx_event_interests_wait_event ON event_interests(event_id,await_id) WHERE await_id IS NOT NULL;
        ALTER TABLE pg_wakeup_outbox ADD COLUMN event_id TEXT COLLATE "C" REFERENCES dynamic_events(event_id) ON DELETE RESTRICT,
            ADD COLUMN dedup_evidence_valid_until_ms BIGINT CHECK(dedup_evidence_valid_until_ms > 0);
        CREATE INDEX idx_wakeup_event ON pg_wakeup_outbox(event_id);
        """,
    )
    for (name in listOf("agent-history-frontier-v15.sql", "agent-commits-private-payload.sql")) {
        execute(checkNotNull(V17ToV18MigrationMain::class.java.getResource("/$name")).readText())
    }
    execute(
        """
        CREATE VIEW session_catalog_view AS
        SELECT agent_id AS root_agent_id,cwd_environment,cwd_path,provider_config,name,archived_at,
               lower(split_part(session_type,'.',2)) AS session_lifecycle,agent_history_frontier(agent_id)='error' AS frontier_is_error,
               created_at,updated_at,session_type FROM agents CROSS JOIN (SELECT 1) AS read_only WHERE parent_agent_id IS NULL;
        INSERT INTO agents(session_type,revert_clock,ask_clock,turn_clock,cwd_environment,cwd_path,provider_config)
            SELECT 'Root.Active',3,3,1,'env','/','{"type":"acp","clientConfigId":"client"}'::jsonb FROM generate_series(1,2);
        INSERT INTO dynamic_events VALUES
            ('agent:1:stopped:1','{"auth_scope":{"agent_id":1},"body":{"type":"agent_stopped","agent_id":1,"turn_clock":1}}',now(),now()+interval '1 hour'),
            ('agent:2:stopped:1','{"auth_scope":{"agent_id":2},"body":{"type":"agent_stopped","agent_id":2,"turn_clock":1}}',now()-interval '2 days',now()-interval '1 day'),
            ('agent:1:ask:3:1:resolved',NULL,NULL,NULL);
        INSERT INTO event_awaits(await_id,mode,agent_id,epoch,call_id) VALUES (42,'builtin',1,3,'wait');
        INSERT INTO event_interests(event_id,await_id,position) VALUES ('agent:1:ask:3:1:resolved',42,1);
        INSERT INTO pg_wakeup_outbox(agent_id,command_id,payload_json,event_id,created_at,dedup_evidence_valid_until_ms)
            VALUES (1,'kept','{}','agent:1:stopped:1',now(),1000);
        INSERT INTO scheduled_jobs(kind,job_key,payload_json,revision,fire_seq,spec_type,scheduled_at,ready_at,status,attempt,max_attempts)
            VALUES ('await.expire','42','{}',1,1,'one_shot',now(),now(),'scheduled',0,1);
        """,
    )
    connection.prepareStatement(
        "INSERT INTO agent_commits(agent_id,commit_index,type,created_at,payload_json) VALUES (1,?,?,now(),?)",
    ).use { stmt ->
        samples.forEachIndexed { index, sample ->
            stmt.setInt(1, index)
            stmt.setString(2, sample.type)
            stmt.setString(3, sample.json)
            stmt.addBatch()
        }
        stmt.executeBatch()
    }
    // Cross a fetch boundary within one group. The remaining history gives the planner a realistic selective lookup.
    execute(
        """
        INSERT INTO agent_commits(agent_id,commit_index,ordinal,type,created_at,payload_json)
            SELECT 2,0,n,'llm_request_meta_compaction',now(),'{"total_tokens":0}' FROM generate_series(1,300) n;
        INSERT INTO agent_commits(agent_id,commit_index,ordinal,type,created_at,payload_json) VALUES
            (2,0,0,'summary_compaction',now(),'{"summary":"test"}'),
            (2,0,301,'message_commit',now(),'{"message":"ok","compaction":{"command_id":"cmd","status":"committed"}}');
        INSERT INTO agent_commits(agent_id,commit_index,type,created_at,payload_json)
            SELECT 2,n,'user_message',now(),'{"type":"user_message","content":[]}' FROM generate_series(1,5000) n;
        """,
    )
}
