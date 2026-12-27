-- Offline only, as schema owner. Run with:
--   psql -X -1 -v ON_ERROR_STOP=1 -v target_database="$DB" -v target_schema="$SCHEMA" [-v app_role="$WRITER"] [-v read_only_role="$READER"] -f scripts/maintenance/v24-to-v25.sql
-- See v24-to-v25.md. Works both standalone and under psql -1.
\set ON_ERROR_STOP on
SELECT pg_catalog.set_config('kodex_v25.outer_tx', 'yes', true) AS marker \gset
SELECT pg_catalog.current_setting('kodex_v25.outer_tx', true) IS DISTINCT FROM 'yes' AS standalone \gset
\if :standalone
    BEGIN;
\endif
SET LOCAL lock_timeout = '10s';
SET LOCAL search_path = pg_catalog, pg_temp;

\if :{?target_database}
\else
    DO $$ BEGIN RAISE EXCEPTION 'target_database must be specified explicitly'; END $$;
\endif
\if :{?target_schema}
\else
    DO $$ BEGIN RAISE EXCEPTION 'target_schema must be specified explicitly'; END $$;
\endif

SELECT pg_catalog.set_config('kodex_v25.target_database', :'target_database', true) AS target_db_cfg,
       pg_catalog.set_config('kodex_v25.target_schema', :'target_schema', true) AS target_schema_cfg \gset

DO $preflight$
DECLARE
    target_db TEXT := pg_catalog.current_setting('kodex_v25.target_database');
    target_schema TEXT := pg_catalog.current_setting('kodex_v25.target_schema');
    ns_oid OID;
BEGIN
    IF pg_catalog.btrim(target_db) = '' OR target_db IS DISTINCT FROM pg_catalog.current_database() THEN
        RAISE EXCEPTION 'target_database % does not match current database %', target_db, pg_catalog.current_database();
    END IF;
    IF pg_catalog.btrim(target_schema) = '' OR target_schema LIKE 'pg\_%' OR target_schema = 'information_schema' THEN
        RAISE EXCEPTION 'Invalid target_schema: %', target_schema;
    END IF;
    SELECT n.oid INTO ns_oid
    FROM pg_catalog.pg_namespace n
    WHERE n.nspname = target_schema
      AND pg_catalog.pg_has_role(current_user, n.nspowner, 'USAGE');
    IF ns_oid IS NULL THEN
        RAISE EXCEPTION 'target_schema % does not exist or is not controlled by %', target_schema, current_user;
    END IF;
    IF pg_catalog.has_schema_privilege('public', ns_oid, 'CREATE') THEN
        RAISE EXCEPTION 'target_schema % must not grant CREATE to PUBLIC', target_schema;
    END IF;
    PERFORM pg_catalog.set_config('search_path', pg_catalog.format('%I, pg_catalog, pg_temp', target_schema), true);
    IF pg_catalog.current_schema() IS DISTINCT FROM target_schema
        OR EXISTS (
            SELECT FROM pg_catalog.unnest(pg_catalog.current_schemas(true)) WITH ORDINALITY AS s(name, ord)
            WHERE (s.ord = 1 AND s.name IS DISTINCT FROM target_schema)
               OR (s.name IS DISTINCT FROM target_schema AND s.name IS DISTINCT FROM 'pg_catalog' AND s.name NOT LIKE 'pg\_temp%')
        ) THEN
        RAISE EXCEPTION 'Untrusted search_path for target_schema %', target_schema;
    END IF;
    IF (
        SELECT count(*) FROM pg_catalog.pg_class c
        WHERE c.relnamespace = ns_oid
          AND c.relname IN ('schema_version', 'cloud_environments', 'cloud_device_tokens', 'cloud_providers', 'cloud_browser_sessions', 'cloud_mcp_servers')
          AND c.relkind = 'r' AND c.relpersistence = 'p' AND NOT c.relrowsecurity
          AND pg_catalog.pg_has_role(current_user, c.relowner, 'USAGE')
          AND NOT EXISTS (SELECT FROM pg_catalog.pg_inherits inh WHERE inh.inhrelid = c.oid OR inh.inhparent = c.oid)
    ) <> 6 THEN
        RAISE EXCEPTION 'Expected owner-controlled ordinary persistent tables in schema %', target_schema;
    END IF;
