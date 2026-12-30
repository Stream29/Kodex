-- PostgreSQL 17, offline only, trusted owner, single direct psql session (no pool).
-- Paired wrapper for Kodex v32 -> v33. Reuses ../v31-to-v32.sql (v32 verify-only) and
-- ../v32-to-v33.sql without copying DDL. Does NOT create a rollback seal on v33.
-- Run with AUTOCOMMIT=on, NO -1/--single-transaction, NO outer BEGIN:
--   \i scripts/maintenance/v32-to-v33/upgrade.sql
-- (after explicitly setting target_schema, app_role, read_only_role, lock_timeout,
--  statement_timeout, operation_id, and isolation_receipt_ref; see README.md).
-- Never run against an already-opened-write v33 database expecting rollback eligibility.
\set ON_ERROR_STOP on
\set ON_ERROR_ROLLBACK off

\if :{?AUTOCOMMIT}
    \if :AUTOCOMMIT
    \else
        DO $reject_autocommit$ BEGIN
            RAISE EXCEPTION 'upgrade.sql requires psql AUTOCOMMIT=on (refusing to risk committing caller transaction)';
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

-- A transaction-local marker must expire between these two statements. Never
-- issue BEGIN/COMMIT inside a caller's transaction, even under psql -1.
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
       pg_catalog.set_config('lock_timeout', :'lock_timeout', true) AS pair_cfg_lt,
       pg_catalog.set_config('statement_timeout', :'statement_timeout', true) AS pair_cfg_st \gset

DO $pair_preflight_env$
DECLARE
    v_schema TEXT := nullif(pg_catalog.current_setting('kodex_v33_pair.target_schema', true), '');
    v_app TEXT := nullif(pg_catalog.current_setting('kodex_v33_pair.app_role', true), '');
    v_ro TEXT := nullif(pg_catalog.current_setting('kodex_v33_pair.read_only_role', true), '');
    v_op TEXT := pg_catalog.current_setting('kodex_v33_pair.operation_id', true);
    v_iso TEXT := pg_catalog.current_setting('kodex_v33_pair.isolation_receipt_ref', true);
    v_srv_num INTEGER := pg_catalog.current_setting('server_version_num')::integer;
    v_ns OID;
    v_ns_owner OID;
    v_temp_ns OID := pg_catalog.pg_my_temp_schema();
    v_bad_grantee TEXT;
    v_bad_refs TEXT[] := ARRAY[
        'true', 'false', 'yes', 'no', 'on', 'off', '1', '0', 'none', 'null', 'nil',
        'n/a', 'na', 'todo', 'tbd', 'default', 'placeholder', 'example', 'test',
        'dummy', 'unknown', 'pending'
    ];
BEGIN
    IF v_srv_num < 170000 OR v_srv_num >= 180000 THEN
        RAISE EXCEPTION 'upgrade.sql requires PostgreSQL 17; found server_version_num=%', v_srv_num;
    END IF;
    IF pg_catalog.current_setting('standard_conforming_strings') IS DISTINCT FROM 'on' THEN
        RAISE EXCEPTION 'upgrade.sql requires standard_conforming_strings = on';
    END IF;
    IF pg_catalog.current_setting('transaction_isolation') IS DISTINCT FROM 'read committed' THEN
        RAISE EXCEPTION 'upgrade.sql requires READ COMMITTED isolation';
    END IF;
    IF pg_catalog.current_setting('transaction_read_only') IS DISTINCT FROM 'off' THEN
        RAISE EXCEPTION 'upgrade.sql requires a read-write session';
    END IF;
    IF pg_catalog.current_setting('row_security') IS DISTINCT FROM 'on' THEN
        RAISE EXCEPTION 'upgrade.sql requires row_security = on';
    END IF;
    IF NOT coalesce((SELECT setting::bigint > 0 FROM pg_catalog.pg_settings WHERE name = 'lock_timeout'), FALSE) THEN
        RAISE EXCEPTION 'upgrade.sql requires a finite positive lock_timeout';
    END IF;
    IF NOT coalesce((SELECT setting::bigint > 0 FROM pg_catalog.pg_settings WHERE name = 'statement_timeout'), FALSE) THEN
        RAISE EXCEPTION 'upgrade.sql requires a finite positive statement_timeout';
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
    IF v_temp_ns <> 0 AND EXISTS (
        SELECT FROM pg_catalog.pg_class c
        WHERE c.relnamespace = v_temp_ns
          AND c.relname IN ('kodex_v33_rollback_seal', 'kodex_v33_pair_pre')
    ) THEN
        RAISE EXCEPTION 'Conflicting session temp table already exists; close session and reconcile before retrying';
    END IF;
    IF v_temp_ns <> 0 AND EXISTS (
        SELECT FROM pg_catalog.pg_proc p
        WHERE p.pronamespace = v_temp_ns
          AND p.proname = 'kodex_v33_pair_hash_row'
    ) THEN
        RAISE EXCEPTION 'Conflicting session temp function kodex_v33_pair_hash_row already exists';
    END IF;
