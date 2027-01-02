-- U3-A RMF38 R4 instantiated same-version reversible private-table sample: ROLLBACK-EXPAND
-- Autocommit ONLY (`psql -X -qAt -v ON_ERROR_STOP=1`, NEVER `-1`).
-- Session dual-int4 advisory lock -> short AX on schema_version -> exact shape & zero non-seed
-- writes check -> NOWAIT AX on private table -> DROP TABLE ... RESTRICT -> post-verify absent.

\set ON_ERROR_STOP on
\set AUTOCOMMIT on

DO $forbid_single_tx_probe$
BEGIN
    IF pg_catalog.txid_current_if_assigned() IS NOT NULL THEN
        RAISE EXCEPTION 'RMF38 rollback-expand requires AUTOCOMMIT (forbids psql -1).';
    END IF;
    PERFORM pg_catalog.set_config('kodex_smoke_rmf38.outer_tx_probe', 'active', true);
END
$forbid_single_tx_probe$;

DO $forbid_single_tx_confirm$
BEGIN
    IF pg_catalog.current_setting('kodex_smoke_rmf38.outer_tx_probe', true) = 'active' THEN
        RAISE EXCEPTION 'RMF38 rollback-expand detected active outer transaction (psql -1).';
    END IF;
END
$forbid_single_tx_confirm$;

SELECT pg_catalog.set_config('kodex_smoke_rmf38.expected_db', :'expected_db', false),
       pg_catalog.set_config('kodex_smoke_rmf38.target_schema', :'target_schema', false),
       pg_catalog.set_config('kodex_smoke_rmf38.expected_source_version', :'expected_source_version', false);

DO $preflight_and_session_lock$
DECLARE
    v_db text := pg_catalog.current_setting('kodex_smoke_rmf38.expected_db', true);
    v_schema text := pg_catalog.current_setting('kodex_smoke_rmf38.target_schema', true);
    v_ns oid;
BEGIN
    SET LOCAL search_path = pg_catalog, pg_temp;
    IF pg_catalog.pg_is_in_recovery() OR pg_catalog.current_database() IS DISTINCT FROM v_db THEN
        RAISE EXCEPTION 'RMF38 rollback-expand: primary database identity mismatch.';
    END IF;
    SELECT oid INTO v_ns FROM pg_catalog.pg_namespace WHERE nspname = v_schema;
    IF v_ns IS NULL THEN
        RAISE EXCEPTION 'RMF38 rollback-expand: target schema not found.';
    END IF;
    PERFORM pg_catalog.pg_advisory_lock(pg_catalog.hashtext('kodex.schema.init'), v_ns::int4);
    PERFORM pg_catalog.set_config('kodex_smoke_rmf38.ns_oid', v_ns::text, false);
END
$preflight_and_session_lock$;

SET lock_timeout = '10s';
SET statement_timeout = '60s';

BEGIN;
DO $rollback_private_table$
DECLARE
    v_schema text := pg_catalog.current_setting('kodex_smoke_rmf38.target_schema', true);
    v_expected_ver int := pg_catalog.current_setting('kodex_smoke_rmf38.expected_source_version', true)::int;
    v_ns oid := pg_catalog.current_setting('kodex_smoke_rmf38.ns_oid', true)::oid;
    v_sv_count bigint;
    v_ver int;
    v_tbl_oid oid;
    v_tbl_owner text;
    v_col_sig text;
    v_seed_rows bigint;
    v_extra_rows bigint;
