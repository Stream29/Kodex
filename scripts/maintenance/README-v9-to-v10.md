# PostgreSQL v9 -> v10: Unified Dynamic Event Ledger, L0 Scheduler, Turn Barrier, and Built-In Await Cutover

> **Historical Archive Note (TO42)**: `export-v9-migration-manifest.py`, `site-v11.py`, `watch-v11.py`, `verify-drained-v9/verify-drained-v9.py`, and `ingress-v11*` were retired from current HEAD under TO42; only the frozen `.sql` files remain in `scripts/maintenance/`. To inspect or reproduce this historical v9→v10/v11 cutover, extract those helper scripts from the original pre-TO42 `RELEASE_COMMIT` in Git history (`git archive`), not from current HEAD.

Historically, `export-v9-migration-manifest.py` (from pre-TO42 Git history) was used together with `v9-to-v10.sql` **once** on a quiescent v9 schema before starting a v10 Cloud Backend. `v9-to-v10.sql` locks `schema_version` (`version = 9`) and fails closed on earlier schemas, already-v10 schemas, missing/stale manifests, undrained obligations, or privilege drift.

Choose the target before stopping writers:

- **v10 only:** follow sections 1–4 and start a matching v10 backend.
- **v11:** rehearse both steps on a non-empty, isolated PostgreSQL 17 schema and matching Redis first. In production run v9 → v10 → v11 in **one outage, two separate transactions**. At v10 perform only the read-only checks in section 4, then continue to section 5. Do not start any backend or reopen traffic between scripts.

## What Changes in v10

- **Turn write barrier & completion epoch on `agents`**: adds `completion_epoch BIGINT NOT NULL DEFAULT 0`, `stopped_through BIGINT NOT NULL DEFAULT 0`, `active_lease_id TEXT`, `agents_turn_barrier_check` (`NOT VALID` -> backfilled `stopped_through = turn_clock, active_lease_id = NULL` -> `VALIDATE CONSTRAINT`), and partial index `idx_agents_unclosed_turn`.
- **Idempotent Owner-body deduplication on `agent_commits`**: adds nullable `source_event_id TEXT COLLATE "C"` (no FK to `dynamic_events`; historical rows stay `NULL`) and partial unique index `idx_agent_commits_source_event`.
- **Four new core private tables + three non-cyclic standalone sequences**:
  - `scheduled_jobs` + `scheduler_ticket_seq` (L0 PostgreSQL scheduler kernel)
  - `dynamic_events` + `event_awaits` + `event_interests`
  - `terminal_ref_seq` (reversible RFC 9562 UUIDv8 terminal references; high-water mark advanced from existing Kodex v8 refs while skipping legacy random v4 UUIDs) and `event_await_id_seq` (Home-monotonic `AwaitId`)
- **`schedules` cutover**: migrates every active schedule (`trigger_at` non-null finite; cron syntax + IANA timezone validated against `pg_catalog.pg_timezone_names` and L0 `TimeZone.of`, rejecting `localtime`/`posixrules`) to L0 `scheduled_jobs` (`kind = 'schedule.fire'`, `fire_seq = 1`, original `trigger_at` preserved) + Pending `schedule:<id>:fired:1` with root Owner interest; then drops `schedules.trigger_at`, `schedules.cron`, and `idx_schedules_trigger_at`, rebuilding `idx_schedules_root_agent_id(root_agent_id, schedule_id)`.
- **Pure immediate `pg_wakeup_outbox` Relay**: verifies and removes audited v9 `await_timeout` rows (never by command-ID prefix), drops `deliver_after` and `idx_pg_wakeup_outbox_deliver_after`, adds `event_id`, `claim_token`, `claim_until`, `attempts`, `next_attempt_at`, `not_after_ms`, `dead_letter_error`, and live/dead-letter indexes.
- **Least-privilege security boundary**: revokes `PUBLIC` and `read_only_role` access from all `CorePrivateTables` (`scheduled_jobs`, `dynamic_events`, `event_awaits`, `event_interests`, `sessions`, `schedules`, `pg_wakeup_outbox`), `schema_version`, any `CloudAuthTables`, and **all sequences** in the target schema, and verifies effective (including inherited) privileges by namespace/relation OID inside the migration transaction.

---

## Stage the v11 upgrade before the outage

Use the verified **target** all-in-one backend JAR, not the installed v9 JAR. From the product repository, export the maintenance files from the same pinned commit as the JAR. Keep the directory structure for `\ir` in `v10-to-v11.sql`. Use a private directory outside the checkout that survives loss of the operating terminal.

```bash
set -euo pipefail
umask 077
stage=$(mktemp -d "${MAINTENANCE_ROOT:?}/upgrade.XXXXXXXX")
git archive "${RELEASE_COMMIT:?}" scripts/maintenance/{watch-v11.py,site-v11.py,export-v9-migration-manifest.py,v9-to-v10.sql,v10-to-v11.sql} \
    scripts/maintenance/verify-drained-v9/verify-drained-v9.py \
    backend/persistence/src/main/resources/cloud-v11.sql | tar -xf - -C "$stage"
export KODEX_MIGRATION_CLASSPATH="${VERIFIED_TARGET_JAR:?}" # absolute path, Java 25 via JAVA_HOME
cd "$stage"
python3 scripts/maintenance/export-v9-migration-manifest.py --preflight-v11
```

