package io.github.stream29.kodex.app.backend.persistence.schema

import io.github.stream29.kodex.agentstorage.postgres.CorePrivateTables
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresV18HistorySql
import io.github.stream29.kodex.agentstorage.postgres.PostgresV18TablesSql
import io.github.stream29.kodex.agentstorage.postgres.ReadOnlyFunctions

import io.github.stream29.kodex.eventbus.postgres.quotePostgresIdentifier
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.scheduler.postgres.scheduledJobsDdl
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import java.sql.Connection
// The same catalog contract drives fresh-schema detection, validation and private-table grants.
private val CloudColumns = mapOf(
    "cloud_backend_metadata" to arrayOf("singleton_key:int4!", "backend_instance_id:text!", "created_at:timestamptz!"),
    "cloud_environments" to arrayOf(
        "environment_id:text!", "display_name:text!", "custom_display_name:text", "os_platform:text!", "hostname:text!",
        "auto_detected_shells_json:text!", "host_default_shell:text",
        "revoked_at:timestamptz", "last_heartbeat_at:timestamptz", "created_at:timestamptz!", "next_connection_generation:int8!",
    ),
    "cloud_environment_shells" to arrayOf(
        "environment_id:text!", "name:text!", "base_shell:text!", "script:text!", "description:text!",
        "created_at:timestamptz!", "updated_at:timestamptz!",
    ),
    "cloud_device_tokens" to arrayOf(
        "token_id:text!", "label:text!", "token_hash:text!", "role:text!", "bound_environment_id:text",
        "created_at:timestamptz!", "expires_at:timestamptz", "revoked_at:timestamptz", "last_used_at:timestamptz",
    ),
    "cloud_browser_sessions" to arrayOf(
        "session_id_hash:text!", "token_id:text", "auth_method:text!", "created_at:timestamptz!", "expires_at:timestamptz!",
        "revoked_at:timestamptz", "last_seen_at:timestamptz",
    ),
    "cloud_web_push_subscriptions" to arrayOf(
        "binding_id:text!", "session_id_hash:text!", "scope_url:text!", "endpoint:text", "p256dh:text", "auth_secret:text",
        "enabled:bool!", "version:int8!", "created_at:timestamptz!", "updated_at:timestamptz!",
    ),
    "cloud_admin_user" to arrayOf(
        "id:int4!", "username:text!", "password_hash:text!", "password_updated_at:timestamptz!", "created_at:timestamptz!",
    ),
    "cloud_webauthn_credentials" to arrayOf(
        "credential_id:text!", "label:text!", "public_key_cose:bytea!", "sign_count:int8!", "transports_json:text!",
        "aaguid:text", "created_at:timestamptz!", "last_used_at:timestamptz",
    ),
    "cloud_providers" to arrayOf(
        "id:text!", "label:text!", "protocol:text!", "capabilities_json:text!", "compaction_strategy_json:text!",
        "base_url:text", "api_key:text", "image_model:text", "extra_models_json:text!", "model_overrides_json:text!",
        "gemini_store:bool",
        "account_id:text", "email:text", "subscription_plan:text", "access_token:text", "refresh_token:text",
        "id_token:text", "expires_at:timestamptz", "last_refresh_at:timestamptz", "health:text!", "last_error:text",
        "generation:int8!", "created_at:timestamptz!", "updated_at:timestamptz!",
    ),
    "cloud_settings" to arrayOf(
        "singleton_key:int4!", "backend_json:text!", "updated_at:timestamptz!", "revision:int8!",
    ),
    "cloud_oauth_attempts" to arrayOf(
        "attempt_id:text!", "state:text", "target_json:text!", "context_json:text!", "status:text!", "result_json:text",
        "next_poll_at:timestamptz", "expires_at:timestamptz!", "updated_at:timestamptz!",
    ),
    "cloud_device_auth" to arrayOf(
        "device_code_hash:text!", "user_code:text!", "source:text!", "target_json:text!", "status:text!",
        "interval_seconds:int4!", "expires_at:timestamptz!", "next_poll_at:timestamptz",
    ),
    "cloud_passkey_challenges" to arrayOf(
        "challenge:text!", "purpose:text!", "payload_json:text!", "expires_at:timestamptz!",
    ),
)

private const val SubagentDirectory = "subagent_directory"
internal val ManagedPrivateTables: Set<String> = CorePrivateTables + CloudColumns.keys + SubagentDirectory

/**
 * Core private sequences excluded from the public `kodex agent sql` read-only model and revoked
 * from both `PUBLIC` and the read-only SQL role.
 */
public val CorePrivateSequences: Set<String> = setOf(
    "scheduler_ticket_seq",
    "terminal_ref_seq",
)

private val PublicReadOnlyRelations: Set<String> = setOf(
    "agents",
    "agent_commits",
    "session_catalog_view",
    "agent_timeline_preview_view",
    "acp_client_configs",
)

private val RetiredTables = setOf("agent_control_settlements", "agent_await_deadlines", "cloud_openai_credentials", "dynamic_events", "event_awaits", "event_interests")

private val CoreRelations = ManagedPrivateTables + setOf("schema_version") + PublicReadOnlyRelations

private fun qualifyScheduledJobsDdl(schemaIdent: String): List<String> =
    scheduledJobsDdl.map { statement ->
        statement
            .replace("CREATE SEQUENCE scheduler_ticket_seq", "CREATE SEQUENCE $schemaIdent.scheduler_ticket_seq")
            .replace("CREATE TABLE scheduled_jobs", "CREATE TABLE $schemaIdent.scheduled_jobs")
            .replace("ON scheduled_jobs ", "ON $schemaIdent.scheduled_jobs ")
    }

