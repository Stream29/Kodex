-- Only move waits aimed at the currently open execution. Occurred rows, their
-- delivery evidence and prior completion epochs keep their original identity.
INSERT INTO dynamic_events (event_id)
SELECT DISTINCT format('agent:%s:completed', a.agent_id)
FROM agents a JOIN event_interests i
  ON i.event_id = format('agent:%s:completed:%s', a.agent_id, a.completion_epoch)
JOIN event_awaits w ON w.await_id = i.await_id
JOIN dynamic_events d ON d.event_id = i.event_id
WHERE a.parent_agent_id IS NOT NULL AND a.completion_status IS NULL
  AND w.result_json IS NULL AND d.occurred_at IS NULL
ON CONFLICT (event_id) DO NOTHING;

UPDATE event_interests i SET event_id = format('agent:%s:completed', a.agent_id)
FROM agents a, event_awaits w, dynamic_events d
WHERE i.event_id = format('agent:%s:completed:%s', a.agent_id, a.completion_epoch)
  AND w.await_id = i.await_id AND d.event_id = i.event_id
  AND a.parent_agent_id IS NOT NULL AND a.completion_status IS NULL
  AND w.result_json IS NULL AND d.occurred_at IS NULL;

-- An unoccurred old target outside the open generation cannot be mapped to a
-- new result without changing which execution the caller was waiting for.
DO $$
DECLARE
    problem record;
BEGIN
    SELECT i.await_id, i.event_id INTO problem
    FROM event_interests i
    JOIN event_awaits w ON w.await_id = i.await_id
    JOIN dynamic_events d ON d.event_id = i.event_id
    WHERE i.event_id ~ '^agent:[0-9]+:completed:[0-9]+$'
      AND w.result_json IS NULL AND d.occurred_at IS NULL
    ORDER BY i.await_id, i.event_id LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'Unresolved wait % targets unmappable v11 completion %', problem.await_id, problem.event_id;
    END IF;
END $$;
