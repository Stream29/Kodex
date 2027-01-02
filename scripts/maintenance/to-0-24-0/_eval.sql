-- ============================================================================
-- Kodex v0.24.0 Rolling Migration Shared Helper: _eval.sql (PostgreSQL 17)
-- ============================================================================
-- Session-scoped `pg_temp` §5 historical-equivalence & sparse-patch engine
-- (RL33 §§2-10 + R5 M3/M4 + V0240M38 §§3, 5, 6).
--
-- Reused by:
--   - expand.sql   (base scan by agent_id keyset + online dirty catch-up)
--   - upgrade.sql  (S0 final dirty drain + orphan/blocker/budget verification)
--   - switch.sql / clean.sql (Part 2 readiness/re-audit reuse)
--
-- Guarantees:
--   - NEVER mutates `agents`, `agent_commits`, `schedules`, or any business table.
--   - Writes ONLY into the Expand private tables (`kodex_v24_commit_patch`,
--     `kodex_v24_agent_coverage`, `kodex_v24_blocker`).
--   - Zero persistent non-trigger functions created in target schema.
--   - Single-pass per-agent evaluation (no quadratic prefix rescanning).
--   - Enforces `is_public_agent_commit` parity (any publicity flip, including
--     private Continuation.Gemini -> public Continuation.Invalid, records a
--     `publicity_flip` blocker instead of writing an illegal patch).
-- ============================================================================

-- Unified leaf-payload transformer shared by nested CompactionPoint.Window active
-- leaves (P1-05) AND top-level Log.ProviderRequest / Log.Other commits (P1-06).
-- Never silently drops independent observation fields or non-pure attempt=0 retries.
CREATE OR REPLACE FUNCTION pg_temp.kodex_v24_transform_leaf_payload(
    p_commit_type TEXT,
    p_payload JSONB,
    p_is_nested BOOLEAN
)
RETURNS TABLE (
    new_payload JSONB,
    blocker_kind TEXT,
    blocker_detail TEXT
)
LANGUAGE plpgsql
IMMUTABLE
SET search_path = pg_catalog, pg_temp
AS $fn$
DECLARE
    v_pt TEXT;
    v_d JSONB;
    v_r JSONB;
    v_r1 JSONB;
    v_oc TEXT;
    v_rs TEXT;
    v_strip_reason BOOLEAN;
    v_is_obs BOOLEAN;
