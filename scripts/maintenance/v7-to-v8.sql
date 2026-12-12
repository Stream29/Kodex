-- Run with psql -X -v target_schema=... -v read_only_role=... -f v7-to-v8.sql.
-- Stop v7 writers first; see v7-to-v8.md.
\set ON_ERROR_STOP on

BEGIN;
-- pg_catalog is searched implicitly ahead of application objects; keep pg_temp last.
SET LOCAL search_path TO :"target_schema", pg_temp;
LOCK TABLE :"target_schema".schema_version, :"target_schema".agents, :"target_schema".sessions, :"target_schema".agent_commits IN ACCESS EXCLUSIVE MODE;

DO $$
DECLARE
    source_version INTEGER;
BEGIN
    SELECT version INTO source_version FROM schema_version WHERE singleton;
    IF source_version IS DISTINCT FROM 7 THEN
        RAISE EXCEPTION 'Expected PostgreSQL schema_version = 7, found %', source_version;
    END IF;
END $$;

-- Losslessly escape JSON \u0000 sequences before PostgreSQL json field extraction (which rejects
-- \u0000 when converting any object field or sibling token to text) and restore them on output.
CREATE OR REPLACE FUNCTION pg_temp.kodex_v7_escape_nul(input text) RETURNS text
LANGUAGE sql IMMUTABLE STRICT AS $fn$
    SELECT CASE
        WHEN strpos(input, '\u0000') = 0 THEN input
        ELSE replace(
            replace(
                replace(
                    replace(
                        replace(input, '__KODEX_V7_BS__', '__KODEX_V7_BS_LIT__'),
                        '__KODEX_V7_NUL__', '__KODEX_V7_NUL_LIT__'
                    ),
                    '\\', '__KODEX_V7_BS__'
                ),
                '\u0000', '__KODEX_V7_NUL__'
            ),
            '__KODEX_V7_BS__', '\\'
        )
    END;
$fn$;

CREATE OR REPLACE FUNCTION pg_temp.kodex_v7_unescape_nul(input text, had_nul boolean) RETURNS text
LANGUAGE sql IMMUTABLE STRICT AS $fn$
    SELECT CASE
        WHEN NOT had_nul THEN input
        ELSE replace(
            replace(
                replace(input, '__KODEX_V7_NUL__', '\u0000'),
                '__KODEX_V7_NUL_LIT__', '__KODEX_V7_NUL__'
            ),
            '__KODEX_V7_BS_LIT__', '__KODEX_V7_BS__'
        )
    END;
$fn$;

