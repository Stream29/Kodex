# Kodex Rolling Data Migration Template (`_rolling-template`)

Reusable PostgreSQL 17 template for online **Expand → Rolling Switch → Contract** migrations
under the RMF38 R4 contract. This directory is a **template, not a migration engine**:

- Every SQL file in this directory fails closed by default (`RAISE EXCEPTION` in `$template_guard$`).
- Never execute files directly from `_rolling-template/`. Copy this directory to
  `scripts/maintenance/<step>/`, instantiate every placeholder, complete design and security
  review, and remove the default guard only in the instantiated `<step>/` copy.
- Do **not** create a platform migration-stage table. Bind all materials and write intent to the
  release ticket and determine progress strictly from live PostgreSQL catalog shape.
- Fixed set-based SQL runs on the target primary database; the client receives sanitized summary
  rows only (never secret dumps or raw row payloads).
- **H4 offline boundary**: The legacy offline stop-the-world H4 contract does **not** accept
  rolling migration packages. Use offline scripts (such as `v31-to-v32.sql` or `v32-to-v33.sql`)
  whenever an operation cannot prove online equivalence.

---

## 1. Reference Precedents

| Precedent | Mode | What to reuse / what differs |
| --- | --- | --- |
| `scripts/maintenance/v32-to-v33.sql` | Offline (`-1` single tx, stop-the-world) | Reuse trusted-schema validation, `row_security = on`, strict post-DDL `pg_catalog` contract & privilege checks (`PUBLIC`, `kodex_sql_ro`, `app_role`). **Differs**: rolling scripts forbid `-1`, split short AX segments + out-of-tx CIC + independent `VALIDATE`, and hold the DBXYZ two-`int4` session advisory lock. |
| `scripts/maintenance/v31-to-v32.sql` | Offline (`-1` single tx, stop-the-world) | Reuse preflight parameter hygiene and `schema_version` singleton CAS discipline. |
| `PostgresSchema.kt` (`Exact` vs `RuntimeSubset`) | Startup + `migrate --verify-only` | Every instantiated `<step>/` MUST prove with the same PG54 comparator that old binaries pass `RuntimeSubset` on every Expand/Switch intermediate shape and new binaries pass `Exact` after Contract. |

---

## 2. Execution Invariants & Lock Discipline

1. **Single executor**: Run via `psql "$OWNER_DSN" -X -v ON_ERROR_STOP=1` with `AUTOCOMMIT ON`
   and **never** `-1` / `--single-transaction`. Every script probes both `txid_current_if_assigned()`
   and `set_config(..., true)` across statements and aborts if an outer transaction is active.
2. **Preflight identity & visibility**: Verify primary (`NOT pg_is_in_recovery()`), exact bound
   `expected_db`, trusted `target_schema` (`TrustedSchemaNamespace.kt` rules), executor role
   ownership + full visibility (`SUPERUSER`/`BYPASSRLS` across `FORCE RLS` tables), zero
   unresolved `pg_prepared_xacts` in `expected_db`, and absence of legacy `int8` (`0x4B445835`)
   lock holders before proceeding.
3. **Unified DBXYZ two-`int4` advisory lock**:
   `(pg_catalog.hashtext('kodex.schema.init'), namespaceOid::oid::int4)`.
   - Rolling scripts acquire **session-level** exclusive `pg_try_advisory_lock` across segments
     and release it explicitly via `pg_advisory_unlock` at completion.
   - `migrate` acquires the same key via transaction-scoped `pg_advisory_xact_lock`, and online
     `migrate --verify-only` holds the same key as a session lock across its short-AX + RR parity
     segments, strictly serializing all maintenance and schema verifiers.
   - Retire any legacy `int8`-locked maintainer before starting rolling maintenance.
4. **Short-segment lock order**:
   `LOCK TABLE <schema>.schema_version IN ACCESS EXCLUSIVE MODE` → affected tables in canonical
   dependency order → batched row updates in ascending primary-key order. Verify live shape after
   locking, advance conditionally (target re-entry = zero writes), and check row counts and
   residuals before `COMMIT`.
5. **Concurrent indexes (`expand.sql`)**:
   - `CREATE INDEX CONCURRENTLY` is for **creation only**, one index per statement, strictly
     outside any transaction block, with its own `cic_statement_timeout` and short pre/post
     validity checks (`indisvalid AND indisready AND indislive`).
   - Only §1 Rule #2 safe indexes (non-unique, non-constraint btree, fixed-length built-in simple
     keys, default opclass, no expressions/`INCLUDE`, allowed partial predicate) are permitted
     while old-version Pods remain active.
6. **Constraint validation**:
   - Each `VALIDATE CONSTRAINT` runs in its own independent transaction with bounded
     `validate_statement_timeout` and short pre/post shape checks.
   - Never add `CHECK`/`FK` (even `NOT VALID`), `UNIQUE`, or `EXCLUSION` onto existing business
     tables during `expand.sql` (old-version runtime rejects all extra constraints on managed tables).
7. **All drops (including `INVALID` index cleanup)**:
   - Run strictly inside a short transaction: lock `schema_version` `IN ACCESS EXCLUSIVE MODE` →
     lock affected tables in dependency order `IN ACCESS EXCLUSIVE MODE NOWAIT` → plain
     `DROP ... RESTRICT`.
   - **Never** use `DROP INDEX CONCURRENTLY`. Halt immediately on `55P03` (`lock_not_available`)
     or timeout budget overrun.

---

