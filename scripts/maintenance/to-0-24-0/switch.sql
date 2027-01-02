-- ============================================================================
-- Kodex v0.24.0 Rolling Migration — Phase S1: Irreversible Cutover (switch.sql)
-- ============================================================================
-- Plan: V0240M38 R2b §4 (S1 irreversible single-tx set-based flip to L0) &
--       §5 (R8 two trusted logical read-only schemas + immutable row-shape
--       CHECK NOT VALID + version-fence triggers).
--
-- Preconditions (separate explicit approval + WRITES_MAY_START persisted):
--   1. Phase E (`expand.sql`) & Phase S0 (`upgrade.sql`) completed cleanly.
--   2. Continuous full isolation holds (zero other client backends on
--      expected_db, zero prepared transactions, zero open turns, zero active
--      outbox/job claims, zero cancelling debt, zero dirty/blockers).
--   3. Dedicated pre-provisioned NOLOGIN non-privileged R8 RO view owner role
--      (`r8_ro_owner_role`, default `kodex_v24_ro_owner`) exists on the cluster.
--   4. Independent maintenance login (`session_user = current_user`, distinct
--      from `app_role`, `read_only_role`, `kodex_sql_ro`, `r8_ro_owner_role`).
--
-- Result on COMMIT:
--   Database enters state L0 (`schema_version` remains legacy33 = 33; small
--   tables, constraints, 8 new indexes, target functions/views/triggers,
--   `kodex_v24_commit_patch` CASCADE FK NOT VALID, `kodex_v24_row_shape_check`
--   NOT VALID, both R8 logical read-only schemas `<schema>_v24_app` &
--   `<schema>_v24_ro`, and version-fence triggers are live).
--   IRREVERSIBLE after COMMIT; target L0 re-entry performs ZERO writes.
--
-- Required invocation:
--   psql "$OWNER_DSN" -X -qAt -v ON_ERROR_STOP=1 \
--     -v expected_db='<db_name>' \
--     -v target_schema='<schema_name>' \
--     -v app_role='<app_role>' \
--     -v read_only_role='<ro_role_or_empty>' \
--     -v r8_ro_owner_role='<nologin_ro_view_owner>' \
--     -v operation_id='<op_id>' \
--     -f scripts/maintenance/to-0-24-0/switch.sql
-- ============================================================================

\ir edge.sql
\ir _common.sql
\ir _capture.sql
\ir _eval.sql

\if :{?r8_ro_owner_role}
\else
    \set r8_ro_owner_role 'kodex_v24_ro_owner'
\endif
\if :{?fence_old_versions}
\else
    \set fence_old_versions '0.23.9,0.23.10,0.23.11'
\endif
\if :{?fence_allowed_versions}
\else
    \set fence_allowed_versions '0.24.0'
\endif

SELECT pg_catalog.set_config('kodex_v24.r8_ro_owner', :'r8_ro_owner_role', false) AS _s1_c1,
       pg_catalog.set_config('kodex_v24.fence_old_versions', :'fence_old_versions', false) AS _s1_c2,
       pg_catalog.set_config('kodex_v24.fence_allowed_versions', :'fence_allowed_versions', false) AS _s1_c3 \gset

BEGIN;
SET LOCAL search_path = pg_catalog, pg_temp;
SET LOCAL lock_timeout = :'lock_timeout';
SET LOCAL statement_timeout = :'statement_timeout';
SET LOCAL row_security = on;

DO $v24_switch_s1$
DECLARE
    v_db TEXT := pg_catalog.current_setting('kodex_v24.expected_db');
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
    v_r8_owner TEXT := nullif(pg_catalog.current_setting('kodex_v24.r8_ro_owner', true), '');
    v_r8_owner_oid OID;
    v_old_vers TEXT[];
    v_new_vers TEXT[];
    v_old_vers_norm TEXT[];
    v_new_vers_norm TEXT[];
    v_maint_user TEXT := session_user;
    v_max_root_bytes BIGINT := pg_catalog.current_setting('kodex_v24.max_root_patch_bytes')::bigint;

    c_business_tables CONSTANT TEXT[] := ARRAY[
        'tenants', 'users', 'agents', 'agent_commits', 'agent_frozen_outcomes',
        'agent_compact_receipts', 'agent_acp_session_cursors', 'schedules',
        'pending_events', 'pg_wakeup_outbox', 'scheduled_jobs',
        'projection_lane', 'projection_change',
        'acp_client_configs', 'cloud_admin_audit_logs', 'cloud_backend_metadata',
        'cloud_browser_sessions', 'cloud_device_auth', 'cloud_device_tokens',
        'cloud_environment_shells', 'cloud_environments', 'cloud_mcp_servers',
        'cloud_oauth_attempts', 'cloud_passkey_challenges', 'cloud_providers',
        'cloud_system_policy', 'cloud_webauthn_credentials', 'email_challenges',
        'email_send_limits', 'tenant_invitations', 'tenant_shared_settings',
        'user_notification_hooks', 'user_shared_settings', 'user_web_push_subscriptions'
    ];

    c_new_agent_indexes CONSTANT TEXT[] := ARRAY[
        'idx_agents_turn_non_parked', 'idx_agents_cancelling_handoff',
        'idx_agents_roots_owner_updated', 'idx_agents_roots_owner_unarchived_updated',
        'idx_agents_roots_owner_env_cwd_updated', 'idx_agents_roots_owner_env_cwd_unarchived_updated',
        'idx_agents_subagent_await', 'idx_agents_subagent_history'
    ];

    c_req_agent_owner_sha CONSTANT TEXT := '26f1077a25d76d8dbe79a9402f253a03fa2facf8193d3a59c43add6fc1c72cf0';
    c_pos_target_sha CONSTANT TEXT := 'ceb0a66b3930f34e714f4823b283502e743c158c09c74f2d8cf3e86f8af28bd4';
    v_row_shape_validated TEXT := pg_temp.kodex_v24_row_shape_check_def();

    v_has_turn_open BOOLEAN;
    v_has_r8_app BOOLEAN;
    v_has_r8_ro BOOLEAN;
    v_is_l0_reentry BOOLEAN := FALSE;
    v_has_subagent BOOLEAN := FALSE;
    v_src RECORD;
    v_readiness JSONB;
    v_core_owner NAME;
    v_lock_sql TEXT;
    v_tbl TEXT;
    v_rdr NAME;
    v_rec RECORD;
    v_cnt BIGINT;
    v_cnt2 BIGINT;
    v_cnt3 BIGINT;
    v_bad BIGINT;
    v_bad2 BIGINT;
    v_bad_txt TEXT;
    v_max_patch_id BIGINT;
    v_patch_rows BIGINT;
    v_ag_oid OID;
    v_cm_oid OID;
    v_sc_oid OID;
    v_app_ns OID;
    v_ro_ns OID;
    v_distinct_owners INTEGER;
    v_fn_name TEXT;
    v_fence_body TEXT;
    v_ver TEXT;
    v_owner_rec RECORD;
    v_act_sha TEXT;
    v_r8_role RECORD;
    v_all_privs CONSTANT TEXT := 'SELECT,INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER,MAINTAIN';
    v_col_privs CONSTANT TEXT := 'SELECT,INSERT,UPDATE,REFERENCES';
