-- Offline only. Run from the release tree as schema owner; see v21-to-v22.md.
\set ON_ERROR_STOP on
-- A transaction-local marker survives the first statement only under psql -1 (or an outer BEGIN).
SELECT pg_catalog.set_config('kodex_v22.outer_tx', 'yes', true) AS marker \gset
SELECT pg_catalog.current_setting('kodex_v22.outer_tx', true) IS DISTINCT FROM 'yes' AS standalone \gset
\if :standalone
    BEGIN;
\endif
\if :{?target_schema}
\else
    SELECT pg_catalog.current_schema() AS target_schema \gset
\endif
SET LOCAL search_path = pg_catalog, pg_temp;
SELECT set_config('search_path', format('%I, pg_catalog, pg_temp', :'target_schema'), true) AS migration_path \gset
SELECT pg_catalog.current_schema() = :'target_schema' AND :'target_schema' NOT LIKE 'pg\_%'
       AND :'target_schema' <> 'information_schema' AS valid_schema \gset
\if :valid_schema
\else
    DO $$ BEGIN RAISE EXCEPTION 'Invalid target schema'; END $$;
\endif
LOCK TABLE schema_version IN ACCESS EXCLUSIVE MODE;
DO $$ BEGIN
    IF (SELECT count(*) FROM schema_version) <> 1 OR NOT EXISTS (
        SELECT FROM schema_version WHERE singleton AND version IN (21, 22)
    ) THEN RAISE EXCEPTION 'Expected a single v21 or v22 schema_version row'; END IF;
END $$;
SELECT version = 21 AS upgrade FROM schema_version \gset
\if :upgrade
\ir ../../backend/persistence/src/main/resources/cloud-v22.sql
\ir ../../backend/persistence/src/main/resources/cloud-v22-columns.sql

INSERT INTO tenants VALUES ('default', 'Default', now(), now());
INSERT INTO users (user_id, tenant_id, display_name, password_hash, password_updated_at, tenant_role, created_at)
SELECT username, 'default', username, password_hash, password_updated_at, 'owner', created_at FROM cloud_admin_user;
INSERT INTO tenant_shared_settings (tenant_id, updated_at) VALUES ('default', now());

DO $$ DECLARE
    initial_owner TEXT := (SELECT user_id FROM users);
BEGIN
    IF NOT EXISTS (SELECT FROM cloud_backend_metadata WHERE singleton_key = 1) THEN
        RAISE EXCEPTION 'Missing backend instance identity';
    END IF;
    IF EXISTS (SELECT FROM pg_attribute WHERE attrelid = 'cloud_settings'::regclass
               AND attname = 'frontend_json' AND NOT attisdropped) THEN
        RAISE EXCEPTION 'Fold legacy frontend_json using the v21 maintenance job before upgrading';
    END IF;
    UPDATE cloud_webauthn_credentials SET user_id = initial_owner,
        user_handle = sha256(convert_to('kodex:webauthn:admin:' || (SELECT backend_instance_id FROM cloud_backend_metadata), 'UTF8'));
    UPDATE cloud_browser_sessions SET user_id = initial_owner;
    UPDATE user_web_push_subscriptions SET user_id = initial_owner;
    UPDATE cloud_device_tokens SET user_id = initial_owner, bound_environment_id = NULL WHERE role = 'FrontendClient';
    UPDATE cloud_device_auth SET approved_user_id = initial_owner, target_owner_kind = 'user'
        WHERE status IN ('APPROVED', 'CLAIMED');
    UPDATE cloud_passkey_challenges SET user_id = initial_owner;
    UPDATE cloud_providers SET owner_kind = 'user', tenant_id = 'default', user_id = initial_owner;
    UPDATE cloud_environments SET owner_kind = 'user', tenant_id = 'default', user_id = initial_owner;
    UPDATE cloud_oauth_attempts SET owner_kind = 'user', tenant_id = 'default', user_id = initial_owner;
    UPDATE acp_client_configs SET owner_kind = 'user', tenant_id = 'default', user_id = initial_owner;
    UPDATE agents SET tenant_id = 'default', owner_user_id = initial_owner;
    UPDATE pending_events SET tenant_id = 'default';
END $$;

