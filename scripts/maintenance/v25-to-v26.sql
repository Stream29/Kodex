-- Offline only, as schema owner. See v25-to-v26.md. Also works under psql -1.
\set ON_ERROR_STOP on
SELECT pg_catalog.set_config('kodex_v26.outer_tx', 'yes', true) AS marker \gset
SELECT pg_catalog.current_setting('kodex_v26.outer_tx', true) IS DISTINCT FROM 'yes' AS standalone \gset
\if :standalone
    BEGIN;
\endif
SET LOCAL lock_timeout = '10s';
\if :{?target_schema}
\else
    SELECT pg_catalog.current_schema() AS target_schema \gset
\endif
SET LOCAL search_path = pg_catalog, pg_temp;
SELECT pg_catalog.set_config('kodex_v26.target_schema', :'target_schema', true) AS target_schema_cfg,
       pg_catalog.set_config('search_path', format('%I, pg_catalog, pg_temp', :'target_schema'), true) AS migration_path \gset
DO $preflight$
DECLARE
    target_schema TEXT := nullif(pg_catalog.current_setting('kodex_v26.target_schema', true), '');
    ns_oid OID;
BEGIN
    IF target_schema IS NULL OR target_schema LIKE 'pg\_%' OR target_schema = 'information_schema' THEN
        RAISE EXCEPTION 'Invalid target schema: %', coalesce(target_schema, '<empty>');
    END IF;
    SELECT oid INTO ns_oid FROM pg_catalog.pg_namespace WHERE nspname = target_schema;
    IF ns_oid IS NULL THEN
        RAISE EXCEPTION 'Target schema does not exist: %', target_schema;
    END IF;
    IF pg_catalog.current_schema() IS DISTINCT FROM target_schema
        OR EXISTS (
            SELECT FROM pg_catalog.unnest(pg_catalog.current_schemas(true)) WITH ORDINALITY AS s(name, ord)
            WHERE (s.ord = 1 AND s.name IS DISTINCT FROM target_schema)
               OR (s.name IS DISTINCT FROM target_schema AND s.name IS DISTINCT FROM 'pg_catalog' AND s.name NOT LIKE 'pg\_temp%')
        ) THEN
        RAISE EXCEPTION 'Untrusted search_path for target_schema %', target_schema;
    END IF;
    IF pg_catalog.has_schema_privilege('public', ns_oid, 'CREATE') THEN
        RAISE EXCEPTION 'PUBLIC must not have CREATE on target_schema %', target_schema;
    END IF;
    IF (
        SELECT count(*) FROM pg_catalog.pg_class c
        WHERE c.relnamespace = ns_oid
          AND c.relname IN ('schema_version', 'tenants', 'users', 'tenant_invitations')
          AND c.relkind = 'r' AND c.relpersistence = 'p' AND NOT c.relrowsecurity
          AND pg_catalog.pg_has_role(current_user, c.relowner, 'USAGE')
          AND NOT EXISTS (SELECT FROM pg_catalog.pg_inherits inh WHERE inh.inhrelid = c.oid OR inh.inhparent = c.oid)
    ) <> 4 THEN
        RAISE EXCEPTION 'Expected owner-controlled ordinary private Kodex identity tables in schema %', target_schema;
    END IF;
END
$preflight$;
LOCK TABLE ONLY :"target_schema".schema_version IN ACCESS EXCLUSIVE MODE;
LOCK TABLE ONLY :"target_schema".tenants IN ACCESS EXCLUSIVE MODE;
LOCK TABLE ONLY :"target_schema".users IN ACCESS EXCLUSIVE MODE;
LOCK TABLE ONLY :"target_schema".tenant_invitations IN ACCESS EXCLUSIVE MODE;
DO $check_prior$
DECLARE
    target_schema TEXT := pg_catalog.current_setting('kodex_v26.target_schema');
    ns_oid OID := (SELECT oid FROM pg_catalog.pg_namespace WHERE nspname = target_schema);
    actual JSONB;
    prior INTEGER;
