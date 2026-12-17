-- PostgreSQL 17. Stop all v13 backends/writers before executing as the schema owner
-- (must also own agent_history_frontier and be able to update schema_version).
-- psql -X -v target_schema=kodex -f scripts/maintenance/v13-to-v14.sql
-- No history, queue, event or identity data are rewritten. Do not mix v13/v14 writers.
-- App and directory query roles retain schema USAGE, table SELECT and function EXECUTE.
-- With custom default ACLs, grant EXECUTE on agent_history_position(integer, integer)
-- to the roles allowed to call agent_history_frontier before reopening writers.
-- After COMMIT, read back in a separate connection as owner or the app role:
--   SELECT version FROM "kodex".schema_version WHERE singleton;  -- must return exactly 14
-- Replace "kodex" with the target schema above.
\set ON_ERROR_STOP on

BEGIN;
SET LOCAL search_path = pg_catalog, pg_temp;
SELECT pg_catalog.set_config('search_path', pg_catalog.format('%I, pg_catalog, pg_temp', :'target_schema'), true),
       pg_catalog.set_config('kodex_v14.target_schema', :'target_schema', true);

DO $check$
BEGIN
    IF current_schema() IS DISTINCT FROM current_setting('kodex_v14.target_schema')
       OR current_schema() LIKE 'pg\_%' OR current_schema() = 'information_schema' THEN
        RAISE EXCEPTION 'Invalid or inaccessible target schema';
    END IF;
    LOCK TABLE schema_version IN ACCESS EXCLUSIVE MODE;
    IF (SELECT count(*) FROM schema_version) <> 1
       OR NOT EXISTS (SELECT FROM schema_version WHERE singleton AND version = 13) THEN
        RAISE EXCEPTION 'Expected PostgreSQL schema_version = 13';
    END IF;
END
$check$;

-- Both functions capture this transaction's target-schema search_path. They execute as
-- the caller; existing table ACLs and row-level policies remain in effect.
\ir ../../agent-core/storage/postgres/src/main/resources/agent-history-frontier-v14.sql
UPDATE schema_version SET version = 14 WHERE singleton;
COMMIT;
