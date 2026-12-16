-- Included within the v11-to-v12 transaction; historical payloads stay intact.
LOCK TABLE sessions, schedules IN ACCESS EXCLUSIVE MODE;

DO $$
DECLARE problem integer;
BEGIN
    WITH RECURSIVE trees AS (
        SELECT agent_id, agent_id AS root_id FROM agents WHERE parent_agent_id IS NULL
        UNION ALL
        SELECT a.agent_id, t.root_id FROM agents a JOIN trees t ON t.agent_id = a.parent_agent_id
    )
    SELECT a.agent_id INTO problem
    FROM agents a LEFT JOIN trees t USING (agent_id)
    WHERE a.root_agent_id IS DISTINCT FROM t.root_id
    ORDER BY a.agent_id LIMIT 1;
    IF FOUND THEN RAISE EXCEPTION 'Agent % has an invalid or inconsistent parent chain', problem; END IF;

    SELECT a.agent_id INTO problem
    FROM agents a LEFT JOIN sessions s ON s.root_agent_id = a.agent_id
    WHERE a.parent_agent_id IS NULL AND s.root_agent_id IS NULL
    ORDER BY a.agent_id LIMIT 1;
    IF FOUND THEN RAISE EXCEPTION 'Root agent % is missing its session directory row', problem; END IF;

    SELECT s.root_agent_id INTO problem
    FROM sessions s WHERE s.archived_at IS NOT NULL
    AND EXISTS (SELECT 1 FROM schedules sc WHERE sc.root_agent_id = s.root_agent_id)
    ORDER BY s.root_agent_id LIMIT 1;
    IF FOUND THEN RAISE EXCEPTION 'Root agent % is archived and also has a user schedule', problem; END IF;
END $$;

ALTER TABLE agents ADD COLUMN session_type text,
    ADD COLUMN name text, ADD COLUMN created_at timestamptz,
    ADD COLUMN updated_at timestamptz, ADD COLUMN archived_at timestamptz;

UPDATE agents a SET session_type = CASE
    WHEN s.archived_at IS NOT NULL THEN 'Root.Archived'
    WHEN EXISTS (SELECT 1 FROM schedules sc WHERE sc.root_agent_id = a.agent_id) THEN 'Root.Scheduled'
    ELSE 'Root.Active' END,
    name = s.name, created_at = s.created_at, updated_at = s.updated_at, archived_at = s.archived_at
FROM sessions s WHERE s.root_agent_id = a.agent_id;

UPDATE agents a SET session_type = 'Subagent', name = (
    SELECT c.payload_json::jsonb ->> 'name'
    FROM agent_commits c WHERE c.agent_id = a.agent_id AND c.type = 'settings_snapshot'
    ORDER BY c.commit_index DESC, c.ordinal DESC LIMIT 1
) WHERE a.parent_agent_id IS NOT NULL;

ALTER TABLE agents ALTER COLUMN session_type SET NOT NULL,
    ADD CONSTRAINT agents_session_type_check CHECK (
        session_type IN ('Subagent', 'Root.Active', 'Root.Scheduled', 'Root.Archived')
        AND ((session_type = 'Subagent') = (parent_agent_id IS NOT NULL))
        AND ((session_type = 'Root.Archived') = (archived_at IS NOT NULL))
        AND agent_id IS DISTINCT FROM parent_agent_id
    );

-- Keep the view's OID and grants while switching its underlying directory.
CREATE OR REPLACE VIEW session_catalog_view AS
SELECT a.agent_id AS root_agent_id, a.cwd_environment, a.cwd_path, a.provider_config,
       a.name, a.archived_at, lower(split_part(a.session_type, '.', 2)) AS session_lifecycle,
       (agent_history_frontier(a.agent_id) = 'error') AS frontier_is_error,
       a.created_at, a.updated_at, a.session_type
FROM agents a CROSS JOIN (SELECT 1) AS read_only
WHERE a.parent_agent_id IS NULL;

ALTER TABLE schedules DROP CONSTRAINT schedules_root_agent_id_fkey,
    ADD CONSTRAINT schedules_root_agent_id_fkey FOREIGN KEY (root_agent_id) REFERENCES agents(agent_id) ON DELETE CASCADE;
CREATE FUNCTION require_schedule_root_agent() RETURNS trigger
LANGUAGE plpgsql SET search_path FROM CURRENT AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM agents WHERE agent_id = NEW.root_agent_id AND parent_agent_id IS NULL) THEN
        RAISE foreign_key_violation USING MESSAGE = format('Schedule target %s is not a root agent', NEW.root_agent_id);
    END IF;
    RETURN NEW;
END; $$;
CREATE TRIGGER schedules_require_root_agent
    BEFORE INSERT OR UPDATE OF root_agent_id ON schedules
    FOR EACH ROW EXECUTE FUNCTION require_schedule_root_agent();
DROP TABLE sessions;
ALTER TABLE agents DROP COLUMN root_agent_id;
CREATE INDEX idx_agents_parent ON agents(parent_agent_id, agent_id) WHERE parent_agent_id IS NOT NULL;
CREATE INDEX idx_agents_unarchived_updated ON agents(updated_at DESC NULLS LAST, agent_id DESC)
    WHERE parent_agent_id IS NULL AND archived_at IS NULL;