BEGIN
    IF ns_oid IS NULL OR (
        SELECT count(*) FROM pg_catalog.pg_class c
        WHERE c.relnamespace = ns_oid
          AND c.relname IN ('schema_version', 'tenants', 'users', 'tenant_invitations')
          AND c.relkind = 'r' AND c.relpersistence = 'p' AND NOT c.relrowsecurity
          AND pg_catalog.pg_has_role(current_user, c.relowner, 'USAGE')
          AND NOT EXISTS (SELECT FROM pg_catalog.pg_inherits inh WHERE inh.inhrelid = c.oid OR inh.inhparent = c.oid)
    ) <> 4 THEN
        RAISE EXCEPTION 'Identity tables changed before locks were acquired in schema %', target_schema;
    END IF;
    SELECT pg_catalog.jsonb_object_agg(a.attname, t.typname::text || CASE WHEN a.attnotnull THEN '!' ELSE '' END)
      INTO actual
      FROM pg_catalog.pg_attribute a
      JOIN pg_catalog.pg_type t ON t.oid = a.atttypid
      JOIN pg_catalog.pg_class c ON c.oid = a.attrelid
     WHERE c.relnamespace = ns_oid AND c.relname = 'schema_version' AND a.attnum > 0 AND NOT a.attisdropped;
    IF actual IS DISTINCT FROM '{"singleton":"bool!","version":"int4!"}'::jsonb
        OR (SELECT count(*) FROM schema_version) <> 1
        OR NOT EXISTS (
            SELECT FROM pg_catalog.pg_constraint k
            JOIN pg_catalog.pg_class c ON c.oid = k.conrelid
            WHERE c.relnamespace = ns_oid AND c.relname = 'schema_version'
              AND k.convalidated AND k.contype = 'p'
              AND pg_catalog.pg_get_constraintdef(k.oid) = 'PRIMARY KEY (singleton)'
        )
        OR NOT EXISTS (
            SELECT FROM pg_catalog.pg_constraint k
            JOIN pg_catalog.pg_class c ON c.oid = k.conrelid
            WHERE c.relnamespace = ns_oid AND c.relname = 'schema_version'
              AND k.convalidated AND k.contype = 'c'
              AND pg_catalog.pg_get_constraintdef(k.oid) = 'CHECK (singleton)'
        ) THEN
        RAISE EXCEPTION 'Invalid schema_version shape, constraints or row count';
    END IF;
    SELECT version INTO STRICT prior FROM schema_version WHERE singleton IS TRUE;
    IF prior NOT IN (25, 26) THEN
        RAISE EXCEPTION 'Expected a single v25 or v26 schema_version row (actual=%)', prior;
    END IF;
    PERFORM pg_catalog.set_config('kodex_v26.prior_version', prior::text, true);
    IF NOT EXISTS (SELECT FROM pg_catalog.pg_constraint k JOIN pg_catalog.pg_class c ON c.oid = k.conrelid
        WHERE c.relnamespace = ns_oid AND c.relname = 'users'
          AND k.convalidated AND k.contype = 'c' AND k.conname = 'users_tenant_role_check')
       OR NOT EXISTS (SELECT FROM pg_catalog.pg_constraint k JOIN pg_catalog.pg_class c ON c.oid = k.conrelid
        WHERE c.relnamespace = ns_oid AND c.relname = 'tenant_invitations'
          AND k.convalidated AND k.contype = 'c' AND k.conname = 'tenant_invitations_role_check') THEN
        RAISE EXCEPTION 'Missing tenant role CHECK constraints';
    END IF;
    IF prior = 25 THEN
        IF EXISTS (
            SELECT FROM pg_catalog.pg_class i
            WHERE i.relnamespace = ns_oid AND i.relname = 'users_single_active_owner_idx'
        ) THEN
            RAISE EXCEPTION 'Unexpected pre-existing users_single_active_owner_idx on v25';
        END IF;
        IF NOT EXISTS (SELECT FROM pg_catalog.pg_constraint k JOIN pg_catalog.pg_class c ON c.oid = k.conrelid
            WHERE c.relnamespace = ns_oid AND c.relname = 'users'
              AND k.convalidated AND k.contype = 'c' AND k.conname = 'users_tenant_role_check'
              AND pg_catalog.pg_get_constraintdef(k.oid) = 'CHECK ((tenant_role = ANY (ARRAY[''owner''::text, ''member''::text])))')
           OR NOT EXISTS (SELECT FROM pg_catalog.pg_constraint k JOIN pg_catalog.pg_class c ON c.oid = k.conrelid
            WHERE c.relnamespace = ns_oid AND c.relname = 'tenant_invitations'
              AND k.convalidated AND k.contype = 'c' AND k.conname = 'tenant_invitations_role_check'
              AND pg_catalog.pg_get_constraintdef(k.oid) = 'CHECK ((role = ANY (ARRAY[''owner''::text, ''member''::text])))') THEN
            RAISE EXCEPTION 'Unexpected v25 role CHECK constraints';
        END IF;
    END IF;
