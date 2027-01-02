-- ============================================================================
-- Kodex v0.24.0 Rolling Migration — Phase C: Final Contract to F (contract.sql)
-- ============================================================================
-- Plan: V0240M38 R2b §6 (C final cutover from verified L1 to F = 0.24.0) &
--       §5 (drain primary via schema_version AX + drain RO via NOWAIT AX
--       including agents; abort cleanly on lock contention preserving L1).
--
-- Preconditions (separate explicit approval AFTER verified L1):
--   1. Phase O (`clean.sql`) completed: `kodex_v24_commit_patch` is empty (0
--      rows) and `kodex_v24_row_shape_check` is VALIDATED (`convalidated=true`).
--   2. Zero old-version Pods, zero old-version re-pulls, zero old-version
--      privileges/connections. (Active 0.24.0 open turns / K / cancelling
--      handoffs do NOT block Contract per §6.)
--   3. Already at terminal state F (`schema_version = (true, 0, 24, 0, false)`)
--      performs ZERO writes (idempotent verification only).
--
-- What Phase C does (single short transaction):
--   1. Locks `schema_version` IN ACCESS EXCLUSIVE MODE (drains primary pool).
--   2. If already at F (`0.24.0`, `maintenance = false`), verifies full terminal
--      shape (35 tables, 7 sequences, 2 invoker security-barrier views, 13
--      functions, 7 user triggers, 9 RLS policies, zero R8/temp/fence artifacts,
--      exact ACLs) with ZERO writes and returns.
--   3. From verified L1: acquires `ACCESS EXCLUSIVE MODE NOWAIT` across all
--      business tables (including `agents` to drain RO) + staging tables; any
--      lock contention rolls back the entire transaction and preserves L1.
--   4. Drops all `kodex_v24_fence_write` triggers/functions, drops temporary
--      `kodex_v24_row_shape_check`, dismantles both R8 schemas (`<schema>_v24_app`
--      & `<schema>_v24_ro`) and revokes R8 dedicated owner privileges, drops
--      `kodex_v24_commit_patch` & `kodex_v24_progress` (all plain DROP RESTRICT),
--      and restores physical target ACLs for `app_role` and RO roles.
--   5. Transforms legacy `schema_version`: adds 4 nullable columns (`major`,
--      `minor`, `patch`, `maintenance`), verifies exact 1 row (`singleton=true,
--      version=33` & all 4 NULL), CAS updates to `(0, 24, 0, false)`, tightens
--      NOT NULL + 3 named non-negative CHECKs, drops legacy `version` column,
--      and runs full terminal F verification before COMMIT.
--   6. Releases session advisory lock; operator MUST next execute independent
--      same-ticket Exact `kodex-cloud-backend migrate --verify-only --pg-pool-max-size 2`
--      and clean up the temporary NOLOGIN R8 view owner role externally.
--
-- Required invocation:
--   psql "$OWNER_DSN" -X -qAt -v ON_ERROR_STOP=1 \
--     -v expected_db='<db_name>' \
--     -v target_schema='<schema_name>' \
--     -v app_role='<app_role>' \
--     -v read_only_role='<ro_role_or_empty>' \
--     -v r8_ro_owner_role='<nologin_ro_view_owner_or_empty>' \
--     -v operation_id='<op_id>' \
--     -f scripts/maintenance/to-0-24-0/contract.sql
-- ============================================================================

\ir edge.sql
\ir _common.sql

\if :{?r8_ro_owner_role}
\else
    \set r8_ro_owner_role ''
\endif

SELECT pg_catalog.set_config('kodex_v24.r8_ro_owner', :'r8_ro_owner_role', false) AS _c_cfg \gset

BEGIN;
SET LOCAL search_path = pg_catalog, pg_temp;
SET LOCAL lock_timeout = :'lock_timeout';
SET LOCAL statement_timeout = :'statement_timeout';
SET LOCAL row_security = on;

