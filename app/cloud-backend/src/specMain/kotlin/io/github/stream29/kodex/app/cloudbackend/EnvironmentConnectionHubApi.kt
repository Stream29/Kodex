@file:OptIn(kotlin.time.ExperimentalTime::class)
@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.env.protocol.BackendInstanceId
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.DisconnectReason
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult
import io.github.stream29.kodex.env.protocol.ExecutionCallId
import io.github.stream29.kodex.env.protocol.RemoteCallState
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.time.Clock

/**
 * Push notification emitted when an Environment Agent reports that a background terminal session
 * exited, allowing Cloud Backend components to record `event_terminal_exited`.
 */
public data class EnvironmentTerminalExitedEvent(
    public val environmentId: EnvironmentId,
    public val generation: ConnectionGeneration,
    public val agentId: AgentId,
    public val sessionId: Int,
    public val commandName: String,
    public val tailOutput: String,
    public val exitCode: Int,
)

/**
 * Listener invoked in arrival order for validated [EnvironmentControlFrame.CallChunk] payloads.
 */
public fun interface RemoteCallChunkListener {
    public suspend fun onChunk(chunk: EnvironmentControlFrame.CallChunk)
}

/**
 * Central Cloud Backend hub managing outbound Environment Agent WebSocket connections
 * (`/agent/v1/connect`), connection generations, heartbeat liveness, environment inventory,
 * and remote execution dispatch.
 */
public expect class EnvironmentConnectionHub(
    tokenStore: PostgresDeviceTokenStore,
    config: EnvironmentHubConfig = EnvironmentHubConfig(),
    backendUrlProvider: () -> String = { "" },
    clock: Clock = Clock.System,
    onTerminalExited: (suspend (EnvironmentTerminalExitedEvent) -> Unit)? = null,
) {
    /** Stable identifier of this Cloud Backend database instance. */
    public val backendInstanceId: BackendInstanceId

    /** Reactive snapshot of all registered environments and their live status. */
    public val environments: StateFlow<List<EnvironmentDescriptor>>

    /** Broadcast stream of validated terminal exit push notifications from Environment Agents. */
    public val terminalExitedEvents: SharedFlow<EnvironmentTerminalExitedEvent>

    /** Returns the latest known snapshot of all registered environments. */
    public fun listEnvironments(): List<EnvironmentDescriptor>

    /** Refreshes the [environments] snapshot from PostgreSQL and live Agent connections. */
    public fun refreshEnvironments(): List<EnvironmentDescriptor>

    /** Returns the active [ConnectionGeneration] for [environmentId], or `null` when offline. */
    public fun activeGeneration(environmentId: EnvironmentId): ConnectionGeneration?

    /** Returns the tracked [RemoteCallState] for [callId], or `null` if unknown. */
    public fun callState(callId: ExecutionCallId): RemoteCallState?

    /**
     * Dispatches [operation] to the currently connected Environment Agent for [environmentId].
     *
     * Never queues calls for offline environments, never fails over to another environment,
     * and never replays calls after disconnect.
     */
    public suspend fun dispatchCall(
        environmentId: EnvironmentId,
        operation: EnvironmentOperation,
        agentId: AgentId? = null,
        callId: ExecutionCallId? = null,
        onChunk: RemoteCallChunkListener? = null,
        invocationId: String? = null,
    ): RemoteCallState

    /**
     * Revokes [environmentId] in PostgreSQL, revokes all bound tokens, immediately disconnects
     * any active Agent socket, and fails in-flight calls with [DisconnectReason.EnvironmentRevoked].
     */
    public suspend fun revokeEnvironment(environmentId: EnvironmentId): Boolean

    /**
     * Closes all active Environment Agent connections and fails any remaining in-flight calls.
     */
    public suspend fun closeAll(): Unit
}

/**
 * Typed outcome returned by [RemoteEnvironmentExecutionGateway].
 */
public sealed interface RemoteExecutionResult<out T : EnvironmentOperationResult> {
    public data class Success<out T : EnvironmentOperationResult>(
        public val value: T,
    ) : RemoteExecutionResult<T>

