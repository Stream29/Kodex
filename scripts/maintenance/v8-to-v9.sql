-- Run with psql -X -v target_schema=... -v read_only_role=... -f v8-to-v9.sql.
-- Stop v8 writers first.
\set ON_ERROR_STOP on
\if :{?read_only_role}
\else
    \set read_only_role kodex_sql_ro
\endif

BEGIN;
-- pg_catalog is searched implicitly ahead of application objects; keep pg_temp last.
SET LOCAL search_path TO :"target_schema", pg_temp;
LOCK TABLE
    :"target_schema".schema_version,
    :"target_schema".agents,
    :"target_schema".sessions,
    :"target_schema".agent_commits,
    :"target_schema".schedules,
    :"target_schema".pg_wakeup_outbox
IN ACCESS EXCLUSIVE MODE;

DO $$
DECLARE
    source_version INTEGER;
BEGIN
    SELECT version INTO source_version FROM schema_version WHERE singleton;
    IF source_version IS DISTINCT FROM 8 THEN
        RAISE EXCEPTION 'Expected PostgreSQL schema_version = 8, found %', source_version;
    END IF;
END $$;

-- Add v9 execution frontier projection columns on agents and orthogonal archive timestamp on sessions.
ALTER TABLE :"target_schema".agents
    ADD COLUMN frontier_kind TEXT NOT NULL DEFAULT 'empty'
        CONSTRAINT agents_frontier_kind_check CHECK (frontier_kind IN (
            'empty', 'user_message', 'assistant_commentary', 'assistant_final',
            'tool_pending', 'await_pending', 'tool_completed', 'compacted', 'error'
        )),
    ADD COLUMN last_error_turn_clock BIGINT,
    ADD COLUMN has_pending_ask BOOLEAN NOT NULL DEFAULT FALSE,
    ADD CONSTRAINT agents_last_error_turn_clock_check CHECK (
        last_error_turn_clock IS NULL OR (frontier_kind = 'error' AND last_error_turn_clock <= turn_clock)
    );

ALTER TABLE :"target_schema".sessions
    ADD COLUMN archived_at TIMESTAMPTZ;

-- Losslessly escape JSON \u0000 sequences before PostgreSQL json field extraction (which rejects
-- \u0000 when converting any object field or sibling token to text).
CREATE OR REPLACE FUNCTION pg_temp.kodex_v8_escape_nul(input text) RETURNS text
LANGUAGE sql IMMUTABLE STRICT AS $fn$
    SELECT CASE
        WHEN strpos(input, '\u0000') = 0 THEN input
        ELSE replace(
            replace(
                replace(
                    replace(
                        replace(input, '__KODEX_V8_BS__', '__KODEX_V8_BS_LIT__'),
                        '__KODEX_V8_NUL__', '__KODEX_V8_NUL_LIT__'
                    ),
                    '\\', '__KODEX_V8_BS__'
                ),
                '\u0000', '__KODEX_V8_NUL__'
            ),
            '__KODEX_V8_BS__', '\\'
        )
    END;
$fn$;

-- Exact SQL mirror of ExecutionFrontier.determineExecutionFrontierKind (Invariants 4 & 9).
CREATE OR REPLACE FUNCTION pg_temp.kodex_v9_frontier_kind(
    state_index integer,
    state_type text,
    pending_index integer,
    pending_json text
) RETURNS text
LANGUAGE plpgsql IMMUTABLE AS $fn$
DECLARE
    arr json;
    pending_count integer := 0;
    all_await boolean := FALSE;