-- Migrate completed tool_command_execution commits:
--   * action.type = 'spawn_terminal' -> tool_spawn_terminal (flattened payload, no action wrapper)
--   * action.type = 'exec_command'   -> tool_spawn_terminal when arguments satisfy SpawnTerminalArguments
--                                       invariants; malformed rows fall back to fallback_json_tool
--   * action.type = 'write_stdin'    -> fallback_json_tool (archived read-only legacy tool)
-- Use PostgreSQL's text-preserving json type with NUL sentinel protection and single-pass
-- json_to_record extraction so any historical output containing \u0000 survives intact without
-- re-parsing large command output payloads on every field access.
WITH safe_exec AS (
    SELECT
        c.id,
        strpos(c.payload_json, '\u0000') > 0 AS had_nul,
        p.call_id,
        p.item_id,
        p.action,
        p.result
    FROM agent_commits c
    CROSS JOIN LATERAL json_to_record(pg_temp.kodex_v7_escape_nul(c.payload_json)::json)
        AS p(call_id json, item_id json, action json, result json)
    WHERE c.type = 'tool_command_execution'
),
legacy_exec AS (
    SELECT
        s.id,
        s.had_nul,
        s.call_id,
        s.item_id,
        s.result,
        a.type AS action_type,
        a.arguments AS args,
        g.cmd AS arg_cmd,
        g.name AS arg_name,
        g.workdir AS arg_workdir,
        g.shell AS arg_shell,
        g.yield_time_ms AS arg_yield_time_ms,
        g.max_output_tokens AS arg_max_output_tokens,
        COALESCE(json_typeof(s.item_id) = 'string', FALSE) AS has_item_id,
        (
            a.type = 'exec_command'
            AND a.arguments IS NOT NULL
            AND json_typeof(a.arguments) = 'object'
            AND json_typeof(g.cmd) = 'string'
            AND (g.cmd #>> '{}') ~ '[^[:space:]\u0085\u00a0\u1680\u2000-\u200a\u2028\u2029\u202f\u205f\u3000]'
            AND json_typeof(g.name) = 'string'
            AND (g.name #>> '{}') ~ '[^[:space:]\u0085\u00a0\u1680\u2000-\u200a\u2028\u2029\u202f\u205f\u3000]'
            AND (g.name #>> '{}') !~ '[\u0001-\u001f\u007f-\u009f\u2028\u2029]'
            AND (
                g.workdir IS NULL
                OR json_typeof(g.workdir) IN ('null', 'string')
            )
            AND (
                g.shell IS NULL
                OR json_typeof(g.shell) IN ('null', 'string')
            )
            AND (
                g.yield_time_ms IS NULL
                OR json_typeof(g.yield_time_ms) = 'null'
                OR (
                    json_typeof(g.yield_time_ms) = 'number'
                    AND (g.yield_time_ms #>> '{}') ~ '^-?[0-9]+$'
                    AND (g.yield_time_ms #>> '{}')::numeric BETWEEN -9223372036854775808 AND 9223372036854775807
                )
            )
        ) AS valid_exec_command
    FROM safe_exec s
    CROSS JOIN LATERAL json_to_record(
        CASE WHEN s.action IS NOT NULL AND json_typeof(s.action) = 'object' THEN s.action ELSE '{}'::json END
    ) AS a(type text, arguments json)
    CROSS JOIN LATERAL json_to_record(
        CASE WHEN a.arguments IS NOT NULL AND json_typeof(a.arguments) = 'object' THEN a.arguments ELSE '{}'::json END
    ) AS g(cmd json, name json, workdir json, shell json, yield_time_ms json, max_output_tokens json)
),
rewritten AS (
    SELECT
        id,
        had_nul,
        CASE
            WHEN action_type = 'spawn_terminal' THEN 'tool_spawn_terminal'
            WHEN action_type = 'exec_command' AND valid_exec_command THEN 'tool_spawn_terminal'
            WHEN action_type IN ('exec_command', 'write_stdin') THEN 'fallback_json_tool'
            ELSE NULL
        END AS next_type,
        CASE
            WHEN action_type = 'spawn_terminal' THEN
                CASE WHEN has_item_id THEN
                    json_build_object(
                        'type', 'spawn_terminal_tool_event',
                        'call_id', call_id,
                        'item_id', item_id,
                        'arguments', args,
                        'result', result
                    )::text
                ELSE
                    json_build_object(
                        'type', 'spawn_terminal_tool_event',
                        'call_id', call_id,
                        'arguments', args,
                        'result', result
                    )::text
                END
            WHEN action_type = 'exec_command' AND valid_exec_command THEN
                CASE WHEN has_item_id THEN
                    json_build_object(
                        'type', 'spawn_terminal_tool_event',
                        'call_id', call_id,
                        'item_id', item_id,
                        'arguments', json_strip_nulls(json_build_object(
                            'cmd', arg_cmd,
                            'name', arg_name,
                            'timeout', CASE
                                WHEN COALESCE((arg_yield_time_ms #>> '{}')::bigint, 0) <= 0 THEN 0::bigint
                                ELSE ((arg_yield_time_ms #>> '{}')::bigint - 1) / 1000 + 1
                            END,
                            'notify_on_exit', TRUE,
                            'workdir', CASE WHEN json_typeof(arg_workdir) = 'string' THEN arg_workdir END,
                            'shell', CASE WHEN json_typeof(arg_shell) = 'string' THEN arg_shell END,
                            'max_output_tokens', CASE
                                WHEN json_typeof(arg_max_output_tokens) = 'number'
                                 AND (arg_max_output_tokens #>> '{}') ~ '^[0-9]+$'
                                 AND (arg_max_output_tokens #>> '{}')::numeric > 0
                                 AND (arg_max_output_tokens #>> '{}')::numeric <= 9223372036854775807
                                THEN (arg_max_output_tokens #>> '{}')::bigint
                                ELSE 10000::bigint
                            END
                        )),
                        'result', result
                    )::text
                ELSE
                    json_build_object(
                        'type', 'spawn_terminal_tool_event',
                        'call_id', call_id,
                        'arguments', json_strip_nulls(json_build_object(
                            'cmd', arg_cmd,
                            'name', arg_name,
                            'timeout', CASE
                                WHEN COALESCE((arg_yield_time_ms #>> '{}')::bigint, 0) <= 0 THEN 0::bigint
                                ELSE ((arg_yield_time_ms #>> '{}')::bigint - 1) / 1000 + 1
                            END,
                            'notify_on_exit', TRUE,
                            'workdir', CASE WHEN json_typeof(arg_workdir) = 'string' THEN arg_workdir END,
                            'shell', CASE WHEN json_typeof(arg_shell) = 'string' THEN arg_shell END,
                            'max_output_tokens', CASE
                                WHEN json_typeof(arg_max_output_tokens) = 'number'
                                 AND (arg_max_output_tokens #>> '{}') ~ '^[0-9]+$'
                                 AND (arg_max_output_tokens #>> '{}')::numeric > 0
                                 AND (arg_max_output_tokens #>> '{}')::numeric <= 9223372036854775807
                                THEN (arg_max_output_tokens #>> '{}')::bigint
                                ELSE 10000::bigint
                            END
                        )),
                        'result', result
                    )::text
                END
            WHEN action_type IN ('exec_command', 'write_stdin') THEN
                CASE WHEN has_item_id THEN
                    json_build_object(
                        'type', 'fallback_json_tool',
                        'call_id', call_id,
                        'item_id', item_id,
                        'name', action_type,
                        'arguments', COALESCE(args, '{}'::json),
                        'result', COALESCE(result, '{}'::json),
                        'success', (result->>'type' = 'output')
                    )::text
                ELSE
                    json_build_object(
                        'type', 'fallback_json_tool',
                        'call_id', call_id,
                        'name', action_type,
                        'arguments', COALESCE(args, '{}'::json),
                        'result', COALESCE(result, '{}'::json),
                        'success', (result->>'type' = 'output')
                    )::text
                END
            ELSE NULL
        END AS next_payload
    FROM legacy_exec
)
UPDATE agent_commits c
SET type = r.next_type,
    payload_json = pg_temp.kodex_v7_unescape_nul(r.next_payload, r.had_nul)
FROM rewritten r
WHERE c.id = r.id
  AND r.next_type IS NOT NULL;

-- Rewrite only unstable_snapshot rows that contain a pending command_execution entry,
-- guarding with strpos(c.payload_json, '"command_execution"') > 0 and NUL sentinel protection
-- so snapshots containing escaped \u0000 sequences migrate cleanly.
UPDATE agent_commits c
SET payload_json = pg_temp.kodex_v7_unescape_nul((
    SELECT json_agg(
        CASE
            WHEN record->>'type' = 'command_execution' AND record->'action'->>'type' = 'spawn_terminal' THEN
                CASE WHEN COALESCE(json_typeof(record->'item_id') = 'string', FALSE) THEN
                    json_build_object(
                        'type', 'spawn_terminal',
                        'call_id', record->'call_id',
                        'item_id', record->'item_id',
                        'arguments', record->'action'->'arguments'
                    )
                ELSE
                    json_build_object(
                        'type', 'spawn_terminal',
                        'call_id', record->'call_id',
                        'arguments', record->'action'->'arguments'
                    )
                END
            WHEN record->>'type' = 'command_execution' AND record->'action'->>'type' IN ('exec_command', 'write_stdin') THEN
                CASE WHEN COALESCE(json_typeof(record->'item_id') = 'string', FALSE) THEN
                    json_build_object(
                        'type', 'invalid_tool_call',
                        'call_id', record->'call_id',
                        'item_id', record->'item_id',
                        'invocation', json_build_object(
                            'type', 'function',
                            'name', record->'action'->>'type',
                            'arguments', COALESCE((record->'action'->'arguments')::text, '{}')
                        ),
                        'message', 'The built-in ' || (record->'action'->>'type') || ' tool has been retired.'
                    )
                ELSE
                    json_build_object(
                        'type', 'invalid_tool_call',
                        'call_id', record->'call_id',
                        'invocation', json_build_object(
                            'type', 'function',
                            'name', record->'action'->>'type',
                            'arguments', COALESCE((record->'action'->'arguments')::text, '{}')
                        ),
                        'message', 'The built-in ' || (record->'action'->>'type') || ' tool has been retired.'
                    )
                END
            ELSE record
        END
        ORDER BY position
    )
    FROM json_array_elements(pg_temp.kodex_v7_escape_nul(c.payload_json)::json) WITH ORDINALITY AS item(record, position)
)::text, strpos(c.payload_json, '\u0000') > 0)
WHERE c.type = 'unstable_snapshot'
  AND CASE WHEN strpos(c.payload_json, '"command_execution"') > 0
           THEN EXISTS (
               SELECT 1
               FROM json_array_elements(pg_temp.kodex_v7_escape_nul(c.payload_json)::json) AS probe(record)
               WHERE probe.record->>'type' = 'command_execution'
           )
           ELSE FALSE END;

DO $$
DECLARE
    remaining_stable BIGINT;
    remaining_pending BIGINT;
BEGIN
    SELECT count(*) INTO remaining_stable
    FROM agent_commits
    WHERE type = 'tool_command_execution';
    IF remaining_stable <> 0 THEN
        RAISE EXCEPTION 'Expected 0 remaining tool_command_execution commits after v7->v8 migration, found %', remaining_stable;
    END IF;

    SELECT count(*) INTO remaining_pending
    FROM agent_commits c
    WHERE c.type = 'unstable_snapshot'
      AND CASE WHEN strpos(c.payload_json, '"command_execution"') > 0
               THEN EXISTS (
                   SELECT 1
                   FROM json_array_elements(pg_temp.kodex_v7_escape_nul(c.payload_json)::json) AS probe(record)
                   WHERE probe.record->>'type' = 'command_execution'
               )
               ELSE FALSE END;
    IF remaining_pending <> 0 THEN
        RAISE EXCEPTION 'Expected 0 remaining pending command_execution records after v7->v8 migration, found %', remaining_pending;
    END IF;
END $$;

-- Unify agents.completed and sessions.archived into agents.completion_status ('success' | 'failure' | NULL).
ALTER TABLE :"target_schema".agents ADD COLUMN completion_status TEXT
    CONSTRAINT agents_completion_status_check CHECK (completion_status IN ('success', 'failure'));

UPDATE :"target_schema".agents
SET completion_status = 'success'
WHERE parent_agent_id IS NOT NULL AND completed;

UPDATE :"target_schema".agents AS a
SET completion_status = 'success'
FROM :"target_schema".sessions AS s
WHERE s.root_agent_id = a.agent_id AND s.archived;

DROP VIEW :"target_schema".session_catalog_view;
ALTER TABLE :"target_schema".agents
    DROP CONSTRAINT agents_root_not_completed_check,
    DROP COLUMN completed;
DROP INDEX :"target_schema".idx_sessions_archived_updated;
ALTER TABLE :"target_schema".sessions DROP COLUMN archived;

CREATE VIEW :"target_schema".session_catalog_view AS
SELECT s.root_agent_id, s.cwd_environment, s.cwd_path, a.provider_config,
       s.name, a.completion_status, s.created_at, s.updated_at
FROM :"target_schema".sessions AS s
JOIN :"target_schema".agents AS a ON a.agent_id = s.root_agent_id;
GRANT SELECT ON TABLE :"target_schema".session_catalog_view TO :"read_only_role";

CREATE INDEX idx_agents_roots_completion ON :"target_schema".agents(completion_status, agent_id)
WHERE parent_agent_id IS NULL;

UPDATE schema_version SET version = 8 WHERE singleton;
COMMIT;