BEGIN
    -- ------------------------------------------------------------------------
    -- 0. Validate independent maintenance session, version lists & R8 owner role
    -- ------------------------------------------------------------------------
    IF current_user IS DISTINCT FROM v_maint_user THEN
        RAISE EXCEPTION 'S1 switch requires current_user = session_user (current=%, session=%).',
            current_user, v_maint_user;
    END IF;
    IF v_maint_user = v_app OR v_maint_user = 'kodex_sql_ro'
       OR (v_ro IS NOT NULL AND v_maint_user = v_ro) THEN
        RAISE EXCEPTION 'S1 switch requires an independent maintenance login distinct from app/ro roles (session_user=%).', v_maint_user;
    END IF;

    IF v_r8_owner IS NULL OR pg_catalog.btrim(v_r8_owner) = '' THEN
        RAISE EXCEPTION 'Missing required -v r8_ro_owner_role=... (pre-provisioned NOLOGIN non-privileged R8 RO view owner).';
    END IF;
    SELECT r.oid, r.rolsuper, r.rolinherit, r.rolcreaterole, r.rolcreatedb,
           r.rolcanlogin, r.rolreplication, r.rolbypassrls
    INTO v_r8_role
    FROM pg_catalog.pg_roles r
    WHERE r.rolname = v_r8_owner;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Pre-provisioned R8 RO view owner role "%" does not exist.', v_r8_owner;
    END IF;
    v_r8_owner_oid := v_r8_role.oid;
    IF v_r8_role.rolcanlogin OR v_r8_role.rolsuper OR v_r8_role.rolcreaterole
       OR v_r8_role.rolcreatedb OR v_r8_role.rolreplication OR v_r8_role.rolbypassrls THEN
        RAISE EXCEPTION 'R8 RO view owner role "%" must be NOLOGIN and hold zero privileged attributes.', v_r8_owner;
    END IF;
    IF v_r8_owner = v_maint_user OR v_r8_owner = v_app OR v_r8_owner = 'kodex_sql_ro'
       OR (v_ro IS NOT NULL AND v_r8_owner = v_ro) THEN
        RAISE EXCEPTION 'R8 RO view owner role "%" must be distinct from maintenance, app, and read-only roles.', v_r8_owner;
    END IF;
    IF EXISTS (SELECT 1 FROM pg_catalog.pg_auth_members m WHERE m.member = v_r8_owner_oid) THEN
        RAISE EXCEPTION 'R8 RO view owner role "%" must not be a member of any role.', v_r8_owner;
    END IF;
    IF EXISTS (
        SELECT 1 FROM pg_catalog.pg_auth_members m
        WHERE m.roleid = v_r8_owner_oid
          AND m.member <> pg_catalog.current_setting('kodex_v24.owner_oid')::oid
    ) THEN
        RAISE EXCEPTION 'R8 RO view owner role "%" must not have non-maintenance members.', v_r8_owner;
    END IF;
    IF NOT (SELECT r.rolsuper FROM pg_catalog.pg_roles r WHERE r.oid = pg_catalog.current_setting('kodex_v24.owner_oid')::oid)
       AND NOT pg_catalog.pg_has_role(pg_catalog.current_setting('kodex_v24.owner_oid')::oid, v_r8_owner_oid, 'SET') THEN
        RAISE EXCEPTION 'Maintenance role "%" lacks SUPERUSER or SET membership needed to assign view ownership to "%".',
            v_maint_user, v_r8_owner;
    END IF;

    v_old_vers := pg_catalog.string_to_array(pg_catalog.current_setting('kodex_v24.fence_old_versions'), ',');
    v_new_vers := pg_catalog.string_to_array(pg_catalog.current_setting('kodex_v24.fence_allowed_versions'), ',');
    IF coalesce(pg_catalog.array_length(v_old_vers, 1), 0) = 0
       OR coalesce(pg_catalog.array_length(v_new_vers, 1), 0) = 0 THEN
        RAISE EXCEPTION 'fence_old_versions and fence_allowed_versions must be non-empty CSV semver lists.';
    END IF;
    FOREACH v_ver IN ARRAY v_old_vers || v_new_vers LOOP
        IF v_ver !~ '^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$' THEN
            RAISE EXCEPTION 'Invalid semver token "%" in fence version list.', v_ver;
        END IF;
    END LOOP;
    SELECT pg_catalog.array_agg(
        d.v
        ORDER BY (pg_catalog.string_to_array(d.v, '.'))[1]::integer,
                 (pg_catalog.string_to_array(d.v, '.'))[2]::integer,
                 (pg_catalog.string_to_array(d.v, '.'))[3]::integer
    )
    INTO v_old_vers_norm
    FROM (SELECT DISTINCT u.v FROM pg_catalog.unnest(v_old_vers) AS u(v)) AS d;
    SELECT pg_catalog.array_agg(
        d.v
        ORDER BY (pg_catalog.string_to_array(d.v, '.'))[1]::integer,
                 (pg_catalog.string_to_array(d.v, '.'))[2]::integer,
                 (pg_catalog.string_to_array(d.v, '.'))[3]::integer
    )
    INTO v_new_vers_norm
    FROM (SELECT DISTINCT u.v FROM pg_catalog.unnest(v_new_vers) AS u(v)) AS d;
    IF pg_catalog.array_length(v_old_vers_norm, 1) IS DISTINCT FROM pg_catalog.array_length(v_old_vers, 1)
       OR pg_catalog.array_length(v_new_vers_norm, 1) IS DISTINCT FROM pg_catalog.array_length(v_new_vers, 1) THEN
        RAISE EXCEPTION 'fence_old_versions and fence_allowed_versions must not contain duplicate entries.';
    END IF;
    -- P1-04/P1-07: exact closed edge version sets synced 1:1 with Kotlin TransitionLSchemaContracts.
    IF v_old_vers_norm IS DISTINCT FROM ARRAY['0.23.9', '0.23.10', '0.23.11']::text[] THEN
        RAISE EXCEPTION 'fence_old_versions must equal exact closed edge set {0.23.9,0.23.10,0.23.11} (got %).', v_old_vers_norm;
    END IF;
    IF v_new_vers_norm IS DISTINCT FROM ARRAY['0.24.0']::text[] THEN
        RAISE EXCEPTION 'fence_allowed_versions must equal exact closed edge set {0.24.0} (got %).', v_new_vers_norm;
    END IF;
    v_old_vers := v_old_vers_norm;
    v_new_vers := v_new_vers_norm;

    -- ------------------------------------------------------------------------
    -- 1. Canonical Lock #1: schema_version AX -> detect S0 vs idempotent L0 re-entry
    -- ------------------------------------------------------------------------
    EXECUTE pg_catalog.format('LOCK TABLE %1$s.schema_version IN ACCESS EXCLUSIVE MODE', v_q);
    PERFORM pg_temp.kodex_v24_assert_version33(v_schema, v_ns);

    SELECT c.oid INTO STRICT v_ag_oid FROM pg_catalog.pg_class c WHERE c.relnamespace = v_ns AND c.relname = 'agents' AND c.relkind = 'r';
    SELECT c.oid INTO STRICT v_cm_oid FROM pg_catalog.pg_class c WHERE c.relnamespace = v_ns AND c.relname = 'agent_commits' AND c.relkind = 'r';
    SELECT c.oid INTO STRICT v_sc_oid FROM pg_catalog.pg_class c WHERE c.relnamespace = v_ns AND c.relname = 'schedules' AND c.relkind = 'r';

    v_has_turn_open := EXISTS (
        SELECT 1 FROM pg_catalog.pg_attribute a WHERE a.attrelid = v_ag_oid AND a.attname = 'turn_open' AND NOT a.attisdropped
    );
    v_has_r8_app := EXISTS (SELECT 1 FROM pg_catalog.pg_namespace n WHERE n.nspname = v_app_schema);
    v_has_r8_ro := EXISTS (SELECT 1 FROM pg_catalog.pg_namespace n WHERE n.nspname = v_ro_schema);

    IF NOT v_has_turn_open AND v_has_r8_app AND v_has_r8_ro THEN
        v_is_l0_reentry := TRUE;
    ELSIF NOT v_has_turn_open OR v_has_r8_app OR v_has_r8_ro THEN
        RAISE EXCEPTION 'Mixed/partial S1 state detected in % (has_turn_open=%, r8_app=%, r8_ro=%); stop and reconcile.',
            v_schema, v_has_turn_open, v_has_r8_app, v_has_r8_ro;
    END IF;

    IF NOT v_is_l0_reentry THEN
        -- --------------------------------------------------------------------
        -- 2. Acquire full canonical lock order:
        --    schema_version (held) -> tenants/users -> agents -> commits/frozen/
        --    receipts/K -> schedules -> pending_events -> pg_wakeup_outbox ->
        --    scheduled_jobs -> legacy catalog[/subagent_directory] ->
        --    projection_lane/change -> Expand private tables -> remaining tables
        -- --------------------------------------------------------------------
        v_has_subagent := EXISTS (
            SELECT 1 FROM pg_catalog.pg_class c
            WHERE c.relnamespace = v_ns AND c.relname = 'subagent_directory' AND c.relkind = 'r'
        );

        v_lock_sql := pg_catalog.format(
            '%1$s.tenants, %1$s.users, %1$s.agents, %1$s.agent_commits, %1$s.agent_frozen_outcomes, %1$s.agent_compact_receipts, %1$s.agent_acp_session_cursors, %1$s.schedules, %1$s.pending_events, %1$s.pg_wakeup_outbox, %1$s.scheduled_jobs, %1$s.catalog_owner_revision',
            v_q
        );
        IF v_has_subagent THEN
            v_lock_sql := v_lock_sql || ', ' || pg_catalog.format('%1$s.subagent_directory', v_q);
        END IF;
        v_lock_sql := v_lock_sql || ', ' || pg_catalog.format(
            '%1$s.projection_lane, %1$s.projection_change, %1$s.kodex_v24_commit_patch, %1$s.kodex_v24_dirty, %1$s.kodex_v24_agent_coverage, %1$s.kodex_v24_blocker, %1$s.kodex_v24_progress',
            v_q
        );
        FOREACH v_tbl IN ARRAY c_business_tables LOOP
            IF v_tbl NOT IN (
                'tenants', 'users', 'agents', 'agent_commits', 'agent_frozen_outcomes',
                'agent_compact_receipts', 'agent_acp_session_cursors', 'schedules',
                'pending_events', 'pg_wakeup_outbox', 'scheduled_jobs',
                'projection_lane', 'projection_change'
            ) THEN
                v_lock_sql := v_lock_sql || ', ' || pg_catalog.format('%1$s.%2$I', v_q, v_tbl);
            END IF;
        END LOOP;
        -- P2-01: after bounded schema_version AX wait, all deletion/cutover dependency tables MUST use NOWAIT.
        EXECUTE 'LOCK TABLE ' || v_lock_sql || ' IN ACCESS EXCLUSIVE MODE NOWAIT';

        -- --------------------------------------------------------------------
        -- 3. Strict S0 + full-isolation + zero-writer + zero-claim prechecks
        -- --------------------------------------------------------------------
        PERFORM pg_temp.kodex_v24_assert_isolation(v_db);
        PERFORM pg_temp.kodex_v24_assert_s1_absent(v_schema, v_ns);
        SELECT * INTO STRICT v_src FROM pg_temp.kodex_v24_assert_source_core(v_schema, v_ns);
        IF v_src.has_subagent_directory IS DISTINCT FROM v_has_subagent THEN
            RAISE EXCEPTION 'subagent_directory existence changed unexpectedly during S1 lock.';
        END IF;
        PERFORM pg_temp.kodex_v24_verify_expand_state(v_schema, v_ns, v_app, v_ro);

        -- Verify R8 RO owner owns neither schema nor any base relation.
        IF EXISTS (SELECT 1 FROM pg_catalog.pg_namespace n WHERE n.oid = v_ns AND pg_catalog.pg_has_role(v_r8_owner_oid, n.nspowner, 'USAGE'))
           OR EXISTS (SELECT 1 FROM pg_catalog.pg_class c WHERE c.relnamespace = v_ns AND pg_catalog.pg_has_role(v_r8_owner_oid, c.relowner, 'USAGE')) THEN
            RAISE EXCEPTION 'R8 RO view owner "%" must not own schema "%" or any base object.', v_r8_owner, v_schema;
        END IF;

        -- Verify complete S0 objects, definitions, ownership, ACLs, empty K/change, zero watermarks & 1+8*N lanes.
        PERFORM pg_temp.kodex_v24_verify_s0_complete(v_schema, v_ns, v_app, v_ro);

        -- Reuse proven E/S0 readiness (dirty=0, blockers=0, coverage 1:1, patches exact, turn_open=false, tree & 32-slot & <=2MiB budget).
        v_readiness := pg_temp.kodex_v24_verify_s0_readiness(v_schema, v_max_root_bytes);

        -- Verify zero cancelling debt, zero populated target cols, zero active outbox/job claims (canonical key order).
        EXECUTE pg_catalog.format($sql$
            SELECT count(*)::bigint FROM %1$s.agents
            WHERE turn_open IS TRUE OR cancelling_handoff_pending IS TRUE
               OR durable_phase IS NOT NULL OR has_pending_ask IS NOT NULL OR root_agent_id IS NOT NULL
               OR head_commit_index IS NOT NULL OR durable_version IS NOT NULL OR child_count IS NOT NULL
               OR activity_at IS NOT NULL OR turn_status IS NOT NULL
        $sql$, v_q) INTO v_bad;
        IF v_bad <> 0 THEN
            RAISE EXCEPTION 'S1 refused: % agents row(s) have open turns, cancelling debt, or pre-populated target columns.', v_bad;
        END IF;
        EXECUTE pg_catalog.format('SELECT count(*)::bigint FROM %1$s.schedules WHERE version IS NOT NULL', v_q) INTO v_bad;
        IF v_bad <> 0 THEN
            RAISE EXCEPTION 'S1 refused: % schedules row(s) have pre-populated version.', v_bad;
        END IF;
        EXECUTE pg_catalog.format(
            'SELECT count(*)::bigint FROM (SELECT id FROM %1$s.pg_wakeup_outbox WHERE dead_letter_error IS NULL AND claim_token IS NOT NULL ORDER BY agent_id, id) x',
            v_q
        ) INTO v_bad;
        IF v_bad <> 0 THEN
            RAISE EXCEPTION 'S1 refused: % active live claim(s) remain in pg_wakeup_outbox.', v_bad;
        END IF;
        EXECUTE pg_catalog.format(
            'SELECT count(*)::bigint FROM (SELECT kind, job_key FROM %1$s.scheduled_jobs WHERE status = ''claimed'' ORDER BY kind COLLATE "C", job_key COLLATE "C") x',
            v_q
        ) INTO v_bad;
        IF v_bad <> 0 THEN
            RAISE EXCEPTION 'S1 refused: % claimed row(s) remain in scheduled_jobs.', v_bad;
        END IF;

        -- Capture core owner role for consistent ownership of new objects.
        SELECT r.rolname INTO STRICT v_core_owner
        FROM pg_catalog.pg_class c JOIN pg_catalog.pg_roles r ON r.oid = c.relowner
        WHERE c.oid = v_ag_oid;

        -- --------------------------------------------------------------------
        -- 4. Dismantle legacy revision (3 triggers + 4 functions), optional
        --    subagent_directory (8 triggers + 3 functions + 2 indexes), both
        --    legacy tables, legacy CHECKs, and all 6 Expand capture triggers/fns
        -- --------------------------------------------------------------------
        EXECUTE pg_catalog.format('DROP TRIGGER users_init_catalog_owner_revision ON %1$s.users RESTRICT', v_q);
        EXECUTE pg_catalog.format('DROP TRIGGER agents_catalog_revision_changed ON %1$s.agents RESTRICT', v_q);
        EXECUTE pg_catalog.format('DROP TRIGGER agents_catalog_revision_deleted ON %1$s.agents RESTRICT', v_q);
        EXECUTE pg_catalog.format('DROP FUNCTION %1$s.record_agent_catalog_delete() RESTRICT', v_q);
        EXECUTE pg_catalog.format('DROP FUNCTION %1$s.record_agent_catalog_change() RESTRICT', v_q);
        EXECUTE pg_catalog.format('DROP FUNCTION %1$s.init_catalog_owner_revision() RESTRICT', v_q);
        EXECUTE pg_catalog.format('DROP FUNCTION %1$s.bump_catalog_owner_revision(text, text) RESTRICT', v_q);
        EXECUTE pg_catalog.format('DROP TABLE %1$s.catalog_owner_revision RESTRICT', v_q);

        IF v_has_subagent THEN
            EXECUTE pg_catalog.format('DROP TRIGGER subagent_added ON %1$s.agents RESTRICT', v_q);
            EXECUTE pg_catalog.format('DROP TRIGGER subagent_removed ON %1$s.agents RESTRICT', v_q);
            EXECUTE pg_catalog.format('DROP TRIGGER subagent_moved ON %1$s.agents RESTRICT', v_q);
            EXECUTE pg_catalog.format('DROP TRIGGER subagent_appended ON %1$s.agent_commits RESTRICT', v_q);
            EXECUTE pg_catalog.format('DROP TRIGGER subagent_reverted ON %1$s.agent_commits RESTRICT', v_q);
            EXECUTE pg_catalog.format('DROP TRIGGER subagent_rewritten ON %1$s.agent_commits RESTRICT', v_q);
            EXECUTE pg_catalog.format('DROP TRIGGER subagent_reassigned ON %1$s.agent_commits RESTRICT', v_q);
            EXECUTE pg_catalog.format('DROP TRIGGER subagent_history_cleared ON %1$s.agent_commits RESTRICT', v_q);
            EXECUTE pg_catalog.format('DROP FUNCTION %1$s.subagent_history_changed() RESTRICT', v_q);
            EXECUTE pg_catalog.format('DROP FUNCTION %1$s.subagent_membership_changed() RESTRICT', v_q);
            EXECUTE pg_catalog.format('DROP FUNCTION %1$s.subagent_head(integer) RESTRICT', v_q);
            EXECUTE pg_catalog.format('DROP INDEX %1$s.idx_subagent_waiting RESTRICT', v_q);
            EXECUTE pg_catalog.format('DROP INDEX %1$s.idx_subagent_history RESTRICT', v_q);
            EXECUTE pg_catalog.format('DROP TABLE %1$s.subagent_directory RESTRICT', v_q);
        END IF;

        EXECUTE pg_catalog.format('ALTER TABLE %1$s.agents DROP CONSTRAINT IF EXISTS agents_catalog_frontier_check RESTRICT', v_q);
        EXECUTE pg_catalog.format('ALTER TABLE %1$s.agents DROP CONSTRAINT IF EXISTS agents_turn_open_check RESTRICT', v_q);
        EXECUTE pg_catalog.format('ALTER TABLE %1$s.agents DROP CONSTRAINT IF EXISTS agents_turn_barrier_check RESTRICT', v_q);

        FOR v_rec IN
            SELECT * FROM (VALUES
                ('pg_wakeup_outbox', 'kodex_expand_outbox_dirty'),
                ('pending_events', 'kodex_expand_events_dirty'),
                ('agent_compact_receipts', 'kodex_expand_receipts_dirty'),
                ('agent_frozen_outcomes', 'kodex_expand_frozen_dirty'),
                ('agent_commits', 'kodex_expand_commits_dirty'),
                ('agents', 'kodex_expand_agents_dirty')
            ) AS s(tbl, nm)
        LOOP
            EXECUTE pg_catalog.format('DROP TRIGGER %2$I ON %1$s.%3$I RESTRICT', v_q, v_rec.nm, v_rec.tbl);
            EXECUTE pg_catalog.format('DROP FUNCTION %1$s.%2$I() RESTRICT', v_q, v_rec.nm);
        END LOOP;

        -- --------------------------------------------------------------------
        -- 5. Single conditional set-based flip on agents & schedules with
        --    bidirectional RETURNING full-set verification
        -- --------------------------------------------------------------------
        EXECUTE pg_catalog.format($sql$
            WITH updated AS (
                UPDATE %1$s.agents AS a
                SET durable_phase = cov.durable_phase,
                    has_pending_ask = cov.has_pending_ask,
                    root_agent_id = cov.root_agent_id,
                    head_commit_index = cov.head_commit_index,
                    durable_version = 1::bigint,
                    child_count = cov.child_count,
                    activity_at = cov.activity_at,
                    turn_status = 'parked',
                    cancelling_handoff_pending = FALSE
                FROM %1$s.kodex_v24_agent_coverage AS cov
                WHERE a.agent_id = cov.agent_id
                  AND a.parent_agent_id IS NOT DISTINCT FROM cov.parent_agent_id
                  AND a.turn_open IS FALSE
                  AND a.cancelling_handoff_pending IS FALSE
                  AND a.durable_phase IS NULL
                  AND a.turn_status IS NULL
                  AND (
                      (a.parent_agent_id IS NULL AND a.catalog_frontier = CASE
                          WHEN cov.durable_phase IN ('completed_failure', 'completed_cancelled') THEN 'error'
                          ELSE cov.durable_phase END)
                      OR (a.parent_agent_id IS NOT NULL AND a.catalog_frontier IS NULL)
                  )
                RETURNING a.agent_id
            )
            SELECT count(*)::bigint,
                   (SELECT count(*)::bigint FROM %1$s.agents),
                   (SELECT count(*)::bigint FROM %1$s.kodex_v24_agent_coverage),
                   (SELECT count(*)::bigint FROM updated u FULL OUTER JOIN %1$s.agents a ON a.agent_id = u.agent_id WHERE u.agent_id IS NULL OR a.agent_id IS NULL),
                   (SELECT count(*)::bigint FROM updated u FULL OUTER JOIN %1$s.kodex_v24_agent_coverage c ON c.agent_id = u.agent_id WHERE u.agent_id IS NULL OR c.agent_id IS NULL)
            FROM updated
        $sql$, v_q) INTO STRICT v_cnt, v_cnt2, v_cnt3, v_bad, v_bad2;
        IF v_cnt <> v_cnt2 OR v_cnt <> v_cnt3 OR v_bad <> 0 OR v_bad2 <> 0 THEN
            RAISE EXCEPTION 'S1 agents conditional set update mismatch (updated=%, agents=%, cov=%, diff_ag=%, diff_cov=%).',
                v_cnt, v_cnt2, v_cnt3, v_bad, v_bad2;
        END IF;

        EXECUTE pg_catalog.format($sql$
            WITH updated AS (
                UPDATE %1$s.schedules AS s
                SET version = 1::bigint
                WHERE s.version IS NULL
                RETURNING s.schedule_id
            )
            SELECT count(*)::bigint,
                   (SELECT count(*)::bigint FROM %1$s.schedules),
                   (SELECT count(*)::bigint FROM updated u FULL OUTER JOIN %1$s.schedules s ON s.schedule_id = u.schedule_id WHERE u.schedule_id IS NULL OR s.schedule_id IS NULL)
            FROM updated
        $sql$, v_q) INTO STRICT v_cnt, v_cnt2, v_bad;
        IF v_cnt <> v_cnt2 OR v_bad <> 0 THEN
            RAISE EXCEPTION 'S1 schedules conditional set update mismatch (updated=%, schedules=%, diff=%).',
                v_cnt, v_cnt2, v_bad;
        END IF;

        -- --------------------------------------------------------------------
        -- 6. Install fresh target code objects under trusted search_path:
        --    session_catalog_view (decouples catalog_frontier),
        --    agent_history_position (RL33 excludes all CompactionPoint),
        --    require_agent_owner + 5-col agents_require_owner trigger
        -- --------------------------------------------------------------------
        EXECUTE pg_catalog.format('SET LOCAL search_path TO %1$s, pg_catalog, pg_temp', v_q);

        CREATE OR REPLACE VIEW session_catalog_view WITH (security_invoker = true, security_barrier = true) AS
        SELECT a.agent_id AS root_agent_id, a.cwd_environment, a.cwd_path, a.provider_config,
               a.name, a.archived_at, lower(split_part(a.session_type, '.', 2)) AS session_lifecycle,
               (a.durable_phase IN ('completed_failure', 'completed_cancelled')) AS frontier_is_error,
               a.created_at, a.updated_at, a.session_type, a.owner_user_id, a.tenant_id
        FROM agents a CROSS JOIN (SELECT 1) AS read_only
        WHERE a.parent_agent_id IS NULL;

        CREATE OR REPLACE FUNCTION agent_history_position(target INTEGER, through_index BIGINT)
        RETURNS TABLE (
            state_id BIGINT, state_index BIGINT, state_at TIMESTAMPTZ,
            state_type TEXT, state_payload JSONB,
            pending_index BIGINT, pending_payload JSONB
        ) LANGUAGE sql STABLE PARALLEL SAFE SET search_path FROM CURRENT AS $pos$
    WITH state_types(t) AS (VALUES
        ('IndexEvent.Steer'), ('AssistantMessage.Commentary'), ('AssistantMessage.Final'),
        ('Completed.Success'), ('Completed.Failure'), ('Resume'),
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
          AND c.commit_index = (
              SELECT x.commit_index FROM agent_commits x
              WHERE x.agent_id = target AND x.commit_index <= through_index
                AND x.commit_type IN (SELECT t FROM state_types)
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
$pos$;

        CREATE OR REPLACE FUNCTION require_agent_owner() RETURNS trigger LANGUAGE plpgsql SET search_path FROM CURRENT AS $rao$
DECLARE
    parent_tenant TEXT;
    parent_owner TEXT;
    parent_root INTEGER;
BEGIN
    IF TG_OP = 'UPDATE' THEN
        IF (OLD.tenant_id, OLD.owner_user_id) IS DISTINCT FROM (NEW.tenant_id, NEW.owner_user_id) THEN
            RAISE check_violation USING MESSAGE = 'Agent ownership is immutable';
        END IF;
        IF (OLD.agent_id, OLD.parent_agent_id, OLD.root_agent_id) IS DISTINCT FROM (NEW.agent_id, NEW.parent_agent_id, NEW.root_agent_id) THEN
            RAISE check_violation USING MESSAGE = 'Agent identity is immutable';
        END IF;
    END IF;
    IF NEW.parent_agent_id IS NULL THEN
        IF NEW.root_agent_id IS NOT NULL AND NEW.root_agent_id IS DISTINCT FROM NEW.agent_id THEN
            RAISE check_violation USING MESSAGE = 'Root agent must reference itself as root_agent_id';
        END IF;
        NEW.root_agent_id := NEW.agent_id;
    ELSE
        IF NEW.parent_agent_id = NEW.agent_id THEN
            RAISE check_violation USING MESSAGE = 'Subagent cannot reference itself as parent_agent_id';
        END IF;
        SELECT tenant_id, owner_user_id, root_agent_id
        INTO parent_tenant, parent_owner, parent_root
        FROM agents
        WHERE agent_id = NEW.parent_agent_id;
        IF NOT FOUND THEN
            RAISE foreign_key_violation USING MESSAGE = 'Missing parent agent';
        END IF;
        IF (NEW.tenant_id IS NOT NULL AND NEW.tenant_id <> parent_tenant) OR
           (NEW.owner_user_id IS NOT NULL AND NEW.owner_user_id <> parent_owner) THEN
            RAISE check_violation USING MESSAGE = 'Subagent must inherit parent ownership';
        END IF;
        IF parent_root IS NULL OR parent_root = NEW.agent_id THEN
            RAISE check_violation USING MESSAGE = 'Invalid parent root_agent_id';
        END IF;
        IF NEW.root_agent_id IS NOT NULL AND NEW.root_agent_id <> parent_root THEN
            RAISE check_violation USING MESSAGE = 'Subagent must inherit parent root_agent_id';
        END IF;
        NEW.tenant_id := parent_tenant;
        NEW.owner_user_id := parent_owner;
        NEW.root_agent_id := parent_root;
    END IF;
    RETURN NEW;
END $rao$;

        SET LOCAL search_path = pg_catalog, pg_temp;

        EXECUTE pg_catalog.format('DROP TRIGGER agents_require_owner ON %1$s.agents RESTRICT', v_q);
        EXECUTE pg_catalog.format(
            'CREATE TRIGGER agents_require_owner BEFORE INSERT OR UPDATE OF agent_id, parent_agent_id, root_agent_id, tenant_id, owner_user_id ON %1$s.agents FOR EACH ROW EXECUTE FUNCTION %1$s.require_agent_owner()',
            v_q
        );

        -- --------------------------------------------------------------------
        -- 7. Drop retired 3 indexes & 2 columns on agents, tighten small-table
        --    NOT NULL / CHECKs, and create all 8 target indexes
        -- --------------------------------------------------------------------
        EXECUTE pg_catalog.format('DROP INDEX IF EXISTS %1$s.idx_agents_turn_open RESTRICT', v_q);
        EXECUTE pg_catalog.format('DROP INDEX IF EXISTS %1$s.idx_agents_owner_unarchived_updated RESTRICT', v_q);
        EXECUTE pg_catalog.format('DROP INDEX IF EXISTS %1$s.idx_agents_roots_owner_env_cwd RESTRICT', v_q);

        EXECUTE pg_catalog.format($ddl$
            ALTER TABLE %1$s.agents
                DROP COLUMN turn_open RESTRICT,
                DROP COLUMN catalog_frontier RESTRICT,
                ALTER COLUMN durable_phase SET NOT NULL,
                ALTER COLUMN has_pending_ask SET NOT NULL,
                ALTER COLUMN root_agent_id SET NOT NULL,
                ALTER COLUMN head_commit_index SET NOT NULL,
                ALTER COLUMN durable_version SET NOT NULL,
                ALTER COLUMN child_count SET NOT NULL,
                ALTER COLUMN turn_status SET DEFAULT 'parked',
                ALTER COLUMN turn_status SET NOT NULL,
                ADD CONSTRAINT agents_turn_status_check CHECK (
                    turn_status IN ('parked', 'open', 'interrupted')
                    AND (turn_status = 'parked' OR turn_clock > 0)
                ),
                ADD CONSTRAINT agents_durable_phase_check CHECK (
                    durable_phase IN (
                        'empty', 'user_message', 'assistant_commentary',
                        'completed_success', 'completed_failure', 'completed_cancelled',
                        'tool_pending', 'await_pending', 'tool_completed', 'resuming'
                    )
                ),
                ADD CONSTRAINT agents_head_commit_index_check CHECK (head_commit_index >= 0),
                ADD CONSTRAINT agents_durable_version_check CHECK (durable_version > 0),
                ADD CONSTRAINT agents_child_count_check CHECK (child_count >= 0),
                ADD CONSTRAINT agents_root_agent_id_check CHECK (
                    root_agent_id >= 0
                    AND (
                        (parent_agent_id IS NULL AND root_agent_id = agent_id)
                        OR (parent_agent_id IS NOT NULL AND root_agent_id <> agent_id)
                    )
                )
        $ddl$, v_q);

        EXECUTE pg_catalog.format($ddl$
            ALTER TABLE %1$s.schedules
                ALTER COLUMN version SET NOT NULL,
                ADD CONSTRAINT schedules_version_positive CHECK (version >= 1)
        $ddl$, v_q);

        EXECUTE pg_catalog.format($ddl$
            CREATE INDEX idx_agents_turn_non_parked ON %1$s.agents (agent_id) WHERE turn_status <> 'parked';
            CREATE INDEX idx_agents_cancelling_handoff ON %1$s.agents (agent_id) WHERE cancelling_handoff_pending;
            CREATE INDEX idx_agents_roots_owner_updated
                ON %1$s.agents (tenant_id, owner_user_id, updated_at DESC NULLS LAST, agent_id DESC)
                WHERE parent_agent_id IS NULL;
            CREATE INDEX idx_agents_roots_owner_unarchived_updated
                ON %1$s.agents (tenant_id, owner_user_id, updated_at DESC NULLS LAST, agent_id DESC)
                WHERE parent_agent_id IS NULL AND archived_at IS NULL;
            CREATE INDEX idx_agents_roots_owner_env_cwd_updated
                ON %1$s.agents (tenant_id, owner_user_id, cwd_environment, cwd_path, updated_at DESC NULLS LAST, agent_id DESC)
                WHERE parent_agent_id IS NULL;
            CREATE INDEX idx_agents_roots_owner_env_cwd_unarchived_updated
                ON %1$s.agents (tenant_id, owner_user_id, cwd_environment, cwd_path, updated_at DESC NULLS LAST, agent_id DESC)
                WHERE parent_agent_id IS NULL AND archived_at IS NULL;
            CREATE INDEX idx_agents_subagent_await
                ON %1$s.agents (parent_agent_id, agent_id)
                WHERE parent_agent_id IS NOT NULL AND durable_phase = 'await_pending';
            CREATE INDEX idx_agents_subagent_history
                ON %1$s.agents (parent_agent_id, activity_at DESC NULLS LAST, agent_id DESC)
                WHERE parent_agent_id IS NOT NULL AND durable_phase <> 'await_pending';
        $ddl$, v_q);

        -- --------------------------------------------------------------------
        -- 8. Drop retired staging tables (keep kodex_v24_commit_patch & progress),
        --    freeze O-phase upper commit_id, attach CASCADE FK NOT VALID + SELECT,
        --    and install immutable row-shape CHECK NOT VALID on agent_commits
        -- --------------------------------------------------------------------
        EXECUTE pg_catalog.format('DROP INDEX %1$s.idx_kodex_v24_agent_coverage_root RESTRICT', v_q);
        EXECUTE pg_catalog.format('DROP TABLE %1$s.kodex_v24_dirty RESTRICT', v_q);
        EXECUTE pg_catalog.format('DROP TABLE %1$s.kodex_v24_blocker RESTRICT', v_q);
        EXECUTE pg_catalog.format('DROP TABLE %1$s.kodex_v24_agent_coverage RESTRICT', v_q);

        EXECUTE pg_catalog.format('SELECT coalesce(max(commit_id), 0::bigint), count(*)::bigint FROM %1$s.kodex_v24_commit_patch', v_q)
            INTO STRICT v_max_patch_id, v_patch_rows;
        EXECUTE pg_catalog.format($sql$
            UPDATE %1$s.kodex_v24_progress
            SET clean_upper_commit_id = $1,
                clean_cursor_commit_id = 0,
                clean_batches = 0,
                clean_rows_applied = 0,
                clean_rows_disappeared = 0,
                updated_at = pg_catalog.clock_timestamp()
            WHERE id = 1
        $sql$, v_q) USING v_max_patch_id;

        EXECUTE pg_catalog.format($ddl$
            ALTER TABLE %1$s.kodex_v24_commit_patch
                ADD CONSTRAINT kodex_v24_commit_patch_commit_id_fkey
                    FOREIGN KEY (commit_id) REFERENCES %1$s.agent_commits(id) ON DELETE CASCADE NOT VALID
        $ddl$, v_q);
        IF NOT pg_catalog.pg_has_role(v_app_oid, (SELECT relowner FROM pg_catalog.pg_class WHERE relnamespace = v_ns AND relname = 'kodex_v24_commit_patch'), 'USAGE') THEN
            EXECUTE pg_catalog.format('GRANT SELECT ON TABLE %1$s.kodex_v24_commit_patch TO %2$I', v_q, v_app);
        END IF;
        EXECUTE pg_catalog.format('GRANT SELECT ON TABLE %1$s.kodex_v24_commit_patch TO %2$I', v_q, v_r8_owner);

        -- P2-04: strict non-NULL truth predicates (IS TRUE) preventing missing-key SQL NULL pass-through.
        EXECUTE pg_catalog.format($ddl$
            ALTER TABLE %1$s.agent_commits
                ADD CONSTRAINT kodex_v24_row_shape_check CHECK (
                    (
                        commit_type <> 'CompactionPoint'::text
                        OR (
                            (payload ->> 'type'::text) = 'CompactionPoint.Window'::text
                            AND pg_catalog.jsonb_typeof(payload -> 'retained_items'::text) = 'array'::text
                            AND pg_catalog.jsonb_typeof(payload -> 'active'::text) = 'array'::text
                            AND pg_catalog.jsonb_typeof(payload -> 'window_state'::text) = 'object'::text
                            AND (payload #> '{window_state,v}'::text[]) = '1'::jsonb
                            AND ((payload -> 'window_state'::text) ? 'acp'::text) = false
                            AND (
                                (payload ? 'artifact'::text) = false
                                OR pg_catalog.jsonb_typeof(payload -> 'artifact'::text) = 'null'::text
                                OR (
                                    pg_catalog.jsonb_typeof(payload -> 'artifact'::text) = 'object'::text
                                    AND (payload #>> '{artifact,type}'::text[]) = ANY (ARRAY['Native'::text, 'Summary'::text, 'Handoff'::text])
                                )
                            )
                        ) IS TRUE
                    )
                    AND (
                        commit_type <> 'Continuation'::text
                        OR (
                            (
                                (payload ->> 'type'::text) = 'Continuation.Gemini'::text
                                AND pg_catalog.jsonb_typeof(payload -> 'interactionId'::text) = 'string'::text
                                AND pg_catalog.jsonb_typeof(payload -> 'scope'::text) = 'string'::text
                                AND pg_catalog.jsonb_typeof(payload -> 'historyDigest'::text) = 'string'::text
                            )
                            OR (
                                (payload ->> 'type'::text) = 'Continuation.Invalid'::text
                                AND (payload ? 'historyUpperBound'::text) = false
                            )
                        ) IS TRUE
                    )
                    AND (
                        commit_type <> ALL (ARRAY['Log.ProviderRequest'::text, 'Log.Other'::text])
                        OR (
                            (payload ->> 'type'::text) IS NOT NULL
                            AND (
                                (payload ->> 'type'::text) <> ALL (ARRAY['Log.ProviderRequest.Response'::text, 'Log.Other.ResponsesObservation'::text])
                                OR (
                                    (
                                        (payload #>> '{diagnostics,responses,outcome}'::text[]) IS NULL
                                        OR (payload #>> '{diagnostics,responses,outcome}'::text[]) <> ALL (ARRAY[
                                            'DispatchPending'::text, 'OutcomeUnconfirmed'::text, 'TransientFailure'::text,
                                            'Gemini:DispatchPending'::text, 'Gemini:TransientFailure'::text, 'Gemini:OutcomeUnconfirmed'::text
                                        ])
                                    )
                                    AND (
                                        (payload #>> '{diagnostics,responses,reason}'::text[]) IS NULL
                                        OR (
                                            pg_catalog.starts_with((payload #>> '{diagnostics,responses,reason}'::text[]), 'D2:'::text) = false
                                            AND (payload #>> '{diagnostics,responses,reason}'::text[]) <> ALL (ARRAY['Gemini:store=false'::text, 'Gemini:store=true'::text])
                                        )
                                    )
                                    AND (
                                        (payload ->> 'type'::text) <> 'Log.Other.ResponsesObservation'::text
                                        OR (
                                            pg_catalog.jsonb_typeof(payload -> 'diagnostics'::text) = 'object'::text
                                            AND (
                                                ((payload #> '{diagnostics,responses}'::text[]) IS NOT NULL AND pg_catalog.jsonb_typeof(payload #> '{diagnostics,responses}'::text[]) = 'object'::text)
                                                OR ((payload #> '{diagnostics,turn_id}'::text[]) IS NOT NULL AND pg_catalog.jsonb_typeof(payload #> '{diagnostics,turn_id}'::text[]) <> 'null'::text)
                                                OR ((payload #> '{diagnostics,window_id}'::text[]) IS NOT NULL AND pg_catalog.jsonb_typeof(payload #> '{diagnostics,window_id}'::text[]) <> 'null'::text)
                                                OR ((payload #> '{diagnostics,requested_model}'::text[]) IS NOT NULL AND pg_catalog.jsonb_typeof(payload #> '{diagnostics,requested_model}'::text[]) <> 'null'::text)
                                                OR ((payload #> '{diagnostics,requested_reasoning_effort}'::text[]) IS NOT NULL AND pg_catalog.jsonb_typeof(payload #> '{diagnostics,requested_reasoning_effort}'::text[]) <> 'null'::text)
                                                OR ((payload #> '{diagnostics,requested_service_tier}'::text[]) IS NOT NULL AND pg_catalog.jsonb_typeof(payload #> '{diagnostics,requested_service_tier}'::text[]) <> 'null'::text)
                                                OR ((payload #> '{diagnostics,response_id}'::text[]) IS NOT NULL AND pg_catalog.jsonb_typeof(payload #> '{diagnostics,response_id}'::text[]) <> 'null'::text)
                                                OR ((payload #> '{diagnostics,request_id}'::text[]) IS NOT NULL AND pg_catalog.jsonb_typeof(payload #> '{diagnostics,request_id}'::text[]) <> 'null'::text)
                                                OR ((payload #> '{diagnostics,model}'::text[]) IS NOT NULL AND pg_catalog.jsonb_typeof(payload #> '{diagnostics,model}'::text[]) <> 'null'::text)
                                                OR ((payload #> '{diagnostics,service_tier}'::text[]) IS NOT NULL AND pg_catalog.jsonb_typeof(payload #> '{diagnostics,service_tier}'::text[]) <> 'null'::text)
                                                OR ((payload #> '{diagnostics,turn_state_sent}'::text[]) IS NOT NULL AND pg_catalog.jsonb_typeof(payload #> '{diagnostics,turn_state_sent}'::text[]) <> 'null'::text)
                                                OR ((payload #> '{diagnostics,turn_state_received}'::text[]) IS NOT NULL AND pg_catalog.jsonb_typeof(payload #> '{diagnostics,turn_state_received}'::text[]) <> 'null'::text)
                                                OR ((payload #> '{diagnostics,turn_state_adopted}'::text[]) IS NOT NULL AND pg_catalog.jsonb_typeof(payload #> '{diagnostics,turn_state_adopted}'::text[]) <> 'null'::text)
                                                OR ((payload #> '{diagnostics,reasoning_removals}'::text[]) IS NOT NULL AND pg_catalog.jsonb_typeof(payload #> '{diagnostics,reasoning_removals}'::text[]) <> 'null'::text)
                                            )
                                        )
                                    )
                                )
                            )
                        ) IS TRUE
                    )
                    AND (
                        commit_type <> 'Log.Other'::text
                        OR (
                            (payload ->> 'type'::text) IS NOT NULL
                            AND (
                                (payload ->> 'type'::text) <> 'Log.Other.Retry'::text
                                OR (
                                    pg_catalog.jsonb_typeof(payload -> 'attempt'::text) = 'number'::text
                                    AND (payload ->> 'attempt'::text) ~ '^[1-9][0-9]{0,9}$'::text
                                    AND pg_catalog.jsonb_typeof(payload -> 'message'::text) = 'string'::text
                                    AND (payload ? 'recovery_scope'::text) = false
                                )
                            )
                        ) IS TRUE
                    )
                ) NOT VALID
        $ddl$, v_q);

        -- --------------------------------------------------------------------
        -- 9. Install R8 two trusted logical read-only schemas:
        --    <schema>_v24_app (invoker) & <schema>_v24_ro (NOLOGIN owner,
        --    security_barrier=true, security_invoker=false, dual publicity filter)
        -- --------------------------------------------------------------------
        EXECUTE pg_catalog.format('CREATE SCHEMA %1$s AUTHORIZATION %2$I', v_app_q, v_core_owner);
        EXECUTE pg_catalog.format('CREATE SCHEMA %1$s AUTHORIZATION %2$I', v_ro_q, v_core_owner);
        EXECUTE pg_catalog.format('REVOKE ALL PRIVILEGES ON SCHEMA %1$s, %2$s FROM PUBLIC', v_app_q, v_ro_q);

        -- 9a. Dedicated zero-arg INVOKER mismatch error functions (STABLE avoids plan-time folding).
        EXECUTE pg_catalog.format($fn$
            CREATE FUNCTION %1$s.kodex_v24_patch_mismatch()
            RETURNS JSONB
            LANGUAGE plpgsql STABLE PARALLEL SAFE SECURITY INVOKER
            SET search_path = pg_catalog, pg_temp
            AS $body$
            BEGIN
                RAISE EXCEPTION 'Kodex v24 logical patch mismatch' USING ERRCODE = 'P0001';
            END;
            $body$
        $fn$, v_app_q);
        EXECUTE pg_catalog.format($fn$
            CREATE FUNCTION %1$s.kodex_v24_patch_mismatch()
            RETURNS JSONB
            LANGUAGE plpgsql STABLE PARALLEL SAFE SECURITY INVOKER
            SET search_path = pg_catalog, pg_temp
            AS $body$
            BEGIN
                RAISE EXCEPTION 'Kodex v24 logical patch mismatch' USING ERRCODE = 'P0001';
            END;
            $body$
        $fn$, v_ro_q);
        IF v_core_owner::text IS DISTINCT FROM current_user THEN
            EXECUTE pg_catalog.format('ALTER FUNCTION %1$s.kodex_v24_patch_mismatch() OWNER TO %2$I', v_app_q, v_core_owner);
            EXECUTE pg_catalog.format('ALTER FUNCTION %1$s.kodex_v24_patch_mismatch() OWNER TO %2$I', v_ro_q, v_core_owner);
        END IF;

        -- 9b. <schema>_v24_app views & fixed-path history functions (invoker).
        EXECUTE pg_catalog.format($ddl$
            CREATE VIEW %1$s.agent_commits WITH (security_invoker = true, security_barrier = true) AS
            SELECT
                c.id,
                c.agent_id,
                c.commit_index,
                c.part_index,
                c.commit_type,
                c.created_at,
                CASE
                    WHEN p.commit_id IS NULL THEN c.payload
                    WHEN p.agent_id = c.agent_id
                     AND p.commit_index = c.commit_index
                     AND p.part_index = c.part_index
                     AND p.commit_type = c.commit_type
                     AND p.old_payload = c.payload
                     AND p.old_is_public = p.new_is_public
                     AND p.old_payload_sha256 = pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(c.payload::text, 'UTF8')), 'hex')
                    THEN p.new_payload
                    ELSE %1$s.kodex_v24_patch_mismatch()
                END AS payload,
                c.source_event_id
            FROM %2$s.agent_commits AS c
            LEFT JOIN %2$s.kodex_v24_commit_patch AS p ON p.commit_id = c.id
            CROSS JOIN (SELECT 1) AS read_only;

            CREATE VIEW %1$s.agent_timeline_preview_view WITH (security_invoker = true, security_barrier = true) AS
            SELECT agent_id, commit_index, part_index, commit_type, created_at,
                   pg_catalog.octet_length(payload::text) AS payload_bytes,
                   pg_catalog.left(
                       pg_catalog.regexp_replace(
                           payload::text,
                           'data:image/[^;"''[:space:]]+;base64,[A-Za-z0-9+/=]+',
                           '[data:image redacted]',
                           'gi'
                       ),
                       1200
                   ) AS preview
            FROM %1$s.agent_commits
            CROSS JOIN (SELECT 1) AS read_only
            WHERE %2$s.is_public_agent_commit(commit_type, payload);
        $ddl$, v_app_q, v_q);

        EXECUTE pg_catalog.format($fn$
            CREATE FUNCTION %1$s.agent_history_position(target INTEGER, through_index BIGINT)
            RETURNS TABLE (
                state_id BIGINT, state_index BIGINT, state_at TIMESTAMPTZ,
                state_type TEXT, state_payload JSONB,
                pending_index BIGINT, pending_payload JSONB
            ) LANGUAGE sql STABLE PARALLEL SAFE SECURITY INVOKER
            SET search_path = %1$s, %2$s, pg_catalog, pg_temp AS $body$
                WITH state_types(t) AS (VALUES
                    ('IndexEvent.Steer'), ('AssistantMessage.Commentary'), ('AssistantMessage.Final'),
                    ('Completed.Success'), ('Completed.Failure'), ('Resume'),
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
                      AND c.commit_index = (
                          SELECT x.commit_index FROM agent_commits x
                          WHERE x.agent_id = target AND x.commit_index <= through_index
                            AND x.commit_type IN (SELECT t FROM state_types)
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
            $body$;

            CREATE FUNCTION %1$s.agent_history_frontier(
                target INTEGER, through_index BIGINT DEFAULT 9223372036854775807
            ) RETURNS TEXT LANGUAGE sql STABLE PARALLEL SAFE SECURITY INVOKER
            SET search_path = %1$s, %2$s, pg_catalog, pg_temp AS $body$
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
            $body$;
        $fn$, v_app_q, v_q);

        IF v_core_owner::text IS DISTINCT FROM current_user THEN
            EXECUTE pg_catalog.format('ALTER VIEW %1$s.agent_commits OWNER TO %2$I', v_app_q, v_core_owner);
            EXECUTE pg_catalog.format('ALTER VIEW %1$s.agent_timeline_preview_view OWNER TO %2$I', v_app_q, v_core_owner);
            EXECUTE pg_catalog.format('ALTER FUNCTION %1$s.agent_history_position(integer, bigint) OWNER TO %2$I', v_app_q, v_core_owner);
            EXECUTE pg_catalog.format('ALTER FUNCTION %1$s.agent_history_frontier(integer, bigint) OWNER TO %2$I', v_app_q, v_core_owner);
        END IF;

        -- Minimal <schema>_v24_app ACLs (app_role only; zero PUBLIC/RO grants).
        EXECUTE pg_catalog.format('REVOKE ALL PRIVILEGES ON TABLE %1$s.agent_commits, %1$s.agent_timeline_preview_view FROM PUBLIC', v_app_q);
        EXECUTE pg_catalog.format('REVOKE ALL PRIVILEGES ON FUNCTION %1$s.kodex_v24_patch_mismatch(), %1$s.agent_history_position(integer, bigint), %1$s.agent_history_frontier(integer, bigint) FROM PUBLIC', v_app_q);
        IF NOT pg_catalog.pg_has_role(v_app_oid, v_core_owner, 'USAGE') THEN
            EXECUTE pg_catalog.format('GRANT USAGE ON SCHEMA %1$s TO %2$I', v_app_q, v_app);
            EXECUTE pg_catalog.format('GRANT SELECT ON TABLE %1$s.agent_commits, %1$s.agent_timeline_preview_view TO %2$I', v_app_q, v_app);
            EXECUTE pg_catalog.format('GRANT EXECUTE ON FUNCTION %1$s.kodex_v24_patch_mismatch(), %1$s.agent_history_position(integer, bigint), %1$s.agent_history_frontier(integer, bigint) TO %2$I', v_app_q, v_app);
        END IF;

        -- 9c. <schema>_v24_ro minimal dedicated NOLOGIN owner grants + dual-publicity barrier views + logical functions.
        EXECUTE pg_catalog.format('GRANT USAGE ON SCHEMA %1$s, %2$s TO %3$I', v_q, v_ro_q, v_r8_owner);
        EXECUTE pg_catalog.format('GRANT SELECT ON TABLE %1$s.agents, %1$s.agent_commits TO %2$I', v_q, v_r8_owner);
        EXECUTE pg_catalog.format('GRANT EXECUTE ON FUNCTION %1$s.agent_sql_owner_token(text), %1$s.is_public_agent_commit(text, jsonb) TO %2$I', v_q, v_r8_owner);
        EXECUTE pg_catalog.format('GRANT EXECUTE ON FUNCTION %1$s.kodex_v24_patch_mismatch() TO %2$I', v_ro_q, v_r8_owner);

        EXECUTE pg_catalog.format($ddl$
            CREATE VIEW %1$s.agent_commits WITH (security_invoker = false, security_barrier = true) AS
            SELECT v.id, v.agent_id, v.commit_index, v.part_index,
                   v.commit_type, v.created_at, v.payload, v.source_event_id
            FROM (
                SELECT
                    c.id,
                    c.agent_id,
                    c.commit_index,
                    c.part_index,
                    c.commit_type,
                    c.created_at,
                    CASE
                        WHEN p.commit_id IS NULL THEN c.payload
                        WHEN p.agent_id = c.agent_id
                         AND p.commit_index = c.commit_index
                         AND p.part_index = c.part_index
                         AND p.commit_type = c.commit_type
                         AND p.old_payload = c.payload
                         AND p.old_is_public IS TRUE
                         AND p.new_is_public IS TRUE
                         AND p.old_payload_sha256 = pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(c.payload::text, 'UTF8')), 'hex')
                        THEN p.new_payload
                        ELSE %1$s.kodex_v24_patch_mismatch()
                    END AS payload,
                    c.source_event_id
                FROM %2$s.agent_commits AS c
                LEFT JOIN %2$s.kodex_v24_commit_patch AS p ON p.commit_id = c.id
                CROSS JOIN (SELECT 1) AS read_only
                WHERE %2$s.is_public_agent_commit(c.commit_type, c.payload)
            ) AS v
            WHERE %2$s.is_public_agent_commit(v.commit_type, v.payload);

            CREATE VIEW %1$s.agent_timeline_preview_view WITH (security_invoker = false, security_barrier = true) AS
            SELECT agent_id, commit_index, part_index, commit_type, created_at,
                   pg_catalog.octet_length(payload::text) AS payload_bytes,
                   pg_catalog.left(
                       pg_catalog.regexp_replace(
                           payload::text,
                           'data:image/[^;"''[:space:]]+;base64,[A-Za-z0-9+/=]+',
                           '[data:image redacted]',
                           'gi'
                       ),
                       1200
                   ) AS preview
            FROM %1$s.agent_commits
            CROSS JOIN (SELECT 1) AS read_only
            WHERE %2$s.is_public_agent_commit(commit_type, payload);
        $ddl$, v_ro_q, v_q);

        -- P1-C: Configure RO view ACLs BEFORE transferring ownership to v_r8_owner so non-superuser
        -- SET-only maintenance logins (without INHERIT on v_r8_owner) validly revoke PUBLIC and
        -- grant SELECT to RO readers; PostgreSQL aclnewowner() automatically rewrites owner/grantor
        -- entries from current_user to v_r8_owner during ALTER VIEW ... OWNER TO.
        EXECUTE pg_catalog.format('REVOKE ALL PRIVILEGES ON TABLE %1$s.agent_commits, %1$s.agent_timeline_preview_view FROM PUBLIC', v_ro_q);
        IF NOT pg_catalog.pg_has_role(v_app_oid, pg_catalog.current_setting('kodex_v24.owner_oid')::oid, 'USAGE') THEN
            EXECUTE pg_catalog.format('REVOKE ALL PRIVILEGES ON TABLE %1$s.agent_commits, %1$s.agent_timeline_preview_view FROM %2$I', v_ro_q, v_app);
        END IF;
        FOR v_rdr IN
            SELECT r.rolname FROM pg_catalog.pg_roles r
            WHERE r.rolname = 'kodex_sql_ro' OR (v_ro_oid IS NOT NULL AND r.oid = v_ro_oid)
        LOOP
            EXECUTE pg_catalog.format('GRANT SELECT ON TABLE %1$s.agent_commits, %1$s.agent_timeline_preview_view TO %2$I', v_ro_q, v_rdr);
        END LOOP;

        -- N2: Non-superuser maintenance logins require the target owner to hold CREATE on
        -- the enclosing schema when executing ALTER VIEW ... OWNER TO. Grant non-grantable
        -- CREATE inside this single controlled transaction and immediately REVOKE it;
        -- Step 11 strictly verifies zero CREATE, zero write, and zero role-switching privileges.
        EXECUTE pg_catalog.format('GRANT CREATE ON SCHEMA %1$s TO %2$I', v_ro_q, v_r8_owner);
        EXECUTE pg_catalog.format('ALTER VIEW %1$s.agent_commits OWNER TO %2$I', v_ro_q, v_r8_owner);
        EXECUTE pg_catalog.format('ALTER VIEW %1$s.agent_timeline_preview_view OWNER TO %2$I', v_ro_q, v_r8_owner);
        EXECUTE pg_catalog.format('REVOKE CREATE ON SCHEMA %1$s FROM %2$I', v_ro_q, v_r8_owner);

        EXECUTE pg_catalog.format($fn$
            CREATE FUNCTION %1$s.agent_history_position(target INTEGER, through_index BIGINT)
            RETURNS TABLE (
                state_id BIGINT, state_index BIGINT, state_at TIMESTAMPTZ,
                state_type TEXT, state_payload JSONB,
                pending_index BIGINT, pending_payload JSONB
            ) LANGUAGE sql STABLE PARALLEL SAFE SECURITY INVOKER
            SET search_path = %1$s, %2$s, pg_catalog, pg_temp AS $body$
                WITH state_types(t) AS (VALUES
                    ('IndexEvent.Steer'), ('AssistantMessage.Commentary'), ('AssistantMessage.Final'),
                    ('Completed.Success'), ('Completed.Failure'), ('Resume'),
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
                      AND c.commit_index = (
                          SELECT x.commit_index FROM agent_commits x
                          WHERE x.agent_id = target AND x.commit_index <= through_index
                            AND x.commit_type IN (SELECT t FROM state_types)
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
            $body$;

            CREATE FUNCTION %1$s.agent_history_frontier(
                target INTEGER, through_index BIGINT DEFAULT 9223372036854775807
            ) RETURNS TEXT LANGUAGE sql STABLE PARALLEL SAFE SECURITY INVOKER
            SET search_path = %1$s, %2$s, pg_catalog, pg_temp AS $body$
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
            $body$;
        $fn$, v_ro_q, v_q);

        IF v_core_owner::text IS DISTINCT FROM current_user THEN
            EXECUTE pg_catalog.format('ALTER FUNCTION %1$s.agent_history_position(integer, bigint) OWNER TO %2$I', v_ro_q, v_core_owner);
            EXECUTE pg_catalog.format('ALTER FUNCTION %1$s.agent_history_frontier(integer, bigint) OWNER TO %2$I', v_ro_q, v_core_owner);
        END IF;

        EXECUTE pg_catalog.format('REVOKE ALL PRIVILEGES ON FUNCTION %1$s.kodex_v24_patch_mismatch(), %1$s.agent_history_position(integer, bigint), %1$s.agent_history_frontier(integer, bigint) FROM PUBLIC', v_ro_q);

        -- 9d. Forbid physical history function/preview bypass for app_role & RO roles; grant <schema>_v24_ro schema & functions to RO roles.
        IF NOT pg_catalog.pg_has_role(v_app_oid, v_core_owner, 'USAGE') THEN
            EXECUTE pg_catalog.format('REVOKE ALL PRIVILEGES ON TABLE %1$s.agent_timeline_preview_view FROM %2$I', v_q, v_app);
            EXECUTE pg_catalog.format('REVOKE ALL PRIVILEGES ON FUNCTION %1$s.agent_history_position(integer, bigint), %1$s.agent_history_frontier(integer, bigint) FROM %2$I', v_q, v_app);
        END IF;

        FOR v_rdr IN
            SELECT r.rolname FROM pg_catalog.pg_roles r
            WHERE r.rolname = 'kodex_sql_ro' OR (v_ro_oid IS NOT NULL AND r.oid = v_ro_oid)
        LOOP
            EXECUTE pg_catalog.format('REVOKE ALL PRIVILEGES ON TABLE %1$s.agent_commits, %1$s.agent_timeline_preview_view FROM %2$I', v_q, v_rdr);
            EXECUTE pg_catalog.format('REVOKE ALL PRIVILEGES ON FUNCTION %1$s.agent_history_position(integer, bigint), %1$s.agent_history_frontier(integer, bigint) FROM %2$I', v_q, v_rdr);
            EXECUTE pg_catalog.format('GRANT USAGE ON SCHEMA %1$s TO %2$I', v_ro_q, v_rdr);
            EXECUTE pg_catalog.format('GRANT EXECUTE ON FUNCTION %1$s.kodex_v24_patch_mismatch(), %1$s.agent_history_position(integer, bigint), %1$s.agent_history_frontier(integer, bigint) TO %2$I', v_ro_q, v_rdr);
        END LOOP;

        -- --------------------------------------------------------------------
        -- 10. Install version-fence triggers (shared audited function per table
        --     owner across all 34 writable business tables; zero row queries)
        -- --------------------------------------------------------------------
        v_fence_body := pg_catalog.format($fb$
DECLARE
    v_ver TEXT;
BEGIN
    IF session_user = %1$L THEN
        IF TG_OP = 'DELETE' THEN RETURN OLD; END IF;
        RETURN NEW;
    END IF;
    v_ver := nullif(pg_catalog.current_setting('kodex.app_version', true), '');
    IF v_ver = ANY (%2$L::text[]) THEN
        RAISE EXCEPTION 'Storage handoff required' USING ERRCODE = 'KD426';
    ELSIF v_ver = ANY (%3$L::text[]) THEN
        IF TG_OP = 'DELETE' THEN RETURN OLD; END IF;
        RETURN NEW;
    ELSE
        RAISE EXCEPTION 'Unsupported or missing kodex.app_version' USING ERRCODE = '42501';
    END IF;
END;
$fb$, v_maint_user, v_old_vers, v_new_vers);

        SELECT count(DISTINCT c.relowner)::integer INTO v_distinct_owners
        FROM pg_catalog.pg_class c
        WHERE c.relnamespace = v_ns AND c.relkind = 'r' AND c.relname = ANY(c_business_tables);

        FOR v_owner_rec IN
            SELECT DISTINCT c.relowner, r.rolname AS owner_name
            FROM pg_catalog.pg_class c
            JOIN pg_catalog.pg_roles r ON r.oid = c.relowner
            WHERE c.relnamespace = v_ns AND c.relkind = 'r' AND c.relname = ANY(c_business_tables)
            ORDER BY c.relowner
        LOOP
            v_fn_name := CASE WHEN v_distinct_owners = 1 THEN 'kodex_v24_fence_write'
                              ELSE 'kodex_v24_fence_write_' || v_owner_rec.relowner::text END;
            EXECUTE pg_catalog.format(
                'CREATE FUNCTION %1$s.%2$I() RETURNS TRIGGER LANGUAGE plpgsql SECURITY INVOKER SET search_path = pg_catalog, pg_temp AS %3$L',
                v_q, v_fn_name, v_fence_body
            );
            IF v_owner_rec.owner_name::text IS DISTINCT FROM current_user THEN
                EXECUTE pg_catalog.format('ALTER FUNCTION %1$s.%2$I() OWNER TO %3$I', v_q, v_fn_name, v_owner_rec.owner_name);
            END IF;
            EXECUTE pg_catalog.format('REVOKE ALL PRIVILEGES ON FUNCTION %1$s.%2$I() FROM PUBLIC', v_q, v_fn_name);
            IF NOT pg_catalog.pg_has_role(v_app_oid, v_owner_rec.relowner, 'USAGE') THEN
                EXECUTE pg_catalog.format('REVOKE ALL PRIVILEGES ON FUNCTION %1$s.%2$I() FROM %3$I', v_q, v_fn_name, v_app);
            END IF;
            EXECUTE pg_catalog.format('REVOKE ALL PRIVILEGES ON FUNCTION %1$s.%2$I() FROM %3$I', v_q, v_fn_name, v_r8_owner);
            FOR v_rdr IN
                SELECT r.rolname FROM pg_catalog.pg_roles r
                WHERE r.rolname = 'kodex_sql_ro' OR (v_ro_oid IS NOT NULL AND r.oid = v_ro_oid)
            LOOP
                EXECUTE pg_catalog.format('REVOKE ALL PRIVILEGES ON FUNCTION %1$s.%2$I() FROM %3$I', v_q, v_fn_name, v_rdr);
            END LOOP;

            FOR v_rec IN
                SELECT c.relname FROM pg_catalog.pg_class c
                WHERE c.relnamespace = v_ns AND c.relkind = 'r' AND c.relowner = v_owner_rec.relowner
                  AND c.relname = ANY(c_business_tables)
                ORDER BY c.relname
            LOOP
                EXECUTE pg_catalog.format(
                    'CREATE TRIGGER kodex_v24_fence_write BEFORE INSERT OR UPDATE OR DELETE ON %1$s.%2$I FOR EACH ROW EXECUTE FUNCTION %1$s.%3$I()',
                    v_q, v_rec.relname, v_fn_name
                );
            END LOOP;
        END LOOP;
    END IF;

    -- ------------------------------------------------------------------------
    -- 11. Post-flip L0 verification (runs on both fresh S1 and L0 re-entry)
    -- ------------------------------------------------------------------------
    PERFORM pg_temp.kodex_v24_assert_version33(v_schema, v_ns);

    -- Verify retired objects are completely gone.
    SELECT coalesce(
        (SELECT 'col:' || a.attname FROM pg_catalog.pg_attribute a
         WHERE a.attrelid = v_ag_oid AND NOT a.attisdropped AND a.attname IN ('turn_open', 'catalog_frontier') LIMIT 1),
        (SELECT 'rel:' || c.relname FROM pg_catalog.pg_class c
         WHERE c.relnamespace = v_ns AND c.relname IN (
             'catalog_owner_revision', 'subagent_directory',
             'kodex_v24_dirty', 'kodex_v24_blocker', 'kodex_v24_agent_coverage',
             'idx_agents_turn_open', 'idx_agents_owner_unarchived_updated', 'idx_agents_roots_owner_env_cwd'
         ) LIMIT 1),
        (SELECT 'fn:' || p.proname FROM pg_catalog.pg_proc p
         WHERE p.pronamespace = v_ns AND (
             pg_catalog.starts_with(p.proname, 'kodex_expand_')
             OR p.proname IN (
                 'bump_catalog_owner_revision', 'init_catalog_owner_revision',
                 'record_agent_catalog_change', 'record_agent_catalog_delete',
                 'subagent_head', 'subagent_membership_changed', 'subagent_history_changed'
             )
         ) LIMIT 1),
        (SELECT 'trg:' || t.tgname FROM pg_catalog.pg_trigger t JOIN pg_catalog.pg_class c ON c.oid = t.tgrelid
         WHERE c.relnamespace = v_ns AND NOT t.tgisinternal AND pg_catalog.starts_with(t.tgname, 'kodex_expand_') LIMIT 1)
    ) INTO v_bad_txt;
    IF v_bad_txt IS NOT NULL THEN
        RAISE EXCEPTION 'L0 post-verify failed: retired object "%" still exists in %.', v_bad_txt, v_schema;
    END IF;

    -- Verify 8 new indexes valid/ready/live & target constraints present.
    SELECT count(*)::bigint INTO v_cnt
    FROM pg_catalog.pg_index x JOIN pg_catalog.pg_class i ON i.oid = x.indexrelid
    WHERE i.relnamespace = v_ns AND x.indrelid = v_ag_oid AND i.relname = ANY(c_new_agent_indexes)
      AND x.indisvalid AND x.indisready AND x.indislive;
    IF v_cnt <> 8 THEN
        RAISE EXCEPTION 'L0 post-verify failed: expected 8 valid target agents indexes (found %).', v_cnt;
    END IF;

    IF (SELECT count(*) FROM pg_catalog.pg_constraint k
        WHERE k.conrelid = v_ag_oid AND k.contype = 'c' AND k.convalidated
          AND k.conname IN (
              'agents_turn_status_check', 'agents_durable_phase_check', 'agents_head_commit_index_check',
              'agents_durable_version_check', 'agents_child_count_check', 'agents_root_agent_id_check'
          )) <> 6
       OR NOT EXISTS (
           SELECT 1 FROM pg_catalog.pg_constraint k
           WHERE k.conrelid = v_sc_oid AND k.conname = 'schedules_version_positive' AND k.contype = 'c' AND k.convalidated
       ) THEN
        RAISE EXCEPTION 'L0 post-verify failed: target validated CHECK constraints on agents/schedules incomplete.';
    END IF;

    -- Verify exact require_agent_owner() & RL33 agent_history_position() body SHA-256 and 5-column trigger binding.
    SELECT pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(pg_catalog.replace(p.prosrc, E'\r\n', E'\n'), 'UTF8')), 'hex')
    INTO v_act_sha
    FROM pg_catalog.pg_proc p
    WHERE p.pronamespace = v_ns AND p.proname = 'require_agent_owner' AND p.pronargs = 0;
    IF v_act_sha IS DISTINCT FROM c_req_agent_owner_sha THEN
        RAISE EXCEPTION 'L0 post-verify failed: require_agent_owner() prosrc SHA-256 mismatch (actual=%).', coalesce(v_act_sha, '<missing>');
    END IF;
    SELECT pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(pg_catalog.replace(p.prosrc, E'\r\n', E'\n'), 'UTF8')), 'hex')
    INTO v_act_sha
    FROM pg_catalog.pg_proc p
    WHERE p.pronamespace = v_ns AND p.proname = 'agent_history_position'
      AND pg_catalog.pg_get_function_identity_arguments(p.oid) = 'target integer, through_index bigint';
    IF v_act_sha IS DISTINCT FROM c_pos_target_sha THEN
        RAISE EXCEPTION 'L0 post-verify failed: agent_history_position() prosrc SHA-256 mismatch (actual=%).', coalesce(v_act_sha, '<missing>');
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM pg_catalog.pg_trigger t
        WHERE t.tgrelid = v_ag_oid AND t.tgname = 'agents_require_owner' AND NOT t.tgisinternal
          AND t.tgenabled IN ('O', 'A') AND t.tgtype = 23
          AND (SELECT pg_catalog.array_agg(a.attname::text ORDER BY a.attname COLLATE "C")
               FROM pg_catalog.pg_attribute a WHERE a.attrelid = v_ag_oid AND a.attnum = ANY(t.tgattr))
              = ARRAY['agent_id', 'owner_user_id', 'parent_agent_id', 'root_agent_id', 'tenant_id']::text[]
    ) THEN
        RAISE EXCEPTION 'L0 post-verify failed: agents_require_owner trigger missing or column list mismatch.';
    END IF;

    -- Verify patch CASCADE FK NOT VALID and agent_commits row-shape CHECK (strictly NOT VALID in L0).
    IF NOT EXISTS (
        SELECT 1 FROM pg_catalog.pg_constraint k JOIN pg_catalog.pg_class c ON c.oid = k.conrelid
        WHERE c.relnamespace = v_ns AND c.relname = 'kodex_v24_commit_patch'
          AND k.conname = 'kodex_v24_commit_patch_commit_id_fkey' AND k.contype = 'f'
          AND k.confrelid = v_cm_oid AND k.confdeltype = 'c' AND NOT k.convalidated
    ) THEN
        RAISE EXCEPTION 'L0 post-verify failed: kodex_v24_commit_patch CASCADE FK NOT VALID missing.';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM pg_catalog.pg_constraint k
        WHERE k.conrelid = v_cm_oid AND k.conname = 'kodex_v24_row_shape_check' AND k.contype = 'c'
          AND NOT k.convalidated
          AND pg_catalog.pg_get_constraintdef(k.oid, false) = v_row_shape_validated || ' NOT VALID'
    ) THEN
        RAISE EXCEPTION 'L0 post-verify failed: kodex_v24_row_shape_check missing, already validated (L1), or definition mismatch.';
    END IF;

    -- Verify both R8 schemas, non-updatable barrier views, logical functions, RO owner isolation & revoked physical bypass.
    SELECT max(n.oid) FILTER (WHERE n.nspname = v_app_schema),
           max(n.oid) FILTER (WHERE n.nspname = v_ro_schema)
    INTO v_app_ns, v_ro_ns
    FROM pg_catalog.pg_namespace n
    WHERE n.nspname IN (v_app_schema, v_ro_schema);
    IF v_app_ns IS NULL OR v_ro_ns IS NULL THEN
        RAISE EXCEPTION 'L0 post-verify failed: missing R8 schema(s) (% / %).', v_app_schema, v_ro_schema;
    END IF;
    IF (SELECT count(*) FROM pg_catalog.pg_class c
        WHERE c.relnamespace = v_app_ns AND c.relkind = 'v' AND c.relname IN ('agent_commits', 'agent_timeline_preview_view')
          AND c.reloptions @> ARRAY['security_invoker=true', 'security_barrier=true']::text[]
          AND pg_catalog.pg_relation_is_updatable(c.oid, false) = 0) <> 2
       OR (SELECT count(*) FROM pg_catalog.pg_class c
        WHERE c.relnamespace = v_ro_ns AND c.relkind = 'v' AND c.relname IN ('agent_commits', 'agent_timeline_preview_view')
          AND c.relowner = v_r8_owner_oid
          AND c.reloptions @> ARRAY['security_invoker=false', 'security_barrier=true']::text[]
          AND pg_catalog.pg_relation_is_updatable(c.oid, false) = 0) <> 2 THEN
        RAISE EXCEPTION 'L0 post-verify failed: R8 logical views missing, updatable, wrong owner, or wrong security options.';
    END IF;

    -- Verify positive R8 RO grants survived ownership transfer and zero PUBLIC/grantable/stale-owner ACL leaks (P1-C).
    IF pg_catalog.has_schema_privilege('public', v_ro_ns, 'USAGE,CREATE')
       OR EXISTS (
           SELECT 1 FROM pg_catalog.pg_class c
           WHERE c.relnamespace = v_ro_ns AND c.relkind = 'v'
             AND (
                 pg_catalog.has_table_privilege('public', c.oid, v_all_privs)
                 OR EXISTS (
                     SELECT 1
                     FROM pg_catalog.aclexplode(coalesce(c.relacl, pg_catalog.acldefault('r'::pg_catalog."char", c.relowner))) AS a
                     LEFT JOIN pg_catalog.pg_roles gr ON gr.oid = a.grantee
                     WHERE a.is_grantable
                        OR a.grantee = 0::pg_catalog.oid
                        OR (
                            a.grantee <> v_r8_owner_oid
                            AND NOT (
                                a.privilege_type = 'SELECT'
                                AND (gr.rolname = 'kodex_sql_ro' OR (v_ro_oid IS NOT NULL AND a.grantee = v_ro_oid))
                            )
                        )
                 )
             )
       ) THEN
        RAISE EXCEPTION 'L0 post-verify failed: R8 RO view ACLs contain PUBLIC, grantable, or unauthorized grantee.';
    END IF;
    FOR v_rdr IN
        SELECT r.rolname FROM pg_catalog.pg_roles r
        WHERE r.rolname = 'kodex_sql_ro' OR (v_ro_oid IS NOT NULL AND r.oid = v_ro_oid)
    LOOP
        IF NOT pg_catalog.has_schema_privilege(v_rdr, v_ro_ns, 'USAGE')
           OR NOT pg_catalog.has_table_privilege(v_rdr, (SELECT c.oid FROM pg_catalog.pg_class c WHERE c.relnamespace = v_ro_ns AND c.relname = 'agent_commits'), 'SELECT')
           OR NOT pg_catalog.has_table_privilege(v_rdr, (SELECT c.oid FROM pg_catalog.pg_class c WHERE c.relnamespace = v_ro_ns AND c.relname = 'agent_timeline_preview_view'), 'SELECT')
           OR NOT pg_catalog.has_function_privilege(v_rdr, (SELECT p.oid FROM pg_catalog.pg_proc p WHERE p.pronamespace = v_ro_ns AND p.proname = 'agent_history_position' AND pg_catalog.pg_get_function_identity_arguments(p.oid) = 'target integer, through_index bigint'), 'EXECUTE')
           OR NOT pg_catalog.has_function_privilege(v_rdr, (SELECT p.oid FROM pg_catalog.pg_proc p WHERE p.pronamespace = v_ro_ns AND p.proname = 'agent_history_frontier' AND pg_catalog.pg_get_function_identity_arguments(p.oid) = 'target integer, through_index bigint'), 'EXECUTE') THEN
            RAISE EXCEPTION 'L0 post-verify failed: RO role "%" lacks required R8 logical view/function privilege.', v_rdr;
        END IF;
    END LOOP;

    FOR v_rdr IN
        SELECT 'public'::name
        UNION ALL
        SELECT r.rolname FROM pg_catalog.pg_roles r
        WHERE r.rolname = 'kodex_sql_ro' OR (v_ro_oid IS NOT NULL AND r.oid = v_ro_oid)
    LOOP
        IF pg_catalog.has_table_privilege(v_rdr, v_cm_oid, v_all_privs)
           OR pg_catalog.has_any_column_privilege(v_rdr, v_cm_oid, v_col_privs)
           OR pg_catalog.has_table_privilege(v_rdr, (SELECT c.oid FROM pg_catalog.pg_class c WHERE c.relnamespace = v_ns AND c.relname = 'agent_timeline_preview_view'), v_all_privs)
           OR pg_catalog.has_function_privilege(v_rdr, (SELECT p.oid FROM pg_catalog.pg_proc p WHERE p.pronamespace = v_ns AND p.proname = 'agent_history_position' AND pg_catalog.pg_get_function_identity_arguments(p.oid) = 'target integer, through_index bigint'), 'EXECUTE')
           OR pg_catalog.has_function_privilege(v_rdr, (SELECT p.oid FROM pg_catalog.pg_proc p WHERE p.pronamespace = v_ns AND p.proname = 'agent_history_frontier' AND pg_catalog.pg_get_function_identity_arguments(p.oid) = 'target integer, through_index bigint'), 'EXECUTE') THEN
            RAISE EXCEPTION 'L0 post-verify failed: % retains forbidden physical history/preview/function privilege.', v_rdr;
        END IF;
    END LOOP;

    -- Verify R8 RO dedicated owner holds zero CREATE, zero write, zero role-switching,
    -- and zero excess schema/table/ACL privileges (N2).
    IF pg_catalog.has_schema_privilege(v_r8_owner_oid, v_ns, 'CREATE')
       OR pg_catalog.has_schema_privilege(v_r8_owner_oid, v_app_ns, 'USAGE,CREATE')
       OR pg_catalog.has_schema_privilege(v_r8_owner_oid, v_ro_ns, 'CREATE')
       OR EXISTS (
           SELECT 1
           FROM pg_catalog.pg_namespace n
           CROSS JOIN LATERAL pg_catalog.aclexplode(coalesce(n.nspacl, pg_catalog.acldefault('n'::pg_catalog."char", n.nspowner))) AS a
           WHERE n.oid IN (v_ns, v_app_ns, v_ro_ns)
             AND a.grantee = v_r8_owner_oid
             AND (a.is_grantable OR a.privilege_type = 'CREATE' OR n.oid = v_app_ns)
       )
       OR EXISTS (
           SELECT 1 FROM pg_catalog.pg_class c
           WHERE c.relnamespace = v_ns AND c.relkind IN ('r', 'p', 'v', 'm', 'f')
             AND (
                 pg_catalog.has_table_privilege(v_r8_owner_oid, c.oid, 'INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER,MAINTAIN')
                 OR (c.relname NOT IN ('agents', 'agent_commits', 'kodex_v24_commit_patch')
                     AND (pg_catalog.has_table_privilege(v_r8_owner_oid, c.oid, v_all_privs)
                          OR pg_catalog.has_any_column_privilege(v_r8_owner_oid, c.oid, v_col_privs)))
                 OR EXISTS (
                     SELECT 1
                     FROM pg_catalog.aclexplode(coalesce(c.relacl, pg_catalog.acldefault('r'::pg_catalog."char", c.relowner))) AS a
                     WHERE a.grantee = v_r8_owner_oid AND a.is_grantable
                 )
             )
       )
       OR EXISTS (SELECT 1 FROM pg_catalog.pg_auth_members m WHERE m.member = v_r8_owner_oid) THEN
        RAISE EXCEPTION 'L0 post-verify failed: R8 RO view owner "%" holds excess CREATE, write, ACL, or role-switching privileges.', v_r8_owner;
    END IF;
    IF NOT pg_catalog.pg_has_role(v_app_oid, (SELECT relowner FROM pg_catalog.pg_class WHERE oid = v_cm_oid), 'USAGE') THEN
        IF pg_catalog.has_table_privilege(v_app_oid, (SELECT c.oid FROM pg_catalog.pg_class c WHERE c.relnamespace = v_ns AND c.relname = 'kodex_v24_commit_patch'), 'INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER,MAINTAIN')
           OR NOT pg_catalog.has_table_privilege(v_app_oid, (SELECT c.oid FROM pg_catalog.pg_class c WHERE c.relnamespace = v_ns AND c.relname = 'kodex_v24_commit_patch'), 'SELECT')
           OR pg_catalog.has_table_privilege(v_app_oid, (SELECT c.oid FROM pg_catalog.pg_class c WHERE c.relnamespace = v_ns AND c.relname = 'agent_timeline_preview_view'), v_all_privs)
           OR pg_catalog.has_function_privilege(v_app_oid, (SELECT p.oid FROM pg_catalog.pg_proc p WHERE p.pronamespace = v_ns AND p.proname = 'agent_history_position' AND pg_catalog.pg_get_function_identity_arguments(p.oid) = 'target integer, through_index bigint'), 'EXECUTE')
           OR pg_catalog.has_function_privilege(v_app_oid, (SELECT p.oid FROM pg_catalog.pg_proc p WHERE p.pronamespace = v_ns AND p.proname = 'agent_history_frontier' AND pg_catalog.pg_get_function_identity_arguments(p.oid) = 'target integer, through_index bigint'), 'EXECUTE') THEN
            RAISE EXCEPTION 'L0 post-verify failed: app_role "%" has improper patch or physical bypass privilege.', v_app;
        END IF;
    END IF;

    -- Verify all 34 business tables carry active kodex_v24_fence_write BEFORE ROW I/U/D trigger
    -- bound to exact closed-edge fence function bodies ({0.23.9,0.23.10,0.23.11} -> KD426, {0.24.0} -> allow).
    SELECT count(*)::bigint INTO v_cnt
    FROM pg_catalog.pg_trigger t
    JOIN pg_catalog.pg_class c ON c.oid = t.tgrelid
    JOIN pg_catalog.pg_proc p ON p.oid = t.tgfoid
    JOIN pg_catalog.pg_language l ON l.oid = p.prolang
    WHERE c.relnamespace = v_ns AND c.relkind = 'r' AND c.relname = ANY(c_business_tables)
      AND NOT t.tgisinternal AND t.tgname = 'kodex_v24_fence_write'
      AND t.tgenabled = 'O' AND t.tgtype = 31
      AND p.pronamespace = v_ns AND p.pronargs = 0 AND NOT p.prosecdef
      AND l.lanname = 'plpgsql' AND p.prokind = 'f' AND p.prosqlbody IS NULL
      AND p.proconfig = ARRAY['search_path=pg_catalog, pg_temp']::text[]
      AND pg_catalog.btrim(pg_catalog.regexp_replace(pg_catalog.replace(p.prosrc, E'\r\n', E'\n'), '[[:space:]]+', ' ', 'g'))
          ~ '^DECLARE v_ver TEXT; BEGIN IF session_user = ''(?:[^'']|'''')+'' THEN IF TG_OP = ''DELETE'' THEN RETURN OLD; END IF; RETURN NEW; END IF; v_ver := nullif\(pg_catalog\.current_setting\(''kodex\.app_version'', true\), ''''\); IF v_ver = ANY \(''\{0\.23\.9,0\.23\.10,0\.23\.11\}''::text\[\]\) THEN RAISE EXCEPTION ''Storage handoff required'' USING ERRCODE = ''KD426''; ELSIF v_ver = ANY \(''\{0\.24\.0\}''::text\[\]\) THEN IF TG_OP = ''DELETE'' THEN RETURN OLD; END IF; RETURN NEW; ELSE RAISE EXCEPTION ''Unsupported or missing kodex\.app_version'' USING ERRCODE = ''42501''; END IF; END;$';
    IF v_cnt <> pg_catalog.array_length(c_business_tables, 1) THEN
        RAISE EXCEPTION 'L0 post-verify failed: expected % active closed-edge version-fence triggers (found %).',
            pg_catalog.array_length(c_business_tables, 1), v_cnt;
    END IF;

    IF NOT v_is_l0_reentry THEN
        PERFORM pg_temp.kodex_v24_assert_isolation(v_db);
    END IF;

    EXECUTE pg_catalog.format('SELECT count(*)::bigint FROM %1$s.kodex_v24_commit_patch', v_q) INTO v_patch_rows;
    EXECUTE pg_catalog.format('SELECT count(*)::bigint FROM %1$s.agents', v_q) INTO v_cnt;
    PERFORM pg_catalog.set_config(
        'kodex_v24.s1_summary',
        pg_catalog.jsonb_build_object(
            'state', 'L0',
            'reentry', v_is_l0_reentry,
            'agents_flipped', v_cnt,
            'pending_patch_rows', v_patch_rows,
            'r8_app_schema', v_app_schema,
            'r8_ro_schema', v_ro_schema,
            'r8_ro_owner', v_r8_owner,
            'fence_triggers', pg_catalog.array_length(c_business_tables, 1)
        )::text,
        false
    );
END
$v24_switch_s1$;

COMMIT;

SELECT pg_catalog.current_setting('kodex_v24.operation_id') AS operation_id,
       pg_catalog.current_database() AS database_name,
       pg_catalog.current_setting('kodex_v24.schema') AS target_schema,
       's1_switch_l0_completed_irreversible' AS phase_outcome,
       pg_catalog.current_setting('kodex_v24.s1_summary')::jsonb AS summary_json,
       pg_temp.kodex_v24_release_lock() AS session_lock_released;
