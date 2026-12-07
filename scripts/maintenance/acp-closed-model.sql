-- One-time PostgreSQL 17 cutover; not run by backend startup.
-- psql -X --dbname=<verified-target> -v acp_schema=<backend-pg-schema> -f acp-closed-model.sql
--
-- Before cutover, verify the target and a restorable PG backup. Stop admission
-- (including schedules), drain in-flight ACP turns, submit handoffs and queues,
-- and settle live waiters before stopping all old writers and bridges. Do not
-- carry bridge credentials or live SSE subscriptions across the cutover.
-- The new backend uses state-v2 and pub-v2 under the same ACP Redis prefix.
-- Keep the queue, waiter and delivery-receipt keys; do not flush shared Redis
-- or change the global turn prefix. Old and new writers must not overlap.
-- On error psql exits nonzero and the transaction rolls back on disconnect.
-- After COMMIT, do not pair the old backend with the new schema. Rolling back
-- then requires a separately approved restore and a plan for post-cutover writes.
\set ON_ERROR_STOP on
\set VERBOSITY terse
\if :{?acp_schema}
\else
DO $$ BEGIN RAISE EXCEPTION 'Pass -v acp_schema=<backend-pg-schema> to psql'; END $$;
\endif

BEGIN;
SET LOCAL lock_timeout = '5s';
SET LOCAL search_path TO pg_catalog, :"acp_schema", pg_temp;

-- Use the declared schema explicitly. A rerun fails here because acp_configs
-- no longer exists. Never try to repair partial or already migrated state.
LOCK TABLE :"acp_schema".acp_sessions, :"acp_schema".acp_client_configs,
           :"acp_schema".acp_configs IN ACCESS EXCLUSIVE MODE;

DO $$
DECLARE
    bad_session integer;
    reason text;
BEGIN
    IF (SELECT array_agg(attname::text ORDER BY attname::text COLLATE "C")
        FROM pg_attribute
        WHERE attrelid = 'acp_sessions'::regclass AND attnum > 0 AND NOT attisdropped)
        IS DISTINCT FROM ARRAY[
            'acp_session_id', 'archived', 'client_config_id', 'client_external_session_id', 'client_launch_json',
            'created_at', 'cwd', 'environment_id', 'external_session_id', 'last_config_json', 'last_usage_json',
            'provider', 'title', 'updated_at'
        ] THEN
        RAISE EXCEPTION 'ACP migration: expected the old acp_sessions column layout';
    END IF;

    IF EXISTS (SELECT 1 FROM acp_configs) THEN
        RAISE EXCEPTION 'ACP migration: legacy provider defaults table is not empty';
    END IF;

    SELECT acp_session_id, diagnosis INTO bad_session, reason
    FROM (
        SELECT s.acp_session_id, CASE
            WHEN s.client_config_id IS NULL OR s.client_config_id ~ '^[[:space:]]*$'
                THEN 'missing client binding'
            WHEN c.config_id IS NULL
                THEN 'missing referenced client configuration'
            WHEN s.client_external_session_id IS NULL OR s.client_external_session_id ~ '^[[:space:]]*$'
                THEN 'missing real remote session ID'
            WHEN s.environment_id IS DISTINCT FROM c.environment_id
                THEN 'client environment differs from the saved environment'
            WHEN c.command ~ '^[[:space:]]*$' OR c.args_json IS NOT JSON ARRAY
              OR s.client_launch_json IS NULL OR s.client_launch_json IS NOT JSON ARRAY
                THEN 'malformed client launch arguments or snapshot'
            WHEN EXISTS (SELECT 1 FROM jsonb_array_elements(c.args_json::jsonb) AS arg(value)
                         WHERE jsonb_typeof(arg.value) <> 'string')
                THEN 'malformed client launch arguments or snapshot'
            WHEN s.client_launch_json::jsonb IS DISTINCT FROM (jsonb_build_array(c.command) || c.args_json::jsonb)
                THEN 'client command or arguments differ from the saved launch snapshot'
        END AS diagnosis
        FROM acp_sessions AS s
        LEFT JOIN acp_client_configs AS c ON c.config_id = s.client_config_id
    ) AS checked
    WHERE diagnosis IS NOT NULL
    ORDER BY acp_session_id
    LIMIT 1;

    IF FOUND THEN
        RAISE EXCEPTION 'ACP migration: session %: %', bad_session, reason;
    END IF;

    SELECT min(acp_session_id) INTO bad_session
    FROM acp_sessions
    GROUP BY client_config_id, client_external_session_id
    HAVING count(*) > 1
    ORDER BY min(acp_session_id)
    LIMIT 1;

    IF FOUND THEN
        RAISE EXCEPTION 'ACP migration: duplicate client/remote session key (includes session %)', bad_session;
    END IF;
END $$;

-- Drop the obsolete uniqueness constraint and environment index with their
-- columns, before replacing the old scoped hash with the stored remote ID.
ALTER TABLE acp_sessions
    DROP COLUMN environment_id,
    DROP COLUMN provider,
    DROP COLUMN client_launch_json;

UPDATE acp_sessions SET external_session_id = client_external_session_id;

ALTER TABLE acp_sessions
    DROP COLUMN client_external_session_id,
    ALTER COLUMN client_config_id SET NOT NULL,
    ADD CONSTRAINT acp_sessions_external_session_id_check CHECK (external_session_id !~ '^[[:space:]]*$'),
    ADD CONSTRAINT acp_sessions_client_config_id_fkey
        FOREIGN KEY (client_config_id) REFERENCES acp_client_configs(config_id) ON DELETE RESTRICT,
    ADD CONSTRAINT acp_sessions_client_config_id_external_session_id_key
        UNIQUE (client_config_id, external_session_id);

CREATE INDEX idx_acp_client_configs_env ON acp_client_configs(environment_id);
DROP TABLE acp_configs;
COMMIT;
