-- ============================================================================
-- Kodex v0.24.0 Rolling Migration — Phase O: Online Batched Clean & VALIDATE (clean.sql)
-- ============================================================================
-- Plan: V0240M38 R2b §6 (O online low-rate batched rewrite + independent full
--       reverse-classification & nested-residual audit + independent VALIDATE
--       CONSTRAINT to L1) & RMF38 R4 §3.
--
-- Preconditions:
--   1. Phase S1 (`switch.sql`) completed (database in state L0; schema_version
--      still legacy33 = 33; R8 schemas, fence triggers, `kodex_v24_commit_patch`
--      CASCADE FK NOT VALID, and `kodex_v24_row_shape_check` NOT VALID live).
--   2. Zero old-version Pods, zero old-version privileges, zero unflipped rows.
--   3. Single maintenance executor (`session_user = current_user`, matching the
--      maintenance login exempted by `kodex_v24_fence_write`), AUTOCOMMIT ON,
--      NEVER `psql -1`, holding DBXYZ two-int4 session advisory lock.
--
-- Online Safety Guarantees (V0240M38 §6):
--   - Fixed `commit_id` keyset upper bound (`kodex_v24_progress.clean_upper_commit_id`),
--     page <= 256 rows, batch <= 64 distinct diff roots & <= 2 MiB payload bytes,
--     ZERO `SKIP LOCKED` hole skipping.
--   - Lockless candidate key scan -> ordered row locks:
--       `agents` ASC (FOR KEY SHARE) -> `agent_commits` ASC (FOR UPDATE) ->
--       `kodex_v24_commit_patch` ASC (FOR UPDATE) -> re-read.
--   - Per-batch `lock_timeout = 100ms`; lock contention rolls back the batch,
--     releases all locks, and backs off in-DB 100..500ms before retrying the
--     exact same keyset cursor.
--   - Counts legal disappearance ONLY when BOTH `agent_commits` and
--     `kodex_v24_commit_patch` are absent (proven ON DELETE CASCADE revert/delete).
--   - CAS update on `(id, agent_id, commit_index, part_index, commit_type, payload)`
--     with `RETURNING` bidirectional key/post-image verification; deletes applied
--     patches and advances `kodex_v24_progress` in the SAME commit without touching
--     `agents` projection columns `D` or `projection_change`.
--   - WAL LSN + wall-clock rate throttling (initial `2 MiB/s`); stops cleanly
--     (fail-closed) if signed `clean_max_batches`, `clean_max_bytes`, or
--     `clean_max_wall_seconds` (<= 86400s / 24h) is reached before draining all
--     patches so a new approved ticket can resume from the persisted cursor.
--   - After patch table reaches 0 rows: runs an independent full scan for reverse
--     classification, nested residuals, and §5 global invariants, then runs
--     independent `VALIDATE CONSTRAINT kodex_v24_row_shape_check` (short
--     `schema_version` AX before & after with `k.convalidated` branch exact check)
--     to settle at state L1. Target L1 re-entry performs ZERO writes.
--
-- Required invocation:
--   psql "$OWNER_DSN" -X -qAt -v ON_ERROR_STOP=1 \
--     -v expected_db='<db_name>' \
--     -v target_schema='<schema_name>' \
--     -v app_role='<app_role>' \
--     -v read_only_role='<ro_role_or_empty>' \
--     -v operation_id='<op_id>' \
--     -f scripts/maintenance/to-0-24-0/clean.sql
-- ============================================================================

\ir edge.sql
\ir _common.sql

\if :{?clean_page_size}
\else
    \set clean_page_size '256'
\endif
\if :{?clean_max_roots_per_batch}
\else
    \set clean_max_roots_per_batch '64'
\endif
\if :{?clean_max_batch_bytes}
\else
    \set clean_max_batch_bytes '2097152'
\endif
\if :{?clean_lock_timeout}
\else
    \set clean_lock_timeout '100ms'
\endif
\if :{?clean_wal_rate_bps}
\else
    \set clean_wal_rate_bps '2097152'
\endif
\if :{?clean_backoff_min_ms}
\else
    \set clean_backoff_min_ms '100'
\endif
\if :{?clean_backoff_max_ms}
\else
    \set clean_backoff_max_ms '500'
\endif
\if :{?clean_max_batches}
\else
    \set clean_max_batches '50000'
\endif
\if :{?clean_max_bytes}
\else
    \set clean_max_bytes '10737418240'
\endif
\if :{?clean_max_wall_seconds}
\else
    \set clean_max_wall_seconds '86400'
\endif
\if :{?validate_statement_timeout}
\else
    \set validate_statement_timeout '3600s'
\endif

SELECT pg_catalog.set_config('kodex_v24.clean_page_size', :'clean_page_size', false) AS _o1,
       pg_catalog.set_config('kodex_v24.clean_max_roots', :'clean_max_roots_per_batch', false) AS _o2,
       pg_catalog.set_config('kodex_v24.clean_max_batch_bytes', :'clean_max_batch_bytes', false) AS _o3,
       pg_catalog.set_config('kodex_v24.clean_lock_timeout', :'clean_lock_timeout', false) AS _o4,
       pg_catalog.set_config('kodex_v24.clean_wal_rate_bps', :'clean_wal_rate_bps', false) AS _o5,
       pg_catalog.set_config('kodex_v24.clean_backoff_min_ms', :'clean_backoff_min_ms', false) AS _o6,
       pg_catalog.set_config('kodex_v24.clean_backoff_max_ms', :'clean_backoff_max_ms', false) AS _o7,
       pg_catalog.set_config('kodex_v24.clean_max_batches', :'clean_max_batches', false) AS _o8,
       pg_catalog.set_config('kodex_v24.clean_max_bytes', :'clean_max_bytes', false) AS _o9,
       pg_catalog.set_config('kodex_v24.clean_max_wall_seconds', :'clean_max_wall_seconds', false) AS _o10,
       pg_catalog.set_config('kodex_v24.validate_statement_timeout', :'validate_statement_timeout', false) AS _o11 \gset

-- ----------------------------------------------------------------------------
-- Segment O1: Short L0/L1 preflight gate (no long version-table lock)
-- ----------------------------------------------------------------------------
BEGIN;
SET LOCAL search_path = pg_catalog, pg_temp;
SET LOCAL lock_timeout = :'lock_timeout';
SET LOCAL statement_timeout = :'statement_timeout';
SET LOCAL row_security = on;

