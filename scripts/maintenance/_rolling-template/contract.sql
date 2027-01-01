-- ============================================================================
-- Kodex Rolling Migration Template (PostgreSQL 17): CONTRACT PHASE
-- ============================================================================
-- DO NOT RUN THIS TEMPLATE DIRECTLY.
-- Copy scripts/maintenance/_rolling-template/ to scripts/maintenance/<step>/,
-- instantiate every <PLACEHOLDER>, complete review, and remove the default
-- template guard below before execution.
--
-- Strict Preconditions (RMF38 R4 §3):
--   Execute ONLY under separate explicit approval AFTER Switch completed AND:
--     1. Zero old-version Pods, zero old-version re-pulls/restarts, zero active
--        old-version connections or transactions, and zero prepared transactions.
--     2. Zero unflipped generations, zero legacy payloads, and zero pending
--        dependencies on objects scheduled for removal.
--     3. Target version equals expected_source_version for same-D thin cleanup
--        releases (zero-write version check) OR advances via strict version CAS.
--
-- Safe Contract Discipline (RMF38 R4 §3):
--   - Single executor psql -X, ON_ERROR_STOP, AUTOCOMMIT ON, NEVER -1.
--   - Holds DBXYZ session advisory lock (hashtext('kodex.schema.init'), namespaceOid::oid::int4)
--     across segments; releases before operator runs separate-connection Exact verify-only.
--   - Constraint tightening: add NOT VALID in short AX segment, then VALIDATE CONSTRAINT in
--     independent short transactions bounded by validate_statement_timeout.
--   - ALL drops (old columns/tables/indexes, kodex_expand_* fences, invalid indexes):
--     short tx locking schema_version AX -> affected tables AX NOWAIT (dependency order) ->
--     plain DROP ... RESTRICT (NEVER DROP INDEX CONCURRENTLY; stop on contention/timeout).
--   - Target-state re-entry MUST perform zero writes.
--
-- Required invocation:
--   psql "$OWNER_DSN" -X -v ON_ERROR_STOP=1 \
--     -v expected_db='<db_name>' \
--     -v target_schema='<schema_name>' \
--     -v expected_source_version='33' \
--     -v target_version='33' \
--     -v lock_timeout='10s' \
--     -v statement_timeout='60s' \
--     -v validate_statement_timeout='120s' \
--     -f scripts/maintenance/<step>/contract.sql
-- ============================================================================

\set ON_ERROR_STOP on
\set AUTOCOMMIT on

-- DEFAULT FAIL-CLOSED GUARD: remove ONLY in an instantiated scripts/maintenance/<step>/contract.sql.
DO $template_guard$
BEGIN
    RAISE EXCEPTION
        'Uninstantiated rolling migration template (contract.sql). Copy scripts/maintenance/_rolling-template/ '
        'to scripts/maintenance/<step>/, instantiate every placeholder, review, and remove this guard.';
END
$template_guard$;

-- ----------------------------------------------------------------------------
-- 0. Enforce AUTOCOMMIT (forbid psql -1 / --single-transaction / outer BEGIN)
-- ----------------------------------------------------------------------------
DO $forbid_single_tx_probe$
BEGIN
    IF pg_catalog.txid_current_if_assigned() IS NOT NULL THEN
        RAISE EXCEPTION 'Rolling contract.sql requires AUTOCOMMIT and MUST NOT run with psql -1 or an active transaction.';
    END IF;
    PERFORM pg_catalog.set_config('kodex_rolling.outer_tx_probe', 'active', true);
END
$forbid_single_tx_probe$;

DO $forbid_single_tx_confirm$
BEGIN
    IF pg_catalog.current_setting('kodex_rolling.outer_tx_probe', true) = 'active' THEN
        RAISE EXCEPTION 'Detected active outer transaction (psql -1 or BEGIN). Re-run with psql -X -v ON_ERROR_STOP=1 without -1.';
    END IF;
END
$forbid_single_tx_confirm$;

-- ----------------------------------------------------------------------------
-- 1. Validate required psql variables
-- ----------------------------------------------------------------------------
\if :{?expected_db}
\else
    DO $$ BEGIN RAISE EXCEPTION 'Missing required -v expected_db=...'; END $$;
\endif
\if :{?target_schema}
\else
    DO $$ BEGIN RAISE EXCEPTION 'Missing required -v target_schema=...'; END $$;
