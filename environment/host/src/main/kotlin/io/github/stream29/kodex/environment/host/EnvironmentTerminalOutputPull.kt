package io.github.stream29.kodex.environment.host

import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.DecodedTerminalOutputChunk
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult
import io.github.stream29.kodex.env.protocol.ExecutionCallId
import io.github.stream29.kodex.env.protocol.MaxConnectionTerminalPulls
import io.github.stream29.kodex.env.protocol.MaxTerminalOutputSnapshotBytes
import io.github.stream29.kodex.env.protocol.RemoteCallState
import io.github.stream29.kodex.env.protocol.TerminalOutputFollowChunkBytes
import io.github.stream29.kodex.env.protocol.TerminalOutputPullError
import io.github.stream29.kodex.env.protocol.TerminalOutputPullTimeoutMillis
import io.github.stream29.kodex.env.protocol.decodeTerminalOutputChunk
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.currentUser
import io.github.stream29.kodex.identity.isVisibleTo
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.util.UUID

/** Bounded wire result carried across the dedicated Pub/Sub pull relay (no credentials or Redis keys). */
@Serializable
public sealed interface TerminalOutputPullWireResult {
    @Serializable
    @SerialName("succeeded")
    public data class Succeeded(
        public val chunk: EnvironmentOperationResult.TerminalOutputChunk,
    ) : TerminalOutputPullWireResult

    @Serializable
    @SerialName("busy")
    public data object Busy : TerminalOutputPullWireResult

    @Serializable
    @SerialName("unavailable")
    public data object Unavailable : TerminalOutputPullWireResult

    @Serializable
    @SerialName("invalid_cursor")
    public data object InvalidCursor : TerminalOutputPullWireResult
}

/**
 * Cross-replica read-only pull port backed strictly by directed Redis Pub/Sub.
 * Implementations must never fall back to the stream-backed command relay or store output bytes.
 */
public interface TerminalOutputPullRelayPort {
    public suspend fun pull(
        owner: EnvironmentOwner,
        environmentId: EnvironmentId,
        callId: ExecutionCallId,
        request: EnvironmentOperation.ReadTerminalOutput,
        timeoutMillis: Long,
    ): TerminalOutputPullWireResult
}

/**
 * Single-slice pull caller entry on [EnvironmentChannel]:
 * - Enforces per-replica caller concurrency (`32`).
 * - Shares one 5-second budget across the initial call and at most one transient retry with a fresh `callId`.
 * - Re-verifies [boundOwner] before delivery and never falls back to the ordinary command relay.
 */