private fun coreDdlForSchema(schema: String): List<String> {
    val s = quotePostgresIdentifier(schema)
    val privateTableList = (ManagedPrivateTables - SubagentDirectory + "schema_version").joinToString { "$s.${quotePostgresIdentifier(it)}" }
    return buildList {
        add("CREATE TABLE $s.schema_version (singleton BOOLEAN PRIMARY KEY DEFAULT TRUE CHECK (singleton), version INTEGER NOT NULL)")
        add("INSERT INTO $s.schema_version (version) VALUES ($PostgresSchemaVersion)")
        add(
            """
            CREATE TABLE $s.agents (
                agent_id INTEGER GENERATED BY DEFAULT AS IDENTITY (START WITH 1 MINVALUE 0) PRIMARY KEY CHECK (agent_id >= 0),
                parent_agent_id INTEGER REFERENCES $s.agents(agent_id) ON DELETE CASCADE,
                session_type TEXT NOT NULL,
                name TEXT,
                created_at TIMESTAMPTZ,
                updated_at TIMESTAMPTZ,
                archived_at TIMESTAMPTZ,
                CONSTRAINT agents_session_type_check CHECK (
                    session_type IN ('Subagent', 'Root.Active', 'Root.Scheduled', 'Root.Archived')
                    AND ((session_type = 'Subagent') = (parent_agent_id IS NOT NULL))
                    AND ((session_type = 'Root.Archived') = (archived_at IS NOT NULL))
                    AND agent_id IS DISTINCT FROM parent_agent_id
                ),
                revert_clock BIGINT NOT NULL DEFAULT 0 CHECK (revert_clock >= 0),
                ask_clock BIGINT NOT NULL DEFAULT 0 CONSTRAINT agents_ask_clock_check CHECK (ask_clock >= 0),
                terminal_session_clock BIGINT NOT NULL DEFAULT 0 CONSTRAINT agents_terminal_session_clock_check CHECK (terminal_session_clock >= 0),
                terminal_auth_floor BIGINT NOT NULL DEFAULT 0 CONSTRAINT agents_terminal_auth_floor_check CHECK (terminal_auth_floor >= 0 AND terminal_auth_floor <= terminal_session_clock),
                turn_clock BIGINT NOT NULL DEFAULT 0 CHECK (turn_clock >= 0),
                turn_open BOOLEAN NOT NULL DEFAULT FALSE CONSTRAINT agents_turn_open_check CHECK (NOT turn_open OR turn_clock > 0),
                cwd_environment TEXT NOT NULL CONSTRAINT agents_cwd_environment_check CHECK (cwd_environment ~ '[^[:space:]]'),
                cwd_path TEXT NOT NULL CONSTRAINT agents_cwd_path_check CHECK (cwd_path ~ '[^[:space:]]'),
                provider_config JSONB NOT NULL,
                CONSTRAINT agents_provider_config_check CHECK ((
                    CASE provider_config->>'type'
                        WHEN 'responses' THEN jsonb_typeof(provider_config->'providerId') = 'string'
                            AND btrim(provider_config->>'providerId') <> ''
                            AND provider_config->>'providerId' ~ '[^[:space:]]'
                        WHEN 'gemini_interactions' THEN jsonb_typeof(provider_config->'providerId') = 'string'
                            AND provider_config->>'providerId' ~ '[^[:space:]]'
                            AND jsonb_typeof(provider_config->'model') = 'string'
                            AND provider_config->>'model' ~ '[^[:space:]]'
                        WHEN 'acp' THEN jsonb_typeof(provider_config->'clientConfigId') = 'string'
                            AND provider_config->>'clientConfigId' ~ '[^[:space:]]'
                        ELSE FALSE
                    END
                ) IS TRUE)
            )
            """.trimIndent(),
        )
        add("CREATE INDEX idx_agents_parent ON $s.agents(parent_agent_id, agent_id) WHERE parent_agent_id IS NOT NULL")
        add("CREATE INDEX idx_agents_unarchived_updated ON $s.agents(updated_at DESC NULLS LAST, agent_id DESC) WHERE parent_agent_id IS NULL AND archived_at IS NULL")
        add("CREATE INDEX idx_agents_roots ON $s.agents(agent_id) WHERE parent_agent_id IS NULL")
        add("CREATE INDEX idx_agents_roots_cwd ON $s.agents(cwd_environment, cwd_path, agent_id) WHERE parent_agent_id IS NULL")
        add("CREATE INDEX idx_agents_acp_client_config ON $s.agents ((provider_config->>'clientConfigId')) WHERE provider_config->>'type' = 'acp'")
        add("CREATE INDEX idx_agents_responses_provider ON $s.agents ((provider_config->>'providerId')) WHERE provider_config->>'type' = 'responses' AND provider_config->>'providerId' IS NOT NULL")
        add("CREATE INDEX idx_agents_turn_open ON $s.agents(agent_id) WHERE turn_open")
        add(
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
        )
        add("CREATE INDEX idx_acp_client_configs_env ON $s.acp_client_configs(environment_id)")
        addAll(qualifyScheduledJobsDdl(s))
        add("CREATE SEQUENCE $s.terminal_ref_seq AS bigint NO CYCLE")
        add(
            """
            CREATE TABLE $s.schedules (
                schedule_id BIGINT GENERATED BY DEFAULT AS IDENTITY (START WITH 1 MINVALUE 1) PRIMARY KEY CHECK (schedule_id >= 1),
                root_agent_id INTEGER NOT NULL REFERENCES $s.agents(agent_id) ON DELETE CASCADE,
                description TEXT NOT NULL,
                created_at TIMESTAMPTZ NOT NULL,
                message TEXT NOT NULL,
                enabled BOOLEAN NOT NULL DEFAULT TRUE,
                trigger_kind TEXT NOT NULL CONSTRAINT schedules_trigger_kind_check CHECK (trigger_kind IN ('one_shot', 'cron')),
                trigger_at TIMESTAMPTZ,
                cron TEXT,
                zone_id TEXT,
                fire_seq BIGINT NOT NULL DEFAULT 0 CONSTRAINT schedules_fire_seq_check CHECK (fire_seq >= 0),
                CONSTRAINT schedules_trigger_shape_check CHECK (
                    (trigger_kind = 'one_shot' AND trigger_at IS NOT NULL AND isfinite(trigger_at) AND cron IS NULL AND zone_id IS NULL)
                    OR (trigger_kind = 'cron' AND trigger_at IS NULL AND cron IS NOT NULL AND zone_id IS NOT NULL)
                )
            )
            """.trimIndent(),
        )
        add("CREATE INDEX idx_schedules_root_agent_id ON $s.schedules(root_agent_id, schedule_id)")
        add(
            """
            CREATE FUNCTION $s.require_schedule_root_agent() RETURNS trigger
            LANGUAGE plpgsql SET search_path TO pg_catalog, pg_temp AS ${'$'}${'$'}
            BEGIN
                IF NOT EXISTS (SELECT 1 FROM $s.agents WHERE agent_id = NEW.root_agent_id AND parent_agent_id IS NULL) THEN
                    RAISE foreign_key_violation USING MESSAGE = format('Schedule target %s is not a root agent', NEW.root_agent_id);
                END IF;
                RETURN NEW;
            END; ${'$'}${'$'}
            """.trimIndent(),
        )
        add("CREATE TRIGGER schedules_require_root_agent BEFORE INSERT OR UPDATE OF root_agent_id ON $s.schedules FOR EACH ROW EXECUTE FUNCTION $s.require_schedule_root_agent()")
        add("SET LOCAL search_path TO $s, pg_catalog, pg_temp")
        add(PostgresV18TablesSql)
        add(PostgresV18HistorySql)
        val cloudDdl = checkNotNull(PostgresSchemaCatalog::class.java.getResource("/cloud-v11.sql")).readText()
        add("SET LOCAL search_path TO $s, pg_temp;\n$cloudDdl")
        add(checkNotNull(PostgresSchemaCatalog::class.java.getResource("/cloud-v21-web-push.sql")).readText())
        add("REVOKE ALL PRIVILEGES ON TABLE $privateTableList FROM PUBLIC")
        add("REVOKE ALL PRIVILEGES ON TABLE ${PublicReadOnlyRelations.joinToString { "$s.${quotePostgresIdentifier(it)}" }} FROM PUBLIC")
        add("REVOKE ALL PRIVILEGES ON ALL SEQUENCES IN SCHEMA $s FROM PUBLIC")
    }
}