## 3. Scale, Lock, and WAL Budget Checklist (Fill In Per `<step>/`)

Before executing an instantiated `<step>/`, record concrete measured numbers in the step README
and release ticket:

- [ ] **Table & row scale**: row counts and physical sizes (`pg_total_relation_size`) of every
      touched table and index under full visibility (`BYPASSRLS`).
- [ ] **Lock budget**: `lock_timeout` (default `10s`) and `statement_timeout` (default `60s`) for
      short AX metadata segments; confirm short AX segments touch zero heap pages (metadata-only
      `ADD COLUMN`, `DROP ... RESTRICT`, `NOT VALID`).
- [ ] **CIC & VALIDATE budgets**: `cic_statement_timeout` (default `300s`), `validate_statement_timeout`
      (default `120s`), `maintenance_work_mem` headroom within PG container memory limit, and
      concurrent autovacuum/checkpoint check.
- [ ] **WAL & disk budget**: worst-case WAL + temp-file + new-index bytes verified against
      available NVMe headroom (`deploy/k8s/capacity/README.md` guard) before starting.
- [ ] **Trigger & fence proof (Rule #4 / Class B)**: exact `prosrc` SHA-256 of every
      `kodex_expand_*` trigger function, full transitive call closure, write-surface coverage,
      and baseline SHA-256 confirmation for all existing functions (including unpinned bodies).

---

## 4. Commit-Point Restartability & Re-Verification Matrix

Every commit point below MUST be distinguishable from live catalog shape alone — **including
same-version (`D` unchanged) thin cleanup releases** (distinguished by the presence/absence of
named `kodex_expand_*` fences, transitional columns, transitional private tables, or retired
indexes rather than `schema_version.version` alone):

| Commit Point | Live Catalog Fingerprint (Distinct Even at Same `D`) | Restartable Artifacts | Mandatory Re-Verification Before Advancing |
| --- | --- | --- | --- |
| **P0 · Pre-Expand** | Source Exact shape (`schema_version = S`, zero extra objects). | Old `S` binaries only. | `kodex-cloud-backend migrate --verify-only` (Exact, separate connection) passes with zero diffs. |
| **P1 · After `expand.sql` Segment A** | `S` + Rule #1/#3/#4 objects present; CIC indexes not yet created. | Old `S` binaries (`RuntimeSubset` passes); **do not** start `T` if `T` requires CIC indexes. | Inspect live catalog + ACLs; continue to CIC segments or (under separate approval, zero new writers/writes) `rollback-expand.sql`. |
| **P2 · Mid-CIC / Failed CIC** | `S` + Segment A objects + `INVALID` index (`NOT indisvalid`) present. | Old `S` binaries still pass `RuntimeSubset` (Rule #2 tolerates in-progress CIC); **do not** start `T` or run `Exact`. | Stop; clean up `INVALID` index via short AX(`schema_version`) + `NOWAIT` AX(table) + plain `DROP INDEX RESTRICT`, then reassess. |
| **P3 · Post-Expand Complete** | `S` + all Expand columns/private tables/fences + all CIC indexes `valid/ready/live`. | Old `S` (`RuntimeSubset`) **and** new `T` (proven compatible with Expand shape) during ZD36 serial rolling switch. | Confirm all CIC indexes `indisvalid AND indisready AND indislive`, all fence hashes & ACLs verified, zero unexpected extras. |
| **P4 · Post-Switch (Zero Old Pods)** | All traffic & Workers on `T`; zero old `S` Pods/re-pulls/connections; zero unflipped rows/legacy payloads. | New `T` binaries only (old `S` is **irreversibly retired** once first new write or generation flip occurred). | Verify zero old Pods/sessions, zero `pg_prepared_xacts`, zero unflipped/legacy rows, zero pending dependencies before separate Contract approval. |
| **P5 · After `contract.sql` Segment C1 / VALIDATE** | New constraints attached / validated; fences & legacy objects still awaiting Segment C2 drop. | New `T` binaries (or thin cleanup release `T2` proven compatible with post-VALIDATE shape). | Confirm all target constraints `convalidated = true`; resume Segment C2 (idempotent). |
| **P6 · Post-Contract Complete** | Target Exact shape (`schema_version = T`, or same `D` with zero `kodex_expand_*` fences / transitional columns / private tables / invalid indexes). | Target `T` (or post-cleanup `T2`) binaries only. | Release session advisory lock, then on a **separate connection** under the same release ticket run `kodex-cloud-backend migrate --verify-only` (Exact + parity); **must pass both segments** before closing ticket. |

---

## 5. Irreversibility & Lost-Acknowledgement Recovery

- **Write intent & irreversibility**: Record explicit write intent in the release ticket **before**
  the first possible write. `rollback-expand.sql` is permitted **only** under separate approval
  when zero new-version writers have started, zero new writes or generation flips occurred, and
  removal is proven lossless. Once the first new write or generation flip occurs (or state is
  unknown), rollback is forbidden — fix forward only.
- **Lost acknowledgement / disconnect / timeout**:
  1. **Stop immediately** — never blindly re-run a script or switch versions.
  2. Verify on the primary that the original executor PID, its transactions, its advisory lock,
     and all `pg_prepared_xacts` are completely gone.
  3. On a fresh connection, inspect live catalog shape and accept **only** a single uniquely
     proven commit point from Section 4 above.
  4. Re-running the active script at an already-completed target state MUST perform **zero writes**.
  5. Complete verification with a separate-connection `kodex-cloud-backend migrate --verify-only`
     after releasing the session advisory lock.
