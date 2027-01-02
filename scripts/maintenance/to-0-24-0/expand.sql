-- ============================================================================
-- Kodex v0.24.0 Rolling Migration — Phase E: Online Expand (expand.sql)
-- ============================================================================
-- Plan: V0240M38 R2b §3 (E Online Preparation) & §5 (Historical Equivalence)
-- Foundation: RMF38 R4 §1 & §3 (PG17, psql -X, ON_ERROR_STOP, AUTOCOMMIT,
--             no -1, DBXYZ two-int4 session advisory lock).
--
-- Required invocation:
--   psql "$OWNER_DSN" -X -v ON_ERROR_STOP=1 \
--     -v expected_db='<db_name>' \
--     -v target_schema='<schema_name>' \
--     -v app_role='<app_role>' \
--     -v read_only_role='<ro_role_or_empty>' \
--     -v operation_id='<op_id>' \
--     -f scripts/maintenance/to-0-24-0/expand.sql
--
-- Optional knobs (defaults set in _common.sql):
--   -v lock_timeout='10s'  -v statement_timeout='60s'
--   -v batch_lock_timeout='5s'  -v batch_statement_timeout='30s'
--   -v batch_max_agents='64'  -v dirty_batch_limit='256'
--   -v batch_sleep_ms='50'  -v max_batches='50000'  -v max_wall_seconds='86400'
--   -v wait_writers_timeout_seconds='120'  -v baseline_fn_digest='<sha256_or_empty>'
--
-- What Phase E does (safe online with 0.23.11 Pods running under RuntimeSubset):
--   1. Short Segment E1: locks schema_version AX -> verifies exact legacy33 ->
--      locks business tables in canonical order -> adds 9 agents cols + 1 schedules
--      col (Rule #1), creates 5 isolated private tables (Rule #3, PUBLIC revoked,
--      app_role ONLY granted INSERT on kodex_v24_dirty), installs 6 kodex_expand_*
--      BEFORE ROW I/U/D capture triggers & independent INVOKER functions (Rule #4),
--      verifies exact prosrc SHA-256, ACL closure, and unchanged baseline functions.
--   2. Segment E2: waits for antecedent write transactions older than E1 barrier_xid
--      to finish, then freezes base_upper_agent_id.
--   3. Segment E3 (top-level DO, per-batch COMMIT):
--      a) Base keyset scan (agent_id > cursor AND agent_id <= base_upper_agent_id)
--         building §5 sparse patches, per-agent coverage, and blocker evidence;
--      b) After base_scan_done = true, consumes kodex_v24_dirty via DELETE RETURNING
--         followed by fresh RC snapshot full-dependency recomputation.
--      NEVER mutates physical history or business tables; never claims final-clean
--      from a single empty dirty poll while online writers remain active.
-- ============================================================================

\ir edge.sql
\ir _common.sql
\ir _capture.sql
\ir _eval.sql

-- ----------------------------------------------------------------------------
-- Segment E1: Short atomic Expand DDL + capture triggers + verification
-- ----------------------------------------------------------------------------
BEGIN;
SET LOCAL search_path = pg_catalog, pg_temp;
SET LOCAL lock_timeout = :'lock_timeout';
SET LOCAL statement_timeout = :'statement_timeout';
SET LOCAL row_security = on;

DO $v24_expand_segment_e1$
DECLARE
    v_schema TEXT := pg_catalog.current_setting('kodex_v24.schema');
    v_q TEXT := pg_catalog.quote_ident(v_schema);
    v_ns OID := pg_catalog.current_setting('kodex_v24.ns_oid')::oid;
    v_app TEXT := pg_catalog.current_setting('kodex_v24.app_role');
    v_app_oid OID := pg_catalog.current_setting('kodex_v24.app_oid')::oid;
    v_ro TEXT := nullif(pg_catalog.current_setting('kodex_v24.ro_role', true), '');
    v_ro_oid OID := nullif(pg_catalog.current_setting('kodex_v24.ro_oid', true), '')::oid;
    v_maint_user TEXT := pg_catalog.current_setting('kodex_v24.maint_user');
    v_source_vers TEXT[] := pg_catalog.string_to_array(pg_catalog.current_setting('kodex_v24.source_app_versions'), ',');
    v_op_id TEXT := pg_catalog.current_setting('kodex_v24.operation_id');
    v_src RECORD;
    v_post_src RECORD;
    v_ag_oid OID;
    v_sc_oid OID;
    v_existing_cols INTEGER;
    v_existing_tbls INTEGER;
    v_existing_fns INTEGER;
    v_existing_trgs INTEGER;
    v_rec RECORD;
    v_tbl_owner NAME;
    v_fn_body TEXT;
    v_rdr NAME;
    v_xid TEXT;
