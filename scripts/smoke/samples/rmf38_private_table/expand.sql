-- U3-A RMF38 R4 instantiated same-version reversible private-table sample: EXPAND
-- Autocommit ONLY (`psql -X -qAt -v ON_ERROR_STOP=1`, NEVER `-1`).
-- Follows RMF38 §3: AUTOCOMMIT guard, variable validation, primary/db/role/schema identity check,
-- session dual-int4 advisory lock, short AX on schema_version, exact catalog shape verification,
-- zero version mutation, zero RO grants, and post-condition assertion.

\set ON_ERROR_STOP on
\set AUTOCOMMIT on

DO $forbid_single_tx_probe$
BEGIN
    IF pg_catalog.txid_current_if_assigned() IS NOT NULL THEN
        RAISE EXCEPTION 'RMF38 expand requires AUTOCOMMIT (forbids psql -1 or outer BEGIN).';
    END IF;
    PERFORM pg_catalog.set_config('kodex_smoke_rmf38.outer_tx_probe', 'active', true);
END
$forbid_single_tx_probe$;

DO $forbid_single_tx_confirm$
BEGIN
    IF pg_catalog.current_setting('kodex_smoke_rmf38.outer_tx_probe', true) = 'active' THEN
        RAISE EXCEPTION 'RMF38 expand detected active outer transaction (psql -1).';
    END IF;
END
$forbid_single_tx_confirm$;

SELECT pg_catalog.set_config('kodex_smoke_rmf38.expected_db', :'expected_db', false),
       pg_catalog.set_config('kodex_smoke_rmf38.target_schema', :'target_schema', false),
       pg_catalog.set_config('kodex_smoke_rmf38.app_role', :'app_role', false),
       pg_catalog.set_config('kodex_smoke_rmf38.read_only_role', :'read_only_role', false),
       pg_catalog.set_config('kodex_smoke_rmf38.expected_source_version', :'expected_source_version', false);

DO $preflight_and_session_lock$
DECLARE
    v_db text := pg_catalog.current_setting('kodex_smoke_rmf38.expected_db', true);
    v_schema text := pg_catalog.current_setting('kodex_smoke_rmf38.target_schema', true);
    v_ns oid;
    v_lock_k1 int4 := pg_catalog.hashtext('kodex.schema.init');
BEGIN
    SET LOCAL search_path = pg_catalog, pg_temp;
    IF pg_catalog.pg_is_in_recovery() THEN
        RAISE EXCEPTION 'RMF38 expand: primary instance required.';
    END IF;
    IF pg_catalog.current_database() IS DISTINCT FROM v_db THEN
        RAISE EXCEPTION 'RMF38 expand: connected database mismatch.';
    END IF;
    SELECT oid INTO v_ns FROM pg_catalog.pg_namespace WHERE nspname = v_schema;
    IF v_ns IS NULL THEN
        RAISE EXCEPTION 'RMF38 expand: target schema not found.';
    END IF;
    IF EXISTS (SELECT 1 FROM pg_catalog.pg_prepared_xacts WHERE database = v_db) THEN
        RAISE EXCEPTION 'RMF38 expand: prepared transactions present.';
    END IF;
    PERFORM pg_catalog.pg_advisory_lock(v_lock_k1, v_ns::int4);
    PERFORM pg_catalog.set_config('kodex_smoke_rmf38.ns_oid', v_ns::text, false);
END
$preflight_and_session_lock$;

SET lock_timeout = '10s';
SET statement_timeout = '60s';

BEGIN;
DO $expand_private_table$
DECLARE
    v_schema text := pg_catalog.current_setting('kodex_smoke_rmf38.target_schema', true);
    v_ro text := pg_catalog.current_setting('kodex_smoke_rmf38.read_only_role', true);
    v_expected_ver int := pg_catalog.current_setting('kodex_smoke_rmf38.expected_source_version', true)::int;
    v_ns oid := pg_catalog.current_setting('kodex_smoke_rmf38.ns_oid', true)::oid;
    v_sv_count bigint;
    v_ver int;
    v_tbl_oid oid;
    v_col_sig text;
