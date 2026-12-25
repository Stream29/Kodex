-- Optional v20 read index. Install as owner in one READ COMMITTED transaction,
-- with search_path set to the target schema, pg_temp. Lock before backfilling.
CREATE TABLE subagent_directory (
    agent_id INTEGER PRIMARY KEY REFERENCES agents(agent_id) ON DELETE CASCADE,
    parent_agent_id INTEGER,
    child_count BIGINT NOT NULL DEFAULT 0 CHECK (child_count >= 0),
    activity_at TIMESTAMPTZ,
    awaiting BOOLEAN NOT NULL DEFAULT FALSE
);
REVOKE ALL ON subagent_directory FROM PUBLIC;

-- Only the latest pending snapshot determines await_pending (including mixed tools).
-- Never walk state commits to update the directory. Both probes use v20 indexes.
CREATE FUNCTION subagent_head(target INTEGER)
RETURNS TABLE (activity_at TIMESTAMPTZ, awaiting BOOLEAN)
LANGUAGE sql STABLE SET search_path FROM CURRENT AS $$
    SELECT (SELECT created_at FROM agent_commits WHERE agent_id = target
            ORDER BY commit_index DESC, part_index DESC LIMIT 1),
           COALESCE(bool_and(COALESCE(item->>'type', '') IN ('await_event', 'spawn_terminal_await')), FALSE)
    FROM (SELECT payload FROM agent_commits
          WHERE agent_id = target AND commit_type = 'Snapshot.PendingTools'
          ORDER BY commit_index DESC, part_index DESC LIMIT 1) latest
    CROSS JOIN LATERAL jsonb_array_elements(latest.payload->'items') item;
$$;
REVOKE ALL ON FUNCTION subagent_head(INTEGER) FROM PUBLIC;

INSERT INTO subagent_directory (agent_id, parent_agent_id, child_count, activity_at, awaiting)
SELECT a.agent_id, a.parent_agent_id, COALESCE(c.n, 0), h.activity_at, COALESCE(h.awaiting, FALSE)
FROM agents a
LEFT JOIN (SELECT parent_agent_id, count(*) AS n FROM agents
           WHERE parent_agent_id IS NOT NULL GROUP BY parent_agent_id) c ON c.parent_agent_id = a.agent_id
LEFT JOIN LATERAL subagent_head(a.agent_id) h ON a.parent_agent_id IS NOT NULL;

CREATE INDEX idx_subagent_waiting ON subagent_directory (parent_agent_id, agent_id) WHERE awaiting;
CREATE INDEX idx_subagent_history ON subagent_directory
    (parent_agent_id, activity_at DESC NULLS LAST, agent_id DESC) WHERE NOT awaiting AND parent_agent_id IS NOT NULL;

-- Insert the whole statement's identities first: a parent and child can arrive together.
-- The FK removes deleted rows. Counts change only on membership changes, not on commits.
CREATE FUNCTION subagent_membership_changed() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path FROM CURRENT AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        INSERT INTO subagent_directory (agent_id, parent_agent_id)
        SELECT agent_id, parent_agent_id FROM added;
        UPDATE subagent_directory d SET child_count = d.child_count + c.n
        FROM (SELECT parent_agent_id, count(*) AS n FROM added GROUP BY parent_agent_id) c
        WHERE d.agent_id = c.parent_agent_id;
    ELSIF TG_OP = 'DELETE' THEN
        UPDATE subagent_directory d SET child_count = d.child_count - c.n
        FROM (SELECT parent_agent_id, count(*) AS n FROM removed GROUP BY parent_agent_id) c
        WHERE d.agent_id = c.parent_agent_id;
    ELSE
        UPDATE subagent_directory SET child_count = child_count - 1 WHERE agent_id = OLD.parent_agent_id;
        UPDATE subagent_directory SET child_count = child_count + 1 WHERE agent_id = NEW.parent_agent_id;
        UPDATE subagent_directory d SET parent_agent_id = NEW.parent_agent_id,
            activity_at = h.activity_at, awaiting = h.awaiting
        FROM subagent_head(NEW.agent_id) h WHERE d.agent_id = NEW.agent_id;
    END IF;
    RETURN NULL;
END;
$$;
REVOKE ALL ON FUNCTION subagent_membership_changed() FROM PUBLIC;
CREATE TRIGGER subagent_added AFTER INSERT ON agents REFERENCING NEW TABLE AS added
    FOR EACH STATEMENT EXECUTE FUNCTION subagent_membership_changed();
CREATE TRIGGER subagent_removed AFTER DELETE ON agents REFERENCING OLD TABLE AS removed
    FOR EACH STATEMENT EXECUTE FUNCTION subagent_membership_changed();
CREATE TRIGGER subagent_moved AFTER UPDATE OF parent_agent_id ON agents
    FOR EACH ROW WHEN (OLD.parent_agent_id IS DISTINCT FROM NEW.parent_agent_id)
    EXECUTE FUNCTION subagent_membership_changed();

-- Transition tables collapse multi-part appends, copies and truncation of a suffix.
-- Serialize per agent before taking a fresh snapshot of its two history boundaries.
CREATE FUNCTION subagent_history_changed() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path FROM CURRENT AS $$
DECLARE
    target INTEGER;
BEGIN
    IF TG_OP = 'TRUNCATE' THEN
        UPDATE subagent_directory SET activity_at = NULL, awaiting = FALSE
        WHERE activity_at IS NOT NULL OR awaiting;
        RETURN NULL;
    END IF;
    FOR target IN SELECT DISTINCT agent_id FROM changed ORDER BY agent_id LOOP
        PERFORM 1 FROM subagent_directory WHERE agent_id = target AND parent_agent_id IS NOT NULL FOR UPDATE;
        IF FOUND THEN
            UPDATE subagent_directory d SET activity_at = h.activity_at, awaiting = h.awaiting
            FROM subagent_head(target) h WHERE d.agent_id = target
              AND (d.activity_at, d.awaiting) IS DISTINCT FROM (h.activity_at, h.awaiting);
        END IF;
    END LOOP;
    RETURN NULL;
END;
$$;
REVOKE ALL ON FUNCTION subagent_history_changed() FROM PUBLIC;
CREATE TRIGGER subagent_appended AFTER INSERT ON agent_commits REFERENCING NEW TABLE AS changed
    FOR EACH STATEMENT EXECUTE FUNCTION subagent_history_changed();
CREATE TRIGGER subagent_reverted AFTER DELETE ON agent_commits REFERENCING OLD TABLE AS changed
    FOR EACH STATEMENT EXECUTE FUNCTION subagent_history_changed();
CREATE TRIGGER subagent_rewritten AFTER UPDATE ON agent_commits REFERENCING NEW TABLE AS changed
    FOR EACH STATEMENT EXECUTE FUNCTION subagent_history_changed();
CREATE TRIGGER subagent_reassigned AFTER UPDATE ON agent_commits REFERENCING OLD TABLE AS changed
    FOR EACH STATEMENT EXECUTE FUNCTION subagent_history_changed();
CREATE TRIGGER subagent_history_cleared AFTER TRUNCATE ON agent_commits
    FOR EACH STATEMENT EXECUTE FUNCTION subagent_history_changed();
ANALYZE subagent_directory;