This standalone check reads the three SQL inputs and invokes both JVM bridges with synthetic input, without opening either store. It does not validate SQL semantics or the freeze. Rehearse the two transactions using the staged files and a restored, anonymized pair. Repeat preflight from the supervisor's actual execution context before closing ingress.

### macOS takeover from outside Kodex Home

Use a stable, absolute maintenance root, a logged-in GUI session that will remain open, and an external administrative terminal. `watch-v11.py` submits a single-use launchd job; it does not install a LaunchAgent. Supply **all** old GUI-domain writer labels with repeated `--writer` flags. The site driver must fence any other writers and prevent independent bootstrap, login or reboot during the window. `bootout --wait` removes KeepAlive jobs for this session; it is not a persistent disable.

```bash
# From the staged directory; use the digest from the independently verified release sums.
window="$stage/window"
python3 scripts/maintenance/watch-v11.py --work "$window" \
    --jar "$VERIFIED_TARGET_JAR" --sha256 "${VERIFIED_TARGET_SHA256:?}" \
    --site "${SITE_JSON:?}" --writer "${OLD_WRITER_LABEL:?}" \
    --timeout "${WINDOW_SECONDS:?}"
cat "$window/status.json"
```

Submission is not takeover. Inspect `status.json` from the external terminal. Require `phase=await-takeover`, `exit=null`, the pinned digest and sufficient remaining time. Verify the unit and PID with `launchctl print "$unit"` using the emitted `gui/…/…` target. After the operator's last reply and handoff, write the observed freeze ID atomically **once**:

```bash
printf '%s\n' "${TAKEOVER_FREEZE_ID:?}" > "$window/proceed.tmp"
mv "$window/proceed.tmp" "$window/proceed"
```

`site-v11.py` is the bundled driver. The supervisor pins a private mode-0600 JSON file by digest. Only `PATH` and `JAVA_HOME` are copied from the submitter. Put PG17 and Redis tools on PATH. Supply these actual site values, outside the checkout and Home:

- `host`, `port`, `database`, `schema`, `owner`, `passfile` (absolute libpq file), `app_role`, `read_only_role` as described in section 3. Use the original `schema_version` owner for both SQL transactions; no CREATEDB grant is needed. Provide separate `maintenance_user`, `maintenance_passfile` and `maintenance_db` (not the application database) on that PG17 cluster for temporary database creation, owner-preserving restore and recovery. This operator needs CREATEDB, permission to recreate the original ownership and ACLs and access to the scratch database. The ordinary owner must be able to read the restored objects. PG17 public-schema restores retain the template default grants and replay the archive ACLs. The driver requires exclusive client access to the application database after shutdown.
- `redis_url`, `turn_prefix`, `terminal_prefix`, `dedicated_redis: true`. Use a dedicated instance: `redis-cli --rdb` snapshots the entire server, not just the selected logical database. Ensure replication backup access and a matching local Redis version. Provide `redis_dir`, `redis_label` and `redis_plist` for the dedicated local Redis 8 service. Recovery requires standard multipart AOF names (`appendonlydir`, `appendonly.aof`). Verification loads a copy of the RDB in a private socket-only instance, enables AOF, waits for the rewrite, then removes the scratch RDB and checks the FIFO again after an AOF-only restart.
- `old_jar` (stable live file, separate from the staged target), `old_sha256`, `old_version`, `target_version`, `backend_plist` (matches the first writer), `backend_url` (same trusted HTTPS origin as the public gate), `launcher` (absolute stable thin launcher), `zone` (original IANA zone), optionally `schedule_zones` (array of `id=zone`), `audited_monotonic_clock` or `audited_undelivered_outbox_ids` (comma-separated, subject to section 2 evidence).
- `upstream_mtls`: the actual private Jetty `port` on `127.0.0.1` and absolute `server_ca`, `client_cert`, `client_key` paths (server trust and the same approved client credentials as the front door). The server certificate must verify for `127.0.0.1`. Pin it for both the target's `KODEX_INGRESS_CERT` mode and the v9 rollback overlay; the key stays local. After each startup and before reopening, require rejection without a certificate and direct readiness with the approved certificate. Readiness through the front door alone does not satisfy this gate.
- `close_ingress`, `verify_closed`, `reopen`, `verify_open`: four argv arrays `[absolute node, absolute ingress-v11.mjs, action, absolute dir]` with the same paths and the key as the literal action. All inherit the same `FREEZE_ID` (32 lowercase hex characters). The closed probe runs before unloading, with writers absent and after restart. Close new requests while preserving existing drain channels. A direct Jetty listener bypassing the gate is a blocker. The isolated `ingress-v11` fixture is not a live controller.
- `verify_drained`: `[absolute python3, absolute $stage/scripts/maintenance/verify-drained-v9/verify-drained-v9.py, absolute private JVM directory, instance generation]`. Use the running JVM's per-start directory and 32 lowercase hex generation. Its `instance` file must contain exactly `<generation> <pid>\n`, with the PID of the first `--writer` launchd job. The driver checks both fields at preflight, before publishing `request`, and after the final drain checks. The launch script must `exec` the JVM so its PID matches the job.

