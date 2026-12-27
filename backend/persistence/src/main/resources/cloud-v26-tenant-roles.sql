-- Shared by fresh initialization and the offline v25 upgrade.
ALTER TABLE users DROP CONSTRAINT users_tenant_role_check;
ALTER TABLE users ADD CONSTRAINT users_tenant_role_check CHECK (tenant_role IN ('owner', 'admin', 'member'));
ALTER TABLE tenant_invitations DROP CONSTRAINT tenant_invitations_role_check;
ALTER TABLE tenant_invitations ADD CONSTRAINT tenant_invitations_role_check CHECK (role IN ('owner', 'admin', 'member'));

WITH ranked_owners AS (
    SELECT user_id,
           row_number() OVER (PARTITION BY tenant_id ORDER BY created_at ASC, user_id ASC) AS rn
    FROM users
    WHERE deleting_at IS NULL AND tenant_role = 'owner'
)
UPDATE users u
SET tenant_role = 'admin'
FROM ranked_owners r
WHERE u.user_id = r.user_id AND r.rn > 1;

DELETE FROM tenant_invitations i
WHERE i.accepted_at IS NULL
  AND i.role = 'owner'
  AND EXISTS (
      SELECT 1 FROM users u
      WHERE u.tenant_id = i.tenant_id
        AND u.deleting_at IS NULL
        AND u.tenant_role = 'owner'
  );

CREATE UNIQUE INDEX users_single_active_owner_idx ON users (tenant_id)
    WHERE tenant_role = 'owner' AND deleting_at IS NULL;
