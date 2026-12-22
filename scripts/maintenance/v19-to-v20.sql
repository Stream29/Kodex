-- Stop all v19 writers before running. Run as the schema owner in an isolated transaction:
-- psql -X -v ON_ERROR_STOP=1 -v target_schema=public \
--   -v verified_turn_boundary=true \
--   -v open_turns='' \
--   -v closed_null_stopped_turns='' \
--   -f scripts/maintenance/v19-to-v20.sql
--
-- Fail-closed contract:
-- 1. `verified_turn_boundary=true` MUST be supplied explicitly after offline verification of
--    independent start/stop evidence (no automatic inference from v19 pending_events null rows).
-- 2. Every `agents` row with `turn_clock > 0` that has a current-turn `payload IS NULL` row in
--    `pending_events` (`event_id = agent:<id>:stopped:<turn_clock>`) MUST be explicitly classified
--    in either `open_turns` or `closed_null_stopped_turns` as `agent_id:turn_clock` CSV entries.
-- 3. `agents.terminal_auth_floor` is strictly initialized to `terminal_session_clock` (Plan A);
--    existing terminals must be reopened to obtain new AgentCli credentials.
-- 4. This script does NOT delete empty `pending_events` rows; v20 `CollectEventsJob` reclaims them
--    after independent read-only verification and service startup.
\set ON_ERROR_STOP on
BEGIN;
\if :{?target_schema}
\else
    SELECT current_schema() AS target_schema \gset
\endif
\if :{?verified_turn_boundary}
\else
    \set verified_turn_boundary ''
\endif
\if :{?open_turns}
\else
    \set open_turns ''
\endif
\if :{?closed_null_stopped_turns}
\else
    \set closed_null_stopped_turns ''
\endif
SET LOCAL search_path = pg_catalog, pg_temp;
SELECT set_config('search_path', format('%I, pg_catalog, pg_temp', :'target_schema'), true);
SELECT current_schema() = :'target_schema'
       AND current_schema() NOT IN ('pg_catalog', 'information_schema')
       AND current_schema() NOT LIKE 'pg\_%' AS valid_schema \gset
\if :valid_schema
\else
    DO $$ BEGIN RAISE EXCEPTION 'Invalid or inaccessible target schema'; END $$;
\endif

LOCK TABLE schema_version IN ACCESS EXCLUSIVE MODE;
SELECT count(*) = 1 AND bool_and(singleton IS TRUE AND version = 20) AS already_current
FROM schema_version \gset
\if :already_current
    COMMIT;
\else
DO $$ BEGIN
    IF (SELECT count(*) FROM schema_version) <> 1 OR NOT EXISTS (
        SELECT 1 FROM schema_version WHERE singleton IS TRUE AND version = 19
    ) THEN
        RAISE EXCEPTION 'Expected a single schema_version row with singleton = true and version = 19';
    END IF;
END $$;

LOCK TABLE agents IN ACCESS EXCLUSIVE MODE;
LOCK TABLE pending_events IN ACCESS EXCLUSIVE MODE;

SELECT set_config('kodex.v20_verified_turn_boundary', :'verified_turn_boundary', true);
SELECT set_config('kodex.v20_open_turns', :'open_turns', true);
SELECT set_config('kodex.v20_closed_null_stopped_turns', :'closed_null_stopped_turns', true);

CREATE TEMP TABLE pg_temp.kodex_v20_open_turns (
    agent_id INTEGER PRIMARY KEY,
    turn_clock BIGINT NOT NULL
) ON COMMIT DROP;

CREATE TEMP TABLE pg_temp.kodex_v20_closed_null_turns (
    agent_id INTEGER PRIMARY KEY,
    turn_clock BIGINT NOT NULL
) ON COMMIT DROP;

CREATE FUNCTION pg_temp.kodex_v20_parse_turn_list(
    raw_list text,
    list_name text,
    target_table text
) RETURNS void
LANGUAGE plpgsql AS $$
DECLARE
    v_trimmed text;
    v_item text;
    v_parts text[];
    v_agent_text text;
    v_turn_text text;
    v_agent_id integer;
    v_turn_clock bigint;
