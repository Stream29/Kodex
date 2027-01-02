package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentsession.BackendStopping
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentDetailFrame
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentDetailStreamState
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentDetailStreamStep
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentDetailWireInput
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentStateFrame
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentStateStreamState
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentStateStreamStep
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentStateTargetBinding
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentStateWireInput
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionOwner
import io.github.stream29.kodex.app.sessioncatalog.contract.WorkspaceFrame
import io.github.stream29.kodex.app.sessioncatalog.contract.WorkspaceFrameHandshakeEndResult
import io.github.stream29.kodex.app.sessioncatalog.contract.WorkspaceFrameHandshakeState
import io.github.stream29.kodex.app.sessioncatalog.contract.WorkspaceFrameHandshakeStepResult
import io.github.stream29.kodex.app.sessioncatalog.contract.WorkspaceSubscribeRequest
import io.github.stream29.kodex.app.sessioncatalog.contract.advanceWorkspaceHandshake
import io.github.stream29.kodex.app.sessioncatalog.contract.isValidWorkspaceCursor
import io.github.stream29.kodex.app.sessioncatalog.contract.reduceAgentDetailWireInput
import io.github.stream29.kodex.app.sessioncatalog.contract.reduceAgentStateWireInput
import io.github.stream29.kodex.app.sessioncatalog.contract.verifyWorkspaceStreamEnd
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessSseLimitReason
import io.github.stream29.kodex.backend.http.rejectBusiness
import io.github.stream29.kodex.backend.http.BusinessRejected
import io.github.stream29.kodex.backend.http.BusinessError
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessSse
import io.github.stream29.kodex.backend.http.BusinessSseContentType
import io.github.stream29.kodex.backend.http.BusinessSseEvent
import io.github.stream29.kodex.backend.http.BusinessSseKeepalive
import io.github.stream29.kodex.backend.http.BusinessUtf8
import io.github.stream29.kodex.identity.currentUserOrNull
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpRoute
import io.github.stream29.kodex.rpc.contract.http.BusinessParameters
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes
import io.github.stream29.kodex.rpc.contract.http.StatelessAgentRoutes
import io.github.stream29.kodex.rpc.contract.http.awaitsFirstSnapshot as routeAwaitsFirstSnapshot
import io.github.stream29.kodex.rpc.contract.http.isWriteWait
import io.github.stream29.kodex.rpc.models.StreamingContentFrame
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.RoutingCall
import io.ktor.utils.io.ByteWriteChannel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.ExperimentalCoroutinesApi
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration

private val keepaliveBytes = BusinessSseKeepalive.encodeToByteArray()

// A53 and G136 are finite for recovery purposes, and A52/A72/workspace state streams require a
// legal opening business frame before HTTP 200 or any keepalive (§4.3, §4.4).
// Write-wait routes (POST + Snapshot + NeverReplay) and FiniteStream waits may emit keepalives first.
internal fun BusinessHttpRoute<*, *, *>.awaitsFirstSnapshot(): Boolean =
    this == StatelessAgentRoutes.controlsSnapshot ||
        this == StatelessAgentRoutes.agentState ||
        this == GlobalBusinessRoutes.workspaceStateChanges ||
        routeAwaitsFirstSnapshot

/**
 * Validate within the one cold collection; probing the first frame would reopen the source.
 *
 * - `StatelessAgentRoutes.streamingContent`: preserves existing A53 first-`Snapshot` and zero-frame EOF guard.
 * - `StatelessAgentRoutes.controlsSnapshot`: enforces A52 opening [AgentDetailFrame], non-regressing
 *   `queueVersion`, same-bridge monotonic three-state `acpOptionsRevision`, and zero-frame EOF rejection (§4.3, §4.4).
 * - `StatelessAgentRoutes.agentState`: enforces A72 opening target-matched [AgentStateFrame.Snapshot],
 *   target-identity pinning, §1.5 version-consistency merge, and zero-frame EOF rejection (§4.3, §4.5).
 * - `GlobalBusinessRoutes.workspaceStateChanges`: enforces the approved §4.3 workspace handshake
 *   (`Resync`/`SnapshotBegin` on fresh subscribe; `Ready(requestCursor, resumed=true)` or `Resync` on
 *   resume; full sequence + owner + EOF checks) when wired through `CloudBusinessRoutes.stream`
 *   (direct G168 routes reuse [writeWorkspaceObservationStream] in `WorkspaceObservationGateway.kt`).
 * - All other routes retain their existing pass-through behavior.
 */
