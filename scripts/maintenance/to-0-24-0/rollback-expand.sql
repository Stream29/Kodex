-- ============================================================================
-- Kodex v0.24.0 Rolling Migration — Phase E True Reverse (rollback-expand.sql)
-- ============================================================================
-- Plan: V0240M38 R2b §3 (E True Reverse) & RMF38 R4 §3.
--
-- Strict Eligibility Gate (execute ONLY under separate explicit approval):
--   1. Zero 0.24.0 new-version writers have ever been started.
--   2. Zero S0/S1 objects exist and schema_version remains exact legacy33 (33).
--   3. Zero writes to the 9 new agents columns / schedules.version and zero
--      RL33 target markers in agent_commits.
--   4. Preserves 100% of concurrent 0.23.11 business increments written during E.
--
-- Safe Drop Discipline (RMF38 R4 §3 & P2-01):
--   Segment R-Pre (lockless read-only chunked keyset scan, ZERO business AX):
--     1) Verify legacy33 & complete Expand state (or clean PG33 zero-write re-entry).
--     2) Prove zero RL33 target markers across agent_commits(id <= proven_max_id)
--        in lockless read-only keyset chunks (committing between chunks).
--   Segment R-Drop (short atomic AX transaction — ZERO full history scan in AX):
--     1) LOCK TABLE <schema>.schema_version IN ACCESS EXCLUSIVE MODE
--     2) Re-verify exact legacy33, zero S0/S1 objects, and complete Expand state
--     3) LOCK TABLE <affected_tables> IN ACCESS EXCLUSIVE MODE NOWAIT (canonical order)
--     4) Verify zero writes to Expand columns on small tables (agents/schedules)
--        and verify ONLY indexed post-scan tail (id > proven_max_id) +
--        dirty-captured commit_ids on agent_commits
--     5) Plain DROP ... RESTRICT in exact reverse order of expand.sql (NO IF EXISTS,
--        NEVER DROP INDEX CONCURRENTLY)
--   Operator MUST follow with Exact `kodex-cloud-backend migrate --verify-only`
--   on a separate connection under the same release ticket.
--
-- Required invocation:
--   psql "$OWNER_DSN" -X -v ON_ERROR_STOP=1 \
--     -v expected_db='<db_name>' \
--     -v target_schema='<schema_name>' \
--     -v app_role='<app_role>' \
--     -v read_only_role='<ro_role_or_empty>' \
--     -v operation_id='<op_id>' \
--     -v baseline_fn_digest='<pg33_baseline_sha256>' \
--     -f scripts/maintenance/to-0-24-0/rollback-expand.sql
-- ============================================================================

\ir edge.sql
\ir _common.sql
\ir _capture.sql

-- ----------------------------------------------------------------------------
-- Segment R-Pre: Lockless read-only preflight + chunked history marker proof
--                (keeps full agent_commits payload scan strictly OUT of AX!)
-- ----------------------------------------------------------------------------
DO $v24_rollback_expand_prescan$
DECLARE
    v_schema TEXT := pg_catalog.current_setting('kodex_v24.schema');
    v_q TEXT := pg_catalog.quote_ident(v_schema);
    v_ns OID := pg_catalog.current_setting('kodex_v24.ns_oid')::oid;
    v_app TEXT := pg_catalog.current_setting('kodex_v24.app_role');
    v_ro TEXT := nullif(pg_catalog.current_setting('kodex_v24.ro_role', true), '');
    v_batch_st TEXT := pg_catalog.current_setting('kodex_v24.batch_statement_timeout');
    v_ag_oid OID;
    v_sc_oid OID;
    v_has_any BOOLEAN;
    v_pre_max_id BIGINT;
    v_cur_id BIGINT := 0;
    v_chunk_max BIGINT;
    v_bad_rows BIGINT;
    c_chunk_size CONSTANT INTEGER := 50000;
    c_ag_cols CONSTANT TEXT[] := ARRAY[
        'cancelling_handoff_pending', 'turn_status', 'activity_at', 'child_count',
        'durable_version', 'head_commit_index', 'root_agent_id', 'has_pending_ask', 'durable_phase'
    ];
    c_priv_tbls CONSTANT TEXT[] := ARRAY[
        'kodex_v24_progress', 'kodex_v24_blocker', 'kodex_v24_agent_coverage',
        'kodex_v24_dirty', 'kodex_v24_commit_patch'
    ];