\endif
\if :{?expected_source_version}
\else
    DO $$ BEGIN RAISE EXCEPTION 'Missing required -v expected_source_version=...'; END $$;
\endif
\if :{?target_version}
\else
    DO $$ BEGIN RAISE EXCEPTION 'Missing required -v target_version=...'; END $$;
\endif
\if :{?lock_timeout}
\else
    \set lock_timeout '10s'
\endif
\if :{?statement_timeout}
\else
    \set statement_timeout '60s'
\endif
\if :{?validate_statement_timeout}
\else
    \set validate_statement_timeout '120s'
\endif

SELECT pg_catalog.set_config('kodex_rolling.expected_db', :'expected_db', false) AS cfg_db,
       pg_catalog.set_config('kodex_rolling.target_schema', :'target_schema', false) AS cfg_schema,
       pg_catalog.set_config('kodex_rolling.expected_source_version', :'expected_source_version', false) AS cfg_src_ver,
       pg_catalog.set_config('kodex_rolling.target_version', :'target_version', false) AS cfg_tgt_ver,
       pg_catalog.set_config('kodex_rolling.lock_timeout', :'lock_timeout', false) AS cfg_lt,
       pg_catalog.set_config('kodex_rolling.statement_timeout', :'statement_timeout', false) AS cfg_st,
       pg_catalog.set_config('kodex_rolling.validate_statement_timeout', :'validate_statement_timeout', false) AS cfg_val \gset

-- ----------------------------------------------------------------------------
-- 2. Preflight: primary, DB identity, trusted schema, full visibility,
--    zero prepared xacts, legacy lock absence, and session advisory lock
-- ----------------------------------------------------------------------------
DO $preflight_and_session_lock$
DECLARE
    v_expected_db TEXT := nullif(pg_catalog.current_setting('kodex_rolling.expected_db', true), '');
    v_schema TEXT := nullif(pg_catalog.current_setting('kodex_rolling.target_schema', true), '');
    v_src_ver INTEGER := pg_catalog.current_setting('kodex_rolling.expected_source_version', true)::integer;
    v_tgt_ver INTEGER := pg_catalog.current_setting('kodex_rolling.target_version', true)::integer;
    v_ns OID;
    v_db_oid OID;
    v_sv_oid OID;
    v_sv_owner OID;
    v_lock_k1 INTEGER := pg_catalog.hashtext('kodex.schema.init');
    v_lock_k2 INTEGER;
    v_cur_super BOOLEAN;
    v_cur_bypassrls BOOLEAN;
    v_prepared_count BIGINT;
