-- ============================================================================
-- Kodex Rolling Migration Template (PostgreSQL 17): EXPAND PHASE
-- ============================================================================
-- DO NOT RUN THIS TEMPLATE DIRECTLY.
-- Copy scripts/maintenance/_rolling-template/ to scripts/maintenance/<step>/,
-- instantiate every <PLACEHOLDER>, complete design/security review, and remove
-- the default template guard below before execution.
--
-- Required invocation (single executor, AUTOCOMMIT ON, NEVER pass -1):
--   psql "$OWNER_DSN" -X -v ON_ERROR_STOP=1 \
--     -v expected_db='<db_name>' \
--     -v target_schema='<schema_name>' \
--     -v app_role='<app_role>' \
--     -v read_only_role='<ro_role_or_empty>' \
--     -v expected_source_version='33' \
--     -v lock_timeout='10s' \
--     -v statement_timeout='60s' \
--     -v cic_statement_timeout='300s' \
--     -v validate_statement_timeout='120s' \
--     -f scripts/maintenance/<step>/expand.sql
--
-- Scope (RMF38 R4 §1 & §3):
--   - Precondition: prior Exact verification (`kodex-cloud-backend migrate --verify-only`)
--     passed under the same release ticket, and write intent was recorded before first write.
--   - Adds ONLY §1 runtime-subset-safe increments while old-version Pods stay online:
--       Rule 1: built-in non-domain scalar columns (nullable no-default, or direct bool/int2/4/8 constant default)
--       Rule 2: non-unique non-constraint btree indexes (fixed-length built-in simple keys, default opclass,
--               allowed partial predicate), created strictly via CREATE INDEX CONCURRENTLY outside transactions
--       Rule 3: trusted-owner isolated permanent private tables (REVOKE ALL FROM PUBLIC, writer <= CRUD,
--               zero reader grants, zero WITH GRANT OPTION, zero extra sequences/policies/rules/cross-table FKs)
--       Rule 4: kodex_expand_* BEFORE ROW DML triggers (enabled 'O', no args/columns/WHEN/transition/defer)
--               bound 1-to-1 to independent same-owner 0-arg plpgsql INVOKER functions pinning
--               search_path = pg_catalog, pg_temp, fully qualified objects, zero non-owner EXECUTE
--   - Never creates a migration-stage table; progress is proven strictly from live catalog shape.
--   - Never drops indexes with DROP INDEX CONCURRENTLY; failed CIC cleanup uses short AX + NOWAIT + DROP RESTRICT.
-- ============================================================================

\set ON_ERROR_STOP on
\set AUTOCOMMIT on

-- DEFAULT FAIL-CLOSED GUARD: remove ONLY in an instantiated scripts/maintenance/<step>/expand.sql.
DO $template_guard$
BEGIN
    RAISE EXCEPTION
        'Uninstantiated rolling migration template (expand.sql). Copy scripts/maintenance/_rolling-template/ '
        'to scripts/maintenance/<step>/, instantiate every placeholder, review, and remove this guard.';
END
$template_guard$;

-- ----------------------------------------------------------------------------
-- 0. Enforce AUTOCOMMIT (forbid psql -1 / --single-transaction / outer BEGIN)
-- ----------------------------------------------------------------------------
DO $forbid_single_tx_probe$
BEGIN
    IF pg_catalog.txid_current_if_assigned() IS NOT NULL THEN
        RAISE EXCEPTION 'Rolling expand.sql requires AUTOCOMMIT and MUST NOT run with psql -1 or an active transaction.';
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
-- 1. Validate required psql variables (no silent schema/database guessing)
-- ----------------------------------------------------------------------------
\if :{?expected_db}
\else
    DO $$ BEGIN RAISE EXCEPTION 'Missing required -v expected_db=...'; END $$;
\endif
\if :{?target_schema}
\else
    DO $$ BEGIN RAISE EXCEPTION 'Missing required -v target_schema=...'; END $$;
\endif
\if :{?app_role}
\else
    DO $$ BEGIN RAISE EXCEPTION 'Missing required -v app_role=...'; END $$;
\endif
\if :{?read_only_role}
\else
    \set read_only_role ''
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
\if :{?cic_statement_timeout}
\else
    \set cic_statement_timeout '300s'
