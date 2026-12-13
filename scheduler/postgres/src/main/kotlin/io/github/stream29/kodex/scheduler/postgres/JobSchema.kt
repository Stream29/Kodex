package io.github.stream29.kodex.scheduler.postgres

import java.util.Collections

internal const val Scheduled = "scheduled"
internal const val Claimed = "claimed"
internal const val DeadLetter = "dead_letter"
internal const val OneShot = "one_shot"
internal const val Cron = "cron"
internal const val FixedDelay = "fixed_delay"
internal const val Ticket = "nextval('scheduler_ticket_seq'::regclass)"

internal val jobDdl: List<String> = Collections.unmodifiableList(listOf(
    "CREATE SEQUENCE scheduler_ticket_seq AS bigint NO CYCLE",
    """
    CREATE TABLE scheduled_jobs (
        kind TEXT COLLATE "C" NOT NULL,
        job_key TEXT COLLATE "C" NOT NULL,
        payload_json TEXT NOT NULL,
        revision BIGINT NOT NULL CHECK (revision > 0),
        fire_seq BIGINT NOT NULL CHECK (fire_seq > 0),
        spec_type TEXT NOT NULL,
        cron TEXT,
        zone_id TEXT,
        interval_us BIGINT,
        scheduled_at TIMESTAMPTZ NOT NULL CHECK (isfinite(scheduled_at)),
        ready_at TIMESTAMPTZ NOT NULL CHECK (isfinite(ready_at) AND ready_at >= scheduled_at),
        status TEXT NOT NULL,
        lease_owner BIGINT,
        lease_until TIMESTAMPTZ,
        attempt INTEGER NOT NULL CHECK (attempt >= 0 AND attempt <= max_attempts),
        max_attempts INTEGER NOT NULL CHECK (max_attempts > 0),
        last_error TEXT,
        PRIMARY KEY (kind, job_key),
        CHECK (
            (spec_type = '$OneShot' AND cron IS NULL AND zone_id IS NULL AND interval_us IS NULL)
            OR (spec_type = '$Cron' AND cron IS NOT NULL AND zone_id IS NOT NULL AND interval_us IS NULL)
            OR (spec_type = '$FixedDelay' AND cron IS NULL AND zone_id IS NULL AND interval_us IS NOT NULL AND interval_us > 0)
        ),
        CHECK (
            (status = '$Scheduled' AND lease_owner IS NULL AND lease_until IS NULL AND attempt < max_attempts)
            OR (status = '$Claimed' AND lease_owner IS NOT NULL AND lease_owner > 0
                AND lease_until IS NOT NULL AND isfinite(lease_until) AND attempt > 0)
            OR (status = '$DeadLetter' AND lease_owner IS NULL AND lease_until IS NULL
                AND attempt > 0 AND last_error IS NOT NULL)
        )
    )
    """.trimIndent(),
    "CREATE INDEX idx_jobs_due ON scheduled_jobs (ready_at, kind, job_key) WHERE status = '$Scheduled'",
    "CREATE INDEX idx_jobs_expired ON scheduled_jobs (lease_until, kind, job_key) WHERE status = '$Claimed'",
    "CREATE INDEX idx_jobs_dead ON scheduled_jobs (kind, job_key) WHERE status = '$DeadLetter'",
))
