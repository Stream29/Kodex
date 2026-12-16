-- V11 checkpoints did not record resume. A checkpoint immediately after a
-- completed/failed execution without an explicit handoff must not restart it.
-- Preserve runnable continuations and explicit choices; walk in history order
-- so consecutive checkpoint-only commits inherit the preceding decision.
DO $$
DECLARE checkpoint record;
BEGIN
    FOR checkpoint IN
        SELECT id, agent_id, commit_index
        FROM agent_commits
        WHERE type IN ('compaction_replay', 'summary_compaction')
          AND (payload_json::json -> 'resume') IS NULL
          AND (payload_json::json -> 'handoff') IS NULL
        ORDER BY agent_id, commit_index, ordinal
    LOOP
        IF agent_history_frontier(checkpoint.agent_id, checkpoint.commit_index - 1)
           IN ('assistant_final', 'error') THEN
            UPDATE agent_commits
            SET payload_json = (payload_json::jsonb || '{"resume":false}'::jsonb)::text
            WHERE id = checkpoint.id;
        END IF;
    END LOOP;
END $$;
