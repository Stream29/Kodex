-- Offline only, as schema owner. See v27-to-v28.md. Also works under psql -1.
\set ON_ERROR_STOP on
SELECT pg_catalog.set_config('kodex_v28.outer_tx', 'yes', true) AS marker \gset
SELECT pg_catalog.current_setting('kodex_v28.outer_tx', true) IS DISTINCT FROM 'yes' AS standalone \gset
\if :standalone
    BEGIN;
\endif
\if :{?target_schema}
\else
    SELECT pg_catalog.current_schema() AS target_schema \gset
\endif
SET LOCAL search_path = pg_catalog, pg_temp;
SELECT pg_catalog.set_config('kodex_v28.target_schema', :'target_schema', true) AS cfg_schema \gset
SELECT pg_catalog.set_config('search_path', format('%I, pg_catalog, pg_temp', :'target_schema'), true) AS migration_path \gset
SELECT pg_catalog.current_schema() = :'target_schema'
       AND :'target_schema' NOT LIKE 'pg\_%'
       AND :'target_schema' <> 'information_schema' AS valid_schema \gset
\if :valid_schema
\else
    DO $$ BEGIN RAISE EXCEPTION 'Invalid target schema'; END $$;
\endif

LOCK TABLE ONLY :"target_schema".schema_version IN ACCESS EXCLUSIVE MODE;
LOCK TABLE ONLY :"target_schema".tenants IN ACCESS EXCLUSIVE MODE;

DO $$
DECLARE
    ns_oid OID := (SELECT oid FROM pg_catalog.pg_namespace WHERE nspname = pg_catalog.current_setting('kodex_v28.target_schema'));
    prior INTEGER;
BEGIN
    IF ns_oid IS NULL OR (
        SELECT count(*) FROM pg_catalog.pg_class c
        WHERE c.relnamespace = ns_oid
          AND c.relname IN ('schema_version', 'tenants', 'users', 'catalog_owner_revision')
          AND c.relkind = 'r' AND c.relpersistence = 'p' AND NOT c.relrowsecurity
          AND pg_catalog.pg_has_role(current_user, c.relowner, 'USAGE')
          AND NOT EXISTS (SELECT FROM pg_catalog.pg_inherits inh WHERE inh.inhrelid = c.oid OR inh.inhparent = c.oid)
    ) <> 4 OR NOT EXISTS (
        SELECT FROM pg_catalog.pg_class c
        WHERE c.relnamespace = ns_oid
          AND c.relname = 'agents'
          AND c.relkind = 'r' AND c.relpersistence = 'p'
          AND c.relrowsecurity AND c.relforcerowsecurity
          AND pg_catalog.pg_has_role(current_user, c.relowner, 'USAGE')
          AND NOT EXISTS (SELECT FROM pg_catalog.pg_inherits inh WHERE inh.inhrelid = c.oid OR inh.inhparent = c.oid)
    ) THEN
        RAISE EXCEPTION 'Expected ordinary owner-controlled v27 schema_version, tenants, users, agents, and catalog_owner_revision tables';
    END IF;
    IF NOT EXISTS (
        SELECT FROM pg_catalog.pg_attribute a
        JOIN pg_catalog.pg_class c ON c.oid = a.attrelid
        WHERE c.relnamespace = ns_oid AND c.relname = 'agents'
          AND a.attname = 'catalog_frontier' AND NOT a.attisdropped
    ) THEN
        RAISE EXCEPTION 'Missing v27 agents.catalog_frontier column';
    END IF;
    IF (SELECT count(*) FROM schema_version) <> 1 OR NOT EXISTS (
        SELECT FROM schema_version WHERE singleton IS TRUE AND version IN (27, 28)
    ) THEN
        RAISE EXCEPTION 'Expected a single v27 or v28 schema_version row';
    END IF;
    SELECT version INTO STRICT prior FROM schema_version WHERE singleton IS TRUE;
    IF prior = 27 THEN
        IF EXISTS (
            SELECT FROM pg_catalog.pg_attribute a
            JOIN pg_catalog.pg_class c ON c.oid = a.attrelid
            WHERE c.relnamespace = ns_oid AND c.relname = 'tenants'
              AND a.attname = 'deleting_at' AND NOT a.attisdropped
        ) THEN
            RAISE EXCEPTION 'Unexpected pre-existing tenants.deleting_at column on v27';
        END IF;
        IF EXISTS (
            SELECT FROM pg_catalog.pg_class c
            WHERE c.relnamespace = ns_oid
              AND c.relname IN ('cloud_admin_audit_logs', 'cloud_system_policy', 'tenants_deleting_at_idx')
        ) THEN
            RAISE EXCEPTION 'Unexpected pre-existing v28 admin relation or index on v27';
        END IF;
    END IF;
