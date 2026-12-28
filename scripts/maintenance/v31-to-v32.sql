-- PostgreSQL 17, offline only, as schema owner.
-- Run with:
--   psql "$OWNER_DSN" -X -v ON_ERROR_STOP=1 -1 \
--     -v target_schema=... -v app_role=... -v read_only_role=... \
--     [-v lock_timeout='30s'] [-v statement_timeout='420s'] \
--     -f scripts/maintenance/v31-to-v32.sql
-- Adds nullable users.email_verified_at (no backfill) and private email_challenges /
-- email_send_limits tables, preserves FORCE RLS and grants, and CAS-advances schema_version
-- 31 -> 32. Re-running on v32 is strictly verify-only (no DDL, GRANT, REVOKE, or UPDATE).
\set ON_ERROR_STOP on
SELECT pg_catalog.set_config('kodex_v32.outer_tx', 'yes', true) AS marker \gset
SELECT pg_catalog.current_setting('kodex_v32.outer_tx', true) IS DISTINCT FROM 'yes' AS standalone \gset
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

SELECT pg_catalog.set_config('kodex_v32.target_schema', :'target_schema', true) AS cfg_schema,
       pg_catalog.set_config('kodex_v32.app_role', :'app_role', true) AS cfg_app,
       pg_catalog.set_config('kodex_v32.read_only_role', :'read_only_role', true) AS cfg_ro,
       pg_catalog.set_config('kodex_v29.app_role', :'app_role', true) AS cfg_v29_app,
       pg_catalog.set_config('kodex_v29.ro_role', :'read_only_role', true) AS cfg_v29_ro,
       pg_catalog.set_config('lock_timeout', :'lock_timeout', true) AS cfg_lock_timeout,
       pg_catalog.set_config('statement_timeout', :'statement_timeout', true) AS cfg_stmt_timeout \gset

DO $preflight_env$
DECLARE
    v_schema TEXT := nullif(pg_catalog.current_setting('kodex_v32.target_schema', true), '');
    v_app TEXT := nullif(pg_catalog.current_setting('kodex_v32.app_role', true), '');
    v_ro TEXT := nullif(pg_catalog.current_setting('kodex_v32.read_only_role', true), '');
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
    IF v_prior NOT IN (31, 32) THEN
        RAISE EXCEPTION 'Expected schema v31 (upgrade) or v32 (verify only); found v%', v_prior;
    END IF;
    PERFORM pg_catalog.set_config('kodex_v32.prior_version', v_prior::text, true);
END
$check_version$;

SELECT version = 31 AS upgrade FROM schema_version \gset

-- Check base table ownership/layout before locking.
DO $check_target_tables$
DECLARE
    v_ns OID := (SELECT oid FROM pg_catalog.pg_namespace WHERE nspname = pg_catalog.current_schema());
    v_prior INTEGER := pg_catalog.current_setting('kodex_v32.prior_version')::integer;
    v_required TEXT[] := CASE
        WHEN v_prior = 31 THEN ARRAY['tenants', 'users', 'tenant_invitations']
        ELSE ARRAY['tenants', 'users', 'tenant_invitations', 'email_challenges', 'email_send_limits']
    END;
BEGIN
    IF (
        SELECT count(*) FROM pg_catalog.pg_class c
        WHERE c.relnamespace = v_ns
          AND c.relname = ANY(v_required)
          AND c.relkind = 'r' AND c.relpersistence = 'p'
          AND NOT c.relrowsecurity
          AND c.relowner = current_user::regrole
          AND NOT EXISTS (SELECT FROM pg_catalog.pg_inherits i WHERE i.inhrelid = c.oid OR i.inhparent = c.oid)
    ) <> pg_catalog.cardinality(v_required) THEN
        RAISE EXCEPTION 'Missing or invalid owner-controlled ordinary tables required for v32 migration';
    END IF;
END
$check_target_tables$;

\if :upgrade
    LOCK TABLE ONLY :"target_schema".tenants IN SHARE MODE;
    LOCK TABLE ONLY :"target_schema".users IN ACCESS EXCLUSIVE MODE;
    LOCK TABLE ONLY :"target_schema".tenant_invitations IN SHARE MODE;
\else
    LOCK TABLE ONLY
        :"target_schema".tenants,
        :"target_schema".users,
        :"target_schema".tenant_invitations,
        :"target_schema".email_challenges,
        :"target_schema".email_send_limits
    IN SHARE MODE;
\endif

-- Reuse canonical v29 isolation and reader privilege verification before any DDL.
\ir ../../backend/persistence/src/main/resources/cloud-v29-isolation.sql
\ir ../../backend/persistence/src/main/resources/cloud-v29-verify.sql

\if :upgrade
CREATE FUNCTION pg_temp.v32_hash_row(doc JSONB)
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

