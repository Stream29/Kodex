-- ============================================================================
-- Kodex v0.24.0 Rolling Migration Shared Helper: _capture.sql (PostgreSQL 17)
-- ============================================================================
-- Defines canonical Expand-phase (RMF38 §1 Rules #1, #3, #4) objects, exact
-- trigger function bodies, idempotent installation helpers, and strict catalog/
-- body/ACL verification used across expand.sql, rollback-expand.sql,
-- upgrade.sql (S0), rollback.sql (S0 reverse), and Part 2 scripts.
--
-- Expand-phase objects in <target_schema>:
--   Rule #1 columns (nullable no-default, except cancelling_handoff_pending):
--     - agents: durable_phase text, has_pending_ask bool, root_agent_id int4,
--               head_commit_index int8, durable_version int8, child_count int8,
--               activity_at timestamptz, turn_status text,
--               cancelling_handoff_pending bool NOT NULL DEFAULT false
--     - schedules: version int8
--   Rule #3 isolated permanent private tables (zero sequences, zero cross-table
--     FKs, zero RLS/policies/rules/inheritance/triggers, REVOKE ALL FROM PUBLIC):
--     - kodex_v24_commit_patch    (owner-only during E/S0; S1 adds FK+app SELECT)
--     - kodex_v24_dirty           (app_role INSERT only; zero unique contention)
--     - kodex_v24_agent_coverage  (owner-only; §5 precomputed projection+evidence)
--     - kodex_v24_blocker         (owner-only; §5 conversion/budget blockers)
--     - kodex_v24_progress        (owner-only; singleton E/O cursor & counters)
--   Rule #4 capture triggers (6 independent 1-to-1 BEFORE ROW I/U/D triggers &
--     6 independent 0-arg plpgsql SECURITY INVOKER functions pinning
--     search_path = pg_catalog, pg_temp, fully qualified, zero non-owner EXECUTE):
--     - agents                 -> kodex_expand_agents_dirty
--     - agent_commits          -> kodex_expand_commits_dirty
--     - agent_frozen_outcomes  -> kodex_expand_frozen_dirty
--     - agent_compact_receipts -> kodex_expand_receipts_dirty
--     - pending_events         -> kodex_expand_events_dirty
--     - pg_wakeup_outbox       -> kodex_expand_outbox_dirty
-- ============================================================================

-- Canonical PL/pgSQL body generator for each of the 6 kodex_expand_* capture
-- functions (schema-qualified, zero SELECTs inside triggers, unified source
-- version admission gate + trusted maintenance session_user exception per
-- R2b §3 / P1-04, pure OLD/NEW append into <schema>.kodex_v24_dirty).
CREATE OR REPLACE FUNCTION pg_temp.kodex_v24_expand_fn_body(
    p_schema TEXT,
    p_table TEXT,
    p_maint_user TEXT,
    p_source_vers TEXT[],
    p_op_id TEXT
)
RETURNS TEXT
LANGUAGE plpgsql
IMMUTABLE
SET search_path = pg_catalog, pg_temp
AS $fn$
DECLARE
    v_q TEXT := pg_catalog.quote_ident(p_schema);
    v_gate TEXT := pg_catalog.format($g$
    IF session_user IS DISTINCT FROM %1$L THEN
        v_app_ver := nullif(pg_catalog.current_setting('kodex.app_version', true), '');
        IF v_app_ver IS NULL OR NOT (v_app_ver = ANY (%2$L::text[])) THEN
            RAISE EXCEPTION 'Expand phase rejects non-source writer (operation_id=%%, app_version=%%)',
                %3$L, coalesce(v_app_ver, '<missing>')
                USING ERRCODE = '42501';
        END IF;
    END IF;$g$, p_maint_user, p_source_vers, p_op_id);
