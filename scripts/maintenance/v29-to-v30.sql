-- PostgreSQL 17, offline only, as schema owner.
-- Run with:
--   psql "$OWNER_DSN" -X -v ON_ERROR_STOP=1 -1 \
--     -v target_schema=... -v app_role=... -v read_only_role=... \
--     [-v login_map_json='[...]'] [-v lock_timeout='30s'] [-v statement_timeout='420s'] \
--     -f scripts/maintenance/v29-to-v30.sql
-- See v29-to-v30.md. Preserves FORCE RLS, grants, FKs, catalog projections, admin tables,
-- and frozen outcomes. Re-running on v30 is verify-only.
\set ON_ERROR_STOP on
-- A transaction-local marker survives the first statement only under psql -1 (or an outer BEGIN).
SELECT pg_catalog.set_config('kodex_v30.outer_tx', 'yes', true) AS marker \gset
SELECT pg_catalog.current_setting('kodex_v30.outer_tx', true) IS DISTINCT FROM 'yes' AS standalone \gset
\if :standalone
    BEGIN;
\endif

\if :{?target_schema}
\else
    SELECT pg_catalog.current_schema() AS target_schema \gset
\endif
\if :{?app_role}
\else
    SELECT coalesce(pg_catalog.to_regrole('kodex_app')::text, '') AS app_role \gset
\endif
\if :{?read_only_role}
\else
    \set read_only_role ''
\endif
\if :{?login_map_json}
\else
    \set login_map_json ''
\endif
\if :{?lock_timeout}
\else
    \set lock_timeout '30s'
\endif
\if :{?statement_timeout}
\else
    \set statement_timeout '420s'
\endif

SET LOCAL search_path = pg_catalog, pg_temp;
SET LOCAL row_security = on;

SELECT pg_catalog.set_config('kodex_v30.target_schema', :'target_schema', true) AS cfg_schema,
       pg_catalog.set_config('kodex_v30.app_role', :'app_role', true) AS cfg_app,
       pg_catalog.set_config('kodex_v30.read_only_role', :'read_only_role', true) AS cfg_ro,
       pg_catalog.set_config('kodex_v30.login_map_json', :'login_map_json', true) AS cfg_map,
       pg_catalog.set_config('kodex_v29.app_role', :'app_role', true) AS cfg_v29_app,
       pg_catalog.set_config('kodex_v29.ro_role', :'read_only_role', true) AS cfg_v29_ro,
       pg_catalog.set_config('lock_timeout', :'lock_timeout', true) AS cfg_lock_timeout,
       pg_catalog.set_config('statement_timeout', :'statement_timeout', true) AS cfg_stmt_timeout \gset

DO $preflight_env$
DECLARE
    v_schema TEXT := nullif(pg_catalog.current_setting('kodex_v30.target_schema', true), '');
    v_app TEXT := nullif(pg_catalog.current_setting('kodex_v30.app_role', true), '');
    v_ro TEXT := nullif(pg_catalog.current_setting('kodex_v30.read_only_role', true), '');
    v_ns OID;
    v_ns_owner OID;
    v_bad_grantee TEXT;
BEGIN
    IF pg_catalog.current_setting('standard_conforming_strings') IS DISTINCT FROM 'on' THEN
        RAISE EXCEPTION 'Migration requires standard_conforming_strings = on';
    END IF;
    IF pg_catalog.current_setting('transaction_isolation') IS DISTINCT FROM 'read committed' THEN
        RAISE EXCEPTION 'Migration requires READ COMMITTED isolation';
    END IF;
    IF pg_catalog.current_setting('transaction_read_only') IS DISTINCT FROM 'off' THEN
        RAISE EXCEPTION 'Migration requires a read-write session';
    END IF;
    IF pg_catalog.current_setting('lock_timeout') IN ('', '0') THEN
        RAISE EXCEPTION 'Migration requires a finite positive lock_timeout';
    END IF;
    IF pg_catalog.current_setting('statement_timeout') IN ('', '0') THEN
        RAISE EXCEPTION 'Migration requires a finite positive statement_timeout';
    END IF;
    IF pg_catalog.current_setting('row_security') IS DISTINCT FROM 'on' THEN
        RAISE EXCEPTION 'Migration requires row_security = on';
    END IF;
    IF v_schema IS NULL OR pg_catalog.btrim(v_schema) = ''
       OR v_schema LIKE 'pg\_%' OR v_schema = 'information_schema' THEN
        RAISE EXCEPTION 'Invalid target_schema';
    END IF;
    SELECT n.oid, n.nspowner INTO v_ns, v_ns_owner
    FROM pg_catalog.pg_namespace n
    WHERE n.nspname = v_schema;
    IF v_ns IS NULL THEN
        RAISE EXCEPTION 'Target schema does not exist';
    END IF;
    SELECT CASE WHEN a.grantee = 0 THEN 'PUBLIC' ELSE coalesce(r.rolname, 'unknown') END
    INTO v_bad_grantee
    FROM pg_catalog.pg_namespace n
    CROSS JOIN LATERAL pg_catalog.aclexplode(n.nspacl) a
    LEFT JOIN pg_catalog.pg_roles r ON r.oid = a.grantee
    WHERE n.oid = v_ns
      AND a.privilege_type = 'CREATE'
      AND (
          a.grantee = 0
          OR (NOT coalesce(r.rolsuper, FALSE)
              AND NOT pg_catalog.pg_has_role(a.grantee, v_ns_owner, 'USAGE'))
      )
    LIMIT 1;
    IF v_bad_grantee IS NOT NULL THEN
        RAISE EXCEPTION 'Untrusted role holds CREATE on target schema';
    END IF;
    PERFORM pg_catalog.set_config('search_path', pg_catalog.format('%I, pg_catalog, pg_temp', v_schema), true);
    IF pg_catalog.current_schema() IS DISTINCT FROM v_schema
       OR EXISTS (
           SELECT FROM pg_catalog.unnest(pg_catalog.current_schemas(true)) WITH ORDINALITY AS s(name, ord)
           WHERE (s.ord = 1 AND s.name IS DISTINCT FROM v_schema)
              OR (s.name IS DISTINCT FROM v_schema
                  AND s.name IS DISTINCT FROM 'pg_catalog'
                  AND s.name NOT LIKE 'pg\_temp%')
       ) THEN
        RAISE EXCEPTION 'Untrusted search_path for target schema';
    END IF;
    IF v_app IS NOT NULL THEN
        IF pg_catalog.to_regrole(v_app) IS NULL THEN
            RAISE EXCEPTION 'Configured app_role does not exist';
        END IF;
        IF v_app IN ('public', 'kodex_sql_ro') OR (v_ro IS NOT NULL AND v_app = v_ro) THEN
            RAISE EXCEPTION 'Invalid app_role';
        END IF;
    END IF;
    IF v_ro IS NOT NULL AND pg_catalog.to_regrole(v_ro) IS NULL THEN
        RAISE EXCEPTION 'Configured read_only_role does not exist';
    END IF;
END
$preflight_env$;

LOCK TABLE ONLY :"target_schema".schema_version IN ACCESS EXCLUSIVE MODE;

DO $check_version$
DECLARE
    v_ns OID := (SELECT oid FROM pg_catalog.pg_namespace WHERE nspname = pg_catalog.current_schema());
    v_actual JSONB;
    v_prior INTEGER;
BEGIN
    IF NOT EXISTS (
        SELECT FROM pg_catalog.pg_class c
        WHERE c.relnamespace = v_ns AND c.relname = 'schema_version'
          AND c.relkind = 'r' AND c.relpersistence = 'p'
          AND NOT c.relrowsecurity
          AND c.relowner = current_user::regrole
          AND NOT EXISTS (SELECT FROM pg_catalog.pg_inherits i WHERE i.inhrelid = c.oid OR i.inhparent = c.oid)
    ) THEN
        RAISE EXCEPTION 'Expected owner-controlled ordinary schema_version table';
    END IF;
    SELECT pg_catalog.jsonb_object_agg(a.attname, t.typname::text || CASE WHEN a.attnotnull THEN '!' ELSE '' END)
    INTO v_actual
    FROM pg_catalog.pg_attribute a
    JOIN pg_catalog.pg_type t ON t.oid = a.atttypid
    WHERE a.attrelid = 'schema_version'::regclass AND a.attnum > 0 AND NOT a.attisdropped;
    IF v_actual IS DISTINCT FROM '{"singleton":"bool!","version":"int4!"}'::jsonb
       OR (SELECT count(*) FROM schema_version) <> 1
       OR NOT EXISTS (
           SELECT FROM pg_catalog.pg_constraint k
           WHERE k.conrelid = 'schema_version'::regclass AND k.convalidated AND k.contype = 'p'
             AND pg_catalog.pg_get_constraintdef(k.oid) = 'PRIMARY KEY (singleton)'
       )
       OR NOT EXISTS (
           SELECT FROM pg_catalog.pg_constraint k
           WHERE k.conrelid = 'schema_version'::regclass AND k.convalidated AND k.contype = 'c'
             AND pg_catalog.pg_get_constraintdef(k.oid) = 'CHECK (singleton)'
       ) THEN
        RAISE EXCEPTION 'Invalid schema_version shape, constraints or row count';
    END IF;
    SELECT version INTO STRICT v_prior FROM schema_version WHERE singleton IS TRUE;
    IF v_prior NOT IN (29, 30) THEN
        RAISE EXCEPTION 'Expected schema v29 (upgrade) or v30 (verify only); found v%', v_prior;
    END IF;
    PERFORM pg_catalog.set_config('kodex_v30.prior_version', v_prior::text, true);
END
$check_version$;

SELECT version = 29 AS upgrade FROM schema_version \gset

-- Deterministic table locking across all 30 mandatory relations (plus optional subagent_directory).
\if :upgrade
    LOCK TABLE ONLY
        :"target_schema".acp_client_configs,
        :"target_schema".agents,
        :"target_schema".catalog_owner_revision,
        :"target_schema".cloud_browser_sessions,
        :"target_schema".cloud_device_auth,
        :"target_schema".cloud_device_tokens,
        :"target_schema".cloud_environments,
        :"target_schema".cloud_mcp_servers,
        :"target_schema".cloud_oauth_attempts,
        :"target_schema".cloud_passkey_challenges,
        :"target_schema".cloud_providers,
        :"target_schema".cloud_webauthn_credentials,
        :"target_schema".pending_events,
        :"target_schema".tenant_invitations,
        :"target_schema".tenant_shared_settings,
        :"target_schema".tenants,
        :"target_schema".user_notification_hooks,
        :"target_schema".user_shared_settings,
        :"target_schema".user_web_push_subscriptions,
        :"target_schema".users
    IN ACCESS EXCLUSIVE MODE;
    LOCK TABLE ONLY
        :"target_schema".agent_commits,
        :"target_schema".agent_frozen_outcomes,
        :"target_schema".cloud_admin_audit_logs,
        :"target_schema".cloud_backend_metadata,
        :"target_schema".cloud_environment_shells,
        :"target_schema".cloud_system_policy,
        :"target_schema".pg_wakeup_outbox,
        :"target_schema".scheduled_jobs,
        :"target_schema".schedules
    IN SHARE MODE;
\else
    LOCK TABLE ONLY
        :"target_schema".acp_client_configs,
        :"target_schema".agent_commits,
        :"target_schema".agent_frozen_outcomes,
        :"target_schema".agents,
        :"target_schema".catalog_owner_revision,
        :"target_schema".cloud_admin_audit_logs,
        :"target_schema".cloud_backend_metadata,
        :"target_schema".cloud_browser_sessions,
        :"target_schema".cloud_device_auth,
        :"target_schema".cloud_device_tokens,
        :"target_schema".cloud_environment_shells,
        :"target_schema".cloud_environments,
        :"target_schema".cloud_mcp_servers,
        :"target_schema".cloud_oauth_attempts,
        :"target_schema".cloud_passkey_challenges,
        :"target_schema".cloud_providers,
        :"target_schema".cloud_system_policy,
        :"target_schema".cloud_webauthn_credentials,
        :"target_schema".pending_events,
        :"target_schema".pg_wakeup_outbox,
        :"target_schema".scheduled_jobs,
        :"target_schema".schedules,
        :"target_schema".tenant_invitations,
        :"target_schema".tenant_shared_settings,
        :"target_schema".tenants,
        :"target_schema".user_notification_hooks,
        :"target_schema".user_shared_settings,
        :"target_schema".user_web_push_subscriptions,
        :"target_schema".users
    IN SHARE MODE;
\endif

DO $lock_optional_dir$
DECLARE
    v_ns OID := (SELECT oid FROM pg_catalog.pg_namespace WHERE nspname = pg_catalog.current_schema());
BEGIN
    IF EXISTS (SELECT FROM pg_catalog.pg_class c WHERE c.relnamespace = v_ns AND c.relname = 'subagent_directory') THEN
        IF NOT EXISTS (
            SELECT FROM pg_catalog.pg_class c
            WHERE c.relnamespace = v_ns AND c.relname = 'subagent_directory'
              AND c.relkind = 'r' AND c.relpersistence = 'p'
              AND NOT c.relrowsecurity
              AND c.relowner = current_user::regrole
              AND NOT EXISTS (SELECT FROM pg_catalog.pg_inherits i WHERE i.inhrelid = c.oid OR i.inhparent = c.oid)
        ) THEN
            RAISE EXCEPTION 'Invalid optional subagent_directory relation';
        END IF;
        EXECUTE pg_catalog.format('LOCK TABLE ONLY %I.subagent_directory IN SHARE MODE', pg_catalog.current_schema());
    END IF;
END
$lock_optional_dir$;

-- Reuse canonical v29 isolation (schema trust, FORCE RLS, 9 exact policies, 2 views, 3 history functions)
-- and v29 verification (pending_events.terminal_environment_id, agent_frozen_outcomes, v29 functions & grants).
\ir ../../backend/persistence/src/main/resources/cloud-v29-isolation.sql
\ir ../../backend/persistence/src/main/resources/cloud-v29-verify.sql

CREATE TEMP TABLE v30_identity_fks (
    relname TEXT NOT NULL,
    conname TEXT NOT NULL,
    condef TEXT NOT NULL
) ON COMMIT DROP;

CREATE TEMP TABLE v30_paused_triggers (
    relname TEXT NOT NULL,
    tgname TEXT NOT NULL,
    tgenabled "char" NOT NULL
) ON COMMIT DROP;

DO $verify_structure_and_stage$
DECLARE
    v_schema TEXT := pg_catalog.current_schema();
    v_ns OID := (SELECT oid FROM pg_catalog.pg_namespace WHERE nspname = v_schema);
    v_prior INTEGER := pg_catalog.current_setting('kodex_v30.prior_version')::integer;
    v_app TEXT := nullif(pg_catalog.current_setting('kodex_v30.app_role', true), '');
    v_writer TEXT := coalesce(v_app, current_user);
    v_ro TEXT := nullif(pg_catalog.current_setting('kodex_v30.read_only_role', true), '');
    v_db_oid OID := (SELECT oid FROM pg_catalog.pg_database WHERE datname = pg_catalog.current_database());
    v_all_tables TEXT[] := ARRAY[
        'schema_version', 'tenants', 'users', 'tenant_invitations',
        'tenant_shared_settings', 'user_shared_settings', 'user_notification_hooks',
        'cloud_webauthn_credentials', 'cloud_browser_sessions', 'user_web_push_subscriptions',
        'cloud_device_tokens', 'cloud_device_auth', 'cloud_passkey_challenges',
        'cloud_providers', 'cloud_environments', 'cloud_environment_shells',
        'cloud_oauth_attempts', 'cloud_mcp_servers', 'acp_client_configs',
        'agents', 'agent_commits', 'agent_frozen_outcomes', 'pending_events',
        'pg_wakeup_outbox', 'schedules', 'scheduled_jobs', 'cloud_backend_metadata',
        'catalog_owner_revision', 'cloud_admin_audit_logs', 'cloud_system_policy'
    ];
    v_rls_tables TEXT[] := ARRAY['agents', 'agent_commits', 'schedules', 'acp_client_configs'];
    v_identity_tables TEXT[] := ARRAY[
        'tenants', 'users', 'tenant_invitations',
        'tenant_shared_settings', 'user_shared_settings', 'user_notification_hooks',
        'cloud_webauthn_credentials', 'cloud_browser_sessions', 'user_web_push_subscriptions',
        'cloud_device_tokens', 'cloud_device_auth', 'cloud_passkey_challenges',
        'cloud_providers', 'cloud_environments', 'cloud_oauth_attempts',
        'cloud_mcp_servers', 'acp_client_configs', 'agents', 'pending_events',
        'catalog_owner_revision'
    ];
    v_private_tables TEXT[] := ARRAY[
        'schema_version', 'tenants', 'users', 'tenant_invitations',
        'tenant_shared_settings', 'user_shared_settings', 'user_notification_hooks',
        'cloud_mcp_servers', 'cloud_backend_metadata', 'cloud_environments',
        'cloud_environment_shells', 'cloud_device_tokens', 'cloud_browser_sessions',
        'user_web_push_subscriptions', 'cloud_webauthn_credentials', 'cloud_providers',
        'cloud_oauth_attempts', 'cloud_device_auth', 'cloud_passkey_challenges',
        'cloud_admin_audit_logs', 'cloud_system_policy', 'scheduled_jobs',
        'pending_events', 'schedules', 'pg_wakeup_outbox', 'catalog_owner_revision',
        'agent_frozen_outcomes'
    ];
    v_readable_rels TEXT[] := ARRAY[
        'agents', 'agent_commits', 'acp_client_configs',
        'session_catalog_view', 'agent_timeline_preview_view'
    ];
    v_writable_tables TEXT[] := ARRAY[
        'tenants', 'users', 'tenant_invitations',
        'tenant_shared_settings', 'user_shared_settings', 'user_notification_hooks',
        'cloud_mcp_servers', 'cloud_backend_metadata', 'cloud_environments',
        'cloud_environment_shells', 'cloud_device_tokens', 'cloud_browser_sessions',
        'user_web_push_subscriptions', 'cloud_webauthn_credentials', 'cloud_providers',
        'cloud_oauth_attempts', 'cloud_device_auth', 'cloud_passkey_challenges',
        'scheduled_jobs', 'pending_events', 'pg_wakeup_outbox'
    ];
    v_catalog_funcs TEXT[] := ARRAY[
        'bump_catalog_owner_revision(text,text)',
        'init_catalog_owner_revision()',
        'record_agent_catalog_change()',
        'record_agent_catalog_delete()'
    ];
    v_expected_shapes JSONB := $shapes${
        "tenants": {"tenant_id":"text!","name":"text!","created_at":"timestamptz!","updated_at":"timestamptz!","deleting_at":"timestamptz"},
        "tenant_invitations": {"invite_id":"text!","tenant_id":"text!","role":"text!","token_hash":"text!","invited_by":"text","expires_at":"timestamptz!","accepted_at":"timestamptz","accepted_user_id":"text","created_at":"timestamptz!"},
        "tenant_shared_settings": {"tenant_id":"text!","settings_json":"jsonb!","context_dirs_json":"jsonb!","revision":"int8!","updated_at":"timestamptz!"},
        "user_shared_settings": {"user_id":"text!","settings_json":"jsonb!","rejected_tenant_context_dirs_json":"jsonb!","custom_context_dirs_json":"jsonb!","revision":"int8!","updated_at":"timestamptz!"},
        "user_notification_hooks": {"hook_id":"text!","user_id":"text!","kind":"text!","name":"text!","environment_id":"text!","command":"text!","enabled":"bool!","created_at":"timestamptz!","updated_at":"timestamptz!"},
        "cloud_webauthn_credentials": {"user_id":"text!","user_handle":"bytea!","credential_id":"text!","label":"text!","public_key_cose":"bytea!","sign_count":"int8!","transports_json":"text!","aaguid":"text","created_at":"timestamptz!","last_used_at":"timestamptz"},
        "cloud_browser_sessions": {"user_id":"text!","session_id_hash":"text!","token_id":"text","auth_method":"text!","created_at":"timestamptz!","expires_at":"timestamptz!","revoked_at":"timestamptz","last_seen_at":"timestamptz"},
        "user_web_push_subscriptions": {"user_id":"text!","binding_id":"text!","session_id_hash":"text!","scope_url":"text!","endpoint":"text","p256dh":"text","auth_secret":"text","enabled":"bool!","version":"int8!","created_at":"timestamptz!","updated_at":"timestamptz!"},
        "cloud_device_tokens": {"user_id":"text","token_id":"text!","label":"text!","token_hash":"text!","role":"text!","bound_environment_id":"text","created_at":"timestamptz!","expires_at":"timestamptz","revoked_at":"timestamptz","last_used_at":"timestamptz"},
        "cloud_device_auth": {"approved_user_id":"text","target_owner_kind":"text","device_code_hash":"text!","user_code":"text!","source":"text!","target_json":"text!","status":"text!","interval_seconds":"int4!","expires_at":"timestamptz!","next_poll_at":"timestamptz"},
        "cloud_passkey_challenges": {"user_id":"text","challenge":"text!","purpose":"text!","payload_json":"text!","expires_at":"timestamptz!"},
        "cloud_providers": {"owner_kind":"text!","tenant_id":"text","user_id":"text","id":"text!","label":"text!","protocol":"text!","capabilities_json":"text!","compaction_strategy_json":"text!","base_url":"text","api_key":"text","gemini_store":"bool","image_model":"text","extra_models_json":"text!","model_overrides_json":"text!","account_id":"text","email":"text","subscription_plan":"text","access_token":"text","refresh_token":"text","id_token":"text","expires_at":"timestamptz","last_refresh_at":"timestamptz","health":"text!","last_error":"text","created_at":"timestamptz!","updated_at":"timestamptz!"},
        "cloud_environments": {"owner_kind":"text!","tenant_id":"text!","user_id":"text","environment_id":"text!","display_name":"text!","custom_display_name":"text","os_platform":"text!","hostname":"text!","auto_detected_shells_json":"text!","host_default_shell":"text","revoked_at":"timestamptz","last_heartbeat_at":"timestamptz","created_at":"timestamptz!","next_connection_generation":"int8!"},
        "cloud_environment_shells": {"environment_id":"text!","name":"text!","base_shell":"text!","script":"text!","description":"text!","created_at":"timestamptz!","updated_at":"timestamptz!"},
        "cloud_oauth_attempts": {"owner_kind":"text!","tenant_id":"text!","user_id":"text","attempt_id":"text!","state":"text","target_json":"text!","context_json":"text!","status":"text!","result_json":"text","next_poll_at":"timestamptz","expires_at":"timestamptz!","updated_at":"timestamptz!"},
        "cloud_mcp_servers": {"owner_kind":"text!","tenant_id":"text!","user_id":"text","server_id":"text!","name":"text!","config_json":"jsonb!","oauth_state_json":"jsonb","generation":"int8!","created_at":"timestamptz!","updated_at":"timestamptz!","http_epoch":"int8!"},
        "acp_client_configs": {"config_id":"text!","name":"text!","environment_id":"text!","command":"text!","owner_kind":"text!","tenant_id":"text!","user_id":"text","args_json":"text!","defaults_json":"text!","cached_config_options_json":"text!","updated_at":"timestamptz!"},
        "agents": {"agent_id":"int4!","parent_agent_id":"int4","session_type":"text!","name":"text","tenant_id":"text!","owner_user_id":"text!","created_at":"timestamptz","updated_at":"timestamptz","archived_at":"timestamptz","revert_clock":"int8!","turn_clock":"int8!","turn_open":"bool!","cwd_environment":"text!","cwd_path":"text!","provider_config":"jsonb!","ask_clock":"int8!","terminal_session_clock":"int8!","terminal_auth_floor":"int8!","catalog_frontier":"text"},
        "catalog_owner_revision": {"tenant_id":"text!","owner_user_id":"text!","slot":"int2!","revision":"xid8!"},
        "agent_commits": {"id":"int8!","agent_id":"int4!","commit_index":"int8!","part_index":"int4!","commit_type":"text!","created_at":"timestamptz!","payload":"jsonb!","source_event_id":"text"},
        "pending_events": {"event_id":"text!","listeners":"_int4!","payload":"jsonb","deadline":"timestamptz","tenant_id":"text!","created_at":"timestamptz!","updated_at":"timestamptz!","terminal_environment_id":"text"},
        "pg_wakeup_outbox": {"id":"int8!","agent_id":"int4!","command_id":"text!","payload_json":"text!","claim_token":"text","claim_until":"timestamptz","attempts":"int4!","next_attempt_at":"timestamptz!","not_after_ms":"int8","dead_letter_error":"text","created_at":"timestamptz!"},
        "schedules": {"schedule_id":"int8!","root_agent_id":"int4!","description":"text!","created_at":"timestamptz!","message":"text!","enabled":"bool!","trigger_kind":"text!","trigger_at":"timestamptz","cron":"text","zone_id":"text","fire_seq":"int8!"},
        "scheduled_jobs": {"kind":"text!","job_key":"text!","payload_json":"text!","revision":"int8!","fire_seq":"int8!","spec_type":"text!","cron":"text","zone_id":"text","interval_us":"int8","scheduled_at":"timestamptz!","ready_at":"timestamptz!","status":"text!","lease_owner":"int8","lease_until":"timestamptz","attempt":"int4!","max_attempts":"int4!","last_error":"text"},
        "cloud_backend_metadata": {"singleton_key":"int4!","backend_instance_id":"text!","created_at":"timestamptz!"},
        "cloud_admin_audit_logs": {"audit_id":"int8!","occurred_at":"timestamptz!","source_ip":"text!","action":"text!","target_type":"text!","target_id":"text!","outcome":"text!","detail_json":"jsonb!"},
        "cloud_system_policy": {"singleton":"bool!","invitations_enabled":"bool!","updated_at":"timestamptz!"}
    }$shapes$::jsonb;
    v_tbl TEXT;
    v_actual JSONB;
    v_fk_count INTEGER;
    v_missing TEXT;
    v_has_dir BOOLEAN;
    v_role_name TEXT;
    v_role_oid OID;
    v_eff_ro TEXT;
    v_fn TEXT;
    v_priv TEXT;
    v_all_privs TEXT := 'SELECT,INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER,MAINTAIN';
    v_write_privs TEXT := 'INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER,MAINTAIN';
