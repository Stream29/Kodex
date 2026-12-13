package io.github.stream29.kodex.rpc.client.http

import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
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
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlinx.serialization.json.JsonElement
import kotlin.concurrent.Volatile
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

private const val MaxOrderedSubQueueSize: Int = 256
private val ReconnectCoalesceWindow: Duration = 15.milliseconds

public actual suspend fun <R> withMultiplexedBusinessHttpClient(
    protocolVersion: String,
    transport: BusinessHttpTransport,
    block: suspend CoroutineScope.(BusinessHttpClient) -> R,
): R = withMultiplexedBusinessHttpClient(protocolVersion, transport, TimeSource.Monotonic, block)

internal suspend fun <R> withMultiplexedBusinessHttpClient(
    protocolVersion: String,
    transport: BusinessHttpTransport,
    timeSource: TimeSource,
    block: suspend CoroutineScope.(BusinessHttpClient) -> R,
): R = coroutineScope {
    val controller = ClientSubscriptionMultiplexer(this, protocolVersion, transport, timeSource)
    val client = HttpBusinessClient(protocolVersion, transport, controller)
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
    response == BusinessHttpResponse.Snapshot && recovery == BusinessRecovery.RefreshSnapshot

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
    data object Healthy : MuxStep
    data object MissingFirstValue : MuxStep
    data class Done(val terminal: MuxTerminal) : MuxStep
    data class Wait(val deadline: TimeMark?) : MuxStep
}

private class ActiveClientSub(
    val subId: Long,
    val requestId: String,
    val target: BusinessSubscriptionTarget,
    val conflatable: Boolean,
    val text: Boolean,
    val firstWait: Duration?,
    val domainErrors: Set<BusinessErrorCode>,
) {
    val wake: Channel<Unit> = Channel(Channel.CONFLATED)
    var latestConflated: MuxPayload.Snapshot? = null
    val orderedQueue: ArrayDeque<MuxPayload> = ArrayDeque()
    var receivedFirstValue: Boolean = false
    var firstDeadline: TimeMark? = null
    var firstLimit: TimeMark? = null
    var acceptedAt: TimeMark? = null
    var healthPending: Boolean = false
    var terminal: MuxTerminal? = null
    var closed: Boolean = false

    fun toItem(): BusinessSubscriptionItem = BusinessSubscriptionItem(subId, requestId, target)

    fun closeWake() {
        closed = true
        wake.close()
    }
}

// Only the runner uses this job as a parent for the physical read and its G83 updater.
// The mutex protects generation ownership and the frame-dispatch bookkeeping.
private class StreamGeneration {
    lateinit var job: Job
    val sent = HashSet<Long>()
    val healthCandidates = LinkedHashMap<Long, TimeMark>()
    var businessFrameStartedAt: TimeMark? = null
}

private class StreamResetSignal(cause: Throwable) :
    Exception("Multiplexed stream reset after subscription update failed: ${cause.message}", cause)