END $$;

SELECT version = 27 AS upgrade FROM schema_version \gset
\if :upgrade
    \ir ../../backend/persistence/src/main/resources/cloud-v28-admin.sql
    UPDATE schema_version SET version = 28 WHERE singleton IS TRUE AND version = 27;
\endif

LOCK TABLE ONLY :"target_schema".cloud_admin_audit_logs IN SHARE MODE;
LOCK TABLE ONLY :"target_schema".cloud_system_policy IN SHARE MODE;

\if :{?app_role}
\else
    SELECT coalesce(pg_catalog.to_regrole('kodex_app')::text, '') AS app_role \gset
\endif
\if :{?ro_role}
\else
    SELECT coalesce(pg_catalog.to_regrole('kodex_sql_ro')::text, '') AS ro_role \gset
\endif
SELECT pg_catalog.set_config('kodex_v28.app_role', :'app_role', true) AS cfg_app \gset
SELECT pg_catalog.set_config('kodex_v28.ro_role', :'ro_role', true) AS cfg_ro \gset

DO $$
DECLARE
    target_schema TEXT := pg_catalog.current_setting('kodex_v28.target_schema');
    ns_oid OID := (SELECT oid FROM pg_catalog.pg_namespace WHERE nspname = target_schema);
    app_role TEXT := NULLIF(pg_catalog.current_setting('kodex_v28.app_role', true), '');
    ro_role TEXT := NULLIF(pg_catalog.current_setting('kodex_v28.ro_role', true), '');
    audit_oid OID;
    policy_oid OID;
    seq_oid OID;