/** Target PostgreSQL schema version for the Cloud JVM Backend store. */
public const val PostgresSchemaVersion: Int = 21

/** Creates the core schema on a fresh schema; refuses to overwrite existing Kodex relations. */
public fun initializeKodexPostgresSchema(database: PostgresDatabase) {
    database.transaction {
        ensureCoreSchema(connection.connection as Connection, database.config.schema, initializeOnly = true)
    }
}

/**
 * Folds legacy `cloud_settings.frontend_json` (`newLineKey` and `hooks` -> `frontendErrorHooks`,
 * discarding `sidebars`) into `backend_json` without overwriting fields already explicitly present
 * in `backend_json`. Returns the updated `backend_json` string, or `null` when no field changed.
 */
public fun foldLegacyFrontendSettingsJson(backendRaw: String, frontendRaw: String): String? {
    val backendObj = Json.parseToJsonElement(backendRaw) as? JsonObject
        ?: throw IllegalArgumentException("Invalid cloud_settings.backend_json: expected JSON object.")
    val frontendObj = Json.parseToJsonElement(frontendRaw) as? JsonObject
        ?: throw IllegalArgumentException("Invalid cloud_settings.frontend_json: expected JSON object.")
    val legacyNewLineKey = frontendObj["newLineKey"]?.takeUnless { it is JsonNull }
    val legacyHooks = frontendObj["hooks"]?.takeUnless { it is JsonNull }
    var changed = false
    val merged = buildJsonObject {
        for ((key, value) in backendObj) {
            put(key, value)
        }
        if ("newLineKey" !in backendObj && legacyNewLineKey != null) {
            put("newLineKey", legacyNewLineKey)
            changed = true
        }
        if ("frontendErrorHooks" !in backendObj && legacyHooks != null) {
            put("frontendErrorHooks", legacyHooks)
            changed = true
        }
    }
    return if (changed) merged.toString() else null
}

/**
 * Idempotently migrates legacy `cloud_settings.frontend_json` into `cloud_settings.backend_json`:
 * reads and folds the singleton row inside one transaction, commits, and then drops the legacy
 * `frontend_json` column. Returns `true` when the column was present and migrated, or `false`
 * when already absent.
 */
public fun migrateCloudSettingsFrontendColumn(database: PostgresDatabase): Boolean {
    val migrated = database.transaction {
        foldLegacyFrontendColumnInTransaction(connection.connection as Connection, database.config.schema)
    }
    if (!migrated) return false
    database.transaction {
        val jdbc = connection.connection as Connection
        val catalog = PostgresSchemaCatalog(jdbc, database.config.schema)
        if (catalog.hasColumn("cloud_settings", "frontend_json")) {
            val s = quotePostgresIdentifier(catalog.schema)
            jdbc.createStatement().use { stmt ->
                stmt.execute("ALTER TABLE $s.cloud_settings DROP COLUMN IF EXISTS frontend_json")
            }
        }
    }
    return true
}

private fun foldLegacyFrontendColumnInTransaction(connection: Connection, targetSchema: String?): Boolean {
    val initialCatalog = PostgresSchemaCatalog(connection, targetSchema)
    if (!initialCatalog.hasColumn("cloud_settings", "frontend_json")) return false
    val s = quotePostgresIdentifier(initialCatalog.schema)
    connection.createStatement().use { stmt ->
        stmt.execute("LOCK TABLE $s.cloud_settings IN SHARE ROW EXCLUSIVE MODE")
    }
    val lockedCatalog = PostgresSchemaCatalog(connection, initialCatalog.schema)
    if (!lockedCatalog.hasColumn("cloud_settings", "frontend_json")) return false
    var mergedBackend: String? = null
    connection.createStatement().use { stmt ->
        stmt.executeQuery(
            "SELECT backend_json, frontend_json FROM $s.cloud_settings WHERE singleton_key = 1 FOR UPDATE",
        ).use { rs ->
            if (rs.next()) {
                mergedBackend = foldLegacyFrontendSettingsJson(rs.getString(1), rs.getString(2))
            }
        }
    }
    val updated = mergedBackend
    if (updated != null) {
        connection.prepareStatement(
            "UPDATE $s.cloud_settings SET backend_json = ?, updated_at = now() WHERE singleton_key = 1",
        ).use { stmt ->
            stmt.setString(1, updated)
            stmt.executeUpdate()
        }
    }
    return true
}

