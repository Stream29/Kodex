# Deploy PostgreSQL schema v6

Keep the backend and all other database writers stopped throughout the cutover. Drain admitted turns and controls first, stop admission (including schedules), and verify the target schema and a restorable backup. Old writers may still generate provider-less snapshots and must not run against v6.

1. If starting with the v3 Agent layout, run `agent-control-settlements.sql` to reach v4.
2. If starting with v4, run `agent-cwd-and-provider-config.sql`. It moves each explicit `runner.providerId` into the nested `providerConfig` and derives the current projection. It does not choose a provider for historical omissions.
3. Run `psql -X -d <verified-database> -v target_schema=<backend-schema> -f require-responses-provider-id.sql`. A nonzero invalid count aborts without changing data. Verify the intended historical binding for this database before retrying with `-v backfill_provider_id=<id>`. The script only backfills invalid bindings and never rewrites a valid explicit ID. It leaves all global creation preferences and disabled tool routes alone.
4. Once v6 commits, start the matching strict backend. Do not restart a v5 writer. Inspect session reads and confirm creation with no provider override selects a valid binding (or rejects cleanly when no provider is configured).

The migrations use one transaction per version step. A v6 retry is a no-op. The new checks validate ID shape, not existence in `cloud_providers`: removing an upstream must not invalidate history.