DO $v24_contract_f$
DECLARE
    v_schema TEXT := pg_catalog.current_setting('kodex_v24.schema');
    v_q TEXT := pg_catalog.quote_ident(v_schema);
    v_app_schema TEXT := v_schema || '_v24_app';
    v_ro_schema TEXT := v_schema || '_v24_ro';
    v_app_q TEXT := pg_catalog.quote_ident(v_app_schema);
    v_ro_q TEXT := pg_catalog.quote_ident(v_ro_schema);
    v_ns OID := pg_catalog.current_setting('kodex_v24.ns_oid')::oid;
    v_app TEXT := pg_catalog.current_setting('kodex_v24.app_role');
    v_app_oid OID := pg_catalog.current_setting('kodex_v24.app_oid')::oid;
    v_ro TEXT := nullif(pg_catalog.current_setting('kodex_v24.ro_role', true), '');
    v_ro_oid OID := nullif(pg_catalog.current_setting('kodex_v24.ro_oid', true), '')::oid;
    v_cfg_r8_owner TEXT := nullif(pg_catalog.current_setting('kodex_v24.r8_ro_owner', true), '');
    v_r8_owner TEXT;
    v_r8_owner_oid OID;

    c_business_tables CONSTANT TEXT[] := ARRAY[
        'tenants', 'users', 'agents', 'agent_commits', 'agent_frozen_outcomes',
        'agent_compact_receipts', 'agent_acp_session_cursors', 'acp_client_configs',
        'schedules', 'pending_events', 'pg_wakeup_outbox', 'scheduled_jobs',
        'projection_lane', 'projection_change',
        'cloud_admin_audit_logs', 'cloud_backend_metadata', 'cloud_browser_sessions',
        'cloud_device_auth', 'cloud_device_tokens', 'cloud_environment_shells',
        'cloud_environments', 'cloud_mcp_servers', 'cloud_oauth_attempts',
        'cloud_passkey_challenges', 'cloud_providers', 'cloud_system_policy',
        'cloud_webauthn_credentials', 'email_challenges', 'email_send_limits',
        'tenant_invitations', 'tenant_shared_settings', 'user_notification_hooks',
        'user_shared_settings', 'user_web_push_subscriptions'
    ];

    c_all_35_tables CONSTANT TEXT[] := ARRAY[
        'schema_version', 'cloud_backend_metadata', 'cloud_system_policy', 'cloud_admin_audit_logs',
        'agents', 'agent_commits', 'agent_frozen_outcomes', 'agent_compact_receipts',
        'agent_acp_session_cursors', 'acp_client_configs', 'scheduled_jobs', 'schedules',
        'pending_events', 'pg_wakeup_outbox', 'tenants', 'users', 'tenant_invitations',
        'email_challenges', 'email_send_limits', 'tenant_shared_settings', 'user_shared_settings',
        'user_notification_hooks', 'cloud_mcp_servers', 'cloud_environments',
        'cloud_environment_shells', 'cloud_device_tokens', 'cloud_browser_sessions',
        'user_web_push_subscriptions', 'cloud_webauthn_credentials', 'cloud_providers',
        'cloud_oauth_attempts', 'cloud_device_auth', 'cloud_passkey_challenges',
        'projection_lane', 'projection_change'
    ];

    c_all_7_sequences CONSTANT TEXT[] := ARRAY[
        'scheduler_ticket_seq', 'terminal_ref_seq', 'cloud_admin_audit_logs_audit_id_seq',
        'agents_agent_id_seq', 'agent_commits_id_seq', 'schedules_schedule_id_seq',
        'pg_wakeup_outbox_id_seq'
    ];

    c_all_13_functions CONSTANT TEXT[] := ARRAY[
        'agent_history_position(integer,bigint)',
        'agent_history_frontier(integer,bigint)',
        'is_public_agent_commit(text,jsonb)',
        'agent_sql_owner_ids()',
        'agent_sql_owner_token(text)',
        'agent_frozen_outcome_valid(jsonb)',
        'agent_pending_items_valid(jsonb,boolean)',
        'init_tenant_projection_lane()',
        'init_user_projection_lanes()',
        'require_provider_label()',
        'reject_identity_change()',
        'require_agent_owner()',
        'require_schedule_root_agent()'
    ];

    c_public_ro_rels CONSTANT TEXT[] := ARRAY[
        'agents', 'agent_commits', 'acp_client_configs',
        'session_catalog_view', 'agent_timeline_preview_view'
    ];

    c_ro_fns CONSTANT TEXT[] := ARRAY[
        'agent_history_position(integer,bigint)',
        'agent_history_frontier(integer,bigint)',
        'is_public_agent_commit(text,jsonb)',
        'agent_sql_owner_ids()',
        'agent_sql_owner_token(text)'
    ];

    v_row_shape_validated TEXT := pg_temp.kodex_v24_row_shape_check_def();

    c_all_privs CONSTANT TEXT := 'SELECT,INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER,MAINTAIN';
    c_col_privs CONSTANT TEXT := 'SELECT,INSERT,UPDATE,REFERENCES';

    v_sv_oid OID;
    v_sv_cols TEXT[];
    v_already_f BOOLEAN := FALSE;
    v_cm_oid OID;
    v_ro_ns OID;
    v_lock_sql TEXT;
    v_tbl TEXT;
    v_fn_rec RECORD;
    v_rdr NAME;
    v_rem BIGINT;
    v_tot BIGINT;
    v_ok BIGINT;
    v_updated BIGINT;
    v_cnt BIGINT;
    v_bad TEXT;
    v_view_def TEXT;