/**
 * Explicit migration entry point for legacy `cloud_settings.frontend_json`.
 *
 * Runs the `LOCK TABLE cloud_settings` + fold + `ALTER TABLE DROP COLUMN` migration idempotently
 * for standalone migration jobs; `serve` startup never calls this implicitly.
 */
public fun ensureCloudSettingsMigration(database: PostgresDatabase): Boolean =
    migrateCloudSettingsFrontendColumn(database)

/**
 * Validates `cloud_settings` columns without issuing writes, table locks, or DDL.
 * Fails closed when legacy `frontend_json` has not been migrated via [ensureCloudSettingsMigration].
 */
public fun requireCloudSettingsSchema(database: PostgresDatabase) {
    database.transaction {
        val jdbc = connection.connection as Connection
        val catalog = PostgresSchemaCatalog(jdbc, database.config.schema)
        check(!catalog.hasColumn("cloud_settings", "frontend_json")) {
            "Legacy column '${catalog.schema}.cloud_settings.frontend_json' still exists. " +
                "Run explicit schema migration (ensureCloudSettingsMigration) before starting serve."
        }
        val expectedColumns = CloudColumns.getValue("cloud_settings")
        catalog.requireTable("cloud_settings", *expectedColumns)
    }
}

/** Initializes fresh schemas or validates an offline-upgraded schema. Apply v20-to-v21.sql before this job. */
public fun migrateKodexPostgresSchema(database: PostgresDatabase) {
    ensureKodexPostgresSchema(database)
}

/** Initializes or validates v21, folds legacy `frontend_json`, and installs the optional owner-managed G106 index. */
public fun ensureKodexPostgresSchema(database: PostgresDatabase) {
    ensureCloudSettingsMigration(database)
    database.transaction {
        ensureCoreSchema(connection.connection as Connection, database.config.schema, initializeOnly = false)
    }
}

/** Core startup gate for JDBC consumers. The caller owns the transaction and target schema. */
public fun ensureKodexPostgresSchema(connection: Connection, targetSchema: String? = null) {
    ensureCoreSchema(connection, targetSchema, initializeOnly = false)
}

/** Validates the existing core schema without issuing writes. */
public fun requireKodexPostgresSchema(database: PostgresDatabase) {
    database.transaction {
        val jdbc = connection.connection as Connection
        val catalog = PostgresSchemaCatalog(jdbc, database.config.schema)
        catalog.rejectLegacySessions()
        requireCoreSchema(jdbc, catalog)
    }
}

private fun ensureCoreSchema(connection: Connection, targetSchema: String?, initializeOnly: Boolean) {
    var catalog = PostgresSchemaCatalog(connection, targetSchema)
    catalog.rejectLegacySessions()
    val existing = (CoreRelations + RetiredTables).filter { catalog.hasRelation(it) }
    check(!initializeOnly || existing.isEmpty()) {
        "Cannot initialize PostgreSQL schema '${catalog.schema}': Kodex relations already exist ($existing)."
    }
    if (existing.isEmpty()) {
        val ddl = coreDdlForSchema(catalog.schema)
        connection.createStatement().use { stmt -> ddl.forEach { stmt.execute(it) } }
        catalog = PostgresSchemaCatalog(connection, catalog.schema)
    } else if (!initializeOnly && catalog.hasColumn("cloud_settings", "frontend_json")) {
        if (foldLegacyFrontendColumnInTransaction(connection, catalog.schema)) {
            val s = quotePostgresIdentifier(catalog.schema)
            connection.createStatement().use { stmt ->
                stmt.execute("ALTER TABLE $s.cloud_settings DROP COLUMN IF EXISTS frontend_json")
            }
            catalog = PostgresSchemaCatalog(connection, catalog.schema)
        }
    }
    requireCoreSchema(connection, catalog)
    if (!catalog.hasRelation(SubagentDirectory)) installSubagentDirectory(connection, catalog)
}

// Keep the validation gate read-only. A split-role deployment can install the
// index as owner separately and grant SELECT only to the backend writer.
private fun installSubagentDirectory(connection: Connection, catalog: PostgresSchemaCatalog) {
    if (connection.autoCommit || connection.isReadOnly ||
        connection.transactionIsolation != Connection.TRANSACTION_READ_COMMITTED
    ) return
    val s = quotePostgresIdentifier(catalog.schema)
    val owner = connection.prepareStatement(
        """
        SELECT pg_catalog.has_schema_privilege(?::oid, 'CREATE')
           AND pg_catalog.has_language_privilege('plpgsql', 'USAGE')
           AND bool_and(pg_catalog.pg_has_role(c.relowner, 'USAGE'))
        FROM pg_catalog.pg_class c WHERE c.relnamespace = ? AND c.relname IN ('agents', 'agent_commits')
        """.trimIndent(),
    ).use { statement ->
        statement.setLong(1, catalog.namespaceOid)
        statement.setLong(2, catalog.namespaceOid)
        statement.executeQuery().use { it.next() && it.getBoolean(1) }
    }
    if (!owner) return
    connection.createStatement().use { statement ->
        statement.execute("LOCK TABLE $s.agents, $s.agent_commits IN SHARE ROW EXCLUSIVE MODE")
        // Another starting backend may have finished the backfill while we waited.
        if (PostgresSchemaCatalog(connection, catalog.schema).hasRelation(SubagentDirectory)) return
        statement.execute("SET LOCAL search_path TO $s, pg_temp")
        statement.execute(checkNotNull(PostgresSchemaCatalog::class.java.getResource("/subagent-directory.sql")).readText())
    }
}

