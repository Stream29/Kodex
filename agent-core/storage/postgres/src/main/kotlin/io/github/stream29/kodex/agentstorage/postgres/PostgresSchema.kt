package io.github.stream29.kodex.agentstorage.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.decodePayloadJson
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlJson
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.github.stream29.kodex.scheduler.contract.CronExpression
import io.github.stream29.kodex.scheduler.contract.nextCronTriggerAt
import io.github.stream29.kodex.scheduler.postgres.scheduledJobsDdl
import kotlinx.datetime.TimeZone
import kotlinx.serialization.json.Json
import java.sql.Connection
import java.util.Base64
import kotlin.time.Instant

/** Decode the original v9 bytes before the exporter projects fields into the SQL manifest. */
internal object V9MigrationPayloadAudit {
    @JvmStatic
    fun main(args: Array<String>) {
        val decoder = Base64.getDecoder()
        val snapshotJson = Json(OpenAiJsonCodec) { ignoreUnknownKeys = false }
        for (line in System.`in`.bufferedReader(Charsets.UTF_8).lineSequence()) {
            val fields = line.split('\t', limit = 3)
            val id = fields.getOrNull(1).orEmpty()
            try {
                require(fields.size == 3 && id.isNotEmpty()) { "Invalid audit request" }
                val json = decoder.decode(fields[2]).decodeToString(throwOnInvalidSequence = true)
                when (fields[0]) {
                    "unstable_snapshot" -> AgentCommitType.UnstableSnapshot.decodePayloadJson(json, snapshotJson)
                    "outbox_control" -> TurnControlJson.decodeFromString(TurnControl.serializer(), json)
                    else -> error("Unknown audit kind")
                }
                println("$id\tOK")
            } catch (e: Exception) {
                val reason = e.message?.lineSequence()?.firstOrNull()?.replace('\t', ' ').orEmpty()
                println("$id\tERR\t${e.javaClass.simpleName}: $reason")
            }
        }
    }
}

/** Batch bridge for the offline manifest exporter. Use the target runtime's scheduler and tzdb. */
internal object V9ScheduleAudit {
    @JvmStatic
    fun main(args: Array<String>) {
        val decoder = Base64.getDecoder()
        for (line in System.`in`.bufferedReader(Charsets.UTF_8).lineSequence()) {
            val (id, zone, after, expression) = line.split('\t')
            try {
                val cron = CronExpression(decoder.decode(expression).decodeToString())
                println("$id\t${nextCronTriggerAt(cron, Instant.parse(after), TimeZone.of(zone))}")
            } catch (e: IllegalArgumentException) {
                throw IllegalArgumentException("Invalid v9 cron or timezone for schedule_id=$id: ${e.message}", e)
            }
        }
    }
}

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
        "singleton_key:int4!", "backend_json:text!", "frontend_json:text!", "updated_at:timestamptz!", "revision:int8!",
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

/**
 * Core private tables excluded from the public `kodex agent sql` read-only model and revoked
 * from both `PUBLIC` and the read-only SQL role.
 */
public val CorePrivateTables: Set<String> = setOf(
    "scheduled_jobs",
    "dynamic_events",
    "event_awaits",
    "event_interests",
    "schedules",
    "pg_wakeup_outbox",
) + CloudColumns.keys

/**
 * Core private sequences excluded from the public `kodex agent sql` read-only model and revoked
 * from both `PUBLIC` and the read-only SQL role.
 */
public val CorePrivateSequences: Set<String> = setOf(
    "scheduler_ticket_seq",
    "terminal_ref_seq",
    "event_await_id_seq",
)

private val PublicReadOnlyRelations: Set<String> = setOf(
    "agents",
    "agent_commits",
    "session_catalog_view",
    "agent_timeline_preview_view",
    "acp_client_configs",
)

private val RetiredTables = setOf("agent_control_settlements", "agent_await_deadlines", "cloud_openai_credentials")

