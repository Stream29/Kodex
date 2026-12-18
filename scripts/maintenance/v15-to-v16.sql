-- Stop old writers and drain managed waits. Run as schema owner:
-- psql -X -v target_schema=public -f scripts/maintenance/v15-to-v16.sql
\set ON_ERROR_STOP on
BEGIN;
SET LOCAL search_path = pg_catalog, pg_temp;
SELECT set_config('search_path', format('%I, pg_catalog, pg_temp', :'target_schema'), true);
SELECT current_schema() = :'target_schema' AND current_schema() NOT IN ('pg_catalog','information_schema')
       AND current_schema() NOT LIKE 'pg\_%' AS valid_schema \gset
\if :valid_schema
\else
    DO $$ BEGIN RAISE EXCEPTION 'Invalid or inaccessible target schema'; END $$;
\endif
LOCK TABLE schema_version IN ACCESS EXCLUSIVE MODE;
SELECT count(*) = 1 AND bool_and(singleton IS TRUE AND version = 16) AS already_current FROM schema_version \gset
\if :already_current
    COMMIT;
\else
DO $$ BEGIN
    IF (SELECT count(*) FROM schema_version) <> 1 OR NOT EXISTS (
        SELECT FROM schema_version WHERE singleton IS TRUE AND version = 15
    ) THEN
        RAISE EXCEPTION 'Expected a single schema version 15 row';
    END IF;
END $$;
LOCK TABLE schedules, scheduled_jobs, event_awaits, dynamic_events, event_interests, pg_wakeup_outbox
    IN SHARE ROW EXCLUSIVE MODE;
DO $$
DECLARE invalid_id bigint;
BEGIN
    SELECT s.schedule_id INTO invalid_id FROM schedules s
    LEFT JOIN scheduled_jobs j ON j.kind = 'schedule.fire' AND j.job_key = s.schedule_id::text
    WHERE j.spec_type IS NULL OR j.spec_type NOT IN ('one_shot', 'cron')
    LIMIT 1;
    IF FOUND THEN RAISE EXCEPTION 'Missing or invalid schedule.fire job for schedule %', invalid_id; END IF;
END $$;
ALTER TABLE schedules
    ADD COLUMN message TEXT,
    ADD COLUMN enabled BOOLEAN NOT NULL DEFAULT TRUE,
    ADD COLUMN trigger_kind TEXT,
    ADD COLUMN trigger_at TIMESTAMPTZ,
    ADD COLUMN cron TEXT,
    ADD COLUMN zone_id TEXT,
    ADD COLUMN fire_seq BIGINT NOT NULL DEFAULT 0;
UPDATE schedules s SET
    message = s.description,
    enabled = TRUE,
    trigger_kind = j.spec_type,
    trigger_at = CASE WHEN j.spec_type = 'one_shot' THEN j.scheduled_at END,
    cron = CASE WHEN j.spec_type = 'cron' THEN j.cron END,
    zone_id = CASE WHEN j.spec_type = 'cron' THEN j.zone_id END,
    fire_seq = GREATEST(0, COALESCE(j.fire_seq - 1, 0))
FROM scheduled_jobs j WHERE j.kind = 'schedule.fire' AND j.job_key = s.schedule_id::text;
ALTER TABLE schedules
    ALTER COLUMN message SET NOT NULL,
    ALTER COLUMN trigger_kind SET NOT NULL,
    ADD CONSTRAINT schedules_trigger_kind_check CHECK (trigger_kind IN ('one_shot', 'cron')),
    ADD CONSTRAINT schedules_fire_seq_check CHECK (fire_seq >= 0),
    ADD CONSTRAINT schedules_trigger_shape_check CHECK (
        (trigger_kind = 'one_shot' AND trigger_at IS NOT NULL AND isfinite(trigger_at) AND cron IS NULL AND zone_id IS NULL)
        OR (trigger_kind = 'cron' AND trigger_at IS NULL AND cron IS NOT NULL AND zone_id IS NOT NULL)
    );

-- Removing an unresolved wait cascades all its interests, including its private timeout.
CREATE TEMP TABLE retired_schedule_waits ON COMMIT DROP AS
SELECT DISTINCT w.await_id FROM event_awaits w
JOIN event_interests i USING (await_id)
JOIN dynamic_events e USING (event_id)
WHERE w.result_json IS NULL AND e.event_id LIKE 'schedule:%:fired:%' AND e.occurred_at IS NULL;
DELETE FROM scheduled_jobs j USING retired_schedule_waits w
WHERE j.kind = 'await.expire' AND j.job_key = w.await_id::text;
DELETE FROM event_awaits w USING retired_schedule_waits r WHERE w.await_id = r.await_id;
DELETE FROM event_interests WHERE owner_agent_id IS NOT NULL AND event_id LIKE 'schedule:%:fired:%';
DELETE FROM dynamic_events e
WHERE e.occurred_at IS NULL AND (
    e.event_id LIKE 'schedule:%:fired:%'
    OR e.event_id IN (SELECT 'await:' || await_id::text || ':timeout' FROM retired_schedule_waits)
)
AND NOT EXISTS (SELECT FROM event_interests i WHERE i.event_id = e.event_id)
AND NOT EXISTS (SELECT FROM pg_wakeup_outbox o WHERE o.event_id = e.event_id);
UPDATE schema_version SET version = 16 WHERE singleton IS TRUE AND version = 15;
COMMIT;
\endif