private fun requireCoreSchema(connection: Connection, catalog: PostgresSchemaCatalog) = with(catalog) {
    requireTable("schema_version", "singleton:bool!", "version:int4!")
    val s = quotePostgresIdentifier(schema)
    connection.createStatement().use { stmt ->
        stmt.executeQuery("SELECT version FROM $s.schema_version WHERE singleton").use { rs ->
            check(rs.next() && rs.getInt(1) == PostgresSchemaVersion) {
                "Expected PostgreSQL schema v$PostgresSchemaVersion. Run the applicable maintenance migration before startup."
            }
        }
    }
    RetiredTables.forEach(::rejectRelation)
    requireTable(
        "agents",
        "agent_id:int4!", "parent_agent_id:int4", "session_type:text!", "name:text",
        "created_at:timestamptz", "updated_at:timestamptz", "archived_at:timestamptz",
        "revert_clock:int8!", "turn_clock:int8!", "turn_open:bool!",
        "cwd_environment:text!", "cwd_path:text!", "provider_config:jsonb!",
        "ask_clock:int8!", "terminal_session_clock:int8!", "terminal_auth_floor:int8!",
    )
    requireTable(
        "agent_commits",
        "id:int8!", "agent_id:int4!", "commit_index:int8!", "part_index:int4!",
        "commit_type:text!", "created_at:timestamptz!", "payload:jsonb!", "source_event_id:text",
    )
    requireIdentityByDefault("agent_commits", "id")
    requireTable(
        "acp_client_configs", "config_id:text!", "name:text!", "environment_id:text!", "command:text!",
        "args_json:text!", "defaults_json:text!", "cached_config_options_json:text!", "updated_at:timestamptz!",
    )
    requireTable(
        "scheduled_jobs",
        "kind:text!", "job_key:text!", "payload_json:text!", "revision:int8!", "fire_seq:int8!",
        "spec_type:text!", "cron:text", "zone_id:text", "interval_us:int8",
        "scheduled_at:timestamptz!", "ready_at:timestamptz!", "status:text!",
        "lease_owner:int8", "lease_until:timestamptz", "attempt:int4!", "max_attempts:int4!", "last_error:text",
    )
    requireNoCycleBigIntSequence("scheduler_ticket_seq")
    requireNoCycleBigIntSequence("terminal_ref_seq")
    requireTable(
        "schedules", "schedule_id:int8!", "root_agent_id:int4!", "description:text!", "created_at:timestamptz!",
        "message:text!", "enabled:bool!", "trigger_kind:text!", "trigger_at:timestamptz", "cron:text", "zone_id:text", "fire_seq:int8!",
    )
    requireTable(
        "pending_events", "event_id:text!", "listeners:_int4!", "payload:jsonb", "deadline:timestamptz",
        "created_at:timestamptz!", "updated_at:timestamptz!",
    )
    requireTable(
        "pg_wakeup_outbox",
        "id:int8!", "agent_id:int4!", "command_id:text!", "payload_json:text!",
        "claim_token:text", "claim_until:timestamptz", "attempts:int4!",
        "next_attempt_at:timestamptz!", "not_after_ms:int8",
        "dead_letter_error:text", "created_at:timestamptz!",
    )
    requireIdentityByDefault("pg_wakeup_outbox", "id")
    requireReadOnlyView(
        "session_catalog_view",
        "root_agent_id:int4", "cwd_environment:text", "cwd_path:text", "provider_config:jsonb",
        "name:text", "archived_at:timestamptz", "session_lifecycle:text",
        "frontier_is_error:bool", "created_at:timestamptz", "updated_at:timestamptz", "session_type:text",
    )
    requireReadOnlyView(
        "agent_timeline_preview_view",
        "agent_id:int4", "commit_index:int8", "part_index:int4", "commit_type:text", "created_at:timestamptz",
        "payload_bytes:int4", "preview:text",
    )
    connection.prepareStatement(
        """
        SELECT c.relrowsecurity
          AND EXISTS (
            SELECT 1 FROM pg_catalog.pg_policy p WHERE p.polrelid = c.oid
              AND p.polname = 'agent_commits_private_payload' AND NOT p.polpermissive AND p.polcmd = 'r'
          )
          AND v.reloptions @> ARRAY['security_invoker=true', 'security_barrier=true']
        FROM pg_catalog.pg_class c
        JOIN pg_catalog.pg_class v ON v.relnamespace = c.relnamespace
        WHERE c.relnamespace = ? AND c.relname = 'agent_commits' AND v.relname = 'agent_timeline_preview_view'
        """.trimIndent(),
    ).use { statement ->
        statement.setLong(1, namespaceOid)
        statement.executeQuery().use { rows ->
            check(rows.next() && rows.getBoolean(1)) {
                "PostgreSQL agent commit privacy is missing. Run the applicable maintenance migration before startup."
            }
        }
    }

    requireConstraint("agents", "PRIMARY KEY (agent_id)")
    requireConstraint("agents", "FOREIGN KEY (parent_agent_id) REFERENCES agents(agent_id) ON DELETE CASCADE")
    requireCheck("agents", "agents_session_type_check", listOf("Subagent", "Root.Active", "Root.Scheduled", "Root.Archived", "parent_agent_id", "archived_at"))
    requireCheck("agents", "agents_ask_clock_check")
    requireCheck("agents", "agents_terminal_session_clock_check")
    requireCheck("agents", "agents_terminal_auth_floor_check", listOf("terminal_session_clock"))
    requireCheck("agents", "agents_revert_clock_check", listOf(">= 0"))
    rejectConstraint("agents", "agents_turn_barrier_check")
    requireCheck("agents", "agents_turn_clock_check")
    requireCheck("agents", "agents_turn_open_check", listOf("turn_open", "turn_clock"))
    requireCheck("agents", "agents_cwd_environment_check")
    requireCheck("agents", "agents_cwd_path_check")
    requireCheck("agents", "agents_provider_config_check", listOf("'responses'", "'acp'", "'gemini_interactions'", "'model'"))
    requireCheck("agent_commits", "agent_commits_responses_provider_id_check")
    requireConstraint("agent_commits", "PRIMARY KEY (id)")
    requireConstraint("agent_commits", "UNIQUE (agent_id, commit_index, part_index) INCLUDE (commit_type)", "idx_agent_commits_agent_index_part")
    requireCheck("agent_commits", "agent_commits_commit_index_check", listOf("> 0"))
    requireCheck("agent_commits", "agent_commits_part_index_check", listOf(">= 0"))
    requireCheck("agent_commits", "agent_commits_commit_type_check", CommitType.entries.map { it.wireName })
    requireCheck("agent_commits", "agent_commits_payload_type_check")
    requireCheck("agent_commits", "agent_commits_pending_shape_check")
    requireCheck("agent_commits", "agent_commits_ask_shape_check")
    requireConstraint("agent_commits", "FOREIGN KEY (agent_id) REFERENCES agents(agent_id) ON DELETE CASCADE")
    requireConstraint("acp_client_configs", "PRIMARY KEY (config_id)")
    requireConstraint("scheduled_jobs", "PRIMARY KEY (kind, job_key)")
    requireConstraint("schedules", "PRIMARY KEY (schedule_id)")
    requireConstraint("schedules", "FOREIGN KEY (root_agent_id) REFERENCES agents(agent_id) ON DELETE CASCADE")
    requireCheck("schedules", "schedules_schedule_id_check")
    requireCheck("schedules", "schedules_trigger_kind_check", listOf("trigger_kind", "'one_shot'", "'cron'"))
    requireCheck("schedules", "schedules_fire_seq_check", listOf("fire_seq", ">= 0"))
    requireCheck("schedules", "schedules_trigger_shape_check", listOf("trigger_kind", "isfinite(trigger_at)", "cron", "zone_id"))
    requireConstraint("pending_events", "PRIMARY KEY (event_id)")
    requireConstraint("pg_wakeup_outbox", "PRIMARY KEY (id)")
    requireConstraint("pg_wakeup_outbox", "FOREIGN KEY (agent_id) REFERENCES agents(agent_id) ON DELETE CASCADE")
    requireConstraint("pg_wakeup_outbox", "UNIQUE (agent_id, command_id)")
    requireCheck("pg_wakeup_outbox", "pg_wakeup_outbox_claim_check")

    requireIndexes(
        "agents",
        "idx_agents_parent", "idx_agents_unarchived_updated", "idx_agents_roots", "idx_agents_roots_cwd",
        "idx_agents_acp_client_config", "idx_agents_responses_provider", "idx_agents_turn_open",
    )
    rejectIndex("agents", "idx_agents_roots_completion")
    rejectIndex("agents", "idx_agents_unclosed_turn")
    requireIndexes("agent_commits", "idx_agent_commits_agent_type_index")
    requireUniqueIndex("agent_commits", "idx_agent_commits_source_event", listOf("source_event_id IS NOT NULL"))
    requireIndexes("acp_client_configs", "idx_acp_client_configs_env")
    requireIndexes("scheduled_jobs", "idx_jobs_due", "idx_jobs_expired", "idx_jobs_dead")
    requireIndexes("schedules", "idx_schedules_root_agent_id")
    rejectIndex("schedules", "idx_schedules_trigger_at")
    requireIndexes("pending_events", "idx_pending_events_gc", "idx_pending_events_empty_gc")
    requireUniqueIndex("agent_commits", "idx_agent_commits_one_lifecycle_decision", listOf("Completed.Success", "Completed.Failure", "Resume"))
    requireIndexes("pg_wakeup_outbox", "idx_pg_wakeup_outbox_live_head", "idx_pg_wakeup_outbox_dead_letter")
    rejectIndex("pg_wakeup_outbox", "idx_pg_wakeup_outbox_deliver_after")

    for ((name, columns) in CloudColumns) requireTable(name, *columns)
    requireConstraint("cloud_backend_metadata", "PRIMARY KEY (singleton_key)")
    requireConstraint("cloud_backend_metadata", "CHECK ((singleton_key = 1))")
    requireConstraint("cloud_environments", "PRIMARY KEY (environment_id)")
    requireConstraint("cloud_environments", "CHECK ((next_connection_generation >= 0))")
    requireConstraint("cloud_environment_shells", "PRIMARY KEY (environment_id, name)")
    requireConstraint("cloud_environment_shells", "FOREIGN KEY (environment_id) REFERENCES cloud_environments(environment_id) ON DELETE CASCADE")
    requireConstraint("cloud_environment_shells", "CHECK ((btrim(base_shell) <> ''::text))", "cloud_environment_shells_base_shell_check")
    requireConstraint("cloud_environment_shells", "CHECK ((btrim(script) <> ''::text))", "cloud_environment_shells_script_check")
    requireConstraint("cloud_device_tokens", "PRIMARY KEY (token_id)")
    requireConstraint("cloud_device_tokens", "UNIQUE (token_hash)")
    requireIndexes("cloud_device_tokens", "idx_cloud_device_tokens_bound_env")
    requireConstraint("cloud_browser_sessions", "PRIMARY KEY (session_id_hash)")
    requireConstraint("cloud_browser_sessions", "FOREIGN KEY (token_id) REFERENCES cloud_device_tokens(token_id) ON DELETE CASCADE")
    requireIndexes("cloud_browser_sessions", "idx_cloud_browser_sessions_token_id", "idx_cloud_browser_sessions_expires_at")
    val push = "cloud_web_push_subscriptions"
    requireConstraint(push, "PRIMARY KEY (binding_id)")
    requireConstraint(push, "UNIQUE (session_id_hash, scope_url)")
    requireConstraint(push, "FOREIGN KEY (session_id_hash) REFERENCES cloud_browser_sessions(session_id_hash) ON DELETE CASCADE")
    requireConstraint(push, "CHECK ((version >= 0))")
    requireCheck(push, "chk_push_material", listOf("enabled", "endpoint", "p256dh", "auth_secret"))
    requireUniqueIndex(push, "idx_push_endpoint", listOf("(endpoint)", "WHERE enabled"))
    requireConstraint("cloud_admin_user", "PRIMARY KEY (id)")
    requireConstraint("cloud_admin_user", "CHECK ((id = 1))")
    requireConstraint("cloud_webauthn_credentials", "PRIMARY KEY (credential_id)")
    requireConstraint("cloud_providers", "PRIMARY KEY (id)")
    requireConstraint("cloud_providers", "UNIQUE (label)")
    requireCheck("cloud_providers", "chk_cloud_providers_protocol", listOf("'chatgpt_oauth'", "'codex_api'", "'deepseek_responses'", "'gemini_interactions'"))
    requireCheck("cloud_providers", "chk_cloud_providers_gemini_store", listOf("gemini_store", "'gemini_interactions'"))
    requireCheck("cloud_providers", "chk_cloud_providers_health", listOf("'active'", "'refresh_failed'"))
    requireCheck("cloud_providers", "chk_cloud_providers_credentials", listOf("api_key", "access_token", "refresh_token"))
    requireConstraint("cloud_settings", "PRIMARY KEY (singleton_key)")
    requireConstraint("cloud_settings", "CHECK ((singleton_key = 1))")
    requireConstraint("cloud_settings", "CHECK ((revision >= 1))")
    requireConstraint("cloud_oauth_attempts", "PRIMARY KEY (attempt_id)")
    requireConstraint("cloud_oauth_attempts", "UNIQUE (state)")
    requireConstraint("cloud_device_auth", "PRIMARY KEY (device_code_hash)")
    requireConstraint("cloud_device_auth", "UNIQUE (user_code)")
    requireConstraint("cloud_passkey_challenges", "PRIMARY KEY (challenge)")
    connection.createStatement().use { stmt ->
        stmt.executeQuery("SELECT 1 FROM $s.cloud_backend_metadata WHERE singleton_key = 1").use { rs ->
            check(rs.next()) { "Missing backend identity in '$schema.cloud_backend_metadata'." }
        }
    }
}

