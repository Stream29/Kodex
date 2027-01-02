-- ============================================================================
-- Kodex v0.24.0 Rolling Migration — Phase S0: Reversible Maintenance Prep (upgrade.sql)
-- ============================================================================
-- Plan: V0240M38 R2b §4 (S0 maintenance-only reversible preparation) & §2/§5.
--
-- Preconditions (all old API/Worker/Admin/RR/Agent SQL/jobs drained; isolated):
--   1. Phase E (`expand.sql`) installed and base_scan_done = true.
--   2. Zero other client backends on expected_db, zero prepared transactions.
--   3. S1 (`switch.sql`) NOT yet run; schema_version remains exact legacy33 (33).
--
-- What Phase S0 does (strictly reversible via rollback.sql before S1 opens):
--   1. Drains ALL remaining rows in kodex_v24_dirty via DELETE RETURNING + fresh
--      RC snapshot full-dependency recomputation (reusing proven E coverage;
--      NEVER rescans unchanged agent_commits or mutates physical history!).
--   2. Re-verifies zero dirty, zero §5 blockers, 1-to-1 coverage bijection,
--      zero orphan/drifted sparse patches, zero open turns, global tree parity,
--      legacy catalog_owner_revision 32-slot parity, and O-phase <= 2 MiB
--      per-root patch budget.
--   3. In one short atomic transaction (schema_version -> tenants -> users ->
--      agents AX): installs verbatim fresh DDL for:
--        - K = agent_acp_session_cursors (empty)
--        - projection_lane (+ idx_projection_lane_tenant_owner) & projection_change
--        - SECURITY DEFINER init_tenant_projection_lane() & init_user_projection_lanes()
--        - AFTER INSERT triggers tenants_init_projection_lane & users_init_projection_lanes
--      backfills 1 tenant_resource slot per tenant + 8 personal slots per user
--      (tail = 0, retained_from = 0), applies minimal ACLs (zero PUBLIC/reader),
--      and verifies exact DDL/constraints/FKs/triggers/ACLs, empty K & change log,
--      and zero tail/retained_from.
--
-- Required invocation:
--   psql "$OWNER_DSN" -X -v ON_ERROR_STOP=1 \
--     -v expected_db='<db_name>' \
--     -v target_schema='<schema_name>' \
--     -v app_role='<app_role>' \
--     -v read_only_role='<ro_role_or_empty>' \
--     -v operation_id='<op_id>' \
--     -f scripts/maintenance/to-0-24-0/upgrade.sql
-- ============================================================================

\ir edge.sql
\ir _common.sql
\ir _capture.sql
\ir _eval.sql

-- ----------------------------------------------------------------------------
-- Step S0.0: Isolation & Expand state precheck
-- ----------------------------------------------------------------------------
BEGIN;
SET LOCAL search_path = pg_catalog, pg_temp;
SET LOCAL lock_timeout = :'lock_timeout';
SET LOCAL statement_timeout = :'statement_timeout';
SET LOCAL row_security = on;

DO $v24_s0_precheck$
DECLARE
    v_db TEXT := pg_catalog.current_setting('kodex_v24.expected_db');
    v_schema TEXT := pg_catalog.current_setting('kodex_v24.schema');
    v_ns OID := pg_catalog.current_setting('kodex_v24.ns_oid')::oid;
    v_app TEXT := pg_catalog.current_setting('kodex_v24.app_role');
    v_ro TEXT := nullif(pg_catalog.current_setting('kodex_v24.ro_role', true), '');
    v_src RECORD;
BEGIN
    PERFORM pg_temp.kodex_v24_assert_isolation(v_db);
    PERFORM pg_temp.kodex_v24_assert_version33(v_schema, v_ns);
    PERFORM pg_temp.kodex_v24_assert_s1_absent(v_schema, v_ns);
    SELECT * INTO STRICT v_src FROM pg_temp.kodex_v24_assert_source_core(v_schema, v_ns);
    PERFORM pg_temp.kodex_v24_verify_expand_state(v_schema, v_ns, v_app, v_ro);
    PERFORM pg_catalog.set_config('kodex_v24.pos_sha', v_src.pos_prosrc_sha256, false);
