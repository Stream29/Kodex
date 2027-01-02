-- ============================================================================
-- Kodex v0.24.0 Rolling Migration Shared Helper: _common.sql (PostgreSQL 17)
-- ============================================================================
-- Included via `\ir _common.sql` by expand.sql, rollback-expand.sql,
-- upgrade.sql (S0), rollback.sql (S0 reverse), and Part 2 scripts
-- (switch.sql, clean.sql, contract.sql).
--
-- Responsibilities:
--   1. Enforce `psql -X`, `ON_ERROR_STOP on`, `AUTOCOMMIT on`, `ON_ERROR_ROLLBACK off`,
--      and strictly reject `psql -1` / `--single-transaction` / outer `BEGIN`.
--   2. Bind required/optional `psql` variables into session GUCs (`kodex_v24.*`).
--   3. Preflight: primary only, exact DB identity, trusted schema namespace,
--      independent maintenance login with owner + FORCE RLS full visibility,
--      zero unresolved prepared transactions, zero legacy int8 lock holders,
--      and exclusive DBXYZ two-int4 session advisory lock:
--        (pg_catalog.hashtext('kodex.schema.init'), namespaceOid::oid::int4).
--   4. Install session-scoped `pg_temp` assertion & lock-release helpers
--      (zero persistent non-trigger functions added to target schema).
-- ============================================================================

\set ON_ERROR_STOP on
\set AUTOCOMMIT on
\set ON_ERROR_ROLLBACK off

-- ----------------------------------------------------------------------------
-- 0. Enforce AUTOCOMMIT (forbid psql -1 / --single-transaction / outer BEGIN)
-- ----------------------------------------------------------------------------
DO $v24_forbid_single_tx_probe$
BEGIN
    IF pg_catalog.txid_current_if_assigned() IS NOT NULL THEN
        RAISE EXCEPTION 'to-0-24-0 scripts require AUTOCOMMIT and MUST NOT run with psql -1 or an active transaction.';
    END IF;
    PERFORM pg_catalog.set_config('kodex_v24.outer_tx_probe', 'active', true);
END
$v24_forbid_single_tx_probe$;

DO $v24_forbid_single_tx_confirm$
BEGIN
    IF pg_catalog.current_setting('kodex_v24.outer_tx_probe', true) = 'active' THEN
        RAISE EXCEPTION 'Detected active outer transaction (psql -1 or BEGIN). Re-run with psql -X -v ON_ERROR_STOP=1 without -1.';
    END IF;
END
$v24_forbid_single_tx_confirm$;

-- ----------------------------------------------------------------------------
-- 1. Validate required/optional psql variables (no silent DB/schema guessing)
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
\if :{?operation_id}
\else
    DO $$ BEGIN RAISE EXCEPTION 'Missing required -v operation_id=...'; END $$;
\endif
\if :{?source_app_versions}
\else
    \set source_app_versions '0.23.11'
\endif
\if :{?lock_timeout}
\else
    \set lock_timeout '10s'
\endif
\if :{?statement_timeout}
\else
    \set statement_timeout '60s'
\endif
\if :{?batch_lock_timeout}
\else
    \set batch_lock_timeout '5s'
\endif
\if :{?batch_statement_timeout}
\else
    \set batch_statement_timeout '30s'
\endif
\if :{?batch_max_agents}
\else
    \set batch_max_agents '64'
\endif
\if :{?dirty_batch_limit}
\else
    \set dirty_batch_limit '256'
\endif
\if :{?batch_sleep_ms}
\else
    \set batch_sleep_ms '50'
\endif
\if :{?max_batches}
\else
    \set max_batches '50000'
\endif
\if :{?expand_max_bytes}
\else
    \set expand_max_bytes '10737418240'
\endif
\if :{?max_wall_seconds}
\else
    \set max_wall_seconds '86400'
\endif
\if :{?wait_writers_timeout_seconds}
\else
    \set wait_writers_timeout_seconds '120'
\endif
\if :{?max_root_patch_bytes}
\else
    \set max_root_patch_bytes '2097152'
\endif
\if :{?baseline_fn_digest}
\else
    \set baseline_fn_digest ''
\endif

SELECT pg_catalog.set_config('kodex_v24.expected_db', :'expected_db', false) AS _c1,
       pg_catalog.set_config('kodex_v24.schema', :'target_schema', false) AS _c2,
       pg_catalog.set_config('kodex_v24.app_role', :'app_role', false) AS _c3,
       pg_catalog.set_config('kodex_v24.ro_role', :'read_only_role', false) AS _c4,
       pg_catalog.set_config('kodex_v24.operation_id', :'operation_id', false) AS _c5,
       pg_catalog.set_config('kodex_v24.source_app_versions', :'source_app_versions', false) AS _c5b,
       pg_catalog.set_config('kodex_v24.lock_timeout', :'lock_timeout', false) AS _c6,
       pg_catalog.set_config('kodex_v24.statement_timeout', :'statement_timeout', false) AS _c7,
       pg_catalog.set_config('kodex_v24.batch_lock_timeout', :'batch_lock_timeout', false) AS _c8,
       pg_catalog.set_config('kodex_v24.batch_statement_timeout', :'batch_statement_timeout', false) AS _c9,
       pg_catalog.set_config('kodex_v24.batch_max_agents', :'batch_max_agents', false) AS _c10,
       pg_catalog.set_config('kodex_v24.dirty_batch_limit', :'dirty_batch_limit', false) AS _c11,
       pg_catalog.set_config('kodex_v24.batch_sleep_ms', :'batch_sleep_ms', false) AS _c12,
       pg_catalog.set_config('kodex_v24.max_batches', :'max_batches', false) AS _c13,
       pg_catalog.set_config('kodex_v24.expand_max_bytes', :'expand_max_bytes', false) AS _c13b,
       pg_catalog.set_config('kodex_v24.max_wall_seconds', :'max_wall_seconds', false) AS _c14,
       pg_catalog.set_config('kodex_v24.wait_writers_timeout_seconds', :'wait_writers_timeout_seconds', false) AS _c15,
       pg_catalog.set_config('kodex_v24.max_root_patch_bytes', :'max_root_patch_bytes', false) AS _c16,
       pg_catalog.set_config('kodex_v24.baseline_fn_digest', :'baseline_fn_digest', false) AS _c17,
       pg_catalog.set_config('kodex_v24.started_epoch', extract(epoch FROM pg_catalog.clock_timestamp())::bigint::text, false) AS _c18 \gset

-- ----------------------------------------------------------------------------
-- 2. Preflight & DBXYZ two-int4 session advisory lock acquisition
-- ----------------------------------------------------------------------------
DO $v24_preflight_and_lock$
DECLARE
    v_db TEXT := nullif(pg_catalog.current_setting('kodex_v24.expected_db', true), '');
    v_schema TEXT := nullif(pg_catalog.current_setting('kodex_v24.schema', true), '');
    v_app TEXT := nullif(pg_catalog.current_setting('kodex_v24.app_role', true), '');
    v_ro TEXT := nullif(pg_catalog.current_setting('kodex_v24.ro_role', true), '');
    v_op_id TEXT := nullif(pg_catalog.current_setting('kodex_v24.operation_id', true), '');
    v_src_vers TEXT[] := pg_catalog.string_to_array(pg_catalog.current_setting('kodex_v24.source_app_versions'), ',');
    v_src_vers_norm TEXT[];
    v_ver TEXT;
    v_maint_user TEXT := session_user;
    v_db_oid OID;
    v_ns OID;
    v_ns_owner OID;
    v_owner_oid OID;
    v_app_oid OID;
    v_ro_oid OID;
    v_sv_oid OID;
    v_sv_owner OID;
    v_cur_super BOOLEAN;
    v_cur_bypassrls BOOLEAN;
    v_lock_k1 INTEGER := pg_catalog.hashtext('kodex.schema.init');
    v_lock_k2 INTEGER;
    v_rls_tbl TEXT;
    v_tbl_oid OID;
    v_tbl_owner OID;
    v_prepared BIGINT;
    v_srv_num INTEGER := pg_catalog.current_setting('server_version_num')::integer;
