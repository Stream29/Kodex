-- PostgreSQL 17, offline only, trusted owner, SAME direct psql session immediately after upgrade.sql.
-- NEVER valid for an already-opened-write v33 database, bare historical v32-to-v33.sql runs,
-- or a reconnected session. Requires separate rollback_auth_ref approval.
-- Run with AUTOCOMMIT=on, NO -1/--single-transaction, NO outer BEGIN:
--   \i scripts/maintenance/v32-to-v33/rollback.sql
-- (with identical target_schema, app_role, read_only_role, operation_id, isolation_receipt_ref,
--  finite positive lock_timeout/statement_timeout, and distinct rollback_auth_ref; see README.md).
\set ON_ERROR_STOP on
\set ON_ERROR_ROLLBACK off

\if :{?AUTOCOMMIT}
    \if :AUTOCOMMIT
    \else
        DO $reject_autocommit$ BEGIN
            RAISE EXCEPTION 'rollback.sql requires psql AUTOCOMMIT=on (refusing to risk committing caller transaction)';
        END $reject_autocommit$;
    \endif
\else
    DO $reject_autocommit$ BEGIN
        RAISE EXCEPTION 'psql AUTOCOMMIT variable must be defined and on';
    END $reject_autocommit$;
\endif

\if :{?target_schema}
\else
    DO $req_schema$ BEGIN RAISE EXCEPTION 'Required explicit psql variable target_schema is missing'; END $req_schema$;
\endif
\if :{?app_role}
\else
    DO $req_app$ BEGIN RAISE EXCEPTION 'Required explicit psql variable app_role is missing (pass empty string only for pure-owner deployment)'; END $req_app$;
\endif
\if :{?read_only_role}
\else
    DO $req_ro$ BEGIN RAISE EXCEPTION 'Required explicit psql variable read_only_role is missing (pass empty string only when no custom RO role exists)'; END $req_ro$;
\endif
\if :{?lock_timeout}
\else
    DO $req_lt$ BEGIN RAISE EXCEPTION 'Required explicit psql variable lock_timeout is missing'; END $req_lt$;
\endif
\if :{?statement_timeout}
\else
    DO $req_st$ BEGIN RAISE EXCEPTION 'Required explicit psql variable statement_timeout is missing'; END $req_st$;
\endif
\if :{?operation_id}
\else
    DO $req_op$ BEGIN RAISE EXCEPTION 'Required explicit psql variable operation_id is missing'; END $req_op$;
\endif
\if :{?isolation_receipt_ref}
\else
    DO $req_iso$ BEGIN RAISE EXCEPTION 'Required explicit psql variable isolation_receipt_ref is missing'; END $req_iso$;
\endif
\if :{?rollback_auth_ref}
\else
    DO $req_auth$ BEGIN RAISE EXCEPTION 'Required explicit psql variable rollback_auth_ref (separate rollback approval) is missing'; END $req_auth$;
\endif

-- The probe expires at the end of its implicit transaction. No sleep or
-- timestamp comparison, and no XID allocation before the rollback guard.
SELECT pg_catalog.set_config('kodex_v33_pair.outer_probe', 'active', true) AS pair_probe \gset
DO $reject_outer_tx$
BEGIN
    IF pg_catalog.current_setting('kodex_v33_pair.outer_probe', true) = 'active' THEN
        RAISE EXCEPTION 'Active outer transaction detected; run without -1/--single-transaction and outside BEGIN';
    END IF;
    IF pg_catalog.current_setting('kodex_v33.outer_tx', true) = 'yes'
       OR pg_catalog.current_setting('kodex_v32.outer_tx', true) = 'yes'
       OR pg_catalog.current_setting('kodex_v33_pair.active', true) = 'yes' THEN
        RAISE EXCEPTION 'Nested migration invocation marker detected; refusing to proceed';
    END IF;
END
$reject_outer_tx$;

BEGIN;

SET LOCAL search_path = pg_catalog, pg_temp;
SET LOCAL row_security = on;

SELECT pg_catalog.set_config('kodex_v33_pair.active', 'yes', true) AS pair_cfg_active,
       pg_catalog.set_config('kodex_v33_pair.target_schema', :'target_schema', true) AS pair_cfg_schema,
       pg_catalog.set_config('kodex_v33_pair.app_role', :'app_role', true) AS pair_cfg_app,
       pg_catalog.set_config('kodex_v33_pair.read_only_role', :'read_only_role', true) AS pair_cfg_ro,
       pg_catalog.set_config('kodex_v33_pair.operation_id', :'operation_id', true) AS pair_cfg_op,
       pg_catalog.set_config('kodex_v33_pair.isolation_receipt_ref', :'isolation_receipt_ref', true) AS pair_cfg_iso,
       pg_catalog.set_config('kodex_v33_pair.rollback_auth_ref', :'rollback_auth_ref', true) AS pair_cfg_auth,
       pg_catalog.set_config('lock_timeout', :'lock_timeout', true) AS pair_cfg_lt,
       pg_catalog.set_config('statement_timeout', :'statement_timeout', true) AS pair_cfg_st \gset

DO $rb_preflight_env$
DECLARE
    v_schema TEXT := nullif(pg_catalog.current_setting('kodex_v33_pair.target_schema', true), '');
    v_app TEXT := nullif(pg_catalog.current_setting('kodex_v33_pair.app_role', true), '');
    v_ro TEXT := nullif(pg_catalog.current_setting('kodex_v33_pair.read_only_role', true), '');
    v_op TEXT := pg_catalog.current_setting('kodex_v33_pair.operation_id', true);
    v_iso TEXT := pg_catalog.current_setting('kodex_v33_pair.isolation_receipt_ref', true);
    v_auth TEXT := pg_catalog.current_setting('kodex_v33_pair.rollback_auth_ref', true);
    v_srv_num INTEGER := pg_catalog.current_setting('server_version_num')::integer;
    v_ns OID;
    v_ns_owner OID;
    v_bad_grantee TEXT;
    v_bad_refs TEXT[] := ARRAY[
        'true', 'false', 'yes', 'no', 'on', 'off', '1', '0', 'none', 'null', 'nil',
        'n/a', 'na', 'todo', 'tbd', 'default', 'placeholder', 'example', 'test',
        'dummy', 'unknown', 'pending'
    ];