BEGIN
    SET LOCAL search_path = pg_catalog, pg_temp;
    SET LOCAL transaction_read_only = on;
    SET LOCAL row_security = on;

    PERFORM pg_temp.kodex_v24_assert_version33(v_schema, v_ns);
    PERFORM pg_temp.kodex_v24_assert_s0_absent(v_schema, v_ns);
    PERFORM pg_temp.kodex_v24_assert_s1_absent(v_schema, v_ns);
    PERFORM pg_temp.kodex_v24_assert_source_core(v_schema, v_ns);

    SELECT max(c.oid) FILTER (WHERE c.relname = 'agents'),
           max(c.oid) FILTER (WHERE c.relname = 'schedules')
    INTO STRICT v_ag_oid, v_sc_oid
    FROM pg_catalog.pg_class c
    WHERE c.relnamespace = v_ns AND c.relname IN ('agents', 'schedules') AND c.relkind = 'r';

    v_has_any := EXISTS (
        SELECT 1 FROM pg_catalog.pg_attribute a
        WHERE NOT a.attisdropped AND ((a.attrelid = v_ag_oid AND a.attname = ANY(c_ag_cols)) OR (a.attrelid = v_sc_oid AND a.attname = 'version'))
    ) OR EXISTS (
        SELECT 1 FROM pg_catalog.pg_class c
        WHERE c.relnamespace = v_ns AND c.relname = ANY(c_priv_tbls)
    ) OR EXISTS (
        SELECT 1 FROM pg_catalog.pg_proc p
        WHERE p.pronamespace = v_ns AND pg_catalog.starts_with(p.proname, 'kodex_expand_')
    ) OR EXISTS (
        SELECT 1 FROM pg_catalog.pg_trigger t
        JOIN pg_catalog.pg_class c ON c.oid = t.tgrelid
        WHERE c.relnamespace = v_ns AND NOT t.tgisinternal AND pg_catalog.starts_with(t.tgname, 'kodex_expand_')
    );

    IF NOT v_has_any THEN
        PERFORM pg_catalog.set_config('kodex_v24.rb_has_any', 'no', false);
        PERFORM pg_catalog.set_config('kodex_v24.rb_proven_max_id', '0', false);
        COMMIT;
        RETURN;
    END IF;

    -- Require complete verified Expand state (guarantees kodex_expand_commits_dirty captures all delta).
    PERFORM pg_temp.kodex_v24_verify_expand_state(v_schema, v_ns, v_app, v_ro);

    EXECUTE pg_catalog.format(
        'SELECT count(*)::bigint FROM %1$s.kodex_v24_blocker WHERE blocker_kind = ''preexisting_rl33_marker''',
        v_q
    ) INTO STRICT v_bad_rows;
    IF v_bad_rows <> 0 THEN
        RAISE EXCEPTION 'Refusing rollback-expand: kodex_v24_blocker records % preexisting_rl33_marker row(s).', v_bad_rows;
    END IF;

    EXECUTE pg_catalog.format('SELECT coalesce(max(id), 0::bigint) FROM %1$s.agent_commits', v_q) INTO STRICT v_pre_max_id;
    COMMIT;

    -- Lockless read-only keyset proof over agent_commits(id <= v_pre_max_id).
    -- Exclusive session advisory lock guarantees no concurrent expand.sql deletes kodex_v24_dirty during scan.
    WHILE v_cur_id < v_pre_max_id LOOP
        SET LOCAL search_path = pg_catalog, pg_temp;
        PERFORM pg_catalog.set_config('statement_timeout', v_batch_st, true);
        SET LOCAL transaction_read_only = on;
        SET LOCAL row_security = on;

        EXECUTE pg_catalog.format($sql$
            WITH chunk AS (
                SELECT id, commit_type, payload
                FROM %1$s.agent_commits
                WHERE id > $1 AND id <= $2
                ORDER BY id ASC
                LIMIT $3
            )
            SELECT max(id),
                   count(*) FILTER (WHERE
                       (commit_type = 'CompactionPoint' AND payload->>'type' = 'CompactionPoint.Window')
                       OR (commit_type = 'Log.Other' AND payload->>'type' = 'Log.Other.MigrationMarker')
                       OR (commit_type IN ('Log.Other', 'Log.ProviderRequest')
                           AND payload#>>'{diagnostics,responses,outcome}' IN ('HistoricalObservation', 'Gemini:HistoricalObservation'))
                   )::bigint
            FROM chunk
        $sql$, v_q) INTO v_chunk_max, v_bad_rows USING v_cur_id, v_pre_max_id, c_chunk_size;
        COMMIT;

        IF v_bad_rows <> 0 THEN
            RAISE EXCEPTION 'Refusing rollback-expand: detected % RL33 target marker row(s) in %.agent_commits (chunk <= %).',
                v_bad_rows, v_schema, v_chunk_max;
        END IF;
        EXIT WHEN v_chunk_max IS NULL;
        v_cur_id := v_chunk_max;
    END LOOP;

    PERFORM pg_catalog.set_config('kodex_v24.rb_has_any', 'yes', false);
    PERFORM pg_catalog.set_config('kodex_v24.rb_proven_max_id', v_pre_max_id::text, false);
END
$v24_rollback_expand_prescan$;

-- ----------------------------------------------------------------------------
-- Segment R-Drop: Short AX NOWAIT verification of tail + dirty delta & DROP
-- ----------------------------------------------------------------------------
BEGIN;
SET LOCAL search_path = pg_catalog, pg_temp;
SET LOCAL lock_timeout = :'lock_timeout';
SET LOCAL statement_timeout = :'statement_timeout';
SET LOCAL row_security = on;

DO $v24_rollback_expand$
DECLARE
    v_schema TEXT := pg_catalog.current_setting('kodex_v24.schema');
    v_q TEXT := pg_catalog.quote_ident(v_schema);
    v_ns OID := pg_catalog.current_setting('kodex_v24.ns_oid')::oid;
    v_app TEXT := pg_catalog.current_setting('kodex_v24.app_role');
    v_ro TEXT := nullif(pg_catalog.current_setting('kodex_v24.ro_role', true), '');
    v_proven_max_id BIGINT := pg_catalog.current_setting('kodex_v24.rb_proven_max_id')::bigint;
    v_ag_oid OID;
    v_sc_oid OID;
    v_has_any BOOLEAN;
    v_bad_rows BIGINT;
    v_rec RECORD;
    v_col TEXT;
    v_tbl TEXT;
    c_ag_cols CONSTANT TEXT[] := ARRAY[
        'cancelling_handoff_pending', 'turn_status', 'activity_at', 'child_count',
        'durable_version', 'head_commit_index', 'root_agent_id', 'has_pending_ask', 'durable_phase'
    ];
    c_priv_tbls CONSTANT TEXT[] := ARRAY[
        'kodex_v24_progress', 'kodex_v24_blocker', 'kodex_v24_agent_coverage',
        'kodex_v24_dirty', 'kodex_v24_commit_patch'
    ];
BEGIN
    -- Step R1: Serialize with startups & maintenance via schema_version AX.
    EXECUTE pg_catalog.format('LOCK TABLE %1$s.schema_version IN ACCESS EXCLUSIVE MODE', v_q);

    PERFORM pg_temp.kodex_v24_assert_version33(v_schema, v_ns);
    PERFORM pg_temp.kodex_v24_assert_s0_absent(v_schema, v_ns);
    PERFORM pg_temp.kodex_v24_assert_s1_absent(v_schema, v_ns);
    PERFORM pg_temp.kodex_v24_assert_source_core(v_schema, v_ns);

    SELECT max(c.oid) FILTER (WHERE c.relname = 'agents'),
           max(c.oid) FILTER (WHERE c.relname = 'schedules')
    INTO STRICT v_ag_oid, v_sc_oid
    FROM pg_catalog.pg_class c
    WHERE c.relnamespace = v_ns AND c.relname IN ('agents', 'schedules') AND c.relkind = 'r';

    v_has_any := EXISTS (
        SELECT 1 FROM pg_catalog.pg_attribute a
        WHERE NOT a.attisdropped AND ((a.attrelid = v_ag_oid AND a.attname = ANY(c_ag_cols)) OR (a.attrelid = v_sc_oid AND a.attname = 'version'))
    ) OR EXISTS (
        SELECT 1 FROM pg_catalog.pg_class c
        WHERE c.relnamespace = v_ns AND c.relname = ANY(c_priv_tbls)
    ) OR EXISTS (
        SELECT 1 FROM pg_catalog.pg_proc p
        WHERE p.pronamespace = v_ns AND pg_catalog.starts_with(p.proname, 'kodex_expand_')
    ) OR EXISTS (
        SELECT 1 FROM pg_catalog.pg_trigger t
        JOIN pg_catalog.pg_class c ON c.oid = t.tgrelid
        WHERE c.relnamespace = v_ns AND NOT t.tgisinternal AND pg_catalog.starts_with(t.tgname, 'kodex_expand_')
    );

    -- Target re-entry (already back at clean PG33): zero writes.
    IF NOT v_has_any THEN
        RETURN;
    END IF;

    IF pg_catalog.current_setting('kodex_v24.rb_has_any') <> 'yes' THEN
        RAISE EXCEPTION 'Expand objects appeared concurrently between R-Pre and R-Drop; stop and reconcile.';
    END IF;

    -- Step R2: Re-verify complete Expand state before taking NOWAIT AX locks.
    PERFORM pg_temp.kodex_v24_verify_expand_state(v_schema, v_ns, v_app, v_ro);

    -- Step R3: Acquire ACCESS EXCLUSIVE NOWAIT in canonical dependency order across all affected tables.
    EXECUTE pg_catalog.format(
        'LOCK TABLE %1$s.agents, %1$s.agent_commits, %1$s.agent_frozen_outcomes, %1$s.agent_compact_receipts, %1$s.pending_events, %1$s.pg_wakeup_outbox, %1$s.schedules, %1$s.kodex_v24_progress, %1$s.kodex_v24_blocker, %1$s.kodex_v24_agent_coverage, %1$s.kodex_v24_dirty, %1$s.kodex_v24_commit_patch IN ACCESS EXCLUSIVE MODE NOWAIT',
        v_q
    );

    -- Step R4: Prove zero new-version writes on small tables + indexed post-scan tail & dirty delta ONLY.
    FOREACH v_col IN ARRAY ARRAY[
        'durable_phase', 'has_pending_ask', 'root_agent_id', 'head_commit_index',
        'durable_version', 'child_count', 'activity_at', 'turn_status'
    ] LOOP
        EXECUTE pg_catalog.format('SELECT count(*)::bigint FROM %1$s.agents WHERE %2$I IS NOT NULL', v_q, v_col) INTO v_bad_rows;
        IF v_bad_rows <> 0 THEN
            RAISE EXCEPTION 'Refusing rollback-expand: %.agents.% has % non-NULL row(s) (new writer/flip detected).', v_schema, v_col, v_bad_rows;
        END IF;
    END LOOP;

    EXECUTE pg_catalog.format('SELECT count(*)::bigint FROM %1$s.agents WHERE cancelling_handoff_pending IS DISTINCT FROM FALSE', v_q) INTO v_bad_rows;
    IF v_bad_rows <> 0 THEN
        RAISE EXCEPTION 'Refusing rollback-expand: %.agents.cancelling_handoff_pending has % non-false row(s).', v_schema, v_bad_rows;
    END IF;

    EXECUTE pg_catalog.format('SELECT count(*)::bigint FROM %1$s.schedules WHERE version IS NOT NULL', v_q) INTO v_bad_rows;
    IF v_bad_rows <> 0 THEN
        RAISE EXCEPTION 'Refusing rollback-expand: %.schedules.version has % non-NULL row(s).', v_schema, v_bad_rows;
    END IF;

    EXECUTE pg_catalog.format(
        'SELECT count(*)::bigint FROM %1$s.kodex_v24_blocker WHERE blocker_kind = ''preexisting_rl33_marker''',
        v_q
    ) INTO STRICT v_bad_rows;
    IF v_bad_rows <> 0 THEN
        RAISE EXCEPTION 'Refusing rollback-expand: kodex_v24_blocker records % preexisting_rl33_marker row(s).', v_bad_rows;
    END IF;

    -- Indexed PK check ONLY for post-scan tail (id > v_proven_max_id) + dirty-captured commit_ids (P2-01).
    EXECUTE pg_catalog.format($sql$
        WITH delta_ids(cid) AS (
            SELECT c.id FROM %1$s.agent_commits c WHERE c.id > $1
            UNION
            SELECT DISTINCT d.commit_id FROM %1$s.kodex_v24_dirty d
            WHERE d.source_table = 'agent_commits' AND d.commit_id IS NOT NULL
        )
        SELECT count(*)::bigint
        FROM delta_ids di
        JOIN %1$s.agent_commits c ON c.id = di.cid
        WHERE (c.commit_type = 'CompactionPoint' AND c.payload->>'type' = 'CompactionPoint.Window')
           OR (c.commit_type = 'Log.Other' AND c.payload->>'type' = 'Log.Other.MigrationMarker')
           OR (c.commit_type IN ('Log.Other', 'Log.ProviderRequest')
               AND c.payload#>>'{diagnostics,responses,outcome}' IN ('HistoricalObservation', 'Gemini:HistoricalObservation'))
    $sql$, v_q) INTO STRICT v_bad_rows USING v_proven_max_id;
    IF v_bad_rows <> 0 THEN
        RAISE EXCEPTION 'Refusing rollback-expand: detected % RL33 target marker row(s) in post-scan/dirty delta of %.agent_commits.', v_bad_rows, v_schema;
    END IF;

    -- Step R5: Reverse-order plain DROP ... RESTRICT (captures -> private tables -> added columns; ZERO IF EXISTS).
    FOR v_rec IN
        SELECT * FROM (VALUES
            ('pg_wakeup_outbox', 'kodex_expand_outbox_dirty'),
            ('pending_events', 'kodex_expand_events_dirty'),
            ('agent_compact_receipts', 'kodex_expand_receipts_dirty'),
            ('agent_frozen_outcomes', 'kodex_expand_frozen_dirty'),
            ('agent_commits', 'kodex_expand_commits_dirty'),
            ('agents', 'kodex_expand_agents_dirty')
        ) AS s(tbl, nm)
    LOOP
        EXECUTE pg_catalog.format('DROP TRIGGER %2$I ON %1$s.%3$I RESTRICT', v_q, v_rec.nm, v_rec.tbl);
        EXECUTE pg_catalog.format('DROP FUNCTION %1$s.%2$I() RESTRICT', v_q, v_rec.nm);
    END LOOP;

    EXECUTE pg_catalog.format('DROP INDEX %1$s.idx_kodex_v24_agent_coverage_root RESTRICT', v_q);
    EXECUTE pg_catalog.format('DROP INDEX %1$s.idx_kodex_v24_commit_patch_agent RESTRICT', v_q);
    FOREACH v_tbl IN ARRAY c_priv_tbls LOOP
        EXECUTE pg_catalog.format('DROP TABLE %1$s.%2$I RESTRICT', v_q, v_tbl);
    END LOOP;

    EXECUTE pg_catalog.format('ALTER TABLE %1$s.schedules DROP COLUMN version RESTRICT', v_q);
    FOREACH v_col IN ARRAY c_ag_cols LOOP
        EXECUTE pg_catalog.format('ALTER TABLE %1$s.agents DROP COLUMN %2$I RESTRICT', v_q, v_col);
    END LOOP;

    -- Step R6: Zero-residual & intact PG33 source core assertion before COMMIT.
    IF EXISTS (
        SELECT 1 FROM pg_catalog.pg_class c
        WHERE c.relnamespace = v_ns AND (c.relname = ANY(c_priv_tbls) OR c.relname IN ('idx_kodex_v24_commit_patch_agent', 'idx_kodex_v24_agent_coverage_root'))
    ) OR EXISTS (
        SELECT 1 FROM pg_catalog.pg_proc p WHERE p.pronamespace = v_ns AND pg_catalog.starts_with(p.proname, 'kodex_expand_')
    ) OR EXISTS (
        SELECT 1 FROM pg_catalog.pg_trigger t JOIN pg_catalog.pg_class c ON c.oid = t.tgrelid
        WHERE c.relnamespace = v_ns AND NOT t.tgisinternal AND pg_catalog.starts_with(t.tgname, 'kodex_expand_')
    ) OR EXISTS (
        SELECT 1 FROM pg_catalog.pg_attribute a
        WHERE NOT a.attisdropped AND ((a.attrelid = v_ag_oid AND a.attname = ANY(c_ag_cols)) OR (a.attrelid = v_sc_oid AND a.attname = 'version'))
    ) THEN
        RAISE EXCEPTION 'rollback-expand post-check failed: residual Expand object remains in %.', v_schema;
    END IF;

    PERFORM pg_temp.kodex_v24_assert_version33(v_schema, v_ns);
    PERFORM pg_temp.kodex_v24_assert_source_core(v_schema, v_ns);
END
$v24_rollback_expand$;

COMMIT;

SELECT pg_catalog.current_setting('kodex_v24.operation_id') AS operation_id,
       pg_catalog.current_database() AS database_name,
       pg_catalog.current_setting('kodex_v24.schema') AS target_schema,
       'rollback_expand_completed_run_exact_verify_only_next' AS phase_outcome,
       pg_temp.kodex_v24_release_lock() AS session_lock_released;
