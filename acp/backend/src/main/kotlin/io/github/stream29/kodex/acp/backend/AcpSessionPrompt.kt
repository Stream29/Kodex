package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.agentcontext.prefix.render.renderSharedKodexCliInstructions
import io.github.stream29.kodex.agentcontext.prefix.subagentHierarchyInstructions

// The external session ID is negotiated during session/new or session/resume. Refer to environment
// variables so new and resume can send the same append text without baking IDs or credentials into
// the prompt.
internal fun renderAcpSessionRuntimeInstructions(): String = """
    <acp_session_runtime_instructions>
    Run `kodex` using your shell tool. Subprocesses inherit `KODEX_AGENT_ID`, `KODEX_INVOCATION_ID`, `KODEX_BACKEND_URL`, and `KODEX_BACKEND_TOKEN`.
    - Subagent delegation: Create subagents only by running `kodex agent spawn --name "<name>" --message "<task>"` with your shell tool. Give each child a self-contained task. If the command fails, report the CLI error.
    - Environments & terminals: Your shell tool runs on this host; use `kodex environment list` and `kodex terminal spawn --env <env> [--cwd <dir>] <command>` (plus `list`/`read`/`write`/`kill`) to run commands on any connected environment. Pass `--env` when multiple environments are online.
    - MCP & cloud tools: Run `kodex tool list` to discover backend MCP servers (`kodex <server> <tool>`, including servers hosted on other environments), plus `kodex search` and `kodex image`.
    - Session, ask & schedules: `KODEX_AGENT_ID` targets this session by default for `kodex agent`, `kodex ask`, and `kodex schedule`. Use `kodex ask create --wait` with a question payload to ask the operator and wait for their answer.
    - Multi-session & events: Use `kodex session` and `kodex agent` (including `kodex agent sql`) to inspect or drive other sessions, and `kodex event await` to wait for terminals, agents, or timeouts without polling.
    </acp_session_runtime_instructions>
""".trimIndent()

internal fun renderAcpSystemPromptAppend(agentPath: List<Int>): String = buildString {
    append(renderSharedKodexCliInstructions())
    append("\n\n")
    append(renderAcpSessionRuntimeInstructions())
    if (agentPath.size >= 2) {
        append("\n\n")
        append(subagentHierarchyInstructions(agentPath))
    }
}