CREATE TEMP TABLE v32_expected_checksums (
    table_name TEXT PRIMARY KEY,
    row_count BIGINT NOT NULL,
    c1 NUMERIC NOT NULL,
    c2 NUMERIC NOT NULL,
    c3 NUMERIC NOT NULL
) ON COMMIT DROP;

DO $preflight_v31_and_snapshot$
DECLARE
    v_ns OID := (SELECT oid FROM pg_catalog.pg_namespace WHERE nspname = pg_catalog.current_schema());
    v_actual JSONB;
BEGIN
    SELECT pg_catalog.jsonb_object_agg(a.attname, t.typname::text || CASE WHEN a.attnotnull THEN '!' ELSE '' END)
    INTO v_actual
    FROM pg_catalog.pg_attribute a
    JOIN pg_catalog.pg_type t ON t.oid = a.atttypid
    WHERE a.attrelid = 'users'::regclass AND a.attnum > 0 AND NOT a.attisdropped;
    IF v_actual IS DISTINCT FROM '{"user_id":"text!","tenant_id":"text!","username":"text!","email":"text","display_name":"text!","password_hash":"text!","password_updated_at":"timestamptz!","tenant_role":"text!","deleting_at":"timestamptz","created_at":"timestamptz!"}'::jsonb THEN
        RAISE EXCEPTION 'Unexpected v31 users column layout (email_verified_at must not pre-exist)';
    END IF;

    SELECT pg_catalog.jsonb_object_agg(a.attname, t.typname::text || CASE WHEN a.attnotnull THEN '!' ELSE '' END)
    INTO v_actual
    FROM pg_catalog.pg_attribute a
    JOIN pg_catalog.pg_type t ON t.oid = a.atttypid
    WHERE a.attrelid = 'tenant_invitations'::regclass AND a.attnum > 0 AND NOT a.attisdropped;
    IF v_actual IS DISTINCT FROM '{"invite_id":"text!","tenant_id":"text!","role":"text!","token_hash":"text!","invited_by":"text","expires_at":"timestamptz!","accepted_at":"timestamptz","accepted_user_id":"text","created_at":"timestamptz!"}'::jsonb THEN
        RAISE EXCEPTION 'Unexpected v31 tenant_invitations column layout';
    END IF;

    IF EXISTS (
        SELECT FROM pg_catalog.pg_constraint k
        WHERE k.conrelid = 'users'::regclass AND k.conname = 'users_email_verified_at_check'
    ) OR EXISTS (
        SELECT FROM pg_catalog.pg_class c
        WHERE c.relnamespace = v_ns
          AND c.relname IN (
              'email_challenges', 'email_send_limits',
              'idx_email_challenges_expires_at', 'idx_email_send_limits_window_start'
          )
    ) THEN
        RAISE EXCEPTION 'Unexpected pre-existing v32 email verification objects on v31';
    END IF;

    INSERT INTO pg_temp.v32_expected_checksums (table_name, row_count, c1, c2, c3)
    SELECT 'users', count(*)::bigint, coalesce(sum(h.c1::numeric), 0), coalesce(sum(h.c2::numeric), 0), coalesce(sum(h.c3::numeric), 0)
    FROM users u
    CROSS JOIN LATERAL pg_temp.v32_hash_row(pg_catalog.jsonb_build_array(
        u.user_id, u.tenant_id, u.username, u.email, u.display_name,
        pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(u.password_hash, 'UTF8')), 'hex'),
        u.password_updated_at, u.tenant_role, u.deleting_at, u.created_at
    )) h;

    INSERT INTO pg_temp.v32_expected_checksums (table_name, row_count, c1, c2, c3)
    SELECT 'tenant_invitations', count(*)::bigint, coalesce(sum(h.c1::numeric), 0), coalesce(sum(h.c2::numeric), 0), coalesce(sum(h.c3::numeric), 0)
    FROM tenant_invitations i
    CROSS JOIN LATERAL pg_temp.v32_hash_row(pg_catalog.jsonb_build_array(
        i.invite_id, i.tenant_id, i.role, i.token_hash, i.invited_by,
        i.expires_at, i.accepted_at, i.accepted_user_id, i.created_at
    )) h;
END
$preflight_v31_and_snapshot$;

-- Shared v32 schema DDL (must exist in the same release tree).
\ir ../../backend/persistence/src/main/resources/cloud-v32.sql

DO $apply_v32_grants$
DECLARE
    v_schema TEXT := pg_catalog.current_schema();
    v_app TEXT := nullif(pg_catalog.current_setting('kodex_v32.app_role', true), '');
    v_ro TEXT := nullif(pg_catalog.current_setting('kodex_v32.read_only_role', true), '');
    v_reader TEXT;
    v_tbl TEXT;
