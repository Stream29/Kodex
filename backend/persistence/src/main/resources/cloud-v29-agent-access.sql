-- Shared by fresh initialization and both v28 upgrade paths. The caller owns the
-- transaction and has set search_path to the trusted target, pg_catalog, pg_temp.
LOCK TABLE agents, agent_commits IN ACCESS EXCLUSIVE MODE;
LOCK TABLE users, tenants IN SHARE MODE;

-- Older terminal waits lack trustworthy environment evidence. Never infer it.
ALTER TABLE pending_events ADD COLUMN terminal_environment_id TEXT;

CREATE INDEX users_active_tenant_user_idx ON users (tenant_id, user_id) WHERE deleting_at IS NULL;

-- No raw membership list leaves the definer. Bind each proof to this transaction
-- and its complete reviewed context; JSON framing distinguishes arbitrary IDs.
CREATE FUNCTION agent_sql_owner_token(owner_id text) RETURNS text
LANGUAGE sql STABLE STRICT SET search_path TO pg_catalog AS $token$
    SELECT encode(sha256(convert_to(jsonb_build_array(
        pg_backend_pid(), transaction_timestamp(), current_setting('kodex.agent_sql_nonce', true),
        current_setting('kodex.current_tenant_id', true), current_setting('kodex.current_user_id', true),
        current_setting('kodex.current_tenant_role', true), current_setting('kodex.agent_sql_scope', true),
        owner_id)::text, 'UTF8')), 'hex')
$token$;
REVOKE ALL ON FUNCTION agent_sql_owner_token(text) FROM PUBLIC;

-- The trusted guard calls this once, in the same repeatable snapshot as user SQL.
CREATE FUNCTION agent_sql_owner_ids() RETURNS SETOF text
LANGUAGE sql STABLE SECURITY DEFINER SET search_path FROM CURRENT AS $owners$
    SELECT agent_sql_owner_token(member.user_id)
    FROM users caller
    JOIN tenants tenant ON tenant.tenant_id = caller.tenant_id
    JOIN users member ON member.tenant_id = caller.tenant_id
    WHERE current_setting('transaction_isolation') = 'repeatable read'
      AND current_setting('transaction_read_only') = 'on'
      AND NULLIF(current_setting('kodex.agent_sql_nonce', true), '') IS NOT NULL
      AND caller.tenant_id = NULLIF(current_setting('kodex.current_tenant_id', true), '')
      AND caller.user_id = NULLIF(current_setting('kodex.current_user_id', true), '')
      AND caller.tenant_role = current_setting('kodex.current_tenant_role', true)
      AND caller.tenant_role IN ('member', 'admin', 'owner')
      AND caller.deleting_at IS NULL AND tenant.deleting_at IS NULL AND member.deleting_at IS NULL
      AND CASE current_setting('kodex.agent_sql_scope', true)
          WHEN 'Self' THEN member.user_id = caller.user_id
          WHEN 'Tenant' THEN caller.tenant_role IN ('admin', 'owner')
          ELSE false END
$owners$;
DO $$
BEGIN
    EXECUTE format('ALTER FUNCTION agent_sql_owner_ids() SET search_path TO pg_catalog, %I, pg_temp', current_schema());
END $$;
REVOKE ALL ON FUNCTION agent_sql_owner_ids() FROM PUBLIC;

ALTER POLICY agents_tenant_read ON agents USING (
    tenant_id = NULLIF(pg_catalog.current_setting('kodex.current_tenant_id', true), '')
    AND pg_catalog.strpos(pg_catalog.current_setting(
        'kodex.agent_owners_' || pg_catalog.left(agent_sql_owner_token(owner_user_id), 2), true),
        ':' || agent_sql_owner_token(owner_user_id) || ':') > 0
);

-- PendingAwait stores the concrete Occurred serializer, not a polymorphic EventOutcome.
CREATE FUNCTION agent_frozen_outcome_valid(result jsonb) RETURNS boolean
LANGUAGE sql IMMUTABLE SET search_path TO pg_catalog AS $outcome$
    SELECT (jsonb_typeof(result) = 'object'
        AND jsonb_typeof(result->'event_id') = 'string'
        AND jsonb_typeof(result->'payload_json') = 'string'
        AND (NOT result ? 'occurred_at' OR jsonb_typeof(result->'occurred_at') IN ('string', 'null'))
        AND (NOT result ? 'owner_agent_id' OR (
            jsonb_typeof(result->'owner_agent_id') = 'number'
            AND result->>'owner_agent_id' ~ '^[0-9]+$'
            AND (result->'owner_agent_id') <= '2147483647'::jsonb))
        AND (NOT result ? 'type' OR result->>'type' = 'occurred')) IS TRUE
$outcome$;

