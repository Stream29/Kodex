# Kodex

Kotlin Multiplatform implementation for Codex.

[UI showcase](https://stream29.github.io/KodexDocs/)

## Try It

Give your coding agent this prompt:

> Install and configure Kodex from https://github.com/Stream29/Kodex for this machine: inspect the latest release, choose the matching native CLI.

## Command-line entry points

- `kodex tui` opens the terminal interface and offers sign-in if credentials are missing or rejected. For the graphical interface, open your `kodex-cloud-backend` URL directly in a browser.
- `kodex config login --backend-url <url>` uses browser approval, a hidden password prompt (`--password`), or a regular password file (`--file <path>` with `--username`) and saves the client token to unified `~/.kodex/auth.yml` (`0600`, shared across CLI and TUI). `--token` still accepts a preissued credential. `kodex config status` reports the effective configuration without printing tokens; `kodex config logout` clears the client token (deleting `auth.yml` when no daemon section is present).
- `kodex daemon register --backend-url <url> --env-id <id> --name <name>` (or `kodex daemon enroll` via `/connect.sh`) saves the `daemon` section (and for `enroll`, its paired 1:1 `client_token`) into `~/.kodex/auth.yml` (`0600`). `kodex daemon run` connects the outbound local execution daemon to `kodex-cloud-backend`.
- `kodex --help` shows the command tree.

The next release changes the terminal entry point: update scripts and aliases from
`kodex` to `kodex tui`, and replace `kodex help` with `kodex --help`. Running
`kodex` without arguments now displays help instead of opening the TUI.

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
(`--name` and `--message`/`--file` required), or an independent root Session when
`--root` is passed or outside an Agent invocation (`--name` and `--message`/`--file`
optional). `session spawn` remains the root-only compatibility entry point. Its receipt
includes `agent_id`, `root_agent_id`, `parent_agent_id`, and `session_type`. Use the
Agent ID with `--agent` to manage the Session or Agent.
Commands that accept `--file [<env>:]<path>` read a regular UTF-8 file from the Daemon
(inside an Agent invocation, relative paths resolve against the CLI working directory on
the calling Agent's environment; outside an Agent, pass an absolute path, `~/path`, or
`<env>:<path>`). Pipes, `/dev/fd`, and process substitution are unsupported.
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
order with optional `--types`, `[--from, --to]`, `--first`/`--last`, and `--expected-epoch`
(re-check `agent status` on `revert_clock_mismatch`). `agent rename --agent ID --name TEXT`
renames any root Agent or subagent immediately without affecting execution, while
`session rename --agent ROOT_ID --name TEXT` remains root-only.

`session list` returns root Session summaries in `result.sessions[]` (without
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

Successful calls print `{"ok":true,"result":...}`. Execution failures return a
nonzero exit code and one JSON error on stdout. If the result is `unknown`, check
what happened before retrying. `session delete --agent ID` is permanent and
does not ask for confirmation. Run `kodex session --help` and `kodex agent --help`
for the full argument lists.

### Structured questions

See `kodex ask create --help` and `kodex ask answer --help` for JSON fields
and matching examples. A root Agent asks the user; a subagent asks only
its direct parent. A parent can ask its own parent or the user in a
separate question. An answer is never forwarded automatically.

Users can fill in the Web or TUI form, or list pending root questions with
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

Instead of `--json`, users can pass `--file workstation:/tmp/answer.json`
on an online environment. Without an environment name, users need exactly
one online environment and an absolute or `~/` path. A parent Agent can
use `--file answer.json` relative to the calling process's working directory
on its host. The Daemon reads a regular UTF-8 file; the CLI does not upload it.

#### Which version receives the answer?

The standalone command accepts the first valid answer while the question
is pending under the write lock. It does not remember an earlier `get` or
pre-read a clock. A revert before submission or during file reading can
leave the same question pending, so the answer can apply after that revert.

Web and TUI bind the draft to the displayed form automatically. Their A58
request still requires `expectedEpoch`. A mismatch (`REVERT_CLOCK_MISMATCH`,
409) writes nothing. Review the current form; never transfer an old draft
automatically.

Programs that require the version they read must verify the same backend,
asking Agent, full ID, pending entry and draft. Automatically pass that
entry's original `revert_clock` from asynchronous `create`, `list` or `get`
as `--expected-revert-clock` (a nonnegative signed 64-bit integer, including
zero; avoid floating point). Never put clocks in the form. Freeze the JSON
or keep the checked file unchanged through the read. Stop on missing or
mixed data, changed binding or `revert_clock_mismatch` (exit 1, no write).
Never substitute a notification, settlement or freshly queried clock, or
retry without the condition.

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

The backend parses remote commands. Updating the local CLI alone does not
switch formats. Only the following structural fields change, never user keys:

| Location | Previous | Current |
| --- | --- | --- |
| `ask answer` condition | required `--expected-epoch` | optional `--expected-revert-clock` |
| Async `create`, `get`, each `list` entry, `answer` result's `entry` | `expected_epoch` | `revert_clock` |
| Entry's `answer` object | `resolved_epoch` | `resolved_revert_clock` |
| Successful `answer` result, outside `entry` | `expected_epoch` | `resolved_revert_clock` |
| `event await` (external or managed ACP) and `await_event`, only `ask_answered` payloads | `epoch` | `resolved_revert_clock` |

The receipt reports the actual write clock. Later reads can show a newer
`revert_clock` while the answer and event retain their settlement clock.
`resolved_event_id` targets the current generation while pending. For an
answered legacy or forked entry without a settlement clock, the clock is
omitted and the event ID is null. Wait payloads retain the local question ID.

Raw snapshots, child notices and observed events retain `resolved_epoch`,
`expected_epoch` and `epoch` respectively, including in `agent read` and SQL.
`agent read` and `agent revert` keep `--expected-epoch`. Newly completed
built-in waits save the new output even for old events. Replay preserves
saved results. History readers must support both formats per record, even
after fork or rollback. Never decode wait output as a raw event.

1. Inventory scripts, strict readers, saved prompts and long waits. Prepare
   readers for either shape at each location, rejecting mixed keys within
   one payload. Stop incompatible consumers and drain or isolate in-flight
   calls. Recompile Kotlin consumers against the renamed APIs.
2. Switch backend, runtime, help and instructions together. Verify every
   instance before enabling new calls. Previously delivered text stays stale.
   Old, repeated or mixed answer options fail before writing (exit 2).
   Check the question first; for a guarded call change only the option name,
   keeping the original verified value.
3. To roll back, stop new calls and restore consumers and services together.
   Old servers require the old option for both roles; do not fetch a clock
   to replay an unguarded call. Retire dual reading only for live responses
   after old servers and the rollback window are gone.

### Switching ACP clients and Responses providers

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

For Responses, use `kodex provider list` and `kodex agent config set --help`
to choose a provider and model. A configuration receipt confirms acceptance;
check the effective configuration before resuming. Both runners use
`kodex agent submit`, `kodex agent status` and `kodex agent stop`.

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
`create` requires `--description`, `--message` (or `--file`), and one trigger.
An Operator may edit or delete any schedule; a scoped CLI credential may only
edit or delete schedules for its bound Agent. `schedule update`
needs at least one field (`--description`, `--message`/`--file`, `--enabled true|false`,
or a trigger) and leaves omitted fields unchanged. Use exactly one of `--at`
(an ISO-8601 instant), `--delay-seconds` (a positive number of seconds), and
`--cron` to replace the trigger. Cron triggers require an explicit timezone prefix
(`CRON_TZ=<IANA_ZONE> <5-field>`, such as `'CRON_TZ=Asia/Shanghai 0 9 * * 1-5'` or
`'CRON_TZ=UTC 0 1 * * 1-5'`); bare 5-field expressions without `CRON_TZ=` are rejected.
Schedules are statically delivered to the target root Session and cannot be manually
awaited via `kodex event await`. Use schedules only for user-requested scheduled tasks
or reminders, not for waiting or delayed checks during active work.

The **Schedules** tool window on the left in Web and TUI shows enabled and paused
schedules grouped by session, with a current-session filter. Open an entry to
jump to its target, or use its menu to pause/resume, edit the trigger, description,
or message, or delete with confirmation. Displayed trigger times use the viewer's
local time zone alongside cron timezone tags. Create new schedules from the CLI.

### Wait for an event

```sh
kodex event await --event agent:12:stopped:7 --timeout 300
```

Replace the example ID with an event ID from command output. Agent status returns
stop event IDs for individual turns; terminal commands return `exited_event_id`;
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
```

SQL uses the selected backend and does not take an Agent ID. `--schema`
lists the public relations, indexes, and example queries. Pass one read-only
statement via `--query` or `--file [<env>:]<path>` (up to 64 KiB, regular file only),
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