BEGIN
    CASE p_table
        WHEN 'agents' THEN
            RETURN pg_catalog.format($b$
DECLARE
    v_app_ver TEXT;
BEGIN%2$s
    IF TG_OP = 'INSERT' THEN
        INSERT INTO %1$s.kodex_v24_dirty (enqueued_at, agent_id, related_agent_id, commit_id, source_table, op, event_kind)
        VALUES (pg_catalog.clock_timestamp(), NEW.agent_id, NEW.parent_agent_id, NULL, 'agents', 'I', 'agent_ins');
        RETURN NEW;
    ELSIF TG_OP = 'UPDATE' THEN
        INSERT INTO %1$s.kodex_v24_dirty (enqueued_at, agent_id, related_agent_id, commit_id, source_table, op, event_kind)
        VALUES (pg_catalog.clock_timestamp(), NEW.agent_id, NEW.parent_agent_id, NULL, 'agents', 'U', 'agent_upd');
        IF OLD.agent_id IS DISTINCT FROM NEW.agent_id OR OLD.parent_agent_id IS DISTINCT FROM NEW.parent_agent_id THEN
            INSERT INTO %1$s.kodex_v24_dirty (enqueued_at, agent_id, related_agent_id, commit_id, source_table, op, event_kind)
            VALUES (pg_catalog.clock_timestamp(), OLD.agent_id, OLD.parent_agent_id, NULL, 'agents', 'U', 'agent_upd_old');
        END IF;
        RETURN NEW;
    ELSE
        INSERT INTO %1$s.kodex_v24_dirty (enqueued_at, agent_id, related_agent_id, commit_id, source_table, op, event_kind)
        VALUES (pg_catalog.clock_timestamp(), OLD.agent_id, OLD.parent_agent_id, NULL, 'agents', 'D', 'agent_del');
        RETURN OLD;
    END IF;
END;
$b$, v_q, v_gate);

        WHEN 'agent_commits' THEN
            RETURN pg_catalog.format($b$
DECLARE
    v_app_ver TEXT;
BEGIN%2$s
    IF TG_OP = 'INSERT' THEN
        INSERT INTO %1$s.kodex_v24_dirty (enqueued_at, agent_id, related_agent_id, commit_id, source_table, op, event_kind)
        VALUES (pg_catalog.clock_timestamp(), NEW.agent_id, NULL, NEW.id, 'agent_commits', 'I', 'commit_ins');
        RETURN NEW;
    ELSIF TG_OP = 'UPDATE' THEN
        INSERT INTO %1$s.kodex_v24_dirty (enqueued_at, agent_id, related_agent_id, commit_id, source_table, op, event_kind)
        VALUES (pg_catalog.clock_timestamp(), NEW.agent_id, NULL, NEW.id, 'agent_commits', 'U', 'commit_upd');
        IF OLD.agent_id IS DISTINCT FROM NEW.agent_id OR OLD.id IS DISTINCT FROM NEW.id THEN
            INSERT INTO %1$s.kodex_v24_dirty (enqueued_at, agent_id, related_agent_id, commit_id, source_table, op, event_kind)
            VALUES (pg_catalog.clock_timestamp(), OLD.agent_id, NULL, OLD.id, 'agent_commits', 'U', 'commit_upd_old');
        END IF;
        RETURN NEW;
    ELSE
        INSERT INTO %1$s.kodex_v24_dirty (enqueued_at, agent_id, related_agent_id, commit_id, source_table, op, event_kind)
        VALUES (pg_catalog.clock_timestamp(), OLD.agent_id, NULL, OLD.id, 'agent_commits', 'D', 'commit_del');
        RETURN OLD;
    END IF;
END;
$b$, v_q, v_gate);

        WHEN 'agent_frozen_outcomes' THEN
            RETURN pg_catalog.format($b$
DECLARE
    v_app_ver TEXT;
BEGIN%2$s
    IF TG_OP = 'INSERT' THEN
        INSERT INTO %1$s.kodex_v24_dirty (enqueued_at, agent_id, related_agent_id, commit_id, source_table, op, event_kind)
        VALUES (pg_catalog.clock_timestamp(), NULL, NULL, NEW.commit_id, 'agent_frozen_outcomes', 'I', 'frozen_ins');
        RETURN NEW;
    ELSIF TG_OP = 'UPDATE' THEN
        INSERT INTO %1$s.kodex_v24_dirty (enqueued_at, agent_id, related_agent_id, commit_id, source_table, op, event_kind)
        VALUES (pg_catalog.clock_timestamp(), NULL, NULL, NEW.commit_id, 'agent_frozen_outcomes', 'U', 'frozen_upd');
        IF OLD.commit_id IS DISTINCT FROM NEW.commit_id THEN
            INSERT INTO %1$s.kodex_v24_dirty (enqueued_at, agent_id, related_agent_id, commit_id, source_table, op, event_kind)
            VALUES (pg_catalog.clock_timestamp(), NULL, NULL, OLD.commit_id, 'agent_frozen_outcomes', 'U', 'frozen_upd_old');
        END IF;
        RETURN NEW;
    ELSE
        INSERT INTO %1$s.kodex_v24_dirty (enqueued_at, agent_id, related_agent_id, commit_id, source_table, op, event_kind)
        VALUES (pg_catalog.clock_timestamp(), NULL, NULL, OLD.commit_id, 'agent_frozen_outcomes', 'D', 'frozen_del');
        RETURN OLD;
    END IF;
END;
$b$, v_q, v_gate);

        WHEN 'agent_compact_receipts' THEN
            RETURN pg_catalog.format($b$
DECLARE
    v_app_ver TEXT;
BEGIN%2$s
    IF TG_OP = 'INSERT' THEN
        INSERT INTO %1$s.kodex_v24_dirty (enqueued_at, agent_id, related_agent_id, commit_id, source_table, op, event_kind)
        VALUES (pg_catalog.clock_timestamp(), NEW.agent_id, NULL, NULL, 'agent_compact_receipts', 'I', 'receipt_ins');
        RETURN NEW;
    ELSIF TG_OP = 'UPDATE' THEN
        INSERT INTO %1$s.kodex_v24_dirty (enqueued_at, agent_id, related_agent_id, commit_id, source_table, op, event_kind)
        VALUES (pg_catalog.clock_timestamp(), NEW.agent_id, NULL, NULL, 'agent_compact_receipts', 'U', 'receipt_upd');
        IF OLD.agent_id IS DISTINCT FROM NEW.agent_id THEN
            INSERT INTO %1$s.kodex_v24_dirty (enqueued_at, agent_id, related_agent_id, commit_id, source_table, op, event_kind)
            VALUES (pg_catalog.clock_timestamp(), OLD.agent_id, NULL, NULL, 'agent_compact_receipts', 'U', 'receipt_upd_old');
        END IF;
        RETURN NEW;
    ELSE
        INSERT INTO %1$s.kodex_v24_dirty (enqueued_at, agent_id, related_agent_id, commit_id, source_table, op, event_kind)
        VALUES (pg_catalog.clock_timestamp(), OLD.agent_id, NULL, NULL, 'agent_compact_receipts', 'D', 'receipt_del');
        RETURN OLD;
    END IF;
END;
$b$, v_q, v_gate);

        WHEN 'pending_events' THEN
            RETURN pg_catalog.format($b$
DECLARE
    v_app_ver TEXT;
    v_ids INTEGER[];
    v_new_rec TEXT;
    v_old_rec TEXT;
    v_op TEXT := pg_catalog.left(TG_OP, 1);
BEGIN%2$s
    v_ids := ARRAY[]::integer[];
    IF TG_OP IN ('INSERT', 'UPDATE') THEN
        IF NEW.listeners IS NOT NULL THEN
            v_ids := v_ids || NEW.listeners;
        END IF;
        v_new_rec := substring(NEW.event_id FROM '^agent:(0|[1-9][0-9]{0,9}):');
        IF v_new_rec IS NOT NULL AND v_new_rec::bigint <= 2147483647 THEN
            v_ids := v_ids || v_new_rec::integer;
        END IF;
    END IF;
    IF TG_OP IN ('UPDATE', 'DELETE') THEN
        IF OLD.listeners IS NOT NULL THEN
            v_ids := v_ids || OLD.listeners;
        END IF;
        v_old_rec := substring(OLD.event_id FROM '^agent:(0|[1-9][0-9]{0,9}):');
        IF v_old_rec IS NOT NULL AND v_old_rec::bigint <= 2147483647 THEN
            v_ids := v_ids || v_old_rec::integer;
        END IF;
    END IF;
    IF coalesce(pg_catalog.array_length(v_ids, 1), 0) > 0 THEN
        INSERT INTO %1$s.kodex_v24_dirty (enqueued_at, agent_id, related_agent_id, commit_id, source_table, op, event_kind)
        SELECT DISTINCT pg_catalog.clock_timestamp(), u.aid, NULL::integer, NULL::bigint, 'pending_events', v_op, 'event_' || pg_catalog.lower(v_op)
        FROM pg_catalog.unnest(v_ids) AS u(aid)
        WHERE u.aid IS NOT NULL AND u.aid >= 0;
    END IF;
    IF TG_OP = 'DELETE' THEN
        RETURN OLD;
    END IF;
    RETURN NEW;
END;
$b$, v_q, v_gate);

        WHEN 'pg_wakeup_outbox' THEN
            RETURN pg_catalog.format($b$
DECLARE
    v_app_ver TEXT;
BEGIN%2$s
    IF TG_OP = 'INSERT' THEN
        INSERT INTO %1$s.kodex_v24_dirty (enqueued_at, agent_id, related_agent_id, commit_id, source_table, op, event_kind)
        VALUES (pg_catalog.clock_timestamp(), NEW.agent_id, NULL, NULL, 'pg_wakeup_outbox', 'I', 'outbox_ins');
        RETURN NEW;
    ELSIF TG_OP = 'UPDATE' THEN
        INSERT INTO %1$s.kodex_v24_dirty (enqueued_at, agent_id, related_agent_id, commit_id, source_table, op, event_kind)
        VALUES (pg_catalog.clock_timestamp(), NEW.agent_id, NULL, NULL, 'pg_wakeup_outbox', 'U', 'outbox_upd');
        IF OLD.agent_id IS DISTINCT FROM NEW.agent_id THEN
            INSERT INTO %1$s.kodex_v24_dirty (enqueued_at, agent_id, related_agent_id, commit_id, source_table, op, event_kind)
            VALUES (pg_catalog.clock_timestamp(), OLD.agent_id, NULL, NULL, 'pg_wakeup_outbox', 'U', 'outbox_upd_old');
        END IF;
        RETURN NEW;
    ELSE
        INSERT INTO %1$s.kodex_v24_dirty (enqueued_at, agent_id, related_agent_id, commit_id, source_table, op, event_kind)
        VALUES (pg_catalog.clock_timestamp(), OLD.agent_id, NULL, NULL, 'pg_wakeup_outbox', 'D', 'outbox_del');
        RETURN OLD;
    END IF;
END;
$b$, v_q, v_gate);

        ELSE
            RAISE EXCEPTION 'Unknown expand capture table "%".', p_table;
    END CASE;
END
$fn$;

