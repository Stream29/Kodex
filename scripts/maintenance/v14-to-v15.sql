-- Stop old writers. Run as schema owner: psql -X -v target_schema=... -f scripts/maintenance/v14-to-v15.sql
-- No event publishing: rewrite original records in place, never reassign a commit index or source ID.
\set ON_ERROR_STOP on
BEGIN;
SET LOCAL search_path = pg_catalog, pg_temp;
SELECT set_config('search_path', format('%I, pg_catalog, pg_temp', :'target_schema'), true);
SELECT current_schema() = :'target_schema' AND current_schema() NOT IN ('pg_catalog','information_schema')
       AND current_schema() NOT LIKE 'pg\_%' AS valid_schema \gset
\if :valid_schema
\else
    DO $$ BEGIN RAISE EXCEPTION 'Invalid or inaccessible target schema'; END $$;
\endif
LOCK TABLE schema_version IN ACCESS EXCLUSIVE MODE;
SELECT version = 15 AS already_current FROM schema_version WHERE singleton \gset
\if :already_current
    COMMIT;
\else
DO $$ BEGIN
    IF (SELECT count(*) FROM schema_version) <> 1 OR NOT EXISTS (SELECT FROM schema_version WHERE singleton AND version=14) THEN
        RAISE EXCEPTION 'Expected schema version 14';
    END IF;
END $$;
LOCK TABLE agent_commits IN SHARE ROW EXCLUSIVE MODE;
-- PostgreSQL validates every string even when extracting just one JSON member. Escape the
-- Unicode introducer itself, including literal backslashes, so no stored string can collide
-- with a sentinel. json_each/json_object_agg retain the original JSON value tokens.
CREATE FUNCTION pg_temp.fields_of(body text) RETURNS json
LANGUAGE sql IMMUTABLE STRICT AS $$
    SELECT replace(body, $u$\u$u$, $u$\u005cu$u$)::json;
$$;
CREATE FUNCTION pg_temp.commit_fields(body text, removed text[], additions json) RETURNS text
LANGUAGE sql IMMUTABLE STRICT AS $$
    SELECT replace(json_object_agg(key, value)::text, $u$\u005cu$u$, $u$\u$u$) FROM (
        SELECT key, value FROM json_each(pg_temp.fields_of(body)) WHERE NOT key = ANY(removed)
        UNION ALL SELECT key, value FROM json_each(additions)
    ) fields;
$$;
CREATE TEMP TABLE migration_positions ON COMMIT DROP AS
SELECT g.agent_id, g.commit_index, h.state_id, h.state_type, h.pending_index,
       agent_history_frontier(g.agent_id, g.commit_index) AS position
FROM (SELECT DISTINCT agent_id, commit_index FROM agent_commits
      WHERE type IN ('agent_reopened','turn_aborted','error','compaction_replay','summary_compaction','switch_boundary')) g
CROSS JOIN LATERAL agent_history_position(g.agent_id, g.commit_index) h;
-- Only a checkpoint which actually decided the old position needs a successor.
-- A switch boundary, a later ordinary row or an explicit result already has its own meaning.
INSERT INTO agent_commits (agent_id, commit_index, ordinal, type, created_at, payload_json)
SELECT c.agent_id, c.commit_index, last_row.ordinal + 1,
       CASE WHEN decision.resume THEN 'resume' ELSE 'agent_completed' END, c.created_at,
       CASE WHEN decision.resume THEN '{"type":"resume"}' ELSE '{"type":"agent_completed","outcome":"success"}' END
FROM migration_positions m JOIN agent_commits c ON c.id=m.state_id AND c.commit_index=m.commit_index
CROSS JOIN LATERAL (SELECT max(ordinal) AS ordinal FROM agent_commits a
                    WHERE a.agent_id=c.agent_id AND a.commit_index=c.commit_index) last_row
CROSS JOIN LATERAL (SELECT coalesce((pg_temp.fields_of(c.payload_json)->>'resume')::boolean,true) AS resume) decision
WHERE c.type IN ('compaction_replay','summary_compaction')
ORDER BY c.agent_id,c.commit_index;
UPDATE agent_commits SET payload_json=pg_temp.commit_fields(payload_json,ARRAY['resume'],'{}')
WHERE type IN ('compaction_replay','summary_compaction','switch_boundary') AND pg_temp.fields_of(payload_json)->'resume' IS NOT NULL;
UPDATE agent_commits SET type='resume',payload_json=pg_temp.commit_fields(payload_json,ARRAY['type'],'{"type":"resume"}')
WHERE type='agent_reopened';
-- v14 encoded ordinary errors without the IndexCommit discriminator. Explicit false takes precedence over a stop ID.
UPDATE agent_commits SET payload_json=pg_temp.commit_fields(payload_json,ARRAY['type','cancelled'],
    CASE WHEN coalesce((pg_temp.fields_of(payload_json)->>'cancelled')::boolean,pg_temp.fields_of(payload_json)->>'stop_command_id' IS NOT NULL)
         THEN '{"type":"error","abort_reason":"cancelled"}'::json ELSE '{"type":"error"}'::json END)
WHERE type='error';
UPDATE agent_commits SET type='error',payload_json=pg_temp.commit_fields(payload_json,ARRAY['type','reason'],
    json_build_object('type','error','abort_reason',pg_temp.fields_of(payload_json)->'reason','model_visible',true))
WHERE type='turn_aborted';
\ir ../../agent-core/storage/postgres/src/main/resources/agent-history-frontier-v15.sql
DO $$
DECLARE mismatch record;
BEGIN
    SELECT m.agent_id, m.commit_index INTO mismatch
    FROM migration_positions m CROSS JOIN LATERAL agent_history_position(m.agent_id, m.commit_index) h
    WHERE agent_history_frontier(m.agent_id, m.commit_index) IS DISTINCT FROM m.position
       OR (m.state_type NOT IN ('compaction_replay','summary_compaction') AND h.state_id IS DISTINCT FROM m.state_id)
       OR (m.position IN ('tool_pending','await_pending') AND m.pending_index IS DISTINCT FROM h.pending_index)
    LIMIT 1;
    IF FOUND THEN RAISE EXCEPTION 'Projection drift for agent %, group %', mismatch.agent_id, mismatch.commit_index; END IF;
    IF EXISTS (SELECT FROM agent_commits WHERE type IN ('agent_reopened','turn_aborted') OR
              (type IN ('compaction_replay','summary_compaction','switch_boundary') AND pg_temp.fields_of(payload_json)->'resume' IS NOT NULL) OR
              (type='error' AND pg_temp.fields_of(payload_json)->>'model_visible'='true' AND pg_temp.fields_of(payload_json)->>'abort_reason' IS NULL)) THEN
        RAISE EXCEPTION 'Incomplete history conversion';
    END IF;
END $$;
DROP FUNCTION pg_temp.commit_fields(text,text[],json);
DROP FUNCTION pg_temp.fields_of(text);
UPDATE schema_version SET version=15 WHERE singleton;
COMMIT;
\endif
