ALTER TABLE agents ALTER COLUMN tenant_id SET NOT NULL, ALTER COLUMN owner_user_id SET NOT NULL,
    ADD FOREIGN KEY (tenant_id) REFERENCES tenants(tenant_id) ON DELETE CASCADE,
    ADD FOREIGN KEY (owner_user_id, tenant_id) REFERENCES users(user_id, tenant_id) ON DELETE CASCADE;
CREATE INDEX idx_agents_owner_unarchived_updated ON agents (owner_user_id, updated_at DESC NULLS LAST, agent_id DESC)
    WHERE parent_agent_id IS NULL AND archived_at IS NULL;
CREATE INDEX idx_agents_tenant ON agents (tenant_id);

CREATE FUNCTION require_agent_owner() RETURNS trigger LANGUAGE plpgsql SET search_path FROM CURRENT AS $$
DECLARE
    parent_tenant TEXT;
    parent_owner TEXT;
BEGIN
    IF TG_OP = 'UPDATE' AND (OLD.tenant_id, OLD.owner_user_id) IS DISTINCT FROM (NEW.tenant_id, NEW.owner_user_id) THEN
        RAISE check_violation USING MESSAGE = 'Agent ownership is immutable';
    END IF;
    IF NEW.parent_agent_id IS NOT NULL THEN
        SELECT tenant_id, owner_user_id INTO parent_tenant, parent_owner FROM agents WHERE agent_id = NEW.parent_agent_id;
        IF NOT FOUND THEN
            RAISE foreign_key_violation USING MESSAGE = 'Missing parent agent';
        END IF;
        IF (NEW.tenant_id IS NOT NULL AND NEW.tenant_id <> parent_tenant) OR
           (NEW.owner_user_id IS NOT NULL AND NEW.owner_user_id <> parent_owner) THEN
            RAISE check_violation USING MESSAGE = 'Subagent must inherit parent ownership';
        END IF;
        NEW.tenant_id := parent_tenant;
        NEW.owner_user_id := parent_owner;
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER agents_require_owner BEFORE INSERT OR UPDATE OF parent_agent_id, tenant_id, owner_user_id
    ON agents FOR EACH ROW EXECUTE FUNCTION require_agent_owner();

ALTER TABLE pending_events ALTER COLUMN tenant_id SET NOT NULL,
    ADD FOREIGN KEY (tenant_id) REFERENCES tenants(tenant_id) ON DELETE CASCADE;
ALTER TABLE acp_client_configs ALTER COLUMN owner_kind SET NOT NULL, ALTER COLUMN tenant_id SET NOT NULL,
    ADD FOREIGN KEY (tenant_id) REFERENCES tenants(tenant_id) ON DELETE CASCADE,
    ADD FOREIGN KEY (user_id, tenant_id) REFERENCES users(user_id, tenant_id) ON DELETE CASCADE,
    ADD CONSTRAINT acp_client_configs_owner_check CHECK (owner_kind IN ('user', 'tenant') AND (owner_kind = 'user') = (user_id IS NOT NULL)),
    ADD UNIQUE (tenant_id, name);

ALTER TABLE agents ENABLE ROW LEVEL SECURITY;
ALTER TABLE agents FORCE ROW LEVEL SECURITY;
CREATE POLICY agents_access ON agents USING (pg_catalog.has_table_privilege('agents'::regclass, 'INSERT'));
CREATE POLICY agents_tenant_read ON agents FOR SELECT USING (
    tenant_id = NULLIF(pg_catalog.current_setting('kodex.current_tenant_id', true), '')
);

-- Keep the v18 restrictive agent_commits_private_payload policy for both direct and view reads.
ALTER TABLE agent_commits ENABLE ROW LEVEL SECURITY;
ALTER TABLE agent_commits FORCE ROW LEVEL SECURITY;
ALTER POLICY agent_commits_access ON agent_commits USING (pg_catalog.has_table_privilege('agent_commits'::regclass, 'INSERT'));
CREATE POLICY agent_commits_tenant_read ON agent_commits FOR SELECT USING (
    EXISTS (SELECT FROM agents a WHERE a.agent_id = agent_commits.agent_id
            AND a.tenant_id = NULLIF(pg_catalog.current_setting('kodex.current_tenant_id', true), ''))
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

CREATE OR REPLACE VIEW session_catalog_view WITH (security_invoker = true, security_barrier = true) AS
SELECT a.agent_id AS root_agent_id, a.cwd_environment, a.cwd_path, a.provider_config,
       a.name, a.archived_at, lower(split_part(a.session_type, '.', 2)) AS session_lifecycle,
       (agent_history_frontier(a.agent_id) = 'error') AS frontier_is_error,
       a.created_at, a.updated_at, a.session_type, a.owner_user_id, a.tenant_id
FROM agents a CROSS JOIN (SELECT 1) AS read_only
WHERE a.parent_agent_id IS NULL;