DO $v24_clean_precheck$
DECLARE
    v_schema TEXT := pg_catalog.current_setting('kodex_v24.schema');
    v_q TEXT := pg_catalog.quote_ident(v_schema);
    v_ns OID := pg_catalog.current_setting('kodex_v24.ns_oid')::oid;
    v_ag_oid OID;
    v_cm_oid OID;
    v_validated BOOLEAN;
    v_upper BIGINT;
    v_max_id BIGINT;
    v_rem BIGINT;
    v_beyond BIGINT;
    v_lt_ms BIGINT;
    v_row_shape_validated TEXT := pg_temp.kodex_v24_row_shape_check_def();
BEGIN
    IF pg_catalog.current_setting('kodex_v24.clean_page_size')::integer NOT BETWEEN 1 AND 256
       OR pg_catalog.current_setting('kodex_v24.clean_max_roots')::integer NOT BETWEEN 1 AND 64
       OR pg_catalog.current_setting('kodex_v24.clean_max_batch_bytes')::bigint NOT BETWEEN 65536 AND 2097152
       OR pg_catalog.current_setting('kodex_v24.clean_wal_rate_bps')::bigint NOT BETWEEN 65536 AND 2097152
       OR pg_catalog.current_setting('kodex_v24.clean_backoff_min_ms')::integer NOT BETWEEN 100 AND 500
       OR pg_catalog.current_setting('kodex_v24.clean_backoff_max_ms')::integer NOT BETWEEN 100 AND 500
       OR pg_catalog.current_setting('kodex_v24.clean_backoff_min_ms')::integer > pg_catalog.current_setting('kodex_v24.clean_backoff_max_ms')::integer
       OR pg_catalog.current_setting('kodex_v24.clean_max_batches')::integer NOT BETWEEN 1 AND 500000
       OR pg_catalog.current_setting('kodex_v24.clean_max_bytes')::bigint NOT BETWEEN 65536 AND 107374182400
       OR pg_catalog.current_setting('kodex_v24.clean_max_wall_seconds')::integer NOT BETWEEN 10 AND 86400 THEN
        RAISE EXCEPTION 'Out-of-range O-phase clean parameter in kodex_v24.clean_*.';
    END IF;

    -- Hard-enforce clean_lock_timeout in [1ms, 100ms] via PG17 pg_settings normalized ms value (P2-03).
    PERFORM pg_catalog.set_config('lock_timeout', pg_catalog.current_setting('kodex_v24.clean_lock_timeout'), true);
    SELECT s.setting::bigint INTO STRICT v_lt_ms FROM pg_catalog.pg_settings s WHERE s.name = 'lock_timeout';
    PERFORM pg_catalog.set_config('lock_timeout', pg_catalog.current_setting('kodex_v24.lock_timeout'), true);
    IF v_lt_ms < 1 OR v_lt_ms > 100 THEN
        RAISE EXCEPTION 'Out-of-range clean_lock_timeout: must be between 1ms and 100ms (actual=%ms).', v_lt_ms;
    END IF;

    IF current_user IS DISTINCT FROM session_user THEN
        RAISE EXCEPTION 'clean.sql requires current_user = session_user.';
    END IF;

    EXECUTE pg_catalog.format('LOCK TABLE %1$s.schema_version IN ACCESS SHARE MODE', v_q);
    PERFORM pg_temp.kodex_v24_assert_version33(v_schema, v_ns);

    SELECT max(c.oid) FILTER (WHERE c.relname = 'agents'),
           max(c.oid) FILTER (WHERE c.relname = 'agent_commits')
    INTO STRICT v_ag_oid, v_cm_oid
    FROM pg_catalog.pg_class c
    WHERE c.relnamespace = v_ns AND c.relname IN ('agents', 'agent_commits') AND c.relkind = 'r';

    IF EXISTS (SELECT 1 FROM pg_catalog.pg_attribute a WHERE a.attrelid = v_ag_oid AND NOT a.attisdropped AND a.attname IN ('turn_open', 'catalog_frontier'))
       OR NOT EXISTS (SELECT 1 FROM pg_catalog.pg_namespace n WHERE n.nspname = v_schema || '_v24_app')
       OR NOT EXISTS (SELECT 1 FROM pg_catalog.pg_namespace n WHERE n.nspname = v_schema || '_v24_ro')
       OR NOT EXISTS (SELECT 1 FROM pg_catalog.pg_class c WHERE c.relnamespace = v_ns AND c.relname = 'kodex_v24_commit_patch' AND c.relkind = 'r')
       OR NOT EXISTS (SELECT 1 FROM pg_catalog.pg_class c WHERE c.relnamespace = v_ns AND c.relname = 'kodex_v24_progress' AND c.relkind = 'r')
       OR EXISTS (SELECT 1 FROM pg_catalog.pg_class c WHERE c.relnamespace = v_ns AND c.relname IN ('kodex_v24_dirty', 'kodex_v24_blocker', 'kodex_v24_agent_coverage', 'catalog_owner_revision', 'subagent_directory'))
       OR EXISTS (SELECT 1 FROM pg_catalog.pg_proc p WHERE p.pronamespace = v_ns AND pg_catalog.starts_with(p.proname, 'kodex_expand_')) THEN
        RAISE EXCEPTION 'O-phase refused: schema "%" is not in a clean post-S1 L0/L1 state.', v_schema;
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM pg_catalog.pg_constraint k JOIN pg_catalog.pg_class c ON c.oid = k.conrelid
        WHERE c.relnamespace = v_ns AND c.relname = 'kodex_v24_commit_patch'
          AND k.conname = 'kodex_v24_commit_patch_commit_id_fkey' AND k.contype = 'f'
          AND k.confrelid = v_cm_oid AND k.confdeltype = 'c'
    ) THEN
        RAISE EXCEPTION 'O-phase refused: kodex_v24_commit_patch CASCADE FK missing.';
    END IF;

    SELECT k.convalidated INTO v_validated
    FROM pg_catalog.pg_constraint k
    WHERE k.conrelid = v_cm_oid AND k.conname = 'kodex_v24_row_shape_check' AND k.contype = 'c'
      AND pg_catalog.pg_get_constraintdef(k.oid, false) = CASE
          WHEN k.convalidated THEN v_row_shape_validated
          ELSE v_row_shape_validated || ' NOT VALID'
      END;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'O-phase refused: kodex_v24_row_shape_check missing or definition mismatch on %.agent_commits.', v_schema;
    END IF;

    EXECUTE pg_catalog.format('SELECT count(*)::bigint, coalesce(max(commit_id), 0::bigint) FROM %1$s.kodex_v24_commit_patch', v_q)
        INTO STRICT v_rem, v_max_id;
    EXECUTE pg_catalog.format('SELECT clean_upper_commit_id FROM %1$s.kodex_v24_progress WHERE id = 1', v_q)
        INTO STRICT v_upper;

    IF v_validated AND v_rem <> 0 THEN
        RAISE EXCEPTION 'Corrupt L1 state: kodex_v24_row_shape_check is validated while % patch row(s) remain.', v_rem;
    END IF;

    IF v_validated AND v_rem = 0 THEN
        PERFORM pg_catalog.set_config('kodex_v24.already_l1', 'yes', false);
        RETURN;
    END IF;

    IF v_upper = 0 AND v_max_id > 0 THEN
        EXECUTE pg_catalog.format(
            'UPDATE %1$s.kodex_v24_progress SET clean_upper_commit_id = $1, updated_at = pg_catalog.clock_timestamp() WHERE id = 1 AND clean_upper_commit_id = 0',
            v_q
        ) USING v_max_id;
        v_upper := v_max_id;
    END IF;

    EXECUTE pg_catalog.format('SELECT count(*)::bigint FROM %1$s.kodex_v24_commit_patch WHERE commit_id > $1', v_q)
        INTO STRICT v_beyond USING v_upper;
    IF v_beyond <> 0 THEN
        RAISE EXCEPTION 'O-phase integrity violation: % patch row(s) exceed frozen clean_upper_commit_id=%', v_beyond, v_upper;
    END IF;

    PERFORM pg_catalog.set_config('kodex_v24.already_l1', 'no', false);
