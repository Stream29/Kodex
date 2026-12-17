@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.agentstorage.postgres

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AwaitId
import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingInvalidToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingInvalidToolInvocation
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingReadMedia
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.agentstorage.contract.getCommitExact
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.DynamicEventBody
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.DynamicEventJson
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.DynamicEventRecordPayload
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlJson
import io.github.stream29.kodex.scheduler.contract.normalizeJobInstant
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.io.File
import java.net.URLClassLoader
import java.nio.file.Files
import java.sql.Connection
import java.sql.SQLException
import java.time.OffsetDateTime
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlin.time.toKotlinInstant

private data class ColumnCatalogSpec(
    val dataType: String,
    val udtName: String,
    val collationName: String?,
    val isNullable: String,
    val columnDefault: String?,
    val isIdentity: String,
    val identityGeneration: String?,
    val compression: String,
)

private data class ConstraintCatalogSpec(
    val conType: String,
    val validated: Boolean,
    val definition: String,
)

private data class IndexCatalogSpec(
    val isUnique: Boolean,
    val isPrimary: Boolean,
    val isValid: Boolean,
    val definition: String,
)

private data class SequenceCatalogSpec(
    val dataType: String,
    val startValue: Long,
    val minValue: Long,
    val maxValue: Long,
    val incrementBy: Long,
    val cacheSize: Long,
    val cycle: Boolean,
)

private data class SchemaStructureSnapshot(
    val owners: Map<String, String>,
    val triggers: Map<Pair<String, String>, String>,
    val columnAcls: Map<Pair<String, String>, String>,
    val tables: Set<String>,
    val views: Set<String>,
    val sequences: Map<String, SequenceCatalogSpec>,
    val tableColumns: Map<String, Map<String, ColumnCatalogSpec>>,
    val viewColumns: Map<String, List<Pair<String, String>>>,
    val viewDefs: Map<String, String>,
    val constraints: Map<String, Map<String, ConstraintCatalogSpec>>,
    val indexes: Map<String, Map<String, IndexCatalogSpec>>,
    val schemaPrivileges: Map<String, Set<String>>,
    val relationPrivileges: Map<String, Map<String, Set<String>>>,
    val sequencePrivileges: Map<String, Map<String, Set<String>>>,
)

private fun locateV9ToV10Script(): File {
    System.getProperty("kodex.test.migration.v9-to-v10")?.takeIf(String::isNotBlank)?.let { path ->
        val file = File(path)
        if (file.isFile) return file
    }
    System.getProperty("kodex.test.migration.v8-to-v9")?.takeIf(String::isNotBlank)?.let { path ->
        val sibling = File(path).parentFile.resolve("v9-to-v10.sql")
        if (sibling.isFile) return sibling
    }
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
        val candidate = dir.resolve("scripts/maintenance/v9-to-v10.sql")
        if (candidate.isFile) return candidate
        dir = dir.parentFile
    }
    error("Could not locate scripts/maintenance/v9-to-v10.sql from user.dir=${System.getProperty("user.dir")}")
}

private fun locateManifestExporterScript(): File {
    val script = locateV9ToV10Script().parentFile.resolve("export-v9-migration-manifest.py")
    check(script.isFile) { "Missing manifest exporter at ${script.absolutePath}" }
    return script
}

internal fun JdbcTransaction.createRealV9Schema(schema: String, readOnlyRole: String?) {
    val s = quotePostgresIdentifier(schema)
    val ddl = listOf(
        "CREATE TABLE $s.schema_version (singleton BOOLEAN PRIMARY KEY DEFAULT TRUE CHECK (singleton), version INTEGER NOT NULL)",
        "INSERT INTO $s.schema_version (version) VALUES (9)",
        """
        CREATE TABLE $s.agents (
            agent_id INTEGER GENERATED BY DEFAULT AS IDENTITY (START WITH 1 MINVALUE 0) PRIMARY KEY CHECK (agent_id >= 0),
            root_agent_id INTEGER NOT NULL REFERENCES $s.agents(agent_id) DEFERRABLE INITIALLY DEFERRED,
            parent_agent_id INTEGER REFERENCES $s.agents(agent_id) ON DELETE CASCADE,
            completion_status TEXT CONSTRAINT agents_completion_status_check CHECK (completion_status IN ('success', 'failure')),
            cache_nonce BIGINT NOT NULL DEFAULT 1 CHECK (cache_nonce >= 1),
            turn_clock BIGINT NOT NULL DEFAULT 0 CHECK (turn_clock >= 0),
            frontier_kind TEXT NOT NULL DEFAULT 'empty' CONSTRAINT agents_frontier_kind_check CHECK (frontier_kind IN (
                'empty', 'user_message', 'assistant_commentary', 'assistant_final',
                'tool_pending', 'await_pending', 'tool_completed', 'compacted', 'error'
            )),
            last_error_turn_clock BIGINT,
            has_pending_ask BOOLEAN NOT NULL DEFAULT FALSE,
            cwd_environment TEXT NOT NULL CONSTRAINT agents_cwd_environment_check CHECK (cwd_environment ~ '[^[:space:]]'),
            cwd_path TEXT NOT NULL CONSTRAINT agents_cwd_path_check CHECK (cwd_path ~ '[^[:space:]]'),
            provider_config JSONB NOT NULL,
            CONSTRAINT agents_last_error_turn_clock_check CHECK (
                last_error_turn_clock IS NULL OR (frontier_kind = 'error' AND last_error_turn_clock <= turn_clock)
            ),
            CONSTRAINT agents_provider_config_check CHECK ((
                CASE provider_config->>'type'
                    WHEN 'responses' THEN jsonb_typeof(provider_config->'providerId') = 'string'
                        AND btrim(provider_config->>'providerId') <> ''
                        AND provider_config->>'providerId' ~ '[^[:space:]]'
                    WHEN 'acp' THEN jsonb_typeof(provider_config->'clientConfigId') = 'string'
                        AND provider_config->>'clientConfigId' ~ '[^[:space:]]'
                    ELSE FALSE
                END
            ) IS TRUE),
            UNIQUE (agent_id, root_agent_id),
            CONSTRAINT agents_root_no_completion_check CHECK (
                parent_agent_id IS NOT NULL OR completion_status IS NULL
            ),
            CONSTRAINT agents_root_shape_check CHECK (
                (parent_agent_id IS NULL AND root_agent_id = agent_id)
                OR (parent_agent_id IS NOT NULL AND root_agent_id <> agent_id)
            )
        )
        """.trimIndent(),
        "CREATE INDEX idx_agents_root_agent ON $s.agents(root_agent_id)",
        "CREATE INDEX idx_agents_roots ON $s.agents(agent_id) WHERE parent_agent_id IS NULL",
        "CREATE INDEX idx_agents_roots_active_frontier ON $s.agents(frontier_kind, has_pending_ask, agent_id) WHERE parent_agent_id IS NULL AND (has_pending_ask OR frontier_kind IN ('await_pending', 'error'))",
        "CREATE INDEX idx_agents_acp_client_config ON $s.agents ((provider_config->>'clientConfigId')) WHERE provider_config->>'type' = 'acp'",
        "CREATE INDEX idx_agents_responses_provider ON $s.agents ((provider_config->>'providerId')) WHERE provider_config->>'type' = 'responses' AND provider_config->>'providerId' IS NOT NULL",
        """
        CREATE TABLE $s.agent_commits (
            id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
            agent_id INTEGER NOT NULL REFERENCES $s.agents(agent_id) ON DELETE CASCADE,
            commit_index INTEGER NOT NULL CHECK (commit_index >= 0),
            ordinal INTEGER NOT NULL DEFAULT 0,
            type TEXT NOT NULL,
            created_at TIMESTAMPTZ NOT NULL,
            payload_json TEXT COMPRESSION lz4 NOT NULL,
            CONSTRAINT agent_commits_responses_provider_id_check CHECK (
                CASE WHEN type = 'settings_snapshot' THEN
                    CASE WHEN payload_json::jsonb #>> '{runner,type}' = 'responses' THEN (
                        jsonb_typeof(payload_json::jsonb #> '{runner,providerConfig,providerId}') = 'string'
                        AND btrim(payload_json::jsonb #>> '{runner,providerConfig,providerId}') <> ''
                        AND payload_json::jsonb #>> '{runner,providerConfig,providerId}' ~ '[^[:space:]]'
                    ) IS TRUE ELSE TRUE END
                ELSE TRUE END
            ),
            CONSTRAINT idx_agent_commits_agent_index_ordinal UNIQUE (agent_id, commit_index, ordinal)
        )
        """.trimIndent(),
        "CREATE INDEX idx_agent_commits_agent_type_index ON $s.agent_commits(agent_id, type, commit_index, ordinal)",
        """
        CREATE TABLE $s.acp_client_configs (
            config_id TEXT PRIMARY KEY,
            name TEXT NOT NULL,
            environment_id TEXT NOT NULL,
            command TEXT NOT NULL,
            args_json TEXT NOT NULL DEFAULT '[]',
            defaults_json TEXT NOT NULL DEFAULT '{}',
            cached_config_options_json TEXT NOT NULL DEFAULT '[]',
            updated_at TIMESTAMPTZ NOT NULL
        )
        """.trimIndent(),
        "CREATE INDEX idx_acp_client_configs_env ON $s.acp_client_configs(environment_id)",
        """
        CREATE TABLE $s.sessions (
            root_agent_id INTEGER PRIMARY KEY,
            cwd_environment TEXT NOT NULL,
            cwd_path TEXT NOT NULL,
            name TEXT,
            archived_at TIMESTAMPTZ,
            created_at TIMESTAMPTZ,
            updated_at TIMESTAMPTZ,
            manually_renamed BOOLEAN NOT NULL DEFAULT FALSE,
            CONSTRAINT sessions_root_agent_fk
                FOREIGN KEY (root_agent_id, root_agent_id) REFERENCES $s.agents(agent_id, root_agent_id) ON DELETE CASCADE
        )
        """.trimIndent(),
        "CREATE INDEX idx_sessions_env_cwd_updated ON $s.sessions(cwd_environment, cwd_path, updated_at DESC NULLS LAST, root_agent_id DESC)",
        "CREATE INDEX idx_sessions_unarchived_updated ON $s.sessions(updated_at DESC NULLS LAST, root_agent_id DESC) WHERE archived_at IS NULL",
        "CREATE INDEX idx_sessions_env_cwd_unarchived_updated ON $s.sessions(cwd_environment, cwd_path, updated_at DESC NULLS LAST, root_agent_id DESC) WHERE archived_at IS NULL",
        """
        CREATE TABLE $s.schedules (
            schedule_id BIGINT GENERATED BY DEFAULT AS IDENTITY (START WITH 1 MINVALUE 1) PRIMARY KEY CHECK (schedule_id >= 1),
            root_agent_id INTEGER NOT NULL REFERENCES $s.sessions(root_agent_id) ON DELETE CASCADE,
            trigger_at TIMESTAMPTZ,
            cron TEXT,
            description TEXT NOT NULL,
            created_at TIMESTAMPTZ NOT NULL
        )
        """.trimIndent(),
        "CREATE INDEX idx_schedules_trigger_at ON $s.schedules(trigger_at ASC NULLS LAST, schedule_id ASC)",
        "CREATE INDEX idx_schedules_root_agent_id ON $s.schedules(root_agent_id, trigger_at ASC NULLS LAST, schedule_id ASC)",
        """
        CREATE TABLE $s.pg_wakeup_outbox (
            id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
            agent_id INTEGER NOT NULL REFERENCES $s.agents(agent_id) ON DELETE CASCADE,
            command_id TEXT NOT NULL,
            payload_json TEXT NOT NULL,
            deliver_after TIMESTAMPTZ NOT NULL DEFAULT statement_timestamp(),
            created_at TIMESTAMPTZ NOT NULL,
            UNIQUE (agent_id, command_id)
        )
        """.trimIndent(),
        "CREATE INDEX idx_pg_wakeup_outbox_deliver_after ON $s.pg_wakeup_outbox (deliver_after, id)",
        """
        CREATE VIEW $s.session_catalog_view AS
        SELECT s.root_agent_id,
               s.cwd_environment,
               s.cwd_path,
               a.provider_config,
               s.name,
               s.archived_at,
               CASE
                   WHEN s.archived_at IS NOT NULL THEN 'archived'::text
                   WHEN EXISTS (SELECT 1 FROM $s.schedules sc WHERE sc.root_agent_id = s.root_agent_id) THEN 'scheduled'::text
                   ELSE 'active'::text
               END AS session_lifecycle,
               (a.frontier_kind = 'error') AS frontier_is_error,
               s.created_at,
               s.updated_at
        FROM $s.sessions s JOIN $s.agents a ON a.agent_id = s.root_agent_id
        """.trimIndent(),
        """
        CREATE VIEW $s.agent_timeline_preview_view AS
        SELECT agent_id, commit_index, type, created_at,
               octet_length(payload_json) AS payload_bytes,
               left(regexp_replace(payload_json, 'data:image/[^;"''[:space:]]+;base64,[A-Za-z0-9+/=]+',
                                   '[data:image redacted]', 'gi'), 1200) AS preview
        FROM $s.agent_commits CROSS JOIN (SELECT 1) AS read_only
        """.trimIndent(),
        "REVOKE ALL PRIVILEGES ON TABLE $s.pg_wakeup_outbox, $s.sessions, $s.schedules FROM PUBLIC",
        "REVOKE ALL PRIVILEGES ON SEQUENCE $s.pg_wakeup_outbox_id_seq FROM PUBLIC",
    )
    val jdbc = connection.connection as Connection
    jdbc.createStatement().use { stmt -> ddl.forEach(stmt::execute) }
    if (readOnlyRole != null) {
        val ro = quotePostgresIdentifier(readOnlyRole)
        jdbc.createStatement().use { stmt ->
            stmt.execute("GRANT USAGE ON SCHEMA $s TO $ro")
            stmt.execute("GRANT SELECT ON TABLE $s.agents, $s.agent_commits, $s.session_catalog_view, $s.agent_timeline_preview_view, $s.acp_client_configs TO $ro")
            // Simulate permissive owner default privileges that v9-to-v10.sql must strip on all new private tables & sequences.
            stmt.execute("ALTER DEFAULT PRIVILEGES IN SCHEMA $s GRANT SELECT ON TABLES TO PUBLIC, $ro")
            stmt.execute("ALTER DEFAULT PRIVILEGES IN SCHEMA $s GRANT USAGE, SELECT ON SEQUENCES TO PUBLIC, $ro")
        }
    }
}

