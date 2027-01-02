# Kodex PostgreSQL Rolling Migration: `legacy33` → `0.24.0` (`scripts/maintenance/to-0-24-0/`)

Authoritative specification: `V0240M38 R2b`, `RMF38 R4`, and `HU39 R3` (PostgreSQL 17, single executor, `kodex-migrate` single-volume bundle `<= 900 KiB`).

## 1. Stage Progression & Reversibility Redlines

```
PG33 Exact ──[expand.sql]──▶ E (online, 0.23.11 RuntimeSubset)
    ▲                                │
    └──[rollback-expand.sql]─────────┤  (REVERSIBLE: zero 0.24.0 writers, zero flips, separate approval)
                                     ▼  (Site barrier: pre-seal 0.23.11, drain W/A/Admin/Redis/jobs, full isolation)
                              S0 [upgrade.sql]
                                     │
         ┌──[rollback.sql]───────────┘  (REVERSIBLE to E ONLY before S1 opens; continuous isolation, zero writes)
         │
         ▼  ═══ IRREVERSIBLE LINE: persist WRITES_MAY_START + separate approval ═══
                              S1 [switch.sql] ──▶ L0 (schema_version=33 + target small tables + R8 + fence)
                                     │            (Start 0.24.0 W -> A -> Admin; Redis root v24:kodex:turn)
                                     ▼
                              O  [clean.sql]  ──▶ L1 (online low-rate rewrite + full audit + VALIDATE row-shape CHECK)
                                     │
                                     ▼  (Separate approval after verified L1; old Pods & privileges = 0)
                              C  [contract.sql] ─▶ F (`schema_version = (true, 0, 24, 0, false)`)
                                     │
                                     ▼  (Same ticket, separate connection after lock release)
                  `kodex-cloud-backend migrate --verify-only --pg-pool-max-size 2` (Exact)
                                     │
                                     ▼  (External cleanup + thin 0.24.1 cleanup release, D unchanged)
```

- **Reversible boundary**:
  - `E -> PG33 Exact` via `rollback-expand.sql`: allowed ONLY before any `0.24.0` writer starts, with zero S0/S1 objects, zero populated target columns, and zero RL33 commit markers. Preserves 100% of concurrent `0.23.11` business increments. Follow with Exact `migrate --verify-only`.
  - `S0 -> E` via `rollback.sql`: allowed ONLY before `switch.sql` is authorized/executed, under continuous isolation with zero business writes since S0. Follow with `rollback-expand.sql` + Exact `migrate --verify-only` if returning to PG33.
- **Irreversible boundary**:
  - Persist `WRITES_MAY_START` before running `switch.sql` (S1). Once S1 is authorized, running, committed (`L0`), or outcome-unknown, **downgrade is forbidden** — reconcile forward only.

## 2. File Inventory

