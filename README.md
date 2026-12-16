# Kodex

Kotlin Multiplatform implementation for Codex.

[UI showcase](https://stream29.github.io/KodexDocs/)

## Try It

Give your coding agent this prompt:

> Install and configure Kodex from https://github.com/Stream29/Kodex for this machine: inspect the latest release, choose the matching native CLI.

## Command-line entry points

- `kodex tui` opens the terminal interface and offers sign-in if credentials are missing or rejected. For the graphical interface, open your `kodex-cloud-backend` URL directly in a browser.
- `kodex config login --backend-url <url>` uses browser approval or a hidden password prompt (`--password`) and saves the client token to unified `~/.kodex/auth.yml` (`0600`, shared across CLI and TUI). `--token` still accepts a preissued credential. `kodex config status` reports the effective configuration without printing tokens; `kodex config logout` clears the client token (deleting `auth.yml` when no daemon section is present).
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
kodex session spawn --cwd 'workstation:~/project'
printf '%s\n' 'Run the test suite' | kodex agent submit --agent 12 --stdin
kodex agent status --agent 12
kodex agent fork --agent 12
```

`session spawn` optionally submits a first message. Its receipt includes the
`root_agent_id` for Agent commands and the `session_id` for Session management.
`submit` and `resume` return when the backend accepts the work, not when it
finishes. Inside an Agent shell, `spawn` inherits the calling Session's model
configuration and, if the execution environment is unchanged, its working directory.
Outside an Agent shell, `spawn` automatically selects a sole online daemon, or
requires `--cwd <env_name>:<path>` (using a name from `kodex environment list`) when
more than one is online. Without `--cwd`, a new standalone session starts in the
selected daemon's home, not the CLI or backend directory.

`agent fork` copies the explicitly selected root or child Agent's current effective
history into a new independent Session. The JSON result contains the new
`session_id` and `root_agent_id`. Forking does not start a turn. When replacing
`session fork` in a script, pass the source Agent ID to `--agent`, not the old
`--session` value. There is no `session fork` alias.

Successful calls print `{"ok":true,"result":...}`. Execution failures return a
nonzero exit code and one JSON error on stdout. If the result is `unknown`, check
what happened before retrying. `session delete --session ID` is permanent and
does not ask for confirmation. Run `kodex session --help` and `kodex agent --help`
for the full argument lists.

### Structured questions

See `kodex ask create --help` and `kodex ask answer --help` for JSON fields
and matching examples. Use `--json` or `--stdin`, not both. By default,
`ask create` returns a receipt and the answer is delivered to the Agent's
mailbox. Use `ask create --wait` to receive the answer in the same call;
`ask wait` only observes an existing question.

For `ask get`, `ask answer`, and `ask wait`, pass the full `ask_id`
(`AGENT:LOCAL`) without `--agent`. For `ask answer`, also pass
`--expected-epoch` from the `expected_epoch` in the same receipt or query
result. If creation's outcome is unknown, inspect `ask list` or `ask get`
before creating another question.

### ACP prompts

```sh
kodex acp submit --session 7 --command-id change-plan-1 --message 'Use the smaller test case.'
kodex acp status --session 7 --command-id change-plan-1
```

Submitting to an eligible running ACP session requests cancellation and starts
the new prompt only after the old turn finishes. The command returns a receipt,
not a guarantee that the new prompt has started. `waiting_old` means the
replacement was accepted; `queued` is the ordinary FIFO path (for example, when
the session is still attaching or waiting for an answer). Use `kodex ask answer`
for a structured answer and `kodex acp stop` to stop without sending a replacement.

For scripts that may lose the first reply, choose a unique `--command-id`
before submitting. Check its receipt with `status` before retrying. Reuse the
ID only for the same input within the 24-hour receipt window. If delivery is
unknown, check the session history rather than sending a new command.
The original HTTP prompt route preserves FIFO behavior for older clients.

### Schedules

```sh
kodex schedule create --agent 12 --delay-seconds 300 --description 'Check the build'
kodex schedule list --agent 12
kodex schedule list --acp-session 7
kodex schedule list --all
kodex schedule update 42 --cron '0 9 * * 1-5' --description 'Weekday reminder'
kodex schedule delete 42
```

`schedule list --all` requires Operator access and returns built-in and ACP
schedules with session metadata. It cannot be combined with `--agent` or
`--acp-session`. For `create` and `list`, choose a target with one of those flags
or use the current target from `KODEX_AGENT_ID` or `KODEX_ACP_SESSION_ID`.
An Operator may edit or delete any schedule; a scoped CLI credential may only
edit or delete schedules for its bound Agent or ACP session. `schedule update`
needs at least one field and leaves omitted fields unchanged. Use exactly one of `--at`
(an ISO-8601 instant), `--delay-seconds` (a positive number of seconds), and
`--cron` to replace the trigger. Five-field cron expressions are evaluated in
the **backend's system time zone**.

The **Schedules** tool window on the left in Web and TUI shows upcoming
schedules grouped by session, with a current-session filter. Open an entry to
jump to its target, or use its menu to edit the trigger or description or to
delete with confirmation. Displayed trigger times use the viewer's local time
zone. Create new schedules from the CLI.

### Wait for an event

```sh
kodex event await --event agent:12:stopped:7 --timeout 300
```

Replace the example ID with an event ID from command output. Agent status returns
stop event IDs for individual turns; terminal commands return `exited_event_id`;
and Ask receipts return `resolved_event_id`. Repeat `--event` to wait for any one
of several events. Outside an Agent invocation, omit `--timeout` to wait indefinitely.

Inspect the JSON result even on exit code `0`: a timeout or retired event is not
a successful occurrence. Reconnecting does not reset the deadline. Managed ACP
can wait for its own notifications with `--timeout` and no explicit target.
Built-in Agents should use the `await_event` model tool to release their running
turn while waiting.

### Read-only SQL

```sh
kodex agent sql --schema
printf '%s\n' 'SELECT root_agent_id, name, cwd_environment, cwd_path FROM session_catalog_view LIMIT 20' | kodex agent sql --stdin
```

SQL uses the selected local backend and does not take an Agent ID. `--schema`
lists the public relations, indexes, and example queries. Each call accepts one
read-only statement, with a one-second execution budget and bounded output.
Check `truncated` before treating a successful result as complete. Browser
frontend credentials do not grant SQL access.

## Reimplementation and Abstraction

### Storage

Six timelines are persisted in the file system in flat JSON:
- stable index events and compaction points;
- completed provider and tool work;
- request settings;
- timestamps;
- context-token counts;
- unfinished interactions.

All the timelines are simply indexed with integers.
For each timeline, there is a directory contains `1.json`, `3.json`, etc.
The index follows "happens-before" semantics.
As we get the `latestIndex()` and `floor()` the index to a specific point in time,
a snapshot is determined without blocking writing the storage.

For almost all the situations, only the latest parts of a timeline are parsed and loaded.
Parsing the whole timeline is avoided.

### Agent State Atomic Transition

`AgentState` provides a set of atomic transitions that can be applied to the state of an agent:
- `requestResponseApi(): RequestFinish`
- `compact(CompactionTrigger, CompactionReason, CompactionPhase)`
- `injectHistory(List<StableIndexEvent.Steerable>)`
- `appendUserMessage(List<ContentItem>)`
- `completeToolCall(StableEvent.CompletedTool)`
- `updateSettings(AgentSettings)`

And the union of `AgentStateValue` is exposed as `StateFlow`:

```kotlin
sealed interface AgentStateValue {
    data object Empty : AgentStateValue
    data object UserMessage : AgentStateValue
    data object AssistantMessage : AgentStateValue
    data class ToolPending(val events: List<PendingToolEvent>) : AgentStateValue
    data object ToolCompleted : AgentStateValue
    data object ExternalWrite : AgentStateValue
    sealed interface RequestResponse : AgentStateValue {
        data object Started : RequestResponse
        data class Message(val events: SharedFlow<ResponsesStreamEvent>) : RequestResponse
        data class AgentMessage(val events: SharedFlow<ResponsesStreamEvent>) : RequestResponse
        data class Reasoning(val events: SharedFlow<ResponsesStreamEvent>) : RequestResponse
        data class ToolCall(val events: SharedFlow<ResponsesStreamEvent>) : RequestResponse
        data class Unknown(val events: SharedFlow<ResponsesStreamEvent>) : RequestResponse
    }
    data object Compacting : AgentStateValue
}
```

### Handle Effects by Runtime Layers

`AgentRuntime.resume()` is the aspect of the runtime that handles effects.
It is implemented as a stack of layers:

```text
turn hooks
  -> tool dispatch
    -> steer delivery
      -> compaction and response continuation
        -> AgentState atomic operations
```

Each layer is a decorator of its inner layer and wraps `resume()` and owns one kind of effect.
For example, the Tool Dispatch layer handles tool calls:

```kotlin
override suspend fun resume() {
    innerLayer.resume()
    while (stateValue is ToolPending) {
        completePendingTools()
        innerLayer.resume()
    }
    // Let the outer layers handle the rest.
}
```