BEGIN
    IF (SELECT count(*) FROM schema_version) <> 1 OR NOT EXISTS (
        SELECT FROM schema_version WHERE singleton IS TRUE AND version = 28
    ) THEN
        RAISE EXCEPTION 'Expected a single v28 schema_version row after migration';
    END IF;
    IF NOT EXISTS (
        SELECT FROM pg_catalog.pg_attribute a
        JOIN pg_catalog.pg_class c ON c.oid = a.attrelid
        JOIN pg_catalog.pg_type t ON t.oid = a.atttypid
        WHERE c.relnamespace = ns_oid AND c.relname = 'tenants'
          AND a.attname = 'deleting_at' AND NOT a.attisdropped AND NOT a.attnotnull
          AND t.typname = 'timestamptz'
    ) THEN
        RAISE EXCEPTION 'Missing or invalid tenants.deleting_at column';
    END IF;
    IF NOT EXISTS (
        SELECT FROM pg_catalog.pg_index x
        JOIN pg_catalog.pg_class t ON t.oid = x.indrelid
        JOIN pg_catalog.pg_class i ON i.oid = x.indexrelid
        WHERE t.relnamespace = ns_oid AND i.relnamespace = ns_oid
          AND t.relname = 'tenants' AND i.relname = 'tenants_deleting_at_idx'
          AND t.relkind = 'r' AND t.relpersistence = 'p' AND NOT t.relrowsecurity
          AND x.indisvalid AND x.indisready AND x.indislive AND NOT x.indisunique
          AND pg_catalog.pg_get_expr(x.indpred, x.indrelid) = '(deleting_at IS NOT NULL)'
    ) THEN
        RAISE EXCEPTION 'Missing or invalid tenants_deleting_at_idx';
    END IF;
    SELECT c.oid INTO audit_oid FROM pg_catalog.pg_class c
    WHERE c.relnamespace = ns_oid AND c.relname = 'cloud_admin_audit_logs'
      AND c.relkind = 'r' AND c.relpersistence = 'p' AND NOT c.relrowsecurity;
    SELECT c.oid INTO policy_oid FROM pg_catalog.pg_class c
    WHERE c.relnamespace = ns_oid AND c.relname = 'cloud_system_policy'
      AND c.relkind = 'r' AND c.relpersistence = 'p' AND NOT c.relrowsecurity;
    SELECT c.oid INTO seq_oid FROM pg_catalog.pg_class c
    WHERE c.relnamespace = ns_oid AND c.relname = 'cloud_admin_audit_logs_audit_id_seq'
      AND c.relkind = 'S';
    IF audit_oid IS NULL OR policy_oid IS NULL OR seq_oid IS NULL THEN
        RAISE EXCEPTION 'Missing or invalid v28 admin private tables or identity sequence';
    END IF;
    IF NOT EXISTS (
        SELECT FROM pg_catalog.pg_attribute a
        WHERE a.attrelid = audit_oid AND a.attname = 'audit_id'
          AND NOT a.attisdropped AND a.attidentity = 'a'
    ) THEN
        RAISE EXCEPTION 'Expected cloud_admin_audit_logs.audit_id GENERATED ALWAYS AS IDENTITY';
    END IF;
    IF NOT EXISTS (
        SELECT FROM pg_catalog.pg_constraint k
        WHERE k.conrelid = audit_oid AND k.conname = 'cloud_admin_audit_logs_outcome_check'
          AND k.contype = 'c' AND k.convalidated
    ) OR NOT EXISTS (
        SELECT FROM pg_catalog.pg_constraint k
        WHERE k.conrelid = policy_oid AND k.conname = 'cloud_system_policy_singleton_check'
          AND k.contype = 'c' AND k.convalidated
    ) THEN
        RAISE EXCEPTION 'Missing or unvalidated v28 admin CHECK constraints';
    END IF;
    IF (SELECT count(*) FROM cloud_system_policy) <> 1 OR NOT EXISTS (
        SELECT FROM cloud_system_policy WHERE singleton IS TRUE
    ) THEN
        RAISE EXCEPTION 'Expected singleton cloud_system_policy row';
    END IF;

    -- Revoke all privileges on new private tables and identity sequence from PUBLIC and read-only role.
    EXECUTE format('REVOKE ALL PRIVILEGES ON TABLE %I.cloud_admin_audit_logs, %I.cloud_system_policy FROM PUBLIC', target_schema, target_schema);
    EXECUTE format('REVOKE ALL PRIVILEGES ON SEQUENCE %I.cloud_admin_audit_logs_audit_id_seq FROM PUBLIC', target_schema);

    IF ro_role IS NOT NULL THEN
        IF pg_catalog.to_regrole(ro_role) IS NULL THEN
            RAISE EXCEPTION 'Configured ro_role % does not exist', ro_role;
        END IF;
        EXECUTE format('REVOKE ALL PRIVILEGES ON TABLE %I.cloud_admin_audit_logs, %I.cloud_system_policy FROM %I', target_schema, target_schema, ro_role);
        EXECUTE format('REVOKE ALL PRIVILEGES ON SEQUENCE %I.cloud_admin_audit_logs_audit_id_seq FROM %I', target_schema, ro_role);
        IF pg_catalog.has_table_privilege(ro_role, audit_oid, 'SELECT,INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER,MAINTAIN')
           OR pg_catalog.has_any_column_privilege(ro_role, audit_oid, 'SELECT,INSERT,UPDATE,REFERENCES')
           OR pg_catalog.has_table_privilege(ro_role, policy_oid, 'SELECT,INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER,MAINTAIN')
           OR pg_catalog.has_any_column_privilege(ro_role, policy_oid, 'SELECT,INSERT,UPDATE,REFERENCES')
           OR pg_catalog.has_sequence_privilege(ro_role, seq_oid, 'USAGE,SELECT,UPDATE') THEN
            RAISE EXCEPTION 'Read-only role % retains forbidden privileges on v28 admin objects', ro_role;
        END IF;
    END IF;

    IF app_role IS NOT NULL THEN
        IF pg_catalog.to_regrole(app_role) IS NULL THEN
            RAISE EXCEPTION 'Configured app_role % does not exist', app_role;
        END IF;
        IF NOT EXISTS (
            SELECT FROM pg_catalog.pg_class c
            WHERE c.oid = audit_oid AND pg_catalog.pg_has_role(app_role, c.relowner, 'USAGE')
        ) THEN
            EXECUTE format('REVOKE ALL PRIVILEGES ON TABLE %I.cloud_admin_audit_logs FROM %I', target_schema, app_role);
            EXECUTE format('REVOKE ALL PRIVILEGES ON SEQUENCE %I.cloud_admin_audit_logs_audit_id_seq FROM %I', target_schema, app_role);
            EXECUTE format('GRANT SELECT, INSERT ON TABLE %I.cloud_admin_audit_logs TO %I', target_schema, app_role);
            EXECUTE format('GRANT USAGE, SELECT ON SEQUENCE %I.cloud_admin_audit_logs_audit_id_seq TO %I', target_schema, app_role);
        END IF;
        IF NOT EXISTS (
            SELECT FROM pg_catalog.pg_class c
            WHERE c.oid = policy_oid AND pg_catalog.pg_has_role(app_role, c.relowner, 'USAGE')
        ) THEN
            EXECUTE format('REVOKE ALL PRIVILEGES ON TABLE %I.cloud_system_policy FROM %I', target_schema, app_role);
            EXECUTE format('GRANT SELECT, UPDATE ON TABLE %I.cloud_system_policy TO %I', target_schema, app_role);
        END IF;
    END IF;
END $$;

\if :standalone
    COMMIT;
\endif
