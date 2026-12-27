-- Shared by fresh initialization and scripts/maintenance/v24-to-v25.sql.
-- Caller must select the target schema and execute within a transaction.
CREATE INDEX idx_cloud_environments_tenant_user ON cloud_environments (tenant_id, user_id);
CREATE INDEX idx_cloud_device_tokens_user ON cloud_device_tokens (user_id) WHERE user_id IS NOT NULL;
CREATE INDEX idx_cloud_providers_user ON cloud_providers (user_id) WHERE user_id IS NOT NULL;
CREATE INDEX idx_cloud_browser_sessions_user ON cloud_browser_sessions (user_id);
CREATE INDEX idx_cloud_browser_sessions_revoked ON cloud_browser_sessions (revoked_at) WHERE revoked_at IS NOT NULL;