While holding the schedule lock, after the first successful PG/Redis audit, the site driver atomically publishes `request` containing exactly the 32 ASCII bytes of `FREEZE_ID` without a newline. Existing requests block the window; never replace or delete one to retry. The verifier only reads, waits for this freeze and generation, and exits zero only with positive evidence that pre-gate direct connections are gone, retained channels cannot create new work, and no JVM dispatch or transfer/report slots remain. The site driver then rechecks the gate and both stores before unloading writers. Missing evidence or an interrupted request leaves ingress closed; inspect the original JVM state before recovery.
- `launcher_cache`: absolute existing cache root of the actual daemon account (`KODEX_CACHE_DIR`, otherwise its `$HOME/.kodex/cache`). Confirm the path against the service's running core and the stable launcher's `launcher status` for the normalized `backend_url`. Exclude concurrent cache updates, pruning and daemon restarts during handoff. The supervisor and reconnect check explicitly pin this same directory.
- `expected_environments`: a private JSON object mapping the five independently recorded stable environment IDs to their distinct usable display names (including overrides). `command_admission_namespace`: the v11 backend's `--command-admission-namespace` value (`default` if unchanged). Preflight checks the v9 registration and absence of preexisting v11 owners. Do not derive the expected set from the post-upgrade response.
- `old_command_admission_namespace`: the actual 0.14.4 writer's `--command-admission-namespace` / `KODEX_COMMAND_ADMISSION_NAMESPACE` (`default` only when confirmed). Likewise pin `turn_prefix` to the effective old `--turn-key-prefix` / `KODEX_TURN_KEY_PREFIX`; confirm all old writers share the supplied Redis instance and key spaces. Set `h2_cutover_reserve_seconds` to the time needed after the TTL wait for freeze, backup, restore verification, migration and handoff. The driver reports only counts and maximum remaining TTLs, and refuses to close ingress if the sampled wait plus reserve cannot fit the remaining deadline.

Use the historical `ingress-v11.md` contract (from the pre-TO42 Git commit) for both activation and recovery. The maintenance host must resolve that same origin exclusively to `127.0.0.1` or `::1`, connect directly to the gate and trust its certificate in both Python and Darwin. Keep mTLS from the gate to private Jetty. No local forwarding proxy, public hairpin, PAC, redirect, alternate origin, bare Jetty access or TLS bypass. Set `--cli-release-base-url=` for embedded assets. Only after bootstrap, allow the local peer exact GETs of `/readyz`, `/downloads/cli/manifest.json` and `/downloads/cli/kodex-core-0.14.{4,5}-macos-arm64` (one literal version, no `.gz`). Do not probe readiness on the drained old JVM.

Python checks the actual TLS peer before GET and rejects redirects. The driver clears proxy variables and rejects enabled system proxies before invoking the launcher. Verify the launcher's real loopback peer and requests at the gate; DNS and environment checks alone cannot attest Darwin routing. Compare `business_protocol` verbatim with the pinned manifest, including its wire revision. The isolated 0.14.4 recovery demonstrated all three maintenance GETs with the gate closed, including 39,875,408 raw core bytes and matching SHA-256. This did not exercise the Darwin launcher or the final target JAR. Require the real launcher update and help receipt before reopening.

The driver runs in `$window` with `FREEZE_ID` from the supervisor. It holds an exclusive table lock on v9 schedules through bootout, allowing ordinary reads while blocking new claims. If a client fails to drain, inspect the private log and leave ingress closed. A failed or interrupted restore may leave `kodex_restore_<freeze>`; verify ownership and absence of clients before removing only that scratch database.

1. `preflight`: verify target scope, prior JAR, restore tools, driver inputs and independent access. `drain`: close ingress, stop claiming and complete step 1 below. The supervisor unloads the listed writers and checks absence before every subsequent phase.
2. `verify-frozen`: verify steps 2–3 below, including all other replicas. `backup`: produce the matched step 4 artifacts `pg.dump`, `redis.rdb`, `old.jar` and `pair.json` in the private window. The JSON object contains `freeze` (the supplied ID), `source_version` (9), `scope` (database/schema and Redis database/prefixes) and a lowercase SHA-256 under each exact filename. The supervisor checks each digest before restore verification and again before each migration.
3. `verify-restore`: restore into isolated targets, verify the recorded scope and compare both stores as below. `export`: run section 2. `migrate-10`, `verify-10`, `migrate-11`, `verify-11`: execute sections 3–5, stopping before backend startup. Keep outputs between invocations in the private window. Use absolute paths back to the staged scripts.
4. After successful comparisons in `verify-restore`, `verify-10` and `verify-11`, write `<phase>.json` with `freeze`, `pair_sha256` (digest of the exact `pair.json` bytes), and `version` (9, 10 or 11 respectively, read back from the corresponding database). Missing or inconsistent checkpoints stop progression.

