@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult
import io.github.stream29.kodex.env.protocol.ExecutionCallId
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineFileSystem
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineScope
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
    ): EnvironmentOperationResult

    /**
     * Requests immediate termination and handle cleanup for the in-flight call [callId].
     */
    public suspend fun cancelCall(callId: ExecutionCallId)

    /**
     * Cancels transient in-flight call processes on WebSocket disconnect while allowing
     * long-lived host terminals to survive short reconnects when supported.
     */
    public suspend fun cancelInFlightCalls(): Unit = cleanupDisconnected()

    /**
     * Terminates child processes and releases active terminal handles when the daemon shuts down
     * permanently (or when a custom executor disconnects).
     */
    public suspend fun cleanupDisconnected()

    /**
     * Binds the daemon's authenticated HTTP transport to its configured environment. The daemon
     * verifies this identity against BackendWelcome before accepting any dispatch.
     * Executors that wrap another executor should forward this call to their delegate.
     */
    public fun attachTerminalReportHttpClient(
        environmentId: EnvironmentId,
        httpClient: HttpClient,
        backendHttpBaseUrl: String,
        token: String,
    ) {}

    /**
     * Whether this executor backs a host environment capable of hosting daemon-managed
     * stdio MCP servers and transparent ACP stdio bridges.
     */
    public val supportsHostBridges: Boolean get() = false

    /**
     * Effective user home directory used as default working directory for hosted stdio MCP servers.
     */
    public fun hostUserHomeDirectory(): Path? = null

    /**
     * Permanently releases all owned shells and background scopes.
     */
    public override fun close()
}

/**
 * Default device-side [ClientAgentExecutor] hosting multi-shell PTY terminals, one-shot probes,
 * `apply_patch`, `read_media`, OS-accurate directory browsing, host/project `AGENTS.md`/`skills/`
 * context scanning, and environment business hooks.
 */
public expect class DefaultClientAgentExecutor : ClientAgentExecutor {
    public override suspend fun execute(
        callId: ExecutionCallId,
        agentId: AgentId?,
        operation: EnvironmentOperation,
        injectedEnv: Map<String, String>,
    ): EnvironmentOperationResult

    public override suspend fun cancelCall(callId: ExecutionCallId)

    public override suspend fun cancelInFlightCalls()

    public override suspend fun cleanupDisconnected()

    public override fun attachTerminalReportHttpClient(
        environmentId: EnvironmentId,
        httpClient: HttpClient,
        backendHttpBaseUrl: String,
        token: String,
    )

    public override val supportsHostBridges: Boolean

    public override fun hostUserHomeDirectory(): Path?

    public override fun close()
}

/**
 * Creates a [DefaultClientAgentExecutor] owned by this [CoroutineScope].
 *
 * @param osPlatform OS platform whose lexical path rules govern directory and context operations.
 * @param userContextRoots Optional explicit user-level context directories (defaults to `~/.kodex`,
 * `~/.agents`, `~/.codex` under [userHomeOverride] or the detected OS home directory).
 * @param userHomeOverride Optional override for the user home directory (used for `~` expansion and
 * isolated multi-environment tests).
 * @param defaultWorkingDirectory Optional default directory for `listDirectories(path = null)`.
 * @param fileSystem Coroutine filesystem backing path resolution, scanning, and file operations.
 */
public expect fun CoroutineScope.DefaultClientAgentExecutor(
    osPlatform: OsPlatform = currentOsPlatform(),
    userContextRoots: List<Path>? = null,
    userHomeOverride: Path? = null,
    defaultWorkingDirectory: Path? = null,
    fileSystem: CoroutineFileSystem = SystemCoroutineFileSystem,
): DefaultClientAgentExecutor
