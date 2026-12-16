-- Included by v11-to-v12.sql after replacing views that referenced agents.
-- V11 permits at most one issued, unsettled turn per Agent. Keep that turn
-- pending: Redis expiry recovery (or the idle fallback) will settle it.
CREATE TEMP TABLE v12_turn_stops ON COMMIT DROP AS
WITH RECURSIVE tree AS (
    SELECT agent_id, agent_id AS root_id FROM agents WHERE parent_agent_id IS NULL
    UNION ALL
    SELECT a.agent_id, t.root_id FROM agents a JOIN tree t ON a.parent_agent_id = t.agent_id
)
SELECT a.agent_id, a.turn_clock, a.stopped_through, a.parent_agent_id, t.root_id,
       format('agent:%s:stopped:%s', a.agent_id, a.turn_clock) AS event_id
FROM agents a LEFT JOIN tree t USING (agent_id)
WHERE a.turn_clock > 0;

DO $$
DECLARE problem record;
BEGIN
    SELECT t.agent_id, t.turn_clock INTO problem FROM pg_temp.v12_turn_stops t
    LEFT JOIN dynamic_events d USING (event_id)
    WHERE t.root_id IS NULL
       OR (t.stopped_through < t.turn_clock AND d.occurred_at IS NOT NULL)
    ORDER BY t.agent_id LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'Agent %, turn %: v11 stop data contradicts ancestry or event ledger',
            problem.agent_id, problem.turn_clock;
    END IF;
END $$;

-- Restore GC'd occurrences from the old stop watermark. Their actual
-- timestamp is unknown; the same sentinel is used only for restored facts.
INSERT INTO dynamic_events (event_id, payload_json, occurred_at, deadline)
SELECT event_id, jsonb_build_object(
    'auth_scope', jsonb_strip_nulls(jsonb_build_object(
        'root_agent_id', root_id, 'agent_id', agent_id, 'parent_agent_id', parent_agent_id)),
    'body', jsonb_build_object('type', 'agent_stopped', 'agent_id', agent_id, 'turn_clock', turn_clock)
)::text, '1970-01-01 00:00:00+00', '1970-01-01 00:00:00+00'
FROM pg_temp.v12_turn_stops
WHERE stopped_through = turn_clock
ON CONFLICT (event_id) DO UPDATE
SET payload_json = EXCLUDED.payload_json,
    occurred_at = EXCLUDED.occurred_at,
    deadline = EXCLUDED.deadline
WHERE dynamic_events.occurred_at IS NULL;

DO $$
DECLARE problem record;
BEGIN
    SELECT t.agent_id, t.turn_clock INTO problem FROM pg_temp.v12_turn_stops t
    LEFT JOIN dynamic_events d USING (event_id)
    WHERE (t.stopped_through = t.turn_clock) IS DISTINCT FROM (d.occurred_at IS NOT NULL)
    ORDER BY t.agent_id LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'Agent %, turn %: stop settlement changed during migration', problem.agent_id, problem.turn_clock;
    END IF;
END $$;

DROP INDEX idx_agents_unclosed_turn;
ALTER TABLE agents DROP CONSTRAINT agents_turn_barrier_check,
    DROP COLUMN stopped_through,
    DROP COLUMN active_lease_id;
