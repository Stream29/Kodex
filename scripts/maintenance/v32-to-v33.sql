-- PostgreSQL 17, offline only, as schema owner.
-- Run with:
--   psql "$OWNER_DSN" -X -v ON_ERROR_STOP=1 -1 \
--     -v target_schema=... -v app_role=... -v read_only_role=... \
--     [-v lock_timeout='30s'] [-v statement_timeout='420s'] \
--     -f scripts/maintenance/v32-to-v33.sql
-- Adds non-secret cloud_providers.binding_generation (distinct random UUID per existing row)
-- and private table agent_compact_receipts, enforces private-table revocation and app_role
-- DML grants, validates pre/post counts, checksums, and constraints, and CAS-advances
-- schema_version 32 -> 33. Re-running on v33 is strictly verify-only (zero writes).
\set ON_ERROR_STOP on
SELECT pg_catalog.set_config('kodex_v33.outer_tx', 'yes', true) AS marker \gset
SELECT pg_catalog.current_setting('kodex_v33.outer_tx', true) IS DISTINCT FROM 'yes' AS standalone \gset
\if :standalone
    BEGIN;
\endif

\if :{?target_schema}
\else
    SELECT pg_catalog.current_schema() AS target_schema \gset
\endif
\if :{?app_role}
\else
    SELECT coalesce(pg_catalog.to_regrole('kodex_app')::text, '') AS app_role \gset
\endif
\if :{?read_only_role}
\else
    \set read_only_role ''
\endif
\if :{?lock_timeout}
\else
    \set lock_timeout '30s'
\endif
\if :{?statement_timeout}
\else
    \set statement_timeout '420s'
\endif

SET LOCAL search_path = pg_catalog, pg_temp;
SET LOCAL row_security = on;

SELECT pg_catalog.set_config('kodex_v33.target_schema', :'target_schema', true) AS cfg_schema,
       pg_catalog.set_config('kodex_v33.app_role', :'app_role', true) AS cfg_app,
       pg_catalog.set_config('kodex_v33.read_only_role', :'read_only_role', true) AS cfg_ro,
       pg_catalog.set_config('kodex_v29.app_role', :'app_role', true) AS cfg_v29_app,
       pg_catalog.set_config('kodex_v29.ro_role', :'read_only_role', true) AS cfg_v29_ro,
       pg_catalog.set_config('lock_timeout', :'lock_timeout', true) AS cfg_lock_timeout,
       pg_catalog.set_config('statement_timeout', :'statement_timeout', true) AS cfg_stmt_timeout \gset

DO $preflight_env$
DECLARE
    v_schema TEXT := nullif(pg_catalog.current_setting('kodex_v33.target_schema', true), '');
    v_app TEXT := nullif(pg_catalog.current_setting('kodex_v33.app_role', true), '');
    v_ro TEXT := nullif(pg_catalog.current_setting('kodex_v33.read_only_role', true), '');
    v_ns OID;
    v_ns_owner OID;
    v_bad_grantee TEXT;
BEGIN
    IF pg_catalog.current_setting('standard_conforming_strings') IS DISTINCT FROM 'on' THEN
        RAISE EXCEPTION 'Migration requires standard_conforming_strings = on';
    END IF;
    IF pg_catalog.current_setting('transaction_isolation') IS DISTINCT FROM 'read committed' THEN
        RAISE EXCEPTION 'Migration requires READ COMMITTED isolation';
    END IF;
    IF pg_catalog.current_setting('transaction_read_only') IS DISTINCT FROM 'off' THEN
        RAISE EXCEPTION 'Migration requires a read-write session';
    END IF;
    IF pg_catalog.current_setting('lock_timeout') IN ('', '0') THEN
        RAISE EXCEPTION 'Migration requires a finite positive lock_timeout';
    END IF;
    IF pg_catalog.current_setting('statement_timeout') IN ('', '0') THEN
        RAISE EXCEPTION 'Migration requires a finite positive statement_timeout';
    END IF;
    IF pg_catalog.current_setting('row_security') IS DISTINCT FROM 'on' THEN
        RAISE EXCEPTION 'Migration requires row_security = on';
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
$preflight_env$;

