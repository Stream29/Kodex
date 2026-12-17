-- PostgreSQL 17, as schema owner, after stopping all v12 backends/writers.
-- psql -X -v target_schema=kodex -f scripts/maintenance/v12-to-v13.sql
-- This writes new Steer payloads. Do not restart a v12 JAR after COMMIT.
\set ON_ERROR_STOP on

BEGIN;
SET LOCAL search_path = pg_catalog, pg_temp;
SELECT pg_catalog.set_config('search_path', pg_catalog.format('%I, pg_catalog, pg_temp', :'target_schema'), true),
       pg_catalog.set_config('kodex_v13.target_schema', :'target_schema', true);

DO $$
BEGIN
    IF current_schema() IS DISTINCT FROM current_setting('kodex_v13.target_schema')
       OR current_schema() LIKE 'pg\_%' OR current_schema() = 'information_schema' THEN
        RAISE EXCEPTION 'Invalid or inaccessible target schema';
    END IF;
    LOCK TABLE schema_version IN ACCESS EXCLUSIVE MODE;
    IF NOT EXISTS (SELECT FROM schema_version WHERE singleton AND version IN (12, 13)) THEN
        RAISE EXCEPTION 'Expected PostgreSQL schema_version = 12 (or already migrated to 13)';
    END IF;
END $$;

SELECT version = 12 AS needs_v13 FROM schema_version WHERE singleton \gset
\if :needs_v13
LOCK TABLE agents, agent_commits, pg_wakeup_outbox IN ACCESS EXCLUSIVE MODE;

ALTER TABLE agents
    DROP CONSTRAINT agents_provider_config_check,
    ADD CONSTRAINT agents_provider_config_check CHECK ((
        CASE provider_config->>'type'
            WHEN 'responses' THEN jsonb_typeof(provider_config->'providerId') = 'string'
                AND btrim(provider_config->>'providerId') <> ''
                AND provider_config->>'providerId' ~ '[^[:space:]]'
            WHEN 'gemini_interactions' THEN jsonb_typeof(provider_config->'providerId') = 'string'
                AND provider_config->>'providerId' ~ '[^[:space:]]'
                AND jsonb_typeof(provider_config->'model') = 'string'
                AND provider_config->>'model' ~ '[^[:space:]]'
            WHEN 'acp' THEN jsonb_typeof(provider_config->'clientConfigId') = 'string'
                AND provider_config->>'clientConfigId' ~ '[^[:space:]]'
            ELSE FALSE
        END
    ) IS TRUE);

ALTER TABLE cloud_providers
    ADD COLUMN gemini_store BOOLEAN,
    DROP CONSTRAINT chk_cloud_providers_protocol,
    DROP CONSTRAINT chk_cloud_providers_credentials;
ALTER TABLE cloud_providers
    ADD CONSTRAINT chk_cloud_providers_protocol
        CHECK (protocol IN ('chatgpt_oauth', 'codex_api', 'deepseek_responses', 'gemini_interactions')),
    ADD CONSTRAINT chk_cloud_providers_credentials CHECK (
        (protocol = 'chatgpt_oauth' AND base_url IS NULL AND api_key IS NULL
            AND access_token IS NOT NULL AND refresh_token IS NOT NULL AND last_refresh_at IS NOT NULL)
        OR (protocol IN ('codex_api', 'deepseek_responses', 'gemini_interactions') AND base_url IS NOT NULL AND api_key IS NOT NULL
            AND access_token IS NULL AND refresh_token IS NULL AND id_token IS NULL AND expires_at IS NULL
            AND last_refresh_at IS NULL AND account_id IS NULL AND email IS NULL AND subscription_plan IS NULL)
    ),
    ADD CONSTRAINT chk_cloud_providers_gemini_store CHECK (
        (protocol = 'gemini_interactions') = (gemini_store IS NOT NULL)
        AND (protocol <> 'gemini_interactions' OR base_url = 'https://generativelanguage.googleapis.com/v1beta')
    );

-- The newest snapshot is the A-track's effective state. Never rewrite it or its wait/resolve rows.
-- JSONB rejects escaped NUL. Only the pending metadata is read here, so encode escaped backslashes
-- before replacing actual escaped NULs in this transient parse. The original bytes are untouched.
WITH pending AS (
    SELECT child.agent_id, child.parent_agent_id, child.revert_clock,
           (ask.entry->>'ask_id')::bigint AS ask_id
    FROM agents child
    CROSS JOIN LATERAL (
        SELECT c.payload_json FROM agent_commits c
        WHERE c.agent_id = child.agent_id AND c.type = 'ask_user_snapshot'
        ORDER BY c.commit_index DESC, c.ordinal DESC LIMIT 1
    ) latest
    CROSS JOIN LATERAL jsonb_array_elements(
        replace(replace(latest.payload_json, $$\\$$, $$\u005c$$), $$\u0000$$, $$\ufffd$$)::jsonb
    ) AS ask(entry)
    WHERE child.parent_agent_id IS NOT NULL
      AND NULLIF(ask.entry->'answer', 'null'::jsonb) IS NULL
      AND NULLIF(ask.entry->'cancelled', 'null'::jsonb) IS NULL
), sources AS (
    SELECT *, format('subagent-ask:%s:%s:%s', agent_id, revert_clock, ask_id) AS source
    FROM pending
), commands AS (
    SELECT *, format('event:%s:%s', source, parent_agent_id) AS command_id
    FROM sources
)
INSERT INTO pg_wakeup_outbox (agent_id, command_id, payload_json, created_at)
SELECT parent_agent_id, command_id, json_build_object(
    'type', 'steer',
    'commandId', command_id,
    'source_event_id', source,
    'owner_agent_id', parent_agent_id,
    'events', json_build_array(json_build_object(
        'type', 'event_subagent_ask',
        'child_agent_id', agent_id,
        'ask_id', ask_id,
        'expected_epoch', revert_clock
    ))
)::text, statement_timestamp()
FROM commands
ORDER BY parent_agent_id, agent_id, ask_id
ON CONFLICT (agent_id, command_id) DO NOTHING;

\ir ../../agent-core/storage/postgres/src/main/resources/agent-history-frontier.sql
UPDATE schema_version SET version = 13 WHERE singleton;
\endif
-- Apply also when repairing an already migrated v13 schema; no history rows are rewritten.
\ir ../../agent-core/storage/postgres/src/main/resources/agent-commits-private-payload.sql
COMMIT;