BEGIN
    SET LOCAL search_path = pg_catalog, pg_temp;

    IF v_srv_num < 170000 OR v_srv_num >= 180000 THEN
        RAISE EXCEPTION 'to-0-24-0 requires PostgreSQL 17 (actual server_version_num=%).', v_srv_num;
    END IF;
    IF pg_catalog.pg_is_in_recovery() THEN
        RAISE EXCEPTION 'Target PostgreSQL instance is in recovery (standby); primary required.';
    END IF;
    IF pg_catalog.current_database() IS DISTINCT FROM v_db THEN
        RAISE EXCEPTION 'Connected database "%" does not match expected_db "%".', pg_catalog.current_database(), v_db;
    END IF;
    IF pg_catalog.current_setting('standard_conforming_strings') IS DISTINCT FROM 'on' THEN
        RAISE EXCEPTION 'Requires standard_conforming_strings = on.';
    END IF;
    IF pg_catalog.current_setting('default_transaction_read_only') IS DISTINCT FROM 'off' THEN
        RAISE EXCEPTION 'Requires default_transaction_read_only = off.';
    END IF;
    IF pg_catalog.current_setting('default_transaction_isolation') IS DISTINCT FROM 'read committed' THEN
        RAISE EXCEPTION 'Requires default_transaction_isolation = read committed.';
    END IF;
    IF v_schema IS NULL OR pg_catalog.btrim(v_schema) = '' OR v_schema LIKE 'pg\_%' OR v_schema = 'information_schema' THEN
        RAISE EXCEPTION 'Invalid target_schema "%".', v_schema;
    END IF;

    IF v_op_id IS NULL OR v_op_id = 'unset' OR v_op_id !~ '^[A-Za-z0-9._:-]{1,128}$' THEN
        RAISE EXCEPTION 'Invalid or unset operation_id "%"; signed operation_id required.', coalesce(v_op_id, '<null>');
    END IF;
    IF coalesce(pg_catalog.array_length(v_src_vers, 1), 0) = 0 THEN
        RAISE EXCEPTION 'source_app_versions must be a non-empty CSV semver list.';
    END IF;
    FOREACH v_ver IN ARRAY v_src_vers LOOP
        IF v_ver !~ '^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$' THEN
            RAISE EXCEPTION 'Invalid semver token "%" in source_app_versions.', v_ver;
        END IF;
    END LOOP;
    SELECT pg_catalog.array_agg(
        d.v
        ORDER BY (pg_catalog.string_to_array(d.v, '.'))[1]::integer,
                 (pg_catalog.string_to_array(d.v, '.'))[2]::integer,
                 (pg_catalog.string_to_array(d.v, '.'))[3]::integer
    )
    INTO v_src_vers_norm
    FROM (SELECT DISTINCT u.v FROM pg_catalog.unnest(v_src_vers) AS u(v)) AS d;
    IF pg_catalog.array_length(v_src_vers_norm, 1) IS DISTINCT FROM pg_catalog.array_length(v_src_vers, 1) THEN
        RAISE EXCEPTION 'source_app_versions must not contain duplicate entries (%).', v_src_vers;
    END IF;
    -- P1-04/P1-07: exact closed source version set for this legacy33 -> 0.24.0 edge (matches Kotlin contract).
    IF v_src_vers_norm IS DISTINCT FROM ARRAY['0.23.11']::text[] THEN
        RAISE EXCEPTION 'source_app_versions must equal exact closed edge set {0.23.11} (got %).', v_src_vers_norm;
    END IF;
    PERFORM pg_catalog.set_config('kodex_v24.source_app_versions', pg_catalog.array_to_string(v_src_vers_norm, ','), false);

    -- Validate signed numeric runtime knobs early (P2-03 hard bounds).
    IF pg_catalog.current_setting('kodex_v24.batch_max_agents')::integer NOT BETWEEN 1 AND 256
       OR pg_catalog.current_setting('kodex_v24.dirty_batch_limit')::integer NOT BETWEEN 1 AND 2048
       OR pg_catalog.current_setting('kodex_v24.batch_sleep_ms')::integer NOT BETWEEN 0 AND 10000
       OR pg_catalog.current_setting('kodex_v24.max_batches')::integer NOT BETWEEN 1 AND 500000
       OR pg_catalog.current_setting('kodex_v24.expand_max_bytes')::bigint NOT BETWEEN 65536 AND 107374182400
       OR pg_catalog.current_setting('kodex_v24.max_wall_seconds')::integer NOT BETWEEN 10 AND 86400
       OR pg_catalog.current_setting('kodex_v24.wait_writers_timeout_seconds')::integer NOT BETWEEN 1 AND 3600
       OR pg_catalog.current_setting('kodex_v24.max_root_patch_bytes')::bigint NOT BETWEEN 65536 AND 2097152 THEN
        RAISE EXCEPTION 'Out-of-range numeric migration parameter in kodex_v24.*';
    END IF;

    -- Require independent maintenance login (current_user = session_user, distinct from app/ro).
    IF current_user IS DISTINCT FROM v_maint_user THEN
        RAISE EXCEPTION 'to-0-24-0 requires current_user = session_user (current=%, session=%).', current_user, v_maint_user;
    END IF;
    IF v_maint_user = v_app OR v_maint_user = 'kodex_sql_ro'
       OR (v_ro IS NOT NULL AND v_maint_user = v_ro) THEN
        RAISE EXCEPTION 'to-0-24-0 requires an independent maintenance login distinct from app/ro roles (session_user=%).', v_maint_user;
    END IF;

    SELECT d.oid INTO STRICT v_db_oid FROM pg_catalog.pg_database d WHERE d.datname = v_db;
    SELECT n.oid, n.nspowner INTO v_ns, v_ns_owner FROM pg_catalog.pg_namespace n WHERE n.nspname = v_schema;
    IF v_ns IS NULL THEN
        RAISE EXCEPTION 'Target schema "%" does not exist.', v_schema;
    END IF;

    -- Trusted schema namespace check (mirrors TrustedSchemaNamespace.kt).
    IF pg_catalog.has_schema_privilege('public', v_ns, 'CREATE')
       OR EXISTS (
           SELECT 1
           FROM pg_catalog.pg_namespace n
           CROSS JOIN LATERAL pg_catalog.aclexplode(
               coalesce(n.nspacl, pg_catalog.acldefault('n'::pg_catalog."char", n.nspowner))
           ) AS a
           LEFT JOIN pg_catalog.pg_roles r ON r.oid = a.grantee
           WHERE n.oid = v_ns
             AND a.privilege_type = 'CREATE'
             AND (a.grantee = 0::pg_catalog.oid OR r.oid IS NULL
                  OR (NOT r.rolsuper AND NOT pg_catalog.pg_has_role(r.oid, n.nspowner, 'USAGE')))
       ) THEN
        RAISE EXCEPTION 'Untrusted schema namespace "%" (oid=%).', v_schema, v_ns;
    END IF;

    -- Independent maintenance login & role validation.
    SELECT r.oid, r.rolsuper, r.rolbypassrls
    INTO STRICT v_owner_oid, v_cur_super, v_cur_bypassrls
    FROM pg_catalog.pg_roles r
    WHERE r.rolname = current_user;

    IF v_app IS NULL THEN
        RAISE EXCEPTION 'Missing app_role.';
    END IF;
    SELECT r.oid INTO v_app_oid FROM pg_catalog.pg_roles r WHERE r.rolname = v_app;
    IF v_app_oid IS NULL THEN
        RAISE EXCEPTION 'Configured app_role "%" does not exist.', v_app;
    END IF;
    IF v_app = 'kodex_sql_ro' THEN
        RAISE EXCEPTION 'app_role must not be kodex_sql_ro.';
    END IF;
    IF v_ro IS NOT NULL THEN
        SELECT r.oid INTO v_ro_oid FROM pg_catalog.pg_roles r WHERE r.rolname = v_ro;
        IF v_ro_oid IS NULL THEN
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
        RAISE EXCEPTION 'Missing %.schema_version.', v_schema;
    END IF;
    IF NOT (v_cur_super OR pg_catalog.pg_has_role(v_owner_oid, v_sv_owner, 'USAGE')) THEN
        RAISE EXCEPTION 'Maintenance role "%" lacks ownership authority on %.schema_version.', current_user, v_schema;
    END IF;
    IF NOT (v_cur_super OR pg_catalog.pg_has_role(v_owner_oid, v_ns_owner, 'USAGE')) THEN
        RAISE EXCEPTION 'Maintenance role "%" lacks ownership authority on schema "%".', current_user, v_schema;
    END IF;

    -- Verify owner authority + full visibility across FORCE RLS tables (agents, agent_commits, schedules, acp_client_configs).
    FOREACH v_rls_tbl IN ARRAY ARRAY['agents', 'agent_commits', 'schedules', 'acp_client_configs'] LOOP
        SELECT c.oid, c.relowner INTO v_tbl_oid, v_tbl_owner
        FROM pg_catalog.pg_class c
        WHERE c.relnamespace = v_ns AND c.relname = v_rls_tbl AND c.relkind = 'r' AND c.relpersistence = 'p';
        IF v_tbl_oid IS NULL THEN
            RAISE EXCEPTION 'Missing required core table %.%.', v_schema, v_rls_tbl;
        END IF;
        IF NOT (v_cur_super OR pg_catalog.pg_has_role(v_owner_oid, v_tbl_owner, 'USAGE')) THEN
            RAISE EXCEPTION 'Maintenance role "%" lacks ownership authority on %.%.', current_user, v_schema, v_rls_tbl;
        END IF;
        IF NOT (v_cur_super OR v_cur_bypassrls OR pg_catalog.has_table_privilege(v_owner_oid, v_tbl_oid, 'INSERT')) THEN
            RAISE EXCEPTION 'Maintenance role "%" lacks FORCE RLS full visibility on %.%.', current_user, v_schema, v_rls_tbl;
        END IF;
    END LOOP;

    -- Reject unresolved 2PC prepared transactions on target database.
    SELECT count(*) INTO v_prepared FROM pg_catalog.pg_prepared_xacts WHERE database = v_db;
    IF v_prepared <> 0 THEN
        RAISE EXCEPTION 'Found % unresolved prepared transaction(s) in database "%"; reconcile first.', v_prepared, v_db;
    END IF;

    -- Reject active legacy int8 migration lock holder (tag 0x4B445835 / "KDX5" = 1262770229,
    -- objsubid = 1, classid = high 32 bits, objid = low 32 bits = namespace OID) on this DB.
    IF EXISTS (
        SELECT 1
        FROM pg_catalog.pg_locks l
        WHERE l.locktype = 'advisory'
          AND l.database = v_db_oid
          AND l.objsubid = 1
          AND l.classid = 1262770229::pg_catalog.oid
          AND l.objid = v_ns
    ) THEN
        RAISE EXCEPTION 'Retire legacy int8 migration lock holder (KDX5, ns_oid=%) before running to-0-24-0.', v_ns;
    END IF;

    -- Acquire exclusive session-level DBXYZ two-int4 advisory lock across all segments.
    v_lock_k2 := v_ns::pg_catalog.int4;
    IF NOT pg_catalog.pg_try_advisory_lock(v_lock_k1, v_lock_k2) THEN
        RAISE EXCEPTION 'Could not acquire session advisory lock (%, %) on schema "%" (oid=%); another maintenance/migrate process is active.',
            v_lock_k1, v_lock_k2, v_schema, v_ns;
    END IF;

    PERFORM pg_catalog.set_config('kodex_v24.db_oid', v_db_oid::text, false);
    PERFORM pg_catalog.set_config('kodex_v24.ns_oid', v_ns::text, false);
    PERFORM pg_catalog.set_config('kodex_v24.owner_oid', v_owner_oid::text, false);
    PERFORM pg_catalog.set_config('kodex_v24.maint_user', v_maint_user, false);
    PERFORM pg_catalog.set_config('kodex_v24.app_oid', v_app_oid::text, false);
    PERFORM pg_catalog.set_config('kodex_v24.ro_oid', coalesce(v_ro_oid::text, ''), false);
    PERFORM pg_catalog.set_config('kodex_v24.lock_k1', v_lock_k1::text, false);
    PERFORM pg_catalog.set_config('kodex_v24.lock_k2', v_lock_k2::text, false);
END
$v24_preflight_and_lock$;

-- ----------------------------------------------------------------------------
-- 3. Session-scoped pg_temp assertion & lock helpers (never pollute target schema)
-- ----------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION pg_temp.kodex_v24_assert_version33(p_schema TEXT, p_ns OID)
RETURNS VOID
LANGUAGE plpgsql
SET search_path = pg_catalog, pg_temp
AS $fn$
DECLARE
    v_sv_oid OID;
    v_cols TEXT[];
    v_tot BIGINT;
    v_ok BIGINT;
BEGIN
    SELECT c.oid INTO v_sv_oid
    FROM pg_catalog.pg_class c
    WHERE c.relnamespace = p_ns AND c.relname = 'schema_version' AND c.relkind = 'r' AND c.relpersistence = 'p';
    IF v_sv_oid IS NULL THEN
        RAISE EXCEPTION 'Missing %.schema_version table.', p_schema;
    END IF;

    SELECT pg_catalog.array_agg(a.attname::text || ':' || t.typname::text ORDER BY a.attnum)
    INTO v_cols
    FROM pg_catalog.pg_attribute a
    JOIN pg_catalog.pg_type t ON t.oid = a.atttypid
    WHERE a.attrelid = v_sv_oid AND a.attnum > 0 AND NOT a.attisdropped;
    IF v_cols IS DISTINCT FROM ARRAY['singleton:bool', 'version:int4']::text[] THEN
        RAISE EXCEPTION '%.schema_version layout is not exact legacy33 (actual=%).', p_schema, v_cols;
    END IF;

    EXECUTE pg_catalog.format(
        'SELECT count(*)::bigint, count(*) FILTER (WHERE singleton IS TRUE AND version = 33)::bigint FROM %I.schema_version',
        p_schema
    ) INTO v_tot, v_ok;
    IF v_tot <> 1 OR v_ok <> 1 THEN
        RAISE EXCEPTION '%.schema_version must contain exactly 1 row (singleton=true, version=33); found total=%, matching=%.',
            p_schema, v_tot, v_ok;
    END IF;
END
$fn$;

CREATE OR REPLACE FUNCTION pg_temp.kodex_v24_assert_source_core(p_schema TEXT, p_ns OID)
RETURNS TABLE (
    pos_prosrc_sha256 TEXT,
    has_subagent_directory BOOLEAN,
    baseline_fn_digest TEXT
)
LANGUAGE plpgsql
SET search_path = pg_catalog, pg_temp
AS $fn$
DECLARE
    v_missing TEXT;
    v_pos_sha TEXT;
    v_fr_sha TEXT;
    v_pub_sha TEXT;
    v_sub_tbl BOOLEAN;
    v_sub_fns INTEGER;
    v_sub_idx INTEGER;
    v_sub_trg INTEGER;
    v_ag_oid OID;
    v_cm_oid OID;
    v_digest TEXT;
    v_exp_digest TEXT := nullif(pg_catalog.current_setting('kodex_v24.baseline_fn_digest', true), '');