internal fun <R> BusinessHttpRoute<*, *, R>.validateStream(
    source: Flow<R>,
    expectedTargetAgentId: AgentId? = null,
    workspaceRequest: WorkspaceSubscribeRequest? = null,
    expectedWorkspaceOwner: ProjectionOwner? = null,
): Flow<R> = when (this) {
    StatelessAgentRoutes.streamingContent -> validateStreamingContentStream(source)
    StatelessAgentRoutes.controlsSnapshot -> validateAgentDetailStream(source)
    StatelessAgentRoutes.agentState -> validateAgentStateStream(source, expectedTargetAgentId)
    GlobalBusinessRoutes.workspaceStateChanges ->
        validateWorkspaceStateStream(source, workspaceRequest, expectedWorkspaceOwner)
    else -> source
}

private fun <R> validateStreamingContentStream(source: Flow<R>): Flow<R> = flow {
    var first = true
    source.collect { value ->
        if (first) {
            check(value is StreamingContentFrame.Snapshot) { "A53 did not start with a streaming snapshot" }
            first = false
        }
        emit(value)
    }
    if (first) rejectBusiness(BusinessErrorCode.UNAVAILABLE)
}

private fun <R> validateAgentDetailStream(source: Flow<R>): Flow<R> = flow {
    var state: AgentDetailStreamState = AgentDetailStreamState.AwaitingFirstFrame(observationRoundToken = 0L)
    source.collect { value ->
        val frame = value as? AgentDetailFrame
            ?: rejectBusiness(BusinessErrorCode.UNAVAILABLE, message = "A52 stream emitted a non-AgentDetailFrame payload.")
        state = when (val step = reduceAgentDetailWireInput(state, AgentDetailWireInput.Frame(frame))) {
            is AgentDetailStreamStep.ReadyEstablished -> step.state
            is AgentDetailStreamStep.Updated -> step.state
            is AgentDetailStreamStep.KeepaliveIgnored -> step.state
            is AgentDetailStreamStep.Closed -> step.state
            is AgentDetailStreamStep.Rejected -> rejectBusiness(
                BusinessErrorCode.UNAVAILABLE,
                message = "A52 stream frame rejected: ${step.reason}.",
            )
        }
        emit(value)
    }
    when (val end = reduceAgentDetailWireInput(state, AgentDetailWireInput.EndOfStream)) {
        is AgentDetailStreamStep.Closed -> Unit
        is AgentDetailStreamStep.Rejected -> rejectBusiness(
            BusinessErrorCode.UNAVAILABLE,
            message = "A52 stream ended before legal readiness: ${end.reason}.",
        )
        else -> rejectBusiness(
            BusinessErrorCode.UNAVAILABLE,
            message = "Unexpected A52 stream termination state: $end.",
        )
    }
}

private fun <R> validateAgentStateStream(
    source: Flow<R>,
    expectedTargetAgentId: AgentId?,
): Flow<R> = flow {
    var state: AgentStateStreamState? = expectedTargetAgentId?.let { targetId ->
        AgentStateStreamState.AwaitingSnapshot(
            binding = AgentStateTargetBinding(targetAgentId = targetId),
        )
    }
    source.collect { value ->
        val frame = value as? AgentStateFrame
            ?: rejectBusiness(BusinessErrorCode.UNAVAILABLE, message = "A72 stream emitted a non-AgentStateFrame payload.")
        val current = state ?: run {
            val snapshot = frame as? AgentStateFrame.Snapshot
                ?: rejectBusiness(
                    BusinessErrorCode.UNAVAILABLE,
                    message = "A72 stream first frame must be a target-matched AgentStateFrame.Snapshot.",
                )
            AgentStateStreamState.AwaitingSnapshot(
                binding = AgentStateTargetBinding(
                    targetAgentId = snapshot.target.agentId,
                    expectedIdentity = snapshot.target,
                ),
            )
        }
        state = when (val step = reduceAgentStateWireInput(current, AgentStateWireInput.Frame(frame))) {
            is AgentStateStreamStep.ReadyEstablished -> step.state
            is AgentStateStreamStep.Updated -> step.state
            is AgentStateStreamStep.ChildrenInvalidated -> step.state
            is AgentStateStreamStep.Deleted -> step.state
            is AgentStateStreamStep.KeepaliveIgnored -> step.state
            is AgentStateStreamStep.Closed -> step.state
            is AgentStateStreamStep.Rejected -> rejectBusiness(
                BusinessErrorCode.UNAVAILABLE,
                message = "A72 stream frame rejected: ${step.reason}.",
            )
        }
        emit(value)
    }
    val terminalState = state
        ?: rejectBusiness(BusinessErrorCode.UNAVAILABLE, message = "A72 stream ended with zero frames.")
    when (val end = reduceAgentStateWireInput(terminalState, AgentStateWireInput.EndOfStream)) {
        is AgentStateStreamStep.Closed -> Unit
        is AgentStateStreamStep.Rejected -> rejectBusiness(
            BusinessErrorCode.UNAVAILABLE,
            message = "A72 stream ended before legal readiness: ${end.reason}.",
        )
        else -> rejectBusiness(
            BusinessErrorCode.UNAVAILABLE,
            message = "Unexpected A72 stream termination state: $end.",
        )
    }
}

