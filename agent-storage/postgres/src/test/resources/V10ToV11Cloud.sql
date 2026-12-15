-- e5da5b628 CloudPostgresTables.kt: the nine tables in CloudAuthTables, before v11.
-- The optional, older credentials table was not part of SchemaUtils.create.
CREATE TABLE cloud_backend_metadata (
    singleton_key INTEGER PRIMARY KEY CONSTRAINT chk_cloud_backend_metadata_singleton CHECK (singleton_key = 1),
    backend_instance_id TEXT NOT NULL, created_at TIMESTAMPTZ NOT NULL
);
INSERT INTO cloud_backend_metadata VALUES (1, 'c56ca1b7-d78b-42d6-b77b-0a8a1f84b325', '2026-01-01 00:00Z');

CREATE TABLE cloud_environments (
    environment_id TEXT PRIMARY KEY, display_name TEXT NOT NULL, custom_display_name TEXT,
    os_platform TEXT NOT NULL, hostname TEXT NOT NULL, capabilities_json TEXT NOT NULL,
    auto_detected_shells_json TEXT NOT NULL DEFAULT '[]', host_default_shell TEXT, default_shell_override TEXT,
    revoked_at TIMESTAMPTZ, last_heartbeat_at TIMESTAMPTZ, created_at TIMESTAMPTZ NOT NULL
);
INSERT INTO cloud_environments
    (environment_id, display_name, custom_display_name, os_platform, hostname, capabilities_json, created_at)
VALUES ('fixture', 'old', 'custom', 'Linux', 'fixture.invalid', '[]', now());

CREATE TABLE cloud_environment_shells (
    environment_id TEXT NOT NULL, name TEXT NOT NULL, kind TEXT NOT NULL, spec_json TEXT NOT NULL,
    description TEXT NOT NULL DEFAULT '', created_at TIMESTAMPTZ NOT NULL, updated_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (environment_id, name),
    CONSTRAINT fk_cloud_environment_shells_environment_id__environment_id
        FOREIGN KEY (environment_id) REFERENCES cloud_environments(environment_id) ON DELETE CASCADE
);
INSERT INTO cloud_environment_shells VALUES ('fixture', 'bash', 'direct', '{}', 'fixture shell', now(), now());

CREATE TABLE cloud_device_tokens (
    token_id TEXT PRIMARY KEY, label TEXT NOT NULL, token_hash TEXT NOT NULL,
    role TEXT NOT NULL DEFAULT 'FrontendClient', bound_environment_id TEXT,
    created_at TIMESTAMPTZ NOT NULL, expires_at TIMESTAMPTZ, revoked_at TIMESTAMPTZ, last_used_at TIMESTAMPTZ,
    CONSTRAINT cloud_device_tokens_token_hash_unique UNIQUE (token_hash)
);
CREATE INDEX idx_cloud_device_tokens_bound_env ON cloud_device_tokens(bound_environment_id);
INSERT INTO cloud_device_tokens (token_id, label, token_hash, created_at) VALUES ('one', 'fixture', 'fixture-hash', now());

CREATE TABLE cloud_browser_sessions (
    session_id_hash TEXT PRIMARY KEY, token_id TEXT, auth_method TEXT NOT NULL DEFAULT 'device_token',
    created_at TIMESTAMPTZ NOT NULL, expires_at TIMESTAMPTZ NOT NULL, revoked_at TIMESTAMPTZ, last_seen_at TIMESTAMPTZ,
    CONSTRAINT fk_cloud_browser_sessions_token_id__token_id
        FOREIGN KEY (token_id) REFERENCES cloud_device_tokens(token_id) ON DELETE CASCADE
);
CREATE INDEX idx_cloud_browser_sessions_token_id ON cloud_browser_sessions(token_id);
CREATE INDEX idx_cloud_browser_sessions_expires_at ON cloud_browser_sessions(expires_at);
INSERT INTO cloud_browser_sessions (session_id_hash, token_id, created_at, expires_at)
VALUES ('fixture-session', 'one', now(), now() + interval '1 hour');

CREATE TABLE cloud_admin_user (
    id INTEGER PRIMARY KEY CONSTRAINT chk_cloud_admin_user_singleton CHECK (id = 1),
    username TEXT NOT NULL, password_hash TEXT NOT NULL, password_updated_at TIMESTAMPTZ NOT NULL,
    created_at TIMESTAMPTZ NOT NULL
);
CREATE TABLE cloud_webauthn_credentials (
    credential_id TEXT PRIMARY KEY, label TEXT NOT NULL, public_key_cose BYTEA NOT NULL, sign_count BIGINT NOT NULL,
    transports_json TEXT NOT NULL, aaguid TEXT, created_at TIMESTAMPTZ NOT NULL, last_used_at TIMESTAMPTZ
);

CREATE TABLE cloud_providers (
    id TEXT PRIMARY KEY, label TEXT NOT NULL CONSTRAINT uq_cloud_providers_label UNIQUE,
    protocol TEXT NOT NULL CONSTRAINT chk_cloud_providers_protocol CHECK (protocol IN ('chatgpt_oauth', 'codex_api')),
    capabilities_json TEXT NOT NULL, compaction_strategy_json TEXT NOT NULL, base_url TEXT, api_key TEXT, image_model TEXT,
    extra_models_json TEXT NOT NULL DEFAULT '[]', model_overrides_json TEXT NOT NULL DEFAULT '[]',
    account_id TEXT, email TEXT, subscription_plan TEXT, access_token TEXT, refresh_token TEXT, id_token TEXT,
    expires_at TIMESTAMPTZ, last_refresh_at TIMESTAMPTZ,
    health TEXT NOT NULL DEFAULT 'active' CONSTRAINT chk_cloud_providers_health CHECK (health IN ('active', 'refresh_failed')),
    last_error TEXT, generation BIGINT NOT NULL DEFAULT 0, created_at TIMESTAMPTZ NOT NULL, updated_at TIMESTAMPTZ NOT NULL
);
INSERT INTO cloud_providers
    (id, label, protocol, capabilities_json, compaction_strategy_json, base_url, api_key, created_at, updated_at)
VALUES ('relay', 'Relay', 'codex_api', '["llm"]', '{"type":"local_summary"}', 'https://fixture.invalid/v1',
        'fixture-only', '2026-01-02 00:00Z', now());

CREATE TABLE cloud_settings (
    singleton_key INTEGER PRIMARY KEY CONSTRAINT chk_cloud_settings_singleton CHECK (singleton_key = 1),
    backend_json TEXT NOT NULL, frontend_json TEXT NOT NULL, updated_at TIMESTAMPTZ NOT NULL
);
INSERT INTO cloud_settings VALUES (1,
    '{"toolRouting":{"imageProviderId":"relay"},"newSession":{},"contextSources":{},"sessionTitle":{"providerId":"relay","model":"fixture-model"},"mcpServers":{}}',
    '{"hooks":[]}', now());
