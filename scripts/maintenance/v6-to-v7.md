# PostgreSQL v6 → v7: stopped-writer cutover

Use `v6-to-v7.sql` once on the v6 schema from Kodex v0.13.1. It does not upgrade an earlier schema or an already v7 schema. The migration takes exclusive locks and rewrites commit rows; plan downtime and sufficient disk and WAL capacity.

## Drain v6 before stopping it

1. Close admission of new turns, controls, and other writes. Pause sources that can enqueue work (including schedules) without disabling the v6 workers that must finish draining. Allow the event or operator input needed to settle already accepted work.
2. Let active turns finish or cancel through v6. Resolve or explicitly clear armed `await_event` calls through v6 so their pending snapshots and deadline projections are both updated. Reconcile accepted controls and record any unresolved receipts before dropping the v6 settlement table. Do not delete queue entries or a deadline row as a substitute for settling work.
3. Check the configured v6 Redis database and namespace. Use `SCAN` for `<prefix>:{*}:turn`, `<prefix>:{*}:controls`, and `<prefix>:{*}:stopped_inputs`; no live lease or queued entries may remain (`EXISTS` for leases, `LLEN` for lists). Check that the v6 wakeup consumer has finished outstanding work, including pending and undelivered entries. A wakeup stream can retain already acknowledged history. Do not flush shared Redis.
4. Stop **all** v6 writers, including backend replicas, watchdogs, schedule runners and maintenance jobs. Recheck the Redis drain and run the queries below in the target PostgreSQL schema. Both must return no rows. The script also refuses a live armed snapshot even if its projection is missing. If fences remain, reconcile them in v6; do not force migration past this check.

```sql
SELECT agent_id FROM agents WHERE owner_lease_id IS NOT NULL;
SELECT agent_id, snapshot_commit_index, call_id, deadline FROM agent_await_deadlines;
```

## Migrate and verify before reopening writes

1. Take a restorable, quiescent v6 backup and retain the drained Redis state for rollback. Rehearse against an isolated PostgreSQL 17 copy before the cutover.
2. Run as the application schema owner. Supply the actual read-only login name if it differs from `kodex_sql_ro`. Use a dedicated non-owner login without inherited access to internal tables.

   ```sh
   psql -X "$DATABASE_URL" \
       -v target_schema=kodex -v read_only_role=kodex_sql_ro \
       -f scripts/maintenance/v6-to-v7.sql
   ```

   This is a single transaction. It assigns zero-based ordinals within each legacy `(agent_id, commit_index)` group in existing `type` sort order. It extracts eligible Responses and ACP cursors from the latest surviving settings into a commit after that Agent’s timeline head. A later checkpoint or model output invalidates a snapshot’s cursor; a newer blank cursor does not revive an older one. V6 does not store a snapshot’s revert generation, so Agents with `cache_nonce > 1` restart from durable history instead of reusing a potentially stale provider cursor. Historical settings retain their configuration, but no longer carry continuation fields.
3. Verify `schema_version = 7`, run the v7 startup schema check and read back Responses, ACP, and AskUser history. Verify a public `agent_timeline_preview_view` query as the SQL login and confirm PostgreSQL denies `SELECT` on `event_promises`, `await_select_groups`, `pending_event_waiters`, and `pg_wakeup_outbox`. `schedules` remains private. Verify the v7 workers are configured not to consume v6 queue state, then admit new writes.

If the transaction fails, correct the cause before retrying; its DDL and data changes roll back together. If it succeeds but verification fails, keep writes closed. To return to v6, restore the matching v6 backup and drained Redis state; do not start v6 against v7 or rerun the migration. Once v7 accepts writes, restoring v6 would discard that new work and requires a separate recovery decision.
