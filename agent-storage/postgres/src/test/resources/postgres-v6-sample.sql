INSERT INTO agents (agent_id, root_agent_id, parent_agent_id, cache_nonce, cwd_environment, cwd_path, provider_config)
VALUES
    (12, 12, NULL, 1, 'env', '/responses', '{"type":"responses","providerId":"provider","model":"model"}'),
    (13, 12, 12, 1, 'env', '/acp', '{"type":"acp","clientConfigId":"client"}'),
    (14, 14, NULL, 2, 'env', '/responses', '{"type":"responses","providerId":"provider","model":"model"}'),
    (15, 15, NULL, 1, 'env', '/responses', '{"type":"responses","providerId":"provider","model":"model"}'),
    (16, 16, NULL, 1, 'env', '/responses', '{"type":"responses","providerId":"provider","model":"model"}'),
    (17, 17, NULL, 1, 'env', '/acp', '{"type":"acp","clientConfigId":"client"}'),
    (18, 18, NULL, 1, 'env', '/responses', '{"type":"responses","providerId":"provider","model":"model"}');

INSERT INTO sessions (root_agent_id, cwd_environment, cwd_path, name)
SELECT agent_id, cwd_environment, cwd_path, 'Session ' || agent_id FROM agents WHERE parent_agent_id IS NULL;
INSERT INTO acp_client_configs (config_id, name, environment_id, command, updated_at)
VALUES ('client', 'ACP client', 'env', 'acp', now());
INSERT INTO schedules (root_agent_id, description, created_at) VALUES (12, 'Mixed history schedule', now());
INSERT INTO agent_control_settlements VALUES (12, 'settled', 'hash', '{}', now());

-- A historical armed snapshot remains valid to decode; index 3 cleared it via v6.
INSERT INTO agent_commits (agent_id, commit_index, type, created_at, payload_json) VALUES
    (12, 2, 'unstable_snapshot', now(), '[
        {"type":"set_cwd","call_id":"pending-cwd","item_id":"item-pending","raw_cwd":"env:/repo/quoted \"dir\""},
        {"type":"await_event","call_id":"old-await","arguments":{"name":"Old await","events":[{"type":"timeout","duration_ms":1000}]},"timeout_at":"2026-12-10T00:00:00Z","armed_for_agent_id":12},
        {"type":"set_cwd","call_id":"pending-cwd-relative","raw_cwd":"../relative"}
    ]'),
    (12, 1, 'tool_set_cwd', now(), '{"type":"set_cwd_tool_event","call_id":"completed-cwd","item_id":"item-completed","target":{"environment_id":"env","path":"/new"},"result":{"type":"success","previous":{"environment_id":"env","path":"/old"},"updated":{"environment_id":"env","path":"/new"}},"legacy":false}'),
    (12, 2, 'tool_set_cwd', now(), '{"type":"set_cwd_tool_event","call_id":"failed-cwd","result":{"type":"failure","failure":"NotDirectory","message":"Not a directory"},"legacy":true}'),
    (12, 3, 'tool_set_cwd', now(), '{"call_id":"raw-cwd","arguments":{"cwd":"env:/somewhere","nested":{"keep_null":null}},"result":{"error":"missing"},"success":false}'),
    (12, 3, 'unstable_snapshot', now(), '[]'),
    (12, 4, 'ask_user_snapshot', now(), '[{"ask_id":7,"questions":{"questions":[{"id":"q","header":"Question","question":"Continue?"}]},"created_at":"2026-12-10T00:00:00Z"}]'),
    (12, 4, 'summary_compaction', now(), '{"type":"summary_compaction","summary":"same-group checkpoint"}'),
    (15, 2, 'turn_aborted', now(), '{"type":"turn_aborted","reason":"cancelled"}'),
    (16, 2, 'summary_compaction', now(), '{"type":"summary_compaction","summary":"later checkpoint"}');

INSERT INTO agent_commits (agent_id, commit_index, type, created_at, payload_json)
SELECT a.agent_id, s.idx, 'settings_snapshot', now(), jsonb_build_object(
    'cwd', jsonb_build_object('environmentId', a.cwd_environment, 'path', a.cwd_path),
    'runner', jsonb_build_object('type', a.provider_config->>'type', 'providerConfig', a.provider_config - 'type') || s.cursors::jsonb
)::text
FROM (VALUES
    (12, 0, '{"previousResponseId":"older"}'),
    (12, 4, '{"previousResponseId":"response","turnState":"turn"}'),
    (13, 0, '{"externalSessionId":"external"}'),
    (14, 0, '{"previousResponseId":"from-before-revert"}'),
    (15, 0, '{"previousResponseId":"superseded-by-model-output"}'),
    (16, 0, '{"previousResponseId":"superseded-by-checkpoint"}'),
    (17, 0, '{"externalSessionId":"older"}'),
    (17, 1, '{"externalSessionId":"  "}'),
    (18, 0, '{"previousResponseId":"response-only","turnState":" "}')
) AS s(agent_id, idx, cursors)
JOIN agents a USING (agent_id);
