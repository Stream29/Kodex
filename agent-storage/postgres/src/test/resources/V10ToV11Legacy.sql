-- A database that still has the pre-provider tables and settings at v10 startup.
CREATE TABLE cloud_openai_credentials (
    id TEXT PRIMARY KEY, label TEXT NOT NULL CONSTRAINT uq_cloud_openai_credentials_label UNIQUE, auth_mode TEXT NOT NULL,
    account_id TEXT, email TEXT, subscription_plan TEXT, access_token TEXT NOT NULL, refresh_token TEXT NOT NULL,
    id_token TEXT, expires_at TIMESTAMPTZ, last_refresh_at TIMESTAMPTZ NOT NULL, status TEXT NOT NULL,
    last_error TEXT, generation BIGINT NOT NULL DEFAULT 0, created_at TIMESTAMPTZ NOT NULL, updated_at TIMESTAMPTZ NOT NULL
);
INSERT INTO cloud_openai_credentials VALUES (
    'legacy', 'Legacy', 'chatgpt', 'fixture-account', 'fixture@example.invalid', 'pro',
    'fixture-access', 'fixture-refresh', 'fixture-id', '2027-01-01 00:00Z', '2026-02-01 00:00Z',
    'REFRESH_FAILED', 'fixture error', 7, '2026-01-01 00:00Z', '2026-02-01 00:00Z'
);
UPDATE cloud_settings SET backend_json =
    '{"activeCredentialId":"legacy","shell":"bash","newSession":{"defaultEnvironmentId":"fixture","model":"fixture-model"},
      "contextSources":{"gitRootEnabled":false},"sessionTitle":{"enabled":true,"providerId":null},"mcpServers":{}}';
