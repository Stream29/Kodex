-- Shared by fresh initialization and the offline v32 -> v33 migration.
-- Caller owns the transaction and sets search_path to <target_schema>, pg_catalog, pg_temp.

DO $v33_pre$
DECLARE
    ns oid := (SELECT oid FROM pg_catalog.pg_namespace WHERE nspname = pg_catalog.current_schema());
BEGIN
    IF pg_catalog.current_setting('standard_conforming_strings') <> 'on' THEN
        RAISE EXCEPTION 'cloud-v33.sql requires standard_conforming_strings = on';
    END IF;
    IF ns IS NULL THEN
        RAISE EXCEPTION 'Missing target schema';
    END IF;
    IF NOT EXISTS (
        SELECT FROM pg_catalog.pg_class c
        JOIN pg_catalog.pg_attribute a ON a.attrelid = c.oid
        WHERE c.relnamespace = ns AND c.relname = 'cloud_providers' AND c.relkind = 'r'
          AND a.attname = 'id' AND NOT a.attisdropped AND a.attnotnull
          AND a.atttypid = 'pg_catalog.text'::pg_catalog.regtype
    ) OR NOT EXISTS (
        SELECT FROM pg_catalog.pg_class c
        JOIN pg_catalog.pg_attribute a ON a.attrelid = c.oid
        WHERE c.relnamespace = ns AND c.relname = 'agents' AND c.relkind = 'r'
          AND a.attname = 'agent_id' AND NOT a.attisdropped AND a.attnotnull
          AND a.atttypid = 'pg_catalog.int4'::pg_catalog.regtype
    ) THEN
        RAISE EXCEPTION 'Expected v32 cloud_providers(id) and agents(agent_id int4) before cloud-v33.sql';
    END IF;
    IF EXISTS (
        SELECT FROM pg_catalog.pg_class c
        JOIN pg_catalog.pg_attribute a ON a.attrelid = c.oid
        WHERE c.relnamespace = ns AND c.relname = 'cloud_providers'
          AND a.attname = 'binding_generation' AND NOT a.attisdropped
    ) OR EXISTS (
        SELECT FROM pg_catalog.pg_constraint k
        JOIN pg_catalog.pg_class c ON c.oid = k.conrelid
        WHERE c.relnamespace = ns AND c.relname = 'cloud_providers'
          AND k.conname = 'chk_cloud_providers_binding_generation'
    ) OR EXISTS (
        SELECT FROM pg_catalog.pg_class c
        WHERE c.relnamespace = ns AND c.relname = 'agent_compact_receipts'
    ) THEN
        RAISE EXCEPTION 'Pre-existing v33 binding_generation or agent_compact_receipts objects found before cloud-v33.sql';
    END IF;
END $v33_pre$;

-- Volatile default assigns a distinct non-empty random UUID string to every existing row.
ALTER TABLE cloud_providers
    ADD COLUMN binding_generation TEXT NOT NULL DEFAULT pg_catalog.gen_random_uuid()::text,
    ADD CONSTRAINT chk_cloud_providers_binding_generation CHECK (
        binding_generation <> '' AND binding_generation !~ '[[:space:]]'
    );

-- Narrow private receipt table for manual Compact commands only (survives revertTo, not copied on fork).
-- agent_id is INTEGER to match agents.agent_id (int4) and AgentId(Int).
CREATE TABLE agent_compact_receipts (
    agent_id INTEGER NOT NULL,
    command_id TEXT NOT NULL,
    target_revert_clock BIGINT,
    executed_revert_clock BIGINT NOT NULL,
    resume_intent TEXT NOT NULL,
    outcome_kind TEXT NOT NULL,
    checkpoint_index BIGINT,
    unchanged_reason TEXT,
    execution_followup TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT agent_compact_receipts_pkey PRIMARY KEY (agent_id, command_id),
    CONSTRAINT agent_compact_receipts_agent_id_fkey
        FOREIGN KEY (agent_id) REFERENCES agents(agent_id) ON DELETE CASCADE,
    CONSTRAINT agent_compact_receipts_command_id_check CHECK (
        command_id ~ '[^[:space:]]'
    ),
    CONSTRAINT agent_compact_receipts_target_revert_clock_check CHECK (
        target_revert_clock IS NULL OR target_revert_clock >= 0
    ),
    CONSTRAINT agent_compact_receipts_executed_revert_clock_check CHECK (
        executed_revert_clock >= 0
    ),
    CONSTRAINT agent_compact_receipts_resume_intent_check CHECK (
        resume_intent IN ('preserve', 'resume', 'park')
    ),
    CONSTRAINT agent_compact_receipts_outcome_kind_check CHECK (
        outcome_kind IN ('compacted', 'unchanged')
    ),
    CONSTRAINT agent_compact_receipts_outcome_shape_check CHECK (
        (outcome_kind = 'compacted'
            AND checkpoint_index IS NOT NULL
            AND checkpoint_index > 0
            AND unchanged_reason IS NULL)
        OR (outcome_kind = 'unchanged'
            AND checkpoint_index IS NULL
            AND unchanged_reason IS NOT NULL
            AND unchanged_reason ~ '[^[:space:]]')
    ),
    CONSTRAINT agent_compact_receipts_followup_check CHECK (
        execution_followup IN ('continued', 'parked', 'blocked')
    )
);

REVOKE ALL PRIVILEGES ON TABLE agent_compact_receipts FROM PUBLIC;

DO $v33_revoke_reader$
BEGIN
    IF pg_catalog.to_regrole('kodex_sql_ro') IS NOT NULL THEN
        EXECUTE pg_catalog.format(
            'REVOKE ALL PRIVILEGES ON TABLE %I.agent_compact_receipts FROM kodex_sql_ro',
            pg_catalog.current_schema()
        );
    END IF;
END $v33_revoke_reader$;
