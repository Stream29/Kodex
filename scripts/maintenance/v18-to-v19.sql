-- Stop all v18 writers before running. Run as the schema owner in an isolated transaction:
-- psql -X -v ON_ERROR_STOP=1 -v target_schema=public -f scripts/maintenance/v18-to-v19.sql
\set ON_ERROR_STOP on
BEGIN;
\if :{?target_schema}
\else
    SELECT current_schema() AS target_schema \gset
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
SELECT count(*) = 1 AND bool_and(singleton IS TRUE AND version = 19) AS already_current
FROM schema_version \gset
\if :already_current
    COMMIT;
\else
DO $$ BEGIN
    IF (SELECT count(*) FROM schema_version) <> 1 OR NOT EXISTS (
        SELECT 1 FROM schema_version WHERE singleton IS TRUE AND version = 18
    ) THEN
        RAISE EXCEPTION 'Expected a single schema_version row with singleton = true and version = 18';
    END IF;
END $$;

LOCK TABLE agent_commits IN SHARE ROW EXCLUSIVE MODE;

-- Snapshot every agent's execution frontier before any payload update.
CREATE TEMP TABLE pg_temp.kodex_v19_frontier_before ON COMMIT DROP AS
SELECT a.agent_id, agent_history_frontier(a.agent_id) AS frontier
FROM agents a;

-- Validate legacy UpdatePlanArgs and strip todo steps, keeping only non-blank explanation if present.
CREATE FUNCTION pg_temp.kodex_v19_clean_plan_args(args jsonb) RETURNS jsonb
LANGUAGE plpgsql IMMUTABLE AS $$
DECLARE
    v_expl text;
BEGIN
    IF args IS NULL OR jsonb_typeof(args) <> 'object' THEN
        RAISE EXCEPTION 'Invalid plan arguments: expected JSON object, got %', COALESCE(jsonb_typeof(args), 'SQL NULL');
    END IF;
    IF NOT (args ? 'plan') OR jsonb_typeof(args->'plan') <> 'array' THEN
        RAISE EXCEPTION 'Invalid plan arguments: expected array field "plan"';
    END IF;
    IF args ? 'explanation' AND jsonb_typeof(args->'explanation') NOT IN ('string', 'null') THEN
        RAISE EXCEPTION 'Invalid plan arguments: field "explanation" must be string or null, got %',
            jsonb_typeof(args->'explanation');
    END IF;
    v_expl := CASE WHEN jsonb_typeof(args->'explanation') = 'string' THEN args->>'explanation' ELSE NULL END;
    IF v_expl IS NOT NULL AND v_expl ~ '[^[:space:]]' THEN
        RETURN jsonb_build_object('explanation', v_expl);
    END IF;
    RETURN '{}'::jsonb;
END;
$$;

-- M1: Strip todo and acp_native from ProgressNote while preserving message and system_notice.
CREATE FUNCTION pg_temp.kodex_v19_transform_progress_note(j jsonb) RETURNS jsonb
LANGUAGE plpgsql IMMUTABLE AS $$
BEGIN
    IF j IS NULL OR jsonb_typeof(j) <> 'object' THEN
        RAISE EXCEPTION 'Invalid ProgressNote payload: expected JSON object';
    END IF;
    IF NOT (j ? 'message') OR jsonb_typeof(j->'message') <> 'string' THEN
        RAISE EXCEPTION 'Invalid ProgressNote payload: expected string field "message"';
    END IF;
    IF j ? 'system_notice' AND jsonb_typeof(j->'system_notice') <> 'boolean' THEN
        RAISE EXCEPTION 'Invalid ProgressNote payload: field "system_notice" must be boolean';
    END IF;
    IF j ? 'todo' AND jsonb_typeof(j->'todo') NOT IN ('array', 'null') THEN
        RAISE EXCEPTION 'Invalid ProgressNote payload: field "todo" must be array or null';
    END IF;
    IF j ? 'acp_native' AND jsonb_typeof(j->'acp_native') NOT IN ('boolean', 'null') THEN
        RAISE EXCEPTION 'Invalid ProgressNote payload: field "acp_native" must be boolean or null';
    END IF;
    RETURN j - 'todo' - 'acp_native';
END;
$$;

