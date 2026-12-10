-- Stop backend writes, then run: psql -v target_schema=... -f agent-cwd-and-provider-config.sql
-- This step moves explicit v4 IDs unchanged. Missing IDs are handled by require-responses-provider-id.sql after v5.
\set ON_ERROR_STOP on
BEGIN;
SET LOCAL search_path TO :"target_schema", pg_catalog;

LOCK TABLE agents, sessions, agent_commits, agent_control_settlements IN ACCESS EXCLUSIVE MODE;

DO $$
DECLARE
    source_version INTEGER;
BEGIN
    IF to_regclass('cloud_settings') IS NOT NULL THEN
        LOCK TABLE cloud_settings IN ACCESS EXCLUSIVE MODE;
    END IF;

    -- The shipped v4 layout had a Kotlin version constant but no persisted marker.
    -- Bootstrap its marker only after recognizing the v4 fence/settlements and legacy catalog.
    IF to_regclass('schema_version') IS NULL THEN
        IF NOT EXISTS (
            SELECT 1 FROM pg_constraint
            WHERE conrelid = 'agents'::regclass AND conname = 'agents_owner_lease_id_check' AND convalidated
        ) OR NOT EXISTS (
            SELECT 1 FROM pg_constraint
            WHERE conrelid = 'agents'::regclass AND conname = 'agents_owner_revision_check' AND convalidated
        ) OR NOT EXISTS (
            SELECT 1 FROM pg_constraint
            WHERE conrelid = 'sessions'::regclass AND conname = 'sessions_runner_client_check' AND convalidated
        ) THEN
            RAISE EXCEPTION 'Expected the PostgreSQL v4 Agent layout';
        END IF;
        CREATE TABLE schema_version (
            singleton BOOLEAN PRIMARY KEY DEFAULT TRUE CHECK (singleton),
            version INTEGER NOT NULL
        );
        INSERT INTO schema_version (version) VALUES (4);
    END IF;
    LOCK TABLE schema_version IN ACCESS EXCLUSIVE MODE;
    SELECT version INTO STRICT source_version FROM schema_version WHERE singleton;
    IF source_version NOT IN (4, 5, 6) THEN
        RAISE EXCEPTION 'Expected PostgreSQL schema_version = 4, 5 or 6, found %', source_version;
    END IF;
END $$;

SELECT version = 4 AS migrate_v4 FROM schema_version WHERE singleton \gset
\if :migrate_v4
CREATE FUNCTION pg_temp.migrate_agent_settings(payload JSONB, legacy_environment TEXT) RETURNS JSONB
LANGUAGE plpgsql AS $$
DECLARE
    runner JSONB := payload->'runner';
    config JSONB;
    environment TEXT := payload->>'environmentId';
    path TEXT := COALESCE(payload->>'cwd', '.');
