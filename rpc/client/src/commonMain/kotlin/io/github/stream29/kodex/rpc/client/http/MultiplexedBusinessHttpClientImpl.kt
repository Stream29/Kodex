package io.github.stream29.kodex.rpc.client.http

import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessError
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessHttpClientDeadlineGrace
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.backend.http.BusinessSse
import io.github.stream29.kodex.backend.http.BusinessSseEvent
import io.github.stream29.kodex.backend.http.BusinessSseFrame
import io.github.stream29.kodex.backend.http.BusinessSseKeepaliveInterval
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpResponse
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpRoute
import io.github.stream29.kodex.rpc.contract.http.BusinessParameters
import io.github.stream29.kodex.rpc.contract.http.BusinessRecovery
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes
import io.github.stream29.kodex.rpc.models.BusinessSubscriptionItem
import io.github.stream29.kodex.rpc.models.BusinessSubscriptionMaxPerStream
import io.github.stream29.kodex.rpc.models.BusinessSubscriptionTarget
import io.github.stream29.kodex.rpc.models.OpenSubscriptionStreamRequest
import io.github.stream29.kodex.rpc.models.SubscriptionStreamFrame
import io.github.stream29.kodex.rpc.models.SubscriptionStreamRef
import io.github.stream29.kodex.rpc.models.UpdateSubscriptionStreamRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlinx.serialization.json.JsonElement
import kotlin.concurrent.Volatile
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

private const val MaxOrderedSubQueueSize: Int = 256
private val ReconnectCoalesceWindow: Duration = 15.milliseconds

public actual suspend fun <R> withMultiplexedBusinessHttpClient(
    transport: BusinessHttpTransport,
    block: suspend CoroutineScope.(BusinessHttpClient) -> R,
): R = coroutineScope {
    val controller = ClientSubscriptionMultiplexer(this, transport)
    val client = HttpBusinessClient(transport, controller)
    try {
        coroutineScope {
            block(client)
        }
    } finally {
        withContext(NonCancellable) {
            controller.closeAndJoin()
        }
    }
}

internal fun BusinessHttpRoute<*, *, *>.isMultiplexableStream(): Boolean =
    response.event != null &&
        recovery != BusinessRecovery.SingleSnapshot &&
        this != GlobalBusinessRoutes.openSubscriptionStream

internal fun BusinessHttpRoute<*, *, *>.isConflatableStream(): Boolean =
    response == BusinessHttpResponse.Snapshot &&
        recovery == BusinessRecovery.RefreshSnapshot &&
        this != GlobalBusinessRoutes.followEnvironmentTerminalOutput

private sealed interface MuxPayload {
    data class Snapshot(val element: JsonElement) : MuxPayload
    data class Text(val text: String) : MuxPayload
}

private sealed interface MuxTerminal {
    data object Eof : MuxTerminal
    data class SubError(val error: BusinessError) : MuxTerminal
    data class StreamRejected(val rejected: RejectedReply) : MuxTerminal
    data class TransportLost(val reason: String, val cause: Throwable? = null) : MuxTerminal
}

private sealed interface MuxStep {
    data class Item(val payload: MuxPayload) : MuxStep
    data object Keepalive : MuxStep
    data class Done(val terminal: MuxTerminal) : MuxStep
    data object Wait : MuxStep
}

private class ActiveClientSub(
    val subId: Long,
    val requestId: String,
    val target: BusinessSubscriptionTarget,
    val conflatable: Boolean,
) {
    val wake: Channel<Unit> = Channel(Channel.CONFLATED)
    var latestConflated: MuxPayload.Snapshot? = null
    val orderedQueue: ArrayDeque<MuxPayload> = ArrayDeque()
    var keepalivePending: Boolean = false
    var terminal: MuxTerminal? = null
    var closed: Boolean = false

    fun toItem(): BusinessSubscriptionItem = BusinessSubscriptionItem(subId, requestId, target)

    fun closeWake() {
        closed = true
        wake.close()
    }
}

private class StreamResetSignal(cause: Throwable) :
    Exception("Multiplexed stream reset after subscription update failed: ${cause.message}", cause)
private class IdleStreamCloseSignal : Exception()