/**
 * Returns whether the current app database role holds full ownership/administration privileges
 * required to run [grantReadOnlySqlRole] on [database]'s target schema without failing in a
 * dual-role (owner vs non-owner app role) deployment.
 */
public fun canGrantReadOnlySqlRole(
    database: PostgresDatabase,
    roleName: String,
    enforceReadOnlyRole: Boolean = true,
): Boolean = database.transaction {
    val jdbc = connection.connection as Connection
    val catalog = PostgresSchemaCatalog(jdbc, database.config.schema)
    val isSuperuser = jdbc.createStatement().use { stmt ->
        stmt.executeQuery("SELECT rolsuper FROM pg_catalog.pg_roles WHERE rolname = current_user").use { rs ->
            rs.next() && rs.getBoolean(1)
        }
    }
    if (isSuperuser) return@transaction true
    val ownsSchema = jdbc.prepareStatement(
        "SELECT pg_catalog.pg_has_role(current_user, nspowner, 'USAGE') FROM pg_catalog.pg_namespace WHERE oid = ?",
    ).use { stmt ->
        stmt.setLong(1, catalog.namespaceOid)
        stmt.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
    }
    if (!ownsSchema) return@transaction false
    val ownsAllObjects = jdbc.prepareStatement(
        """
        SELECT NOT EXISTS (
            SELECT 1 FROM pg_catalog.pg_class c
            WHERE c.relnamespace = ?
              AND c.relkind IN ('r', 'p', 'v', 'm', 'S', 'f')
              AND NOT pg_catalog.pg_has_role(current_user, c.relowner, 'USAGE')
        )
        """.trimIndent(),
    ).use { stmt ->
        stmt.setLong(1, catalog.namespaceOid)
        stmt.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
    }
    if (!ownsAllObjects) return@transaction false
    if (!enforceReadOnlyRole) return@transaction true
    jdbc.prepareStatement(
        """
        SELECT EXISTS (
            SELECT 1 FROM pg_catalog.pg_roles cur, pg_catalog.pg_roles target
            WHERE cur.rolname = current_user
              AND target.rolname = ?
              AND (cur.rolsuper OR (cur.rolcreaterole AND pg_catalog.pg_has_role(cur.oid, target.oid, 'ADMIN')))
        )
        """.trimIndent(),
    ).use { stmt ->
        stmt.setString(1, roleName)
        stmt.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
    }
}