BEGIN
    -- Canonical lock #1: serialize with startup gates & drops via schema_version AX.
    EXECUTE pg_catalog.format('LOCK TABLE %1$s.schema_version IN ACCESS EXCLUSIVE MODE', v_q);

    PERFORM pg_temp.kodex_v24_assert_version33(v_schema, v_ns);
    PERFORM pg_temp.kodex_v24_assert_s0_absent(v_schema, v_ns);
    PERFORM pg_temp.kodex_v24_assert_s1_absent(v_schema, v_ns);
    SELECT * INTO STRICT v_src FROM pg_temp.kodex_v24_assert_source_core(v_schema, v_ns);
    PERFORM pg_catalog.set_config('kodex_v24.pos_sha', v_src.pos_prosrc_sha256, false);

    SELECT max(c.oid) FILTER (WHERE c.relname = 'agents'),
           max(c.oid) FILTER (WHERE c.relname = 'schedules')
    INTO STRICT v_ag_oid, v_sc_oid
    FROM pg_catalog.pg_class c
    WHERE c.relnamespace = v_ns AND c.relname IN ('agents', 'schedules') AND c.relkind = 'r';

    SELECT count(*)::integer INTO v_existing_cols
    FROM pg_catalog.pg_attribute a
    WHERE NOT a.attisdropped AND (
        (a.attrelid = v_ag_oid AND a.attname IN (
            'durable_phase', 'has_pending_ask', 'root_agent_id', 'head_commit_index',
            'durable_version', 'child_count', 'activity_at', 'turn_status', 'cancelling_handoff_pending'
        ))
        OR (a.attrelid = v_sc_oid AND a.attname = 'version')
    );

    SELECT count(*)::integer INTO v_existing_tbls
    FROM pg_catalog.pg_class c
    WHERE c.relnamespace = v_ns AND c.relkind = 'r' AND c.relname IN (
        'kodex_v24_commit_patch', 'kodex_v24_dirty', 'kodex_v24_agent_coverage',
        'kodex_v24_blocker', 'kodex_v24_progress'
    );

    SELECT count(*)::integer INTO v_existing_fns
    FROM pg_catalog.pg_proc p
    WHERE p.pronamespace = v_ns AND pg_catalog.starts_with(p.proname, 'kodex_expand_');

    SELECT count(*)::integer INTO v_existing_trgs
    FROM pg_catalog.pg_trigger t
    JOIN pg_catalog.pg_class c ON c.oid = t.tgrelid
    WHERE c.relnamespace = v_ns AND NOT t.tgisinternal AND pg_catalog.starts_with(t.tgname, 'kodex_expand_');

    -- Idempotent re-entry if Expand DDL is already completely installed; fail-closed on partial state.
    IF v_existing_cols = 10 AND v_existing_tbls = 5 AND v_existing_fns = 6 AND v_existing_trgs = 6 THEN
        PERFORM pg_temp.kodex_v24_verify_expand_state(v_schema, v_ns, v_app, v_ro);
        RETURN;
    ELSIF v_existing_cols <> 0 OR v_existing_tbls <> 0 OR v_existing_fns <> 0 OR v_existing_trgs <> 0 THEN
        RAISE EXCEPTION 'Partial Expand state detected in % (cols=%/10, tbls=%/5, fns=%/6, trgs=%/6); reconcile before retrying.',
            v_schema, v_existing_cols, v_existing_tbls, v_existing_fns, v_existing_trgs;
    END IF;

    -- Lock affected business tables in deterministic dependency order before DDL & trigger install.
    EXECUTE pg_catalog.format(
        'LOCK TABLE %1$s.agents, %1$s.agent_commits, %1$s.agent_frozen_outcomes, %1$s.agent_compact_receipts, %1$s.pending_events, %1$s.pg_wakeup_outbox, %1$s.schedules IN ACCESS EXCLUSIVE MODE',
        v_q
    );

    -- Rule #1: additive columns only (no new indexes, CHECK, FK, UNIQUE, or views).
    EXECUTE pg_catalog.format($ddl$
        ALTER TABLE %1$s.agents
            ADD COLUMN durable_phase TEXT,
            ADD COLUMN has_pending_ask BOOLEAN,
            ADD COLUMN root_agent_id INTEGER,
            ADD COLUMN head_commit_index BIGINT,
            ADD COLUMN durable_version BIGINT,
            ADD COLUMN child_count BIGINT,
            ADD COLUMN activity_at TIMESTAMPTZ,
            ADD COLUMN turn_status TEXT,
            ADD COLUMN cancelling_handoff_pending BOOLEAN NOT NULL DEFAULT FALSE
    $ddl$, v_q);

    EXECUTE pg_catalog.format('ALTER TABLE %1$s.schedules ADD COLUMN version BIGINT', v_q);

    -- Rule #3: 5 isolated permanent private tables (zero sequences, zero cross-table FKs, zero RLS/rules/triggers).
    EXECUTE pg_catalog.format($ddl$
        CREATE TABLE %1$s.kodex_v24_commit_patch (
            commit_id BIGINT NOT NULL,
            agent_id INTEGER NOT NULL,
            commit_index BIGINT NOT NULL,
            part_index INTEGER NOT NULL,
            commit_type TEXT NOT NULL,
            rewrite_kind TEXT NOT NULL,
            old_payload JSONB NOT NULL,
            new_payload JSONB NOT NULL,
            old_payload_sha256 TEXT NOT NULL,
            new_payload_sha256 TEXT NOT NULL,
            old_is_public BOOLEAN NOT NULL,
            new_is_public BOOLEAN NOT NULL,
            source_revert_clock BIGINT NOT NULL,
            CONSTRAINT kodex_v24_commit_patch_pkey PRIMARY KEY (commit_id),
            CONSTRAINT kodex_v24_commit_patch_nonneg_check CHECK (
                commit_id > 0 AND agent_id >= 0 AND commit_index > 0 AND part_index >= 0 AND source_revert_clock >= 0
            ),
            CONSTRAINT kodex_v24_commit_patch_public_eq_check CHECK (old_is_public = new_is_public)
        );
        CREATE INDEX idx_kodex_v24_commit_patch_agent
            ON %1$s.kodex_v24_commit_patch (agent_id, commit_id);

        CREATE TABLE %1$s.kodex_v24_dirty (
            enqueued_at TIMESTAMPTZ NOT NULL,
            agent_id INTEGER,
            related_agent_id INTEGER,
            commit_id BIGINT,
            source_table TEXT NOT NULL,
            op TEXT NOT NULL,
            event_kind TEXT NOT NULL
        );

        CREATE TABLE %1$s.kodex_v24_agent_coverage (
            agent_id INTEGER NOT NULL,
            parent_agent_id INTEGER,
            root_agent_id INTEGER NOT NULL,
            durable_phase TEXT NOT NULL,
            has_pending_ask BOOLEAN NOT NULL,
            head_commit_index BIGINT NOT NULL,
            activity_at TIMESTAMPTZ,
            child_count BIGINT NOT NULL,
            legacy_frontier TEXT,
            pre_state_index BIGINT,
            pre_state_type TEXT,
            pre_pending_index BIGINT,
            commit_count BIGINT NOT NULL,
            patch_count BIGINT NOT NULL,
            patch_bytes BIGINT NOT NULL,
            evaluated_at TIMESTAMPTZ NOT NULL,
            CONSTRAINT kodex_v24_agent_coverage_pkey PRIMARY KEY (agent_id),
            CONSTRAINT kodex_v24_agent_coverage_check CHECK (
                agent_id >= 0 AND root_agent_id >= 0 AND head_commit_index >= 0
                AND child_count >= 0 AND commit_count >= 0 AND patch_count >= 0 AND patch_bytes >= 0
            )
        );
        CREATE INDEX idx_kodex_v24_agent_coverage_root
            ON %1$s.kodex_v24_agent_coverage (root_agent_id, agent_id);

        CREATE TABLE %1$s.kodex_v24_blocker (
            agent_id INTEGER NOT NULL,
            blocker_kind TEXT NOT NULL,
            commit_id BIGINT NOT NULL,
            detail TEXT NOT NULL,
            detected_at TIMESTAMPTZ NOT NULL,
            CONSTRAINT kodex_v24_blocker_pkey PRIMARY KEY (agent_id, blocker_kind, commit_id)
        );

        CREATE TABLE %1$s.kodex_v24_progress (
            id SMALLINT NOT NULL,
            barrier_xid TEXT NOT NULL,
            base_upper_agent_id INTEGER NOT NULL,
            base_cursor_agent_id INTEGER NOT NULL,
            base_scan_done BOOLEAN NOT NULL,
            base_batches BIGINT NOT NULL,
            dirty_batches BIGINT NOT NULL,
            dirty_rows_consumed BIGINT NOT NULL,
            clean_upper_commit_id BIGINT NOT NULL,
            clean_cursor_commit_id BIGINT NOT NULL,
            clean_batches BIGINT NOT NULL,
            clean_rows_applied BIGINT NOT NULL,
            clean_rows_disappeared BIGINT NOT NULL,
            updated_at TIMESTAMPTZ NOT NULL,
            CONSTRAINT kodex_v24_progress_pkey PRIMARY KEY (id),
            CONSTRAINT kodex_v24_progress_singleton_check CHECK (id = 1),
            CONSTRAINT kodex_v24_progress_nonneg_check CHECK (
                base_upper_agent_id >= -1 AND base_cursor_agent_id >= -1
                AND base_batches >= 0 AND dirty_batches >= 0 AND dirty_rows_consumed >= 0
                AND clean_upper_commit_id >= 0 AND clean_cursor_commit_id >= 0
                AND clean_batches >= 0 AND clean_rows_applied >= 0 AND clean_rows_disappeared >= 0
            )
        );
    $ddl$, v_q);

    -- Same-tx ownership alignment (when invoked as superuser), default privilege revocation & minimal ACLs.
    SELECT r.rolname INTO STRICT v_tbl_owner
    FROM pg_catalog.pg_class c JOIN pg_catalog.pg_roles r ON r.oid = c.relowner
    WHERE c.relnamespace = v_ns AND c.relname = 'agents' AND c.relkind = 'r';
    IF v_tbl_owner::text IS DISTINCT FROM current_user THEN
        EXECUTE pg_catalog.format('ALTER TABLE %1$s.kodex_v24_commit_patch OWNER TO %2$I', v_q, v_tbl_owner);
        EXECUTE pg_catalog.format('ALTER TABLE %1$s.kodex_v24_dirty OWNER TO %2$I', v_q, v_tbl_owner);
        EXECUTE pg_catalog.format('ALTER TABLE %1$s.kodex_v24_agent_coverage OWNER TO %2$I', v_q, v_tbl_owner);
        EXECUTE pg_catalog.format('ALTER TABLE %1$s.kodex_v24_blocker OWNER TO %2$I', v_q, v_tbl_owner);
        EXECUTE pg_catalog.format('ALTER TABLE %1$s.kodex_v24_progress OWNER TO %2$I', v_q, v_tbl_owner);
    END IF;
    EXECUTE pg_catalog.format(
        'REVOKE ALL PRIVILEGES ON TABLE %1$s.kodex_v24_commit_patch, %1$s.kodex_v24_dirty, %1$s.kodex_v24_agent_coverage, %1$s.kodex_v24_blocker, %1$s.kodex_v24_progress FROM PUBLIC',
        v_q
    );
    FOR v_rdr IN
        SELECT r.rolname FROM pg_catalog.pg_roles r
        WHERE r.rolname = 'kodex_sql_ro' OR (v_ro_oid IS NOT NULL AND r.oid = v_ro_oid)
    LOOP
        EXECUTE pg_catalog.format(
            'REVOKE ALL PRIVILEGES ON TABLE %1$s.kodex_v24_commit_patch, %1$s.kodex_v24_dirty, %1$s.kodex_v24_agent_coverage, %1$s.kodex_v24_blocker, %1$s.kodex_v24_progress FROM %2$I',
            v_q, v_rdr
        );
    END LOOP;
    IF NOT pg_catalog.pg_has_role(v_app_oid, (SELECT relowner FROM pg_catalog.pg_class WHERE relnamespace = v_ns AND relname = 'kodex_v24_dirty'), 'USAGE') THEN
        EXECUTE pg_catalog.format(
            'REVOKE ALL PRIVILEGES ON TABLE %1$s.kodex_v24_commit_patch, %1$s.kodex_v24_dirty, %1$s.kodex_v24_agent_coverage, %1$s.kodex_v24_blocker, %1$s.kodex_v24_progress FROM %2$I',
            v_q, v_app
        );
        EXECUTE pg_catalog.format('GRANT INSERT ON TABLE %1$s.kodex_v24_dirty TO %2$I', v_q, v_app);
    END IF;

    -- Rule #4: 6 independent BEFORE ROW I/U/D kodex_expand_* triggers & same-owner INVOKER functions.
    FOR v_rec IN
        SELECT * FROM (VALUES
            ('agents', 'kodex_expand_agents_dirty'),
            ('agent_commits', 'kodex_expand_commits_dirty'),
            ('agent_frozen_outcomes', 'kodex_expand_frozen_dirty'),
            ('agent_compact_receipts', 'kodex_expand_receipts_dirty'),
            ('pending_events', 'kodex_expand_events_dirty'),
            ('pg_wakeup_outbox', 'kodex_expand_outbox_dirty')
        ) AS s(tbl, nm)
    LOOP
        SELECT r.rolname INTO STRICT v_tbl_owner
        FROM pg_catalog.pg_class c
        JOIN pg_catalog.pg_roles r ON r.oid = c.relowner
        WHERE c.relnamespace = v_ns AND c.relname = v_rec.tbl AND c.relkind = 'r';

        v_fn_body := pg_temp.kodex_v24_expand_fn_body(v_schema, v_rec.tbl, v_maint_user, v_source_vers, v_op_id);
        EXECUTE pg_catalog.format(
            'CREATE FUNCTION %1$s.%2$I() RETURNS TRIGGER LANGUAGE plpgsql SECURITY INVOKER SET search_path = pg_catalog, pg_temp AS %3$L',
            v_q, v_rec.nm, v_fn_body
        );
        IF v_tbl_owner::text IS DISTINCT FROM current_user THEN
            EXECUTE pg_catalog.format('ALTER FUNCTION %1$s.%2$I() OWNER TO %3$I', v_q, v_rec.nm, v_tbl_owner);
        END IF;
        EXECUTE pg_catalog.format('REVOKE ALL PRIVILEGES ON FUNCTION %1$s.%2$I() FROM PUBLIC', v_q, v_rec.nm);
        IF NOT pg_catalog.pg_has_role(v_app_oid, v_tbl_owner, 'USAGE') THEN
            EXECUTE pg_catalog.format('REVOKE ALL PRIVILEGES ON FUNCTION %1$s.%2$I() FROM %3$I', v_q, v_rec.nm, v_app);
        END IF;
        FOR v_rdr IN
            SELECT r.rolname FROM pg_catalog.pg_roles r
            WHERE r.rolname = 'kodex_sql_ro' OR (v_ro_oid IS NOT NULL AND r.oid = v_ro_oid)
        LOOP
            EXECUTE pg_catalog.format('REVOKE ALL PRIVILEGES ON FUNCTION %1$s.%2$I() FROM %3$I', v_q, v_rec.nm, v_rdr);
        END LOOP;
        EXECUTE pg_catalog.format(
            'CREATE TRIGGER %2$I BEFORE INSERT OR UPDATE OR DELETE ON %1$s.%3$I FOR EACH ROW EXECUTE FUNCTION %1$s.%2$I()',
            v_q, v_rec.nm, v_rec.tbl
        );
    END LOOP;

    v_xid := pg_catalog.pg_current_xact_id()::text;
    EXECUTE pg_catalog.format($sql$
        INSERT INTO %1$s.kodex_v24_progress (
            id, barrier_xid, base_upper_agent_id, base_cursor_agent_id, base_scan_done,
            base_batches, dirty_batches, dirty_rows_consumed,
            clean_upper_commit_id, clean_cursor_commit_id, clean_batches,
            clean_rows_applied, clean_rows_disappeared, updated_at
        ) VALUES (
            1, $1, -1, -1, FALSE,
            0, 0, 0,
            0, 0, 0,
            0, 0, pg_catalog.clock_timestamp()
        )
    $sql$, v_q) USING v_xid;

    -- Verify exact installed Expand state & unchanged baseline functions BEFORE COMMIT.
    PERFORM pg_temp.kodex_v24_verify_expand_state(v_schema, v_ns, v_app, v_ro);
    SELECT * INTO STRICT v_post_src FROM pg_temp.kodex_v24_assert_source_core(v_schema, v_ns);
    IF v_post_src.baseline_fn_digest IS DISTINCT FROM v_src.baseline_fn_digest THEN
        RAISE EXCEPTION 'Baseline non-expand function digest drifted during Segment E1 (before=%, after=%).',
            v_src.baseline_fn_digest, v_post_src.baseline_fn_digest;
    END IF;