BEGIN
    -- Reject retired tables.
    IF EXISTS (
        SELECT FROM pg_catalog.pg_class c
        WHERE c.relnamespace = v_ns AND c.relname IN (
            'agent_control_settlements', 'agent_await_deadlines', 'cloud_openai_credentials',
            'dynamic_events', 'event_awaits', 'event_interests',
            'cloud_admin_user', 'cloud_settings', 'cloud_web_push_subscriptions'
        )
    ) THEN
        RAISE EXCEPTION 'Retired relation still exists in target schema';
    END IF;

    -- All 30 mandatory ordinary persistent tables must be owned by current_user with exact FORCE RLS flags.
    IF (
        SELECT count(*) FROM pg_catalog.pg_class c
        WHERE c.relnamespace = v_ns
          AND c.relname = ANY(v_all_tables)
          AND c.relkind = 'r' AND c.relpersistence = 'p'
          AND c.relowner = current_user::regrole
          AND c.relrowsecurity = (c.relname = ANY(v_rls_tables))
          AND (NOT c.relrowsecurity OR c.relforcerowsecurity)
          AND NOT EXISTS (SELECT FROM pg_catalog.pg_inherits i WHERE i.inhrelid = c.oid OR i.inhparent = c.oid)
    ) <> pg_catalog.cardinality(v_all_tables) THEN
        RAISE EXCEPTION 'Missing or invalid mandatory table layout, ownership or FORCE RLS flags';
    END IF;

    -- Strict column layout verification (except users, which depends on v29 vs v30).
    FOR v_tbl IN SELECT t.k FROM pg_catalog.jsonb_object_keys(v_expected_shapes) AS t(k) LOOP
        SELECT pg_catalog.jsonb_object_agg(a.attname, t.typname::text || CASE WHEN a.attnotnull THEN '!' ELSE '' END)
        INTO v_actual
        FROM pg_catalog.pg_attribute a
        JOIN pg_catalog.pg_type t ON t.oid = a.atttypid
        WHERE a.attrelid = pg_catalog.format('%I.%I', v_schema, v_tbl)::regclass
          AND a.attnum > 0 AND NOT a.attisdropped;
        IF v_actual IS DISTINCT FROM v_expected_shapes->v_tbl THEN
            RAISE EXCEPTION 'Unexpected column layout on table %', v_tbl;
        END IF;
    END LOOP;

    SELECT pg_catalog.jsonb_object_agg(a.attname, t.typname::text || CASE WHEN a.attnotnull THEN '!' ELSE '' END)
    INTO v_actual
    FROM pg_catalog.pg_attribute a
    JOIN pg_catalog.pg_type t ON t.oid = a.atttypid
    WHERE a.attrelid = 'users'::regclass AND a.attnum > 0 AND NOT a.attisdropped;
    IF v_prior = 29 THEN
        IF v_actual IS DISTINCT FROM '{"user_id":"text!","tenant_id":"text!","display_name":"text!","password_hash":"text!","password_updated_at":"timestamptz!","tenant_role":"text!","deleting_at":"timestamptz","created_at":"timestamptz!"}'::jsonb THEN
            RAISE EXCEPTION 'Unexpected v29 users column layout (username/email must not pre-exist)';
        END IF;
    ELSE
        IF v_actual IS DISTINCT FROM '{"user_id":"text!","tenant_id":"text!","display_name":"text!","password_hash":"text!","password_updated_at":"timestamptz!","tenant_role":"text!","deleting_at":"timestamptz","created_at":"timestamptz!","username":"text!","email":"text"}'::jsonb THEN
            RAISE EXCEPTION 'Unexpected v30 users column layout';
        END IF;
    END IF;

    -- No custom types, generated, inherited or unexpected identity columns on the 20 identity tables
    -- (only agents.agent_id is GENERATED BY DEFAULT AS IDENTITY).
    IF EXISTS (
        SELECT FROM pg_catalog.pg_class c
        JOIN pg_catalog.pg_attribute a ON a.attrelid = c.oid
        JOIN pg_catalog.pg_type t ON t.oid = a.atttypid
        WHERE c.relnamespace = v_ns AND c.relname = ANY(v_identity_tables)
          AND a.attnum > 0 AND NOT a.attisdropped
          AND (t.typnamespace <> 'pg_catalog'::regnamespace
               OR a.attgenerated <> ''
               OR (a.attidentity <> '' AND NOT (c.relname = 'agents' AND a.attname = 'agent_id' AND a.attidentity = 'd'))
               OR a.attinhcount <> 0)
    ) THEN
        RAISE EXCEPTION 'Unexpected column type or generation mode on identity table';
    END IF;

    -- Verify executor and writer hold full CRUD on the 4 FORCE RLS tables so all rows are visible.
    FOREACH v_tbl IN ARRAY v_rls_tables LOOP
        FOREACH v_priv IN ARRAY ARRAY['SELECT', 'INSERT', 'UPDATE', 'DELETE'] LOOP
            IF NOT pg_catalog.has_table_privilege(current_user, pg_catalog.format('%I.%I', v_schema, v_tbl), v_priv)
               OR NOT pg_catalog.has_table_privilege(v_writer, pg_catalog.format('%I.%I', v_schema, v_tbl), v_priv) THEN
                RAISE EXCEPTION 'Executor or writer lacks % on FORCE RLS table %', v_priv, v_tbl;
            END IF;
        END LOOP;
    END LOOP;

    -- Validate exact 27 identity FKs (10 -> tenants, 10 single-col -> users, 7 composite -> users including catalog_owner_revision).
    WITH expected_fks(relname, src_cols, target_rel, tgt_cols, del_action) AS (
        VALUES
            ('users',                       ARRAY['tenant_id']::text[],                  'tenants', ARRAY['tenant_id']::text[],           'r'),
            ('tenant_invitations',          ARRAY['tenant_id']::text[],                  'tenants', ARRAY['tenant_id']::text[],           'c'),
            ('tenant_shared_settings',      ARRAY['tenant_id']::text[],                  'tenants', ARRAY['tenant_id']::text[],           'c'),
            ('cloud_mcp_servers',           ARRAY['tenant_id']::text[],                  'tenants', ARRAY['tenant_id']::text[],           'c'),
            ('cloud_providers',             ARRAY['tenant_id']::text[],                  'tenants', ARRAY['tenant_id']::text[],           'c'),
            ('cloud_environments',          ARRAY['tenant_id']::text[],                  'tenants', ARRAY['tenant_id']::text[],           'c'),
            ('cloud_oauth_attempts',        ARRAY['tenant_id']::text[],                  'tenants', ARRAY['tenant_id']::text[],           'c'),
            ('acp_client_configs',          ARRAY['tenant_id']::text[],                  'tenants', ARRAY['tenant_id']::text[],           'c'),
            ('agents',                      ARRAY['tenant_id']::text[],                  'tenants', ARRAY['tenant_id']::text[],           'c'),
            ('pending_events',              ARRAY['tenant_id']::text[],                  'tenants', ARRAY['tenant_id']::text[],           'c'),
            ('tenant_invitations',          ARRAY['invited_by']::text[],                 'users',   ARRAY['user_id']::text[],             'n'),
            ('tenant_invitations',          ARRAY['accepted_user_id']::text[],           'users',   ARRAY['user_id']::text[],             'n'),
            ('user_shared_settings',        ARRAY['user_id']::text[],                    'users',   ARRAY['user_id']::text[],             'c'),
            ('user_notification_hooks',     ARRAY['user_id']::text[],                    'users',   ARRAY['user_id']::text[],             'c'),
            ('cloud_webauthn_credentials',  ARRAY['user_id']::text[],                    'users',   ARRAY['user_id']::text[],             'c'),
            ('cloud_browser_sessions',      ARRAY['user_id']::text[],                    'users',   ARRAY['user_id']::text[],             'c'),
            ('user_web_push_subscriptions', ARRAY['user_id']::text[],                    'users',   ARRAY['user_id']::text[],             'c'),
            ('cloud_device_tokens',         ARRAY['user_id']::text[],                    'users',   ARRAY['user_id']::text[],             'c'),
            ('cloud_device_auth',           ARRAY['approved_user_id']::text[],           'users',   ARRAY['user_id']::text[],             'c'),
            ('cloud_passkey_challenges',    ARRAY['user_id']::text[],                    'users',   ARRAY['user_id']::text[],             'c'),
            ('cloud_mcp_servers',           ARRAY['user_id', 'tenant_id']::text[],       'users',   ARRAY['user_id', 'tenant_id']::text[], 'c'),
            ('cloud_providers',             ARRAY['user_id', 'tenant_id']::text[],       'users',   ARRAY['user_id', 'tenant_id']::text[], 'c'),
            ('cloud_environments',          ARRAY['user_id', 'tenant_id']::text[],       'users',   ARRAY['user_id', 'tenant_id']::text[], 'c'),
            ('cloud_oauth_attempts',        ARRAY['user_id', 'tenant_id']::text[],       'users',   ARRAY['user_id', 'tenant_id']::text[], 'c'),
            ('acp_client_configs',          ARRAY['user_id', 'tenant_id']::text[],       'users',   ARRAY['user_id', 'tenant_id']::text[], 'c'),
            ('agents',                      ARRAY['owner_user_id', 'tenant_id']::text[], 'users',   ARRAY['user_id', 'tenant_id']::text[], 'c'),
            ('catalog_owner_revision',      ARRAY['owner_user_id', 'tenant_id']::text[], 'users',   ARRAY['user_id', 'tenant_id']::text[], 'c')
    )
    INSERT INTO pg_temp.v30_identity_fks (relname, conname, condef)
    SELECT c.relname, k.conname, pg_catalog.pg_get_constraintdef(k.oid)
    FROM expected_fks e
    JOIN pg_catalog.pg_class c ON c.relnamespace = v_ns AND c.relname = e.relname
    JOIN pg_catalog.pg_class refc ON refc.relnamespace = v_ns AND refc.relname = e.target_rel
    JOIN pg_catalog.pg_constraint k ON k.conrelid = c.oid AND k.confrelid = refc.oid
    WHERE k.contype = 'f' AND k.convalidated AND NOT k.condeferrable AND NOT k.condeferred
      AND k.confdeltype = e.del_action::"char"
      AND (
          SELECT pg_catalog.array_agg(a.attname::text ORDER BY u.ord)
          FROM pg_catalog.unnest(k.conkey) WITH ORDINALITY AS u(attnum, ord)
          JOIN pg_catalog.pg_attribute a ON a.attrelid = k.conrelid AND a.attnum = u.attnum AND NOT a.attisdropped
      ) = e.src_cols
      AND (
          SELECT pg_catalog.array_agg(a.attname::text ORDER BY u.ord)
          FROM pg_catalog.unnest(k.confkey) WITH ORDINALITY AS u(attnum, ord)
          JOIN pg_catalog.pg_attribute a ON a.attrelid = k.confrelid AND a.attnum = u.attnum AND NOT a.attisdropped
      ) = e.tgt_cols;

    GET DIAGNOSTICS v_fk_count = ROW_COUNT;
    IF v_fk_count <> 27 OR (
        SELECT count(*) FROM pg_catalog.pg_constraint k
        WHERE k.contype = 'f' AND k.confrelid IN ('tenants'::regclass, 'users'::regclass)
    ) <> 27 THEN
        RAISE EXCEPTION 'Unexpected identity FK set (expected exactly 27 validated non-deferrable FKs)';
    END IF;

    -- Verify key non-identity FKs are intact and validated.
    IF (
        SELECT count(*) FROM (VALUES
            ('cloud_device_tokens',         'FOREIGN KEY (bound_environment_id) REFERENCES cloud_environments(environment_id) ON DELETE CASCADE'),
            ('cloud_browser_sessions',      'FOREIGN KEY (token_id) REFERENCES cloud_device_tokens(token_id) ON DELETE CASCADE'),
            ('user_web_push_subscriptions', 'FOREIGN KEY (session_id_hash) REFERENCES cloud_browser_sessions(session_id_hash) ON DELETE CASCADE'),
            ('cloud_environment_shells',    'FOREIGN KEY (environment_id) REFERENCES cloud_environments(environment_id) ON DELETE CASCADE'),
            ('agents',                      'FOREIGN KEY (parent_agent_id) REFERENCES agents(agent_id) ON DELETE CASCADE'),
            ('agent_commits',               'FOREIGN KEY (agent_id) REFERENCES agents(agent_id) ON DELETE CASCADE'),
            ('schedules',                   'FOREIGN KEY (root_agent_id) REFERENCES agents(agent_id) ON DELETE CASCADE'),
            ('pg_wakeup_outbox',            'FOREIGN KEY (agent_id) REFERENCES agents(agent_id) ON DELETE CASCADE'),
            ('agent_frozen_outcomes',       'FOREIGN KEY (commit_id) REFERENCES agent_commits(id) ON DELETE CASCADE')
        ) AS spec(tbl, def)
        WHERE EXISTS (
            SELECT FROM pg_catalog.pg_constraint k
            JOIN pg_catalog.pg_class c ON c.oid = k.conrelid
            WHERE c.relnamespace = v_ns AND c.relname = spec.tbl
              AND k.contype = 'f' AND k.convalidated AND NOT k.condeferrable
              AND pg_catalog.pg_get_constraintdef(k.oid) = spec.def
        )
    ) <> 9 THEN
        RAISE EXCEPTION 'Missing or invalid non-identity foreign key';
    END IF;

    -- Verify PKs, unique constraints, v25 indexes, v26 three-role checks, v27 catalog projection,
    -- v28 admin objects, and v23+ cloud_providers invariants.
    IF NOT EXISTS (SELECT FROM pg_catalog.pg_constraint WHERE conrelid = 'tenants'::regclass AND contype = 'p' AND convalidated AND pg_catalog.pg_get_constraintdef(oid) = 'PRIMARY KEY (tenant_id)')
       OR NOT EXISTS (SELECT FROM pg_catalog.pg_constraint WHERE conrelid = 'users'::regclass AND contype = 'p' AND convalidated AND pg_catalog.pg_get_constraintdef(oid) = 'PRIMARY KEY (user_id)')
       OR NOT EXISTS (SELECT FROM pg_catalog.pg_constraint WHERE conrelid = 'users'::regclass AND contype = 'u' AND convalidated AND pg_catalog.pg_get_constraintdef(oid) = 'UNIQUE (user_id, tenant_id)')
       OR NOT EXISTS (SELECT FROM pg_catalog.pg_constraint WHERE conrelid = 'users'::regclass AND conname = 'users_tenant_role_check' AND contype = 'c' AND convalidated AND pg_catalog.pg_get_constraintdef(oid) = 'CHECK ((tenant_role = ANY (ARRAY[''owner''::text, ''admin''::text, ''member''::text])))')
       OR NOT EXISTS (SELECT FROM pg_catalog.pg_constraint WHERE conrelid = 'tenant_invitations'::regclass AND conname = 'tenant_invitations_role_check' AND contype = 'c' AND convalidated AND pg_catalog.pg_get_constraintdef(oid) = 'CHECK ((role = ANY (ARRAY[''owner''::text, ''admin''::text, ''member''::text])))')
       OR NOT EXISTS (SELECT FROM pg_catalog.pg_constraint WHERE conrelid = 'tenant_invitations'::regclass AND contype = 'u' AND convalidated AND pg_catalog.pg_get_constraintdef(oid) = 'UNIQUE (token_hash)')
       OR NOT EXISTS (SELECT FROM pg_catalog.pg_constraint WHERE conrelid = 'user_notification_hooks'::regclass AND contype = 'u' AND convalidated AND pg_catalog.pg_get_constraintdef(oid) = 'UNIQUE (user_id, kind, name)')
       OR NOT EXISTS (SELECT FROM pg_catalog.pg_constraint WHERE conrelid = 'cloud_mcp_servers'::regclass AND contype = 'u' AND convalidated AND pg_catalog.pg_get_constraintdef(oid) = 'UNIQUE (tenant_id, name)')
       OR NOT EXISTS (SELECT FROM pg_catalog.pg_constraint WHERE conrelid = 'acp_client_configs'::regclass AND contype = 'u' AND convalidated AND pg_catalog.pg_get_constraintdef(oid) = 'UNIQUE (tenant_id, name)')
       OR NOT EXISTS (SELECT FROM pg_catalog.pg_constraint WHERE conrelid = 'catalog_owner_revision'::regclass AND contype = 'p' AND convalidated AND pg_catalog.pg_get_constraintdef(oid) = 'PRIMARY KEY (tenant_id, owner_user_id, slot)')
       OR EXISTS (SELECT FROM pg_catalog.pg_constraint WHERE conrelid = 'cloud_providers'::regclass AND conname = 'uq_cloud_providers_label') THEN
        RAISE EXCEPTION 'Missing or invalid core identity/resource constraint';
    END IF;

    IF (
        SELECT count(*) FROM (VALUES
            ('cloud_providers', 'cloud_providers_owner_check'),
            ('cloud_providers', 'chk_cloud_providers_protocol'),
            ('cloud_providers', 'chk_cloud_providers_gemini_store'),
            ('cloud_providers', 'chk_cloud_providers_health'),
            ('cloud_providers', 'chk_cloud_providers_credentials'),
            ('cloud_admin_audit_logs', 'cloud_admin_audit_logs_outcome_check'),
            ('cloud_system_policy', 'cloud_system_policy_singleton_check')
        ) AS r(tbl, cname)
        WHERE EXISTS (
            SELECT FROM pg_catalog.pg_constraint k
            JOIN pg_catalog.pg_class c ON c.oid = k.conrelid
            WHERE c.relnamespace = v_ns AND c.relname = r.tbl
              AND k.conname = r.cname AND k.contype = 'c' AND k.convalidated
        )
    ) <> 7 THEN
        RAISE EXCEPTION 'Missing or unvalidated provider or admin CHECK constraint';
    END IF;

    IF NOT EXISTS (
        SELECT FROM pg_catalog.pg_attribute a
        WHERE a.attrelid = 'cloud_admin_audit_logs'::regclass AND a.attname = 'audit_id'
          AND NOT a.attisdropped AND a.attidentity = 'a'
    ) OR (SELECT count(*) FROM cloud_system_policy) <> 1
      OR NOT EXISTS (SELECT FROM cloud_system_policy WHERE singleton IS TRUE)
      OR (SELECT count(*) FROM cloud_backend_metadata) <> 1
      OR NOT EXISTS (SELECT FROM cloud_backend_metadata WHERE singleton_key = 1) THEN
        RAISE EXCEPTION 'Invalid admin policy, audit identity or backend metadata singleton';
    END IF;

    -- Required v25, v26, v27, v28, provider, and environment indexes; retired idx_agents_tenant must be absent.
    IF EXISTS (
        SELECT FROM pg_catalog.pg_index x JOIN pg_catalog.pg_class i ON i.oid = x.indexrelid
        WHERE x.indrelid = 'agents'::regclass AND i.relname = 'idx_agents_tenant'
    ) THEN
        RAISE EXCEPTION 'Retired index idx_agents_tenant still exists';
    END IF;

    SELECT spec.tbl || '.' || spec.idx INTO v_missing
    FROM (VALUES
        ('users', 'users_single_active_owner_idx', TRUE),
        ('tenants', 'tenants_deleting_at_idx', FALSE),
        ('cloud_admin_audit_logs', 'cloud_admin_audit_logs_occurred_idx', FALSE),
        ('cloud_admin_audit_logs', 'cloud_admin_audit_logs_target_idx', FALSE),
        ('cloud_environments', 'uq_cloud_environments_active_name', TRUE),
        ('cloud_environments', 'idx_cloud_environments_tenant_user', FALSE),
        ('cloud_device_tokens', 'idx_cloud_device_tokens_user', FALSE),
        ('cloud_providers', 'uq_cloud_providers_tenant_label', TRUE),
        ('cloud_providers', 'uq_cloud_providers_platform_label', TRUE),
        ('cloud_providers', 'idx_cloud_providers_user', FALSE),
        ('cloud_browser_sessions', 'idx_cloud_browser_sessions_user', FALSE),
        ('cloud_browser_sessions', 'idx_cloud_browser_sessions_revoked', FALSE),
        ('agents', 'idx_agents_owner_unarchived_updated', FALSE),
        ('agents', 'idx_agents_tenant_owner_env', FALSE),
        ('agents', 'idx_agents_roots_owner_env_cwd', FALSE),
        ('agents', 'idx_agents_acp_client_config', FALSE)
    ) AS spec(tbl, idx, is_uniq)
    WHERE NOT EXISTS (
        SELECT FROM pg_catalog.pg_index x
        JOIN pg_catalog.pg_class t ON t.oid = x.indrelid
        JOIN pg_catalog.pg_class i ON i.oid = x.indexrelid
        WHERE t.relnamespace = v_ns AND i.relnamespace = v_ns
          AND t.relname = spec.tbl AND i.relname = spec.idx
          AND x.indisvalid AND x.indisready AND x.indislive
          AND x.indisunique = spec.is_uniq
    ) LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'Missing or invalid required index: %', v_missing;
    END IF;

    IF NOT EXISTS (
        SELECT FROM pg_catalog.pg_index x
        JOIN pg_catalog.pg_class i ON i.oid = x.indexrelid
        WHERE x.indrelid = 'users'::regclass AND i.relname = 'users_single_active_owner_idx'
          AND pg_catalog.pg_get_expr(x.indpred, x.indrelid) = '((tenant_role = ''owner''::text) AND (deleting_at IS NULL))'
    ) OR NOT EXISTS (
        SELECT FROM pg_catalog.pg_index x
        JOIN pg_catalog.pg_class i ON i.oid = x.indexrelid
        WHERE x.indrelid = 'tenants'::regclass AND i.relname = 'tenants_deleting_at_idx'
          AND pg_catalog.pg_get_expr(x.indpred, x.indrelid) = '(deleting_at IS NOT NULL)'
    ) OR NOT EXISTS (
        SELECT FROM pg_catalog.pg_class v
        WHERE v.oid = 'session_catalog_view'::regclass
          AND pg_catalog.pg_get_viewdef(v.oid) LIKE '%catalog_frontier%'
          AND pg_catalog.pg_get_viewdef(v.oid) NOT LIKE '%agent_history_frontier%'
    ) THEN
        RAISE EXCEPTION 'Invalid partial index predicate or session_catalog_view definition';
    END IF;

    -- Verify core triggers (record original state of the 3 paused triggers) and v27 catalog triggers/functions.
    INSERT INTO pg_temp.v30_paused_triggers (relname, tgname, tgenabled)
    SELECT c.relname, t.tgname, t.tgenabled
    FROM pg_catalog.pg_trigger t
    JOIN pg_catalog.pg_class c ON c.oid = t.tgrelid
    WHERE c.relnamespace = v_ns AND NOT t.tgisinternal AND t.tgenabled IN ('O', 'A')
      AND (c.relname, t.tgname) IN (
          ('tenants', 'tenants_fixed_identity'),
          ('users', 'users_fixed_identity'),
          ('agents', 'agents_require_owner')
      );
    IF (SELECT count(*) FROM pg_temp.v30_paused_triggers) <> 3 THEN
        RAISE EXCEPTION 'Missing or disabled identity/owner trigger';
    END IF;

    IF (
        SELECT count(*) FROM pg_catalog.pg_trigger t
        JOIN pg_catalog.pg_class c ON c.oid = t.tgrelid
        WHERE c.relnamespace = v_ns AND NOT t.tgisinternal AND t.tgenabled IN ('O', 'A')
          AND (c.relname, t.tgname) IN (
              ('cloud_providers', 'cloud_providers_require_label'),
              ('schedules', 'schedules_require_root_agent'),
              ('users', 'users_init_catalog_owner_revision'),
              ('agents', 'agents_catalog_revision_changed'),
              ('agents', 'agents_catalog_revision_deleted')
          )
    ) <> 5 THEN
        RAISE EXCEPTION 'Missing or disabled provider, schedule or catalog trigger';
    END IF;

    IF (
        SELECT count(*) FROM pg_catalog.pg_proc p
        WHERE p.pronamespace = v_ns
          AND p.proname IN (
              'bump_catalog_owner_revision', 'init_catalog_owner_revision',
              'record_agent_catalog_change', 'record_agent_catalog_delete'
          )
          AND p.prosecdef
          AND p.proconfig @> ARRAY[pg_catalog.format('search_path=pg_catalog, %I, pg_temp', v_schema)]
    ) <> 4 THEN
        RAISE EXCEPTION 'Missing or invalid v27 SECURITY DEFINER catalog functions';
    END IF;

    -- Data integrity: no parent/child agent mismatch, no active non-empty tenant without an active Owner,
    -- catalog_owner_revision 32-slot parity, and catalog_frontier parity.
    IF EXISTS (
        SELECT FROM agents child
        JOIN agents parent ON parent.agent_id = child.parent_agent_id
        WHERE (child.tenant_id, child.owner_user_id) IS DISTINCT FROM (parent.tenant_id, parent.owner_user_id)
    ) THEN
        RAISE EXCEPTION 'Agent parent/child ownership mismatch detected';
    END IF;

    IF EXISTS (
        SELECT FROM tenants t
        WHERE t.deleting_at IS NULL
          AND EXISTS (SELECT 1 FROM users u WHERE u.tenant_id = t.tenant_id)
          AND NOT EXISTS (
              SELECT 1 FROM users u
              WHERE u.tenant_id = t.tenant_id AND u.deleting_at IS NULL AND u.tenant_role = 'owner'
          )
    ) THEN
        RAISE EXCEPTION 'Active non-empty tenant lacks an active Owner';
    END IF;

    IF EXISTS (
        SELECT FROM users u
        WHERE (
            SELECT count(*) FROM catalog_owner_revision r
            WHERE r.tenant_id = u.tenant_id AND r.owner_user_id = u.user_id
        ) <> 32
    ) OR EXISTS (
        SELECT FROM catalog_owner_revision r
        WHERE NOT EXISTS (
            SELECT 1 FROM users u WHERE u.tenant_id = r.tenant_id AND u.user_id = r.owner_user_id
        )
    ) THEN
        RAISE EXCEPTION 'catalog_owner_revision does not match 32 slots per user';
    END IF;

    IF EXISTS (
        SELECT FROM agents a
        WHERE (a.parent_agent_id IS NULL AND a.catalog_frontier IS DISTINCT FROM agent_history_frontier(a.agent_id))
           OR (a.parent_agent_id IS NOT NULL AND a.catalog_frontier IS NOT NULL)
    ) THEN
        RAISE EXCEPTION 'agents.catalog_frontier parity mismatch';
    END IF;

    -- Optional subagent_directory check (may legitimately be absent).
    v_has_dir := EXISTS (SELECT FROM pg_catalog.pg_class c WHERE c.relnamespace = v_ns AND c.relname = 'subagent_directory');
    IF v_has_dir THEN
        IF (
            SELECT pg_catalog.array_agg(a.attname::text || ':' || t.typname::text || CASE WHEN a.attnotnull THEN '!' ELSE '' END ORDER BY a.attnum)
            FROM pg_catalog.pg_attribute a JOIN pg_catalog.pg_type t ON t.oid = a.atttypid
            WHERE a.attrelid = 'subagent_directory'::regclass AND a.attnum > 0 AND NOT a.attisdropped
        ) IS DISTINCT FROM ARRAY['agent_id:int4!', 'parent_agent_id:int4', 'child_count:int8!', 'activity_at:timestamptz', 'awaiting:bool!']
           OR NOT EXISTS (
               SELECT FROM pg_catalog.pg_constraint k
               WHERE k.conrelid = 'subagent_directory'::regclass AND k.contype = 'f' AND k.convalidated
                 AND pg_catalog.pg_get_constraintdef(k.oid) = 'FOREIGN KEY (agent_id) REFERENCES agents(agent_id) ON DELETE CASCADE'
           )
           OR (
               SELECT count(*) FROM pg_catalog.pg_trigger t
               JOIN pg_catalog.pg_class c ON c.oid = t.tgrelid
               WHERE c.relnamespace = v_ns AND NOT t.tgisinternal AND t.tgenabled IN ('O', 'A')
                 AND (c.relname, t.tgname) IN (
                     ('agents', 'subagent_added'), ('agents', 'subagent_removed'), ('agents', 'subagent_moved'),
                     ('agent_commits', 'subagent_appended'), ('agent_commits', 'subagent_reverted'),
                     ('agent_commits', 'subagent_rewritten'), ('agent_commits', 'subagent_reassigned'),
                     ('agent_commits', 'subagent_history_cleared')
                 )
           ) <> 8 THEN
            RAISE EXCEPTION 'Invalid optional subagent_directory structure or triggers';
        END IF;
        v_private_tables := pg_catalog.array_append(v_private_tables, 'subagent_directory');
    END IF;

    -- Writer privilege audit (never widens writer grants).
    IF NOT pg_catalog.has_schema_privilege(v_writer, v_ns, 'USAGE')
       OR NOT pg_catalog.has_table_privilege(v_writer, 'schema_version'::regclass, 'SELECT')
       OR NOT pg_catalog.has_table_privilege(v_writer, 'catalog_owner_revision'::regclass, 'SELECT')
       OR NOT pg_catalog.has_table_privilege(v_writer, 'cloud_admin_audit_logs'::regclass, 'SELECT')
       OR NOT pg_catalog.has_table_privilege(v_writer, 'cloud_admin_audit_logs'::regclass, 'INSERT')
       OR NOT pg_catalog.has_sequence_privilege(v_writer, 'cloud_admin_audit_logs_audit_id_seq'::regclass, 'USAGE')
       OR NOT pg_catalog.has_sequence_privilege(v_writer, 'cloud_admin_audit_logs_audit_id_seq'::regclass, 'SELECT')
       OR NOT pg_catalog.has_table_privilege(v_writer, 'cloud_system_policy'::regclass, 'SELECT')
       OR NOT pg_catalog.has_table_privilege(v_writer, 'cloud_system_policy'::regclass, 'UPDATE') THEN
        RAISE EXCEPTION 'Writer lacks required base, catalog or admin privileges';
    END IF;
    FOREACH v_tbl IN ARRAY v_writable_tables LOOP
        FOREACH v_priv IN ARRAY ARRAY['SELECT', 'INSERT', 'UPDATE', 'DELETE'] LOOP
            IF NOT pg_catalog.has_table_privilege(v_writer, pg_catalog.format('%I.%I', v_schema, v_tbl), v_priv) THEN
                RAISE EXCEPTION 'Writer lacks % on table %', v_priv, v_tbl;
            END IF;
        END LOOP;
    END LOOP;
    IF v_app IS NOT NULL AND v_app <> current_user THEN
        IF pg_catalog.has_schema_privilege(v_app, v_ns, 'CREATE')
           AND NOT pg_catalog.pg_has_role(v_app, (SELECT nspowner FROM pg_catalog.pg_namespace WHERE oid = v_ns), 'USAGE') THEN
            RAISE EXCEPTION 'Non-owner app_role must not hold CREATE on target schema';
        END IF;
        IF NOT pg_catalog.pg_has_role(v_app, (SELECT relowner FROM pg_catalog.pg_class WHERE oid = 'catalog_owner_revision'::regclass), 'USAGE') THEN
            IF pg_catalog.has_table_privilege(v_app, 'catalog_owner_revision'::regclass, v_write_privs)
               OR pg_catalog.has_any_column_privilege(v_app, 'catalog_owner_revision'::regclass, 'INSERT,UPDATE,REFERENCES') THEN
                RAISE EXCEPTION 'Non-owner app_role holds unexpected write privileges on catalog_owner_revision';
            END IF;
            FOREACH v_fn IN ARRAY v_catalog_funcs LOOP
                IF pg_catalog.has_function_privilege(v_app, pg_catalog.format('%I.%s', v_schema, v_fn), 'EXECUTE') THEN
                    RAISE EXCEPTION 'Non-owner app_role holds EXECUTE on private catalog function';
                END IF;
            END LOOP;
        END IF;
        IF NOT pg_catalog.pg_has_role(v_app, (SELECT relowner FROM pg_catalog.pg_class WHERE oid = 'cloud_admin_audit_logs'::regclass), 'USAGE')
           AND (pg_catalog.has_table_privilege(v_app, 'cloud_admin_audit_logs'::regclass, 'UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER,MAINTAIN')
                OR pg_catalog.has_sequence_privilege(v_app, 'cloud_admin_audit_logs_audit_id_seq'::regclass, 'UPDATE')) THEN
            RAISE EXCEPTION 'Non-owner app_role holds excessive privileges on cloud_admin_audit_logs';
        END IF;
        IF NOT pg_catalog.pg_has_role(v_app, (SELECT relowner FROM pg_catalog.pg_class WHERE oid = 'cloud_system_policy'::regclass), 'USAGE')
           AND pg_catalog.has_table_privilege(v_app, 'cloud_system_policy'::regclass, 'INSERT,DELETE,TRUNCATE,REFERENCES,TRIGGER,MAINTAIN') THEN
            RAISE EXCEPTION 'Non-owner app_role holds excessive privileges on cloud_system_policy';
        END IF;
        IF NOT pg_catalog.pg_has_role(v_app, (SELECT relowner FROM pg_catalog.pg_class WHERE oid = 'agent_frozen_outcomes'::regclass), 'USAGE')
           AND pg_catalog.has_table_privilege(v_app, 'agent_frozen_outcomes'::regclass, 'UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER,MAINTAIN') THEN
            RAISE EXCEPTION 'Non-owner app_role holds excessive privileges on agent_frozen_outcomes';
        END IF;
        -- Optional subagent_directory: baseline29 split-role migrate omits SELECT on it,
        -- and PostgresAgentNeighborhood falls back when unreadable; keep private-table checks only.
    END IF;

    -- PUBLIC privilege audit: zero table/column/sequence privileges on all managed relations,
    -- and zero EXECUTE on private catalog functions.
    FOREACH v_tbl IN ARRAY (v_private_tables || v_readable_rels) LOOP
        IF pg_catalog.has_table_privilege('public', pg_catalog.format('%I.%I', v_schema, v_tbl), v_all_privs)
           OR pg_catalog.has_any_column_privilege('public', pg_catalog.format('%I.%I', v_schema, v_tbl), 'SELECT,INSERT,UPDATE,REFERENCES') THEN
            RAISE EXCEPTION 'PUBLIC holds forbidden privileges on relation %', v_tbl;
        END IF;
    END LOOP;
    IF EXISTS (
        SELECT FROM pg_catalog.pg_sequence s
        JOIN pg_catalog.pg_class c ON c.oid = s.seqrelid
        WHERE c.relnamespace = v_ns
          AND pg_catalog.has_sequence_privilege('public', s.seqrelid, 'USAGE,SELECT,UPDATE')
    ) THEN
        RAISE EXCEPTION 'PUBLIC holds forbidden sequence privileges in target schema';
    END IF;
    FOREACH v_fn IN ARRAY v_catalog_funcs LOOP
        IF pg_catalog.has_function_privilege('public', pg_catalog.format('%I.%s', v_schema, v_fn), 'EXECUTE') THEN
            RAISE EXCEPTION 'PUBLIC holds EXECUTE on private catalog function';
        END IF;
    END LOOP;

    -- Default kodex_sql_ro and custom read_only_role audit (including effective default_transaction_read_only = on).
    FOR v_role_name, v_role_oid IN
        SELECT rolname::text, oid FROM pg_catalog.pg_roles WHERE rolname IN ('kodex_sql_ro', v_ro)
    LOOP
        v_eff_ro := coalesce(
            (SELECT pg_catalog.split_part(cfg, '=', 2)
             FROM pg_catalog.pg_db_role_setting s
             CROSS JOIN LATERAL pg_catalog.unnest(s.setconfig) AS cfg
             WHERE s.setrole = v_role_oid AND s.setdatabase = v_db_oid
               AND cfg LIKE 'default_transaction_read_only=%'
             LIMIT 1),
            (SELECT pg_catalog.split_part(cfg, '=', 2)
             FROM pg_catalog.pg_db_role_setting s
             CROSS JOIN LATERAL pg_catalog.unnest(s.setconfig) AS cfg
             WHERE s.setrole = v_role_oid AND s.setdatabase = 0
               AND cfg LIKE 'default_transaction_read_only=%'
             LIMIT 1),
            (SELECT pg_catalog.split_part(cfg, '=', 2)
             FROM pg_catalog.pg_db_role_setting s
             CROSS JOIN LATERAL pg_catalog.unnest(s.setconfig) AS cfg
             WHERE s.setrole = 0 AND s.setdatabase = v_db_oid
               AND cfg LIKE 'default_transaction_read_only=%'
             LIMIT 1),
            'off'
        );
        IF pg_catalog.lower(v_eff_ro) NOT IN ('on', 'true', '1', 'yes') THEN
            RAISE EXCEPTION 'Read-only role % does not have default_transaction_read_only = on', v_role_name;
        END IF;
        FOREACH v_tbl IN ARRAY v_private_tables LOOP
            IF pg_catalog.has_table_privilege(v_role_oid, pg_catalog.format('%I.%I', v_schema, v_tbl), v_all_privs)
               OR pg_catalog.has_any_column_privilege(v_role_oid, pg_catalog.format('%I.%I', v_schema, v_tbl), 'SELECT,INSERT,UPDATE,REFERENCES') THEN
                RAISE EXCEPTION 'Read-only role % holds forbidden privileges on private table %', v_role_name, v_tbl;
            END IF;
        END LOOP;
        IF EXISTS (
            SELECT FROM pg_catalog.pg_sequence s
            JOIN pg_catalog.pg_class c ON c.oid = s.seqrelid
            WHERE c.relnamespace = v_ns
              AND pg_catalog.has_sequence_privilege(v_role_oid, s.seqrelid, 'USAGE,SELECT,UPDATE')
        ) THEN
            RAISE EXCEPTION 'Read-only role % holds forbidden sequence privileges', v_role_name;
        END IF;
        FOREACH v_fn IN ARRAY v_catalog_funcs LOOP
            IF pg_catalog.has_function_privilege(v_role_oid, pg_catalog.format('%I.%s', v_schema, v_fn), 'EXECUTE') THEN
                RAISE EXCEPTION 'Read-only role % holds EXECUTE on private catalog function', v_role_name;
            END IF;
        END LOOP;
    END LOOP;
