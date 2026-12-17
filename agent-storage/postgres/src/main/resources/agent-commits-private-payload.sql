-- Keep the public relation and columns unchanged. Application writers (including a non-owner
-- role with INSERT) still see their private commits; the separate read-only login does not.
ALTER TABLE agent_commits ENABLE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS agent_commits_access ON agent_commits;
CREATE POLICY agent_commits_access ON agent_commits USING (true);
DROP POLICY IF EXISTS agent_commits_private_payload ON agent_commits;
CREATE POLICY agent_commits_private_payload ON agent_commits AS RESTRICTIVE FOR SELECT USING (
    pg_catalog.has_table_privilege('agent_commits'::regclass, 'INSERT')
    OR CASE WHEN type = 'continuation'
        THEN payload_json::json #>> '{cursor,type}' IN ('responses', 'acp')
        ELSE type <> 'gemini_model_steps'
    END
);

-- Explicitly filter even for owners querying the preview, and use the caller's table ACL/RLS.
-- The constant join retains the existing non-updatable view contract.
CREATE OR REPLACE VIEW agent_timeline_preview_view
WITH (security_invoker = true, security_barrier = true) AS
SELECT agent_id, commit_index, type, created_at,
       octet_length(payload_json) AS payload_bytes,
       left(regexp_replace(payload_json, 'data:image/[^;"''[:space:]]+;base64,[A-Za-z0-9+/=]+',
                           '[data:image redacted]', 'gi'), 1200) AS preview
FROM agent_commits CROSS JOIN (SELECT 1) AS read_only
WHERE CASE WHEN type = 'continuation'
    THEN payload_json::json #>> '{cursor,type}' IN ('responses', 'acp')
    ELSE type <> 'gemini_model_steps'
END;
