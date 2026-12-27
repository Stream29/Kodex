-- Offline only, as schema owner. See v26-to-v27.md. Also works under psql -1.
-- Single-transaction upgrade v26 -> v27 (verify-only when already at v27).
\set ON_ERROR_STOP on
SELECT pg_catalog.set_config('kodex_v27.outer_tx', 'yes', true) AS marker \gset
SELECT pg_catalog.current_setting('kodex_v27.outer_tx', true) IS DISTINCT FROM 'yes' AS standalone \gset
\if :standalone
    BEGIN;
\endif
\if :{?target_schema}
\else
    SELECT pg_catalog.current_schema() AS target_schema \gset
\endif
\if :{?lock_timeout}
\else
    \set lock_timeout '30s'
\endif
\if :{?statement_timeout}
\else
    \set statement_timeout '420s'
\endif
SET LOCAL search_path = pg_catalog, pg_temp;
SELECT set_config('transaction_isolation', 'read committed', true) AS tx_iso,
       set_config('lock_timeout', :'lock_timeout', true) AS tx_lock_timeout,
       set_config('statement_timeout', :'statement_timeout', true) AS tx_stmt_timeout,
       set_config('search_path', format('%I, pg_catalog, pg_temp', :'target_schema'), true) AS migration_path \gset
SELECT pg_catalog.current_schema() = :'target_schema'
       AND :'target_schema' NOT LIKE 'pg\_%'
       AND :'target_schema' <> 'information_schema' AS valid_schema \gset
\if :valid_schema
\else
    DO $$ BEGIN RAISE EXCEPTION 'Invalid target schema'; END $$;
\endif
SELECT pg_catalog.current_setting('transaction_isolation') = 'read committed' AS is_rc \gset
\if :is_rc
\else
    DO $$ BEGIN RAISE EXCEPTION 'Migration requires READ COMMITTED isolation'; END $$;
\endif

LOCK TABLE :"target_schema".schema_version IN ACCESS EXCLUSIVE MODE;
DO $$
BEGIN
    IF (SELECT count(*) FROM pg_catalog.pg_class
        WHERE relnamespace = (SELECT oid FROM pg_catalog.pg_namespace WHERE nspname = current_schema())
          AND relname IN ('schema_version', 'users', 'agents', 'agent_commits')
          AND relkind = 'r' AND relpersistence = 'p') <> 4 THEN
        RAISE EXCEPTION 'Expected ordinary Kodex tables schema_version, users, agents, agent_commits';
    END IF;
    IF (SELECT count(*) FROM schema_version) <> 1 OR NOT EXISTS (
        SELECT FROM schema_version WHERE singleton IS TRUE AND version IN (26, 27)
    ) THEN
        RAISE EXCEPTION 'Expected a single v26 or v27 schema_version row';
    END IF;
END $$;

