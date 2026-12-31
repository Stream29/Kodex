-- Final-state PostgreSQL v33 fresh-initialization DDL: cloud functions,
-- cross-table triggers, and cloud/v29 RLS policies.
--
-- Orchestration contract (#11550 / PostgresSchema.kt):
-- - Runs inside the fresh-initialization transaction under the trusted
--   SET LOCAL search_path = <quoted_schema>, pg_catalog, pg_temp.
-- - Runs AFTER all tables (identity, core, scheduler, cloud) AND after core functions/views/
--   catalog/triggers (which enable/force RLS on agents and agent_commits and install the 4 core
--   policies: agents_access, agent_commits_access, agent_commits_private_payload,
--   agent_commits_tenant_read; core must not create a pre-v29 agents_tenant_read policy).
-- - Runs BEFORE final PUBLIC REVOKE and SchemaAclFreshInitializer role grants.
-- - Contains no GRANT/REVOKE/GUC role statements and no legacy DML/cleanup.

-- Hash-locked prosrc (cloud-v29-agent-access.sql:13-20); preserve verbatim body bytes.
-- No raw membership list leaves the definer. Bind each proof to this transaction
-- and its complete reviewed context; JSON framing distinguishes arbitrary IDs.
CREATE FUNCTION agent_sql_owner_token(owner_id text) RETURNS text
LANGUAGE sql STABLE STRICT SET search_path TO pg_catalog AS $token$
    SELECT encode(sha256(convert_to(jsonb_build_array(
        pg_backend_pid(), transaction_timestamp(), current_setting('kodex.agent_sql_nonce', true),
        current_setting('kodex.current_tenant_id', true), current_setting('kodex.current_user_id', true),
        current_setting('kodex.current_tenant_role', true), current_setting('kodex.agent_sql_scope', true),
        owner_id)::text, 'UTF8')), 'hex')
$token$;

-- Hash-locked prosrc (cloud-v29-agent-access.sql:24-45); preserve verbatim body bytes.
-- The trusted guard calls this once, in the same repeatable snapshot as user SQL.
CREATE FUNCTION agent_sql_owner_ids() RETURNS SETOF text
LANGUAGE sql STABLE SECURITY DEFINER SET search_path FROM CURRENT AS $owners$
    SELECT agent_sql_owner_token(member.user_id)
    FROM users caller
    JOIN tenants tenant ON tenant.tenant_id = caller.tenant_id
    JOIN users member ON member.tenant_id = caller.tenant_id
    WHERE current_setting('transaction_isolation') = 'repeatable read'
      AND current_setting('transaction_read_only') = 'on'
      AND NULLIF(current_setting('kodex.agent_sql_nonce', true), '') IS NOT NULL
      AND caller.tenant_id = NULLIF(current_setting('kodex.current_tenant_id', true), '')
      AND caller.user_id = NULLIF(current_setting('kodex.current_user_id', true), '')
      AND caller.tenant_role = current_setting('kodex.current_tenant_role', true)
      AND caller.tenant_role IN ('member', 'admin', 'owner')
      AND caller.deleting_at IS NULL AND tenant.deleting_at IS NULL AND member.deleting_at IS NULL
      AND CASE current_setting('kodex.agent_sql_scope', true)
          WHEN 'Self' THEN member.user_id = caller.user_id
          WHEN 'Tenant' THEN caller.tenant_role IN ('admin', 'owner')
          ELSE false END
$owners$;
DO $set_owner_ids_search_path$
DECLARE
    v_schema TEXT := pg_catalog.current_schema();
BEGIN
    IF v_schema IS NULL OR v_schema = '' OR pg_catalog.starts_with(v_schema, 'pg_') OR v_schema = 'information_schema' THEN
        RAISE EXCEPTION 'Invalid target schema for agent_sql_owner_ids(): %', COALESCE(v_schema, '<null>');
    END IF;
    EXECUTE pg_catalog.format(
        'ALTER FUNCTION %1$I.agent_sql_owner_ids() SET search_path TO pg_catalog, %1$I, pg_temp',
        v_schema
    );
END $set_owner_ids_search_path$;

-- Serialize overlapping label claims across the two disjoint partial indexes. A fixed
-- repeatable-read snapshot cannot see the preceding claimant after waiting for the lock.
-- RS16: keep in sync with cloud-v22-constraints.sql:34-57 on any same-version hotfix.
CREATE FUNCTION require_provider_label() RETURNS trigger LANGUAGE plpgsql SET search_path FROM CURRENT AS $$
BEGIN
    IF current_setting('transaction_isolation') = 'repeatable read' THEN
        RAISE EXCEPTION 'Provider label changes require READ COMMITTED or SERIALIZABLE';
    END IF;
    -- Same-tenant non-platform scope transfers keep the label key and partition unchanged.
    IF TG_OP = 'UPDATE' THEN
        IF OLD.id = NEW.id
           AND OLD.tenant_id = NEW.tenant_id
           AND OLD.label = NEW.label
           AND ((OLD.owner_kind = 'user' AND NEW.owner_kind = 'tenant')
                OR (OLD.owner_kind = 'tenant' AND NEW.owner_kind = 'user')) THEN
            RETURN NEW;
        END IF;
    END IF;
    PERFORM pg_advisory_xact_lock(TG_RELID::integer, hashtext(NEW.label));
    IF EXISTS (SELECT FROM cloud_providers p WHERE p.label = NEW.label
               AND (TG_OP = 'INSERT' OR p.id <> OLD.id)
               AND (p.owner_kind = 'platform') <> (NEW.owner_kind = 'platform')) THEN
        RAISE unique_violation USING MESSAGE = 'Provider label overlaps a platform or tenant resource';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER cloud_providers_require_label BEFORE INSERT OR UPDATE OF label, owner_kind, tenant_id
    ON cloud_providers FOR EACH ROW EXECUTE FUNCTION require_provider_label();

-- Preserves trusted pg_catalog, pg_temp search_path and schema-qualified agents lookup
-- matching PostgresSchema.kt fresh DDL and SchemaCodeContract (PgCatalogThenTemp).
DO $create_require_schedule_root_agent$
DECLARE
    v_schema TEXT := pg_catalog.current_schema();
BEGIN
    IF v_schema IS NULL OR v_schema = '' OR pg_catalog.starts_with(v_schema, 'pg_') OR v_schema = 'information_schema' THEN
        RAISE EXCEPTION 'Invalid target schema for require_schedule_root_agent(): %', COALESCE(v_schema, '<null>');
    END IF;
    EXECUTE pg_catalog.format(
        $fn$
        CREATE FUNCTION %1$I.require_schedule_root_agent() RETURNS trigger
        LANGUAGE plpgsql SET search_path TO pg_catalog, pg_temp AS $body$
        BEGIN
            IF NOT EXISTS (SELECT 1 FROM %1$I.agents WHERE agent_id = NEW.root_agent_id AND parent_agent_id IS NULL) THEN
                RAISE foreign_key_violation USING MESSAGE = format('Schedule target %%s is not a root agent', NEW.root_agent_id);
            END IF;
            RETURN NEW;
        END; $body$;
        $fn$,
        v_schema
    );
END $create_require_schedule_root_agent$;
CREATE TRIGGER schedules_require_root_agent BEFORE INSERT OR UPDATE OF root_agent_id
    ON schedules FOR EACH ROW EXECUTE FUNCTION require_schedule_root_agent();

-- v29 scoped Agent SQL tenant read policy on agents (depends on agent_sql_owner_token).
CREATE POLICY agents_tenant_read ON agents FOR SELECT USING (
    tenant_id = NULLIF(pg_catalog.current_setting('kodex.current_tenant_id', true), '')
    AND pg_catalog.strpos(pg_catalog.current_setting(
        'kodex.agent_owners_' || pg_catalog.left(agent_sql_owner_token(owner_user_id), 2), true),
        ':' || agent_sql_owner_token(owner_user_id) || ':') > 0
);

ALTER TABLE schedules ENABLE ROW LEVEL SECURITY;
ALTER TABLE schedules FORCE ROW LEVEL SECURITY;
CREATE POLICY schedules_access ON schedules USING (pg_catalog.has_table_privilege('schedules'::regclass, 'INSERT'));
CREATE POLICY schedules_tenant_read ON schedules FOR SELECT USING (
    EXISTS (SELECT FROM agents a WHERE a.agent_id = schedules.root_agent_id
            AND a.tenant_id = NULLIF(pg_catalog.current_setting('kodex.current_tenant_id', true), ''))
);

ALTER TABLE acp_client_configs ENABLE ROW LEVEL SECURITY;
ALTER TABLE acp_client_configs FORCE ROW LEVEL SECURITY;
CREATE POLICY acp_client_configs_access ON acp_client_configs USING (pg_catalog.has_table_privilege('acp_client_configs'::regclass, 'INSERT'));
CREATE POLICY acp_client_configs_tenant_read ON acp_client_configs FOR SELECT USING (
    tenant_id = NULLIF(pg_catalog.current_setting('kodex.current_tenant_id', true), '')
    AND (owner_kind = 'tenant' OR user_id = NULLIF(pg_catalog.current_setting('kodex.current_user_id', true), ''))
);