internal class ClientSubscriptionMultiplexer(
    parentScope: CoroutineScope,
    private val transport: BusinessHttpTransport,
) {
    private val ownerJob = SupervisorJob(parentScope.coroutineContext[Job])
    private val muxScope = CoroutineScope(parentScope.coroutineContext + ownerJob)
    private val controlClient = HttpBusinessClient(transport)
    private val mutex = Mutex()
    private val wakeup = Channel<Unit>(Channel.CONFLATED)

    private val subs = LinkedHashMap<Long, ActiveClientSub>()
    private val pendingSubscribe = LinkedHashMap<Long, BusinessSubscriptionItem>()
    private val pendingUnsubscribe = LinkedHashSet<Long>()
    private var nextSubId: Long = 0L
    private var closed: Boolean = false
    private var coalesceReconnect: Boolean = false

    @Volatile
    private var sharedReconnectJitter: Double = Random.nextDouble(0.8, 1.2)

    private val runnerJob: Job = muxScope.launch(start = CoroutineStart.LAZY) {
        runLoop()
    }

    fun reconnectJitter(): Double = sharedReconnectJitter

    suspend fun closeAndJoin() {
        mutex.withLock {
            if (!closed) {
                closed = true
                wakeup.close()
                for (sub in subs.values) {
                    sub.terminal = MuxTerminal.TransportLost("Multiplexer closed")
                    sub.wake.trySend(Unit)
                    sub.closeWake()
                }
                subs.clear()
                pendingSubscribe.clear()
                pendingUnsubscribe.clear()
            }
        }
        ownerJob.cancelAndJoin()
    }

    suspend fun <P, B, R> stream(
        route: BusinessHttpRoute<P, B, R>,
        prepared: PreparedRequest,
        requestId: String,
        healthy: () -> Unit,
        onValue: suspend (R) -> Boolean,
    ): Boolean {
        val target = BusinessSubscriptionTarget(
            routeId = route.id,
            path = prepared.pathParams,
            query = prepared.queryParams,
            body = prepared.body,
        )
        val sub = mutex.withLock {
            if (closed) throw CancellationException("Multiplexer closed")
            if (subs.size >= BusinessSubscriptionMaxPerStream) return false
            val id = ++nextSubId
            val created = ActiveClientSub(
                subId = id,
                requestId = requestId,
                target = target,
                conflatable = route.isConflatableStream(),
            )
            subs[id] = created
            pendingSubscribe[id] = created.toItem()
            created
        }
        runnerJob.start()
        wakeup.trySend(Unit)

        val first = TimeSource.Monotonic.markNow()
        val firstBudget = route.wait + BusinessHttpClientDeadlineGrace
        val idle = checkNotNull(route.budget.streamIdleTimeout)
        val finite = route.recovery == BusinessRecovery.FiniteStream
        var ready = finite || route.response == BusinessHttpResponse.Text
        var serverFinished = false

        try {
            while (true) {
                val step = mutex.withLock { pollNextLocked(sub) }
                when (step) {
                    MuxStep.Wait -> {
                        if (ready) {
                            // Physical G82 stream liveness (45s idle timeout, EOF, error, or update reset) is
                            // enforced by runSingleStreamSession, which wakes every active sub via notifyAllSubsAndClear.
                            sub.wake.receiveCatching()
                        } else {
                            val waitWindow = idle.coerceAtMost(firstBudget - first.elapsedNow())
                            timed(waitWindow, "waiting for multiplexed ${route.id} frame") { sub.wake.receiveCatching() }
                        }
                    }
                    MuxStep.Keepalive -> {
                        if (ready && first.elapsedNow() >= BusinessSseKeepaliveInterval) healthy()
                    }
                    is MuxStep.Item -> {
                        val decoded: R = if (route.response == BusinessHttpResponse.Text) {
                            val textPayload = step.payload as? MuxPayload.Text ?: invalidReply("Expected multiplexed text payload")
                            @Suppress("UNCHECKED_CAST")
                            textPayload.text as R
                        } else {
                            val snapPayload = step.payload as? MuxPayload.Snapshot ?: invalidReply("Expected multiplexed snapshot")
                            decodeReply("multiplexed snapshot for subscription ${sub.subId}") {
                                BusinessJson.decodeFromElement(route.responseSerializer, snapPayload.element)
                            }
                        }
                        ready = true
                        if (first.elapsedNow() >= BusinessSseKeepaliveInterval) healthy()
                        if (!onValue(decoded)) return true
                    }
                    is MuxStep.Done -> {
                        serverFinished = true
                        when (val term = step.terminal) {
                            MuxTerminal.Eof -> {
                                if (!finite) throw BusinessTransportUnavailable("Multiplexed stream closed unexpectedly (EOF)")
                                return true
                            }
                            is MuxTerminal.SubError -> throw validateSubError(route, sub, term.error)
                            is MuxTerminal.StreamRejected -> throw term.rejected
                            is MuxTerminal.TransportLost -> throw BusinessTransportUnavailable(term.reason, term.cause)
                        }
                    }
                }
            }
        } finally {
            withContext(NonCancellable) {
                val needWake = mutex.withLock {
                    subs.remove(sub.subId)
                    val wasPending = pendingSubscribe.remove(sub.subId) != null
                    sub.closeWake()
                    if (!wasPending && !serverFinished && !closed) {
                        pendingUnsubscribe.add(sub.subId)
                        true
                    } else {
                        subs.isEmpty() && !closed
                    }
                }
                if (needWake) wakeup.trySend(Unit)
            }
        }
    }

    private fun pollNextLocked(sub: ActiveClientSub): MuxStep {
        if (sub.conflatable) {
            val snap = sub.latestConflated
            if (snap != null) {
                sub.latestConflated = null
                return MuxStep.Item(snap)
            }
        } else if (sub.orderedQueue.isNotEmpty()) {
            return MuxStep.Item(sub.orderedQueue.removeFirst())
        }
        val term = sub.terminal
        if (term != null) return MuxStep.Done(term)
        if (sub.keepalivePending) {
            sub.keepalivePending = false
            return MuxStep.Keepalive
        }
        if (sub.closed) return MuxStep.Done(MuxTerminal.TransportLost("Multiplexed subscription closed"))
        return MuxStep.Wait
    }

    private fun validateSubError(
        route: BusinessHttpRoute<*, *, *>,
        sub: ActiveClientSub,
        error: BusinessError,
    ): RejectedReply {
        val label = "multiplexed subscription ${sub.subId}"
        if (error.requestId != sub.requestId) {
            invalidReply("Inconsistent $label error: error request ID did not match this subscription")
        }
        if (error.code !in CommonErrors && error.code !in route.domainErrors) {
            invalidReply("Inconsistent $label error: error code ${error.code} is not declared for this route")
        }
        return RejectedReply(
            error, transient = error.code == BusinessErrorCode.UNAVAILABLE,
            detail = "Terminal error for $label (SSE HTTP ${GlobalBusinessRoutes.openSubscriptionStream.successStatus})",
        )
    }

    private suspend fun runLoop() {
        while (currentCoroutineContext().isActive) {
            val (hasWork, waitReconnectWindow) = mutex.withLock {
                if (closed || subs.isEmpty()) {
                    false to false
                } else {
                    val waitWindow = coalesceReconnect
                    coalesceReconnect = false
                    true to waitWindow
                }
            }
            if (!hasWork) {
                if (wakeup.receiveCatching().isClosed) return
                continue
            }
            if (waitReconnectWindow) {
                delay(ReconnectCoalesceWindow)
            } else {
                yield()
            }
            val initialItems = mutex.withLock {
                if (closed) return
                if (subs.isEmpty()) emptyList() else {
                    val items = subs.values.map { it.toItem() }
                    pendingSubscribe.clear()
                    pendingUnsubscribe.clear()
                    items
                }
            }
            if (initialItems.isEmpty()) continue

            try {
                runSingleStreamSession(initialItems)
            } catch (_: IdleStreamCloseSignal) {
                continue
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (rejected: RejectedReply) {
                notifyAllSubsAndClear(MuxTerminal.StreamRejected(rejected))
            } catch (failure: Throwable) {
                notifyAllSubsAndClear(MuxTerminal.TransportLost(
                    failure.message ?: "Multiplexed stream lost (${failure::class.simpleName})", failure,
                ))
            }
        }
    }

    private suspend fun notifyAllSubsAndClear(terminal: MuxTerminal) {
        sharedReconnectJitter = Random.nextDouble(0.8, 1.2)
        mutex.withLock {
            coalesceReconnect = true
            for (sub in subs.values) {
                sub.terminal = terminal
                sub.wake.trySend(Unit)
                sub.closeWake()
            }
            subs.clear()
            pendingSubscribe.clear()
            pendingUnsubscribe.clear()
        }
    }

    private suspend fun runSingleStreamSession(initialItems: List<BusinessSubscriptionItem>) {
        val openRoute = GlobalBusinessRoutes.openSubscriptionStream
        val request = prepare(openRoute, Unit, OpenSubscriptionStreamRequest(initialItems)).request()
        withReplyContext(openRoute.id, request.requestId) { readStreamSession(openRoute, request, initialItems) }
    }

    private suspend fun readStreamSession(
        openRoute: BusinessHttpRoute<Unit, OpenSubscriptionStreamRequest, SubscriptionStreamFrame>,
        request: BusinessHttpRequest,
        initialItems: List<BusinessSubscriptionItem>,
    ) = coroutineScope {
        val first = TimeSource.Monotonic.markNow()
        val firstBudget = openRoute.wait + BusinessHttpClientDeadlineGrace
        val idle = checkNotNull(openRoute.budget.streamIdleTimeout)

        val reply = timed(firstBudget, "opening multiplexed stream") { transport.open(this, request) }
        reply.use {
            timed(firstBudget - first.elapsedNow(), "validating multiplexed stream response") {
                reply.requireSuccess(openRoute, request)
            }
            val reader = SseReader(reply)
            val streamRef = awaitOpenedFrame(openRoute, request, reply, reader, firstBudget - first.elapsedNow())

            val sentOnStream = HashSet<Long>(initialItems.map { it.subId })
            var revision = 0L

            val updater = launch {
                while (isActive) {
                    val (toSub, toUnsub, emptyNow) = mutex.withLock {
                        val activeIds = subs.keys
                        val unsub = pendingUnsubscribe.filter { it in sentOnStream }
                        pendingUnsubscribe.clear()
                        val sub = pendingSubscribe.values.filter { it.subId in activeIds }
                        pendingSubscribe.clear()
                        sentOnStream.removeAll(unsub.toSet())
                        sub.forEach { sentOnStream.add(it.subId) }
                        Triple(sub, unsub, subs.isEmpty() && unsub.isEmpty() && sub.isEmpty())
                    }
                    if (emptyNow) {
                        throw IdleStreamCloseSignal()
                    }
                    if (toSub.isEmpty() && toUnsub.isEmpty()) {
                        if (wakeup.receiveCatching().isClosed) return@launch
                        yield()
                        continue
                    }
                    val rev = ++revision
                    try {
                        controlClient.unary(
                            GlobalBusinessRoutes.updateSubscriptionStream,
                            BusinessParameters.SubscriptionStream(streamRef),
                            UpdateSubscriptionStreamRequest(revision = rev, subscribe = toSub, unsubscribe = toUnsub),
                        )
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (callFailure: BusinessCallException) {
                        val reported = callFailure.reportedError
                        if (reported != null &&
                            reported.code in setOf(BusinessErrorCode.UNAUTHENTICATED, BusinessErrorCode.FORBIDDEN, BusinessErrorCode.BUSY)
                        ) {
                            throw RejectedReply(
                                reported, transient = false, routeId = callFailure.routeId,
                                detail = "Multiplexed subscription update rejected at revision $rev", cause = callFailure,
                            )
                        }
                        throw StreamResetSignal(callFailure)
                    } catch (failure: Throwable) {
                        throw StreamResetSignal(failure)
                    }
                }
            }

            var lastLivenessBroadcast = TimeSource.Monotonic.markNow()
            try {
                while (true) {
                    val rawFrame = checkNotNull(reader.frame(openRoute.budget.responseBytes, idle, allowEof = false))
                    val decoded = decodeReply("multiplexed SSE frame (HTTP ${reply.status})") {
                        BusinessSse.decodeFrame(rawFrame, BusinessSseEvent.Snapshot, SubscriptionStreamFrame.serializer())
                    }
                    when (decoded) {
                        null -> {
                            lastLivenessBroadcast = TimeSource.Monotonic.markNow()
                            broadcastKeepalive()
                        }
                        is BusinessSseFrame.Error -> throw reportedError(openRoute, request, reply, decoded.error, committed = true)
                        is BusinessSseFrame.Value -> {
                            val broadcast = lastLivenessBroadcast.elapsedNow() >= BusinessSseKeepaliveInterval
                            if (broadcast) lastLivenessBroadcast = TimeSource.Monotonic.markNow()
                            dispatchPacket(decoded.value, sentOnStream, broadcastKeepalive = broadcast)
                        }
                    }
                }
            } finally {
                updater.cancel()
            }
        }
    }

    private suspend fun awaitOpenedFrame(
        openRoute: BusinessHttpRoute<Unit, OpenSubscriptionStreamRequest, SubscriptionStreamFrame>,
        request: BusinessHttpRequest,
        reply: BusinessHttpReply,
        reader: SseReader,
        budget: Duration,
    ): SubscriptionStreamRef {
        val deadline = TimeSource.Monotonic.markNow() + budget
        while (true) {
            val rawFrame = checkNotNull(
                reader.frame(openRoute.budget.responseBytes, deadline - TimeSource.Monotonic.markNow(), allowEof = false),
            )
            val decoded = decodeReply("multiplexed opening SSE frame (HTTP ${reply.status})") {
                BusinessSse.decodeFrame(rawFrame, BusinessSseEvent.Snapshot, SubscriptionStreamFrame.serializer())
            }
            when (decoded) {
                null -> continue
                is BusinessSseFrame.Error -> throw reportedError(openRoute, request, reply, decoded.error, committed = true)
                is BusinessSseFrame.Value -> {
                    val opened = decoded.value as? SubscriptionStreamFrame.Opened ?: invalidReply("Expected multiplexed Opened frame")
                    return opened.streamRef
                }
            }
        }
    }

    private suspend fun broadcastKeepalive() {
        mutex.withLock {
            for (sub in subs.values) {
                sub.keepalivePending = true
                sub.wake.trySend(Unit)
            }
        }
    }

    private suspend fun dispatchPacket(
        packet: SubscriptionStreamFrame,
        sentOnStream: MutableSet<Long>,
        broadcastKeepalive: Boolean = false,
    ) {
        var needWakeUpdater = false
        mutex.withLock {
            val dispatchedSubId: Long? = when (packet) {
                is SubscriptionStreamFrame.Opened -> invalidReply("Received duplicate multiplexed Opened frame")
                is SubscriptionStreamFrame.Snapshot -> {
                    val sub = subs[packet.subId]
                    if (sub != null) {
                        if (sub.conflatable) {
                            sub.latestConflated = MuxPayload.Snapshot(packet.value)
                            sub.wake.trySend(Unit)
                        } else if (sub.orderedQueue.size >= MaxOrderedSubQueueSize) {
                            evictOverflowedLocked(sub, sentOnStream)
                            needWakeUpdater = true
                        } else {
                            sub.orderedQueue.addLast(MuxPayload.Snapshot(packet.value))
                            sub.wake.trySend(Unit)
                        }
                    }
                    packet.subId
                }
                is SubscriptionStreamFrame.Text -> {
                    val sub = subs[packet.subId]
                    if (sub != null) {
                        if (sub.conflatable) invalidReply("Received text for a multiplexed snapshot subscription")
                        if (sub.orderedQueue.size >= MaxOrderedSubQueueSize) {
                            evictOverflowedLocked(sub, sentOnStream)
                            needWakeUpdater = true
                        } else {
                            sub.orderedQueue.addLast(MuxPayload.Text(packet.text))
                            sub.wake.trySend(Unit)
                        }
                    }
                    packet.subId
                }
                is SubscriptionStreamFrame.SubEof -> {
                    sentOnStream.remove(packet.subId)
                    val sub = subs.remove(packet.subId)
                    if (sub != null) {
                        sub.terminal = MuxTerminal.Eof
                        sub.wake.trySend(Unit)
                        sub.closeWake()
                    }
                    packet.subId
                }
                is SubscriptionStreamFrame.SubError -> {
                    sentOnStream.remove(packet.subId)
                    val sub = subs.remove(packet.subId)
                    if (sub != null) {
                        sub.terminal = MuxTerminal.SubError(packet.error)
                        sub.wake.trySend(Unit)
                        sub.closeWake()
                    }
                    packet.subId
                }
            }
            if (broadcastKeepalive) {
                for ((id, other) in subs) {
                    if (id != dispatchedSubId) {
                        other.keepalivePending = true
                        other.wake.trySend(Unit)
                    }
                }
            }
        }
        if (needWakeUpdater) wakeup.trySend(Unit)
    }

    private fun evictOverflowedLocked(sub: ActiveClientSub, sentOnStream: MutableSet<Long>) {
        subs.remove(sub.subId)
        if (sub.subId in sentOnStream) {
            pendingUnsubscribe.add(sub.subId)
        }
        sub.orderedQueue.clear()
        sub.terminal = MuxTerminal.TransportLost("Multiplexed subscription exceeded $MaxOrderedSubQueueSize queued frames")
        sub.wake.trySend(Unit)
        sub.closeWake()
    }
}