BEGIN
    SELECT req.nm INTO v_missing
    FROM (VALUES
        ('schema_version', 'r'), ('tenants', 'r'), ('users', 'r'), ('agents', 'r'),
        ('agent_commits', 'r'), ('agent_frozen_outcomes', 'r'), ('agent_compact_receipts', 'r'),
        ('pending_events', 'r'), ('pg_wakeup_outbox', 'r'), ('schedules', 'r'),
        ('scheduled_jobs', 'r'), ('acp_client_configs', 'r'), ('catalog_owner_revision', 'r'),
        ('cloud_backend_metadata', 'r'), ('cloud_system_policy', 'r'), ('cloud_admin_audit_logs', 'r'),
        ('session_catalog_view', 'v'), ('agent_timeline_preview_view', 'v')
    ) AS req(nm, rk)
    WHERE NOT EXISTS (
        SELECT 1 FROM pg_catalog.pg_class c
        WHERE c.relnamespace = p_ns AND c.relname = req.nm AND c.relkind = req.rk AND c.relpersistence = 'p'
    )
    LIMIT 1;
    IF v_missing IS NOT NULL THEN
        RAISE EXCEPTION 'Missing required PG33 relation %.%.', p_schema, v_missing;
    END IF;

    SELECT max(c.oid) FILTER (WHERE c.relname = 'agents'),
           max(c.oid) FILTER (WHERE c.relname = 'agent_commits')
    INTO v_ag_oid, v_cm_oid
    FROM pg_catalog.pg_class c
    WHERE c.relnamespace = p_ns AND c.relname IN ('agents', 'agent_commits') AND c.relkind = 'r';

    -- Legacy PG33 columns must still be intact before S1.
    IF NOT EXISTS (
        SELECT 1 FROM pg_catalog.pg_attribute a
        WHERE a.attrelid = v_ag_oid AND a.attname = 'turn_open' AND NOT a.attisdropped AND a.attnotnull
    ) OR NOT EXISTS (
        SELECT 1 FROM pg_catalog.pg_attribute a
        WHERE a.attrelid = v_ag_oid AND a.attname = 'catalog_frontier' AND NOT a.attisdropped
    ) THEN
        RAISE EXCEPTION '%.agents is missing legacy PG33 columns turn_open/catalog_frontier.', p_schema;
    END IF;

    -- Verify legacy core history functions (exact PG33 hashes).
    SELECT pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(pg_catalog.replace(p.prosrc, E'\r\n', E'\n'), 'UTF8')), 'hex')
    INTO v_pos_sha
    FROM pg_catalog.pg_proc p
    WHERE p.pronamespace = p_ns AND p.proname = 'agent_history_position'
      AND pg_catalog.pg_get_function_identity_arguments(p.oid) = 'target integer, through_index bigint';
    IF v_pos_sha IS NULL OR v_pos_sha NOT IN (
        'ead3eaf0cc7fd7bdf53dca1ae7f6667f5da0d72021dc66480c9a68b04d3c26b0',
        '41a89af549531f6576dc68387bad3f130fe282e2ba3ab1ce6342869804fad52b'
    ) THEN
        RAISE EXCEPTION '%.agent_history_position does not match legacy PG33 body hash (actual=%).', p_schema, coalesce(v_pos_sha, '<missing>');
    END IF;

    SELECT pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(pg_catalog.replace(p.prosrc, E'\r\n', E'\n'), 'UTF8')), 'hex')
    INTO v_fr_sha
    FROM pg_catalog.pg_proc p
    WHERE p.pronamespace = p_ns AND p.proname = 'agent_history_frontier'
      AND pg_catalog.pg_get_function_identity_arguments(p.oid) = 'target integer, through_index bigint';
    IF v_fr_sha IS DISTINCT FROM '681f51427054900dfb59ae687c01b066608e4cbc04065994d65fdd375c2b593c' THEN
        RAISE EXCEPTION '%.agent_history_frontier hash mismatch (actual=%).', p_schema, coalesce(v_fr_sha, '<missing>');
    END IF;

    SELECT pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(pg_catalog.replace(p.prosrc, E'\r\n', E'\n'), 'UTF8')), 'hex')
    INTO v_pub_sha
    FROM pg_catalog.pg_proc p
    WHERE p.pronamespace = p_ns AND p.proname = 'is_public_agent_commit'
      AND pg_catalog.pg_get_function_identity_arguments(p.oid) = 'k text, j jsonb';
    IF v_pub_sha IS DISTINCT FROM '1501a866aedcb0471fbcd36a43340b8339f50d52dbe358e118dcb381475540e4' THEN
        RAISE EXCEPTION '%.is_public_agent_commit hash mismatch (actual=%).', p_schema, coalesce(v_pub_sha, '<missing>');
    END IF;

    -- Optional subagent_directory must be all-or-nothing.
    v_sub_tbl := EXISTS (
        SELECT 1 FROM pg_catalog.pg_class c
        WHERE c.relnamespace = p_ns AND c.relname = 'subagent_directory' AND c.relkind = 'r'
    );
    SELECT count(*)::integer INTO v_sub_fns
    FROM pg_catalog.pg_proc p
    WHERE p.pronamespace = p_ns AND p.proname IN ('subagent_head', 'subagent_membership_changed', 'subagent_history_changed');
    SELECT count(*)::integer INTO v_sub_idx
    FROM pg_catalog.pg_class c
    WHERE c.relnamespace = p_ns AND c.relkind = 'i' AND c.relname IN ('idx_subagent_waiting', 'idx_subagent_history');
    SELECT count(*)::integer INTO v_sub_trg
    FROM pg_catalog.pg_trigger t
    WHERE NOT t.tgisinternal AND (
        (t.tgrelid = v_ag_oid AND t.tgname IN ('subagent_added', 'subagent_removed', 'subagent_moved'))
        OR (t.tgrelid = v_cm_oid AND t.tgname IN ('subagent_appended', 'subagent_reverted', 'subagent_rewritten', 'subagent_reassigned', 'subagent_history_cleared'))
    );
    IF (v_sub_tbl AND (v_sub_fns <> 3 OR v_sub_idx <> 2 OR v_sub_trg <> 8))
       OR (NOT v_sub_tbl AND (v_sub_fns <> 0 OR v_sub_idx <> 0 OR v_sub_trg <> 0)) THEN
        RAISE EXCEPTION 'Partial optional subagent_directory state in % (tbl=%, fns=%, idx=%, trg=%).',
            p_schema, v_sub_tbl, v_sub_fns, v_sub_idx, v_sub_trg;
    END IF;

    -- Mandatory signed baseline digest over PG33 source functions ONLY (P1-04):
    -- explicitly excludes signed Expand capture functions (kodex_expand_*) and
    -- signed S0 0-arg projection initializers so E, rollback-expand, S0, S0-rollback,
    -- and S1 all verify the exact same immutable PG33 baseline function set.
    IF v_exp_digest IS NULL OR v_exp_digest !~ '^[0-9a-f]{64}$' THEN
        RAISE EXCEPTION 'Missing or invalid required -v baseline_fn_digest (64-char lowercase hex SHA-256 of PG33 source function baseline).';
    END IF;
    IF EXISTS (
        SELECT 1 FROM pg_catalog.pg_proc p
        WHERE p.pronamespace = p_ns
          AND (
              pg_catalog.starts_with(p.proname, 'kodex_v24_')
              OR (p.proname IN ('init_tenant_projection_lane', 'init_user_projection_lanes') AND p.pronargs <> 0)
          )
    ) THEN
        RAISE EXCEPTION 'Unexpected pre-S1 function or overloaded S0 initializer in schema "%".', p_schema;
    END IF;

    SELECT pg_catalog.encode(
        pg_catalog.sha256(
            pg_catalog.convert_to(
                coalesce(
                    pg_catalog.string_agg(
                        p.proname || '(' || pg_catalog.pg_get_function_identity_arguments(p.oid) || ')|'
                        || p.proowner::text || '|' || p.prosecdef::text || '|'
                        || coalesce(pg_catalog.array_to_string(p.proconfig, ','), '') || '|'
                        || pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(pg_catalog.replace(p.prosrc, E'\r\n', E'\n'), 'UTF8')), 'hex'),
                        E'\n' ORDER BY p.proname, pg_catalog.pg_get_function_identity_arguments(p.oid), p.oid
                    ),
                    ''
                ),
                'UTF8'
            )
        ),
        'hex'
    )
    INTO v_digest
    FROM pg_catalog.pg_proc p
    WHERE p.pronamespace = p_ns
      AND NOT pg_catalog.starts_with(p.proname, 'kodex_expand_')
      AND NOT (p.proname IN ('init_tenant_projection_lane', 'init_user_projection_lanes') AND p.pronargs = 0);

    IF v_digest IS DISTINCT FROM v_exp_digest THEN
        RAISE EXCEPTION 'Baseline PG33 source function digest mismatch in % (expected=%, actual=%).',
            p_schema, v_exp_digest, v_digest;
    END IF;

    RETURN QUERY SELECT v_pos_sha, v_sub_tbl, v_digest;
END
$fn$;

CREATE OR REPLACE FUNCTION pg_temp.kodex_v24_assert_isolation(p_db TEXT)
RETURNS VOID
LANGUAGE plpgsql
SET search_path = pg_catalog, pg_temp
AS $fn$
DECLARE
    v_other_cnt BIGINT;
    v_other_sample TEXT;
    v_prep BIGINT;
BEGIN
    PERFORM pg_catalog.pg_stat_clear_snapshot();
    SELECT count(*)::bigint
    INTO v_prep
    FROM pg_catalog.pg_prepared_xacts
    WHERE database = p_db;
    IF v_prep <> 0 THEN
        RAISE EXCEPTION 'Isolation check failed: % prepared transaction(s) in database "%".', v_prep, p_db;
    END IF;

    SELECT count(*)::bigint,
           min(a.pid::text || ':' || coalesce(a.usename, '?') || ':' || coalesce(a.application_name, '') || ':' || coalesce(a.state, '?'))
    INTO v_other_cnt, v_other_sample
    FROM pg_catalog.pg_stat_activity a
    WHERE a.datname = p_db
      AND a.pid <> pg_catalog.pg_backend_pid()
      AND coalesce(a.backend_type, 'client backend') IN ('client backend', 'parallel worker');
    IF v_other_cnt <> 0 THEN
        RAISE EXCEPTION 'Isolation check failed: % other active session(s) connected to database "%" (sample=%).',
            v_other_cnt, p_db, v_other_sample;
    END IF;
END
$fn$;

CREATE OR REPLACE FUNCTION pg_temp.kodex_v24_assert_s0_absent(p_schema TEXT, p_ns OID)
RETURNS VOID
LANGUAGE plpgsql
SET search_path = pg_catalog, pg_temp
AS $fn$
DECLARE
    v_found TEXT;
BEGIN
    SELECT coalesce(
        (SELECT 'rel:' || c.relname FROM pg_catalog.pg_class c
         WHERE c.relnamespace = p_ns AND c.relname IN (
             'agent_acp_session_cursors', 'projection_lane', 'projection_change', 'idx_projection_lane_tenant_owner'
         ) ORDER BY c.relname LIMIT 1),
        (SELECT 'fn:' || p.proname FROM pg_catalog.pg_proc p
         WHERE p.pronamespace = p_ns AND p.proname IN (
             'init_tenant_projection_lane', 'init_user_projection_lanes'
         ) ORDER BY p.proname LIMIT 1),
        (SELECT 'trg:' || t.tgname FROM pg_catalog.pg_trigger t
         JOIN pg_catalog.pg_class c ON c.oid = t.tgrelid
         WHERE c.relnamespace = p_ns AND NOT t.tgisinternal
           AND t.tgname IN ('tenants_init_projection_lane', 'users_init_projection_lanes')
         ORDER BY t.tgname LIMIT 1)
    ) INTO v_found;
    IF v_found IS NOT NULL THEN
        RAISE EXCEPTION 'Unexpected S0 object "%" present in schema "%".', v_found, p_schema;
    END IF;
END
$fn$;

CREATE OR REPLACE FUNCTION pg_temp.kodex_v24_assert_s1_absent(p_schema TEXT, p_ns OID)
RETURNS VOID
LANGUAGE plpgsql
SET search_path = pg_catalog, pg_temp
AS $fn$
DECLARE
    v_ag_oid OID := (SELECT c.oid FROM pg_catalog.pg_class c WHERE c.relnamespace = p_ns AND c.relname = 'agents');
    v_found TEXT;
BEGIN
    SELECT coalesce(
        (SELECT 'idx:' || c.relname FROM pg_catalog.pg_class c
         WHERE c.relnamespace = p_ns AND c.relkind IN ('i', 'I')
           AND c.relname IN (
               'idx_agents_turn_non_parked', 'idx_agents_cancelling_handoff',
               'idx_agents_roots_owner_updated', 'idx_agents_roots_owner_unarchived_updated',
               'idx_agents_roots_owner_env_cwd_updated', 'idx_agents_roots_owner_env_cwd_unarchived_updated',
               'idx_agents_subagent_await', 'idx_agents_subagent_history'
           ) ORDER BY c.relname LIMIT 1),
        (SELECT 'con:' || k.conname FROM pg_catalog.pg_constraint k
         WHERE k.conrelid = v_ag_oid AND k.conname IN (
             'agents_turn_status_check', 'agents_durable_phase_check', 'agents_head_commit_index_check',
             'agents_durable_version_check', 'agents_child_count_check', 'agents_root_agent_id_check'
         ) ORDER BY k.conname LIMIT 1),
        (SELECT 'r8_schema:' || n.nspname FROM pg_catalog.pg_namespace n
         WHERE n.nspname IN (p_schema || '_v24_app', p_schema || '_v24_ro')
         ORDER BY n.nspname LIMIT 1)
    ) INTO v_found;
    IF v_found IS NOT NULL THEN
        RAISE EXCEPTION 'S1 cutover artifact "%" already present in/for schema "%"; cannot treat as pre-S1 state.', v_found, p_schema;
    END IF;
