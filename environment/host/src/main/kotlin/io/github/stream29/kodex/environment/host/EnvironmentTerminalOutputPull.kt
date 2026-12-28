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
import io.github.stream29.kodex.env.protocol.decodeTerminalOutputChunk
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.currentUser
import io.github.stream29.kodex.identity.isVisibleTo
import io.github.stream29.kodex.tool.spawnterminal.ScriptRunRef
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.util.UUID
import kotlin.time.TimeMark

/**
 * Non-serializable pull result returned to callers on [EnvironmentChannel], carrying the accepted
 * [ConnectionGeneration] on success. Local replies keep only [Decoded]; cross-replica replies
 * use [Succeeded] while keeping [TerminalOutputPullWireResult] wire serialization unchanged.
 */
public sealed interface TerminalOutputPullResult {
    /** Validated local reply from the owning replica, retaining only the decoded payload and accepted generation. */
    public class Decoded internal constructor(
        public val value: DecodedTerminalOutputChunk,
        public val generation: ConnectionGeneration,
    ) : TerminalOutputPullResult

    /** Validated cross-replica reply carrying the accepted owner generation; wire shape stays unchanged. */
    public data class Succeeded(
        public val chunk: EnvironmentOperationResult.TerminalOutputChunk,
        public val generation: ConnectionGeneration,
    ) : TerminalOutputPullResult
}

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
    public data object Busy : TerminalOutputPullWireResult, TerminalOutputPullResult

    @Serializable
    @SerialName("unavailable")
    public data object Unavailable : TerminalOutputPullWireResult, TerminalOutputPullResult

    @Serializable
    @SerialName("invalid_cursor")
    public data object InvalidCursor : TerminalOutputPullWireResult, TerminalOutputPullResult
}

/**
 * Cross-replica read-only pull port backed strictly by directed Redis Pub/Sub.
 * Implementations must never fall back to the stream-backed command relay or store output bytes.
 * Waits run directly inside the caller's timed scope bounded by [deadline].
 */
public interface TerminalOutputPullRelayPort {
    public suspend fun pull(
        owner: EnvironmentOwner,
        environmentId: EnvironmentId,
        callId: ExecutionCallId,
        request: EnvironmentOperation.ReadTerminalOutput,
        deadline: TimeMark,
    ): TerminalOutputPullWireResult
}

private fun isPullExpired(deadline: TimeMark): Boolean =
    deadline.hasPassedNow() || !(-deadline.elapsedNow()).isPositive()

/**
 * Single-attempt pull caller entry on [EnvironmentChannel]:
 * - Enforces per-replica caller concurrency (`32`), re-admits, resolves the current owner, and sends at most one
 *   read-only request with a fresh `callId` under the caller's monotonic slice [deadline].
 * - Returns a nullable [TerminalOutputPullResult] without adding wire values:
 *   - `null`: non-retryable host abort (blank ticket, expired budget, missing owner/relay, or lost owner on recheck),
 *     mapped by the Hub to plain `TerminalOutputPullOutcome.Unavailable`.
 *   - [TerminalOutputPullWireResult.Unavailable]: retryable host failure (transport `Unavailable` or owner/generation
 *     change after success while an owner is still bound), mapped by the Hub to `RetryableUnavailable`.
 *   - [TerminalOutputPullResult.Decoded]: validated same-replica reply decoded once in `environment-host`, with `owner.generation`.
 *   - [TerminalOutputPullResult.Succeeded]: un-decoded cross-replica reply validated independently by the Hub, with `owner.generation`.
 * - Re-verifies [boundOwner] before delivery and never falls back to the ordinary command relay.
 */
