-- ============================================================================
-- Kodex v0.24.0 Rolling Migration — Phase S0 True Reverse (rollback.sql)
-- ============================================================================
-- Plan: V0240M38 R2b §4 (S0 reversible preparation -> restore E state).
--
-- Strict Eligibility Gate:
--   Execute ONLY when ALL of the following hold:
--     1. S1 (`switch.sql`) has NOT been authorized/executed (schema_version = 33,
--        zero S1 indexes/constraints/R8 schemas/cutover changes).
--     2. Continuous isolation holds (zero other client backends on expected_db,
--        zero prepared transactions, zero business writes since S0).
--     3. Separate explicit approval obtained.
--
-- What rollback.sql does:
--   Removes ONLY the S0 objects (users/tenants projection triggers, initializer
--   functions, projection_change, projection_lane, agent_acp_session_cursors)
--   using AX NOWAIT + plain DROP ... RESTRICT, restoring the clean Phase E state
--   so the operator may subsequently execute `rollback-expand.sql` if returning
--   all the way to PG33 Exact.
--
-- Required invocation:
--   psql "$OWNER_DSN" -X -v ON_ERROR_STOP=1 \
--     -v expected_db='<db_name>' \
--     -v target_schema='<schema_name>' \
--     -v app_role='<app_role>' \
--     -v read_only_role='<ro_role_or_empty>' \
--     -v operation_id='<op_id>' \
--     -f scripts/maintenance/to-0-24-0/rollback.sql
-- ============================================================================

\ir edge.sql
\ir _common.sql
\ir _capture.sql

BEGIN;
SET LOCAL search_path = pg_catalog, pg_temp;
SET LOCAL lock_timeout = :'lock_timeout';
SET LOCAL statement_timeout = :'statement_timeout';
SET LOCAL row_security = on;

DO $v24_s0_rollback$
DECLARE
    v_db TEXT := pg_catalog.current_setting('kodex_v24.expected_db');
    v_schema TEXT := pg_catalog.current_setting('kodex_v24.schema');
    v_q TEXT := pg_catalog.quote_ident(v_schema);
    v_ns OID := pg_catalog.current_setting('kodex_v24.ns_oid')::oid;
    v_app TEXT := pg_catalog.current_setting('kodex_v24.app_role');
    v_ro TEXT := nullif(pg_catalog.current_setting('kodex_v24.ro_role', true), '');
    v_s0_present INTEGER;
    v_s0_extra INTEGER;
    v_cnt BIGINT;