BEGIN
    IF p_payload IS NULL OR pg_catalog.jsonb_typeof(p_payload) IS DISTINCT FROM 'object'
       OR pg_catalog.jsonb_typeof(p_payload->'type') IS DISTINCT FROM 'string' THEN
        RETURN QUERY SELECT NULL::jsonb, 'payload_malformed'::text, 'non_object_or_missing_type'::text;
        RETURN;
    END IF;

    v_pt := p_payload->>'type';

    -- Pre-existing target markers are forbidden in legacy source history (top-level or nested).
    IF v_pt = 'Log.Other.MigrationMarker'
       OR (v_pt IN ('Log.ProviderRequest.Response', 'Log.Other.ResponsesObservation')
           AND coalesce(p_payload#>>'{diagnostics,responses,outcome}', '') IN ('HistoricalObservation', 'Gemini:HistoricalObservation')) THEN
        RETURN QUERY SELECT NULL::jsonb, 'preexisting_rl33_marker'::text,
            pg_catalog.format('nested=%s type=%s outcome=%s', p_is_nested, v_pt, coalesce(p_payload#>>'{diagnostics,responses,outcome}', '<null>'));
        RETURN;
    END IF;

    -- Nested-only CompactionPoint / Continuation / PendingTools / AskUser handling.
    IF p_is_nested THEN
        IF pg_catalog.starts_with(v_pt, 'CompactionPoint') THEN
            RETURN QUERY SELECT NULL::jsonb, 'compaction_malformed'::text, 'unexpected_nested_cp:' || v_pt;
            RETURN;
        END IF;

        IF pg_catalog.starts_with(v_pt, 'Continuation') THEN
            IF v_pt = 'Continuation.Responses' THEN
                RETURN QUERY SELECT '{"type":"Continuation.Invalid","reason":"legacy_responses_retired"}'::jsonb, NULL::text, NULL::text;
                RETURN;
            ELSIF v_pt = 'Continuation.Acp' THEN
                RETURN QUERY SELECT '{"type":"Continuation.Invalid","reason":"legacy_acp_retired"}'::jsonb, NULL::text, NULL::text;
                RETURN;
            ELSIF v_pt = 'Continuation.Invalid' THEN
                IF EXISTS (SELECT 1 FROM pg_catalog.jsonb_object_keys(p_payload) k WHERE k NOT IN ('type','reason','historyUpperBound')) THEN
                    RETURN QUERY SELECT NULL::jsonb, 'nested_continuation_invalid'::text, 'unknown_key_on_invalid';
                    RETURN;
                END IF;
                RETURN QUERY SELECT (CASE WHEN p_payload ? 'historyUpperBound' THEN p_payload - 'historyUpperBound' ELSE p_payload END), NULL::text, NULL::text;
                RETURN;
            ELSIF v_pt = 'Continuation.Gemini' THEN
                IF EXISTS (SELECT 1 FROM pg_catalog.jsonb_object_keys(p_payload) k WHERE k NOT IN ('type','interactionId','scope','historyDigest'))
                   OR coalesce(p_payload->>'interactionId', '') !~ '[^[:space:]]'
                   OR coalesce(p_payload->>'scope', '') !~ '[^[:space:]]'
                   OR coalesce(p_payload->>'historyDigest', '') !~ '[^[:space:]]' THEN
                    RETURN QUERY SELECT NULL::jsonb, 'nested_continuation_invalid'::text, 'malformed_nested_gemini';
                    RETURN;
                END IF;
                -- A Gemini cursor nested inside a CompactionPoint can never be strictly after the checkpoint.
                RETURN QUERY SELECT '{"type":"Continuation.Invalid","reason":"legacy_gemini_invalidated"}'::jsonb, NULL::text, NULL::text;
                RETURN;
            ELSE
                RETURN QUERY SELECT NULL::jsonb, 'nested_continuation_invalid'::text, 'unknown_type:' || v_pt;
                RETURN;
            END IF;
        END IF;

        IF v_pt = 'Snapshot.PendingTools' THEN
            IF pg_catalog.jsonb_typeof(p_payload->'items') IS DISTINCT FROM 'array'
               OR EXISTS (
                   SELECT 1 FROM pg_catalog.jsonb_array_elements(p_payload->'items') AS pi(x)
                   WHERE (pi.x ?| ARRAY['immediateOutcome', 'outcomeFrozen'])
                      OR (pi.x->>'type' = 'spawn_terminal' AND pi.x->>'terminal_id' IS NOT NULL
                          AND (pi.x->>'started_at' IS NULL
                               OR CASE WHEN pi.x->>'started_at' ~ '^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(\.[0-9]{1,9})?(Z|[+-][0-9]{2}:[0-9]{2})$'
                                       THEN NOT pg_catalog.isfinite((pi.x->>'started_at')::timestamptz) ELSE TRUE END))
               ) THEN
                RETURN QUERY SELECT NULL::jsonb, 'nested_pending_tools_incompatible'::text, 'nested_pending_tools_requires_manual_reconcile';
                RETURN;
            END IF;
            RETURN QUERY SELECT p_payload, NULL::text, NULL::text;
            RETURN;
        END IF;

        IF v_pt = 'Snapshot.AskUser' THEN
            IF pg_catalog.jsonb_typeof(p_payload->'entries') IS DISTINCT FROM 'array'
               OR EXISTS (
                   SELECT 1 FROM pg_catalog.jsonb_array_elements(p_payload->'entries') AS ae(x)
                   WHERE ae.x#>>'{source,type}' = 'acp_native'
                     AND (ae.x->'answer' IS NULL OR pg_catalog.jsonb_typeof(ae.x->'answer') = 'null')
               ) THEN
                RETURN QUERY SELECT NULL::jsonb, 'nested_acp_native_ask_unsupported'::text, 'unanswered_acp_native_inside_window';
                RETURN;
            END IF;
            RETURN QUERY SELECT p_payload, NULL::text, NULL::text;
            RETURN;
        END IF;

        IF pg_catalog.starts_with(v_pt, 'Log.ProviderRequest')
           AND v_pt NOT IN ('Log.ProviderRequest.Usage', 'Log.ProviderRequest.Response') THEN
            RETURN QUERY SELECT NULL::jsonb, 'log_diagnostics_invalid'::text, 'unknown_nested_provider_req:' || v_pt;
            RETURN;
        END IF;
        IF pg_catalog.starts_with(v_pt, 'Log.Other')
           AND v_pt NOT IN ('Log.Other.ResponsesObservation','Log.Other.Retry','Log.Other.GeminiModelSteps','Log.Other.SwitchEvidence','Log.Other.LegacyToolArchive') THEN
            RETURN QUERY SELECT NULL::jsonb, 'log_diagnostics_invalid'::text, 'unknown_nested_log_other:' || v_pt;
            RETURN;
        END IF;
    END IF;

    -- Log.Other.Retry (both top-level and nested): strict P1-06 pure-reset proof for attempt=0.
    IF v_pt = 'Log.Other.Retry' THEN
        IF pg_catalog.jsonb_typeof(p_payload->'attempt') IS DISTINCT FROM 'number'
           OR (p_payload->>'attempt') !~ '^(0|[1-9][0-9]{0,9})$'
           OR pg_catalog.jsonb_typeof(p_payload->'message') IS DISTINCT FROM 'string' THEN
            RETURN QUERY SELECT NULL::jsonb, 'log_diagnostics_invalid'::text, 'malformed_retry';
            RETURN;
        END IF;
        IF p_payload->'attempt' = '0'::jsonb THEN
            IF pg_temp.kodex_v24_is_pure_reset_retry(p_payload) THEN
                RETURN QUERY SELECT '{"type":"Log.Other.MigrationMarker"}'::jsonb, NULL::text, NULL::text;
                RETURN;
            END IF;
            RETURN QUERY SELECT NULL::jsonb, 'retry_attempt_zero_not_pure_reset'::text,
                pg_catalog.format('nested=%s msg_len=%s has_scope=%s',
                    p_is_nested, pg_catalog.octet_length(p_payload->>'message'), p_payload ? 'recovery_scope');
            RETURN;
        END IF;
        RETURN QUERY SELECT (CASE WHEN p_payload ? 'recovery_scope' THEN p_payload - 'recovery_scope' ELSE p_payload END), NULL::text, NULL::text;
        RETURN;
    END IF;

    -- Log.ProviderRequest.Response & Log.Other.ResponsesObservation (both top-level and nested).
    IF v_pt IN ('Log.ProviderRequest.Response', 'Log.Other.ResponsesObservation') THEN
        v_is_obs := (v_pt = 'Log.Other.ResponsesObservation');
        v_d := p_payload->'diagnostics';
        IF v_is_obs AND (v_d IS NULL OR pg_catalog.jsonb_typeof(v_d) IS DISTINCT FROM 'object') THEN
            RETURN QUERY SELECT NULL::jsonb, 'log_diagnostics_invalid'::text, 'obs_missing_or_non_object_diagnostics';
            RETURN;
        END IF;
        IF NOT v_is_obs AND v_d IS NOT NULL AND pg_catalog.jsonb_typeof(v_d) NOT IN ('null', 'object') THEN
            RETURN QUERY SELECT NULL::jsonb, 'log_diagnostics_invalid'::text, 'response_non_object_diagnostics';
            RETURN;
        END IF;

        v_r := CASE WHEN v_d IS NOT NULL AND pg_catalog.jsonb_typeof(v_d) = 'object' THEN v_d->'responses' END;
        IF v_r IS NOT NULL AND pg_catalog.jsonb_typeof(v_r) NOT IN ('null', 'object') THEN
            RETURN QUERY SELECT NULL::jsonb, 'log_diagnostics_invalid'::text, 'diagnostics_responses_not_object';
            RETURN;
        END IF;

        IF v_r IS NOT NULL AND pg_catalog.jsonb_typeof(v_r) = 'object' THEN
            v_oc := v_r->>'outcome';
            v_rs := v_r->>'reason';
            IF pg_catalog.jsonb_typeof(v_r->'attempts') IS DISTINCT FROM 'array'
               OR coalesce(v_oc, '') NOT IN (
                   'Success','Gemini:Success','Rejected','Gemini:Rejected','Failure','Failed','Cancelled','HttpError','TransportError','StreamError','ResponseError',
                   'Gemini:Failure','Gemini:Failed','Gemini:Cancelled','Gemini:HttpError','Gemini:TransportError','Gemini:StreamError','Gemini:ResponseError',
                   'DispatchPending','OutcomeUnconfirmed','TransientFailure','Gemini:DispatchPending','Gemini:TransientFailure','Gemini:OutcomeUnconfirmed'
               ) THEN
                RETURN QUERY SELECT NULL::jsonb, 'log_diagnostics_invalid'::text,
                    pg_catalog.format('nested=%s type=%s outcome=%s', p_is_nested, v_pt, coalesce(v_oc, '<null>'));
                RETURN;
            END IF;
        END IF;

        -- Positive empty-observation proof (P1-06): downgrade ONLY when zero independent info exists.
        IF v_is_obs AND pg_temp.kodex_v24_is_empty_observation(p_payload) THEN
            RETURN QUERY SELECT '{"type":"Log.Other.MigrationMarker"}'::jsonb, NULL::text, NULL::text;
            RETURN;
        END IF;

        -- If ResponsesObservation has no responses object and no known non-null TokenCountDiagnostics
        -- field, it carries only unrecognized extension keys -> block before S1 instead of silent loss.
        IF v_is_obs AND (v_r IS NULL OR pg_catalog.jsonb_typeof(v_r) IS DISTINCT FROM 'object') THEN
            IF NOT EXISTS (
                SELECT 1 FROM pg_catalog.jsonb_each(v_d) AS kv(k, v)
                WHERE kv.k IN (
                    'turn_id', 'window_id', 'requested_model', 'requested_reasoning_effort',
                    'requested_service_tier', 'response_id', 'request_id', 'model', 'service_tier',
                    'turn_state_sent', 'turn_state_received', 'turn_state_adopted', 'reasoning_removals'
                ) AND pg_catalog.jsonb_typeof(kv.v) IS DISTINCT FROM 'null'
            ) THEN
                RETURN QUERY SELECT NULL::jsonb, 'obs_unrecognized_extension_only'::text,
                    pg_catalog.format('nested=%s keys_present_without_known_fields', p_is_nested);
                RETURN;
            END IF;
            RETURN QUERY SELECT p_payload, NULL::text, NULL::text;
            RETURN;
        END IF;

        IF v_r IS NULL OR pg_catalog.jsonb_typeof(v_r) IS DISTINCT FROM 'object' THEN
            RETURN QUERY SELECT p_payload, NULL::text, NULL::text;
            RETURN;
        END IF;

        v_r1 := CASE
            WHEN v_oc IN ('DispatchPending','OutcomeUnconfirmed','TransientFailure')
                THEN pg_catalog.jsonb_set(v_r, '{outcome}', '"HistoricalObservation"'::jsonb, true)
            WHEN v_oc IN ('Gemini:DispatchPending','Gemini:TransientFailure','Gemini:OutcomeUnconfirmed')
                THEN pg_catalog.jsonb_set(v_r, '{outcome}', '"Gemini:HistoricalObservation"'::jsonb, true)
            ELSE v_r
        END;
        v_strip_reason := (
            v_rs IS NOT NULL AND (
                pg_catalog.starts_with(v_rs, 'D2:')
                OR v_rs IN ('Gemini:store=false', 'Gemini:store=true')
                OR (v_oc IN ('DispatchPending','OutcomeUnconfirmed','TransientFailure','Gemini:DispatchPending','Gemini:TransientFailure','Gemini:OutcomeUnconfirmed')
                    AND v_rs IN ('Preempted', 'DispatchPending', 'OutcomeUnconfirmed'))
            )
        );
        IF v_strip_reason THEN
            v_r1 := v_r1 - 'reason';
        END IF;
        IF v_r1 IS DISTINCT FROM v_r THEN
            RETURN QUERY SELECT pg_catalog.jsonb_set(p_payload, '{diagnostics,responses}', v_r1, true), NULL::text, NULL::text;
        ELSE
            RETURN QUERY SELECT p_payload, NULL::text, NULL::text;
        END IF;
        RETURN;
    END IF;

    -- P1-05: closed target AgentCommit subtype whitelist (zero default passthrough for unknown leaves).
    IF p_is_nested THEN
        IF NOT pg_temp.kodex_v24_is_valid_target_commit_leaf(NULL, v_pt, TRUE) THEN
            RETURN QUERY SELECT NULL::jsonb, 'unknown_type'::text, 'unknown_nested_leaf:' || v_pt;
            RETURN;
        END IF;
    ELSE
        IF NOT pg_temp.kodex_v24_is_valid_target_commit_leaf(p_commit_type, v_pt, FALSE) THEN
            RETURN QUERY SELECT NULL::jsonb, 'unknown_type'::text,
                pg_catalog.format('unknown_commit_leaf:%s:%s', coalesce(p_commit_type, '<null>'), v_pt);
            RETURN;
        END IF;
    END IF;

    RETURN QUERY SELECT p_payload, NULL::text, NULL::text;
END
$fn$;

CREATE OR REPLACE FUNCTION pg_temp.kodex_v24_eval_agents(
    p_schema TEXT,
    p_agent_ids INTEGER[],
    p_pos_sha TEXT,
    p_remaining_bytes BIGINT,
    p_max_bytes BIGINT
)
RETURNS TABLE (
    evaluated_agents INTEGER,
    deleted_agents INTEGER,
    patches_written BIGINT,
    blockers_written BIGINT,
    scanned_bytes BIGINT
)
LANGUAGE plpgsql
SET search_path = pg_catalog, pg_temp
AS $fn$
DECLARE
    v_q TEXT := pg_catalog.quote_ident(p_schema);
    v_live_cnt INTEGER := 0;
    v_dead_cnt INTEGER := 0;
    v_patch_cnt BIGINT := 0;
    v_block_cnt BIGINT := 0;
    v_scanned_bytes BIGINT := 0;
    v_is_legacy_41a BOOLEAN := (p_pos_sha = '41a89af549531f6576dc68387bad3f130fe282e2ba3ab1ce6342869804fad52b');
BEGIN
    IF p_agent_ids IS NULL OR coalesce(pg_catalog.array_length(p_agent_ids, 1), 0) = 0 THEN
        RETURN QUERY SELECT 0, 0, 0::bigint, 0::bigint, 0::bigint;
        RETURN;
    END IF;
    IF p_max_bytes IS NULL OR p_remaining_bytes IS NULL OR p_max_bytes < 0 OR p_remaining_bytes < 0 THEN
        RAISE EXCEPTION 'kodex_v24_eval_agents requires non-null non-negative remaining/max byte budgets (remaining=%, max=%).',
            p_remaining_bytes, p_max_bytes;
    END IF;

    DROP TABLE IF EXISTS pg_temp._v24_batch_all;
    DROP TABLE IF EXISTS pg_temp._v24_live;
    DROP TABLE IF EXISTS pg_temp._v24_batch_commits;
    DROP TABLE IF EXISTS pg_temp._v24_tree;
    DROP TABLE IF EXISTS pg_temp._v24_hist;
    DROP TABLE IF EXISTS pg_temp._v24_stage_patch;
    DROP TABLE IF EXISTS pg_temp._v24_stage_block;
    DROP TABLE IF EXISTS pg_temp._v24_cp_exp;
    DROP TABLE IF EXISTS pg_temp._v24_cp_leaves;
    DROP TABLE IF EXISTS pg_temp._v24_latest_ask;
    DROP TABLE IF EXISTS pg_temp._v24_pending_acp;
    DROP TABLE IF EXISTS pg_temp._v24_pend_snaps;
    DROP TABLE IF EXISTS pg_temp._v24_term_items;
    DROP TABLE IF EXISTS pg_temp._v24_term_runs;

    CREATE TEMP TABLE _v24_batch_all (agent_id INTEGER PRIMARY KEY) ON COMMIT DROP;
    INSERT INTO pg_temp._v24_batch_all (agent_id)
    SELECT DISTINCT u.aid FROM pg_catalog.unnest(p_agent_ids) AS u(aid) WHERE u.aid IS NOT NULL AND u.aid >= 0;

    -- Clear prior private state for every agent in this batch (covers deleted & recomputed agents).
    EXECUTE pg_catalog.format('DELETE FROM %1$s.kodex_v24_commit_patch p USING pg_temp._v24_batch_all b WHERE p.agent_id = b.agent_id', v_q);
    EXECUTE pg_catalog.format('DELETE FROM %1$s.kodex_v24_agent_coverage c USING pg_temp._v24_batch_all b WHERE c.agent_id = b.agent_id', v_q);
    EXECUTE pg_catalog.format('DELETE FROM %1$s.kodex_v24_blocker k USING pg_temp._v24_batch_all b WHERE k.agent_id = b.agent_id', v_q);

    CREATE TEMP TABLE _v24_live (
        agent_id INTEGER PRIMARY KEY,
        parent_agent_id INTEGER,
        session_type TEXT NOT NULL,
        tenant_id TEXT NOT NULL,
        owner_user_id TEXT NOT NULL,
        archived_at TIMESTAMPTZ,
        revert_clock BIGINT NOT NULL,
        cwd_environment TEXT NOT NULL,
        cwd_path TEXT NOT NULL,
        provider_config JSONB NOT NULL,
        catalog_frontier TEXT
    ) ON COMMIT DROP;

    EXECUTE pg_catalog.format($sql$
        INSERT INTO pg_temp._v24_live
        SELECT a.agent_id, a.parent_agent_id, a.session_type, a.tenant_id, a.owner_user_id,
               a.archived_at, a.revert_clock, a.cwd_environment, a.cwd_path, a.provider_config, a.catalog_frontier
        FROM %1$s.agents a
        JOIN pg_temp._v24_batch_all b ON b.agent_id = a.agent_id
    $sql$, v_q);

    SELECT count(*)::integer INTO v_live_cnt FROM pg_temp._v24_live;
    SELECT count(*)::integer INTO v_dead_cnt
    FROM pg_temp._v24_batch_all b
    WHERE NOT EXISTS (SELECT 1 FROM pg_temp._v24_live l WHERE l.agent_id = b.agent_id);

    IF v_live_cnt = 0 THEN
        RETURN QUERY SELECT 0, v_dead_cnt, 0::bigint, 0::bigint, 0::bigint;
        RETURN;
    END IF;

    -- P2-B: materialize the exact fixed batch input snapshot from agent_commits ONCE,
    -- measure scanned_bytes directly over _v24_batch_commits, enforce hard budgets BEFORE
    -- evaluating, and drive ALL Steps 2..10 strictly from _v24_batch_commits (zero unbilled RC reads).
    CREATE TEMP TABLE _v24_batch_commits (
        id BIGINT PRIMARY KEY,
        agent_id INTEGER NOT NULL,
        commit_index BIGINT NOT NULL,
        part_index INTEGER NOT NULL,
        commit_type TEXT NOT NULL,
        created_at TIMESTAMPTZ NOT NULL,
        payload JSONB NOT NULL,
        source_event_id TEXT COLLATE "C"
    ) ON COMMIT DROP;

    EXECUTE pg_catalog.format($sql$
        INSERT INTO pg_temp._v24_batch_commits (
            id, agent_id, commit_index, part_index, commit_type, created_at, payload, source_event_id
        )
        SELECT c.id, c.agent_id, c.commit_index, c.part_index, c.commit_type, c.created_at, c.payload, c.source_event_id
        FROM %1$s.agent_commits c
        JOIN pg_temp._v24_live l ON l.agent_id = c.agent_id
    $sql$, v_q);

    CREATE INDEX ON pg_temp._v24_batch_commits (agent_id, commit_index DESC, part_index DESC);
    CREATE INDEX ON pg_temp._v24_batch_commits (agent_id, commit_type, commit_index DESC, part_index DESC);

    SELECT coalesce(sum(pg_catalog.octet_length(c.payload::text)::bigint), 0::bigint)
    INTO STRICT v_scanned_bytes
    FROM pg_temp._v24_batch_commits c;

    IF v_scanned_bytes > p_max_bytes THEN
        RAISE EXCEPTION 'E_BUDGET_TOO_SMALL_LOCK_TICKET: materialized batch commits (% agents, % bytes) exceed signed expand_max_bytes=%; transaction rolled back.',
            v_live_cnt, v_scanned_bytes, p_max_bytes;
    END IF;
    IF v_scanned_bytes > p_remaining_bytes THEN
        RAISE EXCEPTION 'E_BUDGET_EXCEEDED_LOCK_TICKET: materialized batch commits (% agents, % bytes) exceed remaining expand_max_bytes=% (max=%); transaction rolled back; stop ticket, confirm quiescence, and authorize continuation.',
            v_live_cnt, v_scanned_bytes, p_remaining_bytes, p_max_bytes;
    END IF;

    CREATE TEMP TABLE _v24_stage_block (
        agent_id INTEGER NOT NULL,
        blocker_kind TEXT NOT NULL,
        commit_id BIGINT NOT NULL,
        detail TEXT NOT NULL,
        PRIMARY KEY (agent_id, blocker_kind, commit_id)
    ) ON COMMIT DROP;

    CREATE TEMP TABLE _v24_stage_patch (
        commit_id BIGINT PRIMARY KEY,
        agent_id INTEGER NOT NULL,
        commit_index BIGINT NOT NULL,
        part_index INTEGER NOT NULL,
        commit_type TEXT NOT NULL,
        rewrite_kind TEXT NOT NULL,
        old_payload JSONB NOT NULL,
        new_payload JSONB NOT NULL,
        source_revert_clock BIGINT NOT NULL
    ) ON COMMIT DROP;

    -- ------------------------------------------------------------------------
    -- 1. Tree resolution (root_agent_id, child_count, cycle/ownership/session checks)
    -- ------------------------------------------------------------------------
    CREATE TEMP TABLE _v24_tree (
        agent_id INTEGER PRIMARY KEY,
        root_agent_id INTEGER,
        child_count BIGINT NOT NULL,
        tree_bad BOOLEAN NOT NULL,
        bad_detail TEXT
    ) ON COMMIT DROP;

    EXECUTE pg_catalog.format($sql$
        WITH RECURSIVE up(start_id, cur_id, parent_id, tenant_id, owner_user_id, depth) AS (
            SELECT l.agent_id, l.agent_id, l.parent_agent_id, l.tenant_id, l.owner_user_id, 0
            FROM pg_temp._v24_live l
            UNION ALL
            SELECT u.start_id, p.agent_id, p.parent_agent_id, p.tenant_id, p.owner_user_id, u.depth + 1
            FROM up u
            JOIN %1$s.agents p ON p.agent_id = u.parent_id
            WHERE u.parent_id IS NOT NULL AND u.depth < 1024
        ) CYCLE cur_id SET is_cycle USING path,
        agg AS (
            SELECT start_id AS agent_id,
                   bool_or(is_cycle) AS has_cycle,
                   max(depth) AS max_depth,
                   count(*) FILTER (WHERE NOT is_cycle AND parent_id IS NULL)::integer AS root_cnt,
                   min(cur_id) FILTER (WHERE NOT is_cycle AND parent_id IS NULL) AS root_id,
                   bool_or(tenant_id IS DISTINCT FROM (SELECT l.tenant_id FROM pg_temp._v24_live l WHERE l.agent_id = up.start_id)
                        OR owner_user_id IS DISTINCT FROM (SELECT l.owner_user_id FROM pg_temp._v24_live l WHERE l.agent_id = up.start_id)) AS cross_owner
            FROM up
            GROUP BY start_id
        ),
        dc AS (
            SELECT c.parent_agent_id AS agent_id, count(*)::bigint AS cnt
            FROM %1$s.agents c
            JOIN pg_temp._v24_live l ON l.agent_id = c.parent_agent_id
            GROUP BY c.parent_agent_id
        )
        INSERT INTO pg_temp._v24_tree (agent_id, root_agent_id, child_count, tree_bad, bad_detail)
        SELECT l.agent_id,
               coalesce(g.root_id, l.agent_id),
               coalesce(dc.cnt, 0::bigint),
               coalesce(
                   coalesce(g.has_cycle, true) OR coalesce(g.max_depth >= 1024, true) OR coalesce(g.root_cnt <> 1, true) OR coalesce(g.cross_owner, true)
                   OR (l.parent_agent_id IS NOT NULL AND l.parent_agent_id = l.agent_id)
                   OR (l.parent_agent_id IS NULL AND g.root_id IS DISTINCT FROM l.agent_id)
                   OR (l.parent_agent_id IS NOT NULL AND g.root_id IS NOT DISTINCT FROM l.agent_id)
                   OR l.session_type NOT IN ('Subagent', 'Root.Active', 'Root.Scheduled', 'Root.Archived')
                   OR ((l.session_type = 'Subagent') IS DISTINCT FROM (l.parent_agent_id IS NOT NULL))
                   OR ((l.session_type = 'Root.Archived') IS DISTINCT FROM (l.archived_at IS NOT NULL))
               , true) AS tree_bad,
               pg_catalog.format('cycle=%%s depth=%%s roots=%%s cross_own=%%s stype=%%s',
                   g.has_cycle, g.max_depth, g.root_cnt, g.cross_owner, l.session_type)
        FROM pg_temp._v24_live l
        JOIN agg g ON g.agent_id = l.agent_id
        LEFT JOIN dc ON dc.agent_id = l.agent_id
    $sql$, v_q);

    INSERT INTO pg_temp._v24_stage_block (agent_id, blocker_kind, commit_id, detail)
    SELECT t.agent_id, 'tree_invalid', 0::bigint, t.bad_detail
    FROM pg_temp._v24_tree t
    WHERE t.tree_bad;

    -- ------------------------------------------------------------------------
    -- 2. Pre-existing RL33 markers & legacy 41a89af5 transparent CP check
    -- ------------------------------------------------------------------------
    INSERT INTO pg_temp._v24_stage_block (agent_id, blocker_kind, commit_id, detail)
    SELECT c.agent_id, 'preexisting_rl33_marker', c.id,
           pg_catalog.format('commit_type=%s ptype=%s outcome=%s',
               c.commit_type, coalesce(c.payload->>'type','<null>'),
               coalesce(c.payload#>>'{diagnostics,responses,outcome}','<null>'))
    FROM pg_temp._v24_batch_commits c
    WHERE (c.commit_type = 'CompactionPoint' AND c.payload->>'type' = 'CompactionPoint.Window')
       OR (c.commit_type = 'Log.Other' AND c.payload->>'type' = 'Log.Other.MigrationMarker')
       OR (c.commit_type IN ('Log.Other', 'Log.ProviderRequest')
           AND c.payload#>>'{diagnostics,responses,outcome}' IN ('HistoricalObservation', 'Gemini:HistoricalObservation'))
    ON CONFLICT DO NOTHING;

    IF v_is_legacy_41a THEN
        INSERT INTO pg_temp._v24_stage_block (agent_id, blocker_kind, commit_id, detail)
        SELECT c.agent_id, 'legacy_pos_transparent_cp', c.id,
               pg_catalog.format('41a89af5 position fn forbids transparent %s at idx=%s',
                   c.payload->>'type', c.commit_index)
        FROM pg_temp._v24_batch_commits c
        WHERE c.commit_type = 'CompactionPoint'
          AND c.payload->>'type' IN ('CompactionPoint.Pruned', 'CompactionPoint.Repaired', 'CompactionPoint.Handoff')
        ON CONFLICT DO NOTHING;
    END IF;

    -- ------------------------------------------------------------------------
    -- 3. Effective position, 10-phase mapping, PendingTools, AskUser, head/activity
    -- ------------------------------------------------------------------------
    CREATE TEMP TABLE _v24_hist (
        agent_id INTEGER PRIMARY KEY,
        durable_phase TEXT NOT NULL,
        has_pending_ask BOOLEAN NOT NULL,
        head_commit_index BIGINT NOT NULL,
        activity_at TIMESTAMPTZ,
        legacy_frontier TEXT,
        pre_state_index BIGINT,
        pre_state_type TEXT,
        pre_pending_index BIGINT,
        commit_count BIGINT NOT NULL
    ) ON COMMIT DROP;

    WITH state_types(t) AS (VALUES
        ('IndexEvent.Steer'), ('AssistantMessage.Commentary'), ('AssistantMessage.Final'),
        ('Completed.Success'), ('Completed.Failure'), ('Resume'),
        ('Work.CompletedTool'), ('Work.Event'), ('Work.Reasoning'), ('Work.Unknown')
    ),
    legacy_state_types(t) AS (VALUES
        ('IndexEvent.Steer'), ('AssistantMessage.Commentary'), ('AssistantMessage.Final'),
        ('CompactionPoint'), ('Completed.Success'), ('Completed.Failure'), ('Resume'),
        ('Work.CompletedTool'), ('Work.Event'), ('Work.Reasoning'), ('Work.Unknown')
    ),
    effective AS (
        SELECT
            l.agent_id, l.parent_agent_id, l.catalog_frontier,
            TRUE AS pos_present,
            lpos.state_id AS l_state_id, lpos.state_index AS l_state_index,
            lpos.state_type AS l_state_type, pend.commit_index AS l_pending_index,
            CASE
                WHEN pend.payload IS NOT NULL
                     AND pg_catalog.jsonb_typeof(pend.payload->'items') = 'array'
                     AND pg_catalog.jsonb_array_length(pend.payload->'items') > 0 THEN
                    CASE WHEN EXISTS (
                        SELECT 1 FROM pg_catalog.jsonb_array_elements(pend.payload->'items') x
                        WHERE coalesce(x->>'type', '') NOT IN ('await_event', 'spawn_terminal_await')
                    ) THEN 'tool_pending' ELSE 'await_pending' END
                WHEN lpos.state_type IS NULL THEN 'empty'
                WHEN lpos.state_type = 'Completed.Failure' THEN 'error'
                WHEN lpos.state_type IN ('Completed.Success', 'AssistantMessage.Final', 'CompactionPoint') THEN 'completed_success'
                WHEN lpos.state_type = 'Resume' THEN 'resuming'
                WHEN lpos.state_type IN ('IndexEvent.Steer', 'Work.Event') THEN 'user_message'
                WHEN lpos.state_type = 'Work.CompletedTool' THEN 'tool_completed'
                ELSE 'assistant_commentary'
            END AS l_frontier,
            tpos.id AS state_id, tpos.commit_index AS state_index, tpos.commit_type AS state_type,
            CASE WHEN tpos.commit_type IN ('Completed.Failure', 'Resume') THEN tpos.payload END AS state_payload,
            CASE WHEN tpos.id IS NOT NULL THEN pg_catalog.jsonb_typeof(tpos.payload) END AS state_payload_type,
            CASE WHEN tpos.id IS NOT NULL AND pg_catalog.jsonb_typeof(tpos.payload) = 'object' THEN tpos.payload->>'type' END AS state_disc,
            pend.commit_index AS pending_index, pend.payload AS pending_payload,
            coalesce(head.commit_index, 0::bigint) AS calc_head,
            head.created_at AS calc_act,
            coalesce(cnts.cnt, 0::bigint) AS commit_count,
            ask_snap.id AS ask_commit_id, ask_snap.commit_index AS ask_commit_index, ask_snap.payload AS ask_payload
        FROM pg_temp._v24_live l
        LEFT JOIN LATERAL (
            SELECT c.id AS state_id, c.commit_index AS state_index, c.commit_type AS state_type
            FROM pg_temp._v24_batch_commits c
            WHERE c.agent_id = l.agent_id AND c.commit_type IN (SELECT t FROM legacy_state_types)
              AND (
                  v_is_legacy_41a
                  OR NOT (
                      c.commit_type = 'CompactionPoint'
                      AND coalesce(c.payload->>'type', '') IN (
                          'CompactionPoint.Repaired', 'CompactionPoint.Pruned', 'CompactionPoint.Handoff'
                      )
                  )
              )
              AND c.commit_index = (
                  SELECT x.commit_index FROM pg_temp._v24_batch_commits x
                  WHERE x.agent_id = l.agent_id AND x.commit_type IN (SELECT t FROM legacy_state_types)
                    AND (
                        v_is_legacy_41a
                        OR NOT (
                            x.commit_type = 'CompactionPoint'
                            AND coalesce(x.payload->>'type', '') IN (
                                'CompactionPoint.Repaired', 'CompactionPoint.Pruned', 'CompactionPoint.Handoff'
                            )
                        )
                    )
                  ORDER BY x.commit_index DESC LIMIT 1
              )
            ORDER BY (c.commit_type IN ('Completed.Success', 'Completed.Failure', 'Resume')) DESC, c.part_index DESC
            LIMIT 1
        ) lpos ON TRUE
        LEFT JOIN LATERAL (
            SELECT c.id, c.commit_index, c.created_at, c.commit_type, c.payload
            FROM pg_temp._v24_batch_commits c
            WHERE c.agent_id = l.agent_id AND c.commit_type IN (SELECT t FROM state_types)
              AND c.commit_index = (
                  SELECT x.commit_index FROM pg_temp._v24_batch_commits x
                  WHERE x.agent_id = l.agent_id AND x.commit_type IN (SELECT t FROM state_types)
                  ORDER BY x.commit_index DESC LIMIT 1
              )
            ORDER BY (c.commit_type IN ('Completed.Success', 'Completed.Failure', 'Resume')) DESC, c.part_index DESC
            LIMIT 1
        ) tpos ON TRUE
        LEFT JOIN LATERAL (
            SELECT c.commit_index, c.payload FROM pg_temp._v24_batch_commits c
            WHERE c.agent_id = l.agent_id AND c.commit_type = 'Snapshot.PendingTools'
            ORDER BY c.commit_index DESC, c.part_index DESC LIMIT 1
        ) pend ON TRUE
        LEFT JOIN LATERAL (
            SELECT c.commit_index, c.created_at FROM pg_temp._v24_batch_commits c
            WHERE c.agent_id = l.agent_id ORDER BY c.commit_index DESC, c.part_index DESC LIMIT 1
        ) head ON TRUE
        LEFT JOIN LATERAL (
            SELECT count(*)::bigint AS cnt FROM pg_temp._v24_batch_commits c WHERE c.agent_id = l.agent_id
        ) cnts ON TRUE
        LEFT JOIN LATERAL (
            SELECT c.id, c.commit_index, c.payload FROM pg_temp._v24_batch_commits c
            WHERE c.agent_id = l.agent_id AND c.commit_type = 'Snapshot.AskUser'
            ORDER BY c.commit_index DESC, c.part_index DESC LIMIT 1
        ) ask_snap ON TRUE
    ),
        checked AS (
            SELECT
                e.*,
                CASE WHEN e.state_type = 'Completed.Failure' AND e.state_payload IS NOT NULL
                          AND pg_catalog.jsonb_typeof(e.state_payload) = 'object'
                          AND pg_catalog.jsonb_typeof(e.state_payload->'abort_reason') = 'string'
                     THEN e.state_payload->>'abort_reason' END AS failure_abort_reason,
                (
                    NOT e.pos_present OR e.calc_head < 0 OR ((e.calc_head = 0) <> (e.calc_act IS NULL))
                    OR (e.calc_head = 0 AND (e.state_id IS NOT NULL OR e.pending_index IS NOT NULL OR e.ask_commit_id IS NOT NULL))
                    OR (e.state_index IS NOT NULL AND e.state_index > e.calc_head)
                    OR (e.pending_index IS NOT NULL AND e.pending_index > e.calc_head)
                    OR (e.ask_commit_index IS NOT NULL AND e.ask_commit_index > e.calc_head)
                    OR (e.state_id IS NOT NULL AND e.state_payload_type IS DISTINCT FROM 'object')
                ) AS boundary_bad,
                (
                    e.l_state_type = 'CompactionPoint'
                    OR (e.l_state_index, e.l_state_type, e.l_pending_index) IS DISTINCT FROM (e.state_index, e.state_type, e.pending_index)
                ) AS pos_drift,
                (
                    e.state_type IS NOT NULL AND (
                        CASE
                            WHEN e.state_type IN ('Completed.Success', 'Completed.Failure', 'AssistantMessage.Final', 'AssistantMessage.Commentary')
                                THEN e.state_disc = e.state_type
                            WHEN e.state_type = 'Resume' THEN
                                e.state_disc = 'Resume' AND e.state_payload IS NOT NULL
                                AND pg_catalog.jsonb_typeof(e.state_payload) = 'object' AND e.state_payload->>'type' = 'Resume'
                                AND (NOT (e.state_payload ? 'reason') OR pg_catalog.jsonb_typeof(e.state_payload->'reason') = 'null'
                                     OR (pg_catalog.jsonb_typeof(e.state_payload->'reason') = 'string'
                                         AND e.state_payload->>'reason' IN ('UserRequest', 'Recovery', 'Handoff')))
                            WHEN e.state_type IN ('IndexEvent.Steer', 'Work.Event', 'Work.CompletedTool', 'Work.Reasoning', 'Work.Unknown')
                                THEN e.state_disc = e.state_type OR pg_catalog.starts_with(e.state_disc, e.state_type || '.')
                            ELSE FALSE
                        END
                    ) IS NOT TRUE
                ) AS state_bad,
                (
                    e.state_type = 'Completed.Failure' AND (
                        e.state_payload IS NOT NULL AND pg_catalog.jsonb_typeof(e.state_payload) = 'object'
                        AND e.state_payload->>'type' = 'Completed.Failure'
                        AND (NOT (e.state_payload ? 'abort_reason') OR pg_catalog.jsonb_typeof(e.state_payload->'abort_reason') = 'null'
                             OR (pg_catalog.jsonb_typeof(e.state_payload->'abort_reason') = 'string'
                                 AND e.state_payload->>'abort_reason' IN ('cancelled', 'interrupted', 'failed', 'non_message_stop')))
                        AND (NOT (e.state_payload ? 'message') OR pg_catalog.jsonb_typeof(e.state_payload->'message') IN ('null', 'string'))
                        AND (NOT (e.state_payload ? 'raw_stop_reason') OR pg_catalog.jsonb_typeof(e.state_payload->'raw_stop_reason') IN ('null', 'string'))
                    ) IS NOT TRUE
                ) AS failure_bad,
                pe.pending_bad, pe.pending_phase,
                ae.ask_bad, ae.calc_ask
            FROM effective e
            CROSS JOIN LATERAL (
                SELECT
                    (e.pending_payload IS NOT NULL AND (NOT p_top.ok OR coalesce(arr.any_bad, FALSE))) AS pending_bad,
                    CASE WHEN e.pending_payload IS NULL OR NOT p_top.ok OR coalesce(arr.any_bad, FALSE) OR coalesce(arr.item_count, 0) = 0 THEN NULL
                         WHEN arr.any_ordinary THEN 'tool_pending' ELSE 'await_pending' END AS pending_phase
                FROM (
                    SELECT (e.pending_payload IS NOT NULL AND pg_catalog.jsonb_typeof(e.pending_payload) = 'object'
                        AND e.pending_payload->>'type' = 'Snapshot.PendingTools' AND (e.pending_payload ? 'items')
                        AND pg_catalog.jsonb_typeof(e.pending_payload->'items') = 'array') IS TRUE AS ok
                ) p_top
                CROSS JOIN LATERAL (
                    SELECT
                        count(*)::bigint AS item_count,
                        bool_or((
                            pg_catalog.jsonb_typeof(p.item) = 'object' AND pg_catalog.jsonb_typeof(p.item->'type') = 'string'
                            AND NOT (p.item ?| ARRAY['immediateOutcome', 'outcomeFrozen'])
                            AND CASE
                                WHEN p.item->>'type' = 'await_event' THEN
                                    pg_catalog.jsonb_typeof(p.item->'call_id') = 'string' AND pg_catalog.jsonb_typeof(p.item->'arguments') = 'object'
                                    AND NOT (p.item ? 'immediate_outcome')
                                    AND (NOT (p.item ? 'outcome_frozen') OR pg_catalog.jsonb_typeof(p.item->'outcome_frozen') = 'boolean')
                                    AND (NOT (p.item ? 'timeout_at') OR pg_catalog.jsonb_typeof(p.item->'timeout_at') IN ('null', 'string'))
                                WHEN p.item->>'type' = 'spawn_terminal_await' THEN
                                    pg_catalog.jsonb_typeof(p.item->'call_id') = 'string' AND pg_catalog.jsonb_typeof(p.item->'arguments') = 'object'
                                    AND pg_catalog.jsonb_typeof(p.item->'terminal_id') = 'string'
                                    AND pg_catalog.jsonb_typeof(p.item->'started_at') = 'string' AND pg_catalog.jsonb_typeof(p.item->'timeout_at') = 'string'
                                WHEN p.item->>'type' = 'apply_patch' THEN
                                    pg_catalog.jsonb_typeof(p.item->'call_id') = 'string' AND (p.item ? 'diff') AND pg_catalog.jsonb_typeof(p.item->'diff') <> 'null'
                                WHEN p.item->>'type' IN ('spawn_terminal', 'read_media') THEN
                                    pg_catalog.jsonb_typeof(p.item->'call_id') = 'string' AND pg_catalog.jsonb_typeof(p.item->'arguments') = 'object'
                                WHEN p.item->>'type' = 'invalid_tool_call' THEN
                                    pg_catalog.jsonb_typeof(p.item->'call_id') = 'string' AND pg_catalog.jsonb_typeof(p.item->'invocation') = 'object'
                                    AND pg_catalog.jsonb_typeof(p.item->'message') = 'string'
                                WHEN p.item->>'type' = 'acp_tool_call' THEN
                                    pg_catalog.jsonb_typeof(p.item->'tool_call_id') = 'string' AND pg_catalog.jsonb_typeof(p.item->'title') = 'string'
                                WHEN p.item->>'type' = 'server_tool_search' THEN pg_catalog.jsonb_typeof(p.item->'call') = 'object'
                                ELSE FALSE
                            END
                        ) IS NOT TRUE) AS any_bad,
                        bool_or(coalesce(p.item->>'type', '') NOT IN ('await_event', 'spawn_terminal_await')) AS any_ordinary
                    FROM pg_catalog.jsonb_array_elements(CASE WHEN p_top.ok THEN e.pending_payload->'items' ELSE '[]'::jsonb END) AS p(item)
                ) arr
            ) pe
            CROSS JOIN LATERAL (
                SELECT
                    (e.ask_payload IS NOT NULL AND (NOT a_top.ok OR coalesce(arr.any_bad, FALSE))) AS ask_bad,
                    CASE WHEN e.ask_payload IS NULL THEN FALSE
                         WHEN NOT a_top.ok OR coalesce(arr.any_bad, FALSE) THEN FALSE
                         ELSE coalesce(arr.any_unanswered, FALSE) END AS calc_ask
                FROM (
                    SELECT (e.ask_payload IS NOT NULL AND pg_catalog.jsonb_typeof(e.ask_payload) = 'object'
                        AND e.ask_payload->>'type' = 'Snapshot.AskUser' AND (e.ask_payload ? 'entries')
                        AND pg_catalog.jsonb_typeof(e.ask_payload->'entries') = 'array') IS TRUE AS ok
                ) a_top
                CROSS JOIN LATERAL (
                    SELECT
                        bool_or((
                            pg_catalog.jsonb_typeof(a.entry) = 'object'
                            AND pg_catalog.jsonb_typeof(a.entry->'ask_id') = 'number'
                            AND (a.entry->>'ask_id') ~ '^(0|[1-9][0-9]{0,18})$'
                            AND (a.entry->>'ask_id')::numeric <= 9223372036854775807::numeric
                            AND pg_catalog.jsonb_typeof(a.entry->'questions') = 'object'
                            AND pg_catalog.jsonb_typeof(a.entry->'questions'->'questions') = 'array'
                            AND pg_catalog.jsonb_typeof(a.entry->'created_at') = 'string' AND (a.entry->>'created_at') <> ''
                            AND (NOT (a.entry ? 'delivery_mode')
                                 OR (pg_catalog.jsonb_typeof(a.entry->'delivery_mode') = 'string'
                                     AND a.entry->>'delivery_mode' IN ('steer_turn', 'synchronous_cli')))
                            AND (NOT (a.entry ? 'source') OR pg_catalog.jsonb_typeof(a.entry->'source') = 'null'
                                 OR (pg_catalog.jsonb_typeof(a.entry->'source') = 'object'
                                     AND a.entry->'source'->>'type' = 'acp_native'
                                     AND pg_catalog.jsonb_typeof(a.entry->'source'->'external_session_id') = 'string'
                                     AND pg_catalog.jsonb_typeof(a.entry->'source'->'tool_call_id') = 'string'))
                            AND (NOT (a.entry ? 'answer') OR pg_catalog.jsonb_typeof(a.entry->'answer') = 'null'
                                 OR (pg_catalog.jsonb_typeof(a.entry->'answer') = 'object'
                                     AND pg_catalog.jsonb_typeof(a.entry->'answer'->'response') = 'object'
                                     AND pg_catalog.jsonb_typeof(a.entry->'answer'->'response'->'answers') = 'object'
                                     AND pg_catalog.jsonb_typeof(a.entry->'answer'->'answered_at') = 'string'
                                     AND (a.entry->'answer'->>'answered_at') <> ''
                                     AND (NOT ((a.entry->'answer') ? 'resolved_revert_clock')
                                          OR pg_catalog.jsonb_typeof(a.entry->'answer'->'resolved_revert_clock') = 'null'
                                          OR (pg_catalog.jsonb_typeof(a.entry->'answer'->'resolved_revert_clock') = 'number'
                                              AND (a.entry->'answer'->>'resolved_revert_clock') ~ '^(0|[1-9][0-9]{0,18})$'
                                              AND (a.entry->'answer'->>'resolved_revert_clock')::numeric <= 9223372036854775807::numeric))))
                        ) IS NOT TRUE) AS any_bad,
                        bool_or(nullif(a.entry->'answer', 'null'::jsonb) IS NULL) AS any_unanswered
                    FROM pg_catalog.jsonb_array_elements(CASE WHEN a_top.ok THEN e.ask_payload->'entries' ELSE '[]'::jsonb END) AS a(entry)
                ) arr
            ) ae
        ),
        mapped AS (
            SELECT
                c.*,
                CASE
                    WHEN c.boundary_bad OR c.state_bad OR c.failure_bad OR c.pending_bad THEN NULL
                    WHEN c.pending_phase IS NOT NULL THEN c.pending_phase
                    WHEN c.state_type IS NULL THEN 'empty'
                    WHEN c.state_type = 'Completed.Failure' THEN
                        CASE WHEN c.failure_abort_reason = 'cancelled' THEN 'completed_cancelled' ELSE 'completed_failure' END
                    WHEN c.state_type IN ('Completed.Success', 'AssistantMessage.Final') THEN 'completed_success'
                    WHEN c.state_type = 'Resume' THEN 'resuming'
                    WHEN c.state_type IN ('IndexEvent.Steer', 'Work.Event') THEN 'user_message'
                    WHEN c.state_type = 'Work.CompletedTool' THEN 'tool_completed'
                    WHEN c.state_type IN ('AssistantMessage.Commentary', 'Work.Reasoning', 'Work.Unknown') THEN 'assistant_commentary'
                    ELSE NULL
                END AS calc_phase
            FROM checked c
        ),
        ins_blocks AS (
            INSERT INTO pg_temp._v24_stage_block (agent_id, blocker_kind, commit_id, detail)
            SELECT m.agent_id, bk.kind, 0::bigint, bk.detail
            FROM mapped m
            CROSS JOIN LATERAL (VALUES
                (m.boundary_bad, 'history_boundary_invalid', pg_catalog.format('head=%s st=%s pend=%s', m.calc_head, m.state_index, m.pending_index)),
                (m.pos_drift, 'history_position_drift', pg_catalog.format('legacy=(%s,%s,%s) target=(%s,%s,%s)', m.l_state_index, m.l_state_type, m.l_pending_index, m.state_index, m.state_type, m.pending_index)),
                (m.state_bad, 'history_state_invalid', pg_catalog.format('type=%s disc=%s', m.state_type, m.state_disc)),
                (m.failure_bad, 'history_failure_invalid', pg_catalog.format('abort=%s', m.failure_abort_reason)),
                (m.pending_bad, 'history_pending_invalid', pg_catalog.format('pending_idx=%s', m.pending_index)),
                (m.ask_bad, 'history_ask_invalid', pg_catalog.format('ask_idx=%s', m.ask_commit_index)),
                (
                    m.calc_phase IS NOT NULL AND (
                        (m.parent_agent_id IS NULL AND (
                            m.catalog_frontier IS DISTINCT FROM (CASE WHEN m.calc_phase IN ('completed_failure','completed_cancelled') THEN 'error' ELSE m.calc_phase END)
                            OR m.l_frontier IS DISTINCT FROM (CASE WHEN m.calc_phase IN ('completed_failure','completed_cancelled') THEN 'error' ELSE m.calc_phase END)
                        ))
                        OR (m.parent_agent_id IS NOT NULL AND m.catalog_frontier IS NOT NULL)
                    ),
                    'history_frontier_mismatch',
                    pg_catalog.format('stored=%s fn=%s calc=%s', coalesce(m.catalog_frontier,'<null>'), coalesce(m.l_frontier,'<null>'), coalesce(m.calc_phase,'<null>'))
                )
            ) AS bk(is_bad, kind, detail)
            WHERE bk.is_bad
            ON CONFLICT DO NOTHING
            RETURNING agent_id
        )
    INSERT INTO pg_temp._v24_hist (
        agent_id, durable_phase, has_pending_ask, head_commit_index, activity_at,
        legacy_frontier, pre_state_index, pre_state_type, pre_pending_index, commit_count
    )
    SELECT m.agent_id, coalesce(m.calc_phase, 'empty'), m.calc_ask, m.calc_head, m.calc_act,
           m.l_frontier, m.state_index, m.state_type, m.pending_index, m.commit_count
    FROM mapped m;

    -- ------------------------------------------------------------------------
    -- 4. Narrow receipts, control:, CompactionRejected, compact-pre-reclaim,
    --    and agent_frozen_outcomes bidirectional verification
    -- ------------------------------------------------------------------------
    EXECUTE pg_catalog.format($sql$
        INSERT INTO pg_temp._v24_stage_block (agent_id, blocker_kind, commit_id, detail)
        SELECT r.agent_id, 'receipt_missing_cp', 0::bigint,
               pg_catalog.format('cmd=%%s cp=%%s rev=%%s/%%s', r.command_id, r.checkpoint_index, r.executed_revert_clock, l.revert_clock)
        FROM %1$s.agent_compact_receipts r
        JOIN pg_temp._v24_live l ON l.agent_id = r.agent_id
        WHERE r.executed_revert_clock > l.revert_clock
           OR (r.outcome_kind = 'compacted' AND r.executed_revert_clock = l.revert_clock
               AND NOT EXISTS (
                   SELECT 1 FROM pg_temp._v24_batch_commits c
                   WHERE c.agent_id = r.agent_id AND c.commit_index = r.checkpoint_index AND c.commit_type = 'CompactionPoint'
               ))
        ON CONFLICT DO NOTHING
    $sql$, v_q);

    EXECUTE pg_catalog.format($sql$
        WITH legacy_cp AS (
            SELECT c.id, c.agent_id, c.commit_index,
                   nullif(c.payload->>'command_id', '') AS payload_cmd,
                   CASE WHEN c.source_event_id LIKE 'control:%%' THEN nullif(substring(c.source_event_id FROM 9), '') END AS source_cmd
            FROM pg_temp._v24_batch_commits c
            WHERE c.commit_type = 'CompactionPoint' AND (c.payload ? 'command_id' OR c.source_event_id LIKE 'control:%%')
        )
        INSERT INTO pg_temp._v24_stage_block (agent_id, blocker_kind, commit_id, detail)
        SELECT k.agent_id, 'legacy_cp_missing_receipt', k.id,
               pg_catalog.format('idx=%%s pcmd=%%s scmd=%%s', k.commit_index, coalesce(k.payload_cmd,'<null>'), coalesce(k.source_cmd,'<null>'))
        FROM legacy_cp k
        LEFT JOIN %1$s.agent_compact_receipts r
          ON r.agent_id = k.agent_id AND r.command_id = coalesce(k.payload_cmd, k.source_cmd)
         AND r.outcome_kind = 'compacted' AND r.checkpoint_index = k.commit_index
        WHERE (k.payload_cmd IS NOT NULL AND k.source_cmd IS NOT NULL AND k.payload_cmd <> k.source_cmd)
           OR coalesce(k.payload_cmd, k.source_cmd) IS NULL OR r.command_id IS NULL
        ON CONFLICT DO NOTHING
    $sql$, v_q);

    EXECUTE pg_catalog.format($sql$
        INSERT INTO pg_temp._v24_stage_block (agent_id, blocker_kind, commit_id, detail)
        SELECT c.agent_id, 'compaction_rejected_invalid', c.id,
               pg_catalog.format('idx=%%s status=%%s cmd=%%s src=%%s',
                   c.commit_index, coalesce(c.payload#>>'{compaction,status}','<null>'),
                   coalesce(c.payload#>>'{compaction,command_id}','<null>'), coalesce(c.source_event_id,'<null>'))
        FROM pg_temp._v24_batch_commits c
        LEFT JOIN %1$s.agent_compact_receipts r
          ON r.agent_id = c.agent_id AND r.command_id = c.payload#>>'{compaction,command_id}'
        WHERE c.commit_type = 'IndexEvent.NoSteer' AND c.payload->>'type' = 'IndexEvent.NoSteer.CompactionRejected'
          AND (coalesce(c.payload#>>'{compaction,command_id}','') !~ '[^[:space:]]'
               OR c.payload#>>'{compaction,status}' IS DISTINCT FROM 'rejected'
               OR c.source_event_id IS DISTINCT FROM ('control:' || (c.payload#>>'{compaction,command_id}'))
               OR r.command_id IS NOT NULL)
        ON CONFLICT DO NOTHING
    $sql$, v_q);

    EXECUTE pg_catalog.format($sql$
        WITH pre_rows AS (
            SELECT c.id, c.agent_id, c.commit_index, c.commit_type, c.payload, c.source_event_id,
                   substring(c.source_event_id FROM '^compact-pre-reclaim:(preserve|resume|park):(.+)$') AS ok_intent,
                   pg_catalog.regexp_replace(c.source_event_id, '^compact-pre-reclaim:(preserve|resume|park):', '') AS parsed_cmd
            FROM pg_temp._v24_batch_commits c
            WHERE c.source_event_id LIKE 'compact-pre-reclaim:%%'
        )
        INSERT INTO pg_temp._v24_stage_block (agent_id, blocker_kind, commit_id, detail)
        SELECT p.agent_id, 'compact_pre_reclaim_invalid', p.id,
               pg_catalog.format('idx=%%s src=%%s', p.commit_index, p.source_event_id)
        FROM pre_rows p
        WHERE p.ok_intent IS NULL OR p.parsed_cmd !~ '[^[:space:]]'
           OR p.commit_type <> 'Continuation' OR p.payload->>'type' <> 'Continuation.Invalid'
           OR p.payload->>'reason' IS DISTINCT FROM 'compaction_detach'
           OR EXISTS (SELECT 1 FROM pre_rows o WHERE o.agent_id = p.agent_id AND o.parsed_cmd = p.parsed_cmd AND o.id <> p.id)
           OR EXISTS (
               SELECT 1 FROM pg_temp._v24_batch_commits s
               WHERE s.agent_id = p.agent_id AND s.commit_index = p.commit_index AND s.id <> p.id
                 AND (s.commit_type = 'CompactionPoint'
                      OR (s.commit_type = 'IndexEvent.NoSteer' AND s.payload->>'type' = 'IndexEvent.NoSteer.CompactionRejected')
                      OR (s.commit_type = 'Continuation' AND s.payload->>'type' <> 'Continuation.Invalid'))
           )
        ON CONFLICT DO NOTHING
    $sql$, v_q);

    EXECUTE pg_catalog.format($sql$
        INSERT INTO pg_temp._v24_stage_block (agent_id, blocker_kind, commit_id, detail)
        SELECT c.agent_id, 'frozen_outcome_invalid', f.commit_id,
               pg_catalog.format('item_index=%%s commit_type=%%s', f.item_index, c.commit_type)
        FROM %1$s.agent_frozen_outcomes f
        JOIN pg_temp._v24_batch_commits c ON c.id = f.commit_id
        WHERE c.commit_type <> 'Snapshot.PendingTools'
           OR pg_catalog.jsonb_typeof(c.payload->'items') IS DISTINCT FROM 'array'
           OR f.item_index >= pg_catalog.jsonb_array_length(c.payload->'items')
        ON CONFLICT DO NOTHING
    $sql$, v_q);

    -- ------------------------------------------------------------------------
    -- 5. CompactionPoint -> CompactionPoint.Window (WITH RECURSIVE + ORDINALITY)
    -- ------------------------------------------------------------------------
    EXECUTE pg_catalog.format($sql$
        INSERT INTO pg_temp._v24_stage_block (agent_id, blocker_kind, commit_id, detail)
        SELECT c.agent_id, 'compaction_completion_deciding', c.id,
               pg_catalog.format('idx=%%s type=%%s', c.commit_index, coalesce(c.payload->>'type','<null>'))
        FROM pg_temp._v24_batch_commits c
        WHERE c.commit_type = 'CompactionPoint'
          AND (
              c.payload->>'type' NOT IN ('CompactionPoint.Pruned','CompactionPoint.Repaired','CompactionPoint.Native','CompactionPoint.Summary','CompactionPoint.Handoff')
              OR (c.payload->>'type' IN ('CompactionPoint.Native', 'CompactionPoint.Summary')
                  AND NOT EXISTS (
                      SELECT 1 FROM pg_temp._v24_batch_commits s
                      WHERE s.agent_id = c.agent_id AND s.commit_index = c.commit_index AND s.id <> c.id
                        AND (s.commit_type IN ('Completed.Success','Completed.Failure','Resume')
                             OR (s.part_index > c.part_index
                                 AND s.commit_type IN ('IndexEvent.Steer','AssistantMessage.Commentary','AssistantMessage.Final',
                                                       'Work.CompletedTool','Work.Event','Work.Reasoning','Work.Unknown')))
                  ))
          )
        ON CONFLICT DO NOTHING
    $sql$, v_q);

    EXECUTE pg_catalog.format($sql$
        CREATE TEMP TABLE _v24_cp_exp ON COMMIT DROP AS
        WITH RECURSIVE tree(commit_id, agent_id, commit_index, part_index, depth, path, node, outer_ws) AS (
            SELECT c.id, c.agent_id, c.commit_index, c.part_index, 0, ARRAY[]::integer[], c.payload,
                   CASE WHEN c.payload ? 'window_state' AND pg_catalog.jsonb_typeof(c.payload->'window_state') <> 'null' THEN c.payload->'window_state' END
            FROM pg_temp._v24_batch_commits c
            WHERE c.commit_type = 'CompactionPoint'
              AND NOT EXISTS (SELECT 1 FROM pg_temp._v24_stage_block b WHERE b.commit_id = c.id)
            UNION ALL
            SELECT t.commit_id, t.agent_id, t.commit_index, t.part_index, t.depth + 1, t.path || e.ord::integer, e.val, t.outer_ws
            FROM tree t
            CROSS JOIN LATERAL pg_catalog.jsonb_array_elements(t.node->'items') WITH ORDINALITY AS e(val, ord)
            WHERE t.depth < 64 AND t.node->>'type' IN ('CompactionPoint.Pruned','CompactionPoint.Repaired')
              AND pg_catalog.jsonb_typeof(t.node->'items') = 'array'
        )
        SELECT * FROM tree
    $sql$, v_q);

    EXECUTE pg_catalog.format($sql$
        INSERT INTO pg_temp._v24_stage_block (agent_id, blocker_kind, commit_id, detail)
        SELECT DISTINCT t.agent_id, 'compaction_malformed', t.commit_id,
               pg_catalog.format('depth=%%s type=%%s', t.depth, coalesce(t.node->>'type','<null>'))
        FROM pg_temp._v24_cp_exp t
        WHERE pg_catalog.jsonb_typeof(t.node) IS DISTINCT FROM 'object'
           OR pg_catalog.jsonb_typeof(t.node->'type') IS DISTINCT FROM 'string' OR coalesce(t.node->>'type','') = ''
           OR (t.depth = 64 AND t.node->>'type' IN ('CompactionPoint.Pruned','CompactionPoint.Repaired'))
           OR (t.depth > 0 AND t.node ? 'window_state' AND pg_catalog.jsonb_typeof(t.node->'window_state') <> 'null')
           OR (t.node->>'type' LIKE 'CompactionPoint.%%'
               AND t.node->>'type' NOT IN ('CompactionPoint.Pruned','CompactionPoint.Repaired','CompactionPoint.Native','CompactionPoint.Summary','CompactionPoint.Handoff'))
           OR (t.node->>'type' IN ('CompactionPoint.Pruned','CompactionPoint.Repaired')
               AND (pg_catalog.jsonb_typeof(t.node->'items') IS DISTINCT FROM 'array'
                    OR EXISTS (SELECT 1 FROM pg_catalog.jsonb_object_keys(t.node) k WHERE k NOT IN ('type','items','window_state'))))
           OR (t.node->>'type' = 'CompactionPoint.Native'
               AND (pg_catalog.jsonb_typeof(t.node->'encrypted_content') IS DISTINCT FROM 'string'
                    OR (t.node ? 'id' AND pg_catalog.jsonb_typeof(t.node->'id') NOT IN ('string','null'))
                    OR (t.node ? 'retained_items' AND pg_catalog.jsonb_typeof(t.node->'retained_items') IS DISTINCT FROM 'array')
                    OR EXISTS (SELECT 1 FROM pg_catalog.jsonb_object_keys(t.node) k WHERE k NOT IN ('type','id','encrypted_content','retained_items','command_id','window_state'))))
           OR (t.node->>'type' = 'CompactionPoint.Summary'
               AND (pg_catalog.jsonb_typeof(t.node->'summary') IS DISTINCT FROM 'string'
                    OR (t.node ? 'retained_items' AND pg_catalog.jsonb_typeof(t.node->'retained_items') IS DISTINCT FROM 'array')
                    OR EXISTS (SELECT 1 FROM pg_catalog.jsonb_object_keys(t.node) k WHERE k NOT IN ('type','summary','retained_items','command_id','window_state'))))
           OR (t.node->>'type' = 'CompactionPoint.Handoff'
               AND (pg_catalog.jsonb_typeof(t.node->'through_commit_index') IS DISTINCT FROM 'number'
                    OR pg_catalog.jsonb_typeof(t.node->'through_part_index') IS DISTINCT FROM 'number'
                    OR CASE WHEN (t.node->>'through_commit_index') ~ '^[1-9][0-9]{0,18}$' THEN (t.node->>'through_commit_index')::numeric > 9223372036854775807 ELSE TRUE END
                    OR CASE WHEN (t.node->>'through_part_index') ~ '^(0|[1-9][0-9]{0,9})$' THEN (t.node->>'through_part_index')::numeric > 2147483647 ELSE TRUE END
                    OR (t.node ? 'retained_items' AND pg_catalog.jsonb_typeof(t.node->'retained_items') IS DISTINCT FROM 'array')
                    OR EXISTS (SELECT 1 FROM pg_catalog.jsonb_object_keys(t.node) k WHERE k NOT IN ('type','through_commit_index','through_part_index','retained_items','window_state'))))
           OR (t.depth > 0 AND t.node->>'type' IN ('CompactionPoint.Native','CompactionPoint.Summary')
               AND coalesce(t.node->>'command_id','') ~ '[^[:space:]]'
               AND NOT EXISTS (
                   SELECT 1 FROM %1$s.agent_compact_receipts r
                   WHERE r.agent_id = t.agent_id AND r.command_id = t.node->>'command_id'
                     AND r.outcome_kind = 'compacted' AND r.checkpoint_index = t.commit_index
               ))
        ON CONFLICT DO NOTHING
    $sql$, v_q);

    CREATE TEMP TABLE _v24_cp_leaves ON COMMIT DROP AS
    SELECT t.commit_id, t.agent_id, t.commit_index, t.part_index, t.outer_ws,
           row_number() OVER (PARTITION BY t.commit_id ORDER BY t.path) AS leaf_ord, t.node,
           (t.node->>'type' IN ('CompactionPoint.Native','CompactionPoint.Summary','CompactionPoint.Handoff')) AS is_boundary
    FROM pg_temp._v24_cp_exp t
    WHERE t.node->>'type' NOT IN ('CompactionPoint.Pruned','CompactionPoint.Repaired')
      AND NOT EXISTS (SELECT 1 FROM pg_temp._v24_stage_block b WHERE b.commit_id = t.commit_id);

    INSERT INTO pg_temp._v24_stage_block (agent_id, blocker_kind, commit_id, detail)
    SELECT min(agent_id), 'compaction_multi_boundary', commit_id, pg_catalog.format('boundaries=%s', count(*))
    FROM pg_temp._v24_cp_leaves
    WHERE is_boundary
    GROUP BY commit_id HAVING count(*) > 1
    ON CONFLICT DO NOTHING;

    WITH splits AS (SELECT commit_id, min(leaf_ord) AS split_ord FROM pg_temp._v24_cp_leaves WHERE is_boundary GROUP BY commit_id),
    ret_types(t) AS (VALUES
        ('ToolIntentTitle'),('IndexEvent.Steer.UserMessage'),('IndexEvent.Steer.AskUserAnswered'),('IndexEvent.Steer.Schedule'),
        ('IndexEvent.Steer.SubagentCompleted'),('IndexEvent.Steer.SubagentAsk'),('IndexEvent.NoSteer.ProgressNote'),
        ('IndexEvent.NoSteer.SubagentCreated'),('AssistantMessage.Commentary'),('AssistantMessage.Final')
    )
    INSERT INTO pg_temp._v24_stage_block (agent_id, blocker_kind, commit_id, detail)
    SELECT DISTINCT l.agent_id, 'compaction_preboundary_loss', l.commit_id,
           pg_catalog.format('ord=%s type=%s', l.leaf_ord, coalesce(l.node->>'type','<null>'))
    FROM pg_temp._v24_cp_leaves l
    JOIN splits s ON s.commit_id = l.commit_id
    WHERE l.leaf_ord < s.split_ord
      AND (l.outer_ws IS NOT NULL
           OR NOT EXISTS (SELECT 1 FROM ret_types rt WHERE rt.t = l.node->>'type')
           OR (l.node->>'type' IN ('AssistantMessage.Commentary', 'AssistantMessage.Final')
               AND (l.node ? 'id') AND pg_catalog.jsonb_typeof(l.node->'id') NOT IN ('string', 'null'))
           OR (l.node->>'type' = 'IndexEvent.NoSteer.SubagentCreated' AND coalesce(l.node->>'prompt','') <> '')
           OR (l.node->>'type' = 'ToolIntentTitle'
               AND (coalesce(l.node->>'title','') !~ '[^[:space:]]' OR (l.node->>'title') ~ U&'[\0001-\001F\007F-\009F\2028\2029]')))
    ON CONFLICT DO NOTHING;

    WITH ret_types(t) AS (VALUES
        ('ToolIntentTitle'),('IndexEvent.Steer.UserMessage'),('IndexEvent.Steer.AskUserAnswered'),('IndexEvent.Steer.Schedule'),
        ('IndexEvent.Steer.SubagentCompleted'),('IndexEvent.Steer.SubagentAsk'),('IndexEvent.NoSteer.ProgressNote'),
        ('IndexEvent.NoSteer.SubagentCreated'),('AssistantMessage.Commentary'),('AssistantMessage.Final')
    )
    INSERT INTO pg_temp._v24_stage_block (agent_id, blocker_kind, commit_id, detail)
    SELECT DISTINCT l.agent_id, 'compaction_malformed', l.commit_id,
           pg_catalog.format('retained_ord=%s type=%s', r.ord, coalesce(r.item->>'type','<null>'))
    FROM pg_temp._v24_cp_leaves l
    CROSS JOIN LATERAL pg_catalog.jsonb_array_elements(coalesce(l.node->'retained_items','[]'::jsonb)) WITH ORDINALITY AS r(item, ord)
    WHERE l.is_boundary
      AND (pg_catalog.jsonb_typeof(r.item) IS DISTINCT FROM 'object'
           OR NOT EXISTS (SELECT 1 FROM ret_types rt WHERE rt.t = r.item->>'type')
           OR (r.item->>'type' IN ('AssistantMessage.Commentary', 'AssistantMessage.Final')
               AND (r.item ? 'id') AND pg_catalog.jsonb_typeof(r.item->'id') NOT IN ('string', 'null'))
           OR (r.item->>'type' = 'ToolIntentTitle'
               AND (coalesce(r.item->>'title','') !~ '[^[:space:]]' OR (r.item->>'title') ~ U&'[\0001-\001F\007F-\009F\2028\2029]')))
    ON CONFLICT DO NOTHING;

    -- Transform every post-boundary active leaf using the exact same rules as top-level commits (P1-05/P1-06).
    DROP TABLE IF EXISTS pg_temp._v24_cp_active_xform;
    CREATE TEMP TABLE _v24_cp_active_xform ON COMMIT DROP AS
    WITH splits AS (
        SELECT commit_id, min(leaf_ord) AS split_ord
        FROM pg_temp._v24_cp_leaves
        WHERE is_boundary
        GROUP BY commit_id
    )
    SELECT l.commit_id, l.agent_id, l.leaf_ord,
           x.new_payload, x.blocker_kind, x.blocker_detail
    FROM pg_temp._v24_cp_leaves l
    LEFT JOIN splits s ON s.commit_id = l.commit_id
    CROSS JOIN LATERAL pg_temp.kodex_v24_transform_leaf_payload(l.node->>'type', l.node, TRUE) AS x
    WHERE (s.split_ord IS NULL OR l.leaf_ord > s.split_ord)
      AND NOT EXISTS (SELECT 1 FROM pg_temp._v24_stage_block b WHERE b.commit_id = l.commit_id);

    INSERT INTO pg_temp._v24_stage_block (agent_id, blocker_kind, commit_id, detail)
    SELECT DISTINCT agent_id, 'nested_leaf_' || blocker_kind, commit_id,
           pg_catalog.format('leaf_ord=%s %s', leaf_ord, coalesce(blocker_detail, ''))
    FROM pg_temp._v24_cp_active_xform
    WHERE blocker_kind IS NOT NULL
    ON CONFLICT DO NOTHING;

    EXECUTE pg_catalog.format($sql$
        WITH roots AS (
            SELECT c.id AS commit_id, c.agent_id, c.commit_index, c.part_index, c.payload AS old_payload, l.revert_clock AS agent_rev,
                   CASE WHEN c.payload ? 'window_state' AND pg_catalog.jsonb_typeof(c.payload->'window_state') <> 'null' THEN c.payload->'window_state' END AS outer_ws
            FROM pg_temp._v24_batch_commits c
            JOIN pg_temp._v24_live l ON l.agent_id = c.agent_id
            WHERE c.commit_type = 'CompactionPoint'
              AND NOT EXISTS (SELECT 1 FROM pg_temp._v24_stage_block b WHERE b.commit_id = c.id)
        ),
        splits AS (SELECT commit_id, leaf_ord AS split_ord, node AS boundary FROM pg_temp._v24_cp_leaves WHERE is_boundary),
        pre_ret AS (
            -- P1-05: retain AssistantMessage.id and all pre-boundary retained-item fields verbatim.
            SELECT l.commit_id,
                   pg_catalog.jsonb_agg(l.node ORDER BY l.leaf_ord) AS items
            FROM pg_temp._v24_cp_leaves l JOIN splits s ON s.commit_id = l.commit_id WHERE l.leaf_ord < s.split_ord GROUP BY l.commit_id
        ),
        bnd_ret AS (
            SELECT s.commit_id, pg_catalog.jsonb_agg(r.item ORDER BY r.ord) AS items
            FROM splits s CROSS JOIN LATERAL pg_catalog.jsonb_array_elements(coalesce(s.boundary->'retained_items','[]'::jsonb)) WITH ORDINALITY AS r(item, ord) GROUP BY s.commit_id
        ),
        post_act AS (
            SELECT x.commit_id, pg_catalog.jsonb_agg(x.new_payload ORDER BY x.leaf_ord) AS items
            FROM pg_temp._v24_cp_active_xform x
            WHERE x.blocker_kind IS NULL
            GROUP BY x.commit_id
        ),
        built AS (
            SELECT r.commit_id, r.agent_id, r.commit_index, r.part_index, r.old_payload, r.agent_rev,
                   pg_catalog.jsonb_build_object(
                       'type', 'CompactionPoint.Window',
                       'retained_items', coalesce(pr.items,'[]'::jsonb) || coalesce(br.items,'[]'::jsonb),
                       'artifact', CASE WHEN s.boundary IS NULL THEN NULL::jsonb
                            WHEN s.boundary->>'type' = 'CompactionPoint.Native' THEN
                              CASE WHEN s.boundary ? 'id' AND pg_catalog.jsonb_typeof(s.boundary->'id') <> 'null'
                                   THEN pg_catalog.jsonb_build_object('type','Native','id',s.boundary->'id','encrypted_content',s.boundary->'encrypted_content')
                                   ELSE pg_catalog.jsonb_build_object('type','Native','encrypted_content',s.boundary->'encrypted_content') END
                            WHEN s.boundary->>'type' = 'CompactionPoint.Summary' THEN pg_catalog.jsonb_build_object('type','Summary','summary',s.boundary->'summary')
                            WHEN s.boundary->>'type' = 'CompactionPoint.Handoff' THEN pg_catalog.jsonb_build_object('type','Handoff','through_commit_index',s.boundary->'through_commit_index','through_part_index',s.boundary->'through_part_index')
                       END,
                       'active', coalesce(pa.items,'[]'::jsonb),
                       'window_state', CASE WHEN r.outer_ws IS NULL THEN pg_catalog.jsonb_build_object('v', 1)
                            WHEN r.outer_ws ? 'privateBinding' AND pg_catalog.jsonb_typeof(r.outer_ws->'privateBinding') = 'object'
                                 AND (r.outer_ws#>'{privateBinding,agent_id}' IS DISTINCT FROM pg_catalog.to_jsonb(r.agent_id)
                                      OR r.outer_ws#>>'{privateBinding,agent_id}' IS DISTINCT FROM r.agent_id::text
                                      OR r.outer_ws#>'{privateBinding,revert_clock}' IS DISTINCT FROM pg_catalog.to_jsonb(r.agent_rev)
                                      OR r.outer_ws#>>'{privateBinding,revert_clock}' IS DISTINCT FROM r.agent_rev::text)
                            THEN (r.outer_ws - 'acp') - 'privateBinding'
                            ELSE (r.outer_ws - 'acp') END
                   ) AS new_payload
            FROM roots r LEFT JOIN splits s ON s.commit_id = r.commit_id LEFT JOIN pre_ret pr ON pr.commit_id = r.commit_id
            LEFT JOIN bnd_ret br ON br.commit_id = r.commit_id LEFT JOIN post_act pa ON pa.commit_id = r.commit_id
        ),
        ws_checked AS (
            SELECT b.*,
                   (
                       pg_catalog.jsonb_typeof(b.new_payload->'window_state') IS DISTINCT FROM 'object'
                       OR b.new_payload#>'{window_state,v}' IS DISTINCT FROM '1'::jsonb
                       OR EXISTS (SELECT 1 FROM pg_catalog.jsonb_object_keys(b.new_payload->'window_state') k WHERE k NOT IN ('v','anchor','groups','privateBinding'))
                       OR (b.new_payload->'window_state' ? 'privateBinding' AND pg_catalog.jsonb_typeof(b.new_payload#>'{window_state,privateBinding}') IS DISTINCT FROM 'null'
                           AND (pg_catalog.jsonb_typeof(b.new_payload#>'{window_state,privateBinding}') IS DISTINCT FROM 'object'
                                OR coalesce(b.new_payload#>>'{window_state,privateBinding,protocol}','') !~ '[^[:space:]]'
                                OR coalesce(b.new_payload#>>'{window_state,privateBinding,providerId}','') !~ '[^[:space:]]'
                                OR coalesce(b.new_payload#>>'{window_state,privateBinding,model}','') !~ '[^[:space:]]'
                                OR coalesce(b.new_payload#>>'{window_state,privateBinding,generation}','') !~ '[^[:space:]]'
                                OR coalesce(b.new_payload#>>'{window_state,privateBinding,cwd,environmentId}','') !~ '[^[:space:]]'
                                OR coalesce(b.new_payload#>>'{window_state,privateBinding,cwd,path}','') !~ '[^[:space:]]'))
                       OR (b.new_payload->'window_state' ? 'anchor' AND pg_catalog.jsonb_typeof(b.new_payload#>'{window_state,anchor}') IS DISTINCT FROM 'null'
                           AND CASE WHEN pg_catalog.jsonb_typeof(b.new_payload#>'{window_state,anchor}') = 'number'
                                         AND (b.new_payload#>>'{window_state,anchor}') ~ '^(0|[1-9][0-9]{0,9})$'
                                         AND (b.new_payload#>>'{window_state,anchor}')::numeric <= 2147483647
                                    THEN (b.new_payload->'retained_items'->((b.new_payload#>>'{window_state,anchor}')::integer)->>'type') IS DISTINCT FROM 'IndexEvent.Steer.UserMessage'
                                    ELSE TRUE END)
                       OR (b.new_payload->'window_state' ? 'groups'
                           AND (pg_catalog.jsonb_typeof(b.new_payload#>'{window_state,groups}') IS DISTINCT FROM 'array'
                                OR EXISTS (
                                    SELECT 1 FROM (
                                        SELECT g,
                                               CASE WHEN pg_catalog.jsonb_typeof(g) = 'object' AND pg_catalog.jsonb_typeof(g->'first') = 'number' AND (g->>'first') ~ '^(0|[1-9][0-9]{0,9})$' THEN (g->>'first')::bigint END AS gf,
                                               CASE WHEN pg_catalog.jsonb_typeof(g) = 'object' AND pg_catalog.jsonb_typeof(g->'end') = 'number' AND (g->>'end') ~ '^(0|[1-9][0-9]{0,9})$' THEN (g->>'end')::bigint END AS ge,
                                               lag(CASE WHEN pg_catalog.jsonb_typeof(g) = 'object' AND pg_catalog.jsonb_typeof(g->'end') = 'number' AND (g->>'end') ~ '^(0|[1-9][0-9]{0,9})$' THEN (g->>'end')::bigint END) OVER (ORDER BY ord) AS prev_end
                                        FROM pg_catalog.jsonb_array_elements(b.new_payload#>'{window_state,groups}') WITH ORDINALITY AS t(g, ord)
                                    ) x
                                    WHERE pg_catalog.jsonb_typeof(x.g) IS DISTINCT FROM 'object' OR x.gf IS NULL OR x.ge IS NULL
                                       OR x.gf < 0 OR x.gf >= x.ge OR x.ge > pg_catalog.jsonb_array_length(b.new_payload->'active')
                                       OR (x.prev_end IS NOT NULL AND x.prev_end > x.gf)
                                       OR x.g->>'role' NOT IN ('inbound','generation','result','media','guide')
                                       OR x.g->>'status' NOT IN ('pending','unknown','covered')
                                       OR (x.g ? 'businessId' AND pg_catalog.jsonb_typeof(x.g->'businessId') IS DISTINCT FROM 'null' AND (pg_catalog.jsonb_typeof(x.g->'businessId') IS DISTINCT FROM 'string' OR coalesce(x.g->>'businessId','') !~ '[^[:space:]]'))
                                       OR (x.g ? 'providerId' AND pg_catalog.jsonb_typeof(x.g->'providerId') IS DISTINCT FROM 'null' AND (pg_catalog.jsonb_typeof(x.g->'providerId') IS DISTINCT FROM 'string' OR coalesce(x.g->>'providerId','') !~ '[^[:space:]]'))
                                       OR (x.g ? 'requestedModel' AND pg_catalog.jsonb_typeof(x.g->'requestedModel') IS DISTINCT FROM 'null' AND (pg_catalog.jsonb_typeof(x.g->'requestedModel') IS DISTINCT FROM 'string' OR coalesce(x.g->>'requestedModel','') !~ '[^[:space:]]'))
                                       OR (x.g ? 'callIds' AND (pg_catalog.jsonb_typeof(x.g->'callIds') IS DISTINCT FROM 'array'
                                           OR EXISTS (SELECT 1 FROM pg_catalog.jsonb_array_elements(x.g->'callIds') ci WHERE pg_catalog.jsonb_typeof(ci) IS DISTINCT FROM 'string' OR coalesce(ci#>>'{}','') !~ '[^[:space:]]')
                                           OR (SELECT count(*) <> count(DISTINCT (ci#>>'{}')) FROM pg_catalog.jsonb_array_elements(x.g->'callIds') ci)))
                                       OR (coalesce(CASE WHEN pg_catalog.jsonb_typeof(x.g->'callIds') = 'array' THEN pg_catalog.jsonb_array_length(x.g->'callIds') END, 0) = 0
                                           AND ((x.g ? 'providerId' AND pg_catalog.jsonb_typeof(x.g->'providerId') IS DISTINCT FROM 'null')
                                                OR (x.g ? 'requestedModel' AND pg_catalog.jsonb_typeof(x.g->'requestedModel') IS DISTINCT FROM 'null')))
                                )))
                   ) AS ws_bad
            FROM built b
        ),
        ins_bad AS (
            INSERT INTO pg_temp._v24_stage_block (agent_id, blocker_kind, commit_id, detail)
            SELECT w.agent_id, 'compaction_window_state_invalid', w.commit_id, pg_catalog.left(coalesce((w.new_payload->'window_state')::text, '<null>'), 200)
            FROM ws_checked w WHERE w.ws_bad
            ON CONFLICT DO NOTHING
            RETURNING commit_id
        )
        INSERT INTO pg_temp._v24_stage_patch (commit_id, agent_id, commit_index, part_index, commit_type, rewrite_kind, old_payload, new_payload, source_revert_clock)
        SELECT w.commit_id, w.agent_id, w.commit_index, w.part_index, 'CompactionPoint', 'compaction_window', w.old_payload, w.new_payload, w.agent_rev
        FROM ws_checked w WHERE NOT w.ws_bad
    $sql$, v_q);

    -- ------------------------------------------------------------------------
    -- 6. AcpNativeAsk (uses PRE-conversion Continuation.Acp)
    -- ------------------------------------------------------------------------
    EXECUTE pg_catalog.format($sql$
        CREATE TEMP TABLE _v24_latest_ask ON COMMIT DROP AS
        SELECT DISTINCT ON (c.agent_id) c.id AS ask_commit_id, c.agent_id, c.commit_index AS ask_index, c.part_index AS ask_part,
               c.payload AS ask_payload, l.revert_clock, l.cwd_environment, l.cwd_path, l.provider_config
        FROM pg_temp._v24_batch_commits c
        JOIN pg_temp._v24_live l ON l.agent_id = c.agent_id
        WHERE c.commit_type = 'Snapshot.AskUser'
        ORDER BY c.agent_id, c.commit_index DESC, c.part_index DESC
    $sql$, v_q);

    EXECUTE pg_catalog.format($sql$
        INSERT INTO pg_temp._v24_stage_block (agent_id, blocker_kind, commit_id, detail)
        SELECT DISTINCT la.agent_id, 'acp_native_ask_undelivered', la.ask_commit_id,
               pg_catalog.format('ask_id=%%s rev=%%s', coalesce(e.entry->>'ask_id','<null>'), la.revert_clock)
        FROM pg_temp._v24_latest_ask la
        CROSS JOIN LATERAL pg_catalog.jsonb_array_elements(
            CASE WHEN pg_catalog.jsonb_typeof(la.ask_payload->'entries') = 'array' THEN la.ask_payload->'entries' ELSE '[]'::jsonb END
        ) AS e(entry)
        WHERE e.entry#>>'{source,type}' = 'acp_native'
          AND (pg_catalog.jsonb_typeof(e.entry->'ask_id') IS DISTINCT FROM 'number' OR (e.entry->>'ask_id') !~ '^(0|[1-9][0-9]{0,18})$'
               OR (pg_catalog.jsonb_typeof(e.entry->'answer') = 'object'
                   AND (pg_catalog.jsonb_typeof(e.entry#>'{answer,resolved_revert_clock}') IS DISTINCT FROM 'number'
                        OR (e.entry#>>'{answer,resolved_revert_clock}') !~ '^(0|[1-9][0-9]{0,18})$'
                        OR CASE WHEN (e.entry#>>'{answer,resolved_revert_clock}') ~ '^(0|[1-9][0-9]{0,18})$'
                                THEN (e.entry#>>'{answer,resolved_revert_clock}')::numeric > la.revert_clock::numeric ELSE TRUE END
                        OR (e.entry#>'{answer,resolved_revert_clock}' = pg_catalog.to_jsonb(la.revert_clock)
                            AND NOT EXISTS (
                                SELECT 1 FROM pg_temp._v24_batch_commits d
                                WHERE d.agent_id = la.agent_id
                                  AND d.source_event_id IN (
                                      'event:agent:'||la.agent_id||':ask:'||la.revert_clock||':'||(e.entry->>'ask_id')||':resolved:'||la.agent_id,
                                      'agent:'||la.agent_id||':ask:'||la.revert_clock||':'||(e.entry->>'ask_id')||':resolved'
                                  )
                            )))))
        ON CONFLICT DO NOTHING
    $sql$, v_q);

    CREATE TEMP TABLE _v24_pending_acp ON COMMIT DROP AS
    WITH pending_rows AS (
        SELECT la.agent_id, la.ask_commit_id, la.ask_index, la.ask_part, la.ask_payload, la.revert_clock,
               la.cwd_environment, la.cwd_path, la.provider_config,
               CASE WHEN pg_catalog.jsonb_typeof(e.entry->'ask_id') = 'number' AND (e.entry->>'ask_id') ~ '^(0|[1-9][0-9]{0,18})$'
                    THEN (e.entry->>'ask_id')::bigint END AS ask_id,
               coalesce(e.entry->>'delivery_mode', 'steer_turn') AS delivery_mode,
               e.entry#>>'{source,external_session_id}' AS ext_session_id
        FROM pg_temp._v24_latest_ask la
        CROSS JOIN LATERAL pg_catalog.jsonb_array_elements(
            CASE WHEN pg_catalog.jsonb_typeof(la.ask_payload->'entries') = 'array' THEN la.ask_payload->'entries' ELSE '[]'::jsonb END
        ) AS e(entry)
        WHERE e.entry#>>'{source,type}' = 'acp_native'
          AND (e.entry->'answer' IS NULL OR pg_catalog.jsonb_typeof(e.entry->'answer') = 'null')
          AND NOT EXISTS (SELECT 1 FROM pg_temp._v24_stage_block b WHERE b.commit_id = la.ask_commit_id AND b.blocker_kind = 'acp_native_ask_undelivered')
    )
    SELECT agent_id, ask_commit_id, ask_index, ask_part, ask_payload, revert_clock, cwd_environment, cwd_path, provider_config,
           count(DISTINCT ext_session_id) AS ext_cnt, min(ext_session_id) AS ext_session_id,
           bool_and(ask_id IS NOT NULL AND delivery_mode = 'steer_turn' AND coalesce(ext_session_id,'') ~ '[^[:space:]]') AS shape_ok,
           array_agg(ask_id ORDER BY ask_id) AS pending_ask_ids
    FROM pending_rows
    GROUP BY agent_id, ask_commit_id, ask_index, ask_part, ask_payload, revert_clock, cwd_environment, cwd_path, provider_config;

    EXECUTE pg_catalog.format($sql$
        WITH latest_cp AS (
            SELECT DISTINCT ON (c.agent_id) c.agent_id, c.commit_index cp_idx, c.part_index cp_part
            FROM pg_temp._v24_batch_commits c JOIN pg_temp._v24_pending_acp pa ON pa.agent_id = c.agent_id
            WHERE c.commit_type = 'CompactionPoint' ORDER BY c.agent_id, c.commit_index DESC, c.part_index DESC
        ),
        latest_cont AS (
            SELECT DISTINCT ON (c.agent_id) c.agent_id, c.commit_index cont_idx, c.part_index cont_part, c.payload cont_payload
            FROM pg_temp._v24_batch_commits c JOIN pg_temp._v24_pending_acp pa ON pa.agent_id = c.agent_id
            WHERE c.commit_type = 'Continuation' ORDER BY c.agent_id, c.commit_index DESC, c.part_index DESC
        ),
        latest_set AS (
            SELECT DISTINCT ON (c.agent_id) c.agent_id, c.id set_id, c.commit_index set_idx, c.part_index set_part, c.payload set_payload
            FROM pg_temp._v24_batch_commits c JOIN pg_temp._v24_pending_acp pa ON pa.agent_id = c.agent_id
            WHERE c.commit_type = 'Snapshot.LlmSettings' ORDER BY c.agent_id, c.commit_index DESC, c.part_index DESC
        ),
        checked AS (
            SELECT pa.*, h.pre_state_index AS state_index, h.legacy_frontier AS frontier,
                   lc.cont_idx, lc.cont_part, lc.cont_payload, cp.cp_idx, cp.cp_part,
                   ls.set_id, ls.set_idx, ls.set_part, ls.set_payload,
                   (SELECT CASE WHEN count(*) > 0 AND bool_and(pg_catalog.jsonb_typeof(v) = 'number' AND (v#>>'{}') ~ '^(0|[1-9][0-9]{0,18})$')
                                THEN array_agg(
                                    CASE WHEN pg_catalog.jsonb_typeof(v) = 'number' AND (v#>>'{}') ~ '^(0|[1-9][0-9]{0,18})$' THEN (v#>>'{}')::bigint END
                                    ORDER BY CASE WHEN pg_catalog.jsonb_typeof(v) = 'number' AND (v#>>'{}') ~ '^(0|[1-9][0-9]{0,18})$' THEN (v#>>'{}')::bigint END
                                ) END
                    FROM pg_catalog.jsonb_array_elements(
                        CASE WHEN pg_catalog.jsonb_typeof(lc.cont_payload->'waitingForAskIds') = 'array' THEN lc.cont_payload->'waitingForAskIds' ELSE '[]'::jsonb END
                    ) v) AS handover_ask_ids
            FROM pg_temp._v24_pending_acp pa
            JOIN pg_temp._v24_hist h ON h.agent_id = pa.agent_id
            LEFT JOIN latest_cp cp ON cp.agent_id = pa.agent_id
            LEFT JOIN latest_cont lc ON lc.agent_id = pa.agent_id
            LEFT JOIN latest_set ls ON ls.agent_id = pa.agent_id
        ),
        classified AS (
            SELECT c.*,
                   (
                       NOT c.shape_ok OR c.ext_cnt <> 1 OR c.provider_config->>'type' IS DISTINCT FROM 'acp'
                       OR c.cont_payload->>'type' IS DISTINCT FROM 'Continuation.Acp'
                       OR (c.cp_idx IS NOT NULL AND (c.cont_idx, c.cont_part) <= (c.cp_idx, c.cp_part))
                       OR c.ask_index > c.cont_idx OR c.cont_idx < c.state_index OR c.set_id IS NULL
                       OR c.cont_payload->>'externalSessionId' IS DISTINCT FROM c.ext_session_id
                       OR c.cont_payload->>'clientConfigId' IS DISTINCT FROM (c.provider_config->>'clientConfigId')
                       OR c.cont_payload#>>'{cwd,environmentId}' IS DISTINCT FROM c.cwd_environment
                       OR c.cont_payload#>>'{cwd,path}' IS DISTINCT FROM c.cwd_path
                       OR c.handover_ask_ids IS NULL OR c.handover_ask_ids IS DISTINCT FROM c.pending_ask_ids
                       OR c.state_index IS NULL OR c.frontier IN ('tool_pending','await_pending','error')
                       OR (c.set_payload ? 'paused_through' AND pg_catalog.jsonb_typeof(c.set_payload->'paused_through') IS DISTINCT FROM 'null'
                           AND (pg_catalog.jsonb_typeof(c.set_payload->'paused_through') IS DISTINCT FROM 'number'
                                OR (c.set_payload->>'paused_through') !~ '^(0|[1-9][0-9]{0,18})$'))
                       OR EXISTS (SELECT 1 FROM pg_temp._v24_batch_commits t WHERE t.agent_id = c.agent_id AND t.commit_index > c.cont_idx AND t.commit_type IN ('IndexEvent.Steer','Resume','Completed.Failure'))
                       OR EXISTS (SELECT 1 FROM %1$s.pg_wakeup_outbox o WHERE o.agent_id = c.agent_id AND o.dead_letter_error IS NULL AND o.command_id LIKE ('event:agent:'||c.agent_id||':ask:'||c.revert_clock||':%%:resolved:'||c.agent_id))
                       OR EXISTS (SELECT 1 FROM %1$s.pending_events pe WHERE pe.payload IS NOT NULL AND pe.event_id LIKE ('agent:'||c.agent_id||':ask:'||c.revert_clock||':%%:resolved')
                                  AND NOT EXISTS (SELECT 1 FROM pg_temp._v24_batch_commits d WHERE d.agent_id = c.agent_id AND d.source_event_id IN ('event:'||pe.event_id||':'||c.agent_id, pe.event_id)))
                   ) AS bad
            FROM checked c
        ),
        ins_bad AS (
            INSERT INTO pg_temp._v24_stage_block (agent_id, blocker_kind, commit_id, detail)
            SELECT c.agent_id, 'acp_native_ask_unproven', c.ask_commit_id,
                   pg_catalog.format('ext_cnt=%%s cont=%%s state_idx=%%s frontier=%%s', c.ext_cnt, coalesce(c.cont_payload->>'type','<none>'), coalesce(c.state_index::text,'<null>'), coalesce(c.frontier,'<null>'))
            FROM classified c WHERE c.bad
            ON CONFLICT DO NOTHING
            RETURNING agent_id
        ),
        ins_ask AS (
            INSERT INTO pg_temp._v24_stage_patch (commit_id, agent_id, commit_index, part_index, commit_type, rewrite_kind, old_payload, new_payload, source_revert_clock)
            SELECT c.ask_commit_id, c.agent_id, c.ask_index, c.ask_part, 'Snapshot.AskUser', 'unbind_acp_native_ask', c.ask_payload,
                   pg_catalog.jsonb_set(c.ask_payload, '{entries}', (
                       SELECT pg_catalog.jsonb_agg(
                           CASE WHEN e.entry#>>'{source,type}' = 'acp_native' AND (e.entry->'answer' IS NULL OR pg_catalog.jsonb_typeof(e.entry->'answer') = 'null')
                                THEN e.entry - 'source' ELSE e.entry END ORDER BY e.ord
                       ) FROM pg_catalog.jsonb_array_elements(c.ask_payload->'entries') WITH ORDINALITY AS e(entry, ord)
                   ), true),
                   c.revert_clock
            FROM classified c WHERE NOT c.bad
            RETURNING agent_id
        )
        INSERT INTO pg_temp._v24_stage_patch (commit_id, agent_id, commit_index, part_index, commit_type, rewrite_kind, old_payload, new_payload, source_revert_clock)
        SELECT c.set_id, c.agent_id, c.set_idx, c.set_part, 'Snapshot.LlmSettings', 'pause_unbound_acp_ask', c.set_payload,
               pg_catalog.jsonb_set(
                   c.set_payload,
                   '{paused_through}',
                   pg_catalog.to_jsonb(GREATEST(
                       CASE WHEN (c.set_payload->>'paused_through') ~ '^(0|[1-9][0-9]{0,18})$' THEN (c.set_payload->>'paused_through')::bigint ELSE 0 END,
                       c.state_index
                   )),
                   true
               ),
               c.revert_clock
        FROM classified c
        WHERE NOT c.bad
          AND (CASE WHEN (c.set_payload->>'paused_through') ~ '^(0|[1-9][0-9]{0,18})$' THEN (c.set_payload->>'paused_through')::bigint ELSE 0 END) < c.state_index
    $sql$, v_q);

    -- ------------------------------------------------------------------------
    -- 7. Continuation family cleanup (publicity flip caught in step 10!)
    -- ------------------------------------------------------------------------
    INSERT INTO pg_temp._v24_stage_block (agent_id, blocker_kind, commit_id, detail)
    SELECT c.agent_id, 'continuation_invalid', c.id,
           pg_catalog.format('idx=%s type=%s', c.commit_index, coalesce(c.payload->>'type','<null>'))
    FROM pg_temp._v24_batch_commits c
    WHERE c.commit_type = 'Continuation'
      AND (c.payload->>'type' NOT IN ('Continuation.Invalid','Continuation.Responses','Continuation.Acp','Continuation.Gemini')
           OR (c.payload->>'type' = 'Continuation.Invalid' AND EXISTS (SELECT 1 FROM pg_catalog.jsonb_object_keys(c.payload) k WHERE k NOT IN ('type','reason','historyUpperBound')))
           OR (c.payload->>'type' = 'Continuation.Gemini' AND EXISTS (SELECT 1 FROM pg_catalog.jsonb_object_keys(c.payload) k WHERE k NOT IN ('type','interactionId','scope','historyDigest'))))
    ON CONFLICT DO NOTHING;

    WITH latest_cp AS (
        SELECT DISTINCT ON (c.agent_id) c.agent_id, c.commit_index cp_idx, c.part_index cp_part
        FROM pg_temp._v24_batch_commits c
        WHERE c.commit_type = 'CompactionPoint' ORDER BY c.agent_id, c.commit_index DESC, c.part_index DESC
    ),
    latest_set AS (
        SELECT DISTINCT ON (c.agent_id) c.agent_id, c.payload set_payload
        FROM pg_temp._v24_batch_commits c
        WHERE c.commit_type = 'Snapshot.LlmSettings' ORDER BY c.agent_id, c.commit_index DESC, c.part_index DESC
    ),
    cand AS (
        SELECT c.id, c.agent_id, c.commit_index, c.part_index, c.payload, l.revert_clock AS source_revert_clock,
               CASE
                   WHEN c.payload->>'type' = 'Continuation.Invalid' THEN
                       CASE WHEN c.payload ? 'historyUpperBound' THEN c.payload - 'historyUpperBound' ELSE c.payload END
                   WHEN c.payload->>'type' = 'Continuation.Responses' THEN
                       pg_catalog.jsonb_build_object('type', 'Continuation.Invalid', 'reason', 'legacy_responses_retired')
                   WHEN c.payload->>'type' = 'Continuation.Acp' THEN
                       pg_catalog.jsonb_build_object('type', 'Continuation.Invalid', 'reason', 'legacy_acp_retired')
                   WHEN c.payload->>'type' = 'Continuation.Gemini' THEN
                       CASE WHEN coalesce(c.payload->>'interactionId','') ~ '[^[:space:]]'
                                 AND coalesce(c.payload->>'scope','') ~ '[^[:space:]]'
                                 AND coalesce(c.payload->>'historyDigest','') ~ '[^[:space:]]'
                                 AND l.provider_config->>'type' = 'gemini_interactions'
                                 AND (cp.cp_idx IS NULL OR (c.commit_index, c.part_index) > (cp.cp_idx, cp.cp_part))
                                 AND CASE WHEN pg_catalog.jsonb_typeof(ls.set_payload->'privateInvalidThrough') = 'object' THEN
                                         pg_catalog.jsonb_typeof(ls.set_payload#>'{privateInvalidThrough,commitIndex}') = 'number'
                                         AND (ls.set_payload#>>'{privateInvalidThrough,commitIndex}') ~ '^[1-9][0-9]{0,18}$'
                                         AND pg_catalog.jsonb_typeof(ls.set_payload#>'{privateInvalidThrough,partIndex}') = 'number'
                                         AND (ls.set_payload#>>'{privateInvalidThrough,partIndex}') ~ '^(0|[1-9][0-9]{0,9})$'
                                         AND ((ls.set_payload#>>'{privateInvalidThrough,commitIndex}')::bigint < c.commit_index
                                              OR ((ls.set_payload#>>'{privateInvalidThrough,commitIndex}')::bigint = c.commit_index
                                                  AND (ls.set_payload#>>'{privateInvalidThrough,partIndex}')::bigint < c.part_index))
                                     ELSE TRUE END
                                 AND EXISTS (SELECT 1 FROM pg_temp._v24_batch_commits g WHERE g.agent_id = c.agent_id AND g.commit_index = c.commit_index AND g.commit_type = 'Log.Other' AND g.payload->>'type' = 'Log.Other.GeminiModelSteps' AND g.payload->>'scope' = c.payload->>'scope')
                                 AND EXISTS (SELECT 1 FROM pg_temp._v24_batch_commits s WHERE s.agent_id = c.agent_id AND s.commit_index = c.commit_index AND (s.commit_type = 'Completed.Success' OR (s.commit_type IN ('Log.ProviderRequest','Log.Other') AND s.payload#>>'{diagnostics,responses,outcome}' = 'Gemini:Success')))
                                 AND NOT EXISTS (SELECT 1 FROM pg_temp._v24_batch_commits f WHERE f.agent_id = c.agent_id AND f.commit_index = c.commit_index AND (f.commit_type = 'Completed.Failure' OR (f.commit_type = 'IndexEvent.Steer' AND f.payload->>'type' = 'IndexEvent.Steer.TurnAborted')))
                            THEN c.payload
                            ELSE pg_catalog.jsonb_build_object('type', 'Continuation.Invalid', 'reason', 'legacy_gemini_invalidated') END
               END AS new_payload
        FROM pg_temp._v24_batch_commits c
        JOIN pg_temp._v24_live l ON l.agent_id = c.agent_id
        LEFT JOIN latest_cp cp ON cp.agent_id = c.agent_id
        LEFT JOIN latest_set ls ON ls.agent_id = c.agent_id
        WHERE c.commit_type = 'Continuation'
          AND NOT EXISTS (SELECT 1 FROM pg_temp._v24_stage_block b WHERE b.commit_id = c.id AND b.blocker_kind = 'continuation_invalid')
    )
    INSERT INTO pg_temp._v24_stage_patch (commit_id, agent_id, commit_index, part_index, commit_type, rewrite_kind, old_payload, new_payload, source_revert_clock)
    SELECT id, agent_id, commit_index, part_index, 'Continuation', 'continuation_cleanup', payload, new_payload, source_revert_clock
    FROM cand WHERE new_payload IS DISTINCT FROM payload;

    -- ------------------------------------------------------------------------
    -- 8. PendingSpawnTerminal.started_at backfill along contiguous binding runs
    -- ------------------------------------------------------------------------
    CREATE TEMP TABLE _v24_pend_snaps ON COMMIT DROP AS
    SELECT c.id AS commit_id, c.agent_id, c.commit_index, c.part_index, c.created_at, c.payload,
           l.revert_clock AS source_revert_clock,
           row_number() OVER (PARTITION BY c.agent_id ORDER BY c.commit_index, c.part_index) AS snap_ord
    FROM pg_temp._v24_batch_commits c
    JOIN pg_temp._v24_live l ON l.agent_id = c.agent_id
    WHERE c.commit_type = 'Snapshot.PendingTools';

    CREATE TEMP TABLE _v24_term_items ON COMMIT DROP AS
    SELECT s.commit_id, s.agent_id, s.created_at, s.snap_ord, e.ord::integer AS item_ord,
           e.item->>'type' AS item_type, e.item->>'call_id' AS call_id,
           (e.item ? 'item_id' AND pg_catalog.jsonb_typeof(e.item->'item_id') <> 'null') AS has_item_id,
           coalesce(e.item->>'item_id','') AS item_id, e.item->'arguments' AS arguments_json,
           e.item->>'terminal_id' AS terminal_id, e.item->>'dispatch_ticket' AS dispatch_ticket, e.item->>'started_at' AS started_at
    FROM pg_temp._v24_pend_snaps s
    CROSS JOIN LATERAL pg_catalog.jsonb_array_elements(
        CASE WHEN pg_catalog.jsonb_typeof(s.payload->'items') = 'array' THEN s.payload->'items' ELSE '[]'::jsonb END
    ) WITH ORDINALITY AS e(item, ord)
    WHERE e.item->>'type' IN ('spawn_terminal', 'spawn_terminal_await');

    INSERT INTO pg_temp._v24_stage_block (agent_id, blocker_kind, commit_id, detail)
    SELECT DISTINCT agent_id, 'terminal_binding_invalid', commit_id,
           pg_catalog.format('ord=%s type=%s call=%s', item_ord, item_type, coalesce(call_id,'<null>'))
    FROM pg_temp._v24_term_items
    WHERE coalesce(call_id,'') = '' OR arguments_json IS NULL
       OR (item_type = 'spawn_terminal' AND (
           (terminal_id IS NULL) <> (dispatch_ticket IS NULL) OR (terminal_id IS NULL AND started_at IS NOT NULL)
           OR (dispatch_ticket IS NOT NULL AND dispatch_ticket !~ '[^[:space:]]')
           OR (started_at IS NOT NULL AND CASE WHEN started_at ~ '^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(\.[0-9]{1,9})?(Z|[+-][0-9]{2}:[0-9]{2})$'
                                               THEN NOT pg_catalog.isfinite(started_at::timestamptz) ELSE TRUE END)))
       OR (item_type = 'spawn_terminal_await' AND (
           coalesce(terminal_id,'') = '' OR started_at IS NULL
           OR CASE WHEN started_at ~ '^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(\.[0-9]{1,9})?(Z|[+-][0-9]{2}:[0-9]{2})$'
                   THEN NOT pg_catalog.isfinite(started_at::timestamptz) ELSE TRUE END))
    ON CONFLICT DO NOTHING;

    INSERT INTO pg_temp._v24_stage_block (agent_id, blocker_kind, commit_id, detail)
    SELECT min(agent_id), 'terminal_binding_invalid', commit_id, pg_catalog.format('dup call=%s cnt=%s', call_id, count(*))
    FROM pg_temp._v24_term_items
    WHERE item_type = 'spawn_terminal'
    GROUP BY commit_id, call_id, has_item_id, item_id HAVING count(*) > 1
    ON CONFLICT DO NOTHING;

    CREATE TEMP TABLE _v24_term_runs ON COMMIT DROP AS
    WITH bound AS (
        SELECT *, snap_ord - row_number() OVER (PARTITION BY agent_id, call_id, has_item_id, item_id, terminal_id, dispatch_ticket ORDER BY snap_ord) AS run_grp
        FROM pg_temp._v24_term_items
        WHERE item_type = 'spawn_terminal' AND terminal_id IS NOT NULL
          AND NOT EXISTS (SELECT 1 FROM pg_temp._v24_stage_block b WHERE b.commit_id = _v24_term_items.commit_id AND b.blocker_kind = 'terminal_binding_invalid')
    ),
    run_meta AS (
        SELECT agent_id, call_id, has_item_id, item_id, terminal_id, dispatch_ticket, run_grp, min(snap_ord) AS first_snap_ord,
               count(*) FILTER (WHERE started_at IS NULL) AS missing_cnt,
               count(DISTINCT started_at) FILTER (WHERE started_at IS NOT NULL) AS distinct_started_cnt,
               min(started_at) FILTER (WHERE started_at IS NOT NULL) AS existing_started_at
        FROM bound GROUP BY agent_id, call_id, has_item_id, item_id, terminal_id, dispatch_ticket, run_grp
    )
    SELECT b.commit_id, b.agent_id, b.item_ord, b.call_id, b.terminal_id, b.started_at, (b.arguments_json = f.arguments_json) AS args_same,
           m.first_snap_ord, m.missing_cnt, m.distinct_started_cnt, m.existing_started_at, f.created_at AS first_bound_created_at,
           EXISTS (
               SELECT 1 FROM pg_temp._v24_term_items prev
               WHERE prev.agent_id = b.agent_id AND prev.snap_ord = m.first_snap_ord - 1 AND prev.item_type = 'spawn_terminal'
                 AND prev.call_id = b.call_id AND prev.has_item_id = b.has_item_id AND prev.item_id = b.item_id
                 AND prev.arguments_json = f.arguments_json AND prev.terminal_id IS NULL AND prev.dispatch_ticket IS NULL AND prev.started_at IS NULL
           ) AS has_pred
    FROM bound b
    JOIN run_meta m ON (m.agent_id,m.call_id,m.has_item_id,m.item_id,m.terminal_id,m.dispatch_ticket,m.run_grp)
                     = (b.agent_id,b.call_id,b.has_item_id,b.item_id,b.terminal_id,b.dispatch_ticket,b.run_grp)
    JOIN bound f ON (f.agent_id,f.call_id,f.has_item_id,f.item_id,f.terminal_id,f.dispatch_ticket,f.snap_ord)
                  = (m.agent_id,m.call_id,m.has_item_id,m.item_id,m.terminal_id,m.dispatch_ticket,m.first_snap_ord);

    INSERT INTO pg_temp._v24_stage_block (agent_id, blocker_kind, commit_id, detail)
    SELECT DISTINCT agent_id, 'terminal_binding_invalid', commit_id,
           pg_catalog.format('call=%s term=%s pred=%s distinct=%s args_same=%s', call_id, terminal_id, has_pred, distinct_started_cnt, args_same)
    FROM pg_temp._v24_term_runs
    WHERE distinct_started_cnt > 1 OR NOT args_same
       OR (missing_cnt > 0 AND (
           NOT has_pred OR NOT pg_catalog.isfinite(first_bound_created_at)
           OR (existing_started_at IS NOT NULL AND existing_started_at::timestamptz IS DISTINCT FROM first_bound_created_at)))
    ON CONFLICT DO NOTHING;

    WITH patches AS (
        SELECT commit_id, item_ord,
               pg_catalog.to_char(first_bound_created_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"') AS fill_at
        FROM pg_temp._v24_term_runs r
        WHERE r.started_at IS NULL
          AND NOT EXISTS (SELECT 1 FROM pg_temp._v24_stage_block b WHERE b.commit_id = r.commit_id AND b.blocker_kind = 'terminal_binding_invalid')
    ),
    affected AS (SELECT DISTINCT commit_id FROM patches)
    INSERT INTO pg_temp._v24_stage_patch (commit_id, agent_id, commit_index, part_index, commit_type, rewrite_kind, old_payload, new_payload, source_revert_clock)
    SELECT s.commit_id, s.agent_id, s.commit_index, s.part_index, 'Snapshot.PendingTools', 'backfill_terminal_started_at', s.payload,
           pg_catalog.jsonb_set(s.payload, '{items}', (
               SELECT pg_catalog.jsonb_agg(
                   CASE WHEN p.fill_at IS NOT NULL THEN pg_catalog.jsonb_set(e.item, '{started_at}', pg_catalog.to_jsonb(p.fill_at), true) ELSE e.item END
                   ORDER BY e.ord
               )
               FROM pg_catalog.jsonb_array_elements(s.payload->'items') WITH ORDINALITY AS e(item, ord)
               LEFT JOIN patches p ON p.commit_id = s.commit_id AND p.item_ord = e.ord::integer
           ), true),
           s.source_revert_clock
    FROM pg_temp._v24_pend_snaps s JOIN affected a ON a.commit_id = s.commit_id;

    -- ------------------------------------------------------------------------
    -- 9. Log.ProviderRequest.Response, Log.Other.ResponsesObservation & Retry
    --    (shared leaf transformer — strict positive P1-06 proof, zero silent loss)
    -- ------------------------------------------------------------------------
    INSERT INTO pg_temp._v24_stage_block (agent_id, blocker_kind, commit_id, detail)
    SELECT c.agent_id, 'log_diagnostics_invalid', c.id,
           pg_catalog.format('commit_type=%s ptype=%s', c.commit_type, coalesce(c.payload->>'type','<null>'))
    FROM pg_temp._v24_batch_commits c
    WHERE (c.commit_type = 'Log.ProviderRequest' AND c.payload->>'type' NOT IN ('Log.ProviderRequest.Usage','Log.ProviderRequest.Response'))
       OR (c.commit_type = 'Log.Other' AND c.payload->>'type' NOT IN ('Log.Other.ResponsesObservation','Log.Other.Retry','Log.Other.GeminiModelSteps','Log.Other.SwitchEvidence','Log.Other.LegacyToolArchive'))
    ON CONFLICT DO NOTHING;

    WITH xform AS (
        SELECT c.id, c.agent_id, c.commit_index, c.part_index, c.commit_type, c.payload,
               l.revert_clock AS source_revert_clock,
               x.new_payload, x.blocker_kind, x.blocker_detail
        FROM pg_temp._v24_batch_commits c
        JOIN pg_temp._v24_live l ON l.agent_id = c.agent_id
        CROSS JOIN LATERAL pg_temp.kodex_v24_transform_leaf_payload(c.commit_type, c.payload, FALSE) AS x
        WHERE ((c.commit_type = 'Log.ProviderRequest' AND c.payload->>'type' = 'Log.ProviderRequest.Response')
               OR (c.commit_type = 'Log.Other' AND c.payload->>'type' IN ('Log.Other.ResponsesObservation', 'Log.Other.Retry')))
          AND NOT EXISTS (SELECT 1 FROM pg_temp._v24_stage_block b WHERE b.commit_id = c.id)
    ),
    ins_blk AS (
        INSERT INTO pg_temp._v24_stage_block (agent_id, blocker_kind, commit_id, detail)
        SELECT id_row.agent_id, id_row.blocker_kind, id_row.id, coalesce(id_row.blocker_detail, '')
        FROM xform id_row
        WHERE id_row.blocker_kind IS NOT NULL
        ON CONFLICT DO NOTHING
        RETURNING commit_id
    )
    INSERT INTO pg_temp._v24_stage_patch (commit_id, agent_id, commit_index, part_index, commit_type, rewrite_kind, old_payload, new_payload, source_revert_clock)
    SELECT id, agent_id, commit_index, part_index, commit_type,
           CASE
               WHEN payload->>'type' = 'Log.ProviderRequest.Response' THEN 'clean_response_diagnostics'
               WHEN payload->>'type' = 'Log.Other.ResponsesObservation' THEN 'clean_observation_diagnostics'
               ELSE 'clean_retry_diagnostics'
           END,
           payload, new_payload, source_revert_clock
    FROM xform
    WHERE blocker_kind IS NULL AND new_payload IS DISTINCT FROM payload;

    -- ------------------------------------------------------------------------
    -- 10. Independent diff-auth gate + E-phase full candidate residual gate +
    --     publicity parity gate + persist sparse patches, blockers, coverage
    -- ------------------------------------------------------------------------
    -- 10a. Verify every staged patch mutates ONLY authorized fields (P1-06 / P2-A).
    INSERT INTO pg_temp._v24_stage_block (agent_id, blocker_kind, commit_id, detail)
    SELECT p.agent_id, 'unauthorized_patch_diff', p.commit_id,
           pg_catalog.format('kind=%s err=%s', p.rewrite_kind, d.err)
    FROM pg_temp._v24_stage_patch p
    CROSS JOIN LATERAL (SELECT pg_temp.kodex_v24_verify_patch_authorized_diff(p.commit_type, p.rewrite_kind, p.old_payload, p.new_payload, p.agent_id, p.source_revert_clock) AS err) d
    WHERE d.err IS NOT NULL
    ON CONFLICT DO NOTHING;

    -- 10b. Independent O-equivalent residual scan across ALL candidate post-images
    --      (both patched and unpatched rows) of every live agent in this batch (P1-05).
    INSERT INTO pg_temp._v24_stage_block (agent_id, blocker_kind, commit_id, detail)
    SELECT c.agent_id, 'target_residual_violation', c.id,
           pg_catalog.format('commit_type=%s patched=%s err=%s', c.commit_type, (p.commit_id IS NOT NULL), r.err)
    FROM pg_temp._v24_batch_commits c
    LEFT JOIN pg_temp._v24_stage_patch p ON p.commit_id = c.id
    CROSS JOIN LATERAL (
        SELECT pg_temp.kodex_v24_check_target_payload_residuals(c.commit_type, coalesce(p.new_payload, c.payload)) AS err
    ) r
    WHERE r.err IS NOT NULL
      AND NOT EXISTS (SELECT 1 FROM pg_temp._v24_stage_block b WHERE b.commit_id = c.id)
    ON CONFLICT DO NOTHING;

    EXECUTE pg_catalog.format($sql$
        WITH checked_pub AS (
            SELECT p.*,
                   %1$s.is_public_agent_commit(p.commit_type, p.old_payload) AS old_pub,
                   %1$s.is_public_agent_commit(p.commit_type, p.new_payload) AS new_pub
            FROM pg_temp._v24_stage_patch p
            WHERE NOT EXISTS (SELECT 1 FROM pg_temp._v24_stage_block b WHERE b.commit_id = p.commit_id)
        ),
        ins_pub_bad AS (
            INSERT INTO pg_temp._v24_stage_block (agent_id, blocker_kind, commit_id, detail)
            SELECT cp.agent_id, 'publicity_flip', cp.commit_id,
                   pg_catalog.format('kind=%%s old_type=%%s new_type=%%s old_pub=%%s new_pub=%%s',
                       cp.rewrite_kind, cp.old_payload->>'type', cp.new_payload->>'type', cp.old_pub, cp.new_pub)
            FROM checked_pub cp
            WHERE cp.old_pub IS DISTINCT FROM cp.new_pub
            ON CONFLICT DO NOTHING
            RETURNING commit_id
        )
        INSERT INTO %1$s.kodex_v24_commit_patch (
            commit_id, agent_id, commit_index, part_index, commit_type, rewrite_kind,
            old_payload, new_payload, old_payload_sha256, new_payload_sha256, old_is_public, new_is_public,
            source_revert_clock
        )
        SELECT cp.commit_id, cp.agent_id, cp.commit_index, cp.part_index, cp.commit_type, cp.rewrite_kind,
               cp.old_payload, cp.new_payload,
               pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(cp.old_payload::text, 'UTF8')), 'hex'),
               pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(cp.new_payload::text, 'UTF8')), 'hex'),
               cp.old_pub, cp.new_pub, cp.source_revert_clock
        FROM checked_pub cp
        WHERE cp.old_pub = cp.new_pub
    $sql$, v_q);
    GET DIAGNOSTICS v_patch_cnt = ROW_COUNT;

    EXECUTE pg_catalog.format($sql$
        INSERT INTO %1$s.kodex_v24_blocker (agent_id, blocker_kind, commit_id, detail, detected_at)
        SELECT agent_id, blocker_kind, commit_id, detail, pg_catalog.clock_timestamp()
        FROM pg_temp._v24_stage_block
    $sql$, v_q);
    GET DIAGNOSTICS v_block_cnt = ROW_COUNT;

    EXECUTE pg_catalog.format($sql$
        WITH pagg AS (
            SELECT p.agent_id,
                   count(*)::bigint AS patch_cnt,
                   coalesce(sum(pg_catalog.octet_length(p.old_payload::text)::bigint + pg_catalog.octet_length(p.new_payload::text)::bigint), 0::bigint) AS patch_bytes
            FROM %1$s.kodex_v24_commit_patch p
            JOIN pg_temp._v24_live l ON l.agent_id = p.agent_id
            GROUP BY p.agent_id
        )
        INSERT INTO %1$s.kodex_v24_agent_coverage (
            agent_id, parent_agent_id, root_agent_id, durable_phase, has_pending_ask,
            head_commit_index, activity_at, child_count, legacy_frontier,
            pre_state_index, pre_state_type, pre_pending_index,
            commit_count, patch_count, patch_bytes, evaluated_at
        )
        SELECT l.agent_id, l.parent_agent_id, t.root_agent_id, h.durable_phase, h.has_pending_ask,
               h.head_commit_index, h.activity_at, t.child_count, h.legacy_frontier,
               h.pre_state_index, h.pre_state_type, h.pre_pending_index,
               h.commit_count, coalesce(pa.patch_cnt, 0::bigint), coalesce(pa.patch_bytes, 0::bigint),
               pg_catalog.clock_timestamp()
        FROM pg_temp._v24_live l
        JOIN pg_temp._v24_tree t ON t.agent_id = l.agent_id
        JOIN pg_temp._v24_hist h ON h.agent_id = l.agent_id
        LEFT JOIN pagg pa ON pa.agent_id = l.agent_id
    $sql$, v_q);

    RETURN QUERY SELECT v_live_cnt, v_dead_cnt, v_patch_cnt, v_block_cnt, v_scanned_bytes;
END
$fn$;

-- Consume up to p_limit rows from kodex_v24_dirty via DELETE RETURNING (Statement 1),
-- resolve full recursive dependent agent set on a NEW READ COMMITTED snapshot (Statement 2),
-- and enforce hard byte budgets on the exact resolved closure AND actual scanned_bytes BEFORE
-- returning (raising rolls back the entire tx, preserving dequeued dirty rows per P2-03).
CREATE OR REPLACE FUNCTION pg_temp.kodex_v24_consume_dirty_batch(
    p_schema TEXT,
    p_pos_sha TEXT,
    p_limit INTEGER,
    p_remaining_bytes BIGINT,
    p_max_bytes BIGINT
)
RETURNS TABLE (
    popped_dirty BIGINT,
    affected_agents INTEGER,
    evaluated_agents INTEGER,
    deleted_agents INTEGER,
    patches_written BIGINT,
    blockers_written BIGINT,
    scanned_bytes BIGINT
)
LANGUAGE plpgsql
SET search_path = pg_catalog, pg_temp
AS $fn$
DECLARE
    v_q TEXT := pg_catalog.quote_ident(p_schema);
    v_popped BIGINT := 0;
    v_ids INTEGER[];
    v_actual_bytes BIGINT := 0;
    v_res RECORD;
BEGIN
    IF p_max_bytes IS NULL OR p_remaining_bytes IS NULL OR p_max_bytes < 0 OR p_remaining_bytes < 0 THEN
        RAISE EXCEPTION 'kodex_v24_consume_dirty_batch requires non-null non-negative remaining/max byte budgets (remaining=%, max=%).',
            p_remaining_bytes, p_max_bytes;
    END IF;
    DROP TABLE IF EXISTS pg_temp._v24_popped_dirty;
    CREATE TEMP TABLE _v24_popped_dirty (
        agent_id INTEGER,
        related_agent_id INTEGER,
        commit_id BIGINT,
        source_table TEXT NOT NULL
    ) ON COMMIT DROP;

    -- Statement 1: atomically dequeue a bounded slice via TidScan (zero unique contention, zero SKIP LOCKED).
    EXECUTE pg_catalog.format($sql$
        WITH slice AS (
            SELECT ctid FROM %1$s.kodex_v24_dirty LIMIT $1
        ),
        del AS (
            DELETE FROM %1$s.kodex_v24_dirty d
            USING slice s
            WHERE d.ctid = s.ctid
            RETURNING d.agent_id, d.related_agent_id, d.commit_id, d.source_table
        )
        INSERT INTO pg_temp._v24_popped_dirty (agent_id, related_agent_id, commit_id, source_table)
        SELECT agent_id, related_agent_id, commit_id, source_table FROM del
    $sql$, v_q) USING p_limit;
    GET DIAGNOSTICS v_popped = ROW_COUNT;

    IF v_popped = 0 THEN
        RETURN QUERY SELECT 0::bigint, 0, 0, 0, 0::bigint, 0::bigint, 0::bigint;
        RETURN;
    END IF;

    -- Statement 2 (fresh RC snapshot strictly AFTER Statement 1):
    -- resolve direct agents, parent/old-parent agents, commit_id/patch owners, and full recursive subtrees.
    EXECUTE pg_catalog.format($sql$
        WITH RECURSIVE direct_ids(aid) AS (
            SELECT agent_id FROM pg_temp._v24_popped_dirty WHERE agent_id IS NOT NULL
            UNION
            SELECT related_agent_id FROM pg_temp._v24_popped_dirty WHERE related_agent_id IS NOT NULL
            UNION
            SELECT c.agent_id FROM pg_temp._v24_popped_dirty d JOIN %1$s.agent_commits c ON c.id = d.commit_id WHERE d.commit_id IS NOT NULL
            UNION
            SELECT p.agent_id FROM pg_temp._v24_popped_dirty d JOIN %1$s.kodex_v24_commit_patch p ON p.commit_id = d.commit_id WHERE d.commit_id IS NOT NULL
        ),
        agent_events(aid) AS (
            SELECT DISTINCT agent_id FROM pg_temp._v24_popped_dirty WHERE source_table = 'agents' AND agent_id IS NOT NULL
        ),
        subtrees(aid, depth) AS (
            SELECT ae.aid, 0 FROM agent_events ae
            UNION
            SELECT ch.agent_id, s.depth + 1
            FROM subtrees s
            JOIN %1$s.agents ch ON ch.parent_agent_id = s.aid
            WHERE s.depth < 1024
        ),
        parents(aid) AS (
            SELECT a.parent_agent_id FROM %1$s.agents a JOIN agent_events ae ON ae.aid = a.agent_id WHERE a.parent_agent_id IS NOT NULL
            UNION
            SELECT cov.parent_agent_id FROM %1$s.kodex_v24_agent_coverage cov JOIN agent_events ae ON ae.aid = cov.agent_id WHERE cov.parent_agent_id IS NOT NULL
        ),
        all_ids(aid) AS (
            SELECT aid FROM direct_ids
            UNION SELECT aid FROM subtrees
            UNION SELECT aid FROM parents
        )
        SELECT pg_catalog.array_agg(s.aid ORDER BY s.aid)
        FROM (SELECT DISTINCT aid FROM all_ids WHERE aid IS NOT NULL AND aid >= 0) AS s
    $sql$, v_q) INTO v_ids;

    IF v_ids IS NULL OR coalesce(pg_catalog.array_length(v_ids, 1), 0) = 0 THEN
        RETURN QUERY SELECT v_popped, 0, 0, 0, 0::bigint, 0::bigint, 0::bigint;
        RETURN;
    END IF;

    -- P2-03 / P2-B: pre-check resolved recursive closure BEFORE materializing _v24_batch_commits;
    -- raising aborts tx atomically & preserves all dequeued dirty rows.
    EXECUTE pg_catalog.format(
        'SELECT coalesce(sum(pg_catalog.octet_length(c.payload::text)::bigint), 0::bigint) FROM %1$s.agent_commits c WHERE c.agent_id = ANY($1)',
        v_q
    ) INTO STRICT v_actual_bytes USING v_ids;

    IF v_actual_bytes > p_max_bytes THEN
        RAISE EXCEPTION 'E_BUDGET_TOO_SMALL_LOCK_TICKET: resolved dirty closure (% agents, % dirty rows, % bytes) exceeds signed expand_max_bytes=%; transaction rolled back preserving dirty rows.',
            pg_catalog.array_length(v_ids, 1), v_popped, v_actual_bytes, p_max_bytes;
    END IF;
    IF v_actual_bytes > p_remaining_bytes THEN
        RAISE EXCEPTION 'E_BUDGET_EXCEEDED_LOCK_TICKET: resolved dirty closure (% agents, % dirty rows, % bytes) exceeds remaining expand_max_bytes=% (max=%); transaction rolled back preserving dirty rows; stop ticket, confirm quiescence, and authorize continuation.',
            pg_catalog.array_length(v_ids, 1), v_popped, v_actual_bytes, p_remaining_bytes, p_max_bytes;
    END IF;

    SELECT * INTO STRICT v_res
    FROM pg_temp.kodex_v24_eval_agents(p_schema, v_ids, p_pos_sha, p_remaining_bytes, p_max_bytes);

    -- P2-03 / P2-B: belt-and-suspenders re-check of exact materialized scanned_bytes before returning.
    IF v_res.scanned_bytes > p_max_bytes THEN
        RAISE EXCEPTION 'E_BUDGET_TOO_SMALL_LOCK_TICKET: actual dirty closure scanned % bytes (% agents, % dirty rows), exceeding signed expand_max_bytes=%; transaction rolled back preserving dirty rows.',
            v_res.scanned_bytes, pg_catalog.array_length(v_ids, 1), v_popped, p_max_bytes;
    END IF;
    IF v_res.scanned_bytes > p_remaining_bytes THEN
        RAISE EXCEPTION 'E_BUDGET_EXCEEDED_LOCK_TICKET: actual dirty closure scanned % bytes (% agents, % dirty rows), exceeding remaining expand_max_bytes=% (max=%); transaction rolled back preserving dirty rows; stop ticket, confirm quiescence, and authorize continuation.',
            v_res.scanned_bytes, pg_catalog.array_length(v_ids, 1), v_popped, p_remaining_bytes, p_max_bytes;
    END IF;

    RETURN QUERY SELECT v_popped, pg_catalog.array_length(v_ids, 1),
                        v_res.evaluated_agents, v_res.deleted_agents, v_res.patches_written, v_res.blockers_written, v_res.scanned_bytes;
END
$fn$;

-- Sanitized aggregate diagnostic summary (zero payload/PII export).
CREATE OR REPLACE FUNCTION pg_temp.kodex_v24_expand_summary(p_schema TEXT)
RETURNS JSONB
LANGUAGE plpgsql
SET search_path = pg_catalog, pg_temp
AS $fn$
DECLARE
    v_q TEXT := pg_catalog.quote_ident(p_schema);
    v_out JSONB;
BEGIN
    EXECUTE pg_catalog.format($sql$
        WITH prog AS (SELECT * FROM %1$s.kodex_v24_progress WHERE id = 1),
        cov AS (
            SELECT count(*)::bigint AS covered_agents,
                   coalesce(sum(commit_count), 0::bigint) AS covered_commits,
                   coalesce(sum(patch_count), 0::bigint) AS covered_patches,
                   coalesce(sum(patch_bytes), 0::bigint) AS total_patch_bytes,
                   coalesce(max(commit_count), 0::bigint) AS max_agent_commits
            FROM %1$s.kodex_v24_agent_coverage
        ),
        roots AS (
            SELECT root_agent_id,
                   sum(commit_count)::bigint AS r_commits,
                   sum(patch_count)::bigint AS r_patches,
                   sum(patch_bytes)::bigint AS r_patch_bytes
            FROM %1$s.kodex_v24_agent_coverage
            GROUP BY root_agent_id
        ),
        rmax AS (
            SELECT count(*)::bigint AS total_roots,
                   count(*) FILTER (WHERE r_patches > 0)::bigint AS diff_roots,
                   coalesce(max(r_commits), 0::bigint) AS max_root_commits,
                   coalesce(max(r_patches), 0::bigint) AS max_root_patches,
                   coalesce(max(r_patch_bytes), 0::bigint) AS max_root_patch_bytes
            FROM roots
        ),
        blk AS (
            SELECT count(*)::bigint AS total_blockers,
                   coalesce((
                       SELECT pg_catalog.jsonb_object_agg(blocker_kind, cnt)
                       FROM (SELECT blocker_kind, count(*)::bigint AS cnt FROM %1$s.kodex_v24_blocker GROUP BY blocker_kind) b
                   ), '{}'::jsonb) AS blockers_by_kind
            FROM %1$s.kodex_v24_blocker
        ),
        drt AS (SELECT count(*)::bigint AS dirty_remaining FROM %1$s.kodex_v24_dirty),
        ag AS (SELECT count(*)::bigint AS live_agents FROM %1$s.agents)
        SELECT pg_catalog.jsonb_build_object(
            'base_scan_done', coalesce(prog.base_scan_done, FALSE),
            'base_upper_agent_id', prog.base_upper_agent_id,
            'base_cursor_agent_id', prog.base_cursor_agent_id,
            'base_batches', prog.base_batches,
            'dirty_batches', prog.dirty_batches,
            'dirty_rows_consumed', prog.dirty_rows_consumed,
            'dirty_remaining', drt.dirty_remaining,
            'live_agents', ag.live_agents,
            'covered_agents', cov.covered_agents,
            'covered_commits', cov.covered_commits,
            'patch_rows', cov.covered_patches,
            'patch_bytes', cov.total_patch_bytes,
            'total_roots', rmax.total_roots,
            'diff_roots', rmax.diff_roots,
            'max_agent_commits', cov.max_agent_commits,
            'max_root_commits', rmax.max_root_commits,
            'max_root_patches', rmax.max_root_patches,
            'max_root_patch_bytes', rmax.max_root_patch_bytes,
            'total_blockers', blk.total_blockers,
            'blockers_by_kind', blk.blockers_by_kind
        )
        FROM ag, cov, rmax, blk, drt
        LEFT JOIN prog ON TRUE
    $sql$, v_q) INTO v_out;
    RETURN v_out;
END
$fn$;

-- Strict S0/S1 readiness gate (reuses E coverage & indexed patch joins — never rescans unchanged commits).
CREATE OR REPLACE FUNCTION pg_temp.kodex_v24_verify_s0_readiness(
    p_schema TEXT,
    p_max_root_patch_bytes BIGINT
)
RETURNS JSONB
LANGUAGE plpgsql
SET search_path = pg_catalog, pg_temp
AS $fn$
DECLARE
    v_q TEXT := pg_catalog.quote_ident(p_schema);
    v_done BOOLEAN;
    v_dirty BIGINT;
    v_blk BIGINT;
    v_blk_map JSONB;
    v_miss BIGINT;
    v_orphan_cov BIGINT;
    v_orphan_patch BIGINT;
    v_open_turns BIGINT;
    v_tree_bad BIGINT;
    v_oversized_cnt BIGINT;
    v_oversized_sample TEXT;
    v_bad_rev BIGINT;
BEGIN
    EXECUTE pg_catalog.format('SELECT base_scan_done FROM %1$s.kodex_v24_progress WHERE id = 1', v_q) INTO v_done;
    IF v_done IS DISTINCT FROM TRUE THEN
        RAISE EXCEPTION 'Expand base scan is not complete (base_scan_done=%). Finish expand.sql first.', coalesce(v_done::text, '<missing>');
    END IF;

    EXECUTE pg_catalog.format('SELECT count(*)::bigint FROM %1$s.kodex_v24_dirty', v_q) INTO v_dirty;
    IF v_dirty <> 0 THEN
        RAISE EXCEPTION 'kodex_v24_dirty is not empty (% rows remaining); drain under isolation first.', v_dirty;
    END IF;

    EXECUTE pg_catalog.format($sql$
        SELECT count(*)::bigint,
               coalesce((SELECT pg_catalog.jsonb_object_agg(blocker_kind, cnt)
                         FROM (SELECT blocker_kind, count(*)::bigint AS cnt FROM %1$s.kodex_v24_blocker GROUP BY blocker_kind) b), '{}'::jsonb)
        FROM %1$s.kodex_v24_blocker
    $sql$, v_q) INTO v_blk, v_blk_map;
    IF v_blk <> 0 THEN
        RAISE EXCEPTION 'Cannot proceed: % unresolved §5 blocker(s) in kodex_v24_blocker: %', v_blk, v_blk_map;
    END IF;

    -- Coverage 1-to-1 bijection with live agents (small table join).
    EXECUTE pg_catalog.format($sql$
        SELECT count(*) FILTER (WHERE a.agent_id IS NOT NULL AND c.agent_id IS NULL)::bigint,
               count(*) FILTER (WHERE a.agent_id IS NULL AND c.agent_id IS NOT NULL)::bigint
        FROM %1$s.agents a
        FULL OUTER JOIN %1$s.kodex_v24_agent_coverage c ON c.agent_id = a.agent_id
    $sql$, v_q) INTO v_miss, v_orphan_cov;
    IF v_miss <> 0 OR v_orphan_cov <> 0 THEN
        RAISE EXCEPTION 'kodex_v24_agent_coverage bijection failed (missing_agents=%, orphan_coverage=%).', v_miss, v_orphan_cov;
    END IF;

    -- Indexed verification of every sparse patch row against live agent_commits & agents.revert_clock
    -- (certifies exact conversion-time source_revert_clock & P2-A authorized diff before S1 freeze; never rescans unchanged commits).
    EXECUTE pg_catalog.format($sql$
        SELECT count(*)::bigint
        FROM %1$s.kodex_v24_commit_patch p
        LEFT JOIN %1$s.agent_commits c ON c.id = p.commit_id
        LEFT JOIN %1$s.agents a ON a.agent_id = p.agent_id
        WHERE c.id IS NULL
           OR a.agent_id IS NULL
           OR c.agent_id IS DISTINCT FROM p.agent_id
           OR c.commit_index IS DISTINCT FROM p.commit_index
           OR c.part_index IS DISTINCT FROM p.part_index
           OR c.commit_type IS DISTINCT FROM p.commit_type
           OR c.payload IS DISTINCT FROM p.old_payload
           OR pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(c.payload::text, 'UTF8')), 'hex') IS DISTINCT FROM p.old_payload_sha256
           OR pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(p.new_payload::text, 'UTF8')), 'hex') IS DISTINCT FROM p.new_payload_sha256
           OR p.old_is_public IS DISTINCT FROM p.new_is_public
           OR p.source_revert_clock IS DISTINCT FROM a.revert_clock
           OR pg_temp.kodex_v24_verify_patch_authorized_diff(p.commit_type, p.rewrite_kind, c.payload, p.new_payload, p.agent_id, a.revert_clock) IS NOT NULL
    $sql$, v_q) INTO v_orphan_patch;
    IF v_orphan_patch <> 0 THEN
        RAISE EXCEPTION 'Found % orphaned or drifted sparse patch row(s) in kodex_v24_commit_patch.', v_orphan_patch;
    END IF;

    -- Require zero open turns and non-negative turn_clock before S0/S1 cutover.
    EXECUTE pg_catalog.format(
        'SELECT count(*)::bigint FROM %1$s.agents WHERE turn_open IS TRUE OR turn_clock < 0', v_q
    ) INTO v_open_turns;
    IF v_open_turns <> 0 THEN
        RAISE EXCEPTION 'Found % agent(s) with turn_open=true or turn_clock<0; drain all turns before S0.', v_open_turns;
    END IF;

    -- Full-tree verification over small agents table vs kodex_v24_agent_coverage.
    EXECUTE pg_catalog.format($sql$
        WITH RECURSIVE tw(agent_id, root_agent_id) AS (
            SELECT a.agent_id, a.agent_id FROM %1$s.agents a WHERE a.parent_agent_id IS NULL
            UNION ALL
            SELECT c.agent_id, t.root_agent_id FROM %1$s.agents c JOIN tw t ON c.parent_agent_id = t.agent_id
            WHERE c.parent_agent_id IS NOT NULL
        ) CYCLE agent_id SET is_cycle USING path,
        dc AS (
            SELECT parent_agent_id AS agent_id, count(*)::bigint AS cnt
            FROM %1$s.agents WHERE parent_agent_id IS NOT NULL GROUP BY parent_agent_id
        )
        SELECT count(*)::bigint
        FROM %1$s.agents a
        LEFT JOIN tw ON tw.agent_id = a.agent_id AND NOT tw.is_cycle
        LEFT JOIN dc ON dc.agent_id = a.agent_id
        LEFT JOIN %1$s.kodex_v24_agent_coverage cov ON cov.agent_id = a.agent_id
        LEFT JOIN %1$s.agents r ON r.agent_id = tw.root_agent_id
        WHERE tw.agent_id IS NULL OR cov.agent_id IS NULL
           OR cov.root_agent_id IS DISTINCT FROM tw.root_agent_id
           OR cov.child_count IS DISTINCT FROM coalesce(dc.cnt, 0::bigint)
           OR cov.parent_agent_id IS DISTINCT FROM a.parent_agent_id
           OR r.tenant_id IS DISTINCT FROM a.tenant_id OR r.owner_user_id IS DISTINCT FROM a.owner_user_id
           OR (a.parent_agent_id IS NULL AND a.catalog_frontier IS DISTINCT FROM (
               CASE WHEN cov.durable_phase IN ('completed_failure','completed_cancelled') THEN 'error' ELSE cov.durable_phase END))
           OR (a.parent_agent_id IS NOT NULL AND a.catalog_frontier IS NOT NULL)
    $sql$, v_q) INTO v_tree_bad;
    IF v_tree_bad <> 0 THEN
        RAISE EXCEPTION 'Global agents tree/coverage parity check failed (% mismatched rows).', v_tree_bad;
    END IF;

    -- Verify legacy catalog_owner_revision 32-slot invariant before S0/S1.
    EXECUTE pg_catalog.format($sql$
        SELECT (
            SELECT count(*)::bigint FROM %1$s.users u
            WHERE (SELECT count(*) FROM %1$s.catalog_owner_revision r WHERE r.tenant_id = u.tenant_id AND r.owner_user_id = u.user_id) <> 32
        ) + (
            SELECT count(*)::bigint FROM %1$s.catalog_owner_revision r
            WHERE NOT EXISTS (SELECT 1 FROM %1$s.users u WHERE u.tenant_id = r.tenant_id AND u.user_id = r.owner_user_id)
        )
    $sql$, v_q) INTO v_bad_rev;
    IF v_bad_rev <> 0 THEN
        RAISE EXCEPTION 'Legacy catalog_owner_revision 32-slot/zero-orphan invariant failed (% violations).', v_bad_rev;
    END IF;

    -- Enforce O-phase <= 2 MiB per-root patch budget before S1 cutover (V0240M38 §6).
    EXECUTE pg_catalog.format($sql$
        WITH roots AS (
            SELECT root_agent_id, sum(patch_bytes)::bigint AS r_bytes, sum(patch_count)::bigint AS r_cnt
            FROM %1$s.kodex_v24_agent_coverage
            GROUP BY root_agent_id
            HAVING sum(patch_bytes) > $1
        )
        SELECT count(*)::bigint,
               min(pg_catalog.format('root=%%s bytes=%%s patches=%%s', root_agent_id, r_bytes, r_cnt))
        FROM roots
    $sql$, v_q) INTO v_oversized_cnt, v_oversized_sample USING p_max_root_patch_bytes;
    IF v_oversized_cnt <> 0 THEN
        RAISE EXCEPTION 'Found % oversized root(s) exceeding O-phase patch budget (% bytes; sample=%).',
            v_oversized_cnt, p_max_root_patch_bytes, v_oversized_sample;
    END IF;

    RETURN pg_temp.kodex_v24_expand_summary(p_schema);
END
$fn$;

REVOKE ALL PRIVILEGES ON FUNCTION
    pg_temp.kodex_v24_transform_leaf_payload(text, jsonb, boolean),
    pg_temp.kodex_v24_eval_agents(text, integer[], text, bigint, bigint),
    pg_temp.kodex_v24_consume_dirty_batch(text, text, integer, bigint, bigint),
    pg_temp.kodex_v24_expand_summary(text),
    pg_temp.kodex_v24_verify_s0_readiness(text, bigint)
FROM PUBLIC;