| File | Role |
|---|---|
| `edge.sql` | Freezes single edge `legacy33 -> 0.24.0`. |
| `_common.sql` | Enforces `psql -X`, `ON_ERROR_STOP`, `AUTOCOMMIT` (rejects `-1`), PG17 primary/DB/trusted-namespace/owner/FORCE-RLS/zero-2PC/no-legacy-`KDX5`-lock preflight, acquires DBXYZ two-int4 session advisory lock `(hashtext('kodex.schema.init'), namespaceOid::oid::int4)`, installs `pg_temp` assertions. |
| `_capture.sql` | Canonical RMF38 §1 Rule #1/#3/#4 objects, 6 `kodex_expand_*` trigger bodies, and strict catalog/SHA-256/ACL verifier. |
| `_eval.sql` | Session-scoped `pg_temp` §5 historical-equivalence & sparse-patch engine (`kodex_v24_eval_agents`, `kodex_v24_consume_dirty_batch`, `kodex_v24_verify_s0_readiness`). |
| `expand.sql` | Phase E online preparation: additive columns, 5 private tables, 6 capture triggers, writer barrier, base keyset scan + dirty catch-up (never writes business tables). |
| `rollback-expand.sql` | Phase E true reverse (`AX NOWAIT` + `DROP RESTRICT`) back to PG33 Exact. |
| `upgrade.sql` | Phase S0 reversible maintenance prep: final isolated dirty drain, readiness proof, empty `agent_acp_session_cursors`, `projection_lane`/`projection_change`, `SECURITY DEFINER` lane triggers, 1+8N lane backfill. |
| `rollback.sql` | Phase S0 true reverse (`AX NOWAIT` + `DROP RESTRICT`) back to Phase E. |
| `switch.sql` | Phase S1 irreversible single-tx set-based cutover to `L0`: retires `catalog_owner_revision`/optional `subagent_directory`/old columns/indexes/captures, flips `agents` & `schedules` with bidirectional `RETURNING` proof, installs RL33 `agent_history_position` & R5 `require_agent_owner`/5-col trigger/8 indexes, attaches `kodex_v24_commit_patch` CASCADE FK `NOT VALID` & `kodex_v24_row_shape_check` `NOT VALID`, creates R8 `<schema>_v24_app` & `<schema>_v24_ro`, installs 34 version-fence triggers (`KD426`/`42501`). |
| `clean.sql` | Phase O online low-rate rewrite (`<= 256` page, `<= 64` diff roots, `<= 2 MiB`/batch, `lock_timeout 100ms`, in-DB backoff `100..500ms`, WAL+clock `2 MiB/s` throttle, ordered locks, CAS + bidirectional `RETURNING`, no `SKIP LOCKED`) -> independent full reverse/nested/§5 audit -> independent `VALIDATE CONSTRAINT kodex_v24_row_shape_check` -> `L1`. |
| `contract.sql` | Phase C short tx from verified `L1` to `F = 0.24.0`: `schema_version AX` -> `NOWAIT AX` across business tables (including `agents` for RO drain), drops fences/row-shape CHECK/R8 schemas/staging tables (`RESTRICT`), revokes R8 owner role, restores physical ACLs, transforms `schema_version` (`33 -> (0, 24, 0, false)`), verifies 35 tables / 7 sequences / 2 views / 13 functions / 7 triggers / 9 RLS policies / ACLs. Zero-write re-entry at `F`. |

## 3. Required Invocation & Parameters

Always invoke directly against the trusted primary as the independent maintenance login (`session_user = current_user`, distinct from `app_role`, `read_only_role`, `kodex_sql_ro`, and `r8_ro_owner_role`), **never with `-1`**:

```sh
psql "$OWNER_DSN" -X -qAt -v ON_ERROR_STOP=1 \
  -v expected_db='<db_name>' \
  -v target_schema='<schema_name>' \
  -v app_role='<app_role>' \
  -v read_only_role='<ro_role_or_empty>' \
  -v operation_id='<op_id>' \
  -v baseline_fn_digest='<pg33_baseline_sha256>' \
  -f scripts/maintenance/to-0-24-0/<step>.sql
```