END
$v24_clean_precheck$;

COMMIT;

-- ----------------------------------------------------------------------------
-- Segment O2: Online low-rate batched rewrite (top-level DO, per-batch COMMIT)
-- ----------------------------------------------------------------------------
SELECT (pg_catalog.current_setting('kodex_v24.already_l1') = 'no') AS run_clean_batches \gset
\if :run_clean_batches
DO $v24_clean_batches$
DECLARE
    v_schema TEXT := pg_catalog.current_setting('kodex_v24.schema');
    v_q TEXT := pg_catalog.quote_ident(v_schema);
    v_page_size INTEGER := pg_catalog.current_setting('kodex_v24.clean_page_size')::integer;
    v_max_roots INTEGER := pg_catalog.current_setting('kodex_v24.clean_max_roots')::integer;
    v_max_batch_bytes BIGINT := pg_catalog.current_setting('kodex_v24.clean_max_batch_bytes')::bigint;
    v_clean_lt TEXT := pg_catalog.current_setting('kodex_v24.clean_lock_timeout');
    v_batch_st TEXT := pg_catalog.current_setting('kodex_v24.batch_statement_timeout');
    v_wal_rate_bps BIGINT := pg_catalog.current_setting('kodex_v24.clean_wal_rate_bps')::bigint;
    v_backoff_min INTEGER := pg_catalog.current_setting('kodex_v24.clean_backoff_min_ms')::integer;
    v_backoff_max INTEGER := pg_catalog.current_setting('kodex_v24.clean_backoff_max_ms')::integer;
    v_max_batches INTEGER := pg_catalog.current_setting('kodex_v24.clean_max_batches')::integer;
    v_max_bytes BIGINT := pg_catalog.current_setting('kodex_v24.clean_max_bytes')::bigint;
    v_max_wall INTEGER := pg_catalog.current_setting('kodex_v24.clean_max_wall_seconds')::integer;
    v_started BIGINT := pg_catalog.current_setting('kodex_v24.started_epoch')::bigint;

    v_wal_start PG_LSN := pg_catalog.pg_current_wal_lsn();
    v_t_start TIMESTAMPTZ := pg_catalog.clock_timestamp();
    v_batches_run INTEGER := 0;
    v_bytes_run BIGINT := 0;
    v_consec_lock_fails INTEGER := 0;
    v_upper BIGINT;
    v_cursor BIGINT;
    v_next_cursor BIGINT;
    v_batch_ids BIGINT[];
    v_batch_agents INTEGER[];
    v_batch_roots INTEGER[];
    v_batch_bytes BIGINT;
    v_rec RECORD;
    v_contended BOOLEAN;
    v_sleep_ms INTEGER;
    v_live_ids BIGINT[];
    v_applied BIGINT;
    v_disappeared BIGINT;
    v_orphan_cnt BIGINT;
    v_missing_patch_cnt BIGINT;
    v_mismatch_cnt BIGINT;
    v_upd_cnt BIGINT;
    v_upd_diff BIGINT;
    v_del_cnt BIGINT;
    v_del_diff BIGINT;
    v_rem BIGINT;
    v_wal_bytes BIGINT;
    v_elapsed_s DOUBLE PRECISION;
    v_target_s DOUBLE PRECISION;