Read `history.jsonl` and the atomic `status.json` outside Kodex. At `verified-11-writers-stopped` (exit null) the supervisor waits for a separate decision, within the original deadline. Read the handoff rules below. A failed child preserves its code; timeout is 124, termination 143. If status is missing, stale, unfinished past the deadline or inconsistent with launchd, treat the outcome as unknown. Keep ingress closed; follow recovery rules below. Never resubmit the job to reconnect. After final exit remove only the supervisor with `launchctl bootout "$unit"` and retain the protected recovery pair until released. `private.log` can contain sensitive diagnostics; share only the phase and exit receipt.

### Offline decision, recovery and write boundary

The external ingress close and probe remain a site prerequisite. A simulated closure or a successful readiness check does not establish this fence. Keep it closed through startup and use a separate administrative connection. No automatic reopen or daemon restart is performed.

At `verified-11-writers-stopped`, verify the same pair and check that there were no other writers, deliveries or new identity allocations. From outside Home, submit **one** action with the observed freeze ID, using `activate` for the target or `recover` to return to v9. Never submit a second decision after an interrupted response.

```bash
printf '%s %s\n' "${ACTION:?}" "${TAKEOVER_FREEZE_ID:?}" > "$window/decision.tmp"
mv "$window/decision.tmp" "$window/decision"
```

For a confirmed failure between export and the pre-start decision, first verify the original unit has exited, all transactions have settled, old writers remain unloaded and the freeze is unbroken. From a stable external operator session use the staged `python3 scripts/maintenance/watch-v11.py recover-stopped --work "$window" --freeze "$TAKEOVER_FREEZE_ID" --timeout "$WINDOW_SECONDS"` with the same tool PATH. This consumes a one-time decision; it refuses an unfinished, successful or ambiguous handoff. An interruption during recovery requires manual reconciliation, never a retry by submitting a new window.

The archive is schema-scoped, not a backup of the whole cluster, roles, extensions or external dependent objects. Require an isolated application schema without inbound dependencies, original roles and unchanged cluster configuration. Recovery keeps the failed schema as `held_<freeze>` and moves the stopped Redis instance's previous AOF and RDB into `pre-recovery-<freeze>` in its own directory. Redis recovery is **instance-wide**. Check free space and quarantine ownership; do not delete these retained artifacts before the incident has been reconciled. Restore is not atomic across stores. On any failure leave ingress closed and inspect both stores and the launchd jobs independently.

Before bootstrap, both actions atomically replace the stable JAR after checking its digest and persist `writer-attempted`. **Once bootstrap was attempted, even when no traffic was admitted, the backend can issue identities and write. Do not restore an older pair.** On unknown outcomes, possible writes or external effects, reconcile forward. The final `activate-ready-ingress-closed` or `recover-ready-ingress-closed` receipt requires exit 0, the expected ready dependencies and protocol, exact embedded/live CLI manifest parity, matching launcher update version and macOS core digest, and successful launcher help. Only then proceed to separate authorized client reconnection checks and ingress reopening. A failed readiness or launcher check after bootstrap cannot authorize rollback.

`launcher update` can reuse any same-length cache entry. Its printed digest does not prove the bytes. For either startup, the stable launcher first updates a fresh private empty cache inside the window to require an independent download. The driver removes that directory after verification. It then updates the actual service cache, which can be a cache hit. For **each** pass it checks `launcher status` for the exact cache, normalized origin and selected SHA, then checks the executable at `<cache>/bin/<sha256>/kodex-core` against the pinned raw size and SHA-256. Only then does it run the stable launcher's `--help` with the same service cache and automatic update disabled. A mismatch stops the handoff with ingress closed; do not delete the service cache, reopen, or restore over possible writes.

The private `backend-verified.json` records `cli.empty_cache_download` and `cli.service_cache` separately, including absolute paths, raw sizes and measured digests. The first path is historical after cleanup. A local offline digest or `status` check cannot replace the trusted-origin download or a running daemon check.

### External operator and reconnect receipt

Keep an operator session independent of the backend and its daemons, with the staged tools, freeze ID, absolute private window path and launchd target available before closing. Demonstrate access to the same `status.json` and `history.jsonl` after the backend disappears. Reconcile `launchctl print "$unit"` against the PID and deadline; a missing unit or stale status is not evidence of a clean stop. Keep the GUI login session active. Do not re-bootstrap writer plists or allow another service manager to load them during the window.

If close, independent closure verification or JVM drain fails, stop before unloading writers. Leave ingress closed. Confirm the old process and schema state independently; do not use the release reopen command on an aborted drain. Missing, contradictory or stale evidence never authorizes opening.

After successful release or rollback verification only, explicitly reopen from that external operator session. The first command requires this freeze's close, independent closed probe, drain and post-restart closed receipts, then probes closure again. It consumes one reopen attempt. Do not replay an uncertain result. `verify_open` is read-only and runs only after this freeze's successful reopen. If a probe fails, withhold any success claim and reconcile the gate independently. The second command repeats only the read-only check and queries the stable launcher configured for the same backend:

```bash
python3 scripts/maintenance/watch-v11.py reopen --work "$window" \
    --site "$SITE_JSON" --freeze "$TAKEOVER_FREEZE_ID"
python3 scripts/maintenance/watch-v11.py verify-reconnected --work "$window" \
    --site "$SITE_JSON" --freeze "$TAKEOVER_FREEZE_ID"
```

`verify-reconnected` compares the live manifest with the boot receipt and requires each CLI name online and usable, uniquely bound to its unrevoked PG identity. For v11 the PG generation must advance past the pre-bootstrap value and equal the generation of a live Redis owner lease. The backend accepts the exact business protocol before claiming ownership. On v9 recovery the restarted JVM reports its live sessions directly. Keep the receipt private; repeat only the read if a connection is missing.

The protocol identifies what the daemon negotiated. Neither the CLI list nor the owner lease includes a binary digest. `daemon_binary_attested=false` remains explicit. For each of the five pinned hosts, use an independent local operator session and compare the **running** service image to `targets[platform].core` in the verified active JAR's `static/cli/manifest.json` (raw size and SHA-256, not the launcher, cache status or compressed sums). Use the applicable Bash block:

```bash
set -euo pipefail
# Linux, systemd user service
service_pid() { systemctl --user show kodex-daemon.service -p MainPID --value; }
pid=$(service_pid)
[[ $pid =~ ^[1-9][0-9]*$ ]]
image=/proc/$pid/exe
stat -Lc '%s' "$image"
sha256sum "$image"
[[ $(service_pid) == "$pid" ]]
```

```bash
set -euo pipefail
# macOS, standard LaunchAgent (POSIX launcher execs the core)
service_pid() { launchctl list | awk '$3=="io.github.stream29.kodex.daemon" {print $1}'; }
pid=$(service_pid)
[[ $pid =~ ^[1-9][0-9]*$ ]]
image=$(ps -p "$pid" -o comm=)
[[ $image == /*/kodex-core ]]
inode=$(stat -f '%i' "$image")
lsof -a -p "$pid" -d txt -Fi "$image" | grep -Fx "i$inode"
stat -f '%z' "$image"
shasum -a 256 "$image"
[[ $(service_pid) == "$pid" && $(stat -f '%i' "$image") == "$inode" ]]
```

Record the matching platform, active manifest version, size and digest per pinned host and freeze in the private receipt. If the service is unmanaged, the PID changes, the image cannot be identified or any comparison fails, withhold per-host version confirmation. Never substitute the configured target version or an online count.

## 1. Stop-Writer Freeze Sequence (Mandatory L1 Evidence Rules)

For a live cutover, start an independent supervisor outside the Kodex Home being stopped. It must be able to monitor the outage and restore both stores even if the backend and all managed terminals exit. Disable automatic restarts of old instances. A successful drill or closed ingress alone does not establish a live freeze.

Use an externally managed service (e.g. a transient launchd unit), never a child of a managed terminal. Obtain a takeover acknowledgement with the unit identity, release digest, maintenance directory, phase, deadline and independent status destination. Confirm it can observe the backend going away and still report through that destination, access both restore tools and fence the old writers without invoking Kodex. Record phase changes outside both stores. A working CLI or a live PID alone is insufficient.

1. **Close ingress and old schedule claiming first**, while keeping v9 runners and `WakeupOutboxWorker` alive long enough to drain:
   - active turns, environment terminals (`<terminalPrefix>:leases` and `running` terminals) and `<terminalPrefix>:terminal-event-outbox`,
   - in-flight synchronous CLI asks (`delivery_mode = 'synchronous_cli'`),
   - **all** immediate `pg_wakeup_outbox` rows regardless of age (`steer`, `resume`, `clear_pending`, `revert`, `compact`, `reconfigure_execution`, `fail_turn`), and
   - already-due v9 `await_timeout` outbox rows (`deliver_after <= now`).
2. **Stop all v9 `WakeupOutboxWorker` processes**, wait for in-flight DB claims to roll back or commit and for queued Redis `await_timeout` / `fail_turn` commands and runners to finish settling. Stop every backend replica and remaining worker. Verify they stay down and no application can write to PostgreSQL or Redis. Keep both stores available for maintenance.
3. For a **schema-only** upgrade, preserve ordinary queued Redis `:controls` in FIFO order. **The joint H2 wire cutover overrides that allowance:** while v9 consumers are still alive, drain all controls (including ordinary commands) and all immediate or due outbox rows. Future `await_timeout` rows still require the existing strict migration audit; do not wait for them merely because the outbox is nonempty. Observe zero live `:turn` leases, Watchdog `claims`/`turn_states`/`active_turns`, and active terminals before stopping v9.

   After closing ingress, let the old TurnStore `:admission:client:<id>` and unscoped `:admission:<id>` fingerprints expire naturally (0.14.4 default: 24 hours; the old hash cannot identify which client payload was a reconfiguration). System-scoped event/recovery fingerprints keep their existing identity, so do not wait for unrelated System state. Separately wait for old frontend nonce entries in `kodex:frontend-command-admission:v1:<old namespace>:<64 hex>` (up to 135.001 seconds in 0.14.4); these are request-attempt markers, not control hashes. Do not wait for owner or IP-limit keys, delete admission evidence, clear Redis, or replay old JSON. The supervisor rechecks queue and expiry evidence before stopping the JVM, after freeze, and before starting the new writer. An unknown read or an impossible expiry blocks the cutover; it is not zero. Online samples are estimates, not a requirement to reach global zero while serving traffic.
