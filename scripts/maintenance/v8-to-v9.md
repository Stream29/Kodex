# PostgreSQL v8 -> v9: Orthogonal Session Lifecycle, Subagent Completion, and Control Queue Cutover

Use `v8-to-v9.sql` once on a v8 schema before starting a v9 Cloud Backend. It does not upgrade an earlier schema or an already v9 schema.

v9 establishes strict entity-scoped orthogonal axes:

- **Root Sessions (`parent_agent_id IS NULL`)** carry only the three-way container lifecycle (`Active | Scheduled | Archived` backed by `sessions.archived_at` and `schedules`) and never carry `agents.completion_status` (enforced by `agents_root_no_completion_check`).
- **Subagents (`parent_agent_id IS NOT NULL`)** carry delegation completion (`NULL | 'success' | 'failure'`) with zero runtime cleanup side effects (retired `completion-guard:*` outbox records and `ClearPending(from_completion = true)` internal commands).
- **Execution frontier projections** (`agents.frontier_kind`, `agents.last_error_turn_clock`, `agents.has_pending_ask`) replace full timeline scans for catalog and neighborhood reads.

## 1. Stop-Writer Maintenance Window and Backup

1. Close write admission and stop **all** v8 writers and delivery workers: Cloud Backend replicas, `WakeupOutboxWorker` processes, schedule runners, watchdogs, and maintenance jobs.
2. Take a restorable, quiescent v8 PostgreSQL backup and snapshot the configured Redis database (preserving `<prefix>:{*}:controls`, `<prefix>:{*}:controls_ver`, `<prefix>:{*}:admission:*`, and `<prefix>:watchdog:*`).
3. Rehearse both the PostgreSQL migration and the Redis `:controls` purge against an isolated copy before production cutover.

## 2. Run the PostgreSQL Migration (`v8-to-v9.sql`)

Run as the application schema owner (supply `-v read_only_role=...` if the dedicated read-only SQL login differs from `kodex_sql_ro`):

```sh
psql -X "$DATABASE_URL" \
    -v target_schema=kodex \
    -v read_only_role=kodex_sql_ro \
    -f scripts/maintenance/v8-to-v9.sql
```

The script locks `schema_version`, `agents`, `sessions`, `agent_commits`, `schedules`, and `pg_wakeup_outbox` in `ACCESS EXCLUSIVE MODE` and performs all changes in one ACID transaction:

1. **Schema additions**:
   - Adds `frontier_kind`, `last_error_turn_clock`, `has_pending_ask`, and `agents_last_error_turn_clock_check` on `agents`.
   - Adds `archived_at TIMESTAMPTZ` on `sessions`.
2. **Dirty `Error` tail repair (without touching `sessions.updated_at`)**:
   - For any Agent (root or subagent) whose initial frontier is `error` with a non-empty latest `unstable_snapshot`, appends `ordinal = 0` empty `unstable_snapshot` (`[]`) and `ordinal = 1` `continuation_invalid` (`{"type":"continuation_invalid","reason":"v8_to_v9_clear_pending_under_error"}`) in a single commit index group.
   - Leaves `sessions.updated_at` untouched so catalog activity order is never perturbed by migration maintenance rows.
   - Deletes stale `await-timeout:*` outbox rows belonging to those `error` Agents.
3. **NUL-safe `pg_wakeup_outbox` purge**:
   - Never casts raw `TEXT` `payload_json` directly to `jsonb`.
   - Short-circuits via `CASE WHEN strpos(o.payload_json, '"from_completion"') > 0` and escapes JSON `\u0000` sequences on a temporary copy via `pg_temp.kodex_v8_escape_nul` before `::json` inspection, deleting rows where `(safe->>'type') = 'clear_pending' AND json_typeof(safe->'from_completion') = 'boolean' AND (safe->>'from_completion') = 'true'` together with `command_id LIKE 'completion-guard:%'`.
   - Preserves ordinary `Steer` rows (including payloads containing `\u0000` or literal `"from_completion"` text) and ordinary user `ClearPending` rows.
4. **Frontier recomputation & revised D5-1 root backfill**:
   - Recomputes `frontier_kind` and `has_pending_ask` across all Agents and resets `last_error_turn_clock = NULL`.
   - For v8 `'success'` roots with schedules: keeps `archived_at = NULL` (`Scheduled`).
   - For v8 `'success'` roots without schedules: sets `archived_at = COALESCE(s.updated_at, s.created_at, statement_timestamp())` (`Archived`, safely handling empty sessions whose `created_at` and `updated_at` are both `NULL`).
   - For v8 `'failure'` roots: sets `archived_at = NULL` (`Active` / `Scheduled`).
   - Clears `completion_status = NULL` on **all** root rows, flushes deferred triggers (`SET CONSTRAINTS ALL IMMEDIATE`), and adds `agents_root_no_completion_check CHECK (parent_agent_id IS NOT NULL OR completion_status IS NULL)`. Subagents retain their original `completion_status`.