END
$fn$;

CREATE OR REPLACE FUNCTION pg_temp.kodex_v24_release_lock()
RETURNS BOOLEAN
LANGUAGE plpgsql
SET search_path = pg_catalog, pg_temp
AS $fn$
DECLARE
    v_k1 INTEGER := pg_catalog.current_setting('kodex_v24.lock_k1')::integer;
    v_k2 INTEGER := pg_catalog.current_setting('kodex_v24.lock_k2')::integer;
    v_ok BOOLEAN;
BEGIN
    v_ok := pg_catalog.pg_advisory_unlock(v_k1, v_k2);
    IF NOT v_ok THEN
        RAISE EXCEPTION 'Expected active session advisory lock (%, %) on unlock.', v_k1, v_k2;
    END IF;
    RETURN v_ok;
END
$fn$;

CREATE OR REPLACE FUNCTION pg_temp.kodex_v24_row_shape_check_def()
RETURNS TEXT
LANGUAGE sql
IMMUTABLE
SET search_path = pg_catalog, pg_temp
AS $fn$
    SELECT 'CHECK ((((commit_type <> ''CompactionPoint''::text) OR ((((payload ->> ''type''::text) = ''CompactionPoint.Window''::text) AND (jsonb_typeof((payload -> ''retained_items''::text)) = ''array''::text) AND (jsonb_typeof((payload -> ''active''::text)) = ''array''::text) AND (jsonb_typeof((payload -> ''window_state''::text)) = ''object''::text) AND ((payload #> ''{window_state,v}''::text[]) = ''1''::jsonb) AND (((payload -> ''window_state''::text) ? ''acp''::text) = false) AND (((payload ? ''artifact''::text) = false) OR (jsonb_typeof((payload -> ''artifact''::text)) = ''null''::text) OR ((jsonb_typeof((payload -> ''artifact''::text)) = ''object''::text) AND ((payload #>> ''{artifact,type}''::text[]) = ANY (ARRAY[''Native''::text, ''Summary''::text, ''Handoff''::text]))))) IS TRUE)) AND ((commit_type <> ''Continuation''::text) OR (((((payload ->> ''type''::text) = ''Continuation.Gemini''::text) AND (jsonb_typeof((payload -> ''interactionId''::text)) = ''string''::text) AND (jsonb_typeof((payload -> ''scope''::text)) = ''string''::text) AND (jsonb_typeof((payload -> ''historyDigest''::text)) = ''string''::text)) OR (((payload ->> ''type''::text) = ''Continuation.Invalid''::text) AND ((payload ? ''historyUpperBound''::text) = false))) IS TRUE)) AND ((commit_type <> ALL (ARRAY[''Log.ProviderRequest''::text, ''Log.Other''::text])) OR ((((payload ->> ''type''::text) IS NOT NULL) AND (((payload ->> ''type''::text) <> ALL (ARRAY[''Log.ProviderRequest.Response''::text, ''Log.Other.ResponsesObservation''::text])) OR ((((payload #>> ''{diagnostics,responses,outcome}''::text[]) IS NULL) OR ((payload #>> ''{diagnostics,responses,outcome}''::text[]) <> ALL (ARRAY[''DispatchPending''::text, ''OutcomeUnconfirmed''::text, ''TransientFailure''::text, ''Gemini:DispatchPending''::text, ''Gemini:TransientFailure''::text, ''Gemini:OutcomeUnconfirmed''::text]))) AND (((payload #>> ''{diagnostics,responses,reason}''::text[]) IS NULL) OR ((starts_with((payload #>> ''{diagnostics,responses,reason}''::text[]), ''D2:''::text) = false) AND ((payload #>> ''{diagnostics,responses,reason}''::text[]) <> ALL (ARRAY[''Gemini:store=false''::text, ''Gemini:store=true''::text])))) AND (((payload ->> ''type''::text) <> ''Log.Other.ResponsesObservation''::text) OR ((jsonb_typeof((payload -> ''diagnostics''::text)) = ''object''::text) AND ((((payload #> ''{diagnostics,responses}''::text[]) IS NOT NULL) AND (jsonb_typeof((payload #> ''{diagnostics,responses}''::text[])) = ''object''::text)) OR (((payload #> ''{diagnostics,turn_id}''::text[]) IS NOT NULL) AND (jsonb_typeof((payload #> ''{diagnostics,turn_id}''::text[])) <> ''null''::text)) OR (((payload #> ''{diagnostics,window_id}''::text[]) IS NOT NULL) AND (jsonb_typeof((payload #> ''{diagnostics,window_id}''::text[])) <> ''null''::text)) OR (((payload #> ''{diagnostics,requested_model}''::text[]) IS NOT NULL) AND (jsonb_typeof((payload #> ''{diagnostics,requested_model}''::text[])) <> ''null''::text)) OR (((payload #> ''{diagnostics,requested_reasoning_effort}''::text[]) IS NOT NULL) AND (jsonb_typeof((payload #> ''{diagnostics,requested_reasoning_effort}''::text[])) <> ''null''::text)) OR (((payload #> ''{diagnostics,requested_service_tier}''::text[]) IS NOT NULL) AND (jsonb_typeof((payload #> ''{diagnostics,requested_service_tier}''::text[])) <> ''null''::text)) OR (((payload #> ''{diagnostics,response_id}''::text[]) IS NOT NULL) AND (jsonb_typeof((payload #> ''{diagnostics,response_id}''::text[])) <> ''null''::text)) OR (((payload #> ''{diagnostics,request_id}''::text[]) IS NOT NULL) AND (jsonb_typeof((payload #> ''{diagnostics,request_id}''::text[])) <> ''null''::text)) OR (((payload #> ''{diagnostics,model}''::text[]) IS NOT NULL) AND (jsonb_typeof((payload #> ''{diagnostics,model}''::text[])) <> ''null''::text)) OR (((payload #> ''{diagnostics,service_tier}''::text[]) IS NOT NULL) AND (jsonb_typeof((payload #> ''{diagnostics,service_tier}''::text[])) <> ''null''::text)) OR (((payload #> ''{diagnostics,turn_state_sent}''::text[]) IS NOT NULL) AND (jsonb_typeof((payload #> ''{diagnostics,turn_state_sent}''::text[])) <> ''null''::text)) OR (((payload #> ''{diagnostics,turn_state_received}''::text[]) IS NOT NULL) AND (jsonb_typeof((payload #> ''{diagnostics,turn_state_received}''::text[])) <> ''null''::text)) OR (((payload #> ''{diagnostics,turn_state_adopted}''::text[]) IS NOT NULL) AND (jsonb_typeof((payload #> ''{diagnostics,turn_state_adopted}''::text[])) <> ''null''::text)) OR (((payload #> ''{diagnostics,reasoning_removals}''::text[]) IS NOT NULL) AND (jsonb_typeof((payload #> ''{diagnostics,reasoning_removals}''::text[])) <> ''null''::text)))))))) IS TRUE)) AND ((commit_type <> ''Log.Other''::text) OR ((((payload ->> ''type''::text) IS NOT NULL) AND (((payload ->> ''type''::text) <> ''Log.Other.Retry''::text) OR ((jsonb_typeof((payload -> ''attempt''::text)) = ''number''::text) AND ((payload ->> ''attempt''::text) ~ ''^[1-9][0-9]{0,9}$''::text) AND (jsonb_typeof((payload -> ''message''::text)) = ''string''::text) AND ((payload ? ''recovery_scope''::text) = false)))) IS TRUE))))'::text;
$fn$;

-- Strict positive proof that a Log.Other.ResponsesObservation carries ZERO independent
-- information across ALL 14 TokenCountDiagnostics fields, ALL 7 ResponsesRequestDiagnostics
-- fields, and ZERO unrecognized keys (P1-06).
CREATE OR REPLACE FUNCTION pg_temp.kodex_v24_is_empty_observation(p_payload JSONB)
RETURNS BOOLEAN
LANGUAGE plpgsql
IMMUTABLE
SET search_path = pg_catalog, pg_temp
AS $fn$
DECLARE
    v_d JSONB;
    v_r JSONB;
    v_rs TEXT;
BEGIN
    IF p_payload IS NULL OR pg_catalog.jsonb_typeof(p_payload) IS DISTINCT FROM 'object'
       OR p_payload->>'type' IS DISTINCT FROM 'Log.Other.ResponsesObservation' THEN
        RETURN FALSE;
    END IF;
    -- Reject any unrecognized top-level key.
    IF EXISTS (SELECT 1 FROM pg_catalog.jsonb_object_keys(p_payload) AS k WHERE k NOT IN ('type', 'diagnostics')) THEN
        RETURN FALSE;
    END IF;
    v_d := p_payload->'diagnostics';
    IF v_d IS NULL OR pg_catalog.jsonb_typeof(v_d) IS DISTINCT FROM 'object' THEN
        RETURN FALSE;
    END IF;
    -- Strict whitelist over all 14 TokenCountDiagnostics fields; any unknown key is NOT empty.
    IF EXISTS (
        SELECT 1 FROM pg_catalog.jsonb_object_keys(v_d) AS k
        WHERE k NOT IN (
            'turn_id', 'window_id', 'requested_model', 'requested_reasoning_effort',
            'requested_service_tier', 'response_id', 'request_id', 'model', 'service_tier',
            'turn_state_sent', 'turn_state_received', 'turn_state_adopted',
            'reasoning_removals', 'responses'
        )
    ) THEN
        RETURN FALSE;
    END IF;
    -- Any non-null value on any of the 13 non-responses fields carries independent info.
    IF EXISTS (
        SELECT 1 FROM pg_catalog.jsonb_each(v_d) AS kv(k, v)
        WHERE kv.k IS DISTINCT FROM 'responses' AND pg_catalog.jsonb_typeof(kv.v) IS DISTINCT FROM 'null'
    ) THEN
        RETURN FALSE;
    END IF;
    v_r := v_d->'responses';
    IF v_r IS NULL OR pg_catalog.jsonb_typeof(v_r) = 'null' THEN
        RETURN TRUE;
    END IF;
    IF pg_catalog.jsonb_typeof(v_r) IS DISTINCT FROM 'object' THEN
        RETURN FALSE;
    END IF;
    -- When responses is an object, ONLY a provably empty DispatchPending stub with zero
    -- request/provider/timing/attempt/non-dispatch-reason/extension metadata is empty.
    IF EXISTS (
        SELECT 1 FROM pg_catalog.jsonb_object_keys(v_r) AS k
        WHERE k NOT IN ('logical_request_id', 'provider_id', 'started_at', 'duration_ns', 'outcome', 'attempts', 'reason')
    ) THEN
        RETURN FALSE;
    END IF;
    IF coalesce(v_r->>'outcome', '') NOT IN ('DispatchPending', 'Gemini:DispatchPending')
       OR pg_catalog.jsonb_typeof(v_r->'attempts') IS DISTINCT FROM 'array'
       OR pg_catalog.jsonb_array_length(v_r->'attempts') IS DISTINCT FROM 0
       OR coalesce(v_r->>'logical_request_id', '') <> ''
       OR coalesce(v_r->>'provider_id', '') <> ''
       OR coalesce(v_r->>'started_at', '') <> ''
       OR (v_r ? 'duration_ns' AND pg_catalog.jsonb_typeof(v_r->'duration_ns') IS DISTINCT FROM 'null' AND v_r->'duration_ns' IS DISTINCT FROM '0'::jsonb) THEN
        RETURN FALSE;
    END IF;
    v_rs := v_r->>'reason';
    IF v_rs IS NOT NULL AND NOT (
        pg_catalog.starts_with(v_rs, 'D2:')
        OR v_rs IN ('Gemini:store=false', 'Gemini:store=true', 'Preempted', 'DispatchPending')
    ) THEN
        RETURN FALSE;
    END IF;
    RETURN TRUE;