END
$v24_expand_segment_e1$;

COMMIT;

-- ----------------------------------------------------------------------------
-- Segment E2: Wait for antecedent writers (< barrier_xid) & freeze upper bound
-- ----------------------------------------------------------------------------
DO $v24_expand_segment_e2_barrier$
DECLARE
    v_schema TEXT := pg_catalog.current_setting('kodex_v24.schema');
    v_q TEXT := pg_catalog.quote_ident(v_schema);
    v_wait_limit INTEGER := pg_catalog.current_setting('kodex_v24.wait_writers_timeout_seconds')::integer;
    v_deadline TIMESTAMPTZ := pg_catalog.clock_timestamp() + pg_catalog.make_interval(secs => v_wait_limit);
    v_barrier_xid XID8;
    v_upper INTEGER;
    v_done BOOLEAN;
    v_xmin XID8;
    v_max_id INTEGER;
BEGIN
    SET LOCAL search_path = pg_catalog, pg_temp;
    EXECUTE pg_catalog.format(
        'SELECT barrier_xid::xid8, base_upper_agent_id, base_scan_done FROM %1$s.kodex_v24_progress WHERE id = 1',
        v_q
    ) INTO STRICT v_barrier_xid, v_upper, v_done;
    COMMIT;

    IF v_done OR v_upper >= 0 THEN
        RETURN;
    END IF;

    -- Poll until no antecedent write transaction (xid8 <= barrier_xid) remains active anywhere.
    LOOP
        SET LOCAL search_path = pg_catalog, pg_temp;
        v_xmin := pg_catalog.pg_snapshot_xmin(pg_catalog.pg_current_snapshot());
        COMMIT;

        EXIT WHEN v_xmin > v_barrier_xid;
        IF pg_catalog.clock_timestamp() >= v_deadline THEN
            RAISE EXCEPTION 'Timed out after %s waiting for antecedent writers <= barrier_xid % (current snapshot xmin=%).',
                v_wait_limit, v_barrier_xid, v_xmin;
        END IF;
        PERFORM pg_catalog.pg_sleep(0.1);
    END LOOP;

    -- Freeze fixed base_upper_agent_id on a fresh snapshot strictly after the antecedent-writer barrier.
    SET LOCAL search_path = pg_catalog, pg_temp;
    SET LOCAL row_security = on;
    EXECUTE pg_catalog.format('SELECT coalesce(max(agent_id), -1)::integer FROM %1$s.agents', v_q) INTO v_max_id;
    IF v_max_id < 0 THEN
        EXECUTE pg_catalog.format(
            'UPDATE %1$s.kodex_v24_progress SET base_upper_agent_id = -1, base_cursor_agent_id = -1, base_scan_done = TRUE, updated_at = pg_catalog.clock_timestamp() WHERE id = 1',
            v_q
        );
    ELSE
        EXECUTE pg_catalog.format(
            'UPDATE %1$s.kodex_v24_progress SET base_upper_agent_id = $1, updated_at = pg_catalog.clock_timestamp() WHERE id = 1 AND base_upper_agent_id = -1',
            v_q
        ) USING v_max_id;
    END IF;
    COMMIT;