-- Fixed lock order: schema_version -> cloud_providers -> agents.
LOCK TABLE ONLY :"target_schema".schema_version IN ACCESS EXCLUSIVE MODE;

DO $check_version$
DECLARE
    v_ns OID := (SELECT oid FROM pg_catalog.pg_namespace WHERE nspname = pg_catalog.current_schema());
    v_actual JSONB;
    v_prior INTEGER;
BEGIN
    IF NOT EXISTS (
        SELECT FROM pg_catalog.pg_class c
        WHERE c.relnamespace = v_ns AND c.relname = 'schema_version'
          AND c.relkind = 'r' AND c.relpersistence = 'p'
          AND NOT c.relrowsecurity
          AND c.relowner = current_user::regrole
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
    PERFORM pg_catalog.set_config('kodex_v33.prior_version', v_prior::text, true);
END
$check_version$;

SELECT version = 32 AS upgrade FROM schema_version \gset

DO $check_target_tables$
DECLARE
    v_ns OID := (SELECT oid FROM pg_catalog.pg_namespace WHERE nspname = pg_catalog.current_schema());
    v_prior INTEGER := pg_catalog.current_setting('kodex_v33.prior_version')::integer;
BEGIN
    IF NOT EXISTS (
        SELECT FROM pg_catalog.pg_class c
        WHERE c.relnamespace = v_ns AND c.relname = 'cloud_providers'
          AND c.relkind = 'r' AND c.relpersistence = 'p'
          AND NOT c.relrowsecurity
          AND c.relowner = current_user::regrole
          AND NOT EXISTS (SELECT FROM pg_catalog.pg_inherits i WHERE i.inhrelid = c.oid OR i.inhparent = c.oid)
    ) THEN
        RAISE EXCEPTION 'Missing or invalid owner-controlled ordinary cloud_providers table';
    END IF;
    IF NOT EXISTS (
        SELECT FROM pg_catalog.pg_class c
        WHERE c.relnamespace = v_ns AND c.relname = 'agents'
          AND c.relkind = 'r' AND c.relpersistence = 'p'
          AND c.relrowsecurity AND c.relforcerowsecurity
          AND c.relowner = current_user::regrole
          AND NOT EXISTS (SELECT FROM pg_catalog.pg_inherits i WHERE i.inhrelid = c.oid OR i.inhparent = c.oid)
    ) THEN
        RAISE EXCEPTION 'Missing or invalid owner-controlled FORCE RLS agents table';
    END IF;
    IF v_prior = 33 AND NOT EXISTS (
        SELECT FROM pg_catalog.pg_class c
        WHERE c.relnamespace = v_ns AND c.relname = 'agent_compact_receipts'
          AND c.relkind = 'r' AND c.relpersistence = 'p'
          AND NOT c.relrowsecurity
          AND c.relowner = current_user::regrole
          AND NOT EXISTS (SELECT FROM pg_catalog.pg_inherits i WHERE i.inhrelid = c.oid OR i.inhparent = c.oid)
    ) THEN
        RAISE EXCEPTION 'Missing or invalid owner-controlled ordinary agent_compact_receipts table on v33';
    END IF;
END
$check_target_tables$;

\if :upgrade
    LOCK TABLE ONLY :"target_schema".cloud_providers IN ACCESS EXCLUSIVE MODE;
    LOCK TABLE ONLY :"target_schema".agents IN SHARE ROW EXCLUSIVE MODE;
\else
    LOCK TABLE ONLY :"target_schema".cloud_providers IN SHARE MODE;
    LOCK TABLE ONLY :"target_schema".agents IN SHARE MODE;
    LOCK TABLE ONLY :"target_schema".agent_compact_receipts IN SHARE MODE;
\endif

-- Reuse canonical v29 isolation and reader privilege verification before any DDL.
\ir ../../backend/persistence/src/main/resources/cloud-v29-isolation.sql
\ir ../../backend/persistence/src/main/resources/cloud-v29-verify.sql

\if :upgrade
CREATE FUNCTION pg_temp.v33_hash_row(doc JSONB)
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

CREATE TEMP TABLE v33_expected_checksums (
    table_name TEXT PRIMARY KEY,
    row_count BIGINT NOT NULL,
    c1 NUMERIC NOT NULL,
    c2 NUMERIC NOT NULL,
    c3 NUMERIC NOT NULL
) ON COMMIT DROP;

DO $preflight_v32_and_snapshot$
DECLARE
    v_ns OID := (SELECT oid FROM pg_catalog.pg_namespace WHERE nspname = pg_catalog.current_schema());
    v_actual JSONB;
BEGIN
    SELECT pg_catalog.jsonb_object_agg(a.attname, t.typname::text || CASE WHEN a.attnotnull THEN '!' ELSE '' END)
    INTO v_actual
    FROM pg_catalog.pg_attribute a
    JOIN pg_catalog.pg_type t ON t.oid = a.atttypid
    WHERE a.attrelid = 'cloud_providers'::regclass AND a.attnum > 0 AND NOT a.attisdropped;
    IF v_actual IS DISTINCT FROM '{"owner_kind":"text!","tenant_id":"text","user_id":"text","id":"text!","label":"text!","protocol":"text!","capabilities_json":"text!","compaction_strategy_json":"text!","base_url":"text","api_key":"text","image_model":"text","extra_models_json":"text!","model_overrides_json":"text!","gemini_store":"bool","account_id":"text","email":"text","subscription_plan":"text","access_token":"text","refresh_token":"text","id_token":"text","expires_at":"timestamptz","last_refresh_at":"timestamptz","health":"text!","last_error":"text","created_at":"timestamptz!","updated_at":"timestamptz!"}'::jsonb THEN
        RAISE EXCEPTION 'Unexpected v32 cloud_providers column layout (binding_generation must not pre-exist)';
    END IF;

    IF EXISTS (
        SELECT FROM pg_catalog.pg_constraint k
        WHERE k.conrelid = 'cloud_providers'::regclass AND k.conname = 'chk_cloud_providers_binding_generation'
    ) OR EXISTS (
        SELECT FROM pg_catalog.pg_class c
        WHERE c.relnamespace = v_ns AND c.relname = 'agent_compact_receipts'
    ) THEN
        RAISE EXCEPTION 'Unexpected pre-existing v33 objects on v32';
    END IF;

    -- Hash secret columns before JSON assembly so raw keys/tokens never appear in checksum expressions.
    INSERT INTO pg_temp.v33_expected_checksums (table_name, row_count, c1, c2, c3)
    SELECT 'cloud_providers', count(*)::bigint,
           coalesce(sum(h.c1::numeric), 0), coalesce(sum(h.c2::numeric), 0), coalesce(sum(h.c3::numeric), 0)
    FROM cloud_providers p
    CROSS JOIN LATERAL pg_temp.v33_hash_row(pg_catalog.jsonb_build_array(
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

    INSERT INTO pg_temp.v33_expected_checksums (table_name, row_count, c1, c2, c3)
    SELECT 'agents', count(*)::bigint, 0, 0, 0 FROM agents;
END
$preflight_v32_and_snapshot$;

-- Shared v33 schema DDL (must exist in the same release tree).
\ir ../../backend/persistence/src/main/resources/cloud-v33.sql

DO $apply_v33_grants$
DECLARE
    v_schema TEXT := pg_catalog.current_schema();
    v_ns OID := (SELECT oid FROM pg_catalog.pg_namespace WHERE nspname = v_schema);
    v_app TEXT := nullif(pg_catalog.current_setting('kodex_v33.app_role', true), '');
    v_ro TEXT := nullif(pg_catalog.current_setting('kodex_v33.read_only_role', true), '');
    v_reader TEXT;
BEGIN
    EXECUTE pg_catalog.format('REVOKE ALL PRIVILEGES ON TABLE %I.agent_compact_receipts FROM PUBLIC', v_schema);
    FOR v_reader IN
        SELECT rolname FROM pg_catalog.pg_roles WHERE rolname = 'kodex_sql_ro'
        UNION SELECT v_ro
    LOOP
        CONTINUE WHEN v_reader IS NULL;
        EXECUTE pg_catalog.format('REVOKE ALL PRIVILEGES ON TABLE %I.agent_compact_receipts FROM %I', v_schema, v_reader);
    END LOOP;

    IF v_app IS NOT NULL THEN
        IF NOT EXISTS (
            SELECT FROM pg_catalog.pg_class c
            WHERE c.relnamespace = v_ns AND c.relname = 'agent_compact_receipts'
              AND pg_catalog.pg_has_role(v_app, c.relowner, 'USAGE')
        ) THEN
            EXECUTE pg_catalog.format('REVOKE ALL PRIVILEGES ON TABLE %I.agent_compact_receipts FROM %I', v_schema, v_app);
            EXECUTE pg_catalog.format('GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE %I.agent_compact_receipts TO %I', v_schema, v_app);
        END IF;
    END IF;
END
$apply_v33_grants$;

DO $reconcile_and_bump$
DECLARE
    v_exp RECORD;
    v_cnt BIGINT;
    v_distinct BIGINT;
    v_c1 NUMERIC;
    v_c2 NUMERIC;
    v_c3 NUMERIC;
    v_agents_cnt BIGINT;
    v_changed INTEGER;
BEGIN
    IF EXISTS (SELECT 1 FROM agent_compact_receipts) THEN
        RAISE EXCEPTION 'New v33 agent_compact_receipts table must be empty immediately after upgrade';
    END IF;

    SELECT * INTO STRICT v_exp FROM pg_temp.v33_expected_checksums WHERE table_name = 'cloud_providers';
    SELECT count(*)::bigint, count(DISTINCT p.binding_generation)::bigint,
           coalesce(sum(h.c1::numeric), 0), coalesce(sum(h.c2::numeric), 0), coalesce(sum(h.c3::numeric), 0)
    INTO v_cnt, v_distinct, v_c1, v_c2, v_c3
    FROM cloud_providers p
    CROSS JOIN LATERAL pg_temp.v33_hash_row(pg_catalog.jsonb_build_array(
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
    IF (v_cnt, v_c1, v_c2, v_c3) IS DISTINCT FROM (v_exp.row_count, v_exp.c1, v_exp.c2, v_exp.c3) THEN
        RAISE EXCEPTION 'Post-migration checksum mismatch on cloud_providers';
    END IF;
    IF v_distinct <> v_cnt OR EXISTS (
        SELECT 1 FROM cloud_providers
        WHERE binding_generation IS NULL
           OR binding_generation = ''
           OR binding_generation ~ '[[:space:]]'
    ) THEN
        RAISE EXCEPTION 'Invalid or non-unique binding_generation generated on cloud_providers';
    END IF;

    SELECT * INTO STRICT v_exp FROM pg_temp.v33_expected_checksums WHERE table_name = 'agents';
    SELECT count(*)::bigint INTO v_agents_cnt FROM agents;
    IF v_agents_cnt IS DISTINCT FROM v_exp.row_count THEN
        RAISE EXCEPTION 'Unexpected agents row count change during v32 -> v33';
    END IF;

    DROP FUNCTION pg_temp.v33_hash_row(JSONB);

    UPDATE schema_version SET version = 33 WHERE singleton IS TRUE AND version = 32;
    GET DIAGNOSTICS v_changed = ROW_COUNT;
    IF v_changed <> 1 THEN
        RAISE EXCEPTION 'Failed to advance schema_version from v32 to v33';
    END IF;
END
$reconcile_and_bump$;
\endif

-- Re-verify canonical v29 isolation, policies, views, functions, and reader privileges on v33.
\ir ../../backend/persistence/src/main/resources/cloud-v29-isolation.sql
\ir ../../backend/persistence/src/main/resources/cloud-v29-verify.sql

-- Post-migration & verify-only re-entry strict v33 validation.
DO $verify_v33_contracts$
DECLARE
    v_schema TEXT := pg_catalog.current_schema();
    v_ns OID := (SELECT oid FROM pg_catalog.pg_namespace WHERE nspname = v_schema);
    v_prev_path TEXT := pg_catalog.current_setting('search_path');
    v_default_coll OID := (
        SELECT oid FROM pg_catalog.pg_collation
        WHERE collnamespace = 'pg_catalog'::regnamespace AND collname = 'default'
    );
    v_providers_oid OID;
    v_agents_oid OID;
    v_receipts_oid OID;
    v_app TEXT := nullif(pg_catalog.current_setting('kodex_v33.app_role', true), '');
    v_ro TEXT := nullif(pg_catalog.current_setting('kodex_v33.read_only_role', true), '');
    v_all_privs TEXT := 'SELECT,INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER,MAINTAIN';
    v_reader TEXT;
    v_priv TEXT;
    v_actual JSONB;
BEGIN
    SELECT c.oid INTO v_providers_oid FROM pg_catalog.pg_class c WHERE c.relnamespace = v_ns AND c.relname = 'cloud_providers';
    SELECT c.oid INTO v_agents_oid FROM pg_catalog.pg_class c WHERE c.relnamespace = v_ns AND c.relname = 'agents';
    SELECT c.oid INTO v_receipts_oid FROM pg_catalog.pg_class c WHERE c.relnamespace = v_ns AND c.relname = 'agent_compact_receipts';
    IF v_providers_oid IS NULL OR v_agents_oid IS NULL OR v_receipts_oid IS NULL THEN
        RAISE EXCEPTION 'Missing required v33 relations';
    END IF;

    SELECT pg_catalog.jsonb_object_agg(a.attname, t.typname::text || CASE WHEN a.attnotnull THEN '!' ELSE '' END)
    INTO v_actual
    FROM pg_catalog.pg_attribute a JOIN pg_catalog.pg_type t ON t.oid = a.atttypid
    WHERE a.attrelid = v_providers_oid AND a.attnum > 0 AND NOT a.attisdropped;
    IF v_actual IS DISTINCT FROM '{"owner_kind":"text!","tenant_id":"text","user_id":"text","id":"text!","label":"text!","protocol":"text!","capabilities_json":"text!","compaction_strategy_json":"text!","base_url":"text","api_key":"text","image_model":"text","extra_models_json":"text!","model_overrides_json":"text!","gemini_store":"bool","account_id":"text","email":"text","subscription_plan":"text","access_token":"text","refresh_token":"text","id_token":"text","expires_at":"timestamptz","last_refresh_at":"timestamptz","health":"text!","last_error":"text","created_at":"timestamptz!","updated_at":"timestamptz!","binding_generation":"text!"}'::jsonb THEN
        RAISE EXCEPTION 'Unexpected v33 cloud_providers column layout';
    END IF;

    SELECT pg_catalog.jsonb_object_agg(a.attname, t.typname::text || CASE WHEN a.attnotnull THEN '!' ELSE '' END)
    INTO v_actual
    FROM pg_catalog.pg_attribute a JOIN pg_catalog.pg_type t ON t.oid = a.atttypid
    WHERE a.attrelid = v_receipts_oid AND a.attnum > 0 AND NOT a.attisdropped;
    IF v_actual IS DISTINCT FROM '{"agent_id":"int4!","command_id":"text!","target_revert_clock":"int8","executed_revert_clock":"int8!","resume_intent":"text!","outcome_kind":"text!","checkpoint_index":"int8","unchanged_reason":"text","execution_followup":"text!","created_at":"timestamptz!"}'::jsonb THEN
        RAISE EXCEPTION 'Unexpected v33 agent_compact_receipts column layout';
    END IF;

    -- Deparse defaults and CHECK constraints under pg_catalog first so shadowed operators/functions cannot pass.
    PERFORM pg_catalog.set_config('search_path', 'pg_catalog, pg_temp', true);
    BEGIN
        IF NOT EXISTS (
            SELECT FROM pg_catalog.pg_attribute a
            JOIN pg_catalog.pg_attrdef d ON d.adrelid = a.attrelid AND d.adnum = a.attnum
            WHERE a.attrelid = v_providers_oid AND a.attname = 'binding_generation'
              AND NOT a.attisdropped AND a.attnotnull
              AND a.attidentity = '' AND a.attgenerated = '' AND a.attinhcount = 0
              AND a.atttypid = 'pg_catalog.text'::pg_catalog.regtype
              AND a.attcollation = v_default_coll
              AND pg_catalog.pg_get_expr(d.adbin, d.adrelid) = '(gen_random_uuid())::text'
        ) OR NOT EXISTS (
            SELECT FROM pg_catalog.pg_constraint k
            WHERE k.conrelid = v_providers_oid AND k.conname = 'chk_cloud_providers_binding_generation'
              AND k.contype = 'c' AND k.convalidated AND NOT k.condeferrable AND NOT k.condeferred
              AND pg_catalog.pg_get_constraintdef(k.oid) =
                  'CHECK (((binding_generation <> ''''::text) AND (binding_generation !~ ''[[:space:]]''::text)))'
        ) THEN
            RAISE EXCEPTION 'Missing or invalid cloud_providers.binding_generation default or CHECK constraint';
        END IF;

        IF EXISTS (
            SELECT FROM pg_catalog.pg_attribute a
            WHERE a.attrelid = v_receipts_oid AND a.attnum > 0 AND NOT a.attisdropped
              AND (a.attidentity <> '' OR a.attgenerated <> '' OR a.attinhcount <> 0
                   OR (a.attname <> 'created_at' AND a.atthasdef))
        ) OR NOT EXISTS (
            SELECT FROM pg_catalog.pg_attribute a
            JOIN pg_catalog.pg_attrdef d ON d.adrelid = a.attrelid AND d.adnum = a.attnum
            WHERE a.attrelid = v_receipts_oid AND a.attname = 'created_at' AND NOT a.attisdropped
              AND pg_catalog.pg_get_expr(d.adbin, d.adrelid) = 'now()'
        ) OR EXISTS (
            SELECT FROM pg_catalog.pg_attribute a
            WHERE a.attrelid = v_receipts_oid
              AND a.attname IN ('command_id', 'resume_intent', 'outcome_kind', 'unchanged_reason', 'execution_followup')
              AND NOT a.attisdropped
              AND (a.atttypid <> 'pg_catalog.text'::pg_catalog.regtype OR a.attcollation <> v_default_coll)
        ) THEN
            RAISE EXCEPTION 'Invalid default, generation, inheritance or collation on v33 agent_compact_receipts';
        END IF;

        IF (SELECT count(*) FROM pg_catalog.pg_constraint k WHERE k.conrelid = v_receipts_oid AND k.contype = 'c') <> 7
           OR (SELECT count(*) FROM pg_catalog.pg_constraint k WHERE k.conrelid = v_receipts_oid AND k.contype = 'p') <> 1
           OR (SELECT count(*) FROM pg_catalog.pg_constraint k WHERE k.conrelid = v_receipts_oid AND k.contype = 'u') <> 0
           OR (SELECT count(*) FROM pg_catalog.pg_constraint k WHERE k.conrelid = v_receipts_oid AND k.contype = 'f') <> 1
           OR (
               SELECT count(*) FROM (VALUES
                   ('agent_compact_receipts_command_id_check',
                       'CHECK ((command_id ~ ''[^[:space:]]''::text))'),
                   ('agent_compact_receipts_target_revert_clock_check',
                       'CHECK (((target_revert_clock IS NULL) OR (target_revert_clock >= 0)))'),
                   ('agent_compact_receipts_executed_revert_clock_check',
                       'CHECK ((executed_revert_clock >= 0))'),
                   ('agent_compact_receipts_resume_intent_check',
                       'CHECK ((resume_intent = ANY (ARRAY[''preserve''::text, ''resume''::text, ''park''::text])))'),
                   ('agent_compact_receipts_outcome_kind_check',
                       'CHECK ((outcome_kind = ANY (ARRAY[''compacted''::text, ''unchanged''::text])))'),
                   ('agent_compact_receipts_outcome_shape_check',
                       'CHECK ((((outcome_kind = ''compacted''::text) AND (checkpoint_index IS NOT NULL) AND (checkpoint_index > 0) AND (unchanged_reason IS NULL)) OR ((outcome_kind = ''unchanged''::text) AND (checkpoint_index IS NULL) AND (unchanged_reason IS NOT NULL) AND (unchanged_reason ~ ''[^[:space:]]''::text))))'),
                   ('agent_compact_receipts_followup_check',
                       'CHECK ((execution_followup = ANY (ARRAY[''continued''::text, ''parked''::text, ''blocked''::text])))')
               ) AS spec(con, def)
               WHERE EXISTS (
                   SELECT FROM pg_catalog.pg_constraint k
                   WHERE k.conrelid = v_receipts_oid AND k.conname = spec.con
                     AND k.contype = 'c' AND k.convalidated AND NOT k.condeferrable AND NOT k.condeferred
                     AND pg_catalog.pg_get_constraintdef(k.oid) = spec.def
               )
           ) <> 7
           OR NOT EXISTS (
               SELECT FROM pg_catalog.pg_constraint k
               JOIN pg_catalog.pg_index x ON x.indexrelid = k.conindid AND x.indrelid = v_receipts_oid
               JOIN pg_catalog.pg_class i ON i.oid = x.indexrelid
               JOIN pg_catalog.pg_am am ON am.oid = i.relam
               WHERE k.conrelid = v_receipts_oid AND k.conname = 'agent_compact_receipts_pkey'
                 AND k.contype = 'p' AND k.convalidated AND NOT k.condeferrable AND NOT k.condeferred
                 AND i.relname = 'agent_compact_receipts_pkey'
                 AND x.indisprimary AND x.indisunique AND x.indisvalid AND x.indisready AND x.indislive
                 AND am.amname = 'btree' AND x.indexprs IS NULL AND x.indpred IS NULL
                 AND x.indnkeyatts = 2 AND x.indnatts = 2
                 AND (
                     SELECT pg_catalog.array_agg(a.attname::text ORDER BY u.ord)
                     FROM pg_catalog.unnest(x.indkey::int2[]) WITH ORDINALITY AS u(attnum, ord)
                     JOIN pg_catalog.pg_attribute a ON a.attrelid = v_receipts_oid AND a.attnum = u.attnum AND NOT a.attisdropped
                 ) = ARRAY['agent_id', 'command_id']::text[]
                 AND (SELECT pg_catalog.array_agg(u.opt ORDER BY u.ord) FROM pg_catalog.unnest(x.indoption::int2[]) WITH ORDINALITY AS u(opt, ord)) = ARRAY[0::int2, 0::int2]
                 AND NOT EXISTS (
                     SELECT FROM pg_catalog.unnest(x.indkey::int2[]) WITH ORDINALITY AS u(attnum, ord)
                     LEFT JOIN pg_catalog.unnest(x.indcollation::oid[]) WITH ORDINALITY AS c(coll, ord) ON c.ord = u.ord
                     LEFT JOIN pg_catalog.pg_opclass op ON op.oid = (
                         SELECT o.opc FROM pg_catalog.unnest(x.indclass::oid[]) WITH ORDINALITY AS o(opc, ord) WHERE o.ord = u.ord
                     )
                     LEFT JOIN pg_catalog.pg_attribute a ON a.attrelid = v_receipts_oid AND a.attnum = u.attnum AND NOT a.attisdropped
                     WHERE a.attnum IS NULL OR c.coll IS NULL OR a.attcollation IS DISTINCT FROM c.coll
                        OR op.oid IS NULL OR op.opcnamespace IS DISTINCT FROM 'pg_catalog'::regnamespace
                        OR op.opcmethod IS DISTINCT FROM am.oid OR op.opcintype IS DISTINCT FROM a.atttypid
                        OR NOT op.opcdefault
                 )
           )
           OR NOT EXISTS (
               SELECT FROM pg_catalog.pg_constraint k
               JOIN pg_catalog.pg_attribute sa ON sa.attrelid = v_receipts_oid AND sa.attname = 'agent_id' AND NOT sa.attisdropped
               JOIN pg_catalog.pg_attribute ta ON ta.attrelid = v_agents_oid AND ta.attname = 'agent_id' AND NOT ta.attisdropped
               WHERE k.conrelid = v_receipts_oid AND k.confrelid = v_agents_oid
                 AND k.conname = 'agent_compact_receipts_agent_id_fkey'
                 AND k.contype = 'f' AND k.convalidated AND NOT k.condeferrable AND NOT k.condeferred
                 AND k.confdeltype = 'c'
                 AND k.conkey = ARRAY[sa.attnum] AND k.confkey = ARRAY[ta.attnum]
                 AND sa.atttypid = ta.atttypid
           ) THEN
            RAISE EXCEPTION 'Missing or invalid agent_compact_receipts PK/FK/CHECK constraints';
        END IF;
    EXCEPTION WHEN OTHERS THEN
        PERFORM pg_catalog.set_config('search_path', v_prev_path, true);
        RAISE;
    END;
    PERFORM pg_catalog.set_config('search_path', v_prev_path, true);

    -- Verify strict privilege isolation for PUBLIC, kodex_sql_ro and requested read_only_role.
    IF pg_catalog.has_table_privilege('public', v_receipts_oid, v_all_privs)
       OR pg_catalog.has_any_column_privilege('public', v_receipts_oid, 'SELECT,INSERT,UPDATE,REFERENCES') THEN
        RAISE EXCEPTION 'PUBLIC retains forbidden privileges on private v33 table agent_compact_receipts';
    END IF;
    FOR v_reader IN
        SELECT rolname FROM pg_catalog.pg_roles WHERE rolname = 'kodex_sql_ro'
        UNION SELECT v_ro
    LOOP
        CONTINUE WHEN v_reader IS NULL;
        IF pg_catalog.has_table_privilege(v_reader, v_receipts_oid, v_all_privs)
           OR pg_catalog.has_any_column_privilege(v_reader, v_receipts_oid, 'SELECT,INSERT,UPDATE,REFERENCES') THEN
            RAISE EXCEPTION 'Read-only role % retains forbidden privileges on private v33 table agent_compact_receipts', v_reader;
        END IF;
    END LOOP;

    -- Verify minimal writer privileges for app_role (when configured).
    IF v_app IS NOT NULL THEN
        FOREACH v_priv IN ARRAY ARRAY['SELECT', 'INSERT', 'UPDATE'] LOOP
            IF NOT pg_catalog.has_column_privilege(v_app, v_providers_oid, 'binding_generation', v_priv) THEN
                RAISE EXCEPTION 'App role % lacks % on cloud_providers.binding_generation', v_app, v_priv;
            END IF;
        END LOOP;
        FOREACH v_priv IN ARRAY ARRAY['SELECT', 'INSERT', 'UPDATE', 'DELETE'] LOOP
            IF NOT pg_catalog.has_table_privilege(v_app, v_receipts_oid, v_priv) THEN
                RAISE EXCEPTION 'App role % lacks % on private v33 table agent_compact_receipts', v_app, v_priv;
            END IF;
        END LOOP;
        IF NOT pg_catalog.pg_has_role(v_app, (SELECT relowner FROM pg_catalog.pg_class WHERE oid = v_receipts_oid), 'USAGE') THEN
            FOREACH v_priv IN ARRAY ARRAY['TRUNCATE', 'REFERENCES', 'TRIGGER', 'MAINTAIN'] LOOP
                IF pg_catalog.has_table_privilege(v_app, v_receipts_oid, v_priv) THEN
                    RAISE EXCEPTION 'Non-owner app role % must not have % on agent_compact_receipts', v_app, v_priv;
                END IF;
            END LOOP;
        END IF;
    END IF;
END
$verify_v33_contracts$;

DO $final_version_check$
BEGIN
    IF (SELECT count(*) FROM schema_version) <> 1
       OR NOT EXISTS (SELECT FROM schema_version WHERE singleton IS TRUE AND version = 33) THEN
        RAISE EXCEPTION 'Expected exactly one v33 schema_version row';
    END IF;
END
$final_version_check$;

\if :standalone
    COMMIT;
\endif
