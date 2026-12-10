-- Apply to the existing Agent schema via psql -v target_schema=...
\set ON_ERROR_STOP on
BEGIN;
SET LOCAL search_path TO :"target_schema", pg_catalog;

LOCK TABLE agents IN ACCESS EXCLUSIVE MODE;
DO $$
DECLARE
    source_version INTEGER;
BEGIN
    IF to_regclass('schema_version') IS NOT NULL THEN
        LOCK TABLE schema_version IN ACCESS EXCLUSIVE MODE;
        SELECT version INTO STRICT source_version FROM schema_version WHERE singleton;
        IF source_version NOT IN (3, 4, 5, 6) THEN
            RAISE EXCEPTION 'Expected PostgreSQL schema_version 3–6, found %', source_version;
        END IF;
    END IF;

    IF to_regclass('agent_control_settlements') IS NOT NULL AND (
        SELECT count(*) = 2 FROM pg_constraint WHERE conrelid = 'agents'::regclass
            AND conname IN ('agents_owner_revision_check', 'agents_owner_lease_id_check')
            AND convalidated
    ) THEN
        IF source_version = 3 THEN
            UPDATE schema_version SET version = 4 WHERE singleton;
        END IF;
        RETURN;
    END IF;

    IF source_version > 3 THEN
        RAISE EXCEPTION 'Expected control settlements and owner fencing at version %', source_version;
    END IF;

    ALTER TABLE agents
        ADD COLUMN owner_revision BIGINT NOT NULL DEFAULT 0 CONSTRAINT agents_owner_revision_check CHECK (owner_revision >= 0),
        ADD COLUMN owner_lease_id TEXT CONSTRAINT agents_owner_lease_id_check
            CHECK (owner_lease_id IS NULL OR (owner_revision > 0 AND owner_lease_id <> ''));

    CREATE TABLE agent_control_settlements (
        agent_id INTEGER NOT NULL REFERENCES agents(agent_id) ON DELETE CASCADE,
        command_id TEXT NOT NULL,
        payload_fingerprint TEXT NOT NULL,
        result_json TEXT NOT NULL,
        created_at TIMESTAMPTZ NOT NULL,
        PRIMARY KEY (agent_id, command_id)
    );

    REVOKE ALL PRIVILEGES ON TABLE agent_control_settlements FROM PUBLIC;
    IF source_version = 3 THEN
        UPDATE schema_version SET version = 4 WHERE singleton;
    END IF;
END $$;
COMMIT;