END
$v24_expand_segment_e2_barrier$;

-- ----------------------------------------------------------------------------
-- Segment E3: Batched in-DB base keyset scan + online dirty queue catch-up
--             (top-level DO with per-batch COMMIT; zero business-table writes)
-- ----------------------------------------------------------------------------
DO $v24_expand_segment_e3_batches$
DECLARE
    v_schema TEXT := pg_catalog.current_setting('kodex_v24.schema');
    v_q TEXT := pg_catalog.quote_ident(v_schema);
    v_pos_sha TEXT := pg_catalog.current_setting('kodex_v24.pos_sha');
    v_batch_lt TEXT := pg_catalog.current_setting('kodex_v24.batch_lock_timeout');
    v_batch_st TEXT := pg_catalog.current_setting('kodex_v24.batch_statement_timeout');
    v_batch_max INTEGER := pg_catalog.current_setting('kodex_v24.batch_max_agents')::integer;
    v_dirty_lim INTEGER := pg_catalog.current_setting('kodex_v24.dirty_batch_limit')::integer;
    v_sleep_ms INTEGER := pg_catalog.current_setting('kodex_v24.batch_sleep_ms')::integer;
    v_max_batches INTEGER := pg_catalog.current_setting('kodex_v24.max_batches')::integer;
    v_max_bytes BIGINT := pg_catalog.current_setting('kodex_v24.expand_max_bytes')::bigint;
    v_max_wall INTEGER := pg_catalog.current_setting('kodex_v24.max_wall_seconds')::integer;
    v_started BIGINT := pg_catalog.current_setting('kodex_v24.started_epoch')::bigint;
    v_batches_run INTEGER := 0;
    v_bytes_run BIGINT := 0;
    v_upper INTEGER;
    v_cursor INTEGER;
    v_done BOOLEAN;
    v_ids INTEGER[];
    v_slice_max INTEGER;
    v_est_batch_bytes BIGINT;
    v_cand RECORD;
    v_ev RECORD;
    v_dr RECORD;
    v_dirty_rem BIGINT;