5. **View, grants, indexes, and version bump**:
   - Rebuilds `session_catalog_view` without `completion_status` (retaining `archived_at`, `session_lifecycle`, and `frontier_is_error`) and restores `SELECT` privilege to `read_only_role`.
   - Drops `idx_agents_roots_completion`, builds `idx_agents_roots_active_frontier`, `idx_sessions_unarchived_updated`, and `idx_sessions_env_cwd_unarchived_updated`, validates post-migration invariants, and updates `schema_version = 9`.

## 3. Purge Retired Completion `ClearPending` Entries from Redis `:controls`

During the **same stopped-writer maintenance window** (after stopping v8 writers and before starting v9 backends/workers), purge any already-delivered v8 internal completion cleanup commands from Redis `<prefix>:{<agentId>}:controls` lists. v9 `TurnControl.ClearPending` retired the four completion-cleanup fields (`from_completion`, `completed_by_terminal_id`, `allowed_pending_keys`, `completion_head_index`) and rejects unknown JSON fields under strict decoding.

Use either the backend's `:agent-core-turn-redis` maintenance purge primitive or the equivalent atomic per-key Lua procedure below (replacing `<prefix>` with your configured TurnStore key prefix, e.g. `kodex:turn`):

- **Exact removal predicate**: JSON object with `type == "clear_pending"` and JSON boolean `from_completion == true`.
- **Order & version invariant**: preserve exact raw bytes and FIFO order of every retained entry; whenever at least one entry is removed from `<prefix>:{<agentId>}:controls`, atomically `INCR <prefix>:{<agentId>}:controls_ver`.
- **Keys that MUST NOT be deleted or mutated**:
  - Ordinary user `ClearPending` entries (absent `from_completion`, `from_completion == false`, or non-boolean).
  - Ordinary `Steer` / `Resume` / `Compact` / `Revert` / `SwitchLlm` / `FailTurn` entries (including payloads containing `\u0000`).
  - Legacy unscoped deduplication keys `<prefix>:{<agentId>}:admission:<commandId>` (retain their remaining TTL so v9's read-only cutover fallback deduplicates in-flight retries without extending TTL).
  - Watchdog keys `<prefix>:watchdog:*`.

Operator Lua reference (executed per key returned by `SCAN 0 MATCH '<prefix>:{*}:controls'`):

```sh
PREFIX="kodex:turn"
LUA_SCRIPT='
local controlsKey = KEYS[1]
local versionKey = KEYS[2]
local items = redis.call("LRANGE", controlsKey, 0, -1)
local kept = {}
local removed = 0
for _, raw in ipairs(items) do
    local drop = false
    if string.find(raw, "\"from_completion\"", 1, true) ~= nil then
        local ok, obj = pcall(cjson.decode, raw)
        if ok and type(obj) == "table"
            and obj["type"] == "clear_pending"
            and type(obj["from_completion"]) == "boolean"
            and obj["from_completion"] == true then
            drop = true
        end
    end
    if drop then
        removed = removed + 1
    else
        kept[#kept + 1] = raw
    end
end
if removed > 0 then
    redis.call("DEL", controlsKey)
    for i = 1, #kept, 500 do
        local j = math.min(i + 499, #kept)
        redis.call("RPUSH", controlsKey, unpack(kept, i, j))
    end
    redis.call("INCR", versionKey)
end
return removed
'

redis-cli --scan --pattern "${PREFIX}:{*}:controls" | while IFS= read -r controls_key; do
    ver_key="${controls_key%:controls}:controls_ver"
    redis-cli --eval <(printf '%s' "$LUA_SCRIPT") "$controls_key" "$ver_key"
done
```

## 4. Post-Migration Verification

1. Verify PostgreSQL state in the target schema:
   - `SELECT version FROM kodex.schema_version;` returns `9`.
   - `SELECT count(*) FROM kodex.agents WHERE parent_agent_id IS NULL AND completion_status IS NOT NULL;` returns `0`.
   - `SELECT count(*) FROM kodex.pg_wakeup_outbox WHERE command_id LIKE 'completion-guard:%';` returns `0`.
   - As `kodex_sql_ro`, confirm `SELECT root_agent_id, session_lifecycle, frontier_is_error, archived_at FROM kodex.session_catalog_view LIMIT 5;` succeeds and `completion_status` is absent from `session_catalog_view`.
2. Start the v9 Cloud Backend, verify startup schema validation passes and `/readyz` returns `200`, and confirm existing root sessions, subagents, schedules, and timelines load cleanly before reopening external traffic.

## 5. Rollback Boundaries

- **If `v8-to-v9.sql` fails**: the entire PostgreSQL transaction rolls back automatically; fix the reported cause before retrying.
- **If PostgreSQL migration or Redis `:controls` purge succeeded, but pre-traffic verification fails**: keep writes closed and restore **both** the matching quiescent v8 PostgreSQL backup and the pre-cutover Redis snapshot together before restarting v8. Never start a v8 backend against a v9 schema, and never re-run `v8-to-v9.sql` on an already migrated schema.
- **Once v9 accepts new writes**: do not roll back blindly to v8, as restoring the v8 snapshot discards all v9 work and requires a separate incident recovery decision.
