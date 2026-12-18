-- Run as schema owner: psql -X -v target_schema=public -f scripts/maintenance/backfill-subagent-timestamps.sql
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

-- Commit order, not wall-clock order, defines both boundaries. Leave empty histories untouched.
UPDATE agents AS a
SET created_at = COALESCE(a.created_at, (
        SELECT c.created_at FROM agent_commits AS c WHERE c.agent_id = a.agent_id
        ORDER BY c.commit_index ASC, c.ordinal ASC LIMIT 1
    )),
    updated_at = COALESCE(a.updated_at, (
        SELECT c.created_at FROM agent_commits AS c WHERE c.agent_id = a.agent_id
        ORDER BY c.commit_index DESC, c.ordinal DESC LIMIT 1
    ))
WHERE a.parent_agent_id IS NOT NULL
  AND (a.created_at IS NULL OR a.updated_at IS NULL)
  AND EXISTS (SELECT FROM agent_commits AS c WHERE c.agent_id = a.agent_id);
COMMIT;