BEGIN
    IF v_srv_num < 170000 OR v_srv_num >= 180000 THEN
        RAISE EXCEPTION 'rollback.sql requires PostgreSQL 17; found server_version_num=%', v_srv_num;
    END IF;
    IF pg_catalog.current_setting('standard_conforming_strings') IS DISTINCT FROM 'on' THEN
        RAISE EXCEPTION 'rollback.sql requires standard_conforming_strings = on';
    END IF;
    IF pg_catalog.current_setting('transaction_isolation') IS DISTINCT FROM 'read committed' THEN
        RAISE EXCEPTION 'rollback.sql requires READ COMMITTED isolation';
    END IF;
    IF pg_catalog.current_setting('transaction_read_only') IS DISTINCT FROM 'off' THEN
        RAISE EXCEPTION 'rollback.sql requires a read-write session';
    END IF;
    IF pg_catalog.current_setting('row_security') IS DISTINCT FROM 'on' THEN
        RAISE EXCEPTION 'rollback.sql requires row_security = on';
    END IF;
    IF NOT coalesce((SELECT setting::bigint > 0 FROM pg_catalog.pg_settings WHERE name = 'lock_timeout'), FALSE) THEN
        RAISE EXCEPTION 'rollback.sql requires a finite positive lock_timeout';
    END IF;
    IF NOT coalesce((SELECT setting::bigint > 0 FROM pg_catalog.pg_settings WHERE name = 'statement_timeout'), FALSE) THEN
        RAISE EXCEPTION 'rollback.sql requires a finite positive statement_timeout';
    END IF;
    IF v_op IS NULL OR pg_catalog.btrim(v_op) <> v_op OR v_op ~ '[<>[:cntrl:][:space:]]'
       OR pg_catalog.char_length(v_op) < 3 OR pg_catalog.char_length(v_op) > 256
       OR pg_catalog.lower(v_op) = ANY(v_bad_refs) THEN
        RAISE EXCEPTION 'Invalid or placeholder operation_id';
    END IF;
    IF v_iso IS NULL OR pg_catalog.btrim(v_iso) <> v_iso OR v_iso ~ '[<>[:cntrl:][:space:]]'
       OR pg_catalog.char_length(v_iso) < 3 OR pg_catalog.char_length(v_iso) > 256
       OR pg_catalog.lower(v_iso) = ANY(v_bad_refs) THEN
        RAISE EXCEPTION 'Invalid or placeholder isolation_receipt_ref';
    END IF;
    IF v_auth IS NULL OR pg_catalog.btrim(v_auth) <> v_auth OR v_auth ~ '[<>[:cntrl:][:space:]]'
       OR pg_catalog.char_length(v_auth) < 3 OR pg_catalog.char_length(v_auth) > 256
       OR pg_catalog.lower(v_auth) = ANY(v_bad_refs) THEN
        RAISE EXCEPTION 'Invalid or placeholder rollback_auth_ref';
    END IF;
    IF v_auth = v_iso THEN
        RAISE EXCEPTION 'rollback_auth_ref must be a separate approval reference distinct from isolation_receipt_ref';
    END IF;
    IF v_schema IS NULL OR pg_catalog.btrim(v_schema) = ''
       OR v_schema LIKE 'pg\_%' OR v_schema = 'information_schema' THEN
        RAISE EXCEPTION 'Invalid target_schema';
    END IF;
    SELECT n.oid, n.nspowner INTO v_ns, v_ns_owner
    FROM pg_catalog.pg_namespace n
    WHERE n.nspname = v_schema;
    IF v_ns IS NULL THEN
        RAISE EXCEPTION 'Target schema does not exist';
    END IF;
    SELECT CASE WHEN a.grantee = 0 THEN 'PUBLIC' ELSE coalesce(r.rolname, 'unknown') END
    INTO v_bad_grantee
    FROM pg_catalog.pg_namespace n
    CROSS JOIN LATERAL pg_catalog.aclexplode(n.nspacl) a
    LEFT JOIN pg_catalog.pg_roles r ON r.oid = a.grantee
    WHERE n.oid = v_ns
      AND a.privilege_type = 'CREATE'
      AND (
          a.grantee = 0
          OR (NOT coalesce(r.rolsuper, FALSE)
              AND NOT pg_catalog.pg_has_role(a.grantee, v_ns_owner, 'USAGE'))
      )
    LIMIT 1;
    IF v_bad_grantee IS NOT NULL THEN
        RAISE EXCEPTION 'Untrusted role holds CREATE on target schema';
    END IF;
    PERFORM pg_catalog.set_config('search_path', pg_catalog.format('%I, pg_catalog, pg_temp', v_schema), true);
    IF pg_catalog.current_schema() IS DISTINCT FROM v_schema
       OR EXISTS (
           SELECT FROM pg_catalog.unnest(pg_catalog.current_schemas(true)) WITH ORDINALITY AS s(name, ord)
           WHERE (s.ord = 1 AND s.name IS DISTINCT FROM v_schema)
              OR (s.name IS DISTINCT FROM v_schema
                  AND s.name IS DISTINCT FROM 'pg_catalog'
                  AND s.name NOT LIKE 'pg\_temp%')
       ) THEN
        RAISE EXCEPTION 'Untrusted search_path for target schema';
    END IF;
    IF v_app IS NOT NULL THEN
        IF pg_catalog.to_regrole(v_app) IS NULL THEN
            RAISE EXCEPTION 'Configured app_role does not exist';
        END IF;
        IF v_app IN ('public', 'kodex_sql_ro') OR (v_ro IS NOT NULL AND v_app = v_ro) THEN
            RAISE EXCEPTION 'Invalid app_role';
        END IF;
    END IF;
    IF v_ro IS NOT NULL AND pg_catalog.to_regrole(v_ro) IS NULL THEN
        RAISE EXCEPTION 'Configured read_only_role does not exist';
    END IF;
