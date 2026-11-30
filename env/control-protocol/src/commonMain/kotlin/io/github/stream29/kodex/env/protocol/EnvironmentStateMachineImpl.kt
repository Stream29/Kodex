@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.env.protocol

public actual fun createBuiltInLocalEnvironmentDescriptor(
    osPlatform: OsPlatform,
    hostname: String,
): EnvironmentDescriptor {
    val resolvedHostname = hostname.trim().ifEmpty { "localhost" }
    return EnvironmentDescriptor(
        environmentId = BuiltInLocalEnvironmentId,
        displayName = "local ($resolvedHostname)",
        osPlatform = osPlatform,
        hostname = resolvedHostname,
        capabilities = EnvironmentCapabilities(capabilities = EnvironmentCapability.entries.toSet()),
        status = EnvironmentStatus.Online,
        connectionGeneration = null,
        lastHeartbeatEpochMillis = null,
    )
}

public actual fun validateAgentHandshake(
    hello: EnvironmentControlFrame.AgentHello,
    token: AuthenticatedTokenContext,
    backendInstanceId: BackendInstanceId,
    isEnvironmentRevoked: Boolean,
): HandshakeErrorCode? {
    if (hello.protocolVersion != EnvironmentControlProtocolVersion) {
        return HandshakeErrorCode.UNSUPPORTED_PROTOCOL
    }
    if (token.revoked) {
        return HandshakeErrorCode.UNAUTHORIZED
    }
    if (token.role != TokenRole.EnvironmentAgent) {
        return HandshakeErrorCode.ROLE_FORBIDDEN
    }
    if (token.boundEnvironmentId != hello.environmentId) {
        return HandshakeErrorCode.ENVIRONMENT_MISMATCH
    }
    if (isEnvironmentRevoked) {
        return HandshakeErrorCode.ENVIRONMENT_REVOKED
    }
    if (hello.expectedBackendInstanceId != null && hello.expectedBackendInstanceId != backendInstanceId) {
        return HandshakeErrorCode.BACKEND_INSTANCE_MISMATCH
    }
    if (hello.displayName.isBlank() || hello.hostname.isBlank()) {
        return HandshakeErrorCode.INVALID_HELLO
    }
    return null
}

public actual fun validateFrontendRole(
    token: AuthenticatedTokenContext,
    allowAgentSql: Boolean,
): Boolean {
    if (token.revoked) return false
    return when (token.role) {
        TokenRole.FrontendClient -> true
        TokenRole.EnvironmentAgent -> false
        TokenRole.AgentCli -> allowAgentSql
    }
}

private class ActiveEnvironmentConnection(
    val generation: ConnectionGeneration,
    val capabilities: EnvironmentCapabilities,
    val activeCallIds: MutableSet<ExecutionCallId> = linkedSetOf(),
)

private class TrackedCall(
    val environmentId: EnvironmentId,
    var state: RemoteCallState,
)

