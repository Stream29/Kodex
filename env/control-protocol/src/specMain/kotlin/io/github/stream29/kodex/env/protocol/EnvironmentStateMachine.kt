@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.env.protocol

import kotlinx.serialization.Serializable

/**
 * Default maximum number of call IDs retained per generation in [LifecycleCallDeduplicator].
 */
public const val DefaultLifecycleDeduplicatorCapacity: Int = 4096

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
 *
 * Returns `null` when the handshake is admitted, or a [HandshakeErrorCode] explaining rejection.
 */
public expect fun validateAgentHandshake(
    hello: EnvironmentControlFrame.AgentHello,
    token: AuthenticatedTokenContext,
    backendInstanceId: BackendInstanceId,
    isEnvironmentRevoked: Boolean,
): HandshakeErrorCode?

/**
 * Validates whether [token] is permitted to invoke a frontend RPC endpoint.
 *
 * - Revoked tokens are always rejected.
 * - [TokenRole.EnvironmentAgent] is always rejected on frontend RPC endpoints.
 * - [TokenRole.FrontendClient] is permitted on frontend RPC endpoints.
 * - [TokenRole.AgentCli] is permitted only when [allowAgentSql] is `true` (agent-scoped CLI RPC,
 *   including `queryAgentSql`).
 */
public expect fun validateFrontendRole(
    token: AuthenticatedTokenContext,
    allowAgentSql: Boolean = false,
): Boolean

/**
 * Reason a remote execution call failed before dispatch (side effects guaranteed not to have occurred).
 */
@Serializable
public enum class NotDispatchedReason {
    EnvironmentOffline,
    CapabilityUnsupported,
    ConcurrencyLimitReached,
    DuplicateCallId,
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
 * Lifecycle state of a Backend-managed remote execution call.
 */
public sealed interface RemoteCallState {
    /**
     * `true` when the call has reached a final immutable state.
     */
    public val isTerminal: Boolean

    /**
     * `false` only when the Backend is certain the call was never transmitted to the Environment Agent.
     */
    public val sideEffectsPossible: Boolean

    public data object PendingDispatch : RemoteCallState {
        override val isTerminal: Boolean get() = false
        override val sideEffectsPossible: Boolean get() = false
    }

    public data class Dispatched(
        public val generation: ConnectionGeneration,
    ) : RemoteCallState {
        override val isTerminal: Boolean get() = false
        override val sideEffectsPossible: Boolean get() = true
    }

    public data class Streaming(
        public val generation: ConnectionGeneration,
        public val chunksReceived: Long,
    ) : RemoteCallState {
        override val isTerminal: Boolean get() = false
        override val sideEffectsPossible: Boolean get() = true
    }

    public data class Cancelling(
        public val generation: ConnectionGeneration,
    ) : RemoteCallState {
        override val isTerminal: Boolean get() = false
        override val sideEffectsPossible: Boolean get() = true
    }

    public data class FailedNotDispatched(
        public val reason: NotDispatchedReason,
        public val message: String,
    ) : RemoteCallState {
        override val isTerminal: Boolean get() = true
        override val sideEffectsPossible: Boolean get() = false
    }

    public data class Succeeded(
        public val result: EnvironmentOperationResult,
    ) : RemoteCallState {
        override val isTerminal: Boolean get() = true
        override val sideEffectsPossible: Boolean get() = true
    }

    public data class FailedToolError(
        public val message: String,
        public val code: String? = null,
    ) : RemoteCallState {
        override val isTerminal: Boolean get() = true
        override val sideEffectsPossible: Boolean get() = true
    }

    public data class CancelledByBackend(
        public val reason: String? = null,
    ) : RemoteCallState {
        override val isTerminal: Boolean get() = true
        override val sideEffectsPossible: Boolean get() = true
    }

    public data class FailedDisconnectedUnknownOutcome(
        public val generation: ConnectionGeneration,
        public val reason: DisconnectReason,
        public val message: String,
    ) : RemoteCallState {
        override val isTerminal: Boolean get() = true
        override val sideEffectsPossible: Boolean get() = true
    }
}

/**
 * Result of attaching a new Environment Agent connection generation in [EnvironmentCallTracker].
 */
public data class AttachedConnection(
    public val generation: ConnectionGeneration,
    public val terminatedCalls: Map<ExecutionCallId, RemoteCallState.FailedDisconnectedUnknownOutcome>,
)

/**
 * Backend-side state machine tracking active Environment Agent generations, capabilities,
 * concurrency quotas, and remote call lifecycles.
 *
 * Enforces hard invariants:
 * - Zero offline queueing: offline/missing-capability/over-quota calls fail immediately with
 *   [RemoteCallState.FailedNotDispatched].
 * - Generation preemption: attaching generation `N + 1` immediately fails all active calls on `N`
 *   with [DisconnectReason.GenerationSuperseded].
 * - Stale/late frame rejection: chunks or results from old generations or for terminal calls are
 *   ignored and never overwrite terminal states.
 */
public expect class EnvironmentCallTracker() {
    public fun activeGeneration(environmentId: EnvironmentId): ConnectionGeneration?

    public fun activeCapabilities(environmentId: EnvironmentId): EnvironmentCapabilities?

    public fun callState(callId: ExecutionCallId): RemoteCallState?

    public fun activeCallCount(environmentId: EnvironmentId): Int

    public fun attachConnection(
        environmentId: EnvironmentId,
        capabilities: EnvironmentCapabilities,
    ): AttachedConnection

    public fun detachConnection(
        environmentId: EnvironmentId,
        generation: ConnectionGeneration,
        reason: DisconnectReason,
        message: String = "Environment disconnected ($reason)",
    ): Map<ExecutionCallId, RemoteCallState.FailedDisconnectedUnknownOutcome>

    public fun beginCall(
        callId: ExecutionCallId,
        environmentId: EnvironmentId,
        operation: EnvironmentOperation,
    ): RemoteCallState

    public fun onChunk(
        callId: ExecutionCallId,
        generation: ConnectionGeneration,
    ): Boolean

    public fun onCancelRequested(
        callId: ExecutionCallId,
    ): ConnectionGeneration?

    public fun onResult(
        callId: ExecutionCallId,
        generation: ConnectionGeneration,
        outcome: EnvironmentCallOutcome,
    ): RemoteCallState?
}

/**
 * Bounded per-generation FIFO deduplicator used on an Environment Agent to prevent re-executing
 * duplicate [ExecutionCallId] frames within the same [ConnectionGeneration].
 *
 * Automatically resets when a strictly newer [ConnectionGeneration] arrives, and rejects stale
 * frames carrying an older generation.
 */
public expect class LifecycleCallDeduplicator(
    maxEntries: Int = DefaultLifecycleDeduplicatorCapacity,
) {
    public val maxEntries: Int

    public val currentGeneration: ConnectionGeneration?

    public val trackedCount: Int

    public fun tryClaim(generation: ConnectionGeneration, callId: ExecutionCallId): Boolean

    public fun reset(generation: ConnectionGeneration? = null)
}