-- M2: Convert PlanUpdate to plain ProgressNote using non-blank explanation verbatim or fixed neutral copy.
CREATE FUNCTION pg_temp.kodex_v19_transform_plan_update(j jsonb) RETURNS jsonb
LANGUAGE plpgsql IMMUTABLE AS $$
DECLARE
    v_clean jsonb;
BEGIN
    IF j IS NULL OR jsonb_typeof(j) <> 'object' THEN
        RAISE EXCEPTION 'Invalid PlanUpdate payload: expected JSON object';
    END IF;
    v_clean := pg_temp.kodex_v19_clean_plan_args(j->'arguments');
    RETURN jsonb_build_object(
        'type', 'IndexEvent.NoSteer.ProgressNote',
        'message', COALESCE(v_clean->>'explanation', 'Progress updated.')
    );
END;
$$;

-- M3: Convert LegacyPlanUpdate in ordinary history / Pruned / Repaired to FallbackJsonTool.
CREATE FUNCTION pg_temp.kodex_v19_transform_legacy_plan_update(j jsonb) RETURNS jsonb
LANGUAGE plpgsql IMMUTABLE AS $$
DECLARE
    v_clean_args jsonb;
    v_result jsonb;
    v_success boolean;
    v_result_text jsonb;
    v_out jsonb;
BEGIN
    IF j IS NULL OR jsonb_typeof(j) <> 'object' THEN
        RAISE EXCEPTION 'Invalid LegacyPlanUpdate payload: expected JSON object';
    END IF;
    IF NOT (j ? 'call_id') OR jsonb_typeof(j->'call_id') <> 'string' THEN
        RAISE EXCEPTION 'Invalid LegacyPlanUpdate payload: expected string field "call_id"';
    END IF;
    IF j ? 'item_id' AND jsonb_typeof(j->'item_id') NOT IN ('string', 'null') THEN
        RAISE EXCEPTION 'Invalid LegacyPlanUpdate payload: field "item_id" must be string or null';
    END IF;
    v_clean_args := pg_temp.kodex_v19_clean_plan_args(j->'arguments');
    IF NOT (j ? 'result') THEN
        v_success := TRUE;
        v_result_text := to_jsonb('Plan updated'::text);
    ELSE
        v_result := j->'result';
        IF v_result = '{"type":"success"}'::jsonb THEN
            v_success := TRUE;
            v_result_text := to_jsonb('Plan updated'::text);
        ELSIF jsonb_typeof(v_result) = 'object'
              AND v_result->>'type' = 'failure'
              AND v_result ? 'message'
              AND jsonb_typeof(v_result->'message') = 'string' THEN
            v_success := FALSE;
            v_result_text := v_result->'message';
        ELSE
            RAISE EXCEPTION 'Unrecognized LegacyPlanUpdate result shape: %', v_result::text;
        END IF;
    END IF;
    v_out := jsonb_build_object(
        'type', 'Work.CompletedTool.FallbackJsonTool',
        'call_id', j->'call_id',
        'name', 'update_plan',
        'arguments', v_clean_args,
        'result', v_result_text,
        'success', v_success
    );
    IF j ? 'item_id' AND j->'item_id' <> 'null'::jsonb THEN
        v_out := v_out || jsonb_build_object('item_id', j->'item_id');
    END IF;
    RETURN v_out;
END;
$$;

-- M4 helper: Convert one pending plan_update entry to invalid_tool_call while preserving all other entries.
CREATE FUNCTION pg_temp.kodex_v19_transform_pending_item(elem jsonb) RETURNS jsonb
LANGUAGE plpgsql IMMUTABLE AS $$
DECLARE
    v_clean_args jsonb;
    v_out jsonb;