public actual class EnvironmentCallTracker actual constructor() {
    private val lastAssignedGenerations: MutableMap<EnvironmentId, ConnectionGeneration> = mutableMapOf()
    private val activeConnections: MutableMap<EnvironmentId, ActiveEnvironmentConnection> = mutableMapOf()
    private val calls: MutableMap<ExecutionCallId, TrackedCall> = mutableMapOf()

    public actual fun activeGeneration(environmentId: EnvironmentId): ConnectionGeneration? =
        activeConnections[environmentId]?.generation

    public actual fun activeCapabilities(environmentId: EnvironmentId): EnvironmentCapabilities? =
        activeConnections[environmentId]?.capabilities

    public actual fun callState(callId: ExecutionCallId): RemoteCallState? =
        calls[callId]?.state

    public actual fun activeCallCount(environmentId: EnvironmentId): Int =
        activeConnections[environmentId]?.activeCallIds?.size ?: 0

    public actual fun attachConnection(
        environmentId: EnvironmentId,
        capabilities: EnvironmentCapabilities,
    ): AttachedConnection {
        val previousConnection = activeConnections[environmentId]
        val nextGeneration = lastAssignedGenerations[environmentId]?.next() ?: ConnectionGeneration(1L)
        lastAssignedGenerations[environmentId] = nextGeneration

        val terminated = if (previousConnection != null) {
            terminateActiveCalls(
                connection = previousConnection,
                reason = DisconnectReason.GenerationSuperseded,
                message = "Connection generation ${previousConnection.generation} superseded by $nextGeneration",
            )
        } else {
            emptyMap()
        }

        activeConnections[environmentId] = ActiveEnvironmentConnection(
            generation = nextGeneration,
            capabilities = capabilities,
        )
        return AttachedConnection(
            generation = nextGeneration,
            terminatedCalls = terminated,
        )
    }

    public actual fun detachConnection(
        environmentId: EnvironmentId,
        generation: ConnectionGeneration,
        reason: DisconnectReason,
        message: String,
    ): Map<ExecutionCallId, RemoteCallState.FailedDisconnectedUnknownOutcome> {
        val current = activeConnections[environmentId] ?: return emptyMap()
        if (current.generation != generation) {
            return emptyMap()
        }
        activeConnections.remove(environmentId)
        return terminateActiveCalls(
            connection = current,
            reason = reason,
            message = message,
        )
    }

    public actual fun beginCall(
        callId: ExecutionCallId,
        environmentId: EnvironmentId,
        operation: EnvironmentOperation,
    ): RemoteCallState {
        if (callId in calls) {
            return RemoteCallState.FailedNotDispatched(
                reason = NotDispatchedReason.DuplicateCallId,
                message = "ExecutionCallId '$callId' is already tracked",
            )
        }
        val connection = activeConnections[environmentId]
        if (connection == null) {
            val failed = RemoteCallState.FailedNotDispatched(
                reason = NotDispatchedReason.EnvironmentOffline,
                message = "Environment '$environmentId' is offline",
            )
            calls[callId] = TrackedCall(environmentId = environmentId, state = failed)
            return failed
        }
        val required = operation.requiredCapability
        if (!connection.capabilities.supports(required)) {
            val failed = RemoteCallState.FailedNotDispatched(
                reason = NotDispatchedReason.CapabilityUnsupported,
                message = "Environment '$environmentId' does not support required capability $required",
            )
            calls[callId] = TrackedCall(environmentId = environmentId, state = failed)
            return failed
        }
        if (connection.activeCallIds.size >= connection.capabilities.maxConcurrentCalls) {
            val failed = RemoteCallState.FailedNotDispatched(
                reason = NotDispatchedReason.ConcurrencyLimitReached,
                message = "Environment '$environmentId' reached maxConcurrentCalls (${connection.capabilities.maxConcurrentCalls})",
            )
            calls[callId] = TrackedCall(environmentId = environmentId, state = failed)
            return failed
        }

        val dispatched = RemoteCallState.Dispatched(connection.generation)
        calls[callId] = TrackedCall(environmentId = environmentId, state = dispatched)
        connection.activeCallIds.add(callId)
        return dispatched
    }

    public actual fun onChunk(
        callId: ExecutionCallId,
        generation: ConnectionGeneration,
    ): Boolean {
        val tracked = calls[callId] ?: return false
        return when (val current = tracked.state) {
            is RemoteCallState.Dispatched -> {
                if (current.generation != generation) return false
                tracked.state = RemoteCallState.Streaming(generation = generation, chunksReceived = 1L)
                true
            }
            is RemoteCallState.Streaming -> {
                if (current.generation != generation) return false
                tracked.state = RemoteCallState.Streaming(
                    generation = generation,
                    chunksReceived = current.chunksReceived + 1L,
                )
                true
            }
            is RemoteCallState.Cancelling -> current.generation == generation
            RemoteCallState.PendingDispatch,
            is RemoteCallState.FailedNotDispatched,
            is RemoteCallState.Succeeded,
            is RemoteCallState.FailedToolError,
            is RemoteCallState.CancelledByBackend,
            is RemoteCallState.FailedDisconnectedUnknownOutcome,
            -> false
        }
    }

    public actual fun onCancelRequested(callId: ExecutionCallId): ConnectionGeneration? {
        val tracked = calls[callId] ?: return null
        return when (val current = tracked.state) {
            is RemoteCallState.Dispatched -> {
                tracked.state = RemoteCallState.Cancelling(current.generation)
                current.generation
            }
            is RemoteCallState.Streaming -> {
                tracked.state = RemoteCallState.Cancelling(current.generation)
                current.generation
            }
            is RemoteCallState.Cancelling -> current.generation
            RemoteCallState.PendingDispatch,
            is RemoteCallState.FailedNotDispatched,
            is RemoteCallState.Succeeded,
            is RemoteCallState.FailedToolError,
            is RemoteCallState.CancelledByBackend,
            is RemoteCallState.FailedDisconnectedUnknownOutcome,
            -> null
        }
    }

    public actual fun onResult(
        callId: ExecutionCallId,
        generation: ConnectionGeneration,
        outcome: EnvironmentCallOutcome,
    ): RemoteCallState? {
        val tracked = calls[callId] ?: return null
        val activeGen = when (val current = tracked.state) {
            is RemoteCallState.Dispatched -> current.generation
            is RemoteCallState.Streaming -> current.generation
            is RemoteCallState.Cancelling -> current.generation
            RemoteCallState.PendingDispatch,
            is RemoteCallState.FailedNotDispatched,
            is RemoteCallState.Succeeded,
            is RemoteCallState.FailedToolError,
            is RemoteCallState.CancelledByBackend,
            is RemoteCallState.FailedDisconnectedUnknownOutcome,
            -> return null
        }
        if (activeGen != generation) {
            return null
        }

        val terminal: RemoteCallState = when (outcome) {
            is EnvironmentCallOutcome.Succeeded -> RemoteCallState.Succeeded(outcome.result)
            is EnvironmentCallOutcome.ToolError -> RemoteCallState.FailedToolError(
                message = outcome.message,
                code = outcome.code,
            )
            is EnvironmentCallOutcome.Cancelled -> RemoteCallState.CancelledByBackend(
                reason = outcome.reason,
            )
            is EnvironmentCallOutcome.DuplicateRejected -> RemoteCallState.FailedToolError(
                message = outcome.message,
                code = "DUPLICATE_REJECTED",
            )
        }
        tracked.state = terminal
        val activeConn = activeConnections[tracked.environmentId]
        if (activeConn != null && activeConn.generation == generation) {
            activeConn.activeCallIds.remove(callId)
        }
        return terminal
    }

    private fun terminateActiveCalls(
        connection: ActiveEnvironmentConnection,
        reason: DisconnectReason,
        message: String,
    ): Map<ExecutionCallId, RemoteCallState.FailedDisconnectedUnknownOutcome> {
        if (connection.activeCallIds.isEmpty()) return emptyMap()
        val terminated = linkedMapOf<ExecutionCallId, RemoteCallState.FailedDisconnectedUnknownOutcome>()
        val activeSnapshot = connection.activeCallIds.toList()
        connection.activeCallIds.clear()
        for (callId in activeSnapshot) {
            val tracked = calls[callId] ?: continue
            if (tracked.state.isTerminal) continue
            val failed = RemoteCallState.FailedDisconnectedUnknownOutcome(
                generation = connection.generation,
                reason = reason,
                message = message,
            )
            tracked.state = failed
            terminated[callId] = failed
        }
        return terminated
    }
}

public actual class LifecycleCallDeduplicator actual constructor(
    public actual val maxEntries: Int,
) {
    private var generation: ConnectionGeneration? = null
    private val seen: HashSet<ExecutionCallId> = HashSet()
    private val fifoOrder: ArrayDeque<ExecutionCallId> = ArrayDeque()

    init {
        require(maxEntries > 0) { "LifecycleCallDeduplicator maxEntries must be positive: $maxEntries" }
    }

    public actual val currentGeneration: ConnectionGeneration?
        get() = generation

    public actual val trackedCount: Int
        get() = seen.size

    public actual fun tryClaim(generation: ConnectionGeneration, callId: ExecutionCallId): Boolean {
        val current = this.generation
        if (current == null || generation > current) {
            this.generation = generation
            seen.clear()
            fifoOrder.clear()
        } else if (generation < current) {
            return false
        }

        if (!seen.add(callId)) {
            return false
        }
        fifoOrder.addLast(callId)
        if (fifoOrder.size > maxEntries) {
            val evicted = fifoOrder.removeFirst()
            seen.remove(evicted)
        }
        return true
    }

    public actual fun reset(generation: ConnectionGeneration?) {
        this.generation = generation
        seen.clear()
        fifoOrder.clear()
    }
}
