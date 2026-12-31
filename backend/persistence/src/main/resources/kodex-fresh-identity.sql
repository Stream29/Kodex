-- Final-state PostgreSQL v33 fresh-initialization DDL: backend identity tables,
-- immutable-identity triggers, and pure IMMUTABLE Agent validation functions.
--
-- Orchestration contract (#11550 / PostgresSchema.kt):
-- - Runs inside the fresh-initialization transaction under the trusted
--   SET LOCAL search_path = <quoted_schema>, pg_catalog, pg_temp.
-- - Runs immediately after Kotlin creates and populates schema_version and BEFORE
--   :agent-core-storage-postgres core tables (agent_commits and agent_frozen_outcomes
--   CHECK constraints reference agent_pending_items_valid and agent_frozen_outcome_valid).
-- - Contains no schema_version DDL, no legacy DML/cleanup, and no GRANT/REVOKE/GUC
--   role statements (PUBLIC REVOKE and role grants run at the end of fresh initialization).

DO $fresh_identity_pre$
BEGIN
    IF pg_catalog.current_setting('standard_conforming_strings') <> 'on' THEN
        RAISE EXCEPTION 'kodex-fresh-identity.sql requires standard_conforming_strings = on';
    END IF;
END $fresh_identity_pre$;

CREATE TABLE tenants (
    tenant_id TEXT PRIMARY KEY DEFAULT pg_catalog.gen_random_uuid()::text,
    name TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    deleting_at TIMESTAMPTZ,
    CONSTRAINT tenants_tenant_id_uuid_check CHECK (
        tenant_id COLLATE "C" ~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
    )
);
CREATE INDEX tenants_deleting_at_idx ON tenants (deleting_at) WHERE deleting_at IS NOT NULL;

CREATE TABLE users (
    user_id TEXT PRIMARY KEY DEFAULT pg_catalog.gen_random_uuid()::text,
    tenant_id TEXT NOT NULL REFERENCES tenants(tenant_id) ON DELETE RESTRICT,
    username TEXT COLLATE "C" NOT NULL,
    email TEXT COLLATE "C",
    email_verified_at TIMESTAMPTZ,
    display_name TEXT NOT NULL,
    password_hash TEXT NOT NULL,
    password_updated_at TIMESTAMPTZ NOT NULL,
    tenant_role TEXT NOT NULL,
    deleting_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL,
    UNIQUE (user_id, tenant_id),
    CONSTRAINT users_username_key UNIQUE (username),
    CONSTRAINT users_email_key UNIQUE (email),
    CONSTRAINT users_tenant_role_check CHECK (tenant_role IN ('owner', 'admin', 'member')),
    CONSTRAINT users_user_id_uuid_check CHECK (
        user_id COLLATE "C" ~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
    ),
    CONSTRAINT users_username_check CHECK (
        username ~ '^[a-z0-9][a-z0-9._-]{0,63}$'
        AND username !~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
    ),
    CONSTRAINT users_email_check CHECK (
        email IS NULL
        OR (
            pg_catalog.char_length(email) <= 254
            AND pg_catalog.char_length(pg_catalog.split_part(email, '@', 1)) <= 64
            AND email ~ '^[a-z0-9_+%-]+(\.[a-z0-9_+%-]+)*@[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?(\.[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?)+$'
        )
    ),
    CONSTRAINT users_display_name_check CHECK (
        display_name <> ''
        AND pg_catalog.btrim(
            display_name,
            U&'\0009\000A\000B\000C\000D\001C\001D\001E\001F\0020\00A0\1680\2000\2001\2002\2003\2004\2005\2006\2007\2008\2009\200A\2028\2029\202F\205F\3000'
        ) = display_name
        AND display_name COLLATE "C" !~ '[\u0001-\u001f\u007f-\u009f]'
    ),
    CONSTRAINT users_email_verified_at_check CHECK (
        email_verified_at IS NULL OR email IS NOT NULL
    )
);
CREATE UNIQUE INDEX users_single_active_owner_idx ON users (tenant_id)
    WHERE tenant_role = 'owner' AND deleting_at IS NULL;
CREATE INDEX users_active_tenant_user_idx ON users (tenant_id, user_id)
    WHERE deleting_at IS NULL;

-- Hash-locked prosrc (cloud-v22.sql:19-22); preserve verbatim body bytes.
CREATE FUNCTION reject_identity_change() RETURNS trigger LANGUAGE plpgsql SET search_path TO pg_catalog AS $$
BEGIN
    RAISE check_violation USING MESSAGE = 'Tenant and user identities are immutable';
END $$;
CREATE TRIGGER tenants_fixed_identity BEFORE UPDATE OF tenant_id ON tenants
    FOR EACH ROW WHEN (OLD.tenant_id IS DISTINCT FROM NEW.tenant_id) EXECUTE FUNCTION reject_identity_change();
CREATE TRIGGER users_fixed_identity BEFORE UPDATE OF user_id, tenant_id ON users
    FOR EACH ROW WHEN ((OLD.user_id, OLD.tenant_id) IS DISTINCT FROM (NEW.user_id, NEW.tenant_id))
    EXECUTE FUNCTION reject_identity_change();

-- Hash-locked prosrc (cloud-v29-agent-access.sql:57-84); preserve verbatim body bytes.
-- PendingAwait stores the concrete Occurred serializer, not a polymorphic EventOutcome.
CREATE FUNCTION agent_frozen_outcome_valid(result jsonb) RETURNS boolean
LANGUAGE sql IMMUTABLE SET search_path TO pg_catalog AS $outcome$
    SELECT (jsonb_typeof(result) = 'object'
        AND jsonb_typeof(result->'event_id') = 'string'
        AND jsonb_typeof(result->'payload_json') = 'string'
        AND (NOT result ? 'occurred_at' OR jsonb_typeof(result->'occurred_at') IN ('string', 'null'))
        AND (NOT result ? 'owner_agent_id' OR (
            jsonb_typeof(result->'owner_agent_id') = 'number'
            AND result->>'owner_agent_id' ~ '^[0-9]+$'
            AND (result->'owner_agent_id') <= '2147483647'::jsonb))
        AND (NOT result ? 'type' OR result->>'type' = 'occurred')) IS TRUE
$outcome$;

CREATE FUNCTION agent_pending_items_valid(doc jsonb, legacy boolean) RETURNS boolean
LANGUAGE sql IMMUTABLE SET search_path TO pg_catalog AS $pending$
    SELECT (doc->>'type' = 'Snapshot.PendingTools'
        AND jsonb_typeof(doc->'items') = 'array'
        AND NOT EXISTS (
            SELECT FROM jsonb_array_elements(doc->'items') item
            WHERE (jsonb_typeof(item) = 'object' AND jsonb_typeof(item->'type') = 'string'
                AND item->>'type' <> ''
                AND NOT item ?| ARRAY['immediateOutcome', 'outcomeFrozen']
                AND (item->>'type' <> 'await_event' OR (
                    jsonb_typeof(item->'call_id') = 'string' AND jsonb_typeof(item->'arguments') = 'object'))
                AND (NOT item ? 'immediate_outcome' OR (legacy AND item->>'type' = 'await_event'))
                AND (NOT item ? 'outcome_frozen' OR (NOT legacy AND item->>'type' = 'await_event'
                    AND jsonb_typeof(item->'outcome_frozen') = 'boolean'))) IS NOT TRUE
        )) IS TRUE
$pending$;
