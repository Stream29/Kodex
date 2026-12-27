-- PostgreSQL 17. Validate the complete policy set before touching v28 data,
-- again after installing v29, and on every startup. No changes to the catalog.
DO $isolation$
DECLARE
    ns oid := (SELECT oid FROM pg_namespace WHERE nspname = current_schema());
    scoped boolean := to_regclass('agent_frozen_outcomes') IS NOT NULL;
    tenant_filter text := $expr$(tenant_id = NULLIF(current_setting('kodex.current_tenant_id'::text, true), ''::text))$expr$;
    expected text;
    actual text;
    policy record;
    total integer := 0;
BEGIN
    IF ns IS NULL OR current_schema() LIKE 'pg\_%' OR current_schema() = 'information_schema'
       OR EXISTS (
            SELECT FROM pg_namespace n CROSS JOIN LATERAL aclexplode(n.nspacl) a
            LEFT JOIN pg_roles r ON r.oid = a.grantee
            WHERE n.oid = ns AND a.privilege_type = 'CREATE'
              AND (a.grantee = 0 OR (NOT r.rolsuper AND NOT pg_has_role(r.oid, n.nspowner, 'USAGE')))
       ) THEN
        RAISE EXCEPTION 'Expected a trusted application schema';
    END IF;
    IF (SELECT count(*) FROM pg_class c WHERE c.relnamespace = ns
        AND c.relname IN ('agents', 'agent_commits', 'schedules', 'acp_client_configs',
                          'schema_version', 'tenants', 'users', 'cloud_system_policy', 'cloud_admin_audit_logs')
        AND c.relkind = 'r' AND c.relpersistence = 'p'
        AND c.relrowsecurity = (c.relname IN ('agents', 'agent_commits', 'schedules', 'acp_client_configs'))
        AND (NOT c.relrowsecurity OR c.relforcerowsecurity)
        AND NOT EXISTS (SELECT FROM pg_inherits i WHERE i.inhrelid = c.oid OR i.inhparent = c.oid)
    ) <> 9 OR (SELECT count(*) FROM pg_class c WHERE c.relnamespace = ns
        AND c.relname IN ('session_catalog_view', 'agent_timeline_preview_view') AND c.relkind = 'v'
        AND c.reloptions @> ARRAY['security_invoker=true', 'security_barrier=true']) <> 2 THEN
        RAISE EXCEPTION 'Missing or invalid v28 tables, FORCE RLS or invoker/barrier views';
    END IF;

    FOR policy IN
        SELECT c.relname, p.*, pg_get_expr(p.polqual, c.oid) AS predicate
        FROM pg_class c JOIN pg_policy p ON p.polrelid = c.oid
        WHERE c.relnamespace = ns AND c.relname IN ('agents','agent_commits','schedules','acp_client_configs')
    LOOP
        total := total + 1;
        -- Keep literals, signs, casts and grouping intact. Only fold deparser layout.
        actual := replace(regexp_replace(policy.predicate, '[[:space:]]+', ' ', 'g'), '( ', '(');
        expected := CASE
            WHEN policy.polname = policy.relname || '_access' AND policy.polcmd = '*' AND policy.polpermissive
                THEN format('has_table_privilege((%L::regclass)::oid, ''INSERT''::text)', policy.relname)
            WHEN policy.relname = 'agent_commits' AND policy.polname = 'agent_commits_private_payload'
                 AND policy.polcmd = 'r' AND NOT policy.polpermissive
                THEN $expr$(has_table_privilege(('agent_commits'::regclass)::oid, 'INSERT'::text) OR is_public_agent_commit(commit_type, payload))$expr$
            WHEN policy.polname = policy.relname || '_tenant_read' AND policy.polcmd = 'r' AND policy.polpermissive
                THEN CASE policy.relname
                    WHEN 'agents' THEN CASE WHEN scoped
                        THEN '(' || tenant_filter ||
                            $expr$ AND (strpos(current_setting(('kodex.agent_owners_'::text || "left"(agent_sql_owner_token(owner_user_id), 2)), true), ((':'::text || agent_sql_owner_token(owner_user_id)) || ':'::text)) > 0))$expr$
                        ELSE tenant_filter END
                    WHEN 'agent_commits' THEN
                        $expr$(EXISTS (SELECT FROM agents a WHERE ((a.agent_id = agent_commits.agent_id) AND (a.tenant_id = NULLIF(current_setting('kodex.current_tenant_id'::text, true), ''::text)))))$expr$
                    WHEN 'schedules' THEN
                        $expr$(EXISTS (SELECT FROM agents a WHERE ((a.agent_id = schedules.root_agent_id) AND (a.tenant_id = NULLIF(current_setting('kodex.current_tenant_id'::text, true), ''::text)))))$expr$
                    WHEN 'acp_client_configs' THEN
                        '(' || tenant_filter || $expr$ AND ((owner_kind = 'tenant'::text) OR (user_id = NULLIF(current_setting('kodex.current_user_id'::text, true), ''::text))))$expr$
                END
        END;
        IF expected IS NULL OR actual IS DISTINCT FROM expected OR policy.polroles <> ARRAY[0::oid]
           OR policy.polwithcheck IS NOT NULL THEN
            RAISE EXCEPTION 'Unexpected policy %.%: %', policy.relname, policy.polname, actual;
        END IF;
    END LOOP;
    IF total <> 9 THEN RAISE EXCEPTION 'Incomplete Agent SQL policy set'; END IF;

    -- Lock the SQL-language body (prosrc, CRLF normalized) to agent-history-v18.sql.
    -- v0.15.0 installations kept the original position function: the v18-to-v19
    -- script never replaced it when fd0bae89b changed compaction handling.
    -- Also pin the attributes outside the body; in particular, never run history as owner.
    IF (SELECT count(*) FROM pg_proc p
        WHERE p.pronamespace = ns AND p.proname IN
            ('agent_history_position','agent_history_frontier','is_public_agent_commit')) <> 3
       OR (SELECT count(*) FROM pg_proc p
        JOIN (VALUES
            ('agent_history_position(integer,bigint)'::regprocedure, 's', 'target integer, through_index bigint',
                'TABLE(state_id bigint, state_index bigint, state_at timestamp with time zone, state_type text, state_payload jsonb, pending_index bigint, pending_payload jsonb)',
                ARRAY['ead3eaf0cc7fd7bdf53dca1ae7f6667f5da0d72021dc66480c9a68b04d3c26b0',
                      '41a89af549531f6576dc68387bad3f130fe282e2ba3ab1ce6342869804fad52b']),
            ('agent_history_frontier(integer,bigint)'::regprocedure, 's',
                'target integer, through_index bigint DEFAULT ''9223372036854775807''::bigint', 'text',
                ARRAY['681f51427054900dfb59ae687c01b066608e4cbc04065994d65fdd375c2b593c']),
            ('is_public_agent_commit(text,jsonb)'::regprocedure, 'i', 'k text, j jsonb', 'boolean',
                ARRAY['1501a866aedcb0471fbcd36a43340b8339f50d52dbe358e118dcb381475540e4'])
        ) spec(id, volatility, args, result, body_hashes) ON p.oid = spec.id
        WHERE p.pronamespace = ns AND p.prolang = (SELECT oid FROM pg_language WHERE lanname = 'sql')
          AND p.prokind = 'f' AND p.provolatile::text = spec.volatility AND p.proparallel = 's'
          AND NOT (p.prosecdef OR p.proleakproof OR p.proisstrict)
          AND pg_get_function_arguments(p.oid) = spec.args AND pg_get_function_result(p.oid) = spec.result
          AND p.prosqlbody IS NULL
          AND encode(sha256(convert_to(replace(p.prosrc, E'\r\n', E'\n'), 'UTF8')), 'hex') = ANY(spec.body_hashes)
          AND p.proconfig = ARRAY[CASE WHEN p.proname = 'is_public_agent_commit' THEN 'search_path=pg_catalog'
              ELSE format('search_path=%I, pg_catalog, pg_temp', current_schema()) END]
    ) <> 3 THEN
        RAISE EXCEPTION 'Unexpected definition or privileges of an Agent SQL history function';
    END IF;
END $isolation$;