END
$rb_preflight_env$;

-- Lock in canonical order using SHARE ROW EXCLUSIVE first (before checking unassigned XID).
LOCK TABLE ONLY :"target_schema".schema_version IN SHARE ROW EXCLUSIVE MODE;

DO $rb_check_version_and_tables$
DECLARE
    v_ns OID := (SELECT oid FROM pg_catalog.pg_namespace WHERE nspname = pg_catalog.current_schema());
    v_owner_oid OID := (SELECT oid FROM pg_catalog.pg_roles WHERE rolname = current_user);
    v_actual JSONB;
    v_ver INTEGER;
BEGIN
    IF NOT EXISTS (
        SELECT FROM pg_catalog.pg_class c
        WHERE c.relnamespace = v_ns AND c.relname = 'schema_version'
          AND c.relkind = 'r' AND c.relpersistence = 'p'
          AND NOT c.relrowsecurity
          AND c.relowner = v_owner_oid
          AND NOT EXISTS (SELECT FROM pg_catalog.pg_inherits i WHERE i.inhrelid = c.oid OR i.inhparent = c.oid)
    ) THEN
        RAISE EXCEPTION 'Expected owner-controlled ordinary schema_version table';
    END IF;
    SELECT pg_catalog.jsonb_object_agg(a.attname, t.typname::text || CASE WHEN a.attnotnull THEN '!' ELSE '' END)
    INTO v_actual
    FROM pg_catalog.pg_attribute a
    JOIN pg_catalog.pg_type t ON t.oid = a.atttypid
    WHERE a.attrelid = 'schema_version'::regclass AND a.attnum > 0 AND NOT a.attisdropped;
    IF v_actual IS DISTINCT FROM '{"singleton":"bool!","version":"int4!"}'::jsonb
       OR (SELECT count(*) FROM schema_version) <> 1
       OR NOT EXISTS (
           SELECT FROM pg_catalog.pg_constraint k
           WHERE k.conrelid = 'schema_version'::regclass AND k.convalidated AND k.contype = 'p'
             AND pg_catalog.pg_get_constraintdef(k.oid) = 'PRIMARY KEY (singleton)'
       )
       OR NOT EXISTS (
           SELECT FROM pg_catalog.pg_constraint k
           WHERE k.conrelid = 'schema_version'::regclass AND k.convalidated AND k.contype = 'c'
             AND pg_catalog.pg_get_constraintdef(k.oid) = 'CHECK (singleton)'
       ) THEN
        RAISE EXCEPTION 'Invalid schema_version shape, constraints or row count';
    END IF;
    SELECT version INTO STRICT v_ver FROM schema_version WHERE singleton IS TRUE;
    IF v_ver = 32 THEN
        RAISE EXCEPTION 'Schema is already v32; rollback.sql will not mutate it. For unknown-commit reconciliation keep writers stopped, confirm prior transaction ended in pg_stat_activity, then verify read-only via scripts/maintenance/v31-to-v32.sql.';
    END IF;
    IF v_ver <> 33 THEN
        RAISE EXCEPTION 'rollback.sql requires schema v33 with an unconsumed same-session upgrade seal; found v%', v_ver;
    END IF;
    IF NOT EXISTS (
        SELECT FROM pg_catalog.pg_class c
        WHERE c.relnamespace = v_ns AND c.relname = 'cloud_providers'
          AND c.relkind = 'r' AND c.relpersistence = 'p'
          AND NOT c.relrowsecurity
          AND c.relowner = v_owner_oid
          AND NOT EXISTS (SELECT FROM pg_catalog.pg_inherits i WHERE i.inhrelid = c.oid OR i.inhparent = c.oid)
    ) OR NOT EXISTS (
        SELECT FROM pg_catalog.pg_class c
        WHERE c.relnamespace = v_ns AND c.relname = 'agents'
          AND c.relkind = 'r' AND c.relpersistence = 'p'
          AND c.relrowsecurity AND c.relforcerowsecurity
          AND c.relowner = v_owner_oid
          AND NOT EXISTS (SELECT FROM pg_catalog.pg_inherits i WHERE i.inhrelid = c.oid OR i.inhparent = c.oid)
    ) OR NOT EXISTS (
        SELECT FROM pg_catalog.pg_class c
        WHERE c.relnamespace = v_ns AND c.relname = 'agent_compact_receipts'
          AND c.relkind = 'r' AND c.relpersistence = 'p'
          AND NOT c.relrowsecurity
          AND c.relowner = v_owner_oid
          AND NOT EXISTS (SELECT FROM pg_catalog.pg_inherits i WHERE i.inhrelid = c.oid OR i.inhparent = c.oid)
    ) THEN
        RAISE EXCEPTION 'Missing or invalid v33 target tables for rollback';
    END IF;
END
$rb_check_version_and_tables$;

LOCK TABLE ONLY :"target_schema".cloud_providers IN SHARE ROW EXCLUSIVE MODE;
LOCK TABLE ONLY :"target_schema".agents IN SHARE ROW EXCLUSIVE MODE;
LOCK TABLE ONLY :"target_schema".agent_compact_receipts IN SHARE ROW EXCLUSIVE MODE;