private fun <R> validateWorkspaceStateStream(
    source: Flow<R>,
    request: WorkspaceSubscribeRequest?,
    expectedOwner: ProjectionOwner?,
): Flow<R> {
    val requestedCursor = request?.cursor
    if (requestedCursor != null && !isValidWorkspaceCursor(requestedCursor)) {
        rejectBusiness(BusinessErrorCode.INVALID_REQUEST, message = "Malformed workspace observation cursor.")
    }
    return flow {
        val boundOwner = expectedOwner ?: currentUserOrNull()?.let { caller ->
            ProjectionOwner(tenantId = caller.tenantId, ownerUserId = caller.userId)
        }
        var handshake: WorkspaceFrameHandshakeState? = if (request != null && boundOwner != null) {
            if (requestedCursor == null) {
                WorkspaceFrameHandshakeState.forFreshSubscribe(owner = boundOwner)
            } else {
                WorkspaceFrameHandshakeState.forResumeSubscribe(
                    owner = boundOwner,
                    requestCursor = requestedCursor,
                )
            }
        } else {
            null
        }
        source.collect { value ->
            val frame = value as? WorkspaceFrame
                ?: rejectBusiness(BusinessErrorCode.UNAVAILABLE, message = "Workspace stream emitted a non-WorkspaceFrame payload.")
            val current = handshake ?: run {
                val effectiveOwner = boundOwner ?: frame.owner
                if (frame.owner != effectiveOwner) {
                    rejectBusiness(BusinessErrorCode.UNAVAILABLE, message = "Workspace stream first frame owner mismatch.")
                }
                if (request != null) {
                    if (requestedCursor == null) {
                        WorkspaceFrameHandshakeState.forFreshSubscribe(owner = effectiveOwner)
                    } else {
                        WorkspaceFrameHandshakeState.forResumeSubscribe(
                            owner = effectiveOwner,
                            requestCursor = requestedCursor,
                        )
                    }
                } else {
                    when (frame) {
                        is WorkspaceFrame.Resync,
                        is WorkspaceFrame.SnapshotBegin,
                        -> WorkspaceFrameHandshakeState.forFreshSubscribe(owner = effectiveOwner)
                        is WorkspaceFrame.Ready -> {
                            if (!frame.resumed) {
                                rejectBusiness(
                                    BusinessErrorCode.UNAVAILABLE,
                                    message = "Workspace stream cannot open with non-resumed Ready before SnapshotBegin/SnapshotEnd.",
                                )
                            }
                            WorkspaceFrameHandshakeState.forResumeSubscribe(
                                owner = effectiveOwner,
                                requestCursor = frame.cursor,
                            )
                        }
                        is WorkspaceFrame.SnapshotChunk,
                        is WorkspaceFrame.SnapshotEnd,
                        is WorkspaceFrame.Delta,
                        -> rejectBusiness(
                            BusinessErrorCode.UNAVAILABLE,
                            message = "Illegal first workspace stream frame: ${frame::class.simpleName}.",
                        )
                    }
                }
            }
            handshake = when (val step = advanceWorkspaceHandshake(current, frame)) {
                is WorkspaceFrameHandshakeStepResult.Accepted -> step.nextState
                is WorkspaceFrameHandshakeStepResult.Rejected -> rejectBusiness(
                    BusinessErrorCode.UNAVAILABLE,
                    message = "Workspace stream handshake rejected: ${step.violation}.",
                )
            }
            emit(value)
        }
        val finalHandshake = handshake
            ?: rejectBusiness(BusinessErrorCode.UNAVAILABLE, message = "Workspace stream ended with zero frames.")
        when (val end = verifyWorkspaceStreamEnd(finalHandshake)) {
            WorkspaceFrameHandshakeEndResult.Valid -> Unit
            is WorkspaceFrameHandshakeEndResult.Rejected -> rejectBusiness(
                BusinessErrorCode.UNAVAILABLE,
                message = "Workspace stream ended before legal Streaming phase: ${end.violation}.",
            )
        }
    }
}

