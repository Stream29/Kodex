-- Run after cloud-v29-isolation.sql, under the same target search_path.
DO $verify$
DECLARE
    ns oid := (SELECT oid FROM pg_namespace WHERE nspname = current_schema());
    frozen oid := 'agent_frozen_outcomes'::regclass;
    owner_set oid := 'agent_sql_owner_ids()'::regprocedure;
    owner_token oid := 'agent_sql_owner_token(text)'::regprocedure;
    writer text := coalesce(nullif(current_setting('kodex_v29.app_role', true), ''), current_user);
    reader text;
    writes text := 'INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER,MAINTAIN';
BEGIN
    IF NOT EXISTS (
        SELECT FROM pg_attribute a JOIN pg_class c ON c.oid = a.attrelid
        WHERE c.relnamespace = ns AND c.relname = 'pending_events' AND c.relkind = 'r'
          AND a.attname = 'terminal_environment_id' AND a.atttypid = 'text'::regtype
          AND NOT a.attisdropped AND NOT a.attnotnull AND NOT a.atthasdef
          AND NOT has_any_column_privilege('public', c.oid, 'SELECT,INSERT,UPDATE,REFERENCES')
    ) THEN RAISE EXCEPTION 'Invalid private pending_events.terminal_environment_id'; END IF;
    IF NOT EXISTS (
        SELECT FROM pg_class c WHERE c.oid = frozen AND c.relnamespace = ns
          AND c.relkind = 'r' AND c.relpersistence = 'p' AND NOT c.relrowsecurity
          AND NOT EXISTS (SELECT FROM pg_inherits i WHERE i.inhrelid = frozen OR i.inhparent = frozen)
          AND (SELECT array_agg(a.attname || ':' || a.atttypid::regtype ORDER BY a.attnum)
               FROM pg_attribute a WHERE a.attrelid = frozen AND a.attnum > 0 AND NOT a.attisdropped)
              = ARRAY['commit_id:bigint','item_index:integer','outcome:jsonb','terminal_environments:jsonb']
          AND NOT EXISTS (SELECT FROM pg_attribute a WHERE a.attrelid = frozen AND a.attnum > 0
                          AND NOT a.attisdropped AND (NOT a.attnotnull OR a.atthasdef OR a.attidentity <> ''))
    ) OR (SELECT count(*) FROM pg_constraint k
          JOIN (VALUES
              (frozen, 'agent_frozen_outcomes_pkey', 'PRIMARY KEY (commit_id, item_index)'),
              (frozen, 'agent_frozen_outcomes_commit_id_fkey', 'FOREIGN KEY (commit_id) REFERENCES agent_commits(id) ON DELETE CASCADE'),
              (frozen, 'agent_frozen_outcomes_item_index_check', 'CHECK ((item_index >= 0))'),
              (frozen, 'agent_frozen_outcomes_outcome_check', 'CHECK (agent_frozen_outcome_valid(outcome))'),
              (frozen, 'agent_frozen_outcomes_terminal_environments_check',
                  $check$CHECK ((jsonb_typeof(terminal_environments) = 'object'::text))$check$),
              ('agent_commits'::regclass, 'agent_commits_pending_public_check',
                  $check$CHECK (((commit_type <> 'Snapshot.PendingTools'::text) OR agent_pending_items_valid(payload, false)))$check$)
          ) spec(rel, name, definition) ON k.conrelid = spec.rel AND k.conname = spec.name
          WHERE k.convalidated AND NOT k.condeferrable AND pg_get_constraintdef(k.oid) = spec.definition
    ) <> 6 OR EXISTS (
        SELECT FROM pg_trigger t JOIN pg_constraint k ON k.oid = t.tgconstraint
        WHERE k.conrelid = frozen AND t.tgenabled NOT IN ('O','A')
    ) THEN
        RAISE EXCEPTION 'Invalid agent_frozen_outcomes layout, constraints or public pending shape check';
    END IF;
    IF (SELECT count(*) FROM pg_index x JOIN pg_class i ON x.indexrelid = i.oid
        WHERE i.relnamespace = ns AND i.relam = (SELECT oid FROM pg_am WHERE amname = 'btree')
          AND x.indisvalid AND x.indisready AND x.indislive AND x.indnatts = 2 AND x.indnkeyatts = 2
          AND ((x.indrelid = frozen AND i.relname = 'agent_frozen_outcomes_pkey' AND x.indisprimary
                AND x.indpred IS NULL AND pg_get_indexdef(i.oid,1,false) = 'commit_id'
                AND pg_get_indexdef(i.oid,2,false) = 'item_index')
            OR (x.indrelid = 'users'::regclass AND i.relname = 'users_active_tenant_user_idx' AND NOT x.indisunique
                AND pg_get_expr(x.indpred,x.indrelid) = '(deleting_at IS NULL)'
                AND pg_get_indexdef(i.oid,1,false) = 'tenant_id' AND pg_get_indexdef(i.oid,2,false) = 'user_id'))
    ) <> 2 THEN RAISE EXCEPTION 'Invalid frozen key or active tenant membership index'; END IF;

    -- Compare complete normalized prosrc from cloud-v29-agent-access.sql, not keywords.
    IF (SELECT count(*) FROM pg_proc p WHERE p.pronamespace = ns AND p.proname IN
        ('agent_sql_owner_ids','agent_sql_owner_token','agent_frozen_outcome_valid','agent_pending_items_valid')) <> 4
       OR (SELECT count(*) FROM pg_proc p
        JOIN (VALUES
            (owner_set, '', '2b77d6c40e149fea0cf8b19826fdbb44db7195978489cf47612f04121ddcf12d'),
            (owner_token, 'owner_id text', '2d690ef804767fb3d6f6aa40fb15b840354ea1c5f681e2bd41778a5363a2a7aa'),
            ('agent_frozen_outcome_valid(jsonb)'::regprocedure, 'result jsonb',
                'ca0694c81ce0b32881b6dc914ee9bc13daa8af0d78fac4cd1bf8e5ecf3e63251'),
            ('agent_pending_items_valid(jsonb,boolean)'::regprocedure, 'doc jsonb, legacy boolean',
                '3d0f24d6df65f60015848fcbf3787f188db3bea443e90c0c444493fc8327f4b4')
        ) spec(id,args,body_hash) ON spec.id = p.oid
        WHERE p.pronamespace = ns AND p.prolang = (SELECT oid FROM pg_language WHERE lanname = 'sql')
          AND p.prokind = 'f' AND p.proparallel = 'u' AND pg_get_function_arguments(p.oid) = spec.args
          AND NOT p.proleakproof AND p.proisstrict = (p.oid = owner_token) AND p.prosqlbody IS NULL
          AND p.proowner = (SELECT relowner FROM pg_class WHERE oid = 'users'::regclass)
          AND encode(sha256(convert_to(replace(p.prosrc, E'\r\n', E'\n'), 'UTF8')), 'hex') = spec.body_hash
          AND CASE WHEN p.oid = owner_set THEN
              p.provolatile = 's' AND p.prosecdef AND p.proretset AND p.prorettype = 'text'::regtype
              AND p.proconfig = ARRAY[format('search_path=pg_catalog, %I, pg_temp', current_schema())]
              WHEN p.oid = owner_token THEN
              p.provolatile = 's' AND NOT p.prosecdef AND NOT p.proretset AND p.prorettype = 'text'::regtype
              AND p.proconfig = ARRAY['search_path=pg_catalog']
              ELSE p.provolatile = 'i' AND NOT p.prosecdef AND NOT p.proretset AND p.prorettype = 'boolean'::regtype
              AND p.proconfig = ARRAY['search_path=pg_catalog'] END
    ) <> 4 THEN RAISE EXCEPTION 'Invalid v29 Agent SQL function definition or owner'; END IF;

    -- Only roles actually using the agents policy need EXECUTE. Neither PUBLIC
    -- nor a reader may run the private validators or read any frozen column.
    IF EXISTS (
        SELECT FROM pg_proc p CROSS JOIN LATERAL aclexplode(coalesce(p.proacl, acldefault('f', p.proowner))) a
        WHERE p.pronamespace = ns AND p.proname IN
            ('agent_sql_owner_ids','agent_sql_owner_token','agent_frozen_outcome_valid','agent_pending_items_valid')
          AND a.grantee <> p.proowner AND (a.grantee = 0 OR a.is_grantable OR
              NOT has_table_privilege(a.grantee, 'agents', CASE WHEN p.oid IN (owner_set,owner_token) THEN 'SELECT' ELSE 'INSERT' END))
    ) OR EXISTS (
        SELECT FROM pg_class c CROSS JOIN LATERAL aclexplode(c.relacl) a
        WHERE c.oid = frozen AND a.grantee <> c.relowner
          AND (a.grantee = 0 OR a.is_grantable OR a.privilege_type NOT IN ('SELECT','INSERT')
               OR NOT has_table_privilege(a.grantee, 'agent_commits', 'INSERT'))
    ) OR EXISTS (
        SELECT FROM pg_attribute a WHERE a.attrelid = frozen AND a.attacl IS NOT NULL
          AND cardinality(a.attacl) > 0
    ) OR NOT has_table_privilege(writer, frozen, 'SELECT') OR NOT has_table_privilege(writer, frozen, 'INSERT')
       OR NOT has_function_privilege(writer, owner_set, 'EXECUTE')
       OR NOT has_function_privilege(writer, owner_token, 'EXECUTE')
       OR NOT has_function_privilege(writer, 'agent_frozen_outcome_valid(jsonb)', 'EXECUTE')
       OR NOT has_function_privilege(writer, 'agent_pending_items_valid(jsonb,boolean)', 'EXECUTE') THEN
        RAISE EXCEPTION 'Invalid private outcome or Agent SQL function grants';
    END IF;
    FOR reader IN
        SELECT rolname FROM pg_roles WHERE rolname = 'kodex_sql_ro'
        UNION SELECT nullif(current_setting('kodex_v29.ro_role', true), '')
    LOOP
        CONTINUE WHEN reader IS NULL;
        IF NOT EXISTS (SELECT FROM pg_roles r WHERE r.rolname = reader
              AND NOT (r.rolsuper OR r.rolbypassrls OR r.rolcreaterole OR r.rolcreatedb OR r.rolreplication)
              AND NOT EXISTS (SELECT FROM pg_auth_members WHERE member = r.oid))
           OR NOT has_schema_privilege(reader, ns, 'USAGE') OR has_schema_privilege(reader, ns, 'CREATE')
           OR NOT has_function_privilege(reader, owner_set, 'EXECUTE')
           OR NOT has_function_privilege(reader, owner_token, 'EXECUTE')
           OR NOT has_function_privilege(reader, 'agent_history_position(integer,bigint)', 'EXECUTE')
           OR NOT has_function_privilege(reader, 'agent_history_frontier(integer,bigint)', 'EXECUTE')
           OR NOT has_function_privilege(reader, 'is_public_agent_commit(text,jsonb)', 'EXECUTE')
           OR has_function_privilege(reader, 'agent_frozen_outcome_valid(jsonb)', 'EXECUTE')
           OR has_function_privilege(reader, 'agent_pending_items_valid(jsonb,boolean)', 'EXECUTE')
           OR EXISTS (SELECT FROM pg_class c WHERE c.relnamespace = ns AND c.relkind IN ('r','p','v','m','f')
                      AND (has_table_privilege(reader, c.oid, writes)
                           OR has_any_column_privilege(reader, c.oid, 'INSERT,UPDATE,REFERENCES')
                           OR CASE WHEN c.relname IN ('agents','agent_commits','acp_client_configs',
                                                      'session_catalog_view','agent_timeline_preview_view')
                                   THEN NOT has_table_privilege(reader, c.oid, 'SELECT')
                                   ELSE has_any_column_privilege(reader, c.oid, 'SELECT') END)) THEN
            RAISE EXCEPTION 'Invalid Agent SQL reader privileges for %', reader;
        END IF;
    END LOOP;
END $verify$;