END
$verify_structure_and_stage$;

\if :upgrade

-- Temporary tables hold only mappings, UUIDs, digests and counts (never credentials or raw OAuth tokens).
CREATE TEMP TABLE v30_tenant_map (
    old_id TEXT PRIMARY KEY,
    new_id TEXT NOT NULL UNIQUE
) ON COMMIT DROP;

CREATE TEMP TABLE v30_user_map (
    old_id TEXT PRIMARY KEY,
    old_tenant_id TEXT NOT NULL,
    new_id TEXT NOT NULL UNIQUE,
    new_tenant_id TEXT NOT NULL,
    username TEXT COLLATE "C" NOT NULL,
    email TEXT COLLATE "C",
    display_name TEXT NOT NULL
) ON COMMIT DROP;

CREATE TEMP TABLE v30_deleted_initiators (
    tenant_id TEXT NOT NULL,
    old_initiator TEXT NOT NULL,
    new_id TEXT NOT NULL,
    PRIMARY KEY (tenant_id, old_initiator)
) ON COMMIT DROP;

CREATE TEMP TABLE v30_interactive_updates (
    attempt_id TEXT PRIMARY KEY,
    new_initiator_uuid TEXT NOT NULL
) ON COMMIT DROP;

CREATE TEMP TABLE v30_mcp_refresh_updates (
    old_attempt_id TEXT PRIMARY KEY,
    new_attempt_id TEXT NOT NULL UNIQUE
) ON COMMIT DROP;

