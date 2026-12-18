-- PostgreSQL 17, as owner, in a dedicated session after stopping v10 writers.
-- psql -X -v target_schema=kodex -v read_only_role=kodex_sql_ro \
--   -v app_role=kodex_app -f scripts/maintenance/v10-to-v11.sql
-- Pass the same app_role as v9-to-v10; omit only for owner-only deployments.
-- Set read_only_role='' explicitly if Agent SQL is disabled. Take matching PG and
-- Redis backups first. Before COMMIT any failure rolls back the whole upgrade.
-- After COMMIT restore the pair before restarting v10; never decrement version
-- or replay the script on an uncertain result. Check schema_version first.
\set ON_ERROR_STOP on
\if :{?read_only_role}
\else
  \set read_only_role kodex_sql_ro
\endif
\if :{?app_role}
\else
  \set app_role ''
\endif

BEGIN;
SET LOCAL search_path = pg_catalog, pg_temp;
SELECT set_config('search_path', format('%I, pg_temp', :'target_schema'), true),
       set_config('kodex_v11.target_schema', :'target_schema', true),
       set_config('kodex_v11.read_only_role', :'read_only_role', true),
       set_config('kodex_v11.app_role', :'app_role', true);

DO $$
DECLARE
    v integer;
BEGIN
    IF current_schema() IS DISTINCT FROM current_setting('kodex_v11.target_schema')
       OR current_schema() LIKE 'pg\_%' OR current_schema() = 'information_schema' THEN
        RAISE EXCEPTION 'Invalid or inaccessible target schema';
    END IF;
    LOCK TABLE schema_version IN ACCESS EXCLUSIVE MODE;
    SELECT version INTO STRICT v FROM schema_version WHERE singleton;
    IF v IS DISTINCT FROM 10 OR (SELECT count(*) FROM schema_version) <> 1 THEN
        RAISE EXCEPTION 'Expected PostgreSQL schema_version = 10, found %', v;
    END IF;
    LOCK TABLE agents, sessions IN ACCESS EXCLUSIVE MODE;
END $$;

CREATE OR REPLACE VIEW session_catalog_view AS
SELECT s.root_agent_id, a.cwd_environment, a.cwd_path, a.provider_config, s.name, s.archived_at,
       CASE WHEN s.archived_at IS NOT NULL THEN 'archived'::text
            WHEN EXISTS (SELECT 1 FROM schedules sc WHERE sc.root_agent_id = s.root_agent_id) THEN 'scheduled'::text
            ELSE 'active'::text END AS session_lifecycle,
       (a.frontier_kind = 'error') AS frontier_is_error, s.created_at, s.updated_at
FROM sessions s JOIN agents a ON a.agent_id = s.root_agent_id;

-- Dropping the two columns also removes both obsolete environment/cwd indexes.
ALTER TABLE sessions DROP COLUMN manually_renamed, DROP COLUMN cwd_environment, DROP COLUMN cwd_path;
CREATE INDEX idx_agents_roots_cwd ON agents(cwd_environment, cwd_path, agent_id) WHERE parent_agent_id IS NULL;

-- v10 created these small, private tables independently of schema_version.
-- Keep the original relations until their rows satisfy the fresh constraints.
-- Move indexes by OID: Exposed's generated names vary across installations.
CREATE TEMP TABLE v10_cloud ON COMMIT DROP AS
SELECT oid AS source, relname AS target
FROM pg_class
WHERE relnamespace = (SELECT oid FROM pg_namespace WHERE nspname = current_schema()) AND relkind = 'r'
  AND relname IN ('cloud_backend_metadata', 'cloud_environments', 'cloud_environment_shells',
                  'cloud_device_tokens', 'cloud_browser_sessions', 'cloud_admin_user',
                  'cloud_webauthn_credentials', 'cloud_providers', 'cloud_settings');

DO $$
DECLARE
    t record;
    idx oid;
BEGIN
    FOR t IN SELECT * FROM pg_temp.v10_cloud ORDER BY target LOOP
        EXECUTE format('ALTER TABLE %s RENAME TO %I', t.source::regclass, 'v10_' || t.target);
        FOR idx IN SELECT indexrelid FROM pg_index WHERE indrelid = t.source LOOP
            EXECUTE format('ALTER INDEX %s RENAME TO v10_idx_%s', idx::regclass, idx);
        END LOOP;
    END LOOP;
END $$;

\ir ../../agent-core/storage/postgres/src/main/resources/cloud-v11.sql

