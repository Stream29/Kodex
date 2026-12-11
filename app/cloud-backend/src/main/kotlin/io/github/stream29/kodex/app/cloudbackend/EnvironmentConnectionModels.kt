package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.DisconnectReason
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult
import io.github.stream29.kodex.env.protocol.RemoteCallState

private val EnvironmentCredential = Regex("""(?<![A-Za-z0-9_])(?:kdx_(?:cli_)?[A-Za-z0-9_-]{43}|kdex_enr_[A-Za-z0-9_-]{32})(?![A-Za-z0-9_-])""")

internal fun String.protectEnvironmentDiagnostic(): String =
    EnvironmentCredential.replace(protectDiagnosticCredentials(), "[redacted]")

/**
 * Push notification emitted when an Environment Agent reports that a background terminal session
 * exited, allowing Cloud Backend components to observe `event_terminal_exited`.
 */
public data class EnvironmentTerminalExitedEvent(
    public val environmentId: EnvironmentId,
    public val generation: ConnectionGeneration,
    public val agentId: AgentId?,
    public val sessionId: Int,
    public val registrationNonce: String,
    public val commandName: String,
    public val tailOutput: String,
    public val exitCode: Int,
)

/**
 * Connection-bound terminal handle registered directly on a [LiveAgentSession].
 *
 * State transitions are applied synchronously on frame receipt (before completing caller
 * `Deferred`s) and on socket detach, eliminating reliance on lossy broadcast channels.
 */
internal interface RemoteTerminalHandle {
    val sessionId: Int
    val registrationNonce: String
    fun onRemoteExited(exitCode: Int)
    fun onConnectionLost(disconnect: EnvironmentDisconnect)
}

/** Safe diagnostic context for one connection generation; not a new wire state. */
internal data class EnvironmentDisconnect(
    val reason: DisconnectReason,
    val details: String? = null,
) {
    fun describe(environmentId: EnvironmentId, generation: ConnectionGeneration): String =
        "Remote environment '${environmentId.value}' disconnected (generation ${generation.value}, reason=$reason)." +
            details?.let { " ${it.protectEnvironmentDiagnostic().boundDiagnostic()}" }.orEmpty()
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
