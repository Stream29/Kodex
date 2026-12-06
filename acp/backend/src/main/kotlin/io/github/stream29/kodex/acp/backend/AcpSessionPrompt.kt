package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.agentcontext.prefix.render.renderSharedKodexCliInstructions

// The local ID is registered after session/new. Refer to the environment variable so new and
// resume can send the same append text without baking IDs or credentials into the prompt.
internal fun renderAcpSessionRuntimeInstructions(): String = """
    <acp_session_runtime_instructions>
    This ACP session runs in a Kodex-managed environment. Run `kodex` using your shell tool.
    When session-scoped credentials are configured, subprocesses inherit `KODEX_ACP_SESSION_ID`, `KODEX_BACKEND_URL`, and `KODEX_BACKEND_TOKEN`. With `KODEX_ACP_SESSION_ID` set, omit the explicit ID when targeting this session with `kodex acp` or `kodex schedule`.
    Use `kodex ask create --wait` with a question payload to ask the operator and wait for their answer. Omit `--acp-session` when `KODEX_ACP_SESSION_ID` already targets this session.
    Use `kodex event await` to wait for long-running Kodex terminals, sessions, or events instead of polling.
    </acp_session_runtime_instructions>
""".trimIndent()

internal fun renderAcpSystemPromptAppend(): String =
    renderSharedKodexCliInstructions() + "\n\n" + renderAcpSessionRuntimeInstructions()
