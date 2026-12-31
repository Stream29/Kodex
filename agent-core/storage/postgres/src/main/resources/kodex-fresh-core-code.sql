-- Final-state PostgreSQL v33 fresh-schema core functions, views, catalog projection triggers,
-- ownership trigger, and core RLS owned by :agent-core-storage-postgres.
-- Stage 5 of coreDdlForSchema (empty schemas only): caller owns the transaction and sets
-- search_path to <quoted_target_schema>, pg_catalog, pg_temp after Stages 1-4.
-- Note: agents_tenant_read depends on Stage 6 agent_sql_owner_token(text) and is installed in Stage 6.
-- Optional subagent_directory remains installed separately by installSubagentDirectory.
-- Preserves verbatim prosrc for all hash-pinned functions (agent_history_position,
-- agent_history_frontier, is_public_agent_commit, require_agent_owner).

DO $$
DECLARE
    v_schema TEXT := pg_catalog.current_schema();
    v_ns_oid OID;
    v_ns_owner OID;
    v_bad_grantee TEXT;
BEGIN
    IF v_schema IS NULL OR v_schema = '' OR v_schema LIKE 'pg\_%' OR v_schema = 'information_schema' THEN
        RAISE EXCEPTION 'Invalid target schema for fresh core code installation: %', coalesce(v_schema, '<null>');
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

CREATE FUNCTION agent_history_position(target INTEGER, through_index BIGINT)
RETURNS TABLE (
    state_id BIGINT, state_index BIGINT, state_at TIMESTAMPTZ,
    state_type TEXT, state_payload JSONB,
    pending_index BIGINT, pending_payload JSONB
) LANGUAGE sql STABLE PARALLEL SAFE SET search_path FROM CURRENT AS $$
    WITH state_types(t) AS (VALUES
        ('IndexEvent.Steer'), ('AssistantMessage.Commentary'), ('AssistantMessage.Final'),
        ('CompactionPoint'), ('Completed.Success'), ('Completed.Failure'), ('Resume'),
        ('Work.CompletedTool'), ('Work.Event'), ('Work.Reasoning'), ('Work.Unknown')
    )
    SELECT h.id, h.commit_index, h.created_at, h.commit_type,
        CASE WHEN h.commit_type IN ('Completed.Failure', 'Resume') THEN h.payload END,
        p.commit_index, p.payload
    FROM (VALUES (1)) anchor(x)
    LEFT JOIN LATERAL (
        SELECT c.id, c.commit_index, c.created_at, c.commit_type, c.payload
        FROM agent_commits c
        WHERE c.agent_id = target AND c.commit_type IN (SELECT t FROM state_types)
          AND NOT (
              c.commit_type = 'CompactionPoint'
              AND COALESCE(c.payload->>'type', '') IN (
                  'CompactionPoint.Repaired',
                  'CompactionPoint.Pruned',
                  'CompactionPoint.Handoff'
              )
          )
          AND c.commit_index = (
              SELECT x.commit_index FROM agent_commits x
              WHERE x.agent_id = target AND x.commit_index <= through_index
                AND x.commit_type IN (SELECT t FROM state_types)
                AND NOT (
                    x.commit_type = 'CompactionPoint'
                    AND COALESCE(x.payload->>'type', '') IN (
                        'CompactionPoint.Repaired',
                        'CompactionPoint.Pruned',
                        'CompactionPoint.Handoff'
                    )
                )
              ORDER BY x.commit_index DESC LIMIT 1
          )
        ORDER BY (c.commit_type IN ('Completed.Success', 'Completed.Failure', 'Resume')) DESC,
                 c.part_index DESC
        LIMIT 1
    ) h ON TRUE
    LEFT JOIN LATERAL (
        SELECT c.commit_index, c.payload FROM agent_commits c
        WHERE c.agent_id = target AND c.commit_type = 'Snapshot.PendingTools'
          AND c.commit_index <= through_index
        ORDER BY c.commit_index DESC, c.part_index DESC LIMIT 1
    ) p ON TRUE;
$$;

CREATE FUNCTION agent_history_frontier(
    target INTEGER, through_index BIGINT DEFAULT 9223372036854775807
) RETURNS TEXT LANGUAGE sql STABLE PARALLEL SAFE SET search_path FROM CURRENT AS $$
    SELECT CASE
        WHEN COALESCE(jsonb_array_length(h.pending_payload->'items'), 0) > 0 THEN
            CASE WHEN EXISTS (
                SELECT 1 FROM jsonb_array_elements(h.pending_payload->'items') x
                WHERE COALESCE(x->>'type', '') NOT IN ('await_event', 'spawn_terminal_await')
            ) THEN 'tool_pending' ELSE 'await_pending' END
        WHEN h.state_type IS NULL THEN 'empty'
        WHEN h.state_type = 'Completed.Failure' THEN 'error'
        WHEN h.state_type IN ('Completed.Success', 'AssistantMessage.Final', 'CompactionPoint') THEN 'completed_success'
        WHEN h.state_type = 'Resume' THEN 'resuming'
        WHEN h.state_type IN ('IndexEvent.Steer', 'Work.Event') THEN 'user_message'
        WHEN h.state_type = 'Work.CompletedTool' THEN 'tool_completed'
        ELSE 'assistant_commentary'
    END
    FROM agent_history_position(target, through_index) h;