END
$pair_preflight_env$;

-- Fixed lock order: schema_version -> cloud_providers -> agents -> (v33 only) agent_compact_receipts.
LOCK TABLE ONLY :"target_schema".schema_version IN ACCESS EXCLUSIVE MODE;

DO $pair_check_version$
DECLARE
    v_ns OID := (SELECT oid FROM pg_catalog.pg_namespace WHERE nspname = pg_catalog.current_schema());
    v_owner_oid OID := (SELECT oid FROM pg_catalog.pg_roles WHERE rolname = current_user);
    v_actual JSONB;
    v_prior INTEGER;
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
    SELECT version INTO STRICT v_prior FROM schema_version WHERE singleton IS TRUE;
    IF v_prior NOT IN (32, 33) THEN
        RAISE EXCEPTION 'Expected schema v32 (upgrade) or v33 (verify only); found v%', v_prior;
    END IF;
    PERFORM pg_catalog.set_config('kodex_v33_pair.prior_version', v_prior::text, true);
END
$pair_check_version$;

-- Own branch variable (never depend on :upgrade or :standalone written by \ir scripts).
SELECT (pg_catalog.current_setting('kodex_v33_pair.prior_version') = '32') AS pair_is_v32 \gset

DO $pair_check_target_tables$
DECLARE
    v_ns OID := (SELECT oid FROM pg_catalog.pg_namespace WHERE nspname = pg_catalog.current_schema());
    v_owner_oid OID := (SELECT oid FROM pg_catalog.pg_roles WHERE rolname = current_user);
    v_prior INTEGER := pg_catalog.current_setting('kodex_v33_pair.prior_version')::integer;
BEGIN
    IF NOT EXISTS (
        SELECT FROM pg_catalog.pg_class c
        WHERE c.relnamespace = v_ns AND c.relname = 'cloud_providers'
          AND c.relkind = 'r' AND c.relpersistence = 'p'
          AND NOT c.relrowsecurity
          AND c.relowner = v_owner_oid
          AND NOT EXISTS (SELECT FROM pg_catalog.pg_inherits i WHERE i.inhrelid = c.oid OR i.inhparent = c.oid)
    ) THEN
        RAISE EXCEPTION 'Missing or invalid owner-controlled ordinary cloud_providers table';
    END IF;
    IF NOT EXISTS (
        SELECT FROM pg_catalog.pg_class c
        WHERE c.relnamespace = v_ns AND c.relname = 'agents'
          AND c.relkind = 'r' AND c.relpersistence = 'p'
          AND c.relrowsecurity AND c.relforcerowsecurity
          AND c.relowner = v_owner_oid
          AND NOT EXISTS (SELECT FROM pg_catalog.pg_inherits i WHERE i.inhrelid = c.oid OR i.inhparent = c.oid)
    ) THEN
        RAISE EXCEPTION 'Missing or invalid owner-controlled FORCE RLS agents table';
    END IF;
    IF v_prior = 33 AND NOT EXISTS (
        SELECT FROM pg_catalog.pg_class c
        WHERE c.relnamespace = v_ns AND c.relname = 'agent_compact_receipts'
          AND c.relkind = 'r' AND c.relpersistence = 'p'
          AND NOT c.relrowsecurity
          AND c.relowner = v_owner_oid
          AND NOT EXISTS (SELECT FROM pg_catalog.pg_inherits i WHERE i.inhrelid = c.oid OR i.inhparent = c.oid)
    ) THEN
        RAISE EXCEPTION 'Missing or invalid owner-controlled ordinary agent_compact_receipts table on v33';
    END IF;
END
$pair_check_target_tables$;

