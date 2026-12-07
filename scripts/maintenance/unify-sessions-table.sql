-- One-time PostgreSQL 17 cutover; not run by backend startup.
-- psql -X --dbname=<verified-target> -v target_schema=<backend-pg-schema> -f unify-sessions-table.sql
--
-- Stop old admission (including schedules), drain or settle in-flight turns and
-- submit queues, then stop all old writers. Verify a restorable backup before
-- running this script against the closed ACP model. Start the new backend only
-- after COMMIT. Its normal startup reapplies the configured Agent SQL role's
-- grants; reapply any intentional external view-only grants separately.
-- Any error makes psql exit nonzero and rolls back on disconnect. After COMMIT
-- the old backend requires a backup restore; do not run it on the new schema.
\set ON_ERROR_STOP on
\set VERBOSITY terse
\if :{?target_schema}
\else
DO $$ BEGIN RAISE EXCEPTION 'Pass -v target_schema=<backend-pg-schema> to psql'; END $$;
\endif

BEGIN;
SET LOCAL lock_timeout = '5s';
SET LOCAL client_min_messages = warning;
-- pg_catalog is implicitly searched first; pg_temp must not shadow the target.
SELECT EXISTS (SELECT FROM pg_namespace WHERE nspname::text = :'target_schema') AS valid_target \gset
\if :valid_target
SET LOCAL search_path TO :"target_schema", pg_temp;
SELECT COALESCE(current_schema()::text = :'target_schema', FALSE) AS valid_target \gset
\endif
\if :valid_target
\else
DO $$ BEGIN RAISE EXCEPTION 'target_schema must name an existing, accessible schema'; END $$;
\endif

DO $$
DECLARE
    missing_table text;
BEGIN
    IF EXISTS (
        SELECT 1 FROM pg_class AS c JOIN pg_namespace AS n ON n.oid = c.relnamespace
        WHERE n.nspname = current_schema()
          AND (c.relname = 'sessions'
               OR (c.relname IN ('session_catalog_view', 'acp_sessions') AND c.relkind IN ('v', 'm')))
    ) THEN
        RAISE EXCEPTION 'Unified Sessions migration: already migrated or partial target schema; refusing to run';
    END IF;

    SELECT needed.name INTO missing_table
    FROM unnest(ARRAY['agents', 'agent_commits', 'session_catalog_view', 'acp_client_configs', 'acp_sessions',
                      'schedules', 'agent_await_deadlines', 'acp_session_commits', 'acp_submit_commands'])
        WITH ORDINALITY AS needed(name, pos)
    WHERE NOT EXISTS (
        SELECT 1 FROM pg_class AS c JOIN pg_namespace AS n ON n.oid = c.relnamespace
        WHERE n.nspname = current_schema() AND c.relname = needed.name AND c.relkind = 'r'
    )
    ORDER BY needed.pos
    LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'Unified Sessions migration: missing legacy table %', missing_table;
    END IF;
END $$;

-- Freeze the audited rows and the dependent tables until the cutover commits.
LOCK TABLE :"target_schema".agents, :"target_schema".agent_commits, :"target_schema".session_catalog_view,
           :"target_schema".acp_client_configs, :"target_schema".acp_sessions, :"target_schema".schedules,
           :"target_schema".agent_await_deadlines, :"target_schema".acp_session_commits,
           :"target_schema".acp_submit_commands IN ACCESS EXCLUSIVE MODE;

DO $$
DECLARE
    bad_id integer;
    conflict record;
    schedule_conflicts bigint := 0;