END
$check_prior$;
SELECT version = 25 AS upgrade FROM schema_version \gset
\if :upgrade
    \ir ../../backend/persistence/src/main/resources/cloud-v26-tenant-roles.sql
\endif

\if :{?app_role}
\else
    SELECT coalesce(pg_catalog.to_regrole('kodex_app')::text, '') AS app_role \gset
\endif
\if :{?read_only_role}
\else
    \set read_only_role ''
\endif
SELECT pg_catalog.set_config('kodex_v26.writer', :'app_role', true) AS writer,
       pg_catalog.set_config('kodex_v26.reader', :'read_only_role', true) AS reader \gset
DO $verify_and_bump$
DECLARE
    target_schema TEXT := pg_catalog.current_setting('kodex_v26.target_schema');
    ns_oid OID := (SELECT oid FROM pg_catalog.pg_namespace WHERE nspname = target_schema);
    ns_owner OID := (SELECT nspowner FROM pg_catalog.pg_namespace WHERE oid = ns_oid);
    prior INTEGER := pg_catalog.current_setting('kodex_v26.prior_version')::integer;
    tbl OID;
    tbl_name TEXT;
    writer TEXT := nullif(pg_catalog.current_setting('kodex_v26.writer'), '');
    reader TEXT := nullif(pg_catalog.current_setting('kodex_v26.reader'), '');
    grantee NAME;
    priv TEXT;
    changed INTEGER;
    r RECORD;
