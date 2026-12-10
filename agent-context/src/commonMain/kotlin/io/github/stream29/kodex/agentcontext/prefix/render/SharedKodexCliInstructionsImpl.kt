package io.github.stream29.kodex.agentcontext.prefix.render

public actual fun renderSharedKodexCliInstructions(): String = """
    <tool_cli_instructions>
    ## Kodex CLI
    - `kodex tool list`: Discover built-in CLI commands and configured MCP servers (`<command>\t<summary>`). Run `<command> --help` for options or an MCP tool's input schema.
    - `kodex environment (list | connect | rename | remove)`: Inspect and manage connected execution environments. Use `kodex environment list` to discover online environment names and IDs.
    - `kodex terminal (spawn | list | details | read | write | kill)`: Run and manage terminals on any connected environment (`spawn --env <env> [--cwd <dir>] <command>`, `list [--env <env>]`). Use the opaque `<terminal-id>` (`ref` from `spawn` or `list`). `kodex terminal read --follow <terminal-id>` streams output; `write` supports `--stdin` and `--eof`.
    - `kodex event await (--json JSON | --stdin)`: Shell scripts and clients without the model tool can wait for any listed event without polling; supply `{"events":[...]}` without `name`. Use `--help` for event fields. Omit `timeout` to wait without a deadline; the shortest `duration_ms` wins if several are supplied. An event or timeout prints one JSON result and exits successfully. Example: `kodex event await --json '{"events":[{"type":"terminal_exited","terminal_id":"AAAAAAAAAAAAAAAAAAAAAA"},{"type":"timeout","duration_ms":300000}]}'`. Replace the sample `terminal_id` with the actual ID.
    - `kodex mcp (list | status | reconnect | enable | disable)`: Inspect or manage MCP servers. Invoke a tool with `kodex <server> <tool> [--json <JSON> | --stdin]`.
    - `kodex search`: Run web search (`-q <query>`) or pass a `SearchCommands` payload (`--json` / `--stdin`). No Agent is required.
    - `kodex image`: Generate or edit PNG images (`-p <prompt>`, repeatable `-i <path>`). No Agent is required. Inspect the returned local image path with the image viewer available in your environment.
    - `kodex schedule (create | list | update | delete)`: Manage persisted one-shot (`--delay-seconds` / `--at`) or recurring (`--cron`) schedules. For `create` and `list`, use `--agent ID` or the current Agent from the environment. `list --all` shows the full schedule catalog. `update ID` changes the description or trigger; `delete ID` removes the schedule.
    - `kodex agent spawn --name NAME (--message TEXT | --stdin)`: The only way to delegate a task to a direct child of the calling Agent in the current Session. Supply a self-contained task. To run the child in another online environment, use `--cwd <env_name>:<path>` with an absolute path or `~`. An ACP parent must explicitly select a runner for a cross-environment child (`--acp-client` for ACP or a Responses provider/model override). Omit `--request-user-input-mode` to inherit the parent's mode, or set it to `ask_user` or `no_question`.
      If `agent spawn` is unavailable or rejected, report the error or blocker directly. Never fall back to `kodex session spawn`. Never unset or strip `KODEX_AGENT_ID` or `KODEX_INVOCATION_ID` (for example, with `env -u`) to bypass invocation context.
    - `kodex agent complete [--agent ID]`: Explicitly complete the calling Agent or the specified Agent. For a child, this notifies its direct parent; for a root, it archives its Session.
    - `kodex session spawn [--message TEXT | --stdin]`: Create an independent Session only when the user explicitly requests a separate line of work or an independent Session. Never use this command to delegate a subtask. Spawn inherits the calling Agent's configuration and directory unless overridden. If the user requested a temporary independent Session, archive it after accepting its result.
    - `kodex session list`: Find existing Sessions.
    - `kodex session (rename | archive | unarchive | delete) --agent <root_agent_id>`: Manage the specified Session. Delete is permanent and does not prompt.
    - `kodex agent (submit | resume | stop | compact | clear-pending) --agent ID`: Target an Agent explicitly. Successful submit/resume means accepted, not completed.
    - `kodex agent fork --agent ID`: Copy the specified Agent's current effective history into a new independent Session.
    Session and Agent operations print one JSON receipt. If a write has an unknown outcome, inspect the target before trying again.
    - `kodex agent sql --schema`: Discover the Backend's public query model. Pipe one small read-only query into `kodex agent sql --stdin`; check `truncated` before using the result as complete.
    - `kodex acp (envs | client list|add|probe|delete)`: Discover ACP-capable environments and manage ACP client profiles. Use `kodex acp client list` to find a profile ID and `client add --default KEY=VALUE` to set profile defaults. Use `--acp-client ID` with the appropriate spawn command; manage ACP sessions and their Agents with `kodex session` and `kodex agent`.
    </tool_cli_instructions>
""".trimIndent()