BEGIN
    IF pending_json IS NOT NULL THEN
        arr := pg_temp.kodex_v8_escape_nul(pending_json)::json;
        IF json_typeof(arr) = 'array' THEN
            pending_count := json_array_length(arr);
            IF pending_count > 0 THEN
                all_await := NOT EXISTS (
                    SELECT 1
                    FROM json_array_elements(arr) AS item(elem)
                    WHERE (elem->>'type') IS DISTINCT FROM 'await_event'
                      AND (elem->>'type') IS DISTINCT FROM 'spawn_terminal_await'
                );
            END IF;
        END IF;
    END IF;

    IF pending_count > 0 AND (state_type IS DISTINCT FROM 'error' OR pending_index > state_index) THEN
        RETURN CASE WHEN all_await THEN 'await_pending' ELSE 'tool_pending' END;
    END IF;

    RETURN CASE
        WHEN state_type IS NULL THEN 'empty'
        WHEN state_type = 'error' THEN 'error'
        WHEN state_type IN (
            'user_message', 'agent_message', 'event_ask_user', 'event_schedule',
            'event_terminal_exited', 'event_subagent_completed'
        ) THEN 'user_message'
        WHEN state_type IN ('assistant_message_final', 'turn_aborted') THEN 'assistant_final'
        WHEN state_type IN ('compaction_replay', 'summary_compaction') THEN 'compacted'
        WHEN state_type IN (
            'plan_update', 'acp_plan_update', 'tool_spawn_terminal', 'tool_await_event',
            'tool_patch', 'tool_read_media', 'fallback_json_tool', 'acp_tool_call',
            'tool_invalid_call', 'tool_server_search', 'tool_hosted_web_search',
            'tool_hosted_image_generation'
        ) THEN 'tool_completed'
        WHEN state_type IN ('assistant_message_commentary', 'developer_message', 'reasoning') THEN 'assistant_commentary'
        ELSE 'empty'
    END;
END;
$fn$;

CREATE OR REPLACE FUNCTION pg_temp.kodex_v9_has_pending_ask(ask_json text) RETURNS boolean
LANGUAGE plpgsql IMMUTABLE AS $fn$
DECLARE
    arr json;
BEGIN
    IF ask_json IS NULL THEN
        RETURN FALSE;
    END IF;
    arr := pg_temp.kodex_v8_escape_nul(ask_json)::json;
    IF json_typeof(arr) <> 'array' THEN
        RETURN FALSE;
    END IF;
    RETURN EXISTS (
        SELECT 1
        FROM json_array_elements(arr) AS item(elem)
        WHERE (elem->'answer' IS NULL OR json_typeof(elem->'answer') = 'null')
          AND (elem->'cancelled' IS NULL OR json_typeof(elem->'cancelled') = 'null')
    );
END;
$fn$;

-- NUL-safe predicate identifying retired v8 completion cleanup ClearPending rows in pg_wakeup_outbox.
-- Never casts raw TEXT payloads directly to jsonb; always short-circuits on '"from_completion"' and
-- escapes \u0000 on a temporary copy before ::json inspection.
CREATE OR REPLACE FUNCTION pg_temp.kodex_v9_is_completion_clear_pending(payload text) RETURNS boolean
LANGUAGE plpgsql IMMUTABLE AS $fn$
DECLARE
    safe json;
BEGIN
    IF payload IS NULL OR strpos(payload, '"from_completion"') = 0 THEN
        RETURN FALSE;
    END IF;
    safe := pg_temp.kodex_v8_escape_nul(payload)::json;
    IF json_typeof(safe) <> 'object' THEN
        RETURN FALSE;
    END IF;
    RETURN COALESCE(
        (safe->>'type') = 'clear_pending'
        AND json_typeof(safe->'from_completion') = 'boolean'
        AND (safe->>'from_completion') = 'true',
        FALSE
    );
END;
$fn$;

-- Step 1: Capture D5-1 classification and initial execution frontier before repairing dirty error tails.
CREATE TEMP TABLE v8_d5_classification ON COMMIT DROP AS
SELECT
    a.agent_id,
    (a.parent_agent_id IS NULL) AS is_root,
    a.completion_status AS orig_completion_status,
    EXISTS (
        SELECT 1 FROM :"target_schema".schedules AS sc WHERE sc.root_agent_id = a.agent_id
    ) AS has_schedule,
    pg_temp.kodex_v9_frontier_kind(st.commit_index, st.type, un.commit_index, un.payload_json) AS initial_frontier_kind,
    (
        un.payload_json IS NOT NULL
        AND json_typeof(pg_temp.kodex_v8_escape_nul(un.payload_json)::json) = 'array'
        AND json_array_length(pg_temp.kodex_v8_escape_nul(un.payload_json)::json) > 0
    ) AS has_nonempty_pending