BEGIN
    v_trimmed := btrim(COALESCE(raw_list, ''));
    IF v_trimmed = '' THEN
        RETURN;
    END IF;
    FOREACH v_item IN ARRAY string_to_array(v_trimmed, ',') LOOP
        v_item := btrim(v_item);
        IF v_item = '' THEN
            RAISE EXCEPTION 'Empty entry in %: %', list_name, raw_list;
        END IF;
        v_parts := regexp_match(v_item, '^([0-9]+):([0-9]+)$');
        IF v_parts IS NULL THEN
            RAISE EXCEPTION 'Invalid agent_id:turn_clock entry "%" in %', v_item, list_name;
        END IF;
        v_agent_text := v_parts[1];
        v_turn_text := v_parts[2];
        IF (v_agent_text <> '0' AND left(v_agent_text, 1) = '0') OR left(v_turn_text, 1) = '0' THEN
            RAISE EXCEPTION 'Non-canonical integer entry "%" in %', v_item, list_name;
        END IF;
        BEGIN
            v_agent_id := v_agent_text::integer;
            v_turn_clock := v_turn_text::bigint;
        EXCEPTION WHEN numeric_value_out_of_range THEN
            RAISE EXCEPTION 'Out-of-range entry "%" in %', v_item, list_name;
        END;
        IF v_agent_id < 0 OR v_turn_clock <= 0 THEN
            RAISE EXCEPTION 'Invalid bounds in entry "%" in %', v_item, list_name;
        END IF;
        BEGIN
            EXECUTE format('INSERT INTO pg_temp.%I(agent_id, turn_clock) VALUES ($1, $2)', target_table)
                USING v_agent_id, v_turn_clock;
        EXCEPTION WHEN unique_violation THEN
            RAISE EXCEPTION 'Duplicate agent_id % in %', v_agent_id, list_name;
        END;
    END LOOP;
END;
$$;

DO $$
DECLARE
    v_verified text := btrim(COALESCE(current_setting('kodex.v20_verified_turn_boundary', true), ''));
    v_bad text;
BEGIN
    IF v_verified <> 'true' THEN
        RAISE EXCEPTION 'Refusing v19-to-v20 migration: pass -v verified_turn_boundary=true only after offline verification of independent start/stop boundary evidence.';
    END IF;

    PERFORM pg_temp.kodex_v20_parse_turn_list(
        current_setting('kodex.v20_open_turns', true),
        'open_turns',
        'kodex_v20_open_turns'
    );
    PERFORM pg_temp.kodex_v20_parse_turn_list(
        current_setting('kodex.v20_closed_null_stopped_turns', true),
        'closed_null_stopped_turns',
        'kodex_v20_closed_null_turns'
    );

    -- Reject any contradiction between open_turns and closed_null_stopped_turns.
    SELECT string_agg(format('(%s, open=%s, closed=%s)', o.agent_id, o.turn_clock, c.turn_clock), ', ' ORDER BY o.agent_id)
    INTO v_bad
    FROM pg_temp.kodex_v20_open_turns o
    JOIN pg_temp.kodex_v20_closed_null_turns c ON c.agent_id = o.agent_id;
    IF v_bad IS NOT NULL THEN
        RAISE EXCEPTION 'Contradictory turn classification in both open_turns and closed_null_stopped_turns: %', v_bad;
    END IF;

    -- Every declared open turn must match an existing agent with matching positive turn_clock
    -- and must NOT already have a settled (payload IS NOT NULL) Stopped event in pending_events.
    SELECT string_agg(
        format('(%s:%s -> agent_turn=%s, settled=%s)',
            o.agent_id, o.turn_clock, COALESCE(a.turn_clock::text, 'MISSING'), (pe.payload IS NOT NULL)),
        ', ' ORDER BY o.agent_id
    )
    INTO v_bad
    FROM pg_temp.kodex_v20_open_turns o
    LEFT JOIN agents a ON a.agent_id = o.agent_id
    LEFT JOIN pending_events pe
        ON pe.event_id = format('agent:%s:stopped:%s', o.agent_id, o.turn_clock)
    WHERE a.agent_id IS NULL
       OR a.turn_clock <> o.turn_clock
       OR a.turn_clock <= 0
       OR pe.payload IS NOT NULL;
    IF v_bad IS NOT NULL THEN
        RAISE EXCEPTION 'Invalid or already-settled entries in open_turns: %', v_bad;
    END IF;

    -- Every declared closed_null_stopped_turns entry must match an existing agent with a current-turn
    -- payload IS NULL Stopped row in pending_events.
    SELECT string_agg(
        format('(%s:%s -> agent_turn=%s, has_null_row=%s)',
            c.agent_id, c.turn_clock, COALESCE(a.turn_clock::text, 'MISSING'),
            (pe.event_id IS NOT NULL AND pe.payload IS NULL)),
        ', ' ORDER BY c.agent_id
    )
    INTO v_bad
    FROM pg_temp.kodex_v20_closed_null_turns c
    LEFT JOIN agents a ON a.agent_id = c.agent_id
    LEFT JOIN pending_events pe
        ON pe.event_id = format('agent:%s:stopped:%s', c.agent_id, c.turn_clock)
    WHERE a.agent_id IS NULL
       OR a.turn_clock <> c.turn_clock
       OR a.turn_clock <= 0
       OR pe.event_id IS NULL
       OR pe.payload IS NOT NULL;
    IF v_bad IS NOT NULL THEN
        RAISE EXCEPTION 'Invalid entries in closed_null_stopped_turns: %', v_bad;
    END IF;

    -- Fail-closed gate: every agent with turn_clock > 0 and a current-turn payload IS NULL Stopped row
    -- in pending_events MUST be explicitly classified as either open or closed.
    SELECT string_agg(format('(%s, %s)', a.agent_id, a.turn_clock), ', ' ORDER BY a.agent_id)
    INTO v_bad
    FROM agents a
    JOIN pending_events pe
        ON pe.event_id = format('agent:%s:stopped:%s', a.agent_id, a.turn_clock)
       AND pe.payload IS NULL
    WHERE a.turn_clock > 0
      AND NOT EXISTS (
          SELECT 1 FROM pg_temp.kodex_v20_open_turns o
          WHERE o.agent_id = a.agent_id AND o.turn_clock = a.turn_clock
      )
      AND NOT EXISTS (
          SELECT 1 FROM pg_temp.kodex_v20_closed_null_turns c
          WHERE c.agent_id = a.agent_id AND c.turn_clock = a.turn_clock
      );
    IF v_bad IS NOT NULL THEN
        RAISE EXCEPTION 'Unverified current-turn payload IS NULL Stopped rows in pending_events; classify each (agent_id, turn_clock) via open_turns or closed_null_stopped_turns after offline verification: %', v_bad;
    END IF;