CREATE TEMP TABLE v30_expected_checksums (
    table_name TEXT PRIMARY KEY,
    row_count BIGINT NOT NULL,
    c1 NUMERIC NOT NULL,
    c2 NUMERIC NOT NULL,
    c3 NUMERIC NOT NULL
) ON COMMIT DROP;

CREATE TEMP TABLE v30_expected_nulls (
    metric TEXT PRIMARY KEY,
    null_count BIGINT NOT NULL
) ON COMMIT DROP;

CREATE TEMP TABLE v30_migration_metrics (
    key TEXT PRIMARY KEY,
    val BIGINT NOT NULL
) ON COMMIT DROP;

-- Step 3: Build tenant_map & user_map (rejecting any collision, invalid domain, or old/new intersection).
DO $build_maps$
DECLARE
    v_ws CONSTANT TEXT := U&'\0009\000A\000B\000C\000D\001C\001D\001E\001F\0020\00A0\1680\2000\2001\2002\2003\2004\2005\2006\2007\2008\2009\200A\2028\2029\202F\205F\3000';
    v_ctrl_re CONSTANT TEXT := U&'[\0001-\001F\007F-\009F]';
    v_uuid_re CONSTANT TEXT := '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$';
    v_ascii_re CONSTANT TEXT := '^[!-~]{1,254}$';
    v_user_re CONSTANT TEXT := '^[a-z0-9][a-z0-9._-]{0,63}$';
    v_local_re CONSTANT TEXT := '^[a-z0-9_+%-]+(\.[a-z0-9_+%-]+)*$';
    v_domain_re CONSTANT TEXT := '^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?(\.[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?)+$';
    v_raw_map TEXT := nullif(pg_catalog.current_setting('kodex_v30.login_map_json', true), '');
    v_map_json JSONB;
    v_elem JSONB;
    v_old_uid TEXT;
    v_raw_uname TEXT;
    v_raw_email TEXT;
    v_raw_dname TEXT;
    v_uname TEXT COLLATE "C";
    v_email TEXT COLLATE "C";
    v_dname TEXT;
    v_at INTEGER;
    v_local TEXT COLLATE "C";
    v_domain TEXT COLLATE "C";
    v_new_tid TEXT;
    v_new_uid TEXT;
    v_user_rec RECORD;
    v_tenant_rec RECORD;
BEGIN
    -- Generate fresh canonical lowercase UUIDs for every tenant (including deleting rows and existing UUID-like IDs).
    FOR v_tenant_rec IN SELECT tenant_id FROM tenants LOOP
        LOOP
            v_new_tid := pg_catalog.gen_random_uuid()::text;
            EXIT WHEN v_new_tid COLLATE "C" ~ v_uuid_re
                  AND NOT EXISTS (SELECT 1 FROM tenants t WHERE t.tenant_id = v_new_tid)
                  AND NOT EXISTS (SELECT 1 FROM pg_temp.v30_tenant_map m WHERE m.new_id = v_new_tid);
        END LOOP;
        INSERT INTO pg_temp.v30_tenant_map (old_id, new_id) VALUES (v_tenant_rec.tenant_id, v_new_tid);
    END LOOP;

    IF v_raw_map IS NOT NULL THEN
        BEGIN
            v_map_json := v_raw_map::jsonb;
        EXCEPTION WHEN OTHERS THEN
            RAISE EXCEPTION 'login_map_json is not valid JSON';
        END;
        IF pg_catalog.jsonb_typeof(v_map_json) IS DISTINCT FROM 'array' THEN
            RAISE EXCEPTION 'login_map_json must be a JSON array';
        END IF;
        CREATE TEMP TABLE v30_login_overrides (
            old_user_id TEXT PRIMARY KEY,
            raw_username TEXT NOT NULL,
            has_email BOOLEAN NOT NULL,
            raw_email TEXT,
            has_display_name BOOLEAN NOT NULL,
            raw_display_name TEXT
        ) ON COMMIT DROP;
        FOR v_elem IN SELECT t.elem FROM pg_catalog.jsonb_array_elements(v_map_json) AS t(elem) LOOP
            IF pg_catalog.jsonb_typeof(v_elem) IS DISTINCT FROM 'object' THEN
                RAISE EXCEPTION 'login_map_json elements must be JSON objects';
            END IF;
            IF EXISTS (
                SELECT FROM pg_catalog.jsonb_object_keys(v_elem) AS t(k)
                WHERE t.k NOT IN ('old_user_id', 'username', 'email', 'display_name')
            ) THEN
                RAISE EXCEPTION 'login_map_json contains an unsupported key (new UUIDs are not accepted)';
            END IF;
            IF pg_catalog.jsonb_typeof(v_elem->'old_user_id') IS DISTINCT FROM 'string'
               OR pg_catalog.jsonb_typeof(v_elem->'username') IS DISTINCT FROM 'string' THEN
                RAISE EXCEPTION 'login_map_json requires string old_user_id and username fields';
            END IF;
            IF (v_elem ? 'email') AND pg_catalog.jsonb_typeof(v_elem->'email') NOT IN ('string', 'null') THEN
                RAISE EXCEPTION 'login_map_json email must be a string or null';
            END IF;
            IF (v_elem ? 'display_name') AND pg_catalog.jsonb_typeof(v_elem->'display_name') NOT IN ('string', 'null') THEN
                RAISE EXCEPTION 'login_map_json display_name must be a string or null';
            END IF;
            v_old_uid := v_elem->>'old_user_id';
            IF NOT EXISTS (SELECT 1 FROM users u WHERE u.user_id = v_old_uid) THEN
                RAISE EXCEPTION 'login_map_json references an unknown old_user_id';
            END IF;
            IF EXISTS (SELECT 1 FROM pg_temp.v30_login_overrides o WHERE o.old_user_id = v_old_uid) THEN
                RAISE EXCEPTION 'login_map_json contains duplicate old_user_id entries';
            END IF;
            INSERT INTO pg_temp.v30_login_overrides (
                old_user_id, raw_username, has_email, raw_email, has_display_name, raw_display_name
            ) VALUES (
                v_old_uid,
                v_elem->>'username',
                (v_elem ? 'email') AND pg_catalog.jsonb_typeof(v_elem->'email') = 'string',
                CASE WHEN pg_catalog.jsonb_typeof(v_elem->'email') = 'string' THEN v_elem->>'email' ELSE NULL END,
                (v_elem ? 'display_name') AND pg_catalog.jsonb_typeof(v_elem->'display_name') = 'string',
                CASE WHEN pg_catalog.jsonb_typeof(v_elem->'display_name') = 'string' THEN v_elem->>'display_name' ELSE NULL END
            );
        END LOOP;
        IF (SELECT count(*) FROM pg_temp.v30_login_overrides) <> (SELECT count(*) FROM users) THEN
            RAISE EXCEPTION 'login_map_json must cover every existing user row';
        END IF;
    END IF;

    FOR v_user_rec IN
        SELECT u.user_id, u.tenant_id, u.display_name, tm.new_id AS new_tenant_id
        FROM users u
        JOIN pg_temp.v30_tenant_map tm ON tm.old_id = u.tenant_id
    LOOP
        IF v_raw_map IS NOT NULL THEN
            SELECT o.raw_username, o.raw_email, CASE WHEN o.has_display_name THEN o.raw_display_name ELSE NULL END
            INTO STRICT v_raw_uname, v_raw_email, v_raw_dname
            FROM pg_temp.v30_login_overrides o
            WHERE o.old_user_id = v_user_rec.user_id;
        ELSE
            v_raw_uname := v_user_rec.user_id;
            v_raw_email := NULL;
            v_raw_dname := NULL;
        END IF;

        -- Normalize username: trim only outer ASCII space, reject controls/non-ASCII, lowercase ASCII,
        -- match [a-z0-9][a-z0-9._-]{0,63}, exclude canonical UUID shape.
        v_uname := pg_catalog.lower(pg_catalog.btrim(v_raw_uname, ' ') COLLATE "C");
        IF pg_catalog.length(v_uname) NOT BETWEEN 1 AND 64
           OR pg_catalog.btrim(v_raw_uname, ' ') COLLATE "C" !~ v_ascii_re
           OR v_uname !~ v_user_re
           OR v_uname ~ v_uuid_re THEN
            RAISE EXCEPTION 'Invalid username derived or supplied for user mapping';
        END IF;

        -- Normalize optional email: absent/null/ASCII-spaces-only -> NULL; non-empty invalid fails closed.
        IF v_raw_email IS NULL OR pg_catalog.btrim(v_raw_email, ' ') = '' THEN
            v_email := NULL;
        ELSE
            IF pg_catalog.btrim(v_raw_email, ' ') COLLATE "C" !~ v_ascii_re THEN
                RAISE EXCEPTION 'Invalid email characters or length in user mapping';
            END IF;
            v_email := pg_catalog.lower(pg_catalog.btrim(v_raw_email, ' ') COLLATE "C");
            v_at := pg_catalog.strpos(v_email, '@');
            IF v_at < 2 OR v_at > 65 OR pg_catalog.strpos(pg_catalog.substr(v_email, v_at + 1), '@') <> 0 THEN
                RAISE EXCEPTION 'Invalid email structure in user mapping';
            END IF;
            v_local := pg_catalog.substr(v_email, 1, v_at - 1) COLLATE "C";
            v_domain := pg_catalog.substr(v_email, v_at + 1) COLLATE "C";
            IF v_local !~ v_local_re OR v_domain !~ v_domain_re THEN
                RAISE EXCEPTION 'Invalid email local part or domain in user mapping';
            END IF;
        END IF;

        -- Normalize display_name using exact v21-to-v22 / LoginIdentity whitespace table.
        IF v_raw_dname IS NOT NULL THEN
            v_dname := pg_catalog.btrim(v_raw_dname, v_ws);
            IF v_dname = '' OR v_dname ~ v_ctrl_re THEN
                RAISE EXCEPTION 'Invalid explicit display_name in login_map_json';
            END IF;
        ELSE
            v_dname := pg_catalog.btrim(v_user_rec.display_name, v_ws);
            IF v_dname = '' THEN
                v_dname := v_uname;
            ELSIF v_dname ~ v_ctrl_re THEN
                RAISE EXCEPTION 'Existing user display_name contains control characters; supply override in login_map_json';
            END IF;
        END IF;

        LOOP
            v_new_uid := pg_catalog.gen_random_uuid()::text;
            EXIT WHEN v_new_uid COLLATE "C" ~ v_uuid_re
                  AND NOT EXISTS (SELECT 1 FROM users u WHERE u.user_id = v_new_uid)
                  AND NOT EXISTS (SELECT 1 FROM pg_temp.v30_user_map m WHERE m.new_id = v_new_uid);
        END LOOP;

        INSERT INTO pg_temp.v30_user_map (old_id, old_tenant_id, new_id, new_tenant_id, username, email, display_name)
        VALUES (v_user_rec.user_id, v_user_rec.tenant_id, v_new_uid, v_user_rec.new_tenant_id, v_uname, v_email, v_dname);
    END LOOP;

    -- Explicit duplicate checks avoid leaking values through PG unique_violation DETAIL text.
    IF EXISTS (SELECT 1 FROM pg_temp.v30_user_map GROUP BY username HAVING count(*) > 1) THEN
        RAISE EXCEPTION 'Duplicate canonical username detected in user mapping';
    END IF;
    IF EXISTS (SELECT 1 FROM pg_temp.v30_user_map WHERE email IS NOT NULL GROUP BY email HAVING count(*) > 1) THEN
        RAISE EXCEPTION 'Duplicate canonical email detected in user mapping';
    END IF;
    IF EXISTS (SELECT 1 FROM pg_temp.v30_tenant_map a JOIN pg_temp.v30_tenant_map b ON a.old_id = b.new_id)
       OR EXISTS (SELECT 1 FROM pg_temp.v30_user_map a JOIN pg_temp.v30_user_map b ON a.old_id = b.new_id) THEN
        RAISE EXCEPTION 'Generated UUID collided with an existing identity';
    END IF;
    IF (SELECT count(*) FROM pg_temp.v30_tenant_map) <> (SELECT count(*) FROM tenants)
       OR (SELECT count(*) FROM pg_temp.v30_user_map) <> (SELECT count(*) FROM users) THEN
        RAISE EXCEPTION 'Identity mapping coverage mismatch';
    END IF;
    IF v_raw_map IS NOT NULL THEN
        DROP TABLE pg_temp.v30_login_overrides;
    END IF;
END
$build_maps$;

-- Step 4 (pre-flight before DDL): passkey challenges, interactive OAuth initiators, and MCP refresh keys.
DO $preflight_ephemeral_and_oauth$
DECLARE
    v_uuid_re CONSTANT TEXT := '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$';
    v_now TIMESTAMPTZ := pg_catalog.statement_timestamp();
    v_rec RECORD;
    v_ctx JSONB;
    v_init_old TEXT;
    v_init_new TEXT;
    v_init_tenant TEXT;
    v_del_audits BIGINT;
    v_unexpired_mcp_count BIGINT;
