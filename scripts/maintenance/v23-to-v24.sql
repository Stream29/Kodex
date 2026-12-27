-- Offline only, as schema owner. See v23-to-v24.md. Also works under psql -1.
\set ON_ERROR_STOP on
SELECT pg_catalog.set_config('kodex_v24.outer_tx', 'yes', true) AS marker \gset
SELECT pg_catalog.current_setting('kodex_v24.outer_tx', true) IS DISTINCT FROM 'yes' AS standalone \gset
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
LOCK TABLE :"target_schema".schema_version IN ACCESS EXCLUSIVE MODE;
LOCK TABLE :"target_schema".cloud_mcp_servers IN ACCESS EXCLUSIVE MODE;
DO $$
DECLARE
    layout TEXT[];
BEGIN
    IF (SELECT count(*) FROM pg_class WHERE relnamespace = (SELECT oid FROM pg_namespace WHERE nspname = current_schema())
        AND relname IN ('schema_version', 'cloud_mcp_servers') AND relkind = 'r'
        AND relpersistence = 'p' AND NOT relrowsecurity) <> 2 THEN
        RAISE EXCEPTION 'Expected ordinary private Kodex tables';
    END IF;
    IF (SELECT count(*) FROM schema_version) <> 1 OR NOT EXISTS (
        SELECT FROM schema_version WHERE singleton IS TRUE AND version IN (23, 24)
    ) THEN RAISE EXCEPTION 'Expected a single v23 or v24 schema_version row'; END IF;

    SELECT array_agg(a.attname::text || ':' || t.typname::text || CASE WHEN a.attnotnull THEN '!' ELSE '' END
                     ORDER BY a.attname COLLATE "C")
    INTO layout FROM pg_attribute a LEFT JOIN pg_type t
        ON t.oid = a.atttypid AND t.typnamespace = 'pg_catalog'::regnamespace
    WHERE a.attrelid = 'cloud_mcp_servers'::regclass AND a.attnum > 0 AND NOT a.attisdropped
          AND a.attname <> 'http_epoch';
    IF layout IS DISTINCT FROM ARRAY[
        'config_json:jsonb!', 'created_at:timestamptz!', 'generation:int8!', 'name:text!', 'oauth_state_json:jsonb',
        'owner_kind:text!', 'server_id:text!', 'tenant_id:text!', 'updated_at:timestamptz!', 'user_id:text'
    ] OR NOT EXISTS (SELECT FROM pg_constraint WHERE conrelid = 'cloud_mcp_servers'::regclass
        AND convalidated AND contype = 'p' AND pg_get_constraintdef(oid) = 'PRIMARY KEY (server_id)')
      OR NOT EXISTS (SELECT FROM pg_constraint WHERE conrelid = 'cloud_mcp_servers'::regclass
        AND convalidated AND contype = 'u' AND pg_get_constraintdef(oid) = 'UNIQUE (tenant_id, name)') THEN
        RAISE EXCEPTION 'Unexpected cloud_mcp_servers layout';
    END IF;
    IF EXISTS (SELECT FROM cloud_mcp_servers WHERE generation < 0) THEN
        RAISE EXCEPTION 'Negative MCP generation';
    END IF;
END $$;
SELECT version = 23 AS upgrade FROM schema_version \gset
\if :upgrade
    -- No IF NOT EXISTS: a pre-existing column on v23 is an inconsistent state.
    \ir ../../backend/persistence/src/main/resources/cloud-v24-mcp.sql
\endif

\if :{?app_role}
\else
    SELECT coalesce(to_regrole('kodex_app')::text, '') AS app_role \gset
\endif
\if :{?read_only_role}
\else
    \set read_only_role ''
\endif
SELECT set_config('kodex_v24.writer', :'app_role', true) AS writer,
       set_config('kodex_v24.reader', :'read_only_role', true) AS reader \gset
DO $$
DECLARE
    servers REGCLASS := 'cloud_mcp_servers'::regclass;
    writer TEXT := nullif(current_setting('kodex_v24.writer'), '');
    reader TEXT := nullif(current_setting('kodex_v24.reader'), '');
    grantee NAME;
    priv TEXT;
BEGIN
    IF NOT EXISTS (
        SELECT FROM pg_attribute a JOIN pg_attrdef d ON d.adrelid = a.attrelid AND d.adnum = a.attnum
        WHERE a.attrelid = servers AND a.attname = 'http_epoch' AND NOT a.attisdropped
            AND a.atttypid = 'pg_catalog.int8'::regtype AND a.attnotnull AND a.attgenerated = '' AND a.attidentity = ''
            AND pg_get_expr(d.adbin, d.adrelid) IN ('0', '0::bigint', '''0''::bigint')
    ) THEN RAISE EXCEPTION 'Expected http_epoch BIGINT NOT NULL DEFAULT 0'; END IF;
    IF EXISTS (SELECT FROM cloud_mcp_servers WHERE http_epoch < 0 OR http_epoch > generation) THEN
        RAISE EXCEPTION 'Invalid MCP HTTP epoch';
    END IF;
    IF writer IS NOT NULL THEN
        FOREACH priv IN ARRAY ARRAY['SELECT', 'INSERT', 'UPDATE', 'DELETE'] LOOP
            IF NOT has_table_privilege(writer, servers, priv) THEN
                RAISE EXCEPTION 'Missing MCP writer privilege %', priv;
            END IF;
        END LOOP;
    END IF;
    IF reader IS NOT NULL AND NOT EXISTS (SELECT FROM pg_roles WHERE rolname = reader) THEN
        RAISE EXCEPTION 'Unknown read-only role';
    END IF;
    FOR grantee IN SELECT 'public'::name UNION SELECT rolname FROM pg_roles WHERE rolname IN ('kodex_sql_ro', reader) LOOP
        IF has_any_column_privilege(grantee, servers, 'SELECT,INSERT,UPDATE,REFERENCES')
            OR has_table_privilege(grantee, servers, 'DELETE,TRUNCATE,TRIGGER,MAINTAIN') THEN
            RAISE EXCEPTION 'Unexpected effective MCP grants to %', grantee;
        END IF;
    END LOOP;
    IF EXISTS (SELECT FROM schema_version WHERE singleton AND version = 23) THEN
        UPDATE schema_version SET version = 24 WHERE singleton AND version = 23;
        IF NOT FOUND THEN RAISE EXCEPTION 'Failed to advance schema version'; END IF;
    END IF;
    IF (SELECT count(*) FROM schema_version) <> 1
        OR NOT EXISTS (SELECT FROM schema_version WHERE singleton IS TRUE AND version = 24) THEN
        RAISE EXCEPTION 'Expected a single v24 schema_version row after validation';
    END IF;
END $$;
\if :standalone
    COMMIT;
\endif