-- Missing choice keys inherit; an explicit v21 null reference disables the resource.
CREATE FUNCTION pg_temp.v22_choice(v JSONB) RETURNS JSONB LANGUAGE sql IMMUTABLE AS $$
    SELECT CASE WHEN v IS NULL THEN NULL WHEN v = 'null'::jsonb THEN '{"type":"unset"}'::jsonb
                ELSE jsonb_build_object('type', 'set', 'value', v) END;
$$;
DO $$ DECLARE
    initial_owner TEXT := (SELECT user_id FROM users);
    legacy cloud_settings%ROWTYPE;
    cfg JSONB;
    runner JSONB;
    title JSONB;
    dirs JSONB;
    patch JSONB;
    -- Kotlin/JVM Char.isWhitespace, independent of the database locale.
    whitespace CONSTANT TEXT := U&'\0009\000A\000B\000C\000D\001C\001D\001E\001F\0020\00A0\1680'
        || U&'\2000\2001\2002\2003\2004\2005\2006\2007\2008\2009\200A\2028\2029\202F\205F\3000';
BEGIN
    SELECT * INTO legacy FROM cloud_settings WHERE singleton_key = 1;
    IF NOT FOUND THEN
        INSERT INTO user_shared_settings (user_id, updated_at) SELECT user_id, now() FROM users;
        RETURN;
    END IF;
    cfg := legacy.backend_json::jsonb;
    IF jsonb_typeof(cfg) <> 'object' THEN RAISE EXCEPTION 'Expected a v21 settings object'; END IF;
    IF initial_owner IS NULL THEN
        IF cfg->'mcpServers' <> '{}'::jsonb OR cfg->'hooks' <> '[]'::jsonb OR cfg->'frontendErrorHooks' <> '[]'::jsonb
            OR cfg#>'{contextSources,customSources}' <> '[]'::jsonb THEN
            RAISE EXCEPTION 'Cannot assign private settings without a v21 admin';
        END IF;
        RETURN;
    END IF;
    runner := cfg#>'{newSession,providerConfig}';
    IF runner->>'type' = 'acp' THEN
        runner := jsonb_build_object('type', 'acp', 'clientConfigId', runner->'clientConfigId',
                                     'opts', coalesce(runner->'configOverrides', '{}'::jsonb));
    ELSIF runner->>'type' = 'responses' THEN
        runner := CASE WHEN runner->>'providerId' IS NULL THEN 'null'::jsonb ELSE jsonb_build_object(
            'type', 'responses', 'providerId', runner->'providerId', 'model', runner->'model',
            'reasoningEffort', pg_temp.v22_choice(coalesce(runner->'reasoningEffort', '"medium"')),
            'serviceTier', pg_temp.v22_choice(coalesce(runner->'serviceTier', '"default"'))) END;
    ELSIF runner IS NOT NULL AND runner <> 'null'::jsonb THEN
        RAISE EXCEPTION 'Unsupported v21 default runner; choose a supported runner before upgrading';
    END IF;
    title := cfg->'sessionTitle';
    IF title IS NOT NULL THEN
        title := CASE WHEN title->>'providerId' IS NULL THEN 'null'::jsonb ELSE jsonb_build_object(
            'providerId', title->'providerId', 'model', coalesce(title->'model', '"gpt-6-luna"'),
            'reasoningEffort', pg_temp.v22_choice(coalesce(title->'reasoningEffort', '"low"'))) END;
    END IF;
    patch := jsonb_strip_nulls(jsonb_build_object(
        'newLineKey', pg_temp.v22_choice(cfg->'newLineKey'),
        'defaultEnvironment', pg_temp.v22_choice(cfg#>'{newSession,defaultEnvironmentId}'),
        'defaultRunner', pg_temp.v22_choice(runner), 'sessionTitle', pg_temp.v22_choice(title),
        'webSearchProvider', pg_temp.v22_choice(cfg#>'{toolRouting,webSearchProviderId}'),
        'imageProvider', pg_temp.v22_choice(cfg#>'{toolRouting,imageProviderId}'),
        'environmentAgentsHome', pg_temp.v22_choice(cfg#>'{contextSources,agentsHomeEnabled}'),
        'gitRoot', pg_temp.v22_choice(cfg#>'{contextSources,gitRootEnabled}')
    ));
    WITH collapsed AS (
        SELECT regexp_replace(btrim(item->>'path', whitespace) COLLATE "C", '/+', '/', 'g') AS p, ord
        FROM jsonb_array_elements(cfg#>'{contextSources,customSources}') WITH ORDINALITY AS src(item, ord)
        WHERE coalesce((item->>'enabled')::boolean, true)
    ), trimmed AS (
        SELECT p, rtrim(p, whitespace || '/') AS b, ord FROM collapsed WHERE p <> ''
    ), normalized AS (
        SELECT CASE WHEN b = '' THEN '/'
                    WHEN b COLLATE "C" ~ '^[A-Za-z]:$' AND substr(p, 3, 1) = '/' THEN b || '/'
                    ELSE b END COLLATE "C" AS path, min(ord) AS first_seen
        FROM trimmed GROUP BY 1
    )
    SELECT coalesce(jsonb_agg(path ORDER BY first_seen), '[]') INTO dirs FROM normalized;
    INSERT INTO user_shared_settings (user_id, settings_json, custom_context_dirs_json, revision, updated_at)
        VALUES (initial_owner, patch, dirs, legacy.revision, legacy.updated_at);
    INSERT INTO cloud_mcp_servers (server_id, owner_kind, tenant_id, user_id, name, config_json, oauth_state_json, created_at, updated_at)
        SELECT gen_random_uuid()::text, 'user', 'default', initial_owner, key, value - 'oauth', nullif(value->'oauth', 'null'::jsonb),
               legacy.updated_at, legacy.updated_at FROM jsonb_each(cfg->'mcpServers');
    INSERT INTO user_notification_hooks (hook_id, user_id, kind, name, environment_id, command, enabled, created_at, updated_at)
        SELECT gen_random_uuid()::text, initial_owner, kind, hook->>'name', hook->>'environment_id', hook->>'command',
               coalesce((hook->>'enabled')::boolean, true), legacy.updated_at, legacy.updated_at
        FROM (VALUES ('notification', cfg->'hooks'), ('tui_local_error', cfg->'frontendErrorHooks')) AS lists(kind, hooks)
        CROSS JOIN LATERAL jsonb_array_elements(hooks) hook;
END $$;
DROP FUNCTION pg_temp.v22_choice(JSONB);

\ir ../../backend/persistence/src/main/resources/cloud-v22-constraints.sql
\ir ../../agent-core/storage/postgres/src/main/resources/agent-ownership-v22.sql

\if :{?app_role}
\else
    SELECT coalesce(to_regrole('kodex_app')::text, '') AS app_role \gset
\endif
\if :{?read_only_role}
\else
    \set read_only_role ''
\endif
SELECT set_config('kodex_v22.writer', :'app_role', true) AS writer,
       set_config('kodex_v22.reader', :'read_only_role', true) AS reader \gset
DO $$ DECLARE
    writer TEXT := nullif(current_setting('kodex_v22.writer'), '');
    reader TEXT := nullif(current_setting('kodex_v22.reader'), '');
    r RECORD;
    rel RECORD;
    readable TEXT[] := ARRAY['agents','agent_commits','acp_client_configs','session_catalog_view','agent_timeline_preview_view'];
    private_tables TEXT[] := ARRAY['schema_version','scheduled_jobs','schedules','pending_events','pg_wakeup_outbox',
        'cloud_backend_metadata','cloud_environments','cloud_environment_shells','cloud_device_tokens','cloud_browser_sessions',
        'cloud_webauthn_credentials','cloud_providers','cloud_oauth_attempts','cloud_device_auth','cloud_passkey_challenges',
        'tenants','users','tenant_invitations','user_shared_settings','tenant_shared_settings','cloud_mcp_servers',
        'user_notification_hooks','user_web_push_subscriptions'];
    ns OID := current_schema()::regnamespace;
BEGIN
    IF to_regclass('subagent_directory') IS NOT NULL THEN private_tables := array_append(private_tables, 'subagent_directory'); END IF;
    IF writer IS NOT NULL THEN
        IF writer IN ('public','kodex_sql_ro') OR writer = reader OR NOT has_table_privilege(writer, 'agents', 'INSERT')
            OR NOT has_table_privilege(writer, 'cloud_browser_sessions', 'INSERT') THEN
            RAISE EXCEPTION 'Expected the existing v21 backend writer';
        END IF;
        EXECUTE format('GRANT SELECT, INSERT, UPDATE, DELETE ON tenants, users, tenant_invitations, tenant_shared_settings,
            user_shared_settings, user_notification_hooks, user_web_push_subscriptions, cloud_mcp_servers TO %I', writer);
    END IF;
    IF reader IS NOT NULL AND NOT EXISTS (SELECT FROM pg_roles WHERE rolname = reader) THEN
        RAISE EXCEPTION 'Unknown read-only role';
    END IF;
    EXECUTE format('REVOKE ALL ON TABLE %s FROM PUBLIC', array_to_string(private_tables || readable, ', '));
    EXECUTE format('REVOKE ALL ON ALL SEQUENCES IN SCHEMA %I FROM PUBLIC', current_schema());
    FOR r IN SELECT * FROM pg_roles WHERE rolname IN ('kodex_sql_ro', reader) LOOP
        IF r.rolsuper OR r.rolbypassrls THEN RAISE EXCEPTION 'Unsafe SQL reader role %', r.rolname; END IF;
        EXECUTE format('REVOKE ALL ON TABLE %s FROM %I', array_to_string(private_tables || readable, ', '), r.rolname);
        EXECUTE format('REVOKE ALL ON ALL SEQUENCES IN SCHEMA %I FROM %I', current_schema(), r.rolname);
        EXECUTE format('REVOKE CREATE ON SCHEMA %I FROM %I', current_schema(), r.rolname);
        EXECUTE format('GRANT USAGE ON SCHEMA %I TO %I', current_schema(), r.rolname);
        EXECUTE format('GRANT SELECT ON TABLE %s TO %I', array_to_string(readable, ', '), r.rolname);
        EXECUTE format('GRANT EXECUTE ON FUNCTION agent_history_position(integer,bigint), agent_history_frontier(integer,bigint),
                        is_public_agent_commit(text,jsonb) TO %I', r.rolname);
        IF has_schema_privilege(r.oid, ns, 'CREATE') OR EXISTS (SELECT FROM pg_sequence s
            JOIN pg_class c ON c.oid = s.seqrelid WHERE c.relnamespace = ns
            AND has_sequence_privilege(r.oid, s.seqrelid, 'SELECT,UPDATE,USAGE')) THEN
            RAISE EXCEPTION 'Unexpected schema or sequence grants to %', r.rolname;
        END IF;
        FOR rel IN SELECT oid, relname FROM pg_class WHERE relnamespace = ns AND relname = ANY(private_tables || readable) LOOP
            IF has_any_column_privilege(r.oid, rel.oid, 'INSERT,UPDATE,REFERENCES')
                OR has_table_privilege(r.oid, rel.oid, 'DELETE,TRUNCATE,TRIGGER,MAINTAIN')
                OR (rel.relname = ANY(private_tables) AND has_any_column_privilege(r.oid, rel.oid, 'SELECT'))
                OR (rel.relname = ANY(readable) AND NOT has_table_privilege(r.oid, rel.oid, 'SELECT')) THEN
                RAISE EXCEPTION 'Unexpected effective grants to % on %', r.rolname, rel.relname;
            END IF;
        END LOOP;
    END LOOP;
    IF (SELECT count(*) FROM pg_class WHERE relnamespace = ns AND relname IN ('agents','agent_commits','schedules','acp_client_configs')
            AND relrowsecurity AND relforcerowsecurity) <> 4
        OR (SELECT count(*) FROM pg_class WHERE relnamespace = ns AND relname IN ('session_catalog_view','agent_timeline_preview_view')
            AND reloptions @> ARRAY['security_invoker=true','security_barrier=true']) <> 2
        OR NOT EXISTS (SELECT FROM pg_policy WHERE polrelid = 'agent_commits'::regclass AND NOT polpermissive AND polcmd = 'r'
            AND polname = 'agent_commits_private_payload' AND pg_get_expr(polqual, polrelid) LIKE '%is_public_agent_commit%')
        OR (SELECT count(*) FROM pg_policy WHERE polrelid IN ('agents'::regclass,'agent_commits'::regclass,
            'schedules'::regclass,'acp_client_configs'::regclass) AND polpermissive) <> 8 THEN
        RAISE EXCEPTION 'Expected v22 FORCE RLS, commit privacy and invoker views';
    END IF;
END $$;
DROP TABLE cloud_admin_user, cloud_settings;
UPDATE schema_version SET version = 22 WHERE singleton AND version = 21;
\endif
\if :standalone
    COMMIT;
\endif
