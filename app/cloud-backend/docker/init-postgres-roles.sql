-- Initializes least-privilege roles for Kodex Cloud JVM Backend:
--   1. kodex_app    : read/write application role owning Kodex tables
--   2. kodex_sql_ro : strictly read-only role for `kodex agent sql`

DO $$
BEGIN
    IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'kodex_app') THEN
        CREATE ROLE kodex_app LOGIN PASSWORD 'kodex_app_change_me';
    END IF;
    IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'kodex_sql_ro') THEN
        CREATE ROLE kodex_sql_ro LOGIN PASSWORD 'kodex_ro_change_me';
    END IF;
END
$$;

GRANT ALL PRIVILEGES ON DATABASE kodex TO kodex_app;
GRANT ALL PRIVILEGES ON SCHEMA public TO kodex_app;
ALTER SCHEMA public OWNER TO kodex_app;

REVOKE CREATE ON SCHEMA public FROM PUBLIC;
REVOKE CREATE ON SCHEMA public FROM kodex_sql_ro;
GRANT USAGE ON SCHEMA public TO kodex_sql_ro;
ALTER ROLE kodex_sql_ro SET default_transaction_read_only = on;

-- Default privileges so tables and functions created by kodex_app (including schema_version,
-- projection_lane, projection_change, and SECURITY DEFINER projection initializers) never
-- auto-grant table, column, or EXECUTE access to PUBLIC or kodex_sql_ro; explicit grants are
-- applied per object.
ALTER DEFAULT PRIVILEGES FOR ROLE kodex_app
    REVOKE ALL ON TABLES FROM PUBLIC;
ALTER DEFAULT PRIVILEGES FOR ROLE kodex_app
    REVOKE ALL ON TABLES FROM kodex_sql_ro;
ALTER DEFAULT PRIVILEGES FOR ROLE kodex_app IN SCHEMA public
    REVOKE ALL ON TABLES FROM PUBLIC;
ALTER DEFAULT PRIVILEGES FOR ROLE kodex_app IN SCHEMA public
    REVOKE ALL ON TABLES FROM kodex_sql_ro;
ALTER DEFAULT PRIVILEGES FOR ROLE kodex_app
    REVOKE EXECUTE ON FUNCTIONS FROM PUBLIC;
ALTER DEFAULT PRIVILEGES FOR ROLE kodex_app
    REVOKE EXECUTE ON FUNCTIONS FROM kodex_sql_ro;
ALTER DEFAULT PRIVILEGES FOR ROLE kodex_app IN SCHEMA public
    REVOKE EXECUTE ON FUNCTIONS FROM PUBLIC;
ALTER DEFAULT PRIVILEGES FOR ROLE kodex_app IN SCHEMA public
    REVOKE EXECUTE ON FUNCTIONS FROM kodex_sql_ro;

-- On an empty volume, migrate creates the managed schema objects (including schema_version,
-- projection_lane, projection_change, agent_acp_session_cursors, and the two SECURITY DEFINER
-- projection lane initializers; legacy catalog_owner_revision and subagent_directory are retired
-- under R5 M4) and grants read-only access. On reinitialization restrict an existing schema to the
-- same surface. Single-role kodex_app remains owner; PUBLIC and kodex_sql_ro have zero table,
-- column, function, or default privileges on schema_version, projection_lane, projection_change,
-- agent_acp_session_cursors, and the two projection initializers. Split-role deployments must
-- grant non-owner app_role minimal DML only:
--   * schema_version            : SELECT only (no WITH GRANT OPTION, SET ROLE, or privileged path)
--   * projection_lane           : SELECT, UPDATE only (no INSERT/DELETE/DDL; lanes initialized by owner triggers)
--   * projection_change         : SELECT, INSERT, DELETE only (no UPDATE/DDL)
--   * agent_acp_session_cursors : SELECT, INSERT, UPDATE, DELETE only (no DDL/PUBLIC/RO access)
--   * init_tenant_projection_lane() / init_user_projection_lanes(): zero EXECUTE
REVOKE ALL ON ALL TABLES IN SCHEMA public FROM kodex_sql_ro;
REVOKE ALL ON ALL SEQUENCES IN SCHEMA public FROM kodex_sql_ro;
REVOKE ALL ON ALL FUNCTIONS IN SCHEMA public FROM kodex_sql_ro;
DO $$
DECLARE
    signature text;
    relation text;
BEGIN
    FOREACH relation IN ARRAY ARRAY[
        'schema_version', 'projection_lane', 'projection_change', 'agent_acp_session_cursors'
    ] LOOP
        IF to_regclass('public.' || relation) IS NOT NULL THEN
            EXECUTE format('REVOKE ALL PRIVILEGES ON TABLE public.%I FROM PUBLIC', relation);
            EXECUTE format('REVOKE ALL PRIVILEGES ON TABLE public.%I FROM kodex_sql_ro', relation);
        END IF;
    END LOOP;
    FOREACH signature IN ARRAY ARRAY[
        'public.init_tenant_projection_lane()',
        'public.init_user_projection_lanes()'
    ] LOOP
        IF to_regprocedure(signature) IS NOT NULL THEN
            EXECUTE format('REVOKE ALL PRIVILEGES ON FUNCTION %s FROM PUBLIC', signature);
            EXECUTE format('REVOKE ALL PRIVILEGES ON FUNCTION %s FROM kodex_sql_ro', signature);
        END IF;
    END LOOP;
    FOREACH signature IN ARRAY ARRAY[
        'public.agent_history_position(integer,bigint)',
        'public.agent_history_frontier(integer,bigint)',
        'public.is_public_agent_commit(text,jsonb)',
        'public.agent_sql_owner_ids()',
        'public.agent_sql_owner_token(text)'
    ] LOOP
        IF to_regprocedure(signature) IS NOT NULL THEN
            EXECUTE format('GRANT EXECUTE ON FUNCTION %s TO kodex_sql_ro', signature);
        END IF;
    END LOOP;
    FOREACH relation IN ARRAY ARRAY[
        'agents', 'agent_commits', 'session_catalog_view', 'agent_timeline_preview_view', 'acp_client_configs'
    ] LOOP
        IF to_regclass('public.' || relation) IS NOT NULL THEN
            EXECUTE format('GRANT SELECT ON TABLE public.%I TO kodex_sql_ro', relation);
        END IF;
    END LOOP;
END
$$;