-- Still before XID assignment: confirm isolation, verify seal metadata, ensure XID is unassigned,
-- then acquire the new XID and require exact upgrade_xid + 1 with no older snapshot xmin.
DO $rb_seal_and_xid_gate$
DECLARE
    v_schema TEXT := pg_catalog.current_schema();
    v_ns OID := (SELECT oid FROM pg_catalog.pg_namespace WHERE nspname = v_schema);
    v_temp_ns OID := pg_catalog.pg_my_temp_schema();
    v_owner_oid OID := (SELECT oid FROM pg_catalog.pg_roles WHERE rolname = current_user);
    v_sess_oid OID := (SELECT oid FROM pg_catalog.pg_roles WHERE rolname = session_user);
    v_db_oid OID := (SELECT oid FROM pg_catalog.pg_database WHERE datname = pg_catalog.current_database());
    v_app TEXT := coalesce(nullif(pg_catalog.current_setting('kodex_v33_pair.app_role', true), ''), '');
    v_ro TEXT := coalesce(nullif(pg_catalog.current_setting('kodex_v33_pair.read_only_role', true), ''), '');
    v_app_oid OID := CASE WHEN v_app = '' THEN NULL ELSE pg_catalog.to_regrole(v_app)::oid END;
    v_ro_oid OID := CASE WHEN v_ro = '' THEN NULL ELSE pg_catalog.to_regrole(v_ro)::oid END;
    v_seal_oid OID;
    v_seal_layout JSONB;
    v_seal RECORD;
    v_sv_oid OID;
    v_providers_oid OID;
    v_agents_oid OID;
    v_receipts_oid OID;
    v_bg_attnum INT2;
    v_chk_oid OID;
    v_backend_start TIMESTAMPTZ;
    v_rb_xid XID8;
    v_xmin XID8;
BEGIN
    IF EXISTS (SELECT 1 FROM pg_catalog.pg_prepared_xacts) THEN
        RAISE EXCEPTION 'Unresolved prepared transactions exist; refusing to roll back';
    END IF;
    IF EXISTS (
        SELECT 1 FROM pg_catalog.pg_stat_activity a
        WHERE a.pid <> pg_catalog.pg_backend_pid()
          AND a.datname = pg_catalog.current_database()
    ) THEN
        RAISE EXCEPTION 'Other active connections exist on target database; refusing to roll back';
    END IF;
    IF pg_catalog.pg_current_xact_id_if_assigned() IS NOT NULL THEN
        RAISE EXCEPTION 'Rollback transaction unexpectedly already holds an assigned XID before gate check';
    END IF;
    IF v_temp_ns = 0 THEN
        RAISE EXCEPTION 'No session pg_temp rollback seal exists (must run in the exact same psql session immediately after upgrade.sql)';
    END IF;
    IF EXISTS (
        SELECT 1 FROM pg_catalog.pg_proc p
        WHERE p.pronamespace = v_temp_ns AND p.proname = 'kodex_v33_pair_hash_row'
    ) THEN
        RAISE EXCEPTION 'Conflicting session temp function kodex_v33_pair_hash_row already exists';
    END IF;
    SELECT c.oid INTO v_seal_oid
    FROM pg_catalog.pg_class c
    WHERE c.relnamespace = v_temp_ns
      AND c.relname = 'kodex_v33_rollback_seal'
      AND c.relkind = 'r' AND c.relpersistence = 't'
      AND NOT c.relrowsecurity
      AND c.relowner = v_owner_oid
      AND NOT EXISTS (SELECT FROM pg_catalog.pg_inherits i WHERE i.inhrelid = c.oid OR i.inhparent = c.oid)
      AND NOT EXISTS (SELECT FROM pg_catalog.pg_rewrite r WHERE r.ev_class = c.oid)
      AND NOT EXISTS (SELECT FROM pg_catalog.pg_trigger t WHERE t.tgrelid = c.oid AND NOT t.tgisinternal);
    IF v_seal_oid IS NULL THEN
        RAISE EXCEPTION 'Missing valid session rollback seal; bare/historical v33 or reconnected sessions are not rollback-eligible';
    END IF;

    SELECT pg_catalog.jsonb_object_agg(a.attname, t.typname::text || CASE WHEN a.attnotnull THEN '!' ELSE '' END)
    INTO v_seal_layout
    FROM pg_catalog.pg_attribute a
    JOIN pg_catalog.pg_type t ON t.oid = a.atttypid
    WHERE a.attrelid = v_seal_oid AND a.attnum > 0 AND NOT a.attisdropped;
    IF v_seal_layout IS DISTINCT FROM '{"id":"int2!","operation_id":"text!","isolation_receipt_ref":"text!","owner_role":"text!","owner_oid":"oid!","session_user_name":"text!","session_user_oid":"oid!","database_name":"text!","database_oid":"oid!","schema_name":"text!","schema_oid":"oid!","app_role":"text!","app_role_oid":"oid","read_only_role":"text!","read_only_role_oid":"oid","schema_version_oid":"oid!","cloud_providers_oid":"oid!","agents_oid":"oid!","agent_compact_receipts_oid":"oid!","binding_generation_attnum":"int2!","chk_binding_gen_oid":"oid!","upgrade_xid":"xid8!","backend_pid":"int4!","backend_start":"timestamptz!","providers_count":"int8!","providers_base_c1":"numeric!","providers_base_c2":"numeric!","providers_base_c3":"numeric!","providers_gen_c1":"numeric!","providers_gen_c2":"numeric!","providers_gen_c3":"numeric!","agents_count":"int8!","consumed":"bool!","consumed_at_xid":"xid8"}'::jsonb THEN
        RAISE EXCEPTION 'Unexpected pg_temp.kodex_v33_rollback_seal layout';
    END IF;
    IF (SELECT count(*) FROM pg_temp.kodex_v33_rollback_seal) <> 1 THEN
        RAISE EXCEPTION 'Rollback seal must contain exactly one row';
    END IF;

    SELECT * INTO STRICT v_seal FROM pg_temp.kodex_v33_rollback_seal WHERE id = 1;
    IF v_seal.consumed IS DISTINCT FROM FALSE OR v_seal.consumed_at_xid IS NOT NULL THEN
        RAISE EXCEPTION 'Rollback seal has already been consumed';
    END IF;

    SELECT c.oid INTO STRICT v_sv_oid FROM pg_catalog.pg_class c WHERE c.relnamespace = v_ns AND c.relname = 'schema_version';
    SELECT c.oid INTO STRICT v_providers_oid FROM pg_catalog.pg_class c WHERE c.relnamespace = v_ns AND c.relname = 'cloud_providers';
    SELECT c.oid INTO STRICT v_agents_oid FROM pg_catalog.pg_class c WHERE c.relnamespace = v_ns AND c.relname = 'agents';
    SELECT c.oid INTO STRICT v_receipts_oid FROM pg_catalog.pg_class c WHERE c.relnamespace = v_ns AND c.relname = 'agent_compact_receipts';
    SELECT a.attnum INTO v_bg_attnum
    FROM pg_catalog.pg_attribute a
    WHERE a.attrelid = v_providers_oid AND a.attname = 'binding_generation' AND NOT a.attisdropped;
    SELECT k.oid INTO v_chk_oid
    FROM pg_catalog.pg_constraint k
    WHERE k.conrelid = v_providers_oid AND k.conname = 'chk_cloud_providers_binding_generation';
    SELECT a.backend_start INTO STRICT v_backend_start
    FROM pg_catalog.pg_stat_activity a
    WHERE a.pid = pg_catalog.pg_backend_pid();

    IF v_seal.operation_id IS DISTINCT FROM pg_catalog.current_setting('kodex_v33_pair.operation_id')
       OR v_seal.isolation_receipt_ref IS DISTINCT FROM pg_catalog.current_setting('kodex_v33_pair.isolation_receipt_ref')
       OR v_seal.owner_role IS DISTINCT FROM current_user
       OR v_seal.owner_oid IS DISTINCT FROM v_owner_oid
       OR v_seal.session_user_name IS DISTINCT FROM session_user
       OR v_seal.session_user_oid IS DISTINCT FROM v_sess_oid
       OR v_seal.database_name IS DISTINCT FROM pg_catalog.current_database()
       OR v_seal.database_oid IS DISTINCT FROM v_db_oid
       OR v_seal.schema_name IS DISTINCT FROM v_schema
       OR v_seal.schema_oid IS DISTINCT FROM v_ns
       OR v_seal.app_role IS DISTINCT FROM v_app
       OR v_seal.app_role_oid IS DISTINCT FROM v_app_oid
       OR v_seal.read_only_role IS DISTINCT FROM v_ro
       OR v_seal.read_only_role_oid IS DISTINCT FROM v_ro_oid
       OR v_seal.schema_version_oid IS DISTINCT FROM v_sv_oid
       OR v_seal.cloud_providers_oid IS DISTINCT FROM v_providers_oid
       OR v_seal.agents_oid IS DISTINCT FROM v_agents_oid
       OR v_seal.agent_compact_receipts_oid IS DISTINCT FROM v_receipts_oid
       OR v_seal.binding_generation_attnum IS DISTINCT FROM v_bg_attnum
       OR v_seal.chk_binding_gen_oid IS DISTINCT FROM v_chk_oid
       OR v_seal.backend_pid IS DISTINCT FROM pg_catalog.pg_backend_pid()
       OR v_seal.backend_start IS DISTINCT FROM v_backend_start THEN
        RAISE EXCEPTION 'Rollback seal binding mismatch (operation, receipt, role, database, schema, object OIDs or session)';
    END IF;

    -- Now acquire the rollback transaction XID and require exact contiguity (upgrade_xid + 1).
    v_rb_xid := pg_catalog.pg_current_xact_id();
    v_xmin := pg_catalog.pg_snapshot_xmin(pg_catalog.pg_current_snapshot());
    IF v_rb_xid::text::numeric <> (v_seal.upgrade_xid::text::numeric + 1) THEN
        RAISE EXCEPTION 'Intervening XID allocation detected (upgrade_xid=%, rollback_xid=%); conservatively refusing rollback', v_seal.upgrade_xid, v_rb_xid;
    END IF;
    IF v_xmin::text::numeric < v_rb_xid::text::numeric THEN
        RAISE EXCEPTION 'Older active transaction detected (snapshot xmin % < rollback xid %); refusing rollback', v_xmin, v_rb_xid;
    END IF;
    PERFORM pg_catalog.set_config('kodex_v33_pair.rollback_xid', v_rb_xid::text, true);
