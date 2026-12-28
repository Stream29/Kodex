ALTER TABLE cloud_webauthn_credentials
    ALTER COLUMN user_id SET NOT NULL, ALTER COLUMN user_handle SET NOT NULL,
    ADD FOREIGN KEY (user_id) REFERENCES users(user_id) ON DELETE CASCADE;
ALTER TABLE cloud_browser_sessions ALTER COLUMN user_id SET NOT NULL,
    ADD FOREIGN KEY (user_id) REFERENCES users(user_id) ON DELETE CASCADE;
ALTER TABLE user_web_push_subscriptions ALTER COLUMN user_id SET NOT NULL,
    ADD FOREIGN KEY (user_id) REFERENCES users(user_id) ON DELETE CASCADE;
ALTER TABLE cloud_device_tokens
    ADD FOREIGN KEY (user_id) REFERENCES users(user_id) ON DELETE CASCADE,
    ADD FOREIGN KEY (bound_environment_id) REFERENCES cloud_environments(environment_id) ON DELETE CASCADE,
    ADD CONSTRAINT cloud_device_tokens_owner_check CHECK (
        (role = 'FrontendClient' AND user_id IS NOT NULL AND bound_environment_id IS NULL) OR
        (role = 'EnvironmentAgent' AND user_id IS NULL AND bound_environment_id IS NOT NULL)
    );
ALTER TABLE cloud_device_auth
    ADD FOREIGN KEY (approved_user_id) REFERENCES users(user_id) ON DELETE CASCADE,
    ADD CONSTRAINT cloud_device_auth_target_check CHECK (target_owner_kind IS NULL OR target_owner_kind IN ('user', 'tenant'));
ALTER TABLE cloud_passkey_challenges ADD FOREIGN KEY (user_id) REFERENCES users(user_id) ON DELETE CASCADE;

ALTER TABLE cloud_providers DROP CONSTRAINT uq_cloud_providers_label,
    ALTER COLUMN owner_kind SET NOT NULL,
    ADD FOREIGN KEY (tenant_id) REFERENCES tenants(tenant_id) ON DELETE CASCADE,
    ADD FOREIGN KEY (user_id, tenant_id) REFERENCES users(user_id, tenant_id) ON DELETE CASCADE,
    ADD CONSTRAINT cloud_providers_owner_check CHECK (
        (owner_kind = 'platform' AND tenant_id IS NULL AND user_id IS NULL) OR
        (owner_kind = 'tenant' AND tenant_id IS NOT NULL AND user_id IS NULL) OR
        (owner_kind = 'user' AND tenant_id IS NOT NULL AND user_id IS NOT NULL)
    );
CREATE UNIQUE INDEX uq_cloud_providers_tenant_label ON cloud_providers (tenant_id, label) WHERE tenant_id IS NOT NULL;
CREATE UNIQUE INDEX uq_cloud_providers_platform_label ON cloud_providers (label) WHERE owner_kind = 'platform';

-- Serialize overlapping label claims across the two disjoint partial indexes. A fixed
-- repeatable-read snapshot cannot see the preceding claimant after waiting for the lock.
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

ALTER TABLE cloud_environments ALTER COLUMN owner_kind SET NOT NULL, ALTER COLUMN tenant_id SET NOT NULL,
    ADD FOREIGN KEY (tenant_id) REFERENCES tenants(tenant_id) ON DELETE CASCADE,
    ADD FOREIGN KEY (user_id, tenant_id) REFERENCES users(user_id, tenant_id) ON DELETE CASCADE,
    ADD CONSTRAINT cloud_environments_owner_check CHECK (owner_kind IN ('user', 'tenant') AND (owner_kind = 'user') = (user_id IS NOT NULL));
CREATE UNIQUE INDEX uq_cloud_environments_active_name ON cloud_environments
    (tenant_id, COALESCE(NULLIF(btrim(custom_display_name), ''), display_name)) WHERE revoked_at IS NULL;
ALTER TABLE cloud_oauth_attempts ALTER COLUMN owner_kind SET NOT NULL, ALTER COLUMN tenant_id SET NOT NULL,
    ADD FOREIGN KEY (tenant_id) REFERENCES tenants(tenant_id) ON DELETE CASCADE,
    ADD FOREIGN KEY (user_id, tenant_id) REFERENCES users(user_id, tenant_id) ON DELETE CASCADE,
    ADD CONSTRAINT cloud_oauth_attempts_owner_check CHECK (owner_kind IN ('user', 'tenant') AND (owner_kind = 'user') = (user_id IS NOT NULL));