    public data class Failure(
        public val state: RemoteCallState,
        public val environmentId: EnvironmentId,
        public val agentFacingMessage: String,
    ) : RemoteExecutionResult<Nothing> {
        public val sideEffectsPossible: Boolean
            get() = state.sideEffectsPossible
    }
}

/**
 * Formats an explicit Agent-facing error message for a non-succeeded [RemoteCallState], clearly
 * distinguishing [RemoteCallState.FailedNotDispatched] (no side effects occurred) from
 * [RemoteCallState.FailedDisconnectedUnknownOutcome] (side effects may have occurred).
 */
public expect fun formatRemoteCallFailureForAgent(
    environmentId: EnvironmentId,
    state: RemoteCallState,
): String

/**
 * Session-scoped remote execution gateway strictly bound to one [environmentId].
 *
 * Routes all side-effecting tool, filesystem, directory, context-discovery, local MCP, and
 * environment hook operations exclusively through [EnvironmentConnectionHub] to the bound
 * Environment Agent. Explicitly refuses to fall back to the Cloud host's local filesystem or shell.
 */
public expect class RemoteEnvironmentExecutionGateway(
    hub: EnvironmentConnectionHub,
    environmentId: EnvironmentId,
    agentId: AgentId? = null,
    invocationId: String? = null,
) {
    public val environmentId: EnvironmentId
    public val agentId: AgentId?
    public val invocationId: String?

    public suspend fun execCommand(
        operation: EnvironmentOperation.ExecCommand,
        onChunk: RemoteCallChunkListener? = null,
    ): RemoteExecutionResult<EnvironmentOperationResult.ShellOutput>

    public suspend fun writeStdin(
        operation: EnvironmentOperation.WriteStdin,
        onChunk: RemoteCallChunkListener? = null,
    ): RemoteExecutionResult<EnvironmentOperationResult.ShellOutput>

    public suspend fun readShellOutput(
        operation: EnvironmentOperation.ReadShellOutput,
    ): RemoteExecutionResult<EnvironmentOperationResult.ShellOutput>

    public suspend fun closeShellSession(
        operation: EnvironmentOperation.CloseShellSession,
    ): RemoteExecutionResult<EnvironmentOperationResult.ShellOutput>

    public suspend fun applyPatch(
        operation: EnvironmentOperation.ApplyPatch,
    ): RemoteExecutionResult<EnvironmentOperationResult.PatchApplied>

    public suspend fun readMedia(
        operation: EnvironmentOperation.ReadMedia,
        onChunk: RemoteCallChunkListener? = null,
    ): RemoteExecutionResult<EnvironmentOperationResult.MediaRead>

    public suspend fun validateDirectory(
        operation: EnvironmentOperation.ValidateDirectory,
    ): RemoteExecutionResult<EnvironmentOperationResult.DirectoryValidation>

    public suspend fun listDirectories(
        operation: EnvironmentOperation.ListDirectories,
    ): RemoteExecutionResult<EnvironmentOperationResult.DirectoryListing>

    public suspend fun evaluateContextPaths(
        operation: EnvironmentOperation.EvaluateContextPaths,
    ): RemoteExecutionResult<EnvironmentOperationResult.ContextPathsEvaluated>

    public suspend fun scanEnvironmentContext(
        operation: EnvironmentOperation.ScanEnvironmentContext,
    ): RemoteExecutionResult<EnvironmentOperationResult.EnvironmentContextScanned>

    public suspend fun listLocalMcpServers(): RemoteExecutionResult<EnvironmentOperationResult.LocalMcpServers>

    public suspend fun listLocalMcpTools(
        serverName: String,
    ): RemoteExecutionResult<EnvironmentOperationResult.LocalMcpTools>

    public suspend fun callLocalMcpTool(
        serverName: String,
        toolName: String,
        argumentsJson: String,
    ): RemoteExecutionResult<EnvironmentOperationResult.LocalMcpToolResult>

    public suspend fun reconnectLocalMcpServer(
        serverName: String,
    ): RemoteExecutionResult<EnvironmentOperationResult.LocalMcpServers>

    public suspend fun invokeEnvironmentHook(
        operation: EnvironmentOperation.InvokeEnvironmentHook,
    ): RemoteExecutionResult<EnvironmentOperationResult.HookInvoked>
}
