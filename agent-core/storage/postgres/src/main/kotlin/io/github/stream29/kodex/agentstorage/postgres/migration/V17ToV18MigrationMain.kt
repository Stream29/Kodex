package io.github.stream29.kodex.agentstorage.postgres.migration

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.encodePayloadJson
import io.github.stream29.kodex.agentstorage.postgres.*
import io.github.stream29.kodex.eventbus.postgres.quotePostgresIdentifier
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import kotlinx.serialization.json.Json
import org.postgresql.copy.CopyManager
import org.postgresql.core.BaseConnection
import java.io.BufferedWriter
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStreamWriter
import java.io.Writer
import java.sql.Connection
import java.sql.DriverManager
import java.sql.Statement
import java.time.OffsetDateTime
import java.util.Properties
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicLong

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
        val props = Properties().apply {
            setProperty("user", user)
            if (password != null) setProperty("password", password)
        }
        DriverManager.getConnection(url, props).use { db ->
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

    // Use the shared table DDL to extract canonical constraints without indexing the staging table.
    execute("SET temp_buffers = '512MB'")
    execute("SET LOCAL work_mem = '256MB'")
    execute("SET LOCAL maintenance_work_mem = '1GB'")
    val ddl = PostgresV18TablesSql
    val schemaShape = ddl.substringBefore(';')
        .replace("CREATE TABLE agent_commits (", "CREATE TEMP TABLE mig_schema (")
        .replace(" REFERENCES agents(agent_id) ON DELETE CASCADE", "")
    execute("$schemaShape ON COMMIT DROP")
    val constraints = executeQuery(
        """SELECT conname, pg_get_constraintdef(oid)
           FROM pg_constraint WHERE conrelid = 'pg_temp.mig_schema'::regclass AND contype IN ('u','c')""",
    ).use { rows ->
        buildList {
            while (rows.next()) {
                val name = rows.getString(1).replaceFirst("mig_schema_", "agent_commits_")
                add("ADD CONSTRAINT ${quotePostgresIdentifier(name)} ${rows.getString(2)}")
            }
        }.joinToString()
    }
    execute(
        """CREATE TEMP TABLE mig_commits (
            id BIGINT NOT NULL,
            agent_id INTEGER NOT NULL,
            commit_index BIGINT NOT NULL,
            part_index INTEGER NOT NULL,
            commit_type TEXT NOT NULL,
            created_at TIMESTAMPTZ NOT NULL,
            payload JSONB NOT NULL,
            source_event_id TEXT COLLATE "C"
        ) ON COMMIT DROP""",
    )
    val high = long(
        """SELECT greatest(coalesce(max(id), 0),
            coalesce(pg_sequence_last_value(pg_get_serial_sequence('agent_commits','id')::regclass), 0))
            FROM agent_commits""",
    )
    val migStartNanos = System.nanoTime()
    fun phaseLog(label: String) {
        val elapsedSec = (System.nanoTime() - migStartNanos) / 1_000_000_000L
        System.err.println("v17->v18 phase [$label] at ${elapsedSec}s")
    }
    val groups = connection.stageHistory(high)
    phaseLog("stageHistory done ($groups groups)")
    check(groups == long("SELECT count(*) FROM (SELECT DISTINCT agent_id, commit_index FROM agent_commits) g"))
    phaseLog("pre-truncate group count verified")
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
    phaseLog("agent_commits reloaded and constrained")
    execute(ddl.substringAfter(';').substringBefore("CREATE TABLE pg_wakeup_outbox"))
    execute(PostgresV18HistorySql)
    phaseLog("v18 indexes and functions installed")
    migrateEvents()
    phaseLog("events migrated")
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

private class StagedPositions {
    private var commitIndexes = LongArray(256)
    private var oldOrdinals = IntArray(256)
    private var partIndexes = IntArray(256)
    private var size = 0

    fun clear() {
        size = 0
    }

    fun add(commitIndex: Long, oldOrdinal: Int, partIndex: Int) {
        if (size == commitIndexes.size) {
            val next = size * 2
            commitIndexes = commitIndexes.copyOf(next)
            oldOrdinals = oldOrdinals.copyOf(next)
            partIndexes = partIndexes.copyOf(next)
        }
        commitIndexes[size] = commitIndex
        oldOrdinals[size] = oldOrdinal
        partIndexes[size] = partIndex
        size++
    }

    fun findLatestAtOrBefore(targetCommitIndex: Long, targetOrdinal: Int): HistoryPosition? {
        for (i in size - 1 downTo 0) {
            val ci = commitIndexes[i]
            if (ci < targetCommitIndex || (ci == targetCommitIndex && oldOrdinals[i] <= targetOrdinal)) {
                return HistoryPosition(ci, partIndexes[i])
            }
        }
        return null
    }
}

private class ExposedByteArrayOutputStream(initialCapacity: Int) : ByteArrayOutputStream(initialCapacity) {
    fun toInputStream(): ByteArrayInputStream = ByteArrayInputStream(buf, 0, count)
}

private data class RawCommitRow(
    val id: Long,
    val commitIndex: Long,
    val ordinal: Int,
    val type: String,
    val createdAt: OffsetDateTime,
    val payloadJson: String,
    val sourceEventId: String?,
)

private class ConvertedAgent(
    val groups: Long,
    val parts: Long,
    val copyBytes: ExposedByteArrayOutputStream,
)

private fun encodeMigrationPayloadJson(commit: AgentCommit): String {
    if (commit !is KodexAgentSettings) {
        val raw = OpenAiJsonCodec.encodeToString(CachedAgentCommitSerializer, commit)
        if ("\\u0000" !in raw && '\u0000' !in raw) return raw
    }
    return commit.encodePayloadJson(OpenAiJsonCodec)
}

private fun Writer.appendCopyText(value: String) {
    var start = 0
    val len = value.length
    for (i in 0 until len) {
        val esc = when (value[i]) {
            '\\' -> "\\\\"
            '\t' -> "\\t"
            '\n' -> "\\n"
            '\r' -> "\\r"
            else -> continue
        }
        if (i > start) write(value, start, i - start)
        write(esc)
        start = i + 1
    }
    if (start < len) write(value, start, len - start)
}

private fun convertAgent(
    agent: Int,
    epoch: Long,
    activeSwitchId: Long,
    rawRows: List<RawCommitRow>,
    nextId: AtomicLong,
): ConvertedAgent {
    val positions = StagedPositions()
    val history = V17History(epoch) { target, ordinal ->
        positions.findLatestAtOrBefore(target, ordinal)
            ?: error("No history through $target:$ordinal for agent $agent")
    }
    val bytesOut = ExposedByteArrayOutputStream(64 * 1024)
    val writer = BufferedWriter(OutputStreamWriter(bytesOut, Charsets.UTF_8), 65_536)
    var groups = 0L
    var totalParts = 0L
    var cursor = 0
    val rowCount = rawRows.size
    while (cursor < rowCount) {
        val index = rawRows[cursor].commitIndex + 1
        val group = ArrayList<OldRow>(4)
        do {
            val row = rawRows[cursor++]
            group += OldRow(
                row.id,
                row.type,
                Json.parseToJsonElement(row.payloadJson),
                row.ordinal,
                row.createdAt,
                row.sourceEventId,
                row.id == activeSwitchId,
            )
        } while (cursor < rowCount && rawRows[cursor].commitIndex + 1 == index)
        val parts = try {
            history.convert(index, group)
        } catch (failure: Exception) {
            throw IllegalStateException("v17 conversion failed: agent=$agent commit_index=${index - 1}", failure)
        }
        parts.forEachIndexed { partIndex, part ->
            val outId = if (part.keepId) part.row.id else nextId.incrementAndGet()
            positions.add(index, part.row.ordinal, partIndex)
            writer.write(outId.toString())
            writer.write('\t'.code)
            writer.write(agent.toString())
            writer.write('\t'.code)
            writer.write(index.toString())
            writer.write('\t'.code)
            writer.write(partIndex.toString())
            writer.write('\t'.code)
            writer.appendCopyText(part.commit.commitType.wireName)
            writer.write('\t'.code)
            writer.write(part.row.createdAt.toString())
            writer.write('\t'.code)
            writer.appendCopyText(encodeMigrationPayloadJson(part.commit))
            writer.write('\t'.code)
            val source = if (part.keepId) part.row.source else null
            if (source == null) writer.write("\\N") else writer.appendCopyText(source)
            writer.write('\n'.code)
            totalParts++
        }
        groups++
    }
    writer.flush()
    return ConvertedAgent(groups, totalParts, bytesOut)
}

private fun Connection.stageHistory(high: Long): Long {
    val startNanos = System.nanoTime()
    val nextId = AtomicLong(high)
    var groups = 0L
    var totalParts = 0L
    val agents = mutableListOf<Pair<Int, Long>>()
    val lastSwitchByAgent = HashMap<Int, Long>()
    createStatement().use { stmt ->
        stmt.executeQuery("SELECT agent_id, revert_clock FROM agents ORDER BY agent_id").use { rows ->
            while (rows.next()) agents += rows.getInt(1) to rows.getLong(2)
        }
        stmt.executeQuery(
            """SELECT DISTINCT ON (agent_id) agent_id, id FROM agent_commits
               WHERE type IN ('switch_handoff','switch_boundary','summary_compaction','compaction_replay')
               ORDER BY agent_id, commit_index DESC, ordinal DESC""",
        ).use { rows ->
            while (rows.next()) lastSwitchByAgent[rows.getInt(1)] = rows.getLong(2)
        }
    }
    val copyManager = CopyManager(unwrap(BaseConnection::class.java))
    val copySql = "COPY mig_commits (id,agent_id,commit_index,part_index,commit_type,created_at,payload,source_event_id) FROM STDIN"
    val selectSql = """
        SELECT id, agent_id, commit_index, ordinal, type, created_at, payload_json, source_event_id
        FROM agent_commits WHERE agent_id = ANY(?)
        ORDER BY agent_id, commit_index, ordinal
    """.trimIndent()
    val revertClocks = agents.toMap()
    val workers = Runtime.getRuntime().availableProcessors().coerceIn(2, 10)
    val executor = Executors.newFixedThreadPool(workers)
    try {
        prepareStatement(selectSql).use { read ->
            read.fetchSize = 2048
            var processedAgents = 0
            for (chunk in agents.chunked(workers * 2)) {
                val futures = ArrayList<Future<ConvertedAgent>>(chunk.size)
                val idArray = createArrayOf("int4", chunk.map { it.first }.toTypedArray())
                try {
                    read.setArray(1, idArray)
                    read.executeQuery().use { rows ->
                        var currentAgent = -1
                        var currentRows = ArrayList<RawCommitRow>()
                        fun submitCurrent() {
                            if (currentAgent < 0 || currentRows.isEmpty()) return
                            val agentId = currentAgent
                            val batch = currentRows
                            val epoch = revertClocks.getValue(agentId)
                            val switchId = lastSwitchByAgent[agentId] ?: Long.MIN_VALUE
                            futures += executor.submit(Callable {
                                convertAgent(agentId, epoch, switchId, batch, nextId)
                            })
                        }
                        while (rows.next()) {
                            val agent = rows.getInt(2)
                            if (agent != currentAgent) {
                                submitCurrent()
                                currentAgent = agent
                                currentRows = ArrayList(64)
                            }
                            currentRows += RawCommitRow(
                                id = rows.getLong(1),
                                commitIndex = rows.getLong(3),
                                ordinal = rows.getInt(4),
                                type = rows.getString(5),
                                createdAt = rows.getObject(6, OffsetDateTime::class.java),
                                payloadJson = rows.getString(7),
                                sourceEventId = rows.getString(8),
                            )
                        }
                        submitCurrent()
                    }
                } finally {
                    idArray.free()
                }
                for (future in futures) {
                    val converted = try {
                        future.get()
                    } catch (failure: ExecutionException) {
                        throw failure.cause ?: failure
                    }
                    if (converted.copyBytes.size() > 0) {
                        copyManager.copyIn(copySql, converted.copyBytes.toInputStream())
                    }
                    groups += converted.groups
                    totalParts += converted.parts
                }
                processedAgents += chunk.size
                if (processedAgents % 500 < chunk.size || processedAgents == agents.size) {
                    val elapsedSec = (System.nanoTime() - startNanos) / 1_000_000_000L
                    System.err.println(
                        "v17->v18 staged $processedAgents/${agents.size} agents ($groups groups, $totalParts parts) in ${elapsedSec}s",
                    )
                }
            }
        }
    } finally {
        executor.shutdownNow()
    }
    return groups
}