BEGIN
    EXECUTE pg_catalog.format(
        'REVOKE ALL PRIVILEGES ON TABLE %I.email_challenges, %I.email_send_limits FROM PUBLIC',
        v_schema, v_schema
    );
    FOR v_reader IN
        SELECT rolname FROM pg_catalog.pg_roles WHERE rolname = 'kodex_sql_ro'
        UNION SELECT v_ro
    LOOP
        CONTINUE WHEN v_reader IS NULL;
        EXECUTE pg_catalog.format(
            'REVOKE ALL PRIVILEGES ON TABLE %I.email_challenges, %I.email_send_limits FROM %I',
            v_schema, v_schema, v_reader
        );
    END LOOP;

    IF v_app IS NOT NULL THEN
        FOREACH v_tbl IN ARRAY ARRAY['email_challenges', 'email_send_limits'] LOOP
            IF NOT EXISTS (
                SELECT FROM pg_catalog.pg_class c
                WHERE c.relnamespace = (SELECT oid FROM pg_catalog.pg_namespace WHERE nspname = v_schema)
                  AND c.relname = v_tbl
                  AND pg_catalog.pg_has_role(v_app, c.relowner, 'USAGE')
            ) THEN
                EXECUTE pg_catalog.format('REVOKE ALL PRIVILEGES ON TABLE %I.%I FROM %I', v_schema, v_tbl, v_app);
                EXECUTE pg_catalog.format('GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE %I.%I TO %I', v_schema, v_tbl, v_app);
            END IF;
        END LOOP;
    END IF;
END
$apply_v32_grants$;

DO $reconcile_and_bump$
DECLARE
    v_exp RECORD;
    v_cnt BIGINT;
    v_c1 NUMERIC;
    v_c2 NUMERIC;
    v_c3 NUMERIC;
    v_changed INTEGER;
BEGIN
    IF EXISTS (SELECT 1 FROM users WHERE email_verified_at IS NOT NULL) THEN
        RAISE EXCEPTION 'Existing users must not have email_verified_at backfilled during v31 -> v32';
    END IF;
    IF EXISTS (SELECT 1 FROM email_challenges) OR EXISTS (SELECT 1 FROM email_send_limits) THEN
        RAISE EXCEPTION 'New v32 email tables must be empty immediately after upgrade';
    END IF;

    SELECT * INTO STRICT v_exp FROM pg_temp.v32_expected_checksums WHERE table_name = 'users';
    SELECT count(*)::bigint, coalesce(sum(h.c1::numeric), 0), coalesce(sum(h.c2::numeric), 0), coalesce(sum(h.c3::numeric), 0)
    INTO v_cnt, v_c1, v_c2, v_c3
    FROM users u
    CROSS JOIN LATERAL pg_temp.v32_hash_row(pg_catalog.jsonb_build_array(
        u.user_id, u.tenant_id, u.username, u.email, u.display_name,
        pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(u.password_hash, 'UTF8')), 'hex'),
        u.password_updated_at, u.tenant_role, u.deleting_at, u.created_at
    )) h;
    IF (v_cnt, v_c1, v_c2, v_c3) IS DISTINCT FROM (v_exp.row_count, v_exp.c1, v_exp.c2, v_exp.c3) THEN
        RAISE EXCEPTION 'Post-migration checksum mismatch on users';
    END IF;

    SELECT * INTO STRICT v_exp FROM pg_temp.v32_expected_checksums WHERE table_name = 'tenant_invitations';
    SELECT count(*)::bigint, coalesce(sum(h.c1::numeric), 0), coalesce(sum(h.c2::numeric), 0), coalesce(sum(h.c3::numeric), 0)
    INTO v_cnt, v_c1, v_c2, v_c3
    FROM tenant_invitations i
    CROSS JOIN LATERAL pg_temp.v32_hash_row(pg_catalog.jsonb_build_array(
        i.invite_id, i.tenant_id, i.role, i.token_hash, i.invited_by,
        i.expires_at, i.accepted_at, i.accepted_user_id, i.created_at
    )) h;
    IF (v_cnt, v_c1, v_c2, v_c3) IS DISTINCT FROM (v_exp.row_count, v_exp.c1, v_exp.c2, v_exp.c3) THEN
        RAISE EXCEPTION 'Post-migration checksum mismatch on tenant_invitations';
    END IF;

    DROP FUNCTION pg_temp.v32_hash_row(JSONB);

    UPDATE schema_version SET version = 32 WHERE singleton IS TRUE AND version = 31;
    GET DIAGNOSTICS v_changed = ROW_COUNT;
    IF v_changed <> 1 THEN
        RAISE EXCEPTION 'Failed to advance schema_version from v31 to v32';
    END IF;