\if :pair_is_v32
    LOCK TABLE ONLY :"target_schema".cloud_providers IN ACCESS EXCLUSIVE MODE;
    LOCK TABLE ONLY :"target_schema".agents IN SHARE ROW EXCLUSIVE MODE;

    DO $pair_v32_side_effect_and_isolation_checks$
    DECLARE
        v_ns OID := (SELECT oid FROM pg_catalog.pg_namespace WHERE nspname = pg_catalog.current_schema());
        v_sv_oid OID;
        v_providers_oid OID;
        v_agents_oid OID;
        v_bad_trig TEXT;
    BEGIN
        IF EXISTS (SELECT 1 FROM pg_catalog.pg_prepared_xacts) THEN
            RAISE EXCEPTION 'Unresolved prepared transactions exist; refusing to upgrade or issue rollback seal';
        END IF;
        IF EXISTS (
            SELECT 1 FROM pg_catalog.pg_stat_activity a
            WHERE a.pid <> pg_catalog.pg_backend_pid()
              AND a.datname = pg_catalog.current_database()
        ) THEN
            RAISE EXCEPTION 'Other active connections exist on target database; stop all writers/clients before upgrade';
        END IF;
        IF EXISTS (
            SELECT 1 FROM pg_catalog.pg_event_trigger e
            WHERE e.evtenabled <> 'D'
        ) THEN
            RAISE EXCEPTION 'Enabled DDL event trigger exists; refusing to run migration with hidden side effects';
        END IF;

        SELECT c.oid INTO STRICT v_sv_oid FROM pg_catalog.pg_class c WHERE c.relnamespace = v_ns AND c.relname = 'schema_version';
        SELECT c.oid INTO STRICT v_providers_oid FROM pg_catalog.pg_class c WHERE c.relnamespace = v_ns AND c.relname = 'cloud_providers';
        SELECT c.oid INTO STRICT v_agents_oid FROM pg_catalog.pg_class c WHERE c.relnamespace = v_ns AND c.relname = 'agents';

        IF EXISTS (
            SELECT 1 FROM pg_catalog.pg_inherits i
            WHERE i.inhrelid IN (v_sv_oid, v_providers_oid, v_agents_oid)
               OR i.inhparent IN (v_sv_oid, v_providers_oid, v_agents_oid)
        ) THEN
            RAISE EXCEPTION 'Unexpected inheritance dependency on migration target tables';
        END IF;
        IF EXISTS (
            SELECT 1 FROM pg_catalog.pg_rewrite r
            WHERE r.ev_class IN (v_sv_oid, v_providers_oid, v_agents_oid)
        ) THEN
            RAISE EXCEPTION 'Unexpected rewrite rule on migration target tables';
        END IF;
        SELECT pg_catalog.format('%I.%I', c.relname, t.tgname) INTO v_bad_trig
        FROM pg_catalog.pg_trigger t
        JOIN pg_catalog.pg_class c ON c.oid = t.tgrelid
        LEFT JOIN pg_catalog.pg_proc p ON p.oid = t.tgfoid
        WHERE NOT t.tgisinternal
          AND t.tgrelid IN (v_sv_oid, v_providers_oid, v_agents_oid)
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
            RAISE EXCEPTION 'Unexpected or disabled trigger on target table: %', v_bad_trig;
        END IF;
        IF EXISTS (
            SELECT 1 FROM pg_catalog.pg_attribute a
            WHERE a.attrelid = v_providers_oid AND a.attname = 'binding_generation' AND NOT a.attisdropped
        ) OR EXISTS (
            SELECT 1 FROM pg_catalog.pg_constraint k
            WHERE k.conrelid = v_providers_oid AND k.conname = 'chk_cloud_providers_binding_generation'
        ) OR EXISTS (
            SELECT 1 FROM pg_catalog.pg_class c
            WHERE c.relnamespace = v_ns AND c.relname = 'agent_compact_receipts'
        ) THEN
            RAISE EXCEPTION 'Unexpected pre-existing v33 objects on v32';
        END IF;
    END
    $pair_v32_side_effect_and_isolation_checks$;

    -- Verified v32 only: reuse ../v31-to-v32.sql strictly in its verify-only branch (zero writes).
    \ir ../v31-to-v32.sql

    -- Guard again against any version drift after included verify-only script.
    DO $pair_confirm_still_v32$
    BEGIN
        IF (SELECT count(*) FROM schema_version) <> 1
           OR NOT EXISTS (SELECT 1 FROM schema_version WHERE singleton IS TRUE AND version = 32) THEN
            RAISE EXCEPTION 'Expected schema_version = 32 before upgrade';
        END IF;
    END
    $pair_confirm_still_v32$;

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

    CREATE TEMP TABLE kodex_v33_pair_pre (
        id SMALLINT PRIMARY KEY CHECK (id = 1),
        upgrade_xid XID8 NOT NULL,
        providers_count BIGINT NOT NULL,
        providers_base_c1 NUMERIC NOT NULL,
        providers_base_c2 NUMERIC NOT NULL,
        providers_base_c3 NUMERIC NOT NULL,
        agents_count BIGINT NOT NULL
    ) ON COMMIT DROP;

    DO $pair_capture_pre_and_xid$
    DECLARE
        v_xid XID8;
        v_xmin XID8;
        v_pcnt BIGINT;
        v_c1 NUMERIC;
        v_c2 NUMERIC;
        v_c3 NUMERIC;
        v_acnt BIGINT;
    BEGIN
        v_xid := pg_catalog.pg_current_xact_id();
        v_xmin := pg_catalog.pg_snapshot_xmin(pg_catalog.pg_current_snapshot());
        IF v_xmin::text::numeric < v_xid::text::numeric THEN
            RAISE EXCEPTION 'Older active transaction detected (snapshot xmin % < upgrade xid %); refusing to upgrade', v_xmin, v_xid;
        END IF;
        PERFORM pg_catalog.pg_stat_clear_snapshot();
        IF EXISTS (SELECT 1 FROM pg_catalog.pg_prepared_xacts) THEN
            RAISE EXCEPTION 'Unresolved prepared transactions exist after XID assignment; refusing to upgrade';
        END IF;
        IF EXISTS (
            SELECT 1 FROM pg_catalog.pg_stat_activity a
            WHERE a.pid <> pg_catalog.pg_backend_pid()
              AND a.datname = pg_catalog.current_database()
        ) THEN
            RAISE EXCEPTION 'Other active connections appeared on target database; refusing to upgrade';
        END IF;

        -- Hash secret columns before JSON assembly so no plaintext secrets enter checksums or the seal.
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

        SELECT count(*)::bigint INTO v_acnt FROM agents;

        INSERT INTO pg_temp.kodex_v33_pair_pre (
            id, upgrade_xid, providers_count, providers_base_c1, providers_base_c2, providers_base_c3, agents_count
        ) VALUES (
            1, v_xid, v_pcnt, v_c1, v_c2, v_c3, v_acnt
        );
    END
    $pair_capture_pre_and_xid$;

    -- Reuse canonical v32 -> v33 migration without copying DDL or skipping checks.
    \ir ../v32-to-v33.sql

    -- Session-scoped seal persists ONLY across commit in this exact psql session.
    -- Close this psql connection before releasing traffic so the seal is destroyed.
    CREATE TEMP TABLE kodex_v33_rollback_seal (
        id SMALLINT PRIMARY KEY CHECK (id = 1),
        operation_id TEXT NOT NULL,
        isolation_receipt_ref TEXT NOT NULL,
        owner_role TEXT NOT NULL,
        owner_oid OID NOT NULL,
        session_user_name TEXT NOT NULL,
        session_user_oid OID NOT NULL,
        database_name TEXT NOT NULL,
        database_oid OID NOT NULL,
        schema_name TEXT NOT NULL,
        schema_oid OID NOT NULL,
        app_role TEXT NOT NULL,
        app_role_oid OID,
        read_only_role TEXT NOT NULL,
        read_only_role_oid OID,
        schema_version_oid OID NOT NULL,
        cloud_providers_oid OID NOT NULL,
        agents_oid OID NOT NULL,
        agent_compact_receipts_oid OID NOT NULL,
        binding_generation_attnum INT2 NOT NULL,
        chk_binding_gen_oid OID NOT NULL,
        upgrade_xid XID8 NOT NULL,
        backend_pid INT4 NOT NULL,
        backend_start TIMESTAMPTZ NOT NULL,
        providers_count BIGINT NOT NULL,
        providers_base_c1 NUMERIC NOT NULL,
        providers_base_c2 NUMERIC NOT NULL,
        providers_base_c3 NUMERIC NOT NULL,
        providers_gen_c1 NUMERIC NOT NULL,
        providers_gen_c2 NUMERIC NOT NULL,
        providers_gen_c3 NUMERIC NOT NULL,
        agents_count BIGINT NOT NULL,
        consumed BOOLEAN NOT NULL DEFAULT FALSE,
        consumed_at_xid XID8
    ) ON COMMIT PRESERVE ROWS;

    REVOKE ALL PRIVILEGES ON TABLE pg_temp.kodex_v33_rollback_seal FROM PUBLIC;

    DO $pair_seal_post_v33$
    DECLARE
        v_schema TEXT := pg_catalog.current_schema();
        v_ns OID := (SELECT oid FROM pg_catalog.pg_namespace WHERE nspname = v_schema);
        v_app TEXT := coalesce(nullif(pg_catalog.current_setting('kodex_v33_pair.app_role', true), ''), '');
        v_ro TEXT := coalesce(nullif(pg_catalog.current_setting('kodex_v33_pair.read_only_role', true), ''), '');
        v_pre RECORD;
        v_xid XID8;
        v_xmin XID8;
        v_pcnt BIGINT;
        v_c1 NUMERIC;
        v_c2 NUMERIC;
        v_c3 NUMERIC;
        v_gdistinct BIGINT;
        v_gc1 NUMERIC;
        v_gc2 NUMERIC;
        v_gc3 NUMERIC;
        v_acnt BIGINT;
        v_sv_oid OID;
        v_providers_oid OID;
        v_agents_oid OID;
        v_receipts_oid OID;
        v_bg_attnum INT2;
        v_chk_oid OID;
        v_backend_start TIMESTAMPTZ;
    BEGIN
        SELECT * INTO STRICT v_pre FROM pg_temp.kodex_v33_pair_pre WHERE id = 1;
        v_xid := pg_catalog.pg_current_xact_id();
        v_xmin := pg_catalog.pg_snapshot_xmin(pg_catalog.pg_current_snapshot());
        IF v_xid IS DISTINCT FROM v_pre.upgrade_xid THEN
            RAISE EXCEPTION 'Unexpected transaction XID change during upgrade (% -> %)', v_pre.upgrade_xid, v_xid;
        END IF;
        IF v_xmin::text::numeric < v_xid::text::numeric THEN
            RAISE EXCEPTION 'Older active transaction detected before commit (snapshot xmin % < upgrade xid %)', v_xmin, v_xid;
        END IF;
        IF EXISTS (SELECT 1 FROM pg_catalog.pg_prepared_xacts) THEN
            RAISE EXCEPTION 'Unresolved prepared transactions exist before commit';
        END IF;
        IF EXISTS (
            SELECT 1 FROM pg_catalog.pg_stat_activity a
            WHERE a.pid <> pg_catalog.pg_backend_pid()
              AND a.datname = pg_catalog.current_database()
        ) THEN
            RAISE EXCEPTION 'Other active connections appeared on target database before commit';
        END IF;
        IF (SELECT count(*) FROM schema_version) <> 1
           OR NOT EXISTS (SELECT 1 FROM schema_version WHERE singleton IS TRUE AND version = 33) THEN
            RAISE EXCEPTION 'Expected single v33 schema_version row after upgrade';
        END IF;
        IF EXISTS (SELECT 1 FROM agent_compact_receipts) THEN
            RAISE EXCEPTION 'agent_compact_receipts must be empty immediately after upgrade';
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

        IF (v_pcnt, v_c1, v_c2, v_c3) IS DISTINCT FROM (v_pre.providers_count, v_pre.providers_base_c1, v_pre.providers_base_c2, v_pre.providers_base_c3) THEN
            RAISE EXCEPTION 'Post-upgrade cloud_providers base columns drifted from pre-upgrade digest';
        END IF;
        IF v_gdistinct <> v_pcnt OR EXISTS (
            SELECT 1 FROM cloud_providers
            WHERE binding_generation IS NULL OR binding_generation = '' OR binding_generation ~ '[[:space:]]'
        ) THEN
            RAISE EXCEPTION 'Invalid or non-unique binding_generation after upgrade';
        END IF;

        SELECT count(*)::bigint INTO v_acnt FROM agents;
        IF v_acnt IS DISTINCT FROM v_pre.agents_count THEN
            RAISE EXCEPTION 'Post-upgrade agents row count changed';
        END IF;

        SELECT c.oid INTO STRICT v_sv_oid FROM pg_catalog.pg_class c WHERE c.relnamespace = v_ns AND c.relname = 'schema_version';
        SELECT c.oid INTO STRICT v_providers_oid FROM pg_catalog.pg_class c WHERE c.relnamespace = v_ns AND c.relname = 'cloud_providers';
        SELECT c.oid INTO STRICT v_agents_oid FROM pg_catalog.pg_class c WHERE c.relnamespace = v_ns AND c.relname = 'agents';
        SELECT c.oid INTO STRICT v_receipts_oid FROM pg_catalog.pg_class c WHERE c.relnamespace = v_ns AND c.relname = 'agent_compact_receipts';
        SELECT a.attnum INTO STRICT v_bg_attnum
        FROM pg_catalog.pg_attribute a
        WHERE a.attrelid = v_providers_oid AND a.attname = 'binding_generation' AND NOT a.attisdropped;
        SELECT k.oid INTO STRICT v_chk_oid
        FROM pg_catalog.pg_constraint k
        WHERE k.conrelid = v_providers_oid AND k.conname = 'chk_cloud_providers_binding_generation';
        SELECT a.backend_start INTO STRICT v_backend_start
        FROM pg_catalog.pg_stat_activity a
        WHERE a.pid = pg_catalog.pg_backend_pid();

        PERFORM pg_catalog.pg_stat_clear_snapshot();
        IF EXISTS (SELECT FROM pg_catalog.pg_stat_activity
                   WHERE datname = pg_catalog.current_database() AND pid <> pg_catalog.pg_backend_pid())
           OR EXISTS (SELECT FROM pg_catalog.pg_prepared_xacts) THEN
            RAISE EXCEPTION 'Isolation lost before issuing the rollback seal';
        END IF;
        INSERT INTO pg_temp.kodex_v33_rollback_seal (
            id, operation_id, isolation_receipt_ref,
            owner_role, owner_oid, session_user_name, session_user_oid,
            database_name, database_oid, schema_name, schema_oid,
            app_role, app_role_oid, read_only_role, read_only_role_oid,
            schema_version_oid, cloud_providers_oid, agents_oid, agent_compact_receipts_oid,
            binding_generation_attnum, chk_binding_gen_oid,
            upgrade_xid, backend_pid, backend_start,
            providers_count, providers_base_c1, providers_base_c2, providers_base_c3,
            providers_gen_c1, providers_gen_c2, providers_gen_c3, agents_count,
            consumed, consumed_at_xid
        ) VALUES (
            1,
            pg_catalog.current_setting('kodex_v33_pair.operation_id'),
            pg_catalog.current_setting('kodex_v33_pair.isolation_receipt_ref'),
            current_user,
            (SELECT oid FROM pg_catalog.pg_roles WHERE rolname = current_user),
            session_user,
            (SELECT oid FROM pg_catalog.pg_roles WHERE rolname = session_user),
            pg_catalog.current_database(),
            (SELECT oid FROM pg_catalog.pg_database WHERE datname = pg_catalog.current_database()),
            v_schema,
            v_ns,
            v_app,
            CASE WHEN v_app = '' THEN NULL ELSE pg_catalog.to_regrole(v_app)::oid END,
            v_ro,
            CASE WHEN v_ro = '' THEN NULL ELSE pg_catalog.to_regrole(v_ro)::oid END,
            v_sv_oid, v_providers_oid, v_agents_oid, v_receipts_oid,
            v_bg_attnum, v_chk_oid,
            v_xid, pg_catalog.pg_backend_pid(), v_backend_start,
            v_pcnt, v_c1, v_c2, v_c3,
            v_gc1, v_gc2, v_gc3, v_acnt,
            FALSE, NULL
        );

        RAISE NOTICE 'v32 -> v33 upgrade committed pending seal (xid=%, providers=%, agents=%). Close this psql session before releasing traffic; rollback.sql is valid only as the immediate next transaction in this same session.', v_xid, v_pcnt, v_acnt;
    END
    $pair_seal_post_v33$;

    DROP FUNCTION pg_temp.kodex_v33_pair_hash_row(JSONB);
\else
    LOCK TABLE ONLY :"target_schema".cloud_providers IN SHARE MODE;
    LOCK TABLE ONLY :"target_schema".agents IN SHARE MODE;
    LOCK TABLE ONLY :"target_schema".agent_compact_receipts IN SHARE MODE;

    -- Already v33: run canonical verify-only path only. Never issue a rollback seal.
    \ir ../v32-to-v33.sql

    DO $pair_notice_v33$
    BEGIN
        RAISE NOTICE 'Schema is already v33: verify-only completed; NO rollback seal was issued.';
    END
    $pair_notice_v33$;
\endif

COMMIT;
