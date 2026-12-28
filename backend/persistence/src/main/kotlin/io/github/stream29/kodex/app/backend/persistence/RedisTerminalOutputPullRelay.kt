package io.github.stream29.kodex.app.backend.persistence

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.ExecutionCallId
import io.github.stream29.kodex.env.protocol.MaxReplicaTerminalPullCalls
import io.github.stream29.kodex.env.protocol.MaxReplicaTerminalPullExecutions
import io.github.stream29.kodex.env.protocol.MaxTerminalOutputPullEncodedBytes
import io.github.stream29.kodex.env.protocol.TerminalOutputPullTimeoutMillis
import io.github.stream29.kodex.environment.host.EnvironmentChannel
import io.github.stream29.kodex.environment.host.EnvironmentOwner
import io.github.stream29.kodex.environment.host.LiveAgentSession
import io.github.stream29.kodex.environment.host.TerminalOutputPullRelayPort
import io.github.stream29.kodex.environment.host.TerminalOutputPullWireResult
import io.github.stream29.kodex.environment.host.findLiveTerminalPullSession
import io.github.stream29.kodex.environment.host.pullTerminalOutputLocal
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.currentUser
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
import io.lettuce.core.RedisChannelHandler
import io.lettuce.core.RedisConnectionStateAdapter
import io.lettuce.core.RedisFuture
import io.lettuce.core.api.StatefulConnection
import io.lettuce.core.api.StatefulRedisConnection
import io.lettuce.core.pubsub.RedisPubSubAdapter
import io.lettuce.core.pubsub.StatefulRedisPubSubConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.net.SocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

private val pullRelayLogger = KotlinLogging.logger {}
private const val MaxPullRelayMessageChars: Int = MaxTerminalOutputPullEncodedBytes + 64 * 1024
private const val PullRelayReconnectDelayMillis: Long = 500L
private const val PullRelayInboundBurstLimit: Int = 80
private const val PullRelayCancelInboundLimit: Int = PullRelayInboundBurstLimit + 1 + MaxReplicaTerminalPullExecutions
private const val PullRelayOwnerInboundCapacity: Int = PullRelayInboundBurstLimit + PullRelayCancelInboundLimit
private val PullRelayOwnerBudget: Duration = TerminalOutputPullTimeoutMillis.milliseconds

private fun remainingPullDuration(deadline: TimeMark): Duration? {
    if (deadline.hasPassedNow()) return null
    val remaining = -deadline.elapsedNow()
    return remaining.takeIf { it.isPositive() }
}

private fun isPullExpired(deadline: TimeMark): Boolean = remainingPullDuration(deadline) == null

private val PullRelayJson: Json = Json {
    classDiscriminator = "kind"
    encodeDefaults = true
    ignoreUnknownKeys = false
}

@Serializable
private sealed interface PullRelayMessage {
    @Serializable
    @SerialName("req")
    data class Request(
        val replyReplicaId: String,
        val callId: ExecutionCallId,
        val caller: UserContext,
        val envOwner: ResourceOwner,
        val environmentId: EnvironmentId,
        val expectedGeneration: ConnectionGeneration,
        val request: EnvironmentOperation.ReadTerminalOutput,
    ) : PullRelayMessage

    @Serializable
    @SerialName("rep")
    data class Reply(
        val callId: ExecutionCallId,
        val environmentId: EnvironmentId,
        val expectedGeneration: ConnectionGeneration,
        val result: TerminalOutputPullWireResult,
    ) : PullRelayMessage

    @Serializable
    @SerialName("cancel")
    data class Cancel(
        val replyReplicaId: String,
        val callId: ExecutionCallId,
        val environmentId: EnvironmentId,
        val expectedGeneration: ConnectionGeneration,
    ) : PullRelayMessage
}

/**
 * Directed Redis Pub/Sub relay for cross-replica terminal output pulls.
 *
 * Uses one dedicated Pub/Sub subscriber connection and one dedicated publish connection, completely
 * isolated from [SharedRedisClient.bus]. Never writes Redis keys, streams, or caches; only
 * publishes bounded envelopes directly to the owning or calling replica's inbox channel.
 */