END
$reconcile_and_bump$;
\endif

-- Re-verify canonical v29 isolation, policies, views, functions, and reader privileges on v32.
\ir ../../backend/persistence/src/main/resources/cloud-v29-isolation.sql
\ir ../../backend/persistence/src/main/resources/cloud-v29-verify.sql

-- Post-migration & verify-only re-entry strict v32 validation.
DO $verify_v32_contracts$
DECLARE
    v_schema TEXT := pg_catalog.current_schema();
    v_ns OID := (SELECT oid FROM pg_catalog.pg_namespace WHERE nspname = v_schema);
    v_prev_path TEXT := pg_catalog.current_setting('search_path');
    v_default_coll OID := (
        SELECT oid FROM pg_catalog.pg_collation
        WHERE collnamespace = 'pg_catalog'::regnamespace AND collname = 'default'
    );
    v_users_oid OID;
    v_invites_oid OID;
    v_challenges_oid OID;
    v_limits_oid OID;
    v_app TEXT := nullif(pg_catalog.current_setting('kodex_v32.app_role', true), '');
    v_ro TEXT := nullif(pg_catalog.current_setting('kodex_v32.read_only_role', true), '');
    v_all_privs TEXT := 'SELECT,INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER,MAINTAIN';
    v_reader TEXT;
    v_oid OID;
    v_priv TEXT;
    v_actual JSONB;