BEGIN
    IF elem IS NULL OR jsonb_typeof(elem) <> 'object' THEN
        RETURN elem;
    END IF;
    IF elem->>'type' <> 'plan_update' THEN
        RETURN elem;
    END IF;
    IF NOT (elem ? 'call_id') OR jsonb_typeof(elem->'call_id') <> 'string' THEN
        RAISE EXCEPTION 'Invalid pending plan_update item: expected string field "call_id"';
    END IF;
    IF elem ? 'item_id' AND jsonb_typeof(elem->'item_id') NOT IN ('string', 'null') THEN
        RAISE EXCEPTION 'Invalid pending plan_update item: field "item_id" must be string or null';
    END IF;
    v_clean_args := pg_temp.kodex_v19_clean_plan_args(elem->'arguments');
    v_out := jsonb_build_object(
        'type', 'invalid_tool_call',
        'call_id', elem->'call_id',
        'invocation', jsonb_build_object(
            'type', 'function',
            'name', 'update_plan',
            'arguments', v_clean_args::text
        ),
        'message', 'This historical tool is no longer supported.'
    );
    IF elem ? 'item_id' AND elem->'item_id' <> 'null'::jsonb THEN
        v_out := v_out || jsonb_build_object('item_id', elem->'item_id');
    END IF;
    RETURN v_out;
END;
$$;

-- M5 helper: Transform retained_items element (NULL signals removal of LegacyPlanUpdate).
CREATE FUNCTION pg_temp.kodex_v19_transform_retained_item(elem jsonb) RETURNS jsonb
LANGUAGE plpgsql IMMUTABLE AS $$
DECLARE
    v_type text;
BEGIN
    IF elem IS NULL OR jsonb_typeof(elem) <> 'object' OR jsonb_typeof(elem->'type') <> 'string' THEN
        RAISE EXCEPTION 'Invalid retained_items element: expected JSON object with string "type"';
    END IF;
    v_type := elem->>'type';
    IF v_type = 'IndexEvent.NoSteer.ProgressNote' THEN
        RETURN pg_temp.kodex_v19_transform_progress_note(elem);
    ELSIF v_type = 'IndexEvent.NoSteer.PlanUpdate' THEN
        RETURN pg_temp.kodex_v19_transform_plan_update(elem);
    ELSIF v_type = 'Work.CompletedTool.LegacyPlanUpdate' THEN
        PERFORM pg_temp.kodex_v19_transform_legacy_plan_update(elem);
        RETURN NULL;
    END IF;
    RETURN elem;
END;
$$;

-- Recursive M1-M6 commit payload transformer.
CREATE FUNCTION pg_temp.kodex_v19_transform_commit(j jsonb) RETURNS jsonb
LANGUAGE plpgsql IMMUTABLE AS $$
DECLARE
    v_type text;
    v_new_array jsonb;
BEGIN
    IF j IS NULL OR jsonb_typeof(j) <> 'object' OR jsonb_typeof(j->'type') <> 'string' THEN
        RAISE EXCEPTION 'Invalid commit payload: expected JSON object with string "type"';
    END IF;
    v_type := j->>'type';
    IF v_type = 'IndexEvent.NoSteer.ProgressNote' THEN
        RETURN pg_temp.kodex_v19_transform_progress_note(j);
    ELSIF v_type = 'IndexEvent.NoSteer.PlanUpdate' THEN
        RETURN pg_temp.kodex_v19_transform_plan_update(j);
    ELSIF v_type = 'Work.CompletedTool.LegacyPlanUpdate' THEN
        RETURN pg_temp.kodex_v19_transform_legacy_plan_update(j);
    ELSIF v_type = 'Snapshot.PendingTools' THEN
        IF NOT (j ? 'items') OR jsonb_typeof(j->'items') <> 'array' THEN
            RAISE EXCEPTION 'Invalid Snapshot.PendingTools payload: expected array field "items"';
        END IF;
        IF NOT (j @> '{"items":[{"type":"plan_update"}]}'::jsonb) THEN
            RETURN j;
        END IF;
        SELECT COALESCE(
            jsonb_agg(pg_temp.kodex_v19_transform_pending_item(t.elem) ORDER BY t.ord),
            '[]'::jsonb
        )
        INTO v_new_array
        FROM jsonb_array_elements(j->'items') WITH ORDINALITY AS t(elem, ord);
        RETURN jsonb_set(j, '{items}', v_new_array, FALSE);
    ELSIF v_type IN ('CompactionPoint.Native', 'CompactionPoint.Summary', 'CompactionPoint.Handoff') THEN
        IF NOT (j ? 'retained_items') THEN
            RETURN j;
        END IF;
        IF jsonb_typeof(j->'retained_items') <> 'array' THEN
            RAISE EXCEPTION 'Invalid % payload: field "retained_items" must be array', v_type;
        END IF;
        SELECT COALESCE(
            jsonb_agg(s.mapped ORDER BY s.ord) FILTER (WHERE s.mapped IS NOT NULL),
            '[]'::jsonb
        )
        INTO v_new_array
        FROM (
            SELECT t.ord, pg_temp.kodex_v19_transform_retained_item(t.elem) AS mapped
            FROM jsonb_array_elements(j->'retained_items') WITH ORDINALITY AS t(elem, ord)
        ) s;
        RETURN jsonb_set(j, '{retained_items}', v_new_array, FALSE);
    ELSIF v_type IN ('CompactionPoint.Pruned', 'CompactionPoint.Repaired') THEN
        IF NOT (j ? 'items') OR jsonb_typeof(j->'items') <> 'array' THEN
            RAISE EXCEPTION 'Invalid % payload: expected array field "items"', v_type;
        END IF;
        SELECT COALESCE(
            jsonb_agg(pg_temp.kodex_v19_transform_commit(t.elem) ORDER BY t.ord),
            '[]'::jsonb
        )
        INTO v_new_array
        FROM jsonb_array_elements(j->'items') WITH ORDINALITY AS t(elem, ord);
        RETURN jsonb_set(j, '{items}', v_new_array, FALSE);
    END IF;
    RETURN j;