$$;

CREATE FUNCTION is_public_agent_commit(k TEXT, j JSONB)
RETURNS BOOLEAN LANGUAGE sql IMMUTABLE PARALLEL SAFE SET search_path TO pg_catalog AS $$
    SELECT CASE
        WHEN k = 'Continuation' THEN j->>'type' IN ('Continuation.Invalid', 'Continuation.Responses', 'Continuation.Acp')
        WHEN k = 'Log.Other' THEN NOT starts_with(COALESCE(j->>'type', ''), 'Log.Other.GeminiModelSteps')
        ELSE TRUE
    END;
$$;

CREATE FUNCTION require_agent_owner() RETURNS trigger LANGUAGE plpgsql SET search_path FROM CURRENT AS $$
DECLARE
    parent_tenant TEXT;
    parent_owner TEXT;
BEGIN
    IF TG_OP = 'UPDATE' AND (OLD.tenant_id, OLD.owner_user_id) IS DISTINCT FROM (NEW.tenant_id, NEW.owner_user_id) THEN
        RAISE check_violation USING MESSAGE = 'Agent ownership is immutable';
    END IF;
    IF NEW.parent_agent_id IS NOT NULL THEN
        SELECT tenant_id, owner_user_id INTO parent_tenant, parent_owner FROM agents WHERE agent_id = NEW.parent_agent_id;
        IF NOT FOUND THEN
            RAISE foreign_key_violation USING MESSAGE = 'Missing parent agent';
        END IF;
        IF (NEW.tenant_id IS NOT NULL AND NEW.tenant_id <> parent_tenant) OR
           (NEW.owner_user_id IS NOT NULL AND NEW.owner_user_id <> parent_owner) THEN
            RAISE check_violation USING MESSAGE = 'Subagent must inherit parent ownership';
        END IF;
        NEW.tenant_id := parent_tenant;
        NEW.owner_user_id := parent_owner;
    END IF;
    RETURN NEW;
END $$;

CREATE TRIGGER agents_require_owner BEFORE INSERT OR UPDATE OF parent_agent_id, tenant_id, owner_user_id
    ON agents FOR EACH ROW EXECUTE FUNCTION require_agent_owner();

CREATE VIEW session_catalog_view WITH (security_invoker = true, security_barrier = true) AS
SELECT a.agent_id AS root_agent_id, a.cwd_environment, a.cwd_path, a.provider_config,
       a.name, a.archived_at, lower(split_part(a.session_type, '.', 2)) AS session_lifecycle,
       (a.catalog_frontier = 'error') AS frontier_is_error,
       a.created_at, a.updated_at, a.session_type, a.owner_user_id, a.tenant_id
FROM agents a CROSS JOIN (SELECT 1) AS read_only
WHERE a.parent_agent_id IS NULL;

CREATE VIEW agent_timeline_preview_view
WITH (security_invoker = true, security_barrier = true) AS
SELECT agent_id, commit_index, part_index, commit_type, created_at,
       octet_length(payload::text) AS payload_bytes,
       left(regexp_replace(payload::text, 'data:image/[^;"''[:space:]]+;base64,[A-Za-z0-9+/=]+',
                           '[data:image redacted]', 'gi'), 1200) AS preview
FROM agent_commits CROSS JOIN (SELECT 1) AS read_only
WHERE is_public_agent_commit(commit_type, payload);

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

    EXECUTE format('REVOKE ALL ON FUNCTION %1$I.bump_catalog_owner_revision(text, text) FROM PUBLIC', v_schema);
    EXECUTE format('REVOKE ALL ON FUNCTION %1$I.init_catalog_owner_revision() FROM PUBLIC', v_schema);
    EXECUTE format('REVOKE ALL ON FUNCTION %1$I.record_agent_catalog_change() FROM PUBLIC', v_schema);
    EXECUTE format('REVOKE ALL ON FUNCTION %1$I.record_agent_catalog_delete() FROM PUBLIC', v_schema);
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

ALTER TABLE agents ENABLE ROW LEVEL SECURITY;
ALTER TABLE agents FORCE ROW LEVEL SECURITY;
CREATE POLICY agents_access ON agents
    USING (pg_catalog.has_table_privilege('agents'::regclass, 'INSERT'));

ALTER TABLE agent_commits ENABLE ROW LEVEL SECURITY;
ALTER TABLE agent_commits FORCE ROW LEVEL SECURITY;
CREATE POLICY agent_commits_access ON agent_commits
    USING (pg_catalog.has_table_privilege('agent_commits'::regclass, 'INSERT'));
CREATE POLICY agent_commits_private_payload ON agent_commits AS RESTRICTIVE FOR SELECT USING (
    pg_catalog.has_table_privilege('agent_commits'::regclass, 'INSERT')
    OR is_public_agent_commit(commit_type, payload)
);
CREATE POLICY agent_commits_tenant_read ON agent_commits FOR SELECT USING (
    EXISTS (
        SELECT FROM agents a
        WHERE a.agent_id = agent_commits.agent_id
          AND a.tenant_id = NULLIF(pg_catalog.current_setting('kodex.current_tenant_id', true), '')
    )
);