BEGIN
    -- After locks are held, reject any unexpired passkey challenge.
    IF EXISTS (SELECT 1 FROM cloud_passkey_challenges WHERE expires_at > v_now) THEN
        RAISE EXCEPTION 'Unexpired cloud_passkey_challenges rows remain; drain challenges before migrating';
    END IF;
    INSERT INTO pg_temp.v30_migration_metrics (key, val)
    SELECT 'passkey_challenges_to_delete', count(*)::bigint FROM cloud_passkey_challenges;

    -- Interactive OAuth attempts (attempt_id NOT LIKE 'refresh:%').
    -- Pass 1 validates JSON shape and extracts only initiator metadata (no full context_json stored in pg_temp).
    CREATE TEMP TABLE v30_interactive_rows (
        attempt_id TEXT PRIMARY KEY,
        owner_kind TEXT NOT NULL,
        tenant_id TEXT NOT NULL,
        status TEXT NOT NULL,
        state TEXT,
        expires_at TIMESTAMPTZ NOT NULL,
        has_initiator BOOLEAN NOT NULL,
        init_old TEXT
    ) ON COMMIT DROP;

    FOR v_rec IN
        SELECT attempt_id, owner_kind, tenant_id, status, state, expires_at, context_json
        FROM cloud_oauth_attempts
        WHERE attempt_id NOT LIKE 'refresh:%'
    LOOP
        BEGIN
            v_ctx := v_rec.context_json::jsonb;
        EXCEPTION WHEN OTHERS THEN
            RAISE EXCEPTION 'Interactive cloud_oauth_attempts row has non-JSON context_json';
        END;
        IF pg_catalog.jsonb_typeof(v_ctx) IS DISTINCT FROM 'object' THEN
            RAISE EXCEPTION 'Interactive cloud_oauth_attempts context_json must be a JSON object';
        END IF;
        IF v_ctx ? 'initiator' THEN
            IF pg_catalog.jsonb_typeof(v_ctx->'initiator') IS DISTINCT FROM 'string'
               OR pg_catalog.btrim(v_ctx->>'initiator') = '' THEN
                RAISE EXCEPTION 'Interactive OAuth attempt has invalid context_json.initiator';
            END IF;
            INSERT INTO pg_temp.v30_interactive_rows (
                attempt_id, owner_kind, tenant_id, status, state, expires_at, has_initiator, init_old
            ) VALUES (
                v_rec.attempt_id, v_rec.owner_kind, v_rec.tenant_id, v_rec.status,
                v_rec.state, v_rec.expires_at, TRUE, v_ctx->>'initiator'
            );
        ELSE
            IF v_rec.owner_kind <> 'user' THEN
                RAISE EXCEPTION 'Tenant-owned interactive OAuth attempt lacks context_json.initiator';
            END IF;
            -- Personal attempt without explicit initiator falls back to user_id (remapped with the row).
            INSERT INTO pg_temp.v30_interactive_rows (
                attempt_id, owner_kind, tenant_id, status, state, expires_at, has_initiator, init_old
            ) VALUES (
                v_rec.attempt_id, v_rec.owner_kind, v_rec.tenant_id, v_rec.status,
                v_rec.state, v_rec.expires_at, FALSE, NULL
            );
        END IF;
    END LOOP;

    -- Pass 2 resolves every explicit initiator strictly within tenant or confirmed-terminal deleted history.
    FOR v_rec IN
        SELECT attempt_id, tenant_id, status, state, expires_at, init_old
        FROM pg_temp.v30_interactive_rows
        WHERE has_initiator
    LOOP
        v_init_old := v_rec.init_old;
        SELECT um.new_id, um.old_tenant_id INTO v_init_new, v_init_tenant
        FROM pg_temp.v30_user_map um
        WHERE um.old_id = v_init_old;
        IF FOUND THEN
            IF v_init_tenant IS DISTINCT FROM v_rec.tenant_id THEN
                RAISE EXCEPTION 'Interactive OAuth attempt initiator belongs to a different tenant';
            END IF;
        ELSE
            -- Deleted initiator: allow only confirmed terminal rows with no ambiguity or reuse.
            IF v_rec.status NOT IN ('COMMITTED', 'CANCELLED', 'FAILED')
               OR v_rec.state IS NOT NULL
               OR v_rec.expires_at > v_now THEN
                RAISE EXCEPTION 'Non-terminal or ambiguous OAuth attempt references a deleted initiator';
            END IF;
            IF EXISTS (
                SELECT 1 FROM pg_temp.v30_interactive_rows other
                WHERE other.status NOT IN ('COMMITTED', 'CANCELLED', 'FAILED')
                  AND other.has_initiator
                  AND other.init_old = v_init_old
            ) THEN
                RAISE EXCEPTION 'Deleted OAuth initiator is still referenced by a non-terminal attempt';
            END IF;
            IF EXISTS (
                SELECT 1 FROM cloud_admin_audit_logs log
                WHERE log.action = 'user.delete.finish'
                  AND log.target_type = 'user'
                  AND log.target_id = v_init_old
                  AND nullif(log.detail_json->>'tenantId', '') IS DISTINCT FROM v_rec.tenant_id
            ) THEN
                RAISE EXCEPTION 'Deleted OAuth initiator conflicts with cross-tenant deletion audit history';
            END IF;
            SELECT count(*) INTO v_del_audits
            FROM cloud_admin_audit_logs log
            WHERE log.action = 'user.delete.finish'
              AND log.target_type = 'user'
              AND log.target_id = v_init_old
              AND (log.detail_json->>'tenantId') = v_rec.tenant_id;
            IF v_del_audits > 1 THEN
                RAISE EXCEPTION 'Deleted OAuth initiator shows ambiguous repeated deletion history';
            END IF;
            SELECT d.new_id INTO v_init_new
            FROM pg_temp.v30_deleted_initiators d
            WHERE d.tenant_id = v_rec.tenant_id AND d.old_initiator = v_init_old;
            IF NOT FOUND THEN
                LOOP
                    v_init_new := pg_catalog.gen_random_uuid()::text;
                    EXIT WHEN v_init_new COLLATE "C" ~ v_uuid_re
                          AND NOT EXISTS (SELECT 1 FROM users u WHERE u.user_id = v_init_new)
                          AND NOT EXISTS (SELECT 1 FROM pg_temp.v30_user_map m WHERE m.new_id = v_init_new)
                          AND NOT EXISTS (SELECT 1 FROM tenants t WHERE t.tenant_id = v_init_new)
                          AND NOT EXISTS (SELECT 1 FROM pg_temp.v30_tenant_map m WHERE m.new_id = v_init_new)
                          AND NOT EXISTS (SELECT 1 FROM pg_temp.v30_deleted_initiators d WHERE d.new_id = v_init_new);
                END LOOP;
                INSERT INTO pg_temp.v30_deleted_initiators (tenant_id, old_initiator, new_id)
                VALUES (v_rec.tenant_id, v_init_old, v_init_new);
            END IF;
        END IF;
        INSERT INTO pg_temp.v30_interactive_updates (attempt_id, new_initiator_uuid)
        VALUES (v_rec.attempt_id, v_init_new);
    END LOOP;

    DROP TABLE pg_temp.v30_interactive_rows;

    -- MCP refresh attempts: filter unexpired non-provider rows first; read no MCP secret material if none exist.
    SELECT count(*) INTO v_unexpired_mcp_count
    FROM cloud_oauth_attempts
    WHERE attempt_id LIKE 'refresh:%'
      AND attempt_id NOT LIKE 'refresh:provider:%'
      AND expires_at > v_now;

    IF EXISTS (
        SELECT 1 FROM cloud_oauth_attempts
        WHERE attempt_id LIKE 'refresh:%'
          AND attempt_id NOT LIKE 'refresh:provider:%'
          AND expires_at > v_now
          AND status NOT IN ('EXCHANGING', 'COMMITTED', 'FAILED', 'UNKNOWN')
    ) THEN
        RAISE EXCEPTION 'Unknown status on unexpired MCP refresh row';
    END IF;

    IF v_unexpired_mcp_count > 0 THEN
        CREATE FUNCTION pg_temp.v30_mcp_refresh_id(
            p_kind TEXT, p_tenant TEXT, p_user TEXT, p_server_id TEXT,
            p_token_endpoint TEXT, p_client_id TEXT, p_access_token TEXT, p_refresh_token TEXT
        ) RETURNS TEXT
        LANGUAGE plpgsql IMMUTABLE SET search_path TO pg_catalog AS $fn$
        DECLARE
            v_buf BYTEA := ''::bytea;
            v_field TEXT;
            v_raw BYTEA;
        BEGIN
            FOREACH v_field IN ARRAY ARRAY[
                p_kind, p_tenant, coalesce(p_user, ''), p_server_id,
                p_token_endpoint, p_client_id, p_access_token, p_refresh_token
            ] LOOP
                IF v_field IS NULL THEN
                    RAISE EXCEPTION 'Null field in MCP refresh key derivation';
                END IF;
                v_raw := pg_catalog.convert_to(v_field, 'UTF8');
                v_buf := v_buf || pg_catalog.convert_to(pg_catalog.octet_length(v_raw)::text || ':', 'UTF8') || v_raw;
            END LOOP;
            RETURN 'refresh:' || pg_catalog.encode(pg_catalog.sha256(v_buf), 'hex');
        END;
        $fn$;

        CREATE TEMP TABLE v30_mcp_key_map (
            old_attempt_id TEXT NOT NULL,
            new_attempt_id TEXT NOT NULL,
            owner_kind TEXT NOT NULL,
            old_tenant_id TEXT NOT NULL,
            old_user_id TEXT
        ) ON COMMIT DROP;

        INSERT INTO pg_temp.v30_mcp_key_map (old_attempt_id, new_attempt_id, owner_kind, old_tenant_id, old_user_id)
        WITH candidates AS MATERIALIZED (
            SELECT m.owner_kind, m.tenant_id, m.user_id, tm.new_id AS new_tenant_id, um.new_id AS new_user_id,
                   m.server_id,
                   m.oauth_state_json->>'resolved_token_endpoint' AS token_endpoint,
                   m.oauth_state_json#>>'{client,client_id}' AS client_id,
                   m.oauth_state_json->>'access_token' AS access_token,
                   m.oauth_state_json->>'refresh_token' AS refresh_token
            FROM cloud_mcp_servers m
            JOIN pg_temp.v30_tenant_map tm ON tm.old_id = m.tenant_id
            LEFT JOIN pg_temp.v30_user_map um ON um.old_id = m.user_id
            WHERE m.config_json->>'type' = 'streamable_http'
              AND pg_catalog.jsonb_typeof(m.oauth_state_json) = 'object'
              AND m.oauth_state_json->>'type' = 'initialized'
              AND pg_catalog.jsonb_typeof(m.oauth_state_json->'resolved_token_endpoint') = 'string'
              AND pg_catalog.btrim(m.oauth_state_json->>'resolved_token_endpoint') <> ''
              AND pg_catalog.jsonb_typeof(m.oauth_state_json->'client') = 'object'
              AND pg_catalog.jsonb_typeof(m.oauth_state_json#>'{client,client_id}') = 'string'
              AND pg_catalog.btrim(m.oauth_state_json#>>'{client,client_id}') <> ''
              AND pg_catalog.jsonb_typeof(m.oauth_state_json->'access_token') = 'string'
              AND pg_catalog.jsonb_typeof(m.oauth_state_json->'refresh_token') = 'string'
              AND EXISTS (
                  SELECT 1 FROM cloud_oauth_attempts c
                  WHERE c.attempt_id LIKE 'refresh:%'
                    AND c.attempt_id NOT LIKE 'refresh:provider:%'
                    AND c.expires_at > v_now
                    AND c.owner_kind = m.owner_kind
                    AND c.tenant_id = m.tenant_id
                    AND c.user_id IS NOT DISTINCT FROM m.user_id
              )
        )
        SELECT
            pg_temp.v30_mcp_refresh_id(
                c.owner_kind, c.tenant_id, c.user_id, c.server_id,
                c.token_endpoint, c.client_id, c.access_token, c.refresh_token
            ),
            pg_temp.v30_mcp_refresh_id(
                c.owner_kind, c.new_tenant_id, c.new_user_id, c.server_id,
                c.token_endpoint, c.client_id, c.access_token, c.refresh_token
            ),
            c.owner_kind, c.tenant_id, c.user_id
        FROM candidates c;

        DROP FUNCTION pg_temp.v30_mcp_refresh_id(TEXT, TEXT, TEXT, TEXT, TEXT, TEXT, TEXT, TEXT);

        -- Reject dual placeholders (same old key produced by multiple MCP rows) or mismatched owner.
        IF EXISTS (SELECT 1 FROM pg_temp.v30_mcp_key_map GROUP BY old_attempt_id HAVING count(*) > 1) THEN
            RAISE EXCEPTION 'Ambiguous duplicate MCP refresh key derivation';
        END IF;
        IF EXISTS (
            SELECT 1 FROM cloud_oauth_attempts c
            JOIN pg_temp.v30_mcp_key_map k ON k.old_attempt_id = c.attempt_id
            WHERE c.attempt_id LIKE 'refresh:%'
              AND c.attempt_id NOT LIKE 'refresh:provider:%'
              AND c.expires_at > v_now
              AND (c.owner_kind IS DISTINCT FROM k.owner_kind
                   OR c.tenant_id IS DISTINCT FROM k.old_tenant_id
                   OR c.user_id IS DISTINCT FROM k.old_user_id)
        ) THEN
            RAISE EXCEPTION 'MCP refresh row owner does not match derived credential owner';
        END IF;

        -- Stage exact owner+key matches; unmatched EXCHANGING blocks migration.
        IF EXISTS (
            SELECT 1 FROM cloud_oauth_attempts c
            WHERE c.attempt_id LIKE 'refresh:%'
              AND c.attempt_id NOT LIKE 'refresh:provider:%'
              AND c.expires_at > v_now
              AND c.status = 'EXCHANGING'
              AND NOT EXISTS (
                  SELECT 1 FROM pg_temp.v30_mcp_key_map k
                  WHERE k.old_attempt_id = c.attempt_id
                    AND k.owner_kind = c.owner_kind
                    AND k.old_tenant_id = c.tenant_id
                    AND k.old_user_id IS NOT DISTINCT FROM c.user_id
              )
        ) THEN
            RAISE EXCEPTION 'Unmatched active EXCHANGING MCP refresh row blocks migration';
        END IF;

        INSERT INTO pg_temp.v30_mcp_refresh_updates (old_attempt_id, new_attempt_id)
        SELECT c.attempt_id, k.new_attempt_id
        FROM cloud_oauth_attempts c
        JOIN pg_temp.v30_mcp_key_map k
          ON k.old_attempt_id = c.attempt_id
         AND k.owner_kind = c.owner_kind
         AND k.old_tenant_id = c.tenant_id
         AND k.old_user_id IS NOT DISTINCT FROM c.user_id
        WHERE c.attempt_id LIKE 'refresh:%'
          AND c.attempt_id NOT LIKE 'refresh:provider:%'
          AND c.expires_at > v_now;

        DROP TABLE pg_temp.v30_mcp_key_map;

        IF EXISTS (
            SELECT 1 FROM pg_temp.v30_mcp_refresh_updates u
            WHERE u.old_attempt_id = u.new_attempt_id
        ) OR EXISTS (
            SELECT 1 FROM pg_temp.v30_mcp_refresh_updates u
            JOIN cloud_oauth_attempts existing ON existing.attempt_id = u.new_attempt_id
        ) THEN
            RAISE EXCEPTION 'Computed MCP refresh key collides with an existing attempt_id';
        END IF;
    END IF;
END
$preflight_ephemeral_and_oauth$;

-- Snapshot expected post-migration 168-bit order-independent SHA-256 checksums + counts (O(1) memory)
-- and exact NULL counts for all 10 nullable identity FK columns.
CREATE FUNCTION pg_temp.v30_hash_row(p JSONB) RETURNS TABLE (c1 BIGINT, c2 BIGINT, c3 BIGINT)
LANGUAGE sql IMMUTABLE SET search_path TO pg_catalog AS $h$
    WITH digest AS (
        SELECT pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(p::text, 'UTF8')), 'hex') AS h
    )
    SELECT ('x00' || pg_catalog.substr(h, 1, 14))::bit(64)::bigint,
           ('x00' || pg_catalog.substr(h, 15, 14))::bit(64)::bigint,
           ('x00' || pg_catalog.substr(h, 29, 14))::bit(64)::bigint
    FROM digest;
$h$;

