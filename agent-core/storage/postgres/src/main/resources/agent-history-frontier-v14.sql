-- SQL counterpart of executionPositionInGroup and effectivePendingInGroup.
CREATE OR REPLACE FUNCTION agent_history_position(target integer, through_index integer)
RETURNS TABLE (
    state_id bigint, state_index integer, state_at timestamptz, state_type text,
    state_payload text, pending_index integer, pending_payload text
) LANGUAGE sql STABLE PARALLEL SAFE SET search_path FROM CURRENT AS $body$
    WITH execution_types(type) AS (VALUES
        ('error'), ('turn_aborted'), ('agent_completed'), ('agent_reopened'), ('resume'), ('assistant_message_final'),
        ('compaction_replay'), ('summary_compaction'), ('user_message'), ('agent_message'), ('event_ask_user'),
        ('event_schedule'), ('event_terminal_exited'), ('event_subagent_completed'), ('event_subagent_ask'),
        ('assistant_message_commentary'), ('developer_message'), ('reasoning'), ('plan_update'), ('acp_plan_update'),
        ('tool_spawn_terminal'), ('tool_await_event'), ('tool_patch'), ('tool_read_media'), ('fallback_json_tool'),
        ('acp_tool_call'), ('tool_invalid_call'), ('tool_server_search'), ('tool_hosted_web_search'),
        ('tool_hosted_image_generation')
    ), seals(type) AS (VALUES ('error'), ('turn_aborted'), ('agent_completed'))
    SELECT h.id, h.commit_index, h.created_at, h.type,
        CASE WHEN h.type IN ('error', 'turn_aborted', 'agent_completed', 'compaction_replay', 'summary_compaction')
             THEN h.payload_json END,
        CASE WHEN p.type = 'unstable_snapshot' THEN p.commit_index END,
        CASE WHEN p.type = 'unstable_snapshot' THEN p.payload_json END
    FROM (VALUES (1)) anchor(id)
    LEFT JOIN LATERAL (
        SELECT c.id, c.type, c.commit_index, c.created_at, c.payload_json
        FROM agent_commits c WHERE c.agent_id = target AND c.type IN (SELECT type FROM execution_types)
          AND c.commit_index = (
              SELECT x.commit_index FROM agent_commits x
              WHERE x.agent_id = target AND x.commit_index <= through_index AND x.type IN (SELECT type FROM execution_types)
              ORDER BY x.commit_index DESC LIMIT 1
          )
        ORDER BY (c.type = 'resume' OR c.type IN (SELECT type FROM seals)) DESC, c.ordinal DESC LIMIT 1
    ) h ON TRUE
    LEFT JOIN LATERAL (
        SELECT c.type, c.commit_index, c.payload_json
        FROM agent_commits c WHERE c.agent_id = target
          AND (c.type = 'unstable_snapshot' OR c.type IN (SELECT type FROM seals))
          AND c.commit_index = (
              SELECT x.commit_index FROM agent_commits x WHERE x.agent_id = target AND x.commit_index <= through_index
                AND (x.type = 'unstable_snapshot' OR x.type IN (SELECT type FROM seals))
              ORDER BY x.commit_index DESC LIMIT 1
          )
        ORDER BY (c.type <> 'unstable_snapshot') DESC, c.ordinal DESC LIMIT 1
    ) p ON TRUE;
$body$;

CREATE OR REPLACE FUNCTION agent_history_frontier(target integer, through_index integer DEFAULT 2147483647)
RETURNS text LANGUAGE sql STABLE PARALLEL SAFE SET search_path FROM CURRENT AS $body$
    SELECT CASE
        WHEN jsonb_array_length(p.events) > 0 THEN CASE WHEN EXISTS (
            SELECT 1 FROM jsonb_array_elements(p.events) event
            WHERE event->>'type' NOT IN ('await_event', 'spawn_terminal_await')
        ) THEN 'tool_pending' ELSE 'await_pending' END
        WHEN h.state_type IN ('error', 'turn_aborted') THEN 'error'
        WHEN h.state_type = 'agent_completed' THEN CASE WHEN
            replace(replace(h.state_payload, $$\\$$, $$\u005c$$), $$\u0000$$, $$\ufffd$$)::jsonb->>'outcome' = 'failure'
            THEN 'error' ELSE 'assistant_final' END
        WHEN h.state_type = 'assistant_message_final' THEN 'assistant_final'
        WHEN h.state_type IN ('agent_reopened', 'resume') THEN 'resuming'
        WHEN h.state_type IN ('compaction_replay', 'summary_compaction') THEN CASE WHEN
            replace(replace(h.state_payload, $$\\$$, $$\u005c$$), $$\u0000$$, $$\ufffd$$)::jsonb->>'resume' = 'false'
            THEN 'assistant_final' ELSE 'resuming' END
        WHEN h.state_type IN ('user_message', 'agent_message', 'event_ask_user', 'event_schedule',
                        'event_terminal_exited', 'event_subagent_completed', 'event_subagent_ask') THEN 'user_message'
        WHEN h.state_type IN ('assistant_message_commentary', 'developer_message', 'reasoning') THEN 'assistant_commentary'
        WHEN h.state_type IS NOT NULL THEN 'tool_completed'
        ELSE 'empty'
    END
    FROM agent_history_position(target, through_index) h
    CROSS JOIN LATERAL (
        SELECT replace(replace(h.pending_payload, $$\\$$, $$\u005c$$), $$\u0000$$, $$\ufffd$$)::jsonb AS events
    ) p;
$body$;
