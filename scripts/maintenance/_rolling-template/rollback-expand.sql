-- ============================================================================
-- Kodex Rolling Migration Template (PostgreSQL 17): ROLLBACK-EXPAND PHASE
-- ============================================================================
-- DO NOT RUN THIS TEMPLATE DIRECTLY.
-- Copy scripts/maintenance/_rolling-template/ to scripts/maintenance/<step>/,
-- instantiate every <PLACEHOLDER> in strict REVERSE order of expand.sql, review,
-- and remove the default template guard below before execution.
--
-- Strict Eligibility Gate (RMF38 R4 §3):
--   Execute ONLY under separate explicit approval when ALL of the following hold:
--     1. Zero new-version writers have ever been started.
--     2. Zero new-version writes and zero generation flips have occurred.
--     3. Removal is proven 100% lossless (empty new private tables, untouched new columns).
--   Once any new write or generation flip has occurred (or outcome is unknown),
--   rollback-expand is FORBIDDEN — fix forward only.
--
-- Safe Drop Discipline (RMF38 R4 §3):
--   - EVERY drop (including cleanup of INVALID indexes left by a failed CIC) runs inside
--     a short transaction:
--       1. LOCK TABLE <schema>.schema_version IN ACCESS EXCLUSIVE MODE
--       2. LOCK TABLE <affected_tables> IN ACCESS EXCLUSIVE MODE NOWAIT (dependency order)
--       3. Plain DROP ... RESTRICT (NEVER DROP INDEX CONCURRENTLY!)
--   - Stop immediately on lock contention (55P03) or timeout budget overrun.
--   - After releasing the session advisory lock, run Exact `kodex-cloud-backend migrate --verify-only`
--     on a separate connection under the same release ticket.
--
-- Required invocation (single executor, AUTOCOMMIT ON, NEVER pass -1):
--   psql "$OWNER_DSN" -X -v ON_ERROR_STOP=1 \
--     -v expected_db='<db_name>' \
--     -v target_schema='<schema_name>' \
--     -v expected_source_version='33' \
--     -v lock_timeout='10s' \
--     -v statement_timeout='60s' \
--     -f scripts/maintenance/<step>/rollback-expand.sql
-- ============================================================================

\set ON_ERROR_STOP on
\set AUTOCOMMIT on

-- DEFAULT FAIL-CLOSED GUARD: remove ONLY in an instantiated scripts/maintenance/<step>/rollback-expand.sql.
DO $template_guard$
BEGIN
    RAISE EXCEPTION
        'Uninstantiated rolling migration template (rollback-expand.sql). Copy scripts/maintenance/_rolling-template/ '
        'to scripts/maintenance/<step>/, instantiate every placeholder in reverse expand order, review, and remove this guard.';
END
$template_guard$;

-- ----------------------------------------------------------------------------
-- 0. Enforce AUTOCOMMIT (forbid psql -1 / --single-transaction / outer BEGIN)
-- ----------------------------------------------------------------------------
DO $forbid_single_tx_probe$
BEGIN
    IF pg_catalog.txid_current_if_assigned() IS NOT NULL THEN
        RAISE EXCEPTION 'Rolling rollback-expand.sql requires AUTOCOMMIT and MUST NOT run with psql -1 or an active transaction.';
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
\if :{?lock_timeout}
\else
    \set lock_timeout '10s'
\endif
\if :{?statement_timeout}
\else
    \set statement_timeout '60s'
\endif

SELECT pg_catalog.set_config('kodex_rolling.expected_db', :'expected_db', false) AS cfg_db,
       pg_catalog.set_config('kodex_rolling.target_schema', :'target_schema', false) AS cfg_schema,
       pg_catalog.set_config('kodex_rolling.expected_source_version', :'expected_source_version', false) AS cfg_ver,
       pg_catalog.set_config('kodex_rolling.lock_timeout', :'lock_timeout', false) AS cfg_lt,
       pg_catalog.set_config('kodex_rolling.statement_timeout', :'statement_timeout', false) AS cfg_st \gset