BEGIN
    -- Phase E3a: complete base keyset scan before consuming kodex_v24_dirty (hard batch/byte/wall budgets, P2-03).
    LOOP
        SET LOCAL search_path = pg_catalog, pg_temp;
        PERFORM pg_catalog.set_config('lock_timeout', v_batch_lt, true);
        PERFORM pg_catalog.set_config('statement_timeout', v_batch_st, true);
        SET LOCAL row_security = on;

        EXECUTE pg_catalog.format(
            'SELECT base_upper_agent_id, base_cursor_agent_id, base_scan_done FROM %1$s.kodex_v24_progress WHERE id = 1',
            v_q
        ) INTO STRICT v_upper, v_cursor, v_done;

        IF v_done THEN
            COMMIT;
            EXIT;
        END IF;

        IF v_batches_run >= v_max_batches
           OR v_bytes_run >= v_max_bytes
           OR (extract(epoch FROM pg_catalog.clock_timestamp())::bigint - v_started) >= v_max_wall THEN
            COMMIT;
            RAISE EXCEPTION 'E_BUDGET_EXCEEDED_LOCK_TICKET: base scan budget reached before completion (cursor=%, upper=%, batches_run=%, bytes_run=%, max_batches=%, max_bytes=%, max_wall_s=%); stop ticket, confirm quiescence, and authorize continuation.',
                v_cursor, v_upper, v_batches_run, v_bytes_run, v_max_batches, v_max_bytes, v_max_wall;
        END IF;

        -- Select contiguous agent slice bounded by BOTH batch_max_agents AND remaining expand_max_bytes.
        v_ids := ARRAY[]::integer[];
        v_slice_max := v_cursor;
        v_est_batch_bytes := 0;

        FOR v_cand IN EXECUTE pg_catalog.format($sql$
            SELECT a.agent_id,
                   coalesce((
                       SELECT sum(pg_catalog.octet_length(c.payload::text)::bigint)
                       FROM %1$s.agent_commits c WHERE c.agent_id = a.agent_id
                   ), 0::bigint) AS agent_bytes
            FROM %1$s.agents a
            WHERE a.agent_id > $1 AND a.agent_id <= $2
            ORDER BY a.agent_id ASC
            LIMIT $3
        $sql$, v_q) USING v_cursor, v_upper, v_batch_max LOOP
            IF v_cand.agent_bytes > v_max_bytes THEN
                COMMIT;
                RAISE EXCEPTION 'E_BUDGET_TOO_SMALL_LOCK_TICKET: agent_id=% (bytes=%) exceeds signed expand_max_bytes=%; reconcile or raise signed budget.',
                    v_cand.agent_id, v_cand.agent_bytes, v_max_bytes;
            END IF;
            IF v_bytes_run + v_est_batch_bytes + v_cand.agent_bytes > v_max_bytes THEN
                IF coalesce(pg_catalog.array_length(v_ids, 1), 0) = 0 THEN
                    COMMIT;
                    RAISE EXCEPTION 'E_BUDGET_EXCEEDED_LOCK_TICKET: projected next agent_id=% (bytes=%) exceeds remaining expand_max_bytes=% (used=%, cursor=%, upper=%); stop ticket, confirm quiescence, and authorize continuation.',
                        v_cand.agent_id, v_cand.agent_bytes, v_max_bytes, v_bytes_run, v_cursor, v_upper;
                END IF;
                EXIT;
            END IF;
            v_ids := pg_catalog.array_append(v_ids, v_cand.agent_id);
            v_slice_max := v_cand.agent_id;
            v_est_batch_bytes := v_est_batch_bytes + v_cand.agent_bytes;
        END LOOP;

        IF coalesce(pg_catalog.array_length(v_ids, 1), 0) = 0 THEN
            EXECUTE pg_catalog.format(
                'UPDATE %1$s.kodex_v24_progress SET base_cursor_agent_id = $1, base_scan_done = TRUE, updated_at = pg_catalog.clock_timestamp() WHERE id = 1',
                v_q
            ) USING v_upper;
            COMMIT;
            EXIT;
        END IF;

        SELECT * INTO STRICT v_ev FROM pg_temp.kodex_v24_eval_agents(
            v_schema, v_ids, v_pos_sha,
            v_max_bytes - v_bytes_run, v_max_bytes
        );
        -- P2-03: verify actual RC scanned_bytes BEFORE mutating progress or committing (rollback on overrun).
        IF v_ev.scanned_bytes > v_max_bytes THEN
            ROLLBACK;
            RAISE EXCEPTION 'E_BUDGET_TOO_SMALL_LOCK_TICKET: actual base batch scanned % bytes (cursor=%, slice_max=%), exceeding signed expand_max_bytes=%; batch rolled back without advancing cursor.',
                v_ev.scanned_bytes, v_cursor, v_slice_max, v_max_bytes;
        END IF;
        IF v_bytes_run + v_ev.scanned_bytes > v_max_bytes THEN
            ROLLBACK;
            RAISE EXCEPTION 'E_BUDGET_EXCEEDED_LOCK_TICKET: actual base batch scanned % bytes (used=%, cursor=%, slice_max=%, max_bytes=%); batch rolled back without advancing cursor; stop ticket, confirm quiescence, and authorize continuation.',
                v_ev.scanned_bytes, v_bytes_run, v_cursor, v_slice_max, v_max_bytes;
        END IF;
        EXECUTE pg_catalog.format($sql$
            UPDATE %1$s.kodex_v24_progress
            SET base_cursor_agent_id = $1,
                base_scan_done = ($1 >= base_upper_agent_id),
                base_batches = base_batches + 1,
                updated_at = pg_catalog.clock_timestamp()
            WHERE id = 1
        $sql$, v_q) USING v_slice_max;
        COMMIT;

        v_batches_run := v_batches_run + 1;
        v_bytes_run := v_bytes_run + v_ev.scanned_bytes;
        IF v_sleep_ms > 0 THEN
            PERFORM pg_catalog.pg_sleep(v_sleep_ms / 1000.0);
        END IF;
    END LOOP;

    -- Phase E3b: ONLY after base_scan_done = true, catch up kodex_v24_dirty via DELETE RETURNING + fresh snapshot.
    LOOP
        SET LOCAL search_path = pg_catalog, pg_temp;
        PERFORM pg_catalog.set_config('lock_timeout', v_batch_lt, true);
        PERFORM pg_catalog.set_config('statement_timeout', v_batch_st, true);
        SET LOCAL row_security = on;

        EXECUTE pg_catalog.format('SELECT base_scan_done FROM %1$s.kodex_v24_progress WHERE id = 1', v_q) INTO STRICT v_done;
        IF NOT v_done THEN
            COMMIT;
            RAISE EXCEPTION 'E_BUDGET_EXCEEDED_LOCK_TICKET: base_scan_done is FALSE after E3a; stop ticket and authorize continuation.';
        END IF;

        EXECUTE pg_catalog.format('SELECT count(*)::bigint FROM %1$s.kodex_v24_dirty', v_q) INTO STRICT v_dirty_rem;
        IF v_dirty_rem = 0 THEN
            COMMIT;
            EXIT;
        END IF;

        IF v_batches_run >= v_max_batches
           OR v_bytes_run >= v_max_bytes
           OR (extract(epoch FROM pg_catalog.clock_timestamp())::bigint - v_started) >= v_max_wall THEN
            COMMIT;
            RAISE EXCEPTION 'E_BUDGET_EXCEEDED_LOCK_TICKET: dirty catch-up budget reached with % dirty row(s) remaining (batches_run=%, bytes_run=%, max_batches=%, max_bytes=%, max_wall_s=%); stop ticket, confirm quiescence, and authorize continuation.',
                v_dirty_rem, v_batches_run, v_bytes_run, v_max_batches, v_max_bytes, v_max_wall;
        END IF;

        -- P2-03: dequeue the real dirty slice, resolve its FULL recursive closure, and verify
        -- budget against actual closure & scanned_bytes inside the SAME transaction before commit.
        -- Any budget breach raises & rolls back atomically, preserving all dequeued dirty rows.
        SELECT * INTO STRICT v_dr
        FROM pg_temp.kodex_v24_consume_dirty_batch(
            v_schema, v_pos_sha, v_dirty_lim,
            v_max_bytes - v_bytes_run, v_max_bytes
        );
        IF v_dr.popped_dirty = 0 THEN
            COMMIT;
            EXIT;
        END IF;

        IF v_dr.scanned_bytes > v_max_bytes THEN
            ROLLBACK;
            RAISE EXCEPTION 'E_BUDGET_TOO_SMALL_LOCK_TICKET: actual dirty batch scanned % bytes (popped=%, affected=%), exceeding signed expand_max_bytes=%; batch rolled back preserving dirty rows.',
                v_dr.scanned_bytes, v_dr.popped_dirty, v_dr.affected_agents, v_max_bytes;
        END IF;
        IF v_bytes_run + v_dr.scanned_bytes > v_max_bytes THEN
            ROLLBACK;
            RAISE EXCEPTION 'E_BUDGET_EXCEEDED_LOCK_TICKET: actual dirty batch scanned % bytes (used=%, max_bytes=%, popped=%, affected=%); batch rolled back preserving dirty rows; stop ticket, confirm quiescence, and authorize continuation.',
                v_dr.scanned_bytes, v_bytes_run, v_max_bytes, v_dr.popped_dirty, v_dr.affected_agents;
        END IF;

        EXECUTE pg_catalog.format($sql$
            UPDATE %1$s.kodex_v24_progress
            SET dirty_batches = dirty_batches + 1,
                dirty_rows_consumed = dirty_rows_consumed + $1,
                updated_at = pg_catalog.clock_timestamp()
            WHERE id = 1
        $sql$, v_q) USING v_dr.popped_dirty;
        COMMIT;

        v_batches_run := v_batches_run + 1;
        v_bytes_run := v_bytes_run + v_dr.scanned_bytes;
        IF v_sleep_ms > 0 THEN
            PERFORM pg_catalog.pg_sleep(v_sleep_ms / 1000.0);
        END IF;
    END LOOP;
END
$v24_expand_segment_e3_batches$;

-- ----------------------------------------------------------------------------
-- Sanitized summary & explicit session advisory lock release
-- ----------------------------------------------------------------------------
SELECT pg_catalog.current_setting('kodex_v24.operation_id') AS operation_id,
       pg_catalog.current_database() AS database_name,
       pg_catalog.current_setting('kodex_v24.schema') AS target_schema,
       'expand_online_pass_completed_not_final_clean' AS phase_outcome,
       pg_temp.kodex_v24_expand_summary(pg_catalog.current_setting('kodex_v24.schema')) AS summary_json,
       pg_temp.kodex_v24_release_lock() AS session_lock_released;