internal class ClientSubscriptionMultiplexer(
    parentScope: CoroutineScope,
    private val protocolVersion: String,
    private val transport: BusinessHttpTransport,
    private val timeSource: TimeSource = TimeSource.Monotonic,
) {
    private val ownerJob = SupervisorJob(parentScope.coroutineContext[Job])
    private val muxScope = CoroutineScope(parentScope.coroutineContext + ownerJob)
    private val controlClient = HttpBusinessClient(protocolVersion, transport)
    private val mutex = Mutex()
    private val wakeup = Channel<Unit>(Channel.CONFLATED)

    private val subs = LinkedHashMap<Long, ActiveClientSub>()
    private val pendingSubscribe = LinkedHashMap<Long, BusinessSubscriptionItem>()
    private val pendingUnsubscribe = LinkedHashSet<Long>()
    private var generation: StreamGeneration? = null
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
        val finite = route.recovery == BusinessRecovery.FiniteStream
        val firstWait = if (!finite && route.response != BusinessHttpResponse.Text) {
            route.wait + BusinessHttpClientDeadlineGrace
        } else null
        val sub = mutex.withLock {
            if (closed) throw CancellationException("Multiplexer closed")
            if (subs.size >= BusinessSubscriptionMaxPerStream) return false
            val id = ++nextSubId
            val created = ActiveClientSub(
                subId = id,
                requestId = requestId,
                target = target,
                conflatable = route.isConflatableStream(),
                text = route.response == BusinessHttpResponse.Text,
                firstWait = firstWait,
                domainErrors = route.domainErrors,
            )
            subs[id] = created
            pendingSubscribe[id] = created.toItem()
            created
        }
        runnerJob.start()
        wakeup.trySend(Unit)

        var ready = firstWait == null

        try {
            while (true) {
                val step = mutex.withLock { pollNextLocked(sub, ready) }
                when (step) {
                    is MuxStep.Wait -> {
                        val deadline = step.deadline
                        if (deadline == null) sub.wake.receiveCatching()
                        // A chunk or receipt can move the deadline while this collector is asleep.
                        // Check the current deadline under the mutex, even when the old timer fires.
                        else withTimeoutOrNull(-deadline.elapsedNow()) {
                            sub.wake.receiveCatching()
                        }
                    }
                    MuxStep.Healthy -> healthy()
                    MuxStep.MissingFirstValue -> {
                        throw BusinessTransportUnavailable(
                            "Timed out waiting for multiplexed ${route.id} first value: ${prepared.method} ${prepared.target}; requestId=$requestId",
                        )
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
                        // A health latch may already be set. Consume it on this collector, after decoding
                        // its own first value, even if downstream delivery subsequently suspends.
                        if (mutex.withLock { takeHealthLocked(sub) }) healthy()
                        if (!onValue(decoded)) return true
                    }
                    is MuxStep.Done -> {
                        when (val term = step.terminal) {
                            MuxTerminal.Eof -> {
                                if (!finite && route != GlobalBusinessRoutes.getAcpClientAccountUsageFlow) {
                                    throw BusinessTransportUnavailable("Multiplexed stream closed unexpectedly (EOF)")
                                }
                                return true
                            }
                            is MuxTerminal.SubError -> throw validateSubError(sub, term.error)
                            is MuxTerminal.StreamRejected -> throw term.rejected
                            is MuxTerminal.TransportLost -> throw BusinessTransportUnavailable(term.reason, term.cause)
                        }
                    }
                }
            }
        } finally {
            withContext(NonCancellable) {
                val needWake = mutex.withLock {
                    sub.closeWake()
                    if (subs.remove(sub.subId) == null) return@withLock false
                    pendingSubscribe.remove(sub.subId)
                    generation?.healthCandidates?.remove(sub.subId)
                    if (closeGenerationIfEmptyLocked()) return@withLock false
                    sub.subId in generation?.sent.orEmpty() && pendingUnsubscribe.add(sub.subId)
                }
                if (needWake) wakeup.trySend(Unit)
            }
        }
    }

    private fun takeHealthLocked(sub: ActiveClientSub): Boolean {
        if (!sub.healthPending) return false
        sub.healthPending = false
        return true
    }

    private fun pollNextLocked(sub: ActiveClientSub, ready: Boolean): MuxStep {
        if (ready && takeHealthLocked(sub)) return MuxStep.Healthy
        val deadline = if (ready || sub.receivedFirstValue) null else firstDeadlineLocked(sub)
        if (sub.terminal == null && deadline?.hasPassedNow() == true) {
            return MuxStep.MissingFirstValue
        }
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
        if (sub.closed) return MuxStep.Done(MuxTerminal.TransportLost("Multiplexed subscription closed"))
        return MuxStep.Wait(deadline)
    }

    private fun firstDeadlineLocked(sub: ActiveClientSub): TimeMark? {
        val deadline = sub.firstDeadline ?: return null
        val started = generation?.businessFrameStartedAt ?: return deadline
        // Wait for a partially received business frame, but never extend past the hard cap.
        return if (started.elapsedNow() >= deadline.elapsedNow()) sub.firstLimit else deadline
    }

    private fun validateSubError(
        sub: ActiveClientSub,
        error: BusinessError,
    ): RejectedReply {
        val label = "multiplexed subscription ${sub.subId}"
        if (error.requestId != sub.requestId) {
            invalidReply("Inconsistent $label error: error request ID did not match this subscription")
        }
        if (error.code !in CommonErrors && error.code !in sub.domainErrors) {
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
            val session = mutex.withLock {
                if (closed) return
                if (subs.isEmpty()) return@withLock null
                val initialItems = subs.values.map { it.toItem() }
                pendingSubscribe.clear()
                pendingUnsubscribe.clear()
                StreamGeneration().also { current ->
                    current.sent.addAll(initialItems.map { it.subId })
                    current.job = muxScope.launch(start = CoroutineStart.LAZY) {
                        runGeneration(current, initialItems)
                    }
                    generation = current
                }
            } ?: continue

            session.job.join()
        }
    }

    private fun closeGenerationIfEmptyLocked(): Boolean {
        if (subs.isNotEmpty()) return false
        val old = generation
        generation = null
        pendingUnsubscribe.clear()
        // There is nothing left to update: closing G82 removes the server session.
        // In particular this must cancel a pending Opened or G83 receipt, not wait for it.
        old?.job?.cancel()
        return true
    }

    private suspend fun runGeneration(current: StreamGeneration, initialItems: List<BusinessSubscriptionItem>) {
        try {
            runSingleStreamSession(current, initialItems)
        } catch (cancelled: CancellationException) {
            // An intentional generation/owner cancellation has already detached the generation.
            // A transport child can also throw CancellationException without cancelling this job.
            currentCoroutineContext().ensureActive()
            notifyAllSubsAndClear(current, MuxTerminal.TransportLost("Multiplexed transport cancelled", cancelled))
        } catch (rejected: RejectedReply) {
            notifyAllSubsAndClear(current, MuxTerminal.StreamRejected(rejected))
        } catch (failure: Throwable) {
            notifyAllSubsAndClear(current, MuxTerminal.TransportLost(
                failure.message ?: "Multiplexed stream lost (${failure::class.simpleName})", failure,
            ))
        }
    }

    private suspend fun notifyAllSubsAndClear(current: StreamGeneration, terminal: MuxTerminal) {
        mutex.withLock {
            if (current !== generation) return
            generation = null
            sharedReconnectJitter = Random.nextDouble(0.8, 1.2)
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

    private suspend fun runSingleStreamSession(current: StreamGeneration, initialItems: List<BusinessSubscriptionItem>) {
        val openRoute = GlobalBusinessRoutes.openSubscriptionStream
        val request = prepare(protocolVersion, openRoute, Unit, OpenSubscriptionStreamRequest(initialItems)).request()
        withReplyContext(openRoute.id, request) { readStreamSession(current, initialItems, openRoute, request) }
    }

    private suspend fun readStreamSession(
        current: StreamGeneration,
        initialItems: List<BusinessSubscriptionItem>,
        openRoute: BusinessHttpRoute<Unit, OpenSubscriptionStreamRequest, SubscriptionStreamFrame>,
        request: BusinessHttpRequest,
    ) = coroutineScope {
        val first = timeSource.markNow()
        val firstBudget = openRoute.wait + BusinessHttpClientDeadlineGrace
        val idle = checkNotNull(openRoute.budget.streamIdleTimeout)

        var acquired: BusinessHttpReply? = null
        try {
            // Release even if cancellation or a timeout wins the race returning the reply.
            val reply = timed(firstBudget, "opening multiplexed stream") {
                transport.open(this, request).also { acquired = it }
            }
            timed(firstBudget - first.elapsedNow(), "validating multiplexed stream response") {
                reply.requireSuccess(openRoute, request)
            }
            val reader = SseReader(reply, timeSource)
            val streamRef = awaitOpenedFrame(openRoute, request, reply, reader, firstBudget - first.elapsedNow())

            mutex.withLock {
                if (current !== generation) return@coroutineScope
                acceptSubscriptionsLocked(current, initialItems.map { it.subId })
            }
            var revision = 0L

            val updater = launch {
                while (isActive) {
                    val (toSub, toUnsub) = mutex.withLock {
                        if (current !== generation) return@launch
                        val unsub = pendingUnsubscribe.filter { it in current.sent }
                        pendingUnsubscribe.clear()
                        val sub = pendingSubscribe.values.toList()
                        pendingSubscribe.clear()
                        unsub.forEach { current.sent.remove(it) }
                        sub.forEach { current.sent.add(it.subId) }
                        sub to unsub
                    }
                    if (toSub.isEmpty() && toUnsub.isEmpty()) {
                        if (wakeup.receiveCatching().isClosed) return@launch
                        yield()
                        continue
                    }
                    val rev = ++revision
                    try {
                        val update = UpdateSubscriptionStreamRequest(revision = rev, subscribe = toSub, unsubscribe = toUnsub)
                        suspend fun sendUpdate() = controlClient.unaryOnce(
                            GlobalBusinessRoutes.updateSubscriptionStream, BusinessParameters.SubscriptionStream(streamRef), update,
                        )
                        try {
                            sendUpdate()
                        } catch (failure: BusinessCallException) {
                            if (!failure.isTemporaryUpdateFailure()) throw failure
                            delay((500 * Random.nextDouble(0.8, 1.2)).toLong())
                            try {
                                sendUpdate()
                            } catch (retry: Exception) {
                                retry.addSuppressed(failure)
                                throw retry
                            }
                        }
                        mutex.withLock {
                            if (current !== generation) return@launch
                            acceptSubscriptionsLocked(current, toSub.map { it.subId })
                        }
                    } catch (cancelled: CancellationException) {
                        currentCoroutineContext().ensureActive()
                        throw StreamResetSignal(cancelled)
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

            try {
                while (true) {
                    val rawFrame = checkNotNull(reader.frame(openRoute.budget.responseBytes, idle, allowEof = false) {
                        mutex.withLock { current.businessFrameStartedAt = timeSource.markNow() }
                    })
                    val decoded = decodeReply("multiplexed SSE frame (HTTP ${reply.status})") {
                        BusinessSse.decodeFrame(rawFrame, BusinessSseEvent.Snapshot, SubscriptionStreamFrame.serializer())
                    }
                    when (decoded) {
                        null -> mutex.withLock {
                            current.businessFrameStartedAt = null
                            recordActivityLocked(current)
                        }
                        is BusinessSseFrame.Error -> throw reportedError(openRoute, request, reply, decoded.error, committed = true)
                        is BusinessSseFrame.Value -> dispatchPacket(current, decoded.value)
                    }
                }
            } finally {
                updater.cancel()
            }
        } finally {
            acquired?.close()
        }
    }

    private suspend fun awaitOpenedFrame(
        openRoute: BusinessHttpRoute<Unit, OpenSubscriptionStreamRequest, SubscriptionStreamFrame>,
        request: BusinessHttpRequest,
        reply: BusinessHttpReply,
        reader: SseReader,
        budget: Duration,
    ): SubscriptionStreamRef {
        val deadline = timeSource.markNow() + budget
        while (true) {
            val rawFrame = checkNotNull(
                reader.frame(openRoute.budget.responseBytes, -deadline.elapsedNow(), allowEof = false),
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

    private fun acceptSubscriptionsLocked(current: StreamGeneration, subIds: Iterable<Long>) {
        val accepted = timeSource.markNow()
        for (id in subIds) {
            val sub = subs[id] ?: continue
            current.healthCandidates[id] = accepted + BusinessSseKeepaliveInterval
            val wait = sub.firstWait ?: continue
            if (!sub.receivedFirstValue) {
                sub.acceptedAt = accepted
                sub.firstDeadline = accepted + wait
                sub.firstLimit = accepted + wait * 3
                sub.wake.trySend(Unit)
            }
        }
    }

    private fun recordActivityLocked(current: StreamGeneration) {
        if (current !== generation) return
        // Registration order is deadline order. Steady-state activity is O(1) without
        // heartbeat broadcasts; each candidate gets at most one conflated health wakeup.
        val candidates = current.healthCandidates.iterator()
        while (candidates.hasNext()) {
            val (id, readyAt) = candidates.next()
            if (!readyAt.hasPassedNow()) break
            candidates.remove()
            val sub = subs[id] ?: continue
            sub.healthPending = true
            if (sub.firstWait == null || sub.receivedFirstValue) sub.wake.trySend(Unit)
        }
    }

    private suspend fun dispatchPacket(
        current: StreamGeneration,
        packet: SubscriptionStreamFrame,
    ) {
        var needWakeUpdater = false
        mutex.withLock {
            if (current !== generation) return
            val started = current.businessFrameStartedAt
            current.businessFrameStartedAt = null
            if (started != null) {
                val readElapsed = started.elapsedNow()
                for (waiting in subs.values) {
                    if (waiting.receivedFirstValue || waiting.terminal != null) continue
                    val deadline = waiting.firstDeadline ?: continue
                    val cap = checkNotNull(waiting.firstLimit)
                    // Never revive a deadline which had already elapsed before this frame started.
                    val credit = minOf(readElapsed, checkNotNull(waiting.acceptedAt).elapsedNow())
                    if (readElapsed >= deadline.elapsedNow() && credit > Duration.ZERO) {
                        waiting.firstDeadline = deadline + minOf(credit, deadline.elapsedNow() - cap.elapsedNow())
                    }
                    waiting.wake.trySend(Unit)
                }
            }
            val subId = when (packet) {
                is SubscriptionStreamFrame.Opened -> invalidReply("Received duplicate multiplexed Opened frame")
                is SubscriptionStreamFrame.Snapshot -> packet.subId
                is SubscriptionStreamFrame.Text -> packet.subId
                is SubscriptionStreamFrame.SubEof -> packet.subId
                is SubscriptionStreamFrame.SubError -> packet.subId
            }
            if (subId !in current.sent) return
            val sub = subs[subId]
            if (sub != null && ((packet is SubscriptionStreamFrame.Text && !sub.text) ||
                    (packet is SubscriptionStreamFrame.Snapshot && sub.text))
            ) {
                invalidReply("Received the wrong frame kind for multiplexed subscription $subId")
            }
            if (packet !is SubscriptionStreamFrame.SubError || (sub != null &&
                    packet.error.requestId == sub.requestId &&
                    (packet.error.code in CommonErrors || packet.error.code in sub.domainErrors))
            ) recordActivityLocked(current)

            when (packet) {
                is SubscriptionStreamFrame.Opened -> error("Opened already rejected")
                is SubscriptionStreamFrame.Snapshot -> {
                    if (sub != null) {
                        if (!sub.receivedFirstValue && sub.firstDeadline?.hasPassedNow() == true) return
                        sub.receivedFirstValue = true
                        if (sub.conflatable) {
                            sub.latestConflated = MuxPayload.Snapshot(packet.value)
                            sub.wake.trySend(Unit)
                        } else if (sub.orderedQueue.size >= MaxOrderedSubQueueSize) {
                            evictOverflowedLocked(current, sub)
                            needWakeUpdater = true
                        } else {
                            sub.orderedQueue.addLast(MuxPayload.Snapshot(packet.value))
                            sub.wake.trySend(Unit)
                        }
                    }
                }
                is SubscriptionStreamFrame.Text -> {
                    if (sub != null) {
                        if (sub.orderedQueue.size >= MaxOrderedSubQueueSize) {
                            evictOverflowedLocked(current, sub)
                            needWakeUpdater = true
                        } else {
                            sub.orderedQueue.addLast(MuxPayload.Text(packet.text))
                            sub.wake.trySend(Unit)
                        }
                    }
                }
                is SubscriptionStreamFrame.SubEof, is SubscriptionStreamFrame.SubError -> {
                    current.sent.remove(subId)
                    current.healthCandidates.remove(subId)
                    subs.remove(subId)
                    if (sub != null) {
                        sub.terminal = if (packet is SubscriptionStreamFrame.SubError) {
                            MuxTerminal.SubError(packet.error)
                        } else MuxTerminal.Eof
                        sub.closeWake()
                    }
                    closeGenerationIfEmptyLocked()
                }
            }
        }
        if (needWakeUpdater) wakeup.trySend(Unit)
    }

    private fun evictOverflowedLocked(current: StreamGeneration, sub: ActiveClientSub) {
        subs.remove(sub.subId)
        current.healthCandidates.remove(sub.subId)
        if (!closeGenerationIfEmptyLocked()) {
            pendingUnsubscribe.add(sub.subId)
        }
        sub.orderedQueue.clear()
        sub.terminal = MuxTerminal.TransportLost("Multiplexed subscription exceeded $MaxOrderedSubQueueSize queued frames")
        sub.wake.trySend(Unit)
        sub.closeWake()
    }
}

private fun BusinessCallException.isTemporaryUpdateFailure(): Boolean = when (reportedError?.code) {
    BusinessErrorCode.UNAVAILABLE, BusinessErrorCode.DEADLINE_EXCEEDED -> true
    null -> failure == BusinessCallFailure.Transient ||
        cause is BusinessTransportUnavailable && (failure == BusinessCallFailure.Unconfirmed || failure == BusinessCallFailure.NotSent)
    else -> false
}
