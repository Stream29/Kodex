-- Stop v10 writers first. The new timeline discriminators are not readable by v10.
-- psql -v ON_ERROR_STOP=1 -v target_schema=public -f v10-to-v11.sql
\set ON_ERROR_STOP on
BEGIN;
SET LOCAL search_path TO :"target_schema", pg_catalog;
LOCK TABLE schema_version IN ACCESS EXCLUSIVE MODE;
DO $$
BEGIN
    UPDATE schema_version SET version = 11 WHERE singleton AND version = 10;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Expected PostgreSQL schema_version = 10';
    END IF;
END $$;
COMMIT;
