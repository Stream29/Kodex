-- Shared by fresh initialization and the offline v20 migration.
CREATE TABLE cloud_web_push_subscriptions (
    binding_id TEXT PRIMARY KEY DEFAULT gen_random_uuid()::text,
    session_id_hash TEXT NOT NULL REFERENCES cloud_browser_sessions(session_id_hash) ON DELETE CASCADE,
    scope_url TEXT NOT NULL,
    endpoint TEXT,
    p256dh TEXT,
    auth_secret TEXT,
    enabled BOOLEAN NOT NULL DEFAULT FALSE,
    version BIGINT NOT NULL DEFAULT 0 CHECK (version >= 0),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (session_id_hash, scope_url),
    CONSTRAINT chk_push_material CHECK (
        enabled = (endpoint IS NOT NULL) AND enabled = (p256dh IS NOT NULL) AND enabled = (auth_secret IS NOT NULL)
    )
);
CREATE UNIQUE INDEX idx_push_endpoint ON cloud_web_push_subscriptions(endpoint) WHERE enabled;
REVOKE ALL ON TABLE cloud_web_push_subscriptions FROM PUBLIC;
DO $$ BEGIN
    IF to_regrole('kodex_sql_ro') IS NOT NULL THEN
        REVOKE ALL ON TABLE cloud_web_push_subscriptions FROM kodex_sql_ro;
        IF has_any_column_privilege('kodex_sql_ro', 'cloud_web_push_subscriptions', 'SELECT,INSERT,UPDATE,REFERENCES')
            OR has_table_privilege('kodex_sql_ro', 'cloud_web_push_subscriptions', 'DELETE,TRUNCATE,TRIGGER') THEN
            RAISE EXCEPTION 'Unexpected inherited permissions on private push subscriptions';
        END IF;
    END IF;
END $$;
