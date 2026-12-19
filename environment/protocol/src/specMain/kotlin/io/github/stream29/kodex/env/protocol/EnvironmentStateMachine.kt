package io.github.stream29.kodex.env.protocol

import kotlinx.serialization.Serializable

/**
 * Authenticated principal metadata extracted from an HTTP Bearer token or session cookie.
 */
public data class AuthenticatedTokenContext(
    public val tokenId: String,
    public val role: TokenRole,
    public val boundEnvironmentId: EnvironmentId?,
    public val revoked: Boolean = false,
)

/**
 * Validates an incoming [EnvironmentControlFrame.AgentHello] against the authenticated [token],
 * local [backendInstanceId], and revocation state [isEnvironmentRevoked].
 * The Backend supplies its runtime version as [expectedProtocolVersion]; an exact match is required.
 *
 * Returns `null` when the handshake is admitted, or a [HandshakeErrorCode] explaining rejection.
 */
public expect fun validateAgentHandshake(
    hello: EnvironmentControlFrame.AgentHello,
    token: AuthenticatedTokenContext,
    backendInstanceId: BackendInstanceId,
    isEnvironmentRevoked: Boolean,
    expectedProtocolVersion: String,
): HandshakeErrorCode?

/**
 * Reason a remote execution call failed before dispatch (side effects guaranteed not to have occurred).
 */
@Serializable
public enum class NotDispatchedReason {
    EnvironmentOffline,
}

/**
 * Reason an active Environment Agent connection terminated while calls were in flight.
 */
@Serializable
public enum class DisconnectReason {
    SocketClosed,
    HeartbeatTimeout,
    AgentDraining,
    GenerationSuperseded,
    EnvironmentRevoked,
}

/**
 * Terminal outcome of a Backend-managed remote execution call.
 */
public sealed interface RemoteCallState {
    /**
     * `false` only when the Backend is certain the call was never transmitted to the Environment Agent.
     */
    public val sideEffectsPossible: Boolean

    public data class FailedNotDispatched(
        public val reason: NotDispatchedReason,
        public val message: String,
    ) : RemoteCallState {
        override val sideEffectsPossible: Boolean get() = false
    }

    public data class Succeeded(
        public val result: EnvironmentOperationResult,
    ) : RemoteCallState {
        override val sideEffectsPossible: Boolean get() = true
    }

    public data class FailedToolError(
        public val message: String,
        public val code: String? = null,
    ) : RemoteCallState {
        override val sideEffectsPossible: Boolean get() = true
    }

    public data class CancelledByBackend(
        public val reason: String? = null,
    ) : RemoteCallState {
        override val sideEffectsPossible: Boolean get() = true
    }

    public data class FailedDisconnectedUnknownOutcome(
        public val generation: ConnectionGeneration,
        public val reason: DisconnectReason,
        public val message: String,
    ) : RemoteCallState {
        override val sideEffectsPossible: Boolean get() = true
    }
}