4. **Take a matched quiescent backup** of PostgreSQL (v9, including sequences and ACLs) and Redis for this Home. Record both backup IDs against the same freeze point and verify the restore path before proceeding. If writers resume, repeat the freeze, backups and manifest export.

Bind both digests to one freeze ID, database/schema, Redis database and prefixes, source version and old binary digest in the external receipt. Verify the pair against that receipt **before** restoring either member. Restore into isolated targets and compare schema version, ownership, ACLs, identity watermarks, row counts, ordered controls and pending obligations against the freeze, accounting for Redis expiration. A valid digest alone does not establish a usable pair. Reject mismatches and keep ingress closed.

The supervisor must stop on nonzero exit, timeout, lost worker or missing checkpoint. Capture the failed phase and exit status; do not run the next command from a cleanup trap. Fence any surviving worker, check for a transaction still in flight, then read the committed version from a fresh connection. If v10 or v11 committed, never start the v9 binary against it. Before any new writes or external effects, recover the verified pair and validate v9 before starting a **fresh** instance of the pinned old binary. If recovery is uncertain, leave writers down and report externally; see the rollback limits below.

---

## 2. Export & Audit the v9 Migration Manifest

Regenerate the manifest with this exporter. The migration requires manifest version 2; version 1 lacks the clock audit and explicit timezone checks.

`export-v9-migration-manifest.py` uses Python 3.9+ (no pip packages), reads PostgreSQL in a single `REPEATABLE READ READ ONLY` transaction via `psql`, and audits Redis over RESP2 (or an offline `--redis-dump-json` snapshot for drills).

For recurring schedules, use the **original v9 deployment's IANA timezone**. The example assumes `Asia/Shanghai`; change it to the actual deployment zone. There is no UTC fallback. Use `--schedule-zone 42=Europe/Berlin` for a specific schedule. Omit `--default-timezone` only if every recurring schedule has an explicit override or all schedules are one-shot.

Keep the target JVM and classpath from staging. `V9MigrationPayloadAudit` decodes original snapshot and control bytes. `V9ScheduleAudit` checks recurring schedules against the target scheduler and timezone database. Missing classes, incomplete replies or codec failures block export. Use a fresh private output directory for each attempt and never consume files from a failed or interrupted export.

```sh
freeze=$(mktemp -d "$stage/freeze.XXXXXXXX")
python3 scripts/maintenance/export-v9-migration-manifest.py \
    --database-url "$DATABASE_URL" \
    --schema kodex \
    --redis-url "$REDIS_URL" \
    --redis-turn-prefix kodex:turn \
    --redis-terminal-prefix kodex:env-terminal:v1 \
    --default-timezone Asia/Shanghai \
    --manifest-json "$freeze/manifest.json" \
    --staging-sql "$freeze/manifest.pg_temp.sql"
```

### Blocking Conditions Checked by the Exporter

- **Outbox payload classification (strict v9 codec, never prefix-based)**:
  - Any immediate control row (`steer`, `resume`, `clear_pending`, `revert`, `compact`, `reconfigure_execution`, `fail_turn`) blocks regardless of age.
  - Any unknown type, malformed JSON, wrong `targetEpoch` (`!= agents.cache_nonce`), duplicate `(agent_id, call_id)`, non-canonical `command_id`, or orphaned `await_timeout` without a matching active `PendingAwaitRecord` blocks.
- **Exact microsecond rounding parity from one raw `timeout_at` value**:
  - `pg_wakeup_outbox.deliver_after` **must** equal `normalizeToPostgresMicros(snapshot.timeoutAt)` (half-up at 500ns).
  - `event_awaits.expires_at` receives `normalizeToPostgresMicros(snapshot.timeoutAt)`.
  - L0 `scheduled_jobs.scheduled_at` / `ready_at` (`kind = 'await.expire'`) receives `ceilMicros(snapshot.timeoutAt)` (`normalizeJobInstant`).
- **Not-claimable proof & Redis dedup audit**:
  - `WakeupOutboxWorker` claims with `deliver_after <= statement_timestamp()`. For active outbox rows the exporter checks the latest persisted creation/update times against PG `now()`, `statement_timestamp()` and the export `clock_timestamp()`. Missing or regressing samples block export. Samples alone cannot rule out a temporary clock jump.
  - Add `--audited-monotonic-clock` only after verifying PG clock history from creation of the oldest active row through shutdown of all v9 workers. The deadline must also be strictly in the future at export and under the migration lock. Without that proof, supply `--audited-undelivered-outbox-ids` only for rows with independent durable non-delivery evidence. Otherwise resume v9, drain, and freeze again.
  - Any trace in Redis `:controls`, System dedup (`:admission:system:<cmdId>`), or legacy unscoped dedup (`:admission:<cmdId>`) blocks immediately. **Absence of a Redis dedup key is never accepted as proof of non-delivery.**
