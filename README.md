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
kodex agent spawn --root --name 'Build review' --cwd 'workstation:~/project'
kodex session spawn --cwd 'workstation:~/project'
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
Outside an Agent shell, `spawn` automatically selects a sole online daemon, or
requires `--cwd <env_name>:<path>` (using a name from `kodex environment list`) when
more than one is online. Without `--cwd`, a new standalone session starts in the
selected daemon's home, not the CLI or backend directory.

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

By default, `ask create` returns a receipt and delivers the answer to the
asking Agent's mailbox. Use `ask create --wait` to receive the answer in
the same call; `ask wait` only observes an existing question.
`ask list` in an Agent invocation lists pending questions from direct
children. Users use `ask list --agent ROOT_ID` to see a root Agent's
pending questions. Users can inspect child history but cannot answer
child questions.

For `ask get`, `ask answer`, and `ask wait`, pass the full `ask_id`
(`AGENT:LOCAL`) without `--agent`. For `ask answer`, also pass
`--expected-epoch` from the `expected_epoch` in the same receipt or query
result. If creation's outcome is unknown, inspect `ask list --agent
YOUR_AGENT_ID` or `ask get` before creating another question.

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
for a pure timed delay/recheck or waiting for unknown mailbox notifications).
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
  `Completed.Failure` with the reason and a cancellation flag. Continue existing work with `agent resume`, or give new input with `agent submit`.
  Continuing execution preserves prior results.
- A subagent's direct parent receives one notification per new result commit.
  Two successive successes have different commit IDs. Redelivery of the same
  commit, replaying history, or restoring success after compaction produces no
  extra notification. A root Agent delivers its result to the user.