internal fun PostgresDatabase.exportV9Manifest(
    redisDumpJson: String = "{}",
    defaultZone: String? = null,
    scheduleZones: Map<Long, String> = emptyMap(),
    auditedUndeliveredOutboxIds: List<Long> = emptyList(),
    verifiedTerminalExitsJson: String? = null,
): Triple<Int, String, File> = runV9ManifestExport(
    redisDumpJson, defaultZone, scheduleZones, auditedUndeliveredOutboxIds, verifiedTerminalExitsJson,
)

internal inline fun <T> Triple<Int, String, File>.useV9Manifest(block: (Triple<Int, String, File>) -> T): T =
    try {
        block(this)
    } finally {
        check(third.parentFile.deleteRecursively()) { "Could not clean ${third.parentFile}" }
    }

internal fun Triple<Int, String, File>.assertV9Blocked(vararg reasons: String) {
    useV9Manifest { (code, output, staging) ->
        assertEquals(2, code, output)
        assertFalse(staging.exists(), output)
        for (reason in reasons) assertTrue(reason in output, "Missing '$reason': $output")
    }
}

private inline fun createV9Manifest(export: (File) -> Triple<Int, String, File>): Triple<Int, String, File> {
    val tmpDir = Files.createTempDirectory("kodex-v9-manifest-").toFile()
    return runCatching { export(tmpDir) }.onFailure { tmpDir.deleteRecursively() }.getOrThrow()
}

internal fun PostgresDatabase.runV9ManifestExport(
    redisDumpJson: String = "{}",
    defaultZone: String? = null,
    scheduleZones: Map<Long, String> = emptyMap(),
    auditedUndeliveredOutboxIds: List<Long> = emptyList(),
    verifiedTerminalExitsJson: String? = null,
    auditedMonotonicClock: Boolean = true,
    redisUrl: String? = null,
): Triple<Int, String, File> = createV9Manifest { tmpDir ->
    val env = readPgTestEnv()
    val manifestJsonFile = tmpDir.resolve("manifest.json")
    val stagingSqlFile = tmpDir.resolve("manifest.pg_temp.sql")
    val cmd = buildList {
        add(System.getenv("PYTHON3")?.takeIf(String::isNotBlank) ?: "python3")
        add(locateManifestExporterScript().absolutePath)
        addAll(listOf("--pg-host", env.host, "--pg-port", env.port.toString(), "--pg-db", env.database, "--pg-user", env.appCredentials.username))
        addAll(listOf("--schema", config.schema))
        if (redisUrl == null) {
            val redisFile = tmpDir.resolve("redis-dump.json").apply { writeText(redisDumpJson) }
            addAll(listOf("--redis-dump-json", redisFile.absolutePath))
        } else {
            addAll(listOf("--redis-url", redisUrl))
        }
        if (defaultZone != null) addAll(listOf("--default-timezone", defaultZone))
        if (auditedMonotonicClock) add("--audited-monotonic-clock")
        for ((sid, z) in scheduleZones) addAll(listOf("--schedule-zone", "$sid=$z"))
        if (auditedUndeliveredOutboxIds.isNotEmpty()) {
            addAll(listOf("--audited-undelivered-outbox-ids", auditedUndeliveredOutboxIds.joinToString(",")))
        }
        if (verifiedTerminalExitsJson != null) {
            val exitsFile = tmpDir.resolve("verified-exits.json").apply { writeText(verifiedTerminalExitsJson) }
            addAll(listOf("--verified-terminal-exits-json", exitsFile.absolutePath))
        }
        addAll(listOf("--manifest-json", manifestJsonFile.absolutePath))
        addAll(listOf("--staging-sql", stagingSqlFile.absolutePath))
    }
    val proc = ProcessBuilder(cmd).redirectErrorStream(true).apply {
        // Gradle workers load the test runtime (including all sealed PendingRecord subtypes)
        // through a separate class loader rather than the worker's java.class.path.
        val loader = V9MigrationPayloadAudit::class.java.classLoader
        environment()["KODEX_MIGRATION_CLASSPATH"] = if (loader is URLClassLoader) {
            loader.getURLs().filter { it.protocol == "file" }.joinToString(File.pathSeparator) { File(it.toURI()).path }
        } else {
            System.getProperty("java.class.path")
        }
        environment()["JAVA_HOME"] = System.getProperty("java.home")
        environment()["PGPASSWORD"] = env.appCredentials.password
        environment()["PGSSLMODE"] = "disable"
    }.start()
    val output = proc.inputStream.bufferedReader().use { it.readText() }
    val code = proc.waitFor()
    Triple(code, output, stagingSqlFile)
}

