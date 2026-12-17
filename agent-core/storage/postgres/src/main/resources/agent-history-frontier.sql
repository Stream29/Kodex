CREATE OR REPLACE FUNCTION agent_history_frontier(target integer, through_index integer DEFAULT 2147483647)
RETURNS text LANGUAGE sql STABLE PARALLEL SAFE SET search_path FROM CURRENT AS $body$
    SELECT CASE
        WHEN p.events <> '[]'::jsonb AND
             (h.type NOT IN ('error', 'turn_aborted', 'agent_completed') OR h.type IS NULL OR p.commit_index > h.commit_index)
        THEN CASE WHEN EXISTS (
            SELECT 1 FROM jsonb_array_elements(p.events) event
            WHERE event->>'type' NOT IN ('await_event', 'spawn_terminal_await')
        ) THEN 'tool_pending' ELSE 'await_pending' END
        WHEN h.type IN ('error', 'turn_aborted') THEN 'error'
        WHEN h.type = 'agent_completed' THEN CASE WHEN h.payload_json::jsonb->>'outcome' = 'failure'
            THEN 'error' ELSE 'assistant_final' END
        WHEN h.type = 'assistant_message_final' THEN 'assistant_final'
        WHEN h.type IN ('agent_reopened', 'resume') THEN 'resuming'
        WHEN h.type IN ('compaction_replay', 'summary_compaction') THEN
            CASE WHEN h.payload_json::jsonb->>'resume' = 'false' THEN 'assistant_final' ELSE 'resuming' END
        WHEN h.type IN ('user_message', 'agent_message', 'event_ask_user', 'event_schedule',
                        'event_terminal_exited', 'event_subagent_completed', 'event_subagent_ask') THEN 'user_message'
        WHEN h.type IN ('assistant_message_commentary', 'developer_message', 'reasoning') THEN 'assistant_commentary'
        WHEN h.type IS NOT NULL THEN 'tool_completed'
        ELSE 'empty'
    END
    FROM (VALUES (1)) anchor(id)
    LEFT JOIN LATERAL (
        SELECT c.type, c.commit_index, c.payload_json
        FROM agent_commits c WHERE c.agent_id = target AND c.commit_index <= through_index
        AND c.type IN ('error', 'turn_aborted', 'agent_completed', 'agent_reopened', 'resume', 'assistant_message_final', 'compaction_replay',
                       'summary_compaction', 'user_message', 'agent_message', 'event_ask_user',
                       'event_schedule', 'event_terminal_exited', 'event_subagent_completed', 'event_subagent_ask',
                       'assistant_message_commentary', 'developer_message', 'reasoning', 'plan_update',
                       'acp_plan_update', 'tool_spawn_terminal', 'tool_await_event', 'tool_patch',
                       'tool_read_media', 'fallback_json_tool', 'acp_tool_call', 'tool_invalid_call',
                       'tool_server_search', 'tool_hosted_web_search', 'tool_hosted_image_generation')
        ORDER BY c.commit_index DESC, c.ordinal DESC LIMIT 1
    ) h ON TRUE
    LEFT JOIN LATERAL (
        SELECT c.payload_json::jsonb AS events, c.commit_index
        FROM agent_commits c WHERE c.agent_id = target AND c.commit_index <= through_index
          AND c.type = 'unstable_snapshot'
        ORDER BY c.commit_index DESC, c.ordinal DESC LIMIT 1
    ) p ON TRUE;
$body$;