END
$v24_s0_precheck$;

COMMIT;

-- ----------------------------------------------------------------------------
-- Step S0.1: Final isolated dirty catch-up (reuses E coverage; zero full rescan)
-- ----------------------------------------------------------------------------
DO $v24_s0_drain_dirty$
DECLARE
    v_db TEXT := pg_catalog.current_setting('kodex_v24.expected_db');
    v_schema TEXT := pg_catalog.current_setting('kodex_v24.schema');
    v_q TEXT := pg_catalog.quote_ident(v_schema);
    v_pos_sha TEXT := pg_catalog.current_setting('kodex_v24.pos_sha');
    v_batch_lt TEXT := pg_catalog.current_setting('kodex_v24.batch_lock_timeout');
    v_batch_st TEXT := pg_catalog.current_setting('kodex_v24.batch_statement_timeout');
    v_dirty_lim INTEGER := pg_catalog.current_setting('kodex_v24.dirty_batch_limit')::integer;
    v_max_batches INTEGER := pg_catalog.current_setting('kodex_v24.max_batches')::integer;
    v_max_bytes BIGINT := pg_catalog.current_setting('kodex_v24.expand_max_bytes')::bigint;
    v_max_wall INTEGER := pg_catalog.current_setting('kodex_v24.max_wall_seconds')::integer;
    v_started BIGINT := pg_catalog.current_setting('kodex_v24.started_epoch')::bigint;
    v_done BOOLEAN;
    v_dirty_rem BIGINT;
    v_batches INTEGER := 0;
    v_bytes_run BIGINT := 0;
    v_dr RECORD;
BEGIN
    LOOP
        SET LOCAL search_path = pg_catalog, pg_temp;
        PERFORM pg_catalog.set_config('lock_timeout', v_batch_lt, true);
        PERFORM pg_catalog.set_config('statement_timeout', v_batch_st, true);
        SET LOCAL row_security = on;

        PERFORM pg_temp.kodex_v24_assert_isolation(v_db);
        EXECUTE pg_catalog.format('SELECT base_scan_done FROM %1$s.kodex_v24_progress WHERE id = 1', v_q) INTO STRICT v_done;
        IF NOT v_done THEN
            ROLLBACK;
            RAISE EXCEPTION 'S0 refused: Expand base_scan_done is FALSE; complete expand.sql before S0.';
        END IF;

        EXECUTE pg_catalog.format('SELECT count(*)::bigint FROM %1$s.kodex_v24_dirty', v_q) INTO STRICT v_dirty_rem;
        IF v_dirty_rem = 0 THEN
            COMMIT;
            EXIT;
        END IF;

        IF v_batches >= v_max_batches
           OR v_bytes_run >= v_max_bytes
           OR (extract(epoch FROM pg_catalog.clock_timestamp())::bigint - v_started) >= v_max_wall THEN
            ROLLBACK;
            RAISE EXCEPTION 'E_BUDGET_EXCEEDED_LOCK_TICKET: S0 dirty drain budget reached with % dirty row(s) remaining (batches=%, bytes_run=%, max_batches=%, max_bytes=%, max_wall_s=%); stop ticket, confirm quiescence, and authorize continuation.',
                v_dirty_rem, v_batches, v_bytes_run, v_max_batches, v_max_bytes, v_max_wall;
        END IF;

        -- P2-B: pass real remaining expand_max_bytes so S0 enforces the exact same signed byte budget as E;
        -- any budget overrun rolls back before COMMIT, preserving dequeued dirty rows and progress counters.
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
            RAISE EXCEPTION 'E_BUDGET_TOO_SMALL_LOCK_TICKET: S0 dirty batch scanned % bytes (popped=%, affected=%), exceeding signed expand_max_bytes=%; batch rolled back preserving dirty rows.',
                v_dr.scanned_bytes, v_dr.popped_dirty, v_dr.affected_agents, v_max_bytes;
        END IF;
        IF v_bytes_run + v_dr.scanned_bytes > v_max_bytes THEN
            ROLLBACK;
            RAISE EXCEPTION 'E_BUDGET_EXCEEDED_LOCK_TICKET: S0 dirty batch scanned % bytes (used=%, max_bytes=%, popped=%, affected=%); batch rolled back preserving dirty rows; stop ticket, confirm quiescence, and authorize continuation.',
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
        v_batches := v_batches + 1;
        v_bytes_run := v_bytes_run + v_dr.scanned_bytes;
    END LOOP;
