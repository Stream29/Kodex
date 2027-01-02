# Kodex

Kotlin Multiplatform implementation for Codex.

> Candidate status: this documentation reflects an undeployed local candidate (`version.txt`: `0.21.2`, pending same-version bump before cutover; PostgreSQL schema `v32` via offline `v29 → v30 → v31 → v32` for email verification & SMTP, SQL query model `v4`). When neither `--smtp-config` nor `KODEX_SMTP_CONFIG` is configured on API/All, email verification is explicitly disabled (`EMAIL_VERIFICATION_DISABLED` / `409`); bootstrap tenants and the first Owner via email-less `user init`. The dual-track compaction write gate has been removed in this local candidate; all providers unconditionally write the new `window_state` format while preserving read compatibility for historical rows. No production rollout or production verification conclusions apply. See [deployment and offline migration](app/cloud-backend/README.md) and [v31 → v32 migration guide](scripts/maintenance/v31-to-v32.md) for backend runbook details.

[UI showcase](https://stream29.github.io/KodexDocs/)

## Try It

Give your coding agent this prompt:

> Install and configure Kodex from https://github.com/Stream29/Kodex for this machine: inspect the latest release, choose the matching native CLI.

## Command-line entry points

- For the interactive graphical workbench, open your `kodex-cloud-backend` URL directly in a browser. Full-screen `kodex tui` has been retired and exits with code `2` directing users to the Web app.
- `kodex config login --backend-url <url>` uses browser approval, a hidden password prompt (`--login <USERNAME_OR_EMAIL> --password`), a regular password file (`--login <USERNAME_OR_EMAIL> --file <path>`), or standard input (`--login <USERNAME_OR_EMAIL> --stdin`, strict UTF-8 up to 64 KiB, stripping at most one trailing LF or CRLF; `-` is not an alias) and saves the client token to unified `~/.kodex/auth.yml` (`0600`). `--password`, `--file`, and `--stdin` are mutually exclusive; `--file` and `--stdin` require `--login`. `--token` accepts a preissued credential and cannot be combined with `--login`, `--password`, `--file`, or `--stdin`. `kodex config status` reports the effective configuration (`display_name`, `username`, `tenant_name`, `role`) without printing tokens or internal UUIDs; `kodex config logout` clears the client token (deleting `auth.yml` when no daemon section is present).
- Each supported platform (Linux x64/arm64, macOS arm64, Windows x64) ships a single self-updating `kodex` (`kodex.exe` on Windows) binary containing the CLI, Daemon, and updater—with no separate thin launcher, resident updater, or cached `kodex-core` selection.
  - Installation ownership and binding: automatic updates replace only a local, user-writable, non-shared, non-elevated real entry (`$HOME/.local/bin/kodex`, `%LOCALAPPDATA%\kodex\bin\kodex.exe`, or an equivalent user-owned private directory; Windows requires Windows 10 1809+ local NTFS supporting hardlinks and `FileRenameInfoEx`). On read-only or unsupported paths/hosts, ordinary CLI commands and offline diagnostics remain available, updates fail, and managed `daemon run` / `daemon enroll` reject before connecting or redeeming. Official installations bind to `https://kodex.stream0.top` (static assets `https://assets.kodex.stream0.top`); self-hosted installations require an explicit separate private directory bound to their canonical release origin (`--backend-url` never rebinds an installation). Ordinary CLI commands may still connect to other backends without overwriting the installation, while managed `daemon run` and `daemon enroll` targets must match the bound release origin. An unbound user binary at the official default path can be claimed only when it matches the current official manifest v2 with no unsettled transaction; otherwise reinstall from a trusted connect script.
  - Local maintenance and ordinary CLI updates: `kodex launcher status`, `kodex launcher update [--backend-url <url>]` (printing `<version> <sha256>` on a verified update or up-to-date match without rebinding), and `kodex launcher clean` operate strictly on the current single installation (preserving the live entry, last rescue backup, receipt, lock, and any legacy caches outside the installation). Ordinary CLI commands auto-update by default on an initial unexecuted `426` or pre-dispatch protocol mismatch against the bound release origin (at most one re-entry after verifying startup image and immutable request/credential bindings). Remote commands selecting `--stdin` run a protocol check before reading standard input so a pre-read `426` can re-enter once before fd 0 is consumed; the CLI never replays after standard input has been read, after started streams or writes, login writes, password-file reads, enrollment redemption, partial writes, or unknown outcomes. Set `KODEX_NO_AUTO_UPDATE=1` to explicitly disable automatic updates for ordinary CLI commands; manual `kodex launcher update` and managed daemons ignore `KODEX_NO_AUTO_UPDATE`.
- `kodex daemon register --backend-url <url> --env-id <id> --name <name>` (supporting the same `--login`/`--password`/`--file`/`--stdin` or `--token` options and mutual-exclusion rules; writes registration only) or `kodex daemon enroll` (redeeming a single-use `--token`, with optional `--scope`) saves the `daemon` section (and for `enroll`, its paired 1:1 `client_token`) into `~/.kodex/auth.yml` (`0600`). `kodex daemon run` connects the outbound local execution daemon to its bound `kodex-cloud-backend`.
- Managed `kodex daemon run` checks for bound-origin updates while online, before reconnecting, and on protocol rejections (`UNSUPPORTED_PROTOCOL` / `426` / `INVALID_HELLO`). No opt-in flag is needed, and `KODEX_NO_AUTO_UPDATE` never disables managed daemon updates.
  - After a verified update, `daemon run` drains work, completes cleanup, unregisters signal handlers, verifies the committed receipt and installed entry on disk, and releases its instance lock before handing off once for the same backend and environment. POSIX replaces the process in place via same-PID `exec` (without a login shell); Windows uses the same `kodex.exe` as a waiting parent that spawns the child and restarts only on clean exit `85` (never replaying on spawn failure or unknown wait status). A stop signal, cancellation, or failed cleanup prevents automatic restart. `--auto-update-handoff` is accepted for syntax compatibility only.
  - `daemon enroll` checks for a bound-origin update before redeeming the token (re-entering at most once before redemption; any pre-redeem failure stops without redeeming). Token redemption and `~/.kodex/auth.yml` persistence happen once each. Foreground enrollment continues into `daemon run` using only the verified installed entry path, the actual saved configuration path, and the saved non-secret run target (POSIX same-PID `exec`; Windows transitions directly into the `run` waiting parent, capped at two waiting layers when a pre-redeem update occurred)—never forwarding the enrollment token or original `enroll` arguments. Background enrollment preserves explicit `--kodex-bin <PATH>` wrapper paths, exact path encoding, `systemd`/`launchd`/Windows logon task/`nohup`/`Start-Process` 20-second per-stage budgets, pre-run-only fallback, and no retry after an unconfirmed launch submission. A launch receipt does not prove the daemon is online; check `kodex daemon status --config <path>` (offline; does not infer the running version from the entry or lock file) and `kodex environment list`. Existing legacy two-file installations are not migrated automatically.
- `kodex --help` renders the local static command tree and adds mounted MCP servers from the first catalog snapshot (bounding remote MCP discovery to 1.75s, handling initial `426` update recovery outside that budget, and falling back offline with exit `0` while still listing all static remote and local commands). Static subcommand `--help` and pure syntax errors resolve locally without network calls (exit `0` and exit `2` respectively).

The full-screen `kodex tui` entry point is retired (exiting with status `2`): use the
browser Web workbench for interactive sessions, replace `kodex help` with `kodex --help`,
and run ordinary CLI commands (`kodex config login`, `kodex session list`, `kodex daemon run`,
etc.) directly. Running `kodex` without arguments displays help.

### Sessions and Agents

These commands connect to an already-running backend; they do not start or switch it.
To create a session, connect a `kodex daemon` from the intended execution machine,
even if that machine also hosts the backend. See [daemon registration](app/cloud-backend/README.md#4-issuing--revoking-tokens-and-environments).

```sh
kodex environment list
kodex session list --include-archived
kodex agent list --limit 20
kodex agent list --parent 12
kodex agent spawn --root --name 'Build review' --cwd ':env:workstation:~/project'
kodex session spawn --cwd ':env:workstation:~/project'
kodex agent submit --agent 12 --file 'workstation:~/prompt.txt'
kodex agent status --agent 12
kodex agent read --agent 12 --last 20
kodex agent rename --agent 12 --name 'Build review'
kodex agent fork --agent 12
```

`agent spawn [--root]` creates a direct child when called inside an Agent invocation
(`--name` and one of `--message`, `--file`, or `--stdin` required), or an independent root Session when
`--root` is passed or outside an Agent invocation (`--name` and `--message`/`--file`/`--stdin`
optional). `session spawn` remains the root-only compatibility entry point. Its receipt
includes `agent_id`, `root_agent_id`, `parent_agent_id`, and `session_type`. Use the
Agent ID with `--agent` to manage the Session or Agent.

The native CLI parses remote commands locally once and calls shared business HTTP APIs directly
(legacy `POST /api/cli` command forwarding is retired). Commands that accept
`--file [<env>:]<path>` read a regular UTF-8 file from the Daemon (inside an Agent invocation,
relative paths resolve against the CLI working directory on the calling Agent's environment;
outside an Agent, pass an absolute path, `~/path`, or `<env>:<path>`). Pipes, `/dev/fd`,
and process substitution are unsupported for `--file`.

To pipe text, JSON, SQL, or credentials directly from the local CLI process, pass explicit
`--stdin` on any supported command:

- Supported commands: 19 remote static commands (`agent spawn/submit/throw/sql`, `session spawn`,
  `ask create/answer`, `llm add-codex-api/add-deepseek-responses/add-gemini-interactions/update`,
  `schedule create/update`, `search`, `settings set`, `script add/update/spawn/write`), dynamic
  MCP tool JSON arguments, and local password sign-in (`config login`, `daemon register`).
- Mutual exclusion: `--stdin` cannot be combined with `--file` or the same slot's inline option
  or operand (`--message`, `--query`, `--json`, `--api-key`, `--script`, positional `SCRIPT` or
  `CHARS`). `agent sql` also excludes `--schema`; `search` also excludes `--query`, `--domain`,
  and `--recency`; `llm add-deepseek-responses` and `llm add-gemini-interactions` accept only
  `--file` or `--stdin` (never `--api-key`); `config login` and `daemon register` accept at most
  one of `--password`, `--file`, or `--stdin`, require `--login` with `--file`/`--stdin`, and
  reject combining any of them with `--token`.
- Read timing, limits, and encoding: standard input (fd 0) is read once to EOF only after full
  syntax validation passes (and after the pre-read protocol probe on remote commands). Help flags,
  syntax errors, literal `--stdin` used as another option's value, and commands not selecting
  `--stdin` never read fd 0. `-` is never an alias for `--stdin`. Input must be strict UTF-8,
  capped at 64 KiB for `agent sql` and local passwords (`config login`, `daemon register`) and
  1 MiB for all other `--stdin` commands. Ordinary text is never trimmed; local passwords strip
  at most one trailing LF or CRLF; provider secrets follow existing consumer validation. Read
  payloads are never copied into argv, environment variables, replay files, or diagnostics.
- Exclusions: `agent commit` remains `-m`/`--message` only; `image` does not accept binary stdin;
  `script write --eof` closes the remote script run's stdin independently of local CLI stdin EOF.

`submit` and `resume` return when the backend accepts the work, not when it
finishes. Inside an Agent shell, `spawn` inherits the calling Session's model
configuration and, if the execution environment is unchanged, its working directory.
Outside an Agent shell, `spawn` uses the new-session default environment or, if
unset, the sole online daemon. Otherwise select one with `--cwd :env:<env_name>:<path>`.
Without `--cwd`, a standalone session with no caller starts in the selected
daemon's home, not the CLI or backend directory.

For `session spawn`, `agent spawn` and `agent config set`, `--cwd` accepts a path
or `<env_name>:<path>`. If `C` names a unique non-revoked environment (even
offline), `C:/repo` is both. All three commands now reject it before creation or
queueing. The same applies to `C:\repo` and names containing slashes like `team/dev`.
Check that the server's `--help` lists these markers before upgrading scripts:

- `--cwd :env:C:/repo` selects `/repo` on `C` now. Check `kodex environment list`
  for a unique, non-revoked, case-sensitive name without a colon. Only the first
  colon after `:env:` separates the name and path (`:env:win:C:/repo`).
- `--cwd :path:C:/repo` keeps the drive path without looking up `C`. Spawn uses
  the inherited or default environment; config set uses the target Agent's
  environment when the change runs. Use this form even if a matching name
  disappears or changes later. The payload must itself be a valid bare path,
  not a selector like `win:/repo`.

Without a marker, an unknown prefix falls back only if the whole value is a
valid path. Duplicate or revoked-only names now fail even for config set;
use `:path:` if you meant a path. Don't paste `config get` or `status` labels
back blindly: verify the name or use `:path:` to stay on the same environment.

`agent list` pages Agents in descending `updated_at` order (defaulting to unarchived
root Sessions; filter by `--parent ID`, repeatable/comma-separated `--types` from
`Subagent`, `Root.Active`, `Root.Scheduled`, `Root.Archived`, `--offset`, and `--limit`).
`agent read --agent ID` reads whole commit groups in ascending `(commit_index, ordinal)`
order with optional `--types`, `[--from, --to]`, and `--first`/`--last` (each call reads
independently against the current `revert_clock`; consecutive pages may observe different
clocks). `agent rename --agent ID --name TEXT`
renames any root Agent or subagent immediately without affecting execution, while
`session rename --agent ROOT_ID --name TEXT` remains root-only.

`session list` returns root Session summaries in `result.items[]` (without
`session_type` or `state`); pass a session's `root_agent_id` to
`kodex agent status --agent ID` to read `result.session_type` and `result.state` for
catalog role and execution progress. `agent list` also includes `session_type` and
`state` on each entry in `result.items[]` (paged, so a specific target may not appear
on the default first page; use `--parent ID` for direct children).
A root Agent and a subagent use the same execution states. A scheduled Session
can finish a run with a failure and still be scheduled. Archiving a Session
does not stop a running turn.

`agent fork` copies the explicitly selected root or child Agent's current effective
history into a new independent Session. The JSON result contains the new
`root_agent_id`. Forking does not start a turn. When replacing
`session fork` in a script, pass the source Agent ID to `--agent`, not the old
`--session` value. There is no `session fork` alias.

Remote CLI commands are formatted locally over shared business HTTP APIs and classified by deliverable:

- Operation (single JSON envelope on stdout): `session`, `agent` (including `config get/set` and all `sql` modes), `environment`, `schedule`, `script` (`list/refresh/add/update/remove`, `spawn/runs/details/write/kill` in the unreleased Script R1 candidate `3494b467`; currently released builds still expose `shell` and `terminal`), `acp`, static `mcp`, `llm` (replacing retired `provider` in the local `0.23.2` candidate), `settings`, `hook`, and `ask create` (without `--wait`), `ask get`, `ask list`, `ask answer`.
- Content (raw text or empty output): single `script read` (released builds: `terminal read`), `tool list`, `search`, `image`; local `launcher status/update/clean`, `daemon register`, default `daemon status`, non-foreground `daemon enroll`.
- Native result (direct protocol payload, no envelope): `ask create --wait`, `ask wait`, `event await`, dynamic MCP (`CallToolResult` / `isError`); local `config login/status/logout`, `daemon status --json`.
- Stream or interactive: `script read --follow` (JSON lines; released builds: `terminal read --follow`); local `daemon run`, `daemon enroll --foreground`.

Operation responses emit one UTF-8 JSON line with mutually exclusive `result` or `error` (never emitting the opposite branch key or `null`). Empty results use `{}`, and list responses use `result.items` (including `session list`, `script runs`, and `llm list`, which retains `tool_routing` and `default_provider_id`). In the unreleased Script R1 candidate (`3494b467`), `script list/refresh/add/update/remove` return `result.interpreters` and `result.defaultInterpreter` (with `owner` preserved and `spec.type` projected as `built_in` or `custom_script`), while `script spawn/write/details/runs` project `command` to `script`, `shell` to `interpreter`, and `exited_event_id` to `script:<ref>:exited` (retaining `ref`, `lifecycle`, counts, and `output_issue`). `llm models list` retains `result.baseModels`.

```json
{"ok":true,"result":{"items":[]}}
{"ok":false,"error":{"code":"already_answered","message":"The question has already been answered.","phase":"answer","outcome":"rejected"}}
```

`error` always contains `code`, `message`, `phase`, and `outcome` (`rejected`, `failed`, or `unknown`), and omits unset optional `agent_id`, `root_agent_id`, `parent_agent_id`, and non-empty `details[]` (`{"type":...,"data":{...}}`, such as `acp_probe`, `acp_usage`, `mcp_oauth`, `provider_test`, or `sql`). Exit code `0` matches `ok:true`; exit code `1` matches `ok:false` (as well as output write failures or unconfirmed remote errors). Syntax and usage errors—including invalid local `--stdin` reads or input conflicts—return raw diagnostics on stderr with exit code `2` without issuing a business request. If `outcome` is `unknown`, check what happened before retrying; the CLI never replays an unconfirmed write or started stream. `session delete --agent ID` is permanent and does not ask for confirmation. Run `kodex session --help` and `kodex agent --help` for the full argument lists.

### Structured questions

See `kodex ask create --help` and `kodex ask answer --help` for JSON fields
and matching examples. A root Agent asks the user; a subagent asks only
its direct parent. A parent can ask its own parent or the user in a
separate question. An answer is never forwarded automatically.

Users can fill in the Web form, or list pending root questions with
`kodex ask list --agent ROOT_ID`. An Agent's `kodex ask list` shows pending
questions from direct children. Users can inspect a child's question but
only its direct parent can answer it. Agents cannot answer themselves.

Use the full `ask_id` (`AGENT:LOCAL`) for `get`, `answer` and `wait`.
Run `kodex ask get 42:7` only if you need to inspect the question. For
example, if the only field is `q` and Atlas is an option, choose **one**
of these alternatives (user answering a root or parent answering a child):

```sh
kodex ask answer 42:7 --json '{"answers":{"q":{"answers":["Atlas"]}}}'
kodex ask answer 42:7 --json '{"answers":{"q":{"answers":[],"user_note":"Either is fine"}}}'
kodex ask answer 42:7 --json '{"answers":{"q":{"answers":[],"skipped":true}}}'
```

Instead of `--json`, callers can pass `--stdin` (strict UTF-8 JSON up to 1 MiB,
mutually exclusive with `--json` and `--file`) or `--file workstation:/tmp/answer.json`
on an online environment. Without an environment name, users need exactly
one online environment and an absolute or `~/` path. A parent Agent can
use `--file answer.json` relative to the calling process's working directory
on its host. With `--file`, the Daemon reads a regular UTF-8 file; the CLI does not upload it.

#### Which version receives the answer?

The standalone command accepts the first valid answer while the question
is pending under the write lock. It does not remember an earlier `get` or
pre-read a clock. A revert before submission or during file reading can
leave the same question pending, so the answer can apply after that revert.

The Web app binds the draft to the displayed form automatically. Its A58
request still requires `expectedRevertClock`. A mismatch (`REVERT_CLOCK_MISMATCH`,
409) writes nothing. Review the current form; never transfer an old draft
automatically.

CLI commands (`agent read`, `agent revert`, and `ask answer`) never take a
clock flag; `--expected-epoch` and `--expected-revert-clock` are rejected as
unknown options (exit 2) before any business call.

#### Delivery and recovery

By default `ask create` returns a receipt. PostgreSQL saves the first answer
and records its event together; asynchronous event delivery is separate.
`ask create --wait` creates first, then waits without event delivery or
automatic continuation. It returns only the answer, not an initial ID or
resume cursor. On failure or disconnect, cleanup can withdraw only a still
pending synchronous question in the same revert generation. Disconnecting
`kodex ask wait AGENT:LOCAL` never withdraws the question. This passive wait
also returns only the answer and can recover a retained answer.

- Cancellation, disconnect or unreadable output does not rule out a write.
  Check the original receipt and `kodex ask get AGENT:LOCAL`. If creation
  returned no usable ID, the asking Agent can search its own history with
  `kodex ask list --agent YOUR_AGENT_ID`. Other lists show only pending
  questions. Stop if missing, withdrawn or uncertain. Recreating can duplicate
  a question. Never rewrite a recorded answer.
- A revert drops pending synchronous and still ACP-bound questions and
  can restore ordinary pending questions. Old waits do not follow the new
  generation. Reconsider intent before answering again: a pending question
  may already have been answered before a revert. There is no cross-generation
  deduplication.
- For uncertain event waits, check received output first. If still available
  and needed, observe the original `resolved_event_id` again. Neither timeout
  nor failure warrants another answer. Even an occurrence does not prove
  consumption. Check the asking Agent's `AskUserAnswered` history and delivery
  source key (including legacy bare event IDs). Recover through the original
  delivery queue, not by answering again. A revert retaining the answer does
  not reissue its notification in the new generation.

#### Upgrading Ask integrations

The native CLI parses remote commands locally and calls shared business HTTP APIs;
legacy `POST /api/cli` command forwarding is retired (mismatched protocol versions
return `426`, matching versions return `404` without reading the body). Coordinate
CLI and backend upgrades together rather than mixing versions. Only the following
structural fields change, never user keys:

| Location | Previous | Current |
| --- | --- | --- |
| `ask answer` condition | required `--expected-epoch` | removed (binds under the write lock) |
| Async `create`, `get`, each `list` entry, `answer` result's `entry` | `expected_epoch` | `revert_clock` |
| Entry's `answer` object | `resolved_epoch` | `resolved_revert_clock` |
| Successful `answer` result, outside `entry` | `expected_epoch` | `resolved_revert_clock` |
| `event await` (external or managed ACP) and `await_event`, only `ask_answered` payloads | `epoch` | `resolved_revert_clock` |

The receipt reports the actual write clock. Later reads can show a newer
`revert_clock` while the answer and event retain their settlement clock.
`resolved_event_id` targets the current generation while pending. For an
answered legacy or forked entry without a settlement clock, the clock is
omitted and the event ID is null. Wait payloads retain the local question ID.

Raw snapshots (`Snapshot.AskUser.entries[].answer`), child notices
(`IndexEvent.Steer.SubagentAsk`) and observed `ask_answered` events use
`resolved_revert_clock`, `child_revert_clock` and `resolved_revert_clock`
respectively, including in `agent read` and SQL query model v4
(`$.child_revert_clock`). Historical read-only
`AwaitEventInput`/`AwaitEventTrigger.AgentStopped` records retain
`(expected_)cache_nonce`.
`agent read`, `agent revert` and `ask answer` reject `--expected-epoch` and
`--expected-revert-clock` as unknown options (exit 2) before any business call.
Each CLI invocation binds independently on the server. Never decode wait output
as a raw event.

1. Inventory scripts, strict readers, saved prompts and long waits. Stop
   incompatible consumers, drain in-flight calls and outbox deliveries, and
   run the offline `v29 → v30 → v31 → v32` migrations before enabling the new release (no dual-read or
   dual-write, no mixed old/new versions; see [v31 → v32 migration guide](scripts/maintenance/v31-to-v32.md)). Recompile Kotlin consumers against the renamed APIs.
2. Switch backend, runtime, help and instructions together. Verify every
   instance before enabling new calls. Previously delivered text stays stale.
   `--expected-epoch`, `--expected-revert-clock`, repeated or mixed answer options
   fail before writing (exit 2). Remove clock flags from CLI callers; RPC and
   UI callers keep their versioned requests.
3. Before writes resume, roll back consumers, services and data together to
   the matching pre-cutover snapshot; old servers require the old option for
   both roles, so do not fetch a clock to replay an unguarded call. After
   writes resume, fix forward instead of downgrading.

#### Upgrading Script integrations (`3494b467` candidate, unreleased)

In the local Script R1 candidate (`3494b467`, `version.txt`: `0.21.2`, PG schema `v32`, not yet released or fully verified end-to-end), `kodex shell` and `kodex terminal` merge into `kodex script` (`list`, `refresh`, `add`, `update`, `remove`, `spawn`, `runs`, `details`, `read`, `write`, `kill`; `--interpreter` replaces `--shell`, `runs` replaces `terminal list`, `SCRIPT` replaces `COMMAND`), and the model tool becomes `spawn_script(script, name, timeout, notify_on_exit?, workdir?, interpreter?, max_output_tokens?)` (`interpreter` remains optional in `3494b467`).

- Retired commands and MCP names: `shell` and `terminal` are kept in `retiredCliTopLevelNames` (exit code `2`, usage diagnostic pointing to `kodex script`, no execution aliases, omitted from normal help and `tool list`). `cliReservedTopLevelNames` reserves active names plus `shell` and `terminal` against new or renamed MCP servers; existing `script`, `shell`, or `terminal` MCP entries remain inspectable, renamable, and deletable, are never mounted dynamically, and report `reserved_name_conflict` in `kodex mcp list`/`status`. Notify owners before cutover; do not auto-rewrite configs.
- Unchanged contracts: HTTP routes `G67`/`G70`/`G71` and `G110`/`G111`/`G112`/`G114` (IDs, URLs, DTO wire names, error codes), Daemon control frames, CLI follow cursors, `cloud_environment_shells`, Redis keys, internal `terminal:<ref>:exited` ledger keys, and raw `agent read`/`agent sql` stored names do not change. Known stale wording: `tool/spawn-terminal/src/commonMain/kotlin/io/github/stream29/kodex/tool/spawnterminal/SpawnTerminalSchemas.kt:7` still references `<shells>` and `kodex shell list` and should be updated before merge.
- Cutover: prepare matching artifacts, previous binaries, and the caller list; stop new dispatch; drain old processes, prepare tickets, readers, and pending exit deliveries (pause if draining cannot finish; never kill long-lived jobs or clear events). Switch backend, Daemon, CLI, and UI together without mixing versions, and verify protocol mismatch `426` and Daemon `agent_hello` `UNSUPPORTED_PROTOCOL` rejection. Old ACP hot connections do not resend static prompts: after draining old connections, resume via `DaemonAcpOwner.resume` with the original external ID and verify the system prompt or first fallback (clients with prompt injection disabled must be synced by their owners). Never clear history, blindly open new sessions, or replay old commands.
- Rollback: if cutover fails before switching, keep the previous release. After switching, freeze dispatch, resolve unknown receipts, and drain in-flight work; roll back the whole set only on the same storage baseline when the previous binaries can read newly written rows and callers/context can revert together. Otherwise stop writes and fix forward without downgrading the database or replaying commands.
- Caller inventory (for owners to migrate; do not modify unapproved external state): BuildKodex `.agents/skills/observe-kodex/scripts/collect.py:2717` (still calls `kodex terminal spawn`; migrate to `kodex script spawn`, keeping `ref`, inner exit code, and no-restart on lost receipts), external readers `#6168` (`#6168:73:1`), `#3788` (`#3788:14003:1`), callers of `~/.agents/skills/kanban-planner/watch_discussion.py`, plus uninventoried external scripts, schedule templates, armed readers, saved prompts, ACP clients, and reserved-name MCP configs.

### Switching ACP clients and model providers

> Candidate migration notice (unreleased local candidate on `0.23.2`, not yet
> deployed): the 12 static provider-management commands moved from
> `kodex provider` to `kodex llm` (`list`, `add-codex-api`,
> `add-deepseek-responses`, `add-gemini-interactions`, `update`, `delete`,
> `test`, `routing`, `models list`, `models refresh`, `login`,
> `transfer-scope`; `llm invoke` is not included in this change). There is no
> `kodex provider` alias: bare `kodex provider`, subcommands, and `--help` exit
> with code `2` locally at the CLI syntax entry point without network calls and
> point to `kodex llm`. Options such
> as `--provider` and `--llm-kind`, response fields, and failure `phase` values
> (`provider_*`) are unchanged. For provider API keys, `llm add-codex-api` and
> `llm update` accept `--api-key`, `--file`, or `--stdin` (mutually exclusive),
> while `llm add-deepseek-responses` and `llm add-gemini-interactions` accept
> only `--file` or `--stdin` (never `--api-key`). Both `llm` and retired `provider` are reserved
> top-level CLI names: neither mounts as a dynamic MCP domain or can be newly
> added/renamed as an MCP server, while existing `llm`/`provider` MCP entries
> remain inspectable, editable in place, manually renamable, and removable and
> report `reserved_name_conflict` in `kodex mcp list`/`status`. Coordinate
> callers and backend/CLI upgrades together rather than mixing versions.

You can delete a client or provider even if a root Agent, an archived Session
or a subagent still references it. Deletion preserves the original ID in the
Agent's current configuration and history. You can still list the Session,
open its history and switch the same Agent to an available target.

Use `kodex agent config get` to inspect the binding. To switch to ACP, choose
a client in the Agent's environment. Replace the example IDs with your own.

```sh
kodex agent config get --agent 12
kodex acp client list
kodex agent config set --agent 12 --acp-client "$CLIENT_ID" --resume false
```

Each switch replaces the entire model selection. For ACP, pass one
`--acp-config key=value` for each override you want to keep. Omitting all
overrides selects the client's defaults.

For a provider, choose a model and supported options from its catalog. For
example, to select a Codex model that supports high reasoning effort:

```sh
kodex llm list
kodex llm models list "$PROVIDER_ID"
kodex agent config set --agent 12 --provider "$PROVIDER_ID" --model "$MODEL" \
  --reasoning-effort high --resume false
kodex agent config get --agent 12
```

Codex and DeepSeek require `--reasoning-effort`. For Gemini, `--reasoning-effort`
is optional (omit it to use the server default). Only Codex accepts `--service-tier`
(`priority`, `flex` or `ultrafast`); omit the option for standard routing.
When a delegated caller's catalog does not contain the target provider ID, pass
`--llm-kind codex|deepseek|gemini`; protocol is never guessed and the target owner
revalidates at the safepoint.

`agent config set` returns `agent_id`, `command_id`, and `accepted: true` (HTTP 202),
confirming that the command was queued rather than applied. Check the current
configuration with `kodex agent status --agent 12` or watch the session for
changes and rejections. Don't automatically resubmit an unconfirmed change.
`kodex agent config get --agent 12`
returns `runner_kind`, tagged `llm_config`, and ACP runtime fields when applicable.
All runners use `kodex agent submit`, `kodex agent status` and `kodex agent stop`.

Trying to run with a missing client or provider reports an error identifying
the missing target. Kodex never silently switches the Agent to another one.
New Sessions and subagents cannot select or inherit a missing target.

### Schedules

```sh
kodex schedule create --agent 12 --cron 'CRON_TZ=Asia/Shanghai 0 9 * * 1-5' --description 'Weekday CI review' --message 'Inspect CI status and summarize failures.'
kodex schedule list --agent 12
kodex schedule list --all
kodex schedule update 42 --delay-seconds 86400 --description 'Follow up tomorrow'
kodex schedule update 42 --enabled false
kodex schedule delete 42
```

`schedule list --all` requires Operator access and returns Responses and ACP
schedules (enabled schedules sorted by trigger time, followed by paused schedules)
with session metadata. It cannot be combined with `--agent`.
For `create` and `list`, pass `--agent` (a non-archived root Session) or use the current Agent.
`create` requires `--description`, one message source (`--message`, `--file`, or `--stdin`, mutually exclusive), and one trigger.
An Operator may edit or delete any schedule; a scoped CLI credential may only
edit or delete schedules for its bound Agent. `schedule update`
needs at least one field (`--description`, `--message`/`--file`/`--stdin`, `--enabled true|false`,
or a trigger) and leaves omitted fields unchanged. Use exactly one of `--at`
(an ISO-8601 instant), `--delay-seconds` (a positive number of seconds), and
`--cron` to replace the trigger. Cron triggers require an explicit timezone prefix
(`CRON_TZ=<IANA_ZONE> <5-field>`, such as `'CRON_TZ=Asia/Shanghai 0 9 * * 1-5'` or
`'CRON_TZ=UTC 0 1 * * 1-5'`); bare 5-field expressions without `CRON_TZ=` are rejected.
Schedules are statically delivered to the target root Session and cannot be manually
awaited via `kodex event await`. Use schedules only for user-requested scheduled tasks
or reminders, not for waiting or delayed checks during active work.

The **Schedules** tool window on the left in Web shows enabled and paused
schedules grouped by session, with a current-session filter. Open an entry to
jump to its target, or use its menu to pause/resume, edit the trigger, description,
or message, or delete with confirmation. Displayed trigger times use the viewer's
local time zone alongside cron timezone tags. Create new schedules from the CLI.

### Wait for an event

```sh
kodex event await --event agent:12:stopped:7 --timeout 300
```

Replace the example ID with an event ID from command output. Agent status returns
stop event IDs for individual turns; `script` commands (released builds: `terminal`) return `exited_event_id` (`script:<ref>:exited` in Script R1 `3494b467`; `kodex event await` also accepts legacy `terminal:<ref>:exited`, rejects passing both forms for the same run, and projects known exit payloads as `script_run_exited` with `run_id`/`script`);
and Ask receipts return `resolved_event_id`. Repeat `--event` to wait for any one
of several events. Outside an Agent invocation, omit `--timeout` to wait indefinitely.

To wait for a result, use the `completion_event_id` from the Agent receipt.
The address `agent:<id>:completed` stays the same across runs. If the Agent
already has a current result, the wait returns it. Otherwise it waits for the
next result. A turn can stop while waiting for an external
event, so a stop event alone does not mean that the work succeeded.

Inspect the JSON result even on exit code `0`: for external CLI waits, a
`timed_out` or `retired` event is not a successful occurrence (`retired` applies
only to external CLI waits; managed waits bound liveness via the required
timeout). Reconnecting does not reset the deadline. Managed ACP always requires
`--timeout` and should pass `--event` for known targets (omitting `--event` only
for a pure timed delay/recheck or waiting for events without known IDs).
Built-in Agents should use the `await_event` model tool (where `message` and
`timeout` are always required) to release their running turn while waiting.

### Read-only SQL

```sh
kodex agent sql --schema
kodex agent sql --query 'SELECT root_agent_id, name, cwd_environment, cwd_path FROM session_catalog_view LIMIT 20'
kodex agent sql --file 'workstation:~/query.sql'
kodex agent sql --stdin < query.sql
```

SQL uses the selected backend and does not take an Agent ID. `--schema`
lists the public relations, indexes, and example queries. Pass one read-only
statement via `--query`, `--file [<env>:]<path>` (regular file only), or `--stdin`
(each up to 64 KiB UTF-8, mutually exclusive with each other and with `--schema`),
with a one-second execution budget and bounded output.
Check `truncated` before treating a successful result as complete. Browser
frontend credentials do not grant SQL access.

## Execution state and history

PostgreSQL stores Agent identity and Session type in `agents`. Each Agent's
`agent_commits` records its own history. [AgentState](agent-core/state/src/specMain/kotlin/io/github/stream29/kodex/agentstate/contract/AgentState.kt)
reconstructs a position from the latest state change and pending snapshot at or
before the requested index. A rewind invalidates reads using the old `revertClock`.
Only a live query can wrap the position in `Running(position)`. Looking at an
earlier position while a turn runs still shows the state and pending work then.

- `ToolPending` includes at least one ordinary tool. Once only external waits
  remain, `AwaitPending` lets the runtime release the turn. When all tools settle,
  `ToolCompleted` allows inference to continue.
- A final reply yields `Completed.Success`. A terminal error, `agent throw`, or cancellation yields
  `Completed.Failure` with the reason and a cancellation flag. Once a turn commits a valid success
  (final reply, explicit or compaction `Completed.Success`) past its bound work boundary, a late
  active Stop or `agent throw` only ends execution without writing an opposite `Completed.Failure`.
  Continue existing work with `agent resume`, or give new input with `agent submit`.
  Continuing execution preserves prior results.
- A subagent's direct parent receives one notification per new result commit.
  Two successive successes have different commit IDs. Redelivery of the same
  commit, replaying history, restoring success after compaction, or a late active Stop after an
  already committed success produces no extra or opposite notification. A root Agent delivers its
  result to the user.