public suspend fun EnvironmentChannel.pullTerminalOutput(
    environmentId: EnvironmentId,
    ref: EnvironmentTerminalRef,
    dispatchTicket: String,
    offset: ULong,
    limit: UInt,
    observedTotal: ULong?,
): TerminalOutputPullWireResult {
    currentCoroutineContext().ensureActive()
    if (dispatchTicket.isBlank()) return TerminalOutputPullWireResult.Unavailable
    val boundedLimit = if (observedTotal == null) {
        minOf(limit, MaxTerminalOutputSnapshotBytes)
    } else {
        minOf(limit, TerminalOutputFollowChunkBytes)
    }
    if (!terminalPullCallPermits.tryAcquire()) return TerminalOutputPullWireResult.Busy
    val startedAt = timeSource.markNow()
    val request = EnvironmentOperation.ReadTerminalOutput(
        terminalId = ref,
        dispatchTicket = dispatchTicket,
        offset = offset,
        limit = boundedLimit,
        observedTotal = observedTotal,
    )
    try {
        val caller = currentUser()
        for (attempt in 0..1) {
            currentCoroutineContext().ensureActive()
            val remainingMs = TerminalOutputPullTimeoutMillis - startedAt.elapsedNow().inWholeMilliseconds
            if (remainingMs <= 0L) return TerminalOutputPullWireResult.Unavailable
            val owner = boundOwner(environmentId) ?: return TerminalOutputPullWireResult.Unavailable
            val callId = ExecutionCallId("pull_${UUID.randomUUID()}")
            val result = if (owner.replicaId == replicaId) {
                val live = synchronized(stateLock) {
                    liveSessions[environmentId]?.takeIf {
                        it.phase == SessionPhase.Live &&
                            it.generation == owner.generation &&
                            it.envOwner == owner.envOwner
                    }
                }
                if (live == null) {
                    TerminalOutputPullWireResult.Unavailable
                } else {
                    pullTerminalOutputLocal(
                        exactSession = live,
                        caller = caller,
                        environmentId = environmentId,
                        expectedGeneration = owner.generation,
                        callId = callId,
                        request = request,
                        timeoutMillis = remainingMs,
                    )
                }
            } else {
                val relay = terminalPullRelay ?: return TerminalOutputPullWireResult.Unavailable
                relay.pull(owner, environmentId, callId, request, remainingMs)
            }
            if (result is TerminalOutputPullWireResult.Busy || result is TerminalOutputPullWireResult.InvalidCursor) {
                return result
            }
            // Re-verify caller visibility, owner replica, and connection generation before delivering bytes.
            val afterOwner = boundOwner(environmentId)
            if (result is TerminalOutputPullWireResult.Succeeded && afterOwner == owner) {
                return result
            }
            if (attempt == 0 && afterOwner != null) {
                val left = TerminalOutputPullTimeoutMillis - startedAt.elapsedNow().inWholeMilliseconds
                if (left > 50L) continue
            }
            return TerminalOutputPullWireResult.Unavailable
        }
        return TerminalOutputPullWireResult.Unavailable
    } finally {
        terminalPullCallPermits.release()
    }
}

/**
 * Resolves the active session matching exact environment, generation, owner partition, and caller
 * visibility for directed cross-replica terminal output pulls.
 */
public fun EnvironmentChannel.findLiveTerminalPullSession(
    environmentId: EnvironmentId,
    expectedGeneration: ConnectionGeneration,
    envOwner: ResourceOwner,
    caller: UserContext,
): LiveAgentSession? = synchronized(stateLock) {
    liveSessions[environmentId]?.takeIf {
        it.phase == SessionPhase.Live &&
            it.generation == expectedGeneration &&
            it.envOwner == envOwner &&
            it.envOwner.isVisibleTo(caller)
    }
}

/**
 * Strictly local `exactSession` execution on the owning replica.
 * Never falls back to normal command relay, enforces per-replica (`32`) and per-connection (`8`)
 * concurrency caps, queues requests in the low-priority lane, and removes unsent requests on cancel.
 */