END
$rb_seal_and_xid_gate$;

-- Upgrade locks in canonical order before calling v32-to-v33.sql verify-only and applying reverse DDL.
LOCK TABLE ONLY :"target_schema".schema_version IN ACCESS EXCLUSIVE MODE;
LOCK TABLE ONLY :"target_schema".cloud_providers IN ACCESS EXCLUSIVE MODE;
LOCK TABLE ONLY :"target_schema".agent_compact_receipts IN ACCESS EXCLUSIVE MODE;

-- Reuse canonical v32-to-v33.sql strictly in its v33 verify-only branch (zero writes).
\ir ../v32-to-v33.sql

CREATE FUNCTION pg_temp.kodex_v33_pair_hash_row(doc JSONB)
RETURNS TABLE(c1 BIGINT, c2 BIGINT, c3 BIGINT)
LANGUAGE sql IMMUTABLE STRICT SET search_path TO pg_catalog AS $$
    SELECT
        ('x' || pg_catalog.substr(h, 1, 14))::bit(56)::bigint,
        ('x' || pg_catalog.substr(h, 15, 14))::bit(56)::bigint,
        ('x' || pg_catalog.substr(h, 29, 14))::bit(56)::bigint
    FROM (
        SELECT pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(doc::text, 'UTF8')), 'hex') AS h
    ) s
$$;

-- Re-verify state, empty new table, dependencies and full digests immediately before reverse DDL.
DO $rb_pre_ddl_recheck$
DECLARE
    v_ns OID := (SELECT oid FROM pg_catalog.pg_namespace WHERE nspname = pg_catalog.current_schema());
    v_rb_xid XID8 := pg_catalog.current_setting('kodex_v33_pair.rollback_xid')::xid8;
    v_xmin XID8 := pg_catalog.pg_snapshot_xmin(pg_catalog.pg_current_snapshot());
    v_seal RECORD;
    v_sv_oid OID;
    v_providers_oid OID;
    v_agents_oid OID;
    v_receipts_oid OID;
    v_bg_attnum INT2;
    v_bad_trig TEXT;
    v_pcnt BIGINT;
    v_gdistinct BIGINT;
    v_c1 NUMERIC;
    v_c2 NUMERIC;
    v_c3 NUMERIC;
    v_gc1 NUMERIC;
    v_gc2 NUMERIC;
    v_gc3 NUMERIC;
    v_acnt BIGINT;
