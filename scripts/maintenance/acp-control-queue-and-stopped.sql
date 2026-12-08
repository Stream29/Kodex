-- One-time PostgreSQL 17 cutover, not run by backend startup.
-- psql -X --dbname=<verified-target> -v target_schema=<backend-pg-schema> -f acp-control-queue-and-stopped.sql
-- Verify the target and a restorable backup. Stop admission (including schedules),
-- drain turns, submit handoffs and queues, and stop all old writers and bridges.
-- The retired submit ledger is deliberately dropped, including settled receipts;
-- pending rows cause rejection. Handle Redis queues and waiters separately; do not
-- flush shared Redis. Old and new writers must not overlap. After COMMIT, rollback
-- requires a separately approved restore and a plan for post-cutover writes.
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
       OR NOT EXISTS (SELECT FROM pg_constraint WHERE conrelid = to_regclass('acp_session_commits')
                      AND confrelid = to_regclass('sessions') AND contype = 'f' AND convalidated) THEN
        RAISE EXCEPTION 'ACP migration: expected unified sessions schema; run unified Sessions migration first';
    END IF;
END $$;
LOCK TABLE :"target_schema".acp_session_commits IN ACCESS EXCLUSIVE MODE;

-- Compare the exact validated old constraint with a canonical PostgreSQL-rendered
-- copy. This also rejects a rerun and unexpected or partially migrated schemas.
CREATE TEMP TABLE acp_expected_old_commit_types (
    type TEXT CHECK (type IN ('user_message', 'assistant_message', 'plan', 'ask_user_snapshot',
                              'error', 'turn_finished', 'reasoning', 'tool_call'))
) ON COMMIT DROP;
DO $$
DECLARE
    old_table regclass := to_regclass('acp_session_commits');
    ledger regclass := to_regclass('acp_submit_commands');
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint c
        WHERE c.conrelid = old_table AND c.conname = 'acp_session_commits_type_check'
          AND c.contype = 'c' AND c.convalidated
          AND pg_get_expr(c.conbin, c.conrelid) = (
              SELECT pg_get_expr(e.conbin, e.conrelid) FROM pg_constraint e
              WHERE e.conrelid = 'pg_temp.acp_expected_old_commit_types'::regclass AND e.contype = 'c'
          )
    ) THEN
        RAISE EXCEPTION 'ACP migration: expected the validated old commit type constraint';
    END IF;
    IF ledger IS NOT NULL THEN
        EXECUTE format('LOCK TABLE %s IN ACCESS EXCLUSIVE MODE', ledger);
        IF EXISTS (SELECT 1 FROM acp_submit_commands WHERE pending) THEN
            RAISE EXCEPTION 'ACP migration: pending submit commands must be drained';
        END IF;
    END IF;
END $$;

ALTER TABLE :"target_schema".acp_session_commits
    DROP CONSTRAINT acp_session_commits_type_check,
    ADD CONSTRAINT acp_session_commits_type_check
        CHECK (type IN ('user_message', 'assistant_message', 'plan', 'ask_user_snapshot',
                        'error', 'turn_finished', 'stopped', 'reasoning', 'tool_call'));
DROP TABLE IF EXISTS :"target_schema".acp_submit_commands;
COMMIT;