-- The shared bootstrap now creates v17 shells. Restore the v11 layout before
-- copying v10 rows; only the explicit v16-to-v17 migration discards old shells.
ALTER TABLE cloud_environments ADD COLUMN default_shell_override TEXT;
ALTER TABLE cloud_environment_shells
    DROP COLUMN base_shell, DROP COLUMN script,
    ADD COLUMN kind TEXT NOT NULL, ADD COLUMN spec_json TEXT NOT NULL;

-- Columns absent from older installations get the same defaults as a new DB.
-- Unknown columns fail the INSERT rather than silently losing data. Load both
-- FK parents first and preserve the existing backend identity, if initialized.
DO $$
DECLARE
    t record;
    cols text;
BEGIN
    FOR t IN SELECT * FROM pg_temp.v10_cloud
             ORDER BY target IN ('cloud_browser_sessions', 'cloud_environment_shells'), target LOOP
        SELECT string_agg(quote_ident(attname), ', ' ORDER BY attnum) INTO cols
        FROM pg_attribute
        WHERE attrelid = t.source AND attnum > 0 AND NOT attisdropped
          AND NOT (t.target = 'cloud_environments' AND attname = 'capabilities_json')
          AND NOT (t.target = 'cloud_providers' AND attname = 'custom_models_json');
        IF t.target = 'cloud_backend_metadata' THEN
            DELETE FROM cloud_backend_metadata WHERE EXISTS (SELECT FROM v10_cloud_backend_metadata);
        END IF;
        EXECUTE format('INSERT INTO %I (%s) SELECT %s FROM %s', t.target, cols, cols, t.source::regclass);
    END LOOP;
END $$;

-- Preserve LinkedHashSet/LinkedHashMap order from CloudProvidersMigration:
-- first mention for IDs, first override for rules, last non-null value per field.
DO $$
DECLARE
    p record;
    spec jsonb;
    model text;
    win bigint;
    pct bigint;
    ids text[];
    rules jsonb;
    patterns text[];
BEGIN
    IF EXISTS (SELECT FROM pg_temp.v10_cloud t JOIN pg_attribute a ON a.attrelid = t.source
               WHERE t.target = 'cloud_providers' AND a.attname = 'custom_models_json' AND NOT a.attisdropped) THEN
        FOR p IN SELECT id, custom_models_json FROM v10_cloud_providers LOOP
            ids := '{}';
            patterns := '{}';
            rules := '{}';
            FOR spec IN SELECT value FROM jsonb_array_elements(p.custom_models_json::jsonb) LOOP
                model := btrim(spec->>'id', E' \t\n\r\f\013');
                win := (spec->>'contextWindowTokens')::bigint;
                pct := (spec->>'effectiveContextWindowPercent')::bigint;
                IF jsonb_typeof(spec->'id') IS DISTINCT FROM 'string' OR model = '' OR strpos(model, '*') > 0
                   OR win <= 0 OR pct NOT BETWEEN 1 AND 100 THEN
                    RAISE EXCEPTION 'Invalid custom model or wildcard for provider %', p.id;
                END IF;
                IF NOT model = ANY(ids) THEN ids := array_append(ids, model); END IF;
                IF win IS NOT NULL OR pct IS NOT NULL THEN
                    IF NOT jsonb_exists(rules, model) THEN patterns := array_append(patterns, model); END IF;
                    rules := jsonb_set(rules, ARRAY[model], coalesce(rules->model, '{}'::jsonb)
                        || jsonb_strip_nulls(jsonb_build_object('pattern', model, 'contextWindow', win,
                                                               'effectiveContextWindowPercent', pct)));
                END IF;
            END LOOP;
            IF cardinality(ids) > 0 THEN
                UPDATE cloud_providers SET extra_models_json = to_json(ids)::text,
                    model_overrides_json = (SELECT coalesce(jsonb_agg(rules->pat ORDER BY n), '[]')::text
                                            FROM unnest(patterns) WITH ORDINALITY AS x(pat, n))
                WHERE id = p.id AND extra_models_json::jsonb = '[]' AND model_overrides_json::jsonb = '[]';
                IF NOT FOUND THEN RAISE EXCEPTION 'Conflicting model layouts for provider %', p.id; END IF;
            END IF;
        END LOOP;
    END IF;
END $$;

-- PostgreSQL cannot decode escaped NUL even in unrelated MCP or hook strings.
-- Preserve the original backslash count (including literal \\u0000) through
-- jsonb by substituting an equally escaped, transaction-local marker.
DO $$
DECLARE
    marker text := '\u0001' || gen_random_uuid()::text;
    backend jsonb;
    ns jsonb;
    title jsonb;
    routing jsonb;
    preferred text;
    web text;
    llm text;
    upgrade_title boolean;
    upgrade_ns boolean;
    had_providers boolean := EXISTS (SELECT FROM pg_temp.v10_cloud WHERE target = 'cloud_providers');