DO $snapshot_expected$
BEGIN
    INSERT INTO pg_temp.v30_expected_nulls (metric, null_count) VALUES
        ('tenant_invitations.invited_by',       (SELECT count(*) FROM tenant_invitations WHERE invited_by IS NULL)),
        ('tenant_invitations.accepted_user_id', (SELECT count(*) FROM tenant_invitations WHERE accepted_user_id IS NULL)),
        ('cloud_device_tokens.user_id',         (SELECT count(*) FROM cloud_device_tokens WHERE user_id IS NULL)),
        ('cloud_device_auth.approved_user_id',  (SELECT count(*) FROM cloud_device_auth WHERE approved_user_id IS NULL)),
        ('cloud_providers.tenant_id',           (SELECT count(*) FROM cloud_providers WHERE tenant_id IS NULL)),
        ('cloud_providers.user_id',             (SELECT count(*) FROM cloud_providers WHERE user_id IS NULL)),
        ('cloud_environments.user_id',          (SELECT count(*) FROM cloud_environments WHERE user_id IS NULL)),
        ('cloud_oauth_attempts.user_id',        (SELECT count(*) FROM cloud_oauth_attempts WHERE user_id IS NULL)),
        ('cloud_mcp_servers.user_id',           (SELECT count(*) FROM cloud_mcp_servers WHERE user_id IS NULL)),
        ('acp_client_configs.user_id',          (SELECT count(*) FROM acp_client_configs WHERE user_id IS NULL));

    INSERT INTO pg_temp.v30_expected_checksums
    SELECT 'tenants', count(*)::bigint, coalesce(sum(h.c1::numeric), 0), coalesce(sum(h.c2::numeric), 0), coalesce(sum(h.c3::numeric), 0)
    FROM tenants t JOIN pg_temp.v30_tenant_map tm ON tm.old_id = t.tenant_id
    CROSS JOIN LATERAL pg_temp.v30_hash_row(pg_catalog.jsonb_build_array(tm.new_id, t.name, t.created_at, t.updated_at, t.deleting_at)) h;

    INSERT INTO pg_temp.v30_expected_checksums
    SELECT 'users', count(*)::bigint, coalesce(sum(h.c1::numeric), 0), coalesce(sum(h.c2::numeric), 0), coalesce(sum(h.c3::numeric), 0)
    FROM users u JOIN pg_temp.v30_user_map um ON um.old_id = u.user_id
    CROSS JOIN LATERAL pg_temp.v30_hash_row(pg_catalog.jsonb_build_array(
        um.new_id, um.new_tenant_id, um.username, um.email, um.display_name,
        pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(u.password_hash, 'UTF8')), 'hex'),
        u.password_updated_at, u.tenant_role, u.deleting_at, u.created_at
    )) h;

    INSERT INTO pg_temp.v30_expected_checksums
    SELECT 'tenant_invitations', count(*)::bigint, coalesce(sum(h.c1::numeric), 0), coalesce(sum(h.c2::numeric), 0), coalesce(sum(h.c3::numeric), 0)
    FROM tenant_invitations i
    JOIN pg_temp.v30_tenant_map tm ON tm.old_id = i.tenant_id
    LEFT JOIN pg_temp.v30_user_map um_inv ON um_inv.old_id = i.invited_by
    LEFT JOIN pg_temp.v30_user_map um_acc ON um_acc.old_id = i.accepted_user_id
    CROSS JOIN LATERAL pg_temp.v30_hash_row(pg_catalog.jsonb_build_array(
        i.invite_id, tm.new_id, i.role, i.token_hash, um_inv.new_id, i.expires_at, i.accepted_at, um_acc.new_id, i.created_at
    )) h;

    INSERT INTO pg_temp.v30_expected_checksums
    SELECT 'tenant_shared_settings', count(*)::bigint, coalesce(sum(h.c1::numeric), 0), coalesce(sum(h.c2::numeric), 0), coalesce(sum(h.c3::numeric), 0)
    FROM tenant_shared_settings s JOIN pg_temp.v30_tenant_map tm ON tm.old_id = s.tenant_id
    CROSS JOIN LATERAL pg_temp.v30_hash_row(pg_catalog.jsonb_build_array(tm.new_id, s.settings_json, s.context_dirs_json, s.revision, s.updated_at)) h;

    INSERT INTO pg_temp.v30_expected_checksums
    SELECT 'user_shared_settings', count(*)::bigint, coalesce(sum(h.c1::numeric), 0), coalesce(sum(h.c2::numeric), 0), coalesce(sum(h.c3::numeric), 0)
    FROM user_shared_settings s JOIN pg_temp.v30_user_map um ON um.old_id = s.user_id
    CROSS JOIN LATERAL pg_temp.v30_hash_row(pg_catalog.jsonb_build_array(um.new_id, s.settings_json, s.rejected_tenant_context_dirs_json, s.custom_context_dirs_json, s.revision, s.updated_at)) h;

    INSERT INTO pg_temp.v30_expected_checksums
    SELECT 'user_notification_hooks', count(*)::bigint, coalesce(sum(h.c1::numeric), 0), coalesce(sum(h.c2::numeric), 0), coalesce(sum(h.c3::numeric), 0)
    FROM user_notification_hooks n JOIN pg_temp.v30_user_map um ON um.old_id = n.user_id
    CROSS JOIN LATERAL pg_temp.v30_hash_row(pg_catalog.jsonb_build_array(n.hook_id, um.new_id, n.kind, n.name, n.environment_id, n.command, n.enabled, n.created_at, n.updated_at)) h;

    INSERT INTO pg_temp.v30_expected_checksums
    SELECT 'cloud_webauthn_credentials', count(*)::bigint, coalesce(sum(h.c1::numeric), 0), coalesce(sum(h.c2::numeric), 0), coalesce(sum(h.c3::numeric), 0)
    FROM cloud_webauthn_credentials c JOIN pg_temp.v30_user_map um ON um.old_id = c.user_id
    CROSS JOIN LATERAL pg_temp.v30_hash_row(pg_catalog.jsonb_build_array(
        c.credential_id, um.new_id, pg_catalog.encode(c.user_handle, 'hex'), c.label,
        pg_catalog.encode(c.public_key_cose, 'hex'), c.sign_count, c.transports_json, c.aaguid, c.created_at, c.last_used_at
    )) h;

    INSERT INTO pg_temp.v30_expected_checksums
    SELECT 'cloud_browser_sessions', count(*)::bigint, coalesce(sum(h.c1::numeric), 0), coalesce(sum(h.c2::numeric), 0), coalesce(sum(h.c3::numeric), 0)
    FROM cloud_browser_sessions s JOIN pg_temp.v30_user_map um ON um.old_id = s.user_id
    CROSS JOIN LATERAL pg_temp.v30_hash_row(pg_catalog.jsonb_build_array(s.session_id_hash, s.token_id, um.new_id, s.auth_method, s.created_at, s.expires_at, s.revoked_at, s.last_seen_at)) h;

    INSERT INTO pg_temp.v30_expected_checksums
    SELECT 'user_web_push_subscriptions', count(*)::bigint, coalesce(sum(h.c1::numeric), 0), coalesce(sum(h.c2::numeric), 0), coalesce(sum(h.c3::numeric), 0)
    FROM user_web_push_subscriptions p JOIN pg_temp.v30_user_map um ON um.old_id = p.user_id
    CROSS JOIN LATERAL pg_temp.v30_hash_row(pg_catalog.jsonb_build_array(
        p.binding_id, p.session_id_hash, um.new_id, p.scope_url, p.endpoint,
        p.p256dh IS NULL, pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(coalesce(p.p256dh, ''), 'UTF8')), 'hex'),
        p.auth_secret IS NULL, pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(coalesce(p.auth_secret, ''), 'UTF8')), 'hex'),
        p.enabled, p.version, p.created_at, p.updated_at
    )) h;

    INSERT INTO pg_temp.v30_expected_checksums
    SELECT 'cloud_device_tokens', count(*)::bigint, coalesce(sum(h.c1::numeric), 0), coalesce(sum(h.c2::numeric), 0), coalesce(sum(h.c3::numeric), 0)
    FROM cloud_device_tokens d LEFT JOIN pg_temp.v30_user_map um ON um.old_id = d.user_id
    CROSS JOIN LATERAL pg_temp.v30_hash_row(pg_catalog.jsonb_build_array(d.token_id, d.label, d.token_hash, d.role, um.new_id, d.bound_environment_id, d.created_at, d.expires_at, d.revoked_at, d.last_used_at)) h;

    INSERT INTO pg_temp.v30_expected_checksums
    SELECT 'cloud_device_auth', count(*)::bigint, coalesce(sum(h.c1::numeric), 0), coalesce(sum(h.c2::numeric), 0), coalesce(sum(h.c3::numeric), 0)
    FROM cloud_device_auth d LEFT JOIN pg_temp.v30_user_map um ON um.old_id = d.approved_user_id
    CROSS JOIN LATERAL pg_temp.v30_hash_row(pg_catalog.jsonb_build_array(d.device_code_hash, d.user_code, d.source, d.target_json, d.status, d.interval_seconds, d.expires_at, d.next_poll_at, um.new_id, d.target_owner_kind)) h;

    INSERT INTO pg_temp.v30_expected_checksums
    SELECT 'cloud_providers', count(*)::bigint, coalesce(sum(h.c1::numeric), 0), coalesce(sum(h.c2::numeric), 0), coalesce(sum(h.c3::numeric), 0)
    FROM cloud_providers p
    LEFT JOIN pg_temp.v30_tenant_map tm ON tm.old_id = p.tenant_id
    LEFT JOIN pg_temp.v30_user_map um ON um.old_id = p.user_id
    CROSS JOIN LATERAL pg_temp.v30_hash_row(pg_catalog.jsonb_build_array(
        p.id, p.owner_kind, tm.new_id, um.new_id, p.label, p.protocol, p.capabilities_json, p.compaction_strategy_json,
        p.base_url, p.api_key IS NULL, pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(coalesce(p.api_key, ''), 'UTF8')), 'hex'),
        p.gemini_store, p.image_model, p.extra_models_json, p.model_overrides_json, p.account_id, p.email, p.subscription_plan,
        p.access_token IS NULL, pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(coalesce(p.access_token, ''), 'UTF8')), 'hex'),
        p.refresh_token IS NULL, pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(coalesce(p.refresh_token, ''), 'UTF8')), 'hex'),
        p.id_token IS NULL, pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(coalesce(p.id_token, ''), 'UTF8')), 'hex'),
        p.expires_at, p.last_refresh_at, p.health, p.last_error, p.created_at, p.updated_at
    )) h;

    INSERT INTO pg_temp.v30_expected_checksums
    SELECT 'cloud_environments', count(*)::bigint, coalesce(sum(h.c1::numeric), 0), coalesce(sum(h.c2::numeric), 0), coalesce(sum(h.c3::numeric), 0)
    FROM cloud_environments e
    JOIN pg_temp.v30_tenant_map tm ON tm.old_id = e.tenant_id
    LEFT JOIN pg_temp.v30_user_map um ON um.old_id = e.user_id
    CROSS JOIN LATERAL pg_temp.v30_hash_row(pg_catalog.jsonb_build_array(
        e.environment_id, e.owner_kind, tm.new_id, um.new_id, e.display_name, e.custom_display_name,
        e.os_platform, e.hostname, e.auto_detected_shells_json, e.host_default_shell,
        e.revoked_at, e.last_heartbeat_at, e.created_at, e.next_connection_generation
    )) h;

    INSERT INTO pg_temp.v30_expected_checksums
    SELECT 'cloud_oauth_attempts', count(*)::bigint, coalesce(sum(h.c1::numeric), 0), coalesce(sum(h.c2::numeric), 0), coalesce(sum(h.c3::numeric), 0)
    FROM cloud_oauth_attempts a
    JOIN pg_temp.v30_tenant_map tm ON tm.old_id = a.tenant_id
    LEFT JOIN pg_temp.v30_user_map um ON um.old_id = a.user_id
    LEFT JOIN pg_temp.v30_interactive_updates i ON i.attempt_id = a.attempt_id
    LEFT JOIN pg_temp.v30_mcp_refresh_updates r ON r.old_attempt_id = a.attempt_id
    CROSS JOIN LATERAL pg_temp.v30_hash_row(pg_catalog.jsonb_build_array(
        coalesce(r.new_attempt_id, a.attempt_id), a.owner_kind, tm.new_id, um.new_id, a.state, a.target_json,
        pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(
            CASE WHEN i.new_initiator_uuid IS NOT NULL
                 THEN pg_catalog.jsonb_set(a.context_json::jsonb, '{initiator}', pg_catalog.to_jsonb(i.new_initiator_uuid), false)::text
                 ELSE a.context_json END, 'UTF8'
        )), 'hex'),
        a.status, a.result_json, a.next_poll_at, a.expires_at, a.updated_at
    )) h;

    INSERT INTO pg_temp.v30_expected_checksums
    SELECT 'cloud_mcp_servers', count(*)::bigint, coalesce(sum(h.c1::numeric), 0), coalesce(sum(h.c2::numeric), 0), coalesce(sum(h.c3::numeric), 0)
    FROM cloud_mcp_servers m
    JOIN pg_temp.v30_tenant_map tm ON tm.old_id = m.tenant_id
    LEFT JOIN pg_temp.v30_user_map um ON um.old_id = m.user_id
    CROSS JOIN LATERAL pg_temp.v30_hash_row(pg_catalog.jsonb_build_array(
        m.server_id, m.owner_kind, tm.new_id, um.new_id, m.name, m.config_json,
        pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(coalesce(m.oauth_state_json::text, ''), 'UTF8')), 'hex'),
        m.oauth_state_json IS NULL, m.generation, m.http_epoch, m.created_at, m.updated_at
    )) h;

    INSERT INTO pg_temp.v30_expected_checksums
    SELECT 'acp_client_configs', count(*)::bigint, coalesce(sum(h.c1::numeric), 0), coalesce(sum(h.c2::numeric), 0), coalesce(sum(h.c3::numeric), 0)
    FROM acp_client_configs c
    JOIN pg_temp.v30_tenant_map tm ON tm.old_id = c.tenant_id
    LEFT JOIN pg_temp.v30_user_map um ON um.old_id = c.user_id
    CROSS JOIN LATERAL pg_temp.v30_hash_row(pg_catalog.jsonb_build_array(
        c.config_id, c.owner_kind, tm.new_id, um.new_id, c.name, c.environment_id,
        c.command, c.args_json, c.defaults_json, c.cached_config_options_json, c.updated_at
    )) h;

    INSERT INTO pg_temp.v30_expected_checksums
    SELECT 'agents', count(*)::bigint, coalesce(sum(h.c1::numeric), 0), coalesce(sum(h.c2::numeric), 0), coalesce(sum(h.c3::numeric), 0)
    FROM agents a
    JOIN pg_temp.v30_tenant_map tm ON tm.old_id = a.tenant_id
    JOIN pg_temp.v30_user_map um ON um.old_id = a.owner_user_id
    CROSS JOIN LATERAL pg_temp.v30_hash_row(pg_catalog.jsonb_build_array(
        a.agent_id, a.parent_agent_id, tm.new_id, um.new_id, a.session_type, a.name,
        a.created_at, a.updated_at, a.archived_at, a.revert_clock, a.ask_clock,
        a.terminal_session_clock, a.terminal_auth_floor, a.turn_clock, a.turn_open,
        a.cwd_environment, a.cwd_path, a.provider_config, a.catalog_frontier
    )) h;

    INSERT INTO pg_temp.v30_expected_checksums
    SELECT 'pending_events', count(*)::bigint, coalesce(sum(h.c1::numeric), 0), coalesce(sum(h.c2::numeric), 0), coalesce(sum(h.c3::numeric), 0)
    FROM pending_events p JOIN pg_temp.v30_tenant_map tm ON tm.old_id = p.tenant_id
    CROSS JOIN LATERAL pg_temp.v30_hash_row(pg_catalog.jsonb_build_array(p.event_id, tm.new_id, p.terminal_environment_id, p.listeners, p.payload, p.deadline, p.created_at, p.updated_at)) h;

    INSERT INTO pg_temp.v30_expected_checksums
    SELECT 'catalog_owner_revision', count(*)::bigint, coalesce(sum(h.c1::numeric), 0), coalesce(sum(h.c2::numeric), 0), coalesce(sum(h.c3::numeric), 0)
    FROM catalog_owner_revision r
    JOIN pg_temp.v30_tenant_map tm ON tm.old_id = r.tenant_id
    JOIN pg_temp.v30_user_map um ON um.old_id = r.owner_user_id
    CROSS JOIN LATERAL pg_temp.v30_hash_row(pg_catalog.jsonb_build_array(tm.new_id, um.new_id, r.slot, r.revision::text)) h;

    INSERT INTO pg_temp.v30_expected_checksums
    SELECT 'cloud_environment_shells', count(*)::bigint, coalesce(sum(h.c1::numeric), 0), coalesce(sum(h.c2::numeric), 0), coalesce(sum(h.c3::numeric), 0)
    FROM cloud_environment_shells s
    CROSS JOIN LATERAL pg_temp.v30_hash_row(pg_catalog.jsonb_build_array(s.environment_id, s.name, s.base_shell, s.script, s.description, s.created_at, s.updated_at)) h;

    INSERT INTO pg_temp.v30_expected_checksums
    SELECT 'cloud_backend_metadata', count(*)::bigint, coalesce(sum(h.c1::numeric), 0), coalesce(sum(h.c2::numeric), 0), coalesce(sum(h.c3::numeric), 0)
    FROM cloud_backend_metadata m
    CROSS JOIN LATERAL pg_temp.v30_hash_row(pg_catalog.jsonb_build_array(m.singleton_key, m.backend_instance_id, m.created_at)) h;

    INSERT INTO pg_temp.v30_expected_checksums
    SELECT 'cloud_admin_audit_logs', count(*)::bigint, coalesce(sum(h.c1::numeric), 0), coalesce(sum(h.c2::numeric), 0), coalesce(sum(h.c3::numeric), 0)
    FROM cloud_admin_audit_logs l
    CROSS JOIN LATERAL pg_temp.v30_hash_row(pg_catalog.jsonb_build_array(l.audit_id, l.occurred_at, l.source_ip, l.action, l.target_type, l.target_id, l.outcome, l.detail_json)) h;

    INSERT INTO pg_temp.v30_expected_checksums
    SELECT 'cloud_system_policy', count(*)::bigint, coalesce(sum(h.c1::numeric), 0), coalesce(sum(h.c2::numeric), 0), coalesce(sum(h.c3::numeric), 0)
    FROM cloud_system_policy p
    CROSS JOIN LATERAL pg_temp.v30_hash_row(pg_catalog.jsonb_build_array(p.singleton, p.invitations_enabled, p.updated_at)) h;

    INSERT INTO pg_temp.v30_expected_checksums
    SELECT 'agent_commits', count(*)::bigint, coalesce(sum(h.c1::numeric), 0), coalesce(sum(h.c2::numeric), 0), coalesce(sum(h.c3::numeric), 0)
    FROM agent_commits c
    CROSS JOIN LATERAL pg_temp.v30_hash_row(pg_catalog.jsonb_build_array(c.id, c.agent_id, c.commit_index, c.part_index, c.commit_type, c.created_at, c.payload, c.source_event_id)) h;

    INSERT INTO pg_temp.v30_expected_checksums
    SELECT 'agent_frozen_outcomes', count(*)::bigint, coalesce(sum(h.c1::numeric), 0), coalesce(sum(h.c2::numeric), 0), coalesce(sum(h.c3::numeric), 0)
    FROM agent_frozen_outcomes f
    CROSS JOIN LATERAL pg_temp.v30_hash_row(pg_catalog.jsonb_build_array(f.commit_id, f.item_index, f.outcome, f.terminal_environments)) h;

    INSERT INTO pg_temp.v30_expected_checksums
    SELECT 'schedules', count(*)::bigint, coalesce(sum(h.c1::numeric), 0), coalesce(sum(h.c2::numeric), 0), coalesce(sum(h.c3::numeric), 0)
    FROM schedules s
    CROSS JOIN LATERAL pg_temp.v30_hash_row(pg_catalog.jsonb_build_array(s.schedule_id, s.root_agent_id, s.description, s.created_at, s.message, s.enabled, s.trigger_kind, s.trigger_at, s.cron, s.zone_id, s.fire_seq)) h;

    INSERT INTO pg_temp.v30_expected_checksums
    SELECT 'scheduled_jobs', count(*)::bigint, coalesce(sum(h.c1::numeric), 0), coalesce(sum(h.c2::numeric), 0), coalesce(sum(h.c3::numeric), 0)
    FROM scheduled_jobs j
    CROSS JOIN LATERAL pg_temp.v30_hash_row(pg_catalog.jsonb_build_array(j.kind, j.job_key, j.payload_json, j.revision, j.fire_seq, j.spec_type, j.cron, j.zone_id, j.interval_us, j.scheduled_at, j.ready_at, j.status, j.lease_owner, j.lease_until, j.attempt, j.max_attempts, j.last_error)) h;

    INSERT INTO pg_temp.v30_expected_checksums
    SELECT 'pg_wakeup_outbox', count(*)::bigint, coalesce(sum(h.c1::numeric), 0), coalesce(sum(h.c2::numeric), 0), coalesce(sum(h.c3::numeric), 0)
    FROM pg_wakeup_outbox w
    CROSS JOIN LATERAL pg_temp.v30_hash_row(pg_catalog.jsonb_build_array(w.id, w.agent_id, w.command_id, w.payload_json, w.claim_token, w.claim_until, w.attempts, w.next_attempt_at, w.not_after_ms, w.dead_letter_error, w.created_at)) h;

    IF pg_catalog.to_regclass('subagent_directory') IS NOT NULL THEN
        INSERT INTO pg_temp.v30_expected_checksums
        SELECT 'subagent_directory', count(*)::bigint, coalesce(sum(h.c1::numeric), 0), coalesce(sum(h.c2::numeric), 0), coalesce(sum(h.c3::numeric), 0)
        FROM subagent_directory d
        CROSS JOIN LATERAL pg_temp.v30_hash_row(pg_catalog.jsonb_build_array(d.agent_id, d.parent_agent_id, d.child_count, d.activity_at, d.awaiting)) h;
    END IF;
END
$snapshot_expected$;

-- Step 4 (mutations): clear expired challenges, drop only the 27 staged identity FKs,
-- pause only the 3 identity/owner triggers, add nullable login columns, and remap all 20 tables.
DO $clear_drop_and_pause$
DECLARE
    v_schema TEXT := pg_catalog.current_schema();
    v_deleted BIGINT;
    v_expected BIGINT;
    v_rec RECORD;
BEGIN
    DELETE FROM cloud_passkey_challenges WHERE expires_at <= pg_catalog.statement_timestamp();
    GET DIAGNOSTICS v_deleted = ROW_COUNT;
    SELECT val INTO STRICT v_expected FROM pg_temp.v30_migration_metrics WHERE key = 'passkey_challenges_to_delete';
    IF v_deleted <> v_expected OR EXISTS (SELECT 1 FROM cloud_passkey_challenges) THEN
        RAISE EXCEPTION 'Unexpected cloud_passkey_challenges cleanup count';
    END IF;

    FOR v_rec IN SELECT relname, conname FROM pg_temp.v30_identity_fks ORDER BY relname, conname LOOP
        EXECUTE pg_catalog.format('ALTER TABLE %I.%I DROP CONSTRAINT %I', v_schema, v_rec.relname, v_rec.conname);
    END LOOP;

    FOR v_rec IN SELECT relname, tgname FROM pg_temp.v30_paused_triggers ORDER BY relname, tgname LOOP
        EXECUTE pg_catalog.format('ALTER TABLE %I.%I DISABLE TRIGGER %I', v_schema, v_rec.relname, v_rec.tgname);
    END LOOP;
END
$clear_drop_and_pause$;

ALTER TABLE users
    ADD COLUMN username TEXT COLLATE "C",
    ADD COLUMN email TEXT COLLATE "C";

DO $remap_identities$
DECLARE
    v_cnt BIGINT;
    v_expected BIGINT;
