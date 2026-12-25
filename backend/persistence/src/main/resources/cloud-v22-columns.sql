-- Install nullable columns first. The offline migration fills them before enforcing ownership.
ALTER TABLE cloud_webauthn_credentials ADD COLUMN user_id TEXT, ADD COLUMN user_handle BYTEA;
ALTER TABLE cloud_browser_sessions ADD COLUMN user_id TEXT;
ALTER TABLE cloud_device_tokens ADD COLUMN user_id TEXT;
ALTER TABLE cloud_device_auth ADD COLUMN approved_user_id TEXT, ADD COLUMN target_owner_kind TEXT;
ALTER TABLE cloud_passkey_challenges ADD COLUMN user_id TEXT;
ALTER TABLE cloud_web_push_subscriptions RENAME TO user_web_push_subscriptions;
ALTER TABLE user_web_push_subscriptions ADD COLUMN user_id TEXT;
ALTER TABLE cloud_providers ADD COLUMN owner_kind TEXT, ADD COLUMN tenant_id TEXT, ADD COLUMN user_id TEXT;
ALTER TABLE cloud_environments ADD COLUMN owner_kind TEXT, ADD COLUMN tenant_id TEXT, ADD COLUMN user_id TEXT;
ALTER TABLE cloud_oauth_attempts ADD COLUMN owner_kind TEXT, ADD COLUMN tenant_id TEXT, ADD COLUMN user_id TEXT;
ALTER TABLE acp_client_configs ADD COLUMN owner_kind TEXT, ADD COLUMN tenant_id TEXT, ADD COLUMN user_id TEXT;
ALTER TABLE agents ADD COLUMN tenant_id TEXT, ADD COLUMN owner_user_id TEXT;
ALTER TABLE pending_events ADD COLUMN tenant_id TEXT;