-- Strict catalog, body SHA-256, trigger binding, and raw+effective ACL verifier
-- for the installed Expand state (RMF38 §1 Rules #1, #3, #4 + V0240M38 §3).
CREATE OR REPLACE FUNCTION pg_temp.kodex_v24_verify_expand_state(
    p_schema TEXT,
    p_ns OID,
    p_app TEXT,
    p_ro TEXT
)
RETURNS VOID
LANGUAGE plpgsql
SET search_path = pg_catalog, pg_temp
AS $fn$
DECLARE
    v_ag_oid OID;
    v_sc_oid OID;
    v_app_oid OID := (SELECT r.oid FROM pg_catalog.pg_roles r WHERE r.rolname = p_app);
    v_ro_oid OID := (SELECT r.oid FROM pg_catalog.pg_roles r WHERE p_ro IS NOT NULL AND p_ro <> '' AND r.rolname = p_ro);
    v_bad TEXT;
    v_rec RECORD;
    v_fn_oid OID;
    v_fn_owner OID;
    v_tbl_oid OID;
    v_tbl_owner OID;
    v_exp_sha TEXT;
    v_act_sha TEXT;
    v_rdr NAME;
    v_maint_user TEXT := pg_catalog.current_setting('kodex_v24.maint_user');
    v_source_vers TEXT[] := pg_catalog.string_to_array(pg_catalog.current_setting('kodex_v24.source_app_versions'), ',');
    v_op_id TEXT := pg_catalog.current_setting('kodex_v24.operation_id');
    c_all_privs CONSTANT TEXT := 'SELECT,INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER,MAINTAIN';
    c_col_privs CONSTANT TEXT := 'SELECT,INSERT,UPDATE,REFERENCES';
BEGIN
    IF v_source_vers IS DISTINCT FROM ARRAY['0.23.11']::text[] THEN
        RAISE EXCEPTION 'Expand verification failed: source_app_versions must equal exact closed edge set {0.23.11} (got %).', v_source_vers;
    END IF;

    SELECT max(c.oid) FILTER (WHERE c.relname = 'agents'),
           max(c.oid) FILTER (WHERE c.relname = 'schedules')
    INTO v_ag_oid, v_sc_oid
    FROM pg_catalog.pg_class c
    WHERE c.relnamespace = p_ns AND c.relname IN ('agents', 'schedules') AND c.relkind = 'r';

    -- 1. Verify exact Rule #1 added columns on agents (9) & schedules (1).
    SELECT req.col INTO v_bad
    FROM (VALUES
        (v_ag_oid, 'durable_phase', 'text', FALSE, NULL::text),
        (v_ag_oid, 'has_pending_ask', 'bool', FALSE, NULL::text),
        (v_ag_oid, 'root_agent_id', 'int4', FALSE, NULL::text),
        (v_ag_oid, 'head_commit_index', 'int8', FALSE, NULL::text),
        (v_ag_oid, 'durable_version', 'int8', FALSE, NULL::text),
        (v_ag_oid, 'child_count', 'int8', FALSE, NULL::text),
        (v_ag_oid, 'activity_at', 'timestamptz', FALSE, NULL::text),
        (v_ag_oid, 'turn_status', 'text', FALSE, NULL::text),
        (v_ag_oid, 'cancelling_handoff_pending', 'bool', TRUE, 'false'::text),
        (v_sc_oid, 'version', 'int8', FALSE, NULL::text)
    ) AS req(reloid, col, typ, nn, defexpr)
    WHERE NOT EXISTS (
        SELECT 1
        FROM pg_catalog.pg_attribute a
        JOIN pg_catalog.pg_type t ON t.oid = a.atttypid
        LEFT JOIN pg_catalog.pg_attrdef d ON d.adrelid = a.attrelid AND d.adnum = a.attnum
        WHERE a.attrelid = req.reloid AND a.attname = req.col AND a.attnum > 0 AND NOT a.attisdropped
          AND t.typnamespace = 'pg_catalog'::regnamespace AND t.typname = req.typ
          AND a.attnotnull = req.nn AND a.attidentity = '' AND a.attgenerated = '' AND a.attinhcount = 0
          AND a.atthasdef = (req.defexpr IS NOT NULL)
          AND (req.defexpr IS NULL OR pg_catalog.pg_get_expr(d.adbin, d.adrelid, false) = req.defexpr)
    )
    LIMIT 1;
    IF v_bad IS NOT NULL THEN
        RAISE EXCEPTION 'Expand verification failed: missing or invalid Rule #1 column "%".', v_bad;
    END IF;

    -- 2. Verify all 5 Rule #3 isolated permanent private tables & zero forbidden metadata/ACLs.
    FOR v_rec IN
        SELECT * FROM (VALUES
            ('kodex_v24_commit_patch', FALSE),
            ('kodex_v24_dirty', TRUE),
            ('kodex_v24_agent_coverage', FALSE),
            ('kodex_v24_blocker', FALSE),
            ('kodex_v24_progress', FALSE)
        ) AS t(tbl, app_insert)
    LOOP
        SELECT c.oid, c.relowner INTO v_tbl_oid, v_tbl_owner
        FROM pg_catalog.pg_class c
        WHERE c.relnamespace = p_ns AND c.relname = v_rec.tbl
          AND c.relkind = 'r' AND c.relpersistence = 'p'
          AND NOT c.relrowsecurity AND NOT c.relforcerowsecurity;
        IF v_tbl_oid IS NULL THEN
            RAISE EXCEPTION 'Expand verification failed: missing private table %.%.', p_schema, v_rec.tbl;
        END IF;

        IF v_rec.tbl = 'kodex_v24_commit_patch' AND NOT EXISTS (
            SELECT 1
            FROM pg_catalog.pg_attribute a
            JOIN pg_catalog.pg_type t ON t.oid = a.atttypid
            WHERE a.attrelid = v_tbl_oid AND a.attname = 'source_revert_clock'
              AND a.attnum > 0 AND NOT a.attisdropped AND a.attnotnull
              AND t.typnamespace = 'pg_catalog'::regnamespace AND t.typname = 'int8'
        ) THEN
            RAISE EXCEPTION 'Expand verification failed: %.kodex_v24_commit_patch missing NOT NULL source_revert_clock bigint column.', p_schema;
        END IF;

        IF EXISTS (SELECT 1 FROM pg_catalog.pg_inherits i WHERE i.inhrelid = v_tbl_oid OR i.inhparent = v_tbl_oid)
           OR EXISTS (SELECT 1 FROM pg_catalog.pg_policy p WHERE p.polrelid = v_tbl_oid)
           OR EXISTS (SELECT 1 FROM pg_catalog.pg_rewrite r WHERE r.ev_class = v_tbl_oid)
           OR EXISTS (SELECT 1 FROM pg_catalog.pg_trigger t WHERE t.tgrelid = v_tbl_oid AND NOT t.tgisinternal)
           OR EXISTS (SELECT 1 FROM pg_catalog.pg_constraint k WHERE (k.conrelid = v_tbl_oid OR k.confrelid = v_tbl_oid) AND k.contype = 'f')
           OR EXISTS (
               SELECT 1 FROM pg_catalog.pg_depend d
               JOIN pg_catalog.pg_class s ON s.oid = d.objid AND s.relkind = 'S'
               WHERE d.classid = 'pg_catalog.pg_class'::regclass
                 AND d.refclassid = 'pg_catalog.pg_class'::regclass
                 AND d.refobjid = v_tbl_oid
           ) THEN
            RAISE EXCEPTION 'Expand verification failed: forbidden inheritance/RLS/rule/trigger/FK/sequence on %.%.', p_schema, v_rec.tbl;
        END IF;

        -- PUBLIC & reader roles must have zero privileges.
        FOR v_rdr IN
            SELECT 'public'::name
            UNION ALL
            SELECT r.rolname FROM pg_catalog.pg_roles r
            WHERE r.rolname = 'kodex_sql_ro' OR (v_ro_oid IS NOT NULL AND r.oid = v_ro_oid)
        LOOP
            IF pg_catalog.has_table_privilege(v_rdr, v_tbl_oid, c_all_privs)
               OR pg_catalog.has_any_column_privilege(v_rdr, v_tbl_oid, c_col_privs) THEN
                RAISE EXCEPTION 'Expand verification failed: % holds forbidden privilege on %.%.', v_rdr, p_schema, v_rec.tbl;
            END IF;
        END LOOP;

        -- Non-owner app_role privileges: ONLY INSERT on kodex_v24_dirty, zero on all other 4 private tables.
        IF NOT pg_catalog.pg_has_role(v_app_oid, v_tbl_owner, 'USAGE') THEN
            IF v_rec.app_insert THEN
                IF NOT pg_catalog.has_table_privilege(v_app_oid, v_tbl_oid, 'INSERT') THEN
                    RAISE EXCEPTION 'Expand verification failed: app_role "%" lacks INSERT on %.%.', p_app, p_schema, v_rec.tbl;
                END IF;
                IF pg_catalog.has_table_privilege(v_app_oid, v_tbl_oid, 'SELECT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER,MAINTAIN') THEN
                    RAISE EXCEPTION 'Expand verification failed: app_role "%" holds excess privilege on %.%.', p_app, p_schema, v_rec.tbl;
                END IF;
            ELSE
                IF pg_catalog.has_table_privilege(v_app_oid, v_tbl_oid, c_all_privs)
                   OR pg_catalog.has_any_column_privilege(v_app_oid, v_tbl_oid, c_col_privs) THEN
                    RAISE EXCEPTION 'Expand verification failed: non-owner app_role "%" holds privilege on owner-only table %.%.', p_app, p_schema, v_rec.tbl;
                END IF;
            END IF;
        END IF;

        -- Raw ACL closure check (zero PUBLIC, zero WITH GRANT OPTION, zero unauthorized grantees).
        SELECT coalesce(r.rolname, a.grantee::text) || ':' || a.privilege_type
        INTO v_bad
        FROM pg_catalog.pg_class c
        CROSS JOIN LATERAL pg_catalog.aclexplode(coalesce(c.relacl, pg_catalog.acldefault('r'::pg_catalog."char", c.relowner))) AS a
        LEFT JOIN pg_catalog.pg_roles r ON r.oid = a.grantee
        WHERE c.oid = v_tbl_oid
          AND (
              a.is_grantable OR a.grantee = 0::pg_catalog.oid
              OR (
                  NOT pg_catalog.pg_has_role(a.grantee, c.relowner, 'USAGE')
                  AND NOT (v_rec.app_insert AND a.grantee = v_app_oid AND a.privilege_type = 'INSERT')
              )
          )
        LIMIT 1;
        IF v_bad IS NOT NULL THEN
            RAISE EXCEPTION 'Expand verification failed: raw ACL violation "%" on %.%.', v_bad, p_schema, v_rec.tbl;
        END IF;
    END LOOP;

    -- 3. Verify exact 6 Rule #4 kodex_expand_* triggers + 6 independent functions (exact prosrc SHA-256 & ACLs).
    IF (SELECT count(*) FROM pg_catalog.pg_proc p WHERE p.pronamespace = p_ns AND pg_catalog.starts_with(p.proname, 'kodex_expand_')) <> 6 THEN
        RAISE EXCEPTION 'Expand verification failed: expected exactly 6 kodex_expand_* functions in %.', p_schema;
    END IF;
    IF (
        SELECT count(*) FROM pg_catalog.pg_trigger t
        JOIN pg_catalog.pg_class c ON c.oid = t.tgrelid
        WHERE c.relnamespace = p_ns AND NOT t.tgisinternal AND pg_catalog.starts_with(t.tgname, 'kodex_expand_')
    ) <> 6 THEN
        RAISE EXCEPTION 'Expand verification failed: expected exactly 6 kodex_expand_* triggers in %.', p_schema;
    END IF;

    FOR v_rec IN
        SELECT * FROM (VALUES
            ('agents', 'kodex_expand_agents_dirty'),
            ('agent_commits', 'kodex_expand_commits_dirty'),
            ('agent_frozen_outcomes', 'kodex_expand_frozen_dirty'),
            ('agent_compact_receipts', 'kodex_expand_receipts_dirty'),
            ('pending_events', 'kodex_expand_events_dirty'),
            ('pg_wakeup_outbox', 'kodex_expand_outbox_dirty')
        ) AS s(tbl, nm)
    LOOP
        SELECT c.oid, c.relowner INTO STRICT v_tbl_oid, v_tbl_owner
        FROM pg_catalog.pg_class c
        WHERE c.relnamespace = p_ns AND c.relname = v_rec.tbl AND c.relkind = 'r';

        SELECT p.oid, p.proowner,
               pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(pg_catalog.replace(p.prosrc, E'\r\n', E'\n'), 'UTF8')), 'hex')
        INTO v_fn_oid, v_fn_owner, v_act_sha
        FROM pg_catalog.pg_proc p
        JOIN pg_catalog.pg_language l ON l.oid = p.prolang
        WHERE p.pronamespace = p_ns AND p.proname = v_rec.nm
          AND p.pronargs = 0 AND p.prokind = 'f' AND l.lanname = 'plpgsql'
          AND p.prorettype = 'pg_catalog.trigger'::pg_catalog.regtype AND NOT p.proretset
          AND NOT p.prosecdef AND p.prosqlbody IS NULL
          AND p.proconfig = ARRAY['search_path=pg_catalog, pg_temp']::text[];
        IF v_fn_oid IS NULL THEN
            RAISE EXCEPTION 'Expand verification failed: missing or misconfigured function %.%().', p_schema, v_rec.nm;
        END IF;
        IF v_fn_owner IS DISTINCT FROM v_tbl_owner THEN
            RAISE EXCEPTION 'Expand verification failed: function %.% owner differs from %.% owner.', p_schema, v_rec.nm, p_schema, v_rec.tbl;
        END IF;

        v_exp_sha := pg_catalog.encode(
            pg_catalog.sha256(pg_catalog.convert_to(
                pg_catalog.replace(
                    pg_temp.kodex_v24_expand_fn_body(p_schema, v_rec.tbl, v_maint_user, v_source_vers, v_op_id),
                    E'\r\n', E'\n'
                ),
                'UTF8'
            )),
            'hex'
        );
        IF v_act_sha IS DISTINCT FROM v_exp_sha THEN
            RAISE EXCEPTION 'Expand verification failed: %.%() prosrc SHA-256 mismatch (expected=%, actual=%).',
                p_schema, v_rec.nm, v_exp_sha, v_act_sha;
        END IF;

        -- Function ACLs: zero PUBLIC, zero WITH GRANT OPTION, zero non-owner EXECUTE.
        IF pg_catalog.has_function_privilege('public', v_fn_oid, 'EXECUTE') THEN
            RAISE EXCEPTION 'Expand verification failed: PUBLIC retains EXECUTE on %.%().', p_schema, v_rec.nm;
        END IF;
        IF NOT pg_catalog.pg_has_role(v_app_oid, v_fn_owner, 'USAGE')
           AND pg_catalog.has_function_privilege(v_app_oid, v_fn_oid, 'EXECUTE') THEN
            RAISE EXCEPTION 'Expand verification failed: non-owner app_role "%" retains EXECUTE on %.%().', p_app, p_schema, v_rec.nm;
        END IF;
        SELECT coalesce(r.rolname, a.grantee::text) || ':' || a.privilege_type INTO v_bad
        FROM pg_catalog.pg_proc p
        CROSS JOIN LATERAL pg_catalog.aclexplode(coalesce(p.proacl, pg_catalog.acldefault('f'::pg_catalog."char", p.proowner))) AS a
        LEFT JOIN pg_catalog.pg_roles r ON r.oid = a.grantee
        WHERE p.oid = v_fn_oid
          AND (a.is_grantable OR a.grantee = 0::pg_catalog.oid OR NOT pg_catalog.pg_has_role(a.grantee, p.proowner, 'USAGE'))
        LIMIT 1;
        IF v_bad IS NOT NULL THEN
            RAISE EXCEPTION 'Expand verification failed: raw function ACL violation "%" on %.%().', v_bad, p_schema, v_rec.nm;
        END IF;

        -- Exact 1-to-1 BEFORE ROW I/U/D (tgtype=31), enabled='O', no args/cols/WHEN/transition/defer.
        IF NOT EXISTS (
            SELECT 1 FROM pg_catalog.pg_trigger t
            WHERE t.tgrelid = v_tbl_oid AND t.tgname = v_rec.nm
              AND NOT t.tgisinternal AND t.tgconstraint = 0
              AND NOT t.tgdeferrable AND NOT t.tginitdeferred
              AND t.tgenabled = 'O' AND t.tgtype = 31 AND t.tgfoid = v_fn_oid
              AND t.tgnargs = 0 AND coalesce(pg_catalog.cardinality(t.tgattr::int2[]), 0) = 0
              AND t.tgqual IS NULL AND t.tgoldtable IS NULL AND t.tgnewtable IS NULL
        ) THEN
            RAISE EXCEPTION 'Expand verification failed: trigger %.% missing or violates RMF38 §1.4 binding.', v_rec.tbl, v_rec.nm;
        END IF;
    END LOOP;