- **Active waits (`checked_waits`: `'scheduled' | 'no_timeout'`)**:
  - Covers both `await_pending` and mixed `tool_pending` batches, orthogonal to subagent `completion_status`.
  - An active v9 `spawn_terminal` carries no dispatch ticket. Even with `arguments.timeout = 0`, dispatch cannot be excluded. `UnknownOutcome` blocks migration until settled under v9. Missing or malformed wait arguments also block export.
  - Redis terminal hashes use `status` (`running`, `exited`, `killed`), `updatedAtMs`, `agentId`, `environmentId` and `exitCode`. A running terminal blocks export even if its lease is absent.
  - `PendingSpawnTerminalAwait` requires verifiable terminal exit state; ready exits are frozen immediately in `event_awaits.result_json` + `wait:<awaitId>` outbox with **zero** private `await:<id>:timeout` shell and **zero** `await.expire` job.
- **Schedules & Timezones**:
  - `schedules.trigger_at` must be non-null and finite (`isfinite`).
  - L0 `CronExpression` and `nextCronTriggerAt` compute the earliest occurrence strictly after `trigger_at` within the scheduler's eight-year search horizon. Restricted day-of-month and weekday fields use OR; if either starts with `*`, both must match. JVM zone rules skip DST gaps and consider both instants in an overlap. `next_trigger_at` is audit information only; the first fire retains `trigger_at`.
  - Timezones must pass `pg_catalog.pg_timezone_names` and L0 `TimeZone.of`; `localtime`, `posixrules`, `Factory`, `posix/*`, and `right/*` are rejected.

If any check fails, the exporter writes diagnostics to `--manifest-json`, deletes any stale `--staging-sql`, prints every blocker to `stderr`, and exits with code `2`.

---

## 3. Execute `v9-to-v10.sql`

Run as the schema owner (or superuser; newly created tables and sequences automatically adopt the existing `schema_version` owner).

Use the same database, `target_schema` and roles for both scripts. Specify `read_only_role` explicitly: use the configured Agent SQL role, distinct from owner and writer, or pass `-v read_only_role=''` **on both commands** when Agent SQL is disabled. If omitted, the first script uses `kodex_sql_ro` only when present; the second assumes it exists. An empty value skips role-specific grants and checks; it does not revoke an old role's grants.

Omit `app_role` only when the backend runs as owner. For a separate writer pass the **same** `-v app_role=kodex_app` both times. The first script grants core access; the second rebuilds Cloud tables and cannot rely on their old ACLs.

### Single-role deployment

```sh
psql -X "$DATABASE_URL" \
    -v target_schema=kodex \
    -v read_only_role=kodex_sql_ro \
    -v manifest_sql="$freeze/manifest.pg_temp.sql" \
    -f scripts/maintenance/v9-to-v10.sql
```

### Dual-role deployment (separate owner and non-owner app role)

```sh
psql -X "$OWNER_DATABASE_URL" \
    -v target_schema=kodex \
    -v app_role=kodex_app \
    -v read_only_role=kodex_sql_ro \
    -v manifest_sql="$freeze/manifest.pg_temp.sql" \
    -f scripts/maintenance/v9-to-v10.sql
```

Inside one `BEGIN ... COMMIT` transaction with `SET LOCAL search_path TO pg_catalog, pg_temp`:

1. Locks all v9 tables in `ACCESS EXCLUSIVE MODE` and asserts `schema_version.version = 9`.
2. Loads `pg_temp.v9_manifest_*` and runs bidirectional UTF-8 `bytea` `EXCEPT ALL` reconciliation against live `agent_commits` (latest `unstable_snapshot` & `ask_user_snapshot`) and `pg_wakeup_outbox`.
3. Re-verifies every outbox payload, microsecond rounding (`normalize_pg_micros` vs `ceil_pg_micros`), future claimability, ask delivery mode, and schedule timezone directly in SQL before running any DDL.
4. Applies the v10 DDL (100% isomorphic to fresh `PostgresSchema.ensureSchema`), backfills `scheduled_jobs`, `dynamic_events`, `event_awaits`, `event_interests`, snapshot `await_id` writebacks, and `terminal_ref_seq` v8 high-water mark without regressing any sequence.
5. Enforces ownership, revokes private tables & all sequences from `PUBLIC` and `read_only_role`, optionally grants DML + sequence usage to `app_role`, verifies effective (including inherited) privileges by OID, and executes `UPDATE <schema>.schema_version SET version = 10 WHERE singleton AND version = 9` (asserting exactly 1 row updated).

---

## 4. Verify v10 with writers stopped

