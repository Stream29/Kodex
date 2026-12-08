-- One-time PostgreSQL 17 cutover, not run by backend startup.
-- psql -X --dbname=<verified-target> -v target_schema=<backend-pg-schema> -f sessions-manually-renamed.sql
-- Verify the target and a restorable backup. Stop admission (including schedules)
-- and all old writers before running. Old and new writers must not overlap.
-- After COMMIT, rollback requires a separately approved restore and a plan for
-- post-cutover writes.
\set ON_ERROR_STOP on
\set VERBOSITY terse
\if :{?target_schema}
\else
DO $$ BEGIN RAISE EXCEPTION 'Pass -v target_schema=<backend-pg-schema> to psql'; END $$;
\endif

BEGIN;
SET LOCAL lock_timeout = '5s';
SELECT EXISTS (SELECT FROM pg_namespace WHERE nspname::text = :'target_schema') AS valid_target \gset
\if :valid_target
SET LOCAL search_path TO :"target_schema", pg_temp;
SELECT COALESCE(current_schema()::text = :'target_schema', FALSE) AS valid_target \gset
\endif
\if :valid_target
\else
DO $$ BEGIN RAISE EXCEPTION 'target_schema must name an existing, accessible schema'; END $$;
\endif
DO $$
BEGIN
    IF NOT EXISTS (SELECT FROM pg_class WHERE oid = to_regclass('sessions') AND relkind = 'r')
       OR NOT EXISTS (SELECT FROM pg_class WHERE oid = to_regclass('acp_session_runtime') AND relkind = 'r')
       OR NOT EXISTS (SELECT FROM pg_class WHERE oid = to_regclass('acp_sessions') AND relkind = 'v')
       OR to_regclass('acp_submit_commands') IS NOT NULL THEN
        RAISE EXCEPTION 'Sessions migration: expected post-control-queue unified sessions schema';
    END IF;
END $$;
LOCK TABLE :"target_schema".sessions IN ACCESS EXCLUSIVE MODE;

DO $$
BEGIN
    IF EXISTS (
        SELECT 1 FROM pg_attribute
        WHERE attrelid = to_regclass('sessions')
          AND attname = 'manually_renamed'
          AND NOT attisdropped
    ) THEN
        RAISE EXCEPTION 'Sessions migration: manually_renamed column already exists';
    END IF;
END $$;

ALTER TABLE :"target_schema".sessions
    ADD COLUMN manually_renamed BOOLEAN NOT NULL DEFAULT FALSE;
COMMIT;