SELECT version = 26 AS upgrade FROM schema_version \gset
\if :upgrade
    DO $$
    BEGIN
        IF EXISTS (
            SELECT FROM pg_catalog.pg_attribute
            WHERE attrelid = 'agents'::regclass AND attname = 'catalog_frontier' AND NOT attisdropped
        ) THEN
            RAISE EXCEPTION 'Inconsistent v26 schema: agents.catalog_frontier already exists';
        END IF;
        IF pg_catalog.to_regclass(pg_catalog.quote_ident(current_schema()) || '.catalog_owner_revision') IS NOT NULL THEN
            RAISE EXCEPTION 'Inconsistent v26 schema: catalog_owner_revision already exists';
        END IF;
        IF NOT EXISTS (
            SELECT FROM pg_catalog.pg_index x JOIN pg_catalog.pg_class i ON i.oid = x.indexrelid
            WHERE x.indrelid = 'agents'::regclass AND i.relname = 'idx_agents_tenant'
        ) OR NOT EXISTS (
            SELECT FROM pg_catalog.pg_index x JOIN pg_catalog.pg_class i ON i.oid = x.indexrelid
            WHERE x.indrelid = 'agents'::regclass AND i.relname = 'idx_agents_acp_client_config'
        ) THEN
            RAISE EXCEPTION 'Unexpected v26 agents index layout';
        END IF;
        IF (
            SELECT count(*) FROM pg_catalog.pg_index x
            JOIN pg_catalog.pg_class t ON t.oid = x.indrelid
            JOIN pg_catalog.pg_class i ON i.oid = x.indexrelid
            WHERE t.relnamespace = (SELECT oid FROM pg_catalog.pg_namespace WHERE nspname = current_schema())
              AND i.relnamespace = t.relnamespace
              AND x.indisvalid AND x.indisready AND x.indislive
              AND (t.relname, i.relname) IN (
                  ('cloud_environments', 'idx_cloud_environments_tenant_user'),
                  ('cloud_device_tokens', 'idx_cloud_device_tokens_user'),
                  ('cloud_providers', 'idx_cloud_providers_user'),
                  ('cloud_browser_sessions', 'idx_cloud_browser_sessions_user'),
                  ('cloud_browser_sessions', 'idx_cloud_browser_sessions_revoked')
              )
        ) <> 5 THEN
            RAISE EXCEPTION 'Missing required v25 metadata indexes (run v24-to-v25.sql first)';
        END IF;
        IF NOT EXISTS (
            SELECT FROM pg_catalog.pg_constraint k JOIN pg_catalog.pg_class c ON c.oid = k.conrelid
            WHERE c.relnamespace = (SELECT oid FROM pg_catalog.pg_namespace WHERE nspname = current_schema())
              AND c.relname = 'users' AND k.conname = 'users_tenant_role_check'
              AND k.contype = 'c' AND k.convalidated
              AND pg_catalog.pg_get_constraintdef(k.oid) = 'CHECK ((tenant_role = ANY (ARRAY[''owner''::text, ''admin''::text, ''member''::text])))'
        ) OR NOT EXISTS (
            SELECT FROM pg_catalog.pg_constraint k JOIN pg_catalog.pg_class c ON c.oid = k.conrelid
            WHERE c.relnamespace = (SELECT oid FROM pg_catalog.pg_namespace WHERE nspname = current_schema())
              AND c.relname = 'tenant_invitations' AND k.conname = 'tenant_invitations_role_check'
              AND k.contype = 'c' AND k.convalidated
              AND pg_catalog.pg_get_constraintdef(k.oid) = 'CHECK ((role = ANY (ARRAY[''owner''::text, ''admin''::text, ''member''::text])))'
        ) OR NOT EXISTS (
            SELECT FROM pg_catalog.pg_index x
            JOIN pg_catalog.pg_class t ON t.oid = x.indrelid
            JOIN pg_catalog.pg_class i ON i.oid = x.indexrelid
            WHERE t.relnamespace = (SELECT oid FROM pg_catalog.pg_namespace WHERE nspname = current_schema())
              AND i.relnamespace = t.relnamespace
              AND t.relname = 'users' AND i.relname = 'users_single_active_owner_idx'
              AND x.indisvalid AND x.indisready AND x.indislive AND x.indisunique
              AND pg_catalog.pg_get_expr(x.indpred, x.indrelid) = '((tenant_role = ''owner''::text) AND (deleting_at IS NULL))'
        ) THEN
            RAISE EXCEPTION 'Missing required v26 three-role CHECK constraints or users_single_active_owner_idx (run v25-to-v26.sql first)';
        END IF;
    END $$;

    LOCK TABLE :"target_schema".users IN SHARE ROW EXCLUSIVE MODE;
    LOCK TABLE :"target_schema".agents IN ACCESS EXCLUSIVE MODE;
    LOCK TABLE :"target_schema".agent_commits IN SHARE ROW EXCLUSIVE MODE;

    \ir ../../agent-core/storage/postgres/src/main/resources/agent-catalog-v27.sql
\endif

\if :{?app_role}
\else
    SELECT current_user AS app_role \gset
\endif
\if :{?read_only_role}
\else
    \set read_only_role ''
\endif
SELECT set_config('kodex_v27.app_role', :'app_role', true) AS app_role_cfg,
       set_config('kodex_v27.read_only_role', :'read_only_role', true) AS ro_role_cfg,
       set_config('kodex_v27.is_upgrade', CASE WHEN :'upgrade' IN ('t', 'true') THEN 'true' ELSE 'false' END, true) AS upg_cfg \gset