BEGIN
    IF NOT EXISTS (SELECT FROM pg_catalog.pg_constraint k JOIN pg_catalog.pg_class c ON c.oid = k.conrelid
        WHERE c.relnamespace = ns_oid AND c.relname = 'users'
          AND k.convalidated AND k.contype = 'c' AND k.conname = 'users_tenant_role_check'
          AND pg_catalog.pg_get_constraintdef(k.oid) = 'CHECK ((tenant_role = ANY (ARRAY[''owner''::text, ''admin''::text, ''member''::text])))')
       OR NOT EXISTS (SELECT FROM pg_catalog.pg_constraint k JOIN pg_catalog.pg_class c ON c.oid = k.conrelid
        WHERE c.relnamespace = ns_oid AND c.relname = 'tenant_invitations'
          AND k.convalidated AND k.contype = 'c' AND k.conname = 'tenant_invitations_role_check'
          AND pg_catalog.pg_get_constraintdef(k.oid) = 'CHECK ((role = ANY (ARRAY[''owner''::text, ''admin''::text, ''member''::text])))') THEN
        RAISE EXCEPTION 'Expected three-role CHECK constraints after upgrade';
    END IF;
    IF NOT EXISTS (
        SELECT FROM pg_catalog.pg_index x
        JOIN pg_catalog.pg_class t ON t.oid = x.indrelid
        JOIN pg_catalog.pg_class i ON i.oid = x.indexrelid
        JOIN pg_catalog.pg_am am ON am.oid = i.relam
        WHERE t.relnamespace = ns_oid AND i.relnamespace = ns_oid
          AND t.relname = 'users' AND i.relname = 'users_single_active_owner_idx'
          AND t.relkind = 'r' AND t.relpersistence = 'p' AND i.relkind = 'i'
          AND x.indisvalid AND x.indisready AND x.indislive
          AND NOT x.indisprimary AND x.indisunique AND NOT x.indisexclusion
          AND NOT x.indnullsnotdistinct
          AND am.amname = 'btree'
          AND x.indexprs IS NULL
          AND x.indnkeyatts = 1 AND x.indnatts = 1
          AND pg_catalog.array_length(x.indkey::int2[], 1) = 1
          AND pg_catalog.array_length(x.indoption::int2[], 1) = 1
          AND pg_catalog.array_length(x.indcollation::oid[], 1) = 1
          AND pg_catalog.array_length(x.indclass::oid[], 1) = 1
          AND NOT EXISTS (
              SELECT FROM pg_catalog.unnest(x.indkey::int2[]) AS k(attnum) WHERE k.attnum <= 0
          )
          AND (
              SELECT pg_catalog.array_agg(a.attname::text ORDER BY k.ord)
              FROM pg_catalog.unnest(x.indkey::int2[]) WITH ORDINALITY AS k(attnum, ord)
              JOIN pg_catalog.pg_attribute a ON a.attrelid = x.indrelid AND a.attnum = k.attnum AND NOT a.attisdropped
          ) = ARRAY['tenant_id']::text[]
          AND (
              SELECT pg_catalog.array_agg(o.opt ORDER BY o.ord)
              FROM pg_catalog.unnest(x.indoption::int2[]) WITH ORDINALITY AS o(opt, ord)
          ) = ARRAY[0::int2]
          AND NOT EXISTS (
              SELECT FROM pg_catalog.unnest(x.indkey::int2[]) WITH ORDINALITY AS k(attnum, ord)
              LEFT JOIN pg_catalog.unnest(x.indcollation::oid[]) WITH ORDINALITY AS c(coll, ord) ON c.ord = k.ord
              LEFT JOIN pg_catalog.unnest(x.indclass::oid[]) WITH ORDINALITY AS o(opc, ord) ON o.ord = k.ord
              LEFT JOIN pg_catalog.pg_attribute a ON a.attrelid = x.indrelid AND a.attnum = k.attnum AND NOT a.attisdropped
              LEFT JOIN pg_catalog.pg_opclass op ON op.oid = o.opc
              WHERE a.attnum IS NULL OR c.coll IS NULL OR a.attcollation IS DISTINCT FROM c.coll
                 OR op.oid IS NULL
                 OR op.opcnamespace IS DISTINCT FROM 'pg_catalog'::regnamespace
                 OR op.opcmethod IS DISTINCT FROM am.oid
                 OR op.opcintype IS DISTINCT FROM a.atttypid
                 OR NOT op.opcdefault
          )
          AND x.indpred IS NOT NULL
          AND pg_catalog.pg_get_expr(x.indpred, x.indrelid) = '((tenant_role = ''owner''::text) AND (deleting_at IS NULL))'
    ) THEN
        RAISE EXCEPTION 'Missing or invalid users_single_active_owner_idx';
    END IF;
    IF EXISTS (
        SELECT tenant_id FROM users
        WHERE deleting_at IS NULL AND tenant_role = 'owner'
        GROUP BY tenant_id HAVING count(*) > 1
    ) THEN
        RAISE EXCEPTION 'Multiple active owners remain in a tenant';
    END IF;
    IF EXISTS (
        SELECT 1 FROM tenant_invitations i
        WHERE i.accepted_at IS NULL AND i.role = 'owner'
          AND EXISTS (
              SELECT 1 FROM users u
              WHERE u.tenant_id = i.tenant_id AND u.deleting_at IS NULL AND u.tenant_role = 'owner'
          )
    ) THEN
        RAISE EXCEPTION 'Conflicting pending owner invitation remains';
    END IF;
    IF writer IS NOT NULL THEN
        IF NOT EXISTS (SELECT FROM pg_catalog.pg_roles WHERE rolname = writer) THEN
            RAISE EXCEPTION 'Unknown app_role: %', writer;
        END IF;
        IF writer IN ('public', 'kodex_sql_ro') OR writer = reader THEN
            RAISE EXCEPTION 'Invalid app_role: %', writer;
        END IF;
        IF NOT pg_catalog.has_schema_privilege(writer, ns_oid, 'USAGE') THEN
            RAISE EXCEPTION 'app_role % lacks USAGE on schema %', writer, target_schema;
        END IF;
        IF pg_catalog.has_schema_privilege(writer, ns_oid, 'CREATE')
            AND NOT pg_catalog.pg_has_role(writer, ns_owner, 'USAGE') THEN
            RAISE EXCEPTION 'Non-owner app_role % must not have CREATE on schema %', writer, target_schema;
        END IF;
        IF NOT pg_catalog.has_table_privilege(writer, (SELECT c.oid FROM pg_catalog.pg_class c WHERE c.relnamespace = ns_oid AND c.relname = 'schema_version'), 'SELECT') THEN
            RAISE EXCEPTION 'app_role % lacks SELECT on schema_version', writer;
        END IF;
        FOREACH tbl_name IN ARRAY ARRAY['tenants', 'users', 'tenant_invitations'] LOOP
            SELECT c.oid INTO STRICT tbl FROM pg_catalog.pg_class c WHERE c.relnamespace = ns_oid AND c.relname = tbl_name;
            FOREACH priv IN ARRAY ARRAY['SELECT', 'INSERT', 'UPDATE', 'DELETE'] LOOP
                IF NOT pg_catalog.has_table_privilege(writer, tbl, priv) THEN
                    RAISE EXCEPTION 'Missing identity writer privilege % on %', priv, tbl_name;
                END IF;
            END LOOP;
        END LOOP;
    END IF;
    IF reader IS NOT NULL AND NOT EXISTS (SELECT FROM pg_catalog.pg_roles WHERE rolname = reader) THEN
        RAISE EXCEPTION 'Unknown read_only_role: %', reader;
    END IF;
    FOR r IN
        SELECT 'public'::name AS rolname, false AS rolsuper, false AS rolbypassrls, true AS is_public
        UNION ALL
        SELECT rolname, rolsuper, rolbypassrls, false AS is_public
        FROM pg_catalog.pg_roles
        WHERE rolname IN ('kodex_sql_ro', reader)
    LOOP
        IF NOT r.is_public THEN
            IF r.rolsuper OR r.rolbypassrls THEN
                RAISE EXCEPTION 'Unsafe read-only role % (superuser or bypassrls)', r.rolname;
            END IF;
            IF pg_catalog.has_schema_privilege(r.rolname, ns_oid, 'CREATE') THEN
                RAISE EXCEPTION 'Role % must not have CREATE on schema %', r.rolname, target_schema;
            END IF;
        END IF;
        FOREACH tbl_name IN ARRAY ARRAY['schema_version', 'tenants', 'users', 'tenant_invitations'] LOOP
            SELECT c.oid INTO STRICT tbl FROM pg_catalog.pg_class c WHERE c.relnamespace = ns_oid AND c.relname = tbl_name;
            IF pg_catalog.has_any_column_privilege(r.rolname, tbl, 'SELECT,INSERT,UPDATE,REFERENCES')
                OR pg_catalog.has_table_privilege(r.rolname, tbl, 'DELETE,TRUNCATE,TRIGGER,MAINTAIN') THEN
                RAISE EXCEPTION 'Unexpected effective identity grants to % on %', r.rolname, tbl_name;
            END IF;
        END LOOP;
    END LOOP;
    IF prior = 25 THEN
        UPDATE schema_version SET version = 26 WHERE singleton IS TRUE AND version = 25;
        GET DIAGNOSTICS changed = ROW_COUNT;
        IF changed <> 1 THEN
            RAISE EXCEPTION 'Failed to advance schema_version from v25 to v26 (row_count=%)', changed;
        END IF;
    END IF;
    IF (SELECT count(*) FROM schema_version) <> 1
        OR NOT EXISTS (SELECT FROM schema_version WHERE singleton IS TRUE AND version = 26) THEN
        RAISE EXCEPTION 'Expected a single v26 schema_version row after validation';
    END IF;
END
$verify_and_bump$;
\if :standalone
    COMMIT;
\endif