BEGIN
    LOOP
        SET LOCAL search_path = pg_catalog, pg_temp;
        PERFORM pg_catalog.set_config('lock_timeout', v_clean_lt, true);
        PERFORM pg_catalog.set_config('statement_timeout', v_batch_st, true);
        SET LOCAL row_security = on;

        EXECUTE pg_catalog.format(
            'SELECT clean_upper_commit_id, clean_cursor_commit_id FROM %1$s.kodex_v24_progress WHERE id = 1',
            v_q
        ) INTO STRICT v_upper, v_cursor;

        IF v_cursor >= v_upper THEN
            COMMIT;
            EXIT;
        END IF;

        IF v_batches_run >= v_max_batches
           OR v_bytes_run >= v_max_bytes
           OR (extract(epoch FROM pg_catalog.clock_timestamp())::bigint - v_started) >= v_max_wall THEN
            EXECUTE pg_catalog.format('SELECT count(*)::bigint FROM %1$s.kodex_v24_commit_patch', v_q) INTO STRICT v_rem;
            COMMIT;
            RAISE EXCEPTION 'O_BUDGET_EXCEEDED_LOCK_TICKET: O-phase batch/byte/wall budget reached before completion (cursor=%, upper=%, remaining_patches=%, batches_run=%, bytes_run=%); stop ticket, confirm quiescence, and authorize continuation.',
                v_cursor, v_upper, v_rem, v_batches_run, v_bytes_run;
        END IF;

        -- 1. Lockless contiguous keyset candidate scan (<= 256 page, <= 64 diff roots, <= 2 MiB batch,
        --    projected total <= clean_max_bytes; ZERO oversized-first-row bypass, ZERO SKIP LOCKED; P2-03).
        v_batch_ids := ARRAY[]::bigint[];
        v_batch_agents := ARRAY[]::integer[];
        v_batch_roots := ARRAY[]::integer[];
        v_batch_bytes := 0;
        v_next_cursor := v_cursor;

        FOR v_rec IN EXECUTE pg_catalog.format($sql$
            SELECT p.commit_id, p.agent_id,
                   coalesce(a.root_agent_id, p.agent_id) AS root_agent_id,
                   (pg_catalog.octet_length(p.old_payload::text)::bigint + pg_catalog.octet_length(p.new_payload::text)::bigint) AS row_bytes
            FROM %1$s.kodex_v24_commit_patch AS p
            LEFT JOIN %1$s.agents AS a ON a.agent_id = p.agent_id
            WHERE p.commit_id > $1 AND p.commit_id <= $2
            ORDER BY p.commit_id ASC
            LIMIT $3
        $sql$, v_q) USING v_cursor, v_upper, v_page_size LOOP
            IF v_rec.row_bytes > v_max_batch_bytes THEN
                COMMIT;
                RAISE EXCEPTION 'O_OVERSIZED_ROW_LOCK_TICKET: commit_id=% (row_bytes=%) exceeds clean_max_batch_bytes=%; stop ticket and reconcile oversized row.',
                    v_rec.commit_id, v_rec.row_bytes, v_max_batch_bytes;
            END IF;
            IF v_rec.row_bytes > v_max_bytes THEN
                COMMIT;
                RAISE EXCEPTION 'O_BUDGET_TOO_SMALL_LOCK_TICKET: commit_id=% (row_bytes=%) exceeds signed clean_max_bytes=%; stop ticket and reconcile.',
                    v_rec.commit_id, v_rec.row_bytes, v_max_bytes;
            END IF;
            IF v_bytes_run + v_batch_bytes + v_rec.row_bytes > v_max_bytes THEN
                IF coalesce(pg_catalog.array_length(v_batch_ids, 1), 0) = 0 THEN
                    EXECUTE pg_catalog.format('SELECT count(*)::bigint FROM %1$s.kodex_v24_commit_patch', v_q) INTO STRICT v_rem;
                    COMMIT;
                    RAISE EXCEPTION 'O_BUDGET_EXCEEDED_LOCK_TICKET: projected next row commit_id=% (row_bytes=%) exceeds remaining clean_max_bytes=% (used=%, cursor=%, upper=%, remaining_patches=%); stop ticket, confirm quiescence, and authorize continuation.',
                        v_rec.commit_id, v_rec.row_bytes, v_max_bytes, v_bytes_run, v_cursor, v_upper, v_rem;
                END IF;
                EXIT;
            END IF;
            IF coalesce(pg_catalog.array_length(v_batch_ids, 1), 0) > 0 THEN
                IF (NOT (v_rec.root_agent_id = ANY(v_batch_roots))
                    AND coalesce(pg_catalog.array_length(v_batch_roots, 1), 0) >= v_max_roots)
                   OR (v_batch_bytes + v_rec.row_bytes > v_max_batch_bytes) THEN
                    EXIT;
                END IF;
            END IF;
            v_batch_ids := pg_catalog.array_append(v_batch_ids, v_rec.commit_id);
            IF NOT (v_rec.agent_id = ANY(v_batch_agents)) THEN
                v_batch_agents := pg_catalog.array_append(v_batch_agents, v_rec.agent_id);
            END IF;
            IF NOT (v_rec.root_agent_id = ANY(v_batch_roots)) THEN
                v_batch_roots := pg_catalog.array_append(v_batch_roots, v_rec.root_agent_id);
            END IF;
            v_batch_bytes := v_batch_bytes + v_rec.row_bytes;
            v_next_cursor := v_rec.commit_id;
        END LOOP;

        IF coalesce(pg_catalog.array_length(v_batch_ids, 1), 0) = 0 THEN
            EXECUTE pg_catalog.format(
                'UPDATE %1$s.kodex_v24_progress SET clean_cursor_commit_id = $1, updated_at = pg_catalog.clock_timestamp() WHERE id = 1',
                v_q
            ) USING v_upper;
            COMMIT;
            EXIT;
        END IF;

        SELECT pg_catalog.array_agg(aid ORDER BY aid ASC) INTO v_batch_agents
        FROM pg_catalog.unnest(v_batch_agents) AS u(aid);

        -- 2. Ordered row locking (agents ASC -> agent_commits ASC -> patch ASC), re-read,
        --    legal disappearance proof, CAS UPDATE + bidirectional RETURNING + patch DELETE.
        v_contended := FALSE;
        v_applied := 0;
        v_disappeared := 0;

        BEGIN
            EXECUTE pg_catalog.format(
                'SELECT count(*) FROM (SELECT 1 FROM %1$s.agents WHERE agent_id = ANY($1) ORDER BY agent_id ASC FOR KEY SHARE) s',
                v_q
            ) USING v_batch_agents;
            EXECUTE pg_catalog.format(
                'SELECT count(*) FROM (SELECT 1 FROM %1$s.agent_commits WHERE id = ANY($1) ORDER BY id ASC FOR UPDATE) s',
                v_q
            ) USING v_batch_ids;
            EXECUTE pg_catalog.format(
                'SELECT count(*) FROM (SELECT 1 FROM %1$s.kodex_v24_commit_patch WHERE commit_id = ANY($1) ORDER BY commit_id ASC FOR UPDATE) s',
                v_q
            ) USING v_batch_ids;

            EXECUTE pg_catalog.format($sql$
                WITH keys AS (SELECT u.cid FROM pg_catalog.unnest($1) AS u(cid)),
                joined AS (
                    SELECT k.cid,
                           c.id AS c_id,
                           p.commit_id AS p_id,
                           (
                               c.id IS NOT NULL AND p.commit_id IS NOT NULL
                               AND c.agent_id = p.agent_id
                               AND c.commit_index = p.commit_index
                               AND c.part_index = p.part_index
                               AND c.commit_type = p.commit_type
                               AND c.payload = p.old_payload
                               AND pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(c.payload::text, 'UTF8')), 'hex') = p.old_payload_sha256
                               AND pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(p.new_payload::text, 'UTF8')), 'hex') = p.new_payload_sha256
                               AND p.old_is_public = p.new_is_public
                               AND %1$s.is_public_agent_commit(c.commit_type, p.old_payload) = p.old_is_public
                               AND %1$s.is_public_agent_commit(c.commit_type, p.new_payload) = p.new_is_public
                               AND a.agent_id IS NOT NULL
                               AND p.source_revert_clock >= 0
                               AND p.source_revert_clock <= a.revert_clock
                               AND pg_temp.kodex_v24_verify_patch_authorized_diff(c.commit_type, p.rewrite_kind, c.payload, p.new_payload, p.agent_id, p.source_revert_clock) IS NULL
                               AND pg_temp.kodex_v24_check_target_payload_residuals(c.commit_type, p.new_payload) IS NULL
                           ) AS live_ok
                    FROM keys k
                    LEFT JOIN %1$s.agent_commits c ON c.id = k.cid
                    LEFT JOIN %1$s.kodex_v24_commit_patch p ON p.commit_id = k.cid
                    LEFT JOIN %1$s.agents a ON a.agent_id = c.agent_id
                )
                SELECT
                    count(*) FILTER (WHERE c_id IS NULL AND p_id IS NULL)::bigint,
                    count(*) FILTER (WHERE c_id IS NULL AND p_id IS NOT NULL)::bigint,
                    count(*) FILTER (WHERE c_id IS NOT NULL AND p_id IS NULL)::bigint,
                    count(*) FILTER (WHERE c_id IS NOT NULL AND p_id IS NOT NULL AND NOT live_ok)::bigint,
                    coalesce(pg_catalog.array_agg(cid ORDER BY cid) FILTER (WHERE live_ok), ARRAY[]::bigint[])
                FROM joined
            $sql$, v_q) INTO STRICT v_disappeared, v_orphan_cnt, v_missing_patch_cnt, v_mismatch_cnt, v_live_ids USING v_batch_ids;

            IF v_orphan_cnt <> 0 OR v_missing_patch_cnt <> 0 OR v_mismatch_cnt <> 0 THEN
                RAISE EXCEPTION 'O-phase locked re-read failed (orphan_patch=%, missing_patch=%, identity_or_value_mismatch=%, cursor=%).',
                    v_orphan_cnt, v_missing_patch_cnt, v_mismatch_cnt, v_cursor;
            END IF;

            v_applied := coalesce(pg_catalog.array_length(v_live_ids, 1), 0);
            IF v_applied > 0 THEN
                EXECUTE pg_catalog.format($sql$
                    WITH expected AS (
                        SELECT p.commit_id, p.agent_id, p.commit_index, p.part_index, p.commit_type,
                               p.old_payload, p.new_payload, p.new_payload_sha256
                        FROM %1$s.kodex_v24_commit_patch p
                        WHERE p.commit_id = ANY($1)
                    ),
                    upd AS (
                        UPDATE %1$s.agent_commits c
                        SET payload = e.new_payload
                        FROM expected e
                        WHERE c.id = e.commit_id
                          AND c.agent_id = e.agent_id
                          AND c.commit_index = e.commit_index
                          AND c.part_index = e.part_index
                          AND c.commit_type = e.commit_type
                          AND c.payload = e.old_payload
                        RETURNING c.id, c.agent_id, c.commit_index, c.part_index, c.commit_type, c.payload
                    )
                    SELECT count(*)::bigint,
                           (SELECT count(*)::bigint
                            FROM upd u FULL OUTER JOIN expected e ON e.commit_id = u.id
                            WHERE u.id IS NULL OR e.commit_id IS NULL
                               OR u.agent_id IS DISTINCT FROM e.agent_id
                               OR u.commit_index IS DISTINCT FROM e.commit_index
                               OR u.part_index IS DISTINCT FROM e.part_index
                               OR u.commit_type IS DISTINCT FROM e.commit_type
                               OR u.payload IS DISTINCT FROM e.new_payload
                               OR pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(u.payload::text, 'UTF8')), 'hex') IS DISTINCT FROM e.new_payload_sha256)
                    FROM upd
                $sql$, v_q) INTO STRICT v_upd_cnt, v_upd_diff USING v_live_ids;
                IF v_upd_cnt <> v_applied OR v_upd_diff <> 0 THEN
                    RAISE EXCEPTION 'O-phase CAS UPDATE RETURNING mismatch (expected=%, updated=%, diff=%).',
                        v_applied, v_upd_cnt, v_upd_diff;
                END IF;

                EXECUTE pg_catalog.format($sql$
                    WITH expected AS (SELECT u.cid FROM pg_catalog.unnest($1) AS u(cid)),
                    del AS (
                        DELETE FROM %1$s.kodex_v24_commit_patch p
                        WHERE p.commit_id = ANY($1)
                        RETURNING p.commit_id
                    )
                    SELECT count(*)::bigint,
                           (SELECT count(*)::bigint
                            FROM del d FULL OUTER JOIN expected e ON e.cid = d.commit_id
                            WHERE d.commit_id IS NULL OR e.cid IS NULL)
                    FROM del
                $sql$, v_q) INTO STRICT v_del_cnt, v_del_diff USING v_live_ids;
                IF v_del_cnt <> v_applied OR v_del_diff <> 0 THEN
                    RAISE EXCEPTION 'O-phase patch DELETE RETURNING mismatch (expected=%, deleted=%, diff=%).',
                        v_applied, v_del_cnt, v_del_diff;
                END IF;
            END IF;
        EXCEPTION
            WHEN lock_not_available THEN
                v_contended := TRUE;
        END;

        IF v_contended THEN
            ROLLBACK;
            v_consec_lock_fails := v_consec_lock_fails + 1;
            IF v_consec_lock_fails >= 200 THEN
                RAISE EXCEPTION 'O-phase aborted after % consecutive lock timeouts (lock_timeout=%, cursor=%).',
                    v_consec_lock_fails, v_clean_lt, v_cursor;
            END IF;
            v_sleep_ms := LEAST(v_backoff_max, v_backoff_min + ((v_consec_lock_fails - 1) * 50));
            PERFORM pg_catalog.pg_sleep(v_sleep_ms / 1000.0);
            CONTINUE;
        END IF;

        EXECUTE pg_catalog.format($sql$
            UPDATE %1$s.kodex_v24_progress
            SET clean_cursor_commit_id = $1,
                clean_batches = clean_batches + 1,
                clean_rows_applied = clean_rows_applied + $2,
                clean_rows_disappeared = clean_rows_disappeared + $3,
                updated_at = pg_catalog.clock_timestamp()
            WHERE id = 1
        $sql$, v_q) USING v_next_cursor, v_applied, v_disappeared;
        COMMIT;

        v_consec_lock_fails := 0;
        v_batches_run := v_batches_run + 1;
        v_bytes_run := v_bytes_run + v_batch_bytes;

        -- WAL LSN + wall-clock rate throttling (<= 2 MiB/s): fully repay accumulated WAL debt
        -- via segmented <= 2s sleeps without discarding unpaid debt (P2-03).
        v_wal_bytes := GREATEST(0::bigint, pg_catalog.pg_wal_lsn_diff(pg_catalog.pg_current_wal_lsn(), v_wal_start)::bigint);
        v_target_s := v_wal_bytes::double precision / v_wal_rate_bps::double precision;
        LOOP
            v_elapsed_s := GREATEST(0.0::double precision, extract(epoch FROM (pg_catalog.clock_timestamp() - v_t_start)));
            EXIT WHEN v_elapsed_s >= v_target_s;
            IF (extract(epoch FROM pg_catalog.clock_timestamp())::bigint - v_started) >= v_max_wall THEN
                SET LOCAL search_path = pg_catalog, pg_temp;
                SET LOCAL row_security = on;
                EXECUTE pg_catalog.format('SELECT count(*)::bigint FROM %1$s.kodex_v24_commit_patch', v_q) INTO STRICT v_rem;
                COMMIT;
                IF v_rem > 0 THEN
                    RAISE EXCEPTION 'O_BUDGET_EXCEEDED_LOCK_TICKET: wall budget reached while repaying WAL throttle debt (cursor=%, upper=%, remaining_patches=%, wal_bytes=%, target_s=%, elapsed_s=%); stop ticket, confirm quiescence, and authorize continuation.',
                        v_next_cursor, v_upper, v_rem, v_wal_bytes, v_target_s, v_elapsed_s;
                END IF;
                EXIT;
            END IF;
            PERFORM pg_catalog.pg_sleep(LEAST(2.0::double precision, v_target_s - v_elapsed_s));
        END LOOP;
    END LOOP;