/** Takes same-resource reads only. Waiting for this writer never creates an unbounded owner queue. */
internal suspend fun <P, B, R> RoutingCall.writeBusinessStream(
    spec: BusinessHttpRoute<P, B, R>,
    observation: BusinessObservation,
    subscriptions: CloudBusinessSubscriptions,
    lease: CloudBusinessSubscriptions.Lease,
    timing: BusinessIoTiming,
    parameters: P? = null,
    body: B? = null,
    open: suspend () -> Flow<R>,
) = withClientDisconnectCancellation {
    coroutineScope {
    val event = checkNotNull(spec.response.event)
    val idle = checkNotNull(spec.budget.streamIdleTimeout)
    val expectedTargetAgentId = resolveExpectedAgentStateTargetId(spec, parameters)
    val workspaceRequest = if (spec == GlobalBusinessRoutes.workspaceStateChanges) {
        body as? WorkspaceSubscribeRequest
    } else {
        null
    }
    val expectedWorkspaceOwner = if (spec == GlobalBusinessRoutes.workspaceStateChanges) {
        currentUserOrNull()?.let { caller -> ProjectionOwner(caller.tenantId, caller.userId) }
    } else {
        null
    }
    fun frame(value: R): BusinessFrame =
        subscriptions.encodeFrame(BusinessSse.frame(event, spec.responseSerializer, value), spec.budget.responseBytes)

    val source = spec.validateStream(
        source = beforeFirst(spec, observation, lease, open),
        expectedTargetAgentId = expectedTargetAgentId,
        workspaceRequest = workspaceRequest,
        expectedWorkspaceOwner = expectedWorkspaceOwner,
    )
    val updates = Channel<R>(Channel.RENDEZVOUS)
    val reader = launch {
        try {
            // End the underlying subscription on revocation even when its source is idle.
            lease.whileValid { source.collect { updates.send(it) } }
            updates.close()
        } catch (failure: CancellationException) {
            updates.close(failure)
            throw failure
        } catch (failure: Exception) {
            updates.close(failure)
        }
    }

    var pendingFirst: BusinessFrame? = null
    try {
        if (spec.awaitsFirstSnapshot()) {
            val firstValue = beforeFirst(spec, observation, lease) {
                val result = updates.receiveCatching()
                if (result.isClosed) {
                    throw result.exceptionOrNull() ?: BusinessRejected(BusinessErrorCode.UNAVAILABLE)
                }
                result // A current snapshot can legitimately be a nullable value.
            }
            pendingFirst = frame(firstValue.getOrThrow())
        }
        if (observation.remaining(spec.wait) == Duration.ZERO) throw BusinessRejected(BusinessErrorCode.DEADLINE_EXCEEDED)
        lease.ensureActive()
        response.header("X-Accel-Buffering", "no")
        observation.observeTransport(this@writeBusinessStream, coroutineContext.job)
        val content = object : OutgoingContent.WriteChannelContent() {
            override val contentType: ContentType = ContentType.parse(BusinessSseContentType)
            override val status: HttpStatusCode = HttpStatusCode.OK

            override suspend fun writeTo(channel: ByteWriteChannel) {
                observation.sseHandshake()
                var first = true
                suspend fun write(bytes: ByteArray, businessFrame: Boolean = true) {
                    try {
                        lease.whileValid { channel.writeFrame(bytes, timing.write, lease::ensureActive) }
                    } catch (failure: BusinessSubscriptionStopped) {
                        // If a frame was interrupted, don't append an error to its partial bytes.
                        throw BusinessInterruptedFrame(failure)
                    } catch (failure: IOException) {
                        if (failure is BusinessSlowWriter) throw failure
                        throw BusinessFrameWriteFailure(failure)
                    }
                    if (first) {
                        first = false
                        lease.firstFrameWritten()
                    }
                    if (businessFrame) observation.firstFrame()
                }
                try {
                    val initial = pendingFirst
                    pendingFirst = null
                    if (spec.awaitsFirstSnapshot()) {
                        val requiredFirst = checkNotNull(initial) {
                            "Route ${spec.id} requires a validated first business frame before HTTP 200 or keepalive."
                        }
                        requiredFirst.use { write(it.bytes, businessFrame = true) }
                    } else if (initial != null) {
                        initial.use { write(it.bytes, businessFrame = true) }
                    } else {
                        write(keepaliveBytes, businessFrame = false)
                    }
                    while (true) {
                        val next = next(lease, updates, minOf(timing.keepalive, idle))
                        if (next == null) {
                            if (timing.keepalive >= idle) {
                                throw BusinessRejected(BusinessErrorCode.DEADLINE_EXCEEDED, message = "Stream idle for $idle.")
                            }
                            write(keepaliveBytes, businessFrame = false)
                        } else if (next.isClosed) {
                            next.exceptionOrNull()?.let { throw it }
                            observation.finish(BusinessOutcome.Eof, 200)
                            break
                        } else {
                            frame(next.getOrThrow()).use { write(it.bytes) }
                        }
                    }
                } catch (failure: BusinessInterruptedFrame) {
                    observation.observeWriteFailure(failure)
                    observation.error(failure.stopped, 200)
                    channel.cancel(failure)
                    abortBusinessTransport(failure)
                } catch (failure: BusinessSlowWriter) {
                    observation.observeWriteFailure(failure)
                    observation.finish(BusinessOutcome.SlowWriter, 200, BusinessErrorCode.DEADLINE_EXCEEDED, BusinessSseLimitReason.SlowWriter)
                    channel.cancel(failure)
                    abortBusinessTransport(failure)
                } catch (failure: CancellationException) {
                    observation.isWriteInterrupted(this@writeBusinessStream, failure)
                    channel.cancel(failure)
                    throw failure
                } catch (failure: BusinessFrameWriteFailure) {
                    observation.observeWriteFailure(failure)
                    observation.finish(BusinessOutcome.Cancelled, 200)
                    channel.cancel(failure)
                    abortBusinessTransport(failure)
                } catch (failure: Exception) {
                    // Known read/authorization error between complete frames; no second HTTP response.
                    writeTerminalErrorFrame(spec, observation, subscriptions, timing, channel, failure)
                }
            }
        }
        observation.respond(this@writeBusinessStream, bytes = null) { respond(content) }
    } finally {
        pendingFirst?.close()
        reader.cancel()
        updates.cancel()
    }
    }
}

