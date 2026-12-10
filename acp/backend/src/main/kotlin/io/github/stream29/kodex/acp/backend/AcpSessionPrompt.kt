package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.agentcontext.prefix.render.renderSharedKodexCliInstructions
import io.github.stream29.kodex.agentcontext.prefix.subagentHierarchyInstructions
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId

internal fun renderAcpHistoryReadInstruction(agentId: AgentId): String =
    "This is a new ACP session for an existing Kodex agent. Before continuing, use " +
        "`kodex agent history --agent ${agentId.value}` to review its persisted timeline, including prior decisions and results. " +
        "Continue from that state without rerunning completed work."

// The external session ID is negotiated during session/new or session/resume. Refer to environment
// variables so new and resume can send the same append text without baking IDs or credentials into
// the prompt.
internal fun renderAcpSessionRuntimeInstructions(): String = """
    <acp_session_runtime_instructions>
    Run `kodex` using your shell tool. Subprocesses inherit `KODEX_AGENT_ID`, `KODEX_INVOCATION_ID`, `KODEX_BACKEND_URL`, and `KODEX_BACKEND_TOKEN`.
    - Do not use the ACP host's native subagent tools to delegate work; they do not create Kodex children.
    - Your shell tool runs on this host. For another environment, use `kodex terminal spawn --env <env> [--cwd <dir>] <command>`. Backend MCP servers can also be hosted on other environments.
    - `kodex ask` and `kodex schedule create`/`list` use `KODEX_AGENT_ID` when no `--agent` is given. To ask the operator and wait for their answer, use `kodex ask create --wait` with `--json JSON` or `--stdin`.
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