BEGIN
    IF (SELECT array_agg(attname::text ORDER BY attname::text COLLATE "C")
        FROM pg_attribute WHERE attrelid = 'acp_sessions'::regclass AND attnum > 0 AND NOT attisdropped)
        IS DISTINCT FROM ARRAY['acp_session_id', 'archived', 'client_config_id', 'created_at', 'cwd',
                               'external_session_id', 'last_config_json', 'last_usage_json', 'title', 'updated_at']
        OR (SELECT count(*) FROM pg_constraint WHERE conrelid = 'acp_sessions'::regclass AND convalidated
            AND ((conname = 'acp_sessions_client_config_id_fkey' AND contype = 'f')
              OR (conname = 'acp_sessions_client_config_id_external_session_id_key' AND contype = 'u'))) <> 2 THEN
        RAISE EXCEPTION 'Unified Sessions migration: expected the closed ACP model; apply acp-closed-model.sql first';
    END IF;

    SELECT a.agent_id INTO bad_id
    FROM agents a LEFT JOIN session_catalog_view v ON v.root_agent_id = a.agent_id
    WHERE a.parent_agent_id IS NULL
    GROUP BY a.agent_id HAVING count(v.root_agent_id) <> 1
    ORDER BY a.agent_id LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'Unified Sessions migration: root agent % must have exactly one catalog row', bad_id;
    END IF;

    SELECT v.root_agent_id INTO bad_id
    FROM session_catalog_view v LEFT JOIN agents a ON a.agent_id = v.root_agent_id
    WHERE a.agent_id IS NULL OR a.parent_agent_id IS NOT NULL
    ORDER BY v.root_agent_id LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'Unified Sessions migration: catalog row % points to a child or missing agent', bad_id;
    END IF;

    SELECT s.acp_session_id INTO bad_id
    FROM acp_sessions s LEFT JOIN acp_client_configs c ON c.config_id = s.client_config_id
    WHERE c.config_id IS NULL OR s.client_config_id ~ '^[[:space:]]*$'
    ORDER BY s.acp_session_id LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'Unified Sessions migration: ACP session % has a blank or missing client configuration', bad_id;
    END IF;

    SELECT acp_session_id INTO bad_id FROM acp_sessions
    WHERE external_session_id IS NULL OR external_session_id ~ '^[[:space:]]*$'
    ORDER BY acp_session_id LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'Unified Sessions migration: ACP session % has a blank remote session ID', bad_id;
    END IF;

    SELECT min(acp_session_id) INTO bad_id FROM acp_sessions
    GROUP BY client_config_id, external_session_id HAVING count(*) > 1
    ORDER BY min(acp_session_id) LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'Unified Sessions migration: duplicate ACP client/remote session key (includes session %)', bad_id;
    END IF;

    IF (SELECT count(*) FROM pg_constraint WHERE conrelid = 'acp_sessions'::regclass
        AND ((conname = 'acp_sessions_client_config_id_fkey'
              AND pg_get_constraintdef(oid) = 'FOREIGN KEY (client_config_id) REFERENCES acp_client_configs(config_id) ON DELETE RESTRICT')
          OR (conname = 'acp_sessions_client_config_id_external_session_id_key'
              AND pg_get_constraintdef(oid) = 'UNIQUE (client_config_id, external_session_id)'))) <> 2 THEN
        RAISE EXCEPTION 'Unified Sessions migration: unexpected closed ACP constraint definitions';
    END IF;

    FOR conflict IN
        SELECT * FROM (
            SELECT s.schedule_id, s.target_type, s.agent_id, a.root_agent_id, s.acp_session_id,
                   s.description, s.cron, s.trigger_at,
                   CASE
                       WHEN s.target_type = 'agent' AND a.agent_id IS NULL THEN 'missing agent'
                       WHEN s.target_type = 'agent' AND a.parent_agent_id IS NOT NULL THEN 'child agent'
                       WHEN s.target_type = 'acp_session' AND acp.acp_session_id IS NULL THEN 'missing ACP session'
                       WHEN ((s.target_type = 'agent' AND s.agent_id IS NOT NULL AND s.acp_session_id IS NULL)
                              OR (s.target_type = 'acp_session' AND s.acp_session_id IS NOT NULL AND s.agent_id IS NULL))
                           IS NOT TRUE
                           THEN 'invalid target shape'
                   END AS reason
            FROM schedules s
            LEFT JOIN agents a ON a.agent_id = s.agent_id
            LEFT JOIN acp_sessions acp ON acp.acp_session_id = s.acp_session_id
        ) AS audited
        WHERE reason IS NOT NULL ORDER BY schedule_id
    LOOP
        RAISE WARNING 'Schedule conflict: %', row_to_json(conflict);
        schedule_conflicts := schedule_conflicts + 1;
    END LOOP;
    IF schedule_conflicts <> 0 THEN
        RAISE EXCEPTION 'Unified Sessions migration: % invalid Schedule target(s); resolve the reported rows before retrying',
            schedule_conflicts;
    END IF;
