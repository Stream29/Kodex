-- PostgreSQL 17, run as owner using psql -X -f. See v28-to-v29.md.
\set ON_ERROR_STOP on
SELECT pg_catalog.set_config('kodex_v29.outer_tx', 'yes', true) AS marker \gset
SELECT pg_catalog.current_setting('kodex_v29.outer_tx', true) IS DISTINCT FROM 'yes' AS standalone \gset
\if :standalone
    BEGIN;
\endif
SET LOCAL lock_timeout = '30s';
\if :{?target_schema}
\else
    SELECT pg_catalog.current_schema() AS target_schema \gset
\endif
\if :{?app_role}
\else
    SELECT current_user AS app_role \gset
\endif
\if :{?ro_role}
\else
    \set ro_role ''
\endif
SET LOCAL search_path TO pg_catalog, pg_temp;
SELECT set_config('kodex_v29.app_role', :'app_role', true) AS writer,
       set_config('kodex_v29.ro_role', :'ro_role', true) AS reader,
       set_config('kodex_v29.schema', :'target_schema', true) AS target,
       set_config('search_path', format('%I, pg_catalog, pg_temp', :'target_schema'), true) AS migration_path \gset
LOCK TABLE ONLY :"target_schema".schema_version IN ACCESS EXCLUSIVE MODE;
DO $$
BEGIN
    IF current_schema() IS DISTINCT FROM current_setting('kodex_v29.schema')
       OR (SELECT count(*) FROM schema_version) <> 1
       OR NOT EXISTS (SELECT FROM schema_version WHERE singleton IS TRUE AND version IN (28,29))
       OR (SELECT version = 29 FROM schema_version) <> (to_regclass('agent_frozen_outcomes') IS NOT NULL)
       OR (SELECT count(*) FROM cloud_system_policy) <> 1
       OR NOT EXISTS (SELECT FROM cloud_system_policy WHERE singleton IS TRUE)
       OR NOT EXISTS (SELECT FROM pg_attribute WHERE attrelid = 'tenants'::regclass AND attname = 'deleting_at'
                      AND NOT attisdropped AND NOT attnotnull AND atttypid = 'timestamptz'::regtype)
       OR EXISTS (SELECT FROM pg_class WHERE oid IN ('schema_version'::regclass, 'agents'::regclass,
                      'agent_commits'::regclass, 'users'::regclass, 'tenants'::regclass) AND relowner <> current_user::regrole)
    THEN RAISE EXCEPTION 'Expected owner-controlled v28 (upgrade) or v29 (verify only) schema'; END IF;
END $$;
\ir ../../backend/persistence/src/main/resources/cloud-v29-isolation.sql
SELECT version = 28 AS upgrade FROM schema_version \gset
\if :upgrade
    \ir ../../backend/persistence/src/main/resources/cloud-v29-agent-access.sql
    \ir ../../backend/persistence/src/main/resources/cloud-v29-isolation.sql
\endif
\ir ../../backend/persistence/src/main/resources/cloud-v29-verify.sql
DO $$
BEGIN
    IF EXISTS (SELECT FROM agents WHERE parent_agent_id IS NULL
               AND catalog_frontier IS DISTINCT FROM agent_history_frontier(agent_id)) THEN
        RAISE EXCEPTION 'Session catalog frontier does not match history';
    END IF;
END $$;
\if :upgrade
    UPDATE schema_version SET version = 29 WHERE singleton IS TRUE AND version = 28;
\endif
DO $$
BEGIN
    IF (SELECT count(*) FROM schema_version) <> 1
       OR NOT EXISTS (SELECT FROM schema_version WHERE singleton IS TRUE AND version = 29)
    THEN RAISE EXCEPTION 'Expected exactly one v29 version row'; END IF;
END $$;
\if :standalone
    COMMIT;
\endif
