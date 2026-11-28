@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.env.protocol.ChunkStream
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult
import io.github.stream29.kodex.env.protocol.ExecutionCallId
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.mcp.contract.McpServerConfiguration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.io.files.Path

/**
 * Device-side execution engine backing a [ClientAgentDaemon].
 *
 * Implementations execute environment-scoped operations locally on the target host,
 * handle cooperative cancellation and disconnect cleanup, and emit asynchronous
 * background terminal exit notifications.
 */
public interface ClientAgentExecutor : AutoCloseable {
    /**
     * Executes [operation] for [callId] with optional [agentId] attribution and per-call
     * [injectedEnv] overrides (such as short-lived `AgentCliToken` environment variables).
     */
    public suspend fun execute(
        callId: ExecutionCallId,
        agentId: AgentId?,
        operation: EnvironmentOperation,
        injectedEnv: Map<String, String>,
        onChunk: suspend (ChunkStream, ByteArray) -> Unit,
    ): EnvironmentOperationResult

    /**
     * Requests immediate termination and handle cleanup for the in-flight call [callId].
     */
    public suspend fun cancelCall(callId: ExecutionCallId)

    /**
     * Terminates non-persistent child processes and releases transient handles when the
     * outbound WSS control connection drops or shuts down.
     */
    public suspend fun cleanupDisconnected()

    /**
     * Stream of watched background PTY exit notifications to forward to the Cloud Backend.
     */
    public val terminalExitPushes: Flow<EnvironmentControlFrame.TerminalExitedPush>

    /**
     * Permanently releases all owned shells, local MCP servers, and background scopes.
     */
    public override fun close()
}

/**
 * Default device-side [ClientAgentExecutor] hosting PTY/Shell, `apply_patch`, `read_media`,
 * OS-accurate directory browsing, host/project `AGENTS.md`/`skills/` context scanning,
 * local MCP servers, and environment business hooks.
 */
public expect class DefaultClientAgentExecutor : ClientAgentExecutor {
    public override suspend fun execute(
        callId: ExecutionCallId,
        agentId: AgentId?,
        operation: EnvironmentOperation,
        injectedEnv: Map<String, String>,
        onChunk: suspend (ChunkStream, ByteArray) -> Unit,
    ): EnvironmentOperationResult

    public override suspend fun cancelCall(callId: ExecutionCallId)

    public override suspend fun cleanupDisconnected()

    public override val terminalExitPushes: Flow<EnvironmentControlFrame.TerminalExitedPush>

    public override fun close()
}

/**
 * Creates a [DefaultClientAgentExecutor] owned by this [CoroutineScope].
 *
 * @param osPlatform OS platform whose lexical path rules govern directory and context operations.
 * @param localMcpServers Device-local MCP server definitions hosted on this node.
 * @param userContextRoots Optional explicit user-level context directories (defaults to `~/.kodex`,
 * `~/.agents`, `~/.codex` under [userHomeOverride] or the detected OS home directory).
 * @param userHomeOverride Optional override for the user home directory (used for `~` expansion and
 * isolated multi-environment tests).
 * @param defaultWorkingDirectory Optional default directory for `listDirectories(path = null)`.
 * @param virtualRootDirectory Optional sandbox root directory mapping logical paths onto an isolated
 * host directory for multi-environment simulation tests (`null` uses the real host filesystem directly).
 */
public expect fun CoroutineScope.DefaultClientAgentExecutor(
    osPlatform: OsPlatform = currentOsPlatform(),
    localMcpServers: Map<String, McpServerConfiguration> = emptyMap(),
    userContextRoots: List<Path>? = null,
    userHomeOverride: Path? = null,
    defaultWorkingDirectory: Path? = null,
    virtualRootDirectory: Path? = null,
): DefaultClientAgentExecutor