| Parameter | Required in | Default | Purpose |
|---|---|---|---|
| `expected_db`, `target_schema`, `app_role`, `operation_id` | All scripts | *(required)* | Exact DB/schema/writer role & signed ticket identity (no guessing or `'unset'`). |
| `baseline_fn_digest` | `expand.sql`, `rollback-expand.sql`, `upgrade.sql`, `rollback.sql`, `switch.sql` | *(required 64-hex SHA-256)* | Signed PG33 source function baseline digest (excludes `kodex_expand_*` & 0-arg S0 initializers so E/S0/S1 verify the identical baseline). |
| `source_app_versions` | `expand.sql`, `rollback-expand.sql`, `upgrade.sql`, `rollback.sql`, `switch.sql` | `'0.23.11'` | Exact closed source edge set `{0.23.11}` enforced by all 6 `kodex_expand_*` capture triggers (non-source writers rejected with `42501`; maintenance exempted strictly by `session_user`). |
| `read_only_role` | All scripts | `''` | Custom RO role in addition to `kodex_sql_ro` (if present). |
| `r8_ro_owner_role` | `switch.sql` (opt. `contract.sql`) | `'kodex_v24_ro_owner'` (`''` in `contract.sql`) | Pre-provisioned `NOLOGIN`, zero-privilege dedicated view owner for `<schema>_v24_ro`. |
| `fence_old_versions` / `fence_allowed_versions` | `switch.sql` | `'0.23.9,0.23.10,0.23.11'` / `'0.24.0'` | Exact closed edge version sets `{0.23.9,0.23.10,0.23.11}` / `{0.24.0}` for `kodex_v24_fence_write` (`KD426` vs allow vs `42501`, synced 1:1 with Kotlin `TransitionLSchemaContracts`). |
| `lock_timeout` / `statement_timeout` | All scripts | `'10s'` / `'60s'` | Short-segment timeouts. |
| `batch_max_agents`, `dirty_batch_limit`, `max_batches`, `expand_max_bytes`, `max_wall_seconds` | `expand.sql`, `upgrade.sql` | `64`, `256`, `50000`, `10737418240`, `86400` | Signed E/S0 batching, hard byte gate (`<= 100 GiB`), and long-Job `<= 24h` caps (exceeding raises `E_BUDGET_EXCEEDED_LOCK_TICKET`). |
| `max_root_patch_bytes` | `expand.sql`, `upgrade.sql`, `switch.sql` | `'2097152'` (`<= 2 MiB`) | Per-root O-phase `<= 2 MiB` hard patch budget. |
| `clean_page_size`, `clean_max_roots_per_batch`, `clean_max_batch_bytes` | `clean.sql` | `256`, `64`, `2097152` (`<= 2 MiB`) | O-phase page/root/byte limits per batch (enforced even on first row; oversized raises `O_OVERSIZED_ROW_LOCK_TICKET`). |
| `clean_lock_timeout`, `clean_backoff_min_ms`, `clean_backoff_max_ms`, `clean_wal_rate_bps` | `clean.sql` | `'100ms'` (`1..100ms`), `100`, `500`, `2097152` (`<= 2 MiB/s`) | O-phase contention rollback/backoff and full-repayment WAL throttle (`<= 2 MiB/s`). |
| `clean_max_batches`, `clean_max_bytes`, `clean_max_wall_seconds`, `validate_statement_timeout` | `clean.sql` | `50000`, `10737418240`, `86400`, `'3600s'` | Signed O-phase long-Job budgets (`<= 86400s`, exceeding raises `O_BUDGET_EXCEEDED_LOCK_TICKET`) and independent `VALIDATE` timeout. |

## 4. Canonical Lock Order

- **Session lock**: DBXYZ two-int4 exclusive session advisory lock `(hashtext('kodex.schema.init'), namespaceOid::oid::int4)` across all segments; rejects active legacy int8 `KDX5` lock holders (`objsubid = 1, classid = 1262770229, objid = namespaceOid`).
- **S1 (`switch.sql`)**: `schema_version` AX (bounded wait) → `NOWAIT AX` across `tenants`, `users` → `agents` → `agent_commits`, `agent_frozen_outcomes`, `agent_compact_receipts`, `agent_acp_session_cursors` → `schedules` → `pending_events` → `pg_wakeup_outbox` → `scheduled_jobs` → `catalog_owner_revision` (and optional `subagent_directory`) → `projection_lane`, `projection_change` → Expand private tables → remaining business tables.
- **E Reverse (`rollback-expand.sql`)**: lockless chunked read-only `agent_commits` marker proof first (`COMMIT` per chunk, ZERO AX) → short `schema_version` AX → `NOWAIT AX` across business + Expand private tables verifying only small tables + indexed post-scan tail & dirty-captured `commit_id`s → strict `DROP ... RESTRICT`.
- **S0 Reverse (`rollback.sql`)**: `schema_version` AX → accepts ONLY exact complete 8/8 S0 (full definition/ownership/ACL/zero-watermark/1+8N lane verification) or exact 0/8 E zero-write re-entry → `NOWAIT AX` → strict `DROP ... RESTRICT` (zero `IF EXISTS`).
- **O (`clean.sql`)**: lockless keyset scan → `agents` ASC (`FOR KEY SHARE`) → `agent_commits` ASC (`FOR UPDATE`) → `kodex_v24_commit_patch` ASC (`FOR UPDATE`), per-batch `lock_timeout <= 100ms`, locked authorized-diff & residual verification, full WAL debt repayment (`<= 2 MiB/s`); O3 runs `REPEATABLE READ READ ONLY` full residual + history-derived semantic verification (`durable_phase`, `has_pending_ask`, `head_commit_index`, `activity_at`); `VALIDATE CONSTRAINT` runs in its own transaction with short `schema_version` AX gates before and after.
- **C (`contract.sql`)**: `schema_version` AX (drains primary pool) → `NOWAIT AX` across all 34 business tables (including `agents` to drain RO) + staging tables; lock contention (`55P03`) aborts the whole transaction cleanly, leaving `L1` intact.