BEGIN
    -- 1. tenants
    SELECT count(*) INTO v_expected FROM tenants;
    UPDATE tenants t SET tenant_id = tm.new_id FROM pg_temp.v30_tenant_map tm WHERE t.tenant_id = tm.old_id;
    GET DIAGNOSTICS v_cnt = ROW_COUNT;
    IF v_cnt <> v_expected THEN RAISE EXCEPTION 'tenants update count mismatch'; END IF;

    -- 2. users (PK, FK, username, email, display_name)
    SELECT count(*) INTO v_expected FROM users;
    UPDATE users u
    SET user_id = um.new_id,
        tenant_id = um.new_tenant_id,
        username = um.username,
        email = um.email,
        display_name = um.display_name
    FROM pg_temp.v30_user_map um
    WHERE u.user_id = um.old_id;
    GET DIAGNOSTICS v_cnt = ROW_COUNT;
    IF v_cnt <> v_expected THEN RAISE EXCEPTION 'users update count mismatch'; END IF;

    -- 3. tenant_invitations (independent LEFT JOIN for invited_by and accepted_user_id)
    SELECT count(*) INTO v_expected FROM tenant_invitations;
    WITH mapped AS (
        SELECT i.ctid AS row_ctid,
               tm.new_id AS new_tenant_id,
               um_inv.new_id AS new_invited_by,
               um_acc.new_id AS new_accepted_user_id,
               i.invited_by IS NOT NULL AS had_inv,
               i.accepted_user_id IS NOT NULL AS had_acc
        FROM tenant_invitations i
        JOIN pg_temp.v30_tenant_map tm ON tm.old_id = i.tenant_id
        LEFT JOIN pg_temp.v30_user_map um_inv ON um_inv.old_id = i.invited_by
        LEFT JOIN pg_temp.v30_user_map um_acc ON um_acc.old_id = i.accepted_user_id
    )
    UPDATE tenant_invitations i
    SET tenant_id = m.new_tenant_id,
        invited_by = m.new_invited_by,
        accepted_user_id = m.new_accepted_user_id
    FROM mapped m
    WHERE i.ctid = m.row_ctid
      AND (NOT m.had_inv OR m.new_invited_by IS NOT NULL)
      AND (NOT m.had_acc OR m.new_accepted_user_id IS NOT NULL);
    GET DIAGNOSTICS v_cnt = ROW_COUNT;
    IF v_cnt <> v_expected THEN RAISE EXCEPTION 'tenant_invitations update count mismatch'; END IF;

    -- 4. tenant_shared_settings
    SELECT count(*) INTO v_expected FROM tenant_shared_settings;
    UPDATE tenant_shared_settings s SET tenant_id = tm.new_id FROM pg_temp.v30_tenant_map tm WHERE s.tenant_id = tm.old_id;
    GET DIAGNOSTICS v_cnt = ROW_COUNT;
    IF v_cnt <> v_expected THEN RAISE EXCEPTION 'tenant_shared_settings update count mismatch'; END IF;

    -- 5. user_shared_settings
    SELECT count(*) INTO v_expected FROM user_shared_settings;
    UPDATE user_shared_settings s SET user_id = um.new_id FROM pg_temp.v30_user_map um WHERE s.user_id = um.old_id;
    GET DIAGNOSTICS v_cnt = ROW_COUNT;
    IF v_cnt <> v_expected THEN RAISE EXCEPTION 'user_shared_settings update count mismatch'; END IF;

    -- 6. user_notification_hooks
    SELECT count(*) INTO v_expected FROM user_notification_hooks;
    UPDATE user_notification_hooks h SET user_id = um.new_id FROM pg_temp.v30_user_map um WHERE h.user_id = um.old_id;
    GET DIAGNOSTICS v_cnt = ROW_COUNT;
    IF v_cnt <> v_expected THEN RAISE EXCEPTION 'user_notification_hooks update count mismatch'; END IF;

    -- 7. cloud_webauthn_credentials (preserve user_handle bytes, public_key_cose and sign_count)
    SELECT count(*) INTO v_expected FROM cloud_webauthn_credentials;
    UPDATE cloud_webauthn_credentials c SET user_id = um.new_id FROM pg_temp.v30_user_map um WHERE c.user_id = um.old_id;
    GET DIAGNOSTICS v_cnt = ROW_COUNT;
    IF v_cnt <> v_expected THEN RAISE EXCEPTION 'cloud_webauthn_credentials update count mismatch'; END IF;

    -- 8. cloud_browser_sessions
    SELECT count(*) INTO v_expected FROM cloud_browser_sessions;
    UPDATE cloud_browser_sessions s SET user_id = um.new_id FROM pg_temp.v30_user_map um WHERE s.user_id = um.old_id;
    GET DIAGNOSTICS v_cnt = ROW_COUNT;
    IF v_cnt <> v_expected THEN RAISE EXCEPTION 'cloud_browser_sessions update count mismatch'; END IF;

    -- 9. user_web_push_subscriptions
    SELECT count(*) INTO v_expected FROM user_web_push_subscriptions;
    UPDATE user_web_push_subscriptions p SET user_id = um.new_id FROM pg_temp.v30_user_map um WHERE p.user_id = um.old_id;
    GET DIAGNOSTICS v_cnt = ROW_COUNT;
    IF v_cnt <> v_expected THEN RAISE EXCEPTION 'user_web_push_subscriptions update count mismatch'; END IF;

    -- 10. cloud_device_tokens (personal only; EnvironmentAgent rows stay user_id IS NULL)
    SELECT count(*) INTO v_expected FROM cloud_device_tokens WHERE user_id IS NOT NULL;
    UPDATE cloud_device_tokens d SET user_id = um.new_id FROM pg_temp.v30_user_map um WHERE d.user_id = um.old_id;
    GET DIAGNOSTICS v_cnt = ROW_COUNT;
    IF v_cnt <> v_expected THEN RAISE EXCEPTION 'cloud_device_tokens update count mismatch'; END IF;

    -- 11. cloud_device_auth (approved rows only)
    SELECT count(*) INTO v_expected FROM cloud_device_auth WHERE approved_user_id IS NOT NULL;
    UPDATE cloud_device_auth d SET approved_user_id = um.new_id FROM pg_temp.v30_user_map um WHERE d.approved_user_id = um.old_id;
    GET DIAGNOSTICS v_cnt = ROW_COUNT;
    IF v_cnt <> v_expected THEN RAISE EXCEPTION 'cloud_device_auth update count mismatch'; END IF;

    -- 12. cloud_providers (skip platform rows; cloud_providers_require_label remains enabled)
    SELECT count(*) INTO v_expected FROM cloud_providers WHERE owner_kind <> 'platform';
    WITH mapped AS (
        SELECT p.ctid AS row_ctid, tm.new_id AS new_tenant_id, um.new_id AS new_user_id, p.user_id IS NOT NULL AS had_user
        FROM cloud_providers p
        JOIN pg_temp.v30_tenant_map tm ON tm.old_id = p.tenant_id
        LEFT JOIN pg_temp.v30_user_map um ON um.old_id = p.user_id
        WHERE p.owner_kind <> 'platform'
    )
    UPDATE cloud_providers p
    SET tenant_id = m.new_tenant_id,
        user_id = m.new_user_id
    FROM mapped m
    WHERE p.ctid = m.row_ctid
      AND (NOT m.had_user OR m.new_user_id IS NOT NULL);
    GET DIAGNOSTICS v_cnt = ROW_COUNT;
    IF v_cnt <> v_expected THEN RAISE EXCEPTION 'cloud_providers update count mismatch'; END IF;

    -- 13. cloud_environments
    SELECT count(*) INTO v_expected FROM cloud_environments;
    WITH mapped AS (
        SELECT e.ctid AS row_ctid, tm.new_id AS new_tenant_id, um.new_id AS new_user_id, e.user_id IS NOT NULL AS had_user
        FROM cloud_environments e
        JOIN pg_temp.v30_tenant_map tm ON tm.old_id = e.tenant_id
        LEFT JOIN pg_temp.v30_user_map um ON um.old_id = e.user_id
    )
    UPDATE cloud_environments e
    SET tenant_id = m.new_tenant_id,
        user_id = m.new_user_id
    FROM mapped m
    WHERE e.ctid = m.row_ctid
      AND (NOT m.had_user OR m.new_user_id IS NOT NULL);
    GET DIAGNOSTICS v_cnt = ROW_COUNT;
    IF v_cnt <> v_expected THEN RAISE EXCEPTION 'cloud_environments update count mismatch'; END IF;

    -- 14. cloud_oauth_attempts (tenant_id, user_id, interactive initiator, and matched MCP refresh attempt_id)
    SELECT count(*) INTO v_expected FROM cloud_oauth_attempts;
    WITH mapped AS (
        SELECT a.ctid AS row_ctid,
               coalesce(r.new_attempt_id, a.attempt_id) AS new_attempt_id,
               tm.new_id AS new_tenant_id,
               um.new_id AS new_user_id,
               i.new_initiator_uuid,
               a.user_id IS NOT NULL AS had_user
        FROM cloud_oauth_attempts a
        JOIN pg_temp.v30_tenant_map tm ON tm.old_id = a.tenant_id
        LEFT JOIN pg_temp.v30_user_map um ON um.old_id = a.user_id
        LEFT JOIN pg_temp.v30_interactive_updates i ON i.attempt_id = a.attempt_id
        LEFT JOIN pg_temp.v30_mcp_refresh_updates r ON r.old_attempt_id = a.attempt_id
    )
    UPDATE cloud_oauth_attempts a
    SET attempt_id = m.new_attempt_id,
        tenant_id = m.new_tenant_id,
        user_id = m.new_user_id,
        context_json = CASE
            WHEN m.new_initiator_uuid IS NOT NULL
            THEN pg_catalog.jsonb_set(a.context_json::jsonb, '{initiator}', pg_catalog.to_jsonb(m.new_initiator_uuid), false)::text
            ELSE a.context_json
        END
    FROM mapped m
    WHERE a.ctid = m.row_ctid
      AND (NOT m.had_user OR m.new_user_id IS NOT NULL);
    GET DIAGNOSTICS v_cnt = ROW_COUNT;
    IF v_cnt <> v_expected THEN RAISE EXCEPTION 'cloud_oauth_attempts update count mismatch'; END IF;

    -- 15. cloud_mcp_servers
    SELECT count(*) INTO v_expected FROM cloud_mcp_servers;
    WITH mapped AS (
        SELECT m.ctid AS row_ctid, tm.new_id AS new_tenant_id, um.new_id AS new_user_id, m.user_id IS NOT NULL AS had_user
        FROM cloud_mcp_servers m
        JOIN pg_temp.v30_tenant_map tm ON tm.old_id = m.tenant_id
        LEFT JOIN pg_temp.v30_user_map um ON um.old_id = m.user_id
    )
    UPDATE cloud_mcp_servers m
    SET tenant_id = mp.new_tenant_id,
        user_id = mp.new_user_id
    FROM mapped mp
    WHERE m.ctid = mp.row_ctid
      AND (NOT mp.had_user OR mp.new_user_id IS NOT NULL);
    GET DIAGNOSTICS v_cnt = ROW_COUNT;
    IF v_cnt <> v_expected THEN RAISE EXCEPTION 'cloud_mcp_servers update count mismatch'; END IF;

    -- 16. acp_client_configs
    SELECT count(*) INTO v_expected FROM acp_client_configs;
    WITH mapped AS (
        SELECT c.ctid AS row_ctid, tm.new_id AS new_tenant_id, um.new_id AS new_user_id, c.user_id IS NOT NULL AS had_user
        FROM acp_client_configs c
        JOIN pg_temp.v30_tenant_map tm ON tm.old_id = c.tenant_id
        LEFT JOIN pg_temp.v30_user_map um ON um.old_id = c.user_id
    )
    UPDATE acp_client_configs c
    SET tenant_id = m.new_tenant_id,
        user_id = m.new_user_id
    FROM mapped m
    WHERE c.ctid = m.row_ctid
      AND (NOT m.had_user OR m.new_user_id IS NOT NULL);
    GET DIAGNOSTICS v_cnt = ROW_COUNT;
    IF v_cnt <> v_expected THEN RAISE EXCEPTION 'acp_client_configs update count mismatch'; END IF;

    -- 17. agents (both tenant_id and owner_user_id together; catalog and subagent_directory triggers do not fire)
    SELECT count(*) INTO v_expected FROM agents;
    UPDATE agents a
    SET tenant_id = tm.new_id,
        owner_user_id = um.new_id
    FROM pg_temp.v30_tenant_map tm, pg_temp.v30_user_map um
    WHERE a.tenant_id = tm.old_id AND a.owner_user_id = um.old_id;
    GET DIAGNOSTICS v_cnt = ROW_COUNT;
    IF v_cnt <> v_expected THEN RAISE EXCEPTION 'agents update count mismatch'; END IF;

    -- 18. pending_events (preserve terminal_environment_id)
    SELECT count(*) INTO v_expected FROM pending_events;
    UPDATE pending_events p SET tenant_id = tm.new_id FROM pg_temp.v30_tenant_map tm WHERE p.tenant_id = tm.old_id;
    GET DIAGNOSTICS v_cnt = ROW_COUNT;
    IF v_cnt <> v_expected THEN RAISE EXCEPTION 'pending_events update count mismatch'; END IF;

    -- 19. catalog_owner_revision (v27: preserve all 32 slots and xid8 revisions)
    SELECT count(*) INTO v_expected FROM catalog_owner_revision;
    UPDATE catalog_owner_revision r
    SET tenant_id = tm.new_id,
        owner_user_id = um.new_id
    FROM pg_temp.v30_tenant_map tm, pg_temp.v30_user_map um
    WHERE r.tenant_id = tm.old_id AND r.owner_user_id = um.old_id;
    GET DIAGNOSTICS v_cnt = ROW_COUNT;
    IF v_cnt <> v_expected THEN RAISE EXCEPTION 'catalog_owner_revision update count mismatch'; END IF;
END
$remap_identities$;

-- Restore the 3 paused triggers to their exact original tgenabled mode and restore + VALIDATE all 27 FKs.
DO $restore_triggers_and_fks$
DECLARE
    v_schema TEXT := pg_catalog.current_schema();
    v_rec RECORD;
BEGIN
    FOR v_rec IN SELECT relname, tgname, tgenabled FROM pg_temp.v30_paused_triggers ORDER BY relname, tgname LOOP
        IF v_rec.tgenabled = 'A' THEN
            EXECUTE pg_catalog.format('ALTER TABLE %I.%I ENABLE ALWAYS TRIGGER %I', v_schema, v_rec.relname, v_rec.tgname);
        ELSE
            EXECUTE pg_catalog.format('ALTER TABLE %I.%I ENABLE TRIGGER %I', v_schema, v_rec.relname, v_rec.tgname);
        END IF;
    END LOOP;

    FOR v_rec IN SELECT relname, conname, condef FROM pg_temp.v30_identity_fks ORDER BY relname, conname LOOP
        EXECUTE pg_catalog.format('ALTER TABLE %I.%I ADD CONSTRAINT %I %s NOT VALID', v_schema, v_rec.relname, v_rec.conname, v_rec.condef);
        EXECUTE pg_catalog.format('ALTER TABLE %I.%I VALIDATE CONSTRAINT %I', v_schema, v_rec.relname, v_rec.conname);
    END LOOP;
END
$restore_triggers_and_fks$;

-- Step 7: Install shared final v30 constraints and defaults (must exist in the same release tree).
\ir ../../backend/persistence/src/main/resources/cloud-v30.sql

-- Re-verify v29 isolation, policies, views, functions, and grants after DDL.
\ir ../../backend/persistence/src/main/resources/cloud-v29-isolation.sql
\ir ../../backend/persistence/src/main/resources/cloud-v29-verify.sql

\endif

-- Post-migration verification (runs on both v29->v30 upgrade and v30 verify-only re-entry).
DO $verify_v30_contracts$
DECLARE
    v_ws CONSTANT TEXT := U&'\0009\000A\000B\000C\000D\001C\001D\001E\001F\0020\00A0\1680\2000\2001\2002\2003\2004\2005\2006\2007\2008\2009\200A\2028\2029\202F\205F\3000';
    v_ctrl_re CONSTANT TEXT := U&'[\0001-\001F\007F-\009F]';
    v_uuid_re CONSTANT TEXT := '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$';
    v_ascii_re CONSTANT TEXT := '^[!-~]{1,254}$';
    v_user_re CONSTANT TEXT := '^[a-z0-9][a-z0-9._-]{0,63}$';
    v_local_re CONSTANT TEXT := '^[a-z0-9_+%-]+(\.[a-z0-9_+%-]+)*$';
    v_domain_re CONSTANT TEXT := '^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?(\.[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?)+$';
    v_c_coll OID := (
        SELECT oid FROM pg_catalog.pg_collation
        WHERE collnamespace = 'pg_catalog'::regnamespace AND collname = 'C'
    );
    v_ns OID := (SELECT oid FROM pg_catalog.pg_namespace WHERE nspname = pg_catalog.current_schema());
    v_col TEXT;
    v_tbl TEXT;
BEGIN
    IF v_c_coll IS NULL THEN
        RAISE EXCEPTION 'Missing pg_catalog."C" collation';
    END IF;

    -- Verify root PK defaults (gen_random_uuid()::text) and validated CHECK constraints on UUID/login/display columns.
    FOR v_tbl, v_col IN
        SELECT x.tbl, x.col FROM (VALUES ('tenants', 'tenant_id'), ('users', 'user_id')) AS x(tbl, col)
    LOOP
        IF NOT EXISTS (
            SELECT FROM pg_catalog.pg_attribute a
            JOIN pg_catalog.pg_attrdef d ON d.adrelid = a.attrelid AND d.adnum = a.attnum
            WHERE a.attrelid = pg_catalog.format('%I.%I', pg_catalog.current_schema(), v_tbl)::regclass
              AND a.attname = v_col AND NOT a.attisdropped AND a.attnotnull
              AND a.atttypid = 'pg_catalog.text'::regtype
              AND pg_catalog.pg_get_expr(d.adbin, d.adrelid) IN (
                  'gen_random_uuid()::text', 'pg_catalog.gen_random_uuid()::text',
                  '(gen_random_uuid())::text', '(pg_catalog.gen_random_uuid())::text'
              )
        ) OR NOT EXISTS (
            SELECT FROM pg_catalog.pg_constraint k
            JOIN pg_catalog.pg_attribute a ON a.attrelid = k.conrelid AND a.attname = v_col AND NOT a.attisdropped
            WHERE k.conrelid = pg_catalog.format('%I.%I', pg_catalog.current_schema(), v_tbl)::regclass
              AND k.contype = 'c' AND k.convalidated AND NOT k.condeferrable
              AND a.attnum = ANY(k.conkey)
        ) THEN
            RAISE EXCEPTION 'Missing v30 UUID DEFAULT or validated CHECK on %.%', v_tbl, v_col;
        END IF;
    END LOOP;

    -- Verify users.username & users.email: TEXT COLLATE "C", nullability, no default, UNIQUE (NULLS DISTINCT), validated CHECK.
    FOREACH v_col IN ARRAY ARRAY['username', 'email'] LOOP
        IF NOT EXISTS (
            SELECT FROM pg_catalog.pg_attribute a
            WHERE a.attrelid = 'users'::regclass AND a.attname = v_col AND NOT a.attisdropped
              AND a.atttypid = 'pg_catalog.text'::regtype
              AND a.attcollation = v_c_coll
              AND a.attnotnull = (v_col = 'username')
              AND NOT a.atthasdef AND a.attgenerated = '' AND a.attidentity = ''
        ) OR NOT EXISTS (
            SELECT FROM pg_catalog.pg_constraint k
            JOIN pg_catalog.pg_index x ON x.indexrelid = k.conindid
            JOIN pg_catalog.pg_attribute a ON a.attrelid = 'users'::regclass AND a.attname = v_col AND NOT a.attisdropped
            WHERE k.conrelid = 'users'::regclass AND k.contype = 'u' AND k.convalidated AND NOT k.condeferrable
              AND k.conkey = ARRAY[a.attnum]
              AND x.indisunique AND x.indisvalid AND x.indisready AND x.indislive
              AND NOT x.indnullsnotdistinct
              AND (
                  SELECT pg_catalog.array_agg(u.coll ORDER BY u.ord)
                  FROM pg_catalog.unnest(x.indcollation::oid[]) WITH ORDINALITY AS u(coll, ord)
              ) = ARRAY[v_c_coll]
        ) OR NOT EXISTS (
            SELECT FROM pg_catalog.pg_constraint k
            JOIN pg_catalog.pg_attribute a ON a.attrelid = 'users'::regclass AND a.attname = v_col AND NOT a.attisdropped
            WHERE k.conrelid = 'users'::regclass AND k.contype = 'c' AND k.convalidated AND NOT k.condeferrable
              AND a.attnum = ANY(k.conkey)
        ) THEN
            RAISE EXCEPTION 'Invalid v30 column, collation, UNIQUE or CHECK contract on users.%', v_col;
        END IF;
    END LOOP;

    IF NOT EXISTS (
        SELECT FROM pg_catalog.pg_constraint k
        JOIN pg_catalog.pg_attribute a ON a.attrelid = 'users'::regclass AND a.attname = 'display_name' AND NOT a.attisdropped
        WHERE k.conrelid = 'users'::regclass AND k.contype = 'c' AND k.convalidated AND NOT k.condeferrable
          AND a.attnum = ANY(k.conkey)
    ) THEN
        RAISE EXCEPTION 'Missing validated CHECK on users.display_name';
    END IF;

    -- Data domain verification across all live rows.
    IF EXISTS (SELECT 1 FROM tenants WHERE tenant_id COLLATE "C" !~ v_uuid_re)
       OR EXISTS (SELECT 1 FROM users WHERE user_id COLLATE "C" !~ v_uuid_re)
       OR EXISTS (SELECT 1 FROM users WHERE tenant_id COLLATE "C" !~ v_uuid_re) THEN
        RAISE EXCEPTION 'Non-canonical UUID found in tenants or users';
    END IF;
    IF EXISTS (
        SELECT 1 FROM users
        WHERE username COLLATE "C" !~ v_ascii_re
           OR username COLLATE "C" !~ v_user_re
           OR username COLLATE "C" ~ v_uuid_re
    ) THEN
        RAISE EXCEPTION 'Invalid canonical username found in users';
    END IF;
    IF EXISTS (
        SELECT 1 FROM users
        WHERE email IS NOT NULL AND (
            email COLLATE "C" !~ v_ascii_re
            OR pg_catalog.strpos(email COLLATE "C", '@') NOT BETWEEN 2 AND 65
            OR pg_catalog.strpos(pg_catalog.substr(email COLLATE "C", pg_catalog.strpos(email COLLATE "C", '@') + 1), '@') <> 0
            OR pg_catalog.substr(email COLLATE "C", 1, pg_catalog.strpos(email COLLATE "C", '@') - 1) COLLATE "C" !~ v_local_re
            OR pg_catalog.substr(email COLLATE "C", pg_catalog.strpos(email COLLATE "C", '@') + 1) COLLATE "C" !~ v_domain_re
        )
    ) THEN
        RAISE EXCEPTION 'Invalid canonical email found in users';
    END IF;
    IF EXISTS (
        SELECT 1 FROM users
        WHERE pg_catalog.btrim(display_name, v_ws) IS DISTINCT FROM display_name
           OR display_name = ''
           OR display_name ~ v_ctrl_re
    ) THEN
        RAISE EXCEPTION 'Invalid display_name found in users';
    END IF;

    -- Confirm all 27 identity FKs are present, validated, and non-deferrable, and all 3 paused triggers
    -- plus the 5 kept triggers are enabled.
    IF (
        SELECT count(*) FROM pg_catalog.pg_constraint k
        WHERE k.contype = 'f' AND k.convalidated AND NOT k.condeferrable AND NOT k.condeferred
          AND k.confrelid IN ('tenants'::regclass, 'users'::regclass)
    ) <> 27 THEN
        RAISE EXCEPTION 'Expected exactly 27 validated identity FKs after v30 upgrade';
    END IF;
    IF EXISTS (
        SELECT 1 FROM pg_temp.v30_paused_triggers p
        LEFT JOIN pg_catalog.pg_class c ON c.relnamespace = v_ns AND c.relname = p.relname
        LEFT JOIN pg_catalog.pg_trigger t ON t.tgrelid = c.oid AND t.tgname = p.tgname AND NOT t.tgisinternal
        WHERE t.oid IS NULL OR t.tgenabled IS DISTINCT FROM p.tgenabled
    ) THEN
        RAISE EXCEPTION 'Paused trigger was not restored to its original enabled mode';
    END IF;
    IF (
        SELECT count(*) FROM pg_catalog.pg_trigger t
        JOIN pg_catalog.pg_class c ON c.oid = t.tgrelid
        WHERE c.relnamespace = v_ns AND NOT t.tgisinternal AND t.tgenabled IN ('O', 'A')
          AND (c.relname, t.tgname) IN (
              ('tenants', 'tenants_fixed_identity'),
              ('users', 'users_fixed_identity'),
              ('agents', 'agents_require_owner'),
              ('cloud_providers', 'cloud_providers_require_label'),
              ('schedules', 'schedules_require_root_agent'),
              ('users', 'users_init_catalog_owner_revision'),
              ('agents', 'agents_catalog_revision_changed'),
              ('agents', 'agents_catalog_revision_deleted')
          )
    ) <> 8 THEN
        RAISE EXCEPTION 'Missing or disabled required trigger after v30 verification';
    END IF;

    -- Verify catalog_owner_revision 32-slot parity, frontier parity, parent/child ownership,
    -- and active non-empty tenant owner invariant.
    IF EXISTS (
        SELECT FROM agents child JOIN agents parent ON parent.agent_id = child.parent_agent_id
        WHERE (child.tenant_id, child.owner_user_id) IS DISTINCT FROM (parent.tenant_id, parent.owner_user_id)
    ) OR EXISTS (
        SELECT FROM tenants t
        WHERE t.deleting_at IS NULL
          AND EXISTS (SELECT 1 FROM users u WHERE u.tenant_id = t.tenant_id)
          AND NOT EXISTS (
              SELECT 1 FROM users u
              WHERE u.tenant_id = t.tenant_id AND u.deleting_at IS NULL AND u.tenant_role = 'owner'
          )
    ) OR EXISTS (
        SELECT FROM users u
        WHERE (
            SELECT count(*) FROM catalog_owner_revision r
            WHERE r.tenant_id = u.tenant_id AND r.owner_user_id = u.user_id
        ) <> 32
    ) OR EXISTS (
        SELECT FROM catalog_owner_revision r
        WHERE NOT EXISTS (
            SELECT 1 FROM users u WHERE u.tenant_id = r.tenant_id AND u.user_id = r.owner_user_id
        )
    ) OR EXISTS (
        SELECT FROM agents a
        WHERE (a.parent_agent_id IS NULL AND a.catalog_frontier IS DISTINCT FROM agent_history_frontier(a.agent_id))
           OR (a.parent_agent_id IS NOT NULL AND a.catalog_frontier IS NOT NULL)
    ) THEN
        RAISE EXCEPTION 'Post-migration ownership, tenant owner or catalog parity check failed';
    END IF;
END
$verify_v30_contracts$;

\if :upgrade
-- Reconcile every table checksum, NULL count, mapping bijection, and bump schema_version 29 -> 30.
DO $reconcile_and_bump$
DECLARE
    v_tbl TEXT;
    v_exp RECORD;
    v_cnt BIGINT;
    v_c1 NUMERIC;
    v_c2 NUMERIC;
    v_c3 NUMERIC;
    v_null_rec RECORD;
    v_actual_nulls BIGINT;
    v_changed INTEGER;