BEGIN
    SELECT replace(backend_json, '\u0000', marker)::jsonb INTO backend FROM cloud_settings WHERE singleton_key = 1;
    IF jsonb_typeof(backend) <> 'object' THEN RAISE EXCEPTION 'Invalid cloud_settings.backend_json'; END IF;
    ns := backend->'newSession';
    title := backend->'sessionTitle';
    routing := backend->'toolRouting';

    -- v10 copied credentials and replaced activeCredentialId with toolRouting in
    -- one transaction, but never synchronized the old table after edits/deletes.
    -- Inspect the original layout, not the newly created tables or provider count.
    IF to_regclass(format('%I.cloud_openai_credentials', current_schema())) IS NOT NULL THEN
        LOCK TABLE cloud_openai_credentials IN ACCESS EXCLUSIVE MODE;
        IF EXISTS (SELECT FROM cloud_openai_credentials) THEN
            IF had_providers AND jsonb_typeof(routing) = 'object' AND backend->'activeCredentialId' IS NULL THEN
                NULL; -- The provider table alone is authoritative, even when empty.
            ELSIF routing IS NULL AND ns->'providerConfig' IS NULL
                  AND (NOT had_providers OR jsonb_typeof(backend->'activeCredentialId') IN ('string', 'null')) THEN
                IF EXISTS (SELECT FROM cloud_openai_credentials c JOIN cloud_providers p
                           ON c.id = p.id OR c.label = p.label) THEN
                    RAISE EXCEPTION 'Conflicting legacy credential and provider identity';
                END IF;
                INSERT INTO cloud_providers (
                    id, label, protocol, capabilities_json, compaction_strategy_json, account_id, email, subscription_plan,
                    access_token, refresh_token, id_token, expires_at, last_refresh_at, health, last_error,
                    generation, created_at, updated_at
                )
                SELECT id, label, 'chatgpt_oauth', '["llm","web_search","image"]', '{"type":"remote_v2"}',
                       account_id, email, subscription_plan, access_token, refresh_token, id_token, expires_at,
                       last_refresh_at, CASE WHEN status = 'REFRESH_FAILED' THEN 'refresh_failed' ELSE 'active' END,
                       last_error, generation, created_at, updated_at
                FROM cloud_openai_credentials;
            ELSE
                RAISE EXCEPTION 'Ambiguous legacy credential layout; reconcile cloud_settings and cloud_providers before retrying';
            END IF;
        END IF;
        DROP TABLE cloud_openai_credentials;
    END IF;
    IF backend IS NULL THEN RETURN; END IF;
    upgrade_title := jsonb_typeof(title) = 'object'
        AND (jsonb_exists(title, 'enabled') OR title->>'model' IS NULL);
    upgrade_ns := jsonb_typeof(ns) = 'object' AND NOT jsonb_exists(ns, 'providerConfig');
    IF backend->'activeCredentialId' IS NULL AND backend->'shell' IS NULL AND routing IS NOT NULL
       AND upgrade_title IS NOT TRUE AND upgrade_ns IS NOT TRUE THEN RETURN; END IF;

    SELECT id INTO preferred FROM cloud_providers
    ORDER BY (id = backend->>'activeCredentialId') DESC, created_at, id LIMIT 1;
    IF routing IS NULL THEN
        SELECT id INTO web FROM cloud_providers WHERE protocol = 'chatgpt_oauth'
        ORDER BY (id = preferred) DESC, created_at, id LIMIT 1;
        routing := jsonb_build_object('webSearchProviderId', web, 'imageProviderId', preferred);
    END IF;
    IF upgrade_ns THEN
        ns := (ns - ARRAY['model', 'providerId', 'reasoningEffort', 'serviceTier'])
            || jsonb_build_object('providerConfig',
                jsonb_strip_nulls(jsonb_build_object('type', 'responses', 'model', 'gpt-6.2-sol', 'providerId', preferred))
                || (SELECT coalesce(jsonb_object_agg(key, value), '{}') FROM jsonb_each(ns)
                    WHERE key IN ('model', 'providerId', 'reasoningEffort', 'serviceTier')));
    END IF;
    IF upgrade_title THEN
        SELECT id INTO llm FROM cloud_providers WHERE capabilities_json::jsonb @> '["llm"]'
        ORDER BY created_at, id LIMIT 1;
        title := (title - 'enabled') || jsonb_build_object(
            'providerId', CASE WHEN title->'enabled' = 'false'::jsonb THEN NULL ELSE coalesce(title->>'providerId', llm) END,
            'model', coalesce(title->>'model', 'gpt-6-luna'));
    END IF;
    backend := (backend - 'activeCredentialId' - 'shell') || jsonb_build_object('toolRouting', routing);
    IF upgrade_ns THEN backend := jsonb_set(backend, '{newSession}', ns); END IF;
    IF upgrade_title THEN backend := jsonb_set(backend, '{sessionTitle}', title); END IF;
    UPDATE cloud_settings SET updated_at = now(), backend_json = replace(backend::text, marker, '\u0000')
    WHERE singleton_key = 1;