END;
$$;

-- Independent recursive residual detector covering M1-M6 across all nesting levels.
CREATE FUNCTION pg_temp.kodex_v19_has_residue(j jsonb, in_retained boolean DEFAULT FALSE) RETURNS boolean
LANGUAGE plpgsql IMMUTABLE AS $$
DECLARE
    v_type text;
BEGIN
    IF j IS NULL OR jsonb_typeof(j) <> 'object' THEN
        RETURN FALSE;
    END IF;
    v_type := COALESCE(j->>'type', '');
    IF v_type = 'IndexEvent.NoSteer.ProgressNote' THEN
        RETURN (j ? 'todo') OR (j ? 'acp_native');
    ELSIF v_type = 'IndexEvent.NoSteer.PlanUpdate' THEN
        RETURN TRUE;
    ELSIF v_type = 'Work.CompletedTool.LegacyPlanUpdate' THEN
        RETURN TRUE;
    ELSIF in_retained AND starts_with(v_type, 'Work.CompletedTool.') THEN
        RETURN TRUE;
    ELSIF v_type = 'Snapshot.PendingTools' THEN
        RETURN j @> '{"items":[{"type":"plan_update"}]}'::jsonb;
    ELSIF v_type IN ('CompactionPoint.Native', 'CompactionPoint.Summary', 'CompactionPoint.Handoff') THEN
        IF j ? 'retained_items' AND jsonb_typeof(j->'retained_items') = 'array' THEN
            RETURN EXISTS (
                SELECT 1
                FROM jsonb_array_elements(j->'retained_items') AS elem
                WHERE pg_temp.kodex_v19_has_residue(elem, TRUE)
            );
        END IF;
        RETURN FALSE;
    ELSIF v_type IN ('CompactionPoint.Pruned', 'CompactionPoint.Repaired') THEN
        IF j ? 'items' AND jsonb_typeof(j->'items') = 'array' THEN
            RETURN EXISTS (
                SELECT 1
                FROM jsonb_array_elements(j->'items') AS elem
                WHERE pg_temp.kodex_v19_has_residue(elem, FALSE)
            );
        END IF;
        RETURN FALSE;
    END IF;
    RETURN FALSE;
END;
$$;

-- Partition work by agent_id inside one transaction so each batch uses idx_agent_commits_agent_type_index
-- and keeps working memory bounded on multi-million-row installations.
DO $$
DECLARE
    v_agent_id integer;
    v_rows bigint;
    v_total_updated bigint := 0;
