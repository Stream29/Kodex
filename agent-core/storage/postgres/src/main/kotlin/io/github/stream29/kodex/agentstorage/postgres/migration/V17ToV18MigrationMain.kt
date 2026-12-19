package io.github.stream29.kodex.agentstorage.postgres.migration

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.encodePayloadJson
import io.github.stream29.kodex.agentstorage.postgres.*
import io.github.stream29.kodex.eventbus.postgres.quotePostgresIdentifier
import kotlinx.serialization.json.Json
import java.sql.Connection
import java.sql.DriverManager
import java.sql.Statement
import java.time.OffsetDateTime

public object V17ToV18MigrationMain {
    @JvmStatic
    public fun main(args: Array<String>) {
        val options = mutableMapOf<String, String>()
        for (pair in args.asList().chunked(2)) {
            require(pair.size == 2 && pair.first() in setOf("--jdbc-url", "--user", "--password", "--ro-role")) {
                "Expected --jdbc-url URL --user USER [--password PASSWORD] [--ro-role ROLE]"
            }
            require(options.put(pair.first(), pair.last()) == null) { "Duplicate option ${pair.first()}" }
        }
        val url = options["--jdbc-url"] ?: requireNotNull(System.getenv("KODEX_DB_URL")) { "Missing KODEX_DB_URL" }
        val user = options["--user"] ?: System.getenv("KODEX_DB_USER") ?: "kodex_app"
        val password = options["--password"] ?: System.getenv("KODEX_DB_PASSWORD")
        val role = options["--ro-role"] ?: System.getenv("KODEX_DB_RO_ROLE") ?: "kodex_sql_ro"
        DriverManager.getConnection(url, user, password).use { db ->
            db.autoCommit = false
            try {
                db.createStatement().use { it.migrate(role) }
                db.commit()
            } catch (failure: Throwable) {
                runCatching { db.rollback() }.exceptionOrNull()?.let(failure::addSuppressed)
                throw failure
            }
        }
        println("PostgreSQL schema v18 ready")
    }
}

private fun Statement.long(sql: String): Long = executeQuery(sql).use { rows ->
    check(rows.next())
    rows.getLong(1)
}

