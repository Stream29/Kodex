-- Stop old writers. This discards legacy shell registrations and default overrides.
-- psql -X -v target_schema=public -f scripts/maintenance/v16-to-v17.sql
\set ON_ERROR_STOP on
BEGIN;
SET LOCAL search_path = pg_catalog, pg_temp;
SELECT set_config('search_path', format('%I, pg_catalog, pg_temp', :'target_schema'), true);
SELECT current_schema() = :'target_schema' AND current_schema() NOT IN ('pg_catalog','information_schema')
       AND current_schema() NOT LIKE 'pg\_%' AS valid_schema \gset
\if :valid_schema
\else
    DO $$ BEGIN RAISE EXCEPTION 'Invalid or inaccessible target schema'; END $$;
\endif
LOCK TABLE schema_version IN ACCESS EXCLUSIVE MODE;
SELECT count(*) = 1 AND bool_and(singleton IS TRUE AND version = 17) AS already_current FROM schema_version \gset
\if :already_current
    COMMIT;
\else
DO $$ BEGIN
    IF (SELECT count(*) FROM schema_version) <> 1 OR NOT EXISTS (
        SELECT FROM schema_version WHERE singleton IS TRUE AND version = 16
    ) THEN
        RAISE EXCEPTION 'Expected a single schema version 16 row';
    END IF;
END $$;
ALTER TABLE cloud_environments DROP COLUMN default_shell_override;
DELETE FROM cloud_environment_shells;
ALTER TABLE cloud_environment_shells
    DROP COLUMN kind,
    DROP COLUMN spec_json,
    ADD COLUMN base_shell TEXT NOT NULL CONSTRAINT cloud_environment_shells_base_shell_check CHECK (btrim(base_shell) <> ''),
    ADD COLUMN script TEXT NOT NULL CONSTRAINT cloud_environment_shells_script_check CHECK (btrim(script) <> '');
UPDATE schema_version SET version = 17 WHERE singleton IS TRUE AND version = 16;
COMMIT;
\endif