END $$;

-- 1. Cross-environment terminal AgentCli authorization floor (strict Plan A cutoff).
ALTER TABLE agents ADD COLUMN terminal_auth_floor BIGINT NOT NULL DEFAULT 0;
UPDATE agents SET terminal_auth_floor = terminal_session_clock WHERE terminal_session_clock > 0;
ALTER TABLE agents ADD CONSTRAINT agents_terminal_auth_floor_check
    CHECK (terminal_auth_floor >= 0 AND terminal_auth_floor <= terminal_session_clock);

-- 2. Explicit active-turn open bit and partial GC index for unreferenced empty pending_events rows.
ALTER TABLE agents ADD COLUMN turn_open BOOLEAN NOT NULL DEFAULT FALSE;
UPDATE agents a
SET turn_open = TRUE
FROM pg_temp.kodex_v20_open_turns o
WHERE a.agent_id = o.agent_id AND a.turn_clock = o.turn_clock;
ALTER TABLE agents ADD CONSTRAINT agents_turn_open_check
    CHECK (NOT turn_open OR turn_clock > 0);
CREATE INDEX idx_agents_turn_open ON agents(agent_id) WHERE turn_open;
CREATE INDEX idx_pending_events_empty_gc
    ON pending_events (event_id) WHERE payload IS NULL AND listeners = '{}'::integer[];

-- 3. Post-mutation invariant assertions before advancing schema_version.
DO $$
DECLARE
    v_mismatch bigint;
    v_expected_open bigint;
    v_actual_open bigint;
BEGIN
    SELECT count(*) INTO v_mismatch
    FROM agents
    WHERE terminal_auth_floor IS DISTINCT FROM terminal_session_clock;
    IF v_mismatch <> 0 THEN
        RAISE EXCEPTION 'v19-to-v20 invariant violation: % agents rows have terminal_auth_floor <> terminal_session_clock', v_mismatch;
    END IF;

    SELECT count(*) INTO v_expected_open FROM pg_temp.kodex_v20_open_turns;
    SELECT count(*) INTO v_actual_open FROM agents WHERE turn_open;
    IF v_actual_open <> v_expected_open THEN
        RAISE EXCEPTION 'v19-to-v20 invariant violation: expected % open turns, found %', v_expected_open, v_actual_open;
    END IF;

    SELECT count(*) INTO v_mismatch
    FROM agents a
    WHERE a.turn_open
      AND (
          a.turn_clock <= 0
          OR NOT EXISTS (
              SELECT 1 FROM pg_temp.kodex_v20_open_turns o
              WHERE o.agent_id = a.agent_id AND o.turn_clock = a.turn_clock
          )
      );
    IF v_mismatch <> 0 THEN
        RAISE EXCEPTION 'v19-to-v20 invariant violation: % open agents do not match verified open_turns', v_mismatch;
    END IF;
END $$;

DROP FUNCTION pg_temp.kodex_v20_parse_turn_list(text, text, text);

UPDATE schema_version SET version = 20 WHERE singleton IS TRUE AND version = 19;
COMMIT;
\endif