BEGIN
    SELECT c.oid INTO v_users_oid FROM pg_catalog.pg_class c WHERE c.relnamespace = v_ns AND c.relname = 'users';
    SELECT c.oid INTO v_invites_oid FROM pg_catalog.pg_class c WHERE c.relnamespace = v_ns AND c.relname = 'tenant_invitations';
    SELECT c.oid INTO v_challenges_oid FROM pg_catalog.pg_class c WHERE c.relnamespace = v_ns AND c.relname = 'email_challenges';
    SELECT c.oid INTO v_limits_oid FROM pg_catalog.pg_class c WHERE c.relnamespace = v_ns AND c.relname = 'email_send_limits';
    IF v_users_oid IS NULL OR v_invites_oid IS NULL OR v_challenges_oid IS NULL OR v_limits_oid IS NULL THEN
        RAISE EXCEPTION 'Missing required v32 relations';
    END IF;

    -- Confirm exact column sets.
    SELECT pg_catalog.jsonb_object_agg(a.attname, t.typname::text || CASE WHEN a.attnotnull THEN '!' ELSE '' END)
    INTO v_actual
    FROM pg_catalog.pg_attribute a JOIN pg_catalog.pg_type t ON t.oid = a.atttypid
    WHERE a.attrelid = v_users_oid AND a.attnum > 0 AND NOT a.attisdropped;
    IF v_actual IS DISTINCT FROM '{"user_id":"text!","tenant_id":"text!","username":"text!","email":"text","email_verified_at":"timestamptz","display_name":"text!","password_hash":"text!","password_updated_at":"timestamptz!","tenant_role":"text!","deleting_at":"timestamptz","created_at":"timestamptz!"}'::jsonb THEN
        RAISE EXCEPTION 'Unexpected v32 users column layout';
    END IF;

    SELECT pg_catalog.jsonb_object_agg(a.attname, t.typname::text || CASE WHEN a.attnotnull THEN '!' ELSE '' END)
    INTO v_actual
    FROM pg_catalog.pg_attribute a JOIN pg_catalog.pg_type t ON t.oid = a.atttypid
    WHERE a.attrelid = v_challenges_oid AND a.attnum > 0 AND NOT a.attisdropped;
    IF v_actual IS DISTINCT FROM '{"invite_id":"text","user_id":"text","target_digest":"bytea!","generation_salt":"bytea!","code_mac":"bytea!","expires_at":"timestamptz!","attempts_left":"int4!"}'::jsonb THEN
        RAISE EXCEPTION 'Unexpected v32 email_challenges column layout';
    END IF;

    SELECT pg_catalog.jsonb_object_agg(a.attname, t.typname::text || CASE WHEN a.attnotnull THEN '!' ELSE '' END)
    INTO v_actual
    FROM pg_catalog.pg_attribute a JOIN pg_catalog.pg_type t ON t.oid = a.atttypid
    WHERE a.attrelid = v_limits_oid AND a.attnum > 0 AND NOT a.attisdropped;
    IF v_actual IS DISTINCT FROM '{"dimension":"text!","key_digest":"bytea!","window_start":"timestamptz!","send_count":"int4!","last_sent_at":"timestamptz!"}'::jsonb THEN
        RAISE EXCEPTION 'Unexpected v32 email_send_limits column layout';
    END IF;

    -- No defaults, identity, generated or inherited columns on new column/tables;
    -- challenge subject columns must match referenced text collation.
    IF EXISTS (
        SELECT FROM pg_catalog.pg_attribute a
        WHERE (
            (a.attrelid = v_users_oid AND a.attname = 'email_verified_at')
            OR a.attrelid IN (v_challenges_oid, v_limits_oid)
        )
          AND a.attnum > 0 AND NOT a.attisdropped
          AND (a.atthasdef OR a.attidentity <> '' OR a.attgenerated <> '' OR a.attinhcount <> 0)
    ) OR EXISTS (
        SELECT FROM pg_catalog.pg_attribute a
        WHERE a.attrelid = v_challenges_oid AND a.attname IN ('invite_id', 'user_id')
          AND NOT a.attisdropped
          AND (a.atttypid <> 'pg_catalog.text'::pg_catalog.regtype OR a.attcollation <> v_default_coll)
    ) THEN
        RAISE EXCEPTION 'Invalid default, generation, inheritance or collation on v32 email objects';
    END IF;

    -- Deparse constraints under pg_catalog first so shadowed operators/functions cannot pass.
    PERFORM pg_catalog.set_config('search_path', 'pg_catalog, pg_temp', true);
    BEGIN
        -- Exact CHECK constraints (users.email_verified_at, 5 on email_challenges, 3 on email_send_limits).
        IF NOT EXISTS (
            SELECT FROM pg_catalog.pg_constraint k
            WHERE k.conrelid = v_users_oid AND k.conname = 'users_email_verified_at_check'
              AND k.contype = 'c' AND k.convalidated AND NOT k.condeferrable AND NOT k.condeferred
              AND pg_catalog.pg_get_constraintdef(k.oid) = 'CHECK (((email_verified_at IS NULL) OR (email IS NOT NULL)))'
        ) THEN
            RAISE EXCEPTION 'Missing or invalid users_email_verified_at_check';
        END IF;

        IF (SELECT count(*) FROM pg_catalog.pg_constraint k WHERE k.conrelid = v_challenges_oid AND k.contype = 'c') <> 5
           OR (SELECT count(*) FROM pg_catalog.pg_constraint k WHERE k.conrelid = v_challenges_oid AND k.contype = 'p') <> 0
           OR (SELECT count(*) FROM pg_catalog.pg_constraint k WHERE k.conrelid = v_challenges_oid AND k.contype = 'u') <> 2
           OR (SELECT count(*) FROM pg_catalog.pg_constraint k WHERE k.conrelid = v_challenges_oid AND k.contype = 'f') <> 2
           OR (
               SELECT count(*) FROM (VALUES
                   ('email_challenges_subject_check', 'CHECK (((invite_id IS NOT NULL) <> (user_id IS NOT NULL)))'),
                   ('email_challenges_target_digest_check', 'CHECK ((octet_length(target_digest) = 32))'),
                   ('email_challenges_generation_salt_check', 'CHECK ((octet_length(generation_salt) = 16))'),
                   ('email_challenges_code_mac_check', 'CHECK ((octet_length(code_mac) = 32))'),
                   ('email_challenges_attempts_left_check', 'CHECK (((attempts_left >= 1) AND (attempts_left <= 5)))')
               ) AS spec(con, def)
               WHERE EXISTS (
                   SELECT FROM pg_catalog.pg_constraint k
                   WHERE k.conrelid = v_challenges_oid AND k.conname = spec.con
                     AND k.contype = 'c' AND k.convalidated AND NOT k.condeferrable AND NOT k.condeferred
                     AND pg_catalog.pg_get_constraintdef(k.oid) = spec.def
               )
           ) <> 5 THEN
            RAISE EXCEPTION 'Missing or invalid email_challenges CHECK/shape constraints';
        END IF;

        IF (
            SELECT count(*) FROM (VALUES
                ('invite_id'::text, 'email_challenges_invite_id_key'::text),
                ('user_id'::text, 'email_challenges_user_id_key'::text)
            ) AS spec(col, con)
            WHERE EXISTS (
                SELECT FROM pg_catalog.pg_attribute a
                JOIN pg_catalog.pg_constraint k ON k.conrelid = a.attrelid AND k.contype = 'u'
                JOIN pg_catalog.pg_index x ON x.indexrelid = k.conindid AND x.indrelid = a.attrelid
                JOIN pg_catalog.pg_class i ON i.oid = x.indexrelid
                JOIN pg_catalog.pg_am am ON am.oid = i.relam
                WHERE a.attrelid = v_challenges_oid AND a.attname = spec.col AND NOT a.attisdropped
                  AND k.conname = spec.con AND i.relname = spec.con
                  AND k.convalidated AND NOT k.condeferrable AND NOT k.condeferred
                  AND k.conkey = ARRAY[a.attnum]
                  AND x.indisunique AND x.indisvalid AND x.indisready AND x.indislive
                  AND NOT x.indisprimary AND NOT x.indisexclusion AND NOT x.indnullsnotdistinct
                  AND am.amname = 'btree' AND x.indexprs IS NULL AND x.indpred IS NULL
                  AND x.indnkeyatts = 1 AND x.indnatts = 1
                  AND (SELECT pg_catalog.array_agg(u.opt ORDER BY u.ord) FROM pg_catalog.unnest(x.indoption::int2[]) WITH ORDINALITY AS u(opt, ord)) = ARRAY[0::int2]
                  AND (SELECT pg_catalog.array_agg(u.coll ORDER BY u.ord) FROM pg_catalog.unnest(x.indcollation::oid[]) WITH ORDINALITY AS u(coll, ord)) = ARRAY[a.attcollation]
                  AND EXISTS (
                      SELECT FROM pg_catalog.unnest(x.indclass::oid[]) AS u(opc)
                      JOIN pg_catalog.pg_opclass op ON op.oid = u.opc
                      WHERE op.opcnamespace = 'pg_catalog'::regnamespace
                        AND op.opcmethod = am.oid AND op.opcintype = a.atttypid
                        AND op.opcname = 'text_ops' AND op.opcdefault
                  )
            )
        ) <> 2 THEN
            RAISE EXCEPTION 'Missing or invalid email_challenges UNIQUE constraints';
        END IF;

        IF (
            SELECT count(*) FROM (VALUES
                ('email_challenges_invite_id_fkey', 'invite_id', v_invites_oid, 'invite_id'),
                ('email_challenges_user_id_fkey', 'user_id', v_users_oid, 'user_id')
            ) AS spec(con, src_col, tgt_oid, tgt_col)
            WHERE EXISTS (
                SELECT FROM pg_catalog.pg_constraint k
                JOIN pg_catalog.pg_attribute sa ON sa.attrelid = v_challenges_oid AND sa.attname = spec.src_col AND NOT sa.attisdropped
                JOIN pg_catalog.pg_attribute ta ON ta.attrelid = spec.tgt_oid AND ta.attname = spec.tgt_col AND NOT ta.attisdropped
                WHERE k.conrelid = v_challenges_oid AND k.confrelid = spec.tgt_oid
                  AND k.conname = spec.con AND k.contype = 'f'
                  AND k.convalidated AND NOT k.condeferrable AND NOT k.condeferred
                  AND k.confdeltype = 'c'
                  AND k.conkey = ARRAY[sa.attnum]
                  AND k.confkey = ARRAY[ta.attnum]
                  AND sa.atttypid = ta.atttypid AND sa.attcollation = ta.attcollation
            )
        ) <> 2 THEN
            RAISE EXCEPTION 'Missing or invalid email_challenges cascading foreign keys';
        END IF;

        IF (SELECT count(*) FROM pg_catalog.pg_constraint k WHERE k.conrelid = v_limits_oid AND k.contype = 'c') <> 3
           OR (SELECT count(*) FROM pg_catalog.pg_constraint k WHERE k.conrelid = v_limits_oid AND k.contype = 'f') <> 0
           OR (SELECT count(*) FROM pg_catalog.pg_constraint k WHERE k.conrelid = v_limits_oid AND k.contype = 'p') <> 1
           OR (
               SELECT count(*) FROM (VALUES
                   ('email_send_limits_dimension_check', 'CHECK ((dimension = ANY (ARRAY[''email''::text, ''invite''::text, ''user''::text])))'),
                   ('email_send_limits_key_digest_check', 'CHECK ((octet_length(key_digest) = 32))'),
                   ('email_send_limits_send_count_check', 'CHECK (((send_count >= 1) AND (send_count <= 5)))')
               ) AS spec(con, def)
               WHERE EXISTS (
                   SELECT FROM pg_catalog.pg_constraint k
                   WHERE k.conrelid = v_limits_oid AND k.conname = spec.con
                     AND k.contype = 'c' AND k.convalidated AND NOT k.condeferrable AND NOT k.condeferred
                     AND pg_catalog.pg_get_constraintdef(k.oid) = spec.def
               )
           ) <> 3
           OR NOT EXISTS (
               SELECT FROM pg_catalog.pg_constraint k
               JOIN pg_catalog.pg_index x ON x.indexrelid = k.conindid AND x.indrelid = v_limits_oid
               JOIN pg_catalog.pg_class i ON i.oid = x.indexrelid
               JOIN pg_catalog.pg_am am ON am.oid = i.relam
               WHERE k.conrelid = v_limits_oid AND k.conname = 'email_send_limits_pkey'
                 AND k.contype = 'p' AND k.convalidated AND NOT k.condeferrable AND NOT k.condeferred
                 AND i.relname = 'email_send_limits_pkey'
                 AND x.indisprimary AND x.indisunique AND x.indisvalid AND x.indisready AND x.indislive
                 AND am.amname = 'btree' AND x.indexprs IS NULL AND x.indpred IS NULL
                 AND x.indnkeyatts = 2 AND x.indnatts = 2
                 AND (
                     SELECT pg_catalog.array_agg(a.attname::text ORDER BY u.ord)
                     FROM pg_catalog.unnest(x.indkey::int2[]) WITH ORDINALITY AS u(attnum, ord)
                     JOIN pg_catalog.pg_attribute a ON a.attrelid = v_limits_oid AND a.attnum = u.attnum AND NOT a.attisdropped
                 ) = ARRAY['dimension', 'key_digest']::text[]
                 AND (SELECT pg_catalog.array_agg(u.opt ORDER BY u.ord) FROM pg_catalog.unnest(x.indoption::int2[]) WITH ORDINALITY AS u(opt, ord)) = ARRAY[0::int2, 0::int2]
                 AND NOT EXISTS (
                     SELECT FROM pg_catalog.unnest(x.indkey::int2[]) WITH ORDINALITY AS u(attnum, ord)
                     LEFT JOIN pg_catalog.unnest(x.indcollation::oid[]) WITH ORDINALITY AS c(coll, ord) ON c.ord = u.ord
                     LEFT JOIN pg_catalog.unnest(x.indclass::oid[]) WITH ORDINALITY AS o(opc, ord) ON o.ord = u.ord
                     LEFT JOIN pg_catalog.pg_attribute a ON a.attrelid = v_limits_oid AND a.attnum = u.attnum AND NOT a.attisdropped
                     LEFT JOIN pg_catalog.pg_opclass op ON op.oid = o.opc
                     WHERE a.attnum IS NULL OR c.coll IS NULL OR a.attcollation IS DISTINCT FROM c.coll
                        OR op.oid IS NULL OR op.opcnamespace IS DISTINCT FROM 'pg_catalog'::regnamespace
                        OR op.opcmethod IS DISTINCT FROM am.oid OR op.opcintype IS DISTINCT FROM a.atttypid
                        OR NOT op.opcdefault
                 )
           ) THEN
            RAISE EXCEPTION 'Missing or invalid email_send_limits PK/CHECK/no-FK constraints';
        END IF;

        -- Exact cleanup indexes.
        IF (
            SELECT count(*) FROM (VALUES
                (v_challenges_oid, 'idx_email_challenges_expires_at', ARRAY['expires_at']::text[]),
                (v_limits_oid, 'idx_email_send_limits_window_start', ARRAY['window_start', 'last_sent_at']::text[])
            ) AS spec(rel_oid, idx_name, cols)
            WHERE EXISTS (
                SELECT FROM pg_catalog.pg_index x
                JOIN pg_catalog.pg_class i ON i.oid = x.indexrelid
                JOIN pg_catalog.pg_am am ON am.oid = i.relam
                WHERE x.indrelid = spec.rel_oid AND i.relnamespace = v_ns AND i.relname = spec.idx_name
                  AND i.relkind = 'i'
                  AND x.indisvalid AND x.indisready AND x.indislive
                  AND NOT x.indisprimary AND NOT x.indisunique AND NOT x.indisexclusion
                  AND NOT x.indnullsnotdistinct
                  AND am.amname = 'btree' AND x.indexprs IS NULL AND x.indpred IS NULL
                  AND x.indnkeyatts = pg_catalog.cardinality(spec.cols)
                  AND x.indnatts = pg_catalog.cardinality(spec.cols)
                  AND (
                      SELECT pg_catalog.array_agg(a.attname::text ORDER BY u.ord)
                      FROM pg_catalog.unnest(x.indkey::int2[]) WITH ORDINALITY AS u(attnum, ord)
                      JOIN pg_catalog.pg_attribute a ON a.attrelid = x.indrelid AND a.attnum = u.attnum AND NOT a.attisdropped
                  ) = spec.cols
                  AND (
                      SELECT pg_catalog.array_agg(u.opt ORDER BY u.ord)
                      FROM pg_catalog.unnest(x.indoption::int2[]) WITH ORDINALITY AS u(opt, ord)
                  ) = pg_catalog.array_fill(0::int2, ARRAY[pg_catalog.cardinality(spec.cols)])
                  AND NOT EXISTS (
                      SELECT FROM pg_catalog.unnest(x.indkey::int2[]) WITH ORDINALITY AS u(attnum, ord)
                      LEFT JOIN pg_catalog.unnest(x.indcollation::oid[]) WITH ORDINALITY AS c(coll, ord) ON c.ord = u.ord
                      LEFT JOIN pg_catalog.unnest(x.indclass::oid[]) WITH ORDINALITY AS o(opc, ord) ON o.ord = u.ord
                      LEFT JOIN pg_catalog.pg_attribute a ON a.attrelid = x.indrelid AND a.attnum = u.attnum AND NOT a.attisdropped
                      LEFT JOIN pg_catalog.pg_opclass op ON op.oid = o.opc
                      WHERE a.attnum IS NULL OR c.coll IS NULL OR a.attcollation IS DISTINCT FROM c.coll
                         OR op.oid IS NULL OR op.opcnamespace IS DISTINCT FROM 'pg_catalog'::regnamespace
                         OR op.opcmethod IS DISTINCT FROM am.oid OR op.opcintype IS DISTINCT FROM a.atttypid
                         OR NOT op.opcdefault
                  )
            )
        ) <> 2 THEN
            RAISE EXCEPTION 'Missing or invalid v32 email cleanup indexes';
        END IF;
    EXCEPTION WHEN OTHERS THEN
        PERFORM pg_catalog.set_config('search_path', v_prev_path, true);
        RAISE;
    END;
    PERFORM pg_catalog.set_config('search_path', v_prev_path, true);

    -- Verify strict privilege isolation for PUBLIC, kodex_sql_ro and requested read_only_role.
    FOREACH v_oid IN ARRAY ARRAY[v_users_oid, v_challenges_oid, v_limits_oid] LOOP
        IF pg_catalog.has_table_privilege('public', v_oid, v_all_privs)
           OR pg_catalog.has_any_column_privilege('public', v_oid, 'SELECT,INSERT,UPDATE,REFERENCES') THEN
            RAISE EXCEPTION 'PUBLIC retains forbidden privileges on private v32 table OID %', v_oid;
        END IF;
    END LOOP;
    FOR v_reader IN
        SELECT rolname FROM pg_catalog.pg_roles WHERE rolname = 'kodex_sql_ro'
        UNION SELECT v_ro
    LOOP
        CONTINUE WHEN v_reader IS NULL;
        FOREACH v_oid IN ARRAY ARRAY[v_users_oid, v_challenges_oid, v_limits_oid] LOOP
            IF pg_catalog.has_table_privilege(v_reader, v_oid, v_all_privs)
               OR pg_catalog.has_any_column_privilege(v_reader, v_oid, 'SELECT,INSERT,UPDATE,REFERENCES') THEN
                RAISE EXCEPTION 'Read-only role % retains forbidden privileges on private v32 table OID %', v_reader, v_oid;
            END IF;
        END LOOP;
    END LOOP;

    -- Verify minimal writer privileges for app_role (when configured).
    IF v_app IS NOT NULL THEN
        IF NOT pg_catalog.has_column_privilege(v_app, v_users_oid, 'email_verified_at', 'SELECT')
           OR NOT pg_catalog.has_column_privilege(v_app, v_users_oid, 'email_verified_at', 'UPDATE') THEN
            RAISE EXCEPTION 'App role % lacks SELECT/UPDATE on users.email_verified_at', v_app;
        END IF;
        FOREACH v_oid IN ARRAY ARRAY[v_challenges_oid, v_limits_oid] LOOP
            FOREACH v_priv IN ARRAY ARRAY['SELECT', 'INSERT', 'UPDATE', 'DELETE'] LOOP
                IF NOT pg_catalog.has_table_privilege(v_app, v_oid, v_priv) THEN
                    RAISE EXCEPTION 'App role % lacks % on private v32 email table OID %', v_app, v_priv, v_oid;
                END IF;
            END LOOP;
            IF NOT pg_catalog.pg_has_role(v_app, (SELECT relowner FROM pg_catalog.pg_class WHERE oid = v_oid), 'USAGE') THEN
                FOREACH v_priv IN ARRAY ARRAY['TRUNCATE', 'REFERENCES', 'TRIGGER', 'MAINTAIN'] LOOP
                    IF pg_catalog.has_table_privilege(v_app, v_oid, v_priv) THEN
                        RAISE EXCEPTION 'Non-owner app role % must not have % on email table OID %', v_app, v_priv, v_oid;
                    END IF;
                END LOOP;
            END IF;
        END LOOP;
    END IF;
END
$verify_v32_contracts$;

DO $final_version_check$
BEGIN
    IF (SELECT count(*) FROM schema_version) <> 1
       OR NOT EXISTS (SELECT FROM schema_version WHERE singleton IS TRUE AND version = 32) THEN
        RAISE EXCEPTION 'Expected exactly one v32 schema_version row';
    END IF;
END
$final_version_check$;

\if :standalone
    COMMIT;
\endif