BEGIN
    IF pg_catalog.pg_current_xact_id() IS DISTINCT FROM v_rb_xid THEN
        RAISE EXCEPTION 'Unexpected rollback XID change before reverse DDL';
    END IF;
    IF v_xmin::text::numeric < v_rb_xid::text::numeric THEN
        RAISE EXCEPTION 'Older active transaction detected before reverse DDL (snapshot xmin % < rollback xid %)', v_xmin, v_rb_xid;
    END IF;
    PERFORM pg_catalog.pg_stat_clear_snapshot();
    IF EXISTS (SELECT 1 FROM pg_catalog.pg_prepared_xacts) THEN
        RAISE EXCEPTION 'Unresolved prepared transactions exist before reverse DDL';
    END IF;
    IF EXISTS (
        SELECT 1 FROM pg_catalog.pg_stat_activity a
        WHERE a.pid <> pg_catalog.pg_backend_pid()
          AND a.datname = pg_catalog.current_database()
    ) THEN
        RAISE EXCEPTION 'Other active connections appeared on target database before reverse DDL';
    END IF;
    IF EXISTS (
        SELECT 1 FROM pg_catalog.pg_event_trigger e
        WHERE e.evtenabled <> 'D'
    ) THEN
        RAISE EXCEPTION 'Enabled DDL event trigger exists; refusing reverse DDL';
    END IF;
    IF (SELECT count(*) FROM schema_version) <> 1
       OR NOT EXISTS (SELECT 1 FROM schema_version WHERE singleton IS TRUE AND version = 33) THEN
        RAISE EXCEPTION 'Expected single v33 schema_version row before reverse DDL';
    END IF;

    SELECT * INTO STRICT v_seal FROM pg_temp.kodex_v33_rollback_seal WHERE id = 1;
    IF v_seal.consumed IS DISTINCT FROM FALSE THEN
        RAISE EXCEPTION 'Rollback seal unexpectedly consumed before reverse DDL';
    END IF;
    IF EXISTS (SELECT 1 FROM agent_compact_receipts) THEN
        RAISE EXCEPTION 'agent_compact_receipts is non-empty; refusing rollback to prevent data loss';
    END IF;

    SELECT c.oid INTO STRICT v_sv_oid FROM pg_catalog.pg_class c WHERE c.relnamespace = v_ns AND c.relname = 'schema_version';
    SELECT c.oid INTO STRICT v_providers_oid FROM pg_catalog.pg_class c WHERE c.relnamespace = v_ns AND c.relname = 'cloud_providers';
    SELECT c.oid INTO STRICT v_agents_oid FROM pg_catalog.pg_class c WHERE c.relnamespace = v_ns AND c.relname = 'agents';
    SELECT c.oid INTO STRICT v_receipts_oid FROM pg_catalog.pg_class c WHERE c.relnamespace = v_ns AND c.relname = 'agent_compact_receipts';
    SELECT a.attnum INTO STRICT v_bg_attnum
    FROM pg_catalog.pg_attribute a
    WHERE a.attrelid = v_providers_oid AND a.attname = 'binding_generation' AND NOT a.attisdropped;

    IF v_sv_oid <> v_seal.schema_version_oid
       OR v_providers_oid <> v_seal.cloud_providers_oid
       OR v_agents_oid <> v_seal.agents_oid
       OR v_receipts_oid <> v_seal.agent_compact_receipts_oid
       OR v_bg_attnum <> v_seal.binding_generation_attnum THEN
        RAISE EXCEPTION 'Target object OID or attnum changed before reverse DDL';
    END IF;

    IF EXISTS (
        SELECT 1 FROM pg_catalog.pg_inherits i
        WHERE i.inhrelid IN (v_sv_oid, v_providers_oid, v_agents_oid, v_receipts_oid)
           OR i.inhparent IN (v_sv_oid, v_providers_oid, v_agents_oid, v_receipts_oid)
    ) OR EXISTS (
        SELECT 1 FROM pg_catalog.pg_rewrite r
        WHERE r.ev_class IN (v_sv_oid, v_providers_oid, v_agents_oid, v_receipts_oid)
    ) THEN
        RAISE EXCEPTION 'Unexpected inheritance or rewrite rule on rollback target tables';
    END IF;

    SELECT pg_catalog.format('%I.%I', c.relname, t.tgname) INTO v_bad_trig
    FROM pg_catalog.pg_trigger t
    JOIN pg_catalog.pg_class c ON c.oid = t.tgrelid
    LEFT JOIN pg_catalog.pg_proc p ON p.oid = t.tgfoid
    WHERE NOT t.tgisinternal
      AND t.tgrelid IN (v_sv_oid, v_providers_oid, v_agents_oid, v_receipts_oid)
      AND NOT (
          (t.tgrelid = v_providers_oid
              AND t.tgname = 'cloud_providers_require_label'
              AND t.tgenabled IN ('O', 'A')
              AND p.pronamespace = v_ns)
          OR (t.tgrelid = v_agents_oid
              AND t.tgname IN (
                  'agents_require_owner',
                  'agents_catalog_revision_changed',
                  'agents_catalog_revision_deleted',
                  'subagent_added',
                  'subagent_removed',
                  'subagent_moved'
              )
              AND t.tgenabled IN ('O', 'A')
              AND p.pronamespace = v_ns)
      )
    LIMIT 1;
    IF v_bad_trig IS NOT NULL THEN
        RAISE EXCEPTION 'Unexpected or disabled trigger on rollback target table: %', v_bad_trig;
    END IF;

    -- Confirm no external dependencies block RESTRICT drops of new v33 objects.
    IF EXISTS (SELECT 1 FROM pg_catalog.pg_constraint k WHERE k.confrelid = v_receipts_oid) THEN
        RAISE EXCEPTION 'External foreign key references agent_compact_receipts; refusing RESTRICT drop';
    END IF;
    IF (SELECT count(*) FROM pg_catalog.pg_index x WHERE x.indrelid = v_receipts_oid) <> 1 THEN
        RAISE EXCEPTION 'Unexpected extra index on agent_compact_receipts; refusing rollback';
    END IF;
    IF EXISTS (
        SELECT 1 FROM pg_catalog.pg_constraint k
        WHERE k.conrelid = v_providers_oid
          AND v_bg_attnum = ANY(k.conkey)
          AND k.conname <> 'chk_cloud_providers_binding_generation'
    ) OR EXISTS (
        SELECT 1 FROM pg_catalog.pg_index x
        WHERE x.indrelid = v_providers_oid
          AND v_bg_attnum = ANY(x.indkey::int2[])
    ) OR EXISTS (
        SELECT 1 FROM pg_catalog.pg_trigger t
        WHERE t.tgrelid = v_providers_oid AND NOT t.tgisinternal
          AND v_bg_attnum = ANY(t.tgattr::int2[])
    ) THEN
        RAISE EXCEPTION 'Unexpected constraint, index or trigger depends on cloud_providers.binding_generation';
    END IF;

    SELECT count(*)::bigint, count(DISTINCT p.binding_generation)::bigint,
           coalesce(sum(hb.c1::numeric), 0), coalesce(sum(hb.c2::numeric), 0), coalesce(sum(hb.c3::numeric), 0),
           coalesce(sum(hg.c1::numeric), 0), coalesce(sum(hg.c2::numeric), 0), coalesce(sum(hg.c3::numeric), 0)
    INTO v_pcnt, v_gdistinct, v_c1, v_c2, v_c3, v_gc1, v_gc2, v_gc3
    FROM cloud_providers p
    CROSS JOIN LATERAL pg_temp.kodex_v33_pair_hash_row(pg_catalog.jsonb_build_array(
        p.owner_kind, p.tenant_id, p.user_id, p.id, p.label, p.protocol,
        p.capabilities_json, p.compaction_strategy_json, p.base_url,
        CASE WHEN p.api_key IS NULL THEN NULL ELSE pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(p.api_key, 'UTF8')), 'hex') END,
        p.image_model, p.extra_models_json, p.model_overrides_json, p.gemini_store,
        p.account_id, p.email, p.subscription_plan,
        CASE WHEN p.access_token IS NULL THEN NULL ELSE pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(p.access_token, 'UTF8')), 'hex') END,
        CASE WHEN p.refresh_token IS NULL THEN NULL ELSE pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(p.refresh_token, 'UTF8')), 'hex') END,
        CASE WHEN p.id_token IS NULL THEN NULL ELSE pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(p.id_token, 'UTF8')), 'hex') END,
        p.expires_at, p.last_refresh_at, p.health, p.last_error, p.created_at, p.updated_at
    )) hb
    CROSS JOIN LATERAL pg_temp.kodex_v33_pair_hash_row(pg_catalog.jsonb_build_array(
        p.owner_kind, p.tenant_id, p.user_id, p.id,
        pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(p.binding_generation, 'UTF8')), 'hex')
    )) hg;

    IF (v_pcnt, v_c1, v_c2, v_c3) IS DISTINCT FROM (v_seal.providers_count, v_seal.providers_base_c1, v_seal.providers_base_c2, v_seal.providers_base_c3) THEN
        RAISE EXCEPTION 'cloud_providers base columns drifted since upgrade seal; refusing rollback';
    END IF;
    IF v_gdistinct <> v_pcnt
       OR (v_gc1, v_gc2, v_gc3) IS DISTINCT FROM (v_seal.providers_gen_c1, v_seal.providers_gen_c2, v_seal.providers_gen_c3) THEN
        RAISE EXCEPTION 'cloud_providers.binding_generation drifted since upgrade seal; refusing rollback';
    END IF;

    SELECT count(*)::bigint INTO v_acnt FROM agents;
    IF v_acnt IS DISTINCT FROM v_seal.agents_count THEN
        RAISE EXCEPTION 'agents row count changed since upgrade seal; refusing rollback';
    END IF;