END
$preflight$;

-- Lock schema_version exclusively first, then target tables in deterministic alphabetical order.
LOCK TABLE ONLY :"target_schema".schema_version IN ACCESS EXCLUSIVE MODE;
LOCK TABLE ONLY :"target_schema".cloud_browser_sessions, :"target_schema".cloud_device_tokens,
    :"target_schema".cloud_environments, :"target_schema".cloud_providers IN SHARE MODE;
LOCK TABLE ONLY :"target_schema".cloud_mcp_servers IN ACCESS SHARE MODE;

DO $check_prior$
DECLARE
    target_schema TEXT := pg_catalog.current_setting('kodex_v25.target_schema');
    ns_oid OID := (SELECT oid FROM pg_catalog.pg_namespace WHERE nspname = target_schema);
    prior INTEGER;
    actual JSONB;
    missing TEXT;
BEGIN
    IF ns_oid IS NULL OR (
        SELECT count(*) FROM pg_catalog.pg_class c
        WHERE c.relnamespace = ns_oid
          AND c.relname IN ('schema_version', 'cloud_environments', 'cloud_device_tokens', 'cloud_providers', 'cloud_browser_sessions', 'cloud_mcp_servers')
          AND c.relkind = 'r' AND c.relpersistence = 'p' AND NOT c.relrowsecurity
          AND pg_catalog.pg_has_role(current_user, c.relowner, 'USAGE')
          AND NOT EXISTS (SELECT FROM pg_catalog.pg_inherits inh WHERE inh.inhrelid = c.oid OR inh.inhparent = c.oid)
    ) <> 6 THEN
        RAISE EXCEPTION 'Target tables changed before locks were acquired in schema %', target_schema;
    END IF;

    SELECT pg_catalog.jsonb_object_agg(a.attname, t.typname::text || CASE WHEN a.attnotnull THEN '!' ELSE '' END)
      INTO actual
      FROM pg_catalog.pg_attribute a
      JOIN pg_catalog.pg_type t ON t.oid = a.atttypid
      JOIN pg_catalog.pg_class c ON c.oid = a.attrelid
     WHERE c.relnamespace = ns_oid AND c.relname = 'schema_version' AND a.attnum > 0 AND NOT a.attisdropped;
    IF actual IS DISTINCT FROM '{"singleton":"bool!","version":"int4!"}'::jsonb
        OR (SELECT count(*) FROM schema_version) <> 1
        OR NOT EXISTS (
            SELECT FROM pg_catalog.pg_constraint k
            JOIN pg_catalog.pg_class c ON c.oid = k.conrelid
            WHERE c.relnamespace = ns_oid AND c.relname = 'schema_version'
              AND k.convalidated AND k.contype = 'p'
              AND pg_catalog.pg_get_constraintdef(k.oid) = 'PRIMARY KEY (singleton)'
        )
        OR NOT EXISTS (
            SELECT FROM pg_catalog.pg_constraint k
            JOIN pg_catalog.pg_class c ON c.oid = k.conrelid
            WHERE c.relnamespace = ns_oid AND c.relname = 'schema_version'
              AND k.convalidated AND k.contype = 'c'
              AND pg_catalog.pg_get_constraintdef(k.oid) = 'CHECK (singleton)'
        ) THEN
        RAISE EXCEPTION 'Invalid schema_version shape, constraints or row count';
    END IF;
    SELECT version INTO STRICT prior FROM schema_version WHERE singleton IS TRUE;
    IF prior NOT IN (24, 25) THEN
        RAISE EXCEPTION 'Expected schema v24 or v25 (actual=%)', prior;
    END IF;
    PERFORM pg_catalog.set_config('kodex_v25.prior_version', prior::text, true);

    -- Verify predecessor v24 columns and absence of generated/identity/inherited/custom-type columns.
    IF EXISTS (
        SELECT FROM pg_catalog.pg_class c
        JOIN pg_catalog.pg_attribute a ON a.attrelid = c.oid
        JOIN pg_catalog.pg_type t ON t.oid = a.atttypid
        WHERE c.relnamespace = ns_oid
          AND c.relname IN ('schema_version', 'cloud_environments', 'cloud_device_tokens', 'cloud_providers', 'cloud_browser_sessions', 'cloud_mcp_servers')
          AND a.attnum > 0 AND NOT a.attisdropped
          AND (t.typnamespace <> 'pg_catalog'::regnamespace
              OR a.attgenerated <> '' OR a.attidentity <> '' OR a.attinhcount <> 0)
    ) THEN
        RAISE EXCEPTION 'Unexpected column type or generation mode on target tables';
    END IF;

    SELECT pg_catalog.jsonb_object_agg(a.attname, t.typname::text || CASE WHEN a.attnotnull THEN '!' ELSE '' END)
      INTO actual FROM pg_catalog.pg_attribute a JOIN pg_catalog.pg_type t ON t.oid = a.atttypid
      JOIN pg_catalog.pg_class c ON c.oid = a.attrelid
     WHERE c.relnamespace = ns_oid AND c.relname = 'cloud_environments' AND a.attnum > 0 AND NOT a.attisdropped;
    IF actual IS DISTINCT FROM '{
        "owner_kind":"text!", "tenant_id":"text!", "user_id":"text",
        "environment_id":"text!", "display_name":"text!", "custom_display_name":"text",
        "os_platform":"text!", "hostname":"text!", "auto_detected_shells_json":"text!",
        "host_default_shell":"text", "revoked_at":"timestamptz", "last_heartbeat_at":"timestamptz",
        "created_at":"timestamptz!", "next_connection_generation":"int8!"
    }'::jsonb THEN
        RAISE EXCEPTION 'Unexpected cloud_environments column layout';
    END IF;

    SELECT pg_catalog.jsonb_object_agg(a.attname, t.typname::text || CASE WHEN a.attnotnull THEN '!' ELSE '' END)
      INTO actual FROM pg_catalog.pg_attribute a JOIN pg_catalog.pg_type t ON t.oid = a.atttypid
      JOIN pg_catalog.pg_class c ON c.oid = a.attrelid
     WHERE c.relnamespace = ns_oid AND c.relname = 'cloud_device_tokens' AND a.attnum > 0 AND NOT a.attisdropped;
    IF actual IS DISTINCT FROM '{
        "user_id":"text", "token_id":"text!", "label":"text!", "token_hash":"text!", "role":"text!",
        "bound_environment_id":"text", "created_at":"timestamptz!", "expires_at":"timestamptz",
        "revoked_at":"timestamptz", "last_used_at":"timestamptz"
    }'::jsonb THEN
        RAISE EXCEPTION 'Unexpected cloud_device_tokens column layout';
    END IF;

    SELECT pg_catalog.jsonb_object_agg(a.attname, t.typname::text || CASE WHEN a.attnotnull THEN '!' ELSE '' END)
      INTO actual FROM pg_catalog.pg_attribute a JOIN pg_catalog.pg_type t ON t.oid = a.atttypid
      JOIN pg_catalog.pg_class c ON c.oid = a.attrelid
     WHERE c.relnamespace = ns_oid AND c.relname = 'cloud_providers' AND a.attnum > 0 AND NOT a.attisdropped;
    IF actual IS DISTINCT FROM '{
        "owner_kind":"text!", "tenant_id":"text", "user_id":"text",
        "id":"text!", "label":"text!", "protocol":"text!", "capabilities_json":"text!",
        "compaction_strategy_json":"text!", "base_url":"text", "api_key":"text", "gemini_store":"bool",
        "image_model":"text", "extra_models_json":"text!", "model_overrides_json":"text!",
        "account_id":"text", "email":"text", "subscription_plan":"text", "access_token":"text",
        "refresh_token":"text", "id_token":"text", "expires_at":"timestamptz", "last_refresh_at":"timestamptz",
        "health":"text!", "last_error":"text", "created_at":"timestamptz!", "updated_at":"timestamptz!"
    }'::jsonb THEN
        RAISE EXCEPTION 'Unexpected cloud_providers column layout (ensure v22-to-v23.sql ran first)';
    END IF;

    SELECT pg_catalog.jsonb_object_agg(a.attname, t.typname::text || CASE WHEN a.attnotnull THEN '!' ELSE '' END)
      INTO actual FROM pg_catalog.pg_attribute a JOIN pg_catalog.pg_type t ON t.oid = a.atttypid
      JOIN pg_catalog.pg_class c ON c.oid = a.attrelid
     WHERE c.relnamespace = ns_oid AND c.relname = 'cloud_browser_sessions' AND a.attnum > 0 AND NOT a.attisdropped;
    IF actual IS DISTINCT FROM '{
        "user_id":"text!", "session_id_hash":"text!", "token_id":"text", "auth_method":"text!",
        "created_at":"timestamptz!", "expires_at":"timestamptz!", "revoked_at":"timestamptz", "last_seen_at":"timestamptz"
    }'::jsonb THEN
        RAISE EXCEPTION 'Unexpected cloud_browser_sessions column layout';
    END IF;

    -- Confirm v24 MCP column is already present so an older schema with a modified version cannot pass.
    IF NOT EXISTS (
        SELECT FROM pg_catalog.pg_class c
        JOIN pg_catalog.pg_attribute a ON a.attrelid = c.oid
        JOIN pg_catalog.pg_attrdef d ON d.adrelid = a.attrelid AND d.adnum = a.attnum
        WHERE c.relnamespace = ns_oid AND c.relname = 'cloud_mcp_servers'
          AND a.attname = 'http_epoch' AND NOT a.attisdropped
          AND a.atttypid = 'pg_catalog.int8'::regtype AND a.attnotnull
          AND pg_catalog.pg_get_expr(d.adbin, d.adrelid) IN ('0', '0::bigint', '''0''::bigint')
    ) THEN
        RAISE EXCEPTION 'Missing v24 cloud_mcp_servers.http_epoch BIGINT NOT NULL DEFAULT 0 (ensure v23-to-v24.sql ran first)';
    END IF;

    -- Confirm ownership, uniqueness and foreign key invariants relied upon by scoped queries and cascades.
    SELECT r.tbl || ':' || r.def INTO missing
    FROM (VALUES
        ('cloud_environments', 'p', 'PRIMARY KEY (environment_id)'),
        ('cloud_environments', 'f', 'FOREIGN KEY (tenant_id) REFERENCES tenants(tenant_id) ON DELETE CASCADE'),
        ('cloud_environments', 'f', 'FOREIGN KEY (user_id, tenant_id) REFERENCES users(user_id, tenant_id) ON DELETE CASCADE'),
        ('cloud_device_tokens', 'p', 'PRIMARY KEY (token_id)'),
        ('cloud_device_tokens', 'u', 'UNIQUE (token_hash)'),
        ('cloud_device_tokens', 'f', 'FOREIGN KEY (user_id) REFERENCES users(user_id) ON DELETE CASCADE'),
        ('cloud_device_tokens', 'f', 'FOREIGN KEY (bound_environment_id) REFERENCES cloud_environments(environment_id) ON DELETE CASCADE'),
        ('cloud_providers', 'p', 'PRIMARY KEY (id)'),
        ('cloud_providers', 'f', 'FOREIGN KEY (tenant_id) REFERENCES tenants(tenant_id) ON DELETE CASCADE'),
        ('cloud_providers', 'f', 'FOREIGN KEY (user_id, tenant_id) REFERENCES users(user_id, tenant_id) ON DELETE CASCADE'),
        ('cloud_browser_sessions', 'p', 'PRIMARY KEY (session_id_hash)'),
        ('cloud_browser_sessions', 'f', 'FOREIGN KEY (user_id) REFERENCES users(user_id) ON DELETE CASCADE'),
        ('cloud_browser_sessions', 'f', 'FOREIGN KEY (token_id) REFERENCES cloud_device_tokens(token_id) ON DELETE CASCADE')
    ) AS r(tbl, contype, def)
    WHERE NOT EXISTS (
        SELECT FROM pg_catalog.pg_constraint k
        JOIN pg_catalog.pg_class c ON c.oid = k.conrelid
        WHERE c.relnamespace = ns_oid AND c.relname = r.tbl
          AND k.convalidated AND k.contype = r.contype::"char"
          AND pg_catalog.pg_get_constraintdef(k.oid) = r.def
    ) LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'Missing or invalid prerequisite constraint: %', missing;
    END IF;

    SELECT r.tbl || '.' || r.name INTO missing
    FROM (VALUES
        ('cloud_environments', 'cloud_environments_owner_check'),
        ('cloud_device_tokens', 'cloud_device_tokens_owner_check'),
        ('cloud_providers', 'cloud_providers_owner_check')
    ) AS r(tbl, name)
    WHERE NOT EXISTS (
        SELECT FROM pg_catalog.pg_constraint k
        JOIN pg_catalog.pg_class c ON c.oid = k.conrelid
        WHERE c.relnamespace = ns_oid AND c.relname = r.tbl
          AND k.convalidated AND k.contype = 'c' AND k.conname = r.name
    ) LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'Missing or unvalidated owner CHECK constraint: %', missing;
    END IF;

    -- Confirm pre-existing historical indexes remain valid and ready.
    SELECT r.tbl || '.' || r.idx INTO missing
    FROM (VALUES
        ('cloud_environments', 'uq_cloud_environments_active_name'),
        ('cloud_device_tokens', 'idx_cloud_device_tokens_bound_env'),
        ('cloud_providers', 'uq_cloud_providers_tenant_label'),
        ('cloud_providers', 'uq_cloud_providers_platform_label'),
        ('cloud_browser_sessions', 'idx_cloud_browser_sessions_token_id'),
        ('cloud_browser_sessions', 'idx_cloud_browser_sessions_expires_at')
    ) AS r(tbl, idx)
    WHERE NOT EXISTS (
        SELECT FROM pg_catalog.pg_index x
        JOIN pg_catalog.pg_class t ON t.oid = x.indrelid
        JOIN pg_catalog.pg_class i ON i.oid = x.indexrelid
        WHERE t.relnamespace = ns_oid AND i.relnamespace = ns_oid
          AND t.relname = r.tbl AND i.relname = r.idx
          AND x.indisvalid AND x.indisready AND x.indislive
    ) LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'Missing or invalid prerequisite index: %', missing;
    END IF;

    IF prior = 24 THEN
        -- Refuse pre-existing relations colliding with any v25 index name (no silent skip).
        SELECT c.relname INTO missing
        FROM pg_catalog.pg_class c
        WHERE c.relnamespace = ns_oid
          AND c.relname IN (
              'idx_cloud_environments_tenant_user',
              'idx_cloud_device_tokens_user',
              'idx_cloud_providers_user',
              'idx_cloud_browser_sessions_user',
              'idx_cloud_browser_sessions_revoked'
          )
        LIMIT 1;
        IF FOUND THEN
            RAISE EXCEPTION 'Relation % already exists on v24; refusing to skip or overwrite', missing;
        END IF;
    END IF;
END
$check_prior$;

SELECT version = 24 AS upgrade FROM schema_version \gset
\if :upgrade
    \ir ../../backend/persistence/src/main/resources/cloud-v25-metadata-indexes.sql
\endif

\if :{?app_role}
\else
    SELECT coalesce((SELECT rolname::text FROM pg_catalog.pg_roles WHERE rolname = 'kodex_app'), '') AS app_role \gset
\endif
\if :{?read_only_role}
\else
    \set read_only_role ''
\endif
SELECT pg_catalog.set_config('kodex_v25.writer', :'app_role', true) AS writer,
       pg_catalog.set_config('kodex_v25.reader', :'read_only_role', true) AS reader \gset

DO $verify_and_bump$
DECLARE
    target_schema TEXT := pg_catalog.current_setting('kodex_v25.target_schema');
    prior INTEGER := pg_catalog.current_setting('kodex_v25.prior_version')::integer;
    writer TEXT := nullif(pg_catalog.current_setting('kodex_v25.writer'), '');
    reader TEXT := nullif(pg_catalog.current_setting('kodex_v25.reader'), '');
    ns_oid OID;
    ns_owner OID;
    missing TEXT;
    changed INTEGER;
    r RECORD;
    rel RECORD;
    priv TEXT;
    target_tables TEXT[] := ARRAY['cloud_environments', 'cloud_device_tokens', 'cloud_providers', 'cloud_browser_sessions'];
    private_tables TEXT[] := ARRAY[
        'schema_version', 'scheduled_jobs', 'schedules', 'pending_events', 'pg_wakeup_outbox',
        'cloud_backend_metadata', 'cloud_environments', 'cloud_environment_shells', 'cloud_device_tokens',
        'cloud_browser_sessions', 'cloud_webauthn_credentials', 'cloud_providers', 'cloud_oauth_attempts',
        'cloud_device_auth', 'cloud_passkey_challenges', 'tenants', 'users', 'tenant_invitations',
        'user_shared_settings', 'tenant_shared_settings', 'cloud_mcp_servers', 'user_notification_hooks',
        'user_web_push_subscriptions', 'subagent_directory'
    ];
    all_privs TEXT[] := ARRAY['SELECT', 'INSERT', 'UPDATE', 'DELETE', 'TRUNCATE', 'REFERENCES', 'TRIGGER', 'MAINTAIN'];
BEGIN
    SELECT n.oid, n.nspowner INTO STRICT ns_oid, ns_owner
    FROM pg_catalog.pg_namespace n WHERE n.nspname = target_schema;

    -- Exact definition verification for all five v25 non-unique default B-tree indexes.
    SELECT spec.tbl || '.' || spec.idx INTO missing
    FROM (VALUES
        ('cloud_environments', 'idx_cloud_environments_tenant_user', ARRAY['tenant_id', 'user_id']::text[], NULL::text),
        ('cloud_device_tokens', 'idx_cloud_device_tokens_user', ARRAY['user_id']::text[], '(user_id IS NOT NULL)'),
        ('cloud_providers', 'idx_cloud_providers_user', ARRAY['user_id']::text[], '(user_id IS NOT NULL)'),
        ('cloud_browser_sessions', 'idx_cloud_browser_sessions_user', ARRAY['user_id']::text[], NULL::text),
        ('cloud_browser_sessions', 'idx_cloud_browser_sessions_revoked', ARRAY['revoked_at']::text[], '(revoked_at IS NOT NULL)')
    ) AS spec(tbl, idx, cols, pred)
    WHERE NOT EXISTS (
        SELECT FROM pg_catalog.pg_index x
        JOIN pg_catalog.pg_class t ON t.oid = x.indrelid
        JOIN pg_catalog.pg_class i ON i.oid = x.indexrelid
        JOIN pg_catalog.pg_am am ON am.oid = i.relam
        WHERE t.relnamespace = ns_oid AND i.relnamespace = ns_oid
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
    ) LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'Missing or invalid v25 metadata index: %', missing;
    END IF;

    -- Verify writer role permissions on both v24->v25 and idempotent v25 paths.
    IF writer IS NOT NULL THEN
        IF NOT EXISTS (SELECT FROM pg_catalog.pg_roles WHERE rolname = writer) THEN
            RAISE EXCEPTION 'Unknown app_role: %', writer;
        END IF;
        IF writer IN ('public', 'kodex_sql_ro') OR writer = reader THEN
            RAISE EXCEPTION 'Invalid app_role: %', writer;
        END IF;
        IF NOT pg_catalog.has_schema_privilege(writer, ns_oid, 'USAGE') THEN
            RAISE EXCEPTION 'app_role % lacks USAGE on schema %', writer, target_schema;
        END IF;
        IF pg_catalog.has_schema_privilege(writer, ns_oid, 'CREATE')
            AND NOT pg_catalog.pg_has_role(writer, ns_owner, 'USAGE') THEN
            RAISE EXCEPTION 'Non-owner app_role % must not have CREATE on schema %', writer, target_schema;
        END IF;
        IF NOT pg_catalog.has_table_privilege(writer, (SELECT c.oid FROM pg_catalog.pg_class c WHERE c.relnamespace = ns_oid AND c.relname = 'schema_version'), 'SELECT') THEN
            RAISE EXCEPTION 'app_role % lacks SELECT on schema_version', writer;
        END IF;
        FOREACH missing IN ARRAY target_tables LOOP
            FOREACH priv IN ARRAY ARRAY['SELECT', 'INSERT', 'UPDATE', 'DELETE'] LOOP
                IF NOT pg_catalog.has_table_privilege(writer, (SELECT c.oid FROM pg_catalog.pg_class c WHERE c.relnamespace = ns_oid AND c.relname = missing), priv) THEN
                    RAISE EXCEPTION 'app_role % lacks % on %', writer, priv, missing;
                END IF;
            END LOOP;
        END LOOP;
    END IF;

    -- Verify PUBLIC, kodex_sql_ro and configured read_only_role have no access to private tables.
    IF reader IS NOT NULL AND NOT EXISTS (SELECT FROM pg_catalog.pg_roles WHERE rolname = reader) THEN
        RAISE EXCEPTION 'Unknown read_only_role: %', reader;
    END IF;
    FOR r IN
        SELECT 'public'::name AS rolname, false AS rolsuper, false AS rolbypassrls, true AS is_public
        UNION ALL
        SELECT rolname, rolsuper, rolbypassrls, false AS is_public
        FROM pg_catalog.pg_roles
        WHERE rolname IN ('kodex_sql_ro', reader)
    LOOP
        IF NOT r.is_public THEN
            IF r.rolsuper OR r.rolbypassrls THEN
                RAISE EXCEPTION 'Unsafe read-only role % (superuser or bypassrls)', r.rolname;
            END IF;
            IF pg_catalog.has_schema_privilege(r.rolname, ns_oid, 'CREATE') THEN
                RAISE EXCEPTION 'Role % must not have CREATE on schema %', r.rolname, target_schema;
            END IF;
        END IF;
        FOR rel IN
            SELECT c.oid, c.relname
            FROM pg_catalog.pg_class c
            WHERE c.relnamespace = ns_oid AND c.relname = ANY(private_tables)
        LOOP
            IF pg_catalog.has_any_column_privilege(r.rolname, rel.oid, 'SELECT,INSERT,UPDATE,REFERENCES') THEN
                RAISE EXCEPTION 'Unexpected effective column privilege for % on private table %', r.rolname, rel.relname;
            END IF;
            FOREACH priv IN ARRAY all_privs LOOP
                IF pg_catalog.has_table_privilege(r.rolname, rel.oid, priv) THEN
                    RAISE EXCEPTION 'Unexpected effective % privilege for % on private table %', priv, r.rolname, rel.relname;
                END IF;
            END LOOP;
        END LOOP;
    END LOOP;

    IF prior = 24 THEN
        UPDATE schema_version SET version = 25 WHERE singleton IS TRUE AND version = 24;
        GET DIAGNOSTICS changed = ROW_COUNT;
        IF changed <> 1 THEN
            RAISE EXCEPTION 'Failed to advance schema_version from v24 to v25 (row_count=%)', changed;
        END IF;
    END IF;

    IF (SELECT count(*) FROM schema_version) <> 1
        OR NOT EXISTS (SELECT FROM schema_version WHERE singleton IS TRUE AND version = 25) THEN
        RAISE EXCEPTION 'Expected a single v25 schema_version row after verification';
    END IF;
END
$verify_and_bump$;

\if :standalone
    COMMIT;
\endif
