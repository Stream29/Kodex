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

-- Default privileges so tables created by kodex_app in public can be explicitly granted as needed.
ALTER DEFAULT PRIVILEGES FOR ROLE kodex_app IN SCHEMA public
    REVOKE ALL ON TABLES FROM kodex_sql_ro;

-- On an empty volume, migrate creates the v33 objects and grants read-only access.
-- On reinitialization restrict an existing schema to the same read-only surface.
ALTER DEFAULT PRIVILEGES FOR ROLE kodex_app REVOKE EXECUTE ON FUNCTIONS FROM PUBLIC;
REVOKE ALL ON ALL TABLES IN SCHEMA public FROM kodex_sql_ro;
REVOKE ALL ON ALL SEQUENCES IN SCHEMA public FROM kodex_sql_ro;
DO $$
DECLARE
    signature text;
    relation text;
BEGIN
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
