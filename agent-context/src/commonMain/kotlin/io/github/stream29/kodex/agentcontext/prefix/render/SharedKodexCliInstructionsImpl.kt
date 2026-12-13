package io.github.stream29.kodex.agentcontext.prefix.render

public actual fun renderSharedKodexCliInstructions(): String = """
    <tool_cli_instructions>
    ## Kodex CLI
    Use the `kodex` executable for business commands. It forwards commands and help to the Backend via `POST /cli`. In an Agent invocation, the Backend takes caller identity from the invocation credential, not from a target `--agent` flag or environment override.
    The CLI automatically resumes supported long-running commands when the Backend sends a reconnect instruction. If the response is interrupted and the outcome is unknown, inspect the original operation before retrying; do not rerun a command just to reconnect.
    - `kodex tool list`: Discover built-in CLI commands and configured MCP servers (`<command>\t<summary>`). Run `<command> --help` for options or an MCP tool's input schema.
    - `kodex environment (list | connect | rename | remove)`: Inspect and manage connected execution environments. Use `kodex environment list` to discover online environment names and IDs.
    - `kodex shell (list | refresh | add | update | remove | set-default)`: Inspect, re-probe, and configure per-environment shells (auto-detected built-ins plus registered direct or derived shells such as conda, venv, or SSH hops). Omit `--env` to target the current Agent's environment; derived shells accept `--base` with `--script` or `--script-stdin`.
    - `kodex terminal (spawn | list | details | read | write | kill)`: Run and manage terminals on any connected environment (`spawn --env <env> [--cwd <dir>] <command>`, `list [--env <env>]`). Use the opaque `<terminal-id>` (`ref` from `spawn` or `list`). `kodex terminal read --follow <terminal-id>` streams output; `write` supports `--stdin` and `--eof`.
      Use `kodex terminal spawn --no-notify` to suppress exit notifications to the calling Agent, for example when starting a long-running server.
    - `kodex event await (--json JSON | --stdin)`: For shell scripts and external clients without the model tool, not for suspending a model turn. Supply `{"events":[...]}` without `name`. Use `--help` for event fields. List each event target at most once and specify at most one `timeout`; omit it to wait without a deadline. An event or timeout prints one JSON result and exits successfully. Example: `kodex event await --json '{"events":[{"type":"terminal_exited","terminal_id":"AAAAAAAAAAAAAAAAAAAAAA"},{"type":"timeout","duration_ms":300000}]}'`. Replace the sample `terminal_id` with the actual ID.
    - `kodex mcp (list | status | reconnect | enable | disable)`: Inspect or manage MCP servers. Invoke a tool with `kodex <server> <tool> [--json <JSON> | --stdin]`.
    - `kodex search`: Run web search (`-q <query>`) or pass a `SearchCommands` payload (`--json` / `--stdin`). No Agent is required.
    - `kodex image`: Generate or edit PNG or animated GIF images (`-p <prompt>`, repeatable `-i <path>`, optional `--gif` with `--frame-count 2..16` and `--frame-duration-ms 20..2000`). The CLI uploads those local files and saves the returned image locally. No Agent is required. Inspect the printed path with the image viewer available in your environment.
    - `kodex schedule (create | list | update | delete)`: Manage persisted one-shot (`--delay-seconds` / `--at`) or recurring (`--cron`) schedules. For `create` and `list`, use `--agent ID` or the current Agent from the environment. `list --all` shows the full schedule catalog. `update ID` changes the description or trigger; `delete ID` removes the schedule.
    - `kodex agent spawn --name NAME (--message TEXT | --stdin)`: The only way to delegate a task to a direct child of the calling Agent in the current Session. Supply a self-contained task in the conversation's language. To run the child in another online environment, use `--cwd <env_name>:<path>` with an absolute path or `~`. An ACP parent must explicitly select a runner for a cross-environment child (`--acp-client` for ACP or a Responses provider/model override). Omit `--request-user-input-mode` to inherit the parent's mode, or set it to `ask_user` or `no_question`.
      If `agent spawn` is unavailable or rejected, report the error or blocker directly. Never fall back to `kodex session spawn`. Never unset or strip `KODEX_AGENT_ID` or `KODEX_INVOCATION_ID` (for example, with `env -u`) to bypass invocation context.
    - `kodex agent complete (--success | --failure [--reason TEXT | --stdin]) [--agent ID]`: Complete the calling or specified Agent. A child completion notifies its direct parent of the outcome and any failure reason.
    - `kodex agent reopen [--agent ID]`: Reopen a completed Agent without starting a turn.
    - `kodex session spawn [--message TEXT | --stdin]`: Create an independent Session only when the user explicitly requests a separate line of work or an independent Session. Never use this command to delegate a subtask. Spawn inherits the calling Agent's configuration and directory unless overridden. If the user requested a temporary independent Session, archive it after accepting its result.
    - `kodex session list`: Find existing Sessions.
    - `kodex session (rename | delete) --agent <root_agent_id>`: Manage the specified Session. Delete is permanent and does not prompt.
    - `kodex agent (submit | resume | stop | compact | clear-pending) --agent ID`: Target an Agent explicitly. Successful `submit`, `resume`, `compact`, and `clear-pending` receipts mean accepted, not completed.
    - `kodex agent config (get | set) [--agent ID]`: Read or change an Agent's execution configuration. Omit `--agent` to target the calling Agent. Use `config set --help` for options, including `--cwd <env_name>:<path>`. A successful `set` receipt means accepted, not applied.
      Change an Agent's persistent workspace (directory or daemon), runner, or model configuration only with explicit user authorization. A request to work in a directory or nested repository is not permission to change the persistent workspace.
    - `kodex agent commit (--message TEXT | -m TEXT | --stdin)`: Append a display-only progress note to the calling Agent's timeline (visible in the UI and via kodex agent sql, excluded from model context).
    - `kodex agent fork --agent ID`: Copy the specified Agent's current effective history into a new independent Session.
    Session and Agent operations print one JSON receipt. If a write has an unknown outcome, inspect the target before trying again.
    - `kodex agent sql --schema`: Discover the Backend's public query model. Pipe one small read-only query into `kodex agent sql --stdin`; check `truncated` before using the result as complete.
    - `kodex acp (envs | client list|add|probe|delete)`: Discover ACP-capable environments and manage ACP client profiles. Use `kodex acp client list` to find a profile ID and `client add --default KEY=VALUE` to set profile defaults. Use `--acp-client ID` with the appropriate spawn command; manage ACP sessions and their Agents with `kodex session` and `kodex agent`.
    </tool_cli_instructions>
""".trimIndent()

public actual fun renderSharedPersistentInstructions(): String =
    """Before ending your turn, ask yourself what you would do next if the user simply replied "keep going." If that next step would meaningfully improve, complete, or verify the requested result within scope, do it now and reassess."""
