-- V11's opaque terminal references stay the lookup key everywhere. Never infer a
-- creator from a notice recipient or a history row (which could be a fork).
-- Validation only: no ledger, delivery, wait result or history writes.
DO $$
DECLARE
    bad_source text;
    bad_ref text;
    legacy_ref CONSTANT text := '^[A-Za-z0-9_-]{21}[AQgw]$';
    legacy_event CONSTANT text := '^terminal:[A-Za-z0-9_-]{21}[AQgw]:exited$';
BEGIN
    WITH terminal_events AS (
        -- PostgreSQL cannot extract JSON text containing escaped NULs. Substitute
        -- a non-address control character in this read-only validation, not in storage.
        SELECT event_id, occurred_at, replace(payload_json, '\u0000', '\u0001')::json AS payload
        FROM dynamic_events WHERE starts_with(event_id, 'terminal:')
    ), event_keys(source, ref) AS (
        SELECT 'dynamic_events', event_id FROM terminal_events
        UNION ALL
        SELECT 'event_interests', event_id FROM event_interests WHERE starts_with(event_id, 'terminal:')
        UNION ALL
        SELECT 'agent_commits.source_event_id', source_event_id FROM agent_commits
        WHERE starts_with(source_event_id, 'terminal:')
        UNION ALL
        SELECT 'pg_wakeup_outbox.event_id', event_id FROM pg_wakeup_outbox WHERE starts_with(event_id, 'terminal:')
        UNION ALL
        SELECT 'event_awaits.result_json.event_id', result.event_id
        FROM event_awaits w
        CROSS JOIN LATERAL (
            SELECT replace(w.result_json, '\u0000', '\u0001')::json ->> 'event_id' AS event_id
        ) result
        WHERE starts_with(result.event_id, 'terminal:')
    ), history_refs(source, ref) AS (
        SELECT format('agent_commits.id=%s', id), replace(payload_json, '\u0000', '\u0001')::json #>> '{result,value,terminal_id}'
        FROM agent_commits WHERE type = 'tool_spawn_terminal'
        UNION ALL
        SELECT format('agent_commits.id=%s', id), replace(payload_json, '\u0000', '\u0001')::json ->> 'terminal_id'
        FROM agent_commits WHERE type = 'event_terminal_exited'
        UNION ALL
        SELECT format('agent_commits.id=%s', c.id), record ->> 'terminal_id'
        FROM agent_commits c
        CROSS JOIN LATERAL json_array_elements(
            CASE WHEN c.type = 'unstable_snapshot' THEN replace(c.payload_json, '\u0000', '\u0001')::json ELSE '[]'::json END
        ) AS pending(record)
        WHERE c.type = 'unstable_snapshot'
          AND record ->> 'type' IN ('spawn_terminal', 'spawn_terminal_await')
    ), invalid(source, ref) AS (
        SELECT source, ref FROM event_keys WHERE ref COLLATE "C" !~ legacy_event
        UNION ALL
        SELECT source, ref FROM history_refs WHERE ref COLLATE "C" !~ legacy_ref
        UNION ALL
        SELECT 'dynamic_events exit payload/key mismatch', event_id
        FROM terminal_events
        WHERE occurred_at IS NOT NULL AND (
            payload #>> '{body,type}' IS DISTINCT FROM 'terminal_exited'
            OR payload #>> '{body,terminal_id}' IS DISTINCT FROM split_part(event_id, ':', 2)
        )
    )
    SELECT source, ref INTO bad_source, bad_ref FROM invalid LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'Unsupported v11 terminal reference in %: %; reconcile against the original snapshot, do not infer a creator', bad_source, bad_ref;
    END IF;
END $$;