END $$;

-- Preserve owner/app separation. Check effective privileges by relation OID,
-- including inherited column grants and PG 17 MAINTAIN, before publishing v11.
DO $$
DECLARE
    ns oid := (SELECT oid FROM pg_namespace WHERE nspname = current_schema());
    ro text := nullif(current_setting('kodex_v11.read_only_role'), '');
    revoke_from text := 'PUBLIC' || coalesce(', ' || quote_ident(ro), '');
    app text := nullif(current_setting('kodex_v11.app_role'), '');
    owner_name text := (SELECT pg_get_userbyid(relowner) FROM pg_class WHERE oid = 'schema_version'::regclass);
    readable text[] := ARRAY['agents','agent_commits','acp_client_configs','session_catalog_view','agent_timeline_preview_view'];
    managed text[] := readable || ARRAY[
        'schema_version','sessions','schedules','pg_wakeup_outbox','scheduled_jobs','dynamic_events',
        'event_awaits','event_interests','scheduler_ticket_seq','terminal_ref_seq','event_await_id_seq',
        'agents_agent_id_seq','agent_commits_id_seq','pg_wakeup_outbox_id_seq','schedules_schedule_id_seq',
        'cloud_backend_metadata','cloud_environments','cloud_environment_shells','cloud_device_tokens',
        'cloud_browser_sessions','cloud_admin_user','cloud_webauthn_credentials','cloud_providers',
        'cloud_settings','cloud_oauth_attempts','cloud_device_auth','cloud_passkey_challenges'
    ];
    rel record;
    old_tables text;
    required text[];
    priv text;