BEGIN
    FOR v_agent_id IN SELECT agent_id FROM agents ORDER BY agent_id LOOP
        WITH candidates AS (
            SELECT c.id,
                   pg_temp.kodex_v19_transform_commit(c.payload) AS new_payload
            FROM agent_commits c
            WHERE c.agent_id = v_agent_id
              AND (
                  (c.commit_type = 'IndexEvent.NoSteer' AND (
                      c.payload->>'type' = 'IndexEvent.NoSteer.PlanUpdate'
                      OR (
                          c.payload->>'type' = 'IndexEvent.NoSteer.ProgressNote'
                          AND (c.payload ? 'todo' OR c.payload ? 'acp_native')
                      )
                  ))
                  OR (c.commit_type = 'Work.CompletedTool' AND c.payload->>'type' = 'Work.CompletedTool.LegacyPlanUpdate')
                  OR (c.commit_type = 'Snapshot.PendingTools' AND c.payload @> '{"items":[{"type":"plan_update"}]}'::jsonb)
                  OR (c.commit_type = 'CompactionPoint')
              )
        )
        UPDATE agent_commits c
        SET payload = r.new_payload
        FROM candidates r
        WHERE c.id = r.id
          AND c.payload IS DISTINCT FROM r.new_payload;
        GET DIAGNOSTICS v_rows = ROW_COUNT;
        v_total_updated := v_total_updated + v_rows;
    END LOOP;
    RAISE NOTICE 'v18-to-v19 updated % agent_commits rows', v_total_updated;
END $$;

-- Assert zero residual M1-M6 payloads across the entire table.
DO $$
DECLARE
    v_agent_id integer;
    v_bad record;
BEGIN
    FOR v_agent_id IN SELECT agent_id FROM agents ORDER BY agent_id LOOP
        SELECT c.id, c.agent_id, c.commit_index, c.part_index, c.commit_type, c.payload->>'type' AS leaf
        INTO v_bad
        FROM agent_commits c
        WHERE c.agent_id = v_agent_id
          AND c.commit_type IN ('IndexEvent.NoSteer', 'Work.CompletedTool', 'Snapshot.PendingTools', 'CompactionPoint')
          AND (
              (c.commit_type = 'IndexEvent.NoSteer' AND (
                  c.payload->>'type' = 'IndexEvent.NoSteer.PlanUpdate'
                  OR (
                      c.payload->>'type' = 'IndexEvent.NoSteer.ProgressNote'
                      AND (c.payload ? 'todo' OR c.payload ? 'acp_native')
                  )
              ))
              OR (c.commit_type = 'Work.CompletedTool' AND c.payload->>'type' = 'Work.CompletedTool.LegacyPlanUpdate')
              OR (c.commit_type = 'Snapshot.PendingTools' AND c.payload @> '{"items":[{"type":"plan_update"}]}'::jsonb)
              OR (c.commit_type = 'CompactionPoint' AND pg_temp.kodex_v19_has_residue(c.payload, FALSE))
          )
        LIMIT 1;
        IF FOUND THEN
            RAISE EXCEPTION 'v18-to-v19 residual legacy payload at id=% agent=% (%:%) type=% leaf=%',
                v_bad.id, v_bad.agent_id, v_bad.commit_index, v_bad.part_index, v_bad.commit_type, v_bad.leaf;
        END IF;
    END LOOP;
END $$;

-- Assert agent_history_frontier is completely unchanged for every agent.
DO $$
DECLARE
    v_drift record;
BEGIN
    SELECT b.agent_id, b.frontier AS before_frontier, agent_history_frontier(b.agent_id) AS after_frontier
    INTO v_drift
    FROM pg_temp.kodex_v19_frontier_before b
    WHERE agent_history_frontier(b.agent_id) IS DISTINCT FROM b.frontier
    LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'v18-to-v19 agent_history_frontier drift for agent %: before=% after=%',
            v_drift.agent_id, v_drift.before_frontier, v_drift.after_frontier;
    END IF;
END $$;

DROP FUNCTION pg_temp.kodex_v19_has_residue(jsonb, boolean);
DROP FUNCTION pg_temp.kodex_v19_transform_commit(jsonb);
DROP FUNCTION pg_temp.kodex_v19_transform_retained_item(jsonb);
DROP FUNCTION pg_temp.kodex_v19_transform_pending_item(jsonb);
DROP FUNCTION pg_temp.kodex_v19_transform_legacy_plan_update(jsonb);
DROP FUNCTION pg_temp.kodex_v19_transform_plan_update(jsonb);
DROP FUNCTION pg_temp.kodex_v19_transform_progress_note(jsonb);
DROP FUNCTION pg_temp.kodex_v19_clean_plan_args(jsonb);

UPDATE schema_version SET version = 19 WHERE singleton IS TRUE AND version = 18;
COMMIT;
\endif
