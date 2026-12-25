-- Stop v20 writers and back up first. Run as schema owner with psql -X -v target_schema=...
-- Set app_role for a separate writer and read_only_role for a non-default agent SQL role.
\set ON_ERROR_STOP on
BEGIN;
\if :{?target_schema}
\else
    SELECT current_schema() AS target_schema \gset
\endif
SET LOCAL search_path = pg_catalog, pg_temp;
SELECT set_config('search_path', format('%I, pg_catalog, pg_temp', :'target_schema'), true);
SELECT current_schema() = :'target_schema' AND current_schema() NOT LIKE 'pg\_%'
       AND current_schema() <> 'information_schema' AS valid_schema \gset
\if :valid_schema
\else
    DO $$ BEGIN RAISE EXCEPTION 'Invalid target schema'; END $$;
\endif
LOCK TABLE schema_version IN ACCESS EXCLUSIVE MODE;
DO $$ BEGIN
    IF (SELECT count(*) FROM schema_version) <> 1 OR NOT EXISTS (
        SELECT FROM schema_version WHERE singleton AND version IN (20, 21)
    ) THEN RAISE EXCEPTION 'Expected a single v20 or v21 schema_version row'; END IF;
END $$;
SELECT version = 20 AS upgrade FROM schema_version \gset
\if :upgrade
    \ir ../../backend/persistence/src/main/resources/cloud-v21-web-push.sql
    \if :{?app_role}
    \else
        SELECT coalesce(to_regrole('kodex_app')::text, '') AS app_role \gset
    \endif
    \if :{?read_only_role}
    \else
        \set read_only_role ''
    \endif
    SELECT set_config('kodex_v21.writer', :'app_role', true), set_config('kodex_v21.reader', :'read_only_role', true);
    DO $$ DECLARE
        writer text := nullif(current_setting('kodex_v21.writer'), '');
        reader text := nullif(current_setting('kodex_v21.reader'), '');
    BEGIN
        IF writer IS NOT NULL THEN
            IF writer IN ('kodex_sql_ro', 'public') OR writer = reader OR NOT (
                has_table_privilege(writer, 'cloud_browser_sessions', 'INSERT') AND
                has_table_privilege(writer, 'cloud_browser_sessions', 'SELECT') AND
                has_table_privilege(writer, 'cloud_browser_sessions', 'UPDATE')
            ) THEN RAISE EXCEPTION 'Expected existing browser session writer'; END IF;
            EXECUTE format('GRANT SELECT, INSERT, UPDATE ON cloud_web_push_subscriptions TO %I', writer);
        END IF;
        IF reader IS NOT NULL THEN
            EXECUTE format('REVOKE ALL ON cloud_web_push_subscriptions FROM %I', reader);
        END IF;
        IF EXISTS (SELECT FROM pg_roles WHERE rolname IN ('kodex_sql_ro', reader) AND (
            has_any_column_privilege(oid, 'cloud_web_push_subscriptions', 'SELECT,INSERT,UPDATE,REFERENCES') OR
            has_table_privilege(oid, 'cloud_web_push_subscriptions', 'DELETE,TRUNCATE,TRIGGER')
        )) THEN RAISE EXCEPTION 'Agent SQL cannot have push subscription privileges'; END IF;
    END $$;
    UPDATE schema_version SET version = 21 WHERE singleton AND version = 20;
\endif
COMMIT;