private sealed interface WriteWaitOutcome<out R> {
    data class Value<R>(val value: R) : WriteWaitOutcome<R>
    data class Failure(val failure: Exception) : WriteWaitOutcome<Nothing>
}

private sealed interface WriteWaitSignal<out R> {
    data class Completed<R>(val outcome: WriteWaitOutcome<R>) : WriteWaitSignal<R>
    data object Keepalive : WriteWaitSignal<Nothing>
    data object Draining : WriteWaitSignal<Nothing>
    data class LeaseEnded(val stopped: BusinessSubscriptionStopped) : WriteWaitSignal<Nothing>
}

/**
 * Single-result `POST + Snapshot + NeverReplay` write-wait over the existing SSE single-writer
 * frame envelope. Admits the command nonce once before the unique cold collection executes work,
 * allows keepalives before the single terminal value or error frame, and honors the drain gate so
 * already-ready or in-flight terminal frames can finish within [BusinessIoTiming.write] while
 * unready waits cancel and complete cleanup before remaining subscriptions stop.
 */
internal suspend fun <P, B, R> RoutingCall.writeBusinessWriteWait(
    spec: BusinessHttpRoute<P, B, R>,
    observation: BusinessObservation,
    subscriptions: CloudBusinessSubscriptions,
    lease: CloudBusinessSubscriptions.Lease,
    timing: BusinessIoTiming,
    admit: suspend () -> Unit,
    execute: suspend () -> R,
) = withClientDisconnectCancellation {
    require(spec.isWriteWait) { "Expected POST + Snapshot + NeverReplay write-wait route: ${spec.id}" }
    coroutineScope {
        val event = checkNotNull(spec.response.event)
        val idle = checkNotNull(spec.budget.streamIdleTimeout)
        fun frame(value: R): BusinessFrame = try {
            subscriptions.encodeFrame(BusinessSse.frame(event, spec.responseSerializer, value), spec.budget.responseBytes)
        } catch (failure: BusinessRejected) {
            // The write already returned a value; framing or frame-pool exhaustion cannot prove NotApplied.
            if (failure.effect == null) {
                throw BusinessRejected(
                    code = failure.code,
                    effect = BusinessEffect.Unknown,
                    sseLimit = failure.sseLimit,
                    message = failure.message,
                    cause = failure.cause,
                    details = failure.details,
                    retryAfterSeconds = failure.retryAfterSeconds,
                )
            }
            throw failure
        }

        beforeFirst(spec, observation, lease) {
            if (lease.isDraining) throw BusinessSubscriptionStopped(BusinessSubscriptionEnd.Stopping)
            admit()
        }
        if (observation.remaining(spec.wait) == Duration.ZERO) {
            throw BusinessRejected(BusinessErrorCode.DEADLINE_EXCEEDED, BusinessEffect.NotApplied)
        }
        lease.ensureActive()
        if (lease.isDraining) throw BackendStopping().beforeOperation()
        if (peerClosed()) throw CancellationException("Client disconnected")

        val streamScope = this
        val source = flow { emit(execute()) }
        val outcome = CompletableDeferred<WriteWaitOutcome<R>>()
        val collected = AtomicBoolean(false)
        var reader: Job? = null

        response.header("X-Accel-Buffering", "no")
        observation.observeTransport(this@writeBusinessWriteWait, coroutineContext.job)
        val content = object : OutgoingContent.WriteChannelContent() {
            override val contentType: ContentType = ContentType.parse(BusinessSseContentType)
            override val status: HttpStatusCode = HttpStatusCode.OK

            override suspend fun writeTo(channel: ByteWriteChannel) {
                observation.sseHandshake()
                var first = true
                suspend fun write(bytes: ByteArray, businessFrame: Boolean = true) {
                    try {
                        lease.whileValid { channel.writeFrame(bytes, timing.write, lease::ensureActive) }
                    } catch (failure: BusinessSubscriptionStopped) {
                        // If a frame was interrupted, don't append an error to its partial bytes.
                        throw BusinessInterruptedFrame(failure)
                    } catch (failure: IOException) {
                        if (failure is BusinessSlowWriter) throw failure
                        throw BusinessFrameWriteFailure(failure)
                    }
                    if (first) {
                        first = false
                        lease.firstFrameWritten()
                    }
                    if (businessFrame) observation.firstFrame()
                }
                try {
                    // Commit HTTP 200 with a keepalive first; keepalive and 200 never prove the write succeeded.
                    write(keepaliveBytes, businessFrame = false)
                    lease.ensureActive()
                    if (lease.isDraining) throw BackendStopping().beforeOperation()
                    check(collected.compareAndSet(false, true)) {
                        "Write-wait route ${spec.id} attempted to collect more than once."
                    }
                    val activeReader = streamScope.launch {
                        try {
                            var emitted = false
                            lease.whileValid {
                                source.collect { value ->
                                    check(!emitted) { "Write-wait route ${spec.id} emitted more than one result." }
                                    emitted = true
                                    outcome.complete(WriteWaitOutcome.Value(value))
                                }
                            }
                            if (!emitted) {
                                outcome.complete(
                                    WriteWaitOutcome.Failure(
                                        BusinessRejected(
                                            BusinessErrorCode.INTERNAL,
                                            BusinessEffect.Unknown,
                                            message = "Write-wait ${spec.id} completed without a terminal result.",
                                        ),
                                    ),
                                )
                            }
                        } catch (failure: CancellationException) {
                            if (isActive) {
                                outcome.complete(
                                    WriteWaitOutcome.Failure(
                                        BusinessRejected(
                                            BusinessErrorCode.INTERNAL,
                                            BusinessEffect.Unknown,
                                            message = "Write-wait ${spec.id} was cancelled before delivering a result.",
                                            cause = failure,
                                        ),
                                    ),
                                )
                            }
                            throw failure
                        } catch (failure: Exception) {
                            outcome.complete(WriteWaitOutcome.Failure(failure))
                        }
                    }
                    reader = activeReader

                    while (true) {
                        when (val signal = nextWriteWait(lease, outcome, minOf(timing.keepalive, idle))) {
                            is WriteWaitSignal.LeaseEnded -> {
                                activeReader.cancel()
                                throw signal.stopped
                            }
                            is WriteWaitSignal.Completed -> when (val ready = signal.outcome) {
                                is WriteWaitOutcome.Value -> {
                                    lease.ensureActive()
                                    frame(ready.value).use { write(it.bytes) }
                                    break
                                }
                                is WriteWaitOutcome.Failure -> throw ready.failure
                            }
                            WriteWaitSignal.Draining -> {
                                activeReader.cancel()
                                lease.whileValid { activeReader.join() }
                                lease.ensureActive()
                                if (outcome.isCompleted) {
                                    when (val ready = outcome.await()) {
                                        is WriteWaitOutcome.Value -> {
                                            frame(ready.value).use { write(it.bytes) }
                                            break
                                        }
                                        is WriteWaitOutcome.Failure -> throw ready.failure
                                    }
                                }
                                throw BusinessSubscriptionStopped(BusinessSubscriptionEnd.Stopping)
                            }
                            WriteWaitSignal.Keepalive -> {
                                if (timing.keepalive >= idle) {
                                    throw BusinessRejected(
                                        BusinessErrorCode.DEADLINE_EXCEEDED,
                                        BusinessEffect.Unknown,
                                        message = "Stream idle for $idle.",
                                    )
                                }
                                write(keepaliveBytes, businessFrame = false)
                            }
                        }
                    }
                } catch (failure: BusinessInterruptedFrame) {
                    observation.observeWriteFailure(failure)
                    observation.error(failure.stopped, 200)
                    channel.cancel(failure)
                    abortBusinessTransport(failure)
                } catch (failure: BusinessSlowWriter) {
                    observation.observeWriteFailure(failure)
                    observation.finish(BusinessOutcome.SlowWriter, 200, BusinessErrorCode.DEADLINE_EXCEEDED, BusinessSseLimitReason.SlowWriter)
                    channel.cancel(failure)
                    abortBusinessTransport(failure)
                } catch (failure: CancellationException) {
                    observation.isWriteInterrupted(this@writeBusinessWriteWait, failure)
                    channel.cancel(failure)
                    throw failure
                } catch (failure: BusinessFrameWriteFailure) {
                    observation.observeWriteFailure(failure)
                    observation.finish(BusinessOutcome.Cancelled, 200)
                    channel.cancel(failure)
                    abortBusinessTransport(failure)
                } catch (failure: Exception) {
                    writeTerminalErrorFrame(spec, observation, subscriptions, timing, channel, failure)
                }
            }
        }
        try {
            observation.respond(this@writeBusinessWriteWait, bytes = null) { respond(content) }
        } finally {
            reader?.cancel()
        }
    }
}