BEGIN
    SET LOCAL search_path = pg_catalog, pg_temp;

    IF v_tgt_ver < v_src_ver THEN
        RAISE EXCEPTION 'Downgrading schema_version (% -> %) is forbidden.', v_src_ver, v_tgt_ver;
    END IF;
    IF pg_catalog.pg_is_in_recovery() THEN
        RAISE EXCEPTION 'Target PostgreSQL instance is in recovery (standby); primary required.';
    END IF;
    IF pg_catalog.current_database() IS DISTINCT FROM v_expected_db THEN
        RAISE EXCEPTION 'Connected database "%" does not match expected_db "%".', pg_catalog.current_database(), v_expected_db;
    END IF;
    IF pg_catalog.current_setting('standard_conforming_strings') IS DISTINCT FROM 'on' THEN
        RAISE EXCEPTION 'Requires standard_conforming_strings = on.';
    END IF;
    IF pg_catalog.current_setting('default_transaction_read_only') IS DISTINCT FROM 'off' THEN
        RAISE EXCEPTION 'Requires a read-write session (default_transaction_read_only = off).';
    END IF;
    IF pg_catalog.current_setting('default_transaction_isolation') IS DISTINCT FROM 'read committed' THEN
        RAISE EXCEPTION 'Requires default_transaction_isolation = read committed.';
    END IF;
    IF v_schema IS NULL OR pg_catalog.btrim(v_schema) = ''
       OR v_schema LIKE 'pg\_%' OR v_schema = 'information_schema' THEN
        RAISE EXCEPTION 'Invalid target_schema "%".', v_schema;
    END IF;

    SELECT n.oid INTO v_ns FROM pg_catalog.pg_namespace n WHERE n.nspname = v_schema;
    IF v_ns IS NULL THEN
        RAISE EXCEPTION 'Target schema "%" does not exist.', v_schema;
    END IF;

    IF pg_catalog.has_schema_privilege('public', v_ns, 'CREATE')
       OR EXISTS (
           SELECT 1
           FROM pg_catalog.pg_namespace n
           CROSS JOIN LATERAL pg_catalog.aclexplode(
               COALESCE(n.nspacl, pg_catalog.acldefault('n'::pg_catalog."char", n.nspowner))
           ) AS a
           LEFT JOIN pg_catalog.pg_roles r ON r.oid = a.grantee
           WHERE n.oid = v_ns
             AND a.privilege_type = 'CREATE'
             AND (a.grantee = 0::pg_catalog.oid OR r.oid IS NULL
                  OR (NOT r.rolsuper AND NOT pg_catalog.pg_has_role(r.oid, n.nspowner, 'USAGE')))
       ) THEN
        RAISE EXCEPTION 'Untrusted schema namespace "%" (oid=%).', v_schema, v_ns;
    END IF;

    SELECT r.rolsuper, r.rolbypassrls INTO v_cur_super, v_cur_bypassrls
    FROM pg_catalog.pg_roles r
    WHERE r.rolname = current_user;
    IF NOT (v_cur_super OR v_cur_bypassrls) THEN
        RAISE EXCEPTION 'Maintenance role "%" lacks SUPERUSER/BYPASSRLS required for full visibility.', current_user;
    END IF;

    SELECT c.oid, c.relowner INTO v_sv_oid, v_sv_owner
    FROM pg_catalog.pg_class c
    WHERE c.relnamespace = v_ns AND c.relname = 'schema_version' AND c.relkind = 'r';
    IF v_sv_oid IS NULL THEN
        RAISE EXCEPTION 'Missing %.schema_version.', v_schema;
    END IF;
    IF NOT (v_cur_super OR pg_catalog.pg_has_role(current_user, v_sv_owner, 'USAGE')) THEN
        RAISE EXCEPTION 'Current role "%" does not own %.schema_version.', current_user, v_schema;
    END IF;

    SELECT count(*) INTO v_prepared_count
    FROM pg_catalog.pg_prepared_xacts
    WHERE database = v_expected_db;
    IF v_prepared_count <> 0 THEN
        RAISE EXCEPTION 'Found % unresolved prepared transaction(s) in database "%".', v_prepared_count, v_expected_db;
    END IF;

    -- Reject if a legacy int8 fresh-migration lock holder (tag 0x4B445835 / "KDX5" = 1262770229,
    -- objsubid = 1, classid = high 32 bits, objid = low 32 bits = namespace OID) is active on this DB.
    SELECT d.oid INTO STRICT v_db_oid
    FROM pg_catalog.pg_database d
    WHERE d.datname = pg_catalog.current_database();
    IF EXISTS (
        SELECT 1
        FROM pg_catalog.pg_locks l
        WHERE l.locktype = 'advisory'
          AND l.database = v_db_oid
          AND l.objsubid = 1
          AND l.classid = 1262770229::pg_catalog.oid
          AND l.objid = v_ns
    ) THEN
        RAISE EXCEPTION 'Retire legacy int8 migration lock holder (KDX5, ns_oid=%) before running contract.', v_ns;
    END IF;

    v_lock_k2 := v_ns::pg_catalog.int4;
    IF NOT pg_catalog.pg_try_advisory_lock(v_lock_k1, v_lock_k2) THEN
        RAISE EXCEPTION 'Could not acquire session advisory lock (%, %) for schema "%" (oid=%).',
            v_lock_k1, v_lock_k2, v_schema, v_ns;
    END IF;

    PERFORM pg_catalog.set_config('kodex_rolling.ns_oid', v_ns::text, false);
    PERFORM pg_catalog.set_config('kodex_rolling.lock_k1', v_lock_k1::text, false);
    PERFORM pg_catalog.set_config('kodex_rolling.lock_k2', v_lock_k2::text, false);
END
$preflight_and_session_lock$;

-- ----------------------------------------------------------------------------
-- 3. Short Segment C1: Verify zero old writers/unflipped rows/legacy payloads &
--    attach NOT VALID constraints (if any) in short AX transaction
-- ----------------------------------------------------------------------------
BEGIN;
SET LOCAL search_path = pg_catalog, pg_temp;
SET LOCAL lock_timeout = :'lock_timeout';
SET LOCAL statement_timeout = :'statement_timeout';
SET LOCAL row_security = on;

