-- Shared v27 catalog projection DDL for fresh initialization and v26 -> v27 upgrades.
-- Caller must hold schema locks and run in READ COMMITTED with search_path = <target_schema>, pg_catalog, pg_temp.

DO $$
DECLARE
    v_schema TEXT := pg_catalog.current_schema();
    v_ns_oid OID;
    v_ns_owner OID;
    v_bad_grantee TEXT;
BEGIN
    IF v_schema IS NULL OR v_schema = '' OR v_schema LIKE 'pg\_%' OR v_schema = 'information_schema' THEN
        RAISE EXCEPTION 'Invalid target schema for v27 catalog migration: %', coalesce(v_schema, '<null>');
    END IF;
    SELECT oid, nspowner INTO v_ns_oid, v_ns_owner
    FROM pg_catalog.pg_namespace
    WHERE nspname = v_schema;
    IF v_ns_oid IS NULL THEN
        RAISE EXCEPTION 'Target schema % does not exist', v_schema;
    END IF;
    IF pg_catalog.has_schema_privilege('public', v_ns_oid, 'CREATE') THEN
        RAISE EXCEPTION 'Refusing to install SECURITY DEFINER catalog triggers while PUBLIC has CREATE on schema %', v_schema;
    END IF;
    SELECT CASE WHEN a.grantee = 0 THEN 'PUBLIC' ELSE coalesce(r.rolname, a.grantee::text) END
    INTO v_bad_grantee
    FROM pg_catalog.pg_namespace n
    CROSS JOIN LATERAL pg_catalog.aclexplode(n.nspacl) a
    LEFT JOIN pg_catalog.pg_roles r ON r.oid = a.grantee
    WHERE n.oid = v_ns_oid
      AND a.privilege_type = 'CREATE'
      AND (
          a.grantee = 0
          OR (
              NOT coalesce(r.rolsuper, FALSE)
              AND NOT pg_catalog.pg_has_role(a.grantee, v_ns_owner, 'USAGE')
          )
      )
    LIMIT 1;
    IF v_bad_grantee IS NOT NULL THEN
        RAISE EXCEPTION 'Refusing to install SECURITY DEFINER catalog triggers while untrusted role % has CREATE on schema %',
            v_bad_grantee, v_schema;
    END IF;
END $$;

ALTER TABLE agents ADD COLUMN catalog_frontier TEXT;

-- Backfill every existing row (roots including archived; subagents stay NULL).
UPDATE agents
SET catalog_frontier = CASE
    WHEN parent_agent_id IS NULL THEN agent_history_frontier(agent_id)
    ELSE NULL
END;

DO $$
DECLARE
    v_mismatch BIGINT;
BEGIN
    SELECT count(*) INTO v_mismatch
    FROM agents a
    WHERE (a.parent_agent_id IS NULL AND a.catalog_frontier IS DISTINCT FROM agent_history_frontier(a.agent_id))
       OR (a.parent_agent_id IS NOT NULL AND a.catalog_frontier IS NOT NULL);
    IF v_mismatch <> 0 THEN
        RAISE EXCEPTION 'agents.catalog_frontier backfill mismatch count=%', v_mismatch;
    END IF;
END $$;

ALTER TABLE agents
    ADD CONSTRAINT agents_catalog_frontier_check CHECK (
        (
            parent_agent_id IS NULL
            AND catalog_frontier IS NOT NULL
            AND catalog_frontier IN (
                'tool_pending',
                'await_pending',
                'empty',
                'error',
                'completed_success',
                'resuming',
                'user_message',
                'tool_completed',
                'assistant_commentary'
            )
        )
        OR (parent_agent_id IS NOT NULL AND catalog_frontier IS NULL)
    );

CREATE TABLE catalog_owner_revision (
    tenant_id TEXT NOT NULL,
    owner_user_id TEXT NOT NULL,
    slot SMALLINT NOT NULL CONSTRAINT catalog_owner_revision_slot_check CHECK (slot BETWEEN 0 AND 31),
    revision xid8 NOT NULL,
    PRIMARY KEY (tenant_id, owner_user_id, slot),
    FOREIGN KEY (owner_user_id, tenant_id) REFERENCES users(user_id, tenant_id) ON DELETE CASCADE
);