1. In a fresh owner session verify `SELECT version FROM <schema>.schema_version WHERE singleton;` returns exactly one row, `10`. Reconcile schedules, waits, jobs and interests against the frozen manifest. Check `stopped_through = turn_clock`, `active_lease_id IS NULL` and `completion_epoch = 0` for every agent.
2. Apply the ACL checks below to the v10 objects, including `cloud_openai_credentials` if present. In the **isolated drill only**, confirm replay fails with `Expected PostgreSQL schema_version = 9, found 10`.
3. **Target v10 only:** start the matching v10 Cloud Backend. Confirm `requireKodexPostgresSchema` and, when configured, `verifyReadOnlySqlRole` pass before reopening ingress. **Target v11:** keep writers stopped and proceed to section 5.

### Effective ACL checks at each checkpoint

Check the actual runtime roles, including inherited grants and column privileges, by target namespace and relation OID. Check each required privilege separately: a comma-separated list passed to a PostgreSQL `has_*_privilege` function means **any**, not all.

- The writer needs schema `USAGE`, `SELECT` on `schema_version` and both views, `SELECT`, `INSERT`, `UPDATE` and `DELETE` on core data tables, and both `USAGE` and `SELECT` on every managed sequence (including identity sequences). At v11 check the same DML on all rebuilt and new Cloud tables, including `cloud_backend_metadata`. Verify the writer can read the backend identity using its own role before v11 startup.
- When enabled, `read_only_role` needs schema `USAGE` without `CREATE` and `SELECT` only on `agents`, `agent_commits`, `acp_client_configs`, `session_catalog_view` and `agent_timeline_preview_view`. Verify `SELECT * FROM <schema>.agents LIMIT 1;` and `SELECT * FROM <schema>.session_catalog_view LIMIT 5;` succeed. Check for no write privileges, including PostgreSQL 17 `MAINTAIN`.
- Neither `PUBLIC` nor the read-only role may access any of the seven private core tables, Cloud tables, `schema_version` or sequences. As the configured read-only role, expect `42501` (`permission denied`) on `SELECT * FROM <schema>.<private_relation> LIMIT 0;` for each. Check `has_any_column_privilege` as well as table grants; use `has_sequence_privilege` for `SELECT`, `UPDATE` and `USAGE` without advancing sequences. Stop on any mismatch and have the owner correct the grants or inherited membership.

---

## 5. Continue to v11 in the same outage (v11 target only)

After confirming v10, run the second script as owner in a new `psql` session. Keep the release tree intact: the script includes `../../backend/persistence/src/main/resources/cloud-v11.sql` relative to its own location. Do not pass the v9 manifest again.

```sh
# Separate writer. For owner-only use "$DATABASE_URL" and omit the app_role line.
psql -X "$OWNER_DATABASE_URL" \
    -v target_schema=kodex \
    -v app_role=kodex_app \
    -v read_only_role=kodex_sql_ro \
    -f scripts/maintenance/v10-to-v11.sql
```

1. As owner, repeat the version query in a fresh session and require exactly one row, `11`. Repeat the ACL checks, including `cloud_oauth_attempts`, `cloud_device_auth` and `cloud_passkey_challenges`.
2. Verify session paths in `session_catalog_view` match root `agents`, existing backend identity is preserved and provider IDs, protocols and generations match the authoritative source. An already migrated provider list can legitimately be empty; do not reimport deleted accounts from stale `cloud_openai_credentials`. Resolve ambiguous legacy layouts before retrying. Confirm the release can decode every stored protocol, including `deepseek_responses` if present.
3. Only after these checks start the v11 backend with external ingress still closed. Verify schema and configured read-only role checks, then trace a controlled job through the event ledger and Redis controls to a single consumer-visible result. Check for stuck outbox deliveries and old workers before reopening ingress and restoring normal supervision.

---

## 6. Rollback & Disaster-Recovery Boundaries

- **Unknown commit result:** keep writers stopped. Wait for the original transaction to finish, then check the target schema's singleton version in a fresh owner session. Never replay on a lost connection or manually decrement `schema_version`.
- **Still at 9:** the first transaction did not commit. Fix the cause, re-export the manifest and retry the first step.
- **At 10:** the first commit stands even if the second transaction rolled back. Recheck section 4 and, for a v11 target, fix the cause and retry only `v10-to-v11.sql`. **At 11:** do not rerun either script; resume v11 verification.
- **Return to v9:** close ingress, stop all writers again and keep automatic restarts disabled. Restore PostgreSQL and Redis from the **same v9 freeze pair** in section 1. Verify the database, schema version `9`, Redis prefixes, saved FIFO controls and identity watermarks before starting only the matching v9 backend. Never combine restored PostgreSQL with live Redis or point v9 at v10/v11.
- **If any new writer ran**, even before ingress reopened, account for post-backup writes, deliveries and issued identities before restoring. A pre-cutover pair alone cannot undo external effects or preserve later watermarks.
- **Disaster-recovery honesty boundary**: once-only event identity injectivity relies on non-regressing sequences (`terminal_ref_seq`, `event_await_id_seq`, `scheduler_ticket_seq`) and per-entity counters (`cache_nonce`, `turn_clock`, `completion_epoch`, `fire_seq`). If an outage requires restoring an older backup whose per-entity watermarks cannot be recovered, rotate the logical Kodex Home and clear Redis keyspace/cursors rather than attempting partial `setval` repair.