FROM :"target_schema".agents AS a
LEFT JOIN LATERAL (
    SELECT c.commit_index, c.type
    FROM :"target_schema".agent_commits AS c
    WHERE c.agent_id = a.agent_id
      AND c.type IN (
          'user_message', 'assistant_message_commentary', 'assistant_message_final',
          'developer_message', 'agent_message', 'event_ask_user', 'event_schedule',
          'event_terminal_exited', 'event_subagent_completed',
          'tool_spawn_terminal', 'tool_await_event', 'tool_patch', 'tool_read_media',
          'fallback_json_tool', 'acp_tool_call', 'tool_invalid_call', 'tool_server_search',
          'tool_hosted_web_search', 'tool_hosted_image_generation', 'reasoning',
          'plan_update', 'acp_plan_update', 'compaction_replay', 'summary_compaction',
          'turn_aborted', 'error'
      )
    ORDER BY c.commit_index DESC, c.ordinal DESC
    LIMIT 1
) AS st ON TRUE
LEFT JOIN LATERAL (
    SELECT c.commit_index, c.payload_json
    FROM :"target_schema".agent_commits AS c
    WHERE c.agent_id = a.agent_id
      AND c.type = 'unstable_snapshot'
    ORDER BY c.commit_index DESC, c.ordinal DESC
    LIMIT 1
) AS un ON TRUE;

-- Step 2: Repair every Agent (root or child) whose frontier is 'error' with a non-empty latest
-- unstable_snapshot (covering both PendingTool and PendingAwait). Append ordinal=0 empty
-- unstable_snapshot and ordinal=1 continuation_invalid in one commit index group so resuming
-- cannot reuse a stale Responses previous_response_id (HTTP 400); legacy lost tool results are
-- intentionally not synthesized, and sessions.updated_at is intentionally left untouched.
WITH dirty_error_agents AS (
    SELECT
        c.agent_id,
        COALESCE(
            (SELECT max(ac.commit_index) FROM :"target_schema".agent_commits AS ac WHERE ac.agent_id = c.agent_id),
            -1
        ) + 1 AS next_commit_index
    FROM pg_temp.v8_d5_classification AS c
    WHERE c.initial_frontier_kind = 'error'
      AND c.has_nonempty_pending
),
cleanup_rows AS (
    SELECT agent_id, next_commit_index, 0 AS ordinal, 'unstable_snapshot'::text AS type, '[]'::text AS payload_json
    FROM dirty_error_agents
    UNION ALL
    SELECT agent_id, next_commit_index, 1 AS ordinal, 'continuation_invalid'::text AS type,
           '{"type":"continuation_invalid","reason":"v8_to_v9_clear_pending_under_error"}'::text AS payload_json
    FROM dirty_error_agents
)
INSERT INTO :"target_schema".agent_commits (agent_id, commit_index, ordinal, type, created_at, payload_json)
SELECT agent_id, next_commit_index, ordinal, type, now(), payload_json
FROM cleanup_rows
ORDER BY agent_id, ordinal;

DELETE FROM :"target_schema".pg_wakeup_outbox AS o
USING pg_temp.v8_d5_classification AS c
WHERE o.agent_id = c.agent_id
  AND c.initial_frontier_kind = 'error'
  AND o.command_id LIKE 'await-timeout:%';

-- Purge retired v8 completion guards and completion-triggered ClearPending outbox rows using a
-- NUL-safe CASE short-circuit so ordinary Steer (even with \u0000) and user ClearPending survive.
DELETE FROM :"target_schema".pg_wakeup_outbox AS o
WHERE o.command_id LIKE 'completion-guard:%'
   OR CASE
          WHEN strpos(o.payload_json, '"from_completion"') > 0
              THEN pg_temp.kodex_v9_is_completion_clear_pending(o.payload_json)
          ELSE FALSE
      END;