\endif
\if :{?validate_statement_timeout}
\else
    \set validate_statement_timeout '120s'
\endif

SELECT pg_catalog.set_config('kodex_rolling.expected_db', :'expected_db', false) AS cfg_db,
       pg_catalog.set_config('kodex_rolling.target_schema', :'target_schema', false) AS cfg_schema,
       pg_catalog.set_config('kodex_rolling.app_role', :'app_role', false) AS cfg_app,
       pg_catalog.set_config('kodex_rolling.read_only_role', :'read_only_role', false) AS cfg_ro,
       pg_catalog.set_config('kodex_rolling.expected_source_version', :'expected_source_version', false) AS cfg_ver,
       pg_catalog.set_config('kodex_rolling.lock_timeout', :'lock_timeout', false) AS cfg_lt,
       pg_catalog.set_config('kodex_rolling.statement_timeout', :'statement_timeout', false) AS cfg_st,
       pg_catalog.set_config('kodex_rolling.cic_statement_timeout', :'cic_statement_timeout', false) AS cfg_cic,
       pg_catalog.set_config('kodex_rolling.validate_statement_timeout', :'validate_statement_timeout', false) AS cfg_val \gset

-- ----------------------------------------------------------------------------
-- 2. Preflight: primary, database identity, trusted schema, role & full visibility,
--    legacy lock absence, zero prepared transactions, and session advisory lock
-- ----------------------------------------------------------------------------
DO $preflight_and_session_lock$
DECLARE
    v_expected_db TEXT := nullif(pg_catalog.current_setting('kodex_rolling.expected_db', true), '');
    v_schema TEXT := nullif(pg_catalog.current_setting('kodex_rolling.target_schema', true), '');
    v_app TEXT := nullif(pg_catalog.current_setting('kodex_rolling.app_role', true), '');
    v_ro TEXT := nullif(pg_catalog.current_setting('kodex_rolling.read_only_role', true), '');
    v_expected_ver INTEGER := pg_catalog.current_setting('kodex_rolling.expected_source_version', true)::integer;
    v_ns OID;
    v_ns_owner OID;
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

    SELECT n.oid, n.nspowner INTO v_ns, v_ns_owner
    FROM pg_catalog.pg_namespace n
    WHERE n.nspname = v_schema;
    IF v_ns IS NULL THEN
        RAISE EXCEPTION 'Target schema "%" does not exist.', v_schema;
    END IF;

    -- Trusted schema namespace check (mirrors TrustedSchemaNamespace.kt).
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

    -- Verify executor role ownership and full visibility across FORCE RLS tables.
    SELECT r.rolsuper, r.rolbypassrls INTO v_cur_super, v_cur_bypassrls
    FROM pg_catalog.pg_roles r
    WHERE r.rolname = current_user;
    IF NOT (v_cur_super OR v_cur_bypassrls) THEN
        RAISE EXCEPTION 'Maintenance role "%" lacks SUPERUSER/BYPASSRLS required for full visibility across FORCE RLS tables.', current_user;
    END IF;

    IF v_app IS NULL OR pg_catalog.to_regrole(v_app) IS NULL THEN
        RAISE EXCEPTION 'Configured app_role "%" does not exist.', v_app;
    END IF;
    IF v_app = 'kodex_sql_ro' THEN
        RAISE EXCEPTION 'app_role must not be kodex_sql_ro.';
    END IF;
    IF v_ro IS NOT NULL THEN
        IF pg_catalog.to_regrole(v_ro) IS NULL THEN
            RAISE EXCEPTION 'Configured read_only_role "%" does not exist.', v_ro;
        END IF;
        IF v_ro = v_app THEN
            RAISE EXCEPTION 'app_role and read_only_role must be distinct.';
        END IF;
    END IF;

    SELECT c.oid, c.relowner INTO v_sv_oid, v_sv_owner
    FROM pg_catalog.pg_class c
    WHERE c.relnamespace = v_ns AND c.relname = 'schema_version' AND c.relkind = 'r';
    IF v_sv_oid IS NULL THEN
        RAISE EXCEPTION 'Missing %.schema_version; run Exact verification first.', v_schema;
    END IF;
    IF NOT (v_cur_super OR pg_catalog.pg_has_role(current_user, v_sv_owner, 'USAGE')) THEN
        RAISE EXCEPTION 'Current role "%" does not own %.schema_version.', current_user, v_schema;
    END IF;

    SELECT count(*) INTO v_prepared_count
    FROM pg_catalog.pg_prepared_xacts
    WHERE database = v_expected_db;
    IF v_prepared_count <> 0 THEN
        RAISE EXCEPTION 'Found % unresolved prepared transaction(s) in database "%"; reconcile before expand.', v_prepared_count, v_expected_db;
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
        RAISE EXCEPTION 'Retire legacy int8 migration lock holder (KDX5, ns_oid=%) before running rolling expand.', v_ns;
    END IF;

    -- Acquire DBXYZ session-level exclusive two-int4 advisory lock across all segments.
    v_lock_k2 := v_ns::pg_catalog.int4;
    IF NOT pg_catalog.pg_try_advisory_lock(v_lock_k1, v_lock_k2) THEN
        RAISE EXCEPTION 'Could not acquire session advisory lock (%, %) for schema "%" (oid=%); another maintenance or migrate process is active.',
            v_lock_k1, v_lock_k2, v_schema, v_ns;
    END IF;

    PERFORM pg_catalog.set_config('kodex_rolling.ns_oid', v_ns::text, false);
    PERFORM pg_catalog.set_config('kodex_rolling.lock_k1', v_lock_k1::text, false);
    PERFORM pg_catalog.set_config('kodex_rolling.lock_k2', v_lock_k2::text, false);