private fun <P> RoutingCall.resolveExpectedAgentStateTargetId(
    spec: BusinessHttpRoute<P, *, *>,
    typedParameters: P?,
): AgentId? {
    if (spec != StatelessAgentRoutes.agentState) return null
    val fromTyped = (typedParameters as? BusinessParameters.Agent)?.agentId
    val rawPathId = parameters["agentId"]
    val fromPath = rawPathId?.toIntOrNull()?.takeIf { it >= 0 }?.let(::AgentId)
    if (fromTyped != null && fromPath != null && fromTyped != fromPath) {
        rejectBusiness(
            BusinessErrorCode.INVALID_REQUEST,
            message = "A72 target agentId parameter mismatch ($fromTyped vs $fromPath).",
        )
    }
    return fromTyped ?: fromPath
}

private suspend fun RoutingCall.writeTerminalErrorFrame(
    spec: BusinessHttpRoute<*, *, *>,
    observation: BusinessObservation,
    subscriptions: CloudBusinessSubscriptions,
    timing: BusinessIoTiming,
    channel: ByteWriteChannel,
    failure: Exception,
) {
    val error = observation.classifyBusinessFailure(failure)
    val stale = isStaleStreamingCursor(spec.id, error.code)
    if (!stale) observation.finishFailure(failure, error, 200)
    val writeFailure = try {
        val terminal = BusinessSse.frame(BusinessSseEvent.Error, BusinessError.serializer(), error)
        subscriptions.encodeFrame(terminal, spec.budget.responseBytes).use {
            channel.writeFrame(it.bytes, timing.write)
        }
        null
    } catch (cancelled: CancellationException) {
        observation.isWriteInterrupted(this, cancelled)
        cancelled
    } catch (cause: Exception) {
        observation.observeWriteFailure(cause)
        when (cause) {
            is BusinessSlowWriter -> observation.terminalWriteLimited(BusinessSseLimitReason.SlowWriter)
            is BusinessRejected -> cause.sseLimit?.let(observation::terminalWriteLimited)
        }
        cause
    }
    if (stale) observation.finishStaleCursor(this, failure, error, writeFailure)
    if (writeFailure != null) {
        channel.cancel(writeFailure)
        if (writeFailure is CancellationException) throw writeFailure
        abortBusinessTransport(writeFailure)
    }
}

