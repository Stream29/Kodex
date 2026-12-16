-- PostgreSQL 17, as schema owner, after stopping v11 writers.
-- psql -X -v target_schema=kodex -f scripts/maintenance/v11-to-v12.sql
\set ON_ERROR_STOP on

BEGIN;
SET LOCAL search_path = pg_catalog, pg_temp;
SELECT set_config('search_path', format('%I, pg_temp', :'target_schema'), true),
       set_config('kodex_v12.target_schema', :'target_schema', true);

DO $$
BEGIN
    IF current_schema() IS DISTINCT FROM current_setting('kodex_v12.target_schema')
       OR current_schema() LIKE 'pg\_%' OR current_schema() = 'information_schema' THEN
        RAISE EXCEPTION 'Invalid or inaccessible target schema';
    END IF;
    LOCK TABLE schema_version IN ACCESS EXCLUSIVE MODE;
    IF (SELECT version FROM schema_version WHERE singleton) IS DISTINCT FROM 11 THEN
        RAISE EXCEPTION 'Expected PostgreSQL schema_version = 11';
    END IF;
END $$;

LOCK TABLE agents, agent_commits, dynamic_events, event_awaits IN ACCESS EXCLUSIVE MODE;
SET CONSTRAINTS ALL IMMEDIATE;

CREATE TEMP TABLE observed_ask_high_water ON COMMIT DROP AS
SELECT agent_id, max(local_id) AS upper_bound
FROM (
    SELECT c.agent_id, (entry->>'ask_id')::bigint AS local_id
    FROM agent_commits c CROSS JOIN LATERAL jsonb_array_elements(
        CASE WHEN c.type = 'ask_user_snapshot' THEN c.payload_json::jsonb ELSE '[]'::jsonb END
    ) entry
    WHERE c.type = 'ask_user_snapshot'
    UNION ALL
    SELECT (e.ids)[1]::integer, (e.ids)[2]::bigint
    FROM dynamic_events d
    CROSS JOIN LATERAL regexp_match(d.event_id, '^agent:([0-9]+):ask:[0-9]+:([0-9]+):resolved$') AS e(ids)
) observed
GROUP BY agent_id;

ALTER TABLE event_awaits ALTER COLUMN ask_id TYPE bigint;
ALTER TABLE agents ADD COLUMN ask_clock bigint NOT NULL DEFAULT 0
    CONSTRAINT agents_ask_clock_check CHECK (ask_clock >= 0),
    ADD COLUMN terminal_session_clock bigint NOT NULL DEFAULT 0
    CONSTRAINT agents_terminal_session_clock_check CHECK (terminal_session_clock >= 0);
UPDATE agents a SET ask_clock = bounds.upper_bound
FROM pg_temp.observed_ask_high_water bounds
WHERE a.agent_id = bounds.agent_id AND bounds.upper_bound > 0;
-- Rewind can remove the only records of issued numbers. V11 used signed Int,
-- so reserving the entire old range prevents a collision even after event GC.
UPDATE agents SET ask_clock = greatest(ask_clock, 2147483647::bigint) WHERE cache_nonce > 1;
ALTER TABLE agents RENAME COLUMN cache_nonce TO revert_clock;
ALTER TABLE agents RENAME CONSTRAINT agents_cache_nonce_check TO agents_revert_clock_check;
ALTER TABLE agents DROP COLUMN has_pending_ask;
DO $$
DECLARE
    problem integer;
BEGIN
    SELECT a.agent_id INTO problem FROM agents a
    WHERE a.last_error_turn_clock IS NOT NULL
      AND NOT EXISTS (SELECT 1 FROM agent_commits c WHERE c.agent_id = a.agent_id AND c.type = 'error')
    ORDER BY a.agent_id LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'Agent % has a settled error turn without an error commit', problem;
    END IF;
END $$;
UPDATE agent_commits c
SET payload_json = (c.payload_json::jsonb || jsonb_build_object(
    'turn_clock', a.last_error_turn_clock, 'revert_clock', a.revert_clock
))::text
FROM agents a
WHERE a.last_error_turn_clock IS NOT NULL AND c.id = (
    SELECT e.id FROM agent_commits e WHERE e.agent_id = a.agent_id AND e.type = 'error'
    ORDER BY e.commit_index DESC, e.ordinal DESC LIMIT 1
);
ALTER TABLE agents DROP COLUMN last_error_turn_clock;
-- V11's explicit result is authoritative even when the last provider result
-- disagrees. Do not publish wakeups while copying existing history.
INSERT INTO agent_commits (agent_id, commit_index, ordinal, type, created_at, payload_json)
SELECT a.agent_id, coalesce(tail.commit_index, -1) + 1, 0, 'agent_completed',
       coalesce(ev.occurred_at, tail.created_at, '1970-01-01 00:00:00+00'::timestamptz),
       jsonb_strip_nulls(jsonb_build_object(
           'type', 'agent_completed', 'outcome', a.completion_status,
           'reason', ev.payload_json::jsonb #>> '{body,reason}'
       ))::text
FROM agents a
LEFT JOIN dynamic_events ev ON ev.event_id = format('agent:%s:completed:%s', a.agent_id, a.completion_epoch)
LEFT JOIN LATERAL (
    SELECT c.commit_index, c.created_at FROM agent_commits c WHERE c.agent_id = a.agent_id
    ORDER BY c.commit_index DESC, c.ordinal DESC LIMIT 1
) tail ON TRUE
WHERE a.completion_status IS NOT NULL
ORDER BY a.agent_id;

DO $$
DECLARE
    problem integer;
BEGIN
    SELECT a.agent_id INTO problem
    FROM agents a
    LEFT JOIN LATERAL (
        SELECT c.payload_json::jsonb->>'outcome' AS outcome
        FROM agent_commits c
        WHERE c.agent_id = a.agent_id AND c.type = 'agent_completed'
        ORDER BY c.commit_index DESC, c.ordinal DESC LIMIT 1
    ) result ON TRUE
    WHERE a.completion_status IS NOT NULL AND result.outcome IS DISTINCT FROM a.completion_status
    ORDER BY a.agent_id LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'Agent %: migrated completion outcome differs from v11 completion_status', problem;
    END IF;
END $$;
\ir v12-completion-waits.sql
\ir ../../agent-storage/postgres/src/main/resources/agent-history-frontier.sql
\ir v12-compaction-resume.sql
\ir v12-session-directory.sql
\ir v12-turn-stops.sql
\ir v12-completion-history.sql
\ir v12-legacy-terminals.sql
ALTER TABLE agents DROP COLUMN frontier_kind;
UPDATE schema_version SET version = 12 WHERE singleton;
COMMIT;