public suspend fun EnvironmentChannel.pullTerminalOutputLocal(
    exactSession: LiveAgentSession,
    caller: UserContext,
    environmentId: EnvironmentId,
    expectedGeneration: ConnectionGeneration,
    callId: ExecutionCallId,
    request: EnvironmentOperation.ReadTerminalOutput,
    timeoutMillis: Long = TerminalOutputPullTimeoutMillis,
): TerminalOutputPullWireResult {
    currentCoroutineContext().ensureActive()
    if (!terminalPullExecutionPermits.tryAcquire()) return TerminalOutputPullWireResult.Busy
    var connectionAcquired = false
    var registeredHandle: PendingCallHandle? = null
    try {
        if (!exactSession.tryAcquirePullSlot(MaxConnectionTerminalPulls)) {
            return TerminalOutputPullWireResult.Busy
        }
        connectionAcquired = true
        val dispatchFrame = EnvironmentControlFrame.DispatchCall(
            callId = callId,
            generation = expectedGeneration,
            agentId = null,
            operation = request,
            injectedEnv = emptyMap(),
        )
        val frameBytes = estimateControlFrameBytes(dispatchFrame)
        val admissionFailure = synchronized(stateLock) {
            if (exactSession.phase != SessionPhase.Live ||
                liveSessions[environmentId] !== exactSession ||
                exactSession.generation != expectedGeneration ||
                !exactSession.envOwner.isVisibleTo(caller)
            ) {
                return@synchronized TerminalOutputPullWireResult.Unavailable
            }
            if (callId in exactSession.pendingCalls) {
                return@synchronized TerminalOutputPullWireResult.Unavailable
            }
            when (exactSession.outgoing.tryEnqueueLowPriorityPull(dispatchFrame, frameBytes)) {
                ControlEnqueueResult.Enqueued -> {
                    val handle = PendingCallHandle(
                        ownerSession = exactSession,
                        callId = callId,
                        generation = expectedGeneration,
                    )
                    exactSession.pendingCalls[callId] = handle
                    registeredHandle = handle
                    null
                }
                ControlEnqueueResult.NeedSpace -> TerminalOutputPullWireResult.Busy
                ControlEnqueueResult.Closed -> TerminalOutputPullWireResult.Unavailable
            }
        }
        if (admissionFailure != null) return admissionFailure
        val handle = checkNotNull(registeredHandle)
        val boundedTimeout = timeoutMillis.coerceIn(1L, TerminalOutputPullTimeoutMillis)
        val state = try {
            withTimeoutOrNull(boundedTimeout) { handle.deferred.await() }
        } catch (cancelled: CancellationException) {
            cancelPullCall(exactSession, handle, cancelled.message ?: "Terminal output pull cancelled")
            throw cancelled
        }
        if (state == null) {
            cancelPullCall(exactSession, handle, "Terminal output pull timed out")
            return TerminalOutputPullWireResult.Unavailable
        }
        val mapped = state.toPullWireResult()
        if (mapped !is TerminalOutputPullWireResult.Succeeded) return mapped
        val stillValid = synchronized(stateLock) {
            exactSession.phase == SessionPhase.Live &&
                liveSessions[environmentId] === exactSession &&
                exactSession.generation == expectedGeneration &&
                exactSession.envOwner.isVisibleTo(caller)
        }
        return if (stillValid) mapped else TerminalOutputPullWireResult.Unavailable
    } finally {
        if (connectionAcquired) exactSession.releasePullSlot()
        terminalPullExecutionPermits.release()
    }
}

private suspend fun EnvironmentChannel.cancelPullCall(
    live: LiveAgentSession,
    handle: PendingCallHandle,
    reason: String,
) {
    withContext(NonCancellable) {
        val shouldSendCancel = synchronized(stateLock) {
            if (live.pendingCalls[handle.callId] === handle && !live.closed) {
                live.pendingCalls.remove(handle.callId)
                val unsent = live.outgoing.removeUnsentDispatch(handle.callId)
                !unsent
            } else {
                false
            }
        }
        if (shouldSendCancel) {
            live.outgoing.enqueuePriorityControl(
                EnvironmentControlFrame.CancelCall(
                    callId = handle.callId,
                    generation = handle.generation,
                    reason = reason.protectEnvironmentDiagnostic(),
                ),
            )
        }
    }
}

private fun RemoteCallState.toPullWireResult(): TerminalOutputPullWireResult = when (this) {
    is RemoteCallState.Succeeded -> {
        val chunk = result as? EnvironmentOperationResult.TerminalOutputChunk
            ?: return TerminalOutputPullWireResult.Unavailable
        when (decodeTerminalOutputChunk(chunk)) {
            is DecodedTerminalOutputChunk.Invalid -> TerminalOutputPullWireResult.Unavailable
            is DecodedTerminalOutputChunk.Chunk,
            DecodedTerminalOutputChunk.NotRetained,
            is DecodedTerminalOutputChunk.OffsetOutOfRange,
            -> TerminalOutputPullWireResult.Succeeded(chunk)
        }
    }
    is RemoteCallState.FailedToolError -> when (code) {
        TerminalOutputPullError.Busy -> TerminalOutputPullWireResult.Busy
        TerminalOutputPullError.InvalidCursor -> TerminalOutputPullWireResult.InvalidCursor
        else -> TerminalOutputPullWireResult.Unavailable
    }
    is RemoteCallState.FailedNotDispatched,
    is RemoteCallState.FailedDisconnectedUnknownOutcome,
    is RemoteCallState.CancelledByBackend,
    -> TerminalOutputPullWireResult.Unavailable
}
