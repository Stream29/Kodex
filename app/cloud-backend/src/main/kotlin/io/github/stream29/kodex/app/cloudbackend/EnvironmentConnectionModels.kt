package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult
import io.github.stream29.kodex.env.protocol.RemoteCallState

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
