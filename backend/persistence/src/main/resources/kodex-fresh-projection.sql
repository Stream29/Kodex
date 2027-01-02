-- Final-state fresh-initialization DDL for bounded projection journal lanes and changes
-- (R5 §2.1, §2.3, §2.6, M4; decoupled from concrete schema version coordinates per DBXYZ R4).
--
-- Orchestration contract (for PostgresSchema.kt fresh assembly):
-- - Runs inside the fresh-initialization transaction under the trusted
--   SET LOCAL search_path = <quoted_schema>, pg_catalog, pg_temp.
-- - Runs AFTER kodex-fresh-identity.sql (requires tenants(tenant_id) and users(user_id, tenant_id))
--   and BEFORE final PUBLIC REVOKE / SchemaAclFreshInitializer role grants.
-- - Contains no schema_version writes, no legacy upgrade/backfill DML, no DROP statements,
--   and no role-specific GRANT/REVOKE or GUC role blocks (only PUBLIC REVOKE on the new private
--   tables and SECURITY DEFINER initialization trigger functions).
--
-- Principal scope & cascade contract:
-- - Canonical typed non-nullable collision-free scope key (COLLATE "C"):
--     * Personal lanes (8 per user):    scope = 'personal:' || tenant_id || ':' || owner_user_id, lane IN 0..7
--     * Resource lane (1 per tenant):   scope = 'tenant_resource:' || tenant_id, lane = 0
--   (tenants.tenant_id and users.user_id are constrained to lowercase UUIDs without ':').
-- - Real principal foreign keys without nullable composite PKs or synthetic users:
--     * tenant_id REFERENCES tenants(tenant_id) ON DELETE CASCADE
--     * (owner_user_id, tenant_id) REFERENCES users(user_id, tenant_id) ON DELETE CASCADE (MATCH SIMPLE)
-- - projection_change references projection_lane(scope, lane) ON DELETE CASCADE and intentionally
--   holds NO foreign keys to agents or schedules so entity deletion never erases removal records.
-- - Writers flush exclusively via UPDATE projection_lane ... RETURNING (never INSERT/UPSERT),
--   avoiding reverse FK locks on users/tenants; principal deletion cascades cleanly via
--   idx_projection_lane_tenant_owner and projection_change_pkey.

DO $fresh_projection_pre$
DECLARE
    v_schema TEXT := pg_catalog.current_schema();
    v_ns_oid OID;
    v_ns_owner OID;
    v_bad_grantee TEXT;
BEGIN
    IF pg_catalog.current_setting('standard_conforming_strings') <> 'on' THEN
        RAISE EXCEPTION 'kodex-fresh-projection.sql requires standard_conforming_strings = on';
    END IF;
    IF v_schema IS NULL OR v_schema = '' OR v_schema LIKE 'pg\_%' OR v_schema = 'information_schema' THEN
        RAISE EXCEPTION 'Invalid target schema for projection lane installation: %', COALESCE(v_schema, '<null>');
    END IF;
    SELECT oid, nspowner INTO v_ns_oid, v_ns_owner
    FROM pg_catalog.pg_namespace
    WHERE nspname = v_schema;
    IF v_ns_oid IS NULL THEN
        RAISE EXCEPTION 'Target schema % does not exist', v_schema;
    END IF;
    IF pg_catalog.has_schema_privilege('public', v_ns_oid, 'CREATE') THEN
        RAISE EXCEPTION 'Refusing to install SECURITY DEFINER projection triggers while PUBLIC has CREATE on schema %', v_schema;
    END IF;
    SELECT CASE WHEN a.grantee = 0 THEN 'PUBLIC' ELSE COALESCE(r.rolname, a.grantee::text) END
    INTO v_bad_grantee
    FROM pg_catalog.pg_namespace n
    CROSS JOIN LATERAL pg_catalog.aclexplode(n.nspacl) a
    LEFT JOIN pg_catalog.pg_roles r ON r.oid = a.grantee
    WHERE n.oid = v_ns_oid
      AND a.privilege_type = 'CREATE'
      AND (
          a.grantee = 0
          OR (
              NOT COALESCE(r.rolsuper, FALSE)
              AND NOT pg_catalog.pg_has_role(a.grantee, v_ns_owner, 'USAGE')
          )
      )
    LIMIT 1;
    IF v_bad_grantee IS NOT NULL THEN
        RAISE EXCEPTION 'Refusing to install SECURITY DEFINER projection triggers while untrusted role % has CREATE on schema %',
            v_bad_grantee, v_schema;
    END IF;
END $fresh_projection_pre$;

