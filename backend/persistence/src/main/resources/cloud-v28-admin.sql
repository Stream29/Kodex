-- Shared by fresh initialization and the offline v27 -> v28 upgrade.
ALTER TABLE tenants ADD COLUMN deleting_at TIMESTAMPTZ;
CREATE INDEX tenants_deleting_at_idx ON tenants (deleting_at) WHERE deleting_at IS NOT NULL;

CREATE TABLE cloud_admin_audit_logs (
    audit_id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    occurred_at TIMESTAMPTZ NOT NULL,
    source_ip TEXT NOT NULL,
    action TEXT NOT NULL,
    target_type TEXT NOT NULL,
    target_id TEXT NOT NULL,
    outcome TEXT NOT NULL CONSTRAINT cloud_admin_audit_logs_outcome_check
        CHECK (outcome IN ('succeeded', 'accepted', 'rejected', 'failed')),
    detail_json JSONB NOT NULL DEFAULT '{}'::jsonb
);
CREATE INDEX cloud_admin_audit_logs_occurred_idx ON cloud_admin_audit_logs (occurred_at DESC, audit_id DESC);
CREATE INDEX cloud_admin_audit_logs_target_idx ON cloud_admin_audit_logs (target_type, target_id, occurred_at DESC);

CREATE TABLE cloud_system_policy (
    singleton BOOLEAN PRIMARY KEY DEFAULT TRUE CONSTRAINT cloud_system_policy_singleton_check CHECK (singleton),
    invitations_enabled BOOLEAN NOT NULL DEFAULT TRUE,
    updated_at TIMESTAMPTZ NOT NULL
);
INSERT INTO cloud_system_policy (singleton, invitations_enabled, updated_at) VALUES (TRUE, TRUE, NOW());

REVOKE ALL PRIVILEGES ON TABLE cloud_admin_audit_logs, cloud_system_policy FROM PUBLIC;
REVOKE ALL PRIVILEGES ON SEQUENCE cloud_admin_audit_logs_audit_id_seq FROM PUBLIC;