END
$preflight_and_session_lock$;

SELECT pg_catalog.current_database() AS database_name,
       pg_catalog.current_setting('kodex_rolling.target_schema') AS target_schema,
       pg_catalog.current_setting('kodex_rolling.ns_oid') AS namespace_oid,
       pg_catalog.current_setting('kodex_rolling.lock_k1') AS advisory_key_1,
       pg_catalog.current_setting('kodex_rolling.lock_k2') AS advisory_key_2,
       pg_catalog.pg_backend_pid() AS executor_pid;

-- ----------------------------------------------------------------------------
-- 3. Short Segment A: Safe additive schema objects (Rules #1, #3, #4)
--    Lock order: schema_version AX -> target tables in dependency order -> PK ASC.
--    All new objects revoke PUBLIC in the SAME transaction.
--    Re-entry at target expand shape MUST perform zero writes.
-- ----------------------------------------------------------------------------
BEGIN;
SET LOCAL search_path = pg_catalog, pg_temp;
SET LOCAL lock_timeout = :'lock_timeout';
SET LOCAL statement_timeout = :'statement_timeout';
SET LOCAL row_security = on;

DO $expand_segment_a$
DECLARE
    v_schema TEXT := pg_catalog.current_setting('kodex_rolling.target_schema');
    v_expected_ver INTEGER := pg_catalog.current_setting('kodex_rolling.expected_source_version')::integer;
    v_app TEXT := pg_catalog.current_setting('kodex_rolling.app_role');
    v_ro TEXT := nullif(pg_catalog.current_setting('kodex_rolling.read_only_role', true), '');
    v_row_count BIGINT;
BEGIN
    -- Step A1: Always lock schema_version IN ACCESS EXCLUSIVE MODE first to serialize with startups & drops.
    EXECUTE pg_catalog.format('LOCK TABLE %I.schema_version IN ACCESS EXCLUSIVE MODE', v_schema);

    -- Step A2: Re-verify exact singleton version after lock (never a version range).
    EXECUTE pg_catalog.format(
        'SELECT count(*) FROM %I.schema_version WHERE singleton IS TRUE AND version = $1',
        v_schema
    ) INTO v_row_count USING v_expected_ver;
    IF v_row_count <> 1 THEN
        RAISE EXCEPTION 'Expected exactly 1 singleton=true row at version % in %.schema_version (found %).',
            v_expected_ver, v_schema, v_row_count;
    END IF;
    EXECUTE pg_catalog.format('SELECT count(*) FROM %I.schema_version', v_schema) INTO v_row_count;
    IF v_row_count <> 1 THEN
        RAISE EXCEPTION 'Expected total row count 1 in %.schema_version (found %).', v_schema, v_row_count;
    END IF;

    -- Step A3: Lock affected business tables in strict canonical dependency order BEFORE DDL:
    --   e.g. EXECUTE pg_catalog.format('LOCK TABLE %I.<parent_table>, %I.<child_table> IN ACCESS EXCLUSIVE MODE', v_schema, v_schema);
    --
    -- Step A4: Conditionally apply ONLY §1 runtime-subset-safe increments (idempotent zero-write on re-entry):
    --   - Rule #1 (business table column): nullable without default, OR direct bool/int2/int4/int8 constant default.
    --     FORBIDDEN here: NOT NULL without default, GENERATED columns, CHECK/FK (even NOT VALID), UNIQUE, EXCLUSION.
    --   - Rule #3 (isolated permanent private table): trusted owner, internal PK/UNIQUE/CHECK only,
    --     NO inheritance, NO RLS/policies, NO rules, NO extra sequences, NO cross-table FKs,
    --     same-tx REVOKE ALL FROM PUBLIC (+ default kodex_sql_ro and v_ro), GRANT at most CRUD to v_app (no GRANT OPTION).
    --   - Rule #4 (optional fence trigger): kodex_expand_<name> BEFORE ROW DML enabled 'O' with no args/columns/WHEN/
    --     transition/defer, bound 1-to-1 to independent same-owner 0-arg plpgsql SECURITY INVOKER function
    --     pinning SET search_path = pg_catalog, pg_temp, fully schema-qualified objects, REVOKE ALL FROM PUBLIC,
    --     zero non-owner EXECUTE; raise SQLSTATE 'KD426' ONLY for known old kodex.app_version hitting handed-over domain,
    --     raise SQLSTATE '42501' for missing/unknown/misconfigured GUC.
    --
    -- Step A5: Verify post-segment catalog shape, exact trigger/function prosrc SHA-256, transitive call closure,
    --          unchanged baseline functions (including unpinned bodies), affected row counts, and raw+effective ACLs
    --          BEFORE COMMIT.
    RAISE EXCEPTION 'Instantiate Segment A DDL, shape verification, and ACL checks before executing.';
END
$expand_segment_a$;

COMMIT;

-- ----------------------------------------------------------------------------
-- 4. Concurrent Index Creation Segments (Rule #2 ONLY — strictly OUTSIDE transactions)
--    - ONE index per statement; NEVER wrap in BEGIN ... COMMIT.
--    - Precede AND follow every CIC with a short transaction locking schema_version AX,
--      verifying exact singleton source version, exact target table binding, and exact
--      index definition (NEVER rely on IF NOT EXISTS to accept a misbound/mismatched index).
--    - Allowed keys: built-in fixed-length simple columns, default opclass, no expressions/INCLUDE,
--      non-unique non-constraint btree, optional Rule #2 partial predicate only.
--    - Target re-entry when exact valid index already exists performs ZERO writes.
--    - On failure leaving an INVALID index: STOP and clean up ONLY via short AX + NOWAIT + DROP RESTRICT.
-- ----------------------------------------------------------------------------
-- Example (instantiate per index or remove section if no concurrent index is needed):
--
-- -- Step 4a: Pre-CIC short AX lock + shape & exact definition check (decides create vs zero-write skip)
-- BEGIN;
-- SET LOCAL search_path = pg_catalog, pg_temp;
-- SET LOCAL lock_timeout = :'lock_timeout';
-- SET LOCAL statement_timeout = :'statement_timeout';
-- DO $pre_cic_check$
-- DECLARE
--     v_schema TEXT := pg_catalog.current_setting('kodex_rolling.target_schema');
--     v_ns OID := pg_catalog.current_setting('kodex_rolling.ns_oid')::oid;
--     v_expected_ver INTEGER := pg_catalog.current_setting('kodex_rolling.expected_source_version')::integer;
--     v_total_rows BIGINT;
--     v_matching_rows BIGINT;
--     v_tbl_oid OID;
--     v_idx RECORD;
--     v_expected_def TEXT := pg_catalog.format(
--         'CREATE INDEX <idx_name> ON %I.<table_name> USING btree (<fixed_len_col>)',
--         v_schema
--     );
-- BEGIN
--     EXECUTE pg_catalog.format('LOCK TABLE %I.schema_version IN ACCESS EXCLUSIVE MODE', v_schema);
--     EXECUTE pg_catalog.format(
--         'SELECT count(*)::bigint, count(*) FILTER (WHERE singleton IS TRUE AND version = $1)::bigint FROM %I.schema_version',
--         v_schema
--     ) INTO STRICT v_total_rows, v_matching_rows USING v_expected_ver;
--     IF v_total_rows <> 1 OR v_matching_rows <> 1 THEN
--         RAISE EXCEPTION 'Pre-CIC gate failed: expected singleton version % in %.schema_version (total=%, matching=%).',
--             v_expected_ver, v_schema, v_total_rows, v_matching_rows;
--     END IF;
--     SELECT c.oid INTO v_tbl_oid
--     FROM pg_catalog.pg_class c
--     WHERE c.relnamespace = v_ns AND c.relname = '<table_name>' AND c.relkind = 'r';
--     IF v_tbl_oid IS NULL THEN
--         RAISE EXCEPTION 'Pre-CIC gate failed: target table %.<table_name> missing.', v_schema;
--     END IF;
--     SELECT i.oid, i.relkind, x.indrelid, x.indisvalid, x.indisready, x.indislive,
--            x.indisunique, x.indisprimary, x.indisexclusion, am.amname,
--            EXISTS (SELECT 1 FROM pg_catalog.pg_constraint k WHERE k.conindid = i.oid) AS is_constraint_idx,
--            CASE WHEN x.indexrelid IS NOT NULL THEN pg_catalog.pg_get_indexdef(i.oid) END AS def
--     INTO v_idx
--     FROM pg_catalog.pg_class i
--     LEFT JOIN pg_catalog.pg_index x ON x.indexrelid = i.oid
--     LEFT JOIN pg_catalog.pg_am am ON am.oid = i.relam
--     WHERE i.relnamespace = v_ns AND i.relname = '<idx_name>';
--     IF NOT FOUND THEN
--         PERFORM pg_catalog.set_config('kodex_rolling.need_cic', 'yes', false);
--     ELSIF v_idx.relkind = 'i' AND v_idx.indrelid = v_tbl_oid
--           AND v_idx.indisvalid AND v_idx.indisready AND v_idx.indislive
--           AND NOT v_idx.indisunique AND NOT v_idx.indisprimary AND NOT v_idx.indisexclusion
--           AND NOT v_idx.is_constraint_idx
--           AND v_idx.amname = 'btree' AND v_idx.def = v_expected_def THEN
--         PERFORM pg_catalog.set_config('kodex_rolling.need_cic', 'no', false);
--     ELSE
--         RAISE EXCEPTION 'Pre-CIC gate failed: existing %.<idx_name> is invalid or mismatches expected definition (actual=%). Clean up via AX + NOWAIT + DROP RESTRICT.',
--             v_schema, coalesce(v_idx.def, '<non-index>');
--     END IF;
-- END
-- $pre_cic_check$;
-- COMMIT;
--
-- -- Step 4b: Independent CREATE INDEX CONCURRENTLY (strictly outside any transaction)
-- SELECT (pg_catalog.current_setting('kodex_rolling.need_cic') = 'yes') AS need_cic \gset
-- \if :need_cic
--     SELECT pg_catalog.set_config('statement_timeout', pg_catalog.current_setting('kodex_rolling.cic_statement_timeout'), false);
--     CREATE INDEX CONCURRENTLY <idx_name>
--         ON :"target_schema".<table_name> (<fixed_len_col>);
--     SELECT pg_catalog.set_config('statement_timeout', pg_catalog.current_setting('kodex_rolling.statement_timeout'), false);
-- \endif
--
-- -- Step 4c: Post-CIC short AX lock + exact binding, validity & definition proof
-- BEGIN;
-- SET LOCAL search_path = pg_catalog, pg_temp;
-- SET LOCAL lock_timeout = :'lock_timeout';
-- SET LOCAL statement_timeout = :'statement_timeout';
-- DO $post_cic_verify$
-- DECLARE
--     v_schema TEXT := pg_catalog.current_setting('kodex_rolling.target_schema');
--     v_ns OID := pg_catalog.current_setting('kodex_rolling.ns_oid')::oid;
--     v_expected_ver INTEGER := pg_catalog.current_setting('kodex_rolling.expected_source_version')::integer;
--     v_total_rows BIGINT;
--     v_matching_rows BIGINT;
--     v_tbl_oid OID;
--     v_expected_def TEXT := pg_catalog.format(
--         'CREATE INDEX <idx_name> ON %I.<table_name> USING btree (<fixed_len_col>)',
--         v_schema
--     );
-- BEGIN
--     EXECUTE pg_catalog.format('LOCK TABLE %I.schema_version IN ACCESS EXCLUSIVE MODE', v_schema);
--     EXECUTE pg_catalog.format(
--         'SELECT count(*)::bigint, count(*) FILTER (WHERE singleton IS TRUE AND version = $1)::bigint FROM %I.schema_version',
--         v_schema
--     ) INTO STRICT v_total_rows, v_matching_rows USING v_expected_ver;
--     IF v_total_rows <> 1 OR v_matching_rows <> 1 THEN
--         RAISE EXCEPTION 'Post-CIC verify failed: expected singleton version % in %.schema_version.', v_expected_ver, v_schema;
--     END IF;
--     SELECT c.oid INTO STRICT v_tbl_oid
--     FROM pg_catalog.pg_class c
--     WHERE c.relnamespace = v_ns AND c.relname = '<table_name>' AND c.relkind = 'r';
--     IF NOT EXISTS (
--         SELECT 1
--         FROM pg_catalog.pg_index x
--         JOIN pg_catalog.pg_class i ON i.oid = x.indexrelid
--         JOIN pg_catalog.pg_am am ON am.oid = i.relam
--         WHERE i.relnamespace = v_ns AND i.relname = '<idx_name>' AND i.relkind = 'i'
--           AND x.indrelid = v_tbl_oid
--           AND x.indisvalid AND x.indisready AND x.indislive
--           AND NOT x.indisunique AND NOT x.indisprimary AND NOT x.indisexclusion
--           AND NOT EXISTS (SELECT 1 FROM pg_catalog.pg_constraint k WHERE k.conindid = i.oid)
--           AND am.amname = 'btree'
--           AND pg_catalog.pg_get_indexdef(i.oid) = v_expected_def
--     ) THEN
--         RAISE EXCEPTION 'Post-CIC verify failed: %.<idx_name> is missing, invalid, or definition drifted; clean up via AX + NOWAIT + DROP RESTRICT.', v_schema;
--     END IF;
-- END
-- $post_cic_verify$;
-- COMMIT;

-- ----------------------------------------------------------------------------
-- 5. Optional Independent VALIDATE CONSTRAINT Segments (isolated new private tables ONLY)
--    Never add CHECK/FK/UNIQUE/EXCLUSION onto existing business tables during Expand.
--    Precede AND follow each VALIDATE with a short schema_version AX shape/definition check;
--    the VALIDATE itself runs in its own transaction bounded by validate_statement_timeout.
-- ----------------------------------------------------------------------------
-- Example:
-- BEGIN;
-- SET LOCAL search_path = pg_catalog, pg_temp;
-- SET LOCAL lock_timeout = :'lock_timeout';
-- SET LOCAL statement_timeout = :'statement_timeout';
-- DO $pre_validate_check$
-- DECLARE
--     v_schema TEXT := pg_catalog.current_setting('kodex_rolling.target_schema');
--     v_ns OID := pg_catalog.current_setting('kodex_rolling.ns_oid')::oid;
--     v_expected_ver INTEGER := pg_catalog.current_setting('kodex_rolling.expected_source_version')::integer;
--     v_total_rows BIGINT;
--     v_matching_rows BIGINT;
--     v_validated BOOLEAN;
-- BEGIN
--     EXECUTE pg_catalog.format('LOCK TABLE %I.schema_version IN ACCESS EXCLUSIVE MODE', v_schema);
--     EXECUTE pg_catalog.format(
--         'SELECT count(*)::bigint, count(*) FILTER (WHERE singleton IS TRUE AND version = $1)::bigint FROM %I.schema_version',
--         v_schema
--     ) INTO STRICT v_total_rows, v_matching_rows USING v_expected_ver;
--     IF v_total_rows <> 1 OR v_matching_rows <> 1 THEN
--         RAISE EXCEPTION 'Pre-VALIDATE gate failed: expected singleton version % in %.schema_version.', v_expected_ver, v_schema;
--     END IF;
--     SELECT k.convalidated INTO v_validated
--     FROM pg_catalog.pg_constraint k
--     JOIN pg_catalog.pg_class c ON c.oid = k.conrelid
--     WHERE c.relnamespace = v_ns AND c.relname = '<new_private_table>'
--       AND k.conname = '<constraint_name>' AND k.contype = 'c' /* 'c' or 'f' */
--       AND pg_catalog.pg_get_constraintdef(k.oid, false) = CASE
--           WHEN k.convalidated THEN '<expected_validated_constraintdef>'
--           ELSE '<expected_not_valid_constraintdef>' /* exact PG17 deparse with trailing NOT VALID */
--       END;
--     IF NOT FOUND THEN
--         RAISE EXCEPTION 'Pre-VALIDATE gate failed: constraint %.<new_private_table>.<constraint_name> missing or definition mismatch.', v_schema;
--     END IF;
--     PERFORM pg_catalog.set_config('kodex_rolling.need_validate', CASE WHEN v_validated THEN 'no' ELSE 'yes' END, false);
-- END
-- $pre_validate_check$;
-- COMMIT;
--
-- SELECT (pg_catalog.current_setting('kodex_rolling.need_validate') = 'yes') AS need_validate \gset
-- \if :need_validate
--     BEGIN;
--     SET LOCAL search_path = pg_catalog, pg_temp;
--     SET LOCAL lock_timeout = :'lock_timeout';
--     SET LOCAL statement_timeout = :'validate_statement_timeout';
--     ALTER TABLE :"target_schema".<new_private_table> VALIDATE CONSTRAINT <constraint_name>;
--     COMMIT;
-- \endif
--
-- BEGIN;
-- SET LOCAL search_path = pg_catalog, pg_temp;
-- SET LOCAL lock_timeout = :'lock_timeout';
-- SET LOCAL statement_timeout = :'statement_timeout';
-- DO $post_validate_verify$
-- DECLARE
--     v_schema TEXT := pg_catalog.current_setting('kodex_rolling.target_schema');
--     v_ns OID := pg_catalog.current_setting('kodex_rolling.ns_oid')::oid;
--     v_expected_ver INTEGER := pg_catalog.current_setting('kodex_rolling.expected_source_version')::integer;
--     v_total_rows BIGINT;
--     v_matching_rows BIGINT;
-- BEGIN
--     EXECUTE pg_catalog.format('LOCK TABLE %I.schema_version IN ACCESS EXCLUSIVE MODE', v_schema);
--     EXECUTE pg_catalog.format(
--         'SELECT count(*)::bigint, count(*) FILTER (WHERE singleton IS TRUE AND version = $1)::bigint FROM %I.schema_version',
--         v_schema
--     ) INTO STRICT v_total_rows, v_matching_rows USING v_expected_ver;
--     IF v_total_rows <> 1 OR v_matching_rows <> 1 THEN
--         RAISE EXCEPTION 'Post-VALIDATE verify failed: expected singleton version % in %.schema_version.', v_expected_ver, v_schema;
--     END IF;
--     IF NOT EXISTS (
--         SELECT 1
--         FROM pg_catalog.pg_constraint k
--         JOIN pg_catalog.pg_class c ON c.oid = k.conrelid
--         WHERE c.relnamespace = v_ns AND c.relname = '<new_private_table>'
--           AND k.conname = '<constraint_name>' AND k.contype = 'c' /* 'c' or 'f' */ AND k.convalidated
--           AND pg_catalog.pg_get_constraintdef(k.oid, false) = '<expected_validated_constraintdef>'
--     ) THEN
--         RAISE EXCEPTION 'Post-VALIDATE verify failed: constraint %.<new_private_table>.<constraint_name> not validated or definition drifted.', v_schema;
--     END IF;
-- END
-- $post_validate_verify$;
-- COMMIT;

-- ----------------------------------------------------------------------------
-- 6. Final sanitized summary & explicit session advisory lock release
-- ----------------------------------------------------------------------------
SELECT pg_catalog.current_database() AS database_name,
       pg_catalog.current_setting('kodex_rolling.target_schema') AS target_schema,
       'expand_completed' AS phase_outcome,
       pg_catalog.pg_advisory_unlock(
           pg_catalog.current_setting('kodex_rolling.lock_k1')::integer,
           pg_catalog.current_setting('kodex_rolling.lock_k2')::integer
       ) AS session_lock_released;