## 5. Failure, Disconnected Execution & Reconciliation

On disconnect, timeout, budget stop, or `55P03` lock contention:
1. **Freeze ticket**: do NOT blind-retry or re-run by version.
2. **Confirm quiescence (`db-job-quiescence`)**: verify original Job/Pod terminated, maintenance backend PID exited, zero active transactions, and zero `pg_prepared_xacts` on `expected_db`.
3. **Run independent read-only `db-state` inspection** (below) to classify the exact live catalog state.
4. **Resume strictly from unique proven prefix**:
   - Budget pause in `expand.sql` or `clean.sql`: re-authorize a new step sequence to continue from `kodex_v24_progress` cursor (`base_cursor_agent_id` / `clean_cursor_commit_id`).
   - `55P03` contention in `contract.sql`: state remains exact `L1`; retry `contract.sql` under a fresh approved step when RO queries are quiet.
   - Any mixed/partial catalog state: halt and inspect manually; never force-drop or bypass gates.
5. **Post-Contract Exact verification**: after `contract.sql` commits and releases the session advisory lock, run `kodex-cloud-backend migrate --verify-only --pg-pool-max-size 2` on a separate connection (no RO pool), then drop the temporary `NOLOGIN` R8 view owner role externally.

## 6. Independent Read-Only `db-state` Classification Branches (for HU39 Observer)

Observer runs in `default_transaction_read_only = on`, acquires the DBXYZ session advisory lock, starts `REPEATABLE READ READ ONLY`, locks `<schema>.schema_version` `IN ACCESS SHARE MODE`, and classifies the unique state strictly from live catalog facts (any other combination is `MIXED_STOP`):

| State | `schema_version` | `agents` cols (`turn_open` / `turn_status`) | Staging tables | S0 (`K` + `projection_*`) | R8 schemas (`_v24_app`/`_v24_ro`) & fences | `kodex_v24_row_shape_check` | Allowed next step |
|---|---|---|---|---|---|---|---|
| `PG33` | `(true, 33)` 2-col | `turn_open` only | None (`0/5`), `0` `kodex_expand_*` | Absent | Absent | Absent | `expand.sql` (after Exact verify) |
| `E` | `(true, 33)` 2-col | Both (`turn_status` nullable) | All 5 + 6 `kodex_expand_*` | Absent | Absent | Absent | `expand.sql` (continue), `upgrade.sql` (under isolation when `base_scan_done=true`), or `rollback-expand.sql` |
| `S0` | `(true, 33)` 2-col | Both (`turn_status` nullable) | All 5 + 6 `kodex_expand_*`, `dirty=0`, `blockers=0` | Present (`K=0`, `change=0`, `tail=0`) | Absent | Absent | `switch.sql` (after `WRITES_MAY_START`) or `rollback.sql` (isolated, zero writes) |
| `L0` | `(true, 33)` 2-col | `turn_status` NOT NULL (no `turn_open`/`catalog_frontier`) | `commit_patch` + `progress` only (`dirty`/`blocker`/`coverage` dropped) | Present | Present (`34` fence triggers) | Present, `convalidated = false` | `clean.sql` (online after 0.24.0 cutover & old Pods = 0) |
| `L1` | `(true, 33)` 2-col | `turn_status` NOT NULL | `commit_patch` (`count=0`) + `progress` | Present | Present (`34` fence triggers) | Present, `convalidated = true` | `contract.sql` (separate approval) |
| `F` | `(true, 0, 24, 0, false)` 5-col | `turn_status` NOT NULL | None (`0/5`), `0` `kodex_v24_*` | Present | Absent (`0` fences) | Absent | `migrate --verify-only --pg-pool-max-size 2` (Exact) + drop temp R8 owner role |