CREATE TABLE projection_lane (
    scope TEXT COLLATE "C" NOT NULL,
    lane SMALLINT NOT NULL,
    scope_kind TEXT NOT NULL,
    tenant_id TEXT NOT NULL,
    owner_user_id TEXT,
    tail BIGINT NOT NULL DEFAULT 0,
    retained_from BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT projection_lane_pkey PRIMARY KEY (scope, lane),
    CONSTRAINT projection_lane_tenant_fkey
        FOREIGN KEY (tenant_id) REFERENCES tenants(tenant_id) ON DELETE CASCADE,
    CONSTRAINT projection_lane_owner_fkey
        FOREIGN KEY (owner_user_id, tenant_id) REFERENCES users(user_id, tenant_id) ON DELETE CASCADE,
    CONSTRAINT projection_lane_scope_kind_check CHECK (
        scope_kind IN ('personal', 'tenant_resource')
    ),
    CONSTRAINT projection_lane_scope_shape_check CHECK (
        (
            scope_kind = 'personal'
            AND owner_user_id IS NOT NULL
            AND scope = (('personal:' || tenant_id || ':' || owner_user_id) COLLATE "C")
            AND lane BETWEEN 0 AND 7
        )
        OR (
            scope_kind = 'tenant_resource'
            AND owner_user_id IS NULL
            AND scope = (('tenant_resource:' || tenant_id) COLLATE "C")
            AND lane = 0
        )
    ),
    CONSTRAINT projection_lane_bounds_check CHECK (
        retained_from >= 0 AND tail >= retained_from
    )
);

-- Supports FK ON DELETE CASCADE from both tenants(tenant_id) and users(user_id, tenant_id).
CREATE INDEX idx_projection_lane_tenant_owner
    ON projection_lane (tenant_id, owner_user_id);

CREATE TABLE projection_change (
    scope TEXT COLLATE "C" NOT NULL,
    lane SMALLINT NOT NULL,
    position BIGINT NOT NULL,
    change_set TEXT NOT NULL,
    committed_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT projection_change_pkey PRIMARY KEY (scope, lane, position),
    CONSTRAINT projection_change_lane_fkey
        FOREIGN KEY (scope, lane) REFERENCES projection_lane(scope, lane) ON DELETE CASCADE,
    CONSTRAINT projection_change_position_check CHECK (position >= 1),
    CONSTRAINT projection_change_change_set_size_check CHECK (
        pg_catalog.octet_length(change_set) BETWEEN 1 AND 16384
    )
);

DO $fresh_projection_init_fns$
DECLARE
    v_schema TEXT := pg_catalog.current_schema();
    v_ident TEXT := pg_catalog.quote_ident(v_schema);
BEGIN
    EXECUTE pg_catalog.format(
        $fn$
        CREATE FUNCTION %1$I.init_tenant_projection_lane()
        RETURNS TRIGGER
        LANGUAGE plpgsql
        SECURITY DEFINER
        SET search_path = pg_catalog, %2$s, pg_temp
        AS $body$
        BEGIN
            INSERT INTO %1$I.projection_lane (
                scope, lane, scope_kind, tenant_id, owner_user_id, tail, retained_from
            ) VALUES (
                'tenant_resource:' || NEW.tenant_id,
                0::smallint,
                'tenant_resource',
                NEW.tenant_id,
                NULL,
                0::bigint,
                0::bigint
            );
            RETURN NULL;
        END;
        $body$;
        $fn$,
        v_schema, v_ident
    );

    EXECUTE pg_catalog.format(
        $fn$
        CREATE FUNCTION %1$I.init_user_projection_lanes()
        RETURNS TRIGGER
        LANGUAGE plpgsql
        SECURITY DEFINER
        SET search_path = pg_catalog, %2$s, pg_temp
        AS $body$
        BEGIN
            INSERT INTO %1$I.projection_lane (
                scope, lane, scope_kind, tenant_id, owner_user_id, tail, retained_from
            )
            SELECT
                'personal:' || NEW.tenant_id || ':' || NEW.user_id,
                g.lane::smallint,
                'personal',
                NEW.tenant_id,
                NEW.user_id,
                0::bigint,
                0::bigint
            FROM pg_catalog.generate_series(0, 7) AS g(lane);
            RETURN NULL;
        END;
        $body$;
        $fn$,
        v_schema, v_ident
    );

    EXECUTE pg_catalog.format('REVOKE ALL PRIVILEGES ON TABLE %1$I.projection_lane FROM PUBLIC', v_schema);
    EXECUTE pg_catalog.format('REVOKE ALL PRIVILEGES ON TABLE %1$I.projection_change FROM PUBLIC', v_schema);
    EXECUTE pg_catalog.format('REVOKE ALL PRIVILEGES ON FUNCTION %1$I.init_tenant_projection_lane() FROM PUBLIC', v_schema);
    EXECUTE pg_catalog.format('REVOKE ALL PRIVILEGES ON FUNCTION %1$I.init_user_projection_lanes() FROM PUBLIC', v_schema);
END $fresh_projection_init_fns$;

CREATE TRIGGER tenants_init_projection_lane
    AFTER INSERT ON tenants
    FOR EACH ROW
    EXECUTE FUNCTION init_tenant_projection_lane();

CREATE TRIGGER users_init_projection_lanes
    AFTER INSERT ON users
    FOR EACH ROW
    EXECUTE FUNCTION init_user_projection_lanes();