/**
 * Grants the minimal `kodex agent sql` privileges: schema usage and SELECT on
 * `agents`, `agent_commits`, `session_catalog_view`, `agent_timeline_preview_view`, and `acp_client_configs` only,
 * and revokes all managed relations and sequences from `PUBLIC`.
 */
public fun grantReadOnlySqlRole(
    database: PostgresDatabase,
    roleName: String,
    enforceReadOnlyRole: Boolean = true,
) {
    val schemaIdent = quotePostgresIdentifier(database.config.schema)
    val roleIdent = quotePostgresIdentifier(roleName)
    database.transaction {
        val jdbc = connection.connection as Connection
        val catalog = PostgresSchemaCatalog(jdbc, database.config.schema)
        exec("REVOKE CREATE ON SCHEMA $schemaIdent FROM $roleIdent")
        // Table-level REVOKE also revokes the corresponding direct column grants.
        val privileges = readOnlyTablePrivileges(jdbc)
        exec("REVOKE $privileges ON ALL TABLES IN SCHEMA $schemaIdent FROM $roleIdent")
        exec("REVOKE ALL PRIVILEGES ON ALL SEQUENCES IN SCHEMA $schemaIdent FROM $roleIdent")
        val managedRelations = CoreRelations.filter { catalog.hasRelation(it) }
        if (managedRelations.isNotEmpty()) {
            val relations = managedRelations.joinToString { "$schemaIdent.${quotePostgresIdentifier(it)}" }
            exec("REVOKE $privileges ON TABLE $relations FROM PUBLIC")
        }
        exec("REVOKE ALL PRIVILEGES ON ALL SEQUENCES IN SCHEMA $schemaIdent FROM PUBLIC")
        exec("GRANT USAGE ON SCHEMA $schemaIdent TO $roleIdent")
        for (signature in ReadOnlyFunctions) exec("GRANT EXECUTE ON FUNCTION $schemaIdent.$signature TO $roleIdent")
        exec(
            "GRANT SELECT ON TABLE " +
                PublicReadOnlyRelations.joinToString { "$schemaIdent.${quotePostgresIdentifier(it)}" } +
                " TO $roleIdent",
        )
        if (enforceReadOnlyRole) {
            exec("ALTER ROLE $roleIdent SET default_transaction_read_only = on")
        }
    }
}

