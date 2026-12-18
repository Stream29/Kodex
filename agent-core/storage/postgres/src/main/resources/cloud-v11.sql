-- Shared by fresh initialization and v10-to-v11.sql. The caller selects the target schema.
CREATE TABLE IF NOT EXISTS cloud_backend_metadata (
    singleton_key INTEGER PRIMARY KEY CONSTRAINT chk_cloud_backend_metadata_singleton CHECK (singleton_key = 1),
    backend_instance_id TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL
);
INSERT INTO cloud_backend_metadata (singleton_key, backend_instance_id, created_at)
VALUES (1, gen_random_uuid()::text, now()) ON CONFLICT (singleton_key) DO NOTHING;

CREATE TABLE IF NOT EXISTS cloud_environments (
    environment_id TEXT PRIMARY KEY,
    display_name TEXT NOT NULL,
    custom_display_name TEXT,
    os_platform TEXT NOT NULL,
    hostname TEXT NOT NULL,
    auto_detected_shells_json TEXT NOT NULL DEFAULT '[]',
    host_default_shell TEXT,
    revoked_at TIMESTAMPTZ,
    last_heartbeat_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL,
    next_connection_generation BIGINT NOT NULL DEFAULT 0 CHECK (next_connection_generation >= 0)
);

CREATE TABLE IF NOT EXISTS cloud_environment_shells (
    environment_id TEXT NOT NULL REFERENCES cloud_environments(environment_id) ON DELETE CASCADE,
    name TEXT NOT NULL,
    base_shell TEXT NOT NULL CONSTRAINT cloud_environment_shells_base_shell_check CHECK (btrim(base_shell) <> ''),
    script TEXT NOT NULL CONSTRAINT cloud_environment_shells_script_check CHECK (btrim(script) <> ''),
    description TEXT NOT NULL DEFAULT '',
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (environment_id, name)
);

CREATE TABLE IF NOT EXISTS cloud_device_tokens (
    token_id TEXT PRIMARY KEY,
    label TEXT NOT NULL,
    token_hash TEXT NOT NULL UNIQUE,
    role TEXT NOT NULL DEFAULT 'FrontendClient',
    bound_environment_id TEXT,
    created_at TIMESTAMPTZ NOT NULL,
    expires_at TIMESTAMPTZ,
    revoked_at TIMESTAMPTZ,
    last_used_at TIMESTAMPTZ
);
CREATE INDEX IF NOT EXISTS idx_cloud_device_tokens_bound_env ON cloud_device_tokens(bound_environment_id);

CREATE TABLE IF NOT EXISTS cloud_browser_sessions (
    session_id_hash TEXT PRIMARY KEY,
    token_id TEXT REFERENCES cloud_device_tokens(token_id) ON DELETE CASCADE,
    auth_method TEXT NOT NULL DEFAULT 'device_token',
    created_at TIMESTAMPTZ NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    revoked_at TIMESTAMPTZ,
    last_seen_at TIMESTAMPTZ
);
CREATE INDEX IF NOT EXISTS idx_cloud_browser_sessions_token_id ON cloud_browser_sessions(token_id);
CREATE INDEX IF NOT EXISTS idx_cloud_browser_sessions_expires_at ON cloud_browser_sessions(expires_at);

CREATE TABLE IF NOT EXISTS cloud_admin_user (
    id INTEGER PRIMARY KEY CONSTRAINT chk_cloud_admin_user_singleton CHECK (id = 1),
    username TEXT NOT NULL,
    password_hash TEXT NOT NULL,
    password_updated_at TIMESTAMPTZ NOT NULL,
    created_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE IF NOT EXISTS cloud_webauthn_credentials (
    credential_id TEXT PRIMARY KEY,
    label TEXT NOT NULL,
    public_key_cose BYTEA NOT NULL,
    sign_count BIGINT NOT NULL,
    transports_json TEXT NOT NULL,
    aaguid TEXT,
    created_at TIMESTAMPTZ NOT NULL,
    last_used_at TIMESTAMPTZ
);

CREATE TABLE IF NOT EXISTS cloud_providers (
    id TEXT PRIMARY KEY,
    label TEXT NOT NULL CONSTRAINT uq_cloud_providers_label UNIQUE,
    protocol TEXT NOT NULL CONSTRAINT chk_cloud_providers_protocol
        CHECK (protocol IN ('chatgpt_oauth', 'codex_api', 'deepseek_responses', 'gemini_interactions')),
    capabilities_json TEXT NOT NULL,
    compaction_strategy_json TEXT NOT NULL,
    base_url TEXT,
    api_key TEXT,
    gemini_store BOOLEAN,
    image_model TEXT,
    extra_models_json TEXT NOT NULL DEFAULT '[]',
    model_overrides_json TEXT NOT NULL DEFAULT '[]',
    account_id TEXT,
    email TEXT,
    subscription_plan TEXT,
    access_token TEXT,
    refresh_token TEXT,
    id_token TEXT,
    expires_at TIMESTAMPTZ,
    last_refresh_at TIMESTAMPTZ,
    health TEXT NOT NULL DEFAULT 'active' CONSTRAINT chk_cloud_providers_health
        CHECK (health IN ('active', 'refresh_failed')),
    last_error TEXT,
    generation BIGINT NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT chk_cloud_providers_credentials CHECK (
        (protocol = 'chatgpt_oauth' AND base_url IS NULL AND api_key IS NULL
            AND access_token IS NOT NULL AND refresh_token IS NOT NULL AND last_refresh_at IS NOT NULL)
        OR (protocol IN ('codex_api', 'deepseek_responses', 'gemini_interactions') AND base_url IS NOT NULL AND api_key IS NOT NULL
            AND access_token IS NULL AND refresh_token IS NULL AND id_token IS NULL AND expires_at IS NULL
            AND last_refresh_at IS NULL AND account_id IS NULL AND email IS NULL AND subscription_plan IS NULL)
    ),
    CONSTRAINT chk_cloud_providers_gemini_store CHECK (
        (protocol = 'gemini_interactions') = (gemini_store IS NOT NULL)
        AND (protocol <> 'gemini_interactions' OR base_url = 'https://generativelanguage.googleapis.com/v1beta')
    )
);

CREATE TABLE IF NOT EXISTS cloud_settings (
    singleton_key INTEGER PRIMARY KEY CONSTRAINT chk_cloud_settings_singleton CHECK (singleton_key = 1),
    backend_json TEXT NOT NULL,
    frontend_json TEXT NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    revision BIGINT NOT NULL DEFAULT 1 CHECK (revision >= 1)
);

CREATE TABLE IF NOT EXISTS cloud_oauth_attempts (
    attempt_id TEXT PRIMARY KEY,
    state TEXT UNIQUE,
    target_json TEXT NOT NULL,
    context_json TEXT NOT NULL,
    status TEXT NOT NULL,
    result_json TEXT,
    next_poll_at TIMESTAMPTZ,
    expires_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE IF NOT EXISTS cloud_device_auth (
    device_code_hash TEXT PRIMARY KEY,
    user_code TEXT NOT NULL UNIQUE,
    source TEXT NOT NULL,
    target_json TEXT NOT NULL,
    status TEXT NOT NULL,
    interval_seconds INTEGER NOT NULL DEFAULT 5,
    expires_at TIMESTAMPTZ NOT NULL,
    next_poll_at TIMESTAMPTZ
);

CREATE TABLE IF NOT EXISTS cloud_passkey_challenges (
    challenge TEXT PRIMARY KEY,
    purpose TEXT NOT NULL,
    payload_json TEXT NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL
);