END $$;

-- Match the names and definitions in PostgresSchema.kt and AcpPersistence.kt.
ALTER TABLE agents RENAME CONSTRAINT agents_check TO agents_root_shape_check;
ALTER TABLE agents ADD CONSTRAINT agents_agent_id_root_agent_id_key UNIQUE (agent_id, root_agent_id);

CREATE SEQUENCE acp_session_id_seq AS INTEGER START WITH 1 MINVALUE 1;
CREATE TABLE sessions (
    session_id BIGINT GENERATED BY DEFAULT AS IDENTITY (START WITH 1 MINVALUE 1) PRIMARY KEY CHECK (session_id >= 1),
    kind TEXT NOT NULL CHECK (kind IN ('built_in', 'acp')),
    root_agent_id INTEGER UNIQUE,
    acp_session_id INTEGER UNIQUE CHECK (acp_session_id >= 1),
    environment_id TEXT,
    client_config_id TEXT REFERENCES acp_client_configs(config_id) ON DELETE RESTRICT,
    name TEXT,
    cwd TEXT,
    archived BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMPTZ,
    updated_at TIMESTAMPTZ,
    CONSTRAINT sessions_built_in_root_fk
        FOREIGN KEY (root_agent_id, root_agent_id) REFERENCES agents(agent_id, root_agent_id) ON DELETE CASCADE,
    CONSTRAINT sessions_acp_client_pair_unique UNIQUE (acp_session_id, client_config_id),
    CONSTRAINT sessions_kind_shape_check CHECK (
        (kind = 'built_in' AND root_agent_id IS NOT NULL AND acp_session_id IS NULL
            AND environment_id IS NOT NULL AND client_config_id IS NULL)
        OR (kind = 'acp' AND acp_session_id IS NOT NULL AND root_agent_id IS NULL
            AND environment_id IS NULL AND client_config_id IS NOT NULL AND cwd IS NOT NULL
            AND created_at IS NOT NULL AND updated_at IS NOT NULL)
    )
);
CREATE INDEX idx_sessions_builtin_env_cwd_updated
    ON sessions(environment_id, cwd, updated_at DESC NULLS LAST, session_id DESC) WHERE kind = 'built_in';
CREATE INDEX idx_sessions_acp_client_cwd_updated
    ON sessions(client_config_id, cwd, updated_at DESC NULLS LAST, session_id DESC) WHERE kind = 'acp';
CREATE INDEX idx_sessions_archived_updated ON sessions(archived, updated_at DESC NULLS LAST, session_id DESC);

CREATE TABLE acp_session_runtime (
    acp_session_id INTEGER PRIMARY KEY,
    client_config_id TEXT NOT NULL,
    external_session_id TEXT NOT NULL CHECK (external_session_id !~ '^[[:space:]]*$'),
    last_config_json TEXT NOT NULL DEFAULT '[]',
    last_usage_json TEXT,
    CONSTRAINT acp_session_runtime_session_fk
        FOREIGN KEY (acp_session_id, client_config_id)
        REFERENCES sessions(acp_session_id, client_config_id) ON DELETE CASCADE,
    UNIQUE (client_config_id, external_session_id)
);

INSERT INTO sessions (kind, root_agent_id, environment_id, name, cwd, archived, created_at, updated_at)
SELECT 'built_in', a.agent_id, v.environment_id, v.name, v.cwd, a.completed, v.created_at, v.updated_at
FROM agents a JOIN session_catalog_view v ON v.root_agent_id = a.agent_id
WHERE a.parent_agent_id IS NULL;

INSERT INTO sessions (kind, acp_session_id, client_config_id, name, cwd, archived, created_at, updated_at)
SELECT 'acp', acp_session_id, client_config_id, NULLIF(title, ''), cwd, archived, created_at, updated_at
FROM acp_sessions;

INSERT INTO acp_session_runtime (acp_session_id, client_config_id, external_session_id, last_config_json, last_usage_json)
SELECT acp_session_id, client_config_id, external_session_id, last_config_json, last_usage_json
FROM acp_sessions;