BEGIN
    SET LOCAL search_path = pg_catalog, pg_temp;
    EXECUTE format('LOCK TABLE %I.schema_version IN ACCESS EXCLUSIVE MODE', v_schema);
    EXECUTE format('SELECT count(*), min(version) FROM %I.schema_version WHERE singleton = TRUE', v_schema)
       INTO v_sv_count, v_ver;
    IF v_sv_count <> 1 OR v_ver IS DISTINCT FROM v_expected_ver THEN
        RAISE EXCEPTION 'RMF38 rollback-expand: schema_version mismatch (count=%, ver=%).', v_sv_count, v_ver;
    END IF;

    SELECT c.oid, pg_catalog.pg_get_userbyid(c.relowner) INTO v_tbl_oid, v_tbl_owner
      FROM pg_catalog.pg_class c
     WHERE c.relnamespace = v_ns AND c.relname = '_kodex_smoke_rmf38_probe' AND c.relkind = 'r';
    IF v_tbl_oid IS NULL THEN
        RAISE EXCEPTION 'RMF38 rollback-expand refused: expected private table _kodex_smoke_rmf38_probe is absent.';
    END IF;
    IF v_tbl_owner IS DISTINCT FROM CURRENT_USER THEN
        RAISE EXCEPTION 'RMF38 rollback-expand refused: unexpected private table owner (%).', v_tbl_owner;
    END IF;

    EXECUTE format('LOCK TABLE %I._kodex_smoke_rmf38_probe IN ACCESS EXCLUSIVE MODE NOWAIT', v_schema);

    -- Re-verify target OID, owner, and exact column shape inside the NOWAIT AX lock.
    PERFORM 1
      FROM pg_catalog.pg_class c
     WHERE c.oid = v_tbl_oid
       AND c.relnamespace = v_ns
       AND c.relname = '_kodex_smoke_rmf38_probe'
       AND c.relkind = 'r'
       AND pg_catalog.pg_get_userbyid(c.relowner) = CURRENT_USER;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'RMF38 rollback-expand refused: private table identity or owner drifted before lock.';
    END IF;

    SELECT string_agg(a.attname || ':' || pg_catalog.format_type(a.atttypid, a.atttypmod) || ':' || a.attnotnull::text, ',' ORDER BY a.attnum)
      INTO v_col_sig
      FROM pg_catalog.pg_attribute a
     WHERE a.attrelid = v_tbl_oid AND a.attnum > 0 AND NOT a.attisdropped;
    IF v_col_sig IS DISTINCT FROM 'id:integer:true,marker:text:true,created_at:timestamp with time zone:true' THEN
        RAISE EXCEPTION 'RMF38 rollback-expand refused: unexpected private table shape (%).', v_col_sig;
    END IF;

    EXECUTE format('SELECT count(*) FROM %I._kodex_smoke_rmf38_probe WHERE id <> 1 OR marker <> %L', v_schema, 'rmf38_expanded')
       INTO v_extra_rows;
    IF v_extra_rows > 0 THEN
        RAISE EXCEPTION 'RMF38 rollback-expand refused: unexpected writes detected (%).', v_extra_rows;
    END IF;
    EXECUTE format('SELECT count(*) FROM %I._kodex_smoke_rmf38_probe WHERE id = 1 AND marker = %L', v_schema, 'rmf38_expanded')
       INTO v_seed_rows;
    IF v_seed_rows <> 1 THEN
        RAISE EXCEPTION 'RMF38 rollback-expand refused: expected unique seed row missing or duplicated (%).', v_seed_rows;
    END IF;
    EXECUTE format('DROP TABLE %I._kodex_smoke_rmf38_probe RESTRICT', v_schema);
END
$rollback_private_table$;
COMMIT;

DO $verify_absent_and_unlock$
DECLARE
    v_ns oid := pg_catalog.current_setting('kodex_smoke_rmf38.ns_oid', true)::oid;
BEGIN
    SET LOCAL search_path = pg_catalog, pg_temp;
    IF EXISTS (SELECT 1 FROM pg_catalog.pg_class WHERE relnamespace = v_ns AND relname = '_kodex_smoke_rmf38_probe') THEN
        RAISE EXCEPTION 'RMF38 rollback-expand: private table still present after DROP RESTRICT.';
    END IF;
    PERFORM pg_catalog.pg_advisory_unlock(pg_catalog.hashtext('kodex.schema.init'), v_ns::int4);
END
$verify_absent_and_unlock$;

SELECT 'rmf38_rollback_expand_ok';