private fun Statement.migrate(role: String) {
    val schema = checkNotNull(connection.schema)
    val s = quotePostgresIdentifier(schema)
    execute("SET LOCAL search_path TO $s, pg_catalog, pg_temp")
    execute("LOCK TABLE schema_version IN ACCESS EXCLUSIVE MODE")
    val version = long("SELECT version FROM schema_version WHERE singleton")
    if (version == 18L) return
    check(version == 17L && PostgresSchemaVersion == 18) { "Expected schema 17, found $version" }
    execute(
        "LOCK TABLE agents, agent_commits, dynamic_events, event_awaits, event_interests, pg_wakeup_outbox, " +
            "scheduled_jobs IN ACCESS EXCLUSIVE MODE",
    )

    // Use the shared table as the staging contract. A temporary FK to permanent agents is illegal.
    val ddl = PostgresV18TablesSql
    val shape = ddl.substringBefore(';')
        .replace("CREATE TABLE agent_commits (", "CREATE TEMP TABLE mig_commits (old_ordinal INTEGER,")
        .replace(" REFERENCES agents(agent_id) ON DELETE CASCADE", "")
    execute("$shape ON COMMIT DROP")
    val high = long(
        """SELECT greatest(coalesce(max(id), 0),
            coalesce(pg_sequence_last_value(pg_get_serial_sequence('agent_commits','id')::regclass), 0))
            FROM agent_commits""",
    )
    val groups = connection.stageHistory(high)
    check(groups == long("SELECT count(*) FROM (SELECT DISTINCT agent_id, commit_index FROM agent_commits) g"))
    val constraints = executeQuery(
        """SELECT conname, pg_get_constraintdef(oid)
           FROM pg_constraint WHERE conrelid = 'pg_temp.mig_commits'::regclass AND contype IN ('u','c')""",
    ).use { rows ->
        buildList {
            while (rows.next()) {
                val name = rows.getString(1).replaceFirst("mig_commits_", "agent_commits_")
                add("ADD CONSTRAINT ${quotePostgresIdentifier(name)} ${rows.getString(2)}")
            }
        }.joinToString()
    }
    execute(
        """
        DROP VIEW agent_timeline_preview_view, session_catalog_view;
        DROP FUNCTION agent_history_frontier(integer, integer);
        DROP FUNCTION agent_history_position(integer, integer);
        DROP POLICY agent_commits_private_payload ON agent_commits;
        DROP POLICY agent_commits_access ON agent_commits;
        DROP INDEX idx_agent_commits_agent_type_index, idx_agent_commits_source_event;
        ALTER TABLE agent_commits DROP CONSTRAINT idx_agent_commits_agent_index_ordinal,
            DROP CONSTRAINT agent_commits_commit_index_check, DROP CONSTRAINT agent_commits_responses_provider_id_check;
        TRUNCATE agent_commits;
        ALTER TABLE agent_commits RENAME COLUMN ordinal TO part_index;
        ALTER TABLE agent_commits RENAME COLUMN type TO commit_type;
        ALTER TABLE agent_commits RENAME COLUMN payload_json TO payload;
        ALTER TABLE agent_commits ALTER COLUMN payload SET COMPRESSION DEFAULT;
        ALTER TABLE agent_commits ALTER COLUMN commit_index TYPE BIGINT, ALTER COLUMN payload TYPE JSONB USING payload::jsonb;
        INSERT INTO agent_commits (id,agent_id,commit_index,part_index,commit_type,created_at,payload,source_event_id)
            OVERRIDING SYSTEM VALUE
            SELECT id,agent_id,commit_index,part_index,commit_type,created_at,payload,source_event_id FROM mig_commits;
        ALTER TABLE agent_commits $constraints;
        ALTER TABLE agents DROP CONSTRAINT agents_revert_clock_check, ALTER COLUMN revert_clock SET DEFAULT 0,
            ADD CONSTRAINT agents_revert_clock_check CHECK (revert_clock >= 0);
        """,
    )
    execute(ddl.substringAfter(';').substringBefore("CREATE TABLE pg_wakeup_outbox"))
    execute(PostgresV18HistorySql)
    migrateEvents()
    val ro = quotePostgresIdentifier(role)
    val readable = "agents, agent_commits, session_catalog_view, agent_timeline_preview_view, acp_client_configs"
    execute(
        """
        REVOKE CREATE ON SCHEMA $s FROM $ro;
        REVOKE ALL ON TABLE $readable, schema_version, ${CorePrivateTables.joinToString()} FROM PUBLIC, $ro;
        REVOKE ALL ON ALL SEQUENCES IN SCHEMA $s FROM PUBLIC, $ro;
        GRANT USAGE ON SCHEMA $s TO $ro;
        GRANT SELECT ON TABLE $readable TO $ro;
        GRANT EXECUTE ON FUNCTION ${ReadOnlyFunctions.joinToString()} TO $ro;
        """,
    )
    check(groups == long(
        """SELECT count(*) FROM (SELECT agent_id,commit_index FROM agent_commits GROUP BY agent_id,commit_index
           HAVING min(part_index) = 0 AND max(part_index) + 1 = count(*)) g""",
    )) { "Missing or discontinuous commit groups" }
    check(long("""SELECT count(*) FROM pg_class WHERE relnamespace = current_schema()::regnamespace AND
        relname IN ('event_await_id_seq','event_interests','event_awaits','dynamic_events')""") == 0L)
    check(executeUpdate("UPDATE schema_version SET version = $PostgresSchemaVersion WHERE singleton AND version = 17") == 1)
    ensureKodexPostgresSchema(connection, schema)
    // setval is not rolled back. Leave it to the very end; never recycle an old completion identity.
    long("""SELECT setval(pg_get_serial_sequence('agent_commits','id'), greatest(n,1), n > 0)
        FROM (SELECT greatest(coalesce(max(id),0),$high) n FROM agent_commits) ids""")
}