CREATE FUNCTION agent_pending_items_valid(doc jsonb, legacy boolean) RETURNS boolean
LANGUAGE sql IMMUTABLE SET search_path TO pg_catalog AS $pending$
    SELECT (doc->>'type' = 'Snapshot.PendingTools'
        AND jsonb_typeof(doc->'items') = 'array'
        AND NOT EXISTS (
            SELECT FROM jsonb_array_elements(doc->'items') item
            WHERE (jsonb_typeof(item) = 'object' AND jsonb_typeof(item->'type') = 'string'
                AND item->>'type' <> ''
                AND NOT item ?| ARRAY['immediateOutcome', 'outcomeFrozen']
                AND (item->>'type' <> 'await_event' OR (
                    jsonb_typeof(item->'call_id') = 'string' AND jsonb_typeof(item->'arguments') = 'object'))
                AND (NOT item ? 'immediate_outcome' OR (legacy AND item->>'type' = 'await_event'))
                AND (NOT item ? 'outcome_frozen' OR (NOT legacy AND item->>'type' = 'await_event'
                    AND jsonb_typeof(item->'outcome_frozen') = 'boolean'))) IS NOT TRUE
        )) IS TRUE
$pending$;
REVOKE ALL ON FUNCTION agent_frozen_outcome_valid(jsonb), agent_pending_items_valid(jsonb,boolean) FROM PUBLIC;

CREATE TABLE agent_frozen_outcomes (
    commit_id BIGINT REFERENCES agent_commits(id) ON DELETE CASCADE,
    item_index INTEGER CHECK (item_index >= 0),
    outcome JSONB NOT NULL CHECK (agent_frozen_outcome_valid(outcome)),
    terminal_environments JSONB NOT NULL CHECK (jsonb_typeof(terminal_environments) = 'object'),
    PRIMARY KEY (commit_id, item_index)
);
REVOKE ALL ON TABLE agent_frozen_outcomes FROM PUBLIC;

DO $$
DECLARE
    writer text := nullif(current_setting('kodex_v29.app_role', true), '');
    reader text;
BEGIN
    IF writer IS NOT NULL AND writer <> current_user THEN
        EXECUTE format('REVOKE ALL ON TABLE agent_frozen_outcomes FROM %I', writer);
        EXECUTE format('GRANT SELECT, INSERT ON TABLE agent_frozen_outcomes TO %I', writer);
        EXECUTE format('GRANT EXECUTE ON FUNCTION agent_sql_owner_ids(), agent_sql_owner_token(text), agent_frozen_outcome_valid(jsonb),
                        agent_pending_items_valid(jsonb,boolean) TO %I', writer);
    END IF;
    FOR reader IN
        SELECT rolname FROM pg_roles WHERE rolname = 'kodex_sql_ro'
        UNION SELECT nullif(current_setting('kodex_v29.ro_role', true), '')
    LOOP
        CONTINUE WHEN reader IS NULL;
        EXECUTE format('REVOKE ALL ON TABLE agent_frozen_outcomes FROM %I', reader);
        EXECUTE format('REVOKE ALL ON FUNCTION agent_frozen_outcome_valid(jsonb),
                        agent_pending_items_valid(jsonb,boolean) FROM %I', reader);
        EXECUTE format('GRANT EXECUTE ON FUNCTION agent_sql_owner_ids(), agent_sql_owner_token(text) TO %I', reader);
    END LOOP;
END $$;

DO $$
BEGIN
    IF EXISTS (
        SELECT FROM agent_commits c
        WHERE c.commit_type = 'Snapshot.PendingTools' AND NOT agent_pending_items_valid(c.payload, true)
    ) THEN
        RAISE EXCEPTION 'Invalid v28 PendingTools item or pre-existing frozen marker';
    END IF;
    IF EXISTS (
        SELECT FROM agent_commits c, jsonb_array_elements(c.payload->'items') item
        WHERE c.commit_type = 'Snapshot.PendingTools' AND item ? 'immediate_outcome'
          AND NOT agent_frozen_outcome_valid(item->'immediate_outcome')
    ) THEN
        RAISE EXCEPTION 'Invalid v28 PendingAwait immediate_outcome';
    END IF;
END $$;

-- A current ledger row cannot prove a legacy terminal's environment at freeze time.
INSERT INTO agent_frozen_outcomes(commit_id, item_index, outcome, terminal_environments)
SELECT c.id, (i.ord - 1)::integer, i.item->'immediate_outcome', '{}'::jsonb
FROM agent_commits c, jsonb_array_elements(c.payload->'items') WITH ORDINALITY AS i(item, ord)
WHERE c.commit_type = 'Snapshot.PendingTools' AND i.item ? 'immediate_outcome';

UPDATE agent_commits c SET payload = jsonb_set(c.payload, '{items}', (
    SELECT jsonb_agg(CASE WHEN i.item ? 'immediate_outcome'
        THEN (i.item - 'immediate_outcome') || '{"outcome_frozen":true}'::jsonb
        ELSE i.item END ORDER BY i.ord)
    FROM jsonb_array_elements(c.payload->'items') WITH ORDINALITY AS i(item, ord)
))
WHERE c.id IN (SELECT commit_id FROM agent_frozen_outcomes);

ALTER TABLE agent_commits ADD CONSTRAINT agent_commits_pending_public_check
    CHECK (commit_type <> 'Snapshot.PendingTools' OR agent_pending_items_valid(payload, false));

DO $$
BEGIN
    IF EXISTS (
        SELECT FROM agent_frozen_outcomes f JOIN agent_commits c ON c.id = f.commit_id
        WHERE c.payload->'items'->f.item_index->'outcome_frozen' IS DISTINCT FROM 'true'::jsonb
    ) THEN
        RAISE EXCEPTION 'Frozen outcome item position mismatch';
    END IF;
END $$;