BEGIN
    -- ------------------------------------------------------------------------
    -- 1. Lock schema_version IN ACCESS EXCLUSIVE MODE first (drains primary pool)
    -- ------------------------------------------------------------------------
    EXECUTE pg_catalog.format('LOCK TABLE %1$s.schema_version IN ACCESS EXCLUSIVE MODE', v_q);

    SELECT c.oid INTO STRICT v_sv_oid
    FROM pg_catalog.pg_class c
    WHERE c.relnamespace = v_ns AND c.relname = 'schema_version' AND c.relkind = 'r' AND c.relpersistence = 'p';
    SELECT c.oid INTO STRICT v_cm_oid
    FROM pg_catalog.pg_class c
    WHERE c.relnamespace = v_ns AND c.relname = 'agent_commits' AND c.relkind = 'r' AND c.relpersistence = 'p';

    SELECT pg_catalog.array_agg(a.attname::text || ':' || t.typname::text ORDER BY a.attnum)
    INTO v_sv_cols
    FROM pg_catalog.pg_attribute a
    JOIN pg_catalog.pg_type t ON t.oid = a.atttypid
    WHERE a.attrelid = v_sv_oid AND a.attnum > 0 AND NOT a.attisdropped;

    IF v_sv_cols = ARRAY['singleton:bool', 'major:int4', 'minor:int4', 'patch:int4', 'maintenance:bool']::text[] THEN
        v_already_f := TRUE;
    ELSIF v_sv_cols IS DISTINCT FROM ARRAY['singleton:bool', 'version:int4']::text[] THEN
        RAISE EXCEPTION 'Refusing contract: unrecognized %.schema_version layout (%).', v_schema, v_sv_cols;
    END IF;

    IF NOT v_already_f THEN
        -- --------------------------------------------------------------------
        -- 2. Verify strict L1 preconditions before taking NOWAIT AX locks
        -- --------------------------------------------------------------------
        PERFORM pg_temp.kodex_v24_assert_version33(v_schema, v_ns);

        IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_class c WHERE c.relnamespace = v_ns AND c.relname = 'kodex_v24_commit_patch' AND c.relkind = 'r')
           OR NOT EXISTS (SELECT 1 FROM pg_catalog.pg_class c WHERE c.relnamespace = v_ns AND c.relname = 'kodex_v24_progress' AND c.relkind = 'r')
           OR NOT EXISTS (SELECT 1 FROM pg_catalog.pg_namespace n WHERE n.nspname = v_app_schema)
           OR NOT EXISTS (SELECT 1 FROM pg_catalog.pg_namespace n WHERE n.nspname = v_ro_schema)
           OR EXISTS (SELECT 1 FROM pg_catalog.pg_class c WHERE c.relnamespace = v_ns AND c.relname IN ('kodex_v24_dirty', 'kodex_v24_blocker', 'kodex_v24_agent_coverage', 'catalog_owner_revision', 'subagent_directory'))
           OR EXISTS (SELECT 1 FROM pg_catalog.pg_proc p WHERE p.pronamespace = v_ns AND pg_catalog.starts_with(p.proname, 'kodex_expand_')) THEN
            RAISE EXCEPTION 'Contract refused: schema "%" is not in verified L1 state.', v_schema;
        END IF;

        IF NOT EXISTS (
            SELECT 1 FROM pg_catalog.pg_constraint k
            WHERE k.conrelid = v_cm_oid AND k.conname = 'kodex_v24_row_shape_check'
              AND k.contype = 'c' AND k.convalidated
              AND pg_catalog.pg_get_constraintdef(k.oid, false) = v_row_shape_validated
        ) THEN
            RAISE EXCEPTION 'Contract refused on "%": kodex_v24_row_shape_check is not VALIDATED; finish clean.sql to reach L1 first.', v_schema;
        END IF;

        -- --------------------------------------------------------------------
        -- 3. RMF NOWAIT AX drain across all business tables (including agents
        --    to drain RO) + staging tables; contention aborts cleanly keeping L1
        -- --------------------------------------------------------------------
        v_lock_sql := '';
        FOREACH v_tbl IN ARRAY c_business_tables LOOP
            IF v_lock_sql <> '' THEN v_lock_sql := v_lock_sql || ', '; END IF;
            v_lock_sql := v_lock_sql || pg_catalog.format('%1$s.%2$I', v_q, v_tbl);
        END LOOP;
        v_lock_sql := v_lock_sql || ', ' || pg_catalog.format('%1$s.kodex_v24_commit_patch, %1$s.kodex_v24_progress', v_q);
        EXECUTE 'LOCK TABLE ' || v_lock_sql || ' IN ACCESS EXCLUSIVE MODE NOWAIT';

        -- Re-verify zero remaining patches under NOWAIT AX lock.
        EXECUTE pg_catalog.format('SELECT count(*)::bigint FROM %1$s.kodex_v24_commit_patch', v_q) INTO STRICT v_rem;
        IF v_rem <> 0 THEN
            RAISE EXCEPTION 'Contract refused: % patch row(s) still remain in %.kodex_v24_commit_patch.', v_rem, v_schema;
        END IF;

        -- Discover actual R8 RO view owner role before dismantling <schema>_v24_ro.
        SELECT n.oid INTO STRICT v_ro_ns FROM pg_catalog.pg_namespace n WHERE n.nspname = v_ro_schema;
        SELECT r.oid, r.rolname INTO STRICT v_r8_owner_oid, v_r8_owner
        FROM pg_catalog.pg_class c
        JOIN pg_catalog.pg_roles r ON r.oid = c.relowner
        WHERE c.relnamespace = v_ro_ns AND c.relname = 'agent_commits' AND c.relkind = 'v';
        IF v_cfg_r8_owner IS NOT NULL AND v_cfg_r8_owner IS DISTINCT FROM v_r8_owner THEN
            RAISE EXCEPTION 'Configured r8_ro_owner_role "%" does not match actual %.agent_commits owner "%".',
                v_cfg_r8_owner, v_ro_schema, v_r8_owner;
        END IF;

        -- --------------------------------------------------------------------
        -- 4. Dismantle fences, row-shape CHECK, R8 schemas & owner privileges,
        --    staging tables (all plain DROP ... RESTRICT), and restore ACLs
        -- --------------------------------------------------------------------
        FOREACH v_tbl IN ARRAY c_business_tables LOOP
            EXECUTE pg_catalog.format('DROP TRIGGER IF EXISTS kodex_v24_fence_write ON %1$s.%2$I RESTRICT', v_q, v_tbl);
        END LOOP;
        FOR v_fn_rec IN
            SELECT p.proname FROM pg_catalog.pg_proc p
            WHERE p.pronamespace = v_ns AND pg_catalog.starts_with(p.proname, 'kodex_v24_fence_write')
            ORDER BY p.proname
        LOOP
            EXECUTE pg_catalog.format('DROP FUNCTION %1$s.%2$I() RESTRICT', v_q, v_fn_rec.proname);
        END LOOP;

        EXECUTE pg_catalog.format('ALTER TABLE %1$s.agent_commits DROP CONSTRAINT kodex_v24_row_shape_check RESTRICT', v_q);

        -- Dismantle <schema>_v24_app strictly via RESTRICT.
        EXECUTE pg_catalog.format('DROP FUNCTION %1$s.agent_history_frontier(integer, bigint) RESTRICT', v_app_q);
        EXECUTE pg_catalog.format('DROP FUNCTION %1$s.agent_history_position(integer, bigint) RESTRICT', v_app_q);
        EXECUTE pg_catalog.format('DROP VIEW %1$s.agent_timeline_preview_view RESTRICT', v_app_q);
        EXECUTE pg_catalog.format('DROP VIEW %1$s.agent_commits RESTRICT', v_app_q);
        EXECUTE pg_catalog.format('DROP FUNCTION %1$s.kodex_v24_patch_mismatch() RESTRICT', v_app_q);
        EXECUTE pg_catalog.format('DROP SCHEMA %1$s RESTRICT', v_app_q);

        -- Dismantle <schema>_v24_ro strictly via RESTRICT.
        EXECUTE pg_catalog.format('DROP FUNCTION %1$s.agent_history_frontier(integer, bigint) RESTRICT', v_ro_q);
        EXECUTE pg_catalog.format('DROP FUNCTION %1$s.agent_history_position(integer, bigint) RESTRICT', v_ro_q);
        EXECUTE pg_catalog.format('DROP VIEW %1$s.agent_timeline_preview_view RESTRICT', v_ro_q);
        EXECUTE pg_catalog.format('DROP VIEW %1$s.agent_commits RESTRICT', v_ro_q);
        EXECUTE pg_catalog.format('DROP FUNCTION %1$s.kodex_v24_patch_mismatch() RESTRICT', v_ro_q);
        EXECUTE pg_catalog.format('DROP SCHEMA %1$s RESTRICT', v_ro_q);

        -- Revoke all privileges held by temporary R8 RO view owner role.
        EXECUTE pg_catalog.format('REVOKE ALL PRIVILEGES ON TABLE %1$s.agents, %1$s.agent_commits, %1$s.kodex_v24_commit_patch FROM %2$I', v_q, v_r8_owner);
        EXECUTE pg_catalog.format('REVOKE ALL PRIVILEGES ON FUNCTION %1$s.agent_sql_owner_token(text), %1$s.is_public_agent_commit(text, jsonb) FROM %2$I', v_q, v_r8_owner);
        EXECUTE pg_catalog.format('REVOKE ALL PRIVILEGES ON SCHEMA %1$s FROM %2$I', v_q, v_r8_owner);

        -- Drop remaining staging tables strictly via RESTRICT.
        EXECUTE pg_catalog.format('ALTER TABLE %1$s.kodex_v24_commit_patch DROP CONSTRAINT kodex_v24_commit_patch_commit_id_fkey RESTRICT', v_q);
        EXECUTE pg_catalog.format('DROP INDEX %1$s.idx_kodex_v24_commit_patch_agent RESTRICT', v_q);
        EXECUTE pg_catalog.format('DROP TABLE %1$s.kodex_v24_commit_patch RESTRICT', v_q);
        EXECUTE pg_catalog.format('DROP TABLE %1$s.kodex_v24_progress RESTRICT', v_q);

        -- Restore physical target ACLs for app_role & RO roles.
        IF NOT pg_catalog.pg_has_role(v_app_oid, (SELECT relowner FROM pg_catalog.pg_class WHERE relnamespace = v_ns AND relname = 'agent_timeline_preview_view'), 'USAGE') THEN
            EXECUTE pg_catalog.format('GRANT SELECT ON TABLE %1$s.agent_timeline_preview_view TO %2$I', v_q, v_app);
        END IF;
        IF NOT pg_catalog.pg_has_role(v_app_oid, (SELECT proowner FROM pg_catalog.pg_proc WHERE pronamespace = v_ns AND proname = 'agent_history_position' AND pg_catalog.pg_get_function_identity_arguments(oid) = 'target integer, through_index bigint'), 'USAGE') THEN
            EXECUTE pg_catalog.format('GRANT EXECUTE ON FUNCTION %1$s.agent_history_position(integer, bigint) TO %2$I', v_q, v_app);
        END IF;
        IF NOT pg_catalog.pg_has_role(v_app_oid, (SELECT proowner FROM pg_catalog.pg_proc WHERE pronamespace = v_ns AND proname = 'agent_history_frontier' AND pg_catalog.pg_get_function_identity_arguments(oid) = 'target integer, through_index bigint'), 'USAGE') THEN
            EXECUTE pg_catalog.format('GRANT EXECUTE ON FUNCTION %1$s.agent_history_frontier(integer, bigint) TO %2$I', v_q, v_app);
        END IF;

        FOR v_rdr IN
            SELECT r.rolname FROM pg_catalog.pg_roles r
            WHERE r.rolname = 'kodex_sql_ro' OR (v_ro_oid IS NOT NULL AND r.oid = v_ro_oid)
        LOOP
            EXECUTE pg_catalog.format('GRANT SELECT ON TABLE %1$s.agent_commits, %1$s.agent_timeline_preview_view TO %2$I', v_q, v_rdr);
            EXECUTE pg_catalog.format('GRANT EXECUTE ON FUNCTION %1$s.agent_history_position(integer, bigint), %1$s.agent_history_frontier(integer, bigint) TO %2$I', v_q, v_rdr);
        END LOOP;

        -- --------------------------------------------------------------------
        -- 5. Final schema_version transformation & strict CAS: 33 -> (0,24,0,false)
        -- --------------------------------------------------------------------
        EXECUTE pg_catalog.format($ddl$
            ALTER TABLE %1$s.schema_version
                ADD COLUMN major INTEGER,
                ADD COLUMN minor INTEGER,
                ADD COLUMN patch INTEGER,
                ADD COLUMN maintenance BOOLEAN
        $ddl$, v_q);

        EXECUTE pg_catalog.format($sql$
            SELECT count(*)::bigint,
                   count(*) FILTER (
                       WHERE singleton IS TRUE AND version = 33
                         AND major IS NULL AND minor IS NULL AND patch IS NULL AND maintenance IS NULL
                   )::bigint
            FROM %1$s.schema_version
        $sql$, v_q) INTO STRICT v_tot, v_ok;
        IF v_tot <> 1 OR v_ok <> 1 THEN
            RAISE EXCEPTION 'schema_version pre-CAS invariant failed (total=%, matching=%).', v_tot, v_ok;
        END IF;

        EXECUTE pg_catalog.format($sql$
            UPDATE %1$s.schema_version
            SET major = 0, minor = 24, patch = 0, maintenance = FALSE
            WHERE singleton IS TRUE AND version = 33
              AND major IS NULL AND minor IS NULL AND patch IS NULL AND maintenance IS NULL
        $sql$, v_q);
        GET DIAGNOSTICS v_updated = ROW_COUNT;
        IF v_updated <> 1 THEN
            RAISE EXCEPTION 'schema_version CAS 33 -> (0,24,0,false) failed (updated=%).', v_updated;
        END IF;

        EXECUTE pg_catalog.format($ddl$
            ALTER TABLE %1$s.schema_version
                ALTER COLUMN major SET NOT NULL,
                ALTER COLUMN minor SET NOT NULL,
                ALTER COLUMN patch SET NOT NULL,
                ALTER COLUMN maintenance SET NOT NULL,
                ADD CONSTRAINT schema_version_major_nonnegative CHECK (major >= 0),
                ADD CONSTRAINT schema_version_minor_nonnegative CHECK (minor >= 0),
                ADD CONSTRAINT schema_version_patch_nonnegative CHECK (patch >= 0),
                DROP COLUMN version RESTRICT
        $ddl$, v_q);
    ELSE
        -- On F re-entry, check optional r8_ro_owner_role if provided for privilege cleanliness.
        IF v_cfg_r8_owner IS NOT NULL THEN
            SELECT r.oid, r.rolname INTO v_r8_owner_oid, v_r8_owner
            FROM pg_catalog.pg_roles r WHERE r.rolname = v_cfg_r8_owner;
        END IF;
    END IF;

    -- ------------------------------------------------------------------------
    -- 6. Post-CAS Terminal F Verification (both fresh L1->F and zero-write F)
    -- ------------------------------------------------------------------------
    SELECT pg_catalog.array_agg(a.attname::text || ':' || t.typname::text ORDER BY a.attnum)
    INTO v_sv_cols
    FROM pg_catalog.pg_attribute a
    JOIN pg_catalog.pg_type t ON t.oid = a.atttypid
    WHERE a.attrelid = v_sv_oid AND a.attnum > 0 AND NOT a.attisdropped;
    IF v_sv_cols IS DISTINCT FROM ARRAY['singleton:bool', 'major:int4', 'minor:int4', 'patch:int4', 'maintenance:bool']::text[] THEN
        RAISE EXCEPTION 'Terminal F verify failed: schema_version layout mismatch (%).', v_sv_cols;
    END IF;
    EXECUTE pg_catalog.format($sql$
        SELECT count(*)::bigint,
               count(*) FILTER (WHERE singleton IS TRUE AND major = 0 AND minor = 24 AND patch = 0 AND maintenance IS FALSE)::bigint
        FROM %1$s.schema_version
    $sql$, v_q) INTO STRICT v_tot, v_ok;
    IF v_tot <> 1 OR v_ok <> 1 THEN
        RAISE EXCEPTION 'Terminal F verify failed: schema_version must have exactly 1 row (true,0,24,0,false); total=%, matching=%.', v_tot, v_ok;
    END IF;
    IF (SELECT count(*) FROM pg_catalog.pg_constraint k WHERE k.conrelid = v_sv_oid AND k.contype = 'c' AND k.convalidated) <> 4
       OR (SELECT count(*) FROM pg_catalog.pg_constraint k WHERE k.conrelid = v_sv_oid AND k.contype = 'p') <> 1
       OR (SELECT count(*) FROM pg_catalog.pg_constraint k WHERE k.conrelid = v_sv_oid AND k.contype NOT IN ('c', 'p')) <> 0
       OR (SELECT count(*) FROM pg_catalog.pg_constraint k
           WHERE k.conrelid = v_sv_oid AND k.conname IN ('schema_version_major_nonnegative', 'schema_version_minor_nonnegative', 'schema_version_patch_nonnegative')
             AND k.contype = 'c' AND k.convalidated) <> 3 THEN
        RAISE EXCEPTION 'Terminal F verify failed: schema_version constraints do not match exact DBXYZ contract.';
    END IF;

    -- Verify zero R8 schemas, zero staging/retired objects, zero fences/expand triggers, zero invalid indexes.
    SELECT coalesce(
        (SELECT 'r8_schema:' || n.nspname FROM pg_catalog.pg_namespace n WHERE n.nspname IN (v_app_schema, v_ro_schema) LIMIT 1),
        (SELECT 'rel:' || c.relname FROM pg_catalog.pg_class c
         WHERE c.relnamespace = v_ns AND (
             pg_catalog.starts_with(c.relname, 'kodex_v24_')
             OR c.relname IN ('catalog_owner_revision', 'subagent_directory')
         ) LIMIT 1),
        (SELECT 'con:' || k.conname FROM pg_catalog.pg_constraint k
         WHERE k.conrelid = v_cm_oid AND k.conname = 'kodex_v24_row_shape_check' LIMIT 1),
        (SELECT 'fn:' || p.proname FROM pg_catalog.pg_proc p
         WHERE p.pronamespace = v_ns AND (
             pg_catalog.starts_with(p.proname, 'kodex_expand_')
             OR pg_catalog.starts_with(p.proname, 'kodex_v24_')
         ) LIMIT 1),
        (SELECT 'trg:' || c.relname || '.' || t.tgname FROM pg_catalog.pg_trigger t JOIN pg_catalog.pg_class c ON c.oid = t.tgrelid
         WHERE c.relnamespace = v_ns AND NOT t.tgisinternal AND (
             pg_catalog.starts_with(t.tgname, 'kodex_expand_')
             OR pg_catalog.starts_with(t.tgname, 'kodex_v24_')
         ) LIMIT 1),
        (SELECT 'invalid_idx:' || i.relname FROM pg_catalog.pg_index x JOIN pg_catalog.pg_class i ON i.oid = x.indexrelid
         WHERE i.relnamespace = v_ns AND NOT (x.indisvalid AND x.indisready AND x.indislive) LIMIT 1)
    ) INTO v_bad;
    IF v_bad IS NOT NULL THEN
        RAISE EXCEPTION 'Terminal F verify failed: residual artifact "%" remains.', v_bad;
    END IF;

    -- Verify exact 35 tables, 7 sequences, 2 invoker+barrier non-updatable views, 13 functions, 7 triggers, 9 RLS policies.
    SELECT count(*)::bigint INTO v_cnt
    FROM pg_catalog.pg_class c
    WHERE c.relnamespace = v_ns AND c.relkind = 'r' AND c.relpersistence = 'p' AND c.relname = ANY(c_all_35_tables);
    IF v_cnt <> 35 OR (SELECT count(*) FROM pg_catalog.pg_class c WHERE c.relnamespace = v_ns AND c.relkind = 'r') <> 35 THEN
        RAISE EXCEPTION 'Terminal F verify failed: expected exact 35 managed tables (matched=%).', v_cnt;
    END IF;

    SELECT count(*)::bigint INTO v_cnt
    FROM pg_catalog.pg_class c
    WHERE c.relnamespace = v_ns AND c.relkind = 'S' AND c.relname = ANY(c_all_7_sequences);
    IF v_cnt <> 7 OR (SELECT count(*) FROM pg_catalog.pg_class c WHERE c.relnamespace = v_ns AND c.relkind = 'S') <> 7 THEN
        RAISE EXCEPTION 'Terminal F verify failed: expected exact 7 managed sequences (matched=%).', v_cnt;
    END IF;

    SELECT count(*)::bigint INTO v_cnt
    FROM pg_catalog.pg_class c
    WHERE c.relnamespace = v_ns AND c.relkind = 'v' AND c.relpersistence = 'p'
      AND c.relname IN ('session_catalog_view', 'agent_timeline_preview_view')
      AND c.reloptions @> ARRAY['security_invoker=true', 'security_barrier=true']::text[]
      AND pg_catalog.pg_relation_is_updatable(c.oid, false) = 0;
    IF v_cnt <> 2 OR (SELECT count(*) FROM pg_catalog.pg_class c WHERE c.relnamespace = v_ns AND c.relkind = 'v') <> 2 THEN
        RAISE EXCEPTION 'Terminal F verify failed: expected exact 2 invoker security-barrier non-updatable views (matched=%).', v_cnt;
    END IF;

    EXECUTE pg_catalog.format('SET LOCAL search_path TO %1$s, pg_catalog, pg_temp', v_q);
    SELECT pg_catalog.pg_get_viewdef(c.oid, false) INTO STRICT v_view_def
    FROM pg_catalog.pg_class c WHERE c.relnamespace = v_ns AND c.relname = 'session_catalog_view';
    SET LOCAL search_path = pg_catalog, pg_temp;
    IF v_view_def NOT LIKE '%durable\_phase%' OR v_view_def LIKE '%catalog\_frontier%' THEN
        RAISE EXCEPTION 'Terminal F verify failed: session_catalog_view definition drift.';
    END IF;

    SELECT count(*)::bigint INTO v_cnt
    FROM pg_catalog.pg_proc p
    WHERE p.pronamespace = v_ns
      AND (p.proname || '(' || pg_catalog.replace(pg_catalog.oidvectortypes(p.proargtypes), ', ', ',') || ')')::text
          = ANY(c_all_13_functions);
    IF v_cnt <> 13 OR (SELECT count(*) FROM pg_catalog.pg_proc p WHERE p.pronamespace = v_ns) <> 13 THEN
        RAISE EXCEPTION 'Terminal F verify failed: expected exact 13 managed functions (matched=%).', v_cnt;
    END IF;

    IF (SELECT count(*) FROM pg_catalog.pg_trigger t JOIN pg_catalog.pg_class c ON c.oid = t.tgrelid
        WHERE c.relnamespace = v_ns AND NOT t.tgisinternal) <> 7 THEN
        RAISE EXCEPTION 'Terminal F verify failed: expected exact 7 managed user triggers.';
    END IF;

    IF (SELECT count(*) FROM pg_catalog.pg_class c
        WHERE c.relnamespace = v_ns AND c.relname IN ('agents', 'agent_commits', 'schedules', 'acp_client_configs')
          AND c.relrowsecurity AND c.relforcerowsecurity) <> 4
       OR (SELECT count(*) FROM pg_catalog.pg_policy p JOIN pg_catalog.pg_class c ON c.oid = p.polrelid
           WHERE c.relnamespace = v_ns) <> 9 THEN
        RAISE EXCEPTION 'Terminal F verify failed: expected 4 ENABLE+FORCE RLS tables and 9 RLS policies.';
    END IF;

    -- Physical ACL checks: zero PUBLIC on relations/sequences/functions; restored app_role & RO privileges; zero R8 owner leftovers.
    IF EXISTS (
        SELECT 1 FROM pg_catalog.pg_class c
        WHERE c.relnamespace = v_ns AND c.relkind IN ('r', 'v')
          AND CASE WHEN c.relkind IN ('r', 'v') THEN
              pg_catalog.has_table_privilege('public', c.oid, c_all_privs)
              OR pg_catalog.has_any_column_privilege('public', c.oid, c_col_privs)
          ELSE FALSE END
    ) OR EXISTS (
        SELECT 1 FROM pg_catalog.pg_class c
        WHERE c.relnamespace = v_ns AND c.relkind = 'S'
          AND CASE WHEN c.relkind = 'S' THEN pg_catalog.has_sequence_privilege('public', c.oid, 'USAGE,SELECT,UPDATE') ELSE FALSE END
    ) OR EXISTS (
        SELECT 1 FROM pg_catalog.pg_proc p
        WHERE p.pronamespace = v_ns AND pg_catalog.has_function_privilege('public', p.oid, 'EXECUTE')
    ) THEN
        RAISE EXCEPTION 'Terminal F ACL verify failed: PUBLIC retains privilege in schema "%".', v_schema;
    END IF;

    IF NOT pg_catalog.pg_has_role(v_app_oid, (SELECT relowner FROM pg_catalog.pg_class WHERE oid = v_sv_oid), 'USAGE') THEN
        IF NOT pg_catalog.has_table_privilege(v_app_oid, v_sv_oid, 'SELECT')
           OR pg_catalog.has_table_privilege(v_app_oid, v_sv_oid, 'INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER,MAINTAIN')
           OR NOT pg_catalog.has_table_privilege(v_app_oid, (SELECT c.oid FROM pg_catalog.pg_class c WHERE c.relnamespace = v_ns AND c.relname = 'agent_timeline_preview_view'), 'SELECT')
           OR NOT pg_catalog.has_function_privilege(v_app_oid, (SELECT p.oid FROM pg_catalog.pg_proc p WHERE p.pronamespace = v_ns AND p.proname = 'agent_history_position' AND pg_catalog.oidvectortypes(p.proargtypes) = 'integer, bigint'), 'EXECUTE')
           OR NOT pg_catalog.has_function_privilege(v_app_oid, (SELECT p.oid FROM pg_catalog.pg_proc p WHERE p.pronamespace = v_ns AND p.proname = 'agent_history_frontier' AND pg_catalog.oidvectortypes(p.proargtypes) = 'integer, bigint'), 'EXECUTE') THEN
            RAISE EXCEPTION 'Terminal F ACL verify failed: app_role "%" missing restored physical privileges.', v_app;
        END IF;
    END IF;

    FOR v_rdr IN
        SELECT r.rolname FROM pg_catalog.pg_roles r
        WHERE r.rolname = 'kodex_sql_ro' OR (v_ro_oid IS NOT NULL AND r.oid = v_ro_oid)
    LOOP
        IF (SELECT count(*) FROM pg_catalog.pg_class c
            WHERE c.relnamespace = v_ns AND c.relname = ANY(c_public_ro_rels)
              AND pg_catalog.has_table_privilege(v_rdr, c.oid, 'SELECT')
              AND NOT pg_catalog.has_table_privilege(v_rdr, c.oid, 'INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER,MAINTAIN')) <> 5
           OR EXISTS (
               SELECT 1 FROM pg_catalog.pg_class c
               WHERE c.relnamespace = v_ns AND c.relkind IN ('r', 'v') AND NOT (c.relname = ANY(c_public_ro_rels))
                 AND CASE WHEN c.relkind IN ('r', 'v') THEN
                     pg_catalog.has_table_privilege(v_rdr, c.oid, c_all_privs)
                     OR pg_catalog.has_any_column_privilege(v_rdr, c.oid, c_col_privs)
                 ELSE FALSE END
           )
           OR EXISTS (
               SELECT 1 FROM pg_catalog.pg_class c
               WHERE c.relnamespace = v_ns AND c.relkind = 'S'
                 AND CASE WHEN c.relkind = 'S' THEN pg_catalog.has_sequence_privilege(v_rdr, c.oid, 'USAGE,SELECT,UPDATE') ELSE FALSE END
           )
           OR (SELECT count(*) FROM pg_catalog.pg_proc p
               WHERE p.pronamespace = v_ns
                 AND (p.proname || '(' || pg_catalog.replace(pg_catalog.oidvectortypes(p.proargtypes), ', ', ',') || ')') = ANY(c_ro_fns)
                 AND pg_catalog.has_function_privilege(v_rdr, p.oid, 'EXECUTE')) <> 5
           OR EXISTS (
               SELECT 1 FROM pg_catalog.pg_proc p
               WHERE p.pronamespace = v_ns
                 AND NOT ((p.proname || '(' || pg_catalog.replace(pg_catalog.oidvectortypes(p.proargtypes), ', ', ',') || ')') = ANY(c_ro_fns))
                 AND pg_catalog.has_function_privilege(v_rdr, p.oid, 'EXECUTE')
           ) THEN
            RAISE EXCEPTION 'Terminal F ACL verify failed: read-only role "%" privileges out of target matrix.', v_rdr;
        END IF;
    END LOOP;

    IF v_r8_owner_oid IS NOT NULL THEN
        IF pg_catalog.has_schema_privilege(v_r8_owner_oid, v_ns, 'USAGE,CREATE')
           OR EXISTS (SELECT 1 FROM pg_catalog.pg_class c WHERE c.relnamespace = v_ns AND c.relkind IN ('r', 'v') AND pg_catalog.has_table_privilege(v_r8_owner_oid, c.oid, c_all_privs))
           OR EXISTS (SELECT 1 FROM pg_catalog.pg_proc p WHERE p.pronamespace = v_ns AND pg_catalog.has_function_privilege(v_r8_owner_oid, p.oid, 'EXECUTE')) THEN
            RAISE EXCEPTION 'Terminal F ACL verify failed: dismantled R8 owner "%" still retains schema privileges.', v_r8_owner;
        END IF;
    END IF;

    PERFORM pg_catalog.set_config(
        'kodex_v24.c_summary',
        pg_catalog.jsonb_build_object(
            'state', 'F',
            'schema_version', '0.24.0',
            'maintenance', FALSE,
            'zero_write_reentry', v_already_f,
            'tables', 35,
            'sequences', 7,
            'views', 2,
            'functions', 13,
            'triggers', 7,
            'rls_policies', 9,
            'next_required_step', 'migrate --verify-only --pg-pool-max-size 2'
        )::text,
        false
    );
END
$v24_contract_f$;

COMMIT;

SELECT pg_catalog.current_setting('kodex_v24.operation_id') AS operation_id,
       pg_catalog.current_database() AS database_name,
       pg_catalog.current_setting('kodex_v24.schema') AS target_schema,
       CASE WHEN pg_catalog.current_setting('kodex_v24.c_summary')::jsonb->>'zero_write_reentry' = 'true'
            THEN 'contract_already_at_target_f_zero_write_verified'
            ELSE 'contract_f_completed_run_exact_verify_only_next' END AS phase_outcome,
       pg_catalog.current_setting('kodex_v24.c_summary')::jsonb AS summary_json,
       pg_temp.kodex_v24_release_lock() AS session_lock_released;