DO $$
BEGIN
    IF (SELECT count(*) FROM sessions WHERE kind = 'built_in')
        <> (SELECT count(*) FROM agents WHERE parent_agent_id IS NULL) THEN
        RAISE EXCEPTION 'Unified Sessions migration: built-in backfill count mismatch';
    END IF;
    IF (SELECT count(*) FROM sessions WHERE kind = 'acp') <> (SELECT count(*) FROM acp_sessions)
        OR (SELECT count(*) FROM acp_session_runtime) <> (SELECT count(*) FROM acp_sessions) THEN
        RAISE EXCEPTION 'Unified Sessions migration: ACP backfill count mismatch';
    END IF;
END $$;

UPDATE agents SET completed = FALSE WHERE parent_agent_id IS NULL AND completed;
ALTER TABLE agents ADD CONSTRAINT agents_root_not_completed_check CHECK (parent_agent_id IS NOT NULL OR completed = FALSE);

-- setval is not transactional for existing sequences. This sequence was
-- created in this transaction and is removed outright if the cutover fails.
SELECT setval('acp_session_id_seq', COALESCE(max(acp_session_id), 0)::bigint + 1, FALSE)
FROM sessions WHERE kind = 'acp';

ALTER TABLE schedules ADD COLUMN session_id BIGINT;
UPDATE schedules sch SET session_id = s.session_id
FROM sessions s WHERE sch.target_type = 'agent' AND sch.agent_id = s.root_agent_id;
UPDATE schedules sch SET session_id = s.session_id
FROM sessions s WHERE sch.target_type = 'acp_session' AND sch.acp_session_id = s.acp_session_id;

DO $$
BEGIN
    IF (SELECT count(*) <> count(session_id) FROM schedules) THEN
        RAISE EXCEPTION 'Unified Sessions migration: Schedule backfill count mismatch';
    END IF;
END $$;

ALTER TABLE schedules
    DROP CONSTRAINT schedules_target_check,
    -- Dropping the old columns also drops their indexes and agent FK.
    DROP COLUMN target_type, DROP COLUMN agent_id, DROP COLUMN acp_session_id,
    ALTER COLUMN session_id SET NOT NULL,
    ADD CONSTRAINT schedules_session_id_fkey FOREIGN KEY (session_id) REFERENCES sessions(session_id) ON DELETE CASCADE;
CREATE INDEX idx_schedules_session_id ON schedules(session_id, trigger_at ASC NULLS LAST, schedule_id ASC);

ALTER TABLE acp_session_commits
    DROP CONSTRAINT acp_session_commits_acp_session_id_fkey,
    ADD CONSTRAINT acp_session_commits_acp_session_id_fkey
        FOREIGN KEY (acp_session_id) REFERENCES sessions(acp_session_id) ON DELETE CASCADE;
ALTER TABLE acp_submit_commands
    DROP CONSTRAINT acp_submit_commands_acp_session_id_fkey,
    ADD CONSTRAINT acp_submit_commands_acp_session_id_fkey
        FOREIGN KEY (acp_session_id) REFERENCES sessions(acp_session_id) ON DELETE CASCADE;

-- No CASCADE: unexpected dependencies must stop the cutover, not be discarded.
DROP TABLE session_catalog_view;
DROP TABLE acp_sessions;

CREATE VIEW session_catalog_view AS
SELECT root_agent_id, environment_id, name, cwd, created_at, updated_at
FROM sessions WHERE kind = 'built_in' OFFSET 0;

CREATE VIEW acp_sessions AS
SELECT s.acp_session_id, s.client_config_id, r.external_session_id, s.cwd, COALESCE(s.name, '') AS title,
       s.archived, r.last_config_json, r.last_usage_json, s.created_at, s.updated_at
FROM sessions s JOIN acp_session_runtime r ON r.acp_session_id = s.acp_session_id
WHERE s.kind = 'acp';

REVOKE ALL PRIVILEGES ON TABLE sessions, schedules, agent_await_deadlines, acp_session_runtime FROM PUBLIC;
COMMIT;