INSERT INTO catalog_owner_revision (tenant_id, owner_user_id, slot, revision)
SELECT u.tenant_id, u.user_id, g.slot::smallint, pg_catalog.pg_current_xact_id()
FROM users u
CROSS JOIN pg_catalog.generate_series(0, 31) AS g(slot);

DROP INDEX idx_agents_tenant;
DROP INDEX idx_agents_acp_client_config;

CREATE INDEX idx_agents_tenant_owner_env
    ON agents (tenant_id, owner_user_id, cwd_environment);

CREATE INDEX idx_agents_roots_owner_env_cwd
    ON agents (tenant_id, owner_user_id, cwd_environment, cwd_path)
    WHERE parent_agent_id IS NULL;

CREATE INDEX idx_agents_acp_client_config
    ON agents ((provider_config->>'clientConfigId'), tenant_id, owner_user_id)
    WHERE provider_config->>'type' = 'acp';

CREATE OR REPLACE VIEW session_catalog_view WITH (security_invoker = true, security_barrier = true) AS
SELECT a.agent_id AS root_agent_id, a.cwd_environment, a.cwd_path, a.provider_config,
       a.name, a.archived_at, lower(split_part(a.session_type, '.', 2)) AS session_lifecycle,
       (a.catalog_frontier = 'error') AS frontier_is_error,
       a.created_at, a.updated_at, a.session_type, a.owner_user_id, a.tenant_id
FROM agents a CROSS JOIN (SELECT 1) AS read_only
WHERE a.parent_agent_id IS NULL;

DO $$
DECLARE
    v_schema TEXT := pg_catalog.current_schema();
    v_ident TEXT := pg_catalog.quote_ident(v_schema);