DO $contract_gate_and_not_valid$
DECLARE
    v_schema TEXT := pg_catalog.current_setting('kodex_rolling.target_schema');
    v_src_ver INTEGER := pg_catalog.current_setting('kodex_rolling.expected_source_version')::integer;
    v_tgt_ver INTEGER := pg_catalog.current_setting('kodex_rolling.target_version')::integer;
    v_total_rows BIGINT;
    v_singleton_rows BIGINT;
    v_actual_ver INTEGER;
BEGIN
    EXECUTE pg_catalog.format('LOCK TABLE %I.schema_version IN ACCESS EXCLUSIVE MODE', v_schema);
    EXECUTE pg_catalog.format(
        'SELECT count(*)::bigint, count(*) FILTER (WHERE singleton IS TRUE)::bigint, min(version) FILTER (WHERE singleton IS TRUE) FROM %I.schema_version',
        v_schema
    ) INTO STRICT v_total_rows, v_singleton_rows, v_actual_ver;
    IF v_total_rows <> 1 OR v_singleton_rows <> 1 OR v_actual_ver IS NULL THEN
        RAISE EXCEPTION 'Expected exactly 1 singleton=true row in %.schema_version (total=%, singleton=%).',
            v_schema, v_total_rows, v_singleton_rows;
    END IF;
    IF v_actual_ver NOT IN (v_src_ver, v_tgt_ver) THEN
        RAISE EXCEPTION 'Unexpected %.schema_version=% (expected source % or target %).',
            v_schema, v_actual_ver, v_src_ver, v_tgt_ver;
    END IF;

    -- Instantiate step-specific zero-residual gates before tightening or dropping:
    --   1. If v_actual_ver = v_tgt_ver (when v_tgt_ver > v_src_ver) OR target shape is already reached
    --      (when v_tgt_ver = v_src_ver): verify target terminal shape with ZERO writes and fail immediately on drift.
    --   2. Otherwise verify zero unflipped rows, zero NULLs for newly tightened NOT NULL columns,
    --      zero legacy payloads, and zero pending dependencies on objects to be dropped.
    --   3. Conditionally add NOT VALID CHECK/FK constraints (zero-write if exact constraint already exists;
    --      fail immediately if same-named constraint exists with a different definition).
    RAISE EXCEPTION 'Instantiate Contract Segment C1 zero-residual proofs and NOT VALID constraints before executing.';
END
$contract_gate_and_not_valid$;

COMMIT;

