package io.github.stream29.kodex.app.backend.persistence.schema

import io.github.stream29.kodex.agentstorage.postgres.CatalogPrivateFunctions
import io.github.stream29.kodex.agentstorage.postgres.CorePrivateTables
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresV18HistorySql
import io.github.stream29.kodex.agentstorage.postgres.PostgresV18TablesSql
import io.github.stream29.kodex.agentstorage.postgres.PostgresV22OwnershipSql
import io.github.stream29.kodex.agentstorage.postgres.PostgresV27CatalogSql
import io.github.stream29.kodex.agentstorage.postgres.ReadOnlyFunctions

import io.github.stream29.kodex.eventbus.postgres.quotePostgresIdentifier
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.scheduler.postgres.scheduledJobsDdl
import java.sql.Connection
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
// The same catalog contract drives fresh-schema detection, validation and private-table grants.
private val CloudColumns = mapOf(
    "tenants" to arrayOf("tenant_id:text!", "name:text!", "created_at:timestamptz!", "updated_at:timestamptz!", "deleting_at:timestamptz"),
    "cloud_admin_audit_logs" to arrayOf(
        "audit_id:int8!", "occurred_at:timestamptz!", "source_ip:text!", "action:text!",
        "target_type:text!", "target_id:text!", "outcome:text!", "detail_json:jsonb!",
    ),
    "cloud_system_policy" to arrayOf("singleton:bool!", "invitations_enabled:bool!", "updated_at:timestamptz!"),
    "users" to arrayOf(
        "user_id:text!", "tenant_id:text!", "username:text!", "email:text", "email_verified_at:timestamptz",
        "display_name:text!", "password_hash:text!", "password_updated_at:timestamptz!",
        "tenant_role:text!", "deleting_at:timestamptz", "created_at:timestamptz!",
    ),
    "email_challenges" to arrayOf(
        "invite_id:text", "user_id:text", "target_digest:bytea!",
        "generation_salt:bytea!", "code_mac:bytea!",
        "expires_at:timestamptz!", "attempts_left:int4!",
    ),
    "email_send_limits" to arrayOf(
        "dimension:text!", "key_digest:bytea!",
        "window_start:timestamptz!", "send_count:int4!", "last_sent_at:timestamptz!",
    ),
    "tenant_invitations" to arrayOf(
        "invite_id:text!", "tenant_id:text!", "role:text!", "token_hash:text!", "invited_by:text", "expires_at:timestamptz!",
        "accepted_at:timestamptz", "accepted_user_id:text", "created_at:timestamptz!",
    ),
    "tenant_shared_settings" to arrayOf(
        "tenant_id:text!", "settings_json:jsonb!", "context_dirs_json:jsonb!", "revision:int8!", "updated_at:timestamptz!",
    ),
    "user_shared_settings" to arrayOf(
        "user_id:text!", "settings_json:jsonb!", "rejected_tenant_context_dirs_json:jsonb!", "custom_context_dirs_json:jsonb!",
        "revision:int8!", "updated_at:timestamptz!",
    ),
    "user_notification_hooks" to arrayOf(
        "hook_id:text!", "user_id:text!", "kind:text!", "name:text!", "environment_id:text!", "command:text!", "enabled:bool!",
        "created_at:timestamptz!", "updated_at:timestamptz!", "binding_generation:text!",
    ),
    "cloud_mcp_servers" to arrayOf(
        "server_id:text!", "owner_kind:text!", "tenant_id:text!", "user_id:text", "name:text!", "config_json:jsonb!",
        "oauth_state_json:jsonb", "generation:int8!", "created_at:timestamptz!", "updated_at:timestamptz!",
        "http_epoch:int8!",
    ),
    "cloud_backend_metadata" to arrayOf("singleton_key:int4!", "backend_instance_id:text!", "created_at:timestamptz!"),
    "cloud_environments" to arrayOf(
        "owner_kind:text!", "tenant_id:text!", "user_id:text",
        "environment_id:text!", "display_name:text!", "custom_display_name:text", "os_platform:text!", "hostname:text!",
        "auto_detected_shells_json:text!", "host_default_shell:text",
        "revoked_at:timestamptz", "last_heartbeat_at:timestamptz", "created_at:timestamptz!", "next_connection_generation:int8!",
    ),
    "cloud_environment_shells" to arrayOf(
        "environment_id:text!", "name:text!", "base_shell:text!", "script:text!", "description:text!",
        "created_at:timestamptz!", "updated_at:timestamptz!", "binding_generation:text!",
    ),
    "cloud_device_tokens" to arrayOf(
        "user_id:text",
        "token_id:text!", "label:text!", "token_hash:text!", "role:text!", "bound_environment_id:text",
        "created_at:timestamptz!", "expires_at:timestamptz", "revoked_at:timestamptz", "last_used_at:timestamptz",
    ),
    "cloud_browser_sessions" to arrayOf(
        "user_id:text!",
        "session_id_hash:text!", "token_id:text", "auth_method:text!", "created_at:timestamptz!", "expires_at:timestamptz!",
        "revoked_at:timestamptz", "last_seen_at:timestamptz",
    ),
    "user_web_push_subscriptions" to arrayOf(
        "user_id:text!",
        "binding_id:text!", "session_id_hash:text!", "scope_url:text!", "endpoint:text", "p256dh:text", "auth_secret:text",
        "enabled:bool!", "version:int8!", "created_at:timestamptz!", "updated_at:timestamptz!",
    ),
    "cloud_webauthn_credentials" to arrayOf(
        "user_id:text!", "user_handle:bytea!",
        "credential_id:text!", "label:text!", "public_key_cose:bytea!", "sign_count:int8!", "transports_json:text!",
        "aaguid:text", "created_at:timestamptz!", "last_used_at:timestamptz",
    ),
    "cloud_providers" to arrayOf(
        "owner_kind:text!", "tenant_id:text", "user_id:text",
        "id:text!", "label:text!", "protocol:text!", "capabilities_json:text!", "compaction_strategy_json:text!",
        "base_url:text", "api_key:text", "image_model:text", "extra_models_json:text!", "model_overrides_json:text!",
        "gemini_store:bool",
        "account_id:text", "email:text", "subscription_plan:text", "access_token:text", "refresh_token:text",
        "id_token:text", "expires_at:timestamptz", "last_refresh_at:timestamptz", "health:text!", "last_error:text",
        "created_at:timestamptz!", "updated_at:timestamptz!", "binding_generation:text!",
    ),
    "cloud_oauth_attempts" to arrayOf(
        "owner_kind:text!", "tenant_id:text!", "user_id:text",
        "attempt_id:text!", "state:text", "target_json:text!", "context_json:text!", "status:text!", "result_json:text",
        "next_poll_at:timestamptz", "expires_at:timestamptz!", "updated_at:timestamptz!",
    ),
    "cloud_device_auth" to arrayOf(
        "approved_user_id:text", "target_owner_kind:text",
        "device_code_hash:text!", "user_code:text!", "source:text!", "target_json:text!", "status:text!",
        "interval_seconds:int4!", "expires_at:timestamptz!", "next_poll_at:timestamptz",
    ),
    "cloud_passkey_challenges" to arrayOf(
        "user_id:text",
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

private val RetiredTables = setOf(
    "agent_control_settlements", "agent_await_deadlines", "cloud_openai_credentials", "dynamic_events", "event_awaits", "event_interests",
    "cloud_admin_user", "cloud_settings", "cloud_web_push_subscriptions",
)

private val CoreRelations = ManagedPrivateTables + setOf("schema_version") + PublicReadOnlyRelations
private val PolicyFunctions = listOf("agent_sql_owner_ids()", "agent_sql_owner_token(text)")
private val PrivateFunctions = CatalogPrivateFunctions + listOf(
    "agent_frozen_outcome_valid(jsonb)", "agent_pending_items_valid(jsonb,boolean)",
)

private fun resource(name: String): String =
    checkNotNull(PostgresSchemaCatalog::class.java.getResource("/$name.sql")).readText()

private fun bindMigrationRoles(jdbc: Connection, writer: String?, reader: String?) {
    jdbc.prepareStatement(
        "SELECT pg_catalog.set_config('kodex_v29.app_role', ?, true), pg_catalog.set_config('kodex_v29.ro_role', ?, true)",
    ).use { stmt ->
        stmt.setString(1, writer.orEmpty())
        stmt.setString(2, reader.orEmpty())
        stmt.execute()
    }
}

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
        add("SET LOCAL search_path TO $s, pg_catalog, pg_temp")
        add(resource("cloud-v22"))
        add(resource("cloud-v24-mcp"))
        // Reuse the historical base definitions only on a proven-empty schema.
        add(resource("cloud-v11"))
        add(resource("cloud-v21-web-push"))
        add("DROP TABLE $s.cloud_admin_user, $s.cloud_settings")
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
        add(PostgresV18TablesSql)
        add(PostgresV18HistorySql)
        add(resource("cloud-v22-columns"))
        add(resource("cloud-v22-constraints"))
        add(PostgresV22OwnershipSql)
        add("ALTER TABLE $s.cloud_providers DROP COLUMN generation RESTRICT")
        add(resource("cloud-v25-metadata-indexes"))
        add(resource("cloud-v26-tenant-roles"))
        add(PostgresV27CatalogSql)
        add(resource("cloud-v28-admin"))
        add(resource("cloud-v29-agent-access"))
        add("ALTER TABLE $s.users ADD COLUMN username TEXT COLLATE \"C\", ADD COLUMN email TEXT COLLATE \"C\"")
        // Fresh schemas reuse cloud-v30 (UUID identity), cloud-v32 (email verification), and cloud-v33
        // (provider binding_generation & manual compact receipts), initializing directly to v33.
        add(resource("cloud-v30"))
        add(resource("cloud-v32"))
        add(resource("cloud-v33"))
        add("REVOKE ALL PRIVILEGES ON TABLE $privateTableList FROM PUBLIC")
        add("REVOKE ALL PRIVILEGES ON TABLE ${PublicReadOnlyRelations.joinToString { "$s.${quotePostgresIdentifier(it)}" }} FROM PUBLIC")
        add("REVOKE ALL PRIVILEGES ON ALL SEQUENCES IN SCHEMA $s FROM PUBLIC")
    }
}

/** Predecessor PostgreSQL schema version (v32 email verification) requiring offline v32 -> v33 migration before startup. */
internal const val PredecessorSchemaVersion: Int = 32

/** Target PostgreSQL schema version for the Cloud JVM Backend store (v29 -> v30 -> v31 -> v32 -> v33 binding generation & manual compact receipts). */
public const val PostgresSchemaVersion: Int = 33

/** Lock wait timeout (< statement budget < socket timeout < Job 600s deadline) for migrate only. */
public const val MigrateLockTimeoutSeconds: Int = 30

/** Total SQL statement budget (< socket timeout < Job 600s deadline) for migrate only. */
public const val MigrateStatementBudgetSeconds: Int = 420

/** Socket read timeout applied only to the dedicated migrate connection. */
public const val MigrateSocketTimeoutSeconds: Int = 480

/** Creates the core schema on a fresh schema; refuses to overwrite existing Kodex relations. */
public fun initializeKodexPostgresSchema(database: PostgresDatabase) {
    database.transaction {
        ensureCoreSchema(connection.connection as Connection, database.config.schema, initializeOnly = true)
    }
}

/** Validates both halves of the shared settings store without issuing writes. */
public fun requireCloudSettingsSchema(database: PostgresDatabase) {
    database.transaction {
        val jdbc = connection.connection as Connection
        val catalog = PostgresSchemaCatalog(jdbc, database.config.schema)
        catalog.rejectRelation("cloud_settings")
        for (table in listOf("tenant_shared_settings", "user_shared_settings")) {
            catalog.requireTable(table, *CloudColumns.getValue(table))
        }
    }
}

/**
 * Initializes a fresh schema to v33 (reusing cloud-v30, cloud-v32, and cloud-v33 DDL)
 * or verifies an existing v33 schema idempotently (verify-only, no writes). Refuses automatic upgrade
 * of any non-empty older schema, including v29–v32: apply the offline v29 -> v30 (UUID identity),
 * v30 -> v31 (revert clock), v31 -> v32 (email verification), and v32 -> v33 (binding generation &
 * manual compact receipts) migrations first. Role grants and verification run on the same migration
 * connection and transaction before commit.
 */
public fun migrateKodexPostgresSchema(
    database: PostgresDatabase,
    appRole: String? = null,
    readOnlyRole: String? = null,
) {
    val budgetDeadline = TimeSource.Monotonic.markNow() + MigrateStatementBudgetSeconds.seconds
    database.transaction {
        val jdbc = connection.connection as Connection
        fun applyRemainingBudget() {
            val remainingMs = (-budgetDeadline.elapsedNow()).inWholeMilliseconds
            check(remainingMs > 0L) {
                "Migration exceeded ${MigrateStatementBudgetSeconds}s statement budget; rolling back."
            }
            jdbc.createStatement().use { stmt ->
                stmt.execute("SET LOCAL statement_timeout = '${remainingMs}ms'")
            }
        }
        jdbc.createStatement().use { stmt ->
            stmt.execute("SET TRANSACTION ISOLATION LEVEL READ COMMITTED")
            stmt.execute("SET LOCAL lock_timeout = '${MigrateLockTimeoutSeconds}s'")
        }
        applyRemainingBudget()
        var catalog = PostgresSchemaCatalog(jdbc, database.config.schema)
        catalog.rejectLegacySessions()
        val s = quotePostgresIdentifier(catalog.schema)
        val resolvedAppRole = appRole?.trim()?.takeIf(String::isNotEmpty)
        val resolvedRoRole = readOnlyRole?.trim()?.takeIf(String::isNotEmpty)
        bindMigrationRoles(jdbc, resolvedAppRole, resolvedRoRole)
        val existing = (CoreRelations + RetiredTables).filter { catalog.hasRelation(it) }
        if (existing.isEmpty()) {
            val ddl = coreDdlForSchema(catalog.schema)
            jdbc.createStatement().use { stmt -> ddl.forEach { stmt.execute(it) } }
            catalog = PostgresSchemaCatalog(jdbc, catalog.schema)
            revokeDefaultReaderGrants(jdbc, catalog, CoreRelations - SubagentDirectory)
            revokeCatalogPrivateFunctionsFromDefaults(jdbc, catalog)
            if (resolvedAppRole != null) {
                grantFreshAppRoleIfSeparate(jdbc, catalog, resolvedAppRole)
            }
            applyReadOnlyGrantsInTx(jdbc, catalog, resolvedRoRole)
            if (!catalog.hasRelation(SubagentDirectory)) installSubagentDirectory(jdbc, catalog)
            requireCoreSchema(jdbc, catalog)
            verifyCatalogAppRolePrivileges(jdbc, catalog, resolvedAppRole)
            verifyAdminAppRolePrivileges(jdbc, catalog, resolvedAppRole)
            verifyEmailAppRolePrivileges(jdbc, catalog, resolvedAppRole)
            verifyCompactReceiptAppRolePrivileges(jdbc, catalog, resolvedAppRole)
            verifyDefaultAndRequestedReaders(jdbc, catalog, resolvedRoRole)
            return@transaction
        }
        check(catalog.hasRelation("schema_version")) {
            "Cannot migrate PostgreSQL schema '${catalog.schema}': schema_version is missing (found $existing)."
        }
        jdbc.createStatement().use { stmt -> stmt.execute("LOCK TABLE $s.schema_version IN ACCESS EXCLUSIVE MODE") }
        applyRemainingBudget()
        val version = jdbc.createStatement().use { stmt ->
            stmt.executeQuery("SELECT singleton, version FROM $s.schema_version").use { rs ->
                check(rs.next() && rs.getBoolean(1)) {
                    "Expected a single singleton=true row in '$s.schema_version'."
                }
                val v = rs.getInt(2)
                check(!rs.next()) { "Expected a single row in '$s.schema_version'." }
                v
            }
        }
        when (version) {
            PostgresSchemaVersion -> {
                // Verify-only re-entry: no DDL, GRANT, REVOKE or UPDATE.
                requireCoreSchema(jdbc, catalog)
                verifyCatalogBackfillParity(jdbc, catalog)
                verifyCatalogAppRolePrivileges(jdbc, catalog, resolvedAppRole)
                verifyAdminAppRolePrivileges(jdbc, catalog, resolvedAppRole)
                verifyEmailAppRolePrivileges(jdbc, catalog, resolvedAppRole)
                verifyCompactReceiptAppRolePrivileges(jdbc, catalog, resolvedAppRole)
                verifyDefaultAndRequestedReaders(jdbc, catalog, resolvedRoRole)
            }
            PredecessorSchemaVersion -> error(
                "Automatic upgrade from PostgreSQL schema v$PredecessorSchemaVersion to v$PostgresSchemaVersion on " +
                    "'${catalog.schema}' is not supported. Run scripts/maintenance/v$PredecessorSchemaVersion-to-v$PostgresSchemaVersion.sql " +
                    "(provider binding_generation & manual compact receipts) before verifying v$PostgresSchemaVersion.",
            )
            else -> error(
                "Unsupported PostgreSQL schema version v$version on '${catalog.schema}'. " +
                    "Automatic upgrade is disabled; expected v$PostgresSchemaVersion. For older schemas, apply the " +
                    "offline migrations sequentially through v29 -> v30 (UUID identity) -> v31 (revert clock) -> " +
                    "v$PredecessorSchemaVersion (email verification) -> v$PostgresSchemaVersion " +
                    "(binding generation & manual compact receipts) before verifying v$PostgresSchemaVersion.",
            )
        }
    }
}

