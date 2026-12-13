@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.BackendInstanceId
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.HandshakeErrorCode
import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlin.coroutines.CoroutineContext

/**
 * Observable connection lifecycle state of a [ClientAgentDaemon].
 */
public sealed interface ClientAgentSessionState {
    /** Initial idle state before [ClientAgentDaemon.start] is invoked. */
    public data object Disconnected : ClientAgentSessionState

    /** Establishing the outbound WebSocket upgrade and `AgentHello` handshake. */
    public data object Connecting : ClientAgentSessionState

    /** Admitted by the Cloud Backend under [backendInstanceId] and active [generation]. */
    public data class Connected(
        public val backendInstanceId: BackendInstanceId,
        public val generation: ConnectionGeneration,
    ) : ClientAgentSessionState

    /** Waiting to reconnect after a transient transport drop or heartbeat timeout. */
    public data class Reconnecting(
        public val reason: String,
    ) : ClientAgentSessionState

    /**
     * Terminal handshake rejection reported by the Cloud Backend (zero reconnect loop).
     */
    public data class Rejected(
        public val code: HandshakeErrorCode,
        public val message: String,
    ) : ClientAgentSessionState

    /** Permanently closed via [ClientAgentDaemon.shutdown] or [ClientAgentDaemon.close]. */
    public data object Closed : ClientAgentSessionState
}

/**
 * Outbound-only WebSocket Client Agent host daemon.
 *
 * Connects to `<ws|wss>://<host>/agent/v1/connect` with `Authorization: Bearer <token>`,
 * completes `AgentHello -> BackendWelcome`, maintains bidirectional heartbeats and dead-timeout
 * detection, enforces per-generation [io.github.stream29.kodex.env.protocol.LifecycleCallDeduplicator],
 * bounds concurrent calls, executes `CancelCall` cleanup, reports remote terminal output and exit
 * status over HTTP, and transmits `AgentDraining` on graceful shutdown.
 */
public expect class ClientAgentDaemon : CoroutineScope, AutoCloseable {
    public override val coroutineContext: CoroutineContext

    /** Immutable configuration governing this daemon instance. */
    public val config: ClientAgentConfig

    /** Current connection lifecycle state. */
    public val state: StateFlow<ClientAgentSessionState>

    /** Starts the outbound connection supervisor loop (idempotent). */
    public fun start()

    /**
     * Sends `AgentDraining` if connected, cancels active calls, cleans up executor resources,
     * and waits until the daemon reaches [ClientAgentSessionState.Closed].
     */
    public suspend fun shutdown(reason: String = "shutdown")

    /**
     * Initiates graceful close of the daemon and cancels its owned coroutine scope.
     */
    public override fun close()
}

/**
 * Creates a [ClientAgentDaemon] under this [CoroutineScope].
 *
 * When [executor] is `null`, the daemon creates and owns a [DefaultClientAgentExecutor] configured
 * from [config]. When a custom [executor] is supplied, the caller retains ownership of its lifetime
 * while the daemon invokes `cleanupDisconnected()` on disconnect and shutdown.
 *
 * When [httpClient] is `null`, the daemon creates and owns a default WebSocket-capable [HttpClient].
 * When a custom [httpClient] is supplied (must have `WebSockets` installed), the caller retains
 * ownership of its lifetime.
 * The application supplies [protocolVersion] from the same release version as the Backend.
 */
public expect fun CoroutineScope.ClientAgentDaemon(
    config: ClientAgentConfig,
    executor: ClientAgentExecutor? = null,
    httpClient: HttpClient? = null,
    protocolVersion: String,
): ClientAgentDaemon