-- ----------------------------------------------------------------------------
-- 4. Independent VALIDATE CONSTRAINT Transactions (one per constraint, bounded timeout)
--    Precede AND follow every VALIDATE with a short transaction locking schema_version AX,
--    verifying exact singleton row and exact constraint binding/definition (zero-write re-entry
--    if already validated; fail immediately on mismatched definition).
-- ----------------------------------------------------------------------------
-- Example (instantiate per constraint or remove section if no constraint needs validation):
--
-- -- Step 4a: Pre-VALIDATE short AX lock + singleton & exact constraint definition check
-- BEGIN;
-- SET LOCAL search_path = pg_catalog, pg_temp;
-- SET LOCAL lock_timeout = :'lock_timeout';
-- SET LOCAL statement_timeout = :'statement_timeout';
-- DO $pre_contract_validate$
-- DECLARE
--     v_schema TEXT := pg_catalog.current_setting('kodex_rolling.target_schema');
--     v_ns OID := pg_catalog.current_setting('kodex_rolling.ns_oid')::oid;
--     v_src_ver INTEGER := pg_catalog.current_setting('kodex_rolling.expected_source_version')::integer;
--     v_tgt_ver INTEGER := pg_catalog.current_setting('kodex_rolling.target_version')::integer;
--     v_total_rows BIGINT;
--     v_singleton_rows BIGINT;
--     v_actual_ver INTEGER;
--     v_validated BOOLEAN;
-- BEGIN
--     EXECUTE pg_catalog.format('LOCK TABLE %I.schema_version IN ACCESS EXCLUSIVE MODE', v_schema);
--     EXECUTE pg_catalog.format(
--         'SELECT count(*)::bigint, count(*) FILTER (WHERE singleton IS TRUE)::bigint, min(version) FILTER (WHERE singleton IS TRUE) FROM %I.schema_version',
--         v_schema
--     ) INTO STRICT v_total_rows, v_singleton_rows, v_actual_ver;
--     IF v_total_rows <> 1 OR v_singleton_rows <> 1 OR v_actual_ver NOT IN (v_src_ver, v_tgt_ver) THEN
--         RAISE EXCEPTION 'Pre-VALIDATE gate failed: invalid %.schema_version (total=%, singleton=%, ver=%).',
--             v_schema, v_total_rows, v_singleton_rows, v_actual_ver;
--     END IF;
--     SELECT k.convalidated INTO v_validated
--     FROM pg_catalog.pg_constraint k
--     JOIN pg_catalog.pg_class c ON c.oid = k.conrelid
--     WHERE c.relnamespace = v_ns AND c.relname = '<table_name>'
--       AND k.conname = '<constraint_name>' AND k.contype = 'c' /* 'c' or 'f' */
--       AND pg_catalog.pg_get_constraintdef(k.oid, false) = CASE
--           WHEN k.convalidated THEN '<expected_validated_constraintdef>'
--           ELSE '<expected_not_valid_constraintdef>' /* exact PG17 deparse with trailing NOT VALID */
--       END;
--     IF NOT FOUND THEN
--         RAISE EXCEPTION 'Pre-VALIDATE gate failed: constraint %.<table_name>.<constraint_name> missing or definition mismatch.', v_schema;
--     END IF;
--     IF v_actual_ver = v_tgt_ver AND v_tgt_ver > v_src_ver AND NOT v_validated THEN
--         RAISE EXCEPTION 'Pre-VALIDATE gate failed: schema_version already at target % while <constraint_name> is NOT VALID.', v_tgt_ver;
--     END IF;
--     PERFORM pg_catalog.set_config('kodex_rolling.need_validate', CASE WHEN v_validated THEN 'no' ELSE 'yes' END, false);
-- END
-- $pre_contract_validate$;
-- COMMIT;
--
-- -- Step 4b: Independent VALIDATE CONSTRAINT transaction (bounded by validate_statement_timeout)
-- SELECT (pg_catalog.current_setting('kodex_rolling.need_validate') = 'yes') AS need_validate \gset
-- \if :need_validate
--     BEGIN;
--     SET LOCAL search_path = pg_catalog, pg_temp;
--     SET LOCAL lock_timeout = :'lock_timeout';
--     SET LOCAL statement_timeout = :'validate_statement_timeout';
--     ALTER TABLE :"target_schema".<table_name> VALIDATE CONSTRAINT <constraint_name>;
--     COMMIT;
-- \endif
--
-- -- Step 4c: Post-VALIDATE short AX lock + singleton & validated definition proof
-- BEGIN;
-- SET LOCAL search_path = pg_catalog, pg_temp;
-- SET LOCAL lock_timeout = :'lock_timeout';
-- SET LOCAL statement_timeout = :'statement_timeout';
-- DO $post_contract_validate$
-- DECLARE
--     v_schema TEXT := pg_catalog.current_setting('kodex_rolling.target_schema');
--     v_ns OID := pg_catalog.current_setting('kodex_rolling.ns_oid')::oid;
--     v_src_ver INTEGER := pg_catalog.current_setting('kodex_rolling.expected_source_version')::integer;
--     v_tgt_ver INTEGER := pg_catalog.current_setting('kodex_rolling.target_version')::integer;
--     v_total_rows BIGINT;
--     v_singleton_rows BIGINT;
--     v_actual_ver INTEGER;
-- BEGIN
--     EXECUTE pg_catalog.format('LOCK TABLE %I.schema_version IN ACCESS EXCLUSIVE MODE', v_schema);
--     EXECUTE pg_catalog.format(
--         'SELECT count(*)::bigint, count(*) FILTER (WHERE singleton IS TRUE)::bigint, min(version) FILTER (WHERE singleton IS TRUE) FROM %I.schema_version',
--         v_schema
--     ) INTO STRICT v_total_rows, v_singleton_rows, v_actual_ver;
--     IF v_total_rows <> 1 OR v_singleton_rows <> 1 OR v_actual_ver NOT IN (v_src_ver, v_tgt_ver) THEN
--         RAISE EXCEPTION 'Post-VALIDATE verify failed: invalid %.schema_version (total=%, singleton=%, ver=%).',
--             v_schema, v_total_rows, v_singleton_rows, v_actual_ver;
--     END IF;
--     IF NOT EXISTS (
--         SELECT 1
--         FROM pg_catalog.pg_constraint k
--         JOIN pg_catalog.pg_class c ON c.oid = k.conrelid
--         WHERE c.relnamespace = v_ns AND c.relname = '<table_name>'
--           AND k.conname = '<constraint_name>' AND k.contype = 'c' /* 'c' or 'f' */ AND k.convalidated
--           AND pg_catalog.pg_get_constraintdef(k.oid, false) = '<expected_validated_constraintdef>'
--     ) THEN
--         RAISE EXCEPTION 'Post-VALIDATE verify failed: constraint %.<table_name>.<constraint_name> not validated or definition drifted.', v_schema;
--     END IF;
-- END
-- $post_contract_validate$;
-- COMMIT;

