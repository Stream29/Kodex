-- With v5 writers stopped:
--   psql -v target_schema=... [-v backfill_provider_id=...] -f require-responses-provider-id.sql
-- Supply a backfill only after selecting the intended ID for this database.
\set ON_ERROR_STOP on
\if :{?backfill_provider_id}
\else
    \set backfill_provider_id ''
\endif

BEGIN;
SET LOCAL search_path TO :"target_schema", pg_catalog;
SELECT set_config('kodex_migration.backfill_provider_id', :'backfill_provider_id', true) AS backfill \gset
LOCK TABLE agents, agent_commits, schema_version IN ACCESS EXCLUSIVE MODE;

DO $$
DECLARE
    source_version INTEGER;
    backfill TEXT := current_setting('kodex_migration.backfill_provider_id');
    missing_commits BIGINT;
    missing_agents BIGINT;
    example_commit TEXT;
    example_agent INTEGER;
BEGIN
    SELECT version INTO STRICT source_version FROM schema_version WHERE singleton;
    IF source_version = 6 THEN
        RETURN;
    ELSIF source_version <> 5 THEN
        RAISE EXCEPTION 'Expected PostgreSQL schema_version = 5, found %', source_version;
    END IF;

    -- Record exactly the rows that need a binding, using the same predicate as the CHECK.
    CREATE TEMP TABLE invalid_responses_commits ON COMMIT DROP AS
    SELECT agent_id, commit_index
    FROM agent_commits
    WHERE type = 'settings_snapshot'
        AND payload_json::jsonb #>> '{runner,type}' = 'responses'
        AND (
            jsonb_typeof(payload_json::jsonb #> '{runner,providerConfig,providerId}') = 'string'
            AND btrim(payload_json::jsonb #>> '{runner,providerConfig,providerId}') <> ''
            AND payload_json::jsonb #>> '{runner,providerConfig,providerId}' ~ '[^[:space:]]'
        ) IS NOT TRUE;

    CREATE TEMP TABLE invalid_responses_agents ON COMMIT DROP AS
    SELECT agent_id
    FROM agents
    WHERE provider_config->>'type' = 'responses'
        AND (
            jsonb_typeof(provider_config->'providerId') = 'string'
            AND btrim(provider_config->>'providerId') <> ''
            AND provider_config->>'providerId' ~ '[^[:space:]]'
        ) IS NOT TRUE;

    SELECT count(*), min(agent_id::text || '/' || commit_index) INTO missing_commits, example_commit
    FROM invalid_responses_commits;
    SELECT count(*), min(agent_id) INTO missing_agents, example_agent FROM invalid_responses_agents;
    RAISE NOTICE 'Invalid Responses providerId: agent_commits=%, agents=%', missing_commits, missing_agents;

    IF missing_commits + missing_agents > 0 THEN
        IF backfill !~ '[^[:space:]]' THEN
            RAISE EXCEPTION 'Cannot migrate: invalid Responses providerId on agent_commits=% and agents=%', missing_commits, missing_agents
                USING DETAIL = format('Example agent_id/commit_index: %s; example projected agent_id: %s.', example_commit, example_agent),
                      HINT = 'Verify the intended binding, then retry with psql -v backfill_provider_id=<id>.';
        END IF;
        IF EXISTS (
            SELECT 1 FROM invalid_responses_commits bad
            JOIN agent_commits c USING (agent_id, commit_index)
            WHERE c.type = 'settings_snapshot' AND
                jsonb_typeof(c.payload_json::jsonb #> '{runner,providerConfig}') IS DISTINCT FROM 'object'
        ) THEN
            RAISE EXCEPTION 'Malformed v5 Responses settings: providerConfig is not an object'
                USING HINT = 'Repair the v5 snapshot shape before assigning a providerId.';
        END IF;
        UPDATE agent_commits c
        SET payload_json = jsonb_set(c.payload_json::jsonb, '{runner,providerConfig,providerId}', to_jsonb(backfill))::text
        FROM invalid_responses_commits bad
        WHERE c.type = 'settings_snapshot' AND c.agent_id = bad.agent_id AND c.commit_index = bad.commit_index;

        UPDATE agents a SET provider_config = jsonb_set(a.provider_config, '{providerId}', to_jsonb(backfill))
        FROM invalid_responses_agents bad WHERE a.agent_id = bad.agent_id;
    END IF;

    ALTER TABLE agents
        DROP CONSTRAINT agents_provider_config_check,
        ADD CONSTRAINT agents_provider_config_check CHECK ((
            CASE provider_config->>'type'
                WHEN 'responses' THEN jsonb_typeof(provider_config->'providerId') = 'string'
                    AND btrim(provider_config->>'providerId') <> ''
                    AND provider_config->>'providerId' ~ '[^[:space:]]'
                WHEN 'acp' THEN jsonb_typeof(provider_config->'clientConfigId') = 'string'
                    AND provider_config->>'clientConfigId' ~ '[^[:space:]]'
                ELSE FALSE
            END
        ) IS TRUE);

    ALTER TABLE agent_commits ADD CONSTRAINT agent_commits_responses_provider_id_check CHECK (
        CASE WHEN type = 'settings_snapshot' THEN
            CASE WHEN payload_json::jsonb #>> '{runner,type}' = 'responses' THEN (
                jsonb_typeof(payload_json::jsonb #> '{runner,providerConfig,providerId}') = 'string'
                AND btrim(payload_json::jsonb #>> '{runner,providerConfig,providerId}') <> ''
                AND payload_json::jsonb #>> '{runner,providerConfig,providerId}' ~ '[^[:space:]]'
            ) IS TRUE ELSE TRUE END
        ELSE TRUE END
    );
    UPDATE schema_version SET version = 6 WHERE singleton;
END $$;
COMMIT;