BEGIN
    -- L3 grants the separate writer DML on core tables. Check before discarding
    -- old cloud ACLs too: a missing/wrong app_role must not silently strand it.
    IF EXISTS (
        SELECT FROM pg_class c
        CROSS JOIN LATERAL aclexplode(coalesce(c.relacl, acldefault('r', c.relowner))) a
        JOIN pg_roles r ON r.oid = a.grantee
        WHERE c.relnamespace = ns AND c.relkind = 'r'
          AND ((c.relname = ANY(managed) AND NOT starts_with(c.relname, 'cloud_'))
               OR c.oid IN (SELECT source FROM pg_temp.v10_cloud))
          AND a.privilege_type IN ('INSERT','UPDATE','DELETE')
          AND r.rolname <> owner_name AND r.rolname IS DISTINCT FROM app
    ) THEN
        RAISE EXCEPTION 'Existing writer does not match app_role; pass the same app_role as v9-to-v10';
    END IF;
    -- Drop together without CASCADE so external dependencies abort the upgrade.
    SELECT string_agg(source::regclass::text, ', ') INTO old_tables FROM pg_temp.v10_cloud;
    IF old_tables IS NOT NULL THEN EXECUTE 'DROP TABLE ' || old_tables; END IF;
    IF ro IS NOT NULL THEN
        IF ro = app OR ro = owner_name OR NOT EXISTS (SELECT FROM pg_roles WHERE rolname = ro) THEN
            RAISE EXCEPTION 'A distinct read_only_role is required';
        END IF;
        EXECUTE format('REVOKE CREATE ON SCHEMA %I FROM %I', current_schema(), ro);
        EXECUTE format('GRANT USAGE ON SCHEMA %I TO %I', current_schema(), ro);
        IF has_schema_privilege(ro, ns, 'CREATE') OR NOT has_schema_privilege(ro, ns, 'USAGE') THEN
            RAISE EXCEPTION 'Unexpected read_only_role schema privileges';
        END IF;
    END IF;
    IF app IS NOT NULL THEN EXECUTE format('GRANT USAGE ON SCHEMA %I TO %I', current_schema(), app); END IF;
    IF NOT has_schema_privilege(coalesce(app, owner_name), ns, 'USAGE') THEN
        RAISE EXCEPTION 'Application lacks schema USAGE';
    END IF;

    FOR rel IN SELECT c.oid, m.relname, c.relkind FROM unnest(managed) AS m(relname)
               LEFT JOIN pg_class c ON c.relnamespace = ns AND c.relname = m.relname LOOP
        IF rel.oid IS NULL THEN RAISE EXCEPTION 'Missing managed relation %', rel.relname; END IF;
        IF rel.relkind = 'S' THEN
            EXECUTE format('REVOKE ALL ON SEQUENCE %I FROM %s', rel.relname, revoke_from);
            IF has_sequence_privilege('public', rel.oid, 'SELECT,UPDATE,USAGE')
               OR has_sequence_privilege(ro, rel.oid, 'SELECT,UPDATE,USAGE') THEN
                RAISE EXCEPTION 'Read-only role has privileges on sequence %', rel.relname;
            END IF;
            IF app IS NOT NULL THEN EXECUTE format('GRANT USAGE, SELECT ON SEQUENCE %I TO %I', rel.relname, app); END IF;
            IF NOT has_sequence_privilege(coalesce(app, owner_name), rel.oid, 'USAGE')
               OR NOT has_sequence_privilege(coalesce(app, owner_name), rel.oid, 'SELECT') THEN
                RAISE EXCEPTION 'Application lacks USAGE or SELECT on sequence %', rel.relname;
            END IF;
            CONTINUE;
        END IF;
        IF starts_with(rel.relname, 'cloud_') AND owner_name <> current_user THEN
            EXECUTE format('ALTER TABLE %I OWNER TO %I', rel.relname, owner_name);
        END IF;
        EXECUTE format('REVOKE ALL ON TABLE %I FROM %s', rel.relname, revoke_from);
        IF ro IS NOT NULL AND rel.relname = ANY(readable) THEN
            EXECUTE format('GRANT SELECT ON TABLE %I TO %I', rel.relname, ro);
        END IF;
        IF rel.relname = 'cloud_settings' AND app <> owner_name THEN
            -- Deleting and reinserting the singleton would restart its revision at 1.
            -- Replace any default grants on the rebuilt table, not the role's memberships.
            EXECUTE format('REVOKE ALL ON TABLE %I FROM %I', rel.relname, app);
            required := ARRAY['SELECT','INSERT','UPDATE'];
        ELSIF rel.relkind = 'v' OR rel.relname = 'schema_version' THEN
            required := ARRAY['SELECT'];
        ELSE
            required := ARRAY['SELECT','INSERT','UPDATE','DELETE'];
        END IF;
        IF app IS NOT NULL THEN
            EXECUTE format('GRANT %s ON TABLE %I TO %I', array_to_string(required, ', '), rel.relname, app);
            IF rel.relname = 'cloud_settings' AND app <> owner_name
               AND has_table_privilege(app, rel.oid, 'DELETE,TRUNCATE') THEN
                RAISE EXCEPTION 'Unexpected DELETE or TRUNCATE on cloud_settings for app_role %', app;
            END IF;
        END IF;
        -- A comma-separated privilege list means ANY, not ALL.
        FOREACH priv IN ARRAY required LOOP
            IF NOT has_table_privilege(coalesce(app, owner_name), rel.oid, priv) THEN
                RAISE EXCEPTION 'Application lacks % on %', priv, rel.relname;
            END IF;
        END LOOP;
        IF has_table_privilege('public', rel.oid, 'DELETE,TRUNCATE,TRIGGER,MAINTAIN')
           OR has_any_column_privilege('public', rel.oid, 'SELECT,INSERT,UPDATE,REFERENCES')
           OR has_table_privilege(ro, rel.oid, 'DELETE,TRUNCATE,TRIGGER,MAINTAIN')
           OR has_any_column_privilege(ro, rel.oid, 'INSERT,UPDATE,REFERENCES')
           OR (CASE WHEN rel.relname = ANY(readable) THEN NOT has_table_privilege(ro, rel.oid, 'SELECT')
                    ELSE has_any_column_privilege(ro, rel.oid, 'SELECT') END) THEN
            RAISE EXCEPTION 'Unexpected read-only privileges on %', rel.relname;
        END IF;
    END LOOP;
    UPDATE schema_version SET version = 11 WHERE singleton AND version = 10;
    IF NOT FOUND THEN RAISE EXCEPTION 'Expected PostgreSQL schema_version = 10'; END IF;
END $$;
COMMIT;