DO $$
DECLARE
    v_schema TEXT := pg_catalog.current_schema();
    v_ident TEXT := pg_catalog.quote_ident(v_schema);
    v_ns_oid OID := (SELECT oid FROM pg_catalog.pg_namespace WHERE nspname = v_schema);
    v_rev REGCLASS := (v_ident || '.catalog_owner_revision')::regclass;
    v_agents REGCLASS := (v_ident || '.agents')::regclass;
    v_users REGCLASS := (v_ident || '.users')::regclass;
    v_view REGCLASS := (v_ident || '.session_catalog_view')::regclass;
    v_app TEXT := nullif(current_setting('kodex_v27.app_role'), '');
    v_reader TEXT := nullif(current_setting('kodex_v27.read_only_role'), '');
    v_upgrade BOOLEAN := current_setting('kodex_v27.is_upgrade') = 'true';
    v_expected_sp TEXT := 'search_path=pg_catalog, ' || v_ident || ', pg_temp';
    v_all_privs TEXT := 'SELECT,INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER'
        || CASE WHEN current_setting('server_version_num')::int >= 170000 THEN ',MAINTAIN' ELSE '' END;
    v_write_privs TEXT := 'INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER'
        || CASE WHEN current_setting('server_version_num')::int >= 170000 THEN ',MAINTAIN' ELSE '' END;
    v_fn TEXT;
    v_ro_role NAME;
    v_priv TEXT;
    v_mismatch BIGINT;
    v_bad_users BIGINT;
    v_orphans BIGINT;
    v_expected_cols TEXT[] := ARRAY[
        'archived_at', 'catalog_frontier', 'created_at', 'cwd_environment', 'cwd_path',
        'name', 'provider_config', 'revert_clock', 'session_type', 'updated_at'
    ];
    v_funcs TEXT[] := ARRAY[
        'bump_catalog_owner_revision(text,text)',
        'init_catalog_owner_revision()',
        'record_agent_catalog_change()',
        'record_agent_catalog_delete()'
    ];