private val CoreRelations = CorePrivateTables + setOf("schema_version") + PublicReadOnlyRelations

private fun qualifyScheduledJobsDdl(schemaIdent: String): List<String> =
    scheduledJobsDdl.map { statement ->
        statement
            .replace("CREATE SEQUENCE scheduler_ticket_seq", "CREATE SEQUENCE $schemaIdent.scheduler_ticket_seq")
            .replace("CREATE TABLE scheduled_jobs", "CREATE TABLE $schemaIdent.scheduled_jobs")
            .replace("ON scheduled_jobs ", "ON $schemaIdent.scheduled_jobs ")
    }

private fun coreDdlForSchema(schema: String): List<String> {
    val s = quotePostgresIdentifier(schema)
    val privateTableList = (CorePrivateTables + "schema_version").joinToString { "$s.${quotePostgresIdentifier(it)}" }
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
                revert_clock BIGINT NOT NULL DEFAULT 1 CHECK (revert_clock >= 1),
                ask_clock BIGINT NOT NULL DEFAULT 0 CONSTRAINT agents_ask_clock_check CHECK (ask_clock >= 0),
                terminal_session_clock BIGINT NOT NULL DEFAULT 0 CONSTRAINT agents_terminal_session_clock_check CHECK (terminal_session_clock >= 0),
                turn_clock BIGINT NOT NULL DEFAULT 0 CHECK (turn_clock >= 0),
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
        add(
            """
            CREATE TABLE $s.agent_commits (
                id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
                agent_id INTEGER NOT NULL REFERENCES $s.agents(agent_id) ON DELETE CASCADE,
                commit_index INTEGER NOT NULL CHECK (commit_index >= 0),
                ordinal INTEGER NOT NULL DEFAULT 0,
                type TEXT NOT NULL,
                created_at TIMESTAMPTZ NOT NULL,
                payload_json TEXT COMPRESSION lz4 NOT NULL,
                source_event_id TEXT COLLATE "C",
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
        )
        add("CREATE INDEX idx_agent_commits_agent_type_index ON $s.agent_commits(agent_id, type, commit_index, ordinal)")
        add("CREATE UNIQUE INDEX idx_agent_commits_source_event ON $s.agent_commits(agent_id, source_event_id) WHERE source_event_id IS NOT NULL")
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
        add("CREATE SEQUENCE $s.event_await_id_seq AS bigint NO CYCLE")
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
        add(
            """
            CREATE TABLE $s.dynamic_events (
                event_id TEXT COLLATE "C" PRIMARY KEY,
                payload_json TEXT,
                occurred_at TIMESTAMPTZ,
                deadline TIMESTAMPTZ,
                CONSTRAINT dynamic_events_shape_check CHECK (
                    (payload_json IS NULL AND occurred_at IS NULL AND deadline IS NULL)
                    OR (
                        occurred_at IS NULL
                        AND starts_with(event_id, 'terminal:')
                        AND payload_json IS NOT NULL
                        AND (deadline IS NULL OR isfinite(deadline))
                    )
                    OR (
                        payload_json IS NOT NULL
                        AND occurred_at IS NOT NULL
                        AND deadline IS NOT NULL
                        AND isfinite(occurred_at)
                        AND isfinite(deadline)
                        AND deadline >= occurred_at
                    )
                )
            )
            """.trimIndent(),
        )
        add("CREATE INDEX idx_dynamic_events_gc ON $s.dynamic_events(deadline) WHERE occurred_at IS NOT NULL")
        add("CREATE INDEX idx_terminal_preparing ON $s.dynamic_events(deadline) WHERE occurred_at IS NULL AND deadline IS NOT NULL")
        add(
            """
            CREATE TABLE $s.event_awaits (
                await_id BIGINT PRIMARY KEY CONSTRAINT event_awaits_await_id_check CHECK (await_id > 0),
                mode TEXT NOT NULL CONSTRAINT event_awaits_mode_check CHECK (mode IN ('builtin', 'acp', 'external', 'ask_creator')),
                principal TEXT,
                host_binding JSONB,
                agent_id INTEGER REFERENCES $s.agents(agent_id) ON DELETE CASCADE CONSTRAINT event_awaits_agent_id_check CHECK (agent_id IS NULL OR agent_id >= 0),
                epoch BIGINT CONSTRAINT event_awaits_epoch_check CHECK (epoch IS NULL OR epoch > 0),
                ask_id BIGINT CONSTRAINT event_awaits_ask_id_check CHECK (ask_id IS NULL OR ask_id > 0),
                turn_clock BIGINT CONSTRAINT event_awaits_turn_clock_check CHECK (turn_clock IS NULL OR turn_clock > 0),
                lease_id TEXT,
                prompt_seq BIGINT CONSTRAINT event_awaits_prompt_seq_check CHECK (prompt_seq IS NULL OR prompt_seq > 0),
                call_id TEXT,
                expires_at TIMESTAMPTZ CONSTRAINT event_awaits_expires_at_check CHECK (expires_at IS NULL OR isfinite(expires_at)),
                attach_version BIGINT NOT NULL DEFAULT 0 CONSTRAINT event_awaits_attach_version_check CHECK (attach_version >= 0),
                attach_seq BIGINT NOT NULL DEFAULT 0 CONSTRAINT event_awaits_attach_seq_check CHECK (attach_seq >= 0),
                attach_claimed BOOLEAN NOT NULL DEFAULT FALSE,
                attach_handle TEXT,
                active_until TIMESTAMPTZ CONSTRAINT event_awaits_active_until_check CHECK (active_until IS NULL OR isfinite(active_until)),
                attached_until TIMESTAMPTZ CONSTRAINT event_awaits_attached_until_check CHECK (attached_until IS NULL OR isfinite(attached_until)),
                result_json TEXT,
                consumed_at TIMESTAMPTZ CONSTRAINT event_awaits_consumed_at_check CHECK (consumed_at IS NULL OR isfinite(consumed_at)),
                retain_until TIMESTAMPTZ CONSTRAINT event_awaits_retain_until_check CHECK (retain_until IS NULL OR isfinite(retain_until)),
                CONSTRAINT event_awaits_ask_creator_ask_id_check CHECK ((mode = 'ask_creator') = (ask_id IS NOT NULL)),
                CONSTRAINT event_awaits_mode_fields_check CHECK ((
                    (
                        mode = 'builtin'
                        AND principal IS NULL
                        AND host_binding IS NULL
                        AND agent_id IS NOT NULL
                        AND epoch IS NOT NULL
                        AND ask_id IS NULL
                        AND turn_clock IS NULL
                        AND lease_id IS NULL
                        AND prompt_seq IS NULL
                        AND call_id IS NOT NULL
                    ) OR (
                        mode = 'acp'
                        AND principal IS NOT NULL
                        AND host_binding IS NOT NULL
                        AND jsonb_typeof(host_binding) = 'object'
                        AND jsonb_typeof(host_binding->'invocationId') = 'string'
                        AND host_binding->>'invocationId' ~ '[^[:space:]]'
                        AND jsonb_typeof(host_binding->'attachmentGeneration') = 'number'
                        AND host_binding->>'attachmentGeneration' ~ '^[1-9][0-9]*$'
                        AND (host_binding->'attachmentGeneration') <= '9223372036854775807'::jsonb
                        AND agent_id IS NOT NULL
                        AND epoch IS NOT NULL
                        AND ask_id IS NULL
                        AND turn_clock IS NOT NULL
                        AND lease_id IS NOT NULL
                        AND prompt_seq IS NOT NULL
                        AND call_id IS NULL
                        AND expires_at IS NOT NULL
                    ) OR (
                        mode = 'external'
                        AND principal IS NOT NULL
                        AND host_binding IS NULL
                        AND agent_id IS NULL
                        AND epoch IS NULL
                        AND ask_id IS NULL
                        AND turn_clock IS NULL
                        AND lease_id IS NULL
                        AND prompt_seq IS NULL
                        AND call_id IS NULL
                    ) OR (
                        mode = 'ask_creator'
                        AND principal IS NOT NULL
                        AND host_binding IS NOT NULL
                        AND jsonb_typeof(host_binding) = 'object'
                        AND jsonb_typeof(host_binding->'invocationId') = 'string'
                        AND host_binding->>'invocationId' ~ '[^[:space:]]'
                        AND host_binding - 'invocationId' = '{}'::jsonb
                        AND agent_id IS NOT NULL
                        AND epoch IS NOT NULL
                        AND ask_id IS NOT NULL
                        AND turn_clock IS NULL
                        AND lease_id IS NULL
                        AND prompt_seq IS NULL
                        AND call_id IS NULL
                        AND expires_at IS NULL
                    )
                ) IS TRUE),
                CONSTRAINT event_awaits_attachment_check CHECK (
                    (
                        mode = 'builtin'
                        AND attach_version = 0
                        AND attach_seq = 0
                        AND NOT attach_claimed
                        AND attach_handle IS NULL
                        AND active_until IS NULL
                        AND attached_until IS NULL
                    ) OR (
                        mode <> 'builtin'
                        AND attach_seq > 0
                        AND (
                            (
                                attach_handle IS NOT NULL
                                AND attach_claimed
                                AND active_until IS NOT NULL
                                AND attached_until IS NOT NULL
                                AND attached_until > active_until
                            ) OR (
                                attach_handle IS NULL
                                AND active_until IS NULL
                                AND (
                                    (mode IN ('external', 'ask_creator') AND result_json IS NULL AND attached_until IS NOT NULL)
                                    OR (mode = 'acp' AND consumed_at IS NULL AND attached_until IS NOT NULL)
                                    OR (mode IN ('external', 'ask_creator') AND result_json IS NOT NULL)
                                    OR (mode = 'acp' AND consumed_at IS NOT NULL)
                                )
                            )
                        )
                    )
                ),
                CONSTRAINT event_awaits_retention_check CHECK (
                    (result_json IS NULL AND consumed_at IS NULL AND retain_until IS NULL)
                    OR (
                        mode IN ('external', 'ask_creator')
                        AND result_json IS NOT NULL
                        AND consumed_at IS NULL
                        AND retain_until IS NOT NULL
                    )
                    OR (
                        mode IN ('builtin', 'acp')
                        AND result_json IS NOT NULL
                        AND consumed_at IS NULL
                        AND retain_until IS NULL
                    )
                    OR (
                        mode IN ('builtin', 'acp')
                        AND result_json IS NOT NULL
                        AND consumed_at IS NOT NULL
                        AND retain_until IS NOT NULL
                        AND retain_until >= consumed_at
                    )
                )
            )
            """.trimIndent(),
        )
        add("CREATE UNIQUE INDEX idx_event_awaits_ask_creator_pending ON $s.event_awaits(agent_id, epoch, ask_id) WHERE mode = 'ask_creator' AND result_json IS NULL")
        add("CREATE INDEX idx_event_awaits_managed_pending ON $s.event_awaits(await_id) WHERE result_json IS NULL AND mode IN ('builtin', 'acp')")
        add("CREATE INDEX idx_event_awaits_managed_agent_unconsumed ON $s.event_awaits(agent_id, await_id) WHERE consumed_at IS NULL AND mode IN ('builtin', 'acp')")
        add("CREATE INDEX idx_event_awaits_managed_resolved_unconsumed ON $s.event_awaits(await_id) WHERE result_json IS NOT NULL AND consumed_at IS NULL AND mode IN ('builtin', 'acp')")
        add("CREATE INDEX idx_event_awaits_attached_until ON $s.event_awaits(attached_until) WHERE attached_until IS NOT NULL")
        add("CREATE INDEX idx_event_awaits_retain_until ON $s.event_awaits(retain_until) WHERE retain_until IS NOT NULL")
        add(
            """
            CREATE TABLE $s.event_interests (
                event_id TEXT COLLATE "C" NOT NULL REFERENCES $s.dynamic_events(event_id) ON DELETE RESTRICT,
                owner_agent_id INTEGER REFERENCES $s.agents(agent_id) ON DELETE CASCADE,
                await_id BIGINT REFERENCES $s.event_awaits(await_id) ON DELETE CASCADE,
                owner_epoch BIGINT CONSTRAINT event_interests_owner_epoch_check CHECK (owner_epoch IS NULL OR owner_epoch > 0),
                position INTEGER CONSTRAINT event_interests_position_check CHECK (position IS NULL OR position >= 0),
                CONSTRAINT event_interests_kind_check CHECK (num_nonnulls(owner_agent_id, await_id) = 1),
                CONSTRAINT event_interests_shape_check CHECK (
                    (
                        owner_agent_id IS NOT NULL
                        AND position IS NULL
                        AND NOT starts_with(event_id, 'await:')
                    ) OR (
                        await_id IS NOT NULL
                        AND owner_epoch IS NULL
                        AND position IS NOT NULL
                        AND (
                            (position = 0 AND event_id = ('await:' || await_id::text || ':timeout'))
                            OR (position > 0 AND NOT starts_with(event_id, 'await:'))
                        )
                    )
                ),
                CONSTRAINT event_interests_await_position_unique UNIQUE (await_id, position),
                CONSTRAINT event_interests_target_unique UNIQUE NULLS NOT DISTINCT (event_id, owner_agent_id, await_id)
            )
            """.trimIndent(),
        )
        add("CREATE INDEX idx_event_interests_owner ON $s.event_interests(owner_agent_id, event_id) WHERE owner_agent_id IS NOT NULL")
        add("CREATE INDEX idx_event_interests_wait_event ON $s.event_interests(event_id, await_id) WHERE await_id IS NOT NULL")
        add(
            """
            CREATE TABLE $s.pg_wakeup_outbox (
                id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
                agent_id INTEGER NOT NULL REFERENCES $s.agents(agent_id) ON DELETE CASCADE,
                command_id TEXT NOT NULL,
                payload_json TEXT NOT NULL,
                event_id TEXT COLLATE "C" REFERENCES $s.dynamic_events(event_id) ON DELETE RESTRICT,
                claim_token TEXT,
                claim_until TIMESTAMPTZ CONSTRAINT pg_wakeup_outbox_claim_until_check CHECK (claim_until IS NULL OR isfinite(claim_until)),
                attempts INTEGER NOT NULL DEFAULT 0 CONSTRAINT pg_wakeup_outbox_attempts_check CHECK (attempts >= 0),
                next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT statement_timestamp() CONSTRAINT pg_wakeup_outbox_next_attempt_check CHECK (isfinite(next_attempt_at)),
                not_after_ms BIGINT CONSTRAINT pg_wakeup_outbox_not_after_ms_check CHECK (not_after_ms IS NULL OR not_after_ms > 0),
                dedup_evidence_valid_until_ms BIGINT CONSTRAINT pg_wakeup_outbox_dedup_evidence_valid_until_ms_check CHECK (dedup_evidence_valid_until_ms IS NULL OR dedup_evidence_valid_until_ms > 0),
                dead_letter_error TEXT,
                created_at TIMESTAMPTZ NOT NULL,
                UNIQUE (agent_id, command_id),
                CONSTRAINT pg_wakeup_outbox_claim_check CHECK ((claim_token IS NULL) = (claim_until IS NULL))
            )
            """.trimIndent(),
        )
        add("CREATE INDEX idx_wakeup_event ON $s.pg_wakeup_outbox(event_id)")
        add("CREATE INDEX idx_pg_wakeup_outbox_live_head ON $s.pg_wakeup_outbox(agent_id, id) WHERE dead_letter_error IS NULL")
        add("CREATE INDEX idx_pg_wakeup_outbox_dead_letter ON $s.pg_wakeup_outbox(id) WHERE dead_letter_error IS NOT NULL")
        val frontierDdl = checkNotNull(PostgresSchemaCatalog::class.java.getResource("/agent-history-frontier-v15.sql")).readText()
        add("SET LOCAL search_path TO $s, pg_catalog, pg_temp;\n$frontierDdl")
        add(
            """
            CREATE VIEW $s.session_catalog_view AS
            SELECT a.agent_id AS root_agent_id,
                   a.cwd_environment,
                   a.cwd_path,
                   a.provider_config,
                   a.name,
                   a.archived_at,
                   lower(split_part(a.session_type, '.', 2)) AS session_lifecycle,
                   ($s.agent_history_frontier(a.agent_id) = 'error') AS frontier_is_error,
                   a.created_at,
                   a.updated_at,
                   a.session_type
            FROM $s.agents a CROSS JOIN (SELECT 1) AS read_only
            WHERE a.parent_agent_id IS NULL
            """.trimIndent(),
        )
        val commitPrivacyDdl = checkNotNull(
            PostgresSchemaCatalog::class.java.getResource("/agent-commits-private-payload.sql"),
        ).readText()
        add("SET LOCAL search_path TO $s, pg_catalog, pg_temp;\n$commitPrivacyDdl")
        val cloudDdl = checkNotNull(PostgresSchemaCatalog::class.java.getResource("/cloud-v11.sql")).readText()
        add("SET LOCAL search_path TO $s, pg_temp;\n$cloudDdl")
        add("REVOKE ALL PRIVILEGES ON TABLE $privateTableList FROM PUBLIC")
        add("REVOKE ALL PRIVILEGES ON TABLE ${PublicReadOnlyRelations.joinToString { "$s.${quotePostgresIdentifier(it)}" }} FROM PUBLIC")
        add("REVOKE ALL PRIVILEGES ON ALL SEQUENCES IN SCHEMA $s FROM PUBLIC")
    }
}

internal fun quotePostgresIdentifier(identifier: String): String {
    require(identifier.isNotBlank()) { "PostgreSQL identifier must not be blank." }
    require('\u0000' !in identifier) { "PostgreSQL identifier must not contain NUL bytes." }
    return "\"" + identifier.replace("\"", "\"\"") + "\""
}

/** Target PostgreSQL schema version for the Cloud JVM Backend store. */
public const val PostgresSchemaVersion: Int = 17

/** Creates the core schema on a fresh schema; refuses to overwrite existing Kodex relations. */
public fun initializeKodexPostgresSchema(database: PostgresDatabase) {
    database.transaction {
        ensureCoreSchema(connection.connection as Connection, database.config.schema, initializeOnly = true)
    }
}

/** Initializes a fresh core schema or validates the existing layout without migrating it. */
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
        val ddl = coreDdlForSchema(catalog.schema)
        connection.createStatement().use { stmt -> ddl.forEach { stmt.execute(it) } }
        catalog = PostgresSchemaCatalog(connection, catalog.schema)
    }
    requireCoreSchema(connection, catalog)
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
        "revert_clock:int8!", "turn_clock:int8!",
        "cwd_environment:text!", "cwd_path:text!", "provider_config:jsonb!",
        "ask_clock:int8!", "terminal_session_clock:int8!",
    )
    requireTable(
        "agent_commits",
        "id:int8!", "agent_id:int4!", "commit_index:int4!", "ordinal:int4!",
        "type:text!", "created_at:timestamptz!", "payload_json:text!", "source_event_id:text",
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
    requireNoCycleBigIntSequence("event_await_id_seq")
    requireTable(
        "schedules", "schedule_id:int8!", "root_agent_id:int4!", "description:text!", "created_at:timestamptz!",
        "message:text!", "enabled:bool!", "trigger_kind:text!", "trigger_at:timestamptz", "cron:text", "zone_id:text", "fire_seq:int8!",
    )
    requireTable("dynamic_events", "event_id:text!", "payload_json:text", "occurred_at:timestamptz", "deadline:timestamptz")
    requireTable(
        "event_awaits",
        "await_id:int8!", "mode:text!", "principal:text", "host_binding:jsonb",
        "agent_id:int4", "epoch:int8", "ask_id:int8", "turn_clock:int8", "lease_id:text",
        "prompt_seq:int8", "call_id:text", "expires_at:timestamptz",
        "attach_version:int8!", "attach_seq:int8!", "attach_claimed:bool!", "attach_handle:text",
        "active_until:timestamptz", "attached_until:timestamptz",
        "result_json:text", "consumed_at:timestamptz", "retain_until:timestamptz",
    )
    requireTable(
        "event_interests",
        "event_id:text!", "owner_agent_id:int4", "await_id:int8", "owner_epoch:int8", "position:int4",
    )
    requireTable(
        "pg_wakeup_outbox",
        "id:int8!", "agent_id:int4!", "command_id:text!", "payload_json:text!", "event_id:text",
        "claim_token:text", "claim_until:timestamptz", "attempts:int4!",
        "next_attempt_at:timestamptz!", "not_after_ms:int8", "dedup_evidence_valid_until_ms:int8",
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
        "agent_id:int4", "commit_index:int4", "type:text", "created_at:timestamptz",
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
                "PostgreSQL agent commit privacy is missing. Run the v12-to-v13 maintenance migration."
            }
        }
    }
    requireCompression("agent_commits", "payload_json", "l")

    requireConstraint("agents", "PRIMARY KEY (agent_id)")
    requireConstraint("agents", "FOREIGN KEY (parent_agent_id) REFERENCES agents(agent_id) ON DELETE CASCADE")
    requireCheck("agents", "agents_session_type_check", listOf("Subagent", "Root.Active", "Root.Scheduled", "Root.Archived", "parent_agent_id", "archived_at"))
    requireCheck("agents", "agents_ask_clock_check")
    requireCheck("agents", "agents_terminal_session_clock_check")
    requireCheck("agents", "agents_revert_clock_check")
    rejectConstraint("agents", "agents_turn_barrier_check")
    requireCheck("agents", "agents_turn_clock_check")
    requireCheck("agents", "agents_cwd_environment_check")
    requireCheck("agents", "agents_cwd_path_check")
    requireCheck("agents", "agents_provider_config_check", listOf("'responses'", "'acp'", "'gemini_interactions'", "'model'"))
    requireCheck("agent_commits", "agent_commits_responses_provider_id_check")
    requireConstraint("agent_commits", "PRIMARY KEY (id)")
    requireConstraint("agent_commits", "UNIQUE (agent_id, commit_index, ordinal)")
    requireConstraint("agent_commits", "FOREIGN KEY (agent_id) REFERENCES agents(agent_id) ON DELETE CASCADE")
    rejectConstraint("agent_commits", "agent_commits_type_check")
    requireConstraint("acp_client_configs", "PRIMARY KEY (config_id)")
    requireConstraint("scheduled_jobs", "PRIMARY KEY (kind, job_key)")
    requireConstraint("schedules", "PRIMARY KEY (schedule_id)")
    requireConstraint("schedules", "FOREIGN KEY (root_agent_id) REFERENCES agents(agent_id) ON DELETE CASCADE")
    requireCheck("schedules", "schedules_schedule_id_check")
    requireCheck("schedules", "schedules_trigger_kind_check", listOf("trigger_kind", "'one_shot'", "'cron'"))
    requireCheck("schedules", "schedules_fire_seq_check", listOf("fire_seq", ">= 0"))
    requireCheck("schedules", "schedules_trigger_shape_check", listOf("trigger_kind", "isfinite(trigger_at)", "cron", "zone_id"))
    requireConstraint("dynamic_events", "PRIMARY KEY (event_id)")
    requireCheck("dynamic_events", "dynamic_events_shape_check")
    requireConstraint("event_awaits", "PRIMARY KEY (await_id)")
    requireConstraint("event_awaits", "FOREIGN KEY (agent_id) REFERENCES agents(agent_id) ON DELETE CASCADE")
    requireCheck("event_awaits", "event_awaits_mode_check")
    requireCheck("event_awaits", "event_awaits_ask_creator_ask_id_check")
    requireCheck("event_awaits", "event_awaits_mode_fields_check")
    requireCheck("event_awaits", "event_awaits_attachment_check")
    requireCheck("event_awaits", "event_awaits_retention_check")
    requireConstraint("event_interests", "FOREIGN KEY (event_id) REFERENCES dynamic_events(event_id) ON DELETE RESTRICT")
    requireConstraint("event_interests", "FOREIGN KEY (owner_agent_id) REFERENCES agents(agent_id) ON DELETE CASCADE")
    requireConstraint("event_interests", "FOREIGN KEY (await_id) REFERENCES event_awaits(await_id) ON DELETE CASCADE")
    requireCheck("event_interests", "event_interests_kind_check")
    requireCheck("event_interests", "event_interests_shape_check")
    requireConstraint("event_interests", "UNIQUE (await_id, \"position\")", "event_interests_await_position_unique")
    requireConstraint("event_interests", "UNIQUE NULLS NOT DISTINCT (event_id, owner_agent_id, await_id)", "event_interests_target_unique")
    requireConstraint("pg_wakeup_outbox", "PRIMARY KEY (id)")
    requireConstraint("pg_wakeup_outbox", "FOREIGN KEY (agent_id) REFERENCES agents(agent_id) ON DELETE CASCADE")
    requireConstraint("pg_wakeup_outbox", "FOREIGN KEY (event_id) REFERENCES dynamic_events(event_id) ON DELETE RESTRICT")
    requireConstraint("pg_wakeup_outbox", "UNIQUE (agent_id, command_id)")
    requireCheck("pg_wakeup_outbox", "pg_wakeup_outbox_claim_check")

    requireIndexes(
        "agents",
        "idx_agents_parent", "idx_agents_unarchived_updated", "idx_agents_roots", "idx_agents_roots_cwd",
        "idx_agents_acp_client_config", "idx_agents_responses_provider",
    )
    rejectIndex("agents", "idx_agents_roots_completion")
    rejectIndex("agents", "idx_agents_unclosed_turn")
    requireIndexes("agent_commits", "idx_agent_commits_agent_type_index")
    requireUniqueIndex("agent_commits", "idx_agent_commits_source_event", listOf("source_event_id IS NOT NULL"))
    requireIndexes("acp_client_configs", "idx_acp_client_configs_env")
    requireIndexes("scheduled_jobs", "idx_jobs_due", "idx_jobs_expired", "idx_jobs_dead")
    requireIndexes("schedules", "idx_schedules_root_agent_id")
    rejectIndex("schedules", "idx_schedules_trigger_at")
    requireIndexes("dynamic_events", "idx_dynamic_events_gc", "idx_terminal_preparing")
    requireUniqueIndex("event_awaits", "idx_event_awaits_ask_creator_pending", listOf("ask_creator", "result_json IS NULL"))
    requireIndexes(
        "event_awaits",
        "idx_event_awaits_managed_pending",
        "idx_event_awaits_managed_agent_unconsumed",
        "idx_event_awaits_managed_resolved_unconsumed",
        "idx_event_awaits_attached_until",
        "idx_event_awaits_retain_until",
    )
    requireIndexes("event_interests", "idx_event_interests_owner", "idx_event_interests_wait_event")
    requireIndexes("pg_wakeup_outbox", "idx_wakeup_event", "idx_pg_wakeup_outbox_live_head", "idx_pg_wakeup_outbox_dead_letter")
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

        for (privRel in CorePrivateTables + "schema_version") {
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