END
$fn$;

-- Canonical PL/pgSQL body generator for the 2 S0 SECURITY DEFINER projection
-- lane initializers (matches kodex-fresh-projection.sql verbatim). Shared by
-- upgrade.sql (installer) and kodex_v24_verify_s0_complete (exact body SHA-256).
CREATE OR REPLACE FUNCTION pg_temp.kodex_v24_s0_init_fn_body(
    p_schema TEXT,
    p_which TEXT
)
RETURNS TEXT
LANGUAGE plpgsql
IMMUTABLE
SET search_path = pg_catalog, pg_temp
AS $fn$
BEGIN
    IF p_which = 'tenant' THEN
        RETURN pg_catalog.format($b$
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
        $b$, p_schema);
    ELSIF p_which = 'user' THEN
        RETURN pg_catalog.format($b$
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
        $b$, p_schema);
    ELSE
        RAISE EXCEPTION 'Unknown S0 initializer selector "%".', coalesce(p_which, '<null>');
    END IF;
END
$fn$;

-- Strict verifier for complete S0 objects, exact fresh-contract definitions
-- (columns/types/nullability/defaults/collations, closed constraint counts,
-- PK/FK/CHECK definitions, index keys/opclasses/collations, initializer body
-- SHA-256 & attributes, trigger properties, ownership, raw table+function ACLs),
-- zero watermarks, empty K & projection_change, and exact 1+8*N lane bijection.
-- Shared by upgrade.sql (S0), rollback.sql (S0 reverse, P2-02), and switch.sql (S1).
CREATE OR REPLACE FUNCTION pg_temp.kodex_v24_verify_s0_complete(
    p_schema TEXT,
    p_ns OID,
    p_app TEXT,
    p_ro TEXT
)
RETURNS JSONB
LANGUAGE plpgsql
SET search_path = pg_catalog, pg_temp
AS $fn$
DECLARE
    v_q TEXT := pg_catalog.quote_ident(p_schema);
    v_app_oid OID := (SELECT r.oid FROM pg_catalog.pg_roles r WHERE r.rolname = p_app);
    v_ro_oid OID := (SELECT r.oid FROM pg_catalog.pg_roles r WHERE p_ro IS NOT NULL AND p_ro <> '' AND r.rolname = p_ro);
    v_core_owner OID;
    v_ten_oid OID;
    v_usr_oid OID;
    v_ag_oid OID;
    v_k_oid OID;
    v_k_owner OID;
    v_ln_oid OID;
    v_ln_owner OID;
    v_cg_oid OID;
    v_cg_owner OID;
    v_it_oid OID;
    v_it_owner OID;
    v_it_sha TEXT;
    v_iu_oid OID;
    v_iu_owner OID;
    v_iu_sha TEXT;
    v_exp_it_sha TEXT := pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(pg_catalog.replace(pg_temp.kodex_v24_s0_init_fn_body(p_schema, 'tenant'), E'\r\n', E'\n'), 'UTF8')), 'hex');
    v_exp_iu_sha TEXT := pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(pg_catalog.replace(pg_temp.kodex_v24_s0_init_fn_body(p_schema, 'user'), E'\r\n', E'\n'), 'UTF8')), 'hex');
    v_rdr NAME;
    v_tc BIGINT;
    v_uc BIGINT;
    v_lc BIGINT;
    v_cc BIGINT;
    v_kc BIGINT;
    v_nz BIGINT;
    v_miss_lanes BIGINT;
    v_bad TEXT;
    c_all_privs CONSTANT TEXT := 'SELECT,INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER,MAINTAIN';
    c_col_privs CONSTANT TEXT := 'SELECT,INSERT,UPDATE,REFERENCES';