private const val OrderedHistory = """
    SELECT c.*, a.revert_clock, c.id = last_switch.id AS active_switch
    FROM agent_commits c JOIN agents a USING (agent_id)
    LEFT JOIN (
        SELECT DISTINCT ON (agent_id) agent_id, id FROM agent_commits
        WHERE type IN ('switch_handoff','switch_boundary','summary_compaction','compaction_replay')
        ORDER BY agent_id,commit_index DESC,ordinal DESC
    ) last_switch USING (agent_id)
    ORDER BY c.agent_id,c.commit_index,c.ordinal
"""

private fun Connection.stageHistory(high: Long): Long {
    var next = high
    var groups = 0L
    val insert = """INSERT INTO mig_commits
        (id,agent_id,commit_index,part_index,commit_type,created_at,payload,source_event_id,old_ordinal)
        VALUES (?,?,?,?,?,?,?::jsonb,?,?)"""
    prepareStatement(insert).use { write ->
        createStatement().use { read ->
            read.fetchSize = 256
            read.executeQuery(OrderedHistory).use { rows ->
                var previousAgent = -1
                lateinit var history: V17History
                var more = rows.next()
                var batched = 0
                while (more) {
                    val agent = rows.getInt("agent_id")
                    val index = rows.getLong("commit_index") + 1
                    if (agent != previousAgent) {
                        previousAgent = agent
                        history = V17History(rows.getLong("revert_clock")) { target, ordinal ->
                            if (batched > 0) {
                                write.executeBatch()
                                batched = 0
                            }
                            createStatement().use { lookup ->
                                lookup.executeQuery(
                                    """SELECT commit_index, part_index FROM mig_commits WHERE agent_id = $agent
                                       AND (commit_index,old_ordinal) <= ($target,$ordinal)
                                       ORDER BY commit_index DESC,part_index DESC LIMIT 1""",
                                ).use {
                                    check(it.next()) { "No history through $target:$ordinal for agent $agent" }
                                    HistoryPosition(it.getLong(1), it.getInt(2))
                                }
                            }
                        }
                    }
                    val group = mutableListOf<OldRow>()
                    do {
                        group += OldRow(
                            rows.getLong("id"), rows.getString("type"), Json.parseToJsonElement(rows.getString("payload_json")),
                            rows.getInt("ordinal"), rows.getObject("created_at", OffsetDateTime::class.java),
                            rows.getString("source_event_id"), rows.getBoolean("active_switch"),
                        )
                        more = rows.next()
                    } while (more && rows.getInt("agent_id") == agent && rows.getLong("commit_index") + 1 == index)
                    val parts = try {
                        history.convert(index, group)
                    } catch (failure: Exception) {
                        throw IllegalStateException("v17 conversion failed: agent=$agent commit_index=${index - 1}", failure)
                    }
                    parts.forEachIndexed { partIndex, part ->
                        write.setLong(1, if (part.keepId) part.row.id else Math.incrementExact(next).also { next = it })
                        write.setInt(2, agent)
                        write.setLong(3, index)
                        write.setInt(4, partIndex)
                        write.setString(5, part.commit.commitType.wireName)
                        write.setObject(6, part.row.createdAt)
                        write.setString(7, part.commit.encodePayloadJson())
                        write.setString(8, if (part.keepId) part.row.source else null)
                        write.setInt(9, part.row.ordinal)
                        write.addBatch()
                        batched++
                    }
                    groups++
                    if (batched >= 256) {
                        write.executeBatch()
                        batched = 0
                    }
                }
                if (batched > 0) write.executeBatch()
            }
        }
    }
    return groups
}