END
$rb_pre_ddl_recheck$;

-- Exact reverse DDL, strictly RESTRICT (never CASCADE).
DROP TABLE :"target_schema".agent_compact_receipts RESTRICT;
ALTER TABLE :"target_schema".cloud_providers
    DROP CONSTRAINT chk_cloud_providers_binding_generation RESTRICT;
ALTER TABLE :"target_schema".cloud_providers
    DROP COLUMN binding_generation RESTRICT;

DO $rb_cas_version$
DECLARE
    v_changed INTEGER;
BEGIN
    UPDATE schema_version SET version = 32 WHERE singleton IS TRUE AND version = 33;
    GET DIAGNOSTICS v_changed = ROW_COUNT;
    IF v_changed <> 1 THEN
        RAISE EXCEPTION 'Failed to CAS schema_version from v33 to v32';
    END IF;
END
$rb_cas_version$;

-- Re-verify restored v32 baseline via ../v31-to-v32.sql verify-only branch (zero writes).
\ir ../v31-to-v32.sql

-- Post-rollback checks: no v33 residuals, exact pre-upgrade provider digest and agents count.
DO $rb_post_verify$
DECLARE
    v_ns OID := (SELECT oid FROM pg_catalog.pg_namespace WHERE nspname = pg_catalog.current_schema());
    v_rb_xid XID8 := pg_catalog.current_setting('kodex_v33_pair.rollback_xid')::xid8;
    v_xmin XID8 := pg_catalog.pg_snapshot_xmin(pg_catalog.pg_current_snapshot());
    v_seal RECORD;
    v_layout JSONB;
    v_pcnt BIGINT;
    v_c1 NUMERIC;
    v_c2 NUMERIC;
    v_c3 NUMERIC;
    v_acnt BIGINT;
