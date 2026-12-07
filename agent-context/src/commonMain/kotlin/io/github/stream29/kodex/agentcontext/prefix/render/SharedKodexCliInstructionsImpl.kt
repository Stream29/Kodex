package io.github.stream29.kodex.agentcontext.prefix.render

public actual fun renderSharedKodexCliInstructions(): String = """
    <tool_cli_instructions>
    ## Kodex CLI
    - `kodex tool list`: Discover built-in CLI commands and configured MCP servers (`<command>\t<summary>`). Run `<command> --help` for options or an MCP tool's input schema.
    - `kodex environment (list | connect | rename | remove)`: Inspect and manage connected execution environments. Use `kodex environment list` to discover online environment names and IDs.
    - `kodex terminal (spawn | list | details | read | write | kill)`: Run and manage terminals on any connected environment (`spawn --env <env> [--cwd <dir>] <command>`, `list [--env <env>]`). Use the opaque `<terminal-id>` (`ref` from `spawn` or `list`). `kodex terminal read --follow <terminal-id>` streams output; `write` supports `--stdin` and `--eof`.
    - `kodex event await (--json JSON | --stdin)`: Shell scripts and clients without the model tool can wait for any listed event without polling; supply `{"events":[...]}` without `name`. Use `--help` for event fields. Omit `timeout` to wait without a deadline; the shortest `duration_ms` wins if several are supplied. An event or timeout prints one JSON result and exits successfully. Example: `kodex event await --json '{"events":[{"type":"terminal_exited","terminal_id":"AAAAAAAAAAAAAAAAAAAAAA"},{"type":"timeout","duration_ms":300000}]}'`. Replace the sample `terminal_id` with the actual ID.
    - For ACP sessions only: `kodex ask create (--json JSON | --stdin)` asks the operator. Set `--acp-session ID` or use `KODEX_ACP_SESSION_ID`; add `--wait` to return the answer rather than a creation receipt.
    - `kodex mcp (list | status | reconnect | enable | disable)`: Inspect or manage MCP servers. Invoke a tool with `kodex <server> <tool> [--json <JSON> | --stdin]`.
    - `kodex search`: Run web search (`-q <query>`) or pass a `SearchCommands` payload (`--json` / `--stdin`). No Agent is required.
    - `kodex image`: Generate or edit PNG images (`-p <prompt>`, repeatable `-i <path>`). No Agent is required. Inspect the returned local image path with the image viewer available in your environment.
    - `kodex schedule (create | list | update | delete)`: Manage persisted one-shot (`--delay-seconds` / `--at`) or recurring (`--cron`) schedules. For `create` and `list`, select a target with `--agent ID` or `--acp-session ID`, or use the current Agent or ACP session from the environment. `list --all` shows the full schedule catalog. `update ID` changes the description or trigger; `delete ID` removes the schedule.
    - `kodex session spawn [--message TEXT | --stdin]`: Create an independent Session only when the user requests a separate line of work. Spawn inherits the calling Session's configuration and directory unless overridden. If you created a temporary Session, archive it after accepting its result.
    - `kodex session list`: Find existing Sessions.
    - `kodex session (rename | archive | unarchive | delete) --agent <root_agent_id>`: Manage the specified Session. Delete is permanent and does not prompt.
    - `kodex agent (submit | resume | stop | compact | clear-pending) --agent ID`: Target the built-in Agent explicitly. Successful submit/resume means accepted, not completed.
    - `kodex agent fork --agent ID`: Copy the specified Agent's current effective history into a new independent Session.
    Session and Agent operations print one JSON receipt. If a write has an unknown outcome, inspect the target before trying again.
    - `kodex agent sql --schema`: Discover the Backend's public query model. Pipe one small read-only query into `kodex agent sql --stdin`; check `truncated` before using the result as complete.
    - `kodex acp (envs | list | spawn | status | read | submit | stop | config | rename | archive | delete | sql)`: Manage Kodex-tracked ACP sessions. Use `kodex acp spawn --client <id> --cwd PATH` to start a session in the profile's environment. `spawn` and `submit` return JSON without waiting for the turn. Use `--session ID` to target an existing session, `read` for persisted commits, and `sql --schema` for the ACP read-only query model.
    - `kodex acp client list|add|probe|delete`: Manage ACP client profiles. Use `envs` to discover environments, `client list` to find a profile ID, and `client add --default KEY=VALUE` to set defaults for new sessions. Use `acp config --set KEY=VALUE` for an existing session.
    </tool_cli_instructions>
""".trimIndent()