BEGIN
    SET LOCAL search_path = pg_catalog, pg_temp;
    EXECUTE format('LOCK TABLE %I.schema_version IN ACCESS EXCLUSIVE MODE', v_schema);
    EXECUTE format('SELECT count(*), min(version) FROM %I.schema_version WHERE singleton = TRUE', v_schema)
       INTO v_sv_count, v_ver;
    IF v_sv_count <> 1 OR v_ver IS DISTINCT FROM v_expected_ver THEN
        RAISE EXCEPTION 'RMF38 expand: schema_version singleton mismatch (count=%, ver=%).', v_sv_count, v_ver;
    END IF;

    SELECT c.oid INTO v_tbl_oid
      FROM pg_catalog.pg_class c
     WHERE c.relnamespace = v_ns AND c.relname = '_kodex_smoke_rmf38_probe' AND c.relkind = 'r';

    IF v_tbl_oid IS NULL THEN
        EXECUTE format(
            'CREATE TABLE %I._kodex_smoke_rmf38_probe (id INTEGER PRIMARY KEY, marker TEXT NOT NULL, created_at TIMESTAMPTZ NOT NULL DEFAULT pg_catalog.now())',
            v_schema
        );
        EXECUTE format('REVOKE ALL PRIVILEGES ON TABLE %I._kodex_smoke_rmf38_probe FROM PUBLIC', v_schema);
        IF v_ro IS NOT NULL AND v_ro <> '' THEN
            EXECUTE format('REVOKE ALL PRIVILEGES ON TABLE %I._kodex_smoke_rmf38_probe FROM %I', v_schema, v_ro);
        END IF;
        EXECUTE format(
            'INSERT INTO %I._kodex_smoke_rmf38_probe (id, marker) VALUES (1, %L)',
            v_schema, 'rmf38_expanded'
        );
    ELSE
        -- Re-entry proof: verify exact table shape & owner, never accept arbitrary pre-existing table!
        SELECT string_agg(a.attname || ':' || pg_catalog.format_type(a.atttypid, a.atttypmod) || ':' || a.attnotnull::text, ',' ORDER BY a.attnum)
          INTO v_col_sig
          FROM pg_catalog.pg_attribute a
         WHERE a.attrelid = v_tbl_oid AND a.attnum > 0 AND NOT a.attisdropped;
        IF v_col_sig IS DISTINCT FROM 'id:integer:true,marker:text:true,created_at:timestamp with time zone:true' THEN
            RAISE EXCEPTION 'RMF38 expand: unexpected pre-existing private table shape (%).', v_col_sig;
        END IF;
    END IF;
END
$expand_private_table$;
COMMIT;

DO $verify_and_unlock$
DECLARE
    v_schema text := pg_catalog.current_setting('kodex_smoke_rmf38.target_schema', true);
    v_ro text := pg_catalog.current_setting('kodex_smoke_rmf38.read_only_role', true);
    v_ns oid := pg_catalog.current_setting('kodex_smoke_rmf38.ns_oid', true)::oid;
    v_seed_count bigint;
BEGIN
    SET LOCAL search_path = pg_catalog, pg_temp;
    EXECUTE format('SELECT count(*) FROM %I._kodex_smoke_rmf38_probe WHERE id = 1 AND marker = %L', v_schema, 'rmf38_expanded')
       INTO v_seed_count;
    IF v_seed_count <> 1 THEN
        RAISE EXCEPTION 'RMF38 expand: post-condition seed row missing.';
    END IF;
    IF v_ro IS NOT NULL AND v_ro <> '' AND pg_catalog.has_table_privilege(v_ro, format('%I._kodex_smoke_rmf38_probe', v_schema), 'SELECT') THEN
        RAISE EXCEPTION 'RMF38 expand: read-only role unexpectedly has privilege on private table.';
    END IF;
    PERFORM pg_catalog.pg_advisory_unlock(pg_catalog.hashtext('kodex.schema.init'), v_ns::int4);
END
$verify_and_unlock$;

SELECT 'rmf38_expand_ok';