END
$v24_s0_drain_dirty$;

-- ----------------------------------------------------------------------------
-- Step S0.2: Atomic S0 DDL (K + projection_lane/change + AFTER DEFINER triggers),
--            set-based lane backfill, minimal ACLs, and full S0/readiness verification
-- ----------------------------------------------------------------------------
BEGIN;
SET LOCAL search_path = pg_catalog, pg_temp;
SET LOCAL lock_timeout = :'lock_timeout';
SET LOCAL statement_timeout = :'statement_timeout';
SET LOCAL row_security = on;

DO $v24_s0_install_and_verify$
DECLARE
    v_db TEXT := pg_catalog.current_setting('kodex_v24.expected_db');
    v_schema TEXT := pg_catalog.current_setting('kodex_v24.schema');
    v_q TEXT := pg_catalog.quote_ident(v_schema);
    v_ns OID := pg_catalog.current_setting('kodex_v24.ns_oid')::oid;
    v_app TEXT := pg_catalog.current_setting('kodex_v24.app_role');
    v_app_oid OID := pg_catalog.current_setting('kodex_v24.app_oid')::oid;
    v_ro TEXT := nullif(pg_catalog.current_setting('kodex_v24.ro_role', true), '');
    v_ro_oid OID := nullif(pg_catalog.current_setting('kodex_v24.ro_oid', true), '')::oid;
    v_max_root_bytes BIGINT := pg_catalog.current_setting('kodex_v24.max_root_patch_bytes')::bigint;
    c_uuid CONSTANT TEXT := '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$';
    v_s0_present INTEGER;
    v_readiness JSONB;
    v_s0_meta JSONB;
    v_bad TEXT;
    v_core_owner NAME;
    v_rdr NAME;