/** Validates v33 (or initializes an empty schema reusing cloud-v30, cloud-v32, and cloud-v33 DDL) and installs the optional owner-managed G106 index. Never upgrades older schemas. */
public fun ensureKodexPostgresSchema(database: PostgresDatabase) {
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
        bindMigrationRoles(connection, null, null)
        val ddl = coreDdlForSchema(catalog.schema)
        connection.createStatement().use { stmt -> ddl.forEach { stmt.execute(it) } }
        catalog = PostgresSchemaCatalog(connection, catalog.schema)
        revokeDefaultReaderGrants(connection, catalog, CoreRelations - SubagentDirectory)
        revokeCatalogPrivateFunctionsFromDefaults(connection, catalog)
        applyReadOnlyGrantsInTx(connection, catalog, readOnlyRole = null)
    }
    requireCoreSchema(connection, catalog)
    if (!catalog.hasRelation(SubagentDirectory)) installSubagentDirectory(connection, catalog)
}

// A schema owner may have ALTER DEFAULT PRIVILEGES grants in addition to PUBLIC.
private fun revokeDefaultReaderGrants(connection: Connection, catalog: PostgresSchemaCatalog, tables: Set<String>) {
    connection.createStatement().use { stmt ->
        val reader = stmt.executeQuery("SELECT pg_catalog.to_regrole('kodex_sql_ro') IS NOT NULL").use { it.next() && it.getBoolean(1) }
        if (!reader) return
        val schema = quotePostgresIdentifier(catalog.schema)
        val relations = tables.joinToString { "$schema.${quotePostgresIdentifier(it)}" }
        stmt.execute("REVOKE ALL ON TABLE $relations FROM kodex_sql_ro")
    }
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
        revokeDefaultReaderGrants(connection, catalog, setOf(SubagentDirectory))
    }
}

