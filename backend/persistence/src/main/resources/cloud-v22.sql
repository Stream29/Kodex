-- Shared by fresh initialization and the offline v21 upgrade. Create identities before Agent tables.
CREATE TABLE tenants (
    tenant_id TEXT PRIMARY KEY,
    name TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL
);
CREATE TABLE users (
    user_id TEXT PRIMARY KEY,
    tenant_id TEXT NOT NULL REFERENCES tenants(tenant_id) ON DELETE RESTRICT,
    display_name TEXT NOT NULL,
    password_hash TEXT NOT NULL,
    password_updated_at TIMESTAMPTZ NOT NULL,
    tenant_role TEXT NOT NULL CHECK (tenant_role IN ('owner', 'member')),
    deleting_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL,
    UNIQUE (user_id, tenant_id)
);
CREATE FUNCTION reject_identity_change() RETURNS trigger LANGUAGE plpgsql SET search_path TO pg_catalog AS $$
BEGIN
    RAISE check_violation USING MESSAGE = 'Tenant and user identities are immutable';
END $$;
CREATE TRIGGER tenants_fixed_identity BEFORE UPDATE OF tenant_id ON tenants
    FOR EACH ROW WHEN (OLD.tenant_id IS DISTINCT FROM NEW.tenant_id) EXECUTE FUNCTION reject_identity_change();
CREATE TRIGGER users_fixed_identity BEFORE UPDATE OF user_id, tenant_id ON users
    FOR EACH ROW WHEN ((OLD.user_id, OLD.tenant_id) IS DISTINCT FROM (NEW.user_id, NEW.tenant_id))
    EXECUTE FUNCTION reject_identity_change();

CREATE TABLE tenant_invitations (
    invite_id TEXT PRIMARY KEY,
    tenant_id TEXT NOT NULL REFERENCES tenants(tenant_id) ON DELETE CASCADE,
    role TEXT NOT NULL CHECK (role IN ('owner', 'member')),
    token_hash TEXT NOT NULL UNIQUE,
    invited_by TEXT REFERENCES users(user_id) ON DELETE SET NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    accepted_at TIMESTAMPTZ,
    accepted_user_id TEXT REFERENCES users(user_id) ON DELETE SET NULL,
    created_at TIMESTAMPTZ NOT NULL
);
CREATE TABLE tenant_shared_settings (
    tenant_id TEXT PRIMARY KEY REFERENCES tenants(tenant_id) ON DELETE CASCADE,
    settings_json JSONB NOT NULL DEFAULT '{}',
    context_dirs_json JSONB NOT NULL DEFAULT '[]',
    revision BIGINT NOT NULL DEFAULT 1 CHECK (revision >= 1),
    updated_at TIMESTAMPTZ NOT NULL
);
CREATE TABLE user_shared_settings (
    user_id TEXT PRIMARY KEY REFERENCES users(user_id) ON DELETE CASCADE,
    settings_json JSONB NOT NULL DEFAULT '{}',
    rejected_tenant_context_dirs_json JSONB NOT NULL DEFAULT '[]',
    custom_context_dirs_json JSONB NOT NULL DEFAULT '[]',
    revision BIGINT NOT NULL DEFAULT 1 CHECK (revision >= 1),
    updated_at TIMESTAMPTZ NOT NULL
);
CREATE TABLE cloud_mcp_servers (
    server_id TEXT PRIMARY KEY,
    owner_kind TEXT NOT NULL CHECK (owner_kind IN ('user', 'tenant')),
    tenant_id TEXT NOT NULL REFERENCES tenants(tenant_id) ON DELETE CASCADE,
    user_id TEXT,
    name TEXT NOT NULL,
    config_json JSONB NOT NULL,
    oauth_state_json JSONB,
    generation BIGINT NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    FOREIGN KEY (user_id, tenant_id) REFERENCES users(user_id, tenant_id) ON DELETE CASCADE,
    CONSTRAINT cloud_mcp_servers_owner_check CHECK ((owner_kind = 'user') = (user_id IS NOT NULL)),
    UNIQUE (tenant_id, name)
);
CREATE TABLE user_notification_hooks (
    hook_id TEXT PRIMARY KEY,
    user_id TEXT NOT NULL REFERENCES users(user_id) ON DELETE CASCADE,
    kind TEXT NOT NULL CHECK (kind IN ('notification', 'tui_local_error')),
    name TEXT NOT NULL,
    environment_id TEXT NOT NULL,
    command TEXT NOT NULL,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    UNIQUE (user_id, kind, name)
);