BEGIN
    IF (SELECT count(*) FROM schema_version) <> 1
       OR NOT EXISTS (SELECT 1 FROM schema_version WHERE singleton IS TRUE AND version = 32) THEN
        RAISE EXCEPTION 'Expected single v32 schema_version row after rollback';
    END IF;
    SELECT pg_catalog.jsonb_object_agg(a.attname, t.typname::text || CASE WHEN a.attnotnull THEN '!' ELSE '' END)
    INTO v_layout
    FROM pg_catalog.pg_attribute a
    JOIN pg_catalog.pg_type t ON t.oid = a.atttypid
    WHERE a.attrelid = 'cloud_providers'::regclass AND a.attnum > 0 AND NOT a.attisdropped;
    IF v_layout IS DISTINCT FROM '{"owner_kind":"text!","tenant_id":"text","user_id":"text","id":"text!","label":"text!","protocol":"text!","capabilities_json":"text!","compaction_strategy_json":"text!","base_url":"text","api_key":"text","image_model":"text","extra_models_json":"text!","model_overrides_json":"text!","gemini_store":"bool","account_id":"text","email":"text","subscription_plan":"text","access_token":"text","refresh_token":"text","id_token":"text","expires_at":"timestamptz","last_refresh_at":"timestamptz","health":"text!","last_error":"text","created_at":"timestamptz!","updated_at":"timestamptz!"}'::jsonb THEN
        RAISE EXCEPTION 'Restored cloud_providers does not match exact v32 column layout';
    END IF;
    IF EXISTS (
        SELECT 1 FROM pg_catalog.pg_constraint k
        WHERE k.conrelid = 'cloud_providers'::regclass AND k.conname = 'chk_cloud_providers_binding_generation'
    ) OR EXISTS (
        SELECT 1 FROM pg_catalog.pg_class c
        WHERE c.relnamespace = v_ns AND c.relname = 'agent_compact_receipts'
    ) THEN
        RAISE EXCEPTION 'Residual v33 objects remain after rollback';
    END IF;

    SELECT * INTO STRICT v_seal FROM pg_temp.kodex_v33_rollback_seal WHERE id = 1;
    SELECT count(*)::bigint,
           coalesce(sum(h.c1::numeric), 0), coalesce(sum(h.c2::numeric), 0), coalesce(sum(h.c3::numeric), 0)
    INTO v_pcnt, v_c1, v_c2, v_c3
    FROM cloud_providers p
    CROSS JOIN LATERAL pg_temp.kodex_v33_pair_hash_row(pg_catalog.jsonb_build_array(
        p.owner_kind, p.tenant_id, p.user_id, p.id, p.label, p.protocol,
        p.capabilities_json, p.compaction_strategy_json, p.base_url,
        CASE WHEN p.api_key IS NULL THEN NULL ELSE pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(p.api_key, 'UTF8')), 'hex') END,
        p.image_model, p.extra_models_json, p.model_overrides_json, p.gemini_store,
        p.account_id, p.email, p.subscription_plan,
        CASE WHEN p.access_token IS NULL THEN NULL ELSE pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(p.access_token, 'UTF8')), 'hex') END,
        CASE WHEN p.refresh_token IS NULL THEN NULL ELSE pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(p.refresh_token, 'UTF8')), 'hex') END,
        CASE WHEN p.id_token IS NULL THEN NULL ELSE pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(p.id_token, 'UTF8')), 'hex') END,
        p.expires_at, p.last_refresh_at, p.health, p.last_error, p.created_at, p.updated_at
    )) h;
    IF (v_pcnt, v_c1, v_c2, v_c3) IS DISTINCT FROM (v_seal.providers_count, v_seal.providers_base_c1, v_seal.providers_base_c2, v_seal.providers_base_c3) THEN
        RAISE EXCEPTION 'Post-rollback cloud_providers digest mismatch against pre-upgrade seal';
    END IF;

    SELECT count(*)::bigint INTO v_acnt FROM agents;
    IF v_acnt IS DISTINCT FROM v_seal.agents_count THEN
        RAISE EXCEPTION 'Post-rollback agents row count mismatch against pre-upgrade seal';
    END IF;

    PERFORM pg_catalog.pg_stat_clear_snapshot();
    IF pg_catalog.pg_current_xact_id() IS DISTINCT FROM v_rb_xid
       OR v_xmin::text::numeric < v_rb_xid::text::numeric
       OR EXISTS (SELECT 1 FROM pg_catalog.pg_prepared_xacts)
       OR EXISTS (
           SELECT 1 FROM pg_catalog.pg_stat_activity a
           WHERE a.pid <> pg_catalog.pg_backend_pid()
             AND a.datname = pg_catalog.current_database()
       ) THEN
        RAISE EXCEPTION 'Isolation or XID invariant failed before rollback commit';
    END IF;
END
$rb_post_verify$;

DROP FUNCTION pg_temp.kodex_v33_pair_hash_row(JSONB);

-- Consume and remove the session-scoped rollback seal atomically with the rollback commit.
DO $rb_consume_seal$
DECLARE
    v_changed INTEGER;
    v_rb_xid XID8 := pg_catalog.current_setting('kodex_v33_pair.rollback_xid')::xid8;
BEGIN
    UPDATE pg_temp.kodex_v33_rollback_seal
    SET consumed = TRUE, consumed_at_xid = v_rb_xid
    WHERE id = 1 AND consumed IS FALSE;
    GET DIAGNOSTICS v_changed = ROW_COUNT;
    IF v_changed <> 1 THEN
        RAISE EXCEPTION 'Failed to consume session rollback seal';
    END IF;
END
$rb_consume_seal$;

DROP TABLE pg_temp.kodex_v33_rollback_seal RESTRICT;

COMMIT;