END
$v24_clean_batches$;
\endif

-- ----------------------------------------------------------------------------
-- Segment O3: Independent full-table reverse-classification, nested-residual
--             & §5 global semantic-invariant audit (REPEATABLE READ READ ONLY)
-- ----------------------------------------------------------------------------
BEGIN TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY;
SET LOCAL search_path = pg_catalog, pg_temp;
SET LOCAL lock_timeout = :'lock_timeout';
SET LOCAL statement_timeout = :'validate_statement_timeout';
SET LOCAL row_security = on;

DO $v24_clean_full_audit$
DECLARE
    v_schema TEXT := pg_catalog.current_setting('kodex_v24.schema');
    v_q TEXT := pg_catalog.quote_ident(v_schema);
    v_rem BIGINT;
    v_bad_payload BIGINT;
    v_bad_payload_sample TEXT;
    v_bad_acp_ask BIGINT;
    v_bad_frozen BIGINT;
    v_bad_tree BIGINT;
    v_bad_hist_sem BIGINT;
    v_bad_hist_sample TEXT;
    v_bad_sched BIGINT;
    v_bad_lanes BIGINT;
BEGIN
    EXECUTE pg_catalog.format('SELECT count(*)::bigint FROM %1$s.kodex_v24_commit_patch', v_q) INTO STRICT v_rem;
    IF v_rem <> 0 THEN
        RAISE EXCEPTION 'O3 audit failed: % patch row(s) still remain in %.kodex_v24_commit_patch.', v_rem, v_schema;
    END IF;

    -- 1. Independent full top-level + nested CompactionPoint.Window + 14-field observation +
    --    Retry + Continuation + bound spawn_terminal started_at residual audit (P1-05/P1-06/P2-04).
    EXECUTE pg_catalog.format($sql$
        SELECT count(*)::bigint,
               min(c.id::text || ':' || r.err)
        FROM %1$s.agent_commits c
        CROSS JOIN LATERAL (
            SELECT pg_temp.kodex_v24_check_target_payload_residuals(c.commit_type, c.payload) AS err
        ) r
        WHERE r.err IS NOT NULL
    $sql$, v_q) INTO STRICT v_bad_payload, v_bad_payload_sample;

    -- 2. Latest Snapshot.AskUser unanswered acp_native residual scan.
    EXECUTE pg_catalog.format($sql$
        WITH latest_ask AS (
            SELECT DISTINCT ON (c.agent_id) c.id, c.payload
            FROM %1$s.agent_commits c
            WHERE c.commit_type = 'Snapshot.AskUser'
            ORDER BY c.agent_id, c.commit_index DESC, c.part_index DESC
        )
        SELECT count(*)::bigint
        FROM latest_ask la
        CROSS JOIN LATERAL pg_catalog.jsonb_array_elements(
            CASE WHEN pg_catalog.jsonb_typeof(la.payload->'entries') = 'array' THEN la.payload->'entries' ELSE '[]'::jsonb END
        ) AS e(entry)
        WHERE e.entry#>>'{source,type}' = 'acp_native'
          AND (e.entry->'answer' IS NULL OR pg_catalog.jsonb_typeof(e.entry->'answer') = 'null')
    $sql$, v_q) INTO STRICT v_bad_acp_ask;

    -- 3. agent_frozen_outcomes alignment check.
    EXECUTE pg_catalog.format($sql$
        SELECT count(*)::bigint
        FROM %1$s.agent_frozen_outcomes f
        JOIN %1$s.agent_commits c ON c.id = f.commit_id
        WHERE c.commit_type <> 'Snapshot.PendingTools'
           OR pg_catalog.jsonb_typeof(c.payload->'items') IS DISTINCT FROM 'array'
           OR f.item_index >= pg_catalog.jsonb_array_length(c.payload->'items')
    $sql$, v_q) INTO STRICT v_bad_frozen;

    -- 4. §5 global tree invariants on agents.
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
        LEFT JOIN %1$s.agents r ON r.agent_id = tw.root_agent_id
        WHERE tw.agent_id IS NULL OR r.agent_id IS NULL
           OR a.root_agent_id IS DISTINCT FROM tw.root_agent_id
           OR a.child_count IS DISTINCT FROM coalesce(dc.cnt, 0::bigint)
           OR r.tenant_id IS DISTINCT FROM a.tenant_id OR r.owner_user_id IS DISTINCT FROM a.owner_user_id
    $sql$, v_q) INTO STRICT v_bad_tree;

    -- 5. Independent full history-derived semantic verification for durable_phase,
    --    has_pending_ask, head_commit_index, and activity_at under consistent RR snapshot (P2-04).
    EXECUTE pg_catalog.format($sql$
        WITH derived AS (
            SELECT
                a.agent_id,
                a.durable_phase AS stored_phase,
                a.has_pending_ask AS stored_ask,
                a.head_commit_index AS stored_head,
                a.activity_at AS stored_act,
                CASE
                    WHEN pos.pending_payload IS NOT NULL
                         AND pg_catalog.jsonb_typeof(pos.pending_payload -> 'items') IS DISTINCT FROM 'array' THEN NULL::text
                    WHEN pos.pending_payload IS NOT NULL
                         AND pg_catalog.jsonb_array_length(pos.pending_payload -> 'items') > 0 THEN
                        CASE
                            WHEN EXISTS (
                                SELECT 1 FROM pg_catalog.jsonb_array_elements(pos.pending_payload -> 'items') AS p(item)
                                WHERE pg_catalog.jsonb_typeof(p.item) IS DISTINCT FROM 'object'
                                   OR pg_catalog.jsonb_typeof(p.item -> 'type') IS DISTINCT FROM 'string'
                            ) THEN NULL::text
                            WHEN EXISTS (
                                SELECT 1 FROM pg_catalog.jsonb_array_elements(pos.pending_payload -> 'items') AS p(item)
                                WHERE (p.item ->> 'type') NOT IN ('await_event', 'spawn_terminal_await')
                            ) THEN 'tool_pending'
                            ELSE 'await_pending'
                        END
                    WHEN pos.state_type IS NULL THEN 'empty'
                    WHEN pos.state_type = 'Completed.Failure' THEN
                        CASE
                            WHEN pos.state_payload IS NULL OR pg_catalog.jsonb_typeof(pos.state_payload) IS DISTINCT FROM 'object' THEN NULL::text
                            WHEN (pos.state_payload -> 'abort_reason') IS NOT NULL
                                 AND pg_catalog.jsonb_typeof(pos.state_payload -> 'abort_reason') IS DISTINCT FROM 'null'
                                 AND (pg_catalog.jsonb_typeof(pos.state_payload -> 'abort_reason') IS DISTINCT FROM 'string'
                                      OR (pos.state_payload ->> 'abort_reason') NOT IN ('cancelled', 'interrupted', 'failed', 'non_message_stop'))
                                THEN NULL::text
                            WHEN (pos.state_payload ->> 'abort_reason') = 'cancelled' THEN 'completed_cancelled'
                            ELSE 'completed_failure'
                        END
                    WHEN pos.state_type IN ('Completed.Success', 'AssistantMessage.Final', 'CompactionPoint') THEN 'completed_success'
                    WHEN pos.state_type = 'Resume' THEN 'resuming'
                    WHEN pos.state_type IN ('IndexEvent.Steer', 'Work.Event') THEN 'user_message'
                    WHEN pos.state_type = 'Work.CompletedTool' THEN 'tool_completed'
                    WHEN pos.state_type IN ('AssistantMessage.Commentary', 'Work.Reasoning', 'Work.Unknown') THEN 'assistant_commentary'
                    ELSE NULL::text
                END AS calc_phase,
                CASE
                    WHEN ask_snap.payload IS NULL THEN FALSE
                    WHEN pg_catalog.jsonb_typeof(ask_snap.payload) IS DISTINCT FROM 'object'
                         OR pg_catalog.jsonb_typeof(ask_snap.payload -> 'entries') IS DISTINCT FROM 'array' THEN NULL::boolean
                    ELSE EXISTS (
                        SELECT 1 FROM pg_catalog.jsonb_array_elements(ask_snap.payload -> 'entries') AS e(entry)
                        WHERE pg_catalog.jsonb_typeof(e.entry) = 'object'
                          AND nullif(e.entry -> 'answer', 'null'::jsonb) IS NULL
                    )
                END AS calc_ask,
                coalesce(head_row.commit_index, 0::bigint) AS calc_head,
                head_row.created_at AS calc_act
            FROM %1$s.agents a
            LEFT JOIN LATERAL %1$s.agent_history_position(a.agent_id, 9223372036854775807) AS pos ON TRUE
            LEFT JOIN LATERAL (
                SELECT c.payload FROM %1$s.agent_commits c
                WHERE c.agent_id = a.agent_id AND c.commit_type = 'Snapshot.AskUser'
                ORDER BY c.commit_index DESC, c.part_index DESC LIMIT 1
            ) AS ask_snap ON TRUE
            LEFT JOIN LATERAL (
                SELECT c.commit_index, c.created_at FROM %1$s.agent_commits c
                WHERE c.agent_id = a.agent_id
                ORDER BY c.commit_index DESC, c.part_index DESC LIMIT 1
            ) AS head_row ON TRUE
        )
        SELECT count(*)::bigint,
               min(pg_catalog.format('agent=%%s phase=%%s/%%s ask=%%s/%%s head=%%s/%%s act_eq=%%s',
                   agent_id, stored_phase, coalesce(calc_phase, '<null>'),
                   stored_ask, coalesce(calc_ask::text, '<null>'),
                   stored_head, calc_head, (stored_act IS NOT DISTINCT FROM calc_act)))
        FROM derived
        WHERE calc_phase IS NULL OR calc_ask IS NULL
           OR stored_phase IS DISTINCT FROM calc_phase
           OR stored_ask IS DISTINCT FROM calc_ask
           OR stored_head IS DISTINCT FROM calc_head
           OR stored_act IS DISTINCT FROM calc_act
           OR ((stored_head = 0) <> (stored_act IS NULL))
    $sql$, v_q) INTO STRICT v_bad_hist_sem, v_bad_hist_sample;

    EXECUTE pg_catalog.format('SELECT count(*)::bigint FROM %1$s.schedules WHERE version < 1', v_q) INTO STRICT v_bad_sched;
    EXECUTE pg_catalog.format($sql$
        SELECT (
            SELECT count(*)::bigint FROM %1$s.tenants t
            WHERE NOT EXISTS (
                SELECT 1 FROM %1$s.projection_lane l
                WHERE l.scope_kind = 'tenant_resource' AND l.tenant_id = t.tenant_id AND l.owner_user_id IS NULL AND l.lane = 0
            )
        ) + (
            SELECT count(*)::bigint FROM %1$s.users u
            WHERE (SELECT count(*) FROM %1$s.projection_lane l
                   WHERE l.scope_kind = 'personal' AND l.tenant_id = u.tenant_id AND l.owner_user_id = u.user_id) <> 8
        )
    $sql$, v_q) INTO STRICT v_bad_lanes;

    IF v_bad_payload <> 0 OR v_bad_acp_ask <> 0 OR v_bad_frozen <> 0
       OR v_bad_tree <> 0 OR v_bad_hist_sem <> 0 OR v_bad_sched <> 0 OR v_bad_lanes <> 0 THEN
        RAISE EXCEPTION 'O3 full audit failed (payload_residuals=% [sample=%], acp_ask=%, frozen=%, tree=%, hist_semantic=% [sample=%], sched=%, lanes=%).',
            v_bad_payload, coalesce(v_bad_payload_sample, '<none>'),
            v_bad_acp_ask, v_bad_frozen, v_bad_tree,
            v_bad_hist_sem, coalesce(v_bad_hist_sample, '<none>'),
            v_bad_sched, v_bad_lanes;
    END IF;