-- ----------------------------------------------------------------------------
-- 5. Short Segment C2: Safe Drops (fences, legacy columns/tables/indexes incl. INVALID),
--    Schema Version CAS (zero writes on same-version or target re-entry), & Post-CAS Terminal Proof
-- ----------------------------------------------------------------------------
BEGIN;
SET LOCAL search_path = pg_catalog, pg_temp;
SET LOCAL lock_timeout = :'lock_timeout';
SET LOCAL statement_timeout = :'statement_timeout';
SET LOCAL row_security = on;

DO $contract_drop_and_cas$
DECLARE
    v_schema TEXT := pg_catalog.current_setting('kodex_rolling.target_schema');
    v_ns OID := pg_catalog.current_setting('kodex_rolling.ns_oid')::oid;
    v_src_ver INTEGER := pg_catalog.current_setting('kodex_rolling.expected_source_version')::integer;
    v_tgt_ver INTEGER := pg_catalog.current_setting('kodex_rolling.target_version')::integer;
    v_total_rows BIGINT;
    v_singleton_rows BIGINT;
    v_actual_ver INTEGER;
    v_updated BIGINT;
    v_invalid_idx TEXT;
    v_expand_obj TEXT;
BEGIN
    -- Step C2.1: Lock schema_version AX first, verify exact full-table singleton, then acquire
    --            affected tables AX NOWAIT in strict dependency order (abort immediately on 55P03).
    EXECUTE pg_catalog.format('LOCK TABLE %I.schema_version IN ACCESS EXCLUSIVE MODE', v_schema);
    EXECUTE pg_catalog.format(
        'SELECT count(*)::bigint, count(*) FILTER (WHERE singleton IS TRUE)::bigint, min(version) FILTER (WHERE singleton IS TRUE) FROM %I.schema_version',
        v_schema
    ) INTO STRICT v_total_rows, v_singleton_rows, v_actual_ver;
    IF v_total_rows <> 1 OR v_singleton_rows <> 1 OR v_actual_ver IS NULL THEN
        RAISE EXCEPTION 'Expected exactly 1 singleton=true row in %.schema_version (total=%, singleton=%).',
            v_schema, v_total_rows, v_singleton_rows;
    END IF;
    IF v_actual_ver NOT IN (v_src_ver, v_tgt_ver) THEN
        RAISE EXCEPTION 'Unexpected %.schema_version=% (expected source % or target %).',
            v_schema, v_actual_ver, v_src_ver, v_tgt_ver;
    END IF;
    -- EXECUTE pg_catalog.format('LOCK TABLE %I.<table_a>, %I.<table_b> IN ACCESS EXCLUSIVE MODE NOWAIT', v_schema, v_schema);

    -- Step C2.2: Target-state re-entry vs conditional transition:
    --   - If v_tgt_ver > v_src_ver AND v_actual_ver = v_tgt_ver (already at target version):
    --     MUST perform ZERO writes — proceed straight to Step C2.4 terminal verification and fail on any drift!
    --   - Otherwise conditionally tighten final NOT NULL / drop kodex_expand_* triggers & functions /
    --     drop retired indexes (including INVALID indexes via plain DROP INDEX RESTRICT — NEVER CONCURRENTLY!) /
    --     drop retired columns & transitional private tables (all RESTRICT).
    --     For same-version cleanup (v_tgt_ver = v_src_ver), if all drops/tightenings are already absent/complete,
    --     perform ZERO writes!
    RAISE EXCEPTION 'Instantiate Contract Segment C2 NOWAIT locks, DROP RESTRICT removals, and terminal shape checks before executing.';

    -- Step C2.3: Conditional version CAS (zero writes when v_tgt_ver = v_src_ver or already at v_tgt_ver).
    IF v_tgt_ver > v_src_ver AND v_actual_ver = v_src_ver THEN
        EXECUTE pg_catalog.format(
            'UPDATE %I.schema_version SET version = $1 WHERE singleton IS TRUE AND version = $2',
            v_schema
        ) USING v_tgt_ver, v_src_ver;
        GET DIAGNOSTICS v_updated = ROW_COUNT;
        IF v_updated <> 1 THEN
            RAISE EXCEPTION 'Version CAS % -> % failed on %.schema_version (updated=%).',
                v_src_ver, v_tgt_ver, v_schema, v_updated;
        END IF;
    END IF;

    -- Step C2.4: Post-CAS terminal verification (runs on both fresh transition and zero-write target re-entry).
    EXECUTE pg_catalog.format(
        'SELECT count(*)::bigint, count(*) FILTER (WHERE singleton IS TRUE)::bigint, min(version) FILTER (WHERE singleton IS TRUE) FROM %I.schema_version',
        v_schema
    ) INTO STRICT v_total_rows, v_singleton_rows, v_actual_ver;
    IF v_total_rows <> 1 OR v_singleton_rows <> 1 OR v_actual_ver IS DISTINCT FROM v_tgt_ver THEN
        RAISE EXCEPTION 'Post-CAS verify failed: expected exactly 1 singleton=true row at version % in %.schema_version (total=%, singleton=%, actual=%).',
            v_tgt_ver, v_schema, v_total_rows, v_singleton_rows, v_actual_ver;
    END IF;

    SELECT i.relname INTO v_invalid_idx
    FROM pg_catalog.pg_index x
    JOIN pg_catalog.pg_class i ON i.oid = x.indexrelid
    WHERE i.relnamespace = v_ns AND NOT (x.indisvalid AND x.indisready AND x.indislive)
    ORDER BY i.relname LIMIT 1;
    IF v_invalid_idx IS NOT NULL THEN
        RAISE EXCEPTION 'Post-CAS verify failed: invalid/unready index %.% remains.', v_schema, v_invalid_idx;
    END IF;

    SELECT coalesce(
        (SELECT 'fn:' || p.proname FROM pg_catalog.pg_proc p
         WHERE p.pronamespace = v_ns AND pg_catalog.starts_with(p.proname, 'kodex_expand_')
         ORDER BY p.proname LIMIT 1),
        (SELECT 'trg:' || c.relname || '.' || t.tgname FROM pg_catalog.pg_trigger t
         JOIN pg_catalog.pg_class c ON c.oid = t.tgrelid
         WHERE c.relnamespace = v_ns AND NOT t.tgisinternal AND pg_catalog.starts_with(t.tgname, 'kodex_expand_')
         ORDER BY c.relname, t.tgname LIMIT 1)
    ) INTO v_expand_obj;
    IF v_expand_obj IS NOT NULL THEN
        RAISE EXCEPTION 'Post-CAS verify failed: residual expand object % remains in %.', v_expand_obj, v_schema;
    END IF;
    -- Also assert step-specific terminal shape (zero retired columns/tables/indexes, all tightened
    -- NOT NULL & validated constraints present) here before COMMIT.
END
$contract_drop_and_cas$;

COMMIT;

-- ----------------------------------------------------------------------------
-- 6. Release session advisory lock & emit sanitized summary
--    Operator MUST next run Exact `kodex-cloud-backend migrate --verify-only` on a separate connection
--    under the same release ticket.
-- ----------------------------------------------------------------------------
SELECT pg_catalog.current_database() AS database_name,
       pg_catalog.current_setting('kodex_rolling.target_schema') AS target_schema,
       pg_catalog.current_setting('kodex_rolling.target_version') AS target_version,
       'contract_completed_run_exact_verify_only_next' AS phase_outcome,
       pg_catalog.pg_advisory_unlock(
           pg_catalog.current_setting('kodex_rolling.lock_k1')::integer,
           pg_catalog.current_setting('kodex_rolling.lock_k2')::integer
       ) AS session_lock_released;
