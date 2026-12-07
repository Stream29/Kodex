package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.agentcontext.prefix.render.renderSharedKodexCliInstructions

// The local ID is registered after session/new. Refer to the environment variable so new and
// resume can send the same append text without baking IDs or credentials into the prompt.
internal fun renderAcpSessionRuntimeInstructions(): String = """
    <acp_session_runtime_instructions>
    Run `kodex` using your shell tool; it uses the local CLI login, and subprocesses inherit `KODEX_ACP_SESSION_ID` and `KODEX_BACKEND_URL`.
    - Environments & terminals: Your shell tool runs on this host; use `kodex environment list` and `kodex terminal spawn --env <env> [--cwd <dir>] <command>` (plus `list`/`read`/`write`/`kill`) to run commands on any connected environment. Pass `--env` when multiple environments are online.
    - MCP & cloud tools: Run `kodex tool list` to discover backend MCP servers (`kodex <server> <tool>`, including servers hosted on other environments), plus `kodex search` and `kodex image`.
    - Session, ask & schedules: `KODEX_ACP_SESSION_ID` targets this session by default for `kodex acp`, `kodex ask`, and `kodex schedule`. Use `kodex ask create --wait` with a question payload to ask the operator and wait for their answer.
    - Multi-session & events: Use `kodex acp`, `kodex session`, and `kodex agent` (including `sql`) to inspect or drive other sessions, and `kodex event await` to wait for terminals, sessions, or timeouts without polling.
    </acp_session_runtime_instructions>
""".trimIndent()

internal fun renderAcpSystemPromptAppend(): String =
    renderSharedKodexCliInstructions() + "\n\n" + renderAcpSessionRuntimeInstructions()