END
$fn$;

-- Strict positive proof that a Log.Other.Retry with attempt=0 is purely a counter-reset
-- marker with zero ordinary error message and zero unrecognized extension keys (P1-06).
CREATE OR REPLACE FUNCTION pg_temp.kodex_v24_is_pure_reset_retry(p_payload JSONB)
RETURNS BOOLEAN
LANGUAGE plpgsql
IMMUTABLE
SET search_path = pg_catalog, pg_temp
AS $fn$
BEGIN
    IF p_payload IS NULL OR pg_catalog.jsonb_typeof(p_payload) IS DISTINCT FROM 'object'
       OR p_payload->>'type' IS DISTINCT FROM 'Log.Other.Retry'
       OR pg_catalog.jsonb_typeof(p_payload->'attempt') IS DISTINCT FROM 'number'
       OR p_payload->'attempt' IS DISTINCT FROM '0'::jsonb
       OR pg_catalog.jsonb_typeof(p_payload->'message') IS DISTINCT FROM 'string' THEN
        RETURN FALSE;
    END IF;
    IF EXISTS (
        SELECT 1 FROM pg_catalog.jsonb_object_keys(p_payload) AS k
        WHERE k NOT IN ('type', 'attempt', 'message', 'recovery_scope')
    ) THEN
        RETURN FALSE;
    END IF;
    IF pg_catalog.btrim(p_payload->>'message') = '' THEN
        RETURN TRUE;
    END IF;
    IF p_payload->>'message' = 'ACP recovery observed real progress.'
       AND p_payload ? 'recovery_scope'
       AND pg_catalog.jsonb_typeof(p_payload->'recovery_scope') = 'string'
       AND pg_catalog.btrim(p_payload->>'recovery_scope') <> '' THEN
        RETURN TRUE;
    END IF;
    RETURN FALSE;
END
$fn$;

-- Closed target AgentCommit concrete @SerialName whitelist (synced 1:1 with
-- AgentCommit.kt CommitType enum + sealed subclasses). Rejects any unknown or
-- retired commit type in both top-level rows and nested CompactionPoint.Window.active.
CREATE OR REPLACE FUNCTION pg_temp.kodex_v24_is_valid_target_commit_leaf(
    p_commit_type TEXT,
    p_payload_type TEXT,
    p_is_nested BOOLEAN
)
RETURNS BOOLEAN
LANGUAGE plpgsql
IMMUTABLE
SET search_path = pg_catalog, pg_temp
AS $fn$
BEGIN
    IF p_payload_type IS NULL OR p_payload_type = '' THEN
        RETURN FALSE;
    END IF;

    IF p_is_nested THEN
        -- All 45 concrete target AgentCommit @SerialName subtypes EXCEPT CompactionPoint.Window
        -- (CompactionPoint is forbidden inside CompactionPoint.Window.active).
        RETURN p_payload_type IN (
            'IndexEvent.Steer.UserMessage',
            'IndexEvent.Steer.AgentMessage',
            'IndexEvent.Steer.AskUserAnswered',
            'IndexEvent.Steer.Schedule',
            'IndexEvent.Steer.SubagentAsk',
            'IndexEvent.Steer.SubagentCompleted',
            'IndexEvent.Steer.TurnAborted',
            'IndexEvent.NoSteer.ProgressNote',
            'IndexEvent.NoSteer.FailureNotice',
            'IndexEvent.NoSteer.CompactionRejected',
            'IndexEvent.NoSteer.SubagentCreated',
            'IndexEvent.NoSteer.LegacyDeveloperMessage',
            'AssistantMessage.Commentary',
            'AssistantMessage.Final',
            'Continuation.Invalid',
            'Continuation.Gemini',
            'Completed.Success',
            'Completed.Failure',
            'Resume',
            'Work.CompletedTool.AcpToolCall',
            'Work.CompletedTool.AwaitEvent',
            'Work.CompletedTool.FallbackJsonTool',
            'Work.CompletedTool.ImageGeneration',
            'Work.CompletedTool.InvalidToolCall',
            'Work.CompletedTool.Patch',
            'Work.CompletedTool.ReadMedia',
            'Work.CompletedTool.ServerToolSearch',
            'Work.CompletedTool.SpawnTerminal',
            'Work.CompletedTool.WebSearch',
            'Work.Event.TerminalExited',
            'Work.Event.DynamicEventObserved',
            'Work.Event.AwaitTimedOut',
            'Work.Reasoning',
            'Work.Unknown',
            'Snapshot.LlmSettings',
            'Snapshot.PendingTools',
            'Snapshot.AskUser',
            'Log.ProviderRequest.Usage',
            'Log.ProviderRequest.Response',
            'Log.Other.ResponsesObservation',
            'Log.Other.Retry',
            'Log.Other.GeminiModelSteps',
            'Log.Other.SwitchEvidence',
            'Log.Other.LegacyToolArchive',
            'Log.Other.MigrationMarker'
        );
    END IF;

    -- Exact (commit_type, payload->>'type') bijection across all 18 CommitType wire names.
    RETURN CASE p_commit_type
        WHEN 'IndexEvent.Steer' THEN p_payload_type IN (
            'IndexEvent.Steer.UserMessage', 'IndexEvent.Steer.AgentMessage',
            'IndexEvent.Steer.AskUserAnswered', 'IndexEvent.Steer.Schedule',
            'IndexEvent.Steer.SubagentAsk', 'IndexEvent.Steer.SubagentCompleted',
            'IndexEvent.Steer.TurnAborted'
        )
        WHEN 'IndexEvent.NoSteer' THEN p_payload_type IN (
            'IndexEvent.NoSteer.ProgressNote', 'IndexEvent.NoSteer.FailureNotice',
            'IndexEvent.NoSteer.CompactionRejected', 'IndexEvent.NoSteer.SubagentCreated',
            'IndexEvent.NoSteer.LegacyDeveloperMessage'
        )
        WHEN 'AssistantMessage.Commentary' THEN p_payload_type = 'AssistantMessage.Commentary'
        WHEN 'AssistantMessage.Final' THEN p_payload_type = 'AssistantMessage.Final'
        WHEN 'CompactionPoint' THEN p_payload_type = 'CompactionPoint.Window'
        WHEN 'Continuation' THEN p_payload_type IN ('Continuation.Invalid', 'Continuation.Gemini')
        WHEN 'Completed.Success' THEN p_payload_type = 'Completed.Success'
        WHEN 'Completed.Failure' THEN p_payload_type = 'Completed.Failure'
        WHEN 'Resume' THEN p_payload_type = 'Resume'
        WHEN 'Work.CompletedTool' THEN p_payload_type IN (
            'Work.CompletedTool.AcpToolCall', 'Work.CompletedTool.AwaitEvent',
            'Work.CompletedTool.FallbackJsonTool', 'Work.CompletedTool.ImageGeneration',
            'Work.CompletedTool.InvalidToolCall', 'Work.CompletedTool.Patch',
            'Work.CompletedTool.ReadMedia', 'Work.CompletedTool.ServerToolSearch',
            'Work.CompletedTool.SpawnTerminal', 'Work.CompletedTool.WebSearch'
        )
        WHEN 'Work.Event' THEN p_payload_type IN (
            'Work.Event.TerminalExited', 'Work.Event.DynamicEventObserved', 'Work.Event.AwaitTimedOut'
        )
        WHEN 'Work.Reasoning' THEN p_payload_type = 'Work.Reasoning'
        WHEN 'Work.Unknown' THEN p_payload_type = 'Work.Unknown'
        WHEN 'Snapshot.LlmSettings' THEN p_payload_type = 'Snapshot.LlmSettings'
        WHEN 'Snapshot.PendingTools' THEN p_payload_type = 'Snapshot.PendingTools'
        WHEN 'Snapshot.AskUser' THEN p_payload_type = 'Snapshot.AskUser'
        WHEN 'Log.ProviderRequest' THEN p_payload_type IN (
            'Log.ProviderRequest.Usage', 'Log.ProviderRequest.Response'
        )
        WHEN 'Log.Other' THEN p_payload_type IN (
            'Log.Other.ResponsesObservation', 'Log.Other.Retry', 'Log.Other.GeminiModelSteps',
            'Log.Other.SwitchEvidence', 'Log.Other.LegacyToolArchive', 'Log.Other.MigrationMarker'
        )
        ELSE FALSE
    END;
END
$fn$;

-- Single-source-of-truth independent residual verifier for any target-format commit
-- payload (top-level AND nested CompactionPoint.Window retained_items/active).
-- Reused by Phase E (_eval.sql) before S1 AND Phase O (clean.sql) before VALIDATE (P1-05/P2-04).
CREATE OR REPLACE FUNCTION pg_temp.kodex_v24_check_target_payload_residuals(
    p_commit_type TEXT,
    p_payload JSONB
)
RETURNS TEXT
LANGUAGE plpgsql
IMMUTABLE
SET search_path = pg_catalog, pg_temp
AS $fn$
DECLARE
    v_pt TEXT;
    v_oc TEXT;
    v_rs TEXT;
    v_d JSONB;
    v_item JSONB;
    v_it TEXT;
    v_ioc TEXT;
    v_irs TEXT;