internal fun PostgresDatabase.runMigrationPsql(
    script: File,
    manifestSqlFile: File?,
    readOnlyRole: String = readPgTestEnv().roCredentials.username,
    appRole: String? = null,
    useSchemaAlias: Boolean = false,
): Pair<Int, String> {
    val env = readPgTestEnv()
    val cmd = buildList {
        addAll(listOf("psql", "-X", "-w", "-h", env.host, "-p", env.port.toString(), "-d", env.database, "-U", env.appCredentials.username))
        addAll(listOf("-v", "${if (useSchemaAlias) "schema" else "target_schema"}=${config.schema}"))
        addAll(listOf("-v", "read_only_role=$readOnlyRole"))
        if (appRole != null) addAll(listOf("-v", "app_role=$appRole"))
        if (manifestSqlFile != null) addAll(listOf("-v", "manifest_sql=${manifestSqlFile.absolutePath}"))
        addAll(listOf("-f", script.absolutePath))
    }
    val proc = ProcessBuilder(cmd).redirectErrorStream(true).apply {
        environment()["PGPASSWORD"] = env.appCredentials.password
        environment()["PGSSLMODE"] = "disable"
    }.start()
    val output = proc.inputStream.bufferedReader().use { it.readText() }
    return proc.waitFor() to output
}

internal fun PostgresDatabase.runV9ToV10Psql(
    manifestSqlFile: File?,
    readOnlyRole: String = readPgTestEnv().roCredentials.username,
    appRole: String? = null,
    useSchemaAlias: Boolean = false,
): Pair<Int, String> =
    runMigrationPsql(locateV9ToV10Script(), manifestSqlFile, readOnlyRole, appRole, useSchemaAlias)

internal fun PostgresDatabase.assertSameCatalogAs(fresh: PostgresDatabase, roRole: String) {
    assertEquals(fresh.inspectSchemaStructure(roRole), inspectSchemaStructure(roRole))
}

private fun PostgresDatabase.inspectSchemaStructure(roRole: String): SchemaStructureSnapshot = transaction {
    val jdbc = connection.connection as Connection
    val schema = config.schema
    val quotedPrefix = "${quotePostgresIdentifier(schema)}."
    val rawPrefix = "$schema."
    fun normalizeSql(sql: String): String =
        sql.replace(quotedPrefix, "<SCHEMA>.").replace(rawPrefix, "<SCHEMA>.").trim()

    val nsOid = jdbc.prepareStatement("SELECT oid FROM pg_catalog.pg_namespace WHERE nspname = ?").use { stmt ->
        stmt.setString(1, schema)
        stmt.executeQuery().use { rs -> check(rs.next()); rs.getLong(1) }
    }

    val tables = mutableSetOf<String>()
    val owners = mutableMapOf<String, String>()
    val triggers = mutableMapOf<Pair<String, String>, String>()
    val columnAcls = mutableMapOf<Pair<String, String>, String>()
    jdbc.prepareStatement(
        "SELECT relname, pg_catalog.pg_get_userbyid(relowner) FROM pg_catalog.pg_class WHERE relnamespace = ?",
    ).use { stmt ->
        stmt.setLong(1, nsOid)
        stmt.executeQuery().use { rs -> while (rs.next()) owners[rs.getString(1)] = rs.getString(2) }
    }
    jdbc.prepareStatement(
        """SELECT c.relname, t.tgname, t.tgenabled::text || ':' || pg_catalog.pg_get_triggerdef(t.oid)
           FROM pg_catalog.pg_trigger t JOIN pg_catalog.pg_class c ON c.oid = t.tgrelid
           WHERE c.relnamespace = ? AND NOT t.tgisinternal""",
    ).use { stmt ->
        stmt.setLong(1, nsOid)
        stmt.executeQuery().use { rs ->
            while (rs.next()) triggers[rs.getString(1) to rs.getString(2)] = normalizeSql(rs.getString(3))
        }
    }
    jdbc.prepareStatement(
        """SELECT c.relname, a.attname, ARRAY(SELECT acl::text FROM unnest(a.attacl) acl ORDER BY 1)::text
           FROM pg_catalog.pg_attribute a JOIN pg_catalog.pg_class c ON c.oid = a.attrelid
           WHERE c.relnamespace = ? AND NOT a.attisdropped AND a.attacl IS NOT NULL""",
    ).use { stmt ->
        stmt.setLong(1, nsOid)
        stmt.executeQuery().use { rs ->
            while (rs.next()) columnAcls[rs.getString(1) to rs.getString(2)] = rs.getString(3)
        }
    }
    val views = mutableSetOf<String>()
    val relOids = mutableMapOf<String, Long>()
    val seqOids = mutableMapOf<String, Long>()
    jdbc.prepareStatement(
        "SELECT oid, relname, relkind FROM pg_catalog.pg_class WHERE relnamespace = ? AND relkind IN ('r', 'v', 'S')",
    ).use { stmt ->
        stmt.setLong(1, nsOid)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val oid = rs.getLong(1)
                val name = rs.getString(2)
                when (rs.getString(3)) {
                    "r" -> {
                        tables += name
                        relOids[name] = oid
                    }
                    "v" -> {
                        views += name
                        relOids[name] = oid
                    }
                    "S" -> seqOids[name] = oid
                }
            }
        }
    }

    val sequences = mutableMapOf<String, SequenceCatalogSpec>()
    jdbc.prepareStatement(
        """
        SELECT c.relname, t.typname, s.seqstart, s.seqmin, s.seqmax, s.seqincrement, s.seqcache, s.seqcycle
        FROM pg_catalog.pg_sequence s
        JOIN pg_catalog.pg_class c ON c.oid = s.seqrelid
        JOIN pg_catalog.pg_type t ON t.oid = s.seqtypid
        WHERE c.relnamespace = ?
        """.trimIndent(),
    ).use { stmt ->
        stmt.setLong(1, nsOid)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                sequences[rs.getString(1)] = SequenceCatalogSpec(
                    dataType = rs.getString(2),
                    startValue = rs.getLong(3),
                    minValue = rs.getLong(4),
                    maxValue = rs.getLong(5),
                    incrementBy = rs.getLong(6),
                    cacheSize = rs.getLong(7),
                    cycle = rs.getBoolean(8),
                )
            }
        }
    }

    val tableColumns = mutableMapOf<String, MutableMap<String, ColumnCatalogSpec>>()
    jdbc.prepareStatement(
        """
        SELECT c.table_name, c.column_name, c.data_type, c.udt_name, c.collation_name,
               c.is_nullable, c.column_default, c.is_identity, c.identity_generation,
               a.attcompression
        FROM information_schema.columns c
        JOIN pg_catalog.pg_class cl ON cl.relnamespace = ? AND cl.relname = c.table_name AND cl.relkind = 'r'
        JOIN pg_catalog.pg_attribute a ON a.attrelid = cl.oid AND a.attname = c.column_name AND NOT a.attisdropped
        WHERE c.table_schema = ?
        """.trimIndent(),
    ).use { stmt ->
        stmt.setLong(1, nsOid)
        stmt.setString(2, schema)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                tableColumns.getOrPut(rs.getString(1)) { mutableMapOf() }[rs.getString(2)] = ColumnCatalogSpec(
                    dataType = rs.getString(3),
                    udtName = rs.getString(4),
                    collationName = rs.getString(5),
                    isNullable = rs.getString(6),
                    columnDefault = rs.getString(7)?.let(::normalizeSql),
                    isIdentity = rs.getString(8),
                    identityGeneration = rs.getString(9),
                    compression = rs.getString(10),
                )
            }
        }
    }

    val viewColumns = mutableMapOf<String, MutableList<Pair<String, String>>>()
    jdbc.prepareStatement(
        """
        SELECT table_name, column_name, udt_name
        FROM information_schema.columns
        WHERE table_schema = ? AND table_name = ANY(?)
        ORDER BY table_name, ordinal_position
        """.trimIndent(),
    ).use { stmt ->
        val arr = jdbc.createArrayOf("text", views.toTypedArray())
        try {
            stmt.setString(1, schema)
            stmt.setArray(2, arr)
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    viewColumns.getOrPut(rs.getString(1)) { mutableListOf() } += rs.getString(2) to rs.getString(3)
                }
            }
        } finally {
            arr.free()
        }
    }

    val viewDefs = mutableMapOf<String, String>()
    for (v in views) {
        jdbc.prepareStatement("SELECT pg_catalog.pg_get_viewdef(?::oid, true)").use { stmt ->
            stmt.setLong(1, relOids.getValue(v))
            stmt.executeQuery().use { rs ->
                check(rs.next())
                viewDefs[v] = normalizeSql(rs.getString(1))
            }
        }
    }

    val constraints = mutableMapOf<String, MutableMap<String, ConstraintCatalogSpec>>()
    jdbc.prepareStatement(
        """
        SELECT c.relname, k.conname, k.contype, k.convalidated, pg_catalog.pg_get_constraintdef(k.oid)
        FROM pg_catalog.pg_constraint k
        JOIN pg_catalog.pg_class c ON c.oid = k.conrelid
        WHERE c.relnamespace = ?
        """.trimIndent(),
    ).use { stmt ->
        stmt.setLong(1, nsOid)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                constraints.getOrPut(rs.getString(1)) { mutableMapOf() }[rs.getString(2)] = ConstraintCatalogSpec(
                    conType = rs.getString(3),
                    validated = rs.getBoolean(4),
                    definition = normalizeSql(rs.getString(5)),
                )
            }
        }
    }

    val indexes = mutableMapOf<String, MutableMap<String, IndexCatalogSpec>>()
    jdbc.prepareStatement(
        """
        SELECT t.relname, i.relname, x.indisunique, x.indisprimary, x.indisvalid, pg_catalog.pg_get_indexdef(x.indexrelid)
        FROM pg_catalog.pg_index x
        JOIN pg_catalog.pg_class t ON t.oid = x.indrelid
        JOIN pg_catalog.pg_class i ON i.oid = x.indexrelid
        WHERE t.relnamespace = ?
        """.trimIndent(),
    ).use { stmt ->
        stmt.setLong(1, nsOid)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                indexes.getOrPut(rs.getString(1)) { mutableMapOf() }[rs.getString(2)] = IndexCatalogSpec(
                    isUnique = rs.getBoolean(3),
                    isPrimary = rs.getBoolean(4),
                    isValid = rs.getBoolean(5),
                    definition = normalizeSql(rs.getString(6)),
                )
            }
        }
    }

    val roles = listOf("public", roRole)
    val schemaPrivileges = mutableMapOf<String, MutableSet<String>>()
    for (role in roles) {
        val granted = mutableSetOf<String>()
        for (priv in listOf("USAGE", "CREATE")) {
            jdbc.prepareStatement("SELECT pg_catalog.has_schema_privilege(?, ?::oid, ?)").use { stmt ->
                stmt.setString(1, role)
                stmt.setLong(2, nsOid)
                stmt.setString(3, priv)
                stmt.executeQuery().use { rs -> if (rs.next() && rs.getBoolean(1)) granted += priv }
            }
        }
        schemaPrivileges[role] = granted
    }

    val tablePrivs = listOf("SELECT", "INSERT", "UPDATE", "DELETE", "TRUNCATE", "REFERENCES", "TRIGGER") +
        if (jdbc.metaData.databaseMajorVersion >= 17) listOf("MAINTAIN") else emptyList()
    val relationPrivileges = mutableMapOf<String, MutableMap<String, Set<String>>>()
    for ((relName, relOid) in relOids) {
        val perRole = mutableMapOf<String, Set<String>>()
        for (role in roles) {
            val granted = mutableSetOf<String>()
            for (priv in tablePrivs) {
                jdbc.prepareStatement("SELECT pg_catalog.has_table_privilege(?, ?::oid, ?)").use { stmt ->
                    stmt.setString(1, role)
                    stmt.setLong(2, relOid)
                    stmt.setString(3, priv)
                    stmt.executeQuery().use { rs -> if (rs.next() && rs.getBoolean(1)) granted += priv }
                }
            }
            perRole[role] = granted
        }
        relationPrivileges[relName] = perRole
    }

    val seqPrivs = listOf("USAGE", "SELECT", "UPDATE")
    val sequencePrivileges = mutableMapOf<String, MutableMap<String, Set<String>>>()
    for ((seqName, seqOid) in seqOids) {
        val perRole = mutableMapOf<String, Set<String>>()
        for (role in roles) {
            val granted = mutableSetOf<String>()
            for (priv in seqPrivs) {
                jdbc.prepareStatement("SELECT pg_catalog.has_sequence_privilege(?, ?::oid, ?)").use { stmt ->
                    stmt.setString(1, role)
                    stmt.setLong(2, seqOid)
                    stmt.setString(3, priv)
                    stmt.executeQuery().use { rs -> if (rs.next() && rs.getBoolean(1)) granted += priv }
                }
            }
            perRole[role] = granted
        }
        sequencePrivileges[seqName] = perRole
    }

    SchemaStructureSnapshot(
        owners = owners,
        triggers = triggers,
        columnAcls = columnAcls,
        tables = tables,
        views = views,
        sequences = sequences,
        tableColumns = tableColumns,
        viewColumns = viewColumns,
        viewDefs = viewDefs,
        constraints = constraints,
        indexes = indexes,
        schemaPrivileges = schemaPrivileges,
        relationPrivileges = relationPrivileges,
        sequencePrivileges = sequencePrivileges,
    )
}