BEGIN
    -- Canonical lock order: schema_version -> tenants -> users -> agents.
    EXECUTE pg_catalog.format(
        'LOCK TABLE %1$s.schema_version, %1$s.tenants, %1$s.users, %1$s.agents IN ACCESS EXCLUSIVE MODE',
        v_q
    );

    PERFORM pg_temp.kodex_v24_assert_isolation(v_db);
    PERFORM pg_temp.kodex_v24_assert_version33(v_schema, v_ns);
    PERFORM pg_temp.kodex_v24_assert_s1_absent(v_schema, v_ns);
    PERFORM pg_temp.kodex_v24_assert_source_core(v_schema, v_ns);
    PERFORM pg_temp.kodex_v24_verify_expand_state(v_schema, v_ns, v_app, v_ro);

    -- Re-verify readiness (dirty=0, blockers=0, coverage 1:1, patches valid, turns closed, tree & budget OK).
    v_readiness := pg_temp.kodex_v24_verify_s0_readiness(v_schema, v_max_root_bytes);

    -- Principal UUID & orphan check before installing FK-backed projection_lane.
    EXECUTE pg_catalog.format($sql$
        SELECT CASE
            WHEN EXISTS (SELECT 1 FROM %1$s.tenants t WHERE t.tenant_id IS NULL OR (t.tenant_id COLLATE "C") !~ $1) THEN 'invalid_tenant_uuid'
            WHEN EXISTS (SELECT 1 FROM %1$s.users u WHERE u.user_id IS NULL OR u.tenant_id IS NULL
                         OR (u.user_id COLLATE "C") !~ $1 OR (u.tenant_id COLLATE "C") !~ $1
                         OR NOT EXISTS (SELECT 1 FROM %1$s.tenants t WHERE t.tenant_id = u.tenant_id)) THEN 'invalid_or_orphan_user'
            ELSE NULL END
    $sql$, v_q) INTO v_bad USING c_uuid;
    IF v_bad IS NOT NULL THEN
        RAISE EXCEPTION 'S0 principal integrity check failed: %.', v_bad;
    END IF;

    -- Count existing S0 objects (8 total -> verify-only re-entry; 0 -> fresh S0 install; 1..7 -> fail).
    SELECT
        (SELECT count(*) FROM pg_catalog.pg_class c WHERE c.relnamespace = v_ns
         AND c.relname IN ('agent_acp_session_cursors', 'projection_lane', 'projection_change', 'idx_projection_lane_tenant_owner'))
      + (SELECT count(*) FROM pg_catalog.pg_proc p WHERE p.pronamespace = v_ns
         AND p.proname IN ('init_tenant_projection_lane', 'init_user_projection_lanes'))
      + (SELECT count(*) FROM pg_catalog.pg_trigger t JOIN pg_catalog.pg_class c ON c.oid = t.tgrelid
         WHERE c.relnamespace = v_ns AND NOT t.tgisinternal
           AND t.tgname IN ('tenants_init_projection_lane', 'users_init_projection_lanes'))
    INTO v_s0_present;

    IF v_s0_present NOT IN (0, 8) THEN
        RAISE EXCEPTION 'Partial S0 state detected in % (%/8 objects present); reconcile before retrying.', v_schema, v_s0_present;
    END IF;

    IF v_s0_present = 0 THEN
        -- 1. Empty K = agent_acp_session_cursors (verbatim from kodex-fresh-core-tables.sql).
        EXECUTE pg_catalog.format($ddl$
            CREATE TABLE %1$s.agent_acp_session_cursors (
                agent_id INTEGER NOT NULL,
                client_config_id TEXT NOT NULL,
                cwd_environment TEXT NOT NULL,
                cwd_path TEXT NOT NULL,
                external_session_id TEXT NOT NULL,
                through_commit_index BIGINT NOT NULL,
                through_part_index INTEGER NOT NULL,
                CONSTRAINT agent_acp_session_cursors_pkey PRIMARY KEY (agent_id),
                CONSTRAINT agent_acp_session_cursors_agent_id_fkey
                    FOREIGN KEY (agent_id) REFERENCES %1$s.agents(agent_id) ON DELETE CASCADE,
                CONSTRAINT agent_acp_session_cursors_agent_id_check CHECK (agent_id >= 0),
                CONSTRAINT agent_acp_session_cursors_client_config_id_check CHECK (client_config_id ~ '[^[:space:]]'),
                CONSTRAINT agent_acp_session_cursors_cwd_environment_check CHECK (cwd_environment ~ '[^[:space:]]'),
                CONSTRAINT agent_acp_session_cursors_cwd_path_check CHECK (cwd_path ~ '[^[:space:]]'),
                CONSTRAINT agent_acp_session_cursors_external_session_id_check CHECK (external_session_id ~ '[^[:space:]]'),
                CONSTRAINT agent_acp_session_cursors_through_check CHECK (through_commit_index > 0 AND through_part_index >= 0)
            );
        $ddl$, v_q);

        -- 2. projection_lane & projection_change (verbatim from kodex-fresh-projection.sql).
        EXECUTE pg_catalog.format($ddl$
            CREATE TABLE %1$s.projection_lane (
                scope TEXT COLLATE "C" NOT NULL,
                lane SMALLINT NOT NULL,
                scope_kind TEXT NOT NULL,
                tenant_id TEXT NOT NULL,
                owner_user_id TEXT,
                tail BIGINT NOT NULL DEFAULT 0,
                retained_from BIGINT NOT NULL DEFAULT 0,
                CONSTRAINT projection_lane_pkey PRIMARY KEY (scope, lane),
                CONSTRAINT projection_lane_tenant_fkey
                    FOREIGN KEY (tenant_id) REFERENCES %1$s.tenants(tenant_id) ON DELETE CASCADE,
                CONSTRAINT projection_lane_owner_fkey
                    FOREIGN KEY (owner_user_id, tenant_id) REFERENCES %1$s.users(user_id, tenant_id) ON DELETE CASCADE,
                CONSTRAINT projection_lane_scope_kind_check CHECK (
                    scope_kind IN ('personal', 'tenant_resource')
                ),
                CONSTRAINT projection_lane_scope_shape_check CHECK (
                    (
                        scope_kind = 'personal'
                        AND owner_user_id IS NOT NULL
                        AND scope = (('personal:' || tenant_id || ':' || owner_user_id) COLLATE "C")
                        AND lane BETWEEN 0 AND 7
                    )
                    OR (
                        scope_kind = 'tenant_resource'
                        AND owner_user_id IS NULL
                        AND scope = (('tenant_resource:' || tenant_id) COLLATE "C")
                        AND lane = 0
                    )
                ),
                CONSTRAINT projection_lane_bounds_check CHECK (
                    retained_from >= 0 AND tail >= retained_from
                )
            );
            CREATE INDEX idx_projection_lane_tenant_owner
                ON %1$s.projection_lane (tenant_id, owner_user_id);

            CREATE TABLE %1$s.projection_change (
                scope TEXT COLLATE "C" NOT NULL,
                lane SMALLINT NOT NULL,
                position BIGINT NOT NULL,
                change_set TEXT NOT NULL,
                committed_at TIMESTAMPTZ NOT NULL DEFAULT now(),
                CONSTRAINT projection_change_pkey PRIMARY KEY (scope, lane, position),
                CONSTRAINT projection_change_lane_fkey
                    FOREIGN KEY (scope, lane) REFERENCES %1$s.projection_lane(scope, lane) ON DELETE CASCADE,
                CONSTRAINT projection_change_position_check CHECK (position >= 1),
                CONSTRAINT projection_change_change_set_size_check CHECK (
                    pg_catalog.octet_length(change_set) BETWEEN 1 AND 16384
                )
            );
        $ddl$, v_q);

        -- 3. Verbatim SECURITY DEFINER tenant/user AFTER INSERT initializers (shared canonical body with _capture.sql).
        EXECUTE pg_catalog.format(
            'CREATE FUNCTION %1$I.init_tenant_projection_lane() RETURNS TRIGGER LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, %2$s, pg_temp AS %3$L',
            v_schema, v_q, pg_temp.kodex_v24_s0_init_fn_body(v_schema, 'tenant')
        );
        EXECUTE pg_catalog.format(
            'CREATE FUNCTION %1$I.init_user_projection_lanes() RETURNS TRIGGER LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, %2$s, pg_temp AS %3$L',
            v_schema, v_q, pg_temp.kodex_v24_s0_init_fn_body(v_schema, 'user')
        );

        EXECUTE pg_catalog.format(
            'CREATE TRIGGER tenants_init_projection_lane AFTER INSERT ON %1$s.tenants FOR EACH ROW EXECUTE FUNCTION %1$s.init_tenant_projection_lane()',
            v_q
        );
        EXECUTE pg_catalog.format(
            'CREATE TRIGGER users_init_projection_lanes AFTER INSERT ON %1$s.users FOR EACH ROW EXECUTE FUNCTION %1$s.init_user_projection_lanes()',
            v_q
        );

        -- Keep ownership aligned with core tables (tenants/agents) when invoked as superuser.
        SELECT r.rolname INTO STRICT v_core_owner
        FROM pg_catalog.pg_class c JOIN pg_catalog.pg_roles r ON r.oid = c.relowner
        WHERE c.relnamespace = v_ns AND c.relname = 'tenants' AND c.relkind = 'r';
        IF v_core_owner::text IS DISTINCT FROM current_user THEN
            EXECUTE pg_catalog.format('ALTER TABLE %1$s.agent_acp_session_cursors OWNER TO %2$I', v_q, v_core_owner);
            EXECUTE pg_catalog.format('ALTER TABLE %1$s.projection_lane OWNER TO %2$I', v_q, v_core_owner);
            EXECUTE pg_catalog.format('ALTER TABLE %1$s.projection_change OWNER TO %2$I', v_q, v_core_owner);
            EXECUTE pg_catalog.format('ALTER FUNCTION %1$s.init_tenant_projection_lane() OWNER TO %2$I', v_q, v_core_owner);
            EXECUTE pg_catalog.format('ALTER FUNCTION %1$s.init_user_projection_lanes() OWNER TO %2$I', v_q, v_core_owner);
        END IF;

        -- 4. Set-based backfill: 1 resource lane per tenant + 8 personal lanes per user (tail=0, retained_from=0).
        EXECUTE pg_catalog.format($sql$
            INSERT INTO %1$s.projection_lane (scope, lane, scope_kind, tenant_id, owner_user_id, tail, retained_from)
            SELECT (('tenant_resource:' || t.tenant_id) COLLATE "C"), 0::smallint, 'tenant_resource', t.tenant_id, NULL, 0::bigint, 0::bigint
            FROM %1$s.tenants AS t ORDER BY t.tenant_id COLLATE "C"
        $sql$, v_q);

        EXECUTE pg_catalog.format($sql$
            INSERT INTO %1$s.projection_lane (scope, lane, scope_kind, tenant_id, owner_user_id, tail, retained_from)
            SELECT (('personal:' || u.tenant_id || ':' || u.user_id) COLLATE "C"), g.lane::smallint, 'personal', u.tenant_id, u.user_id, 0::bigint, 0::bigint
            FROM %1$s.users AS u CROSS JOIN pg_catalog.generate_series(0, 7) AS g(lane)
            ORDER BY u.tenant_id COLLATE "C", u.user_id COLLATE "C", g.lane
        $sql$, v_q);

        -- 5. Least-privilege ACLs (zero PUBLIC, zero readers, exact app_role scope).
        EXECUTE pg_catalog.format(
            'REVOKE ALL PRIVILEGES ON TABLE %1$s.agent_acp_session_cursors, %1$s.projection_lane, %1$s.projection_change FROM PUBLIC',
            v_q
        );
        EXECUTE pg_catalog.format(
            'REVOKE ALL PRIVILEGES ON FUNCTION %1$s.init_tenant_projection_lane(), %1$s.init_user_projection_lanes() FROM PUBLIC',
            v_q
        );

        FOR v_rdr IN
            SELECT r.rolname FROM pg_catalog.pg_roles r
            WHERE r.rolname = 'kodex_sql_ro' OR (v_ro_oid IS NOT NULL AND r.oid = v_ro_oid)
        LOOP
            EXECUTE pg_catalog.format(
                'REVOKE ALL PRIVILEGES ON TABLE %1$s.agent_acp_session_cursors, %1$s.projection_lane, %1$s.projection_change FROM %2$I',
                v_q, v_rdr
            );
            EXECUTE pg_catalog.format(
                'REVOKE ALL PRIVILEGES ON FUNCTION %1$s.init_tenant_projection_lane(), %1$s.init_user_projection_lanes() FROM %2$I',
                v_q, v_rdr
            );
        END LOOP;

        IF NOT pg_catalog.pg_has_role(v_app_oid, (SELECT relowner FROM pg_catalog.pg_class WHERE relnamespace = v_ns AND relname = 'agent_acp_session_cursors'), 'USAGE') THEN
            EXECUTE pg_catalog.format('REVOKE ALL PRIVILEGES ON TABLE %1$s.agent_acp_session_cursors FROM %2$I', v_q, v_app);
            EXECUTE pg_catalog.format('GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE %1$s.agent_acp_session_cursors TO %2$I', v_q, v_app);
        END IF;
        IF NOT pg_catalog.pg_has_role(v_app_oid, (SELECT relowner FROM pg_catalog.pg_class WHERE relnamespace = v_ns AND relname = 'projection_lane'), 'USAGE') THEN
            EXECUTE pg_catalog.format('REVOKE ALL PRIVILEGES ON TABLE %1$s.projection_lane FROM %2$I', v_q, v_app);
            EXECUTE pg_catalog.format('GRANT SELECT, UPDATE ON TABLE %1$s.projection_lane TO %2$I', v_q, v_app);
        END IF;
        IF NOT pg_catalog.pg_has_role(v_app_oid, (SELECT relowner FROM pg_catalog.pg_class WHERE relnamespace = v_ns AND relname = 'projection_change'), 'USAGE') THEN
            EXECUTE pg_catalog.format('REVOKE ALL PRIVILEGES ON TABLE %1$s.projection_change FROM %2$I', v_q, v_app);
            EXECUTE pg_catalog.format('GRANT SELECT, INSERT, DELETE ON TABLE %1$s.projection_change TO %2$I', v_q, v_app);
        END IF;
        IF NOT pg_catalog.pg_has_role(v_app_oid, (SELECT proowner FROM pg_catalog.pg_proc WHERE pronamespace = v_ns AND proname = 'init_tenant_projection_lane' AND pronargs = 0), 'USAGE') THEN
            EXECUTE pg_catalog.format('REVOKE ALL PRIVILEGES ON FUNCTION %1$s.init_tenant_projection_lane() FROM %2$I', v_q, v_app);
        END IF;
        IF NOT pg_catalog.pg_has_role(v_app_oid, (SELECT proowner FROM pg_catalog.pg_proc WHERE pronamespace = v_ns AND proname = 'init_user_projection_lanes' AND pronargs = 0), 'USAGE') THEN
            EXECUTE pg_catalog.format('REVOKE ALL PRIVILEGES ON FUNCTION %1$s.init_user_projection_lanes() FROM %2$I', v_q, v_app);
        END IF;
    END IF;

    -- 6. Post-S0 verification via canonical shared verifier (both fresh S0 install and zero-write re-entry).
    v_s0_meta := pg_temp.kodex_v24_verify_s0_complete(v_schema, v_ns, v_app, v_ro);
    PERFORM pg_temp.kodex_v24_assert_source_core(v_schema, v_ns);
    PERFORM pg_temp.kodex_v24_assert_isolation(v_db);
    PERFORM pg_catalog.set_config(
        'kodex_v24.s0_summary',
        (v_readiness || v_s0_meta || pg_catalog.jsonb_build_object('s0_reentry', (v_s0_present = 8)))::text,
        false
    );
END
$v24_s0_install_and_verify$;

COMMIT;

SELECT pg_catalog.current_setting('kodex_v24.operation_id') AS operation_id,
       pg_catalog.current_database() AS database_name,
       pg_catalog.current_setting('kodex_v24.schema') AS target_schema,
       's0_prep_completed_reversible_before_s1' AS phase_outcome,
       pg_catalog.current_setting('kodex_v24.s0_summary')::jsonb AS summary_json,
       pg_temp.kodex_v24_release_lock() AS session_lock_released;
