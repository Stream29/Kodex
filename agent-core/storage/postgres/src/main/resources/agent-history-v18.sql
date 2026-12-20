CREATE OR REPLACE FUNCTION agent_history_position(target INTEGER, through_index BIGINT)
RETURNS TABLE (
    state_id BIGINT, state_index BIGINT, state_at TIMESTAMPTZ,
    state_type TEXT, state_payload JSONB,
    pending_index BIGINT, pending_payload JSONB
) LANGUAGE sql STABLE PARALLEL SAFE SET search_path FROM CURRENT AS $$
    WITH state_types(t) AS (VALUES
        ('IndexEvent.Steer'), ('AssistantMessage.Commentary'), ('AssistantMessage.Final'),
        ('CompactionPoint'), ('Completed.Success'), ('Completed.Failure'), ('Resume'),
        ('Work.CompletedTool'), ('Work.Event'), ('Work.Reasoning'), ('Work.Unknown')
    )
    SELECT h.id, h.commit_index, h.created_at, h.commit_type,
        CASE WHEN h.commit_type IN ('Completed.Failure', 'Resume') THEN h.payload END,
        p.commit_index, p.payload
    FROM (VALUES (1)) anchor(x)
    LEFT JOIN LATERAL (
        SELECT c.id, c.commit_index, c.created_at, c.commit_type, c.payload
        FROM agent_commits c
        WHERE c.agent_id = target AND c.commit_type IN (SELECT t FROM state_types)
          AND NOT (
              c.commit_type = 'CompactionPoint'
              AND COALESCE(c.payload->>'type', '') IN (
                  'CompactionPoint.Repaired',
                  'CompactionPoint.Pruned',
                  'CompactionPoint.Handoff'
              )
          )
          AND c.commit_index = (
              SELECT x.commit_index FROM agent_commits x
              WHERE x.agent_id = target AND x.commit_index <= through_index
                AND x.commit_type IN (SELECT t FROM state_types)
                AND NOT (
                    x.commit_type = 'CompactionPoint'
                    AND COALESCE(x.payload->>'type', '') IN (
                        'CompactionPoint.Repaired',
                        'CompactionPoint.Pruned',
                        'CompactionPoint.Handoff'
                    )
                )
              ORDER BY x.commit_index DESC LIMIT 1
          )
        ORDER BY (c.commit_type IN ('Completed.Success', 'Completed.Failure', 'Resume')) DESC,
                 c.part_index DESC
        LIMIT 1
    ) h ON TRUE
    LEFT JOIN LATERAL (
        SELECT c.commit_index, c.payload FROM agent_commits c
        WHERE c.agent_id = target AND c.commit_type = 'Snapshot.PendingTools'
          AND c.commit_index <= through_index
        ORDER BY c.commit_index DESC, c.part_index DESC LIMIT 1
    ) p ON TRUE;
$$;

CREATE OR REPLACE FUNCTION agent_history_frontier(
    target INTEGER, through_index BIGINT DEFAULT 9223372036854775807
) RETURNS TEXT LANGUAGE sql STABLE PARALLEL SAFE SET search_path FROM CURRENT AS $$
    SELECT CASE
        WHEN COALESCE(jsonb_array_length(h.pending_payload->'items'), 0) > 0 THEN
            CASE WHEN EXISTS (
                SELECT 1 FROM jsonb_array_elements(h.pending_payload->'items') x
                WHERE COALESCE(x->>'type', '') NOT IN ('await_event', 'spawn_terminal_await')
            ) THEN 'tool_pending' ELSE 'await_pending' END
        WHEN h.state_type IS NULL THEN 'empty'
        WHEN h.state_type = 'Completed.Failure' THEN 'error'
        WHEN h.state_type IN ('Completed.Success', 'AssistantMessage.Final', 'CompactionPoint') THEN 'completed_success'
        WHEN h.state_type = 'Resume' THEN 'resuming'
        WHEN h.state_type IN ('IndexEvent.Steer', 'Work.Event') THEN 'user_message'
        WHEN h.state_type = 'Work.CompletedTool' THEN 'tool_completed'
        ELSE 'assistant_commentary'
    END
    FROM agent_history_position(target, through_index) h;
$$;

CREATE OR REPLACE FUNCTION is_public_agent_commit(k TEXT, j JSONB)
RETURNS BOOLEAN LANGUAGE sql IMMUTABLE PARALLEL SAFE SET search_path TO pg_catalog AS $$
    SELECT CASE
        WHEN k = 'Continuation' THEN j->>'type' IN ('Continuation.Invalid', 'Continuation.Responses', 'Continuation.Acp')
        WHEN k = 'Log.Other' THEN NOT starts_with(COALESCE(j->>'type', ''), 'Log.Other.GeminiModelSteps')
        ELSE TRUE
    END;
$$;

ALTER TABLE agent_commits ENABLE ROW LEVEL SECURITY;
CREATE POLICY agent_commits_access ON agent_commits USING (TRUE);
CREATE POLICY agent_commits_private_payload ON agent_commits AS RESTRICTIVE FOR SELECT USING (
    pg_catalog.has_table_privilege('agent_commits'::regclass, 'INSERT')
    OR is_public_agent_commit(commit_type, payload)
);

CREATE OR REPLACE VIEW session_catalog_view AS
SELECT a.agent_id AS root_agent_id, a.cwd_environment, a.cwd_path, a.provider_config,
       a.name, a.archived_at,
       lower(split_part(a.session_type, '.', 2)) AS session_lifecycle,
       (agent_history_frontier(a.agent_id) = 'error') AS frontier_is_error,
       a.created_at, a.updated_at, a.session_type
FROM agents a CROSS JOIN (SELECT 1) AS read_only
WHERE a.parent_agent_id IS NULL;

CREATE OR REPLACE VIEW agent_timeline_preview_view
WITH (security_invoker = true, security_barrier = true) AS
SELECT agent_id, commit_index, part_index, commit_type, created_at,
       octet_length(payload::text) AS payload_bytes,
       left(regexp_replace(payload::text, 'data:image/[^;"''[:space:]]+;base64,[A-Za-z0-9+/=]+',
                           '[data:image redacted]', 'gi'), 1200) AS preview
FROM agent_commits CROSS JOIN (SELECT 1) AS read_only
WHERE is_public_agent_commit(commit_type, payload);