private fun requireCoreSchema(
    connection: Connection,
    catalog: PostgresSchemaCatalog,
) = with(catalog) {
    requireTable("schema_version", "singleton:bool!", "version:int4!")
    requireStrictSchemaVersionAndProviderLayout(connection, catalog)
    val s = quotePostgresIdentifier(schema)
    connection.createStatement().use { stmt ->
        stmt.executeQuery("SELECT singleton, version FROM $s.schema_version").use { rs ->
            check(rs.next() && rs.getBoolean(1) && rs.getInt(2) == PostgresSchemaVersion && !rs.next()) {
                "Expected PostgreSQL schema v$PostgresSchemaVersion. Apply the offline migrations sequentially " +
                    "through v29 -> v30 (UUID identity) -> v31 (revert clock) -> " +
                    "v$PredecessorSchemaVersion (email verification) -> v$PostgresSchemaVersion " +
                    "(binding generation & manual compact receipts) before startup."
            }
        }
        // Pin deparsing and regclass resolution to this namespace, even for callers
        // whose connection normally selects a different schema.
        stmt.execute("SET LOCAL search_path TO $s, pg_catalog, pg_temp")
        check(hasRelation("agent_frozen_outcomes")) { "Unexpected frozen outcome table layout." }
        stmt.execute(resource("cloud-v29-isolation"))
        stmt.execute(resource("cloud-v29-verify"))
    }
    RetiredTables.forEach(::rejectRelation)
    requireTable(
        "agents",
        "agent_id:int4!", "parent_agent_id:int4", "session_type:text!", "name:text",
        "tenant_id:text!", "owner_user_id:text!",
        "created_at:timestamptz", "updated_at:timestamptz", "archived_at:timestamptz",
        "revert_clock:int8!", "turn_clock:int8!", "turn_open:bool!",
        "cwd_environment:text!", "cwd_path:text!", "provider_config:jsonb!",
        "ask_clock:int8!", "terminal_session_clock:int8!", "terminal_auth_floor:int8!",
        "catalog_frontier:text",
    )
    requireTable(
        "catalog_owner_revision",
        "tenant_id:text!", "owner_user_id:text!", "slot:int2!", "revision:xid8!",
    )
    requireTable(
        "agent_commits",
        "id:int8!", "agent_id:int4!", "commit_index:int8!", "part_index:int4!",
        "commit_type:text!", "created_at:timestamptz!", "payload:jsonb!", "source_event_id:text",
    )
    requireTable(
        "agent_compact_receipts",
        "agent_id:int4!", "command_id:text!", "target_revert_clock:int8", "executed_revert_clock:int8!",
        "resume_intent:text!", "outcome_kind:text!", "checkpoint_index:int8", "unchanged_reason:text",
        "execution_followup:text!", "created_at:timestamptz!",
    )
    requireIdentityByDefault("agent_commits", "id")
    requireTable(
        "acp_client_configs", "config_id:text!", "name:text!", "environment_id:text!", "command:text!",
        "owner_kind:text!", "tenant_id:text!", "user_id:text",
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
        "tenant_id:text!",
        "created_at:timestamptz!", "updated_at:timestamptz!",
        "terminal_environment_id:text",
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
        "owner_user_id:text", "tenant_id:text",
    )
    requireReadOnlyView(
        "agent_timeline_preview_view",
        "agent_id:int4", "commit_index:int8", "part_index:int4", "commit_type:text", "created_at:timestamptz",
        "payload_bytes:int4", "preview:text",
    )
    connection.prepareStatement(
        """
        WITH relations AS (SELECT * FROM pg_catalog.pg_class WHERE relnamespace = ?)
        SELECT (SELECT count(*) FROM relations c JOIN pg_catalog.pg_trigger t ON t.tgrelid = c.oid
            WHERE (c.relname, t.tgname) IN (('agents','agents_require_owner'),('cloud_providers','cloud_providers_require_label'),
                ('users','users_fixed_identity'),('tenants','tenants_fixed_identity')) AND t.tgenabled IN ('O','A')) = 4
        """.trimIndent(),
    ).use { statement ->
        statement.setLong(1, namespaceOid)
        statement.executeQuery().use { rows ->
            check(rows.next() && rows.getBoolean(1)) {
                "PostgreSQL v$PostgresSchemaVersion ownership triggers are missing."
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
    requireCheck(
        "agents",
        "agents_catalog_frontier_check",
        listOf(
            "parent_agent_id IS NULL", "catalog_frontier IS NOT NULL",
            "'tool_pending'", "'await_pending'", "'empty'", "'error'",
            "'completed_success'", "'resuming'", "'user_message'", "'tool_completed'", "'assistant_commentary'",
        ),
    )
    requireConstraint("catalog_owner_revision", "PRIMARY KEY (tenant_id, owner_user_id, slot)")
    requireConstraint("catalog_owner_revision", "FOREIGN KEY (owner_user_id, tenant_id) REFERENCES users(user_id, tenant_id) ON DELETE CASCADE")
    requireCheck("catalog_owner_revision", "catalog_owner_revision_slot_check", listOf("slot", "0", "31"))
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
        "idx_agents_owner_unarchived_updated", "idx_agents_tenant_owner_env", "idx_agents_roots_owner_env_cwd",
    )
    rejectIndex("agents", "idx_agents_tenant")
    rejectIndex("agents", "idx_agents_roots_completion")
    rejectIndex("agents", "idx_agents_unclosed_turn")
    requireStrictCatalogProjection(connection, catalog)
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
    requireConstraint("tenants", "PRIMARY KEY (tenant_id)")
    requireIndexes("tenants", "tenants_deleting_at_idx")
    requireAdminPanelSchema(connection, catalog)
    requireConstraint("users", "PRIMARY KEY (user_id)")
    requireConstraint("users", "UNIQUE (user_id, tenant_id)")
    requireConstraint("users", "FOREIGN KEY (tenant_id) REFERENCES tenants(tenant_id) ON DELETE RESTRICT")
    requireCheck("users", "users_tenant_role_check", listOf("'owner'", "'admin'", "'member'"))
    requireUniqueIndex("users", "users_single_active_owner_idx", listOf("(tenant_id)", "tenant_role = 'owner'", "deleting_at IS NULL"))
    requireConstraint("tenant_invitations", "PRIMARY KEY (invite_id)")
    requireConstraint("tenant_invitations", "UNIQUE (token_hash)")
    requireCheck("tenant_invitations", "tenant_invitations_role_check", listOf("'owner'", "'admin'", "'member'"))
    for (column in listOf("invited_by", "accepted_user_id")) {
        requireConstraint("tenant_invitations", "FOREIGN KEY ($column) REFERENCES users(user_id) ON DELETE SET NULL")
    }
    requireConstraint("tenant_shared_settings", "PRIMARY KEY (tenant_id)")
    requireConstraint("user_shared_settings", "PRIMARY KEY (user_id)")
    for (table in listOf("tenant_shared_settings", "user_shared_settings")) requireConstraint(table, "CHECK ((revision >= 1))")
    requireConstraint("user_notification_hooks", "PRIMARY KEY (hook_id)")
    requireConstraint("user_notification_hooks", "UNIQUE (user_id, kind, name)")
    requireCheck("user_notification_hooks", "user_notification_hooks_kind_check", listOf("'notification'", "'tui_local_error'"))
    requireConstraint("cloud_mcp_servers", "PRIMARY KEY (server_id)")
    requireCheck("cloud_mcp_servers", "cloud_mcp_servers_owner_kind_check", listOf("'user'", "'tenant'"))
    val resources = listOf("cloud_environments", "cloud_providers", "cloud_oauth_attempts", "cloud_mcp_servers", "acp_client_configs")
    for (table in resources + listOf("tenant_invitations", "tenant_shared_settings", "agents", "pending_events")) {
        requireConstraint(table, "FOREIGN KEY (tenant_id) REFERENCES tenants(tenant_id) ON DELETE CASCADE")
    }
    for (table in resources) {
        requireConstraint(table, "FOREIGN KEY (user_id, tenant_id) REFERENCES users(user_id, tenant_id) ON DELETE CASCADE")
        requireCheck(table, "${table}_owner_check", listOf("owner_kind", "'user'", "user_id IS NOT NULL"))
    }
    for (table in listOf("cloud_mcp_servers", "acp_client_configs")) requireConstraint(table, "UNIQUE (tenant_id, name)")
    requireConstraint("agents", "FOREIGN KEY (owner_user_id, tenant_id) REFERENCES users(user_id, tenant_id) ON DELETE CASCADE")
    for (table in listOf(
        "cloud_webauthn_credentials", "cloud_browser_sessions", "cloud_device_tokens", "cloud_passkey_challenges",
        "user_web_push_subscriptions", "user_shared_settings", "user_notification_hooks",
    )) requireConstraint(table, "FOREIGN KEY (user_id) REFERENCES users(user_id) ON DELETE CASCADE")
    requireConstraint("cloud_device_auth", "FOREIGN KEY (approved_user_id) REFERENCES users(user_id) ON DELETE CASCADE")
    requireCheck("cloud_device_auth", "cloud_device_auth_target_check", listOf("'user'", "'tenant'"))
    requireConstraint("cloud_device_tokens", "FOREIGN KEY (bound_environment_id) REFERENCES cloud_environments(environment_id) ON DELETE CASCADE")
    requireCheck("cloud_device_tokens", "cloud_device_tokens_owner_check", listOf("'FrontendClient'", "'EnvironmentAgent'", "user_id", "bound_environment_id"))
    requireUniqueIndex("cloud_environments", "uq_cloud_environments_active_name", listOf("tenant_id", "btrim(custom_display_name)", "display_name", "revoked_at IS NULL"))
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
    val push = "user_web_push_subscriptions"
    requireConstraint(push, "PRIMARY KEY (binding_id)")
    requireConstraint(push, "UNIQUE (session_id_hash, scope_url)")
    requireConstraint(push, "FOREIGN KEY (session_id_hash) REFERENCES cloud_browser_sessions(session_id_hash) ON DELETE CASCADE")
    requireConstraint(push, "CHECK ((version >= 0))")
    requireCheck(push, "chk_push_material", listOf("enabled", "endpoint", "p256dh", "auth_secret"))
    requireUniqueIndex(push, "idx_push_endpoint", listOf("(endpoint)", "WHERE enabled"))
    requireConstraint("cloud_webauthn_credentials", "PRIMARY KEY (credential_id)")
    requireConstraint("cloud_providers", "PRIMARY KEY (id)")
    rejectConstraint("cloud_providers", "uq_cloud_providers_label")
    requireUniqueIndex("cloud_providers", "uq_cloud_providers_tenant_label", listOf("(tenant_id, label)", "tenant_id IS NOT NULL"))
    requireUniqueIndex("cloud_providers", "uq_cloud_providers_platform_label", listOf("(label)", "owner_kind = 'platform'"))
    requireCheck("cloud_providers", "chk_cloud_providers_protocol", listOf("'chatgpt_oauth'", "'codex_api'", "'deepseek_responses'", "'gemini_interactions'"))
    requireCheck("cloud_providers", "chk_cloud_providers_gemini_store", listOf("gemini_store", "'gemini_interactions'"))
    requireCheck("cloud_providers", "chk_cloud_providers_health", listOf("'active'", "'refresh_failed'"))
    requireCheck("cloud_providers", "chk_cloud_providers_credentials", listOf("api_key", "access_token", "refresh_token"))
    requireConstraint("cloud_oauth_attempts", "PRIMARY KEY (attempt_id)")
    requireConstraint("cloud_oauth_attempts", "UNIQUE (state)")
    requireConstraint("cloud_device_auth", "PRIMARY KEY (device_code_hash)")
    requireConstraint("cloud_device_auth", "UNIQUE (user_code)")
    requireConstraint("cloud_passkey_challenges", "PRIMARY KEY (challenge)")
    requireStrictV25MetadataIndexes(connection, catalog)
    requireStrictV26TenantRoles(connection, catalog)
    requireStrictV30IdentitySchema(connection, catalog)
    requireStrictV32EmailVerificationSchema(connection, catalog)
    requireStrictV33Schema(connection, catalog)
    connection.createStatement().use { stmt ->
        stmt.executeQuery("SELECT 1 FROM $s.cloud_backend_metadata WHERE singleton_key = 1").use { rs ->
            check(rs.next()) { "Missing backend identity in '$schema.cloud_backend_metadata'." }
        }
    }
}

private fun requireAdminPanelSchema(connection: Connection, catalog: PostgresSchemaCatalog) = with(catalog) {
    requireConstraint("cloud_admin_audit_logs", "PRIMARY KEY (audit_id)")
    requireCheck("cloud_admin_audit_logs", "cloud_admin_audit_logs_outcome_check", listOf("'succeeded'", "'accepted'", "'rejected'", "'failed'"))
    requireIndexes("cloud_admin_audit_logs", "cloud_admin_audit_logs_occurred_idx", "cloud_admin_audit_logs_target_idx")
    requireConstraint("cloud_system_policy", "PRIMARY KEY (singleton)")
    requireCheck("cloud_system_policy", "cloud_system_policy_singleton_check", listOf("singleton"))
    connection.prepareStatement(
        """SELECT EXISTS (
               SELECT FROM pg_catalog.pg_index x
               JOIN pg_catalog.pg_class t ON t.oid = x.indrelid
               JOIN pg_catalog.pg_class i ON i.oid = x.indexrelid
               WHERE t.relnamespace = ? AND i.relnamespace = ?
                 AND t.relname = 'tenants' AND i.relname = 'tenants_deleting_at_idx'
                 AND t.relkind = 'r' AND t.relpersistence = 'p' AND NOT t.relrowsecurity
                 AND x.indisvalid AND x.indisready AND x.indislive AND NOT x.indisunique
                 AND pg_catalog.pg_get_expr(x.indpred, x.indrelid) = '(deleting_at IS NOT NULL)'
           ) AND EXISTS (
               SELECT FROM pg_catalog.pg_attribute a
               JOIN pg_catalog.pg_class c ON c.oid = a.attrelid
               WHERE c.relnamespace = ? AND c.relname = 'cloud_admin_audit_logs'
                 AND a.attname = 'audit_id' AND NOT a.attisdropped AND a.attidentity = 'a'
           ) AND (SELECT count(*) FROM ${quotePostgresIdentifier(schema)}.cloud_system_policy) = 1
             AND EXISTS (SELECT FROM ${quotePostgresIdentifier(schema)}.cloud_system_policy WHERE singleton IS TRUE)""",
    ).use { stmt ->
        stmt.setLong(1, catalog.namespaceOid)
        stmt.setLong(2, catalog.namespaceOid)
        stmt.setLong(3, catalog.namespaceOid)
        stmt.executeQuery().use { rows ->
            check(rows.next() && rows.getBoolean(1)) {
                "PostgreSQL schema '${catalog.schema}' is not current. Missing v28 tenants_deleting_at_idx predicate, audit identity column, or singleton cloud_system_policy row."
            }
        }
    }
}

private fun requireStrictV25MetadataIndexes(connection: Connection, catalog: PostgresSchemaCatalog) {
    val sql = """
        SELECT count(*)
        FROM (VALUES
            ('cloud_environments', 'idx_cloud_environments_tenant_user', ARRAY['tenant_id', 'user_id']::text[], NULL::text),
            ('cloud_device_tokens', 'idx_cloud_device_tokens_user', ARRAY['user_id']::text[], '(user_id IS NOT NULL)'),
            ('cloud_providers', 'idx_cloud_providers_user', ARRAY['user_id']::text[], '(user_id IS NOT NULL)'),
            ('cloud_browser_sessions', 'idx_cloud_browser_sessions_user', ARRAY['user_id']::text[], NULL::text),
            ('cloud_browser_sessions', 'idx_cloud_browser_sessions_revoked', ARRAY['revoked_at']::text[], '(revoked_at IS NOT NULL)')
        ) AS spec(tbl, idx, cols, pred)
        WHERE EXISTS (
            SELECT FROM pg_catalog.pg_index x
            JOIN pg_catalog.pg_class t ON t.oid = x.indrelid
            JOIN pg_catalog.pg_class i ON i.oid = x.indexrelid
            JOIN pg_catalog.pg_am am ON am.oid = i.relam
            WHERE t.relnamespace = ? AND i.relnamespace = ?
              AND t.relname = spec.tbl AND i.relname = spec.idx
              AND t.relkind = 'r' AND t.relpersistence = 'p' AND i.relkind = 'i'
              AND x.indisvalid AND x.indisready AND x.indislive
              AND NOT x.indisprimary AND NOT x.indisunique AND NOT x.indisexclusion
              AND NOT x.indnullsnotdistinct
              AND am.amname = 'btree'
              AND x.indexprs IS NULL
              AND x.indnkeyatts = pg_catalog.cardinality(spec.cols)
              AND x.indnatts = pg_catalog.cardinality(spec.cols)
              AND pg_catalog.array_length(x.indkey::int2[], 1) = pg_catalog.cardinality(spec.cols)
              AND pg_catalog.array_length(x.indoption::int2[], 1) = pg_catalog.cardinality(spec.cols)
              AND pg_catalog.array_length(x.indcollation::oid[], 1) = pg_catalog.cardinality(spec.cols)
              AND pg_catalog.array_length(x.indclass::oid[], 1) = pg_catalog.cardinality(spec.cols)
              AND NOT EXISTS (
                  SELECT FROM pg_catalog.unnest(x.indkey::int2[]) AS k(attnum) WHERE k.attnum <= 0
              )
              AND (
                  SELECT pg_catalog.array_agg(a.attname::text ORDER BY k.ord)
                  FROM pg_catalog.unnest(x.indkey::int2[]) WITH ORDINALITY AS k(attnum, ord)
                  JOIN pg_catalog.pg_attribute a ON a.attrelid = x.indrelid AND a.attnum = k.attnum AND NOT a.attisdropped
              ) = spec.cols
              AND (
                  SELECT pg_catalog.array_agg(o.opt ORDER BY o.ord)
                  FROM pg_catalog.unnest(x.indoption::int2[]) WITH ORDINALITY AS o(opt, ord)
              ) = pg_catalog.array_fill(0::int2, ARRAY[pg_catalog.cardinality(spec.cols)])
              AND NOT EXISTS (
                  SELECT FROM pg_catalog.unnest(x.indkey::int2[]) WITH ORDINALITY AS k(attnum, ord)
                  LEFT JOIN pg_catalog.unnest(x.indcollation::oid[]) WITH ORDINALITY AS c(coll, ord) ON c.ord = k.ord
                  LEFT JOIN pg_catalog.pg_attribute a ON a.attrelid = x.indrelid AND a.attnum = k.attnum AND NOT a.attisdropped
                  WHERE a.attnum IS NULL OR c.coll IS NULL OR a.attcollation IS DISTINCT FROM c.coll
              )
              AND NOT EXISTS (
                  SELECT FROM pg_catalog.unnest(x.indkey::int2[]) WITH ORDINALITY AS k(attnum, ord)
                  LEFT JOIN pg_catalog.unnest(x.indclass::oid[]) WITH ORDINALITY AS o(opc, ord) ON o.ord = k.ord
                  LEFT JOIN pg_catalog.pg_attribute a ON a.attrelid = x.indrelid AND a.attnum = k.attnum AND NOT a.attisdropped
                  LEFT JOIN pg_catalog.pg_opclass op ON op.oid = o.opc
                  WHERE a.attnum IS NULL OR op.oid IS NULL
                    OR op.opcnamespace IS DISTINCT FROM 'pg_catalog'::regnamespace
                    OR op.opcmethod IS DISTINCT FROM am.oid
                    OR op.opcintype IS DISTINCT FROM a.atttypid
                    OR NOT op.opcdefault
              )
              AND (
                  (spec.pred IS NULL AND x.indpred IS NULL)
                  OR (spec.pred IS NOT NULL AND x.indpred IS NOT NULL AND pg_catalog.pg_get_expr(x.indpred, x.indrelid) = spec.pred)
              )
        )
    """.trimIndent()
    connection.prepareStatement(sql).use { stmt ->
        stmt.setLong(1, catalog.namespaceOid)
        stmt.setLong(2, catalog.namespaceOid)
        stmt.executeQuery().use { rows ->
            check(rows.next() && rows.getInt(1) == 5) {
                "PostgreSQL schema '${catalog.schema}' is not current. Missing or invalid required v25 metadata indexes."
            }
        }
    }
}

private fun requireStrictV26TenantRoles(connection: Connection, catalog: PostgresSchemaCatalog) {
    val indexSql = """
        SELECT count(*)
        FROM pg_catalog.pg_index x
        JOIN pg_catalog.pg_class t ON t.oid = x.indrelid
        JOIN pg_catalog.pg_class i ON i.oid = x.indexrelid
        JOIN pg_catalog.pg_am am ON am.oid = i.relam
        WHERE t.relnamespace = ? AND i.relnamespace = ?
          AND t.relname = 'users' AND i.relname = 'users_single_active_owner_idx'
          AND t.relkind = 'r' AND t.relpersistence = 'p' AND i.relkind = 'i'
          AND x.indisvalid AND x.indisready AND x.indislive
          AND NOT x.indisprimary AND x.indisunique AND NOT x.indisexclusion
          AND NOT x.indnullsnotdistinct
          AND am.amname = 'btree'
          AND x.indexprs IS NULL
          AND x.indnkeyatts = 1 AND x.indnatts = 1
          AND pg_catalog.array_length(x.indkey::int2[], 1) = 1
          AND pg_catalog.array_length(x.indoption::int2[], 1) = 1
          AND pg_catalog.array_length(x.indcollation::oid[], 1) = 1
          AND pg_catalog.array_length(x.indclass::oid[], 1) = 1
          AND NOT EXISTS (
              SELECT FROM pg_catalog.unnest(x.indkey::int2[]) AS k(attnum) WHERE k.attnum <= 0
          )
          AND (
              SELECT pg_catalog.array_agg(a.attname::text ORDER BY k.ord)
              FROM pg_catalog.unnest(x.indkey::int2[]) WITH ORDINALITY AS k(attnum, ord)
              JOIN pg_catalog.pg_attribute a ON a.attrelid = x.indrelid AND a.attnum = k.attnum AND NOT a.attisdropped
          ) = ARRAY['tenant_id']::text[]
          AND (
              SELECT pg_catalog.array_agg(o.opt ORDER BY o.ord)
              FROM pg_catalog.unnest(x.indoption::int2[]) WITH ORDINALITY AS o(opt, ord)
          ) = ARRAY[0::int2]
          AND NOT EXISTS (
              SELECT FROM pg_catalog.unnest(x.indkey::int2[]) WITH ORDINALITY AS k(attnum, ord)
              LEFT JOIN pg_catalog.unnest(x.indcollation::oid[]) WITH ORDINALITY AS c(coll, ord) ON c.ord = k.ord
              LEFT JOIN pg_catalog.unnest(x.indclass::oid[]) WITH ORDINALITY AS o(opc, ord) ON o.ord = k.ord
              LEFT JOIN pg_catalog.pg_attribute a ON a.attrelid = x.indrelid AND a.attnum = k.attnum AND NOT a.attisdropped
              LEFT JOIN pg_catalog.pg_opclass op ON op.oid = o.opc
              WHERE a.attnum IS NULL OR c.coll IS NULL OR a.attcollation IS DISTINCT FROM c.coll
                 OR op.oid IS NULL
                 OR op.opcnamespace IS DISTINCT FROM 'pg_catalog'::regnamespace
                 OR op.opcmethod IS DISTINCT FROM am.oid
                 OR op.opcintype IS DISTINCT FROM a.atttypid
                 OR NOT op.opcdefault
          )
          AND x.indpred IS NOT NULL
          AND pg_catalog.pg_get_expr(x.indpred, x.indrelid) = '((tenant_role = ''owner''::text) AND (deleting_at IS NULL))'
    """.trimIndent()
    connection.prepareStatement(indexSql).use { stmt ->
        stmt.setLong(1, catalog.namespaceOid)
        stmt.setLong(2, catalog.namespaceOid)
        stmt.executeQuery().use { rows ->
            check(rows.next() && rows.getInt(1) == 1) {
                "PostgreSQL schema '${catalog.schema}' is not current. Missing or invalid required v26 users_single_active_owner_idx index."
            }
        }
    }
    val checkSql = """
        SELECT count(*)
        FROM (VALUES
            ('users', 'users_tenant_role_check', 'CHECK ((tenant_role = ANY (ARRAY[''owner''::text, ''admin''::text, ''member''::text])))'),
            ('tenant_invitations', 'tenant_invitations_role_check', 'CHECK ((role = ANY (ARRAY[''owner''::text, ''admin''::text, ''member''::text])))')
        ) AS spec(tbl, con, def)
        WHERE EXISTS (
            SELECT FROM pg_catalog.pg_constraint k
            JOIN pg_catalog.pg_class c ON c.oid = k.conrelid
            WHERE c.relnamespace = ? AND c.relname = spec.tbl
              AND k.conname = spec.con AND k.contype = 'c' AND k.convalidated
              AND pg_catalog.pg_get_constraintdef(k.oid) = spec.def
        )
    """.trimIndent()
    connection.prepareStatement(checkSql).use { stmt ->
        stmt.setLong(1, catalog.namespaceOid)
        stmt.executeQuery().use { rows ->
            check(rows.next() && rows.getInt(1) == 2) {
                "PostgreSQL schema '${catalog.schema}' is not current. Missing or invalid required v26 three-role CHECK constraints."
            }
        }
    }
}

private fun requireStrictV30IdentitySchema(connection: Connection, catalog: PostgresSchemaCatalog) = with(catalog) {
    requireCollationC("users", "username")
    requireCollationC("users", "email")
    val idDefault = "(gen_random_uuid())::text"
    requireDefault("tenants", "tenant_id", idDefault)
    requireDefault("users", "user_id", idDefault)
    val prevSearchPath = connection.createStatement().use { stmt ->
        stmt.executeQuery("SELECT pg_catalog.current_setting('search_path')").use { rs ->
            check(rs.next()) { "Unable to read current search_path." }
            rs.getString(1)
        }
    }
    // Deparse defaults and CHECK constraints with pg_catalog first so shadowed functions/operators cannot pass.
    connection.createStatement().use { stmt ->
        stmt.execute("SELECT pg_catalog.set_config('search_path', 'pg_catalog, pg_temp', true)")
    }
    val defaultsCount = connection.prepareStatement(
        """
        SELECT count(*)
        FROM (VALUES
            ('tenants', 'tenant_id'),
            ('users', 'user_id')
        ) AS spec(tbl, col)
        WHERE EXISTS (
            SELECT FROM pg_catalog.pg_class c
            JOIN pg_catalog.pg_attribute a ON a.attrelid = c.oid
            JOIN pg_catalog.pg_attrdef d ON d.adrelid = a.attrelid AND d.adnum = a.attnum
            WHERE c.relnamespace = ? AND c.relname = spec.tbl AND c.relkind = 'r'
              AND a.attname = spec.col
              AND NOT a.attisdropped AND a.attnotnull AND a.attidentity = '' AND a.attgenerated = ''
              AND pg_catalog.pg_get_expr(d.adbin, d.adrelid) = '$idDefault'
        )
        """.trimIndent(),
    ).use { stmt ->
        stmt.setLong(1, namespaceOid)
        stmt.executeQuery().use { rows ->
            check(rows.next())
            rows.getInt(1)
        }
    }
    val uniqueCount = connection.prepareStatement(
        """
        SELECT count(*)
        FROM (VALUES
            ('username'::text, 'users_username_key'::text),
            ('email'::text, 'users_email_key'::text)
        ) AS spec(col, con)
        WHERE EXISTS (
            SELECT FROM pg_catalog.pg_class c
            JOIN pg_catalog.pg_attribute a ON a.attrelid = c.oid
            JOIN pg_catalog.pg_collation coll ON coll.oid = a.attcollation
            JOIN pg_catalog.pg_constraint k ON k.conrelid = a.attrelid AND k.contype = 'u'
            JOIN pg_catalog.pg_index x ON x.indexrelid = k.conindid AND x.indrelid = a.attrelid
            JOIN pg_catalog.pg_class i ON i.oid = x.indexrelid
            JOIN pg_catalog.pg_am am ON am.oid = i.relam
            WHERE c.relnamespace = ? AND c.relname = 'users' AND c.relkind = 'r'
              AND a.attname = spec.col
              AND NOT a.attisdropped AND a.atttypid = 'pg_catalog.text'::pg_catalog.regtype
              AND coll.collnamespace = 'pg_catalog'::regnamespace AND coll.collname = 'C'
              AND a.attnotnull = (spec.col = 'username')
              AND a.attidentity = '' AND a.attgenerated = '' AND NOT a.atthasdef
              AND k.conname = spec.con AND i.relname = spec.con
              AND k.convalidated AND NOT k.condeferrable
              AND k.conkey = ARRAY[a.attnum]
              AND x.indisunique AND x.indisvalid AND x.indisready AND x.indislive
              AND NOT x.indisprimary AND NOT x.indisexclusion AND NOT x.indnullsnotdistinct
              AND am.amname = 'btree' AND x.indexprs IS NULL AND x.indpred IS NULL
              AND x.indnkeyatts = 1 AND x.indnatts = 1
              AND pg_catalog.array_length(x.indkey::int2[], 1) = 1
              AND pg_catalog.array_length(x.indoption::int2[], 1) = 1
              AND pg_catalog.array_length(x.indcollation::oid[], 1) = 1
              AND pg_catalog.array_length(x.indclass::oid[], 1) = 1
              AND (
                  SELECT pg_catalog.array_agg(u.attnum ORDER BY u.ord)
                  FROM pg_catalog.unnest(x.indkey::int2[]) WITH ORDINALITY AS u(attnum, ord)
              ) = ARRAY[a.attnum]
              AND (
                  SELECT pg_catalog.array_agg(u.opt ORDER BY u.ord)
                  FROM pg_catalog.unnest(x.indoption::int2[]) WITH ORDINALITY AS u(opt, ord)
              ) = ARRAY[0::int2]
              AND (
                  SELECT pg_catalog.array_agg(u.coll ORDER BY u.ord)
                  FROM pg_catalog.unnest(x.indcollation::oid[]) WITH ORDINALITY AS u(coll, ord)
              ) = ARRAY[coll.oid]
              AND EXISTS (
                  SELECT FROM pg_catalog.unnest(x.indclass::oid[]) AS u(opc)
                  JOIN pg_catalog.pg_opclass op ON op.oid = u.opc
                  WHERE op.opcnamespace = 'pg_catalog'::regnamespace
                    AND op.opcmethod = am.oid
                    AND op.opcintype = a.atttypid
                    AND op.opcname = 'text_ops'
                    AND op.opcdefault
              )
        )
        """.trimIndent(),
    ).use { stmt ->
        stmt.setLong(1, namespaceOid)
        stmt.executeQuery().use { rows ->
            check(rows.next())
            rows.getInt(1)
        }
    }
    val checkCount = connection.prepareStatement(
        """
        SELECT count(*)
        FROM (VALUES
            ('tenants', 'tenants_tenant_id_uuid_check',
                'CHECK (((tenant_id COLLATE "C") ~ ''^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$''::text))'),
            ('users', 'users_user_id_uuid_check',
                'CHECK (((user_id COLLATE "C") ~ ''^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$''::text))'),
            ('users', 'users_username_check',
                'CHECK (((username ~ ''^[a-z0-9][a-z0-9._-]{0,63}$''::text) AND (username !~ ''^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$''::text)))'),
            ('users', 'users_email_check',
                'CHECK (((email IS NULL) OR ((char_length(email) <= 254) AND (char_length(split_part(email, ''@''::text, 1)) <= 64) AND (email ~ ''^[a-z0-9_+%-]+(\.[a-z0-9_+%-]+)*@[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?(\.[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?)+$''::text))))'),
            ('users', 'users_display_name_check',
                'CHECK (((display_name <> ''''::text) AND (btrim(display_name, '''
                || U&'\0009\000A\000B\000C\000D\001C\001D\001E\001F\0020\00A0\1680\2000\2001\2002\2003\2004\2005\2006\2007\2008\2009\200A\2028\2029\202F\205F\3000'
                || '''::text) = display_name) AND ((display_name COLLATE "C") !~ ''[\u0001-\u001f\u007f-\u009f]''::text)))')
        ) AS spec(tbl, con, def)
        WHERE EXISTS (
            SELECT FROM pg_catalog.pg_constraint k
            JOIN pg_catalog.pg_class c ON c.oid = k.conrelid
            WHERE c.relnamespace = ? AND c.relname = spec.tbl AND c.relkind = 'r'
              AND k.conname = spec.con AND k.contype = 'c'
              AND k.convalidated AND NOT k.condeferrable
              AND pg_catalog.pg_get_constraintdef(k.oid) = spec.def
        )
        """.trimIndent(),
    ).use { stmt ->
        stmt.setLong(1, namespaceOid)
        stmt.executeQuery().use { rows ->
            check(rows.next())
            rows.getInt(1)
        }
    }
    val triggerCount = connection.prepareStatement(
        """
        SELECT count(*)
        FROM (VALUES
            ('tenants', 'tenants_fixed_identity', ARRAY['tenant_id']::text[]),
            ('users', 'users_fixed_identity', ARRAY['tenant_id', 'user_id']::text[])
        ) AS spec(tbl, trg, cols)
        WHERE EXISTS (
            SELECT FROM pg_catalog.pg_trigger t
            JOIN pg_catalog.pg_class c ON c.oid = t.tgrelid
            JOIN pg_catalog.pg_proc p ON p.oid = t.tgfoid
            WHERE c.relnamespace = ? AND c.relname = spec.tbl AND c.relkind = 'r'
              AND t.tgname = spec.trg
              AND NOT t.tgisinternal AND t.tgconstraint = 0
              AND t.tgenabled IN ('O', 'A') AND t.tgtype = 19 AND t.tgqual IS NOT NULL
              AND (
                  SELECT pg_catalog.array_agg(a.attname::text ORDER BY a.attname COLLATE "C")
                  FROM pg_catalog.unnest(t.tgattr::int2[]) AS u(attnum)
                  JOIN pg_catalog.pg_attribute a ON a.attrelid = t.tgrelid AND a.attnum = u.attnum AND NOT a.attisdropped
              ) = spec.cols
              AND p.pronamespace = ? AND p.proname = 'reject_identity_change'
              AND p.prorettype = 'pg_catalog.trigger'::pg_catalog.regtype
              AND p.pronargs = 0
        )
        """.trimIndent(),
    ).use { stmt ->
        stmt.setLong(1, namespaceOid)
        stmt.setLong(2, namespaceOid)
        stmt.executeQuery().use { rows ->
            check(rows.next())
            rows.getInt(1)
        }
    }
    connection.prepareStatement("SELECT pg_catalog.set_config('search_path', ?, true)").use { stmt ->
        stmt.setString(1, prevSearchPath)
        stmt.execute()
    }
    check(defaultsCount == 2) {
        "PostgreSQL schema '$schema' is not current. Missing or invalid v30 UUID DEFAULT gen_random_uuid()::text on tenants.tenant_id or users.user_id."
    }
    check(uniqueCount == 2) {
        "PostgreSQL schema '$schema' is not current. Missing or invalid v30 UNIQUE constraint " +
            "(users_username_key/users_email_key) or COLLATE \"C\" layout on users.username or users.email."
    }
    check(checkCount == 5) {
        "PostgreSQL schema '$schema' is not current. Missing or invalid v30 identity/login/display_name CHECK constraints."
    }
    check(triggerCount == 2) {
        "PostgreSQL schema '$schema' is not current. Missing or invalid enabled fixed-identity triggers on tenants or users."
    }
}

private fun requireStrictV32EmailVerificationSchema(connection: Connection, catalog: PostgresSchemaCatalog) {
    val usersOid = checkNotNull(catalog.relationOid("users"))
    val invitesOid = checkNotNull(catalog.relationOid("tenant_invitations"))
    val challengesOid = checkNotNull(catalog.relationOid("email_challenges"))
    val limitsOid = checkNotNull(catalog.relationOid("email_send_limits"))
    val allTablePrivs = readOnlyTablePrivileges(connection)
    val prevSearchPath = connection.createStatement().use { stmt ->
        stmt.executeQuery("SELECT pg_catalog.current_setting('search_path')").use { rs ->
            check(rs.next()) { "Unable to read current search_path." }
            rs.getString(1)
        }
    }
    connection.createStatement().use { stmt ->
        stmt.execute("SELECT pg_catalog.set_config('search_path', 'pg_catalog, pg_temp', true)")
    }
    try {
        val tablesOrdinary = connection.prepareStatement(
            """
            SELECT count(*) FROM pg_catalog.pg_class c
            WHERE c.oid IN (?, ?)
              AND c.relnamespace = ?
              AND c.relkind = 'r' AND c.relpersistence = 'p' AND NOT c.relrowsecurity
              AND NOT EXISTS (SELECT FROM pg_catalog.pg_inherits i WHERE i.inhrelid = c.oid OR i.inhparent = c.oid)
            """.trimIndent(),
        ).use { stmt ->
            stmt.setLong(1, challengesOid)
            stmt.setLong(2, limitsOid)
            stmt.setLong(3, catalog.namespaceOid)
            stmt.executeQuery().use { rs -> rs.next(); rs.getInt(1) }
        }
        check(tablesOrdinary == 2) {
            "PostgreSQL schema '${catalog.schema}' is not current. email_challenges and email_send_limits must be ordinary non-RLS tables."
        }

        val badAttrs = connection.prepareStatement(
            """
            SELECT EXISTS (
                SELECT FROM pg_catalog.pg_attribute a
                WHERE (
                    (a.attrelid = ? AND a.attname = 'email_verified_at')
                    OR a.attrelid IN (?, ?)
                )
                  AND a.attnum > 0 AND NOT a.attisdropped
                  AND (a.atthasdef OR a.attidentity <> '' OR a.attgenerated <> '' OR a.attinhcount <> 0)
            ) OR EXISTS (
                SELECT FROM pg_catalog.pg_attribute a
                LEFT JOIN pg_catalog.pg_collation coll ON coll.oid = a.attcollation
                WHERE a.attrelid = ? AND a.attname IN ('invite_id', 'user_id') AND NOT a.attisdropped
                  AND (
                      a.atttypid <> 'pg_catalog.text'::pg_catalog.regtype
                      OR coll.oid IS NULL
                      OR coll.collnamespace IS DISTINCT FROM 'pg_catalog'::regnamespace
                      OR coll.collname IS DISTINCT FROM 'default'
                  )
            )
            """.trimIndent(),
        ).use { stmt ->
            stmt.setLong(1, usersOid)
            stmt.setLong(2, challengesOid)
            stmt.setLong(3, limitsOid)
            stmt.setLong(4, challengesOid)
            stmt.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
        }
        check(!badAttrs) {
            "PostgreSQL schema '${catalog.schema}' is not current. Invalid default, generation, inheritance or collation on v32 email objects."
        }

        val usersCheckOk = connection.prepareStatement(
            """
            SELECT EXISTS (
                SELECT FROM pg_catalog.pg_constraint k
                WHERE k.conrelid = ? AND k.conname = 'users_email_verified_at_check'
                  AND k.contype = 'c' AND k.convalidated AND NOT k.condeferrable AND NOT k.condeferred
                  AND pg_catalog.pg_get_constraintdef(k.oid) = 'CHECK (((email_verified_at IS NULL) OR (email IS NOT NULL)))'
            )
            """.trimIndent(),
        ).use { stmt ->
            stmt.setLong(1, usersOid)
            stmt.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
        }
        check(usersCheckOk) {
            "PostgreSQL schema '${catalog.schema}' is not current. Missing or invalid users_email_verified_at_check constraint."
        }

        val challengesShapeOk = connection.prepareStatement(
            """
            SELECT
                (SELECT count(*) FROM pg_catalog.pg_constraint k WHERE k.conrelid = ? AND k.contype = 'c') = 5
                AND (SELECT count(*) FROM pg_catalog.pg_constraint k WHERE k.conrelid = ? AND k.contype = 'p') = 0
                AND (SELECT count(*) FROM pg_catalog.pg_constraint k WHERE k.conrelid = ? AND k.contype = 'u') = 2
                AND (SELECT count(*) FROM pg_catalog.pg_constraint k WHERE k.conrelid = ? AND k.contype = 'f') = 2
                AND (
                    SELECT count(*) FROM (VALUES
                        ('email_challenges_subject_check', 'CHECK (((invite_id IS NOT NULL) <> (user_id IS NOT NULL)))'),
                        ('email_challenges_target_digest_check', 'CHECK ((octet_length(target_digest) = 32))'),
                        ('email_challenges_generation_salt_check', 'CHECK ((octet_length(generation_salt) = 16))'),
                        ('email_challenges_code_mac_check', 'CHECK ((octet_length(code_mac) = 32))'),
                        ('email_challenges_attempts_left_check', 'CHECK (((attempts_left >= 1) AND (attempts_left <= 5)))')
                    ) AS spec(con, def)
                    WHERE EXISTS (
                        SELECT FROM pg_catalog.pg_constraint k
                        WHERE k.conrelid = ? AND k.conname = spec.con
                          AND k.contype = 'c' AND k.convalidated AND NOT k.condeferrable AND NOT k.condeferred
                          AND pg_catalog.pg_get_constraintdef(k.oid) = spec.def
                    )
                ) = 5
                AND (
                    SELECT count(*) FROM (VALUES
                        ('invite_id'::text, 'email_challenges_invite_id_key'::text),
                        ('user_id'::text, 'email_challenges_user_id_key'::text)
                    ) AS spec(col, con)
                    WHERE EXISTS (
                        SELECT FROM pg_catalog.pg_attribute a
                        JOIN pg_catalog.pg_constraint k ON k.conrelid = a.attrelid AND k.contype = 'u'
                        JOIN pg_catalog.pg_index x ON x.indexrelid = k.conindid AND x.indrelid = a.attrelid
                        JOIN pg_catalog.pg_class i ON i.oid = x.indexrelid
                        JOIN pg_catalog.pg_am am ON am.oid = i.relam
                        WHERE a.attrelid = ? AND a.attname = spec.col AND NOT a.attisdropped
                          AND k.conname = spec.con AND i.relname = spec.con
                          AND k.convalidated AND NOT k.condeferrable AND NOT k.condeferred
                          AND k.conkey = ARRAY[a.attnum]
                          AND x.indisunique AND x.indisvalid AND x.indisready AND x.indislive
                          AND NOT x.indisprimary AND NOT x.indisexclusion AND NOT x.indnullsnotdistinct
                          AND am.amname = 'btree' AND x.indexprs IS NULL AND x.indpred IS NULL
                          AND x.indnkeyatts = 1 AND x.indnatts = 1
                          AND (SELECT pg_catalog.array_agg(u.opt ORDER BY u.ord) FROM pg_catalog.unnest(x.indoption::int2[]) WITH ORDINALITY AS u(opt, ord)) = ARRAY[0::int2]
                          AND (SELECT pg_catalog.array_agg(u.coll ORDER BY u.ord) FROM pg_catalog.unnest(x.indcollation::oid[]) WITH ORDINALITY AS u(coll, ord)) = ARRAY[a.attcollation]
                          AND EXISTS (
                              SELECT FROM pg_catalog.unnest(x.indclass::oid[]) AS u(opc)
                              JOIN pg_catalog.pg_opclass op ON op.oid = u.opc
                              WHERE op.opcnamespace = 'pg_catalog'::regnamespace
                                AND op.opcmethod = am.oid AND op.opcintype = a.atttypid
                                AND op.opcname = 'text_ops' AND op.opcdefault
                          )
                    )
                ) = 2
                AND (
                    SELECT count(*) FROM (VALUES
                        ('email_challenges_invite_id_fkey', 'invite_id', ?::oid, 'invite_id'),
                        ('email_challenges_user_id_fkey', 'user_id', ?::oid, 'user_id')
                    ) AS spec(con, src_col, tgt_oid, tgt_col)
                    WHERE EXISTS (
                        SELECT FROM pg_catalog.pg_constraint k
                        JOIN pg_catalog.pg_attribute sa ON sa.attrelid = ? AND sa.attname = spec.src_col AND NOT sa.attisdropped
                        JOIN pg_catalog.pg_attribute ta ON ta.attrelid = spec.tgt_oid AND ta.attname = spec.tgt_col AND NOT ta.attisdropped
                        WHERE k.conrelid = ? AND k.confrelid = spec.tgt_oid
                          AND k.conname = spec.con AND k.contype = 'f'
                          AND k.convalidated AND NOT k.condeferrable AND NOT k.condeferred
                          AND k.confdeltype = 'c'
                          AND k.conkey = ARRAY[sa.attnum]
                          AND k.confkey = ARRAY[ta.attnum]
                          AND sa.atttypid = ta.atttypid AND sa.attcollation = ta.attcollation
                    )
                ) = 2
            """.trimIndent(),
        ).use { stmt ->
            var i = 1
            stmt.setLong(i++, challengesOid)
            stmt.setLong(i++, challengesOid)
            stmt.setLong(i++, challengesOid)
            stmt.setLong(i++, challengesOid)
            stmt.setLong(i++, challengesOid)
            stmt.setLong(i++, challengesOid)
            stmt.setLong(i++, invitesOid)
            stmt.setLong(i++, usersOid)
            stmt.setLong(i++, challengesOid)
            stmt.setLong(i, challengesOid)
            stmt.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
        }
        check(challengesShapeOk) {
            "PostgreSQL schema '${catalog.schema}' is not current. Missing or invalid v32 email_challenges constraints or cascading FKs."
        }

        val limitsShapeOk = connection.prepareStatement(
            """
            SELECT
                (SELECT count(*) FROM pg_catalog.pg_constraint k WHERE k.conrelid = ? AND k.contype = 'c') = 3
                AND (SELECT count(*) FROM pg_catalog.pg_constraint k WHERE k.conrelid = ? AND k.contype = 'f') = 0
                AND (SELECT count(*) FROM pg_catalog.pg_constraint k WHERE k.conrelid = ? AND k.contype = 'p') = 1
                AND (
                    SELECT count(*) FROM (VALUES
                        ('email_send_limits_dimension_check', 'CHECK ((dimension = ANY (ARRAY[''email''::text, ''invite''::text, ''user''::text])))'),
                        ('email_send_limits_key_digest_check', 'CHECK ((octet_length(key_digest) = 32))'),
                        ('email_send_limits_send_count_check', 'CHECK (((send_count >= 1) AND (send_count <= 5)))')
                    ) AS spec(con, def)
                    WHERE EXISTS (
                        SELECT FROM pg_catalog.pg_constraint k
                        WHERE k.conrelid = ? AND k.conname = spec.con
                          AND k.contype = 'c' AND k.convalidated AND NOT k.condeferrable AND NOT k.condeferred
                          AND pg_catalog.pg_get_constraintdef(k.oid) = spec.def
                    )
                ) = 3
                AND EXISTS (
                    SELECT FROM pg_catalog.pg_constraint k
                    JOIN pg_catalog.pg_index x ON x.indexrelid = k.conindid AND x.indrelid = ?
                    JOIN pg_catalog.pg_class i ON i.oid = x.indexrelid
                    JOIN pg_catalog.pg_am am ON am.oid = i.relam
                    WHERE k.conrelid = ? AND k.conname = 'email_send_limits_pkey'
                      AND k.contype = 'p' AND k.convalidated AND NOT k.condeferrable AND NOT k.condeferred
                      AND i.relname = 'email_send_limits_pkey'
                      AND x.indisprimary AND x.indisunique AND x.indisvalid AND x.indisready AND x.indislive
                      AND am.amname = 'btree' AND x.indexprs IS NULL AND x.indpred IS NULL
                      AND x.indnkeyatts = 2 AND x.indnatts = 2
                      AND (
                          SELECT pg_catalog.array_agg(a.attname::text ORDER BY u.ord)
                          FROM pg_catalog.unnest(x.indkey::int2[]) WITH ORDINALITY AS u(attnum, ord)
                          JOIN pg_catalog.pg_attribute a ON a.attrelid = ? AND a.attnum = u.attnum AND NOT a.attisdropped
                      ) = ARRAY['dimension', 'key_digest']::text[]
                      AND (SELECT pg_catalog.array_agg(u.opt ORDER BY u.ord) FROM pg_catalog.unnest(x.indoption::int2[]) WITH ORDINALITY AS u(opt, ord)) = ARRAY[0::int2, 0::int2]
                      AND NOT EXISTS (
                          SELECT FROM pg_catalog.unnest(x.indkey::int2[]) WITH ORDINALITY AS u(attnum, ord)
                          LEFT JOIN pg_catalog.unnest(x.indcollation::oid[]) WITH ORDINALITY AS c(coll, ord) ON c.ord = u.ord
                          LEFT JOIN pg_catalog.unnest(x.indclass::oid[]) WITH ORDINALITY AS o(opc, ord) ON o.ord = u.ord
                          LEFT JOIN pg_catalog.pg_attribute a ON a.attrelid = ? AND a.attnum = u.attnum AND NOT a.attisdropped
                          LEFT JOIN pg_catalog.pg_opclass op ON op.oid = o.opc
                          WHERE a.attnum IS NULL OR c.coll IS NULL OR a.attcollation IS DISTINCT FROM c.coll
                             OR op.oid IS NULL OR op.opcnamespace IS DISTINCT FROM 'pg_catalog'::regnamespace
                             OR op.opcmethod IS DISTINCT FROM am.oid OR op.opcintype IS DISTINCT FROM a.atttypid
                             OR NOT op.opcdefault
                      )
                )
            """.trimIndent(),
        ).use { stmt ->
            var i = 1
            repeat(8) { stmt.setLong(i++, limitsOid) }
            stmt.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
        }
        check(limitsShapeOk) {
            "PostgreSQL schema '${catalog.schema}' is not current. Missing or invalid v32 email_send_limits PK/CHECK/no-FK constraints."
        }

        val indexesOk = connection.prepareStatement(
            """
            SELECT count(*)
            FROM (VALUES
                (?::oid, 'idx_email_challenges_expires_at', ARRAY['expires_at']::text[]),
                (?::oid, 'idx_email_send_limits_window_start', ARRAY['window_start', 'last_sent_at']::text[])
            ) AS spec(rel_oid, idx_name, cols)
            WHERE EXISTS (
                SELECT FROM pg_catalog.pg_index x
                JOIN pg_catalog.pg_class i ON i.oid = x.indexrelid
                JOIN pg_catalog.pg_am am ON am.oid = i.relam
                WHERE x.indrelid = spec.rel_oid AND i.relnamespace = ? AND i.relname = spec.idx_name
                  AND i.relkind = 'i'
                  AND x.indisvalid AND x.indisready AND x.indislive
                  AND NOT x.indisprimary AND NOT x.indisunique AND NOT x.indisexclusion
                  AND NOT x.indnullsnotdistinct
                  AND am.amname = 'btree' AND x.indexprs IS NULL AND x.indpred IS NULL
                  AND x.indnkeyatts = pg_catalog.cardinality(spec.cols)
                  AND x.indnatts = pg_catalog.cardinality(spec.cols)
                  AND (
                      SELECT pg_catalog.array_agg(a.attname::text ORDER BY u.ord)
                      FROM pg_catalog.unnest(x.indkey::int2[]) WITH ORDINALITY AS u(attnum, ord)
                      JOIN pg_catalog.pg_attribute a ON a.attrelid = x.indrelid AND a.attnum = u.attnum AND NOT a.attisdropped
                  ) = spec.cols
                  AND (
                      SELECT pg_catalog.array_agg(u.opt ORDER BY u.ord)
                      FROM pg_catalog.unnest(x.indoption::int2[]) WITH ORDINALITY AS u(opt, ord)
                  ) = pg_catalog.array_fill(0::int2, ARRAY[pg_catalog.cardinality(spec.cols)])
                  AND NOT EXISTS (
                      SELECT FROM pg_catalog.unnest(x.indkey::int2[]) WITH ORDINALITY AS u(attnum, ord)
                      LEFT JOIN pg_catalog.unnest(x.indcollation::oid[]) WITH ORDINALITY AS c(coll, ord) ON c.ord = u.ord
                      LEFT JOIN pg_catalog.unnest(x.indclass::oid[]) WITH ORDINALITY AS o(opc, ord) ON o.ord = u.ord
                      LEFT JOIN pg_catalog.pg_attribute a ON a.attrelid = x.indrelid AND a.attnum = u.attnum AND NOT a.attisdropped
                      LEFT JOIN pg_catalog.pg_opclass op ON op.oid = o.opc
                      WHERE a.attnum IS NULL OR c.coll IS NULL OR a.attcollation IS DISTINCT FROM c.coll
                         OR op.oid IS NULL OR op.opcnamespace IS DISTINCT FROM 'pg_catalog'::regnamespace
                         OR op.opcmethod IS DISTINCT FROM am.oid OR op.opcintype IS DISTINCT FROM a.atttypid
                         OR NOT op.opcdefault
                  )
            )
            """.trimIndent(),
        ).use { stmt ->
            stmt.setLong(1, challengesOid)
            stmt.setLong(2, limitsOid)
            stmt.setLong(3, catalog.namespaceOid)
            stmt.executeQuery().use { rs -> rs.next(); rs.getInt(1) }
        }
        check(indexesOk == 2) {
            "PostgreSQL schema '${catalog.schema}' is not current. Missing or invalid v32 email cleanup indexes."
        }
    } finally {
        connection.prepareStatement("SELECT pg_catalog.set_config('search_path', ?, true)").use { stmt ->
            stmt.setString(1, prevSearchPath)
            stmt.execute()
        }
    }

    val exposedPrivs = connection.prepareStatement(
        """
        SELECT EXISTS (
            SELECT FROM pg_catalog.unnest(ARRAY[?::oid, ?::oid, ?::oid]) AS t(rel_oid)
            WHERE pg_catalog.has_table_privilege('public', t.rel_oid, ?)
               OR pg_catalog.has_any_column_privilege('public', t.rel_oid, 'SELECT,INSERT,UPDATE,REFERENCES')
               OR (
                   pg_catalog.to_regrole('kodex_sql_ro') IS NOT NULL
                   AND (
                       pg_catalog.has_table_privilege('kodex_sql_ro', t.rel_oid, ?)
                       OR pg_catalog.has_any_column_privilege('kodex_sql_ro', t.rel_oid, 'SELECT,INSERT,UPDATE,REFERENCES')
                   )
               )
        )
        """.trimIndent(),
    ).use { stmt ->
        stmt.setLong(1, usersOid)
        stmt.setLong(2, challengesOid)
        stmt.setLong(3, limitsOid)
        stmt.setString(4, allTablePrivs)
        stmt.setString(5, allTablePrivs)
        stmt.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
    }
    check(!exposedPrivs) {
        "PostgreSQL schema '${catalog.schema}' failed v32 private isolation check on users, email_challenges or email_send_limits."
    }
}

private fun requireStrictV33Schema(connection: Connection, catalog: PostgresSchemaCatalog) {
    val providersOid = checkNotNull(catalog.relationOid("cloud_providers"))
    val agentsOid = checkNotNull(catalog.relationOid("agents"))
    val receiptsOid = checkNotNull(catalog.relationOid("agent_compact_receipts"))
    val allTablePrivs = readOnlyTablePrivileges(connection)
    val prevSearchPath = connection.createStatement().use { stmt ->
        stmt.executeQuery("SELECT pg_catalog.current_setting('search_path')").use { rs ->
            check(rs.next()) { "Unable to read current search_path." }
            rs.getString(1)
        }
    }
    connection.createStatement().use { stmt ->
        stmt.execute("SELECT pg_catalog.set_config('search_path', 'pg_catalog, pg_temp', true)")
    }
    try {
        val providerBindingOk = connection.prepareStatement(
            """
            SELECT EXISTS (
                SELECT FROM pg_catalog.pg_attribute a
                JOIN pg_catalog.pg_attrdef d ON d.adrelid = a.attrelid AND d.adnum = a.attnum
                LEFT JOIN pg_catalog.pg_collation coll ON coll.oid = a.attcollation
                WHERE a.attrelid = ? AND a.attname = 'binding_generation'
                  AND NOT a.attisdropped AND a.attnotnull
                  AND a.attidentity = '' AND a.attgenerated = '' AND a.attinhcount = 0
                  AND a.atttypid = 'pg_catalog.text'::pg_catalog.regtype
                  AND coll.oid IS NOT NULL
                  AND coll.collnamespace = 'pg_catalog'::regnamespace
                  AND coll.collname = 'default'
                  AND pg_catalog.pg_get_expr(d.adbin, d.adrelid) = '(gen_random_uuid())::text'
            ) AND EXISTS (
                SELECT FROM pg_catalog.pg_constraint k
                WHERE k.conrelid = ? AND k.conname = 'chk_cloud_providers_binding_generation'
                  AND k.contype = 'c' AND k.convalidated AND NOT k.condeferrable AND NOT k.condeferred
                  AND pg_catalog.pg_get_constraintdef(k.oid) =
                      'CHECK (((binding_generation <> ''''::text) AND (binding_generation !~ ''[[:space:]]''::text)))'
            )
            """.trimIndent(),
        ).use { stmt ->
            stmt.setLong(1, providersOid)
            stmt.setLong(2, providersOid)
            stmt.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
        }
        check(providerBindingOk) {
            "PostgreSQL schema '${catalog.schema}' is not current. Missing or invalid v33 cloud_providers.binding_generation default or CHECK constraint."
        }

        val receiptOrdinary = connection.prepareStatement(
            """
            SELECT EXISTS (
                SELECT FROM pg_catalog.pg_class c
                WHERE c.oid = ? AND c.relnamespace = ?
                  AND c.relkind = 'r' AND c.relpersistence = 'p' AND NOT c.relrowsecurity
                  AND NOT EXISTS (SELECT FROM pg_catalog.pg_inherits i WHERE i.inhrelid = c.oid OR i.inhparent = c.oid)
            )
            """.trimIndent(),
        ).use { stmt ->
            stmt.setLong(1, receiptsOid)
            stmt.setLong(2, catalog.namespaceOid)
            stmt.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
        }
        check(receiptOrdinary) {
            "PostgreSQL schema '${catalog.schema}' is not current. agent_compact_receipts must be an ordinary non-RLS table."
        }

        val badReceiptAttrs = connection.prepareStatement(
            """
            SELECT EXISTS (
                SELECT FROM pg_catalog.pg_attribute a
                WHERE a.attrelid = ? AND a.attnum > 0 AND NOT a.attisdropped
                  AND (
                      a.attidentity <> '' OR a.attgenerated <> '' OR a.attinhcount <> 0
                      OR (a.attname <> 'created_at' AND a.atthasdef)
                  )
            ) OR NOT EXISTS (
                SELECT FROM pg_catalog.pg_attribute a
                JOIN pg_catalog.pg_attrdef d ON d.adrelid = a.attrelid AND d.adnum = a.attnum
                WHERE a.attrelid = ? AND a.attname = 'created_at' AND NOT a.attisdropped
                  AND pg_catalog.pg_get_expr(d.adbin, d.adrelid) = 'now()'
            ) OR EXISTS (
                SELECT FROM pg_catalog.pg_attribute a
                LEFT JOIN pg_catalog.pg_collation coll ON coll.oid = a.attcollation
                WHERE a.attrelid = ? AND a.attname IN ('command_id', 'resume_intent', 'outcome_kind', 'unchanged_reason', 'execution_followup')
                  AND NOT a.attisdropped
                  AND (
                      a.atttypid <> 'pg_catalog.text'::pg_catalog.regtype
                      OR coll.oid IS NULL
                      OR coll.collnamespace IS DISTINCT FROM 'pg_catalog'::regnamespace
                      OR coll.collname IS DISTINCT FROM 'default'
                  )
            )
            """.trimIndent(),
        ).use { stmt ->
            stmt.setLong(1, receiptsOid)
            stmt.setLong(2, receiptsOid)
            stmt.setLong(3, receiptsOid)
            stmt.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
        }
        check(!badReceiptAttrs) {
            "PostgreSQL schema '${catalog.schema}' is not current. Invalid default, generation, inheritance or collation on v33 agent_compact_receipts."
        }

        val receiptShapeOk = connection.prepareStatement(
            """
            SELECT
                (SELECT count(*) FROM pg_catalog.pg_constraint k WHERE k.conrelid = ? AND k.contype = 'c') = 7
                AND (SELECT count(*) FROM pg_catalog.pg_constraint k WHERE k.conrelid = ? AND k.contype = 'p') = 1
                AND (SELECT count(*) FROM pg_catalog.pg_constraint k WHERE k.conrelid = ? AND k.contype = 'u') = 0
                AND (SELECT count(*) FROM pg_catalog.pg_constraint k WHERE k.conrelid = ? AND k.contype = 'f') = 1
                AND (
                    SELECT count(*) FROM (VALUES
                        ('agent_compact_receipts_command_id_check',
                            'CHECK ((command_id ~ ''[^[:space:]]''::text))'),
                        ('agent_compact_receipts_target_revert_clock_check',
                            'CHECK (((target_revert_clock IS NULL) OR (target_revert_clock >= 0)))'),
                        ('agent_compact_receipts_executed_revert_clock_check',
                            'CHECK ((executed_revert_clock >= 0))'),
                        ('agent_compact_receipts_resume_intent_check',
                            'CHECK ((resume_intent = ANY (ARRAY[''preserve''::text, ''resume''::text, ''park''::text])))'),
                        ('agent_compact_receipts_outcome_kind_check',
                            'CHECK ((outcome_kind = ANY (ARRAY[''compacted''::text, ''unchanged''::text])))'),
                        ('agent_compact_receipts_outcome_shape_check',
                            'CHECK ((((outcome_kind = ''compacted''::text) AND (checkpoint_index IS NOT NULL) AND (checkpoint_index > 0) AND (unchanged_reason IS NULL)) OR ((outcome_kind = ''unchanged''::text) AND (checkpoint_index IS NULL) AND (unchanged_reason IS NOT NULL) AND (unchanged_reason ~ ''[^[:space:]]''::text))))'),
                        ('agent_compact_receipts_followup_check',
                            'CHECK ((execution_followup = ANY (ARRAY[''continued''::text, ''parked''::text, ''blocked''::text])))')
                    ) AS spec(con, def)
                    WHERE EXISTS (
                        SELECT FROM pg_catalog.pg_constraint k
                        WHERE k.conrelid = ? AND k.conname = spec.con
                          AND k.contype = 'c' AND k.convalidated AND NOT k.condeferrable AND NOT k.condeferred
                          AND pg_catalog.pg_get_constraintdef(k.oid) = spec.def
                    )
                ) = 7
                AND EXISTS (
                    SELECT FROM pg_catalog.pg_constraint k
                    JOIN pg_catalog.pg_index x ON x.indexrelid = k.conindid AND x.indrelid = ?
                    JOIN pg_catalog.pg_class i ON i.oid = x.indexrelid
                    JOIN pg_catalog.pg_am am ON am.oid = i.relam
                    WHERE k.conrelid = ? AND k.conname = 'agent_compact_receipts_pkey'
                      AND k.contype = 'p' AND k.convalidated AND NOT k.condeferrable AND NOT k.condeferred
                      AND i.relname = 'agent_compact_receipts_pkey'
                      AND x.indisprimary AND x.indisunique AND x.indisvalid AND x.indisready AND x.indislive
                      AND am.amname = 'btree' AND x.indexprs IS NULL AND x.indpred IS NULL
                      AND x.indnkeyatts = 2 AND x.indnatts = 2
                      AND (
                          SELECT pg_catalog.array_agg(a.attname::text ORDER BY u.ord)
                          FROM pg_catalog.unnest(x.indkey::int2[]) WITH ORDINALITY AS u(attnum, ord)
                          JOIN pg_catalog.pg_attribute a ON a.attrelid = ? AND a.attnum = u.attnum AND NOT a.attisdropped
                      ) = ARRAY['agent_id', 'command_id']::text[]
                      AND (SELECT pg_catalog.array_agg(u.opt ORDER BY u.ord) FROM pg_catalog.unnest(x.indoption::int2[]) WITH ORDINALITY AS u(opt, ord)) = ARRAY[0::int2, 0::int2]
                      AND NOT EXISTS (
                          SELECT FROM pg_catalog.unnest(x.indkey::int2[]) WITH ORDINALITY AS u(attnum, ord)
                          LEFT JOIN pg_catalog.unnest(x.indcollation::oid[]) WITH ORDINALITY AS c(coll, ord) ON c.ord = u.ord
                          LEFT JOIN pg_catalog.unnest(x.indclass::oid[]) WITH ORDINALITY AS o(opc, ord) ON o.ord = u.ord
                          LEFT JOIN pg_catalog.pg_attribute a ON a.attrelid = ? AND a.attnum = u.attnum AND NOT a.attisdropped
                          LEFT JOIN pg_catalog.pg_opclass op ON op.oid = o.opc
                          WHERE a.attnum IS NULL OR c.coll IS NULL OR a.attcollation IS DISTINCT FROM c.coll
                             OR op.oid IS NULL OR op.opcnamespace IS DISTINCT FROM 'pg_catalog'::regnamespace
                             OR op.opcmethod IS DISTINCT FROM am.oid OR op.opcintype IS DISTINCT FROM a.atttypid
                             OR NOT op.opcdefault
                      )
                )
                AND EXISTS (
                    SELECT FROM pg_catalog.pg_constraint k
                    JOIN pg_catalog.pg_attribute sa ON sa.attrelid = ? AND sa.attname = 'agent_id' AND NOT sa.attisdropped
                    JOIN pg_catalog.pg_attribute ta ON ta.attrelid = ? AND ta.attname = 'agent_id' AND NOT ta.attisdropped
                    WHERE k.conrelid = ? AND k.confrelid = ?
                      AND k.conname = 'agent_compact_receipts_agent_id_fkey'
                      AND k.contype = 'f' AND k.convalidated AND NOT k.condeferrable AND NOT k.condeferred
                      AND k.confdeltype = 'c'
                      AND k.conkey = ARRAY[sa.attnum] AND k.confkey = ARRAY[ta.attnum]
                      AND sa.atttypid = ta.atttypid
                )
            """.trimIndent(),
        ).use { stmt ->
            var i = 1
            repeat(9) { stmt.setLong(i++, receiptsOid) }
            stmt.setLong(i++, receiptsOid)
            stmt.setLong(i++, agentsOid)
            stmt.setLong(i++, receiptsOid)
            stmt.setLong(i, agentsOid)
            stmt.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
        }
        check(receiptShapeOk) {
            "PostgreSQL schema '${catalog.schema}' is not current. Missing or invalid v33 agent_compact_receipts PK/FK/CHECK constraints."
        }
    } finally {
        connection.prepareStatement("SELECT pg_catalog.set_config('search_path', ?, true)").use { stmt ->
            stmt.setString(1, prevSearchPath)
            stmt.execute()
        }
    }

    val exposedPrivs = connection.prepareStatement(
        """
        SELECT pg_catalog.has_table_privilege('public', ?::oid, ?)
            OR pg_catalog.has_any_column_privilege('public', ?::oid, 'SELECT,INSERT,UPDATE,REFERENCES')
            OR (
                pg_catalog.to_regrole('kodex_sql_ro') IS NOT NULL
                AND (
                    pg_catalog.has_table_privilege('kodex_sql_ro', ?::oid, ?)
                    OR pg_catalog.has_any_column_privilege('kodex_sql_ro', ?::oid, 'SELECT,INSERT,UPDATE,REFERENCES')
                )
            )
        """.trimIndent(),
    ).use { stmt ->
        stmt.setLong(1, receiptsOid)
        stmt.setString(2, allTablePrivs)
        stmt.setLong(3, receiptsOid)
        stmt.setLong(4, receiptsOid)
        stmt.setString(5, allTablePrivs)
        stmt.setLong(6, receiptsOid)
        stmt.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
    }
    check(!exposedPrivs) {
        "PostgreSQL schema '${catalog.schema}' failed v33 private isolation check on agent_compact_receipts."
    }
}

private fun requireStrictSchemaVersionAndProviderLayout(connection: Connection, catalog: PostgresSchemaCatalog) {
    val schemaVersionOid = catalog.relationOid("schema_version")
    val providersOid = catalog.relationOid("cloud_providers")
    val tenantsOid = catalog.relationOid("tenants")
    val usersOid = catalog.relationOid("users")
    check(schemaVersionOid != null && providersOid != null && tenantsOid != null && usersOid != null) {
        "PostgreSQL schema '${catalog.schema}' is missing schema_version, cloud_providers, tenants or users."
    }
    val quotedSchema = quotePostgresIdentifier(catalog.schema)
    val sql = """
        SELECT
            EXISTS (
                SELECT FROM pg_catalog.pg_constraint k
                WHERE k.conrelid = ? AND k.convalidated AND k.contype = 'p'
                  AND pg_catalog.pg_get_constraintdef(k.oid) = 'PRIMARY KEY (singleton)'
            )
            AND EXISTS (
                SELECT FROM pg_catalog.pg_constraint k
                WHERE k.conrelid = ? AND k.convalidated AND k.contype = 'c'
                  AND pg_catalog.pg_get_constraintdef(k.oid) = 'CHECK (singleton)'
            )
            AND EXISTS (
                SELECT FROM pg_catalog.pg_constraint k
                WHERE k.conrelid = ? AND k.convalidated AND k.contype = 'p' AND k.confrelid = 0
                  AND pg_catalog.pg_get_constraintdef(k.oid) = 'PRIMARY KEY (id)'
            )
            AND EXISTS (
                SELECT FROM pg_catalog.pg_constraint k
                WHERE k.conrelid = ? AND k.convalidated AND k.contype = 'f' AND k.confrelid = ?
                  AND pg_catalog.pg_get_constraintdef(k.oid) IN (
                      'FOREIGN KEY (tenant_id) REFERENCES tenants(tenant_id) ON DELETE CASCADE',
                      'FOREIGN KEY (tenant_id) REFERENCES ' || ? || '.tenants(tenant_id) ON DELETE CASCADE'
                  )
            )
            AND EXISTS (
                SELECT FROM pg_catalog.pg_constraint k
                WHERE k.conrelid = ? AND k.convalidated AND k.contype = 'f' AND k.confrelid = ?
                  AND pg_catalog.pg_get_constraintdef(k.oid) IN (
                      'FOREIGN KEY (user_id, tenant_id) REFERENCES users(user_id, tenant_id) ON DELETE CASCADE',
                      'FOREIGN KEY (user_id, tenant_id) REFERENCES ' || ? || '.users(user_id, tenant_id) ON DELETE CASCADE'
                  )
            )
            AND NOT EXISTS (
                SELECT FROM pg_catalog.pg_constraint k
                WHERE k.conrelid = ? AND k.conname = 'uq_cloud_providers_label'
            )
            AND (
                SELECT count(*) FROM (VALUES
                    ('cloud_providers_owner_check',
                        'CHECK ((((owner_kind = ''platform''::text) AND (tenant_id IS NULL) AND (user_id IS NULL)) OR ((owner_kind = ''tenant''::text) AND (tenant_id IS NOT NULL) AND (user_id IS NULL)) OR ((owner_kind = ''user''::text) AND (tenant_id IS NOT NULL) AND (user_id IS NOT NULL))))'),
                    ('chk_cloud_providers_protocol',
                        'CHECK ((protocol = ANY (ARRAY[''chatgpt_oauth''::text, ''codex_api''::text, ''deepseek_responses''::text, ''gemini_interactions''::text])))'),
                    ('chk_cloud_providers_gemini_store',
                        'CHECK ((((protocol = ''gemini_interactions''::text) = (gemini_store IS NOT NULL)) AND ((protocol <> ''gemini_interactions''::text) OR (base_url = ''https://generativelanguage.googleapis.com/v1beta''::text))))'),
                    ('chk_cloud_providers_health',
                        'CHECK ((health = ANY (ARRAY[''active''::text, ''refresh_failed''::text])))'),
                    ('chk_cloud_providers_credentials',
                        'CHECK ((((protocol = ''chatgpt_oauth''::text) AND (base_url IS NULL) AND (api_key IS NULL) AND (access_token IS NOT NULL) AND (refresh_token IS NOT NULL) AND (last_refresh_at IS NOT NULL)) OR ((protocol = ANY (ARRAY[''codex_api''::text, ''deepseek_responses''::text, ''gemini_interactions''::text])) AND (base_url IS NOT NULL) AND (api_key IS NOT NULL) AND (access_token IS NULL) AND (refresh_token IS NULL) AND (id_token IS NULL) AND (expires_at IS NULL) AND (last_refresh_at IS NULL) AND (account_id IS NULL) AND (email IS NULL) AND (subscription_plan IS NULL))))')
                ) AS r(name, def)
                WHERE EXISTS (
                    SELECT FROM pg_catalog.pg_constraint k
                    WHERE k.conrelid = ? AND k.convalidated AND k.contype = 'c'
                      AND k.conname = r.name AND pg_catalog.pg_get_constraintdef(k.oid) = r.def
                )
            ) = 5
            AND (
                SELECT count(*) FROM (VALUES
                    ('uq_cloud_providers_tenant_label', ARRAY['tenant_id', 'label']::text[], ARRAY[0, 0]::int2[], '(tenant_id IS NOT NULL)'),
                    ('uq_cloud_providers_platform_label', ARRAY['label']::text[], ARRAY[0]::int2[], '(owner_kind = ''platform''::text)')
                ) AS r(name, cols, opts, pred)
                WHERE EXISTS (
                    SELECT FROM pg_catalog.pg_index x
                    JOIN pg_catalog.pg_class i ON i.oid = x.indexrelid
                    JOIN pg_catalog.pg_am am ON am.oid = i.relam
                    WHERE x.indrelid = ? AND i.relname = r.name
                      AND x.indisunique AND x.indisvalid AND x.indisready AND x.indislive
                      AND NOT x.indnullsnotdistinct
                      AND am.amname = 'btree' AND x.indexprs IS NULL
                      AND x.indnkeyatts = pg_catalog.cardinality(r.cols)
                      AND x.indnatts = pg_catalog.cardinality(r.cols)
                      AND (
                          SELECT pg_catalog.array_agg(o.opt ORDER BY o.ord)
                          FROM pg_catalog.unnest(x.indoption::int2[]) WITH ORDINALITY AS o(opt, ord)
                      ) = r.opts
                      AND pg_catalog.pg_get_expr(x.indpred, x.indrelid) = r.pred
                      AND (
                          SELECT pg_catalog.array_agg(a.attname::text ORDER BY u.ord)
                          FROM pg_catalog.unnest(x.indkey::int2[]) WITH ORDINALITY AS u(attnum, ord)
                          JOIN pg_catalog.pg_attribute a ON a.attrelid = x.indrelid AND a.attnum = u.attnum AND NOT a.attisdropped
                      ) = r.cols
                      AND NOT EXISTS (
                          SELECT FROM pg_catalog.unnest(x.indclass::oid[]) AS u(opc)
                          LEFT JOIN pg_catalog.pg_opclass op ON op.oid = u.opc
                          LEFT JOIN pg_catalog.pg_namespace opn ON opn.oid = op.opcnamespace
                          WHERE opn.nspname IS DISTINCT FROM 'pg_catalog' OR op.opcname IS DISTINCT FROM 'text_ops'
                      )
                      AND NOT EXISTS (
                          SELECT FROM pg_catalog.unnest(x.indkey::int2[]) WITH ORDINALITY AS k(attnum, ord)
                          LEFT JOIN pg_catalog.unnest(x.indcollation::oid[]) WITH ORDINALITY AS c(coll, ord) ON c.ord = k.ord
                          LEFT JOIN pg_catalog.pg_attribute a ON a.attrelid = x.indrelid AND a.attnum = k.attnum AND NOT a.attisdropped
                          WHERE a.attcollation IS DISTINCT FROM c.coll
                      )
                )
            ) = 2
            AND EXISTS (
                SELECT FROM pg_catalog.pg_trigger t
                JOIN pg_catalog.pg_proc p ON p.oid = t.tgfoid
                WHERE t.tgrelid = ? AND t.tgname = 'cloud_providers_require_label'
                  AND NOT t.tgisinternal AND t.tgconstraint = 0
                  AND t.tgenabled IN ('O', 'A') AND t.tgtype = 23 AND t.tgqual IS NULL
                  AND (
                      SELECT pg_catalog.array_agg(a.attname::text ORDER BY a.attname::text)
                      FROM pg_catalog.unnest(t.tgattr::int2[]) AS u(attnum)
                      JOIN pg_catalog.pg_attribute a ON a.attrelid = t.tgrelid AND a.attnum = u.attnum AND NOT a.attisdropped
                  ) = ARRAY['label', 'owner_kind', 'tenant_id']::text[]
                  AND p.pronamespace = ? AND p.proname = 'require_provider_label'
                  AND p.prorettype = 'pg_catalog.trigger'::pg_catalog.regtype
                  AND p.pronargs = 0 AND NOT p.proisstrict AND p.provolatile = 'v'
                  AND EXISTS (
                      SELECT FROM pg_catalog.unnest(coalesce(p.proconfig, ARRAY[]::text[])) AS cfg
                      WHERE cfg LIKE 'search_path=%'
                  )
            )
    """.trimIndent()
    connection.prepareStatement(sql).use { stmt ->
        var i = 1
        stmt.setLong(i++, schemaVersionOid)
        stmt.setLong(i++, schemaVersionOid)
        stmt.setLong(i++, providersOid)
        stmt.setLong(i++, providersOid)
        stmt.setLong(i++, tenantsOid)
        stmt.setString(i++, quotedSchema)
        stmt.setLong(i++, providersOid)
        stmt.setLong(i++, usersOid)
        stmt.setString(i++, quotedSchema)
        stmt.setLong(i++, providersOid)
        stmt.setLong(i++, providersOid)
        stmt.setLong(i++, providersOid)
        stmt.setLong(i++, providersOid)
        stmt.setLong(i, catalog.namespaceOid)
        stmt.executeQuery().use { rows ->
            check(rows.next() && rows.getBoolean(1)) {
                "PostgreSQL schema '${catalog.schema}' is not current. Strict v$PostgresSchemaVersion schema_version or cloud_providers constraints, indexes or label trigger check failed."
            }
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
    canGrantReadOnlySqlRoleOn(jdbc, PostgresSchemaCatalog(jdbc, database.config.schema), roleName, enforceReadOnlyRole)
}

private fun canGrantReadOnlySqlRoleOn(
    jdbc: Connection,
    catalog: PostgresSchemaCatalog,
    roleName: String,
    enforceReadOnlyRole: Boolean,
): Boolean {
    val isSuperuser = jdbc.createStatement().use { stmt ->
        stmt.executeQuery("SELECT rolsuper FROM pg_catalog.pg_roles WHERE rolname = current_user").use { rs ->
            rs.next() && rs.getBoolean(1)
        }
    }
    if (isSuperuser) return true
    val ownsSchema = jdbc.prepareStatement(
        "SELECT pg_catalog.pg_has_role(current_user, nspowner, 'USAGE') FROM pg_catalog.pg_namespace WHERE oid = ?",
    ).use { stmt ->
        stmt.setLong(1, catalog.namespaceOid)
        stmt.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
    }
    if (!ownsSchema) return false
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
    if (!ownsAllObjects) return false
    if (!enforceReadOnlyRole) return true
    return jdbc.prepareStatement(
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
 * and revokes all managed relations, sequences, and private catalog functions from `PUBLIC`.
 */
public fun grantReadOnlySqlRole(
    database: PostgresDatabase,
    roleName: String,
    enforceReadOnlyRole: Boolean = true,
) {
    database.transaction {
        val jdbc = connection.connection as Connection
        grantReadOnlySqlRoleOn(jdbc, PostgresSchemaCatalog(jdbc, database.config.schema), roleName, enforceReadOnlyRole)
    }
}

private fun grantReadOnlySqlRoleOn(
    jdbc: Connection,
    catalog: PostgresSchemaCatalog,
    roleName: String,
    enforceReadOnlyRole: Boolean,
) {
    val schemaIdent = quotePostgresIdentifier(catalog.schema)
    val roleIdent = quotePostgresIdentifier(roleName)
    jdbc.createStatement().use { stmt ->
        stmt.execute("REVOKE CREATE ON SCHEMA $schemaIdent FROM $roleIdent")
        // Table-level REVOKE also revokes the corresponding direct column grants.
        val privileges = readOnlyTablePrivileges(jdbc)
        stmt.execute("REVOKE $privileges ON ALL TABLES IN SCHEMA $schemaIdent FROM $roleIdent")
        stmt.execute("REVOKE ALL PRIVILEGES ON ALL SEQUENCES IN SCHEMA $schemaIdent FROM $roleIdent")
        val managedRelations = CoreRelations.filter { catalog.hasRelation(it) }
        if (managedRelations.isNotEmpty()) {
            val relations = managedRelations.joinToString { "$schemaIdent.${quotePostgresIdentifier(it)}" }
            stmt.execute("REVOKE $privileges ON TABLE $relations FROM PUBLIC")
        }
        stmt.execute("REVOKE ALL PRIVILEGES ON ALL SEQUENCES IN SCHEMA $schemaIdent FROM PUBLIC")
        for (signature in PrivateFunctions) {
            if (functionExists(jdbc, catalog.schema, signature)) {
                stmt.execute("REVOKE ALL PRIVILEGES ON FUNCTION $schemaIdent.$signature FROM PUBLIC, $roleIdent")
            }
        }
        stmt.execute("GRANT USAGE ON SCHEMA $schemaIdent TO $roleIdent")
        for (signature in ReadOnlyFunctions + PolicyFunctions) {
            stmt.execute("GRANT EXECUTE ON FUNCTION $schemaIdent.$signature TO $roleIdent")
        }
        stmt.execute(
            "GRANT SELECT ON TABLE " +
                PublicReadOnlyRelations.joinToString { "$schemaIdent.${quotePostgresIdentifier(it)}" } +
                " TO $roleIdent",
        )
        if (enforceReadOnlyRole) {
            stmt.execute("ALTER ROLE $roleIdent SET default_transaction_read_only = on")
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
        verifyReadOnlySqlRoleOn(jdbc, PostgresSchemaCatalog(jdbc, database.config.schema), roleName)
    }
}

private fun verifyReadOnlySqlRoleOn(
    jdbc: Connection,
    catalog: PostgresSchemaCatalog,
    roleName: String,
) {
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

    val safeReader = jdbc.prepareStatement(
        """SELECT NOT (rolsuper OR rolbypassrls OR rolcreaterole OR rolcreatedb OR rolreplication)
           AND NOT EXISTS (SELECT FROM pg_catalog.pg_auth_members WHERE member = r.oid)
           FROM pg_catalog.pg_roles r WHERE rolname = ?""",
    ).use { stmt ->
        stmt.setString(1, roleName)
        stmt.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
    }
    check(safeReader) { "Read-only SQL role '$roleName' must exist and must not bypass RLS." }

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
        for (signature in ReadOnlyFunctions + PolicyFunctions) {
            stmt.setString(1, roleName)
            stmt.setString(2, "${quotePostgresIdentifier(catalog.schema)}.$signature")
            if (!stmt.executeQuery().use { it.next() && it.getBoolean(1) }) violations += "Missing EXECUTE on $signature"
        }
        for (signature in PrivateFunctions) {
            if (!functionExists(jdbc, catalog.schema, signature)) continue
            val qualified = "${quotePostgresIdentifier(catalog.schema)}.$signature"
            stmt.setString(1, roleName)
            stmt.setString(2, qualified)
            if (stmt.executeQuery().use { it.next() && it.getBoolean(1) }) {
                violations += "role '$roleName' must not have EXECUTE on private function $signature"
            }
            stmt.setString(1, "public")
            stmt.setString(2, qualified)
            if (stmt.executeQuery().use { it.next() && it.getBoolean(1) }) {
                violations += "PUBLIC must not have EXECUTE on private function $signature"
            }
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

private fun roleExists(jdbc: Connection, roleName: String): Boolean =
    jdbc.prepareStatement("SELECT pg_catalog.to_regrole(?) IS NOT NULL").use { stmt ->
        stmt.setString(1, roleName)
        stmt.executeQuery().use { it.next() && it.getBoolean(1) }
    }

private fun functionExists(jdbc: Connection, schema: String, signature: String): Boolean =
    jdbc.prepareStatement("SELECT pg_catalog.to_regprocedure(?) IS NOT NULL").use { stmt ->
        stmt.setString(1, "${quotePostgresIdentifier(schema)}.$signature")
        stmt.executeQuery().use { it.next() && it.getBoolean(1) }
    }

private fun isRelationOwnerRole(jdbc: Connection, roleName: String, relOid: Long): Boolean =
    jdbc.prepareStatement(
        "SELECT current_user = ? OR pg_catalog.pg_has_role(?, c.relowner, 'USAGE') FROM pg_catalog.pg_class c WHERE c.oid = ?",
    ).use { stmt ->
        stmt.setString(1, roleName)
        stmt.setString(2, roleName)
        stmt.setLong(3, relOid)
        stmt.executeQuery().use { it.next() && it.getBoolean(1) }
    }

private fun revokeCatalogPrivateFunctionsFromDefaults(jdbc: Connection, catalog: PostgresSchemaCatalog) {
    val s = quotePostgresIdentifier(catalog.schema)
    val hasDefaultReader = roleExists(jdbc, "kodex_sql_ro")
    jdbc.createStatement().use { stmt ->
        for (sig in CatalogPrivateFunctions) {
            if (!functionExists(jdbc, catalog.schema, sig)) continue
            stmt.execute("REVOKE ALL PRIVILEGES ON FUNCTION $s.$sig FROM PUBLIC")
            if (hasDefaultReader) stmt.execute("REVOKE ALL PRIVILEGES ON FUNCTION $s.$sig FROM kodex_sql_ro")
        }
    }
}

private fun applyReadOnlyGrantsInTx(jdbc: Connection, catalog: PostgresSchemaCatalog, readOnlyRole: String?) {
    val targets = buildSet {
        if (readOnlyRole != null) add(readOnlyRole)
        if (roleExists(jdbc, "kodex_sql_ro")) add("kodex_sql_ro")
    }
    for (role in targets) {
        if (canGrantReadOnlySqlRoleOn(jdbc, catalog, role, enforceReadOnlyRole = false)) {
            grantReadOnlySqlRoleOn(jdbc, catalog, role, enforceReadOnlyRole = false)
        }
    }
}

private fun verifyDefaultAndRequestedReaders(jdbc: Connection, catalog: PostgresSchemaCatalog, readOnlyRole: String?) {
    val targets = buildSet {
        if (readOnlyRole != null) add(readOnlyRole)
        if (roleExists(jdbc, "kodex_sql_ro")) add("kodex_sql_ro")
    }
    for (role in targets) {
        verifyReadOnlySqlRoleOn(jdbc, catalog, role)
    }
}

private val AdminPanelTables = setOf("cloud_admin_audit_logs", "cloud_system_policy")
private val EmailVerificationTables = setOf("email_challenges", "email_send_limits")
private val CompactReceiptTables = setOf("agent_compact_receipts")

private fun grantFreshAppRoleIfSeparate(jdbc: Connection, catalog: PostgresSchemaCatalog, appRole: String) {
    check(roleExists(jdbc, appRole)) { "Configured app role '$appRole' does not exist." }
    val revOid = checkNotNull(catalog.relationOid("catalog_owner_revision")) { "Missing catalog_owner_revision." }
    if (!isRelationOwnerRole(jdbc, appRole, revOid)) {
        val s = quotePostgresIdentifier(catalog.schema)
        val appIdent = quotePostgresIdentifier(appRole)
        val writableTables = (
            CoreRelations - AdminPanelTables - EmailVerificationTables - CompactReceiptTables - "agent_frozen_outcomes" -
                setOf("schema_version", "catalog_owner_revision", "session_catalog_view", "agent_timeline_preview_view", SubagentDirectory)
            ).filter { catalog.hasRelation(it) }
        val readOnlyForApp = setOf("schema_version", "catalog_owner_revision", "session_catalog_view", "agent_timeline_preview_view")
            .filter { catalog.hasRelation(it) }
        jdbc.createStatement().use { stmt ->
            stmt.execute("GRANT USAGE ON SCHEMA $s TO $appIdent")
            if (writableTables.isNotEmpty()) {
                stmt.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE ${writableTables.joinToString { "$s.${quotePostgresIdentifier(it)}" }} TO $appIdent")
            }
            if (readOnlyForApp.isNotEmpty()) {
                stmt.execute("GRANT SELECT ON TABLE ${readOnlyForApp.joinToString { "$s.${quotePostgresIdentifier(it)}" }} TO $appIdent")
            }
            stmt.execute("GRANT USAGE, SELECT ON ALL SEQUENCES IN SCHEMA $s TO $appIdent")
            val allPrivs = readOnlyTablePrivileges(jdbc)
            stmt.execute("REVOKE ${allPrivs.split(',').filter { it != "SELECT" }.joinToString(",")} ON TABLE $s.catalog_owner_revision FROM $appIdent")
            for (sig in CatalogPrivateFunctions) {
                if (functionExists(jdbc, catalog.schema, sig)) {
                    stmt.execute("REVOKE ALL PRIVILEGES ON FUNCTION $s.$sig FROM $appIdent")
                }
            }
        }
    }
    grantAdminTablesToAppRoleIfSeparate(jdbc, catalog, appRole)
    grantEmailTablesToAppRoleIfSeparate(jdbc, catalog, appRole)
    grantCompactReceiptTableToAppRoleIfSeparate(jdbc, catalog, appRole)
}

private fun grantCompactReceiptTableToAppRoleIfSeparate(jdbc: Connection, catalog: PostgresSchemaCatalog, appRole: String) {
    check(roleExists(jdbc, appRole)) { "Configured app role '$appRole' does not exist." }
    val s = quotePostgresIdentifier(catalog.schema)
    val appIdent = quotePostgresIdentifier(appRole)
    jdbc.createStatement().use { stmt ->
        for (table in CompactReceiptTables) {
            val oid = checkNotNull(catalog.relationOid(table)) { "Missing $table." }
            if (!isRelationOwnerRole(jdbc, appRole, oid)) {
                stmt.execute("REVOKE ALL PRIVILEGES ON TABLE $s.$table FROM $appIdent")
                stmt.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE $s.$table TO $appIdent")
            }
        }
    }
}

private fun verifyCompactReceiptAppRolePrivileges(jdbc: Connection, catalog: PostgresSchemaCatalog, appRole: String?) {
    if (appRole == null) return
    check(roleExists(jdbc, appRole)) { "Configured app role '$appRole' does not exist." }
    fun hasTablePriv(oid: Long, priv: String): Boolean =
        jdbc.prepareStatement("SELECT pg_catalog.has_table_privilege(?, ?::oid, ?)").use { stmt ->
            stmt.setString(1, appRole)
            stmt.setLong(2, oid)
            stmt.setString(3, priv)
            stmt.executeQuery().use { it.next() && it.getBoolean(1) }
        }
    val allTablePrivs = readOnlyTablePrivileges(jdbc).split(',')
    for (table in CompactReceiptTables) {
        val oid = checkNotNull(catalog.relationOid(table)) { "Missing $table." }
        for (priv in listOf("SELECT", "INSERT", "UPDATE", "DELETE")) {
            check(hasTablePriv(oid, priv)) {
                "App role '$appRole' lacks $priv on '${catalog.schema}.$table'."
            }
        }
        if (!isRelationOwnerRole(jdbc, appRole, oid)) {
            for (priv in allTablePrivs - setOf("SELECT", "INSERT", "UPDATE", "DELETE")) {
                check(!hasTablePriv(oid, priv)) {
                    "Non-owner app role '$appRole' must not have $priv on '${catalog.schema}.$table'."
                }
            }
        }
    }
}

private fun grantEmailTablesToAppRoleIfSeparate(jdbc: Connection, catalog: PostgresSchemaCatalog, appRole: String) {
    check(roleExists(jdbc, appRole)) { "Configured app role '$appRole' does not exist." }
    val s = quotePostgresIdentifier(catalog.schema)
    val appIdent = quotePostgresIdentifier(appRole)
    jdbc.createStatement().use { stmt ->
        for (table in EmailVerificationTables) {
            val oid = checkNotNull(catalog.relationOid(table)) { "Missing $table." }
            if (!isRelationOwnerRole(jdbc, appRole, oid)) {
                stmt.execute("REVOKE ALL PRIVILEGES ON TABLE $s.$table FROM $appIdent")
                stmt.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE $s.$table TO $appIdent")
            }
        }
    }
}

private fun verifyEmailAppRolePrivileges(jdbc: Connection, catalog: PostgresSchemaCatalog, appRole: String?) {
    if (appRole == null) return
    check(roleExists(jdbc, appRole)) { "Configured app role '$appRole' does not exist." }
    val usersOid = checkNotNull(catalog.relationOid("users")) { "Missing users." }
    fun hasTablePriv(oid: Long, priv: String): Boolean =
        jdbc.prepareStatement("SELECT pg_catalog.has_table_privilege(?, ?::oid, ?)").use { stmt ->
            stmt.setString(1, appRole)
            stmt.setLong(2, oid)
            stmt.setString(3, priv)
            stmt.executeQuery().use { it.next() && it.getBoolean(1) }
        }
    fun hasColPriv(oid: Long, col: String, priv: String): Boolean =
        jdbc.prepareStatement("SELECT pg_catalog.has_column_privilege(?, ?::oid, ?, ?)").use { stmt ->
            stmt.setString(1, appRole)
            stmt.setLong(2, oid)
            stmt.setString(3, col)
            stmt.setString(4, priv)
            stmt.executeQuery().use { it.next() && it.getBoolean(1) }
        }
    for (priv in listOf("SELECT", "UPDATE")) {
        check(hasColPriv(usersOid, "email_verified_at", priv)) {
            "App role '$appRole' lacks $priv on '${catalog.schema}.users.email_verified_at'."
        }
    }
    val allTablePrivs = readOnlyTablePrivileges(jdbc).split(',')
    for (table in EmailVerificationTables) {
        val oid = checkNotNull(catalog.relationOid(table)) { "Missing $table." }
        for (priv in listOf("SELECT", "INSERT", "UPDATE", "DELETE")) {
            check(hasTablePriv(oid, priv)) {
                "App role '$appRole' lacks $priv on '${catalog.schema}.$table'."
            }
        }
        if (!isRelationOwnerRole(jdbc, appRole, oid)) {
            for (priv in allTablePrivs - setOf("SELECT", "INSERT", "UPDATE", "DELETE")) {
                check(!hasTablePriv(oid, priv)) {
                    "Non-owner app role '$appRole' must not have $priv on '${catalog.schema}.$table'."
                }
            }
        }
    }
}

private fun grantAdminTablesToAppRoleIfSeparate(jdbc: Connection, catalog: PostgresSchemaCatalog, appRole: String) {
    check(roleExists(jdbc, appRole)) { "Configured app role '$appRole' does not exist." }
    val auditOid = checkNotNull(catalog.relationOid("cloud_admin_audit_logs")) { "Missing cloud_admin_audit_logs." }
    val policyOid = checkNotNull(catalog.relationOid("cloud_system_policy")) { "Missing cloud_system_policy." }
    val s = quotePostgresIdentifier(catalog.schema)
    val appIdent = quotePostgresIdentifier(appRole)
    jdbc.createStatement().use { stmt ->
        if (!isRelationOwnerRole(jdbc, appRole, auditOid)) {
            stmt.execute("REVOKE ALL PRIVILEGES ON TABLE $s.cloud_admin_audit_logs FROM $appIdent")
            stmt.execute("REVOKE ALL PRIVILEGES ON SEQUENCE $s.cloud_admin_audit_logs_audit_id_seq FROM $appIdent")
            stmt.execute("GRANT SELECT, INSERT ON TABLE $s.cloud_admin_audit_logs TO $appIdent")
            stmt.execute("GRANT USAGE, SELECT ON SEQUENCE $s.cloud_admin_audit_logs_audit_id_seq TO $appIdent")
        }
        if (!isRelationOwnerRole(jdbc, appRole, policyOid)) {
            stmt.execute("REVOKE ALL PRIVILEGES ON TABLE $s.cloud_system_policy FROM $appIdent")
            stmt.execute("GRANT SELECT, UPDATE ON TABLE $s.cloud_system_policy TO $appIdent")
        }
    }
}

private fun verifyAdminAppRolePrivileges(jdbc: Connection, catalog: PostgresSchemaCatalog, appRole: String?) {
    if (appRole == null) return
    check(roleExists(jdbc, appRole)) { "Configured app role '$appRole' does not exist." }
    val auditOid = checkNotNull(catalog.relationOid("cloud_admin_audit_logs")) { "Missing cloud_admin_audit_logs." }
    val policyOid = checkNotNull(catalog.relationOid("cloud_system_policy")) { "Missing cloud_system_policy." }
    val seqOid = checkNotNull(catalog.relationOid("cloud_admin_audit_logs_audit_id_seq")) { "Missing cloud_admin_audit_logs_audit_id_seq." }
    fun hasTablePriv(oid: Long, priv: String): Boolean =
        jdbc.prepareStatement("SELECT pg_catalog.has_table_privilege(?, ?::oid, ?)").use { stmt ->
            stmt.setString(1, appRole)
            stmt.setLong(2, oid)
            stmt.setString(3, priv)
            stmt.executeQuery().use { it.next() && it.getBoolean(1) }
        }
    fun hasSeqPriv(priv: String): Boolean =
        jdbc.prepareStatement("SELECT pg_catalog.has_sequence_privilege(?, ?::oid, ?)").use { stmt ->
            stmt.setString(1, appRole)
            stmt.setLong(2, seqOid)
            stmt.setString(3, priv)
            stmt.executeQuery().use { it.next() && it.getBoolean(1) }
        }
    for (priv in listOf("SELECT", "INSERT")) {
        check(hasTablePriv(auditOid, priv)) { "App role '$appRole' lacks $priv on '${catalog.schema}.cloud_admin_audit_logs'." }
    }
    for (priv in listOf("USAGE", "SELECT")) {
        check(hasSeqPriv(priv)) { "App role '$appRole' lacks $priv on '${catalog.schema}.cloud_admin_audit_logs_audit_id_seq'." }
    }
    for (priv in listOf("SELECT", "UPDATE")) {
        check(hasTablePriv(policyOid, priv)) { "App role '$appRole' lacks $priv on '${catalog.schema}.cloud_system_policy'." }
    }
    val allTablePrivs = readOnlyTablePrivileges(jdbc).split(',')
    if (!isRelationOwnerRole(jdbc, appRole, auditOid)) {
        for (priv in allTablePrivs - setOf("SELECT", "INSERT")) {
            check(!hasTablePriv(auditOid, priv)) {
                "Non-owner app role '$appRole' must not have $priv on '${catalog.schema}.cloud_admin_audit_logs'."
            }
        }
        check(!hasSeqPriv("UPDATE")) {
            "Non-owner app role '$appRole' must not have UPDATE on '${catalog.schema}.cloud_admin_audit_logs_audit_id_seq'."
        }
    }
    if (!isRelationOwnerRole(jdbc, appRole, policyOid)) {
        for (priv in allTablePrivs - setOf("SELECT", "UPDATE")) {
            check(!hasTablePriv(policyOid, priv)) {
                "Non-owner app role '$appRole' must not have $priv on '${catalog.schema}.cloud_system_policy'."
            }
        }
    }
}

private fun verifyCatalogAppRolePrivileges(jdbc: Connection, catalog: PostgresSchemaCatalog, appRole: String?) {
    if (appRole == null) return
    check(roleExists(jdbc, appRole)) { "Configured app role '$appRole' does not exist." }
    val revOid = checkNotNull(catalog.relationOid("catalog_owner_revision")) { "Missing catalog_owner_revision." }
    val agentsOid = checkNotNull(catalog.relationOid("agents")) { "Missing agents." }
    val s = quotePostgresIdentifier(catalog.schema)
    fun hasTablePriv(priv: String): Boolean =
        jdbc.prepareStatement("SELECT pg_catalog.has_table_privilege(?, ?::oid, ?)").use { stmt ->
            stmt.setString(1, appRole)
            stmt.setLong(2, revOid)
            stmt.setString(3, priv)
            stmt.executeQuery().use { it.next() && it.getBoolean(1) }
        }
    for (priv in listOf("SELECT", "INSERT", "UPDATE", "DELETE")) {
        val ok = jdbc.prepareStatement("SELECT pg_catalog.has_table_privilege(?, ?::oid, ?)").use { stmt ->
            stmt.setString(1, appRole)
            stmt.setLong(2, agentsOid)
            stmt.setString(3, priv)
            stmt.executeQuery().use { it.next() && it.getBoolean(1) }
        }
        check(ok) { "App role '$appRole' lacks $priv on '${catalog.schema}.agents'." }
    }
    check(hasTablePriv("SELECT")) { "App role '$appRole' lacks SELECT on '${catalog.schema}.catalog_owner_revision'." }
    if (isRelationOwnerRole(jdbc, appRole, revOid)) return
    val writePrivs = readOnlyTablePrivileges(jdbc).split(',') - "SELECT"
    for (priv in writePrivs) {
        check(!hasTablePriv(priv)) {
            "Non-owner app role '$appRole' must not have $priv on '${catalog.schema}.catalog_owner_revision'."
        }
    }
    jdbc.prepareStatement("SELECT pg_catalog.has_any_column_privilege(?, ?::oid, 'INSERT,UPDATE,REFERENCES')").use { stmt ->
        stmt.setString(1, appRole)
        stmt.setLong(2, revOid)
        check(!stmt.executeQuery().use { it.next() && it.getBoolean(1) }) {
            "Non-owner app role '$appRole' must not have write column privileges on '${catalog.schema}.catalog_owner_revision'."
        }
    }
    jdbc.prepareStatement("SELECT pg_catalog.has_function_privilege(?, ?, 'EXECUTE')").use { stmt ->
        for (sig in CatalogPrivateFunctions) {
            stmt.setString(1, appRole)
            stmt.setString(2, "$s.$sig")
            check(!stmt.executeQuery().use { it.next() && it.getBoolean(1) }) {
                "Non-owner app role '$appRole' must not have EXECUTE on private function $sig."
            }
        }
    }
}

private fun verifyCatalogBackfillParity(jdbc: Connection, catalog: PostgresSchemaCatalog) {
    val s = quotePostgresIdentifier(catalog.schema)
    jdbc.createStatement().use { stmt ->
        val mismatch = stmt.executeQuery(
            """
            SELECT count(*) FROM $s.agents a
            WHERE (a.parent_agent_id IS NULL AND a.catalog_frontier IS DISTINCT FROM $s.agent_history_frontier(a.agent_id))
               OR (a.parent_agent_id IS NOT NULL AND a.catalog_frontier IS NOT NULL)
            """.trimIndent(),
        ).use { rs -> rs.next(); rs.getLong(1) }
        check(mismatch == 0L) { "Catalog frontier mismatch detected on '$s.agents' (count=$mismatch)." }
        val badUsers = stmt.executeQuery(
            """
            SELECT count(*) FROM $s.users u
            WHERE (
                SELECT count(*) FROM $s.catalog_owner_revision r
                WHERE r.tenant_id = u.tenant_id AND r.owner_user_id = u.user_id
            ) <> 32
            """.trimIndent(),
        ).use { rs -> rs.next(); rs.getLong(1) }
        check(badUsers == 0L) { "Users missing 32 catalog_owner_revision slots on '$s' (count=$badUsers)." }
        val orphanSlots = stmt.executeQuery(
            """
            SELECT count(*) FROM $s.catalog_owner_revision r
            WHERE NOT EXISTS (
                SELECT 1 FROM $s.users u WHERE u.tenant_id = r.tenant_id AND u.user_id = r.owner_user_id
            )
            """.trimIndent(),
        ).use { rs -> rs.next(); rs.getLong(1) }
        check(orphanSlots == 0L) { "Orphan catalog_owner_revision rows detected on '$s' (count=$orphanSlots)." }
    }
}

private fun requireStrictCatalogProjection(connection: Connection, catalog: PostgresSchemaCatalog) {
    val agentsOid = checkNotNull(catalog.relationOid("agents"))
    val usersOid = checkNotNull(catalog.relationOid("users"))
    val revOid = checkNotNull(catalog.relationOid("catalog_owner_revision"))
    val viewOid = checkNotNull(catalog.relationOid("session_catalog_view"))
    val sql = """
        SELECT
            EXISTS (
                SELECT FROM pg_catalog.pg_index x
                JOIN pg_catalog.pg_class i ON i.oid = x.indexrelid
                WHERE x.indrelid = ? AND i.relname = 'idx_agents_acp_client_config'
                  AND x.indisvalid AND x.indisready AND x.indislive
                  AND pg_catalog.pg_get_indexdef(x.indexrelid) LIKE '%((provider_config ->> ''clientConfigId''::text)), tenant_id, owner_user_id)%'
                  AND pg_catalog.pg_get_expr(x.indpred, x.indrelid) = '((provider_config ->> ''type''::text) = ''acp''::text)'
            )
            AND EXISTS (
                SELECT FROM pg_catalog.pg_class v
                WHERE v.oid = ?
                  AND pg_catalog.pg_get_viewdef(v.oid) LIKE '%catalog_frontier%'
                  AND pg_catalog.pg_get_viewdef(v.oid) NOT LIKE '%agent_history_frontier%'
            )
            AND EXISTS (
                SELECT FROM pg_catalog.pg_trigger t
                WHERE t.tgrelid = ? AND t.tgname = 'users_init_catalog_owner_revision'
                  AND NOT t.tgisinternal AND t.tgenabled IN ('O', 'A')
            )
            AND EXISTS (
                SELECT FROM pg_catalog.pg_trigger t
                WHERE t.tgrelid = ? AND t.tgname = 'agents_catalog_revision_changed'
                  AND NOT t.tgisinternal AND t.tgconstraint <> 0
                  AND t.tgdeferrable AND t.tginitdeferred AND t.tgenabled IN ('O', 'A')
                  AND (
                      SELECT pg_catalog.array_agg(a.attname::text ORDER BY a.attname COLLATE "C")
                      FROM pg_catalog.unnest(t.tgattr::int2[]) AS u(attnum)
                      JOIN pg_catalog.pg_attribute a ON a.attrelid = t.tgrelid AND a.attnum = u.attnum AND NOT a.attisdropped
                  ) = ?::text[]
            )
            AND EXISTS (
                SELECT FROM pg_catalog.pg_trigger t
                WHERE t.tgrelid = ? AND t.tgname = 'agents_catalog_revision_deleted'
                  AND NOT t.tgisinternal AND t.tgenabled IN ('O', 'A')
                  AND t.tgoldtable = 'removed'
                  AND (t.tgtype & 1) = 0
                  AND (t.tgtype & 8) <> 0
            )
            AND (
                SELECT count(*) FROM pg_catalog.pg_proc p
                WHERE p.pronamespace = ?
                  AND p.proname IN (
                      'bump_catalog_owner_revision', 'init_catalog_owner_revision',
                      'record_agent_catalog_change', 'record_agent_catalog_delete'
                  )
                  AND p.prosecdef
                  AND p.proconfig @> ARRAY[pg_catalog.format('search_path=pg_catalog, %I, pg_temp', ?)]
                  AND NOT pg_catalog.has_function_privilege('public', p.oid, 'EXECUTE')
                  AND (pg_catalog.to_regrole('kodex_sql_ro') IS NULL OR NOT pg_catalog.has_function_privilege('kodex_sql_ro', p.oid, 'EXECUTE'))
            ) = 4
            AND NOT pg_catalog.has_table_privilege('public', ?::oid, 'SELECT,INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER,MAINTAIN')
            AND (pg_catalog.to_regrole('kodex_sql_ro') IS NULL OR NOT pg_catalog.has_table_privilege('kodex_sql_ro', ?::oid, 'SELECT,INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER,MAINTAIN'))
    """.trimIndent()
    val expectedTriggerCols = arrayOf(
        "archived_at", "catalog_frontier", "created_at", "cwd_environment", "cwd_path",
        "name", "provider_config", "revert_clock", "session_type", "updated_at",
    )
    connection.prepareStatement(sql).use { stmt ->
        val colsArray = connection.createArrayOf("text", expectedTriggerCols)
        try {
            var i = 1
            stmt.setLong(i++, agentsOid)
            stmt.setLong(i++, viewOid)
            stmt.setLong(i++, usersOid)
            stmt.setLong(i++, agentsOid)
            stmt.setArray(i++, colsArray)
            stmt.setLong(i++, agentsOid)
            stmt.setLong(i++, catalog.namespaceOid)
            stmt.setString(i++, catalog.schema)
            stmt.setLong(i++, revOid)
            stmt.setLong(i, revOid)
            stmt.executeQuery().use { rs ->
                check(rs.next() && rs.getBoolean(1)) {
                    "PostgreSQL schema '${catalog.schema}' failed strict v$PostgresSchemaVersion catalog projection, trigger, view, or privilege verification."
                }
            }
        } finally {
            colsArray.free()
        }
    }
}
