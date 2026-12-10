-- With all v6 writers stopped:
--   psql -v target_schema=... -f continuation-and-timeline-preview.sql
\set ON_ERROR_STOP on

BEGIN;
SET LOCAL search_path TO :"target_schema", pg_catalog;
LOCK TABLE agents, agent_commits, schema_version IN ACCESS EXCLUSIVE MODE;

DO $$
DECLARE
    source_version INTEGER;
BEGIN
    SELECT version INTO STRICT source_version FROM schema_version WHERE singleton;
    IF source_version <> 6 THEN
        RAISE EXCEPTION 'Expected PostgreSQL schema_version = 6, found %', source_version;
    END IF;
END $$;

ALTER TABLE agent_commits
    DROP CONSTRAINT agent_commits_type_check,
    ADD CONSTRAINT agent_commits_type_check CHECK (type IN (
        'user_message', 'assistant_message_commentary', 'assistant_message_final', 'developer_message',
        'agent_message', 'event_ask_user', 'event_schedule', 'event_terminal_exited',
        'event_subagent_created', 'event_subagent_completed', 'tool_command_execution', 'tool_await_event',
        'tool_patch', 'tool_read_media', 'tool_set_cwd', 'fallback_json_tool', 'acp_tool_call',
        'tool_invalid_call', 'tool_server_search', 'tool_hosted_web_search', 'tool_hosted_image_generation',
        'reasoning', 'plan_update', 'acp_plan_update', 'compaction_replay', 'summary_compaction',
        'turn_aborted', 'llm_request_meta_usage', 'llm_request_meta_initialization',
        'llm_request_meta_compaction', 'llm_request_meta_response', 'settings_snapshot',
        'unstable_snapshot', 'ask_user_snapshot', 'continuation', 'continuation_invalid'
    ));

-- Use only the latest surviving settings for each agent. A checkpoint or model output
-- at the same group index is valid; only a strictly later group supersedes the snapshot.
WITH latest_settings AS (
    SELECT a.agent_id, a.cache_nonce, s.commit_index, s.payload_json::jsonb AS settings
    FROM agents a
    CROSS JOIN LATERAL (
        SELECT commit_index, payload_json
        FROM agent_commits
        WHERE agent_id = a.agent_id AND type = 'settings_snapshot'
        ORDER BY commit_index DESC
        LIMIT 1
    ) s
    WHERE NOT EXISTS (
        SELECT 1 FROM agent_commits c
        WHERE c.agent_id = a.agent_id AND c.commit_index > s.commit_index
          AND c.type IN (
              'compaction_replay', 'summary_compaction',
              -- AgentCommitType.ContinuationInvalidatingTypes
              'assistant_message_commentary', 'assistant_message_final', 'turn_aborted', 'reasoning',
              'acp_tool_call', 'acp_plan_update', 'tool_hosted_web_search', 'tool_hosted_image_generation'
          )
    )
), cursors AS (
    SELECT agent_id, cache_nonce,
           CASE settings #>> '{runner,type}'
               WHEN 'responses' THEN CASE WHEN settings #>> '{runner,turnState}' IS NOT NULL
                                            OR settings #>> '{runner,previousResponseId}' IS NOT NULL
                   THEN jsonb_strip_nulls(jsonb_build_object(
                       'type', 'responses',
                       'providerId', settings #> '{runner,providerConfig,providerId}',
                       'model', settings #> '{runner,providerConfig,model}',
                       'cwd', settings->'cwd',
                       'turnState', settings #> '{runner,turnState}',
                       'previousResponseId', settings #> '{runner,previousResponseId}'
                   )) END
               WHEN 'acp' THEN CASE WHEN settings #>> '{runner,externalSessionId}' ~ '[^[:space:]]'
                   THEN jsonb_build_object(
                       'type', 'acp',
                       'clientConfigId', settings #> '{runner,providerConfig,clientConfigId}',
                       'cwd', settings->'cwd',
                       'externalSessionId', settings #> '{runner,externalSessionId}'
                   ) END
           END AS cursor
    FROM latest_settings
)
INSERT INTO agent_commits (agent_id, commit_index, type, created_at, payload_json)
SELECT a.agent_id,
       (SELECT max(c.commit_index) + 1 FROM agent_commits c WHERE c.agent_id = a.agent_id),
       'continuation', now(),
       jsonb_build_object('type', 'continuation', 'revertClock', a.cache_nonce, 'cursor', a.cursor)::text
FROM cursors a
WHERE a.cursor IS NOT NULL;

-- Match the bootstrap DDL. The constant join makes the view read-only and allows index pushdown.
CREATE VIEW agent_timeline_preview_view AS
SELECT agent_id, commit_index, type, created_at,
       octet_length(payload_json) AS payload_bytes,
       left(regexp_replace(payload_json, 'data:image/[^;"''[:space:]]+;base64,[A-Za-z0-9+/=]+',
                           '[data:image redacted]', 'gi'), 1200) AS preview
FROM agent_commits CROSS JOIN (SELECT 1) AS read_only;

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'kodex_sql_ro') THEN
        GRANT SELECT ON TABLE agent_timeline_preview_view TO kodex_sql_ro;
    END IF;
END $$;

UPDATE schema_version SET version = 7 WHERE singleton;
COMMIT;