BEGIN
    EXECUTE format(
        $fn$
        CREATE FUNCTION %1$I.bump_catalog_owner_revision(p_tenant_id TEXT, p_owner_user_id TEXT)
        RETURNS VOID
        LANGUAGE plpgsql
        SECURITY DEFINER
        SET search_path = pg_catalog, %2$s, pg_temp
        AS $body$
        DECLARE
            v_xid xid8 := pg_catalog.pg_current_xact_id();
            v_slot SMALLINT := (pg_catalog.mod((v_xid::text)::numeric, 32))::smallint;
        BEGIN
            UPDATE %1$I.catalog_owner_revision
            SET revision = v_xid
            WHERE tenant_id = p_tenant_id
              AND owner_user_id = p_owner_user_id
              AND slot = v_slot
              AND revision IS DISTINCT FROM v_xid;
            IF NOT FOUND THEN
                IF NOT EXISTS (
                    SELECT 1 FROM %1$I.catalog_owner_revision
                    WHERE tenant_id = p_tenant_id
                      AND owner_user_id = p_owner_user_id
                      AND slot = v_slot
                ) THEN
                    RAISE EXCEPTION 'Missing catalog_owner_revision slot %% for user %% in tenant %%',
                        v_slot, p_owner_user_id, p_tenant_id
                        USING ERRCODE = 'integrity_constraint_violation';
                END IF;
            END IF;
        END;
        $body$;
        $fn$,
        v_schema, v_ident
    );

    EXECUTE format(
        $fn$
        CREATE FUNCTION %1$I.init_catalog_owner_revision()
        RETURNS TRIGGER
        LANGUAGE plpgsql
        SECURITY DEFINER
        SET search_path = pg_catalog, %2$s, pg_temp
        AS $body$
        DECLARE
            v_xid xid8 := pg_catalog.pg_current_xact_id();
        BEGIN
            INSERT INTO %1$I.catalog_owner_revision (tenant_id, owner_user_id, slot, revision)
            SELECT NEW.tenant_id, NEW.user_id, g.slot::smallint, v_xid
            FROM pg_catalog.generate_series(0, 31) AS g(slot);
            RETURN NULL;
        END;
        $body$;
        $fn$,
        v_schema, v_ident
    );

    EXECUTE format(
        $fn$
        CREATE FUNCTION %1$I.record_agent_catalog_change()
        RETURNS TRIGGER
        LANGUAGE plpgsql
        SECURITY DEFINER
        SET search_path = pg_catalog, %2$s, pg_temp
        AS $body$
        BEGIN
            IF EXISTS (
                SELECT 1 FROM %1$I.users
                WHERE user_id = NEW.owner_user_id AND tenant_id = NEW.tenant_id
            ) THEN
                PERFORM %1$I.bump_catalog_owner_revision(NEW.tenant_id, NEW.owner_user_id);
            END IF;
            RETURN NULL;
        END;
        $body$;
        $fn$,
        v_schema, v_ident
    );

    EXECUTE format(
        $fn$
        CREATE FUNCTION %1$I.record_agent_catalog_delete()
        RETURNS TRIGGER
        LANGUAGE plpgsql
        SECURITY DEFINER
        SET search_path = pg_catalog, %2$s, pg_temp
        AS $body$
        DECLARE
            v_owner RECORD;
        BEGIN
            FOR v_owner IN
                SELECT DISTINCT o.tenant_id, o.owner_user_id
                FROM removed o
                JOIN %1$I.users u ON u.user_id = o.owner_user_id AND u.tenant_id = o.tenant_id
                ORDER BY o.tenant_id, o.owner_user_id
            LOOP
                PERFORM %1$I.bump_catalog_owner_revision(v_owner.tenant_id, v_owner.owner_user_id);
            END LOOP;
            RETURN NULL;
        END;
        $body$;
        $fn$,
        v_schema, v_ident
    );

    EXECUTE format('REVOKE ALL ON TABLE %1$I.catalog_owner_revision FROM PUBLIC', v_schema);
    EXECUTE format('REVOKE ALL ON FUNCTION %1$I.bump_catalog_owner_revision(text, text) FROM PUBLIC', v_schema);
    EXECUTE format('REVOKE ALL ON FUNCTION %1$I.init_catalog_owner_revision() FROM PUBLIC', v_schema);
    EXECUTE format('REVOKE ALL ON FUNCTION %1$I.record_agent_catalog_change() FROM PUBLIC', v_schema);
    EXECUTE format('REVOKE ALL ON FUNCTION %1$I.record_agent_catalog_delete() FROM PUBLIC', v_schema);

    IF pg_catalog.to_regrole('kodex_sql_ro') IS NOT NULL THEN
        EXECUTE format('REVOKE ALL ON TABLE %1$I.catalog_owner_revision FROM kodex_sql_ro', v_schema);
        EXECUTE format('REVOKE ALL ON FUNCTION %1$I.bump_catalog_owner_revision(text, text) FROM kodex_sql_ro', v_schema);
        EXECUTE format('REVOKE ALL ON FUNCTION %1$I.init_catalog_owner_revision() FROM kodex_sql_ro', v_schema);
        EXECUTE format('REVOKE ALL ON FUNCTION %1$I.record_agent_catalog_change() FROM kodex_sql_ro', v_schema);
        EXECUTE format('REVOKE ALL ON FUNCTION %1$I.record_agent_catalog_delete() FROM kodex_sql_ro', v_schema);
    END IF;
END $$;

CREATE TRIGGER users_init_catalog_owner_revision
    AFTER INSERT ON users
    FOR EACH ROW
    EXECUTE FUNCTION init_catalog_owner_revision();

CREATE CONSTRAINT TRIGGER agents_catalog_revision_changed
    AFTER INSERT OR UPDATE OF
        name, session_type, archived_at, cwd_environment, cwd_path,
        provider_config, created_at, updated_at, revert_clock, catalog_frontier
    ON agents
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW
    EXECUTE FUNCTION record_agent_catalog_change();

CREATE TRIGGER agents_catalog_revision_deleted
    AFTER DELETE ON agents
    REFERENCING OLD TABLE AS removed
    FOR EACH STATEMENT
    EXECUTE FUNCTION record_agent_catalog_delete();