-- Step 3: Recompute all v9 agent projection columns from final commit prefixes (last_error_turn_clock = NULL).
WITH projected AS (
    SELECT
        a.agent_id,
        pg_temp.kodex_v9_frontier_kind(st.commit_index, st.type, un.commit_index, un.payload_json) AS frontier_kind,
        pg_temp.kodex_v9_has_pending_ask(ask.payload_json) AS has_pending_ask
    FROM :"target_schema".agents AS a
    LEFT JOIN LATERAL (
        SELECT c.commit_index, c.type
        FROM :"target_schema".agent_commits AS c
        WHERE c.agent_id = a.agent_id
          AND c.type IN (
              'user_message', 'assistant_message_commentary', 'assistant_message_final',
              'developer_message', 'agent_message', 'event_ask_user', 'event_schedule',
              'event_terminal_exited', 'event_subagent_completed',
              'tool_spawn_terminal', 'tool_await_event', 'tool_patch', 'tool_read_media',
              'fallback_json_tool', 'acp_tool_call', 'tool_invalid_call', 'tool_server_search',
              'tool_hosted_web_search', 'tool_hosted_image_generation', 'reasoning',
              'plan_update', 'acp_plan_update', 'compaction_replay', 'summary_compaction',
              'turn_aborted', 'error'
          )
        ORDER BY c.commit_index DESC, c.ordinal DESC
        LIMIT 1
    ) AS st ON TRUE
    LEFT JOIN LATERAL (
        SELECT c.commit_index, c.payload_json
        FROM :"target_schema".agent_commits AS c
        WHERE c.agent_id = a.agent_id
          AND c.type = 'unstable_snapshot'
        ORDER BY c.commit_index DESC, c.ordinal DESC
        LIMIT 1
    ) AS un ON TRUE
    LEFT JOIN LATERAL (
        SELECT c.payload_json
        FROM :"target_schema".agent_commits AS c
        WHERE c.agent_id = a.agent_id
          AND c.type = 'ask_user_snapshot'
        ORDER BY c.commit_index DESC, c.ordinal DESC
        LIMIT 1
    ) AS ask ON TRUE
)
UPDATE :"target_schema".agents AS a
SET frontier_kind = p.frontier_kind,
    last_error_turn_clock = NULL,
    has_pending_ask = p.has_pending_ask
FROM projected AS p
WHERE a.agent_id = p.agent_id;

-- Step 4: Apply revised D5-1 entity-scoped backfill (children preserve original completion_status).
--   * v8 'success' root + schedule    -> Scheduled (archived_at = NULL, completion_status = NULL)
--   * v8 'success' root + no schedule -> Archived  (archived_at = COALESCE(updated_at, created_at, statement_timestamp()), completion_status = NULL)
--   * v8 'failure' root               -> unarchived visible (archived_at = NULL, completion_status = NULL)
--   * ALL root sessions               -> completion_status = NULL, then enforce agents_root_no_completion_check
UPDATE :"target_schema".sessions AS s
SET archived_at = CASE
    WHEN c.orig_completion_status = 'success' AND NOT c.has_schedule
        THEN COALESCE(s.updated_at, s.created_at, statement_timestamp())
    ELSE NULL
END
FROM pg_temp.v8_d5_classification AS c
WHERE c.is_root
  AND s.root_agent_id = c.agent_id;

UPDATE :"target_schema".agents AS a
SET completion_status = NULL
WHERE a.parent_agent_id IS NULL
  AND a.completion_status IS NOT NULL;

SET CONSTRAINTS ALL IMMEDIATE;
ALTER TABLE :"target_schema".agents
    ADD CONSTRAINT agents_root_no_completion_check
        CHECK (parent_agent_id IS NOT NULL OR completion_status IS NULL);

-- Verify post-migration invariants before rebuilding views and indexes.
DO $$
DECLARE
    archived_with_schedule BIGINT;
    dirty_error_remaining BIGINT;
    root_with_completion BIGINT;
    retired_outbox_remaining BIGINT;