BEGIN
    SELECT c.relowner INTO STRICT v_core_owner
    FROM pg_catalog.pg_class c
    WHERE c.relnamespace = p_ns AND c.relname = 'tenants' AND c.relkind = 'r';

    SELECT
        max(c.oid) FILTER (WHERE c.relname = 'tenants' AND c.relkind = 'r'),
        max(c.oid) FILTER (WHERE c.relname = 'users' AND c.relkind = 'r'),
        max(c.oid) FILTER (WHERE c.relname = 'agents' AND c.relkind = 'r'),
        max(c.oid) FILTER (WHERE c.relname = 'agent_acp_session_cursors' AND c.relkind = 'r' AND c.relpersistence = 'p' AND NOT c.relrowsecurity AND NOT c.relforcerowsecurity),
        max(c.relowner) FILTER (WHERE c.relname = 'agent_acp_session_cursors'),
        max(c.oid) FILTER (WHERE c.relname = 'projection_lane' AND c.relkind = 'r' AND c.relpersistence = 'p' AND NOT c.relrowsecurity AND NOT c.relforcerowsecurity),
        max(c.relowner) FILTER (WHERE c.relname = 'projection_lane'),
        max(c.oid) FILTER (WHERE c.relname = 'projection_change' AND c.relkind = 'r' AND c.relpersistence = 'p' AND NOT c.relrowsecurity AND NOT c.relforcerowsecurity),
        max(c.relowner) FILTER (WHERE c.relname = 'projection_change')
    INTO v_ten_oid, v_usr_oid, v_ag_oid, v_k_oid, v_k_owner, v_ln_oid, v_ln_owner, v_cg_oid, v_cg_owner
    FROM pg_catalog.pg_class c
    WHERE c.relnamespace = p_ns
      AND c.relname IN ('tenants', 'users', 'agents', 'agent_acp_session_cursors', 'projection_lane', 'projection_change');

    -- Reject any overloaded initializer functions.
    IF (SELECT count(*) FROM pg_catalog.pg_proc p
        WHERE p.pronamespace = p_ns AND p.proname IN ('init_tenant_projection_lane', 'init_user_projection_lanes')) <> 2 THEN
        RAISE EXCEPTION 'S0 verification failed: expected exact 2 projection initializer functions in %.', p_schema;
    END IF;

    SELECT max(p.oid) FILTER (WHERE p.proname = 'init_tenant_projection_lane'),
           max(p.proowner) FILTER (WHERE p.proname = 'init_tenant_projection_lane'),
           max(pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(pg_catalog.replace(p.prosrc, E'\r\n', E'\n'), 'UTF8')), 'hex'))
               FILTER (WHERE p.proname = 'init_tenant_projection_lane'),
           max(p.oid) FILTER (WHERE p.proname = 'init_user_projection_lanes'),
           max(p.proowner) FILTER (WHERE p.proname = 'init_user_projection_lanes'),
           max(pg_catalog.encode(pg_catalog.sha256(pg_catalog.convert_to(pg_catalog.replace(p.prosrc, E'\r\n', E'\n'), 'UTF8')), 'hex'))
               FILTER (WHERE p.proname = 'init_user_projection_lanes')
    INTO v_it_oid, v_it_owner, v_it_sha, v_iu_oid, v_iu_owner, v_iu_sha
    FROM pg_catalog.pg_proc p
    JOIN pg_catalog.pg_language l ON l.oid = p.prolang
    WHERE p.pronamespace = p_ns AND p.proname IN ('init_tenant_projection_lane', 'init_user_projection_lanes')
      AND p.pronargs = 0 AND l.lanname = 'plpgsql' AND p.prokind = 'f' AND p.prosecdef
      AND p.provolatile = 'v' AND p.proparallel = 'u' AND NOT p.proleakproof AND NOT p.proisstrict
      AND p.prorettype = 'pg_catalog.trigger'::pg_catalog.regtype AND NOT p.proretset AND p.prosqlbody IS NULL
      AND p.proconfig = ARRAY['search_path=pg_catalog, ' || v_q || ', pg_temp']::text[];

    IF v_ten_oid IS NULL OR v_usr_oid IS NULL OR v_ag_oid IS NULL
       OR v_k_oid IS NULL OR v_ln_oid IS NULL OR v_cg_oid IS NULL OR v_it_oid IS NULL OR v_iu_oid IS NULL THEN
        RAISE EXCEPTION 'S0 verification failed: missing K/projection table or SECURITY DEFINER initializer in %.', p_schema;
    END IF;
    IF v_it_sha IS DISTINCT FROM v_exp_it_sha OR v_iu_sha IS DISTINCT FROM v_exp_iu_sha THEN
        RAISE EXCEPTION 'S0 verification failed: projection initializer function body SHA-256 drift (tenant=%, user=%).',
            coalesce(v_it_sha, '<null>'), coalesce(v_iu_sha, '<null>');
    END IF;
    IF v_k_owner IS DISTINCT FROM v_core_owner OR v_ln_owner IS DISTINCT FROM v_core_owner
       OR v_cg_owner IS DISTINCT FROM v_core_owner OR v_it_owner IS DISTINCT FROM v_core_owner
       OR v_iu_owner IS DISTINCT FROM v_core_owner THEN
        RAISE EXCEPTION 'S0 verification failed: ownership mismatch across S0 tables/functions in %.', p_schema;
    END IF;

    -- Forbid inheritance, RLS policies, rules, triggers, or column ACLs on the 3 S0 tables.
    IF EXISTS (SELECT 1 FROM pg_catalog.pg_inherits i WHERE i.inhrelid IN (v_k_oid, v_ln_oid, v_cg_oid) OR i.inhparent IN (v_k_oid, v_ln_oid, v_cg_oid))
       OR EXISTS (SELECT 1 FROM pg_catalog.pg_policy p WHERE p.polrelid IN (v_k_oid, v_ln_oid, v_cg_oid))
       OR EXISTS (SELECT 1 FROM pg_catalog.pg_rewrite r WHERE r.ev_class IN (v_k_oid, v_ln_oid, v_cg_oid))
       OR EXISTS (SELECT 1 FROM pg_catalog.pg_trigger t WHERE t.tgrelid IN (v_k_oid, v_ln_oid, v_cg_oid) AND NOT t.tgisinternal)
       OR EXISTS (SELECT 1 FROM pg_catalog.pg_attribute a WHERE a.attrelid IN (v_k_oid, v_ln_oid, v_cg_oid) AND a.attnum > 0 AND NOT a.attisdropped AND a.attacl IS NOT NULL) THEN
        RAISE EXCEPTION 'S0 verification failed: forbidden inheritance/RLS/rule/trigger/column-ACL on S0 tables in %.', p_schema;
    END IF;

    -- 1. Verify exact column layout (name, catalog type, typmod=-1, not-null, default, collation, no identity/generated).
    IF (SELECT count(*) FROM pg_catalog.pg_attribute a WHERE a.attrelid = v_k_oid AND a.attnum > 0 AND NOT a.attisdropped) <> 7
       OR (SELECT count(*) FROM pg_catalog.pg_attribute a WHERE a.attrelid = v_ln_oid AND a.attnum > 0 AND NOT a.attisdropped) <> 7
       OR (SELECT count(*) FROM pg_catalog.pg_attribute a WHERE a.attrelid = v_cg_oid AND a.attnum > 0 AND NOT a.attisdropped) <> 5 THEN
        RAISE EXCEPTION 'S0 verification failed: S0 table column count mismatch in %.', p_schema;
    END IF;
    SELECT req.tbl || '.' || req.col INTO v_bad
    FROM (VALUES
        (v_k_oid,  'agent_acp_session_cursors', 1, 'agent_id',             'int4',        TRUE,  NULL::text, ''::text),
        (v_k_oid,  'agent_acp_session_cursors', 2, 'client_config_id',     'text',        TRUE,  NULL::text, 'default'::text),
        (v_k_oid,  'agent_acp_session_cursors', 3, 'cwd_environment',      'text',        TRUE,  NULL::text, 'default'::text),
        (v_k_oid,  'agent_acp_session_cursors', 4, 'cwd_path',             'text',        TRUE,  NULL::text, 'default'::text),
        (v_k_oid,  'agent_acp_session_cursors', 5, 'external_session_id',  'text',        TRUE,  NULL::text, 'default'::text),
        (v_k_oid,  'agent_acp_session_cursors', 6, 'through_commit_index', 'int8',        TRUE,  NULL::text, ''::text),
        (v_k_oid,  'agent_acp_session_cursors', 7, 'through_part_index',   'int4',        TRUE,  NULL::text, ''::text),
        (v_ln_oid, 'projection_lane',           1, 'scope',                'text',        TRUE,  NULL::text, 'C'::text),
        (v_ln_oid, 'projection_lane',           2, 'lane',                 'int2',        TRUE,  NULL::text, ''::text),
        (v_ln_oid, 'projection_lane',           3, 'scope_kind',           'text',        TRUE,  NULL::text, 'default'::text),
        (v_ln_oid, 'projection_lane',           4, 'tenant_id',            'text',        TRUE,  NULL::text, 'default'::text),
        (v_ln_oid, 'projection_lane',           5, 'owner_user_id',        'text',        FALSE, NULL::text, 'default'::text),
        (v_ln_oid, 'projection_lane',           6, 'tail',                 'int8',        TRUE,  '0'::text,  ''::text),
        (v_ln_oid, 'projection_lane',           7, 'retained_from',        'int8',        TRUE,  '0'::text,  ''::text),
        (v_cg_oid, 'projection_change',         1, 'scope',                'text',        TRUE,  NULL::text, 'C'::text),
        (v_cg_oid, 'projection_change',         2, 'lane',                 'int2',        TRUE,  NULL::text, ''::text),
        (v_cg_oid, 'projection_change',         3, 'position',             'int8',        TRUE,  NULL::text, ''::text),
        (v_cg_oid, 'projection_change',         4, 'change_set',           'text',        TRUE,  NULL::text, 'default'::text),
        (v_cg_oid, 'projection_change',         5, 'committed_at',         'timestamptz', TRUE,  'now()'::text, ''::text)
    ) AS req(reloid, tbl, ord, col, typ, nn, defexpr, coll)
    WHERE NOT EXISTS (
        SELECT 1
        FROM pg_catalog.pg_attribute a
        JOIN pg_catalog.pg_type t ON t.oid = a.atttypid
        LEFT JOIN pg_catalog.pg_attrdef d ON d.adrelid = a.attrelid AND d.adnum = a.attnum
        LEFT JOIN pg_catalog.pg_collation co ON co.oid = a.attcollation
        WHERE a.attrelid = req.reloid AND a.attnum = req.ord AND NOT a.attisdropped
          AND a.attname = req.col
          AND t.typnamespace = 'pg_catalog'::regnamespace AND t.typname = req.typ
          AND a.atttypmod = -1 AND a.attndims = 0
          AND a.attnotnull = req.nn AND a.attidentity = '' AND a.attgenerated = '' AND a.attinhcount = 0
          AND a.atthasdef = (req.defexpr IS NOT NULL)
          AND (req.defexpr IS NULL OR pg_catalog.pg_get_expr(d.adbin, d.adrelid, false) = req.defexpr)
          AND (
              (req.coll = '' AND a.attcollation = 0::pg_catalog.oid)
              OR (req.coll <> '' AND co.collnamespace = 'pg_catalog'::regnamespace AND co.collname = req.coll)
          )
    )
    LIMIT 1;
    IF v_bad IS NOT NULL THEN
        RAISE EXCEPTION 'S0 verification failed: column definition mismatch on % in %.', v_bad, p_schema;
    END IF;

    -- 2. Verify exact closed constraint counts (p/f/c and zero u/x/t) on all 3 tables.
    IF (SELECT count(*) FROM pg_catalog.pg_constraint k WHERE k.conrelid = v_k_oid) <> 8
       OR (SELECT count(*) FROM pg_catalog.pg_constraint k WHERE k.conrelid = v_k_oid AND k.contype = 'p') <> 1
       OR (SELECT count(*) FROM pg_catalog.pg_constraint k WHERE k.conrelid = v_k_oid AND k.contype = 'f') <> 1
       OR (SELECT count(*) FROM pg_catalog.pg_constraint k WHERE k.conrelid = v_k_oid AND k.contype = 'c') <> 6
       OR (SELECT count(*) FROM pg_catalog.pg_constraint k WHERE k.conrelid = v_ln_oid) <> 6
       OR (SELECT count(*) FROM pg_catalog.pg_constraint k WHERE k.conrelid = v_ln_oid AND k.contype = 'p') <> 1
       OR (SELECT count(*) FROM pg_catalog.pg_constraint k WHERE k.conrelid = v_ln_oid AND k.contype = 'f') <> 2
       OR (SELECT count(*) FROM pg_catalog.pg_constraint k WHERE k.conrelid = v_ln_oid AND k.contype = 'c') <> 3
       OR (SELECT count(*) FROM pg_catalog.pg_constraint k WHERE k.conrelid = v_cg_oid) <> 4
       OR (SELECT count(*) FROM pg_catalog.pg_constraint k WHERE k.conrelid = v_cg_oid AND k.contype = 'p') <> 1
       OR (SELECT count(*) FROM pg_catalog.pg_constraint k WHERE k.conrelid = v_cg_oid AND k.contype = 'f') <> 1
       OR (SELECT count(*) FROM pg_catalog.pg_constraint k WHERE k.conrelid = v_cg_oid AND k.contype = 'c') <> 2 THEN
        RAISE EXCEPTION 'S0 verification failed: closed constraint counts mismatch on S0 tables in %.', p_schema;
    END IF;

    -- 3. Verify exact PK constraints (name, validated, non-deferrable, exact ordered key columns).
    SELECT req.cname INTO v_bad
    FROM (VALUES
        (v_k_oid,  'agent_acp_session_cursors_pkey', ARRAY['agent_id']::text[]),
        (v_ln_oid, 'projection_lane_pkey',           ARRAY['scope','lane']::text[]),
        (v_cg_oid, 'projection_change_pkey',         ARRAY['scope','lane','position']::text[])
    ) AS req(reloid, cname, cols)
    WHERE NOT EXISTS (
        SELECT 1 FROM pg_catalog.pg_constraint k
        WHERE k.conrelid = req.reloid AND k.conname = req.cname AND k.contype = 'p'
          AND k.convalidated AND NOT k.condeferrable AND NOT k.condeferred
          AND (
              SELECT pg_catalog.array_agg(a.attname::text ORDER BY u.ord)
              FROM pg_catalog.unnest(k.conkey) WITH ORDINALITY AS u(attnum, ord)
              JOIN pg_catalog.pg_attribute a ON a.attrelid = k.conrelid AND a.attnum = u.attnum
          ) = req.cols
    )
    LIMIT 1;
    IF v_bad IS NOT NULL THEN
        RAISE EXCEPTION 'S0 verification failed: PK constraint "%" missing or drifted in %.', v_bad, p_schema;
    END IF;

    -- 4. Verify exact FK constraints (name, target table, local/referenced columns, ON DELETE CASCADE, NO ACTION update, MATCH SIMPLE).
    SELECT req.cname INTO v_bad
    FROM (VALUES
        (v_k_oid,  'agent_acp_session_cursors_agent_id_fkey', v_ag_oid,  ARRAY['agent_id']::text[],                ARRAY['agent_id']::text[]),
        (v_ln_oid, 'projection_lane_tenant_fkey',             v_ten_oid, ARRAY['tenant_id']::text[],               ARRAY['tenant_id']::text[]),
        (v_ln_oid, 'projection_lane_owner_fkey',              v_usr_oid, ARRAY['owner_user_id','tenant_id']::text[], ARRAY['user_id','tenant_id']::text[]),
        (v_cg_oid, 'projection_change_lane_fkey',             v_ln_oid,  ARRAY['scope','lane']::text[],            ARRAY['scope','lane']::text[])
    ) AS req(reloid, cname, refoid, lcols, rcols)
    WHERE NOT EXISTS (
        SELECT 1 FROM pg_catalog.pg_constraint k
        WHERE k.conrelid = req.reloid AND k.conname = req.cname AND k.contype = 'f'
          AND k.convalidated AND NOT k.condeferrable AND NOT k.condeferred
          AND k.confrelid = req.refoid AND k.confupdtype = 'a' AND k.confdeltype = 'c'
          AND k.confmatchtype = 's' AND k.confdelsetcols IS NULL
          AND (
              SELECT pg_catalog.array_agg(a.attname::text ORDER BY u.ord)
              FROM pg_catalog.unnest(k.conkey) WITH ORDINALITY AS u(attnum, ord)
              JOIN pg_catalog.pg_attribute a ON a.attrelid = k.conrelid AND a.attnum = u.attnum
          ) = req.lcols
          AND (
              SELECT pg_catalog.array_agg(a.attname::text ORDER BY u.ord)
              FROM pg_catalog.unnest(k.confkey) WITH ORDINALITY AS u(attnum, ord)
              JOIN pg_catalog.pg_attribute a ON a.attrelid = k.confrelid AND a.attnum = u.attnum
          ) = req.rcols
    )
    LIMIT 1;
    IF v_bad IS NOT NULL THEN
        RAISE EXCEPTION 'S0 verification failed: FK constraint "%" missing or drifted in %.', v_bad, p_schema;
    END IF;

    -- 5. Verify all 11 exact CHECK constraint definitions (verbatim PG17 fresh-contract deparse under search_path=pg_catalog,pg_temp).
    SELECT req.cname INTO v_bad
    FROM (VALUES
        (v_k_oid,  'agent_acp_session_cursors_agent_id_check',            'CHECK ((agent_id >= 0))'),
        (v_k_oid,  'agent_acp_session_cursors_client_config_id_check',    'CHECK ((client_config_id ~ ''[^[:space:]]''::text))'),
        (v_k_oid,  'agent_acp_session_cursors_cwd_environment_check',     'CHECK ((cwd_environment ~ ''[^[:space:]]''::text))'),
        (v_k_oid,  'agent_acp_session_cursors_cwd_path_check',            'CHECK ((cwd_path ~ ''[^[:space:]]''::text))'),
        (v_k_oid,  'agent_acp_session_cursors_external_session_id_check', 'CHECK ((external_session_id ~ ''[^[:space:]]''::text))'),
        (v_k_oid,  'agent_acp_session_cursors_through_check',             'CHECK (((through_commit_index > 0) AND (through_part_index >= 0)))'),
        (v_ln_oid, 'projection_lane_scope_kind_check',                    'CHECK ((scope_kind = ANY (ARRAY[''personal''::text, ''tenant_resource''::text])))'),
        (v_ln_oid, 'projection_lane_scope_shape_check',                   'CHECK ((((scope_kind = ''personal''::text) AND (owner_user_id IS NOT NULL) AND (scope = ((((''personal:''::text || tenant_id) || '':''::text) || owner_user_id) COLLATE "C")) AND ((lane >= 0) AND (lane <= 7))) OR ((scope_kind = ''tenant_resource''::text) AND (owner_user_id IS NULL) AND (scope = ((''tenant_resource:''::text || tenant_id) COLLATE "C")) AND (lane = 0))))'),
        (v_ln_oid, 'projection_lane_bounds_check',                        'CHECK (((retained_from >= 0) AND (tail >= retained_from)))'),
        (v_cg_oid, 'projection_change_position_check',                    'CHECK (("position" >= 1))'),
        (v_cg_oid, 'projection_change_change_set_size_check',             'CHECK (((octet_length(change_set) >= 1) AND (octet_length(change_set) <= 16384)))')
    ) AS req(reloid, cname, cdef)
    WHERE NOT EXISTS (
        SELECT 1 FROM pg_catalog.pg_constraint k
        WHERE k.conrelid = req.reloid AND k.conname = req.cname AND k.contype = 'c'
          AND k.convalidated AND NOT k.connoinherit
          AND pg_catalog.pg_get_constraintdef(k.oid, false) = req.cdef
    )
    LIMIT 1;
    IF v_bad IS NOT NULL THEN
        RAISE EXCEPTION 'S0 verification failed: CHECK constraint "%" missing, unvalidated, or drifted in %.', v_bad, p_schema;
    END IF;

    -- 6. Verify exact index closure (1 + 2 + 1 = 4 indexes; btree, valid/ready/live, exact keys/opclasses/collations/options, zero predicates).
    IF (SELECT count(*) FROM pg_catalog.pg_index x WHERE x.indrelid = v_k_oid) <> 1
       OR (SELECT count(*) FROM pg_catalog.pg_index x WHERE x.indrelid = v_ln_oid) <> 2
       OR (SELECT count(*) FROM pg_catalog.pg_index x WHERE x.indrelid = v_cg_oid) <> 1 THEN
        RAISE EXCEPTION 'S0 verification failed: unexpected index count on S0 tables in %.', p_schema;
    END IF;
    SELECT req.iname INTO v_bad
    FROM (VALUES
        (v_k_oid,  'agent_acp_session_cursors_pkey',  TRUE,  TRUE,  1, ARRAY[0]::int2[],       ARRAY['agent_id']::text[],                  ARRAY['int4_ops']::text[],                       ARRAY['']::text[]),
        (v_ln_oid, 'projection_lane_pkey',            TRUE,  TRUE,  2, ARRAY[0,0]::int2[],     ARRAY['scope','lane']::text[],              ARRAY['text_ops','int2_ops']::text[],            ARRAY['C','']::text[]),
        (v_ln_oid, 'idx_projection_lane_tenant_owner',FALSE, FALSE, 2, ARRAY[0,0]::int2[],     ARRAY['tenant_id','owner_user_id']::text[], ARRAY['text_ops','text_ops']::text[],            ARRAY['default','default']::text[]),
        (v_cg_oid, 'projection_change_pkey',          TRUE,  TRUE,  3, ARRAY[0,0,0]::int2[],   ARRAY['scope','lane','position']::text[],   ARRAY['text_ops','int2_ops','int8_ops']::text[], ARRAY['C','','']::text[])
    ) AS req(reloid, iname, is_uniq, is_pk, nkeys, opts, cols, ops, colls)
    WHERE NOT EXISTS (
        SELECT 1
        FROM pg_catalog.pg_index x
        JOIN pg_catalog.pg_class i ON i.oid = x.indexrelid
        JOIN pg_catalog.pg_am am ON am.oid = i.relam
        WHERE x.indrelid = req.reloid AND i.relnamespace = p_ns AND i.relname = req.iname
          AND am.amname = 'btree'
          AND x.indisunique = req.is_uniq AND x.indisprimary = req.is_pk
          AND NOT x.indisexclusion AND x.indimmediate AND NOT x.indnullsnotdistinct
          AND x.indisvalid AND x.indisready AND x.indislive
          AND x.indnkeyatts = req.nkeys AND x.indnatts = req.nkeys
          AND x.indpred IS NULL AND x.indexprs IS NULL
          AND (
              SELECT pg_catalog.array_agg(o.opt ORDER BY o.ord)
              FROM pg_catalog.unnest(x.indoption::int2[]) WITH ORDINALITY AS o(opt, ord)
          ) = req.opts
          AND (
              NOT req.is_pk OR EXISTS (
                  SELECT 1 FROM pg_catalog.pg_constraint k
                  WHERE k.conrelid = req.reloid AND k.conname = req.iname AND k.contype = 'p' AND k.conindid = x.indexrelid
              )
          )
          AND (
              SELECT pg_catalog.array_agg(a.attname::text ORDER BY k.ord)
              FROM pg_catalog.unnest(x.indkey::int2[]) WITH ORDINALITY AS k(attnum, ord)
              JOIN pg_catalog.pg_attribute a ON a.attrelid = x.indrelid AND a.attnum = k.attnum AND k.attnum > 0
          ) = req.cols
          AND (
              SELECT pg_catalog.array_agg(op.opcname::text ORDER BY o.ord)
              FROM pg_catalog.unnest(x.indclass::oid[]) WITH ORDINALITY AS o(class_oid, ord)
              JOIN pg_catalog.pg_opclass op ON op.oid = o.class_oid AND op.opcnamespace = 'pg_catalog'::regnamespace
          ) = req.ops
          AND (
              SELECT pg_catalog.array_agg(
                  CASE WHEN o.collation_oid = 0::pg_catalog.oid THEN ''::text
                       WHEN co.collnamespace = 'pg_catalog'::regnamespace THEN co.collname::text
                       ELSE '<non_catalog>'::text END
                  ORDER BY o.ord
              )
              FROM pg_catalog.unnest(x.indcollation::oid[]) WITH ORDINALITY AS o(collation_oid, ord)
              LEFT JOIN pg_catalog.pg_collation co ON co.oid = o.collation_oid
          ) = req.colls
    )
    LIMIT 1;
    IF v_bad IS NOT NULL THEN
        RAISE EXCEPTION 'S0 verification failed: index "%" missing, invalid, or key/opclass/collation drifted in %.', v_bad, p_schema;
    END IF;

    -- 7. Verify exact AFTER INSERT trigger definitions (non-constraint, non-deferrable, zero cols/args/WHEN/transition tables).
    IF NOT EXISTS (
        SELECT 1 FROM pg_catalog.pg_trigger t
        WHERE t.tgrelid = v_ten_oid AND t.tgname = 'tenants_init_projection_lane'
          AND NOT t.tgisinternal AND t.tgenabled IN ('O', 'A') AND t.tgtype = 5 AND t.tgfoid = v_it_oid
          AND t.tgconstraint = 0::pg_catalog.oid AND NOT t.tgdeferrable AND NOT t.tginitdeferred
          AND t.tgnargs = 0 AND coalesce(pg_catalog.cardinality(t.tgattr::int2[]), 0) = 0
          AND t.tgqual IS NULL AND t.tgoldtable IS NULL AND t.tgnewtable IS NULL
    ) OR NOT EXISTS (
        SELECT 1 FROM pg_catalog.pg_trigger t
        WHERE t.tgrelid = v_usr_oid AND t.tgname = 'users_init_projection_lanes'
          AND NOT t.tgisinternal AND t.tgenabled IN ('O', 'A') AND t.tgtype = 5 AND t.tgfoid = v_iu_oid
          AND t.tgconstraint = 0::pg_catalog.oid AND NOT t.tgdeferrable AND NOT t.tginitdeferred
          AND t.tgnargs = 0 AND coalesce(pg_catalog.cardinality(t.tgattr::int2[]), 0) = 0
          AND t.tgqual IS NULL AND t.tgoldtable IS NULL AND t.tgnewtable IS NULL
    ) THEN
        RAISE EXCEPTION 'S0 verification failed: missing or drifted projection AFTER INSERT trigger in %.', p_schema;
    END IF;

    -- 8. ACL checks: zero PUBLIC/reader on all 5 S0 objects; exact app_role scope; closed raw table & function ACLs.
    FOR v_rdr IN
        SELECT 'public'::name
        UNION ALL
        SELECT r.rolname FROM pg_catalog.pg_roles r
        WHERE r.rolname = 'kodex_sql_ro' OR (v_ro_oid IS NOT NULL AND r.oid = v_ro_oid)
    LOOP
        IF pg_catalog.has_table_privilege(v_rdr, v_k_oid, c_all_privs) OR pg_catalog.has_any_column_privilege(v_rdr, v_k_oid, c_col_privs)
           OR pg_catalog.has_table_privilege(v_rdr, v_ln_oid, c_all_privs) OR pg_catalog.has_any_column_privilege(v_rdr, v_ln_oid, c_col_privs)
           OR pg_catalog.has_table_privilege(v_rdr, v_cg_oid, c_all_privs) OR pg_catalog.has_any_column_privilege(v_rdr, v_cg_oid, c_col_privs)
           OR pg_catalog.has_function_privilege(v_rdr, v_it_oid, 'EXECUTE')
           OR pg_catalog.has_function_privilege(v_rdr, v_iu_oid, 'EXECUTE') THEN
            RAISE EXCEPTION 'S0 ACL verification failed: % retains forbidden S0 privilege.', v_rdr;
        END IF;
    END LOOP;
    IF NOT pg_catalog.pg_has_role(v_app_oid, v_k_owner, 'USAGE') AND (
        NOT (pg_catalog.has_table_privilege(v_app_oid, v_k_oid, 'SELECT') AND pg_catalog.has_table_privilege(v_app_oid, v_k_oid, 'INSERT')
             AND pg_catalog.has_table_privilege(v_app_oid, v_k_oid, 'UPDATE') AND pg_catalog.has_table_privilege(v_app_oid, v_k_oid, 'DELETE'))
        OR pg_catalog.has_table_privilege(v_app_oid, v_k_oid, 'TRUNCATE,REFERENCES,TRIGGER,MAINTAIN')
    ) THEN
        RAISE EXCEPTION 'S0 ACL verification failed: app_role "%" privileges on agent_acp_session_cursors out of bounds.', p_app;
    END IF;
    IF NOT pg_catalog.pg_has_role(v_app_oid, v_ln_owner, 'USAGE') AND (
        NOT (pg_catalog.has_table_privilege(v_app_oid, v_ln_oid, 'SELECT') AND pg_catalog.has_table_privilege(v_app_oid, v_ln_oid, 'UPDATE'))
        OR pg_catalog.has_table_privilege(v_app_oid, v_ln_oid, 'INSERT,DELETE,TRUNCATE,REFERENCES,TRIGGER,MAINTAIN')
    ) THEN
        RAISE EXCEPTION 'S0 ACL verification failed: app_role "%" privileges on projection_lane out of bounds.', p_app;
    END IF;
    IF NOT pg_catalog.pg_has_role(v_app_oid, v_cg_owner, 'USAGE') AND (
        NOT (pg_catalog.has_table_privilege(v_app_oid, v_cg_oid, 'SELECT') AND pg_catalog.has_table_privilege(v_app_oid, v_cg_oid, 'INSERT')
             AND pg_catalog.has_table_privilege(v_app_oid, v_cg_oid, 'DELETE'))
        OR pg_catalog.has_table_privilege(v_app_oid, v_cg_oid, 'UPDATE,TRUNCATE,REFERENCES,TRIGGER,MAINTAIN')
    ) THEN
        RAISE EXCEPTION 'S0 ACL verification failed: app_role "%" privileges on projection_change out of bounds.', p_app;
    END IF;
    IF (NOT pg_catalog.pg_has_role(v_app_oid, v_it_owner, 'USAGE') AND pg_catalog.has_function_privilege(v_app_oid, v_it_oid, 'EXECUTE'))
       OR (NOT pg_catalog.pg_has_role(v_app_oid, v_iu_owner, 'USAGE') AND pg_catalog.has_function_privilege(v_app_oid, v_iu_oid, 'EXECUTE')) THEN
        RAISE EXCEPTION 'S0 ACL verification failed: non-owner app_role "%" holds EXECUTE on projection initializer.', p_app;
    END IF;

    -- Raw table ACL closure on all 3 S0 tables (zero PUBLIC, zero WITH GRANT OPTION, zero unexpected grantees/privs).
    SELECT c.relname || ':' || coalesce(r.rolname, a.grantee::text) || ':' || a.privilege_type INTO v_bad
    FROM pg_catalog.pg_class c
    CROSS JOIN LATERAL pg_catalog.aclexplode(coalesce(c.relacl, pg_catalog.acldefault('r'::pg_catalog."char", c.relowner))) AS a
    LEFT JOIN pg_catalog.pg_roles r ON r.oid = a.grantee
    WHERE c.oid IN (v_k_oid, v_ln_oid, v_cg_oid)
      AND (
          a.is_grantable
          OR a.grantee = 0::pg_catalog.oid
          OR (
              NOT pg_catalog.pg_has_role(a.grantee, c.relowner, 'USAGE')
              AND NOT (
                  a.grantee = v_app_oid
                  AND (
                      (c.oid = v_k_oid  AND a.privilege_type IN ('SELECT', 'INSERT', 'UPDATE', 'DELETE'))
                      OR (c.oid = v_ln_oid AND a.privilege_type IN ('SELECT', 'UPDATE'))
                      OR (c.oid = v_cg_oid AND a.privilege_type IN ('SELECT', 'INSERT', 'DELETE'))
                  )
              )
          )
      )
    LIMIT 1;
    IF v_bad IS NOT NULL THEN
        RAISE EXCEPTION 'S0 ACL verification failed: raw table ACL violation "%".', v_bad;
    END IF;

    SELECT coalesce(r.rolname, a.grantee::text) || ':' || a.privilege_type INTO v_bad
    FROM pg_catalog.pg_proc p
    CROSS JOIN LATERAL pg_catalog.aclexplode(coalesce(p.proacl, pg_catalog.acldefault('f'::pg_catalog."char", p.proowner))) AS a
    LEFT JOIN pg_catalog.pg_roles r ON r.oid = a.grantee
    WHERE p.oid IN (v_it_oid, v_iu_oid)
      AND (a.is_grantable OR a.grantee = 0::pg_catalog.oid OR NOT pg_catalog.pg_has_role(a.grantee, p.proowner, 'USAGE'))
    LIMIT 1;
    IF v_bad IS NOT NULL THEN
        RAISE EXCEPTION 'S0 ACL verification failed: raw function ACL violation "%".', v_bad;
    END IF;

    -- Data invariants: empty K, empty projection_change, zero tail/retained_from, exact 1+8*N lane bijection.
    EXECUTE pg_catalog.format('SELECT count(*)::bigint FROM %1$s.tenants', v_q) INTO v_tc;
    EXECUTE pg_catalog.format('SELECT count(*)::bigint FROM %1$s.users', v_q) INTO v_uc;
    EXECUTE pg_catalog.format('SELECT count(*)::bigint, count(*) FILTER (WHERE tail <> 0 OR retained_from <> 0)::bigint FROM %1$s.projection_lane', v_q) INTO v_lc, v_nz;
    EXECUTE pg_catalog.format('SELECT count(*)::bigint FROM %1$s.projection_change', v_q) INTO v_cc;
    EXECUTE pg_catalog.format('SELECT count(*)::bigint FROM %1$s.agent_acp_session_cursors', v_q) INTO v_kc;
    EXECUTE pg_catalog.format($sql$
        SELECT (
            SELECT count(*)::bigint FROM %1$s.tenants t
            LEFT JOIN %1$s.projection_lane l
              ON l.scope_kind = 'tenant_resource' AND l.tenant_id = t.tenant_id AND l.owner_user_id IS NULL
             AND l.lane = 0 AND l.scope = (('tenant_resource:' || t.tenant_id) COLLATE "C")
            WHERE l.scope IS NULL
        ) + (
            SELECT count(*)::bigint FROM %1$s.users u
            CROSS JOIN pg_catalog.generate_series(0, 7) AS g(lane)
            LEFT JOIN %1$s.projection_lane l
              ON l.scope_kind = 'personal' AND l.tenant_id = u.tenant_id AND l.owner_user_id = u.user_id
             AND l.lane = g.lane::smallint AND l.scope = (('personal:' || u.tenant_id || ':' || u.user_id) COLLATE "C")
            WHERE l.scope IS NULL
        )
    $sql$, v_q) INTO v_miss_lanes;

    IF v_kc <> 0 OR v_cc <> 0 OR v_nz <> 0 OR v_miss_lanes <> 0 OR v_lc <> (v_tc + v_uc * 8) THEN
        RAISE EXCEPTION 'S0 data invariant failed (K=%, change=%, nonzero_watermarks=%, missing_lanes=%, lanes=% vs expected=%).',
            v_kc, v_cc, v_nz, v_miss_lanes, v_lc, v_tc + v_uc * 8;
    END IF;

    RETURN pg_catalog.jsonb_build_object(
        's0_tenants', v_tc,
        's0_users', v_uc,
        's0_projection_lanes', v_lc,
        's0_projection_changes', v_cc,
        's0_acp_cursors', v_kc
    );
END
$fn$;

REVOKE ALL PRIVILEGES ON FUNCTION
    pg_temp.kodex_v24_expand_fn_body(text, text, text, text[], text),
    pg_temp.kodex_v24_verify_expand_state(text, oid, text, text),
    pg_temp.kodex_v24_s0_init_fn_body(text, text),
    pg_temp.kodex_v24_verify_s0_complete(text, oid, text, text)
FROM PUBLIC;