BEGIN
    IF environment IS NULL OR environment !~ '[^[:space:]]' THEN
        -- v4 workspace reads fell back to the root Session when the snapshot omitted its binding.
        environment := legacy_environment;
    END IF;
    IF environment IS NULL OR environment !~ '[^[:space:]]' OR path !~ '[^[:space:]]'
        OR (payload ? 'cwd' AND jsonb_typeof(payload->'cwd') <> 'string') THEN
        RAISE EXCEPTION 'Invalid v4 settings snapshot workspace';
    END IF;
    CASE runner->>'type'
        WHEN 'responses' THEN
            IF jsonb_typeof(runner->'model') IS DISTINCT FROM 'string' THEN
                RAISE EXCEPTION 'Invalid v4 Responses model';
            END IF;
            config := jsonb_strip_nulls(jsonb_build_object(
                'providerId', runner->'providerId',
                'model', runner->'model',
                'reasoningEffort', runner#>'{reasoning,effort}',
                'serviceTier', runner->'serviceTier'
            ));
            runner := (runner - ARRAY['providerId', 'model', 'reasoning', 'serviceTier'])
                || jsonb_strip_nulls(jsonb_build_object(
                    'reasoningSummary', NULLIF(runner#>>'{reasoning,summary}', 'auto'),
                    'reasoningContext', NULLIF(runner#>>'{reasoning,context}', 'auto')
                ));
        WHEN 'acp' THEN
            IF jsonb_typeof(runner->'clientConfigId') IS DISTINCT FROM 'string'
                OR runner->>'clientConfigId' !~ '[^[:space:]]' THEN
                RAISE EXCEPTION 'Invalid v4 ACP clientConfigId';
            END IF;
            config := jsonb_build_object('clientConfigId', runner->'clientConfigId');
            IF runner ? 'configOverrides' THEN
                config := config || jsonb_build_object('configOverrides', runner->'configOverrides');
            END IF;
            runner := runner - ARRAY['clientConfigId', 'configOverrides'];
        ELSE
            RAISE EXCEPTION 'Unknown v4 settings snapshot runner type';
    END CASE;
    RETURN (payload - 'environmentId') || jsonb_build_object(
        'cwd', jsonb_build_object('environmentId', environment, 'path', path),
        'runner', runner || jsonb_build_object('providerConfig', config)
    );
END $$;

-- Cast strictly: malformed history must roll back the migration, not be discarded.
UPDATE agent_commits c
SET payload_json = pg_temp.migrate_agent_settings(c.payload_json::jsonb, s.environment_id)::text
FROM agents a LEFT JOIN sessions s ON s.root_agent_id = a.root_agent_id
WHERE c.agent_id = a.agent_id AND c.type = 'settings_snapshot';

ALTER TABLE agents
    ADD COLUMN cwd_environment TEXT,
    ADD COLUMN cwd_path TEXT,
    ADD COLUMN provider_config JSONB;

WITH latest AS (
    SELECT DISTINCT ON (agent_id) agent_id, payload_json::jsonb AS settings
    FROM agent_commits WHERE type = 'settings_snapshot'
    ORDER BY agent_id, commit_index DESC
)
UPDATE agents a
SET cwd_environment = latest.settings#>>'{cwd,environmentId}',
    cwd_path = latest.settings#>>'{cwd,path}',
    provider_config = (latest.settings#>'{runner,providerConfig}')
        || jsonb_build_object('type', latest.settings#>'{runner,type}')
FROM latest WHERE latest.agent_id = a.agent_id;

-- A v4 Agent without a snapshot has no recoverable provider configuration (in particular, no
-- Responses model). NOT NULL deliberately rejects this case rather than inventing a binding.
ALTER TABLE agents
    ALTER COLUMN cwd_environment SET NOT NULL,
    ALTER COLUMN cwd_path SET NOT NULL,
    ALTER COLUMN provider_config SET NOT NULL,
    ADD CONSTRAINT agents_cwd_environment_check CHECK (cwd_environment ~ '[^[:space:]]'),
    ADD CONSTRAINT agents_cwd_path_check CHECK (cwd_path ~ '[^[:space:]]'),
    ADD CONSTRAINT agents_provider_config_check CHECK ((
        provider_config->>'type' IN ('responses', 'acp')
        AND (provider_config->>'type' <> 'acp' OR (
            jsonb_typeof(provider_config->'clientConfigId') = 'string'
            AND provider_config->>'clientConfigId' ~ '[^[:space:]]'
        ))
    ) IS TRUE);

CREATE INDEX idx_agents_acp_client_config ON agents ((provider_config->>'clientConfigId'))
    WHERE provider_config->>'type' = 'acp';
CREATE INDEX idx_agents_responses_provider ON agents ((provider_config->>'providerId'))
    WHERE provider_config->>'type' = 'responses' AND provider_config->>'providerId' IS NOT NULL;

DROP VIEW session_catalog_view;
DROP INDEX idx_sessions_client_config;
ALTER TABLE sessions DROP COLUMN runner_kind, DROP COLUMN client_config_id;
ALTER TABLE sessions RENAME COLUMN environment_id TO cwd_environment;
ALTER TABLE sessions RENAME COLUMN cwd TO cwd_path;
UPDATE sessions s SET cwd_environment = a.cwd_environment, cwd_path = a.cwd_path
FROM agents a WHERE a.agent_id = s.root_agent_id;
ALTER TABLE sessions ALTER COLUMN cwd_path SET NOT NULL;

CREATE VIEW session_catalog_view AS
SELECT s.root_agent_id, s.cwd_environment, s.cwd_path, a.provider_config, s.name, s.archived, s.created_at, s.updated_at
FROM sessions s JOIN agents a ON a.agent_id = s.root_agent_id;

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'kodex_sql_ro') THEN
        EXECUTE format('GRANT USAGE ON SCHEMA %I TO kodex_sql_ro', current_schema());
        GRANT SELECT ON agents, agent_commits, session_catalog_view, acp_client_configs TO kodex_sql_ro;
    END IF;
    IF to_regclass('cloud_settings') IS NOT NULL THEN
        UPDATE cloud_settings
        SET backend_json = jsonb_set(backend_json::jsonb, '{newSession}',
            jsonb_build_object(
                'defaultEnvironmentId', backend_json::jsonb#>'{newSession,defaultEnvironmentId}',
                'providerConfig', jsonb_strip_nulls(jsonb_build_object(
                    'type', 'responses',
                    'providerId', backend_json::jsonb#>'{newSession,providerId}',
                    'model', COALESCE(backend_json::jsonb#>'{newSession,model}', '"gpt-5.6-sol"'::jsonb),
                    'reasoningEffort', backend_json::jsonb#>'{newSession,reasoningEffort}',
                    'serviceTier', backend_json::jsonb#>'{newSession,serviceTier}'
                )),
                'requestUserInputMode', COALESCE(backend_json::jsonb#>'{newSession,requestUserInputMode}', '"ask_user"'::jsonb)
            )
        )::text
        WHERE jsonb_typeof(backend_json::jsonb->'newSession') = 'object';
    END IF;
END $$;

DROP FUNCTION pg_temp.migrate_agent_settings(JSONB, TEXT);
UPDATE schema_version SET version = 5 WHERE singleton;
\endif
COMMIT;