BEGIN
    IF p_payload IS NULL OR pg_catalog.jsonb_typeof(p_payload) IS DISTINCT FROM 'object' THEN
        RETURN 'payload_not_object';
    END IF;
    v_pt := p_payload->>'type';
    IF v_pt IS NULL OR v_pt = '' OR pg_catalog.jsonb_typeof(p_payload->'type') IS DISTINCT FROM 'string' THEN
        RETURN 'payload_missing_type';
    END IF;

    IF p_commit_type = 'CompactionPoint' THEN
        IF v_pt IS DISTINCT FROM 'CompactionPoint.Window' THEN RETURN 'cp_not_window:' || coalesce(v_pt, '<null>'); END IF;
        IF pg_catalog.jsonb_typeof(p_payload->'retained_items') IS DISTINCT FROM 'array' THEN RETURN 'cp_missing_retained_items'; END IF;
        IF pg_catalog.jsonb_typeof(p_payload->'active') IS DISTINCT FROM 'array' THEN RETURN 'cp_missing_active'; END IF;
        IF pg_catalog.jsonb_typeof(p_payload->'window_state') IS DISTINCT FROM 'object' THEN RETURN 'cp_missing_window_state'; END IF;
        IF p_payload#>'{window_state,v}' IS DISTINCT FROM '1'::jsonb THEN RETURN 'cp_window_state_v_invalid'; END IF;
        IF (p_payload->'window_state') ? 'acp' THEN RETURN 'cp_window_state_acp_present'; END IF;
        IF EXISTS (SELECT 1 FROM pg_catalog.jsonb_object_keys(p_payload->'window_state') k WHERE k NOT IN ('v','anchor','groups','privateBinding')) THEN
            RETURN 'cp_window_state_unknown_key';
        END IF;
        IF (p_payload ? 'artifact') AND pg_catalog.jsonb_typeof(p_payload->'artifact') IS DISTINCT FROM 'null' THEN
            IF pg_catalog.jsonb_typeof(p_payload->'artifact') IS DISTINCT FROM 'object'
               OR pg_catalog.jsonb_typeof(p_payload#>'{artifact,type}') IS DISTINCT FROM 'string'
               OR coalesce(p_payload#>>'{artifact,type}', '') NOT IN ('Native', 'Summary', 'Handoff') THEN
                RETURN 'cp_artifact_invalid';
            END IF;
        END IF;

        FOR v_item IN SELECT e.x FROM pg_catalog.jsonb_array_elements(p_payload->'retained_items') AS e(x) LOOP
            IF pg_catalog.jsonb_typeof(v_item) IS DISTINCT FROM 'object'
               OR pg_catalog.jsonb_typeof(v_item->'type') IS DISTINCT FROM 'string'
               OR coalesce(v_item->>'type', '') NOT IN (
                   'ToolIntentTitle','IndexEvent.Steer.UserMessage','IndexEvent.Steer.AskUserAnswered','IndexEvent.Steer.Schedule',
                   'IndexEvent.Steer.SubagentCompleted','IndexEvent.Steer.SubagentAsk','IndexEvent.NoSteer.ProgressNote',
                   'IndexEvent.NoSteer.SubagentCreated','AssistantMessage.Commentary','AssistantMessage.Final'
               ) THEN
                RETURN 'cp_retained_invalid:' || coalesce(v_item->>'type', '<null>');
            END IF;
            IF v_item->>'type' IN ('AssistantMessage.Commentary', 'AssistantMessage.Final')
               AND (v_item ? 'id')
               AND coalesce(pg_catalog.jsonb_typeof(v_item->'id'), '<missing>') NOT IN ('string', 'null') THEN
                RETURN 'cp_retained_assistant_id_invalid';
            END IF;
        END LOOP;

        FOR v_item IN SELECT e.x FROM pg_catalog.jsonb_array_elements(p_payload->'active') AS e(x) LOOP
            IF pg_catalog.jsonb_typeof(v_item) IS DISTINCT FROM 'object'
               OR pg_catalog.jsonb_typeof(v_item->'type') IS DISTINCT FROM 'string' THEN
                RETURN 'cp_active_non_object_or_missing_type';
            END IF;
            v_it := v_item->>'type';
            IF v_it IS NULL OR v_it = '' THEN
                RETURN 'cp_active_empty_type';
            ELSIF pg_catalog.starts_with(v_it, 'CompactionPoint') THEN
                RETURN 'cp_active_nested_cp:' || coalesce(v_it, '<null>');
            ELSIF v_it IN ('Continuation.Responses', 'Continuation.Acp') THEN
                RETURN 'cp_active_legacy_continuation:' || coalesce(v_it, '<null>');
            ELSIF NOT pg_temp.kodex_v24_is_valid_target_commit_leaf(NULL, v_it, TRUE) THEN
                RETURN 'cp_active_unknown_type:' || coalesce(v_it, '<null>');
            ELSIF v_it = 'Continuation.Invalid' AND (v_item ? 'historyUpperBound') THEN
                RETURN 'cp_active_continuation_hub';
            ELSIF v_it = 'Continuation.Gemini' AND (
                pg_catalog.jsonb_typeof(v_item->'interactionId') IS DISTINCT FROM 'string'
                OR pg_catalog.jsonb_typeof(v_item->'scope') IS DISTINCT FROM 'string'
                OR pg_catalog.jsonb_typeof(v_item->'historyDigest') IS DISTINCT FROM 'string'
            ) THEN
                RETURN 'cp_active_gemini_malformed';
            ELSIF v_it = 'Log.Other.Retry' THEN
                IF pg_catalog.jsonb_typeof(v_item->'attempt') IS DISTINCT FROM 'number'
                   OR coalesce(v_item->>'attempt', '') !~ '^[1-9][0-9]{0,9}$'
                   OR pg_catalog.jsonb_typeof(v_item->'message') IS DISTINCT FROM 'string'
                   OR (v_item ? 'recovery_scope') THEN
                    RETURN 'cp_active_legacy_retry';
                END IF;
            ELSIF v_it IN ('Log.ProviderRequest.Response', 'Log.Other.ResponsesObservation') THEN
                v_ioc := v_item#>>'{diagnostics,responses,outcome}';
                v_irs := v_item#>>'{diagnostics,responses,reason}';
                IF coalesce(v_ioc, '') IN ('DispatchPending','OutcomeUnconfirmed','TransientFailure','Gemini:DispatchPending','Gemini:TransientFailure','Gemini:OutcomeUnconfirmed') THEN
                    RETURN 'cp_active_legacy_outcome:' || coalesce(v_ioc, '<null>');
                END IF;
                IF v_irs IS NOT NULL AND (pg_catalog.starts_with(v_irs, 'D2:') OR v_irs IN ('Gemini:store=false','Gemini:store=true')) THEN
                    RETURN 'cp_active_legacy_reason:' || coalesce(v_irs, '<null>');
                END IF;
                IF v_it = 'Log.Other.ResponsesObservation' THEN
                    IF pg_catalog.jsonb_typeof(v_item->'diagnostics') IS DISTINCT FROM 'object' THEN
                        RETURN 'cp_active_obs_missing_diagnostics';
                    END IF;
                    IF NOT EXISTS (
                        SELECT 1 FROM pg_catalog.jsonb_each(v_item->'diagnostics') AS kv(k, v)
                        WHERE (kv.k = 'responses' AND pg_catalog.jsonb_typeof(kv.v) = 'object')
                           OR (kv.k IN (
                                   'turn_id', 'window_id', 'requested_model', 'requested_reasoning_effort',
                                   'requested_service_tier', 'response_id', 'request_id', 'model', 'service_tier',
                                   'turn_state_sent', 'turn_state_received', 'turn_state_adopted', 'reasoning_removals'
                               ) AND pg_catalog.jsonb_typeof(kv.v) IS DISTINCT FROM 'null')
                    ) THEN
                        RETURN 'cp_active_empty_observation';
                    END IF;
                END IF;
            ELSIF v_it = 'Snapshot.PendingTools' THEN
                IF pg_catalog.jsonb_typeof(v_item->'items') IS DISTINCT FROM 'array'
                   OR EXISTS (
                       SELECT 1 FROM pg_catalog.jsonb_array_elements(v_item->'items') AS pi(x)
                       WHERE pg_catalog.jsonb_typeof(pi.x) IS DISTINCT FROM 'object'
                          OR (pi.x ?| ARRAY['immediateOutcome', 'outcomeFrozen'])
                          OR (pi.x->>'type' = 'spawn_terminal' AND pi.x->>'terminal_id' IS NOT NULL
                              AND (pi.x->>'started_at' IS NULL
                                   OR CASE WHEN pi.x->>'started_at' ~ '^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(\.[0-9]{1,9})?(Z|[+-][0-9]{2}:[0-9]{2})$'
                                           THEN NOT pg_catalog.isfinite((pi.x->>'started_at')::timestamptz) ELSE TRUE END))
                   ) THEN
                    RETURN 'cp_active_pending_tools_invalid';
                END IF;
            ELSIF v_it = 'Snapshot.AskUser' THEN
                IF pg_catalog.jsonb_typeof(v_item->'entries') IS DISTINCT FROM 'array'
                   OR EXISTS (
                       SELECT 1 FROM pg_catalog.jsonb_array_elements(v_item->'entries') AS ae(x)
                       WHERE pg_catalog.jsonb_typeof(ae.x) IS DISTINCT FROM 'object'
                          OR (ae.x#>>'{source,type}' = 'acp_native'
                              AND (ae.x->'answer' IS NULL OR pg_catalog.jsonb_typeof(ae.x->'answer') = 'null'))
                   ) THEN
                    RETURN 'cp_active_acp_native_ask';
                END IF;
            END IF;
        END LOOP;
        RETURN NULL;
    END IF;

    IF p_commit_type = 'Continuation' THEN
        IF v_pt = 'Continuation.Invalid' THEN
            IF p_payload ? 'historyUpperBound' THEN RETURN 'continuation_invalid_hub'; END IF;
            RETURN NULL;
        ELSIF v_pt = 'Continuation.Gemini' THEN
            IF pg_catalog.jsonb_typeof(p_payload->'interactionId') IS DISTINCT FROM 'string'
               OR pg_catalog.jsonb_typeof(p_payload->'scope') IS DISTINCT FROM 'string'
               OR pg_catalog.jsonb_typeof(p_payload->'historyDigest') IS DISTINCT FROM 'string' THEN
                RETURN 'continuation_gemini_malformed';
            END IF;
            RETURN NULL;
        ELSE
            RETURN 'continuation_legacy_type:' || coalesce(v_pt, '<null>');
        END IF;
    END IF;

    -- Closed top-level (commit_type, payload->>'type') bijection check (P1-05).
    IF NOT pg_temp.kodex_v24_is_valid_target_commit_leaf(p_commit_type, v_pt, FALSE) THEN
        RETURN 'target_unknown_commit_type:' || coalesce(p_commit_type, '<null>') || ':' || coalesce(v_pt, '<null>');
    END IF;

    IF p_commit_type IN ('Log.ProviderRequest', 'Log.Other')
       AND v_pt IN ('Log.ProviderRequest.Response', 'Log.Other.ResponsesObservation') THEN
        v_oc := p_payload#>>'{diagnostics,responses,outcome}';
        v_rs := p_payload#>>'{diagnostics,responses,reason}';
        IF coalesce(v_oc, '') IN ('DispatchPending','OutcomeUnconfirmed','TransientFailure','Gemini:DispatchPending','Gemini:TransientFailure','Gemini:OutcomeUnconfirmed') THEN
            RETURN 'log_legacy_outcome:' || coalesce(v_oc, '<null>');
        END IF;
        IF v_rs IS NOT NULL AND (pg_catalog.starts_with(v_rs, 'D2:') OR v_rs IN ('Gemini:store=false','Gemini:store=true')) THEN
            RETURN 'log_legacy_reason:' || coalesce(v_rs, '<null>');
        END IF;
        IF v_pt = 'Log.Other.ResponsesObservation' THEN
            v_d := p_payload->'diagnostics';
            IF v_d IS NULL OR pg_catalog.jsonb_typeof(v_d) IS DISTINCT FROM 'object' THEN
                RETURN 'obs_missing_diagnostics';
            END IF;
            IF NOT EXISTS (
                SELECT 1 FROM pg_catalog.jsonb_each(v_d) AS kv(k, v)
                WHERE (kv.k = 'responses' AND pg_catalog.jsonb_typeof(kv.v) = 'object')
                   OR (kv.k IN (
                           'turn_id', 'window_id', 'requested_model', 'requested_reasoning_effort',
                           'requested_service_tier', 'response_id', 'request_id', 'model', 'service_tier',
                           'turn_state_sent', 'turn_state_received', 'turn_state_adopted', 'reasoning_removals'
                       ) AND pg_catalog.jsonb_typeof(kv.v) IS DISTINCT FROM 'null')
            ) THEN
                RETURN 'obs_empty_diagnostics';
            END IF;
        END IF;
        RETURN NULL;
    END IF;

    IF p_commit_type = 'Log.Other' AND v_pt = 'Log.Other.Retry' THEN
        IF pg_catalog.jsonb_typeof(p_payload->'attempt') IS DISTINCT FROM 'number'
           OR coalesce(p_payload->>'attempt', '') !~ '^[1-9][0-9]{0,9}$'
           OR pg_catalog.jsonb_typeof(p_payload->'message') IS DISTINCT FROM 'string'
           OR (p_payload ? 'recovery_scope') THEN
            RETURN 'retry_legacy_or_invalid';
        END IF;
        RETURN NULL;
    END IF;

    IF p_commit_type = 'Snapshot.PendingTools' THEN
        IF pg_catalog.jsonb_typeof(p_payload->'items') IS DISTINCT FROM 'array'
           OR EXISTS (
               SELECT 1 FROM pg_catalog.jsonb_array_elements(p_payload->'items') AS e(item)
               WHERE pg_catalog.jsonb_typeof(e.item) IS DISTINCT FROM 'object'
                  OR (e.item ?| ARRAY['immediateOutcome', 'outcomeFrozen'])
                  OR (e.item->>'type' = 'spawn_terminal' AND e.item->>'terminal_id' IS NOT NULL
                      AND (e.item->>'started_at' IS NULL
                           OR CASE WHEN e.item->>'started_at' ~ '^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(\.[0-9]{1,9})?(Z|[+-][0-9]{2}:[0-9]{2})$'
                                   THEN NOT pg_catalog.isfinite((e.item->>'started_at')::timestamptz) ELSE TRUE END))
           ) THEN
            RETURN 'pending_terminal_missing_started_at';
        END IF;
    END IF;

    RETURN NULL;
END
$fn$;

-- Independent authorized-field diff checker for sparse patches (P1-05 / P1-06 / P2-04 / P2-A).
-- Verifies that ONLY fields authorized by p_rewrite_kind changed and zero unrelated
-- fields, pre-boundary message identities, valid conversion-time privateBindings, or
-- independent observation/retry data were lost.
CREATE OR REPLACE FUNCTION pg_temp.kodex_v24_verify_patch_authorized_diff(
    p_commit_type TEXT,
    p_rewrite_kind TEXT,
    p_old JSONB,
    p_new JSONB,
    p_agent_id INTEGER,
    p_source_revert_clock BIGINT
)
RETURNS TEXT
LANGUAGE plpgsql
IMMUTABLE
SET search_path = pg_catalog, pg_temp
AS $fn$
DECLARE
    v_res TEXT;
    v_old_r JSONB;
    v_new_r JSONB;
    v_old_oc TEXT;
    v_new_oc TEXT;
    v_old_rs TEXT;
    v_new_rs TEXT;
    v_old_ws JSONB;
    v_new_ws JSONB;
    v_cp_bad BOOLEAN;
    v_cp_bnd_cnt INTEGER;
    v_cp_pre_ret JSONB;
    v_cp_bnd JSONB;
    v_cp_bnd_ret JSONB;
    v_cp_post_act JSONB;
    v_cp_exp_art JSONB;
    v_cp_new_art JSONB;
    v_cp_leaf RECORD;
    v_cp_leaf_err TEXT;
BEGIN
    IF p_old IS NULL OR p_new IS NULL OR p_old = p_new THEN
        RETURN 'patch_null_or_noop';
    END IF;

    v_res := pg_temp.kodex_v24_check_target_payload_residuals(p_commit_type, p_new);
    IF v_res IS NOT NULL THEN
        RETURN 'post_image_residual:' || v_res;
    END IF;

    CASE p_rewrite_kind
        WHEN 'clean_response_diagnostics', 'clean_observation_diagnostics' THEN
            IF p_rewrite_kind = 'clean_observation_diagnostics'
               AND p_new = '{"type":"Log.Other.MigrationMarker"}'::jsonb THEN
                IF NOT pg_temp.kodex_v24_is_empty_observation(p_old) THEN
                    RETURN 'obs_downgraded_with_independent_info';
                END IF;
                RETURN NULL;
            END IF;
            IF (p_old - 'diagnostics') IS DISTINCT FROM (p_new - 'diagnostics') THEN
                RETURN 'log_top_fields_mutated';
            END IF;
            IF ((p_old->'diagnostics') - 'responses') IS DISTINCT FROM ((p_new->'diagnostics') - 'responses') THEN
                RETURN 'log_diagnostics_non_responses_mutated';
            END IF;
            v_old_r := p_old#>'{diagnostics,responses}';
            v_new_r := p_new#>'{diagnostics,responses}';
            IF pg_catalog.jsonb_typeof(v_old_r) IS DISTINCT FROM 'object'
               OR pg_catalog.jsonb_typeof(v_new_r) IS DISTINCT FROM 'object' THEN
                RETURN 'log_responses_not_object';
            END IF;
            IF ((v_old_r - 'outcome') - 'reason') IS DISTINCT FROM ((v_new_r - 'outcome') - 'reason') THEN
                RETURN 'log_responses_non_outcome_reason_mutated';
            END IF;
            v_old_oc := v_old_r->>'outcome';
            v_new_oc := v_new_r->>'outcome';
            IF v_old_oc IS DISTINCT FROM v_new_oc THEN
                IF NOT (
                    (v_old_oc IN ('DispatchPending','OutcomeUnconfirmed','TransientFailure') AND v_new_oc = 'HistoricalObservation')
                    OR (v_old_oc IN ('Gemini:DispatchPending','Gemini:TransientFailure','Gemini:OutcomeUnconfirmed') AND v_new_oc = 'Gemini:HistoricalObservation')
                ) THEN
                    RETURN 'log_unauthorized_outcome_change';
                END IF;
            END IF;
            v_old_rs := v_old_r->>'reason';
            v_new_rs := v_new_r->>'reason';
            IF v_old_rs IS DISTINCT FROM v_new_rs THEN
                IF v_new_rs IS NOT NULL OR NOT (
                    pg_catalog.starts_with(coalesce(v_old_rs, ''), 'D2:')
                    OR coalesce(v_old_rs, '') IN ('Gemini:store=false', 'Gemini:store=true')
                    OR (v_old_oc IN ('DispatchPending','OutcomeUnconfirmed','TransientFailure','Gemini:DispatchPending','Gemini:TransientFailure','Gemini:OutcomeUnconfirmed')
                        AND coalesce(v_old_rs, '') IN ('Preempted', 'DispatchPending', 'OutcomeUnconfirmed'))
                ) THEN
                    RETURN 'log_unauthorized_reason_change';
                END IF;
            END IF;
            RETURN NULL;

        WHEN 'clean_retry_diagnostics' THEN
            IF p_new = '{"type":"Log.Other.MigrationMarker"}'::jsonb THEN
                IF NOT pg_temp.kodex_v24_is_pure_reset_retry(p_old) THEN
                    RETURN 'retry_downgraded_not_pure_reset';
                END IF;
                RETURN NULL;
            END IF;
            IF NOT (p_old ? 'recovery_scope') OR (p_new ? 'recovery_scope')
               OR (p_old - 'recovery_scope') IS DISTINCT FROM p_new THEN
                RETURN 'retry_unauthorized_field_mutation';
            END IF;
            RETURN NULL;

        WHEN 'continuation_cleanup' THEN
            IF p_old->>'type' = 'Continuation.Invalid' THEN
                IF NOT (p_old ? 'historyUpperBound') OR (p_old - 'historyUpperBound') IS DISTINCT FROM p_new THEN
                    RETURN 'continuation_invalid_unauthorized_mutation';
                END IF;
            ELSIF p_old->>'type' = 'Continuation.Responses' THEN
                IF p_new IS DISTINCT FROM '{"type":"Continuation.Invalid","reason":"legacy_responses_retired"}'::jsonb THEN
                    RETURN 'continuation_retire_invalid_target';
                END IF;
            ELSIF p_old->>'type' = 'Continuation.Acp' THEN
                IF p_new IS DISTINCT FROM '{"type":"Continuation.Invalid","reason":"legacy_acp_retired"}'::jsonb THEN
                    RETURN 'continuation_retire_invalid_target';
                END IF;
            ELSIF p_old->>'type' = 'Continuation.Gemini' THEN
                IF p_new IS DISTINCT FROM '{"type":"Continuation.Invalid","reason":"legacy_gemini_invalidated"}'::jsonb THEN
                    RETURN 'continuation_retire_invalid_target';
                END IF;
            ELSE
                RETURN 'continuation_unexpected_old_type';
            END IF;
            RETURN NULL;

        WHEN 'unbind_acp_native_ask' THEN
            IF (p_old - 'entries') IS DISTINCT FROM (p_new - 'entries')
               OR pg_catalog.jsonb_array_length(p_old->'entries') IS DISTINCT FROM pg_catalog.jsonb_array_length(p_new->'entries')
               OR EXISTS (
                   SELECT 1
                   FROM pg_catalog.jsonb_array_elements(p_old->'entries') WITH ORDINALITY AS o(v, ord)
                   JOIN pg_catalog.jsonb_array_elements(p_new->'entries') WITH ORDINALITY AS n(v, ord) USING (ord)
                   WHERE o.v IS DISTINCT FROM n.v
                     AND NOT (o.v#>>'{source,type}' = 'acp_native'
                              AND (o.v->'answer' IS NULL OR pg_catalog.jsonb_typeof(o.v->'answer') = 'null')
                              AND (o.v - 'source') = n.v)
               ) THEN
                RETURN 'ask_unbind_unauthorized_mutation';
            END IF;
            RETURN NULL;

        WHEN 'pause_unbound_acp_ask' THEN
            IF (p_old - 'paused_through') IS DISTINCT FROM (p_new - 'paused_through')
               OR pg_catalog.jsonb_typeof(p_new->'paused_through') IS DISTINCT FROM 'number' THEN
                RETURN 'settings_pause_unauthorized_mutation';
            END IF;
            RETURN NULL;

        WHEN 'backfill_terminal_started_at' THEN
            IF (p_old - 'items') IS DISTINCT FROM (p_new - 'items')
               OR pg_catalog.jsonb_array_length(p_old->'items') IS DISTINCT FROM pg_catalog.jsonb_array_length(p_new->'items')
               OR EXISTS (
                   SELECT 1
                   FROM pg_catalog.jsonb_array_elements(p_old->'items') WITH ORDINALITY AS o(v, ord)
                   JOIN pg_catalog.jsonb_array_elements(p_new->'items') WITH ORDINALITY AS n(v, ord) USING (ord)
                   WHERE o.v IS DISTINCT FROM n.v
                     AND NOT (o.v->>'type' = 'spawn_terminal' AND o.v->>'terminal_id' IS NOT NULL
                              AND o.v->>'started_at' IS NULL AND n.v->>'started_at' IS NOT NULL
                              AND (n.v - 'started_at') = o.v)
               ) THEN
                RETURN 'terminal_backfill_unauthorized_mutation';
            END IF;
            RETURN NULL;

        WHEN 'compaction_window' THEN
            IF p_commit_type IS DISTINCT FROM 'CompactionPoint' OR p_new->>'type' IS DISTINCT FROM 'CompactionPoint.Window' THEN
                RETURN 'compaction_window_invalid_kind';
            END IF;
            IF p_agent_id IS NULL OR p_agent_id < 0
               OR p_source_revert_clock IS NULL OR p_source_revert_clock < 0 THEN
                RETURN 'compaction_window_missing_binding_evidence';
            END IF;
            -- Independent recursive unfolding of legacy CompactionPoint tree (P1-05):
            -- verifies exact ordered retained_items (preserving AssistantMessage.id and all
            -- fields verbatim), exact artifact projection, ordered active correspondence with
            -- per-leaf authorized diff, and window_state private-domain stripping only.
            WITH RECURSIVE cp_exp(depth, path, node) AS (
                SELECT 0, ARRAY[0]::integer[], p_old
                UNION ALL
                SELECT t.depth + 1, t.path || (ch.ord::integer), ch.item
                FROM cp_exp t
                CROSS JOIN LATERAL pg_catalog.jsonb_array_elements(
                    CASE WHEN pg_catalog.jsonb_typeof(t.node) = 'object'
                          AND t.node->>'type' IN ('CompactionPoint.Pruned', 'CompactionPoint.Repaired')
                          AND pg_catalog.jsonb_typeof(t.node->'items') = 'array'
                         THEN t.node->'items' ELSE '[]'::jsonb END
                ) WITH ORDINALITY AS ch(item, ord)
                WHERE t.depth < 64
            ),
            cp_bad AS (
                SELECT EXISTS (
                    SELECT 1 FROM cp_exp t
                    WHERE pg_catalog.jsonb_typeof(t.node) IS DISTINCT FROM 'object'
                       OR pg_catalog.jsonb_typeof(t.node->'type') IS DISTINCT FROM 'string'
                       OR coalesce(t.node->>'type', '') = ''
                       OR (t.depth = 64 AND t.node->>'type' IN ('CompactionPoint.Pruned', 'CompactionPoint.Repaired'))
                       OR (t.depth > 0 AND (t.node ? 'window_state') AND pg_catalog.jsonb_typeof(t.node->'window_state') <> 'null')
                       OR (pg_catalog.starts_with(t.node->>'type', 'CompactionPoint.')
                           AND t.node->>'type' NOT IN ('CompactionPoint.Pruned','CompactionPoint.Repaired','CompactionPoint.Native','CompactionPoint.Summary','CompactionPoint.Handoff'))
                       OR (t.node->>'type' IN ('CompactionPoint.Pruned','CompactionPoint.Repaired')
                           AND (pg_catalog.jsonb_typeof(t.node->'items') IS DISTINCT FROM 'array'
                                OR EXISTS (SELECT 1 FROM pg_catalog.jsonb_object_keys(t.node) k WHERE k NOT IN ('type','items','window_state'))))
                       OR (t.node->>'type' = 'CompactionPoint.Native'
                           AND (pg_catalog.jsonb_typeof(t.node->'encrypted_content') IS DISTINCT FROM 'string'
                                OR ((t.node ? 'id') AND pg_catalog.jsonb_typeof(t.node->'id') NOT IN ('string','null'))
                                OR ((t.node ? 'retained_items') AND pg_catalog.jsonb_typeof(t.node->'retained_items') IS DISTINCT FROM 'array')
                                OR EXISTS (SELECT 1 FROM pg_catalog.jsonb_object_keys(t.node) k WHERE k NOT IN ('type','id','encrypted_content','retained_items','command_id','window_state'))))
                       OR (t.node->>'type' = 'CompactionPoint.Summary'
                           AND (pg_catalog.jsonb_typeof(t.node->'summary') IS DISTINCT FROM 'string'
                                OR ((t.node ? 'retained_items') AND pg_catalog.jsonb_typeof(t.node->'retained_items') IS DISTINCT FROM 'array')
                                OR EXISTS (SELECT 1 FROM pg_catalog.jsonb_object_keys(t.node) k WHERE k NOT IN ('type','summary','retained_items','command_id','window_state'))))
                       OR (t.node->>'type' = 'CompactionPoint.Handoff'
                           AND (pg_catalog.jsonb_typeof(t.node->'through_commit_index') IS DISTINCT FROM 'number'
                                OR pg_catalog.jsonb_typeof(t.node->'through_part_index') IS DISTINCT FROM 'number'
                                OR ((t.node ? 'retained_items') AND pg_catalog.jsonb_typeof(t.node->'retained_items') IS DISTINCT FROM 'array')
                                OR EXISTS (SELECT 1 FROM pg_catalog.jsonb_object_keys(t.node) k WHERE k NOT IN ('type','through_commit_index','through_part_index','retained_items','window_state'))))
                ) AS is_bad
            ),
            leaves AS (
                SELECT row_number() OVER (ORDER BY t.path) AS leaf_ord,
                       t.node,
                       (t.node->>'type' IN ('CompactionPoint.Native','CompactionPoint.Summary','CompactionPoint.Handoff')) AS is_bnd
                FROM cp_exp t
                WHERE t.node->>'type' NOT IN ('CompactionPoint.Pruned', 'CompactionPoint.Repaired')
            ),
            bnd_info AS (
                SELECT count(*)::integer AS bnd_cnt,
                       min(leaf_ord) AS split_ord,
                       (SELECT l.node FROM leaves l WHERE l.is_bnd ORDER BY l.leaf_ord LIMIT 1) AS bnd_node
                FROM leaves
                WHERE is_bnd
            )
            SELECT
                (SELECT is_bad FROM cp_bad),
                bi.bnd_cnt,
                coalesce((SELECT pg_catalog.jsonb_agg(l.node ORDER BY l.leaf_ord) FROM leaves l WHERE bi.split_ord IS NOT NULL AND l.leaf_ord < bi.split_ord), '[]'::jsonb),
                bi.bnd_node,
                coalesce(bi.bnd_node->'retained_items', '[]'::jsonb),
                coalesce((SELECT pg_catalog.jsonb_agg(l.node ORDER BY l.leaf_ord) FROM leaves l WHERE bi.split_ord IS NULL OR l.leaf_ord > bi.split_ord), '[]'::jsonb)
            INTO STRICT v_cp_bad, v_cp_bnd_cnt, v_cp_pre_ret, v_cp_bnd, v_cp_bnd_ret, v_cp_post_act
            FROM bnd_info bi;

            IF v_cp_bad OR v_cp_bnd_cnt > 1 THEN
                RETURN 'compaction_old_tree_malformed';
            END IF;

            v_old_ws := CASE WHEN (p_old ? 'window_state') AND pg_catalog.jsonb_typeof(p_old->'window_state') <> 'null' THEN p_old->'window_state' END;
            v_new_ws := p_new->'window_state';
            IF pg_catalog.jsonb_array_length(v_cp_pre_ret) > 0 AND v_old_ws IS NOT NULL THEN
                RETURN 'compaction_preboundary_with_window_state';
            END IF;
            -- Exact ordered equality on retained_items (catches any stripped AssistantMessage.id or mutated field).
            IF (p_new->'retained_items') IS DISTINCT FROM (v_cp_pre_ret || v_cp_bnd_ret) THEN
                RETURN 'compaction_retained_items_mismatch';
            END IF;

            -- Exact artifact projection check.
            v_cp_exp_art := CASE
                WHEN v_cp_bnd IS NULL THEN NULL::jsonb
                WHEN v_cp_bnd->>'type' = 'CompactionPoint.Native' THEN
                    CASE WHEN (v_cp_bnd ? 'id') AND pg_catalog.jsonb_typeof(v_cp_bnd->'id') <> 'null'
                         THEN pg_catalog.jsonb_build_object('type', 'Native', 'id', v_cp_bnd->'id', 'encrypted_content', v_cp_bnd->'encrypted_content')
                         ELSE pg_catalog.jsonb_build_object('type', 'Native', 'encrypted_content', v_cp_bnd->'encrypted_content') END
                WHEN v_cp_bnd->>'type' = 'CompactionPoint.Summary' THEN
                    pg_catalog.jsonb_build_object('type', 'Summary', 'summary', v_cp_bnd->'summary')
                WHEN v_cp_bnd->>'type' = 'CompactionPoint.Handoff' THEN
                    pg_catalog.jsonb_build_object('type', 'Handoff', 'through_commit_index', v_cp_bnd->'through_commit_index', 'through_part_index', v_cp_bnd->'through_part_index')
            END;
            v_cp_new_art := CASE WHEN (p_new ? 'artifact') AND pg_catalog.jsonb_typeof(p_new->'artifact') <> 'null' THEN p_new->'artifact' END;
            IF v_cp_new_art IS DISTINCT FROM v_cp_exp_art THEN
                RETURN 'compaction_artifact_mismatch';
            END IF;

            -- Exact ordered correspondence + per-leaf authorized diff on active[].
            IF pg_catalog.jsonb_array_length(v_cp_post_act) IS DISTINCT FROM pg_catalog.jsonb_array_length(p_new->'active') THEN
                RETURN 'compaction_active_length_mismatch';
            END IF;
            FOR v_cp_leaf IN
                SELECT o.ord, o.v AS old_v, n.v AS new_v
                FROM pg_catalog.jsonb_array_elements(v_cp_post_act) WITH ORDINALITY AS o(v, ord)
                JOIN pg_catalog.jsonb_array_elements(p_new->'active') WITH ORDINALITY AS n(v, ord) USING (ord)
                WHERE o.v IS DISTINCT FROM n.v
                ORDER BY o.ord
            LOOP
                IF pg_catalog.jsonb_typeof(v_cp_leaf.old_v) IS DISTINCT FROM 'object'
                   OR pg_catalog.jsonb_typeof(v_cp_leaf.old_v->'type') IS DISTINCT FROM 'string' THEN
                    RETURN 'compaction_active_old_leaf_invalid';
                END IF;
                v_cp_leaf_err := CASE
                    WHEN v_cp_leaf.old_v->>'type' IN ('Continuation.Responses','Continuation.Acp','Continuation.Gemini','Continuation.Invalid')
                        THEN pg_temp.kodex_v24_verify_patch_authorized_diff('Continuation', 'continuation_cleanup', v_cp_leaf.old_v, v_cp_leaf.new_v, p_agent_id, p_source_revert_clock)
                    WHEN v_cp_leaf.old_v->>'type' = 'Log.Other.Retry'
                        THEN pg_temp.kodex_v24_verify_patch_authorized_diff('Log.Other', 'clean_retry_diagnostics', v_cp_leaf.old_v, v_cp_leaf.new_v, p_agent_id, p_source_revert_clock)
                    WHEN v_cp_leaf.old_v->>'type' = 'Log.ProviderRequest.Response'
                        THEN pg_temp.kodex_v24_verify_patch_authorized_diff('Log.ProviderRequest', 'clean_response_diagnostics', v_cp_leaf.old_v, v_cp_leaf.new_v, p_agent_id, p_source_revert_clock)
                    WHEN v_cp_leaf.old_v->>'type' = 'Log.Other.ResponsesObservation'
                        THEN pg_temp.kodex_v24_verify_patch_authorized_diff('Log.Other', 'clean_observation_diagnostics', v_cp_leaf.old_v, v_cp_leaf.new_v, p_agent_id, p_source_revert_clock)
                    ELSE 'unauthorized_leaf_type:' || coalesce(v_cp_leaf.old_v->>'type', '<null>')
                END;
                IF v_cp_leaf_err IS NOT NULL THEN
                    RETURN pg_catalog.format('compaction_active_leaf_diff_failed@%s:%s', v_cp_leaf.ord, coalesce(v_cp_leaf_err, '<null>'));
                END IF;
            END LOOP;

            -- Exact window_state authorized diff (P2-A):
            -- Only acp and provably stale/mismatched privateBinding (against conversion-time
            -- certified (p_agent_id, p_source_revert_clock)) may be stripped; valid matching
            -- privateBinding MUST be preserved verbatim, and stale privateBinding MUST be stripped.
            IF v_old_ws IS NULL THEN
                IF v_new_ws IS DISTINCT FROM '{"v":1}'::jsonb THEN
                    RETURN 'compaction_window_state_default_mismatch';
                END IF;
            ELSE
                IF pg_catalog.jsonb_typeof(v_old_ws) IS DISTINCT FROM 'object' THEN
                    RETURN 'compaction_window_state_old_not_object';
                END IF;
                IF NOT (v_old_ws ? 'privateBinding')
                   OR pg_catalog.jsonb_typeof(v_old_ws->'privateBinding') = 'null' THEN
                    IF (v_old_ws - 'acp') IS DISTINCT FROM v_new_ws THEN
                        RETURN 'compaction_window_state_unauthorized_mutation';
                    END IF;
                ELSIF pg_catalog.jsonb_typeof(v_old_ws->'privateBinding') = 'object' THEN
                    IF (v_old_ws#>'{privateBinding,agent_id}') IS DISTINCT FROM pg_catalog.to_jsonb(p_agent_id)
                       OR (v_old_ws#>>'{privateBinding,agent_id}') IS DISTINCT FROM p_agent_id::text
                       OR (v_old_ws#>'{privateBinding,revert_clock}') IS DISTINCT FROM pg_catalog.to_jsonb(p_source_revert_clock)
                       OR (v_old_ws#>>'{privateBinding,revert_clock}') IS DISTINCT FROM p_source_revert_clock::text THEN
                        -- Proven stale or mismatched at conversion time: privateBinding MUST be stripped.
                        IF ((v_old_ws - 'acp') - 'privateBinding') IS DISTINCT FROM v_new_ws THEN
                            RETURN 'compaction_window_state_stale_private_binding_mismatch';
                        END IF;
                    ELSE
                        -- Proven valid at conversion time: privateBinding MUST be preserved verbatim.
                        IF (v_old_ws - 'acp') IS DISTINCT FROM v_new_ws THEN
                            RETURN 'compaction_window_state_valid_private_binding_deleted';
                        END IF;
                    END IF;
                ELSE
                    RETURN 'compaction_window_state_private_binding_malformed';
                END IF;
            END IF;
            RETURN NULL;

        ELSE
            RETURN 'unknown_rewrite_kind:' || coalesce(p_rewrite_kind, '<null>');
    END CASE;
END
$fn$;

REVOKE ALL PRIVILEGES ON FUNCTION
    pg_temp.kodex_v24_assert_version33(text, oid),
    pg_temp.kodex_v24_assert_source_core(text, oid),
    pg_temp.kodex_v24_assert_isolation(text),
    pg_temp.kodex_v24_assert_s0_absent(text, oid),
    pg_temp.kodex_v24_assert_s1_absent(text, oid),
    pg_temp.kodex_v24_release_lock(),
    pg_temp.kodex_v24_row_shape_check_def(),
    pg_temp.kodex_v24_is_empty_observation(jsonb),
    pg_temp.kodex_v24_is_pure_reset_retry(jsonb),
    pg_temp.kodex_v24_is_valid_target_commit_leaf(text, text, boolean),
    pg_temp.kodex_v24_check_target_payload_residuals(text, jsonb),
    pg_temp.kodex_v24_verify_patch_authorized_diff(text, text, jsonb, jsonb, integer, bigint)
FROM PUBLIC;