END
$v24_clean_full_audit$;

COMMIT;

-- ----------------------------------------------------------------------------
-- Segment O4: Independent VALIDATE CONSTRAINT (RMF38 §3 short AX before/after
--             with k.convalidated exact branch matching -> settles at state L1)
-- ----------------------------------------------------------------------------
BEGIN;
SET LOCAL search_path = pg_catalog, pg_temp;
SET LOCAL lock_timeout = :'lock_timeout';
SET LOCAL statement_timeout = :'statement_timeout';
SET LOCAL row_security = on;

DO $v24_pre_validate_gate$
DECLARE
    v_schema TEXT := pg_catalog.current_setting('kodex_v24.schema');
    v_q TEXT := pg_catalog.quote_ident(v_schema);
    v_ns OID := pg_catalog.current_setting('kodex_v24.ns_oid')::oid;
    v_rem BIGINT;
    v_validated BOOLEAN;
    v_row_shape_validated TEXT := pg_temp.kodex_v24_row_shape_check_def();
BEGIN
    EXECUTE pg_catalog.format('LOCK TABLE %1$s.schema_version IN ACCESS EXCLUSIVE MODE', v_q);
    PERFORM pg_temp.kodex_v24_assert_version33(v_schema, v_ns);

    EXECUTE pg_catalog.format('SELECT count(*)::bigint FROM %1$s.kodex_v24_commit_patch', v_q) INTO STRICT v_rem;
    IF v_rem <> 0 THEN
        RAISE EXCEPTION 'Pre-VALIDATE gate failed: % patch row(s) remain.', v_rem;
    END IF;

    SELECT k.convalidated INTO v_validated
    FROM pg_catalog.pg_constraint k
    JOIN pg_catalog.pg_class c ON c.oid = k.conrelid
    WHERE c.relnamespace = v_ns AND c.relname = 'agent_commits'
      AND k.conname = 'kodex_v24_row_shape_check' AND k.contype = 'c'
      AND pg_catalog.pg_get_constraintdef(k.oid, false) = CASE
          WHEN k.convalidated THEN v_row_shape_validated
          ELSE v_row_shape_validated || ' NOT VALID'
      END;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Pre-VALIDATE gate failed: kodex_v24_row_shape_check missing or definition mismatch.';
    END IF;

    PERFORM pg_catalog.set_config('kodex_v24.need_validate', CASE WHEN v_validated THEN 'no' ELSE 'yes' END, false);