BEGIN
    -- Strict parity verification (both upgrade and v27 verify-only re-entry).
    SELECT count(*) INTO v_mismatch
    FROM agents a
    WHERE (a.parent_agent_id IS NULL AND a.catalog_frontier IS DISTINCT FROM agent_history_frontier(a.agent_id))
       OR (a.parent_agent_id IS NOT NULL AND a.catalog_frontier IS NOT NULL);
    IF v_mismatch <> 0 THEN
        RAISE EXCEPTION 'agents.catalog_frontier parity mismatch count=%', v_mismatch;
    END IF;

    SELECT count(*) INTO v_bad_users
    FROM users u
    WHERE (
        SELECT count(*) FROM catalog_owner_revision r
        WHERE r.tenant_id = u.tenant_id AND r.owner_user_id = u.user_id
    ) <> 32;
    IF v_bad_users <> 0 THEN
        RAISE EXCEPTION 'Users missing 32 catalog_owner_revision slots count=%', v_bad_users;
    END IF;

    SELECT count(*) INTO v_orphans
    FROM catalog_owner_revision r
    WHERE NOT EXISTS (
        SELECT 1 FROM users u WHERE u.tenant_id = r.tenant_id AND u.user_id = r.owner_user_id
    );
    IF v_orphans <> 0 THEN
        RAISE EXCEPTION 'Orphan catalog_owner_revision rows count=%', v_orphans;
    END IF;

    -- Indexes, view, triggers and SECURITY DEFINER function checks.
    IF EXISTS (
        SELECT FROM pg_catalog.pg_index x JOIN pg_catalog.pg_class i ON i.oid = x.indexrelid
        WHERE x.indrelid = v_agents AND i.relname = 'idx_agents_tenant'
    ) THEN
        RAISE EXCEPTION 'Retired index idx_agents_tenant still exists';
    END IF;
    IF NOT EXISTS (
        SELECT FROM pg_catalog.pg_index x JOIN pg_catalog.pg_class i ON i.oid = x.indexrelid
        WHERE x.indrelid = v_agents AND i.relname = 'idx_agents_tenant_owner_env'
          AND x.indisvalid AND x.indisready AND x.indislive
    ) OR NOT EXISTS (
        SELECT FROM pg_catalog.pg_index x JOIN pg_catalog.pg_class i ON i.oid = x.indexrelid
        WHERE x.indrelid = v_agents AND i.relname = 'idx_agents_roots_owner_env_cwd'
          AND x.indisvalid AND x.indisready AND x.indislive
    ) OR NOT EXISTS (
        SELECT FROM pg_catalog.pg_index x JOIN pg_catalog.pg_class i ON i.oid = x.indexrelid
        WHERE x.indrelid = v_agents AND i.relname = 'idx_agents_acp_client_config'
          AND x.indisvalid AND x.indisready AND x.indislive
          AND pg_catalog.pg_get_indexdef(x.indexrelid) LIKE '%((provider_config ->> ''clientConfigId''::text)), tenant_id, owner_user_id)%'
          AND pg_catalog.pg_get_expr(x.indpred, x.indrelid) = '((provider_config ->> ''type''::text) = ''acp''::text)'
    ) THEN
        RAISE EXCEPTION 'Expected v27 agents indexes are missing or invalid';
    END IF;

    IF NOT EXISTS (
        SELECT FROM pg_catalog.pg_class v
        WHERE v.oid = v_view
          AND pg_catalog.pg_get_viewdef(v.oid) LIKE '%catalog_frontier%'
          AND pg_catalog.pg_get_viewdef(v.oid) NOT LIKE '%agent_history_frontier%'
          AND v.reloptions @> ARRAY['security_invoker=true', 'security_barrier=true']
    ) THEN
        RAISE EXCEPTION 'session_catalog_view does not match v27 definition';
    END IF;

    IF NOT EXISTS (
        SELECT FROM pg_catalog.pg_trigger t
        WHERE t.tgrelid = v_users AND t.tgname = 'users_init_catalog_owner_revision'
          AND NOT t.tgisinternal AND t.tgenabled IN ('O', 'A')
    ) OR NOT EXISTS (
        SELECT FROM pg_catalog.pg_trigger t
        WHERE t.tgrelid = v_agents AND t.tgname = 'agents_catalog_revision_changed'
          AND NOT t.tgisinternal AND t.tgconstraint <> 0
          AND t.tgdeferrable AND t.tginitdeferred AND t.tgenabled IN ('O', 'A')
          AND (
              SELECT pg_catalog.array_agg(a.attname::text ORDER BY a.attname COLLATE "C")
              FROM pg_catalog.unnest(t.tgattr::int2[]) AS u(attnum)
              JOIN pg_catalog.pg_attribute a ON a.attrelid = t.tgrelid AND a.attnum = u.attnum AND NOT a.attisdropped
          ) = v_expected_cols
    ) OR NOT EXISTS (
        SELECT FROM pg_catalog.pg_trigger t
        WHERE t.tgrelid = v_agents AND t.tgname = 'agents_catalog_revision_deleted'
          AND NOT t.tgisinternal AND t.tgenabled IN ('O', 'A')
          AND t.tgoldtable = 'removed' AND (t.tgtype & 1) = 0 AND (t.tgtype & 2) = 0 AND (t.tgtype & 8) <> 0
    ) THEN
        RAISE EXCEPTION 'Expected v27 catalog triggers are missing or misconfigured';
    END IF;

    IF (
        SELECT count(*) FROM pg_catalog.pg_proc p
        WHERE p.pronamespace = v_ns_oid
          AND p.proname IN (
              'bump_catalog_owner_revision', 'init_catalog_owner_revision',
              'record_agent_catalog_change', 'record_agent_catalog_delete'
          )
          AND p.prosecdef
          AND p.proconfig @> ARRAY[v_expected_sp]
    ) <> 4 THEN
        RAISE EXCEPTION 'Expected v27 SECURITY DEFINER catalog functions with fixed search_path are missing or invalid';
    END IF;

    -- Configure grants only on upgrade; v27 re-entry is verify-only.
    IF v_reader IS NOT NULL AND pg_catalog.to_regrole(v_reader) IS NULL THEN
        RAISE EXCEPTION 'Unknown read-only role %', v_reader;
    END IF;
    IF v_app IS NOT NULL AND pg_catalog.to_regrole(v_app) IS NULL THEN
        RAISE EXCEPTION 'Unknown app role %', v_app;
    END IF;

    IF v_upgrade THEN
        IF v_app IS NOT NULL
            AND v_app <> current_user
            AND NOT pg_catalog.pg_has_role(v_app, (SELECT relowner FROM pg_catalog.pg_class WHERE oid = v_rev), 'USAGE') THEN
            EXECUTE format('REVOKE %s ON TABLE %s FROM %I', v_write_privs, v_rev, v_app);
            EXECUTE format('GRANT SELECT ON TABLE %s TO %I', v_rev, v_app);
            FOREACH v_fn IN ARRAY v_funcs LOOP
                EXECUTE format('REVOKE ALL ON FUNCTION %I.%s FROM %I', v_schema, v_fn, v_app);
            END LOOP;
        END IF;
        FOR v_ro_role IN
            SELECT rolname FROM pg_catalog.pg_roles WHERE rolname IN ('kodex_sql_ro', v_reader)
        LOOP
            EXECUTE format('REVOKE %s ON TABLE %s FROM %I', v_all_privs, v_rev, v_ro_role);
            FOREACH v_fn IN ARRAY v_funcs LOOP
                EXECUTE format('REVOKE ALL ON FUNCTION %I.%s FROM %I', v_schema, v_fn, v_ro_role);
            END LOOP;
        END LOOP;
    END IF;

    -- Verify app_role permissions.
    IF v_app IS NOT NULL THEN
        FOREACH v_priv IN ARRAY ARRAY['SELECT', 'INSERT', 'UPDATE', 'DELETE'] LOOP
            IF NOT pg_catalog.has_table_privilege(v_app, v_agents, v_priv) THEN
                RAISE EXCEPTION 'App role % lacks % on agents', v_app, v_priv;
            END IF;
        END LOOP;
        IF NOT pg_catalog.has_table_privilege(v_app, v_rev, 'SELECT') THEN
            RAISE EXCEPTION 'App role % lacks SELECT on catalog_owner_revision', v_app;
        END IF;
        IF v_app <> current_user
            AND NOT pg_catalog.pg_has_role(v_app, (SELECT relowner FROM pg_catalog.pg_class WHERE oid = v_rev), 'USAGE') THEN
            IF pg_catalog.has_table_privilege(v_app, v_rev, v_write_privs)
                OR pg_catalog.has_any_column_privilege(v_app, v_rev, 'INSERT,UPDATE,REFERENCES') THEN
                RAISE EXCEPTION 'Non-owner app role % has unexpected write privileges on catalog_owner_revision', v_app;
            END IF;
            FOREACH v_fn IN ARRAY v_funcs LOOP
                IF pg_catalog.has_function_privilege(v_app, format('%I.%s', v_schema, v_fn), 'EXECUTE') THEN
                    RAISE EXCEPTION 'Non-owner app role % has EXECUTE on %', v_app, v_fn;
                END IF;
            END LOOP;
        END IF;
    END IF;

    -- Verify PUBLIC, kodex_sql_ro, and custom reader have zero access to private table & new functions.
    FOR v_ro_role IN
        SELECT 'public'::name
        UNION
        SELECT rolname FROM pg_catalog.pg_roles WHERE rolname IN ('kodex_sql_ro', v_reader)
    LOOP
        IF pg_catalog.has_any_column_privilege(v_ro_role, v_rev, 'SELECT,INSERT,UPDATE,REFERENCES')
            OR pg_catalog.has_table_privilege(v_ro_role, v_rev, v_all_privs) THEN
            RAISE EXCEPTION 'Unexpected effective catalog_owner_revision grants to %', v_ro_role;
        END IF;
        FOREACH v_fn IN ARRAY v_funcs LOOP
            IF pg_catalog.has_function_privilege(v_ro_role, format('%I.%s', v_schema, v_fn), 'EXECUTE') THEN
                RAISE EXCEPTION 'Unexpected EXECUTE grant on % to %', v_fn, v_ro_role;
            END IF;
        END LOOP;
    END LOOP;

    IF v_upgrade THEN
        UPDATE schema_version SET version = 27 WHERE singleton IS TRUE AND version = 26;
        IF NOT FOUND THEN
            RAISE EXCEPTION 'Failed to advance schema_version from 26 to 27';
        END IF;
    END IF;

    IF (SELECT count(*) FROM schema_version) <> 1
        OR NOT EXISTS (SELECT FROM schema_version WHERE singleton IS TRUE AND version = 27) THEN
        RAISE EXCEPTION 'Expected a single v27 schema_version row after validation';
    END IF;
END $$;

\if :standalone
    COMMIT;
\endif