private fun readOnlyTablePrivileges(jdbc: Connection): String =
    "SELECT,INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER" +
        if (jdbc.metaData.databaseMajorVersion >= 17) ",MAINTAIN" else ""

/**
 * Verifies effective (including inherited and `PUBLIC`) privileges for [roleName] in [database]'s
 * target schema strictly by namespace and relation OIDs without modifying PostgreSQL state.
 * Throws [IllegalStateException] if any privilege exceeds or falls short of the read-only SQL contract.
 */
public fun verifyReadOnlySqlRole(
    database: PostgresDatabase,
    roleName: String,
) {
    database.transaction {
        val jdbc = connection.connection as Connection
        val catalog = PostgresSchemaCatalog(jdbc, database.config.schema)
        val violations = mutableListOf<String>()

        fun hasSchemaPriv(role: String, priv: String): Boolean =
            jdbc.prepareStatement("SELECT pg_catalog.has_schema_privilege(?, ?::oid, ?)").use { stmt ->
                stmt.setString(1, role)
                stmt.setLong(2, catalog.namespaceOid)
                stmt.setString(3, priv)
                stmt.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
            }

        fun hasTablePriv(role: String, relOid: Long, priv: String): Boolean =
            jdbc.prepareStatement("SELECT pg_catalog.has_table_privilege(?, ?::oid, ?)").use { stmt ->
                stmt.setString(1, role)
                stmt.setLong(2, relOid)
                stmt.setString(3, priv)
                stmt.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
            }

        fun hasSeqPriv(role: String, seqOid: Long, priv: String): Boolean =
            jdbc.prepareStatement("SELECT pg_catalog.has_sequence_privilege(?, ?::oid, ?)").use { stmt ->
                stmt.setString(1, role)
                stmt.setLong(2, seqOid)
                stmt.setString(3, priv)
                stmt.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
            }

        val roleExists = jdbc.prepareStatement("SELECT EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = ?)").use { stmt ->
            stmt.setString(1, roleName)
            stmt.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
        }
        check(roleExists) { "Read-only SQL role '$roleName' does not exist." }

        if (!hasSchemaPriv(roleName, "USAGE")) {
            violations += "role '$roleName' lacks USAGE on schema '${catalog.schema}'"
        }
        if (hasSchemaPriv(roleName, "CREATE")) {
            violations += "role '$roleName' must not have CREATE on schema '${catalog.schema}'"
        }

        val allTablePrivs = readOnlyTablePrivileges(jdbc).split(',')
        val writePrivs = allTablePrivs - "SELECT"

        fun checkColumnPrivileges(role: String, oid: Long, rel: String, allowSelect: Boolean) {
            val forbidden = if (allowSelect) "INSERT,UPDATE,REFERENCES" else "SELECT,INSERT,UPDATE,REFERENCES"
            jdbc.prepareStatement("SELECT pg_catalog.has_any_column_privilege(?, ?::oid, ?)").use { stmt ->
                stmt.setString(1, role)
                stmt.setLong(2, oid)
                stmt.setString(3, forbidden)
                stmt.executeQuery().use { rs ->
                    if (rs.next() && rs.getBoolean(1)) {
                        val grantee = if (role == "public") "PUBLIC" else "role '$role'"
                        violations += "$grantee has forbidden column privileges ($forbidden) on '${catalog.schema}.$rel'"
                    }
                }
            }
        }

        for (rel in PublicReadOnlyRelations) {
            val oid = catalog.relationOid(rel)
            if (oid == null) {
                violations += "missing public relation '$rel' in schema '${catalog.schema}'"
                continue
            }
            if (!hasTablePriv(roleName, oid, "SELECT")) {
                violations += "role '$roleName' lacks SELECT on '${catalog.schema}.$rel'"
            }
            checkColumnPrivileges(roleName, oid, rel, allowSelect = true)
            checkColumnPrivileges("public", oid, rel, allowSelect = false)
            if (hasTablePriv("public", oid, allTablePrivs.joinToString(","))) {
                violations += "PUBLIC must not have table privileges on '${catalog.schema}.$rel'"
            }
            for (priv in writePrivs) {
                if (hasTablePriv(roleName, oid, priv)) {
                    violations += "role '$roleName' must not have $priv on '${catalog.schema}.$rel'"
                }
            }
        }

        jdbc.prepareStatement("SELECT pg_catalog.has_function_privilege(?, ?, 'EXECUTE')").use { stmt ->
            for (signature in ReadOnlyFunctions) {
                stmt.setString(1, roleName)
                stmt.setString(2, "${quotePostgresIdentifier(catalog.schema)}.$signature")
                if (!stmt.executeQuery().use { it.next() && it.getBoolean(1) }) violations += "Missing EXECUTE on $signature"
            }
        }

        for (privRel in ManagedPrivateTables + "schema_version") {
            val oid = catalog.relationOid(privRel) ?: continue
            checkColumnPrivileges(roleName, oid, privRel, allowSelect = false)
            checkColumnPrivileges("public", oid, privRel, allowSelect = false)
            for (priv in allTablePrivs) {
                if (hasTablePriv(roleName, oid, priv)) {
                    violations += "role '$roleName' must not have $priv on private table '${catalog.schema}.$privRel'"
                }
                if (hasTablePriv("public", oid, priv)) {
                    violations += "PUBLIC must not have $priv on private table '${catalog.schema}.$privRel'"
                }
            }
        }

        val seqPrivs = listOf("USAGE", "SELECT", "UPDATE")
        for ((seqName, seqOid) in catalog.sequenceOids()) {
            for (priv in seqPrivs) {
                if (hasSeqPriv(roleName, seqOid, priv)) {
                    violations += "role '$roleName' must not have $priv on sequence '${catalog.schema}.$seqName'"
                }
                if (hasSeqPriv("public", seqOid, priv)) {
                    violations += "PUBLIC must not have $priv on sequence '${catalog.schema}.$seqName'"
                }
            }
        }

        check(violations.isEmpty()) {
            "Read-only SQL role '$roleName' failed privilege verification on schema '${catalog.schema}': ${violations.joinToString("; ")}"
        }
    }
}