internal class BusinessFrame(val bytes: ByteArray, private val quota: AutoCloseable) : AutoCloseable by quota

internal fun CloudBusinessSubscriptions.encodeFrame(text: String, maxBytes: Int): BusinessFrame {
    val size = BusinessUtf8.byteCount(text)
    if (size > maxBytes.toUInt()) {
        throw BusinessRejected(BusinessErrorCode.RESPONSE_LIMIT, message = "SSE frame of $size bytes exceeds $maxBytes bytes.")
    }
    val quota = reserveFrame(size.toInt())
    return try {
        BusinessFrame(text.encodeToByteArray(), quota)
    } catch (failure: Throwable) {
        quota.close()
        throw failure
    }
}

private suspend fun <T> beforeFirst(
    spec: BusinessHttpRoute<*, *, *>,
    observation: BusinessObservation,
    lease: CloudBusinessSubscriptions.Lease,
    block: suspend () -> T,
): T = withTimeoutOrNull(observation.remaining(spec.wait)) { lease.whileValid(block) }
    ?: throw BusinessRejected(BusinessErrorCode.DEADLINE_EXCEEDED)

@OptIn(ExperimentalCoroutinesApi::class)
private suspend fun <R> next(lease: CloudBusinessSubscriptions.Lease, updates: Channel<R>, wait: Duration) =
    select {
        lease.ended.onAwait { throw it }
        updates.onReceiveCatching { it }
        onTimeout(wait.inWholeMilliseconds) { null }
    }