-- ----------------------------------------------------------------------------
-- 2. Preflight: primary, DB identity, trusted schema, full visibility,
--    zero prepared xacts, legacy lock absence, and session advisory lock
-- ----------------------------------------------------------------------------
DO $preflight_and_session_lock$
DECLARE
    v_expected_db TEXT := nullif(pg_catalog.current_setting('kodex_rolling.expected_db', true), '');
    v_schema TEXT := nullif(pg_catalog.current_setting('kodex_rolling.target_schema', true), '');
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
        RAISE EXCEPTION 'Retire legacy int8 migration lock holder (KDX5, ns_oid=%) before running rollback-expand.', v_ns;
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
-- 3. Short Drop Segment (strict reverse order of expand.sql; target re-entry = zero writes)
--    1) LOCK TABLE <schema>.schema_version IN ACCESS EXCLUSIVE MODE
--    2) Verify exact source version + zero new writers/writes/generation flips (lossless proof)
--    3) LOCK TABLE <affected_tables> IN ACCESS EXCLUSIVE MODE NOWAIT (dependency order)
--    4) Plain DROP ... RESTRICT:
--         a. kodex_expand_* triggers -> kodex_expand_* functions (RESTRICT)
--         b. Extra indexes including ANY INVALID index (plain DROP INDEX RESTRICT — NEVER CONCURRENTLY!)
--         c. Extra columns (ALTER TABLE ... DROP COLUMN ... RESTRICT) & empty private tables (DROP TABLE ... RESTRICT)
-- ----------------------------------------------------------------------------
BEGIN;
SET LOCAL search_path = pg_catalog, pg_temp;
SET LOCAL lock_timeout = :'lock_timeout';
SET LOCAL statement_timeout = :'statement_timeout';
SET LOCAL row_security = on;

DO $rollback_expand_drop$
DECLARE
    v_schema TEXT := pg_catalog.current_setting('kodex_rolling.target_schema');
    v_expected_ver INTEGER := pg_catalog.current_setting('kodex_rolling.expected_source_version')::integer;
    v_row_count BIGINT;
BEGIN
    -- Step R1: Serialize with startup gates and concurrent drops by locking schema_version AX first.
    EXECUTE pg_catalog.format('LOCK TABLE %I.schema_version IN ACCESS EXCLUSIVE MODE', v_schema);

    -- Step R2: Confirm schema_version is untouched at expected_source_version (singleton=true, count=1).
    EXECUTE pg_catalog.format(
        'SELECT count(*) FROM %I.schema_version WHERE singleton IS TRUE AND version = $1',
        v_schema
    ) INTO v_row_count USING v_expected_ver;
    IF v_row_count <> 1 THEN
        RAISE EXCEPTION 'Cannot rollback-expand: expected version % in %.schema_version.', v_expected_ver, v_schema;
    END IF;
    EXECUTE pg_catalog.format('SELECT count(*) FROM %I.schema_version', v_schema) INTO v_row_count;
    IF v_row_count <> 1 THEN
        RAISE EXCEPTION 'Expected total row count 1 in %.schema_version (found %).', v_schema, v_row_count;
    END IF;

    -- Step R3: Acquire AX NOWAIT on all affected tables in dependency order (abort immediately on 55P03 contention):
    --   EXECUTE pg_catalog.format('LOCK TABLE %I.<table_a>, %I.<table_b> IN ACCESS EXCLUSIVE MODE NOWAIT', v_schema, v_schema);
    --
    -- Step R4: Prove zero new writes / zero generation flips / zero rows in new private tables / untouched new columns
    --          under full visibility (abort if any non-default data or flip exists!).
    --
    -- Step R5: Execute conditional plain DROP ... RESTRICT strictly in reverse order of expand.sql:
    --   - DROP TRIGGER IF EXISTS kodex_expand_<name> ON <schema>.<table> RESTRICT;
    --   - DROP FUNCTION IF EXISTS <schema>.kodex_expand_<name>() RESTRICT;
    --   - DROP INDEX IF EXISTS <schema>.<idx_name> RESTRICT;   -- covers INVALID indexes too; NEVER CONCURRENTLY!
    --   - ALTER TABLE <schema>.<table> DROP COLUMN IF EXISTS <col_name> RESTRICT;
    --   - DROP TABLE IF EXISTS <schema>.<new_private_table> RESTRICT;
    --
    -- Step R6: Verify zero residual expand objects before COMMIT. Target re-entry MUST perform zero writes.
    RAISE EXCEPTION 'Instantiate rollback-expand lossless proof and reverse DROP RESTRICT steps before executing.';
END
$rollback_expand_drop$;

COMMIT;

-- ----------------------------------------------------------------------------
-- 4. Release session advisory lock & emit sanitized summary
--    Operator MUST next run Exact `kodex-cloud-backend migrate --verify-only` on a separate connection.
-- ----------------------------------------------------------------------------
SELECT pg_catalog.current_database() AS database_name,
       pg_catalog.current_setting('kodex_rolling.target_schema') AS target_schema,
       'rollback_expand_completed_run_exact_verify_only_next' AS phase_outcome,
       pg_catalog.pg_advisory_unlock(
           pg_catalog.current_setting('kodex_rolling.lock_k1')::integer,
           pg_catalog.current_setting('kodex_rolling.lock_k2')::integer
       ) AS session_lock_released;