public suspend fun EnvironmentChannel.pullTerminalOutput(
    environmentId: EnvironmentId,
    ref: ScriptRunRef,
    dispatchTicket: String,
    offset: ULong,
    limit: UInt,
    observedTotal: ULong?,
    deadline: TimeMark,
): TerminalOutputPullResult? {
    currentCoroutineContext().ensureActive()
    if (dispatchTicket.isBlank() || isPullExpired(deadline)) return null
    val boundedLimit = if (observedTotal == null) {
        minOf(limit, MaxTerminalOutputSnapshotBytes)
    } else {
        minOf(limit, TerminalOutputFollowChunkBytes)
    }
    if (!terminalPullCallPermits.tryAcquire()) return TerminalOutputPullWireResult.Busy
    val request = EnvironmentOperation.ReadTerminalOutput(
        terminalId = ref,
        dispatchTicket = dispatchTicket,
        offset = offset,
        limit = boundedLimit,
        observedTotal = observedTotal,
    )
    try {
        currentCoroutineContext().ensureActive()
        if (isPullExpired(deadline)) return null
        val caller = currentUser()
        val owner = boundOwner(environmentId) ?: return null
        currentCoroutineContext().ensureActive()
        if (isPullExpired(deadline)) return null
        val callId = ExecutionCallId("pull_${UUID.randomUUID()}")
        val result: TerminalOutputPullResult = if (owner.replicaId == replicaId) {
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
                executeTerminalOutputPullLocal<TerminalOutputPullResult>(
                    exactSession = live,
                    caller = caller,
                    environmentId = environmentId,
                    expectedGeneration = owner.generation,
                    callId = callId,
                    request = request,
                    deadline = deadline,
                    unavailableOnFailure = false,
                    onFailure = { failure, _ ->
                        when (failure) {
                            TerminalOutputPullWireResult.Busy -> TerminalOutputPullWireResult.Busy
                            TerminalOutputPullWireResult.InvalidCursor -> TerminalOutputPullWireResult.InvalidCursor
                            TerminalOutputPullWireResult.Unavailable -> TerminalOutputPullWireResult.Unavailable
                            // Unreachable from executeTerminalOutputPullLocal; fail closed without forging success.
                            is TerminalOutputPullWireResult.Succeeded -> TerminalOutputPullWireResult.Unavailable
                        }
                    },
                    onSuccess = { _, decoded -> TerminalOutputPullResult.Decoded(decoded, owner.generation) },
                )
            }
        } else {
            val relay = terminalPullRelay ?: return null
            when (val pulled = relay.pull(owner, environmentId, callId, request, deadline)) {
                is TerminalOutputPullWireResult.Succeeded ->
                    TerminalOutputPullResult.Succeeded(pulled.chunk, owner.generation)
                TerminalOutputPullWireResult.Busy -> TerminalOutputPullWireResult.Busy
                TerminalOutputPullWireResult.InvalidCursor -> TerminalOutputPullWireResult.InvalidCursor
                TerminalOutputPullWireResult.Unavailable -> TerminalOutputPullWireResult.Unavailable
            }
        }
        currentCoroutineContext().ensureActive()
        if (isPullExpired(deadline)) return null
        when (result) {
            TerminalOutputPullWireResult.Busy,
            TerminalOutputPullWireResult.InvalidCursor,
            -> return result
            TerminalOutputPullWireResult.Unavailable,
            is TerminalOutputPullResult.Decoded,
            is TerminalOutputPullResult.Succeeded,
            -> Unit
        }
        // Re-verify caller visibility, owner replica, and connection generation before delivering bytes.
        val afterOwner = boundOwner(environmentId) ?: return null
        currentCoroutineContext().ensureActive()
        if (isPullExpired(deadline)) return null
        if (afterOwner == owner &&
            (result is TerminalOutputPullResult.Decoded || result is TerminalOutputPullResult.Succeeded)
        ) {
            return result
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

private sealed interface PullAdmission {
    data object Cancelled : PullAdmission
    data class Rejected(val result: TerminalOutputPullWireResult) : PullAdmission
    data class Admitted(val handle: PendingCallHandle) : PullAdmission
}

private sealed interface PullExecutionOutcome {
    data class Succeeded(
        val chunk: EnvironmentOperationResult.TerminalOutputChunk,
        val decoded: DecodedTerminalOutputChunk,
    ) : PullExecutionOutcome

    data class Failed(val result: TerminalOutputPullWireResult) : PullExecutionOutcome
}

/**
 * Strictly local `exactSession` execution on the owning replica.
 * Never falls back to normal command relay, enforces per-replica (`32`) and per-connection (`8`)
 * concurrency caps, queues requests in the low-priority lane, and removes unsent requests on cancel.
 *
 * Does not start its own clock or timeout wrapper: callers own timed cancellation for [deadline]
 * (same-replica calls run in the store's slice timeout scope; cross-replica owner executions run in
 * `RedisTerminalOutputPullRelay`'s receive-deadline timeout scope). The Daemon's independent execution
 * cap remains unchanged; this does not claim end-to-end receive-to-cleanup verification.
 *
 * Releases the connection pull slot before calling [onResult]. For
 * [TerminalOutputPullWireResult.Succeeded], keeps the replica execution permit held while
 * [onResult] runs so reply publishing shares the same quota; all other outcomes release the
 * replica permit before [onResult] runs. The second parameter reports whether the request was
 * enqueued on the device session (`registeredHandle != null`).
 */
public suspend fun <R> EnvironmentChannel.pullTerminalOutputLocal(
    exactSession: LiveAgentSession,
    caller: UserContext,
    environmentId: EnvironmentId,
    expectedGeneration: ConnectionGeneration,
    callId: ExecutionCallId,
    request: EnvironmentOperation.ReadTerminalOutput,
    deadline: TimeMark,
    unavailableOnFailure: Boolean = false,
    onResult: suspend (result: TerminalOutputPullWireResult, admitted: Boolean) -> R,
): R = executeTerminalOutputPullLocal(
    exactSession = exactSession,
    caller = caller,
    environmentId = environmentId,
    expectedGeneration = expectedGeneration,
    callId = callId,
    request = request,
    deadline = deadline,
    unavailableOnFailure = unavailableOnFailure,
    onFailure = { result, admitted -> onResult(result, admitted) },
    onSuccess = { chunk, _ -> onResult(TerminalOutputPullWireResult.Succeeded(chunk), true) },
)

private suspend fun <R> EnvironmentChannel.executeTerminalOutputPullLocal(
    exactSession: LiveAgentSession,
    caller: UserContext,
    environmentId: EnvironmentId,
    expectedGeneration: ConnectionGeneration,
    callId: ExecutionCallId,
    request: EnvironmentOperation.ReadTerminalOutput,
    deadline: TimeMark,
    unavailableOnFailure: Boolean,
    onFailure: suspend (result: TerminalOutputPullWireResult, admitted: Boolean) -> R,
    onSuccess: suspend (EnvironmentOperationResult.TerminalOutputChunk, DecodedTerminalOutputChunk) -> R,
): R {
    val callerContext = currentCoroutineContext()
    callerContext.ensureActive()
    if (isPullExpired(deadline)) {
        return onFailure(TerminalOutputPullWireResult.Unavailable, false)
    }
    if (!terminalPullExecutionPermits.tryAcquire()) {
        return onFailure(TerminalOutputPullWireResult.Busy, false)
    }
    var registeredHandle: PendingCallHandle? = null
    var settled = false
    var cancelReason: String? = null
    val nonSucceededResult: TerminalOutputPullWireResult
    try {
        val outcome = try {
            callerContext.ensureActive()
            if (isPullExpired(deadline)) {
                PullExecutionOutcome.Failed(TerminalOutputPullWireResult.Unavailable)
            } else if (!exactSession.tryAcquirePullSlot(MaxConnectionTerminalPulls)) {
                PullExecutionOutcome.Failed(TerminalOutputPullWireResult.Busy)
            } else {
                try {
                    val dispatchFrame = EnvironmentControlFrame.DispatchCall(
                        callId = callId,
                        generation = expectedGeneration,
                        agentId = null,
                        operation = request,
                        injectedEnv = emptyMap(),
                    )
                    val frameBytes = estimateControlFrameBytes(dispatchFrame)
                    val admission = synchronized(stateLock) {
                        when {
                            !callerContext.isActive -> PullAdmission.Cancelled
                            isPullExpired(deadline) ->
                                PullAdmission.Rejected(TerminalOutputPullWireResult.Unavailable)
                            exactSession.phase != SessionPhase.Live ||
                                liveSessions[environmentId] !== exactSession ||
                                exactSession.generation != expectedGeneration ||
                                !exactSession.envOwner.isVisibleTo(caller) ->
                                PullAdmission.Rejected(TerminalOutputPullWireResult.Unavailable)
                            callId in exactSession.pendingCalls ->
                                PullAdmission.Rejected(TerminalOutputPullWireResult.Unavailable)
                            else -> when (exactSession.outgoing.tryEnqueueLowPriorityPull(dispatchFrame, frameBytes)) {
                                ControlEnqueueResult.Enqueued -> {
                                    val handle = PendingCallHandle(
                                        ownerSession = exactSession,
                                        callId = callId,
                                        generation = expectedGeneration,
                                    )
                                    exactSession.pendingCalls[callId] = handle
                                    registeredHandle = handle
                                    PullAdmission.Admitted(handle)
                                }
                                ControlEnqueueResult.NeedSpace ->
                                    PullAdmission.Rejected(TerminalOutputPullWireResult.Busy)
                                ControlEnqueueResult.Closed ->
                                    PullAdmission.Rejected(TerminalOutputPullWireResult.Unavailable)
                            }
                        }
                    }
                    when (admission) {
                        PullAdmission.Cancelled -> {
                            callerContext.ensureActive()
                            throw CancellationException("Terminal output pull cancelled")
                        }
                        is PullAdmission.Rejected -> PullExecutionOutcome.Failed(admission.result)
                        is PullAdmission.Admitted -> {
                            val handle = admission.handle
                            if (isPullExpired(deadline)) {
                                PullExecutionOutcome.Failed(TerminalOutputPullWireResult.Unavailable)
                            } else {
                                val state = try {
                                    callerContext.ensureActive()
                                    handle.deferred.await().also { settled = true }
                                } catch (cancelled: CancellationException) {
                                    cancelReason = cancelled.message ?: "Terminal output pull cancelled"
                                    throw cancelled
                                }
                                callerContext.ensureActive()
                                if (isPullExpired(deadline)) {
                                    PullExecutionOutcome.Failed(TerminalOutputPullWireResult.Unavailable)
                                } else {
                                    when (state) {
                                        is RemoteCallState.Succeeded -> {
                                            val chunk = state.result as? EnvironmentOperationResult.TerminalOutputChunk
                                            if (chunk == null) {
                                                PullExecutionOutcome.Failed(TerminalOutputPullWireResult.Unavailable)
                                            } else {
                                                val decoded = decodeTerminalOutputChunk(chunk)
                                                if (decoded is DecodedTerminalOutputChunk.Invalid) {
                                                    PullExecutionOutcome.Failed(TerminalOutputPullWireResult.Unavailable)
                                                } else {
                                                    val stillValid = synchronized(stateLock) {
                                                        exactSession.phase == SessionPhase.Live &&
                                                            liveSessions[environmentId] === exactSession &&
                                                            exactSession.generation == expectedGeneration &&
                                                            exactSession.envOwner.isVisibleTo(caller)
                                                    }
                                                    callerContext.ensureActive()
                                                    if (stillValid && !isPullExpired(deadline)) {
                                                        PullExecutionOutcome.Succeeded(chunk, decoded)
                                                    } else {
                                                        PullExecutionOutcome.Failed(TerminalOutputPullWireResult.Unavailable)
                                                    }
                                                }
                                            }
                                        }
                                        is RemoteCallState.FailedToolError -> PullExecutionOutcome.Failed(
                                            when (state.code) {
                                                TerminalOutputPullError.Busy -> TerminalOutputPullWireResult.Busy
                                                TerminalOutputPullError.InvalidCursor -> TerminalOutputPullWireResult.InvalidCursor
                                                else -> TerminalOutputPullWireResult.Unavailable
                                            },
                                        )
                                        is RemoteCallState.FailedNotDispatched,
                                        is RemoteCallState.FailedDisconnectedUnknownOutcome,
                                        is RemoteCallState.CancelledByBackend,
                                        -> PullExecutionOutcome.Failed(TerminalOutputPullWireResult.Unavailable)
                                    }
                                }
                            }
                        }
                    }
                } finally {
                    try {
                        val handle = registeredHandle
                        if (handle != null && !settled) {
                            val reason = cancelReason ?: if (callerContext[Job]?.isCancelled == true) {
                                "Terminal output pull cancelled"
                            } else {
                                "Terminal output pull timed out"
                            }
                            cancelPullCall(exactSession, handle, reason)
                        }
                    } finally {
                        exactSession.releasePullSlot()
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (!unavailableOnFailure) throw failure
            callerContext.ensureActive()
            PullExecutionOutcome.Failed(TerminalOutputPullWireResult.Unavailable)
        }
        when (outcome) {
            is PullExecutionOutcome.Succeeded -> return onSuccess(outcome.chunk, outcome.decoded)
            is PullExecutionOutcome.Failed -> nonSucceededResult = outcome.result
        }
    } finally {
        terminalPullExecutionPermits.release()
    }
    return onFailure(nonSucceededResult, registeredHandle != null)
}

private fun EnvironmentChannel.cancelPullCall(
    live: LiveAgentSession,
    handle: PendingCallHandle,
    reason: String,
) {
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