@OptIn(ExperimentalCoroutinesApi::class)
private suspend fun <R> nextWriteWait(
    lease: CloudBusinessSubscriptions.Lease,
    outcome: CompletableDeferred<WriteWaitOutcome<R>>,
    wait: Duration,
): WriteWaitSignal<R> = select {
    lease.ended.onAwait { WriteWaitSignal.LeaseEnded(it) }
    outcome.onAwait { WriteWaitSignal.Completed(it) }
    lease.draining.onAwait { WriteWaitSignal.Draining }
    onTimeout(wait.inWholeMilliseconds) { WriteWaitSignal.Keepalive }
}

internal suspend fun ByteWriteChannel.writeFrame(bytes: ByteArray, wait: Duration, beforeChunk: suspend () -> Unit = {}) {
    val maxFrameWait = wait * 4
    val written = withTimeoutOrNull(maxFrameWait) {
        writeBusinessBytes(bytes) { write ->
            withTimeoutOrNull(wait) {
                beforeChunk()
                write()
                true
            } ?: throw BusinessSlowWriter(wait)
        }
        true
    }
    if (written != true) throw BusinessSlowWriter(maxFrameWait)
}

internal class BusinessSlowWriter(wait: Duration) : IOException("SSE socket write exceeded $wait.")
internal class BusinessInterruptedFrame(val stopped: BusinessSubscriptionStopped) : IOException("SSE frame interrupted.", stopped)
internal class BusinessFrameWriteFailure(cause: Throwable) : IOException("SSE frame write failed.", cause)