END
$v24_pre_validate_gate$;

COMMIT;

SELECT (pg_catalog.current_setting('kodex_v24.need_validate') = 'yes') AS need_validate \gset
\if :need_validate
    BEGIN;
    SET LOCAL search_path = pg_catalog, pg_temp;
    SET LOCAL lock_timeout = :'lock_timeout';
    SET LOCAL statement_timeout = :'validate_statement_timeout';
    ALTER TABLE :"target_schema".agent_commits VALIDATE CONSTRAINT kodex_v24_row_shape_check;
    COMMIT;
\endif

BEGIN;
SET LOCAL search_path = pg_catalog, pg_temp;
SET LOCAL lock_timeout = :'lock_timeout';
SET LOCAL statement_timeout = :'statement_timeout';
SET LOCAL row_security = on;

DO $v24_post_validate_verify$
DECLARE
    v_schema TEXT := pg_catalog.current_setting('kodex_v24.schema');
    v_q TEXT := pg_catalog.quote_ident(v_schema);
    v_ns OID := pg_catalog.current_setting('kodex_v24.ns_oid')::oid;
    v_rem BIGINT;
    v_prog RECORD;
    v_row_shape_validated TEXT := pg_temp.kodex_v24_row_shape_check_def();
BEGIN
    EXECUTE pg_catalog.format('LOCK TABLE %1$s.schema_version IN ACCESS EXCLUSIVE MODE', v_q);
    PERFORM pg_temp.kodex_v24_assert_version33(v_schema, v_ns);

    EXECUTE pg_catalog.format('SELECT count(*)::bigint FROM %1$s.kodex_v24_commit_patch', v_q) INTO STRICT v_rem;
    IF v_rem <> 0 THEN
        RAISE EXCEPTION 'Post-VALIDATE verify failed: % patch row(s) remain.', v_rem;
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM pg_catalog.pg_constraint k
        JOIN pg_catalog.pg_class c ON c.oid = k.conrelid
        WHERE c.relnamespace = v_ns AND c.relname = 'agent_commits'
          AND k.conname = 'kodex_v24_row_shape_check' AND k.contype = 'c' AND k.convalidated
          AND pg_catalog.pg_get_constraintdef(k.oid, false) = v_row_shape_validated
    ) THEN
        RAISE EXCEPTION 'Post-VALIDATE verify failed: kodex_v24_row_shape_check not validated or drifted.';
    END IF;

    EXECUTE pg_catalog.format(
        'SELECT clean_upper_commit_id, clean_cursor_commit_id, clean_batches, clean_rows_applied, clean_rows_disappeared FROM %1$s.kodex_v24_progress WHERE id = 1',
        v_q
    ) INTO STRICT v_prog;

    PERFORM pg_catalog.set_config(
        'kodex_v24.o_summary',
        pg_catalog.jsonb_build_object(
            'state', 'L1',
            'already_l1', (pg_catalog.current_setting('kodex_v24.already_l1') = 'yes'),
            'clean_upper_commit_id', v_prog.clean_upper_commit_id,
            'clean_cursor_commit_id', v_prog.clean_cursor_commit_id,
            'clean_batches', v_prog.clean_batches,
            'clean_rows_applied', v_prog.clean_rows_applied,
            'clean_rows_disappeared', v_prog.clean_rows_disappeared,
            'remaining_patches', v_rem,
            'row_shape_validated', TRUE
        )::text,
        false
    );
END
$v24_post_validate_verify$;

COMMIT;

SELECT pg_catalog.current_setting('kodex_v24.operation_id') AS operation_id,
       pg_catalog.current_database() AS database_name,
       pg_catalog.current_setting('kodex_v24.schema') AS target_schema,
       'clean_l1_completed' AS phase_outcome,
       pg_catalog.current_setting('kodex_v24.o_summary')::jsonb AS summary_json,
       pg_temp.kodex_v24_release_lock() AS session_lock_released;
