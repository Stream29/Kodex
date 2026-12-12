# PostgreSQL v7 -> v8: `spawn_terminal` cutover

Use `v7-to-v8.sql` once on a v7 schema before starting a v8 Cloud Backend. It does not upgrade an earlier schema or an already v8 schema. The migration takes `ACCESS EXCLUSIVE` locks on `schema_version`, `agents`, and `agent_commits` and rewrites historical `tool_command_execution` and affected `unstable_snapshot` rows in a single transaction.

## Coordinated environment daemon upgrade (control protocol v5)

This release also bumps `EnvironmentControlProtocolVersion` and `MinSupportedEnvironmentControlProtocolVersion` to **`5`** because `EnvironmentOperation.ExecCommand` (`"exec_command"`) has been replaced by `EnvironmentOperation.SpawnTerminal` (`"spawn_terminal"`).

- Upgrade **every** connected `kodex-core` environment daemon alongside the Cloud Backend.
- Any older v3/v4 daemon attempting to connect to a v8 backend is rejected at WebSocket handshake with `UNSUPPORTED_PROTOCOL` instead of silently failing to decode tool dispatch frames.

## Stop writers and back up before migrating

1. Close write admission and stop **all** v7 writers (backend replicas, schedule runners, and maintenance jobs).
2. Take a restorable, quiescent v7 PostgreSQL backup and rehearse `v7-to-v8.sql` against an isolated copy before production cutover.

## Run the migration

Run as the application schema owner:

```sh
psql -X "$DATABASE_URL" \
    -v target_schema=kodex \
    -f scripts/maintenance/v7-to-v8.sql
```

What the single transaction rewrites:

1. **`agent_commits` with `type = 'tool_command_execution'`**:
   - `action.type = 'spawn_terminal'` becomes `type = 'tool_spawn_terminal'` with a flattened `spawn_terminal_tool_event` payload (`arguments` lifted out of `action`, preserving `call_id`, optional `item_id`, and `result`).
   - `action.type = 'exec_command'` becomes `type = 'tool_spawn_terminal'` when `cmd` and `name` satisfy `SpawnTerminalArguments` invariants:
     - `timeout` is derived from `yield_time_ms` as ceiling nonnegative whole seconds (`0 -> 0`, `1..1000 -> 1`, `10000 -> 10`).
     - `notify_on_exit` is set to `true`.
     - `workdir` and `shell` are preserved when present and non-null.
     - `max_output_tokens` is preserved when `> 0`, otherwise normalized to `10000`.
     - Malformed legacy `exec_command` rows (for example blank `cmd` or invalid `name`) are archived losslessly as `type = 'fallback_json_tool'` (`name = 'exec_command'`).
   - `action.type = 'write_stdin'` is archived as `type = 'fallback_json_tool'` (`name = 'write_stdin'`, `success = (result.type == 'output')`).
2. **`agent_commits` with `type = 'unstable_snapshot'`**:
   - Guarded by `strpos(c.payload_json, '"command_execution"') > 0` so unrelated snapshots (including snapshots containing escaped `\u0000` sequences) are never touched.
   - Preserves array order while rewriting only `type = 'command_execution'` elements:
     - `action.type = 'spawn_terminal'` -> flattened `{"type":"spawn_terminal",...}` (`PendingSpawnTerminal`).
     - `action.type = 'exec_command'` -> `invalid_tool_call` (`name = 'exec_command'`, `"The built-in exec_command tool has been retired."`).
     - `action.type = 'write_stdin'` -> `invalid_tool_call` (`name = 'write_stdin'`, `"The built-in write_stdin tool has been retired."`).
3. **Post-checks & version bump**:
   - Asserts zero remaining `tool_command_execution` commits and zero remaining pending `command_execution` entries, then updates `schema_version.version = 8`.

## Post-migration verification

1. Confirm `SELECT version FROM kodex.schema_version` returns `8` and `SELECT count(*) FROM kodex.agent_commits WHERE type = 'tool_command_execution'` returns `0`.
2. Start the v8 Cloud Backend and upgraded v5 environment daemons, verify `/readyz` returns `200`, and confirm migrated timelines read back cleanly.
3. If the transaction fails, all changes roll back automatically. Once v8 accepts writes, do not start a v7 backend against the v8 schema or re-run `v7-to-v8.sql`.