public class RedisTerminalOutputPullRelay(
    private val currentChannel: () -> EnvironmentChannel,
    private val redis: SharedRedisClient,
    private val scope: CoroutineScope,
    namespace: String,
    private val replicaId: String,
) : TerminalOutputPullRelayPort, AutoCloseable {
    init {
        require(replicaId.isNotBlank() && ':' !in replicaId) { "Invalid replicaId for pull relay." }
    }

    private val prefix = "${namespace.trimEnd(':')}:env:pull"
    private val replyChannelPrefix = "$prefix:reply:"
    private val requestChannelPrefix = "$prefix:req:"
    private val cancelChannelPrefix = "$prefix:cancel:"
    private val replyChannel = "$replyChannelPrefix$replicaId"
    private val requestChannel = "$requestChannelPrefix$replicaId"
    private val cancelChannel = "$cancelChannelPrefix$replicaId"

    private class PendingPull(
        val environmentId: EnvironmentId,
        val expectedGeneration: ConnectionGeneration,
        val deferred: CompletableDeferred<TerminalOutputPullWireResult> = CompletableDeferred(),
    )

    private class ActiveOwnerPull(
        val replyReplicaId: String,
        val environmentId: EnvironmentId,
        val expectedGeneration: ConnectionGeneration,
        var isRejection: Boolean,
        val job: Job,
    )

    private enum class OwnerMessageKind {
        Request,
        Cancel,
    }

    private data class OwnerInboundFrame(
        val kind: OwnerMessageKind,
        val payload: String,
        val receivedAt: TimeMark,
    )

    private val closed = AtomicBoolean(false)
    private val lifecycleLock = Any()
    private var started = false
    private var ready = CompletableDeferred<Unit>()
    private var subConn: StatefulRedisPubSubConnection<String, String>? = null
    private var pubConn: StatefulRedisConnection<String, String>? = null
    private val reconnectSignals = Channel<Unit>(Channel.CONFLATED)
    private val requestInboundPermits = Semaphore(PullRelayInboundBurstLimit)
    private val cancelInboundPermits = Semaphore(PullRelayCancelInboundLimit)
    private val replyInbound = Channel<String>(capacity = PullRelayInboundBurstLimit)
    private val ownerInbound = Channel<OwnerInboundFrame>(
        capacity = PullRelayOwnerInboundCapacity,
        onUndeliveredElement = { frame -> releaseOwnerPermit(frame.kind) },
    )
    private val waiters = ConcurrentHashMap<String, PendingPull>()
    private val ownerJobs = mutableMapOf<String, ActiveOwnerPull>()
    private var normalOwnerJobCount = 0
    private var rejectionOwnerJobCount = 0
    private var maintainerJob: Job? = null
    private var replyDispatcherJob: Job? = null
    private var ownerDispatcherJob: Job? = null

    public fun start() {
        ensureStarted()
    }

    private fun ensureStarted() {
        synchronized(lifecycleLock) {
            check(!closed.get()) { "Terminal output pull relay is closed." }
            if (started) return
            started = true
            replyDispatcherJob = scope.launch(
                Dispatchers.Default + CoroutineName("terminal-pull-relay-reply-dispatch"),
            ) {
                for (payload in replyInbound) {
                    if (closed.get()) return@launch
                    handleReplyInbound(payload)
                }
            }.also { job ->
                job.invokeOnCompletion { replyInbound.cancel() }
            }
            ownerDispatcherJob = scope.launch(
                Dispatchers.Default + CoroutineName("terminal-pull-relay-owner-dispatch"),
            ) {
                for (frame in ownerInbound) {
                    releaseOwnerPermit(frame.kind)
                    if (closed.get()) return@launch
                    handleOwnerInbound(frame)
                }
            }.also { job ->
                job.invokeOnCompletion { ownerInbound.cancel() }
            }
            maintainerJob = scope.launch(Dispatchers.IO + CoroutineName("terminal-pull-relay-conn")) {
                maintainConnections()
            }
        }
    }

    private suspend fun maintainConnections() {
        fun closeQuietly(role: String, connection: StatefulConnection<*, *>?) {
            if (connection == null) return
            try {
                connection.closeAsync()
            } catch (closeFailure: Exception) {
                pullRelayLogger.warn {
                    "Terminal pull relay $role connection close failed (${closeFailure::class.simpleName})."
                }
            }
        }
        while (!closed.get()) {
            var oldSub: StatefulRedisPubSubConnection<String, String>? = null
            var oldPub: StatefulRedisConnection<String, String>? = null
            var prevReady: CompletableDeferred<Unit>? = null
            var droppedDuringSetup = false
            try {
                try {
                    val sub = redis.connectDedicatedPubSubStrings()
                    oldSub = sub
                    val pub = redis.connectDedicatedStrings()
                    oldPub = pub
                    val seenDisconnect = AtomicBoolean(false)
                    sub.addListener(object : RedisPubSubAdapter<String, String>() {
                        override fun message(channel: String, message: String) {
                            if (closed.get() || message.length > MaxPullRelayMessageChars) return
                            // Never block Netty event loop, scan JSON, or decode payload here.
                            when (channel) {
                                replyChannel -> replyInbound.trySend(message)
                                requestChannel -> enqueueOwnerInbound(OwnerMessageKind.Request, message)
                                cancelChannel -> enqueueOwnerInbound(OwnerMessageKind.Cancel, message)
                            }
                        }
                    })
                    sub.addListener(object : RedisConnectionStateAdapter() {
                        override fun onRedisDisconnected(connection: RedisChannelHandler<*, *>) {
                            val isCurrent = synchronized(lifecycleLock) {
                                seenDisconnect.set(true)
                                subConn === connection
                            }
                            if (isCurrent) {
                                onConnectionLost()
                            }
                        }

                        override fun onRedisConnected(connection: RedisChannelHandler<*, *>, socketAddress: SocketAddress) {
                            // Resubscribe after Lettuce reconnect; wake callers so they retry with a fresh callId.
                            val isCurrent = synchronized(lifecycleLock) {
                                seenDisconnect.get() && subConn === connection
                            }
                            if (isCurrent) {
                                onConnectionLost()
                            }
                        }
                    })
                    // Lettuce PubSubCommandHandler can complete a multi-channel SUBSCRIBE on the first confirmation.
                    // Subscribe sequentially so reply and cancel are confirmed before opening request traffic.
                    sub.async().subscribe(replyChannel).awaitRedisCancellable()
                    sub.async().subscribe(cancelChannel).awaitRedisCancellable()
                    sub.async().subscribe(requestChannel).awaitRedisCancellable()
                    synchronized(lifecycleLock) {
                        if (closed.get()) return
                        if (seenDisconnect.get() || !sub.isOpen) {
                            droppedDuringSetup = true
                            return@synchronized
                        }
                        oldSub = subConn
                        oldPub = pubConn
                        subConn = sub
                        pubConn = pub
                        prevReady = ready
                    }
                } finally {
                    closeQuietly("subscriber", oldSub)
                    closeQuietly("publisher", oldPub)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                pullRelayLogger.warn { "Terminal pull relay connection setup failed (${failure::class.simpleName})." }
                val readyToFail = synchronized(lifecycleLock) { ready.also { ready = CompletableDeferred() } }
                readyToFail.completeExceptionally(failure)
                wakeAllWaiters()
                delay(PullRelayReconnectDelayMillis)
                continue
            }

            if (droppedDuringSetup) {
                wakeAllWaiters()
                delay(PullRelayReconnectDelayMillis)
                continue
            }
            prevReady?.complete(Unit)

            if (reconnectSignals.receiveCatching().isClosed || closed.get()) return
            synchronized(lifecycleLock) {
                if (!ready.isCompleted) return@synchronized
                ready = CompletableDeferred()
            }
            wakeAllWaiters()
            delay(PullRelayReconnectDelayMillis)
        }
    }

    private fun onConnectionLost() {
        if (closed.get()) return
        wakeAllWaiters()
        reconnectSignals.trySend(Unit)
    }

    private fun wakeAllWaiters() {
        for ((callId, pending) in waiters) {
            pending.deferred.cancel()
            waiters.remove(callId, pending)
        }
    }

    private fun ownerPermitFor(kind: OwnerMessageKind): Semaphore = when (kind) {
        OwnerMessageKind.Request -> requestInboundPermits
        OwnerMessageKind.Cancel -> cancelInboundPermits
    }

    private fun releaseOwnerPermit(kind: OwnerMessageKind) {
        ownerPermitFor(kind).release()
    }

    private fun enqueueOwnerInbound(kind: OwnerMessageKind, payload: String) {
        val permits = ownerPermitFor(kind)
        if (!permits.tryAcquire()) return
        val receivedAt = TimeSource.Monotonic.markNow()
        val result = ownerInbound.trySend(OwnerInboundFrame(kind, payload, receivedAt))
        if (!result.isSuccess) {
            permits.release()
        }
    }

    private fun handleReplyInbound(payload: String) {
        val reply = try {
            PullRelayJson.decodeFromString(PullRelayMessage.serializer(), payload) as? PullRelayMessage.Reply
        } catch (_: Exception) {
            return
        } ?: return
        if (closed.get()) return
        val pending = waiters[reply.callId.value] ?: return
        if (pending.environmentId != reply.environmentId || pending.expectedGeneration != reply.expectedGeneration) {
            return
        }
        // Complete before removing so a concurrent caller finally block does not emit a spurious Cancel.
        pending.deferred.complete(reply.result)
        waiters.remove(reply.callId.value, pending)
    }

    private fun handleOwnerInbound(frame: OwnerInboundFrame) {
        val decoded = try {
            PullRelayJson.decodeFromString(PullRelayMessage.serializer(), frame.payload)
        } catch (_: Exception) {
            return
        }
        if (closed.get()) return
        when (frame.kind) {
            OwnerMessageKind.Request -> {
                val request = decoded as? PullRelayMessage.Request ?: return
                handleOwnerRequest(request, frame.receivedAt)
            }
            OwnerMessageKind.Cancel -> {
                val cancel = decoded as? PullRelayMessage.Cancel ?: return
                handleOwnerCancel(cancel)
            }
        }
    }

    private fun handleOwnerRequest(req: PullRelayMessage.Request, receivedAt: TimeMark) {
        if (req.replyReplicaId.isBlank() || ':' in req.replyReplicaId || req.request.dispatchTicket.isBlank()) return
        val deadline = receivedAt + PullRelayOwnerBudget
        if (closed.get() || isPullExpired(deadline)) return

        val precheckRejection = synchronized(lifecycleLock) {
            if (closed.get() || isPullExpired(deadline)) return
            if (req.callId.value in ownerJobs) return
            if (normalOwnerJobCount >= MaxReplicaTerminalPullExecutions) {
                registerOwnerRejectionLocked(req, deadline, TerminalOutputPullWireResult.Busy) ?: return
            } else {
                null
            }
        }
        if (precheckRejection != null) {
            attachCleanupAndStart(req.callId.value, precheckRejection)
            return
        }

        val channel = currentChannel()
        val live = channel.findLiveTerminalPullSession(
            environmentId = req.environmentId,
            expectedGeneration = req.expectedGeneration,
            envOwner = req.envOwner,
            caller = req.caller,
        )
        if (closed.get() || isPullExpired(deadline)) return

        val registered = synchronized(lifecycleLock) {
            if (closed.get() || isPullExpired(deadline)) return
            if (req.callId.value in ownerJobs) return
            when {
                live == null ->
                    registerOwnerRejectionLocked(req, deadline, TerminalOutputPullWireResult.Unavailable)
                normalOwnerJobCount >= MaxReplicaTerminalPullExecutions ->
                    registerOwnerRejectionLocked(req, deadline, TerminalOutputPullWireResult.Busy)
                else ->
                    registerOwnerExecutionLocked(req, deadline, channel, live)
            }
        } ?: return
        attachCleanupAndStart(req.callId.value, registered)
    }

    private fun registerOwnerRejectionLocked(
        req: PullRelayMessage.Request,
        deadline: TimeMark,
        result: TerminalOutputPullWireResult,
    ): ActiveOwnerPull? {
        if (rejectionOwnerJobCount >= MaxReplicaTerminalPullExecutions) return null
        val job = scope.launch(Dispatchers.Default, start = CoroutineStart.LAZY) {
            currentCoroutineContext().ensureActive()
            val remaining = remainingPullDuration(deadline) ?: return@launch
            withTimeoutOrNull(remaining) {
                publishReply(
                    targetReplicaId = req.replyReplicaId,
                    callId = req.callId,
                    environmentId = req.environmentId,
                    expectedGeneration = req.expectedGeneration,
                    result = result,
                    deadline = deadline,
                )
            }
        }
        return ActiveOwnerPull(
            replyReplicaId = req.replyReplicaId,
            environmentId = req.environmentId,
            expectedGeneration = req.expectedGeneration,
            isRejection = true,
            job = job,
        ).also {
            ownerJobs[req.callId.value] = it
            rejectionOwnerJobCount++
        }
    }

    private fun registerOwnerExecutionLocked(
        req: PullRelayMessage.Request,
        deadline: TimeMark,
        channel: EnvironmentChannel,
        live: LiveAgentSession,
    ): ActiveOwnerPull {
        lateinit var activeEntry: ActiveOwnerPull
        val job = scope.launch(Dispatchers.Default, start = CoroutineStart.LAZY) {
            currentCoroutineContext().ensureActive()
            val remaining = remainingPullDuration(deadline) ?: return@launch
            withTimeoutOrNull(remaining) {
                channel.pullTerminalOutputLocal(
                    exactSession = live,
                    caller = req.caller,
                    environmentId = req.environmentId,
                    expectedGeneration = req.expectedGeneration,
                    callId = req.callId,
                    request = req.request,
                    deadline = deadline,
                    unavailableOnFailure = true,
                ) { result, admitted ->
                    if (result !is TerminalOutputPullWireResult.Succeeded &&
                        !tryReclassifyOwnerPullForNonSucceeded(req.callId.value, activeEntry, admitted)
                    ) {
                        return@pullTerminalOutputLocal
                    }
                    publishReply(
                        targetReplicaId = req.replyReplicaId,
                        callId = req.callId,
                        environmentId = req.environmentId,
                        expectedGeneration = req.expectedGeneration,
                        result = result,
                        deadline = deadline,
                    )
                }
            }
        }
        activeEntry = ActiveOwnerPull(
            replyReplicaId = req.replyReplicaId,
            environmentId = req.environmentId,
            expectedGeneration = req.expectedGeneration,
            isRejection = false,
            job = job,
        )
        ownerJobs[req.callId.value] = activeEntry
        normalOwnerJobCount++
        return activeEntry
    }

    private fun attachCleanupAndStart(callId: String, entry: ActiveOwnerPull) {
        entry.job.invokeOnCompletion { removeOwnerPull(callId, entry) }
        if (closed.get()) {
            entry.job.cancel()
            return
        }
        entry.job.start()
    }

    private fun tryReclassifyOwnerPullForNonSucceeded(
        callId: String,
        entry: ActiveOwnerPull,
        admitted: Boolean,
    ): Boolean = synchronized(lifecycleLock) {
        if (closed.get() || ownerJobs[callId] !== entry) return false
        if (entry.isRejection) return true
        if (rejectionOwnerJobCount >= MaxReplicaTerminalPullExecutions) {
            return admitted
        }
        entry.isRejection = true
        normalOwnerJobCount--
        rejectionOwnerJobCount++
        true
    }

    private fun removeOwnerPull(callId: String, entry: ActiveOwnerPull) {
        synchronized(lifecycleLock) {
            if (ownerJobs[callId] !== entry) return
            ownerJobs.remove(callId)
            if (entry.isRejection) {
                rejectionOwnerJobCount--
            } else {
                normalOwnerJobCount--
            }
        }
    }

    private fun handleOwnerCancel(cancel: PullRelayMessage.Cancel) {
        val jobToCancel = synchronized(lifecycleLock) {
            val entry = ownerJobs[cancel.callId.value] ?: return
            if (entry.replyReplicaId != cancel.replyReplicaId ||
                entry.environmentId != cancel.environmentId ||
                entry.expectedGeneration != cancel.expectedGeneration
            ) return
            entry.job
        }
        jobToCancel.cancel(CancellationException("Cancelled by calling replica"))
    }

    private suspend fun publishReply(
        targetReplicaId: String,
        callId: ExecutionCallId,
        environmentId: EnvironmentId,
        expectedGeneration: ConnectionGeneration,
        result: TerminalOutputPullWireResult,
        deadline: TimeMark,
    ) {
        currentCoroutineContext().ensureActive()
        if (isPullExpired(deadline)) return
        val payload = try {
            val encoded = PullRelayJson.encodeToString(
                PullRelayMessage.serializer(),
                PullRelayMessage.Reply(callId, environmentId, expectedGeneration, result),
            )
            if (encoded.length > MaxPullRelayMessageChars) {
                currentCoroutineContext().ensureActive()
                if (isPullExpired(deadline)) return
                PullRelayJson.encodeToString(
                    PullRelayMessage.serializer(),
                    PullRelayMessage.Reply(callId, environmentId, expectedGeneration, TerminalOutputPullWireResult.Unavailable),
                )
            } else {
                encoded
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return
        }
        publishOwnerReplyRaw("$replyChannelPrefix$targetReplicaId", payload, deadline)
    }

    private fun currentPublishConnection(): StatefulRedisConnection<String, String>? =
        synchronized(lifecycleLock) { if (closed.get()) null else pubConn }

    private suspend fun publishOwnerReplyRaw(
        targetChannel: String,
        payload: String,
        deadline: TimeMark,
    ): Long? {
        val conn = currentPublishConnection() ?: return null
        val async = try {
            conn.async()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return null
        }
        // Claim point: once cancel, close, and deadline pass immediately before submit, an in-flight publish is allowed.
        currentCoroutineContext().ensureActive()
        if (closed.get() || isPullExpired(deadline)) return null
        val future = try {
            async.publish(targetChannel, payload)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return null
        }
        return try {
            future.awaitRedisCancellable()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }

    override suspend fun pull(
        owner: EnvironmentOwner,
        environmentId: EnvironmentId,
        callId: ExecutionCallId,
        request: EnvironmentOperation.ReadTerminalOutput,
        deadline: TimeMark,
    ): TerminalOutputPullWireResult {
        currentCoroutineContext().ensureActive()
        if (closed.get() || isPullExpired(deadline)) return TerminalOutputPullWireResult.Unavailable
        ensureStarted()
        val readyWait = synchronized(lifecycleLock) { ready }
        val subscribed = try {
            readyWait.await()
            true
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            // Treat relay close while the caller coroutine stays active as a ready failure, not parent cancellation.
            if (!closed.get()) throw cancelled
            false
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            false
        }
        currentCoroutineContext().ensureActive()
        if (!subscribed || closed.get() || isPullExpired(deadline)) return TerminalOutputPullWireResult.Unavailable
        if (waiters.size >= MaxReplicaTerminalPullCalls) return TerminalOutputPullWireResult.Busy
        val pending = PendingPull(environmentId, owner.generation)
        if (waiters.putIfAbsent(callId.value, pending) != null) return TerminalOutputPullWireResult.Unavailable
        val requestTarget = "$requestChannelPrefix${owner.replicaId}"
        val cancelTarget = "$cancelChannelPrefix${owner.replicaId}"
        var maybePublished = false
        var requestFuture: RedisFuture<Long>? = null
        try {
            if (closed.get() || isPullExpired(deadline)) return TerminalOutputPullWireResult.Unavailable
            val encoded = PullRelayJson.encodeToString(
                PullRelayMessage.serializer(),
                PullRelayMessage.Request(
                    replyReplicaId = replicaId,
                    callId = callId,
                    caller = currentUser(),
                    envOwner = owner.envOwner,
                    environmentId = environmentId,
                    expectedGeneration = owner.generation,
                    request = request,
                ),
            )
            if (encoded.length > MaxPullRelayMessageChars) return TerminalOutputPullWireResult.Unavailable
            val conn = currentPublishConnection() ?: return TerminalOutputPullWireResult.Unavailable
            currentCoroutineContext().ensureActive()
            if (!pending.deferred.isActive) return TerminalOutputPullWireResult.Unavailable
            if (closed.get() || isPullExpired(deadline)) return TerminalOutputPullWireResult.Unavailable
            val commands = conn.async()
            val stage = try {
                // Mark right before publish so any exit after entering submission attempts Cancel if locally cancelled.
                maybePublished = true
                commands.publish(requestTarget, encoded)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                pending.deferred.cancel()
                null
            }
            if (stage != null) {
                requestFuture = stage
                stage.whenComplete { receivers, error ->
                    // A 0L receipt can follow an earlier delivery resent on reconnect, so keep maybePublished for Cancel.
                    if (error != null || receivers == null || receivers <= 0L) {
                        pending.deferred.cancel()
                    }
                }
            }
            currentCoroutineContext().ensureActive()
            if (isPullExpired(deadline)) return TerminalOutputPullWireResult.Unavailable
            val reply = try {
                pending.deferred.await()
            } catch (_: CancellationException) {
                currentCoroutineContext().ensureActive()
                return TerminalOutputPullWireResult.Unavailable
            }
            currentCoroutineContext().ensureActive()
            return if (isPullExpired(deadline)) TerminalOutputPullWireResult.Unavailable else reply
        } finally {
            pending.deferred.cancel()
            waiters.remove(callId.value, pending)
            val future = requestFuture
            if (future != null && !future.isDone) {
                try {
                    future.cancel(false)
                } catch (_: Exception) {
                    // Do not skip Cancel submission or mask the original result.
                }
            }
            if (maybePublished && pending.deferred.isCancelled) {
                try {
                    val cancelConn = currentPublishConnection()
                    if (cancelConn != null) {
                        val cancel = PullRelayJson.encodeToString(
                            PullRelayMessage.serializer(),
                            PullRelayMessage.Cancel(replicaId, callId, environmentId, owner.generation),
                        )
                        cancelConn.async().publish(cancelTarget, cancel)
                    }
                } catch (_: Exception) {
                    // Best-effort cleanup must not mask the original result or cancellation.
                }
            }
        }
    }

    override fun close() {
        val sub: StatefulRedisPubSubConnection<String, String>?
        val pub: StatefulRedisConnection<String, String>?
        val readyToFail: CompletableDeferred<Unit>
        val ownerJobsToCancel: List<Job>
        val infraJobsToCancel: List<Job>
        synchronized(lifecycleLock) {
            if (!closed.compareAndSet(false, true)) return
            sub = subConn
            pub = pubConn
            subConn = null
            pubConn = null
            readyToFail = ready
            ownerJobsToCancel = ownerJobs.values.map { it.job }
            infraJobsToCancel = listOfNotNull(maintainerJob, replyDispatcherJob, ownerDispatcherJob)
        }
        readyToFail.completeExceptionally(CancellationException("Terminal output pull relay closed"))
        reconnectSignals.close()
        replyInbound.cancel()
        ownerInbound.cancel()
        wakeAllWaiters()
        for (job in ownerJobsToCancel) {
            job.cancel()
        }
        for (job in infraJobsToCancel) {
            job.cancel()
        }
        sub?.closeAsync()
        pub?.closeAsync()
    }
}