BEGIN
    SELECT count(*) INTO archived_with_schedule
    FROM sessions s
    WHERE s.archived_at IS NOT NULL
      AND EXISTS (SELECT 1 FROM schedules sc WHERE sc.root_agent_id = s.root_agent_id);
    IF archived_with_schedule <> 0 THEN
        RAISE EXCEPTION 'Invariant violation after v8->v9 backfill: % archived sessions still have schedules', archived_with_schedule;
    END IF;

    SELECT count(*) INTO root_with_completion
    FROM agents a
    WHERE a.parent_agent_id IS NULL
      AND a.completion_status IS NOT NULL;
    IF root_with_completion <> 0 THEN
        RAISE EXCEPTION 'Invariant violation after v8->v9 backfill: % root sessions still carry completion_status', root_with_completion;
    END IF;

    SELECT count(*) INTO dirty_error_remaining
    FROM agents a
    CROSS JOIN LATERAL (
        SELECT c.payload_json
        FROM agent_commits c
        WHERE c.agent_id = a.agent_id AND c.type = 'unstable_snapshot'
        ORDER BY c.commit_index DESC, c.ordinal DESC
        LIMIT 1
    ) un
    WHERE a.frontier_kind = 'error'
      AND json_typeof(pg_temp.kodex_v8_escape_nul(un.payload_json)::json) = 'array'
      AND json_array_length(pg_temp.kodex_v8_escape_nul(un.payload_json)::json) > 0;
    IF dirty_error_remaining <> 0 THEN
        RAISE EXCEPTION 'Invariant violation after v8->v9 cleanup: % error agents still have non-empty pending snapshots', dirty_error_remaining;
    END IF;

    SELECT count(*) INTO retired_outbox_remaining
    FROM pg_wakeup_outbox o
    WHERE o.command_id LIKE 'completion-guard:%'
       OR CASE
              WHEN strpos(o.payload_json, '"from_completion"') > 0
                  THEN pg_temp.kodex_v9_is_completion_clear_pending(o.payload_json)
              ELSE FALSE
          END;
    IF retired_outbox_remaining <> 0 THEN
        RAISE EXCEPTION 'Invariant violation after v8->v9 outbox purge: % retired completion rows remain', retired_outbox_remaining;
    END IF;
END $$;

-- Step 5: Rebuild session_catalog_view (without completion_status) and restore read-only SELECT grant.
DROP VIEW :"target_schema".session_catalog_view;
CREATE VIEW :"target_schema".session_catalog_view AS
SELECT s.root_agent_id,
       s.cwd_environment,
       s.cwd_path,
       a.provider_config,
       s.name,
       s.archived_at,
       CASE
           WHEN s.archived_at IS NOT NULL THEN 'archived'::text
           WHEN EXISTS (SELECT 1 FROM :"target_schema".schedules AS sc WHERE sc.root_agent_id = s.root_agent_id) THEN 'scheduled'::text
           ELSE 'active'::text
       END AS session_lifecycle,
       (a.frontier_kind = 'error') AS frontier_is_error,
       s.created_at,
       s.updated_at
FROM :"target_schema".sessions AS s
JOIN :"target_schema".agents AS a ON a.agent_id = s.root_agent_id;

SELECT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = :'read_only_role') AS has_read_only_role \gset
\if :has_read_only_role
    GRANT SELECT ON TABLE :"target_schema".session_catalog_view TO :"read_only_role";
\endif

-- Step 6: Flush deferred constraint triggers before building v9 partial indexes.
SET CONSTRAINTS ALL IMMEDIATE;
DROP INDEX :"target_schema".idx_agents_roots_completion;
CREATE INDEX idx_agents_roots_active_frontier
    ON :"target_schema".agents(frontier_kind, has_pending_ask, agent_id)
    WHERE parent_agent_id IS NULL AND (has_pending_ask OR frontier_kind IN ('await_pending', 'error'));
CREATE INDEX idx_sessions_unarchived_updated
    ON :"target_schema".sessions(updated_at DESC NULLS LAST, root_agent_id DESC)
    WHERE archived_at IS NULL;
CREATE INDEX idx_sessions_env_cwd_unarchived_updated
    ON :"target_schema".sessions(cwd_environment, cwd_path, updated_at DESC NULLS LAST, root_agent_id DESC)
    WHERE archived_at IS NULL;

UPDATE :"target_schema".schema_version SET version = 9 WHERE singleton;
COMMIT;