BEGIN
    -- Canonical lock #1: schema_version AX.
    EXECUTE pg_catalog.format('LOCK TABLE %1$s.schema_version IN ACCESS EXCLUSIVE MODE', v_q);

    PERFORM pg_temp.kodex_v24_assert_isolation(v_db);
    PERFORM pg_temp.kodex_v24_assert_version33(v_schema, v_ns);
    PERFORM pg_temp.kodex_v24_assert_s1_absent(v_schema, v_ns);
    PERFORM pg_temp.kodex_v24_assert_source_core(v_schema, v_ns);
    PERFORM pg_temp.kodex_v24_verify_expand_state(v_schema, v_ns, v_app, v_ro);

    -- P2-02: accept ONLY exact complete S0 (8/8 canonical objects, 0 extra) OR
    -- exact complete E (0/8 objects, zero-write re-entry); reject any mixed/partial state!
    SELECT
        (SELECT count(*) FROM pg_catalog.pg_class c WHERE c.relnamespace = v_ns
         AND c.relname IN ('agent_acp_session_cursors', 'projection_lane', 'projection_change', 'idx_projection_lane_tenant_owner'))
      + (SELECT count(*) FROM pg_catalog.pg_proc p WHERE p.pronamespace = v_ns
         AND p.proname IN ('init_tenant_projection_lane', 'init_user_projection_lanes') AND p.pronargs = 0)
      + (SELECT count(*) FROM pg_catalog.pg_trigger t JOIN pg_catalog.pg_class c ON c.oid = t.tgrelid
         WHERE c.relnamespace = v_ns AND NOT t.tgisinternal
           AND t.tgname IN ('tenants_init_projection_lane', 'users_init_projection_lanes'))
    INTO STRICT v_s0_present;

    SELECT count(*)::integer INTO STRICT v_s0_extra
    FROM pg_catalog.pg_proc p
    WHERE p.pronamespace = v_ns
      AND p.proname IN ('init_tenant_projection_lane', 'init_user_projection_lanes')
      AND p.pronargs <> 0;

    -- Idempotent target re-entry (complete E state with zero S0 objects): zero writes.
    IF v_s0_present = 0 AND v_s0_extra = 0 THEN
        PERFORM pg_temp.kodex_v24_assert_s0_absent(v_schema, v_ns);
        RETURN;
    END IF;

    IF v_s0_present <> 8 OR v_s0_extra <> 0 THEN
        RAISE EXCEPTION 'Refusing S0 rollback: partial/mixed S0 state detected in % (present=%/8, overloaded_fns=%); stop and reconcile.',
            v_schema, v_s0_present, v_s0_extra;
    END IF;

    -- Acquire AX NOWAIT unconditionally in canonical dependency order across principal & ALL S0 tables.
    EXECUTE pg_catalog.format(
        'LOCK TABLE %1$s.tenants, %1$s.users, %1$s.agents, %1$s.projection_change, %1$s.projection_lane, %1$s.agent_acp_session_cursors IN ACCESS EXCLUSIVE MODE NOWAIT',
        v_q
    );

    -- Prove 100% valid complete S0 state (definitions, ownership, ACLs, empty K/change, zero watermarks, exact 1+8*N lanes).
    PERFORM pg_temp.kodex_v24_verify_s0_complete(v_schema, v_ns, v_app, v_ro);

    -- Prove continuous isolation & zero business writes since S0.
    EXECUTE pg_catalog.format('SELECT count(*)::bigint FROM %1$s.kodex_v24_dirty', v_q) INTO v_cnt;
    IF v_cnt <> 0 THEN
        RAISE EXCEPTION 'Refusing S0 rollback: kodex_v24_dirty is non-empty (% row(s)); business writes occurred since S0.', v_cnt;
    END IF;

    EXECUTE pg_catalog.format($sql$
        SELECT count(*)::bigint FROM %1$s.agents
        WHERE durable_phase IS NOT NULL OR has_pending_ask IS NOT NULL OR root_agent_id IS NOT NULL
           OR head_commit_index IS NOT NULL OR durable_version IS NOT NULL OR child_count IS NOT NULL
           OR activity_at IS NOT NULL OR turn_status IS NOT NULL OR cancelling_handoff_pending IS DISTINCT FROM FALSE
    $sql$, v_q) INTO v_cnt;
    IF v_cnt <> 0 THEN
        RAISE EXCEPTION 'Refusing S0 rollback: %.agents has % row(s) with populated target columns.', v_schema, v_cnt;
    END IF;

    EXECUTE pg_catalog.format('SELECT count(*)::bigint FROM %1$s.schedules WHERE version IS NOT NULL', v_q) INTO v_cnt;
    IF v_cnt <> 0 THEN
        RAISE EXCEPTION 'Refusing S0 rollback: %.schedules has % row(s) with populated version.', v_schema, v_cnt;
    END IF;

    -- Deterministic reverse-order plain DROP ... RESTRICT of all 8 verified S0 objects (ZERO IF EXISTS).
    EXECUTE pg_catalog.format('DROP TRIGGER users_init_projection_lanes ON %1$s.users RESTRICT', v_q);
    EXECUTE pg_catalog.format('DROP TRIGGER tenants_init_projection_lane ON %1$s.tenants RESTRICT', v_q);
    EXECUTE pg_catalog.format('DROP FUNCTION %1$s.init_user_projection_lanes() RESTRICT', v_q);
    EXECUTE pg_catalog.format('DROP FUNCTION %1$s.init_tenant_projection_lane() RESTRICT', v_q);
    EXECUTE pg_catalog.format('DROP TABLE %1$s.projection_change RESTRICT', v_q);
    EXECUTE pg_catalog.format('DROP INDEX %1$s.idx_projection_lane_tenant_owner RESTRICT', v_q);
    EXECUTE pg_catalog.format('DROP TABLE %1$s.projection_lane RESTRICT', v_q);
    EXECUTE pg_catalog.format('DROP TABLE %1$s.agent_acp_session_cursors RESTRICT', v_q);

    -- Post-verify: zero S0 residuals, intact E state, exact source core, continuous isolation.
    PERFORM pg_temp.kodex_v24_assert_s0_absent(v_schema, v_ns);
    PERFORM pg_temp.kodex_v24_verify_expand_state(v_schema, v_ns, v_app, v_ro);
    PERFORM pg_temp.kodex_v24_assert_source_core(v_schema, v_ns);
    PERFORM pg_temp.kodex_v24_assert_isolation(v_db);
END
$v24_s0_rollback$;

COMMIT;

SELECT pg_catalog.current_setting('kodex_v24.operation_id') AS operation_id,
       pg_catalog.current_database() AS database_name,
       pg_catalog.current_setting('kodex_v24.schema') AS target_schema,
       's0_rollback_restored_to_expand_state' AS phase_outcome,
       pg_temp.kodex_v24_release_lock() AS session_lock_released;
