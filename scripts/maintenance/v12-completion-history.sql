-- Preserve the explicit v11 outcome when it isn't already represented by
-- the effective result. Never emit events for historical backfill.
INSERT INTO agent_commits (agent_id, commit_index, ordinal, type, created_at, payload_json)
SELECT a.agent_id, coalesce(tail.commit_index, -1) + 1, 0, 'agent_completed',
       coalesce(ev.occurred_at, tail.created_at, a.updated_at, a.created_at, '1970-01-01 00:00:00+00'::timestamptz),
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
LEFT JOIN LATERAL (
    SELECT c.type, c.payload_json::jsonb AS payload
    FROM agent_commits c WHERE c.agent_id = a.agent_id
      AND c.type IN ('agent_completed', 'error', 'turn_aborted', 'assistant_message_final',
                     'summary_compaction', 'compaction_replay')
    ORDER BY c.commit_index DESC, c.ordinal DESC LIMIT 1
) result ON TRUE
WHERE a.completion_status IS NOT NULL
  AND (a.completion_status IS DISTINCT FROM CASE agent_history_frontier(a.agent_id)
         WHEN 'assistant_final' THEN 'success'
         WHEN 'error' THEN 'failure'
       END
       OR (ev.payload_json::jsonb #>> '{body,reason}' IS NOT NULL AND
           ev.payload_json::jsonb #>> '{body,reason}' IS DISTINCT FROM CASE result.type
               WHEN 'agent_completed' THEN result.payload->>'reason'
               WHEN 'error' THEN result.payload->>'message'
               WHEN 'turn_aborted' THEN coalesce(result.payload->>'message', result.payload->>'raw_stop_reason')
           END))
ORDER BY a.agent_id;

-- An open v11 generation after a reopen was not completed, even if v11 kept
-- a terminal provider result at its head. Preserve that boundary without delivery.
INSERT INTO agent_commits (agent_id, commit_index, ordinal, type, created_at, payload_json)
SELECT a.agent_id, coalesce(tail.commit_index, -1) + 1, 0, 'agent_reopened',
       coalesce(tail.created_at, a.updated_at, a.created_at, '1970-01-01 00:00:00+00'::timestamptz),
       '{"type":"agent_reopened"}'
FROM agents a
LEFT JOIN LATERAL (
    SELECT c.commit_index, c.created_at
    FROM agent_commits c WHERE c.agent_id = a.agent_id
    ORDER BY c.commit_index DESC, c.ordinal DESC LIMIT 1
) tail ON TRUE
WHERE a.parent_agent_id IS NOT NULL AND a.completion_status IS NULL
  AND a.completion_epoch > 0
  AND agent_history_frontier(a.agent_id) IN ('assistant_final', 'error')
ORDER BY a.agent_id;

DO $$
DECLARE
    problem integer;
BEGIN
    SELECT a.agent_id INTO problem
    FROM agents a
    WHERE (a.completion_status IS NOT NULL AND a.completion_status IS DISTINCT FROM
           CASE agent_history_frontier(a.agent_id)
             WHEN 'assistant_final' THEN 'success'
             WHEN 'error' THEN 'failure'
           END)
       OR (a.completion_status IS NULL AND a.completion_epoch > 0
           AND agent_history_frontier(a.agent_id) IN ('assistant_final', 'error'))
    ORDER BY a.agent_id LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'Agent %: v12 history does not preserve the v11 completion/reopen fact', problem;
    END IF;
END $$;

ALTER TABLE agents DROP COLUMN completion_status, DROP COLUMN completion_epoch;