internal fun PostgresDatabase.scalarLongV10(sql: String): Long =
    jdbcDataSource.connection.use { conn ->
        conn.createStatement().use { stmt ->
            stmt.executeQuery(sql).use { rs -> check(rs.next()); rs.getLong(1) }
        }
    }

internal fun PostgresDatabase.scalarStringV10(sql: String): String? =
    jdbcDataSource.connection.use { conn ->
        conn.createStatement().use { stmt ->
            stmt.executeQuery(sql).use { rs -> if (rs.next()) rs.getString(1) else null }
        }
    }

private fun PostgresDatabase.scalarInstantV10(sql: String): Instant? =
    jdbcDataSource.connection.use { conn ->
        conn.createStatement().use { stmt ->
            stmt.executeQuery(sql).use { rs ->
                if (rs.next()) rs.getObject(1, OffsetDateTime::class.java)?.toInstant()?.toKotlinInstant() else null
            }
        }
    }

val v9ToV10MigrationTest by testSuite {
    test("v9 to v10 produces 100% catalog isomorphism with fresh v10, conserves all data/sub-microsecond precision/v8 watermark, and enforces RO boundary") {
        val roRole = readPgTestEnv().roCredentials.username
        withIsolatedPostgresDatabaseSuspend(initializeSchema = false, withReadOnlyPool = true) { migratedDb ->
            withIsolatedPostgresDatabaseSuspend(initializeSchema = false, withReadOnlyPool = true) { freshDb ->
                freshDb.initializeFreshV10(roRole)
                val v8RefLow = EnvironmentTerminalRef.fromSequence(42L)
                val v8RefHigh = EnvironmentTerminalRef.fromSequence(1007L)
                val v4Ref = EnvironmentTerminalRef.random()
                assertNull(v4Ref.decodeSequenceOrNull(), "Random UUIDv4 ref must not decode as Kodex v8 sequence")

                // Sub-microsecond boundary test instants (1ns, 499ns, 500ns, 999ns, and cross-second carry).
                val ts1ns = "2030-06-01T12:00:00.000000001Z"
                val ts499ns = "2030-06-01T12:00:00.000000499Z"
                val ts500ns = "2030-06-01T12:00:00.000000500Z"
                val ts999ns = "2030-06-01T12:00:00.000000999Z"
                val tsCarryDownHalfUp = "2030-06-01T12:00:00.999999001Z"
                val tsCarryBoth = "2030-06-01T12:00:00.999999500Z"

                migratedDb.transaction {
                    createRealV9Schema(migratedDb.config.schema, roRole)
                    val s = quotePostgresIdentifier(migratedDb.config.schema)
                    val providerJson = """{"type":"responses","providerId":"test-provider","model":"synthetic"}"""

                    // Seed roots (1=Scheduled+Active, 2=Archived, 3=ToolPending mixed batch + boundary waits, 4=no_timeout + spawn_terminal_await)
                    // and children (10=Open child of 1, 11=Success child of 1, 12=Failure child of 1).
                    exec(
                        """
                        INSERT INTO $s.agents (agent_id, root_agent_id, parent_agent_id, completion_status, cache_nonce, turn_clock, frontier_kind, has_pending_ask, cwd_environment, cwd_path, provider_config) VALUES
                        (1, 1, NULL, NULL, 3, 5, 'await_pending', TRUE, '$StorageTestDaemonId', '.', '$providerJson'::jsonb),
                        (2, 2, NULL, NULL, 1, 2, 'assistant_final', FALSE, '$StorageTestDaemonId', '.', '$providerJson'::jsonb),
                        (3, 3, NULL, NULL, 2, 4, 'tool_pending', FALSE, '$StorageTestDaemonId', '.', '$providerJson'::jsonb),
                        (4, 4, NULL, NULL, 1, 1, 'await_pending', FALSE, '$StorageTestDaemonId', '.', '$providerJson'::jsonb),
                        (10, 1, 1, NULL, 1, 1, 'assistant_final', FALSE, '$StorageTestDaemonId', '.', '$providerJson'::jsonb),
                        (11, 1, 1, 'success', 2, 3, 'assistant_final', FALSE, '$StorageTestDaemonId', '.', '$providerJson'::jsonb),
                        (12, 1, 1, 'failure', 1, 2, 'error', FALSE, '$StorageTestDaemonId', '.', '$providerJson'::jsonb)
                        """.trimIndent(),
                    )
                    exec(
                        """
                        INSERT INTO $s.sessions (root_agent_id, cwd_environment, cwd_path, name, archived_at, created_at, updated_at, manually_renamed) VALUES
                        (1, '$StorageTestDaemonId', '.', 'Scheduled Root', NULL, '2026-12-10T01:00:00Z', '2026-12-10T02:00:00Z', TRUE),
                        (2, '$StorageTestDaemonId', '.', 'Archived Root', '2026-12-10T03:00:00Z', '2026-12-10T01:00:00Z', '2026-12-10T03:00:00Z', FALSE),
                        (3, '$StorageTestDaemonId', '.', 'Mixed ToolPending Root', NULL, '2026-12-10T01:00:00Z', '2026-12-10T04:00:00Z', FALSE),
                        (4, '$StorageTestDaemonId', '.', 'NoTimeout + TerminalAwait Root', NULL, '2026-12-10T01:00:00Z', '2026-12-10T05:00:00Z', FALSE)
                        """.trimIndent(),
                    )

                    // Include an overdue one-shot: cutover must not move its first fire to now.
                    exec(
                        """
                        INSERT INTO $s.schedules (schedule_id, root_agent_id, trigger_at, cron, description, created_at) VALUES
                        (1, 1, '2030-07-01T08:00:00Z', NULL, 'One-shot check', '2026-12-10T01:00:00Z'),
                        (2, 1, '2030-07-01T09:30:00Z', '30 9 * * 1-5', 'Weekday morning cron', '2026-12-10T01:00:00Z'),
                        (3, 1, '2020-07-01T09:30:00.123456Z', NULL, '逾期日程', '2020-06-30T01:00:00Z')
                        """.trimIndent(),
                    )
                    exec("SELECT setval(pg_get_serial_sequence('$s.schedules', 'schedule_id'), 3, true)")

                    // Agent 1: answered Ask (ask_id=1), cancelled Ask (ask_id=2), pending async steer_turn Ask (ask_id=3),
                    // historical v4 & v8 terminal refs, and 2 scheduled PendingAwaits testing 1ns and 499ns boundaries.
                    exec(
                        """
                        INSERT INTO $s.agent_commits (agent_id, commit_index, ordinal, type, created_at, payload_json) VALUES
                        (1, 0, 0, 'tool_spawn_terminal', '2026-12-10T01:10:00Z', '{"type":"spawn_terminal_tool_event","call_id":"sp_v4","arguments":{"cmd":"echo v4","name":"v4 term","timeout":5,"notify_on_exit":false},"result":{"type":"output","value":{"chunk_id":"c1","wall_time_seconds":0.1,"exit_code":0,"original_token_count":1,"output":"v4","terminal_id":"${v4Ref.value}","status":"exited"}}}'),
                        (1, 1, 0, 'event_terminal_exited', '2026-12-10T01:11:00Z', '{"type":"event_terminal_exited","terminal_id":"${v8RefLow.value}","name":"low v8","command":"echo 42","status":"exited","exit_code":0}'),
                        (1, 2, 0, 'ask_user_snapshot', '2026-12-10T01:20:00Z', '[{"ask_id":1,"questions":{"questions":[{"id":"q1","header":"H1","question":"Answered?"}]},"answer":{"response":{"answers":{"q1":{"answers":["yes"]}}},"answered_at":"2026-12-10T01:21:00Z"},"created_at":"2026-12-10T01:20:00Z","delivery_mode":"steer_turn"},{"ask_id":2,"questions":{"questions":[{"id":"q2","header":"H2","question":"Cancelled?"}]},"created_at":"2026-12-10T01:22:00Z","delivery_mode":"steer_turn","cancelled":{"reason":"waiter_disconnected","cancelled_at":"2026-12-10T01:23:00Z"}},{"ask_id":3,"questions":{"questions":[{"id":"q3","header":"H3","question":"Pending async?"}]},"created_at":"2026-12-10T01:24:00Z","delivery_mode":"steer_turn"}]'),
                        (1, 3, 0, 'unstable_snapshot', '2026-12-10T01:30:00Z', '[{"type":"await_event","call_id":"wait_1ns","arguments":{"message":"wait 1ns","timeout":60},"timeout_at":"$ts1ns","armed_for_agent_id":1},{"type":"await_event","call_id":"wait_499ns","arguments":{"message":"wait 499ns","timeout":60},"timeout_at":"$ts499ns","armed_for_agent_id":1}]')
                        """.trimIndent(),
                    )

                    // Agent 3: mixed ToolPending batch (PendingReadMedia + NUL-containing PendingInvalidToolCall + 4 PendingAwaits
                    // covering 500ns, 999ns, .999999001Z carry-on-ceil-only, and .999999500Z carry-on-both!).
                    exec(
                        """
                        INSERT INTO $s.agent_commits (agent_id, commit_index, ordinal, type, created_at, payload_json) VALUES
                        (3, 0, 0, 'user_message', '2026-12-10T04:00:00Z', '{"type":"user_message","content":[{"type":"input_text","text":"mixed"}]}'),
                        (3, 1, 0, 'unstable_snapshot', '2026-12-10T04:01:00Z', ${'$'}json${'$'}[{"type":"read_media","call_id":"call_media_3","arguments":{"path":"chart.png"}},{"type":"invalid_tool_call","call_id":"call_nul_3","invocation":{"type":"function","name":"bad_tool","arguments":"{\"raw\":\"a\\u0000b\"}"},"message":"错误 🧭 \u0000 café"},{"type":"await_event","call_id":"wait_500ns","arguments":{"message":"500ns","timeout":60},"timeout_at":"$ts500ns","armed_for_agent_id":3},{"type":"await_event","call_id":"wait_999ns","arguments":{"message":"999ns","timeout":60},"timeout_at":"$ts999ns","armed_for_agent_id":3},{"type":"await_event","call_id":"wait_carry_ceil","arguments":{"message":"carry ceil","timeout":60},"timeout_at":"$tsCarryDownHalfUp","armed_for_agent_id":3},{"type":"await_event","call_id":"wait_carry_both","arguments":{"message":"carry both","timeout":60},"timeout_at":"$tsCarryBoth","armed_for_agent_id":3}]${'$'}json${'$'})
                        """.trimIndent(),
                    )

                    // Agent 4: no_timeout legacy PendingAwait + PendingSpawnTerminalAwait whose v8 terminal (seq=1007) already exited!
                    exec(
                        """
                        INSERT INTO $s.agent_commits (agent_id, commit_index, ordinal, type, created_at, payload_json) VALUES
                        (4, 0, 0, 'event_terminal_exited', '2026-12-10T05:00:00Z', '{"type":"event_terminal_exited","terminal_id":"${v8RefHigh.value}","name":"build job","command":"echo ok","status":"exited","exit_code":0}'),
                        (4, 1, 0, 'unstable_snapshot', '2026-12-10T05:01:00Z', '[{"type":"await_event","call_id":"wait_no_timeout","arguments":{"name":"Wait forever","events":[{"type":"user_message"}]}},{"type":"spawn_terminal_await","call_id":"wait_term_ready","arguments":{"cmd":"echo ok","name":"build job","timeout":60,"notify_on_exit":true},"terminal_id":"${v8RefHigh.value}","started_at":"2026-12-10T04:59:00Z","timeout_at":"2030-06-01T13:00:00Z"}]')
                        """.trimIndent(),
                    )

                    // Matching v9 pg_wakeup_outbox rows with deliver_after = normalizeToPostgresMicros(timeout_at).
                    val outboxSeed = listOf(
                        Triple(1, 3L, "wait_1ns" to Instant.parse(ts1ns).normalizeToPostgresMicros()),
                        Triple(1, 3L, "wait_499ns" to Instant.parse(ts499ns).normalizeToPostgresMicros()),
                        Triple(3, 2L, "wait_500ns" to Instant.parse(ts500ns).normalizeToPostgresMicros()),
                        Triple(3, 2L, "wait_999ns" to Instant.parse(ts999ns).normalizeToPostgresMicros()),
                        Triple(3, 2L, "wait_carry_ceil" to Instant.parse(tsCarryDownHalfUp).normalizeToPostgresMicros()),
                        Triple(3, 2L, "wait_carry_both" to Instant.parse(tsCarryBoth).normalizeToPostgresMicros()),
                        Triple(4, 1L, "wait_term_ready" to Instant.parse("2030-06-01T13:00:00Z").normalizeToPostgresMicros()),
                    )
                    for ((aid, epoch, pair) in outboxSeed) {
                        val (callId, deliverAfter) = pair
                        val cmdId = "await-timeout:$epoch:$callId"
                        val payload = """{"type":"await_timeout","commandId":"$cmdId","targetEpoch":$epoch,"call_id":"$callId"}"""
                        exec(
                            """
                            INSERT INTO $s.pg_wakeup_outbox (agent_id, command_id, payload_json, deliver_after, created_at)
                            VALUES ($aid, '$cmdId', '$payload', '$deliverAfter'::timestamptz, '2026-12-10T06:00:00Z'::timestamptz)
                            """.trimIndent(),
                        )
                    }
                }

                // Export manifest with clean Redis dump (includes an ordinary Steer that stays preserved in Redis).
                val cleanRedisDump = """
                {
                  "controls": {
                    "2": ["{\"type\":\"steer\",\"commandId\":\"client-steer-2\",\"targetEpoch\":1,\"events\":[{\"type\":\"user_message\",\"content\":[{\"type\":\"input_text\",\"text\":\"hello\"}]}]}"]
                  }
                }
                """.trimIndent()
                migratedDb.exportV9Manifest(
                    redisDumpJson = cleanRedisDump,
                    defaultZone = "Asia/Shanghai",
                ).useV9Manifest { (expCode, expOut, stagingFile) ->
                    assertEquals(0, expCode, expOut)
                    assertTrue(stagingFile.isFile)
                    migratedDb.assertV11MigrationRejected(sourceVersion = 9)
                    val (migCode, migOut) = migratedDb.runV9ToV10Psql(stagingFile, useSchemaAlias = true)
                    assertEquals(0, migCode, migOut)
                    val (retryCode, retryOut) = migratedDb.runV9ToV10Psql(stagingFile)
                    assertNotEquals(0, retryCode, retryOut)
                    assertTrue("Expected PostgreSQL schema_version = 9, found 10" in retryOut, retryOut)
                }

                // This is still a v10 database; current startup must not silently upgrade it.
                migratedDb.assertV10RejectedByStartup()
                // 3. Assert 100% structural isomorphism between Schema A (v9 -> v10) and Schema B (fresh v10).
                val migratedStruct = migratedDb.inspectSchemaStructure(roRole)
                val freshStruct = freshDb.inspectSchemaStructure(roRole)
                assertEquals(freshStruct.tables, migratedStruct.tables, "Tables mismatch")
                assertEquals(freshStruct.owners, migratedStruct.owners, "Object owners mismatch")
                assertEquals(freshStruct.triggers, migratedStruct.triggers, "Non-internal triggers mismatch")
                assertEquals(freshStruct.columnAcls, migratedStruct.columnAcls, "Column ACLs mismatch")
                assertEquals(freshStruct.views, migratedStruct.views, "Views mismatch")
                assertEquals(freshStruct.sequences, migratedStruct.sequences, "Sequences catalog params mismatch")
                assertEquals(freshStruct.tableColumns, migratedStruct.tableColumns, "Table columns/types/collations/defaults/nullability mismatch")
                assertEquals(freshStruct.viewColumns, migratedStruct.viewColumns, "View columns mismatch")
                assertEquals(freshStruct.viewDefs, migratedStruct.viewDefs, "View definitions mismatch")
                assertEquals(freshStruct.constraints, migratedStruct.constraints, "PK/FK/UNIQUE/CHECK constraints mismatch")
                assertEquals(freshStruct.indexes, migratedStruct.indexes, "Indexes mismatch")
                assertEquals(freshStruct.schemaPrivileges, migratedStruct.schemaPrivileges, "Schema privileges mismatch")
                assertEquals(freshStruct.relationPrivileges, migratedStruct.relationPrivileges, "Relation privileges mismatch")
                assertEquals(freshStruct.sequencePrivileges, migratedStruct.sequencePrivileges, "Sequence privileges mismatch")

                // 4. Verify agents turn barrier & completion_epoch & historical source_event_id = NULL.
                assertEquals(0L, migratedDb.scalarLongV10("SELECT count(*) FROM agents WHERE completion_epoch <> 0 OR stopped_through <> turn_clock OR active_lease_id IS NOT NULL"))
                assertEquals(0L, migratedDb.scalarLongV10("SELECT count(*) FROM agent_commits WHERE source_event_id IS NOT NULL"))

                // 5. Verify schedules migrated to L0 scheduled_jobs + Fired(*, 1) root Owner interests.
                assertEquals(3L, migratedDb.scalarLongV10("SELECT count(*) FROM scheduled_jobs WHERE kind = 'schedule.fire' AND fire_seq = 1 AND status = 'scheduled' AND max_attempts = 6"))
                assertEquals("one_shot", migratedDb.scalarStringV10("SELECT spec_type FROM scheduled_jobs WHERE kind = 'schedule.fire' AND job_key = '1'"))
                assertNull(migratedDb.scalarStringV10("SELECT zone_id FROM scheduled_jobs WHERE kind = 'schedule.fire' AND job_key = '1'"))
                assertEquals("cron", migratedDb.scalarStringV10("SELECT spec_type FROM scheduled_jobs WHERE kind = 'schedule.fire' AND job_key = '2'"))
                assertEquals("30 9 * * 1-5", migratedDb.scalarStringV10("SELECT cron FROM scheduled_jobs WHERE kind = 'schedule.fire' AND job_key = '2'"))
                assertEquals("Asia/Shanghai", migratedDb.scalarStringV10("SELECT zone_id FROM scheduled_jobs WHERE kind = 'schedule.fire' AND job_key = '2'"))
                assertEquals(Instant.parse("2030-07-01T09:30:00Z"), migratedDb.scalarInstantV10("SELECT scheduled_at FROM scheduled_jobs WHERE kind = 'schedule.fire' AND job_key = '2'"))
                assertEquals(Instant.parse("2020-07-01T09:30:00.123456Z"), migratedDb.scalarInstantV10(
                    "SELECT scheduled_at FROM scheduled_jobs WHERE kind = 'schedule.fire' AND job_key = '3' AND ready_at = scheduled_at",
                ))
                assertEquals(3L, migratedDb.scalarLongV10(
                    """SELECT count(*) FROM event_interests JOIN dynamic_events USING (event_id)
                       WHERE owner_agent_id = 1 AND occurred_at IS NULL
                       AND event_id IN ('schedule:1:fired:1', 'schedule:2:fired:1', 'schedule:3:fired:1')""",
                ))

                // 6. Verify subagent completion_epoch = 0 semantics:
                // Open child 10 -> Pending + direct parent (1) Owner interest;
                // Completed children 11 ('success') & 12 ('failure') -> Occurred fact only (no owner_agent_id, no fabricated reason, zero interests, zero outbox).
                assertEquals(1L, migratedDb.scalarLongV10("SELECT count(*) FROM dynamic_events WHERE event_id = 'agent:10:completed:0' AND occurred_at IS NULL"))
                assertEquals(1L, migratedDb.scalarLongV10("SELECT count(*) FROM event_interests WHERE event_id = 'agent:10:completed:0' AND owner_agent_id = 1 AND owner_epoch IS NULL"))
                for ((childId, expectedOutcome) in listOf(11 to "success", 12 to "failure")) {
                    val rawPayload = checkNotNull(migratedDb.scalarStringV10("SELECT payload_json FROM dynamic_events WHERE event_id = 'agent:$childId:completed:0' AND occurred_at IS NOT NULL"))
                    val decoded = DynamicEventJson.decodeFromString(DynamicEventRecordPayload.serializer(), rawPayload)
                    assertNull(decoded.ownerAgentId, "Completed child $childId must not re-notify owner")
                    val body = assertIs<DynamicEventBody.SubagentCompleted>(decoded.body)
                    assertEquals(AgentId(childId), body.childAgentId)
                    assertEquals(AgentId(1), body.parentAgentId)
                    val v10Body = DynamicEventJson.parseToJsonElement(rawPayload).jsonObject.getValue("body").jsonObject
                    assertEquals("0", v10Body.getValue("completion_epoch").jsonPrimitive.content)
                    assertEquals(expectedOutcome, body.outcome.wireName)
                    assertNull(body.reason, "Migration must not fabricate completion reason")
                    assertEquals(0L, migratedDb.scalarLongV10("SELECT count(*) FROM event_interests WHERE event_id = 'agent:$childId:completed:0'"))
                    assertEquals(0L, migratedDb.scalarLongV10("SELECT count(*) FROM pg_wakeup_outbox WHERE event_id = 'agent:$childId:completed:0'"))
                    // v10 migration issues only the original event; current runtime commands require v12.
                    assertEquals(0L, migratedDb.scalarLongV10(
                        """SELECT count(*) FROM event_interests JOIN dynamic_events USING (event_id)
                           WHERE event_id = 'agent:$childId:completed:1' AND owner_agent_id = 1 AND occurred_at IS NULL""",
                    ))
                    assertEquals(rawPayload, migratedDb.scalarStringV10("SELECT payload_json FROM dynamic_events WHERE event_id = 'agent:$childId:completed:0'"))
                }
                // Root sessions never get Completed events.
                assertEquals(0L, migratedDb.scalarLongV10("SELECT count(*) FROM dynamic_events WHERE event_id LIKE 'agent:1:completed:%'"))
                assertEquals(0L, migratedDb.scalarLongV10("SELECT count(*) FROM dynamic_events WHERE event_id LIKE 'agent:1:completed:%'"))

                // 7. Verify AskUser: pending async ask 3 restored with owner_epoch = cache_nonce (3); answered/cancelled asks 1 & 2 absent.
                assertEquals(1L, migratedDb.scalarLongV10("SELECT count(*) FROM dynamic_events WHERE event_id = 'agent:1:ask:3:3:resolved' AND occurred_at IS NULL"))
                assertEquals(1L, migratedDb.scalarLongV10("SELECT count(*) FROM event_interests WHERE event_id = 'agent:1:ask:3:3:resolved' AND owner_agent_id = 1 AND owner_epoch = 3"))
                assertEquals(0L, migratedDb.scalarLongV10("SELECT count(*) FROM dynamic_events WHERE event_id IN ('agent:1:ask:3:1:resolved', 'agent:1:ask:3:2:resolved')"))

                // 8. Verify sub-microsecond normalizeToPostgresMicros (event_awaits.expires_at) vs ceilMicros (scheduled_jobs.scheduled_at).
                val expectedPrecisionCases = listOf(
                    "wait_1ns" to ts1ns,
                    "wait_499ns" to ts499ns,
                    "wait_500ns" to ts500ns,
                    "wait_999ns" to ts999ns,
                    "wait_carry_ceil" to tsCarryDownHalfUp,
                    "wait_carry_both" to tsCarryBoth,
                )
                for ((callId, rawIso) in expectedPrecisionCases) {
                    val rawInst = Instant.parse(rawIso)
                    val expectedExpires = rawInst.normalizeToPostgresMicros()
                    val expectedJobAt = normalizeJobInstant(rawInst)
                    val awaitId = migratedDb.scalarLongV10("SELECT await_id FROM event_awaits WHERE call_id = '$callId'")
                    assertEquals(expectedExpires, migratedDb.scalarInstantV10("SELECT expires_at FROM event_awaits WHERE await_id = $awaitId"), "expires_at for $callId")
                    assertEquals(expectedJobAt, migratedDb.scalarInstantV10("SELECT scheduled_at FROM scheduled_jobs WHERE kind = 'await.expire' AND job_key = '$awaitId'"), "scheduled_at for $callId")
                    assertEquals(expectedJobAt, migratedDb.scalarInstantV10("SELECT ready_at FROM scheduled_jobs WHERE kind = 'await.expire' AND job_key = '$awaitId'"), "ready_at for $callId")
                    assertEquals(1L, migratedDb.scalarLongV10("SELECT count(*) FROM event_interests WHERE await_id = $awaitId AND position = 0 AND event_id = 'await:$awaitId:timeout'"))
                }
                // Specifically verify 1ns/499ns/carry_ceil differ by exactly 1µs between half-up and ceil.
                assertNotEquals(
                    Instant.parse(ts1ns).normalizeToPostgresMicros(),
                    normalizeJobInstant(Instant.parse(ts1ns)),
                )
                assertNotEquals(
                    Instant.parse(tsCarryDownHalfUp).normalizeToPostgresMicros(),
                    normalizeJobInstant(Instant.parse(tsCarryDownHalfUp)),
                )

                // 9. Verify no_timeout PendingAwait (agent 4, call_id='wait_no_timeout') has W only (no timeout shell, no expiry job).
                val noTimeoutAwaitId = migratedDb.scalarLongV10("SELECT await_id FROM event_awaits WHERE agent_id = 4 AND call_id = 'wait_no_timeout'")
                assertNull(migratedDb.scalarInstantV10("SELECT expires_at FROM event_awaits WHERE await_id = $noTimeoutAwaitId"))
                assertEquals(0L, migratedDb.scalarLongV10("SELECT count(*) FROM event_interests WHERE await_id = $noTimeoutAwaitId"))
                assertEquals(0L, migratedDb.scalarLongV10("SELECT count(*) FROM scheduled_jobs WHERE kind = 'await.expire' AND job_key = '$noTimeoutAwaitId'"))
                assertEquals(0L, migratedDb.scalarLongV10("SELECT count(*) FROM dynamic_events WHERE event_id = 'await:$noTimeoutAwaitId:timeout'"))

                // 10. Verify early-resolved PendingSpawnTerminalAwait (agent 4, call_id='wait_term_ready'):
                // result_json frozen, wait:<id> outbox enqueued, ZERO private timeout shell, ZERO await.expire job, ZERO wait interests!
                val readyTermAwaitId = migratedDb.scalarLongV10("SELECT await_id FROM event_awaits WHERE agent_id = 4 AND call_id = 'wait_term_ready'")
                val frozenResult = checkNotNull(migratedDb.scalarStringV10("SELECT result_json FROM event_awaits WHERE await_id = $readyTermAwaitId"))
                val decodedOutcome = assertIs<EventOutcome.Occurred>(DynamicEventJson.decodeFromString(EventOutcome.serializer(), frozenResult))
                assertEquals("terminal:${v8RefHigh.value}:exited", decodedOutcome.eventId)
                assertEquals(0L, migratedDb.scalarLongV10("SELECT count(*) FROM dynamic_events WHERE event_id = 'await:$readyTermAwaitId:timeout'"))
                assertEquals(0L, migratedDb.scalarLongV10("SELECT count(*) FROM scheduled_jobs WHERE kind = 'await.expire' AND job_key = '$readyTermAwaitId'"))
                assertEquals(0L, migratedDb.scalarLongV10("SELECT count(*) FROM event_interests WHERE await_id = $readyTermAwaitId"))
                val waitOutboxPayload = checkNotNull(migratedDb.scalarStringV10("SELECT payload_json FROM pg_wakeup_outbox WHERE agent_id = 4 AND command_id = 'wait:$readyTermAwaitId' AND event_id IS NULL"))
                val decodedCtrl = assertIs<TurnControl.BuiltinAwaitEvent>(TurnControlJson.decodeFromString(TurnControl.serializer(), waitOutboxPayload))
                assertEquals(AwaitId(readyTermAwaitId), decodedCtrl.awaitId)
                assertEquals("wait_term_ready", decodedCtrl.callId)

                // 11. Verify UnstableSnapshot await_id writeback, armed_for_agent_id removal, and NUL preservation on mixed batch (agent 3).
                val storage3 = PostgresAgentStorage(migratedDb, AgentId(3))
                val snap3 = assertIs<UnstableSnapshot>(storage3.getCommitExact(1).single().commit)
                assertEquals(6, snap3.events.size)
                assertEquals("call_media_3", assertIs<PendingReadMedia>(snap3.events[0]).callId)
                val nulTool = assertIs<PendingInvalidToolCall>(snap3.events[1])
                assertEquals("错误 🧭 \u0000 café", nulTool.message)
                val nulInv = assertIs<PendingInvalidToolInvocation.Function>(nulTool.invocation)
                assertTrue("\\u0000" in nulInv.arguments || "\u0000" in nulInv.arguments)
                for (i in 2..5) {
                    val pa = assertIs<PendingAwait>(snap3.events[i])
                    assertNotNull(pa.awaitId)
                    assertNull(pa.armedForAgentId, "Deprecated armed_for_agent_id must be cleared")
                    assertEquals(
                        migratedDb.scalarLongV10("SELECT await_id FROM event_awaits WHERE agent_id = 3 AND call_id = '${pa.callId}'"),
                        pa.awaitId!!.value,
                    )
                }
                val storage4 = PostgresAgentStorage(migratedDb, AgentId(4))
                val snap4 = assertIs<UnstableSnapshot>(storage4.getCommitExact(1).single().commit)
                assertEquals(AwaitId(noTimeoutAwaitId), assertIs<PendingAwait>(snap4.events[0]).awaitId)
                assertEquals(AwaitId(readyTermAwaitId), assertIs<PendingSpawnTerminalAwait>(snap4.events[1]).awaitId)

                // 12. Verify terminal_ref_seq advanced to 1007 (highest Kodex v8 ref), skipping legacy random v4 UUID.
                val nextTerminalSeq = migratedDb.scalarLongV10("SELECT nextval('${quotePostgresIdentifier(migratedDb.config.schema)}.terminal_ref_seq')")
                assertEquals(1008L, nextTerminalSeq)

                // 13. Verify read-only SQL role works on public views/tables and is blocked (42501) on ALL CorePrivateTables + sequences.
                val agentSql = PostgresAgentSql(migratedDb)
                assertNull(agentSql.query("SELECT * FROM agents ORDER BY agent_id").error)
                for (example in agentSql.schema().examples) {
                    val res = agentSql.query(example.sql)
                    assertNull(res.error, "Example '${example.title}' failed: ${res.error}")
                }
                migratedDb.readOnlyDataSource!!.connection.use { roConn ->
                    for (privTable in V10PrivateTables) {
                        val err = assertFailsWith<SQLException>("RO must not read $privTable") {
                            roConn.createStatement().use { it.executeQuery("SELECT * FROM $privTable").close() }
                        }
                        assertEquals("42501", err.sqlState, "Expected 42501 on $privTable")
                        roConn.rollback()
                    }
                    for (seqName in migratedStruct.sequences.keys) {
                        val err = assertFailsWith<SQLException>("RO must not access sequence $seqName") {
                            roConn.createStatement().use { it.executeQuery("SELECT last_value FROM $seqName").close() }
                        }
                        assertEquals("42501", err.sqlState, "Expected 42501 on sequence $seqName")
                        roConn.rollback()
                    }
                }
                migratedDb.migrateToV11(roRole)
            }
        }
    }

    test("v9 exporter reports every corrupt snapshot and outbox control in the same Kotlin codec batch") {
        withIsolatedPostgresDatabaseSuspend(initializeSchema = false, withReadOnlyPool = true) { db ->
            val s = quotePostgresIdentifier(db.config.schema)
            db.transaction {
                createRealV9Schema(db.config.schema, readPgTestEnv().roCredentials.username)
                exec(
                    """
                    INSERT INTO $s.agents (agent_id, root_agent_id, frontier_kind, cwd_environment, cwd_path, provider_config)
                    SELECT id, id, 'await_pending', '$StorageTestDaemonId', '.', '{"type":"responses","providerId":"test-provider"}'::jsonb
                    FROM generate_series(1, 2) AS roots(id)
                    """.trimIndent(),
                )
                exec(
                    """
                    INSERT INTO $s.agent_commits (agent_id, commit_index, type, created_at, payload_json) VALUES
                    (1, 0, 'unstable_snapshot', now(), '[{"type":"await_event","call_id":"unknown","arguments":{"name":"Wait","events":[{"type":"unknown_event"}]}}]'),
                    (2, 0, 'unstable_snapshot', now(), '[{"type":"spawn_terminal_await","call_id":"term","arguments":{"cmd":"echo ok","name":"build job","timeout":60,"notify_on_exit":true},"terminal_id":"AAAAAAAAAAAAAAAAAAAAAA","started_at":"not-an-instant","timeout_at":"2030-06-01T13:00:00Z"}]')
                    """.trimIndent(),
                )
                exec(
                    """
                    INSERT INTO $s.pg_wakeup_outbox (agent_id, command_id, payload_json, deliver_after, created_at) VALUES
                    (2, 'await-timeout:1:term', '{"type":"await_timeout","commandId":"await-timeout:1:term","targetEpoch":1,"call_id":"term","enqueuedAtEpochMs":"invalid"}', '2030-06-01T13:00:00Z', now())
                    """.trimIndent(),
                )
            }
            db.exportV9Manifest().assertV9Blocked(
                "Blocked (v9 Kotlin codec): unstable_snapshot agent=1",
                "Blocked (v9 Kotlin codec): unstable_snapshot agent=2",
                "Blocked (v9 Kotlin codec): pg_wakeup_outbox id=1",
            )
        }
    }

    test("v9 migration gates block prefix-spoofed controls, Redis conflicts, sync asks, illegal timezones and manifest drift") {
        val roRole = readPgTestEnv().roCredentials.username
        withIsolatedPostgresDatabaseSuspend(initializeSchema = false, withReadOnlyPool = true) { db ->
            val s = quotePostgresIdentifier(db.config.schema)
            val providerJson = """{"type":"responses","providerId":"test-provider","model":"synthetic"}"""
            db.transaction {
                createRealV9Schema(db.config.schema, roRole)
                exec(
                    """
                    INSERT INTO $s.agents (agent_id, root_agent_id, parent_agent_id, cache_nonce, turn_clock, frontier_kind, has_pending_ask, cwd_environment, cwd_path, provider_config) VALUES
                    (1, 1, NULL, 1, 1, 'await_pending', FALSE, '$StorageTestDaemonId', '.', '$providerJson'::jsonb)
                    """.trimIndent(),
                )
                exec(
                    """
                    INSERT INTO $s.sessions (root_agent_id, cwd_environment, cwd_path, name) VALUES
                    (1, '$StorageTestDaemonId', '.', 'Gate Test Root')
                    """.trimIndent(),
                )
                exec(
                    """
                    INSERT INTO $s.agent_commits (agent_id, commit_index, ordinal, type, created_at, payload_json) VALUES
                    (1, 0, 0, 'unstable_snapshot', now(), '[{"type":"await_event","call_id":"c_future","arguments":{"message":"wait","timeout":60},"timeout_at":"2030-06-01T12:00:00.000000001Z"}]')
                    """.trimIndent(),
                )
                exec(
                    """
                    INSERT INTO $s.pg_wakeup_outbox (agent_id, command_id, payload_json, deliver_after, created_at) VALUES
                    (1, 'await-timeout:1:c_future', '{"type":"await_timeout","commandId":"await-timeout:1:c_future","targetEpoch":1,"call_id":"c_future"}', '2030-06-01T12:00:00Z'::timestamptz, now())
                    """.trimIndent(),
                )
                exec(
                    """
                    INSERT INTO $s.schedules (schedule_id, root_agent_id, trigger_at, cron, description, created_at) VALUES
                    (1, 1, '2030-07-01T00:00:00Z', '0 9 * * *', 'Daily', now())
                    """.trimIndent(),
                )
            }

            // 1. Disallowed timezones (localtime / posixrules) blocked by exporter.
            db.exportV9Manifest().assertV9Blocked("--default-timezone")
            for (badZone in listOf("localtime", "posixrules")) {
                db.exportV9Manifest(defaultZone = badZone).assertV9Blocked("Disallowed timezone")
            }
            // JVM fixed-offset IDs are not automatically PostgreSQL zone names.
            db.exportV9Manifest(defaultZone = "UTC+01:00").assertV9Blocked("not present in pg_catalog.pg_timezone_names")

            // 2. Redis blockers: queued await_timeout, System dedup hit, legacy unscoped dedup hit, live turn lease, active terminal lease.
            val redisBlockedCases = listOf(
                "is still running" to """{"terminal_meta":{"AAAAAAAAAAAAAAAAAAAAAA":{"status":"running"}}}""",
                "queued legacy await_timeout" to """{"controls":{"1":["{\"type\":\"await_timeout\",\"commandId\":\"await-timeout:1:c_future\",\"targetEpoch\":1,\"call_id\":\"c_future\"}"]}}""",
                "System dedup key" to """{"admission_system":{"1":["await-timeout:1:c_future"]}}""",
                "legacy unscoped dedup key" to """{"admission_legacy":{"1":["await-timeout:1:c_future"]}}""",
                "live turn lease" to """{"turns":{"1":"{\"leaseId\":\"live-1\"}"}}""",
                "active terminal lease" to """{"terminal_leases":["AAAAAAAAAAAAAAAAAAAAAA"]}""",
            )
            for ((label, dump) in redisBlockedCases) {
                db.exportV9Manifest(redisDumpJson = dump, defaultZone = "UTC").assertV9Blocked("Blocked (Redis", label)
            }

            // 3. Undrained immediate outbox row (even with spoofed await-timeout: prefix!) blocks exporter.
            db.transaction {
                exec(
                    """
                    INSERT INTO $s.pg_wakeup_outbox (agent_id, command_id, payload_json, deliver_after, created_at) VALUES
                    (1, 'await-timeout:1:spoofed', '{"type":"steer","commandId":"await-timeout:1:spoofed","targetEpoch":1,"events":[{"type":"user_message","content":[{"type":"input_text","text":"undrained"}]}]}', '2030-06-01T12:00:00Z'::timestamptz, now())
                    """.trimIndent(),
                )
            }
            db.exportV9Manifest(defaultZone = "UTC").assertV9Blocked("undrained immediate row")
            db.transaction { exec("DELETE FROM $s.pg_wakeup_outbox WHERE command_id = 'await-timeout:1:spoofed'") }

            // 4. Past-due await_timeout without audited proof blocks even when Redis is empty (absence of key is not proof!).
            db.transaction {
                exec("UPDATE $s.pg_wakeup_outbox SET deliver_after = '2020-01-01T00:00:00Z'::timestamptz WHERE command_id = 'await-timeout:1:c_future'")
                exec("UPDATE $s.agent_commits SET payload_json = '[{\"type\":\"await_event\",\"call_id\":\"c_future\",\"arguments\":{\"message\":\"wait\",\"timeout\":60},\"timeout_at\":\"2020-01-01T00:00:00Z\"}]' WHERE agent_id = 1 AND commit_index = 0")
            }
            db.exportV9Manifest(defaultZone = "UTC").assertV9Blocked("absence of Redis keys is not proof")
            // Restore valid future timeout.
            db.transaction {
                exec("UPDATE $s.pg_wakeup_outbox SET deliver_after = '2030-06-01T12:00:00Z'::timestamptz WHERE command_id = 'await-timeout:1:c_future'")
                exec("UPDATE $s.agent_commits SET payload_json = '[{\"type\":\"await_event\",\"call_id\":\"c_future\",\"arguments\":{\"message\":\"wait\",\"timeout\":60},\"timeout_at\":\"2030-06-01T12:00:00.000000001Z\"}]' WHERE agent_id = 1 AND commit_index = 0")
            }

            // 5. Pending synchronous_cli ask blocks exporter.
            db.transaction {
                exec("UPDATE $s.agents SET has_pending_ask = TRUE WHERE agent_id = 1")
                exec("""INSERT INTO $s.agent_commits (agent_id, commit_index, ordinal, type, created_at, payload_json) VALUES (1, 1, 0, 'ask_user_snapshot', now(), '[{"ask_id":1,"questions":{"questions":[{"id":"q","header":"H","question":"Sync?"}]},"created_at":"2026-12-10T00:00:00Z","delivery_mode":"synchronous_cli"}]')""")
            }
            db.exportV9Manifest(defaultZone = "UTC").assertV9Blocked("synchronous_cli")
            // Keep both snapshots: the disconnected v9 waiter was settled before this freeze.
            db.transaction {
                exec(
                    """INSERT INTO $s.agent_commits (agent_id, commit_index, type, created_at, payload_json)
                       SELECT agent_id, 2, type, now(),
                              jsonb_set(payload_json::jsonb, '{0,cancelled}', '{"reason":"waiter_disconnected","cancelled_at":"2026-12-10T00:01:00Z"}')::text
                       FROM $s.agent_commits WHERE agent_id = 1 AND commit_index = 1""",
                )
                exec("UPDATE $s.agents SET has_pending_ask = FALSE WHERE agent_id = 1")
            }

            val (noManCode, noManOut) = db.runV9ToV10Psql(manifestSqlFile = null)
            assertNotEquals(0, noManCode, noManOut)
            assertTrue("Missing required v9 migration manifest table" in noManOut, noManOut)

            db.exportV9Manifest(defaultZone = "UTC").useV9Manifest { (okCode, okOut, validStaging) ->
                assertEquals(0, okCode, okOut)
                fun reject(script: File, reason: String) {
                    val (code, output) = db.runV9ToV10Psql(script)
                    assertNotEquals(0, code, output)
                    assertTrue(reason in output, output)
                }
                val tampered = validStaging.parentFile.resolve("tampered.sql")
                val sql = validStaging.readText()
                tampered.writeText(sql.replace("'555443'", "'6c6f63616c74696d65'")) // UTC -> localtime
                reject(tampered, "disallowed")
                tampered.writeText(sql.replace("'2030-06-01T12:00:00.000001Z'::timestamptz", "'2030-06-01T12:00:00.000000Z'::timestamptz"))
                reject(tampered, "ceilMicros")
                tampered.writeText("$sql\nUPDATE pg_temp.v9_manifest_meta SET audited_monotonic_clock = FALSE;\n")
                reject(tampered, "missing monotonic PG clock audit")

                // A single byte changes, with identical JSON semantics, primary keys and row counts.
                for ((source, table, where) in listOf(
                    Triple("latest unstable_snapshot", "agent_commits", "commit_index = 0"),
                    Triple("latest ask_user_snapshot", "agent_commits", "commit_index = 2"),
                    Triple("pg_wakeup_outbox", "pg_wakeup_outbox", "agent_id = 1"),
                )) {
                    db.transaction { exec("UPDATE $s.$table SET payload_json = payload_json || ' ' WHERE $where") }
                    reject(validStaging, "EXCEPT ALL mismatch on $source")
                    db.transaction { exec("UPDATE $s.$table SET payload_json = left(payload_json, -1) WHERE $where") }
                }
                db.transaction {
                    exec("""INSERT INTO $s.pg_wakeup_outbox (agent_id, command_id, payload_json, deliver_after, created_at) VALUES (1, 'late-arrival', '{"type":"resume","commandId":"late-arrival","targetEpoch":1}', now(), now())""")
                }
                reject(validStaging, "EXCEPT ALL mismatch on pg_wakeup_outbox")
            }

            // Confirm every failed attempt rolled back atomically: schema is STILL cleanly at v9 with zero v10 tables!
            assertEquals(9L, db.scalarLongV10("SELECT version FROM schema_version WHERE singleton"))
            assertEquals(0L, db.scalarLongV10("SELECT count(*) FROM pg_tables WHERE schemaname = current_schema() AND tablename IN ('scheduled_jobs', 'dynamic_events', 'event_awaits', 'event_interests')"))
        }
    }
}