BEGIN
    IF (SELECT count(*) FROM pg_temp.v30_tenant_map) <> (SELECT count(DISTINCT new_id) FROM pg_temp.v30_tenant_map)
       OR (SELECT count(*) FROM pg_temp.v30_user_map) <> (SELECT count(DISTINCT new_id) FROM pg_temp.v30_user_map) THEN
        RAISE EXCEPTION 'Identity mapping is not bijective';
    END IF;

    IF EXISTS (SELECT 1 FROM cloud_passkey_challenges) THEN
        RAISE EXCEPTION 'cloud_passkey_challenges must be empty after upgrade';
    END IF;

    FOR v_null_rec IN SELECT metric, null_count FROM pg_temp.v30_expected_nulls ORDER BY metric LOOP
        EXECUTE pg_catalog.format(
            'SELECT count(*) FROM %I.%I WHERE %I IS NULL',
            pg_catalog.current_schema(),
            pg_catalog.split_part(v_null_rec.metric, '.', 1),
            pg_catalog.split_part(v_null_rec.metric, '.', 2)
        ) INTO v_actual_nulls;
        IF v_actual_nulls IS DISTINCT FROM v_null_rec.null_count THEN
            RAISE EXCEPTION 'NULL count mismatch for %', v_null_rec.metric;
        END IF;
    END LOOP;

    FOR v_exp IN SELECT * FROM pg_temp.v30_expected_checksums ORDER BY table_name LOOP
        CASE v_exp.table_name
            WHEN 'tenants' THEN
                SELECT count(*)::bigint, coalesce(sum(h.c1::numeric), 0), coalesce(sum(h.c2::numeric), 0), coalesce(sum(h.c3::numeric), 0)
                INTO v_cnt, v_c1, v_c2, v_c3 FROM tenants t
                CROSS JOIN LATERAL pg_temp.v30_hash_row(pg_catalog.jsonb_build_array(t.tenant_id, t.name, t.created_at, t.updated_at, t.deleting_at)) h;
            WHEN 'users' THEN
                SELECT count(*)::bigint, coalesce(sum(h.c1::numeric), 0), coalesce(sum(h.c2::numeric), 0), coalesce(sum(h.c3::numeric), 0)
                INTO v_cnt, v_c1, v_c2, v_c3 FROM users u
                CROSS JOIN LATERAL pg_temp.v30_hash_row(pg_catalog.jsonb_build_array(
                    u.user_id, u.tenant_id, u.username, u.email, u.display_name,
                    pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(u.password_hash, 'UTF8')), 'hex'),
                    u.password_updated_at, u.tenant_role, u.deleting_at, u.created_at
                )) h;
            WHEN 'tenant_invitations' THEN
                SELECT count(*)::bigint, coalesce(sum(h.c1::numeric), 0), coalesce(sum(h.c2::numeric), 0), coalesce(sum(h.c3::numeric), 0)
                INTO v_cnt, v_c1, v_c2, v_c3 FROM tenant_invitations i
                CROSS JOIN LATERAL pg_temp.v30_hash_row(pg_catalog.jsonb_build_array(i.invite_id, i.tenant_id, i.role, i.token_hash, i.invited_by, i.expires_at, i.accepted_at, i.accepted_user_id, i.created_at)) h;
            WHEN 'tenant_shared_settings' THEN
                SELECT count(*)::bigint, coalesce(sum(h.c1::numeric), 0), coalesce(sum(h.c2::numeric), 0), coalesce(sum(h.c3::numeric), 0)
                INTO v_cnt, v_c1, v_c2, v_c3 FROM tenant_shared_settings s
                CROSS JOIN LATERAL pg_temp.v30_hash_row(pg_catalog.jsonb_build_array(s.tenant_id, s.settings_json, s.context_dirs_json, s.revision, s.updated_at)) h;
            WHEN 'user_shared_settings' THEN
                SELECT count(*)::bigint, coalesce(sum(h.c1::numeric), 0), coalesce(sum(h.c2::numeric), 0), coalesce(sum(h.c3::numeric), 0)
                INTO v_cnt, v_c1, v_c2, v_c3 FROM user_shared_settings s
                CROSS JOIN LATERAL pg_temp.v30_hash_row(pg_catalog.jsonb_build_array(s.user_id, s.settings_json, s.rejected_tenant_context_dirs_json, s.custom_context_dirs_json, s.revision, s.updated_at)) h;
            WHEN 'user_notification_hooks' THEN
                SELECT count(*)::bigint, coalesce(sum(h.c1::numeric), 0), coalesce(sum(h.c2::numeric), 0), coalesce(sum(h.c3::numeric), 0)
                INTO v_cnt, v_c1, v_c2, v_c3 FROM user_notification_hooks n
                CROSS JOIN LATERAL pg_temp.v30_hash_row(pg_catalog.jsonb_build_array(n.hook_id, n.user_id, n.kind, n.name, n.environment_id, n.command, n.enabled, n.created_at, n.updated_at)) h;
            WHEN 'cloud_webauthn_credentials' THEN
                SELECT count(*)::bigint, coalesce(sum(h.c1::numeric), 0), coalesce(sum(h.c2::numeric), 0), coalesce(sum(h.c3::numeric), 0)
                INTO v_cnt, v_c1, v_c2, v_c3 FROM cloud_webauthn_credentials c
                CROSS JOIN LATERAL pg_temp.v30_hash_row(pg_catalog.jsonb_build_array(
                    c.credential_id, c.user_id, pg_catalog.encode(c.user_handle, 'hex'), c.label,
                    pg_catalog.encode(c.public_key_cose, 'hex'), c.sign_count, c.transports_json, c.aaguid, c.created_at, c.last_used_at
                )) h;
            WHEN 'cloud_browser_sessions' THEN
                SELECT count(*)::bigint, coalesce(sum(h.c1::numeric), 0), coalesce(sum(h.c2::numeric), 0), coalesce(sum(h.c3::numeric), 0)
                INTO v_cnt, v_c1, v_c2, v_c3 FROM cloud_browser_sessions s
                CROSS JOIN LATERAL pg_temp.v30_hash_row(pg_catalog.jsonb_build_array(s.session_id_hash, s.token_id, s.user_id, s.auth_method, s.created_at, s.expires_at, s.revoked_at, s.last_seen_at)) h;
            WHEN 'user_web_push_subscriptions' THEN
                SELECT count(*)::bigint, coalesce(sum(h.c1::numeric), 0), coalesce(sum(h.c2::numeric), 0), coalesce(sum(h.c3::numeric), 0)
                INTO v_cnt, v_c1, v_c2, v_c3 FROM user_web_push_subscriptions p
                CROSS JOIN LATERAL pg_temp.v30_hash_row(pg_catalog.jsonb_build_array(
                    p.binding_id, p.session_id_hash, p.user_id, p.scope_url, p.endpoint,
                    p.p256dh IS NULL, pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(coalesce(p.p256dh, ''), 'UTF8')), 'hex'),
                    p.auth_secret IS NULL, pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(coalesce(p.auth_secret, ''), 'UTF8')), 'hex'),
                    p.enabled, p.version, p.created_at, p.updated_at
                )) h;
            WHEN 'cloud_device_tokens' THEN
                SELECT count(*)::bigint, coalesce(sum(h.c1::numeric), 0), coalesce(sum(h.c2::numeric), 0), coalesce(sum(h.c3::numeric), 0)
                INTO v_cnt, v_c1, v_c2, v_c3 FROM cloud_device_tokens d
                CROSS JOIN LATERAL pg_temp.v30_hash_row(pg_catalog.jsonb_build_array(d.token_id, d.label, d.token_hash, d.role, d.user_id, d.bound_environment_id, d.created_at, d.expires_at, d.revoked_at, d.last_used_at)) h;
            WHEN 'cloud_device_auth' THEN
                SELECT count(*)::bigint, coalesce(sum(h.c1::numeric), 0), coalesce(sum(h.c2::numeric), 0), coalesce(sum(h.c3::numeric), 0)
                INTO v_cnt, v_c1, v_c2, v_c3 FROM cloud_device_auth d
                CROSS JOIN LATERAL pg_temp.v30_hash_row(pg_catalog.jsonb_build_array(d.device_code_hash, d.user_code, d.source, d.target_json, d.status, d.interval_seconds, d.expires_at, d.next_poll_at, d.approved_user_id, d.target_owner_kind)) h;
            WHEN 'cloud_providers' THEN
                SELECT count(*)::bigint, coalesce(sum(h.c1::numeric), 0), coalesce(sum(h.c2::numeric), 0), coalesce(sum(h.c3::numeric), 0)
                INTO v_cnt, v_c1, v_c2, v_c3 FROM cloud_providers p
                CROSS JOIN LATERAL pg_temp.v30_hash_row(pg_catalog.jsonb_build_array(
                    p.id, p.owner_kind, p.tenant_id, p.user_id, p.label, p.protocol, p.capabilities_json, p.compaction_strategy_json,
                    p.base_url, p.api_key IS NULL, pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(coalesce(p.api_key, ''), 'UTF8')), 'hex'),
                    p.gemini_store, p.image_model, p.extra_models_json, p.model_overrides_json, p.account_id, p.email, p.subscription_plan,
                    p.access_token IS NULL, pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(coalesce(p.access_token, ''), 'UTF8')), 'hex'),
                    p.refresh_token IS NULL, pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(coalesce(p.refresh_token, ''), 'UTF8')), 'hex'),
                    p.id_token IS NULL, pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(coalesce(p.id_token, ''), 'UTF8')), 'hex'),
                    p.expires_at, p.last_refresh_at, p.health, p.last_error, p.created_at, p.updated_at
                )) h;
            WHEN 'cloud_environments' THEN
                SELECT count(*)::bigint, coalesce(sum(h.c1::numeric), 0), coalesce(sum(h.c2::numeric), 0), coalesce(sum(h.c3::numeric), 0)
                INTO v_cnt, v_c1, v_c2, v_c3 FROM cloud_environments e
                CROSS JOIN LATERAL pg_temp.v30_hash_row(pg_catalog.jsonb_build_array(
                    e.environment_id, e.owner_kind, e.tenant_id, e.user_id, e.display_name, e.custom_display_name,
                    e.os_platform, e.hostname, e.auto_detected_shells_json, e.host_default_shell,
                    e.revoked_at, e.last_heartbeat_at, e.created_at, e.next_connection_generation
                )) h;
            WHEN 'cloud_oauth_attempts' THEN
                SELECT count(*)::bigint, coalesce(sum(h.c1::numeric), 0), coalesce(sum(h.c2::numeric), 0), coalesce(sum(h.c3::numeric), 0)
                INTO v_cnt, v_c1, v_c2, v_c3 FROM cloud_oauth_attempts a
                CROSS JOIN LATERAL pg_temp.v30_hash_row(pg_catalog.jsonb_build_array(
                    a.attempt_id, a.owner_kind, a.tenant_id, a.user_id, a.state, a.target_json,
                    pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(a.context_json, 'UTF8')), 'hex'),
                    a.status, a.result_json, a.next_poll_at, a.expires_at, a.updated_at
                )) h;
            WHEN 'cloud_mcp_servers' THEN
                SELECT count(*)::bigint, coalesce(sum(h.c1::numeric), 0), coalesce(sum(h.c2::numeric), 0), coalesce(sum(h.c3::numeric), 0)
                INTO v_cnt, v_c1, v_c2, v_c3 FROM cloud_mcp_servers m
                CROSS JOIN LATERAL pg_temp.v30_hash_row(pg_catalog.jsonb_build_array(
                    m.server_id, m.owner_kind, m.tenant_id, m.user_id, m.name, m.config_json,
                    pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(coalesce(m.oauth_state_json::text, ''), 'UTF8')), 'hex'),
                    m.oauth_state_json IS NULL, m.generation, m.http_epoch, m.created_at, m.updated_at
                )) h;
            WHEN 'acp_client_configs' THEN
                SELECT count(*)::bigint, coalesce(sum(h.c1::numeric), 0), coalesce(sum(h.c2::numeric), 0), coalesce(sum(h.c3::numeric), 0)
                INTO v_cnt, v_c1, v_c2, v_c3 FROM acp_client_configs c
                CROSS JOIN LATERAL pg_temp.v30_hash_row(pg_catalog.jsonb_build_array(
                    c.config_id, c.owner_kind, c.tenant_id, c.user_id, c.name, c.environment_id,
                    c.command, c.args_json, c.defaults_json, c.cached_config_options_json, c.updated_at
                )) h;
            WHEN 'agents' THEN
                SELECT count(*)::bigint, coalesce(sum(h.c1::numeric), 0), coalesce(sum(h.c2::numeric), 0), coalesce(sum(h.c3::numeric), 0)
                INTO v_cnt, v_c1, v_c2, v_c3 FROM agents a
                CROSS JOIN LATERAL pg_temp.v30_hash_row(pg_catalog.jsonb_build_array(
                    a.agent_id, a.parent_agent_id, a.tenant_id, a.owner_user_id, a.session_type, a.name,
                    a.created_at, a.updated_at, a.archived_at, a.revert_clock, a.ask_clock,
                    a.terminal_session_clock, a.terminal_auth_floor, a.turn_clock, a.turn_open,
                    a.cwd_environment, a.cwd_path, a.provider_config, a.catalog_frontier
                )) h;
            WHEN 'pending_events' THEN
                SELECT count(*)::bigint, coalesce(sum(h.c1::numeric), 0), coalesce(sum(h.c2::numeric), 0), coalesce(sum(h.c3::numeric), 0)
                INTO v_cnt, v_c1, v_c2, v_c3 FROM pending_events p
                CROSS JOIN LATERAL pg_temp.v30_hash_row(pg_catalog.jsonb_build_array(p.event_id, p.tenant_id, p.terminal_environment_id, p.listeners, p.payload, p.deadline, p.created_at, p.updated_at)) h;
            WHEN 'catalog_owner_revision' THEN
                SELECT count(*)::bigint, coalesce(sum(h.c1::numeric), 0), coalesce(sum(h.c2::numeric), 0), coalesce(sum(h.c3::numeric), 0)
                INTO v_cnt, v_c1, v_c2, v_c3 FROM catalog_owner_revision r
                CROSS JOIN LATERAL pg_temp.v30_hash_row(pg_catalog.jsonb_build_array(r.tenant_id, r.owner_user_id, r.slot, r.revision::text)) h;
            WHEN 'cloud_environment_shells' THEN
                SELECT count(*)::bigint, coalesce(sum(h.c1::numeric), 0), coalesce(sum(h.c2::numeric), 0), coalesce(sum(h.c3::numeric), 0)
                INTO v_cnt, v_c1, v_c2, v_c3 FROM cloud_environment_shells s
                CROSS JOIN LATERAL pg_temp.v30_hash_row(pg_catalog.jsonb_build_array(s.environment_id, s.name, s.base_shell, s.script, s.description, s.created_at, s.updated_at)) h;
            WHEN 'cloud_backend_metadata' THEN
                SELECT count(*)::bigint, coalesce(sum(h.c1::numeric), 0), coalesce(sum(h.c2::numeric), 0), coalesce(sum(h.c3::numeric), 0)
                INTO v_cnt, v_c1, v_c2, v_c3 FROM cloud_backend_metadata m
                CROSS JOIN LATERAL pg_temp.v30_hash_row(pg_catalog.jsonb_build_array(m.singleton_key, m.backend_instance_id, m.created_at)) h;
            WHEN 'cloud_admin_audit_logs' THEN
                SELECT count(*)::bigint, coalesce(sum(h.c1::numeric), 0), coalesce(sum(h.c2::numeric), 0), coalesce(sum(h.c3::numeric), 0)
                INTO v_cnt, v_c1, v_c2, v_c3 FROM cloud_admin_audit_logs l
                CROSS JOIN LATERAL pg_temp.v30_hash_row(pg_catalog.jsonb_build_array(l.audit_id, l.occurred_at, l.source_ip, l.action, l.target_type, l.target_id, l.outcome, l.detail_json)) h;
            WHEN 'cloud_system_policy' THEN
                SELECT count(*)::bigint, coalesce(sum(h.c1::numeric), 0), coalesce(sum(h.c2::numeric), 0), coalesce(sum(h.c3::numeric), 0)
                INTO v_cnt, v_c1, v_c2, v_c3 FROM cloud_system_policy p
                CROSS JOIN LATERAL pg_temp.v30_hash_row(pg_catalog.jsonb_build_array(p.singleton, p.invitations_enabled, p.updated_at)) h;
            WHEN 'agent_commits' THEN
                SELECT count(*)::bigint, coalesce(sum(h.c1::numeric), 0), coalesce(sum(h.c2::numeric), 0), coalesce(sum(h.c3::numeric), 0)
                INTO v_cnt, v_c1, v_c2, v_c3 FROM agent_commits c
                CROSS JOIN LATERAL pg_temp.v30_hash_row(pg_catalog.jsonb_build_array(c.id, c.agent_id, c.commit_index, c.part_index, c.commit_type, c.created_at, c.payload, c.source_event_id)) h;
            WHEN 'agent_frozen_outcomes' THEN
                SELECT count(*)::bigint, coalesce(sum(h.c1::numeric), 0), coalesce(sum(h.c2::numeric), 0), coalesce(sum(h.c3::numeric), 0)
                INTO v_cnt, v_c1, v_c2, v_c3 FROM agent_frozen_outcomes f
                CROSS JOIN LATERAL pg_temp.v30_hash_row(pg_catalog.jsonb_build_array(f.commit_id, f.item_index, f.outcome, f.terminal_environments)) h;
            WHEN 'schedules' THEN
                SELECT count(*)::bigint, coalesce(sum(h.c1::numeric), 0), coalesce(sum(h.c2::numeric), 0), coalesce(sum(h.c3::numeric), 0)
                INTO v_cnt, v_c1, v_c2, v_c3 FROM schedules s
                CROSS JOIN LATERAL pg_temp.v30_hash_row(pg_catalog.jsonb_build_array(s.schedule_id, s.root_agent_id, s.description, s.created_at, s.message, s.enabled, s.trigger_kind, s.trigger_at, s.cron, s.zone_id, s.fire_seq)) h;
            WHEN 'scheduled_jobs' THEN
                SELECT count(*)::bigint, coalesce(sum(h.c1::numeric), 0), coalesce(sum(h.c2::numeric), 0), coalesce(sum(h.c3::numeric), 0)
                INTO v_cnt, v_c1, v_c2, v_c3 FROM scheduled_jobs j
                CROSS JOIN LATERAL pg_temp.v30_hash_row(pg_catalog.jsonb_build_array(j.kind, j.job_key, j.payload_json, j.revision, j.fire_seq, j.spec_type, j.cron, j.zone_id, j.interval_us, j.scheduled_at, j.ready_at, j.status, j.lease_owner, j.lease_until, j.attempt, j.max_attempts, j.last_error)) h;
            WHEN 'pg_wakeup_outbox' THEN
                SELECT count(*)::bigint, coalesce(sum(h.c1::numeric), 0), coalesce(sum(h.c2::numeric), 0), coalesce(sum(h.c3::numeric), 0)
                INTO v_cnt, v_c1, v_c2, v_c3 FROM pg_wakeup_outbox w
                CROSS JOIN LATERAL pg_temp.v30_hash_row(pg_catalog.jsonb_build_array(w.id, w.agent_id, w.command_id, w.payload_json, w.claim_token, w.claim_until, w.attempts, w.next_attempt_at, w.not_after_ms, w.dead_letter_error, w.created_at)) h;
            WHEN 'subagent_directory' THEN
                SELECT count(*)::bigint, coalesce(sum(h.c1::numeric), 0), coalesce(sum(h.c2::numeric), 0), coalesce(sum(h.c3::numeric), 0)
                INTO v_cnt, v_c1, v_c2, v_c3 FROM subagent_directory d
                CROSS JOIN LATERAL pg_temp.v30_hash_row(pg_catalog.jsonb_build_array(d.agent_id, d.parent_agent_id, d.child_count, d.activity_at, d.awaiting)) h;
            ELSE
                RAISE EXCEPTION 'Unhandled checksum table %', v_exp.table_name;
        END CASE;
        IF v_cnt IS DISTINCT FROM v_exp.row_count
           OR v_c1 IS DISTINCT FROM v_exp.c1
           OR v_c2 IS DISTINCT FROM v_exp.c2
           OR v_c3 IS DISTINCT FROM v_exp.c3 THEN
            RAISE EXCEPTION 'Post-migration checksum mismatch on table %', v_exp.table_name;
        END IF;
    END LOOP;

    DROP FUNCTION pg_temp.v30_hash_row(JSONB);

    UPDATE schema_version SET version = 30 WHERE singleton IS TRUE AND version = 29;
    GET DIAGNOSTICS v_changed = ROW_COUNT;
    IF v_changed <> 1 THEN
        RAISE EXCEPTION 'Failed to advance schema_version from v29 to v30';
    END IF;
END
$reconcile_and_bump$;
\endif

DO $final_version_check$
BEGIN
    IF (SELECT count(*) FROM schema_version) <> 1
       OR NOT EXISTS (SELECT FROM schema_version WHERE singleton IS TRUE AND version = 30) THEN
        RAISE EXCEPTION 'Expected exactly one v30 schema_version row';
    END IF;
END
$final_version_check$;

\if :standalone
    COMMIT;
\endif
